package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal fixture entry point for an already authenticated and validated Capture command. */
final class ExperimentalCaptureAttemptAdapter {
    private final TransactionTemplate read;
    private final TransactionTemplate effect;
    private final CanonicalCaptureReplayRepository journal;
    private final PaymentAttemptAuthorityClient authority;
    private final CanonicalCaptureService capture;

    ExperimentalCaptureAttemptAdapter(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository journal, PaymentAttemptAuthorityClient authority,
            CanonicalCaptureService capture) {
        this.journal = journal;
        this.authority = authority;
        this.capture = capture;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        effect = new TransactionTemplate(transactions);
        effect.setTimeout(4);
    }

    JsonNode captureAuthenticated(CanonicalCaptureCommand command) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw CaptureAttemptBudget.unavailable();
        }
        var budget = new CaptureAttemptBudget(System::nanoTime);
        try {
            budget.beginReplay();
            Optional<JsonNode> replay = read.execute(status -> {
                capture.boundStatements(budget.remainingPhase());
                var saved = journal.replayForAuthenticatedOrder(command);
                budget.finishPhase();
                return saved;
            });
            budget.finishPhase();
            if (replay.isPresent()) return replay.orElseThrow();

            var grant = authority.lookup(command, budget.beginAuthority());
            budget.finishPhase();
            budget.beginLocks();
            var result = effect.execute(status -> {
                capture.boundStatements(budget.remainingPhase());
                return capture.captureWithGate(command, grant, budget);
            });
            // A late or failed commit response is unknown to the caller. Replay resolves it.
            budget.finishPhase();
            return result;
        } catch (DataAccessException | TransactionException e) {
            throw CaptureAttemptBudget.unavailable();
        }
    }

}
