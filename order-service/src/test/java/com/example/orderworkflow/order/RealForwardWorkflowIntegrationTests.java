package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orderworkflow.order.orchestration.ForwardHttpClient;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaRecords.SagaStep;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.containers.PostgreSQLContainer;

/** Opt-in real JAR composition. The driver lives on the fixture classpath only. */
@EnabledIfSystemProperty(named = "test.real.forward.workflow", matches = "true")
class RealForwardWorkflowIntegrationTests {
    private static final Duration DISPATCH_INTERVAL = Duration.ofSeconds(20);
    static Duration demoInterval(Map<String, String> flags) {
        String mode = flags.getOrDefault("DEMO_DISPATCH_MODE", "default");
        if ("default".equals(mode)) return DISPATCH_INTERVAL;
        if (!"fast".equals(mode) || !"true".equals(flags.get("DEMO_INTERACTIVE"))
                || !"true".equals(flags.get("DEMO_UNIFIED"))
                || !"true".equals(flags.get("DEMO_BALANCE"))) {
            throw new IllegalArgumentException("Invalid fast demo profile");
        }
        return Duration.ofSeconds(2);
    }

    private static final Duration HTTP = Duration.ofSeconds(5);
    private static final String OWNER = "forward-fixture-owner";
    private static final String JAR = "-service/target/";
    private static final List<String> COMMON_ENV = List.of("SERVER_SSL_ENABLED", "SERVER_SSL_KEYSTORE",
            "SERVER_SSL_KEYSTOREPASSWORD", "SERVER_SSL_KEYSTORETYPE", "SERVER_ADDRESS",
            "MANAGEMENT_HEALTH_RABBIT_ENABLED", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD");
    private static final String SENTINEL = "forward.fixture.ambient";

    @Test
    void realCreateReserveCaptureCommitConfirm(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, true, false, false);
    }

    @Test
    void runningDispatcherDiscoversFreshCreateAndConfirmsWithoutTakeover(
            @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, false, false, false);
    }

    @Test
    void autonomousThreeServices(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, false, true, false);
    }

    @Test
    void autonomousLostReceiptAndCrash(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, false, true, true);
    }

    @Test
    @EnabledIfSystemProperty(named="test.capture.closure", matches="true")
    void autonomousCaptureClosure(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, false, true, false, "NO_EFFECT");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "EFFECT_FOUND first={0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SUCCEEDED", "EFFECT_FOUND"})
    @EnabledIfSystemProperty(named="test.capture.closure", matches="true")
    void autonomousCaptureFound(String first, @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        workflow(temp, false, true, false, "EFFECT_FOUND", first);
    }

    private void workflow(Path temp, boolean restart, boolean autonomous, boolean fault) throws Exception {
        workflow(temp, restart, autonomous, fault, null);
    }

    private void workflow(Path temp, boolean restart, boolean autonomous, boolean fault, String outcome) throws Exception {
        workflow(temp, restart, autonomous, fault, outcome, null);
    }

    private void workflow(Path temp, boolean restart, boolean autonomous, boolean fault, String outcome, String first)
            throws Exception {
        boolean closure = outcome != null;
        Path root = Path.of("..").toAbsolutePath().normalize();
        var env = new java.util.HashMap<String, String>();
        for (String service : List.of("order", "inventory", "payment")) {
            try (var files = Files.newDirectoryStream(root.resolve(service + JAR), "*-SNAPSHOT.jar")) {
                var candidates = new ArrayList<Path>();
                files.forEach(candidates::add);
                assertThat(candidates).as(service + " Boot JAR").hasSize(1);
                env.put(service.toUpperCase(java.util.Locale.ROOT) + "_FIXTURE_JAR", candidates.get(0).toString());
            }
        }
        OrderAuthIntegrationTests.httpsSettings((name, value) -> env.put(
                name.toUpperCase(java.util.Locale.ROOT).replace('.', '_').replace("-", ""), value.get().toString()));
        // Use the existing fixture certificate for all three loopback servers, and a certificate-only truststore.
        String password = env.get("SERVER_SSL_KEYSTOREPASSWORD");
        if (first != null) env.put("FIRST_CAPTURE_PROOF", first);
        if (closure) {
            env.put("CAPTURE_CLOSURE_FIXTURE", outcome);
            env.put("ORDER_CLOSURE_ENABLED", "true");
            env.put("ORDER_CAPTURE_CLOSURE_ENABLED", "true");
        }
        if (!closure && autonomous && !fault && Boolean.getBoolean("test.browser.checkout")) {
            env.put("CHECKOUT_SCRIPT", root.resolve("frontend/e2e/hp1.mjs").toString());
            env.put("CHECKOUT_NODE", System.getProperty("checkout.node", "/usr/bin/node"));

            if (Boolean.getBoolean("test.demo.interactive")) {
                if (restart || Boolean.getBoolean("test.h08.internal")) {
                    throw new IllegalStateException(
                            "Interactive D01 requires isolated browser mode");
                }

                env.put("DEMO_INTERACTIVE", "true");
                if (Boolean.getBoolean("test.demo.balance")) env.put("DEMO_BALANCE", "true");
                if (Boolean.getBoolean("test.demo.unified") && env.containsKey("DEMO_BALANCE"))
                    env.put("DEMO_UNIFIED", "true");
            }
        }
        env.put("DEMO_DISPATCH_MODE", System.getProperty("test.demo.dispatch", "default"));
        demoInterval(env);
        if (autonomous) {
            var store = temp.resolve("loopback.p12");
            var tool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "localhost", "-keyalg", "RSA", "-dname", "CN=localhost",
                    "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-keystore", store.toString(),
                    "-storetype", "PKCS12", "-storepass", password, "-validity", "2", "-noprompt").start();
            try (AutoCloseable cleanup = () -> stop(tool)) {
                assertThat(tool.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(tool.exitValue()).isZero();
            }
            env.put("SERVER_SSL_KEYSTORE", store.toUri().toString());
            env.put("AUTONOMOUS_FIXTURE", "true");
            if (fault) env.put("FAULT_FIXTURE", "true");
        }
        var keyStore = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(Path.of(URI.create(env.get("SERVER_SSL_KEYSTORE"))))) {
            keyStore.load(in, password.toCharArray());
        }
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("forward-fixture", keyStore.getCertificate(keyStore.aliases().nextElement()));
        if (env.containsKey("CHECKOUT_SCRIPT")) {
            Files.write(temp.resolve("order.der"), trust.getCertificate("forward-fixture").getEncoded());
        }
        Path trustPath = temp.resolve("trust.p12");
        try (var out = Files.newOutputStream(trustPath)) {
            trust.store(out, password.toCharArray());
        }
        env.put("FIXTURE_TRUSTSTORE", trustPath.toString());
        env.put("FIXTURE_DIR", temp.toString());
        env.put("INVENTORY_INTERNAL_ORDER_TOKEN", token());
        env.put("PAYMENT_INTERNAL_ORDER_TOKEN", token());
        env.put("ORDER_INTERNAL_INVENTORY_TOKEN", token());
        env.put("ORDER_INTERNAL_PAYMENT_TOKEN", token());
        env.put("ORDER_FORWARD_RUNNER_INVENTORY_TOKEN", env.get("INVENTORY_INTERNAL_ORDER_TOKEN"));
        env.put("ORDER_FORWARD_RUNNER_PAYMENT_TOKEN", env.get("PAYMENT_INTERNAL_ORDER_TOKEN"));
        env.put("ORDER_EVIDENCE_PROOF_INVENTORY_BEARER_TOKEN", env.get("INVENTORY_INTERNAL_ORDER_TOKEN"));
        env.put("ORDER_EVIDENCE_PROOF_PAYMENT_BEARER_TOKEN", env.get("PAYMENT_INTERNAL_ORDER_TOKEN"));
        env.put("MANAGEMENT_HEALTH_RABBIT_ENABLED", "false");
        env.put("SERVER_ADDRESS", "127.0.0.1");
        env.put("SERVER_PORT", "0");
        boolean hp2 = autonomous && !fault && Boolean.getBoolean("test.h08.internal");
        if (hp2) env.put("H08_INTERNAL", "true");
        var image = hp2 ? Hp2Runtime.image() : org.testcontainers.utility.DockerImageName.parse("postgres:16-alpine");
        try (var pg = new PostgreSQLContainer<>(image).withPassword(token());
                var inventory = new PostgreSQLContainer<>(image).withPassword(token());
                var payment = new PostgreSQLContainer<>(image).withPassword(token())) {
            boolean compact = hp2 && Boolean.getBoolean("test.h08.localPg");
            if (compact) {
                Hp2Runtime.clusters(pg, env);
            } else if (autonomous) {
                provision(pg, "order", env);
                provision(inventory, "inventory", env);
                provision(payment, "payment", env);
            } else {
                pg.start();
                env.put("SPRING_DATASOURCE_URL", pg.getJdbcUrl());
                env.put("SPRING_DATASOURCE_USERNAME", pg.getUsername());
                env.put("SPRING_DATASOURCE_PASSWORD", pg.getPassword());
            }
            String assertj = Path.of(org.assertj.core.api.Assertions.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).toString();
            // Never expose unrelated @Configuration classes to the Boot application scan.
            Path loader = temp.resolve("loader");
            for (Class<?> type : List.of(RealForwardWorkflowIntegrationTests.class, Driver.class,
                    OwnerDriver.class, AutonomousForwardFixture.class, ForwardFaultServer.class,
                    InteractivePaymentSession.class,
                    InteractiveDemoOracle.class,
                    InteractiveDemoOracle.ConfirmedOrder.class,
                    InteractiveDemoOracle.Snapshot.class,
                    DemoBalanceReader.class,
                    DemoBalanceReader.Balance.class)) {
                String resource = type.getName().replace('.', '/') + ".class";
                Path target = loader.resolve(resource);
                Files.createDirectories(target.getParent());
                try (var input = type.getClassLoader().getResourceAsStream(resource)) {
                    Files.copy(input, target);
                }
            }
            env.put("FIXTURE_LOADER_PATH", loader.toAbsolutePath() + "," + assertj);
            var launcher = new ProcessBuilder(java(), "-XX:TieredStopAtLevel=1", "-Djavax.net.ssl.trustStore=" + trustPath,
                    "-Djavax.net.ssl.trustStorePassword=" + password,
                    "-Dloader.path=" + env.get("FIXTURE_LOADER_PATH"),
                    "-Dloader.main=" + Driver.class.getName(), "-cp", env.get("ORDER_FIXTURE_JAR"),
                    "org.springframework.boot.loader.launch.PropertiesLauncher", restart ? "restart" : "continuous");
            launcher.environment().put("SPRING_APPLICATION_JSON",
                    "{\"spring.flyway.url\":\"jdbc:postgresql://127.0.0.1:1/unused\"}");
            launcher.environment().put("JAVA_TOOL_OPTIONS", "-D" + SENTINEL + "=true");
            isolate(launcher, Files.createDirectory(temp.resolve("order")), env);
            var log = temp.resolve("workflow.log");
            var process = launcher.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try (AutoCloseable cleanup = () -> stop(process)) {
                // Closure includes the real 180s lease, owner restart and receipt checks.
                long timeoutSeconds = env.containsKey("DEMO_INTERACTIVE")
                        ? (env.containsKey("DEMO_UNIFIED") ? 4500 : 840) : (fault || closure ? 360 : 240);

                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    throw new AssertionError("Forward fixture exceeded deadline, logs at " + temp);
                }
                // Emit only our allowlisted observations; service logs stay in the fixture directory.
                try (var lines = Files.lines(log)) {
                    lines.filter(line -> line.startsWith("forward45 ")).forEach(System.out::println);
                }
                assertThat(process.exitValue()).as("forward fixture exit, logs at %s", temp).isZero();
            }
            // Only after the original xmin, replay and restart proofs. All three DBs are still live.
            if (hp2) {
                Hp2Runtime.run(root, temp, env, image, compact ? pg : null);
            }
        }
    }

    static void provision(PostgreSQLContainer<?> pg, String service, Map<String, String> env) throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        String name = service.equals("order") ? "test" : "gate_" + service + "_" + id;
        String login = "fixture_" + id.substring(0, 16);
        var port = com.github.dockerjava.api.model.ExposedPort.tcp(5432);
        pg.withDatabaseName(name).withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                        com.github.dockerjava.api.model.Ports.Binding.bindIp("127.0.0.1"), port)));
        pg.start();
        var bindings = pg.getContainerInfo().getNetworkSettings().getPorts().getBindings().get(port);
        assertThat(bindings).hasSize(1);
        assertThat(bindings[0].getHostIp()).isEqualTo("127.0.0.1");
        // Read identity via the container control plane, independently of the JDBC route.
        var result = pg.execInContainer("sh", "-c", """
                psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Atq -v ON_ERROR_STOP=1 <<'SQL'
                \\getenv secret POSTGRES_PASSWORD
                CREATE ROLE %1$s LOGIN PASSWORD :'secret';
                ALTER DATABASE %2$s OWNER TO %1$s;
                REVOKE CONNECT ON DATABASE %2$s FROM PUBLIC;
                GRANT EXECUTE ON FUNCTION pg_control_system() TO %1$s;
                ALTER ROLE %3$s NOLOGIN;
                SELECT system_identifier,d.oid,r.oid FROM pg_control_system(),pg_database d
                  JOIN pg_roles r ON d.datdba=r.oid WHERE datname=current_database();
                SQL
                """.formatted(login, name, pg.getUsername()));
        if (result.getExitCode() != 0) throw new IllegalStateException("Private PG bootstrap failed");
        String prefix = service.toUpperCase(java.util.Locale.ROOT) + "_";
        String url = "jdbc:postgresql://127.0.0.1:" + pg.getMappedPort(5432) + "/" + name
                + (service.equals("inventory") ? "?connectTimeout=2&socketTimeout=2" : "");
        env.put(prefix + "PIN", result.getStdout().strip());
        env.put(prefix + "DATABASE", name);
        env.put(prefix + "LOGIN", login);
        env.put(prefix + "PASSWORD", pg.getPassword());
        env.put(prefix + "URL", url);
        if (service.equals("order")) {
            env.put("SPRING_DATASOURCE_URL", url);
            env.put("SPRING_DATASOURCE_USERNAME", login);
            env.put("SPRING_DATASOURCE_PASSWORD", pg.getPassword());
            AutonomousForwardFixture.verify(new org.springframework.jdbc.datasource.DriverManagerDataSource(url, login, pg.getPassword()),
                    env.get("ORDER_PIN"));
        }
    }

    private static String token() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void stop(Process process) throws Exception {
        var tree = new ArrayList<>(process.descendants().toList());
        tree.add(process.toHandle());
        tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroy);
        var exits = java.util.concurrent.CompletableFuture.allOf(tree.stream()
                .map(ProcessHandle::onExit).toArray(java.util.concurrent.CompletableFuture[]::new));
        try {
            exits.get(5, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException slow) {
            tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            exits.get(5, TimeUnit.SECONDS);
        }
    }

    private static void isolate(ProcessBuilder process, Path directory, Map<String, String> allowlist) {
        process.directory(directory.toAbsolutePath().toFile());
        process.environment().clear();
        process.environment().putAll(allowlist);
    }

    private static void assertNoAmbientConfiguration() {
        assertThat(System.getenv().keySet()).doesNotContain("SPRING_APPLICATION_JSON", "SPRING_FLYWAY_URL",
                "SPRING_CONFIG_LOCATION", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS");
        assertThat(System.getProperty(SENTINEL)).isNull();
    }

    private static void verifyDatabase(JdbcTemplate jdbc, String expected, String database) throws Exception {
        try (var connection = jdbc.getDataSource().getConnection()) {
            assertThat(connection.getMetaData().getURL()).as("actual fixture JDBC destination").isEqualTo(expected);
        }
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(database);
    }

    /** Boots the owner JAR normally, with a test-only pipe to tick the real sender. */
    public static final class OwnerDriver {
        public static void main(String[] args) throws Exception {
            assertNoAmbientConfiguration();
            String service = System.getenv("FIXTURE_SERVICE");
            boolean inventory = "inventory".equals(service);
            String prefix = inventory ? "com.example.orderworkflow.inventory." : "com.example.orderworkflow.payment.";
            String other = inventory ? "PAYMENT" : "INVENTORY";
            assertThat(System.getenv().keySet()).doesNotContain(other + "_INTERNAL_ORDER_TOKEN",
                    "ORDER_INTERNAL_" + other + "_TOKEN");
            try (var context = SpringApplication.run(Class.forName(prefix
                    + (inventory ? "InventoryServiceApplication" : "PaymentServiceApplication")));
                    var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in,
                            StandardCharsets.US_ASCII))) {
                verifyDatabase(context.getBean(JdbcTemplate.class), System.getenv("SPRING_DATASOURCE_URL"),
                        System.getenv("FIXTURE_DATABASE"));
                var type = Class.forName(prefix + "service." + (inventory ? "Inventory" : "Payment") + "EvidenceSender");
                var sender = context.getBean(type);
                var runOnce = type.getMethod("runOnce");
                Files.createFile(Path.of("datasource-verified"));
                for (String line; (line = input.readLine()) != null;) {
                    assertThat(line).isEqualTo("deliver");
                    assertThat(runOnce.invoke(sender)).isEqualTo(true);
                }
            }
        }
    }

    public static final class Driver {
        private final Map<String, String> env = System.getenv();
        private Process server;
        private Process checkout;
        private String trace = "real-forward-45";
        private final boolean closure = env.containsKey("CAPTURE_CLOSURE_FIXTURE");
        private final boolean found = "EFFECT_FOUND".equals(env.get("CAPTURE_CLOSURE_FIXTURE"));
        private ServerSocket unavailableSender;
        private final boolean fault = "true".equals(env.get("FAULT_FIXTURE"));
        private final boolean autonomous = "true".equals(env.get("AUTONOMOUS_FIXTURE"));
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(HTTP).build();
        private final List<Process> owners = new ArrayList<>();
        private final Map<String, Process> ownerByService = new java.util.HashMap<>();
        private final Path artifacts = Path.of(env.get("FIXTURE_DIR"));

        public static void main(String[] args) throws Exception {
            assertNoAmbientConfiguration();
            new Driver().run("restart".equals(args[0]));
        }

        private void run(boolean restart) throws Exception {
            int inventoryPort;
            int paymentPort;
            try (var inv = new ServerSocket(0); var pay = new ServerSocket(0)) {
                inventoryPort = inv.getLocalPort();
                paymentPort = pay.getLocalPort();
            }
            var inventoryOrigin = origin(inventoryPort);
            var paymentOrigin = origin(paymentPort);
            SagaRepository.ForwardClaim abandoned = null;
            try (var initial = SpringApplication.run(OrderServiceApplication.class,
                    "--order.evidence.proof.inventory.base-url=" + inventoryOrigin,
                    "--order.evidence.proof.payment.base-url=" + paymentOrigin)) {
                assertThat(initial.containsBean("forwardDispatcher")).isFalse();
                var db = initial.getBean(JdbcTemplate.class);
                verifyDatabase(db, env.get("SPRING_DATASOURCE_URL"), "test");
                if (autonomous) AutonomousForwardFixture.verify(db.getDataSource(), env.get("ORDER_PIN"));
                if (!autonomous) {
                    db.execute("CREATE DATABASE forward_inventory");
                    db.execute("CREATE DATABASE forward_payment");
                }
                if (restart) {
                    var orderOrigin = origin(((ServletWebServerApplicationContext) initial).getWebServer().getPort());
                    var orderId = create(orderOrigin, db, initial.getBean(ObjectMapper.class),
                            initial.getBean(PasswordEncoder.class));
                    assertThat(count(db, "saga_attempts")).isZero();
                    assertThat(db.queryForObject("SELECT claim_token IS NULL FROM sagas WHERE order_id=?",
                            Boolean.class, orderId)).isTrue();
                    abandoned = initial.getBean(SagaRepository.class).claimNextForward(Duration.ofSeconds(30))
                            .orElseThrow();
                    assertThat(abandoned.orderId()).isEqualTo(orderId);
                    assertThat(count(db, "saga_attempts")).isZero();
                }
            }
            // The isolated owner boot needs an exact cohort. Leave one polling interval for each
            // owner to start, and independently assert readiness before its first effect.
            // Keep the sender running against an isolated unavailable TLS endpoint.
            // No traffic is accepted or decrypted. Gate and journal proof HTTPS stay connected.
            try (var outage = found ? new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")) : null;
                    AutoCloseable cleanup = this::stopOwners;
                    AutoCloseable browserCleanup = () -> { if (checkout != null) stop(checkout); };
                    AutoCloseable serverCleanup = () -> { if (server != null) stop(server); };
                    var context = fault ? SpringApplication.run(OrderServiceApplication.class)
                            : startDispatcher(inventoryOrigin, paymentOrigin, 0)) {
                unavailableSender = outage;
                var orderOrigin = fault ? startServer(inventoryOrigin, paymentOrigin, 0)
                        : origin(((ServletWebServerApplicationContext) context).getWebServer().getPort());
                var db = context.getBean(JdbcTemplate.class);
                verifyDatabase(db, env.get("SPRING_DATASOURCE_URL"), "test");
                final String orderId;
                final long dispatchGeneration;
                if (restart) {
                    assertThat(db.queryForObject("SELECT claim_token FROM sagas WHERE order_id=?", UUID.class, abandoned.orderId()))
                            .isEqualTo(abandoned.claim().token());
                    assertThat(count(db, "saga_attempts")).isZero();
                    db.update("""
                            UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                                lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                            """, abandoned.orderId());
                    assertThat(db.queryForObject("SELECT expire_at>clock_timestamp() FROM orders WHERE order_id=?",
                            Boolean.class, abandoned.orderId())).isTrue();
                    dispatchGeneration = abandoned.claim().generation() + 1;
                    System.out.println("forward45 Order restarted after committed claim and before first SEND");
                } else {
                    dispatchGeneration = 1;
                }
                if (autonomous) AutonomousForwardFixture.verify(db.getDataSource(), env.get("ORDER_PIN"));
                var json = context.getBean(ObjectMapper.class);
                var sagas = context.getBean(SagaRepository.class);
                var persistence = context.getBean(SagaPersistenceRepository.class);
                var inventory = launch("inventory", "forward_inventory", inventoryOrigin, Map.of(
                        "INVENTORY_ORDER_GATE_ORIGIN", orderOrigin.toString()));
                inventory.update("""
                        INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                        VALUES (?, 'SKU-001', 'STORE-001', 'Fixture', 10)
                        """, UUID.randomUUID());
                if ("true".equals(env.get("DEMO_INTERACTIVE"))) {
                    if (!autonomous || restart || closure || fault) {
                        throw new IllegalStateException(
                                "Invalid interactive demo mode");
                    }

                    runInteractiveThreeOrders(
                            orderOrigin, inventoryOrigin, paymentOrigin,
                            db, inventory, sagas, json,
                            context.getBean(PasswordEncoder.class));

                    return;
                }

                if (restart) {
                    orderId = abandoned.orderId();
                } else {
                    if (!fault) assertThat(context.getBean("forwardDispatcher", org.springframework.context.SmartLifecycle.class).isRunning()).isTrue();
                    orderId = create(orderOrigin, db, json, context.getBean(PasswordEncoder.class));
                }
                var inventoryClient = new ForwardHttpClient(inventoryOrigin, env.get("INVENTORY_INTERNAL_ORDER_TOKEN"),
                        HTTP, http.sslContext(), json);
                var paymentClient = new ForwardHttpClient(paymentOrigin, env.get("PAYMENT_INTERNAL_ORDER_TOKEN"),
                        HTTP, http.sslContext(), json);
                var reserve = step(sagas, orderId, "RESERVE");
                observed(db, reserve, dispatchGeneration);
                var gate = db.queryForMap("SELECT invocation_id, decision_id, generation FROM gate_invocations");
                var receipt = send(HttpRequest.newBuilder(orderOrigin.resolve("/internal/v1/saga/gate-invocations/"
                        + gate.get("invocation_id"))).timeout(HTTP).header("X-Correlation-Id", trace)
                        .header("Authorization", "Bearer " + env.get("ORDER_INTERNAL_INVENTORY_TOKEN")).GET().build());
                var decision = json.readTree(receipt.body());
                assertThat(receipt.statusCode()).isEqualTo(200);
                assertThat(decision.path("invocationId").asText()).isEqualTo(gate.get("invocation_id").toString());
                assertThat(decision.path("decisionId").asText()).isEqualTo(gate.get("decision_id").toString());
                assertThat(decision.path("generation").longValue()).isEqualTo(dispatchGeneration);
                assertThat(decision.path("decidedAt").isTextual()).isTrue();
                assertThat(decision.path("decidedAt").asText()).endsWith("Z");
                var claim = db.queryForObject("""
                        SELECT claim_token, generation, lease_until FROM sagas WHERE order_id=?
                        """, (rs, n) -> new SagaPersistenceRepository.Claim(rs.getObject(1, UUID.class),
                        rs.getLong(2), rs.getTimestamp(3).toInstant()), orderId);
                if (restart) {
                    assertThat(claim.token()).isNotEqualTo(abandoned.claim().token());
                }
                assertThat(claim.generation()).isEqualTo(dispatchGeneration);
                assertThat(persistence.findCurrentAttempt(orderId).orElseThrow().attemptId()).isNull();
                evidence(json, db, inventory, orderOrigin, inventoryOrigin, reserve, "inventory", "RESERVED");
                await("authorized first attempt", () -> steps(sagas, orderId, "CAPTURE").size() == 1);

                var capture = step(sagas, orderId, "CAPTURE");
                var binding = json.readTree(capture.requestPayload());
                var attempt = persistence.findCurrentAttempt(orderId).orElseThrow();
                assertThat(binding.path("attemptId").asText()).isEqualTo(attempt.attemptId().toString());
                assertThat(binding.path("obligationId").asText()).isEqualTo(attempt.obligationId().toString());
                assertThat(binding.path("ownerPrincipalId").asText()).isEqualTo(OWNER);
                assertThat(binding.path("amount").asText()).isEqualTo("200.00");
                assertThat(binding.path("currency").asText()).isEqualTo("VND");
                String cohort = orderId + ":" + attempt.attemptId();
                if (closure && !found) {
                    // Payment starts only after the real dispatcher lost the original HTTP call.
                    await("committed original SEND", () -> !sagas.findAttempts(capture.stepId()).isEmpty());
                    assertThat(gateCount(db,capture)).isZero();
                    db.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",orderId);
                }
                var paymentOptions = Map.of(
                        "PAYMENT_ORDER_GATE_ORIGIN", orderOrigin.toString(),
                        "PAYMENT_CAPTURE_HTTP_AUTHORITY_ORIGIN", orderOrigin.toString(),
                        "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT", cohort,
                        "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED", "true",
                        "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT", cohort,
                        "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT", "250");
                var payment = launch("payment", "forward_payment", paymentOrigin, paymentOptions);
                // Same isolated mode setup as #166's canonical_capture_http.py; the DB cutover guard still runs.
                assertThat(payment.update("UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton")).isOne();
                payment.update("""
                        INSERT INTO mock_accounts(account_id,principal_id,currency,balance)
                        VALUES ('ACCT-1', ?, 'VND', 500)
                        """, OWNER);
                if (closure) {
                    if (found) {
                        try {
                            observed(db,capture,dispatchGeneration);
                        } catch (AssertionError missing) {
                            System.out.printf("forward45 CAPTURE sends=%d gates=%d debits=%d paymentAlive=%b%n",
                                    db.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                                            Integer.class,capture.stepId()),gateCount(db,capture),debits(payment),
                                    ownerByService.get("payment").isAlive());
                            throw missing;
                        }
                        assertThat(debits(payment)).isOne();
                        assertThat(count(payment,"payment_evidence_delivery")).isOne();
                        db.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",orderId);
                    }
                    verifyCaptureClosure(db, payment, orderId, capture, paymentOrigin, paymentOptions);
                    return;
                }
                assertThat(sagas.findAttempts(capture.stepId())).isEmpty();
                assertThat(debits(payment)).isZero();
                observed(db, capture, dispatchGeneration);
                assertThat(steps(sagas, orderId, "COMMIT")).isEmpty();
                assertThat(debits(payment)).isOne();
                assertThat(payment.queryForObject("SELECT balance FROM mock_accounts", BigDecimal.class))
                        .isEqualByComparingTo("300.00");
                assertThat(payment.queryForMap("""
                        SELECT obligation_id,attempt_id,amount,currency FROM payment_ledger WHERE direction='DEBIT'
                        """)).containsEntry("obligation_id", attempt.obligationId())
                        .containsEntry("attempt_id", attempt.attemptId()).containsEntry("amount", new BigDecimal("200.00"))
                        .containsEntry("currency", "VND");
                assertThat(count(payment, "operation_journal")).isOne();
                assertThat(count(payment, "payment_journal_proof_history")).isOne();
                assertThat(count(payment, "payment_evidence_delivery")).isOne();
                if (!autonomous) {
                    var captureReplay = paymentClient.send(capture, claim.token(), claim.generation());
                    assertThat(captureReplay.httpStatus()).isEqualTo(200);
                    assertThat(captureReplay.response()).isEqualTo(json.readTree(payment.queryForObject(
                            "SELECT response_snapshot::text FROM operation_journal", String.class)));
                }
                assertThat(payment.queryForMap("""
                        SELECT obligation_id, successful_attempt_id FROM payment_obligations
                        """)).containsEntry("obligation_id", attempt.obligationId())
                        .containsEntry("successful_attempt_id", attempt.attemptId());
                assertThat(debits(payment)).isOne();
                assertThat(count(payment, "operation_journal")).isOne();
                assertThat(count(payment, "payment_journal_proof_history")).isOne();
                assertThat(count(payment, "payment_evidence_delivery")).isOne();
                assertThat(gateCount(db, capture)).isOne();

                evidence(json, db, payment, orderOrigin, paymentOrigin, capture, "payment", "SUCCEEDED");
                await("authorized commit", () -> steps(sagas, orderId, "COMMIT").size() == 1);
                var commit = step(sagas, orderId, "COMMIT");
                observed(db, commit, dispatchGeneration);
                assertPending(db, orderId);
                var stock = inventory.queryForMap("SELECT on_hand_quantity,reserved_quantity,sold_quantity FROM inventory");
                assertThat(stock).containsEntry("on_hand_quantity", 10).containsEntry("reserved_quantity", 0).containsEntry("sold_quantity", 2);
                assertThat(inventory.queryForObject("SELECT status FROM reservations", String.class))
                        .isEqualTo("COMMITTED");
                assertThat(count(inventory, "inventory_operations")).isEqualTo(2);
                assertThat(count(inventory, "inventory_journal_proof_history")).isEqualTo(2);
                if (!autonomous) {
                    var commitReplay = inventoryClient.send(commit, claim.token(), claim.generation());
                    assertThat(commitReplay.httpStatus()).isEqualTo(200);
                    assertThat(commitReplay.response()).isEqualTo(json.readTree(inventory.queryForObject(
                            "SELECT response_payload::text FROM inventory_operations WHERE operation='COMMIT'", String.class)));
                }
                assertThat(inventory.queryForMap("SELECT on_hand_quantity,reserved_quantity,sold_quantity FROM inventory"))
                        .isEqualTo(stock);
                assertThat(count(inventory, "inventory_operations")).isEqualTo(2);
                assertThat(count(inventory, "inventory_journal_proof_history")).isEqualTo(2);
                assertThat(gateCount(db, commit)).isOne();

                if (restart) {
                    // Keep both owners live with the same Order origin. Close Order after real COMMIT
                    // and before its sender delivers Evidence, then expire the old lease while Order is down.
                    var persisted = new JdbcTemplate(new DriverManagerDataSource(env.get("SPRING_DATASOURCE_URL"),
                            env.get("SPRING_DATASOURCE_USERNAME"), env.get("SPRING_DATASOURCE_PASSWORD")));
                    context.close();
                    persisted.update("""
                            UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                                lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                            """, orderId);
                }
                try (var replacement = restart ? startDispatcher(inventoryOrigin, paymentOrigin, orderOrigin.getPort()) : null) {
                    var resumed = restart ? replacement : context;
                    var resumedDb = resumed.getBean(JdbcTemplate.class);
                    verifyDatabase(resumedDb, env.get("SPRING_DATASOURCE_URL"), "test");
                    if (!autonomous) {
                        // Withhold COMMIT proof for a full tick even when the original claim remains live.
                        Thread.sleep(DISPATCH_INTERVAL.plusSeconds(1).toMillis());
                        assertPending(resumedDb, orderId);
                        assertThat(count(resumedDb, "verified_evidence")).isEqualTo(2);
                        assertThat(count(resumedDb, "saga_attempts")).isEqualTo(3);
                        assertThat(resumedDb.queryForObject("SELECT generation FROM sagas WHERE order_id=?",
                                Long.class, orderId)).isEqualTo(dispatchGeneration);
                        System.out.println("forward45 waiting for original COMMIT Evidence; no resend");
                    }
                    if (fault) crashAndRecover(db, inventory, inventoryOrigin, paymentOrigin, orderOrigin, orderId, claim);
                    var envelope = evidence(json, resumedDb, inventory, orderOrigin, inventoryOrigin,
                            commit, "inventory", "COMMITTED");
                    JsonNode terminal = autonomous && !fault ? poll(orderOrigin, json, orderId) : null;
                    await("autonomous Confirm", () -> "CONFIRMED".equals(resumedDb.queryForObject(
                            "SELECT status FROM orders WHERE order_id=?", String.class, orderId)));
                    assertThat(resumedDb.queryForObject("""
                            SELECT count(*) FROM orders o JOIN sagas s USING(order_id)
                            JOIN outbox_events e ON e.aggregate_id=o.order_id
                            WHERE o.order_id=? AND o.status='CONFIRMED' AND o.confirmed_at<o.expire_at
                              AND s.status='COMPLETED' AND e.event_type='OrderConfirmed'
                              AND o.xmin=s.xmin AND s.xmin=e.xmin
                            """, Integer.class, orderId)).isOne();
                    if (!autonomous) replayCommitEvidence(json, orderOrigin, envelope);
                    assertThat(count(resumedDb, "outbox_events")).isOne();
                    assertThat(count(resumedDb, "saga_attempts")).isEqualTo(3);
                    assertThat(gateCount(resumedDb, commit)).isOne();
                    assertThat(inventory.queryForMap("SELECT on_hand_quantity,reserved_quantity,sold_quantity FROM inventory"))
                            .isEqualTo(stock);
                    assertThat(count(inventory, "inventory_operations")).isEqualTo(2);
                    assertThat(count(resumedDb, "verified_evidence")).isEqualTo(3);
                    assertThat(count(resumedDb, "payment_attempts")).isOne();
                    assertThat(resumed.getBean(SagaRepository.class).findSteps(reserve.sagaId()).stream().map(SagaStep::operation))
                            .containsExactlyInAnyOrder("RESERVE", "CAPTURE", "COMMIT");
                    assertThat(debits(payment)).isOne();
                    System.out.printf("forward45 CONFIRMED trace=%s order=%s debit=1 stock=%s outbox=1%n",
                            trace, orderId, stock);
                    assertThat(resumedDb.queryForObject("SELECT generation FROM sagas WHERE order_id=?",
                            Long.class, orderId)).isEqualTo(restart || fault ? dispatchGeneration + 1 : dispatchGeneration);
                    if (fault) {
                        assertThat(resumedDb.queryForObject("SELECT updated_at>=? FROM orders WHERE order_id=?",
                                Boolean.class, java.sql.Timestamp.from(claim.leaseUntil()), orderId)).isTrue();
                        System.out.println("forward45 generation=2 Confirm after original lease expiry");
                    }
                    if (autonomous && !fault) {
                        verifyEvent(db, json, orderId);
                        assertThat(terminal.path("currentAttemptId").asText()).isEqualTo(attempt.attemptId().toString());
                        assertThat(terminal.path("obligationId").asText()).isEqualTo(attempt.obligationId().toString());
                        assertThat(terminal.path("attempts").size()).isOne();
                        assertThat(terminal.at("/attempts/0/status").asText()).isEqualTo("SUCCEEDED");
                        assertThat(terminal.at("/attempts/0/attemptId").asText()).isEqualTo(attempt.attemptId().toString());
                        assertThat(count(db, "orders")).isOne();
                        assertThat(count(db, "sagas")).isOne();
                        assertThat(count(db, "payment_attempts")).isOne();
                        assertThat(count(payment, "payment_attempts")).isOne();
                        assertThat(count(db, "saga_intents")).isEqualTo(3);
                        assertThat(count(db, "gate_invocations")).isEqualTo(3);
                        String[] orderTables = {"order_idempotency", "order_items", "payment_obligations", "orders", "sagas", "saga_steps", "saga_attempts", "saga_intents",
                                "gate_invocations", "payment_attempts", "verified_evidence", "outbox_events"};
                        String[] inventoryTables = {"inventory_proof_versions", "reservation_items", "inventory", "reservations", "inventory_operations",
                                "inventory_journal_proof_history", "inventory_evidence_delivery"};
                        String[] paymentTables = {"payment_attempts", "payment_obligations", "payment_proof_versions",
                                "mock_accounts", "payment_ledger", "operation_journal",
                                "payment_journal_proof_history", "payment_evidence_delivery"};
                        var ordersBefore = snapshot(db, orderTables);
                        var inventoryBefore = snapshot(inventory, inventoryTables);
                        var paymentBefore = snapshot(payment, paymentTables);
                        var replay = request(ownerBrowser, orderOrigin, json, "", createPayload, ownerCsrf, 202, null);
                        assertThat(replay).isEqualTo(accepted);
                        assertThat(ordersBefore.equals(snapshot(db, orderTables))).as("Order replay").isTrue();
                        assertThat(inventoryBefore.equals(snapshot(inventory, inventoryTables))).as("Stock replay").isTrue();
                        assertThat(paymentBefore.equals(snapshot(payment, paymentTables))).as("Debit replay").isTrue();
                        request(ownerBrowser, orderOrigin, json, "", createPayload.replace("quantity\":2", "quantity\":3"),
                                ownerCsrf, 409, "IDEMPOTENCY_KEY_CONFLICT");
                        request(foreignBrowser, orderOrigin, json, "/" + orderId, null, null, 403, "ORDER_ACCESS_DENIED");
                        request(http, orderOrigin, json, "/" + orderId, null, null, 401, "UNAUTHENTICATED");
                        request(ownerBrowser, orderOrigin, json, "/H08-MISSING", null, null, 404, "ORDER_NOT_FOUND");
                        assertThat(readOrder(orderOrigin, json, orderId)).isEqualTo(terminal);
                        System.out.printf("forward45 GET=CONFIRMED replay=202 conflict=409 foreign=403 anonymous=401 "
                                + "absent=404 attempt=%s obligation=%s balance=300.00 VND%n",
                                attempt.attemptId(), attempt.obligationId());
                        if (checkout != null) {
                            assertThat(checkout.waitFor(30, TimeUnit.SECONDS)).as("browser terminal").isTrue();
                            assertThat(checkout.exitValue()).as("see checkout.log").isZero();
                            System.out.println("forward45 browser login, lost 202, replay PENDING, GET outage, GET/UI CONFIRMED");
                        }
                        context.close();
                        try (var fresh = startDispatcher(inventoryOrigin, paymentOrigin, orderOrigin.getPort())) {
                            var reopened = fresh.getBean(JdbcTemplate.class);
                            AutonomousForwardFixture.verify(reopened.getDataSource(), env.get("ORDER_PIN"));
                            assertThat(fresh.getBean("forwardDispatcher", org.springframework.context.SmartLifecycle.class)
                                    .isRunning()).isTrue();
                            Thread.sleep(DISPATCH_INTERVAL.plusSeconds(1).toMillis());
                            assertThat(owners.stream().allMatch(Process::isAlive)).isTrue();
                            assertThat(ordersBefore.equals(snapshot(reopened, orderTables))).as("Order stable").isTrue();
                            assertThat(inventoryBefore.equals(snapshot(inventory, inventoryTables))).as("Stock stable").isTrue();
                            assertThat(paymentBefore.equals(snapshot(payment, paymentTables))).as("Debit stable").isTrue();
                            if (env.containsKey("H08_INTERNAL")) {
                                json.writeValue(artifacts.resolve("admission.json").toFile(), Map.ofEntries(
                                        Map.entry("source", "cross-service-runtime"),
                                        Map.entry("accepted", reopened.queryForObject("SELECT response_code FROM order_idempotency", Integer.class)),
                                        Map.entry("initial", accepted.path("status")),
                                        Map.entry("order_id", accepted.path("orderId")),
                                        Map.entry("correlation_id", accepted.path("correlationId")),
                                        Map.entry("attempt_id", attempt.attemptId()),
                                        Map.entry("owner_poll", terminal.path("orderId").asText().equals(orderId)),
                                        Map.entry("replay_unchanged", replay.equals(accepted)),
                                        Map.entry("status", terminal.path("status")),
                                        Map.entry("debits", debits(payment)),
                                        Map.entry("commits", inventory.queryForObject(
                                                "SELECT count(*) FROM inventory_operations WHERE operation='COMMIT'", Integer.class))));
                            }
                            System.out.println("forward45 autonomous Order restart unchanged across business tables");
                        }
                    }
                }
            }
        }

        private void verifyCaptureClosure(JdbcTemplate db, JdbcTemplate payment, String order, SagaStep capture,
                URI paymentOrigin, Map<String, String> options)
                throws Exception {
            // Respect the real fixture lease. No manual takeover, proof submission or dispatch.
            long deadline = System.nanoTime() + Duration.ofSeconds(150).toNanos();
            while (count(payment,"payment_closure_decisions")==0 && System.nanoTime()<deadline) Thread.sleep(250);
            System.out.printf("forward45 closure51 capture sends=%d C sends=%d decisions=%d tombstones=%d delivery=%d%n",
                    db.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                            Integer.class,capture.stepId()), count(db,"closure_dispatch_sends"),
                    count(payment,"payment_closure_decisions"), count(payment,"closure_tombstones"),
                    count(payment,"payment_evidence_delivery"));
            assertThat(count(payment,"closure_tombstones")).isEqualTo(found ? 0 : 1);
            assertThat(payment.queryForObject("SELECT snapshot->>'status' FROM payment_closure_proof_history",
                    String.class)).isEqualTo(env.get("CAPTURE_CLOSURE_FIXTURE"));
            if (found) {
                assertThat(payment.queryForObject("""
                        SELECT c.snapshot->'closure'->>'effectId'=o.result->>'paymentId'
                        FROM payment_closure_proof_history c JOIN payment_journal_proof_history o USING(intent_id)
                        JOIN operation_journal j ON j.journal_id=o.journal_id WHERE j.final_status='SUCCEEDED' AND c.resource_version=2 AND o.resource_version=1
                        """,Boolean.class)).isTrue();
            }
            assertThat(count(payment,"payment_closure_decisions")).isOne();
            assertThat(count(payment,"payment_closure_proof_history")).isOne();
            assertThat(count(db,"closure_dispatch_sends")).isOne();
            assertThat(count(db,"payment_attempts")).isOne();
            assertThat(debits(payment)).isEqualTo(found ? 1 : 0);
            assertThat(payment.queryForObject("SELECT balance FROM mock_accounts",BigDecimal.class))
                    .isEqualByComparingTo(found ? "300" : "500");
            assertThat(db.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                    Integer.class,capture.stepId())).isOne();
            assertPending(db,order);
            if (found) {
                assertThat(count(db,"closure_evidence_bindings")).isZero();
                // Restart only Payment with the original pinned database and real delivery origin.
                var previous = ownerByService.get("payment");
                stop(previous);
                owners.remove(previous);
                unavailableSender = null;
                String first = env.get("FIRST_CAPTURE_PROOF");
                boolean originalFirst = "SUCCEEDED".equals(first);
                assertThat(first).isIn("SUCCEEDED", "EFFECT_FOUND");
                assertThat(captureProofs(db, order)).isEmpty();
                // Both DUE and EXPIRED claims use SKIP LOCKED. Hold only the second
                // delivery across restart. No writes, timestamp edits or manual sender calls.
                try (var gate = payment.getDataSource().getConnection()) {
                    gate.setAutoCommit(false);
                    try (var lock = gate.prepareStatement("""
                            SELECT delivery_id FROM payment_evidence_delivery
                            WHERE (journal_id IS NULL)=? AND state IN ('PENDING','IN_FLIGHT')
                            FOR UPDATE NOWAIT
                            """)) {
                        lock.setBoolean(1, originalFirst);
                        try (var rows = lock.executeQuery()) {
                            assertThat(rows.next()).isTrue();
                            assertThat(rows.next()).isFalse();
                        }
                        launch("payment", "forward_payment", paymentOrigin, options);
                        await("first autonomous receipt " + first, () -> payment.queryForObject("""
                                SELECT count(*) FROM payment_evidence_delivery WHERE state='DELIVERED'
                                  AND (journal_id IS NOT NULL)=? AND claim_token IS NULL AND lease_until IS NULL
                                """,Integer.class,originalFirst)==1);
                        // Observe across two 5s scan intervals, not just at receipt time.
                        long until = System.nanoTime() + Duration.ofSeconds(11).toNanos();
                        do {
                            assertThat(captureProofs(db,order)).containsExactly(first + (originalFirst ? ":1" : ":2"));
                            assertThat(count(db,"closure_evidence_bindings")).isEqualTo(originalFirst ? 0 : 1);
                            assertThat(db.queryForObject("""
                                    SELECT retry_reason FROM saga_steps WHERE operation='CLOSURE'
                                    """, String.class)).isNotNull().isNotEqualTo("FINAL_OUTCOME");
                            assertSingleEffect(db,payment,order,capture);
                            Thread.sleep(250);
                        } while (System.nanoTime()<until);
                        reportArrival(db,payment,order,"first");
                    } finally {
                        gate.rollback();
                    }
                }
            }
            try {
                await("verified Closure and final retry", () -> db.queryForObject("""
                    SELECT count(*) FROM saga_steps st
                    JOIN closure_dispatch_bindings b ON b.c_intent_id=st.intent_id
                    JOIN closure_evidence_bindings l USING(c_intent_id)
                    JOIN verified_evidence c ON c.evidence_id=l.evidence_id
                    WHERE b.order_id=? AND st.operation='CLOSURE' AND retry_branch='SUCCESS'
                      AND retry_in_flight IS NULL AND retry_waiter IS NULL AND attempt_count=1
                      AND retry_reason='FINAL_OUTCOME' AND next_query_at IS NULL AND next_attempt_at IS NULL
                      AND c.status=? AND l.resource_version=? AND c.payment_attempt_id=b.attempt_id
                      AND c.command_payload_hash=b.original_payload_hash AND c.evidence_hash IS NOT NULL
                      AND (c.status='NO_EFFECT' OR EXISTS (
                        SELECT FROM verified_evidence o WHERE o.order_id=b.order_id AND o.intent_id=b.o_intent_id
                          AND o.command_id=b.o_command_id AND o.command_payload_hash=b.original_payload_hash
                          AND o.payment_attempt_id=b.attempt_id AND o.closure_id IS NULL AND o.status='SUCCEEDED'
                          AND o.evidence_version='1' AND o.evidence_hash IS NOT NULL AND o.payload->>'paymentId'=c.closure_effect_id))
                    """,Integer.class,order,env.get("CAPTURE_CLOSURE_FIXTURE"),found ? "2" : "1")==1);
            } catch (AssertionError failure) {
                reportArrival(db,payment,order,"failed");
                throw failure;
            }
            await("owner delivery receipts", () -> payment.queryForObject("""
                    SELECT count(*) FROM payment_evidence_delivery
                    WHERE state='DELIVERED' AND claim_token IS NULL AND lease_until IS NULL
                    """, Integer.class)==(found ? 2 : 1));
            assertThat(count(payment,"payment_evidence_delivery")).isEqualTo(found ? 2 : 1);
            assertThat(count(db,"closure_evidence_bindings")).isOne();
            assertThat(count(db,"payment_attempts")).isOne();
            assertThat(count(db,"closure_dispatch_sends")).isOne();
            assertThat(debits(payment)).isEqualTo(found ? 1 : 0);
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM closure_gate_bindings b JOIN gate_invocations g USING(invocation_id)
                      WHERE g.decision='ACCEPTED' AND g.generation=2
                    """, Integer.class)).isOne();
            assertPending(db,order);
            if (found) {
                assertThat(captureProofs(db,order)).containsExactly("SUCCEEDED:1","EFFECT_FOUND:2");
                assertThat(db.queryForObject("SELECT retry_phase IS NULL FROM saga_steps WHERE operation='CLOSURE'",
                        Boolean.class)).isTrue();
                assertSingleEffect(db,payment,order,capture);
                reportArrival(db,payment,order,"final");
            }
            System.out.printf("forward45 closure51 verified=%d delivery=%d attempts=1 debit=%d outbox=0%n",
                    count(db,"closure_evidence_bindings"), count(payment,"payment_evidence_delivery"),debits(payment));
        }

        private static List<String> captureProofs(JdbcTemplate db, String order) {
            return db.queryForList("""
                    SELECT status || ':' || evidence_version FROM verified_evidence
                    WHERE order_id=? AND operation='CAPTURE' AND source_service='payment-service'
                    ORDER BY evidence_version
                    """,String.class,order);
        }

        private static void assertSingleEffect(JdbcTemplate db, JdbcTemplate payment, String order, SagaStep capture) {
            assertPending(db,order);
            assertThat(count(db,"payment_attempts")).isOne();
            assertThat(count(payment,"payment_attempts")).isOne();
            assertThat(count(payment,"payment_closure_decisions")).isOne();
            assertThat(count(payment,"closure_tombstones")).isZero();
            assertThat(debits(payment)).isOne();
            assertThat(payment.queryForObject("SELECT balance FROM mock_accounts",BigDecimal.class))
                    .isEqualByComparingTo("300");
            assertThat(count(db,"closure_dispatch_sends")).isOne();
            assertThat(db.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                    Integer.class,capture.stepId())).isOne();
        }

        private void reportArrival(JdbcTemplate db, JdbcTemplate payment, String order, String phase) {
            System.out.printf("forward45 arrival=%s phase=%s proofs=%s bindings=%d receipts=%s retry=%s debit=%d outbox=%d%n",
                    env.get("FIRST_CAPTURE_PROOF"), phase, captureProofs(db,order),
                    count(db,"closure_evidence_bindings"), payment.queryForList("""
                        SELECT CASE WHEN journal_id IS NULL THEN 'C' ELSE 'O' END AS proof,state
                        FROM payment_evidence_delivery ORDER BY proof
                        """), db.queryForList("""
                        SELECT retry_reason,retry_phase,retry_revision,attempt_count,query_count,
                          retry_waiter IS NOT NULL AS waiter,retry_in_flight IS NOT NULL AS in_flight,
                          (next_attempt_at IS NOT NULL OR next_query_at IS NOT NULL) AS due
                        FROM saga_steps WHERE operation='CLOSURE'
                        """),debits(payment),count(db,"outbox_events"));
        }

        private static List<String> snapshot(JdbcTemplate db, String... tables) {
            // One read-only transaction per pinned database. No cross-database atomicity implied.
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
            tx.setReadOnly(true);
            tx.setIsolationLevel(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
            return tx.execute(status -> {
                var rows = new ArrayList<String>();
                for (String table : tables) {
                    rows.add(table);
                    rows.addAll(db.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1", String.class));
                }
                return rows;
            });
        }

        private ConfigurableApplicationContext startDispatcher(
                URI inventoryOrigin, URI paymentOrigin, int port) {
            return SpringApplication.run(OrderServiceApplication.class, dispatcherArgs(inventoryOrigin, paymentOrigin, port));
        }

        private String[] dispatcherArgs(URI inventoryOrigin, URI paymentOrigin, int port) {
            return new String[]{
                    "--server.port=" + port,
                    "--order.forward-runner.enabled=true",
                    "--order.forward-runner.inventory-origin=" + inventoryOrigin,
                    "--order.forward-runner.payment-origin=" + paymentOrigin,
                    "--order.forward-runner.http-timeout=5s",
                    "--order.forward-dispatcher.enabled=true",
                    "--order.forward-dispatcher.interval=" + demoInterval(env),
                    "--order.forward-dispatcher.lease=180s",
                    "--order.forward-dispatcher.drain=15s",
                    "--order.forward-dispatcher.capacity=2",
                    "--order.evidence.proof.inventory.base-url=" + inventoryOrigin,
                    "--order.evidence.proof.payment.base-url=" + paymentOrigin};
        }

        private URI startServer(URI inventory, URI payment, int port) throws Exception {
            String epoch = port == 0 ? "first" : "replacement";
            if (port == 0) {
                try (var socket = new ServerSocket(0)) {
                    port = socket.getLocalPort();
                }
            }
            var dir = Files.createDirectory(artifacts.resolve(epoch));
            var builder = new ProcessBuilder(java(), "-XX:TieredStopAtLevel=1",
                    "-Djavax.net.ssl.trustStore=" + env.get("FIXTURE_TRUSTSTORE"),
                    "-Djavax.net.ssl.trustStorePassword=" + env.get("SERVER_SSL_KEYSTOREPASSWORD"),
                    "-Dloader.path=" + env.get("FIXTURE_LOADER_PATH"),
                    "-Dloader.main=" + ForwardFaultServer.class.getName(), "-cp", env.get("ORDER_FIXTURE_JAR"),
                    "org.springframework.boot.loader.launch.PropertiesLauncher");
            builder.command().addAll(List.of(dispatcherArgs(inventory, payment, port)));
            var allowed = new java.util.HashMap<String, String>();
            COMMON_ENV.forEach(k -> allowed.put(k, env.get(k)));
            for (String key : List.of("ORDER_PIN", "SPRING_DATASOURCE_URL", "ORDER_INTERNAL_INVENTORY_TOKEN",
                    "ORDER_INTERNAL_PAYMENT_TOKEN", "ORDER_FORWARD_RUNNER_INVENTORY_TOKEN",
                    "ORDER_FORWARD_RUNNER_PAYMENT_TOKEN", "ORDER_EVIDENCE_PROOF_INVENTORY_BEARER_TOKEN",
                    "ORDER_EVIDENCE_PROOF_PAYMENT_BEARER_TOKEN")) allowed.put(key, env.get(key));
            if (epoch.equals("replacement")) allowed.put("REPLAY_ID", Files.readString(artifacts.resolve("first/id")));
            isolate(builder, dir, allowed);
            server = builder.redirectErrorStream(true).redirectOutput(dir.resolve("server.log").toFile()).start();
            await("Order dispatcher ready", () -> !server.isAlive() || Files.exists(dir.resolve("ready")));
            assertThat(server.isAlive()).isTrue();
            System.out.printf("forward45 Order %s pid=%d%n", epoch, server.pid());
            return origin(port);
        }

        private void crashAndRecover(JdbcTemplate db, JdbcTemplate inventory, URI inv, URI pay,
                URI order, String id, SagaPersistenceRepository.Claim claim) throws Exception {
            var first = artifacts.resolve("first");
            await("unflushed COMMIT receipt", () -> Files.exists(first.resolve("held")));
            assertPending(db, id);
            assertThat(count(db, "verified_evidence")).isEqualTo(3);
            String[] immutable = {"saga_attempts", "verified_evidence", "gate_invocations", "saga_intents"};
            var before = snapshot(db, immutable);
            var lease = java.sql.Timestamp.from(claim.leaseUntil());
            long pid = server.pid();
            server.destroyForcibly();
            assertThat(server.waitFor(10, TimeUnit.SECONDS)).isTrue();
            await("uncertain POST", () -> inventory.queryForObject("""
                    SELECT count(*) FROM inventory_evidence_delivery
                    WHERE next_action='GET' AND last_failure_code='POST_UNCERTAIN'
                    """, Integer.class) == 1);
            startServer(inv, pay, order.getPort());
            assertThat(server.pid()).isNotEqualTo(pid);
            var received = java.sql.Timestamp.from(java.time.Instant.parse(Files.readString(first.resolve("receipt"))));
            await("original receipt recovered", () -> inventory.queryForObject("""
                    SELECT count(*) FROM inventory_evidence_delivery
                    WHERE state='DELIVERED' AND receipt_received_at=?
                      AND confirmation_source='POST' AND receipt_disposition='DUPLICATE' AND attempt_count>=3
                    """, Integer.class, received) == 1);
            var replacement = artifacts.resolve("replacement");
            for (String file : List.of("receipt", "fingerprint")) {
                assertThat(Files.mismatch(first.resolve(file), replacement.resolve(file)))
                        .as("exact COMMIT Evidence replay").isEqualTo(-1);
            }
            System.out.println("forward45 POST DUPLICATE same receivedAt and wire fingerprint="
                    + Files.readString(first.resolve("fingerprint")));
            Thread.sleep(DISPATCH_INTERVAL.plusSeconds(1).toMillis());
            assertPending(db, id);
            assertThat(db.queryForObject("""
                    SELECT generation=1 AND claim_token=? AND lease_until=? AND lease_until>clock_timestamp() FROM sagas
                    """, Boolean.class, claim.token(), lease)).isTrue();
            long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
            while (System.nanoTime() < deadline && db.queryForObject(
                    "SELECT clock_timestamp() < ?", Boolean.class, lease)) Thread.sleep(200);
            assertThat(before.equals(snapshot(db, immutable))).as("SEND, Evidence and Gate unchanged").isTrue();
            assertThat(owners.stream().allMatch(Process::isAlive)).isTrue();
            System.out.println("forward45 lost COMMIT receipt recovered, live generation fenced, original SEND preserved");
        }

        private void replayCommitEvidence(ObjectMapper json, URI orderOrigin, JsonNode envelope) throws Exception {
            var replay = send(HttpRequest.newBuilder(orderOrigin.resolve("/internal/v1/saga/evidence"))
                    .timeout(HTTP).header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + env.get("ORDER_INTERNAL_INVENTORY_TOKEN"))
                    .header("X-Correlation-Id", trace)
                    .header("X-Command-Id", envelope.path("commandId").asText())
                    .header("Idempotency-Key", "evidence:inventory-service:COMMIT:"
                            + envelope.path("evidenceId").asText() + ":v1")
                    .POST(HttpRequest.BodyPublishers.ofString(envelope.toString())).build());
            assertThat(replay.statusCode()).isEqualTo(202);
            assertThat(json.readTree(replay.body()).path("disposition").asText()).isEqualTo("DUPLICATE");
            System.out.println("forward45 duplicate COMMIT Evidence returned 202 DUPLICATE");
        }

        private void stopOwners() throws Exception {
            Exception failure = null;
            for (int i = owners.size() - 1; i >= 0; i--) {
                try {
                    stop(owners.get(i));
                } catch (Exception stopFailure) {
                    if (failure == null) failure = stopFailure;
                    else failure.addSuppressed(stopFailure);
                }
            }
            if (failure != null) throw failure;
        }

        private JdbcTemplate launch(String service, String database, URI origin, Map<String, String> options)
                throws Exception {
            String upper = service.toUpperCase(java.util.Locale.ROOT);
            if (autonomous) database = env.get(upper + "_DATABASE");
            String url = autonomous ? env.get(upper + "_URL") : env.get("SPRING_DATASOURCE_URL").replaceFirst("/test(?=\\?|$)", "/" + database);
            assertThat(url).contains("/" + database).doesNotContain("/test?");
            var builder = new ProcessBuilder(java(), "-XX:TieredStopAtLevel=1", "-Djavax.net.ssl.trustStore=" + env.get("FIXTURE_TRUSTSTORE"),
                    "-Djavax.net.ssl.trustStorePassword=" + env.get("SERVER_SSL_KEYSTOREPASSWORD"),
                    "-Dloader.path=" + env.get("FIXTURE_LOADER_PATH"), "-Dloader.main=" + (autonomous ? AutonomousForwardFixture.class : OwnerDriver.class).getName(),
                    "-cp", env.get(upper + "_FIXTURE_JAR"), "org.springframework.boot.loader.launch.PropertiesLauncher");
            if (env.containsKey("H08_INTERNAL")) {
                builder.command().addAll(1, List.of("-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2"));
            }
            var ownerEnv = new java.util.HashMap<String, String>();
            COMMON_ENV.forEach(key -> ownerEnv.put(key, env.get(key)));
            ownerEnv.putAll(options);
            if (closure && service.equals("payment")) ownerEnv.put("PAYMENT_CAPTURE_CLOSURE_ENABLED","true");
            ownerEnv.put("SPRING_DATASOURCE_URL", url);
            ownerEnv.put("SERVER_PORT", Integer.toString(origin.getPort()));
            ownerEnv.put("FIXTURE_SERVICE", service);
            ownerEnv.put("FIXTURE_DATABASE", database);
            ownerEnv.put(upper + "_INTERNAL_ORDER_TOKEN", env.get(upper + "_INTERNAL_ORDER_TOKEN"));
            ownerEnv.put("ORDER_INTERNAL_" + upper + "_TOKEN", env.get("ORDER_INTERNAL_" + upper + "_TOKEN"));
            ownerEnv.put(upper + "_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED", "true");
            ownerEnv.put(upper + "_EVIDENCE_DELIVERY_FIXTURE_SENDER_ENABLED", "true");
            ownerEnv.put(upper + "_EVIDENCE_DELIVERY_ORDER_ORIGIN", options.get(upper + "_ORDER_GATE_ORIGIN"));
            if (autonomous) {
                boolean inventory = service.equals("inventory");
                ownerEnv.put("SPRING_DATASOURCE_USERNAME", env.get(upper + "_LOGIN"));
                ownerEnv.put("SPRING_DATASOURCE_PASSWORD", env.get(upper + "_PASSWORD"));
                ownerEnv.put("SPRING_FLYWAY_ENABLED", "false");
                ownerEnv.put("SPRING_SQL_INIT_MODE", "never");
                ownerEnv.put("SPRING_PROFILES_ACTIVE", inventory ? "inventory-evidence-autonomous-it" : "payment-evidence-it");
                ownerEnv.put(upper + "_EVIDENCE_DELIVERY_ORDER_ORIGIN",
                        options.get(upper + "_ORDER_GATE_ORIGIN").replace("localhost", "127.0.0.1"));
                ownerEnv.put(upper + "_EVIDENCE_DELIVERY_SSL_BUNDLE", "evidence");
                ownerEnv.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_LOCATION",
                        Path.of(env.get("FIXTURE_TRUSTSTORE")).toUri().toString());
                ownerEnv.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_PASSWORD", env.get("SERVER_SSL_KEYSTOREPASSWORD"));
                ownerEnv.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_TYPE", "PKCS12");
                ownerEnv.put(inventory ? "INVENTORY_EVIDENCE_DELIVERY_AUTONOMOUS_ENABLED"
                        : "PAYMENT_EVIDENCE_DELIVERY_SCHEDULER_ENABLED", "true");
            }
            if (found && unavailableSender != null && service.equals("payment")) {
                ownerEnv.put("PAYMENT_EVIDENCE_DELIVERY_ORDER_ORIGIN",
                        "https://127.0.0.1:" + unavailableSender.getLocalPort());
            }
            var epoch = found && service.equals("payment") && unavailableSender == null ? "payment-restored" : service;
            var directory = Files.createDirectory(artifacts.resolve(epoch));
            isolate(builder, directory, ownerEnv);
            var process = builder.redirectErrorStream(true).redirectOutput(artifacts.resolve(epoch + ".log").toFile()).start();
            owners.add(process);
            if (autonomous) {
                var manifest = new java.io.DataOutputStream(process.getOutputStream());
                manifest.writeUTF(env.get(upper + "_PIN"));
                manifest.flush();
            }
            ownerByService.put(service, process);
            var probe = HttpRequest.newBuilder(origin.resolve("/actuator/health")).timeout(Duration.ofSeconds(1)).GET().build();
            long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
            while (process.isAlive() && System.nanoTime() < deadline) {
                try {
                    if (send(probe).statusCode() == 200 && Files.isRegularFile(directory.resolve("datasource-verified"))) {
                        System.out.printf("forward45 %s HTTPS readiness=200 isolated datasource verified%n", service);
                        var source = new DriverManagerDataSource(url, ownerEnv.get("SPRING_DATASOURCE_USERNAME"),
                                ownerEnv.get("SPRING_DATASOURCE_PASSWORD"));
                        if (autonomous) AutonomousForwardFixture.verify(source, env.get(upper + "_PIN"));
                        return new JdbcTemplate(source);
                    }
                } catch (IOException starting) {
                    // Wait for HTTPS to bind after Flyway.
                }
                Thread.sleep(150);
            }
            throw new AssertionError(service + " failed readiness");
        }

        // H08 stays inside the driver. Never export a session, CSRF token or database credentials.
        private HttpClient ownerBrowser;
        private HttpClient foreignBrowser;
        private String createKey;
        private String createPayload;
        private String ownerCsrf;
        private JsonNode accepted;

        private HttpClient login(URI origin, ObjectMapper json, String user, String password) throws Exception {
            var browser = HttpClient.newBuilder().sslContext(http.sslContext()).connectTimeout(HTTP)
                    .cookieHandler(new CookieManager()).build();
            var login = browser.send(publicPost(origin, "/api/v1/auth/login", csrf(browser, origin, json))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                            Map.of("username", user, "password", password)))).build(), HttpResponse.BodyHandlers.discarding());
            assertThat(login.statusCode()).isEqualTo(204);
            return browser;
        }

        private JsonNode request(HttpClient client, URI origin, ObjectMapper json, String path, String payload,
                String csrf, int status, String error) throws Exception {
            var builder = HttpRequest.newBuilder(origin.resolve("/api/v1/orders" + path)).timeout(HTTP)
                    .header("X-Correlation-Id", trace).header("Accept", "application/json");
            if (payload != null) {
                builder.header("Origin", origin.toString()).header("Content-Type", "application/json")
                        .header("Idempotency-Key", createKey).POST(HttpRequest.BodyPublishers.ofString(payload));
                if (csrf != null) builder.header("X-CSRF-TOKEN", csrf);
            }
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("orders %s %s", path, error).isEqualTo(status);
            var result = json.readTree(response.body());
            if (error != null) assertThat(result.path("error").path("code").asText()).isEqualTo(error);
            return result;
        }

        // Send only disposable login credentials over stdin. No DB, Gate or session secrets in Node.
        private void startCheckoutBrowser(
                URI origin, ObjectMapper json, String password) throws Exception {

            if (checkout != null) {
                throw new IllegalStateException("Checkout browser already started");
            }

            var launcher = new ProcessBuilder(env.get("CHECKOUT_NODE"), env.get("CHECKOUT_SCRIPT"));

            if ("true".equals(env.get("DEMO_INTERACTIVE"))) {
                launcher.command().add("--interactive");
            }
            isolate(launcher, artifacts, Map.of("HOME", artifacts.toString(), "PATH", "/usr/bin:/bin",
                    "ORDER_UPSTREAM", origin.toString()));
            checkout = launcher.redirectError(artifacts.resolve("checkout.log").toFile()).start();
            if ("true".equals(env.get("DEMO_BALANCE"))) {
                writeDemoLine(json, Map.of("username", OWNER, "password", password));
                return;
            }
            try (var input = checkout.getOutputStream()) {
                json.writeValue(input, Map.of("username", OWNER, "password", password));
            }
        }

        private void writeDemoLine(ObjectMapper json, Object value) throws Exception {
            var input = checkout.getOutputStream();
            var line = json.writer().without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(value);
            input.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            input.flush();
        }

        // Only the isolated Node observer writes this pipe. No principal or SQL from Chromium.
        private java.io.BufferedReader demoPipe(ObjectMapper json, JdbcTemplate payment,
                InteractivePaymentSession demo) throws Exception {
            var raw = checkout.inputReader(StandardCharsets.UTF_8);
            if (!"true".equals(env.get("DEMO_BALANCE"))) return raw;
            var reader = new java.io.PipedReader(65536);
            var writer = new java.io.PipedWriter(reader);
            var worker = new Thread(() -> {
                try (raw; writer) {
                    String line;
                    while ((line = raw.readLine()) != null) {
                        if (!line.equals("BALANCE_VERIFIED_OWNER")) {
                            writer.write(line + "\n");
                            writer.flush();
                            continue;
                        }
                        var value = DemoBalanceReader.read(true, payment, demo,
                                () -> checkout.isAlive() && OWNER.equals(demo.principalId()));
                        writeDemoLine(json, value.map(b -> Map.of(
                                "amount", b.amount().toPlainString(), "currency", b.currency()))
                                .orElseGet(Map::of));
                    }
                } catch (Exception unavailable) {
                    System.out.println("forward45 D01 demo observer pipe closed");
                }
            }, "demo-balance-pipe");
            worker.setDaemon(true);
            worker.start();
            return new java.io.BufferedReader(reader);
        }

        private void browserCreate(
                URI origin, ObjectMapper json, String password) throws Exception {

            startCheckoutBrowser(origin, json, password);

            try (var output = checkout.inputReader()) {
                var line = output.readLine();
                assertThat(line).as("browser admission, see checkout.log").isNotNull();
                var submission = json.readTree(line);
                trace = submission.path("trace").asText();
                createKey = submission.path("key").asText();
                assertThat(json.readTree(submission.path("payload").asText())).isEqualTo(json.readTree(createPayload));
                accepted = submission.path("admission");
            }
        }

        private String initializeInteractiveOwner(
                URI origin, JdbcTemplate db,
                ObjectMapper json, PasswordEncoder encoder) throws Exception {
            String password = token();
            db.update("""
                    INSERT INTO users(principal_id,username,password_hash,status,roles,display_name)
                    VALUES (?, ?, ?, 'ACTIVE', ARRAY['CUSTOMER'], 'Fixture')
                    """, OWNER, OWNER, encoder.encode(password));
            db.update("""
                    INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                    VALUES ('STORE-001','SKU-001','Fixture',100,'VND',true)
                    """);
            ownerBrowser = login(origin, json, OWNER, password);
            ownerCsrf = csrf(ownerBrowser, origin, json);
            return password;
        }

        private String create(URI origin, JdbcTemplate db, ObjectMapper json, PasswordEncoder encoder) throws Exception {
            String password = initializeInteractiveOwner(origin, db, json, encoder);
            createKey = "create-" + UUID.randomUUID();
            createPayload = """
                    {"storeId":"STORE-001","items":[{"sku":"SKU-001","quantity":2}],
                     "paymentMethod":"MOCK_BALANCE","paymentConsent":true}
                    """;
            if (autonomous && !fault) {
                String other = token();
                db.update("""
                        INSERT INTO users(principal_id,username,password_hash,status,roles)
                        VALUES ('hp1-other','hp1-other',?,'ACTIVE',ARRAY['CUSTOMER'])
                        """, encoder.encode(other));
                foreignBrowser = login(origin, json, "hp1-other", other);
                request(http, origin, json, "", createPayload, null, 401, "UNAUTHENTICATED");
                request(ownerBrowser, origin, json, "", createPayload, null, 403, "FORBIDDEN");
                var missing = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(createPayload);
                missing.remove("paymentConsent");
                for (var invalid : List.of(missing.toString(), createPayload.replace("true", "false"),
                        createPayload.replace("quantity\":2", "quantity\":0"))) {
                    request(ownerBrowser, origin, json, "", invalid, ownerCsrf, 400, "VALIDATION_ERROR");
                }
                for (String table : List.of("orders", "sagas", "order_idempotency", "saga_intents", "outbox_events")) {
                    assertThat(count(db, table)).isZero();
                }
                System.out.println("forward45 anonymous=401 csrf-missing=403 consent-missing/false/invalid=400");
            }
            if (env.containsKey("CHECKOUT_SCRIPT")) {
                assertThat(db.update("UPDATE users SET display_name='Fixture' WHERE principal_id=?", OWNER)).isOne();
                browserCreate(origin, json, password);
            } else {
                accepted = request(ownerBrowser, origin, json, "", createPayload, ownerCsrf, 202, null);
            }
            String id = accepted.path("orderId").asText();
            assertThat(accepted.path("status").asText()).isEqualTo("PENDING");
            assertThat(accepted.path("correlationId").asText()).isEqualTo(trace);
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM orders o JOIN order_idempotency i USING(order_id,owner_principal_id)
                    JOIN sagas s USING(order_id)
                    WHERE o.order_id=? AND o.owner_principal_id=? AND o.consent_status='VERIFIED'
                      AND o.correlation_id=? AND o.status='PENDING' AND i.idempotency_key=?
                      AND i.response_code=202 AND i.response_payload=?::jsonb AND i.completed_at IS NOT NULL
                    """, Integer.class, id, OWNER, trace, createKey, accepted.toString())).isOne();
            if (autonomous && !fault) {
                assertThat(readOrder(origin, json, id).path("status").asText()).isEqualTo("PENDING");
                System.out.printf("forward45 admission order=%s trace=%s GET=PENDING%n", id, trace);
            }
            System.out.println("forward45 Order HTTPS CSRF=200 login=204 Create=202");
            return id;
        }

        private int receiveInteractiveOrder(
                java.io.BufferedReader output,
                JdbcTemplate db,
                ObjectMapper json) throws Exception {

            String line = output.readLine();

            assertThat(line)
                    .as("Interactive browser admission")
                    .isNotNull();

            var submission = json.readTree(line);

            var observed = submission.path("observedQuantity");

            assertThat(observed.isIntegralNumber()).isTrue();
            assertThat(observed.canConvertToInt()).isTrue();

            int expectedQuantity = observed.intValue();

            assertThat(expectedQuantity).isPositive();

            var expectedAmount =
                    InteractiveDemoOracle.expectedAmount(expectedQuantity);

            assertThat(submission.path("observedAmount").asText())
                    .isEqualTo(expectedAmount.toPlainString());

            assertThat(submission.path("status").isIntegralNumber()).isTrue();
            assertThat(submission.path("status").asInt()).isEqualTo(202);

            trace = submission.path("trace").asText();
            createKey = submission.path("key").asText();

            assertThat(trace).matches(
                    "[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

            assertThat(!createKey.isBlank() && createKey.length() <= 512)
                    .as("Valid checkout identity").isTrue();

            createPayload = submission.path("payload").asText();

            var expectedPayload = json.readTree("""
                    {"storeId":"STORE-001",
                     "items":[{"sku":"SKU-001","quantity":%d}],
                     "paymentMethod":"MOCK_BALANCE",
                     "paymentConsent":true}
                    """.formatted(expectedQuantity));

            assertThat(json.readTree(createPayload))
                    .isEqualTo(expectedPayload);

            accepted = submission.path("admission");

            String id = accepted.path("orderId").asText();

            assertThat(id).matches(
                    "ORD-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");

            assertThat(accepted.path("status").asText())
                    .isEqualTo("PENDING");

            assertThat(accepted.path("correlationId").asText())
                    .isEqualTo(trace);

            assertThat(db.queryForObject("""
                    SELECT count(*)
                    FROM orders o
                    JOIN order_idempotency i
                      USING(order_id,owner_principal_id)
                    JOIN sagas s USING(order_id)
                    WHERE o.order_id=?
                      AND o.owner_principal_id=?
                      AND o.consent_status='VERIFIED'
                      AND o.correlation_id=?
                      AND i.idempotency_key=?
                      AND i.response_code=202
                      AND i.response_payload=?::jsonb
                      AND i.completed_at IS NOT NULL
                    """, Integer.class, id, OWNER, trace,
                    createKey, accepted.toString())).isOne();

            System.out.printf(
                    "forward45 D01 UI CREATE order=%s quantity=%d trace=%s%n",
                    id, expectedQuantity, trace);

            return expectedQuantity;
        }

        private void runInteractiveThreeOrders(
                URI orderOrigin,
                URI inventoryOrigin,
                URI paymentOrigin,
                JdbcTemplate db,
                JdbcTemplate inventory,
                SagaRepository sagas,
                ObjectMapper json,
                PasswordEncoder encoder) throws Exception {

            var demo = InteractivePaymentSession.fresh();

            var options = new java.util.HashMap<String, String>(
                    demo.options());

            options.put("PAYMENT_ORDER_GATE_ORIGIN",
                    orderOrigin.toString());

            options.put("PAYMENT_CAPTURE_HTTP_AUTHORITY_ORIGIN",
                    orderOrigin.toString());

            options.put("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT",
                    "250");

            var payment = launch(
                    "payment", "forward_payment",
                    paymentOrigin, options);

            assertThat(count(payment, "payment_demo_sessions")).isOne();
            assertThat(count(payment, "payment_demo_capture_admissions")).isZero();
            assertThat(debits(payment)).isZero();

            assertThat(payment.queryForObject(
                    "SELECT balance FROM mock_accounts",
                    BigDecimal.class)).isEqualByComparingTo("1000.00");

            String password = initializeInteractiveOwner(
                    orderOrigin, db, json, encoder);

            startCheckoutBrowser(orderOrigin, json, password);

            var browserOutput = demoPipe(json, payment, demo);

            var confirmed = new ArrayList<
                    InteractiveDemoOracle.ConfirmedOrder>();

            var traces = new java.util.HashSet<String>();
            var keys = new java.util.HashSet<String>();

            System.out.println("forward45 D01 DISPATCH_SECONDS=" + demoInterval(env).toSeconds());
            System.out.println(
                    "forward45 D01 MULTI START balance=1000.00 stock=10 cap=3");

            for (int round = 1; round <= demo.maxAttempts(); round++) {

                int n = confirmed.size() + 1;

                int quantity = receiveInteractiveOrder(
                        browserOutput, db, json);

                String id = accepted.path("orderId").asText();

                assertThat(id).isNotBlank();

                assertThat(traces.add(trace)).isTrue();
                assertThat(keys.add(createKey)).isTrue();

                long deadline = System.nanoTime()
                        + Duration.ofSeconds(180).toNanos();

                JsonNode terminal;

                while (true) {
                    terminal = readOrder(
                            orderOrigin, json, id, quantity);

                    String status = terminal.path("status").asText();

                    if ("CONFIRMED".equals(status)) break;

                    assertThat(status).isEqualTo("PENDING");

                    if (System.nanoTime() >= deadline) {
                        throw new AssertionError(
                                "D01 confirmation timeout order=" + id);
                    }

                    Thread.sleep(500);
                }

                var reserve = step(sagas, id, "RESERVE");
                var capture = step(sagas, id, "CAPTURE");
                var commit = step(sagas, id, "COMMIT");

                for (var currentStep : List.of(reserve, capture, commit)) {
                    observed(db, currentStep, 1L);
                    assertThat(gateCount(db, currentStep)).isOne();
                }

                evidence(json, db, inventory,
                        orderOrigin, inventoryOrigin,
                        reserve, "inventory", "RESERVED");

                evidence(json, db, payment,
                        orderOrigin, paymentOrigin,
                        capture, "payment", "SUCCEEDED");

                evidence(json, db, inventory,
                        orderOrigin, inventoryOrigin,
                        commit, "inventory", "COMMITTED");

                verifyEvent(db, json, id);

                var amount = InteractiveDemoOracle.expectedAmount(quantity);

                int debitCount = payment.queryForObject("""
                        SELECT count(*)
                        FROM payment_ledger l
                        JOIN payment_demo_capture_admissions a
                          ON a.attempt_id=l.attempt_id
                         AND a.obligation_id=l.obligation_id
                        WHERE a.order_id=?
                          AND a.session_id=?
                          AND a.principal_id=?
                          AND a.command_id=?
                          AND l.direction='DEBIT'
                          AND l.account_id='ACCT-1'
                          AND l.amount=?
                          AND l.currency='VND'
                          AND l.status='POSTED'
                        """, Integer.class,
                        id, demo.sessionId(), OWNER,
                        capture.commandId(), amount);

                int commitCount = inventory.queryForObject("""
                        SELECT count(*)
                        FROM inventory_journal_proof_history
                        WHERE command_id=?
                          AND operation='COMMIT'
                        """, Integer.class, commit.commandId());

                int outboxes = db.queryForObject("""
                        SELECT count(*) FROM outbox_events
                        WHERE order_id=?
                          AND correlation_id=?
                          AND event_type='OrderConfirmed'
                        """, Integer.class, id, trace);

                confirmed.add(new InteractiveDemoOracle.ConfirmedOrder(
                        id, quantity,
                        new BigDecimal(terminal.path("totalAmount").asText()),
                        debitCount, commitCount, outboxes));

                var balance = payment.queryForObject(
                        "SELECT balance FROM mock_accounts WHERE account_id='ACCT-1'",
                        BigDecimal.class);

                var stock = inventory.queryForMap("""
                        SELECT on_hand_quantity,
                               reserved_quantity,
                               sold_quantity
                        FROM inventory
                        WHERE sku='SKU-001'
                          AND store_id='STORE-001'
                        """);

                var snapshot = new InteractiveDemoOracle.Snapshot(
                        balance,
                        ((Number) stock.get("on_hand_quantity")).intValue(),
                        ((Number) stock.get("reserved_quantity")).intValue(),
                        ((Number) stock.get("sold_quantity")).intValue());

                InteractiveDemoOracle.verifyConfirmed(
                        confirmed, snapshot);

                assertThat(count(db, "orders")).isEqualTo(n);
                assertThat(count(db, "sagas")).isEqualTo(n);
                assertThat(count(db, "outbox_events")).isEqualTo(n);

                assertThat(count(db, "verified_evidence"))
                        .isEqualTo(3 * n);

                assertThat(count(db, "gate_invocations"))
                        .isEqualTo(3 * n);

                assertThat(count(payment, "payment_demo_sessions"))
                        .isOne();

                assertThat(count(payment,
                        "payment_demo_capture_admissions"))
                        .isEqualTo(n);

                assertThat(debits(payment)).isEqualTo(n);

                assertThat(count(inventory, "inventory_operations"))
                        .isEqualTo(2 * n);

                assertThat(count(inventory,
                        "inventory_evidence_delivery"))
                        .isEqualTo(2 * n);

                assertThat(count(payment,
                        "payment_evidence_delivery"))
                        .isEqualTo(n);

                assertThat(owners.stream().allMatch(Process::isAlive))
                        .isTrue();

                var replay = request(ownerBrowser, orderOrigin,
                        json, "", createPayload, ownerCsrf, 202, null);

                assertThat(replay).isEqualTo(accepted);

                assertThat(debits(payment)).isEqualTo(n);

                assertThat(count(db, "outbox_events")).isEqualTo(n);

                assertThat(count(payment,
                        "payment_demo_capture_admissions"))
                        .isEqualTo(n);

                if ("true".equals(env.get("DEMO_UNIFIED"))) {
                    String eventId = db.queryForObject("""
                            SELECT event_id::text FROM outbox_events
                            WHERE order_id=? AND correlation_id=? AND event_type='OrderConfirmed'
                            """, String.class, id, trace);
                    var report = Map.ofEntries(
                            Map.entry("round", n), Map.entry("orderId", id),
                            Map.entry("trace", trace), Map.entry("eventId", eventId),
                            Map.entry("quantity", quantity), Map.entry("balance", balance.toPlainString()),
                            Map.entry("debits", debits(payment)), Map.entry("outbox", count(db,"outbox_events")),
                            Map.entry("sold", snapshot.sold()), Map.entry("reserved", stock.get("reserved_quantity")),
                            Map.entry("onHand", stock.get("on_hand_quantity")));
                    var draft = artifacts.resolve("panel-" + n + ".tmp");
                    Files.writeString(draft, json.writeValueAsString(report));
                    Files.move(draft, artifacts.resolve("panel-" + n + ".json"),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }

                System.out.printf(
                        "forward45 D01 MULTI PASS round=%d order=%s "
                        + "quantity=%d balance=%s sold=%d "
                        + "debits=%d admissions=%d outbox=%d%n",
                        n, id, quantity, balance.toPlainString(),
                        snapshot.sold(), n, n, n);
            }

            assertThat(confirmed).hasSize(demo.maxAttempts());

            assertThat(checkout.waitFor(env.containsKey("DEMO_UNIFIED") ? 3600 : 40, TimeUnit.SECONDS))
                    .as("Interactive browser terminal").isTrue();

            assertThat(checkout.exitValue()).isZero();

            System.out.printf(
                    "forward45 D01 UI SESSION PASS orders=%d%n",
                    confirmed.size());
        }

        private String createInteractiveOrder(
                URI origin, JdbcTemplate db,
                ObjectMapper json, int quantity) throws Exception {

            if (quantity <= 0) {
                throw new IllegalArgumentException("Invalid quantity");
            }

            trace = UUID.randomUUID().toString();
            createKey = "create-" + UUID.randomUUID();

            createPayload = """
                    {"storeId":"STORE-001","items":[{"sku":"SKU-001","quantity":%d}],
                     "paymentMethod":"MOCK_BALANCE","paymentConsent":true}
                    """.formatted(quantity);

            accepted = request(ownerBrowser, origin, json, "",
                    createPayload, ownerCsrf, 202, null);

            String id = accepted.path("orderId").asText();

            assertThat(id).isNotBlank();
            assertThat(accepted.path("status").asText())
                    .isEqualTo("PENDING");
            assertThat(accepted.path("correlationId").asText())
                    .isEqualTo(trace);

            assertThat(db.queryForObject("""
                    SELECT count(*)
                    FROM orders o
                    JOIN order_idempotency i
                      USING(order_id,owner_principal_id)
                    JOIN sagas s USING(order_id)
                    WHERE o.order_id=?
                      AND o.owner_principal_id=?
                      AND o.consent_status='VERIFIED'
                      AND o.correlation_id=?
                      AND i.idempotency_key=?
                      AND i.response_code=202
                      AND i.response_payload=?::jsonb
                      AND i.completed_at IS NOT NULL
                    """, Integer.class, id, OWNER, trace,
                    createKey, accepted.toString())).isOne();

            System.out.printf(
                    "forward45 D01 CREATE order=%s quantity=%d trace=%s%n",
                    id, quantity, trace);

            return id;
        }

        private JsonNode readOrder(URI origin, ObjectMapper json, String id) throws Exception {
            return readOrder(origin, json, id, 2);
        }

        private JsonNode readOrder(
                URI origin, ObjectMapper json,
                String id, int quantity) throws Exception {
            var view = request(ownerBrowser, origin, json, "/" + id, null, null, 200, null);
            for (String field : List.of("orderId", "correlationId", "createdAt", "expireAt")) {
                assertThat(view.path(field)).isEqualTo(accepted.path(field));
            }
            assertThat(view.path("storeId").asText()).isEqualTo("STORE-001");
            assertThat(view.path("items").size()).isOne();
            assertThat(view.at("/items/0/sku").asText()).isEqualTo("SKU-001");
            assertThat(view.at("/items/0/quantity").asInt())
                    .isEqualTo(quantity);

            assertThat(view.path("totalAmount").asText())
                    .isEqualTo(new BigDecimal("100.00")
                            .multiply(BigDecimal.valueOf(quantity))
                            .toPlainString());
            assertThat(view.path("currency").asText()).isEqualTo("VND");
            return view;
        }

        private JsonNode poll(URI origin, ObjectMapper json, String id) throws Exception {
            long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
            do {
                var view = readOrder(origin, json, id);
                if ("CONFIRMED".equals(view.path("status").asText())) return view;
                assertThat(view.path("status").asText()).isEqualTo("PENDING");
                Thread.sleep(100);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Public Order GET did not confirm");
        }

        private void verifyEvent(JdbcTemplate db, ObjectMapper json, String id) throws Exception {
            var row = db.queryForMap("""
                    SELECT e.event_id,e.aggregate_version,e.envelope::text,e.payload::text,e.payload_hash,
                           o.confirmed_at,o.expire_at,o.xmin::text AS tx
                    FROM orders o JOIN sagas s USING(order_id) JOIN outbox_events e USING(order_id)
                    WHERE o.order_id=? AND o.confirmed_at<o.expire_at AND o.confirmed_at=e.occurred_at
                      AND e.aggregate_id=o.order_id AND e.event_type='OrderConfirmed'
                      AND e.correlation_id=o.correlation_id AND o.correlation_id=?
                      AND e.exchange_name='row.events.v1' AND e.routing_key='order.confirmed.v1'
                      AND o.xmin=s.xmin AND s.xmin=e.xmin
                    """, id, trace);
            var event = json.readTree((String) row.get("envelope"));
            var payload = json.readTree((String) row.get("payload"));
            String time = ((java.sql.Timestamp) row.get("confirmed_at")).toInstant().toString();
            assertThat(payload).isEqualTo(json.valueToTree(Map.of("orderId", id, "status", "CONFIRMED",
                    "confirmedAt", time)));
            assertThat(event.path("payload")).isEqualTo(payload);
            assertThat(event.path("eventId").asText()).isEqualTo(row.get("event_id").toString());
            assertThat(event.path("schemaVersion").asInt()).isOne();
            assertThat(event.path("producer").asText()).isEqualTo("order-service");
            assertThat(event.path("eventType").asText()).isEqualTo("OrderConfirmed");
            assertThat(event.path("aggregateId").asText()).isEqualTo(id);
            assertThat(event.path("aggregateVersion").asText()).isEqualTo(row.get("aggregate_version").toString());
            assertThat(event.path("occurredAt").asText()).isEqualTo(time);
            assertThat(event.path("correlationId").asText()).isEqualTo(trace);
            assertThat(event.path("payloadHash").asText()).isEqualTo(CanonicalJson.sha256(payload))
                    .isEqualTo(row.get("payload_hash"));
            System.out.printf("forward45 event=%s hash=%s xmin=%s confirmed=%s expiry=%s%n",
                    row.get("event_id"), row.get("payload_hash"), row.get("tx"), time, row.get("expire_at"));
        }

        private String csrf(HttpClient browser, URI origin, ObjectMapper json) throws Exception {
            var reply = browser.send(HttpRequest.newBuilder(origin.resolve("/api/v1/auth/csrf")).timeout(HTTP)
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(reply.statusCode()).isEqualTo(200);
            return json.readTree(reply.body()).path("token").asText();
        }

        private HttpRequest.Builder publicPost(URI origin, String path, String csrf) {
            return HttpRequest.newBuilder(origin.resolve(path)).timeout(HTTP).header("Origin", origin.toString())
                    .header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf);
        }

        private JsonNode evidence(ObjectMapper json, JdbcTemplate db, JdbcTemplate ownerDb, URI orderOrigin, URI ownerOrigin,
                SagaStep step, String owner, String status) throws Exception {
            var business = json.readTree(step.requestPayload());
            String intent = business.path("intentId").asText();
            String upperOwner = owner.toUpperCase(java.util.Locale.ROOT);
            assertThat(owner).isIn("inventory", "payment");
            var history = ownerDb.queryForMap("""
                    SELECT p.resource_version,p.evidence_id,p.evidence_hash
                    FROM %1$s_journal_proof_history p JOIN %1$s_proof_versions v
                    USING(intent_id,command_id,resource_version,evidence_id)
                    WHERE p.intent_id=? AND p.command_id=? AND p.operation=?
                    """.formatted(owner), UUID.fromString(intent), step.commandId(), step.operation());
            var version = ((BigDecimal) history.get("resource_version")).toBigIntegerExact();
            // Fresh HP1 intent has no preceding Closure. Never manufacture a v2 cohort.
            assertThat(ownerDb.queryForObject("SELECT count(*) FROM " + owner
                    + "_proof_versions WHERE intent_id=?", Integer.class, UUID.fromString(intent))).isOne();
            assertThat(version).isEqualTo(java.math.BigInteger.ONE);
            var lookup = HttpRequest.newBuilder(ownerOrigin.resolve("/internal/v1/journal-proofs/" + intent
                    + "/versions/" + version + "?operation=" + step.operation() + "&commandId=" + step.commandId()))
                    .timeout(HTTP).header("X-Correlation-Id", trace)
                    .header("Authorization", "Bearer " + env.get(upperOwner + "_INTERNAL_ORDER_TOKEN")).GET().build();
            var proof = send(lookup);
            assertThat(proof.statusCode()).isEqualTo(200);
            var body = json.readTree(proof.body());
            assertThat(body.path("resourceVersion").bigIntegerValue()).isEqualTo(version);
            assertThat(body.path("evidenceId").asText()).isEqualTo(history.get("evidence_id"));
            assertThat(body.path("evidenceHash").asText()).isEqualTo(history.get("evidence_hash"));
            assertThat(body.path("orderId").asText()).isEqualTo(business.path("orderId").asText());
            assertThat(body.path("operation").asText()).isEqualTo(step.operation());
            assertThat(body.path("status").asText()).isEqualTo(status);
            assertThat(body.path("sourceService").asText()).isEqualTo(owner + "-service");
            assertThat(body.path("intentId").asText()).isEqualTo(intent);
            assertThat(body.path("commandId").asText()).isEqualTo(step.commandId().toString());
            assertThat(body.path("commandPayloadHash").asText()).isEqualTo(CanonicalJson.sha256(business));
            assertThat(body.path("commandKey").asText()).isEqualTo(step.idempotencyKey());
            if ("CAPTURE".equals(step.operation())) {
                assertThat(body.path("attemptId")).isEqualTo(business.path("attemptId"));
                assertThat(body.path("amount")).isEqualTo(business.path("amount"));
                assertThat(body.path("currency")).isEqualTo(business.path("currency"));
            } else {
                assertThat(body.path("resourceId")).isEqualTo(business.path("reservationId"));
            }
            var sender = ownerByService.get(owner);
            if (!autonomous) {
                sender.getOutputStream().write("deliver\n".getBytes(StandardCharsets.US_ASCII));
                sender.getOutputStream().flush();
            }
            if ("true".equals(env.get("DEMO_INTERACTIVE"))) {
                String table = owner.equals("payment") ? "payment_evidence_delivery" : "inventory_evidence_delivery";
                int expectedDelivered = 1;
                String identityColumn = owner.equals("payment")
                        ? "journal_id" : "operation_id";
                long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
                int delivered;
                do {
                    assertThat(sender.isAlive()).as(owner + " sender process").isTrue();
                    delivered = ownerDb.queryForObject(
                            "SELECT count(*) FROM " + table + " d JOIN "
                            + owner + "_journal_proof_history p USING("
                            + identityColumn + ") WHERE d.state='DELIVERED'"
                            + " AND p.intent_id=? AND p.command_id=?"
                            + " AND p.operation=? AND d.correlation_id=?",
                            Integer.class, UUID.fromString(intent),
                            step.commandId(), step.operation(), trace);
                    if (delivered == expectedDelivered) break;
                    Thread.sleep(50);
                } while (System.nanoTime() < deadline);
                assertThat(delivered).as(owner + " actual sender receipts").isEqualTo(expectedDelivered);
            } else {
                String table = owner.equals("payment") ? "payment_evidence_delivery" : "inventory_evidence_delivery";
                int expectedDelivered = step.operation().equals("COMMIT") ? 2 : 1;
                long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
                int delivered;
                do {
                    assertThat(sender.isAlive()).as(owner + " sender process").isTrue();
                    delivered = ownerDb.queryForObject("SELECT count(*) FROM " + table + " WHERE state='DELIVERED'",
                            Integer.class);
                    if (delivered == expectedDelivered) break;
                    Thread.sleep(50);
                } while (System.nanoTime() < deadline);
                assertThat(delivered).as(owner + " actual sender receipts").isEqualTo(expectedDelivered);
            }
            String evidenceId = body.path("evidenceId").asText();
            var stored = send(HttpRequest.newBuilder(orderOrigin.resolve("/internal/v1/saga/evidence/" + evidenceId))
                    .timeout(HTTP).header("X-Correlation-Id", trace)
                    .header("Authorization", "Bearer " + env.get("ORDER_INTERNAL_" + upperOwner + "_TOKEN"))
                    .GET().build());
            assertThat(stored.statusCode()).isEqualTo(200);
            var envelope = ((com.fasterxml.jackson.databind.node.ObjectNode) body).deepCopy();
            envelope.remove(List.of("commandKey", "result", "closure", "tombstone"));
            assertThat(json.readTree(stored.body()).path("evidence")).isEqualTo(envelope);
            var canonical = envelope.deepCopy();
            canonical.remove("evidenceHash");
            assertThat(CanonicalJson.sha256(canonical)).isEqualTo(history.get("evidence_hash"));
            System.out.printf("forward45 %s version=%s hash=%s%n", step.operation(), version, history.get("evidence_hash"));
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM verified_evidence WHERE intent_id=? AND status=?
                    """, Integer.class, UUID.fromString(intent), status)).isOne();
            System.out.printf("forward45 %s proof=200 status=%s intent=%s command=%s evidence=%s sender=DELIVERED stored=200%n",
                    step.operation(), status, intent, step.commandId(), body.path("evidenceId").asText());
            return envelope;
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private static List<SagaStep> steps(SagaRepository sagas, String id, String operation) {
            return sagas.findSteps(sagas.findByOrderId(id).orElseThrow().sagaId()).stream()
                    .filter(step -> step.operation().equals(operation)).toList();
        }

        private static SagaStep step(SagaRepository sagas, String id, String operation) {
            var matches = steps(sagas, id, operation);
            assertThat(matches).hasSize(1);
            return matches.get(0);
        }

        private static void await(String description, java.util.function.BooleanSupplier condition)
                throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
            while (System.nanoTime() < deadline) {
                if (condition.getAsBoolean()) return;
                Thread.sleep(100);
            }
            assertThat(condition.getAsBoolean()).as(description).isTrue();
        }

        private void observed(JdbcTemplate db, SagaStep step, long generation) throws Exception {
            assertThat(step.correlationId()).isEqualTo(trace);
            try {
                await(step.operation() + " successful SEND", () -> db.queryForObject("""
                        SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND' AND outcome='OBSERVED'
                        """, Integer.class, step.stepId()) == 1);
            } catch (AssertionError failure) {
                System.out.printf("forward45 %s attempts=%s%n", step.operation(), db.queryForList(
                        "SELECT kind,outcome FROM saga_attempts WHERE step_id=?", step.stepId()));
                throw failure;
            }
            assertThat(db.queryForMap("""
                    SELECT g.decision,g.generation,i.dispatch_authorized_at<=g.decided_at AS send_before_gate,
                           a.outcome
                    FROM saga_steps st JOIN saga_intents i USING(intent_id)
                    JOIN gate_invocations g USING(intent_id) JOIN saga_attempts a USING(step_id)
                    WHERE st.step_id=? AND a.kind='SEND'
                    """, step.stepId())).containsEntry("decision", "ACCEPTED").containsEntry("generation", generation)
                    .containsEntry("send_before_gate", true).containsEntry("outcome", "OBSERVED");
            System.out.printf("forward45 %s committed SEND=1 Gate=ACCEPTED generation=%d%n",
                    step.operation(), generation);
        }

        private static int gateCount(JdbcTemplate db, SagaStep step) {
            return db.queryForObject("""
                    SELECT count(*) FROM gate_invocations g JOIN saga_steps st USING(intent_id) WHERE st.step_id=?
                    """, Integer.class, step.stepId());
        }

        private static void assertPending(JdbcTemplate db, String id) {
            assertThat(db.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, id))
                    .isEqualTo("PENDING");
            assertThat(count(db, "outbox_events")).isZero();
        }

        private static int count(JdbcTemplate db, String table) {
            return db.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        }

        private static int debits(JdbcTemplate payment) {
            return payment.queryForObject("SELECT count(*) FROM payment_ledger WHERE direction='DEBIT'", Integer.class);
        }

        private static URI origin(int port) {
            return URI.create("https://localhost:" + port);
        }
    }
}
