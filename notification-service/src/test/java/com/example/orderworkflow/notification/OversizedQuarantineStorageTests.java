package com.example.orderworkflow.notification;

import static com.example.orderworkflow.notification.OversizedQuarantineIdentity.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class OversizedQuarantineStorageTests {
    private static final byte[] RAW = new byte[32769];
    private static final Evidence E = evidence("route");
    private final byte[] key = new SecureRandom().generateSeed(32);
    private final OversizedQuarantineFixture store = new OversizedQuarantineFixture("a", key);

    private static Evidence evidence(String route) {
        return inspect(RAW, new Properties("exchange", route, null, null, null, 2, null, null, null, null));
    }

    private static Path directory(Path root) throws IOException {
        Path dir = Files.createDirectories(root.resolve("qobj/v1"));
        return Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    }

    @Test void authenticatesHeaderTagRoutingHashSizeAndKey() throws Exception {
        byte[] sealed = store.seal(RAW, E);
        assertFalse(Arrays.equals(sealed, store.seal(RAW, E)));
        assertTrue(MessageDigest.isEqual(RAW, store.open(sealed, E)));
        for (int index : new int[]{0, 1, 2, 3, 15, sealed.length - 1}) {
            byte[] bad = sealed.clone();
            bad[index] ^= 1;
            assertThrows(GeneralSecurityException.class, () -> store.open(bad, E));
        }
        assertThrows(GeneralSecurityException.class, () -> store.open(Arrays.copyOf(sealed, 4), E));
        assertThrows(GeneralSecurityException.class, () -> store.open(sealed, evidence("another")));
        assertThrows(IllegalArgumentException.class, () -> new OversizedQuarantineFixture("a", null));
        var wrong = new OversizedQuarantineFixture("a", new SecureRandom().generateSeed(32));
        assertThrows(GeneralSecurityException.class, () -> wrong.open(sealed, E));
        for (boolean hash : new boolean[]{true, false}) {
            var mismatch = new Evidence(E.body(), E.relation(), E.stable(), E.stableDigest(),
                    hash ? "0".repeat(64) : E.fingerprint(), hash ? E.size() : E.size() + 1, E.w());
            assertThrows(GeneralSecurityException.class, () -> store.open(sealed, mismatch));
            assertThrows(GeneralSecurityException.class, () -> store.seal(RAW, mismatch));
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void existingObjectRequiresAuthenticatedReadback(@TempDir Path root) throws Exception {
        Path dir = directory(root);
        byte[] damaged = store.seal(RAW, E);
        damaged[damaged.length - 1] ^= 1;
        Path end = Files.write(root.resolve(E.locator()), damaged);
        Files.setPosixFilePermissions(end, PosixFilePermissions.fromString("r--------"));
        assertThrows(GeneralSecurityException.class, () -> store.publish(dir, E, RAW));
        assertTrue(MessageDigest.isEqual(damaged, Files.readAllBytes(end)));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void twoPublishersVerifySameImmutableWinner(@TempDir Path root) throws Exception {
        Path dir = directory(root);
        var pool = Executors.newFixedThreadPool(2);
        var gate = new CyclicBarrier(2);
        try {
            java.util.concurrent.Callable<Void> writer = () -> {
                gate.await(10, TimeUnit.SECONDS);
                new OversizedQuarantineFixture("a", key).publish(dir, E, RAW);
                return null;
            };
            var left = pool.submit(writer);
            var right = pool.submit(writer);
            left.get(15, TimeUnit.SECONDS);
            right.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        Path object = root.resolve(E.locator());
        byte[] before = Files.readAllBytes(object);
        store.publish(dir, E, RAW);
        assertTrue(MessageDigest.isEqual(before, Files.readAllBytes(object)));
        assertEquals(1, Files.getAttribute(object, "unix:nlink"));
        try (var files = Files.list(dir)) {
            assertEquals(1, files.filter(p -> p.toString().endsWith(".bin")).count());
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void rejectsSymlinksAndKeepsPartialEvidence(@TempDir Path root) throws Exception {
        Path dir = directory(root);
        Path end = root.resolve(E.locator());
        Path partial = Files.write(dir.resolve("partial"), new byte[3]);
        Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("r--------"));
        Files.createSymbolicLink(end, partial);
        assertThrows(IOException.class, () -> store.publish(dir, E, RAW));
        assertTrue(Files.isSymbolicLink(end));
        assertEquals(3, Files.size(partial));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), dir);
        assertThrows(IOException.class, () -> store.publish(alias, E, RAW));
        Path other = directory(Files.createDirectory(root.resolve("other")));
        Files.createLink(other.resolve(E.w() + ".bin"), partial);
        assertThrows(IOException.class, () -> store.publish(other, E, RAW));
        assertEquals(3, Files.size(partial));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void independentWriterExitsBeforeReaderStarts(@TempDir Path root) throws Exception {
        Path dir = directory(root);
        for (String mode : new String[]{"write", "read"}) {
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    OversizedQuarantineStorageTests.class.getName(), mode, dir.toString());
            builder.environment().clear();
            var process = builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                try (var stdin = process.getOutputStream()) { stdin.write(key); }
                assertTrue(process.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), mode);
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var fixture = new OversizedQuarantineFixture("a", System.in.readNBytes(32));
        if ("write".equals(args[0])) fixture.publish(Path.of(args[1]), E, RAW);
        else fixture.verify(Path.of(args[1]), E, RAW);
    }
}
