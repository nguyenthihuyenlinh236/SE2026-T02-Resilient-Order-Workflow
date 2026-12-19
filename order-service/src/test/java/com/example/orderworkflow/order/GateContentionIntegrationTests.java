package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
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
                    AutoCloseable cleanup = () -> stop(process)) {
                if (!process.waitFor(15, TimeUnit.MINUTES)) throw new AssertionError("Gate fixture stalled");
                assertEquals(0, process.exitValue(), "Gate fixture failed");
            }
        }
    }

    private static void stop(Process process) throws InterruptedException {
        if (!process.isAlive()) return;
        var handles = new ArrayList<>(process.descendants().toList());
        handles.add(process.toHandle());
        handles.forEach(ProcessHandle::destroyForcibly);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (handles.stream().anyMatch(ProcessHandle::isAlive) && deadline - System.nanoTime() > 0) {
            Thread.sleep(25);
        }
        var survivors = handles.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
        if (!survivors.isEmpty()) throw new AssertionError("Surviving fixture PIDs " + survivors);
    }
}
