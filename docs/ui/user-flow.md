# User flow Issue #59

## Nguyên tắc

- Session xác định principal. Kiểm tra session và quyền sở hữu trước khi hiển thị dữ liệu Order. `401` là chưa đăng nhập/session hết hạn; `403` là đã xác thực nhưng không có quyền. Không dùng orderId làm bằng chứng quyền.
- Giá trong Catalog/Cart chỉ để tham khảo. Create Order gửi cửa hàng, SKU, số lượng, phương thức và consent; Order Service đọc giá authoritative và lưu snapshot. UI không quyết định hoặc gửi amount/currency.
- `202 Accepted` chỉ xác nhận request Create đã được tiếp nhận theo contract. UI chuyển sang theo dõi Order, không báo thanh toán thành công.
- Timeout, mất mạng, HTTP 5xx, `UNKNOWN` hoặc `IN_PROGRESS` không phải kết luận thất bại. Cùng một request được gửi lại kỹ thuật phải giữ nguyên Idempotency-Key.
- Mỗi POST Create/Attempt chưa rõ kết quả được gắn với `principalId` từ `GET /api/v1/auth/me`, operation, key và payload ban đầu. Không chuyển request sang principal khác; chỉ recovery sau khi session hiện tại xác nhận đúng principal.
- CSRF bootstrap được lấy trước login. Login thành công rotate session/CSRF theo contract; client phải lấy token mới trước POST tiếp theo. Không có token mới thì không gửi POST.
- Chỉ hiển thị CTA thử lại khi response GET Order có `canRetryPayment=true`; backend vẫn phân xử lại quyền, owner, consent, trạng thái Attempt, Reservation và TTL khi nhận yêu cầu.

## Luồng chính và nhánh thay thế

```mermaid
flowchart TD
    A[Truy cập hệ thống] --> B{GET /api/v1/auth/me}
    B -->|200: session hợp lệ| E1
    B -->|401: chưa đăng nhập hoặc hết phiên| D[Đăng nhập]
    D --> D0[GET /api/v1/auth/csrf lấy token bootstrap]
    D0 -->|200| E[POST /api/v1/auth/login với token bootstrap]
    D0 -->|429 / 5xx| D1[Không gửi POST; báo lỗi và cho lấy token lại]
    D1 --> D0
    E -->|204: session và CSRF đã rotate| E0[GET /api/v1/auth/csrf lấy token mới]
    E0 -->|200| E1[GET /api/v1/auth/me xác nhận principalId hiện hành]
    E0 -->|429 / 5xx| E2[Chặn POST; giữ màn hình an toàn và thử lấy token lại]
    E2 --> E0
    E1 -->|Không có pending request| C
    E1 -->|Principal trùng pending| E3[Chỉ mở recovery của đúng principal]
    E1 -->|Principal khác pending| E4[Ẩn dữ liệu cũ; cô lập pending; không GET hoặc POST bằng tài khoản mới]
    E -->|401 hoặc lỗi mạng| D2[Hiện lỗi đăng nhập thân thiện]
    D2 --> D0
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
    K -->|401 session hết hạn| K2[Khóa pending Create của principal A; ẩn dữ liệu riêng tư; yêu cầu đăng nhập]
    K -->|mất phản hồi / 5xx| K3[Pending Create của A: giữ principal, operation, key và payload; không kết luận thất bại]
    K2 --> D
    K3 --> E1
    E3 -->|Create, cùng principal| K4[Replay đúng POST Create, cùng key/payload và CSRF mới]
    K4 --> K
    E3 -->|Order ID đã biết| M
    E4 --> C
    L --> M[GET /api/v1/orders/{orderId}; kiểm owner]
    M -->|401| M1[Ẩn dữ liệu Order và yêu cầu đăng nhập]
    M1 --> D
    M -->|403 hoặc principal khác| M2[Không truy cập hoặc hiển thị snapshot Order]
    M -->|404| M3[Không suy ra request không có tác dụng; hiển thị theo contract]
    M -->|Order PENDING / Payment đang xử lý| N[Theo dõi trạng thái hiện tại]
    M -->|CONFIRMED / FAILED / EXPIRED đã xác minh; FAILED có thể do không đủ hàng| O[Hiển thị kết quả terminal tương ứng]
    N --> P{Response canRetryPayment?}
    P -->|true| Q[Khách chủ động chọn Thử thanh toán lại]
    P -->|false, UNKNOWN hoặc IN_PROGRESS| R[Chờ / Kiểm tra lại trạng thái; không tạo Attempt]
    Q --> S[POST payment-attempts với consentReference và key mới cho Attempt mới]
    S -->|202| M
    S -->|409 hoặc race thua| M
    S -->|410 ORDER_EXPIRED| M
    S -->|401 session hết hạn| S1[Khóa pending Attempt của A; ẩn Order; yêu cầu đăng nhập]
    S -->|mất phản hồi / 5xx| S2[Pending Attempt của A: giữ principal, operation, key và payload; chưa kết luận]
    S1 --> D
    S2 --> E1
    E3 -->|Attempt, cùng principal| S3[Replay đúng POST Attempt, cùng key/payload và CSRF mới]
    S3 --> S
    N --> T{Order state EXPIRING?}
    T -->|Có| T1[Thông báo đang xử lý hết hạn; không báo EXPIRED]
    T1 --> M
    N --> U{COMPENSATING / COMPENSATION_FAILED?}
    U -->|Có| U1[Đang xử lý / cần hỗ trợ; không tạo Attempt]
    U1 --> M
    O --> V[Đăng xuất: POST /api/v1/auth/logout với CSRF hiện hành]
    V --> V1[Xóa dữ liệu Order khỏi màn hình; khóa pending theo principal gốc]
    V1 --> D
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

Trước login, lấy CSRF bootstrap từ `GET /api/v1/auth/csrf`; gửi `POST /api/v1/auth/login` với token đó. Login thành công rotate session và CSRF; client phải gọi lại `GET /api/v1/auth/csrf` rồi `GET /api/v1/auth/me` để lấy principal hiện hành. Token không được hiển thị, đưa vào URL hoặc log. Nếu không lấy được token mới, khóa mọi POST cho tới khi lấy thành công.

Khi POST Create/Attempt timeout, mất response, trả 5xx hoặc session hết hạn, giữ request ở trạng thái chưa rõ và gắn với `principalId` ban đầu, operation, Idempotency-Key và payload đã gửi. Không tạo key mới cho lần transport retry này. Nếu nhận `401`, ẩn dữ liệu Order và chuyển tới login; sau login chỉ mở recovery khi `GET /api/v1/auth/me` trả đúng principal ban đầu. Create hoặc Attempt được replay phải giữ nguyên key và payload, dùng CSRF mới. Nếu đã biết `orderId`, GET trạng thái chỉ được gửi sau khi owner đã xác thực.

Nếu tài khoản B đăng nhập trên cùng trình duyệt/client, pending request của A bị khóa và cô lập: không gửi lại, không dùng session B để GET Order của A, không hiển thị snapshot của A và không chuyển request sang B. B bắt đầu với UI state riêng. Session hết hạn không chứng minh request A thất bại và không hủy Order/intent đã commit. A đăng nhập lại mới có thể recovery theo đúng principal/key/payload nếu client còn giữ pending context; nếu không còn context thì không tự tạo key mới. `403` không được xử lý như session hết hạn. Logout dùng CSRF token hiện hành rồi xóa token/session và dữ liệu Order đang hiển thị; pending request chưa rõ vẫn bị khóa theo principal gốc.

### Notification

Issue #59 không thêm endpoint/read model notification. Chỉ có thể thiết kế vùng thông báo khi có nguồn contract/read model được duyệt; việc giao/hiển thị notification không đổi Order state. Trong phiên bản mapping này, GET Order là nguồn trạng thái hiển thị.
