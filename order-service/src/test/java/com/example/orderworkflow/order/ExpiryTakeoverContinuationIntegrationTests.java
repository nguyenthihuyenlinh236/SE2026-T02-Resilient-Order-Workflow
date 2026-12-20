package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;

import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.jdbc.Sql;
import org.junit.jupiter.params.provider.EnumSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.TtlTransactionBudget;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.Outcome;
import com.example.orderworkflow.order.service.ExpiryTakeoverContinuation;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.example.orderworkflow.order.service.ExpiringCandidateScanner;
import com.example.orderworkflow.order.service.ExpiryCompensationContinuation;
import com.example.orderworkflow.order.service.TtlCandidateScanner;
import com.example.orderworkflow.order.service.TtlWorkerTestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class ExpiryTakeoverContinuationIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired TtlCandidateScanner pending;
    @Autowired ExpiringCandidateScanner expiring;
    @Autowired ExpiryCompensationContinuation initial;
    @Autowired OrderStateMachine machine;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired OrderStateRepository orders;
    @Autowired ExpiryTakeoverContinuation adapter;
    @Autowired PlatformTransactionManager transactions;
    @Autowired OrderEvidenceIntake intake;
    @Autowired ObjectMapper json;
    @MockitoSpyBean CompensationContinuationCoordinator continuation;

    @Test
    void passesExactCommittedReplacementAuthorityToOneTickAndDoesNotDuplicateIntent() {
        var f = order();
        var holder = persistence.initialClaim(f.id(), Duration.ofSeconds(30)).orElseThrow();
        historicalInventory(f, holder, "RESERVE");
        var previous = enterExpiry(f, holder);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(invocation.<Claim>getArgument(1)).isEqualTo(currentClaim(f));
            assertThat(status(f)).isEqualTo("EXPIRING");
            assertThat(persistedBranch(f)).isEqualTo("EXPIRY");
            assertThat(invocation.<Optional<?>>getArgument(3)).isEmpty();
            return invocation.callRealMethod();
        }).when(continuation).tick(eq(f.id()), any(), eq(ContinuationBranch.EXPIRY), any());

        var claimed = run(f, previous).orElseThrow();
        assertThat(claimed.claim()).isEqualTo(currentClaim(f));
        assertThat(claimed.claim().token()).isNotEqualTo(previous.token());
        assertThat(claimed.claim().generation()).isEqualTo(previous.generation() + 1);
        assertThat(claimed.continuation().outcome()).isEqualTo(Outcome.INTENT_CREATED);
        assertThat(claimed.continuation().materialization().createdIntent().operation()).isEqualTo("CANCEL");
        assertThat(run(f, previous)).isEmpty();
        assertThat(run(f, claimed.claim())).isEmpty();
        verify(continuation).tick(f.id(), claimed.claim(), ContinuationBranch.EXPIRY, Optional.empty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_intents WHERE saga_id=? AND operation='CANCEL'",
                Integer.class, f.saga())).isOne();
        assertThat(outbox(f)).isZero();
    }

    @Test
    void samplesDatabaseClockAfterTheOrderLockAndGrantsExactlyOneNewLease() throws Exception {
        var f = order();
        var previous = enterExpiry(f);
        jdbc.update("UPDATE sagas SET lease_until=clock_timestamp()+interval '1 hour' WHERE saga_id=?", f.saga());
        var worker = Executors.newSingleThreadExecutor();
        try {
            var takeover = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.queryForObject("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", String.class, f.id());
                var waiting = worker.submit(() -> machine.takeOverExpiredWithAuthority(
                        f.id(), previous.token(), previous.generation()));
                // Observe the competing session blocked on our row instead of sleeping until the lease expires.
                org.awaitility.Awaitility.await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() -> {
                    jdbc.execute("SELECT pg_stat_clear_snapshot()");
                    return jdbc.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                                WHERE pg_backend_pid()=ANY(pg_blocking_pids(pid))
                                  AND query LIKE 'SELECT order_id FROM orders WHERE order_id=%FOR UPDATE')
                            """, Boolean.class);
                });
                jdbc.update("UPDATE sagas SET lease_until=clock_timestamp() WHERE saga_id=?", f.saga());
                return waiting;
            });
            var winner = takeover.get(10, TimeUnit.SECONDS);
            assertThat(winner).isEqualTo(currentClaim(f));
            assertThat(winner.generation()).isEqualTo(previous.generation() + 1);
            Instant claimedAt = jdbc.queryForObject("SELECT claimed_at FROM sagas WHERE saga_id=?",
                    OffsetDateTime.class, f.saga()).toInstant();
            assertThat(winner.leaseUntil()).isEqualTo(claimedAt.plusSeconds(30));
        } finally {
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIVE", "STALE_TOKEN", "STALE_GENERATION", "TERMINAL", "NON_EXPIRING",
            "NON_EXPIRY", "NON_CLAIMABLE"})
    void denialPreservesDatabaseAuthorityAndNeverCallsContinuation(String reason) {
        var f = order();
        var previous = enterExpiry(f);
        switch (reason) {
            case "LIVE" -> jdbc.update("UPDATE sagas SET lease_until=clock_timestamp()+interval '1 hour' WHERE saga_id=?",
                    f.saga());
            case "TERMINAL" -> jdbc.update("""
                    UPDATE orders SET status='EXPIRED', expired_at=clock_timestamp(), terminal_at=clock_timestamp()
                    WHERE order_id=?
                    """, f.id());
            case "NON_EXPIRING" -> jdbc.update("UPDATE orders SET status='PENDING' WHERE order_id=?", f.id());
            case "NON_EXPIRY" -> jdbc.update("UPDATE sagas SET branch='FAILURE' WHERE saga_id=?", f.saga());
            case "NON_CLAIMABLE" -> jdbc.update("""
                    UPDATE sagas SET status='COMPLETED', completed_at=clock_timestamp() WHERE saga_id=?
                    """, f.saga());
            default -> { }
        }
        var before = currentClaim(f);
        var orderStatus = status(f);
        var branch = persistedBranch(f);
        assertThat(adapter.run(f.id(), "STALE_TOKEN".equals(reason) ? UUID.randomUUID() : previous.token(),
                "STALE_GENERATION".equals(reason) ? previous.generation() - 1 : previous.generation())).isEmpty();
        assertThat(currentClaim(f)).isEqualTo(before);
        assertThat(status(f)).isEqualTo(orderStatus);
        assertThat(persistedBranch(f)).isEqualTo(branch);
        assertThat(outbox(f)).isZero();
        verifyNoInteractions(continuation);
    }

    @Test
    void concurrentTakeoversProduceOneWinnerAndFenceTheFormerHolder() throws Exception {
        var f = order();
        var previous = enterExpiry(f);
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<Optional<ExpiryTakeoverContinuation.ClaimedTick>> task = () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("No concurrent start");
            return run(f, previous);
        };
        try {
            var first = pool.submit(task);
            var second = pool.submit(task);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.stream.Stream.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))
                    .flatMap(Optional::stream).map(ExpiryTakeoverContinuation.ClaimedTick::claim).toList())
                    .containsExactly(currentClaim(f));
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
        assertThat(currentClaim(f).generation()).isEqualTo(previous.generation() + 1);
        assertThatThrownBy(() -> machine.recordRefund(f.id(), previous.token(), previous.generation(),
                "stale", "SUCCEEDED", true)).hasMessage("Refund result is stale");
        assertThat(machine.expire(f.id(), previous.token(), previous.generation()))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
        assertThat(outbox(f)).isZero();
    }

    @Test
    void rejectsAmbientTransactionsAndPreservesBothLegacyApis() {
        var f = order();
        var previous = enterExpiry(f);
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status ->
                assertThatThrownBy(() -> run(f, previous)).isInstanceOf(IllegalTransactionStateException.class));
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                machine.takeOverExpiredWithAuthority(f.id(), previous.token(), previous.generation())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("requires its own");
        assertThat(currentClaim(f)).isEqualTo(previous);
        verifyNoInteractions(continuation);

        assertThat(machine.takeOverExpired(f.id(), previous.token(), previous.generation()))
                .isNotNull().isEqualTo(currentClaim(f).token());
        assertThat(machine.takeOverExpired(f.id(), previous.token(), previous.generation())).isNull();
        expireLease(f);
        var observed = currentClaim(f);
        var next = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            assertThat(orders.takeOverExpired(f.id(), observed.token(), observed.generation(), next,
                    Duration.ofSeconds(30))).isOne();
            assertThat(orders.takeOverExpired(f.id(), observed.token(), observed.generation(), UUID.randomUUID(),
                    Duration.ofSeconds(30))).isZero();
        });
        assertThat(currentClaim(f).token()).isEqualTo(next);
        assertThat(currentClaim(f).generation()).isEqualTo(observed.generation() + 1);
    }

    @Test
    void unresolvedCommitSurvivesTakeoverAndBlocksTerminal() {
        var f = order();
        var holder = persistence.initialClaim(f.id(), Duration.ofSeconds(30)).orElseThrow();
        var commit = historicalInventory(f, holder, "COMMIT");
        var previous = enterExpiry(f, holder);
        var result = run(f, previous).orElseThrow().continuation();
        assertThat(result.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(result.materialization().decision().reason()).isEqualTo("COMMIT_UNRESOLVED");
        assertThat(jdbc.queryForObject("SELECT status FROM saga_intents WHERE intent_id=?", String.class, commit.id()))
                .isEqualTo("DISPATCH_AUTHORIZED");
        assertThat(status(f)).isEqualTo("EXPIRING");
        assertThat(outbox(f)).isZero();
    }

    @Test
    void inProgressCaptureRemainsUnresolvedAfterTakeover() {
        var f = order();
        jdbc.update("UPDATE orders SET capture_status='IN_PROGRESS' WHERE order_id=?", f.id());
        var previous = enterExpiry(f);
        var result = run(f, previous).orElseThrow().continuation();
        assertThat(result.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(result.materialization().decision().reason()).isEqualTo("CAPTURE_UNRESOLVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_intents WHERE saga_id=?", Integer.class, f.saga()))
                .isZero();
        assertThat(outbox(f)).isZero();
    }

    @Test
    void exhaustionHoldBlocksEvenAnOtherwiseTerminalEligibleOrder() throws Exception {
        var f = order();
        var previous = readyForTerminal(f);
        // Persist the historical exhaustion state produced by the existing retry checkpoint.
        jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE saga_id=?", f.saga());
        var result = run(f, previous).orElseThrow().continuation();
        assertThat(result.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(result.materialization().decision().reason()).isEqualTo("COMPENSATION_EXHAUSTED");
        assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE saga_id=?", String.class, f.saga()))
                .isEqualTo("COMPENSATION_FAILED");
        assertThat(status(f)).isEqualTo("EXPIRING");
        assertThat(outbox(f)).isZero();
    }

    @Test
    void eligibleTakeoverCommitsTerminalAndOneOutboxDespiteReplay() throws Exception {
        var f = order();
        var previous = readyForTerminal(f);
        var result = run(f, previous).orElseThrow();
        assertThat(result.continuation().outcome()).isEqualTo(Outcome.TERMINAL_APPLIED);
        assertThat(result.claim().generation()).isEqualTo(previous.generation() + 1);
        assertThat(run(f, previous)).isEmpty();
        assertThat(run(f, result.claim())).isEmpty();
        assertThat(status(f)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE order_id=?", String.class, f.id()))
                .containsExactly("OrderExpired");
        assertThat(jdbc.queryForObject("""
                SELECT o.xmin=event.xmin AND s.xmin=event.xmin FROM orders o
                JOIN sagas s ON s.order_id=o.order_id JOIN outbox_events event ON event.order_id=o.order_id
                WHERE o.order_id=?
                """, Boolean.class, f.id())).isTrue();
    }

    @Test
    void terminalOutboxFailureRollsBackOnlyContinuationAndReplayCannotTakeOverAgain() throws Exception {
        var f = order();
        var previous = readyForTerminal(f);
        jdbc.execute("ALTER TABLE outbox_events ADD CONSTRAINT test_takeover_outbox_failure CHECK (false) NOT VALID");
        try {
            assertThatThrownBy(() -> run(f, previous)).hasStackTraceContaining("test_takeover_outbox_failure");
            assertThat(status(f)).isEqualTo("EXPIRING");
            assertThat(persistedBranch(f)).isEqualTo("EXPIRY");
            var committed = currentClaim(f);
            assertThat(committed.token()).isNotEqualTo(previous.token());
            assertThat(committed.generation()).isEqualTo(previous.generation() + 1);
            assertThat(outbox(f)).isZero();
            assertThat(run(f, previous)).isEmpty();
            assertThat(currentClaim(f)).isEqualTo(committed);
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_takeover_outbox_failure");
        }
        assertThat(continuation.tick(f.id(), currentClaim(f), ContinuationBranch.EXPIRY, Optional.empty()).outcome())
                .isEqualTo(Outcome.TERMINAL_APPLIED);
        assertThat(outbox(f)).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void boundedContinuationRollsBackSlowWriteButKeepsTakeover(boolean terminal) throws Exception {
        var f = order();
        Claim previous;
        if (terminal) {
            previous = readyForTerminal(f);
        } else {
            var holder = persistence.initialClaim(f.id(), Duration.ofSeconds(30)).orElseThrow();
            historicalInventory(f, holder, "RESERVE");
            previous = enterExpiry(f, holder);
        }
        String table = terminal ? "outbox_events" : "saga_intents";
        jdbc.execute("""
                CREATE FUNCTION ttl_test_slow_write() RETURNS trigger LANGUAGE plpgsql
                AS $$ BEGIN PERFORM pg_sleep(2); RETURN NEW; END $$
                """);
        jdbc.execute("CREATE TRIGGER ttl_slow_write BEFORE INSERT ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION ttl_test_slow_write()");
        var budget = new TtlTransactionBudget(Duration.ofMillis(900), Duration.ofSeconds(1));
        long start = System.nanoTime();
        try {
            assertThatThrownBy(() -> budget.run(() -> run(f, previous))).hasStackTraceContaining("statement timeout");
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(millis).isBetween(500L, 2500L);
            System.out.println("TTL " + table + " timeout/drain: " + millis + " ms");
            assertThat(currentClaim(f).generation()).isEqualTo(previous.generation() + 1);
            assertThat(status(f)).isEqualTo("EXPIRING");
            assertThat(outbox(f)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_intents WHERE saga_id=? AND operation='CANCEL'",
                    Integer.class, f.saga())).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER ttl_slow_write ON " + table);
            jdbc.execute("DROP FUNCTION ttl_test_slow_write()");
        }
        assertThat(continuation.tick(f.id(), currentClaim(f), ContinuationBranch.EXPIRY, Optional.empty()).outcome())
                .isEqualTo(terminal ? Outcome.TERMINAL_APPLIED : Outcome.INTENT_CREATED);
        assertThat(outbox(f)).isEqualTo(terminal ? 1 : 0);
    }

    enum BlockedPhase { DISCOVERY, PENDING_CLAIM, EXPIRING_TAKEOVER, MATERIALIZATION, OUTBOX }

    @ParameterizedTest(name = "real worker shutdown during {0}")
    @EnumSource(BlockedPhase.class)
    @Sql(statements = "TRUNCATE orders CASCADE")
    void actualWorkerDrainsOnlyAdmittedPostgresWork(BlockedPhase phase) throws Exception {
        var target = order();
        Claim previous = switch (phase) {
            case DISCOVERY, PENDING_CLAIM -> null;
            case EXPIRING_TAKEOVER -> enterExpiry(target);
            case MATERIALIZATION -> {
                var holder = persistence.initialClaim(target.id(), Duration.ofSeconds(30)).orElseThrow();
                historicalInventory(target, holder, "RESERVE");
                yield enterExpiry(target, holder);
            }
            case OUTBOX -> readyForTerminal(target);
        };
        var tail = order();
        var tailBefore = previous == null ? null : enterExpiry(tail);
        int intentCount = intentsFor(target);
        String guardedTable = switch (phase) {
            case MATERIALIZATION -> "saga_intents";
            case OUTBOX -> "outbox_events";
            default -> null;
        };
        if (guardedTable != null) {
            jdbc.execute("""
                    CREATE FUNCTION ttl_shutdown_block_write() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN PERFORM pg_advisory_xact_lock(31050204); RETURN NEW; END $$
                    """);
            jdbc.execute("CREATE TRIGGER ttl_shutdown_block BEFORE INSERT ON " + guardedTable
                    + " FOR EACH ROW EXECUTE FUNCTION ttl_shutdown_block_write()");
        }

        var lifecycle = TtlWorkerTestFixture.worker(pending, expiring, initial, adapter);
        var logger = (Logger) LoggerFactory.getLogger("com.example.orderworkflow.order.service.TtlLifecycleWorker");
        var messages = new ArrayList<String>();
        var log = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                synchronized (messages) {
                    messages.add(event.getFormattedMessage());
                }
            }
        };
        log.start();
        logger.addAppender(log);
        try {
            try (var blocker = dataSource.getConnection()) {
                blocker.setAutoCommit(false);
                int blockerPid = holdShutdownLock(blocker, phase, target);
                long began = System.nanoTime();
                lifecycle.start();
                org.awaitility.Awaitility.await().pollInterval(Duration.ofMillis(15))
                        .atMost(Duration.ofSeconds(4)).until(() -> workerWaitsOn(blockerPid));
                long stopStart = System.nanoTime();
                lifecycle.stop();
                assertThat(lifecycle.isRunning()).isFalse();
                assertThatThrownBy(lifecycle::start).hasMessageContaining("still draining");
                synchronized (messages) {
                    assertThat(messages).anySatisfy(message -> assertThat(message).contains("still draining after 50 ms"));
                }
                org.awaitility.Awaitility.await().pollInterval(Duration.ofMillis(20))
                        .atMost(Duration.ofSeconds(3)).until(() -> !workerThreadAlive());
                assertThat(workerWaitsOn(blockerPid)).isFalse();
                System.out.printf("TTL shutdown %s: stop-to-exit=%d ms, total=%d ms%n", phase,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began));
                blocker.rollback();
            }
            assertThat(dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections())
                    .isZero();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                      AND pid<>pg_backend_pid() AND xact_start IS NOT NULL
                    """, Integer.class)).isZero();
            assertThat(status(tail)).isEqualTo(tailBefore == null ? "PENDING" : "EXPIRING");
            if (tailBefore != null) assertThat(currentClaim(tail)).isEqualTo(tailBefore);
            else assertThat(currentClaimToken(tail)).isNull();

            assertThat(outbox(target)).isZero();
            assertThat(intentsFor(target)).isEqualTo(intentCount);
            if (previous == null) {
                assertThat(status(target)).isEqualTo("PENDING");
                assertThat(currentClaimToken(target)).isNull();
            } else if (guardedTable == null) {
                assertThat(status(target)).isEqualTo("EXPIRING");
                assertThat(currentClaim(target)).isEqualTo(previous);
            } else {
                assertThat(status(target)).isEqualTo("EXPIRING");
                assertThat(currentClaim(target).generation()).isEqualTo(previous.generation() + 1);
                assertThat(currentClaim(target).token()).isNotEqualTo(previous.token());
            }
        } finally {
            lifecycle.stop();
            logger.detachAppender(log);
            log.stop();
            if (guardedTable != null) {
                jdbc.execute("DROP TRIGGER ttl_shutdown_block ON " + guardedTable);
                jdbc.execute("DROP FUNCTION ttl_shutdown_block_write()");
            }
        }
        if (phase == BlockedPhase.OUTBOX) {
            // Restart after a committed takeover and rolled-back terminal write. Only the target is due.
            jdbc.update("UPDATE sagas SET lease_until=clock_timestamp()+interval '1 minute' WHERE saga_id=?", tail.saga());
            expireLease(target);
            lifecycle.start();
            try {
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3))
                        .until(() -> "EXPIRED".equals(status(target)));
            } finally {
                lifecycle.stop();
            }
            assertThat(outbox(target)).isOne();
            assertThat(workerThreadAlive()).isFalse();
        }
    }

    private int holdShutdownLock(Connection connection, BlockedPhase phase, Fixture target) throws Exception {
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            assertThat(result.next()).isTrue();
            int pid = result.getInt(1);
            switch (phase) {
                case DISCOVERY -> statement.execute("LOCK TABLE orders IN ACCESS EXCLUSIVE MODE");
                case PENDING_CLAIM, EXPIRING_TAKEOVER -> {
                    try (var lock = connection.prepareStatement("SELECT saga_id FROM sagas WHERE order_id=? FOR UPDATE")) {
                        lock.setString(1, target.id());
                        lock.execute();
                    }
                }
                case MATERIALIZATION, OUTBOX -> statement.execute("SELECT pg_advisory_xact_lock(31050204)");
            }
            return pid;
        }
    }

    private boolean workerWaitsOn(int blockerPid) {
        return jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                  WHERE datname=current_database() AND ?=ANY(pg_blocking_pids(pid)))
                """, Boolean.class, blockerPid);
    }

    private boolean workerThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(thread -> thread.isAlive() && "order-ttl-lifecycle".equals(thread.getName()));
    }

    private UUID currentClaimToken(Fixture fixture) {
        return jdbc.queryForObject("SELECT claim_token FROM sagas WHERE saga_id=?", UUID.class, fixture.saga());
    }

    private int intentsFor(Fixture fixture) {
        return jdbc.queryForObject("SELECT count(*) FROM saga_intents WHERE saga_id=?", Integer.class, fixture.saga());
    }

    private Optional<ExpiryTakeoverContinuation.ClaimedTick> run(Fixture f, Claim previous) {
        return adapter.run(f.id(), previous.token(), previous.generation());
    }

    private Claim readyForTerminal(Fixture f) throws Exception {
        var holder = persistence.initialClaim(f.id(), Duration.ofSeconds(30)).orElseThrow();
        var reserve = historicalInventory(f, holder, "RESERVE");
        acceptRejectedReserve(f, reserve);
        machine.recordReservation(f.id(), holder.token(), holder.generation(), "REJECTED", true, null);
        return enterExpiry(f, holder);
    }

    private Claim enterExpiry(Fixture f) {
        assertThat(machine.claimExpired(f.id())).isNotNull();
        expireLease(f);
        return currentClaim(f);
    }

    private Claim enterExpiry(Fixture f, Claim holder) {
        assertThat(machine.claimExpired(f.id(), holder.token(), holder.generation())).isNotNull();
        expireLease(f);
        return currentClaim(f);
    }

    private record Fixture(String id, String reservation, UUID saga) { }

    private Fixture order() {
        String id = "ord-" + UUID.randomUUID();
        String reservation = "res-" + id;
        UUID saga = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,clock_timestamp()-interval '15 minutes',
                    clock_timestamp(),clock_timestamp()-interval '1 second')
                """, id, reservation, id);
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (?,?,'RUNNING','SUCCESS')", saga, id);
        return new Fixture(id, reservation, saga);
    }

    private Intent historicalInventory(Fixture f, Claim holder, String operation) {
        UUID id = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", operation).put("orderId", f.id())
                .put("reservationId", f.reservation()).put("intentId", id.toString());
        String key;
        if ("RESERVE".equals(operation)) {
            payload.put("storeId", "store").putArray("items").addObject().put("sku", "SKU").put("quantity", 1);
            key = "reserve:" + f.id() + ":v1";
        } else {
            payload.put("commitId", "commit-" + f.id());
            key = "inventory:commit:" + f.id() + ":" + f.reservation() + ":v1";
        }
        var intent = new Intent(id, operation, UUID.randomUUID(), key, CanonicalJson.encode(payload),
                CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertIntent(f.id(), holder.token(), holder.generation(), intent)).isTrue();
        // Restore only the fixture's historical authorization. The adapter never authorizes SEND.
        jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_generation=issued_generation,
                    dispatch_authorized_at=clock_timestamp() WHERE intent_id=?
                """, intent.id());
        return intent;
    }

    private void acceptRejectedReserve(Fixture f, Intent reserve) throws Exception {
        String wireId = UUID.randomUUID().toString();
        var envelope = json.createObjectNode().put("sourceService", "inventory-service").put("operation", "RESERVE")
                .put("orderId", f.id()).put("commandId", reserve.commandId().toString())
                .put("intentId", reserve.id().toString()).putNull("attemptId").put("resourceId", f.reservation())
                .put("resourceVersion", 1).put("evidenceId", wireId).put("observedAt", "2026-12-18T00:00:00Z")
                .put("commandPayloadHash", reserve.hash()).putNull("amount").putNull("currency")
                .put("reasonCode", "INSUFFICIENT_STOCK").put("status", "REJECTED");
        envelope.put("evidenceHash", CanonicalJson.sha256(envelope));
        // Simulated Inventory owner journal, validated by real Evidence intake.
        var journal = envelope.deepCopy().put("commandKey", reserve.key()).putNull("closure").putNull("tombstone");
        journal.set("result", json.createObjectNode().putNull("reservationId").put("orderId", f.id())
                .put("status", "REJECTED").putNull("reservedAt").put("reasonCode", "INSUFFICIENT_STOCK"));
        byte[] ownerProof = json.writeValueAsBytes(journal);
        var receipt = intake.intakeHttp("inventory-service", "evidence:inventory-service:RESERVE:" + wireId + ":v1",
                reserve.commandId().toString(), json.writeValueAsBytes(envelope), ignored -> ownerProof);
        assertThat(receipt.disposition()).isEqualTo(OrderEvidenceIntake.Disposition.ACCEPTED);
    }

    private void expireLease(Fixture f) {
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, f.saga());
    }

    private Claim currentClaim(Fixture f) {
        return jdbc.queryForObject("SELECT claim_token,generation,lease_until FROM sagas WHERE saga_id=?",
                (rs, row) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant()), f.saga());
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, f.id());
    }

    private String persistedBranch(Fixture f) {
        return jdbc.queryForObject("SELECT branch FROM sagas WHERE saga_id=?", String.class, f.saga());
    }

    private int outbox(Fixture f) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE order_id=?", Integer.class, f.id());
    }
}
