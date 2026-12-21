"""Opt-in PG16 + real Order/Payment HTTPS. Own one private disposable PG16 cluster per scenario."""
import argparse
import json
import os
from pathlib import Path
import sys
import secrets
import subprocess
import tempfile
from urllib.request import urlopen
from urllib.error import HTTPError
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

sys.dont_write_bytecode = True
from payment_evidence_order_https import PaymentDeliveryFixture, ROOT, require
from forward_capture_https import available_port


class ScheduledFixture(PaymentDeliveryFixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.committed = threading.Event()
        self.release = threading.Event()
        self.attempt = str(uuid.uuid4())
        self.cohort = "ORD-1:" + self.attempt
        self.container = None
        self.identity = None

    def start(self):
        # Only the harness knows the fresh SCRAM password. Do not accept an external port,
        # supplied login, pre-existing cluster or a marker read through application JDBC.
        self.args.pg_user = "fixture_" + secrets.token_hex(8)
        os.environ["PGPASSWORD"] = secrets.token_urlsafe(32)
        self.container = subprocess.check_output([
            "docker", "run", "--rm", "-d", "-p", "127.0.0.1::5432",
            "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_USER", "postgres:16-alpine"],
            env=dict(os.environ, POSTGRES_USER=self.args.pg_user, POSTGRES_PASSWORD=os.environ["PGPASSWORD"]),
            text=True, timeout=60).strip()
        address = subprocess.check_output(["docker", "port", self.container, "5432/tcp"],
                                          text=True, timeout=10).strip()
        require(address.startswith("127.0.0.1:"), "Non-private database mapping")
        self.args.pg_port = int(address.split(":")[1])
        for _ in range(100):
            if subprocess.run(["docker", "exec", self.container, "pg_isready", "-h", "127.0.0.1",
                               "-U", self.args.pg_user, "-d", "postgres"], capture_output=True,
                              timeout=5).returncode == 0:
                break
            time.sleep(.2)
        else:
            raise RuntimeError("Private PG did not start")
        super().start()

    def sql(self, database, query):
        result = subprocess.run(["docker", "exec", "-i", self.container, "psql", "-X", "-qAt",
                                 "-v", "ON_ERROR_STOP=1", "-U", self.args.pg_user, "-d", database],
                                input=query, text=True, capture_output=True, timeout=15)
        require(result.returncode == 0, "Private fixture SQL failed")
        return result.stdout.strip()

    def check_identity(self):
        identity = self.sql(self.payment_db, """
            SELECT system_identifier,d.oid,r.oid FROM pg_control_system(),pg_database d
              JOIN pg_roles r ON r.oid=d.datdba
            WHERE datname=current_database() AND rolname=current_user AND current_user=session_user
              AND NOT EXISTS (SELECT FROM pg_roles WHERE rolcanlogin AND rolname<>current_user)
              AND NOT EXISTS (SELECT FROM aclexplode(coalesce(datacl,acldefault('d',datdba)))
                              WHERE grantee<>datdba AND privilege_type='CONNECT')
            """).split("|")
        require(len(identity) == 3 and all(v.isdigit() for v in identity), "Database is not private")
        if self.identity is None:
            self.identity = identity
        require(identity == self.identity, "Database identity changed")

    def boot(self, service, database, port, options):
        if service == "order-service":
            # Both databases were just created in this container, before either Boot app migrates.
            for name in (self.payment_db, self.order_db):
                self.sql("postgres", f'REVOKE CONNECT ON DATABASE "{name}" FROM PUBLIC')
            self.check_identity()
            return super().boot(service, database, port, options)
        require(database == self.payment_db, "Unexpected Payment target")
        self.check_identity()
        root = ROOT / "payment-service" / "target"
        jar, = root.glob("*-SNAPSHOT.jar")
        launcher = "com.example.orderworkflow.payment.service.PaymentEvidenceSchedulerIntegrationTests$Launcher"
        command = ["java", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                   f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
                   "-Djavax.net.ssl.trustStorePassword=fixture-pass", f"-Dloader.path={root / 'test-classes'}",
                   "-Dloader.main=" + launcher, "-cp", str(jar),
                   "org.springframework.boot.loader.launch.PropertiesLauncher"]
        env = dict(options, SERVER_PORT=str(port), SERVER_ADDRESS="127.0.0.1",
                   SPRING_DATASOURCE_URL=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{database}",
                   SPRING_DATASOURCE_USERNAME=self.args.pg_user, SPRING_SQL_INIT_MODE="never",
                   SPRING_FLYWAY_ENABLED="true" if port == self.payment_port else "false",
                   MANAGEMENT_HEALTH_RABBIT_ENABLED="false")
        with (self.folder / f"payment-{port}.log").open("w") as log:
            proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT,
                                    cwd=self.folder, env=env, text=True)
        self.processes.append(proc)
        with proc.stdin:
            print(self.args.pg_port, database, self.args.pg_user, os.environ["PGPASSWORD"],
                  *self.identity, self.cohort, sep="\n", file=proc.stdin)
        deadline = time.monotonic() + 45
        while proc.poll() is None and time.monotonic() < deadline:
            try:
                with urlopen(f"https://127.0.0.1:{port}/actuator/health", context=self.tls, timeout=1):
                    return
            except (HTTPError, OSError):
                time.sleep(.2)
        raise RuntimeError("Pinned Payment JVM failed to start")

    def seed_send(self, order, obligation, saga, claim, command, attempt, ordinal, number):
        require(order == "ORD-1" and ordinal == 1, "Unexpected cohort")
        super().seed_send(order, obligation, saga, claim, command, self.attempt, ordinal, number)

    def close(self):
        try:
            super().close()
        finally:
            if self.container:
                subprocess.run(["docker", "stop", "-t", "5", self.container], check=True,
                               stdout=subprocess.DEVNULL, timeout=20)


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
        self.check_identity()
        self.seed_capture()
        wire = json.loads(self.request.read_text(encoding="utf-8"))
        require(self.cohort == wire["orderId"] + ":" + wire["attemptId"], "Cohort mismatch")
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
