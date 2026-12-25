package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderService;
import com.example.orderworkflow.order.service.OrderException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.example.orderworkflow.order.api.OrderDtos.ErrorResponse;
import com.example.orderworkflow.order.api.OrderDtos.OrderResponse;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.OrderGateAuthority;
import com.example.orderworkflow.order.repository.OrderGateAuthority.Invocation;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false", "order.ttl=15m",
        "order.auth.login-limit=1000", "order.auth.csrf-limit=1000"})
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class OrderIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        OrderAuthIntegrationTests.httpsSettings(properties);
    }

    @Autowired TestRestTemplate http;
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired SagaRepository sagaRepository;
    @Autowired OrderGateAuthority gate;
    @Autowired OrderService orders;
    @Autowired ObjectMapper json;
    @Autowired UserDetailsService users;
    @Autowired PasswordEncoder encoder;
    @Autowired PlatformTransactionManager transactions;

    private HttpHeaders customerSession;
    private String passwordHash;

    @BeforeEach
    void resetDatabase() {
        jdbc.execute("DROP TRIGGER IF EXISTS hold_order_insert_trigger ON orders");
        jdbc.execute("DROP FUNCTION IF EXISTS hold_order_insert()");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_order_item_trigger ON order_items");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_order_item_insert()");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_saga_trigger ON sagas");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_saga_insert()");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_saga_step_trigger ON saga_steps");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_saga_step_insert()");
        jdbc.execute("TRUNCATE closure_evidence_bindings, closure_gate_bindings, closure_dispatch_sends, closure_dispatch_bindings, order_payment_attempt_requests, saga_audit, saga_obligations, verified_evidence, gate_invocations, "
                + "saga_attempts, saga_steps, saga_intents, payment_attempts, payment_obligations, "
                + "sagas, outbox_events, order_items, order_idempotency, idempotency_records, orders, users, product_catalog");
        if (passwordHash == null) {
            passwordHash = encoder.encode("order-test-password");
        }
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,display_name,roles,status)
                VALUES ('CUSTOMER-001','customer-one',?,'Customer One',ARRAY['CUSTOMER'],'ACTIVE'),
                       ('CUSTOMER-002','customer-two',?,'Customer Two',ARRAY['CUSTOMER'],'ACTIVE')
                """, passwordHash, passwordHash);
        jdbc.update("""
                INSERT INTO product_catalog(store_id, sku, product_name, unit_price, currency, active)
                VALUES ('STORE-001','SKU-001','Product 1',125000.00,'VND',true),
                       ('STORE-001','SKU-002','Product 2',75000.00,'VND',true),
                       ('STORE-001','INACTIVE','Inactive',50000.00,'VND',false),
                       ('STORE-002','SKU-001','Other store product',1.00,'VND',true)
                """);
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory(OrderAuthIntegrationTests.HTTP));
        http.getRestTemplate().setUriTemplateHandler(new DefaultUriBuilderFactory("https://localhost:" + port));
        customerSession = login("customer-one");
    }

    @Test
    void createsPendingOrderWithDatabaseTtl() {
        var result = create("key-create", request(items(item("SKU-001", 2))));

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(result.getBody()).isNotNull();
        assertThat(result.getBody().status()).isEqualTo("PENDING");
        assertThat(result.getBody().correlationId()).isEqualTo("corr-test");
        assertThat(Duration.between(result.getBody().createdAt(), result.getBody().expireAt()))
                .isEqualTo(Duration.ofMinutes(15));
        assertThat(count("orders")).isOne();
        assertThat(count("sagas")).isOne();
        assertThat(count("saga_steps")).isOne();
        var consent = jdbc.queryForMap("""
                SELECT owner_principal_id, payment_method, consent_status, payment_consent_reference,
                    payment_consent_at=created_at same_timestamp FROM orders
                """);
        assertThat(consent).containsEntry("owner_principal_id", "CUSTOMER-001")
                .containsEntry("payment_method", "MOCK_ACCOUNT").containsEntry("consent_status", "VERIFIED")
                .containsEntry("same_timestamp", true);
        assertThat(consent.get("payment_consent_reference").toString()).startsWith("CONSENT-");
        var step = jdbc.queryForMap("SELECT operation,status,idempotency_key,request_payload::text payload FROM saga_steps");
        assertThat(step.get("operation")).isEqualTo("RESERVE");
        assertThat(step.get("status")).isEqualTo("NOT_STARTED");
        assertThat(step.get("idempotency_key")).isEqualTo("reserve:" + result.getBody().orderId() + ":v1");
    }

    @Test
    void storesNormalizedItemsPricesAndTotal() {
        var body = request(items(item("SKU-002", 1), item("SKU-001", 1), item("SKU-001", 2)));
        var created = create("key-pricing", body).getBody();

        assertThat(created).isNotNull();
        assertThat(jdbc.queryForObject("SELECT total_amount FROM orders WHERE order_id = ?",
                BigDecimal.class, created.orderId())).isEqualByComparingTo("450000.00");
        var rows = jdbc.queryForList("""
                SELECT sku, quantity, unit_price FROM order_items WHERE order_id = ? ORDER BY sku
                """, created.orderId());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("sku")).isEqualTo("SKU-001");
        assertThat(rows.get(0).get("quantity")).isEqualTo(3);
        assertThat((BigDecimal) rows.get(0).get("unit_price")).isEqualByComparingTo("125000.00");
    }

    @Test
    void getsExistingOrderAndReportsMissingOrInvalidIdentifiers() {
        var created = create("key-get", request(items(item("SKU-001", 1)))).getBody();

        var found = orders.get(created.orderId(), principal("customer-one"));
        assertThat(found.orderId()).isEqualTo(created.orderId());
        assertThat(found.items()).singleElement().satisfies(item -> {
            assertThat(item.unitPrice()).isEqualTo("125000.00");
            assertThat(item.lineTotal()).isEqualTo("125000.00");
        });
        assertThat(found.consentReference()).startsWith("CONSENT-");
        assertThat(found.obligationId()).isNotNull();
        assertThat(found.currentAttemptId()).isNull();
        assertThat(found.attempts()).isEmpty();
        assertDenied("ORDER_ACCESS_DENIED", () -> orders.get(created.orderId(), principal("customer-two")));
        assertDenied("ORDER_NOT_FOUND", () -> orders.get("ORD-missing", principal("customer-one")));
        assertDenied("INVALID_IDENTIFIER", () -> orders.get("bad.id", principal("customer-one")));
        assertThat(read(created.orderId(), customerSession, 200)).isEqualTo(json.<JsonNode>valueToTree(found));
        read("ORD-missing", customerSession, 404);
        read("bad.id", customerSession, 400);
    }

    private JsonNode read(String id, HttpHeaders headers, int status) {
        var response = http.exchange("/api/v1/orders/" + id, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        var body = response.getBody();
        assertThat(body.toString()).doesNotContain("ORDER_READ:", "password", "claimToken", "generation",
                "ledger", "balance", "payloadHash", "PRIVATE_DIAGNOSTIC");
        if (status != 200) {
            assertThat(body.size()).isOne();
            assertThat(body.at("/error/code").asText()).isEqualTo(switch (status) {
                case 400 -> "INVALID_IDENTIFIER";
                case 401 -> "UNAUTHENTICATED";
                case 403 -> "ORDER_ACCESS_DENIED";
                case 404 -> "ORDER_NOT_FOUND";
                default -> "SERVICE_UNAVAILABLE";
            });
        }
        return body;
    }

    private void reader() {
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,display_name,roles,status)
                VALUES ('OP-1','reader',?,'Reader',ARRAY['OPERATOR'],'ACTIVE')
                """, passwordHash);
    }

    @Test
    void exactGrantIsReadOnlyAndRevocationUsesOneSnapshot(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        var body = request(items(item("SKU-001", 1)));
        var a = create("own-a", body).getBody().orderId();
        var b = create("own-b", body).getBody().orderId();
        reader();
        var before = readModelState();
        var other = login("customer-two");
        other.set("X-Principal-Id", "CUSTOMER-001");
        read(a, other, 403);
        var session = login("reader");
        read(a, session, 403);
        jdbc.update("UPDATE users SET roles=array_append(roles,?) WHERE username='reader'", "ORDER_READ:" + a);
        read(a, session, 200);
        var op = login("reader");
        var me = http.exchange("/api/v1/auth/me", HttpMethod.GET, new HttpEntity<>(op), JsonNode.class).getBody();
        assertThat(me.path("roles").toString()).isEqualTo("[\"OPERATOR\"]");
        assertThat(me.toString()).doesNotContain("ORDER_READ:", "password");
        read(b, op, 403);
        read("ORD-absent", op, 404);
        op.set("Idempotency-Key", "op-mutation");
        for (String path : List.of("/api/v1/orders", "/api/v1/orders/" + a + "/payment-attempts")) {
            assertThat(http.postForEntity(path, new HttpEntity<>(body, op), JsonNode.class)
                    .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        var executor = Executors.newSingleThreadExecutor();
        try {
            var read = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.execute("LOCK TABLE order_items IN ACCESS EXCLUSIVE MODE");
                var pending = executor.submit(() -> read(a, op, 200));
                awaitWaitingQuery("relation", "%FROM order_items WHERE order_id=%");
                jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR'] WHERE username='reader'");
                return pending;
            });
            assertThat(read.get(10, java.util.concurrent.TimeUnit.SECONDS).path("orderId").asText()).isEqualTo(a);
        } finally {
            executor.shutdownNow();
        }
        read(a, op, 403);
        assertThat(readModelState()).isEqualTo(before);
        var audit = output.getAll().lines().filter(line -> line.contains("operation=GET_ORDER")).toList();
        assertThat(String.join("\n", audit)).contains("orderId=" + a + " principalId=OP-1 role=OPERATOR outcome=200",
                "orderId=" + a + " principalId=OP-1 role=OPERATOR outcome=403", "correlationId=")
                .doesNotContain("ORDER_READ:", "order-test-password", op.getFirst("Cookie"), op.getFirst("X-CSRF-TOKEN"),
                        "claimToken", "payloadHash", "generation", "ledger", "balance");
    }

    @Test
    void identityLossInvalidatesSessionAndDatabaseFailureNeverUsesCachedAccess() {
        var id = create("identity", request(items(item("SKU-001", 1)))).getBody().orderId();
        jdbc.execute("ALTER TABLE users RENAME COLUMN roles TO unavailable");
        try {
            read(id, customerSession, 503);
        } finally {
            jdbc.execute("ALTER TABLE users RENAME COLUMN unavailable TO roles");
        }
        reader();
        for (var change : List.of("roles=ARRAY['CUSTOMER']", "roles=ARRAY[]::text[]", "status='DISABLED'")) {
            var session = login("reader");
            jdbc.update("UPDATE users SET " + change + " WHERE username='reader'");
            read(id, session, 401);
            jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR'],status='ACTIVE' WHERE username='reader'");
            read(id, session, 401);
        }
        var deleted = login("reader");
        jdbc.update("DELETE FROM users WHERE username='reader'");
        read(id, deleted, 401);
    }

    @Test
    void getOrderWireContractKeepsNullableFieldsWithoutDefaultingRetryEligibility() {
        var created = create("read-wire", request(items(item("SKU-001", 2)))).getBody();
        var projection = orders.get(created.orderId(), principal("customer-one"));
        JsonNode response = json.valueToTree(projection);

        assertThat(response.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
                "orderId", "status", "createdAt", "expireAt", "storeId", "items", "totalAmount", "currency",
                "consentReference", "reservationStatus", "obligationId", "currentAttemptId", "attempts",
                "canRetryPayment", "retryReason", "correlationId");
        assertThat(response.path("orderId").textValue()).isEqualTo(created.orderId());
        assertThat(response.path("status").textValue()).isEqualTo("PENDING");
        assertThat(response.path("createdAt").textValue()).isEqualTo(created.createdAt().toString());
        assertThat(response.path("expireAt").textValue()).isEqualTo(created.expireAt().toString());
        assertThat(response.path("storeId").textValue()).isEqualTo("STORE-001");
        assertThat(response.path("totalAmount").textValue()).isEqualTo("250000.00");
        assertThat(response.path("currency").textValue()).isEqualTo("VND");
        assertThat(response.path("consentReference").textValue()).isEqualTo(projection.consentReference());
        assertThat(response.path("correlationId").textValue()).isEqualTo(created.correlationId());
        assertThat(response.path("obligationId").textValue()).isEqualTo(projection.obligationId().toString());
        assertThat(response.path("currentAttemptId").isNull()).isTrue();
        assertThat(response.path("attempts").isArray()).isTrue();
        assertThat(response.path("attempts")).isEmpty();
        assertThat(response.path("canRetryPayment").booleanValue()).isFalse();
        assertThat(response.path("retryReason").isNull()).isTrue();
        assertThat(response.path("reservationStatus").textValue()).isEqualTo("NOT_CREATED");
        assertThat(response.path("items").get(0)).isEqualTo(json.createObjectNode()
                .put("sku", "SKU-001").put("quantity", 2).put("unitPrice", "125000.00").put("lineTotal", "250000.00"));

        // Exercise the nullable join with a read-side fixture that has no obligation row.
        jdbc.update("DELETE FROM payment_obligations WHERE order_id=?", created.orderId());
        var withoutObligation = orders.get(created.orderId(), principal("customer-one"));
        JsonNode missing = json.valueToTree(withoutObligation);
        assertThat(missing.path("obligationId").isNull()).isTrue();
        assertThat(missing.path("currentAttemptId").isNull()).isTrue();
        assertThat(missing.path("attempts")).isEmpty();
        assertThat(withoutObligation.canRetryPayment()).isFalse();
        assertThat(withoutObligation.retryReason()).isNull();
    }

    @Test
    void projectionReadsOnlyTheBoundObligationAndAttemptsWithoutChangingDurableState() {
        var created = create("read-attempts", request(items(item("SKU-001", 1)))).getBody();
        var unrelated = create("other-obligation", request(items(item("SKU-002", 1)))).getBody();
        UUID obligation = orders.get(created.orderId(), principal("customer-one")).obligationId();
        UUID otherObligation = orders.get(unrelated.orderId(), principal("customer-one")).obligationId();
        UUID failed = seedAttempt(obligation, 1, "FAILED");
        UUID current = seedAttempt(obligation, 2, "NOT_STARTED");
        seedAttempt(otherObligation, 1, "NOT_STARTED");
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE obligation_id=?", current, obligation);
        jdbc.update("UPDATE orders SET reservation_status='RESERVED' WHERE order_id=?", created.orderId());

        var before = readModelState();
        var projection = orders.get(created.orderId(), principal("customer-one"));
        JsonNode response = json.valueToTree(projection);
        assertThat(response.path("reservationStatus").textValue()).isEqualTo("RESERVED");
        assertThat(response.path("obligationId").textValue()).isEqualTo(obligation.toString());
        assertThat(response.path("currentAttemptId").textValue()).isEqualTo(current.toString());
        assertThat(response.path("retryReason").textValue()).isEqualTo("ATTEMPT_ALREADY_OPEN");
        assertThat(response.path("attempts")).containsExactly(
                json.createObjectNode().put("attemptId", failed.toString()).put("paymentId", "PAY-" + failed)
                        .put("status", "FAILED").put("reasonCode", "PROVIDER_DECLINED").put("retryable", true),
                json.createObjectNode().put("attemptId", current.toString()).putNull("paymentId")
                        .put("status", "NOT_STARTED").putNull("reasonCode").put("retryable", false));
        assertThat(readModelState()).isEqualTo(before);
    }

    @Test
    void readUsesOneSnapshotAcrossOrderItemsAttemptsAndRetryDecision() throws Exception {
        var created = create("snapshot", request(items(item("SKU-001", 1)))).getBody();
        var owner = principal("customer-one");
        UUID obligation = orders.get(created.orderId(), owner).obligationId();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var read = new TransactionTemplate(transactions).execute(tx -> {
                // Pause the reader after its order summary, before collections and eligibility.
                jdbc.execute("LOCK TABLE order_items IN ACCESS EXCLUSIVE MODE");
                var pending = executor.submit(() -> orders.get(created.orderId(), owner));
                awaitWaitingQuery("relation", "%FROM order_items WHERE order_id=%");
                UUID attempt = seedAttempt(obligation, 1, "NOT_STARTED");
                jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE obligation_id=?",
                        attempt, obligation);
                jdbc.update("UPDATE product_catalog SET unit_price=1 WHERE store_id='STORE-001' AND sku='SKU-001'");
                return pending;
            });
            var before = read.get(15, TimeUnit.SECONDS);
            assertThat(before.currentAttemptId()).isNull();
            assertThat(before.attempts()).isEmpty();
            assertThat(before.retryReason()).isNull();
            var after = orders.get(created.orderId(), owner);
            assertThat(after.attempts()).singleElement().satisfies(a ->
                    assertThat(a.attemptId()).isEqualTo(after.currentAttemptId()));
            assertThat(after.retryReason()).isEqualTo("ATTEMPT_ALREADY_OPEN");
            assertThat(after.items()).isEqualTo(before.items());
            assertThat(after.items().get(0).unitPrice()).isEqualTo("125000.00");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void unverifiedFailureCannotGrantRetryOrExposePrivateReason() {
        var created = create("no-proof", request(items(item("SKU-001", 1)))).getBody();
        var owner = principal("customer-one");
        UUID obligation = orders.get(created.orderId(), owner).obligationId();
        UUID failed = seedAttempt(obligation, 1, "FAILED");
        jdbc.update("UPDATE payment_attempts SET reason_code='PRIVATE_DIAGNOSTIC' WHERE attempt_id=?", failed);
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE obligation_id=?", failed, obligation);
        var result = orders.get(created.orderId(), owner);
        read(created.orderId(), customerSession, 200);
        assertThat(jdbc.queryForObject("SELECT reason_code FROM payment_attempts WHERE attempt_id=?", String.class,
                failed)).isEqualTo("PRIVATE_DIAGNOSTIC");
        assertThat(result.attempts().get(0).reasonCode()).isNull();
        assertThat(result.canRetryPayment()).isFalse();
        assertThat(result.retryReason()).isNull();
    }

    @Test
    void onlyAuthenticatedReadOpensAndPaymentAttemptRemainsClosed() {
        var created = create("closed-routes", request(items(item("SKU-001", 1)))).getBody();
        String path = "/api/v1/orders/" + created.orderId();
        assertDenied("UNAUTHENTICATED", () -> orders.get(created.orderId(), null));
        assertThat(http.getForEntity(path, ErrorResponse.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        read(created.orderId(), customerSession, 200);
        assertThat(http.postForEntity(path + "/payment-attempts",
                new HttpEntity<>("{}", headers("disabled-attempt")), ErrorResponse.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("payment_attempts")).isZero();
    }

    private UUID seedAttempt(UUID obligation, int ordinal, String status) {
        UUID id = UUID.randomUUID();
        boolean failed = "FAILED".equals(status);
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,idempotency_key,
                    payload_hash,hash_schema_version,status,payment_id,reason_code,retryable,amount,currency,final_at)
                VALUES (?,?,?,?,?,repeat('a',64),'canonical-v1',?,?,?,?,125000.00,'VND',
                    CASE WHEN ? THEN clock_timestamp() END)
                """, id, obligation, ordinal, UUID.randomUUID(), "attempt-" + id, status,
                failed ? "PAY-" + id : null, failed ? "PROVIDER_DECLINED" : null, failed, failed);
        return id;
    }

    private List<String> readModelState() {
        return jdbc.queryForList("""
                SELECT to_jsonb(o)::text FROM orders o
                UNION ALL SELECT to_jsonb(i)::text FROM order_items i
                UNION ALL SELECT to_jsonb(p)::text FROM payment_obligations p
                UNION ALL SELECT to_jsonb(a)::text FROM payment_attempts a
                UNION ALL SELECT to_jsonb(r)::text FROM order_idempotency r
                UNION ALL SELECT to_jsonb(s)::text FROM sagas s
                UNION ALL SELECT to_jsonb(i)::text FROM saga_intents i
                UNION ALL SELECT to_jsonb(t)::text FROM saga_attempts t
                UNION ALL SELECT to_jsonb(v)::text FROM verified_evidence v
                UNION ALL SELECT to_jsonb(q)::text FROM order_payment_attempt_requests q
                UNION ALL SELECT to_jsonb(e)::text FROM saga_steps e
                UNION ALL SELECT to_jsonb(e)::text FROM saga_obligations e
                UNION ALL SELECT to_jsonb(e)::text FROM gate_invocations e
                UNION ALL SELECT to_jsonb(e)::text FROM saga_audit e
                UNION ALL SELECT to_jsonb(e)::text FROM idempotency_records e
                UNION ALL SELECT to_jsonb(e)::text FROM outbox_events e
                ORDER BY 1
                """, String.class);
    }

    @Test
    void sameKeyAndNormalizedPayloadReplaysOriginalOrderWithoutExtendingTtl() {
        var first = create("key-replay", request(items(item("SKU-001", 1), item("SKU-001", 2))));
        jdbc.update("UPDATE product_catalog SET unit_price = 999999.00 WHERE store_id='STORE-001' AND sku='SKU-001'");
        jdbc.update("UPDATE orders SET status='CONFIRMED',confirmed_at=clock_timestamp(),"
                + "terminal_at=clock_timestamp() WHERE order_id=?", first.getBody().orderId());
        var replay = create("key-replay", request(items(item("SKU-001", 3))));

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getBody().status()).isEqualTo("PENDING");
        assertThat(read(first.getBody().orderId(), customerSession, 200).path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(orders.get(first.getBody().orderId(), principal("customer-one")).status()).isEqualTo("CONFIRMED");
        assertThat(count("orders")).isOne();
        assertThat(count("order_items")).isOne();
    }

    @Test
    void sameKeyWithDifferentNormalizedPayloadIsConflict() {
        create("key-conflict", request(items(item("SKU-001", 1))));
        var conflict = createError("key-conflict", request(items(item("SKU-001", 2))));

        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody().error().code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(count("orders")).isOne();
    }

    @Test
    void sameKeyIsScopedByAuthenticatedPrincipalAndIgnoresForgedHeader() {
        var body = request(items(item("SKU-001", 1)));
        var firstHeaders = headers("shared-key");
        var secondHeaders = login("customer-two");
        secondHeaders.set("Idempotency-Key", "shared-key");
        secondHeaders.set("X-Client-Id", "CUSTOMER-001");

        var first = http.exchange("/api/v1/orders", HttpMethod.POST,
                new HttpEntity<>(body, firstHeaders), OrderResponse.class);
        var second = http.exchange("/api/v1/orders", HttpMethod.POST,
                new HttpEntity<>(body, secondHeaders), OrderResponse.class);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getBody().orderId()).isNotEqualTo(first.getBody().orderId());
        assertThat(count("orders")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT owner_principal_id FROM orders ORDER BY owner_principal_id", String.class))
                .containsExactly("CUSTOMER-001", "CUSTOMER-002");
    }

    @Test
    void concurrentRequestsWithSameKeyCreateOneOrder() throws Exception {
        int requests = 10;
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(requests);
        try {
            List<Future<OrderResponse>> futures = new ArrayList<>();
            for (int index = 0; index < requests; index++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    var response = create("key-concurrent", request(items(item("SKU-001", 1))));
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                    return response.getBody();
                }));
            }
            start.countDown();
            var ids = new HashSet<String>();
            for (var future : futures) {
                ids.add(future.get().orderId());
            }
            assertThat(ids).hasSize(1);
            assertThat(count("orders")).isOne();
            assertThat(count("order_idempotency")).isOne();
            assertThat(count("sagas")).isOne();
            assertThat(count("saga_steps")).isOne();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void malformedRequestsAndUnavailableCatalogAreRejectedWithoutWrites() {
        List<String> invalidJson = List.of(
                "{}",
                jsonWithItems("[]"),
                jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":0}]"),
                jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":1.5}]"),
                jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":\"1\"}]"),
                jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":1,\"price\":1}]"));
        int index = 0;
        for (String json : invalidJson) {
            var response = rawCreate("invalid-" + index++, json, true);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(rawCreate(null, jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":1}]"), false)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(createError("missing-product", request(items(item("MISSING", 1)))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(createError("inactive-product", request(items(item("INACTIVE", 1)))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("orders")).isZero();
        assertThat(count("order_idempotency")).isEqualTo(2);
    }

    @Test
    void customerStoreAndSkuRejectNonStringJsonScalars() {
        String valid = jsonWithItems("[{\"sku\":\"SKU-001\",\"quantity\":1}]");
        List<String> invalidJson = List.of(
                valid.replace("{", "{\"customerId\":123,"),
                valid.replace("{", "{\"amount\":1,"),
                valid.replace("\"STORE-001\"", "123"),
                valid.replace("\"SKU-001\"", "true"),
                valid.replace("\"MOCK_BALANCE\"", "\"MOCK_ACCOUNT\""),
                valid.replace("true", "\"true\""),
                valid.replace("true", "false"),
                valid.replace("true", "null"),
                valid.replace("\"storeId\":", "\"storeId\":\"REPEATED\",\"storeId\":"),
                valid + "{}");
        int index = 0;
        for (String json : invalidJson) {
            var response = rawCreate("strict-string-" + index++, json, true);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(count("orders")).isZero();
        assertThat(count("order_idempotency")).isZero();
    }

    @Test
    void itemInsertFailureRollsBackOrderAndIdempotencyClaim() {
        jdbc.execute("""
                CREATE FUNCTION fail_order_item_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'injected item failure'; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_order_item_trigger BEFORE INSERT ON order_items
                FOR EACH ROW EXECUTE FUNCTION fail_order_item_insert()
                """);

        var failed = createError("key-rollback", request(items(item("SKU-001", 1))));

        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(count("orders")).isZero();
        assertThat(count("order_items")).isZero();
        assertThat(count("order_idempotency")).isZero();
    }

    @Test
    void sagaInsertFailureRollsBackOrderItemsAndIdempotency() {
        jdbc.execute("CREATE FUNCTION fail_saga_insert() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN RAISE EXCEPTION 'injected saga failure'; END $$");
        jdbc.execute("CREATE TRIGGER fail_saga_trigger BEFORE INSERT ON sagas "
                + "FOR EACH ROW EXECUTE FUNCTION fail_saga_insert()");

        assertThat(createError("key-saga-rollback", request(items(item("SKU-001", 1)))).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(count("orders")).isZero();
        assertThat(count("order_items")).isZero();
        assertThat(count("sagas")).isZero();
        assertThat(count("order_idempotency")).isZero();
    }

    @Test
    void reserveStepFailureRollsBackOrderAndSaga() {
        jdbc.execute("CREATE FUNCTION fail_saga_step_insert() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN RAISE EXCEPTION 'injected step failure'; END $$");
        jdbc.execute("CREATE TRIGGER fail_saga_step_trigger BEFORE INSERT ON saga_steps "
                + "FOR EACH ROW EXECUTE FUNCTION fail_saga_step_insert()");

        assertThat(createError("key-step-rollback", request(items(item("SKU-001", 1)))).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(count("orders")).isZero();
        assertThat(count("sagas")).isZero();
        assertThat(count("saga_steps")).isZero();
        assertThat(count("saga_intents")).isZero();
        assertThat(count("payment_obligations")).isZero();
        assertThat(count("saga_attempts")).isZero();
        assertThat(count("order_idempotency")).isZero();
    }

    @Test
    void persistedSagaAndReserveSnapshotCanBeReadBack() {
        var created = create("key-read-saga", request(items(item("SKU-002", 1), item("SKU-001", 2)))).getBody();
        var saga = sagaRepository.findByOrderId(created.orderId()).orElseThrow();
        var steps = sagaRepository.findSteps(saga.sagaId());

        assertThat(saga.status()).isEqualTo("RUNNING");
        assertThat(steps).singleElement().satisfies(step -> {
            assertThat(step.operation()).isEqualTo("RESERVE");
            assertThat(step.requestPayload()).contains("\"SKU-001\"").contains("\"SKU-002\"");
            assertThat(step.requestPayload()).doesNotContain("schemaVersion");
            var intent = jdbc.queryForMap("""
                    SELECT i.intent_id,i.command_id,i.status,i.issued_generation,i.dispatch_generation,
                        i.dispatch_authorized_at,o.reservation_id,s.forward_dispatch_open,s.claim_token,s.lease_until
                    FROM saga_intents i JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                    """);
            String canonical = """
                    {"intentId":"%s","items":[{"quantity":2,"sku":"SKU-001"},{"quantity":1,"sku":"SKU-002"}],"operation":"RESERVE","orderId":"%s","reservationId":"%s","storeId":"STORE-001"}
                    """.strip().formatted(intent.get("intent_id"), created.orderId(), intent.get("reservation_id"));
            assertThat(step.payloadHash()).isEqualTo(sha256(canonical));
            assertThat(step.commandId()).isEqualTo(intent.get("command_id"));
            assertThat(intent).containsEntry("status", "AUTHORIZED").containsEntry("issued_generation", 0L)
                    .containsEntry("forward_dispatch_open", true).containsEntry("claim_token", null)
                    .containsEntry("lease_until", null).containsEntry("dispatch_generation", null)
                    .containsEntry("dispatch_authorized_at", null);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> sagaRepository.insertAttempt(
                    step.stepId(), "SEND", UUID.randomUUID(), 1)).isInstanceOf(IllegalStateException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> sagaRepository.bootstrapReserve(created.orderId(), "CUSTOMER-001",
                            intent.get("reservation_id").toString(), "STORE-001", List.of(item("SKU-001", 1)))))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(count("saga_attempts")).isZero();
            UUID intentId = (UUID) intent.get("intent_id");
            var request = new Invocation(UUID.randomUUID(), created.orderId(), intentId, "RESERVE",
                    step.commandId(), "fresh-target", null, step.payloadHash(), UUID.randomUUID(), 1,
                    "inventory-service");
            assertThat(gate.decide("inventory-service", "gate:" + intentId + ":fresh-target:v1",
                    "corr-test", request).decision()).isEqualTo("DENIED");
        });
    }

    private org.springframework.http.ResponseEntity<OrderResponse> create(String key, Map<String, Object> body) {
        return http.exchange("/api/v1/orders", HttpMethod.POST, new HttpEntity<>(body, headers(key)),
                OrderResponse.class);
    }

    private org.springframework.http.ResponseEntity<ErrorResponse> createError(String key, Map<String, Object> body) {
        return http.exchange("/api/v1/orders", HttpMethod.POST, new HttpEntity<>(body, headers(key)),
                ErrorResponse.class);
    }

    private org.springframework.http.ResponseEntity<ErrorResponse> rawCreate(String key, String body,
            boolean includeCorrelation) {
        var headers = headers(key);
        if (!includeCorrelation) {
            headers.remove("X-Correlation-Id");
        }
        return http.exchange("/api/v1/orders", HttpMethod.POST, new HttpEntity<>(body, headers),
                ErrorResponse.class);
    }

    private HttpHeaders headers(String key) {
        var headers = new HttpHeaders();
        headers.addAll(customerSession);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) headers.set("Idempotency-Key", key);
        headers.set("X-Client-Id", "CLIENT-001");
        headers.set("X-Correlation-Id", "corr-test");
        return headers;
    }

    private static Map<String, Object> request(List<Map<String, Object>> items) {
        return Map.of("storeId", "STORE-001", "items", items, "paymentMethod", "MOCK_BALANCE", "paymentConsent", true);
    }

    @SafeVarargs
    private static List<Map<String, Object>> items(Map<String, Object>... items) {
        return List.of(items);
    }

    private static Map<String, Object> item(String sku, int quantity) {
        return Map.of("sku", sku, "quantity", quantity);
    }

    private static String jsonWithItems(String items) {
        return "{\"storeId\":\"STORE-001\",\"paymentMethod\":\"MOCK_BALANCE\",\"paymentConsent\":true,\"items\":"
                + items + "}";
    }

    @Test
    void stableCatalogRejectionReplaysAfterProductIsAdded() {
        var body = request(items(item("MISSING", 1)));
        var first = createError("stable-rejection", body);
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency)
                VALUES ('STORE-001','MISSING','Added now',100,'VND')
                """);
        var retry = headers("stable-rejection");
        retry.set("X-Correlation-Id", "new-correlation");
        var replay = http.exchange("/api/v1/orders", HttpMethod.POST, new HttpEntity<>(body, retry), ErrorResponse.class);
        assertThat(replay.getStatusCode()).isEqualTo(first.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("corr-test");
        assertThat(count("orders")).isZero();
        assertThat(create("new-key", body).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void catalogRejectsMissingOrUnknownStoreAndUsesDecimalStringPrices() {
        String path = "/api/v1/catalog/items";
        var session = new HttpEntity<>(customerSession);
        var invalid = http.exchange(path, HttpMethod.GET, session, ErrorResponse.class);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.getBody().error().code()).isEqualTo("INVALID_STORE");
        var absent = http.exchange(path + "?storeId=ABSENT", HttpMethod.GET, session, ErrorResponse.class);
        assertThat(absent.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(absent.getBody().error().code()).isEqualTo("CATALOG_NOT_FOUND");
        var catalog = http.exchange(path + "?storeId=STORE-002", HttpMethod.GET, session, JsonNode.class).getBody();
        assertThat(catalog.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("storeId", "currency", "priceVersion", "items");
        assertThat(catalog.path("storeId").textValue()).isEqualTo("STORE-002");
        assertThat(catalog.path("currency").textValue()).isEqualTo("VND");
        assertThat(catalog.path("priceVersion").textValue()).isNotBlank();
        assertThat(catalog.path("items")).containsExactly(json.createObjectNode().put("sku", "SKU-001")
                .put("name", "Other store product").put("unitPrice", "1.00").put("availableForOrder", true));
    }

    @Test
    void catalogVersionTracksAddEditAndDeleteAndSupportsConditionalGet() {
        String path = "/api/v1/catalog/items?storeId=STORE-001";
        var before = http.exchange(path, HttpMethod.GET, new HttpEntity<>(customerSession), JsonNode.class);
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(before.getBody().path("items").get(0).path("availableForOrder").asBoolean()).isFalse();
        assertThat(before.getHeaders().getETag()).isEqualTo("\"" + before.getBody().path("priceVersion").asText() + "\"");
        var conditional = new HttpHeaders();
        conditional.addAll(customerSession);
        conditional.setIfNoneMatch(before.getHeaders().getETag());
        assertThat(http.exchange(path, HttpMethod.GET, new HttpEntity<>(conditional), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_MODIFIED);
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency)
                VALUES ('STORE-001','ADDED','Added',100,'VND')
                """);
        var added = http.exchange(path, HttpMethod.GET, new HttpEntity<>(conditional), JsonNode.class);
        assertThat(added.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(added.getHeaders().getETag()).isNotEqualTo(before.getHeaders().getETag());
        jdbc.update("UPDATE product_catalog SET unit_price=200 WHERE store_id='STORE-001' AND sku='ADDED'");
        var edited = http.exchange(path, HttpMethod.GET, new HttpEntity<>(customerSession), JsonNode.class);
        assertThat(edited.getHeaders().getETag()).isNotEqualTo(added.getHeaders().getETag());
        jdbc.update("DELETE FROM product_catalog WHERE store_id='STORE-001' AND sku='ADDED'");
        assertThat(http.exchange(path, HttpMethod.GET, new HttpEntity<>(customerSession), JsonNode.class)
                .getHeaders().getETag()).isEqualTo(before.getHeaders().getETag());
    }

    @Test
    void legacyScopeNeverGrantsReadOrReplayEvenWhenItMatchesThePrincipal() {
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at)
                VALUES ('ORD-LEGACY','CUSTOMER-001','CUSTOMER-001','STORE-001',100,'VND','RES-LEGACY',
                    'legacy-correlation',clock_timestamp(),clock_timestamp(),clock_timestamp()+interval '15 min')
                """);
        jdbc.update("""
                INSERT INTO idempotency_records(scope,idempotency_key,operation,payload_hash,request_payload,
                    status,response_code,response_payload,resource_id,order_id,completed_at)
                VALUES ('CUSTOMER-001','legacy-key','CREATE_ORDER',repeat('a',64),'{}','COMPLETED',202,
                    '{"orderId":"ORD-LEGACY"}','ORD-LEGACY','ORD-LEGACY',clock_timestamp())
                """);
        String historic = jdbc.queryForObject("SELECT to_jsonb(i)::text FROM idempotency_records i", String.class);
        assertDenied("ORDER_ACCESS_DENIED", () -> orders.get("ORD-LEGACY", principal("customer-one")));
        var result = create("legacy-key", request(items(item("SKU-001", 1))));
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(result.getBody().orderId()).isNotEqualTo("ORD-LEGACY");
        assertThat(jdbc.queryForObject("SELECT to_jsonb(i)::text FROM idempotency_records i", String.class))
                .isEqualTo(historic);
    }

    @Test
    void transientFailureRollsBackClaimAndAllowsSameKeyToSucceed() {
        jdbc.execute("""
                CREATE FUNCTION fail_saga_step_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'retry transaction' USING ERRCODE='40001'; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_saga_step_trigger BEFORE INSERT ON saga_steps
                FOR EACH ROW EXECUTE FUNCTION fail_saga_step_insert()
                """);
        var body = request(items(item("SKU-001", 1)));
        var transientError = createError("transient", body);
        assertThat(transientError.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        for (String table : List.of("orders", "order_items", "payment_obligations", "sagas", "saga_intents",
                "saga_steps", "order_idempotency")) {
            assertThat(count(table)).as(table).isZero();
        }
        jdbc.execute("DROP TRIGGER fail_saga_step_trigger ON saga_steps");
        assertThat(create("transient", body).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void catalogUpdateWaitsForCreateToCommitItsPriceSnapshot() throws Exception {
        jdbc.execute("""
                CREATE FUNCTION hold_order_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_advisory_xact_lock(26001); RETURN NEW; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER hold_order_insert_trigger BEFORE INSERT ON orders
                FOR EACH ROW EXECUTE FUNCTION hold_order_insert()
                """);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var futures = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.execute("SELECT pg_advisory_xact_lock(26001)");
                var create = executor.submit(() -> create("locked-price", request(
                        items(item("SKU-001", 1), item("SKU-002", 1)))));
                awaitWaitingQuery("advisory", "INSERT INTO orders%");
                var update = executor.submit(() -> jdbc.update("""
                        UPDATE product_catalog SET unit_price=10 WHERE store_id='STORE-001' AND sku LIKE 'SKU-%'
                        """));
                awaitWaitingQuery("transactionid", "UPDATE product_catalog SET unit_price=10%");
                return Map.entry(create, update);
            });
            var accepted = futures.getKey().get(10, TimeUnit.SECONDS);
            assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(futures.getValue().get(10, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(orders.get(accepted.getBody().orderId(), principal("customer-one")).totalAmount())
                    .isEqualTo("200000.00");
            var later = create("new-price", request(items(item("SKU-001", 1), item("SKU-002", 1))));
            assertThat(orders.get(later.getBody().orderId(), principal("customer-one")).totalAmount()).isEqualTo("20.00");
        } finally {
            executor.shutdownNow();
        }
    }

    private void awaitWaitingQuery(String waitEvent, String queryPattern) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            jdbc.execute("SELECT pg_stat_clear_snapshot()");
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE wait_event=? AND query LIKE ?)
                    """, Boolean.class, waitEvent, queryPattern))) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("Query did not wait on " + waitEvent + ": " + queryPattern);
    }

    @Test
    void rejectsOverflowAndMixedCurrencyWithoutCreatingAnOrder() {
        assertThat(createError("overflow", request(items(item("SKU-001", Integer.MAX_VALUE),
                item("SKU-001", 1)))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(createError("order-total", request(items(item("SKU-001", Integer.MAX_VALUE))))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        jdbc.update("UPDATE product_catalog SET currency='USD' WHERE store_id='STORE-001' AND sku='SKU-002'");
        assertThat(createError("mixed", request(items(item("SKU-001", 1), item("SKU-002", 1))))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("orders")).isZero();
        assertThat(count("order_idempotency")).isEqualTo(2);
    }

    private HttpHeaders login(String username) {
        return login(http, username, "order-test-password");
    }

    static HttpHeaders login(TestRestTemplate http, String username, String password) {
        var bootstrap = http.getForEntity("/api/v1/auth/csrf", JsonNode.class);
        assertThat(bootstrap.getStatusCode()).isEqualTo(HttpStatus.OK);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, sessionCookie(bootstrap.getHeaders()));
        headers.set("X-CSRF-TOKEN", bootstrap.getBody().path("token").asText());
        var login = http.postForEntity("/api/v1/auth/login",
                new HttpEntity<>(Map.of("username", username, "password", password), headers), Void.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        headers.set(HttpHeaders.COOKIE, sessionCookie(login.getHeaders()));
        headers.remove("X-CSRF-TOKEN");
        var authenticated = http.exchange("/api/v1/auth/csrf", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class);
        assertThat(authenticated.getStatusCode()).isEqualTo(HttpStatus.OK);
        headers.set("X-CSRF-TOKEN", authenticated.getBody().path("token").asText());
        return headers;
    }

    private static String sessionCookie(HttpHeaders headers) {
        return headers.getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(cookie -> cookie.startsWith("ROWSESSION=")).findFirst().orElseThrow().split(";", 2)[0];
    }

    private OrderPrincipal principal(String username) {
        return (OrderPrincipal) users.loadUserByUsername(username);
    }

    private static void assertDenied(String code, Runnable query) {
        org.assertj.core.api.Assertions.assertThatThrownBy(query::run).isInstanceOfSatisfying(
                OrderException.class, error -> assertThat(error.code()).isEqualTo(code));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }
}
