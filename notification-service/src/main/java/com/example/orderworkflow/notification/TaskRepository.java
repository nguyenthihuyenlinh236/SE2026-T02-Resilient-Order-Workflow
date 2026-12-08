package com.example.orderworkflow.notification;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class TaskRepository {
    public record PlannedTask(String notificationType, String channel, String payloadSnapshot,
                              OffsetDateTime nextAttemptAt) {
    }

    public record Task(UUID taskId, UUID inboxId, String eventId, String notificationId,
                       String notificationType, String channel, String payloadSnapshot, String status,
                       OffsetDateTime nextAttemptAt) {
    }

    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(UUID inboxId, PlannedTask task) {
        int inserted = jdbc.sql("""
                INSERT INTO notification.notification_tasks (
                    task_id, inbox_id, notification_id, notification_type, channel,
                    payload_snapshot, status, attempt_count, next_attempt_at
                )
                SELECT :taskId, inbox_id, 'notification:' || event_id || ':' || :type || ':' || :channel,
                       :type, :channel, CAST(:snapshot AS jsonb), 'PENDING', 0, :nextAttemptAt
                FROM notification.inbox_messages WHERE inbox_id = :inboxId
                """)
                .param("taskId", UUID.randomUUID()).param("inboxId", inboxId)
                .param("type", task.notificationType()).param("channel", task.channel())
                .param("snapshot", task.payloadSnapshot()).param("nextAttemptAt", task.nextAttemptAt())
                .update();
        if (inserted != 1) {
            throw new IllegalStateException("Task requires a persisted Inbox entry");
        }
    }

    public Optional<Task> findByNotificationId(String notificationId) {
        return jdbc.sql("""
                SELECT t.task_id, t.inbox_id, i.event_id, t.notification_id, t.notification_type, t.channel,
                       t.payload_snapshot::text AS payload_snapshot, t.status, t.next_attempt_at
                FROM notification.notification_tasks t
                JOIN notification.inbox_messages i ON i.inbox_id = t.inbox_id
                WHERE t.notification_id = :notificationId
                """).param("notificationId", notificationId).query(Task.class).optional();
    }
}
