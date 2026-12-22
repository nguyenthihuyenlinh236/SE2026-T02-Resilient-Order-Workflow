package com.example.orderworkflow.order.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class CaptureClosureWorkerTests {
    @Test
    void singleSchedulerStopsAndJoinsItsThread() throws Exception {
        var caller = mock(CaptureClosureCaller.class);
        var entered = new CountDownLatch(1);
        var thread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        when(caller.fence()).thenAnswer(call -> {
            thread.set(Thread.currentThread());
            entered.countDown();
            return null;
        });
        var worker = new CaptureClosureWorker(caller);
        try {
            worker.start();
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(worker.isRunning());
        } finally {
            worker.stop();
        }
        assertFalse(worker.isRunning());
        thread.get().join(1000);
        assertFalse(thread.get().isAlive());
        verify(caller).fence();
        verifyNoMoreInteractions(caller);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void interruptedStopFencesSurvivorUntilTermination(boolean blockAdmission) throws Exception {
        var caller = mock(CaptureClosureCaller.class);
        var row = mock(CaptureClosureCaller.Row.class);
        var id = java.util.UUID.randomUUID();
        when(row.id()).thenReturn(id);
        when(row.lane()).thenReturn("ADMIT");
        var work = new CaptureClosureCaller.Work(row, mock(DurableRetryRepository.Owner.class),
                mock(DurableRetryRepository.Started.class));
        var blocked = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var restarted = new CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicReference<Thread>();
        Runnable stall = () -> {
            first.set(Thread.currentThread());
            blocked.countDown();
            while (true) {
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
                    return;
                } catch (InterruptedException ignored) {
                    interrupted.countDown(); // JDBC/IO may survive shutdownNow.
                }
            }
        };
        when(caller.fence()).thenReturn(id);
        when(caller.page(any(), eq(id))).thenAnswer(call -> {
            if (first.get() != null) {
                restarted.countDown();
                return java.util.List.of();
            }
            if (!blockAdmission) stall.run();
            return java.util.List.of(row);
        });
        when(caller.admit(row, null)).thenAnswer(call -> {
            if (blockAdmission) stall.run();
            return work;
        });
        var worker = new CaptureClosureWorker(caller);
        try {
            worker.start();
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            Thread.currentThread().interrupt();
            try {
                worker.stop();
            } finally {
                assertTrue(Thread.interrupted());
            }
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            assertFalse(worker.isRunning());
            assertThrows(IllegalStateException.class, worker::start);
            verify(caller).fence();
            release.countDown();
            first.get().join(3000);
            assertFalse(first.get().isAlive());
            verify(caller, times(blockAdmission ? 1 : 0)).admit(any(), any());
            verify(caller, never()).send(any());
            worker.start();
            worker.start();
            assertTrue(restarted.await(3, TimeUnit.SECONDS));
            verify(caller, times(2)).page(any(), eq(id));
        } finally {
            release.countDown();
            worker.stop();
        }
    }
}
