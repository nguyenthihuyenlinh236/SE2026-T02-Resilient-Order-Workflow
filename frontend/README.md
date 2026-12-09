# Frontend #60

Checkpoint hiện tại là Catalog và giỏ hàng với fixture cục bộ. HTML, CSS và ES modules chạy trực tiếp trên trình duyệt. Node.js 22+ chạy scripts, HTTP fixture và kiểm thử. Stack này không thêm dependency runtime hoặc bundler. [Plan stack/auth boundary đang chờ review](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/60#issuecomment-7557159100).

## Chạy từ clean checkout

```sh
cd frontend
npm ci
npm run lint
npm test
npm run build
FRONTEND_MODE=mock npm run dev
```

Mở `http://127.0.0.1:3000/`. `DEMO-STORE` có sản phẩm đặt được và không đặt được. `EMPTY-STORE` trả danh mục trống. Fixture nằm trong `mock/`, được phục vụ bởi server loopback khi bật `FRONTEND_MODE=mock` tường minh. Build `dist/` không chứa fixture hoặc server. Catalog và giỏ dùng state trong bộ nhớ. Tổng tiền trên màn hình chỉ để tham khảo.

Backend Auth #75 và Catalog #91 đã tích hợp trên `dev`. Cấu hình proxy HTTPS và giao diện login/CSRF/me/logout phụ thuộc review plan §17.3. Cách chạy hiện tại chỉ dùng fixture và không gửi request tới Order. Chưa có kết quả kiểm tra cookie, CSRF, correlation hoặc Catalog qua frontend và backend thật.

## Truy vết và kiểm thử

| Yêu cầu | File và bằng chứng |
|---|---|
| FR-01/02, API14 §4 và §13.1 | `src/cart.js`, `src/catalog.js`, `test/`. Số lượng nguyên dương, từ chối nhập sai và vượt ngưỡng, giỏ riêng theo cửa hàng, tổng decimal chính xác để hiển thị, fixture theo schema và ETag theo cửa hàng. AC-01.1 Create thuộc checkpoint sau. |
| NFR-12, wireframe #59 | `src/shop.js`, `src/views.js`, `index.html`, `styles.css`. Chromium headless trên viewport 390×844 kiểm loading, submit số lượng bằng Enter, thông báo và focus khi nhập sai, tổng giỏ, store trống, lỗi mạng giữ giỏ, và kích thước ngang. |
| FR-16, API14 §3.4.1/13.1, AC-12.1 | Pending review auth boundary. Cần test bootstrap, login/logout/me, token rotation, expiry/401/403, cookies và correlation trên proxy sang backend thật. |

Fixture không phải bằng chứng HP hoặc nghiệm thu demo. Checkout, Create, Order status và payment retry dành cho #61.
