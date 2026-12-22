"""Isolated Inventory Closure HTTPS test with seeded Order authority."""
import argparse
import hashlib
import http.client
import json
import socket
import ssl
import tempfile
import time
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from forward_gate_https import Fixture, canonical, quote, require, uid


def digest(value):
    return hashlib.sha256(canonical(value).encode()).hexdigest()


class ClosureFixture(Fixture):
    def boot(self, service, database, port, options):
        options = dict(options)
        if service == "order-service":
            options["ORDER_CLOSURE_ENABLED"] = "true"
            options.update({
                "ORDER_EVIDENCE_PROOF_SSL_BUNDLE": "inventory",
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_LOCATION":
                    (self.folder / "trust.p12").as_uri(),
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_PASSWORD":
                    "fixture-pass",
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_TYPE":
                    "PKCS12"
            })
        else:
            options["INVENTORY_CLOSURE_OWNER_ENABLED"] = "true"
            options.pop("INVENTORY_ORDER_GATE_CONNECT_TIMEOUT_MS", None)
            options.pop("INVENTORY_ORDER_GATE_TIMEOUT_MS", None)
        super().boot(service, database, port, options)

    def proxy_server(self, cert, key):
        fixture = self
        self.calls = []
        self.relay_errors = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                connection = None
                try:
                    body = self.rfile.read(int(self.headers["Content-Length"]))
                    invocation = json.loads(body)
                    names = (
                        "Authorization", "Content-Type", "Accept",
                        "X-Command-Id", "X-Correlation-Id",
                        "Idempotency-Key", "X-Closure-Intent-Id",
                        "X-Closure-Command-Id", "X-Closure-Request-Hash"
                    )
                    require(all(self.headers.get(n) for n in names),
                            "Missing Closure relay header")
                    require(invocation["operation"] == "CLOSURE",
                            "Expected Closure Gate")
                    fixture.calls.append(invocation)

                    if fixture.mode == "timeout":
                        time.sleep(5)
                        return

                    connection = http.client.HTTPSConnection(
                        "localhost", fixture.order_port,
                        context=fixture.tls, timeout=5
                    )
                    connection.request(
                        "POST", self.path, body,
                        {n: self.headers[n] for n in names}
                    )
                    response = connection.getresponse()
                    payload = response.read()
                    decision = json.loads(payload)
                    fixture.decisions.append((response.status, decision))

                    if fixture.mode == "drop":
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)
                        return

                    self.send_response(response.status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except Exception as error:
                    fixture.relay_errors.append(str(error))
                    self.close_connection = True
                finally:
                    if connection:
                        connection.close()

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(
            server.socket, server_side=True
        )
        Thread(target=server.serve_forever, daemon=True).start()
        return server

    def seed_closure(self):
        super().seed()

        original_key = f"reserve:{self.order}:v1"
        original = self.intent(
            "RESERVE",
            {
                "reservationId": self.reservation,
                "storeId": "STORE",
                "items": [{"sku": "SKU", "quantity": 3}]
            },
            original_key
        )

        c_intent, c_command, step = uid(), uid(), uid()
        stable = dict(
            closureId=uid(),
            orderId=self.order,
            intentId=original["intentId"],
            commandId=original["commandId"],
            operation="RESERVE",
            resourceId=self.reservation,
            attemptId=None,
            obligationId=None,
            ownerPrincipalId=None,
            payloadHash=original["payloadHash"]
        )

        h = original["payloadHash"]
        k = digest(stable)
        key = (
            f"closure:inventory-service:RESERVE:"
            f"{original['commandId']}:{self.reservation}:v1"
        )

        self.sql(self.order_db, f"""
            BEGIN;
            UPDATE orders SET status='EXPIRING',
                expire_at=now()-interval '1 second',
                created_at=now()-interval '10 minutes'
                WHERE order_id='{self.order}';

            UPDATE sagas SET branch='EXPIRY',
                forward_dispatch_open=false,
                current_operation='CLOSURE'
                WHERE saga_id='{self.saga}';

            INSERT INTO saga_intents(
                intent_id,saga_id,operation,command_id,
                idempotency_key,request_payload,saga_payload,
                payload_hash,hash_schema_version,issued_generation,
                dispatch_generation,dispatch_authorized_at,status
            ) VALUES (
                '{c_intent}','{self.saga}','CLOSURE','{c_command}',
                {quote(key)},{quote(canonical(stable))}::jsonb,
                '{{}}','{h}','canonical-v1',7,7,now(),
                'DISPATCH_AUTHORIZED'
            );

            INSERT INTO closure_dispatch_bindings(
                c_intent_id,c_command_id,o_intent_id,o_command_id,
                saga_id,order_id,closure_id,closure_key,original_key,
                original_operation,destination_service,
                original_payload_hash,closure_request_hash,resource_id
            ) VALUES (
                '{c_intent}','{c_command}',
                '{original["intentId"]}','{original["commandId"]}',
                '{self.saga}','{self.order}','{stable["closureId"]}',
                {quote(key)},{quote(original_key)},
                'RESERVE','inventory-service','{h}','{k}',
                '{self.reservation}'
            );

            INSERT INTO saga_steps(
                step_id,saga_id,operation,command_id,correlation_id,
                idempotency_key,request_payload,saga_payload,
                payload_hash,intent_id,hash_schema_version,
                policy_version,saga_generation
            )
            SELECT '{step}',i.saga_id,i.operation,i.command_id,
                o.correlation_id,i.idempotency_key,i.request_payload,
                i.saga_payload,i.payload_hash,i.intent_id,
                i.hash_schema_version,'canonical-v1',i.issued_generation
            FROM saga_intents i
            JOIN sagas s USING(saga_id)
            JOIN orders o USING(order_id)
            WHERE i.intent_id='{c_intent}';

            INSERT INTO saga_attempts(
                attempt_id,step_id,kind,sequence_no,
                slot_revision,slot_due_at,slot_generation,
                slot_phase,slot_reason
            ) VALUES (
                '{uid()}','{step}','SEND',1,1,now(),7,'SEND','INITIAL'
            );
            COMMIT;
        """)

        require(self.sql(self.order_db, f"""
            SELECT count(*) FROM closure_dispatch_sends
            WHERE c_intent_id='{c_intent}' AND generation=7
        """) == "1", "Missing durable Closure SEND")

        return dict(stable=stable, c_intent=c_intent,
                    c_command=c_command, key=key, k=k)

    def request(self, case, path="/internal/v1/operation-closures",
                generation=7, get=False):
        headers = {
            "Authorization": f"Bearer {self.inbound}",
            "X-Correlation-Id": "trace"
        }
        data = None

        if not get:
            headers.update({
                "Content-Type": "application/json",
                "Idempotency-Key": case["key"],
                "X-Command-Id": case["stable"]["commandId"],
                "X-Closure-Intent-Id": case["c_intent"],
                "X-Closure-Command-Id": case["c_command"],
                "X-Closure-Request-Hash": case["k"]
            })
            data = canonical(dict(
                case["stable"],
                generation=generation,
                claimToken=self.claim
            )).encode()

        req = Request(
            f"https://localhost:{self.inventory_port}{path}",
            data, headers
        )
        try:
            with urlopen(req, context=self.tls, timeout=15) as response:
                return response.status, json.load(response)
        except HTTPError as error:
            return error.code, json.load(error)

    def owner_snapshot(self):
        tables = (
            "inventory_closure_bindings",
            "inventory_closure_journal",
            "inventory_closure_tombstones",
            "inventory_closure_proof_versions",
            "inventory_proof_versions"
        )
        parts = [
            f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text) "
            f"FROM {table} t)"
            for table in tables
        ]
        return (
            self.snapshot(),
            self.sql(
                self.inventory_db,
                "SELECT jsonb_build_array(" + ",".join(parts) + ")"
            )
        )

    def verify(self):
        case = self.seed_closure()
        before = self.owner_snapshot()

        for mode, generation, expected in (
            ("pass", 6, 409),
            ("timeout", 7, 503),
            ("drop", 7, 503)
        ):
            self.mode = mode
            old_calls = len(self.calls)
            old_decisions = len(self.decisions)

            code, response = self.request(case, generation=generation)
            require(code == expected,
                    f"{mode}: {code} {response}; Gate={self.decisions[-1:]}")
            require(len(self.calls) == old_calls + 1,
                    f"{mode}: expected one Gate invocation")
            require(self.owner_snapshot() == before,
                    f"{mode}: owner rollback failed")

            if mode == "timeout":
                require(len(self.decisions) == old_decisions,
                        "Timeout unexpectedly reached Order")
            else:
                decision = "DENIED" if expected == 409 else "ACCEPTED"
                require(len(self.decisions) == old_decisions + 1
                        and self.decisions[-1][0] == 200
                        and self.decisions[-1][1]["decision"] == decision,
                        f"Missing real {decision}")

            print(f"PASS: {mode}, HTTP {code}, owner rollback", flush=True)

        lost = self.calls[-1]
        self.mode = "pass"
        code, result = self.request(case)

        require(code == 200 and result["status"] == "NO_EFFECT",
                f"Fresh retry failed: {code} {result}")
        require(self.decisions[-1][1]["decision"] == "ACCEPTED",
                "Missing real ACCEPTED")

        accepted = self.decisions[-1][1]
        invocation = self.calls[-1]
        require(invocation["invocationId"] != lost["invocationId"]
                and invocation["targetTransactionId"]
                != lost["targetTransactionId"],
                "Retry reused Gate identity")

        s = case["stable"]
        bound = self.sql(self.inventory_db, f"""
            SELECT invocation_id||'|'||target_transaction_id||'|'||decision_id
            FROM inventory_closure_proof_versions
            WHERE closure_id='{s["closureId"]}'
        """)
        require(bound == "|".join((
            invocation["invocationId"],
            invocation["targetTransactionId"],
            accepted["decisionId"]
        )), "Owner proof decision mismatch")

        authority = self.sql(self.order_db, f"""
            SELECT decision||'|'||target_transaction_id||'|'||decision_id
            FROM gate_invocations
            WHERE invocation_id='{invocation["invocationId"]}'
        """)
        require(authority == "ACCEPTED|" + invocation["targetTransactionId"]
                + "|" + accepted["decisionId"],
                "Order durable decision mismatch")

        fence = self.sql(self.inventory_db, f"""
            SELECT closed_generation FROM inventory_closure_tombstones
            WHERE closure_id='{s["closureId"]}'
        """)
        require(fence == "7", "Missing generation-7 tombstone")

        path = (
            f"/internal/v1/journal-proofs/{s['intentId']}/versions/1"
            f"?operation=RESERVE&commandId={s['commandId']}"
        )
        code, proof = self.request(case, path, get=True)
        stored = json.loads(self.sql(self.inventory_db, f"""
            SELECT snapshot FROM inventory_closure_proof_versions
            WHERE closure_id='{s["closureId"]}' AND resource_version=1
        """))
        require(code == 200 and proof == stored,
                "Exact proof GET mismatch")
        require(proof["closure"]["closureRequestHash"] == case["k"],
                "Closure request hash mismatch")

        after = self.owner_snapshot()
        calls = len(self.calls)
        require(self.request(case, generation=8) == (200, result),
                "Final replay changed response")
        require(self.request(
            case, f"/internal/v1/operation-closures/{s['closureId']}",
            get=True
        ) == (200, result), "Closure GET mismatch")

        require(self.owner_snapshot() == after
                and len(self.calls) == calls,
                "Replay or GET mutated owner or called Gate")
        require(not self.relay_errors, str(self.relay_errors))
        self.verify_b0(case, proof)

        print("PASS: fresh retry, durable Gate identity, tombstone, "
              "B0 exact GET, immutable replay", flush=True)

    def verify_b0(self, case, proof):
        s = case["stable"]

        envelope = {
            name: value for name, value in proof.items()
            if name not in ("result", "commandKey", "closure", "tombstone")
        }

        preimage = {
            name: value for name, value in envelope.items()
            if name != "evidenceHash"
        }

        require(len(proof) == 20 and len(envelope) == 16,
                "Unexpected B0 proof schema")
        require(digest(preimage) == envelope["evidenceHash"],
                "B0 evidence hash mismatch")
        require(proof["status"] == "NO_EFFECT"
                and proof["resourceVersion"] == 1
                and proof["tombstone"]["closedGeneration"] == 7,
                "Unexpected B0 closure proof")

        def submit():
            request = Request(
                f"https://localhost:{self.order_port}/internal/v1/saga/evidence",
                canonical(envelope).encode(),
                {
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {self.outbound}",
                    "X-Correlation-Id": "trace",
                    "X-Command-Id": s["commandId"],
                    "Idempotency-Key":
                        f"evidence:inventory-service:RESERVE:{proof['evidenceId']}:v1"
                }
            )
            try:
                with urlopen(request, context=self.tls, timeout=15) as response:
                    return response.status, json.load(response)
            except HTTPError as error:
                return error.code, json.load(error)

        before = self.owner_snapshot()
        calls = len(self.calls)

        code, first = submit()
        require(code == 202 and first["disposition"] == "ACCEPTED",
                f"B0 intake failed: {code} {first}")
        require(first["evidenceId"] == proof["evidenceId"],
                "B0 receipt identity mismatch")

        code, duplicate = submit()
        require(code == 202 and duplicate["disposition"] == "DUPLICATE",
                f"B0 replay failed: {code} {duplicate}")
        require(first["receivedAt"] == duplicate["receivedAt"],
                "Duplicate changed receipt timestamp")

        covered = self.sql(self.order_db, f"""
            SELECT count(*) FROM covered_order_evidence
            WHERE intent_id='{s["intentId"]}'
        """)
        require(covered == "1", "Expected exactly one covered evidence")

        require(self.owner_snapshot() == before
                and len(self.calls) == calls,
                "B0 intake mutated owner or called Gate")

        print("PASS: real Order B0 ACCEPTED, DUPLICATE, "
              "immutable receipt, one covered evidence", flush=True)

    def close(self):
        super().close()
        for database in (self.order_db, self.inventory_db):
            self.sql("postgres", f"DROP DATABASE IF EXISTS {database}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    args = parser.parse_args()

    with tempfile.TemporaryDirectory(prefix="inventory-closure-") as folder:
        fixture = ClosureFixture(args, Path(folder))
        try:
            version = int(fixture.sql("postgres", "SHOW server_version_num"))
            require(160000 <= version < 170000, "PostgreSQL 16 required")
            fixture.start()
            fixture.verify()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()