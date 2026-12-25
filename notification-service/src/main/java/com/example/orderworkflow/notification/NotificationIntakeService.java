package com.example.orderworkflow.notification;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NotificationIntakeService {
    private final InboxRepository inbox;
    private final TaskRepository tasks;

    public NotificationIntakeService(InboxRepository inbox, TaskRepository tasks) {
        this.inbox = inbox;
        this.tasks = tasks;
    }

    /**
     * Persists a validated envelope (including its two verified hashes) and the complete
     * task plan. A conflict is returned for subsequent quarantine handling by the caller.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InboxRepository.Result persist(InboxRepository.Entry entry, List<TaskRepository.PlannedTask> plan) {
        return persistWithEvidence(entry, plan).result();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InboxRepository.Classification persistWithEvidence(InboxRepository.Entry entry,
                                                              List<TaskRepository.PlannedTask> plan) {
        var result = inbox.classify(entry);
        if (result.result() == InboxRepository.Result.NEW) {
            if (entry.disposition() == InboxRepository.Disposition.IGNORED && !plan.isEmpty()) {
                throw new IllegalArgumentException("An ignored Inbox entry cannot create tasks");
            }
            for (TaskRepository.PlannedTask task : plan) {
                tasks.insert(entry.inboxId(), task);
            }
        }
        return result;
    }
}
