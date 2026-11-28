# 09. State Machine – Resilient Order Workflow

Order/Saga, Payment và Inventory sở hữu trạng thái ở các DB riêng. Các bảng là thiết kế theo [BA](../requirements/README.md). Mọi guard đọc từ dữ liệu đã lưu, không dựa trên chỉ một phản hồi HTTP. [17](17-saga-persistence-and-recovery.md) định nghĩa clock, khóa, intent, generation và phục hồi; [10](10-saga-workflow-and-compensation.md) định nghĩa thứ tự Commit trước Confirm.

## 1. Mục đích và quy ước

Tài liệu này là đặc tả có thể triển khai và kiểm thử, không chỉ là danh sách trạng thái. Mỗi transition phải trả lời đủ: ai sở hữu trạng thái, bằng chứng nào cho phép đổi trạng thái, dữ liệu nào commit nguyên tử, tác dụng ngoài DB nào còn nợ, và worker mới tiếp tục thế nào sau crash.

- `Order` biểu diễn kết quả nghiệp vụ người dùng nhìn thấy.
- `Saga` biểu diễn tiến trình điều phối và nghĩa vụ kỹ thuật còn mở.
- `Attempt`/`Refund` là snapshot phía Order của operation do Payment sở hữu.
- `Reservation` là state machine do Inventory sở hữu.
- `Intent` và `Command execution` chứng minh quyền gửi command; chúng không chứng minh tác dụng đã xảy ra.
- `UNKNOWN` nghĩa là chưa đủ bằng chứng, tuyệt đối không đồng nghĩa `FAILED`.
- Thời hạn được phân xử bằng DB clock sau khi lấy đủ khóa guard. Tại đúng `expireAt`, nhánh tiến không còn quyền và nhánh TTL mới có quyền claim.

### 1.1. Nguyên tắc sở hữu

Mỗi service chỉ ghi trạng thái do mình sở hữu. Order không tự suy diễn Payment/Inventory thành công từ HTTP timeout, `404`, log hoặc message broker. Nó lưu evidence có định danh và chỉ chuyển trạng thái khi snapshot authoritative hoặc closure/tombstone chứng minh tác dụng không thể xuất hiện muộn.

### 1.2. Trạng thái xử lý và trạng thái nghiệp vụ

`COMPENSATING`, `EXPIRING`, `RECONCILING` là trạng thái đang xử lý, không phải kết quả cuối. UI có thể trình bày “đang xử lý” nhưng không được thông báo thất bại/hết hạn hoàn tất trước khi mọi nghĩa vụ đã đóng. `COMPENSATION_FAILED` và `RECONCILIATION_REQUIRED` yêu cầu theo dõi; chúng không mở lại quyền Capture/Commit.

## 2. Tổng quan state machine

```mermaid
stateDiagram-v2
  [*] --> PENDING: Create committed
  PENDING --> CONFIRMED: Capture + Commit verified, before TTL
  PENDING --> COMPENSATING: failure branch wins
  PENDING --> EXPIRING: TTL branch wins
  COMPENSATING --> FAILED: all obligations closed
  COMPENSATING --> COMPENSATION_FAILED: durable failure
  COMPENSATION_FAILED --> COMPENSATING: authorized recovery
  EXPIRING --> EXPIRED: refund/inventory safe
  CONFIRMED --> [*]
  FAILED --> [*]
  EXPIRED --> [*]
```

Order terminal là bất biến, nhưng Saga có thể tiếp tục xử lý delivery hoặc late-refund. Vì vậy không được dùng `Order terminal` như bằng chứng duy nhất rằng `Saga COMPLETED`.

## Order

### 3.1. Ý nghĩa trạng thái Order

| Trạng thái | Ý nghĩa | Điều kiện vào | Điều kiện ra |
|---|---|---|---|
| PENDING | Đơn đã được tiếp nhận; kết quả cuối chưa được quyết định | Create Order/Saga/replay snapshot commit thành công | Một nhánh terminal hoặc nhánh xử lý độc quyền thắng guard |
| COMPENSATING | Nhánh thất bại đã thắng và đang đóng tác dụng | Claim failure dưới khóa; không còn quyền tiến mới | FAILED khi an toàn, hoặc COMPENSATION_FAILED khi cần phục hồi |
| EXPIRING | Nhánh TTL đã thắng và đang đóng tác dụng | DB clock `>= expireAt`; guard Capture cho phép claim | EXPIRED khi tiền và hàng an toàn |
| COMPENSATION_FAILED | Có nghĩa vụ bù trừ bền vững chưa hoàn tất | Retry budget cạn hoặc lỗi cuối cần Operator | COMPENSATING qua Runbook có audit |
| CONFIRMED | Tiền và Commit đã xác minh trước hạn | T-01 nguyên tử với terminal Outbox | Không có transition nghiệp vụ ra |
| FAILED | Nhánh failure đã đóng mọi nghĩa vụ | T-05 | Không có transition nghiệp vụ ra |
| EXPIRED | Nhánh TTL đã đóng mọi nghĩa vụ | T-08 | Không mở lại Order; late Capture chỉ mở nghĩa vụ Refund của Saga |

### 3.2. Boundary của transition

Mỗi dòng trong bảng dưới là một quyết định cục bộ tại Order DB. HTTP, publish RabbitMQ và notification không nằm trong transaction đó. Sau khi lấy khóa, code phải đọc lại state/version/branch/evidence và lấy DB clock mới; kết quả scan trước khóa chỉ dùng để chọn candidate.

Trạng thái cuối CONFIRMED, FAILED, EXPIRED bất biến. Khi cập nhật lần đầu, ghi đúng một terminal event trong cùng transaction với Order; ràng buộc một terminal event logic theo Order và eventId ổn định. Saga và Outbox có vòng đời riêng.

| ID | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| T-00 | Chưa tồn tại | PENDING | Create | Principal, consent, payload hợp lệ; replay key mới | Order/Saga và snapshot tiếp nhận cùng tx | Lên lịch Reserve | Replay cùng key, đọc hiện trạng bằng GET | Tạo Order/Saga thứ hai khi replay |
| T-01 | PENDING | CONFIRMED | Bằng chứng Capture và Commit | DB clock trước hạn; SUCCEEDED đúng snapshot; COMMITTED đúng Order; không còn quyền bù trừ | Khóa Order, terminal + OrderConfirmed cùng tx | Publisher xử lý Outbox sau commit | Đọc snapshot hoặc tiếp tục nghĩa vụ còn lại | Confirm tại/sau hạn hoặc khi còn RESERVED |
| T-02 | PENDING | COMPENSATING | Reserve bị từ chối | REJECTED đã xác minh, nhánh đủ điều kiện thắng | Claim nhánh, đóng cấp quyền tiến | Lên lịch xử lý nghĩa vụ | Dùng journal/guard | Capture mới sau claim |
| T-03 | PENDING | COMPENSATING | Capture hoặc Commit không thể tiếp tục | Kết quả cuối và guard nghiệp vụ; không áp dụng nếu Capture được thử lại còn hạn | Claim nhánh, đóng cấp quyền tiến | Xác minh intent, bù trừ khi đủ guard | Tiếp tục theo nhánh thắng | Timeout tự biến thành FAILED |
| T-04 | PENDING | EXPIRING | TTL | Clock tại/sau hạn, Capture khác UNKNOWN; IN_PROGRESS cho claim | Claim, generation và đóng cấp lệnh tiến | Đối soát/closure; chưa cấp bù trừ nếu Capture chưa rõ | Takeover cùng nhánh | Claim khi UNKNOWN hoặc terminal |
| T-05 | COMPENSATING | FAILED | Bù trừ xong | Không intent Capture có thể tạo tác dụng; Refund và tồn kho an toàn; đủ Cancel guard | Terminal + OrderFailed | Event sau commit | Replay terminal | Chốt khi COMMITTED trái phép hoặc còn nghĩa vụ |
| T-06 | COMPENSATING | COMPENSATION_FAILED | Lỗi bù trừ cần phục hồi | Lỗi tạm thời vượt ngưỡng hoặc lỗi cuối cần theo dõi riêng | Lưu lỗi và lịch/hướng xử lý | Cảnh báo | Retry chỉ khi đủ điều kiện | Áp transition này cho EXPIRING |
| T-07 | COMPENSATION_FAILED | COMPENSATING | Tiếp tục được phép | Đến lịch lỗi tạm thời hoặc Operator có bằng chứng theo Runbook | Claim hợp lệ, lưu audit | Tiếp tục cùng nghĩa vụ/key | Replay kết quả | Tự sinh Refund key mới |
| T-08 | EXPIRING | EXPIRED | Nghĩa vụ hoàn tất | Claim hợp lệ; Capture/Refund đã rõ; tồn kho an toàn, guard/hoàn tác và Refund đủ | Terminal + OrderExpired | Event sau commit | Replay terminal | Chốt khi Capture/Commit hoặc Refund chưa rõ |
| T-09 | PENDING | PENDING | Capture FAILED được thử lại hoặc đang đối soát | FAILED phải đã xác minh không thu để cho lần mới; UNKNOWN/IN_PROGRESS chặn lần mới | Lưu Attempt và quyền thử lại/lịch | Hiển thị đúng hiện trạng | Không gia hạn TTL | Tự tạo Attempt nghiệp vụ mới |

## Saga

### 4.1. Ý nghĩa trạng thái Saga

| Trạng thái | Ý nghĩa |
|---|---|
| RUNNING | Luồng tiến còn quyền hoặc đang chuẩn bị bước tiếp theo |
| RECONCILING | Có operation cụ thể cần query/closure để xác minh |
| RECONCILIATION_REQUIRED | Lịch chính đã cạn nhưng nghĩa vụ chưa được phép bỏ |
| COMPENSATING | Đang đóng nhánh FAILURE, EXPIRY hoặc LATE_REFUND |
| COMPENSATION_FAILED | Nghĩa vụ bù trừ lỗi bền vững, cần retry nền/Operator |
| COMPLETED | Không còn nghĩa vụ Saga; không đồng nghĩa message đã được mọi consumer xử lý |

Branch (`SUCCESS`, `FAILURE`, `EXPIRY`, `LATE_REFUND`) được lưu riêng với state. Worker không được đổi branch chỉ bằng cách đổi Saga state.

RUNNING, RECONCILING, RECONCILIATION_REQUIRED, COMPENSATING, COMPENSATION_FAILED, COMPLETED lưu cạnh trường branch. Các trạng thái lỗi không xóa thông tin FAILURE/EXPIRY/LATE_REFUND. Trạng thái theo dõi có thể đổi dù Order terminal.

| ID | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| S-01 | RUNNING | RECONCILING | Command chưa rõ | Đúng intent, chưa có kết quả cuối | Lưu operation và lịch | Query đúng owner | Kế thừa lịch | Gửi key mới vì timeout |
| S-02 | RUNNING | COMPENSATING | Nhánh bù trừ thắng | Claim Order hợp lệ | Lưu branch | Chuẩn bị closure | Phục hồi branch | Bù trừ trước guard |
| S-03 | RECONCILING | RUNNING | Đã xác minh | Tiếp tục luồng chính hợp lệ | Ghi kết quả | Dẫn tới bước còn thiếu | Dùng bằng chứng lưu | Tạo Capture sau query SUCCEEDED |
| S-04 | RECONCILING | COMPENSATING | Kết quả cần bù trừ | Nhánh hợp lệ | Ghi kết quả và branch | Đối soát nghĩa vụ còn lại | Tiếp tục theo branch | Ghi đè terminal |
| S-05 | RECONCILING | RECONCILIATION_REQUIRED | Cạn lịch | Kết quả chưa rõ | Lưu lịch nền và audit | Cảnh báo | Query nền | Coi đã thất bại |
| S-06 | RECONCILIATION_REQUIRED | RECONCILING | Lịch nền hoặc bằng chứng mới | Operation còn đối soát được | Lưu lần query | Query đúng operation | Giữ lịch | Retry Refund FAILED cuối |
| S-07 | COMPENSATING | COMPENSATION_FAILED | Lỗi tạm thời quá ngưỡng | Chứng cứ lỗi và nghĩa vụ chưa xong | Ghi lỗi/lịch | Cảnh báo | Lỗi tạm thời retry nền | Đổi branch |
| S-08 | COMPENSATION_FAILED | COMPENSATING | Đủ điều kiện tiếp tục | Claim và chứng cứ hợp lệ | Lưu chủ sở hữu | Tiếp tục đúng key | Đối soát trước gửi | Đổi key né replay |
| S-09 | COMPENSATING | RECONCILING | Timeout bù trừ | Có intent chưa rõ | Ghi lịch theo operation | Query | Quay về branch cũ khi đủ bằng chứng | Tự chốt |
| S-10 | COMPENSATING | COMPLETED | Chốt nhánh hoặc đã hoàn Refund muộn | Tất cả nghĩa vụ đã xác minh | Ghi kết quả cùng terminal nếu terminal mới | Event chỉ nếu Order vừa terminal | Replay | Lặp OrderExpired |
| S-11 | COMPLETED | COMPENSATING | Capture muộn | Order EXPIRED, Refund muộn chưa hoàn tất | Ghi nghĩa vụ duy nhất, branch LATE_REFUND | Chỉ Refund | Replay cùng nghĩa vụ | Mở lại FAILED, Reserve/Capture |
| S-12 | RUNNING | COMPLETED | Order đã CONFIRMED | Commit và mọi nghĩa vụ Saga đã xác minh | Hoàn tất cùng T-01 nếu đã đủ, hoặc cập nhật sau | Outbox/Notification xử lý riêng | Kiểm nghĩa vụ mở sau restart | Hoàn tất vì chỉ thấy CONFIRMED |
| S-13 | COMPENSATING | RECONCILIATION_REQUIRED | Refund FAILED đã xác minh | Kết quả bền vững, đúng Capture | Audit và giữ nghĩa vụ | Cảnh báo Operator | Runbook | Retry tự động hoặc key v2 |

## Attempt và Refund

### 5.1. Multiple Payment Attempts

Một Order có một payment obligation nhưng có thể có nhiều Attempt tuần tự. Attempt mới chỉ được cấp khi Attempt trước `FAILED` cuối, evidence xác minh không thu tiền, loại lỗi cho phép thử lại, người dùng còn quyền và DB clock còn trước hạn. `UNKNOWN`, `IN_PROGRESS` hoặc intent đã được cấp quyền gửi đều chiếm slot hiện hành. Unique debit theo obligation bảo vệ cả trường hợp hai Attempt dùng key khác nhau.

```text
issueNextAttempt(orderId, userKey, payloadHash):
  begin
    lock Order -> Saga -> payment obligation -> current Attempt
    now := database_clock_after_lock()
    require Order=PENDING and now < expireAt
    require authenticated principal owns Order and consent is present
    require current Attempt absent OR verified FAILED/no-effect/retryable
    require no open capture intent and no successful debit for obligation
    create Attempt + stable command key + replay snapshot atomically
  commit
  return accepted snapshot; dispatcher sends only from durable intent
```

### 5.2. Refund semantics

Refund là operation độc lập, không phải trạng thái phụ của Capture. Nó tham chiếu đúng successful Capture, amount/currency và một refund obligation toàn phần. Retry/query dùng cùng identity. `FAILED` cuối không được né bằng key v2; `UNKNOWN` phải query Refund endpoint, không query Capture thay thế.

Payment là chủ kết quả. NOT_STARTED là chưa có tác dụng đã xác minh bắt đầu; đối với bên gọi, intent dispatch chưa rõ có thể che một Capture đã thu. IN_PROGRESS có bằng chứng đang xử lý; UNKNOWN là thiếu bằng chứng xác định ở bên gọi. FAILED và SUCCEEDED là kết quả cuối bất biến theo operation. Tombstone no-effect là bằng chứng đóng quyền, được ghi riêng hoặc như kết quả cuối không thu đã phân loại; không biến timeout thành lỗi có thể thử lại.

| Owner / operation | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| Payment / Capture | NOT_STARTED | IN_PROGRESS hoặc kết quả cuối | Nhận dispatch | Nghĩa vụ lock, Attempt/key đúng, chưa tombstone, gate hợp lệ | Journal và debit mock/kết quả nguyên tử nếu hoàn tất ngay | Thu tối đa một lần cấp Order | Query/replay theo Attempt | Bỏ qua con trỏ thành công hoặc sửa FAILED đã lưu |
| Order / Capture hoặc Refund | NOT_STARTED hoặc IN_PROGRESS | UNKNOWN | Mất phản hồi sau có quyền gửi | Không có snapshot cuối | Lưu chưa rõ/lịch, giữ identity | Query hoặc closure đúng operation | Giữ lịch và branch | Diễn giải 404 là không tác dụng |
| Payment / Capture hoặc Refund | IN_PROGRESS | FAILED hoặc SUCCEEDED | Bằng chứng cuối | Cùng operation, không ghi đè terminal | Ghi kết quả và ledger trong tx mock | Xác nhận tác dụng tương ứng | Replay snapshot | Tác dụng mới khi replay |
| Order / Capture hoặc Refund | UNKNOWN hoặc IN_PROGRESS | IN_PROGRESS, FAILED hoặc SUCCEEDED | Query được chứng cứ | Kiểm model operation, ID, amount/currency và claim | Ghi chứng cứ đã xác minh | Capture SUCCEEDED dẫn nhánh; Refund SUCCEEDED chỉ đóng nghĩa vụ | Đọc lại snapshot | Refund SUCCEEDED kích hoạt Capture |
| Payment / Refund | NOT_STARTED | IN_PROGRESS hoặc kết quả cuối | Nhận lệnh Refund | Đúng Capture thành công, toàn phần, một nghĩa vụ, branch đúng | Khóa nghĩa vụ, journal và credit mock/kết quả cùng tx nếu hoàn tất ngay | Refund tối đa một lần | Truy vấn Refund độc lập | Refund chưa xác minh Capture hoặc tái sinh key |

## Reservation

### 6.1. Ý nghĩa trạng thái Inventory

- `RESERVED`: lượng hàng đã bị giữ, chưa ghi bán; chỉ Commit hoặc Release/Cancel hợp lệ có thể thắng.
- `REJECTED`: Inventory xác minh không thể giữ; replay trả cùng snapshot.
- `COMMITTED`: lượng giữ đã chuyển thành bán. Release/Cancel thường bị từ chối.
- `RELEASED`: lượng đã được trả đúng một lần hoặc guard đã đóng Reserve muộn.

Commit, Release, Cancel và hoàn tác cùng serialize trên khóa Order/reservation ở Inventory. Đây là điều kiện chống race; thứ tự message đến broker hoặc thời gian response không phải điều kiện thắng.

| From | To | Trigger | Guard | Transaction cục bộ Inventory | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|
| Chưa giữ | RESERVED / REJECTED | Reserve | Lock Order và tồn, gate đúng, không Cancel guard | Guard/snapshot và giữ số lượng nguyên tử | Giữ đúng lượng hoặc từ chối | Query/replay | Reserve đến sau guard |
| Chưa giữ | Chưa giữ | Cancel | Nhánh cho phép và lệnh xác minh được | Ghi guard và snapshot | Chặn Reserve muộn | Replay guard | Trả tồn khi chưa giữ |
| RESERVED | COMMITTED | Commit | Intent và gate còn quyền; đúng reservation | Stock/journal áp dụng đúng một lần | Chuyển từ lượng giữ sang bán, khả dụng không tăng | Query / replay | Commit nếu Release/Cancel đã thắng |
| RESERVED | RELEASED | Release hoặc Cancel | Đúng nhánh, chứng cứ Capture đủ, đúng lượng | Stock/journal, guard khi cần | Trả lượng giữ đúng một lần | Query/replay | Trả tồn của đơn khác |
| COMMITTED | RELEASED | Hoàn tác riêng | Branch đã đóng Confirm, đúng Commit được xác minh | Cùng khóa, đảo tác dụng đúng một lần, lưu guard và audit | Trả lượng cam kết hợp lệ | Query/replay | Release/Cancel thường, hoàn tác cho CONFIRMED |

## Command execution và Outbox

| From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|
| Chưa cấp | Intent đã lưu | Xét quyền | Branch, clock, claim và snapshot hợp lệ | Ghi intent ở Order | Chưa gửi | Đọc lại intent | Gửi trước commit |
| Intent đã lưu | Có quyền dispatch, chưa rõ đã gửi | Worker được cấp quyền | Kiểm clock/claim dưới khóa Order | Ghi quyền gửi | HTTP sau commit, đích kiểm quyền | Query/closure nếu tác dụng chưa rõ | Coi thiếu trace là chưa gửi |
| Có quyền gửi | Đã gửi/chưa rõ | Gửi hoặc timeout | Đúng key và operation | Lưu trace/lịch | Query hoặc retry hợp lệ | Đối chiếu journal | Stale worker ghi đè |
| Có thể đã gửi | Đã xác minh hoặc đã chặn | Kết quả/closure | Chứng cứ đích authoritative hoặc intent chưa từng có quyền gửi | Journal/tombstone tại đích; lưu evidence riêng tại Order | Tiếp tục hoặc chốt nếu đủ guard | Replay | Chốt từ 404 |
| Outbox chưa xác nhận | Đã xác nhận phát | Broker confirm | Không bị return, claim publisher đúng | Cập nhật cùng eventId | Có thể redelivery | Inbox chống trùng, commit Task trước ACK | Event mới khi retry |

## 8. Guard, invariant và forbidden transitions

### 8.1. Invariant bắt buộc

1. Mỗi Order có đúng một kết quả terminal và tối đa một terminal event logic.
2. `CONFIRMED` đòi hỏi Capture `SUCCEEDED` và Reservation `COMMITTED` đã xác minh, tại điểm phân xử trước TTL.
3. `FAILED`/`EXPIRED` đòi hỏi không còn Capture có thể xuất hiện muộn mà chưa closure; nếu đã thu thì Refund phải được xác minh.
4. Hàng không được vừa `COMMITTED` vừa được Release/Cancel thường; hoàn tác Commit là operation riêng có audit.
5. Một payment obligation có tối đa một successful debit, bất kể số Attempt.
6. Retry không thay operation identity hoặc payload hash.
7. Claim/lease hết hạn chỉ tước quyền ghi/gửi mới; không xóa tác dụng của request đã được đích chấp nhận.
8. Outbox terminal commit cùng Order terminal; notification không được đổi Order.

### 8.2. Forbidden transitions

| Transition bị cấm | Lý do | Hành vi khi gặp |
|---|---|---|
| terminal Order → trạng thái khác | Vi phạm kết quả bất biến | Từ chối, audit; chỉ Saga late-refund được mở nghĩa vụ |
| PENDING → CONFIRMED khi `now >= expireAt` | TTL đã có quyền phân xử | Không Confirm; chạy closure/TTL |
| PENDING → FAILED/EXPIRED trực tiếp từ timeout | Timeout không phải evidence | RECONCILING/closure |
| UNKNOWN → FAILED do cạn retry | Cạn lịch không chứng minh không tác dụng | RECONCILIATION_REQUIRED |
| RESERVED → RELEASED khi Capture UNKNOWN | Có thể thu tiền muộn | Giữ nghĩa vụ, đối soát Capture |
| COMMITTED → RELEASED bằng Release thường | Mất dấu hoàn tác bán | Chỉ operation undo-commit được phép |
| Capture FAILED → SUCCEEDED cùng operation | Kết quả cuối bất biến | Cách ly/audit inconsistency |
| Refund FAILED cuối → retry bằng identity mới | Có thể hoàn hai lần | Operator/Runbook, query identity cũ |
| Saga COMPLETED → RUNNING | Mở lại luồng tiến | Chỉ COMPLETED → COMPENSATING cho late-refund đã định nghĩa |

## 9. Race conditions và cách phân xử

| Race | Khóa/điểm tuyến tính | Kết quả hợp lệ |
|---|---|---|
| Confirm và TTL | Order row + DB clock sau khóa | Chỉ một nhánh ghi branch/terminal |
| Attempt A và Attempt B | payment obligation/current Attempt | Chỉ một Attempt mới được cấp; request thua đọc snapshot |
| Commit và Release/Cancel | Inventory Order/reservation lock | Một tác dụng thắng; tác dụng còn lại replay/từ chối |
| Capture và capture-closure | Payment obligation lock | Debit hoặc tombstone thắng, không cả hai |
| Worker cũ và takeover | Order claim token + generation + destination gate | Worker cũ không được cấp quyền mới |
| Publisher duplicate và consumer retry | eventId Outbox + Inbox unique | Một Task logic, ACK sau commit |

## 10. Pseudocode transition quan trọng

```text
tryConfirm(orderId, claim):
  begin
    lock Order -> Saga -> capture evidence -> commit evidence
    now := database_clock_after_lock()
    require current claim/generation and lease > now
    require Order=PENDING and branch allows forward progress
    require now < expireAt
    require Capture=SUCCEEDED with matching Attempt/amount/currency
    require Reservation=COMMITTED with matching reservation/command
    set Order=CONFIRMED; close forward intents
    insert OrderConfirmed(eventId stable) into Outbox
    mark Saga COMPLETED only if no other obligation remains
  commit
```

```text
tryExpire(orderId, claim):
  begin
    lock Order -> Saga -> open intents/evidence
    now := database_clock_after_lock()
    require Order=PENDING and now >= expireAt
    require Capture != UNKNOWN
    claim EXPIRY branch; increment generation; close new forward dispatch
  commit
  reconcile/close Capture and Commit intents
  refund verified debit; release or undo verified inventory effect
  finalize EXPIRED only after every obligation has authoritative evidence
```

## 11. Bộ kiểm thử state machine

| ID | Setup và cạnh tranh | Kết quả phải chứng minh |
|---|---|---|
| SM-01 | Capture và Commit thành công trước TTL | CONFIRMED, một event, Saga không còn nghĩa vụ |
| SM-02 | Reserve REJECTED | Không Capture; FAILED sau closure |
| SM-03 | Capture timeout rồi query SUCCEEDED | Không Attempt mới; tiếp tục theo evidence |
| SM-04 | Capture timeout rồi query FAILED retryable | Có thể cấp đúng một Attempt mới trước TTL |
| SM-05 | Capture UNKNOWN đến hết lịch | RECONCILIATION_REQUIRED, không terminal mù |
| SM-06 | Confirm chờ khóa qua `expireAt` | TTL thắng vì clock lấy sau khóa |
| SM-07 | TTL scan trước hạn nhưng lấy khóa sau hạn | Được claim TTL; scan time không dùng làm guard |
| SM-08 | Commit timeout rồi query COMMITTED trước hạn | Confirm nếu guard clock vẫn hợp lệ |
| SM-09 | Reserve đến sau Cancel guard | Inventory từ chối, không trừ tồn |
| SM-10 | Release đua Commit | Chỉ một journal effect, tồn kho đúng |
| SM-11 | Commit xong, TTL thắng trước Confirm | Refund + undo-commit trước EXPIRED |
| SM-12 | Refund timeout rồi query SUCCEEDED | Không refund mới; chốt đúng nhánh |
| SM-13 | Refund FAILED cuối | Giữ nghĩa vụ/cảnh báo, không key v2 |
| SM-14 | Worker mất lease sau cấp quyền gửi | Đích gate/fencing và closure ngăn tác dụng trái phép |
| SM-15 | Crash sau effect trước response | Worker mới query cùng identity |
| SM-16 | Crash sau terminal trước publish | Outbox publisher phát lại cùng eventId |
| SM-17 | Hai client cấp Attempt đồng thời | Một Attempt thắng, request còn lại replay/conflict |
| SM-18 | Capture và closure đồng thời | Debit hoặc tombstone duy nhất |
| SM-19 | Notification redelivery | Một Inbox/Task logic, Order không đổi |
| SM-20 | Capture được phát hiện sau EXPIRED | Chỉ Saga late-refund mở; Order giữ EXPIRED |

## 12. Traceability và bàn giao

Các transition Order/Saga map tới AC trong bảng cuối; semantics thanh toán map BA-ORD-010..015, timeout/TTL map BA-ORD-016..021, terminal event map BA-NOT-001..004. API request/response cụ thể bàn giao Phase 3; schema, index, constraint và migration bàn giao Phase 4. Việc bàn giao không làm giảm các invariant của Phase 2.

## Truy vết các ca SM

| Case | Kiểm chứng |
|---|---|
| SM-01, SM-08, SM-21, SM-25 | AC-03.1, AC-03.2 và AC-10.3 |
| SM-02, SM-09, SM-22 | AC-02.2, AC-02.3, AC-06.2 |
| SM-03, SM-04, SM-05, SM-17 | AC-04.1, AC-05.1, AC-05.4, AC-10.2 |
| SM-06, SM-07, SM-14, SM-15, SM-18 | AC-06.1, AC-06.4, AC-09.2 |
| SM-10, SM-11, SM-12, SM-13, SM-16, SM-19, SM-26 | AC-04.2, AC-06.3, AC-07.1, AC-07.2, AC-07.4 |
| SM-20, SM-23, SM-24 | AC-07.3, AC-08.2, AC-08.3 |
