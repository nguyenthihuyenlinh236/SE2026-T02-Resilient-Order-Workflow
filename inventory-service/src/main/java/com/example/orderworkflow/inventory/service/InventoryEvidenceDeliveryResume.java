package com.example.orderworkflow.inventory.service;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal remediation for the isolated delivery fixture. There is no public resume route. */
@Service
@ConditionalOnProperty(name = "inventory.evidence-delivery.fixture-sender-enabled", havingValue = "true")
public class InventoryEvidenceDeliveryResume {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryEvidenceDeliveryResume.class);
    private static final Pattern AUDIT_IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

    /** A trusted caller adapter verifies authority for this operation and remediation reference. */
    public interface Authority {
        Optional<Approval> authorize(UUID operationId);
    }

    public record Approval(String actorId, String remediationReference) {
        public Approval {
            if (actorId == null || !AUDIT_IDENTIFIER.matcher(actorId).matches()
                    || remediationReference == null || !AUDIT_IDENTIFIER.matcher(remediationReference).matches()) {
                throw new IllegalArgumentException("Resume requires safe actor and remediation audit identifiers");
            }
        }
    }

    private final JdbcTemplate jdbc;
    private final Optional<Authority> authority;
    private final TransactionTemplate transaction;

    InventoryEvidenceDeliveryResume(JdbcTemplate jdbc, Optional<Authority> authority, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.authority = authority;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(1);
    }

    public boolean resumeHeld(UUID operationId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence resume must run outside an Inventory transaction");
        }
        var approval = authority.flatMap(provider -> provider.authorize(operationId));
        return approval.map(actor -> Boolean.TRUE.equals(transaction.execute(status -> resume(operationId, actor))))
                .orElse(false);
    }

    private boolean resume(UUID operationId, Approval actor) {
        var resumed = jdbc.query("""
                UPDATE inventory_evidence_delivery
                SET state = 'PENDING', next_action = 'POST', next_attempt_at = clock_timestamp()
                WHERE operation_id = ? AND state = 'HELD'
                RETURNING attempt_count, last_failure_code
                """, (row, number) -> new Resumed(row.getLong(1), row.getString(2)), operationId);
        if (resumed.isEmpty()) return false;

        var prior = resumed.get(0);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                LOG.info("Inventory Evidence delivery resumed operationId={} actorId={} remediationReference={}"
                                + " attemptCount={} priorFailureCode={}", operationId, actor.actorId(),
                        actor.remediationReference(), prior.attemptCount(), prior.failureCode());
            }
        });
        return true;
    }

    private record Resumed(long attemptCount, String failureCode) {}
}
