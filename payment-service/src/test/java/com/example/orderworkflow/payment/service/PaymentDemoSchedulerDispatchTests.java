package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentDemoSchedulerDispatchTests {

    @Test
    void dynamicSchedulerUsesOnlyExactDemoCapability() {
        var sender = mock(PaymentEvidenceSender.class);
        var verifyDatabase = mock(Runnable.class);
        var demo = new PaymentDemoAdmissionCapability(
                UUID.randomUUID(), "OWNER-1", 10);

        var scheduler = new PaymentEvidenceScheduler(
                sender, verifyDatabase, demo);

        try {
            scheduler.start();

            verify(sender, timeout(5000).atLeastOnce())
                    .runDemoOnce(same(demo));

            verify(verifyDatabase).run();
            verify(sender, never()).runOnce();
        } finally {
            scheduler.destroy();
        }

        verify(sender, never()).runOnce();
    }

    @Test
    void rejectedDatabaseCannotStartDynamicSender() {
        var sender = mock(PaymentEvidenceSender.class);
        var verifyDatabase = mock(Runnable.class);
        var demo = new PaymentDemoAdmissionCapability(
                UUID.randomUUID(), "OWNER-1", 10);

        doThrow(new IllegalStateException("Invalid demo database"))
                .when(verifyDatabase).run();

        var scheduler = new PaymentEvidenceScheduler(
                sender, verifyDatabase, demo);

        try {
            assertThatThrownBy(scheduler::start)
                    .isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(sender);
        } finally {
            scheduler.destroy();
        }
    }
}
