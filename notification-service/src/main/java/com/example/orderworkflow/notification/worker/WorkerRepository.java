package com.example.orderworkflow.notification.worker;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

class WorkerRepository {
    enum Outcome { SENT, UNKNOWN, FAILED, RETRYABLE_FAILURE }

    record Claim(UUID taskId, UUID token, int attempt, String notificationId,
                 String snapshot, boolean reconcile, String eventId) {
    }

    record Pending(UUID taskId, String status, int attempt, String notificationId, String snapshot, String eventId) {
    }

    record Recovery(UUID taskId, String eventId, int attempt) {
    }

    record Lease(UUID claimToken, OffsetDateTime leaseUntil, int attemptCount, String status) {
    }

    record Attempt(OffsetDateTime startedAt, OffsetDateTime retryNotBefore, OffsetDateTime finishedAt) {
    }

    record Backlog(long pending, long unknown, long background, long historicalHold) {
    }

    private final JdbcClient jdbc;

    WorkerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Optional<Claim> claim(WorkerRetryPolicy policy, Duration lease) {
        return jdbc.sql("""
                SELECT t.task_id, t.status, t.attempt_count AS attempt, t.notification_id,
                       t.payload_snapshot::text AS snapshot, i.event_id
                FROM notification.notification_tasks t JOIN notification.inbox_messages i USING (inbox_id)
                WHERE t.status IN ('PENDING', 'UNKNOWN') AND next_attempt_at <= statement_timestamp()
                ORDER BY next_attempt_at, task_id
                LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query(Pending.class).optional().map(task -> {
            OffsetDateTime now = now();
            UUID token = UUID.randomUUID();
            int attempt = Math.addExact(task.attempt(), 1);
            requireOne(jdbc.sql("""
                    UPDATE notification.notification_tasks
                    SET status = 'SENDING', claim_token = :token, lease_until = :lease,
                        attempt_count = :attempt, started_at = coalesce(started_at, :now), next_attempt_at = NULL
                    WHERE task_id = :id
                    """).param("token", token).param("lease", now.plus(lease)).param("attempt", attempt)
                    .param("now", now).param("id", task.taskId()).update());
            requireOne(jdbc.sql("""
                    INSERT INTO notification.notification_attempts (task_id, sequence_no, started_at, retry_not_before)
                    VALUES (:id, :attempt, :now, :retry)
                    """).param("id", task.taskId()).param("attempt", attempt).param("now", now)
                    .param("retry", now.plus(policy.after(attempt))).update());
            return new Claim(task.taskId(), token, attempt, task.notificationId(), task.snapshot(),
                    "UNKNOWN".equals(task.status()), task.eventId());
        });
    }

    @Transactional
    public Optional<Recovery> recoverExpired() {
        return jdbc.sql("""
                SELECT t.task_id, t.status, t.attempt_count AS attempt, t.notification_id,
                       t.payload_snapshot::text AS snapshot, i.event_id
                FROM notification.notification_tasks t JOIN notification.inbox_messages i USING (inbox_id)
                WHERE t.status = 'SENDING' AND t.lease_until <= statement_timestamp()
                  AND EXISTS (SELECT 1 FROM notification.notification_attempts a
                    WHERE a.task_id = t.task_id AND a.sequence_no = t.attempt_count
                      AND a.finished_at IS NULL AND a.retry_not_before IS NOT NULL)
                ORDER BY t.lease_until, t.task_id
                LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query(Pending.class).optional().map(task -> {
            Attempt attempt = lockAttempt(task.taskId(), task.attempt());
            OffsetDateTime now = now();
            finish(task.taskId(), task.attempt(), now, Outcome.UNKNOWN, "LEASE_EXPIRED");
            update(task.taskId(), "UNKNOWN", attempt.retryNotBefore(), null, null, "LEASE_EXPIRED");
            return new Recovery(task.taskId(), task.eventId(), task.attempt());
        });
    }

    @Transactional
    public boolean complete(Claim claim, Outcome outcome, UUID receipt) {
        var current = jdbc.sql("""
                SELECT claim_token, lease_until, attempt_count, status
                FROM notification.notification_tasks WHERE task_id = :id FOR UPDATE
                """).param("id", claim.taskId()).query(Lease.class).optional();
        if (current.isEmpty() || !"SENDING".equals(current.get().status())
                || !claim.token().equals(current.get().claimToken()) || claim.attempt() != current.get().attemptCount()) {
            return false;
        }
        Attempt attempt = lockAttempt(claim.taskId(), claim.attempt());
        OffsetDateTime now = now();
        if (!current.get().leaseUntil().isAfter(now) || attempt.retryNotBefore() == null
                || attempt.finishedAt() != null) {
            return false;
        }
        if ((outcome == Outcome.SENT) != (receipt != null)) {
            throw new IllegalArgumentException("Only confirmed sends must provide a receipt");
        }
        boolean terminal = outcome == Outcome.SENT || outcome == Outcome.FAILED;
        String status = outcome == Outcome.RETRYABLE_FAILURE ? "PENDING" : outcome.name();
        String error = outcome == Outcome.SENT ? null : outcome.name();
        OffsetDateTime retry = terminal ? null : now.plus(Duration.between(attempt.startedAt(), attempt.retryNotBefore()));
        if (retry != null && retry.isBefore(attempt.retryNotBefore())) {
            retry = attempt.retryNotBefore();
        }
        finish(claim.taskId(), claim.attempt(), now, outcome, error);
        update(claim.taskId(), status, retry, terminal ? now : null, receipt, error);
        return true;
    }

    private Attempt lockAttempt(UUID taskId, int sequence) {
        return jdbc.sql("""
                SELECT started_at, retry_not_before, finished_at FROM notification.notification_attempts
                WHERE task_id = :id AND sequence_no = :sequence FOR UPDATE
                """).param("id", taskId).param("sequence", sequence).query(Attempt.class).single();
    }

    private void finish(UUID taskId, int sequence, OffsetDateTime now, Outcome outcome, String error) {
        requireOne(jdbc.sql("""
                UPDATE notification.notification_attempts
                SET finished_at = :now, outcome = :outcome, redacted_error = :error
                WHERE task_id = :id AND sequence_no = :sequence AND finished_at IS NULL
                """).param("now", now).param("outcome", outcome.name()).param("error", error)
                .param("id", taskId).param("sequence", sequence).update());
    }

    private void update(UUID taskId, String status, OffsetDateTime retry, OffsetDateTime completed,
                        UUID receipt, String error) {
        requireOne(jdbc.sql("""
                UPDATE notification.notification_tasks
                SET status = :status, next_attempt_at = :retry, completed_at = :completed,
                    provider_reference = :receipt, last_error = :error, claim_token = NULL, lease_until = NULL
                WHERE task_id = :id
                """).param("status", status).param("retry", retry).param("completed", completed)
                .param("receipt", receipt == null ? null : receipt.toString()).param("error", error)
                .param("id", taskId).update());
    }

    public Backlog backlog() {
        return jdbc.sql("""
                SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending,
                       count(*) FILTER (WHERE status = 'UNKNOWN') AS unknown,
                       count(*) FILTER (WHERE status IN ('PENDING', 'UNKNOWN')
                           AND attempt_count >= :mainAttempts) AS background,
                       count(*) FILTER (WHERE status = 'SENDING' AND lease_until <= statement_timestamp()
                           AND NOT EXISTS (SELECT 1 FROM notification.notification_attempts a
                               WHERE a.task_id = t.task_id AND a.sequence_no = t.attempt_count
                                 AND a.finished_at IS NULL AND a.retry_not_before IS NOT NULL)) AS historical_hold
                FROM notification.notification_tasks t WHERE status IN ('PENDING', 'UNKNOWN', 'SENDING')
                """).param("mainAttempts", WorkerRetryPolicy.MAIN_ATTEMPTS).query(Backlog.class).single();
    }

    private OffsetDateTime now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("Worker lifecycle invariant failed");
        }
    }
}
