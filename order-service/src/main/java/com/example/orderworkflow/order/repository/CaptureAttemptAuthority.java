package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** A committed snapshot of a Capture binding. The destination still needs its own Gate decision. */
@Repository
public class CaptureAttemptAuthority {
    private static final Logger log = LoggerFactory.getLogger(CaptureAttemptAuthority.class);

    public record Binding(UUID intentId, UUID commandId, UUID obligationId, UUID attemptId,
            String orderId, String ownerPrincipalId, int ordinal, String payloadHash) { }

    private record Snapshot(Binding binding, String operation, String hashVersion, String intentStatus,
            String payload, boolean consistent, boolean validWindow, boolean consent, boolean current,
            boolean hasDispatch, boolean dispatchComplete, boolean currentDispatch, BigDecimal amount, String currency) { }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final String statementTimeout;

    public CaptureAttemptAuthority(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager transactions,
            @Value("${order.capture-authority.statement-timeout:1s}") Duration timeout,
            @Value("${order.capture-authority.transaction-timeout-seconds:2}") int transactionSeconds) {
        this.jdbc = jdbc;
        this.json = json;
        if (timeout.toMillis() < 1 || transactionSeconds < 1) {
            throw new IllegalArgumentException("Capture authority timeouts must be positive");
        }
        statementTimeout = timeout.toMillis() + "ms";
        transaction = new TransactionTemplate(transactions);
        transaction.setReadOnly(true);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(transactionSeconds);
    }

    public Binding read(UUID intentId, UUID commandId) {
        try {
            return transaction.execute(status -> lookup(intentId, commandId));
        } catch (DataAccessException | TransactionException unavailable) {
            log.warn("Capture authority lookup unavailable intentId={} failureType={}", intentId,
                    unavailable.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private Binding lookup(UUID intentId, UUID commandId) {
        jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, statementTimeout);
        // One MVCC statement evaluates identities, the latest SEND journal and the admission window together.
        var rows = jdbc.query("""
                WITH db_clock AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at)
                SELECT i.intent_id,i.command_id,p.obligation_id,i.payment_attempt_id,o.order_id,
                    o.owner_principal_id,a.ordinal,i.payload_hash,i.operation,i.hash_schema_version,i.status,
                    i.request_payload::text,o.total_amount,o.currency,
                    COALESCE(a.attempt_id IS NOT NULL AND a.intent_id=i.intent_id AND a.command_id=i.command_id
                        AND a.payload_hash=i.payload_hash AND a.hash_schema_version=i.hash_schema_version
                        AND a.idempotency_key=i.idempotency_key
                        AND i.idempotency_key=('payment:capture:' || p.obligation_id || ':' || a.attempt_id || ':v1')
                        AND p.order_id=o.order_id AND p.owner_principal_id=o.owner_principal_id
                        AND a.amount=o.total_amount AND a.currency=o.currency AND a.ordinal>0,false) AS consistent,
                    COALESCE(o.status='PENDING' AND s.status<>'COMPLETED' AND s.branch='SUCCESS'
                        AND s.forward_dispatch_open AND o.expire_at>db_clock.sampled_at
                        AND s.lease_until>db_clock.sampled_at AND s.claim_token IS NOT NULL,false) AS valid_window,
                    o.consent_status='VERIFIED' AND o.owner_principal_id IS NOT NULL
                        AND o.payment_method='MOCK_ACCOUNT' AND o.payment_consent_reference IS NOT NULL
                        AND o.payment_consent_at IS NOT NULL AS consent,
                    p.current_attempt_id=a.attempt_id AND p.successful_attempt_id IS NULL
                        AND p.status='OPEN' AND a.status='NOT_STARTED' AS current,
                    i.dispatch_generation IS NOT NULL OR i.dispatch_authorized_at IS NOT NULL
                        OR i.status='DISPATCH_AUTHORIZED' AS has_dispatch,
                    i.dispatch_generation IS NOT NULL AND i.dispatch_authorized_at IS NOT NULL AND EXISTS (
                        SELECT 1 FROM saga_steps st JOIN saga_attempts send ON send.step_id=st.step_id
                        WHERE st.intent_id=i.intent_id AND st.saga_id=s.saga_id AND st.operation=i.operation
                          AND st.command_id=i.command_id AND st.payload_hash=i.payload_hash
                          AND st.idempotency_key=i.idempotency_key AND send.kind='SEND'
                          AND send.started_at=i.dispatch_authorized_at AND send.sequence_no=st.attempt_count
                    ) AS dispatch_complete,
                    i.dispatch_generation=s.generation AS current_dispatch
                FROM saga_intents i JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                LEFT JOIN payment_attempts a ON a.attempt_id=i.payment_attempt_id
                LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id
                CROSS JOIN db_clock
                WHERE i.intent_id=?
                """, (rs, n) -> new Snapshot(
                        new Binding(rs.getObject("intent_id", UUID.class), rs.getObject("command_id", UUID.class),
                                rs.getObject("obligation_id", UUID.class), rs.getObject("payment_attempt_id", UUID.class),
                                rs.getString("order_id"), rs.getString("owner_principal_id"),
                                rs.getInt("ordinal"), rs.getString("payload_hash")),
                        rs.getString("operation"), rs.getString("hash_schema_version"), rs.getString("status"),
                        rs.getString("request_payload"), rs.getBoolean("consistent"), rs.getBoolean("valid_window"),
                        rs.getBoolean("consent"), rs.getBoolean("current"), rs.getBoolean("has_dispatch"),
                        rs.getBoolean("dispatch_complete"), rs.getBoolean("current_dispatch"),
                        rs.getBigDecimal("total_amount"), rs.getString("currency")), intentId);
        if (rows.isEmpty() || !"CAPTURE".equals(rows.get(0).operation())) {
            throw new OrderException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Capture binding not found");
        }
        var row = rows.get(0);
        var binding = row.binding();
        if (!commandId.equals(binding.commandId()) || !"canonical-v1".equals(row.hashVersion())) throw denied();
        if (!row.consistent() || !payloadMatches(row) || row.hasDispatch() && !row.dispatchComplete()) {
            log.warn("Capture authority integrity mismatch intentId={}", intentId);
            throw unavailable();
        }
        if (!row.validWindow() || !row.consent() || !row.current() || !row.currentDispatch()
                || !"DISPATCH_AUTHORIZED".equals(row.intentStatus())) throw denied();
        return binding;
    }

    private boolean payloadMatches(Snapshot row) {
        var b = row.binding();
        try {
            var payload = CanonicalJson.object(json, row.payload().getBytes(StandardCharsets.UTF_8));
            var amount = payload.path("amount");
            return payload.size() == 9 && "CAPTURE".equals(text(payload, "operation"))
                    && b.intentId().toString().equals(text(payload, "intentId"))
                    && b.commandId().toString().equals(text(payload, "commandId"))
                    && b.obligationId().toString().equals(text(payload, "obligationId"))
                    && b.attemptId().toString().equals(text(payload, "attemptId"))
                    && b.orderId().equals(text(payload, "orderId"))
                    && Objects.equals(b.ownerPrincipalId(), text(payload, "ownerPrincipalId"))
                    && row.currency().equals(text(payload, "currency"))
                    && amount.isTextual() && amount.textValue().matches("[0-9]+(\\.[0-9]+)?")
                    && row.amount().compareTo(new BigDecimal(amount.textValue())) == 0
                    && b.payloadHash().equals(CanonicalJson.sha256(payload));
        } catch (IOException | IllegalArgumentException malformed) {
            return false;
        }
    }

    private static String text(JsonNode payload, String field) {
        return payload.path(field).textValue();
    }

    private static OrderException denied() {
        return new OrderException(409, "CAPTURE_AUTHORITY_DENIED", "Capture binding is not admitted");
    }

    private static OrderException unavailable() {
        return new OrderException(503, "SERVICE_UNAVAILABLE", "Capture binding unavailable");
    }
}
