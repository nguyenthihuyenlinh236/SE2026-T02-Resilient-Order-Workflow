# Phân công nhóm

- Linh phụ trách Order, Saga, State Machine, Gate/Evidence, TTL, recovery và đồng bộ Project [#79](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/79). Cung cấp bằng chứng Order/Saga cho O09.
- Lan Anh phụ trách Inventory, Payment, contract/invariant tests, fault injection và tổng hợp Recovery Runbook O09.
- Hà phụ trách BA theo #3–#7, UI/UX, frontend, RabbitMQ, outbox, notification, HP integration, E2E, demo, retention/replay và CI/CD O10.

[PR #98](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/98) và [AGENTS.md](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/72e744787e22754f83a0c9ed9c53d01c96fb82a1/AGENTS.md#4-team-ownership) ghi chuyển O09 [#52](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/52) sang Lan Anh và O10 [#69](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/69) sang Hà. O10 dùng overlay, phối hợp với H04 về Compose và topology. Người phụ trách module cung cấp log, metric và bằng chứng cho O09; người review phải độc lập với người thực hiện.

O08 [#33](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/33) ghi Linh trong registry và Hà trong GitHub assignee tại thời điểm rà soát. Hai nguồn được giữ riêng trong WBS. Cần trưởng nhóm xác nhận phạm vi O08 hiện tại trước khi thay đổi owner hoặc ghi nhận kết quả cá nhân.
