package com.example.orderworkflow.order.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.service.OrderStateMachine;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false", "spring.datasource.hikari.connection-timeout=500",
        "spring.datasource.hikari.data-source-properties.socketTimeout=7", "spring.datasource.hikari.maximum-pool-size=3"})
class TtlTransactionBudgetIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired OrderStateMachine machine;
    @Autowired javax.sql.DataSource dataSource;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void heldCanonicalLockTimesOutAndNextCandidateProgresses(boolean takeover) throws Exception {
        String blocked = seedOrder();
        String eligible = seedOrder();
        var previous = takeover ? machine.claimExpiredWithAuthority(blocked) : null;
        if (takeover) {
            jdbc.update("""
                    UPDATE sagas SET claimed_at=clock_timestamp()-interval '30 seconds',
                        lease_until=clock_timestamp() WHERE order_id=?
                    """, blocked);
        }
        var budget = new TtlTransactionBudget(Duration.ofSeconds(5), Duration.ofSeconds(1));
        var worker = Executors.newSingleThreadExecutor();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                // Holding Saga tests the second canonical lock, after the Order lock was acquired.
                jdbc.queryForObject("SELECT generation FROM sagas WHERE order_id=? FOR UPDATE", Long.class, blocked);
                var elapsed = worker.submit(() -> {
                    long start = System.nanoTime();
                    assertThatThrownBy(() -> budget.run(() -> takeover
                            ? machine.takeOverExpiredWithAuthority(blocked, previous.token(), previous.generation())
                            : machine.claimExpiredWithAuthority(blocked)))
                            .hasStackTraceContaining("lock timeout");
                    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    assertThat(budget.run(() -> machine.claimExpiredWithAuthority(eligible))).isNotNull();
                    return millis;
                });
                try {
                    long millis = elapsed.get(4, TimeUnit.SECONDS);
                    assertThat(millis).isBetween(800L, 2500L);
                    System.out.println("TTL held Saga lock " + (takeover ? "takeover" : "claim") + ": " + millis + " ms");
                } catch (Exception ex) {
                    throw new AssertionError(ex);
                }
                assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, blocked))
                        .isEqualTo(takeover ? "EXPIRING" : "PENDING");
                assertThat(jdbc.queryForObject("SELECT generation FROM sagas WHERE order_id=?", Long.class, blocked))
                        .isEqualTo(takeover ? previous.generation() : 0L);
            });
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void measuresFixturePoolWaitAndConnectionReturn() throws Exception {
        try (var first = dataSource.getConnection(); var second = dataSource.getConnection();
                var third = dataSource.getConnection()) {
            long start = System.nanoTime();
            assertThatThrownBy(dataSource::getConnection).isInstanceOf(java.sql.SQLTransientConnectionException.class);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(elapsed).isBetween(350L, 1500L);
            System.out.println("TTL fixture pool wait: " + elapsed + " ms");
        }
        long start = System.nanoTime();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isOne();
        System.out.println("TTL fixture reused connection/query/return: "
                + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms");
    }

    @Test
    void measuresConfiguredSocketReadTimeoutAndPoolRecovery() {
        long start = System.nanoTime();
        assertThatThrownBy(() -> jdbc.queryForList("SELECT pg_sleep(9)"))
                .hasStackTraceContaining("Read timed out");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsed).isBetween(6500L, 8500L);
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isOne();
        System.out.println("TTL fixture JDBC socket timeout: " + elapsed + " ms");
    }

    private String seedOrder() {
        String id = "ord-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                  correlation_id,created_at,updated_at,expire_at)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,clock_timestamp()-interval '30 minutes',
                  clock_timestamp(),clock_timestamp()-interval '1 minute')
                """, id, "res-" + id, id);
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (?,?,'RUNNING','SUCCESS')",
                UUID.randomUUID(), id);
        return id;
    }

    @Test
    void appliesDecreasingServerBudgetAndDoesNotLeakAfterCommit() {
        var scoped = TtlTransactionBudget.scopedJdbc(jdbc);
        var tx = new TransactionTemplate(transactions);
        tx.setTimeout(5);
        var budget = new TtlTransactionBudget(Duration.ofSeconds(5), Duration.ofSeconds(1));
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
        long start = System.nanoTime();
        budget.run(() -> tx.execute(status -> {
            long first = scoped.queryForObject("""
                    SELECT (extract(epoch FROM current_setting('statement_timeout')::interval)*1000)::bigint
                    """, Long.class);
            scoped.queryForList("SELECT pg_sleep(0.25)");
            long second = scoped.queryForObject("""
                    SELECT (extract(epoch FROM current_setting('statement_timeout')::interval)*1000)::bigint
                    """, Long.class);
            assertThat(first).isBetween(1L, 4900L);
            assertThat(second).isBetween(1L, first - 200);
            assertThat(scoped.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("1s");
            return null;
        }));
        System.out.println("TTL fixture transaction including commit and cleanup: "
                + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("0");
    }

    @Test
    void sequentialStatementsShareDeadlineAndRollback() {
        var scoped = TtlTransactionBudget.scopedJdbc(jdbc);
        var tx = new TransactionTemplate(transactions);
        tx.setTimeout(5);
        var budget = new TtlTransactionBudget(Duration.ofMillis(900), Duration.ofSeconds(1));
        long start = System.nanoTime();
        assertThatThrownBy(() -> budget.run(() -> tx.execute(status -> {
            scoped.update("""
                    INSERT INTO users(principal_id,username,password_hash,status)
                    VALUES ('ttl-budget-test','ttl-budget-test','unused','ACTIVE')
                    """);
            scoped.queryForList("SELECT pg_sleep(0.45)");
            scoped.queryForList("SELECT pg_sleep(0.45)");
            return null;
        }))).isInstanceOf(DataAccessException.class);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsed).isBetween(450L, 2500L);
        System.out.println("TTL cumulative SQL timeout and rollback: " + elapsed + " ms");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE principal_id='ttl-budget-test'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
    }
}
