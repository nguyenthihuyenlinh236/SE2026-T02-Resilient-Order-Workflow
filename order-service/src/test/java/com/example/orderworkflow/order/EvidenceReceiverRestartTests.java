package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

@EnabledIfSystemProperty(named = "test.evidence.receiver.restart", matches = "true")
class EvidenceReceiverRestartTests {
    @Test
    void recoverBothFirstReceiptsAfterOrderProcessLoss(@TempDir Path temp) throws Exception {
        try (var db = new PostgreSQLContainer<>("postgres:16-alpine").withPassword(UUID.randomUUID().toString())) {
            db.start();
            var report = Files.createFile(temp.resolve("phases"));
            var command = new ProcessBuilder("python3", "-B", "src/test/evidence_receiver_restart.py",
                    db.getContainerId(), db.getMappedPort(5432).toString(), db.getUsername(), report.toString());
            command.environment().put("PGPASSWORD", db.getPassword());
            // Only static phase labels and source locations may reach Surefire.
            command.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            var child = command.start();
            // Resource close failures are suppressed on the original timeout or assertion.
            try (AutoCloseable diagnostics = () -> Files.readAllLines(report).forEach(System.out::println);
                    AutoCloseable cleanup = () -> stopTree(child)) {
                if (!child.waitFor(15, TimeUnit.MINUTES)) throw new AssertionError("Receiver fixture timed out");
                assertEquals(0, child.exitValue(), "Receiver restart fixture failed");
            }
        }
    }

    private static void stopTree(Process process) {
        var root = process.toHandle();
        if (!root.isAlive()) return;
        var tracked = new LinkedHashSet<ProcessHandle>();
        long start = System.nanoTime();
        long deadline = start + TimeUnit.SECONDS.toNanos(10);
        boolean interrupted = false;
        try {
            do {
                // Keep handles after reparenting. Give parents a chance to reap children first.
                if (root.isAlive()) root.descendants().forEach(tracked::add);
                var live = tracked.stream().filter(ProcessHandle::isAlive).toList();
                if (live.isEmpty() && !root.isAlive()) return;
                boolean forceAll = System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(2);
                for (var handle : live) {
                    if (forceAll || handle.children().noneMatch(ProcessHandle::isAlive)) handle.destroyForcibly();
                }
                if (live.isEmpty() || forceAll) root.destroyForcibly();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
                } catch (InterruptedException interruptedWait) {
                    interrupted = true;
                }
            } while (deadline - System.nanoTime() > 0);
            tracked.add(root);
            var survivors = tracked.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
            if (!survivors.isEmpty()) throw new AssertionError("Surviving fixture PIDs " + survivors);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    @Test
    void timeoutReapsDescendantAndPreservesFailure() throws Exception {
        var parent = new ProcessBuilder("python3", "-c", """
                import subprocess, sys, time
                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                child.wait(timeout=60)
                time.sleep(60)
                """).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (parent.descendants().findAny().isEmpty() && deadline - System.nanoTime() > 0) {
                Thread.sleep(10);
            }
            var child = parent.descendants().findFirst().orElseThrow();
            var timeout = new AssertionError("Synthetic fixture timeout");
            var failure = assertThrows(AssertionError.class, () -> {
                try (AutoCloseable cleanup = () -> stopTree(parent)) {
                    throw timeout;
                }
            });
            assertSame(timeout, failure);
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(parent.isAlive());
            assertFalse(child.isAlive());
        } finally {
            if (parent.isAlive()) stopTree(parent);
        }
    }
}
