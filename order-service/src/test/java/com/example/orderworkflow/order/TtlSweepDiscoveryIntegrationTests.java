package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCandidate;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCursor;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.service.ExpiringCandidateScanner;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.example.orderworkflow.order.service.TtlCandidateScanner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class TtlSweepDiscoveryIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TtlCandidateScanner pending;
    @Autowired ExpiringCandidateScanner expiring;
    @Autowired OrderStateMachine machine;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void pendingSweepPreservesTimestampTiesAndExcludesRowsBeyondItsCutoff() {
        var time = now().minusMinutes(10);
        order("pending-a", time);
        order("pending-b", time);

        var first = pending.scanSweep(1, null, null);
        assertThat(first.candidates()).containsExactly(new ExpiryCandidate(time, "pending-a"));
        order("pending-later", first.cutoff().plusNanos(1_000));
        var second = pending.scanSweep(2, first.candidates().get(0), first.cutoff());
        assertThat(second.cutoff()).isEqualTo(first.cutoff());
        assertThat(second.candidates()).containsExactly(new ExpiryCandidate(time, "pending-b"));
        assertThat(pending.scanSweep(2, second.candidates().get(0), first.cutoff()).candidates()).isEmpty();
        assertThat(pending.scanSweep(1, second.candidates().get(0), null).candidates())
                .extracting(ExpiryCandidate::orderId).containsExactly("pending-later");
    }

    @Test
    void expiringSweepReturnsExactObservedAuthorityAndSkipsLiveAndExhaustedRows() {
        var due = now().minusMinutes(1);
        var a = expiredClaim("expiring-a", due);
        var b = expiredClaim("expiring-b", due);
        expiredClaim("expiring-held", due.minusSeconds(1));
        jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE order_id='expiring-held'");
        expiredClaim("expiring-live", now().plusMinutes(1));

        var first = expiring.scan(1, null, null);
        assertThat(first.candidates()).containsExactly(a);
        assertThat(expiring.scan(2, a.cursor(), first.cutoff()).candidates()).containsExactly(b);
        assertThat(expiring.scan(2, b.cursor(), first.cutoff()).candidates()).isEmpty();
        assertThat(machine.takeOverExpiredWithAuthority(a.cursor().orderId(), a.token(), a.generation())).isNotNull();
        assertThat(machine.takeOverExpiredWithAuthority(a.cursor().orderId(), a.token(), a.generation())).isNull();
    }

    @Test
    void validatesPageLimitAndRejectsAmbientTransaction() {
        assertThatThrownBy(() -> pending.scanSweep(1001, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> expiring.scan(0, null, null)).isInstanceOf(IllegalArgumentException.class);
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.execute(status -> pending.scanSweep(1, null, null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tx.execute(status -> expiring.scan(1, null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    private OffsetDateTime now() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
    }

    private void order(String id, OffsetDateTime due) {
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                  reservation_id,correlation_id,created_at,updated_at,expire_at)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,clock_timestamp()-interval '1 hour',
                  clock_timestamp(),?)
                """, id, "res-" + id, id, due);
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (?,?,'RUNNING','SUCCESS')",
                UUID.randomUUID(), id);
    }

    private ExpiringCandidate expiredClaim(String id, OffsetDateTime leaseUntil) {
        order(id, now().minus(Duration.ofMinutes(20)));
        var claim = machine.claimExpiredWithAuthority(id);
        assertThat(claim).isNotNull();
        jdbc.update("""
                UPDATE sagas SET claimed_at=?,lease_until=? WHERE order_id=?
                """, leaseUntil.minusSeconds(30), leaseUntil, id);
        return new ExpiringCandidate(new ExpiringCursor(leaseUntil, id),
                claim.token(), claim.generation());
    }
}
