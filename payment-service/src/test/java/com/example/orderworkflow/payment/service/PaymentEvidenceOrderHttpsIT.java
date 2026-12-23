package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.io.IOException;
import java.net.http.HttpClient;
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
import org.springframework.boot.test.web.server.LocalServerPort;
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
import org.springframework.transaction.support.TransactionTemplate;

/** Explicitly launched by payment_evidence_order_https.py against isolated, built services. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.evidence-delivery.fixture-sender-enabled=true", "spring.flyway.enabled=false",
        "spring.sql.init.mode=never", "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.connection-timeout=250", "server.address=127.0.0.1",
        "server.tomcat.threads.max=8", "server.ssl.enabled=true", "server.ssl.key-store-type=PKCS12",
        "server.ssl.key-store-password=fixture-pass"})
@Import(PaymentEvidenceOrderHttpsIT.TimingConfiguration.class)
class PaymentEvidenceOrderHttpsIT {
    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> setting("PAYMENT_FIXTURE_JDBC"));
        properties.add("spring.datasource.username", () -> setting("PAYMENT_FIXTURE_USER"));
        properties.add("spring.datasource.password", () -> System.getenv().getOrDefault("PGPASSWORD", ""));
        properties.add("server.ssl.key-store", () -> setting("PAYMENT_DELIVERY_KEYSTORE"));
        properties.add("payment.evidence-delivery.fixture-enqueue-enabled", () -> true);
        properties.add("payment.evidence-delivery.fixture-capture-cohort", () -> setting("PAYMENT_DELIVERY_COHORT"));
        properties.add("payment.evidence-delivery.order-origin", () -> setting("PAYMENT_DELIVERY_ORIGIN"));
        properties.add("payment.evidence-delivery.ssl-bundle", () -> "evidence-fixture");
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.location", () -> setting("PAYMENT_DELIVERY_TRUSTSTORE"));
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.password", () -> "fixture-pass");
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.type", () -> "PKCS12");
    }

    @Autowired PaymentEvidenceSender sender;
    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcTransactionManager transactions;
    @Autowired PaymentWriteModeRepository mode;
    @Autowired CanonicalCaptureReplayRepository replay;
    @Autowired CanonicalCaptureService captureService;
    @Autowired HikariDataSource pool;
    @LocalServerPort int paymentPort;
    @MockitoSpyBean PaymentEvidenceHttpsClient http;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final ConcurrentHashMap<UUID, Instant> leaseByOperation = new ConcurrentHashMap<>();

    @BeforeEach
    void measureHttpsOutsideTransactions() throws Exception {
        doAnswer(call -> {
            var claim = call.<Claim>getArgument(0);
            leaseByOperation.put(claim.deliveryId(), claim.leaseUntil());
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
    void enqueueThroughRealCapture() throws Exception {
        new TransactionTemplate(transactions).executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'owner', 'VND', 500, 0) ON CONFLICT DO NOTHING");
        var wire = new ObjectMapper()
                .readTree(Files.readAllBytes(Path.of(setting("PAYMENT_FIXTURE_REQUEST"))));
        String key = "payment:capture:" + wire.path("obligationId").asText() + ":" + wire.path("attemptId").asText() + ":v1";
        var command = CanonicalCaptureCommand.parse(wire, wire.path("commandId").asText(), "trace", key);
        // Establish the authority connection before timing. The adapter still applies its 750 ms phase cap.
        var authorityTransport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var authority = new PaymentAttemptAuthorityClient(authorityTransport, setting("PAYMENT_ORDER_GATE_ORIGIN"),
                setting("ORDER_INTERNAL_PAYMENT_TOKEN"));
        authority.lookup(command, Duration.ofSeconds(3));
        var capture = new ExperimentalCaptureAttemptAdapter(transactions, replay, authority, captureService);
        long started = System.nanoTime();
        var result = capture.captureAuthenticated(command, phase -> {
            System.out.printf(Locale.ROOT, "Capture %s actual_ms=%.3f remaining_ms=%.3f%n",
                    phase.phase(), millis(phase.elapsedNanos()), millis(phase.remainingNanos()));
            assertThat(phase.remainingNanos()).isPositive();
        });
        double total = millis(System.nanoTime() - started);
        System.out.printf(Locale.ROOT, "Capture adapter warm-authority actual_ms=%.3f%n", total);
        assertThat(total).isLessThanOrEqualTo(4250);
        assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void stopsBeforePersistingLostReceipt() throws Exception {
        doAnswer(call -> {
            try {
                return call.callRealMethod();
            } catch (IOException lost) {
                throw new InterruptedDelivery(lost);
            }
        }).when(http).exchange(any(), any());
        assertThatThrownBy(sender::runOnce).isInstanceOf(InterruptedDelivery.class);
        assertDelivery("IN_FLIGHT", "POST", 1);
        recordPid();
    }

    private static final class InterruptedDelivery extends Error {
        InterruptedDelivery(IOException cause) { super(cause); }
    }

    @Test
    void reclaimsPostInNewJvm() throws Exception {
        assertPreviousSenderExited();
        assertDelivery("IN_FLIGHT", "POST", 1);
        awaitEligible("lease_until", "IN_FLIGHT");
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("DELIVERED", null, 2);
        assertThat(jdbc.queryForObject("SELECT receipt_disposition FROM payment_evidence_delivery WHERE journal_id = ?",
                String.class, journal())).isEqualTo("DUPLICATE");
        assertCompletionLeaseMargins(1);
        recordPid();
    }

    @Test
    void persistsGetAfterLostPostReceipt() throws IOException {
        assertDelivery("PENDING", "POST", 0);
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("PENDING", "GET", 1);
        recordPid();
    }

    @Test
    void resumesPersistedGetInNewJvm() throws Exception {
        assertPreviousSenderExited();
        assertDelivery("PENDING", "GET", 1);
        awaitPersistedDue();
        assertThat(sender.runOnce()).isTrue();
        assertDelivery("DELIVERED", null, 2);
        assertThat(jdbc.queryForObject("SELECT confirmation_source FROM payment_evidence_delivery WHERE journal_id = ?",
                String.class, journal())).isEqualTo("GET");
        assertCompletionLeaseMargins(1);
        recordPid();
    }

    @Test
    void twoWorkersCompleteThroughConcurrentOwnerCallbacks() throws Exception {
        assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
        Files.writeString(Path.of(setting("PAYMENT_DELIVERY_B0_PORT_MARKER")), Integer.toString(paymentPort));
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
                SELECT count(*) FROM payment_evidence_delivery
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
                    SELECT completed_at FROM payment_evidence_delivery WHERE journal_id = ? AND state = 'DELIVERED'
                    """, (row, index) -> row.getObject(1, OffsetDateTime.class).toInstant(), operation);
            var margin = Duration.between(completedAt, leaseUntil);
            assertThat(margin).isPositive();
            System.out.printf(Locale.ROOT, "Sender completion journal_id=%s db_lease_remaining_ms=%.3f%n",
                    operation, millis(margin.toNanos()));
        });
    }

    private void assertDelivery(String state, String action, long count) {
        assertThat(jdbc.queryForMap("""
                SELECT state, next_action, attempt_count FROM payment_evidence_delivery WHERE journal_id = ?
                """, journal()))
                .containsEntry("state", state).containsEntry("next_action", action).containsEntry("attempt_count", count);
    }

    private void awaitPersistedDue() throws InterruptedException {
        awaitEligible("next_attempt_at", "PENDING");
    }

    private void awaitEligible(String timestampColumn, String state) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(18).toNanos();
        while (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT " + timestampColumn + " <= clock_timestamp() FROM payment_evidence_delivery"
                        + " WHERE journal_id = ? AND state = ?", Boolean.class, journal(), state))) {
            assertThat(System.nanoTime() - deadline).as("Persisted delivery became eligible").isNegative();
            Thread.sleep(25);
        }
    }

    private static UUID journal() {
        return UUID.fromString(setting("PAYMENT_DELIVERY_JOURNAL"));
    }

    private static void assertPreviousSenderExited() {
        long previous = Long.parseLong(setting("PAYMENT_PREVIOUS_SENDER_PID"));
        assertThat(ProcessHandle.current().pid()).isNotEqualTo(previous);
        assertThat(ProcessHandle.of(previous).filter(ProcessHandle::isAlive)).isEmpty();
    }

    private static void recordPid() throws IOException {
        Files.writeString(Path.of(setting("PAYMENT_SENDER_PID_MARKER")), Long.toString(ProcessHandle.current().pid()));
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
