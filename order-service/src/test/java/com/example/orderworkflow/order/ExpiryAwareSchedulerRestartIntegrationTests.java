package com.example.orderworkflow.order;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class ExpiryAwareSchedulerRestartIntegrationTests {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(ints = {0, 15})
    @Timeout(135)
    void restartsWithActualResidualLeaseAndFencesConcurrentReplacement(int leaseAge) throws Exception {
        var processes = new ArrayList<Process>();
        try (var database = new SchedulerTestDatabase()) {
            var jdbc = new JdbcTemplate(database.dataSource());
            try {
                Path initial = Files.createDirectory(directory.resolve("initial"));
                Process original = launch(database, initial, "original", processes);
                await(original, initial, "original-ready", 35);
                var history = history(jdbc);
                // The shared restart fixture also seeds expired Capture. It must never be taken over.
                String expiredSagaSql = "SELECT to_jsonb(s)::text FROM sagas s WHERE order_id='ORD-5'";
                var expiredSaga = jdbc.queryForObject(expiredSagaSql, String.class);
                var oldOwners = jdbc.queryForList("""
                        SELECT order_id,claim_token,generation,lease_until FROM sagas
                        WHERE order_id <> 'ORD-5' ORDER BY order_id
                        """);
                assertThat(oldOwners).hasSize(3);
                Instant minExpiry = instant(jdbc, "SELECT min(lease_until) FROM sagas WHERE order_id <> 'ORD-5'");
                Instant faultAt = minExpiry.minusSeconds(30 - leaseAge);
                while (instant(jdbc, "SELECT clock_timestamp()").isBefore(faultAt)) Thread.sleep(25);
                Instant stopDb = instant(jdbc, "SELECT clock_timestamp()");
                assertThat(stopDb).isBefore(minExpiry);
                stop(original);
                Instant launchDb = instant(jdbc, "SELECT clock_timestamp()");
                Path successor = Files.createDirectory(directory.resolve("successor"));
                Process first = launch(database, successor, "replacement", processes);
                Path competitor = Files.createDirectory(directory.resolve("competitor"));
                Process second = leaseAge == 15 ? launch(database, competitor, "replacement", processes) : null;
                await(first, successor, "replacement-ready", 30);
                var visible = observeRecovery(first, successor, jdbc);
                assertThat(first.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(first.exitValue()).as("%s", Files.readString(successor.resolve("child.log"))).isZero();
                if (second != null) {
                    await(second, competitor, "recovered", 45);
                    assertThat(second.waitFor(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(second.exitValue()).as("%s", Files.readString(competitor.resolve("child.log"))).isZero();
                }

                var timerTrace = new ArrayList<>(Files.readAllLines(successor.resolve("child.log")));
                if (second != null) timerTrace.addAll(Files.readAllLines(competitor.resolve("child.log")));
                // The fallback alone can recover this fixture. Prove the opt-in timer actually started.
                assertThat(timerTrace).anyMatch(line -> line.contains("Ordinary recovery timer early="));
                timerTrace.stream().map(String::strip).filter(line -> line.contains("Ordinary recovery timer")
                        || line.contains("Ordinary recovery hint disposition="))
                        .forEach(line -> System.out.printf("scheduler-timer age=%d %s%n", leaseAge, line));
                assertThat(history(jdbc)).isEqualTo(history);
                assertThat(expiredSaga.equals(jdbc.queryForObject(expiredSagaSql, String.class)))
                        .as("expired Capture Saga unchanged").isTrue();
                var owners = jdbc.queryForList("""
                        SELECT order_id,claim_token,generation,claimed_at FROM sagas
                        WHERE order_id <> 'ORD-5' ORDER BY order_id
                        """);
                assertThat(owners).hasSize(3);
                for (int i = 0; i < owners.size(); i++) {
                    var old = oldOwners.get(i);
                    var current = owners.get(i);
                    assertThat(current.get("order_id")).isEqualTo(old.get("order_id"));
                    assertThat(current.get("claim_token")).isNotEqualTo(old.get("claim_token"));
                    assertThat(current.get("generation")).isEqualTo(2L);
                    Instant claim = ((Timestamp) current.get("claimed_at")).toInstant();
                    Instant expires = ((Timestamp) old.get("lease_until")).toInstant();
                    assertThat(claim).isAfterOrEqualTo(expires);
                    String order = (String) current.get("order_id");
                    // A takeover alone is not durable continuation. Require a successor write.
                    Timestamp written = jdbc.queryForObject("""
                            SELECT COALESCE(
                              (SELECT max(happened_at) FROM saga_audit WHERE order_id=s.order_id
                               AND action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'),
                              (SELECT max(updated_at) FROM saga_steps
                               WHERE saga_id=s.saga_id AND retry_generation=s.generation))
                            FROM sagas s WHERE s.order_id=?
                            """, Timestamp.class, order);
                    assertThat(written).as("durable recovery write for %s", order).isNotNull();
                    Instant action = written.toInstant();
                    assertThat(action).isAfterOrEqualTo(claim);
                    assertThat(visible.get(order)).isAfterOrEqualTo(action);
                    System.out.printf("scheduler-restart age=%d order=%s expiry=%s claim=%s action=%s "
                                    + "stopToClaimMs=%d launchToClaimMs=%d expiryToClaimMs=%d " +
                                    "launchToActionMs=%d over30=%b takeoverOver45=%b " +
                                    "launchToVisibleMs=%d visibleOver30=%b%n",
                            leaseAge, order, expires, claim, action, millis(stopDb, claim),
                            millis(launchDb, claim), millis(expires, claim),
                            millis(launchDb, action), action.isAfter(launchDb.plusSeconds(30)),
                            claim.isAfter(stopDb.plusSeconds(45)), millis(launchDb, visible.get(order)),
                            visible.get(order).isAfter(launchDb.plusSeconds(30)));
                }
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM saga_audit WHERE action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'
                        """, Long.class)).isEqualTo(1L);
                assertThat(jdbc.queryForList("""
                        SELECT outcome FROM saga_attempts JOIN saga_steps USING(step_id) JOIN sagas USING(saga_id)
                        WHERE order_id='ORD-2' AND kind='SEND'
                        """, String.class)).containsExactly("UNKNOWN");
                var readiness = Files.readAllLines(successor.resolve("replacement-ready"));
                var observed = Files.readAllLines(successor.resolve("recovered"));
                Instant observedAt = Instant.parse(observed.get(0));
                Instant readyAt = Instant.parse(readiness.get(0));
                System.out.printf("scheduler-restart age=%d startPid=%d successorPid=%d concurrent=%b "
                                + "launchToReadyMs=%d stopToObservedMs=%d launchToObservedMs=%d lockSamples=%s "
                                + "observedOver30=%b observedOver45=%b%n",
                        leaseAge, original.pid(), first.pid(), second != null, millis(launchDb, readyAt),
                        millis(stopDb, observedAt), millis(launchDb, observedAt), observed.get(1),
                        observedAt.isAfter(launchDb.plusSeconds(30)), observedAt.isAfter(stopDb.plusSeconds(45)));
            } finally {
                for (Process process : processes) stop(process);
            }
        }
    }

    private static List<String> history(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT to_jsonb(i)::text FROM saga_intents i
                UNION ALL SELECT jsonb_build_array(step_id,attempt_count,query_count,background_query_count,
                    payment_lookup_count,policy_version,retry_config)::text FROM saga_steps
                UNION ALL SELECT jsonb_build_array(attempt_id,step_id,kind,sequence_no,started_at,
                    slot_generation,slot_revision)::text FROM saga_attempts
                UNION ALL SELECT to_jsonb(e)::text FROM verified_evidence e
                UNION ALL SELECT to_jsonb(p)::text FROM payment_attempts p
                UNION ALL SELECT to_jsonb(o)::text FROM outbox_events o ORDER BY 1
                """, String.class);
    }

    private static Process launch(SchedulerTestDatabase db, Path dir, String mode, List<Process> processes)
            throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                RecoveryProcessRestartIntegrationTests.Worker.class.getName(), mode, dir.toString());
        var env = builder.environment();
        env.put("SPRING_DATASOURCE_URL", db.dataSource().getUrl());
        env.put("SPRING_DATASOURCE_USERNAME", db.dataSource().getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", db.dataSource().getPassword());
        env.put("SPRING_APPLICATION_JSON", """
                {
                  "logging.level.com.example.orderworkflow.order.service.OrdinaryRecoveryWorker": "DEBUG",
                  "logging.level.com.example.orderworkflow.order.service.OrdinaryRecoveryHintQueue": "DEBUG",
                  "order.ordinary-recovery.page-size": 1,
                  "order.ordinary-recovery.expiry-aware.enabled": true,
                  "order.ordinary-recovery.expiry-aware.chunks": 2,
                  "order.ordinary-recovery.expiry-aware.chunk-size": 4,
                  "order.ordinary-recovery.expiry-aware.ready-capacity": 4,
                  "order.ordinary-recovery.expiry-aware.future-capacity": 4,
                  "order.ordinary-recovery.expiry-aware.retry-capacity": 2,
                  "order.ordinary-recovery.expiry-aware.admissions": 2,
                  "order.ordinary-recovery.expiry-aware.discovery-budget": "1s",
                  "order.ordinary-recovery.expiry-aware.execution-budget": "1s"
                }
                """);
        var process = builder.redirectErrorStream(true).redirectOutput(dir.resolve("child.log").toFile()).start();
        processes.add(process);
        return process;
    }

    // The worker stamps rows before commit. Sample visibility independently of the ORD-5 probe.
    // Each read has a new snapshot. This gives an upper observation time, not a commit timestamp.
    private static Map<String, Instant> observeRecovery(Process process, Path dir, JdbcTemplate jdbc)
            throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        var firstSeen = new HashMap<String, Instant>();
        var marker = dir.resolve("recovered");
        try (var connection = jdbc.getDataSource().getConnection();
                var query = connection.prepareStatement("""
                        SELECT s.order_id, clock_timestamp() FROM sagas s
                        WHERE s.generation=2 AND s.order_id <> 'ORD-5' AND (
                            EXISTS (SELECT FROM saga_steps st WHERE st.saga_id=s.saga_id
                                      AND st.retry_generation=s.generation)
                            OR EXISTS (SELECT FROM saga_audit a WHERE a.order_id=s.order_id
                                      AND a.action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'))
                        """)) {
            assertThat(connection.getAutoCommit()).isTrue();
            query.setQueryTimeout(2);
            while (System.nanoTime() - end < 0) {
                try (var rows = query.executeQuery()) {
                    while (rows.next()) firstSeen.putIfAbsent(rows.getString(1), rows.getTimestamp(2).toInstant());
                }
                if (Files.exists(marker) && firstSeen.size() == 3) return firstSeen;
                if (!process.isAlive() && !Files.exists(marker)) break;
                Thread.sleep(100);
            }
        }
        throw new AssertionError("Missing recovery marker or durable writes, visible count=" + firstSeen.size());
    }

    private static void await(Process process, Path dir, String marker, int seconds) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!Files.exists(dir.resolve(marker)) && process.isAlive() && System.nanoTime() - end < 0) {
            Thread.sleep(25);
        }
        assertThat(Files.exists(dir.resolve(marker))).as("%s", Files.readString(dir.resolve("child.log"))).isTrue();
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Instant instant(JdbcTemplate jdbc, String sql) {
        return jdbc.queryForObject(sql, Timestamp.class).toInstant();
    }

    private static long millis(Instant start, Instant end) {
        return Duration.between(start, end).toMillis();
    }
}
