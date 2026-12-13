# Mẫu Change Request và theo dõi evidence

Dùng cùng [AGENTS.md §13](../../../AGENTS.md), [BA07 NFR-11](../../requirements/07-non-functional-requirements.md) và [AC-11.4](../../architecture/12-acceptance-criteria.md). CR bắt đầu ở PENDING. Giữ quyết định và evidence có thể truy về người, ngày và baseline cụ thể.

Linh đồng ý hướng quy trình và mẫu CR ngày 07/12/2026. Trình tự giữ nguyên tiếp nhận → đánh giá impact → phản hồi/quyết định có evidence → triển khai sau phê duyệt → xác minh. Mốc thời gian/SLA xử lý CR còn **TBD**. [Review PR #81](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/81#issuecomment-7467893601)

## Mẫu CR

| Trường | Nội dung điền |
|---|---|
| CR ID, issue và người yêu cầu | ID duy nhất, link issue, requester, owner điều phối |
| Yêu cầu và lý do | Hiện trạng, thay đổi cần thiết, đối tượng chịu ảnh hưởng, phản chứng tái lập |
| Nguồn và baseline SHA | SHA `dev`, file/mục/dòng, hai quy định liên quan nếu có xung đột, trích dẫn nội dung và link cố định |
| Truy vết chức năng và nghiệm thu | FR/BR/EC/UC/ADR/AC, NFR và sơ đồ bị ảnh hưởng. Ghi invariant cần bảo toàn |
| Impact triển khai | API/Event, DB/migration, MQ, source/config/service/owner, fixture/test; mô tả compatibility cũ/mới |
| Phương án | Danh sách lựa chọn, kể cả giữ baseline, trade-off và phương án đề xuất |
| Estimate và risk | Công sức, dependency, rủi ro dữ liệu/rollback/replay, mitigation và thứ tự tích hợp |
| Timeline | Received UTC, impact assessment completed UTC, responded UTC, planned implementation, thực tế và thông tin còn thiếu |
| Reviewer và người phê duyệt | Owner bị ảnh hưởng, reviewer, người có thẩm quyền cuối, ý kiến/điều kiện |
| Quyết định | PENDING / APPROVED / REJECTED, timestamp UTC, link quyết định và phạm vi được duyệt, lý do |
| Implementation | PR/branch/commit SHA, release/contract version nếu áp dụng |
| Verification | AC → test → expected/actual, lệnh, env, seed/SHA, CI/artifact; chỉ ghi PASS với evidence |
| Migration/rollback | Thứ tự deploy/expand/contract, dữ liệu đã ghi, compatibility, backup/restore rehearsal, rollback trigger và evidence giữ lại |

[Thảo luận CR B0 #49](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/49#issuecomment-7461264200) là ví dụ đầu vào cho impact review, chưa phải CR được phê duyệt. [Góp ý retention B0](retention-policy.md) ghi phản chứng và câu hỏi còn mở. Owner/lead xác nhận trước khi đổi baseline hoặc thực hiện migration.

## Mẫu Evidence và Contribution Tracking

| Evidence ID / Requirement / test | Checkpoint, issue / PR / commit SHA | Contributor thực tế / vai trò | Owner / reviewer / approval link | Command, build/env, seed hoặc snapshot và UTC | Expected / actual, PASS/FAIL/BLOCKED/NOT RUN và lý do | Artifact/CI, redaction, limitation |
|---|---|---|---|---|---|---|
| TBD | TBD | TBD | TBD | TBD | NOT RUN | TBD |

Ghi contributor theo commit gốc, review, test run hoặc artifact thực tế, với link xác minh. Khi đổi assignee, cập nhật trách nhiệm hiện tại và giữ attribution lịch sử. Evidence tổng hợp liên kết SHA/deliverable đã chạy, ghi rõ mock hay runtime và phạm vi chưa được xác minh. Dấu thời gian đánh giá CR lấy từ log thực; điền số đo ngay khi có phép thử. Giữ bản report đã redaction, quyền truy cập theo owner, và thời hạn/hold theo Q-04 khi được phê duyệt.
