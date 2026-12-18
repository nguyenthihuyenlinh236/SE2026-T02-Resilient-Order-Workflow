package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.PostgreSQLContainer;

/** Opt-in: package all three Boot JARs first. The owner fixtures launch their own Maven test JVMs. */
@EnabledIfSystemProperty(named = "test.joint.delivery", matches = "true")
class JointEvidenceDeliveryTests {
    @Test
    void sharedIntakeSurvivesOwnerRestarts() throws Exception {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine")
                .withPassword(Base64.getUrlEncoder().withoutPadding().encodeToString(secret))) {
            pg.start();
            var launch = new ProcessBuilder("python3", "-B", "src/test/joint_evidence_delivery.py",
                    pg.getContainerId(), pg.getMappedPort(5432).toString(), pg.getUsername()).inheritIO();
            launch.environment().put("PGPASSWORD", pg.getPassword());
            var process = launch.start();
            try {
                if (!process.waitFor(15, TimeUnit.MINUTES)) throw new AssertionError("Joint fixture stalled");
                assertEquals(0, process.exitValue(), "Joint fixture failed");
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor();
                }
            }
        }
    }
}
