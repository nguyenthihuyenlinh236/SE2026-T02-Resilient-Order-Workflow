package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.CommittedReleaseSend;
import com.example.orderworkflow.order.service.OwnerJournalProofProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit composition only. A receipt never replaces Inventory Evidence. */
public final class InventoryReleaseTransport implements ReleaseOwnerTransport {
    private final OwnerJournalProofProperties settings;
    private final HttpClient client;
    private final ObjectMapper json;

    public InventoryReleaseTransport(OwnerJournalProofProperties settings, SSLContext trust, ObjectMapper json) {
        var inventory = settings.inventory();
        if (inventory == null || inventory.baseUrl() == null
                || !inventory.bearerToken().matches("[A-Za-z0-9_-]{43,128}")) {
            throw new IllegalArgumentException("Missing Inventory RELEASE configuration");
        }
        this.settings = settings;
        this.json = json;
        this.client = HttpClient.newBuilder().sslContext(trust).connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public int invoke(CommittedReleaseSend send) throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("RELEASE requires committed SEND");
        }
        var scope = send.waiter().scope();
        var body = json.createObjectNode().put("orderId", scope.orderId())
                .put("intentId", scope.intentId().toString()).put("commandId", scope.commandId().toString())
                .put("correlationId", send.correlationId()).put("claimToken", scope.owner().token().toString())
                .put("generation", scope.owner().generation()).put("payloadHash", scope.hash());
        var path = "/internal/v1/reservations/"
                + URLEncoder.encode(send.reservationId(), StandardCharsets.UTF_8).replace("+", "%20") + "/release";
        var request = HttpRequest.newBuilder(settings.inventory().baseUrl().resolve(path))
                .timeout(settings.requestTimeout()).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + settings.inventory().bearerToken())
                .header("X-Command-Id", scope.commandId().toString())
                .header("Idempotency-Key", scope.key()).header("X-Correlation-Id", send.correlationId())
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            return pending.get(settings.requestTimeout().toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS)
                    .statusCode();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("RELEASE interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unresolved) {
            throw new IOException("RELEASE unresolved");
        } finally {
            pending.cancel(true);
        }
    }
}
