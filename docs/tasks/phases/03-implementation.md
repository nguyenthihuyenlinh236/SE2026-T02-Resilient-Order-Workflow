# Triển khai

Đầu vào là contract và checkpoint đã duyệt. Đầu ra gồm các lát cắt Order/Saga, Inventory/Payment, frontend và messaging.

[Nguồn dự án](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/tree/72e744787e22754f83a0c9ed9c53d01c96fb82a1/docs/architecture) · [WBS](../task-breakdown.md)

- [#18](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/18) · Linh · [setup-01] Initialize Microservices Project Skeleton · đóng.
- [#26](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/26) · Linh · [order-01] Create/Get Order, Catalog và quyền sở hữu · status:review.
- [#27](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/27) · Linh · [order-02] Migration, State Machine và Saga Persistence · đóng.
- [#28](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/28) · Lan Anh · [inventory-01] Xây dựng chức năng quản lý tồn kho và giữ hàng (Reserve) · đóng.
- [#29](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/29) · Lan Anh · [inventory-02] Triển khai giải phóng hàng và xử lý Idempotency · đóng.
- [#30](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/30) · Lan Anh · [payment-01] Capture theo Obligation và Multiple Attempts · status:ready.
- [#31](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/31) · Lan Anh · [payment-02] Full Refund và quản lý trạng thái hoàn tiền · status:review.
- [#45](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/45) · Linh · [order-03] Triển khai Saga Orchestrator và Happy Path · status:review.
- [#48](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/48) · Linh · [security-01] Triển khai Session, CSRF và xác thực service · đóng.
- [#49](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/49) · Linh · [saga-01] Durable Intent, Gate và Evidence intake · status:review.
- [#50](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/50) · Linh · [saga-02] TTL Worker và điều phối compensation · status:review.
- [#51](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/51) · Linh · [saga-03] Retry, Reconciliation, Recovery và late refund · status:review.
- [#53](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/53) · Lan Anh · [inventory-03] Commit và Undo Commit Reservation · đóng.
- [#54](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/54) · Lan Anh · [inventory-04] Inventory Gate, Closure và operation query · status:review.
- [#55](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/55) · Lan Anh · [payment-03] Mock Account, Obligation và Ledger · status:blocked.
- [#56](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/56) · Lan Anh · [payment-04] Payment Gate, Capture Closure và evidence · status:in-progress.
- [#60](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/60) · Hà · [frontend-01] Frontend login, catalog và giỏ hàng · đóng.
- [#61](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/61) · Hà · [frontend-02] Checkout, Order status và payment retry · status:in-progress.
- [#62](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/62) · Hà · [infra-03] Provision RabbitMQ topology và cấu hình demo · đóng.
- [#63](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/63) · Hà · [mq-01] Transactional Outbox Publisher · đóng.
- [#64](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64) · Hà · [notification-01] Notification Inbox, Task và Quarantine · status:review.
- [#65](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65) · Hà · [notification-02] Durable Task Worker và phục hồi thông báo · status:review.
