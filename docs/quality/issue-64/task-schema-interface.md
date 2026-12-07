# Giao diện Task/Attempt #64 → #65

[Quyết định #65 ngày 07/12/2026](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7478166477) thống nhất UUID, identity, JSONB, lịch và claim/lease, đọc event ID qua Inbox và năm trạng thái dưới đây. [DB15 §§7.3, 10, 14.4, 14.6](../../architecture/15-database-design.md), [MQ16 §§7–8](../../architecture/16-rabbitmq-design.md), [API14 §§8–9](../../architecture/14-api-event-contract.md) và [AC-08.3/08.4](../../architecture/12-acceptance-criteria.md) quy định cùng transaction, cardinality, stable identity, recovery và retry. Các kiểu, nullability và SQL constraint chi tiết là thiết kế vật lý V002 trong phạm vi review.

| Bảng / field | Kiểu và nullability | Constraint / ý nghĩa |
|---|---|---|
| Task `task_id`, `inbox_id` | UUID NOT NULL | PK; Inbox FK RESTRICT; đọc `event_id` qua Inbox, không có cột event ID lặp |
| `notification_id`, `notification_type`, `channel` | text NOT NULL | UNIQUE stable `notification:{eventId}:{notificationType}:{channel}`, UNIQUE Inbox/type/channel; type key theo cấu hình nội bộ, không rỗng hoặc chứa dấu phân cách; channel `internal`/`mock` |
| `payload_snapshot`, `result` | JSONB object NOT NULL / JSONB object nullable | Snapshot theo Task đã validate; result chỉ có khi có dữ liệu kết quả. Không ghi kết quả giả cho timeout |
| `status`, `attempt_count` | text NOT NULL, integer NOT NULL | PENDING/SENDING/UNKNOWN/SENT/FAILED. Repository khởi tạo PENDING, count 0; CHECK count không âm |
| `next_attempt_at`, `started_at`, `completed_at` | timestamptz nullable | Lịch bắt buộc ở PENDING/UNKNOWN, null ở SENDING/SENT/FAILED. Started có thể null trước lần đầu, bắt buộc sau khi count > 0. Completed chỉ có ở SENT/FAILED |
| `claim_token`, `lease_until` | UUID và timestamptz nullable | Bắt buộc cả hai ở SENDING; null khi ngoài claim. Token dùng để fence stale worker |
| `provider_reference`, `last_error` | text nullable | Ghi reference khi provider cung cấp, lỗi phải redaction |
| Attempt `task_id`, `sequence_no` | UUID, integer NOT NULL | PK ghép, FK Task RESTRICT, sequence dương, tăng theo lần thử |
| `started_at`, `finished_at`, `outcome`, `redacted_error` | timestamptz NOT NULL; timestamptz/text/text nullable | Finished và outcome cùng null khi dở dang. Outcome khi hoàn tất: SENT, UNKNOWN, FAILED hoặc RETRYABLE_FAILURE. Không lưu raw provider error |

**Transitions cho #65:** PENDING/UNKNOWN → SENDING khi đến hạn và claim thành công. Persist lần thử và token trước effect. SENDING → SENT khi có xác nhận, UNKNOWN khi timeout/chưa xác định, PENDING với lịch tiếp theo khi lỗi tạm thời đã xác định, FAILED khi lỗi cuối cần can thiệp. SENDING hết lease phải xử lý như kết quả chưa xác định trước khi retry. UNKNOWN truy vấn/đối soát hoặc retry cùng identity theo contract. SENT kết thúc, FAILED chờ xử lý được audit. V002 kiểm tính nhất quán của từng row; điều kiện chuyển và token fencing khi update thuộc worker #65. Chỉ mục due cho PENDING/UNKNOWN và lease cho SENDING hỗ trợ scan sau này. Không có SQL default cho retention, retry hoặc result.

D1 cung cấp `NotificationIntakeService.persist` cho envelope đã validate và tập Task đã lập kế hoạch. Nó dùng Inbox classification và chỉ ghi Task mới trong cùng transaction. Conflict trả kết quả cho bước quarantine riêng của intake runtime; consumer tương lai chỉ ACK sau khi persistence thích hợp commit. `TaskRepository.findByNotificationId` đọc cả event ID qua FK. Runtime được SELECT/INSERT Task, SELECT Attempt; write của worker/attempt lifecycle chờ scope #65.

[Guard #67 đã tích hợp](../issue-67/retention-policy.md) giữ các Task/Attempt còn recovery, replay hoặc audit dependency. Inbox `retain_until NOT NULL` giữ nguyên. Duration, window, inline limit production và provider response cụ thể vẫn TBD.
