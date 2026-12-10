package com.example.orderworkflow.notification;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class InboxRepository {
    public enum Result { NEW, DUPLICATE, CONFLICT }
    public enum Disposition { ACCEPTED, IGNORED }

    public record Entry(UUID inboxId, String consumerName, String eventId, String eventType,
                        int schemaVersion, String payloadHash, String envelopeDedupeHash, String rawRef,
                        OffsetDateTime receivedAt, OffsetDateTime processedAt, OffsetDateTime retainUntil,
                        Disposition disposition) {
    }

    record Hashes(String payloadHash, String envelopeDedupeHash) {
    }

    record Classification(Result result, Hashes originalConflictHashes) {
    }

    private final JdbcClient jdbc;

    public InboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Accepts an already-validated envelope. The READ COMMITTED caller owns the transaction
     * and must persist the complete task set before committing a new Inbox entry.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result insertOrClassify(Entry entry) {
        return classify(entry).result();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Classification classify(Entry entry) {
        int inserted = jdbc.sql("""
                INSERT INTO notification.inbox_messages (
                    inbox_id, consumer_name, event_id, event_type, schema_version, payload_hash,
                    envelope_dedupe_hash, raw_ref, received_at, processed_at, retain_until, disposition
                ) VALUES (
                    :inboxId, :consumerName, :eventId, :eventType, :schemaVersion, :payloadHash,
                    :envelopeDedupeHash, :rawRef, :receivedAt, :processedAt, :retainUntil, :disposition
                )
                ON CONFLICT (consumer_name, event_id) DO NOTHING
                """)
                .param("inboxId", entry.inboxId()).param("consumerName", entry.consumerName())
                .param("eventId", entry.eventId()).param("eventType", entry.eventType())
                .param("schemaVersion", entry.schemaVersion()).param("payloadHash", entry.payloadHash())
                .param("envelopeDedupeHash", entry.envelopeDedupeHash()).param("rawRef", entry.rawRef())
                .param("receivedAt", entry.receivedAt()).param("processedAt", entry.processedAt())
                .param("retainUntil", entry.retainUntil()).param("disposition", entry.disposition().name())
                .update();
        if (inserted == 1) {
            return new Classification(Result.NEW, null);
        }

        // A separate statement sees the row committed by a concurrent insert at READ COMMITTED.
        Hashes persisted = jdbc.sql("""
                SELECT payload_hash, envelope_dedupe_hash
                FROM notification.inbox_messages
                WHERE consumer_name = :consumerName AND event_id = :eventId
                """)
                .param("consumerName", entry.consumerName()).param("eventId", entry.eventId())
                .query((row, rowNumber) -> new Hashes(row.getString(1), row.getString(2)))
                .single();
        return persisted.equals(new Hashes(entry.payloadHash(), entry.envelopeDedupeHash()))
                ? new Classification(Result.DUPLICATE, null) : new Classification(Result.CONFLICT, persisted);
    }
}
