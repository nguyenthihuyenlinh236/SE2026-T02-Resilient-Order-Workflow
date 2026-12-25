import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from contextlib import ExitStack, redirect_stdout
from io import StringIO
from unittest.mock import Mock, patch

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
        self.assertEqual(
            {"AC": 46, "MQ": 16},
            {prefix: sum(row["id"].startswith(prefix) and row["status"] == "BLOCKED"
                         for row in self.rows) for prefix in ("AC", "MQ")},
        )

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
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "unsupported runtime execution command"):
            matrix.validate(self.rows, self.sources, self.evidence)
        # Exercise the positive path with a requirement-scoped test registration.
        registered = {row["id"]: frozenset({tuple(row["command"])})}
        with patch.object(matrix, "RUNTIME_COMMANDS", registered):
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

    def test_plan_output_cannot_be_relabelled_runtime_pass(self):
        command = ["python3", "tests/resilience/scenarios.py", "plan", "order"]
        result = subprocess.run(
            command, cwd=matrix.ROOT, capture_output=True, text=True, check=True,
        )
        plan = json.loads(result.stdout)
        self.assertEqual("NOT_RUN", plan["status"])
        self.assertFalse(plan["executed"])

        row = next(row for row in self.rows if row["id"] == "AC-01.1")
        row.update(status="PASS", blocker=None, evidence="plan.json", seed=plan["seed"],
                   sha="a" * 40, config={"case": "order"}, command=command,
                   actual="Order plan generated")
        manifest = {
            **{key: row[key] for key in ("scope", "sha", "seed", "config", "command", "actual")},
            "executed": True, "status": "PASS", "exit_code": result.returncode,
            "assertions": [{"requirement": row["id"], "expected": "plan generated",
                            "observed": "plan generated", "passed": True}],
        }
        (self.evidence / "plan.json").write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "unsupported runtime execution command"):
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


class ServiceLifecycleTests(unittest.TestCase):
    def smoke(self, exit_code):
        with TemporaryDirectory() as directory:
            output = Path(directory)
            jar = output / "fixture.jar"
            jar.write_bytes(b"fixture")
            jars = dict.fromkeys(harness.SERVICES, jar)
            processes = {name: Mock(returncode=None) for name in jars}
            for process in processes.values():
                process.poll.side_effect = lambda process=process: process.returncode
            cleaned = []

            def launch(name, _jar, _timeout, timeline):
                process = processes[name]
                self.assertIsNone(process.poll())
                harness.event(timeline, name, "ready")
                stack.callback(cleaned.append, name)
                return process

            def snapshot(*, seed):
                self.assertEqual(33, seed)
                processes["order"].returncode = exit_code
                return [harness.assertion("database fixture", "readable", "readable")]

            with (
                patch.object(harness, "LocalRun") as local,
                patch.object(harness, "service_jars", return_value=(jars, "17")),
                patch.object(harness, "git_value", return_value="fixture"),
                patch.object(harness.signal, "signal"),
                patch.object(sys, "argv", ["harness.py", "--seed", "33", "--services",
                                         "--output", directory]),
                redirect_stdout(StringIO()),
            ):
                def owned_run(_run_id, exit_stack):
                    nonlocal stack
                    stack = exit_stack
                    stack.callback(cleaned.append, "infrastructure")
                    return owned

                stack = None
                owned = local.return_value
                local.side_effect = owned_run
                owned.start.return_value = {}
                owned.service.side_effect = launch
                owned.snapshot.side_effect = snapshot

                code = harness.main()
                manifest = json.loads(next(output.glob("issue33-*/manifest.json")).read_text())

            self.assertEqual([*reversed(harness.SERVICES), "infrastructure"], cleaned)
            self.assertTrue(manifest["assertions"][0]["passed"])
            self.assertEqual(harness.SERVICES, tuple(
                item["service"] for item in manifest["timeline"] if item["status"] == "ready"
                and item["service"] in harness.SERVICES
            ))
            return code, manifest

    def test_service_exit_after_readiness_fails_smoke_and_cleans_up(self):
        code, manifest = self.smoke(exit_code=1)
        self.assertEqual((1, "FAIL"), (code, manifest["status"]))
        self.assertEqual("order exited after readiness (exit 1)", manifest["actual"])

    def test_service_exit_zero_before_cleanup_is_also_unexpected(self):
        code, manifest = self.smoke(exit_code=0)
        self.assertEqual((1, "FAIL"), (code, manifest["status"]))
        self.assertEqual("order exited after readiness (exit 0)", manifest["actual"])

    def test_services_alive_until_intentional_cleanup_pass(self):
        code, manifest = self.smoke(exit_code=None)
        self.assertEqual((0, "PASS"), (code, manifest["status"]))


if __name__ == "__main__":
    unittest.main()
