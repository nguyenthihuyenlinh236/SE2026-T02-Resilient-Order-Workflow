# 10. Saga Workflow và Compensation

Thiết kế Phase 2 dựa trên [BA đã duyệt](../requirements/README.md). Order điều phối command/query qua HTTP. Chỉ sự kiện kết thúc đã commit đi qua RabbitMQ. Các contract và schema dưới đây là yêu cầu dẫn xuất, chưa phải API đã hiện thực.

## 1. Mục đích và nguyên tắc

Saga bảo đảm workflow có thể tiếp tục sau timeout, duplicate, crash hoặc service gián đoạn mà không cần distributed transaction. Orchestrator quyết định bước tiếp theo từ state và evidence bền vững; service đích chịu trách nhiệm idempotency và journal của tác dụng cục bộ.

1. Không suy diễn kết quả từ timeout hay `404`.
2. Lưu intent trước dispatch; lưu quyền gửi trước I/O; query cùng identity khi kết quả chưa rõ.
3. Chỉ bù trừ tác dụng đã được xác minh, và chỉ chốt terminal khi tác dụng đến muộn đã bị đóng.
4. Retry kỹ thuật dùng cùng key; Attempt nghiệp vụ mới là quyết định có guard riêng.
5. Terminal Order + Outbox commit nguyên tử. Broker/Notification là eventually consistent.

## 2. Thành phần và trách nhiệm

| Thành phần | Trách nhiệm | Không được làm |
|---|---|---|
| Client/Web | Xác thực phiên, gửi consent/phương thức và idempotency key | Tự khai giá tiền/quyền sở hữu đáng tin cậy |
| Order API | Tạo Order/Saga/replay snapshot, authorize owner, trả trạng thái | Giữ HTTP mở tới khi Saga xong |
| Saga Orchestrator | Claim, chọn branch, cấp durable intent, ghi evidence, chốt terminal | Giữ transaction trong lúc gọi mạng |
| Dispatcher | Gửi command đã có quyền và query snapshot | Tạo operation identity mới khi retry |
| Recovery Worker | Takeover lease, tìm bước thiếu, đối soát và tiếp tục | Tin trace gửi như evidence tác dụng |
| Inventory | Reserve/Commit/Release/Cancel/undo dưới khóa cục bộ | Đọc trực tiếp DB Order hoặc chấp nhận stale generation |
| Payment | Journal Capture/Refund, unique successful debit theo obligation | Cho hai Attempt cùng thu hoặc sửa terminal result |
| Outbox Publisher | Publish terminal event cùng eventId, chờ confirm/return | Tạo event mới mỗi retry |
| Notification | Inbox dedupe, tạo Task, retry gửi độc lập | Thay đổi Order/Saga |

## 3. Workflow tổng quát

```mermaid
flowchart TD
  A[Create Order + Saga + Reserve intent] --> B[Reserve]
  B -->|REJECTED| F[Failure branch]
  B -->|UNKNOWN| R[Reconcile exact operation]
  B -->|RESERVED + forward guard| C[Capture Attempt]
  C -->|FAILED retryable + PENDING + before TTL| N[Wait for authorized customer request]
  N -->|new Attempt guard passes| C
  C -->|UNKNOWN/IN_PROGRESS| R
  C -->|SUCCEEDED + forward guard| D[Commit reservation]
  C -->|SUCCEEDED + TTL/failure branch| X
  D -->|COMMITTED and before TTL| E[Confirm + Outbox]
  D -->|UNKNOWN/IN_PROGRESS| R
  F --> X[Close intents; refund/release/undo as evidenced]
  R -->|Reserve RESERVED + forward guard| C
  R -->|Reserve RESERVED + TTL/failure branch| X
  R -->|Reserve REJECTED| F
  R -->|Capture SUCCEEDED + forward guard| D
  R -->|Capture SUCCEEDED + TTL/failure branch| X
  R -->|Capture FAILED retryable + eligible| N
  R -->|Capture FAILED non-retryable/ineligible| F
  R -->|Commit COMMITTED + forward guard + before TTL| E
  R -->|Commit COMMITTED + TTL/failure branch| X
  R -->|Refund SUCCEEDED| X
  R -->|Release/Cancel/Undo final| X
  X --> T[FAILED or EXPIRED only when safe]
```

## 4. Luồng thành công từng bước

| Bước | Durable state trước I/O | Command/evidence | Kết quả và bước kế |
|---|---|---|---|
| 1. Create | Order PENDING, Saga RUNNING, pricing/consent snapshot, replay record | Không gọi mạng trong transaction Create | Client nhận accepted snapshot; replay không tạo Saga mới |
| 2. Reserve | Reserve intent + commandId/key/payload hash | Inventory journal `RESERVED` | Lưu reservationId/quantity/evidence; cấp Capture intent |
| 3. Capture | Attempt, obligation, stable key và dispatch right | Payment journal `SUCCEEDED` + matching debit | Lưu amount/currency/attempt evidence; cấp Commit intent |
| 4. Commit | Commit intent gắn reservation/generation | Inventory journal `COMMITTED` | Lưu evidence; xét Confirm bằng DB clock mới |
| 5. Confirm | Không I/O; khóa Order/Saga/evidence | Order CONFIRMED + OrderConfirmed Outbox cùng tx | Publisher phát sau commit; Saga complete khi hết nghĩa vụ |
| 6. Notify | Inbox + Task commit trước ACK | Gửi notification retryable | Không ảnh hưởng Order terminal |

Mỗi response phải được kiểm identity, operation, payload hash và owner service trước khi lưu. Sau reconciliation, Saga tiếp tục từ operation/evidence thực tế, không quay về Reserve mặc định; mọi bước đọc lại branch, TTL, claim và guard. Response từ worker mất claim chỉ vào đường tiếp nhận evidence độc lập; worker đó không được tự chọn transition kế.

### 4.1. Gate và transaction boundary tại đích

Order commit durable intent/dispatch right rồi gọi Payment/Inventory ngoài transaction Order. Đích mở local transaction, khóa obligation/Order, gọi Gate HTTP ngắn về Order trong lúc giữ khóa, rồi chỉ khi Gate `ACCEPTED` mới ghi effect + journal và commit. Gate Order dùng transaction riêng, không callback đích. Đây là ngoại lệ có chủ ý của quy tắc không giữ transaction qua I/O: timeout/lock timeout phải rollback local transaction, không tái sử dụng Gate decision ở transaction mới, và lần thử sau dùng cùng command key nhưng gọi Gate lại. Connection pool/timeout phải ngăn circular starvation. Closure và compensation đi cùng mô hình nhưng kiểm operation/branch riêng.

## 5. Luồng thất bại và bù trừ

### 5.1. Không đủ hàng

Inventory `REJECTED` đã xác minh đóng Reserve. Saga không cấp Capture. Failure branch thắng dưới khóa Order, kiểm không còn command tiến có quyền xuất hiện muộn, rồi chốt FAILED cùng Outbox. Reserve timeout không đi vào luồng này; nó đi reconciliation/closure.

### 5.2. Capture FAILED đã xác minh

Nếu lỗi retryable, không thu tiền, còn trước TTL và người dùng còn quyền, Saga giữ PENDING để cấp Attempt mới theo yêu cầu hợp lệ. Nếu không retryable hoặc không còn điều kiện, failure/expiry branch đóng quyền Capture, xử lý Reservation bằng Release/Cancel và chốt khi Inventory evidence an toàn. Không Refund một Capture FAILED.

### 5.3. Capture UNKNOWN hoặc IN_PROGRESS

Giữ payment obligation và chặn Attempt mới. Query theo lịch D-04. Khi hết TTL, closure cạnh tranh với Capture dưới khóa Payment; debit thắng thì Refund toàn phần, tombstone thắng thì chứng minh no-effect. Chỉ sau evidence đó mới xử lý hàng và chốt EXPIRED.

### 5.4. Commit lỗi hoặc chưa rõ

Query cùng Commit identity. Khi còn quyền tiến, lỗi tạm thời có thể retry cùng key. Khi nhánh TTL/failure đã khóa Confirm, closure phải xác định Commit bị chặn hay đã COMMITTED. Nếu COMMITTED, dùng undo-commit riêng; nếu chưa Commit, Release/Cancel theo guard. Không gửi cả Release và undo-commit “để chắc chắn”.

### 5.5. Crash và takeover

Worker mới claim generation cao hơn, đọc durable intent/evidence rồi thực hiện đúng bước thiếu. Nó không phát lại mù: với intent đã có dispatch right, query/closure trước; với intent chưa từng có quyền gửi, có thể đóng dưới cùng khóa Order. Fencing tại đích ngăn worker cũ nhận quyền mới.

## 6. Compensation matrix

| Evidence đã xác minh | Nhánh FAILURE/EXPIRY cần làm | Không được làm | Điều kiện đóng |
|---|---|---|---|
| Reserve REJECTED/no-effect | Không tác dụng Inventory | Release giả | Không Capture intent mở |
| RESERVED, Capture no-effect | Release hoặc Cancel cùng identity/guard | Refund | RELEASED/guard đã xác minh |
| RESERVED, Capture SUCCEEDED | Refund toàn phần + Release | Chốt trước Refund | Refund SUCCEEDED và RELEASED |
| COMMITTED, Capture SUCCEEDED | Refund + undo-commit riêng | Release thường | Cả hai evidence SUCCEEDED |
| Commit UNKNOWN | Query/closure Commit trước | Gửi Release và undo đồng thời | COMMITTED hoặc no-effect cuối |
| Capture UNKNOWN | Query/closure Capture trước | Attempt mới, Release, Refund mù | Debit/no-effect cuối |
| Refund UNKNOWN | Query Refund cùng ID | Tạo refund key mới | Refund result cuối |
| Notification lỗi | Retry Task riêng | Đổi Order/Saga | Task sent hoặc retention/runbook |

## 7. Idempotency và định danh

| Phạm vi | Khóa ổn định | Ràng buộc |
|---|---|---|
| Create replay | principal + client key | Cùng payload trả snapshot; payload khác conflict |
| Reserve/Commit/Release/Cancel/undo | owner + operation + Order + commandId/key | Payload hash bất biến; journal replay |
| Capture Attempt | payment obligation + attemptId + key | Tối đa một successful debit cho obligation |
| Refund | successful capture + refund obligation | Một refund logic toàn phần; không key v2 |
| Terminal event | Order + terminal event type/eventId | Một terminal event logic |
| Consumer | eventId | Inbox unique; duplicate khác hash quarantine |

Idempotency không thay thế authorization, fencing hay transaction. Replay chỉ được trả sau khi caller có quyền xem Order/operation và payload hash khớp.

## 8. Retry, reconciliation và lịch

- Retry transport áp dụng cho lỗi tạm thời và dùng cùng key/payload.
- Query áp dụng khi response mất, `IN_PROGRESS` hoặc `UNKNOWN`; không tạo tác dụng mới.
- Lịch Reserve dùng D-03; Payment dùng D-04; compensation dùng D-06. Tổng số lần tính cả lần đầu và được lưu bền vững.
- Cạn lịch chính chuyển `RECONCILIATION_REQUIRED`, phát cảnh báo và tiếp tục lịch nền/Runbook; không tự biến thành FAILED.
- Recovery scan chỉ chọn candidate. Mọi guard được đọc lại sau khóa và dựa DB clock.

Recovery tuân theo thuật toán chuẩn tại [17 §5](17-saga-persistence-and-recovery.md): chỉ initial claim và takeover lease hết mới tăng generation/đổi token; continue và renewal giữ nguyên; renewal không hồi sinh lease hết. Mỗi quyết định lấy DB clock sau khi khóa đủ guard. File này không duy trì pseudocode recovery thứ hai.

## 9. Outbox, recovery và dependency

Order terminal và Outbox được ghi cùng transaction. Publisher claim record, publish cùng eventId, chỉ đánh dấu sau broker confirm và không bị mandatory return. Consumer commit Inbox và Notification Task trước ACK; redelivery không tạo Task logic thứ hai.

Phase 3 phải chốt endpoint, status code, request/response, auth service-to-service và query/closure contract. Phase 4 phải chốt bảng, index, unique constraint, lease/claim columns, retention và migrations. Hai Phase này được quyền chọn biểu diễn nhưng không được hạ thấp invariant, transaction boundary hoặc evidence requirement ở đây.

## Quyết định Confirm và Commit Reservation

| Trường hợp | A · Reserve → Capture → Commit → Confirm | B · Reserve → Capture → Confirm → Commit |
|---|---|---|
| Happy Path | Commit được xác minh trước Confirm. Order terminal + Outbox cùng transaction, Saga hoàn tất nếu đủ nghĩa vụ | Confirm + Outbox khi hàng còn RESERVED; Saga mở để Commit |
| Hết hạn trước Reserve/Capture hoặc sau cấp quyền | Chặn cấp tác dụng tiến, đóng intent đã cấp quyền; đối soát lệnh đã bay | Cùng điều kiện |
| Hết hạn sau Capture, trước Commit | Không cấp Commit mới; đóng intent nếu đã cấp. Refund đúng Capture; xử lý hàng | Không Confirm nếu DB clock đã đến hạn. Refund và xử lý hàng |
| Hết hạn sau Commit, trước Confirm | Không Confirm. Nhánh thắng xác minh Commit rồi hoàn tác riêng và Refund | Không có khoảng này |
| Hết hạn sau Confirm | TTL bỏ qua terminal; hàng đã COMMITTED | TTL bỏ qua terminal; bảo vệ RESERVED tới khi Commit đã xác minh |
| Commit mất response/IN_PROGRESS/UNKNOWN | Query cùng ID; chưa Confirm. Nếu đến hạn, đóng quyền tiến và xác minh để hoàn tác nếu cần | Order đã CONFIRMED; phải giữ hàng trong khi đối soát |
| Commit FAILED đã xác minh | Nếu hết khả năng tiếp tục, claim bù trừ hoặc TTL theo guard; xử lý tiền/hàng. Không coi timeout là FAILED | Order vẫn CONFIRMED; cần khả năng phục hồi Commit hoặc can thiệp, không thể tự đảo Order |
| Crash sau Commit trước Confirm | Query journal; thử Confirm chỉ nếu còn hạn. Nếu không, tiếp tục nhánh thắng | Không áp dụng |
| Crash sau Confirm trước Commit | Không áp dụng. Nếu crash sau Confirm, Outbox và Order đã commit cùng nhau | Phải phục hồi Commit từ intent bền vững và dựa vào guard đã dựng trước Confirm |
| Release/Cancel đến muộn; cạnh tranh Commit | Khóa Order tại Inventory; tác dụng nào thắng khóa quyết định trạng thái. COMMITTED từ chối Release/Cancel. Claim cũ phải qua gate ở đích | Cần cơ chế bảo vệ RESERVED bền vững tại Inventory **trước Confirm**, kể cả khi Release/Cancel đã bay. GET Order không đủ |
| Refund/hoàn tác | Nhánh không thể Confirm mới hoàn tiền; nếu Commit đã xảy ra thì dùng hành động hoàn tác riêng theo chứng cứ | Không Refund do TTL nếu CONFIRMED. Phải giữ RESERVED bảo vệ sau terminal; lỗi Commit cần được phục hồi |
| Event và hoàn tất Saga | Một OrderConfirmed cùng tx Confirm; chỉ hoàn tất Saga sau xác minh Commit và nghĩa vụ khác | Cũng phải ghi OrderConfirmed cùng tx Confirm theo D-09, kể cả Commit còn nợ. Trì hoãn ghi event tới Commit sẽ xung đột D-09 |
| Chi phí | Thêm hoàn tác Commit có kiểm soát và kiểm thử cửa sổ trước Confirm | Thêm handshake dựng guard trước Confirm, cách dỡ guard nếu không Confirm, và lộ trạng thái terminal với nghĩa vụ tồn kho chưa hoàn tất |

**Chọn A.** Khi phát OrderConfirmed, Inventory đã ghi bán và đã có cơ chế từ chối Release/Cancel theo trạng thái sở hữu cục bộ. A bảo toàn D-09 và giảm trường hợp phải cứu một Order đã terminal. Đổi lại, phải thiết kế và kiểm thử hoàn tác riêng ngay khi triển khai Commit. B bị loại vì cần thêm bảo vệ RESERVED phân tán trước Confirm và xử lý Commit lỗi sau terminal. Không cần DB chéo, transaction phân tán hoặc exactly-once. Saga CONFIRMED vẫn có thể còn mở nếu công việc Saga chưa hoàn tất; với A, lý do đó không được là Commit chưa xác minh. Outbox delivery và Notification độc lập với điều kiện Saga COMPLETED.

### Hoàn tác Commit

Order chỉ cấp hành động này khi EXPIRING/COMPENSATING hợp lệ và đã khóa cửa Confirm. Inventory xác minh service caller, đúng branch/intent, generation, reservation, Commit ID và số lượng. Cùng khóa cục bộ với Commit/Release/Cancel, chuyển COMMITTED → RELEASED và điều chỉnh tồn đúng một lần, ghi journal và guard chặn Reserve muộn. Replay trả snapshot. Không mở route hoàn tác cho client/Release thường. Nếu Commit chưa rõ, tiến hành closure và query trước khi đổi tồn. Nhánh chỉ chốt sau Refund và tồn kho an toàn. Nếu Release hoặc Cancel thắng trước Commit, Commit từ chối trên trạng thái đã mất quyền giữ, nên Confirm thiếu guard. Với snapshot Commit đã xác minh, tác dụng bình thường duy nhất có thể bỏ cam kết là hoàn tác đã được cấp từ nhánh loại trừ Confirm.

## Hybrid Payment và quyền

Chọn session do Spring Security quản lý ở Order web boundary cho demo cùng origin. Cookie HttpOnly, Secure khi HTTPS, SameSite phù hợp, CSRF cho mutation, session rotation khi đăng nhập; mật khẩu hash theo cơ chế framework. JWT riêng hoặc IdP phân tán thêm quản lý vòng đời token và khóa, chưa cần cho demo. Phase 3 chốt endpoint, session và CSRF contract; Phase 4 chốt lưu trữ.

Frontend gửi lựa chọn phương thức và đồng ý thanh toán khi đặt hàng. Authentication xác lập principal từ session, Authorization đối chiếu principal với owner của Order và quyền tạo Attempt. Order dùng principal tin cậy cho scope replay; X-Client-Id, customerId tự khai và dữ liệu tiền không làm căn cứ cấp quyền. Snapshot Order định giá từ catalog tin cậy; ghi principal, consent, phương thức đã xác minh và thông tin thanh toán cần thiết vào giao dịch Create. Không lưu cookie/token phiên vào intent. Order trả snapshot tiếp nhận bất đồng bộ; replay có thể trả snapshot ban đầu khi Order đã terminal, GET trả trạng thái hiện tại. Replay cùng payload không tạo intent mới. Service-to-service dùng identity riêng, kiểm role/operation và TLS theo môi trường; chuyển tham chiếu consent/Attempt và snapshot tin cậy, không chuyển phiên người dùng.

## Payment Attempt và giao dịch

Order có một nghĩa vụ, nhiều Attempt. Dùng request replay theo principal + Order + operation + client key kèm payload hash; kiểm quyền trước khi trả dữ liệu. Khóa Order/obligation và kiểm DB clock, owner, consent, Reservation, trạng thái Attempt hiện hành. Intent đầu được Saga cấp tự động sau Reserve; lần sau chỉ cấp theo hành động khách khi Attempt trước FAILED cuối, đã xác minh không thu và lỗi cho phép thử lại. Cùng giao dịch ghi Attempt ID, command ID, stable key, replay snapshot và con trỏ Attempt hiện hành. Hai key khác nhau cùng đến bị serialize; lần thua thấy Attempt mới và không tạo lần khác. Cùng key replay trả snapshot, payload khác báo xung đột. UNKNOWN/IN_PROGRESS hoặc intent đã cấp nhưng chưa giải quyết vẫn chiếm vị trí Attempt hiện hành. Đăng xuất không hủy quyền đã cấp; dispatch tiến vẫn phải qua kiểm TTL/nhánh và [fencing](17-saga-persistence-and-recovery.md).

Payment DB khóa một hàng nghĩa vụ duy nhất theo Order ID. Attempt unique theo obligation + attemptId; khóa ổn định unique trong phạm vi operation/caller đã định. Cùng transaction mock: kiểm journal/tombstone, xác minh snapshot tiền và nguồn số dư tin cậy, kiểm con trỏ thành công, kiểm Attempt chưa kết thúc, ghi debit mock, kết quả và con trỏ thành công. Bổ sung ràng buộc duy nhất trên obligation ID của bản ghi debit thành công; unique mỗi Attempt không đủ vì hai Attempt dùng key khác nhau. Nếu debit là gọi provider ngoài DB, chứng minh này hết hiệu lực: cần contract idempotency/đối soát cấp nghĩa vụ của provider trước mở rộng; demo dùng debit mock giao dịch cục bộ. Khóa tài khoản nếu sửa số dư chung, theo thứ tự cố định. Worker cũ gửi Attempt FAILED chỉ replay kết quả đã lưu; không thể sửa thành SUCCEEDED. Attempt cũ thực tế đã thu nhưng Order chưa biết: query snapshot, Order chặn lần mới và Payment từ chối debit khác. TTL trước cấp quyền chặn intent; TTL sau cấp quyền trước dispatch dùng closure; Capture xác minh sau TTL đi nhánh hết hạn, không Confirm.

## Phân loại và đối soát theo operation

| Operation | Bằng chứng và tiếp tục | Lỗi hoặc chưa rõ |
|---|---|---|
| Capture | SUCCEEDED là đã thu; dùng đúng nhánh và chưa tạo lại Capture. FAILED có thể thử lại chỉ khi xác minh không thu và còn hạn | IN_PROGRESS/UNKNOWN giữ nghĩa vụ, query D-04, cảnh báo khi cạn; đóng intent khi không còn quyền tiến |
| Refund | SUCCEEDED chỉ đóng nghĩa vụ hoàn tiền; đúng Capture, toàn phần, khóa riêng ổn định. Một bản ghi Refund logic theo Capture, debit hoàn tiền và kết quả cùng tx mock | UNKNOWN/IN_PROGRESS query Refund, không đọc Capture thay thế. FAILED bền vững báo Operator, không retry key v2 |
| Reserve | Snapshot RESERVED/REJECTED, query theo key; Reserve muộn bị guard chặn | D-03, poll nền 30 giây tham chiếu; 404 không chứng minh an toàn |
| Commit | Snapshot COMMITTED, đối chiếu reservation và Commit ID; mới đủ guard tồn kho cho Confirm | Query/closure; lỗi tạm thời retry cùng key khi còn quyền, FAILED cuối xử lý theo nhánh và bằng chứng |
| Release/Cancel/hoàn tác | Journal kết quả, lượng hàng và guard nếu cần | Lỗi tạm thời retry có giới hạn; UNKNOWN/IN_PROGRESS query; lỗi cuối vào Runbook |
| Notification | Inbox + Task cùng tx rồi ACK; duplicate cùng hash không thêm Task; sai payload cách ly và cảnh báo | Outbox giữ eventId qua retry, confirm và kiểm return. Task phục hồi riêng. Order terminal giữ nguyên |

Dùng lịch cấu hình D-03/D-04/D-06, đếm lần gửi gồm lần đầu; không reset lịch sau crash. Capture chưa rõ chặn Release, Cancel và Refund. EXPIRING giữ nguyên khi bù trừ lỗi. Order FAILED chỉ được chốt nếu mọi intent có chứng cứ kết quả hoặc bị chặn và Refund/tồn kho đã an toàn. Capture muộn sau FAILED vì thế không xảy ra trong mô hình mock và journal còn đầy đủ. Nếu phát hiện lệch ngoài giả định như mất dữ liệu, mở sự cố/audit và chuyển cấp, giữ Order FAILED; chưa có quyền mở lại Saga theo ADR-SYNC-06. Sau EXPIRED chỉ mở lại Saga cho Refund muộn chưa hoàn tất, không phát sự kiện mới.

Runbook demo: Operator được cấp quyền tra cứu Order/Saga/Attempt/Refund/Reservation và journal; đối chiếu đúng ID, owner, amount/currency, generation và dấu thời gian; ghi bằng chứng, lý do và kết quả, cảnh báo và chuyển cấp nếu chưa xác minh; chỉ xác nhận hoàn tất bằng bằng chứng đích. Không sửa tay trạng thái hoặc sinh Refund key mới. Quyền thao tác phục hồi cụ thể chuyển sang contract và thiết kế dữ liệu.

## 13. Acceptance và điều kiện bàn giao

Workflow chỉ đạt khi các test chứng minh happy path, từng failure path, duplicate/replay, timeout từng hop, crash ở mỗi boundary, stale worker, TTL/Confirm race, multiple Attempt và late Capture. Bằng chứng tối thiểu gồm state snapshot, journal/ledger, intent/audit, Outbox/Inbox và số lượng tồn kho trước/sau. Danh sách executable criteria nằm tại [12](12-acceptance-criteria.md); sequence theo kịch bản nằm tại [11](11-sequence-diagrams.md).

Thiết kế được bàn giao cho independent review, không phải tự phê duyệt. Mọi thay đổi làm khác lựa chọn A, semantics UNKNOWN, unique debit, durable intent, DB clock hoặc terminal event phải cập nhật ADR/traceability và được review lại.
