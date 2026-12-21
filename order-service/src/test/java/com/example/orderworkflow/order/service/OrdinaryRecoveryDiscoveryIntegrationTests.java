package com.example.orderworkflow.order.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.SchedulerTestDatabase;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class OrdinaryRecoveryDiscoveryIntegrationTests {
    @ParameterizedTest
    @ValueSource(ints = {120, 6000})
    void boundedChunksOnMigratedSchemaRetainEveryKeyAndUseStableFence(int count) throws Exception {
        try (var database = new SchedulerTestDatabase()) {
            var jdbc = new JdbcTemplate(database.dataSource());
            seed(jdbc, count);
            jdbc.execute("ANALYZE");
            var discovery = new OrdinaryRecoveryDiscovery(jdbc);
            var fence = discovery.fence();
            assertThat(fence).isEqualTo(new UUID(0, count + 30000L));

            savePlan(jdbc, count, "fence", OrdinaryRecoveryDiscovery.FENCE);
            savePlan(jdbc, count, "first", OrdinaryRecoveryDiscovery.START, fence, 20);
            savePlan(jdbc, count, "middle", OrdinaryRecoveryDiscovery.RESUME, new UUID(0, 30000L + count / 2), fence, 20);
            savePlan(jdbc, count, "resume", OrdinaryRecoveryDiscovery.RESUME, new UUID(0, 30020), fence, 20);
            savePlan(jdbc, count, "end", OrdinaryRecoveryDiscovery.RESUME, fence, fence, 20);
            savePlan(jdbc, count, "wrap", OrdinaryRecoveryDiscovery.START, fence, 20);

            long start = System.nanoTime();
            UUID cursor = null;
            var keys = new ArrayList<UUID>();
            int chunks = 0;
            for (;;) {
                var chunk = discovery.chunk(cursor, fence, 20);
                chunks++;
                assertThat(chunk).hasSizeLessThanOrEqualTo(20);
                if (chunk.isEmpty()) break;
                for (var row : chunk) keys.add(row.stepId());
                cursor = chunk.get(chunk.size() - 1).stepId();
                if (cursor.equals(fence)) break;
            }
            System.out.printf("scheduler-sql cohort=%d chunks=%d rows=%d continuousSweepMs=%d%n",
                    count, chunks, keys.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            assertThat(keys).hasSize(count).doesNotHaveDuplicates().isSorted();
            assertThat(chunks).isEqualTo(count / 20);
            assertThat(discovery.chunk(fence, fence, 20)).isEmpty();
            assertThat(discovery.chunk(null, discovery.fence(), 20).get(0).stepId()).isEqualTo(keys.get(0));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_attempts", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Long.class)).isZero();
        }
    }

    private static void savePlan(JdbcTemplate jdbc, int count, String name, String statement, Object... params)
            throws Exception {
        var plan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + statement, String.class, params);
        Path dir = Path.of("target", "scheduler-plans");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(count + "-" + name + ".json"), plan);
        // Keep raw plans available in hosted logs even when the standard workflow retains no artifacts.
        System.out.printf("scheduler-explain cohort=%d page=%s %s%n", count, name, plan.replaceAll("\\s+", " "));
    }

    private static void seed(JdbcTemplate jdbc, int count) {
        jdbc.update("""
                INSERT INTO users(principal_id,status)
                SELECT 'sched-p-'||g,'LEGACY_PENDING' FROM generate_series(1,?) g
                """, count);
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                SELECT 'sched-o-'||g,'sched-p-'||g,'sched-p-'||g,'STORE',100,'VND','sched-r-'||g,'corr',
                    clock_timestamp(),clock_timestamp(),clock_timestamp()+interval '5 minutes','sched-p-'||g,
                    'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'test'
                FROM generate_series(1,?) g
                """, count);
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,forward_dispatch_open,
                    generation,claim_token,claimed_at,lease_until)
                SELECT lpad(to_hex(g),32,'0')::uuid,'sched-o-'||g,'RUNNING','SUCCESS','RESERVE',true,
                    1,gen_random_uuid(),clock_timestamp()-interval '10 seconds',
                    clock_timestamp()+CASE WHEN g%3=0 THEN interval '-1 second' ELSE interval '20 seconds' END
                FROM generate_series(1,?) g
                """, count);
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                    saga_payload,payload_hash,hash_schema_version,issued_generation)
                SELECT lpad(to_hex(g+10000),32,'0')::uuid,lpad(to_hex(g),32,'0')::uuid,'RESERVE',
                    lpad(to_hex(g+20000),32,'0')::uuid,'sched-k-'||g,'{}','{}',repeat('a',64),'canonical-v1',1
                FROM generate_series(1,?) g
                """, count);
        jdbc.update("""
                INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,
                    request_payload,payload_hash,saga_payload,intent_id,status,retry_revision,retry_generation,
                    retry_branch,retry_phase,retry_reason,retry_config,policy_version,next_query_at)
                SELECT lpad(to_hex(g+30000),32,'0')::uuid,i.saga_id,i.operation,i.command_id,'corr',
                    i.idempotency_key,i.request_payload,i.payload_hash,i.saga_payload,i.intent_id,'UNKNOWN',1,1,
                    'SUCCESS','QUERY_EFFECT','EFFECT_UNRESOLVED','{}','fixture',clock_timestamp()
                FROM generate_series(1,?) g JOIN saga_intents i ON i.idempotency_key='sched-k-'||g
                """, count);
    }
}
