package com.example.orderworkflow.order.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.stream.Stream;
import java.util.Optional;
import java.util.UUID;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Decision;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Operation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Reason;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Slot;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.State;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/** Transactional storage for R1 decisions. Called explicitly; there is no worker or network client. */
@Repository
public class DurableRetryRepository {
    private final JdbcTemplate jdbc;
    private final SagaPersistenceRepository persistence;
    private final SagaRepository sagas;
    private final OrderStateRepository orders;
    private final ObjectMapper json;

    public DurableRetryRepository(JdbcTemplate jdbc, SagaPersistenceRepository persistence,
            SagaRepository sagas, OrderStateRepository orders, ObjectMapper json) {
        this.jdbc = jdbc;
        this.persistence = persistence;
        this.sagas = sagas;
        this.orders = orders;
        this.json = json;
    }

    public record Owner(UUID token, long generation) {}
    public record Awaited(UUID stepId, long revision, UUID nonce, Instant dueAt) {}
    public record Started(UUID attemptId, UUID intentId, UUID commandId, String key, String hash, Action action) {}

    private record Step(UUID id, String orderId, SagaPersistenceRepository.LockedSaga saga,
            UUID intentId, UUID commandId, String key, String hash, String status,
            Operation operation, State state, OrderRetryPolicyConfig config, Long revision, long generation,
            Slot slot, Reason reason, UUID waiter, UUID inFlight, int queryCount, int backgroundCount) {
        Instant now() { return saga.now().toInstant(); }
        boolean payment() { return operation == Operation.CAPTURE || operation == Operation.REFUND; }
    }

    @Transactional
    public boolean enroll(UUID stepId, Owner owner, OrderRetryPolicyConfig config) {
        if (Stream.concat(config.sendBackoff().stream(), Stream.of(config.maxJournalJitter(), config.reservePoll(),
                config.compensationRetry(), config.journalPoll(), config.paymentFastPoll(), config.paymentSlowPoll(),
                config.paymentBackgroundPoll())).anyMatch(duration -> duration.getNano() % 1000 != 0)) {
            throw new IllegalArgumentException("Durable retry timing must be representable at PostgreSQL precision");
        }
        return lock(stepId, owner).filter(step -> step.revision() == null && "NOT_STARTED".equals(step.status())
                && step.state().sends() == 0 && step.queryCount() == 0 && step.backgroundCount() == 0
                && step.state().unknownSince() == null).map(step -> {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM saga_attempts WHERE step_id=?)
                        OR EXISTS(SELECT 1 FROM saga_intents WHERE intent_id=?
                          AND (dispatch_authorized_at IS NOT NULL OR status<>'AUTHORIZED'))
                    """, Boolean.class, stepId, step.intentId()))) return false;
            var initial = new State(config.version(), 0, 0, 0, 0, null);
            Decision decision = new OrderRetryPolicy(config).after(step.operation(), initial,
                    Observation.INITIAL, null, step.now(), Duration.ZERO);
            jdbc.update("UPDATE saga_steps SET retry_config=CAST(? AS jsonb), policy_version=?, "
                    + "retry_revision=1,retry_generation=?,retry_branch=?,retry_reason=? WHERE step_id=?",
                    encode(config), config.version(), owner.generation(), step.saga().branch(), decision.reason().name(),
                    step.id());
            store(step, 1, owner.generation(), decision);
            return true;
        }).orElse(false);
    }

    /** Registers a live waiter before a slot becomes overdue. A restarted caller must recover first. */
    @Transactional
    public Optional<Awaited> await(UUID stepId, Owner owner) {
        return lock(stepId, owner).filter(step -> currentSlot(step, owner)
                && step.waiter() == null && (!paymentSlot(step.slot().action())
                        || !step.now().isAfter(step.slot().dueAt()))).map(step -> {
            UUID nonce = UUID.randomUUID();
            jdbc.update("UPDATE saga_steps SET retry_waiter=? WHERE step_id=?", nonce, step.id());
            return new Awaited(step.id(), step.revision(), nonce, step.slot().dueAt());
        });
    }

    /** Resumes from persisted history. An obsolete waiter is invalidated by a revision change. */
    @Transactional
    public boolean recover(UUID stepId, Owner owner) {
        return lock(stepId, owner).filter(step -> step.revision() != null).map(step -> {
            if (step.inFlight() != null) {
                // A current holder can still be sending. Only a fenced successor can resolve the gap.
                return step.generation() != owner.generation() && finish(step, owner, step.inFlight(),
                        Observation.UNKNOWN, null, "DISPATCH_OUTCOME_UNKNOWN");
            }
            if (step.slot() == null) return false;
            var current = new Decision(step.reason(), step.slot(), step.state().unknownSince());
            var next = new OrderRetryPolicy(step.config()).resume(step.operation(), step.state(), current, step.now());
            if (step.generation() == owner.generation() && step.waiter() == null && next.equals(current)) return false;
            store(step, step.revision() + 1, owner.generation(), next);
            return true;
        }).orElse(false);
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public Optional<Started> consume(Awaited awaited, Owner owner) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Retry slot consumption requires a transaction that commits before return");
        }
        return lock(awaited.stepId(), owner).filter(step -> currentSlot(step, owner)
                && step.revision() == awaited.revision() && Objects.equals(step.waiter(), awaited.nonce())
                && awaited.nonce() != null && !step.now().isBefore(step.slot().dueAt())
                && executable(step)).map(step -> start(step, owner));
    }

    @Transactional
    public boolean complete(UUID stepId, Owner owner, UUID attemptId, Observation observation,
            UUID evidenceId, String errorCode) {
        return lock(stepId, owner).filter(step -> step.revision() != null && step.generation() == owner.generation()
                && attemptId.equals(step.inFlight())).map(step -> finish(step, owner, attemptId,
                        observation, evidenceId, errorCode)).orElse(false);
    }

    private boolean currentSlot(Step step, Owner owner) {
        return step.revision() != null && step.generation() == owner.generation() && step.slot() != null
                && step.inFlight() == null && !finalEvidence(step);
    }

    private static boolean paymentSlot(Action action) {
        return action == Action.PAYMENT_FAST_QUERY || action == Action.PAYMENT_SLOW_QUERY;
    }

    private boolean executable(Step step) {
        Action action = step.slot().action();
        if (action == Action.SEND) {
            return step.state().sends() < 5 && sagas.findDurableDispatch(step.id(), step.saga())
                    .filter(dispatch -> orders.permitsDispatch(step.orderId(), step.saga(), dispatch.operation(),
                            dispatch.intentId(), dispatch.attemptId(), dispatch.payload())).isPresent();
        }
        if (action == Action.BACKGROUND_SEND) return false;
        if (!paymentSlot(action)) return true;
        var current = new Decision(step.reason(), step.slot(), step.state().unknownSince());
        var policy = new OrderRetryPolicy(step.config());
        if (!current.equals(policy.resume(step.operation(), step.state(), current, step.slot().dueAt()))) return false;
        Instant phaseEnd = step.state().unknownSince().plus(step.config().paymentFastPoll().multipliedBy(12));
        if (action == Action.PAYMENT_SLOW_QUERY) {
            phaseEnd = phaseEnd.plus(step.config().paymentSlowPoll().multipliedBy(18));
        }
        return step.now().isBefore(phaseEnd)
                || (step.now().equals(phaseEnd) && step.slot().dueAt().equals(phaseEnd));
    }

    private Started start(Step step, Owner owner) {
        UUID attemptId = UUID.randomUUID();
        Action action = step.slot().action();
        boolean send = action == Action.SEND;
        boolean background = action == Action.BACKGROUND_QUERY;
        int fast = action == Action.PAYMENT_FAST_QUERY ? 1 : 0;
        int slow = action == Action.PAYMENT_SLOW_QUERY ? 1 : 0;
        int lookup = step.payment() && !send && !background && fast + slow == 0 ? 1 : 0;
        int query = send || background || lookup == 1 ? 0 : 1;
        String kind = send ? "SEND" : background ? "BACKGROUND_QUERY" : "QUERY";
        int sequence = send ? step.state().sends() + 1 : background ? step.backgroundCount() + 1
                : step.state().fastQueries() + step.state().slowQueries() + step.state().otherQueries() + 1;
        if (send) {
            jdbc.update("""
                    UPDATE saga_intents SET dispatch_generation=?,status='DISPATCH_AUTHORIZED',
                        dispatch_authorized_at=?,updated_at=? WHERE intent_id=?
                    """, owner.generation(), ts(step.now()), ts(step.now()), step.intentId());
        }
        jdbc.update("""
                UPDATE saga_steps SET attempt_count=attempt_count+?,query_count=query_count+?,
                    background_query_count=background_query_count+?,fast_query_count=fast_query_count+?,
                    slow_query_count=slow_query_count+?,payment_lookup_count=payment_lookup_count+?,
                    retry_phase=NULL,retry_waiter=NULL,retry_in_flight=?,next_attempt_at=NULL,next_query_at=NULL,
                    saga_generation=?,updated_at=? WHERE step_id=?
                """, send ? 1 : 0, query, background ? 1 : 0, fast, slow, lookup,
                attemptId, owner.generation(), ts(step.now()), step.id());
        jdbc.update("""
                INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at,
                    slot_revision,slot_due_at,slot_generation,slot_phase,slot_reason)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, attemptId, step.id(), kind, sequence, ts(step.now()), step.revision(), ts(step.slot().dueAt()),
                owner.generation(), action.name(), step.reason().name());
        if (send) {
            jdbc.update("""
                    INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,action,new_state,correlation_id,happened_at)
                    SELECT gen_random_uuid(),saga_id,?,'WORKER','SEND_AUTHORIZED',
                        jsonb_build_object('intentId',?::text,'sendAttemptId',?::text,'operation',operation,
                            'generation',?::bigint,'sequenceNo',?::integer,'slotRevision',?::bigint),
                        correlation_id,? FROM saga_steps WHERE step_id=?
                    """, step.orderId(), step.intentId(), attemptId, owner.generation(), sequence, step.revision(),
                    ts(step.now()), step.id());
        }
        return new Started(attemptId, step.intentId(), step.commandId(), step.key(), step.hash(), action);
    }

    private boolean finish(Step step, Owner owner, UUID attemptId, Observation observation,
            UUID evidenceId, String errorCode) {
        if (observation == Observation.INITIAL || observation == Observation.VERIFIED_RESEND_ELIGIBLE) return false;
        if ((observation == Observation.SUCCEEDED || observation == Observation.FAILED)
                && (evidenceId == null || !verifiedOutcome(step, evidenceId, observation))) return false;
        Slot started = jdbc.queryForObject("""
                SELECT slot_phase,slot_due_at FROM saga_attempts
                WHERE step_id=? AND attempt_id=? AND slot_revision=? AND finished_at IS NULL
                """, (rs, row) -> new Slot(Action.valueOf(rs.getString(1)), rs.getTimestamp(2).toInstant()),
                step.id(), attemptId, step.revision());
        if (observation == Observation.TRANSIENT_RESEND_ELIGIBLE && started.action() != Action.SEND) return false;
        var decision = new OrderRetryPolicy(step.config()).after(step.operation(), step.state(), observation,
                started, step.now(), Duration.ZERO);
        if (decision.slot() != null && decision.slot().action() == Action.BACKGROUND_SEND) {
            // R1 reaches background SEND only after the shared SEND budget is exhausted.
            decision = new Decision(decision.reason(), null, decision.unknownSince());
        }
        if (finalEvidence(step) && decision.slot() != null) {
            decision = new Decision(Reason.AWAIT_VERIFIED_EVIDENCE, null, decision.unknownSince());
        }
        jdbc.update("""
                UPDATE saga_attempts SET finished_at=?,outcome=?,error_code=?,retry_evidence_id=?
                WHERE attempt_id=?
                """, ts(step.now()), observation.name(), errorCode, evidenceId, attemptId);
        if ("NOT_STARTED".equals(step.status()) || "IN_PROGRESS".equals(step.status())
                || "UNKNOWN".equals(step.status())) {
            String status = "IN_PROGRESS";
            String failure = "NONE";
            if (decision.unknownSince() != null) {
                status = "UNKNOWN";
                failure = "UNKNOWN";
            } else if (decision.slot() != null && decision.slot().action() == Action.SEND) {
                failure = "TRANSIENT";
            }
            jdbc.update("UPDATE saga_steps SET status=?,failure_class=?,last_error=? WHERE step_id=?",
                    status, failure, errorCode, step.id());
        }
        store(step, step.revision() + 1, owner.generation(), decision);
        return true;
    }

    private void store(Step step, long revision, long generation, Decision decision) {
        Slot slot = decision.slot();
        boolean send = slot != null && slot.action() == Action.SEND;
        jdbc.update("""
                UPDATE saga_steps SET retry_revision=?,retry_generation=?,retry_phase=?,retry_reason=?,
                    retry_waiter=NULL,retry_in_flight=NULL,unknown_since=?,next_attempt_at=?,next_query_at=?,
                    updated_at=? WHERE step_id=?
                """, revision, generation, slot == null ? null : slot.action().name(), decision.reason().name(),
                ts(decision.unknownSince()), send ? ts(slot.dueAt()) : null,
                !send && slot != null ? ts(slot.dueAt()) : null, ts(step.now()), step.id());
    }

    private boolean finalEvidence(Step step) {
        return evidence(step, null, null);
    }

    private boolean verifiedOutcome(Step step, UUID id, Observation observation) {
        if (observation == Observation.FAILED) {
            return evidence(step, id, step.operation() == Operation.RESERVE ? "REJECTED" : "FAILED");
        }
        String expected = switch (step.operation()) {
            case RESERVE -> "RESERVED";
            case COMMIT -> "COMMITTED";
            case RELEASE, UNDO_COMMIT -> "RELEASED";
            case CANCEL -> "CANCELLATION_RECORDED";
            case CAPTURE, REFUND -> "SUCCEEDED";
            case CLOSURE -> "NO_EFFECT";
        };
        return evidence(step, id, expected);
    }

    private boolean evidence(Step step, UUID id, String status) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM verified_evidence WHERE intent_id=? AND command_id=?
                    AND command_payload_hash=? AND evidence_hash IS NOT NULL
                    AND status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED','EFFECT_FOUND')
                    AND (?::uuid IS NULL OR evidence_id=?) AND (?::text IS NULL OR status=?))
                """, Boolean.class, step.intentId(), step.commandId(), step.hash(), id, id, status, status));
    }

    private Optional<Step> lock(UUID stepId, Owner owner) {
        return jdbc.query("SELECT s.order_id FROM saga_steps st JOIN sagas s USING(saga_id) WHERE st.step_id=?",
                (rs, row) -> rs.getString(1), stepId).stream().findFirst().flatMap(orderId ->
                persistence.lock(orderId, stepId).filter(saga -> saga.claimable() && saga.owns(owner.token(),
                        owner.generation())).flatMap(saga -> jdbc.query("""
                        SELECT st.* FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id
                        WHERE st.step_id=? AND i.hash_schema_version='canonical-v1'
                            AND i.status IN ('AUTHORIZED','DISPATCH_AUTHORIZED')
                            AND st.status NOT IN ('SUCCEEDED','FAILED')
                            AND ((st.retry_revision IS NULL AND st.status='NOT_STARTED' AND st.attempt_count=0
                                    AND st.next_attempt_at IS NULL AND st.next_query_at IS NULL
                                    AND st.failure_class='NONE')
                                OR st.retry_branch=?)
                        """, (rs, row) -> step(rs, orderId, saga), stepId, saga.branch()).stream().findFirst()));
    }

    private Step step(ResultSet rs, String orderId, SagaPersistenceRepository.LockedSaga saga) throws SQLException {
        Operation operation = Operation.valueOf(rs.getString("operation"));
        int queries = rs.getInt("query_count");
        int otherQueries = operation == Operation.CAPTURE || operation == Operation.REFUND
                ? rs.getInt("payment_lookup_count") : queries;
        State state = new State(rs.getString("policy_version"), rs.getInt("attempt_count"), otherQueries,
                rs.getInt("fast_query_count"), rs.getInt("slow_query_count"), instant(rs, "unknown_since"));
        String phase = rs.getString("retry_phase");
        Action action = phase == null ? null : Action.valueOf(phase);
        Slot slot = action == null ? null : new Slot(action, instant(rs,
                action == Action.SEND ? "next_attempt_at" : "next_query_at"));
        String reason = rs.getString("retry_reason");
        return new Step(rs.getObject("step_id", UUID.class), orderId, saga, rs.getObject("intent_id", UUID.class),
                rs.getObject("command_id", UUID.class), rs.getString("idempotency_key"), rs.getString("payload_hash"),
                rs.getString("status"), operation, state, decode(rs.getString("retry_config")),
                rs.getObject("retry_revision", Long.class), rs.getLong("retry_generation"), slot,
                reason == null ? null : Reason.valueOf(reason), rs.getObject("retry_waiter", UUID.class),
                rs.getObject("retry_in_flight", UUID.class), queries, rs.getInt("background_query_count"));
    }

    private String encode(OrderRetryPolicyConfig config) {
        try {
            return json.writeValueAsString(config);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("Invalid retry profile", error);
        }
    }

    private OrderRetryPolicyConfig decode(String config) {
        try {
            return config == null ? null : json.readValue(config, OrderRetryPolicyConfig.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted retry profile", error);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
