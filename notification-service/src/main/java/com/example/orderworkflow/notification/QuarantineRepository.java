package com.example.orderworkflow.notification;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class QuarantineRepository {
    /**
     * The caller supplies redacted metadata and either already-encrypted bytes or a durable
     * reference. Fingerprint and byte size describe the original raw delivery.
     */
    public record Entry(UUID quarantineId, String eventId, String observedHash, String originalHash,
                        String reason, String rawBodyRef, byte[] encryptedRawBody, String fingerprint,
                        long byteSize, String redactedAmqpMetadata, OffsetDateTime observedAt,
                        OffsetDateTime recordedAt, OffsetDateTime retainUntil) {
    }

    private final JdbcClient jdbc;

    public QuarantineRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Entry entry) {
        jdbc.sql("""
                INSERT INTO notification.notification_quarantine (
                    quarantine_id, event_id, observed_hash, original_hash, reason, raw_body_ref,
                    encrypted_raw_body, fingerprint, byte_size, amqp_metadata, observed_at, recorded_at,
                    retain_until
                ) VALUES (
                    :quarantineId, :eventId, :observedHash, :originalHash, :reason, :rawBodyRef,
                    :encryptedRawBody, :fingerprint, :byteSize, CAST(:metadata AS jsonb), :observedAt,
                    :recordedAt, :retainUntil
                )
                """)
                .param("quarantineId", entry.quarantineId()).param("eventId", entry.eventId())
                .param("observedHash", entry.observedHash()).param("originalHash", entry.originalHash())
                .param("reason", entry.reason()).param("rawBodyRef", entry.rawBodyRef())
                .param("encryptedRawBody", entry.encryptedRawBody()).param("fingerprint", entry.fingerprint())
                .param("byteSize", entry.byteSize()).param("metadata", entry.redactedAmqpMetadata())
                .param("observedAt", entry.observedAt()).param("recordedAt", entry.recordedAt())
                .param("retainUntil", entry.retainUntil())
                .update();
    }
}
