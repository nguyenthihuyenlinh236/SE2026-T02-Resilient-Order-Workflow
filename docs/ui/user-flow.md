# User flow H01

## Nguyên tắc

- Session xác định principal. Kiểm tra session và quyền sở hữu trước khi hiển thị dữ liệu Order. `401` là chưa đăng nhập/session hết hạn; `403` là đã xác thực nhưng không có quyền. Không dùng orderId làm bằng chứng quyền.
- Giá trong Catalog/Cart chỉ để tham khảo. Create Order gửi cửa hàng, SKU, số lượng, phương thức và consent; Order Service đọc giá authoritative và lưu snapshot. UI không quyết định hoặc gửi amount/currency.
- `202 Accepted` chỉ xác nhận request Create đã được tiếp nhận theo contract. UI chuyển sang theo dõi Order, không báo thanh toán thành công.
- Timeout, mất mạng, HTTP 5xx, `UNKNOWN` hoặc `IN_PROGRESS` không phải kết luận thất bại. Cùng một request được gửi lại kỹ thuật phải giữ nguyên Idempotency-Key.
- Chỉ hiển thị CTA thử lại khi response GET Order có `canRetryPayment=true`; backend vẫn phân xử lại quyền, owner, consent, trạng thái Attempt, Reservation và TTL khi nhận yêu cầu.

## Luồng chính và nhánh thay thế

```mermaid
flowchart TD
    A[Truy cập hệ thống] --> B{GET /api/v1/auth/me}
    B -->|200: session hợp lệ| C[Chọn cửa hàng]
    B -->|401: chưa đăng nhập hoặc hết phiên| D[Đăng nhập]
    D --> E[POST /api/v1/auth/login với CSRF]
    E -->|204| C
    E -->|401 hoặc lỗi mạng| D1[Hiện lỗi đăng nhập thân thiện]
    D1 --> D
    C --> F[Tải danh mục từ Order Service]
    F -->|200, có sản phẩm| G[Chọn sản phẩm và số lượng]
    F -->|rỗng| F1[Empty state: chưa có sản phẩm]
    F -->|401| D
    F -->|403| F2[Không có quyền truy cập]
    F -->|mạng / 5xx| F3[Lỗi tải danh mục, cho tải lại]
    G --> H{Dữ liệu hợp lệ và còn chọn được?}
    H -->|Không| G1[Giải thích lỗi tại trường/sản phẩm]
    H -->|Có| I[Giỏ hàng: giá tham khảo]
    I --> J[Checkout: xác nhận consent và phương thức]
    J --> K[POST /api/v1/orders; cùng key khi retry kỹ thuật]
    K -->|202 Accepted| L[Order Accepted: đang tiếp nhận]
    K -->|400 / 409 xác định| K1[Hiện lỗi phù hợp, giữ giỏ để sửa]
    K -->|401| D
    K -->|mất phản hồi / 5xx| K2[Chưa rõ request đã được tiếp nhận chưa]
    K2 --> K3[Gửi lại cùng logical request và cùng key]
    K3 --> K
    L --> M[GET /api/v1/orders/{orderId}; kiểm owner]
    M -->|401| D
    M -->|403| M1[Không hiển thị dữ liệu Order]
    M -->|404| M2[Không suy ra request không có tác dụng; hiển thị không tìm thấy theo contract]
    M -->|Order PENDING / Payment đang xử lý| N[Theo dõi trạng thái hiện tại]
    M -->|CONFIRMED / FAILED / EXPIRED đã xác minh; FAILED có thể do không đủ hàng| O[Hiển thị kết quả terminal tương ứng]
    N --> P{Response canRetryPayment?}
    P -->|true| Q[Khách chủ động chọn Thử thanh toán lại]
    P -->|false, UNKNOWN hoặc IN_PROGRESS| R[Chờ / Kiểm tra lại trạng thái; không tạo Attempt]
    Q --> S[POST payment-attempts với consentReference và key mới cho Attempt mới]
    S -->|202| M
    S -->|409 hoặc race thua| M
    S -->|410 ORDER_EXPIRED| M
    S -->|401| D
    S -->|mất phản hồi / 5xx| S1[Retry kỹ thuật cùng key của request này]
    S1 --> S
    N --> T{Order state EXPIRING?}
    T -->|Có| T1[Thông báo đang xử lý hết hạn; không báo EXPIRED]
    T1 --> M
    N --> U{COMPENSATING / COMPENSATION_FAILED?}
    U -->|Có| U1[Đang xử lý / cần hỗ trợ; không tạo Attempt]
    U1 --> M
    O --> V[Đăng xuất: POST /api/v1/auth/logout với CSRF]
```

## Nhánh nghiệp vụ

### Không đủ hàng

Create đã được tiếp nhận có thể vẫn trả `202`; kết quả Reservation đến sau. Khi Order API trả trạng thái/kết quả đã xác minh cho nhánh thất bại, UI trình bày đơn không thể hoàn tất theo reasonCode thân thiện đã được Order/Inventory owners duyệt. Không suy ra thiếu hàng từ timeout hoặc lỗi mạng. Không hiển thị nút payment retry cho nhánh này.

### Payment lỗi có thể thử lại

Chỉ khi Attempt hiện hành đã `FAILED` cuối, đã xác minh không thu tiền, lỗi được phép thử lại, Order vẫn `PENDING` và còn TTL, Reservation vẫn `RESERVED`/được bảo vệ, owner và consent hợp lệ thì response mới có thể cho `canRetryPayment=true`. UI chỉ dựa vào cờ đó để bật nút; backend kiểm tra lại toàn bộ guard. Không suy ra quyền từ chuỗi status `FAILED` hoặc từ cờ lịch sử `retryable` của Attempt cũ.

Khách tạo một yêu cầu nghiệp vụ mới bằng thao tác rõ ràng. Request gửi `consentReference`; key idempotency mới đại diện Attempt mới. Retry kỹ thuật của chính request đó (do mất response/5xx) dùng lại key cũ. Không tự động tạo Attempt mới từ polling, mount màn hình hoặc timer.

### Payment `UNKNOWN` hoặc `IN_PROGRESS`

Hiển thị “Chưa xác định được kết quả thanh toán, vui lòng chờ” hoặc “Thanh toán đang được xử lý”. `UNKNOWN` chặn cả claim TTL và Attempt mới; `IN_PROGRESS` có thể cho phép claim expiry theo contract nhưng vẫn chặn bù trừ/chốt an toàn và Attempt mới. CTA chỉ là tải lại trạng thái qua GET. Không hiển thị thất bại, thành công hay hoàn tiền.

### Hết hạn, compensation và lỗi cuối

`EXPIRING` và `COMPENSATING` là trạng thái đang xử lý, không phải terminal. `COMPENSATION_FAILED` cần hỗ trợ và không cho tạo Attempt. Chỉ hiển thị `EXPIRED`/`FAILED` khi Order GET trả trạng thái cuối đã xác minh. Nếu refund muộn xuất hiện sau `EXPIRED`, giữ Order `EXPIRED`; không đưa UI trở lại checkout/payment.

### Session hết hạn và logout

`401` chuyển tới màn hình đăng nhập. Sau khi đăng nhập lại, tải lại Order qua GET và xác thực owner trước khi hiển thị. Order/intent đã commit không bị hủy vì session hết hạn. `403` không được xử lý như session hết hạn: không lặp đăng nhập để thử truy cập dữ liệu ngoài quyền. Logout gửi CSRF theo contract và xóa trạng thái UI nhạy cảm khỏi màn hình.

### Notification

H01 không thêm endpoint/read model notification. Chỉ có thể thiết kế vùng thông báo khi có nguồn contract/read model được duyệt; việc giao/hiển thị notification không đổi Order state. Trong phiên bản mapping này, GET Order là nguồn trạng thái hiển thị.
