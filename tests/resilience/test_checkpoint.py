import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from contextlib import ExitStack
from unittest.mock import patch

import harness
import matrix
import scenarios


class MatrixTests(unittest.TestCase):
    def setUp(self):
        self.rows = matrix.load_matrix()
        self.sources = matrix.source_requirements()
        self.directory = TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.evidence = Path(self.directory.name)

    def test_exact_counts_and_umbrella(self):
        self.assertEqual((46, 16), (len(matrix.AC_IDS), len(matrix.MQ_IDS)))
        self.assertEqual(set(self.sources), {row["id"] for row in self.rows})
        self.assertNotIn("AC-13", self.sources)

    def test_source_change_and_duplicate_rejected(self):
        for relative in (matrix.AC_DOC, matrix.MQ_DOC):
            destination = self.evidence / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_text((matrix.ROOT / relative).read_text())
        with (self.evidence / matrix.AC_DOC).open("a") as source:
            source.write("\n### AC-01.1 – Duplicate\n")
        with self.assertRaisesRegex(ValueError, "source requirement IDs changed"):
            matrix.source_requirements(self.evidence)
        with self.assertRaisesRegex(ValueError, "matrix IDs differ"):
            matrix.validate(self.rows + self.rows[:1], self.sources, self.evidence)

    def test_unexecuted_rows_cannot_contain_evidence(self):
        self.rows[0]["evidence"] = "component-ci.json"
        with self.assertRaisesRegex(ValueError, "unexecuted row"):
            matrix.validate(self.rows, self.sources, self.evidence)

    def test_pass_requires_recorded_execution_and_matching_requirement(self):
        # Deliberately synthetic validator fixture. It never enters the acceptance matrix.
        row = self.rows[0]
        row.update(
            status="PASS", blocker=None, evidence="fixture.json", sha="a" * 40, seed=33,
            config={"test": "validator fixture"}, command=["fixture-test"], actual="one test effect",
        )
        with self.assertRaisesRegex(ValueError, "fixture.json"):
            matrix.validate(self.rows, self.sources, self.evidence)
        path = self.evidence / "fixture.json"
        manifest = {
            **{key: row[key] for key in ("scope", "sha", "seed", "config", "command", "actual")},
            "executed": True, "status": "PASS", "exit_code": 0,
            "assertions": [{"requirement": row["id"], "expected": "one", "observed": "one", "passed": True}],
        }
        for changes, message in (
            ({"scope": "component"}, "scope"),
            ({"executed": False}, "metadata"),
            ({"assertions": []}, "assertions"),
            ({"seed": 34}, "seed"),
            ({"exit_code": 2}, "metadata"),
        ):
            with self.subTest(changes=changes):
                path.write_text(json.dumps({**manifest, **changes}))
                with self.assertRaisesRegex(ValueError, message):
                    matrix.validate(self.rows, self.sources, self.evidence)
        path.write_text(json.dumps(manifest))
        matrix.validate(self.rows, self.sources, self.evidence)
        row["evidence"] = "../outside.json"
        with self.assertRaisesRegex(ValueError, "inside"):
            matrix.validate(self.rows, self.sources, self.evidence)


class PlanningTests(unittest.TestCase):
    def test_fresh_race_fixtures_and_categories(self):
        first = list(scenarios.race_plan(33, 1000))
        self.assertEqual(first, list(scenarios.race_plan(33, 1000)))
        self.assertEqual(1000, len({row["order_fixture_id"] for row in first}))
        self.assertEqual(set(scenarios.TTL_CATEGORIES), {row["timing"] for row in first})
        self.assertEqual(set(scenarios.RACE_COMPETITORS), {row["contender"] for row in first})
        self.assertNotEqual(first[0]["order_fixture_id"], next(scenarios.race_plan(34, 1))["order_fixture_id"])

    def test_replay_minimum_and_distinct_operation_keys(self):
        plans = list(scenarios.replay_plan(33, 10))
        self.assertEqual(len(plans), len({plan["command_key"] for plan in plans}))
        self.assertTrue(all(plan["executions"] == 10 for plan in plans))
        with self.assertRaises(ValueError):
            list(scenarios.replay_plan(33, 9))

    def test_unauthorized_runtime_exits_blocked(self):
        result = subprocess.run(
            [sys.executable, str(matrix.HERE / "scenarios.py"), "run", "race"],
            text=True, capture_output=True, check=False,
        )
        self.assertEqual(2, result.returncode, result.stderr)
        body = json.loads(result.stdout)
        self.assertEqual("BLOCKED", body["status"])
        self.assertFalse(body["executed"])
        self.assertNotIn("iterations", body)


class IsolationTests(unittest.TestCase):
    def test_only_numeric_loopback_binding(self):
        self.assertEqual(43210, harness.loopback_port("127.0.0.1:43210\n"))
        for endpoint in ("0.0.0.0:123", "localhost:123", "127.0.0.1:65536",
                         "127.0.0.1:123\n0.0.0.0:123", "[::1]:123"):
            with self.subTest(endpoint=endpoint), self.assertRaises(RuntimeError):
                harness.loopback_port(endpoint)

    def test_cleanup_requires_matching_id_and_run_label(self):
        with ExitStack() as stack:
            local = harness.LocalRun("test-run", stack)
            resource = "a" * 64
            for output in (f"{resource} other-run", f"{'b' * 64} test-run"):
                with patch.object(local, "docker") as docker:
                    docker.return_value.stdout = output
                    with self.assertRaisesRegex(RuntimeError, "unowned"):
                        local.cleanup("container", resource)
                    self.assertEqual(1, docker.call_count)
            with patch.object(local, "docker") as docker:
                docker.return_value.stdout = f"{resource} test-run"
                local.cleanup("container", resource)
                docker.assert_called_with("container", "rm", "--force", "--volumes", resource)

    def test_wait_succeeds_or_reaches_deadline(self):
        self.assertIsNone(harness.wait_for("ready", lambda _: True, 0.05))
        with self.assertRaisesRegex(TimeoutError, "never ready"):
            harness.wait_for("never ready", lambda _: False, 0.02)

    def test_artifacts_are_created_once(self):
        with TemporaryDirectory() as path:
            target = Path(path) / "manifest.json"
            harness.artifact(target, {"status": "BLOCKED", "assertions": []})
            self.assertEqual("BLOCKED", json.loads(target.read_text())["status"])
            with self.assertRaises(FileExistsError):
                harness.artifact(target, {"status": "PASS"})


if __name__ == "__main__":
    unittest.main()
