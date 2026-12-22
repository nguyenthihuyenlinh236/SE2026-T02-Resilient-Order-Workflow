"""Future normalized observations only. No executor or path to a runtime PASS."""
from datetime import datetime
from hashlib import sha256
import json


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


def hp2(trace):
    require(trace["source"] == "cross-service-runtime", "source")
    event = trace["outbox"]
    payload = event["payload"]
    require(event["eventType"] == "OrderConfirmed" and event["schemaVersion"] == 1
            and payload["status"] == "CONFIRMED" and payload["confirmedAt"] == event["occurredAt"], "terminal")
    require(event["aggregateId"] == payload["orderId"] == trace["order_id"] and
            trace["correlation_id"] == event["correlationId"], "trace")
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
    require(sha256(canonical).hexdigest() == event["payloadHash"], "hash")
    require(event["eventId"] and event == trace["published"] == trace["consumed"], "event")
    # Queue-wide message_stats cannot establish which channel delivery was acknowledged.
    delivery, ack = trace.get("delivery"), trace.get("ack")
    require(isinstance(delivery, dict) and isinstance(ack, dict)
            and delivery.get("event_id") == ack.get("event_id") == event["eventId"]
            and isinstance(delivery.get("channel_session"), str) and delivery["channel_session"].strip()
            and delivery["channel_session"] == ack.get("channel_session")
            and type(delivery.get("tag")) is int and type(ack.get("tag")) is int
            and delivery["tag"] == ack["tag"] > 0 and ack.get("multiple") is False, "delivery ACK")
    require(trace["timeline"] == ["terminal_commit", "publish", "consume", "inbox_task_commit", "broker_ack"]
            and type(trace["broker_ack_delta"]) is int and trace["broker_ack_delta"] == 1, "ACK")
    identity = "notification:" + event["eventId"] + ":OrderConfirmed:internal"
    require(trace["task_id"] and trace["notification_id"] == identity and
            set(trace["provider_keys"]) == {identity}, "identity")
    require(trace["inbox_count"] == trace["task_count"] == trace["receipts"] == trace["effects"] == 1,
            "dedupe")
    require(trace["before"] and trace["before"] == trace["failed"] == trace["recovered"]
            and trace["outbox_count"] == 1, "Order/Outbox")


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
