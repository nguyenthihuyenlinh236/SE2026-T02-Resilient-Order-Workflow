# Order Service – Create và Get Order

## Demo HTTPS cục bộ

Từ thư mục gốc, dùng Bash, JDK 17, Maven, Docker, OpenSSL, curl và jq. Nếu chưa có JAR của checkout hiện tại, chạy `mvn -B -pl order-service package`. Dùng curl 7.63+ và shell sạch, tắt trace và để trống cổng 8081. Ví dụ chạy riêng Order với PostgreSQL 16 tạm thời trên loopback. Publisher mặc định tắt. Demo bỏ kiểm tra health RabbitMQ như `OrderDemoProfileTests`, chỉ để thử Create/Get.

Chạy trọn khối dưới đây. Mỗi lần chạy tạo chứng thư localhost, tài khoản và mật khẩu mới. Chỉ dùng trong môi trường demo cô lập. Khi thoát, script dừng Order, xóa container cùng dữ liệu tạm và xóa thư mục chứa khóa, cookie và token.

```bash
(
set -euo pipefail
umask 077
tmp=$(mktemp -d)
cleanup() {
  if [[ -n ${app:-} ]]; then kill "$app" 2>/dev/null || true; wait "$app" || true; fi
  if [[ -n ${db:-} ]]; then docker stop "$db" >/dev/null || true; fi
  rm -rf -- "$tmp"
}
app= db=
trap cleanup EXIT
export POSTGRES_HOST=127.0.0.1 POSTGRES_USER=demo_app
db=$(POSTGRES_PASSWORD=$(openssl rand -hex 32) docker run --rm -d -p 127.0.0.1::5432 -e POSTGRES_PASSWORD postgres:16-alpine)
export POSTGRES_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PORT=$(docker port "$db" 5432/tcp | cut -d: -f2)
for i in {1..60}; do
  if docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
  sleep 1
done
# Tài khoản ứng dụng riêng, chỉ sở hữu DB demo để Flyway tạo schema.
docker exec -i "$db" psql -X -U postgres -v ON_ERROR_STOP=1 <<SQL
CREATE ROLE demo_app LOGIN PASSWORD '$POSTGRES_PASSWORD';
CREATE DATABASE order_db OWNER demo_app;
SQL

export SPRING_PROFILES_ACTIVE=demo ORDER_SERVICE_PORT=8081 SERVER_ADDRESS=127.0.0.1
export ORDER_AUTH_SECURE_COOKIES=true MANAGEMENT_HEALTH_RABBIT_ENABLED=false
export SERVER_SSL_ENABLED=true SERVER_SSL_KEY_STORE_TYPE=PKCS12
export SERVER_SSL_KEY_STORE="file:$tmp/server.p12"
export SERVER_SSL_KEY_STORE_PASSWORD=$(openssl rand -hex 24)
keytool -genkeypair -alias demo -keyalg RSA -storetype PKCS12 -validity 1 \
  -keystore "$tmp/server.p12" -storepass:env SERVER_SSL_KEY_STORE_PASSWORD \
  -dname CN=localhost -ext SAN=dns:localhost
keytool -exportcert -rfc -alias demo -keystore "$tmp/server.p12" \
  -storepass:env SERVER_SSL_KEY_STORE_PASSWORD -file "$tmp/localhost.pem"

export ORDER_DEMO_PRINCIPAL_ID="DEMO-$(openssl rand -hex 8)"
export ORDER_DEMO_USERNAME="user-$(openssl rand -hex 8)"
export ORDER_DEMO_PASSWORD=$(openssl rand -hex 24)
java -jar order-service/target/order-service-0.0.1-SNAPSHOT.jar >"$tmp/order.log" 2>&1 &
app=$!
origin=https://localhost:8081
api=$origin/api/v1
touch "$tmp/cookies"
request() {
  curl -q -4 -fsS -w '%{stderr}HTTP %{http_code} %{url_effective}\n' --noproxy localhost --cacert "$tmp/localhost.pem" \
    -b "$tmp/cookies" -c "$tmp/cookies" -H "Origin: $origin" "$@"
}
for i in {1..90}; do
  if request "$origin/actuator/health" 2>/dev/null | jq -e '.status=="UP"' >/dev/null; then break; fi
  kill -0 "$app" || break
  sleep 1
done
request "$origin/actuator/health" | jq -e '.status=="UP"'
csrf() {
  request "$api/auth/csrf" | jq -er '"X-CSRF-TOKEN: " + (.token | select(length > 0))' >"$tmp/csrf"
}
csrf
jq -n '{username:env.ORDER_DEMO_USERNAME,password:env.ORDER_DEMO_PASSWORD}' |
  request -H @"$tmp/csrf" -H 'Content-Type: application/json' --data-binary @- "$api/auth/login"
csrf
request "$api/auth/me" | jq -e '.roles == ["CUSTOMER"]'
key=$(openssl rand -hex 16)
order=$(request -H @"$tmp/csrf" -H "Idempotency-Key: $key" -H 'Content-Type: application/json' \
  --data '{"storeId":"STORE-001","items":[{"sku":"SKU-001","quantity":2}],"paymentMethod":"MOCK_BALANCE","paymentConsent":true}' \
  "$api/orders")
jq . <<<"$order"
id=$(jq -er '.orderId' <<<"$order")
request "$api/orders/$id" | jq .
request -X POST -H @"$tmp/csrf" "$api/auth/logout"
)
```

## Hợp đồng API14 §4 và §13

- Bootstrap CSRF tạo phiên. Login thành công trả 204 và thay phiên. Giữ cookie `ROWSESSION` mới, lấy lại CSRF trước khi POST Create hoặc logout (204). GET dùng session, không yêu cầu CSRF.
- Chỉ CUSTOMER tạo đơn. Server xác định owner từ principal và giá từ catalog. Profile demo có SKU-001 và SKU-002 tại STORE-001. Chỉ gửi `paymentConsent: true` khi khách hàng đã đồng ý thanh toán.
- Create trả 202 với orderId, status PENDING, createdAt, expireAt và correlationId. Dùng một `Idempotency-Key` (1–512 ký tự ASCII hiển thị, không khoảng trắng) cho mỗi yêu cầu logic. Cùng principal, key và payload chuẩn hóa trả lại snapshot 202 ban đầu. Đổi payload trả 409 IDEMPOTENCY_KEY_CONFLICT.
- GET trả 200, `Cache-Control: no-store`, trạng thái hiện tại, thời gian, correlationId, store, snapshot giá từng item và tổng tiền dạng chuỗi thập phân, currency, consentReference, reservationStatus, obligationId, currentAttemptId và attempts. Owner nhận gợi ý retry hiện hành. OPERATOR có grant đúng đơn chỉ được đọc, luôn nhận canRetryPayment=false và retryReason=null. attempts[].retryable mô tả kết quả nghiệp vụ.
- GET trả 400 INVALID_IDENTIFIER nếu ID sai, 401 UNAUTHENTICATED nếu phiên không hợp lệ, 403 ORDER_ACCESS_DENIED nếu thiếu quyền hoặc 404 ORDER_NOT_FOUND nếu không có đơn.

## CR-O01-GET-01 — Quản trị Operator đọc đơn

Ở profile `demo`, cung cấp đồng thời `ORDER_DEMO_OPERATOR_PRINCIPAL_ID`, `ORDER_DEMO_OPERATOR_USERNAME` và `ORDER_DEMO_OPERATOR_PASSWORD` qua kho bí mật lúc chạy. Bỏ trống cả ba để không tạo tài khoản. Seed chỉ thêm OPERATOR chưa có quyền, không ghi đè tài khoản hay phục hồi quyền khi restart.

Chỉ quản trị viên được chỉ định dùng tài khoản PostgreSQL cá nhân thuộc nhóm quản trị `order_access_admin` do DBA quản lý ngoài ứng dụng. Không dùng superuser, tài khoản dùng chung hay runtime. DBA giới hạn quyền đọc/khóa Order và cập nhật users, tách quyền quản trị khỏi runtime. Bật thu thập log PostgreSQL mức LOG và lưu kết quả psql trong kênh kiểm toán có kiểm soát trước khi thao tác. Không đưa mật khẩu vào lệnh. Từ gốc repo, kết nối tới order_db qua cấu hình psql bảo mật và chạy một lệnh cho mỗi quyết định đã duyệt.

```sh
psql -X -d order_db -v action=grant -v principal=OP-01 -v order_id=ORD-001 -v correlation=REQ-001 -f infra/postgres/operator-access.sql
psql -X -d order_db -v action=revoke -v principal=OP-01 -v order_id=ORD-001 -v correlation=REQ-002 -f infra/postgres/operator-access.sql
psql -X -d order_db -v action=disable -v principal=OP-01 -v order_id='' -v correlation=REQ-003 -f infra/postgres/operator-access.sql
```

Đối chiếu transaction ID của bản ghi server với kết quả commit và mã yêu cầu. Chỉ ghi nhận thành công sau COMMIT. Nếu mất kết nối phải xác minh lại trong DB trước khi kết luận. Thu hồi grant không cấp quyền khác. Không có API quản trị. Client chỉ đọc vai trò danh tính qua `/api/v1/auth/me`.
