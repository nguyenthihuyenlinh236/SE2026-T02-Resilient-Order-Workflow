package com.example.orderworkflow.payment.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Database-only delivery transitions for the experimental Payment profile. */
@Repository
public class PaymentEvidenceDeliveryClaims {
    public enum Action { POST, GET }
    public enum PostDisposition { ACCEPTED, DUPLICATE, STALE }
    public enum Failure {
        LOCAL_PROOF_MISMATCH, POST_INVALID_REQUEST, POST_UNAUTHENTICATED, POST_FORBIDDEN,
        POST_BINDING_NOT_FOUND, POST_CONFLICT, POST_UNCERTAIN, GET_UNCONFIRMED, GET_INVALID_PROOF, GET_CLIENT_ERROR
    }

    public enum Queue {
        DUE("""
                SELECT delivery_id FROM payment_evidence_delivery
                WHERE state = 'PENDING' AND next_attempt_at <= statement_timestamp()
                ORDER BY next_attempt_at, delivery_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """),
        EXPIRED("""
                SELECT delivery_id FROM payment_evidence_delivery
                WHERE state = 'IN_FLIGHT' AND lease_until <= statement_timestamp()
                ORDER BY lease_until, delivery_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """);

        private final String select;

        Queue(String select) { this.select = select; }
    }

    public record Claim(UUID deliveryId, UUID token, String correlationId, Action action,
            long attemptCount, Instant leaseUntil) {}

    private final JdbcTemplate jdbc;

    public PaymentEvidenceDeliveryClaims(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Callers can alternate the preferred queue on each poll so reclaim cannot starve. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public Optional<Claim> claimNext(Queue preferred) {
        return claim(preferred).or(() -> claim(preferred == Queue.DUE ? Queue.EXPIRED : Queue.DUE));
    }

    private Optional<Claim> claim(Queue queue) {
        return jdbc.queryForList(queue.select, UUID.class).stream().findFirst().flatMap(deliveryId -> {
            UUID token = UUID.randomUUID();
            return jdbc.query("""
                    WITH time_sample AS (SELECT clock_timestamp() AS now)
                    UPDATE payment_evidence_delivery d
                    SET state = 'IN_FLIGHT', next_attempt_at = NULL, claim_token = ?,
                        last_attempt_at = t.now, lease_until = t.now + interval '15 seconds',
                        attempt_count = d.attempt_count + 1
                    FROM time_sample t
                    WHERE d.delivery_id = ?
                      AND ((d.state = 'PENDING' AND d.next_attempt_at <= t.now)
                        OR (d.state = 'IN_FLIGHT' AND d.lease_until <= t.now))
                    RETURNING d.correlation_id, d.next_action, d.attempt_count, d.lease_until
                    """, (rs, row) -> new Claim(deliveryId, token, rs.getString("correlation_id"),
                            Action.valueOf(rs.getString("next_action")), rs.getLong("attempt_count"),
                            rs.getObject("lease_until", OffsetDateTime.class).toInstant()), token, deliveryId)
                    .stream().findFirst();
        });
    }

    /** Persist a validated POST receipt while the claim still owns the row. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public boolean completePost(Claim claim, PostDisposition disposition, Instant receivedAt) {
        return complete(claim, Action.POST, disposition.name(), receivedAt);
    }

    /** Persist confirmation after an exact same-source GET match. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public boolean completeGet(Claim claim, Instant receivedAt) {
        return complete(claim, Action.GET, null, receivedAt);
    }

    private boolean complete(Claim claim, Action action, String disposition, Instant receivedAt) {
        if (claim.action() != action || !lockClaim(claim)) {
            return false;
        }
        // Sample the database clock after any wait for the row lock.
        return jdbc.update("""
                WITH time_sample AS (SELECT clock_timestamp() AS now)
                UPDATE payment_evidence_delivery d
                SET state = 'DELIVERED', next_action = NULL, claim_token = NULL, lease_until = NULL,
                    completed_at = t.now, confirmation_source = ?, receipt_disposition = ?,
                    receipt_received_at = ?, last_failure_code = NULL
                FROM time_sample t
                WHERE d.delivery_id = ? AND d.state = 'IN_FLIGHT' AND d.claim_token = ?
                  AND d.lease_until > t.now AND d.next_action = ?
                """, action.name(), disposition, Timestamp.from(receivedAt), claim.deliveryId(), claim.token(),
                action.name()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public boolean retry(Claim claim, Action nextAction, Failure failure) {
        if (!lockClaim(claim)) return false;
        return jdbc.update("""
                WITH time_sample AS (SELECT clock_timestamp() AS now)
                UPDATE payment_evidence_delivery d
                SET state = 'PENDING', next_action = ?, claim_token = NULL, lease_until = NULL,
                    next_attempt_at = t.now + CASE d.attempt_count
                        WHEN 1 THEN interval '1 second' WHEN 2 THEN interval '2 seconds' ELSE interval '4 seconds' END,
                    last_failure_code = ?
                FROM time_sample t
                WHERE d.delivery_id = ? AND d.state = 'IN_FLIGHT' AND d.claim_token = ?
                  AND d.lease_until > t.now AND d.next_action = ?
                """, nextAction.name(), failure.name(), claim.deliveryId(), claim.token(), claim.action().name()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public boolean hold(Claim claim, Failure failure) {
        if (!lockClaim(claim)) return false;
        return jdbc.update("""
                UPDATE payment_evidence_delivery SET state = 'HELD', claim_token = NULL, lease_until = NULL,
                    last_failure_code = ?
                WHERE delivery_id = ? AND state = 'IN_FLIGHT' AND claim_token = ?
                  AND lease_until > clock_timestamp() AND next_action = ?
                """, failure.name(), claim.deliveryId(), claim.token(), claim.action().name()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, timeout = 1)
    public Optional<String> findState(UUID deliveryId) {
        return jdbc.queryForList("SELECT state FROM payment_evidence_delivery WHERE delivery_id = ?", String.class, deliveryId)
                .stream().findFirst();
    }

    private boolean lockClaim(Claim claim) {
        return !jdbc.queryForList("""
                SELECT delivery_id FROM payment_evidence_delivery
                WHERE delivery_id = ? AND state = 'IN_FLIGHT' AND claim_token = ? AND next_action = ?
                FOR UPDATE
                """, UUID.class, claim.deliveryId(), claim.token(), claim.action().name()).isEmpty();
    }
}
