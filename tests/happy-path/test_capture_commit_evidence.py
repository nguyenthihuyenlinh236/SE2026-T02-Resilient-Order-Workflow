"""Synthetic inputs exercise the assertions and do not represent HP1 evidence."""
from copy import deepcopy
import unittest

from evidence import capture_commit_assertions


class CaptureCommitAssertionsTests(unittest.TestCase):
    def setUp(self):
        self.order = dict(
            order_id="ord", correlation_id="corr", owner_principal_id="owner",
            foreign_principal_id="other", owner_get_status=200, foreign_get_status=403,
            foreign_get_code="ORDER_ACCESS_DENIED", foreign_get_order_id="ord",
            owner_view=dict(order_id="ord", owner_principal_id="owner"),
            obligation_id="ob", attempt_id="att", reservation_id="res",
            amount="100.00", currency="VND", expire_at="2026-12-01T00:05:00Z",
        )
        self.capture = self.observation("CAPTURE", "SUCCEEDED", "payment-service", 1,
                                        obligation_id="ob", attempt_id="att", payment_id="pay",
                                        amount="100.00", currency="VND", debit_evidence="POSTED")
        self.capture["obligation_debits"] = [dict(obligation_id="ob", attempt_id="att",
                                                 amount="100.00", currency="VND", direction="DEBIT")]
        self.commit = self.observation("COMMIT", "COMMITTED", "inventory-service", 2,
                                       reservation_id="res", commit_id="commit")
        self.commit.update(snapshot_order_id="ord", order_status="PENDING", order_outbox_count=0)
        self.terminal = dict(checkpoint=3, order=dict(
            order_id="ord", correlation_id="corr", expire_at=self.order["expire_at"],
            confirmed_at="2026-12-01T00:04:00Z", status="CONFIRMED", version=5, order_db_xmin="101",
        ), outbox=[dict(event_id="evt", event_type="OrderConfirmed", aggregate_id="ord",
                        aggregate_version=5, correlation_id="corr", order_db_xmin="101",
                        routing_key="order.confirmed.v1")])

    def observation(self, operation, status, source, checkpoint, **resource):
        send = dict(order_id="ord", intent_id=operation + "-intent", command_id=operation + "-cmd",
                    command_key=operation + "-key", command_payload_hash=operation + "-hash", **resource)
        proof = dict(send, operation=operation, status=status, source_service=source,
                     evidence_id=operation + "-proof", resource_version=1, evidence_hash=operation + "-evidence")
        return dict(send=send, journal_proof=proof, accepted_evidence=dict(proof, verified=True),
                    verified_checkpoint=checkpoint)

    def test_consistent_observations_return_no_runtime_verdict(self):
        self.assertIsNone(capture_commit_assertions(self.order, self.capture, self.commit, self.terminal))

    def test_rejects_wrong_owner_or_no_ownership_denial(self):
        for patch in (dict(foreign_principal_id="owner"), dict(foreign_get_code="FORBIDDEN"),
                      dict(foreign_get_order_id="different-order")):
            with self.subTest(patch=patch), self.assertRaisesRegex(ValueError, "owner scope"):
                capture_commit_assertions(self.order | patch, self.capture, self.commit, self.terminal)

    def test_rejects_extra_debit_from_another_attempt(self):
        self.capture["obligation_debits"].append(dict(self.capture["obligation_debits"][0], attempt_id="second"))
        with self.assertRaisesRegex(ValueError, "one debit"):
            capture_commit_assertions(self.order, self.capture, self.commit, self.terminal)

    def test_rejects_mismatched_proof_identity(self):
        for field in ("resource_version", "evidence_id", "command_payload_hash", "attempt_id", "payment_id"):
            capture = deepcopy(self.capture)
            capture["accepted_evidence"][field] = "wrong"
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture_commit_assertions(self.order, capture, self.commit, self.terminal)

    def test_rejects_mismatched_capture_send_identity(self):
        for field in ("attempt_id", "obligation_id"):
            capture = deepcopy(self.capture)
            capture["send"][field] = "different-resource"
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture_commit_assertions(self.order, capture, self.commit, self.terminal)

    def test_rejects_mismatched_commit_send_reservation(self):
        self.commit["send"]["reservation_id"] = "different-reservation"
        with self.assertRaises(ValueError):
            capture_commit_assertions(self.order, self.capture, self.commit, self.terminal)

    def test_rejects_invalid_terminal_versions(self):
        for order_version, event_version in ((None, None), (0, 0), (True, 1), (1, True), (1, 1.0)):
            terminal = deepcopy(self.terminal)
            terminal["order"]["version"] = order_version
            terminal["outbox"][0]["aggregate_version"] = event_version
            with self.subTest(order=order_version, event=event_version), self.assertRaises(ValueError):
                capture_commit_assertions(self.order, self.capture, self.commit, terminal)

    def test_rejects_confirm_without_prior_commit_or_at_ttl(self):
        with self.assertRaisesRegex(ValueError, "then Confirm"):
            capture_commit_assertions(self.order, self.capture,
                                      self.commit | {"verified_checkpoint": 3}, self.terminal)
        self.terminal["order"]["confirmed_at"] = self.order["expire_at"]
        with self.assertRaisesRegex(ValueError, "before expiry"):
            capture_commit_assertions(self.order, self.capture, self.commit, self.terminal)

    def test_rejects_checkpoint_strings_and_unrelated_pre_confirm_snapshot(self):
        with self.assertRaisesRegex(ValueError, "then Confirm"):
            capture_commit_assertions(self.order, self.capture | {"verified_checkpoint": "1"},
                                      self.commit | {"verified_checkpoint": "2"},
                                      self.terminal | {"checkpoint": "3"})
        with self.assertRaisesRegex(ValueError, "pre-Confirm snapshot"):
            capture_commit_assertions(self.order, self.capture,
                                      self.commit | {"snapshot_order_id": "different-order"}, self.terminal)

    def test_rejects_outbox_from_a_different_write(self):
        self.terminal["outbox"][0]["order_db_xmin"] = "102"
        with self.assertRaisesRegex(ValueError, "Outbox identity and transaction"):
            capture_commit_assertions(self.order, self.capture, self.commit, self.terminal)
