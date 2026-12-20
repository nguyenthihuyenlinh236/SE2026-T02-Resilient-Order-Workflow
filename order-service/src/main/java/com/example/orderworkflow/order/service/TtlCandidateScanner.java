package com.example.orderworkflow.order.service;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;

@Component
public class TtlCandidateScanner {
    // Technical cap on rows materialized per call. There is no default page size.
    public static final int MAX_PAGE_SIZE = 1000;

    private final OrderStateRepository repository;

    public TtlCandidateScanner(OrderStateRepository repository) {
        this.repository = repository;
    }

    /**
     * Reads one advisory page. Pass null to start a sweep. Continue with the
     * returned cursor even if every claim was denied. A null next cursor ends
     * the sweep, and the next sweep starts again from null.
     */
    public Page scan(int limit, ExpiryCandidate after) {
        requirePageSize(limit);
        List<ExpiryCandidate> candidates = repository.findPendingExpired(limit, after);
        ExpiryCandidate next = candidates.size() == limit ? candidates.get(limit - 1) : null;
        return new Page(candidates, next);
    }

    @Transactional(readOnly = true, timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public SweepPage scanSweep(int limit, ExpiryCandidate after, OffsetDateTime cutoff) {
        requireIndependentScan();
        requirePageSize(limit);
        OffsetDateTime sweepCutoff = cutoff == null ? repository.expirySweepCutoff() : cutoff;
        return new SweepPage(sweepCutoff, repository.findPendingExpired(limit, after, sweepCutoff));
    }

    static void requireIndependentScan() {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("TTL sweep requires its own read-only transaction");
        }
    }

    static void requirePageSize(int limit) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("TTL page size must be between 1 and " + MAX_PAGE_SIZE);
        }
    }

    public record SweepPage(OffsetDateTime cutoff, List<ExpiryCandidate> candidates) {
        public SweepPage {
            candidates = List.copyOf(candidates);
        }
    }

    public record Page(List<ExpiryCandidate> candidates, ExpiryCandidate nextCursor) {
        public Page {
            candidates = List.copyOf(candidates);
        }
    }
}
