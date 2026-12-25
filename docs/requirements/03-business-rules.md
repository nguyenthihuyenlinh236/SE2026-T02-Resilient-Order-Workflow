# Business Rules – APP-08

| ID | Quy tắc | Kiểm soát |
|---|---|---|
| BR-01 | Không xác nhận đơn khi thiếu điều kiện | Chỉ xác nhận khi reservation đã được xác minh giữ thành công và hàng được bảo vệ theo D-13, payment được xác minh `SUCCEEDED`, Order vẫn ở `PENDING` và conditional update từ `PENDING` sang `CONFIRMED` thành công khi DB clock còn nhỏ hơn `expireAt`. Nếu đơn đã chuyển sang `EXPIRING`, không được xác nhận lại; nếu tiền đã thu, phải đối soát và hoàn tiền theo chính sách. |
| BR-02 | Không giữ vượt tồn khả dụng | Kiểm tra và cập nhật tồn kho nguyên tử. |
| BR-03 | Không thu tiền hai lần | Khóa ổn định theo Attempt, phân xử nguyên tử khi tạo Attempt và bảo đảm tối đa một Capture thành công trên một Order. |
| BR-04 | Giải phóng hàng khi payment thất bại | Giải phóng hàng khi Order đã đủ căn cứ vào nhánh thất bại và đã claim bù trừ. Nếu đã xác minh không thu tiền, lỗi được phép thử lại và Order còn hạn, giữ PENDING và Reservation; chỉ khách đủ quyền chủ động tạo Attempt mới, không gia hạn. |
| BR-05 | Không giải phóng hàng của đơn khác | Reservation phải gắn với Order ID/Reservation ID duy nhất. |
| BR-06 | Không sai thứ tự nghiệp vụ | Chỉ thanh toán sau khi giữ hàng đã xác minh và có quyền theo D-11. Saga tự kích hoạt lần đầu; lần nghiệp vụ tiếp theo do khách chủ động. |
| BR-07 | Timeout không đồng nghĩa thất bại | Với payment chưa rõ kết quả, truy vấn/đối soát trước khi quyết định compensation. |
| BR-08 | Compensation idempotent | Lệnh giải phóng/hoàn tiền gửi lặp không lặp tác dụng phụ. |
| BR-09 | Không gửi thông báo sai trạng thái | Chỉ phát thông báo từ trạng thái nghiệp vụ đã lưu bền vững. |
| BR-10 | Không bỏ quên Saga | Saga chờ, bù trừ hoặc bù trừ lỗi phải được theo dõi và khôi phục. |
| BR-11 | Không tái sử dụng khóa với payload khác | Cùng khóa nhưng payload khác phải bị từ chối/báo xung đột. |
| BR-12 | Phân biệt trạng thái nghiệp vụ và phát sự kiện | Trạng thái Order, Outbox và Notification là các trạng thái khác nhau. |
| BR-13 | Tự động hủy đơn quá hạn và giải phóng tồn kho | Khi DB clock tại thời điểm phân xử đã đến hoặc vượt `expireAt`, hệ thống xem xét hết hạn nếu Order chưa kết thúc. Chỉ claim nhánh hết hạn khi payment không ở trạng thái `UNKNOWN`. Sau khi qua guard BR-13.3, chỉ giải phóng hàng được phép trả và hoàn tiền cho Capture đã xác minh khi nhánh yêu cầu. Chỉ chốt `EXPIRED` khi các điều kiện kết thúc và bù trừ bắt buộc đã được xác minh. |

## Chi tiết BR-13 – Order Expiration / TTL

### BR-13.1 – Thời hạn

- Order Service lưu `createdAt` và `expireAt` khi tạo đơn.
- Công thức: `expireAt = createdAt + TTL`.
- TTL mặc định đề xuất: 15 phút.
- Retry tạo đơn không tự động gia hạn TTL.
- Dùng thời gian chuẩn thống nhất; khuyến nghị lưu timestamp UTC.

### BR-13.2 – Điều kiện kích hoạt

Đơn được xem xét hết hạn khi:

- DB clock tại thời điểm phân xử đã đến hoặc vượt `expireAt`.
- Order vẫn ở trạng thái `PENDING`.
- Capture `UNKNOWN` chặn claim; Capture `IN_PROGRESS` cho phép claim nhưng phải tiếp tục đối soát và chặn bù trừ không an toàn.
- Không có tiến trình khác đã claim nhánh hết hạn thành công.

Order Service sử dụng conditional update để chuyển `PENDING` sang `EXPIRING`. Chỉ tiến trình cập nhật thành công mới được tiếp tục xử lý hết hạn. Nếu Order đã `CONFIRMED`, tiến trình hết hạn phải dừng; nếu Order đã `EXPIRING`, các tiến trình khác không được xác nhận đơn.

### BR-13.3 – Giải phóng hàng

- Claim hết hạn không cấp quyền bù trừ hay chốt. Trước Release, Cancel hoặc Refund, xác minh Capture theo D-06, kể cả lệnh đã cấp quyền nhưng chưa rõ đã gửi. Khi UNKNOWN hoặc IN_PROGRESS, giữ nghĩa vụ mở và đối soát.
- Nếu có reservation, Order Service yêu cầu Inventory Service giải phóng đúng reservation.
- Inventory Service ghi nhận kết quả bền vững và bảo đảm lệnh idempotent.
- Nếu chưa có reservation, không được tăng tồn. Nếu Commit đang chưa rõ hoặc đã thành công trước khi chốt đơn, cần xử lý theo BR-21; Release/Cancel thông thường không hoàn tác Commit.
- Nếu giải phóng thất bại hoặc kết quả chưa rõ, chỉ retry lỗi tạm thời đủ điều kiện bằng cùng khóa; đối soát kết quả chưa rõ và chuyển xử lý lỗi cuối; không giả định reservation đã được giải phóng.
- GET 404 không loại trừ Reserve đến muộn. Khi đủ guard bù trừ, dùng Cancel guard bền vững theo BR-14 nếu Reserve vẫn có thể đến muộn.

### BR-13.4 – Chốt `EXPIRED`

Chỉ chốt `EXPIRED` khi đáp ứng tất cả điều kiện áp dụng:

1. Đơn đã quá hạn và nhánh hết hạn đã được claim thành công.
2. Không có thanh toán thành công hợp lệ cho phép xác nhận đơn theo quy tắc BR-13.5.
3. Capture và Refund liên quan không còn `UNKNOWN` hoặc `IN_PROGRESS`.
4. Nghĩa vụ tồn kho đã được giải quyết, gồm hoàn tác Commit có kiểm soát nếu phát sinh theo thiết kế D-13. Nếu Reserve vẫn có thể đến muộn, Inventory phải cung cấp bằng chứng Cancel guard bền vững.
5. Nếu payment đã thu tiền nhưng đơn không thể xác nhận, việc hoàn tiền bắt buộc đã được xác minh thành công.
6. Trạng thái Order và sự kiện `OrderExpired` được ghi bền vững thông qua Outbox trong cùng giao dịch lưu trữ phù hợp.

Nếu compensation chưa hoàn tất, giữ Order `EXPIRING`, ghi lỗi tại Saga và xử lý theo BR-16. Không được chốt `EXPIRED` chỉ vì đã gửi yêu cầu giải phóng hàng hoặc hoàn tiền.

### BR-13.5 – Thanh toán và hết hạn đồng thời

- Dùng conditional update hoặc cơ chế tương đương để ngăn Order vừa `CONFIRMED` vừa `EXPIRED`.
- Chỉ một nhánh được phép claim chuyển trạng thái từ `PENDING`: xác nhận đơn (`CONFIRMED`), bắt đầu hết hạn (`EXPIRING`) hoặc bắt đầu bù trừ lỗi (`COMPENSATING`).
- Nhánh xác nhận chỉ được cập nhật `PENDING -> CONFIRMED` khi reservation đã được xác minh giữ thành công và hàng được bảo vệ theo D-13, payment được xác minh `SUCCEEDED`, DB clock tại phép cập nhật nhỏ hơn `expireAt`, và cập nhật có điều kiện thành công.
- Nhánh hết hạn chỉ được cập nhật `PENDING -> EXPIRING` khi DB clock tại thời điểm phân xử đã đến hoặc vượt `expireAt`, payment không còn `UNKNOWN`, và cập nhật có điều kiện thành công.
- Nếu nhánh xác nhận thắng, tiến trình hết hạn không được chuyển đơn sang `EXPIRING` hoặc `EXPIRED`.
- Nếu nhánh hết hạn thắng, không được chuyển đơn từ `EXPIRING` hoặc `EXPIRED` trở lại `CONFIRMED`.
- Payment đến muộn sau khi đơn đã hết hạn không làm đơn được xác nhận trở lại. Nếu tiền đã thu, hệ thống phải đối soát và hoàn tiền theo chính sách.
- Nếu payment là `UNKNOWN`, không claim nhánh hết hạn, không giải phóng reservation và không hoàn tiền dựa trên giả định. Tiếp tục truy vấn/đối soát đến khi có kết quả xác định hoặc chuyển sang xử lý thủ công theo quyết định thiết kế.

## Quy tắc tồn kho

`Available Stock = On-hand Stock - Reserved Stock - Other Commitments`

`Requested Quantity <= Available Stock`

Kiểm tra và cập nhật số lượng phải nguyên tử. Khi hết hạn, chỉ giải phóng lượng hàng thuộc reservation của đơn đó.

`Other Commitments` cần được định nghĩa rõ trong thiết kế triển khai để tránh trừ trùng những lượng hàng đã được tính trong `Reserved Stock`.

## Idempotency

- `eventId`: định danh duy nhất của một sự kiện; giữ nguyên qua các lần retry phát sự kiện.
- `commandId`/`idempotencyKey`: định danh một tác dụng nghiệp vụ; giữ nguyên qua các lần retry cùng một tác dụng.
- Payment, reservation, release, refund và expire workflow phải chống xử lý lặp.
- Dùng khóa ổn định, unique constraint và lưu kết quả xử lý.
- Cùng khóa và cùng payload phải trả lại kết quả đã lưu; cùng khóa nhưng payload khác phải bị từ chối hoặc báo xung đột.
- Consumer cần chống xử lý trùng sự kiện; không được tạo tác dụng phụ nghiệp vụ lần thứ hai khi nhận lại cùng `eventId`.

## Bất biến kết thúc và phục hồi

| ID | Quy tắc | Kiểm soát |
|---|---|---|
| BR-14 | Ngăn Reserve đến muộn | Khi Reserve đã gửi và kết quả chưa rõ, GET 404 không loại trừ giữ hàng đến muộn. Cancel giải phóng reservation đã tồn tại hoặc lưu guard khi chưa có reservation. Saga cần bằng chứng guard bền vững trước FAILED/EXPIRED khi tác dụng đó còn có thể xảy ra. |
| BR-15 | Trạng thái cuối bất biến | CONFIRMED, FAILED và EXPIRED không đổi. Capture xác minh sau hạn không cho phép xác nhận, kể cả khi tiền được thu trước hạn. Sau EXPIRED chỉ mở lại Saga COMPLETED → COMPENSATING để Refund muộn, không chạy Reserve/Capture hoặc phát thêm event kết thúc. |
| BR-16 | Bù trừ và hoàn tiền an toàn | Nhánh lỗi phục hồi COMPENSATION_FAILED → COMPENSATING trước FAILED. Nhánh hết hạn giữ EXPIRING khi bù trừ lỗi. Chỉ Refund toàn phần cho khoản Capture thành công đã xác minh. Refund FAILED bền vững yêu cầu can thiệp có audit, giữ nghĩa vụ chưa giải quyết, không tự retry kết quả đó hoặc đổi khóa. |
| BR-17 | Điều kiện kết thúc Saga | Saga chỉ COMPLETED khi đã xử lý đủ nghĩa vụ của nhánh, gồm Commit đã xác minh đối với đơn thành công. FAILED/EXPIRED cần bằng chứng tồn kho an toàn, kết quả Capture đã rõ và Refund bắt buộc đã xác minh thành công. Saga mở lại chỉ trở về COMPLETED sau Refund muộn đã xác minh. |
| BR-18 | Thông báo bền vững | Notification tiếp nhận bằng Inbox và Task cùng giao dịch trước ACK. Duplicate không tạo thêm Task; payload xung đột bị cách ly. Retry hoặc lỗi thông báo không đổi trạng thái Order cuối. |
| BR-19 | Quyền thanh toán | Chỉ người dùng đã đăng nhập, có quyền đối với Order và yêu cầu thanh toán mới được cấp quyền thu tiền. Retry kỹ thuật và recovery tiếp tục theo quyền đã cấp dù phiên hết hạn. |
| BR-20 | Payment Attempt | Order có một nghĩa vụ, mỗi Attempt có định danh và khóa riêng. UNKNOWN/IN_PROGRESS chặn lần mới. Không ghi đè FAILED đã lưu; Retry kỹ thuật dùng khóa cũ. Payment xác minh điều kiện, số dư, amount/currency từ nguồn tin cậy; Refund liên kết đúng Capture đã thành công. |
| BR-21 | Cam kết tồn kho | RESERVED là giữ tạm; COMMITTED là đã cam kết bán. Commit idempotent. Release/Cancel thông thường không giải phóng COMMITTED hoặc lượng hàng cần bảo vệ cho Order CONFIRMED. Nếu phải hoàn tác Commit trước khi Order kết thúc, dùng nghiệp vụ được kiểm soát theo D-13. |
| BR-22 | Đối soát có bằng chứng | Giữ nghĩa vụ mở cho đến khi xác minh, ghi Audit Log và xử lý theo Runbook. Chỉ thao tác trong quyền được thiết kế. |
