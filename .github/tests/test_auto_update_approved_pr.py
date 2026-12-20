"""Run the exact workflow heredoc offline, including request construction."""
import io
import json
import os
import textwrap
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError

WORKFLOW = Path(__file__).parents[1] / "workflows/auto-update-approved-pr.yml"
SCRIPT = textwrap.dedent(WORKFLOW.read_text().split("python3 - <<'PY'\n")[1]).rsplit("\nPY", 1)[0]
API = "https://api.github.com/repos/org/project"
END = {"hasNextPage": False}


def pr(number=1, **changes):
    sha = str(number) * 40
    job = dict(name="Maven build and test", status="COMPLETED", conclusion="SUCCESS",
               checkSuite=dict(app=dict(databaseId=15368), commit=dict(oid=sha)))
    rollup = dict(state="SUCCESS", contexts=dict(pageInfo=END, nodes=[job]))
    approval = dict(author=dict(login="reviewer"), authorAssociation="COLLABORATOR", state="APPROVED")
    return dict(number=number, state="OPEN", isDraft=False, isCrossRepository=False,
                baseRefName="dev", headRefName="feature", headRefOid=sha,
                author=dict(login="writer"), latestOpinionatedReviews=dict(pageInfo=END, nodes=[approval]),
                reviewDecision="APPROVED", autoMergeRequest=dict(enabledAt="2026-12-21T00:00:00Z"),
                mergeable="MERGEABLE", mergeStateStatus="BEHIND",
                commits=dict(nodes=[dict(commit=dict(oid=sha, statusCheckRollup=rollup))])) | changes


class Selection(unittest.TestCase):
    def invoke(self, *items, fresh=None, behind=2, fail=None, token="dummy", error=False):
        writes = []
        reads = []

        def respond(req, timeout):
            url = req.full_url
            method = req.get_method()
            if method == "PUT":
                writes.append((url, json.loads(req.data)))
            else:
                reads.append(url)
            if method == fail:
                raise HTTPError(url, 403, "private", {}, None)
            if method == "POST":
                self.assertEqual(url, "https://api.github.com/graphql")
                number = json.loads(req.data)["variables"].get("number")
                if number:
                    current = (fresh or {}).get(number, next(p for p in items if p["number"] == number))
                    repository = dict(pullRequest=current)
                else:
                    repository = dict(pullRequests=dict(nodes=items, pageInfo=END))
                body = dict(data=dict(repository=repository))
            elif method == "GET":
                self.assertIn(url, [API + "/compare/dev..." + p["headRefOid"] for p in items])
                body = dict(behind_by=behind)
            else:
                self.assertEqual(method, "PUT")
                body = {}
            response = io.BytesIO(json.dumps(body).encode())
            response.status = 202 if method == "PUT" else 200
            return response

        env = dict(GITHUB_REPOSITORY="org/project", READ_TOKEN="read", UPDATE_TOKEN=token)
        log = io.StringIO()
        with patch.dict(os.environ, env, clear=True), patch("urllib.request.urlopen", respond), redirect_stdout(log):
            try:
                exec(compile(SCRIPT, str(WORKFLOW), "exec"), {})
            except SystemExit as exc:
                self.assertEqual(bool(exc.code), error)
                self.assertNotIn("private", str(exc))
            else:
                self.assertFalse(error)
        if not token:
            self.assertFalse(reads)
        self.assertNotIn("private", log.getvalue())
        return writes

    def test_failed_pending_unknown_do_not_block(self):
        for state in ("FAILURE", "PENDING", None):
            p = pr()
            p["commits"]["nodes"][0]["commit"]["statusCheckRollup"] = dict(state=state) if state else None
            self.assertEqual(self.invoke(p, pr(2)), [(API + "/pulls/2/update-branch", {"expected_head_sha": "2"*40})])

    def test_one_put(self):
        self.assertEqual(self.invoke(pr(2), pr()), [(API + "/pulls/1/update-branch", {"expected_head_sha": "1"*40})])

    def test_empty(self):
        self.assertFalse(self.invoke())

    def test_ancestry(self):
        for state in ("CLEAN", "BLOCKED"):
            self.assertEqual(len(self.invoke(pr(mergeStateStatus=state))), 1)

    def test_up_to_date(self):
        self.assertFalse(self.invoke(pr(), behind=0))

    def test_scope(self):
        for change in [dict(isDraft=True), dict(isCrossRepository=True), dict(baseRefName="main"),
                       dict(state="CLOSED"), dict(reviewDecision=None), dict(reviewDecision="CHANGES_REQUESTED")]:
            self.assertFalse(self.invoke(pr(**change)))

    def test_review(self):
        for change in [dict(state="CHANGES_REQUESTED"), dict(authorAssociation="NONE"), dict(author=dict(login="writer"))]:
            p = pr()
            p["latestOpinionatedReviews"]["nodes"][0].update(change)
            self.assertFalse(self.invoke(p))

    def test_opt_in(self):
        self.assertFalse(self.invoke(pr(autoMergeRequest=None)))

    def test_required_job(self):
        for change in [dict(name="pr-smoke"), dict(status="QUEUED"), dict(conclusion="SKIPPED"),
                       dict(conclusion="FAILURE"), dict(checkSuite=dict(commit=dict(oid="old"))),
                       dict(checkSuite=dict(commit=dict(oid="1"*40), app=dict(databaseId=1)))]:
            p = pr()
            p["commits"]["nodes"][0]["commit"]["statusCheckRollup"]["contexts"]["nodes"][0].update(change)
            self.assertFalse(self.invoke(p))

    def test_conflict(self):
        for state in ("CONFLICTING", "UNKNOWN"):
            self.assertFalse(self.invoke(pr(mergeable=state)))

    def test_head_changed(self):
        self.assertFalse(self.invoke(pr(), fresh={1: pr(headRefOid="new")}))

    def test_recheck(self):
        for change in [dict(autoMergeRequest=None), dict(reviewDecision="REVIEW_REQUIRED")]:
            self.assertFalse(self.invoke(pr(), fresh={1: pr(**change)}))

    def test_fallback(self):
        self.assertEqual(self.invoke(pr(), pr(2), fresh={1: pr(isDraft=True)})[0][0], API + "/pulls/2/update-branch")

    def test_list_error(self):
        self.assertFalse(self.invoke(pr(), fail="POST", error=True))

    def test_read_error(self):
        self.assertFalse(self.invoke(pr(), fail="GET", error=True))

    def test_no_retry_after_write_error(self):
        self.assertEqual(len(self.invoke(pr(), pr(2), fail="PUT", error=True)), 1)

    def test_missing_secret(self):
        self.assertFalse(self.invoke(pr(), token=""))
