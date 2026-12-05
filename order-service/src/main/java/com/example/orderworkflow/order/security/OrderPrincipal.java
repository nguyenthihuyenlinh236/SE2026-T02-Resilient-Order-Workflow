package com.example.orderworkflow.order.security;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

public final class OrderPrincipal extends User {
    // The public contract currently provisions customer sessions only.
    private static final Set<String> PUBLIC_ROLES = Set.of("CUSTOMER");
    private final String principalId;
    private final String displayName;
    private final List<String> roles;

    OrderPrincipal(String principalId, String username, String passwordHash, String displayName, String[] roles) {
        super(username, passwordHash, Arrays.stream(roles).map(role -> new SimpleGrantedAuthority("PUBLIC_" + role)).toList());
        this.principalId = principalId;
        this.displayName = displayName;
        this.roles = List.of(roles);
    }

    static boolean acceptsRoles(String[] roles) {
        return roles.length != 0 && Arrays.stream(roles).allMatch(role -> role != null && PUBLIC_ROLES.contains(role));
    }

    public String principalId() { return principalId; }
    public String displayName() { return displayName; }
    public List<String> roles() { return roles; }
}
