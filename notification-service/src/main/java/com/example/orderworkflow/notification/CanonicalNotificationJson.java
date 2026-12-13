package com.example.orderworkflow.notification;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

final class CanonicalNotificationJson {
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
            .build();
    static final ObjectMapper MAPPER = new ObjectMapper(FACTORY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static String hash(JsonNode value) throws IOException {
        var text = new StringWriter();
        try (var json = FACTORY.createGenerator(text)) {
            write(json, value);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void write(JsonGenerator json, JsonNode value) throws IOException {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            value.fields().forEachRemaining(field -> sorted.put(field.getKey(), field.getValue()));
            json.writeStartObject();
            for (var field : sorted.entrySet()) {
                json.writeFieldName(scalarString(field.getKey()));
                write(json, field.getValue());
            }
            json.writeEndObject();
        } else if (value.isArray()) {
            json.writeStartArray();
            for (JsonNode item : value) {
                write(json, item);
            }
            json.writeEndArray();
        } else if (value.isTextual()) {
            json.writeString(scalarString(value.textValue()));
        } else if (value.isIntegralNumber()) {
            json.writeNumber(value.bigIntegerValue());
        } else if (value.isBoolean()) {
            json.writeBoolean(value.booleanValue());
        } else if (value.isNull()) {
            json.writeNull();
        } else {
            throw new IOException("Unsupported canonical JSON value");
        }
    }

    private static String scalarString(String text) throws IOException {
        if (text.codePoints().anyMatch(code -> code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE)) {
            throw new IOException("Unpaired surrogate in JSON string");
        }
        return text;
    }

    private CanonicalNotificationJson() {
    }
}
