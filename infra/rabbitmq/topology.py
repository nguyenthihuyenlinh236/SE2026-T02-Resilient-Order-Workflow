"""Provision and verify the demo RabbitMQ topology through its management API."""

from __future__ import annotations

import base64
import json
import os
import re
import sys
import time
from dataclasses import dataclass
from dataclasses import replace
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen

EXCHANGE = "row.events.v1"
QUEUE = "row.notification.order-events.v1"
CAPACITY_POLICY = "row-notification-capacity"
ROUTING_KEYS = (
    "order.confirmed.v1",
    "order.failed.v1",
    "order.expired.v1",
)
PUBLISHER_DEFAULT = "order-outbox-publisher"
CONSUMER_DEFAULT = "notification.order-events.v1"
NO_PERMISSION = "^$"


@dataclass(frozen=True)
class Settings:
    api_url: str
    admin_username: str
    admin_password: str
    publisher_username: str
    publisher_password: str
    consumer_username: str
    consumer_password: str
    queue_max_length_bytes: int

    @classmethod
    def from_environment(cls) -> "Settings":
        required = (
            "RABBITMQ_ADMIN_USERNAME",
            "RABBITMQ_ADMIN_PASSWORD",
            "RABBITMQ_PUBLISHER_PASSWORD",
            "RABBITMQ_CONSUMER_PASSWORD",
            "RABBITMQ_QUEUE_MAX_LENGTH_BYTES",
        )
        missing = [name for name in required if not os.environ.get(name)]
        if missing:
            raise ValueError("Missing required environment variables: " + ", ".join(missing))
        try:
            queue_limit = int(os.environ["RABBITMQ_QUEUE_MAX_LENGTH_BYTES"])
        except ValueError as exc:
            raise ValueError("RABBITMQ_QUEUE_MAX_LENGTH_BYTES must be a positive integer") from exc
        if queue_limit <= 0:
            raise ValueError("RABBITMQ_QUEUE_MAX_LENGTH_BYTES must be a positive integer")

        publisher_username = os.environ.get("RABBITMQ_PUBLISHER_USERNAME", PUBLISHER_DEFAULT)
        consumer_username = os.environ.get("RABBITMQ_CONSUMER_USERNAME", CONSUMER_DEFAULT)
        admin_username = os.environ["RABBITMQ_ADMIN_USERNAME"]
        if len({admin_username, publisher_username, consumer_username}) != 3:
            raise ValueError("administrator, publisher, and consumer usernames must be distinct")

        return cls(
            api_url=os.environ.get("RABBITMQ_API_URL", "http://rabbitmq:15672/api").rstrip("/"),
            admin_username=admin_username,
            admin_password=os.environ["RABBITMQ_ADMIN_PASSWORD"],
            publisher_username=publisher_username,
            publisher_password=os.environ["RABBITMQ_PUBLISHER_PASSWORD"],
            consumer_username=consumer_username,
            consumer_password=os.environ["RABBITMQ_CONSUMER_PASSWORD"],
            queue_max_length_bytes=queue_limit,
        )


class ManagementAPI:
    def __init__(self, settings: Settings):
        self.settings = settings
        credentials = f"{settings.admin_username}:{settings.admin_password}".encode()
        self.authorization = "Basic " + base64.b64encode(credentials).decode("ascii")

    def request(self, method: str, path: str, body: dict | None = None) -> dict | list | None:
        payload = None if body is None else json.dumps(body, separators=(",", ":")).encode()
        request = Request(
            self.settings.api_url + path,
            data=payload,
            method=method,
            headers={
                "Authorization": self.authorization,
                "Content-Type": "application/json",
                "Accept": "application/json",
            },
        )
        try:
            with urlopen(request, timeout=4) as response:
                data = response.read()
        except HTTPError as exc:
            # Do not include response bodies or request headers; they may contain secrets.
            raise RuntimeError(f"RabbitMQ management API returned HTTP {exc.code} for {method} {path}") from None
        except (URLError, TimeoutError, OSError) as exc:
            raise RuntimeError(f"RabbitMQ management API is unavailable: {type(exc).__name__}") from None
        if not data:
            return None
        return json.loads(data)


def expected_queue_arguments(settings: Settings) -> dict:
    return {
        "x-queue-type": "quorum",
        "x-delivery-limit": -1,
    }


def encoded(value: str) -> str:
    return quote(value, safe="")


def ensure_user(api: ManagementAPI, username: str, password: str, permissions: dict) -> None:
    api.request("PUT", f"/users/{encoded(username)}", {"password": password, "tags": ""})
    api.request(
        "PUT",
        f"/permissions/%2F/{encoded(username)}",
        {"configure": permissions["configure"], "write": permissions["write"], "read": permissions["read"]},
    )


def provision(api: ManagementAPI, settings: Settings) -> None:
    """Declare resources without deleting or replacing existing broker data."""
    api.request(
        "PUT",
        f"/exchanges/%2F/{encoded(EXCHANGE)}",
        {"type": "topic", "durable": True, "auto_delete": False, "internal": False, "arguments": {}},
    )
    api.request(
        "PUT",
        f"/queues/%2F/{encoded(QUEUE)}",
        {
            "durable": True,
            "auto_delete": False,
            "arguments": expected_queue_arguments(settings),
        },
    )
    api.request(
        "PUT",
        f"/policies/%2F/{encoded(CAPACITY_POLICY)}",
        {
            "pattern": "^row\\.notification\\.order-events\\.v1$",
            "apply-to": "queues",
            "definition": {
                "max-length-bytes": settings.queue_max_length_bytes,
                "overflow": "reject-publish",
            },
            "priority": 10,
        },
    )
    for routing_key in ROUTING_KEYS:
        api.request(
            "POST",
            f"/bindings/%2F/e/{encoded(EXCHANGE)}/q/{encoded(QUEUE)}",
            {"routing_key": routing_key, "arguments": {}},
        )

    ensure_user(
        api,
        settings.publisher_username,
        settings.publisher_password,
        {"configure": NO_PERMISSION, "write": "^row\\.events\\.v1$", "read": NO_PERMISSION},
    )
    ensure_user(
        api,
        settings.consumer_username,
        settings.consumer_password,
        {"configure": NO_PERMISSION, "write": NO_PERMISSION, "read": "^row\\.notification\\.order-events\\.v1$"},
    )


def provision_with_retry(api: ManagementAPI, settings: Settings, retry_delay: int = 2) -> None:
    """Keep startup alive until a temporarily unavailable Management API recovers."""
    while True:
        try:
            provision(api, settings)
            return
        except RuntimeError as exc:
            print(f"NOT READY: {exc}; retrying topology provisioning", file=sys.stderr, flush=True)
            time.sleep(retry_delay)


def check(api: ManagementAPI, settings: Settings) -> list[str]:
    """Return readiness errors after inspecting live broker state."""
    problems: list[str] = []
    exchange = api.request("GET", f"/exchanges/%2F/{encoded(EXCHANGE)}")
    if not isinstance(exchange, dict):
        problems.append("exchange is missing")
    else:
        for field, value in {"type": "topic", "durable": True, "auto_delete": False, "internal": False}.items():
            if exchange.get(field) != value:
                problems.append(f"exchange {field} must be {value!r}")
        if exchange.get("arguments", {}) != {}:
            problems.append("exchange arguments must be empty; alternate routing is not configured")

    queue = api.request("GET", f"/queues/%2F/{encoded(QUEUE)}")
    if not isinstance(queue, dict):
        problems.append("queue is missing")
    else:
        for field, value in {"type": "quorum", "durable": True, "auto_delete": False, "exclusive": False}.items():
            if queue.get(field) != value:
                problems.append(f"queue {field} must be {value!r}")
        if queue.get("arguments", {}) != expected_queue_arguments(settings):
            problems.append("queue arguments do not match the quorum delivery-limit contract")

    policies = api.request("GET", "/policies/%2F")
    if not isinstance(policies, list):
        problems.append("policy list is unavailable")
    else:
        matching = [item for item in policies if re.search(item.get("pattern", "(?!)"), QUEUE)]
        expected_policy = {
            "name": CAPACITY_POLICY,
            "pattern": "^row\\.notification\\.order-events\\.v1$",
            "apply-to": "queues",
            "definition": {
                "max-length-bytes": settings.queue_max_length_bytes,
                "overflow": "reject-publish",
            },
            "priority": 10,
        }
        actual_policy = matching[0] if len(matching) == 1 else {}
        if {key: actual_policy.get(key) for key in expected_policy} != expected_policy:
            problems.append("queue capacity policy must be the sole matching policy with reject-publish overflow")

    bindings = api.request("GET", "/bindings/%2F")
    if not isinstance(bindings, list):
        problems.append("binding list is unavailable")
    else:
        expected = {(EXCHANGE, "queue", QUEUE, key) for key in ROUTING_KEYS}
        relevant_records = [
            binding for binding in bindings
            if binding.get("source") == EXCHANGE or binding.get("destination") == QUEUE
        ]
        # RabbitMQ reports each queue's implicit default-exchange binding. It
        # cannot be removed or changed through topology provisioning; publisher
        # permissions still prevent the service principal from using it.
        relevant_records = [
            binding for binding in relevant_records
            if not (
                binding.get("source") == ""
                and binding.get("destination_type") == "queue"
                and binding.get("destination") == QUEUE
                and binding.get("routing_key") == QUEUE
                and binding.get("arguments", {}) == {}
            )
        ]
        relevant = {
            (binding.get("source"), binding.get("destination_type"), binding.get("destination"), binding.get("routing_key"))
            for binding in relevant_records
        }
        if relevant != expected or len(relevant_records) != len(expected) or any(item.get("arguments", {}) for item in relevant_records):
            observed = sorted(relevant)
            problems.append(f"live bindings must be exactly the three approved routing keys; observed {observed!r}")

    # RabbitMQ exposes cluster-wide permission listing at /permissions. Scope
    # readiness explicitly to the default vhost instead of calling the
    # non-existent GET /permissions/{vhost} endpoint.
    permissions = api.request("GET", "/permissions")
    if not isinstance(permissions, list):
        problems.append("permissions list is unavailable")
    else:
        by_user = {
            item.get("user"): item
            for item in permissions
            if item.get("vhost") == "/"
        }
        expected_permissions = {
            settings.publisher_username: {"configure": NO_PERMISSION, "write": "^row\\.events\\.v1$", "read": NO_PERMISSION},
            settings.consumer_username: {"configure": NO_PERMISSION, "write": NO_PERMISSION, "read": "^row\\.notification\\.order-events\\.v1$"},
        }
        for username, expected_access in expected_permissions.items():
            actual = by_user.get(username)
            if actual is None or {key: actual.get(key) for key in expected_access} != expected_access:
                problems.append(f"permissions for {username} do not match least-privilege policy")

    users = api.request("GET", "/users")
    if not isinstance(users, list):
        problems.append("user list is unavailable")
    else:
        by_user = {item.get("name"): item for item in users}
        for username in (settings.publisher_username, settings.consumer_username):
            if username not in by_user or by_user[username].get("tags") not in ([], ""):
                problems.append(f"service user {username} must exist without administrative tags")
    return problems


def publish_persistent_marker(settings: Settings) -> None:
    publisher_settings = replace(
        settings,
        admin_username=settings.publisher_username,
        admin_password=settings.publisher_password,
    )
    api = ManagementAPI(publisher_settings)
    payload = json.dumps({"test": "rabbitmq-volume-restart", "id": f"volume-check-{time.time_ns()}"})
    result = api.request(
        "POST",
        f"/exchanges/%2F/{encoded(EXCHANGE)}/publish",
        {
            "properties": {"delivery_mode": 2, "content_type": "application/json", "content_encoding": "UTF-8"},
            "routing_key": ROUTING_KEYS[0],
            "payload": payload,
            "payload_encoding": "string",
        },
    )
    if not isinstance(result, dict) or result.get("routed") is not True:
        raise RuntimeError("persistent marker was not routed to the notification queue")


def queue_has_ready_message(api: ManagementAPI) -> bool:
    queue = api.request("GET", f"/queues/%2F/{encoded(QUEUE)}")
    return isinstance(queue, dict) and int(queue.get("messages_ready", 0)) > 0


def main() -> int:
    mode = sys.argv[1] if len(sys.argv) > 1 else "check"
    try:
        settings = Settings.from_environment()
        api = ManagementAPI(settings)
        if mode == "provision":
            provision(api, settings)
        elif mode == "check":
            problems = check(api, settings)
            if problems:
                for problem in problems:
                    print(f"NOT READY: {problem}", file=sys.stderr)
                return 1
            print("RabbitMQ topology and service permissions are ready")
            return 0
        elif mode == "serve":
            # RabbitMQ's node health can become ready before the management API accepts requests.
            # Keep retrying bootstrap during startup instead of exiting on a transient API outage.
            provision_with_retry(api, settings)
            while True:
                try:
                    problems = check(api, settings)
                except RuntimeError as exc:
                    print(f"NOT READY: {exc}", file=sys.stderr, flush=True)
                    time.sleep(15)
                    continue
                if problems:
                    for problem in problems:
                        print(f"NOT READY: {problem}", file=sys.stderr, flush=True)
                    time.sleep(15)
                    continue
                time.sleep(15)
        elif mode == "publish-marker":
            publish_persistent_marker(settings)
            print("Persistent marker routed using the publisher principal")
            return 0
        elif mode == "assert-persistent-message":
            if not queue_has_ready_message(api):
                raise RuntimeError("the durable queue has no ready marker message")
            print("A persistent message remains ready in the durable queue")
            return 0
        elif mode == "inject-unexpected-binding":
            if os.environ.get("RABBITMQ_ALLOW_TEST_MUTATIONS") != "1":
                raise ValueError("test-only topology mutation requires RABBITMQ_ALLOW_TEST_MUTATIONS=1")
            api.request(
                "POST",
                f"/bindings/%2F/e/{encoded(EXCHANGE)}/q/{encoded(QUEUE)}",
                {"routing_key": "order.unexpected.test-only", "arguments": {}},
            )
            print("Added a test-only unexpected binding to this isolated broker")
            return 0
        else:
            print("usage: topology.py [provision|check|serve|publish-marker|assert-persistent-message|inject-unexpected-binding]", file=sys.stderr)
            return 2
    except (RuntimeError, ValueError) as exc:
        print(f"RabbitMQ topology error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
