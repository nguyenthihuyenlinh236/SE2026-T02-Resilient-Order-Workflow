package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.orderworkflow.order.orchestration.ForwardHttpClient;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.ForwardProgress;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Test;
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
    private static final String PAYMENT_TOKEN = randomToken();
    private static final String SECURITY_TRACE = "reserve-fixture-SECURITY";
    private static final String RESERVE_PATH = "/internal/v1/reservations";
    private static final String GATE_PATH = "/internal/v1/saga/gate-invocations";
    private static final List<String> SERVICE_HEADERS = List.of("Authorization", "Content-Type", "Accept",
            "X-Correlation-Id", "X-Command-Id", "Idempotency-Key");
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
        registry.add("ORDER_INTERNAL_PAYMENT_TOKEN", () -> PAYMENT_TOKEN);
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
    private HttpsServer relay;
    private ExecutorService relayThreads;
    private final Map<String, CapturedCommand> securityTrace = new ConcurrentHashMap<>();

    // ForwardRunner hides the cause. Decode only on assertion failure, outside the relay deadline.
    private final Map<String, java.util.function.Supplier<String>> controlSignals = new ConcurrentHashMap<>();

    // Count handler entries independently of the correlation filter. A late request or a TLS
    // failure before HTTP dispatch cannot be distinguished from no call by this counter.
    private final AtomicInteger gateEntries = new AtomicInteger();

    private String controlDiagnostic(int priorEntries) {
        return "Security control, cause UNKNOWN, relay observations: RESERVE="
                + controlSignals.getOrDefault(RESERVE_PATH, () -> "NOT_OBSERVED").get()
                + ", GATE=" + controlSignals.getOrDefault(GATE_PATH, () -> "NOT_OBSERVED").get()
                + ", gateHandlerEntries=" + (gateEntries.get() - priorEntries);
    }

    static String responseSignal(ObjectMapper mapper, boolean gate, int status, byte[] body) {
        String http = "HTTP_" + status;
        if (!gate && status == 503) return reserveUnavailable(mapper, body);
        if (status != 200) return http;
        try {
            var result = CanonicalJson.object(mapper, body);
            if (gate && "DENIED".equals(result.path("decision").textValue())) return http + "_GATE_DENIED";
            if (gate && "ACCEPTED".equals(result.path("decision").textValue())) return http + "_GATE_ACCEPTED";
            return http;
        } catch (java.io.IOException | RuntimeException invalid) {
            return http + "_OBJECT_DECODE_FAILED";
        }
    }

    // These Inventory errors share a code. Match only known templates, never echo peer text.
    // Gate unavailability does not identify which transport or validation step failed.
    private static String reserveUnavailable(ObjectMapper mapper, byte[] body) {
        try {
            var error = CanonicalJson.object(mapper, body).path("error");
            if (!"SERVICE_UNAVAILABLE".equals(error.path("code").textValue())) return "HTTP_503";
            return switch (error.path("message").asText("")) {
                case "Order Gate could not authorize this Inventory transaction" -> "HTTP_503_GATE_UNAVAILABLE";
                case "Forward Reserve is unavailable" -> "HTTP_503_FORWARD_UNAVAILABLE";
                case "Inventory could not complete the request; query the operation before retrying with the same key"
                        -> "HTTP_503_INFRASTRUCTURE";
                default -> "HTTP_503";
            };
        } catch (java.io.IOException | RuntimeException invalid) {
            return "HTTP_503_OBJECT_DECODE_FAILED";
        }
    }

    static String transportSignal(java.io.IOException failure) {
        if (failure instanceof java.net.http.HttpTimeoutException
                || failure instanceof java.net.SocketTimeoutException) return "TIMEOUT";
        if (failure instanceof java.net.ConnectException) return "CONNECTION_FAILED";
        return "IO_UNKNOWN";
    }

    private record CapturedCommand(byte[] body, Map<String, String> tracing, boolean expectedService,
            boolean userHeadersPresent, int destinationStatus) { }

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
        var keysForTls = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keysForTls.init(keys, password.toCharArray());
        var tls = SSLContext.getInstance("TLS");
        tls.init(keysForTls.getKeyManagers(), null, null);
        startRelay(tls);

        var log = artifacts.resolve("inventory.log");
        // Match the isolated Inventory delivery fixture on constrained runners. Cold TLS
        // competes with tiered compilation inside the unchanged Gate connect budget.
        var launcher = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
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
                Map.entry("INVENTORY_ORDER_GATE_ORIGIN", relayOrigin().toString())));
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
        if (relay != null) relay.stop(0);
        if (relayThreads != null) relayThreads.shutdownNow();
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
        assertThat(send(proofRequest).body().equals(proof.body())).as("Immutable proof replay").isTrue();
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

    @Test
    void realServicePairRejectsWrongCredentialsAndTracingWithoutBusinessWrites() throws Exception {
        String id = create("SECURITY");
        inventory.update("""
                INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                VALUES (?, 'SKU-001', 'SECURITY', 'Fixture', 10)
                """, UUID.randomUUID());
        var client = new ForwardHttpClient(relayOrigin(), ORDER_TOKEN, HTTP_TIMEOUT,
                OrderAuthIntegrationTests.HTTP.sslContext(), json);
        var runner = new ForwardRunner(sagas, new ForwardSagaOrchestrator(sagas, persistence, client, null), progress);
        var driver = new ControlledForwardTestDriver(runner, sagas, order, transactions, Duration.ofMinutes(2));
        assertThat(driver.tick().slot()).isEqualTo(ControlledForwardTestDriver.Slot.CLAIMED);
        assertThat(id.equals(driver.held().orderId())).as("Claim matches order").isTrue();
        int priorEntries = gateEntries.get();
        assertThat(driver.tick().action()).as(() -> controlDiagnostic(priorEntries))
                .isEqualTo(ForwardRunner.Outcome.OBSERVED);
        assertThat(securityTrace.keySet()).containsExactlyInAnyOrder(RESERVE_PATH, GATE_PATH);
        for (String path : List.of(RESERVE_PATH, GATE_PATH)) {
            var request = securityTrace.get(path);
            assertThat(request.destinationStatus()).as(path).isEqualTo(200);
            assertThat(request.expectedService()).as(path + " service credential").isTrue();
            assertThat(request.userHeadersPresent()).as(path + " user credential headers").isFalse();
        }

        var reserve = securityTrace.get(RESERVE_PATH);
        var gate = securityTrace.get(GATE_PATH);
        var reserveBody = json.readTree(reserve.body());
        var gateBody = json.readTree(gate.body());
        assertThat(id.equals(reserveBody.path("orderId").asText())).as("reserve order identity").isTrue();
        assertThat(id.equals(gateBody.path("orderId").asText())).as("gate order identity").isTrue();
        assertThat(gateBody.path("commandId").equals(reserveBody.path("commandId")))
                .as("Gate matches Reserve commandId").isTrue();
        assertThat(gateBody.path("payloadHash").equals(reserveBody.path("payloadHash")))
                .as("Gate matches Reserve payloadHash").isTrue();
        assertThat(inventoryCount("reservations", id)).isOne();
        assertThat(order.queryForObject("SELECT decision FROM gate_invocations WHERE invocation_id=?",
                String.class, UUID.fromString(gateBody.path("invocationId").asText()))).isEqualTo("ACCEPTED");
        var before = securitySnapshot();
        String unknown = randomToken();
        for (String path : List.of(RESERVE_PATH, GATE_PATH)) {
            boolean toInventory = path.equals(RESERVE_PATH);
            URI target = toInventory ? inventoryOrigin() : orderOrigin();
            var command = securityTrace.get(path);
            String valid = toInventory ? ORDER_TOKEN : INVENTORY_TOKEN;
            String swapped = toInventory ? INVENTORY_TOKEN : ORDER_TOKEN;
            expectRejected(target, path, command, null, null, null, 401, "UNAUTHENTICATED", before);
            expectRejected(target, path, command, unknown, null, null, 401, "UNAUTHENTICATED", before);
            expectRejected(target, path, command, swapped, null, null, 401, "UNAUTHENTICATED", before);
            expectRejected(target, path, command, PAYMENT_TOKEN, null, null, toInventory ? 401 : 403,
                    toInventory ? "UNAUTHENTICATED" : "FORBIDDEN", before);
            for (String header : List.of("X-Correlation-Id", "X-Command-Id")) {
                expectRejected(target, path, command, valid, header, null, 400, "VALIDATION_ERROR", before);
                if (toInventory || header.equals("X-Command-Id")) {
                    expectRejected(target, path, command, valid, header, UUID.randomUUID().toString(), 400,
                            "HEADER_BODY_MISMATCH", before);
                }
            }
        }

        var proof = HttpRequest.newBuilder(inventoryOrigin().resolve("/internal/v1/journal-proofs/"
                + reserveBody.path("intentId").asText() + "/versions/1?operation=RESERVE&commandId="
                + reserveBody.path("commandId").asText())).timeout(HTTP_TIMEOUT).GET();
        var boundProof = proof.copy().header("X-Correlation-Id", SECURITY_TRACE);
        assertThat(send(boundProof.copy().header("Authorization", "Bearer " + ORDER_TOKEN).build()).statusCode())
                .isEqualTo(200);
        assertSecurityError(send(boundProof.header("Authorization", "Bearer " + INVENTORY_TOKEN).build()),
                401, "UNAUTHENTICATED");
        assertSnapshotUnchanged(before, securitySnapshot());
        assertSecurityError(send(proof.header("Authorization", "Bearer " + ORDER_TOKEN).build()), 400,
                "VALIDATION_ERROR");
        assertSnapshotUnchanged(before, securitySnapshot());
        assertNoCapture(id);
        assertNoOutbox(id);
        System.out.println("Order–Inventory security: Reserve/Gate 200 controls, 17 rejected requests, "
                + "no user credential headers or rejected-request state changes");
    }

    private void expectRejected(URI origin, String path, CapturedCommand command, String token,
            String changedHeader, String replacement, int status, String code, Map<String, String> before)
            throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(HTTP_TIMEOUT)
                .header("Content-Type", "application/json")
                // A self-declared identity never substitutes for destination authentication.
                .header("X-Service-Id", path.equals(RESERVE_PATH) ? "order-service" : "inventory-service")
                .POST(HttpRequest.BodyPublishers.ofByteArray(command.body()));
        if (token != null) request.header("Authorization", "Bearer " + token);
        command.tracing().forEach((name, value) -> {
            if (!name.equals(changedHeader)) request.header(name, value);
            else if (replacement != null) request.header(name, replacement);
        });
        assertSecurityError(send(request.build()), status, code);
        assertSnapshotUnchanged(before, securitySnapshot());
    }

    private void assertSecurityError(HttpResponse<String> reply, int status, String code) throws Exception {
        assertThat(reply.statusCode()).as(code).isEqualTo(status);
        assertThat(code.equals(json.readTree(reply.body()).at("/error/code").asText()))
                .as("Expected rejection code").isTrue();
        assertNoSessionCookie(reply.headers().allValues("Set-Cookie"));
    }

    static void assertNoSessionCookie(List<String> cookies) {
        assertThat(cookies.isEmpty()).as("Rejected response must not set cookies").isTrue();
    }

    static void assertSnapshotUnchanged(Map<String, String> before, Map<String, String> after) {
        // Map equality includes keys and null values. Ordered JSON aggregates retain duplicate rows.
        // Never pass either map to AssertJ, even when a comparison fails.
        assertThat(before.equals(after)).as("All security snapshot tables unchanged").isTrue();
    }

    private Map<String, String> securitySnapshot() {
        var snapshot = new LinkedHashMap<String, String>();
        snapshotTables(snapshot, inventory, List.of("inventory", "reservations", "reservation_items",
                "inventory_order_guards", "inventory_operations", "inventory_journal_proof_history"));
        snapshotTables(snapshot, order, List.of("orders", "sagas", "saga_intents", "saga_steps", "saga_attempts",
                "gate_invocations", "verified_evidence", "payment_obligations", "payment_attempts", "outbox_events"));
        return snapshot;
    }

    private static void snapshotTables(Map<String, String> snapshot, JdbcTemplate db, List<String> tables) {
        for (String table : tables) {
            snapshot.put(table, db.queryForObject(
                    "SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text FROM " + table + " t", String.class));
        }
    }

    private void startRelay(SSLContext tls) throws Exception {
        relay = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        relay.setHttpsConfigurator(new HttpsConfigurator(tls));
        relayThreads = Executors.newFixedThreadPool(2); // Reserve and its nested Gate call.
        relay.setExecutor(relayThreads);
        relay.createContext(RESERVE_PATH, exchange -> relay(exchange, RESERVE_PATH, inventoryOrigin(), ORDER_TOKEN));
        relay.createContext(GATE_PATH, exchange -> {
            gateEntries.incrementAndGet();
            relay(exchange, GATE_PATH, orderOrigin(), INVENTORY_TOKEN);
        });
        relay.start();
    }

    private void relay(com.sun.net.httpserver.HttpExchange exchange, String path, URI destination, String token)
            throws java.io.IOException {
        try (exchange) {
            if (!exchange.getRequestURI().toString().equals(path) || !exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            var headers = exchange.getRequestHeaders();
            byte[] body = exchange.getRequestBody().readNBytes(65537);
            if (body.length > 65536) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            var request = HttpRequest.newBuilder(destination.resolve(path)).timeout(HTTP_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            // Observe original headers before relaying the service request. Retain only booleans for credentials.
            boolean userHeaders = List.of("Cookie", "X-CSRF-TOKEN", "X-XSRF-TOKEN", "X-Client-Id", "Proxy-Authorization")
                    .stream().anyMatch(headers::containsKey);
            var tracing = new LinkedHashMap<String, String>();
            for (String name : List.of("X-Correlation-Id", "X-Command-Id", "Idempotency-Key")) {
                var value = headers.getFirst(name);
                if (value != null) tracing.put(name, value);
            }
            for (String name : SERVICE_HEADERS) {
                var values = headers.get(name);
                if (values != null) values.forEach(value -> request.header(name, value));
            }
            boolean control = SECURITY_TRACE.equals(tracing.get("X-Correlation-Id"));
            if (control) controlSignals.put(path, () -> "FORWARD_STARTED");
            HttpResponse<byte[]> response;
            try {
                response = OrderAuthIntegrationTests.HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (java.io.IOException failure) {
                if (control) {
                    String signal = transportSignal(failure);
                    controlSignals.put(path, () -> signal);
                }
                throw failure;
            } catch (InterruptedException interrupted) {
                if (control) controlSignals.put(path, () -> "INTERRUPTED");
                throw interrupted;
            }
            if (control) {
                int status = response.statusCode();
                byte[] reply = response.body();
                controlSignals.put(path, () -> responseSignal(json, GATE_PATH.equals(path), status, reply));
                securityTrace.put(path, new CapturedCommand(body, Map.copyOf(tracing),
                        List.of("Bearer " + token).equals(headers.get("Authorization")), userHeaders,
                        response.statusCode()));
            }
            response.headers().firstValue("Content-Type")
                    .ifPresent(value -> exchange.getResponseHeaders().set("Content-Type", value));
            exchange.sendResponseHeaders(response.statusCode(), response.body().length);
            exchange.getResponseBody().write(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private URI relayOrigin() {
        return URI.create("https://localhost:" + relay.getAddress().getPort());
    }

    private String create(Scenario scenario) {
        return create(scenario.name());
    }

    private String create(String store) {
        String password = UUID.randomUUID().toString();
        String owner = "reserve-" + store;
        order.update("""
                INSERT INTO users(principal_id,username,password_hash,status,roles)
                VALUES (?,?,?,'ACTIVE',ARRAY['CUSTOMER'])
                """, owner, owner, encoder.encode(password));
        order.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES (?,'SKU-001','Fixture',100,'VND',true)
                """, store);
        var headers = OrderIntegrationTests.login(publicHttp, owner, password);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        headers.set("X-Correlation-Id", "reserve-fixture-" + store);
        var body = Map.of("storeId", store, "items", List.of(Map.of("sku", "SKU-001", "quantity", 2)),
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


/** Runs in normal CI without the opt-in Boot JAR or a Spring context. */
class InventorySecurityDiagnosticsTests {
    @Test
    void positiveControlSignalsExposeOnlyObservedCategories() {
        String canary = UUID.randomUUID().toString();
        var mapper = new ObjectMapper();
        byte[] denied = ("{\"decision\":\"DENIED\",\"reasonCode\":\"" + canary + "\"}").getBytes(StandardCharsets.UTF_8);
        byte[] malformed = canary.getBytes(StandardCharsets.UTF_8);
        assertThat("HTTP_200_GATE_DENIED".equals(RealInventoryReserveIntegrationTests.responseSignal(
                mapper, true, 200, denied))).as("explicit Gate denial").isTrue();
        assertThat("HTTP_503".equals(RealInventoryReserveIntegrationTests.responseSignal(
                mapper, true, 503, denied))).as("no decision inferred from HTTP failure").isTrue();
        assertThat("HTTP_200_OBJECT_DECODE_FAILED".equals(RealInventoryReserveIntegrationTests.responseSignal(
                mapper, false, 200, malformed))).as("unreadable response").isTrue();
        assertThat("TIMEOUT".equals(RealInventoryReserveIntegrationTests.transportSignal(
                new java.net.http.HttpTimeoutException(canary)))).as("timeout").isTrue();
        assertThat("CONNECTION_FAILED".equals(RealInventoryReserveIntegrationTests.transportSignal(
                new java.net.ConnectException(canary)))).as("connect failure").isTrue();
        assertThat("IO_UNKNOWN".equals(RealInventoryReserveIntegrationTests.transportSignal(
                new java.io.IOException(canary)))).as("unspecified transport error").isTrue();
    }

    @Test
    void reserve503OnlyReportsRecognizedErrorCategories() throws Exception {
        var mapper = new ObjectMapper();
        var error = mapper.createObjectNode().put("code", "SERVICE_UNAVAILABLE");
        var body = mapper.createObjectNode().set("error", error);
        var cases = Map.of(
                "Order Gate could not authorize this Inventory transaction", "HTTP_503_GATE_UNAVAILABLE",
                "Forward Reserve is unavailable", "HTTP_503_FORWARD_UNAVAILABLE",
                "Inventory could not complete the request; query the operation before retrying with the same key",
                "HTTP_503_INFRASTRUCTURE",
                "Order Gate could not authorize this Inventory transaction " + UUID.randomUUID(), "HTTP_503");
        for (var entry : cases.entrySet()) {
            error.put("message", entry.getKey());
            byte[] wire = mapper.writeValueAsBytes(body);
            assertThat(entry.getValue().equals(RealInventoryReserveIntegrationTests.responseSignal(
                    mapper, false, 503, wire))).as("allowlisted Reserve failure").isTrue();
            assertThat("HTTP_503".equals(RealInventoryReserveIntegrationTests.responseSignal(
                    mapper, true, 503, wire))).as("Gate is not the Reserve endpoint").isTrue();
        }
        assertThat("HTTP_503_OBJECT_DECODE_FAILED".equals(RealInventoryReserveIntegrationTests.responseSignal(
                mapper, false, 503, new byte[0]))).as("malformed Reserve error").isTrue();
    }

    @Test
    void cookieFailureDoesNotRenderAnySetCookieValue() {
        String canary = UUID.randomUUID().toString();
        var failure = assertThrows(AssertionError.class, () ->
                RealInventoryReserveIntegrationTests.assertNoSessionCookie(
                        List.of("ROWSESSION=" + canary + "; Secure", "other=private-value")));
        assertSafe(failure, "Rejected response must not set cookies", canary, "ROWSESSION", "private-value");
    }

    @Test
    void snapshotFailureDoesNotRenderRowsOrTokens() {
        String canary = UUID.randomUUID().toString();
        String row = """
                {"claim_token":"%s","payload":"private-order"}
                """.formatted(canary).strip();
        var before = new LinkedHashMap<String, String>();
        before.put("sagas", "[" + row + "," + row + "]");
        before.put("outbox_events", null);
        RealInventoryReserveIntegrationTests.assertSnapshotUnchanged(before, new LinkedHashMap<>(before));

        var after = new LinkedHashMap<>(before);
        after.put("sagas", "[" + row + "]");
        checkMismatch(before, after, canary); // Losing just one duplicate matters.
        after.put("sagas", before.get("sagas").replace("private-order", "changed-order"));
        checkMismatch(before, after, canary);
        after.putAll(before);
        after.put("outbox_events", "[]");
        checkMismatch(before, after, canary);
        after.remove("outbox_events");
        after.put("orders", null);
        checkMismatch(before, after, canary); // Same size, different null-valued key.
    }

    private static void checkMismatch(Map<String, String> before, Map<String, String> after, String canary) {
        var failure = assertThrows(AssertionError.class, () ->
                RealInventoryReserveIntegrationTests.assertSnapshotUnchanged(before, after));
        assertSafe(failure, "All security snapshot tables unchanged", canary,
                "claim_token", "payload", "private-order", "changed-order");
    }

    private static void assertSafe(AssertionError failure, String label, String... forbidden) {
        String message = failure.getMessage();
        assertThat(message != null && message.contains(label)).as("Expected safe diagnostic").isTrue();
        for (String value : forbidden) {
            assertThat(message.contains(value)).as("Sensitive diagnostic content").isFalse();
        }
    }
}
