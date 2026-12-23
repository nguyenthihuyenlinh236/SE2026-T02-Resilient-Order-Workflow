"""Closure Evidence recovery against real Order and Payment HTTPS.

Private PostgreSQL 16 only. Seeded Closure authority.
Not autonomous Order dispatch acceptance.
"""

import argparse
import json
import os
from pathlib import Path
import sys
import tempfile
import time

sys.dont_write_bytecode = True

from payment_evidence_scheduler_https import ScheduledFixture
from payment_closure_order_https import ClosureFixture
from forward_capture_https import require


class ClosureRecoveryFixture(ScheduledFixture):

    def seed_closure(self):
        case = ClosureFixture.seed(self)
        stable = case["stable"]
        self.cohort = stable["orderId"] + ":" + stable["attemptId"]
        return case

    def closure_snapshot(self, case):
        rows = ClosureFixture.rows(self, case)

        return {
            table: self.sql(
                self.payment_db,
                f"SELECT to_jsonb(t)::text FROM {table} t WHERE {where}"
            )
            for table, where in rows
        }

    def verify_closure_delivery(self):
        require(
            self.sql(self.payment_db, """
                SELECT count(*)
                FROM payment_evidence_delivery
                WHERE journal_id IS NULL
                  AND closure_original_intent_id IS NOT NULL
                  AND closure_resource_version = 1
                """) == "1",
            "Expected one exact Closure delivery"
        )

        require(
            self.sql(self.payment_db,
                     "SELECT count(*) FROM payment_ledger") == "0",
            "NO_EFFECT must not create a debit"
        )
    def proxy_server(self, cert, key):
        self.gate_proxy = ClosureFixture.proxy_server(
            self, cert, key
        )
        return super().proxy_server(cert, key)

    def closure_request(self, *args, **kwargs):
        return ClosureFixture.request(
            self, *args, **kwargs
        )

    def rows(self, case):
        return ClosureFixture.rows(self, case)

    def assert_empty(self, case):
        return ClosureFixture.assert_empty(self, case)

    def close(self):
        try:
            if hasattr(self, "gate_proxy"):
                self.gate_proxy.shutdown()
                self.gate_proxy.server_close()
        finally:
            self.release.set()
            super().close()

    def boot(self, service, database, port, options):
        options = dict(options)

        # Windows JVM requires the OS environment for Winsock.
        if os.name == "nt":
            for key in (
                "SystemRoot", "WINDIR", "SystemDrive",
                "PATH", "TEMP", "TMP", "USERPROFILE",
                "LOCALAPPDATA", "APPDATA", "COMSPEC"
            ):
                if key in os.environ:
                    options.setdefault(key, os.environ[key])

            require(
                bool(options.get("SystemRoot")),
                "Missing Windows SystemRoot"
            )

        if service == "order-service":
            options["ORDER_CLOSURE_ENABLED"] = "true"
        else:
            if not hasattr(self, "closure_case"):
                self.closure_case = self.seed_closure()

            options.update(
                PAYMENT_CAPTURE_CLOSURE_ENABLED="true",
                ORDER_INTERNAL_PAYMENT_TOKEN=self.outbound,
                PAYMENT_ORDER_GATE_ORIGIN=(
                    f"https://localhost:{self.gate_proxy.server_port}"
                ),
                PAYMENT_ORDER_GATE_CONNECT_TIMEOUT_MS="1000",
                PAYMENT_ORDER_GATE_TIMEOUT_MS="4000",
                PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED="true",
                PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT=self.cohort,
                SPRING_PROFILES_ACTIVE="payment-evidence-it",
            )

        super().boot(service, database, port, options)

    def start(self):
        super().start()

        self.sql(
            self.payment_db,
            "UPDATE payment_write_mode "
            "SET mode='CANONICAL' WHERE singleton"
        )

        self.mode = "normal"

        stable = self.closure_case["stable"]

        require(
            self.cohort ==
            stable["orderId"] + ":" + stable["attemptId"],
            "Closure cohort mismatch"
        )


    def await_state(self, expected, timeout=30):
        deadline = time.monotonic() + timeout

        while time.monotonic() < deadline:
            if self.state() == expected:
                return
            time.sleep(0.1)

        raise AssertionError(
            f"Expected {expected}, observed {self.state()}"
        )

    def scenario(self, crash):
        case = self.closure_case
        self.decisions = []
        self.mode = "pass"

        self.check_identity()

        status, response = self.closure_request(case)

        require(
            status == 200 and response["status"] == "NO_EFFECT",
            f"Closure failed: {status} {response}"
        )

        require(
            len(self.calls) == 1 and not self.relay_errors,
            f"Unexpected Gate calls/errors: {self.relay_errors}"
        )

        require(
            self.decisions[-1][0] == 200
            and self.decisions[-1][1]["decision"] == "ACCEPTED",
            "Gate did not accept Closure"
        )

        self.verify_closure_delivery()

        require(
            self.state() == "PENDING|POST|0",
            "Closure delivery was not atomically queued"
        )

        before = self.closure_snapshot(case)

        print("PASS Closure NO_EFFECT enqueue", flush=True)

        worker = self.worker()

        try:
            require(
                self.committed.wait(90),
                "No committed Order receipt"
            )

            require(
                self.state() == "IN_FLIGHT|POST|1",
                "Unexpected first claim"
            )

            if not crash:
                self.release.set()
                self.await_state("PENDING|GET|1", 10)

            worker.kill()
            worker.wait(timeout=15)

        finally:
            self.release.set()

        expected = (
            "IN_FLIGHT|POST|1"
            if crash else "PENDING|GET|1"
        )

        require(
            self.state() == expected,
            "Wrong persisted recovery state"
        )

        print(
            f"PASS persisted recovery state: {expected}",
            flush=True
        )

        replacement = self.worker()
        action = "POST" if crash else "GET"

        try:
            self.await_state(f"DELIVERED|{action}|2", 45)
        except AssertionError:
            for event in self.events:
                kind, status, response, body = event[:4]

                print(f"=== {kind} HTTP {status} ===")

                if kind == "POST":
                    print("POST envelope:")
                    print(json.dumps(
                        json.loads(body),
                        indent=2, sort_keys=True
                    ))

                print("Response:")
                print(json.dumps(
                    response,
                    indent=2, sort_keys=True,
                    default=str
                ))

            posts = [e for e in self.events if e[0] == "POST"]
            gets = [e for e in self.events if e[0] == "GET"]

            if posts and gets:
                sent = json.loads(posts[0][3])
                received = gets[0][2].get("evidence")

                if isinstance(received, dict):
                    print("=== FIELD DIFFERENCES ===")
                    for key in sorted(set(sent) | set(received)):
                        a = sent.get(key, "<MISSING>")
                        b = received.get(key, "<MISSING>")
                        if a != b:
                            print(f"{key}: POST={a!r}; GET={b!r}")
                else:
                    print("GET evidence object missing or invalid")

            raise

        require(
            replacement.poll() is None,
            "Replacement worker exited"
        )

        posts = [e for e in self.events if e[0] == "POST"]
        gets = [e for e in self.events if e[0] == "GET"]

        require(
            posts[0][1] == 202
            and posts[0][2]["disposition"] == "ACCEPTED",
            "Original POST was not accepted"
        )

        if crash:
            require(
                len(posts) == 2 and not gets
                and posts[1][2]["disposition"] == "DUPLICATE"
                and posts[0][3] == posts[1][3],
                "Reclaimed POST changed identity"
            )
        else:
            require(
                len(posts) == len(gets) == 1
                and gets[0][1] == 200
                and gets[0][2]["evidence"] == json.loads(posts[0][3]),
                "Exact GET confirmation mismatch"
            )

        require(
            self.sql(self.order_db,
                "SELECT count(*) FROM verified_evidence "
                "WHERE source_service='payment-service'") == "1",
            "Unexpected verified Evidence count"
        )

        require(
            self.sql(self.order_db,
                "SELECT count(*) FROM closure_evidence_bindings") == "1",
            "Unexpected Closure Evidence binding count"
        )

        require(
            before == self.closure_snapshot(case),
            "Immutable Closure records changed"
        )

        require(
            len(self.calls) == 1 and not self.relay_errors,
            "Recovery unexpectedly invoked Gate"
        )

        self.verify_closure_delivery()

        print(
            f"PASS Closure {action} recovery; "
            "binding=1 evidence=1 debit=0 history unchanged",
            flush=True
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    parser.add_argument("--case", choices=["post", "get"], required=True)
    parser.set_defaults(integrated_authority=True)
    args = parser.parse_args()

    for key in list(os.environ):
        if key.startswith((
            "SPRING_", "PAYMENT_", "ORDER_", "SERVER_",
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
            "_JAVA_OPTIONS", "FLYWAY_"
        )):
            del os.environ[key]

    with tempfile.TemporaryDirectory(
        prefix="closure-delivery-recovery-"
    ) as folder:
        fixture = ClosureRecoveryFixture(args, Path(folder))

        try:
            fixture.start()
            fixture.scenario(args.case == "post")
        except Exception:
            for log in sorted(Path(folder).glob("*.log")):
                print(f"\n=== {log.name} ===", flush=True)
                lines = log.read_text(
                    encoding="utf-8", errors="replace"
                ).splitlines()
                print("\n".join(lines[-180:]), flush=True)

            print("Gate errors:", getattr(fixture, "relay_errors", []))
            print("Relay events:", [
                (e[0], e[1]) for e in fixture.events
            ])
            raise
        finally:
            fixture.release.set()
            fixture.close()


if __name__ == "__main__":
    main()
