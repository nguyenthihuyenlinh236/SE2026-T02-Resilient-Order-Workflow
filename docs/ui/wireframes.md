# Wireframes Issue #59

Wireframe mức cấu trúc, không quy định pixel, thư viện hay triển khai frontend. Tất cả nội dung khách nhìn thấy bằng tiếng Việt; mã kỹ thuật và metadata nội bộ không hiển thị.

## 1. Đăng nhập

```text
+------------------------------------------------+
| Resilient Order Workflow                       |
|                                                |
| Đăng nhập                                      |
| Tên đăng nhập [________________________]      |
| Mật khẩu      [________________________]      |
|                                                |
| [Đăng nhập]                                    |
|                                                |
| Lỗi: Không đăng nhập được. Vui lòng thử lại.   |
+------------------------------------------------+
```

- **Header:** tên hệ thống; chưa có điều hướng nghiệp vụ khi chưa xác thực.
- **Thông tin:** username/password; không phản hồi riêng việc username có tồn tại hay không.
- **CTA:** Đăng nhập chỉ enable khi đã lấy CSRF bootstrap; disable khi thiếu trường hoặc request đang gửi; chống gửi lặp.
- **Loading/error:** token không xuất hiện trên màn hình. Nếu không lấy được CSRF, không gửi login hay POST nào; cho thử lại GET. Lỗi credential, mạng/rate-limit dùng thông báo chung.
- **Backend:** `GET /api/v1/auth/csrf` trước `POST /api/v1/auth/login`. Khi login trả 204, server rotate session ID và CSRF; client gọi lại `GET /api/v1/auth/csrf` để lấy token mới rồi `GET /api/v1/auth/me` lấy `principalId`. Không gửi POST tiếp theo nếu chưa có token mới.

## 2. Catalog

```text
+------------------------------------------------+
| Cửa hàng [Chọn cửa hàng v]       [Giỏ hàng 0] |
| Danh mục sản phẩm                              |
| Giá chỉ mang tính tham khảo                    |
|------------------------------------------------|
| [Ảnh] Tên sản phẩm                 120.000 đ   |
|       Còn có thể đặt                     [-][+]|
| [Thêm vào giỏ]                                 |
+------------------------------------------------+
```

- **Header/navigation:** cửa hàng, số món trong giỏ; điều hướng Cart và tài khoản/đăng xuất.
- **Nội dung:** sản phẩm, giá tham khảo, `availableForOrder`; không cam kết còn hàng sau khi Create.
- **CTA:** chọn cửa hàng, tăng/giảm số lượng, thêm vào giỏ. Số lượng phải là số nguyên dương trong giới hạn contract; không cho vượt khả năng UI biết, nhưng backend vẫn là nguồn quyết định.
- **Loading/error/empty:** skeleton khi tải; empty khi items rỗng hoặc cửa hàng chưa có sản phẩm; tải lại khi lỗi mạng/5xx; 401 đăng nhập lại; 403 báo không có quyền.
- **Backend:** `GET /api/v1/catalog/items?storeId={storeId}`. Không có API catalog riêng được tự tạo ở đây.

## 3. Giỏ hàng

```text
+------------------------------------------------+
| Giỏ hàng                         [Tiếp tục mua]|
|------------------------------------------------|
| Sản phẩm A     [-] 2 [+]       240.000 đ*     |
| Sản phẩm B     [-] 1 [+]       100.000 đ*     |
|------------------------------------------------|
| Tổng tham khảo: 340.000 đ*                     |
| * Giá được Order Service xác nhận khi đặt hàng.|
|                                                |
| [Tiếp tục thanh toán]                          |
+------------------------------------------------+
```

- **Header:** giỏ hàng, quay lại Catalog.
- **Nội dung:** mặt hàng, số lượng, giá/tổng tham khảo. Không gửi tổng tiền từ UI; không tính amount/currency để đưa vào Create.
- **CTA:** cập nhật số lượng/xóa món; tiếp tục khi có ít nhất một món và số lượng hợp lệ.
- **Loading/error/empty:** empty state có nút về Catalog; nếu sản phẩm đã không còn hợp lệ sau khi tải lại, đánh dấu cần sửa trước checkout; lỗi mạng không xóa giỏ.
- **Backend:** Catalog GET khi cần làm mới dữ liệu. Chưa có endpoint riêng cho Cart; Cart ở Issue #59 là trạng thái giao diện. Giá authoritative được kiểm lại khi POST Create.

## 4. Checkout / Consent

```text
+------------------------------------------------+
| Xác nhận đơn hàng                              |
| Cửa hàng: ...                                  |
| Sản phẩm và số lượng: ...                      |
| Tổng tiền tham khảo: ...                       |
|                                                |
| Phương thức thanh toán [Số dư mô phỏng v]      |
| [x] Tôi đồng ý thanh toán cho đơn hàng này     |
|                                                |
| Giá cuối cùng do hệ thống xác nhận khi đặt hàng|
| [Xác nhận đặt hàng]                            |
+------------------------------------------------+
```

- **Header:** Checkout, quay lại giỏ.
- **Thông tin:** store/items/quantity và tổng tham khảo; consent rõ ràng; phương thức theo lựa chọn được contract hỗ trợ.
- **CTA:** enable khi cart hợp lệ, phương thức chọn xong, consent được tick, chưa có request đang gửi. Tạo Idempotency-Key cho logical Create; ấn lần nữa sau timeout vẫn dùng cùng key.
- **Loading/error:** khóa CTA trong khi gửi. 400 chỉ lỗi request/validation; 409 cùng key khác payload cần giữ nguyên request để người dùng sửa có chủ đích, không tự đổi key; 401 khóa pending request và yêu cầu login; 5xx/timeout là chưa rõ kết quả.
- **Backend:** `POST /api/v1/orders` body `storeId`, `items[{sku,quantity}]`, `paymentMethod`, `paymentConsent=true`; header Idempotency-Key, CSRF token hiện hành và X-Correlation-Id nếu có. Không gửi customerId/amount/currency. Pending Create gắn principalId ban đầu, operation, key và payload; chỉ cùng principal mới được recovery bằng đúng key/payload.

## 5. Order Accepted

```text
+------------------------------------------------+
| Đã tiếp nhận yêu cầu                           |
| Mã đơn: ORD-…                                  |
| Đơn hàng đang được xử lý.                      |
| Việc tiếp nhận chưa có nghĩa thanh toán xong.  |
|                                                |
| [Theo dõi đơn hàng]                            |
+------------------------------------------------+
```

- **Header:** điều hướng tối giản, mã đơn có nút sao chép nếu cần.
- **Nội dung:** tiếp nhận theo `202`; không gọi đây là thanh toán hoặc đơn thành công.
- **CTA:** Theo dõi đơn hàng mở GET detail; không có nút tạo Attempt mới.
- **Loading/error:** nếu GET lỗi mạng/5xx, giữ orderId và cho thử GET lại; 401 yêu cầu đăng nhập lại; 403 không hiển thị snapshot.
- **Backend:** 202 Create snapshot `orderId/status/createdAt/expireAt/correlationId`; GET mới trả trạng thái hiện tại.

## 6. Order Detail / Status

```text
+------------------------------------------------+
| Đơn hàng ORD-…                    [Tải lại]    |
| [ĐANG ĐƯỢC XỬ LÝ]                              |
| Sản phẩm / số lượng                            |
| Tổng tiền đã xác nhận: ... VND                 |
| Tạo lúc ...       Hết hạn lúc ...              |
|                                                |
| Hàng: Đã giữ / Đang xác minh / ...             |
| Thanh toán: Chưa xác định / Đang xử lý / ...   |
| Mã lần thanh toán: ...                         |
| Thông tin: ...                                 |
|                                                |
| [Thử thanh toán lại] (chỉ khi canRetryPayment) |
+------------------------------------------------+
```

- **Header:** orderId; nút tải lại; chỉ dữ liệu Order thuộc owner.
- **Nội dung:** backend pricing snapshot; thời điểm tạo/hết hạn; reservation và Attempt riêng; reasonCode chỉ qua bảng wording được owner duyệt.
- **CTA:** nút retry chỉ khi `canRetryPayment=true`. Nếu false/thiếu trường thì ẩn hoặc disable và không gửi POST. “Tải lại” chỉ GET, không side effect.
- **Loading/error:** lỗi GET tạm thời có thể giữ snapshot an toàn khi session còn hợp lệ, nhưng 401 phải ẩn Order data trước khi yêu cầu login. 403 hoặc principal khác không render snapshot; không gửi GET Order của A khi B đang đăng nhập. 404 theo response nhưng không suy no-effect; 5xx/mạng báo chưa tải được.
- **Backend:** `GET /api/v1/orders/{orderId}`; response schema §4.2, retry fields §13.2.

## 7. Payment Waiting / UNKNOWN

```text
+------------------------------------------------+
| Đơn hàng ORD-…                    [Kiểm tra lại]|
|                                                |
| Chưa xác định được kết quả thanh toán.         |
| Vui lòng chờ, đừng gửi yêu cầu thanh toán mới.  |
| Đơn hàng chưa được xác nhận.                   |
|                                                |
| [Kiểm tra lại trạng thái]                      |
+------------------------------------------------+
```

- **Header:** orderId; không biểu tượng/thông điệp thành công hoặc thất bại.
- **Nội dung:** phân biệt Payment `UNKNOWN` (“chưa xác định”) và `IN_PROGRESS` (“đang xử lý”) bằng câu chữ ngắn; không nêu chi tiết nội bộ.
- **CTA:** GET lại trạng thái. Không có payment retry.
- **Loading/error:** khi GET đang chạy, disable nút; mạng lỗi vẫn giữ “chưa rõ”, không đổi thành FAILED.
- **Backend:** GET Order trả status/Attempt/reason. UNKNOWN chặn claim TTL và Attempt mới; IN_PROGRESS chặn Attempt mới; backend quyết định các chuyển trạng thái.

## 8. Payment Retry

```text
+------------------------------------------------+
| Đơn hàng ORD-…                                 |
| Thanh toán trước chưa hoàn tất; chưa ghi nhận  |
| khoản thu. Bạn có thể thử lại khi còn hạn.     |
|                                                |
| [Thử thanh toán lại]                           |
|                                                |
| Đang gửi yêu cầu...                            |
+------------------------------------------------+
```

- **Header:** orderId và status do GET xác nhận.
- **Điều kiện enable:** chỉ khi GET mới nhất trả `canRetryPayment=true`; backend đã xác nhận retryable no-debit, owner, consent, Order PENDING, Reservation protected và còn TTL. Không suy quyền từ FAILED.
- **CTA:** click chủ động một lần; disable ngay để chống double-click. Request mới có `consentReference` trả từ Order và Idempotency-Key mới cho Attempt logic mới.
- **Loading/error:** mất response/5xx → pending Attempt giữ principal, operation, key và payload; không kết luận thất bại hoặc tạo key mới. 409/race/Attempt đang mở → GET lại, không thử tiếp mù. 410 → GET trạng thái đã xác minh. 401 → khóa pending, ẩn dữ liệu Order và login; sau login chỉ cùng principal mới được GET Order theo owner hoặc replay đúng POST cùng key/payload và CSRF mới. Tài khoản khác không được xem hoặc gửi lại request này.
- **Backend:** `POST /api/v1/orders/{orderId}/payment-attempts`; response 202 chỉ là Attempt đã được tiếp nhận, không phải payment success.

## 9. Order Expiring

```text
+------------------------------------------------+
| Đơn hàng ORD-…                                 |
| Đơn hàng đang được xử lý hết hạn.              |
| Chúng tôi đang xác minh các bước cần thiết.    |
|                                                |
| [Kiểm tra lại trạng thái]                      |
+------------------------------------------------+
```

- **Header:** orderId và trạng thái “Đang xử lý hết hạn”.
- **Nội dung:** không nói đã hết hạn, thất bại, đã hoàn tiền hoặc hàng đã giải phóng trước khi GET trả kết quả cuối.
- **CTA:** chỉ GET lại; không retry payment.
- **Loading/error:** giữ wording đang xử lý khi GET lỗi; chờ đến khi backend xác minh trạng thái tiếp theo.
- **Backend:** Order `EXPIRING`; Capture `UNKNOWN` không cho claim; `IN_PROGRESS` có thể cho claim nhưng chặn compensation/chốt. `EXPIRED` chỉ từ response Order đã xác minh.

## 10. Session Expired

```text
+------------------------------------------------+
| Phiên đăng nhập đã hết hạn                     |
| Đăng nhập lại bằng tài khoản đã tạo yêu cầu.   |
| Tài khoản khác không xem được đơn hoặc yêu cầu. |
| Đơn hàng không bị hủy vì phiên hết hạn.        |
|                                                |
| [Đăng nhập lại]                                |
+------------------------------------------------+
```

- **Header:** ẩn Order ID, snapshot và dữ liệu riêng tư sau 401; không hiển thị dữ liệu A dưới session B.
- **CTA:** đăng nhập lại. Sau 204, lấy CSRF mới rồi `GET /api/v1/auth/me`; chỉ khi `principalId` khớp pending ban đầu mới mở recovery. Nếu đã biết orderId, GET Order sau owner check; nếu replay POST thì giữ đúng operation/key/payload và dùng CSRF mới.
- **Loading/error:** không lấy được CSRF mới thì không gửi POST; cho thử GET lại. Principal khác làm pending request bị cô lập, không GET/POST dưới quyền mới. 403 chuyển sang lỗi quyền truy cập, không thành vòng login.
- **Backend:** 401 UNAUTHENTICATED; session hết hạn không hủy Order/intent đã commit. Idempotency scope principal/key (Create) hoặc principal/Order (Attempt); không tạo key mới cho pending transport retry.

## 11. Empty / Error / Network Error

```text
+------------------------------------------------+
| Danh mục sản phẩm                              |
| Chưa có sản phẩm để hiển thị.                  |
| [Chọn cửa hàng khác]                           |
|                                                |
| Hoặc: Không tải được dữ liệu.                  |
| Kiểm tra kết nối rồi thử lại. [Tải lại]        |
+------------------------------------------------+
```

- **Empty Catalog:** thông điệp hướng dẫn chọn cửa hàng khác; CTA về store selector.
- **Empty Cart:** giải thích giỏ đang trống; CTA về Catalog; checkout disabled.
- **Lỗi sản phẩm:** item không hợp lệ/hết khả năng đặt → đánh dấu item, cho sửa giỏ; không mô tả là Reservation bị từ chối nếu chưa có kết quả backend.
- **Network error:** CTA retry request đọc dùng GET; POST Create/Attempt chưa rõ kết quả phải giữ cùng principal/key/payload. Nếu session đổi principal, không gửi lại và không render dữ liệu của principal gốc. Không tạo request nghiệp vụ mới do tự động refresh.
- **403:** “Bạn không có quyền xem nội dung này”; không render snapshot. **404:** “Không tìm thấy đơn hàng”; không coi đó là bằng chứng request trước không có hiệu lực.

## Handoff

- **Issue #60:** Login, session/CSRF states, Catalog, Cart và các empty/error/loading states; API Catalog chỉ theo Order contract.
- **Issue #61:** Checkout/consent, trạng thái tiếp nhận, Order detail, polling/tải lại, retry theo response và session expired.
- Handoff chưa thay owner review. API cadence, notification read source và reasonCode → wording cụ thể cần thống nhất với owners trước khi implement.
