package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import com.example.orderworkflow.order.repository.OrderGateAuthority;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "management.health.rabbit.enabled=false",
        "server.servlet.session.timeout=3s", "order.auth.absolute-timeout=30s",
        "order.auth.rate-window=60s", "order.auth.login-limit=5", "order.auth.csrf-limit=8"})
class OrderAuthIntegrationTests {
    private static final String AUTH = "/api/v1/auth";
    private static final String CUSTOMER = "auth-customer";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String GATE = "/internal/v1/saga/gate-invocations";
    private static final UUID GATE_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final String INVENTORY_TOKEN = randomBearer();
    private static final String PAYMENT_TOKEN = randomBearer();
    private static final String TLS_PASSWORD = UUID.randomUUID().toString();
    private static final Path KEYSTORE = makeKeyStore();
    static final HttpClient HTTP = makeClient();

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> INVENTORY_TOKEN);
        registry.add("ORDER_INTERNAL_PAYMENT_TOKEN", () -> PAYMENT_TOKEN);
        httpsSettings(registry);
    }

    static void httpsSettings(DynamicPropertyRegistry registry) {
        registry.add("server.ssl.enabled", () -> true);
        registry.add("server.ssl.key-store", KEYSTORE::toUri);
        registry.add("server.ssl.key-store-password", () -> TLS_PASSWORD);
        registry.add("server.ssl.key-store-type", () -> "PKCS12");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @MockitoBean(name = "orderAuthClock") Clock clock;
    @MockitoBean OrderGateAuthority gate;
    @LocalServerPort int port;
    private final AtomicReference<Instant> now = new AtomicReference<>();

    @BeforeEach
    void seedUsers() {
        now.set(Instant.now().plusSeconds(3600L * TEST_WINDOWS.incrementAndGet()));
        when(clock.instant()).thenAnswer(invocation -> now.get());
        var decision = new OrderGateAuthority.Decision(GATE_ID,
                UUID.fromString("20000000-0000-0000-0000-000000000001"), "ACCEPTED", null,
                Instant.parse("2026-12-05T00:00:00Z"), 1);
        when(gate.query(anyString(), any(UUID.class))).thenReturn(java.util.Optional.of(decision));
        when(gate.decide(anyString(), anyString(), anyString(), any())).thenReturn(decision);
        String hash = encoder.encode(PASSWORD);
        jdbc.update("""
                INSERT INTO users(principal_id, username, password_hash, display_name, roles, status)
                VALUES ('AUTH-A', ?, ?, 'Customer A', ARRAY['CUSTOMER'], 'ACTIVE'),
                       ('AUTH-DISABLED', 'disabled', ?, 'Disabled', ARRAY['CUSTOMER'], 'DISABLED'),
                       ('AUTH-LEGACY', NULL, NULL, NULL, ARRAY[]::text[], 'LEGACY_PENDING'),
                       ('AUTH-OPERATOR', 'operator', ?, 'Operator', ARRAY['OPERATOR'], 'ACTIVE'),
                       ('AUTH-SERVICE', 'svc-role', ?, 'Service', ARRAY['CUSTOMER','SERVICE_GATE_INVOKE'], 'ACTIVE')
                ON CONFLICT DO NOTHING
                """, CUSTOMER, hash, hash, hash, hash);
    }

    private static final java.util.concurrent.atomic.AtomicInteger TEST_WINDOWS =
            new java.util.concurrent.atomic.AtomicInteger();

    @Test
    void loginRotatesSessionAndCsrfAndPersistsMinimalPrincipal(CapturedOutput output) throws Exception {
        expect(request("GET", AUTH + "/me", null, null, null), 401);
        var bootstrap = bootstrap(null);
        assertThat(bootstrap.sessionCookie()).contains("HttpOnly", "Secure", "SameSite=Lax");
        String credentials = json.writeValueAsString(Map.of("username", CUSTOMER, "password", PASSWORD));
        expect(request("POST", AUTH + "/login", bootstrap.session(), null, credentials), 403);
        expect(request("POST", AUTH + "/login", bootstrap.session(), "incorrect", credentials), 403);
        var login = login(bootstrap, CUSTOMER, PASSWORD);
        expect(login, 204);
        assertThat(login.body()).isEmpty();
        String rowSession = cookie(login, "ROWSESSION");
        assertThat(rowSession.split(";", 2)[1]).contains("HttpOnly", "Secure", "SameSite=Lax");
        assertThat(login.headers().allValues("Set-Cookie").stream()
                .map(value -> value.substring(0, value.indexOf('=')))).containsExactly("ROWSESSION");
        String session = cookieValue(rowSession);
        assertThat(session).isNotEqualTo(bootstrap.session());
        expect(request("GET", AUTH + "/me", bootstrap.session(), null, null), 401);
        var me = request("GET", AUTH + "/me", session, null, null);
        expect(me, 200);
        assertThat(json.readTree(me.body())).isEqualTo(json.readTree("""
                {"principalId":"AUTH-A","displayName":"Customer A","roles":["CUSTOMER"]}
                """));
        var refreshed = bootstrap(session);
        assertThat(refreshed.token().equals(bootstrap.token())).isFalse();
        expect(request("POST", AUTH + "/logout", session, bootstrap.token(), null), 403);
        expect(request("POST", AUTH + "/logout", session, refreshed.token(), null), 204);
        expect(request("GET", AUTH + "/me", session, null, null), 401);
        expect(request("GET", "/api/v1/orders/ORD-1", session, null, null), 401);
        assertThat(output.getAll()).contains("Order login accepted")
                .doesNotContain(bootstrap.token(), refreshed.token(), PASSWORD, session, "{bcrypt}");
    }

    @Test
    void bootstrapLogoutAndRepeatedLogoutRequireHeaderToken() throws Exception {
        expect(request("POST", AUTH + "/logout", null, null, null), 403);
        var first = bootstrap(null);
        expect(request("POST", AUTH + "/logout?_csrf=" + first.token(), first.session(), null, null), 403);
        expect(request("POST", AUTH + "/logout", first.session(), "incorrect", null), 403);
        var signedOut = request("POST", AUTH + "/logout", first.session(), first.token(), null);
        expect(signedOut, 204);
        assertThat(cookie(signedOut, "ROWSESSION")).contains("Max-Age=0");
        expect(request("POST", AUTH + "/logout", first.session(), first.token(), null), 403);
        var repeated = bootstrap(first.session());
        expect(request("POST", AUTH + "/logout", repeated.session(), repeated.token(), null), 204);
    }

    @Test
    void expiredSessionAllowsOnlyFreshBootstrapAndLeavesDurableRowsUntouched() throws Exception {
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES ('AUTH-STORE','AUTH-SKU','Auth fixture',100,'VND',true) ON CONFLICT DO NOTHING
                """);
        var login = login(bootstrap(null), CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        var authorized = bootstrap(session);
        String key = UUID.randomUUID().toString();
        String body = """
                {"storeId":"AUTH-STORE","items":[{"sku":"AUTH-SKU","quantity":1}],
                    "paymentMethod":"MOCK_BALANCE","paymentConsent":true}
                """;
        var create = HttpRequest.newBuilder(uri("/api/v1/orders"))
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .header("Cookie", "ROWSESSION=" + session).header("X-CSRF-TOKEN", authorized.token())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var accepted = HTTP.send(create, HttpResponse.BodyHandlers.ofString());
        expect(accepted, 202);
        String orderId = json.readTree(accepted.body()).path("orderId").asText();
        var snapshot = durableRows(orderId);
        assertThat(snapshot).hasSize(3);

        expect(request("GET", AUTH + "/me", session, null, null), 200);
        now.updateAndGet(t -> t.plusSeconds(30));
        expect(request("GET", "/api/v1/orders/" + orderId, session, null, null), 401);
        expect(HTTP.send(create, HttpResponse.BodyHandlers.ofString()), 401);
        expect(request("GET", AUTH + "/me", session, null, null), 401);
        var afterExpiry = bootstrap(session);
        expect(request("POST", AUTH + "/logout", afterExpiry.session(), afterExpiry.token(), null), 204);
        assertThat(durableRows(orderId)).isEqualTo(snapshot);
    }

    @Test
    void idleTimeoutExpiresServletSessionEvenBeforeAbsoluteDeadline() throws Exception {
        var bootstrap = bootstrap(null);
        var login = login(bootstrap, CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        expect(request("GET", AUTH + "/me", session, null, null), 200);
        Thread.sleep(Duration.ofMillis(3300).toMillis());
        expect(request("GET", AUTH + "/me", session, null, null), 401);
    }

    @Test
    void credentialsAreGenericAndLoginRateLimitIsEnforced() throws Exception {
        var bootstrap = bootstrap(null);
        for (String username : List.of(CUSTOMER, "nonexistent", "disabled", "AUTH-LEGACY", "nonexistent")) {
            var failed = login(bootstrap, username, CUSTOMER.equals(username) ? "wrong" : PASSWORD);
            expect(failed, 401);
            assertThat(json.readTree(failed.body()).at("/error/code").asText()).isEqualTo("INVALID_CREDENTIALS");
            assertThat(failed.body()).doesNotContain(username, PASSWORD, "{bcrypt}");
        }
        expect(login(bootstrap, CUSTOMER, PASSWORD), 429);
        expect(request("GET", AUTH + "/me", bootstrap.session(), null, null), 401);
    }

    @Test
    void csrfBootstrapRejectsCrossOriginAndHasASeparateRateLimit() throws Exception {
        var foreign = HttpRequest.newBuilder(uri(AUTH + "/csrf")).header("Origin", "https://other.example").build();
        expect(HTTP.send(foreign, HttpResponse.BodyHandlers.ofString()), 403);
        var bootstrap = bootstrap(null);
        for (int i = 1; i < 8; i++) bootstrap(bootstrap.session());
        expect(request("GET", AUTH + "/csrf", bootstrap.session(), null, null), 429);
        expect(login(bootstrap, CUSTOMER, PASSWORD), 204);
    }

    @Test
    void customerCreateRequiresCsrfAndLegacyIdentityIsRejected() throws Exception {
        var forged = HttpRequest.newBuilder(uri("/api/v1/orders/ORD-MISSING"))
                .header("X-Client-Id", "AUTH-A").build();
        expect(HTTP.send(forged, HttpResponse.BodyHandlers.ofString()), 401);
        var login = login(bootstrap(null), CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        var authorizedSession = bootstrap(session);
        expect(request("GET", "/api/v1/orders/ORD-MISSING", session, null, null), 404);
        expect(request("POST", "/api/v1/orders", session, null,
                "{\"customerId\":\"AUTH-LEGACY\"}"), 403);
        var forgedCreate = HttpRequest.newBuilder(uri("/api/v1/orders"))
                .header("Content-Type", "application/json").header("Idempotency-Key", "forged-customer")
                .header("Cookie", "ROWSESSION=" + session).header("X-CSRF-TOKEN", authorizedSession.token())
                .POST(HttpRequest.BodyPublishers.ofString("{\"customerId\":\"AUTH-LEGACY\"}")).build();
        expect(HTTP.send(forgedCreate, HttpResponse.BodyHandlers.ofString()), 400);
        expect(request("POST", "/api/v1/orders", null, null, "{}"), 401);
        expect(request("GET", "/api/v1/catalog/items?storeId=AUTH-STORE", null, null, null), 401);
    }

    @Test
    void paymentAttemptRouteIsDeniedByDefault() throws Exception {
        var authenticated = login(bootstrap(null), CUSTOMER, PASSWORD);
        expect(authenticated, 204);
        var session = bootstrap(cookieValue(cookie(authenticated, "ROWSESSION")));
        expect(request("POST", "/api/v1/orders/ORD-MISSING/payment-attempts", session.session(), session.token(),
                "{\"paymentMethod\":\"MOCK_BALANCE\",\"consentReference\":\"consent\"}"), 403);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "OPERATOR,ORDER_READ:*", "OPERATOR,ORDER_READ:ORD-*", "OPERATOR,ORDER_READ:",
            "CUSTOMER,OPERATOR", "OPERATOR,SERVICE_OPERATOR_RECONCILE", "OPERATOR,UNKNOWN",
            "OPERATOR,ORDER_READ:ORD-MISSING", "CUSTOMER,ORDER_READ:ORD-MISSING", "OPERATOR,OPERATOR"})
    void malformedRolesNeverBecomePublicAuthorities(String roles) throws Exception {
        jdbc.update("UPDATE users SET roles=string_to_array(?, ',') WHERE username='operator'", roles);
        try {
            var rejected = login(bootstrap(null), "operator", PASSWORD);
            expect(rejected, 401);
            assertThat(json.readTree(rejected.body()).at("/error/code").asText()).isEqualTo("INVALID_CREDENTIALS");
        } finally {
            jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR'] WHERE username='operator'");
        }
    }

    @Test
    void operatorIsAnIdentityOnlyAndServiceRolesCannotLogin() throws Exception {
        var bootstrap = bootstrap(null);
        var rejected = login(bootstrap, "svc-role", PASSWORD);
        expect(rejected, 401);
        assertThat(json.readTree(rejected.body()).at("/error/code").asText()).isEqualTo("INVALID_CREDENTIALS");
        expect(request("GET", AUTH + "/me", bootstrap.session(), null, null), 401);
        var login = login(bootstrap, "operator", PASSWORD);
        expect(login, 204);
        var session = cookieValue(cookie(login, "ROWSESSION"));
        var me = request("GET", AUTH + "/me", session, null, null);
        expect(me, 200);
        assertThat(json.readTree(me.body()).path("roles")).isEqualTo(json.createArrayNode().add("OPERATOR"));
        expect(request("GET", "/internal/v1/reconciliation/orders/ORD-1", session, null, null), 401);
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE username='operator'");
        try {
            expect(request("GET", AUTH + "/me", session, null, null), 401);
        } finally {
            jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR'] WHERE username='operator'");
        }
        expect(request("GET", AUTH + "/me", session, null, null), 401);
    }

    @Test
    void serviceCredentialsAreVerifiedAndNeverBecomePublicSessions(CapturedOutput output) throws Exception {
        String wrong = randomBearer();
        expect(internal("GET", GATE + "/" + GATE_ID, null, "corr-1", null, null), 401);
        expect(internal("GET", GATE + "/" + GATE_ID, wrong, "corr-1", null, null), 401);
        var inventory = internal("GET", GATE + "/" + GATE_ID, INVENTORY_TOKEN, "corr-1", null, null);
        expect(inventory, 200);
        assertThat(json.readTree(inventory.body()).path("decision").asText()).isEqualTo("ACCEPTED");
        assertThat(inventory.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(inventory.headers().firstValue("X-Correlation-Id")).contains("corr-1");
        var payment = internal("GET", GATE + "/" + GATE_ID, PAYMENT_TOKEN, "corr-1", null, null);
        expect(payment, 200);

        var bearerOnPublic = HttpRequest.newBuilder(uri(AUTH + "/me"))
                .header("Authorization", "Bearer " + PAYMENT_TOKEN).build();
        expect(HTTP.send(bearerOnPublic, HttpResponse.BodyHandlers.ofString()), 401);
        var login = login(bootstrap(null), CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        var browserOnInternal = HttpRequest.newBuilder(uri(GATE + "/" + GATE_ID))
                .header("Cookie", "ROWSESSION=" + session).header("X-Correlation-Id", "corr-1").build();
        expect(HTTP.send(browserOnInternal, HttpResponse.BodyHandlers.ofString()), 401);
        assertThat(output.getAll()).contains("Order login accepted", "internal authentication rejected",
                "internal authentication accepted service=inventory-service",
                "internal authorization accepted service=payment-service")
                .doesNotContain(INVENTORY_TOKEN, PAYMENT_TOKEN, wrong, PASSWORD, session);
    }

    @Test
    void knownServiceCannotAccessOperatorRoutesOrUnauthorizedMethodsAndAliases(CapturedOutput output)
            throws Exception {
        expect(internal("GET", "/internal/v1/reconciliation/orders/order-1", PAYMENT_TOKEN, "corr-2", null, null), 403);
        expect(internal("POST", "/internal/v1/reconciliation/orders/order-1/decisions",
                INVENTORY_TOKEN, "corr-2", "cmd-1", "{}"), 403);
        expect(internal("GET", GATE, INVENTORY_TOKEN, "corr-2", null, null), 403);
        expect(internal("DELETE", GATE + "/" + GATE_ID, PAYMENT_TOKEN, "corr-2", "cmd-1", null), 403);
        expect(internal("GET", "/api/v1/saga/gate-invocations/inv-1", INVENTORY_TOKEN, "corr-2", null, null), 401);
        var unimplemented = internal("GET", "/internal/v1/saga/evidence/e-1", PAYMENT_TOKEN, "corr-2", null, null);
        expect(unimplemented, 404);
        assertThat(output.getAll()).contains("internal authorization denied service=payment-service")
                .doesNotContain(INVENTORY_TOKEN, PAYMENT_TOKEN);
    }

    @Test
    void validatesTracingBeforeCallingProbeHandler() throws Exception {
        expect(internal("GET", GATE + "/" + GATE_ID, PAYMENT_TOKEN, null, null, null), 400);
        expect(internal("GET", GATE + "/" + GATE_ID, PAYMENT_TOKEN, "invalid correlation", null, null), 400);
        expect(internal("POST", GATE, PAYMENT_TOKEN, "corr-1", null, "{}"), 400);
        var duplicate = HttpRequest.newBuilder(uri(GATE + "/inv-1"))
                .header("Authorization", "Bearer " + PAYMENT_TOKEN)
                .header("X-Correlation-Id", "corr-1").header("X-Correlation-Id", "corr-2").build();
        expect(HTTP.send(duplicate, HttpResponse.BodyHandlers.ofString()), 400);

        for (String payload : List.of(
                "{\"commandId\":\"CMD-1\"}",
                "{\"commandId\":\"cmd-1\",\"correlationId\":\"other\"}",
                "{\"commandId\":null}",
                "{\"commandId\":1}")) {
            var rejected = internal("POST", GATE, PAYMENT_TOKEN, "corr-1", "cmd-1", payload);
            expect(rejected, 400);
            assertThat(json.readTree(rejected.body()).at("/error/code").asText()).isEqualTo("HEADER_BODY_MISMATCH");
        }
        String command = "30000000-0000-0000-0000-000000000001";
        expect(internal("POST", GATE, PAYMENT_TOKEN, "corr-1", command, validGateBody(command)), 200);
    }

    @Test
    void preservesPrintableTracingIdsAcrossAuthenticatedHeadersAndBody() throws Exception {
        String correlation = "order:123/Trace+!";
        String command = "30000000-0000-0000-0000-000000000001";
        String payload = validGateBody(command);
        var accepted = internal("POST", GATE, PAYMENT_TOKEN, correlation, command, payload);
        expect(accepted, 200);
        assertThat(accepted.headers().firstValue("X-Correlation-Id")).contains(correlation);
        expect(internal("GET", GATE + "/" + GATE_ID, PAYMENT_TOKEN, "c".repeat(128), null, null), 200);
        expect(internal("GET", GATE + "/" + GATE_ID, PAYMENT_TOKEN, "c".repeat(129), null, null), 400);
        expect(internal("POST", GATE, PAYMENT_TOKEN, correlation, "d".repeat(129), "{}"), 400);
        expect(internal("POST", GATE, PAYMENT_TOKEN, correlation, "", "{}"), 400);
        expect(internal("POST", GATE, PAYMENT_TOKEN, correlation, "cmd with space", "{}"), 400);
        expect(internal("POST", GATE, randomBearer(), correlation, command, payload), 401);
        var mismatch = internal("POST", GATE, PAYMENT_TOKEN, correlation, command,
                json.writeValueAsString(Map.of("commandId", command, "correlationId", "order:123/trace+!")));
        expect(mismatch, 400);
        assertThat(mismatch.headers().firstValue("X-Correlation-Id")).contains(correlation);
        assertThat(json.readTree(mismatch.body()).at("/error/code").asText()).isEqualTo("HEADER_BODY_MISMATCH");
        assertThat(json.readTree(mismatch.body()).at("/error/correlationId").asText()).isEqualTo(correlation);

        var duplicateCommand = HttpRequest.newBuilder(uri(GATE)).header("Authorization", "Bearer " + PAYMENT_TOKEN)
                .header("X-Correlation-Id", correlation).header("X-Command-Id", command)
                .header("X-Command-Id", "other:command").POST(HttpRequest.BodyPublishers.noBody()).build();
        expect(HTTP.send(duplicateCommand, HttpResponse.BodyHandlers.ofString()), 400);
    }

    @Test
    void gateHttpContractRejectsNonCanonicalJsonAndReturnsExactDecisionSchema() throws Exception {
        String command = "30000000-0000-0000-0000-000000000001";
        String valid = validGateBody(command);
        var accepted = internal("POST", GATE, PAYMENT_TOKEN, "corr-contract", command, valid);
        expect(accepted, 200);
        assertThat(json.readTree(accepted.body()).fieldNames()).toIterable().containsExactlyInAnyOrder(
                "invocationId", "decisionId", "decision", "reasonCode", "decidedAt", "generation");
        assertThat(accepted.body()).doesNotContain("claimToken", "payloadHash", "destinationService");

        ObjectNode missingOrderId = (ObjectNode) json.readTree(valid);
        assertThat(missingOrderId.remove("orderId")).isNotNull();
        assertThat(missingOrderId.has("orderId")).isFalse();

        for (String invalid : List.of(
                valid + " {}",
                valid.replaceFirst("\\{", "{\"unknown\":1,"),
                valid.replace("\"generation\":1", "\"generation\":1.0"),
                valid.replace("\"generation\":1", "\"generation\":0"),
                valid.replace("\"attemptId\":\"50000000-0000-0000-0000-000000000001\"",
                        "\"attemptId\":null"),
                json.writeValueAsString(missingOrderId),
                valid.replace("\"commandId\":\"" + command + "\"",
                        "\"commandId\":\"" + command + "\",\"commandId\":\"" + command + "\""))) {
            assertThat(invalid).as("negative fixture must differ from the valid request").isNotEqualTo(valid);
            var rejected = internal("POST", GATE, PAYMENT_TOKEN, "corr-contract", command, invalid);
            expect(rejected, 400);
            assertThat(json.readTree(rejected.body()).at("/error/code").asText()).isEqualTo("VALIDATION_ERROR");
        }
        for (String invalidHash : List.of("", "A".repeat(64), "a".repeat(63), "g".repeat(64),
                "a".repeat(129))) {
            var rejected = internal("POST", GATE, PAYMENT_TOKEN, "corr-contract", command,
                    valid.replace("a".repeat(64), invalidHash));
            expect(rejected, 400);
            assertThat(json.readTree(rejected.body()).at("/error/code").asText())
                    .isEqualTo("INVALID_PAYLOAD_HASH");
        }
        expect(internal("GET", GATE + "/not-a-uuid", PAYMENT_TOKEN, "corr-contract", null, null), 400);
    }

    private HttpResponse<String> internal(String method, String path, String credential,
            String correlation, String command, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri(path));
        if (credential != null) request.header("Authorization", "Bearer " + credential);
        if (correlation != null) request.header("X-Correlation-Id", correlation);
        if (command != null) request.header("X-Command-Id", command);
        if ("POST".equals(method) && GATE.equals(path)) request.header("Idempotency-Key",
                "gate:40000000-0000-0000-0000-000000000001:TX-AUTH:v1");
        if (body != null) request.header("Content-Type", "application/json");
        return HTTP.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String validGateBody(String command) throws Exception {
        return json.writeValueAsString(Map.ofEntries(
                Map.entry("invocationId", GATE_ID.toString()), Map.entry("orderId", "ORD-AUTH"),
                Map.entry("intentId", "40000000-0000-0000-0000-000000000001"),
                Map.entry("operation", "CAPTURE"), Map.entry("commandId", command),
                Map.entry("targetTransactionId", "TX-AUTH"),
                Map.entry("attemptId", "50000000-0000-0000-0000-000000000001"),
                Map.entry("payloadHash", "a".repeat(64)),
                Map.entry("claimToken", "60000000-0000-0000-0000-000000000001"),
                Map.entry("generation", 1), Map.entry("destinationService", "payment-service")));
    }

    private static String randomBearer() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    private List<String> durableRows(String orderId) {
        return jdbc.queryForList("""
                SELECT to_jsonb(o)::text FROM orders o WHERE o.order_id=?
                UNION ALL SELECT to_jsonb(s)::text FROM sagas s WHERE s.order_id=?
                UNION ALL SELECT to_jsonb(i)::text FROM saga_intents i JOIN sagas s USING(saga_id) WHERE s.order_id=?
                ORDER BY 1
                """, String.class, orderId, orderId, orderId);
    }

    private record Bootstrap(String token, String session, String sessionCookie) {}

    private Bootstrap bootstrap(String existing) throws Exception {
        var response = request("GET", AUTH + "/csrf", existing, null, null);
        expect(response, 200);
        var body = json.readTree(response.body());
        assertThat(body.path("headerName").asText()).isEqualTo("X-CSRF-TOKEN");
        String csrfCookie = cookie(response, "XSRF-TOKEN");
        assertThat(csrfCookie.split(";", 2)[1]).contains("HttpOnly", "Secure", "SameSite=Lax");
        assertThat(cookieValue(csrfCookie).equals(body.path("token").asText())).isTrue();
        String sessionCookie = response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("ROWSESSION=")).findFirst().orElse(null);
        return new Bootstrap(body.path("token").asText(), sessionCookie == null ? existing : cookieValue(sessionCookie),
                sessionCookie);
    }

    private HttpResponse<String> login(Bootstrap bootstrap, String username, String password) throws Exception {
        return request("POST", AUTH + "/login", bootstrap.session(), bootstrap.token(),
                json.writeValueAsString(Map.of("username", username, "password", password)));
    }

    private HttpResponse<String> request(String method, String path, String session, String csrf, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(uri(path));
        if ("POST".equals(method)) request.header("Origin", "https://localhost:" + port);
        if (session != null) request.header("Cookie", "ROWSESSION=" + session);
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        if (body != null) request.header("Content-Type", "application/json");
        return HTTP.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) { return URI.create("https://localhost:" + port + path); }

    private static String cookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith(name + "="))
                .findFirst().orElseThrow();
    }

    private static String cookieValue(String cookie) {
        return cookie.split(";", 2)[0].split("=", 2)[1];
    }

    private static void expect(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
    }

    private static Path makeKeyStore() {
        try {
            Path dir = Files.createTempDirectory("order-auth-tls");
            Path store = dir.resolve("localhost.p12");
            dir.toFile().deleteOnExit();
            store.toFile().deleteOnExit();
            var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
            var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "localhost",
                    "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                    "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", TLS_PASSWORD,
                    "-validity", "2", "-noprompt").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            if (process.waitFor() != 0) throw new IllegalStateException("Could not create test certificate");
            return store;
        } catch (Exception error) {
            throw new IllegalStateException("Could not set up HTTPS test", error);
        }
    }

    private static HttpClient makeClient() {
        try (var stream = Files.newInputStream(KEYSTORE)) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(stream, TLS_PASSWORD.toCharArray());
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var tls = SSLContext.getInstance("TLS");
            tls.init(null, trust.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(tls).build();
        } catch (Exception error) {
            throw new IllegalStateException("Could not trust HTTPS test certificate", error);
        }
    }
}
