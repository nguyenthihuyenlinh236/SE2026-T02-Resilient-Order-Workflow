package com.example.orderworkflow.order.security;

import java.util.List;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

public final class OrderPrincipal extends User {
    private final String principalId;
    private final String displayName;
    private final List<String> roles;

    OrderPrincipal(String principalId, String username, String passwordHash, String displayName, PublicAccounts.Identity role) {
        super(username, passwordHash, List.of(new SimpleGrantedAuthority("PUBLIC_" + role.name())));
        this.principalId = principalId;
        this.displayName = displayName;
        this.roles = List.of(role.name());
    }

    public String principalId() { return principalId; }
    public String displayName() { return displayName; }
    public List<String> roles() { return roles; }
}
