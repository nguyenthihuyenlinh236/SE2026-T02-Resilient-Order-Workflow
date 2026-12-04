package com.example.orderworkflow.order.security;

import java.util.Arrays;
import java.util.List;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

public final class OrderPrincipal extends User {
    private final String principalId;
    private final String displayName;
    private final List<String> roles;

    OrderPrincipal(String principalId, String username, String passwordHash, String displayName, String[] roles) {
        super(username, passwordHash, Arrays.stream(roles).map(SimpleGrantedAuthority::new).toList());
        this.principalId = principalId;
        this.displayName = displayName;
        this.roles = List.of(roles);
    }

    public String principalId() { return principalId; }
    public String displayName() { return displayName; }
    public List<String> roles() { return roles; }
}
