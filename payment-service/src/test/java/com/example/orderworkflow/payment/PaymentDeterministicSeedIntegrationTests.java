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
        var outsideBefore = snapshot("SELECT * FROM mock_accounts WHERE account_id = 'ACCT-OUTSIDE'");
        seed();
        var firstAccounts = snapshot("SELECT * FROM mock_accounts ORDER BY account_id");
        var firstObligations = snapshot("SELECT * FROM payment_obligations ORDER BY order_id");
        var firstAttempts = snapshot("SELECT * FROM payment_attempts ORDER BY payment_id");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM mock_accounts WHERE account_id = 'ACCT-SEED' AND principal_id = 'OWNER-SEED' AND currency = 'VND' AND balance = 150.00 AND version = 0", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_obligations WHERE obligation_id = ? AND order_id = 'ORDER-SEED' AND owner_principal_id = 'OWNER-SEED' AND account_id = 'ACCT-SEED' AND amount = 25.00 AND currency = 'VND' AND status = 'ACTIVE' AND successful_attempt_id IS NULL", Integer.class, OBLIGATION)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts WHERE attempt_id = ? AND payment_id = 'PAYMENT-SEED' AND obligation_id = ? AND ordinal = 1 AND command_id = '33333333-3333-4333-8333-333333333333' AND intent_id = '44444444-4444-4444-8444-444444444444' AND idempotency_key = 'payment:capture:seed:v1' AND payload_hash = repeat('a', 64) AND hash_schema_version = 'canonical-v1' AND amount = 25.00 AND currency = 'VND' AND status = 'IN_PROGRESS' AND debit_evidence IS NULL", Integer.class, ATTEMPT, OBLIGATION)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts WHERE account_id = 'ACCT-OUTSIDE'", String.class)).isEqualTo("77.00");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mock_accounts", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_obligations", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isEqualTo(1);
        assertThat(snapshot("SELECT * FROM mock_accounts WHERE account_id = 'ACCT-OUTSIDE'")).isEqualTo(outsideBefore);

        seed();

        assertThat(snapshot("SELECT * FROM mock_accounts ORDER BY account_id"))
                .isEqualTo(firstAccounts);
        assertThat(snapshot("SELECT * FROM payment_obligations ORDER BY order_id"))
                .isEqualTo(firstObligations);
        assertThat(snapshot("SELECT * FROM payment_attempts ORDER BY payment_id"))
                .isEqualTo(firstAttempts);
        assertThat(snapshot("SELECT * FROM mock_accounts WHERE account_id = 'ACCT-OUTSIDE'")).isEqualTo(outsideBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mock_accounts", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_obligations", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isEqualTo(1);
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
