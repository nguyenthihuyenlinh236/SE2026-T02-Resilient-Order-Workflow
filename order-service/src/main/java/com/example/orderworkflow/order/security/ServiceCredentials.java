package com.example.orderworkflow.order.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

final class ServiceCredentials {
    static final String GATE_INVOKE = "SERVICE_GATE_INVOKE";
    static final String GATE_READ = "SERVICE_GATE_READ";
    static final String EVIDENCE_WRITE = "SERVICE_EVIDENCE_WRITE";
    static final String CAPTURE_AUTHORITY_READ = "SERVICE_CAPTURE_AUTHORITY_READ";
    static final String EVIDENCE_READ = "SERVICE_EVIDENCE_READ";

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final Pattern AUTHORIZATION = Pattern.compile("Bearer ([A-Za-z0-9_-]{43,128})",
            Pattern.CASE_INSENSITIVE);
    private static final List<SimpleGrantedAuthority> DESTINATION_ROLES =
            List.of(GATE_INVOKE, GATE_READ, EVIDENCE_WRITE, EVIDENCE_READ).stream()
                    .map(SimpleGrantedAuthority::new).toList();
    private final Map<String, byte[]> digests = new HashMap<>();

    ServiceCredentials(String inventorySecret, String paymentSecret) {
        add("inventory-service", inventorySecret);
        add("payment-service", paymentSecret);
    }

    private void add(String service, String secret) {
        if (secret.isEmpty()) return;
        if (!TOKEN.matcher(secret).matches()) {
            throw new IllegalArgumentException("Invalid internal credential format for " + service);
        }
        byte[] digest = sha256(secret);
        if (digests.values().stream().anyMatch(existing -> MessageDigest.isEqual(existing, digest))) {
            throw new IllegalArgumentException("Order internal credentials must differ by service");
        }
        digests.put(service, digest);
    }

    Optional<ServicePrincipal> authenticate(String authorization) {
        if (authorization == null) return Optional.empty();
        var bearer = AUTHORIZATION.matcher(authorization);
        if (!bearer.matches()) return Optional.empty();
        byte[] digest = sha256(bearer.group(1));
        String service = null;
        for (var entry : digests.entrySet()) {
            if (MessageDigest.isEqual(entry.getValue(), digest)) service = entry.getKey();
        }
        return Optional.ofNullable(service).map(ServicePrincipal::new);
    }

    List<SimpleGrantedAuthority> authorities(ServicePrincipal caller) {
        if (!"payment-service".equals(caller.serviceId())) return DESTINATION_ROLES;
        return java.util.stream.Stream.concat(DESTINATION_ROLES.stream(),
                java.util.stream.Stream.of(new SimpleGrantedAuthority(CAPTURE_AUTHORITY_READ))).toList();
    }

    private static byte[] sha256(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
