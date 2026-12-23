# AGENTS.md — Hướng dẫn triển khai APP-08

File này áp dụng cho toàn bộ repository. Đây là bộ quy tắc điều hướng và kiểm soát cho thành viên và coding agent; không thay thế Business Analysis, Architecture, contract, Acceptance Criteria hoặc description issue.

## 1. Project Overview

APP-08 — Resilient Order Workflow minh họa quy trình đặt hàng phân tán có khả năng chịu lỗi. Hệ thống hướng tới kiến trúc microservices với Java 17, Spring Boot, Maven, PostgreSQL và RabbitMQ:

- Order sở hữu Order, State Machine, Saga, Durable Intent, Gate authority, evidence, TTL và recovery.
- Inventory sở hữu tồn kho, Reservation, Reserve/Commit/Release/Cancel/Undo và closure tương ứng.
- Payment sở hữu mock account, Payment Obligation, Attempts, ledger, Capture, Refund và closure tương ứng.
- Notification sở hữu Inbox, Task, Quarantine và delivery recovery.

Order điều phối Saga bằng HTTP. RabbitMQ chỉ chuyển ba terminal domain event bất đồng bộ: `OrderConfirmed`, `OrderFailed`, `OrderExpired`. Reliability là thuộc tính chất lượng trọng tâm: idempotency, transaction boundary, durable state, fencing, recovery, replay và evidence phải được thiết kế và kiểm thử rõ ràng.

Phân biệt ba lớp công việc:

- Happy Path: Reserve → Capture → Commit → Confirm với Gate thật.
- Resilience Path: timeout, retryable failure, TTL, compensation, closure và Refund.
- Recovery: restart, lease takeover, reconciliation, late evidence/late Capture, replay và can thiệp có audit.

Tài liệu mô tả target design không chứng minh source hiện tại đã triển khai hoặc runtime đã nghiệm thu.

## 2. Source of Truth — Nguồn chân lý

Thứ tự áp dụng:

1. Business Requirements, Functional Requirements, Business Rules và Design Decisions là nguồn chân lý nghiệp vụ.
2. State Machine, Saga Workflow, Sequence Diagrams, Acceptance Criteria và Persistence/Recovery là nguồn chân lý kiến trúc.
3. API/Event Contract, Database Design và RabbitMQ Design là đặc tả triển khai.
4. GitHub Issue xác định phạm vi được giao, dependency và Definition of Done của slice.
5. Source/test hiện tại phải được đối chiếu baseline; code cũ không tự động đúng hơn tài liệu.

Phải đọc nội dung thực tế, không chỉ README hoặc tên file:

- `docs/requirements/01-business-requirements.md`
- `docs/requirements/02-functional-requirements.md`
- `docs/requirements/03-business-rules.md`
- `docs/requirements/04-failure-scenarios.md`
- `docs/requirements/05-use-cases.md`
- `docs/requirements/06-design-decisions.md`
- `docs/requirements/07-non-functional-requirements.md`
- `docs/requirements/08-detailed-use-cases.md`
- `docs/architecture/09-state-machine.md`
- `docs/architecture/10-saga-workflow-and-compensation.md`
- `docs/architecture/11-sequence-diagrams.md`
- `docs/architecture/12-acceptance-criteria.md`
- `docs/architecture/14-api-event-contract.md`
- `docs/architecture/15-database-design.md`
- `docs/architecture/16-rabbitmq-design.md`
- `docs/architecture/17-saga-persistence-and-recovery.md`

`docs/architecture/14-inventory-api-contract.md` là contract legacy để đối chiếu, không thay contract mục tiêu file 14. Không tự tạo tài liệu còn thiếu. Nếu hai nguồn mâu thuẫn, dừng phần bị ảnh hưởng, ghi file/mục/phản ví dụ/tác động và mở Change Request; không tự chọn cách hiểu thuận tiện.

## 3. Baseline Gate — G0

G0 chỉ hoàn thành khi đồng thời có bằng chứng:

- PR #41, #34, #42 đã merge thực tế vào `dev`.
- File 14, 15, 16 đúng bản đã duyệt có mặt trên `origin/dev`.
- Architecture README liên kết đầy đủ và merge không làm mất nội dung.
- Baseline tích hợp không conflict và CI liên quan thành công.

Snapshot lịch sử ngày 2026-12-03: tại thời điểm đó `origin/dev = 017537d19e2b545569ab5db4affc0da4dcbb3597`, PR [#41](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/41), [#34](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/34), [#42](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/42) còn OPEN và file 14/15/16 chưa có trên `origin/dev`. Kết luận `G0 CHƯA HOÀN THÀNH` của snapshot này **không phải trạng thái hiện tại** và không được dùng để tiếp tục báo BLOCKED.

Mỗi agent phải xác minh động trước khi thực hiện issue:

1. Chạy `git fetch origin --prune`, ghi lại SHA hiện tại của `origin/dev` và trạng thái merge thực tế của PR #41/#34/#42.
2. Xác minh merge commit của từng PR là ancestor của `origin/dev`, rồi đối chiếu nội dung approved head qua merge resolution; trạng thái review `APPROVED` riêng lẻ không thay cho trạng thái merged.
3. Đọc file 14/15/16 và Architecture README trực tiếp từ `origin/dev`; đối chiếu nội dung đã duyệt, liên kết và merge resolution, không chỉ kiểm tra tên file.
4. Kiểm tra conflict và CI/status checks của integrated baseline, rồi ghi SHA `origin/dev`, thời điểm và bằng chứng G0 vào plan/PR.
5. Nếu bốn điều kiện G0 đã đạt, dùng SHA tích hợp thực tế trên `origin/dev` và tiếp tục theo dependency hiện hành. Nếu chưa đạt, chỉ chuẩn bị phần độc lập/mock được ghi rõ; không merge implementation.

Approved design heads API `db8afcdc382ad76f56c77148489197d221c6cc3a`, DB `9c14262bdf61e4de7f0cc939993cd587228329c2`, MQ `7bbb34c17ef2bef253bf4a1bdb2187a4d8a00bbf` chỉ dùng để đối chiếu nội dung; không dùng các SHA riêng này như integrated dev SHA.

Năm trạng thái không đồng nghĩa: nội dung được reviewer chấp nhận; GitHub review `APPROVED`; PR đã merge; source đã triển khai; chức năng đã nghiệm thu runtime.

## 4. Team Ownership

### Linh — Order & Saga (`nguyenthihuyenlinh236`)

Authentication/authorization, Order API/migration/State Machine, Saga persistence, Durable Intent, Gate/Evidence, Orchestrator, TTL, retry/reconciliation/recovery, system resilience test và quản lý Project Sync (#79). Linh chịu trách nhiệm evidence kỹ thuật Order/Saga cho O09.

### Lan Anh — Inventory & Payment (`nguyenlananh290605-sudo`)

Inventory, Commit/Undo, Inventory Gate/Closure, Payment, mock account, Obligation/Attempts/ledger, Capture/Refund, Payment Gate/Closure, component contract tests, fault injection và tổng hợp observability/Recovery Runbook (O09 #52).

### Hà — Frontend & Messaging (`vuha410`)

UI/UX, frontend, RabbitMQ topology, Outbox Publisher, Notification Inbox/Task/Quarantine/worker/recovery, Happy Path integration, E2E/demo, retention/replay, Change Request evidence và CI/CD delivery workflow/versioning (O10 #69).

Không làm thay issue của owner khác. Khi interface, schema hoặc file dùng chung thuộc owner khác, ghi dependency, đề xuất thay đổi và phối hợp trước khi sửa. O10 sở hữu delivery workflow và `infra/cd`; H04 vẫn sở hữu Compose/infra gốc, RabbitMQ topology, durable volume và readiness. O10 chỉ dùng overlay additive và phải phối hợp H04, không sửa hoặc chiếm ownership hạ tầng gốc.

## 5. Canonical Issue Registry

| ID | Issue | Owner | Nội dung |
|---|---|---|---|
| O01 | [#48](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/48) | Linh | Session, CSRF và xác thực service |
| O02 | [#26](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/26) | Linh | Create/Get Order, Catalog và Consent |
| O03 | [#27](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/27) | Linh | Migration và State Machine |
| O04 | [#49](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/49) | Linh | Durable Intent, Gate và Evidence |
| O05 | [#45](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/45) | Linh | Saga Orchestrator và Happy Path |
| O06 | [#50](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/50) | Linh | TTL Worker và Compensation |
| O07 | [#51](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/51) | Linh | Retry, Reconciliation và Recovery |
| O08 | [#33](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/33) | Linh | Resilience Testing |
| O09 | [#52](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/52) | Lan Anh | Observability và Recovery Runbook |
| O10 | [#69](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/69) | Hà | CI/CD pipeline và quản lý phiên bản triển khai |
| A01 | [#53](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/53) | Lan Anh | Commit và Undo Commit |
| A02 | [#54](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/54) | Lan Anh | Inventory Gate và Closure |
| A03 | [#55](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/55) | Lan Anh | Mock Account, Obligation và Ledger |
| A04 | [#30](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/30) | Lan Anh | Capture và Multiple Attempts |
| A05 | [#31](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/31) | Lan Anh | Refund |
| A06 | [#56](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/56) | Lan Anh | Payment Gate, Closure và Evidence |
| A07 | [#57](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/57) | Lan Anh | Contract và Invariant Tests |
| A08 | [#58](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/58) | Lan Anh | Fault Injection |
| H01 | [#59](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/59) | Hà | User Flow và Wireframe |
| H02 | [#60](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/60) | Hà | Frontend Login, Catalog và Cart |
| H03 | [#61](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/61) | Hà | Checkout, Order Status và Retry |
| H04 | [#62](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/62) | Hà | RabbitMQ Topology |
| H05 | [#63](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/63) | Hà | Transactional Outbox Publisher |
| H06 | [#64](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64) | Hà | Notification Inbox, Task và Quarantine |
| H07 | [#65](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65) | Hà | Notification Worker và Recovery |
| H08 | [#32](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/32) | Hà | Happy Path Integration Testing |
| H09 | [#66](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66) | Hà | E2E, Demo và bàn giao |
| H10 | [#67](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67) | Hà | Retention, Replay và Change Request |

Bảng chỉ giải mã backlog ID và owner; description GitHub mới là scope/AC chi tiết.

Điều chỉnh ownership 10/12/2026: O09 (#52) → Lan Anh; O10 (#69) → Hà. Giữ nguyên backlog ID, dependency, scope và AC. #79 vẫn thuộc Linh theo assignee hiện tại. Mỗi owner cung cấp evidence/log/metric của module mình; O09 tổng hợp, O08 vẫn do Linh phụ trách, H08/H09 vẫn do Hà phụ trách. Chuyển owner không tự cấp READY hay bỏ HOLD; checkpoint/branch hiện có chỉ tiếp quản sau khi xác minh writer đã dừng và WIP §17.2 còn slot. Reviewer độc lập có chuyên môn tương ứng; không tự approve công việc của mình.

## 6. Complete Dependency Matrix

Loại: **H** hard trước tích hợp; **P** partial/checkpoint; **S** soft song song; **A** acceptance trước đóng issue. Dependency luôn trỏ tới **deliverable/checkpoint được nêu**, không mặc định yêu cầu issue nguồn phải đóng. G0 là hard gate chung cho merge implementation; trước G0 chỉ làm phần độc lập/mock được ghi rõ.

| Issue | Dependency và loại | Điều kiện cần đáp ứng | Phần có thể làm độc lập / checkpoint nghiệm thu |
|---|---|---|---|
| O01 #48 Session/CSRF/service auth | P O03 schema; A O02 ownership; S A02/A06/H06/H07 | Contract auth/service identity; principal schema phối hợp O03 | Security config/test fixture; đóng khi O02 ownership và internal auth integration có evidence |
| O02 #26 Create/Get/Catalog | H O01 public auth; P O03 columns; P O05 retry view | Principal, pricing/consent schema và owner-before-replay | DTO/catalog/replay regression; migration chỉ qua O03 |
| O03 #27 Migration/State Machine | P O02/O04 schema consumers; P H05 Outbox interface | Owner duy nhất Order migration; fresh+upgrade; canonical claim/terminal+Outbox | Thiết kế/migration primitives độc lập; acceptance cần contract baseline và integration consumers |
| O04 #49 Intent/Gate/Evidence | H O03 primitives; P A02/A06 Forward Gate clients; P O05/O06/O07 | Intent/authority commit, Gate endpoint và evidence protocol | Bàn giao Gate authority/server/fixture trước; A02/A06 tích hợp Forward Gate; full Closure là checkpoint sau, không chờ đóng chéo issue |
| O05 #45 Orchestrator/HP | H O01–O04; H A01/A04; H Forward Gate A02/A06 | Reserve→Capture→Commit→Confirm, Gate thật, trusted evidence | HTTP clients/mock fixture được làm sớm; HP1 không nghiệm thu bằng mock/bypass |
| O06 #50 TTL/Compensation | H O03; P O04/O07; H full A02/A05/A06 | Claim/closure/checklist, Cancel/Undo/Refund effects đã bảo vệ | Worker/state plan độc lập; acceptance cần full closure và compensation integration |
| O07 #51 Retry/Recovery | H O03/O04; P O06; P H10 policy | Durable schedules, lease/takeover, closure và operator audit | Scheduler primitives/test profile; late refund acceptance cần A05/A06/O06 |
| O08 #33 Resilience tests | A O05–O07; A A07; P A08 fault fixtures; A H05–H08 | 46 AC/MQ evidence, real services/DB/broker, race/restart | Nhận hooks/fixtures A08 để chạy; trả runtime evidence cho A08/O09/H09, không chờ A08 đóng issue |
| O09 #52 Observability/Runbook | A O08 evidence; P H10 policy; P H09 demo result; S mọi owner metrics | Final SHA/evidence, policy, runbook scenarios | Bàn giao README/runbook chạy được cho H09 trước; nhận demo result để tổng hợp cuối, không chờ H09 đóng issue |
| O10 #69 CI/CD/versioning | P H04 Compose/infra interface; checkpoint 2: H O05 HP1, H H03/H06/H07 và A H08/O08; P O09/H09 handoff | Checkpoint 1: Maven verify, image ba backend service, Docker health smoke, PR không publish; checkpoint 2: Notification/Frontend/full-stack, release manifest và evidence sau bàn giao | Checkpoint 1 được chuẩn bị độc lập trước G0 nhưng không merge implementation; checkpoint 2 chờ đúng deliverable, không chờ issue đóng và không làm thay owner |
| A01 #53 Commit/Undo | P A02 Forward Gate wiring; schema Inventory owned A | Domain/migration/journal, stock invariant | Bàn giao pure domain/schema checkpoint trước; A02 nối Gate sau; endpoint effect fail closed đến Forward Gate, không chờ đóng chéo issue |
| A02 #54 Inventory Gate/Closure | H O04 Gate authority checkpoint; P A01 domain checkpoint; P O01 auth | Forward Reserve/Commit Gate trước HP1; full closure trước M2/RP | Merge slice an toàn theo checkpoint; dùng `Refs` khi chưa đủ DoD, chỉ `Closes` khi toàn bộ issue hoàn tất |
| A03 #55 Account/Obligation/Ledger | P A04/A05/A06 | Append-only Payment schema, lock order, unique debit/credit | Schema/repository/race tests độc lập; consumers phối hợp, không migration trùng |
| A04 #30 Capture/Attempts | H A03; H A06 Forward Capture Gate checkpoint; P O05 Attempt authority | Canonical Capture, real debit, one debit/obligation | Bàn giao domain/query checkpoint và stub test trước; HP1 chỉ khi Forward Gate và Order Attempt thật |
| A05 #31 Refund | H A03; H A06 Refund Gate checkpoint; P O06/O07 | Full credit đúng successful Capture; FAILED final manual | Bàn giao domain/query checkpoint trước; effect endpoint không bật nếu chưa Gate; full Closure nghiệm thu sau |
| A06 #56 Payment Gate/Closure | H O04 Gate authority checkpoint; P A03/A04/A05 domain checkpoints; P O01 auth | Capture Forward Gate trước HP1; Refund Gate/full closure trước M2 | Tích hợp Forward Gate từ checkpoint domain; merge slice an toàn bằng `Refs`; không chờ A04/A05 đóng issue |
| A07 #57 Contract/Invariant tests | A A01–A06 | Fresh/upgrade PostgreSQL, replay/race/rollback | Test skeleton sớm; report component thật cho O08 |
| A08 #58 Fault injection | P A01–A06; P O08 runtime evidence | Hook đúng transaction boundary, disabled mặc định | Bàn giao hooks/fixtures cho O08 trước; nhận evidence sau khi O08 chạy, không chờ O08 đóng issue |
| H01 #59 User flow/Wireframe | S O02/O05/A contracts | State/API mapping được owner review | Làm ngay từ approved contract; không giả backend đã tồn tại |
| H02 #60 Frontend auth/catalog/cart | P H01; H O01/O02 cho integration | Same-origin/CSRF/catalog contract | Frontend + mock contract độc lập; mock không phải integration |
| H03 #61 Checkout/status/retry | H H01/H02; H O02/O05; P H07 read contract | canRetryPayment/consent/status từ backend | UI/mock/network tests; E2E chỉ backend thật |
| H04 #62 RabbitMQ topology | P H06 Notification DB/role; S H05/H06 | Version pin, exact topology, durable volume/readiness | Provision config sớm; MQ acceptance với publisher/consumer thật |
| H05 #63 Outbox Publisher | H O03 Outbox schema; H H04 topology; P H06 fixtures | Canonical immutable envelope, confirms/returns/lease | Publisher repository tests; broker acceptance sau topology/schema |
| H06 #64 Inbox/Task/Quarantine | P H04 infra; P H07 task schema; P H10 policy checkpoint; H canonical event | Notification migration, ACK after Inbox+Tasks, durable quarantine | Module/schema/consumer song song; cleanup chỉ theo policy đã duyệt, không chờ H10 final evidence |
| H07 #65 Task Worker/Recovery | H H06 schema checkpoint; P H03 read need; P H10 policy checkpoint | Durable task claim/retry/provider identity | Worker tests sau task schema; cleanup/replay theo policy checkpoint, không chờ H10 đóng issue |
| H08 #32 Happy Path integration | H O05 + A Forward Gates; H H04–H07 cho HP2 | HP1 HTTP thật/Gate thật; HP2 terminal event→Task | Harness/scaffold sớm; mock/health-only không phải pass |
| H09 #66 E2E/Demo | H H02/H03/H08; P O09 runnable runbook; A O08 evidence; P H10 policy | Clean run, real backend, final evidence/SHA | Chạy từ README/runbook checkpoint O09; trả demo result cho O09 tổng hợp, không chờ O09 đóng issue |
| H10 #67 Retention/Replay/CR | S mọi owner; P H06/H07 implementation evidence; A O08/O09 final evidence | Policy checkpoint được duyệt trước cleanup; safe replay/audit | Tách policy decision sớm cho H06/H07 khỏi final evidence cuối dự án; không tạo vòng chờ đóng issue |

### 6.1 Checkpoint và cycle review

- Không có vòng chờ bắt buộc khi graph được dựng bằng deliverable/checkpoint thay vì trạng thái đóng issue. Partial slice chỉ ghi `Refs #...`; chỉ dùng `Closes #...` khi toàn bộ DoD của issue đó đã đạt.
- O09 bàn giao README/runbook đủ chạy → H09 chạy demo → H09 trả kết quả → O09 tổng hợp cuối. Hai issue không chờ nhau đóng.
- A08 bàn giao fault hooks/fixtures → O08 chạy system tests → O08 trả runtime evidence. Evidence có thể hoàn thiện acceptance A08 nhưng không tạo cạnh chờ đóng O08↔A08.
- H10 bàn giao policy decision checkpoint trước cleanup cho H06/H07; implementation/runtime evidence quay lại H10 để tổng hợp cuối. O08/O09 chỉ phụ thuộc final evidence cần thiết, không chặn policy checkpoint.
- O04 bàn giao Gate authority/server/fixture → A02/A06 hoàn thành Forward Gate → O05/H08 chạy HP1; full Closure tiếp tục trước M2/resilience. Đây là các checkpoint tách biệt, không phải vòng đóng O04↔A02/A06.
- A01 bàn giao domain/schema → A02 nối Forward Gate → integration evidence quay lại acceptance. A04/A05 bàn giao domain Payment → A06 nối Forward Capture/Refund Gate → full Closure; effect endpoint luôn fail closed đến đúng Gate checkpoint.
- H04 provision broker/role và H06 xây schema/module song song bằng interface đã thống nhất; acceptance cần chạy chung, không bên nào tự tuyên bố dependency hoàn thành.
- Forward Inventory/Payment Gate là hard checkpoint trước HP1. Full Closure có thể bàn giao sau Forward checkpoint nhưng phải xong trước resilience/compensation acceptance.
- O03 phải thống nhất Outbox schema trước H05 integration. Frontend được dùng mock contract trước backend nhưng phải ghi mock; mock không phải runtime evidence.
- O10 checkpoint 1 build/test/đóng gói ba backend service và dùng overlay trên Compose gốc của H04; H04 không phụ thuộc O10 để hoàn thành hạ tầng gốc. O10 checkpoint 2 nhận HP1, Notification, Frontend và evidence O08/H08 rồi bàn giao manifest/runbook cho O09/H09; không có cạnh ngược buộc O08/O09/H04/H08/H09 chờ O10 đóng issue.
- **Maven CI** là compile/test/verify source; **Docker smoke test** là build image và kiểm health HTTP tạm thời, không chứng minh HP1/HP2. **GHCR publishing** chỉ được xác nhận khi workflow trên `dev` thực sự push image theo SHA và lưu digest. **Continuous Delivery** tạo artifact có thể phát hành và ephemeral verification; **Continuous Deployment** tự động triển khai vào môi trường đích. Không tuyên bố GHCR đã publish hoặc production đã deploy nếu chưa có log/evidence tương ứng.

## 7. Mandatory Pre-Implementation Workflow

Trước khi viết code:

1. Đọc file này và toàn bộ issue được giao.
2. Xác định owner, scope, AC và file ownership.
3. Đọc tài liệu nguồn liên quan.
4. Kiểm tra G0 và từng dependency/checkpoint trên GitHub/branch thật.
5. Kiểm tra source, migration và test hiện tại; xác định phần tái sử dụng.
6. Lập plan và mapping `FR/BR/ADR/AC → field/guard → code/test`.
7. Liệt kê blocker, mâu thuẫn và quyết định chưa xác nhận.
8. Chỉ triển khai đúng scope issue.

Khi dependency chưa đáp ứng: chỉ làm phần độc lập; không viết thay owner; không thêm production/demo bypass; mock phải được gắn nhãn; phần integration/acceptance phải báo BLOCKED.

## 8. Non-Negotiable Business and Architecture Invariants

Nguồn rút gọn: BA `03/06/07`, Architecture `09/10/12/17`, contract `14/15/16`. Khi trích dẫn trong PR phải ghi ID/mục cụ thể của bản baseline tích hợp.

- Không Confirm khi DB clock `>= expireAt` (D-06; 09 Order; 17 DB clock).
- Confirm chỉ sau Capture SUCCEEDED và Inventory COMMITTED đã xác minh; luồng chính Reserve→Capture→Commit→Confirm (ADR-SYNC-01/17; 10; AC-03).
- Capture UNKNOWN chặn expiry claim và phải giữ Reservation để reconciliation xác minh kết quả (ADR-SYNC-02; D-04/D-06; 09/17; AC-05/06).
- Capture IN_PROGRESS có thể được claim để tiếp tục kiểm tra/takeover hợp lệ, nhưng chưa được bù trừ hoặc chốt terminal đến khi có evidence cuối (ADR-SYNC-03; D-04/D-06; 09/17; AC-05/06).
- Timeout, mất response và HTTP 404 không chứng minh no-effect (BR recovery; ADR-SYNC-03; 17 Closure).
- Không mở Attempt mới khi current Attempt UNKNOWN/IN_PROGRESS; business retry chỉ khi NO_DEBIT, retryable, owner/consent/TTL/Reservation guard hợp lệ (ADR-SYNC-13/14/15/16; 10; AC-04/05).
- Một Payment Obligation có tối đa một successful debit. Refund toàn phần đúng successful Capture và không credit trùng (D-02/D-05; 09/15; AC-07/10).
- Refund FAILED final chuyển manual intervention; không tạo key v2 để né kết quả (D-05/D-14; 10/17).
- Reservation COMMITTED không bị Release/Cancel thông thường; Undo chỉ với compensation authority hợp lệ và không sau CONFIRMED (ADR-SYNC-01/17; 09/10; AC-10/13).
- Closure/tombstone tranh cùng business lock với effect; unresolved không được ghi NO_EFFECT (ADR-SYNC-03; 15/17).
- Stable business identity/key/hash không đổi qua retry/takeover; generation/token là fencing, không phải idempotency identity (ADR-SYNC-02/04; 14/17).
- Saga là canonical authority. Worker stale không dispatch/chốt state; evidence đúng identity từ worker cũ vẫn được intake nhưng không cấp orchestration authority (ADR-SYNC-02/05; 17).
- Gate ACCEPTED chỉ cho đúng invocation/target transaction; transaction mới cần invocation mới. Gate timeout/lost response fail closed và rollback effect local (ADR-SYNC-02; 14/17; AC-09/13).
- Terminal Order bất biến. Late Capture sau EXPIRED chỉ mở lại Saga obligation để Refund, không mở Order hoặc phát terminal event thứ hai (D-14; 09/10).
- Terminal transition và Outbox cùng transaction; rollback một phần là cấm (D-09; 15; AC-08.1).
- RabbitMQ chỉ dùng ba terminal domain events; Saga commands vẫn qua HTTP (D-02/D-10; 14/16).
- Inbox và toàn bộ Notification Task dự kiến commit trước ACK. Notification failure không rollback Order (D-10; 15/16; AC-08.3/08.4).
- Replay/reconciliation không gia hạn TTL. Không đưa tham số cá nhân hóa vào dự án chung; Q-04/Q-05/Q-06/Q-13 và các ngưỡng chưa duyệt phải giữ TBD/configuration theo quyết định nhóm (ADR-SYNC-11; D-06; 06 open questions; H10).
- Không cross-DB FK/query runtime; mỗi service chỉ sở hữu DB của mình (Database Design 15 §2–3).
- Auth/ownership phải kiểm trước idempotency replay; không tin client `customerId`, `accountId`, amount hoặc quyền (ADR-SYNC-14; 14).

Không bổ sung invariant nghiệp vụ mới trong code. Nếu nguồn không đủ rõ, dùng Change Request.

### 8.1 Coverage 19 ADR-SYNC

Mỗi hàng tách **quyết định nghiệp vụ gốc** trong BA 06 khỏi **cơ chế kỹ thuật** mà Architecture dùng để thực thi; chi tiết kỹ thuật không được nâng thành nghiệp vụ mới.

| ADR | Quyết định nghiệp vụ gốc (BA 06) | Chi tiết Architecture triển khai quyết định | Nguồn |
|---|---|---|---|
| ADR-SYNC-01 | Transition/clock phải có điều kiện đúng và Commit phải được bảo vệ | Conditional update theo DB clock; Commit guard trước Confirm | D-01; 09; 17 |
| ADR-SYNC-02 | Không được expiry khi Capture còn UNKNOWN; phải giữ Reservation để xác minh | Durable Intent, Gate, business lock và closure/tombstone khi command có thể đã gửi | D-01/D-04/D-06; 09/17 |
| ADR-SYNC-03 | IN_PROGRESS có thể được claim nhưng chưa được bù trừ/chốt terminal | Claim/takeover có fencing; compensation và terminal guard chờ final evidence | D-01/D-04/D-06; 09/17 |
| ADR-SYNC-04 | Mất response/404 không chứng minh Reserve không có effect | Cancel/closure và evidence xác minh kết quả trước khi đóng | D-01.5/D-06; 17 |
| ADR-SYNC-05 | Nhánh failure/expiry/compensation đã thắng phải được giữ | Persist branch/generation và kiểm tra lại guard xuyên recovery | D-03.2/D-06; 09/10 |
| ADR-SYNC-06 | Late Refund chỉ mở lại nghĩa vụ Saga của EXPIRED; Order không reopen | Reconciliation state/guard riêng cho late Capture và Refund | D-05/Q-02; 09/10 |
| ADR-SYNC-07 | Refund final failure cần manual intervention, không retry né kết quả | Stable operation key, audit và trạng thái COMPENSATION_FAILED | D-05/Q-02; 10/12 |
| ADR-SYNC-08 | Refund toàn phần phải gắn đúng successful Capture | Capture reference, amount invariant và duplicate-credit guard | D-05/Q-02; 10/12 |
| ADR-SYNC-09 | Orchestration dùng HTTP; chỉ ba terminal domain event; terminal atomic với event | Outbox cùng transaction và immutable terminal envelope | D-09; 09/10/11 |
| ADR-SYNC-10 | Retry/recovery schedule phải bền vững qua crash | Persist due time/counter/lease; restart không reset ngân sách D-03/D-04/D-06 | D-03/D-04/D-06; 10/17 |
| ADR-SYNC-11 | Ngưỡng còn mở không được biến thành yêu cầu chung đã chốt | Giữ TBD/configuration; không đưa tham số cá nhân hóa vào dự án chung | Q-04..Q-06/Q-13; 06; 12 |
| ADR-SYNC-12 | Notification phải chống duplicate và không mất công việc sau ACK | Inbox+Task atomic; conflict/quarantine và task recovery bền vững | D-02/D-10; 09/10/11/16 |
| ADR-SYNC-13 | Capture FAILED retryable chỉ cho business retry khi xác nhận NO_DEBIT | Attempt mới, stable obligation và guard retry/TTL/Reservation | D-12/DT-PAYMENT; 09/10 |
| ADR-SYNC-14 | Principal/owner/consent phải từ nguồn tin cậy | Session/service auth, ownership-before-replay và không tin identity client | D-11/Q-09; 10/12/14 |
| ADR-SYNC-15 | Attempt đầu tự động; Attempt sau do owner yêu cầu; Create bất đồng bộ | Attempt authority, request/replay distinction và API flow | D-07/D-11; 10/11 |
| ADR-SYNC-16 | Nhiều Attempt thuộc một Obligation nhưng tối đa một debit | Unique debit invariant, attempt ledger và lock ordering | D-02/D-12; 09/10/17 |
| ADR-SYNC-17 | Commit trước Confirm; Undo là operation riêng có thẩm quyền | Forward Commit Gate, Confirm guard và Undo invocation riêng | D-13/Q-12/DT-INVENTORY; 09/10/11 |
| ADR-SYNC-18 | Operator/reconciliation phải dựa trên evidence, role và audit | Protected operator API/runbook và evidence intake có trace | D-14/Q-02/DT-RECOVERY; 10/12/14 |
| ADR-SYNC-19 | Notification dùng kênh nội bộ/mock và phục hồi task bền vững | Inbox/Task/Quarantine, worker retry và provider recovery; không áp dụng cho Payment auth/retry | D-10/Q-11; 10/11/12/16 |

## 9. Implementation Rules

- Mở rộng code hiện tại; không rewrite service hoặc xóa test/chức năng hợp lệ để đơn giản hóa.
- Không tự đổi public/internal contract, tạo API/schema cạnh tranh hoặc truy cập DB service khác.
- Không tin identity/account/amount/quyền từ client trái contract; kiểm ownership trước replay.
- Retry, TTL, lease, retention là cấu hình; không hard-code hoặc dùng `sleep` thay durable scheduling.
- Không dùng in-memory state làm nguồn chân lý Saga.
- Không commit/log secret, session, credential, raw PII hoặc payment-sensitive data.
- Tuân transaction boundary và lock ordering; network I/O ngoài transaction trừ Gate ngoại lệ đã thiết kế.

## 10. Database Migration Rules

- Migration append-only; không sửa file/checksum đã áp dụng hoặc drop dữ liệu để né lỗi.
- Version mới hợp lệ; test database fresh và upgrade có dữ liệu.
- Bảo toàn idempotency record, operation journal, evidence, Outbox/Inbox và legacy replay.
- Không tạo hai nguồn authority. Kiểm PK/FK nội bộ/UNIQUE/CHECK/index/nullability và constraint cạnh tranh.
- Concurrency liên quan phải kiểm bằng PostgreSQL thật; SQLite/mock không phải acceptance evidence.
- O03 sở hữu Order migration; A sở hữu Inventory/Payment; H06 sở hữu Notification. Phối hợp trước khi nhiều issue chạm cùng schema.

## 11. Testing and Verification Rules

Chọn theo scope: unit, component integration, contract, cross-service, concurrency, fault injection, restart/recovery, regression và E2E. Dẫn chiếu 46 Acceptance Criteria trong file 12 và MQ-01–MQ-16 trong file 16.

- Không sửa assertion để hợp thức hóa code sai; không báo PASS nếu chưa chạy.
- Phân biệt: test đã viết/chạy/pass/fail/skipped/chưa chạy; mock verification; runtime verification.
- Ghi command, config, seed, SHA, expected/actual và artifact. CI xanh không thay runtime evidence.
- Tuân ngưỡng replay/race/recovery đã duyệt. Performance/retention/uptime/MTTR chưa chốt phải ghi TBD/pending decision.

## 12. Git and Pull Request Workflow

**Không làm trực tiếp trên `main` hoặc `dev`.**

1. Fetch origin, kiểm tra G0 và `origin/dev`. Với implementation, hoàn thành preflight và plan theo §17 trước khi sửa source hoặc migration.
2. Tạo branch riêng từ `origin/dev` mới nhất.
3. Chỉ sửa scope issue; commit theo đơn vị có ý nghĩa.
4. Chạy test liên quan và push branch. Với implementation, mở Draft PR vào `dev` sau commit có ý nghĩa đầu tiên theo §17.5.
5. Link issue, chọn reviewer, xử lý review, kiểm CI và chờ merge theo quy trình.

Không force-push/rebase branch dùng chung, tự approve/merge, đổi assignee, đóng issue khi chưa DoD, tạo commit rỗng/artificial hoặc ghi đè teammate. Dùng `Refs #...` cho WIP; chỉ `Closes #...` khi toàn bộ DoD đạt.

## 13. Change Request Workflow

Khi tài liệu/code/schema/API mâu thuẫn: ghi file/mục/dòng; trích hai quy định; phân tích tác động; đưa phương án; liệt kê issue/service/test ảnh hưởng; báo owner/leader; chờ quyết định trước khi đổi baseline. Không sửa BA/ADR/AC để hợp thức hóa code. Có thể tiếp tục phần độc lập.

## 14. Definition of Done

Issue chỉ hoàn thành khi scope và AC được kiểm chứng; code tuân baseline; hard/acceptance dependencies đạt; migration hợp lệ; test/regression pass; không còn blocker nghiêm trọng; evidence tái lập được; PR được review và CI pass; owner hiểu và giải thích implementation. PR merge hoặc CI xanh riêng lẻ không đồng nghĩa issue đã nghiệm thu.

## 15. Daily Progress and Implementation Handoff

```text
Source issue:
Backlog ID:
Owner:
Checkpoint:
Branch:
Base SHA:
Current HEAD / deliverable commit SHA:
Integrated dev SHA (nếu đã merge):
Deliverable:
Contract/schema version:
Completed / In progress / Not started:
Documents consulted:
Acceptance Criteria covered:
Files changed:
Migrations:
Commits:
Tests executed / results / not executed:
Dependency status / deliverable đã đáp ứng:
Known limitations:
Downstream issues:
Issue/checkpoint đề nghị READY:
Blockers:
Decisions requiring approval:
Next steps:
PR:
```

Khi gần hết usage hoặc môi trường có nguy cơ restart: dừng mở rộng, kiểm `git status`, lưu checkpoint có ý nghĩa, push thay đổi hợp lệ, ghi DONE/IN PROGRESS/NOT STARTED và SHA; không tuyên bố hoàn thành giả.

## 16. Human and AI Responsibility

Owner chịu trách nhiệm implementation của mình. AI hỗ trợ phân tích/code/test/review nhưng không thay xác minh của owner và không được tạo bằng chứng test, commit hay runtime không tồn tại. Mỗi thành viên phải hiểu nghiệp vụ, transaction, concurrency, failure modes và phần code mình bàn giao.

## 17. Implementation Control Policy

Policy này hướng dẫn cách cấp quyền và bàn giao từng checkpoint. AGENTS.md và status label ghi nhận quyết định của nhóm. Việc cưỡng chế quyền merge trên GitHub thuộc cấu hình riêng của repository.

### 17.1 Status lifecycle

| Trạng thái | Ý nghĩa |
|---|---|
| Không có status label | BACKLOG, chưa được phép triển khai |
| `status:ready` | Nhóm trưởng hoặc người được ủy quyền đã cho phép bắt đầu trong phạm vi xác định |
| `status:in-progress` | Đang thực hiện checkpoint đã được duyệt |
| `status:blocked` | Không thể tiếp tục do dependency hoặc blocker |
| `status:review` | Có deliverable cần review |
| `status:integrating` | Đang tích hợp hoặc kiểm thử xuyên service |
| Closed | Toàn bộ Definition of Done đã đạt |

Mỗi issue mở có tối đa một status label. Assignee không tự có quyền bắt đầu. Chỉ nhóm trưởng hoặc người được ủy quyền xác nhận READY; agent không tự gắn READY cho issue của mình. Thành viên chuyển READY sang IN-PROGRESS khi bắt đầu thực sự. Khi gặp blocker, ghi nguyên nhân và chuyển BLOCKED. Sau khi giải quyết, xác minh lại dependency và chờ xác nhận trước khi tiếp tục. Label không thay bằng chứng dependency. Nếu không truy cập được GitHub để xác minh label hoặc trạng thái issue, báo BLOCKER. Agent không tự đóng issue, approve hoặc merge PR.

### 17.2 WIP theo assignee

Tối đa hai issue hoạt động trên toàn bộ agent và session của cùng một assignee. Tính `status:in-progress`, `status:integrating` và `status:review` nếu assignee còn sửa hoặc kiểm thử. Issue BLOCKED hoặc đang chờ reviewer hoàn toàn vẫn phải được theo dõi nhưng không chiếm slot hoạt động.

Ưu tiên một issue chính trên critical path. Issue thứ hai phải độc lập hoặc đã nhận đủ dependency cho checkpoint. Giải phóng một slot trước khi bắt đầu issue thứ ba. Không chuyển label giả hoặc chia branch để né giới hạn. Ngoại lệ do nhóm trưởng xác nhận, kèm phạm vi và lý do.

**Ngoại lệ WIP theo [quyết định 23/12/2026](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7960811533):** tối đa 3 issue hoạt động trên mỗi assignee đến hết 25/12/2026 (giờ Việt Nam), tính chung mọi agent, tài khoản và session. Từ 00:00 ngày 26/12/2026, trở lại tối đa 2 issue. Chỉ bắt đầu khi đủ dependency của checkpoint, không chồng file, branch hoặc writer. Giữ nguyên scoped GO, ownership, independent review, CI, HOLD/FROZEN và quyền approve/merge.

**Ưu tiên nghiệm thu – chính sách thường trực**

Theo [quyết định 7957239489](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7957239489) và [quyết định 7960792871](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7960792871), áp dụng đến khi nhóm trưởng thay thế.

- Ưu tiên HP1, HP2, các fault scenario đã cam kết, recovery, data consistency, evidence và offline rehearsal trên baseline tích hợp. Số lượng issue đóng không phải release gate độc lập.
- Hoãn cải tiến ngoài phạm vi nghiệm thu bắt buộc. Ưu tiên xử lý finding ảnh hưởng correctness, contract, reliability hoặc acceptance.
- Reuse evidence khi đúng provenance, phạm vi và baseline hoặc có impact assessment phù hợp. Gộp regression và acceptance khi có thể, tránh chạy lại test đã đạt nếu không có finding hoặc thay đổi liên quan.
- Không xin lại GO khi phạm vi, quyền, dependency và preflight đã đạt. GO theo checkpoint không tự mở rộng sang phạm vi khác.
- Giữ đầy đủ AC, FR, NFR, DoD, invariant, independent review, CI, ownership và HOLD/FROZEN. Thay đổi phạm vi bắt buộc phải qua Change Request.
- Issue còn mở cần ghi rõ gap, owner và hành động tiếp theo. Khi mandatory acceptance đạt, freeze release candidate, rehearsal và bàn giao.

### 17.3 Preflight và implementation plan

Trước khi sửa source hoặc migration, xác minh repository, branch, working tree, HEAD và AGENTS.md trên `origin/dev`, G0 theo §3, issue ID, assignee, description, AC, label, quyền triển khai, WIP, dependency matrix và checkpoint thực tế, quyền sở hữu file/module, PR mở có thể xung đột và phạm vi được phép làm. Báo ngắn:

```text
ISSUE:
ASSIGNEE:
BASE SHA:
G0:
STATUS:
WIP:
DEPENDENCIES:
ALLOWED CHECKPOINT:
BLOCKERS:
DECISION: GO / PARTIAL GO / NO-GO
```

- **GO** cho phép thực hiện checkpoint đã xác nhận.
- **PARTIAL GO** chỉ cho phép phần độc lập đã được cho phép rõ ràng.
- **NO-GO** dừng thay đổi source/migration, báo blocker và chờ quyết định. Không tự chuyển issue.

Trước G0, chỉ chuẩn bị phần độc lập/mock có ghi nhãn và được cho phép theo §3 và §6. Merge implementation vẫn chờ G0.

Trước khi code, trình bày ngắn hiện trạng code, requirement/AC, dependency đã và chưa đáp ứng, file/module, phạm vi checkpoint, tác động migration/contract, kế hoạch test, rủi ro và deliverable bàn giao. Issue description là hướng dẫn phân rã công việc; nguồn chân lý vẫn theo §2 và baseline đã duyệt.

**READY/PARTIAL GO là quyền triển khai trong phạm vi đã xác định, không phải yêu cầu xin phép lần thứ hai.** Khi preflight đạt, thiết kế/contract rõ và dependency của checkpoint đã được xác minh, assignee lập plan ngắn, tự kiểm tra mapping và bắt đầu; ghi plan vào Issue hoặc Draft PR để truy vết. Không bắt buộc nhóm trưởng phản hồi hoặc approve từng plan.

- Với State Machine, authentication, Durable Intent, Gate, Closure, Ledger, Capture, Orchestrator, TTL, compensation hoặc recovery: bắt buộc independent technical review tập trung vào invariant, lock/transaction boundary, failure/replay và test plan trước khi sửa phần source/migration rủi ro tương ứng. Reviewer có thể là thành viên khác đủ năng lực hoặc người/AI review độc lập được nhóm trưởng ủy quyền; không bắt buộc nhóm trưởng trực tiếp review. Không tự review bằng cùng phiên thực thi. Nếu plan đã được review và phạm vi/giả định không đổi thì không yêu cầu review lại.
- Phần độc lập ít rủi ro đã được cấp quyền (ví dụ đọc code, test fixture, scaffold, mapping contract) có thể tiếp tục trong lúc review phần rủi ro; không vượt WIP, ownership hoặc giới hạn checkpoint.
- Khi phát hiện mâu thuẫn baseline, thay đổi nghiệp vụ/contract, thay đổi schema hoặc file chung ngoài quyền đã cấp, dependency thiếu, invariant chưa được giải quyết hoặc cần mở rộng scope, dừng phần bị ảnh hưởng và xin quyết định/CR hoặc phối hợp owner theo quy định. Phần độc lập không bị ảnh hưởng vẫn tiếp tục.

Quy tắc này không bỏ preflight/G0, independent review trước merge, CI, acceptance criteria, quyền merge/close, hoặc bất kỳ HOLD/NO-GO hay giới hạn checkpoint cụ thể nào. Yêu cầu review plan cũ chỉ cần đáp ứng qua reviewer độc lập được phép theo quy tắc trên, không cần thêm xác nhận cá nhân của nhóm trưởng.

### 17.4 Checkpoint, dependency và critical path

Áp dụng đúng dependency matrix §6. READY có thể giới hạn ở một checkpoint trước khi đủ dependency cho toàn issue. Ghi rõ phạm vi trong issue comment hoặc quyết định bàn giao có thể truy vết. Giữ loại dependency hiện có và xét đủ điều kiện theo deliverable. Không yêu cầu đóng toàn bộ issue nguồn hay đổi thiết kế hoặc matrix để vượt blocker. Tôn trọng ownership §4 và dùng Change Request theo §13 khi hợp đồng chưa rõ.

Trước khi sử dụng deliverable của thành viên khác, kiểm tra issue/PR nguồn, deliverable, commit SHA, branch hoặc merge commit, contract/schema version, test evidence, giới hạn và mức độ đáp ứng checkpoint kế tiếp. Mock/stub chỉ chứng minh phần được mô phỏng. Code chưa merge chỉ được dùng theo kế hoạch tích hợp đã thống nhất.

Ưu tiên các deliverable dẫn tới HP1, HP2 và nghiệm thu resilience. Chọn từng checkpoint theo dependency thực tế, thay vì chạy lần lượt theo assignee hoặc số issue. Các ví dụ sau diễn giải §6:

- O04 bàn giao Gate authority để A02/A06 nối Forward Gate. A01 bàn giao domain/schema để A02 tích hợp Gate.
- A03 bàn giao Ledger/Obligation cho phần Capture tương ứng của A04. A04/A05 bàn giao domain checkpoint cho A06.
- O05 chỉ nghiệm thu HP1 sau khi Forward Gate và các dependency thực tế đã đáp ứng.
- H10 bàn giao policy decision sớm cho H06/H07. H10 có thể tiếp tục phần final evidence sau đó.
- O10 checkpoint 1 theo dependency Compose/infra đã ghi. Checkpoint 2 chờ đúng các deliverable tại §6.

**Điều phối nước rút đến hết 23/12/2026:** cấp trước GO/PARTIAL GO có điều kiện cho checkpoint độc lập; khi dependency thực tế và preflight đạt thì thực hiện ngay, không xin lại quyền hoặc chờ đóng toàn issue nguồn. Cho phép chuẩn bị/test độc lập song song trước merge theo §17.4; không coi code chưa merge là integrated. Chính sách production TBD có thể tách checkpoint kỹ thuật fixture cô lập, default-off, không tự chốt policy hoặc mở production. Giữ focused independent review bắt buộc, có thể dùng reviewer độc lập được ủy quyền; không yêu cầu nhóm trưởng review lại plan thông thường. BLOCKED chỉ giữ phần thực sự thiếu dependency, authority, contract, invariant hoặc quyết định ngoài phạm vi; không tự bỏ HOLD/FROZEN đã ghi. Quyền approve/merge hiện hành giữ nguyên. Không tự mở checkpoint chưa được cấp quyền.

### 17.5 Draft PR, review và handoff

Theo §12, mở Draft PR vào `dev` sau commit có ý nghĩa đầu tiên trên branch riêng từ `origin/dev`. Ghi issue, checkpoint, dependency, phạm vi, kế hoạch test và blocker. Cập nhật description khi checkpoint thay đổi. Dùng `Refs` cho bàn giao một phần và `Closes` chỉ khi toàn bộ DoD đạt. Chuyển Ready for Review khi checkpoint đủ điều kiện review. Draft PR chưa được merge. Reviewer kiểm dependency và ownership cùng bằng chứng build/test.

Dùng mẫu §15 khi bàn giao. **IMPLEMENTED** nghĩa là đã có code. **INTEGRATED** nghĩa là đã tích hợp với dependency cần thiết. **VERIFIED** nghĩa là đã có evidence đạt tiêu chí nghiệm thu. Ghi rõ mức đã đạt và chỉ đề nghị READY cho downstream checkpoint đủ điều kiện. Quyền xác nhận vẫn theo §17.1.

### 17.6 Đề xuất D1 sau G0

Các checkpoint đề xuất gồm #48 (O01 Authentication), #27 (O03 Migration và State Machine), #53 (A01 Commit/Undo Commit), #59 (H01 User flow/wireframe), #62 (H04 RabbitMQ topology) và #67 (H10, chỉ xác nhận policy/BA questions). Trước khi gắn READY, nhóm trưởng xác nhận G0, điều kiện từng checkpoint và WIP. Danh sách này chỉ dùng để đề nghị.
