"""Private subprocess of Hp2Runtime. No public endpoint, replay or aggregate verdict."""
import json
import os
import re
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "infra/rabbitmq"))
sys.path.insert(0, str(ROOT / "tests/resilience"))
import topology
import evidence
import h08_observations as observations
from evidence import require


def sample(api):
    queue = api.request("GET", "/queues/%2F/" + topology.QUEUE)
    require(queue["name"] == observations.QUEUE and queue["vhost"] == "/", "queue identity")
    stats = queue.get("message_stats", {})
    return dict(queue=queue["name"], ready=queue.get("messages_ready"),
                unacked=queue.get("messages_unacknowledged"), consumers=queue.get("consumers"),
                **{k: stats.get(k) for k in ("publish", "ack", "deliver_get", "redeliver")})


def matches(mode, row):
    if mode == "provision":
        # Fresh broker checked before provisioning. Missing activity
        # counters remain unknown; never manufacture zero observations.
        gauges = ("ready", "unacked", "consumers")
        activity = ("publish", "ack", "deliver_get", "redeliver")
        return (all(type(row.get(k)) is int and row[k] == 0 for k in gauges)
                and all(k in row and (row[k] is None or
                        (type(row[k]) is int and row[k] == 0)) for k in activity))
    if mode == "routed":
        # Publisher completed before the consumer starts.
        # Preserve unavailable consumer counters as unknown.
        required = {"ready": 1, "publish": 1, "unacked": 0, "consumers": 0}
        activity = ("ack", "deliver_get", "redeliver")
        return (all(type(row.get(k)) is int and row[k] == v
                    for k, v in required.items())
                and all(k in row and (row[k] is None or
                        (type(row[k]) is int and row[k] == 0)) for k in activity))
    expected = {"acked": (0, 1, 1, 1)}
    fields = ("ready", "publish", "deliver_get", "ack", "unacked", "redeliver", "consumers")
    if not all(type(row.get(k)) is int and row[k] >= 0 for k in fields):
        return False
    return (row["ready"], row["publish"], row["deliver_get"], row["ack"]) == expected[mode] and (
        row["unacked"] == row["redeliver"] == row["consumers"] == 0)


def channel_sample(api, session):
    # Docker NAT may change the peer port. Require the only consumer connection
    # in this fresh broker, its client name, user, channel number and sole queue.
    name, local_port, number = session.split("/")
    require(name == "notification-intake" and int(local_port) > 0 and int(number) > 0, "session")
    connections = [c for c in api.request("GET", "/connections") if c["user"] == topology.CONSUMER_DEFAULT]
    if not connections:
        return None
    connection, = connections
    require(connection["client_properties"]["connection_name"] == name, "consumer connection")
    channels = [ch for ch in api.request("GET", "/channels")
                if ch["connection_details"]["name"] == connection["name"]]
    if not channels:
        return None
    channel, = channels
    require(channel["number"] == int(number) and channel["user"] == topology.CONSUMER_DEFAULT, "channel")
    detail = api.request("GET", "/channels/" + topology.encoded(channel["name"]))
    consumers = detail.get("consumer_details", [])
    if not consumers:
        return None
    consumer, = consumers
    require(consumer["queue"]["name"] == topology.QUEUE and consumer["ack_required"] is True
            and consumer["prefetch_count"] == 1, "manual consumer")
    stats = detail.get("message_stats", {})
    if all(type(stats.get(k)) is int and stats[k] == 1 for k in ("ack", "deliver")):
        return dict(session=session, queue=consumer["queue"]["name"], channel=channel["number"],
                    ack=stats["ack"], deliver=stats["deliver"], user=channel["user"])
    return None


def broker(mode):
    config = topology.Settings.from_environment()
    require(re.fullmatch(r"http://127\.0\.0\.1:[1-9][0-9]{0,4}/api", config.api_url)
            and config.queue_max_length_bytes == 4096 and config.admin_username == "test-broker-admin"
            and config.consumer_username == topology.CONSUMER_DEFAULT
            and config.publisher_username == topology.PUBLISHER_DEFAULT, "isolated H04 configuration")
    api = topology.ManagementAPI(config)
    if mode == "provision":
        require(api.request("GET", "/queues") == [], "fresh broker required")
        topology.provision(api, config)
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        if mode == "channel":
            row = channel_sample(api, os.environ["H08_SESSION"])
            if row:
                return row
            time.sleep(.4)
            continue
        row = sample(api)
        if matches(mode, row) and not topology.check(api, config):
            return row
        time.sleep(.4)
    raise TimeoutError(f"{mode} {row}")


def validate_broker(data):
    for key, phase in (("empty", "provision"), ("routed", "routed"), ("broker", "acked")):
        require(matches(phase, data[key]) and data[key]["queue"] == topology.QUEUE, phase)
    require(data["confirm_ack"] is True and data["returned"] is False, "publisher confirm")
    delivery = data["wire"]["delivery"]
    require(delivery["redelivered"] is False, "unexpected redelivery")
    channel = data["channel"]
    require(channel["session"] == delivery["channel_session"] and channel["queue"] == topology.QUEUE
            and all(type(channel.get(k)) is int and channel[k] == 1
                    for k in ("ack", "deliver")), "broker session")
    wire = data["wire"]
    commit = wire.get("intake_commit")
    ack = wire.get("ack")
    require(isinstance(commit, dict) and isinstance(ack, dict), "missing ACK evidence")
    points = (delivery, commit, ack)
    require(all(type(point.get("tag")) is int and point["tag"] > 0
                and type(point.get("seq")) is int and point["seq"] > 0
                for point in points), "ACK observation")
    require(all(isinstance(delivery.get(k), str) and delivery[k].strip()
                for k in ("event_id", "channel_session")), "delivery identity")
    identity = ("event_id", "channel_session", "tag")
    require(all(point.get(k) == delivery[k]
                for point in (commit, ack) for k in identity), "ACK identity")
    require(ack.get("multiple") is False
            and delivery["seq"] < commit["seq"] < ack["seq"], "ACK chronology")
    delivery["queue"] = channel["queue"]
    # The isolated channel independently reports one delivery and one ACK.
    # Queue counters remain separate consistency checks.
    return channel["ack"]


def verify(data):
    terminal = data["terminal"]
    order, = terminal["orders"]
    initial, = terminal["outbox"]
    event = initial["envelope"]
    require(initial["write_xid"] == order["write_xid"] and initial["publish_status"] == "NEW", "terminal")
    before, = data["before"]["outbox"]
    require(before["envelope"] == event and before["event_id"] == initial["event_id"], "outbox mutation")
    origin = data["driver"]
    require(len(terminal["forward"]) == len(terminal["proofs"]) == 3, "forward cardinality")
    effects = []
    for step in sorted(terminal["forward"], key=lambda s: s["decided_at"]):
        proof, = [p for p in terminal["proofs"] if p["intent_id"] == step["intent_id"]]
        effects.append(dict(kind=step["operation"], order_id=step["order_id"],
                            correlation_id=step["correlation_id"], command_id=step["command_id"],
                            gate=step["decision"], attempt_id=step["payment_attempt_id"],
                            verified=proof["operation"] == step["operation"] and bool(proof["verified_at"])))
    effects.append(dict(kind="CONFIRM", order_id=order["order_id"], correlation_id=order["correlation_id"]))
    origin.update(effects=effects, event_id=initial["event_id"], confirmed_at=event["occurredAt"],
                  expire_at=order["expire_at"], outbox_count=len(terminal["outbox"]))
    delta = validate_broker(data)
    task, = data["sent"]["tasks"]
    calls = [data["loss"], data["retry"]]
    require([c["method"] for c in calls] == ["send", "query"] and
            [c["claim"]["attempt_count"] for c in calls] == [1, 2]
            and all(c["claim"]["live"] is True for c in calls), "worker claim")
    require(data["failed_notification"]["receipts"] == data["sent"]["receipts"], "lost response")
    trace = dict(data | data["wire"], timeline=data["timeline"], hp1=origin, source="cross-service-runtime",
                 order_id=order["order_id"], correlation_id=order["correlation_id"], outbox=event,
                 broker_ack_delta=delta, inbox_count=len(data["sent"]["inbox"]),
                 task_count=len(data["sent"]["tasks"]), receipts=len(data["sent"]["receipts"]),
                 effects=len({r["notification_id"] for r in data["sent"]["receipts"]}),
                 outbox_count=len(data["recovered"]["outbox"]), task_id=task["task_id"],
                 provider_keys=[c["claim"]["notification_id"] for c in calls],
                 notification_id=task["notification_id"])
    evidence.hp2(trace)
    return {k: trace[k] for k in ("hp1", "publish_metadata", "confirm_ack", "returned", "routed",
            "broker", "channel", "delivery", "intake_commit", "ack", "acquisition", "notification_id",
            "task_id", "loss", "retry")} | dict(
                history=trace["sent"]["attempts"], receipt=trace["sent"]["receipts"][0],
                inbox=trace["intake"]["inbox"][0], published_at=before["published_at"],
                terminal_xid=initial["write_xid"], version=order["version"],
                states=[phase["tasks"][0]["status"] for phase in
                        (data["intake"], data["failed_notification"], data["sent"])])


if __name__ == "__main__":
    mode, = sys.argv[1:]
    if mode == "projections":
        output = {k: observations.PROJECTIONS[k] for k in ("order", "notification")}
    elif mode == "verify":
        output = verify(json.load(sys.stdin))
    else:
        require(mode in ("provision", "routed", "acked", "channel"), "mode")
        output = broker(mode)
    print(json.dumps(output, separators=(",", ":")))
