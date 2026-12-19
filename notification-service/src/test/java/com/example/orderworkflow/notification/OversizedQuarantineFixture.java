package com.example.orderworkflow.notification;

import com.example.orderworkflow.notification.OversizedQuarantineIdentity.Evidence;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Only for a private, pre-provisioned POSIX fixture directory. No delivery or DB authority. */
final class OversizedQuarantineFixture {
    private static final int NONCE = 12;
    private static final int TAG = 16;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;
    private final byte[] keyId;

    OversizedQuarantineFixture(String id, byte[] material) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}") || material == null || material.length != 32)
            throw new IllegalArgumentException("Invalid fixture key");
        keyId = id.getBytes(StandardCharsets.US_ASCII);
        key = new SecretKeySpec(material, "AES");
    }

    private byte[] header(byte[] nonce) {
        return ByteBuffer.allocate(2 + keyId.length + NONCE).put((byte) 2)
                .put((byte) keyId.length).put(keyId).put(nonce).array();
    }

    private Cipher cipher(int mode, Evidence e, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(header(nonce));
        cipher.updateAAD(e.locator().getBytes(StandardCharsets.US_ASCII));
        cipher.updateAAD(HexFormat.of().parseHex(e.w()));
        cipher.updateAAD(HexFormat.of().parseHex(e.fingerprint()));
        cipher.updateAAD(ByteBuffer.allocate(8).putLong(e.size()).array());
        return cipher;
    }

    private static void check(byte[] raw, Evidence e) throws GeneralSecurityException {
        if (raw.length != e.size() || !QuarantineCipher.fingerprint(raw).equals(e.fingerprint()))
            throw new GeneralSecurityException("Raw binding mismatch");
    }

    byte[] seal(byte[] raw, Evidence e) throws GeneralSecurityException {
        check(raw, e);
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        byte[] header = header(nonce);
        byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, e, nonce).doFinal(raw);
        return ByteBuffer.allocate(header.length + ciphertext.length).put(header).put(ciphertext).array();
    }

    byte[] open(byte[] encoded, Evidence e) throws GeneralSecurityException {
        int n = 2 + keyId.length + NONCE;
        if (encoded.length < n + TAG) throw new GeneralSecurityException("Truncated object");
        byte[] nonce = Arrays.copyOfRange(encoded, n - NONCE, n);
        if (!Arrays.equals(header(nonce), Arrays.copyOf(encoded, n)))
            throw new GeneralSecurityException("Unexpected header");
        byte[] raw = cipher(Cipher.DECRYPT_MODE, e, nonce).doFinal(encoded, n, encoded.length - n);
        check(raw, e);
        return raw;
    }

    // The harness supplies the directory for qobj/v1, never an AMQP path.
    private static Path target(Path directory, Evidence e) throws IOException {
        if (!e.w().matches("[0-9a-f]{64}") || !directory.isAbsolute()
                || !directory.normalize().equals(directory) || !directory.toRealPath().equals(directory)
                || !Files.isDirectory(directory, NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------")))
            throw new IOException("Unsafe fixture directory or identity");
        return directory.resolve(e.w() + ".bin");
    }

    void publish(Path directory, Evidence e, byte[] raw) throws IOException, GeneralSecurityException {
        Path end = target(directory, e);
        byte[] encoded = seal(raw, e);
        Path temp = Files.createTempFile(directory, ".pending-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (var channel = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(encoded);
            while (data.hasRemaining()) {
                if (channel.write(data) <= 0) throw new IOException("Incomplete write");
            }
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("r--------"));
            channel.force(true);
        }
        try {
            Files.createLink(end, temp);
            Files.delete(temp); // Remove only our known second name, never an orphan or the final object.
        } catch (FileAlreadyExistsException exists) {
            // Preserve the losing temp until fixture teardown. Verify the winner independently below.
        }
        verify(directory, e, raw);
    }

    void verify(Path directory, Evidence e, byte[] raw) throws IOException, GeneralSecurityException {
        Path end = target(directory, e);
        try (var dir = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            dir.force(true);
        }
        if (!Files.isRegularFile(end, NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(end, NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("r--------")))
            throw new IOException("Unsafe or missing object");
        ByteBuffer data = ByteBuffer.allocate(Math.addExact(raw.length, 2 + keyId.length + NONCE + TAG));
        try (var file = FileChannel.open(end, READ, NOFOLLOW_LINKS)) {
            if (file.size() != data.capacity()) throw new IOException("Unexpected object length");
            while (data.hasRemaining()) {
                if (file.read(data) <= 0) throw new IOException("Incomplete read");
            }
        }
        if (!MessageDigest.isEqual(raw, open(data.array(), e))) throw new GeneralSecurityException("Readback mismatch");
    }
}
