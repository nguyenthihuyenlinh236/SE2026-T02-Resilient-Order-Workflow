package com.example.orderworkflow.order.repository;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action;
import com.example.orderworkflow.order.service.OwnerJournalProofProperties;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

@Component
@org.springframework.context.annotation.Profile("(integration | test) & !prod & !production")
@ConditionalOnProperty(name="order.refund.enabled", havingValue="true")
class RefundTransport {
    private final OwnerJournalProofProperties settings;
    private final HttpClient client;

    RefundTransport(OwnerJournalProofProperties settings, SslBundles bundles) {
        if (settings.payment()==null || settings.payment().baseUrl()==null)
            throw new IllegalArgumentException("Refund requires trusted Payment HTTPS configuration");
        this.settings=settings;
        var builder=HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (settings.sslBundle()!=null && !settings.sslBundle().isBlank())
            builder.sslContext(bundles.getBundle(settings.sslBundle()).createSslContext());
        client=builder.build();
    }

    // Both POST and GET are observations only. The independent owner delivery supplies proof.
    void invoke(RefundCaller.Work work) {
        var owner=settings.payment();
        var started=work.started();
        boolean send=started.action()==Action.SEND;
        String path="/internal/v1/payments/" + (send ? work.payment()+"/refunds"
                : "refunds/by-idempotency-key/"+UriUtils.encode(started.key(),java.nio.charset.StandardCharsets.UTF_8));
        var builder=HttpRequest.newBuilder(owner.baseUrl().resolve(path)).timeout(settings.requestTimeout())
                .header("Authorization","Bearer "+owner.bearerToken())
                .header("X-Correlation-Id",work.correlation()).header("Accept","application/json");
        if (send) {
            var body=JsonNodeFactory.instance.objectNode().put("commandId",started.commandId().toString())
                    .put("orderId",work.candidate().order()).put("reason",work.reason())
                    .put("correlationId",work.correlation()).put("intentId",started.intentId().toString())
                    .put("claimToken",work.owner().token().toString()).put("generation",work.owner().generation())
                    .put("payloadHash",started.hash());
            builder.header("X-Command-Id",started.commandId().toString()).header("Idempotency-Key",started.key())
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        }
        var response=client.sendAsync(builder.build(),HttpResponse.BodyHandlers.discarding());
        try {
            response.get(settings.requestTimeout().toNanos(),TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            response.cancel(true);
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ex) {
            response.cancel(true);
        }
    }
}
