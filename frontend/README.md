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

Build loại checkout mẫu và fixture. Chế độ real chỉ mở thêm Create và GET của #61.

## #61 · Đặt hàng và tra cứu

Đăng nhập bằng tài khoản CUSTOMER có tên hiển thị. Chọn cửa hàng đã seed, thêm hàng vào giỏ và kiểm tra tổng tham khảo. Đánh dấu đồng ý thanh toán bằng MOCK_BALANCE để mở nút **Đặt hàng**. Giá do Order xác định. Không gửi giá, tiền tệ hoặc danh tính khách trong payload.

- Sau 202, UI hiển thị PENDING và đọc trạng thái qua GET. Chỉ hiển thị kết quả cuối khi snapshot khớp đơn đã nhận. **Đơn vừa đặt** mở lại tra cứu bằng GET.
- Khi mất phản hồi, dùng **Gửi lại cùng yêu cầu**. Giữ nguyên giỏ đã chốt, key và correlation ID. Không tự gửi lại POST. Khi hết phiên, đăng nhập lại cùng tài khoản trong tab để tiếp tục. Dữ liệu chỉ lưu trong bộ nhớ trang. Tải lại hoặc đóng tab làm mất khả năng khôi phục key, cần đối soát đơn chưa rõ kết quả trước khi đặt mới.
- AC-01/02/03/08, API14 §4 và §13.1 được kiểm bằng test coordinator, session, proxy TLS và snapshot. Test Node không chứng minh hiệu ứng nghiệp vụ.

### Demo HP1 tự động trên Linux, profile cô lập #247

Chạy từ gốc repo bằng JDK 17, Maven 3.9+, Docker, Node 24.5+, OpenSSL, certutil (libnss3-tools) và Chromium ở `/usr/bin/chromium`. Chạy bằng tài khoản thường. Chuẩn bị trước khi trình diễn, giữ nguyên cache Maven, Docker và thư mục node_modules.

```bash
docker info
docker pull postgres:16-alpine
mvn -B -ntp -pl order-service,inventory-service,payment-service clean package -DskipTests
(cd frontend && npm ci && npm run build && npm run lint && npm test &&
  npm install --no-save --package-lock=false --ignore-scripts playwright@1.61.1)
```

Lệnh sau khởi động cả ba dịch vụ, frontend HTTPS và Chromium headless. Không cần Compose, tài khoản thật hay chỉnh .env. Chạy một lần có mạng để làm nóng cache Testcontainers và Surefire.

```bash
mvn -B -ntp -pl order-service -Dtest=RealForwardWorkflowIntegrationTests#autonomousThreeServices \
  -Dtest.real.forward.workflow=true -Dtest.browser.checkout=true -Dcheckout.node="$(command -v node)" test
```

- Fixture kiểm tra danh tính ba DB PostgreSQL 16, Flyway, HTTPS và dispatcher. Inventory phải sẵn sàng trước Reserve. Payment khởi động sau khi có đúng Order và Attempt, rồi seed 500 VND trước Capture. Broker không thuộc luồng này. Điểm kiểm tra là Outbox, không phải giao thông báo.
- Playwright đăng nhập CUSTOMER `forward-fixture-owner` bằng mật khẩu tạm truyền qua stdin. Xem cửa hàng STORE-001, thêm 2 Fixture (SKU-001, 100 VND/sp), vào giỏ, cập nhật số lượng và xác nhận lại consent MOCK_BALANCE. Nhấn Đặt hàng hai lần chỉ gửi một POST. Sau khi mất phản hồi 202 thật, chọn Gửi lại cùng yêu cầu. Kiểm tra PENDING, lỗi GET và Tải lại trạng thái. Chỉ GET cùng đơn trả CONFIRMED mới cho phép màn hình xác nhận.
- Theo dõi ảnh trong thư mục mới của `order-service/target/checkout61/` theo thứ tự catalog, consent, lost-response, pending, unavailable, confirmed. Chỉ dùng ảnh của lần chạy hiện tại. Kiểm log `forward45` cùng order/trace, Gate và proof RESERVE → CAPTURE → COMMIT, đúng một debit 200 VND, còn 300, on_hand/reserved/sold từ 10/0/0 sang 10/0/2, đúng một OrderConfirmed cùng giao dịch trước TTL. Cần dòng `forward45 browser`, 1 test đạt, 0 skip và BUILD SUCCESS.
- Fixture tự dừng tiến trình và container riêng. Chạy lại lệnh test để có DB mới. Không xóa volume dùng chung. Nếu lỗi, chỉ xem log cục bộ tại đường dẫn JUnit báo, không chia sẻ tệp chứa khóa hoặc log thô. Sau khi tiến trình dừng, dọn đúng thư mục tạm của lần chạy lỗi. Lần build clean kế tiếp xóa ảnh.
- Trước buổi demo offline, kiểm tra trên máy trình chiếu khi ngắt mạng ngoài, giữ loopback và Docker, chạy lại lệnh test với `mvn -o` và đối chiếu đầy đủ các mốc trên. Không chạy lại npm ci khi offline. Đây là rehearsal tự động, chưa nghiệm thu #66 hoặc phiên thao tác thủ công.
