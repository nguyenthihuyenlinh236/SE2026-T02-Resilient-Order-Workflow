# D1 — Retention, replay và Change Request

[Issue #67](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67) · H10 · Baseline tích hợp `c30c02a148d1b8f5fcb8bc00c783d1b72a8462f1`.

## Preflight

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

Mục **TBD** ghi nhận đề xuất để review. Comment READY cấp quyền soạn D1. Các bất biến đã có trong baseline vẫn áp dụng trong lúc chờ quyết định.

| Câu hỏi | Nguồn và nội dung cần chốt | Lựa chọn, tác động và rủi ro | Đề xuất D1 | Thẩm quyền | Trạng thái và evidence |
|---|---|---|---|---|---|
| Q-04 | BA06 §3, BA07 NFR-10 và §7, DB15 §14.7, MQ16 §§9/12. Chốt mục đích, căn cứ, mốc, thời hạn theo loại hồ sơ, cửa sổ replay và xử lý quá hạn. | Một cửa sổ chung dễ cấu hình nhưng có thể dọn mất guard hoặc giữ quá nhiều dữ liệu. Theo từng lớp dữ liệu và kho nguồn phức tạp hơn nhưng phản ánh retry, audit và backup. Giữ có điều kiện trong lúc chờ duyệt tránh mất chứng cứ nhưng tăng dung lượng. | Duyệt theo lớp dữ liệu và theo môi trường, có mốc DB UTC, dependency và cách xác minh coverage đối với mọi nguồn replay. Tạm giữ bản ghi bảo vệ nghĩa vụ, đối soát và dedupe. | Linh sau khi Order, Inventory/Payment, Notification xác nhận ràng buộc. Đề nghị giảng viên xác nhận nếu ảnh hưởng yêu cầu nghiệm thu. | **TBD**. Chưa có quyết định về mốc/thời lượng/cửa sổ. Evidence mở: BA06 §3 và READY D1. |
| Q-05 | BA06 §3, BA07 NFR-11 và §7, AC-11.4, AGENTS §13. Chốt luồng, trách nhiệm và thời gian xử lý CR. | Một luồng duy nhất dễ kiểm toán nhưng có thể kéo dài triage. Phân loại theo impact giúp chuyển cấp nhanh nhưng cần tiêu chí rõ để thay đổi contract luôn được phê duyệt trước. | Dùng mẫu CR để chạy một bài mẫu, đo các mốc nhận/hoàn tất đánh giá/phản hồi, rồi đề xuất thời gian mục tiêu theo mức impact. | Linh và owner bị ảnh hưởng; hỏi giảng viên về mức phản hồi nếu dùng làm tiêu chí chấm. | **TBD**. AGENTS §13 quy định cổng approval hiện hành; chưa có evidence chốt thời gian hay luồng phân loại mới. |
| Q-06 | BA06 §3, BA07 NFR-09b và §7. Chốt môi trường, workload, khối lượng, phép đo và ngưỡng. | Chỉ đo luồng bình thường dễ lặp lại nhưng bỏ qua dependency chậm. Chạy cả hai kịch bản cần fixtures/quan sát nhất quán; ngưỡng từ môi trường khác gây kết luận sai. | Duyệt kịch bản bình thường và dependency chậm, công bố mix, concurrency, duration, sample count và cách tính percentiles. Ghi API latency, throughput, error rate, Saga completion và event lag. | Linh cùng owner test #33; giảng viên xác nhận kỳ vọng nghiệm thu khi cần. | **TBD**. NFR-09b là Should; chưa có evidence duyệt quy mô/ngưỡng. |
| Q-13 | BA06 §3 và BA07 §7. Hỏi có yêu cầu uptime/MTTR cho nghiệm thu hay không. | Tiếp tục đo recovery theo kịch bản giúp chứng minh correctness mà chưa cần SLO. Nếu phải đo uptime/MTTR, cần chốt phạm vi dịch vụ, outage clock, observation period, cách xác định phục hồi và ngoại lệ; demo ngắn không đại diện production. | Hỏi giảng viên trước. Giữ bằng chứng restart/takeover theo AC hiện có, báo riêng thời gian đo được. AC-11.6 là tiêu chí recovery cụ thể, không suy rộng thành uptime/MTTR toàn hệ thống. | Giảng viên xác nhận yêu cầu nghiệm thu; Linh ghi quyết định và thống nhất cách đo với owner #33/#52. | **TBD**. BA07 §7 ghi chưa có mục tiêu uptime/MTTR; chưa có nguồn duyệt mới. |

Nguồn: [BA06 §3 và D-14](../../requirements/06-design-decisions.md), [BA07](../../requirements/07-non-functional-requirements.md), [AC12](../../architecture/12-acceptance-criteria.md).

## Tài liệu bàn giao

- [Dự thảo Retention Policy và review OwnerJournal B0](retention-policy.md)
- [Safe Replay Plan, traceability và acceptance test matrix](safe-replay-and-verification.md)
- [Mẫu Change Request và Evidence/Contribution Tracking](change-request-and-evidence.md)

#64/#65 có thể dùng các guard baseline để thiết kế schema, fixture và worker. Sau khi Linh duyệt Q-04, H10 bàn giao cửa sổ theo môi trường, mốc tính, guard cleanup, phạm vi backup và test boundary. H06 trả evidence Inbox/Task/Quarantine và H07 trả evidence worker/provider/dedupe. #33/#52 bổ sung evidence hệ thống ở checkpoint sau.
