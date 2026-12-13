package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
class NotificationWorkerFixtureTests {
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String MIGRATION_PASSWORD = UUID.randomUUID().toString();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("notification_db");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE notification_app LOGIN PASSWORD '" + APP_PASSWORD + "'");
            sql.execute("CREATE ROLE notification_migrator LOGIN PASSWORD '" + MIGRATION_PASSWORD + "'");
            sql.execute("REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC");
            sql.execute("GRANT CONNECT ON DATABASE notification_db TO notification_app");
            sql.execute("GRANT CONNECT, CREATE ON DATABASE notification_db TO notification_migrator");
        }
        properties.add("POSTGRES_HOST", POSTGRES::getHost);
        properties.add("POSTGRES_PORT", POSTGRES::getFirstMappedPort);
        properties.add("NOTIFICATION_DB_USER", () -> "notification_app");
        properties.add("NOTIFICATION_DB_PASSWORD", () -> APP_PASSWORD);
        properties.add("NOTIFICATION_MIGRATION_USER", () -> "notification_migrator");
        properties.add("NOTIFICATION_MIGRATION_PASSWORD", () -> MIGRATION_PASSWORD);
    }

    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;

    @Test
    void fixtureSeedsStableIdentitiesAndDueBoundaryWithRuntimeRole() {
        new ResourceDatabasePopulator(new ClassPathResource("worker/seed-d1.sql")).execute(dataSource);

        assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("notification_app");
        assertThat(jdbc.sql("SELECT count(*) FROM notification.inbox_messages").query(Long.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT notification_id FROM notification.notification_tasks
                WHERE status = 'PENDING' AND attempt_count = 0 AND next_attempt_at <= clock_timestamp()
                ORDER BY next_attempt_at, task_id
                """).query(String.class).list()).containsExactly(
                "notification:65000000-0000-4000-8000-000000000101:OrderConfirmed:internal",
                "notification:65000000-0000-4000-8000-000000000101:OrderConfirmed:mock");
        assertThat(jdbc.sql("""
                SELECT notification_id FROM notification.notification_tasks
                WHERE status = 'PENDING' AND attempt_count = 0 AND next_attempt_at > clock_timestamp()
                """).query(String.class).single())
                .isEqualTo("notification:65000000-0000-4000-8000-000000000101:FutureTest:mock");
        assertThat(jdbc.sql("SELECT count(*) FROM notification.notification_attempts").query(Long.class).single())
                .isZero();

        assertThat(jdbc.sql("""
                SELECT has_table_privilege(current_user, 'notification.notification_tasks', 'DELETE')
                    OR has_table_privilege(current_user, 'notification.notification_tasks', 'TRUNCATE')
                    OR has_table_privilege(current_user, 'notification.notification_attempts', 'DELETE')
                    OR has_table_privilege(current_user, 'notification.notification_attempts', 'TRUNCATE')
                    OR has_table_privilege(current_user, 'notification.notification_quarantine', 'SELECT')
                """).query(Boolean.class).single()).isFalse();
    }
}
