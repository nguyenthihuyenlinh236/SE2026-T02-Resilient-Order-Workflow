package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.*;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.repository.*;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.ReleaseScope;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.Outcome;
import com.example.orderworkflow.order.service.ReleaseContinuation;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@EnabledIfSystemProperty(named="test.inventory.runtime.jar", matches=".+")
class RealInventoryReleaseIntegrationTests extends InventoryRuntimeFixture {
    @Autowired CompensationContinuationCoordinator coordinator;

    @Override void configure(Map<String,String> env) {
        env.put("INVENTORY_CANONICAL_RELEASE_ENABLED","true");
    }

    @Test
    void autonomousReleaseAfterExpiredClaimWithLostReceipt() throws Exception {
        var forward = create();
        var runner = reserveRunner(origin);
        assertEquals(ForwardRunner.Outcome.OBSERVED,runner.runOnce(forward), () ->
                jdbc.queryForObject("SELECT CASE WHEN error_code ~ '^HTTP_[0-9]{3}$' THEN error_code ELSE 'IO' END FROM saga_attempts",String.class)
                + " Gate count " + jdbc.queryForObject("SELECT count(*) FROM gate_invocations",Integer.class));
        var id = forward.orderId();
        var saga = sagas.findByOrderId(id).orElseThrow().sagaId();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=? AND status='RESERVED'",
                        Integer.class,id)==1);
        assertEquals(ForwardRunner.Outcome.ADVANCED,runner.runOnce(forward));
        assertEquals(2,inventory.queryForObject("SELECT reserved_quantity FROM inventory",Integer.class));
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",id);
        var claim = machine.claimExpired(id,forward.claim().token(),forward.claim().generation());
        assertNotNull(claim);
        var branch = ContinuationBranch.EXPIRY;
        var intent = coordinator.tick(id,claim,branch,Optional.empty()).materialization().createdIntent();
        assertNotNull(intent);
        assertEquals("RELEASE",intent.operation());
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?",UUID.class,intent.id());
        var scope = new ReleaseScope(id,saga,step,intent.id(),intent.commandId(),intent.key(),intent.hash(),
                branch,new Owner(claim.token(),claim.generation()));
        var transport = new InventoryReleaseTransport(settings,tls,json);
        var calls = new AtomicInteger();
        var caller = new ReleaseCompensationCaller(retry,send -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(1,calls.incrementAndGet());
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND attempt_id=? AND kind='SEND'",
                    Integer.class,step,send.sendAttemptId()));
            assertEquals(200,transport.invoke(send));
            throw new IOException("Fixture discarded committed owner receipt");
        });
        var work = new ReleaseContinuation(jdbc,caller,coordinator);
        assertEquals(Outcome.REJECTED,work.advance(scope,forward.claim()));
        var lane = Executors.newSingleThreadScheduledExecutor();
        var done = new CompletableFuture<Void>();
        try {
            var future = lane.scheduleWithFixedDelay(() -> {
                if (done.isDone()) return;
                try {
                    var outcome = work.advance(scope,claim);
                    if (outcome == Outcome.EVIDENCE_APPLIED_OR_REPLAYED) {
                        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM outbox_events",Integer.class));
                    }
                    if (outcome == Outcome.TERMINAL_APPLIED) done.complete(null);
                    assertNotEquals(Outcome.REJECTED,outcome);
                } catch (Throwable failure) {
                    done.completeExceptionally(failure);
                }
            },0,250,TimeUnit.MILLISECONDS);
            done.get(18,TimeUnit.SECONDS);
            future.cancel(false);
        } finally {
            lane.shutdownNow();
            assertTrue(lane.awaitTermination(5,TimeUnit.SECONDS));
        }
        assertEquals(Outcome.REJECTED,work.advance(scope,claim));
        assertEquals(1,calls.get());
        assertEquals("EXPIRED",jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?",String.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM outbox_events",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",Integer.class,step));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=? AND status='RELEASED'",Integer.class,intent.id()));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=? AND decision='ACCEPTED'",Integer.class,intent.id()));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM saga_obligations WHERE status='OPEN'",Integer.class));
        assertEquals(0,inventory.queryForObject("SELECT reserved_quantity FROM inventory",Integer.class));
        assertEquals(10,inventory.queryForObject("SELECT on_hand_quantity FROM inventory",Integer.class));
        assertEquals(1,inventory.queryForObject("SELECT count(*) FROM inventory_journal_proof_history WHERE operation='RELEASE'",Integer.class));
    }
}
