"""Payment F02 with real Order evidence intake (B1), Payment proof lookup (B0) and PostgreSQL.

Build Order and Payment Boot jars with mvn -pl order-service,payment-service -am -DskipTests package.
"""
import argparse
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

sys.dont_write_bytecode = True
from forward_capture_https import CaptureFixture, ROOT, quote, require, run


class PaymentDeliveryFixture(CaptureFixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.events = []
        self.lock = Lock()
        self.drop_receipt = False
        self.callback_barrier = None
        self.active_posts = 0
        self.peak_posts = 0
        self.java_options = (os.environ.get("JAVA_TOOL_OPTIONS", "")
                             + " -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2").strip()

    def boot(self, service, database, port, options):
        options = dict(options, SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE="4",
                       SERVER_TOMCAT_THREADS_MAX="8", JAVA_TOOL_OPTIONS=self.java_options)
        if service == "order-service":
            options.update(ORDER_EVIDENCE_PROOF_PAYMENT_BASE_URL=f"https://127.0.0.1:{self.proxy.server_port}",
                           ORDER_EVIDENCE_PROOF_MAX_IN_FLIGHT="2")
        super().boot(service, database, port, options)

    def proxy_server(self, cert, key):
        fixture = self

        class Relay(BaseHTTPRequestHandler):
            def do_POST(self):
                self.relay("POST", fixture.order_port)

            def do_GET(self):
                if self.path.startswith("/internal/v1/journal-proofs/"):
                    port = fixture.payment_port
                    if fixture.callback_barrier is not None:
                        port = int((fixture.folder / "concurrent-b0.port").read_text(encoding="utf-8"))
                    self.relay("B0", port)
                else:
                    self.relay("GET", fixture.order_port)

            def relay(self, kind, port):
                if kind == "POST":
                    with fixture.lock:
                        fixture.active_posts += 1
                        fixture.peak_posts = max(fixture.peak_posts, fixture.active_posts)
                connection = http.client.HTTPSConnection("127.0.0.1", port, context=fixture.tls, timeout=5)
                started = time.monotonic()
                try:
                    if kind == "B0" and fixture.callback_barrier is not None:
                        fixture.callback_barrier.wait(timeout=1.5)
                    names = ("Authorization", "Content-Type", "Accept", "X-Command-Id",
                             "X-Correlation-Id", "Idempotency-Key")
                    headers = {name: self.headers[name] for name in names if name in self.headers}
                    body = self.rfile.read(int(self.headers["Content-Length"])) if kind == "POST" else None
                    connection.request(self.command, self.path, body, headers)
                    response = connection.getresponse()
                    payload = response.read()
                    drop = kind == "POST" and fixture.drop_receipt and response.status == 202
                    with fixture.lock:
                        fixture.events.append((kind, response.status, json.loads(payload), body, drop,
                                               (time.monotonic() - started) * 1000))
                        if drop:
                            fixture.drop_receipt = False
                    if not drop:
                        self.send_response(response.status)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)
                finally:
                    connection.close()
                    if kind == "POST":
                        with fixture.lock:
                            fixture.active_posts -= 1

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Relay)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        Thread(target=server.serve_forever, daemon=True).start()
        return server

    def pump(self, method, previous=None):
        maven = shutil.which("mvn.cmd" if os.name == "nt" else "mvn")
        require(maven is not None, "Maven is required")
        marker = self.folder / f"{method}.pid"
        wire = json.loads(self.request.read_text(encoding="utf-8"))
        journal = self.sql(self.payment_db, "SELECT journal_id FROM operation_journal WHERE idempotency_key="
                           + quote(self.capture_key))
        command = [maven, "-B", "-pl", "payment-service",
                   f"-Dtest=PaymentEvidenceOrderHttpsIT#{method}",
                   f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
                   "-Djavax.net.ssl.trustStorePassword=fixture-pass"]
        if self.args.maven_repo:
            command += ["-o", f"-Dmaven.repo.local={self.args.maven_repo}"]
        run(command + ["test"], cwd=ROOT, env=dict(os.environ, JAVA_TOOL_OPTIONS=self.java_options,
            PAYMENT_FIXTURE_JDBC=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{self.payment_db}",
            PAYMENT_FIXTURE_USER=self.args.pg_user, PAYMENT_FIXTURE_REQUEST=str(self.request),
            ORDER_INTERNAL_PAYMENT_TOKEN=self.outbound,
            PAYMENT_ORDER_GATE_ORIGIN=f"https://127.0.0.1:{self.order_port}",
            PAYMENT_DELIVERY_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}",
            PAYMENT_DELIVERY_TRUSTSTORE=(self.folder / "trust.p12").as_uri(),
            PAYMENT_DELIVERY_KEYSTORE=(self.folder / "server.p12").as_uri(),
            PAYMENT_DELIVERY_B0_PORT_MARKER=str(self.folder / "concurrent-b0.port"),
            PAYMENT_INTERNAL_ORDER_TOKEN=self.inbound,
            PAYMENT_DELIVERY_COHORT=f'{wire["orderId"]}:{wire["attemptId"]}',
            PAYMENT_SENDER_PID_MARKER=str(marker), PAYMENT_PREVIOUS_SENDER_PID=str(previous or ""),
            PAYMENT_DELIVERY_JOURNAL=journal), timeout=150)
        return int(marker.read_text(encoding="utf-8")) if marker.exists() else None

    def seed_delivery(self, number):
        self.seed_capture(number)
        self.pump("enqueueThroughRealCapture")

    def capture_snapshot(self):
        return self.sql(self.payment_db, """
            SELECT jsonb_build_array(
               (SELECT jsonb_agg(to_jsonb(a) ORDER BY account_id) FROM mock_accounts a),
               (SELECT jsonb_agg(to_jsonb(l) ORDER BY operation_key) FROM payment_ledger l),
               (SELECT jsonb_agg(to_jsonb(j) ORDER BY journal_id) FROM operation_journal j),
               (SELECT jsonb_agg(to_jsonb(p) ORDER BY journal_id) FROM payment_journal_proof_history p)
            )
            """)

    def verify(self):
        self.seed_delivery(1)
        before = self.capture_snapshot()
        self.drop_receipt = True
        first = self.pump("stopsBeforePersistingLostReceipt")
        self.pump("reclaimsPostInNewJvm", first)
        posts = [event for event in self.events if event[0] == "POST"]
        require([(p[1], p[2]["disposition"], p[4]) for p in posts]
                == [(202, "ACCEPTED", True), (202, "DUPLICATE", False)], "Expected lost ACCEPTED then DUPLICATE")
        require(posts[0][3] == posts[1][3], "Reclaimed POST changed envelope")
        require(sum(event[0] == "B0" for event in self.events) == 1, "Duplicate POST repeated B0")
        require(self.capture_snapshot() == before, "POST restart changed Payment effect or proof")
        print("PASS restart with persisted POST: dropped committed receipt then exact DUPLICATE", flush=True)

        self.seed_delivery(2)
        before = self.capture_snapshot()
        self.drop_receipt = True
        start = len(self.events)
        first = self.pump("persistsGetAfterLostPostReceipt")
        self.pump("resumesPersistedGetInNewJvm", first)
        deliveries = [event for event in self.events[start:] if event[0] in {"POST", "GET"}]
        require([(e[0], e[1], e[4]) for e in deliveries] == [("POST", 202, True), ("GET", 200, False)]
                and deliveries[1][2]["evidence"] == json.loads(deliveries[0][3]), "Restart did not confirm exact GET")
        require(self.capture_snapshot() == before, "GET restart changed Payment effect or proof")
        print("PASS restart with persisted GET: exact committed Order envelope confirmed", flush=True)

        self.seed_delivery(3)
        self.seed_delivery(4)
        before = self.capture_snapshot()
        start = len(self.events)
        self.callback_barrier = Barrier(2)
        try:
            self.pump("twoWorkersCompleteThroughConcurrentOwnerCallbacks")
        finally:
            self.callback_barrier = None
        events = self.events[start:]
        callbacks = [event for event in events if event[0] == "B0"]
        posts = [event for event in events if event[0] == "POST"]
        require(self.peak_posts == 2 and len(callbacks) == 2 and all(e[1] == 200 and e[5] < 2000 for e in callbacks),
                "Expected two overlapping B1 sends with successful B0 callbacks")
        require(len(posts) == 2 and all(e[1] == 202 and e[2]["disposition"] == "ACCEPTED" for e in posts),
                "Expected two accepted receipts")
        require(self.capture_snapshot() == before, "Concurrent delivery changed Payment effect or proof")
        require(self.sql(self.order_db, "SELECT count(*) FROM verified_evidence WHERE source_service='payment-service'")
                == "4", "Expected one Order Evidence per Capture")
        print(f"PASS concurrent B1/B0: workers=2 pool=4 Tomcat=8; B0 ms={[round(e[5], 3) for e in callbacks]}; "
              f"B1 ms={[round(e[5], 3) for e in posts]}", flush=True)
        print("NOT_VERIFIED: hard deadline under pool saturation, uncertain commit acknowledgment and "
              "Capture HTTP reply/transport 750ms", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    parser.set_defaults(integrated_authority=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="payment-evidence-order-") as folder:
        fixture = PaymentDeliveryFixture(args, Path(folder))
        try:
            fixture.start()
            fixture.verify()
        except Exception:
            print("Relay:", [(e[0], e[1], e[4], round(e[5], 3)) for e in fixture.events])
            raise
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
