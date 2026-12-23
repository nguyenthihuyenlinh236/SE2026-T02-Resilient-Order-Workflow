package com.example.orderworkflow.order;

import com.example.orderworkflow.order.messaging.Hp2Publisher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/** H08 opt-in continuation. Called only after the autonomous driver exits successfully. */
final class Hp2Runtime {
    private static final String BROKER = "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173";
    private static final String ADMIN = "test-broker-admin";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;
    private final Path temp;
    private final Map<String, Object> trace = new LinkedHashMap<>();
    private final Map<String, Object> acquisitions = new LinkedHashMap<>();
    private final Map<String, String> broker = new HashMap<>();
    private final Map<String, String> app = new HashMap<>();
    private final JdbcTemplate order, inventory, payment;
    private JdbcTemplate notification;
    private JsonNode projections;

    static DockerImageName image() {
        if (!"internal-only".equals(System.getProperty("test.h08.scope"))) {
            throw new IllegalArgumentException("Explicit internal-only fixture required");
        }
        if (!Boolean.getBoolean("test.h08.localPg")) return DockerImageName.parse("postgres:16-alpine");
        String local = "hp1-pg:16";
        assertThat(DockerClientFactory.instance().client().inspectImageCmd(local).exec().getId())
                .isEqualTo("sha256:68819aa36c6794766ed88d594010f4c0ed6b3565c11072b042fdbf415a4351a8");
        return DockerImageName.parse(local).asCompatibleSubstituteFor("postgres");
    }

    private static JdbcTemplate database(Map<String, String> env, String prefix) {
        var ds = new DriverManagerDataSource(env.get(prefix + "URL"), env.get(prefix + "LOGIN"), env.get(prefix + "PASSWORD"));
        AutonomousForwardFixture.verify(ds, env.get(prefix + "PIN"));
        return new JdbcTemplate(ds);
    }

    private Hp2Runtime(Path root, Path temp, Map<String, String> env) {
        this.root = root;
        this.temp = temp;
        order = database(env, "ORDER_");
        inventory = database(env, "INVENTORY_");
        payment = database(env, "PAYMENT_");
        trace.put("acquisition", acquisitions);
    }

    static void run(Path root, Path temp, Map<String, String> env, DockerImageName image) throws Exception {
        new Hp2Runtime(root, temp, env).exercise(image);
    }

    private void exercise(DockerImageName image) throws Exception {
        trace.put("driver", JSON.readTree(temp.resolve("admission.json").toFile()));
        var timeline = new java.util.ArrayList<String>();
        trace.put("timeline", timeline);
        projections = python("projections", Map.of());
        trace.put("terminal", rows(order, "order"));
        timeline.add("terminal_commit");
        var original = business();
        String admin = secret(), publisher = secret(), consumer = secret();
        try (var rabbit = new GenericContainer<>(BROKER).withExposedPorts(5672, 15672)
                .withEnv("RABBITMQ_DEFAULT_USER", ADMIN).withEnv("RABBITMQ_DEFAULT_PASS", admin)
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(bind(5672), bind(15672)))
                .waitingFor(Wait.forHttp("/api/overview").forPort(15672).withBasicCredentials(ADMIN, admin));
             var pg = new PostgreSQLContainer<>(image).withPassword(secret()).withDatabaseName("notification_db")
                     .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(bind(5432)))) {
            rabbit.start();
            broker.put("RABBITMQ_API_URL", "http://127.0.0.1:" + port(rabbit, 15672) + "/api");
            broker.put("RABBITMQ_ADMIN_USERNAME", ADMIN);
            broker.put("RABBITMQ_ADMIN_PASSWORD", admin);
            broker.put("RABBITMQ_PUBLISHER_PASSWORD", publisher);
            broker.put("RABBITMQ_CONSUMER_PASSWORD", consumer);
            broker.put("RABBITMQ_QUEUE_MAX_LENGTH_BYTES", "4096");
            trace.put("empty", python("provision", broker));
            System.out.println("h08 topology verified");
            pg.start();
            prepare(pg);
            int amqp = port(rabbit, 5672);
            Hp2Publisher.publish(order, amqp, publisher, trace);
            timeline.add("publish");
            trace.put("routed", python("routed", broker));
            System.out.println("h08 confirmed and routed");
            app.put("NOTIFICATION_CONSUMER_PORT", Integer.toString(amqp));
            app.put("NOTIFICATION_CONSUMER_PASSWORD", consumer);
            var wire = launch("intake");
            trace.put("wire", wire);
            wire.path("timeline").forEach(item -> timeline.add(item.asText()));
            trace.put("broker", python("acked", broker));
            trace.put("intake", rows(notification, "notification"));
            timeline.add("broker_ack");
            observe("before", order, "order");
            assertThat(original.equals(business())).as("post intake").isTrue();
            System.out.println("h08 committed intake and broker ACK");
            app.remove("NOTIFICATION_CONSUMER_PASSWORD");
            trace.put("loss", launch("loss"));
            observe("failed_notification", notification, "notification");
            observe("failed", order, "order");
            assertThat(original.equals(business())).as("lost response").isTrue();
            var due = notification.queryForMap("""
                    SELECT task_id, attempt_count+1 AS sequence_no FROM notification.notification_tasks
                    WHERE status='UNKNOWN' AND claim_token IS NULL AND lease_until IS NULL
                    """);
            due.put("seq", System.nanoTime());
            acquisitions.put("retry_start", due);
            trace.put("retry", launch("retry"));
            observe("sent", notification, "notification");
            observe("recovered", order, "order");
            assertThat(original.equals(business())).as("post recovery").isTrue();
            JsonNode summary = python("verify", Map.of());
            System.out.println("h08 scoped " + summary);
        }
    }

    private static String secret() {
        return UUID.randomUUID().toString();
    }

    private static PortBinding bind(int port) {
        return new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(port));
    }

    private static int port(GenericContainer<?> container, int port) {
        var bindings = container.getContainerInfo().getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(port));
        assertThat(bindings).hasSize(1);
        assertThat(bindings[0].getHostIp()).isEqualTo("127.0.0.1");
        return container.getMappedPort(port);
    }

    private void prepare(PostgreSQLContainer<?> pg) throws Exception {
        String password = secret(), migration = secret();
        var result = pg.execInContainer("psql", "-U", pg.getUsername(), "-d", "notification_db",
                "-v", "ON_ERROR_STOP=1", "-c", """
                CREATE ROLE notification_app LOGIN PASSWORD '%s';
                CREATE ROLE notification_migrator LOGIN PASSWORD '%s';
                REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC;
                GRANT CONNECT ON DATABASE notification_db TO notification_app;
                GRANT CONNECT, CREATE ON DATABASE notification_db TO notification_migrator;
                ALTER ROLE test NOLOGIN;
                """.formatted(password, migration));
        if (result.getExitCode() != 0) throw new IllegalStateException("Notification bootstrap failed");
        String port = Integer.toString(port(pg, 5432));
        app.put("POSTGRES_HOST", "127.0.0.1");
        app.put("POSTGRES_PORT", port);
        app.put("NOTIFICATION_DB_USER", "notification_app");
        app.put("NOTIFICATION_DB_PASSWORD", password);
        app.put("NOTIFICATION_MIGRATION_USER", "notification_migrator");
        app.put("NOTIFICATION_MIGRATION_PASSWORD", migration);
        app.put("SPRING_PROFILES_ACTIVE", "test");
        notification = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + port + "/notification_db", "notification_app", password));
        assertThat(notification.queryForObject("SHOW server_version_num", Integer.class)).isBetween(160000, 169999);
    }

    private JsonNode launch(String phase) throws Exception {
        Path target = root.resolve("notification-service/target");
        Path jar;
        try (var files = Files.newDirectoryStream(target, "*-SNAPSHOT.jar")) {
            var iterator = files.iterator();
            jar = iterator.next();
            assertThat(iterator.hasNext()).isFalse();
        }
        Path dir = Files.createDirectory(temp.resolve(phase));
        Path loader = Files.createDirectories(dir.resolve("loader/h08"));
        Files.copy(target.resolve("test-classes/h08/Hp2Probe.class"), loader.resolve("Hp2Probe.class"));
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-XX:TieredStopAtLevel=1", "-Dloader.path=" + loader.getParent(), "-Dloader.main=h08.Hp2Probe",
                "-cp", jar.toString(), "org.springframework.boot.loader.launch.PropertiesLauncher", phase);
        var env = builder.environment();
        env.clear();
        env.putAll(app);
        Path key = dir.resolve("key");
        if ("intake".equals(phase)) {
            Files.writeString(key, Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32)));
            env.put("NOTIFICATION_CONSUMER_ENABLED", "true");
            env.put("NOTIFICATION_CONSUMER_HOST", "127.0.0.1");
            env.put("NOTIFICATION_CONSUMER_PREFETCH", "1");
            env.put("NOTIFICATION_CONSUMER_RETENTION", "10m");
            env.put("NOTIFICATION_CONSUMER_INLINELIMIT", "2048");
            env.put("NOTIFICATION_CONSUMER_KEYID", "test-v1");
            env.put("NOTIFICATION_CONSUMER_KEYFILE", key.toString());
            env.put("NOTIFICATION_CONSUMER_CHANNELS", "internal");
        } else {
            env.put("NOTIFICATION_WORKER_ENABLED", "true");
            env.put("NOTIFICATION_WORKER_POLL_INTERVAL", "30s");
            env.put("NOTIFICATION_WORKER_POLLINTERVAL", "30s");
            env.put("NOTIFICATION_WORKER_LEASE", "30s");
            env.put("NOTIFICATION_WORKER_BATCH", "1");
        }
        try {
            execute(builder, dir, phase, null, 100);
            return JSON.readTree(dir.resolve("observed.json").toFile());
        } finally {
            Files.deleteIfExists(key);
        }
    }

    private List<String> business() {
        return List.of(
                digest(order, "orders", "sagas", "payment_attempts", "gate_invocations", "verified_evidence"),
                digest(inventory, "inventory", "reservations", "inventory_operations"),
                digest(payment, "payment_attempts", "payment_ledger", "mock_accounts"));
    }

    private static String digest(JdbcTemplate db, String... tables) {
        var data = new StringBuilder();
        for (String table : tables) {
            data.append(db.queryForObject("SELECT md5(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text) FROM "
                    + table + " t", String.class));
        }
        return data.toString();
    }

    private void observe(String phase, JdbcTemplate db, String service) throws Exception {
        trace.put(phase, rows(db, service));
        acquisitions.put(phase, Map.of("seq", System.nanoTime(), "at",
                db.queryForObject("SELECT to_json(clock_timestamp())#>>'{}'", String.class)));
    }

    private Map<String, JsonNode> rows(JdbcTemplate db, String service) throws Exception {
        var result = new LinkedHashMap<String, JsonNode>();
        for (var it = projections.get(service).fields(); it.hasNext();) {
            var field = it.next();
            String query = "SELECT coalesce(json_agg(q),'[]')::text FROM (" + field.getValue().asText() + ") q";
            result.put(field.getKey(), JSON.readTree(db.queryForObject(query, String.class)));
        }
        return result;
    }

    private JsonNode python(String mode, Map<String, String> env) throws Exception {
        var builder = new ProcessBuilder("python3", "-B", root.resolve("tests/happy-path/hp2_internal.py").toString(), mode);
        builder.environment().clear();
        builder.environment().putAll(env);
        var output = temp.resolve(mode + ".json");
        builder.redirectOutput(output.toFile());
        execute(builder, temp, mode, mode.equals("verify") ? JSON.writeValueAsBytes(trace) : null, 60);
        return JSON.readTree(output.toFile());
    }

    private void execute(ProcessBuilder builder, Path dir, String phase, byte[] input, int timeout) throws Exception {
        var log = temp.resolve(phase + ".log").toFile();
        if (builder.redirectOutput().type() == ProcessBuilder.Redirect.Type.PIPE) builder.redirectOutput(log);
        var process = builder.directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.appendTo(log)).start();
        try {
            try (var stdin = process.getOutputStream()) {
                if (input != null) stdin.write(input);
            }
            if (!process.waitFor(timeout, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new AssertionError("H08 " + phase + " failed, private log " + log);
            }
        } finally {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
