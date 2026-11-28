# 17. Lưu tiến trình Saga và phục hồi sau sự cố

Thiết kế Phase 2 theo BA `869ef9755ccdb1282822c9922c264ab4d01edeb1`. Các bước dưới đây là thiết kế cần hiện thực. Xem [State Machine](09-state-machine.md), [Workflow](10-saga-workflow-and-compensation.md) và [kiểm chứng](12-acceptance-criteria.md).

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

## Ranh giới giao dịch

| Owner | Cùng transaction | Ngoài transaction |
|---|---|---|
| Order | Snapshot quyền và tạo Order/Saga/replay; cấp Attempt/intent; xác nhận quyền dispatch; ghi kết quả có fencing; terminal + Outbox | HTTP nghiệp vụ và publish |
| Payment | Lock nghĩa vụ, kiểm journal/tombstone, ghi debit mock và kết quả; Refund toàn phần và audit cùng khóa | Contract xác minh quyền dispatch gọi vào Order với timeout hữu hạn, không có commit phân tán |
| Inventory | Lock luồng theo Order và hàng theo thứ tự ổn định; guard, stock và journal | Contract xác minh quyền dispatch, không đọc DB Order |
| Notification | Inbox và Task hoặc bản ghi quarantine commit trước ACK | Gửi giả lập, retry Task; không đổi Order |

Mỗi hop lỗi giữa chừng phục hồi theo kết quả đã lưu. Không ghép transaction của các service thành transaction phân tán.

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
