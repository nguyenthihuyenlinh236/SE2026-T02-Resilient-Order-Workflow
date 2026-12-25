-- Run via psql -X as a designated, individually authenticated administrator.
-- Supply action (grant/revoke/disable), principal, order_id (empty for disable)
-- and correlation via -v. Capture server audit logs and the COMMIT outcome.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog, public;
SELECT set_config('row_admin.action', :'action', true) AS action_value,
       set_config('row_admin.principal', :'principal', true) AS principal_value,
       set_config('row_admin.order_id', :'order_id', true) AS order_value,
       set_config('row_admin.correlation', :'correlation', true) AS correlation_value \gset
DO $$
DECLARE
    operation text := current_setting('row_admin.action');
    target text := current_setting('row_admin.principal');
    oid_text text := current_setting('row_admin.order_id');
    correlation text := current_setting('row_admin.correlation');
    identifier constant text := '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$';
    permission text := 'ORDER_READ:' || oid_text;
    assigned text[];
    account_status text;
BEGIN
    IF operation NOT IN ('grant','revoke','disable') OR target !~ identifier OR correlation !~ identifier
       OR (CASE WHEN operation='disable' THEN oid_text<>'' ELSE oid_text !~ identifier END) THEN
        RAISE EXCEPTION 'Invalid administration arguments';
    END IF;
    IF NOT pg_has_role(session_user, 'order_access_admin', 'MEMBER')
       OR (SELECT rolsuper FROM pg_roles WHERE rolname=session_user) THEN
        RAISE EXCEPTION 'Designated administrator required';
    END IF;
    SELECT roles,status INTO STRICT assigned,account_status FROM public.users
        WHERE principal_id=target FOR UPDATE;
    IF NOT coalesce('OPERATOR'=ANY(assigned),false) THEN
        RAISE EXCEPTION 'Operator identity required';
    END IF;
    IF operation='grant' THEN
        IF account_status<>'ACTIVE' OR array_ndims(assigned)<>1
           OR cardinality(assigned)<>(SELECT count(DISTINCT entry) FROM unnest(assigned) AS t(entry))
           OR EXISTS (SELECT FROM unnest(assigned) AS t(entry) WHERE entry<>'OPERATOR'
              AND (entry !~ '^ORDER_READ:[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
                   OR NOT EXISTS (SELECT FROM public.orders WHERE order_id=substr(entry,12)))) THEN
            RAISE EXCEPTION 'Invalid operator account';
        END IF;
        PERFORM 1 FROM public.orders WHERE order_id=oid_text FOR KEY SHARE;
        IF NOT FOUND THEN RAISE EXCEPTION 'Order not found'; END IF;
        IF NOT permission=ANY(assigned) THEN assigned := array_append(assigned,permission); END IF;
    ELSIF operation='revoke' THEN
        assigned := array_remove(assigned,permission);
    ELSE
        account_status := 'DISABLED';
    END IF;
    UPDATE public.users SET roles=assigned, status=account_status, updated_at=clock_timestamp()
        WHERE principal_id=target;
    RAISE LOG 'operator_access %', json_build_object('time',clock_timestamp(),'transaction',txid_current(),
        'admin',session_user,'role','order_access_admin','principal',target,'operation',operation,
        'orderId',nullif(oid_text,''),'correlationId',correlation,'outcome','applied_pending_commit');
END $$;
SELECT txid_current() AS audit_tx \gset
COMMIT;
\echo operator_access transaction=:audit_tx outcome=committed
