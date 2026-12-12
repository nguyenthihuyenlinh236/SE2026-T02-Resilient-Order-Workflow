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
