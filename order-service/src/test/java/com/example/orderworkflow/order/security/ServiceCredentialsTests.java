package com.example.orderworkflow.order.security;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ServiceCredentialsTests {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String inventory = token(64);
    private final String payment = token(64);

    @Test
    void bothEmptyDenyAuthentication() {
        var credentials = new ServiceCredentials("", "");
        assertTrue(credentials.authenticate("Bearer ").isEmpty(), "empty bearer");
        assertTrue(credentials.authenticate("Bearer " + inventory).isEmpty(), "unconfigured caller");
    }

    @Test
    void onlyPaymentConfigured() {
        var credentials = new ServiceCredentials("", payment);
        assertTrue(credentials.authenticate("Bearer " + inventory).isEmpty(), "inventory disabled");
        principal(credentials, payment, "payment-service");
    }

    @Test
    void onlyInventoryConfigured() {
        var credentials = new ServiceCredentials(inventory, "");
        assertTrue(credentials.authenticate("Bearer " + payment).isEmpty(), "payment disabled");
        principal(credentials, inventory, "inventory-service");
    }

    @Test
    void rejectsLengthsOutsideBounds() {
        rejectEither(token(42));
        rejectEither(token(129));
    }

    @Test
    void rejectsInvalidAlphabetWhitespaceAndPadding() {
        for (String suffix : new String[]{"+", "/", "=", " ", "\t", "\n", "é"}) {
            rejectEither(token(63) + suffix);
        }
        rejectEither(" " + token(63));
        rejectEither(token(30) + " " + token(33));
    }

    @Test
    void acceptsBothInclusiveBoundsInEitherPosition() {
        String shortToken = "-_" + token(41);
        String longToken = token(126) + "_-";
        for (String first : new String[]{shortToken, longToken}) {
            String second = first.equals(shortToken) ? longToken : shortToken;
            var credentials = new ServiceCredentials(first, second);
            principal(credentials, first, "inventory-service");
            principal(credentials, second, "payment-service");
        }
    }

    @Test
    void rejectsDuplicateCredentials() {
        rejected(payment, payment, "Order internal credentials must differ by service");
    }

    @Test
    void bindsExactPrincipalsAndAuthorities() {
        var credentials = new ServiceCredentials(inventory, payment);
        var shared = Set.of("SERVICE_GATE_INVOKE", "SERVICE_GATE_READ",
                "SERVICE_EVIDENCE_WRITE", "SERVICE_EVIDENCE_READ");
        var paymentRoles = new HashSet<>(shared);
        paymentRoles.add("SERVICE_CAPTURE_AUTHORITY_READ");
        exactRoles(credentials, principal(credentials, inventory, "inventory-service"), shared);
        exactRoles(credentials, principal(credentials, payment, "payment-service"), paymentRoles);
    }

    @Test
    void diagnosticsContainOnlyApprovedStaticText() {
        // Exact allowlist excludes raw canaries, digest representations and extra diagnostic fields.
        String canary = token(64);
        rejected(canary + "=", "", "Invalid internal credential format for inventory-service");
        rejected("", canary + "=", "Invalid internal credential format for payment-service");
        rejected(canary, canary, "Order internal credentials must differ by service");
    }

    private void rejectEither(String invalid) {
        rejected(invalid, payment, "Invalid internal credential format for inventory-service");
        rejected(inventory, invalid, "Invalid internal credential format for payment-service");
    }

    private static void rejected(String first, String second, String allowedMessage) {
        try {
            new ServiceCredentials(first, second);
        } catch (IllegalArgumentException error) {
            assertTrue(allowedMessage.equals(error.getMessage()) && error.getCause() == null
                    && error.getSuppressed().length == 0, "unexpected configuration diagnostic");
            return;
        } catch (RuntimeException unexpected) {
            fail("unexpected configuration failure type");
        }
        fail("invalid configuration accepted");
    }

    private static ServicePrincipal principal(ServiceCredentials credentials, String token, String expected) {
        var caller = credentials.authenticate("Bearer " + token);
        assertTrue(caller.isPresent() && expected.equals(caller.get().serviceId()), "service identity");
        return caller.orElseThrow();
    }

    private static void exactRoles(ServiceCredentials credentials, ServicePrincipal caller, Set<String> expected) {
        var actual = credentials.authorities(caller).stream().map(role -> role.getAuthority()).toList();
        assertTrue(actual.size() == expected.size() && actual.containsAll(expected), "exact service roles");
    }

    private static String token(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).substring(0, length);
    }
}
