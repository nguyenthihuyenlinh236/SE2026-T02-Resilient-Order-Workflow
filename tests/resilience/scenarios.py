"""Dependency-gated case definitions and deterministic future execution plans."""

import argparse
import json
import sys
from uuid import NAMESPACE_URL, uuid5

from matrix import load_matrix

TTL_CATEGORIES = ("before_ttl", "equal_ttl", "after_ttl", "lock_wait_crossing_ttl")
RACE_COMPETITORS = ("expiry", "failure")
CRASH_BOUNDARIES = ("durable_intent", "dispatch", "gate", "owner_effect", "terminal_commit", "outbox", "ack")
REPLAY_OPERATIONS = (
    "create", "reserve", "capture", "commit", "release", "cancel", "undo",
    "refund", "inventory_closure", "payment_closure", "notification_consumer",
)
CASE_STEPS = {
    "order": ("Authenticate and acquire CSRF via the approved public API.",
              "Use owner-scoped Create/Get; compare accepted snapshot and operation ordering."),
    "reserve": ("Inject reject, late response or lost response through the owner fixture.",
                "Observe both Reserve/Cancel lock orders, journal and balance; A 404 alone never proves no effect."),
    "capture": ("Schedule owner IN_PROGRESS, UNKNOWN, lost response and verified FAILED separately.",
                "Record stable operation identity, Attempt authorization and journal before retry or TTL claim."),
    "failure": ("Inject retryable failure and Commit UNKNOWN, plus failure during compensation.",
                "Assert reconciliation precedes re-dispatch or compensation; compare owner effects."),
    "ttl": ("Use owner DB decision time. Arrange UNKNOWN, IN_PROGRESS, late Capture and expiry claim.",
            "Record claim generation; compare compensation authorization and terminal state."),
    "refund": ("Inject lost response or final FAILED after a verified successful Capture.",
               "Compare full credit against the debit; verify terminal Order immutability and Saga-only late recovery."),
    "messaging": ("Use real publisher, provisioned broker, intake and worker for the applicable MQ row.",
                  "Collect message identity, confirm/return or ACK timeline and durable snapshots."),
    "crash": ("Pause at the selected checkpoint and kill the owned process; restart the same artifact with its durable stores.",
              "Also expire and renew leases; compare generations and verify stale dispatch cannot mutate authority.",
              "Check durable work before/after restart, compare owner snapshots and keep old evidence distinct from authority."),
    "race": ("Feed a fresh Order to two synchronized contenders per iteration.",
             "Measure the decision clock after lock acquisition; assert one terminal state and one Outbox record."),
    "replay": ("Execute the same stable command identity N times per operation, then vary the business hash.",
               "Compare original and replay snapshots; confirm no duplicate effect and reject conflicting identity."),
    "closure": ("Drive stale/duplicate Closure plus both Commit versus Release/Cancel lock orders.",
                "Verify late Reserve/Commit and evidence mismatch fail closed; compare stock and payment journals."),
    "invariants": ("Collect each owner DB independently before the action and through the approved observation window.",
                   "Compare stock, balance, ledger, terminal event cardinality and orphan/notification state."),
    "operations": ("Record approved clocks, recovery bounds, retention policy and failure configuration.",
                   "Collect safe audit and liveness evidence; leave unresolved policy values unset."),
}


def fixture_id(seed, purpose, index):
    return str(uuid5(NAMESPACE_URL, f"app08/issue33/{seed}/{purpose}/{index}"))


def race_plan(seed, iterations):
    if not 1 <= iterations <= 100_000:
        raise ValueError("iterations must be 1–100000 for plan generation")
    groups = [(timing, peer) for timing in TTL_CATEGORIES for peer in RACE_COMPETITORS]
    for index in range(iterations):
        timing, contender = groups[index % len(groups)]
        yield {
            "iteration": index,
            "seed": seed,
            "order_fixture_id": fixture_id(seed, "race", index),
            "correlation_id": fixture_id(seed, "race-correlation", index),
            "timing": timing,
            "contender": contender,
            "assertions": ["post-lock DB decision time classifies timing", "Confirm only before expiry",
                           "one terminal state and one Outbox record", "owner invariants"],
        }


def replay_plan(seed, executions):
    if not 10 <= executions <= 100_000:
        raise ValueError("executions per operation must be 10–100000 for plan generation")
    for index, operation in enumerate(REPLAY_OPERATIONS):
        yield {
            "operation": operation, "seed": seed, "executions": executions,
            "fixture_id": fixture_id(seed, "replay-fixture", index),
            "command_key": fixture_id(seed, "replay-command", index),
            "assertions": ["same authoritative snapshot", "at most one business effect",
                           "same key with different business hash conflicts without mutation"],
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("plan", "run"))
    parser.add_argument("case", choices=CASE_STEPS)
    parser.add_argument("--seed", type=int, default=33)
    parser.add_argument("--iterations", type=int, default=8)
    parser.add_argument("--executions", type=int, default=10)
    args = parser.parse_args()
    rows = [row for row in load_matrix() if row["entrypoint"].endswith(f" plan {args.case}")]
    result = {
        "case": args.case,
        "scope": "scenario-preparation",
        "executed": False,
        "status": "BLOCKED" if args.action == "run" else "NOT_RUN",
        "steps": CASE_STEPS[args.case],
        "requirements": {row["id"]: row["blocker"] for row in rows},
        "reason": "runtime adapters and acceptance authorization pending",
        "seed": args.seed,
    }
    try:
        if args.action == "plan" and args.case == "race":
            result["iterations"] = list(race_plan(args.seed, args.iterations))
        if args.action == "plan" and args.case == "replay":
            result["operations"] = list(replay_plan(args.seed, args.executions))
        if args.case == "crash":
            result["checkpoints"] = [
                {"boundary": point, "timing": timing}
                for point in CRASH_BOUNDARIES for timing in ("before", "after")
            ]
    except ValueError as exc:
        parser.error(str(exc))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 2 if args.action == "run" else 0


if __name__ == "__main__":
    sys.exit(main())
