"""Crash only the fixture Inventory JVM after real Gate ACCEPTED, before PostgreSQL commit.

Build Order and Inventory Boot jars as in forward_gate_https.py. Run explicitly with
--pg-port PORT --pg-user USER [--psql PATH --openssl PATH] on disposable PostgreSQL.
Both databases, keys and processes are private to this run. No application fault flag.
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from http.client import RemoteDisconnected
import json
from pathlib import Path
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen

from forward_gate_https import quote as sql_quote, require
from reserve_http_response_loss import ReserveResponseLossFixture


class PrecommitFixture(ReserveResponseLossFixture):
    def wait_for_proof_lock(self, mode, granted):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            pid = self.sql(self.inventory_db, f"""
                SELECT pid FROM pg_locks WHERE database = (SELECT oid FROM pg_database
                    WHERE datname = current_database())
                  AND relation = 'inventory_journal_proof_history'::regclass
                  AND mode = {sql_quote(mode)} AND granted = {granted}
                """)
            if pid:
                return int(pid)
            time.sleep(0.03)
        raise AssertionError(f"Did not observe proof {mode}, granted={granted}")

    def crash_before_commit(self, path, key, command):
        # SHARE permits proof reads but blocks the INSERT after stock and journal writes.
        # Keep psql's transaction open via stdin until the owned JVM has really exited.
        lock = ["BEGIN", "SET LOCAL idle_in_transaction_session_timeout = '30s'",
                "LOCK inventory_journal_proof_history IN SHARE MODE"]
        args = [self.args.psql, "-X", "-w", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
                "-p", str(self.args.pg_port), "-U", self.args.pg_user, "-d", self.inventory_db,
                "-c", "; ".join(lock), "-f", "-"]
        previous = self.processes[-1]
        with subprocess.Popen(args, stdin=subprocess.PIPE) as holder, ThreadPoolExecutor(1) as worker:
            try:
                self.wait_for_proof_lock("ShareLock", True)
                pending = worker.submit(self.post, path, key, command)
                backend = self.wait_for_proof_lock("RowExclusiveLock", False)
                require(holder.poll() is None and not pending.done(), "Expected a live blocked Inventory request")
                previous.kill()
                previous.wait(timeout=10)
                try:
                    pending.result(timeout=10)
                except (RemoteDisconnected, ConnectionResetError, ssl.SSLEOFError):
                    pass
                else:
                    raise AssertionError("Caller received an HTTP response before the crash")
            finally:
                holder.communicate(b"ROLLBACK;\n", timeout=10)
                require(holder.returncode == 0, "Could not release the proof lock")

        self.boot("inventory-service", self.inventory_db, self.inventory_port, self.inventory_options)
        require(self.processes[-1].pid != previous.pid, "Expected a new Inventory JVM")
        require(self.sql(self.inventory_db, f"SELECT count(*) FROM pg_locks WHERE pid = {backend}") == "0",
                "The old transaction still holds locks")

    def lookup(self, key):
        path = "/internal/v1/inventory/operations/by-idempotency-key/" + quote(key, safe="")
        request = Request(f"https://localhost:{self.inventory_port}{path}", headers={
            "Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": "trace"})
        with urlopen(request, context=self.tls, timeout=5) as response:
            return json.load(response)

    def recover(self, operation, fields, path, key, status, expected_stock):
        command = self.intent(operation, fields, key)
        before = self.snapshot()
        start = len(self.decisions)
        self.crash_before_commit(path, key, command)
        require(len(self.decisions) == start + 1 and self.decisions[-1][1]["decision"] == "ACCEPTED",
                "Missing real Gate acceptance before crash")
        require(self.snapshot() == before, "Uncommitted Inventory changes survived restart")
        try:
            self.lookup(key)
        except HTTPError as error:
            require(error.code == 404 and json.load(error)["error"]["code"] == "OPERATION_NOT_FOUND",
                    "Unexpected lookup error after restart")
        else:
            raise AssertionError("Found a journal for an uncommitted effect")

        # The 404 is only an observation. The same live intent must pass a fresh Gate.
        code, result = self.post(path, key, command)
        require(code == 200 and result["status"] == status, "Same-key retry failed")
        accepted = self.sql(self.order_db, f"""
            SELECT count(*), count(DISTINCT invocation_id), count(DISTINCT target_transaction_id)
            FROM gate_invocations WHERE intent_id={sql_quote(command["intentId"])} AND decision='ACCEPTED'
            """)
        require(accepted == "2|2|2", "Retry did not obtain its own durable invocation and transaction")
        after = self.snapshot()
        journal = self.lookup(key)
        require(journal["responsePayload"] == result and journal["commandId"] == command["commandId"]
                and journal["intentId"] == command["intentId"], "Journal differs from the original command")
        require(self.post(path, key, command) == (200, result), "Replay changed the response")
        proof_result = result if operation == "RESERVE" else {"commitId": result["commitId"]}
        proof = self.verify_proof_intake(command, operation, key, proof_result)
        require(self.snapshot() == after and len(self.decisions) == start + 2, "Replay mutated state or called Gate")
        stock = self.sql(self.inventory_db, f"""
            SELECT on_hand_quantity - reserved_quantity - sold_quantity - other_commitments,
                   reserved_quantity, sold_quantity,
                   (SELECT count(*) FROM inventory_operations WHERE operation={sql_quote(operation)}),
                   (SELECT count(*) FROM inventory_journal_proof_history WHERE operation={sql_quote(operation)})
            FROM inventory WHERE sku='SKU' AND store_id='STORE'
            """)
        require(stock == expected_stock + "|1|1", f"Unexpected {operation} stock/journal/proof: {stock}")
        print(f"PASS {operation}: precommit JVM crash, rollback, fresh Gate, replay, stock/journal/proof={stock}")
        return command, proof

    def verify(self):
        self.seed()
        reserve, proof = self.recover("RESERVE", {"reservationId": "RES-1", "storeId": "STORE",
            "items": [{"sku": "SKU", "quantity": 3}]}, "/internal/v1/reservations",
            "reserve:ORD-1:v1", "RESERVED", "7|3|0")
        self.seed_commit_prerequisites()
        self.recover("COMMIT", {"reservationId": "RES-1", "commitId": "COMMIT-1"},
                     "/internal/v1/reservations/RES-1/commit", "inventory:commit:ORD-1:RES-1:v1",
                     "COMMITTED", "7|0|3")
        require(self.read_proof(reserve, "RESERVE") == proof, "Commit changed the Reserve proof")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    with tempfile.TemporaryDirectory(prefix="inventory-precommit-") as folder:
        fixture = PrecommitFixture(parser.parse_args(), Path(folder))
        try:
            fixture.start()
            fixture.verify()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
