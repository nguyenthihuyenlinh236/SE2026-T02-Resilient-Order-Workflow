from copy import deepcopy
import json
import unittest
from unittest.mock import Mock, patch
import evidence
import run


class HarnessTests(unittest.TestCase):
    cfg = run.config(32, 30, "owned-local")

    def test_create_timestamps(self):
        start, end = "2026-10-29T10:00:00", "2026-10-29T10:15:00"
        for suffix in ("Z", ".123Z"):
            run.assert_create_timestamps(dict(createdAt=start + suffix, expireAt=end + suffix))
        with self.subTest(precision="submicrosecond"):
            run.assert_create_timestamps(dict(createdAt=start + ".0000001Z", expireAt=start + ".0000002Z"))

        for suffix in ("", "+00:00", "+07:00"):
            with self.subTest(suffix=suffix), self.assertRaisesRegex(AssertionError, r"^create\.createdAt$"):
                run.assert_create_timestamps(dict(createdAt=start + suffix, expireAt=end + suffix))

        valid = dict(createdAt=start + "Z", expireAt=end + "Z")
        for field, value in valid.items():
            for bad in (None, False, 42, [], {}, "", "untrusted-valueZ", "2026-02-30T10:00:00Z",
                        "2026-10-29Z", "2026-10-29T10:00Z", " " + value, value + " ", value + "extra",
                        value[:-1], value[:-1] + "+00:00", value[:-1] + "+07:00", value[:-1] + "+00:00Z"):
                with self.subTest(field=field, bad=bad):
                    with self.assertRaises(AssertionError) as error:
                        run.assert_create_timestamps(valid | {field: bad})
                    self.assertEqual(str(error.exception), "create." + field)
            with self.subTest(missing=field):
                with self.assertRaises(AssertionError) as error:
                    run.assert_create_timestamps({k: v for k, v in valid.items() if k != field})
                self.assertEqual(str(error.exception), "create." + field)

        for expiry in (start + "Z", start + ".000Z", "2026-10-29T09:59:59Z"):
            with self.subTest(expiry=expiry), self.assertRaisesRegex(AssertionError, r"^create\.timestamp\.order$"):
                run.assert_create_timestamps(valid | {"expireAt": expiry})

    def test_create_cardinality(self):
        one = ("orders order_items sagas saga_intents saga_steps order_idempotency "
               "payment_obligations").split()
        zero = ("saga_attempts payment_attempts outbox_events gate_invocations "
                "verified_evidence order_payment_attempt_requests").split()
        digest = "a" * 32
        snapshot = {table: [count, digest] for count, tables in enumerate((zero, one)) for table in tables}
        run.assert_create_cardinality(snapshot)

        wrong_counts = [(table, [0, digest]) for table in one]
        wrong_counts += [(table, [1, digest]) for table in zero]
        invalid = wrong_counts + [
            ("payment_obligations", [2, digest]),
            ("gate_invocations", [False, digest]),
            ("verified_evidence", [0]),
            ("order_payment_attempt_requests", [0, None]),
        ]
        for table, observation in invalid:
            with self.subTest(table=table, observation=observation):
                with self.assertRaises(AssertionError) as error:
                    run.assert_create_cardinality(snapshot | {table: observation})
                self.assertEqual(str(error.exception), f"create.cardinality.{table}")
        for table in ("payment_obligations", "gate_invocations", "verified_evidence",
                      "order_payment_attempt_requests"):
            with self.subTest(missing=table):
                incomplete = snapshot.copy()
                del incomplete[table]
                with self.assertRaises(AssertionError) as error:
                    run.assert_create_cardinality(incomplete)
                self.assertEqual(str(error.exception), f"create.cardinality.{table}")

    def test_config(self):
        for args in [(32, 30, "staging"), (32, 0, "owned-local"), (-1, 30, "owned-local")]:
            with self.assertRaises(ValueError):
                run.config(*args)
        with self.assertRaises(TypeError):
            run.config()

    def test_plan(self):
        with patch.object(run, "LocalStack") as stack:
            a, b = [run.run("plan", self.cfg) for _ in range(2)]
            self.assertEqual(a["config"], b["config"])
            self.assertNotEqual(a["run_id"], b["run_id"])
            self.assertEqual(a["status"], "NOT_RUN")
            self.assertEqual((a["owner_get"], a["foreign_get"]), ("NOT_RUN", "NOT_RUN"))
            stack.assert_not_called()

    def test_blocked(self):
        for name in ("hp1", "hp2"):
            result = run.run(name, self.cfg)
            self.assertEqual((result["status"], result["exit"]), ("BLOCKED", 2))
            with self.assertRaises(ValueError):
                getattr(evidence, name)({"source": "fixture"})

    def test_database(self):
        db = Mock()
        db.sql.return_value = '["off"]'
        with self.assertRaises(AssertionError):
            run.inspect_db(db, "inventory")
        self.assertIn("READ ONLY", db.sql.call_args.args[1])
        with self.assertRaises(KeyError):
            run.inspect_db(db, "other")

    def test_start_failure_cleanup_and_redaction(self):
        cleaned = []

        def start(env, timeout):
            env.stack.callback(cleaned.append, env.id)
            raise RuntimeError("secret=DO_NOT_PRINT")

        with patch.object(run.infra, "service_jars", return_value=({}, "17")), \
                patch.object(run.LocalStack, "start", start):
            report = run.run("smoke", self.cfg)
        self.assertEqual(cleaned, [report["run_id"]])
        self.assertEqual(report["status"], "FAIL")
        self.assertNotIn("DO_NOT_PRINT", json.dumps(report))

    def test_wrong_label(self):
        env = run.LocalStack("a" * 32, Mock())
        env.docker = Mock(return_value=Mock(stdout="another owner"))
        with self.assertRaises(RuntimeError):
            env.cleanup("container", "b" * 64)
        self.assertEqual(env.docker.call_count, 1)

    def test_early_exit_and_timeout(self):
        with self.assertRaises(AssertionError):
            run.alive(Mock(**{"poll.return_value": 1}))
        with self.assertRaises(TimeoutError):
            run.infra.wait_for("never ready", lambda left: False, .01)

    def test_smoke_no_promotion(self):
        with patch.object(run.infra, "service_jars", return_value=({}, "17")), \
                patch.object(run, "LocalStack") as cls, patch.object(run, "order_service") as order, patch.object(run, "seed_stack") as seed:
            env = cls.return_value
            env.database_readiness.return_value = [{"passed": True}]
            seed.return_value = [{"passed": True}]
            env.service.return_value.poll.return_value = None
            order.return_value = [env.service.return_value]
            report = run.run("smoke", self.cfg)
            self.assertEqual((report["hp1"], report["hp2"]), ("BLOCKED", "BLOCKED"))
            seed.return_value = [{"passed": False}]
            self.assertEqual(run.run("smoke", self.cfg)["status"], "FAIL")

    def test_cleanup_preserves_primary_error(self):
        report = {}
        with self.assertRaisesRegex(ValueError, "primary"):
            with run.resources(report) as stack:
                stack.callback(Mock(side_effect=RuntimeError("cleanup")))
                raise ValueError("primary")
        self.assertEqual(report["cleanup"], "failed")

    def test_mismatch_before_network(self):
        with patch.object(run, "LocalStack") as stack:
            for cfg in ({}, dict(self.cfg, target="foreign")):
                self.assertEqual(run.run("contract", cfg)["status"], "FAIL")
            stack.assert_not_called()

    def test_filtered_owner_failure_id(self):
        with patch.object(run, "execute", side_effect=AssertionError("owner.read.headerCorrelation")):
            self.assertEqual(run.run("contract", self.cfg)["assertion_id"], "owner.read.headerCorrelation")

    def test_single_obligation_for_created_order(self):
        env = Mock()
        oid = str(run.uuid4())
        env.sql.return_value = f"BEGIN\n{oid}\nCOMMIT"
        self.assertEqual(run.read_obligation(env, "ORD-1"), oid)
        db, sql = env.sql.call_args.args
        self.assertEqual(db, "order_db")
        self.assertIn("BEGIN READ ONLY", sql)
        self.assertIn("WHERE order_id='ORD-1'", sql)

    def test_missing_or_multiple_obligations(self):
        env = Mock()
        for rows in ([], [str(run.uuid4()), str(run.uuid4())]):
            env.sql.return_value = "\n".join(["BEGIN", *rows, "COMMIT"])
            with self.subTest(count=len(rows)), self.assertRaisesRegex(AssertionError, "owner.db.count"):
                run.read_obligation(env, "ORD-1")

    def test_owner_view_rejects_wrong_or_extra_data(self):
        created = dict(orderId="ORD-1", createdAt="start", expireAt="end", correlationId="trace")
        obligation = str(run.uuid4())
        view = dict(**created, status="PENDING", storeId="STORE-001", currency="VND",
                    items=[dict(sku="SKU-001", quantity=2, unitPrice="125000.00", lineTotal="250000.00")],
                    totalAmount="250000.00", consentReference="consent", reservationStatus="NOT_CREATED",
                    obligationId=obligation, currentAttemptId=None, attempts=[], canRetryPayment=False, retryReason=None)
        run.assert_order_view(view, created, 2, "consent", obligation)
        for value, label in ((None, "uuid"), ("invalid", "uuid"), (obligation.replace("-", ""), "uuid"),
                             (str(run.uuid4()), "match")):
            with self.subTest(label=label), self.assertRaisesRegex(AssertionError, "owner.obligation." + label):
                run.assert_order_view(view | {"obligationId": value}, created, 2, "consent", obligation)
        for delta in (dict(orderId="ORD-2"), dict(status="CONFIRMED"), dict(currentAttemptId=obligation),
                      dict(retryReason="retry"), dict(attempts=[{}]), dict(reservationStatus="RESERVED"),
                      dict(canRetryPayment=0), dict(claimToken="internal"), dict(totalAmount="0.00")):
            with self.subTest(delta=delta), self.assertRaises(AssertionError):
                run.assert_order_view(view | delta, created, 2, "consent", obligation)
        with self.assertRaises(AssertionError):
            run.assert_order_view({key: value for key, value in view.items() if key != "retryReason"},
                                  created, 2, "consent", obligation)

    def test_error_correlation_boundaries(self):
        code = "ORDER_NOT_FOUND"
        error = dict(code=code, message="error", details=[], retryable=False)
        boundary = "é" * 128
        run.assert_error({"error": dict(error, correlationId=boundary)}, code, boundary)

        for header, value in (("x" * 129, "x" * 129), ("   ", "   "), ("", ""), (None, None),
                              (42, 42), ("trace", "trace "), ("trace ", "trace")):
            with self.subTest(header=header, value=value), self.assertRaisesRegex(AssertionError, "^error envelope$"):
                run.assert_error({"error": dict(error, correlationId=value)}, code, header)
        with self.assertRaisesRegex(AssertionError, "^error envelope$"):
            run.assert_error({"error": error}, code, "trace")

    def test_get_errors_distinguish_owner_denial_and_validate_envelope(self):
        for code in ("ORDER_ACCESS_DENIED", "UNAUTHENTICATED", "ORDER_NOT_FOUND", "IDEMPOTENCY_KEY_CONFLICT"):
            body = dict(error=dict(code=code, message="error", details=[], retryable=False, correlationId="trace"))
            run.assert_error(body, code, "trace")
            for invalid in (body | {"orderId": "ORD-1"}, dict(error=body["error"] | {"code": "FORBIDDEN"}),
                            dict(error=body["error"] | {"retryable": 0})):
                with self.subTest(code=code, invalid=invalid), self.assertRaises(AssertionError):
                    run.assert_error(invalid, code, "trace")

    def test_snapshot_change_fails_and_preserves_evidence(self):
        report = {"assertions": []}
        expected = {"order": {"orders": [1, "before"]}}
        actual = {"order": {"orders": [1, "after"]}}
        with patch.object(run, "snapshot", return_value=actual), self.assertRaisesRegex(AssertionError, r"^owner\.snapshot$"):
            run.unchanged_snapshot(Mock(), report, "owner GET", expected)
        self.assertEqual(report["snapshots"]["owner GET"], actual)
        self.assertFalse(report["assertions"][0]["passed"])

    def hp1_trace(self):
        trace = dict(source="cross-service-runtime", accepted=202, initial="PENDING",
                     owner_poll=True, order_id="o", correlation_id="c", attempt_id="a",
                     debits=1, commits=1, outbox_count=1, status="CONFIRMED", event_id="e",
                     replay_unchanged=True, confirmed_at="2026-12-01T00:00:00Z",
                     expire_at="2026-12-01T00:05:00Z")
        trace["effects"] = [dict(order_id="o", correlation_id="c", kind=k, gate="ACCEPTED",
                                 command_id=k, verified=True, attempt_id="a")
                            for k in ("RESERVE", "CAPTURE", "COMMIT", "CONFIRM")]
        return trace

    def test_order_invariants(self):
        trace = self.hp1_trace()
        evidence.hp1(trace)
        for value in (False, None, 0, 1, "false", "FAIL", "BLOCKED", "NOT_RUN"):
            for index, effect in enumerate(trace["effects"][:3]):
                with self.subTest(operation=effect["kind"], verified=value):
                    effects = trace["effects"].copy()
                    effects[index] = dict(effect, verified=value)
                    with self.assertRaisesRegex(ValueError, "^authority$"):
                        evidence.hp1(dict(trace, effects=effects))
            with self.subTest(replay_unchanged=value), self.assertRaisesRegex(ValueError, "^terminal$"):
                evidence.hp1(dict(trace, replay_unchanged=value))

        for bad in [dict(owner_poll="BLOCKED"), dict(owner_poll="NOT_RUN"), dict(owner_poll="FAIL"), dict(debits=2), dict(confirmed_at=trace["expire_at"]),
                    dict(effects=trace["effects"][::-1])]:
            with self.assertRaises(ValueError):
                evidence.hp1({**trace, **bad})

    def hp2_trace(self, failures=("UNKNOWN",)):
        # Synthetic normalized observations only, no broker, DB writes or runtime report.
        origin = self.hp1_trace()
        eid = "00000000-0000-4000-8000-000000000032"
        origin["event_id"] = eid
        at = origin["confirmed_at"]
        payload = dict(orderId="o", status="CONFIRMED", confirmedAt=at)

        def digest(obj):
            return evidence.sha256(json.dumps(obj, sort_keys=True, separators=(",", ":")).encode()).hexdigest()

        event = dict(eventId=eid, aggregateId="o", correlationId="c", eventType="OrderConfirmed",
                     aggregateVersion=2, producer="order-service", commandId="COMMIT",
                     schemaVersion=1, payload=payload, occurredAt=at, payloadHash=digest(payload))
        wire = dict(exchange="row.events.v1", routing_key="order.confirmed.v1", message_id=eid,
                    correlation_id="c", type="OrderConfirmed", delivery_mode=2)
        routing = dict(event_id=eid, channel_session="channel-1", tag=1)
        key = f"notification:{eid}:OrderConfirmed:internal"
        inbox = dict(inbox_id="i", write_xid="52", event_id=eid, consumer_name="notification.order-events.v1",
                     disposition="ACCEPTED", event_type="OrderConfirmed", schema_version=1,
                     payload_hash=digest(payload), envelope_dedupe_hash=digest(event))
        snapshot = json.dumps(payload)
        task = dict(inbox_id="i", task_id="t", write_xid="52", notification_id=key, snapshot=snapshot,
                    status="PENDING", attempt_count=0, notification_type="OrderConfirmed", channel="internal")
        intake = dict(inbox=[inbox], tasks=[task], attempts=[], receipts=[])
        def stamp(second):
            return f"2026-12-01T00:00:{second:02d}Z"

        attempts = [dict(task_id="t", sequence_no=i, outcome=outcome,
                         started_at=stamp(4*i), finished_at=stamp(4*i+1))
                    for i, outcome in enumerate((*failures, "SENT"), 1)]
        sent = dict(inbox=[deepcopy(inbox)], tasks=[dict(task, status="SENT", write_xid="61",
                    attempt_count=len(attempts), provider_reference="r")], receipts=[dict(notification_id=key,
                    receipt_id="r", snapshot_fingerprint=evidence.sha256(snapshot.encode()).hexdigest())],
                    attempts=attempts)
        failed = dict(inbox=[deepcopy(inbox)], tasks=[dict(task, write_xid="58", provider_reference=None,
                      status="UNKNOWN" if failures[-1] == "UNKNOWN" else "PENDING", attempt_count=len(failures))],
                      attempts=deepcopy(attempts[:-1]), receipts=[])
        last = 4 * len(failures)
        acquisition = dict(before=dict(seq=7, at=stamp(1)),
                           failed_notification=dict(seq=8, at=stamp(last+2)),
                           failed=dict(seq=9, at=stamp(last+3)),
                           retry_start=dict(seq=10, task_id="t", sequence_no=len(attempts)),
                           sent=dict(seq=11, at=stamp(last+6)), recovered=dict(seq=12, at=stamp(last+7)))
        before = dict(orders=[dict(order_id="o", status="CONFIRMED", confirmed_at=at,
                                  correlation_id="c", version=2)],
                      outbox=[dict(order_id="o", correlation_id="c", aggregate_version=2, event_id=eid,
                                   event_type="OrderConfirmed", payload_hash=digest(payload),
                                   envelope=deepcopy(event), publish_status="PUBLISHED", published_at=at,
                                   exchange_name=wire["exchange"], routing_key=wire["routing_key"])])
        return dict(source="cross-service-runtime", order_id="o", correlation_id="c", hp1=origin,
                    outbox=event, published=deepcopy(event), consumed=deepcopy(event), outbox_count=1,
                    timeline=["terminal_commit", "publish", "consume", "inbox_task_commit", "broker_ack"],
                    publish_metadata=wire, delivery=dict(wire, **routing, seq=4, queue="row.notification.order-events.v1"),
                    intake_commit=dict(routing, seq=5, write_xid="52"), ack=dict(routing, seq=6, multiple=False),
                    broker_ack_delta=1, notification_id=key, task_id="t", provider_keys=[key, key],
                    inbox_count=1, task_count=1, receipts=1, effects=1, intake=intake, sent=sent,
                    failed_notification=failed, acquisition=acquisition,
                    before=before, failed=deepcopy(before), recovered=deepcopy(before))

    def test_hp2_requires_ack_after_commit_and_matching_receipt(self):
        trace = self.hp2_trace()
        evidence.hp2(trace)
        for delta in ({"tag": 2}, {"tag": True}, {"event_id": "foreign"},
                      {"channel_session": "reconnected"}, {"multiple": True}):
            with self.subTest(delta=delta), self.assertRaisesRegex(ValueError, "^delivery ACK$"):
                evidence.hp2(dict(trace, ack={**trace["ack"], **delta}))
        with self.assertRaisesRegex(ValueError, "^delivery ACK$"):
            evidence.hp2({k: v for k, v in trace.items() if k not in ("delivery", "ack")})
        for bad in [dict(broker_ack_delta=True), dict(receipts=2), dict(provider_keys=["other"]), dict(broker_ack_delta=0),
                    dict(timeline=trace["timeline"][::-1]), dict(failed="changed")]:
            with self.assertRaises(ValueError):
                evidence.hp2({**trace, **bad})

    def test_hp2_delivery_rejects_cross_cohort_or_unlinked_observations(self):
        for path, value in [
                (("hp1", "event_id"), "other"), (("published", "payloadHash"), "bad"),
                (("consumed", "schemaVersion"), True), (("publish_metadata", "exchange"), "wrong"),
                (("delivery", "message_id"), "wrong"), (("delivery", "queue"), "wrong"),
                (("delivery", "routing_key"), "order.failed.v1"), (("intake_commit", "seq"), 6),
                (("intake_commit", "tag"), 2), (("intake_commit", "write_xid"), "other"),
                (("intake", "inbox", 0, "envelope_dedupe_hash"), "bad"),
                (("intake", "tasks", 0, "write_xid"), "late"),
                (("sent", "tasks", 0, "inbox_id"), "other"), (("sent", "tasks", 0, "status"), "UNKNOWN"),
                (("sent", "receipts", 0, "receipt_id"), "other"),
                (("sent", "receipts", 0, "snapshot_fingerprint"), "bad"),
                (("sent", "attempts", 1, "task_id"), "other"),
                (("sent", "attempts", 1, "finished_at"), None), (("effects",), True),
                (("before", "outbox", 0, "publish_status"), "NEW")]:
            trace = self.hp2_trace()
            target = trace
            for key in path[:-1]:
                target = target[key]
            target[path[-1]] = value
            with self.subTest(path=path), self.assertRaises(ValueError):
                evidence.hp2_delivery(trace)

    def test_hp2_positive_does_not_establish_failure_recovery(self):
        trace = self.hp2_trace()
        trace["failed"]["orders"][0]["version"] += 1
        evidence.hp2_delivery(trace)
        with self.assertRaisesRegex(ValueError, "Order/Outbox"):
            evidence.hp2(trace)
        del trace["intake_commit"]
        with self.assertRaisesRegex(ValueError, "commit before ACK"):
            evidence.hp2_delivery(trace)

    def test_single_send_is_not_recovery(self):
        trace = self.hp2_trace()
        sent = trace["sent"]
        sent["attempts"] = [dict(sent["attempts"][-1], sequence_no=1)]
        sent["tasks"][0]["attempt_count"] = 1
        trace["provider_keys"] = [trace["notification_id"]]
        for key in ("acquisition", "failed_notification", "failed", "recovered"):
            del trace[key]
        evidence.hp2_delivery(trace)
        with self.assertRaisesRegex(ValueError, "missing failed attempt"):
            evidence.hp2(trace)

    def test_recovery_prefix_and_uncertain_receipt(self):
        for failures in (("RETRYABLE_FAILURE",), ("UNKNOWN",), ("RETRYABLE_FAILURE", "UNKNOWN")):
            trace = self.hp2_trace(failures)
            if failures[-1] == "UNKNOWN":
                trace["failed_notification"]["receipts"] = deepcopy(trace["sent"]["receipts"])
            trace["sent"]["attempts"].reverse()  # unordered DB result
            evidence.hp2(trace)

    def test_failed_phase_requires_independent_acquisitions(self):
        for missing in ("failed_notification", "acquisition", "failed", "recovered"):
            trace = self.hp2_trace()
            del trace[missing]
            evidence.hp2_delivery(trace)
            label = {"failed_notification": "missing failed observation", "acquisition": "missing acquisition"}
            with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, "^" + label.get(missing, "Order/Outbox") + "$"):
                evidence.hp2(trace)
        for phase, field, value, invariant in [
                ("failed_notification", "at", "2026-12-01T00:00:04Z", "failure window"),
                ("failed_notification", "at", "2026-12-01T00:00:08Z", "failure window"),
                ("failed_notification", "at", "2026-12-01T00:00:11Z", "failure window"),
                ("sent", "at", "2026-12-01T00:00:08Z", "failure window"),
                ("failed", "seq", 10, "acquisition order"),
                ("retry_start", "seq", None, "acquisition order"),
                ("retry_start", "task_id", "other", "retry binding"),
                ("retry_start", "sequence_no", 1, "retry binding"),
                ("recovered", "seq", 9, "acquisition order"),
                ("recovered", "at", "2026-12-01T00:00:07Z", "Order acquisition"),
                ("before", "at", "2026-12-01T00:00:07Z", "Order acquisition")]:
            trace = self.hp2_trace()
            trace["acquisition"][phase][field] = value
            with self.subTest(phase=phase, field=field, value=value), self.assertRaisesRegex(ValueError, "^" + invariant + "$"):
                evidence.hp2(trace)

    def test_failed_phase_must_match_durable_prefix(self):
        for table, field, value, invariant in [
                ("inbox", "event_id", "other", "failed identity"),
                ("tasks", "inbox_id", "other", "failed identity"),
                ("tasks", "task_id", "other", "failed identity"),
                ("tasks", "notification_id", "other", "failed identity"),
                ("tasks", "channel", "mock", "failed identity"),
                ("tasks", "notification_type", "Other", "failed identity"),
                ("tasks", "snapshot", "{}", "failed identity"),
                ("tasks", "status", "SENT", "failed state"),
                ("tasks", "status", "PENDING", "failed state"),
                ("tasks", "attempt_count", True, "attempt count"),
                ("tasks", "attempt_count", 2, "attempt count"),
                ("attempts", "outcome", "FAILED", "failed history"),
                ("attempts", "sequence_no", 2, "attempt sequence"),
                ("attempts", "started_at", "2026-12-01T00:00:03Z", "failed history")]:
            trace = self.hp2_trace()
            trace["failed_notification"][table][0][field] = value
            with self.subTest(field=field, value=value), self.assertRaisesRegex(ValueError, "^" + invariant + "$"):
                evidence.hp2(trace)
        trace = self.hp2_trace()
        trace["failed_notification"]["receipts"] = [dict(receipt_id="foreign")]
        with self.assertRaisesRegex(ValueError, "^failed receipt$"):
            evidence.hp2(trace)
        for phase in ("failed", "recovered"):
            for table in ("orders", "outbox"):
                trace = self.hp2_trace()
                trace[phase][table].clear()
                with self.subTest(phase=phase, table=table), self.assertRaisesRegex(ValueError, "^Order/Outbox$"):
                    evidence.hp2(trace)

    def test_sequential_retry_chronology(self):
        trace = self.hp2_trace()
        second = trace["sent"]["attempts"][1]
        second["started_at"] = "2026-12-01T01:00:05+01:00"  # same instant as first finish
        evidence.hp2_delivery(trace)
        for index, field, value, invariant in [
                (1, "started_at", "2026-12-01T00:00:04Z", "attempt chronology"),
                (0, "finished_at", "2026-12-01T00:00:03Z", "attempt chronology"),
                (0, "started_at", "2026-12-01T00:00:04", "timestamp"),
                (1, "finished_at", "invalid", "timestamp"),
                (1, "sequence_no", 1, "attempt sequence"),
                (1, "sequence_no", 3, "attempt sequence"),
                (0, "sequence_no", True, "attempt binding"),
                (0, "task_id", "other", "attempt binding"),
                (0, "outcome", "SENT", "attempt outcome"),
                (0, "outcome", "FAILED", "attempt outcome"),
                (1, "outcome", "UNKNOWN", "attempt outcome")]:
            trace = self.hp2_trace()
            trace["sent"]["attempts"][index][field] = value
            with self.subTest(field=field, value=value), self.assertRaisesRegex(ValueError, "^" + invariant + "$"):
                evidence.hp2_delivery(trace)
        trace = self.hp2_trace()
        first, second = trace["sent"]["attempts"]
        first.update(started_at="2026-12-01T00:00:10Z", finished_at="2026-12-01T00:00:11Z")
        with self.assertRaisesRegex(ValueError, "^attempt chronology$"):
            evidence.hp2_delivery(trace)
        del second["started_at"]
        with self.assertRaisesRegex(ValueError, "^timestamp$"):
            evidence.hp2_delivery(trace)
