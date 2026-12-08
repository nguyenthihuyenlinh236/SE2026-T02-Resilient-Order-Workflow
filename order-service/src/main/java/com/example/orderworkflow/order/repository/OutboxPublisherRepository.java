package com.example.orderworkflow.order.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Persistence boundary for claiming and recording outcomes of canonical Outbox events. */
@Repository
public class OutboxPublisherRepository {
    private static final RowMapper<OutboxClaim> CLAIM_MAPPER = OutboxPublisherRepository::mapClaim;

    private final JdbcTemplate jdbc;

    public OutboxPublisherRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims due canonical events in one short database transaction. The attempt and next retry time
     * are reserved before network I/O so a process crash cannot reset retry progress.
     * Each event receives its own fence.
     */
    @Transactional
    public List<OutboxClaim> claimDueBatch(int batchSize, Duration leaseDuration) {
        return claimDueBatch(batchSize, leaseDuration, RetryPolicy.defaults());
    }

    /** Claims with the same configured policy supplied when recording failures. */
    @Transactional
    public List<OutboxClaim> claimDueBatch(int batchSize, Duration leaseDuration, RetryPolicy policy) {
        if (batchSize < 1) throw new IllegalArgumentException("batchSize must be positive");
        requirePositive(leaseDuration, "leaseDuration");
        if (policy == null) throw new IllegalArgumentException("policy is required");
        Long[] retryDelays = policy.delaysInMillis();

        return jdbc.query("""
                WITH claimable AS (
                    SELECT event_id, claim_token IS NOT NULL AS recovered_claim
                    FROM outbox_events
                    WHERE publish_status = 'NEW'
                      AND aggregate_version IS NOT NULL
                      AND envelope IS NOT NULL
                      AND exchange_name IS NOT NULL
                      AND routing_key IS NOT NULL
                      AND next_attempt_at <= clock_timestamp()
                      AND (claim_token IS NULL OR lease_until <= clock_timestamp())
                    ORDER BY next_attempt_at, created_at, event_id
                    FOR UPDATE SKIP LOCKED
                    LIMIT ?
                ), claim_timing AS (
                    SELECT event_id, recovered_claim, clock_timestamp() AS claimed_at
                    FROM claimable
                )
                UPDATE outbox_events AS event
                SET claim_token = gen_random_uuid(),
                    lease_until = claim_timing.claimed_at + (?::double precision * interval '1 millisecond'),
                    attempt_count = event.attempt_count + 1,
                    next_attempt_at = claim_timing.claimed_at
                        + ((?::bigint[])[LEAST(event.attempt_count + 1, ?)] * interval '1 millisecond')
                FROM claim_timing
                WHERE event.event_id = claim_timing.event_id
                RETURNING event.event_id, event.event_type, event.order_id, event.aggregate_version,
                    event.command_id, event.correlation_id, event.occurred_at,
                    event.payload::text AS payload_json, event.payload_hash,
                    event.envelope::text AS envelope_json, event.exchange_name, event.routing_key,
                    event.claim_token, event.lease_until, event.attempt_count, claim_timing.recovered_claim
                """, statement -> {
                    statement.setInt(1, batchSize);
                    statement.setLong(2, leaseDuration.toMillis());
                    statement.setObject(3, retryDelays);
                    statement.setInt(4, retryDelays.length);
                }, CLAIM_MAPPER);
    }

    /** Records a valid broker ACK only when it was not returned and routing matched. */
    @Transactional
    public boolean markPublished(OutboxClaim claim, PublishResult result) {
        if (claim == null || result == null || !result.confirmedAndRouted()) return false;

        return jdbc.update("""
                UPDATE outbox_events
                SET publish_status = 'PUBLISHED', published_at = clock_timestamp(),
                    claim_token = NULL, lease_until = NULL, last_error = NULL
                WHERE event_id = ? AND publish_status = 'NEW'
                  AND claim_token = ? AND lease_until > clock_timestamp()
                  AND aggregate_version IS NOT NULL
                """, claim.eventId(), claim.claimToken()) == 1;
    }

    /**
     * Persists a safe error code and the next retry time. Error details must not contain payloads,
     * credentials, or other message data. A stale/expired claim cannot change the event.
     */
    @Transactional
    public boolean recordFailure(OutboxClaim claim, String safeErrorCode, RetryPolicy policy) {
        if (claim == null) return false;
        if (safeErrorCode == null || !safeErrorCode.matches("[A-Z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("safeErrorCode must be a bounded classification code");
        }
        if (policy == null) throw new IllegalArgumentException("policy is required");
        Duration delay = policy.delayAfterAttempt(claim.attemptCount());
        return jdbc.update("""
                UPDATE outbox_events
                SET next_attempt_at = GREATEST(next_attempt_at,
                        clock_timestamp() + (?::double precision * interval '1 millisecond')),
                    last_error = ?, claim_token = NULL, lease_until = NULL
                WHERE event_id = ? AND publish_status = 'NEW'
                  AND claim_token = ? AND lease_until > clock_timestamp()
                  AND aggregate_version IS NOT NULL
                """, delay.toMillis(), safeErrorCode, claim.eventId(), claim.claimToken()) == 1;
    }

    private static OutboxClaim mapClaim(ResultSet row, int rowNumber) throws SQLException {
        Timestamp occurredAt = row.getTimestamp("occurred_at");
        Timestamp leaseUntil = row.getTimestamp("lease_until");
        return new OutboxClaim(
                row.getObject("event_id", UUID.class),
                row.getString("event_type"),
                row.getString("order_id"),
                row.getLong("aggregate_version"),
                row.getObject("command_id", UUID.class),
                row.getString("correlation_id"),
                occurredAt.toInstant(),
                row.getString("payload_json"),
                row.getString("payload_hash").trim(),
                row.getString("envelope_json"),
                row.getString("exchange_name"),
                row.getString("routing_key"),
                row.getObject("claim_token", UUID.class),
                leaseUntil.toInstant(),
                row.getInt("attempt_count"),
                row.getBoolean("recovered_claim"));
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative() || value.toMillis() < 1) {
            throw new IllegalArgumentException(name + " must be at least one millisecond");
        }
    }

    public record OutboxClaim(
            UUID eventId,
            String eventType,
            String orderId,
            long aggregateVersion,
            UUID commandId,
            String correlationId,
            Instant occurredAt,
            String payloadJson,
            String payloadHash,
            String envelopeJson,
            String exchangeName,
            String routingKey,
            UUID claimToken,
            Instant leaseUntil,
            int attemptCount,
            boolean recoveredClaim) { }

    /** Broker callback summary consumed by the persistence boundary. */
    public record PublishResult(boolean confirmed, boolean returned, boolean routingMatched) {
        boolean confirmedAndRouted() {
            return confirmed && !returned && routingMatched;
        }
    }

    /** Retry intervals after attempts 1..7, then the persistent background interval. */
    public record RetryPolicy(List<Duration> backoff, Duration backgroundInterval) {
        public RetryPolicy {
            if (backoff == null || backoff.isEmpty() || backoff.stream().anyMatch(
                    delay -> delay == null || delay.isZero() || delay.isNegative() || delay.toMillis() < 1)) {
                throw new IllegalArgumentException("backoff must contain positive intervals");
            }
            requirePositive(backgroundInterval, "backgroundInterval");
            backoff = List.copyOf(new ArrayList<>(backoff));
        }

        public static RetryPolicy defaults() {
            return new RetryPolicy(List.of(
                    Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                    Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32),
                    Duration.ofSeconds(60)), Duration.ofSeconds(60));
        }

        private Long[] delaysInMillis() {
            return Stream.concat(backoff.stream(), Stream.of(backgroundInterval))
                    .map(Duration::toMillis).toArray(Long[]::new);
        }

        public Duration delayAfterAttempt(int attemptCount) {
            if (attemptCount < 1) throw new IllegalArgumentException("attemptCount must be positive");
            return attemptCount <= backoff.size() ? backoff.get(attemptCount - 1) : backgroundInterval;
        }
    }
}
