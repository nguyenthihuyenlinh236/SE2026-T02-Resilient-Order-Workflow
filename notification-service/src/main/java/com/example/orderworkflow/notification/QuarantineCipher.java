package com.example.orderworkflow.notification;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Versioned AES-GCM format. The key is supplied outside PostgreSQL. */
public final class QuarantineCipher {
    private static final int VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SecureRandom random = new SecureRandom();
    private final byte[] keyId;
    private final SecretKeySpec key;

    public QuarantineCipher(String keyId, byte[] keyBytes) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9_-]{1,64}") || keyBytes == null || keyBytes.length != 32) {
            throw new IllegalArgumentException("A key ID and an external 256-bit quarantine key are required");
        }
        this.keyId = keyId.getBytes(StandardCharsets.US_ASCII);
        this.key = new SecretKeySpec(keyBytes, "AES");
    }

    public byte[] seal(byte[] raw) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] header = ByteBuffer.allocate(2 + keyId.length + NONCE_BYTES)
                .put((byte) VERSION).put((byte) keyId.length).put(keyId).put(nonce).array();
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, nonce, header, raw);
        return ByteBuffer.allocate(header.length + encrypted.length).put(header).put(encrypted).array();
    }

    public byte[] restore(byte[] sealed, String fingerprint, long size) throws GeneralSecurityException {
        if (sealed == null || sealed.length < 2 + NONCE_BYTES + TAG_BITS / 8
                || Byte.toUnsignedInt(sealed[0]) != VERSION) {
            throw new GeneralSecurityException("Invalid quarantine format");
        }
        int idLength = Byte.toUnsignedInt(sealed[1]);
        int headerLength = 2 + idLength + NONCE_BYTES;
        if (idLength != keyId.length || sealed.length < headerLength + TAG_BITS / 8
                || !Arrays.equals(keyId, Arrays.copyOfRange(sealed, 2, 2 + idLength))) {
            throw new GeneralSecurityException("Quarantine key or format mismatch");
        }
        byte[] raw = crypt(Cipher.DECRYPT_MODE, Arrays.copyOfRange(sealed, headerLength - NONCE_BYTES, headerLength),
                Arrays.copyOf(sealed, headerLength), Arrays.copyOfRange(sealed, headerLength, sealed.length));
        if (raw.length != size || !fingerprint(raw).equals(fingerprint)) {
            throw new GeneralSecurityException("Quarantine integrity mismatch");
        }
        return raw;
    }

    private byte[] crypt(int mode, byte[] nonce, byte[] header, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(header);
        return cipher.doFinal(input);
    }

    static String fingerprint(byte[] raw) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    }
}
