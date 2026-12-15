from copy import deepcopy
import unittest

from matrix import RUNTIME_COMMANDS, load_matrix, source_requirements
from observations import check_invariants, check_race, check_replay
from registry import load_registry, validate_registry
from scenarios import CASE_STEPS, fault_plan, race_plan, replay_plan


class ReconciliationTests(unittest.TestCase):
    def test_registry_is_non_promoting(self):
        records = load_registry()
        self.assertTrue(any(record["status"] == "PASS" for record in records))
        self.assertEqual(len(load_matrix()), 62)
        self.assertTrue(all(row["status"] == "BLOCKED" for row in load_matrix()))
        self.assertEqual(RUNTIME_COMMANDS, {})

    def test_unknown_reference_provenance_duplicate_and_source_sha(self):
        first = load_registry()[0]
        for patch in ({"requirements": ["MQ-99"]}, {"provenance": "runtime"},
                      {"source_sha": "unknown"}, {"scope": "cross-service-runtime"}):
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                validate_registry([first | patch], source_requirements())
        with self.assertRaisesRegex(ValueError, "duplicate evidence"):
            validate_registry([first, first], source_requirements())

    def test_failure_catalog_maps_to_source_and_stays_gated(self):
        faults = [fault for group in CASE_STEPS for fault in fault_plan(group, 33)]
        self.assertEqual(len(faults), 13)
        self.assertEqual(len({fault["fixture_id"] for fault in faults}), len(faults))
        self.assertTrue(all(set(fault["requirements"]) <= source_requirements().keys() for fault in faults))
        self.assertTrue(all(fault["runtime_blocker"] for fault in faults))

    def test_race_plan_and_actual_order_uniqueness(self):
        planned = list(race_plan(33, 1000))
        self.assertEqual(planned, list(race_plan(33, 1000)))
        self.assertEqual(len({row["order_fixture_id"] for row in planned}), 1000)
        self.assertEqual(len({(row["timing"], row["contender"]) for row in planned}), 8)
        observations = [dict(fixture_id=case["order_fixture_id"], order_id=f"actual-{n}",
                             before_lock="2026-12-14T00:00:00Z", after_lock="2026-12-14T00:00:01Z",
                             decision_at="2026-12-14T00:00:01Z", expires_at="2026-12-14T00:00:02Z",
                             contenders=["confirm", case["contender"]], synchronized=True, winners=[],
                             terminal_statuses=[], terminal_events=[])
                        for n, case in enumerate(planned[:2])]
        check_race(planned[:2], observations)
        observations[1]["order_id"] = observations[0]["order_id"]
        with self.assertRaisesRegex(ValueError, "fresh actual Order"):
            check_race(planned[:2], observations)
        observations[0]["terminal_statuses"] = ["CONFIRMED", "FAILED"]
        with self.assertRaisesRegex(ValueError, "cardinality"):
            check_race(planned[:2], observations)

    def test_replay_count_identity_and_effects(self):
        operation = next(row for row in replay_plan(33, 10) if row["operation"] == "capture")
        run = dict(key="key", hash="hash-a", response="accepted", snapshot="snap", effects={"debits": 1})
        result = dict(operation="capture", executions=[deepcopy(run) for _ in range(10)],
                      different_hash=dict(key="key", hash="hash-b", outcome="conflict", snapshot="snap"))
        check_replay(operation, result)
        for change in (
            lambda r: r["executions"].pop(),
            lambda r: r["executions"][-1]["effects"].update(debits=2),
            lambda r: r["different_hash"].update(hash="hash-a"),
            lambda r: r["executions"][-1].update(response="different"),
        ):
            bad = deepcopy(result)
            change(bad)
            with self.assertRaises(ValueError):
                check_replay(operation, bad)

    def test_snapshot_invariants_fail_closed_on_unknown_and_missing(self):
        sample = dict(stock=[1], balances=[100], debits=["obligation"], credits=[], refunds=[],
                      notification_effects=[], terminal_events=[], commit_decisions=[], event_chain=[],
                      authority_decisions=[], payment_decisions=[
                          dict(observed="UNKNOWN", inferred="UNKNOWN", terminal=False)])
        self.assertIn("BLOCKED", check_invariants(sample)["no_orphan"])
        sample["payment_decisions"][0]["inferred"] = "FAILED"
        with self.assertRaisesRegex(ValueError, "UNKNOWN"):
            check_invariants(sample)
        del sample["stock"]
        with self.assertRaises(KeyError):
            check_invariants(sample)
