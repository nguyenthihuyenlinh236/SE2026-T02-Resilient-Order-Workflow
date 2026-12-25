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
import org.junit.jupiter.params.provider.CsvSource;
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
    boolean originalOnly;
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
    final UUID token = randomUUID();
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

    @ParameterizedTest
    @CsvSource({
        "COMMIT,missingCommit", "COMMIT,nullCommit", "COMMIT,badCommit", "COMMIT,numericCommit",
        "COMMIT,extra", "COMMIT,missingReservation", "COMMIT,wrongIntent",
        "CAPTURE,wrongAmount", "CAPTURE,wrongCurrency", "CAPTURE,missingAmount", "CAPTURE,nullAmount",
        "CAPTURE,numberAmount", "CAPTURE,leadingZero", "CAPTURE,excessScale", "CAPTURE,zeroAmount",
        "CAPTURE,missingCurrency", "CAPTURE,nullCurrency", "CAPTURE,lowerCurrency", "CAPTURE,numberCurrency",
        "CAPTURE,extra", "CAPTURE,missingPrincipal",
        "RESERVE,missingStore", "RESERVE,blankStore", "RESERVE,longStore", "RESERVE,numberStore",
        "RESERVE,wrongStore", "RESERVE,missingItems", "RESERVE,nullItems", "RESERVE,emptyItems",
        "RESERVE,objectItems", "RESERVE,tooMany", "RESERVE,nullItem", "RESERVE,duplicate",
        "RESERVE,unsorted", "RESERVE,blankSku", "RESERVE,longSku", "RESERVE,nonTextSku",
        "RESERVE,zero", "RESERVE,negative", "RESERVE,overflow", "RESERVE,stringQuantity",
        "RESERVE,itemExtra", "RESERVE,extra", "CANCEL,wrongReason", "CANCEL,nullReason",
        "CANCEL,missingReason", "CANCEL,wrongCommand", "CANCEL,extra"
    })
    void coherentHashesCannotValidateMalformedOriginal(String op, String change) {
        check(seed(op, null, change), false);
    }

    @ParameterizedTest
    @CsvSource({"CAPTURE,shortScale", "RESERVE,sorted", "COMMIT,opaque", "CANCEL,failure"})
    void validAlternateRepresentationsRetainTheirHash(String op, String change) {
        check(seed(op, null, change), true);
    }

    private void changeOriginal(ObjectNode body, String change) {
        switch (change) {
            case "missingCommit" -> body.remove("commitId");
            case "nullCommit" -> body.putNull("commitId");
            case "badCommit" -> body.put("commitId", "bad id");
            case "numericCommit" -> body.put("commitId", 123);
            case "opaque" -> body.put("commitId", "COMMIT-1");
            case "extra" -> body.putNull("unexpected");
            case "missingReservation" -> body.remove("reservationId");
            case "wrongIntent" -> body.put("intentId", randomUUID().toString());
            case "wrongAmount" -> body.put("amount", "101.00");
            case "shortScale" -> body.put("amount", "100.0");
            case "wrongCurrency" -> body.put("currency", "USD");
            case "missingAmount" -> body.remove("amount");
            case "nullAmount" -> body.putNull("amount");
            case "numberAmount" -> body.put("amount", 100);
            case "leadingZero" -> body.put("amount", "0100.00");
            case "excessScale" -> body.put("amount", "100.000");
            case "zeroAmount" -> body.put("amount", "0");
            case "missingCurrency" -> body.remove("currency");
            case "nullCurrency" -> body.putNull("currency");
            case "lowerCurrency" -> body.put("currency", "vnd");
            case "numberCurrency" -> body.put("currency", 704);
            case "missingPrincipal" -> body.remove("ownerPrincipalId");
            case "missingStore" -> body.remove("storeId");
            case "blankStore" -> body.put("storeId", " ");
            case "longStore" -> body.put("storeId", "S".repeat(101));
            case "numberStore" -> body.put("storeId", 1);
            case "wrongStore" -> body.put("storeId", "OTHER");
            case "missingItems" -> body.remove("items");
            case "nullItems" -> body.putNull("items");
            case "emptyItems" -> body.putArray("items");
            case "objectItems" -> body.putObject("items");
            case "tooMany" -> {
                var items = body.putArray("items");
                for (int i = 100; i <= 200; i++) items.addObject().put("sku", "S" + i).put("quantity", 1);
            }
            case "nullItem" -> body.putArray("items").addNull();
            case "sorted", "duplicate", "unsorted" -> {
                var items = body.putArray("items");
                items.addObject().put("sku", "SKU").put("quantity", Integer.MAX_VALUE);
                String second = change.equals("sorted") ? "sku" : change.equals("duplicate") ? "SKU" : "A";
                items.addObject().put("sku", second).put("quantity", 1);
            }
            case "wrongReason" -> body.put("reason", "LATE_CAPTURE");
            case "failure" -> body.put("reason", "ORDER_FAILED");
            case "nullReason" -> body.putNull("reason");
            case "missingReason" -> body.remove("reason");
            case "wrongCommand" -> body.put("commandId", randomUUID().toString());
            default -> {
                var item = (ObjectNode) body.get("items").get(0);
                switch (change) {
                    case "blankSku" -> item.put("sku", " ");
                    case "longSku" -> item.put("sku", "S".repeat(129));
                    case "nonTextSku" -> item.put("sku", 1);
                    case "zero" -> item.put("quantity", 0);
                    case "negative" -> item.put("quantity", -1);
                    case "overflow" -> item.put("quantity", 2147483648L);
                    case "stringQuantity" -> item.put("quantity", "1");
                    case "itemExtra" -> item.put("extra", true);
                    default -> throw new AssertionError("unknown fixture variant");
                }
            }
        }
    }

    private Binding seed(String op, String conflict) {
        return seed(op, conflict, null);
    }

    Binding seed(String op, String conflict, String change) {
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
        // Build H from the modified payload before persisting either intent or computing K.
        if (change != null) changeOriginal(payload, change);
        var tuple = json.createArrayNode();
        if (op.equals("CANCEL")) {
            for (String field : List.of("operation", "orderId", "reason", "intentId", "commandId")) {
                if (payload.has(field)) tuple.add(payload.get(field));
            }
        }
        String hash = CanonicalJson.sha256(op.equals("CANCEL") ? tuple : payload);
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
        if (!originalOnly) intent(closure, command, "CLOSURE", closureKey, body, t.payloadHash());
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
