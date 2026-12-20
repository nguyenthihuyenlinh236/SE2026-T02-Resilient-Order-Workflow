package com.example.orderworkflow.order.repository;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit, single-shot caller. No Spring registration, scanner, retry loop or owner adapter. */
public final class ReleaseCompensationCaller {
    public record ReleaseScope(String orderId, UUID sagaId, UUID stepId, UUID intentId, UUID commandId,
            String key, String hash, ContinuationBranch branch, Owner owner) {
        @Override public String toString() { return "ReleaseScope[redacted]"; }
    }

    public record ReleaseWaiter(ReleaseScope scope, long revision, UUID nonce, Instant dueAt) {
        @Override public String toString() { return "ReleaseWaiter[redacted]"; }
    }

    public record CommittedReleaseSend(ReleaseWaiter waiter, UUID sendAttemptId, String reservationId,
            String canonicalPayload, String hashVersion, String correlationId) {
        @Override public String toString() { return "CommittedReleaseSend[redacted]"; }
    }

    public enum Result { REFUSED, UNKNOWN_RECORDED, RECONCILE }

    private final DurableRetryRepository retry;
    private final ReleaseOwnerTransport transport;

    public ReleaseCompensationCaller(DurableRetryRepository retry, ReleaseOwnerTransport transport) {
        this.retry = java.util.Objects.requireNonNull(retry);
        this.transport = java.util.Objects.requireNonNull(transport);
    }

    public Optional<ReleaseWaiter> prepare(ReleaseScope scope) {
        return retry.prepareRelease(scope);
    }

    public Result execute(ReleaseWaiter waiter) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return Result.REFUSED;
        // Keep commit exceptions outside the transport handler. Never reconstruct a lost snapshot.
        var committed = retry.consumeRelease(waiter);
        if (committed.isEmpty()) return Result.REFUSED;
        var send = committed.get();
        try {
            // The entire HTTP response space maps to UNKNOWN, including RELEASED and 4xx.
            transport.invoke(send);
        } catch (IOException | RuntimeException unavailable) {
            // No transport retry or exception content in durable diagnostics.
        }
        return retry.completeRelease(send, Optional.empty()) ? Result.UNKNOWN_RECORDED : Result.RECONCILE;
    }
}
