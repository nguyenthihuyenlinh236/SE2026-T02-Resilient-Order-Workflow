# Phụ thuộc giữa các kết quả đã thực hiện

[Sổ công việc](task-breakdown.md) · [Ma trận dependency trong AGENTS.md](../../AGENTS.md#6-complete-dependency-matrix)

| Kết quả sử dụng | Sản phẩm được sử dụng | Bằng chứng và phạm vi |
|---|---|---|
| Checkout và HP1 | API theo phiên và quyền sở hữu; Inventory Reserve/Commit; Payment Capture; Saga Gate | [#247](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/247) và [#249](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/249) đối chiếu luồng trong fixture đã ghi. |
| HP2 cùng Order | Outbox, RabbitMQ, Notification Inbox/Task, worker và receipt nội bộ | [#260](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/260) theo dõi chuỗi xử lý cho cùng Order đến receipt nội bộ. |
| Checkout demo nhiều đơn | Harness Chromium và admission giới hạn phía Payment | [#268](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/268) bổ sung admission; [#271](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/271) chạy rehearsal và quan sát số dư trên fixture. |
| Đối chiếu runbook | Báo cáo recovery từng thành phần, chính sách đo #263 và rehearsal #269 | Bản tổng hợp tại [#270](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/270) đang review. |
