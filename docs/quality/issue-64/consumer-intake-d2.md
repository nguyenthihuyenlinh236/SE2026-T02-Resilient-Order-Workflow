# #64 D2 — Notification Consumer intake

Baseline `c828a175df9c7ab6d2f9c5476e21239147b70c0c`. G0 và #80/#81/#82/#83 đã tích hợp. #63 đã dừng writer. [READY — PARTIAL GO](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7518865656) · [Plan](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7519566695) · [Recovery plan PASS](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7519668414)

| Yêu cầu | Guard và kiểm thử |
|---|---|
| API14 §§3.1.2, 8–9/13.6, MQ-07/10/16 | `NotificationEventValidatorTests` kiểm tra envelope/schema/routing/properties và hai canonical hash. Delivery metadata bị loại khỏi dedupe hash. Bao phủ UTF-8 lỗi, duplicate keys, surrogate lẻ, payload hash và routing mismatch, unsupported version. |
| AC-08.3, MQ-04/05/06/16 | `NotificationBrokerIntakeTests` dùng PostgreSQL 16 và RabbitMQ quorum thật, dùng role consumer/publisher riêng. Ba terminal fixtures, duplicate, conflict unacked/redelivered và hai kết nối riêng cùng claim một identity. ACK đơn trên chính channel sau commit Inbox + Task hoặc duplicate. |
| MQ-07/08/10 | Runtime giữ raw bytes nguyên vẹn, AES-256-GCM với key ID, nonce và tag, cùng SHA-256, độ dài và metadata đã lọc. Test consumer ghi Quarantine và phục hồi bằng cipher mới với cùng key ngoài DB. Test riêng phủ thiếu/sai key, tamper, checksum và độ dài sai. |
| MQ-08, failure windows | PostgreSQL/RabbitMQ thật với lỗi ghi được tiêm qua quyền INSERT, lỗi trong transaction, và ACK IOException được tiêm vào channel adapter. Khi ghi thất bại, broker đưa delivery về queue. Khi commit đã xong và ACK mất, retry đi qua dedupe. |
| Oversize | Test broker giữ delivery nguyên byte và redeliver sau khi worker dừng. Consumer ngừng nhận thêm cho tới khi operator xử lý điều kiện storage và khởi động lại. |

## Cấu hình demo/test

Chỉ profile Spring `demo` hoặc `test` mới có thể bật intake bằng `NOTIFICATION_CONSUMER_ENABLED=true`. Cung cấp `NOTIFICATION_CONSUMER_PASSWORD` của user RabbitMQ `notification.order-events.v1`; `NOTIFICATION_CONSUMER_HOST` và `NOTIFICATION_CONSUMER_PORT` mặc định là localhost và 5672. `NOTIFICATION_CONSUMER_PREFETCH` mặc định 10. Cung cấp `NOTIFICATION_CONSUMER_RETENTION`, `NOTIFICATION_CONSUMER_INLINE_LIMIT` (byte), `NOTIFICATION_CONSUMER_KEY_ID` và `NOTIFICATION_CONSUMER_KEY_FILE` (đường dẫn file bí mật chứa 32 byte Base64). Có thể chọn `internal` và/hoặc `mock` qua `NOTIFICATION_CONSUMER_CHANNELS`; danh sách rỗng ghi Inbox mà không tạo Task.

Runtime có INSERT-only trên Quarantine. Kiểm thử đọc ciphertext bằng quyền DB riêng của Testcontainers, dùng key ID và key ngoài DB để xác minh checksum, độ dài và từng byte. Quy trình vận hành cần danh tính đọc riêng được cấp quyền, bản ghi audit cho người thực hiện và lý do, rồi ủy quyền truy cập key tương ứng trước khi phục hồi. Production policy, cấp quyền/audit restore vận hành, key rotation và storage durable cho raw oversized còn chờ quyết định.

Các ca fixture broker và ca tiêm lỗi ACK kiểm bề mặt Notification. Cleanup, replay, Worker #65 và HP2 ngoài phạm vi bàn giao.

## Phản hồi F01–F04

Baseline cập nhật `373dfb05f2f8b5327ef80223b525966d95de378d`. Review trên `9f11dc596e1daf648a4c2218396f4719c849f140`. [Review F01–F04](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/86#issuecomment-7520061665)

| Finding | Assertion |
|---|---|
| F01 · API14 §3.1.1 | `tracingIdsKeepTheirValueAndEnforceTheContractBoundary` đối chiếu canonical hash với giá trị gốc ở ngưỡng 128, gồm dấu cách giữ nguyên. Kiểm tra 129, blank, sai kiểu, missing, explicit null cho commandId và null không hợp lệ cho correlationId. |
| F02 · DB15 §14.4, MQ-07 | `springRuntimeQuarantinesBothConflictsBeforeAck` dùng hai biến thể conflict qua runtime Spring. PostgreSQL lock giữ Quarantine chưa commit trong khi RabbitMQ báo delivery unacked. Sau commit, ACK counter tăng một. Lưu hai payload hash vào cột sẵn có, hai envelope hash riêng trong metadata JSONB, giữ identity đã xác minh và lọc correlation ID. Đọc bằng quyền DB kiểm thử và kiểm ciphertext giải mã đúng raw, Inbox/Task gốc bất biến. |
| F03 · Runtime wiring | Mở context ứng dụng với profile test/demo, RabbitMQ/PostgreSQL thật, tài khoản consumer riêng, prefetch và policy fixture, key file ngoài DB. `rejectsInvalidConfigurationAndKeepsProductionDisabled` phủ thiếu cấu hình, thiếu key-file, file key sai định dạng và production tắt dù bật cờ. `QuarantineCipherTests` phủ lỗi key sai khi restore. |
| F04 · MQ-08 | `springRuntimeRecoversAfterDatabaseConnectionsAreTerminated` chấm dứt PostgreSQL sessions thật và tạm chặn đăng nhập lại của role trong DB test độc lập. Kiểm prefetch=1, kết nối mới bị từ chối, channel nhả hai delivery về queue, hai vòng delivery/retry trên broker và log backoff tăng 1s → 2s, ACK counter giữ nguyên và Inbox trống khi DB không truy cập được. Sau LOGIN lại, runtime ghi một Inbox/Task mỗi event và ACK cả hai. Ca REVOKE INSERT vẫn là regression riêng. |
| F04 · MQ-04 | `orderPublisherReplaysSameWireEventAfterCrashBeforeMark` chạy Order boot JAR từ Maven reactor và Notification Spring context trên cùng broker thật, hai database riêng. Trigger chỉ trong DB test ngăn mark PUBLISHED; sau ACK Notification, dừng process Order, bỏ trigger và đưa lease test đến hạn trước khi khởi động lại. Queue quan sát riêng so sánh raw/envelope/ID/hash hai lần phát; runtime Notification ACK, một Inbox/Task, Order terminal giữ nguyên. Chỉ thay test thuộc Notification. [Trao đổi vị trí harness](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/86#issuecomment-7545694873). |

### Đối chiếu DoD #62/#63

- #62 có provision idempotent, fail readiness khi cấu hình/topology sai, pinned version, credentials và bằng chứng restart/persist volume từ PR #80. MQ-02/MQ-12 có test mandatory return và queue capacity trong suite Order. PR này dùng topology/permissions từ #80 với môi trường test thật dùng provisioner và credentials riêng, oversize fail-closed và kết nối DB bị cắt/khôi phục. Ca DB ở đây kiểm outage của runtime role trong PostgreSQL đang chạy. Chưa kiểm outage kéo dài qua nhiều lần restart process; bằng chứng xuyên Order → Notification nằm trong test MQ-04.
- #63 có Publisher runtime, exact routing, confirm/return/nack/timeout, metrics/cảnh báo retry, retry bền vững, stale lease fencing và broker restart trong suite Order. Terminal + Outbox atomic thuộc baseline Order; PR này dùng lại các guard đó. Consumer đã kiểm dedupe khi redelivery và giữ Inbox/Task gốc. Test MQ-04 nối hai runtime trên cùng broker và đối chiếu event ID/envelope/hash cùng terminal Order sau duplicate; crash process thật kết hợp trigger và lease được tiêm trong DB test.
- Kết quả hiện tại đủ để review các bằng chứng độc lập. Quyết định nghiệm thu, merge và đóng issue thuộc quy trình nhóm.
