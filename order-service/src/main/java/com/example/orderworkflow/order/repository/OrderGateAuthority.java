package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/** Order authority only. The future HTTP adapter must supply the verified service caller. */
@Service
public class OrderGateAuthority {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern CORRELATION = Pattern.compile("[\\x21-\\x7E]{1,128}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final List<String> OPERATIONS = List.of(
            "RESERVE", "COMMIT", "RELEASE", "CANCEL", "UNDO_COMMIT", "CAPTURE", "REFUND", "CLOSURE");

    private final JdbcTemplate jdbc;
    private final SagaPersistenceRepository persistence;
    private final OrderStateRepository orders;
    private final ObjectMapper json;
    private final long lockTimeoutMillis;
    private final long statementTimeoutMillis;

    public OrderGateAuthority(JdbcTemplate jdbc, SagaPersistenceRepository persistence, OrderStateRepository orders,
            ObjectMapper json, @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout,
            @Value("${order.gate.statement-timeout:0ms}") Duration statementTimeout) {
        this.jdbc = jdbc;
        this.persistence = persistence;
        this.orders = orders;
        this.json = json;
        lockTimeoutMillis = lockTimeout.toMillis();
        if (statementTimeout.isNegative()) throw new IllegalArgumentException("Gate statement timeout cannot be negative");
        statementTimeoutMillis = statementTimeout.toMillis();
        if (lockTimeoutMillis < 1) throw new IllegalArgumentException("Gate lock timeout must be positive");
    }

    public record Invocation(UUID invocationId, String orderId, UUID intentId, String operation, UUID commandId,
            String targetTransactionId, UUID attemptId, String payloadHash, UUID claimToken, long generation,
            String destinationService) {
        @Override
        public String toString() {
            return "GateInvocation[" + invocationId + "]";
        }
    }

    public record Decision(UUID invocationId, UUID decisionId, String decision, String reasonCode,
            Instant decidedAt, long generation) {}

    private record Existing(UUID intentId, String targetTransactionId, String destination, String requestHash,
            Decision snapshot) {}

    private record Intent(String operation, UUID commandId, UUID attemptId, String hash, String hashVersion,
            String status, Long dispatchGeneration, JsonNode payload) {}

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Decision decide(String caller, String key, String correlationId, Invocation request) {
        return decide(caller,key,correlationId,request,null);
    }

    @Value("${order.closure.enabled:false}")
    private boolean closureEnabled;

    @Transactional(timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Decision decide(String caller, String key, String correlationId, Invocation request, String closureHash) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("Gate must commit its decision in a standalone Order transaction");
        }
        validate(caller, key, correlationId, request);
        String requestHash = requestHash(request);
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeoutMillis + "ms");
        if (statementTimeoutMillis > 0) {
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class,
                    statementTimeoutMillis + "ms");
        }
        var saga = persistence.lock(request.orderId()).orElseThrow(OrderGateAuthority::notFound);
        var intent = findIntent(request.intentId(), saga.id()).orElseThrow(OrderGateAuthority::notFound);
        validateIntent(caller, request, intent);

        boolean closure = "CLOSURE".equals(request.operation());
        boolean bound = closure && (closureHash != null || closureEnabled || jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM closure_dispatch_bindings WHERE c_intent_id=?)",Boolean.class,request.intentId()));
        var history = new ClosureHistory(jdbc,json);
        if (bound) {
            if (!closureEnabled || closureHash == null) throw notFound();
            var binding = history.load(request.intentId(),false,true);
            if (!binding.closureRequestHash().equals(closureHash)) throw invalidHash();
            if (!jdbc.queryForObject("SELECT EXISTS(SELECT FROM orders WHERE order_id=? AND correlation_id=?)",
                    Boolean.class,request.orderId(),correlationId))
                throw new OrderException(400,"HEADER_BODY_MISMATCH","Closure correlation mismatch");
        }
        var existing = readInvocation(request.invocationId());
        if (existing.isPresent()) return replay(existing.get(), request, caller, requestHash);

        String reason = denialReason(request, saga, intent);
        if (bound && reason == null && (!history.canSend(request.intentId(),request.generation())
                || !jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM closure_dispatch_sends WHERE c_intent_id=? AND generation=?)
                    """,Boolean.class,request.intentId(),request.generation()))) reason="GATE_DENIED";
        String decision = reason == null ? "ACCEPTED" : "DENIED";
        UUID decisionId = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO gate_invocations(invocation_id,decision_id,intent_id,target_transaction_id,generation,
                    decision,request_hash,decided_at,claim_token_hash,reason_code,destination_service)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT DO NOTHING
                """, request.invocationId(), decisionId, request.intentId(), request.targetTransactionId(),
                request.generation(), decision, requestHash, saga.now(), hash(request.claimToken().toString()),
                reason, caller);
        if (inserted == 0) {
            return readInvocation(request.invocationId())
                    .map(row -> replay(row, request, caller, requestHash))
                    .orElseThrow(() -> conflict("Target transaction already has a Gate decision"));
        }
        if (bound) jdbc.update("INSERT INTO closure_gate_bindings(invocation_id,c_intent_id) VALUES (?,?)",
                request.invocationId(),request.intentId());
        jdbc.update("""
                INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,actor_id,action,new_state,reason_code,
                    correlation_id,happened_at)
                VALUES (gen_random_uuid(),?,?,'SYSTEM',?,'GATE_DECISION',
                    jsonb_build_object('invocationId',?::text,'intentId',?::text,'operation',?::text,
                        'decision',?::text,'generation',?::bigint),?,?,?)
                """, saga.id(), request.orderId(), caller, request.invocationId(), request.intentId(),
                request.operation(), decision, request.generation(), reason, correlationId, saga.now());
        return new Decision(request.invocationId(), decisionId, decision, reason, saga.now().toInstant(),
                request.generation());
    }

    @Transactional(readOnly = true, timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Optional<Decision> query(String caller, UUID invocationId) {
        if (!"inventory-service".equals(caller) && !"payment-service".equals(caller)) {
            throw new OrderException(403, "FORBIDDEN", "Service cannot query Gate decisions");
        }
        return readInvocation(invocationId).filter(row -> caller.equals(row.destination())).map(Existing::snapshot);
    }

    private String denialReason(Invocation request, SagaPersistenceRepository.LockedSaga saga, Intent intent) {
        if (!saga.claimable() || !saga.owns(request.claimToken(), request.generation())) return "STALE_GENERATION";
        if (!"DISPATCH_AUTHORIZED".equals(intent.status())
                || !Long.valueOf(request.generation()).equals(intent.dispatchGeneration())) return "GATE_DENIED";
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM verified_evidence e JOIN saga_intents i USING(intent_id)
                    WHERE i.intent_id=? AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                      AND e.evidence_hash IS NOT NULL AND e.status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED'))
                """, Boolean.class, request.intentId()))) return "GATE_DENIED";
        if (jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM closure_dispatch_bindings b JOIN closure_dispatch_sends USING(c_intent_id)
                    WHERE b.o_intent_id=?)
                """,Boolean.class,request.intentId())) return "GATE_DENIED";
        if ("REFUND".equals(request.operation())
                && !orders.committedRefundSend(request.intentId(), request.generation())) return "GATE_DENIED";
        return orders.permitsDispatch(request.orderId(), saga, intent.operation(), request.intentId(),
                intent.attemptId(), intent.payload()) ? null : "GATE_DENIED";
    }

    private void validate(String caller, String key, String correlationId, Invocation r) {
        if (r == null || r.invocationId() == null || r.intentId() == null || r.commandId() == null
                || r.claimToken() == null || r.operation() == null || !OPERATIONS.contains(r.operation())
                || r.generation() < 1
                || !identifier(r.orderId()) || !identifier(r.targetTransactionId())
                || correlationId == null || !CORRELATION.matcher(correlationId).matches()) {
            throw new OrderException(400, "VALIDATION_ERROR", "Invalid Gate identity or fencing fields");
        }
        if (r.payloadHash() == null || !HASH.matcher(r.payloadHash()).matches()) throw invalidHash();
        if (caller == null || !caller.equals(r.destinationService())
                || !List.of("payment-service", "inventory-service").contains(caller)) {
            throw new OrderException(403, "FORBIDDEN", "Gate caller does not match destination");
        }
        if (!("gate:" + r.intentId() + ":" + r.targetTransactionId() + ":v1").equals(key)) {
            throw conflict("Gate key does not match invocation identity");
        }
    }

    private void validateIntent(String caller, Invocation r, Intent i) {
        String operation = "CLOSURE".equals(i.operation()) ? i.payload().path("operation").asText() : i.operation();
        String expectedCaller = switch (operation) {
            case "CAPTURE", "REFUND" -> "payment-service";
            case "RESERVE", "COMMIT", "RELEASE", "CANCEL", "UNDO_COMMIT" -> "inventory-service";
            default -> null;
        };
        if (!caller.equals(expectedCaller)) throw new OrderException(403, "FORBIDDEN", "Service cannot invoke this Gate");
        String expectedAttempt = "CLOSURE".equals(i.operation()) ? i.payload().path("attemptId").asText(null)
                : i.attemptId() == null ? null : i.attemptId().toString();
        if (!r.operation().equals(i.operation()) || !r.commandId().equals(i.commandId())
                || !java.util.Objects.equals(expectedAttempt, r.attemptId() == null ? null : r.attemptId().toString())
                || !"canonical-v1".equals(i.hashVersion())) throw notFound();
        if (!r.payloadHash().equals(i.hash()) || ("CLOSURE".equals(i.operation())
                && !r.payloadHash().equals(i.payload().path("payloadHash").asText()))) throw invalidHash();
    }

    private Decision replay(Existing row, Invocation request, String caller, String requestHash) {
        if ("CLOSURE".equals(request.operation()) && !jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM closure_gate_bindings WHERE invocation_id=? AND c_intent_id=?)
                """,Boolean.class,request.invocationId(),request.intentId())) throw notFound();
        if (!caller.equals(row.destination())) throw notFound();
        if (!request.intentId().equals(row.intentId()) || !request.targetTransactionId().equals(row.targetTransactionId())
                || !requestHash.equals(row.requestHash())) throw conflict("Gate invocation already has a different snapshot");
        return row.snapshot();
    }

    private Optional<Intent> findIntent(UUID intentId, UUID sagaId) {
        return jdbc.query("""
                SELECT operation,command_id,payment_attempt_id,payload_hash,hash_schema_version,status,
                    dispatch_generation,request_payload FROM saga_intents WHERE intent_id=? AND saga_id=?
                """, (rs, row) -> new Intent(rs.getString("operation"), rs.getObject("command_id", UUID.class),
                rs.getObject("payment_attempt_id", UUID.class), rs.getString("payload_hash"),
                rs.getString("hash_schema_version"), rs.getString("status"),
                rs.getObject("dispatch_generation", Long.class), parsePayload(rs.getString("request_payload"))),
                intentId, sagaId).stream().findFirst();
    }

    private Optional<Existing> readInvocation(UUID id) {
        return jdbc.query("""
                SELECT invocation_id,intent_id,target_transaction_id,destination_service,request_hash,
                    decision_id,decision,reason_code,decided_at,generation
                FROM gate_invocations WHERE invocation_id=?
                """, (rs, row) -> mapInvocation(rs), id).stream().findFirst();
    }

    private Existing mapInvocation(ResultSet rs) throws SQLException {
        return new Existing(rs.getObject("intent_id", UUID.class), rs.getString("target_transaction_id"),
                rs.getString("destination_service"), rs.getString("request_hash"),
                new Decision(rs.getObject("invocation_id", UUID.class), rs.getObject("decision_id", UUID.class),
                        rs.getString("decision"), rs.getString("reason_code"), rs.getTimestamp("decided_at").toInstant(),
                        rs.getLong("generation")));
    }

    // This fixed schema has only ASCII strings, null and an exact decimal integer. Natural
    // key order and Jackson's compact JSON therefore produce the JCS preimage.
    String requestHash(Invocation r) {
        var fields = new TreeMap<String, Object>();
        fields.put("attemptId", r.attemptId());
        fields.put("claimToken", r.claimToken());
        fields.put("commandId", r.commandId());
        fields.put("destinationService", r.destinationService());
        fields.put("generation", r.generation());
        fields.put("intentId", r.intentId());
        fields.put("invocationId", r.invocationId());
        fields.put("operation", r.operation());
        fields.put("orderId", r.orderId());
        fields.put("payloadHash", r.payloadHash());
        fields.put("targetTransactionId", r.targetTransactionId());
        return CanonicalJson.sha256(json.valueToTree(fields));
    }

    private JsonNode parsePayload(String payload) {
        try {
            return json.readTree(payload);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored intent payload", error);
        }
    }

    private static String hash(String value) {
        return HexFormat.of().formatHex(CanonicalJson.digest(value));
    }

    private static boolean identifier(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }

    private static OrderException notFound() {
        return new OrderException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Gate intent or decision not found");
    }

    private static OrderException invalidHash() {
        return new OrderException(400, "INVALID_PAYLOAD_HASH", "Gate payload hash does not match the canonical intent");
    }

    private static OrderException conflict(String message) {
        return new OrderException(409, "IDEMPOTENCY_KEY_CONFLICT", message);
    }
}
