"""Order-side security checks with the isolated canonical Capture cohort from #166."""
from hashlib import sha256
from http.client import HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import sys
import tempfile
from threading import Thread
import traceback
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "payment-service/src/test"))
from forward_capture_https import CaptureFixture, canonical, require, uid


def phase(label):
    with open(sys.argv[4], "a", encoding="utf-8") as stream:
        print(label, file=stream)


class SecurityFixture(CaptureFixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.inventory, self.session, self.csrf = (secrets.token_urlsafe(32) for _ in range(3))
        self.private = [self.inbound, self.outbound, self.inventory, self.session, self.csrf,
                        os.environ["PGPASSWORD"], "fixture-pass", "fixture-hash"]
        self.callbacks = []

    def sql(self, database, query):
        result = subprocess.run(["docker", "exec", "-i", self.args.container, "psql", "-XqAt",
                                 "-v", "ON_ERROR_STOP=1", "-U", self.args.pg_user, "-d", database],
                                input=query, check=True, text=True, capture_output=True, timeout=15)
        return result.stdout.strip()

    def boot(self, service, database, port, options):
        options = dict(options, JAVA_TOOL_OPTIONS="-XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2",
                       SERVER_TOMCAT_THREADS_MAX="8", SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE="4")
        if service == "order-service":
            options["ORDER_INTERNAL_INVENTORY_TOKEN"] = self.inventory
        else:
            self.seed_capture()
            self.wire = json.loads(self.request.read_text(encoding="utf-8"))
            self.private.append(self.wire["claimToken"])
            cohort = self.wire["orderId"] + ":" + self.wire["attemptId"]
            origin = f"https://127.0.0.1:{self.proxy.server_port}"
            options.update(PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT=cohort,
                           PAYMENT_ATTEMPT_AUTHORITY_ORIGIN=origin, PAYMENT_ORDER_GATE_ORIGIN=origin,
                           ORDER_INTERNAL_PAYMENT_TOKEN=self.outbound, SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT="250",
                           PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED="true",
                           PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT=cohort)
        super().boot(service, database, port, options)

    def clean(self, text):
        require(not any(value in text for value in self.private), "Private value exposed")

    def proxy_server(self, cert, key):
        fixture = self

        class Boundary(BaseHTTPRequestHandler):
            def forward(self):
                # Observe before selecting upstream headers. Never substitute the expected credential.
                fixture.callbacks.append(self.command)
                expected = ("/internal/v1/saga/capture-attempt-authorities/" + fixture.intent_id
                            if self.command == "GET" else "/internal/v1/saga/gate-invocations")
                require(self.path == expected and self.headers.get_all("Authorization") == ["Bearer " + fixture.outbound]
                        and self.headers.get_all("X-Command-Id") == [fixture.wire["commandId"]]
                        and self.headers.get_all("X-Correlation-Id") == ["trace"], "Callback identity")
                require(all(name not in self.headers for name in
                            ("Cookie", "X-CSRF-TOKEN", "X-XSRF-TOKEN", "X-Client-Id")), "Browser header propagated")
                data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                for value in (fixture.session, fixture.csrf, fixture.inbound, fixture.inventory):
                    require(value not in str(self.headers) and value.encode() not in data, "Canary propagated")
                allowed = ("Authorization", "Content-Type", "Accept", "X-Command-Id", "X-Correlation-Id", "Idempotency-Key")
                upstream = HTTPSConnection("127.0.0.1", fixture.order_port, context=fixture.tls, timeout=3)
                try:
                    upstream.request(self.command, self.path, data or None,
                                     {k: self.headers[k] for k in allowed if k in self.headers})
                    response = upstream.getresponse()
                    payload = response.read()
                    fixture.clean(str(response.headers) + payload.decode())
                    require(response.status == 200 and "Set-Cookie" not in response.headers, "Callback rejected")
                    self.send_response(response.status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                finally:
                    upstream.close()

            do_GET = do_POST = forward

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Boundary)
        try:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            Thread(target=server.serve_forever, daemon=True).start()
            return server
        except BaseException:
            server.server_close()
            raise

    def snapshot(self):
        def rows(db, tables):
            terms = [f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM {table} t)" for table in tables.split()]
            return self.sql(db, "SELECT jsonb_build_array(" + ",".join(terms) + ")")

        return (rows(self.order_db, "orders payment_attempts payment_obligations order_payment_attempt_requests "
                     "sagas saga_attempts saga_steps saga_intents saga_obligations gate_invocations verified_evidence "
                     "outbox_events"),
                rows(self.payment_db, "captures mock_accounts payment_attempts payment_obligations refund_obligations "
                     "payment_ledger operation_journal payment_journal_proof_history closure_journal closure_tombstones "
                     "payment_evidence_delivery"), tuple(self.callbacks))

    def call(self, token, expected, code=None, *, lookup=None, body=None, **override):
        headers = {"Cookie": "ROWSESSION=" + self.session, "X-CSRF-TOKEN": self.csrf,
                   "X-Client-Id": "owner", "X-Correlation-Id": "trace"}
        if token:
            headers["Authorization"] = "Bearer " + token
        if lookup is None:
            headers.update({"Content-Type": "application/json", "Idempotency-Key": self.capture_key,
                            "X-Command-Id": self.wire["commandId"]})
        headers.update(override)
        conn = HTTPSConnection("127.0.0.1", self.payment_port, context=self.tls, timeout=7)
        try:
            conn.request("GET" if lookup else "POST", "/internal/v1/payments/" + (lookup or "captures"),
                         None if lookup else canonical(body or self.wire).encode(), headers)
            reply = conn.getresponse()
            raw = reply.read().decode()
            self.clean(str(reply.headers) + raw)
            phase(f"Expected {expected}, observed {reply.status}")
            require(reply.status == expected and "Set-Cookie" not in reply.headers, "Status or cookie")
            result = json.loads(raw)
            if code:
                require(result["error"]["code"] == code and not set(result).intersection(
                    {"paymentId", "status", "debitEvidence", "attemptId", "amount"}), "Unexpected error envelope")
            return result
        finally:
            conn.close()

    def verify(self):
        self.sql(self.payment_db, "UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton;"
                 "INSERT INTO mock_accounts VALUES ('ACCT-1','owner','VND',175,0)")
        empty = self.snapshot()
        for token in (self.outbound, self.inventory):
            self.call(token, 401, "UNAUTHENTICATED")
            require(self.snapshot() == empty, "Rejected first write mutated authority")

        phase("Canonical capture")
        result = self.call(self.inbound, 200)
        require(result["status"] == "SUCCEEDED" and result["debitEvidence"] == "POSTED"
                and self.callbacks == ["GET", "POST"], "Authority and Gate required")
        require(self.sql(self.order_db, "SELECT count(*) FROM gate_invocations WHERE decision='ACCEPTED'") == "1"
                and self.sql(self.payment_db, "SELECT balance::int FROM mock_accounts") == "75"
                and self.sql(self.payment_db, "SELECT count(*) FROM payment_ledger WHERE direction='DEBIT'") == "1"
                and json.loads(self.sql(self.payment_db, "SELECT response_snapshot FROM operation_journal")) == result,
                "Expected single committed Capture")
        saved = self.snapshot()

        def unchanged():
            require(self.snapshot() == saved, "Replay changed business state or invoked Order")

        phase("Committed POST and queries")
        for path in (None, "by-idempotency-key/" + self.capture_key, result["paymentId"]):
            for token in (None, self.outbound, self.inventory, self.session):
                self.call(token, 401, "UNAUTHENTICATED", lookup=path)
                unchanged()
            require(self.call(self.inbound, 200, lookup=path) == result, "Snapshot mismatch")
            unchanged()

        phase("Reject conflicting replay")
        for name in ("X-Command-Id", "X-Correlation-Id"):
            self.call(self.inbound, 400, "HEADER_BODY_MISMATCH", **{name: uid()})
            unchanged()
        changed = dict(self.wire, intentId=uid())
        self.call(self.inbound, 400, "INVALID_PAYLOAD_HASH", body=changed)
        unchanged()
        for field, value, status, code in (("intentId", uid(), 409, "IDEMPOTENCY_KEY_CONFLICT"),
                                          ("ownerPrincipalId", "other", 404, "PAYMENT_NOT_FOUND")):
            changed = dict(self.wire, **{field: value})
            preimage = {k: v for k, v in changed.items()
                        if k not in ("generation", "claimToken", "correlationId", "payloadHash")}
            changed["payloadHash"] = sha256(canonical(dict(preimage, operation="CAPTURE")).encode()).hexdigest()
            self.call(self.inbound, status, code, body=changed)
            unchanged()


def main():
    args = SimpleNamespace(container=sys.argv[1], pg_port=int(sys.argv[2]), pg_user=sys.argv[3],
                           openssl="openssl", integrated_authority=True)
    with tempfile.TemporaryDirectory() as folder:
        fixture = SecurityFixture(args, Path(folder))
        try:
            fixture.start()
            fixture.verify()
        finally:
            fixture.close()
            for log in Path(folder).glob("*.log"):
                fixture.clean(log.read_text(encoding="utf-8", errors="replace"))
        require(fixture.sql("postgres", "SELECT count(*) FROM pg_database WHERE datname LIKE 'gate_%'") == "0",
                "Database cleanup")
        phase("PASS callbacks, replay, snapshots, logs and cleanup")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        for frame in traceback.extract_tb(error.__traceback__):
            phase(f"{Path(frame.filename).name} {frame.name} {frame.lineno}")
        phase(type(error).__name__)
        sys.exit(1)
