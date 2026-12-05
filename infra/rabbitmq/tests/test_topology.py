import unittest
import os
import sys
from unittest.mock import Mock, patch

if __package__ in (None, ""):
    sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))
    from topology import (
        CONSUMER_DEFAULT,
        EXCHANGE,
        PUBLISHER_DEFAULT,
        QUEUE,
        ROUTING_KEYS,
        ManagementAPI,
        Settings,
        check,
        expected_queue_arguments,
        provision,
        provision_with_retry,
    )
else:
    from infra.rabbitmq.topology import (
        CONSUMER_DEFAULT,
        EXCHANGE,
        PUBLISHER_DEFAULT,
        QUEUE,
        ROUTING_KEYS,
        ManagementAPI,
        Settings,
        check,
        expected_queue_arguments,
        provision,
        provision_with_retry,
    )


def settings() -> Settings:
    return Settings("http://broker/api", "admin", "admin-pass", PUBLISHER_DEFAULT, "pub-pass", CONSUMER_DEFAULT, "con-pass", 4096)


def correct_snapshot() -> dict:
    cfg = settings()
    return {
        "exchange": {"type": "topic", "durable": True, "auto_delete": False, "internal": False},
        "queue": {"type": "quorum", "durable": True, "auto_delete": False, "exclusive": False,
                  "arguments": expected_queue_arguments(cfg)},
        "policies": [{
            "name": "row-notification-capacity",
            "pattern": "^row\\.notification\\.order-events\\.v1$",
            "apply-to": "queues",
            "definition": {"max-length-bytes": cfg.queue_max_length_bytes, "overflow": "reject-publish"},
            "priority": 10,
        }],
        "bindings": [
            {"source": EXCHANGE, "destination_type": "queue", "destination": QUEUE, "routing_key": key}
            for key in ROUTING_KEYS
        ] + [{"source": "", "destination_type": "queue", "destination": QUEUE, "routing_key": QUEUE}],
        "permissions": [
            {"user": PUBLISHER_DEFAULT, "vhost": "/", "configure": "^$", "write": "^row\\.events\\.v1$", "read": "^$"},
            {"user": CONSUMER_DEFAULT, "vhost": "/", "configure": "^$", "write": "^$", "read": "^row\\.notification\\.order-events\\.v1$"},
        ],
        "users": [{"name": PUBLISHER_DEFAULT, "tags": ""}, {"name": CONSUMER_DEFAULT, "tags": []}],
    }


class FakeAPI:
    def __init__(self, snapshot: dict):
        self.snapshot = snapshot
        self.calls = []

    def request(self, method, path, body=None):
        self.calls.append((method, path, body))
        if path == f"/exchanges/%2F/{EXCHANGE}":
            return self.snapshot["exchange"]
        if path == f"/queues/%2F/{QUEUE}":
            return self.snapshot["queue"]
        if path == "/policies/%2F":
            return self.snapshot["policies"]
        if path == "/bindings/%2F":
            return self.snapshot["bindings"]
        if path == "/permissions":
            return self.snapshot["permissions"]
        if path == "/users":
            return self.snapshot["users"]
        return None


class TemporarilyUnavailableAPI(FakeAPI):
    def __init__(self, snapshot: dict):
        super().__init__(snapshot)
        self.unavailable = True

    def request(self, method, path, body=None):
        if self.unavailable:
            self.unavailable = False
            raise RuntimeError("Management API is unavailable: URLError")
        return super().request(method, path, body)


class TopologyTests(unittest.TestCase):
    def test_expected_quorum_queue_arguments_have_no_expiry_or_dead_lettering(self):
        args = expected_queue_arguments(settings())
        self.assertEqual(args["x-delivery-limit"], -1)
        self.assertFalse(any(key in args for key in ("x-message-ttl", "x-expires", "x-dead-letter-exchange")))

    def test_environment_capacity_is_set_by_reject_publish_policy(self):
        snapshot = correct_snapshot()
        self.assertEqual(snapshot["policies"][0]["definition"], {"max-length-bytes": 4096, "overflow": "reject-publish"})
        snapshot["policies"][0]["definition"]["overflow"] = "drop-head"
        self.assertTrue(any("capacity policy" in item for item in check(FakeAPI(snapshot), settings())))

    def test_correct_live_topology_is_ready(self):
        self.assertEqual(check(FakeAPI(correct_snapshot()), settings()), [])

    def test_missing_or_extra_binding_fails_readiness(self):
        snapshot = correct_snapshot()
        snapshot["bindings"].pop(0)
        self.assertTrue(any("bindings" in item for item in check(FakeAPI(snapshot), settings())))
        snapshot = correct_snapshot()
        snapshot["bindings"].append({"source": EXCHANGE, "destination_type": "queue", "destination": QUEUE, "routing_key": "order.*"})
        self.assertTrue(any("bindings" in item for item in check(FakeAPI(snapshot), settings())))

    def test_unexpected_default_exchange_binding_still_fails_readiness(self):
        snapshot = correct_snapshot()
        snapshot["bindings"].append({"source": "", "destination_type": "queue", "destination": QUEUE, "routing_key": "unexpected"})
        self.assertTrue(any("bindings" in item for item in check(FakeAPI(snapshot), settings())))

    def test_wrong_exchange_queue_arguments_and_permissions_fail_closed(self):
        snapshot = correct_snapshot()
        snapshot["exchange"]["type"] = "direct"
        snapshot["queue"]["type"] = "classic"
        snapshot["queue"]["arguments"]["x-message-ttl"] = 1000
        snapshot["permissions"][0]["read"] = ".*"
        problems = check(FakeAPI(snapshot), settings())
        self.assertGreaterEqual(len(problems), 4)

    def test_permissions_from_other_vhosts_do_not_satisfy_default_vhost_readiness(self):
        snapshot = correct_snapshot()
        snapshot["permissions"][0]["vhost"] = "other-vhost"
        problems = check(FakeAPI(snapshot), settings())
        self.assertTrue(any("permissions for order-outbox-publisher" in item for item in problems))

    def test_provisioning_repeats_only_declarations_and_never_deletes(self):
        api = Mock(spec=ManagementAPI)
        cfg = settings()
        provision(api, cfg)
        first_count = api.request.call_count
        provision(api, cfg)
        self.assertEqual(api.request.call_count, first_count * 2)
        self.assertFalse(any("DELETE" in call.args for call in api.request.call_args_list))

    def test_startup_provision_retries_when_management_api_is_temporarily_unavailable(self):
        api = TemporarilyUnavailableAPI(correct_snapshot())
        with patch("time.sleep") as sleep:
            provision_with_retry(api, settings())
        sleep.assert_called_once_with(2)
        self.assertGreater(len(api.calls), 0)


if __name__ == "__main__":
    unittest.main()
