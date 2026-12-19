package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.LinkedHashSet;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

/** Opt-in: package all three Boot JARs first. The owner fixtures launch their own Maven test JVMs. */
@EnabledIfSystemProperty(named = "test.gate.contention", matches = "true")
class GateContentionIntegrationTests {
    @Test
    void rollbackBeforeDecisionAndRetryDuringPaymentProofSaturation(@TempDir Path temp) throws Exception {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine")
                .withPassword(Base64.getUrlEncoder().withoutPadding().encodeToString(secret))) {
            pg.start();
            Path report = Files.createFile(temp.resolve("gate.txt"));
            // Nested Maven stdout must not write to Surefire's fork protocol or leak owner logs.
            var launch = new ProcessBuilder("python3", "-B", "src/test/gate_contention.py",
                    pg.getContainerId(), pg.getMappedPort(5432).toString(), pg.getUsername(), report.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            launch.environment().put("PGPASSWORD", pg.getPassword());
            var process = launch.start();
            try (AutoCloseable diagnostics = () -> Files.readAllLines(report).forEach(System.out::println);
                    var tree = new FixtureTree(process.toHandle())) {
                tree.awaitExit(15, TimeUnit.MINUTES);
                assertEquals(0, process.exitValue(), "Gate fixture failed");
            }
        }
    }

    // Like #180, wait for leaves before killing parents. Retain handles across Python exit.
    private static final class FixtureTree implements AutoCloseable {
        private final ProcessHandle root;
        private final LinkedHashSet<ProcessHandle> tracked = new LinkedHashSet<>();

        FixtureTree(ProcessHandle root) {
            this.root = root;
            tracked.add(root);
        }

        void awaitExit(long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (root.isAlive()) {
                root.descendants().forEach(tracked::add);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new AssertionError("Gate fixture stalled");
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)));
            }
        }

        @Override
        public void close() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean interrupted = false;
            try {
                while (deadline - System.nanoTime() > 0) {
                    var live = tracked.stream().filter(ProcessHandle::isAlive).toList();
                    if (live.isEmpty()) return;
                    for (var handle : live) {
                        var children = handle.children().filter(ProcessHandle::isAlive).toList();
                        tracked.addAll(children);
                        if (children.isEmpty()) handle.destroyForcibly();
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining > 0) {
                        try {
                            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
                        } catch (InterruptedException interruptedWait) {
                            interrupted = true;
                        }
                    }
                }
                var survivors = tracked.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
                if (!survivors.isEmpty()) throw new AssertionError("Surviving fixture PIDs " + survivors);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void reapsTrackedChildAfterParentExit(@TempDir Path temp) throws Exception {
        // A subreaper collects the orphan even in Linux containers whose PID 1 never calls wait().
        var supervisor = new ProcessBuilder("python3", "-c", """
                import ctypes, os, sys, time
                if sys.platform == 'linux' and ctypes.CDLL(None).prctl(36, 1, 0, 0, 0):
                    raise RuntimeError('Cannot become child subreaper')
                parent = os.fork()
                if parent == 0:
                    if os.fork() == 0:
                        time.sleep(30)
                        os._exit(0)
                    sys.stdin.readline()
                    os._exit(0)
                print(parent, flush=True)
                os.waitpid(parent, 0)
                if sys.platform == 'linux':
                    os.wait()
                """).start();
        try (AutoCloseable fallback = new FixtureTree(supervisor.toHandle())) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            var input = supervisor.inputReader();
            while (!input.ready() && supervisor.isAlive() && deadline - System.nanoTime() > 0) Thread.sleep(10);
            assertTrue(input.ready(), "Missing parent PID");
            var parent = ProcessHandle.of(Long.parseLong(input.readLine())).orElseThrow();
            while (parent.children().findAny().isEmpty() && deadline - System.nanoTime() > 0) Thread.sleep(10);
            var child = parent.children().findFirst().orElseThrow();
            var primary = new AssertionError("Original fixture assertion");
            long[] cleanupStart = new long[1];
            var failure = assertThrows(AssertionError.class, () -> {
                try (var tree = new FixtureTree(parent)) {
                    // Exercise the same polling path before letting Python exit.
                    assertThrows(AssertionError.class, () -> tree.awaitExit(50, TimeUnit.MILLISECONDS));
                    assertTrue(tree.tracked.contains(child));
                    supervisor.getOutputStream().close();
                    tree.awaitExit(5, TimeUnit.SECONDS);
                    assertFalse(parent.isAlive());
                    assertTrue(child.isAlive());
                    cleanupStart[0] = System.nanoTime();
                    throw primary;
                }
            });
            long elapsed = System.nanoTime() - cleanupStart[0];
            assertSame(primary, failure);
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(child.isAlive());
            assertTrue(elapsed < TimeUnit.SECONDS.toNanos(10));
            assertTrue(supervisor.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, supervisor.exitValue());
            System.out.println("PASS parent exited first, tracked child stopped, cleanup_ms="
                    + TimeUnit.NANOSECONDS.toMillis(elapsed));
        }
    }
}
