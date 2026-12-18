package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction;
import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationMaterialization;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Executes one caller-selected compensation step through the existing transaction boundaries. */
@Service
public class CompensationContinuationCoordinator {
    public sealed interface VerifiedEvidence permits InventoryEvidence, RefundEvidence { }
    public record InventoryEvidence(UUID id) implements VerifiedEvidence { }
    public record RefundEvidence(UUID id) implements VerifiedEvidence { }

    public enum Outcome { EVIDENCE_APPLIED_OR_REPLAYED, INTENT_CREATED, WAITING, TERMINAL_APPLIED, REJECTED }
    public record TickResult(Outcome outcome, CompensationMaterialization materialization) { }

    private final InventoryCompensationProgress inventory;
    private final RefundEvidenceProgress refunds;
    private final CompensationIntentCoordinator intents;
    private final OrderStateMachine machine;
    private final Duration lockTimeout;

    public CompensationContinuationCoordinator(InventoryCompensationProgress inventory, RefundEvidenceProgress refunds,
            CompensationIntentCoordinator intents, OrderStateMachine machine,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout) {
        this.inventory = inventory;
        this.refunds = refunds;
        this.intents = intents;
        this.machine = machine;
        this.lockTimeout = lockTimeout;
    }

    public TickResult tick(String orderId, Claim claim, ContinuationBranch expectedBranch,
            Optional<VerifiedEvidence> evidence) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Compensation continuation requires no ambient transaction");
        }
        Objects.requireNonNull(orderId);
        Objects.requireNonNull(claim);
        Objects.requireNonNull(expectedBranch);
        if (evidence.isPresent()) {
            // Each progress service checks the persisted Evidence and the live claim under its write lock.
            boolean accepted = evidence.get() instanceof InventoryEvidence proof
                    ? inventory.advance(orderId, claim.token(), claim.generation(), proof.id())
                    : refunds.advance(orderId, claim.token(), claim.generation(), ((RefundEvidence) evidence.get()).id());
            return new TickResult(accepted ? Outcome.EVIDENCE_APPLIED_OR_REPLAYED : Outcome.REJECTED, null);
        }
        var materialized = intents.materializeContinuation(orderId, claim.token(), claim.generation(), expectedBranch);
        if (materialized.createdIntent() != null) return new TickResult(Outcome.INTENT_CREATED, materialized);
        if (materialized.decision().action() != CompensationAction.TERMINAL_CHECK) {
            return new TickResult(Outcome.WAITING, materialized);
        }
        var transition = machine.finishCompensationContinuation(orderId, claim.token(), claim.generation(),
                expectedBranch, lockTimeout);
        return new TickResult(transition == OrderStateMachine.Transition.APPLIED
                ? Outcome.TERMINAL_APPLIED : Outcome.REJECTED, materialized);
    }
}
