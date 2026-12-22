package com.example.orderworkflow.inventory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.example.orderworkflow.inventory.api.InventoryReleaseController;
import com.example.orderworkflow.inventory.api.InventoryDtos.InternalReleaseRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReleaseResult;
import com.example.orderworkflow.inventory.service.InventoryLifecycleService;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.InventoryException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyReleaseControllerTests {
    private static final String KEY =
            "inventory:release:ORD-1:RES-1:v1";

    private static final byte[] BODY = """
            {"orderId":"ORD-1","commandId":"cmd-001","correlationId":"corr-001"}
            """.getBytes(StandardCharsets.UTF_8);

    private final InventoryLifecycleService lifecycle =
            mock(InventoryLifecycleService.class);

    private final InventoryForwardService forward =
            mock(InventoryForwardService.class);

    private final InventoryReleaseController controller =
            new InventoryReleaseController(lifecycle, forward, false);

    @Test
    void mismatchedCommandIsRejectedBeforeReplay() {
        assertThatThrownBy(() -> controller.release(
                "RES-1", BODY, "wrong-command", "corr-001", KEY))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code())
                                .isEqualTo("HEADER_BODY_MISMATCH"));

        verifyNoInteractions(lifecycle, forward);
    }

    @Test
    void mismatchedCorrelationIsRejectedBeforeReplay() {
        assertThatThrownBy(() -> controller.release(
                "RES-1", BODY, "cmd-001", "wrong-correlation", KEY))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code())
                                .isEqualTo("HEADER_BODY_MISMATCH"));

        verifyNoInteractions(lifecycle, forward);
    }

    @Test
    void malformedUtf8IsRejectedBeforeReplay() {
        byte[] malformed = BODY.clone();
        malformed[0] = (byte) 0xff;

        assertThatThrownBy(() -> controller.release(
                "RES-1", malformed, null, "corr-001", KEY))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code())
                                .isEqualTo("VALIDATION_ERROR"));

        verifyNoInteractions(lifecycle, forward);
    }

    @Test
    void malformedJsonIsRejectedBeforeReplay() {
        byte[] malformed = "{\"orderId\":"
                .getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> controller.release(
                "RES-1", malformed, null, "corr-001", KEY))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code())
                                .isEqualTo("VALIDATION_ERROR"));

        verifyNoInteractions(lifecycle, forward);
    }

    @Test
    void validLegacyReplaySupportsOptionalCommandHeader() {
        var request = new InternalReleaseRequest(
                "cmd-001", "ORD-1", "corr-001");

        var saved = new ReleaseResult(
                "ORD-1", "RES-1", KEY, "RELEASED",
                Instant.parse("2026-01-01T00:00:00Z"));

        when(lifecycle.replayInternalRelease(
                "RES-1", request, KEY)).thenReturn(saved);

        var first = controller.release(
                "RES-1", BODY, "cmd-001", "corr-001", KEY);

        var replay = controller.release(
                "RES-1", BODY, null, "corr-001", KEY);

        assertThat(replay).isEqualTo(first);

        verify(lifecycle, times(2)).replayInternalRelease(
                "RES-1", request, KEY);

        verifyNoMoreInteractions(lifecycle);
        verifyNoInteractions(forward);
    }
}
