"""Read-side adapters for the owned H08 fixture. No HP verdict."""
from base64 import b64encode
from datetime import datetime, timezone
import json
import re
from urllib.error import HTTPError
from urllib.request import Request

import evidence
import harness as infra


# A single isolated cohort per run. Keep all rows (including unexpected ones).
# These projections stay in memory. Never log server documents or credentials.
PROJECTIONS = {
    "order": {
        "orders": """SELECT order_id, correlation_id, status, confirmed_at, expire_at,
                     version, consent_status, xmin::text AS write_xid FROM orders""",
        "forward": """SELECT s.order_id, st.correlation_id, i.operation, i.intent_id, i.command_id,
                      i.payment_attempt_id, i.dispatch_authorized_at, g.invocation_id,
                      g.decision, g.generation,
                      g.decided_at, a.outcome
                      FROM saga_intents i JOIN sagas s USING (saga_id)
                      LEFT JOIN saga_steps st ON st.intent_id=i.intent_id
                      LEFT JOIN gate_invocations g ON g.intent_id=i.intent_id
                      LEFT JOIN saga_attempts a ON a.step_id=st.step_id AND a.kind='SEND'""",
        "proofs": """SELECT order_id, intent_id, evidence_id, operation, source_service,
                     status, payload_hash, verified_at FROM verified_evidence""",
        "outbox": """SELECT order_id, correlation_id, event_id, event_type, payload_hash,
                     aggregate_version, xmin::text AS write_xid, publish_status,
                     published_at, exchange_name, routing_key, envelope
                     FROM outbox_events""",
    },
    "inventory": {
        "stock": """SELECT product_id, on_hand_quantity, reserved_quantity, sold_quantity
                    FROM inventory""",
        "reservations": "SELECT order_id, reservation_id, status FROM reservations",
        "operations": """SELECT order_id, intent_id, command_id, operation, reservation_id,
                         commit_id, status, payload_hash, completed_at FROM inventory_operations""",
    },
    "payment": {
        "accounts": "SELECT account_id, balance::text, currency FROM mock_accounts",
        "journal": """SELECT operation, command_id, intent_id, request_hash, final_status,
                      completed_at FROM operation_journal""",
        "ledger": """SELECT o.order_id, l.obligation_id, l.attempt_id, l.ledger_id,
                     l.direction, l.amount::text, l.currency, l.status FROM payment_ledger l
                     LEFT JOIN payment_obligations o USING (obligation_id)""",
    },
    "notification": {
        "inbox": """SELECT inbox_id, consumer_name, event_id, event_type, payload_hash,
                    schema_version, envelope_dedupe_hash, disposition, xmin::text AS write_xid
                    FROM notification.inbox_messages""",
        "tasks": """SELECT inbox_id, task_id, notification_id, notification_type, channel,
                    payload_snapshot::text AS snapshot, status, attempt_count, provider_reference,
                    xmin::text AS write_xid
                    FROM notification.notification_tasks""",
        "attempts": """SELECT task_id, sequence_no, outcome, started_at, finished_at
                       FROM notification.notification_attempts""",
        "receipts": """SELECT notification_id, receipt_id, snapshot_fingerprint
                       FROM notification.notification_provider_receipts""",
    },
}


QUEUE = "row.notification.order-events.v1"


def plan(seed, quantity):
    """Describe acquisition only. Neither an oracle input nor a runtime result."""
    return dict(seed=seed, quantity=quantity, queue=QUEUE, status="NOT_RUN",
                projections={db: list(queries) for db, queries in PROJECTIONS.items()},
                hp1=[evidence.capture_commit_assertions.__name__, evidence.hp1.__name__],
                hp2=[evidence.hp2_delivery.__name__, evidence.hp2.__name__])


def database(env, service):
    """One snapshot per owner DB, never an assertion of cross-DB simultaneity."""
    queries = PROJECTIONS[service]
    fields = [f"(SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]'::jsonb)"
              f" FROM ({query}) t)" for query in queries.values()]
    sql = ("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SET LOCAL statement_timeout='5s';"
           "SELECT json_build_array(current_database(), current_setting('transaction_read_only'),"
           "transaction_timestamp()," + ",".join(fields) + "); ROLLBACK;")
    db = service + "_db"
    rows = env.sql(db, sql).splitlines()
    result, = [line for line in rows if line.startswith("[")]
    actual, mode, at, *tables = json.loads(result)
    evidence.require(actual == db and mode == "on", "owner snapshot")
    return dict(database=db, at=at, rows=dict(zip(queries, tables, strict=True)))


def poll_owner(http, port, created, timeout, *, expected_pending=None):
    """Use the authenticated no-redirect HTTPS opener from H08 login."""
    oid, trace = created["orderId"], created["correlationId"]
    evidence.require(created["status"] == "PENDING" and trace, "create before poll")
    evidence.require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}", oid)
                     and type(port) is int and 0 < port < 65536 and 0 < timeout <= 300, "poll target")
    url = f"https://127.0.0.1:{port}/api/v1/orders/{oid}"
    history = []

    def observe(left):
        req = Request(url, headers={"Accept": "application/json", "X-Correlation-Id": trace})
        try:
            response = http.open(req, timeout=min(5, left))
        except HTTPError as error:
            error.close()
            raise ValueError("owner poll HTTP") from None
        with response:
            evidence.require(response.status == 200 and response.headers.get("Cache-Control") == "no-store"
                             and response.headers.get_content_type() == "application/json"
                             and response.headers.get("X-Correlation-Id") == trace, "owner poll HTTP")
            view = json.load(response)
        evidence.require(all(view[k] == created[k] for k in
                             ("orderId", "correlationId", "createdAt", "expireAt")), "owner poll identity")
        status = view["status"]
        evidence.require(status in ("PENDING", "COMPENSATING", "EXPIRING", "COMPENSATION_FAILED",
                                    "CONFIRMED", "FAILED", "EXPIRED"), "owner state")
        if expected_pending is not None:
            evidence.require(status == "PENDING" and view == expected_pending, "pending poll")
        history.append(dict(at=datetime.now(timezone.utc).isoformat(), status=status,
                            order_id=oid, correlation_id=trace, attempt_id=view["currentAttemptId"],
                            obligation_id=view["obligationId"]))
        return expected_pending is not None or status in ("CONFIRMED", "FAILED", "EXPIRED", "COMPENSATION_FAILED")

    infra.wait_for("H08 owner observation", observe, timeout)
    return history


def queue_sample(env):
    """Management GET only. Missing counters are unknown, never inferred as zero."""
    port = env.port(env.broker, 15672)  # checks container ownership and loopback binding
    evidence.require(port == env.management_port, "broker mapping")
    auth = b64encode(f"workflow:{env.password}".encode()).decode("ascii")
    req = Request(f"http://127.0.0.1:{port}/api/queues/%2F/{QUEUE}",
                  headers={"Authorization": "Basic " + auth})
    with infra.LOOPBACK_HTTP.open(req, timeout=5) as response:
        evidence.require(response.status == 200, "queue HTTP")
        data = json.load(response)
    evidence.require(data["name"] == QUEUE and data["vhost"] == "/", "queue identity")
    stats = data.get("message_stats", {})
    counts = {key: data[key] for key in ("messages_ready", "messages_unacknowledged", "consumers")}
    counts.update({key: stats.get(key) for key in ("ack", "deliver_get", "redeliver")})
    evidence.require(all(type(v) is int and v >= 0 or
                         (k in ("ack", "deliver_get", "redeliver") and v is None)
                         for k, v in counts.items()), "queue stats")
    return dict(at=datetime.now(timezone.utc).isoformat(), queue=QUEUE, **counts)


def checkpoint(env, report, phase):
    """Check only the isolated, inactive cohort. No cross-service HP verdict."""
    spec = report["observation_plan"]["seed"]
    samples = {name: database(env, name) for name in PROJECTIONS}
    rows = {name: sample["rows"] for name, sample in samples.items()}
    stock = rows["inventory"]["stock"]
    accounts = rows["payment"]["accounts"]
    evidence.require(stock == [dict(product_id=spec["product"], on_hand_quantity=spec["units"],
                                    reserved_quantity=0, sold_quantity=0)], "stock baseline")
    evidence.require(accounts == [dict(account_id=spec["account"], balance=f"{spec['balance']}.00",
                                       currency="VND")], "account baseline")
    counts = {db: {name: len(values) for name, values in tables.items()} for db, tables in rows.items()}
    expected = {db: dict.fromkeys(tables, 0) for db, tables in rows.items()}
    expected["inventory"]["stock"] = expected["payment"]["accounts"] = 1
    if phase == "pending":
        expected["order"].update(orders=1, forward=1)
    else:
        evidence.require(phase == "seed", "phase")
    evidence.require(counts == expected, "unexpected activity")
    if phase == "pending":
        order, = rows["order"]["orders"]
        intent, = rows["order"]["forward"]
        for row in (order, intent):
            evidence.require(row["order_id"] == report["order_id"]
                             and row["correlation_id"] == report["correlation_id"], "cohort identity")
        evidence.require(order["status"] == "PENDING" and order["consent_status"] == "VERIFIED"
                         and intent["operation"] == "RESERVE" and intent["dispatch_authorized_at"] is None
                         and intent["invocation_id"] is None and intent["outcome"] is None, "inactive cohort")
    queue = queue_sample(env)
    evidence.require(all(queue[key] == 0 for key in ("messages_ready", "messages_unacknowledged", "consumers")),
                     "queue not idle")
    report["observations"][phase] = {
        "databases": {db: dict(at=sample["at"], counts=counts[db]) for db, sample in samples.items()},
        "queue": queue,
    }
