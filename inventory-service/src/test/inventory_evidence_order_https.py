"""Run Inventory F02 against real Order B0/B1, Inventory and PostgreSQL over HTTPS.

Build Order and Inventory Boot jars first. This fixture needs psql, OpenSSL, Java, keytool and Maven.
"""

import argparse
from collections import Counter
from datetime import datetime
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import ssl
import sys
import tempfile
from threading import Barrier, Lock, Thread
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

sys.dont_write_bytecode = True
from forward_gate_https import Fixture, canonical, require, run, uid


class DeliveryFixture(Fixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.created_databases = []
        self.events = []
        self.active = Counter()
        self.peak = Counter()
        self.lock = Lock()
        self.callback_barrier = None
        self.drop_post = False
        self.drop_get = False
        self.java_options = (os.environ.get("JAVA_TOOL_OPTIONS", "")
                             + " -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2").strip()

    def sql(self, database, query):
        result = super().sql(database, query)
        if database == "postgres" and query.startswith("CREATE DATABASE "):
            self.created_databases.append(query.split()[-1])
        return result

    def boot(self, service, database, port, options):
        options = dict(options, SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE="4", SERVER_TOMCAT_THREADS_MAX="8",
                       JAVA_TOOL_OPTIONS=self.java_options)
        if service == "order-service":
            options.update(ORDER_EVIDENCE_PROOF_INVENTORY_BASE_URL=f"https://127.0.0.1:{self.proxy.server_port}",
                           ORDER_EVIDENCE_PROOF_MAX_IN_FLIGHT_PER_OWNER="2")
        else:
            options.update(INVENTORY_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED="true",
                           INVENTORY_ORDER_GATE_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}")
        super().boot(service, database, port, options)

    def proxy_server(self, cert, key):
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.relay("B0" if self.path.startswith("/internal/v1/journal-proofs/") else "GET")

            def do_POST(self):
                self.relay("GATE" if self.path.endswith("/gate-invocations") else "POST")

            def relay(self, kind):
                with fixture.lock:
                    fixture.active[kind] += 1
                    fixture.peak[kind] = max(fixture.peak[kind], fixture.active[kind])
                started = time.monotonic()
                port = fixture.inventory_port if kind == "B0" else fixture.order_port
                connection = http.client.HTTPSConnection("127.0.0.1", port, context=fixture.tls, timeout=5)
                try:
                    if kind == "B0" and fixture.callback_barrier is not None:
                        fixture.callback_barrier.wait(timeout=1.4)
                    names = ("Authorization", "Content-Type", "Accept", "X-Command-Id", "X-Correlation-Id",
                             "Idempotency-Key")
                    headers = {name: self.headers[name] for name in names if name in self.headers}
                    body = self.rfile.read(int(self.headers.get("Content-Length", "0"))) if self.command == "POST" else None
                    connection.request(self.command, self.path, body, headers)
                    response = connection.getresponse()
                    payload = response.read()
                    parsed = json.loads(payload)
                    drop = ((kind == "POST" and fixture.drop_post and response.status == 202)
                            or (kind == "GET" and fixture.drop_get and response.status == 200))
                    if drop and kind == "POST":
                        fixture.drop_post = False
                    if drop and kind == "GET":
                        fixture.drop_get = False
                    with fixture.lock:
                        fixture.events.append((kind, response.status, parsed, body, drop,
                                               (time.monotonic() - started) * 1000))
                    if not drop:
                        self.send_response(response.status)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)
                    # Dropping means closing the downstream socket without sending the upstream response.
                finally:
                    connection.close()
                    with fixture.lock:
                        fixture.active[kind] -= 1

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        Thread(target=server.serve_forever, daemon=True).start()
        return server

    def close(self):
        try:
            super().close()
        finally:
            for database in reversed(self.created_databases):
                self.sql("postgres", f"DROP DATABASE {database} WITH (FORCE)")

    def reserve(self):
        key = f"reserve:{self.order}:v1"
        body = self.intent("RESERVE", {"reservationId": self.reservation, "storeId": "STORE",
                                       "items": [{"sku": "SKU", "quantity": 3}]}, key)
        status, result = self.post("/internal/v1/reservations", key, body)
        require(status == 200 and result["status"] == "RESERVED", f"Reserve seed failed: {status} {result}")
        return body

    def commit(self):
        self.seed_commit_prerequisites()
        key = "inventory:commit:ORD-1:RES-1:v1"
        body = self.intent("COMMIT", {"reservationId": "RES-1", "commitId": "COMMIT-1"}, key)
        status, result = self.post("/internal/v1/reservations/RES-1/commit", key, body)
        require(status == 200 and result["status"] == "COMMITTED", f"Commit seed failed: {status} {result}")

    def seed_second_order(self):
        self.order, self.reservation, self.saga, self.claim = "ORD-2", "RES-2", uid(), uid()
        self.sql(self.order_db, f"""
                BEGIN;
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES ('ORD-2','owner','owner','STORE',100,'VND','RES-2','trace',now(),now(),
                    now()+interval '5 minutes','owner','VERIFIED','MOCK_ACCOUNT',now(),'consent-2');
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,claimed_at,
                    lease_until,forward_dispatch_open)
                VALUES ('{self.saga}','ORD-2','RUNNING','SUCCESS','RESERVE',7,'{self.claim}',now(),
                    now()+interval '5 minutes',true);
                COMMIT;
                """)
        self.reserve()

    def pump(self, method, previous_pid=None):
        maven = shutil.which("mvn.cmd" if os.name == "nt" else "mvn")
        require(maven is not None, "Maven is required")
        command = [maven, "-B", "-pl", "inventory-service", "-am",
                   f"-Dtest=InventoryEvidenceOrderHttpsIT#{method}", "-Dsurefire.failIfNoSpecifiedTests=false"]
        if self.args.maven_repo:
            command += ["-o", f"-Dmaven.repo.local={self.args.maven_repo}"]
        marker = self.folder / f"{method}.pid"
        run(command + ["test"], env=dict(os.environ,
            JAVA_TOOL_OPTIONS=self.java_options,
            INVENTORY_FIXTURE_JDBC=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{self.inventory_db}",
            INVENTORY_FIXTURE_USER=self.args.pg_user, ORDER_INTERNAL_INVENTORY_TOKEN=self.outbound,
            INVENTORY_DELIVERY_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}",
            INVENTORY_DELIVERY_TRUSTSTORE=(self.folder / "trust.p12").as_uri(),
            INVENTORY_SENDER_PID_MARKER=str(marker), INVENTORY_PREVIOUS_SENDER_PID=str(previous_pid or "")))
        return int(marker.read_text(encoding="utf-8"))

    def order_authority_snapshot(self):
        tables = ("orders", "sagas", "saga_intents", "saga_steps", "saga_attempts", "gate_invocations",
                  "payment_obligations", "payment_attempts", "outbox_events")
        rows = [f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text) FROM {table} t)" for table in tables]
        return self.sql(self.order_db, "SELECT jsonb_build_array(" + ", ".join(rows) + ")")

    def verify_restart_confirmed_by_get(self):
        self.seed()
        reserve = self.reserve()
        proof = self.read_proof(reserve, "RESERVE")
        envelope = {key: value for key, value in proof.items()
                    if key not in {"result", "commandKey", "closure", "tombstone"}}
        require(len(envelope) == 16, "Expected the exact owner evidence fields")
        preimage = {key: value for key, value in envelope.items() if key != "evidenceHash"}
        require(hashlib.sha256(canonical(preimage).encode()).hexdigest() == envelope["evidenceHash"],
                "Owner evidence hash mismatch")
        inventory_before = self.snapshot()
        order_before = self.order_authority_snapshot()
        start = len(self.events)
        self.drop_post = True
        original = self.pump("persistsGetAfterLostPostReceipt")
        replacement = self.pump("completesPersistedGetInNewJvm", previous_pid=original)
        require(replacement != original, "Expected a replacement JVM")
        events = self.events[start:]
        require([(kind, status, dropped) for kind, status, _, _, dropped, _ in events]
                == [("B0", 200, False), ("POST", 202, True), ("GET", 200, False)],
                "Expected one B0, one dropped POST receipt and one delivered GET")
        callback, post, lookup = events
        require(callback[2] == proof and json.loads(post[3]) == envelope and lookup[2]["evidence"] == envelope,
                "B0, POST and GET did not preserve the exact proof or envelope")
        receipt = post[2]
        received = lookup[2]["receivedAt"]
        require(receipt["disposition"] == "ACCEPTED" and receipt["evidenceId"] == envelope["evidenceId"]
                and received == receipt["receivedAt"], "GET did not return the committed receipt identity/time")
        stored = self.sql(self.inventory_db, "SELECT receipt_received_at FROM inventory_evidence_delivery")
        require(datetime.fromisoformat(stored) == datetime.fromisoformat(received), "Persisted receipt time differed")
        require(self.sql(self.order_db, "SELECT count(*) FROM verified_evidence WHERE source_service='inventory-service'")
                == "1", "Expected exactly one durable Inventory Evidence")
        require(self.snapshot() == inventory_before, "Delivery modified Inventory effect or owner proof")
        require(self.order_authority_snapshot() == order_before, "Delivery changed Order authority or effects")
        print(f"PASS F02-A2-GET: JVM {original} -> {replacement}; exact GET 200, DELIVERED after 2 attempts; "
              "one Evidence and one B0; no follow-up request")

    def verify(self):
        self.seed()
        reserve = self.reserve()
        # Warm the service-authenticated read paths without inserting the evidence being tested.
        proof = self.read_proof(reserve, "RESERVE")
        probe = Request(f"https://127.0.0.1:{self.order_port}/internal/v1/saga/evidence/{proof['evidenceId']}",
                        headers={"Authorization": f"Bearer {self.outbound}", "X-Correlation-Id": "trace"})
        try:
            with urlopen(probe, context=self.tls, timeout=5) as response:
                require(False, f"Order already stores the seeded proof: {response.status}")
        except HTTPError as failure:
            require(failure.code == 404, f"Order GET warm-up failed: {failure.code}")
        before = self.snapshot()
        self.drop_post = self.drop_get = True
        start = len(self.events)
        original = self.pump("persistsGetAfterLostPostReceipt")
        replacement = self.pump("resumesPersistedGetInNewJvm", previous_pid=original)
        replay = self.pump("resumesPersistedPostInNewJvm", previous_pid=replacement)
        require(len({original, replacement, replay}) == 3, "Expected three distinct sender JVMs")
        events = self.events[start:]
        submits = [event for event in events if event[0] == "POST"]
        require([(event[1], event[2].get("disposition"), event[4]) for event in submits]
                == [(202, "ACCEPTED", True), (202, "DUPLICATE", False)], "Expected dropped ACCEPTED then DUPLICATE")
        require(submits[0][3] == submits[1][3], "Replay changed wire envelope")
        gets = [event for event in events if event[0] == "GET"]
        require(len(gets) == 1 and gets[0][1] == 200 and gets[0][4]
                and gets[0][2]["evidence"] == json.loads(submits[0][3]), "Missing exact real GET with dropped response")
        require(len([event for event in events if event[0] == "B0"]) == 1, "Exact duplicate called B0 again")
        require(self.snapshot() == before, "Sender modified Inventory effect or proof")
        require(self.sql(self.order_db, "SELECT count(*) FROM verified_evidence WHERE source_service='inventory-service'")
                == "1", "Replay created extra Order evidence")
        print(f"PASS sender restart: JVMs {original} -> {replacement} -> {replay}; persisted POST -> GET -> POST; "
              "committed ACCEPTED and GET receipts dropped; exact POST DUPLICATE; one B0 lookup")

        self.commit()
        self.seed_second_order()
        before = self.snapshot()
        start = len(self.events)
        self.callback_barrier = Barrier(2)
        self.pump("twoWorkersCompleteThroughConcurrentOwnerCallbacks")
        self.callback_barrier = None
        events = self.events[start:]
        callbacks = [event for event in events if event[0] == "B0"]
        submits = [event for event in events if event[0] == "POST"]
        require(len(callbacks) == 2 and all(event[1] == 200 and event[5] < 2000 for event in callbacks),
                "Two simultaneous B0 callbacks did not complete within 2 seconds")
        require(len(submits) == 2 and all(event[1] == 202 and event[2]["disposition"] == "ACCEPTED" for event in submits)
                and {json.loads(event[3])["operation"] for event in submits} == {"RESERVE", "COMMIT"},
                "Expected distinct Reserve and Commit receipts")
        require(self.peak["B0"] == self.peak["POST"] == 2, "Two requests did not overlap")
        require(self.snapshot() == before, "Concurrent delivery changed Inventory effect or proof")
        result = self.sql(self.order_db, """
                SELECT (SELECT count(*) FROM verified_evidence WHERE source_service='inventory-service'),
                       (SELECT count(*) FROM orders WHERE status <> 'PENDING'),
                       (SELECT count(*) FROM outbox_events), (SELECT count(*) FROM payment_attempts),
                       (SELECT count(*) FROM gate_invocations)
                """)
        require(result == "3|0|0|1|3", f"Concurrent delivery changed Order authority/effects: {result}")
        print("PASS concurrent capacity: JDBC max=4/service, Tomcat max=8/service, sender max=2, Order B0 slots=2; "
              f"observed concurrent POST={self.peak['POST']} B0={self.peak['B0']}; "
              f"B0 elapsed_ms={[round(event[5], 3) for event in callbacks]}; "
              f"B1 elapsed_ms={[round(event[5], 3) for event in submits]}; Order evidence=3")
        print("DB timing scope: Hikari checkout is measured separately from checkout+begin; SQL includes result "
              "mapping and local work. Commit measures the successful JDBC call including acknowledgment. "
              "Completion lease is the claimed DB lease_until minus persisted completed_at after the row lock. "
              "JDBC active/pending are point samples. Pool saturation, uncertain commit acknowledgments and "
              "a hard wall-clock deadline are NOT_VERIFIED here.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    args = parser.parse_args()
    for scenario in (DeliveryFixture.verify_restart_confirmed_by_get, DeliveryFixture.verify):
        with tempfile.TemporaryDirectory(prefix="inventory-evidence-order-") as folder:
            fixture = DeliveryFixture(args, Path(folder))
            try:
                fixture.start()
                scenario(fixture)
            except Exception:
                with fixture.lock:
                    print("Relay events:", [(kind, status, dropped, round(elapsed, 3))
                                            for kind, status, _, _, dropped, elapsed in fixture.events])
                raise
            finally:
                fixture.close()


if __name__ == "__main__":
    main()
