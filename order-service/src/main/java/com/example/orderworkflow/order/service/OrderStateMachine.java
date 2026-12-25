package com.example.orderworkflow.order.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.OrderStateRepository.EventData;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class OrderStateMachine {
    public enum Transition { APPLIED, REJECTED }

    private final OrderStateRepository repository;
    private final ObjectMapper json;

    public OrderStateMachine(OrderStateRepository repository, ObjectMapper json) {
        this.repository = repository;
        this.json = json;
    }

    @Transactional
    public void recordReservation(String orderId, UUID token, long generation, String status, boolean verified, String unknownOperation) {
        require(status, "NOT_CREATED", "RESERVED", "COMMITTED", "RELEASED", "REJECTED", "UNKNOWN");
        if (("UNKNOWN".equals(status)) != (unknownOperation != null))
            throw new IllegalArgumentException("UNKNOWN reservation requires its operation");
        if ("UNKNOWN".equals(status) && verified)
            throw new IllegalArgumentException("UNKNOWN reservation cannot be verified");
        if (("NOT_CREATED".equals(status) || "RESERVED".equals(status)
                || "COMMITTED".equals(status) || "RELEASED".equals(status) || "REJECTED".equals(status)) && !verified)
            throw new IllegalArgumentException("Definitive reservation result must be verified");
        if (repository.saveReservation(orderId, token, generation, status, verified, unknownOperation) != 1)
            throw new IllegalStateException("Reservation result is stale or Order is terminal");
    }

    @Transactional
    public boolean applyReservationEvidence(String orderId, UUID token, long generation, UUID evidenceId) {
        return repository.applyReservationEvidence(orderId, token, generation, evidenceId);
    }

    @Transactional
    public void recordCapture(String orderId, UUID token, long generation, String resultOrderId, String paymentId, String status,
            boolean verified, BigDecimal amount, String currency) {
        require(status, "NOT_STARTED", "IN_PROGRESS", "SUCCEEDED", "FAILED", "UNKNOWN");
        if (verified && "SUCCEEDED".equals(status)
                && (paymentId == null || amount == null || currency == null))
            throw new IllegalArgumentException("Verified capture requires payment, amount and currency");
        if (("SUCCEEDED".equals(status) || "FAILED".equals(status)) && !verified)
            throw new IllegalArgumentException("Definitive capture result must be verified");
        if ("UNKNOWN".equals(status) && verified)
            throw new IllegalArgumentException("UNKNOWN capture cannot be verified");
        if (repository.saveCapture(orderId, token, generation, resultOrderId, paymentId, status, verified, amount, currency) != 1)
            throw new IllegalStateException("Capture result is mismatched or stale");
    }

    @Transactional
    public void recordRefund(String orderId, UUID token, long generation, String refundId, String status, boolean verified) {
        require(status, "NOT_REQUIRED", "NOT_STARTED", "IN_PROGRESS", "SUCCEEDED", "FAILED", "UNKNOWN");
        if (("SUCCEEDED".equals(status) || "FAILED".equals(status)) && !verified)
            throw new IllegalArgumentException("Definitive refund result must be verified");
        if ("UNKNOWN".equals(status) && verified)
            throw new IllegalArgumentException("UNKNOWN refund cannot be verified");
        if (repository.saveRefund(orderId, token, generation, refundId, status, verified) != 1)
            throw new IllegalStateException("Refund result is stale");
    }

    @Transactional
    public Transition confirm(String orderId, UUID token, long generation) {
        return terminal(orderId, token, generation, "CONFIRMED", "OrderConfirmed", "confirmedAt", "order.confirmed.v1");
    }

    @Transactional
    public Transition startCompensation(String orderId, UUID token, long generation, String reasonCode) {
        require(reasonCode, "INVENTORY_REJECTED", "PAYMENT_FAILED");
        return repository.startCompensation(orderId, token, generation, reasonCode) == 1
                ? Transition.APPLIED : rejected(orderId);
    }

    @Transactional
    public Transition compensationFailed(String orderId, UUID token, long generation) {
        return repository.markCompensationFailed(orderId, token, generation) == 1 ? Transition.APPLIED : rejected(orderId);
    }

    @Transactional
    public Transition retryCompensation(String orderId, UUID token, long generation) {
        return repository.retryCompensation(orderId, token, generation) == 1 ? Transition.APPLIED : rejected(orderId);
    }

    @Transactional
    public Transition fail(String orderId, UUID token, long generation) {
        return terminal(orderId, token, generation, "FAILED", "OrderFailed", "failedAt", "order.failed.v1");
    }

    @Transactional
    public UUID claimExpired(String orderId) {
        var claim = initialExpiryClaim(orderId);
        return claim == null ? null : claim.token();
    }

    /** Returns the initial expiry authority after the enclosing Spring proxy commits it. */
    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Claim claimExpiredWithAuthority(String orderId) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Full TTL claim requires its own Order transaction");
        }
        return initialExpiryClaim(orderId);
    }

    private Claim initialExpiryClaim(String orderId) {
        return repository.claimExpired(orderId, null, null, Duration.ofSeconds(30));
    }

    /** Switches a live holder to expiry and returns its replacement authority, or null on denial. */
    @Transactional
    public Claim claimExpired(String orderId, UUID token, long generation) {
        return repository.claimExpired(orderId, token, generation, Duration.ofSeconds(30));
    }

    @Transactional
    public UUID takeOverExpired(String orderId, UUID oldToken, long observedGeneration) {
        var claim = replaceExpiredClaim(orderId, oldToken, observedGeneration);
        return claim == null ? null : claim.token();
    }

    /** Returns replacement authority after the Spring proxy commits the takeover. */
    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Claim takeOverExpiredWithAuthority(String orderId, UUID oldToken, long observedGeneration) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Full expiry takeover requires its own Order transaction");
        }
        return replaceExpiredClaim(orderId, oldToken, observedGeneration);
    }

    private Claim replaceExpiredClaim(String orderId, UUID oldToken, long observedGeneration) {
        return repository.takeOverExpiredWithAuthority(
                orderId, oldToken, observedGeneration, UUID.randomUUID(), Duration.ofSeconds(30));
    }

    @Transactional
    public Transition expire(String orderId, UUID token, long generation) {
        return terminal(orderId, token, generation, "EXPIRED", "OrderExpired", "expiredAt", "order.expired.v1");
    }

    @Transactional
    public boolean reopenLateCapture(String orderId, UUID evidenceId) {
        return repository.reopenForLateCapture(orderId, evidenceId);
    }

    @Transactional
    public boolean completeLateRefund(String orderId, UUID token, long generation) {
        return repository.completeLateRefund(orderId, token, generation);
    }

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Transition finishCompensationContinuation(String orderId, UUID token, long generation,
            ContinuationBranch branch, Duration lockTimeout) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Compensation terminal requires its own Order transaction");
        }
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        var result = repository.terminalContinuation(orderId, token, generation, branch, lockTimeout);
        return switch (branch) {
            case FAILURE -> terminalOutbox(orderId, result, "FAILED", "OrderFailed", "failedAt", "order.failed.v1");
            case EXPIRY -> terminalOutbox(orderId, result, "EXPIRED", "OrderExpired", "expiredAt", "order.expired.v1");
        };
    }

    private Transition terminal(String orderId, UUID token, long generation, String status,
            String eventType, String timestampField, String routing) {
        return terminalOutbox(orderId, repository.terminal(orderId, token, generation, status),
                status, eventType, timestampField, routing);
    }

    private Transition terminalOutbox(String orderId, Optional<EventData> result, String status,
            String eventType, String timestampField, String routing) {
        if (result.isEmpty()) return rejected(orderId);
        var event = result.get();
        var id = UUID.randomUUID();
        var body = new TreeMap<String, Object>();
        body.put("orderId", orderId);
        body.put("status", status);
        if ("FAILED".equals(status)) {
            if (event.reasonCode() == null) throw new IllegalStateException("OrderFailed reason is missing");
            body.put("reasonCode", event.reasonCode());
        }
        body.put(timestampField, event.occurredAt().toString());
        // Terminal v1 payload has only fixed ASCII keys and validated string fields.
        // Lexical key order and compact Jackson serialization give its canonical bytes.
        var payload = serialize(body);
        var hash = sha256(payload);
        var envelope = new TreeMap<String, Object>();
        envelope.put("eventId", id.toString());
        envelope.put("aggregateId", orderId);
        envelope.put("aggregateVersion", event.version());
        envelope.put("commandId", event.commandId() == null ? null : event.commandId().toString());
        envelope.put("correlationId", event.correlationId());
        envelope.put("schemaVersion", 1);
        envelope.put("eventType", eventType);
        envelope.put("occurredAt", event.occurredAt().toString());
        envelope.put("producer", "order-service");
        envelope.put("payloadHash", hash);
        envelope.put("payload", body);
        repository.insertOutbox(id, eventType, orderId, event, routing, payload, hash, serialize(envelope));
        return Transition.APPLIED;
    }

    private String serialize(Object value) {
        try { return json.writer().without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Canonical terminal event could not be serialized", ex);
        }
    }

    private Transition rejected(String orderId) {
        repository.status(orderId).orElseThrow(() -> new IllegalArgumentException("Order does not exist"));
        return Transition.REJECTED;
    }

    private static void require(String value, String... allowed) {
        for (String item : allowed) if (item.equals(value)) return;
        throw new IllegalArgumentException("Unsupported state: " + value);
    }

    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }
}
