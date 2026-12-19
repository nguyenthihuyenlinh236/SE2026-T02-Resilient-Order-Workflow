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

## Điền mẫu từ hồ sơ Q-04

Dùng hồ sơ quyết định #67 để minh họa trace CR. Policy A và guard đã duyệt; CR numeric/runtime vẫn PENDING. Không cấp CR ID mới cho một quyết định chưa mở CR.

| Trường trong mẫu | Hồ sơ thực tế |
|---|---|
| Requester, lý do, baseline | Hà `vuha410` đề xuất Policy A trong #67 để giữ retry/replay và restore nhất quán. PR #81 tích hợp tại `6a9ab8175393b8cebec2815a049d7c7ee795d932`; baseline gói hiện tại `5940bdb2cca2feb69ea1efbe27b1ad3e5192b542`. [Đề xuất gốc](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7591951701) |
| Impact | FR-10/13/14/15, BR-22, EC-06/08/11, UC liên quan phục hồi và đối soát (mã UC delta TBD khi mở CR), ADR-SYNC-10/11, D-14, AC-11.3/11.4, NFR-10/11. API14 giữ original identity và quyền, DB15 giữ clock/lock/guard, MQ16 giữ dedupe trước replay. Tác động source/config, migration và test chỉ được estimate khi chốt delta; checkpoint hiện tại chỉ docs. |
| Timeline UTC | Received 2026-12-10 15:58:05 (đề xuất công khai). Impact review 2026-12-11 03:58:03 (Linh review), DB owner confirmation 2026-12-11 06:14:09. Responded/decision 2026-12-15 15:01:17 (chọn A). Numeric response và SLA TBD. [Impact review](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7609299031) · [DB confirmation](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7611902470) · [Quyết định](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7739286366) |
| Estimate, risk, rollback | Numeric implementation estimate TBD sau thống kê backup/dedupe và dung lượng. Rủi ro mất guard hoặc proof khi cutoff sớm. Revert docs PR nếu cần; giữ protective data và config hiện hành. Runtime rollback/restore cần rehearsal và quyền riêng. |
| Verification | [Provenance theo PR và CI](q04-decision-package.md#evidence-theo-dependency). Ví dụ #112 báo lệnh `mvn -B clean verify`, checkout `a2d17cd46e81db6e3f767ff96d12fa9cb34edb3c`, expected replay trong fixture giữ một Task/receipt, actual MQ-15 fixture 600s giữ một attempt. CI SUCCESS metadata. H10 không rerun; production window/restore NOT_RUN. |

### Attribution theo bằng chứng

| Contributor | Đóng góp kiểm chứng được | Nguồn |
|---|---|---|
| Hà `vuha410` | Tác giả PR D1, #64 consumer, #65 worker/recovery và regression; owner-reported test tách khỏi CI. | [#81](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/81) · [#86](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/86) · [#112](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/112) |
| Lan Anh `nguyenlananh290605-sudo` | Xác nhận guard DB Inventory/Payment, tác giả delivery PR và báo test component. | [DB confirmation](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7611902470) · [#143](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/143) · [#152](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/152) · [#160](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/160) |
| Linh `nguyenthihuyenlinh236` | Review phương án, quyết định Policy A và tác giả assertion authority F02-A. | [Policy A](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7739286366) · [#164](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/164) |
