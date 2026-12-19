package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

/** Opt-in: package the Order and Payment Boot JARs first. */
@EnabledIfSystemProperty(named = "test.capture.security", matches = "true")
class CaptureReplaySecurityTests {
    @Test
    void authenticatesBeforeReturningCommittedCapture(@TempDir Path temp) throws Exception {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine")
                .withPassword(Base64.getUrlEncoder().withoutPadding().encodeToString(secret))) {
            pg.start();
            Path report = Files.createFile(temp.resolve("security.txt"));
            // Only sanitized phase labels reach Surefire.
            var launch = new ProcessBuilder("python3", "-B", "src/test/capture_replay_security.py",
                    pg.getContainerId(), pg.getMappedPort(5432).toString(), pg.getUsername(), report.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            launch.environment().put("PGPASSWORD", pg.getPassword());
            var process = launch.start();
            try {
                if (!process.waitFor(5, TimeUnit.MINUTES)) throw new AssertionError("Capture security fixture stalled");
                assertEquals(0, process.exitValue(), "Capture security fixture failed");
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor();
                }
                Files.readAllLines(report).forEach(System.out::println);
            }
        }
    }
}
