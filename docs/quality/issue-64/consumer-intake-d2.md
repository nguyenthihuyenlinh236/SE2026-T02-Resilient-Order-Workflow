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

Test fixture broker không chạy Order Publisher runtime, không kiểm tra terminal state trong Order DB và không chứng minh MQ-04 end-to-end. Kiểm thử lỗi SQL không mô phỏng PostgreSQL bị tắt, và test mất ACK không kill process. Cleanup, replay, Worker #65 và HP2 ngoài phạm vi bàn giao.
