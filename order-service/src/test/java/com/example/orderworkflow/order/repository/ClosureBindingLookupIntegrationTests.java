package com.example.orderworkflow.order.repository;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.orderworkflow.order.repository.ClosureBindingLookup.Binding;
import com.example.orderworkflow.order.repository.ClosureBindingLookup.Target;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class ClosureBindingLookupIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired OrderGateAuthority gate;
    private final UUID saga = randomUUID();
    private final UUID token = randomUUID();
    private final UUID closure = randomUUID();
    private final UUID command = randomUUID();
    private final String order = "ORD-" + randomUUID();

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "COMMIT", "CANCEL", "CAPTURE"})
    void exactHistoricalPairIsReadOnly(String operation) {
        Binding b = seed(operation, null);
        check(b, true);
        check(b, true);
    }

    @Test
    void stableTargetMatchesApi14CaptureClosureVector() {
        var target = new Target("CLOSE-001", "ORD-001", UUID.fromString("00000001-0000-4000-8000-000000000004"),
                "CAPTURE", UUID.fromString("00000002-0000-4000-8000-000000000004"),
                UUID.fromString("00000003-0000-4000-8000-000000000001"),
                UUID.fromString("00000004-0000-4000-8000-000000000001"), null, "USER-001",
                "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf");
        assertTrue("e75276a5f8cd152caa336c5f4b98af00f7578a1ef7ba9f21ff9ae988ac5c1fce"
                .equals(CanonicalJson.sha256(json.valueToTree(target))), "API14 stable Closure hash");
    }

    @Test
    void explicitClosurePairOwnerKeyAndBothHashesAreRequired() {
        Binding b = seed("CAPTURE", null);
        var t = b.original();
        check(new Binding(randomUUID(), command, b.destination(), b.closureKey(), b.closureRequestHash(), t), false);
        check(new Binding(closure, randomUUID(), b.destination(), b.closureKey(), b.closureRequestHash(), t), false);
        check(new Binding(closure, command, "inventory-service", b.closureKey(), b.closureRequestHash(), t), false);
        check(new Binding(closure, command, b.destination(), b.closureKey() + "x", b.closureRequestHash(), t), false);
        check(new Binding(closure, command, b.destination(), b.closureKey(), t.payloadHash(), t), false);
        check(b, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"intentId", "commandId", "operation", "orderId", "attemptId", "obligationId",
            "ownerPrincipalId", "resourceId", "payloadHash"})
    void internallyConsistentClosureCannotReplaceOriginalFacts(String field) {
        check(seed(field.equals("resourceId") || field.equals("operation") ? "COMMIT" : "CAPTURE", field), false);
    }

    @Test
    void missingAndAmbiguousClosureFailClosed() {
        Binding b = seed("CANCEL", null);
        jdbc.update("DELETE FROM saga_intents WHERE intent_id=?", closure);
        check(b, false);
        ObjectNode body = json.valueToTree(b.original());
        intent(closure, command, "CLOSURE", b.closureKey(), body, b.original().payloadHash());
        check(b, true);
        intent(randomUUID(), randomUUID(), "CLOSURE", "conflict-" + randomUUID(),
                body.put("closureId", "other-" + randomUUID()), b.original().payloadHash());
        check(b, false);
    }

    @Test
    void originalBodyMustStillMatchItsDurableHash() {
        Binding b = seed("COMMIT", null);
        jdbc.update("UPDATE saga_intents SET request_payload=request_payload-'commitId' WHERE intent_id=?",
                b.original().intentId());
        check(b, false);
    }

    @Test
    void sparsePersistedBodyCannotBeCompletedFromCaller() {
        Binding b = seed("RESERVE", null);
        jdbc.update("UPDATE saga_intents SET request_payload=request_payload-'closureId' WHERE intent_id=?", closure);
        check(b, false);
    }

    @Test
    void historicalMatchCannotOverrideLockedGateFences() {
        Binding b = seed("CAPTURE", null);
        check(b, true);
        denied(b, randomUUID(), 7);
        denied(b, token, 6);
        jdbc.update("""
                UPDATE sagas SET claimed_at=now()-interval '2 minutes', lease_until=now()-interval '1 minute'
                WHERE saga_id=?
                """, saga);
        check(b, true);
        denied(b, token, 7);
    }

    private void denied(Binding b, UUID claim, long generation) {
        String target = randomUUID().toString();
        var invocation = new OrderGateAuthority.Invocation(randomUUID(), order, closure, "CLOSURE", command,
                target, b.original().attemptId(), b.original().payloadHash(), claim, generation, b.destination());
        var decision = gate.decide(b.destination(), "gate:" + closure + ":" + target + ":v1", "trace", invocation);
        assertEquals("DENIED", decision.decision());
        assertEquals("STALE_GENERATION", decision.reasonCode());
    }

    private void check(Binding b, boolean valid) {
        var before = snapshot();
        var result = new ClosureBindingLookup(jdbc, json).match(b);
        assertTrue(valid ? result.filter(b::equals).isPresent() : result.isEmpty(), "unexpected binding outcome");
        assertTrue(before.equals(snapshot()), "lookup changed durable state");
    }

    private List<String> snapshot() {
        return List.of("orders", "sagas", "saga_intents", "saga_steps", "saga_attempts", "payment_attempts",
                "payment_obligations", "saga_obligations", "verified_evidence", "gate_invocations",
                "outbox_events", "saga_audit").stream().map(table -> jdbc.queryForObject(
                "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]')::text FROM " + table + " t",
                String.class)).toList();
    }

    private Binding seed(String op, String conflict) {
        String reservation = "RES-" + randomUUID();
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,status)
                VALUES ('owner','owner','fixture-hash','ACTIVE') ON CONFLICT (principal_id) DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,'owner','owner','STORE',100,'VND',?,'trace',now()-interval '10 minutes',now(),
                    now()-interval '1 minute','owner','VERIFIED','MOCK_ACCOUNT',now(),'consent')
                """, order, reservation);
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,claimed_at,
                    lease_until,forward_dispatch_open)
                VALUES (?,?,'RUNNING','SUCCESS','CLOSURE',7,?,now(),now()+interval '5 minutes',true)
                """, saga, order, token);
        UUID id = randomUUID();
        UUID original = randomUUID();
        boolean payment = op.equals("CAPTURE");
        UUID attempt = payment ? randomUUID() : null;
        UUID obligation = payment ? jdbc.queryForObject(
                "SELECT obligation_id FROM payment_obligations WHERE order_id=?", UUID.class, order) : null;
        var payload = json.createObjectNode().put("operation", op).put("orderId", order).put("intentId", id.toString());
        String key;
        if (payment) {
            payload.put("attemptId", attempt.toString()).put("obligationId", obligation.toString())
                    .put("ownerPrincipalId", "owner").put("commandId", original.toString())
                    .put("amount", "100.00").put("currency", "VND");
            key = "payment:capture:" + obligation + ":" + attempt + ":v1";
        } else if (op.equals("CANCEL")) {
            payload.put("commandId", original.toString()).put("reason", "ORDER_EXPIRED");
            key = "inventory:cancel:" + order + ":v1";
        } else if (op.equals("COMMIT")) {
            payload.put("reservationId", reservation).put("commitId", randomUUID().toString());
            key = "inventory:commit:" + order + ":" + reservation + ":v1";
        } else {
            payload.put("reservationId", reservation).put("storeId", "STORE").putArray("items")
                    .addObject().put("sku", "SKU").put("quantity", 1);
            key = "reserve:" + order + ":v1";
        }
        String hash = CanonicalJson.sha256(op.equals("CANCEL") ? json.createArrayNode().add(op).add(order)
                .add("ORDER_EXPIRED").add(id.toString()).add(original.toString()) : payload);
        intent(id, original, op, key, payload, hash);
        if (payment) {
            jdbc.update("""
                    INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                        payload_hash,hash_schema_version,status,amount,currency)
                    VALUES (?,?,1,?,?,?,?,'canonical-v1','UNKNOWN',100,'VND')
                    """, attempt, obligation, original, id, key, hash);
            jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, id);
            jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE obligation_id=?", attempt, obligation);
        }
        String owner = payment ? "payment-service" : "inventory-service";
        String resource = payment ? null : op.equals("CANCEL") ? order : reservation;
        ObjectNode body = json.valueToTree(new Target("CLOSE-" + randomUUID(), order, id, op, original, attempt,
                obligation, resource, payment ? "owner" : null, hash));
        if (conflict != null) {
            body.put(conflict, switch (conflict) {
                case "operation" -> "RESERVE";
                case "payloadHash" -> "b".repeat(64);
                default -> randomUUID().toString();
            });
        }
        Target t = json.convertValue(body, Target.class);
        String closureKey = "closure:" + owner + ":" + t.operation() + ":" + t.commandId() + ":"
                + (payment ? t.attemptId() : t.resourceId()) + ":v1";
        intent(closure, command, "CLOSURE", closureKey, body, t.payloadHash());
        return new Binding(closure, command, owner, closureKey, CanonicalJson.sha256(body), t);
    }

    private void intent(UUID id, UUID cmd, String op, String key, ObjectNode payload, String hash) {
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                    saga_payload,payload_hash,hash_schema_version,issued_generation,dispatch_generation,
                    dispatch_authorized_at,status)
                VALUES (?,?,?,?,?,?::jsonb,'{}',?,'canonical-v1',7,7,now(),'DISPATCH_AUTHORIZED')
                """, id, saga, op, cmd, key, CanonicalJson.encode(payload), hash);
    }
}
