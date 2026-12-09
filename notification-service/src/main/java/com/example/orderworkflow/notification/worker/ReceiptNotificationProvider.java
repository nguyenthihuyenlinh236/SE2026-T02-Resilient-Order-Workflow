package com.example.orderworkflow.notification.worker;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class ReceiptNotificationProvider implements NotificationProvider {
    private record Receipt(String snapshotFingerprint, UUID receiptId) {
    }

    private final JdbcClient jdbc;

    ReceiptNotificationProvider(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Result send(String notificationId, String snapshot) {
        jdbc.sql("""
                INSERT INTO notification.notification_provider_receipts
                    (notification_id, snapshot_fingerprint, receipt_id)
                VALUES (:id, :hash, :receipt)
                ON CONFLICT (notification_id) DO NOTHING
                """).param("id", notificationId).param("hash", fingerprint(snapshot))
                .param("receipt", UUID.randomUUID()).update();
        return query(notificationId, snapshot);
    }

    @Override
    public Result query(String notificationId, String snapshot) {
        return jdbc.sql("""
                SELECT snapshot_fingerprint, receipt_id
                FROM notification.notification_provider_receipts WHERE notification_id = :id
                """).param("id", notificationId).query(Receipt.class).optional()
                .map(row -> row.snapshotFingerprint().equals(fingerprint(snapshot))
                        ? new Result(State.SENT, row.receiptId()) : new Result(State.FAILED, null))
                .orElseGet(() -> new Result(State.ABSENT, null));
    }

    private static String fingerprint(String snapshot) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(snapshot.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
