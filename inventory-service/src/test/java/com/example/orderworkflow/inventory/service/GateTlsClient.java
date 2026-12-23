package com.example.orderworkflow.inventory.service;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Trust only the ephemeral test certificate. No global JSSE overrides. */
public final class GateTlsClient {
    private GateTlsClient() {}

    public static OrderGateClient create(String origin, Path store, String password) throws Exception {
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(KeyStore.getInstance(store.toFile(), password.toCharArray()));
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        var client = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(6)).build();
        return new OrderGateClient(client, origin, "t".repeat(48), Duration.ofSeconds(8));
    }
}
