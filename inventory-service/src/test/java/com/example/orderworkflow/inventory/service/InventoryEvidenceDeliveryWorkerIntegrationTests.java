package com.example.orderworkflow.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.inventory.InventoryServiceApplication;
import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Commit;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Reserve;
import com.example.orderworkflow.inventory.service.InventoryEvidenceSchedulingConfiguration.Admission;
import com.example.orderworkflow.inventory.service.InventoryEvidenceSchedulingConfiguration.Identity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.sql.DriverManager;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.PostgreSQLContainer;

class InventoryEvidenceDeliveryWorkerIntegrationTests {
    private static final String PREFIX = InventoryEvidenceSchedulingConfiguration.PREFIX;
    private static final String PASSWORD = "fixture-pass";

    @TempDir Path scratch;

    @ParameterizedTest
    @ValueSource(strings = {"yes", "True", "", "1", "true,false"})
    void rejectsMalformedFlagsEvenWhenDefaultOff(String malformed) {
        for (String name : List.of("autonomous-enabled", "fixture-sender-enabled", "fixture-enqueue-enabled")) {
            var environment = new MockEnvironment().withProperty(PREFIX + name, malformed);
            assertThatThrownBy(() -> InventoryEvidenceSchedulingConfiguration.enabled(environment))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void defaultOffAndAdmissionRequiresExplicitProfileAndBothFlags() {
        var environment = new MockEnvironment();
        assertThat(InventoryEvidenceSchedulingConfiguration.enabled(environment)).isFalse();
        environment.setProperty(PREFIX + "autonomous-enabled", "true");
        environment.setProperty("spring.flyway.enabled", "false");
        environment.setProperty("spring.sql.init.mode", "never");
        assertRejected(environment);
        environment.setActiveProfiles(InventoryEvidenceSchedulingConfiguration.PROFILE);
        assertRejected(environment);
        environment.setProperty(PREFIX + "fixture-sender-enabled", "true");
        assertRejected(environment);
        environment.setProperty(PREFIX + "fixture-enqueue-enabled", "true");
        assertThat(InventoryEvidenceSchedulingConfiguration.enabled(environment)).isTrue();
        environment.setProperty("spring.flyway.url", "jdbc:postgresql://localhost/wrong");
        assertRejected(environment);
    }

    @Test
    void defaultOffRegistersNoWorkerAndMissingHarnessFailsContext() {
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(InventoryEvidenceSchedulingConfiguration.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(InventoryEvidenceDeliveryWorker.class));
        runner.withInitializer(context -> context.getEnvironment()
                        .setActiveProfiles(InventoryEvidenceSchedulingConfiguration.PROFILE))
                .withPropertyValues(PREFIX + "autonomous-enabled=true", PREFIX + "fixture-sender-enabled=true",
                        PREFIX + "fixture-enqueue-enabled=true", "spring.flyway.enabled=false", "spring.sql.init.mode=never")
                .withBean(InventoryEvidenceSender.class, () -> mock(InventoryEvidenceSender.class))
                .withBean(javax.sql.DataSource.class, () -> mock(javax.sql.DataSource.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(org.springframework.jdbc.datasource.DataSourceTransactionManager.class,
                        () -> mock(org.springframework.jdbc.datasource.DataSourceTransactionManager.class))
                .withBean(org.springframework.boot.ssl.SslBundles.class,
                        () -> mock(org.springframework.boot.ssl.SslBundles.class))
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseMessage("Inventory Evidence isolated admission rejected"));
    }

    private static void assertRejected(MockEnvironment environment) {
        assertThatThrownBy(() -> InventoryEvidenceSchedulingConfiguration.enabled(environment))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void stopPreservesInterruptionAndDoesNotReplaceLiveExecutor() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var starts = new AtomicInteger();
        var worker = new InventoryEvidenceDeliveryWorker(starts::incrementAndGet, () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                returned.countDown();
            }
        });
        var callbacks = new AtomicInteger();
        try {
            worker.start();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var stopper = new Thread(() -> {
                Thread.currentThread().interrupt();
                worker.stop(() -> {
                    if (Thread.currentThread().isInterrupted()) callbacks.incrementAndGet();
                });
            });
            stopper.start();
            stopper.join(2000);
            worker.start();
            assertThat(starts.get()).isEqualTo(1);
            assertThat(callbacks.get()).isEqualTo(1);
        } finally {
            release.countDown();
            worker.stop(callbacks::incrementAndGet);
        }
        assertThat(returned.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.isRunning()).isFalse();
        worker.stop(callbacks::incrementAndGet);
        assertThat(callbacks.get()).isEqualTo(3);
    }

    @Test
    void concurrentStopsShareDeadlineWhileTaskIgnoresInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicInteger();
        var starts = new AtomicInteger();
        var worker = new InventoryEvidenceDeliveryWorker(starts::incrementAndGet, () -> {
            entered.countDown();
            while (release.getCount() != 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    interrupted.incrementAndGet();
                }
            }
        });
        var callbacks = new CountDownLatch(2);
        try {
            worker.start();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            var first = new Thread(() -> worker.stop(callbacks::countDown));
            first.start();
            await(Duration.ofSeconds(2), () -> first.getState() == Thread.State.TIMED_WAITING);
            Thread.sleep(1000);
            var second = new Thread(() -> worker.stop(callbacks::countDown));
            second.start();
            assertThat(callbacks.await(7, TimeUnit.SECONDS)).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(7900));
            assertThat(interrupted.get()).isEqualTo(1);
            worker.start();
            assertThat(starts.get()).isEqualTo(1);
        } finally {
            release.countDown();
            await(Duration.ofSeconds(3), () -> !worker.isRunning());
        }
        worker.start();
        worker.stop();
        assertThat(starts.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0s", "-1s", "6999ms", "7", "junk", ""})
    void shortOrInvalidShutdownPhaseFailsBeforeWorkerRegistration(String timeout) {
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(InventoryEvidenceSchedulingConfiguration.class)
                .withInitializer(context -> context.getEnvironment()
                        .setActiveProfiles(InventoryEvidenceSchedulingConfiguration.PROFILE))
                .withPropertyValues("spring.lifecycle.timeout-per-shutdown-phase=" + timeout);
        runner.run(context -> assertThat(context).doesNotHaveBean(InventoryEvidenceDeliveryWorker.class));
        runner.withPropertyValues(PREFIX + "autonomous-enabled=true", PREFIX + "fixture-sender-enabled=true",
                        PREFIX + "fixture-enqueue-enabled=true", "spring.flyway.enabled=false", "spring.sql.init.mode=never")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasStackTraceContaining("spring.lifecycle.timeout-per-shutdown-phase"));
    }

    @Test
    void dedicatedPostgresAndBlockedHttpsDrainBeforeContextDestroysDependencies() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16")) {
            postgres.start();
            exercise(postgres.getMappedPort(5432), postgres.getUsername(), postgres.getPassword());
        }
    }

    private void exercise(int port, String admin, String adminPassword) throws Exception {
        String name = "inventory_" + UUID.randomUUID().toString().replace("-", "");
        String secret = UUID.randomUUID().toString();
        String token = secret.replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        String base = "jdbc:postgresql://127.0.0.1:" + port + "/";
        String url = base + name + "?connectTimeout=2&socketTimeout=2";
        Path keyFile = scratch.resolve("identity.p12");
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-dname", "CN=inventory-fixture",
                "-ext", "SAN=ip:127.0.0.1", "-validity", "1", "-keystore", keyFile.toString(),
                "-storetype", "PKCS12", "-storepass", PASSWORD)
                .redirectErrorStream(true).redirectOutput(scratch.resolve("keytool.log").toFile()).start();
        try {
            assertThat(keytool.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(keytool.exitValue()).isZero();
        } finally {
            if (keytool.isAlive()) keytool.destroyForcibly();
        }
        var keys = KeyStore.getInstance(keyFile.toFile(), PASSWORD.toCharArray());
        var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(keys, PASSWORD.toCharArray());
        var tls = SSLContext.getInstance("TLS");
        tls.init(manager.getKeyManagers(), null, null);
        var relay = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            relay.setHttpsConfigurator(new HttpsConfigurator(tls));
            var posts = new AtomicInteger();
            var gets = new AtomicInteger();
            var postBlocked = new CountDownLatch(1);
            var releasePost = new CountDownLatch(1);
            var envelope = new AtomicReference<String>();
            var getPath = new AtomicReference<String>();
            relay.createContext("/internal/v1/saga/evidence", exchange -> {
                try (exchange) {
                    if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    if ("POST".equals(exchange.getRequestMethod())) {
                        posts.incrementAndGet();
                        envelope.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                        if (posts.get() > 1) {
                            // The relay stored the Commit envelope but the POST receipt is uncertain.
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                        postBlocked.countDown();
                        try {
                            releasePost.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    } else if ("GET".equals(exchange.getRequestMethod())) {
                        getPath.set(exchange.getRequestURI().getPath());
                        gets.incrementAndGet();
                        var json = new ObjectMapper();
                        var proof = json.readTree(envelope.get());
                        if (!exchange.getRequestURI().getPath().endsWith("/" + proof.path("evidenceId").asText())) {
                            exchange.sendResponseHeaders(404, -1);
                            return;
                        }
                        var response = json.createObjectNode();
                        response.set("evidence", proof);
                        response.put("receivedAt", "2026-12-21T00:00:00Z");
                        byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                }
            });
            relay.start();
            String origin = "https://127.0.0.1:" + relay.getAddress().getPort();

            Identity identity;
            try (var bootstrap = DriverManager.getConnection(base + "postgres", admin, adminPassword);
                    var sql = bootstrap.createStatement()) {
                sql.execute("CREATE ROLE " + name + " LOGIN PASSWORD '" + secret + "'");
                sql.execute("CREATE DATABASE " + name + " OWNER " + name);
                sql.execute("REVOKE CONNECT ON DATABASE " + name + " FROM PUBLIC");
                try (var result = sql.executeQuery("""
                        SELECT system_identifier::text, d.oid::bigint, d.datdba::bigint
                        FROM pg_control_system(), pg_database d WHERE datname = '%s'
                        """.formatted(name))) {
                    assertThat(result.next()).isTrue();
                    identity = new Identity(result.getString(1), result.getLong(2), result.getLong(3), name, name);
                }
            }
            try (var bootstrap = DriverManager.getConnection(base + name, admin, adminPassword);
                    var sql = bootstrap.createStatement()) {
                sql.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO " + name);
            }
            try (var pool = pool(url, name, secret); var second = pool(url, name, secret)) {
                var admission = new Admission(pool, url, identity, origin, "harness", token,
                        keys.getCertificate("fixture"));
                assertThatThrownBy(() -> admission.verifyDatabase(second)).isInstanceOf(IllegalStateException.class);
                var wrong = new Identity("0", identity.databaseOid(), identity.roleOid(), name, name);
                var wrongAdmission = new Admission(pool, url, wrong, origin, "harness", token,
                        keys.getCertificate("fixture"));
                assertThatThrownBy(() -> wrongAdmission.verifyDatabase(pool)).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> application(second, admission, keyFile))
                        .hasRootCauseMessage("Inventory Evidence isolated admission rejected");
                var jdbc = new JdbcTemplate(pool);
                assertThat(jdbc.queryForObject("SELECT to_regclass('flyway_schema_history') IS NULL", Boolean.class))
                        .isTrue();
                admission.verifyDatabase(pool);
                Flyway.configure().dataSource(pool).load().migrate();
                try (var closingPool = pool(url, name, secret)) {
                    var closingAdmission = new Admission(closingPool, url, identity, origin, "harness", token,
                            keys.getCertificate("fixture"));
                    var destroyed = new AtomicReference<String>();
                    var closeStarted = new CountDownLatch(1);
                    try (var first = application(closingPool, closingAdmission, keyFile, context -> {
                        context.addApplicationListener(event -> {
                            if (event instanceof ContextClosedEvent) closeStarted.countDown();
                        });
                        var registry = (DefaultListableBeanFactory) context.getBeanFactory();
                        registry.registerDisposableBean("dataSource", closingPool::close);
                        registry.addBeanPostProcessor(new DestructionAwareBeanPostProcessor() {
                            @Override
                            public void postProcessBeforeDestruction(Object bean, String beanName) {
                                if (bean instanceof InventoryEvidenceHttpsClient) {
                                    var state = new JdbcTemplate(closingPool).queryForObject(
                                            "SELECT state || ':' || next_action FROM inventory_evidence_delivery",
                                            String.class);
                                    destroyed.set(state);
                                }
                            }
                        });
                    })) {
                        jdbc.update("""
                                INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)
                                VALUES (?, 'SKU', 'STORE', 'Item', 10)
                                """, UUID.randomUUID());
                        var command = new CommandIdentity("RESERVE", "ORD-1", "RES-1", UUID.randomUUID().toString(),
                                UUID.randomUUID().toString(), "reserve:ORD-1:v1", "a".repeat(64), "canonical-v1");
                        first.getBean(InventoryForwardService.class).reserve(new Reserve(command, "b".repeat(64),
                                new ReserveRequest("ORD-1", "RES-1", "STORE", List.of(new Item("SKU", 3))),
                                new Fence("original-trace", UUID.randomUUID(), 1)));
                        var worker = first.getBean(InventoryEvidenceDeliveryWorker.class);
                        assertThat(postBlocked.await(8, TimeUnit.SECONDS)).isTrue();
                        var closer = java.util.concurrent.Executors.newSingleThreadExecutor();
                        try {
                            var closed = closer.submit(first::close);
                            assertThat(closeStarted.await(2, TimeUnit.SECONDS)).isTrue();
                            assertThat(closed.isDone()).isFalse();
                            assertThat(closingPool.isClosed()).isFalse();
                            assertThat(destroyed.get()).isNull();
                            closed.get(8, TimeUnit.SECONDS);
                            assertThat(worker.isRunning()).isFalse();
                            assertThat(destroyed.get()).isEqualTo("PENDING:GET");
                            assertThat(closingPool.isClosed()).isTrue();
                        } finally {
                            releasePost.countDown();
                            closer.shutdownNow();
                        }
                    }
                }
                var before = businessSnapshot(jdbc);
                var secondAdmission = new Admission(second, url, identity, origin, "harness", token,
                        keys.getCertificate("fixture"));
                try (var restarted = application(pool, admission, keyFile, context ->
                        context.getEnvironment().getPropertySources().addFirst(
                                new org.springframework.core.env.MapPropertySource("closureFixture",
                                        java.util.Map.of("inventory.closure.owner-enabled", "true"))));
                        var peer = application(second, secondAdmission, keyFile)) {
                    await(Duration.ofSeconds(8), () -> "DELIVERED".equals(jdbc.queryForObject(
                            "SELECT state FROM inventory_evidence_delivery", String.class)));
                    assertThat(posts.get()).isEqualTo(1);
                    assertThat(gets.get()).isEqualTo(1);
                    assertThat(jdbc.queryForObject("SELECT attempt_count FROM inventory_evidence_delivery", Long.class))
                            .isEqualTo(2L);
                    assertThat(businessSnapshot(jdbc)).isEqualTo(before);

                    verifyAutonomousCommitAfterUnresolved(restarted, jdbc, envelope, getPath);
                    assertThat(posts.get()).isEqualTo(2);
                    assertThat(gets.get()).isEqualTo(2);
                }
            }
        } finally {
            relay.stop(0);
        }
    }

    // Continue with the reservation whose delivery has drained. Neither worker is driven by the test.
    private static void verifyAutonomousCommitAfterUnresolved(
            org.springframework.context.ConfigurableApplicationContext context, JdbcTemplate jdbc,
            AtomicReference<String> envelope, AtomicReference<String> getPath) throws Exception {
        var owner = context.getBean(InventoryClosureService.class);
        var proofs = context.getBean(InventoryJournalProofs.class);
        var forward = context.getBean(InventoryForwardService.class);
        var gate = context.getBean("fixtureOrderGate", OrderGateClient.class);
        var intent = UUID.randomUUID();
        var command = UUID.randomUUID();
        var binding = new Binding(UUID.randomUUID().toString(), UUID.randomUUID(), UUID.randomUUID(),
                intent, command, "ORD-1", "COMMIT", "RES-1", "inventory:commit:ORD-1:RES-1:v1",
                "closure:inventory-service:COMMIT:" + command + ":RES-1:v1",
                "c".repeat(64), "d".repeat(64), "canonical-v1");
        var token = UUID.randomUUID();
        when(gate.requireClosureAccepted("ORD-1", binding.closureIntentId(), binding.closureCommandId(),
                binding.originalHash(), binding.closureHash(), token, 7L, "closure-trace"))
                .thenReturn(new OrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID().toString(),
                        UUID.randomUUID(), Instant.now(), 7L));
        var v1 = owner.close(binding, token, 7, "closure-trace");
        assertThat(v1.path("status").asText()).isEqualTo("EFFECT_UNRESOLVED");
        assertThat(v1.path("resourceVersion").intValue()).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_evidence_delivery", Integer.class)).isOne();

        var identity = new CommandIdentity("COMMIT", "ORD-1", "RES-1", command.toString(), intent.toString(),
                binding.originalKey(), binding.originalHash(), binding.hashVersion());
        var commit = new Commit(identity, "COM-1", new Fence("commit-trace", UUID.randomUUID(), 8));
        var saved = forward.commit(commit);
        assertThat(saved.status()).isEqualTo("COMMITTED");
        var v2 = proofs.findExact(intent, BigInteger.TWO, "COMMIT", command).orElseThrow();
        assertThat(v2.path("resourceVersion").intValue()).isEqualTo(2);
        assertThat(v2.path("commandKey").asText()).isEqualTo(binding.originalKey());
        assertThat(v2.path("result").path("commitId").asText()).isEqualTo(saved.commitId());
        assertThat(proofs.findExact(intent, BigInteger.TWO, "COMMIT", UUID.randomUUID())).isEmpty();
        assertThat(proofs.findExact(intent, BigInteger.TWO, "RESERVE", command)).isEmpty();

        await(Duration.ofSeconds(10), () -> jdbc.queryForObject("""
                SELECT count(*) FROM inventory_evidence_delivery WHERE state='DELIVERED'
                """, Integer.class) == 2);
        var json = new ObjectMapper();
        var posted = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readTree(envelope.get());
        assertThat(posted.size()).isEqualTo(16);
        posted.fields().forEachRemaining(field ->
                assertThat(field.getValue()).isEqualTo(v2.get(field.getKey())));
        assertThat(posted.path("operation").asText()).isEqualTo("COMMIT");
        assertThat(posted.path("status").asText()).isEqualTo("COMMITTED");
        assertThat(posted.path("intentId").asText()).isEqualTo(intent.toString());
        assertThat(posted.path("commandId").asText()).isEqualTo(command.toString());
        assertThat(posted.path("resourceId").asText()).isEqualTo("RES-1");
        assertThat(posted.path("commandPayloadHash").asText()).isEqualTo(binding.originalHash());
        assertThat(posted.path("resourceVersion").intValue()).isEqualTo(2);
        var canonical = new TreeMap<String, Object>();
        posted.fields().forEachRemaining(field -> canonical.put(field.getKey(), field.getValue()));
        canonical.remove("evidenceHash");
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(canonical)));
        assertThat(posted.path("evidenceHash").asText()).isEqualTo(hash);
        assertThat(getPath.get()).isEqualTo("/internal/v1/saga/evidence/" + v2.path("evidenceId").asText());

        var beforeReplay = businessSnapshot(jdbc);
        assertThat(forward.commit(new Commit(identity, "COM-1", new Fence("retry", UUID.randomUUID(), 9))))
                .isEqualTo(saved);
        assertThat(businessSnapshot(jdbc)).isEqualTo(beforeReplay);
        assertThat(proofs.findExact(intent, BigInteger.ONE, "COMMIT", command)).contains(v1);
        assertThat(proofs.findExact(intent, BigInteger.TWO, "COMMIT", command)).contains(v2);
        assertThat(jdbc.queryForMap("""
                SELECT reserved_quantity, sold_quantity FROM inventory WHERE sku='SKU'
                """)).containsEntry("reserved_quantity", 0).containsEntry("sold_quantity", 3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations WHERE operation='COMMIT'",
                Integer.class)).isOne();
        assertThat(jdbc.queryForMap("""
                SELECT d.state, d.attempt_count, d.confirmation_source, d.next_action, d.claim_token, d.lease_until,
                       p.evidence_hash, p.evidence_id FROM inventory_evidence_delivery d
                JOIN inventory_journal_proof_history p USING (operation_id)
                WHERE p.intent_id=? AND p.resource_version=2 AND p.command_id=? AND p.operation='COMMIT'
                """, intent, command)).containsEntry("state", "DELIVERED").containsEntry("attempt_count", 2L)
                .containsEntry("confirmation_source", "GET").containsEntry("next_action", null)
                .containsEntry("claim_token", null).containsEntry("lease_until", null)
                .containsEntry("evidence_hash", hash).containsEntry("evidence_id", v2.path("evidenceId").asText());
    }

    private static HikariDataSource pool(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        config.setConnectionTimeout(500);
        return new HikariDataSource(config);
    }

    private static org.springframework.context.ConfigurableApplicationContext application(
            HikariDataSource pool, Admission admission, Path keyFile) {
        return application(pool, admission, keyFile, context -> {});
    }

    private static org.springframework.context.ConfigurableApplicationContext application(
            HikariDataSource pool, Admission admission, Path keyFile,
            org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext> fixture) {
        return new SpringApplicationBuilder(InventoryServiceApplication.class).web(WebApplicationType.NONE)
                .profiles(InventoryEvidenceSchedulingConfiguration.PROFILE)
                .initializers(context -> {
                    context.getBeanFactory().registerSingleton("dataSource", pool);
                    context.getBeanFactory().registerSingleton("evidenceAdmission", admission);
                    context.getEnvironment().getPropertySources().addFirst(
                            new org.springframework.core.env.MapPropertySource("evidenceFixtureCredential",
                                    java.util.Map.of("ORDER_INTERNAL_INVENTORY_TOKEN", admission.credential())));
                    ((org.springframework.context.support.GenericApplicationContext) context).registerBean(
                            "fixtureOrderGate", OrderGateClient.class, () -> mock(OrderGateClient.class),
                            definition -> definition.setPrimary(true));
                })
                .initializers(fixture)
                .run("--spring.flyway.enabled=false", "--spring.sql.init.mode=never",
                        "--spring.lifecycle.timeout-per-shutdown-phase=7s",
                        "--management.health.rabbit.enabled=false",
                        "--" + PREFIX + "autonomous-enabled=true", "--" + PREFIX + "fixture-sender-enabled=true",
                        "--" + PREFIX + "fixture-enqueue-enabled=true",
                        "--" + PREFIX + "order-origin=" + admission.httpsOrigin(),
                        "--" + PREFIX + "ssl-bundle=harness",
                        "--spring.ssl.bundle.jks.harness.truststore.location=" + keyFile.toUri(),
                        "--spring.ssl.bundle.jks.harness.truststore.password=" + PASSWORD,
                        "--spring.ssl.bundle.jks.harness.truststore.type=PKCS12");
    }

    private static List<String> businessSnapshot(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM inventory t UNION ALL
                SELECT to_jsonb(t)::text FROM reservations t UNION ALL
                SELECT to_jsonb(t)::text FROM reservation_items t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_operations t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_journal_proof_history t ORDER BY 1
                """, String.class);
    }

    private static void await(Duration duration, java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + duration.toNanos();
        while (!done.getAsBoolean() && System.nanoTime() - deadline < 0) Thread.sleep(25);
        assertThat(done.getAsBoolean()).isTrue();
    }
}
