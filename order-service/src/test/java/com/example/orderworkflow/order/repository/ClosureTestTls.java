package com.example.orderworkflow.order.repository;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Base64;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

final class ClosureTestTls {
    static final String TLS_PASSWORD = java.util.UUID.randomUUID().toString();
    static final Path KEYSTORE = makeKeyStore();
    static final HttpClient HTTP = makeClient();

    static String randomBearer() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    static Path makeKeyStore() {
        try {
            Path dir = Files.createTempDirectory("order-gate-tls");
            Path store = dir.resolve("localhost.p12");
            dir.toFile().deleteOnExit();
            store.toFile().deleteOnExit();
            var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
            var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "localhost",
                    "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                    "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", TLS_PASSWORD,
                    "-validity", "2", "-noprompt").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            if (process.waitFor() != 0) throw new IllegalStateException("Could not create Gate test certificate");
            var keys = KeyStore.getInstance(store.toFile(), TLS_PASSWORD.toCharArray());
            keys.setCertificateEntry("trusted-localhost", keys.getCertificate("localhost"));
            try (var out = Files.newOutputStream(store)) {
                keys.store(out, TLS_PASSWORD.toCharArray());
            }
            return store;
        } catch (Exception error) {
            throw new IllegalStateException("Could not set up Gate HTTPS test", error);
        }
    }

    static HttpClient makeClient() {
        try (var stream = Files.newInputStream(KEYSTORE)) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(stream, TLS_PASSWORD.toCharArray());
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var tls = SSLContext.getInstance("TLS");
            tls.init(null, trust.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(tls).build();
        } catch (Exception error) {
            throw new IllegalStateException("Could not trust Gate HTTPS test certificate", error);
        }
    }
}
