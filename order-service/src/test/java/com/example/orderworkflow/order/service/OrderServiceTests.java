package com.example.orderworkflow.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.security.PublicAccounts;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.repository.OrderRecords.CatalogProduct;
import com.example.orderworkflow.order.repository.OrderRecords.IdempotencyRecord;
import com.example.orderworkflow.order.repository.OrderRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

@ExtendWith(MockitoExtension.class)
class OrderServiceTests {
    @Mock OrderRepository repository;
    @Mock SagaRepository sagaRepository;
    @Mock SagaPersistenceRepository persistence;
    @Mock OrderPrincipal principal;
    @Mock PublicAccounts accounts;
    OrderService service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(principal.principalId()).thenReturn("CLIENT-001");
        org.mockito.Mockito.lenient().when(principal.roles()).thenReturn(List.of("CUSTOMER"));
        service = new OrderService(repository, sagaRepository, persistence, accounts,
                new ObjectMapper().registerModule(new JavaTimeModule())
                        .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS),
                Duration.ofMinutes(15));
    }

    @Test
    void combinesDuplicateSkusBeforePricingAndPersistence() {
        var request = new CreateOrderRequest("STORE-001",
                List.of(new ItemRequest("SKU-001", 1), new ItemRequest("SKU-001", 2)), "MOCK_BALANCE", true);
        when(repository.claimIdempotencyKey(eq("CLIENT-001"), eq("key-1"), anyString(), anyString())).thenReturn(true);
        when(repository.lockCatalog("STORE-001", List.of("SKU-001")))
                .thenReturn(List.of(new CatalogProduct("SKU-001", "One", new BigDecimal("10.00"), "VND", true)));
        when(repository.databaseTime()).thenReturn(Instant.parse("2026-11-13T10:00:00Z"));

        var response = service.create(request, principal, "key-1", "corr-1");

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body().path("status").asText()).isEqualTo("PENDING");
        String orderId = response.body().path("orderId").asText();
        var quantities = ArgumentCaptor.<Map<String, Integer>>captor();
        verify(repository).insertItems(eq(orderId), quantities.capture(), any());
        assertThat(quantities.getValue()).containsExactly(Map.entry("SKU-001", 3));
        verify(repository).insertOrder(eq(orderId), eq("CLIENT-001"), eq("STORE-001"),
                eq(new BigDecimal("30.00")), eq("VND"), anyString(), eq("corr-1"),
                eq(Instant.parse("2026-11-13T10:00:00Z")), eq(Instant.parse("2026-11-13T10:15:00Z")),
                eq("MOCK_ACCOUNT"), anyString());
    }

    @Test
    void conflictingStoredHashReturnsContractConflict() {
        var request = new CreateOrderRequest("STORE-001",
                List.of(new ItemRequest("SKU-001", 1)), "MOCK_BALANCE", true);
        when(repository.claimIdempotencyKey(eq("CLIENT-001"), eq("key-2"), anyString(), anyString())).thenReturn(false);
        when(repository.findIdempotency("CLIENT-001", "key-2"))
                .thenReturn(Optional.of(new IdempotencyRecord("different-hash", "create-order-v1", 202, "{}")));

        assertThatThrownBy(() -> service.create(request, principal, "key-2", null))
                .isInstanceOfSatisfying(OrderException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
    }

    @Test
    void rejectsInvalidOrderIdentifierBeforeQueryingDatabase() {
        assertThatThrownBy(() -> service.get("bad id", principal))
                .isInstanceOfSatisfying(OrderException.class, error -> {
                    assertThat(error.status()).isEqualTo(400);
                    assertThat(error.code()).isEqualTo("INVALID_IDENTIFIER");
                });
    }

    @Test
    void canonicalPayloadAndHashAreStableForEquivalentItemOrders() {
        var first = new CreateOrderRequest("STORE-001", List.of(
                new ItemRequest("SKU-002", 1), new ItemRequest("SKU-001", 1),
                new ItemRequest("SKU-001", 2)), "MOCK_BALANCE", true);
        var equivalent = new CreateOrderRequest("STORE-001", List.of(
                new ItemRequest("SKU-001", 3), new ItemRequest("SKU-002", 1)), "MOCK_BALANCE", true);
        when(repository.claimIdempotencyKey(eq("CLIENT-001"), eq("stable-1"), anyString(), anyString())).thenReturn(true);
        when(repository.claimIdempotencyKey(eq("CLIENT-001"), eq("stable-2"), anyString(), anyString())).thenReturn(true);
        when(repository.lockCatalog(eq("STORE-001"), any())).thenReturn(List.of(
                new CatalogProduct("SKU-001", "One", new BigDecimal("10.00"), "VND", true),
                new CatalogProduct("SKU-002", "Two", new BigDecimal("20.00"), "VND", true)));
        when(repository.databaseTime()).thenReturn(Instant.parse("2026-11-13T10:00:00Z"));

        service.create(first, principal, "stable-1", "corr-1");
        service.create(equivalent, principal, "stable-2", "corr-2");

        var hash = ArgumentCaptor.forClass(String.class);
        verify(repository).claimIdempotencyKey(eq("CLIENT-001"), eq("stable-1"), hash.capture(), eq("create-order-v1"));
        verify(repository).claimIdempotencyKey(eq("CLIENT-001"), eq("stable-2"), hash.capture(), eq("create-order-v1"));
        assertThat(hash.getAllValues()).containsExactly("ec1ba1f6b301fa7ce62933c40a4be181b0b1f7f549af31b47d665c7f58977b45", "ec1ba1f6b301fa7ce62933c40a4be181b0b1f7f549af31b47d665c7f58977b45");
    }
}
