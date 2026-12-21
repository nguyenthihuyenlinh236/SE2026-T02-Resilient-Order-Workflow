package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.service.PaymentEvidenceSchedulerTests.*;
import static org.assertj.core.api.Assertions.assertThat;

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
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName(DB);
    private static DataSource database;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        database = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).load().migrate();
        jdbc.execute("COMMENT ON DATABASE " + DB + " IS 'payment-evidence-it:" + MARKER + ":" + PAIR + "'");
    }

    private ApplicationContextRunner fixture(Runnable action) {
        return enabled().withBean(DataSource.class, () -> database)
                .withBean(PaymentEvidenceSender.class, () -> sender(action));
    }

    @Test
    void wrongDatabaseMarkerOrDifferentCohortCannotStart() {
        var invoked = new AtomicBoolean();
        for (String invalid : new String[]{"scheduler.database=gate_payment_" + "0".repeat(32),
                "scheduler.fixture-id=11111111-1111-1111-1111-111111111111",
                "fixture-capture-cohort=" + PAIR.replace("ORD-1", "ORD-2")}) {
            fixture(() -> invoked.set(true)).withPropertyValues(PREFIX + invalid)
                    .run(c -> assertThat(c).hasFailed());
        }
        assertThat(invoked).isFalse();
    }

    @Test
    void springDrainsBlockedJdbcBeforeDestroyingDependencies() throws Exception {
        var entered = new CountDownLatch(1);
        var finished = new AtomicBoolean();
        var destroyedAfterDrain = new AtomicBoolean();
        var thread = new AtomicReference<Thread>();
        try (var holder = database.getConnection(); var statement = holder.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(56)");
            fixture(() -> {
                thread.set(Thread.currentThread());
                entered.countDown();
                jdbc.execute("SELECT pg_advisory_xact_lock(56)");
                finished.set(true);
            }).withBean("resource", DisposableBean.class, () -> () -> destroyedAfterDrain.set(finished.get()))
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
}
