package com.example.orderworkflow.notification;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Fixture only. An evidence identity does not grant admission or identify a publish occurrence. */
final class OversizedQuarantineIdentity {
    static final int MAX_BYTES = 1 << 20;
    private static final String CONSUMER = "notification.order-events.v1";
    private static final Pattern UUID_WIRE = Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_./-]{1,128}");
    private static final JsonFactory JSON = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64)
                    .maxNameLength(256).maxStringLength(MAX_BYTES).maxNumberLength(128).build())
            .build();

    enum Status { UNIQUE, MISSING, INVALID, DUPLICATE, MALFORMED, LIMIT_UNVERIFIED }
    enum Relation { MATCH, MISMATCH, MISSING, INVALID, UNDETERMINED }
    record Body(Status status, String eventId) {}
    record Properties(String exchange, String routingKey, String contentType, String contentEncoding,
                      String type, Integer deliveryMode, String messageId, String correlationId,
                      String expiration, Map<String, ?> headers) {
        @Override public String toString() { return "Fixture properties [redacted]"; }
    }
    record Field(String kind, String value) {}
    record Evidence(Body body, Relation relation, List<Field> stable, String stableDigest,
                    String fingerprint, long size, String w) {
        String locator() { return "qobj/v1/" + w + ".bin"; }
        UUID id() {
            ByteBuffer bytes = ByteBuffer.wrap(HexFormat.of().parseHex(w.substring(0, 32)));
            return new UUID((bytes.getLong() & ~0xf000L) | 0x8000L,
                    (bytes.getLong() & 0x3fffffffffffffffL) | Long.MIN_VALUE);
        }
    }

    static Body extract(byte[] raw) {
        if (raw.length > MAX_BYTES) return new Body(Status.LIMIT_UNVERIFIED, null);
        try (var parser = JSON.createParser(new InputStreamReader(
                new ByteArrayInputStream(raw), StandardCharsets.UTF_8.newDecoder()))) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return new Body(Status.MALFORMED, null);
            int depth = 1, count = 1, occurrences = 0;
            boolean selected = false;
            String id = null;
            for (JsonToken token; (token = parser.nextToken()) != null; ) {
                if (++count > 131072) return new Body(Status.LIMIT_UNVERIFIED, null);
                if (depth == 0) return new Body(Status.MALFORMED, null);
                if (token == JsonToken.FIELD_NAME) {
                    if (parser.currentName().length() > 256) return new Body(Status.LIMIT_UNVERIFIED, null);
                    selected = depth == 1 && "eventId".equals(parser.currentName());
                    if (selected) occurrences++;
                } else {
                    if (selected && token == JsonToken.VALUE_STRING && UUID_WIRE.matcher(parser.getText()).matches()) {
                        id = parser.getText();
                    }
                    selected = false;
                    if (token.isStructStart()) depth++;
                    if (token.isStructEnd()) depth--;
                }
            }
            if (depth != 0) return new Body(Status.MALFORMED, null);
            if (occurrences > 1) return new Body(Status.DUPLICATE, null);
            if (occurrences == 0) return new Body(Status.MISSING, null);
            return new Body(id == null ? Status.INVALID : Status.UNIQUE, id);
        } catch (StreamConstraintsException limit) {
            return new Body(Status.LIMIT_UNVERIFIED, null);
        } catch (IOException malformed) {
            return new Body(Status.MALFORMED, null);
        }
    }

    private static Field field(String value, Pattern allowed) {
        if (value == null) return new Field("NULL", "");
        if (value.isEmpty()) return new Field("EMPTY", "");
        if (value.length() > MAX_BYTES) throw new IllegalArgumentException("Metadata limit");
        if (allowed.matcher(value).matches()) return new Field("SAFE", value);
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            if (bytes.remaining() > MAX_BYTES) throw new IllegalArgumentException("Metadata limit");
            var hash = sha();
            hash.update(bytes);
            return new Field("REDACTED_SHA256", HexFormat.of().formatHex(hash.digest()));
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Invalid metadata encoding");
        }
    }

    private static Field schema(Map<String, ?> headers) {
        if (headers == null || !headers.containsKey("schemaVersion")) return new Field("ABSENT", "");
        Object value = headers.get("schemaVersion");
        if (value == null) return new Field("NULL", "");
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return new Field("INT", value.toString());
        if (value instanceof String s) {
            var filtered = field(s, SAFE);
            return new Field("INVALID", filtered.kind() + ":" + filtered.value());
        }
        throw new IllegalArgumentException("Unrepresentable header");
    }

    static Evidence inspect(byte[] raw, Properties p) {
        Body body = extract(raw);
        Field broker = field(p.messageId(), UUID_WIRE);
        Relation relation = switch (broker.kind()) {
            case "NULL" -> Relation.MISSING;
            case "SAFE" -> body.eventId() == null ? Relation.UNDETERMINED
                    : body.eventId().equals(broker.value()) ? Relation.MATCH : Relation.MISMATCH;
            default -> Relation.INVALID;
        };
        var stable = List.of(field(p.exchange(), SAFE), field(p.routingKey(), SAFE),
                field(p.contentType(), SAFE), field(p.contentEncoding(), SAFE), field(p.type(), SAFE),
                p.deliveryMode() == null ? new Field("NULL", "") : new Field("INT", p.deliveryMode().toString()),
                broker, field(p.correlationId(), SAFE), field(p.expiration(), SAFE), schema(p.headers()));
        var properties = sha();
        stable.forEach(f -> append(properties, f.kind(), f.value().getBytes(StandardCharsets.UTF_8)));
        String digest = HexFormat.of().formatHex(properties.digest());
        String fingerprint = HexFormat.of().formatHex(sha().digest(raw));
        var w = sha();
        text(w, "notification-oversized-write-v1");
        text(w, CONSUMER);
        for (Field f : stable.subList(0, 7)) append(w, f.kind(), f.value().getBytes(StandardCharsets.UTF_8));
        text(w, digest);
        text(w, "OVERSIZED");
        text(w, fingerprint);
        append(w, "SIZE", ByteBuffer.allocate(8).putLong(raw.length).array());
        return new Evidence(body, relation, stable, digest, fingerprint, raw.length, HexFormat.of().formatHex(w.digest()));
    }

    private static void text(MessageDigest digest, String value) {
        append(digest, "TEXT", value.getBytes(StandardCharsets.UTF_8));
    }

    // ASCII type length (u8), type, value length (u32 BE), value bytes.
    private static void append(MessageDigest digest, String type, byte[] value) {
        digest.update((byte) type.length());
        digest.update(type.getBytes(StandardCharsets.US_ASCII));
        digest.update(ByteBuffer.allocate(4).putInt(value.length).array());
        digest.update(value);
    }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
