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
