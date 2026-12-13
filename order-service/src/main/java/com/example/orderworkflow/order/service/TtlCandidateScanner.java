package com.example.orderworkflow.order.service;

import java.util.List;

import org.springframework.stereotype.Component;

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
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("TTL page size must be between 1 and " + MAX_PAGE_SIZE);
        }
        List<ExpiryCandidate> candidates = repository.findPendingExpired(limit, after);
        ExpiryCandidate next = candidates.size() == limit ? candidates.get(limit - 1) : null;
        return new Page(candidates, next);
    }

    public record Page(List<ExpiryCandidate> candidates, ExpiryCandidate nextCursor) {
        public Page {
            candidates = List.copyOf(candidates);
        }
    }
}
