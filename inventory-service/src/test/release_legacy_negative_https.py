"""Focused RELEASE rejection and historical replay over PostgreSQL 16/HTTPS."""
import argparse
import hashlib
import json
import tempfile
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from release_gate_https import ReleaseFixture
from forward_gate_https import canonical, quote, require


def rejected_reservation(f):
    f.seed()

    reserve_key = f"reserve:{f.order}:v1"
    reserve = f.intent(
        "RESERVE",
        {
            "reservationId": f.reservation,
            "storeId": "STORE",
            "items": [{"sku": "SKU", "quantity": 11}]
        },
        reserve_key
    )

    code, result = f.post(
        "/internal/v1/reservations", reserve_key, reserve
    )

    require(code == 200 and result["status"] == "REJECTED",
            f"Rejected Reserve setup failed: {code} {result}")

    key, body = f.seed_release()
    path = f"/internal/v1/reservations/{f.reservation}/release"

    before = f.snapshot()
    requests = f.gate_requests

    code, result = f.post(path, key, body)

    require(code == 409, f"REJECTED release: {code} {result}")
    require(result["error"]["code"] == "RESERVATION_NOT_RESERVED",
            f"Unexpected rejection: {result}")
    require(f.gate_requests == requests,
            "REJECTED reservation reached Gate")
    require(f.snapshot() == before,
            "REJECTED reservation mutated Inventory")

    print("PASS canonical REJECTED: 409, no Gate, no writes",
          flush=True)


def historical_replay(f):
    f.seed()

    key = f"inventory:release:{f.order}:{f.reservation}:v1"
    path = f"/internal/v1/reservations/{f.reservation}/release"

    body = {
        "orderId": f.order,
        "commandId": "cmd-legacy-001",
        "correlationId": "trace"
    }

    digest = hashlib.sha256(canonical([
        "RELEASE_INTERNAL_V1",
        f.order,
        f.reservation,
        body["commandId"],
        body["correlationId"]
    ]).encode()).hexdigest()

    saved = {
        "orderId": f.order,
        "reservationId": f.reservation,
        "idempotencyKey": key,
        "status": "RELEASED",
        "releasedAt": "2026-01-01T00:00:00Z"
    }

    f.sql(f.inventory_db, f"""
        INSERT INTO inventory_order_guards(
            order_id, cancellation_recorded, cancelled_at
        ) VALUES (
            {quote(f.order)}, true, '2026-01-01T00:00:00Z'::timestamptz
        );

        INSERT INTO inventory_operations(
            idempotency_key, order_id, operation,
            payload_hash, response_code, response_payload
        ) VALUES (
            {quote(key)}, {quote(f.order)}, 'RELEASE',
            {quote(digest)}, 200,
            {quote(canonical(saved))}::jsonb
        )
    """)

    expected = {
        k: v for k, v in saved.items()
        if k != "idempotencyKey"
    }

    before = f.snapshot()
    requests = getattr(f, "gate_requests", 0)

    def post(raw, command=None, correlation="trace"):
        headers = {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {f.inbound}",
            "Idempotency-Key": key,
            "X-Correlation-Id": correlation
        }

        if command is not None:
            headers["X-Command-Id"] = command

        request = Request(
            f"https://localhost:{f.inventory_port}{path}",
            raw, headers
        )

        try:
            with urlopen(request, context=f.tls, timeout=10) as response:
                return response.status, json.load(response)
        except HTTPError as error:
            return error.code, json.load(error)

    def unchanged():
        require(f.snapshot() == before,
                "Historical replay mutated Inventory")
        require(getattr(f, "gate_requests", 0) == requests,
                "Historical replay reached Gate")

    raw = canonical(body).encode()

    for command in (None, body["commandId"]):
        code, response = post(raw, command)
        require(code == 200 and response == expected,
                f"Historical replay failed: {code} {response}")
        unchanged()

    print("PASS legacy replay with optional command header",
          flush=True)

    for command, correlation in (
        ("wrong-command", "trace"),
        (body["commandId"], "wrong-trace")
    ):
        code, response = post(raw, command, correlation)
        require(code == 400, f"Header mismatch: {code} {response}")
        require(response["error"]["code"] == "HEADER_BODY_MISMATCH",
                f"Wrong error: {response}")
        unchanged()

    print("PASS legacy header mismatch before replay", flush=True)

    for malformed in (
        b"\xff" + raw,
        raw + b"{}",
        b'{"orderId":',
        canonical(dict(body, commandId=123)).encode(),
        canonical(dict(body, commandId="")).encode()
    ):
        code, response = post(malformed)
        require(code == 400,
                f"Malformed legacy input: {code} {response}")
        unchanged()

    print("PASS malformed legacy input: 400, no Gate, no writes",
          flush=True)

    require(post(raw) == (200, expected),
            "Invalid requests damaged historical replay")
    unchanged()

    print("PASS historical snapshot remains immutable", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    args = parser.parse_args()

    for scenario, enabled in (
        (rejected_reservation, True),
        (historical_replay, False)
    ):
        with tempfile.TemporaryDirectory(
                prefix="release-focused-") as folder:
            f = ReleaseFixture(args, Path(folder))
            f.release_enabled = enabled

            try:
                version = int(f.sql(
                    "postgres", "SHOW server_version_num"))
                require(160000 <= version < 170000,
                        "PostgreSQL 16 required")

                f.start()
                scenario(f)
            finally:
                f.close()


if __name__ == "__main__":
    main()
