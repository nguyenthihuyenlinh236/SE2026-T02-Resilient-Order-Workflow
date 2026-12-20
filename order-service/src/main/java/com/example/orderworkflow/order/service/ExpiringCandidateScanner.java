package com.example.orderworkflow.order.service;

import java.time.OffsetDateTime;
import java.util.List;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCandidate;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCursor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ExpiringCandidateScanner {
    private final OrderStateRepository repository;

    public ExpiringCandidateScanner(OrderStateRepository repository) {
        this.repository = repository;
    }

    /** Reads an advisory page with observed credentials from the same row as its cursor. */
    @Transactional(readOnly = true, timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public Page scan(int limit, ExpiringCursor after, OffsetDateTime cutoff) {
        TtlCandidateScanner.requireIndependentScan();
        TtlCandidateScanner.requirePageSize(limit);
        OffsetDateTime sweepCutoff = cutoff == null ? repository.expirySweepCutoff() : cutoff;
        return new Page(sweepCutoff, repository.findExpiringCandidates(limit, after, sweepCutoff));
    }

    public record Page(OffsetDateTime cutoff, List<ExpiringCandidate> candidates) {
        public Page {
            candidates = List.copyOf(candidates);
        }
    }
}
