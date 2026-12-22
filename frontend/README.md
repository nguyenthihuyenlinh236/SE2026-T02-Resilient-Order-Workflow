# Frontend #60 và #61

Đăng nhập, Catalog và giỏ hàng dùng HTML, CSS và ES modules. Node.js 22+ chạy scripts và HTTPS proxy. Không cần framework hay dependency JavaScript. [Plan đã duyệt](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/60#issuecomment-7557641632)

## Kiểm tra từ clean checkout

```sh
cd frontend
npm ci
npm run lint
npm test
npm run build
```

Node tests cần OpenSSL để tạo chứng chỉ TLS tạm cho proxy test. `dist/` chỉ chứa file trình duyệt. HTTP fixture và HTTPS proxy chạy qua `npm run dev`.

## Chạy với Order thật

Chuẩn bị Order HTTPS theo cấu hình backend đã tích hợp của #75/#91, bật cookie Secure, và nạp tài khoản và dữ liệu Catalog bằng cơ chế demo/test của Order. Cả trình duyệt và Node phải tin chứng chỉ của endpoint tương ứng. Giữ private key, CA và credential kiểm thử ngoài repo.

```sh
FRONTEND_MODE=real \
FRONTEND_ORIGIN=https://localhost:3443 \
FRONTEND_TLS_KEY=/path/to/frontend-key.pem \
FRONTEND_TLS_CERT=/path/to/frontend-cert.pem \
ORDER_UPSTREAM=https://localhost:3444 \
ORDER_CA_FILE=/path/to/test-ca.pem \
npm run dev
```

Mở đúng `FRONTEND_ORIGIN`; server chỉ lắng nghe loopback. Omit `ORDER_CA_FILE` nếu Node đã tin CA upstream. Proxy giữ năm route Auth/Catalog của #60 và chỉ thêm `POST /api/v1/orders` cùng `GET /api/v1/orders/{orderId}`. Nó kiểm Origin phía trình duyệt trước khi chuyển sang Origin cố định của Order, xác minh TLS, giữ từng Set-Cookie, ETag và correlation header, giới hạn body và timeout, và từ chối redirect upstream. Response private dùng no-store. Khi Order lỗi, UI báo lỗi tiếng Việt và vẫn ở real mode.

CSRF token chỉ ở bộ nhớ. Sau login 204, lấy token mới trước GET me. Sau logout/401, hủy tải Catalog, bỏ giỏ/cache và dữ liệu phiên. Nếu backend trả mã CSRF cụ thể, UI hướng dẫn tải lại biểu mẫu. Backend hiện trả `FORBIDDEN` cho cả CSRF và một số lỗi quyền, nên UI dùng thông báo chung cho mã đó và không đoán nguyên nhân hoặc tự gửi lại POST.

## Chạy mock

```sh
FRONTEND_MODE=mock npm run dev
```

Mở `http://127.0.0.1:3000/`. `DEMO-STORE` có sản phẩm đặt được và không đặt được. `EMPTY-STORE` trả danh mục trống. Chế độ này chỉ phục vụ fixture Catalog/giỏ hàng, không cung cấp phiên đăng nhập giả. Dữ liệu giá và tổng chỉ hiển thị tham khảo.

## Truy vết kiểm thử

| Yêu cầu | File và ca kiểm |
|---|---|
| FR-01/02, API14 §4/13.1 | `src/cart.js`, `src/catalog.js`, các test cùng tên. Số lượng nguyên dương, tràn, tách store, giá VND decimal đúng giới hạn, SKU duy nhất, giá tham khảo, ETag/304. |
| FR-16, API14 §3.4.1/13.1, AC-12.1 phần auth | `src/auth.js`, `src/app.js`, `scripts/proxy.mjs`, `test/auth.test.js`, `test/proxy.test.js`. Bootstrap/rotation, không retry mutation, abort response cũ, TLS, cookie, header, allowlist và redirect/body guard. |
| NFR-12, #59 | `src/shop.js`, `src/views.js`, `index.html`, `styles.css`. Kiểm trình duyệt keyboard/focus và lỗi mạng. |

Kết quả backend CI thuộc workflow Maven; frontend Node và kiểm TLS thật được chạy local và ghi riêng tại PR. Payment Retry và các màn hình Notification/Operator chưa mở trong real mode.

## #61 D1 — Checkout, trạng thái và retry mô phỏng

Trong mock loopback, thêm sản phẩm vào giỏ, sau đó chọn **Xem checkout mẫu**. Chọn consent, xác nhận, rồi theo dõi tình huống đơn mẫu. Chọn **Mô phỏng mất phản hồi** để kiểm gửi lại thủ công cùng request. Retry hiển thị khi fixture GET trả boolean `canRetryPayment=true`. HTTP status, body và lỗi mạng của #61 do transport fixture tạo trong trình duyệt. Các thao tác này không gửi HTTP POST sang Order.

`src/checkout/coordinator.js` giữ một operation đang chờ theo principal đã xác minh trong mock, với cùng key và serialized body khi gửi lại. 401/đổi phiên hủy in-flight/poll và ẩn dữ liệu cũ. Chỉ session mới cùng principal, token mới và hành động thủ công mới được gửi lại. Pending chỉ trong bộ nhớ. Reload hoặc đóng tab làm mất nó. Poll GET mock có một request đang chạy, dừng khi navigation, mất phiên hoặc terminal.

| Yêu cầu | Kiểm thử |
|---|---|
| API14 §4.1 / checkout | `checkout-coordinator.test.js`: consent, double-click, lost response, cùng key/body, không có amount/principal. |
| API14 §4.2 / #59 / NFR-12 | `checkout-presentation.test.js`, `checkout-coordinator.test.js`: 202 tiếp nhận, Order/Attempt độc lập, UNKNOWN/IN_PROGRESS, COMPENSATING, terminal, polling và abort. |
| API14 §§13.1–13.2 | Coordinator tests kiểm 401, principal khác, response đến muộn, 409/410 refresh GET, cùng principal/token mới, retry chỉ khi GET cho phép. |

Build loại module checkout mẫu và fixture. Real server giữ nguyên Auth/Catalog #60, không phục vụ fixture hoặc Create/Get/Retry. #26/#45 và quyền tích hợp riêng là dependency cho real Order flow. Checkout này chưa có bằng chứng HP/E2E.

## #61 · Đặt hàng và tra cứu

Đăng nhập bằng tài khoản CUSTOMER có tên hiển thị. Chọn cửa hàng đã seed, thêm hàng vào giỏ và kiểm tra tổng tham khảo. Đánh dấu đồng ý thanh toán bằng MOCK_BALANCE để mở nút **Đặt hàng**. Giá do Order xác định. Không gửi giá, tiền tệ hoặc danh tính khách trong payload.

- Sau 202, UI hiển thị PENDING và đọc trạng thái qua GET. Chỉ hiển thị kết quả cuối khi snapshot khớp đơn đã nhận. **Đơn vừa đặt** mở lại tra cứu bằng GET.
- Khi mất phản hồi, dùng **Gửi lại cùng yêu cầu**. Giữ nguyên giỏ đã chốt, key và correlation ID. Không tự gửi lại POST. Khi hết phiên, đăng nhập lại cùng tài khoản trong tab để tiếp tục. Dữ liệu chỉ lưu trong bộ nhớ trang. Tải lại hoặc đóng tab làm mất khả năng khôi phục key, cần đối soát đơn chưa rõ kết quả trước khi đặt mới.
- AC-01/02/03/08, API14 §4 và §13.1 được kiểm bằng test coordinator, session, proxy TLS và snapshot. Test Node không chứng minh hiệu ứng nghiệp vụ.

### Kiểm thử trình duyệt cô lập

`e2e/checkout.mjs` cung cấp các bước Playwright cho harness HTTPS có dispatcher, Gate và sender thật như #247. Chỉ dùng với DB thử nghiệm riêng. Harness truyền Page và hàm chụp ảnh, không ghi cookie, mật khẩu hoặc CSRF vào log. Trình duyệt và transport của Playwright phải tin chứng chỉ frontend, proxy phải tin CA của Order.

1. Seed CUSTOMER có display name, STORE-001, SKU-001 tên Fixture, đơn giá 100 VND, tồn 10. Gọi `login(page, origin, username, password)`, rồi `checkout(page, capture)`. Hàm kiểm consent, nhấn hai lần, bỏ phản hồi 202 đầu tiên và so sánh replay qua mạng thật.
2. Dùng đúng Order trả về để kiểm DB và khởi động Payment với cohort của Attempt đầu, seed 500 VND trong DB riêng sau readiness. Gọi `confirmed(page, orderId, capture)`. Đối chiếu các proof, ledger và Outbox cùng Order ở harness.
3. Kiểm replay và 409 bằng session gốc, 403 bằng tài khoản khác, rồi đợi hết thời hạn phiên tuyệt đối của profile cô lập và gọi `expire(page, capture)` để kiểm 401 khi cookie còn trong trình duyệt. Dừng dịch vụ và xóa tài nguyên fixture. Không chạy các bước này trên production.
