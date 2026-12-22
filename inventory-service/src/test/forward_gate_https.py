"""Run Forward Gate and normal historical proof against two built services and fresh PostgreSQL databases.

Build the boot jars with mvn -pl order-service,inventory-service -am -DskipTests package.
Run python inventory-service/src/test/forward_gate_https.py --pg-port PORT --pg-user USER
with psql, openssl, java and keytool on PATH (or pass --psql and --openssl).
The PostgreSQL user must be able to create two new databases. PGPASSWORD is optional.
"""

import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import tempfile
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def run(command, **options):
    return subprocess.run(command, check=True, text=True, **options)


def uid():
    return str(uuid.uuid4())


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def quote(value):
    return "'" + value.replace("'", "''") + "'"


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def available_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


class Fixture:
    def __init__(self, args, folder):
        self.args = args
        self.folder = folder
        self.order_db = "gate_order_" + uuid.uuid4().hex
        self.inventory_db = "gate_inventory_" + uuid.uuid4().hex
        self.order_port = available_port()
        self.inventory_port = available_port()
        self.outbound = secrets.token_urlsafe(32)
        self.inbound = secrets.token_urlsafe(32)
        self.processes = []
        self.mode = "pass"
        self.decisions = []

    def sql(self, database, query):
        try:
            return run([self.args.psql, "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
                        "-p", str(self.args.pg_port), "-U", self.args.pg_user, "-d", database, "-c", query],
                       capture_output=True).stdout.strip()
        except subprocess.CalledProcessError as error:
            raise RuntimeError(error.stderr.strip()) from None

    def boot(self, service, database, port, options):
        if service == "inventory-service":
            self.inventory_options = options
        root = Path(__file__).resolve().parents[3]
        jars = list((root / service / "target").glob("*-SNAPSHOT.jar"))
        require(len(jars) == 1, f"Build a Boot jar for {service} first")
        env = dict(os.environ, SPRING_DATASOURCE_URL=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{database}",
                   SPRING_DATASOURCE_USERNAME=self.args.pg_user, SPRING_DATASOURCE_PASSWORD=os.getenv("PGPASSWORD", ""),
                   SERVER_PORT=str(port), SERVER_ADDRESS="127.0.0.1", SPRING_FLYWAY_ENABLED="true",
                   SPRING_SQL_INIT_MODE="never", MANAGEMENT_HEALTH_RABBIT_ENABLED="false")
        env.update(options)
        log = self.folder / f"{service}.log"
        with log.open("w", encoding="utf-8") as output:
            process = subprocess.Popen(["java", f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
                                        "-Djavax.net.ssl.trustStorePassword=fixture-pass", "-jar", str(jars[0])],
                                       env=env, stdout=output, stderr=subprocess.STDOUT)
        self.processes.append(process)
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline and process.poll() is None:
            try:
                url = f"https://localhost:{port}/actuator/health"
                with urlopen(url, context=self.tls, timeout=1):
                    return
            except (OSError, HTTPError):
                time.sleep(0.2)
        raise RuntimeError(f"{service} did not start:\n" + log.read_text(encoding="utf-8", errors="replace")[-5000:])

    def restart_inventory(self):
        previous = self.processes[-1]
        require(previous.poll() is None, "Inventory process exited before the restart point")
        previous.kill()
        previous.wait(timeout=10)
        self.boot("inventory-service", self.inventory_db, self.inventory_port, self.inventory_options)
        replacement = self.processes[-1]
        require(replacement.pid != previous.pid and replacement.poll() is None,
                "Expected a new, live Inventory process")
        print(f"Inventory restarted: PID {previous.pid} exited, PID {replacement.pid} is healthy over HTTPS")

    def start(self):
        for database in (self.order_db, self.inventory_db):
            self.sql("postgres", f"CREATE DATABASE {database}")
        cert, key = (self.folder / name for name in ("cert.pem", "key.pem"))
        run([self.args.openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
             "-keyout", str(key), "-out", str(cert)], capture_output=True)
        run([self.args.openssl, "pkcs12", "-export", "-inkey", str(key), "-in", str(cert),
             "-out", str(self.folder / "server.p12"), "-passout", "pass:fixture-pass"], capture_output=True)
        run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-file", str(cert),
             "-keystore", str(self.folder / "trust.p12"), "-storetype", "PKCS12", "-storepass", "fixture-pass"],
            capture_output=True)
        self.tls = ssl.create_default_context(cafile=str(cert))
        self.proxy = self.proxy_server(cert, key)
        ssl_options = {
            "SERVER_SSL_ENABLED": "true",
            "SERVER_SSL_KEY_STORE": (self.folder / "server.p12").as_uri(),
            "SERVER_SSL_KEY_STORE_PASSWORD": "fixture-pass", "SERVER_SSL_KEY_STORE_TYPE": "PKCS12",
        }
        self.boot("order-service", self.order_db, self.order_port, {
            **ssl_options, "ORDER_INTERNAL_INVENTORY_TOKEN": self.outbound,
            "ORDER_EVIDENCE_PROOF_INVENTORY_BASE_URL": f"https://localhost:{self.inventory_port}",
            "ORDER_EVIDENCE_PROOF_INVENTORY_BEARER_TOKEN": self.inbound,
        })
        self.boot("inventory-service", self.inventory_db, self.inventory_port, {
            **ssl_options,
            "INVENTORY_INTERNAL_ORDER_TOKEN": self.inbound, "ORDER_INTERNAL_INVENTORY_TOKEN": self.outbound,
            "INVENTORY_ORDER_GATE_ORIGIN": f"https://localhost:{self.proxy.server_port}",
            "INVENTORY_ORDER_GATE_CONNECT_TIMEOUT_MS": "2000", "INVENTORY_ORDER_GATE_TIMEOUT_MS": "4000",
        })

    def proxy_server(self, cert, key):
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                fixture.gate_requests = getattr(fixture, "gate_requests", 0) + 1
                mode = fixture.mode
                if mode == "timeout":
                    time.sleep(5)
                    return
                keys = ("Authorization", "Content-Type", "Accept", "X-Command-Id", "X-Correlation-Id",
                        "Idempotency-Key")
                connection = http.client.HTTPSConnection("127.0.0.1", fixture.order_port, context=fixture.tls, timeout=3)
                try:
                    connection.request("POST", self.path, body, {key: self.headers[key] for key in keys})
                    response = connection.getresponse()
                    payload = response.read()
                    fixture.decisions.append((response.status, json.loads(payload)))
                    hook = getattr(fixture, "gate_response_hook", None)
                    if hook is not None:
                        hook(json.loads(body), json.loads(payload))
                    if mode != "drop":
                        self.send_response(response.status)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)
                finally:
                    connection.close()

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        Thread(target=server.serve_forever, daemon=True).start()
        return server

    def close(self):
        if hasattr(self, "proxy"):
            self.proxy.shutdown()
            self.proxy.server_close()
        for process in reversed(self.processes):
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def post(self, path, key, body):
        request = Request(f"https://localhost:{self.inventory_port}{path}", canonical(body).encode(),
                          {"Content-Type": "application/json", "Authorization": f"Bearer {self.inbound}",
                           "Idempotency-Key": key, "X-Command-Id": body["commandId"],
                           "X-Correlation-Id": body["correlationId"]})
        try:
            with urlopen(request, context=self.tls, timeout=10) as response:
                return response.status, json.load(response)
        except HTTPError as error:
            return error.code, json.load(error)

    def seed(self):
        self.order, self.reservation, self.saga, self.claim = ("ORD-1", "RES-1", uid(), uid())
        self.sql(self.inventory_db, """
            INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)
            VALUES (gen_random_uuid(), 'SKU', 'STORE', 'Fixture', 10)
            """)
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO users(principal_id,username,password_hash,status)
            VALUES ('owner','owner','fixture-hash','ACTIVE');
            INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                payment_method,payment_consent_at,payment_consent_reference)
            VALUES ('ORD-1','owner','owner','STORE',100,'VND','RES-1','trace',now(),now(),
                now()+interval '5 minutes','owner','VERIFIED','MOCK_ACCOUNT',now(),'consent');
            INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,claimed_at,
                lease_until,forward_dispatch_open)
            VALUES ('{self.saga}','ORD-1','RUNNING','SUCCESS','RESERVE',7,'{self.claim}',now(),
                now()+interval '5 minutes',true);
            COMMIT;
            """)

    def intent(self, operation, fields, key):
        payload = dict(fields, orderId=self.order, intentId=uid(), operation=operation)
        digest = hashlib.sha256(canonical(payload).encode()).hexdigest()
        command = uid()
        self.sql(self.order_db, f"""
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation,dispatch_generation,
                dispatch_authorized_at,status)
            VALUES ('{payload["intentId"]}','{self.saga}','{operation}','{command}',{quote(key)},
                {quote(canonical(payload))}::jsonb,'{{}}','{digest}','canonical-v1',7,7,now(),'DISPATCH_AUTHORIZED')
            """)
        payload.pop("operation")
        return dict(payload, commandId=command, correlationId="trace", claimToken=self.claim, generation=7,
                    payloadHash=digest)

    def snapshot(self):
        return self.sql(self.inventory_db, """
            SELECT jsonb_build_array(
                (SELECT jsonb_agg(to_jsonb(i) ORDER BY sku) FROM inventory i),
                (SELECT jsonb_agg(to_jsonb(g) ORDER BY order_id) FROM inventory_order_guards g),
                (SELECT jsonb_agg(to_jsonb(r) ORDER BY reservation_id) FROM reservations r),
                (SELECT jsonb_agg(to_jsonb(l) ORDER BY reservation_id,sku) FROM reservation_items l),
                (SELECT jsonb_agg(to_jsonb(o) ORDER BY idempotency_key) FROM inventory_operations o),
                (SELECT jsonb_agg(to_jsonb(p) ORDER BY evidence_id) FROM inventory_journal_proof_history p))
            """)

    def seed_commit_prerequisites(self):
        """Seed the successful Capture prerequisite after real Reserve evidence has been accepted."""
        capture_intent, attempt, capture_command = uid(), uid(), uid()
        digest = "a" * 64
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation)
            VALUES ('{capture_intent}','{self.saga}','CAPTURE','{capture_command}','capture-fixture',
                '{{}}','{{}}','{digest}','canonical-v1',7);
            INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                payload_hash,hash_schema_version,payment_id,status,amount,currency,final_at,debit_evidence)
            SELECT '{attempt}',obligation_id,1,'{capture_command}','{capture_intent}','capture-fixture',
                '{digest}','canonical-v1','PAY-1','SUCCEEDED',100,'VND',now(),'POSTED'
            FROM payment_obligations WHERE order_id='ORD-1';
            UPDATE saga_intents SET payment_attempt_id='{attempt}' WHERE intent_id='{capture_intent}';
            UPDATE payment_obligations SET current_attempt_id='{attempt}',successful_attempt_id='{attempt}'
            WHERE order_id='ORD-1';
            INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,observed_at,command_id,
                resource_id,command_payload_hash,evidence_hash,amount,currency,received_at)
            VALUES (gen_random_uuid(),'ORD-1','payment-service','CAPTURE','{attempt}','1','{capture_intent}',
                '{attempt}','SUCCEEDED','{{"paymentId":"PAY-1","debitEvidence":"POSTED"}}',
                '{digest}','canonical-v1',now(),'{capture_command}','PAY-1','{digest}',repeat('c',64),100,'VND',now());
            COMMIT;
            """)

    def verify_effect(self, path, key, body, status):
        before = self.snapshot()
        for mode, command, expected in (
            ("pass", dict(body, claimToken=uid()), 409),
            ("timeout", body, 503),
            ("drop", body, 503),
        ):
            self.mode = mode
            old_decisions = len(self.decisions)
            actual, response = self.post(path, key, command)
            require(actual == expected, f"{status}/{mode}: {actual} {response}; Order={self.decisions[-1:]}")
            require(self.snapshot() == before, f"{status}/{mode} changed Inventory")
            if mode == "timeout":
                require(len(self.decisions) == old_decisions, "Timeout unexpectedly reached Order")
            else:
                expected_decision = "DENIED" if expected == 409 else "ACCEPTED"
                require(len(self.decisions) == old_decisions + 1 and self.decisions[-1][0] == 200
                        and self.decisions[-1][1]["decision"] == expected_decision, f"Missing real {expected_decision}")
        lost_id = self.decisions[-1][1]["invocationId"]
        lost_target = self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(lost_id)} AND decision='ACCEPTED'
            """)
        require(bool(lost_target), "Order did not durably commit the lost ACCEPTED")
        self.mode = "pass"
        actual, response = self.post(path, key, body)
        require(actual == 200 and response["status"] == status, f"{status}: {actual} {response}")
        retry_id = self.decisions[-1][1]["invocationId"]
        retry_target = self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(retry_id)} AND decision='ACCEPTED'
            """)
        require(retry_id != lost_id and retry_target and retry_target != lost_target,
                "Retry reused the lost invocation or target transaction")
        count, after = len(self.decisions), self.snapshot()
        require(self.post(path, key, body) == (200, response) and self.snapshot() == after
                and len(self.decisions) == count, f"{status} replay wrote or called Gate")
        print(f"PASS {status}: real deny; timeout; lost ACCEPTED; rollback; fresh retry; replay")
        return response

    def read_proof(self, command, operation):
        path = (f'/internal/v1/journal-proofs/{command["intentId"]}/versions/1'
                f'?operation={operation}&commandId={command["commandId"]}')
        request = Request(f"https://localhost:{self.inventory_port}{path}",
                          headers={"Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": "trace"})
        with urlopen(request, context=self.tls, timeout=5) as response:
            return json.load(response)

    def verify_proof_intake(self, command, operation, key, result):
        proof = self.read_proof(command, operation)
        require(len(proof) == 20 and proof["result"] == result and proof["commandKey"] == key
                and proof["resourceVersion"] == 1 and proof["commandPayloadHash"] == command["payloadHash"],
                f"Unexpected {operation} owner proof: {proof}")
        envelope = {name: value for name, value in proof.items()
                    if name not in {"result", "commandKey", "closure", "tombstone"}}
        preimage = {name: value for name, value in envelope.items() if name != "evidenceHash"}
        require(len(envelope) == 16 and hashlib.sha256(canonical(preimage).encode()).hexdigest()
                == envelope["evidenceHash"], f"Invalid {operation} evidence hash")
        request = Request(f"https://localhost:{self.order_port}/internal/v1/saga/evidence",
                          canonical(envelope).encode(),
                          {"Content-Type": "application/json", "Authorization": f"Bearer {self.outbound}",
                           "X-Command-Id": command["commandId"], "X-Correlation-Id": "trace",
                           "Idempotency-Key": f'evidence:inventory-service:{operation}:{proof["evidenceId"]}:v1'})
        try:
            with urlopen(request, context=self.tls, timeout=10) as response:
                receipt = json.load(response)
                require(response.status == 202 and receipt["disposition"] == "ACCEPTED"
                        and receipt["evidenceId"] == proof["evidenceId"], f"Unexpected Order receipt: {receipt}")
        except HTTPError as error:
            raise AssertionError(f"Order B1 rejected {operation} proof: {error.code} {error.read().decode()}") from None
        print(f"PASS {operation}: Inventory HTTPS owner proof verified by Order B1")
        return proof


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="inventory-forward-gate-") as folder:
        fixture = Fixture(args, Path(folder))
        try:
            fixture.start()
            fixture.seed()
            reserve_key = "reserve:ORD-1:v1"
            reserve = fixture.intent("RESERVE", {"reservationId": "RES-1", "storeId": "STORE",
                                                  "items": [{"sku": "SKU", "quantity": 3}]}, reserve_key)
            result = fixture.verify_effect("/internal/v1/reservations", reserve_key, reserve, "RESERVED")
            reserve_proof = fixture.verify_proof_intake(reserve, "RESERVE", reserve_key, result)
            fixture.seed_commit_prerequisites()
            commit_key = "inventory:commit:ORD-1:RES-1:v1"
            commit = fixture.intent("COMMIT", {"reservationId": "RES-1", "commitId": "COMMIT-1"}, commit_key)
            result = fixture.verify_effect("/internal/v1/reservations/RES-1/commit", commit_key, commit, "COMMITTED")
            fixture.verify_proof_intake(commit, "COMMIT", commit_key, {"commitId": result["commitId"]})
            require(fixture.read_proof(reserve, "RESERVE") == reserve_proof, "Commit changed historical Reserve proof")
            stock = fixture.sql(fixture.inventory_db, """
                SELECT on_hand_quantity-reserved_quantity-sold_quantity-other_commitments,
                       reserved_quantity,sold_quantity FROM inventory
                """)
            require(stock == "7|0|3", f"Unexpected final stock: {stock}")
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
