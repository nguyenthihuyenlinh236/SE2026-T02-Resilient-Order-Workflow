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
}
