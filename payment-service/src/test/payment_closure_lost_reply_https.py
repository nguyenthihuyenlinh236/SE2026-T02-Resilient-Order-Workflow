"""Opt-in #58 component fault. Build the two jars per forward_capture_https.py.

Run on a private PostgreSQL 16 cluster with --enable-loss --pg-user USER --pg-port PORT.
Reuses #56's seeded expired Order authority. No Payment result is seeded. One
unread owner reply, then forced JVM termination. No Gate fault or second Attempt.
"""
import argparse
import http.client
import json
from pathlib import Path
import sys
import tempfile
import time

sys.dont_write_bytecode = True
from payment_closure_order_https import ClosureFixture, canonical, require, uid


class LostClosureReply(ClosureFixture):
    def snapshot(self, case):
        # Each fixture owns fresh databases. Include xmin to catch identical rewrites.
        def rows(database, tables):
            parts = [f"'{table}', (SELECT jsonb_agg(to_jsonb(t) || jsonb_build_object('xid', xmin::text) "
                     f"ORDER BY to_jsonb(t)) FROM {table} t)" for table in tables]
            return json.loads(self.sql(database, "SELECT jsonb_build_object(" + ", ".join(parts) + ")"))

        payment = [table for table, _ in self.rows(case)]
        payment += ["payment_ledger", "operation_journal", "payment_evidence_delivery"]
        order = ["orders", "payment_obligations", "payment_attempts", "gate_invocations", "outbox_events"]
        return rows(self.payment_db, payment), rows(self.order_db, order)

    def lose_reply(self, case):
        stable = case["stable"]
        headers = {"Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": "trace",
                   "Content-Type": "application/json", "Idempotency-Key": case["key"],
                   "X-Command-Id": stable["commandId"], "X-Closure-Intent-Id": case["c_intent"],
                   "X-Closure-Command-Id": case["c_command"], "X-Closure-Request-Hash": case["k"]}
        body = canonical(dict(stable, generation=7, claimToken=case["claim"])).encode()
        client = http.client.HTTPSConnection("localhost", self.payment_port, context=self.tls, timeout=10)
        try:
            client.request("POST", "/internal/v1/operation-closures", body, headers)
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                if self.sql(self.payment_db, "SELECT count(*) FROM closure_journal") == "1":
                    return
                time.sleep(0.1)
            reply = client.getresponse()
            raise AssertionError(f"No commit, HTTP={reply.status}, calls={len(self.calls)}, "
                                 f"decisions={[d[0] for d in self.decisions]}, relay_errors={len(self.relay_errors)}")
        finally:
            # Deliberately never call getresponse(). The caller has no HTTP outcome.
            client.close()

    def verify(self):
        self.mode = "pass"
        self.decisions = []
        case = self.seed()
        s = case["stable"]
        path = "/internal/v1/operation-closures/" + s["closureId"]
        before = self.snapshot(case)
        token = self.inbound
        try:
            self.inbound = uid()
            require(self.request(case)[0] == 401, "Unauthorized POST")
        finally:
            self.inbound = token
        require(not self.calls and before == self.snapshot(case), "Unauthorized write")
        self.lose_reply(case)
        require(len(self.calls) == len(self.decisions) == 1 and not self.relay_errors
                and self.decisions[0][0] == 200 and self.decisions[0][1]["decision"] == "ACCEPTED",
                "Expected a single committed real Gate")
        for table, predicate in self.rows(case):
            expected = "0" if table == "payment_attempts" else "1"
            require(self.sql(self.payment_db, f"SELECT count(*) FROM {table} WHERE {predicate}") == expected,
                    f"Unexpected scoped count in {table}")
        require(self.sql(self.payment_db, f"""
            SELECT count(*) FROM closure_journal j JOIN closure_tombstones t
              USING (closure_id, obligation_id, operation, attempt_id, command_id, request_hash)
            WHERE j.status='NO_EFFECT' AND j.idempotency_key='{case["key"]}'
              AND j.obligation_id='{s["obligationId"]}' AND j.operation='CAPTURE'
              AND j.attempt_id='{s["attemptId"]}' AND j.command_id='{s["commandId"]}'
              AND t.closed_generation=7
            """) == "1", "Wrong tombstone scope or generation")
        committed = self.snapshot(case)
        payment, order = committed
        for table in ("payment_attempts", "payment_ledger", "operation_journal", "payment_evidence_delivery"):
            require(not payment[table], f"Unexpected rows in {table} (delivery off)")
        for table in ("orders", "payment_obligations", "payment_attempts"):
            require(order[table] == before[1][table], f"Unexpected Order change in {table}")
        require(not order["outbox_events"] and len(order["gate_invocations"]) == 1, "Outbox or Gate mismatch")
        require(len(payment["payment_proof_versions"]) == 1, "Unexpected version allocation")
        proof = json.loads(self.sql(self.payment_db, "SELECT snapshot FROM payment_closure_proof_history"))
        require(proof["resourceVersion"] == 1 and proof["closure"]["closureRequestHash"] == case["k"],
                "Invalid historical proof")
        old = self.processes[-1]
        require(old.poll() is None, "Payment exited before fault")
        old.kill()
        old.wait(timeout=10)
        self.boot("payment-service", self.payment_db, self.payment_port, self.payment_options)
        require(self.processes[-1].pid != old.pid and self.processes[-1].poll() is None, "No new Payment JVM")
        print(f"Payment restart pid={old.pid} -> {self.processes[-1].pid}")
        try:
            self.inbound = uid()
            require(self.request(case, path, get=True)[0] == 401, "Unauthorized historical GET")
            require(self.request(case)[0] == 401, "Unauthorized replay")
        finally:
            self.inbound = token
        status, response = self.request(case, path, get=True)
        require(status == 200 and response["status"] == "NO_EFFECT" and response["closureId"] == s["closureId"],
                "Lost result not recovered by GET")
        require(self.request(case) == (200, response), "Same-key retry changed recovered result")
        exact = (f"/internal/v1/journal-proofs/{s['intentId']}/versions/1"
                 f"?operation=CAPTURE&commandId={s['commandId']}")
        require(self.request(case, exact, get=True) == (200, proof), "Historical proof changed")
        require(len(self.calls) == 1 and not self.relay_errors and committed == self.snapshot(case),
                "Replay called Gate or changed persisted state")
        print("PASS lost Closure POST reply, new Payment JVM, GET/replay NO_EFFECT, Gate=1 version=1 "
              "tombstone=1 debit=0 delivery=0 Outbox=0")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--enable-loss", action="store_true")
    parser.add_argument("--pg-port", type=int)
    parser.add_argument("--pg-user")
    args = parser.parse_args()
    if not args.enable_loss:
        print("OFF: no fault, database or service started")
        return
    if not args.pg_port or not args.pg_user:
        parser.error("Supply private --pg-port and --pg-user")
    args.psql, args.openssl, args.integrated_authority = "psql", "openssl", False
    with tempfile.TemporaryDirectory(prefix="closure-loss-") as folder:
        fixture = LostClosureReply(args, Path(folder))
        try:
            version = int(fixture.sql("postgres", "SHOW server_version_num"))
            require(160000 <= version < 170000, "Requires PostgreSQL 16")
            print(f"PG={version} seed=#56-expired-CAPTURE generation=7 occurrences=1")
            fixture.start()
            fixture.verify()
        finally:
            fixture.close()
        require(all(p.poll() is not None for p in fixture.processes), "Leaked JVM")
        print("PASS cleanup: fixture databases dropped and JVMs stopped")


if __name__ == "__main__":
    main()
