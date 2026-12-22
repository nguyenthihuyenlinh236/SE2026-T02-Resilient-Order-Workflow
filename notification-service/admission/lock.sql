BEGIN;
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='15s';
SET LOCAL idle_in_transaction_session_timeout='20s';
SET LOCAL search_path=pg_catalog, pg_temp;
SELECT pg_advisory_xact_lock(64006);
LOCK TABLE notification.notification_quarantine, notification.flyway_schema_history IN ACCESS EXCLUSIVE MODE;
DO $isolation$
BEGIN
    IF current_database() <> 'notification_db' OR current_user <> 'postgres'
       OR current_setting('cluster_name') !~ '^h06_[0-9a-f]{24}$'
       OR current_setting('listen_addresses') <> '127.0.0.1'
       OR EXISTS (SELECT FROM pg_stat_activity WHERE backend_type='client backend' AND pid<>pg_backend_pid())
       OR EXISTS (SELECT FROM pg_prepared_xacts) THEN
        RAISE EXCEPTION 'writer isolation not established';
    END IF;
    IF to_regclass('notification.quarantine_admission') IS NOT NULL THEN
        LOCK TABLE notification.quarantine_admission IN ACCESS EXCLUSIVE MODE;
    END IF;
END;
$isolation$;
