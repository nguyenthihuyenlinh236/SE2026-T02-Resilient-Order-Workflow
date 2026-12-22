package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PaymentEvidenceSchedulerTests {
    static final String PREFIX = "payment.evidence-delivery.";
    static final String PAIR = "ORD-1:01234567-89ab-cdef-0123-456789abcdef";
    static final String DB = "gate_payment_0123456789abcdef0123456789abcdef";
    static final String MARKER = "12345678-1234-1234-1234-123456789012";

    static ApplicationContextRunner context() {
        return new ApplicationContextRunner().withUserConfiguration(PaymentEvidenceSchedulerConfiguration.class);
    }

    static ApplicationContextRunner enabled() {
        return context().withPropertyValues("spring.profiles.active=payment-evidence-it",
                PREFIX + "scheduler.enabled=true", PREFIX + "fixture-sender-enabled=true",
                PREFIX + "fixture-enqueue-enabled=true", PREFIX + "fixture-capture-cohort=" + PAIR,
                PREFIX + "order-origin=https://127.0.0.1:8443", PREFIX + "ssl-bundle=test",
                "spring.flyway.enabled=false", "spring.sql.init.mode=never",
                "ORDER_INTERNAL_PAYMENT_TOKEN=" + "a".repeat(43));
    }

    @Test
    void disabledNeedsNoInfrastructure() {
        context().run(c -> assertThat(c).doesNotHaveBean(PaymentEvidenceScheduler.class));
        context().withPropertyValues(PREFIX + "scheduler.enabled=false")
                .run(c -> assertThat(c).doesNotHaveBean(PaymentEvidenceScheduler.class));
        enabled().withBean(DataSource.class, () -> mock(DataSource.class)).run(c -> assertThat(c).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scheduler.enabled=TRUE", "scheduler.enabled=1", "fixture-sender-enabled=false",
            "fixture-enqueue-enabled=false", "order-origin=https://example.org:443",
            "order-origin=http://localhost:8443", "order-origin=https://localhost:65536",
            "fixture-capture-cohort=", "fixture-capture-cohort=*", "fixture-capture-cohort=" + PAIR + ",",
            "fixture-capture-cohort=" + PAIR + "," + PAIR, "fixture-capture-cohort=ORD:1-1-1-1-1",
            "scheduler.database=payment_db", "scheduler.fixture-id=bad", "ssl-bundle=",
            "!spring.profiles.active=payment-evidence-it,prod", "!spring.profiles.active=prod",
            "!spring.lifecycle.timeout-per-shutdown-phase=9s", "!ORDER_INTERNAL_PAYMENT_TOKEN=bad"})
    void invalidBeforeConnecting(String entry) {
        enabled().withPropertyValues(entry.startsWith("!") ? entry.substring(1) : PREFIX + entry)
                .withInitializer(ctx -> ctx.getBeanFactory().registerSingleton("dataSource",
                        new PaymentEvidenceSchedulerConfiguration.FixtureDatabase(1, DB, "fixture_0123456789abcdef",
                                "unused", "1", 1, 1, PAIR)))
                .withBean(PaymentEvidenceSender.class, () -> mock(PaymentEvidenceSender.class))
                .run(c -> {
                    assertThat(c).hasFailed();
                    assertThat(c.getStartupFailure()).hasMessage("Invalid isolated Payment Evidence scheduler configuration");
                });
    }

    // Answer only the worker's calls. Tests never drive polling themselves.
    static PaymentEvidenceSender sender(Runnable action) {
        return mock(PaymentEvidenceSender.class, call -> {
            if (call.getMethod().getName().equals("runOnce")) {
                action.run();
                return false;
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
        });
    }

    @Test
    void fixedDelayAfterSlowFailureAndNoCatchUp() throws Exception {
        var calls = new AtomicInteger();
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var finished = new AtomicLong();
        var delay = new AtomicLong();
        var worker = new PaymentEvidenceScheduler(sender(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (calls.incrementAndGet() == 1) {
                first.countDown();
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(900));
                finished.set(System.nanoTime());
                throw new IllegalStateException("fixture");
            }
            delay.set(System.nanoTime() - finished.get());
            second.countDown();
        }), () -> {});
        worker.start();
        try {
            worker.start();
            assertThat(first.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(second.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(delay.get()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(490));
        } finally {
            worker.stop();
        }
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void boundedStopRetainsBlockedWorkerUntilItReallyExits() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var callbacks = new AtomicInteger();
        var interrupts = new AtomicInteger();
        var thread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var worker = new PaymentEvidenceScheduler(sender(() -> {
            thread.set(Thread.currentThread());
            entered.countDown();
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    interrupts.incrementAndGet(); // Driver ignores interruption.
                }
            }
        }), () -> {});
        worker.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            var concurrent = new Thread(() -> worker.stop(callbacks::incrementAndGet));
            concurrent.start();
            worker.stop(callbacks::incrementAndGet);
            concurrent.join(1500);
            assertThat(concurrent.isAlive()).isFalse();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(9900L, 11500L);
            assertThat(interrupts.get()).isOne();
            worker.stop(callbacks::incrementAndGet);
            var interrupted = new Thread(() -> {
                Thread.currentThread().interrupt();
                worker.stop(() -> {
                    if (Thread.currentThread().isInterrupted()) callbacks.incrementAndGet();
                });
            });
            interrupted.start();
            interrupted.join(1500);
            assertThat(callbacks.get()).isEqualTo(4);
            assertThat(worker.isRunning()).isFalse();
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
        } finally {
            release.countDown();
            worker.stop();
        }
        thread.get().join(2000);
        assertThat(thread.get().isAlive()).isFalse();
        assertThat(interrupts.get()).isOne();
        worker.start();
        worker.stop();
    }

    @Test
    void stopDuringDatabaseCheckCancelsAdmissionWithoutWaitingForJdbc() throws Exception {
        var checking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var worker = new PaymentEvidenceScheduler(sender(calls::incrementAndGet), () -> {
            checking.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("database check timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        });
        var start = new java.util.concurrent.FutureTask<Void>(worker::start, null);
        var starter = new Thread(start);
        starter.start();
        try {
            assertThat(checking.await(2, TimeUnit.SECONDS)).isTrue();
            worker.stop();
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
        } finally {
            release.countDown();
            starter.join(3000);
        }
        start.get(1, TimeUnit.SECONDS);
        assertThat(worker.isRunning()).isFalse();
        assertThat(calls.get()).isZero();
    }

    @Test
    void interruptedStopPreservesFlagAndCallsBackOnce() {
        var callbacks = new AtomicInteger();
        var worker = new PaymentEvidenceScheduler(sender(() -> {}), () -> {});
        worker.start();
        Thread.currentThread().interrupt();
        try {
            worker.stop(callbacks::incrementAndGet);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(callbacks.get()).isOne();
        } finally {
            Thread.interrupted();
            worker.stop();
        }
    }
}
