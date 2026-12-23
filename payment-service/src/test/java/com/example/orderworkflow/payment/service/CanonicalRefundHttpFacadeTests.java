package com.example.orderworkflow.payment.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class CanonicalRefundHttpFacadeTests {
    @ParameterizedTest
    @ValueSource(strings = {"default", "prod", "production", "integration"})
    void disabledWriterCannotReachGate(String profile) {
        var environment = new MockEnvironment();
        if (!profile.equals("default")) environment.setActiveProfiles("integration", profile);
        var bindings = mock(RefundCaptureBindingRepository.class);
        var replay = mock(RefundReplayRepository.class);
        var writer = mock(RefundTransaction.class);
        var attempt = UUID.randomUUID();
        var id = new CanonicalRefundIdentity("order", "payment", CanonicalRefundIdentity.Reason.ORDER_EXPIRED,
                UUID.randomUUID(), UUID.randomUUID());
        when(bindings.requireBinding(id)).thenReturn(new RefundCaptureBindingRepository.Binding(
                UUID.randomUUID(), attempt, "owner", BigDecimal.TEN, "VND"));
        String cohort = "order:" + attempt;
        var facade = new CanonicalRefundHttpFacade(bindings, replay, writer, environment,
                profile.equals("integration") ? "" : cohort, cohort);
        var command = new CanonicalRefundCommand(id, "trace", UUID.randomUUID(), 1);
        assertEquals(503, assertThrows(PaymentException.class, () -> facade.refund(command)).status());
        verifyNoInteractions(writer);
    }
}
