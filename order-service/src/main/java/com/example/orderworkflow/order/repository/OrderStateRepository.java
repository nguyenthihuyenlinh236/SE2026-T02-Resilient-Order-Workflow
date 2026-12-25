package com.example.orderworkflow.order.repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Repository;

@Repository
public class OrderStateRepository {
    private final org.springframework.jdbc.core.JdbcOperations jdbc;

    private final SagaPersistenceRepository persistence;

    private final ObjectMapper json;

    public OrderStateRepository(JdbcTemplate jdbc, SagaPersistenceRepository persistence, ObjectMapper json) {
        this.jdbc = TtlTransactionBudget.scopedJdbc(jdbc);
        this.persistence = persistence;
        this.json = json;
    }

    public int saveReservation(String orderId, UUID token, long generation, String status, boolean verified, String unknownOperation) {
        var guard = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        if (guard.isEmpty()) return 0;
        var now = guard.get().now();
        if ("COMMITTED".equals(status)
                || inventoryProof(orderId, facts(orderId).reservation(), "COMMIT", "COMMITTED").isPresent()) return 0;
        int changed = jdbc.update("UPDATE orders SET reservation_status=?,reservation_verified=?,unknown_operation=?,"
                + "updated_at=?,version=version+1 WHERE order_id=? "
                + "AND status NOT IN ('CONFIRMED','FAILED','EXPIRED') AND reservation_status<>'COMMITTED' "
                + "AND (NOT reservation_verified "
                + "OR (reservation_status=? AND reservation_verified=? AND unknown_operation IS NOT DISTINCT FROM ?) "
                + "OR (reservation_status='RESERVED' AND ?='RELEASED' AND ?))",
                status, verified, unknownOperation, now, orderId, status, verified, unknownOperation, status, verified);
        if (changed == 1) return 1;
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE order_id=? AND reservation_status=? "
                + "AND reservation_verified=? AND unknown_operation IS NOT DISTINCT FROM ?",
                Integer.class, orderId, status, verified, unknownOperation);
    }

    public int saveCapture(String orderId, UUID token, long generation, String resultOrderId, String paymentId, String status,
            boolean verified, BigDecimal amount, String currency) {
        var guard = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        if (guard.isEmpty()) return 0;
        var now = guard.get().now();
        if (!orderId.equals(resultOrderId)) return 0;
        int changed = jdbc.update("UPDATE orders SET payment_id=?,capture_status=?,capture_verified=?,captured_amount=?,"
                + "captured_currency=?,updated_at=?,version=version+1 WHERE order_id=? "
                + "AND status NOT IN ('CONFIRMED','FAILED','EXPIRED') "
                + "AND NOT EXISTS (SELECT 1 FROM payment_obligations p WHERE p.order_id=orders.order_id "
                + "AND p.current_attempt_id IS NOT NULL) "
                + "AND (NOT (capture_verified AND capture_status IN ('SUCCEEDED','FAILED')) "
                + "OR (payment_id IS NOT DISTINCT FROM ? AND capture_status=? AND capture_verified=? "
                + "AND captured_amount IS NOT DISTINCT FROM ? AND captured_currency IS NOT DISTINCT FROM ?))",
                paymentId, status, verified, amount, currency, now, orderId, paymentId, status, verified, amount, currency);
        if (changed == 1) return 1;
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE order_id=? AND payment_id IS NOT DISTINCT FROM ? "
                + "AND capture_status=? AND capture_verified=? AND captured_amount IS NOT DISTINCT FROM ? "
                + "AND captured_currency IS NOT DISTINCT FROM ?", Integer.class,
                orderId, paymentId, status, verified, amount, currency);
    }

    public int saveRefund(String orderId, UUID token, long generation, String refundId, String status, boolean verified) {
        var guard = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        if (guard.isEmpty()) return 0;
        var now = guard.get().now();
        int changed = jdbc.update("UPDATE orders SET refund_id=?,refund_status=?,refund_verified=?,"
                + "updated_at=?,version=version+1 WHERE order_id=? "
                + "AND status NOT IN ('CONFIRMED','FAILED','EXPIRED') "
                + "AND (NOT (refund_verified AND refund_status IN ('SUCCEEDED','FAILED')) "
                + "OR (refund_id IS NOT DISTINCT FROM ? AND refund_status=? AND refund_verified=?))",
                refundId, status, verified, now, orderId, refundId, status, verified);
        if (changed == 1) return 1;
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE order_id=? AND refund_id IS NOT DISTINCT FROM ? "
                + "AND refund_status=? AND refund_verified=?", Integer.class, orderId, refundId, status, verified);
    }

    public int startCompensation(String orderId, UUID token, long generation, String reasonCode) {
        var guard = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)
                && "SUCCESS".equals(s.branch()));
        if (guard.isEmpty()) return 0;
        var saga = guard.get();
        var facts = facts(orderId);
        if (!"PENDING".equals(facts.status()) || persistence.captureResolution(saga.id()).unresolved()
                || (!facts.expiry().after(saga.now()))) return 0;
        boolean authorized = switch (reasonCode) {
            case "INVENTORY_REJECTED" -> inventoryProof(orderId, facts.reservation(), "RESERVE", "REJECTED").isPresent()
                    && facts.attempt() == null;
            case "PAYMENT_FAILED" -> captureProof(orderId, facts, "FAILED")
                    .filter(p -> "NO_DEBIT".equals(p.debit()) && "false".equals(p.retryable())).isPresent();
            default -> false;
        };
        if (!authorized) return 0;
        int changed = jdbc.update("""
                UPDATE orders SET status='COMPENSATING',failure_reason_code=?,updated_at=?,version=version+1
                WHERE order_id=? AND status='PENDING'
                """, reasonCode, saga.now(), orderId);
        if (changed == 1) updateSagaBranch(saga, "COMPENSATING", "FAILURE");
        return changed;
    }

    // Called only inside durable completion. A failed post-write guard must abort the whole transaction.
    void markDurableCompensationExhausted(String orderId, UUID token, long generation, UUID stepId,
            UUID attemptId, long revision) {
        var saga = persistence.lock(orderId, stepId)
                .filter(s -> s.owns(token, generation) && "COMPENSATING".equals(s.status()))
                .orElseThrow(() -> new IllegalStateException("Lost compensation claim"));
        var order = facts(orderId);
        boolean failure = "FAILURE".equals(saga.branch()) && "COMPENSATING".equals(order.status());
        if (!failure && !("EXPIRY".equals(saga.branch()) && "EXPIRING".equals(order.status()))) {
            throw new IllegalStateException("Invalid compensation branch");
        }
        var decision = evaluateCompensation(saga, order);
        if ("CAPTURE_UNRESOLVED".equals(decision.reason()) || "REFUND_MANUAL".equals(decision.reason())
                || "REFUND_EVIDENCE_CONFLICT".equals(decision.reason())) {
            throw new IllegalStateException("Unsafe compensation evidence");
        }
        String operation = jdbc.queryForObject("""
                SELECT st.operation FROM saga_steps st JOIN saga_attempts a USING(step_id)
                JOIN saga_intents i ON i.intent_id=st.intent_id AND i.saga_id=st.saga_id
                WHERE st.saga_id=? AND st.step_id=? AND st.retry_generation=? AND st.retry_revision=?
                    AND st.retry_branch=? AND st.status='IN_PROGRESS' AND st.failure_class='TRANSIENT'
                    AND st.retry_reason='MAIN_SEND_EXHAUSTED' AND st.last_error IS NOT NULL
                    AND st.retry_phase IS NULL AND st.next_attempt_at IS NULL AND st.next_query_at IS NULL
                    AND st.retry_waiter IS NULL AND st.retry_in_flight IS NULL AND st.unknown_since IS NULL
                    AND st.attempt_count=5 AND a.sequence_no=5 AND a.kind='SEND' AND a.slot_phase='SEND'
                    AND a.attempt_id=? AND a.finished_at IS NOT NULL AND a.slot_generation=st.retry_generation
                    AND a.slot_revision=? AND a.outcome='TRANSIENT_RESEND_ELIGIBLE'
                    AND ((st.operation='REFUND' AND i.payment_attempt_id=? AND i.request_payload->>'paymentId'=?
                            AND i.idempotency_key='payment:refund:'||?||':'||?||':v1')
                        OR (st.operation='RELEASE' AND i.request_payload->>'reservationId'=?
                            AND i.idempotency_key='inventory:release:'||?||':'||?||':v1'))
                """, String.class, saga.id(), stepId, generation, revision + 1, saga.branch(), attemptId, revision,
                order.successfulAttempt(), order.paymentId(), orderId, order.paymentId(),
                order.reservation(), orderId, order.reservation());
        if ("RELEASE".equals(operation) && (!"RESERVED".equals(order.reservationStatus())
                || inventoryProof(orderId, order.reservation(), "RESERVE", "RESERVED").isEmpty()
                || inventoryProof(orderId, order.reservation(), "RESERVE", "REJECTED").isPresent()
                || inventoryProof(orderId, order.reservation(), "COMMIT", "COMMITTED").isPresent()
                || unresolvedCommit(saga.id()) || unresolvedDispatch(saga.id(), "COMMIT").isPresent())) {
            throw new IllegalStateException("Unsafe Release exhaustion");
        }
        if (failure) requireOne(jdbc.update("""
                UPDATE orders SET status='COMPENSATION_FAILED',updated_at=?,version=version+1
                WHERE order_id=? AND status='COMPENSATING' AND version=?
                """, saga.now(), orderId, order.version()));
        updateSagaBranch(saga, "COMPENSATION_FAILED", saga.branch());
    }

    public int markCompensationFailed(String orderId, UUID token, long generation) {
        return compensationPhase(orderId, token, generation, false);
    }

    public int retryCompensation(String orderId, UUID token, long generation) {
        return compensationPhase(orderId, token, generation, true);
    }

    private int compensationPhase(String orderId, UUID token, long generation, boolean retry) {
        String previous = retry ? "COMPENSATION_FAILED" : "COMPENSATING";
        String next = retry ? "COMPENSATING" : "COMPENSATION_FAILED";
        var lock = persistence.lock(orderId).filter(s -> s.owns(token, generation) && previous.equals(s.status()));
        if (lock.isEmpty()) return 0;
        var saga = lock.get();
        var facts = facts(orderId);
        boolean lateRefund = "LATE_REFUND".equals(saga.branch()) && "EXPIRED".equals(facts.status());
        if ((!lateRefund && !("FAILURE".equals(saga.branch()) && previous.equals(facts.status())
                || "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(facts.status())))
                || persistence.captureResolution(saga.id()).unresolved()) return 0;
        boolean due = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_steps st WHERE st.saga_id=? AND st.operation IN ('RELEASE','REFUND')
                    AND (NOT ? OR st.operation='REFUND')
                    AND st.status='IN_PROGRESS' AND st.failure_class='TRANSIENT' AND st.attempt_count>=5
                    AND st.last_error IS NOT NULL AND st.next_attempt_at IS NOT NULL
                    AND (NOT ? OR st.next_attempt_at<=?))
                """, Boolean.class, saga.id(), lateRefund, retry, saga.now()));
        if (!due) return 0;
        if ("FAILURE".equals(saga.branch())) requireOne(jdbc.update("""
                UPDATE orders SET status=?,updated_at=?,version=version+1 WHERE order_id=? AND status=?
                """, next, saga.now(), orderId, previous));
        updateSagaBranch(saga, next, saga.branch());
        return 1;
    }

    public SagaPersistenceRepository.Claim claimExpired(String orderId, UUID token, Long generation, Duration lease) {
        var locked = persistence.lock(orderId);
        if (locked.isEmpty()) return null;
        var saga = locked.get();
        var facts = facts(orderId);
        var capture = persistence.captureResolution(saga.id());
        if (!saga.claimable() || !"SUCCESS".equals(saga.branch()) || !"PENDING".equals(facts.status())
                || facts.expiry().after(saga.now()) || capture == SagaPersistenceRepository.CaptureResolution.UNKNOWN) return null;
        boolean occupied = saga.claim().token() != null && saga.claim().leaseUntil().isAfter(saga.now().toInstant());
        boolean allowed = generation == null ? token == null && !occupied : saga.owns(token, generation);
        if (!allowed) return null;
        requireOne(jdbc.update("""
                UPDATE orders SET status='EXPIRING',updated_at=?,version=version+1 WHERE order_id=? AND status='PENDING'
                """, saga.now(), orderId));
        var winner = persistence.replaceClaim(saga, UUID.randomUUID(), lease);
        updateSagaBranch(saga, capture.unresolved() ? "RECONCILING" : "COMPENSATING", "EXPIRY");
        return winner;
    }

    public int takeOverExpired(String orderId, UUID oldToken, long observedGeneration, UUID newToken, Duration lease) {
        return takeOverExpiredWithAuthority(orderId, oldToken, observedGeneration, newToken, lease) == null ? 0 : 1;
    }

    public SagaPersistenceRepository.Claim takeOverExpiredWithAuthority(
            String orderId, UUID oldToken, long observedGeneration, UUID newToken, Duration lease) {
        var locked = persistence.lock(orderId);
        if (locked.isEmpty()) return null;
        var saga = locked.get();
        if (!saga.claimable() || !"EXPIRY".equals(saga.branch()) || oldToken == null
                || saga.claim().generation() != observedGeneration || !oldToken.equals(saga.claim().token())
                || saga.claim().leaseUntil().isAfter(saga.now().toInstant())
                || status(orderId).filter("EXPIRING"::equals).isEmpty()) return null;
        return persistence.replaceClaim(saga, newToken, lease);
    }

    public Optional<String> status(String orderId) {
        return jdbc.query("SELECT status FROM orders WHERE order_id=?", (rs, n) -> rs.getString(1), orderId)
                .stream().findFirst();
    }

    public record ExpiryCandidate(OffsetDateTime expireAt, String orderId) { }

    public List<String> findPendingExpired(int limit) {
        return findPendingExpired(limit, null).stream().map(ExpiryCandidate::orderId).toList();
    }

    public List<ExpiryCandidate> findPendingExpired(int limit, ExpiryCandidate after) {
        String sql = """
                SELECT expire_at,order_id FROM orders
                WHERE status='PENDING' AND expire_at<=(SELECT clock_timestamp())
                """;
        String orderAndLimit = " ORDER BY expire_at,order_id LIMIT ?";
        if (after == null) {
            return jdbc.query(sql + orderAndLimit, this::expiryCandidate, limit);
        }
        return jdbc.query(sql + " AND (expire_at,order_id) > (?,?)" + orderAndLimit,
                this::expiryCandidate, after.expireAt(), after.orderId(), limit);
    }

    public OffsetDateTime expirySweepCutoff() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
    }

    public List<ExpiryCandidate> findPendingExpired(int limit, ExpiryCandidate after, OffsetDateTime cutoff) {
        String sql = """
                SELECT expire_at,order_id FROM orders
                WHERE status='PENDING' AND expire_at<=LEAST(?, (SELECT clock_timestamp()))
                """;
        String orderAndLimit = " ORDER BY expire_at,order_id LIMIT ?";
        if (after == null) return jdbc.query(sql + orderAndLimit, this::expiryCandidate, cutoff, limit);
        return jdbc.query(sql + " AND (expire_at,order_id) > (?,?)" + orderAndLimit,
                this::expiryCandidate, cutoff, after.expireAt(), after.orderId(), limit);
    }

    public record ExpiringCursor(OffsetDateTime leaseUntil, String orderId) { }

    public record ExpiringCandidate(ExpiringCursor cursor, UUID token, long generation) { }

    public List<ExpiringCandidate> findExpiringCandidates(int limit, ExpiringCursor after, OffsetDateTime cutoff) {
        String sql = """
                SELECT s.lease_until,o.order_id,s.claim_token,s.generation
                FROM orders o JOIN sagas s USING(order_id)
                WHERE o.status='EXPIRING' AND s.branch='EXPIRY'
                  AND s.status NOT IN ('COMPENSATION_FAILED','COMPLETED')
                  AND s.claim_token IS NOT NULL AND s.lease_until<=LEAST(?, (SELECT clock_timestamp()))
                """;
        String orderAndLimit = " ORDER BY s.lease_until,o.order_id LIMIT ?";
        if (after == null) return jdbc.query(sql + orderAndLimit, this::expiringCandidate, cutoff, limit);
        return jdbc.query(sql + " AND (s.lease_until,o.order_id) > (?,?)" + orderAndLimit,
                this::expiringCandidate, cutoff, after.leaseUntil(), after.orderId(), limit);
    }

    private ExpiringCandidate expiringCandidate(ResultSet row, int rowNumber) throws SQLException {
        return new ExpiringCandidate(new ExpiringCursor(row.getObject("lease_until", OffsetDateTime.class),
                row.getString("order_id")), row.getObject("claim_token", UUID.class), row.getLong("generation"));
    }

    private ExpiryCandidate expiryCandidate(ResultSet row, int rowNumber) throws SQLException {
        return new ExpiryCandidate(row.getObject("expire_at", OffsetDateTime.class), row.getString("order_id"));
    }

    public List<String> findExpiredClaims(int limit) {
        return jdbc.query("SELECT o.order_id FROM orders o JOIN sagas s USING(order_id) "
                + "WHERE o.status='EXPIRING' AND s.branch='EXPIRY' AND s.lease_until<=clock_timestamp() "
                + "ORDER BY s.lease_until,o.order_id LIMIT ?", (rs, n) -> rs.getString(1), limit);
    }

    private void updateSagaBranch(SagaPersistenceRepository.LockedSaga saga, String status, String branch) {
        requireOne(jdbc.update("""
                UPDATE sagas SET status=?,branch=?,forward_dispatch_open=false,updated_at=?,version=version+1
                WHERE saga_id=? AND status<>'COMPLETED'
                """, status, branch, saga.now(), saga.id()));
    }

    private static void requireOne(int rows) {
        if (rows != 1) throw new IllegalStateException("Locked transition did not affect exactly one row");
    }

    private record Facts(String orderId, String status, Timestamp expiry, String reservation,
            String reservationStatus, String legacyCapture,
            String legacyRefund, BigDecimal amount, String currency, UUID attempt, UUID successfulAttempt,
            String attemptStatus, String paymentId, String failureReason, String correlationId, long version) { }

    private Facts facts(String orderId) {
        return jdbc.queryForObject("""
                SELECT o.*, p.current_attempt_id,p.successful_attempt_id,a.status attempt_status,a.payment_id canonical_payment
                FROM orders o LEFT JOIN payment_obligations p USING(order_id)
                LEFT JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                WHERE o.order_id=?
                """, (rs, n) -> new Facts(orderId, rs.getString("status"), rs.getTimestamp("expire_at"),
                rs.getString("reservation_id"), rs.getString("reservation_status"), rs.getString("capture_status"), rs.getString("refund_status"),
                rs.getBigDecimal("total_amount"), rs.getString("currency"), rs.getObject("current_attempt_id", UUID.class),
                rs.getObject("successful_attempt_id", UUID.class), rs.getString("attempt_status"),
                rs.getString("canonical_payment"), rs.getString("failure_reason_code"),
                rs.getString("correlation_id"), rs.getLong("version")), orderId);
    }

    private record Proof(UUID command, String debit, String retryable, String commitId, UUID evidenceId) { }

    private Optional<Proof> inventoryProof(String orderId, String resource, String operation, String status) {
        return inventoryProof(orderId, resource, operation, status, null);
    }

    private Optional<Proof> inventoryProof(String orderId, String resource, String operation, String status,
            String excludedCommitId) {
        return jdbc.query("""
                SELECT e.command_id,e.payload->>'commitId',e.evidence_id FROM verified_evidence e
                JOIN saga_intents i ON i.intent_id=e.intent_id JOIN sagas s ON s.saga_id=i.saga_id
                WHERE e.order_id=? AND s.order_id=e.order_id AND e.source_service='inventory-service'
                  AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                  AND e.evidence_hash IS NOT NULL AND e.operation=i.operation
                  AND e.resource_id=? AND e.entity_id=? AND e.operation=? AND e.status=?
                  AND (e.operation NOT IN ('RESERVE','COMMIT','UNDO_COMMIT') OR i.request_payload->>'reservationId'=e.resource_id)
                  AND (e.operation NOT IN ('COMMIT','UNDO_COMMIT') OR (e.payload->>'commitId' IS NOT NULL
                    AND (e.operation='COMMIT' OR i.request_payload->>'commitId'=e.payload->>'commitId')))
                  AND (e.operation<>'CANCEL' OR e.payload->>'reservationStatus' IN ('RELEASED','REJECTED','NOT_CREATED'))
                  AND (?::text IS NULL OR e.payload->>'commitId'<>?)
                ORDER BY e.verified_at DESC,e.evidence_id LIMIT 1
                """, (rs, n) -> new Proof(rs.getObject(1, UUID.class), null, null, rs.getString(2), rs.getObject(3, UUID.class)),
                orderId, resource, resource, operation, status, excludedCommitId, excludedCommitId).stream().findFirst();
    }

    // Used after the canonical lock and clock by both SEND authorization and a new Gate decision.
    // Called only under the canonical aggregate lock. A projection alone cannot authorize money movement.
    boolean refundAuthority(SagaPersistenceRepository.LockedSaga saga, String orderId, UUID intent,
            UUID attempt, JsonNode payload) {
        var order = facts(orderId);
        if (attempt == null || !attempt.equals(order.attempt()) || !attempt.equals(order.successfulAttempt())
                || order.paymentId() == null || captureProof(orderId, order, "SUCCEEDED", true).isEmpty()) return false;
        var command = jdbc.queryForList("""
                SELECT i.command_id FROM saga_intents i JOIN payment_obligations p ON p.order_id=?
                JOIN orders o ON o.order_id=p.order_id AND p.owner_principal_id=o.owner_principal_id
                WHERE i.intent_id=? AND i.saga_id=? AND i.operation='REFUND' AND i.payment_attempt_id=?
                  AND NOT EXISTS (SELECT FROM verified_evidence e WHERE e.order_id=o.order_id
                    AND ((e.operation='REFUND' AND e.status IN ('SUCCEEDED','FAILED'))
                      OR (e.operation='CAPTURE' AND e.payment_attempt_id=p.successful_attempt_id
                          AND e.status IN ('FAILED','NO_EFFECT'))))
                """, UUID.class, orderId, intent, saga.id(), attempt);
        if (command.size()!=1) return false;
        var expected = refundPayload(orderId, order.paymentId(), saga.branch(), intent, command.get(0));
        return expected.equals(payload) && persistence.hasOpenCompensationBinding(saga, orderId, command.get(0),
                "payment:refund:" + orderId + ":" + order.paymentId() + ":v1", CanonicalJson.sha256(expected));
    }

    boolean committedRefundSend(UUID intent, long generation) {
        return jdbc.queryForObject("""
                SELECT count(*)=1 FROM saga_intents i JOIN saga_steps st USING(intent_id)
                JOIN saga_attempts a USING(step_id)
                WHERE i.intent_id=? AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation=?
                  AND st.saga_generation=i.dispatch_generation AND a.kind='SEND'
                  AND a.sequence_no=st.attempt_count AND a.started_at=i.dispatch_authorized_at
                  AND NOT EXISTS (SELECT FROM saga_attempts newer WHERE newer.step_id=st.step_id
                        AND newer.kind='SEND' AND newer.sequence_no>a.sequence_no)
                  AND (a.slot_generation=i.dispatch_generation OR (a.slot_generation IS NULL
                      AND a.slot_revision IS NULL AND EXISTS (SELECT FROM saga_audit u
                        WHERE u.saga_id=i.saga_id AND u.action='SEND_AUTHORIZED'
                          AND u.new_state->>'intentId'=i.intent_id::text
                          AND u.new_state->>'sendAttemptId'=a.attempt_id::text
                          AND u.new_state->>'generation'=i.dispatch_generation::text)))
                """, Boolean.class, intent, generation);
    }

    boolean permitsDispatch(String orderId, SagaPersistenceRepository.LockedSaga saga,
            String operation, UUID intentId, UUID attemptId, JsonNode payload) {
        var order = facts(orderId);
        var capture = persistence.captureResolution(saga.id());
        if (List.of("RESERVE", "CAPTURE", "COMMIT").contains(operation)) {
            boolean open = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM orders o JOIN sagas s USING(order_id)
                        WHERE o.order_id=? AND s.forward_dispatch_open
                          AND o.owner_principal_id IS NOT NULL AND o.consent_status='VERIFIED')
                    """, Boolean.class, orderId));
            if (!open || !"SUCCESS".equals(saga.branch()) || !"PENDING".equals(order.status())
                    || !order.expiry().after(saga.now()) || !orderId.equals(payload.path("orderId").asText())) return false;
            if (List.of("RESERVE", "COMMIT").contains(operation)
                    && !order.reservation().equals(payload.path("reservationId").asText())) return false;
            return switch (operation) {
                case "RESERVE" -> true;
                case "CAPTURE" -> attemptId != null && attemptId.equals(order.attempt())
                        && order.successfulAttempt() == null
                        && inventoryProof(orderId, order.reservation(), "RESERVE", "RESERVED").isPresent()
                        && captureIntentMatches(orderId, intentId, attemptId, payload);
                case "COMMIT" -> order.attempt() != null && order.attempt().equals(order.successfulAttempt())
                        && captureProof(orderId, order, "SUCCEEDED").isPresent()
                        && inventoryProof(orderId, order.reservation(), "RESERVE", "RESERVED").isPresent();
                default -> false;
            };
        }
        boolean compensation = "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(order.status())
                || "FAILURE".equals(saga.branch()) && "COMPENSATING".equals(order.status());
        if ("CLOSURE".equals(operation)) {
            boolean technical = "SUCCESS".equals(saga.branch()) && "PENDING".equals(order.status())
                    && !order.expiry().after(saga.now()) && capture == SagaPersistenceRepository.CaptureResolution.UNKNOWN
                    && "CAPTURE".equals(payload.path("operation").asText()) && order.attempt() != null
                    && order.attempt().toString().equals(payload.path("attemptId").asText());
            return (compensation || technical) && closureTargetMatches(order, payload)
                    && jdbc.queryForObject("""
                          SELECT EXISTS(SELECT FROM closure_dispatch_bindings
                            WHERE saga_id=? AND c_intent_id=? AND o_intent_id::text=?)
                          """, Boolean.class, saga.id(), intentId, payload.path("intentId").asText());
        }
        boolean lateRefund = "LATE_REFUND".equals(saga.branch()) && "EXPIRED".equals(order.status())
                && "REFUND".equals(operation);
        if ((!compensation && !lateRefund) || capture.unresolved()
                || !orderId.equals(payload.path("orderId").asText())) return false;
        var commit = inventoryProof(orderId, order.reservation(), "COMMIT", "COMMITTED");
        return switch (operation) {
            case "CANCEL" -> commit.isEmpty() && !"COMMITTED".equals(order.reservationStatus())
                    && !unresolvedCommit(saga.id());
            case "RELEASE" -> commit.isEmpty() && !"COMMITTED".equals(order.reservationStatus())
                    && order.reservation().equals(payload.path("reservationId").asText())
                    && !unresolvedCommit(saga.id());
            case "UNDO_COMMIT" -> order.reservation().equals(payload.path("reservationId").asText())
                    && commit.filter(proof -> proof.commitId().equals(payload.path("commitId").asText())).isPresent();
            case "REFUND" -> refundAuthority(saga, orderId, intentId, attemptId, payload);
            default -> false;
        };
    }

    private boolean unresolvedCommit(UUID sagaId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_intents i WHERE i.saga_id=? AND i.operation='COMMIT'
                  AND (i.status='LEGACY_UNVERIFIED' OR i.dispatch_authorized_at IS NOT NULL)
                  AND NOT EXISTS (SELECT 1 FROM covered_order_evidence e JOIN sagas s ON s.saga_id=i.saga_id
                    JOIN orders o ON o.order_id=s.order_id WHERE e.intent_id=i.intent_id
                      AND e.order_id=o.order_id AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                      AND e.operation='COMMIT' AND e.source_service='inventory-service'
                      AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id
                      AND e.evidence_hash IS NOT NULL AND e.status='NO_EFFECT'
                      AND e.closure_closed_at IS NOT NULL AND e.closure_generation>=i.dispatch_generation))
                """, Boolean.class, sagaId));
    }

    private boolean captureIntentMatches(String orderId, UUID intentId, UUID attemptId,
            JsonNode payload) {
        var amount = payload.path("amount");
        if (!amount.isTextual() || !amount.asText().matches("[0-9]+(\\.[0-9]+)?")) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM orders o JOIN payment_obligations p USING(order_id)
                    JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                    WHERE o.order_id=? AND a.intent_id=? AND a.attempt_id=? AND a.status='NOT_STARTED'
                      AND a.attempt_id::text=? AND a.obligation_id::text=? AND a.amount=o.total_amount AND a.amount=?
                      AND a.currency=o.currency AND a.currency=? AND o.owner_principal_id=?)
                """, Boolean.class, orderId, intentId, attemptId, payload.path("attemptId").asText(),
                payload.path("obligationId").asText(), new BigDecimal(amount.asText()),
                payload.path("currency").asText(), payload.path("ownerPrincipalId").asText()));
    }

    private boolean closureTargetMatches(Facts order, JsonNode payload) {
        if (!order.orderId().equals(payload.path("orderId").asText())) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_intents i JOIN sagas s USING(saga_id)
                    JOIN orders o USING(order_id)
                    LEFT JOIN payment_attempts a ON a.intent_id=i.intent_id
                    LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.order_id=o.order_id
                    WHERE o.order_id=? AND i.intent_id::text=? AND i.operation=?
                      AND i.command_id::text=? AND i.payload_hash=? AND i.dispatch_generation IS NOT NULL
                      AND i.status='DISPATCH_AUTHORIZED'
                      AND (i.operation='CAPTURE' AND a.attempt_id::text=? AND p.obligation_id::text=?
                           AND o.owner_principal_id=? AND ?='' AND o.consent_status='VERIFIED'
                        OR i.operation IN ('RESERVE','COMMIT') AND o.reservation_id=?
                        OR i.operation='CANCEL' AND o.order_id=?))
                """, Boolean.class, order.orderId(), payload.path("intentId").asText(),
                payload.path("operation").asText(), payload.path("commandId").asText(),
                payload.path("payloadHash").asText(), payload.path("attemptId").asText(),
                payload.path("obligationId").asText(), payload.path("ownerPrincipalId").asText(),
                payload.path("resourceId").asText(""), payload.path("resourceId").asText(),
                payload.path("resourceId").asText()));
    }

    private record CaptureSafety(boolean safe, boolean posted, IntentIdentity unresolved) { }

    private CaptureSafety captureSafety(SagaPersistenceRepository.LockedSaga saga, Facts order) {
        String orderId = order.orderId();
        var capture = persistence.captureResolution(saga.id());
        boolean posted = order.attempt() != null && order.attempt().equals(order.successfulAttempt())
                && order.paymentId() != null && captureProof(orderId, order, "SUCCEEDED", true).isPresent();
        boolean noDebit = order.successfulAttempt() == null && !"SUCCEEDED".equals(order.legacyCapture())
                && (capture == SagaPersistenceRepository.CaptureResolution.NO_EFFECT
                    || captureProof(orderId, order, "FAILED", true).filter(p -> "NO_DEBIT".equals(p.debit())).isPresent()
                    || "NOT_STARTED".equals(order.legacyCapture())
                        && (order.attempt() == null || "NOT_STARTED".equals(order.attemptStatus())));
        var captureDispatch = unresolvedDispatch(saga.id(), "CAPTURE");
        boolean safe = !capture.unresolved() && !hasOtherCaptureSuccess(order)
                && !conflictingCaptureEvidence(orderId, order.attempt())
                && (posted || noDebit) && captureDispatch.isEmpty();
        return new CaptureSafety(safe, posted, captureDispatch.orElse(null));
    }

    private record InventoryBinding(UUID obligation, String status, boolean verified, String unknownOperation,
            String result, String commitId, Intent intent) { }

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public boolean applyInventoryCompensation(String orderId, UUID token, long generation, UUID evidenceId,
            Duration lockTimeout) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Inventory compensation requires its own Order transaction");
        }
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeout.toMillis() + "ms");
        // This lookup conveys no authority. Recheck the binding under the canonical locks including the step.
        var steps = jdbc.queryForList("""
                SELECT st.step_id FROM verified_evidence e JOIN saga_steps st ON st.intent_id=e.intent_id
                WHERE e.order_id=? AND e.evidence_id=? AND e.operation IN ('CANCEL','RELEASE','UNDO_COMMIT')
                """, UUID.class, orderId, evidenceId);
        if (steps.size() != 1) return false;
        var stepId = steps.get(0);
        var locked = persistence.lock(orderId, stepId)
                .filter(s -> s.claimable() && s.owns(token, generation));
        if (locked.isEmpty()) return false;
        var saga = locked.get();
        var order = facts(orderId);
        if (!compensationEvidenceBranch(saga, order)) return false;
        if (!captureSafety(saga, order).safe() || unresolvedDispatch(saga.id(), "COMMIT").isPresent()) return false;

        var binding = inventoryBinding(saga, order, stepId, evidenceId);
        if (binding.isEmpty()) return false;
        var b = binding.get();
        boolean restoring = "COMPENSATION_FAILED".equals(saga.status());
        Optional<ExhaustedSend> exhausted = restoring ? exhaustedSend(saga, stepId, "RELEASE") : Optional.empty();
        if (restoring && (exhausted.isEmpty() || unresolvedDispatch(saga.id(), null,
                exhausted.get().intent(), evidenceId).isPresent())) return false;
        if (!inventoryOutcomeMatches(saga, order, b, evidenceId)) return false;
        boolean exact = b.verified() && order.reservationStatus().equals(b.result());
        if ("CLOSED".equals(b.status())) return exact;
        if (!"OPEN".equals(b.status()) || !exact && !compatibleProjection(order, b)) return false;

        // A verified Undo projection may already exist. Only close its own checklist entry.
        if (!persistence.closeObligation(orderId, token, generation, b.obligation(), evidenceId)) return false;
        if (!exact) {
            requireOne(jdbc.update("""
                    UPDATE orders SET reservation_status=?,reservation_verified=true,unknown_operation=NULL,
                        updated_at=?,version=version+1 WHERE order_id=? AND version=?
                    """, b.result(), saga.now(), orderId, order.version()));
        }
        exhausted.ifPresent(prior -> restoreAfterExhaustion(saga, order, prior, b.obligation(), evidenceId));
        return true;
    }

    public record ExhaustionCursor(UUID sagaId, UUID stepId, UUID evidenceId) { }

    public record ExhaustionCandidate(ExhaustionCursor cursor, String orderId, String branch, long generation) { }

    /** Discovery returns proof identifiers and an observed generation, never a claim token. */
    @Transactional(readOnly = true, timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public List<ExhaustionCandidate> scanExhaustionRecovery(ExhaustionCursor after, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid exhaustion recovery scan limit");
        return jdbc.query("""
                SELECT s.saga_id,st.step_id,e.evidence_id,o.order_id,s.branch,s.generation
                FROM sagas s JOIN orders o USING(order_id)
                JOIN saga_steps st ON st.saga_id=s.saga_id
                JOIN saga_intents i ON i.intent_id=st.intent_id AND i.saga_id=s.saga_id
                  AND i.operation=st.operation AND i.command_id=st.command_id
                  AND i.idempotency_key=st.idempotency_key AND i.payload_hash=st.payload_hash
                  AND i.request_payload=st.request_payload AND i.hash_schema_version='canonical-v1'
                  AND st.hash_schema_version=i.hash_schema_version
                JOIN saga_attempts a ON a.step_id=st.step_id AND a.kind='SEND' AND a.sequence_no=5
                  AND a.slot_phase='SEND' AND a.slot_revision=st.retry_revision-1
                  AND a.slot_generation=st.retry_generation AND a.started_at=i.dispatch_authorized_at
                  AND a.slot_due_at<=a.started_at AND a.finished_at IS NOT NULL
                  AND a.outcome='TRANSIENT_RESEND_ELIGIBLE' AND a.error_code=st.last_error
                  AND a.retry_evidence_id IS NULL
                JOIN verified_evidence e ON e.intent_id=i.intent_id AND e.order_id=o.order_id
                  AND e.operation=i.operation AND e.command_id=i.command_id
                  AND e.command_payload_hash=i.payload_hash AND e.hash_schema_version=i.hash_schema_version
                  AND e.evidence_hash IS NOT NULL
                JOIN saga_obligations b ON b.saga_id=s.saga_id AND b.order_id=o.order_id
                  AND b.status='CLOSED' AND b.owner_service=e.source_service AND b.related_entity_id=e.resource_id
                WHERE s.status='COMPENSATION_FAILED' AND o.terminal_at IS NULL
                  AND (s.branch='FAILURE' AND o.status='COMPENSATION_FAILED'
                       OR s.branch='EXPIRY' AND o.status='EXPIRING')
                  AND st.retry_branch=s.branch AND st.retry_reason='MAIN_SEND_EXHAUSTED'
                  AND st.status='IN_PROGRESS' AND st.failure_class='TRANSIENT'
                  AND st.last_error='TRANSIENT_RESEND_ELIGIBLE' AND st.attempt_count=5
                  AND st.retry_phase IS NULL AND st.retry_waiter IS NULL AND st.retry_in_flight IS NULL
                  AND st.next_attempt_at IS NULL AND st.next_query_at IS NULL AND st.unknown_since IS NULL
                  AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation=st.retry_generation
                  AND st.saga_generation=st.retry_generation AND st.retry_generation<=s.generation
                  AND (SELECT count(*) FROM saga_attempts prior WHERE prior.step_id=st.step_id
                       AND prior.kind='SEND' AND prior.slot_phase='SEND' AND prior.sequence_no BETWEEN 1 AND 4
                       AND prior.finished_at IS NOT NULL AND prior.slot_revision<a.slot_revision)=4
                  AND (i.operation='RELEASE' AND b.type='INVENTORY_RELEASE' AND e.source_service='inventory-service'
                         AND e.status='RELEASED' AND e.resource_id=o.reservation_id AND e.entity_id=e.resource_id
                         AND i.request_payload->>'reservationId'=e.resource_id
                         AND i.idempotency_key='inventory:release:'||o.order_id||':'||e.resource_id||':v1'
                       OR i.operation='REFUND' AND b.type='PAYMENT_REFUND' AND e.source_service='payment-service'
                         AND e.status='SUCCEEDED' AND e.payment_attempt_id=i.payment_attempt_id
                         AND i.request_payload->>'paymentId'=e.resource_id AND e.payload->>'refundId'=e.entity_id
                         AND e.payload->>'paymentId'=e.resource_id
                         AND i.idempotency_key='payment:refund:'||o.order_id||':'||e.resource_id||':v1')
                  AND (?::uuid IS NULL OR (s.saga_id,st.step_id,e.evidence_id)>(?::uuid,?::uuid,?::uuid))
                ORDER BY s.saga_id,st.step_id,e.evidence_id LIMIT ?
                """, (rs, row) -> new ExhaustionCandidate(new ExhaustionCursor(rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)), rs.getString(4), rs.getString(5),
                rs.getLong(6)), after == null ? null : after.sagaId(), after == null ? null : after.sagaId(),
                after == null ? null : after.stepId(), after == null ? null : after.evidenceId(), limit);
    }

    /** Prepare a claim without touching dispatch state. The caller must commit before reevaluation. */
    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Optional<SagaPersistenceRepository.Claim> prepareExhaustionRecovery(ExhaustionCandidate candidate,
            UUID token, long generation, Duration lease, Duration lockTimeout) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Exhaustion claim preparation requires its own Order transaction");
        }
        if (lease.toMillis() < 1 || lockTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("Lease and lock timeout must be positive");
        }
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeout.toMillis() + "ms");
        var cursor = candidate.cursor();
        var locked = persistence.lock(candidate.orderId(), cursor.stepId());
        if (locked.isEmpty()) return Optional.empty();
        var saga = locked.get();
        if (!saga.id().equals(cursor.sagaId()) || !saga.branch().equals(candidate.branch())
                || !"COMPENSATION_FAILED".equals(saga.status())
                || saga.claim().generation() != candidate.generation()) return Optional.empty();
        boolean current = token != null && saga.owns(token, generation);
        if (!current && (token != null || saga.claim().token() != null
                && saga.claim().leaseUntil().isAfter(saga.now().toInstant()))) return Optional.empty();
        var order = facts(candidate.orderId());
        if (!compensationEvidenceBranch(saga, order)) return Optional.empty();

        var holds = jdbc.query("""
                SELECT st.step_id,st.operation FROM saga_steps st JOIN verified_evidence e USING(intent_id)
                WHERE st.step_id=? AND e.evidence_id=? AND e.order_id=? AND e.operation=st.operation
                    AND (st.operation='RELEASE' AND e.status='RELEASED'
                         OR st.operation='REFUND' AND e.status='SUCCEEDED')
                """, (rs, row) -> new ExhaustionHold(rs.getObject(1, UUID.class), rs.getString(2)),
                cursor.stepId(), cursor.evidenceId(), candidate.orderId());
        if (holds.size() != 1) return Optional.empty();
        var hold = holds.get(0);
        var send = exhaustedSend(saga, hold.step(), hold.operation());
        if (send.isEmpty() || exhaustionSuccess(order, hold)
                .filter(proof -> cursor.evidenceId().equals(proof.evidenceId())).isEmpty()
                || closedExhaustionObligation(saga, order, hold, send.get(), cursor.evidenceId()).isEmpty()
                || !canRestoreAfterExhaustion(saga, order, hold.step())) return Optional.empty();
        return Optional.of(current ? saga.claim() : persistence.replaceClaim(saga, UUID.randomUUID(), lease));
    }

    /** Recheck an already-applied exhaustion proof without replaying Evidence application. */
    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public boolean reevaluateExhaustedCompensation(String orderId, UUID token, long generation, UUID evidenceId,
            Duration lockTimeout) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Exhaustion reevaluation requires its own Order transaction");
        }
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeout.toMillis() + "ms");
        // The lookup identifies the step to lock. Authority and proof are checked under the aggregate lock.
        var holds = jdbc.query("""
                SELECT st.step_id,st.operation
                FROM verified_evidence e JOIN saga_steps st ON st.intent_id=e.intent_id AND st.operation=e.operation
                WHERE e.order_id=? AND e.evidence_id=?
                    AND (e.operation='RELEASE' AND e.status='RELEASED' OR e.operation='REFUND' AND e.status='SUCCEEDED')
                """, (rs, row) -> new ExhaustionHold(rs.getObject(1, UUID.class), rs.getString(2)),
                orderId, evidenceId);
        if (holds.size() != 1) return false;
        var hold = holds.get(0);
        var locked = persistence.lock(orderId, hold.step())
                .filter(s -> "COMPENSATION_FAILED".equals(s.status()) && s.owns(token, generation));
        if (locked.isEmpty()) return false;
        var saga = locked.get();
        var order = facts(orderId);
        if (!compensationEvidenceBranch(saga, order)) return false;

        var send = exhaustedSend(saga, hold.step(), hold.operation());
        if (send.isEmpty()) return false;
        if (exhaustionSuccess(order, hold).filter(proof -> evidenceId.equals(proof.evidenceId())).isEmpty()) return false;
        var obligation = closedExhaustionObligation(saga, order, hold, send.get(), evidenceId);
        return obligation.isPresent() && restoreAfterExhaustion(saga, order, send.get(), obligation.get(), evidenceId);
    }

    private boolean compensationEvidenceBranch(SagaPersistenceRepository.LockedSaga saga, Facts order) {
        String failureStatus = "COMPENSATION_FAILED".equals(saga.status()) ? "COMPENSATION_FAILED" : "COMPENSATING";
        return "FAILURE".equals(saga.branch()) && failureStatus.equals(order.status())
                || "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(order.status());
    }

    private record ExhaustedSend(UUID step, UUID intent, UUID attempt) { }

    private Optional<ExhaustedSend> exhaustedSend(SagaPersistenceRepository.LockedSaga saga, UUID step, String operation) {
        return jdbc.query("""
                SELECT st.step_id,i.intent_id,a.attempt_id
                FROM saga_steps st JOIN saga_intents i USING(intent_id) JOIN saga_attempts a USING(step_id)
                WHERE st.saga_id=? AND st.step_id=? AND st.operation=? AND st.retry_branch=?
                  AND i.saga_id=st.saga_id AND i.operation=st.operation
                  AND i.command_id=st.command_id AND i.idempotency_key=st.idempotency_key
                  AND i.payload_hash=st.payload_hash AND i.request_payload=st.request_payload
                  AND i.hash_schema_version='canonical-v1' AND st.hash_schema_version=i.hash_schema_version
                  AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation=st.retry_generation
                  AND st.saga_generation=st.retry_generation AND st.retry_generation<=?
                  AND st.status='IN_PROGRESS' AND st.failure_class='TRANSIENT' AND st.attempt_count=5
                  AND st.retry_reason='MAIN_SEND_EXHAUSTED' AND st.last_error='TRANSIENT_RESEND_ELIGIBLE'
                  AND st.retry_phase IS NULL AND st.retry_waiter IS NULL AND st.retry_in_flight IS NULL
                  AND st.next_attempt_at IS NULL AND st.next_query_at IS NULL AND st.unknown_since IS NULL
                  AND a.kind='SEND' AND a.sequence_no=5 AND a.slot_phase='SEND'
                  AND a.slot_revision=st.retry_revision-1 AND a.slot_generation=st.retry_generation
                  AND a.started_at=i.dispatch_authorized_at AND a.slot_due_at<=a.started_at
                  AND a.finished_at IS NOT NULL AND a.outcome='TRANSIENT_RESEND_ELIGIBLE'
                  AND a.error_code=st.last_error AND a.retry_evidence_id IS NULL
                  AND (SELECT count(DISTINCT prior.sequence_no) FROM saga_attempts prior
                      WHERE prior.step_id=st.step_id AND prior.kind='SEND' AND prior.slot_phase='SEND'
                        AND prior.sequence_no BETWEEN 1 AND 4 AND prior.finished_at IS NOT NULL
                        AND prior.slot_revision<a.slot_revision)=4
                """, (rs, row) -> new ExhaustedSend(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class)), saga.id(), step, operation, saga.branch(), saga.claim().generation())
                .stream().findFirst();
    }

    private boolean restoreAfterExhaustion(SagaPersistenceRepository.LockedSaga saga, Facts before,
            ExhaustedSend resolved, UUID obligationId, UUID evidenceId) {
        var order = facts(before.orderId());
        if (!canRestoreAfterExhaustion(saga, order, resolved.step())) return false;

        boolean failure = "FAILURE".equals(saga.branch());
        if (failure) requireOne(jdbc.update("""
                UPDATE orders SET status='COMPENSATING',updated_at=?,version=version+1
                WHERE order_id=? AND status='COMPENSATION_FAILED' AND version=?
                """, saga.now(), order.orderId(), order.version()));
        updateSagaBranch(saga, "COMPENSATING", saga.branch());
        requireOne(jdbc.update("""
                INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,action,old_state,new_state,
                    reason_code,correlation_id,happened_at,evidence_ids)
                VALUES (?,?,?,'WORKER','COMPENSATION_RESTORED_AFTER_EXHAUSTION',
                    jsonb_build_object('orderStatus',?::text,'sagaStatus','COMPENSATION_FAILED'),
                    jsonb_build_object('orderStatus',?::text,'sagaStatus','COMPENSATING','branch',?::text,
                        'generation',?::bigint,'stepId',?::text,'intentId',?::text,'sendAttemptId',?::text,
                        'obligationId',?::text),
                    'MAIN_SEND_EXHAUSTED',?,?,ARRAY[?::uuid])
                """, UUID.randomUUID(), saga.id(), order.orderId(), before.status(),
                failure ? "COMPENSATING" : "EXPIRING", saga.branch(), saga.claim().generation(),
                resolved.step(), resolved.intent(), resolved.attempt(), obligationId,
                order.correlationId(), saga.now(), evidenceId));
        return true;
    }

    record ReleaseIdentity(String reservation, String payload, String correlation) {}

    // Called only after the canonical saga and step locks. Completion may already have a late proof.
    Optional<ReleaseIdentity> releaseIdentity(SagaPersistenceRepository.LockedSaga saga,
            ReleaseCompensationCaller.ReleaseScope scope, boolean completing) {
        var order = facts(scope.orderId());
        var resource = order.reservation();
        if (!"COMPENSATING".equals(saga.status()) || !"RESERVED".equals(order.reservationStatus())
                || !("FAILURE".equals(saga.branch()) && "COMPENSATING".equals(order.status())
                    || "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(order.status()))
                || !canRestoreAfterExhaustion(saga, order, scope.stepId())
                || unresolvedDispatch(saga.id(), "RESERVE").isPresent()
                || inventoryProof(order.orderId(), resource, "RESERVE", "RESERVED").isEmpty()
                || inventoryProof(order.orderId(), resource, "RESERVE", "REJECTED").isPresent()
                || inventoryProof(order.orderId(), resource, "COMMIT", "COMMITTED").isPresent()
                || !persistence.hasOpenCompensationBinding(saga, order.orderId(), scope.commandId(),
                        scope.key(), scope.hash())) return Optional.empty();

        var expected = json.createObjectNode().put("operation", "RELEASE").put("orderId", scope.orderId())
                .put("reservationId", resource).put("intentId", scope.intentId().toString())
                .put("commandId", scope.commandId().toString());
        var preimage = json.createArrayNode().add("RELEASE").add(scope.orderId()).add(resource)
                .add(scope.intentId().toString()).add(scope.commandId().toString());
        if (!("inventory:release:" + scope.orderId() + ":" + resource + ":v1").equals(scope.key())
                || !CanonicalJson.sha256(preimage).equals(scope.hash())) return Optional.empty();
        String payload = CanonicalJson.encode(expected);
        boolean matches = jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM saga_steps st JOIN saga_intents i USING(intent_id)
                  JOIN orders o ON o.order_id=?
                  WHERE st.step_id=? AND i.saga_id=st.saga_id AND i.intent_id=? AND i.operation='RELEASE'
                    AND i.payment_attempt_id IS NULL AND st.correlation_id=o.correlation_id
                    AND st.failure_class='NONE' AND NOT EXISTS (SELECT FROM sagas sg WHERE sg.saga_id=i.saga_id AND sg.forward_dispatch_open)
                    AND o.reservation_verified AND o.unknown_operation IS NULL
                    AND i.request_payload=?::jsonb AND i.saga_payload=i.request_payload
                    AND st.saga_payload=i.request_payload
                    AND ((? AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation=?
                            AND i.dispatch_authorized_at IS NOT NULL)
                      OR (NOT ? AND i.status='AUTHORIZED' AND i.dispatch_authorized_at IS NULL
                            AND NOT EXISTS (SELECT FROM verified_evidence e WHERE e.intent_id=i.intent_id)
                            AND NOT EXISTS (SELECT FROM saga_attempts a WHERE a.step_id=st.step_id)))
                    AND NOT EXISTS (SELECT FROM saga_intents x WHERE x.saga_id=i.saga_id
                        AND x.intent_id<>i.intent_id AND x.operation IN ('RELEASE','CANCEL','UNDO_COMMIT'))
                    AND (SELECT count(*) FROM saga_obligations b WHERE b.saga_id=i.saga_id
                        AND b.status='OPEN' AND b.type LIKE 'INVENTORY_%')=1)
                """, Boolean.class, scope.orderId(), scope.stepId(), scope.intentId(), payload,
                completing, scope.owner().generation(), completing);
        return matches ? Optional.of(new ReleaseIdentity(resource, payload, order.correlationId())) : Optional.empty();
    }

    private boolean canRestoreAfterExhaustion(SagaPersistenceRepository.LockedSaga saga, Facts order,
            UUID resolvedStep) {
        var safety = captureSafety(saga, order);
        if (!safety.safe() || unresolvedDispatch(saga.id(), "COMMIT").isPresent()
                || inventoryDecision(order, saga).filter(d -> "INVENTORY_EVIDENCE_CONFLICT".equals(d.reason())
                        || "COMMIT_UNRESOLVED".equals(d.reason())).isPresent()) return false;
        if ("FAILED".equals(order.legacyRefund())
                || safety.posted() && refundDecision(order, saga).filter(d -> "REFUND_MANUAL".equals(d.reason())
                        || "REFUND_EVIDENCE_CONFLICT".equals(d.reason())).isPresent()) return false;
        return !hasIndependentExhaustion(saga, order, resolvedStep);
    }

    private record ExhaustionHold(UUID step, String operation) { }

    private boolean hasIndependentExhaustion(SagaPersistenceRepository.LockedSaga saga, Facts order, UUID resolvedStep) {
        var holds = jdbc.query("""
                SELECT step_id,operation FROM saga_steps WHERE saga_id=? AND step_id<>?
                    AND operation IN ('RELEASE','REFUND') AND retry_reason='MAIN_SEND_EXHAUSTED'
                """, (rs, row) -> new ExhaustionHold(rs.getObject(1, UUID.class), rs.getString(2)),
                saga.id(), resolvedStep);
        return holds.stream().anyMatch(hold -> !exhaustionAlreadyResolved(saga, order, hold));
    }

    private boolean exhaustionAlreadyResolved(SagaPersistenceRepository.LockedSaga saga, Facts order,
            ExhaustionHold hold) {
        var send = exhaustedSend(saga, hold.step(), hold.operation());
        if (send.isEmpty()) return false;
        return exhaustionSuccess(order, hold).flatMap(proof ->
                closedExhaustionObligation(saga, order, hold, send.get(), proof.evidenceId())).isPresent();
    }

    private Optional<Proof> exhaustionSuccess(Facts order, ExhaustionHold hold) {
        return "REFUND".equals(hold.operation()) ? refundProof(order.orderId(), order)
                : inventoryProof(order.orderId(), order.reservation(), "RELEASE", "RELEASED");
    }

    private Optional<UUID> closedExhaustionObligation(SagaPersistenceRepository.LockedSaga saga, Facts order,
            ExhaustionHold hold, ExhaustedSend send, UUID evidenceId) {
        if (unresolvedDispatch(saga.id(), null, send.intent(), evidenceId).isPresent()) return Optional.empty();
        if ("REFUND".equals(hold.operation())) {
            return refundBinding(saga, order, hold.step(), evidenceId).filter(b -> "CLOSED".equals(b.obligationStatus())
                    && b.verified() && "SUCCEEDED".equals(order.legacyRefund())
                    && b.refundId().equals(b.projectedId())).map(RefundBinding::obligation);
        }
        return inventoryBinding(saga, order, hold.step(), evidenceId).filter(b -> "CLOSED".equals(b.status())
                && b.verified() && order.reservationStatus().equals(b.result())
                && inventoryOutcomeMatches(saga, order, b, evidenceId)).map(InventoryBinding::obligation);
    }

    private boolean compatibleProjection(Facts order, InventoryBinding b) {
        String from = order.reservationStatus();
        String operation = b.intent().operation();
        // A resolved projection cannot retain an unrelated unknown_operation. Leave both untouched.
        if ("UNKNOWN".equals(from)) return !b.verified() && operation.equals(b.unknownOperation());
        if (from.equals(b.result())) return true;
        return switch (operation) {
            case "CANCEL" -> "NOT_CREATED".equals(from) && !b.verified()
                    || "RESERVED".equals(from) && "RELEASED".equals(b.result());
            case "RELEASE" -> "RESERVED".equals(from);
            case "UNDO_COMMIT" -> "COMMITTED".equals(from);
            default -> false;
        };
    }

    private boolean inventoryOutcomeMatches(SagaPersistenceRepository.LockedSaga saga, Facts order,
            InventoryBinding b, UUID evidenceId) {
        String id = order.orderId();
        String reservation = order.reservation();
        String operation = b.intent().operation();
        boolean cancel = "CANCEL".equals(operation);
        String resource = cancel ? id : reservation;
        String status = cancel ? "CANCELLATION_RECORDED" : "RELEASED";
        if (inventoryProof(id, resource, operation, status).filter(p -> evidenceId.equals(p.evidenceId())).isEmpty()
                || !canonicalInventoryCommand(saga.branch(), id, resource, b)) return false;

        var commit = inventoryProof(id, reservation, "COMMIT", "COMMITTED");
        var reserved = inventoryProof(id, reservation, "RESERVE", "RESERVED");
        var rejected = inventoryProof(id, reservation, "RESERVE", "REJECTED");
        if (reserved.isPresent() && rejected.isPresent()) return false;
        if ("UNDO_COMMIT".equals(operation)) {
            return rejected.isEmpty() && commit.filter(p -> p.commitId().equals(b.commitId())).isPresent()
                    && inventoryProof(id, reservation, "COMMIT", "COMMITTED", b.commitId()).isEmpty();
        }
        if (commit.isPresent() || unresolvedCommit(saga.id()) || "COMMITTED".equals(order.reservationStatus())) return false;
        if ("RELEASE".equals(operation)) return reserved.isPresent();
        return cancel && (reserved.isEmpty() || "RELEASED".equals(b.result()))
                && (rejected.isEmpty() || "REJECTED".equals(b.result()));
    }

    private boolean canonicalInventoryCommand(String branch, String id, String resource, InventoryBinding b) {
        var intent = b.intent();
        var op = intent.operation();
        var reason = "FAILURE".equals(branch) ? "ORDER_FAILED" : "ORDER_EXPIRED";
        var expected = json.createObjectNode().put("operation", op).put("orderId", id)
                .put("intentId", intent.id().toString());
        JsonNode request;
        try {
            request = json.readTree(intent.payload());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return false;
        }
        String key;
        JsonNode preimage;
        if ("UNDO_COMMIT".equals(op)) {
            // intakeHttp checked the owner's undoId. Its durable binding is the hashed intent preimage.
            String undo = request.path("undoId").textValue();
            if (undo == null || !undo.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}") || b.commitId() == null) return false;
            preimage = expected.put("reservationId", resource).put("commitId", b.commitId())
                    .put("undoId", undo).put("reason", reason);
            key = "inventory:undo-commit:" + id + ":" + resource + ":" + b.commitId() + ":v1";
        } else {
            boolean cancel = "CANCEL".equals(op);
            String field = cancel ? reason : resource;
            expected.put(cancel ? "reason" : "reservationId", field).put("commandId", intent.commandId().toString());
            preimage = json.createArrayNode().add(op).add(id).add(field)
                    .add(intent.id().toString()).add(intent.commandId().toString());
            key = cancel ? "inventory:cancel:" + id + ":v1" : "inventory:release:" + id + ":" + resource + ":v1";
        }
        return expected.equals(request) && key.equals(intent.key()) && CanonicalJson.sha256(preimage).equals(intent.hash());
    }

    private Optional<InventoryBinding> inventoryBinding(SagaPersistenceRepository.LockedSaga saga, Facts order,
            UUID stepId, UUID evidenceId) {
        var rows = jdbc.query("""
                SELECT b.obligation_id,b.status,o.reservation_verified,o.unknown_operation,
                    CASE WHEN i.operation='CANCEL' THEN e.payload->>'reservationStatus' ELSE 'RELEASED' END AS result,
                    e.payload->>'commitId' AS commit_id,i.intent_id,i.operation,i.command_id,i.idempotency_key,
                    i.request_payload,i.payload_hash,i.hash_schema_version
                FROM orders o JOIN sagas s USING(order_id)
                JOIN saga_intents i ON i.saga_id=s.saga_id
                JOIN verified_evidence e ON e.intent_id=i.intent_id AND e.order_id=o.order_id AND e.operation=i.operation
                JOIN saga_steps st ON st.intent_id=i.intent_id AND st.saga_id=s.saga_id AND st.operation=i.operation
                    AND st.command_id=i.command_id AND st.idempotency_key=i.idempotency_key
                    AND st.payload_hash=i.payload_hash AND st.hash_schema_version=i.hash_schema_version
                    AND st.request_payload=i.request_payload AND st.saga_payload=i.saga_payload
                JOIN saga_attempts send ON send.step_id=st.step_id AND send.kind='SEND'
                    AND send.sequence_no=st.attempt_count AND send.started_at=i.dispatch_authorized_at
                JOIN saga_obligations b ON b.saga_id=s.saga_id AND b.order_id=o.order_id
                    AND b.type='INVENTORY_'||i.operation AND b.owner_service='inventory-service'
                    AND b.related_entity_id=e.resource_id
                WHERE o.order_id=? AND s.saga_id=? AND st.step_id=? AND e.evidence_id=?
                    AND i.operation IN ('CANCEL','RELEASE','UNDO_COMMIT')
                    AND i.status='DISPATCH_AUTHORIZED' AND i.hash_schema_version='canonical-v1'
                    AND i.dispatch_generation BETWEEN i.issued_generation AND s.generation
                    AND st.saga_generation BETWEEN i.dispatch_generation AND s.generation
                    AND i.saga_payload=i.request_payload AND i.payment_attempt_id IS NULL
                    AND e.payment_attempt_id IS NULL AND e.amount IS NULL AND e.currency IS NULL
                    AND e.closure_id IS NULL AND e.hash_schema_version=i.hash_schema_version
                    AND e.payload_hash=e.evidence_hash AND e.source_service='inventory-service'
                    AND (e.payload->'_envelope') @> jsonb_build_object(
                        'sourceService',e.source_service,'operation',i.operation,'orderId',o.order_id,
                        'intentId',i.intent_id,'commandId',i.command_id,'commandPayloadHash',i.payload_hash,
                        'status',e.status,'resourceId',e.resource_id,'attemptId',NULL,'amount',NULL,'currency',NULL)
                    AND NOT EXISTS (SELECT FROM verified_evidence x WHERE x.order_id=o.order_id
                        AND x.operation IN ('RESERVE','COMMIT')
                        AND x.status IN ('RESERVED','REJECTED','COMMITTED','NO_EFFECT')
                        GROUP BY x.operation HAVING count(*)>1)
                    AND (i.operation<>'UNDO_COMMIT' OR EXISTS (
                        SELECT FROM verified_evidence c JOIN saga_intents original USING(intent_id)
                        WHERE original.saga_id=s.saga_id AND original.operation='COMMIT'
                            AND original.dispatch_generation IS NOT NULL AND c.order_id=o.order_id
                            AND c.operation='COMMIT' AND c.status='COMMITTED'
                            AND original.request_payload->>'orderId'=o.order_id
                            AND original.request_payload->>'commitId'=e.payload->>'commitId'))
                    AND (SELECT count(*) FROM saga_intents x WHERE x.saga_id=s.saga_id
                        AND x.operation IN ('CANCEL','RELEASE','UNDO_COMMIT'))=1
                    AND (SELECT count(*) FROM saga_obligations x WHERE (x.saga_id=s.saga_id OR x.order_id=o.order_id)
                        AND x.type IN ('INVENTORY_CANCEL','INVENTORY_RELEASE','INVENTORY_UNDO_COMMIT'))=1
                    AND NOT EXISTS (SELECT FROM verified_evidence x WHERE x.order_id=o.order_id
                        AND x.operation IN ('CANCEL','RELEASE','UNDO_COMMIT') AND x.evidence_id<>e.evidence_id
                        AND x.status NOT IN ('EFFECT_UNRESOLVED','EFFECT_FOUND'))
                    AND NOT EXISTS (SELECT FROM verified_evidence x WHERE x.order_id=o.order_id
                        AND x.operation='COMMIT' AND x.status=CASE WHEN i.operation='UNDO_COMMIT'
                            THEN 'NO_EFFECT' ELSE 'COMMITTED' END)
                """, (rs, n) -> new InventoryBinding(rs.getObject("obligation_id", UUID.class), rs.getString("status"),
                rs.getBoolean("reservation_verified"), rs.getString("unknown_operation"), rs.getString("result"),
                rs.getString("commit_id"), new Intent(rs.getObject("intent_id", UUID.class), rs.getString("operation"),
                        rs.getObject("command_id", UUID.class), rs.getString("idempotency_key"),
                        rs.getString("request_payload"), rs.getString("payload_hash"), rs.getString("hash_schema_version"))),
                order.orderId(), saga.id(), stepId, evidenceId);
        return rows.size() == 1 ? Optional.of(rows.get(0)) : Optional.empty();
    }

    public boolean applyReservationEvidence(String orderId, UUID token, long generation, UUID evidenceId) {
        var lock = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        if (lock.isEmpty()) return false;
        var saga = lock.get();
        var facts = facts(orderId);
        var commit = inventoryProof(orderId, facts.reservation(), "COMMIT", "COMMITTED");
        if (commit.isEmpty()) return false;
        boolean compensating = "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(facts.status())
                || "FAILURE".equals(saga.branch()) && List.of("COMPENSATING","COMPENSATION_FAILED").contains(facts.status());
        boolean forward = "SUCCESS".equals(saga.branch()) && "PENDING".equals(facts.status());
        if ((forward || compensating) && evidenceId.equals(commit.get().evidenceId())) {
            // Project the verified Inventory effect so compensation can Undo it under the current claim.
            return writeReservationProjection(orderId, saga.now(), "RESERVED", "COMMITTED");
        }
        if (!compensating || persistence.captureResolution(saga.id()).unresolved()) return false;
        return inventoryProof(orderId, facts.reservation(), "UNDO_COMMIT", "RELEASED")
                .filter(p -> evidenceId.equals(p.evidenceId()) && commit.get().commitId().equals(p.commitId()))
                .map(p -> writeReservationProjection(orderId, saga.now(), "COMMITTED", "RELEASED")).orElse(false);
    }

    private boolean writeReservationProjection(String orderId, Timestamp now, String from, String to) {
        int changed = jdbc.update("""
                UPDATE orders SET reservation_status=?,reservation_verified=true,unknown_operation=NULL,
                    updated_at=?,version=version+1 WHERE order_id=? AND reservation_status=?
                """, to, now, orderId, from);
        return changed == 1 || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM orders WHERE order_id=? AND reservation_status=? AND reservation_verified)
                """, Boolean.class, orderId, to));
    }

    private Optional<Proof> captureProof(String orderId, Facts facts, String status) {
        return captureProof(orderId, facts, status, false);
    }

    private Optional<Proof> captureProof(String orderId, Facts facts, String status, boolean exactDecisionProof) {
        return jdbc.query("""
                SELECT e.command_id,e.payload->>'debitEvidence',e.payload->>'retryable'
                FROM verified_evidence e JOIN payment_attempts a ON a.attempt_id=e.payment_attempt_id
                JOIN saga_intents i ON i.intent_id=a.intent_id
                WHERE e.order_id=? AND a.attempt_id=? AND e.intent_id=i.intent_id AND e.command_id=a.command_id
                  AND e.command_payload_hash=a.payload_hash AND e.source_service='payment-service'
                  AND e.operation='CAPTURE' AND e.evidence_hash IS NOT NULL AND a.status=? AND e.status=?
                  AND e.entity_id=a.attempt_id::text AND a.amount=? AND a.currency=?
                  AND (e.status='FAILED' OR (e.amount=a.amount AND e.currency=a.currency
                    AND a.payment_id IS NOT NULL AND e.payload->>'paymentId'=a.payment_id
                    AND a.debit_evidence='POSTED' AND e.payload->>'debitEvidence'='POSTED'))
                  AND (NOT ? OR (i.operation='CAPTURE' AND i.command_id=a.command_id
                    AND i.payload_hash=a.payload_hash AND e.amount=a.amount AND e.currency=a.currency
                    AND (e.status='SUCCEEDED' AND (e.resource_id IS NULL OR e.resource_id=a.payment_id)
                         OR e.status='FAILED' AND a.debit_evidence='NO_DEBIT'
                            AND e.payload->>'debitEvidence'='NO_DEBIT')))
                ORDER BY e.verified_at DESC,e.evidence_id LIMIT 1
                """, (rs, n) -> new Proof(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), null, null), orderId, facts.attempt(), status, status, facts.amount(),
                facts.currency(), exactDecisionProof).stream().findFirst();
    }

    private Optional<Proof> refundProof(String orderId, Facts facts) {
        if (facts.paymentId() == null) return Optional.empty();
        return jdbc.query("""
                SELECT e.command_id,e.payload->>'commitId',e.evidence_id FROM verified_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                JOIN sagas s ON s.saga_id=i.saga_id WHERE e.order_id=? AND s.order_id=e.order_id
                  AND e.source_service='payment-service' AND e.operation='REFUND' AND i.operation=e.operation
                  AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash AND e.evidence_hash IS NOT NULL
                  AND e.payment_attempt_id=i.payment_attempt_id
                  AND e.status='SUCCEEDED' AND e.amount=? AND e.currency=? AND e.payload->>'paymentId'=?
                  AND e.payload->>'refundId'=e.entity_id AND e.resource_id=?
                  AND i.idempotency_key=?
                  AND EXISTS (SELECT 1 FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                    WHERE p.order_id=e.order_id AND p.successful_attempt_id=a.attempt_id
                      AND a.attempt_id=i.payment_attempt_id AND a.status='SUCCEEDED'
                      AND a.debit_evidence='POSTED' AND a.payment_id=e.resource_id
                      AND a.amount=e.amount AND a.currency=e.currency)
                ORDER BY e.verified_at DESC,e.evidence_id LIMIT 1
                """, (rs, n) -> new Proof(rs.getObject(1, UUID.class), null, null, rs.getString(2), rs.getObject(3, UUID.class)),
                orderId, facts.amount(), facts.currency(), facts.paymentId(), facts.paymentId(),
                "payment:refund:" + orderId + ":" + facts.paymentId() + ":v1").stream().findFirst();
    }

    private record RefundBinding(UUID obligation, String obligationStatus, String refundId,
            String projectedId, boolean verified) { }

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public boolean applyRefundEvidence(String orderId, UUID token, long generation, UUID evidenceId,
            Duration lockTimeout) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Refund progress requires its own Order transaction");
        }
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeout.toMillis() + "ms");
        // Locate only. Revalidate every binding after locking the aggregate and this step, before using it.
        var steps = jdbc.queryForList("""
                SELECT st.step_id FROM verified_evidence e JOIN saga_steps st ON st.intent_id=e.intent_id
                WHERE e.order_id=? AND e.evidence_id=? AND e.operation='REFUND' AND e.status='SUCCEEDED'
                """, UUID.class, orderId, evidenceId);
        if (steps.size() != 1) return false;
        var step = steps.get(0);
        var locked = persistence.lock(orderId, step)
                .filter(s -> s.owns(token, generation) && s.claimable());
        if (locked.isEmpty()) return false;
        return applyLockedRefund(locked.get(),orderId,token,generation,step,evidenceId);
    }

    private boolean applyLockedRefund(SagaPersistenceRepository.LockedSaga saga, String orderId,
            UUID token, long generation, UUID step, UUID evidenceId) {
        var order = facts(orderId);
        if (!compensationEvidenceBranch(saga, order)) return false;
        if (order.attempt() == null || !order.attempt().equals(order.successfulAttempt())
                || persistence.captureResolution(saga.id()).unresolved()
                || captureProof(orderId, order, "SUCCEEDED", true).isEmpty()
                || refundProof(orderId, order).filter(p -> evidenceId.equals(p.evidenceId())).isEmpty()) return false;

        var binding = refundBinding(saga, order, step, evidenceId);
        if (binding.isEmpty()) return false;
        var b = binding.get();
        boolean restoring = "COMPENSATION_FAILED".equals(saga.status());
        Optional<ExhaustedSend> exhausted = restoring ? exhaustedSend(saga, step, "REFUND") : Optional.empty();
        if (restoring && (exhausted.isEmpty() || unresolvedDispatch(saga.id(), null,
                exhausted.get().intent(), evidenceId).isPresent())) return false;
        if ("CLOSED".equals(b.obligationStatus())) {
            return b.verified() && "SUCCEEDED".equals(order.legacyRefund()) && b.refundId().equals(b.projectedId());
        }
        if (!"OPEN".equals(b.obligationStatus()) || b.verified()
                || !Set.of("NOT_REQUIRED", "NOT_STARTED", "UNKNOWN", "IN_PROGRESS").contains(order.legacyRefund())
                || b.projectedId() != null && !b.projectedId().equals(b.refundId())) return false;

        // Reuse the checklist writer, including its live-claim recheck. A failed second write aborts both.
        if (!persistence.closeObligation(orderId, token, generation, b.obligation(), evidenceId)) return false;
        requireOne(jdbc.update("""
                UPDATE orders SET refund_id=?,refund_status='SUCCEEDED',refund_verified=true,
                    updated_at=?,version=version+1 WHERE order_id=? AND version=?
                """, b.refundId(), saga.now(), orderId, order.version()));
        exhausted.ifPresent(prior -> restoreAfterExhaustion(saga, order, prior, b.obligation(), evidenceId));
        return true;
    }

    private Optional<RefundBinding> refundBinding(SagaPersistenceRepository.LockedSaga saga, Facts order,
            UUID step, UUID evidenceId) {
        long generation = saga.claim().generation();
        return jdbc.query("""
                SELECT b.obligation_id,b.status,e.entity_id,o.refund_id,o.refund_verified,
                       i.intent_id,i.command_id,i.payload_hash,i.request_payload
                FROM orders o JOIN payment_obligations p ON p.order_id=o.order_id
                    AND p.owner_principal_id=o.owner_principal_id
                JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.successful_attempt_id
                JOIN saga_intents c ON c.intent_id=a.intent_id AND c.payment_attempt_id=a.attempt_id
                JOIN saga_intents i ON i.saga_id=c.saga_id AND i.payment_attempt_id=a.attempt_id
                JOIN verified_evidence e ON e.intent_id=i.intent_id AND e.evidence_id=?
                JOIN saga_steps st ON st.intent_id=i.intent_id AND st.step_id=? AND st.saga_id=i.saga_id
                    AND st.operation=i.operation AND st.command_id=i.command_id AND st.idempotency_key=i.idempotency_key
                    AND st.request_payload=i.request_payload AND st.payload_hash=i.payload_hash
                    AND st.hash_schema_version=i.hash_schema_version AND st.saga_payload=i.saga_payload
                    AND st.saga_generation BETWEEN i.dispatch_generation AND ?
                JOIN saga_obligations b ON b.order_id=o.order_id AND b.saga_id=i.saga_id
                    AND b.type='PAYMENT_REFUND' AND b.owner_service='payment-service' AND b.related_entity_id=a.payment_id
                WHERE o.order_id=? AND i.saga_id=? AND i.operation='REFUND' AND i.hash_schema_version='canonical-v1'
                  AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_authorized_at IS NOT NULL
                  AND i.saga_payload=i.request_payload AND e.hash_schema_version=i.hash_schema_version
                  AND e.entity_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
                  AND e.payload_hash=e.evidence_hash
                  AND c.hash_schema_version=a.hash_schema_version AND c.idempotency_key=a.idempotency_key
                  AND i.dispatch_generation BETWEEN i.issued_generation AND ?
                  AND ((c.status='DISPATCH_AUTHORIZED' AND c.dispatch_authorized_at IS NOT NULL
                        AND c.dispatch_generation BETWEEN c.issued_generation AND ?)
                    OR (? AND o.status='EXPIRED' AND i.request_payload->>'reason'='LATE_CAPTURE'
                        AND c.status='AUTHORIZED' AND c.dispatch_generation IS NULL AND c.dispatch_authorized_at IS NULL))
                  AND st.attempt_count>0 AND EXISTS (SELECT FROM saga_attempts send WHERE send.step_id=st.step_id
                      AND send.kind='SEND' AND send.sequence_no=st.attempt_count AND send.started_at=i.dispatch_authorized_at)
                  AND (SELECT count(*) FROM saga_obligations x WHERE x.type='PAYMENT_REFUND'
                      AND (x.order_id=o.order_id OR x.saga_id=i.saga_id))=1
                  AND (SELECT count(*) FROM saga_intents x WHERE x.saga_id=i.saga_id AND x.operation='REFUND')=1
                  AND NOT EXISTS (SELECT FROM verified_evidence x WHERE x.order_id=o.order_id
                      AND ((x.operation='REFUND' AND x.status IN ('FAILED','SUCCEEDED') AND x.evidence_id<>e.evidence_id)
                        OR (x.operation='CAPTURE' AND x.payment_attempt_id=a.attempt_id AND x.status IN ('FAILED','NO_EFFECT'))))
                """, rs -> {
            if (!rs.next()) return Optional.<RefundBinding>empty();
            var expected = refundPayload(order.orderId(), order.paymentId(), saga.branch(),
                    rs.getObject("intent_id", UUID.class), rs.getObject("command_id", UUID.class));
            if (!CanonicalJson.sha256(expected).equals(rs.getString("payload_hash"))) return Optional.<RefundBinding>empty();
            try {
                if (!expected.equals(json.readTree(rs.getString("request_payload")))) return Optional.<RefundBinding>empty();
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid persisted Refund request", invalid);
            }
            var binding = new RefundBinding(rs.getObject("obligation_id", UUID.class), rs.getString("status"),
                    rs.getString("entity_id"), rs.getString("refund_id"), rs.getBoolean("refund_verified"));
            return rs.next() ? Optional.empty() : Optional.of(binding);
        }, evidenceId, step, generation, order.orderId(), saga.id(), generation, generation,
                "LATE_REFUND".equals(saga.branch()));
    }

    private ObjectNode refundPayload(String orderId, String paymentId, String branch, UUID intentId, UUID commandId) {
        return json.createObjectNode().put("operation", "REFUND").put("orderId", orderId)
                .put("intentId", intentId.toString()).put("paymentId", paymentId)
                .put("reason", "LATE_REFUND".equals(branch) ? "LATE_CAPTURE"
                        : "FAILURE".equals(branch) ? "ORDER_FAILED" : "ORDER_EXPIRED")
                .put("commandId", commandId.toString());
    }

    public enum CompensationAction { WAITING, CANCEL, RELEASE, UNDO_COMMIT, REFUND, TERMINAL_CHECK }

    public record IntentIdentity(UUID commandId, String key, String hash) { }

    public record CompensationDecision(CompensationAction action, String reason, String resourceId, String commitId,
            UUID attemptId, BigDecimal amount, String currency, IntentIdentity existingIntent) {
        private static CompensationDecision waiting(String reason, IntentIdentity identity) {
            return new CompensationDecision(CompensationAction.WAITING, reason, null, null, null, null, null, identity);
        }

        private static CompensationDecision inventory(CompensationAction action, String resourceId, String commitId) {
            return new CompensationDecision(action, null, resourceId, commitId, null, null, null, null);
        }
    }

    public CompensationDecision evaluateCompensation(String orderId, UUID token, long generation, Duration lockTimeout) {
        return lockCompensation(orderId, token, generation, lockTimeout)
                .map(saga -> evaluateCompensation(saga, facts(orderId)))
                .orElseGet(() -> CompensationDecision.waiting("NO_CURRENT_CLAIM", null));
    }

    public record CompensationMaterialization(CompensationDecision decision, Intent createdIntent) { }

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public CompensationMaterialization materializeCompensation(String orderId, UUID token, long generation,
            Duration lockTimeout) {
        return materializeCompensationLocked(orderId, token, generation, lockTimeout, null);
    }

    public enum ContinuationBranch { FAILURE, EXPIRY }

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public CompensationMaterialization materializeContinuation(String orderId, UUID token, long generation,
            Duration lockTimeout, ContinuationBranch branch) {
        return materializeCompensationLocked(orderId, token, generation, lockTimeout, java.util.Objects.requireNonNull(branch));
    }

    private CompensationMaterialization materializeCompensationLocked(String orderId, UUID token, long generation,
            Duration lockTimeout, ContinuationBranch branch) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Compensation intent requires its own Order transaction");
        }
        var locked = lockCompensation(orderId, token, generation, lockTimeout);
        if (locked.isEmpty()) {
            return new CompensationMaterialization(CompensationDecision.waiting("NO_CURRENT_CLAIM", null), null);
        }
        var saga = locked.get();
        if (branch != null && !branch.name().equals(saga.branch())) {
            return new CompensationMaterialization(CompensationDecision.waiting("NO_COMPENSATION_BRANCH", null), null);
        }
        if (branch != null && "COMPENSATION_FAILED".equals(saga.status())) {
            return new CompensationMaterialization(CompensationDecision.waiting("COMPENSATION_EXHAUSTED", null), null);
        }
        var order = facts(orderId);
        var decision = evaluateCompensation(saga, order);
        if (decision.action() == CompensationAction.WAITING || decision.action() == CompensationAction.TERMINAL_CHECK) {
            if (("INVENTORY_INTENT_EXISTS".equals(decision.reason()) || "REFUND_INTENT_EXISTS".equals(decision.reason()))
                    && !persistence.hasOpenCompensationBinding(saga, orderId, decision.existingIntent().commandId(),
                            decision.existingIntent().key(), decision.existingIntent().hash())) {
                decision = CompensationDecision.waiting("INCOMPLETE_COMPENSATION_BINDING", decision.existingIntent());
            }
            return new CompensationMaterialization(decision, null);
        }
        boolean refund = decision.action() == CompensationAction.REFUND;
        String type = refund ? "PAYMENT_REFUND" : "INVENTORY_" + decision.action().name();
        String owner = refund ? "payment-service" : "inventory-service";
        if (!persistence.ensureOpenCompensationObligation(saga, orderId, type, owner, decision.resourceId())) {
            return new CompensationMaterialization(CompensationDecision.waiting("COMPENSATION_OBLIGATION_CONFLICT", null), null);
        }
        var intent = compensationIntent(orderId, saga.branch(), decision);
        persistence.insertIntent(saga, intent);
        return new CompensationMaterialization(decision, intent);
    }

    private Optional<SagaPersistenceRepository.LockedSaga> lockCompensation(String orderId, UUID token, long generation,
            Duration lockTimeout) {
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeout.toMillis() + "ms");
        return persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
    }

    private Intent compensationIntent(String orderId, String branch, CompensationDecision decision) {
        var intentId = UUID.randomUUID();
        var commandId = UUID.randomUUID();
        String operation = decision.action().name();
        String reason = "FAILURE".equals(branch) ? "ORDER_FAILED" : "ORDER_EXPIRED";
        String resource = decision.resourceId();
        var payload = json.createObjectNode().put("operation", operation).put("orderId", orderId)
                .put("intentId", intentId.toString());
        JsonNode preimage = payload;
        String key = switch (decision.action()) {
            case CANCEL, RELEASE -> {
                var fields = json.createArrayNode().add(operation).add(orderId);
                if (decision.action() == CompensationAction.CANCEL) {
                    payload.put("reason", reason);
                    fields.add(reason);
                } else {
                    payload.put("reservationId", resource);
                    fields.add(resource);
                }
                payload.put("commandId", commandId.toString());
                preimage = fields.add(intentId.toString()).add(commandId.toString());
                yield decision.action() == CompensationAction.CANCEL ? "inventory:cancel:" + orderId + ":v1"
                        : "inventory:release:" + orderId + ":" + resource + ":v1";
            }
            case UNDO_COMMIT -> {
                payload.put("reservationId", resource).put("commitId", decision.commitId())
                        .put("undoId", UUID.randomUUID().toString()).put("reason", reason);
                yield "inventory:undo-commit:" + orderId + ":" + resource + ":" + decision.commitId() + ":v1";
            }
            case REFUND -> {
                payload = refundPayload(orderId, resource, branch, intentId, commandId);
                preimage = payload;
                yield "payment:refund:" + orderId + ":" + resource + ":v1";
            }
            default -> throw new IllegalArgumentException("Action cannot create a compensation intent: " + operation);
        };
        return new Intent(intentId, operation, commandId, key, CanonicalJson.encode(payload),
                CanonicalJson.sha256(preimage), "canonical-v1");
    }

    private CompensationDecision evaluateCompensation(SagaPersistenceRepository.LockedSaga saga, Facts order) {
        String orderId = order.orderId();
        if (!("FAILURE".equals(saga.branch()) && "COMPENSATING".equals(order.status())
                || "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(order.status()))) {
            return CompensationDecision.waiting("NO_COMPENSATION_BRANCH", null);
        }

        var safety = captureSafety(saga, order);
        if (!safety.safe()) return CompensationDecision.waiting("CAPTURE_UNRESOLVED", safety.unresolved());
        boolean posted = safety.posted();

        var inventory = inventoryDecision(order, saga);
        var refund = posted ? refundDecision(order, saga) : Optional.<CompensationDecision>empty();
        if (refund.filter(d -> "REFUND_MANUAL".equals(d.reason()) || "REFUND_EVIDENCE_CONFLICT".equals(d.reason())).isPresent()) {
            return refund.orElseThrow();
        }
        // Lexical action order breaks ties between independent eligible lanes; it imposes no execution order.
        var eligible = Stream.concat(inventory.stream(), refund.stream())
                .filter(d -> d.action() != CompensationAction.WAITING)
                .min(Comparator.comparing(d -> d.action().name()));
        if (eligible.isPresent()) return eligible.get();
        if (refund.isPresent()) return refund.get();
        if (inventory.isPresent()) return inventory.get();

        String target = "FAILURE".equals(saga.branch()) ? "FAILED" : "EXPIRED";
        return terminalProof(orderId, saga, order, target).isPresent()
                ? CompensationDecision.inventory(CompensationAction.TERMINAL_CHECK, orderId, null)
                : CompensationDecision.waiting("TERMINAL_PROOF_OR_OBLIGATIONS_OPEN", unresolvedDispatch(saga.id(), null).orElse(null));
    }

    private boolean conflictingCaptureEvidence(String orderId, UUID attemptId) {
        if (attemptId == null) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT e.status)>1
                FROM covered_order_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                WHERE e.order_id=? AND e.payment_attempt_id=? AND i.payment_attempt_id=e.payment_attempt_id
                  AND e.operation='CAPTURE' AND i.operation=e.operation AND e.source_service='payment-service'
                  AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                  AND e.evidence_hash IS NOT NULL AND e.status IN ('FAILED','SUCCEEDED','NO_EFFECT')
                """, Boolean.class, orderId, attemptId));
    }

    private Optional<CompensationDecision> inventoryDecision(Facts order, SagaPersistenceRepository.LockedSaga saga) {
        String id = order.orderId();
        String reservation = order.reservation();
        var commit = inventoryProof(id, reservation, "COMMIT", "COMMITTED");
        var undo = inventoryProof(id, reservation, "UNDO_COMMIT", "RELEASED");
        var release = inventoryProof(id, reservation, "RELEASE", "RELEASED");
        var cancel = inventoryProof(id, id, "CANCEL", "CANCELLATION_RECORDED");
        var reserved = inventoryProof(id, reservation, "RESERVE", "RESERVED");
        var rejected = inventoryProof(id, reservation, "RESERVE", "REJECTED");
        if (reserved.isPresent() && rejected.isPresent()
                || commit.isPresent() && (release.isPresent() || cancel.isPresent()
                    || undo.isPresent() && !commit.get().commitId().equals(undo.get().commitId()))
                || commit.isEmpty() && undo.isPresent()
                || commit.filter(p -> inventoryProof(id, reservation, "COMMIT", "COMMITTED", p.commitId()).isPresent())
                        .isPresent()) {
            return waitingDecision("INVENTORY_EVIDENCE_CONFLICT", null);
        }
        var operation = commit.isPresent() ? CompensationAction.UNDO_COMMIT
                : unresolvedDispatch(saga.id(), "RESERVE").isPresent() ? CompensationAction.CANCEL : CompensationAction.RELEASE;
        if (commit.isPresent() && undo.isPresent() || release.isPresent() || cancel.isPresent()) {
            // Terminal proof still checks the original Reserve dispatch independently of any Cancel.
            return Optional.empty();
        }
        var existing = existingCompensation(saga.id(), false);
        if (existing.isPresent()) return waitingDecision("INVENTORY_INTENT_EXISTS", existing.get());
        var commitDispatch = unresolvedDispatch(saga.id(), "COMMIT");
        if (commitDispatch.isPresent() || commit.isEmpty() && unresolvedCommit(saga.id())) {
            return waitingDecision("COMMIT_UNRESOLVED", commitDispatch.orElse(null));
        }

        if (commit.isPresent() && "COMMITTED".equals(order.reservationStatus())) {
            if (blocksObligation(saga.id(), "INVENTORY_%", "INVENTORY_UNDO_COMMIT", reservation)) {
                return waitingDecision("INVENTORY_OBLIGATION_EXISTS", null);
            }
            return Optional.of(CompensationDecision.inventory(operation, reservation, commit.get().commitId()));
        }
        if (commit.isPresent() || "COMMITTED".equals(order.reservationStatus())) {
            return waitingDecision("INVENTORY_PROJECTION_PENDING", null);
        }
        if (rejected.isPresent()) {
            return "REJECTED".equals(order.reservationStatus()) ? Optional.empty()
                    : waitingDecision("INVENTORY_PROJECTION_PENDING", null);
        }
        if (operation == CompensationAction.CANCEL && (Set.of("NOT_CREATED", "UNKNOWN").contains(order.reservationStatus())
                || reserved.isPresent() && "RESERVED".equals(order.reservationStatus()))) {
            if (blocksObligation(saga.id(), "INVENTORY_%", "INVENTORY_CANCEL", id)) {
                return waitingDecision("INVENTORY_OBLIGATION_EXISTS", null);
            }
            return Optional.of(CompensationDecision.inventory(operation, id, null));
        }
        if (reserved.isPresent() && "RESERVED".equals(order.reservationStatus())) {
            if (blocksObligation(saga.id(), "INVENTORY_%", "INVENTORY_RELEASE", reservation)) {
                return waitingDecision("INVENTORY_OBLIGATION_EXISTS", null);
            }
            return Optional.of(CompensationDecision.inventory(CompensationAction.RELEASE, reservation, null));
        }
        return waitingDecision("RESERVATION_PROOF_REQUIRED", null);
    }

    // The caller owns the canonical aggregate lock. Never materialize a sibling Inventory operation.
    boolean refundTerminalReady(SagaPersistenceRepository.LockedSaga saga, String id) {
        return "COMPENSATING".equals(saga.status()) && evaluateCompensation(saga,facts(id)).action()
                ==CompensationAction.TERMINAL_CHECK;
    }

    boolean refundReady(SagaPersistenceRepository.LockedSaga saga, String orderId) {
        return "COMPENSATING".equals(saga.status())
                && evaluateCompensation(saga, facts(orderId)).action()==CompensationAction.REFUND;
    }

    void createRefund(SagaPersistenceRepository.LockedSaga saga, String orderId) {
        var decision = evaluateCompensation(saga, facts(orderId));
        if (decision.action()!=CompensationAction.REFUND
                || !persistence.ensureOpenCompensationObligation(saga, orderId, "PAYMENT_REFUND",
                        "payment-service", decision.resourceId())) throw new IllegalStateException("Refund changed");
        persistence.insertIntent(saga, compensationIntent(orderId, saga.branch(), decision));
    }

    boolean refundFinal(SagaPersistenceRepository.LockedSaga saga, String id, UUID step, UUID proof,
            boolean failed) {
        var order = facts(id);
        boolean late = "LATE_REFUND".equals(saga.branch()) && "EXPIRED".equals(order.status());
        if ((!late && !compensationEvidenceBranch(saga, order)) || order.attempt()==null
                || !order.attempt().equals(order.successfulAttempt())
                || persistence.captureResolution(saga.id()).unresolved()
                || captureProof(id, order, "SUCCEEDED", true).isEmpty()) return false;
        var binding = refundBinding(saga, order, step, proof);
        if (binding.isEmpty() || !"OPEN".equals(binding.get().obligationStatus())) return false;
        if (failed) return refundDecision(order,saga).filter(d -> "REFUND_MANUAL".equals(d.reason())).isPresent();
        return refundProof(id,order).filter(p -> proof.equals(p.evidenceId())).isPresent();
    }

    boolean progressRefund(SagaPersistenceRepository.LockedSaga saga, String id, UUID step, UUID proof,
            boolean failed) {
        if (!refundFinal(saga,id,step,proof,failed)) return false;
        if (failed) {
            requireOne(jdbc.update("""
                    INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,action,reason_code,
                            evidence_ids,correlation_id,happened_at)
                    SELECT gen_random_uuid(),?,order_id,'WORKER','REFUND_MANUAL','MANUAL_INTERVENTION',
                            ARRAY[?::uuid],correlation_id,? FROM orders WHERE order_id=?
                    """, saga.id(),proof,saga.now(),id));
            return true;
        }
        var claim=saga.claim();
        if ("LATE_REFUND".equals(saga.branch())) {
            var binding=refundBinding(saga,facts(id),step,proof).orElseThrow();
            return persistence.closeObligation(id,claim.token(),claim.generation(),binding.obligation(),proof)
                    && completeLateRefund(id,claim.token(),claim.generation());
        }
        return applyLockedRefund(saga,id,claim.token(),claim.generation(),step,proof);
    }

    private Optional<CompensationDecision> refundDecision(Facts order, SagaPersistenceRepository.LockedSaga saga) {
        var existing = existingCompensation(saga.id(), true);
        boolean failed = existing.isPresent() && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM verified_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                  WHERE i.saga_id=? AND i.operation='REFUND' AND e.operation=i.operation AND e.order_id=?
                    AND i.idempotency_key=? AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                    AND e.source_service='payment-service' AND e.evidence_hash IS NOT NULL AND e.status='FAILED'
                    AND i.payment_attempt_id=? AND e.payment_attempt_id=i.payment_attempt_id
                    AND e.resource_id=? AND e.payload->>'paymentId'=e.resource_id
                    AND e.payload->>'refundId'=e.entity_id AND e.amount=? AND e.currency=?)
                """, Boolean.class, saga.id(), order.orderId(), existing.get().key(), order.successfulAttempt(),
                order.paymentId(), order.amount(), order.currency()));
        var refunded = refundProof(order.orderId(), order);
        if (failed) return waitingDecision(refunded.isPresent() ? "REFUND_EVIDENCE_CONFLICT" : "REFUND_MANUAL", existing.get());
        if (refunded.isPresent()) return Optional.empty();
        if (existing.isPresent()) return waitingDecision("REFUND_INTENT_EXISTS", existing.get());
        if (Set.of("IN_PROGRESS", "UNKNOWN", "FAILED", "SUCCEEDED").contains(order.legacyRefund())
                || blocksObligation(saga.id(), "PAYMENT_REFUND", "PAYMENT_REFUND", order.paymentId())) {
            return waitingDecision("REFUND_PROOF_REQUIRED", null);
        }
        return Optional.of(new CompensationDecision(CompensationAction.REFUND, null, order.paymentId(), null,
                order.successfulAttempt(), order.amount(), order.currency(), null));
    }

    private Optional<CompensationDecision> waitingDecision(String reason, IntentIdentity identity) {
        return Optional.of(CompensationDecision.waiting(reason, identity));
    }

    private Optional<IntentIdentity> existingCompensation(UUID sagaId, boolean refund) {
        return jdbc.query("""
                SELECT command_id,idempotency_key,payload_hash FROM saga_intents
                WHERE saga_id=? AND (CASE WHEN ? THEN operation='REFUND'
                    ELSE operation IN ('RELEASE','CANCEL','UNDO_COMMIT') END)
                ORDER BY created_at,intent_id LIMIT 1
                """, (rs, n) -> new IntentIdentity(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                sagaId, refund).stream().findFirst();
    }

    private boolean blocksObligation(UUID sagaId, String scope, String type, String entity) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_obligations WHERE saga_id=? AND type LIKE ?
                    AND (status='CLOSED' OR type<>? OR related_entity_id<>?))
                """, Boolean.class, sagaId, scope, type, entity));
    }

    private boolean hasOpenObligations(String orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_obligations WHERE order_id=? AND status='OPEN')
                """, Boolean.class, orderId));
    }

    private boolean hasUnresolvedDispatch(UUID sagaId) {
        return unresolvedDispatch(sagaId, null).isPresent();
    }

    private Optional<IntentIdentity> unresolvedDispatch(UUID sagaId, String operation) {
        return unresolvedDispatch(sagaId, operation, null, null);
    }

    private Optional<IntentIdentity> unresolvedDispatch(UUID sagaId, String operation, UUID intentId, UUID evidenceId) {
        return jdbc.query("""
                SELECT i.command_id,i.idempotency_key,i.payload_hash FROM saga_intents i JOIN sagas s USING(saga_id)
                  JOIN orders o ON o.order_id=s.order_id WHERE i.saga_id=?
                  AND (?::text IS NULL OR i.operation=?) AND (?::uuid IS NULL OR i.intent_id=?)
                  AND (i.status IN ('DISPATCH_AUTHORIZED','LEGACY_UNVERIFIED')
                       OR i.status='CLOSED' AND i.dispatch_authorized_at IS NOT NULL)
                  -- Closure observations identify O. C can resolve only through the explicit link.
                  -- EFFECT_FOUND does not remove the independent requirement to resolve O.
                  AND NOT (i.operation='CLOSURE' AND EXISTS (
                    SELECT FROM closure_evidence_bindings l JOIN covered_order_evidence ce USING(evidence_id)
                    JOIN closure_dispatch_bindings b ON b.c_intent_id=l.c_intent_id
                    WHERE l.c_intent_id=i.intent_id AND ce.intent_id=b.o_intent_id AND ce.order_id=o.order_id
                      AND ce.status IN ('NO_EFFECT','EFFECT_FOUND') AND ce.closure_closed_at IS NOT NULL))
                  AND NOT EXISTS (SELECT 1 FROM covered_order_evidence e WHERE e.intent_id=i.intent_id AND e.order_id=o.order_id
                    AND (?::uuid IS NULL OR e.evidence_id=?)
                    AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                    AND e.evidence_hash IS NOT NULL AND e.operation=i.operation
                    AND (e.status<>'NO_EFFECT' OR (e.closure_closed_at IS NOT NULL AND e.closure_generation>=COALESCE(i.dispatch_generation,
                                        CASE WHEN i.dispatch_authorized_at IS NULL
                                          AND i.hash_schema_version<>'legacy-pre-v006' THEN i.issued_generation END))) AND (
                      (i.operation='RESERVE' AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id AND e.source_service='inventory-service' AND e.status IN ('RESERVED','REJECTED','NO_EFFECT'))
                      OR (i.operation='COMMIT' AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id AND e.source_service='inventory-service' AND e.status IN ('COMMITTED','NO_EFFECT'))
                      OR (i.operation IN ('RELEASE','UNDO_COMMIT') AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id AND e.source_service='inventory-service' AND e.status='RELEASED')
                      OR (i.operation='CANCEL' AND e.resource_id=o.order_id AND e.entity_id=o.order_id AND e.source_service='inventory-service' AND e.status='CANCELLATION_RECORDED')
                      OR (i.operation='CAPTURE' AND e.payment_attempt_id=i.payment_attempt_id
                          AND e.entity_id=i.payment_attempt_id::text AND e.source_service='payment-service' AND (e.status IN ('SUCCEEDED','NO_EFFECT')
                          OR (e.status='FAILED' AND e.payload->>'debitEvidence'='NO_DEBIT')))
                      OR (i.operation='REFUND' AND e.source_service='payment-service' AND e.status='SUCCEEDED')
                    ))
                ORDER BY i.created_at,i.intent_id LIMIT 1
                """, (rs, n) -> new IntentIdentity(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                sagaId, operation, operation, intentId, intentId, evidenceId, evidenceId).stream().findFirst();
    }

    private boolean hasOtherCaptureSuccess(Facts facts) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM verified_evidence e WHERE e.order_id=?
                    AND e.operation='CAPTURE' AND e.source_service='payment-service' AND e.status='SUCCEEDED'
                    AND e.evidence_hash IS NOT NULL AND e.payment_attempt_id IS DISTINCT FROM ?)
                """, Boolean.class, facts.orderId(), facts.attempt()));
    }

    private Optional<Proof> inventoryClosure(String orderId, Facts facts) {
        var commit = inventoryProof(orderId, facts.reservation(), "COMMIT", "COMMITTED");
        var undone = inventoryProof(orderId, facts.reservation(), "UNDO_COMMIT", "RELEASED");
        if (commit.isPresent()) {
            if (!"RELEASED".equals(facts.reservationStatus())) return Optional.empty();
            return undone.filter(u -> commit.get().commitId().equals(u.commitId()));
        }
        if ("COMMITTED".equals(facts.reservationStatus())) return Optional.empty();
        var released = inventoryProof(orderId, facts.reservation(), "RELEASE", "RELEASED");
        var cancelled = inventoryProof(orderId, orderId, "CANCEL", "CANCELLATION_RECORDED");
        var rejected = inventoryProof(orderId, facts.reservation(), "RESERVE", "REJECTED");
        return released.or(() -> cancelled).or(() -> rejected);
    }

    public Optional<EventData> terminal(String orderId, UUID token, long generation, String target) {
        var lock = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        return lock.flatMap(saga -> terminalLocked(orderId, saga, target));
    }

    public Optional<EventData> terminalContinuation(String orderId, UUID token, long generation,
            ContinuationBranch branch, Duration lockTimeout) {
        String target = switch (branch) {
            case FAILURE -> "FAILED";
            case EXPIRY -> "EXPIRED";
        };
        return lockCompensation(orderId, token, generation, lockTimeout)
                .filter(saga -> branch.name().equals(saga.branch()) && !"COMPENSATION_FAILED".equals(saga.status()))
                .flatMap(saga -> terminalLocked(orderId, saga, target));
    }

    private Optional<EventData> terminalLocked(String orderId, SagaPersistenceRepository.LockedSaga saga, String target) {
        var facts = facts(orderId);
        var proof = terminalProof(orderId, saga, facts, target);
        if (proof.isEmpty()) return Optional.empty();
        String timestampColumn = switch (target) {
            case "CONFIRMED" -> "confirmed_at";
            case "FAILED" -> "failed_at";
            case "EXPIRED" -> "expired_at";
            default -> throw new IllegalArgumentException("Unsupported terminal Order status");
        };
        requireOne(jdbc.update("UPDATE orders SET status=?," + timestampColumn + "=?,terminal_at=?,updated_at=?,"
                + "version=version+1 WHERE order_id=? AND version=? AND status=?",
                target, saga.now(), saga.now(), saga.now(), orderId, facts.version(), facts.status()));
        completeSaga(saga);
        return Optional.of(new EventData(facts.correlationId(), facts.failureReason(), saga.now().toInstant(),
                proof.get().command(), facts.version()+1));
    }

    private Optional<Proof> terminalProof(String orderId, SagaPersistenceRepository.LockedSaga saga, Facts facts,
            String target) {
        var captureResolution = persistence.captureResolution(saga.id());
        if (captureResolution.unresolved() || hasOpenObligations(orderId)
                || hasUnresolvedDispatch(saga.id()) || hasOtherCaptureSuccess(facts)) {
            return Optional.empty();
        }
        Optional<Proof> proof;
        if ("CONFIRMED".equals(target)) {
            if (!"SUCCESS".equals(saga.branch()) || !"PENDING".equals(facts.status())
                    || !facts.expiry().after(saga.now()) || facts.attempt() == null
                    || !facts.attempt().equals(facts.successfulAttempt()) || captureProof(orderId, facts, "SUCCEEDED").isEmpty()
                    || inventoryProof(orderId, facts.reservation(), "RELEASE", "RELEASED").isPresent()
                    || inventoryProof(orderId, facts.reservation(), "UNDO_COMMIT", "RELEASED").isPresent()
                    || inventoryProof(orderId, orderId, "CANCEL", "CANCELLATION_RECORDED").isPresent()) {
                return Optional.empty();
            }
            proof = inventoryProof(orderId, facts.reservation(), "COMMIT", "COMMITTED");
        } else {
            if (!("FAILED".equals(target) && "FAILURE".equals(saga.branch()) && "COMPENSATING".equals(facts.status())
                    || "EXPIRED".equals(target) && "EXPIRY".equals(saga.branch()) && "EXPIRING".equals(facts.status()))
                    || List.of("UNKNOWN", "IN_PROGRESS").contains(facts.legacyRefund())) return Optional.empty();
            var capture = captureProof(orderId, facts, "SUCCEEDED");
            if (facts.successfulAttempt() != null || "SUCCEEDED".equals(facts.legacyCapture()) || capture.isPresent()) {
                if (capture.isEmpty() || refundProof(orderId, facts).isEmpty()) return Optional.empty();
            } else if (facts.attempt() != null && !"NOT_STARTED".equals(facts.attemptStatus())
                    && captureResolution != SagaPersistenceRepository.CaptureResolution.NO_EFFECT
                    && captureProof(orderId, facts, "FAILED").filter(p -> "NO_DEBIT".equals(p.debit())).isEmpty()) {
                return Optional.empty();
            }
            proof = inventoryClosure(orderId, facts);
        }
        return proof;
    }

    private void completeSaga(SagaPersistenceRepository.LockedSaga saga) {
        requireOne(jdbc.update("""
                UPDATE sagas SET status='COMPLETED',current_operation=NULL,forward_dispatch_open=false,
                    claim_token=NULL,claimed_at=NULL,lease_until=NULL,completed_at=?,updated_at=?,version=version+1
                WHERE saga_id=? AND status<>'COMPLETED'
                """, saga.now(), saga.now(), saga.id()));
    }

    public void insertOutbox(UUID eventId, String type, String orderId, EventData event, String routing,
            String payload, String hash, String envelope) {
        var at = Timestamp.from(event.occurredAt());
        requireOne(jdbc.update("""
                INSERT INTO outbox_events(event_id,event_type,order_id,aggregate_id,aggregate_version,command_id,
                    correlation_id,occurred_at,payload,payload_hash,envelope,exchange_name,routing_key,next_attempt_at,created_at)
                VALUES (?,?,?,?,?,?,?,?,CAST(? AS jsonb),?,CAST(? AS jsonb),'row.events.v1',?,?,?)
                """, eventId, type, orderId, orderId, event.version(), event.commandId(), event.correlationId(), at,
                payload, hash, envelope, routing, at, at));
    }

    public boolean reopenForLateCapture(String orderId, UUID evidenceId) {
        var lock = persistence.lock(orderId);
        if (lock.isEmpty()) return false;
        var saga = lock.get();
        var facts = facts(orderId);
        if (!"EXPIRED".equals(facts.status()) || !"COMPLETED".equals(saga.status())
                || "LATE_REFUND".equals(saga.branch()) || facts.attempt() == null
                || (facts.successfulAttempt() != null && !facts.attempt().equals(facts.successfulAttempt()))) return false;
        if (refundProof(orderId, facts).isPresent()) return false;
        var result = persistence.applyCaptureEvidenceLocked(orderId, saga, evidenceId, true);
        if (result.isEmpty()) return false;
        String paymentId = result.get().paymentId();
        requireOne(jdbc.update("""
                UPDATE sagas SET status='COMPENSATING',branch='LATE_REFUND',current_operation='REFUND',
                    claim_token=NULL,claimed_at=NULL,lease_until=NULL,forward_dispatch_open=false,
                    completed_at=NULL,updated_at=?,version=version+1 WHERE saga_id=?
                """, saga.now(), saga.id()));
        requireOne(jdbc.update("""
                INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id,opened_at)
                VALUES (gen_random_uuid(),?,?,'PAYMENT_REFUND','payment-service',?,?)
                """, saga.id(), orderId, paymentId, saga.now()));
        insertLateRefundIntent(saga, orderId, paymentId);
        return true;
    }

    private void insertLateRefundIntent(SagaPersistenceRepository.LockedSaga saga, String orderId, String paymentId) {
        String key = "payment:refund:" + orderId + ":" + paymentId + ":v1";
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_intents WHERE saga_id=? AND operation='REFUND' AND idempotency_key=?)
                """, Boolean.class, saga.id(), key))) return;
        UUID intentId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        var payload = new java.util.TreeMap<String, String>();
        payload.put("commandId", commandId.toString());
        payload.put("intentId", intentId.toString());
        payload.put("operation", "REFUND");
        payload.put("orderId", orderId);
        payload.put("paymentId", paymentId);
        payload.put("reason", "LATE_CAPTURE");
        String canonical;
        try {
            canonical = json.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize late Refund intent", ex);
        }
        String hash = jdbc.queryForObject("SELECT encode(sha256(convert_to(?,'UTF8')),'hex')", String.class, canonical);
        persistence.insertIntent(saga, new SagaPersistenceRepository.Intent(intentId, "REFUND", commandId,
                key, canonical, hash, "canonical-v1"));
    }

    public boolean completeLateRefund(String orderId, UUID token, long generation) {
        var lock = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)
                && "LATE_REFUND".equals(s.branch()));
        if (lock.isEmpty()) return false;
        var saga = lock.get();
        var facts = facts(orderId);
        if (!"EXPIRED".equals(facts.status()) || hasOpenObligations(orderId)
                || captureProof(orderId, facts, "SUCCEEDED").isEmpty() || refundProof(orderId, facts).isEmpty()) return false;
        requireOne(jdbc.update("""
                UPDATE saga_steps SET status='SUCCEEDED',failure_class='NONE',last_error=NULL,
                    completed_at=COALESCE(completed_at,?),updated_at=?
                WHERE saga_id=? AND operation='REFUND' AND idempotency_key=? AND status<>'FAILED'
                """, saga.now(), saga.now(), saga.id(), "payment:refund:" + orderId + ":" + facts.paymentId() + ":v1"));
        completeSaga(saga);
        return true;
    }

    public record EventData(String correlationId, String reasonCode, java.time.Instant occurredAt, UUID commandId,
            long version) { }
}
