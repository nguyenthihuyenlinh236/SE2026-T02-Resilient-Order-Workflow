"""Dependency-gated case definitions and deterministic future execution plans."""

import argparse
import json
import sys
from uuid import NAMESPACE_URL, uuid5

from matrix import load_matrix

from observations import check_invariants, check_race, check_replay

TTL_CATEGORIES = ("before_ttl", "equal_ttl", "after_ttl", "lock_wait_crossing_ttl")
RACE_COMPETITORS = ("expiry", "failure")
CRASH_BOUNDARIES = ("durable_intent", "dispatch", "gate", "owner_effect", "terminal_commit", "outbox",
                    "broker_delivery", "ack", "notification_task")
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


# Counter names are per logical subject, not per transport request.
REPLAY_EFFECTS = {
    "create": ["orders"], "reserve": ["reservations"], "release": ["releases"],
    "capture": ["debits"], "refund": ["refunds", "credits"], "commit": ["commits"],
    "undo": ["undos"], "cancel": ["cancels"], "inventory_closure": ["closures"],
    "payment_closure": ["closures"], "notification_consumer": ["notification_effects"],
}
FAULTS = {
    "reserve-rejected": ("reserve", "AC-02.2", "#54", "Reserve owner reject", "No Capture; retain reject evidence"),
    "late-reserve": ("reserve", "AC-02.3 AC-13.1", "#54/#50", "Reserve response after closure", "Reconcile journal; no orphan or unauthorized Commit"),
    "capture-unknown": ("capture", "AC-05.1 AC-06.1", "#45/#56/#125", "Capture outcome unavailable", "Query original attempt; UNKNOWN blocks expiry claim/new Attempt"),
    "capture-in-progress": ("capture", "AC-06.1", "#45/#56/#125", "Verified owner IN_PROGRESS", "Claim and compensation decisions remain distinct"),
    "retryable-failure": ("failure", "AC-04.1 AC-05.3", "#45/#51", "Verified retryable failure", "No effect from failed command; a new Attempt requires guards"),
    "commit-unknown": ("failure", "AC-06.2 AC-13.5", "#54/#50", "Commit result unavailable", "Verify owner evidence before release/undo/terminal"),
    "refund-timeout": ("refund", "AC-07.2", "#56/#51", "Refund response unavailable", "Query/retry same Refund identity without duplicate credit"),
    "refund-final-failed": ("refund", "AC-04.2 AC-07.4", "#56/#51", "Verified final Refund failure", "Manual reconciliation; do not synthesize success or credit"),
    "ttl-expiry": ("ttl", "AC-03.2 AC-06.3", "#50/#51", "DB decision at or after TTL", "Confirm denied; terminal only after closure guards"),
    "late-capture": ("ttl", "AC-06.2 AC-10.2", "#50/#56/#125", "Verified Capture arrives after expiry claim", "Reconcile original effect and refund only with valid authority"),
    "late-refund": ("refund", "AC-07.3 AC-10.3", "#51/#56", "Refund evidence after EXPIRED", "Order terminal unchanged; only Saga recovery may progress"),
    "lost-response": ("failure", "AC-09.1 AC-11.2", "#45/#54/#56", "Response lost after owner commit", "Replay/query original command; no duplicate effect"),
    "gate-timeout-rollback": ("failure", "AC-13.3", "#49/#54/#56/#125", "Gate timeout before owner commit", "Owner transaction rolls back; old decision cannot authorize another transaction"),
}


def fault_plan(case, seed):
    for index, (name, (group, ids, dependency, boundary, expected)) in enumerate(FAULTS.items()):
        if group == case:
            yield dict(id=name, requirements=ids.split(), seed=seed, dependency=dependency,
                       fixture_id=fixture_id(seed, name, index), boundary=boundary,
                       preconditions="approved isolated owner fixture and captured before snapshots",
                       expected=expected, assertions=[expected],
                       observable=["owner journal", "Order/Saga decision", "before/after owner snapshots"],
                       cleanup="reuse LocalRun; remove only matching run IDs and labels",
                       runtime_blocker="adapter, authorization and comparable owner evidence required")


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
            "effect_counters": REPLAY_EFFECTS[operation],
            "different_hash_outcome": "quarantine" if operation == "notification_consumer" else "conflict",
            "assertions": ["same authoritative snapshot", "at most one business effect",
                           "different hash produces no second business effect"],
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("plan", "run"))
    parser.add_argument("case", choices=CASE_STEPS)
    parser.add_argument("--seed", type=int, default=33)
    parser.add_argument("--iterations", type=int, default=1000)
    parser.add_argument("--executions", type=int, default=10)
    parser.add_argument("--fixture", type=argparse.FileType("r"), help="normalized synthetic observations (plan only)")
    args = parser.parse_args()
    if args.fixture is not None and (args.action != "plan" or args.case not in {"race", "replay", "invariants"}):
        parser.error("fixture validation is available for race, replay and invariants plans only")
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
                {"boundary": point, "timing": timing, "fault": "owned process death",
                 "observations": ["restart same artifact and stores", "compare durable work and owner snapshots",
                                  "record lease/generation for stale worker and takeover"],
                 "blocker": "runtime adapter and approved fault boundary"}
                for point in CRASH_BOUNDARIES for timing in ("before", "after")
            ]
            result["clock_notes"] = {
                "restart_resume": "NFR-04: eligible work without a live foreign lease, restart to durable committed action <=30s",
                "lease_recovery": "NFR-04: max(restart, persisted lease expiry) to durable committed action <=30s",
                "ttl_takeover": "NFR-04: AFTER_CLAIM_BEFORE_RELEASE demo takeover, restart to durable committed action <=45s",
                "measurement": "Report restart-to-action, lease wait and expiry-to-action separately. Readiness does not reset the clock. Claim or log alone is insufficient.",
            }
        faults = list(fault_plan(args.case, args.seed))
        if faults:
            result["fault_cases"] = faults
        if args.fixture is not None:
            fixture = json.load(args.fixture)
            if args.case == "race":
                check_race(result["iterations"], fixture)
            elif args.case == "replay":
                if len(fixture) != len(result["operations"]):
                    raise ValueError("incomplete replay operation set")
                for op, observations in zip(result["operations"], fixture):
                    check_replay(op, observations)
            else:
                result["deferred_assertions"] = check_invariants(fixture)
            result["fixture_validation"] = "PASS (offline synthetic only)"
    except (ValueError, TypeError, KeyError, OSError) as exc:
        parser.error(str(exc))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 2 if args.action == "run" else 0


if __name__ == "__main__":
    sys.exit(main())
