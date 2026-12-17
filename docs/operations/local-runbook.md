# Runbook local APP-08

## Khởi động và xác minh

1. Làm theo [README gốc](../../README.md#yêu-cầu) với JDK 17, Maven và Docker Compose v2. Ghi revision bằng `git rev-parse HEAD`. Dùng checkout và dữ liệu thử riêng.
2. Tạo `.env` từ mẫu nếu chưa có. Dùng credential thử mới, tổng hợp từ bên ngoài repository, cho Compose và cho từng JAR. Kiểm `docker compose config --quiet` sau khi nạp override để bắt lỗi cú pháp, rồi xác minh giá trị override thực tế qua cấu hình khởi động đã lọc mà không in credential. Không dùng fallback, giữ cấu hình chứa credential trên máy và dùng DB/port cô lập.
3. Chạy `docker compose up -d --wait`, kiểm `docker compose ps` cho PostgreSQL, DB bootstrap Notification, RabbitMQ và topology. Compose chỉ khởi động hạ tầng. Dùng ba JAR đã kiểm của đúng revision, không rebuild hoặc tải thêm, khởi động Order, Inventory và Payment với external config đã duyệt theo [README](../../README.md#chạy-và-kiểm-tra). Flyway dùng migration đi kèm revision của từng service.
4. Kiểm `/actuator/health` trên 8081, 8082 và 8083. Dừng khi health khác UP hoặc Flyway báo lỗi. Lưu tên service, revision và thông báo lỗi đã loại dữ liệu nhạy cảm. Xem hướng dẫn dừng trong README để giữ dữ liệu local.

Compose local chạy một node PostgreSQL và một node RabbitMQ. Môi trường single-node không có HA và chỉ dùng để phát triển, kiểm thử hoặc diễn tập.

Notification có database và role runtime/migration riêng. Compose gốc provision hạ tầng; [CP1](../../infra/cd/README.md) kiểm image và health của Order, Inventory, Payment. Notification nằm ngoài phạm vi image/health smoke CP1.

[Frontend](../../frontend/README.md) ở mock mode chỉ dùng fixture cục bộ. Ở real mode, proxy chỉ mở các route Auth và Catalog được liệt kê trong hướng dẫn frontend. Order HTTPS có [demo Create/Get riêng](../../order-service/README.md). Dùng đúng route được hỗ trợ của từng cách chạy.

Trên Windows, bootstrap Notification cần script shell dùng LF. Nếu container bootstrap báo `set: Illegal option` hoặc lỗi cú pháp từ `sh`, kiểm `git ls-files --eol infra/postgres/bootstrap-notification.sh`. Nếu hiện `w/crlf`, dùng checkout mới theo lệnh clone trong README để giữ LF. Giữ nguyên checkout và volume đang có dữ liệu.

## Smoke và dữ liệu kiểm thử

- **CP1 trên Linux cô lập:** chạy `bash infra/cd/verify-backend.sh` theo [prerequisites CP1](../../infra/cd/README.md#chạy-trong-môi-trường-dùng-một-lần). Kỳ vọng reactor thành công, ba backend HTTP 200/UP và cleanup thành công. Lưu revision, link CI/log đã lọc và kết quả từng health check.
- **Rollback và replay trên PostgreSQL:** dùng [seed và lệnh Maven của #58](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/33#issuecomment-7691285405). Testcontainers tạo DB riêng. Inventory Commit có một journal/proof và bán 2 đơn vị; Payment Capture 100 VND từ số dư 175 còn 75 và có một debit. Cả hai giữ kết quả khi replay sau lỗi mô phỏng sau commit.

## Chuẩn bị demo offline

1. Chốt với Hà (#66/#69) revision và kịch bản chạy. Trên máy demo, chuẩn bị trước đúng image và artifact của revision đã chốt, gồm image hạ tầng, JAR backend và frontend nếu dùng. Đối chiếu digest hoặc checksum với bằng chứng phát hành có sẵn. Nếu kịch bản cần build hoặc chạy test tại chỗ, nạp sẵn dependencies Maven/npm và kiểm lệnh offline trước buổi demo.
2. Chuẩn bị project Compose riêng, cấu hình cổng và credential thử, chứng chỉ TLS và CA đã được máy demo tin cậy, cùng seed cục bộ cho kịch bản đã chọn. Giữ khóa và credential ngoài repo. Kiểm tra khởi động và health trước khi tập ngắt mạng.
3. Khi demo, dùng artifact đã nạp và endpoint loopback. Với Compose, dùng `docker compose up -d --wait --pull never --no-build` trên đúng project và env đã chuẩn bị, sau đó khởi động riêng ba JAR đã kiểm bằng external config. Không rebuild, tải artifact/dependency hoặc chạy bước cần registry/Internet. Dừng nếu thiếu artifact, TLS, seed hoặc credential thử mới.

Chạy thử khi ngắt mạng **chưa được xác minh**. Khi Hà chạy rehearsal #66, ghi revision, artifact, lệnh, trạng thái health và kết quả kịch bản để bổ sung bằng chứng.

### Checklist preflight trên máy demo

Thực hiện checklist này trên một project Compose cô lập sau khi Hà chốt candidate và cung cấp artifact. Mỗi dòng phải có
revision, thời gian UTC, lệnh đã chạy, expected, actual và đường dẫn log đã lọc. Không ghi credential, private key,
session hoặc log daemon thô vào repository.

| Hạng mục | Cách kiểm | Điều kiện đạt | Trạng thái hiện tại |
|---|---|---|---|
| Platform và artifact | Đối chiếu Linux amd64, candidate SHA, manifest, `SHA256SUMS` và 15 checksum của kit | SHA, kích thước và revision khớp artifact đã chốt | PREPARED; máy demo chưa xác minh |
| Preload image | Đối chiếu `images.json`, reference, platform và digest bằng `docker image inspect`; dùng `--pull never` | Tất cả image được nạp sẵn đúng digest, không cần registry | NOT_RUN |
| TLS/CA | Kiểm tra endpoint loopback, hostname trong certificate và trust store bằng CA được cấp | Handshake thành công với CA/hostname đúng; không dùng `-k` hoặc bỏ kiểm tra hostname | NOT_RUN |
| Config và credential | Dùng credential thử mới qua env/file ngoài repo cho Compose và từng JAR. `docker compose config --quiet` chỉ kiểm cú pháp. Xác minh override hiệu lực qua log/cấu hình đã lọc | Không còn fallback hoặc placeholder ngoài phạm vi fixture, project trỏ đúng DB/port cô lập, không lộ giá trị | NOT_RUN |
| Seed | Nạp seed thử vào DB riêng, ghi version và số dòng kiểm tra qua công cụ được cấp | Seed đúng revision, không sửa thủ công ledger, journal, stock hoặc state nghiệp vụ | NOT_RUN |
| Health và migration | Chạy Compose hạ tầng với `--pull never --no-build`, rồi khởi động ba JAR đã kiểm bằng external config. Kiểm `docker compose ps` và `/actuator/health` 8081–8083 | Ba backend trả HTTP 200/UP và Flyway không báo lỗi checksum | NOT_RUN |
| Offline rehearsal | Tắt network sau preload, chạy đúng kịch bản đã chốt, lưu log và trạng thái cuối | Không có bước tải image/dependency; kết quả kịch bản khớp expected | NOT_RUN |

Nếu một mục thiếu artifact, digest, CA, seed, credential thử hoặc health thì dừng tại mục đó và ghi `BLOCKED` hoặc
`NOT_RUN` cùng nguyên nhân. Không suy ra runtime readiness từ checksum kit, CI xanh hoặc file inventory. Sau rehearsal,
chỉ dọn container, network và volume thuộc project cô lập đã tạo, rồi ghi kết quả cleanup.

## Quan sát và xử lý

| Tình huống | Kiểm tra và điểm dừng |
|---|---|
| Service không lên hoặc migration lỗi | Kiểm `docker compose ps -a`, health và lỗi Flyway đầu tiên. Đối chiếu revision, DB/role và migration history theo quyền đọc. Dừng khi checksum lệch hoặc kết nối nhầm DB. Chuyển owner xử lý. |
| Mất phản hồi sau Commit/Capture | Đối chiếu correlation ID, command ID, intent ID, key và journal/proof qua giao diện đã xác thực hoặc test fixture. Kết quả chưa rõ cần giữ nguyên identity để đối soát. Dừng nếu evidence lệch hoặc thiếu. |
| Outbox tồn đọng | Khi publisher đã được bật trong môi trường được duyệt, source đăng ký `order.outbox.pending`, `order.outbox.oldest.seconds`, `order.outbox.publish.attempts` (tag `outcome`), cùng counter `order.outbox.publish.stale` và `order.outbox.publish.retry`. Dùng collector đã cấu hình hoặc log đã lọc; health riêng không xác minh đã publish. |

Các ca restart thật, runtime compensation, HP1/HP2 và ngưỡng cảnh báo chờ bằng chứng tích hợp và quyết định của owner tương ứng. Giữ ledger, journal, Outbox và dữ liệu volume để phục vụ đối soát.

## Kết quả kiểm tra runbook

Ngày 14/12/2026, kiểm hạ tầng từ source commit `da257d9` trên Windows với Docker Engine 29.9.2 và Compose v5.6.1. Sau khi xuất source giữ LF, `docker compose up -d --wait` báo cả bốn container healthy. Truy vấn `pg_database` trả `order_db`, `inventory_db`, `payment_db` và `notification_db`. Project kiểm thử dùng cổng và credentials riêng, rồi chạy `docker compose down`. Kiểm frontend bằng `npm --prefix frontend run lint` và `npm --prefix frontend run build`, cả hai đạt trên Node 24.16.0.

Ở revision `e790c82`, build ba JAR bằng `mvn -o -B -pl order-service,inventory-service,payment-service -am -DskipTests package` rồi chạy với `java -jar` và Compose cô lập. Log Flyway ghi Order V013, Inventory V009 và Payment V008. Cả ba endpoint `/actuator/health` trên các cổng thử 28081–28083 trả HTTP 200 và `UP` khi kiểm trực tiếp qua loopback bằng `curl.exe --noproxy "*"`. Đã dừng ba tiến trình và hạ project thử sau khi kiểm.
