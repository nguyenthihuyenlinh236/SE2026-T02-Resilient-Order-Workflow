package com.example.orderworkflow.order;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import static com.example.orderworkflow.order.InteractiveDemoOracle.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InteractiveDemoOracleTests {

    private ConfirmedOrder order(String id, int quantity, String amount) {
        return new ConfirmedOrder(id, quantity, new BigDecimal(amount), 1, 1, 1);
    }

    @Test
    void threeOrdersOneSession() {
        var first = order("ORD-1", 1, "100.00");
        var second = order("ORD-2", 2, "200.00");
        var third = order("ORD-3", 3, "300.00");

        verifyConfirmed(List.of(first),
                new Snapshot(new BigDecimal("900.00"), 10, 0, 1));

        verifyConfirmed(List.of(first, second),
                new Snapshot(new BigDecimal("700.00"), 10, 0, 3));

        verifyConfirmed(List.of(first, second, third),
                new Snapshot(new BigDecimal("400.00"), 10, 0, 6));
    }

    @Test
    void rejectDuplicateOrder() {
        var first = order("ORD-1", 1, "100.00");
        assertThrows(AssertionError.class, () ->
                verifyConfirmed(List.of(first, first),
                        new Snapshot(new BigDecimal("800.00"), 10, 0, 2)));
    }

    @Test
    void rejectIncorrectAmount() {
        assertThrows(AssertionError.class, () ->
                verifyConfirmed(List.of(order("ORD-1", 3, "200.00")),
                        new Snapshot(new BigDecimal("700.00"), 10, 0, 3)));
    }

    @Test
    void rejectDuplicateEffects() {
        for (var counts : List.of(
                new int[]{2, 1, 1},
                new int[]{1, 2, 1},
                new int[]{1, 1, 2})) {
            var wrong = new ConfirmedOrder("ORD-1", 1,
                    new BigDecimal("100.00"),
                    counts[0], counts[1], counts[2]);
            assertThrows(AssertionError.class, () ->
                    verifyConfirmed(List.of(wrong),
                            new Snapshot(new BigDecimal("900.00"), 10, 0, 1)));
        }
    }

    @Test
    void rejectBalanceReset() {
        assertThrows(AssertionError.class, () ->
                verifyConfirmed(List.of(order("ORD-1", 1, "100.00")),
                        new Snapshot(INITIAL_BALANCE, 10, 0, 1)));
    }

    @Test
    void rejectStockMismatch() {
        assertThrows(AssertionError.class, () ->
                verifyConfirmed(List.of(order("ORD-1", 2, "200.00")),
                        new Snapshot(new BigDecimal("800.00"), 10, 0, 1)));
    }

    @Test
    void rejectInvalidQuantity() {
        assertThrows(IllegalArgumentException.class, () -> expectedAmount(0));
        assertThrows(IllegalArgumentException.class, () -> expectedAmount(-1));
    }
}
