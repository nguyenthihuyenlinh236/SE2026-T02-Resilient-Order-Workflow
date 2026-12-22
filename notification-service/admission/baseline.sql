-- Fingerprint sorted catalog rows on the pinned PG16 fixture. Exclude only
-- V006 itself: Flyway records it after this assertion, validates it on startup.
DO $audit$
DECLARE actual text;
BEGIN
    PERFORM set_config('search_path','pg_catalog, pg_temp',true);
    SELECT encode(sha256(convert_to(string_agg(data,chr(10) ORDER BY data COLLATE "C"),'UTF8')),'hex') INTO actual FROM (
 SELECT jsonb_build_array('role',rolname,rolsuper,rolinherit,rolcreaterole,rolcreatedb,rolcanlogin,
    rolreplication,rolbypassrls,rolconfig,rolconnlimit,rolvaliduntil)::text data
 FROM pg_roles WHERE rolname !~ '^pg_'
 UNION ALL SELECT 'membership' FROM pg_auth_members m
   WHERE pg_get_userbyid(m.member) LIKE 'notification%' OR pg_get_userbyid(m.roleid) LIKE 'notification%'
 UNION ALL SELECT 'default' FROM pg_default_acl
 UNION ALL SELECT 'guc' FROM pg_db_role_setting
 UNION ALL SELECT jsonb_build_array('db',datname,datdba::regrole,datacl::text)::text
    FROM pg_database WHERE datname=current_database()
 UNION ALL SELECT jsonb_build_array('schema',nspname,nspowner::regrole,nspacl::text)::text
    FROM pg_namespace WHERE nspname='notification'
 UNION ALL SELECT jsonb_build_array('function',p.oid::regprocedure,pg_get_functiondef(p.oid),
    proowner::regrole,proacl::text,proconfig,prosecdef,provolatile,proisstrict,proleakproof)::text
    FROM pg_proc p WHERE pronamespace='notification'::regnamespace
 UNION ALL SELECT jsonb_build_array('object',relname,relkind,relowner::regrole,relacl::text,
    relrowsecurity,relforcerowsecurity,relpersistence,relispartition)::text
    FROM pg_class WHERE relnamespace='notification'::regnamespace
 UNION ALL SELECT jsonb_build_array('column',c.relname,a.attname,a.attnum,a.attnotnull,a.attacl::text,
    format_type(a.atttypid,a.atttypmod),a.attgenerated,a.attidentity,a.attcollation::regcollation,
    pg_get_expr(d.adbin,d.adrelid))::text FROM pg_class c JOIN pg_attribute a ON a.attrelid=c.oid
    LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
    WHERE relnamespace='notification'::regnamespace AND a.attnum>0 AND relkind='r'
 UNION ALL SELECT jsonb_build_array('constraint',conname,conrelid::regclass,pg_get_constraintdef(oid),convalidated)::text
    FROM pg_constraint WHERE connamespace='notification'::regnamespace
 UNION ALL SELECT jsonb_build_array('trigger',tgrelid::regclass,tgname,tgenabled,pg_get_triggerdef(t.oid))::text
    FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
    WHERE relnamespace='notification'::regnamespace AND NOT tgisinternal
 UNION ALL SELECT jsonb_build_array('index',indexdef)::text FROM pg_indexes WHERE schemaname='notification'
 UNION ALL SELECT 'rule' FROM pg_rules WHERE schemaname='notification'
 UNION ALL SELECT 'policy' FROM pg_policies WHERE schemaname='notification'
 UNION ALL SELECT jsonb_build_array('history',version,script,checksum,success,installed_by)::text
    FROM notification.flyway_schema_history WHERE version IS DISTINCT FROM '006'
) entries;
    IF EXISTS (SELECT FROM notification.flyway_schema_history WHERE version='006')
       OR EXISTS (SELECT FROM notification.notification_quarantine
           WHERE raw_body_ref IS NOT NULL OR amqp_metadata ? 'oversized_fixture_v1') THEN
        RAISE EXCEPTION 'unverified namespace or partial installation';
    END IF;
    IF actual IS DISTINCT FROM 'bd5c2a923188f4437d51ef248d8cdccf04c63f5cfd8db30d9ee10a25900ee9d8' THEN
        RAISE EXCEPTION 'catalog mismatch %',actual;
    END IF;
END;
$audit$;
