package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import org.junit.jupiter.api.Test;

class QuarantineCipherTests {
    @Test
    void rejectsMissingWrongAndTamperedKeyMaterialOrEvidence() throws Exception {
        var random = new SecureRandom();
        byte[] key = random.generateSeed(32);
        byte[] raw = {(byte) 0xff, 0x00, 0x01};
        var cipher = new QuarantineCipher("key-v1", key);
        byte[] sealed = cipher.seal(raw);
        String fingerprint = QuarantineCipher.fingerprint(raw);
        assertThat(cipher.seal(raw)).isNotEqualTo(sealed);
        assertThatThrownBy(() -> new QuarantineCipher("key-v1", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuarantineCipher("key-v1", random.generateSeed(32))
                .restore(sealed, fingerprint, raw.length)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> cipher.restore(sealed, fingerprint, raw.length + 1))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> cipher.restore(sealed, "invalid", raw.length))
                .isInstanceOf(GeneralSecurityException.class);
        sealed[sealed.length - 1] ^= 1;
        assertThatThrownBy(() -> cipher.restore(sealed, fingerprint, raw.length))
                .isInstanceOf(GeneralSecurityException.class);
    }
}
