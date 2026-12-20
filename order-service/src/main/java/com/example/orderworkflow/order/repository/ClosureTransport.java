package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.service.OwnerJournalProofProperties;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.transaction.support.TransactionSynchronizationManager;

final class ClosureTransport {
    private final OwnerJournalProofProperties settings;
    private final HttpClient client;

    ClosureTransport(OwnerJournalProofProperties settings, SslBundles ssl) {
        this.settings = settings;
        var builder = HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (settings.sslBundle()!=null && !settings.sslBundle().isBlank())
            builder.sslContext(ssl.getBundle(settings.sslBundle()).createSslContext());
        client = builder.build();
    }

    // No journal semaphore is held across Closure -> owner -> Gate.
    // This transport returns only a receipt observation, never business authority.
    boolean closure(String destination, String correlation, java.util.UUID intent, java.util.UUID command,
            String hash, String key, com.fasterxml.jackson.databind.node.ObjectNode wire, boolean send) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Closure requires committed SEND");
        var owner = switch (destination) {
            case "inventory-service" -> settings.inventory();
            case "payment-service" -> settings.payment();
            default -> throw new IllegalArgumentException("Unknown owner");
        };
        if (owner == null || owner.baseUrl() == null) return false;
        String path = "/internal/v1/operation-closures";
        var builder = HttpRequest.newBuilder(owner.baseUrl().resolve(send ? path : path + "/" + wire.get("closureId").asText()))
                .timeout(settings.requestTimeout()).header("Authorization", "Bearer " + owner.bearerToken())
                .header("X-Correlation-Id", correlation).header("Accept", "application/json");
        if (send) {
            builder.header("Content-Type", "application/json").header("Idempotency-Key", key)
                    .header("X-Command-Id", wire.get("commandId").asText())
                    .header("X-Closure-Intent-Id", intent.toString())
                    .header("X-Closure-Command-Id", command.toString())
                    .header("X-Closure-Request-Hash", hash)
                    .POST(HttpRequest.BodyPublishers.ofString(wire.toString()));
        }
        var pending = client.sendAsync(builder.build(), r -> HttpResponse.BodySubscribers.discarding());
        try {
            return pending.get(settings.requestTimeout().toNanos(), TimeUnit.NANOSECONDS).statusCode() == 200;
        } catch (TimeoutException | ExecutionException failure) {
            pending.cancel(true);
            return false;
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return false;
        }
    }

}
