package com.example.orderworkflow.order;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DemoDispatchModeTests {
    @Test
    void defaultAndInteractiveRemainTwentySeconds() {
        assertEquals(Duration.ofSeconds(20), RealForwardWorkflowIntegrationTests.demoInterval(Map.of()));
        assertEquals(Duration.ofSeconds(20), RealForwardWorkflowIntegrationTests.demoInterval(
                Map.of("DEMO_INTERACTIVE", "true", "DEMO_UNIFIED", "true", "DEMO_BALANCE", "true")));
    }

    @Test
    void explicitFastUsesTwoSeconds() {
        assertEquals(Duration.ofSeconds(2), RealForwardWorkflowIntegrationTests.demoInterval(
                Map.of("DEMO_INTERACTIVE", "true", "DEMO_UNIFIED", "true",
                        "DEMO_BALANCE", "true", "DEMO_DISPATCH_MODE", "fast")));
    }

    @Test
    void rejectUnknownOrIncompleteProfile() {
        for (String mode : new String[]{"fast", "1", "FAST", ""}) {
            assertThrows(IllegalArgumentException.class, () ->
                    RealForwardWorkflowIntegrationTests.demoInterval(Map.of("DEMO_DISPATCH_MODE", mode)));
        }
    }
}
