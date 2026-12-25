package com.example.orderworkflow.order;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

final class InteractiveDemoOracle {
    static final int INITIAL_STOCK = 10;
    static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000.00");
    static final BigDecimal UNIT_PRICE = new BigDecimal("100.00");

    record ConfirmedOrder(
            String orderId, int quantity, BigDecimal amount,
            int debits, int commits, int outboxes) {}

    record Snapshot(
            BigDecimal balance, int onHand, int reserved, int sold) {}

    static BigDecimal expectedAmount(int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("Invalid quantity");
        }
        return UNIT_PRICE.multiply(BigDecimal.valueOf(quantity));
    }

    static void verifyConfirmed(List<ConfirmedOrder> orders, Snapshot snapshot) {
        Set<String> identities = new HashSet<>();
        BigDecimal spent = BigDecimal.ZERO;
        int sold = 0;

        for (var order : orders) {
            assertThat(order.orderId()).isNotBlank();
            assertThat(identities.add(order.orderId()))
                    .as("Distinct order identity").isTrue();

            BigDecimal amount = expectedAmount(order.quantity());
            assertThat(order.amount()).isEqualByComparingTo(amount);
            assertThat(order.debits()).isOne();
            assertThat(order.commits()).isOne();
            assertThat(order.outboxes()).isOne();

            spent = spent.add(amount);
            sold = Math.addExact(sold, order.quantity());
        }

        assertThat(sold).isLessThanOrEqualTo(INITIAL_STOCK);
        assertThat(spent).isLessThanOrEqualTo(INITIAL_BALANCE);
        assertThat(snapshot.balance())
                .isEqualByComparingTo(INITIAL_BALANCE.subtract(spent));
        assertThat(snapshot.onHand()).isEqualTo(INITIAL_STOCK);
        assertThat(snapshot.reserved()).isZero();
        assertThat(snapshot.sold()).isEqualTo(sold);
    }

    private InteractiveDemoOracle() {}
}
