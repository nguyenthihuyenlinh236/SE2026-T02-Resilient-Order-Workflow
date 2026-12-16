import ast
import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from sync import BACKLOG, DONE, FIELD, PROJECT, HttpError, Memory, REPO, run

HERE = Path(__file__).resolve().parent
READY = "e4ed5b78"


class SyncTests(unittest.TestCase):
    def setUp(self):
        self.fixture = json.loads((HERE / "demo.json").read_text())
        self.issue = self.fixture["issues"][0]
        self.response = self.fixture["pages"][0]["response"]
        self.project = self.response["data"]["projectV2"]
        self.nodes = self.project["items"]["nodes"]
        self.item = self.nodes[0]
        self.board = Memory({79: self.issue}, {None: self.response})
        self.event = {"repository": {"full_name": REPO}, "action": "labeled",
                      "issue": {"number": 79, "state": "closed", "labels": [{"name": "status:blocked"}]}}

    def apply(self, outcome="simulated"):
        self.assertEqual(run(self.board, self.event, simulate=True), {outcome: 1})

    def test_exact_options_and_only_status_mutation(self):
        for label, option in [(None, "796abade"), ("ready", READY), ("in-progress", "47fc9ee4"),
                              ("blocked", "be412779"), ("review", "24c3b05e"), ("integrating", "6dadeb02")]:
            with self.subTest(label=label):
                self.item["fieldValueByName"] = None
                self.issue["labels"] = [{"name": "priority:P1"}]
                if label:
                    self.issue["labels"].append({"name": "status:" + label})
                before = copy.deepcopy(self.issue)
                self.apply()
                self.assertEqual(self.issue, before)
                self.assertEqual(self.board.writes[-1], ("updateProjectV2ItemFieldValue",
                    "PVT_kwHOD-KHZM4BudVc", "PVTSSF_lAHOD-KHZM4BudVczhshvrM", "mock-item", option))
                self.apply("unchanged")
        self.assertEqual(len(self.board.writes), 6)

    def test_closed_reopened_and_unapproved_reasons(self):
        self.issue["state"] = "closed"
        for reason in ("duplicate", "not_planned", None, "other"):
            self.issue["state_reason"] = reason
            self.apply("skipped-policy" if reason in ("duplicate", "not_planned") else "error-unknown-state")
        self.assertFalse(self.board.writes)
        self.issue["state_reason"] = "completed"
        self.apply()
        self.assertEqual(self.board.writes[-1][-1], "98236657")
        self.issue.update(state="open", state_reason="reopened", labels=[])
        self.apply()
        self.assertEqual(self.board.writes[-1][-1], BACKLOG)

    def test_all_actions_stale_events_duplicates_and_late_pr_link_drift(self):
        self.apply()
        for action in ("closed", "opened", "reopened", "unlabeled", "labeled"):
            self.event["action"] = action
            self.apply("unchanged")
        self.assertEqual(len(self.board.writes), 1)
        self.item["fieldValueByName"]["optionId"] = DONE
        self.assertEqual(run(self.board, simulate=True), {"simulated": 1})
        self.assertEqual(run(self.board, simulate=True), {"unchanged": 1})
        self.assertEqual(self.board.writes[-1][-1], READY)

    def test_unknown_or_multiple_status_always_fail_closed(self):
        for labels in (["status:other"], ["status:ready", "status:review"],
                       ["status:ready"] * 2, ["Status:ready"], ["status:"]):
            self.issue["labels"] = [{"name": name} for name in labels]
            self.apply("error-status-conflict")
        self.issue.update(state="closed", state_reason="completed")
        self.apply("error-status-conflict")
        self.assertFalse(self.board.writes)

    def test_existing_active_repository_issues_only(self):
        self.nodes.clear()
        self.apply("missing")
        for change in ({"isArchived": True}, {"content": None},
                       {"content": {"__typename": "DraftIssue"}},
                       {"content": {"__typename": "PullRequest"}},
                       {"content": {"__typename": "Issue", "repository": {"nameWithOwner": "foreign"}}}):
            self.nodes[:] = [dict(self.item, **change)]
            self.apply("missing")
            self.assertEqual(run(self.board, simulate=True), {})
        self.assertFalse(self.board.writes)

    def test_foreign_pr_and_invalid_events(self):
        for change in ({"action": "edited"}, {"repository": {"full_name": "foreign"}},
                       {"issue": {"number": 79, "pull_request": {}}}, {"issue": {"number": True}}):
            self.assertEqual(run(self.board, dict(self.event, **change), simulate=True), {"error-wrong-event": 1})
        for change in ({"repository_url": "other"}, {"number": 78}, {"pull_request": {}}):
            self.board.issues[79] = dict(self.issue, **change)
            self.apply("error-wrong-issue")
        self.assertFalse(self.board.writes)

    def paginate(self):
        second = copy.deepcopy(self.response)
        self.board.pages["next"] = second
        self.project["items"]["pageInfo"].update(hasNextPage=True, endCursor="next")
        return second["data"]["projectV2"]["items"]

    def test_unreachable_archived_duplicate_cannot_intercept_update(self):
        extra = copy.deepcopy(self.response)
        archived = extra["data"]["projectV2"]["items"]["nodes"][0]
        archived["isArchived"] = True
        self.board.pages = {"unreachable": extra, None: self.response}
        self.apply()
        self.assertEqual(archived["fieldValueByName"]["optionId"], BACKLOG)
        self.assertEqual(self.item["fieldValueByName"]["optionId"], READY)
        self.assertEqual(self.board.writes, [("updateProjectV2ItemFieldValue",
                                            PROJECT, FIELD, self.item["id"], READY)])
        self.apply("unchanged")
        self.assertEqual(len(self.board.writes), 1)

    def test_item_archived_after_planning_is_not_written_or_audited(self):
        def archive(number):
            self.item["isArchived"] = True
            return self.issue

        self.board.issue = archive
        self.apply("error-stale-item")
        self.assertEqual(self.item["fieldValueByName"]["optionId"], BACKLOG)
        self.assertFalse(self.board.writes)

    def test_paginated_reconciliation(self):
        self.paginate()
        self.item["content"]["number"] = 80
        self.item["id"] = "another"
        self.board.issues[80] = dict(self.issue, number=80, state="closed", state_reason="completed")
        self.apply()
        self.assertEqual(self.board.writes[-1][-2], "mock-item")
        self.assertEqual(run(self.board, simulate=True), {"unchanged": 1, "simulated": 1})
        self.assertEqual(self.board.writes[-1][-2:], ("another", DONE))

    def test_pagination_errors_prevent_even_first_page_writes(self):
        second = self.paginate()
        second["nodes"][0]["id"] = "duplicate"
        self.apply("error-ambiguous-item")
        second["nodes"].clear()
        second["pageInfo"].update(hasNextPage=True, endCursor="next")
        self.apply("error-cursor-cycle")
        second["pageInfo"]["endCursor"] = None
        self.apply("error-missing-cursor")
        self.board.pages["next"]["errors"] = [{"message": "sensitive"}]
        self.apply("error-graphql-error")
        self.assertFalse(self.board.writes)

    def test_config_mismatch(self):
        field = self.project["field"]
        for obj, key, value in [(self.project, "id", "other"), (self.project, "number", 3),
                                (self.project["owner"], "login", "other"), (field, "name", "not Status"),
                                (field, "id", "other"), (field, "options", []), (field, "__typename", "text")]:
            with patch.dict(obj, {key: value}):
                self.apply("error-invalid-config")
        self.item["fieldValueByName"]["optionId"] = "unapproved"
        self.apply("error-invalid-option")
        self.assertFalse(self.board.writes)

    def test_access_errors_and_bounded_reads(self):
        for status, attempts, reason in [(401, 1, "access-denied"), (403, 1, "access-denied"),
                                         (404, 1, "http-error"), (429, 3, "read-exhausted"),
                                         (500, 3, "read-exhausted"), (503, 3, "read-exhausted")]:
            self.board.issue = Mock(side_effect=HttpError(status))
            self.apply("error-" + reason)
            self.assertEqual(self.board.issue.call_count, attempts)
        self.board.issue = Mock(side_effect=[HttpError(429), HttpError(502), self.issue])
        self.apply()

    def test_auth_and_graphql_write_errors_do_not_retry(self):
        for status in (401, 403):
            self.board.update_status = Mock(side_effect=HttpError(status))
            self.apply("error-access-denied")
            self.board.update_status.assert_called_once()
        self.board.update_status = Mock(return_value={"data": {}, "errors": [{"message": "private"}]})
        self.apply("error-graphql-error")
        self.board.update_status.assert_called_once()

    def test_lost_ack_with_committed_change_reads_back_without_resending(self):
        write = self.board.update_status

        def lost(item, desired):
            write(item, desired)
            raise TimeoutError()

        self.board.update_status = lost
        self.apply("confirmed")
        self.assertEqual(len(self.board.writes), 1)

    def test_ambiguous_write_rechecks_issue_before_retry(self):
        self.board.issue = Mock(side_effect=[self.issue, dict(self.issue, labels=[])])
        self.board.update_status = Mock(side_effect=HttpError(503))
        self.apply("unchanged")
        self.board.update_status.assert_called_once()

    def test_readback_unavailable_or_changed_never_blindly_retries(self):
        for change, outcome in [({"isArchived": True}, "readback-mismatch"),
                                ({"id": "replaced"}, "readback-mismatch"),
                                ({"fieldValueByName": {"optionId": DONE}}, "readback-conflict")]:
            changed = copy.deepcopy(self.response)
            changed["data"]["projectV2"]["items"]["nodes"][0].update(change)
            self.board.page = Mock(side_effect=[self.response, changed])
            self.board.update_status = Mock(return_value=None)
            self.apply("error-" + outcome)
            self.board.update_status.assert_called_once()
        self.board.page = Mock(side_effect=[self.response, HttpError(403)])
        self.board.update_status = Mock(side_effect=ConnectionError())
        self.apply("error-access-denied")
        self.board.update_status.assert_called_once()

    def test_bounded_writes_and_readback_after_last_attempt(self):
        self.board.page = Mock(return_value=self.response)
        self.board.update_status = Mock(side_effect=[HttpError(429), HttpError(500), TimeoutError()])
        self.apply("error-write-exhausted")
        self.assertEqual(self.board.update_status.call_count, 3)
        self.assertEqual(self.board.page.call_count, 4)

    def test_live_disabled_even_when_configured_and_default_dry_run(self):
        with patch.dict("os.environ", {"PROJECT_SYNC_ENABLED": "true", "PROJECT_TOKEN": "sentinel"}):
            self.assertEqual(run(self.board), {"would-update": 1})
            self.assertEqual(run(self.board, live=True, simulate=True), {"error-live-disabled": 1})
            self.assertFalse(self.board.writes)
        tree = ast.parse((HERE / "sync.py").read_text())
        imports = {alias.name for node in ast.walk(tree) if isinstance(node, ast.Import) for alias in node.names}
        imports.update(node.module for node in ast.walk(tree) if isinstance(node, ast.ImportFrom))
        self.assertLessEqual(imports, {"argparse", "json", "sys", "collections", "dataclasses"})

    def test_summary_never_echoes_untrusted_text(self):
        self.issue["labels"] = [{"name": "status:secret\n## injected"}]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "case.json"
            path.write_text(json.dumps(self.fixture))
            result = subprocess.run([sys.executable, "-B", str(HERE / "sync.py"), str(path)],
                                    capture_output=True, text=True, env={"PROJECT_SYNC_ENABLED": "true"})
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, "### APP-08 P1 · offline only\n- error-status-conflict × 1\n")
        self.assertEqual(result.stderr, "")

    def test_workflow_isolation(self):
        workflow = (HERE.parents[1] / "workflows/issue-project-sync.yml").read_text()
        for forbidden in ("pull_request_target", "secrets", "github.token", "write-all", ": write"):
            self.assertNotIn(forbidden, workflow.lower())
        offline, reserved = workflow.split("  project:\n")
        self.assertIn("persist-credentials: false", offline)
        self.assertNotIn("vars.", offline)
        self.assertIn("default: true", offline)
        self.assertIn("false && github.event_name != 'pull_request'", reserved)
        self.assertIn("default_branch == 'dev'", reserved)
        self.assertIn("github.ref == 'refs/heads/dev'", reserved)
        self.assertIn("vars.PROJECT_SYNC_ENABLED == 'true'", reserved)
        self.assertNotIn("uses:", reserved)
        self.assertIn("run: exit 1", reserved)

    def test_retry_after_failed_write_uses_same_item_and_updated_labels(self):
        write = self.board.update_status
        calls = []

        def uncertain(item, desired):
            calls.append((item.id, desired))
            if len(calls) == 1:
                self.issue["labels"] = [{"name": "status:blocked"}]
                raise HttpError(429)
            return write(item, desired)

        self.board.update_status = uncertain
        self.apply()
        self.assertEqual(calls, [("mock-item", READY), ("mock-item", "be412779")])
        self.assertEqual(len(self.board.writes), 1)

    def test_dry_run_and_simulation_cli_never_persist(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "case.json"
            for args, code in [([], "would-update"), (["--action", "closed"], "would-update"),
                               (["--simulate"], "simulated")]:
                original = json.dumps(self.fixture)
                path.write_text(original)
                result = subprocess.run([sys.executable, "-B", str(HERE / "sync.py"), str(path), *args],
                                        capture_output=True, text=True, env={})
                self.assertEqual(result.returncode, 0)
                self.assertIn(code, result.stdout)
                self.assertEqual(path.read_text(), original)

    def test_malformed_fixture_rejected_before_planning(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "case.json"
            for fixture in [{}, dict(self.fixture, pages=self.fixture["pages"] * 2),
                            dict(self.fixture, issues=[self.issue, self.issue])]:
                path.write_text(json.dumps(fixture))
                result = subprocess.run([sys.executable, "-B", str(HERE / "sync.py"), str(path), "--simulate"],
                                        capture_output=True, text=True, env={})
                self.assertEqual(result.returncode, 1)
                self.assertIn("error-invalid-fixture", result.stdout)
