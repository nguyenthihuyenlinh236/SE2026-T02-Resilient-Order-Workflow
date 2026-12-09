# #65 D1 — Fixture và kế hoạch kiểm thử Durable Task Worker

Baseline `373dfb05f2f8b5327ef80223b525966d95de378d`. V001/V002 từ #82 và retention guards từ #81 đã tích hợp. [READY — PARTIAL GO](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7523801759) · [Plan gửi independent review](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7546187638)

`notification-service/src/test/resources/worker/seed-d1.sql` tạo một Inbox và ba Task tổng hợp bằng quyền `notification_app` hiện có: hai Task đến hạn cho `internal`/`mock` và một Task tương lai. ID phục vụ assertion xác định. Các giá trị hash và deadline trong fixture chỉ dùng kiểm thử schema; chúng không phải mẫu envelope canonical hay chính sách retention. Chạy một lần trên mỗi database được tạo riêng cho test.

| Nguồn | Bằng chứng cần thu |
|---|---|
| DB15 §14.4, FR-10, AC-08.4 | Claim chỉ chọn Task đến hạn; rollback giữ Task/Attempt nguyên trạng; hai kết nối cạnh tranh nhận hai Task khác nhau; stale token hoặc lease không ghi thay worker hiện hành. |
| D-03, FR-14, MQ-09 | Retry tạm thời bắt đầu từ counter và thời điểm bền vững, bao gồm phục hồi tại attempt 8 và lịch retry nền; sai cấu hình bị từ chối; log/metric không chứa raw payload hay secret. |
| MQ-14, D-10 | Fault injection trước provider effect và sau effect trước mark; restart dùng cùng notificationId; query được receipt cũ; một effect logic; chưa rõ kết quả thì giữ UNKNOWN. |
| Q-04 và least privilege | Role runtime dùng được đúng statement worker được duyệt; giữ immutable identity/SENT/audit, không cấp quyền DELETE/TRUNCATE, không thêm quyền đọc Quarantine. |
| MQ-15, AC-08.3/08.4 xuyên broker | Crash sau ACK thật và replay xuyên broker chờ #64 D2 tích hợp. Fixture này bắt đầu từ dữ liệu Notification đã persist. |

## Worker D1

V003 bổ sung `retry_not_before`, receipt journal và grant theo cột. V001/V002 giữ nguyên checksum. Trước provider I/O, T1 khóa Task và commit token/lease, Attempt cùng mốc retry. T2 khóa Task → Attempt và đọc đồng hồ DB sau khi lấy khóa. Token hết hạn hoặc không khớp không thể ghi Task/Attempt. Provider dùng transaction receipt riêng; fingerprint khác trả FAILED, không ghi đè receipt. Claim UNKNOWN query cùng key trước khi có thể send. Hết lease ghi UNKNOWN và giữ mốc retry; Attempt lịch sử thiếu mốc vẫn giữ nguyên, không send lại, báo `historical_hold` để điều tra. Task đến hạn khác vẫn được claim.

Để chạy demo/test, bật `NOTIFICATION_WORKER_ENABLED=true` và đặt `NOTIFICATION_WORKER_POLL_INTERVAL`, `NOTIFICATION_WORKER_LEASE` là duration. `NOTIFICATION_WORKER_BATCH` mặc định 10 thao tác/poll. `NOTIFICATION_WORKER_BACKOFF` mặc định `1s,2s,4s,8s,16s,32s,60s`, `NOTIFICATION_WORKER_BACKGROUND_INTERVAL` mặc định `60s`. Đây là thông số demo/test, không phải production policy. Khi Spring JMX bật, MBean `com.example.orderworkflow.notification:type=TaskWorker` xuất backlog pending/unknown/background/historical hold và counters retry/recovery/stale. Counters theo process; trạng thái background được suy ra từ counter bền vững trong Task.

| Mapping | Test thực tế |
|---|---|
| DB15 §14.4, FR-10, AC-08.4 | `WorkerPostgresTests`: fresh Flyway và V002→V003 giữ row, test grant được phép và SQLSTATE 42501 cho thao tác cấm, claim qua hai transaction, rollback T1/T2 bằng trigger test, stale token/lease và immutable SENT. |
| D-03, FR-14, MQ-09 | `retryScheduleSurvivesAttemptEightRecoveryAndPolicyChange` kiểm lịch bền vững qua attempt 8/9; đồng hồ đến hạn/lease được tiêm bằng SQL trong DB cô lập. `historicalNullIsHeldAndDoesNotStarveNewWork` giữ nguyên lịch sử khi không có mốc, không chặn Task khác. |
| D-10, MQ-14 | `recoversBeforeEffectAndAfterEffectBeforeMarkWithSameIdentity` bỏ dở các bước ở hai điểm, tạo worker mới, query cùng key và đối chiếu receipt thật. Race hai send trả cùng receipt, fingerprint conflict giữ receipt gốc. Ca crash dùng fault injection, không kill process. |
| Runtime / observability | `springProfileRunsActualScheduledWorkerAndKeepsProductionOff` mở Spring context thật trên PostgreSQL và chờ worker scheduled xử lý từ Task đến receipt. Test kiểm profile production tắt. |
| MQ-15, AC-08.4 xuyên broker, HP2 | Pending. Bộ test này bắt đầu từ Task đã persist; đối chiếu broker ACK/replay và terminal Order xuyên service cần #86 tích hợp. |

`NotificationPersistenceTests` cập nhật assertion upgrade từ V001 đến latest và quyền worker theo V003; assertion quyền ngoài lifecycle vẫn giữ. Thay đổi này nằm trong test schema đã tích hợp của #64 cùng owner, tách khỏi các file intake được đổi ở #86.
