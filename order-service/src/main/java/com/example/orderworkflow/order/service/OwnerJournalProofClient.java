package com.example.orderworkflow.order.service;

import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Facts;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@EnableConfigurationProperties(OwnerJournalProofProperties.class)
public class OwnerJournalProofClient {
    private final OwnerJournalProofProperties settings;
    private final HttpClient client;
    private final Semaphore inventorySlots;
    private final Semaphore paymentSlots;

    public OwnerJournalProofClient(OwnerJournalProofProperties settings, SslBundles sslBundles) {
        this.settings = settings;
        var builder = HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (settings.sslBundle() != null && !settings.sslBundle().isBlank()) {
            builder.sslContext(sslBundles.getBundle(settings.sslBundle()).createSslContext());
        }
        this.client = builder.build();
        this.inventorySlots = new Semaphore(settings.maxInFlightPerOwner());
        this.paymentSlots = new Semaphore(settings.maxInFlightPerOwner());
    }

    public byte[] read(Facts facts, String correlation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("OwnerJournal must be read outside the Order transaction");
        }
        boolean payment = switch (facts.operation()) {
            case "CAPTURE", "REFUND" -> true;
            case "RESERVE", "COMMIT", "RELEASE", "UNDO_COMMIT", "CANCEL" -> false;
            default -> throw unavailable();
        };
        var owner = payment ? settings.payment() : settings.inventory();
        var slots = payment ? paymentSlots : inventorySlots;
        if (owner == null || owner.baseUrl() == null || !slots.tryAcquire()) throw unavailable();
        try {
            URI uri = owner.baseUrl().resolve("/internal/v1/journal-proofs/" + facts.intentId()
                    + "/versions/" + facts.resourceVersion() + "?operation=" + facts.operation()
                    + "&commandId=" + facts.commandId());
            var request = HttpRequest.newBuilder(uri).timeout(settings.requestTimeout())
                    .header("Authorization", "Bearer " + owner.bearerToken())
                    .header("X-Correlation-Id", correlation).header("Accept", "application/json").GET().build();
            var pending = client.sendAsync(request, response -> new BoundedBody(settings.maxResponseBytes()));
            try {
                var response = pending.get(settings.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
                if (response.statusCode() != 200) throw unavailable();
                return response.body();
            } catch (TimeoutException | ExecutionException failure) {
                pending.cancel(true);
                throw unavailable();
            } catch (InterruptedException interrupted) {
                pending.cancel(true);
                Thread.currentThread().interrupt();
                throw unavailable();
            }
        } finally {
            slots.release();
        }
    }

    private static OrderException unavailable() {
        return new OrderException(503, "SERVICE_UNAVAILABLE", "Authoritative journal is unavailable");
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(int limit) { this.limit = limit; }

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Owner proof exceeds response limit"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
