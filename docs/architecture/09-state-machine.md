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
| T-06 | COMPENSATING | COMPENSATION_FAILED | S-07 hoặc S-13 xác nhận nghĩa vụ bù trừ chưa hoàn tất | Lỗi tạm thời vượt ngưỡng, hoặc Refund FAILED cuối với reason/manual flag; chỉ nhánh FAILURE | Order/Saga lưu cùng reason, obligation, lịch hoặc manual flag | Cảnh báo; không chốt FAILED | S-08 tiếp tục đúng nghĩa vụ/key khi đủ điều kiện | Áp cho EXPIRING; coi Refund FAILED cuối là UNKNOWN |
| T-07 | COMPENSATION_FAILED | COMPENSATING | S-08 cho phép tiếp tục | Lỗi tạm thời đến lịch, hoặc Operator cung cấp quyết định/evidence hợp lệ theo Runbook; token/claim hiện hành | Lưu claim/audit và giữ nguyên branch/identity | Tiếp tục nghĩa vụ cũ; S-13 final FAILED không tự retry | Đối soát trước dispatch nếu effect chưa rõ | Tự sinh Refund key mới; chốt FAILED khi nghĩa vụ còn mở |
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
| S-13 | COMPENSATING | COMPENSATION_FAILED | Refund FAILED đã xác minh | Kết quả bền vững, đúng Capture/Refund; `reason=REFUND_FINAL_FAILED`, `manualIntervention=true` | Audit, giữ obligation và reason/flag | Cảnh báo Operator; không polling như UNKNOWN | Runbook/manual reconciliation | Retry tự động hoặc key v2 |
| S-14 | RECONCILING | COMPENSATING | Evidence cuối yêu cầu bù trừ | Operation/identity/hash khớp; branch hiện tại cho phép | Lưu evidence rồi trở lại branch bù trừ | Chạy nghĩa vụ tiếp theo | Worker hiện hành phân xử | Worker stale tự đổi branch |
| S-15 | RECONCILIATION_REQUIRED | COMPENSATING | Manual reconciliation cung cấp evidence cuối | Operator có quyền, evidence được audit và branch cần bù trừ | Lưu evidence + audit + reason | Tiếp tục obligation cũ | Không tạo operation identity mới | Coi xác nhận thủ công là effect |
| S-16 | COMPENSATION_FAILED | RECONCILING | Kết quả compensation trước đó thực ra chưa rõ | Chỉ áp dụng khi reason là timeout/unknown, không áp dụng `*_FINAL_FAILED` | Lưu operation/lịch | Query identity cũ | Trở về COMPENSATING khi có evidence | Poll Refund final FAILED |

## Attempt và Refund

### 5.1. Multiple Payment Attempts

Một Order có một payment obligation nhưng có thể có nhiều Attempt tuần tự. Attempt mới chỉ được cấp khi Attempt trước `FAILED` cuối, evidence xác minh không thu tiền, loại lỗi cho phép thử lại, người dùng còn quyền và DB clock còn trước hạn. `UNKNOWN`, `IN_PROGRESS` hoặc intent đã được cấp quyền gửi đều chiếm slot hiện hành. Unique debit theo obligation bảo vệ cả trường hợp hai Attempt dùng key khác nhau.

```text
issueNextAttempt(orderId, userKey, payloadHash):
  begin
    lock Order -> Saga -> payment obligation -> current Attempt
    now := database_clock_after_lock()
    if replay record exists for principal + orderId + userKey:
      require stored payloadHash = payloadHash
      return stored replay snapshot; do not create Attempt or intent
    require Order=PENDING and now < expireAt
    require authenticated principal owns Order and consent is present
    require Reservation=RESERVED with matching Order/quantity and still protected
    require branch permits forward progress and no Commit/Release/Cancel conflict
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

### 8.0. Ánh xạ Order status và Saga status

| Order | Saga hợp lệ | Ý nghĩa/giới hạn |
|---|---|---|
| PENDING | RUNNING, RECONCILING, RECONCILIATION_REQUIRED | Chưa có terminal; UNKNOWN có thể giữ PENDING lâu hơn TTL nhưng không gia hạn `expireAt` |
| COMPENSATING | COMPENSATING, RECONCILING, RECONCILIATION_REQUIRED, COMPENSATION_FAILED | Failure branch đã thắng; không cấp forward command mới |
| EXPIRING | COMPENSATING, RECONCILING, RECONCILIATION_REQUIRED, COMPENSATION_FAILED | Expiry branch đã thắng; Order không đổi sang COMPENSATION_FAILED |
| CONFIRMED | COMPLETED hoặc trạng thái delivery kỹ thuật tách biệt | Commit/Capture đã final; TTL bỏ qua |
| COMPENSATION_FAILED | COMPENSATION_FAILED | Failure branch chưa được phép chốt FAILED; S-08/T-07 phải tiếp tục hoặc chờ manual intervention |
| FAILED | COMPLETED | Tất cả nghĩa vụ đã đóng theo D-14; không mở lại forward workflow hoặc late Refund |
| EXPIRED | COMPLETED hoặc COMPENSATING/RECONCILING/RECONCILIATION_REQUIRED/COMPENSATION_FAILED cho LATE_REFUND | Order bất biến; chỉ xử lý late-refund obligation của EXPIRED |

Lifecycle không được trộn: Order là kết quả nghiệp vụ; Saga là điều phối; Attempt/Capture và Refund là hai operation Payment độc lập; Reservation/Commit/Release/undo thuộc Inventory. Một lifecycle không ghi đè final state của lifecycle khác. Outbox publish và Notification delivery tiếp tục độc lập sau terminal/Saga completion; lỗi delivery không chuyển Saga sang COMPENSATION_FAILED và không mở lại Order.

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
| SM-01 | Reserve, Capture và Commit thành công trước hạn | CONFIRMED, một event, một debit, Inventory COMMITTED |
| SM-02 | Hết hàng khi Reserve | COMPENSATING → FAILED; không Capture |
| SM-03 | Capture FAILED đã xác minh sau khi giữ hàng | Failure branch, Release xác minh, rồi FAILED; retryable có thể giữ PENDING theo ADR-SYNC-13 |
| SM-04 | Capture timeout | PENDING; Saga RECONCILING; Capture UNKNOWN |
| SM-05 | Cạn lịch Capture UNKNOWN | RECONCILIATION_REQUIRED; không release/refund/terminal mù |
| SM-06 | Order quá hạn nhưng Capture UNKNOWN | Không claim EXPIRING cho tới evidence/closure |
| SM-07 | Capture IN_PROGRESS tại hạn | Có thể claim EXPIRING; chưa compensation/terminal |
| SM-08 | Confirm và TTL cạnh tranh | Một branch thắng bằng lock + DB clock |
| SM-09 | Reservation UNKNOWN trong expiry | Query/Cancel guard; chưa EXPIRED |
| SM-10 | Release/Refund lỗi tạm thời vượt lịch ở failure branch | COMPENSATION_FAILED, reason retryable; retry nền cùng key |
| SM-11 | Release/Refund lỗi tạm thời vượt lịch ở expiry branch | Order giữ EXPIRING; Saga COMPENSATION_FAILED |
| SM-12 | Refund timeout | Refund UNKNOWN; RECONCILING; không chốt |
| SM-13 | Refund UNKNOWN cạn lịch | RECONCILIATION_REQUIRED; không key mới |
| SM-14 | Hai worker cùng claim | Một conditional update; loser đọc lại |
| SM-15 | Crash sau claim trước Release | Takeover sau lease; same key, không duplicate effect |
| SM-16 | Capture SUCCEEDED, Refund UNKNOWN | Capture không đổi; chờ Refund evidence |
| SM-17 | Capture replay ít nhất 10 lần cùng key | Một debit/effect, cùng operation snapshot |
| SM-18 | Capture thành UNKNOWN khi Order EXPIRING | Không release/refund/chốt; RECONCILING |
| SM-19 | Capture SUCCEEDED được phát hiện khi EXPIRING | Refund nếu cần; EXPIRED chỉ sau mọi compensation |
| SM-20 | Capture SUCCEEDED được phát hiện sau EXPIRED | Order giữ EXPIRED; một LATE_REFUND obligation |
| SM-21 | Capture hoàn tất trước hạn nhưng xác minh sau hạn | Không Confirm; xử lý EXPIRING và Refund theo ADR-SYNC-01/03 |
| SM-22 | Reserve đến muộn sau Cancel/Release guard | Không reservation mồ côi; effect bị chặn hoặc được Release đúng một lần |
| SM-23 | Notification Service ngừng hoạt động | Order không đổi; Task retry/phục hồi độc lập |
| SM-24 | Publish thành công rồi crash trước đánh dấu | Publish lại cùng eventId; Inbox dedupe |
| SM-25 | Payment identity hoặc amount/currency sai | Không Confirm; cách ly/audit evidence sai |
| SM-26 | Refund FAILED đã xác minh | COMPENSATION_FAILED + manual flag; không polling/key v2 |
| SM-27 | Gate timeout trong local transaction đích | Rollback effect/journal success; query Gate/operation rồi retry cùng command key |
| SM-28 | Closure cũ tới sau Attempt mới | Chỉ replay/tombstone Attempt cũ; Attempt mới không bị vô hiệu hóa |
| SM-29 | Commit và Release/Cancel hai thứ tự | Một journal effect thắng trên cùng Inventory lock |
| SM-30 | Commit thắng nhưng Confirm thua TTL | Refund + undo-commit trước EXPIRED |
| SM-31 | Takeover còn hạn | Tiếp tục đúng operation/key nếu branch/guard còn quyền |
| SM-32 | Worker stale gửi compensation | Gate từ chối; evidence có thể được tiếp nhận riêng, worker không có quyền điều phối |

## 12. Traceability và bàn giao

Các transition Order/Saga map tới FR-01..17, BR-01..22, EC-01..11, UC-01..11, D-01..14, NFR-01..13 và ADR-SYNC-01..19 thực tế trong BA. Payment/Attempt map FR-05/08/14/15/16, BR-01/07/13/15/16/19/20/22, D-02/04/05/14; TTL/recovery map FR-11/13/14/15, BR-10/13/15/17/22, D-03/04/06/10/13; terminal event map FR-10, BR-09/12/18, D-09 và NFR-06. API cụ thể bàn giao Phase 3; schema/index/constraint bàn giao Phase 4.

## Truy vết các ca SM

| Case | Kiểm chứng |
|---|---|
| SM-01, SM-08, SM-21, SM-25 | AC-03.1, AC-03.2, AC-10.3, AC-13.2 |
| SM-02, SM-09, SM-22 | AC-02.2, AC-02.3, AC-06.2, AC-13.1 |
| SM-03, SM-04, SM-05, SM-17 | AC-04.1, AC-05.1, AC-05.4, AC-10.2, AC-11.5 |
| SM-06, SM-07, SM-14, SM-15, SM-18 | AC-06.1, AC-06.4, AC-09.2, AC-09.3 |
| SM-10, SM-11, SM-12, SM-13, SM-16, SM-19, SM-26 | AC-04.2, AC-06.3, AC-07.1/07.2/07.4, AC-09.4 |
| SM-20, SM-23, SM-24 | AC-07.3, AC-08.2/08.3, AC-08.4 |
| SM-27, SM-28, SM-31, SM-32 | AC-09.2/09.3, AC-13.3/13.4 |
| SM-29, SM-30 | AC-06.2/06.3, AC-10.1, AC-13.5 |
