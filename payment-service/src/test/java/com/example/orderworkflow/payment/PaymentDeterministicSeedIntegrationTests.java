package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.flywaydb.core.Flyway;

/** Test-only, isolated deterministic seed; it never creates a ledger/debit. */
class PaymentDeterministicSeedIntegrationTests {
    private static final UUID OBLIGATION = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID ATTEMPT = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static PostgreSQLContainer<?> postgres;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void startDatabase() {
        postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
    }

    @AfterAll
    static void stopDatabase() {
        if (postgres != null) postgres.stop();
    }

    @Test
    void repeatedSeedIsDeterministicAndLeavesOutsideFixtureUnchanged() {
        jdbc.update("INSERT INTO mock_accounts(account_id, principal_id, currency, balance) VALUES ('ACCT-OUTSIDE', 'OWNER-OUTSIDE', 'VND', 77.00)");
        seed();
        var firstAccounts = snapshot("SELECT account_id, principal_id, currency, balance, version FROM mock_accounts ORDER BY account_id");
        var firstObligations = snapshot("SELECT obligation_id, order_id, owner_principal_id, account_id, amount, currency, status, version FROM payment_obligations ORDER BY order_id");
        var firstAttempts = snapshot("SELECT attempt_id, payment_id, obligation_id, ordinal, command_id, intent_id, idempotency_key, payload_hash, status FROM payment_attempts ORDER BY payment_id");

        seed();

        assertThat(snapshot("SELECT account_id, principal_id, currency, balance, version FROM mock_accounts ORDER BY account_id"))
                .isEqualTo(firstAccounts);
        assertThat(snapshot("SELECT obligation_id, order_id, owner_principal_id, account_id, amount, currency, status, version FROM payment_obligations ORDER BY order_id"))
                .isEqualTo(firstObligations);
        assertThat(snapshot("SELECT attempt_id, payment_id, obligation_id, ordinal, command_id, intent_id, idempotency_key, payload_hash, status FROM payment_attempts ORDER BY payment_id"))
                .isEqualTo(firstAttempts);
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts WHERE account_id = 'ACCT-OUTSIDE'", String.class))
                .isEqualTo("77.00");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
    }

    private void seed() {
        jdbc.update("INSERT INTO mock_accounts(account_id, principal_id, currency, balance) VALUES ('ACCT-SEED', 'OWNER-SEED', 'VND', 150.00) ON CONFLICT (account_id) DO NOTHING");
        jdbc.update("INSERT INTO payment_obligations(obligation_id, order_id, owner_principal_id, account_id, amount, currency, status) VALUES (?, 'ORDER-SEED', 'OWNER-SEED', 'ACCT-SEED', 25.00, 'VND', 'ACTIVE') ON CONFLICT (obligation_id) DO NOTHING", OBLIGATION);
        jdbc.update("INSERT INTO payment_attempts(attempt_id, payment_id, obligation_id, ordinal, command_id, intent_id, idempotency_key, payload_hash, hash_schema_version, amount, currency, status) VALUES (?, 'PAYMENT-SEED', ?, 1, ?, ?, 'payment:capture:seed:v1', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'canonical-v1', 25.00, 'VND', 'IN_PROGRESS') ON CONFLICT (attempt_id) DO NOTHING", ATTEMPT, OBLIGATION, UUID.fromString("33333333-3333-4333-8333-333333333333"), UUID.fromString("44444444-4444-4444-8444-444444444444"));
    }

    private List<Map<String, Object>> snapshot(String sql) {
        return jdbc.queryForList(sql);
    }
}
