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

Phạm vi demo bao gồm Commit Reservation và đối soát thủ công có cảnh báo, bằng chứng, Audit Log và Recovery Runbook. Giao hàng, đổi trả, quản trị kho đầy đủ, quản trị tài chính và tích hợp nhà cung cấp thông báo thật nằm ngoài phạm vi.

## 5. Luồng nghiệp vụ tổng quát

1. Khách chọn sản phẩm và phương thức thanh toán, đăng nhập và đồng ý thanh toán khi đặt hàng. Hệ thống tiếp nhận bất đồng bộ và cung cấp Order ID và thời hạn.
2. Sau khi xác minh giữ hàng và kiểm tra điều kiện, hệ thống tự kích hoạt lần thanh toán đầu. Nếu xác minh không thu tiền và lỗi cho phép thử lại, giữ đơn và hàng đến hạn để khách đủ quyền chủ động thử lại. Khi kết quả chưa rõ hoặc đang xử lý, hệ thống thông báo đang xử lý và chặn lần mới.
3. Đơn chỉ được xác nhận khi hàng được bảo vệ cho đơn, đã xác minh thu tiền và còn hạn tại thời điểm quyết định. Hàng mua thành công phải được cam kết bán. Thời điểm thu tiền riêng lẻ không thay thế điều kiện này.
4. Khi đơn không thể tiếp tục, hệ thống xác minh các nghĩa vụ liên quan, bảo vệ tồn kho và hoàn toàn bộ khoản đã thu nếu phải hủy. Chỉ chốt FAILED hoặc EXPIRED sau khi giải quyết các nghĩa vụ bù trừ. Saga của đơn thành công vẫn phải theo dõi Commit cho đến khi xác minh hoàn tất. Kết quả thanh toán chưa rõ phải được đối soát và cảnh báo khi kéo dài.
5. Hệ thống thông báo nội bộ hoặc giả lập từ kết quả đã lưu bền vững. Lỗi gửi thông báo không làm thay đổi kết quả đơn.

```mermaid
flowchart TD
    A["Đăng nhập, chọn phương thức và đồng ý khi đặt hàng"] --> B["Tiếp nhận Order bất đồng bộ và giữ hàng"]
    B --> C["Reserve đã xác minh và còn đủ điều kiện: tự kích hoạt Attempt đầu"]
    B --> T["DB clock đến hạn: xét quyền claim nhánh hết hạn"]
    C --> P{"Kết quả Capture"}
    P --> R["FAILED có thể thử lại, xác minh không thu: giữ PENDING và hàng khi còn hạn"]
    R --> S["Khách chủ động thử lại: kiểm quyền và TTL"]
    S --> P
    R --> T
    S -->|Đến hạn| T
    P --> U["UNKNOWN hoặc IN_PROGRESS: đối soát và chặn Attempt mới"]
    U -->|Có kết quả xác minh| P
    U --> T
    P -->|SUCCEEDED còn hạn| K["Confirm và Commit theo phương án sẽ chọn ở Phase 2"]
    P -->|SUCCEEDED xác minh sau hạn| T
    P -->|FAILED không thể tiếp tục| F["Xét quyền claim nhánh thất bại"]
    T -->|UNKNOWN chặn claim| U
    T -->|Đủ guard claim| G["EXPIRING: xác minh Capture/Commit trước bù trừ"]
    F --> H["COMPENSATING: xác minh Capture/Commit trước bù trừ"]
    G -->|Còn nghĩa vụ chưa rõ| J["Giữ nhánh và tiếp tục đối soát"]
    H -->|Còn nghĩa vụ chưa rõ| J
    G -->|Đã xử lý đủ nghĩa vụ| E["EXPIRED"]
    H -->|Đã xử lý đủ nghĩa vụ| L["FAILED"]
    K --> M["CONFIRMED và theo dõi Commit đến khi xác minh"]
    M --> N["Terminal event đã commit vào Outbox"]
    E --> N
    L --> N
    N --> O["Notification độc lập: tiếp nhận bền vững, retry và phục hồi"]
```

## 6. Phục hồi và hết hạn

Hệ thống phục hồi công việc còn dang dở sau gián đoạn và cung cấp bằng chứng để vận hành theo dõi các nghĩa vụ tồn kho, tiền và thông báo. Hết hạn là kết quả nghiệp vụ, không đồng nghĩa xóa dữ liệu. Thời hạn được xác định khi tạo đơn và không tự gia hạn vì retry hoặc đối soát. Đơn đã kết thúc giữ nguyên kết quả kể cả khi phát hiện khoản thu muộn cần hoàn lại.

[Quy tắc nghiệp vụ](03-business-rules.md) xác định điều kiện chốt từng nhánh. [Decision register](06-design-decisions.md#3-decision-register) ghi nhận các điểm còn mở, gồm thứ tự Confirm/Commit và các chi tiết thiết kế hoặc ngưỡng kiểm chứng.
