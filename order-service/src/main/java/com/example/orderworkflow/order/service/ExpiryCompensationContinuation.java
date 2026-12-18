package com.example.orderworkflow.order.service;

import java.util.Optional;

import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.TickResult;
import org.springframework.stereotype.Service;

/** Claims one TTL candidate and runs at most one expiry tick after the claim commits. */
@Service
public class ExpiryCompensationContinuation {
    public record ClaimedTick(Claim claim, TickResult continuation) { }

    private final TtlClaimCoordinator claims;
    private final CompensationContinuationCoordinator continuation;

    public ExpiryCompensationContinuation(TtlClaimCoordinator claims, CompensationContinuationCoordinator continuation) {
        this.claims = claims;
        this.continuation = continuation;
    }

    /** Empty means claim denied. A thrown continuation error leaves the prior claim committed. */
    public Optional<ClaimedTick> run(ExpiryCandidate candidate) {
        return claims.claimWithAuthority(candidate).map(claim -> new ClaimedTick(claim,
                continuation.tick(candidate.orderId(), claim, ContinuationBranch.EXPIRY, Optional.empty())));
    }
}
