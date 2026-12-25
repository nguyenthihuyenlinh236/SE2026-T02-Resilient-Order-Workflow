# Architecture and Acceptance Criteria

Thư mục này lưu các tài liệu mô tả thiết kế kiến trúc và tiêu chí nghiệm thu cho hệ thống **APP-08 – Resilient Order Workflow**.

Tài liệu tập trung vào cách các thành phần phối hợp để xử lý đơn hàng phân tán an toàn, duy trì tính nhất quán và phục hồi khi một thành phần hoặc bước tích hợp gặp lỗi.

## Danh mục tài liệu

| File | Nội dung |
|---|---|
| [09-state-machine.md](09-state-machine.md) | Máy trạng thái Order và các điều kiện chuyển trạng thái |
| [10-saga-workflow-and-compensation.md](10-saga-workflow-and-compensation.md) | Luồng Saga, các bước xử lý, retry và compensation |
| [11-sequence-diagrams.md](11-sequence-diagrams.md) | Biểu đồ tuần tự mô tả tương tác giữa các service và các nhánh lỗi |
| [12-acceptance-criteria.md](12-acceptance-criteria.md) | Acceptance Criteria theo Given–When–Then, liên kết với Use Case và yêu cầu |
| [14-api-event-contract.md](14-api-event-contract.md) | API, command, domain event, request/response, lỗi, timeout, idempotency và quy tắc schema |
| [15-database-design.md](15-database-design.md) | Thiết kế dữ liệu Order/Saga, Payment, Inventory và Notification; transaction boundary, ràng buộc, migration và recovery (#21) |
| [16-rabbitmq-design.md](16-rabbitmq-design.md) | RabbitMQ topology, HTTP/event boundary, ACK, Outbox/Inbox, retry nền và phục hồi (#24) |
| [phase2-content-preservation-report.md](phase2-content-preservation-report.md) | Đối chiếu toàn bộ section quan trọng của BASE và cách xử lý P2-F01–P2-F07 |
| [phase2-legacy-id-traceability.md](phase2-legacy-id-traceability.md) | Migration mapping từng mã INV, SW, SM, P, R, V, O và N từ BASE sang thiết kế mới |

## Thiết kế phục hồi Saga

- [17-saga-persistence-and-recovery.md](17-saga-persistence-and-recovery.md): dữ liệu lưu bền vững, transaction boundary, claim/lease, ma trận crash và các quyết định cần thống nhất của Issue #22.

## Phạm vi kiến trúc

Các thành phần và cơ chế được mô tả trong nhóm tài liệu này gồm:

- **Order Service:** điều phối vòng đời đơn hàng và Saga.
- **Inventory Service:** kiểm tra tồn kho, tạo và giải phóng reservation.
- **Payment Service:** mô phỏng thanh toán, truy vấn kết quả và hỗ trợ đối soát.
- **Notification Service:** gửi thông báo về kết quả xử lý.
- **Saga Pattern:** điều phối quy trình nhiều bước và xử lý nhánh thất bại.
- **Outbox Pattern:** bảo đảm sự kiện được ghi nhận bền vững trước khi phát.
- **Idempotency:** ngăn tác dụng phụ lặp khi retry hoặc nhận message trùng.
- **Order Expiration / TTL:** phát hiện đơn quá hạn và kích hoạt nhánh xử lý, giải phóng reservation khi đủ điều kiện.

## Nguyên tắc đọc tài liệu

1. Đọc `09-state-machine.md` để hiểu trạng thái Order và các bất biến chuyển trạng thái.
2. Đọc `10-saga-workflow-and-compensation.md` để hiểu trình tự xử lý, retry, đối soát và bù trừ.
3. Đọc `11-sequence-diagrams.md` để theo dõi tương tác giữa các thành phần trong luồng thành công và luồng lỗi.
4. Đọc `12-acceptance-criteria.md` để kiểm tra cách các yêu cầu được chuyển thành điều kiện nghiệm thu có thể xác minh.

## Quy ước

- `UNKNOWN` không đồng nghĩa với `FAILED`; kết quả chưa xác định cần được xác minh trước khi quyết định compensation.
- Không xác nhận Order khi điều kiện nghiệp vụ bắt buộc chưa được xác minh.
- Các thao tác retry, phát lại sự kiện, release và refund phải có tính idempotent.
- So sánh thời gian nghiệp vụ sử dụng nguồn thời gian thống nhất theo quyết định thiết kế.
- Thông số vận hành và ngưỡng hiệu năng phải được cấu hình hoặc thống nhất theo bối cảnh triển khai; không coi giá trị thử nghiệm riêng là ràng buộc mặc định.

## Liên kết

- [Tài liệu yêu cầu và phân tích nghiệp vụ](../requirements/README.md)
- [README tổng quan repository](../../README.md)

## Audit Phase 2

Nguồn nghiệp vụ là BA `869ef9755ccdb1282822c9922c264ab4d01edeb1`. PR #40 dùng branch `docs/22-saga-state-recovery` tại `d0fd4cd3a308aef24c7913efe94a1bc145f29c0c`. GitHub merge ref có cha thứ nhất là `dev` tại `a513241d0e71e2c0eb7adaa32198e0b3902cf766`, cha thứ hai là head #40. Head chưa là tổ tiên dev, không đổi so với Phase 0. Trang web GitHub xác nhận #40 đang mở, có 5 commit và hiển thị “No reviews” ở mục Reviewers; trang conversation công khai không hiển thị inline review comment. API GitHub trả 403 nên chưa đối chiếu comment qua API.

Diff gốc #40 gồm 09, 10, 17 và README. Tái sử dụng mã transition, phân nhánh Order/Saga, conditional update, identity bước, lease, cách theo dõi retry và nguyên tử terminal/Outbox. File 11 và 12 kế thừa từ dev, được đồng bộ trong Phase 2; 12 là Acceptance Criteria, 17 là Saga Persistence and Recovery. Nhánh feature `7c8fc07` có phân loại Refund lỗi tạm thời và lỗi cuối phù hợp, được đưa vào thiết kế theo ngữ nghĩa BA. PR #34 (`ac2ac0e`) đề xuất schema, #41 (`28473fb`) định nghĩa contract, #42 (`bcbdac7`) định nghĩa broker/consumer. Các nhánh này là đầu vào dependency.

| Quyết định BA | Thiết kế trước Phase 2 | Mâu thuẫn hoặc thiếu sót | Tệp cập nhật | Ảnh hưởng |
|---|---|---|---|---|
| ADR-SYNC-01 | Conditional update, Q-01 còn phương án thay thế | Cần clock sau chờ khóa và guard Commit | 09, 17 | P0 |
| ADR-SYNC-02 | Có đối soát | Thiếu closure khi intent đã cấp mà Payment chưa có record | 09, 17 | P0 |
| ADR-SYNC-03 | TTL phân biệt IN_PROGRESS | Cần guard tại dispatch bù trừ và chốt | 09, 17 | P0 |
| ADR-SYNC-04 | Có query, chưa đủ chứng cứ | 404 không đóng Reserve; cần guard và bằng chứng | 09, 17 | P0 |
| ADR-SYNC-05 | Nhánh bù trừ riêng | Cần giữ branch xuyên recovery/lỗi cuối | 09, 10 | P1 |
| ADR-SYNC-06 | Mở lại Saga được đề xuất | Đã chốt chỉ EXPIRED, Refund duy nhất | 09, 10 | P0 |
| ADR-SYNC-07 | Có phân loại Refund | Cần audit, khóa ổn định và không retry lỗi cuối | 10, 12 | P0 |
| ADR-SYNC-08 | Refund theo payment | Chốt scope toàn phần, liên kết Capture thật | 10, 12 | P0 |
| ADR-SYNC-09 | HTTP và Outbox | Giữ đúng ba event và cùng tx terminal với lựa chọn A | 09, 10, 11 | P1 |
| ADR-SYNC-10 | Lịch lặp nhiều chỗ | Dẫn D-03/04/06, giữ bộ đếm khi restart | 10, 17 | P2 |
| ADR-SYNC-11 | Có tham số demo | Ngưỡng dự án còn chờ duyệt | 12 | P2 |
| ADR-SYNC-12 | Có publish/replay | Cần Inbox/Task nguyên tử, xử lý xung đột | 09, 10, 11 | P1 |
| ADR-SYNC-13 | FAILED thường sang bù trừ | Cho chủ động thử lại nếu xác minh không thu và còn hạn | 09, 10 | P1 |
| ADR-SYNC-14 | Thiếu ranh giới quyền | Principal tin cậy, owner và snapshot consent | 10, 12 | P0 |
| ADR-SYNC-15 | Chưa rõ trigger | Tự động lần đầu, lần sau do khách; Create bất đồng bộ | 10, 11 | P1 |
| ADR-SYNC-16 | Một Capture theo Order | Nhiều Attempt, khóa nghĩa vụ và một debit thành công | 09, 10, 17 | P0 |
| ADR-SYNC-17 | Chủ yếu bảo vệ RESERVED | Commit trước Confirm, hoàn tác riêng nếu mất quyền | 09, 10, 11 | P0 |
| ADR-SYNC-18 | Cần Operator chưa rõ | Chốt phạm vi demo, evidence quyền và Runbook | 10, 12 | P2 |
| ADR-SYNC-19 | Kênh chưa chọn | Kênh giả lập/nội bộ và phục hồi Task | 10, 11, 12 | P2 |

## Khoảng trống hiện thực và lộ trình

Bằng chứng dưới đây từ cây dev, không phải kết quả test runtime. `OrderService` tạo/truy vấn/replay bằng snapshot; `OrderStateMachine` và các repository lưu trạng thái, lease và terminal Outbox, chưa chứng minh orchestration end-to-end. `InventoryLifecycleService` có Release/Cancel/query, chưa có Commit và hoàn tác. `PaymentCaptureService` có Capture/query; migration hiện unique Order ở capture row nên không biểu diễn nhiều Attempt. Cần bổ sung authentication, quyền dispatch, ledger giả lập cấp nghĩa vụ, Refund, closure, publisher, Notification và UI. Ngưỡng retention, replay, load, performance, uptime/MTTR để register BA.

| Issue | Trạng thái quan sát | Có thể tái sử dụng | Thay đổi và dependency | Milestone | AC |
|---|---|---|---|---|---|
| #26 | OPEN — Có Create/Get và snapshot trên dev | Order API và validation/catalog | Chủ sở hữu, consent, scope replay sau auth | HP-1 | AC-01.1–01.4 |
| #27 | OPEN — PR #46 đã vào dev, có state/Outbox | Conditional update/terminal | Clock sau khóa, proof COMMITTED, branch và guard intent | HP-1/RP | AC-03.1/03.2, AC-08.1 |
| #28 | OPEN — Có Reserve nguyên tử | Stock snapshot và validation | Gate/identity, tích hợp Saga | HP-1 | AC-02.1/02.2 |
| #29 | OPEN — Có Release/Cancel/query | Journal và Cancel guard | Cùng khóa với Commit, evidence và phân loại lệnh muộn | HP-1/RP | AC-02.3, AC-06.2, AC-10.1 |
| #30 | OPEN — Có Capture/query, một record mỗi Order | Validation và replay theo key | Model Attempt và ledger, gate/closure; phụ thuộc auth/Order snapshot và Payment DB | HP-1/RP | AC-04.1, AC-05.2, AC-10.2 |
| #31 | OPEN — Controller/migration hiện chỉ có Capture | Mẫu query, journal và validation | Refund toàn phần, liên kết debit và unique nghĩa vụ | HP-1 tối thiểu/RP | AC-07.1–07.4 |
| #32 | OPEN — Có test Order/Inventory/Payment | Fixtures và integration tests | Contract/harness sau khi chốt thiết kế; API và end-to-end HP-1 | HP-1 | AC-01.1, AC-03.1, AC-12.1 |
| #33 | OPEN — Có test transition và replay | Integration/fault fixtures | Race, crash, phục hồi và gửi trùng | RP | AC-03.2, AC-09.1/09.2 |
| #45 | OPEN — Có persistence, chưa thấy orchestrator đầy đủ | Order transaction, step/attempt persistence | Dispatcher, quyền lệnh, gate, closure và lịch; phụ thuộc #26–31 và Commit | HP-1/RP | AC-06.1, AC-09.1/09.2 |

Đọc nội dung và trạng thái OPEN trên trang web của cả chín issue. #45 hiện mô tả Create → Reserve → Capture → Confirm và phụ thuộc #26–#30; cần cập nhật dependency Commit và quyền cấp lệnh khi chốt contract. #31 đã bao phủ Refund và trạng thái giao dịch. Authentication/Authorization và Commit + hoàn tác chưa xuất hiện như đầu việc riêng trong nhóm issue đã đọc. Payment Attempt Model có thể mở rộng #30 hoặc tách nếu nhóm muốn bàn giao riêng. Durable Dispatch/Closure có thể đưa vào #45. Kiểm tra trùng với các issue ngoài nhóm này trước khi tạo mới.

**HP-1.** Chốt contract/giao dịch tối thiểu trước khi tách công việc. Critical path là auth + Create → Reserve → cấp ATT-1 và Capture an toàn → Commit → Confirm + Outbox → GET. Các nhóm auth/Create, Payment ledger và Inventory Commit có thể xây/test song song sau khi chốt identity và contract; ghép bằng Saga. Điều kiện demo là có API đăng nhập, Order và Saga hoàn tất với một Capture, tồn COMMITTED, đúng event; duy trì idempotency, TTL guard, intent và xử lý an toàn tối thiểu cho Commit thắng rồi TTL hoặc Capture chưa rõ. Closure, Refund/hoàn tác tối thiểu phải dùng được hoặc giữ nghĩa vụ mở có dấu vết và cảnh báo trong ca ngoài demo; không được chốt mù. Những ca RP chưa tự phục hồi đầy đủ phải được nhận diện khi demo.

**HP-2.** Sau contract và Outbox ổn định, Frontend tối thiểu và publisher/RabbitMQ/Notification có thể phát triển song song. Nghiệm thu bằng một Order từ UI tới CONFIRMED và nhận thông báo nội bộ có thể truy vết tới event đã commit.

**RP.** Mở luồng Attempt lần sau, TTL worker, Refund/compensation hoàn chỉnh và recovery theo ma trận crash khi journal/closure đã sẵn. Thêm Operator, Runbook, fault injection, contract/concurrency tests và observability. Phụ thuộc: saga state + durable dispatch → closure và replay → failure/race tests → Runbook và nghiệm thu phục hồi. HP-1 kiểm an toàn tối thiểu, khi RP hoàn tất mới có thể đánh giá toàn bộ khả năng phục hồi.

### Sơ đồ phụ thuộc giữa các milestone

```mermaid
flowchart LR
    C["Chốt identity và contract tối thiểu"] --> A["Auth, Create và GET"]
    C --> P["Payment Attempt, ledger và closure"]
    C --> I["Reserve, Commit và hoàn tác"]
    A --> S["Saga tích hợp và Confirm"]
    P --> S
    I --> S
    S --> H1["HP-1 Backend"]
    H1 --> UI["Frontend"]
    H1 --> MQ["Publisher, RabbitMQ và Notification"]
    UI --> H2["HP-2 Full Happy Path"]
    MQ --> H2
    H1 --> R["RP: TTL, đối soát và bù trừ đầy đủ"]
    MQ --> R
    R --> T["Race, fault injection và Runbook"]
```

## Independent Review

Đây là phân tích phản ví dụ trên thiết kế. Mỗi AC chỉ ra bằng chứng cần thu khi hiện thực.

| Bất biến | Phản ví dụ race/crash | Bảo vệ và transaction boundary | AC | Rủi ro còn lại |
|---|---|---|---|---|
| Một debit thành công | Hai key khác nhau, response debit mất | Order khóa cấp Attempt; Payment khóa nghĩa vụ, debit + unique success cùng tx | AC-04.1, AC-10.2 | Không mở rộng sang provider ngoài DB nếu chưa có contract riêng |
| Không Confirm sau hạn | Transaction chờ khóa qua đúng expireAt | Order lấy clock sau khóa rồi phân xử | AC-03.2 | Phải kiểm mọi đường ghi và clock DB |
| Confirm khi hàng đã bảo vệ | Commit đã gửi nhưng mất response | Chỉ dùng chứng cứ COMMITTED; Order tx guard Confirm; Inventory chỉ hoàn tác nếu Confirm đã bị loại | AC-03.1, AC-06.2 | Chứng cứ và trust service cần contract |
| Không giải phóng hàng đã bán | Cancel vào Inventory trong lúc Commit | Cùng khóa Order ở Inventory, từ chối COMMITTED; hoàn tác riêng | AC-10.1 | Kiểm khóa nhất quán ở mọi route cũ/mới |
| Không chốt khi Capture chưa rõ | Payment 404 rồi worker cũ gửi | Closure/tombstone cùng khóa Payment; Order terminal chỉ khi có proof | AC-06.3, AC-09.2 | Nếu đích down, cần cảnh báo và phục hồi sau |
| Không hoàn tất Saga sớm | Crash giữa Confirm/RabbitMQ hoặc đang Refund | Saga guard nghĩa vụ; Outbox delivery độc lập; Late Refund mở lại đúng phạm vi | AC-03.1, AC-07.3 | Schema phải truy được mọi intent mở |
| Worker cũ không được cấp tác dụng mới | Gate/callback cạnh tranh takeover | Order gate dưới khóa; đích chặn stale generation; closure phân xử quyền đã chấp nhận trước takeover | AC-06.4, AC-09.2 | Độ trễ gate ảnh hưởng liveness, cần timeout và test |
| Cancel guard | Reserve tới sau 404 rồi Cancel | Inventory tx cùng khóa giữ hàng/guard, journal kết quả | AC-02.3 | Phải giữ guard đủ lâu trong cửa sổ replay |
| Refund đúng một lần | Credit đã commit, response mất | Khóa Payment nghĩa vụ, Refund unique theo Capture và journal nguyên tử với credit | AC-07.1/07.2 | Ledger ngoài DB cần chứng minh khác |
| Terminal event không trùng logic | Publisher crash sau broker nhận | Event duy nhất cùng terminal tx, retry eventId cũ | AC-08.1/08.2 | Broker có thể redeliver |
| Notification không đảo Order | Crash trước ACK, payload khác hash | Inbox/Task hoặc quarantine commit tại Notification, ACK sau | AC-08.3 | Độ bền broker và retention cần xác minh |
| Replay không thêm tác dụng | Create replay sau EXPIRED hoặc command cũ FAILED | Replay snapshot theo principal/key, journal và payload hash tại owner | AC-01.2/01.4, AC-10.2 | Phải chốt scope và cửa sổ replay |

R01 đã tách hai loại query. R02 đã có đường tiến triển với tombstone. R03 có SD-02, replay terminal, IN_PROGRESS trước UNKNOWN, kiểm COMMITTED trái phép và EXPIRED với Saga còn Refund. BA đã duyệt được giữ nguyên.

## Tích hợp PR

BA đã merge vào `dev` qua PR #47, merge commit `e7bf07fb65da33734a3ef6477735eaa1447dc040`; nội dung BA dùng trong Phase 2 khớp BA HEAD `869ef9755ccdb1282822c9922c264ab4d01edeb1`. Branch Phase 2 giữ BASE làm việc `f82b472ace3167f59a0f54506eda211214e7b21e` để independent review incremental. PR #40 và branch `docs/22-saga-state-recovery` không bị chỉnh sửa; Phase 2 không rewrite lịch sử của chúng.

Phase 3 chốt contract gate, closure, Attempt, Commit/hoàn tác, identity và cách Frontend lấy trạng thái. Phase 4 chốt locking/ledger, unique cấp nghĩa vụ, journal, evidence, transaction/schema và retention. Phase 5 chốt broker confirms/returns, Inbox/Task/quarantine và cách kiểm chứng phục hồi.
