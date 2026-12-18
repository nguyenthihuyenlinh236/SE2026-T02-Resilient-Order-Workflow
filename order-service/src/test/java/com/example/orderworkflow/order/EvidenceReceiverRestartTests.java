package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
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
            try {
                if (!child.waitFor(15, TimeUnit.MINUTES)) throw new AssertionError("Receiver fixture timed out");
                assertEquals(0, child.exitValue(), "Receiver restart fixture failed");
            } finally {
                if (child.isAlive()) {
                    child.descendants().forEach(ProcessHandle::destroyForcibly);
                    child.destroyForcibly().waitFor();
                }
                Files.readAllLines(report).forEach(System.out::println);
            }
        }
    }
}
