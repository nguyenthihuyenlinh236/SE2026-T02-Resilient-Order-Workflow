package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orderworkflow.order.orchestration.ForwardHttpClient;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.ForwardProgress;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Explicitly opt in with -Dtest.inventory.jar=/absolute/path/to/the/Inventory/Boot.jar. */
@EnabledIfSystemProperty(named = "test.inventory.jar", matches = ".+")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.health.rabbit.enabled=false", "order.evidence.proof.ssl-bundle=reserve-fixture"})
class RealInventoryReserveIntegrationTests {
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final String ORDER_TOKEN = randomToken();
    private static final String INVENTORY_TOKEN = randomToken();
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) static Path artifacts;
    private static int inventoryPort;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) throws Exception {
        if (!POSTGRES.isRunning()) POSTGRES.start();
        try (var socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            inventoryPort = socket.getLocalPort();
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> INVENTORY_TOKEN);
        registry.add("order.evidence.proof.inventory.base-url", () -> inventoryOrigin().toString());
        registry.add("order.evidence.proof.inventory.bearer-token", () -> ORDER_TOKEN);
        OrderAuthIntegrationTests.httpsSettings((name, supplier) -> {
            registry.add(name, supplier);
            if (name.startsWith("server.ssl.key-store")) {
                registry.add("spring.ssl.bundle.jks.reserve-fixture.truststore."
                        + switch (name) {
                            case "server.ssl.key-store" -> "location";
                            case "server.ssl.key-store-password" -> "password";
                            default -> "type";
                        }, supplier);
            }
        });
    }

    @Autowired JdbcTemplate order;
    @Autowired SagaRepository sagas;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired ForwardProgress progress;
    @Autowired PlatformTransactionManager transactions;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired TestRestTemplate publicHttp;
    @Autowired Environment settings;
    @LocalServerPort int orderPort;
    private Process inventoryProcess;
    private JdbcTemplate inventory;

    @BeforeAll
    void startRealInventory() throws Exception {
        order.execute("CREATE DATABASE reserve_fixture");
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/reserve_fixture");
        inventory = new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        Path jar = Path.of(System.getProperty("test.inventory.jar")).toAbsolutePath();
        assertThat(jar).isRegularFile();
        var store = settings.getRequiredProperty("server.ssl.key-store");
        var password = settings.getRequiredProperty("server.ssl.key-store-password");
        var keys = java.security.KeyStore.getInstance("PKCS12");
        try (var input = java.nio.file.Files.newInputStream(Path.of(URI.create(store)))) {
            keys.load(input, password.toCharArray());
        }
        var trust = java.security.KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("order-fixture", keys.getCertificate(keys.aliases().nextElement()));
        var trustPath = artifacts.resolve("trust.p12");
        try (var output = java.nio.file.Files.newOutputStream(trustPath)) {
            trust.store(output, password.toCharArray());
        }
        var log = artifacts.resolve("inventory.log");
        var launcher = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djavax.net.ssl.trustStore=" + trustPath, "-Djavax.net.ssl.trustStorePassword=" + password,
                "-jar", jar.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        launcher.environment().putAll(Map.ofEntries(
                Map.entry("SPRING_DATASOURCE_URL", url),
                Map.entry("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername()),
                Map.entry("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword()),
                Map.entry("SERVER_ADDRESS", "127.0.0.1"),
                Map.entry("SERVER_PORT", Integer.toString(inventoryPort)),
                Map.entry("SERVER_SSL_ENABLED", "true"),
                Map.entry("SERVER_SSL_KEY_STORE", store),
                Map.entry("SERVER_SSL_KEY_STORE_PASSWORD", password),
                Map.entry("SERVER_SSL_KEY_STORE_TYPE", "PKCS12"),
                Map.entry("MANAGEMENT_HEALTH_RABBIT_ENABLED", "false"),
                Map.entry("INVENTORY_INTERNAL_ORDER_TOKEN", ORDER_TOKEN),
                Map.entry("ORDER_INTERNAL_INVENTORY_TOKEN", INVENTORY_TOKEN),
                Map.entry("INVENTORY_ORDER_GATE_ORIGIN", orderOrigin().toString())));
        inventoryProcess = launcher.start();
        var probe = HttpRequest.newBuilder(inventoryOrigin().resolve("/actuator/health"))
                .timeout(Duration.ofSeconds(1)).GET().build();
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        boolean ready = false;
        while (inventoryProcess.isAlive() && System.nanoTime() < deadline) {
            try {
                ready = send(probe).statusCode() == 200;
            } catch (java.io.IOException starting) {
                // The listener opens after migrations complete.
            }
            if (ready) break;
            Thread.sleep(150);
        }
        assertThat(ready).as("Inventory startup, log at %s", log).isTrue();
        var requests = new JdkClientHttpRequestFactory(OrderAuthIntegrationTests.HTTP);
        requests.setReadTimeout(HTTP_TIMEOUT);
        publicHttp.getRestTemplate().setRequestFactory(requests);
        publicHttp.getRestTemplate().setUriTemplateHandler(new DefaultUriBuilderFactory(orderOrigin().toString()));
    }

    @AfterAll
    void stopInventory() throws Exception {
        if (inventoryProcess != null && inventoryProcess.isAlive()) {
            inventoryProcess.destroy();
            if (!inventoryProcess.waitFor(5, TimeUnit.SECONDS)) {
                inventoryProcess.destroyForcibly();
                assertThat(inventoryProcess.waitFor(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    enum Scenario { RESERVED, REJECTED, UNRESOLVED, EXPIRED }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void authenticatedCreateToFirstCaptureIntent(Scenario scenario) throws Exception {
        String orderId = create(scenario);
        var reserve = sagas.findSteps(sagas.findByOrderId(orderId).orElseThrow().sagaId()).get(0);
        var business = CanonicalJson.object(json, reserve.requestPayload().getBytes(StandardCharsets.UTF_8));
        UUID intentId = UUID.fromString(business.path("intentId").asText());
        assertThat(reserve.operation()).isEqualTo("RESERVE");
        assertThat(reserve.payloadHash()).isEqualTo(CanonicalJson.sha256(business));
        assertThat(reserve.idempotencyKey()).isEqualTo("reserve:" + orderId + ":v1");
        int available = scenario == Scenario.REJECTED ? 1 : 10;
        inventory.update("""
                INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                VALUES (?, 'SKU-001', ?, 'Fixture', ?)
                """, UUID.randomUUID(), scenario.name(), available);
        var client = new ForwardHttpClient(inventoryOrigin(), ORDER_TOKEN, HTTP_TIMEOUT,
                OrderAuthIntegrationTests.HTTP.sslContext(), json);
        var unavailable = new ForwardHttpClient(inventoryOrigin(), randomToken(), HTTP_TIMEOUT,
                OrderAuthIntegrationTests.HTTP.sslContext(), json);
        var runner = new ForwardRunner(sagas, new ForwardSagaOrchestrator(sagas, persistence,
                scenario == Scenario.UNRESOLVED ? unavailable : client, null), progress);
        var driver = new ControlledForwardTestDriver(runner, sagas, order, transactions, Duration.ofMinutes(2));
        assertThat(driver.tick().slot()).isEqualTo(ControlledForwardTestDriver.Slot.CLAIMED);
        var handle = driver.held();
        assertThat(handle.orderId()).isEqualTo(orderId);
        var claim = handle.claim();
        var stale = new SagaRepository.ForwardClaim(orderId, new SagaPersistenceRepository.Claim(
                UUID.randomUUID(), claim.generation(), claim.leaseUntil()));
        assertThat(runner.runOnce(stale)).isEqualTo(ForwardRunner.Outcome.WAITING);
        assertThat(sendCount(reserve.stepId())).isZero();
        assertNoCapture(orderId);

        var sent = driver.tick();
        assertThat(sendCount(reserve.stepId())).isOne();
        var gates = order.queryForList("""
                SELECT g.decision, g.generation, i.dispatch_authorized_at <= g.decided_at AS send_precedes_gate
                FROM gate_invocations g JOIN saga_intents i USING(intent_id) WHERE g.intent_id=?
                """, intentId);
        assertNoCapture(orderId);
        var proofRequest = HttpRequest.newBuilder(inventoryOrigin().resolve("/internal/v1/journal-proofs/"
                + intentId + "/versions/1?operation=RESERVE&commandId=" + reserve.commandId()))
                .timeout(HTTP_TIMEOUT).header("Authorization", "Bearer " + ORDER_TOKEN)
                .header("X-Correlation-Id", reserve.correlationId()).GET().build();
        var proof = send(proofRequest);
        if (scenario == Scenario.UNRESOLVED) {
            assertThat(sent.action()).isEqualTo(ForwardRunner.Outcome.UNRESOLVED);
            assertThat(gates).isEmpty();
            assertThat(proof.statusCode()).isEqualTo(404);
            assertThat(driver.tick().slot()).isEqualTo(ControlledForwardTestDriver.Slot.UNRESOLVED);
            assertThat(inventoryCount("reservations", orderId)).isZero();
            assertThat(order.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=?",
                    Integer.class, orderId)).isZero();
            assertStock(scenario, available, 0);
            assertNoCapture(orderId);
            assertNoOutbox(orderId);
            System.out.printf("Reserve unresolved: order=%s correlation=%s proof=404, no Gate, reservation or Capture%n",
                    orderId, reserve.correlationId());
            return;
        }

        assertThat(sent.action()).isEqualTo(ForwardRunner.Outcome.OBSERVED);
        assertThat(driver.tick().slot()).isEqualTo(ControlledForwardTestDriver.Slot.WAITING_EVIDENCE);
        assertThat(gates).singleElement().satisfies(gate -> assertThat(gate)
                .containsEntry("decision", "ACCEPTED").containsEntry("generation", claim.generation())
                .containsEntry("send_precedes_gate", true));
        assertThat(proof.statusCode()).isEqualTo(200);
        var journal = json.readTree(proof.body());
        assertThat(journal.path("intentId").asText()).isEqualTo(intentId.toString());
        assertThat(journal.path("commandId").asText()).isEqualTo(reserve.commandId().toString());
        assertThat(journal.path("commandKey").asText()).isEqualTo(reserve.idempotencyKey());
        assertThat(journal.path("commandPayloadHash").asText()).isEqualTo(reserve.payloadHash());
        assertThat(journal.path("resourceId").asText()).isEqualTo(business.path("reservationId").asText());
        String expected = scenario == Scenario.REJECTED ? "REJECTED" : "RESERVED";
        assertThat(journal.path("status").asText()).isEqualTo(expected);
        assertThat(client.send(reserve, claim.token(), claim.generation()).httpStatus()).isEqualTo(200);
        assertThat(send(proofRequest).body()).isEqualTo(proof.body());
        assertThat(inventoryCount("reservations", orderId)).isOne();
        assertThat(inventoryCount("inventory_operations", orderId)).isOne();
        assertStock(scenario, available, scenario == Scenario.REJECTED ? 0 : 2);
        assertThat(order.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, intentId)).isOne();

        var delivery = EvidenceDeliveryFixture.request(json, proof.body().getBytes(StandardCharsets.UTF_8),
                orderOrigin(), INVENTORY_TOKEN, reserve.correlationId(), HTTP_TIMEOUT);
        var accepted = send(delivery);
        var replay = send(delivery);
        assertThat(accepted.statusCode()).isEqualTo(202);
        assertThat(replay.statusCode()).isEqualTo(202);
        var receipt = json.readTree(accepted.body());
        assertThat(receipt.path("disposition").asText()).isEqualTo("ACCEPTED");
        var duplicate = json.readTree(replay.body());
        assertThat(duplicate.path("disposition").asText()).isEqualTo("DUPLICATE");
        assertThat(duplicate.path("receivedAt")).isEqualTo(receipt.path("receivedAt"));
        assertThat(order.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=? AND status=?",
                Integer.class, orderId, expected)).isOne();
        UUID evidenceId = order.queryForObject("""
                SELECT evidence_id FROM verified_evidence WHERE order_id=? AND intent_id=?
                """, UUID.class, orderId, intentId);
        assertThat(progress.advance(orderId, stale.claim().token(), claim.generation(), evidenceId)).isFalse();
        assertNoCapture(orderId);
        if (scenario == Scenario.EXPIRED) {
            order.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", orderId);
            assertThat(progress.advance(orderId, claim.token(), claim.generation(), evidenceId)).isFalse();
            assertThat(driver.tick().slot()).isEqualTo(ControlledForwardTestDriver.Slot.TTL_EXPIRED);
            assertNoCapture(orderId);
        } else {
            assertThat(driver.tick().action()).isEqualTo(ForwardRunner.Outcome.ADVANCED);
            if (scenario == Scenario.REJECTED) {
                assertThat(sagas.findByOrderId(orderId).orElseThrow().branch()).isEqualTo("FAILURE");
                assertNoCapture(orderId);
            } else {
                assertFirstCapture(orderId);
            }
        }
        assertThat(sendCount(reserve.stepId())).isOne();
        assertNoOutbox(orderId);
        System.out.printf("Reserve %s: order=%s correlation=%s command=%s intent=%s key=%s hash=%s generation=%d "
                        + "Gate=ACCEPTED proof=%s/v%s Evidence=ACCEPTED,DUPLICATE stock=%d/%d reservations=1 attempts=%d%n",
                scenario, orderId, reserve.correlationId(), reserve.commandId(), intentId,
                reserve.idempotencyKey(), reserve.payloadHash(), claim.generation(), journal.path("evidenceId").asText(),
                journal.path("resourceVersion").asText(), available, scenario == Scenario.REJECTED ? 0 : 2,
                scenario == Scenario.RESERVED ? 1 : 0);
    }

    private String create(Scenario scenario) {
        String password = UUID.randomUUID().toString();
        String owner = "reserve-" + scenario.name();
        order.update("""
                INSERT INTO users(principal_id,username,password_hash,status,roles)
                VALUES (?,?,?,'ACTIVE',ARRAY['CUSTOMER'])
                """, owner, owner, encoder.encode(password));
        order.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES (?,'SKU-001','Fixture',100,'VND',true)
                """, scenario.name());
        var headers = OrderIntegrationTests.login(publicHttp, owner, password);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        headers.set("X-Correlation-Id", "reserve-fixture-" + scenario.name());
        var body = Map.of("storeId", scenario.name(), "items", List.of(Map.of("sku", "SKU-001", "quantity", 2)),
                "paymentMethod", "MOCK_BALANCE", "paymentConsent", true);
        var noConsent = new java.util.HashMap<>(body);
        noConsent.put("paymentConsent", false);
        assertThat(publicHttp.postForEntity("/api/v1/orders", new HttpEntity<>(noConsent, headers), JsonNode.class)
                .getStatusCode().value()).isEqualTo(400);
        var response = publicHttp.postForEntity("/api/v1/orders", new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        String id = response.getBody().path("orderId").asText();
        assertThat(order.queryForMap("""
                SELECT status, owner_principal_id, consent_status, payment_consent_reference, correlation_id
                FROM orders WHERE order_id=?
                """, id)).containsEntry("status", "PENDING").containsEntry("owner_principal_id", owner)
                .containsEntry("consent_status", "VERIFIED").containsEntry("correlation_id", headers.getFirst("X-Correlation-Id"))
                .hasEntrySatisfying("payment_consent_reference", reference -> assertThat(reference).isNotNull());
        return id;
    }

    private void assertFirstCapture(String id) throws Exception {
        assertCaptureCardinality(id, 1, 1);
        var capture = order.queryForMap("""
                SELECT i.intent_id, i.command_id, i.idempotency_key, i.request_payload::text, i.payload_hash,
                    i.dispatch_generation, i.status, a.attempt_id, a.ordinal, p.obligation_id, p.current_attempt_id
                FROM saga_intents i JOIN sagas s USING(saga_id) JOIN payment_attempts a USING(intent_id)
                JOIN payment_obligations p USING(obligation_id) WHERE s.order_id=? AND i.operation='CAPTURE'
                """, id);
        assertThat(capture).containsEntry("ordinal", 1).containsEntry("status", "AUTHORIZED")
                .containsEntry("current_attempt_id", capture.get("attempt_id")).containsEntry("dispatch_generation", null)
                .containsEntry("idempotency_key", "payment:capture:" + capture.get("obligation_id") + ":"
                        + capture.get("attempt_id") + ":v1");
        var body = CanonicalJson.object(json, ((String) capture.get("request_payload")).getBytes(StandardCharsets.UTF_8));
        assertThat(capture.get("payload_hash")).isEqualTo(CanonicalJson.sha256(body));
        assertThat(body.path("ownerPrincipalId").asText()).isEqualTo("reserve-RESERVED");
        assertThat(body.path("amount").asText()).isEqualTo("200.00");
        assertThat(body.path("currency").asText()).isEqualTo("VND");
        assertThat(body.path("commandId").asText()).isEqualTo(capture.get("command_id").toString());
        assertThat(order.queryForObject("""
                SELECT count(*) FROM saga_attempts a JOIN saga_steps st USING(step_id)
                WHERE st.intent_id=? AND a.kind='SEND'
                """, Integer.class, capture.get("intent_id"))).isZero();
    }

    private void assertNoCapture(String id) {
        assertCaptureCardinality(id, 0, 0);
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().attemptId()).isNull();
    }

    private void assertCaptureCardinality(String id, long attempts, long intents) {
        // Each count follows its own Order relationship, independent of the current pointer and intent binding.
        var counts = order.queryForMap("""
                SELECT
                    (SELECT count(*) FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                     WHERE p.order_id=?) AS attempts,
                    (SELECT count(*) FROM saga_intents i JOIN sagas s USING(saga_id)
                     WHERE s.order_id=? AND i.operation='CAPTURE') AS capture_intents,
                    (SELECT count(*) FROM saga_attempts a JOIN saga_steps st USING(step_id)
                     JOIN sagas s USING(saga_id)
                     WHERE s.order_id=? AND st.operation='CAPTURE' AND a.kind='SEND') AS capture_sends
                """, id, id, id);
        assertThat(counts).as("whole-order Capture cardinality for %s", id)
                .containsEntry("attempts", attempts)
                .containsEntry("capture_intents", intents)
                .containsEntry("capture_sends", 0L);
    }

    private void assertNoOutbox(String id) {
        assertThat(order.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                Integer.class, id)).isZero();
    }

    private int sendCount(UUID step) {
        return order.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                Integer.class, step);
    }

    private int inventoryCount(String table, String id) {
        return inventory.queryForObject("SELECT count(*) FROM " + table + " WHERE order_id=?", Integer.class, id);
    }

    private void assertStock(Scenario scenario, int onHand, int reserved) {
        assertThat(inventory.queryForMap("SELECT on_hand_quantity,reserved_quantity FROM inventory WHERE store_id=? AND sku='SKU-001'",
                scenario.name())).containsEntry("on_hand_quantity", onHand).containsEntry("reserved_quantity", reserved);
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return OrderAuthIntegrationTests.HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI orderOrigin() {
        return URI.create("https://localhost:" + orderPort);
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static URI inventoryOrigin() {
        return URI.create("https://localhost:" + inventoryPort);
    }
}
