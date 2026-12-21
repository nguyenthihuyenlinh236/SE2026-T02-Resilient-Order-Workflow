package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCandidate;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Advisory foreign-lease discovery. Claim and retry-slot guards remain in the durable repository. */
public class OrdinaryRecoveryDiscovery {
    static final String FENCE = "SELECT step_id FROM saga_steps ORDER BY step_id DESC LIMIT 1";
    private static final String CHUNK = """
            WITH page AS MATERIALIZED (
                SELECT step_id,saga_id,intent_id,status,retry_revision,retry_generation,retry_branch,
                       retry_in_flight,retry_waiter,retry_phase,next_attempt_at,next_query_at
                FROM saga_steps WHERE %s ORDER BY step_id LIMIT ?
            ), db AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at)
            SELECT page.*,s.order_id,s.generation,s.branch,s.lease_until,db.sampled_at,
                   CASE WHEN page.retry_revision IS NULL
                           OR page.status NOT IN ('NOT_STARTED','IN_PROGRESS','UNKNOWN')
                           OR s.status='COMPLETED'
                           OR page.retry_generation>s.generation
                           OR page.retry_branch IS DISTINCT FROM s.branch
                           OR s.claim_token IS NULL
                           OR o.status NOT IN ('PENDING','EXPIRING','COMPENSATING','COMPENSATION_FAILED')
                           OR (o.status='PENDING' AND o.expire_at<=GREATEST(db.sampled_at,s.lease_until))
                        THEN 'SKIP'
                        WHEN (page.retry_in_flight IS NOT NULL OR page.retry_waiter IS NOT NULL
                              OR (page.retry_phase IS NOT NULL AND
                                 (page.retry_generation<>s.generation OR s.lease_until<=db.sampled_at
                                  OR COALESCE(page.next_attempt_at,page.next_query_at)<=db.sampled_at)))
                             AND s.lease_until<=db.sampled_at THEN 'READY'
                        WHEN s.lease_until>db.sampled_at
                             AND (page.retry_in_flight IS NOT NULL OR page.retry_waiter IS NOT NULL
                                  OR page.retry_phase IS NOT NULL) THEN 'FUTURE'
                        ELSE 'SKIP' END AS advisory
            FROM page JOIN sagas s USING (saga_id) JOIN orders o ON o.order_id=s.order_id CROSS JOIN db
            ORDER BY page.step_id
            """;
    static final String START = CHUNK.formatted("step_id <= ?");
    static final String RESUME = CHUNK.formatted("step_id > ? AND step_id <= ?");

    private final JdbcTemplate jdbc;

    public OrdinaryRecoveryDiscovery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Hint(UUID stepId, RecoveryCandidate candidate, Duration waitForLease) {}

    @Transactional(readOnly = true, timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public UUID fence() {
        return jdbc.query(FENCE, (rs, row) -> rs.getObject(1, UUID.class)).stream().findFirst().orElse(null);
    }

    @Transactional(readOnly = true, timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public List<Hint> chunk(UUID after, UUID fence, int limit) {
        if (fence == null || limit < 1 || limit > 20) {
            throw new IllegalArgumentException("Invalid recovery discovery fence or limit");
        }
        Object[] parameters = after == null ? new Object[] {fence, limit} : new Object[] {after, fence, limit};
        return jdbc.query(after == null ? START : RESUME, (rs, row) -> {
            UUID stepId = rs.getObject("step_id", UUID.class);
            String classification = rs.getString("advisory");
            if ("SKIP".equals(classification)) return new Hint(stepId, null, Duration.ZERO);
            var candidate = new RecoveryCandidate(new RecoveryCursor(rs.getObject("saga_id", UUID.class), stepId),
                    rs.getString("order_id"), rs.getObject("intent_id", UUID.class), rs.getString("branch"),
                    rs.getString("status"), rs.getLong("retry_revision"), rs.getLong("retry_generation"),
                    rs.getLong("generation"));
            var delay = "FUTURE".equals(classification)
                    ? Duration.between(rs.getObject("sampled_at", OffsetDateTime.class),
                            rs.getObject("lease_until", OffsetDateTime.class)) : Duration.ZERO;
            return new Hint(stepId, candidate, delay);
        }, parameters);
    }
}
