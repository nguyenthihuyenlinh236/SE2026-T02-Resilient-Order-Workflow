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
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
@org.springframework.test.context.TestPropertySource(properties =
        "INVENTORY_INTERNAL_ORDER_TOKEN=abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")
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
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired com.example.orderworkflow.inventory.repository.InventoryClosureBindings bindings;
    @Autowired com.example.orderworkflow.inventory.repository.InventoryRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.example.orderworkflow.inventory.repository.InventoryOperations operations;
    @Autowired InventoryClosureService owner;
    @Autowired InventoryForwardService forward;
    @Autowired InventoryJournalProofs proofs;
    @MockitoBean OrderGateClient gate;
    final String order=UUID.randomUUID().toString(), resource=UUID.randomUUID().toString();
    JdbcTemplate observer;

    @Autowired org.springframework.test.web.servlet.MockMvc mvc;

    private static final String HTTP_TOKEN =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String CLOSURE_PATH =
            "/internal/v1/operation-closures";

    @Test
    void closureHttpAuthenticatesAndReturnsImmutableSnapshot() throws Exception {
        var b = binding("RESERVE");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var stable = new java.util.TreeMap<String, Object>();
        stable.put("closureId", b.closureId());
        stable.put("orderId", b.orderId());
        stable.put("operation", b.operation());
        stable.put("resourceId", b.resourceId());
        stable.put("intentId", b.originalIntentId().toString());
        stable.put("commandId", b.originalCommandId().toString());
        stable.put("attemptId", null);
        stable.put("obligationId", null);
        stable.put("ownerPrincipalId", null);
        stable.put("payloadHash", b.originalHash());

        String hash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(json.writeValueAsBytes(stable)));

        var body = new java.util.TreeMap<>(stable);
        body.put("generation", 7);
        body.put("claimToken", UUID.randomUUID().toString());

        String beforeStock = stock();

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post(CLOSURE_PATH)
                .contentType("application/json")
                .content(json.writeValueAsBytes(body)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());

        verifyNoInteractions(gate);
        absent(b);

        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post(CLOSURE_PATH)
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace")
                .header("X-Command-Id", b.originalCommandId())
                .header("X-Closure-Intent-Id", b.closureIntentId())
                .header("X-Closure-Command-Id", b.closureCommandId())
                .header("X-Closure-Request-Hash", hash)
                .header("Idempotency-Key", b.closureKey())
                .contentType("application/json")
                .content(json.writeValueAsBytes(body));

        // Invalid stable hash must fail before Gate or owner writes.
        mvc.perform(request.with(req -> {
                    req.removeHeader("X-Closure-Request-Hash");
                    req.addHeader("X-Closure-Request-Hash", "0".repeat(64));
                    return req;
                }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());

        request.with(req -> {
            req.removeHeader("X-Closure-Request-Hash");
            req.addHeader("X-Closure-Request-Hash", hash);
            return req;
        });

        verifyNoInteractions(gate);
        absent(b);
        assertThat(stock()).isEqualTo(beforeStock);

        // Simulate lost ACCEPTED at the owner boundary.
        doThrow(new InventoryException(503, "SERVICE_UNAVAILABLE",
                "simulated lost ACCEPTED"))
                .when(gate).requireClosureAccepted(
                        anyString(), any(), any(), anyString(),
                        anyString(), any(), anyLong(), anyString());

        mvc.perform(request)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable());

        verify(gate, times(1)).requireClosureAccepted(
                anyString(), any(), any(), anyString(),
                anyString(), any(), anyLong(), anyString());

        absent(b);
        assertThat(stock()).isEqualTo(beforeStock);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(CLOSURE_PATH + "/" + b.closureId())
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());

        verify(gate, times(1)).requireClosureAccepted(
                anyString(), any(), any(), anyString(),
                anyString(), any(), anyLong(), anyString());

        reset(gate);
        when(gate.requireClosureAccepted(
                anyString(), any(), any(), anyString(),
                anyString(), any(), anyLong(), anyString()))
                .thenAnswer(call -> new OrderGateClient.AcceptedDecision(
                        UUID.randomUUID(), UUID.randomUUID().toString(),
                        UUID.randomUUID(), Instant.now(),
                        call.getArgument(6, Long.class)));

        var result = mvc.perform(request)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();

        var snapshot = json.readTree(result.getResponse().getContentAsString());

        assertThat(snapshot.size()).isEqualTo(5);
        assertThat(snapshot.path("closureId").asText()).isEqualTo(b.closureId());
        assertThat(snapshot.path("status").asText()).isEqualTo("NO_EFFECT");
        assertThat(snapshot.path("effectId").isNull()).isTrue();
        assertThat(snapshot.path("closedAt").isTextual()).isTrue();
        assertThat(snapshot.has("reasonCode")).isTrue();

        verify(gate).requireClosureAccepted(
                eq(b.orderId()), eq(b.closureIntentId()),
                eq(b.closureCommandId()), eq(b.originalHash()),
                eq(hash), any(), eq(7L), eq("trace"));

        var history = closureHistory(b);
        clearInvocations(gate);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(CLOSURE_PATH + "/" + b.closureId()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());

        var read = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(CLOSURE_PATH + "/" + b.closureId())
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();

        assertThat(json.readTree(read.getResponse().getContentAsString()))
                .isEqualTo(snapshot);

        body.put("generation", 8);
        body.put("claimToken", UUID.randomUUID().toString());

        var replay = mvc.perform(request.content(json.writeValueAsBytes(body)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();

        assertThat(json.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(snapshot);

        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(history);
        assertThat(stock()).isEqualTo(beforeStock);
    }

    @ParameterizedTest
    @ValueSource(strings={"RESERVE","COMMIT","PROOF"})
    void nonClosureHttpRejectsClosureHeadersAfterAuthentication(String route) throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var b = binding(route.equals("COMMIT") ? "COMMIT" : "RESERVE");

        if (route.equals("COMMIT")) reserve(binding("RESERVE"));
        if (route.equals("PROOF")) owner.close(b, UUID.randomUUID(), 7, "trace");

        var stable = new java.util.TreeMap<String,Object>();
        stable.put("operation", b.operation());
        stable.put("orderId", order);
        stable.put("reservationId", resource);
        stable.put("intentId", b.originalIntentId().toString());

        if (route.equals("COMMIT")) {
            stable.put("commitId", "COM-HEADER-GUARD");
        } else {
            stable.put("storeId", order);
            stable.put("items", List.of(new java.util.TreeMap<>(
                    java.util.Map.of("sku","SKU","quantity",3))));
        }

        String hash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(json.writeValueAsBytes(stable)));

        var body = new java.util.TreeMap<>(stable);
        body.remove("operation");
        body.put("commandId", b.originalCommandId().toString());
        body.put("correlationId", "trace");
        body.put("claimToken", UUID.randomUUID().toString());
        body.put("generation", 7);
        body.put("payloadHash", hash);

        String[] names = {"X-Closure-Intent-Id",
                "X-Closure-Command-Id", "X-Closure-Request-Hash"};
        String[] values = {b.closureIntentId().toString(),
                b.closureCommandId().toString(), b.closureHash()};

        clearInvocations(gate);
        var before = httpGuardSnapshot();

        for (int scenario=1; scenario<=10; scenario++) {
            for (boolean authenticated : new boolean[]{false,true}) {
                org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request;

                if (route.equals("PROOF")) {
                    request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get("/internal/v1/journal-proofs/" + b.originalIntentId() + "/versions/1")
                            .param("operation", b.operation())
                            .param("commandId", b.originalCommandId().toString());
                } else {
                    String path = route.equals("COMMIT")
                            ? "/internal/v1/reservations/" + resource + "/commit"
                            : "/internal/v1/reservations";

                    request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post(path)
                            .header("X-Command-Id", b.originalCommandId())
                            .header("Idempotency-Key", b.originalKey())
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(body));
                }

                request.header("X-Correlation-Id", "trace");
                if (authenticated) {
                    request.header("Authorization", "Bearer " + HTTP_TOKEN);
                }

                if (scenario<=7) {
                    for (int i=0; i<3; i++) {
                        if ((scenario & (1<<i)) != 0) {
                            request.header(names[i], values[i]);
                        }
                    }
                } else {
                    int i = scenario-8;
                    request.header(names[i], values[i], values[i]);
                }

                var result = mvc.perform(request).andReturn();

                assertThat(result.getResponse().getStatus())
                        .as("%s scenario %s authenticated=%s",
                                route, scenario, authenticated)
                        .isEqualTo(authenticated ? 400 : 401);

                if (authenticated) {
                    assertThat(result.getResolvedException())
                            .isInstanceOf(InventoryException.class)
                            .hasMessage("Closure headers are only permitted on Closure POST");
                }

                verifyNoInteractions(gate);
                assertThat(httpGuardSnapshot()).isEqualTo(before);
            }
        }
    }

    List<String> httpGuardSnapshot() {
        return observer.queryForList("""
            SELECT 'stock:' || to_jsonb(x)::text FROM inventory x
            UNION ALL SELECT 'guard:' || to_jsonb(x)::text FROM inventory_order_guards x
            UNION ALL SELECT 'reservation:' || to_jsonb(x)::text FROM reservations x
            UNION ALL SELECT 'item:' || to_jsonb(x)::text FROM reservation_items x
            UNION ALL SELECT 'operation:' || to_jsonb(x)::text FROM inventory_operations x
            UNION ALL SELECT 'binding:' || to_jsonb(x)::text FROM inventory_closure_bindings x
            UNION ALL SELECT 'journal:' || to_jsonb(x)::text FROM inventory_closure_journal x
            UNION ALL SELECT 'tombstone:' || to_jsonb(x)::text FROM inventory_closure_tombstones x
            UNION ALL SELECT 'proof:' || to_jsonb(x)::text FROM inventory_closure_proof_versions x
            UNION ALL SELECT 'index:' || to_jsonb(x)::text FROM inventory_proof_versions x
            UNION ALL SELECT 'history:' || to_jsonb(x)::text FROM inventory_journal_proof_history x
            ORDER BY 1
            """, String.class);
    }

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

    @ParameterizedTest
    @ValueSource(strings={"NO_EFFECT:missing","EFFECT_FOUND:missing",
        "NO_EFFECT:status","EFFECT_FOUND:status","NO_EFFECT:generation","EFFECT_FOUND:generation",
        "NO_EFFECT:hash","EFFECT_FOUND:hash"})
    void finalReplayRejectsMissingOrMismatchedProofBeforeGate(String scenario) throws Exception {
        var b=binding("RESERVE");
        if (scenario.startsWith("EFFECT_FOUND")) reserve(b);
        var saved=owner.close(b,UUID.randomUUID(),7,"trace");
        String beforeStock=stock();
        clearInvocations(gate);
        // Deliberate persisted-history fault, confined to this test's Closure.
        jdbc.execute("ALTER TABLE inventory_closure_proof_versions DISABLE TRIGGER inventory_closure_proof_versions_immutable");
        try {
            if (scenario.endsWith("missing")) {
                jdbc.update("DELETE FROM inventory_closure_proof_versions WHERE closure_id=?",b.closureId());
            } else if (scenario.endsWith("generation")) {
                jdbc.update("UPDATE inventory_closure_proof_versions SET generation=generation+1 WHERE closure_id=?",b.closureId());
            } else {
                String field=scenario.endsWith("hash") ? "evidenceHash" : "status";
                String value=scenario.endsWith("hash") ? "0".repeat(64) : "EFFECT_UNRESOLVED";
                jdbc.update("UPDATE inventory_closure_proof_versions SET snapshot=jsonb_set(snapshot,ARRAY[?]::text[],to_jsonb(?::text)) WHERE closure_id=?",
                    field,value,b.closureId());
            }
        } finally {
            jdbc.execute("ALTER TABLE inventory_closure_proof_versions ENABLE TRIGGER inventory_closure_proof_versions_immutable");
        }
        var before=observer.queryForList("SELECT to_jsonb(p)::text FROM inventory_closure_proof_versions p WHERE closure_id=?",String.class,b.closureId());
        var journal=observer.queryForObject("SELECT to_jsonb(j)::text FROM inventory_closure_journal j WHERE closure_id=?",String.class,b.closureId());
        assertThatThrownBy(()->owner.close(b,UUID.randomUUID(),8,"trace"))
            .isInstanceOf(InventoryException.class)
            .extracting(e->((InventoryException)e).code()).isEqualTo("SERVICE_UNAVAILABLE");
        verifyNoInteractions(gate);
        assertThat(observer.queryForList("SELECT to_jsonb(p)::text FROM inventory_closure_proof_versions p WHERE closure_id=?",String.class,b.closureId())).isEqualTo(before);
        assertThat(observer.queryForObject("SELECT to_jsonb(j)::text FROM inventory_closure_journal j WHERE closure_id=?",String.class,b.closureId())).isEqualTo(journal);
        assertThat(stock()).isEqualTo(beforeStock);
        assertThat(saved.path("status").asText()).isEqualTo(scenario.split(":")[0]);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(CLOSURE_PATH + "/" + b.closureId())
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isServiceUnavailable());

        verifyNoInteractions(gate);
        assertThat(observer.queryForList("SELECT to_jsonb(p)::text FROM inventory_closure_proof_versions p WHERE closure_id=?",String.class,b.closureId())).isEqualTo(before);
        assertThat(observer.queryForObject("SELECT to_jsonb(j)::text FROM inventory_closure_journal j WHERE closure_id=?",String.class,b.closureId())).isEqualTo(journal);
        assertThat(stock()).isEqualTo(beforeStock);
    }

    /** Seed committed history through storage primitives; this tests replay, not effect execution. */
    @ParameterizedTest @ValueSource(strings={"NO_EFFECT","EFFECT_FOUND",
        "EFFECT_FOUND:journal","EFFECT_FOUND:index"})
    void missingFinalV2NeverFallsBackToHistoricalUnresolvedV1(String scenario) throws Exception {
        String status = scenario.split(":")[0];
        var b=binding("RESERVE");
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.executeWithoutResult(t -> {
            repository.lockOrder(order);
            bindings.bindAccepted(b);
            jdbc.update("""
                INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                  intent_id,command_id,command_payload_hash,closure_request_hash,generation,status,hash_schema_version)
                VALUES (?,?,?,?,?,?,?,?,?,7,'EFFECT_UNRESOLVED','canonical-v1')
                """,b.closureId(),b.closureKey(),order,b.operation(),resource,b.originalIntentId(),
                b.originalCommandId(),b.originalHash(),b.closureHash());
            proofs.saveClosureProof(b,new OrderGateClient.AcceptedDecision(UUID.randomUUID(),
                UUID.randomUUID().toString(),UUID.randomUUID(),Instant.now(),7));
        });
        var v1=proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId()).orElseThrow();
        assertThat(v1.path("status").asText()).isEqualTo("EFFECT_UNRESOLVED");
        tx.executeWithoutResult(t -> {
            repository.lockOrder(order);
            jdbc.update("""
                UPDATE inventory_closure_journal SET status=?,effect_id=?,closed_at=clock_timestamp()
                WHERE closure_id=?
                """,status,status.equals("EFFECT_FOUND") ? resource : null,b.closureId());
            if (status.equals("NO_EFFECT")) jdbc.update("""
                INSERT INTO inventory_closure_tombstones(closure_id,order_id,operation,command_id,resource_id,
                  closed_generation,intent_id,command_payload_hash,closure_request_hash)
                VALUES (?,?,?,?,?,7,?,?,?)
                """,b.closureId(),order,b.operation(),b.originalCommandId(),resource,b.originalIntentId(),
                b.originalHash(),b.closureHash());
            proofs.saveClosureProof(b,new OrderGateClient.AcceptedDecision(UUID.randomUUID(),
                UUID.randomUUID().toString(),UUID.randomUUID(),Instant.now(),7));
        });
        var v2=proofs.findExact(b.originalIntentId(),BigInteger.TWO,b.operation(),b.originalCommandId()).orElseThrow();
        assertThat(v2.path("status").asText()).isEqualTo(status);
        assertThat(owner.close(b,UUID.randomUUID(),7,"trace")).isEqualTo(v2);
        assertThat(proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId())).contains(v1);
        // Remove only final proof/decision. Keep immutable v1 and the shared version index.
        tx.executeWithoutResult(t -> {
            if (scenario.endsWith(":journal")) {
                // Deliberate corruption in isolated Testcontainers DB only.
                jdbc.execute("ALTER TABLE inventory_closure_journal DISABLE TRIGGER inventory_closure_history");
                assertThat(jdbc.update("""
                    UPDATE inventory_closure_journal
                    SET generation=generation+1 WHERE closure_id=?
                    """,b.closureId())).isEqualTo(1);
                jdbc.execute("ALTER TABLE inventory_closure_journal ENABLE TRIGGER inventory_closure_history");
            } else if (scenario.endsWith(":index")) {
                jdbc.execute("ALTER TABLE inventory_proof_versions DISABLE TRIGGER inventory_proof_versions_immutable");
                assertThat(jdbc.update("""
                    DELETE FROM inventory_proof_versions
                    WHERE intent_id=? AND resource_version=2
                    """,b.originalIntentId())).isEqualTo(1);
                jdbc.execute("ALTER TABLE inventory_proof_versions ENABLE TRIGGER inventory_proof_versions_immutable");
            } else {
                jdbc.execute("ALTER TABLE inventory_closure_proof_versions DISABLE TRIGGER inventory_closure_proof_versions_immutable");
                assertThat(jdbc.update("DELETE FROM inventory_closure_proof_versions WHERE closure_id=? AND resource_version=2",b.closureId())).isEqualTo(1);
                jdbc.execute("ALTER TABLE inventory_closure_proof_versions ENABLE TRIGGER inventory_closure_proof_versions_immutable");
            }
        });
        clearInvocations(gate);
        var before=closureHistory(b); String beforeStock=stock();
        assertThatThrownBy(()->owner.close(b,UUID.randomUUID(),8,"trace"))
            .isInstanceOf(InventoryException.class)
            .extracting(e->((InventoryException)e).status()).isEqualTo(503);
        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(before);
        assertThat(stock()).isEqualTo(beforeStock);
        var historical=proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId()).orElseThrow();
        assertThat(historical).isEqualTo(v1);
        assertThat(historical.path("evidenceHash")).isEqualTo(v1.path("evidenceHash"));

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(CLOSURE_PATH + "/" + b.closureId())
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isServiceUnavailable());

        var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/internal/v1/journal-proofs/" + b.originalIntentId() + "/versions/1")
                .param("operation", b.operation())
                .param("commandId", b.originalCommandId().toString())
                .header("Authorization", "Bearer " + HTTP_TOKEN)
                .header("X-Correlation-Id", "trace"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk())
                .andReturn();

        assertThat(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(response.getResponse().getContentAsString())).isEqualTo(v1);
        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(before);
        assertThat(stock()).isEqualTo(beforeStock);
        if (scenario.contains(":")) {
            // Journal/index corruption must not rewrite immutable proof v2.
            assertThat(proofs.findExact(b.originalIntentId(),BigInteger.TWO,b.operation(),b.originalCommandId())).contains(v2);
        } else {
            assertThat(proofs.findExact(b.originalIntentId(),BigInteger.TWO,b.operation(),b.originalCommandId())).isEmpty();
        }
    }

    List<String> closureHistory(Binding b) {
        // Independent connection observes all committed owner records and version allocations.
        return observer.queryForList("""
            SELECT 'binding:' || to_jsonb(x)::text FROM inventory_closure_bindings x WHERE closure_id=?
            UNION ALL SELECT 'journal:' || to_jsonb(x)::text FROM inventory_closure_journal x WHERE closure_id=?
            UNION ALL SELECT 'tombstone:' || to_jsonb(x)::text FROM inventory_closure_tombstones x WHERE closure_id=?
            UNION ALL SELECT 'proof:' || to_jsonb(x)::text FROM inventory_closure_proof_versions x WHERE closure_id=?
            UNION ALL SELECT 'index:' || to_jsonb(x)::text FROM inventory_proof_versions x WHERE intent_id=?
            ORDER BY 1
            """,String.class,b.closureId(),b.closureId(),b.closureId(),b.closureId(),b.originalIntentId());
    }

    @Test void unresolvedOwnerRepeatsWithoutGateThenObservesCommittedEffect() {
        reserve(binding("RESERVE"));
        var b=binding("COMMIT");
        String reservedStock=stock();
        var unresolved=owner.close(b,UUID.randomUUID(),7,"trace");
        assertThat(unresolved.path("status").asText()).isEqualTo("EFFECT_UNRESOLVED");
        assertThat(unresolved.path("resourceVersion").intValue()).isEqualTo(1);
        var before=closureHistory(b);
        clearInvocations(gate);
        assertThat(owner.close(b,UUID.randomUUID(),8,"trace")).isEqualTo(unresolved);
        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(before);
        assertThat(stock()).isEqualTo(reservedStock);

        forward.commit(new Commit(original(b),"COM-OWNER-TRANSITION",new Fence("trace",UUID.randomUUID(),8)));
        String committedStock=stock();
        var normal=proofs.findExact(b.originalIntentId(),BigInteger.TWO,b.operation(),b.originalCommandId()).orElseThrow();
        clearInvocations(gate);
        var result=owner.close(b,UUID.randomUUID(),8,"trace");
        assertThat(result.path("status").asText()).isEqualTo("EFFECT_FOUND");
        // Normal Commit consumes v2 in the shared stream; final Closure is v3.
        assertThat(result.path("resourceVersion").intValue()).isEqualTo(3);
        assertThat(result.path("closure").path("effectId").asText()).isEqualTo("COM-OWNER-TRANSITION");
        assertThat(result.path("closure").path("generation").longValue()).isEqualTo(8);
        verify(gate,times(1)).requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString());
        var xids=observer.queryForList("""
            SELECT xmin::text FROM inventory_closure_journal WHERE closure_id=?
            UNION ALL SELECT xmin::text FROM inventory_closure_proof_versions WHERE closure_id=? AND resource_version=3
            UNION ALL SELECT xmin::text FROM inventory_proof_versions WHERE intent_id=? AND resource_version=3
            """,String.class,b.closureId(),b.closureId(),b.originalIntentId());
        assertThat(xids).hasSize(3);
        assertThat(xids.stream().distinct().count()).isEqualTo(1);
        assertThat(proofs.findExact(b.originalIntentId(),BigInteger.ONE,b.operation(),b.originalCommandId())).contains(unresolved);
        assertThat(proofs.findExact(b.originalIntentId(),BigInteger.TWO,b.operation(),b.originalCommandId())).contains(normal);
        before=closureHistory(b);
        clearInvocations(gate);
        assertThat(owner.close(b,UUID.randomUUID(),9,"trace")).isEqualTo(result);
        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(before);
        assertThat(stock()).isEqualTo(committedStock);
        assertThat(observer.queryForObject("SELECT count(*) FROM inventory_closure_tombstones WHERE closure_id=?",Integer.class,b.closureId())).isZero();
    }

    @Test void canonicalCancelEffectFirstReplaysWithoutChangingStock() {
        reserve(binding("RESERVE"));
        var b=binding("CANCEL");
        // Canonical Cancel fixture uses existing domain/storage primitives; no HTTP/Gate activation.
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(t -> {
            repository.lockOrder(order);
            var reservation=repository.byId(resource).orElseThrow();
            repository.release(reservation);
            var at=repository.cancelOrder(order);
            operations.save(original(b),7,null,null,"CANCELLATION_RECORDED",
                new CancelResult(order,b.originalKey(),"CANCELLATION_RECORDED",resource,"RELEASED",at));
        });
        String beforeStock=stock();
        String effect=observer.queryForObject("SELECT to_jsonb(x)::text FROM inventory_operations x WHERE idempotency_key=?",String.class,b.originalKey());
        var result=owner.close(b,UUID.randomUUID(),7,"trace");
        assertThat(result.path("status").asText()).isEqualTo("EFFECT_FOUND");
        assertThat(result.path("closure").path("effectId").asText()).isEqualTo(order);
        assertThat(result.path("tombstone").isNull()).isTrue();
        var before=closureHistory(b);
        clearInvocations(gate);
        assertThat(owner.close(b,UUID.randomUUID(),8,"trace")).isEqualTo(result);
        verifyNoInteractions(gate);
        assertThat(closureHistory(b)).isEqualTo(before);
        assertThat(stock()).isEqualTo(beforeStock);
        assertThat(observer.queryForObject("SELECT to_jsonb(x)::text FROM inventory_operations x WHERE idempotency_key=?",String.class,b.originalKey())).isEqualTo(effect);
        assertThat(observer.queryForObject("SELECT status FROM reservations WHERE reservation_id=?",String.class,resource)).isEqualTo("RELEASED");
    }

    @Test void expiredOwnerTransactionRollsBackAfterDelayedAccepted() {
        var b=binding("RESERVE"); String beforeStock=stock();
        when(gate.requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString()))
            .thenAnswer(call -> {
                absent(b);
                // Fault injection: exceed the actual five-second Spring transaction deadline.
                new CountDownLatch(1).await(6,TimeUnit.SECONDS);
                return new OrderGateClient.AcceptedDecision(UUID.randomUUID(),UUID.randomUUID().toString(),UUID.randomUUID(),Instant.now(),7);
            });
        assertThatThrownBy(()->owner.close(b,UUID.randomUUID(),7,"trace"))
            .isInstanceOf(org.springframework.transaction.TransactionTimedOutException.class);
        verify(gate,times(1)).requireClosureAccepted(anyString(),any(),any(),anyString(),anyString(),any(),anyLong(),anyString());
        absent(b);
        assertThat(stock()).isEqualTo(beforeStock);
        assertThat(observer.queryForObject("SELECT count(*) FROM inventory_order_guards WHERE order_id=?",Integer.class,order)).isZero();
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
