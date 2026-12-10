package com.example.orderworkflow.notification.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.management.ManagementFactory;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.management.ObjectName;
import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.orderworkflow.notification.NotificationApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
class WorkerPostgresTests {
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String MIGRATION_PASSWORD = UUID.randomUUID().toString();
    private static final UUID FIRST_TASK = UUID.fromString("65000000-0000-4000-8000-000000000201");
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final WorkerRetryPolicy POLICY = new WorkerRetryPolicy(
            List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8),
                    Duration.ofSeconds(16), Duration.ofSeconds(32), Duration.ofSeconds(60)), Duration.ofSeconds(60));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("notification_db");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry properties) throws SQLException {
        admin("""
                CREATE ROLE notification_app LOGIN PASSWORD '%s';
                CREATE ROLE notification_migrator LOGIN PASSWORD '%s';
                REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC;
                GRANT CONNECT ON DATABASE notification_db TO notification_app;
                GRANT CONNECT, CREATE ON DATABASE notification_db TO notification_migrator;
                """.formatted(APP_PASSWORD, MIGRATION_PASSWORD));
        properties.add("POSTGRES_HOST", POSTGRES::getHost);
        properties.add("POSTGRES_PORT", POSTGRES::getFirstMappedPort);
        properties.add("NOTIFICATION_DB_USER", () -> "notification_app");
        properties.add("NOTIFICATION_DB_PASSWORD", () -> APP_PASSWORD);
        properties.add("NOTIFICATION_MIGRATION_USER", () -> "notification_migrator");
        properties.add("NOTIFICATION_MIGRATION_PASSWORD", () -> MIGRATION_PASSWORD);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Beans {
        @Bean
        WorkerRepository repository(JdbcClient jdbc) {
            return new WorkerRepository(jdbc);
        }

        @Bean
        NotificationProvider provider(JdbcClient jdbc) {
            return new ReceiptNotificationProvider(jdbc);
        }
    }

    @Autowired WorkerRepository repository;
    @Autowired NotificationProvider provider;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;

    @BeforeEach
    void seed() throws SQLException {
        admin("""
                TRUNCATE notification.notification_provider_receipts, notification.notification_attempts,
                    notification.notification_tasks, notification.inbox_messages;
                """);
        new ResourceDatabasePopulator(new ClassPathResource("worker/seed-d1.sql")).execute(dataSource);
    }

    @Test
    void competingClaimsAndReceiptsUseSeparatePostgresTransactions() throws Exception {
        var claims = compete(() -> repository.claim(POLICY, LEASE).orElseThrow());
        assertThat(claims).extracting(WorkerRepository.Claim::taskId).doesNotHaveDuplicates();
        assertThat(repository.claim(POLICY, LEASE)).isEmpty();
        var claim = claims.get(0);
        var receipts = compete(() -> provider.send(claim.notificationId(), claim.snapshot()));
        assertThat(receipts.get(0).state()).isEqualTo(NotificationProvider.State.SENT);
        assertThat(receipts.get(0)).isEqualTo(receipts.get(1));
        assertThat(provider.send(claim.notificationId(), "{}").state()).isEqualTo(NotificationProvider.State.FAILED);
        assertThat(provider.query(claim.notificationId(), claim.snapshot())).isEqualTo(receipts.get(0));
        assertThat(jdbc.sql("SELECT count(*) FROM notification.notification_provider_receipts").query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    void rollbackClaimAndCompletionChangesTogether() throws Exception {
        admin("""
                CREATE FUNCTION notification.test_fault() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'test rollback'; END;
                $$;
                CREATE TRIGGER test_fault BEFORE INSERT ON notification.notification_attempts
                FOR EACH ROW EXECUTE FUNCTION notification.test_fault();
                """);
        try {
            assertThatThrownBy(() -> repository.claim(POLICY, LEASE)).isInstanceOf(DataAccessException.class);
            assertThat(status(FIRST_TASK)).isEqualTo("PENDING");
            assertThat(countAttempts(FIRST_TASK)).isZero();
        } finally {
            admin("DROP TRIGGER test_fault ON notification.notification_attempts");
        }
        var claim = claimFirst();
        admin("""
                CREATE TRIGGER test_fault BEFORE UPDATE ON notification.notification_tasks
                FOR EACH ROW EXECUTE FUNCTION notification.test_fault();
                """);
        try {
            assertThatThrownBy(() -> repository.complete(claim, WorkerRepository.Outcome.SENT, UUID.randomUUID()))
                    .isInstanceOf(DataAccessException.class);
            assertThat(status(FIRST_TASK)).isEqualTo("SENDING");
            assertThat(jdbc.sql("SELECT outcome FROM notification.notification_attempts WHERE task_id = :id")
                    .param("id", FIRST_TASK).query(String.class).optional()).isEmpty();
        } finally {
            admin("DROP TRIGGER test_fault ON notification.notification_tasks; DROP FUNCTION notification.test_fault()");
        }
    }

    @Test
    void staleTokenAndExpiredLeaseCannotOverwriteEitherRow() throws Exception {
        var claim = claimFirst();
        var wrong = new WorkerRepository.Claim(claim.taskId(), UUID.randomUUID(), claim.attempt(),
                claim.notificationId(), claim.snapshot(), false, claim.eventId());
        assertThat(repository.complete(wrong, WorkerRepository.Outcome.FAILED, null)).isFalse();
        expire(FIRST_TASK);
        assertThat(repository.complete(claim, WorkerRepository.Outcome.FAILED, null)).isFalse();
        assertThat(status(FIRST_TASK)).isEqualTo("SENDING");
        assertThat(countAttempts(FIRST_TASK)).isEqualTo(1);
        assertThat(repository.recoverExpired()).contains(new WorkerRepository.Recovery(
                claim.taskId(), claim.eventId(), 1));
        assertThat(status(FIRST_TASK)).isEqualTo("UNKNOWN");
        makeDue(FIRST_TASK);
        var current = claimFirst();
        assertThat(current.attempt()).isEqualTo(2);
        assertThat(current.token()).isNotEqualTo(claim.token());
        var receipt = provider.send(current.notificationId(), current.snapshot()).receipt();
        assertThat(repository.complete(current, WorkerRepository.Outcome.SENT, receipt)).isTrue();
        assertThat(repository.complete(claim, WorkerRepository.Outcome.FAILED, null)).isFalse();
        assertThat(status(FIRST_TASK)).isEqualTo("SENT");
        assertThat(jdbc.sql("SELECT outcome FROM notification.notification_attempts WHERE task_id = :id ORDER BY sequence_no")
                .param("id", FIRST_TASK).query(String.class).list()).containsExactly("UNKNOWN", "SENT");
    }

    @Test
    void recoversBeforeEffectAndAfterEffectBeforeMarkWithSameIdentity() throws Exception {
        // Abandon T1 on the first task before send, and on the second after independent provider commit.
        var before = claimFirst();
        var after = repository.claim(POLICY, LEASE).orElseThrow();
        UUID existingReceipt = provider.send(after.notificationId(), after.snapshot()).receipt();
        expire(before.taskId());
        expire(after.taskId());
        var restarted = new NotificationTaskWorker(repository, provider, POLICY, LEASE, 1);
        assertThat(restarted.processOne()).isTrue();
        assertThat(restarted.processOne()).isTrue();
        assertThat(status(before.taskId())).isEqualTo("UNKNOWN");
        assertThat(status(after.taskId())).isEqualTo("UNKNOWN");
        makeDue(before.taskId());
        makeDue(after.taskId());
        assertThat(restarted.processOne()).isTrue();
        assertThat(restarted.processOne()).isTrue();
        assertThat(status(before.taskId())).isEqualTo("SENT");
        assertThat(status(after.taskId())).isEqualTo("SENT");
        assertThat(provider.query(after.notificationId(), after.snapshot()).receipt()).isEqualTo(existingReceipt);
        assertThat(jdbc.sql("SELECT count(*) FROM notification.notification_provider_receipts").query(Long.class).single())
                .isEqualTo(2);
    }

    @Test
    void ambiguousQueryKeepsUnknownWithoutSending() throws Exception {
        var claim = claimFirst();
        expire(claim.taskId());
        repository.recoverExpired();
        makeDue(claim.taskId());
        var unresolved = new NotificationProvider() {
            @Override
            public Result send(String id, String snapshot) {
                throw new AssertionError("Unresolved query must not send");
            }

            @Override
            public Result query(String id, String snapshot) {
                assertThat(id).isEqualTo(claim.notificationId());
                return new Result(State.UNKNOWN, null);
            }
        };
        assertThat(new NotificationTaskWorker(repository, unresolved, POLICY, LEASE, 1).processOne()).isTrue();
        assertThat(status(claim.taskId())).isEqualTo("UNKNOWN");
        assertThat(countAttempts(claim.taskId())).isEqualTo(2);
    }

    @Test
    void retryScheduleSurvivesAttemptEightRecoveryAndPolicyChange() throws Exception {
        for (int attempt = 1; attempt <= 7; attempt++) {
            var claim = claimFirst();
            assertThat(claim.attempt()).isEqualTo(attempt);
            assertThat(repository.complete(claim, WorkerRepository.Outcome.RETRYABLE_FAILURE, null)).isTrue();
            assertThat(due(claim.taskId())).isAfterOrEqualTo(retryFloor(claim.taskId(), attempt));
            makeDue(claim.taskId());
        }
        var eighth = claimFirst();
        assertThat(eighth.attempt()).isEqualTo(8);
        OffsetDateTime persisted = retryFloor(eighth.taskId(), 8);
        expire(eighth.taskId());
        var reduced = new WorkerRetryPolicy(POLICY.backoff(), Duration.ofSeconds(5));
        assertThat(new NotificationTaskWorker(repository, provider, reduced, LEASE, 1).processOne()).isTrue();
        assertThat(due(eighth.taskId())).isEqualTo(persisted);
        assertThat(repository.backlog().background()).isEqualTo(1);
        makeDue(eighth.taskId());
        var ninth = repository.claim(reduced, LEASE).orElseThrow();
        assertThat(ninth.attempt()).isEqualTo(9);
        assertThat(ninth.notificationId()).isEqualTo(eighth.notificationId());
        assertThat(repository.complete(ninth, WorkerRepository.Outcome.UNKNOWN, null)).isTrue();
        assertThat(due(ninth.taskId())).isAfterOrEqualTo(retryFloor(ninth.taskId(), 9));
    }

    @Test
    void historicalNullIsHeldAndDoesNotStarveNewWork() throws Exception {
        admin("""
                UPDATE notification.notification_tasks SET status = 'SENDING', attempt_count = 1,
                    started_at = clock_timestamp(), next_attempt_at = NULL,
                    lease_until = clock_timestamp() - interval '1 second', claim_token = gen_random_uuid()
                WHERE task_id = '65000000-0000-4000-8000-000000000201';
                INSERT INTO notification.notification_attempts (task_id, sequence_no, started_at)
                VALUES ('65000000-0000-4000-8000-000000000201', 1, clock_timestamp());
                """);
        assertThat(repository.recoverExpired()).isEmpty();
        assertThat(repository.backlog().historicalHold()).isEqualTo(1);
        assertThat(status(FIRST_TASK)).isEqualTo("SENDING");
        assertThat(countAttempts(FIRST_TASK)).isEqualTo(1);
        assertThat(repository.claim(POLICY, LEASE).orElseThrow().taskId()).isNotEqualTo(FIRST_TASK);
    }

    @Test
    void runtimeCannotOverwriteIdentityOrProviderAndAttemptEvidence() {
        for (String sql : List.of(
                "UPDATE notification.notification_tasks SET notification_id = notification_id",
                "UPDATE notification.notification_tasks SET payload_snapshot = '{}'::jsonb",
                "UPDATE notification.notification_tasks SET result = '{}'::jsonb",
                "UPDATE notification.notification_attempts SET retry_not_before = NULL",
                "UPDATE notification.notification_attempts SET sequence_no = 1",
                "UPDATE notification.notification_provider_receipts SET snapshot_fingerprint = repeat('a', 64)",
                "TRUNCATE notification.notification_attempts",
                "DELETE FROM notification.notification_tasks",
                "DELETE FROM notification.notification_provider_receipts",
                "SELECT * FROM notification.notification_quarantine")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class)
                    .satisfies(error -> assertThat(((SQLException) error.getCause()).getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    void springProfileRunsActualScheduledWorkerAndKeepsProductionOff() throws Exception {
        String[] properties = {
            "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "--spring.datasource.username=notification_app",
            "--spring.datasource.password=" + APP_PASSWORD,
            "--spring.flyway.user=notification_migrator",
            "--spring.flyway.password=" + MIGRATION_PASSWORD,
            "--spring.jmx.enabled=true",
            "--notification.worker.enabled=true",
            "--notification.worker.poll-interval=100ms",
            "--notification.worker.lease=30s"
        };
        try (var production = new SpringApplicationBuilder(NotificationApplication.class)
                .profiles("production", "test").run(properties)) {
            assertThat(production.getBeansOfType(NotificationTaskWorker.class)).isEmpty();
        }
        try (var test = new SpringApplicationBuilder(NotificationApplication.class)
                .profiles("test").run(properties)) {
            assertThat(test.getBeansOfType(NotificationTaskWorker.class)).hasSize(1);
            var metrics = new ObjectName("com.example.orderworkflow.notification:type=TaskWorker");
            assertThat(ManagementFactory.getPlatformMBeanServer().getAttribute(metrics, "Recoveries"))
                    .isEqualTo(0L);
            for (int count = 0; count < 40 && !"SENT".equals(status(FIRST_TASK)); count++) {
                Thread.sleep(100);
            }
            assertThat(status(FIRST_TASK)).isEqualTo("SENT");
            assertThat(provider.query("notification:65000000-0000-4000-8000-000000000101:OrderConfirmed:internal",
                    jdbc.sql("SELECT payload_snapshot::text FROM notification.notification_tasks WHERE task_id = :id")
                            .param("id", FIRST_TASK).query(String.class).single()).state())
                    .isEqualTo(NotificationProvider.State.SENT);
        }
    }

    @Test
    void validatesTheSevenMainIntervalsAndBackgroundDelay() {
        assertThatThrownBy(() -> new WorkerRetryPolicy(List.of(Duration.ofSeconds(1)), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkerRetryPolicy(POLICY.backoff(), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void upgradesV003WithoutRewritingRowsOrKeepingResultWrite() throws SQLException {
        admin("CREATE DATABASE notification_upgrade OWNER notification_migrator");
        String url = POSTGRES.getJdbcUrl().replace("/notification_db", "/notification_upgrade");
        var config = Flyway.configure().dataSource(url, "notification_migrator", MIGRATION_PASSWORD)
                .defaultSchema("notification");
        config.target("3").load().migrate();
        var runtime = new DriverManagerDataSource(url, "notification_app", APP_PASSWORD);
        new ResourceDatabasePopulator(new ClassPathResource("worker/seed-d1.sql")).execute(runtime);
        JdbcClient upgraded = JdbcClient.create(runtime);
        upgraded.sql("""
                UPDATE notification.notification_tasks SET result = '{"legacy":true}'::jsonb
                """)
                .update();
        String original = upgraded.sql("SELECT to_jsonb(t)::text FROM notification.notification_tasks t WHERE task_id = :id")
                .param("id", FIRST_TASK).query(String.class).single();
        Flyway.configure().dataSource(url, "notification_migrator", MIGRATION_PASSWORD)
                .defaultSchema("notification").load().migrate();
        assertThat(upgraded.sql("SELECT to_jsonb(t)::text FROM notification.notification_tasks t WHERE task_id = :id")
                .param("id", FIRST_TASK).query(String.class).single()).isEqualTo(original);
        assertThatThrownBy(() -> upgraded.sql("UPDATE notification.notification_tasks SET result = NULL").update())
                .isInstanceOf(DataAccessException.class)
                .satisfies(error -> assertThat(((SQLException) error.getCause()).getSQLState()).isEqualTo("42501"));
        assertThat(upgraded.sql("SELECT count(*) FROM notification.notification_provider_receipts")
                .query(Long.class).single()).isZero();
    }

    private WorkerRepository.Claim claimFirst() {
        var claim = repository.claim(POLICY, LEASE).orElseThrow();
        assertThat(claim.taskId()).isEqualTo(FIRST_TASK);
        return claim;
    }

    private String status(UUID id) {
        return jdbc.sql("SELECT status FROM notification.notification_tasks WHERE task_id = :id")
                .param("id", id).query(String.class).single();
    }

    private long countAttempts(UUID id) {
        return jdbc.sql("SELECT count(*) FROM notification.notification_attempts WHERE task_id = :id")
                .param("id", id).query(Long.class).single();
    }

    private OffsetDateTime due(UUID id) {
        return jdbc.sql("SELECT next_attempt_at FROM notification.notification_tasks WHERE task_id = :id")
                .param("id", id).query(OffsetDateTime.class).single();
    }

    private OffsetDateTime retryFloor(UUID id, int attempt) {
        return jdbc.sql("""
                SELECT retry_not_before FROM notification.notification_attempts WHERE task_id = :id AND sequence_no = :seq
                """).param("id", id).param("seq", attempt).query(OffsetDateTime.class).single();
    }

    private void expire(UUID task) {
        jdbc.sql("UPDATE notification.notification_tasks SET lease_until = clock_timestamp() - interval '1 second' WHERE task_id = :id")
                .param("id", task).update();
    }

    private void makeDue(UUID task) {
        jdbc.sql("UPDATE notification.notification_tasks SET next_attempt_at = clock_timestamp() - interval '1 hour' WHERE task_id = :id")
                .param("id", task).update();
    }

    private static void admin(String statements) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var sql = connection.createStatement()) {
            sql.execute(statements);
        }
    }

    private static <T> List<T> compete(Callable<T> action) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            Callable<T> contender = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return action.call();
            };
            var results = pool.invokeAll(List.of(contender, contender), 15, TimeUnit.SECONDS);
            return List.of(results.get(0).get(), results.get(1).get());
        } finally {
            pool.shutdownNow();
        }
    }
}
