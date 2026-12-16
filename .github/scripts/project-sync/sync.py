"""APP-08 P1. In-memory REST and Project V2 response fixtures only."""
import argparse
from collections import Counter
from dataclasses import dataclass, field
import json
import sys

OWNER = "nguyenthihuyenlinh236"
REPO = OWNER + "/SE2026-T02-Resilient-Order-Workflow"
PROJECT = "PVT_kwHOD-KHZM4BudVc"
FIELD = "PVTSSF_lAHOD-KHZM4BudVczhshvrM"
BACKLOG = "796abade"
DONE = "98236657"
OPTIONS = {
    "status:ready": "e4ed5b78",
    "status:in-progress": "47fc9ee4",
    "status:blocked": "be412779",
    "status:review": "24c3b05e",
    "status:integrating": "6dadeb02",
}
KNOWN = {BACKLOG, DONE, *OPTIONS.values()}
ACTIONS = {"labeled", "unlabeled", "opened", "reopened", "closed"}
ATTEMPTS = 3


class Stop(Exception):
    """A fixed diagnostic code. Never include response text or Issue data."""


class HttpError(Exception):
    def __init__(self, status):
        self.status = status


def require(condition, code="invalid-response"):
    if not condition:
        raise Stop(code)


def valid_number(value):
    return type(value) is int and value > 0


def target(issue):
    labels = issue["labels"]
    require(isinstance(labels, list))
    names = [label["name"] for label in labels]
    require(all(isinstance(name, str) for name in names))
    statuses = [name for name in names if name.strip().lower().startswith("status:")]
    require(len(statuses) <= 1 and all(s in OPTIONS for s in statuses), "status-conflict")
    state, reason = issue["state"], issue.get("state_reason")
    if state == "closed":
        if reason in ("not_planned", "duplicate"):
            return None
        require(reason == "completed", "unknown-state")
        return DONE
    require(state == "open" and reason in (None, "reopened"), "unknown-state")
    return OPTIONS[statuses[0]] if statuses else BACKLOG


@dataclass(frozen=True)
class Item:
    id: str
    option: str | None
    number: int
    node: dict = field(compare=False, repr=False)


class Memory:
    """Model only the approved reads and a single Status mutation. No transport."""

    def __init__(self, issues, pages):
        self.issues = issues
        self.pages = pages
        self.writes = []

    def issue(self, number):
        if number not in self.issues:
            raise HttpError(404)
        return self.issues[number]

    def page(self, cursor):
        return self.pages[cursor]

    def update_status(self, item, option):
        require(option in KNOWN, "invalid-option")
        # Resolve against the current reachable connection, including eligibility and prior value.
        target = index(self).get(item.number)
        require(target == item, "stale-item")
        target.node["fieldValueByName"] = {"optionId": option}
        self.writes.append(("updateProjectV2ItemFieldValue", PROJECT, FIELD, target.id, option))
        return {"data": {"updateProjectV2ItemFieldValue": {"projectV2Item": {"id": target.id}}}}


def transient(error):
    if isinstance(error, HttpError):
        if error.status in (401, 403):
            raise Stop("access-denied")
        if error.status != 429 and not 500 <= error.status < 600:
            raise Stop("http-error")


def read(operation, *args):
    for _ in range(ATTEMPTS):
        try:
            return operation(*args)
        except (HttpError, TimeoutError, ConnectionError) as error:
            transient(error)
    raise Stop("read-exhausted")


def data(response):
    require(isinstance(response, dict))
    require("errors" not in response, "graphql-error")
    return response["data"]


def index(board):
    """Validate the complete connection before planning even one update."""
    cursor = None
    seen, ids, items = set(), set(), {}
    while True:
        require(cursor not in seen, "cursor-cycle")
        seen.add(cursor)
        project = data(read(board.page, cursor))["projectV2"]
        field = project["field"]
        require(project["id"] == PROJECT and project["number"] == 2
                and project["owner"]["login"] == OWNER and field["id"] == FIELD
                and field["name"] == "Status"
                and field["__typename"] == "ProjectV2SingleSelectField"
                and len(field["options"]) == len(KNOWN)
                and {o["id"] for o in field["options"]} == KNOWN, "invalid-config")
        connection = project["items"]
        require(isinstance(connection["nodes"], list))
        for node in connection["nodes"]:
            item_id = node["id"]
            require(isinstance(item_id, str) and item_id and item_id not in ids, "invalid-item")
            ids.add(item_id)
            require(type(node["isArchived"]) is bool)
            content = node["content"]
            if node["isArchived"] or content is None or content["__typename"] != "Issue":
                continue
            if content["repository"]["nameWithOwner"] != REPO:
                continue
            number = content["number"]
            require(valid_number(number) and number not in items, "ambiguous-item")
            value = node["fieldValueByName"]
            option = None if value is None else value["optionId"]
            require(value is None or option in KNOWN, "invalid-option")
            items[number] = Item(item_id, option, number, node)
        info = connection["pageInfo"]
        require(type(info["hasNextPage"]) is bool)
        if not info["hasNextPage"]:
            return items
        cursor = info["endCursor"]
        require(isinstance(cursor, str) and cursor, "missing-cursor")


def current(board, number):
    issue = read(board.issue, number)
    require("pull_request" not in issue and valid_number(issue["number"])
            and issue["number"] == number
            and issue["repository_url"] == "https://api.github.com/repos/" + REPO, "wrong-issue")
    return target(issue)


def apply(board, number, item, simulate):
    for _ in range(ATTEMPTS):
        desired = current(board, number)
        if desired is None:
            return "skipped-policy"
        if item.option == desired:
            return "unchanged"
        if not simulate:
            return "would-update"
        try:
            result = board.update_status(item, desired)
        except (HttpError, TimeoutError, ConnectionError) as error:
            transient(error)
        else:
            # Explicit GraphQL errors (including partial success) always stop.
            if isinstance(result, dict) and "errors" in result:
                raise Stop("graphql-error")
            try:
                ack = result["data"]["updateProjectV2ItemFieldValue"]["projectV2Item"]["id"]
            except (KeyError, TypeError):
                pass  # Lost or incomplete acknowledgement. Verify before any retry.
            else:
                require(ack == item.id, "wrong-ack")
                return "simulated"
        observed = index(board).get(number)
        require(observed and observed.id == item.id, "readback-mismatch")
        if observed.option == desired:
            return "confirmed"
        require(observed == item, "readback-conflict")
        # The old value remains. Next iteration must re-read current Issue state.
    raise Stop("write-exhausted")


def run(board, event=None, *, simulate=False, live=False):
    """Return aggregate audit counts. The event supplies identity only."""
    counts = Counter()
    try:
        require(live is False and type(simulate) is bool and isinstance(board, Memory), "live-disabled")
        number = None
        if event is not None:
            require(event["action"] in ACTIONS and event["repository"]["full_name"] == REPO
                    and "pull_request" not in event["issue"], "wrong-event")
            number = event["issue"]["number"]
            require(valid_number(number), "wrong-event")
        items = index(board)
        if number is not None and number not in items:
            return Counter({"missing": 1})
        for key in items if number is None else [number]:
            counts[apply(board, key, items[key], simulate)] += 1
    except Stop as error:
        counts["error-" + error.args[0]] += 1
    except (KeyError, TypeError, ValueError, AttributeError):
        counts["error-invalid-response"] += 1
    return counts


def main():
    parser = argparse.ArgumentParser(description="P1 offline fixtures only")
    parser.add_argument("fixture")
    parser.add_argument("--action", choices=sorted(ACTIONS), help="replay action for the first synthetic Issue")
    parser.add_argument("--simulate", action="store_true", help="change in-memory fixture only")
    args = parser.parse_args()
    try:
        with open(args.fixture, encoding="utf-8") as source:
            fixture = json.load(source)
        issues = {issue["number"]: issue for issue in fixture["issues"]}
        pages = {page["after"]: page["response"] for page in fixture["pages"]}
        require(len(issues) == len(fixture["issues"]) and all(map(valid_number, issues)))
        require(len(pages) == len(fixture["pages"]) and None in pages)
        event = fixture.get("event")
        if args.action:
            require(issues and event is None)
            event = {"repository": {"full_name": REPO}, "action": args.action,
                     "issue": {"number": next(iter(issues))}}
        counts = run(Memory(issues, pages), event, simulate=args.simulate)
    except (Stop, OSError, ValueError, TypeError, KeyError, AttributeError):
        counts = {"error-invalid-fixture": 1}
    print("### APP-08 P1 · offline only")
    for code, count in sorted(counts.items()):
        print(f"- {code} × {count}")
    return int(any(code.startswith("error-") for code in counts))


if __name__ == "__main__":
    sys.exit(main())
