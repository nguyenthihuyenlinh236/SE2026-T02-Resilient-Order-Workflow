package com.example.orderworkflow.order.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.CommittedReleaseSend;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.ReleaseScope;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.ReleaseWaiter;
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
        return lock(stepId, owner).filter(step -> step.revision() != null)
                .map(step -> recoverLocked(step, owner)).orElse(false);
    }

    private boolean recoverLocked(Step step, Owner owner) {
        if (step.operation() == Operation.CLOSURE && step.generation() == owner.generation()
                && step.waiter() != null) return false;
        return resumeLocked(step, owner);
    }

    private boolean resumeLocked(Step step, Owner owner) {
        var proof = confirmedEffect(step);
        if (proof.isPresent()) {
            if (step.generation() > owner.generation()) return false;
            if (step.inFlight() != null) {
                return step.generation() < owner.generation() && finish(step, owner, step.inFlight(),
                        Observation.SUCCEEDED, proof.get(), null);
            }
            if (step.slot() == null) return false;
            store(step, step.revision() + 1, owner.generation(),
                    new Decision(Reason.FINAL_OUTCOME, null, step.state().unknownSince()));
            return true;
        }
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
    }

    public record RecoveryCursor(UUID sagaId, UUID stepId) {}

    public record RecoveryCandidate(RecoveryCursor cursor, String orderId, UUID intentId, String branch,
            String stepStatus, long revision, long slotGeneration, long observedGeneration) {}

    public enum RecoveryDisposition {
        RECOVERED, NO_CHANGE, CANDIDATE_CHANGED, OWNERSHIP_REQUIRED, UNCLAIMED,
        OUTSIDE_RECOVERY_SCOPE, FINAL_EVIDENCE, LIVE_WAITER, CURRENT_IN_FLIGHT, TAKEOVER_REJECTED, DATABASE_REJECTED
    }

    public record RecoveryResult(RecoveryDisposition disposition, Owner acquiredOwner) {}

    // A scan snapshot carries no lease token and confers no authority.
    public List<RecoveryCandidate> scanRecovery(RecoveryCursor after, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Recovery page must contain 1 to 100 rows");
        return jdbc.query("""
                SELECT st.saga_id,st.step_id,s.order_id,st.intent_id,s.branch,st.status,
                    st.retry_revision,st.retry_generation,s.generation
                FROM saga_steps st JOIN sagas s USING(saga_id)
                WHERE st.retry_revision IS NOT NULL
                  AND (st.retry_in_flight IS NOT NULL OR st.retry_waiter IS NOT NULL OR
                       (st.retry_phase IS NOT NULL AND (s.generation<>st.retry_generation OR
                        s.lease_until<=clock_timestamp() OR s.claim_token IS NULL OR
                        COALESCE(st.next_attempt_at,st.next_query_at)<=clock_timestamp())))
                  AND (?::uuid IS NULL OR (st.saga_id,st.step_id)>(?::uuid,?::uuid))
                ORDER BY st.saga_id,st.step_id LIMIT ?
                """, (rs, row) -> new RecoveryCandidate(
                new RecoveryCursor(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6),
                rs.getLong(7), rs.getLong(8), rs.getLong(9)), after == null ? null : after.sagaId(),
                after == null ? null : after.sagaId(), after == null ? null : after.stepId(), limit);
    }

    /**
     * Caller attests that this exact waiter has stopped, and must still own its current claim.
     * A scan never supplies this handle.
     */
    public record StoppedExecution(Awaited waiter) {
        public StoppedExecution { Objects.requireNonNull(waiter); }
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public RecoveryResult recoverCandidate(RecoveryCandidate candidate, Owner currentOwner,
            StoppedExecution stoppedExecution, Duration lease) {
        var tx = TransactionAspectSupport.currentTransactionStatus();
        if (!tx.isNewTransaction()) throw new IllegalStateException("Recovery requires an independent transaction");
        jdbc.queryForObject("SELECT set_config('lock_timeout', '1000ms', true)", String.class);

        UUID stepId = candidate.cursor().stepId();
        var guard = persistence.lock(candidate.orderId(), stepId);
        if (guard.isEmpty()) return result(RecoveryDisposition.CANDIDATE_CHANGED);
        var saga = guard.get();
        boolean current = currentOwner != null && saga.owns(currentOwner.token(), currentOwner.generation());
        if (!saga.id().equals(candidate.cursor().sagaId()) || !saga.branch().equals(candidate.branch())
                || (saga.claim().generation() != candidate.observedGeneration()
                        && !(current && saga.claim().generation() - 1 == candidate.observedGeneration()))) {
            return result(RecoveryDisposition.CANDIDATE_CHANGED);
        }
        if (saga.claim().token() == null) return result(RecoveryDisposition.UNCLAIMED);
        if (!current && (currentOwner != null || saga.claim().leaseUntil().isAfter(saga.now().toInstant()))) {
            return result(RecoveryDisposition.OWNERSHIP_REQUIRED);
        }
        if (!saga.claimable() || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT status IN ('PENDING','EXPIRING','COMPENSATING','COMPENSATION_FAILED')
                    AND (status<>'PENDING' OR expire_at>?) FROM orders WHERE order_id=?
                """, Boolean.class, saga.now(), candidate.orderId()))) {
            return result(RecoveryDisposition.OUTSIDE_RECOVERY_SCOPE);
        }

        var found = jdbc.query("""
                SELECT st.* FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id
                WHERE st.step_id=? AND st.saga_id=? AND st.intent_id=? AND st.retry_revision=?
                    AND st.retry_generation=? AND st.retry_branch=? AND st.status=?
                    AND st.status IN ('NOT_STARTED','IN_PROGRESS','UNKNOWN')
                    AND i.saga_id=st.saga_id AND i.operation=st.operation
                    AND i.hash_schema_version='canonical-v1' AND st.hash_schema_version='canonical-v1'
                    AND i.payload_hash=st.payload_hash AND i.status IN ('AUTHORIZED','DISPATCH_AUTHORIZED')
                """, (rs, row) -> step(rs, candidate.orderId(), saga), stepId, saga.id(), candidate.intentId(),
                candidate.revision(), candidate.slotGeneration(), saga.branch(), candidate.stepStatus())
                .stream().findFirst();
        if (found.isEmpty()) return result(RecoveryDisposition.CANDIDATE_CHANGED);
        var step = found.get();
        if (step.generation() > saga.claim().generation()) return result(RecoveryDisposition.CANDIDATE_CHANGED);
        // A corroborated EFFECT_FOUND still needs to drain C under the ownership checks below.
        if (evidence(step, null, null)) return result(RecoveryDisposition.FINAL_EVIDENCE);
        if (current) {
            if (step.generation() == currentOwner.generation()) {
                if (step.inFlight() != null) return result(RecoveryDisposition.CURRENT_IN_FLIGHT);
                if (step.waiter() != null && !stoppedWaiterMatches(step, stoppedExecution)) {
                    return result(RecoveryDisposition.LIVE_WAITER);
                }
            }
            return result(resumeLocked(step, currentOwner) ? RecoveryDisposition.RECOVERED : RecoveryDisposition.NO_CHANGE);
        }
        if (step.slot() == null && step.inFlight() == null) return result(RecoveryDisposition.NO_CHANGE);
        var claim = persistence.replaceClaim(saga, UUID.randomUUID(), lease);
        var successor = new Owner(claim.token(), claim.generation());
        if (!recoverLocked(step, successor)) {
            tx.setRollbackOnly();
            return result(RecoveryDisposition.TAKEOVER_REJECTED);
        }
        return new RecoveryResult(RecoveryDisposition.RECOVERED, successor);
    }

    private static boolean stoppedWaiterMatches(Step step, StoppedExecution stopped) {
        if (stopped == null) return false;
        var waiter = stopped.waiter();
        return step.id().equals(waiter.stepId()) && step.revision() == waiter.revision()
                && step.waiter().equals(waiter.nonce());
    }

    private static RecoveryResult result(RecoveryDisposition disposition) {
        return new RecoveryResult(disposition, null);
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public Optional<Started> consume(Awaited awaited, Owner owner) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Retry slot consumption requires a transaction that commits before return");
        }
        return consumeLocked(awaited,owner);
    }

    private Optional<Started> consumeLocked(Awaited awaited, Owner owner) {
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

    private record Admission(Step step, OrderStateRepository.ReleaseIdentity identity) {}

    private Optional<Admission> release(ReleaseScope scope, boolean completing) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Release requires an independent transaction");
        }
        jdbc.queryForObject("SELECT set_config('lock_timeout','1000ms',true)", String.class);
        return lock(scope.stepId(), scope.owner()).filter(s -> s.operation() == Operation.RELEASE
                && s.saga().id().equals(scope.sagaId()) && s.orderId().equals(scope.orderId())
                && s.saga().branch().equals(scope.branch().name()) && s.intentId().equals(scope.intentId())
                && s.commandId().equals(scope.commandId()) && s.hash().equals(scope.hash())
                && s.key().equals(scope.key()) && "NOT_STARTED".equals(s.status())
                && s.state().fastQueries() == 0 && s.state().slowQueries() == 0
                && s.state().sends() == (completing ? 1 : 0)
                && s.queryCount() == 0 && s.backgroundCount() == 0 && s.state().unknownSince() == null
                && (s.revision() == null || s.generation() == scope.owner().generation()
                    && OrderRetryPolicyConfig.demo().equals(s.config()) && s.reason() == Reason.INITIAL))
                .flatMap(s -> orders.releaseIdentity(s.saga(), scope, completing).map(id -> new Admission(s, id)));
    }

    private boolean releaseDue(Step s, Owner owner) {
        return currentSlot(s, owner) && s.slot().action() == Action.SEND
                && !s.slot().dueAt().isAfter(s.now()) && executable(s);
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public Optional<ReleaseWaiter> prepareRelease(ReleaseScope scope) {
        var admission = release(scope, false);
        if (admission.isEmpty()) return Optional.empty();
        var s = admission.get().step();
        if (s.waiter() != null) return Optional.empty();
        if (s.revision() == null) {
            // INITIAL on the fixed R1 profile is an immediately due SEND.
            if (!enroll(s.id(), scope.owner(), OrderRetryPolicyConfig.demo())) return Optional.empty();
            if (lock(s.id(), scope.owner()).filter(fresh -> releaseDue(fresh, scope.owner())).isEmpty()) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return Optional.empty();
            }
        } else if (!releaseDue(s, scope.owner())) return Optional.empty();
        var waiter = await(s.id(), scope.owner());
        if (waiter.isEmpty()) TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        return waiter.map(w -> new ReleaseWaiter(scope, w.revision(), w.nonce(), w.dueAt()));
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public Optional<CommittedReleaseSend> consumeRelease(ReleaseWaiter waiter) {
        var scope = waiter.scope();
        return release(scope, false).filter(a -> {
            var s = a.step();
            return releaseDue(s, scope.owner()) && s.revision() == waiter.revision()
                    && s.waiter() != null && s.waiter().equals(waiter.nonce())
                    && s.slot().dueAt().equals(waiter.dueAt());
        }).map(a -> {
            var started = start(a.step(), scope.owner());
            var id = a.identity();
            return new CommittedReleaseSend(waiter, started.attemptId(), id.reservation(), id.payload(),
                    "canonical-v1", id.correlation());
        });
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public boolean completeRelease(CommittedReleaseSend send, Optional<UUID> verifiedId) {
        var scope = send.waiter().scope();
        var admission = release(scope, true);
        if (admission.isEmpty()) return false;
        var s = admission.get().step();
        var id = admission.get().identity();
        if (!send.equals(new CommittedReleaseSend(send.waiter(), s.inFlight(), id.reservation(),
                id.payload(), "canonical-v1", id.correlation())) || s.inFlight() == null
                || s.revision() != send.waiter().revision()) return false;
        boolean matching = jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM saga_attempts a WHERE a.step_id=? AND a.attempt_id=?
                  AND a.kind='SEND' AND a.slot_phase='SEND' AND a.slot_revision=? AND a.slot_generation=?
                  AND a.slot_due_at=? AND a.finished_at IS NULL
                  AND (?::uuid IS NULL OR EXISTS (SELECT FROM verified_evidence e WHERE e.evidence_id=?
                    AND e.source_service='inventory-service' AND e.operation='RELEASE' AND e.status='RELEASED'
                    AND e.order_id=? AND e.resource_id=? AND e.entity_id=? AND e.payment_attempt_id IS NULL
                    AND e.hash_schema_version='canonical-v1' AND e.closure_id IS NULL
                    AND e.intent_id=? AND e.command_id=? AND e.command_payload_hash=? AND e.evidence_hash IS NOT NULL)))
                """, Boolean.class, s.id(), s.inFlight(), s.revision(), s.generation(), ts(send.waiter().dueAt()),
                verifiedId.orElse(null), verifiedId.orElse(null), scope.orderId(), id.reservation(), id.reservation(),
                scope.intentId(), scope.commandId(), scope.hash());
        return matching && finish(s, scope.owner(), s.inFlight(),
                verifiedId.isPresent() ? Observation.SUCCEEDED : Observation.UNKNOWN,
                verifiedId.orElse(null), verifiedId.isPresent() ? null : "RELEASE_UNCONFIRMED");
    }

    // Same transaction as the caller's locked authority check. Preserve registered waiters
    // between scans. Only an expired generation may abandon an in-flight transmission.
    record RefundSlot(Started started, Awaited waiting) {}

    RefundSlot refundSlot(UUID id, Owner owner, Awaited local) {
        var idle=new RefundSlot(null,null);
        var step = lock(id, owner).filter(s -> s.operation()==Operation.REFUND).orElseThrow();
        if (step.revision()==null) {
            if (!enroll(id,owner,OrderRetryPolicyConfig.demo())) return idle;
        } else if (step.generation()<owner.generation()) {
            if (!recoverLocked(step,owner)) return idle;
        } else if (step.generation()!=owner.generation() || step.inFlight()!=null) return idle;
        step=lock(id,owner).orElseThrow();
        if (!currentSlot(step,owner)) return idle;
        if (step.waiter()==null && paymentSlot(step.slot().action()) && step.now().isAfter(step.slot().dueAt())) {
            resumeLocked(step,owner);
            step=lock(id,owner).orElseThrow();
        }
        // Never recreate a live waiter's credentials from a scan or a database snapshot.
        var waiter=step.waiter()==null ? await(id,owner).orElse(null) : local;
        if (waiter==null || !waiter.stepId().equals(id) || waiter.revision()!=step.revision()
                || !waiter.dueAt().equals(step.slot().dueAt())
                || (step.waiter()!=null && !step.waiter().equals(waiter.nonce()))) return idle;
        if (step.now().isBefore(waiter.dueAt())) return new RefundSlot(null,waiter);
        var started=consumeLocked(waiter,owner);
        if (started.isEmpty()) resumeLocked(lock(id,owner).orElseThrow(),owner);
        return new RefundSlot(started.orElse(null),null);
    }

    boolean drainRefund(UUID id, Owner owner, UUID evidence, boolean failed) {
        var step=lock(id,owner).filter(s -> s.operation()==Operation.REFUND).orElseThrow();
        if (step.revision()==null) return false;
        if (step.generation()>owner.generation()) return false;
        if (step.inFlight()!=null) {
            return step.generation()<owner.generation() && finish(step,owner,step.inFlight(),
                    failed ? Observation.FAILED : Observation.SUCCEEDED,evidence,null);
        }
        store(step,step.revision()+1,owner.generation(),new Decision(
                failed ? Reason.MANUAL_INTERVENTION : Reason.FINAL_OUTCOME,null,step.state().unknownSince()));
        return true;
    }

    private boolean currentSlot(Step step, Owner owner) {
        return step.revision() != null && step.generation() == owner.generation() && step.slot() != null
                && step.inFlight() == null && !finalEvidence(step);
    }

    private static boolean paymentSlot(Action action) {
        return action == Action.PAYMENT_FAST_QUERY || action == Action.PAYMENT_SLOW_QUERY;
    }

    @org.springframework.beans.factory.annotation.Value("${order.closure.enabled:false}")
    private boolean closureEnabled;

    private boolean executable(Step step) {
        if (step.operation() == Operation.CLOSURE) {
            if (!closureEnabled) return false;
            var history = new ClosureHistory(jdbc, json);
            history.load(step.intentId(), false, true);
            if (!history.canSend(step.intentId(), step.saga().claim().generation())) return false;
        }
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
        boolean exhausted = decision.slot() != null && decision.slot().action() == Action.BACKGROUND_SEND
                && decision.reason() == Reason.MAIN_SEND_EXHAUSTED
                && observation == Observation.TRANSIENT_RESEND_ELIGIBLE
                && (step.operation() == Operation.RELEASE || step.operation() == Operation.REFUND)
                && ("FAILURE".equals(step.saga().branch()) || "EXPIRY".equals(step.saga().branch()));
        if (exhausted) {
            // Evidence and completion serialize on the Order lock. Check before stripping the policy slot.
            if (evidenceId != null || step.state().unknownSince() != null || step.state().sends() != 5
                    || finalEvidence(step) || !currentCompensationSend(step, attemptId)) return false;
            errorCode = "TRANSIENT_RESEND_ELIGIBLE";
        }
        if (decision.slot() != null && decision.slot().action() == Action.BACKGROUND_SEND) {
            // R1 reaches background SEND only after the shared SEND budget is exhausted.
            decision = new Decision(decision.reason(), null, decision.unknownSince());
        }
        // A delayed transport observation must not leave a verified pair awaiting another proof.
        if (observation == Observation.UNKNOWN && confirmedEffect(step).isPresent()) {
            decision = new Decision(Reason.FINAL_OUTCOME, null, decision.unknownSince());
        } else if (decision.slot() != null && finalEvidence(step)) {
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
            } else if (exhausted || decision.slot() != null && decision.slot().action() == Action.SEND) {
                failure = "TRANSIENT";
            }
            jdbc.update("UPDATE saga_steps SET status=?,failure_class=?,last_error=? WHERE step_id=?",
                    status, failure, errorCode, step.id());
        }
        store(step, step.revision() + 1, owner.generation(), decision);
        if (exhausted) {
            orders.markDurableCompensationExhausted(step.orderId(), owner.token(), owner.generation(),
                    step.id(), attemptId, step.revision());
        }
        return true;
    }

    private boolean currentCompensationSend(Step step, UUID attemptId) {
        return persistence.hasOpenCompensationBinding(step.saga(), step.orderId(), step.commandId(),
                step.key(), step.hash()) && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT FROM saga_steps st JOIN saga_intents i USING(intent_id)
                    JOIN saga_attempts a ON a.step_id=st.step_id
                    WHERE st.step_id=? AND i.intent_id=? AND i.saga_id=st.saga_id AND i.operation=st.operation
                      AND i.command_id=st.command_id AND i.idempotency_key=st.idempotency_key
                      AND i.payload_hash=st.payload_hash AND i.request_payload=st.request_payload
                      AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation=st.retry_generation
                      AND st.saga_generation=st.retry_generation AND st.status='IN_PROGRESS'
                      AND i.request_payload->>'intentId'=i.intent_id::text
                      AND i.request_payload->>'commandId'=i.command_id::text
                      AND i.request_payload->>'operation'=i.operation
                      AND a.slot_phase='SEND' AND a.slot_due_at<=a.started_at
                      AND a.attempt_id=? AND a.kind='SEND' AND a.sequence_no=st.attempt_count
                      AND a.slot_generation=st.retry_generation AND a.slot_revision=st.retry_revision
                      AND a.started_at=i.dispatch_authorized_at AND a.finished_at IS NULL
                      AND (SELECT count(DISTINCT prior.sequence_no) FROM saga_attempts prior
                          WHERE prior.step_id=st.step_id AND prior.kind='SEND' AND prior.slot_phase='SEND'
                            AND prior.sequence_no BETWEEN 1 AND 4 AND prior.finished_at IS NOT NULL
                            AND prior.slot_revision<a.slot_revision)=4
                      AND NOT EXISTS (SELECT FROM verified_evidence e WHERE e.intent_id=i.intent_id
                          OR e.command_id=i.command_id OR (e.order_id=? AND e.operation=i.operation)))
                """, Boolean.class, step.id(), step.intentId(), attemptId, step.orderId()));
    }

    private void store(Step step, long revision, long generation, Decision decision) {
        Slot slot = decision.slot();
        boolean send = slot != null && slot.action() == Action.SEND;
        int updated = jdbc.update("""
                UPDATE saga_steps SET retry_revision=?,retry_generation=?,retry_phase=?,retry_reason=?,
                    retry_waiter=NULL,retry_in_flight=NULL,unknown_since=?,next_attempt_at=?,next_query_at=?,
                    updated_at=? WHERE step_id=?
                """, revision, generation, slot == null ? null : slot.action().name(), decision.reason().name(),
                ts(decision.unknownSince()), send ? ts(slot.dueAt()) : null,
                !send && slot != null ? ts(slot.dueAt()) : null, ts(step.now()), step.id());
        if (updated != 1) throw new IllegalStateException("Locked retry step was not updated");
    }

    private boolean finalEvidence(Step step) {
        return evidence(step, null, null) || confirmedEffect(step).isPresent();
    }

    // Only the C retry is complete. Its receipt cannot stand in for the independent O result.
    private Optional<UUID> confirmedEffect(Step step) {
        if (step.operation() != Operation.CLOSURE) return Optional.empty();
        return jdbc.query("""
                SELECT c.evidence_id FROM closure_dispatch_bindings b
                JOIN closure_evidence_bindings l USING(c_intent_id)
                JOIN verified_evidence c ON c.evidence_id=l.evidence_id
                JOIN verified_evidence o ON o.intent_id=b.o_intent_id AND o.command_id=b.o_command_id
                    AND o.command_payload_hash=b.original_payload_hash AND o.operation=b.original_operation
                    AND o.order_id=b.order_id AND o.source_service=b.destination_service
                    AND o.payment_attempt_id IS NOT DISTINCT FROM b.attempt_id
                WHERE b.c_intent_id=? AND b.c_command_id=? AND b.closure_key=? AND b.original_payload_hash=?
                  AND b.order_id=? AND c.status='EFFECT_FOUND' AND c.closure_closed_at IS NOT NULL
                  AND c.order_id=b.order_id AND c.operation=b.original_operation
                  AND c.payment_attempt_id IS NOT DISTINCT FROM b.attempt_id
                  AND c.resource_id IS NOT DISTINCT FROM b.resource_id
                  AND c.evidence_hash IS NOT NULL AND o.evidence_hash IS NOT NULL AND o.closure_id IS NULL
                  AND ((o.resource_id=b.resource_id AND o.entity_id=b.resource_id AND (
                         (o.operation='COMMIT' AND o.status='COMMITTED' AND c.closure_effect_id=o.payload->>'commitId')
                      OR (o.operation='RESERVE' AND o.status='RESERVED' AND c.closure_effect_id=b.resource_id)
                      OR (o.operation='CANCEL' AND o.status='CANCELLATION_RECORDED' AND c.closure_effect_id=b.resource_id)))
                    OR (o.operation='CAPTURE' AND o.status='SUCCEEDED' AND o.entity_id=b.attempt_id::text
                        AND o.payload->>'debitEvidence'='POSTED' AND c.closure_effect_id=o.payload->>'paymentId'
                        AND (o.resource_id IS NULL OR o.resource_id=c.closure_effect_id)))
                  AND NOT EXISTS (SELECT FROM closure_evidence_bindings other
                      JOIN verified_evidence conflicting USING(evidence_id)
                      WHERE other.c_intent_id=b.c_intent_id AND conflicting.status='EFFECT_FOUND'
                        AND conflicting.closure_effect_id IS DISTINCT FROM c.closure_effect_id)
                ORDER BY c.closure_generation DESC,c.evidence_id LIMIT 1
                """, (rs, n) -> rs.getObject(1, UUID.class), step.intentId(), step.commandId(), step.key(),
                step.hash(), step.orderId()).stream().findFirst();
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
        return evidence(step, id, expected) || confirmedEffect(step).filter(id::equals).isPresent();
    }

    private boolean evidence(Step step, UUID id, String status) {
        if (step.operation()==Operation.CLOSURE) {
            return jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM covered_order_evidence e JOIN closure_evidence_bindings l USING(evidence_id)
                    WHERE l.c_intent_id=? AND e.status='NO_EFFECT' AND (?::uuid IS NULL OR e.evidence_id=?)
                      AND (?::text IS NULL OR e.status=?))
                    """,Boolean.class,step.intentId(),id,id,status,status);
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM covered_order_evidence WHERE intent_id=? AND command_id=?
                    AND command_payload_hash=? AND evidence_hash IS NOT NULL
                    AND status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED','EFFECT_FOUND')
                    AND (?::uuid IS NULL OR evidence_id=?) AND (?::text IS NULL OR status=?))
                """, Boolean.class, step.intentId(), step.commandId(), step.hash(), id, id, status, status));
    }

    // Called only inside the caller's fenced TX. Never relax lock() for ordinary recovery.
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    boolean drainCapture(CaptureClosureCaller.Row row, SagaPersistenceRepository.LockedSaga saga,
            Owner owner, UUID receipt) {
        if (!saga.claimable() || !saga.owns(owner.token(), owner.generation())) return false;
        var step = jdbc.queryForObject("""
                SELECT st.* FROM saga_steps st JOIN closure_dispatch_bindings b ON b.c_intent_id=st.intent_id
                WHERE st.saga_id=? AND st.step_id=? AND st.intent_id=? AND st.operation='CLOSURE'
                  AND b.saga_id=st.saga_id AND b.original_operation='CAPTURE' AND b.o_intent_id=?
                  AND st.retry_branch='SUCCESS' AND st.retry_revision>=1 AND st.status NOT IN ('SUCCEEDED','FAILED')
                """, (rs,n) -> step(rs,row.order(),saga), saga.id(),row.id(),row.intent(),row.original());
        if (step.generation() > owner.generation()) return false;
        var proof = confirmedEffect(step).or(() -> jdbc.queryForList("""
                SELECT e.evidence_id FROM covered_order_evidence e
                JOIN closure_evidence_bindings l USING(evidence_id)
                JOIN closure_dispatch_bindings b USING(c_intent_id)
                JOIN saga_intents i ON i.intent_id=b.o_intent_id
                WHERE b.c_intent_id=? AND e.intent_id=i.intent_id AND e.status='NO_EFFECT'
                  AND e.closure_generation>=i.dispatch_generation AND e.closure_closed_at IS NOT NULL
                  AND NOT EXISTS (SELECT FROM verified_evidence v WHERE v.intent_id=i.intent_id
                                  AND v.status IN ('SUCCEEDED','EFFECT_FOUND'))
                """, UUID.class,step.intentId()).stream().findFirst());
        if (step.inFlight() != null) {
            boolean successor = step.generation() < owner.generation();
            if (successor ? receipt != null : !step.inFlight().equals(receipt)) return false;
            if (!jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM saga_attempts WHERE step_id=? AND attempt_id=?
                        AND slot_revision=? AND slot_generation=? AND finished_at IS NULL)
                    """, Boolean.class,step.id(),step.inFlight(),step.revision(),step.generation())) return false;
            if (proof.isPresent()) return finish(step,owner,step.inFlight(),Observation.SUCCEEDED,proof.get(),null);
            if (successor) return recoverLocked(step,owner);
            return finish(step,owner,receipt,Observation.UNKNOWN,null,null);
        }
        if (receipt != null) return false;
        if (proof.isPresent()) {
            store(step,step.revision()+1,owner.generation(),
                    new Decision(Reason.FINAL_OUTCOME,null,step.state().unknownSince()));
            return true;
        }
        return "SUCCESS".equals(saga.branch()) && step.generation()<owner.generation()
                && step.slot()!=null && recoverLocked(step,owner);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    Optional<Started> startCapture(UUID stepId, Owner owner,
            java.util.function.Predicate<SagaPersistenceRepository.LockedSaga> eligible) {
        return lock(stepId,owner).filter(step -> step.operation()==Operation.CLOSURE
                && currentSlot(step,owner) && step.waiter()==null && !step.now().isBefore(step.slot().dueAt())
                && !finalEvidence(step) && executable(step)).flatMap(step -> {
            var waiter = await(stepId,owner).orElseThrow();
            var ready = lock(stepId,owner).filter(next -> currentSlot(next,owner)
                    && next.revision()==waiter.revision() && waiter.nonce().equals(next.waiter())
                    && next.slot().equals(step.slot()) && !next.now().isBefore(waiter.dueAt())
                    && eligible.test(next.saga()) && executable(next)).orElseThrow();
            return Optional.of(start(ready,owner));
        });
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
