# D1 — Retention, replay và Change Request

[Issue #67](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67) · H10 · Baseline tích hợp `c30c02a148d1b8f5fcb8bc00c783d1b72a8462f1`.

## Preflight ban đầu

| Mục | Kết quả |
|---|---|
| ISSUE / ASSIGNEE | #67 · `vuha410`. GitHub login và Git author/committer đã xác minh. |
| BASE SHA / G0 | Sau `git fetch origin --prune`, `origin/dev` ở SHA trên. #47, #40, #41, #34, #42 và policy #71 đã tích hợp. G0 tại `dbe5506535ade4896dc9dde512b3fb428879a74c`; Maven của [PR #76 tại baseline tích hợp](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/actions/runs/47659467736) thành công. Architecture README liên kết contract 14/15/16. |
| Branch / working tree | Checkout sạch trước khi bắt đầu, từ `feature/62-rabbitmq-topology` ở `dd9c82b76191b20bd05912a70d9669389a513f6b`. Không tìm thấy branch/PR riêng cho #67. Branch tài liệu tạo từ latest `origin/dev`. |
| STATUS / WIP | #67 READY trước preflight, chuyển IN-PROGRESS khi bắt đầu. #62 REVIEW và chỉ chờ reviewer. #63 BLOCKED dù repository slice #76 đã merge, #64 READY giới hạn, #65 chưa có status. WIP hoạt động ghi nhận 1/2 khi bắt đầu #67. |
| DEPENDENCIES | S các owner. P #64/#65 trả implementation evidence. A #33/#52 trả bằng chứng tổng hợp. Các deliverable này thuộc nghiệm thu sau D1. #49 B0 là trao đổi thiết kế song song. |
| ALLOWED CHECKPOINT | Policy decision/BA questions, kế hoạch retention, replay, CR và góp ý B0 trong phạm vi retention. |
| BLOCKERS / DECISION | **GO cho D1.** Q-04/05/06/13 chưa có bằng chứng phê duyệt. Chờ policy và deliverable liên quan trước cleanup, replay acceptance hoặc final evidence. |

Nguồn: [READY D1](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7387356321), [dependency tracker](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7402086399), [AGENTS.md §§3, 6, 6.1, 12, 13, 17](../../../AGENTS.md), [Architecture README](../../architecture/README.md).

## Decision Log

Linh (`nguyenthihuyenlinh236`) xác nhận phạm vi dưới đây ngày **07/12/2026** khi review HEAD `df6f2ce6fe8a664eec740f790f31cc38ae463444`. Phê duyệt chỉ áp dụng cho nguyên tắc, quy trình hoặc phương pháp được nêu. [Quyết định trên PR #81](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/81#issuecomment-7467893601)

| Câu hỏi và nguồn | Nguyên tắc, quy trình hoặc phương pháp đã thống nhất | Tham số TBD và câu hỏi mở | Phạm vi bàn giao |
|---|---|---|---|
| Q-04 · BA06 §3, NFR-10, DB15 §§10/14.7, MQ16 §§9/12 | **APPROVED về nguyên tắc.** Cấu hình theo loại dữ liệu và môi trường. Giữ obligation, journal, tombstone và dedupe khi còn dependency. Dùng mốc DB15 §10 riêng với điều kiện cleanup. | **TBD** thời lượng theo môi trường, cửa sổ retry/replay được công bố và ngưỡng chưa duyệt, gồm inline limit. Cần xác nhận coverage cho mọi nguồn replay và backup. | Bàn giao guard và cấu hình fixture cho #64/#65. Linh và các owner xác nhận thời lượng trước khi bật cleanup hoặc production intake phụ thuộc policy. |
| Q-05 · BA06 §3, NFR-11, AC-11.4, AGENTS §13 | **APPROVED** hướng quy trình và mẫu CR, gồm impact review và approval trước khi đổi baseline. | **TBD** mốc thời gian/SLA xử lý CR. Cần đo thời gian thực qua bài CR mẫu trước khi đề xuất mục tiêu. | Owner CR dùng mẫu đã review. Linh xác nhận mốc; hỏi giảng viên nếu dùng làm tiêu chí chấm. |
| Q-06 · BA06 §3, NFR-09b, DB15 §12 | **APPROVED** phương pháp đo ở điều kiện bình thường và dependency chậm, công bố cấu hình/mô hình tải, latency, throughput, error rate, Saga completion và event lag. Giữ các kiểm thử bắt buộc của baseline. | **TBD** workload, mức đồng thời theo môi trường và ngưỡng hiệu năng. Cần thống nhất workload đại diện với #33/#52 và Linh. | Owner test dùng phương pháp đo. NFR-09b giữ mức Should, các tiêu chí đã có tiếp tục áp dụng. |
| Q-13 · BA06 §3, BA07 §7, AC-11.6 | **PENDING giảng viên xác nhận.** Tiếp tục dùng các tiêu chí recovery đã có. | **TBD** có yêu cầu nghiệm thu uptime/MTTR hay không, mục tiêu, phạm vi và điều kiện đo. | Linh ghi nhận quyết định của giảng viên; #33/#52 thu evidence recovery theo AC hiện hành. |

Nguồn: [BA06 §3 và D-14](../../requirements/06-design-decisions.md), [BA07](../../requirements/07-non-functional-requirements.md), [AC12](../../architecture/12-acceptance-criteria.md).

## Tài liệu bàn giao

- [Dự thảo Retention Policy và review OwnerJournal B0](retention-policy.md)
- [Safe Replay Plan, traceability và acceptance test matrix](safe-replay-and-verification.md)
- [Mẫu Change Request và Evidence/Contribution Tracking](change-request-and-evidence.md)

#64/#65 nhận [guard đã thống nhất](retention-policy.md#bàn-giao-guards-cho-64-và-65) ngay tại D1. Cửa sổ, thời lượng và cấu hình production cần quyết định riêng. #64 trả evidence Inbox/Task/Quarantine và #65 trả evidence worker/provider/dedupe trong checkpoint sau. #33/#52 bổ sung evidence hệ thống.

Preflight cập nhật 07/12/2026: `origin/dev` vẫn ở baseline trên, branch #67 sạch tại HEAD Linh đã review. #62/PR #80 đã bàn giao F01 và đang REVIEW; #64/PR #82 READY giới hạn sau review plan, chờ xác nhận interface/WIP trước implementation. #67 IN-PROGRESS và sử dụng 1/2 slot. [Review #82](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/82#issuecomment-7467899677)

## Decision Package sau D1

[Gói quyết định Q-04 và evidence](q04-decision-package.md) bổ sung sàn bảo vệ theo Policy A, lựa chọn storage/restore và giới hạn kiểm chứng. Guard Inventory/Payment giữ theo xác nhận DB owner. #67 aggregate **BLOCKED** đến khi có quyết định numeric/runtime, #64/#65 giữ policy gates.

| Quyết định | Phương pháp đã duyệt và dữ liệu cần ghi | Còn TBD |
|---|---|---|
| Q-05 | Dùng [mẫu CR hiện tại](change-request-and-evidence.md). Ghi UTC received, impact-assessed và responded từ link gốc. Đổi baseline hoặc chạm invariant/owner khác thì chuyển owner và leader trước triển khai, delta cục bộ theo owner và quy trình §13. | SLA theo rủi ro, thời hạn phản hồi; nhóm chốt từ timeline CR thật. |
| Q-06 | NFR-09b giữ **Should**. Mỗi run ghi workload/mix, concurrency, warm-up, duration, sample count, SHA/env/seed. Báo p50/p95/p99 API, throughput, error rate, Saga completion và event lag theo correlation, tách steady-state khỏi dependency chậm. | Mix/tải, concurrency, window quan sát, ngưỡng và điều kiện dependency chậm. Chưa chạy load test. |
| Q-13 | Hỏi giảng viên có nghiệm thu uptime/MTTR không, tính theo boundary API/service hay toàn luồng, định nghĩa unavailable/degraded, cửa sổ quan sát, downtime planned và mốc đo từ sự cố đến phục hồi. Dùng riêng AC-11.6 cho recovery 30s/45s; health smoke và Maven CI chưa đo uptime/MTTR. | Mục tiêu, boundary, unavailable criteria và measurement window. |
