package com.example.orderworkflow.notification;

import static com.example.orderworkflow.notification.OversizedQuarantineIdentity.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OversizedQuarantineIdentityTests {
    private static final String ID = "ABCDEF01-2345-6789-abcd-0123456789ef";
    private static final String FIELD = "\"eventId\":\"" + ID + "\"";
    private static byte[] bytes(String s) { return s.getBytes(java.nio.charset.StandardCharsets.UTF_8); }
    private static Properties props(String route, String broker, Map<String, ?> headers) {
        return new Properties("ex", route, null, null, null, 2, broker, null, null, headers);
    }

    @Test void exactBoundaryPlusOneUsesOriginalBytes() {
        String body = "{" + FIELD + "}";
        byte[] raw = bytes(body + " ".repeat(32769 - body.length()));
        var e = inspect(raw, props("r", null, null));
        assertEquals(32769, e.size());
        assertEquals(new Body(Status.UNIQUE, ID), e.body());
        assertEquals(Relation.MISSING, e.relation());
        assertNotEquals(inspect(bytes(body), props("r", null, null)).w(), e.w());
    }

    @Test void scansCompleteDocumentIncludingEscapesAndLateDuplicates() {
        String prefix = "{\"padding\":\"" + "a".repeat(32768) + "\",";
        assertEquals(new Body(Status.UNIQUE, ID), extract(bytes(prefix + FIELD + "}")));
        assertEquals(new Body(Status.MISSING, null), extract(bytes("{\"nested\":{" + FIELD + "}}")));
        for (String token : new String[]{"null", "0", "[]", "{}", "false", "\"bad\""}) {
            assertEquals(new Body(Status.INVALID, null), extract(bytes("{\"eventId\":" + token + "}")));
        }
        for (String field : new String[]{FIELD, FIELD.replace(ID, ID.toLowerCase(java.util.Locale.ROOT)),
                FIELD.replace("eventId", "event\\u0049d")}) {
            assertEquals(new Body(Status.DUPLICATE, null), extract(bytes(prefix + FIELD + "," + field + "}")));
        }
        for (String suffix : new String[]{"", "} {}", "}!", " ,}"}) {
            assertEquals(Status.MALFORMED, extract(bytes(prefix + FIELD + suffix)).status());
        }
        byte[] bad = bytes(prefix + FIELD + "} ");
        bad[bad.length - 1] = (byte) 0xff;
        assertEquals(Status.MALFORMED, extract(bad).status());
    }

    @Test void boundsApplyEvenAfterFindingId() {
        for (String value : new String[]{" ".repeat(MAX_BYTES + 1),
                "{\"x\":" + "[".repeat(65) + "]".repeat(65) + "}",
                "{\"" + "x".repeat(257) + "\":0}",
                "{" + FIELD + ",\"n\":" + "1".repeat(129) + "}",
                "{" + FIELD + ",\"a\":[" + "0,".repeat(131072) + "0]}"}) {
            assertEquals(new Body(Status.LIMIT_UNVERIFIED, null), extract(bytes(value)));
        }
    }

    @Test void independentNetworkOrderVector() {
        // Independent Python hashlib/struct vector, raw {}, exchange ex, route route, mode 2.
        var e = inspect(bytes("{}"), props("route", null, Map.of()));
        assertEquals(2, e.size());
        assertEquals("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a", e.fingerprint());
        assertEquals("3de83c7165d81ddca058addbab1be2a79e79c15d3bdbcde8954005eb476b0464", e.stableDigest());
        assertEquals("214a340c39f690fa3bdfac401a22ccafb5060d7a503a84ae9bf516a004afd1b2", e.w());
        assertEquals("214a340c-39f6-80fa-bbdf-ac401a22ccaf", e.id().toString());
        assertEquals("qobj/v1/" + e.w() + ".bin", e.locator());
    }

    @Test void brokerNeverSubstitutesForBody() {
        var raw = bytes("{" + FIELD + "}");
        var matching = props("r", ID, Map.of());
        assertNull(inspect(bytes("{}"), matching).body().eventId());
        assertEquals(Relation.MATCH, inspect(raw, matching).relation());
        assertEquals(Relation.MISSING, inspect(raw, props("r", null, null)).relation());
        assertEquals(Relation.MISMATCH, inspect(raw, props("r", ID.replace('A', 'B'), null)).relation());
        var invalid = inspect(raw, props("r", "not a uuid", null));
        assertEquals(Relation.INVALID, invalid.relation());
        assertFalse(invalid.toString().contains("not a uuid"));
        assertNotEquals(inspect(raw, matching).w(), inspect(bytes("{}"), matching).w());
        assertNotEquals(inspect(raw, matching).w(), inspect(raw, props("other", ID, null)).w());
    }

    @Test void typedAllowlistIgnoresUnrelatedHeaders() {
        var raw = bytes("{}");
        var headers = new HashMap<String, Object>();
        var absent = inspect(raw, props("r", null, headers));
        assertNotEquals(absent.w(), inspect(raw, props("r", "", headers)).w());
        headers.put("schemaVersion", null);
        var nil = inspect(raw, props("r", null, headers));
        headers.put("schemaVersion", 1);
        var number = inspect(raw, props("r", null, headers));
        headers.put("schemaVersion", "1");
        var string = inspect(raw, props("r", null, headers));
        assertEquals(4, java.util.Set.of(absent.w(), nil.w(), number.w(), string.w()).size());
        for (Object one : new Object[]{1L, (short) 1, (byte) 1}) {
            assertEquals(number, inspect(raw, props("r", null, Map.of("ignored", new Object(), "schemaVersion", one))));
        }
        headers.put("schemaVersion", Map.of());
        assertThrows(IllegalArgumentException.class, () -> inspect(raw, props("r", null, headers)));
        assertThrows(IllegalArgumentException.class, () -> inspect(raw, props(String.valueOf((char) 0xd800), null, null)));
    }
}
