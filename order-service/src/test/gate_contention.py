"""AC-13.3: block a real Gate before its decision, then retry while both Payment B0 slots are busy."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import json
import os
from pathlib import Path
import select
import subprocess
import sys
import tempfile
from time import monotonic
import traceback
from types import SimpleNamespace
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from joint_evidence_delivery import (ROOT, HoldInventory, Inventory, Payment, envelope, intake,
                                     report, require)


@contextmanager
def locked_order(inv):
    # Keep the same psql transaction open until the destination answers. EOF also rolls it back.
    proc = subprocess.Popen(["docker", "exec", "-i", inv.args.container, "psql", "-XqAt",
                             "-v", "ON_ERROR_STOP=1", "-U", inv.args.pg_user, "-d", inv.order_db],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    try:
        proc.stdin.write("BEGIN; SELECT pg_backend_pid() FROM orders WHERE order_id='ORD-1' FOR UPDATE;\n")
        proc.stdin.flush()
        require(select.select([proc.stdout], [], [], 5)[0], "Order lock not acquired")
        yield int(proc.stdout.readline())
    finally:
        proc.stdin.close()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
            raise
        finally:
            proc.stdout.close()
        require(proc.returncode == 0, "Blocker failed")


def rollback_before_decision(inv, reserve, key):
    def state():
        return (inv.order_authority_snapshot(), inv.snapshot(),
                inv.sql(inv.inventory_db, "SELECT count(*) FROM inventory_evidence_delivery"),
                inv.sql(inv.order_db, "SELECT jsonb_agg(to_jsonb(v) ORDER BY evidence_id) FROM verified_evidence v"))

    before = state()
    require(before[2] == "0", "Unexpected prior delivery")
    with ThreadPoolExecutor(1) as pool, locked_order(inv) as blocker:
        start = monotonic()
        pending = pool.submit(reserve)
        # Observe the actual lock chain. Do not assume a timeout merely because the HTTP result is 503.
        while not pending.done() and monotonic() - start < 5:
            # Sample both sides together inside the 200 ms F01 lock window. The blocker
            # PID belongs to this test's Order connection, never a business service.
            if inv.sql(inv.inventory_db, f"""
                    SELECT EXISTS(SELECT FROM pg_stat_activity WHERE wait_event_type='Lock'
                                   AND {blocker}=ANY(pg_blocking_pids(pid)))
                       AND EXISTS(SELECT FROM pg_locks l JOIN pg_stat_activity a USING(pid)
                                  WHERE a.datname=current_database() AND a.xact_start IS NOT NULL
                                    AND l.granted AND l.relation='inventory'::regclass AND l.mode='RowShareLock')
                    """) == "t":
                break
        else:
            raise AssertionError("Gate wait with Inventory transaction not observed")
        status, _ = pending.result(timeout=10)
        report("Reserve", status, "Gate", [code for code, _ in inv.decisions],
               "elapsed_ms", round(1000 * (monotonic() - start)))
        require(status == 503 and len(inv.decisions) == 1, "Reserve did not fail closed")
        code, reply = inv.decisions[0]
        # Like httpsDenialsAndLockFailureFailClosedWithoutMutatingAuthority, distinguish
        # the two infrastructure translations. Never treat a generic 500 as proof of timeout.
        log = (inv.folder / "order-service.log").read_text(encoding="utf-8", errors="replace")
        lock_timeout = "canceling statement due to lock timeout" in log
        report("Lock timeout marker", lock_timeout, "retryable", reply.get("error", {}).get("retryable") is True)
        require(lock_timeout and (code, reply["error"]["code"]) in
                {(500, "INTERNAL_SERVER_ERROR"), (503, "SERVICE_UNAVAILABLE")}, "Unexpected Gate failure")
    url = f"https://localhost:{inv.inventory_port}/internal/v1/inventory/operations/by-idempotency-key/{key}"
    query = Request(url, headers={"Authorization": "Bearer " + inv.inbound, "X-Correlation-Id": "trace"})
    try:
        with urlopen(query, context=inv.tls, timeout=5):
            raise AssertionError("Unexpected completed Reserve")
    except HTTPError as error:
        with error:
            require(error.code == 404 and json.load(error)["error"]["code"] == "OPERATION_NOT_FOUND",
                    "Unexpected operation query result")
    # A missing query result is not NO_EFFECT. Check the actual transaction outcome independently.
    require(state() == before, "Failed Gate changed authority, stock, journal, proof or delivery")
    report("PASS blocked Gate, destination transaction observed, no decision or effect")


def retry_during_lookup(inv, pay, reserve, proof):
    # The integrated Payment relay reads this marker when its callback barrier is active.
    (pay.folder / "concurrent-b0.port").write_text(str(pay.payment_port), encoding="utf-8")
    hold = HoldInventory()  # #174 two-slot barrier, applied to Payment here
    pay.callback_barrier = hold
    previous = pay.capture_snapshot()
    start = len(pay.events)
    with ThreadPoolExecutor(4) as pool:
        pending = [pool.submit(intake, pay, proof) for _ in range(2)]
        try:
            hold.arrived.wait(5)
            overflow = pool.submit(intake, pay, proof)
            retry = pool.submit(reserve)
            require(overflow.result(5)[0] == 503, "Payment overflow must fail closed")
            code, result = retry.result(5)
            require(code == 200 and result["status"] == "RESERVED" and len(inv.decisions) == 2
                    and inv.decisions[-1][1]["decision"] == "ACCEPTED", "Gate starved")
            require(not any(f.done() for f in pending), "Reserve did not overlap B0 waits")
        finally:
            hold.release.wait(5)
            pay.callback_barrier = None
        receipts = [f.result(5) for f in pending]
    require(all(code == 202 for code, _ in receipts)
            and sorted(row["disposition"] for _, row in receipts) == ["ACCEPTED", "DUPLICATE"]
            and receipts[0][1]["receivedAt"] == receipts[1][1]["receivedAt"]
            and [e[:2] for e in pay.events[start:]] == [("B0", 200), ("B0", 200)]
            and pay.capture_snapshot() == previous, "Proof completion or callback count")
    require(inv.sql(inv.order_db, """
        SELECT count(*)=1 AND bool_and(decision='ACCEPTED') FROM gate_invocations
        WHERE intent_id IN (SELECT intent_id FROM saga_intents WHERE operation='RESERVE')
        """) == "t" and inv.sql(inv.inventory_db, """
        SELECT (SELECT count(*) FROM reservations)=1 AND (SELECT count(*) FROM inventory_operations)=1
           AND (SELECT count(*) FROM inventory_journal_proof_history)=1
           AND (SELECT count(*) FROM inventory_evidence_delivery)=1
        """) == "t", "Retry duplicated durable records")
    report("PASS Payment B0 saturation, concurrent Gate progress, one Reserve and one enqueue")


def verify(inv, pay):
    inv.seed()
    key = "reserve:ORD-1:v1"
    command = inv.intent("RESERVE", {"reservationId": inv.reservation, "storeId": "STORE",
                                     "items": [{"sku": "SKU", "quantity": 3}]}, key)

    def reserve():
        return inv.post("/internal/v1/reservations", key, command)

    pay.seed_delivery(2)
    capture = json.loads(pay.request.read_text(encoding="utf-8"))
    proof = envelope(pay, capture, "CAPTURE", pay.capture_key, pay.payment_port)
    rollback_before_decision(inv, reserve, key)
    retry_during_lookup(inv, pay, reserve, proof)
    # A subsequent first lookup must still get a slot. No sender or recovery schedule is started.
    reserve_proof = envelope(inv, command, "RESERVE", key, inv.inventory_port)
    code, receipt = intake(inv, reserve_proof)
    require(code == 202 and receipt["disposition"] == "ACCEPTED", "Inventory B0 unavailable after contention")
    report("PASS subsequent Inventory proof")


def close_owners(pay, inv):
    primary = sys.exc_info()[1]
    first = None
    for owner in (pay, inv):
        try:
            owner.close()
        except Exception as error:
            report("Owner cleanup failed", type(owner).__name__, type(error).__name__)
            if first is None:
                first = error
    if primary is None and first is not None:
        raise first


def main():
    os.chdir(ROOT)
    args = SimpleNamespace(container=sys.argv[1], pg_port=int(sys.argv[2]), pg_user=sys.argv[3],
                           openssl="openssl", maven_repo=None, integrated_authority=True)
    with tempfile.TemporaryDirectory() as tmp:
        inv, pay = Inventory(args, Path(tmp)), Payment(args, Path(tmp))
        inv.payment = pay
        try:
            inv.start()
            verify(inv, pay)
        finally:
            close_owners(pay, inv)
        require(inv.sql("postgres", "SELECT count(*) FROM pg_database WHERE datname LIKE 'gate_%'") == "0",
                "Fixture databases remain")
        report("PASS databases removed")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # SQL, request and owner exceptions may include credentials. Report locations only.
        for frame in traceback.extract_tb(error.__traceback__):
            report(Path(frame.filename).name, frame.name, frame.lineno)
        report("Gate fixture failure", type(error).__name__)
        sys.exit(1)
