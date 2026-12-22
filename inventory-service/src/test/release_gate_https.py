"""Canonical RELEASE over real Inventory and Order HTTPS with PostgreSQL 16."""
import argparse
import hashlib
import tempfile
from pathlib import Path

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

        result = self.verify_effect(
            path, key, body, "RELEASED"
        )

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

        proof = self.verify_proof_intake(
            body, "RELEASE", key, result
        )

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
