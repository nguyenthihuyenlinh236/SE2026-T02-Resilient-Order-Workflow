"""Canonical RELEASE over real Inventory and Order HTTPS with PostgreSQL 16."""
import argparse
import hashlib
import tempfile
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
import json
from urllib.request import Request, urlopen

from forward_gate_https import Fixture, canonical, quote, require, uid


class ReleaseFixture(Fixture):
    release_enabled = False

    def boot(self, service, database, port, options):
        options = dict(options)

        if service == "order-service":
            options.update({
                "ORDER_EVIDENCE_PROOF_SSL_BUNDLE": "inventory",
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_LOCATION":
                    (self.folder / "trust.p12").as_uri(),
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_PASSWORD":
                    "fixture-pass",
                "SPRING_SSL_BUNDLE_JKS_INVENTORY_TRUSTSTORE_TYPE":
                    "PKCS12"
            })
        else:
            options["INVENTORY_CANONICAL_RELEASE_ENABLED"] = (
                "true" if self.release_enabled else "false"
            )

        super().boot(service, database, port, options)

    def seed_release(self):
        intent, command = uid(), uid()

        key = (
            f"inventory:release:{self.order}:"
            f"{self.reservation}:v1"
        )

        payload = dict(
            operation="RELEASE",
            orderId=self.order,
            reservationId=self.reservation,
            intentId=intent,
            commandId=command
        )

        digest = hashlib.sha256(canonical([
            "RELEASE", self.order, self.reservation,
            intent, command
        ]).encode()).hexdigest()

        self.sql(self.order_db, f"""
            BEGIN;

            UPDATE orders SET status='EXPIRING',
                expire_at=now()-interval '1 second',
                created_at=now()-interval '10 minutes'
            WHERE order_id='{self.order}';

            UPDATE sagas SET branch='EXPIRY',
                forward_dispatch_open=false,
                current_operation='RELEASE'
            WHERE saga_id='{self.saga}';

            INSERT INTO saga_intents(
                intent_id,saga_id,operation,command_id,
                idempotency_key,request_payload,saga_payload,
                payload_hash,hash_schema_version,
                issued_generation,dispatch_generation,
                dispatch_authorized_at,status
            ) VALUES (
                '{intent}','{self.saga}','RELEASE','{command}',
                {quote(key)},{quote(canonical(payload))}::jsonb,
                '{{}}','{digest}','canonical-v1',
                7,7,now(),'DISPATCH_AUTHORIZED'
            );

            COMMIT;
        """)

        body = dict(
            orderId=self.order,
            intentId=intent,
            commandId=command,
            correlationId="trace",
            claimToken=self.claim,
            generation=7,
            payloadHash=digest
        )

        return key, body

    def snapshot(self):
        return (
            super().snapshot(),
            self.sql(self.inventory_db, """
                SELECT jsonb_build_array(
                    (SELECT jsonb_agg(to_jsonb(p)
                        ORDER BY to_jsonb(p)::text)
                     FROM inventory_proof_versions p),
                    (SELECT jsonb_agg(to_jsonb(d)
                        ORDER BY to_jsonb(d)::text)
                     FROM inventory_evidence_delivery d)
                )
            """)
        )

    def verify(self):
        self.seed()

        reserve_key = f"reserve:{self.order}:v1"
        reserve = self.intent(
            "RESERVE",
            {
                "reservationId": self.reservation,
                "storeId": "STORE",
                "items": [{"sku": "SKU", "quantity": 3}]
            },
            reserve_key
        )

        code, result = self.post(
            "/internal/v1/reservations",
            reserve_key, reserve
        )

        require(code == 200 and result["status"] == "RESERVED",
                f"Reserve setup failed: {code} {result}")

        reserve_proof = self.verify_proof_intake(
            reserve, "RESERVE", reserve_key, result
        )

        key, body = self.seed_release()
        path = f"/internal/v1/reservations/{self.reservation}/release"

        before = self.snapshot()
        decisions = len(self.decisions)

        code, response = self.post(path, key, body)

        require(code == 409,
                f"Default OFF: {code} {response}")
        require(self.snapshot() == before
                and len(self.decisions) == decisions,
                "Default OFF mutated Inventory or reached Order")

        print("PASS RELEASE default OFF", flush=True)

        self.release_enabled = True
        self.restart_inventory()

        before = self.snapshot()
        decisions = len(self.decisions)

        code, response = self.post(
            path, key, dict(body, generation=6)
        )

        require(code == 409,
                f"Stale generation: {code} {response}")
        require(self.snapshot() == before,
                "Stale generation mutated Inventory")
        require(len(self.decisions) == decisions + 1
                and self.decisions[-1][1]["decision"] == "DENIED",
                "Missing real stale-generation denial")

        print("PASS RELEASE stale generation", flush=True)
        before = self.snapshot()
        requests = self.gate_requests

        for order, reservation, expected in (
            ("ORD-WRONG", self.reservation, 409),
            (self.order, "RES-MISSING", 404)
        ):
            candidate = dict(body, orderId=order)
            candidate["payloadHash"] = hashlib.sha256(canonical([
                "RELEASE", order, reservation,
                candidate["intentId"], candidate["commandId"]
            ]).encode()).hexdigest()

            candidate_key = f"inventory:release:{order}:{reservation}:v1"
            candidate_path = f"/internal/v1/reservations/{reservation}/release"

            code, response = self.post(
                candidate_path, candidate_key, candidate
            )

            require(code == expected,
                    f"Invalid RELEASE target: {code} {response}")
            require(self.gate_requests == requests,
                    "Invalid target reached Gate")
            require(self.snapshot() == before,
                    "Invalid target mutated Inventory")

        print("PASS RELEASE wrong Order and missing reservation",
              flush=True)
        import subprocess

        before = self.snapshot()
        decisions = len(self.decisions)

        requests = getattr(self, "gate_requests", 0)

        locker = subprocess.Popen(
            [
                self.args.psql, "-X", "-qAt",
                "-h", "127.0.0.1",
                "-p", str(self.args.pg_port),
                "-U", self.args.pg_user,
                "-d", self.inventory_db,
                "-v", "ON_ERROR_STOP=1"
            ],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            text=True
        )

        try:
            locker.stdin.write(
                "BEGIN;\n"
                "SELECT sku FROM inventory "
                "WHERE store_id='STORE' AND sku='SKU' "
                "FOR UPDATE;\n"
            )
            locker.stdin.flush()

            require(locker.stdout.readline().strip() == "SKU",
                    "SKU lock was not acquired")

            code, response = self.post(path, key, body)

            require(code == 503,
                    f"SKU contention: {code} {response}")
            require(getattr(self, "gate_requests", 0) == requests,
                    "HTTP Gate request occurred before SKU lock admission")
            require(len(self.decisions) == decisions,
                    "Gate decision occurred before SKU lock admission")
            require(self.snapshot() == before,
                    "SKU contention changed Inventory")

        finally:
            locker.terminate()
            locker.wait(timeout=10)

        print("PASS RELEASE SKU contention rollback before Gate",
              flush=True)

        before = self.snapshot()

        for mode in ("timeout", "drop"):
            self.mode = mode
            count = len(self.decisions)
            code, response = self.post(path, key, body)

            require(code == 503,
                    f"{mode}: {code} {response}")
            require(self.snapshot() == before,
                    f"{mode}: owner rollback failed")

            if mode == "timeout":
                require(len(self.decisions) == count,
                        "Timeout reached Order")
            else:
                require(len(self.decisions) == count + 1
                        and self.decisions[-1][1]["decision"] == "ACCEPTED",
                        "Missing lost ACCEPTED")

        lost = self.decisions[-1][1]["invocationId"]
        lost_target = self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(lost)} AND decision='ACCEPTED'
        """)
        require(bool(lost_target), "Lost decision not durable")

        self.mode = "pass"
        count = len(self.decisions)
        barrier = Barrier(2)

        def concurrent_release():
            barrier.wait(timeout=5)
            return self.post(path, key, body)

        with ThreadPoolExecutor(max_workers=2) as pool:
            first = pool.submit(concurrent_release)
            second = pool.submit(concurrent_release)
            a = first.result(timeout=20)
            b = second.result(timeout=20)

        require(a == b and a[0] == 200
                and a[1]["status"] == "RELEASED",
                f"Concurrent RELEASE mismatch: {a}, {b}")

        require(len(self.decisions) == count + 1
                and self.decisions[-1][1]["decision"] == "ACCEPTED",
                "Concurrent RELEASE did not use exactly one Gate decision")

        retry = self.decisions[-1][1]["invocationId"]
        retry_target = self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(retry)} AND decision='ACCEPTED'
        """)
        require(retry != lost and retry_target
                and retry_target != lost_target,
                "Retry reused lost Gate identity")

        result = a[1]

        journal_count = self.sql(self.inventory_db, """
            SELECT count(*) FROM inventory_operations
            WHERE operation='RELEASE'
        """)
        proof_count = self.sql(self.inventory_db, """
            SELECT count(*) FROM inventory_journal_proof_history
            WHERE operation='RELEASE'
        """)
        require(journal_count == proof_count == "1",
                "Concurrent RELEASE duplicated journal or proof")

        print("PASS RELEASE timeout, lost ACCEPTED, rollback, "
              "fresh concurrent retry, one Gate/journal/proof", flush=True)

        require(set(result) == {
            "reservationId", "orderId", "status", "releasedAt"
        }, f"Unexpected RELEASE response: {result}")

        require(result["reservationId"] == self.reservation
                and result["orderId"] == self.order
                and result["releasedAt"],
                "Invalid RELEASE response binding")

        stock = self.sql(self.inventory_db, """
            SELECT on_hand_quantity-reserved_quantity
                -sold_quantity-other_commitments,
                reserved_quantity,sold_quantity
            FROM inventory
        """)

        require(stock == "10|0|0",
                f"Unexpected stock after RELEASE: {stock}")

        guard = self.sql(self.inventory_db, f"""
            SELECT cancellation_recorded
            FROM inventory_order_guards
            WHERE order_id='{self.order}'
        """)

        require(guard == "t", "Missing cancellation guard")

        after = self.snapshot()
        decisions = len(self.decisions)

        replay_requests = self.gate_requests
        release_proof = self.read_proof(body, "RELEASE")

        require(release_proof["result"] == result
                and release_proof["commandKey"] == key
                and release_proof["resourceVersion"] == 1
                and release_proof["commandPayloadHash"] == body["payloadHash"],
                "Invalid RELEASE proof before replay campaign")

        for replay_number in range(1, 11):
            require(self.post(path, key, body) == (200, result),
                    f"RELEASE replay {replay_number}: response changed")

            require(self.read_proof(body, "RELEASE") == release_proof,
                    f"RELEASE replay {replay_number}: proof changed")

            require(self.read_proof(reserve, "RESERVE") == reserve_proof,
                    f"RELEASE replay {replay_number}: Reserve proof changed")

            require(self.snapshot() == after,
                    f"RELEASE replay {replay_number}: Inventory mutated")

            require(self.gate_requests == replay_requests
                    and len(self.decisions) == decisions,
                    f"RELEASE replay {replay_number}: unexpected Gate call")

            print(f"PASS canonical RELEASE replay {replay_number}/10",
                  flush=True)

        print("PASS canonical RELEASE 10/10 immutable replays, "
              "zero additional Gate requests/decisions, "
              "unchanged Inventory and historical proofs", flush=True)

        require(self.post(
            path, key,
            dict(body, generation=8, claimToken=uid())
        ) == (200, result), "Takeover replay changed response")

        require(self.snapshot() == after
                and len(self.decisions) == decisions,
                "Takeover replay mutated Inventory or reached Order")

        changed = dict(body, commandId=uid())
        changed["payloadHash"] = hashlib.sha256(canonical([
            "RELEASE", self.order, self.reservation,
            changed["intentId"], changed["commandId"]
        ]).encode()).hexdigest()

        code, response = self.post(path, key, changed)
        require(code == 409,
                f"Changed identity: {code} {response}")
        require(self.snapshot() == after
                and len(self.decisions) == decisions,
                "Changed identity mutated Inventory or reached Order")

        self.restart_inventory()

        require(self.post(path, key, body) == (200, result),
                "Restart replay changed original response")
        require(self.snapshot() == after
                and len(self.decisions) == decisions,
                "Restart replay mutated Inventory or reached Order")

        require(self.read_proof(reserve, "RESERVE") == reserve_proof,
                "RELEASE changed historical Reserve proof")

        print("PASS RELEASE stock, guard, conflict, takeover, "
              "restart replay and historical Reserve proof", flush=True)

        self.release_enabled = False
        self.restart_inventory()

        require(self.post(path, key, body) == (200, result),
                "Flag OFF blocked immutable RELEASE replay")
        require(self.snapshot() == after
                and len(self.decisions) == decisions,
                "Flag OFF replay mutated Inventory or reached Gate")

        print("PASS RELEASE flag-OFF immutable replay", flush=True)
        from urllib.error import HTTPError

        requests = self.gate_requests

        for token in (None, "invalid-fixture-token"):
            headers = {
                "Content-Type": "application/json",
                "X-Command-Id": body["commandId"],
                "X-Correlation-Id": "trace",
                "Idempotency-Key": key
            }

            if token is not None:
                headers["Authorization"] = f"Bearer {token}"

            request = Request(
                f"https://localhost:{self.inventory_port}{path}",
                canonical(body).encode(),
                headers
            )

            try:
                with urlopen(request, context=self.tls, timeout=10):
                    raise AssertionError("Unauthenticated replay succeeded")
            except HTTPError as error:
                require(error.code in (401, 403),
                        f"Unexpected auth response: {error.code}")

            require(self.snapshot() == after,
                    "Unauthenticated replay mutated Inventory")
            require(self.gate_requests == requests,
                    "Unauthenticated replay reached Gate")

        print("PASS RELEASE authentication before immutable replay",
              flush=True)

        proof = self.read_proof(body, "RELEASE")
        require(len(proof) == 20 and proof["result"] == result
                and proof["commandKey"] == key
                and proof["resourceVersion"] == 1
                and proof["commandPayloadHash"] == body["payloadHash"],
                "Invalid exact RELEASE proof")

        envelope = {
            k: v for k, v in proof.items()
            if k not in ("result", "commandKey", "closure", "tombstone")
        }
        preimage = {
            k: v for k, v in envelope.items() if k != "evidenceHash"
        }
        require(len(envelope) == 16
                and hashlib.sha256(canonical(preimage).encode()).hexdigest()
                == envelope["evidenceHash"],
                "Invalid RELEASE Evidence hash")

        def submit_evidence():
            request = Request(
                f"https://localhost:{self.order_port}/internal/v1/saga/evidence",
                canonical(envelope).encode(),
                {
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {self.outbound}",
                    "X-Command-Id": body["commandId"],
                    "X-Correlation-Id": "trace",
                    "Idempotency-Key":
                        f"evidence:inventory-service:RELEASE:{proof['evidenceId']}:v1"
                }
            )
            with urlopen(request, context=self.tls, timeout=15) as response:
                return response.status, json.load(response)

        code, first = submit_evidence()
        require(code == 202 and first["disposition"] == "ACCEPTED"
                and first["evidenceId"] == proof["evidenceId"],
                f"RELEASE intake failed: {first}")

        code, duplicate = submit_evidence()
        require(code == 202 and duplicate["disposition"] == "DUPLICATE"
                and duplicate["evidenceId"] == first["evidenceId"]
                and duplicate["receivedAt"] == first["receivedAt"],
                f"RELEASE duplicate receipt mismatch: {duplicate}")

        covered = self.sql(self.order_db, f"""
            SELECT count(*) FROM covered_order_evidence
            WHERE intent_id='{body["intentId"]}'
        """)
        require(covered == "1", "Duplicate covered RELEASE evidence")
        require(self.read_proof(body, "RELEASE") == proof,
                "Evidence intake changed historical RELEASE proof")

        print("PASS RELEASE Evidence ACCEPTED/DUPLICATE, "
              "immutable receipt, one covered evidence", flush=True)

        require(proof["status"] == "RELEASED"
                and proof["resourceId"] == self.reservation
                and proof["reasonCode"] is None,
                "Invalid RELEASE proof binding")

        require(self.snapshot() == after,
                "Evidence intake mutated Inventory")

        print("PASS RELEASE exact proof and real Order intake",
              flush=True)

    def close(self):
        super().close()
        for database in (self.order_db, self.inventory_db):
            self.sql("postgres", f"DROP DATABASE IF EXISTS {database}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    args = parser.parse_args()

    with tempfile.TemporaryDirectory(prefix="inventory-release-") as folder:
        fixture = ReleaseFixture(args, Path(folder))

        try:
            version = int(fixture.sql(
                "postgres", "SHOW server_version_num"
            ))
            require(160000 <= version < 170000,
                    "PostgreSQL 16 required")

            fixture.start()
            fixture.verify()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
