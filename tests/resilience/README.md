# Checkpoint kiểm thử resilience #33

Chạy từ thư mục gốc repository với Python 3.11 trở lên.

```sh
python3 tests/resilience/matrix.py
python3 -m unittest discover -s tests/resilience -v
python3 tests/resilience/scenarios.py plan race --seed 33 --iterations 1000
python3 tests/resilience/scenarios.py plan replay --seed 33 --executions 10
python3 tests/resilience/scenarios.py run crash
```

`plan` in kế hoạch với trạng thái NOT_RUN. `run` trả BLOCKED và exit 2 khi chưa có adapter runtime được duyệt. Kế hoạch race tạo 1.000 định danh fixture, không gửi Create. Khi có adapter, ghi ID thật trả về từ Create, từ chối ID trùng trong lượt chạy và dùng DB decision timestamp để phân loại trước/bằng/sau TTL. Đồng bộ hai contender với điểm chặn ở transaction. Trường hợp lock-wait phải ghi thời điểm trước lock và thời điểm quyết định sau lock. Replay dùng cùng business key/hash cho ít nhất 10 lần gọi cùng operation và thêm một ca đổi hash để kiểm tra conflict. Giữ generation/lease khỏi business identity.

## Smoke trên tài nguyên test

Dùng daemon Docker local qua Unix socket, có sẵn các image trong lệnh dưới. Xem phiên bản bằng `python3 --version`, `docker version`, `java -version` và `mvn -v`. Nếu dùng JDK bên ngoài, kiểm tra cả `javac -version`. Repository hiện không có Maven wrapper.

```sh
docker pull postgres:16
docker pull rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173
mkdir -p work/issue33-evidence
python3 tests/resilience/harness.py --output work/issue33-evidence --seed 33
mvn -B clean verify
python3 tests/resilience/harness.py --output work/issue33-evidence --seed 33 --services
```

Dùng `--queue-capacity BYTES` khi cần kiểm tra topology và có giới hạn dành riêng cho môi trường test. Harness gọi `infra/rabbitmq/topology.py` với broker thuộc lượt chạy. Không nạp `.env` hoặc nhận URL/credential từ người gọi. Docker gán cổng loopback động. Mỗi lượt dùng network, container, credential và dữ liệu riêng. PostgreSQL bootstrap dành cho DB mới. Khi dừng, harness kiểm tra ID bất biến và nhãn lượt chạy trước khi xóa container, volume anonymous gắn vào container và network mà nó đã tạo. Nếu bị SIGKILL, đối chiếu ID và nhãn trong daemon local trước khi dọn thủ công. Tránh prune hoặc xóa theo tên gần đúng.

`--services` khởi động bốn JAR từ `target` với cấu hình mặc định trên classpath, đọc health loopback hoặc xác nhận Notification đã khởi động và migrate Inbox. Tự build JAR từ đúng SHA trước khi chạy. Các fixture DB là dữ liệu tổng hợp dành cho snapshot test. Application log chỉ lưu các mốc khởi động/ready/lỗi cố định, không lưu raw message, header, credential hay payload. Manifest ghi SHA/tree, checksum JAR khi chạy service, seed, cấu hình, môi trường, command, assertion và timeline. Kết quả smoke thuộc scope `harness-smoke`. Không đưa file này vào ma trận chấp nhận với scope `cross-service-runtime`.

## Đối chiếu regression hiện có

| Phạm vi | Suite tái sử dụng | Phần cần ghép khi đủ dependency |
|---|---|---|
| AC-01.*, AC-12.1 | Order `OrderIntegrationTests`, `OrderAuthIntegrationTests`, `OrderCanonicalContractTests` | Public Create với session/CSRF, consent, ownership/replay và guard thật |
| AC-03.2, AC-06.*, AC-09.*, AC-13.* | Order `OrderStateMachineIntegrationTests`, `OrderGateAuthorityIntegrationTests`, `OrderMigrationIntegrationTests` | Decision clock sau lock, crash/restart, stale worker và full Closure |
| AC-02.*, AC-10.1, AC-13.1/3/4/5 | Inventory `InventoryReserveIntegrationTests`, `InventoryLifecycleIntegrationTests`, `InventoryRollbackTests`, `OrderGateClientTests` | Journal/snapshot hai thứ tự lock, replay, rollback và tác dụng cross-service |
| AC-05.*, AC-07.*, AC-10.2, AC-13.2/3 | Payment `PaymentCaptureIntegrationTests`, `ForwardCaptureHttpsIT`, `PaymentOrderGateClientTests` | Capture UNKNOWN/IN_PROGRESS, late Capture, Refund và one debit/credit |
| AC-08.*, MQ-01–16 | `RabbitOutboxIntegrationTests`, `NotificationBrokerIntakeTests`, `NotificationPersistenceTests`, `WorkerPostgresTests`, `infra/rabbitmq/tests/test_topology.py` | Chuỗi terminal thật tới Task, confirm/return, ACK, restart và replay theo retention |
| AC-11.*, NFR-03/04/08/09a/13 | Profile/test fixture và các suite ở trên | Ghép hook #58 ở đúng transaction boundary, log có correlation, chiến dịch race/replay và số đo recovery |

Regression trên Testcontainers có PostgreSQL/RabbitMQ hoặc Gate fixture theo từng suite. `NotificationBrokerIntakeTests` có ca mất ACK, replay Publisher sau crash trước mark và replay trong cửa sổ retention. Payment có fixture Gate HTTPS cho timeout/denial/lost response. Đây là điểm tái sử dụng kiểm thử component. Hook dùng chung #58 cần bàn giao cùng commit, hướng dẫn điều khiển, điểm before/after commit và cách tắt mặc định; harness hiện chưa tự gắn hook vào runtime. Baseline lịch sử `5970ceb9fd1cbd728a87920b5d3645a0e6a11696` có [Maven CI #103](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/actions/runs/48741108521/job/149833307050), giữ phạm vi regression tại SHA đó.

## Tích hợp sau khi có checkpoint runtime

- Order #45/#50/#51 và #26/#32 bàn giao SHA đã tích hợp, API/runtime thật, Attempt/TTL/recovery, log timestamp và correlation. Dùng kịch bản `order`, `ttl`, `race`, `crash`, đối soát Order/Saga/Attempt/Intent theo cùng correlation và identity từ response hoặc journal.
- Inventory/Payment #57/#58 bàn giao invariant/race report và hook cho Reserve/Cancel, Commit/Release/Undo, Capture và Refund. Lấy snapshot từng owner DB trước và sau, ghép ngoài ứng dụng, xác minh lost response bằng journal và chứng cứ có thẩm quyền. Kiểm tra stale worker không có quyền dùng evidence để thực thi.
- Messaging #63/#64/#65/#32 bàn giao broker-to-task HP2, commit/ACK hooks, provider test và retention #67. Đối chiếu event ID/hash xuyên Outbox, Inbox và Task, kể cả sau restart. Chốt observation window và các giá trị Q-04/Q-05/Q-06/Q-13 theo quyết định phê duyệt trước khi kết luận no-orphan/no-loss.
- Ghi từng mã AC/MQ với command thực thi, SHA, seed/config, kết quả quan sát và đường dẫn manifest có assertion tương ứng. Chỉ nâng PASS sau khi có bằng chứng thực thi phù hợp. Validator chỉ chấp nhận argv thực thi được đăng ký cho đúng mã yêu cầu trong `matrix.py`. Checkpoint hiện chưa đăng ký lệnh runtime nào. Bàn giao defect có bước tái hiện, expected/actual, severity và owner cho #52/#66. Chiến dịch 1.000 Order thật và late payment runtime cần cấp quyền riêng.

## O08 · bàn giao và đối chiếu evidence

Hà (`vuha410`) chủ trì #33. Linh vẫn sở hữu nghiệp vụ Order/Saga
(#45/#49/#50/#51). Lan Anh cung cấp evidence Inventory/Payment (#54/#56/#57/#58).
Checkpoint này chuẩn bị test và tổng hợp evidence theo handoff 7707461279.

| Thành phần | Tái sử dụng / evidence | Checkpoint này | Phần còn thiếu |
|---|---|---|---|
| O08 LocalRun, fixture_id, lifecycle | Local socket, pull-never, DB/broker cô lập, readiness và cleanup theo ID/label | Giữ nguyên helper và regression | Runtime adapter được duyệt cho từng fault |
| H08 #121 | Seed, TLS/session/CSRF, HTTPS Create/replay/conflict và read-only snapshots | Tham chiếu lượt cũ và ba lần thử ENOSPC theo đúng SHA | #119 owner polling, HP1/HP2 |
| Matrix | 46 AC và 16 MQ từ tài liệu 12/16, validation execution và allowlist | Giữ nguyên cả 62 dòng BLOCKED; registry riêng | Execution manifest với lệnh đã duyệt và evidence thật |
| Owner regressions | #113/#117/#118 Capture/Refund/fault fixtures, #124 Order authority, #63–65 MQ | Ghi provenance scope/SHA và giới hạn | #125 Payment authority, approved end-to-end adapter |
| Race và recovery | Seed và plans O08, logs/snapshots từng owner | Assertion offline và phân lớp DB timing, crash cuts và replay | 1.000 Order runtime, đủ replay, recovery/observation window |

`evidence-registry.json` trỏ tới ID của matrix. PASS hoặc FAIL trong registry
chỉ áp dụng cho lượt và scope đã ghi, không nhập vào runtime matrix. Scope
`fixture` dùng fault injection của component. `scoped-http` là HTTPS Create
riêng, GET 403 không chứng minh owner authorization. `environment` ghi
BLOCKED. Provenance `independent-log` là log CI đã đọc,
`accepted-handoff` là đánh giá của leader, `reported` là kết quả tác giả báo,
`direct-artifact` là báo cáo gốc đã đối chiếu. Các trường checkout ngắn
chỉ dùng khi nguồn chưa có full SHA. Không nhập log riêng tư hoặc fixture
thành bằng chứng full HP.

### Chạy offline

```sh
python3 -B tests/resilience/matrix.py
python3 -B tests/resilience/registry.py
python3 -B -m unittest discover -s tests/resilience -v
python3 -B -m unittest discover -s tests/happy-path -v
python3 -B tests/resilience/scenarios.py plan race --seed 33 --iterations 1000
python3 -B tests/resilience/scenarios.py plan replay --seed 33 --executions 10
python3 -B tests/resilience/scenarios.py plan crash --seed 33
python3 -B tests/resilience/scenarios.py run crash
python3 -B tests/happy-path/run.py plan --seed 32
```

`plan` exit 0, `NOT_RUN`. `run crash` exit 2, `BLOCKED`. Plan race tạo
1.000 fixture ID, không tạo Order. Runtime phải dùng Order ID mới từ Create,
ghi DB time trước/sau lock và tại quyết định, đồng bộ hai contender và so
terminal với Outbox. Plan replay có 11 operation, tối thiểu 10 lượt mỗi
operation. Cùng key/hash giữ snapshot và effect; khác hash xung đột hoặc
quarantine theo loại operation. Các plan reserve/capture/failure/ttl/refund
hiển thị 13 fault definitions cùng requirement, boundary, blocker và
assertion chuẩn bị. Plan crash tách before/after cho chín boundary, gồm
broker delivery, ACK và Task.

Theo [CR-AC11.6](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7957094755),
NFR-04 phân biệt ba tiêu chí đo recovery.

- Công việc đủ điều kiện không bị lease của worker khác chặn phải có
  hành động xử lý bền vững đã commit trong ≤30s từ restart.
- Khi crash giữ claim, đo ≤30s từ mốc muộn hơn giữa restart và
  persisted lease expiry đến hành động xử lý bền vững đã commit.
- Đồng thời giữ mục tiêu demo takeover ≤45s từ restart.

Báo riêng restart-to-action, lease wait và expiry-to-action.
Readiness chậm không đặt lại đồng hồ. Claim hoặc log đơn lẻ không
chứng minh hoàn tất. Giữ fencing, chống lặp effect, alert và redaction.
Fixture chỉ mô tả kế hoạch đo. Kết quả lịch sử giữ nguyên theo
baseline và phạm vi evidence của từng lượt.

`plan race|replay|invariants --fixture PATH` chỉ đối chiếu normalized
synthetic observations bằng `observations.py`. CLI giữ `executed=false` và
`NOT_RUN`, kể cả khi assertion offline PASS. Unit tests minh họa shape
input. Snapshot mỗi owner được đọc độc lập trong runtime đã duyệt. Không
tuyên bố no-orphan/no-loss khi chưa có window được phê duyệt.

### Triage và bàn giao

Defect report ghi ID, requirement, severity, owner, command, seed/config,
SHA, expected/actual, evidence, dependency, fix PR, retest SHA/status.
Phân loại lỗi nghiệp vụ tái hiện, lỗi harness, blocker môi trường và thiếu
dependency. Bàn giao registry/CI và phạm vi assertion cho #52/#66; chỉ
tham chiếu evidence thật. #119/#125 còn mở tại preflight, HP1/HP2 BLOCKED,
CP4-B FROZEN, F02 và observation policy chưa mở.
