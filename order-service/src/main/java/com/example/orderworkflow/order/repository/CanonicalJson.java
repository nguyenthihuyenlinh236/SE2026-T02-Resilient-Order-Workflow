package com.example.orderworkflow.order.repository;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;

/** API §3.1.2: JCS strings/object ordering, with exact decimal JSON integers. */
public final class CanonicalJson {
    private CanonicalJson() {}

    public static ObjectNode object(ObjectMapper mapper, byte[] wire) throws IOException {
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString();
        JsonNode node = mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
        if (!(node instanceof ObjectNode object)) throw new IllegalArgumentException("Expected a JSON object");
        return object;
    }

    public static String sha256(JsonNode node) {
        return HexFormat.of().formatHex(digest(encode(node)));
    }

    static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    public static String encode(JsonNode node) {
        var result = new StringBuilder();
        write(node, result);
        return result.toString();
    }

    private static void write(JsonNode node, StringBuilder result) {
        if (node.isObject()) {
            var fields = new ArrayList<String>();
            node.fieldNames().forEachRemaining(fields::add);
            Collections.sort(fields);
            result.append('{');
            boolean first = true;
            for (String name : fields) {
                if (!first) result.append(',');
                first = false;
                string(name, result);
                result.append(':');
                write(node.get(name), result);
            }
            result.append('}');
        } else if (node.isArray()) {
            result.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i != 0) result.append(',');
                write(node.get(i), result);
            }
            result.append(']');
        } else if (node.isTextual()) {
            string(node.textValue(), result);
        } else if (node.isIntegralNumber()) {
            result.append(node.bigIntegerValue());
        } else if (node.isBoolean() || node.isNull()) {
            result.append(node.asText("null"));
        } else {
            throw new IllegalArgumentException("Unsupported canonical JSON value");
        }
    }

    private static void string(String value, StringBuilder result) {
        result.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\t' -> result.append("\\t");
                case '\n' -> result.append("\\n");
                case '\f' -> result.append("\\f");
                case '\r' -> result.append("\\r");
                default -> {
                    if (ch < 0x20) {
                        result.append("\\u00").append(Character.forDigit(ch >>> 4, 16))
                                .append(Character.forDigit(ch & 15, 16));
                    } else if (Character.isHighSurrogate(ch)) {
                        if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                            throw new IllegalArgumentException("Unpaired JSON surrogate");
                        }
                        result.append(ch).append(value.charAt(i));
                    } else if (Character.isLowSurrogate(ch)) {
                        throw new IllegalArgumentException("Unpaired JSON surrogate");
                    } else {
                        result.append(ch);
                    }
                }
            }
        }
        result.append('"');
    }
}
