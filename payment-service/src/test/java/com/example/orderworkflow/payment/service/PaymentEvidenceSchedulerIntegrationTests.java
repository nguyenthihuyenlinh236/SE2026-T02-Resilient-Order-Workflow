package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.service.PaymentEvidenceSchedulerTests.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.service.PaymentEvidenceSchedulerConfiguration.FixtureDatabase;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class PaymentEvidenceSchedulerIntegrationTests {
    private static final String LOGIN = "fixture_0123456789abcdef";
    private static String systemId;
    private static long oid;
    private static long role;

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName(DB).withUsername(LOGIN);
    private static DataSource database;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        database = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(database);
        jdbc.execute("REVOKE CONNECT ON DATABASE " + DB + " FROM PUBLIC");
        systemId = jdbc.queryForObject("SELECT system_identifier::text FROM pg_control_system()", String.class);
        oid = jdbc.queryForObject("SELECT oid FROM pg_database WHERE datname=current_database()", Long.class);
        role = jdbc.queryForObject("SELECT oid FROM pg_roles WHERE rolname=current_user", Long.class);
        database = pinned(PG.getFirstMappedPort(), systemId, oid, role);
        jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).load().migrate();
        jdbc.execute("COMMENT ON DATABASE " + DB + " IS 'payment-evidence-it:" + MARKER + ":" + PAIR + "'");
    }

    private static FixtureDatabase pinned(int port, String cluster, long databaseId, long owner) {
        return new FixtureDatabase(port, DB, LOGIN, PG.getPassword(), cluster, databaseId, owner, PAIR);
    }

    @Test
    void demoCapabilityBindsExactPinnedDatasource() {
        var capability = new PaymentDemoAdmissionCapability(
                UUID.randomUUID(), "OWNER-1", 10);

        var pinned = (FixtureDatabase) database;

        var admission =
                new PaymentEvidenceSchedulerConfiguration.DemoDatabase(
                        pinned, capability);

        admission.verifyIdentity(pinned);

        assertThat(admission.capability()).isEqualTo(capability);

        var alternate = pinned(
                PG.getFirstMappedPort(), systemId, oid, role);

        assertThatThrownBy(() -> admission.verifyIdentity(alternate))
                .isInstanceOf(IllegalStateException.class);

        var routing =
                new org.springframework.jdbc.datasource.DelegatingDataSource(pinned);

        assertThatThrownBy(() -> admission.verifyIdentity(routing))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> admission.verifyIdentity(null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void demoCapabilityRejectsWrongDatabaseIdentity() {
        var capability = new PaymentDemoAdmissionCapability(
                UUID.randomUUID(), "OWNER-1", 10);

        int port = PG.getFirstMappedPort();

        for (var wrong : java.util.List.of(
                pinned(port, "0", oid, role),
                pinned(port, systemId, oid + 1, role),
                pinned(port, systemId, oid, role + 1))) {

            var admission =
                    new PaymentEvidenceSchedulerConfiguration.DemoDatabase(
                            wrong, capability);

            assertThatThrownBy(() -> admission.verifyIdentity(wrong))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_evidence_delivery",
                Integer.class)).isZero();
    }

    @Test
    void demoCapabilityRequiresBothDatabaseAndAdmission() {
        var capability = new PaymentDemoAdmissionCapability(
                UUID.randomUUID(), "OWNER-1", 10);

        assertThatThrownBy(() ->
                new PaymentEvidenceSchedulerConfiguration.DemoDatabase(
                        null, capability))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() ->
                new PaymentEvidenceSchedulerConfiguration.DemoDatabase(
                        (FixtureDatabase) database, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void copiedCommentAloneCannotAdmit() {
        var invoked = new AtomicBoolean();
        enabled().withBean(DataSource.class, () -> database)
                .withBean(PaymentEvidenceSender.class, () -> sender(() -> invoked.set(true)))
                .run(c -> assertThat(c).hasFailed());
        assertThat(invoked).isFalse();
    }

    @Test
    void wrongClusterDatabaseOwnerOrAlternatePoolRejectedBeforeWorker() {
        int port = PG.getFirstMappedPort();
        for (var wrong : java.util.List.of(pinned(port, "0", oid, role),
                pinned(port, systemId, oid + 1, role), pinned(port, systemId, oid, role + 1))) {
            var invoked = new AtomicBoolean();
            var worker = new PaymentEvidenceScheduler(sender(() -> invoked.set(true)), () -> wrong.verifyQueue(org.mockito.Mockito.mock(PaymentEffectRepository.class)));
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
            assertThat(worker.isRunning() || invoked.get()).isFalse();
        }
        var alternate = pinned(port, systemId, oid, role);
        assertThatThrownBy(() -> PaymentEvidenceSchedulerConfiguration.verifyWiring(null, jdbc,
                new JdbcTransactionManager(alternate), database)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PaymentEvidenceSchedulerConfiguration.verifyWiring(null,
                new JdbcTemplate(alternate), new JdbcTransactionManager(database), database))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> database.getConnection("other", "unused")).isInstanceOf(java.sql.SQLException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
    }

    @Test
    void dynamicDatabaseRequiresExactPersistedSession() {
        try (var isolated = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName(DB)
                .withUsername(LOGIN)
                .withPassword(PG.getPassword())) {

            isolated.start();

            var probe = new JdbcTemplate(new DriverManagerDataSource(
                    isolated.getJdbcUrl(), LOGIN, PG.getPassword()));

            probe.execute("REVOKE CONNECT ON DATABASE " + DB + " FROM PUBLIC");

            String cluster = probe.queryForObject(
                    "SELECT system_identifier::text FROM pg_control_system()",
                    String.class);

            long databaseId = probe.queryForObject(
                    "SELECT oid FROM pg_database WHERE datname=current_database()",
                    Long.class);

            long owner = probe.queryForObject(
                    "SELECT oid FROM pg_roles WHERE rolname=current_user",
                    Long.class);

            int port = isolated.getFirstMappedPort();
            UUID session = UUID.randomUUID();
            String principal = "OWNER-1";
            int cap = 10;

            var valid = new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                    port, DB, LOGIN, PG.getPassword(),
                    cluster, databaseId, owner,
                    session, principal, cap);

            Flyway.configure().dataSource(valid).load().migrate();

            var jdbc = new JdbcTemplate(valid);

            var queueProofs = org.mockito.Mockito.mock(
                    com.example.orderworkflow.payment.repository
                            .PaymentEffectRepository.class);

            assertThatThrownBy(() -> valid.verifyQueue(queueProofs))
                    .isInstanceOf(IllegalStateException.class);

            org.mockito.Mockito.verifyNoInteractions(queueProofs);

            // Database identity alone must not authorize a demo session.
            assertThatThrownBy(valid::verifySession)
                    .isInstanceOf(IllegalStateException.class);

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_sessions",
                    Integer.class)).isZero();

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, session, principal, cap);

            valid.verifySession();

            assertThat(valid.capability().sessionId()).isEqualTo(session);
            assertThat(valid.capability().principalId()).isEqualTo(principal);
            assertThat(valid.capability().maxAttempts()).isEqualTo(cap);

            // A valid persisted session permits an empty delivery queue.
            valid.verifyQueue(queueProofs);

            org.mockito.Mockito.verifyNoInteractions(queueProofs);

            // Independently reject each mismatched session attribute.
            for (var wrong : java.util.List.of(
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            cluster, databaseId, owner,
                            UUID.randomUUID(), principal, cap),
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            cluster, databaseId, owner,
                            session, "OTHER-OWNER", cap),
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            cluster, databaseId, owner,
                            session, principal, cap - 1))) {

                assertThatThrownBy(wrong::verifySession)
                        .isInstanceOf(IllegalStateException.class);
            }

            // Correct session attributes cannot bypass database identity.
            for (var wrong : java.util.List.of(
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            "0", databaseId, owner,
                            session, principal, cap),
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            cluster, databaseId + 1, owner,
                            session, principal, cap),
                    new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                            port, DB, LOGIN, PG.getPassword(),
                            cluster, databaseId, owner + 1,
                            session, principal, cap))) {

                assertThatThrownBy(wrong::verifySession)
                        .isInstanceOf(IllegalStateException.class);
            }

            var binding =
                    new PaymentEvidenceSchedulerConfiguration.DemoDatabase(
                            valid, valid.capability());

            binding.verifyIdentity(valid);

            assertThatThrownBy(() -> binding.verifyIdentity(
                    new DriverManagerDataSource(
                            isolated.getJdbcUrl(), LOGIN, PG.getPassword())))
                    .isInstanceOf(IllegalStateException.class);

            assertThatThrownBy(() -> binding.verifyIdentity(
                    new org.springframework.jdbc.datasource.DelegatingDataSource(valid)))
                    .isInstanceOf(IllegalStateException.class);

            var env = new org.springframework.mock.env.MockEnvironment();
            env.setActiveProfiles("payment-evidence-it");

            env.withProperty("payment.capture.http.demo-admission-enabled", "true")
                    .withProperty("payment.capture.http.authority-origin", "https://127.0.0.1:8443")
                    .withProperty("payment.evidence-delivery.scheduler.enabled", "true")
                    .withProperty("payment.evidence-delivery.fixture-sender-enabled", "true")
                    .withProperty("payment.evidence-delivery.fixture-enqueue-enabled", "true")
                    .withProperty("payment.evidence-delivery.order-origin", "https://127.0.0.1:8443")
                    .withProperty("payment.evidence-delivery.ssl-bundle", "fixture")
                    .withProperty("ORDER_INTERNAL_PAYMENT_TOKEN", "a".repeat(43))
                    .withProperty("spring.flyway.enabled", "false")
                    .withProperty("spring.sql.init.mode", "never")
                    .withProperty("spring.datasource.url",
                            "jdbc:postgresql://127.0.0.1:" + port + "/" + DB)
                    .withProperty("spring.datasource.username", LOGIN);

            valid.verifyTarget(env);

            env.setProperty("payment.capture.http.demo-admission-enabled", "false");

            assertThatThrownBy(() -> valid.verifyTarget(env))
                    .isInstanceOf(IllegalStateException.class);

            env.setProperty("payment.capture.http.demo-admission-enabled", "true");
            env.setProperty("payment.capture.http.fixture-cohort", PAIR);

            assertThatThrownBy(() -> valid.verifyTarget(env))
                    .isInstanceOf(IllegalStateException.class);

            env.setProperty("payment.capture.http.fixture-cohort", "");
            env.setProperty("spring.datasource.username", "other");

            assertThatThrownBy(() -> valid.verifyTarget(env))
                    .isInstanceOf(IllegalStateException.class);

            env.setProperty("spring.datasource.username", LOGIN);
            env.setProperty("spring.datasource.url",
                    "jdbc:postgresql://127.0.0.1:1/" + DB);

            assertThatThrownBy(() -> valid.verifyTarget(env))
                    .isInstanceOf(IllegalStateException.class);

            // Restore exact configuration and verify again.
            env.setProperty("spring.datasource.url",
                    "jdbc:postgresql://127.0.0.1:" + port + "/" + DB);

            valid.verifyTarget(env);

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 250, 0)
                    """);

            String[] bootArgs = {
                    "--spring.profiles.active=payment-evidence-it",
                    "--server.port=0",
                    "--server.ssl.enabled=false",
                    "--spring.flyway.enabled=false",
                    "--spring.sql.init.mode=never",
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:"
                            + port + "/" + DB,
                    "--spring.datasource.username=" + LOGIN,
                    "--payment.capture.http.demo-admission-enabled=true",
                    "--payment.capture.http.fixture-cohort=",
                    "--payment.capture.http.authority-origin=https://127.0.0.1:8443",
                    "--payment.evidence-delivery.scheduler.enabled=true",
                    "--payment.evidence-delivery.fixture-sender-enabled=true",
                    "--payment.evidence-delivery.fixture-enqueue-enabled=true",
                    "--payment.evidence-delivery.fixture-capture-cohort=",
                    "--payment.evidence-delivery.order-origin=https://127.0.0.1:8443",
                    "--payment.evidence-delivery.ssl-bundle=fixture",
                    "--spring.ssl.bundle.pem.fixture.reload-on-update=false",
                    "--ORDER_INTERNAL_PAYMENT_TOKEN=" + "a".repeat(43)
            };

            for (int restart = 0; restart < 2; restart++) {
                var app = new org.springframework.boot.SpringApplication(
                        com.example.orderworkflow.payment.PaymentServiceApplication.class);

                app.addInitializers(ctx ->
                        ctx.getBeanFactory().registerSingleton(
                                "dataSource", valid));

                try (var context = app.run(bootArgs)) {
                    assertThat(context.getBean(javax.sql.DataSource.class))
                            .isSameAs(valid);

                    assertThat(context.getBean(JdbcTemplate.class)
                            .getDataSource()).isSameAs(valid);

                    var facade = context.getBean(
                            CanonicalCaptureHttpFacade.class);

                    var capabilityField =
                            org.springframework.util.ReflectionUtils.findField(
                                    CanonicalCaptureHttpFacade.class, "demo");

                    org.springframework.util.ReflectionUtils.makeAccessible(
                            capabilityField);

                    assertThat(org.springframework.util.ReflectionUtils.getField(
                            capabilityField, facade))
                            .isSameAs(valid.capability());

                    assertThat(context.getBean(PaymentEvidenceScheduler.class))
                            .isNotNull();

                    valid.verifySession();

                    assertThat(jdbc.queryForObject(
                            "SELECT balance FROM mock_accounts",
                            java.math.BigDecimal.class))
                            .isEqualByComparingTo("250.00");

                    System.out.println(
                            "DYNAMIC_BOOT_GRAPH_VERIFIED cycle=" + restart);
                }

                valid.verifySession();
            }

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_sessions",
                    Integer.class)).isOne();

            for (String table : java.util.List.of(
                    "payment_demo_capture_admissions",
                    "payment_attempts",
                    "payment_obligations",
                    "operation_journal",
                    "payment_journal_proof_history",
                    "payment_evidence_delivery")) {

                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM " + table,
                        Integer.class)).isZero();
            }
        }
    }

    private PaymentEvidenceSender wired(JdbcTemplate claimDb, JdbcTemplate proofDb, String pair) {
        var claims = new PaymentEvidenceDeliveryClaims(claimDb);
        var proofs = new PaymentEffectRepository(proofDb, new PaymentWriteModeRepository(proofDb), true, pair);
        return new PaymentEvidenceSender((PaymentEvidenceDeliveryClaims) new ProxyFactory(claims).getProxy(),
                (PaymentEffectRepository) new ProxyFactory(proofs).getProxy(),
                org.mockito.Mockito.mock(PaymentEvidenceHttpsClient.class));
    }

    @Test
    void rejectsDifferentClaimProofAndRoutingTargetsBeforeAdmission() {
        var other = new JdbcTemplate(pinned(PG.getFirstMappedPort(), systemId, oid, role));
        var manager = new JdbcTransactionManager(database);
        var valid = wired(jdbc, jdbc, PAIR);
        PaymentEvidenceSchedulerConfiguration.verifyWiring(valid, jdbc, manager, database);
        for (var sender : java.util.List.of(wired(other, jdbc, PAIR), wired(jdbc, other, PAIR),
                wired(jdbc, jdbc, PAIR.replace("ORD-1", "ORD-2")))) {
            var worker = new PaymentEvidenceScheduler(sender,
                    () -> PaymentEvidenceSchedulerConfiguration.verifyWiring(sender, jdbc, manager, database));
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
            assertThat(worker.isRunning()).isFalse();
        }
        var routing = new org.springframework.jdbc.datasource.DelegatingDataSource(database);
        assertThatThrownBy(() -> PaymentEvidenceSchedulerConfiguration.verifyWiring(valid,
                new JdbcTemplate(routing), new JdbcTransactionManager(routing), routing))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
    }

    @Test
    void rejectsReconfiguredEndpointLoginAndCohortBeforeEachEpoch() {
        var pinned = (FixtureDatabase) database;
        String url = "jdbc:postgresql://127.0.0.1:" + PG.getFirstMappedPort() + "/" + DB;
        enabled().withPropertyValues("spring.datasource.url=" + url, "spring.datasource.username=" + LOGIN)
                .withInitializer(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", pinned))
                .withBean(PaymentEvidenceSender.class, () -> wired(jdbc, jdbc, PAIR))
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(JdbcTransactionManager.class, () -> new JdbcTransactionManager(database))
                .run(c -> {
                    var worker = c.getBean(PaymentEvidenceScheduler.class);
                    worker.stop();
                    for (var change : java.util.List.of(
                            "spring.datasource.url=" + url + "?currentSchema=other",
                            "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/" + DB,
                            "spring.datasource.username=other", PREFIX + "fixture-capture-cohort=ORD-2:" + MARKER)) {
                        var props = c.getEnvironment().getPropertySources();
                        String[] pair = change.split("=", 2);
                        props.addFirst(new org.springframework.core.env.MapPropertySource("changed",
                                java.util.Map.of(pair[0], pair[1])));
                        assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
                        assertThat(worker.isRunning()).isFalse();
                        props.remove("changed");
                    }
                });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
    }

    @Test
    void sameNameAndCopiedCommentOnAnotherServerCannotMigrateOrSeed() {
        try (var other = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName(DB)
                .withUsername(LOGIN).withPassword(PG.getPassword())) {
            other.start();
            var probe = new JdbcTemplate(new DriverManagerDataSource(other.getJdbcUrl(), LOGIN, PG.getPassword()));
            probe.execute("REVOKE CONNECT ON DATABASE " + DB + " FROM PUBLIC");
            probe.execute("COMMENT ON DATABASE " + DB + " IS 'payment-evidence-it:" + MARKER + ":" + PAIR + "'");
            var wrong = pinned(other.getFirstMappedPort(), systemId, oid, role);
            assertThatThrownBy(wrong::getConnection).isInstanceOf(IllegalStateException.class);
            assertThat(probe.queryForObject("SELECT count(*) FROM pg_tables WHERE schemaname='public'",
                    Integer.class)).isZero();
        }
    }

    @Test
    void springCloseCancelsPendingAdmissionAndPreventsReplacement() throws Exception {
        var verifying = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var first = new AtomicBoolean(true);
        var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        var worker = new PaymentEvidenceScheduler(sender(calls::incrementAndGet), () -> {
            if (first.getAndSet(false)) return;
            verifying.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("admission timed out");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        context.registerBean(PaymentEvidenceScheduler.class, () -> worker);
        context.refresh();
        worker.stop();
        var pending = new java.util.concurrent.FutureTask<Void>(worker::start, null);
        var thread = new Thread(pending);
        thread.start();
        try {
            assertThat(verifying.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.isRunning()).isTrue();
            context.close();
        } finally {
            release.countDown();
            thread.join(3000);
            context.close();
        }
        pending.get(1, TimeUnit.SECONDS);
        assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
        assertThat(calls.get()).isZero();
    }

    @Test
    void springDrainsBlockedJdbcBeforeDestroyingDependencies() throws Exception {
        var entered = new CountDownLatch(1);
        var finished = new AtomicBoolean();
        var destroyedAfterDrain = new AtomicBoolean();
        var thread = new AtomicReference<Thread>();
        try (var holder = database.getConnection(); var statement = holder.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(56)");
            new ApplicationContextRunner().withBean(PaymentEvidenceScheduler.class,
                    () -> new PaymentEvidenceScheduler(sender(() -> {
                thread.set(Thread.currentThread());
                entered.countDown();
                jdbc.execute("SELECT pg_advisory_xact_lock(56)");
                finished.set(true);
            }), () -> {})).withBean("resource", DisposableBean.class, () -> () -> destroyedAfterDrain.set(finished.get()))
                    .run(c -> {
                        var worker = c.getBean(PaymentEvidenceScheduler.class);
                        assertThat(worker.getPhase()).isEqualTo(Integer.MAX_VALUE);
                        assertThat(entered.await(4, TimeUnit.SECONDS)).isTrue();
                        org.awaitility.Awaitility.await().atMost(3, TimeUnit.SECONDS).until(() ->
                                jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted",
                                        Integer.class) == 1);
                        var unlock = new Thread(() -> {
                            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                            while (worker.isRunning() && System.nanoTime() < limit) {
                                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                            }
                            try {
                                statement.execute("SELECT pg_advisory_unlock(56)");
                            } catch (java.sql.SQLException failure) {
                                throw new IllegalStateException("Failed to release fixture lock");
                            }
                        });
                        unlock.setDaemon(true);
                        unlock.start();
                    });
        }
        assertThat(destroyedAfterDrain).isTrue();
        thread.get().join(2000);
        assertThat(thread.get().isAlive()).isFalse();
    }

    @Test
    void refundQueueAdmissionValidatesCommittedProof() {
        try (var isolated = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName(DB).withUsername(LOGIN)
                .withPassword(PG.getPassword())) {

            isolated.start();

            var probe = new JdbcTemplate(new DriverManagerDataSource(
                    isolated.getJdbcUrl(), LOGIN, PG.getPassword()));

            probe.execute("REVOKE CONNECT ON DATABASE " + DB + " FROM PUBLIC");

            var pinned = pinned(
                    isolated.getFirstMappedPort(),
                    probe.queryForObject(
                            "SELECT system_identifier::text FROM pg_control_system()",
                            String.class),
                    probe.queryForObject(
                            "SELECT oid FROM pg_database WHERE datname=current_database()",
                            Long.class),
                    probe.queryForObject(
                            "SELECT oid FROM pg_roles WHERE rolname=current_user",
                            Long.class));

            var jdbc = new JdbcTemplate(pinned);

            Flyway.configure().dataSource(pinned).load().migrate();

            jdbc.execute("COMMENT ON DATABASE " + DB
                    + " IS 'payment-evidence-it:" + MARKER + ":" + PAIR + "'");

            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new JdbcTransactionManager(pinned));

            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");

            String orderId = PAIR.split(":", 2)[0];
            UUID attempt = UUID.fromString(PAIR.split(":", 2)[1]);
            UUID obligation = UUID.randomUUID();

        var capture = new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), orderId, obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");

        String payment = tx.execute(s -> {
            var grant = new PaymentEffectRepository.Invocation(
                    capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);

            String id = effects.prepareCapture(
                    capture, "OWNER-1", capture.payloadHash(), 1, grant);

            assertThat(effects.postCapture(
                    orderId, obligation, "OWNER-1", attempt, grant))
                    .isEqualTo("SUCCEEDED");

            effects.saveCaptureProof(capture, grant);
            return id;
        });

        var captureBefore = jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'");

        var refund = new CanonicalRefundIdentity(
                orderId, payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());



            var deliveryEffects = new PaymentEffectRepository(
                    jdbc, mode, true, PAIR);

            tx.executeWithoutResult(s -> {
                var grant = new PaymentEffectRepository.Invocation(
                        refund.commandId(), refund.intentId(), "TX-REFUND", 1);

                var prepared = effects.prepareRefund(
                        refund, obligation, "OWNER-1");

                effects.postRefund(
                        orderId, obligation, "OWNER-1",
                        prepared.refundId(), grant);

                effects.saveRefundProof(
                        refund, obligation, attempt, grant);

                deliveryEffects.enqueueRefundEvidence(
                        refund, attempt, "trace");
            });

            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM payment_evidence_delivery
                    WHERE state = 'PENDING'
                    """, Integer.class)).isOne();

            pinned.verifyQueue(deliveryEffects);

            // A mismatched repository cohort must fail admission.
            assertThatThrownBy(() -> pinned.verifyQueue(effects))
                    .isInstanceOf(IllegalStateException.class);

            // Corrupt history only in this disposable test database.
            jdbc.execute("""
                    ALTER TABLE payment_journal_proof_history
                    DISABLE TRIGGER payment_journal_proof_history_append_only
                    """);

            jdbc.update("""
                    UPDATE payment_journal_proof_history
                    SET evidence_hash = repeat('c', 64)
                    WHERE operation = 'REFUND'
                    """);

            assertThatThrownBy(() -> pinned.verifyQueue(deliveryEffects))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** Test classpath only. The parent passes its private container identity via an anonymous pipe. */
    public static class Launcher {
        public static void main(String[] args) throws Exception {
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in,
                    java.nio.charset.StandardCharsets.UTF_8));
            var database = new FixtureDatabase(Integer.parseInt(input.readLine()), input.readLine(),
                    input.readLine(), input.readLine(), input.readLine(), Long.parseLong(input.readLine()),
                    Long.parseLong(input.readLine()), input.readLine());
            try (var check = database.getConnection()) {
                if (!check.isValid(2)) throw new IllegalStateException("Database unavailable");
            }
            var app = new org.springframework.boot.SpringApplication(
                    com.example.orderworkflow.payment.PaymentServiceApplication.class);
            app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", database));
            app.run(args);
        }
    }
}
