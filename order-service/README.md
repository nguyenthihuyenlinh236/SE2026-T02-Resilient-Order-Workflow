# Order Service – Create và Get Order

Order Service chạy mặc định tại `http://localhost:8081` và sở hữu `order_db`.

## Chạy profile demo

Khởi động PostgreSQL và RabbitMQ từ thư mục gốc repository:

```powershell
docker compose up -d --wait
$env:SPRING_PROFILES_ACTIVE = "demo"
mvn -pl order-service spring-boot:run
```

Flyway tự tạo `product_catalog`, `orders`, `order_items` và `idempotency_records`.
Profile `demo` nạp các SKU mẫu `SKU-001`, `SKU-002` và `SKU-INACTIVE` cho `STORE-001`.

## Tạo Order

`POST /api/v1/orders` yêu cầu hai header:

- `X-Client-Id`: định danh kỹ thuật của caller, tối đa 128 ký tự theo định dạng Identifier.
- `Idempotency-Key`: khóa cho một yêu cầu tạo Order logic, 1–512 ký tự ASCII hiển thị và không có whitespace.

`X-Client-Id` hiện chỉ dùng để tạo scope idempotency `(clientId, key)`. Nó không phải bằng
chứng xác thực và không được suy ra từ `customerId`. Khi bổ sung authentication, giá trị này
phải được lấy hoặc đối chiếu với principal tin cậy tại gateway/service.

```powershell
$headers = @{
    "X-Client-Id"       = "CLIENT-001"
    "Idempotency-Key"   = "create-order-demo-001"
    "X-Correlation-Id"  = "corr-demo-001"
}

$body = @{
    customerId = "CUSTOMER-001"
    storeId = "STORE-001"
    items = @(
        @{ sku = "SKU-001"; quantity = 2 }
        @{ sku = "SKU-002"; quantity = 1 }
    )
} | ConvertTo-Json -Depth 4

$order = Invoke-RestMethod -Method Post `
    -Uri "http://localhost:8081/api/v1/orders" `
    -Headers $headers -ContentType "application/json" -Body $body

$order
```

Response `202 Accepted`:

```json
{
  "orderId": "ORD-...",
  "status": "PENDING",
  "createdAt": "2026-11-14T03:00:00Z",
  "expireAt": "2026-11-14T03:15:00Z",
  "correlationId": "corr-demo-001"
}
```

Gửi lại cùng `X-Client-Id`, `Idempotency-Key` và payload đã chuẩn hóa sẽ trả response tạo
Order ban đầu. Cùng scope/key nhưng payload khác trả `409 IDEMPOTENCY_KEY_CONFLICT`.

## Tra cứu Order

```powershell
Invoke-RestMethod -Uri "http://localhost:8081/api/v1/orders/$($order.orderId)"
```

GET trả trạng thái hiện tại của Order. ID sai định dạng trả `400 INVALID_IDENTIFIER`; Order
không tồn tại trả `404 ORDER_NOT_FOUND`.

### CR-O01-GET-01 — Quản trị Operator đọc đơn

Ở profile `demo`, cung cấp đồng thời `ORDER_DEMO_OPERATOR_PRINCIPAL_ID`, `ORDER_DEMO_OPERATOR_USERNAME` và `ORDER_DEMO_OPERATOR_PASSWORD` qua kho bí mật lúc chạy. Bỏ trống cả ba để không tạo tài khoản. Seed chỉ thêm OPERATOR chưa có quyền, không ghi đè tài khoản hay phục hồi quyền khi restart.

Chỉ quản trị viên được chỉ định dùng tài khoản PostgreSQL cá nhân thuộc nhóm quản trị `order_access_admin` do DBA quản lý ngoài ứng dụng. Không dùng superuser, tài khoản dùng chung hay runtime. DBA giới hạn quyền đọc/khóa Order và cập nhật users, tách quyền quản trị khỏi runtime. Bật thu thập log PostgreSQL mức LOG và lưu kết quả psql trong kênh kiểm toán có kiểm soát trước khi thao tác. Không đưa mật khẩu vào lệnh. Từ gốc repo, kết nối tới order_db qua cấu hình psql bảo mật và chạy một lệnh cho mỗi quyết định đã duyệt.

```sh
psql -X -d order_db -v action=grant -v principal=OP-01 -v order_id=ORD-001 -v correlation=REQ-001 -f infra/postgres/operator-access.sql
psql -X -d order_db -v action=revoke -v principal=OP-01 -v order_id=ORD-001 -v correlation=REQ-002 -f infra/postgres/operator-access.sql
psql -X -d order_db -v action=disable -v principal=OP-01 -v order_id='' -v correlation=REQ-003 -f infra/postgres/operator-access.sql
```

Đối chiếu transaction ID của bản ghi server với kết quả commit và mã yêu cầu. Chỉ ghi nhận thành công sau COMMIT. Nếu mất kết nối phải xác minh lại trong DB trước khi kết luận. Thu hồi grant không cấp quyền khác. Không có API quản trị. Client chỉ đọc vai trò danh tính qua `/api/v1/auth/me`.
