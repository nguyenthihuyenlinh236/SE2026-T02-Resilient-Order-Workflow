package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.orderworkflow.inventory.api.InventoryDtos.*;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.*;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.*;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real PostgreSQL owner transaction, simulated Gate; not Order HTTPS acceptance. */
@Testcontainers
@SpringBootTest(properties={"spring.flyway.enabled=true","spring.sql.init.mode=never",
    "management.health.rabbit.enabled=false","inventory.closure.owner-enabled=true"})
class InventoryClosureOwnerIntegrationTests {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16");
    @DynamicPropertySource static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url",PG::getJdbcUrl);
        p.add("spring.datasource.username",PG::getUsername);
        p.add("spring.datasource.password",PG::getPassword);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryClosureService owner;
    @Autowired InventoryForwardService forward;
    @Autowired InventoryJournalProofs proofs;
    @MockitoBean OrderGateClient gate;
    final String order=UUID.randomUUID().toString(), resource=UUID.randomUUID().toString();
    JdbcTemplate observer;

    @BeforeEach void seed() {
        observer=new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        jdbc.update("""
            INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
            VALUES (?,'SKU',?,'Item',10)
            """,UUID.randomUUID(),order);
        when(gate.requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString()))
            .thenAnswer(call -> new OrderGateClient.AcceptedDecision(UUID.randomUUID(),UUID.randomUUID().toString(),
                UUID.randomUUID(),Instant.now(),call.getArgument(6,Long.class)));
    }
    Binding binding(String op) {
        String r=op.equals("CANCEL") ? order : resource;
        UUID command=UUID.randomUUID();
        String key=switch(op) {
            case "RESERVE" -> "reserve:"+order+":v1";
            case "COMMIT" -> "inventory:commit:"+order+":"+r+":v1";
            default -> "inventory:cancel:"+order+":v1";
        };
        return new Binding(UUID.randomUUID().toString(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),command,
            order,op,r,key,"closure:inventory-service:"+op+":"+command+":"+r+":v1",
            "a".repeat(64),"b".repeat(64),"canonical-v1");
    }
    CommandIdentity original(Binding b) {
        return new CommandIdentity(b.operation(),order,b.resourceId(),b.originalCommandId().toString(),
            b.originalIntentId().toString(),b.originalKey(),b.originalHash(),b.hashVersion());
    }
    void reserve(Binding b) {
        forward.reserve(new Reserve(original(b),"c".repeat(64),
            new ReserveRequest(order,resource,order,List.of(new Item("SKU",3))),new Fence("trace",UUID.randomUUID(),7)));
    }
    String stock() {
        return observer.queryForObject("SELECT to_jsonb(i)::text FROM inventory i WHERE store_id=?",String.class,order);
    }
    void absent(Binding b) {
        for (String table:List.of("inventory_closure_bindings","inventory_closure_journal",
                "inventory_closure_tombstones","inventory_closure_proof_versions"))
            assertThat(observer.queryForObject("SELECT count(*) FROM "+table+" WHERE closure_id=?",Integer.class,b.closureId())).isZero();
        assertThat(observer.queryForObject("SELECT count(*) FROM inventory_proof_versions WHERE intent_id=?",
            Integer.class,b.originalIntentId())).isZero();
    }

    @ParameterizedTest @ValueSource(strings={"RESERVE","COMMIT","CANCEL"})
    void closureFirstCommitsOneTransactionAndFinalReplayDoesNotCallGate(String op) {
        var b=binding(op); String before=stock();
        var proof=owner.close(b,UUID.randomUUID(),7,"trace");
        assertThat(proof.path("status").asText()).isEqualTo("NO_EFFECT");
        assertThat(proof.path("resourceVersion").intValue()).isEqualTo(1);
        var xids=observer.queryForList("""
            SELECT xmin::text FROM inventory_closure_bindings WHERE closure_id=? UNION ALL
            SELECT xmin::text FROM inventory_closure_journal WHERE closure_id=? UNION ALL
            SELECT xmin::text FROM inventory_closure_tombstones WHERE closure_id=? UNION ALL
            SELECT xmin::text FROM inventory_closure_proof_versions WHERE closure_id=?
            """,String.class,b.closureId(),b.closureId(),b.closureId(),b.closureId());
        assertThat(xids).hasSize(4); assertThat(xids.stream().distinct().count()).isEqualTo(1);
        assertThat(proofs.findExact(b.originalIntentId(),BigInteger.ONE,op,b.originalCommandId())).contains(proof);
        assertThat(owner.close(b,UUID.randomUUID(),8,"trace")).isEqualTo(proof);
        verify(gate,times(1)).requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString());
        if (op.equals("RESERVE")) assertThatThrownBy(()->reserve(b)).isInstanceOf(InventoryException.class)
            .extracting(e->((InventoryException)e).code()).isEqualTo("STALE_GENERATION");
        assertThat(stock()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void effectFirstRetainsProofAndStockOnClosureReplay(boolean commit) {
        var r=binding("RESERVE"); reserve(r);
        var b=commit ? binding("COMMIT") : r;
        if (commit) forward.commit(new Commit(original(b),"COM-1",new Fence("trace",UUID.randomUUID(),7)));
        String before=stock();
        var normal=proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId()).orElseThrow();
        var proof=owner.close(b,UUID.randomUUID(),7,"trace");
        assertThat(proof.path("status").asText()).isEqualTo("EFFECT_FOUND");
        assertThat(proof.path("resourceVersion").intValue()).isEqualTo(2);
        assertThat(owner.close(b,UUID.randomUUID(),7,"trace")).isEqualTo(proof);
        assertThat(proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId())).contains(normal);
        assertThat(stock()).isEqualTo(before);
        assertThat(observer.queryForObject("SELECT count(*) FROM inventory_closure_tombstones WHERE closure_id=?",
            Integer.class,b.closureId())).isZero();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void lostAcceptedOrProofFailureRollsBackEverything(boolean failProof) {
        var b=binding("RESERVE"); String before=stock();
        if (failProof) jdbc.execute("ALTER TABLE inventory_closure_proof_versions ADD CONSTRAINT owner_test_fault CHECK (closure_id <> '"+b.closureId()+"') NOT VALID");
        when(gate.requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString()))
            .thenAnswer(call -> {
                absent(b); // separate connection cannot see the pending binding
                if (!failProof) throw new InventoryException(503,"SERVICE_UNAVAILABLE","simulated lost ACCEPTED");
                return new OrderGateClient.AcceptedDecision(UUID.randomUUID(),UUID.randomUUID().toString(),UUID.randomUUID(),Instant.now(),7);
            });
        try {
            assertThatThrownBy(()->owner.close(b,UUID.randomUUID(),7,"trace")).isInstanceOf(RuntimeException.class);
            verify(gate).requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString());
            absent(b); assertThat(stock()).isEqualTo(before);
        } finally {
            if (failProof) jdbc.execute("ALTER TABLE inventory_closure_proof_versions DROP CONSTRAINT owner_test_fault");
        }
    }

    @Test void ownerHoldsOrderGuardAcrossGateAndCommit() throws Exception {
        var b=binding("RESERVE"); String before=stock();
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1); var pid=new AtomicInteger();
        when(gate.requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString()))
            .thenAnswer(call -> {
                pid.set(jdbc.queryForObject("SELECT pg_backend_pid()",Integer.class)); entered.countDown();
                if (!release.await(3,TimeUnit.SECONDS)) throw new IllegalStateException("test release missing");
                return new OrderGateClient.AcceptedDecision(UUID.randomUUID(),UUID.randomUUID().toString(),UUID.randomUUID(),Instant.now(),7);
            });
        var threads=Executors.newFixedThreadPool(2);
        try {
            var closing=threads.submit(()->owner.close(b,UUID.randomUUID(),7,"trace"));
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            var effect=threads.submit(()->reserve(b));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(1)).until(()->
                observer.queryForObject("SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND ?=ANY(pg_blocking_pids(pid)))",
                    Boolean.class,pid.get()));
            release.countDown();
            assertThat(closing.get(3,TimeUnit.SECONDS).path("status").asText()).isEqualTo("NO_EFFECT");
            assertThatThrownBy(()->effect.get(3,TimeUnit.SECONDS)).hasCauseInstanceOf(InventoryException.class);
            assertThat(stock()).isEqualTo(before);
        } finally { release.countDown(); threads.shutdownNow(); }
    }
}
