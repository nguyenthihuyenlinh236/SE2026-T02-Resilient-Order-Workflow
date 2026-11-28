# General Use Cases – APP-08

## UC-01 – Place Order

**Tác nhân chính:** End User  
**Thành phần chính:** Order Service

### Tiền điều kiện
- Yêu cầu có dữ liệu hợp lệ.
- Sản phẩm và số lượng được cung cấp.

### Luồng chính
1. Người dùng gửi yêu cầu đặt hàng.
2. Order Service xác thực dữ liệu.
3. Tạo Order ID và lưu `PENDING`.
4. Ghi `createdAt` và `expireAt`.
5. Khởi tạo Saga và yêu cầu giữ hàng.
6. Trả Order ID/trạng thái ban đầu cho người dùng.

### Ngoại lệ
- Dữ liệu không hợp lệ: từ chối yêu cầu.
- Yêu cầu trùng: trả kết quả của yêu cầu đã được nhận diện bằng idempotency key.

## UC-02 – Reserve Inventory

**Tác nhân chính:** Order Service  
**Service phối hợp:** Inventory Service

1. Order Service gửi lệnh giữ hàng với order/reservation ID ổn định.
2. Inventory kiểm tra tồn khả dụng và cập nhật nguyên tử.
3. Nếu đủ hàng, ghi reservation `RESERVED`.
4. Nếu thiếu hàng, từ chối reservation.
5. Nếu timeout, Order Service truy vấn hoặc retry idempotent.

## UC-03 – Process Payment

**Tác nhân chính:** Order Service  
**Service phối hợp:** Payment Service

1. Sau khi giữ hàng thành công và đủ điều kiện trigger theo Q-10, Order Service yêu cầu Capture.
2. Payment Service kiểm tra Idempotency Key.
3. Payment xử lý và lưu kết quả.
4. Nếu thành công hợp lệ, Saga tiếp tục xác nhận đơn.
5. Nếu Capture thất bại, đánh giá điều kiện BR-04 trước khi claim bù trừ. Chính sách lần thử thanh toán chờ Q-10.
6. Nếu kết quả `UNKNOWN` hoặc `IN_PROGRESS`, truy vấn/đối soát trước khi quyết định.

## UC-04 – Compensate Failed Order

**Tác nhân chính:** Order Service

1. Phát hiện bước bắt buộc thất bại.
2. Ghi Saga ở trạng thái `COMPENSATING`.
3. Giải phóng reservation nếu đã giữ hàng; lưu bằng chứng Cancel guard nếu Reserve chưa rõ (BR-14).
4. Hoàn tiền nếu tiền đã thu và nghiệp vụ yêu cầu.
5. Retry lỗi tạm thời, đối soát bước chưa rõ, chuyển can thiệp nếu Refund FAILED bền vững.
6. Chỉ chốt trạng thái kết thúc khi điều kiện bù trừ đã đáp ứng.
7. Phát sự kiện thông báo.

## UC-05 – Notify Order Result

**Tác nhân chính:** Notification Service

1. Nhận sự kiện nghiệp vụ từ Outbox/message broker.
2. Ghi Inbox và Notification Task cùng transaction trước ACK. Cách ly message lỗi hoặc payload xung đột, không tạo Task trùng.
3. Gửi thông báo thành công, thất bại hoặc hết hạn.
4. Lưu kết quả.
5. Retry lỗi tạm thời; không thay đổi trạng thái nghiệp vụ của Order.

## UC-06 – Expire Order / TTL Cleanup

**Tác nhân chính:** TTL Worker / Expiration Scheduler  
**Thành phần phối hợp:** Order, Inventory, Payment, Notification

### Mục tiêu
Tự động xử lý đơn vượt thời hạn thanh toán, tránh đơn `PENDING` treo và giải phóng hàng đã giữ khi đủ điều kiện.

### Tiền điều kiện
- Order tồn tại và có `expireAt`.
- Đơn chưa kết thúc theo trạng thái nghiệp vụ.
- Worker hoạt động hoặc có cơ chế khôi phục đơn quá hạn.

### Kích hoạt
`currentTime >= expireAt`, hoặc service khởi động lại và tìm thấy đơn đã quá hạn chưa xử lý.

### Luồng chính và ngoại lệ

1. Áp dụng BR-13 và D-06 để claim `PENDING → EXPIRING` theo DB clock. Capture `UNKNOWN` chặn claim và chuyển UC-07. Capture `IN_PROGRESS` cho phép claim và tiếp tục đối soát, chưa cho phép bù trừ không an toàn.
2. Dừng lệnh tiến mới. Chỉ worker giữ claim hợp lệ tiếp tục. Worker tiếp quản sau crash theo UC-08.
3. Xác minh giải phóng Reservation, Cancel guard khi cần và Refund bắt buộc. Giữ `EXPIRING` nếu bù trừ chưa hoàn tất.
4. Khi đủ điều kiện, ghi `EXPIRED` cùng Outbox `OrderExpired`; Notification xử lý theo UC-05. Nếu phát hiện Capture muộn sau EXPIRED, chuyển UC-11.

| Use Case | Tóm tắt |
|---|---|
| UC-07 – Reconcile Payment UNKNOWN | Đối soát bằng định danh ổn định, duy trì lịch sau restart và cảnh báo khi vượt ngưỡng. |
| UC-08 – Recover after Crash | Đọc bằng chứng đã lưu, tiếp quản claim hợp lệ và tiếp tục các nghĩa vụ còn mở. |
| UC-09 – Query Order Status | Trả trạng thái hiện tại từ dữ liệu Order đã lưu. |
| UC-10 – Handle Duplicate Request or Message | Replay cùng khóa/cùng payload không lặp hiệu ứng; phát hiện và xử lý xung đột. |
| UC-11 – Handle Late Payment after Expiry | Giữ EXPIRED, mở lại Saga chỉ để Refund muộn rồi xác minh hoàn tất. |

## Quy tắc chung cho các Use Case
- Mọi command quan trọng phải có định danh ổn định.
- Retry không được lặp tác dụng nghiệp vụ.
- Không coi timeout là bằng chứng thất bại.
- Không cho phép cùng đơn vừa `CONFIRMED` vừa `EXPIRED`.
- Lưu trạng thái trung gian để khôi phục sau sự cố.
