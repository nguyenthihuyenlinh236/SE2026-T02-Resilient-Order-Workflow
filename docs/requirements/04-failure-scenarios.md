# Initial Failure Scenarios – APP-08

| ID | Tình huống | Rủi ro | Xử lý dự kiến |
|---|---|---|---|
| EC-01 | Hết hàng | Không thể tiếp tục đơn | Từ chối reservation, không thanh toán, thông báo thất bại. |
| EC-02 | Payment thất bại sau khi giữ hàng | Hàng bị giữ không cần thiết | Nếu đã xác minh không thu tiền, lỗi được phép thử lại và còn TTL, giữ PENDING và Reservation. Chỉ giải phóng khi nhánh bù trừ đủ điều kiện đã claim. |
| EC-03 | Gateway lỗi/timeout | Không rõ tiền đã thu chưa | Tra cứu giao dịch; không tạo payment mới bằng khóa khác. |
| EC-04 | Inventory timeout | Không rõ reservation đã được tạo chưa | Truy vấn bằng định danh ổn định; cần Cancel guard nếu đã gửi Reserve chưa rõ kết quả. |
| EC-05 | Payment timeout | Có thể thu trùng hoặc giải phóng quá sớm | Đánh dấu chưa rõ kết quả, xác minh trước khi chốt. |
| EC-06 | Service crash giữa Saga | Quy trình dừng ở trạng thái trung gian | Khôi phục từ dữ liệu bền vững và tiếp tục/bù trừ. |
| EC-07 | Duplicate message | Lặp giữ hàng, thu tiền hoặc thông báo | Idempotent consumer, unique key và lưu trạng thái xử lý. |
| EC-08 | Outbox publisher crash | Sự kiện chưa phát hoặc phát rồi nhưng chưa đánh dấu | Phát lại; consumer chống trùng. |
| EC-09 | Compensation thất bại | Hàng/tiền chưa được hoàn tác | Phân loại lỗi tạm thời, kết quả chưa rõ và Refund FAILED bền vững. |
| EC-10 | Notification Service down | Khách hàng chưa nhận thông báo | Giữ sự kiện bền vững và retry sau khi phục hồi. |
| EC-11 | TTL Expired / đơn treo quá hạn | Đơn PENDING chiếm reservation vô thời hạn | Worker phát hiện, xác minh payment, giải phóng reservation và chốt EXPIRED khi đủ điều kiện. |

## EC-01 – Out of Stock
1. Order Service tạo đơn `PENDING`.
2. Inventory từ chối giữ hàng do không đủ tồn khả dụng.
3. Order claim `COMPENSATING`, xác minh không còn tác dụng phải bù trừ rồi chốt `FAILED`.
4. Không khởi tạo thanh toán.
5. Phát sự kiện thông báo thất bại.

## EC-02 – Payment Failed
1. Inventory giữ hàng.
2. Payment xác nhận thất bại.
3. Với lỗi không đủ số dư đã xác minh và còn TTL, giữ PENDING và Reservation, không đổi expireAt; khách đủ quyền có thể yêu cầu Attempt mới. Nếu lỗi không thể tiếp tục, chỉ claim COMPENSATING khi đủ điều kiện BR-04 và DT-PAYMENT.
4. Chỉ trong nhánh bù trừ đã claim, Inventory giải phóng đúng reservation khi an toàn.
5. Khi bù trừ nhánh thất bại hoàn tất, đơn chuyển FAILED và ghi OrderFailed.

## EC-03/EC-05 – Payment timeout hoặc kết quả chưa rõ
1. Ghi giao dịch với khóa idempotency ổn định.
2. Nếu timeout, trạng thái có thể là `UNKNOWN`.
3. Truy vấn trạng thái giao dịch.
4. Chỉ tiếp tục hoặc compensation sau khi có kết quả đủ tin cậy.
5. Nếu kết quả vẫn UNKNOWN hoặc IN_PROGRESS, chặn Attempt mới và giữ trạng thái chờ đối soát; không mặc định thất bại.
6. Nếu hai yêu cầu mới cùng đến sau một lỗi được thử lại, kiểm tra chỉ một yêu cầu được cấp Attempt; đối chiếu số Capture thành công của Order không vượt một.

## EC-04 – Inventory timeout
Sau timeout, GET 404 không chặn Reserve đến muộn. Kiểm thử cả hai thứ tự: Reserve trước Cancel thì giải phóng và lưu guard; Cancel trước Reserve thì Reserve không giữ hàng. Cả hai phải cung cấp bằng chứng bền vững trước khi Saga chốt theo BR-14.

## EC-06 – Service crash
Trạng thái Order/Saga và Outbox phải được lưu bền vững. Khi khởi động lại, tìm các Saga chưa hoàn tất và các đơn đã quá hạn chưa xử lý; truy vấn trạng thái của Inventory/Payment trước khi tiếp tục. Khi worker A mất lease và B tiếp quản, kết quả đến muộn từ A không được ghi đè hoặc tạo thêm event kết thúc.

## EC-07/EC-08 – Message duplicate / Outbox crash
Publisher có thể phát lại sự kiện. Consumer phải chống xử lý trùng. Phân biệt `eventId` với khóa định danh tác dụng nghiệp vụ; eventId trùng và payload giống không tạo thêm Task; payload khác bị cách ly. Sau retention hoặc restore, replay trong cửa sổ hỗ trợ vẫn phải chống trùng theo NFR-10.

## EC-09 – Compensation thất bại
Retry bằng cùng khóa cho lỗi tạm thời; đối soát UNKNOWN hoặc IN_PROGRESS. Refund FAILED đã xác minh và lưu bền vững phải tạo dấu vết can thiệp, giữ nghĩa vụ chưa hoàn tất, không tự retry hoặc sinh khóa v2. Nhánh hết hạn giữ Order EXPIRING, nhánh lỗi phục hồi từ COMPENSATION_FAILED về COMPENSATING trước FAILED.

## EC-10 – Notification Service down
Không đảo ngược trạng thái Order chỉ vì gửi thông báo thất bại. Crash trước commit Inbox/Task phải cho phép redelivery; crash sau commit nhưng trước ACK phải nhận lại mà không tạo Task thứ hai. Crash sau ACK phục hồi từ Task đã lưu; mô phỏng Notification down và xác minh Task được xử lý lại khi dịch vụ trở lại. Retry độc lập với Order.

## EC-11 – TTL Expired

### Ví dụ
- `createdAt = 10:00:00`
- `TTL = 15 phút`
- `expireAt = 10:15:00`
- Order vẫn `PENDING`, Inventory đã giữ 3 sản phẩm, payment chưa thành công và không ở trạng thái `UNKNOWN`.

### Luồng xử lý và kết quả cần kiểm tra

| Điều kiện | Kết quả mong đợi |
|---|---|
| DB clock đã đến expireAt, Capture chưa được gửi | Claim EXPIRING, chặn lệnh tiến mới, xử lý Reservation và chốt EXPIRED khi đủ bằng chứng. |
| Capture hoàn tất trước hạn, xác minh sau hạn | Không CONFIRMED ngay cả khi TTL Worker chưa claim. Hoàn tiền theo D-05 sau khi claim nhánh phù hợp. |
| Capture UNKNOWN khi đến hạn | Không claim, không giải phóng hoặc hoàn tiền dựa trên giả định, tiếp tục đối soát. |
| Capture IN_PROGRESS khi đến hạn | Có thể claim EXPIRING; không gửi lệnh tiến, không chốt hoặc bù trừ không an toàn khi kết quả chưa rõ. |
| Refund chưa xác định hoặc FAILED bền vững | Giữ EXPIRING; đối soát kết quả chưa rõ hoặc chuyển can thiệp đối với FAILED. |
| Capture thành công được phát hiện sau EXPIRED | Order giữ EXPIRED; Saga mở lại chỉ để Refund, không lặp OrderExpired. |
| Hai worker cạnh tranh hoặc worker hết lease | Chỉ claim hợp lệ được ghi kết quả; worker tiếp quản đọc lại đủ bằng chứng và tiếp tục từ trạng thái lưu. |

## Kịch bản tổng hợp EC-02, EC-05, EC-10 và EC-11

Dữ liệu minh họa kiểm thử: Order 300.000 đồng, TTL 15 phút, tồn ban đầu 10 sản phẩm, đặt 3 sản phẩm. Các giá trị này không là cấu hình bắt buộc. Khách đã đăng nhập, có quyền và đồng ý thanh toán khi đặt hàng.

| Thời gian | Sự kiện | Kết quả cần kiểm tra |
|---|---|---|
| 20:00 | Tạo Order, Reserve thành công | PENDING, khả dụng 7; Saga tự kích hoạt ATT-1 |
| 20:03 | ATT-1 thất bại do thiếu số dư, xác minh không thu | PENDING, khả dụng 7; khách có thể chủ động thử lại, expireAt vẫn 20:15 |
| 20:10 | Khách đủ quyền tạo ATT-2; tiền đã thu nhưng mất phản hồi | PENDING, ATT-2 UNKNOWN; khả dụng 7 |
| 20:12 | Khách yêu cầu thanh toán lại | Không tạo ATT-3; tiếp tục đối soát ATT-2 |
| 20:15 | Hết TTL, ATT-2 vẫn UNKNOWN | Không claim; PENDING, khả dụng 7 |
| 20:17 | Xác minh ATT-2 SUCCEEDED | Claim EXPIRING; không CONFIRMED |
| 20:18 | Refund toàn phần gắn ATT-2 và xử lý tồn kho đã xác minh | EXPIRED, khả dụng 10; một OrderExpired |
| 20:19 | Notification Service bị tắt | EXPIRED không đổi; event hoặc Task đã lưu được xử lý khi dịch vụ phục hồi |

### Kịch bản thành công với Inventory Commit

Dùng cùng số lượng và giá minh họa. Sau Reserve, khả dụng còn 7. ATT-1 đã cấp quyền và được xác minh thu đúng 300.000 đồng khi còn hạn. Confirm thành công chỉ tại DB clock trước expireAt. Kết quả cần quan sát là Order CONFIRMED, Reservation COMMITTED, khả dụng vẫn 7, một Capture thành công, một OrderConfirmed và Saga COMPLETED chỉ sau khi đã xác minh Commit. Thử phát lại Commit và gửi Release/Cancel muộn: không đổi khả dụng. Thứ tự Commit/Confirm, guard bảo vệ phần giữ và điểm phát OrderConfirmed được phân tích ở Phase 2 theo D-13.
