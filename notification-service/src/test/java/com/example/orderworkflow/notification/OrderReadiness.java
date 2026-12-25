package com.example.orderworkflow.notification;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

final class OrderReadiness {
    // Spring Boot 3.5 publishes this after context refresh (including Flyway), runners
    // and ApplicationReadyEvent. The earlier "Started ..." line precedes the runners.
    private static final String READY = "Application availability state ReadinessState changed to ACCEPTING_TRAFFIC";

    private OrderReadiness() {}

    static Process start(ProcessBuilder builder, Path log, Duration timeout) throws IOException, InterruptedException {
        Files.createFile(log); // A previous launch must never supply readiness for this one.
        Process process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            await(process, log, timeout);
            System.out.printf("Order ready: %s pid=%d ACCEPTING_TRAFFIC%n", log.getFileName(), process.pid());
            return process;
        } catch (IOException | InterruptedException | RuntimeException | Error failure) {
            // The caller cannot own the process until start returns.
            try {
                if (!process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)) {
                    failure.addSuppressed(new AssertionError("Order process did not stop"));
                }
            } catch (InterruptedException cleanup) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(cleanup);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void await(Process process, Path log, Duration timeout) throws IOException, InterruptedException {
        long start = System.nanoTime();
        while (true) {
            // A concurrent write can end mid-character. Only the ASCII markers matter.
            String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            long elapsed = System.nanoTime() - start;
            boolean alive = process.isAlive();
            String reason;
            if (!alive) {
                reason = "exit=" + process.exitValue();
            } else if (output.contains("APPLICATION FAILED TO START") || output.contains("Application run failed")) {
                reason = "startup failure";
            } else if (elapsed >= timeout.toNanos()) {
                reason = "timeout";
            } else if (output.contains(READY)) {
                return;
            } else {
                process.waitFor(Math.min(timeout.toNanos() - elapsed, TimeUnit.MILLISECONDS.toNanos(100)),
                        TimeUnit.NANOSECONDS);
                continue;
            }
            // Only report known milestones, never raw output, arguments or database URLs.
            String marker = output.contains("FlywayException") ? "FlywayException"
                    : output.contains("Started OrderServiceApplication") ? "Started OrderServiceApplication"
                    : output.contains("Migrating schema") ? "Migrating schema" : "no startup milestone";
            throw new AssertionError("Order " + log.getFileName() + " pid=" + process.pid() + " " + reason
                    + " alive=" + alive + " elapsed=" + TimeUnit.NANOSECONDS.toMillis(elapsed)
                    + "ms timeout=" + timeout.toMillis() + "ms waiting for ACCEPTING_TRAFFIC; " + marker);
        }
    }
}
