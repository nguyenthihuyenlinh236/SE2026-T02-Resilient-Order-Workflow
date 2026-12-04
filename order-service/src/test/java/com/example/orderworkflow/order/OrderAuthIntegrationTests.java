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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.service.OrderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.mockito.Mockito.when;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "management.health.rabbit.enabled=false",
        "server.servlet.session.timeout=3s", "order.auth.absolute-timeout=30s",
        "order.auth.rate-window=60s", "order.auth.login-limit=5", "order.auth.csrf-limit=8"})
class OrderAuthIntegrationTests {
    private static final String AUTH = "/api/v1/auth";
    private static final String CUSTOMER = "auth-customer";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String TLS_PASSWORD = UUID.randomUUID().toString();
    private static final Path KEYSTORE = makeKeyStore();
    private static final HttpClient HTTP = makeClient();

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("server.ssl.enabled", () -> true);
        registry.add("server.ssl.key-store", KEYSTORE::toUri);
        registry.add("server.ssl.key-store-password", () -> TLS_PASSWORD);
        registry.add("server.ssl.key-store-type", () -> "PKCS12");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired OrderService orders;
    @MockitoBean(name = "orderAuthClock") Clock clock;
    @LocalServerPort int port;
    private final AtomicReference<Instant> now = new AtomicReference<>();

    @BeforeEach
    void seedUsers() {
        now.set(Instant.now().plusSeconds(3600L * TEST_WINDOWS.incrementAndGet()));
        when(clock.instant()).thenAnswer(invocation -> now.get());
        String hash = encoder.encode(PASSWORD);
        jdbc.update("""
                INSERT INTO users(principal_id, username, password_hash, display_name, roles, status)
                VALUES ('AUTH-A', ?, ?, 'Customer A', ARRAY['CUSTOMER'], 'ACTIVE'),
                       ('AUTH-DISABLED', 'disabled', ?, 'Disabled', ARRAY['CUSTOMER'], 'DISABLED'),
                       ('AUTH-LEGACY', NULL, NULL, NULL, ARRAY[]::text[], 'LEGACY_PENDING')
                ON CONFLICT DO NOTHING
                """, CUSTOMER, hash, hash);
    }

    private static final java.util.concurrent.atomic.AtomicInteger TEST_WINDOWS =
            new java.util.concurrent.atomic.AtomicInteger();

    @Test
    void loginRotatesSessionAndCsrfAndPersistsMinimalPrincipal() throws Exception {
        expect(request("GET", AUTH + "/me", null, null, null), 401);
        var bootstrap = bootstrap(null);
        assertThat(bootstrap.sessionCookie()).contains("HttpOnly", "Secure", "SameSite=Lax");
        String credentials = json.writeValueAsString(Map.of("username", CUSTOMER, "password", PASSWORD));
        expect(request("POST", AUTH + "/login", bootstrap.session(), null, credentials), 403);
        expect(request("POST", AUTH + "/login", bootstrap.session(), "incorrect", credentials), 403);
        var login = login(bootstrap, CUSTOMER, PASSWORD);
        expect(login, 204);
        assertThat(login.body()).isEmpty();
        String session = cookieValue(cookie(login, "ROWSESSION"));
        assertThat(session).isNotEqualTo(bootstrap.session());
        expect(request("GET", AUTH + "/me", bootstrap.session(), null, null), 401);
        var me = request("GET", AUTH + "/me", session, null, null);
        expect(me, 200);
        assertThat(json.readTree(me.body())).isEqualTo(json.readTree("""
                {"principalId":"AUTH-A","displayName":"Customer A","roles":["CUSTOMER"]}
                """));
        var refreshed = bootstrap(session);
        expect(request("POST", AUTH + "/logout", session, bootstrap.token(), null), 403);
        expect(request("POST", AUTH + "/logout", session, refreshed.token(), null), 204);
        expect(request("GET", AUTH + "/me", session, null, null), 401);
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
        String orderId = orders.create(new CreateOrderRequest("AUTH-LEGACY", "AUTH-STORE",
                        List.of(new ItemRequest("AUTH-SKU", 1))), "auth-fixture", UUID.randomUUID().toString(),
                "auth-expiry").orderId();
        var snapshot = durableRows(orderId);
        assertThat(snapshot).hasSize(3);

        var bootstrap = bootstrap(null);
        var login = login(bootstrap, CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        expect(request("GET", AUTH + "/me", session, null, null), 200);
        now.updateAndGet(t -> t.plusSeconds(30));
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
    void authenticatedAndAnonymousTrafficCannotReachLegacyOrderAdapter() throws Exception {
        var forged = HttpRequest.newBuilder(uri("/api/v1/orders/ORD-MISSING"))
                .header("X-Client-Id", "AUTH-A").build();
        expect(HTTP.send(forged, HttpResponse.BodyHandlers.ofString()), 401);
        var login = login(bootstrap(null), CUSTOMER, PASSWORD);
        expect(login, 204);
        String session = cookieValue(cookie(login, "ROWSESSION"));
        var authorizedSession = bootstrap(session);
        expect(request("GET", "/api/v1/orders/ORD-MISSING", session, null, null), 403);
        expect(request("POST", "/api/v1/orders", session, authorizedSession.token(),
                "{\"customerId\":\"AUTH-LEGACY\"}"), 403);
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
        assertThat(cookie(response, "XSRF-TOKEN")).contains("HttpOnly", "Secure", "SameSite=Lax");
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
