"""PG16/HTTPS legacy delivery recovery across V009 -> V012."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import time
from urllib.request import urlopen
from urllib.error import HTTPError

from payment_evidence_scheduler_https import ScheduledFixture
from payment_evidence_order_https import ROOT, require


OLD_ROOT = Path(r"D:\ROW-56-v009-cutover")


class CutoverFixture(ScheduledFixture):

    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.revision_root = OLD_ROOT
        self.payment_processes = []
        self.worker_count = 0
        self.initial_options = None

    def boot(self, service, database, port, options):
        if service != "payment-service":
            return super().boot(service, database, port, options)

        require(database == self.payment_db, "Unexpected database")
        self.check_identity()

        if self.initial_options is None:
            self.initial_options = dict(options)

        root = self.revision_root / "payment-service" / "target"
        jar, = root.glob("*-SNAPSHOT.jar")
        launcher = (
            "com.example.orderworkflow.payment.service."
            "PaymentEvidenceSchedulerIntegrationTests$Launcher"
        )

        command = [
            "java", "-XX:ActiveProcessorCount=2",
            "-XX:TieredStopAtLevel=1",
            "-Xms64m", "-Xmx512m",
            f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
            "-Djavax.net.ssl.trustStorePassword=fixture-pass",
            f"-Dloader.path={root / 'test-classes'}",
            "-Dloader.main=" + launcher,
            "-cp", str(jar),
            "org.springframework.boot.loader.launch.PropertiesLauncher"
        ]

        env = dict(
            options,
            SERVER_PORT=str(port),
            SERVER_ADDRESS="127.0.0.1",
            SPRING_DATASOURCE_URL=(
                f"jdbc:postgresql://127.0.0.1:"
                f"{self.args.pg_port}/{database}"
            ),
            SPRING_DATASOURCE_USERNAME=self.args.pg_user,
            SPRING_SQL_INIT_MODE="never",
            SPRING_FLYWAY_ENABLED=(
                "true" if port == self.payment_port else "false"
            ),
            MANAGEMENT_HEALTH_RABBIT_ENABLED="false"
        )

        for key in (
            "SystemRoot", "WINDIR", "SystemDrive", "PATH",
            "TEMP", "TMP", "USERPROFILE", "LOCALAPPDATA",
            "APPDATA", "COMSPEC"
        ):
            if key in os.environ:
                env.setdefault(key, os.environ[key])

        if os.name == "nt":
            require(bool(env.get("SystemRoot")), "Missing SystemRoot")

        version = "v009" if self.revision_root == OLD_ROOT else "v012"

        with (self.folder / f"{version}-{port}.log").open("w") as log:
            proc = subprocess.Popen(
                command, stdin=subprocess.PIPE,
                stdout=log, stderr=subprocess.STDOUT,
                cwd=self.folder, env=env, text=True
            )

        self.processes.append(proc)
        self.payment_processes.append(proc)

        with proc.stdin:
            print(
                self.args.pg_port, database, self.args.pg_user,
                os.environ["PGPASSWORD"], *self.identity,
                self.cohort, sep="\n", file=proc.stdin
            )

        deadline = time.monotonic() + 60
        while proc.poll() is None and time.monotonic() < deadline:
            try:
                with urlopen(
                    f"https://127.0.0.1:{port}/actuator/health",
                    context=self.tls, timeout=1
                ):
                    print(f"PASS boot {version}, pid={proc.pid}")
                    return
            except (HTTPError, OSError):
                time.sleep(.2)

        raise RuntimeError(f"{version} Payment JVM failed to start")

    def pump(self, method, previous=None):
        from types import FunctionType

        original = super().pump.__func__
        namespace = dict(original.__globals__)
        namespace["ROOT"] = self.revision_root

        selected = FunctionType(
            original.__code__, namespace, original.__name__,
            original.__defaults__, original.__closure__
        )

        print(f"Capture producer root={self.revision_root}", flush=True)
        return selected(self, method, previous)

    def schema_version(self):
        return self.sql(self.payment_db, """
            SELECT max(version::integer)
            FROM flyway_schema_history
            WHERE success AND version IS NOT NULL
        """)

    def legacy_snapshot(self, upgraded=False):
        expression = (
            "(to_jsonb(d)-'delivery_id'"
            "-'closure_original_intent_id'"
            "-'closure_resource_version')"
            if upgraded else "to_jsonb(d)"
        )
        return self.sql(self.payment_db, f"""
            SELECT {expression}::text
            FROM payment_evidence_delivery d
            ORDER BY journal_id
        """)

    def cutover(self):
        require(self.schema_version() == "9", "Expected V009")
        require(self.state() == "IN_FLIGHT|POST|1",
                "Expected persisted legacy claim")

        # Parent scenario has already killed both old scheduler workers.
        require(len(self.payment_processes) == 3,
                "Unexpected old Payment process count")
        require(all(p.poll() is not None
                    for p in self.payment_processes[1:]),
                "Old scheduler still running")

        for proc in self.payment_processes:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=15)

        require(all(p.poll() is not None
                    for p in self.payment_processes),
                "Old Payment process still alive")

        print("PASS all V009 Payment JVMs stopped")

        self.check_identity()
        before = self.legacy_snapshot()
        effects = self.capture_snapshot()

        self.revision_root = ROOT

        # Restart B0 on the original port; Flyway runs before worker startup.
        self.boot(
            "payment-service", self.payment_db,
            self.payment_port, self.initial_options
        )

        self.check_identity()
        require(self.schema_version() == "12", "Expected V012")
        require(before == self.legacy_snapshot(upgraded=True),
                "Legacy delivery changed during migration")
        require(effects == self.capture_snapshot(),
                "Capture effect or proof changed during migration")

        require(self.sql(self.payment_db, """
            SELECT count(*) FROM payment_evidence_delivery
            WHERE delivery_id=journal_id
              AND closure_original_intent_id IS NULL
              AND closure_resource_version IS NULL
        """) == "1", "Legacy identity mismatch")

        print("PASS V009 -> V012, same DB, legacy snapshot unchanged")

    def worker(self):
        self.worker_count += 1
        if self.worker_count == 3:
            self.cutover()
        return super().worker()

    def scenario(self, crash=True):
        require(self.schema_version() == "9", "Initial schema not V009")

        super().scenario(True)

        require(self.schema_version() == "12", "Final schema not V012")
        require(self.worker_count == 3, "Unexpected worker count")
        require(self.sql(self.payment_db, """
            SELECT count(*) FROM payment_evidence_delivery
            WHERE state='DELIVERED'
              AND delivery_id=journal_id
              AND claim_token IS NULL
              AND lease_until IS NULL
              AND confirmation_source='POST'
              AND receipt_disposition='DUPLICATE'
              AND attempt_count=2
        """) == "1", "Final delivery mismatch")

        print("PASS V009 STOP -> V012 MIGRATE -> POST RECOVERY")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    parser.set_defaults(integrated_authority=True)
    args = parser.parse_args()

    for key in list(os.environ):
        if key.startswith((
            "SPRING_", "PAYMENT_", "ORDER_", "SERVER_",
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
            "_JAVA_OPTIONS", "FLYWAY_"
        )):
            del os.environ[key]

    with tempfile.TemporaryDirectory(prefix="payment-cutover-") as folder:
        fixture = CutoverFixture(args, Path(folder))
        try:
            fixture.start()
            fixture.scenario()
        except Exception:
            for log in Path(folder).glob("*.log"):
                print(f"\n===== {log.name} =====")
                print("\n".join(log.read_text(
                    encoding="utf-8", errors="replace"
                ).splitlines()[-120:]))
            raise
        finally:
            fixture.release.set()
            fixture.close()


if __name__ == "__main__":
    main()
