package com.example.orderworkflow.notification;

import static com.example.orderworkflow.notification.OversizedQuarantineIdentity.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

/** Test-only JSONB projection of #209. No change to the typed W or property digest preimage. */
record QuarantineProbeFixture(Evidence evidence, UUID attempt, ObjectNode stable) {
    static final String EVENT = "ABCDEF01-2345-6789-abcd-0123456789ef";
    static final String NAMESPACE = "oversized_fixture_v1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String[] NAMES = {"exchange", "routing_key", "content_type", "content_encoding",
            "amqp_type", "delivery_mode", "message_id", "correlation_id", "expiration", "header.schemaVersion"};

    static QuarantineProbeFixture create(String raw, String broker, Integer mode, Map<String, ?> headers) {
        var properties = new Properties("ex", "route", null, null, null, mode, broker, null, null, headers);
        var e = inspect(raw.getBytes(StandardCharsets.UTF_8), properties);
        ObjectNode stable = JSON.createObjectNode().put("consumer", "notification.order-events.v1");
        for (int i = 0; i < NAMES.length; i++) {
            Field field = e.stable().get(i);
            stable.putObject(NAMES[i]).put("kind", field.kind()).put("value", field.value());
        }
        stable.put("stable_property_digest", e.stableDigest()).put("body_event_status", e.body().status().name())
                .put("body_event_id", e.body().eventId()).put("broker_id_relation", e.relation().name());
        return new QuarantineProbeFixture(e, UUID.randomUUID(), stable);
    }

    ObjectNode metadata() {
        ObjectNode outer = JSON.createObjectNode();
        outer.putObject(NAMESPACE).put("write_identity", evidence.w()).put("format_version", 2)
                .put("key_id", "test-key").put("write_attempt_id", attempt.toString()).set("stable", stable);
        return outer;
    }

    void insert(Connection writer, String locator, ObjectNode metadata) throws SQLException {
        try (var s = writer.prepareStatement("""
                INSERT INTO notification.notification_quarantine
                    (quarantine_id, reason, raw_body_ref, encrypted_raw_body, fingerprint, byte_size,
                     event_id, amqp_metadata, observed_at, recorded_at, retain_until)
                VALUES (?, 'OVERSIZED', ?, ?, ?, ?, ?, ?::jsonb, now(), now(), now() + interval '1 day')
                """)) {
            s.setObject(1, evidence.id());
            s.setString(2, locator);
            s.setBytes(3, locator == null ? new byte[]{1} : null);
            s.setString(4, evidence.fingerprint());
            s.setLong(5, evidence.size());
            s.setString(6, evidence.body().eventId());
            s.setString(7, metadata.toString());
            s.executeUpdate();
        }
    }

    Object[] arguments() {
        return new Object[]{evidence.w(), evidence.fingerprint(), evidence.size(), evidence.body().eventId(),
                2, "test-key", stable.toString(), attempt};
    }

    static short probe(Connection reader, Object... arguments) throws SQLException {
        try (var query = reader.prepareStatement("""
                SELECT notification.probe_quarantine_reference(?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """)) {
            for (int i = 0; i < arguments.length; i++) query.setObject(i + 1, arguments[i]);
            try (var result = query.executeQuery()) {
                result.next();
                return result.getObject(1, Short.class);
            }
        }
    }
}
