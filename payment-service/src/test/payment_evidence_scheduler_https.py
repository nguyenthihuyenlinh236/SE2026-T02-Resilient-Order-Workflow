"""Opt-in PG16 + real Order/Payment HTTPS. Use a disposable loopback PostgreSQL cluster."""
import argparse
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

sys.dont_write_bytecode = True
from payment_evidence_order_https import PaymentDeliveryFixture, quote, require
from forward_capture_https import available_port


class ScheduledFixture(PaymentDeliveryFixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.committed = threading.Event()
        self.release = threading.Event()
        self.marker = str(uuid.uuid4())

    def proxy_server(self, cert, key):
        proxy = super().proxy_server(cert, key)
        fixture = self

        class LostReceipt(proxy.RequestHandlerClass):
            def send_response(self, code, message=None):
                if self.command == "POST" and code == 202 and not fixture.committed.is_set():
                    # The relay has already read the real Order response and recorded it.
                    fixture.committed.set()
                    fixture.release.wait(15)
                    self.close_connection = True
                    raise ConnectionAbortedError("fixture dropped first receipt")
                super().send_response(code, message)

            def handle(self):
                try:
                    super().handle()
                except ConnectionAbortedError:
                    pass

        proxy.RequestHandlerClass = LostReceipt
        return proxy

    def worker(self):
        options = dict(self.payment_options,
            SPRING_PROFILES_ACTIVE="payment-evidence-it",
            PAYMENT_EVIDENCE_DELIVERY_SCHEDULER_ENABLED="true",
            PAYMENT_EVIDENCE_DELIVERY_SCHEDULER_DATABASE=self.payment_db,
            PAYMENT_EVIDENCE_DELIVERY_SCHEDULER_FIXTURE_ID=self.marker,
            PAYMENT_EVIDENCE_DELIVERY_FIXTURE_SENDER_ENABLED="true",
            PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED="true",
            PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT=self.cohort,
            PAYMENT_EVIDENCE_DELIVERY_ORDER_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}",
            PAYMENT_EVIDENCE_DELIVERY_SSL_BUNDLE="evidence",
            SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_LOCATION=(self.folder / "trust.p12").as_uri(),
            SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_PASSWORD="fixture-pass",
            SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_TYPE="PKCS12",
            ORDER_INTERNAL_PAYMENT_TOKEN=self.outbound)
        self.boot("payment-service", self.payment_db, available_port(), options)
        return self.processes[-1]

    def state(self):
        return self.sql(self.payment_db, """
            SELECT state, coalesce(next_action,confirmation_source),attempt_count
            FROM payment_evidence_delivery
            """)

    def scenario(self, crash):
        require(self.payment_db in self.created_databases and self.payment_db != self.order_db,
                "Expected a dedicated fixture database")
        require(self.sql(self.payment_db, "SELECT current_database(),current_setting('server_version_num')::int/10000")
                == self.payment_db + "|16", "Wrong Payment database or PG version")
        self.seed_capture()
        wire = json.loads(self.request.read_text(encoding="utf-8"))
        self.cohort = wire["orderId"] + ":" + wire["attemptId"]
        marker = "payment-evidence-it:" + self.marker + ":" + self.cohort
        self.sql(self.payment_db, f'COMMENT ON DATABASE "{self.payment_db}" IS {quote(marker)}')
        workers = [self.worker(), self.worker()]
        with ThreadPoolExecutor(max_workers=1) as pool:
            # Existing test method only performs Capture and atomic enqueue, never delivery.
            capture = pool.submit(self.pump, "enqueueThroughRealCapture")
            try:
                require(self.committed.wait(90), "No committed Order receipt")
                require(self.state() == "IN_FLIGHT|POST|1", "Unexpected live claim")
                require(all(w.poll() is None for w in workers), "Worker exited")
                before = self.capture_snapshot()
                started = time.monotonic()
                for worker in workers:
                    if crash:
                        worker.kill()
                    else:
                        worker.terminate()
                for worker in workers:
                    worker.wait(timeout=15)
                elapsed = time.monotonic() - started
            finally:
                self.release.set()
            capture.result()
        expected = "IN_FLIGHT|POST|1" if crash else "PENDING|GET|1"
        require(self.state() == expected, "Wrong action persisted at shutdown")
        require(len([e for e in self.events if e[0] == "POST"]) == 1, "Live claim was stolen")
        replacement = self.worker()
        action = "POST" if crash else "GET"
        end = time.monotonic() + 30
        while self.state() != f"DELIVERED|{action}|2" and time.monotonic() < end:
            time.sleep(.2)
        require(self.state() == f"DELIVERED|{action}|2", "Replacement did not confirm")
        require(replacement.poll() is None, "Replacement exited")
        posts = [e for e in self.events if e[0] == "POST"]
        gets = [e for e in self.events if e[0] == "GET"]
        require(posts[0][2]["disposition"] == "ACCEPTED", "Original POST not accepted")
        if crash:
            require(len(posts) == 2 and not gets and posts[1][2]["disposition"] == "DUPLICATE"
                    and posts[0][3] == posts[1][3], "POST identity changed on reclaim")
        else:
            require(len(posts) == len(gets) == 1 and gets[0][1] == 200
                    and gets[0][2]["evidence"] == json.loads(posts[0][3]), "GET mismatch")
        require(sum(e[0] == "B0" for e in self.events) == 1, "Unexpected B0 count")
        require(self.sql(self.order_db, "SELECT count(*) FROM verified_evidence WHERE source_service='payment-service'")
                == "1", "Unexpected Evidence count")
        require(before == self.capture_snapshot() and
                self.sql(self.payment_db, "SELECT count(*) FROM payment_ledger WHERE direction='DEBIT'") == "1",
                "Payment effect or immutable history changed")
        print(f"PASS autonomous {action} recovery, workers=2, crash={crash}, process stop={elapsed:.3f}s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    parser.set_defaults(integrated_authority=True)
    args = parser.parse_args()
    for key in list(os.environ):
        if key.startswith(("SPRING_", "PAYMENT_", "ORDER_", "SERVER_", "JAVA_TOOL_OPTIONS",
                           "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "FLYWAY_")):
            del os.environ[key]
    for crash in (True, False):
        with tempfile.TemporaryDirectory(prefix="payment-scheduler-") as folder:
            fixture = ScheduledFixture(args, Path(folder))
            try:
                fixture.start()
                fixture.scenario(crash)
            finally:
                fixture.release.set()
                fixture.close()


if __name__ == "__main__":
    main()
