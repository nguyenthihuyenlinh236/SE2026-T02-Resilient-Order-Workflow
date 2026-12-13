package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaRepository;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** An explicitly constructed component. There is no production scheduler. */
public final class ForwardSagaOrchestrator {
    private final SagaRepository saga;
    private final SagaPersistenceRepository persistence;
    private final ForwardHttpClient inventory;
    private final ForwardHttpClient payment;

    public ForwardSagaOrchestrator(SagaRepository saga, SagaPersistenceRepository persistence,
            ForwardHttpClient inventory, ForwardHttpClient payment) {
        this.saga = saga;
        this.persistence = persistence;
        this.inventory = inventory;
        this.payment = payment;
    }

    public Optional<Claim> claimInitialReserve(String orderId, Duration lease) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Initial claim requires committed Order state");
        }
        var pending = saga.findByOrderId(orderId);
        if (pending.isEmpty() || !"SUCCESS".equals(pending.get().branch())
                || saga.findSteps(pending.get().sagaId()).stream()
                        .noneMatch(step -> "RESERVE".equals(step.operation()) && "NOT_STARTED".equals(step.status()))) {
            return Optional.empty();
        }
        return persistence.initialClaim(orderId, lease);
    }

    public ForwardHttpClient.Observation dispatch(UUID stepId, Claim claim)
            throws IOException, InterruptedException {
        return dispatch(stepId, claim, false);
    }

    ForwardHttpClient.Observation dispatchFirst(UUID stepId, Claim claim) throws IOException, InterruptedException {
        return dispatch(stepId, claim, true);
    }

    private ForwardHttpClient.Observation dispatch(UUID stepId, Claim claim, boolean first)
            throws IOException, InterruptedException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Forward HTTP requires no enclosing Order transaction");
        }
        var step = saga.findStep(stepId).orElseThrow();
        var client = switch (step.operation()) {
            case "RESERVE", "COMMIT" -> inventory;
            case "CAPTURE" -> payment;
            default -> throw new IllegalArgumentException("Unsupported forward operation");
        };
        var attempt = first ? saga.insertFirstForwardSend(stepId, claim.token(), claim.generation())
                : saga.insertAttempt(stepId, "SEND", claim.token(), claim.generation());
        try {
            var observation = client.send(step, claim.token(), claim.generation());
            if (observation.httpStatus() != 200) {
                saga.markForwardSendUncertain(stepId, attempt, claim.token(), claim.generation());
                saga.finishAttempt(attempt, "UNKNOWN", "HTTP_" + observation.httpStatus(), null);
            } else {
                saga.finishAttempt(attempt, "OBSERVED", null, null);
            }
            return observation;
        } catch (IOException | InterruptedException unavailable) {
            saga.markForwardSendUncertain(stepId, attempt, claim.token(), claim.generation());
            saga.finishAttempt(attempt, "UNKNOWN", null, null);
            throw unavailable;
        }
    }
}
