package com.example.orderworkflow.order.security;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;

/** Resolve the identity from Order DB. Scoped permissions never enter the session. */
@Component
public final class PublicAccounts implements UserDetailsService {
    enum Identity { CUSTOMER, OPERATOR }

    private static final Pattern GRANT = Pattern.compile("ORDER_READ:[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final String VALID_TARGETS = """
            array_ndims(roles) = 1 AND NOT EXISTS (
                SELECT FROM unnest(roles) AS r(entry)
                WHERE starts_with(entry, 'ORDER_READ:') AND NOT EXISTS (
                    SELECT FROM orders o WHERE o.order_id = substr(entry, 12)))
            """;
    private final JdbcTemplate jdbc;

    public PublicAccounts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Optional<Identity> identity(String[] roles) {
        if (roles.length == 1 && "CUSTOMER".equals(roles[0])) return Optional.of(Identity.CUSTOMER);
        var seen = new HashSet<String>();
        for (String role : roles) {
            if (role == null || !seen.add(role)
                    || (!"OPERATOR".equals(role) && !GRANT.matcher(role).matches())) return Optional.empty();
        }
        return seen.contains("OPERATOR") ? Optional.of(Identity.OPERATOR) : Optional.empty();
    }

    @Override
    public OrderPrincipal loadUserByUsername(String username) {
        return jdbc.query("""
                SELECT principal_id, username, password_hash, display_name, roles
                FROM users WHERE username=? AND status='ACTIVE' AND
                """ + VALID_TARGETS, (rs, row) -> {
            var role = identity((String[]) rs.getArray("roles").getArray())
                    .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
            return new OrderPrincipal(rs.getString("principal_id"), rs.getString("username"),
                    rs.getString("password_hash"), rs.getString("display_name"), role);
        }, username).stream().findFirst()
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
    }

    public boolean current(OrderPrincipal principal) {
        return jdbc.query("SELECT roles FROM users WHERE principal_id=? AND status='ACTIVE' AND " + VALID_TARGETS,
                (rs, row) -> identity((String[]) rs.getArray(1).getArray())
                        .map(role -> principal.roles().equals(List.of(role.name()))).orElse(false),
                principal.principalId()).stream().findFirst().orElse(false);
    }
}
