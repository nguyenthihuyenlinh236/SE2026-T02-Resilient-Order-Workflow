"""Boundary checks for #32 acquisition. No external endpoints or service startup."""
from email.message import Message
from io import BytesIO
import json
import unittest
from unittest.mock import Mock, patch

import run
import h08_observations as obs


def response(body):
    stream = BytesIO(json.dumps(body).encode())
    stream.status = 200
    stream.headers = Message()
    stream.headers["Content-Type"] = "application/json"
    stream.headers["Cache-Control"] = "no-store"
    stream.headers["X-Correlation-Id"] = "trace"
    return stream


class RuntimeObservationTests(unittest.TestCase):
    def test_opt_in_still_blocks_before_io(self):
        with patch.object(run, "LocalStack") as stack, patch.object(run.infra, "service_jars") as jars:
            for mode in ("hp1", "hp2"):
                report = run.run(mode, run.config(32, 90, "owned-local", 1048576))
                self.assertEqual((report["status"], report["exit"]), ("BLOCKED", 2))
                self.assertNotIn("observations", report)
            stack.assert_not_called()
            jars.assert_not_called()
        for limit in (True, 0, -1, 2**63):
            with self.assertRaises(ValueError):
                run.config(32, 90, "owned-local", limit)

    def test_projection_rejects_wrong_db_or_writable_transaction(self):
        env = Mock()
        for db, mode in (("payment_db", "on"), ("order_db", "off")):
            env.sql.return_value = json.dumps([db, mode, "at", [], [], [], []])
            with self.assertRaisesRegex(ValueError, "owner snapshot"):
                obs.database(env, "order")
        self.assertIn("REPEATABLE READ READ ONLY", env.sql.call_args.args[1])

    def test_queue_counters_are_diagnostic_only(self):
        env = Mock(management_port=1234, password="private")
        env.port.return_value = 1234
        body = dict(name=obs.QUEUE, vhost="/", consumers=0, messages_ready=0,
                    messages_unacknowledged=0)
        with patch.object(run.infra.LOOPBACK_HTTP, "open") as get:
            get.return_value = response(body)
            snapshot = obs.queue_sample(env)
            self.assertIsNone(snapshot["ack"])
            self.assertNotIn("private", json.dumps(snapshot))
            request = get.call_args.args[0]
            self.assertEqual(request.get_method(), "GET")
            self.assertEqual(request.full_url, "http://127.0.0.1:1234/api/queues/%2F/row.notification.order-events.v1")
            for delta in (dict(name="foreign"), dict(vhost="other"), dict(consumers=False),
                          dict(message_stats={"ack": -1})):
                get.return_value = response({**body, **delta})
                with self.assertRaises(ValueError):
                    obs.queue_sample(env)
            env.port.return_value = 4321
            get.reset_mock()
            with self.assertRaises(ValueError):
                obs.queue_sample(env)
            get.assert_not_called()

    def test_owner_poll_correlates_each_read_and_filters_server_fields(self):
        created = dict(orderId="o1", correlationId="trace", status="PENDING", createdAt="start", expireAt="end")
        view = dict(created, currentAttemptId=None, obligationId="ob1", consentReference="private")
        http = Mock()
        http.open.side_effect = [response(view), response(dict(view, status="CONFIRMED"))]
        history = obs.poll_owner(http, 1234, created, 3)
        self.assertEqual([item["status"] for item in history], ["PENDING", "CONFIRMED"])
        self.assertNotIn("private", json.dumps(history))
        for delta in (dict(orderId="other"), dict(correlationId="foreign"), dict(status="CONFIRMED")):
            http.open.side_effect = [response({**view, **delta})]
            with self.assertRaises(ValueError):
                obs.poll_owner(http, 1234, created, 3, expected_pending=view)

    def test_seed_snapshot_rejects_contamination_and_keeps_raw_data_private(self):
        seed = run.seed_spec(32)
        report = dict(observation_plan=obs.plan(seed, 3), observations={})
        samples = {db: dict(at="now", rows={k: [] for k in queries}) for db, queries in obs.PROJECTIONS.items()}
        samples["inventory"]["rows"]["stock"].append(dict(
            product_id=seed["product"], on_hand_quantity=seed["units"], reserved_quantity=0, sold_quantity=0))
        samples["payment"]["rows"]["accounts"].append(dict(
            account_id=seed["account"], balance="1000000.00", currency="VND"))
        queue = dict(messages_ready=0, messages_unacknowledged=0, consumers=0, ack=12)
        with patch.object(obs, "database", side_effect=lambda env, db: samples[db]), \
                patch.object(obs, "queue_sample", return_value=queue):
            obs.checkpoint(None, report, "seed")
            self.assertNotIn("account_id", json.dumps(report["observations"]))
            queue["messages_ready"] = 1
            with self.assertRaisesRegex(ValueError, "queue not idle"):
                obs.checkpoint(None, report, "seed")
            queue["messages_ready"] = 0
            samples["order"]["rows"]["outbox"].append({"envelope": "private"})
            with self.assertRaisesRegex(ValueError, "unexpected activity"):
                obs.checkpoint(None, report, "seed")
            self.assertNotIn("private", json.dumps(report))
