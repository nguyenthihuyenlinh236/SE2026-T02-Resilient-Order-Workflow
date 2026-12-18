"""Run Forward Capture and historical proof against built Order/Payment jars and PostgreSQL.

Build both jars with mvn -pl order-service,payment-service -am -DskipTests package.
Run this script with --pg-port PORT --pg-user USER, and optionally --psql,
--openssl and --maven-repo. Maven, Java and keytool must be on PATH.
"""

import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import ssl
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[3]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "inventory-service" / "src" / "test"))
from forward_gate_https import Fixture, canonical, quote, require, run, uid
from forward_gate_https import available_port


class CaptureFixture(Fixture):
    def __init__(self, args, folder):
        self.mode_file = folder / "proxy-mode"
        super().__init__(args, folder)
        self.payment_db = "gate_payment_" + uid().replace("-", "")
        self.payment_port = available_port()
        self.created_databases = []

    @property
    def mode(self):
        return self.mode_file.read_text(encoding="utf-8").strip()

    @mode.setter
    def mode(self, value):
        self.mode_file.write_text(value, encoding="utf-8")

    def start(self):
        for database in (self.order_db, self.payment_db):
            self.sql("postgres", f"CREATE DATABASE {database}")
            self.created_databases.append(database)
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
        tls_options = {
            "SERVER_SSL_ENABLED": "true",
            "SERVER_SSL_KEY_STORE": (self.folder / "server.p12").as_uri(),
            "SERVER_SSL_KEY_STORE_PASSWORD": "fixture-pass",
            "SERVER_SSL_KEY_STORE_TYPE": "PKCS12",
        }
        self.boot("order-service", self.order_db, self.order_port, {
            **tls_options, "ORDER_INTERNAL_PAYMENT_TOKEN": self.outbound,
            **({"SPRING_PROFILES_ACTIVE": "f01-experimental"} if self.args.integrated_authority else {}),
            "ORDER_INTERNAL_INVENTORY_TOKEN": "",
            "ORDER_EVIDENCE_PROOF_PAYMENT_BASE_URL": f"https://localhost:{self.payment_port}",
            "ORDER_EVIDENCE_PROOF_PAYMENT_BEARER_TOKEN": self.inbound,
        })
        self.payment_options = {
            **tls_options, "PAYMENT_INTERNAL_ORDER_TOKEN": self.inbound,
            "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT": "",
        }
        self.boot("payment-service", self.payment_db, self.payment_port, self.payment_options)

    def seed_capture(self, number=1):
        order, reservation = f"ORD-{number}", f"RES-{number}"
        saga, claim, reserve, reserve_command = (uid() for _ in range(4))
        self.intent_id, command, attempt = (uid() for _ in range(3))
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO users(principal_id,username,password_hash,status)
            VALUES ('owner','owner','fixture-hash','ACTIVE') ON CONFLICT (principal_id) DO NOTHING;
            INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                payment_method,payment_consent_at,payment_consent_reference)
            VALUES ('{order}','owner','owner','STORE',100,'VND','{reservation}','trace',now(),now(),
                now()+interval '10 minutes','owner','VERIFIED','MOCK_ACCOUNT',now(),'consent');
            INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,claimed_at,
                lease_until,forward_dispatch_open)
            VALUES ('{saga}','{order}','RUNNING','SUCCESS','CAPTURE',7,'{claim}',now(),
                now()+interval '10 minutes',true);
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation)
            VALUES ('{reserve}','{saga}','RESERVE','{reserve_command}','reserve:{order}:v1',
                '{{"orderId":"{order}","reservationId":"{reservation}"}}','{{}}',repeat('a',64),'canonical-v1',7);
            INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                intent_id,status,payload,payload_hash,hash_schema_version,observed_at,command_id,resource_id,
                command_payload_hash,evidence_hash,received_at)
            VALUES (gen_random_uuid(),'{order}','inventory-service','RESERVE','{reservation}','1',
                '{reserve}','RESERVED','{{}}',repeat('a',64),'canonical-v1',now(),
                '{reserve_command}','{reservation}',repeat('a',64),repeat('b',64),now());
            COMMIT;
            """)
        obligation = self.sql(self.order_db, f"SELECT obligation_id FROM payment_obligations WHERE order_id='{order}'")
        require(bool(obligation), "Order did not initialize its Payment Obligation")
        self.seed_send(order, obligation, saga, claim, command, attempt, 1, number)

    def seed_send(self, order, obligation, saga, claim, command, attempt, ordinal, number):
        fields = dict(orderId=order, obligationId=obligation, attemptId=attempt, ownerPrincipalId="owner",
                      amount="100.00", currency="VND", intentId=self.intent_id, commandId=command)
        payload = dict(fields, operation="CAPTURE")
        digest = hashlib.sha256(canonical(payload).encode()).hexdigest()
        capture_key = f"payment:capture:{obligation}:{attempt}:v1"
        self.capture_key = capture_key
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation,dispatch_generation,
                dispatch_authorized_at,status)
            VALUES ('{self.intent_id}','{saga}','CAPTURE','{command}',{quote(capture_key)},
                {quote(canonical(payload))}::jsonb,'{{}}','{digest}','canonical-v1',7,7,now(),'DISPATCH_AUTHORIZED');
            INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                payload_hash,hash_schema_version,status,amount,currency)
            VALUES ('{attempt}','{obligation}',{ordinal},'{command}','{self.intent_id}',{quote(capture_key)},
                '{digest}','canonical-v1','NOT_STARTED',100,'VND');
            UPDATE saga_intents SET payment_attempt_id='{attempt}' WHERE intent_id='{self.intent_id}';
            UPDATE payment_obligations SET current_attempt_id='{attempt}' WHERE obligation_id='{obligation}';
            INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,
                request_payload,saga_payload,payload_hash,status,intent_id,hash_schema_version,policy_version,
                saga_generation,attempt_count)
            SELECT gen_random_uuid(),saga_id,operation,command_id,'trace',idempotency_key,
                request_payload,saga_payload,payload_hash,'IN_PROGRESS',intent_id,hash_schema_version,'canonical-v1',7,1
            FROM saga_intents WHERE intent_id='{self.intent_id}';
            INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at)
            SELECT gen_random_uuid(),s.step_id,'SEND',1,i.dispatch_authorized_at
            FROM saga_steps s JOIN saga_intents i USING(intent_id) WHERE i.intent_id='{self.intent_id}';
            COMMIT;
            """)
        self.request = self.folder / f"capture-{number}.json"
        self.request.write_text(canonical(dict(fields, payloadHash=digest, correlationId="trace",
                                               claimToken=claim, generation=7)), encoding="utf-8")

    def verify(self):
        if not self.args.experimental_authority:
            self.run_capture_test()
            self.verify_decisions()
            return

        wire = json.loads(self.request.read_text(encoding="utf-8"))
        fixture = self

        class Authority(BaseHTTPRequestHandler):
            def do_GET(self):
                expected = getattr(fixture, "current_wire", wire)
                if (self.path != f'/internal/v1/saga/capture-attempt-authorities/{expected["intentId"]}'
                        or self.headers.get_all("Authorization") != [f"Bearer {fixture.outbound}"]
                        or self.headers.get_all("X-Command-Id") != [expected["commandId"]]
                        or self.headers.get_all("X-Correlation-Id") != ["trace"]
                        or self.headers.get("Idempotency-Key") is not None):
                    self.send_error(400)
                    return
                fixture.authority_calls += 1
                fixture.authority_started = time.monotonic()
                mode = fixture.mode
                if mode == "race":
                    fixture.overlap.wait(timeout=0.5)
                if mode == "authority-timeout":
                    time.sleep(2)
                    return
                if fixture.args.integrated_authority:
                    start = time.monotonic()
                    connection = http.client.HTTPSConnection("127.0.0.1", fixture.order_port, context=fixture.tls,
                                                            timeout=2)
                    try:
                        connection.request("GET", self.path, headers={name: self.headers[name] for name in
                                           ("Authorization", "X-Command-Id", "X-Correlation-Id")})
                        upstream = connection.getresponse()
                        body = upstream.read()
                        if fixture.args.canonical_http and upstream.status in (404, 409):
                            self.send_error(upstream.status)
                            return
                        print(f"Order authority HTTPS status={upstream.status} upstream_ms="
                              f"{(time.monotonic() - start) * 1000:.0f}", flush=True)
                        require(upstream.status == 200, f"Unexpected Order authority status {upstream.status}")
                        binding = json.loads(body)
                        fixture.real_authority_reads += 1
                    finally:
                        connection.close()
                else:
                    names = ("intentId", "commandId", "obligationId", "attemptId", "orderId",
                             "ownerPrincipalId", "payloadHash")
                    binding = dict({name: wire[name] for name in names}, ordinal=1)
                if mode == "authority-mismatch":
                    binding["attemptId"] = uid()
                payload = canonical(binding).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def do_POST(self):
                if fixture.args.integrated_authority:
                    self.forward_gate()
                    return
                if (self.path != "/internal/v1/saga/gate-invocations"
                        or self.headers.get_all("Authorization") != [f"Bearer {fixture.outbound}"]):
                    self.send_error(400)
                    return
                invocation = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if (invocation.get("intentId") != wire["intentId"] or invocation.get("commandId") != wire["commandId"]
                        or invocation.get("operation") != "CAPTURE"
                        or invocation.get("payloadHash") != wire["payloadHash"]):
                    self.send_error(400)
                    return
                fixture.accepted_targets.append(invocation["targetTransactionId"])
                payload = canonical(dict(invocationId=invocation["invocationId"], decisionId=uid(),
                                         decision="ACCEPTED", reasonCode=None, decidedAt="2026-01-01T00:00:00Z",
                                         generation=invocation["generation"])).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def forward_gate(self):
                fixture.gate_calls += 1
                mode = fixture.mode
                if mode == "second-attempt":
                    fixture.entered.set()
                    require(fixture.release.wait(1), "No overlapping first Attempt replay")
                if mode == "timeout":
                    time.sleep(2)
                    return
                body = self.rfile.read(int(self.headers["Content-Length"]))
                headers = ("Authorization", "Content-Type", "Accept", "X-Command-Id", "X-Correlation-Id",
                           "Idempotency-Key")
                connection = http.client.HTTPSConnection("127.0.0.1", fixture.order_port, context=fixture.tls,
                                                        timeout=3)
                started = time.monotonic()
                try:
                    connection.request("POST", self.path, body, {name: self.headers[name] for name in headers})
                    upstream = connection.getresponse()
                    payload = upstream.read()
                    fixture.decisions.append((upstream.status, json.loads(payload)))
                    print(f"Order Gate {mode} HTTPS status={upstream.status} upstream_ms="
                          f"{(time.monotonic() - started) * 1000:.0f}", flush=True)
                    if mode != "drop":
                        fixture.gate_return = time.monotonic()
                        self.send_response(upstream.status)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)
                finally:
                    connection.close()

            def log_message(self, *_):
                pass

        self.authority_calls = 0
        self.gate_calls = 0
        self.real_authority_reads = 0
        self.accepted_targets = []
        with ThreadingHTTPServer(("127.0.0.1", 0), Authority) as authority:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(self.folder / "cert.pem", self.folder / "key.pem")
            authority.socket = context.wrap_socket(authority.socket, server_side=True)
            worker = Thread(target=authority.serve_forever, daemon=True)
            worker.start()
            try:
                if self.args.canonical_http:
                    from canonical_capture_http import verify_http
                    verify_http(self, authority.server_port, wire)
                    return
                self.run_capture_test(authority.server_port)
            finally:
                authority.shutdown()
                worker.join()

        require(self.authority_calls == 5, "Expected five authority lookups and no GET on durable replay")
        require([(status, body.get("decision"), body.get("reasonCode")) for status, body in self.decisions]
                == [(200, "DENIED", "STALE_GENERATION"), (200, "ACCEPTED", None)],
                "Expected real stale denial and real dropped ACCEPTED")
        journal_target = self.sql(self.payment_db, "SELECT target_transaction_id FROM operation_journal")
        if self.args.integrated_authority:
            require(self.real_authority_reads == 4, "Expected four admitted GETs from real Order")
            require(bool(journal_target) and self.sql(self.order_db, f"""
                SELECT count(*) FROM gate_invocations WHERE target_transaction_id={quote(journal_target)}
                    AND intent_id={quote(self.intent_id)} AND decision='ACCEPTED'
                """) == "1", "Payment journal is not bound to a real ACCEPTED decision")
            require(self.sql(self.order_db, f"""
                SELECT count(DISTINCT target_transaction_id) FROM gate_invocations
                WHERE intent_id={quote(self.intent_id)} AND decision='ACCEPTED'
                """) == "2", "Expected separate lost and successful Gate transactions")
            print("PASS D2-B INTEGRATION: real authority and Gate, rollback, replay without GET, one debit")
        else:
            require(self.accepted_targets == [journal_target] and bool(journal_target),
                    "Expected one fixture Gate target bound to the committed journal")
            print("PASS D2-B FIXTURE: authority mismatch/timeout, real Gate timeout/lost ACCEPTED, "
                  "rollback, fixture Gate retry, replay without GET, one debit")

    def run_capture_test(self, authority_port=None):
        maven = shutil.which("mvn")
        require(maven is not None, "Maven is required")
        test = ("experimentalAdapterReplaysAndRollsBackWithHttpsFixtures" if authority_port
                else "captureRollsBackOnRealGateDenialTimeoutAndLostAccepted")
        command = [maven, "-B", "-pl", "payment-service", "-am",
                   f"-Dtest=ForwardCaptureHttpsIT#{test}", "-Dsurefire.failIfNoSpecifiedTests=false",
                   f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
                   "-Djavax.net.ssl.trustStorePassword=fixture-pass"]
        if self.args.maven_repo:
            command.extend(["-o", f"-Dmaven.repo.local={self.args.maven_repo}"])
        run(command + ["test"], cwd=ROOT, env=dict(os.environ,
            PAYMENT_FIXTURE_JDBC=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{self.payment_db}",
            PAYMENT_FIXTURE_USER=self.args.pg_user, PAYMENT_FIXTURE_REQUEST=str(self.request),
            PAYMENT_FIXTURE_MODE=str(self.mode_file), PAYMENT_FIXTURE_TOKEN=self.outbound,
            PAYMENT_FIXTURE_GATE=(f"https://127.0.0.1:{authority_port}" if self.args.integrated_authority
                                  else f"https://localhost:{self.proxy.server_port}"),
            PAYMENT_FIXTURE_REAL_GATE=f"https://127.0.0.1:{self.order_port}" if self.args.integrated_authority else "",
            PAYMENT_FIXTURE_AUTHORITY=f"https://127.0.0.1:{authority_port}"))

    def verify_decisions(self):
        require([(status, body.get("decision"), body.get("reasonCode")) for status, body in self.decisions]
                == [(200, "DENIED", "STALE_GENERATION"), (200, "ACCEPTED", None), (200, "ACCEPTED", None)],
                "Expected stale denial, dropped ACCEPTED, and successful fresh ACCEPTED")
        denied, lost, accepted = [body["invocationId"] for _, body in self.decisions]
        require(len({denied, lost, accepted}) == 3, "Invocation IDs were reused")
        targets = [self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(invocation)} AND intent_id={quote(self.intent_id)}
            """) for invocation in (denied, lost, accepted)]
        require(all(targets) and len(set(targets)) == 3, "Missing or reused Gate target transaction")
        journal_target = self.sql(self.payment_db, "SELECT target_transaction_id FROM operation_journal")
        require(journal_target == targets[-1], "Payment journal is bound to the wrong Gate transaction")
        print("PASS CAPTURE: real stale denial, timeout, lost ACCEPTED, rollback, fresh retry, replay, one debit")

    def verify_proof(self):
        command = json.loads(self.request.read_text(encoding="utf-8"))
        path = (f'/internal/v1/journal-proofs/{self.intent_id}/versions/1'
                f'?operation=CAPTURE&commandId={command["commandId"]}')
        headers = {"Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": "trace"}
        request = Request(f"https://localhost:{self.payment_port}{path}", headers=headers)
        with urlopen(request, context=self.tls, timeout=5) as response:
            proof = json.load(response)
        require(len(proof) == 20 and proof["commandKey"] == self.capture_key
                and proof["commandPayloadHash"] == command["payloadHash"]
                and proof["attemptId"] == command["attemptId"] and proof["resourceVersion"] == 1
                and proof["amount"] == "100.00" and proof["status"] == "SUCCEEDED"
                and proof["result"] == {"paymentId": proof["resourceId"], "debitEvidence": "POSTED", "retryable": False}
                and proof["closure"] is None and proof["tombstone"] is None, "Unexpected Capture proof")
        envelope = {name: value for name, value in proof.items()
                    if name not in {"result", "commandKey", "closure", "tombstone"}}
        preimage = {name: value for name, value in envelope.items() if name != "evidenceHash"}
        require(len(envelope) == 16 and hashlib.sha256(canonical(preimage).encode()).hexdigest()
                == envelope["evidenceHash"], "Capture proof hash mismatch")
        if self.args.experimental_authority and not self.args.integrated_authority:
            print("PASS D2-B FIXTURE PROOF: Payment HTTPS owner proof and hash")
            return
        request = Request(f"https://localhost:{self.order_port}/internal/v1/saga/evidence",
                          canonical(envelope).encode(),
                          {"Content-Type": "application/json", "Authorization": f"Bearer {self.outbound}",
                           "X-Command-Id": command["commandId"], "X-Correlation-Id": "trace",
                           "Idempotency-Key": f'evidence:payment-service:CAPTURE:{proof["evidenceId"]}:v1'})
        try:
            with urlopen(request, context=self.tls, timeout=10) as response:
                receipt = json.load(response)
                require(response.status == 202 and receipt["disposition"] == "ACCEPTED"
                        and receipt["evidenceId"] == proof["evidenceId"], f"Unexpected Order receipt: {receipt}")
        except HTTPError as error:
            raise AssertionError(f"Order B1 rejected Capture proof: {error.code} {error.read().decode()}") from None
        print("PASS CAPTURE PROOF: Payment HTTPS owner proof verified by Order B1")

    def close(self):
        super().close()
        for database in reversed(self.created_databases):
            self.sql("postgres", f"DROP DATABASE {database} WITH (FORCE)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    parser.add_argument("--experimental-authority", action="store_true",
                        help="exercise the 5 s Payment profile with fixture authority and Gate success")
    parser.add_argument("--integrated-authority", action="store_true",
                        help="exercise the 5 s Payment profile with integrated Order authority and Gate")
    parser.add_argument("--canonical-http", action="store_true", help="exercise Payment HTTPS with real Order")
    parser.add_argument("--retry-http", action="store_true", help="real HTTP NO_DEBIT and overlapping Attempt replay")
    args = parser.parse_args()
    if args.retry_http:
        args.canonical_http = True
    if args.canonical_http:
        args.integrated_authority = True
    if args.integrated_authority:
        args.experimental_authority = True
    with tempfile.TemporaryDirectory(prefix="payment-forward-capture-") as folder:
        fixture = CaptureFixture(args, Path(folder))
        try:
            fixture.start()
            fixture.seed_capture()
            fixture.verify()
            fixture.verify_proof()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
