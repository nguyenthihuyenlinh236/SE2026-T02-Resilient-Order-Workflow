# Backend Delivery CP1 — #69

Backend Delivery kiểm tra PR vào `dev` khi backend, POM, hạ tầng hoặc workflow này đổi. Job `pr-smoke` chỉ có `contents: read`. Không chạy trên push, đăng nhập registry, publish hoặc deploy. Maven CI của nhóm vẫn chạy độc lập. Quyết định bật phát hành trên dev cần review và cấp quyền riêng.

## Chạy trong môi trường dùng một lần

Dùng Linux, checkout sạch, JDK 17, Maven 3.9, Python ≥3.9, Bash, Git, OpenSSL, curl, jq, coreutils, Docker Engine + BuildKit và Compose v2 hỗ trợ `!reset` (đã kiểm tra config với 2.40.3). Dùng Docker mặc định của runner riêng, không dùng daemon chứa dữ liệu của người dùng. Cần quyền tải dependency và base image công khai.

```bash
bash infra/cd/verify-backend.sh
```

1. Script tạo project theo run ID, attempt và hậu tố ngẫu nhiên. Biến kết nối tạm được sinh riêng trong thư mục riêng tư, không cần sao chép `.env`. Capacity 1048576 byte là fixture smoke theo #62. Hai volume PostgreSQL và RabbitMQ thuộc project này.
2. `mvn -B clean verify` chạy toàn reactor, kể cả Notification. Kiểm tra manifest, launcher, lớp ứng dụng và CRC của `<service>/target/<service>-0.0.1-SNAPSHOT.jar` cho Order, Inventory, Payment. Nếu đổi version hoặc entrypoint, cập nhật kiểm tra tương ứng. Mỗi context chỉ chứa `app.jar`; Dockerfile không build lại ứng dụng.
3. Job ghi revision thực tế (trên PR thường là merge preview), SHA-256 JAR, local image ID, UID và Java runtime. Tag cục bộ là `<project>-<service>:<revision>`. Đối chiếu image đang chạy và SHA-256 của JAR bên trong. ID local không phải registry digest. Base Java dùng tag, không cam kết rebuild giống từng byte.
4. Overlay dùng mạng nội bộ, PostgreSQL 5432 và RabbitMQ 5672. Chờ bootstrap và topology #62. Order dùng publisher riêng. Inventory/Payment chỉ dùng HTTP nên tắt Rabbit health theo [interface #62](../rabbitmq/README.md), giữ DB health. Backend chỉ mở cổng loopback ngẫu nhiên. Sau Compose wait 180 giây, poll trong 120 giây, mỗi HTTP request tối đa 3 giây. Cả ba phải trả HTTP 200 tại `/actuator/health`, status và DB đều UP, riêng Order cần Rabbit UP.
5. Đọc các dòng `Verified`, `Local image`, `verified uid`, `HTTP 200`, `CP1 cleanup` trong job. Khi lỗi, xem phase, service, exit code và nhóm lỗi được lọc từ 80 dòng log cuối. Maven CI riêng có báo cáo test. Không chia sẻ raw logs, env hay Compose config chứa password.
6. EXIT trap dọn container, network, volume thuộc project tạm và tag image riêng của lần chạy. Cleanup lỗi làm job lỗi nếu bước chính thành công, giữ mã lỗi gốc nếu bước chính thất bại. Nếu runner bị hủy cứng, đối chiếu tên project đã ghi và nhãn Compose trước khi dọn riêng tài nguyên của lần chạy đó. Không prune hoặc xóa volume dữ liệu thật.

## Phát hành và rollback (chưa kích hoạt)

CP1 hiện không sinh bản phát hành. Chỉ sau khi nhóm duyệt gate và có manifest đầy đủ mới dùng ba image đã phát hành. Kiểm tra quyền đọc, SHA, digest, backup và tương thích schema với owner. Trên môi trường demo được duyệt, đặt `CD_IMAGE_PREFIX` theo manifest, `CD_IMAGE_TAG` bằng SHA đầy đủ và cấu hình các biến #62 trong env riêng. Dùng project demo độc lập. Ví dụ với Bash, sau khi đã xuất các biến trên:

```bash
dc=(docker compose -p app08-demo -f docker-compose.yml -f infra/cd/compose.backend.yml)
for svc in order-service inventory-service payment-service; do
  docker pull "$CD_IMAGE_PREFIX-$svc:$CD_IMAGE_TAG"
done
# Chỉ tiếp tục sau khi đối chiếu đủ ba RepoDigests với manifest.
"${dc[@]}" up -d --wait --wait-timeout 180
for pair in order-service:8081 inventory-service:8082 payment-service:8083; do
  addr=$("${dc[@]}" port "${pair%:*}" "${pair#*:}")
  curl -fsS --max-time 5 "http://$addr/actuator/health" | jq -e '.status=="UP"'
done
```

Khi rollback tương thích, giữ project, credentials và dữ liệu, chọn lại SHA cũ đã đối chiếu đủ ba digest rồi kiểm tra health và nghiệp vụ. Nếu migration không tương thích, dừng để lập kế hoạch phục hồi cùng owner. Không sửa checksum, không xóa volume để rollback.

Smoke chỉ chứng minh khởi động và health. HP1, HP2, full-stack, Notification/Frontend images và release manifest còn phụ thuộc CP2 cùng #32/#33, #52/#66.
