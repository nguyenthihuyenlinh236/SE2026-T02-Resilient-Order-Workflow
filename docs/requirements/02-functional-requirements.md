# Functional Requirements – APP-08

| ID | Tên | Mô tả / tiêu chí |
|---|---|---|
| FR-01 | Tạo đơn hàng | Tạo Order ID duy nhất và trạng thái `PENDING`. |
| FR-02 | Kiểm tra dữ liệu | Từ chối sản phẩm không hợp lệ, số lượng không dương hoặc dữ liệu bắt buộc thiếu. |
| FR-03 | Giữ hàng | Chỉ giữ hàng khi đủ tồn khả dụng; lưu reservation theo đơn. |
| FR-04 | Từ chối giữ hàng | Nếu không đủ hàng, từ chối reservation và xử lý nhánh thất bại. |
| FR-05 | Thanh toán giả lập | Payment Service mô phỏng Capture, lưu kết quả bền vững và cho phép truy vấn lại theo định danh ổn định. Hỗ trợ một nghĩa vụ với nhiều Attempt, mỗi Attempt có định danh và kết quả bền vững. Payment tự xác minh dữ liệu thanh toán; trigger hybrid theo FR-16. |
| FR-06 | Chống thanh toán trùng | Retry kỹ thuật dùng lại định danh và khóa của Attempt. Hai yêu cầu mới cạnh tranh phải được phân xử nguyên tử; cả Order có tối đa một Capture thành công. |
| FR-07 | Giải phóng hàng | Khi nhánh bù trừ yêu cầu, giải phóng đúng reservation. Nếu Reserve đã gửi và chưa rõ kết quả, phải xác minh Cancel guard theo BR-14. |
| FR-08 | Hoàn tiền | Nếu tiền đã thu nhưng đơn không thể hoàn tất và chính sách yêu cầu hủy, hoàn toàn bộ khoản đã xác minh bằng một nghĩa vụ Refund logic liên kết đúng Capture thành công. Refund FAILED bền vững chuyển can thiệp theo BR-16. |
| FR-09 | Xác nhận đơn | Chỉ xác nhận khi reservation của đơn đã xác minh giữ thành công và hàng vẫn được bảo vệ theo D-13, payment được xác minh `SUCCEEDED`, Order vẫn ở `PENDING` và phép cập nhật có điều kiện từ `PENDING` sang `CONFIRMED` thành công khi DB clock còn nhỏ hơn `expireAt`. Nếu nhánh hết hạn đã chuyển `PENDING` sang `EXPIRING` thành công trước, không được xác nhận lại đơn; nếu payment đã thu tiền thì đối soát và hoàn tiền theo chính sách. |
| FR-10 | Gửi thông báo | Thông báo nội bộ hoặc giả lập. Tiếp nhận event kết thúc vào Inbox và tạo Notification Task cùng transaction trước ACK; phát hiện duplicate và cách ly payload lỗi/xung đột; phục hồi Task từ trạng thái bền vững (D-10). |
| FR-11 | Retry | Retry lỗi tạm thời bằng cùng khóa theo giới hạn số lần và backoff. Đối soát thao tác chưa rõ hoặc đang thực hiện theo D-04. |
| FR-12 | Compensation | Điều phối, thực hiện và theo dõi hành động bù trừ. |
| FR-13 | Khôi phục Saga | Tiếp tục Saga chưa hoàn tất từ dữ liệu bền vững sau restart; claim cũ không được ghi đè. Mở lại Saga của Order EXPIRED chỉ để xử lý Refund muộn. |
| FR-14 | Theo dõi và đối soát | Lưu định danh liên quan, bằng chứng, trạng thái từng bước và lịch đối soát; cảnh báo khi vượt ngưỡng. Cho phép tra cứu Order/Saga và Payment/Refund/Reservation liên quan. Khi cần can thiệp, phát cảnh báo, lưu nguyên nhân, bằng chứng và kết quả trong Audit Log, xử lý theo Recovery Runbook (D-14). |
| FR-15 | Xử lý hết hạn tự động | Order Service gán `expireAt`; TTL Worker phát hiện đơn quá hạn, xác minh trạng thái thanh toán, claim nhánh hết hạn bằng cập nhật có điều kiện từ `PENDING` sang `EXPIRING`, giải phóng reservation và hoàn tiền nếu cần, chốt `EXPIRED` khi đủ điều kiện và phát sự kiện `OrderExpired`. Không claim hết hạn khi payment còn `UNKNOWN`. |
| FR-16 | Cấp quyền và kích hoạt thanh toán | Kiểm tra đăng nhập, quyền Order và quyền tạo lần thanh toán. Tự kích hoạt lần đầu sau Reserve và đồng ý tại đặt hàng. Sau lỗi được phép thử lại và đã xác minh không thu tiền, cho phép khách chủ động thử lại khi còn TTL; chặn khi UNKNOWN/IN_PROGRESS. Trả thông tin để Frontend hiển thị quyền thử lại hoặc trạng thái xử lý. |
| FR-17 | Commit Reservation | Cam kết hàng của đơn thành công đúng một lần; COMMITTED không trở về khả dụng qua Release/Cancel thông thường. Khôi phục nghĩa vụ Commit để Saga chỉ hoàn tất sau xác minh. Thứ tự kỹ thuật theo D-13. |

## Đặc tả FR-15 – Xử lý hết hạn tự động

### Tiền điều kiện
- Đơn có `expireAt` hợp lệ.
- Đơn chưa kết thúc theo trạng thái nghiệp vụ.
- Worker hoặc cơ chế khôi phục có thể tìm các đơn quá hạn chưa xử lý.
- Giá trị TTL và quy tắc claim tuân theo `06-design-decisions.md`.

### Luồng chính
1. Worker tìm đơn đang `PENDING` với DB clock tại thời điểm phân xử đã đến hoặc vượt `expireAt`.
2. Worker xác minh trạng thái payment trước khi claim. Nếu payment là `UNKNOWN`, không được chuyển đơn sang nhánh hết hạn; tiếp tục đối soát.
3. Khi đủ điều kiện D-06, kể cả Capture IN_PROGRESS, Worker thực hiện cập nhật có điều kiện `PENDING -> EXPIRING`.
4. Chỉ worker cập nhật thành công mới được xử lý nhánh hết hạn. Worker khác phải đọc lại trạng thái hiện tại và không được ghi đè.
5. Nếu Order đã được chuyển sang `CONFIRMED` trước đó, Worker bỏ qua đơn và không được chuyển đơn sang `EXPIRING` hoặc `EXPIRED`.
6. Nếu Order đã chuyển sang `EXPIRING`, không được xác nhận lại đơn, kể cả khi callback payment đến sau đó.
7. Claim không cấp quyền bù trừ. Trước Release, Cancel hoặc Refund, áp dụng guard Capture theo D-06, kể cả lệnh đã cấp quyền chưa rõ đã gửi. Nếu Commit chưa rõ, giữ nghĩa vụ tồn kho mở theo D-13. Khi đủ điều kiện mới Release đúng hàng hoặc dùng Cancel guard; GET 404 không đủ.
8. Chỉ yêu cầu Refund toàn phần cho Capture SUCCEEDED đã xác minh và đúng nghĩa vụ nhánh hết hạn theo D-05.
9. Chỉ chốt `EXPIRED` khi Capture và Refund không còn `UNKNOWN` hoặc `IN_PROGRESS`, các reservation cần giải phóng đã được xác nhận giải phóng, bằng chứng guard và việc xử lý Commit đã được xác minh khi áp dụng, và các khoản refund bắt buộc đã được xác minh hoàn tất.
10. Ghi thay đổi trạng thái và sự kiện `OrderExpired` vào Outbox theo cơ chế lưu bền vững; Notification Service nhận sự kiện và gửi thông báo.

### Ngoại lệ
- **Payment `UNKNOWN`:** tiếp tục truy vấn/đối soát; không mặc định là thất bại, không giải phóng reservation và không hoàn tiền.
- **Payment thành công đến muộn sau `EXPIRED`:** giữ Order EXPIRED, chỉ mở lại Saga cho Refund muộn theo BR-15; không phát thêm event kết thúc.
- **Inventory không phản hồi:** retry/truy vấn reservation bằng cùng khóa idempotency; không giả định đã giải phóng.
- **Refund không phản hồi hoặc kết quả chưa rõ:** truy vấn/đối soát refund; không tạo refund mới bằng khóa khác và không tuyên bố đã hoàn tiền thành công.
- **Compensation thất bại:** giữ Order EXPIRING, lưu lỗi tại Saga. Retry lỗi tạm thời; Refund FAILED bền vững cần can thiệp theo FR-14.
- **Worker ngừng hoạt động:** khi phục hồi, quét lại các đơn quá hạn và Saga chưa hoàn tất; tiếp tục từ trạng thái bền vững, không lặp tác dụng phụ đã hoàn tất.
- **Hai worker cùng claim:** chỉ một cập nhật `PENDING -> EXPIRING` được thành công; worker còn lại phải đọc trạng thái hiện tại.
- **Payment và TTL cạnh tranh:** áp dụng D-01 trong `06-design-decisions.md`. Không được để cùng một Order vừa `CONFIRMED` vừa `EXPIRED`.
