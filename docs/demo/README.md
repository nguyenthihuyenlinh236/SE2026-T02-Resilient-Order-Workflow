# H09 · Chuẩn bị demo offline

> **HP1 Linux #66** — [Chuẩn bị, thao tác tay và xử lý sự cố](hp1-linux.md). Bảng bên dưới là mốc lịch sử của #128.

Bộ bàn giao cho [Issue #66](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66), milestone Verification & Delivery, theo [quyết định của Linh](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7701541642). Baseline chuẩn bị là `c7a9baaa811d099e9940dd9bb511434b5f0e44fd` (15/12/2026 ICT). Release candidate sẽ ghi riêng sau khi nhóm freeze. Full E2E, HP1/HP2 và live deployment chưa được nghiệm thu. Fixture, mock, CI và health smoke chỉ có giá trị trong phạm vi kiểm chứng của chúng.

1. Dùng [checklist preflight và seed](preflight-checklist.md) để rà môi trường, quyền chạy và điều kiện dừng.
2. Dùng [kịch bản diễn tập](rehearsal-script.md) để chuẩn bị thao tác, câu nói và kết quả dự kiến.
3. Dùng [checklist evidence và phân công](evidence-checklist.md) để thu kết quả thực tế và bàn giao.

Nguồn chuẩn gồm [BA 06](../requirements/06-design-decisions.md), [NFR 07](../requirements/07-non-functional-requirements.md), [State 09](../architecture/09-state-machine.md), [Saga 10](../architecture/10-saga-workflow-and-compensation.md), [Sequences 11](../architecture/11-sequence-diagrams.md), [AC 12](../architecture/12-acceptance-criteria.md), [API 14](../architecture/14-api-event-contract.md), [DB 15](../architecture/15-database-design.md), [MQ 16](../architecture/16-rabbitmq-design.md), [Recovery 17](../architecture/17-saga-persistence-and-recovery.md) và [wireframes, user flow và mapping UI](../ui/README.md).

## Dependency và giới hạn tại baseline

Số issue/PR tra trong repository này. SHA của PR mở là HEAD tham chiếu, còn SHA của PR đã merge là merge commit trên dev. Owner trong bảng là assignee/checkpoint tại thời điểm audit.

| Dependency | Owner | Trạng thái | SHA hoặc PR | Evidence có thể dùng | Còn thiếu và ảnh hưởng H09 |
|---|---|---|---|---|---|
| #59 | Hà | Closed | #59 | Wireframe, user flow và mapping trong docs/ui | Browser rehearsal cần kiểm UI thật |
| #60 | Hà | Closed | #60, frontend trên dev | Auth/Catalog/Cart, proxy HTTPS và Node tests | Rehearsal cần account, TLS và seed thật |
| #61 | Hà | REVIEW | #61, frontend trên dev | Checkout/status/retry mock, fixture bị loại khỏi build | Real proxy giữ scope #60. Chờ quyền và tích hợp UI với API Order |
| #62 | Hà | Closed | #80 | Bootstrap, topology, quyền broker và infra verification | Kiểm mạng, topology và dung lượng trên run được duyệt |
| #63 | Hà | Closed | #83 | Publisher component, confirm/return | Nối terminal thật và thu timeline HP2 |
| #64 | Hà | BLOCKED | #82/#86 | Inbox/Task/Quarantine và ACK component | Kiểm tích hợp với Publisher trên run thật, giữ policy hiện hành |
| #65 | Hà | REVIEW | #88, docs/quality/issue-65 | Durable worker và process recovery component | Xác nhận receipt, dedupe và Order bất biến cùng run HP2 |
| #67 | Hà | BLOCKED | #81, docs/quality/issue-67 | Policy/CR và evidence preparation | Chờ quyết định retention/replay; giữ activation tắt |
| #69 / O10 | Hà | REVIEW, #123 đã merge | `a38621b7f30f8afb1bd144ac6a3d61af199f47ef` | CP1 tested JAR, smoke backend và offline release template | Chờ release provenance thật, quyền registry/deploy và rollback đã duyệt |
| #32 / H08 | Hà | REVIEW, #121 đã merge | `4104b25effbd58b2fcfd3ec04849528a6f4a1609` | Plan, normalized assertions, smoke/contract local báo cáo ở handoff; Create PENDING | HP1/HP2 BLOCKED. GET 403 lịch sử không xác nhận owner; cần run mới khi được cấp quyền |
| #33 / O08 | Hà (assignee), Linh (owner theo AGENTS) | REVIEW, #126 mở Ready | `05fd27c70244c9ae948074037ec5d3021dbc922d` | Technical PASS offline, registry 13 record và matrix 46 AC + 16 MQ BLOCKED theo PR | Dùng provenance của PR, không import registry/scenario chưa merge. Còn chờ runtime adapter và observation window |
| #52 / O09 | Lan Anh | REVIEW, #122 mở | `cfb9e1ac228d4959ce0a57ef29ae90a38210b939` | Proposed README/runbook | Chờ runnable handoff. H09 dùng những file đã tích hợp, không phụ thuộc file đề xuất |
| #45 / Saga | Linh | READY | #45 | Chuỗi effect và guard trong tài liệu 09–11 | Chờ run Reserve → Capture → Commit → Confirm với Gate thật |
| #49 / Gate | Linh | REVIEW | #49, #124 | Authority và kiểm component | Chờ Gate/proof và activation xuyên service |
| #56 / Payment | Lan Anh | READY | #56, #125 mở tại `7543bf564895b0856e2b4fe6ce42affe5478f94c` | Payment component và proposed adapter | Chờ adapter, journal, Capture effect được duyệt. CP4-B FROZEN |
| GET Order authorization | Linh | #119 đã merge | `c7a9baaa811d099e9940dd9bb511434b5f0e44fd` | Scope authorization và regression backend | Browser owner polling còn chờ #61 tích hợp và quyền chạy |
| Capture Attempt authority | Linh | #124 đã merge | `6abc9e5bf6a26a29632bf6c81d8cc8fa097f73c4` | Order-side authority | Chờ #125 và xác minh adapter với Gate/runtime |

TTL claim, compensation, UNKNOWN reconciliation, runtime race/replay và recovery policy cần guard cùng bằng chứng từ owner tương ứng. Health check, smoke CP1 và fixture 1.000 ID của O08 không chứng minh các điều kiện này. Deployment/rollback cần quyền riêng; CP4-B giữ FROZEN.

## Khi mở nghiệm thu

Leader xác nhận scope, quyền chạy và release candidate. Owner đối chiếu dev sạch, full SHA, artifact/checksum/digest, migration compatibility và runbook O09. Tạo bản ghi theo run trước khi bấm thao tác đầu tiên. Gắn report với đúng SHA, config và seed; giữ evidence lịch sử theo nguồn nếu candidate đổi, rồi kiểm lại phần bị ảnh hưởng. Bàn giao browser trace đã lọc cho #32, matrix/observation cho #33, lỗi setup cho #52 và provenance artifact cho #69.
