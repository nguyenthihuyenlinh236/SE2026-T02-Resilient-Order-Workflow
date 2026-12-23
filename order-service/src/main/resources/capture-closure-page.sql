WITH page AS MATERIALIZED (
    SELECT * FROM saga_steps
    WHERE (?::uuid IS NULL OR step_id > ?::uuid) AND step_id <= ?::uuid
    ORDER BY step_id LIMIT 20
)
-- Shared discovery and locked snapshot
SELECT p.step_id, s.order_id, s.generation, p.intent_id, p.retry_revision,
       p.retry_generation, p.retry_branch, p.retry_waiter, p.retry_in_flight,
       p.saga_id, p.status, p.attempt_count, b.o_intent_id,
       jsonb_build_array(p.retry_revision,p.retry_generation,p.retry_branch,p.retry_waiter,
           p.retry_in_flight,p.retry_reason,p.retry_phase,p.next_attempt_at,p.next_query_at,
           p.command_id,p.payload_hash,p.idempotency_key,p.hash_schema_version,
           b.c_command_id,b.o_command_id,b.closure_request_hash,j.attempt_id,j.sequence_no,
           j.started_at,i.dispatch_generation)::text AS snapshot,
       CASE WHEN b.original_operation='CAPTURE' AND p.operation='CLOSURE'
                 AND p.retry_branch='SUCCESS' AND p.retry_revision>=1
                 AND b.saga_id=p.saga_id AND i.operation=p.operation AND i.saga_id=p.saga_id
                 AND p.command_id=i.command_id AND p.payload_hash=i.payload_hash
                 AND p.idempotency_key=i.idempotency_key AND p.request_payload=i.request_payload
                 AND i.hash_schema_version='canonical-v1' AND p.hash_schema_version=i.hash_schema_version
                 AND p.retry_generation<=s.generation
                 AND (p.retry_phase IS NOT NULL OR p.retry_in_flight IS NOT NULL
                      OR p.retry_waiter IS NOT NULL OR p.retry_reason='AWAIT_VERIFIED_EVIDENCE')
            THEN 'DRAIN'
            WHEN p.operation='CAPTURE' AND i.operation=p.operation AND i.saga_id=p.saga_id
                 AND o.status='PENDING' AND s.branch='SUCCESS' AND o.expire_at<=clock_timestamp()
                 AND a.status IN ('NOT_STARTED','UNKNOWN') AND a.intent_id=i.intent_id
                 AND a.attempt_id=i.payment_attempt_id AND i.status='DISPATCH_AUTHORIZED'
                 AND p.command_id=i.command_id AND a.command_id=i.command_id
                 AND p.idempotency_key=i.idempotency_key AND a.idempotency_key=i.idempotency_key
                 AND p.payload_hash=i.payload_hash AND a.payload_hash=i.payload_hash
                 AND p.hash_schema_version=i.hash_schema_version AND a.hash_schema_version=i.hash_schema_version
                 AND i.hash_schema_version='canonical-v1'
                 AND j.sequence_no=p.attempt_count AND j.started_at=i.dispatch_authorized_at
                 AND i.dispatch_generation<=s.generation
                 AND (j.slot_generation IS NULL OR j.slot_generation=i.dispatch_generation)
                 AND NOT EXISTS (SELECT FROM closure_dispatch_bindings x WHERE x.o_intent_id=i.intent_id)
            THEN 'ADMIT' END AS lane
FROM page p JOIN sagas s USING(saga_id) JOIN orders o ON o.order_id=s.order_id
LEFT JOIN saga_intents i ON i.intent_id=p.intent_id
LEFT JOIN payment_obligations d ON d.order_id=s.order_id
LEFT JOIN payment_attempts a ON a.obligation_id=d.obligation_id AND a.attempt_id=d.current_attempt_id
LEFT JOIN closure_dispatch_bindings b ON b.c_intent_id=p.intent_id
LEFT JOIN LATERAL (
    SELECT attempt_id,sequence_no,started_at,slot_generation FROM saga_attempts
    WHERE step_id=p.step_id AND kind='SEND' ORDER BY sequence_no DESC LIMIT 1
) j ON true
ORDER BY p.step_id
