"""Offline assertions for normalized fixture observations, never runtime evidence."""

from datetime import datetime


def require(condition, message):
    if not condition:
        raise ValueError(message)


def utc(value):
    timestamp = datetime.fromisoformat(value)
    require(timestamp.utcoffset() is not None, "DB timestamp needs an offset")
    return timestamp


def check_race(planned, observations):
    require(len(planned) == len(observations), "incomplete race observations")
    seen = set()
    for case, row in zip(planned, observations):
        order = row["order_id"]
        require(isinstance(order, str) and order.strip() and order not in seen
                and order != case["order_fixture_id"], "expected fresh actual Order ID")
        seen.add(order)
        require(row["fixture_id"] == case["order_fixture_id"], "wrong race fixture")
        before, locked, decision, expiry = map(utc, (row["before_lock"], row["after_lock"],
                                                     row["decision_at"], row["expires_at"]))
        require(before <= locked <= decision, "decision must follow DB lock")
        timing = "before_ttl" if decision < expiry else "equal_ttl" if decision == expiry else "after_ttl"
        if case["timing"] == "lock_wait_crossing_ttl":
            require(before < expiry <= locked, "lock wait must cross TTL")
        else:
            require(timing == case["timing"], "wrong DB decision timing")
        require(set(row["contenders"]) == {"confirm", case["contender"]} and row["synchronized"] is True,
                "expected two synchronized contenders")
        winners = row["winners"]
        require(len(winners) <= 1 and all(w in row["contenders"] for w in winners), "multiple or invalid winners")
        require("confirm" not in winners or decision < expiry, "Confirm at or after TTL")
        terminal, events = row["terminal_statuses"], row["terminal_events"]
        require(len(terminal) == len(events) == len(winners), "terminal/Outbox cardinality mismatch")
        if terminal:
            expected_status = {"confirm": "CONFIRMED", "expiry": "EXPIRED", "failure": "FAILED"}
            require(terminal[0] == expected_status[winners[0]]
                    and events[0]["order_id"] == order and events[0]["status"] == terminal[0]
                    and bool(events[0]["event_id"]), "terminal/Outbox identity or status conflict")


def check_replay(plan, result):
    runs = result["executions"]
    require(result["operation"] == plan["operation"] and len(runs) >= plan["executions"],
            "insufficient executions or wrong replay operation")
    first = runs[0]
    require(all(isinstance(first[field], str) and first[field].strip() for field in ("key", "hash")),
            "missing replay identity")
    require(all((row["key"], row["hash"], row["response"], row["snapshot"]) ==
                (first["key"], first["hash"], first["response"], first["snapshot"]) for row in runs),
            "inconsistent replay identity, response or snapshot")
    require(all(set(row["effects"]) == set(plan["effect_counters"])
                and all(type(n) is int and 0 <= n <= 1 for n in row["effects"].values())
                and row["effects"] == first["effects"] for row in runs), "duplicate or missing effect counters")
    conflict = result["different_hash"]
    require(conflict["key"] == first["key"] and isinstance(conflict["hash"], str)
            and bool(conflict["hash"]) and conflict["hash"] != first["hash"]
            and conflict["outcome"] == plan["different_hash_outcome"]
            and conflict["snapshot"] == first["snapshot"], "same-key different-hash guard failed")


def check_invariants(observation):
    """Check only explicit observations. Window-dependent claims stay deferred."""
    for field in ("stock", "balances"):
        values = observation[field]
        require(isinstance(values, list) and values
                and all(type(value) is int and value >= 0 for value in values), f"invalid or missing {field}")
    for field in ("debits", "credits", "refunds", "notification_effects", "terminal_events"):
        values = observation[field]
        require(isinstance(values, list) and all(isinstance(value, str) and value for value in values)
                and len(set(values)) == len(values), f"invalid or duplicate {field}")
    for row in observation["commit_decisions"]:
        require(row["committed"] is False or row["authorized"] is True, "unauthorized COMMITTED")
    for row in observation["event_chain"]:
        identities = [row[stage] for stage in ("outbox", "inbox", "task")]
        require(all(item == identities[0] for item in identities)
                and all(isinstance(identities[0][field], str) and identities[0][field]
                        for field in ("event_id", "payload_hash")), "event ID/hash mismatch")
    for row in observation["authority_decisions"]:
        require(row["evidence_current"] is True or row["granted"] is False, "stale evidence granted authority")
    for row in observation["payment_decisions"]:
        if row["observed"] == "UNKNOWN":
            require(row["inferred"] == "UNKNOWN" and row["terminal"] is False,
                    "UNKNOWN cannot imply a terminal or no-effect result")
    return {"no_orphan": "BLOCKED: approved observation window and runtime required",
            "no_notification_loss": "BLOCKED: approved observation window and runtime required"}
