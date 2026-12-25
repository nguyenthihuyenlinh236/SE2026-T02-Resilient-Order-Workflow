package com.example.orderworkflow.order.service;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("order.evidence.proof")
public record OwnerJournalProofProperties(Owner inventory, Owner payment, String sslBundle,
        @DefaultValue("500ms") Duration connectTimeout, @DefaultValue("2s") Duration requestTimeout,
        @DefaultValue("8") int maxInFlightPerOwner, @DefaultValue("65536") int maxResponseBytes) {

    public OwnerJournalProofProperties {
        if (connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.compareTo(connectTimeout) < 0
                || maxInFlightPerOwner < 1 || maxResponseBytes < 1) {
            throw new IllegalArgumentException("Invalid OwnerJournal transport limits");
        }
    }

    public record Owner(URI baseUrl, String bearerToken) {
        public Owner {
            if (baseUrl != null && (!"https".equalsIgnoreCase(baseUrl.getScheme()) || baseUrl.getHost() == null
                    || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null || baseUrl.getFragment() != null
                    || !(baseUrl.getPath().isEmpty() || "/".equals(baseUrl.getPath()))
                    || bearerToken == null || !bearerToken.matches("[!-~]+"))) {
                throw new IllegalArgumentException("OwnerJournal requires a trusted HTTPS origin and service credential");
            }
        }

        @Override
        public String toString() {
            return "Owner[baseUrl=" + baseUrl + ", bearerToken=<redacted>]";
        }
    }
}
