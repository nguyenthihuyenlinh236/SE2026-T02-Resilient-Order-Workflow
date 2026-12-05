package com.example.orderworkflow.order.security;

import java.security.Principal;

/** Verified transport caller. Business identity and effect authorization remain with the endpoint owner. */
public record ServicePrincipal(String serviceId) implements Principal {
    @Override
    public String getName() {
        return serviceId;
    }
}
