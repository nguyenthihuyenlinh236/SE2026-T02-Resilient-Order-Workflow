# Giao diện Task #64 → #65 chờ xác nhận

DB15 §14.4 và MQ16 §§7–8 quy định các dữ liệu dưới đây. Linh đồng ý hướng schema tại [review PR #82](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/82#issuecomment-7467899677), với điều kiện thống nhất kiểu, nullability và transitions trước migration. Bảng là đề xuất vật lý để xác nhận, chưa phải schema triển khai. [DB15](../../architecture/15-database-design.md) · [MQ16](../../architecture/16-rabbitmq-design.md) · [Issue #65](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65)

| Field | PostgreSQL / null / default đề xuất | Ràng buộc và nguồn |
|---|---|---|
| `task_id` | uuid / NOT NULL / do caller cấp | PK, DB15 §14.4; kiểu chờ xác nhận |
| `inbox_id` | uuid / NOT NULL / không | FK nội bộ đến Inbox, RESTRICT; không unique một mình. DB15 §§7.3, 14.4 |
| `event_id` | varchar(128) / NOT NULL / không | MQ16 §8 yêu cầu identity; chốt lưu trực tiếp hay đọc qua Inbox |
| `notification_id` | text / NOT NULL / không | UNIQUE; `notification:{eventId}:{notificationType}:{channel}`. DB15 §14.4/MQ16 §7 |
| `notification_type`, `channel` | text / NOT NULL / không | UNIQUE cùng `inbox_id`. Giá trị kênh/loại và giới hạn chiều dài chờ xác nhận |
| `payload_snapshot` | jsonb / NOT NULL / không | MQ16 §8 yêu cầu snapshot; shape và nguồn dữ liệu chờ #65 |
| `status` | text / NOT NULL / không | Literal, CHECK và trạng thái khởi tạo chờ xác nhận |
| `attempt_count` | integer / NOT NULL / khởi tạo 0 từ repository | Không âm. Tăng trước gọi provider. MQ16 §8; baseline không quy định SQL default |
| `next_attempt_at`, `started_at`, `completed_at` | timestamptz / nullable / không | UTC. Xác nhận khi nào next_attempt_at bắt buộc và index scan |
| `claim_token`, `lease_until` | uuid, timestamptz / nullable / không | Thống nhất constraint ghép cặp/token fence với #65 |
| `provider_reference`, `last_error`, `result` | text, text, jsonb / nullable / không | Provider reference nếu có, lỗi đã redaction; result shape chờ xác nhận |
| `notification_attempts.task_id`, `sequence_no` | uuid, integer / NOT NULL / không | PK ghép đề xuất, FK RESTRICT và unique task/sequence theo DB15 §14.4 |
| `started_at`, `finished_at`, `outcome`, `redacted_error` trên attempt | timestamptz NOT NULL, timestamptz nullable, text nullable, text nullable / không | DB15 §14.4; outcome literals và representation của attempt dở dang cần xác nhận |
| Audit và retention | Dùng mốc Task/Attempt đã ghi, Inbox `retain_until NOT NULL` | Field audit bổ sung và clock Task riêng chưa được chốt; không đặt default thời lượng production |

Transitions đề xuất để #65 xác nhận: công việc chờ → claim → SENT khi provider xác nhận, hoặc chờ retry, kết quả chưa rõ cần query, hay cần can thiệp. Retry đi lại claim với cùng identity; token stale không ghi kết quả. Claim hết lease phải giữ lịch sử và đối soát trước khi suy tác dụng. Tên trạng thái, điều kiện chuyển và cách lưu outcome chưa được xác nhận; chưa áp CHECK hoặc tạo migration.

Guard #67 giữ Task/Attempt và identity/reference khi còn retry, recovery, điều tra hoặc replay/dedupe dependency. Fixture test dùng mốc khai báo rõ; duration, replay window và inline limit production vẫn TBD. [Handoff #67](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7477054393)
