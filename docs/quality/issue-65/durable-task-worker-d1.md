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
