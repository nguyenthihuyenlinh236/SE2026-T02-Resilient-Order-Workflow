"""Future normalized observations only. No executor or path to a runtime PASS."""
from datetime import datetime
from hashlib import sha256
import json
from uuid import UUID


def require(condition, label):
    if not condition:
        raise ValueError(label)


def hp1(trace):
    require(trace["source"] == "cross-service-runtime", "source")
    require(trace["accepted"] == 202 and trace["initial"] == "PENDING", "create")
    require(trace["owner_poll"] is True and trace["order_id"] and trace["correlation_id"], "owner")
    steps = trace["effects"]
    require([e["kind"] for e in steps] == ["RESERVE", "CAPTURE", "COMMIT", "CONFIRM"], "order")
    for effect in steps:
        require(effect["order_id"] == trace["order_id"] and
                effect["correlation_id"] == trace["correlation_id"], "trace")
    require(all(e["gate"] == "ACCEPTED" and e["command_id"] and e["verified"] is True
                for e in steps[:3]), "authority")
    require(steps[1]["attempt_id"] and steps[1]["attempt_id"] == trace["attempt_id"], "attempt")
    require(trace["debits"] == trace["commits"] == trace["outbox_count"] == 1, "uniqueness")
    require(trace["status"] == "CONFIRMED" and trace["event_id"] and trace["replay_unchanged"] is True, "terminal")
    require(datetime.fromisoformat(trace["confirmed_at"]) < datetime.fromisoformat(trace["expire_at"]), "TTL")


def _one(rows, table):
    values = rows.get(table)
    require(isinstance(values, list) and len(values) == 1 and isinstance(values[0], dict), table)
    return values[0]


def _canonical(value):
    # OrderConfirmed v1 contains only fixed ASCII keys, strings, integers and null.
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def _same_task(left, right):
    fields = ("task_id", "inbox_id", "notification_id", "notification_type", "channel", "snapshot")
    return all(left.get(k) == right.get(k) and right.get(k) for k in fields)


def _instant(value):
    try:
        point = datetime.fromisoformat(value)
    except (TypeError, ValueError):
        raise ValueError("timestamp") from None
    require(point.utcoffset() is not None, "timestamp")
    return point


def _history(rows, task):
    # SQL projection order is not attempt order. Only sequential retries are supported.
    history = rows.get("attempts")
    require(isinstance(history, list) and history and type(task.get("attempt_count")) is int
            and len(history) == task["attempt_count"], "attempt count")
    require(all(isinstance(a, dict) and type(a.get("sequence_no")) is int
                and a.get("task_id") == task["task_id"] for a in history), "attempt binding")
    attempts = sorted(history, key=lambda a: a["sequence_no"])
    previous = None
    for n, attempt in enumerate(attempts, 1):
        require(attempt["sequence_no"] == n, "attempt sequence")
        start, end = _instant(attempt.get("started_at")), _instant(attempt.get("finished_at"))
        require(start <= end and (previous is None or previous <= start), "attempt chronology")
        previous = end
    return attempts


def _notification(trace, event):
    # Capture the committed insert before the worker updates Task xmin.
    intake, final = trace["intake"], trace["sent"]
    inbox, pending = _one(intake, "inbox"), _one(intake, "tasks")
    require(inbox["consumer_name"] == "notification.order-events.v1" and inbox["disposition"] == "ACCEPTED"
            and inbox["event_id"] == event["eventId"] and inbox["event_type"] == event["eventType"]
            and type(inbox["schema_version"]) is int and inbox["schema_version"] == 1
            and inbox["payload_hash"] == event["payloadHash"]
            and inbox["envelope_dedupe_hash"] == sha256(_canonical(event).encode()).hexdigest(), "Inbox")
    require(inbox["inbox_id"] and inbox["inbox_id"] == pending["inbox_id"]
            and inbox["write_xid"] and inbox["write_xid"] == pending["write_xid"]
            and pending["status"] == "PENDING" and type(pending["attempt_count"]) is int and pending["attempt_count"] == 0
            and intake["attempts"] == [] and intake["receipts"] == [], "durable intake")
    identity = "notification:" + event["eventId"] + ":OrderConfirmed:internal"
    task, receipt = _one(final, "tasks"), _one(final, "receipts")
    require(_one(final, "inbox") == inbox and _same_task(pending, task)
            and task["task_id"] == trace["task_id"] and task["task_id"]
            and task["notification_type"] == event["eventType"] and task["channel"] == "internal"
            and task["notification_id"] == trace["notification_id"] == receipt["notification_id"] == identity
            and set(trace["provider_keys"]) == {identity}, "identity")
    # The mock fingerprints the exact PostgreSQL jsonb::text supplied by WorkerRepository.
    require(json.loads(task["snapshot"]) == event["payload"] and task["status"] == "SENT"
            and task["provider_reference"] == receipt["receipt_id"] and receipt["receipt_id"]
            and receipt["snapshot_fingerprint"] == sha256(task["snapshot"].encode()).hexdigest(), "receipt")
    attempts = _history(final, task)
    require(all(a.get("outcome") in ("UNKNOWN", "RETRYABLE_FAILURE") for a in attempts[:-1])
            and attempts[-1].get("outcome") == "SENT", "attempt outcome")


def hp2_delivery(trace):
    """Positive path only. Requires independent observations, never generates a trace."""
    require(trace["source"] == "cross-service-runtime", "source")
    origin = trace["hp1"]
    hp1(origin)
    event = trace["outbox"]
    payload = event["payload"]
    require(event["eventType"] == "OrderConfirmed" and type(event["schemaVersion"]) is int
            and event["schemaVersion"] == 1 and event["producer"] == "order-service"
            and type(event["aggregateVersion"]) is int and event["aggregateVersion"] > 0
            and payload["status"] == "CONFIRMED" and payload["confirmedAt"] == event["occurredAt"]
            and event["occurredAt"] == origin["confirmed_at"], "terminal")
    require(origin["order_id"] == event["aggregateId"] == payload["orderId"] == trace["order_id"]
            and origin["correlation_id"] == trace["correlation_id"] == event["correlationId"]
            and origin["event_id"] == event["eventId"] == str(UUID(event["eventId"]))
            and event["commandId"] == origin["effects"][2]["command_id"], "trace")
    require(sha256(_canonical(payload).encode()).hexdigest() == event["payloadHash"], "hash")
    require(_canonical(event) == _canonical(trace["published"]) == _canonical(trace["consumed"]), "event")
    delivery, ack = trace.get("delivery"), trace.get("ack")
    require(isinstance(delivery, dict) and isinstance(ack, dict)
            and delivery.get("event_id") == ack.get("event_id") == event["eventId"]
            and isinstance(delivery.get("channel_session"), str) and delivery["channel_session"].strip()
            and delivery["channel_session"] == ack.get("channel_session")
            and type(delivery.get("tag")) is int and type(ack.get("tag")) is int
            and delivery["tag"] == ack["tag"] > 0 and ack.get("multiple") is False, "delivery ACK")
    require(delivery["queue"] == "row.notification.order-events.v1", "queue")
    for wire in (trace["publish_metadata"], delivery):
        require(wire["exchange"] == "row.events.v1" and wire["routing_key"] == "order.confirmed.v1"
                and wire["message_id"] == event["eventId"] and wire["correlation_id"] == event["correlationId"]
                and wire["type"] == event["eventType"] and wire["delivery_mode"] == 2, "routing")
    # Require a linked post-commit observation, not just an ordered list of labels.
    commit = trace.get("intake_commit")
    require(isinstance(commit, dict) and type(commit.get("tag")) is int
            and all(commit.get(k) == delivery[k] for k in ("event_id", "channel_session", "tag"))
            and commit.get("write_xid") == _one(trace["intake"], "inbox")["write_xid"]
            and all(type(point.get("seq")) is int for point in (delivery, commit, ack))
            and 0 < delivery["seq"] < commit["seq"] < ack["seq"], "commit before ACK")
    require(trace["timeline"] == ["terminal_commit", "publish", "consume", "inbox_task_commit", "broker_ack"]
            and type(trace["broker_ack_delta"]) is int and trace["broker_ack_delta"] == 1, "ACK")
    counts = ("inbox_count", "task_count", "receipts", "effects", "outbox_count")
    require(all(type(trace[k]) is int and trace[k] == 1 for k in counts), "dedupe")
    _notification(trace, event)
    order, row = _one(trace["before"], "orders"), _one(trace["before"], "outbox")
    require(order["status"] == "CONFIRMED" and order["version"] == row["aggregate_version"] == event["aggregateVersion"]
            and datetime.fromisoformat(order["confirmed_at"]) == datetime.fromisoformat(event["occurredAt"])
            and order["order_id"] == row["order_id"] == origin["order_id"]
            and order["correlation_id"] == row["correlation_id"] == origin["correlation_id"]
            and row["event_id"] == event["eventId"] and row["event_type"] == event["eventType"]
            and row["payload_hash"] == event["payloadHash"] and _canonical(row["envelope"]) == _canonical(event)
            and row["publish_status"] == "PUBLISHED" and row["published_at"]
            and row["exchange_name"] == "row.events.v1" and row["routing_key"] == "order.confirmed.v1", "Outbox")


def hp2(trace):
    """Check a persisted failure immediately preceding the successful sequential retry."""
    hp2_delivery(trace)
    history = sorted(trace["sent"]["attempts"], key=lambda a: a["sequence_no"])
    require(len(history) > 1, "missing failed attempt")
    failed = trace.get("failed_notification")
    require(isinstance(failed, dict), "missing failed observation")
    sent = trace["sent"]
    task = _one(failed, "tasks")
    require(_one(failed, "inbox") == _one(sent, "inbox")
            and _same_task(task, _one(sent, "tasks")), "failed identity")
    prefix = _history(failed, task)
    require(_canonical(prefix) == _canonical(history[:-1]), "failed history")
    expected = {"UNKNOWN": "UNKNOWN", "RETRYABLE_FAILURE": "PENDING"}
    require(task.get("status") == expected[prefix[-1]["outcome"]]
            and task.get("provider_reference") is None, "failed state")
    # An uncertain result may already have produced the durable mock receipt.
    require(failed.get("receipts") == [] or failed.get("receipts") == sent["receipts"], "failed receipt")

    # One recorder, serial acquisitions. retry_start precedes the successful claim.
    acquisition = trace.get("acquisition")
    phases = ("before", "failed_notification", "failed", "retry_start", "sent", "recovered")
    require(isinstance(acquisition, dict) and all(isinstance(acquisition.get(k), dict)
            for k in phases), "missing acquisition")
    previous = trace["ack"]["seq"]
    for phase in phases:
        seq = acquisition[phase].get("seq")
        require(type(seq) is int and seq > previous, "acquisition order")
        previous = seq
    retry = acquisition["retry_start"]
    require(retry.get("task_id") == task["task_id"] and type(retry.get("sequence_no")) is int
            and retry["sequence_no"] == history[-1]["sequence_no"], "retry binding")
    # Compare transaction timestamps only within each database's clock domain.
    observed = _instant(acquisition["failed_notification"].get("at"))
    require(_instant(prefix[-1]["finished_at"]) <= observed < _instant(history[-1]["started_at"])
            and _instant(history[-1]["finished_at"]) <= _instant(acquisition["sent"].get("at")),
            "failure window")
    before, failure, recovered = (_instant(acquisition[k].get("at"))
                                  for k in ("before", "failed", "recovered"))
    require(before < failure < recovered, "Order acquisition")
    require(_canonical(trace["before"]) == _canonical(trace.get("failed"))
            == _canonical(trace.get("recovered")), "Order/Outbox")


def capture_commit_assertions(order, capture, commit, terminal):
    """Check isolated observations only. No runtime verdict or I/O."""
    def bind(actual, expected, fields, label):
        require(all(expected[field] is not None and expected[field] != ""
                    and actual[field] == expected[field] for field in fields), label)

    def utc(value):
        point = datetime.fromisoformat(value)
        require(point.utcoffset() is not None, "timestamp requires offset")
        return point

    require(order["owner_principal_id"] and order["owner_get_status"] == 200
            and order["foreign_get_status"] == 403
            and order["foreign_get_code"] == "ORDER_ACCESS_DENIED"
            and order["foreign_get_order_id"] == order["order_id"]
            and order["foreign_principal_id"]
            and order["foreign_principal_id"] != order["owner_principal_id"], "owner scope")
    bind(order["owner_view"], order, ("order_id", "owner_principal_id"), "owner GET identity")

    proof_fields = ("order_id", "intent_id", "command_id", "command_key", "command_payload_hash",
                    "evidence_id", "resource_version", "evidence_hash", "status", "operation", "source_service")
    for observed, operation, status, service in (
            (capture, "CAPTURE", "SUCCEEDED", "payment-service"),
            (commit, "COMMIT", "COMMITTED", "inventory-service")):
        proof, accepted = observed["journal_proof"], observed["accepted_evidence"]
        bind(accepted, proof, proof_fields, operation + " proof identity")
        bind(proof, observed["send"], proof_fields[:5], operation + " committed SEND binding")
        require(proof["order_id"] == order["order_id"] and proof["operation"] == operation
                and proof["status"] == status and proof["source_service"] == service
                and accepted["verified"] is True, operation + " verified owner proof")

    payment = capture["journal_proof"]
    bind(payment, capture["send"], ("obligation_id", "attempt_id"), "Capture SEND resource identity")
    bind(payment, order, ("obligation_id", "attempt_id", "amount", "currency"), "Capture attempt and money")
    bind(capture["accepted_evidence"], payment,
         ("attempt_id", "payment_id", "amount", "currency", "debit_evidence"), "accepted Capture result")
    require(payment["debit_evidence"] == "POSTED", "Capture posted debit")

    # The caller supplies every DEBIT for the obligation, including other Attempts.
    debits = capture["obligation_debits"]
    require(len(debits) == 1, "one debit per obligation")
    bind(debits[0], payment, ("obligation_id", "attempt_id", "amount", "currency"), "ledger binding")
    require(debits[0]["direction"] == "DEBIT", "ledger direction")

    inventory = commit["journal_proof"]
    bind(inventory, order, ("reservation_id",), "Commit reservation")
    bind(inventory, commit["send"], ("reservation_id", "commit_id"), "Commit SEND resource identity")
    bind(commit["accepted_evidence"], inventory, ("reservation_id", "commit_id"), "accepted Commit result")
    # These are ordered read checkpoints, never timestamps compared across owner databases.
    first, second, last = capture["verified_checkpoint"], commit["verified_checkpoint"], terminal["checkpoint"]
    require(all(type(checkpoint) is int for checkpoint in (first, second, last))
            and 0 <= first < second < last,
            "Capture proof, Commit proof, then Confirm")
    require(commit["snapshot_order_id"] == order["order_id"] and commit["order_status"] == "PENDING"
            and type(commit["order_outbox_count"]) is int and commit["order_outbox_count"] == 0,
            "pre-Confirm snapshot")

    confirmed = terminal["order"]
    bind(confirmed, order, ("order_id", "correlation_id", "expire_at"), "terminal Order identity")
    require(confirmed["status"] == "CONFIRMED" and
            utc(confirmed["confirmed_at"]) < utc(order["expire_at"]), "Confirm strictly before expiry")
    events = terminal["outbox"]
    require(len(events) == 1, "one terminal Outbox row")
    event = events[0]
    versions = (confirmed["version"], event["aggregate_version"])
    require(all(type(version) is int and version >= 1 for version in versions), "terminal versions")
    require(event["event_id"] and event["event_type"] == "OrderConfirmed"
            and event["aggregate_id"] == order["order_id"]
            and event["aggregate_version"] == confirmed["version"]
            and event["correlation_id"] == order["correlation_id"]
            and event["routing_key"] == "order.confirmed.v1"
            and event["order_db_xmin"] == confirmed["order_db_xmin"]
            and confirmed["order_db_xmin"], "terminal Outbox identity and transaction")
