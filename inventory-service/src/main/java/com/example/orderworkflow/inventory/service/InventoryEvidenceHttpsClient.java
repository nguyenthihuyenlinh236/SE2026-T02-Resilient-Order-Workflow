package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Claim;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "inventory.evidence-delivery.fixture-sender-enabled", havingValue = "true")
class InventoryEvidenceHttpsClient {
    private static final String PATH = "/internal/v1/saga/evidence";
    private static final int BODY_LIMIT = 16 * 1024;

    record Reply(int status, byte[] body) {}

    private final URI origin;
    private final String credential;
    private final CloseableHttpClient http;
    private final ScheduledThreadPoolExecutor deadlines;

    @Autowired
    InventoryEvidenceHttpsClient(@Value("${inventory.evidence-delivery.order-origin:}") String origin,
            @Value("${ORDER_INTERNAL_INVENTORY_TOKEN:}") String credential,
            @Value("${inventory.evidence-delivery.ssl-bundle:}") String sslBundle, SslBundles bundles) {
        this(origin, credential, sslBundle.isBlank() ? null : bundles.getBundle(sslBundle).createSslContext());
    }

    InventoryEvidenceHttpsClient(String origin, String credential, SSLContext sslContext) {
        this.origin = URI.create(origin);
        if (!"https".equalsIgnoreCase(this.origin.getScheme()) || this.origin.getHost() == null
                || this.origin.getRawUserInfo() != null || this.origin.getRawQuery() != null
                || this.origin.getRawFragment() != null || !this.origin.getRawPath().matches("/?")) {
            throw new IllegalArgumentException("Inventory Evidence requires a trusted HTTPS origin");
        }
        if (!credential.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new IllegalArgumentException("Invalid Inventory Evidence service credential");
        }
        this.credential = credential;
        var pool = PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(2).setMaxConnPerRoute(2)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofMilliseconds(500)).build());
        if (sslContext != null) pool.setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(sslContext).buildClassic());
        http = HttpClients.custom().setConnectionManager(pool.build()).disableAutomaticRetries()
                .disableRedirectHandling().disableCookieManagement().disableContentCompression().build();
        deadlines = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "inventory-evidence-deadline");
            thread.setDaemon(true);
            return thread;
        });
        deadlines.setRemoveOnCancelPolicy(true);
    }

    Reply exchange(Claim claim, JsonNode envelope) throws IOException {
        boolean post = claim.action() == Action.POST;
        long started = System.nanoTime();
        var limit = Timeout.ofSeconds(post ? 4 : 2);
        HttpUriRequestBase request;
        String evidenceId = envelope.path("evidenceId").asText();
        if (post) {
            var submission = new HttpPost(origin.resolve(PATH));
            submission.setHeader("X-Command-Id", envelope.path("commandId").asText());
            submission.setHeader("Idempotency-Key", "evidence:inventory-service:"
                    + envelope.path("operation").asText() + ":" + evidenceId + ":v1");
            submission.setEntity(new StringEntity(envelope.toString(), ContentType.APPLICATION_JSON));
            request = submission;
        } else {
            request = new HttpGet(origin.resolve(PATH + "/" + evidenceId));
        }
        request.setHeader("Authorization", "Bearer " + credential);
        request.setHeader("X-Correlation-Id", claim.correlationId());
        request.setHeader("Accept", "application/json");
        request.setConfig(RequestConfig.custom().setAuthenticationEnabled(false)
                .setConnectionRequestTimeout(limit).setResponseTimeout(limit).build());
        long deadline = started + limit.toNanoseconds();
        var cancel = deadlines.schedule(request::cancel, deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        ClassicHttpResponse response = null;
        try {
            response = http.executeOpen(null, request, null);
            int status = response.getCode();
            byte[] body = null;
            if (response.getEntity() != null) {
                if (status == (post ? 202 : 200)) {
                    body = response.getEntity().getContent().readNBytes(BODY_LIMIT + 1);
                    if (body.length > BODY_LIMIT) {
                        body = null;
                        request.cancel();
                    }
                } else {
                    request.cancel();
                }
            }
            if (System.nanoTime() - deadline >= 0) throw new IOException("Inventory Evidence exchange expired");
            return new Reply(status, body);
        } catch (IOException failure) {
            request.cancel();
            throw failure;
        } finally {
            cancel.cancel(false);
            if (response != null) {
                try {
                    response.close();
                } catch (IOException discarded) {
                    // Closing a deliberately cancelled response does not invalidate its status line.
                }
            }
        }
    }

    @PreDestroy
    void close() throws IOException {
        deadlines.shutdownNow();
        http.close();
    }
}
