package com.example.orderworkflow.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Claim;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicitly launched by inventory_evidence_order_https.py against isolated, built services. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "inventory.evidence-delivery.fixture-sender-enabled=true", "spring.flyway.enabled=false",
        "spring.sql.init.mode=never", "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.connection-timeout=250"})
@Import(InventoryEvidenceOrderHttpsIT.TimingConfiguration.class)
class InventoryEvidenceOrderHttpsIT {
    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> setting("INVENTORY_FIXTURE_JDBC"));
        properties.add("spring.datasource.username", () -> setting("INVENTORY_FIXTURE_USER"));
        properties.add("spring.datasource.password", () -> System.getenv().getOrDefault("PGPASSWORD", ""));
        properties.add("inventory.evidence-delivery.order-origin", () -> setting("INVENTORY_DELIVERY_ORIGIN"));
        properties.add("inventory.evidence-delivery.ssl-bundle", () -> "evidence-fixture");
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.location", () -> setting("INVENTORY_DELIVERY_TRUSTSTORE"));
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.password", () -> "fixture-pass");
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.type", () -> "PKCS12");
    }

    @Autowired InventoryEvidenceSender sender;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource pool;
    @MockitoSpyBean InventoryEvidenceHttpsClient http;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final ConcurrentHashMap<UUID, Instant> leaseByOperation = new ConcurrentHashMap<>();

    @BeforeEach
    void measureHttpsOutsideTransactions() throws Exception {
        doAnswer(call -> {
            var claim = call.<Claim>getArgument(0);
            leaseByOperation.put(claim.operationId(), claim.leaseUntil());
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(TransactionSynchronizationManager.hasResource(pool)).isFalse();
            int concurrent = inFlight.incrementAndGet();
            peak.accumulateAndGet(concurrent, Math::max);
            var metrics = pool.getHikariPoolMXBean();
            long start = System.nanoTime();
            try {
                return call.callRealMethod();
            } finally {
                System.out.printf(Locale.ROOT,
                        "Sender %s HTTP ms=%.3f lease_remaining_ms=%d in_flight=%d JDBC active=%d pending=%d%n",
                        claim.action(), millis(System.nanoTime() - start),
                        Duration.between(Instant.now(), claim.leaseUntil()).toMillis(), concurrent,
                        metrics.getActiveConnections(), metrics.getThreadsAwaitingConnection());
                inFlight.decrementAndGet();
            }
        }).when(http).exchange(any(), any());
    }

    @Test
    void persistsGetAfterLostPostReceipt() throws IOException {
        assertDelivery("PENDING", "POST", 0);
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("PENDING", "GET", 1);
        recordPid();
    }

    @Test
    void completesPersistedGetInNewJvm() throws Exception {
        assertPreviousSenderExited();
        assertDelivery("PENDING", "GET", 1);
        awaitPersistedDue();
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("DELIVERED", null, 2);
        assertThat(jdbc.queryForMap("""
                SELECT confirmation_source, claim_token, lease_until, next_attempt_at, receipt_disposition
                FROM inventory_evidence_delivery
                """)).containsEntry("confirmation_source", "GET").containsEntry("claim_token", null)
                .containsEntry("lease_until", null).containsEntry("next_attempt_at", null)
                .containsEntry("receipt_disposition", null);
        assertCompletionLeaseMargins(1);
        assertThat(sender.runOnce()).isFalse();
        recordPid();
    }

    @Test
    void resumesPersistedGetInNewJvm() throws Exception {
        assertPreviousSenderExited();
        assertDelivery("PENDING", "GET", 1);
        awaitPersistedDue();
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("PENDING", "POST", 2);
        recordPid();
    }

    @Test
    void resumesPersistedPostInNewJvm() throws Exception {
        assertPreviousSenderExited();
        assertDelivery("PENDING", "POST", 2);
        awaitPersistedDue();
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("DELIVERED", null, 3);
        assertThat(jdbc.queryForObject("SELECT receipt_disposition FROM inventory_evidence_delivery", String.class))
                .isEqualTo("DUPLICATE");
        assertCompletionLeaseMargins(1);
        assertThat(sender.runOnce()).isFalse();
        recordPid();
    }

    @Test
    void twoWorkersCompleteThroughConcurrentOwnerCallbacks() throws Exception {
        assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
        var workers = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var first = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return sender.runOnce();
            });
            var second = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return sender.runOnce();
            });
            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(peak.get()).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_evidence_delivery
                WHERE state = 'DELIVERED' AND attempt_count = 1 AND receipt_disposition = 'ACCEPTED'
                """, Integer.class)).isEqualTo(2);
        assertCompletionLeaseMargins(2);
        assertThat(sender.runOnce()).isFalse();
        recordPid();
    }

    private void assertCompletionLeaseMargins(int count) {
        assertThat(leaseByOperation).hasSize(count);
        leaseByOperation.forEach((operation, leaseUntil) -> {
            var completedAt = jdbc.queryForObject("""
                    SELECT completed_at FROM inventory_evidence_delivery WHERE operation_id = ? AND state = 'DELIVERED'
                    """, (row, index) -> row.getObject(1, OffsetDateTime.class).toInstant(), operation);
            var margin = Duration.between(completedAt, leaseUntil);
            assertThat(margin).isPositive();
            System.out.printf(Locale.ROOT, "Sender completion operation_id=%s db_lease_remaining_ms=%.3f%n",
                    operation, millis(margin.toNanos()));
        });
    }

    private void assertDelivery(String state, String action, long count) {
        assertThat(jdbc.queryForMap("SELECT state, next_action, attempt_count FROM inventory_evidence_delivery"))
                .containsEntry("state", state).containsEntry("next_action", action).containsEntry("attempt_count", count);
    }

    private void awaitPersistedDue() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT next_attempt_at <= clock_timestamp() FROM inventory_evidence_delivery WHERE state = 'PENDING'
                """, Boolean.class))) {
            assertThat(System.nanoTime() - deadline).as("Persisted backoff reached its DB due time").isNegative();
            Thread.sleep(25);
        }
    }

    private static void assertPreviousSenderExited() {
        long previous = Long.parseLong(setting("INVENTORY_PREVIOUS_SENDER_PID"));
        assertThat(ProcessHandle.current().pid()).isNotEqualTo(previous);
        assertThat(ProcessHandle.of(previous).filter(ProcessHandle::isAlive)).isEmpty();
    }

    private static void recordPid() throws IOException {
        Files.writeString(Path.of(setting("INVENTORY_SENDER_PID_MARKER")), Long.toString(ProcessHandle.current().pid()));
    }

    private static String setting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing fixture setting " + name);
        return value;
    }

    private static double millis(long nanos) { return nanos / 1_000_000.0; }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimingConfiguration {
        private static final ThreadLocal<Long> ACQUISITION_NANOS = new ThreadLocal<>();

        @Bean
        static BeanPostProcessor poolAcquisitionTiming() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String name) {
                    if (bean instanceof HikariDataSource pool) {
                        pool.setMetricsTrackerFactory((poolName, stats) -> new IMetricsTracker() {
                            @Override
                            public void recordConnectionAcquiredNanos(long nanos) {
                                ACQUISITION_NANOS.set(nanos);
                            }
                        });
                    }
                    return bean;
                }
            };
        }

        @Bean
        JdbcTransactionManager transactionManager(DataSource datasource) {
            return new JdbcTransactionManager(datasource) {
                private final ThreadLocal<Sample> timing = new ThreadLocal<>();

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                    ACQUISITION_NANOS.remove();
                    long start = System.nanoTime();
                    try {
                        super.doBegin(transaction, definition);
                        timing.set(new Sample(definition.getName(), start, System.nanoTime(), ACQUISITION_NANOS.get()));
                    } finally {
                        ACQUISITION_NANOS.remove();
                    }
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    long before = System.nanoTime();
                    super.doCommit(status);
                    var sample = timing.get();
                    assertThat(sample.checkout()).as("Hikari acquisition for %s", sample.name()).isNotNull();
                    System.out.printf(Locale.ROOT, "Sender DB %s checkout_ms=%.3f checkout_and_begin_ms=%.3f sql_and_work_ms=%.3f commit_ms=%.3f%n",
                            sample.name(), millis(sample.checkout()), millis(sample.ready() - sample.start()), millis(before - sample.ready()),
                            millis(System.nanoTime() - before));
                }

                @Override
                protected void doCleanupAfterCompletion(Object transaction) {
                    try {
                        super.doCleanupAfterCompletion(transaction);
                    } finally {
                        timing.remove();
                    }
                }
            };
        }
    }

    private record Sample(String name, long start, long ready, Long checkout) {}
}
