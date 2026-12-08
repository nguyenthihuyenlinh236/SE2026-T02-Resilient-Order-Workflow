# #64 — Plan D1 và fixture trước review

## Preflight

| Mục | Kết quả |
|---|---|
| ISSUE / ASSIGNEE | #64 · `vuha410`; đã đối chiếu GitHub login, Git author và committer. |
| BASE SHA / G0 | Sau `git fetch origin --prune`, `origin/dev` ở `c30c02a148d1b8f5fcb8bc00c783d1b72a8462f1`. G0 ở `dbe5506535ade4896dc9dde512b3fb428879a74c`, với #41/#34/#42 trong lịch sử `dev`; #27/#73 và #63/#76 đã merge. |
| Working tree / writer | Checkout trước đó sạch, đang ở `docs/67-retention-replay-policy` (`df6f2ce`). Không tìm thấy branch/PR #64. Dùng worktree riêng từ `origin/dev`; không sửa worktree, branch hoặc PR của issue khác. |
| STATUS / WIP | #64 READY giới hạn; #62/PR #80 chỉ chờ review, #67/PR #81 còn IN-PROGRESS nên tính bảo thủ 1/2; #63 BLOCKED và #65 chưa được cấp READY. Chưa bắt đầu implementation #64. Nếu #62 tiếp tục sửa/test trong khi #67 còn hoạt động, #64 chờ slot. |
| DEPENDENCIES | Interface #62 đã thống nhất; PR #80 còn Draft. #63 repository đã merge, publisher runtime còn chờ. #65 chưa xác nhận Task schema. #67/PR #81 còn Draft, Q-04 và policy vẫn TBD. |
| ALLOWED CHECKPOINT | D1 giới hạn module/schema/repository/fixture và kiểm thử PostgreSQL, sau điểm dừng review. Plan và fixture thực hiện độc lập trước. |
| BLOCKERS | Chờ Linh review plan, xác nhận phối hợp thay đổi parent POM và thống nhất Task schema với #65. Xác minh lại WIP và writer trước khi bắt đầu implementation. |
| DECISION | **PARTIAL GO cho plan và fixture.** |

Nguồn: [AGENTS.md §§3, 4, 6, 6.1, 12, 13, 17](../../../AGENTS.md), [READY #64](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7459043013), [interface #62/#64](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7440188649).

## Plan cần review

- **Module.** Parent POM hiện có Order/Inventory/Payment, Spring Boot 3.5.7, Java 17. Sau khi phối hợp parent POM, đề xuất thêm `notification-service/pom.xml`, application skeleton, `application.yml`, Flyway migrations và repository/tests theo convention của các module. Testcontainers PostgreSQL theo hạ tầng test hiện có. Chỉ mở persistence primitives ở D1, chưa nối broker hoặc worker.
- **Datasource và grants.** Dùng `jdbc:postgresql://${POSTGRES_HOST}:${POSTGRES_PORT}/notification_db`. Spring datasource lấy `NOTIFICATION_DB_USER`/`NOTIFICATION_DB_PASSWORD` cho `notification_app`. Flyway lấy `NOTIFICATION_MIGRATION_USER`/`NOTIFICATION_MIGRATION_PASSWORD` cho `notification_migrator`. Kiểm runtime không có DDL hoặc quyền sửa Flyway history. Rà soát PUBLIC, default privileges, USAGE schema và quyền tối thiểu bảng/sequence; fixture tạo DB và role trong PostgreSQL test cô lập. Quyền cấp DB và bootstrap thuộc #62.
- **Inbox và transaction.** `inbox_messages` có PK UUID, unique `(consumer_name,event_id)`, event type/schema version, hai hash riêng, raw reference nếu áp dụng, received/processed/retain và disposition. Đề xuất atomic insert với conflict target đúng khóa Inbox, sau đó so cả hai hash với record đã commit trong transaction READ COMMITTED. Cùng hash trả duplicate, khác hash trả conflict và giữ bản đầu tiên. Chỉ insert Task khi Inbox mới, cùng local transaction. Test hai connection tranh chấp và lỗi Task làm rollback cả batch. `retain_until` theo DB15 §7.3 là bắt buộc; test truyền timestamp fixture, đường runtime chưa có policy/guard đứng ngoài D1.
- **Task để #65 xác nhận.** `notification_tasks` gồm task PK, Inbox FK, unique `(inbox_id,notification_type,channel)`, stable `notification:{eventId}:{notificationType}:{channel}` unique, event/payload snapshot, status, attempt_count, next_attempt_at, started_at, last_error, provider_reference, claim_token, lease_until, completed_at/result. Đề xuất `notification_attempts` theo DB15 §14.4 với unique task/sequence và mốc/kết quả/lỗi đã redaction. Nhờ #65 xác nhận field types/nullability, status literals/transitions, provider reference, counter và index scan; schema hỗ trợ 0..N theo đầu vào, không cố định số task.
- **Quarantine.** `notification_quarantine` append-only primitives, event ID nullable, original/observed hash, reason, metadata allowlist, audit và mốc retention do policy quyết định. Kiểm đúng một dạng lưu: bytes mã hóa hoặc durable reference, kèm checksum SHA-256 và raw byte size. Kiểm raw round-trip và constraint bằng PostgreSQL, giữ Inbox hợp lệ khi conflict. Cơ chế mã hóa/lưu object và giới hạn inline cần xác nhận trước khi nối production.
- **Migration và verification.** Migration baseline đầu tiên trong phạm vi module, các thay đổi sau dùng version mới. Chạy fresh, migrate lại/validate checksum, upgrade khi có schema trước đó, quyền hai role, unique, cùng hash/khác hash, 0/1/N, race, rollback và quarantine constraints. Chạy Maven regression toàn repo. Test database/roles cô lập, rollback deployment bằng dừng module hoặc quay về artifact tương thích, giữ dữ liệu và Flyway history.

Nguồn: [FR-10](../../requirements/02-functional-requirements.md), [BR-09](../../requirements/03-business-rules.md), [D-10/Q-04](../../requirements/06-design-decisions.md), [AC-08.3/08.4](../../architecture/12-acceptance-criteria.md), [API14 §§3.1.2, 8–9, 13.6](../../architecture/14-api-event-contract.md), [DB15 §§7.3, 14.4, 14.6](../../architecture/15-database-design.md), [MQ16 §§5–8, 12](../../architecture/16-rabbitmq-design.md), [Arch17](../../architecture/17-saga-persistence-and-recovery.md).

## Truy vết và evidence

| Yêu cầu | Boundary/constraint dự kiến | Test và trạng thái |
|---|---|---|
| FR-10, BR-09, D-10, ADR-SYNC-12; AC-08.3; MQ-05/06 | Inbox unique và transaction Inbox + toàn bộ Task | Fixture mới/duplicate, 0/1/N, rollback, tranh chấp PostgreSQL dự kiến. ACK/redelivery chờ broker. |
| AC-08.3; MQ-07/10 | Hai hash độc lập, conflict không overwrite, quarantine bytes/ref + checksum/size | Hai vector conflict đã có; PG constraint/persistence và lỗi storage trước ACK chưa chạy. |
| AC-08.4; MQ-08 | Task identity/claim/retry fields để #65 tiếp tục, lỗi intake chưa coi là commit | Schema và quyền DB dự kiến; recovery scan/worker, pause/backoff và broker runtime chờ checkpoint sau. |
| MQ-16; API14 §§8–9, 13.6 | Ba terminal type/status/routing và canonical hash, disposition explicit | Kiểm tĩnh fixture bằng Python. PostgreSQL roles/migration/cardinality và broker acceptance chưa chạy. |

## Fixture v1 cho #63

[Manifest](fixtures/manifest.json) ghi routing và thuộc tính AMQP bên ngoài envelope, cùng hash mong đợi. Ba file hợp lệ lấy envelope từ API14 §8.3 tại baseline; trường `commandId` được giữ nguyên. Case duplicate dùng lại body và chỉ đổi delivery metadata. Hai body conflict cùng eventId đổi lần lượt payload và chỉ correlation để phân biệt hai phép băm.

Với từng fixture, đối chiếu UUID, aggregateId = payload.orderId, aggregateVersion dương, schemaVersion = 1, producer = order-service, UTC và payload time = occurredAt. Ground truth payload hash từ API14 §8.3; tính lại SHA-256 trên JSON UTF-8 key sort, dấu phân cách gọn, không newline. Fixture chỉ có key ASCII và integer nên phép sort này tương đương quy tắc UTF-16 của API14 §3.1.2 trong tập dữ liệu này. Envelope hash dùng toàn body đã có payloadHash; metadata của manifest không thuộc preimage. Các nhãn expected trong manifest dùng cho kiểm thử, không bổ sung wire fields.

## Cập nhật preflight ngày 07/12/2026

`origin/dev` vẫn ở `c30c02a148d1b8f5fcb8bc00c783d1b72a8462f1`, đã xác minh G0 và #73/#76 trong lịch sử. Checkout #64 sạch tại `fa26f3b` và dùng worktree riêng. GitHub và Git identity là `vuha410`. Các PR đang mở #77/#70/#80/#81 không sửa parent POM, và worktree #67 đã dừng sau bàn giao. #62/#67 đang REVIEW, #65 chưa READY. #64 dùng 1/2 slot khi bắt đầu phần độc lập. **PARTIAL GO** cho module, Inbox và Quarantine; [interface Task](task-schema-interface.md) đang chờ #65 xác nhận. [Review plan](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/82#issuecomment-7467899677) · [Guard #67](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7477058734).

## Checkpoint độc lập trên nhánh #64

- Parent POM thêm `notification-service`; không đổi dependency của ba backend. Module chạy không web/AMQP, dùng datasource `notification_app`, Flyway `notification_migrator` và schema `notification`. V001 append-only cấp quyền SELECT/INSERT Inbox và INSERT Quarantine cho runtime. Không cấp quyền DDL, Flyway history, DELETE hoặc đọc dữ liệu cách ly cho runtime.
- FR-10/D-10, AC-08.3, MQ-05/06/07/16: `InboxRepository.insertOrClassify` yêu cầu transaction của caller, khóa unique consumer/event, phân biệt hai hash và giữ row gốc. Test PostgreSQL dùng sáu canonical cases, rollback Inbox và hai caller tranh chấp. Giao dịch Inbox + Task và crash/ACK/redelivery chờ checkpoint tương ứng.
- AC-08.3, MQ-07/08/10: `QuarantineRepository` lưu nguyên bytes đã mã hóa hoặc durable reference, fingerprint, byte size, lý do và metadata do caller redaction. Test PG kiểm round-trip, grants và constraint một dạng lưu. Test fixture dùng thời điểm `retain_until` tường minh. Đường intake, lỗi storage trước ACK và policy runtime chưa nghiệm thu.
- AC-08.4/MQ-16: [Task schema đang chờ xác nhận](task-schema-interface.md). Chưa có Task/Attempt migration, repository, test 0..N hoặc kiểm chứng rollback khi insert Task lỗi. Worker recovery, broker và HP2 nằm ngoài slice này.

V001 khởi tạo schema mới; kiểm fresh và Flyway validate/repeat. Upgrade từ schema Notification cũ chưa áp dụng vì baseline chưa có module/migration Notification. Quay về bản trước bằng cách dừng artifact mới và giữ DB/Flyway history; không sửa checksum hoặc xóa schema.

## Hoàn thiện D1 sau xác nhận Task ngày 07/12/2026

Preflight cập nhật: HEAD đã review `b4ccc7fc4458ad455760b8947dae9efd11fa4b01`, branch ahead 3/behind 19 trước khi merge additive `origin/dev` tại `6a9ab8175393b8cebec2815a049d7c7ee795d932`. G0, #73/#76 và #80/#81 đều nằm trong baseline. Không có writer cạnh tranh ở parent POM hoặc module; working tree sạch trước merge. #62/#67 đang BLOCKED sau bàn giao checkpoint, #65 chưa READY; #64 dùng 1/2 slot khi bắt đầu. **GO cho phần D1 còn lại** theo [review PR #82](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/82#issuecomment-7478167811) và [quyết định interface #65](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7478166477).

| Trace | File/guard và kiểm chứng PostgreSQL |
|---|---|
| FR-10, D-10, AC-08.3, MQ-05/06/16 | `NotificationIntakeService` ghi Inbox và 0..N Task cùng transaction READ COMMITTED qua `TaskRepository`. Test cardinality, stable identity, lỗi ở insert thứ hai và hai transaction đồng thời. Broker ACK/redelivery còn PENDING. |
| AC-08.3, MQ-07/10 | Sáu fixture canonical được giữ nguyên. Test hai hash, duplicate và hai conflict giữ nguyên Inbox/Task. Conflict trả classification để intake runtime ghi quarantine; restore/giải mã sau restart, checksum/size và raw end-to-end còn PENDING. |
| AC-08.4, MQ-08/16 | V002 tạo Task/Attempt, RESTRICT FK, unique, lifecycle CHECK và scan indexes. Test fresh với hai role, lịch sử Flyway, upgrade từ V001 có Inbox/Quarantine và checksum trước/sau. Worker recovery, DB outage/pause và kết nối broker còn PENDING. |

Chạy `mvn -B clean verify` trên Actions với Java 17, Testcontainers PostgreSQL 16 và timestamps fixture tường minh. V001 và fixture giữ nguyên. [Giao diện #65](task-schema-interface.md) ghi schema và các transition cho worker sau; #63 có thể dùng [canonical fixture v1](fixtures/manifest.json) và persistence boundary D1. Runtime restore/decryption, replay, cleanup và nghiệm thu MQ/HP2 thuộc checkpoint khác. Nếu cần quay về artifact trước, giữ V002, dữ liệu và Flyway history; không downgrade migration.
