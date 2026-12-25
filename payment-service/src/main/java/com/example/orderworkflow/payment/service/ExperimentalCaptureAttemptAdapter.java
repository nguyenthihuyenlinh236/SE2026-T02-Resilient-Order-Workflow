package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.CaptureSqlDeadline;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal fixture entry point for an already authenticated and validated Capture command. */
final class ExperimentalCaptureAttemptAdapter {
    private final TransactionTemplate read;
    private final TransactionTemplate effect;
    private final CanonicalCaptureReplayRepository journal;
    private final PaymentAttemptAuthorityClient authority;
    private final CanonicalCaptureService capture;
    private final LongSupplier clock;
    private final PaymentDemoAdmissionCapability demo;

    ExperimentalCaptureAttemptAdapter(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository journal, PaymentAttemptAuthorityClient authority,
            CanonicalCaptureService capture) {
        this(transactions, journal, authority, capture, System::nanoTime);
    }

    ExperimentalCaptureAttemptAdapter(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository journal, PaymentAttemptAuthorityClient authority,
            CanonicalCaptureService capture, LongSupplier clock) {
        this(transactions, journal, authority, capture, clock, null);
    }

    ExperimentalCaptureAttemptAdapter(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository journal, PaymentAttemptAuthorityClient authority,
            CanonicalCaptureService capture, LongSupplier clock,
            PaymentDemoAdmissionCapability demo) {
        this.journal = journal;
        this.authority = authority;
        this.capture = capture;
        this.clock = clock;
        this.demo = demo;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        effect = new TransactionTemplate(transactions);
        effect.setTimeout(4);
    }

    JsonNode captureAuthenticated(CanonicalCaptureCommand command) {
        return captureAuthenticated(command, null);
    }

    JsonNode captureAuthenticated(CanonicalCaptureCommand command, Consumer<CaptureAttemptBudget.Timing> observer) {
        var budget = new CaptureAttemptBudget(clock, observer);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw CaptureAttemptBudget.unavailable();
        }
        try {
            if (demo != null && !demo.permitsPrincipal(command.ownerPrincipalId())) {
                throw new PaymentException(409, "GATE_DENIED",
                        "Isolated demo principal does not match");
            }

            budget.beginReplay();
            Optional<JsonNode> replay = inTransaction(read, budget,
                    () -> demo == null
                            ? journal.replayForAuthenticatedOrder(command)
                            : journal.replayForDemo(command,
                                    demo.sessionId(),
                                    demo.principalId(),
                                    demo.maxAttempts()));
            if (replay.isPresent()) return replay.orElseThrow();

            var authorityTime = budget.beginAuthority();
            CanonicalCaptureService.VerifiedAttempt grant;
            try {
                grant = authority.lookup(command, authorityTime);
            } finally {
                budget.reportPhase();
            }
            budget.finishPhase();
            budget.beginLocks();
            if (demo == null) {
                return inTransaction(effect, budget,
                        () -> capture.captureWithGate(command, grant, budget));
            }

            if (!demo.permitsPrincipal(grant.principalId())
                    || !demo.permitsPrincipal(command.ownerPrincipalId())) {
                throw new PaymentException(409, "GATE_DENIED",
                        "Isolated demo principal does not match");
            }

            return inTransaction(effect, budget,
                    () -> capture.captureWithGate(command, grant, budget, demo));
        } catch (DataAccessException | TransactionException e) {
            throw CaptureAttemptBudget.unavailable();
        } finally {
            budget.reportPhase();
        }
    }

    private <T> T inTransaction(TransactionTemplate transaction, CaptureAttemptBudget budget, Supplier<T> work) {
        T result = CaptureSqlDeadline.within(budget::remainingPhase, () -> transaction.execute(status -> {
            // The phase started before connection checkout and transaction setup.
            budget.finishPhase();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    capture.boundCommit();
                }
            });
            return work.get();
        }));
        // A late commit response is unavailable to the caller even when the debit committed.
        budget.finishPhase();
        return result;
    }
}
