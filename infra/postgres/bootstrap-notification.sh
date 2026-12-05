#!/bin/sh
set -eu

mode=${1:-provision}

: "${PGHOST:?PGHOST must point to the Compose PostgreSQL service}"
: "${PGPORT:?PGPORT is required}"
: "${PGUSER:?PGUSER must be the PostgreSQL bootstrap administrator}"
: "${PGPASSWORD:?PGPASSWORD is required}"
: "${NOTIFICATION_DB_USER:?NOTIFICATION_DB_USER is required}"
: "${NOTIFICATION_DB_PASSWORD:?NOTIFICATION_DB_PASSWORD is required}"
: "${NOTIFICATION_MIGRATION_USER:?NOTIFICATION_MIGRATION_USER is required}"
: "${NOTIFICATION_MIGRATION_PASSWORD:?NOTIFICATION_MIGRATION_PASSWORD is required}"

if [ "$NOTIFICATION_DB_USER" != "notification_app" ] || [ "$NOTIFICATION_MIGRATION_USER" != "notification_migrator" ]; then
    echo "Notification role names must remain notification_app and notification_migrator." >&2
    exit 1
fi

if [ "$NOTIFICATION_DB_USER" = "$PGUSER" ] || [ "$NOTIFICATION_MIGRATION_USER" = "$PGUSER" ]; then
    echo "Notification roles must be distinct from the PostgreSQL bootstrap administrator." >&2
    exit 1
fi

psql_admin() {
    psql -X --no-psqlrc --set=ON_ERROR_STOP=1 --host="$PGHOST" --port="$PGPORT" --username="$PGUSER" "$@"
}

case "$mode" in
    provision)
        # Refuse to repurpose existing roles with unrelated memberships or database ownership.
        unsafe_existing_role=$(psql_admin --dbname=postgres --tuples-only --no-align <<'SQL'
SELECT count(*)
FROM pg_roles r
WHERE r.rolname IN ('notification_app', 'notification_migrator')
  AND (
      NOT r.rolcanlogin
      OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls
      OR EXISTS (SELECT 1 FROM pg_auth_members m WHERE m.member = r.oid OR m.roleid = r.oid)
      OR EXISTS (SELECT 1 FROM pg_database d WHERE d.datdba = r.oid)
  );
SQL
)
        if [ "$unsafe_existing_role" != "0" ]; then
            echo "An existing Notification role has privileged flags, memberships, or database ownership; manual review is required." >&2
            exit 1
        fi

        psql_admin --dbname=postgres \
            --set=notification_db_password="$NOTIFICATION_DB_PASSWORD" \
            --set=notification_migration_password="$NOTIFICATION_MIGRATION_PASSWORD" <<'SQL'
SELECT format(
    'CREATE ROLE notification_app WITH LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD %L',
    :'notification_db_password'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'notification_app')
\gexec

ALTER ROLE notification_app
    WITH LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'notification_db_password';

SELECT format(
    'CREATE ROLE notification_migrator WITH LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD %L',
    :'notification_migration_password'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'notification_migrator')
\gexec

ALTER ROLE notification_migrator
    WITH LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'notification_migration_password';

SELECT format('CREATE DATABASE notification_db')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'notification_db')
\gexec

REVOKE ALL PRIVILEGES ON DATABASE notification_db FROM PUBLIC;
REVOKE ALL PRIVILEGES ON DATABASE notification_db FROM notification_app;
REVOKE ALL PRIVILEGES ON DATABASE notification_db FROM notification_migrator;
GRANT CONNECT ON DATABASE notification_db TO notification_app;
GRANT CONNECT, CREATE ON DATABASE notification_db TO notification_migrator;
SQL
        ;;
    check)
        readiness=$(psql_admin --dbname=postgres --tuples-only --no-align <<'SQL'
SELECT CASE WHEN
    EXISTS (SELECT 1 FROM pg_database WHERE datname = 'notification_db')
    AND EXISTS (
        SELECT 1 FROM pg_roles r
        WHERE r.rolname = 'notification_app'
          AND r.rolcanlogin AND NOT r.rolinherit AND NOT r.rolsuper AND NOT r.rolcreatedb
          AND NOT r.rolcreaterole AND NOT r.rolreplication AND NOT r.rolbypassrls
    )
    AND EXISTS (
        SELECT 1 FROM pg_roles r
        WHERE r.rolname = 'notification_migrator'
          AND r.rolcanlogin AND NOT r.rolinherit AND NOT r.rolsuper AND NOT r.rolcreatedb
          AND NOT r.rolcreaterole AND NOT r.rolreplication AND NOT r.rolbypassrls
    )
    AND has_database_privilege('notification_app', 'notification_db', 'CONNECT')
    AND NOT has_database_privilege('notification_app', 'notification_db', 'CREATE')
    AND NOT has_database_privilege('notification_app', 'notification_db', 'TEMPORARY')
    AND has_database_privilege('notification_migrator', 'notification_db', 'CONNECT')
    AND has_database_privilege('notification_migrator', 'notification_db', 'CREATE')
    AND NOT has_database_privilege('notification_migrator', 'notification_db', 'TEMPORARY')
    AND NOT EXISTS (
        SELECT 1
        FROM pg_auth_members m
        JOIN pg_roles r ON r.oid IN (m.member, m.roleid)
        WHERE r.rolname IN ('notification_app', 'notification_migrator')
    )
    AND NOT EXISTS (
        SELECT 1
        FROM pg_database d
        CROSS JOIN LATERAL aclexplode(d.datacl) acl
        WHERE d.datname = 'notification_db'
          AND acl.grantee NOT IN (
              0,
              d.datdba,
              (SELECT oid FROM pg_roles WHERE rolname = 'notification_app'),
              (SELECT oid FROM pg_roles WHERE rolname = 'notification_migrator')
          )
    )
THEN 1 ELSE 0 END;
SQL
)
        if [ "$readiness" != "1" ]; then
            echo "Notification database and database-level role permissions are not ready." >&2
            exit 1
        fi
        PGPASSWORD="$NOTIFICATION_DB_PASSWORD" psql -X --no-psqlrc --set=ON_ERROR_STOP=1 \
            --host="$PGHOST" --port="$PGPORT" --username="$NOTIFICATION_DB_USER" \
            --dbname=notification_db --tuples-only --no-align -c 'SELECT 1' >/dev/null
        PGPASSWORD="$NOTIFICATION_MIGRATION_PASSWORD" psql -X --no-psqlrc --set=ON_ERROR_STOP=1 \
            --host="$PGHOST" --port="$PGPORT" --username="$NOTIFICATION_MIGRATION_USER" \
            --dbname=notification_db --tuples-only --no-align -c 'SELECT 1' >/dev/null
        ;;
    *)
        echo "usage: bootstrap-notification.sh [provision|check]" >&2
        exit 2
        ;;
esac
