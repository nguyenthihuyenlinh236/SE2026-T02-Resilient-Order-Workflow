package com.example.orderworkflow.payment.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

final class EvidenceHttpsFixture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final String STORE_PASSWORD = "fixture-pass";

    record Request(String method, String path, Headers headers, JsonNode body) {}
    record Reply(int status, String body, String location) {
        Reply(int status, String body) {
            this(status, body, null);
        }
    }

    final Queue<Request> requests = new ConcurrentLinkedQueue<>();
    final Queue<Function<Request, Reply>> replies = new ConcurrentLinkedQueue<>();
    private final Path folder;
    final Path keyStore;
    private final HttpsServer server;
    final SSLContext clientTls;

    EvidenceHttpsFixture() throws Exception {
        folder = Files.createTempDirectory("payment-evidence-tls-");
        keyStore = folder.resolve("fixture.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", keyStore.toString(), "-storepass", STORE_PASSWORD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Fixture keytool timed out");
        }
        if (process.exitValue() != 0) throw new IOException("Fixture keytool failed");
        var keys = KeyStore.getInstance(keyStore.toFile(), STORE_PASSWORD.toCharArray());
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, STORE_PASSWORD.toCharArray());
        var tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, trust.getTrustManagers(), null);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                var request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders(), body.length == 0 ? null : JSON.readTree(body));
                requests.add(request);
                var next = replies.poll();
                if (next == null) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                var reply = next.apply(request);
                if (reply != null) {
                    var bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (reply.location() != null) exchange.getResponseHeaders().set("Location", reply.location());
                    exchange.sendResponseHeaders(reply.status(), bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            }
        });
        server.start();
    }

    String origin() { return "https://127.0.0.1:" + server.getAddress().getPort(); }

    @Override
    public void close() throws IOException {
        server.stop(0);
        Files.deleteIfExists(keyStore);
        Files.deleteIfExists(folder);
    }
}
