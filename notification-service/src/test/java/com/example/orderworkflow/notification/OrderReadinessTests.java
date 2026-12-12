package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class OrderReadinessTests {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"Migrating schema to a later version",
            "Successfully applied migrations", "Started OrderServiceApplication in 2 seconds"})
    void cannotSeedBeforeApplicationReady(String stage) throws Exception {
        var seed = mock(Runnable.class);
        assertThatThrownBy(() -> {
            OrderReadiness.start(child(stage), directory.resolve("order.log"), Duration.ofSeconds(1));
            seed.run();
        }).isInstanceOf(AssertionError.class).hasMessageContaining("timeout").hasMessageContaining("alive=true");
        verifyNoInteractions(seed);
    }

    @Test
    void acceptsOnlyFreshLaunchAndRejectsStaleLog() throws Exception {
        Path log = directory.resolve("first.log");
        Process first = OrderReadiness.start(child("ready"), log, Duration.ofSeconds(10));
        try {
            assertThat(first.isAlive()).isTrue();
        } finally {
            first.destroyForcibly().waitFor();
        }
        assertThatThrownBy(() -> OrderReadiness.start(child("pending"), log, Duration.ofSeconds(10)))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> OrderReadiness.start(child("pending"), directory.resolve("restart.log"),
                Duration.ofMillis(500))).isInstanceOf(AssertionError.class)
                .hasMessageContaining("alive=true").hasMessageContaining("timeout=500ms");
    }

    @Test
    void reportsExitBeforeDeadline() {
        assertThatThrownBy(() -> OrderReadiness.start(child("exit"), directory.resolve("exit.log"),
                Duration.ofSeconds(30))).isInstanceOf(AssertionError.class)
                .hasMessageContaining("exit=7").hasMessageContaining("pid=").hasMessageContaining("alive=false");
    }

    @Test
    void reportsStartupFailureWithoutRawOutput() {
        assertThatThrownBy(() -> OrderReadiness.start(child("failure"), directory.resolve("failure.log"),
                Duration.ofSeconds(10))).isInstanceOf(AssertionError.class)
                .hasMessageContaining("startup failure").hasMessageContaining("FlywayException")
                .hasMessageNotContaining("sensitive");
    }

    private static ProcessBuilder child(String mode) {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Child.class.getName(), mode);
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "exit" -> System.exit(7);
                case "ready" -> System.out.println("Application availability state ReadinessState changed to ACCEPTING_TRAFFIC");
                case "failure" -> System.out.println("Application run failed: FlywayException sensitive");
                default -> System.out.println(args[0]);
            }
            System.in.read();
        }
    }
}
