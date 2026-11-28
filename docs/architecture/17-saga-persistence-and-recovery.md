# 17. Lưu tiến trình Saga và phục hồi sau sự cố

Thiết kế Phase 2 theo BA `869ef9755ccdb1282822c9922c264ab4d01edeb1`. Các bước dưới đây là thiết kế cần hiện thực. Xem [State Machine](09-state-machine.md), [Workflow](10-saga-workflow-and-compensation.md) và [kiểm chứng](12-acceptance-criteria.md).

## 1. Phạm vi và mô hình dữ liệu logic

Mục tiêu là khôi phục đúng bước còn thiếu sau crash mà không phụ thuộc memory, log hoặc một worker cụ thể. Tên bảng/cột vật lý thuộc Phase 4; các nhóm dữ liệu logic sau là bắt buộc.

| Nhóm | Trường logic tối thiểu | Ý nghĩa phục hồi |
|---|---|---|
| Order | orderId, ownerPrincipal, status, version, createdAt, expireAt, terminalAt | Guard nghiệp vụ, ownership, TTL và optimistic conflict |
| Saga | sagaId, orderId, state, branch, currentStep, generation, claimToken, leaseUntil | Tiến trình, chủ worker và fencing |
| Obligation | type, ownerService, status, relatedEntityId, openedAt, closedAt | Danh sách công việc phải đóng trước terminal |
| Intent | intentId, operation, commandId, key, payload/hash, generation, dispatchAuthorizedAt | Chứng minh quyền command và identity để query/closure |
| Attempt | attemptId, obligationId, ordinal, clientKey/hash, captureStatus, amount/currency | Multiple Attempt nhưng một payment obligation |
| Evidence | source, operation, entityId, status, payload/hash, observedAt, verifiedAt | Snapshot authoritative dùng cho transition |
| Retry schedule | operation, sendCount, queryCount, nextAt, policyVersion, lastError | Không reset budget sau restart |
| Outbox | eventId, aggregateId/version, eventType, payload/hash, publish status/claim | Phát terminal event sau commit |
| Audit | actor/worker, action, old/new state, reason, trace/correlation, happenedAt | Điều tra race và thao tác Runbook |

Payload snapshot phải đủ để retry đúng command: product/store/SKU identity, quantity, price snapshot, amount/currency, reservation/capture reference và consent reference cần thiết. Không lưu session cookie, access token hoặc bí mật thanh toán trong intent.

### 1.1. Constraint logic

- Unique terminal result và terminal event logic theo Order.
- Unique command journal theo owner + operation + identity; replay cùng hash, conflict khi khác hash.
- Unique successful debit theo payment obligation, không chỉ theo Attempt.
- Một current Attempt mở cho obligation; ordinal tăng đơn điệu.
- Một refund obligation toàn phần theo successful Capture.
- Generation tăng đơn điệu; claim token là giá trị ngẫu nhiên không tái sử dụng.

## Quyền, intent và dữ liệu phục hồi

Order DB giữ snapshot quyền đã cấp, Order/Saga, branch, version, claim token ngẫu nhiên, lease hết hạn theo DB clock, generation tăng đơn điệu theo Order, và từng intent với commandId, attemptId nếu có, khóa, operation, payload/hash, kết quả đã xác minh, mốc gửi, lịch truy vấn/retry và audit. Claim token nhận diện chủ sở hữu hiện tại; lease giới hạn thời gian; version bảo vệ cập nhật cạnh tranh; generation là hàng rào mà đích xác minh. Generation không phải khóa idempotency. Hết lease vô hiệu ghi cục bộ nhưng không thu hồi HTTP đã bay. Lưu và kiểm tra kết quả theo đúng operation, Order, định danh, số tiền và currency.

| Trạng thái logic | Bằng chứng và hành vi |
|---|---|
| Chưa cấp quyền | Không có intent đã commit. Không dispatch. |
| Đã cấp quyền, chưa cấp quyền gửi | Intent bền vững. Khi đóng intent, phân xử cùng chỗ cấp quyền gửi dưới khóa Order; nếu chưa từng cấp quyền gửi thì có thể chứng minh không thoát lệnh. |
| Đã cấp quyền gửi, chưa biết đã gửi | Lưu quyền dispatch trước HTTP. Từ đây coi lệnh có thể đến đích dù chưa thấy trace gửi hoặc bản ghi đích. |
| Đã gửi / đang chạy / chưa rõ | Dấu vết gửi hoặc kết quả IN_PROGRESS/UNKNOWN. Đối soát theo định danh cũ; 404 chỉ là quan sát tức thời. |
| Kết quả cuối đã xác minh | Lưu kết quả đích hoặc chứng nhận đã chặn tác dụng. Replay đọc snapshot; kết quả cũ không ghi đè kết quả cuối. |

### Phân xử tại Order DB

Tất cả tác vụ đổi nhánh, cấp Attempt/dispatch, ghi bằng chứng, đóng intent, gia hạn/takeover và chốt dùng cùng thứ tự khóa Order → Saga → bước/Attempt. Không gọi mạng trong transaction. Dùng READ COMMITTED với đọc lại hàng sau khi lấy khóa, hoặc retry serialization failure nếu dùng isolation cao hơn. Mở transaction riêng, ngắn cho mỗi phân xử.

```text
BEGIN
  khóa Order, Saga và bản ghi guard liên quan theo thứ tự cố định
  đọc lại trạng thái sau khi lấy đủ khóa
  t := SELECT clock_timestamp()  -- lấy mới tại điểm phân xử đã khóa
  kiểm claim/generation và lease > t nếu tác vụ do worker sở hữu
  kiểm PENDING và t < expireAt cho Confirm hoặc cấp Attempt/dispatch tiến
  kiểm PENDING và t >= expireAt và Capture không UNKNOWN cho claim TTL
  kiểm chứng cứ theo transition; nếu sai guard: không cập nhật
  ghi thay đổi và intent hoặc terminal Outbox tương ứng trong cùng transaction
COMMIT
```

`now()` / `transaction_timestamp()` lấy mốc đầu transaction; `statement_timestamp()` có thể đứng trước lúc chờ khóa; `clock_timestamp()` lấy thời điểm hiện tại. Không lấy mẫu trước khóa hoặc tái sử dụng từ scan/callback. Điểm phân xử là lần đọc clock sau khi khóa đủ guard và ngay trước quyết định giữ độc quyền; commit có thể công bố kết quả sau mốc này, nhưng không dùng timestamp sớm để thắng khi đã chờ đến hạn. Không làm I/O giữa lấy giờ và ghi. Lưu `createdAt` theo clock DB với `expireAt = createdAt + TTL`, không gia hạn khi replay. Đúng bằng hạn chỉ đủ guard TTL, không đủ guard Confirm/Attempt. Nếu tất cả guard sai thì không có nhánh thắng. Head hiện tại cần kiểm thử lock wait và rà lại toàn bộ đường ghi, kể cả callback và dispatch.

### Hàng rào tại Payment và Inventory

Lease Order không thể đồng bộ tức thời với đích. Chọn hàng rào tại đích kết hợp xác minh quyền dispatch tuyến tính ở Order, cùng khóa tác dụng cho mọi lần gửi lại. Mỗi service đích xác thực service caller, đối chiếu operation, identity, hash và generation với chứng cứ dispatch. Để chặn tác dụng bắt đầu sau khi claim mất, đối với command tiến đích giữ **khóa cục bộ của nghĩa vụ/Order tại đích**, gọi Order để kiểm và đăng ký chấp nhận dispatch trong transaction Order ngắn. Order kiểm token, generation, lease, branch, TTL và intent tại thời điểm phân xử rồi trả quyết định gắn đúng command. Route kiểm quyền có timeout hữu hạn, fail closed; không lấy khóa đích từ transaction Order và Order không callback ngược trong route này. Đích giữ khóa đến hết transaction mock để serialize ghi tác dụng với closure. Gate chỉ được dùng trong transaction đích đang giữ khóa, trên kênh xác thực, gắn đúng request và không tái sử dụng như token bearer ngoại tuyến. Replay snapshot đã commit có thể trả cho caller đủ quyền sau khi kiểm hash mà không cấp lại quyền tác dụng. Quyết định chấp nhận linearize trước takeover là tác dụng đang bay hợp lệ, kể cả khi commit đích đến sau. Worker cũ không được **cấp quyền mới** sau takeover. Nếu crash hoặc mất phản hồi quyền, từ chối thực hiện khi chưa xác minh, và vẫn đối soát intent đã cấp quyền gửi. Bù trừ và closure cũng xác minh quyền theo operation, branch và claim với cùng gate, không dùng điều kiện còn TTL của command tiến. Lệnh tăng generation không tự cấp quyền bù trừ. Closure kỹ thuật khi PENDING đã tới hạn chỉ đóng quyền tiến sau kiểm guard; không cấp quyền đổi hàng hay hoàn tiền.

**Đóng Capture intent.** Khi không còn quyền gửi tiến, đóng cửa dispatch trong Order DB. B chuyển generation, gửi yêu cầu đóng đúng Attempt tới Payment. Cùng khóa nghĩa vụ Payment, Payment ghi generation tối thiểu, từ chối lần đến muộn và lưu tombstone từ chối Capture nếu chưa có hiệu ứng/hành động đã chấp nhận còn đang chạy. Nếu Capture thắng khóa trước, trả snapshot đã thu/đang chạy để B đối soát và hoàn toàn phần khi nhánh yêu cầu. Khi B thắng trước, worker A tới sau chỉ nhận kết quả đã lưu/từ chối, không ghi debit. Quy trình đóng có key ổn định, query/replay và bằng chứng ràng buộc Attempt, operation và generation. Ngay cả khi không có Payment row, thao tác đóng tạo được hàng nghĩa vụ dưới ràng buộc duy nhất và ghi tombstone; đây là đường tiến triển cho intent chưa gửi. Nếu Payment unavailable, giữ nghĩa vụ, cảnh báo và thử lại closure khi dịch vụ trở lại; không chốt mù. Order PENDING với Capture UNKNOWN vẫn chưa được claim TTL; closure/đối soát chỉ giải quyết quyền Capture đã hết hạn, không phải claim hoặc hoàn tiền. Khi chứng minh no-effect hoặc nhận kết quả cuối, cập nhật lại guard và xét TTL. IN_PROGRESS cho phép claim nhưng B vẫn phải đợi closure/kết quả trước bù trừ.

**Inventory.** Reserve, Commit, Cancel, Release và hoàn tác dùng cùng khóa cục bộ theo Order, journal theo operation/key, generation và payload hash. Cancel guard/closure hoặc kết quả được xác minh ở đích mới làm mất khả năng Reserve đến muộn. Commit đã dispatch phải được phân xử với closure tại cùng khóa. Nhánh bù trừ chỉ nhận chứng cứ Commit đã bị chặn hoặc kết quả Commit cuối; nếu COMMITTED thì chỉ hành động hoàn tác riêng với quyền từ nhánh không thể Confirm. Release/Cancel thông thường từ chối COMMITTED. Không dùng GET Order hay GET 404 làm chứng cứ an toàn duy nhất.

### Điểm crash

| Điểm crash | Dữ liệu đã commit | Tác dụng có thể xảy ra | Worker mới và guard dispatch/retry | Điều kiện chốt |
|---|---|---|---|---|
| Trước lưu intent | Chưa cấp quyền | Không nếu tuân thủ gate | Đọc lại Order và clock; cấp quyền mới nếu còn đủ guard | Kiểm mọi nghĩa vụ còn lại |
| Sau lưu intent trước dispatch | Intent, có thể chưa cấp quyền gửi | Không thể biết nếu quyền gửi đã commit | Đóng dưới khóa Order nếu chưa cấp quyền gửi; nếu đã cấp thì dùng closure phía đích | Cần chứng cứ không thể đến muộn hoặc kết quả cuối |
| Sau gửi trước lưu trace | Quyền dispatch | Có | Query cùng ID; đóng intent khi nhánh cấm tiến; chỉ retry cùng key và guard | 404 không đủ |
| Sau commit đích trước response | Snapshot và tác dụng ở đích | Đã xảy ra | Query/replay snapshot, xác minh danh tính/hash | Hoàn tất nghĩa vụ phát sinh |
| Sau response trước lưu kết quả | Có thể chỉ còn snapshot đích | Có | Query lại; worker hiện hành ghi bằng chứng | Chốt sau khi chứng cứ và hành động bắt buộc commit |
| Sau lưu kết quả trước bước sau | Kết quả đã xác minh | Có, đã biết | Tiếp tục bước thiếu; không khởi tạo lại tác dụng | Guard terminal và Outbox cùng transaction |

### Durable Intent, Gate và Closure

`Intent` trả lời “operation nào đã được cấp về mặt nghiệp vụ”; `dispatch right` trả lời “request này có thể đã rời Order”; `gate` trả lời “service đích có được bắt đầu tác dụng dưới generation/branch hiện tại”; `closure` tạo bằng chứng rằng tác dụng cũ đã kết thúc hoặc không còn có thể bắt đầu. Bốn khái niệm không được gộp thành một cờ boolean.

| Mốc | Có thể khẳng định | Chưa thể khẳng định |
|---|---|---|
| Intent commit | Operation/key/payload được bảo toàn | Request đã gửi hoặc tác dụng đã xảy ra |
| Dispatch right commit | Request có thể đến đích | Đích đã nhận hoặc đã commit |
| Gate accepted | Đích đã tuyến tính hóa quyền bắt đầu | Transaction đích chắc chắn commit |
| Destination journal final | Kết quả/tác dụng cục bộ authoritative | Order đã quan sát kết quả |
| Closure/tombstone final | Late command cùng identity/generation không tạo effect | Mọi operation khác đã an toàn |

Closure phải query/replay được, idempotent, kiểm operation identity và cạnh tranh với tác dụng trên cùng khóa đích. `404` không thay closure vì row có thể chưa được tạo trong lúc request đang bay.

## 4. Dispatcher

Dispatcher không scan rồi gửi trực tiếp. Nó claim intent đến hạn, mở transaction ngắn để đọc lại Order/Saga/branch/clock và ghi quyền dispatch, commit, sau đó mới gọi mạng.

```text
dispatch(candidateId):
  begin
    lock Order -> Saga -> Intent
    now := clock_timestamp()
    require claimToken/generation current and leaseUntil > now
    require intent not final and schedule due
    require branch permits operation; forward command also requires now < expireAt
    mark dispatch-authorized; increment durable sendCount; store trace/correlation
  commit
  response := call destination with service identity, operation, key, hash, generation
  begin
    lock same rows; verify response identity/hash
    accept response as evidence even if caller claim became stale
    only current claimant chooses and writes next transition
  commit
```

Nếu timeout sau dispatch, dispatcher không tự gửi key mới. Nó đặt query/closure schedule cho đúng operation. Retry transport cùng key chỉ xảy ra khi policy và destination contract cho phép.

## 5. Recovery Worker

Recovery Worker xử lý lease hết hạn, schedule đến hạn và terminal Order còn obligation mở. Candidate scan có thể stale; takeover thật xảy ra dưới khóa.

```text
recover(orderId):
  begin
    lock Order -> Saga
    now := clock_timestamp()
    require lease absent/expired OR task assigned to current claimant
    increment generation; assign random claimToken; set leaseUntil
    load open obligations/intents/evidence and choose next durable action
  commit
  for each chosen action:
    reconcile first when dispatch may have been authorized
    execute only through dispatcher/closure with current fencing
    persist authoritative evidence and re-evaluate state machine
  finalize only when the closure checklist is empty
```

Worker gia hạn lease trong transaction riêng có conditional update theo token/generation. Mất lease giữa HTTP không hủy request; response vẫn có thể là evidence, nhưng worker cũ không được phát command tiếp hoặc ghi transition kế.

## 6. Retry schedules

| Operation | Hành vi chính | Khi cạn lịch chính | Điều kiện không retry |
|---|---|---|---|
| Reserve query | D-03, poll snapshot cùng key | Reconciliation nền + cảnh báo | REJECTED/RESERVED/closure cuối |
| Capture/Refund query | D-04 theo operation riêng | RECONCILIATION_REQUIRED | Kết quả cuối hoặc tombstone đúng identity |
| Commit/Release/Cancel/undo | Retry lỗi tạm thời cùng key theo D-06; query khi unknown | Runbook/cảnh báo | Journal cuối hoặc branch không còn quyền |
| Outbox publish | Backoff, cùng eventId, broker confirm + return check | Cảnh báo nhưng giữ record | Confirm hợp lệ |
| Notification Task | Backoff độc lập | Retention/Runbook | SENT hoặc quyết định nghiệp vụ được audit |

Schedule lưu `nextAt`, số lần, policy version và lỗi cuối. Clock dùng DB time. Restart không đưa số lần về 0; thay đổi cấu hình không sửa lịch sử đã audit.

## 7. Ma trận cạnh tranh

| Cạnh tranh | Điểm serialize | Evidence cần giữ | Cách phục hồi |
|---|---|---|---|
| Worker cũ và takeover | Order Saga row + destination gate | token, generation, gate decision | Query command cũ; worker mới tiếp tục |
| Confirm và TTL | Order row + clock sau lock | branch/version/decision time | Nhánh thắng tiếp tục; nhánh thua dừng |
| Capture và closure | Payment obligation row | debit hoặc tombstone journal | Query cùng Attempt |
| Commit và Release/undo | Inventory Order/reservation lock | operation journal + stock delta | Chọn action phù hợp snapshot cuối |
| Attempt mới và callback cũ | Order payment obligation/current pointer | Attempt IDs và final evidence | Callback cũ lưu evidence, không chiếm pointer sai |
| Outbox publisher A/B | claim/version trên Outbox | broker confirmation | Redelivery an toàn qua Inbox |

## 8. Bằng chứng phục hồi và closure checklist

Trước `CONFIRMED`: Capture SUCCEEDED, Commit COMMITTED, amount/currency/reservation khớp và decision clock trước TTL. Trước `FAILED`/`EXPIRED`: mọi forward intent có final evidence hoặc closure; successful Capture có Refund SUCCEEDED; Inventory có RELEASED/no-effect hoặc undo COMMITTED effect; không còn obligation chưa đóng. Mọi terminal cần terminal Outbox cùng transaction.

Evidence bundle cho kiểm thử/review gồm:

1. Order/Saga/branch/version và decision timestamp từ DB.
2. claim token/generation/lease history và dispatch trace.
3. Intent identity, payload hash, Attempt/Reservation/Capture/Refund references.
4. Destination journal/ledger/stock delta hoặc tombstone closure.
5. Retry schedule và lỗi đã quan sát.
6. Outbox/Inbox/Task records cho terminal notification.

## 9. Dependency API và Database

Phase 3 phải định nghĩa command/query/closure endpoint, authentication service-to-service, status semantics, replay/conflict response và correlation headers. Phase 4 phải chọn schema vật lý, kiểu thời gian UTC, FK/unique/check constraint, index cho due scan, lock order, isolation, retention và migration. Không endpoint hay schema nào được phép làm mất operation identity, payload hash, evidence, generation hoặc audit được yêu cầu ở Phase 2.

## Ranh giới giao dịch

| Owner | Cùng transaction | Ngoài transaction |
|---|---|---|
| Order | Snapshot quyền và tạo Order/Saga/replay; cấp Attempt/intent; xác nhận quyền dispatch; ghi kết quả có fencing; terminal + Outbox | HTTP nghiệp vụ và publish |
| Payment | Lock nghĩa vụ, kiểm journal/tombstone, ghi debit mock và kết quả; Refund toàn phần và audit cùng khóa | Contract xác minh quyền dispatch gọi vào Order với timeout hữu hạn, không có commit phân tán |
| Inventory | Lock luồng theo Order và hàng theo thứ tự ổn định; guard, stock và journal | Contract xác minh quyền dispatch, không đọc DB Order |
| Notification | Inbox và Task hoặc bản ghi quarantine commit trước ACK | Gửi giả lập, retry Task; không đổi Order |

Mỗi hop lỗi giữa chừng phục hồi theo kết quả đã lưu. Không ghép transaction của các service thành transaction phân tán.

### Transaction boundary chi tiết

- Create: Order + Saga + replay snapshot + first intent commit cùng nhau.
- Issue Attempt: Attempt + current pointer + durable Capture intent commit cùng nhau.
- Terminal: Order terminal + branch decision + terminal Outbox commit cùng nhau.
- Payment mock effect: journal + debit/refund ledger + final result commit cùng nhau.
- Inventory effect: guard + stock/reserved delta + journal commit cùng nhau.
- Consumer: Inbox + Notification Task commit cùng nhau, rồi mới ACK.

Mạng, broker publish và notification send luôn ngoài transaction DB. Vì vậy mỗi boundary đều có crash test trước commit, sau commit trước response và sau response trước bước kế.

## I22-01 đến I22-08

| ID | Kết luận Phase 2 | Dependency |
|---|---|---|
| I22-01 | Saga giữ payload snapshot của hàng, số lượng và ID đã chốt | #34/#41 thống nhất store/SKU, productId và nguồn reservationId |
| I22-02 | Không cắt khóa; journal ràng buộc theo owner, operation và identity | #34/#41 chốt kiểu, giới hạn và index |
| I22-03 | D-09 chỉ ba terminal event; loại OrderCreated khỏi thiết kế Phase 2 | Đồng bộ #34/#41/#42 |
| I22-04 | Cancel guard là yêu cầu; evidence phải được lưu về Order | #41 chốt contract; #34 chốt lưu bằng chứng |
| I22-05 | Reserve poll theo D-03; Payment theo D-04 | Không dùng lịch chung cho mọi operation |
| I22-06 | IN_PROGRESS cho claim TTL; UNKNOWN chặn; cả hai chặn bù trừ/chốt | AC-06 và closure |
| I22-07 | Tách Capture và Refund, định danh chính thức thuộc #41 | R01 |
| I22-08 | Q-01/03/07/08 đã chốt; Q-02 đã chốt phạm vi, thao tác Operator còn thiết kế | R02, D-14, Runbook |

## 12. Kiểm chứng và bàn giao

Tối thiểu phải fault-inject tại mọi dòng của crash matrix, giữ khóa qua `expireAt`, cho worker mất lease trong lúc HTTP, làm Payment/Inventory unavailable khi closure, và redeliver terminal event. Test chỉ đạt khi state cuối đúng và evidence bundle chứng minh không còn tác dụng có thể xuất hiện muộn. API/schema cụ thể được bàn giao Phase 3/4; thuật toán phục hồi, invariant và acceptance evidence vẫn thuộc phạm vi review Phase 2.
