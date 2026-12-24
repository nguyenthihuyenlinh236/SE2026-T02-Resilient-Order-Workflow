"""Synthetic regression checks. No runtime acceptance verdict."""

import json
import unittest
from copy import deepcopy

import hp1


class IntegratedEvidence(unittest.TestCase):

    def setUp(self):
        self.order = "ORD-12345678-abcd-abcd-abcd-123456789abc"
        self.event = "9828606b-8871-44f9-8cf3-a25695dba9d4"
        self.notification = (
            f"notification:{self.event}:OrderConfirmed:internal"
        )

        point = dict(
            event_id=self.event,
            channel_session="fixture-session",
            tag=1,
        )

        self.data = dict(
            hp1=dict(
                source="cross-service-runtime",
                order_id=self.order,
                event_id=self.event,
                correlation_id="fixture-trace",
                status="CONFIRMED",
                replay_unchanged=True,
                debits=1,
                commits=1,
                outbox_count=1,
            ),
            confirm_ack=True,
            returned=False,
            delivery=dict(point, seq=1),
            intake_commit=dict(point, seq=2),
            ack=dict(point, seq=3, multiple=False),
            channel=dict(
                session="fixture-session",
                ack=1,
                deliver=1,
            ),
            states=["PENDING", "UNKNOWN", "SENT"],
            history=[
                dict(outcome="UNKNOWN"),
                dict(outcome="SENT"),
            ],
            notification_id=self.notification,
            receipt=dict(notification_id=self.notification),
        )

        self.lines = [
            f"forward45 event={self.event} hash=fixture",
            f"forward45 CONFIRMED trace=fixture-trace order={self.order} debit=1",
        ]

    def validate(self, data):
        output = "h08 scoped " + json.dumps(data)
        return hp1.hp2_evidence(output, self.lines, self.order)

    def test_valid_summary(self):
        result = self.validate(self.data)
        self.assertIn(self.order, result)
        self.assertIn(self.event, result)
        self.assertNotIn("fixture-session", result)

    def test_missing_or_duplicate_summary(self):
        row = "h08 scoped " + json.dumps(self.data)
        for output in ("", row + "\n" + row):
            with self.assertRaises(ValueError):
                hp1.hp2_evidence(output, self.lines, self.order)

    def test_wrong_order_evidence(self):
        for key, value in (
            ("order_id", "ORD-WRONG"),
            ("event_id", "wrong"),
            ("correlation_id", "wrong"),
            ("source", "synthetic"),
            ("status", "PENDING"),
            ("replay_unchanged", False),
            ("debits", 2),
            ("commits", 0),
            ("outbox_count", True),
        ):
            data = deepcopy(self.data)
            data["hp1"][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.validate(data)

    def test_invalid_ack(self):
        for point, key, value in (
            ("ack", "event_id", "wrong"),
            ("ack", "channel_session", "wrong"),
            ("ack", "tag", 2),
            ("ack", "tag", True),
            ("ack", "multiple", True),
            ("ack", "seq", 2),
            ("intake_commit", "seq", 4),
            ("channel", "ack", True),
            ("channel", "deliver", 0),
        ):
            data = deepcopy(self.data)
            data[point][key] = value
            with self.subTest(point=point, key=key, value=value):
                with self.assertRaises(ValueError):
                    self.validate(data)

    def test_invalid_publish(self):
        for key, value in (
            ("confirm_ack", False),
            ("returned", True),
        ):
            with self.assertRaises(ValueError):
                self.validate(self.data | {key: value})

    def test_invalid_recovery(self):
        for key, value in (
            ("states", ["PENDING", "SENT"]),
            ("history", [{"outcome": "SENT"}]),
            ("receipt", {}),
            ("receipt", {"notification_id": "wrong"}),
        ):
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.validate(self.data | {key: value})

    def test_unrelated_notification(self):
        data = deepcopy(self.data)
        data["notification_id"] = "unrelated"
        data["receipt"]["notification_id"] = "unrelated"

        with self.assertRaises(ValueError):
            self.validate(data)


if __name__ == "__main__":
    unittest.main()
