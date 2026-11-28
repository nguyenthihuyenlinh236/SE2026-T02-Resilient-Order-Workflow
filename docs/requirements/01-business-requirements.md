# Business Requirements – APP-08 Resilient Order Workflow

## 1. Mục đích

Xây dựng hệ thống mô phỏng quy trình đặt hàng trong môi trường phân tán. Hệ thống điều phối việc tạo đơn, giữ hàng, thanh toán giả lập, xử lý bù trừ và gửi thông báo. Hệ thống phải xử lý được timeout, service crash, message trùng và đơn hàng quá thời hạn thanh toán.

## 2. Mục tiêu nghiệp vụ

- Chỉ xác nhận đơn khi điều kiện tồn kho và thanh toán được đáp ứng.
- Không giữ hàng vượt tồn khả dụng.
- Không thu tiền hoặc giữ hàng nhiều lần do retry.
- Tự động xử lý đơn quá hạn thanh toán.
- Giải phóng reservation khi đơn thất bại hoặc hết hạn theo chính sách.
- Lưu trạng thái đủ bền vững để phục hồi sau sự cố.
- Gửi thông báo theo trạng thái nghiệp vụ đã được xác nhận.

## 3. Phạm vi hệ thống

### Trong phạm vi

- Tạo và theo dõi đơn hàng.
- Kiểm tra tồn kho, giữ hàng và giải phóng hàng.
- Thanh toán giả lập và hoàn tiền giả lập khi cần.
- Điều phối Saga và compensation.
- Lưu/phát sự kiện theo Outbox Pattern.
- Retry, idempotency, phục hồi Saga.
- Hết hạn đơn hàng theo TTL và thông báo kết quả.

### Ngoài phạm vi

- Cổng thanh toán thực tế và xử lý tranh chấp ngân hàng.
- Vận chuyển thực tế.
- Hệ thống kế toán đầy đủ.
- Dịch vụ email/SMS thương mại hoàn chỉnh.

## 4. Tác nhân và thành phần

| Thành phần | Trách nhiệm |
|---|---|
| End User | Đặt hàng, thanh toán trong thời hạn và nhận kết quả |
| Order Service | Tạo đơn, lưu trạng thái, đặt `expireAt`, điều phối Saga và expiration |
| Inventory Service | Kiểm tra tồn kho, giữ và giải phóng reservation |
| Payment Service | Mô phỏng thanh toán, lưu kết quả, chống thu tiền trùng, hỗ trợ hoàn tiền |
| Notification Service | Gửi thông báo từ sự kiện nghiệp vụ |
| TTL Worker | Tìm các đơn quá hạn và kích hoạt luồng xử lý hết hạn; có thể nằm trong Order Service |

## 5. Luồng nghiệp vụ tổng quát

1. Khách hàng gửi yêu cầu đặt hàng. Hệ thống tiếp nhận bền vững, cung cấp Order ID và thời hạn dự kiến.
2. Hệ thống giữ hàng khi tồn kho đủ. Thanh toán giả lập chỉ được bắt đầu sau khi xác minh giữ hàng thành công. Trigger Capture và chính sách đối với lần thử thất bại đang chờ Q-10.
3. Đơn chỉ được xác nhận khi đã giữ hàng, xác minh đã thu tiền và còn trong thời hạn tại thời điểm quyết định. Thời điểm thu tiền riêng lẻ không thay thế điều kiện này.
4. Khi đơn không thể tiếp tục, hệ thống xác minh các nghĩa vụ liên quan, bảo vệ tồn kho và hoàn toàn bộ khoản đã thu nếu phải hủy. Đơn chỉ kết thúc sau khi hoàn tất các nghĩa vụ bắt buộc của nhánh. Kết quả thanh toán chưa rõ phải được đối soát và cảnh báo khi kéo dài.
5. Hệ thống thông báo kết quả đã lưu bền vững. Lỗi gửi thông báo không làm thay đổi kết quả đơn.

## 6. Phục hồi và hết hạn

Hệ thống phục hồi công việc còn dang dở sau gián đoạn và cung cấp bằng chứng để vận hành theo dõi các nghĩa vụ tồn kho, tiền và thông báo. Hết hạn là kết quả nghiệp vụ, không đồng nghĩa xóa dữ liệu. Thời hạn được xác định khi tạo đơn và không tự gia hạn vì retry hoặc đối soát. Đơn đã kết thúc giữ nguyên kết quả kể cả khi phát hiện khoản thu muộn cần hoàn lại.

[Quy tắc nghiệp vụ](03-business-rules.md) xác định điều kiện chốt từng nhánh. [Decision register](06-design-decisions.md#3-decision-register) ghi nhận các điểm còn mở, gồm đăng nhập, chính sách thử thanh toán, tồn kho sau xác nhận và kênh thông báo.
