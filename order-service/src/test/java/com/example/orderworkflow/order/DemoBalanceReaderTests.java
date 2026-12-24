package com.example.orderworkflow.order;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DemoBalanceReaderTests {

    private final JdbcTemplate payment =
            mock(JdbcTemplate.class);

    private final InteractivePaymentSession session =
            InteractivePaymentSession.fresh();

    @Test
    void disabledDoesNotReadPayment() {
        var result = DemoBalanceReader.read(
                false, payment, session, () -> true);

        assertTrue(result.isEmpty());
        verifyNoInteractions(payment);
    }

    @Test
    void expiredOwnerDoesNotReadPayment() {
        var result = DemoBalanceReader.read(
                true, payment, session, () -> false);

        assertTrue(result.isEmpty());
        verifyNoInteractions(payment);
    }

    @Test
    void missingSessionDoesNotReadPayment() {
        var result = DemoBalanceReader.read(
                true, payment, null, () -> true);

        assertTrue(result.isEmpty());
        verifyNoInteractions(payment);
    }

    @Test
    void missingOwnerCheckDoesNotReadPayment() {
        var result = DemoBalanceReader.read(
                true, payment, session, null);

        assertTrue(result.isEmpty());
        verifyNoInteractions(payment);
    }

    @Test
    void missingPaymentReturnsUnavailable() {
        var result = DemoBalanceReader.read(
                true, null, session, () -> true);

        assertTrue(result.isEmpty());
    }

    @Test
    void failedOwnerCheckDoesNotReadPayment() {
        var result = DemoBalanceReader.read(
                true, payment, session, () -> {
                    throw new IllegalStateException();
                });

        assertTrue(result.isEmpty());
        verifyNoInteractions(payment);
    }

    @Test
    void missingBalanceReturnsUnavailable() {
        var result = DemoBalanceReader.read(
                true, payment, session, () -> true);

        assertTrue(result.isEmpty());
    }
}
