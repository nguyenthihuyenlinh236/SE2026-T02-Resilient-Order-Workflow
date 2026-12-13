-- V003 can copy a V001 productId-based hash into a SKU-based snapshot.
-- Retain V007's version only when the immutable snapshot proves the later JSON formula.
WITH reserve_candidates AS (
    SELECT operation_id, order_id, payload_hash, response_payload AS snapshot
    FROM inventory_operations
    WHERE operation = 'RESERVE' AND hash_schema_version = 'legacy-reserve-v1'
),
verified_reserves AS (
    SELECT candidate.operation_id
    FROM reserve_candidates candidate
    CROSS JOIN LATERAL (
        SELECT string_agg(
            '{"sku":' || to_json(item.value ->> 'sku')::text
                || ',"quantity":' || (item.value ->> 'quantity') || '}',
            ',' ORDER BY item.position
        ) AS preimage_items,
        bool_and(
            jsonb_typeof(item.value -> 'sku') IS NOT DISTINCT FROM 'string'
            AND jsonb_typeof(item.value -> 'quantity') IS NOT DISTINCT FROM 'number'
        ) AS valid_items
        FROM jsonb_array_elements(
            CASE WHEN jsonb_typeof(candidate.snapshot -> 'items') = 'array'
                THEN candidate.snapshot -> 'items' ELSE '[]'::jsonb END
        ) WITH ORDINALITY AS item(value, position)
    ) items
    WHERE candidate.snapshot ->> 'orderId' = candidate.order_id
      AND jsonb_typeof(candidate.snapshot -> 'orderId') = 'string'
      AND jsonb_typeof(candidate.snapshot -> 'reservationId') = 'string'
      AND jsonb_typeof(candidate.snapshot -> 'storeId') = 'string'
      AND items.valid_items
      AND candidate.payload_hash = encode(sha256(convert_to(
          '["RESERVE",' || to_json(candidate.order_id)::text
          || ',' || to_json(candidate.snapshot ->> 'reservationId')::text
          || ',' || to_json(candidate.snapshot ->> 'storeId')::text
          || ',[' || items.preimage_items || ']]',
          'UTF8'
      )), 'hex')
)
UPDATE inventory_operations operation
SET hash_schema_version = NULL
FROM reserve_candidates candidate
WHERE operation.operation_id = candidate.operation_id
  AND NOT EXISTS (SELECT 1 FROM verified_reserves verified WHERE verified.operation_id = candidate.operation_id);
