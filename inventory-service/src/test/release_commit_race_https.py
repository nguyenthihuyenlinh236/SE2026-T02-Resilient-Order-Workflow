"""Canonical COMMIT/RELEASE owner contention against real HTTPS Gate."""
import argparse
import tempfile
import time
from pathlib import Path
from threading import Event
from concurrent.futures import ThreadPoolExecutor

from release_gate_https import ReleaseFixture
from forward_gate_https import require


def verify_race(f, commit_wins):
    f.seed()

    reserve_key = f"reserve:{f.order}:v1"
    reserve = f.intent("RESERVE", {
        "reservationId": f.reservation,
        "storeId": "STORE",
        "items": [{"sku": "SKU", "quantity": 3}]
    }, reserve_key)

    code, result = f.post(
        "/internal/v1/reservations", reserve_key, reserve
    )
    require(code == 200 and result["status"] == "RESERVED",
            f"Reserve failed: {code} {result}")

    original = f.verify_proof_intake(
        reserve, "RESERVE", reserve_key, result
    )

    f.seed_commit_prerequisites()

    commit_key = f"inventory:commit:{f.order}:{f.reservation}:v1"
    commit_path = f"/internal/v1/reservations/{f.reservation}/commit"
    release_path = f"/internal/v1/reservations/{f.reservation}/release"

    def commit_command():
        return f.intent("COMMIT", {
            "reservationId": f.reservation,
            "commitId": "COMMIT-1"
        }, commit_key)

    if commit_wins:
        winner = (commit_path, commit_key, commit_command())
        operation = "COMMIT"
    else:
        key, body = f.seed_release()
        winner = (release_path, key, body)
        operation = "RELEASE"

    accepted = Event()
    proceed = Event()
    requests = f.gate_requests

    def hook(command, decision):
        if command["operation"] == operation:
            require(decision["decision"] == "ACCEPTED",
                    f"Winner Gate rejected: {decision}")
            accepted.set()
            require(proceed.wait(3),
                    "Race coordination timed out")

    f.gate_response_hook = hook

    with ThreadPoolExecutor(max_workers=2) as pool:
        first = pool.submit(f.post, *winner)

        try:
            require(accepted.wait(5),
                    "Winner did not reach accepted Gate")

            if commit_wins:
                key, body = f.seed_release()
                loser = (release_path, key, body)
            else:
                loser = (commit_path, commit_key, commit_command())

            second = pool.submit(f.post, *loser)

            deadline = time.monotonic() + 1.0
            blocked = False

            while time.monotonic() < deadline:
                blocked = f.sql(f.inventory_db, """
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database()
                          AND cardinality(pg_blocking_pids(pid)) > 0
                    )
                """) == "t"

                if blocked:
                    break

                time.sleep(0.02)

            require(blocked,
                    "Competing transaction did not wait for guard")
        finally:
            proceed.set()

        a = first.result(timeout=10)
        b = second.result(timeout=10)

    require(a[0] == 200, f"Winner failed: {a}")
    require(b[0] == 409, f"Loser not rejected: {b}")
    require(f.gate_requests == requests + 1,
            "Losing operation reached Gate")

    stock = f.sql(f.inventory_db, """
        SELECT on_hand_quantity-reserved_quantity
            -sold_quantity-other_commitments,
            reserved_quantity,sold_quantity
        FROM inventory
    """)

    expected = "7|0|3" if commit_wins else "10|0|0"
    require(stock == expected, f"Unexpected stock: {stock}")

    for table in (
        "inventory_operations",
        "inventory_journal_proof_history"
    ):
        operations = f.sql(f.inventory_db, f"""
            SELECT operation FROM {table}
            ORDER BY operation
        """).splitlines()

        require(operations == sorted(["RESERVE", operation]),
                f"Unexpected {table}: {operations}")

    require(f.read_proof(reserve, "RESERVE") == original,
            "Historical Reserve proof changed")

    print(f"PASS canonical race: {operation} wins; "
          "loser blocked then rejected; one Gate/effect/proof",
          flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    args = parser.parse_args()

    for commit_wins in (True, False):
        with tempfile.TemporaryDirectory(prefix="release-race-") as folder:
            f = ReleaseFixture(args, Path(folder))
            f.release_enabled = True

            try:
                f.start()
                verify_race(f, commit_wins)
            finally:
                f.close()


if __name__ == "__main__":
    main()
