package com.example.orderworkflow.order;

import static com.example.orderworkflow.order.SecurityChecks.same;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Facts;
import com.example.orderworkflow.order.service.OrderException;
import com.example.orderworkflow.order.service.OwnerJournalProofClient;
import com.example.orderworkflow.order.service.OwnerJournalProofProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Opt in with -Dtest.payment.jar=/absolute/path/to/Payment.jar. No destination effect is issued. */
@EnabledIfSystemProperty(named = "test.payment.jar", matches = ".+")
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.health.rabbit.enabled=false")
class RealPaymentSecurityIntegrationTests {
    private static String token() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    }

    private static final String TO_PAYMENT = token();
    private static final String TO_ORDER = token();
    private static final String INVENTORY = token();
    private static final String SESSION = token();
    private static final String CSRF = token();
    private static final String PASSWORD = token();
    private static final UUID INTENT = UUID.fromString("00000001-0000-4000-8000-000000000004");
    private static final UUID COMMAND = UUID.fromString("00000002-0000-4000-8000-000000000004");
    private static final String PROOF = "/internal/v1/journal-proofs/" + INTENT
            + "/versions/1?operation=CAPTURE&commandId=" + COMMAND;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Container static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine").withPassword(token());

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        if (!POSTGRES.isRunning()) POSTGRES.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ORDER_INTERNAL_PAYMENT_TOKEN", () -> TO_ORDER);
        registry.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> INVENTORY);
        OrderAuthIntegrationTests.httpsSettings((name, supplier) -> {
            registry.add(name, supplier);
            if (name.startsWith("server.ssl.key-store")) {
                String field = switch (name) {
                    case "server.ssl.key-store" -> "location";
                    case "server.ssl.key-store-password" -> "password";
                    default -> "type";
                };
                for (String kind : List.of("truststore", "keystore")) {
                    registry.add("spring.ssl.bundle.jks.payment-wire." + kind + "." + field, supplier);
                }
            }
        });
    }

    @Autowired JdbcTemplate order;
    @Autowired Environment settings;
    @Autowired ObjectMapper json;
    @Autowired SslBundles bundles;
    @LocalServerPort int orderPort;
    @TempDir static Path artifacts;
    private JdbcTemplate payment;
    private Process child;
    private URI origin;
    private Path log;
    private List<String> secrets;

    @BeforeAll
    void launch() throws Exception {
        var jar = Path.of(System.getProperty("test.payment.jar")).toRealPath();
        assertThat(jar).isRegularFile();
        order.execute("CREATE DATABASE payment_fixture");
        var url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/payment_fixture");
        payment = new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        try (var socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            origin = URI.create("https://localhost:" + socket.getLocalPort());
        }
        var password = settings.getRequiredProperty("server.ssl.key-store-password");
        secrets = List.of(TO_PAYMENT, TO_ORDER, INVENTORY, SESSION, CSRF, PASSWORD, POSTGRES.getPassword(), password);
        assertThat(secrets.stream().distinct().count()).isEqualTo(secrets.size());
        log = artifacts.resolve("payment.log");
        var launcher = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString()).directory(artifacts.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        var env = launcher.environment();
        env.clear();
        env.put("TEMP", artifacts.toString());
        env.put("TMP", artifacts.toString());
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot != null && !systemRoot.isBlank()) {
            env.put("SystemRoot", systemRoot);
        }
        env.put("SPRING_DATASOURCE_URL", url);
        env.put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
        env.put("SPRING_SECURITY_USER_PASSWORD", PASSWORD);
        env.put("SERVER_ADDRESS", "127.0.0.1");
        env.put("SERVER_PORT", Integer.toString(origin.getPort()));
        env.put("SERVER_SSL_ENABLED", "true");
        env.put("SERVER_SSL_KEY_STORE", settings.getRequiredProperty("server.ssl.key-store"));
        env.put("SERVER_SSL_KEY_STORE_PASSWORD", password);
        env.put("SERVER_SSL_KEY_STORE_TYPE", "PKCS12");
        env.put("MANAGEMENT_HEALTH_RABBIT_ENABLED", "false");
        env.put("PAYMENT_INTERNAL_ORDER_TOKEN", TO_PAYMENT);
        env.put("ORDER_INTERNAL_PAYMENT_TOKEN", TO_ORDER);
        child = launcher.start();
        var probe = HttpRequest.newBuilder(origin.resolve("/actuator/health")).timeout(TIMEOUT).GET().build();
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (child.isAlive() && System.nanoTime() < deadline) {
            try {
                var result = send(probe);
                if (result.statusCode() == 200 && json.readTree(result.body()).path("status").asText().equals("UP")) return;
            } catch (IOException starting) {
                // Wait for Flyway and TLS startup.
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Payment failed to reach UP");
    }

    @AfterAll
    void stop(CapturedOutput output) throws Exception {
        if (child == null) return;
        child.destroy();
        if (!child.waitFor(10, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            assertThat(child.waitFor(5, TimeUnit.SECONDS)).isTrue();
        }
        clean(Files.readString(log));
        clean(output.getAll());
    }

    @AfterEach
    void checkProcessLogs(CapturedOutput output) throws IOException {
        assertThat(child.isAlive()).as("Payment still running").isTrue();
        clean(output.getAll());
        clean(Files.readString(log));
    }

    private void clean(String text) {
        assertThat(secrets.stream().noneMatch(text::contains)).as("No secret in wire or logs").isTrue();
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        var response = OrderAuthIntegrationTests.HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        clean(response.headers().map().toString());
        clean(response.body());
        return response;
    }

    private List<String> snapshot(JdbcTemplate db, String tables) {
        // Compare complete rows (including duplicates), excluding security denial audit.
        return java.util.Arrays.stream(tables.split(" ")).map(table -> db.queryForObject(
                "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]'::jsonb)::text FROM "
                        + table + " t", String.class)).toList();
    }

    private List<List<String>> state() {
        return List.of(snapshot(order, "orders payment_attempts payment_obligations order_payment_attempt_requests "
                        + "sagas saga_attempts saga_steps saga_intents saga_obligations gate_invocations verified_evidence outbox_events"),
                snapshot(payment, "captures mock_accounts payment_attempts payment_obligations refund_obligations "
                        + "payment_ledger operation_journal payment_journal_proof_history closure_journal closure_tombstones"));
    }

    private HttpRequest.Builder browser(URI uri, String bearer, String correlation) {
        var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT)
                .header("Cookie", "ROWSESSION=" + SESSION).header("X-CSRF-TOKEN", CSRF)
                .header("X-Client-Id", "payment-service");
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        if (correlation != null) request.header("X-Correlation-Id", correlation);
        return request;
    }

    private void expect(HttpRequest.Builder request, int status, String code) throws Exception {
        var before = state();
        var response = send(request.build());
        assertThat(state().equals(before)).as("Order and Payment unchanged for %s", code).isTrue();
        assertThat(response.statusCode()).isEqualTo(status);
        same(code, json.readTree(response.body()).at("/error/code").asText());
        assertThat(response.headers().allValues("Set-Cookie").isEmpty()).as("No session issued").isTrue();
    }

    @Test
    void proofAuthenticatesBeforeLookupDespiteBrowserCredentials() throws Exception {
        URI proof = origin.resolve(PROOF);
        expect(browser(proof, null, "trace-1"), 401, "UNAUTHENTICATED");
        expect(browser(proof, TO_ORDER, "trace-1"), 401, "UNAUTHENTICATED");
        expect(browser(proof, INVENTORY, "trace-1"), 401, "UNAUTHENTICATED");
        expect(browser(proof, TO_PAYMENT, null), 400, "VALIDATION_ERROR");
        // Authenticated lookup only. Absence of a version never establishes NO_EFFECT.
        expect(browser(proof, TO_PAYMENT, "trace-1"), 404, "INTENT_OR_RESOURCE_NOT_FOUND");
    }

    @Test
    void canonicalCaptureRejectsSwappedCredentialAndMismatchedEnvelope() throws Exception {
        expect(capture(TO_ORDER, COMMAND, "trace-1"), 401, "UNAUTHENTICATED");
        expect(capture(TO_PAYMENT, UUID.randomUUID(), "trace-1"), 400, "HEADER_BODY_MISMATCH");
        expect(capture(TO_PAYMENT, COMMAND, "other"), 400, "HEADER_BODY_MISMATCH");
    }

    private HttpRequest.Builder capture(String bearer, UUID headerCommand, String correlation) {
        // Same canonical vector as PaymentCaptureIntegrationTests.
        String command = "00000002-0000-4000-8000-000000000004";
        String obligation = "00000004-0000-4000-8000-000000000001";
        String attempt = "00000003-0000-4000-8000-000000000001";
        String key = "payment:capture:" + obligation + ":" + attempt + ":v1";
        String hash = "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf";
        String body = """
                {"commandId":"%s","correlationId":"trace-1","intentId":"00000001-0000-4000-8000-000000000004",
                 "claimToken":"abcdef01-0000-4000-8000-000000000001","generation":7,"payloadHash":"%s",
                 "orderId":"ORD-001","obligationId":"%s","attemptId":"%s","ownerPrincipalId":"USER-001",
                 "amount":"250000.00","currency":"VND"}
                """.formatted(command, hash, obligation, attempt);
        return browser(origin.resolve("/internal/v1/payments/captures"), bearer, correlation)
                .header("X-Command-Id", headerCommand.toString()).header("Idempotency-Key", key)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    @Test
    void orderRejectsReverseCredentialAndInventoryRole() throws Exception {
        URI uri = URI.create("https://localhost:" + orderPort + "/internal/v1/saga/capture-attempt-authorities/" + INTENT);
        expect(browser(uri, TO_PAYMENT, "trace-1").header("X-Command-Id", COMMAND.toString()), 401, "UNAUTHENTICATED");
        expect(browser(uri, INVENTORY, "trace-1").header("X-Command-Id", COMMAND.toString()), 403, "FORBIDDEN");
    }

    @Test
    void productionProofClientIsolatesBrowserContextAndFailsClosed() throws Exception {
        // Direct production client call, then observe the upstream status through a test-only relay.
        unavailable(origin, TO_ORDER);
        verifyRelay(TO_ORDER, 401, "UNAUTHENTICATED");
        verifyRelay(TO_PAYMENT, 404, "INTENT_OR_RESOURCE_NOT_FOUND");
    }

    void verifyRelay(String credential, int expectedStatus, String expectedCode) throws Exception {
        var relay = HttpsServer.create();
        // Close in reverse order. A cleanup failure is suppressed on the original failure.
        try (AutoCloseable stop = () -> relay.stop(0)) {
            relay.setHttpsConfigurator(new HttpsConfigurator(bundles.getBundle("payment-wire").createSslContext()));
            var seen = new CompletableFuture<Integer>();
            relay.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    // Observe before forwarding. Do not propagate arbitrary browser headers to Payment.
                    boolean isolated = exchange.getRequestMethod().equals("GET")
                            && exchange.getRequestURI().toString().equals(PROOF)
                            && List.of("Bearer " + credential).equals(headers.get("Authorization"))
                            && List.of("trace-1").equals(headers.get("X-Correlation-Id"))
                            && List.of("Cookie", "X-CSRF-TOKEN", "X-XSRF-TOKEN", "Idempotency-Key", "X-Command-Id")
                                    .stream().noneMatch(headers::containsKey)
                            && headers.values().stream().flatMap(List::stream)
                                    .noneMatch(v -> v.contains(SESSION) || v.contains(CSRF) || v.contains(PASSWORD))
                            && exchange.getRequestBody().read() == -1;
                    if (!isolated) throw new AssertionError("Unexpected outbound proof request");
                    var upstream = send(HttpRequest.newBuilder(origin.resolve(PROOF)).timeout(TIMEOUT)
                            .header("Authorization", headers.getFirst("Authorization"))
                            .header("X-Correlation-Id", headers.getFirst("X-Correlation-Id")).GET().build());
                    same(expectedCode, json.readTree(upstream.body()).at("/error/code").asText());
                    exchange.sendResponseHeaders(upstream.statusCode(), -1);
                    seen.complete(upstream.statusCode());
                } catch (Throwable failure) {
                    seen.completeExceptionally(failure);
                }
            });
            var previous = RequestContextHolder.getRequestAttributes();
            var browser = new MockHttpServletRequest();
            browser.addHeader("Cookie", "ROWSESSION=" + SESSION);
            browser.addHeader("X-CSRF-TOKEN", CSRF);
            browser.addHeader("Authorization", "Bearer " + PASSWORD);
            browser.setCookies(new jakarta.servlet.http.Cookie("ROWSESSION", SESSION));
            browser.setSession(new org.springframework.mock.web.MockHttpSession(null, SESSION));
            var context = new ServletRequestAttributes(browser);
            try (AutoCloseable complete = context::requestCompleted;
                    AutoCloseable restore = () -> RequestContextHolder.setRequestAttributes(previous)) {
                relay.bind(new InetSocketAddress("127.0.0.1", 0), 0);
                relay.start();
                RequestContextHolder.setRequestAttributes(context);
                unavailable(URI.create("https://localhost:" + relay.getAddress().getPort()), credential);
                assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo(expectedStatus);
            }
        }
    }

    private void unavailable(URI target, String credential) {
        var owner = new OwnerJournalProofProperties.Owner(target, credential);
        var properties = new OwnerJournalProofProperties(null, owner, "payment-wire", TIMEOUT, TIMEOUT, 1, 65536);
        var client = new OwnerJournalProofClient(properties, bundles);
        var facts = new Facts("payment-service", "ORD-001", INTENT, "CAPTURE", COMMAND, null,
                null, null, null, null, null, BigInteger.ONE, null);
        var before = state();
        var failure = assertThrows(OrderException.class, () -> client.read(facts, "trace-1"));
        clean(failure.getMessage());
        assertThat(failure.status()).isEqualTo(503);
        same("SERVICE_UNAVAILABLE", failure.code());
        assertThat(state().equals(before)).as("Failed proof must not change either database").isTrue();
    }
}

/** Exercise cleanup before opening a real listener, independently of the opt-in JAR. */
class PaymentRelayLifecycleTests {
    @Test
    void tlsSetupFailureStillStopsServerAndRetainsOriginalException() {
        var fixture = new RealPaymentSecurityIntegrationTests();
        fixture.bundles = mock(SslBundles.class);
        var relay = mock(HttpsServer.class);
        var setup = new IllegalStateException("TLS setup");
        var stop = new IllegalStateException("stop");
        when(fixture.bundles.getBundle("payment-wire")).thenThrow(setup);
        doThrow(stop).when(relay).stop(0);
        try (var servers = mockStatic(HttpsServer.class)) {
            servers.when(HttpsServer::create).thenReturn(relay);
            var failure = assertThrows(IllegalStateException.class, () -> fixture.verifyRelay("synthetic", 401, "unused"));
            assertThat(failure == setup).as("TLS error preserved").isTrue();
            assertThat(List.of(failure.getSuppressed()).equals(List.of(stop))).as("Stop error suppressed").isTrue();
            verify(relay).stop(0);
        }
    }

    @Test
    void failedRestorationAndCompletionCannotPreventStopOrReplacePrimaryFailure() throws Exception {
        var fixture = new RealPaymentSecurityIntegrationTests();
        fixture.bundles = mock(SslBundles.class);
        var bundle = mock(org.springframework.boot.ssl.SslBundle.class);
        when(fixture.bundles.getBundle("payment-wire")).thenReturn(bundle);
        when(bundle.createSslContext()).thenReturn(javax.net.ssl.SSLContext.getDefault());
        var relay = mock(HttpsServer.class);
        var primary = new IllegalStateException("request");
        var restore = new IllegalStateException("restore");
        var complete = new IllegalStateException("complete");
        when(relay.getAddress()).thenThrow(primary);
        var previous = new ServletRequestAttributes(new MockHttpServletRequest());
        try (var servers = mockStatic(HttpsServer.class); var holder = mockStatic(RequestContextHolder.class)) {
            servers.when(HttpsServer::create).thenReturn(relay);
            holder.when(RequestContextHolder::getRequestAttributes).thenReturn(previous);
            holder.when(() -> RequestContextHolder.setRequestAttributes(
                    org.mockito.ArgumentMatchers.any(ServletRequestAttributes.class))).thenAnswer(call -> {
                ServletRequestAttributes current = call.getArgument(0);
                if (current == previous) throw restore;
                current.registerDestructionCallback("test", () -> { throw complete; }, ServletRequestAttributes.SCOPE_REQUEST);
                return null;
            });
            var failure = assertThrows(IllegalStateException.class, () -> fixture.verifyRelay("synthetic", 401, "unused"));
            assertThat(failure == primary).as("Request error preserved").isTrue();
            assertThat(List.of(failure.getSuppressed()).equals(List.of(restore, complete)))
                    .as("Both context cleanups attempted").isTrue();
            verify(relay).stop(0);
        }
    }
}
