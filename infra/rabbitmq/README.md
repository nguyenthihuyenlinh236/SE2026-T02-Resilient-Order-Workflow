# RabbitMQ demo topology

Compose pins the official RabbitMQ management image to `4.4.1` and its multi-platform index digest. The topology sidecar uses a pinned Python image and the RabbitMQ management API; it has no third-party Python dependencies. Image references are recorded in `docker-compose.yml` and can be refreshed only with a separately reviewed update.

## Configuration and start

Copy `.env.example` to `.env`, then set unique passwords for the administrator, publisher, and consumer. Set `RABBITMQ_QUEUE_MAX_LENGTH_BYTES` to the capacity approved for the target environment. No capacity default is chosen here. Keep `.env` out of Git. `RABBITMQ_NODE_HOSTNAME` determines the RabbitMQ node name and its Mnesia data directory; keep it fixed after first start. Before upgrading an existing volume, inspect the current container hostname with `docker inspect (docker compose ps -aq rabbitmq) --format '{{.Config.Hostname}}'` and set that exact value in `RABBITMQ_NODE_HOSTNAME`. The sample value `rabbitmq` is for a fresh volume. `RABBITMQ_DEFAULT_USER` and `RABBITMQ_DEFAULT_PASS` only bootstrap a fresh broker data directory; configure the administrator values to match the existing broker credentials. Do not reset the volume to change the hostname or credentials.

For the local stack, also set `NOTIFICATION_DB_PASSWORD` and `NOTIFICATION_MIGRATION_PASSWORD` to separate values in `.env`. Start all four infrastructure services and wait for both provisioning checks:

```powershell
docker compose up -d --wait
docker compose ps
docker compose logs notification-db-bootstrap rabbitmq-topology
```

The helper provisions the following resources additively. It never deletes a queue, exchange, binding, user, or message.

| Resource | Contract |
|---|---|
| Exchange | `row.events.v1`, topic, durable, non-auto-delete, non-internal |
| Queue | `row.notification.order-events.v1`, durable quorum, non-exclusive, non-auto-delete |
| Bindings | Exactly `order.confirmed.v1`, `order.failed.v1`, `order.expired.v1` from the exchange to the queue |
| Queue arguments and policy | Queue arguments `x-queue-type=quorum`, `x-delivery-limit=-1`; exact queue policy sets environment-configured `max-length-bytes` and `overflow=reject-publish`; no TTL or DLX |
| Publisher principal | Write to `row.events.v1`; no queue read or configure permission |
| Consumer principal | Read `row.notification.order-events.v1`; no exchange write or configure permission |

Provisioning the same declarations is idempotent. Capacity is set with a named queue policy so an approved environment limit can be updated without redeclaring the durable queue. A conflicting immutable queue type/argument, missing resource, unexpected binding, overlapping capacity policy, or permission mismatch leaves readiness unhealthy. The helper does not delete an unexpected binding to force readiness green. The consumer identity stored in Inbox remains `notification.order-events.v1`; runtime ACK timing and prefetch remain the consumer implementation's responsibility (contract prefetch: 10).

### Backend connections

Wait for `rabbitmq-topology` to become healthy before connecting Order or a Notification consumer. For Order, set `RABBITMQ_USER` and `RABBITMQ_PASSWORD` in the application environment to the values supplied to Compose as `RABBITMQ_PUBLISHER_USERNAME` and `RABBITMQ_PUBLISHER_PASSWORD`. Use `RABBITMQ_HOST` and `RABBITMQ_PORT` for the AMQP endpoint and keep the default vhost `/`. From the host, use `localhost` and the published port. Inside Compose, use `rabbitmq:5672`. Notification gets its own consumer credential. Reserve the administrator credential for broker management and provisioning.

Inventory and Payment use HTTP for workflow operations and have no AMQP publisher or consumer. Set `MANAGEMENT_HEALTH_RABBIT_ENABLED=false` in those application environments, keeping their PostgreSQL checks enabled. See the [local run instructions](../../README.md#chạy-và-kiểm-tra) for the PowerShell commands. Delivery overlay wiring follows the same mapping in [Issue #69](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/69).

### Notification PostgreSQL provisioning

On a fresh volume, the PostgreSQL entrypoint runs `infra/postgres/init-databases.sql` for the three existing backend databases. Once PostgreSQL is healthy, `notification-db-bootstrap` runs `infra/postgres/bootstrap-notification.sh provision` over the Compose network to create or reconcile `notification_db` and its two login roles. On an existing initialized volume, keep the current Compose project and PostgreSQL administrator settings, add the Notification variables to `.env`, then run the same `docker compose up -d --wait`. The sidecar handles both cases without rerunning the entrypoint SQL or resetting the volume. Its health check verifies the provisioned roles and database access. Inspect `docker compose logs notification-db-bootstrap` if existing role ownership or membership blocks provisioning.

Use the [Issue #64 connection interface](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7440188649):

| Purpose | Connection and environment | Database grants |
|---|---|---|
| JDBC (both roles) | `jdbc:postgresql://${POSTGRES_HOST}:${POSTGRES_PORT}/notification_db` | Use `postgres:5432` from the Compose network |
| Runtime | `NOTIFICATION_DB_USER` (`notification_app`), `NOTIFICATION_DB_PASSWORD` | `CONNECT` |
| Flyway | `NOTIFICATION_MIGRATION_USER` (`notification_migrator`), `NOTIFICATION_MIGRATION_PASSWORD` | `CONNECT`, `CREATE` |

H04 provisions database and role access. H06 owns the Notification datasource, Flyway wiring, migrations, and schema/table/sequence grants. Keep the application credentials in the environment and preserve the existing PostgreSQL volume.

## Checks

Run the local unit tests for expected arguments, exact-binding readiness, least-privilege permissions, fail-closed mismatch handling, and additive repeat provisioning:

```powershell
docker compose run --rm --no-deps rabbitmq-topology python -m unittest discover -s /app/tests -v
```

For live broker checks, run the isolated-project script. It creates a unique Compose project and volume, provisions twice, routes a persistent marker with the least-privilege publisher, restarts RabbitMQ, confirms the marker survived, and verifies that readiness rejects an unexpected binding:

```powershell
./infra/rabbitmq/tests/live-smoke.ps1
```

Run the script from the repository root with a populated `.env`. It generates a GUID project name, selects loopback ports and checks for existing Compose-labeled resources before starting. The fault injection runs inside that project. The script saves Compose logs before cleanup on both success and failure. Set `ISSUE62_SMOKE_LOG_DIR` to retain them at a chosen path, or find the project log in `RUNNER_TEMP` or the system temporary directory.

The script calls `docker compose --project-name <generated-project> --env-file .env down --remove-orphans --volumes --timeout 30` for that smoke project. If cleanup fails, verify the resource's Compose project label and volume ownership before retrying. Never run volume cleanup or topology fault injection against the shared project or any real data volume. The PostgreSQL restart probe runs in its own per-run Compose project in the GitHub Actions infrastructure verification workflow.

## Delivery boundaries and operations

- RabbitMQ is a single-node demo broker, not HA. The fixed node name keeps the broker data directory associated with the named volume across container recreation. Loss of its only persistent volume can lose messages that have already been marked published but have not reached Notification storage.
- Back up the RabbitMQ named volume using the environment's approved volume backup process. Restore broker and Notification database state consistently; a broker-only restore may require replay/dedupe checks.
- No message TTL, queue expiry, DLX/DLQ, auto-delete, or drop-head policy is configured. The byte limit rejects new publications when full; Outbox must retain and retry rejected events (publisher work in Issue #63).
- Consumer manual ACK after Inbox and Task (or quarantine) commit, retry pausing on database outage, and `prefetch=10` are enforced by the consumer (Issue #64), not by this infrastructure checkpoint.
- MQ-02 (mandatory return/confirm), MQ-08 (database outage/redelivery), and the Outbox consequence of MQ-12 require the real #63/#64 implementations. They are not certified by topology readiness or the unit tests above.

## Traceability

| Requirement | Infrastructure mapping | Evidence boundary |
|---|---|---|
| FR-10, D-10, AC-08.2 | Persistent named volume; exact durable queue; separate topology readiness | Infrastructure only; Inbox/Task-before-ACK belongs to #64 |
| MQ-01 | `topology.py` exact exchange, quorum queue, and three routing keys | Live topology check required |
| MQ-02 | No wildcard/alternate binding; publisher has only exchange write access | Mandatory return and Outbox state require #63 |
| MQ-08 | `x-delivery-limit=-1`; no TTL/DLX/drop-head | DB outage, pause/backoff, and repeated restart require #64 |
| MQ-11 | Named volume retained across restart; persistent queue | Must be verified against a running broker |
| MQ-12 | Environment-approved byte limit and `reject-publish` overflow | Broker NACK plus retained Outbox event require #63 |

RabbitMQ pin source: [official image tags](https://hub.docker.com/_/rabbitmq/tags?name=4.4.1-management). The stable hostname requirement follows the [official image guidance](https://github.com/docker-library/docs/blob/master/rabbitmq/README.md). Queue behavior follows [RabbitMQ quorum queue documentation](https://www.rabbitmq.com/docs/quorum-queues); disabling the broker delivery limit is an explicit design tradeoff required by `docs/architecture/16-rabbitmq-design.md` and must be paired with consumer pause/backoff and monitoring.
