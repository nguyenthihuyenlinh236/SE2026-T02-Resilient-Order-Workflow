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
    require(all(e["gate"] == "ACCEPTED" and e["command_id"] and e["verified"]
                for e in steps[:3]), "authority")
    require(steps[1]["attempt_id"] and steps[1]["attempt_id"] == trace["attempt_id"], "attempt")
    require(trace["debits"] == trace["commits"] == trace["outbox_count"] == 1, "uniqueness")
    require(trace["status"] == "CONFIRMED" and trace["event_id"] and trace["replay_unchanged"], "terminal")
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
    require(trace["timeline"] == ["terminal_commit", "publish", "consume", "inbox_task_commit", "broker_ack"]
            and trace["broker_ack_delta"] == 1, "ACK")
    identity = "notification:" + event["eventId"] + ":OrderConfirmed:internal"
    require(trace["task_id"] and trace["notification_id"] == identity and
            set(trace["provider_keys"]) == {identity}, "identity")
    require(trace["inbox_count"] == trace["task_count"] == trace["receipts"] == trace["effects"] == 1,
            "dedupe")
    require(trace["before"] and trace["before"] == trace["failed"] == trace["recovered"]
            and trace["outbox_count"] == 1, "Order/Outbox")
