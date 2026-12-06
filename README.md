# Resilient Order Workflow — Microservices Skeleton

Bộ khung ban đầu cho ba Spring Boot microservices độc lập, dùng Java 17, Maven, PostgreSQL và RabbitMQ. Issue SETUP-01 chỉ thiết lập nền tảng chạy và kiểm tra sức khỏe; chưa triển khai nghiệp vụ đặt hàng, Saga hoặc Outbox.

## Thành phần

- `order-service` — cổng mặc định `8081`, database `order_db`.
- `inventory-service` — cổng mặc định `8082`, database `inventory_db`.
- `payment-service` — cổng mặc định `8083`, database `payment_db`.
- PostgreSQL — cổng `5432`; script `infra/postgres/init-databases.sql` tạo ba database.
- RabbitMQ — cổng AMQP `5672`, giao diện quản trị `15672`.
- `docs/` — tài liệu hiện có của nhóm, được giữ nguyên.

## Yêu cầu

- JDK 17
- Maven 3.9+
- Docker Engine/Desktop với Docker Compose v2
- Git để tải và cập nhật repository

Các lệnh dưới đây dùng PowerShell, có thể chạy trong terminal của VS Code. Mở Docker Desktop và đợi Docker Engine sẵn sàng trước khi chạy hạ tầng.

Kiểm tra công cụ:

```powershell
java -version
javac -version
mvn -version
docker compose version
docker info
```

`javac` cần hoạt động; chỉ cài Java runtime là chưa đủ. Kiểm tra Java mà Maven sử dụng trong kết quả `mvn -version`.

## Lấy mã nguồn và mở đúng nhánh

Nếu chưa có repository trên máy:

```powershell
git clone --branch feature/setup-01-skeleton https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow.git
cd SE2026-T02-Resilient-Order-Workflow
```

Nếu đã có repository, mở terminal tại thư mục đó:

```powershell
git status
git fetch origin
git switch feature/setup-01-skeleton
git pull --ff-only origin feature/setup-01-skeleton
```

Nếu có thay đổi chưa commit hoặc Git báo không thể chuyển/cập nhật nhánh, hãy lưu và xử lý các thay đổi trước; không dùng reset/clean để xóa chúng. Trong VS Code, chọn **File → Open Folder** để mở thư mục gốc có `pom.xml` và `docker-compose.yml`.

## Chạy và kiểm tra

Tại thư mục gốc repository, khai báo credentials cho môi trường cục bộ rồi khởi động PostgreSQL, bootstrap DB/role Notification, RabbitMQ và topology provisioner:

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
# Điền password Notification, RabbitMQ và capacity đã duyệt trong .env trước khi chạy.
# Nếu .env đã tồn tại, bổ sung hai biến Notification password mà không đổi credentials cũ.
docker compose up -d --wait
docker compose ps
```

Compose tự đọc `.env`; file này không được commit. Dùng password riêng cho Notification runtime, Notification migration, RabbitMQ admin, publisher và consumer. `RABBITMQ_QUEUE_MAX_LENGTH_BYTES` phải được đặt theo capacity đã duyệt cho môi trường; repository không đặt ngưỡng mặc định. `docker compose ps` cần hiển thị `postgres`, `notification-db-bootstrap`, `rabbitmq` và `rabbitmq-topology` ở trạng thái `healthy`.

`notification-db-bootstrap` tạo hoặc kiểm tra `notification_db`, `notification_app` và `notification_migrator` khi Compose khởi động, kể cả với PostgreSQL volume đã tồn tại. Bootstrap chỉ quản lý quyền cấp database: runtime được `CONNECT`; migration được `CONNECT` và `CREATE`. Quyền trên schema, bảng và sequence thuộc Notification/H06 và không được bootstrap thay đổi. Nếu bootstrap gặp role Notification hiện hữu có membership hoặc ownership ngoài phạm vi dự kiến, nó fail closed để cần review thủ công; không xóa hay reset database/volume.

Nếu đang dùng volume RabbitMQ cũ, trước khi cập nhật hãy giữ nguyên hostname và thông tin admin hiện tại. Lấy hostname bằng `docker inspect (docker compose ps -aq rabbitmq) --format '{{.Config.Hostname}}'` rồi đặt vào `RABBITMQ_NODE_HOSTNAME` trong `.env`. Giá trị mẫu `rabbitmq` chỉ dành cho volume mới; đổi hostname sẽ khiến RabbitMQ mở data directory khác.

`rabbitmq-topology` khai báo topology còn thiếu theo cách idempotent và chỉ healthy khi live exchange, quorum queue, đúng ba binding và service permissions khớp contract. Broker health riêng chỉ xác nhận node đang chạy. Publisher/consumer chỉ nên kết nối sau khi `rabbitmq-topology` healthy; xem [hướng dẫn RabbitMQ](infra/rabbitmq/README.md) để kiểm tra và giữ volume.

Biên dịch và chạy smoke test ứng dụng/HTTP:

```powershell
mvn clean verify
```

Mở ba terminal riêng tại thư mục gốc. Spring Boot đọc biến môi trường của từng terminal. Compose đọc `.env` riêng. Đặt `POSTGRES_HOST`, `POSTGRES_PORT`, `POSTGRES_USER` và `POSTGRES_PASSWORD` trong mỗi terminal nếu cấu hình PostgreSQL khác mặc định.

**Order Service.** Đặt `RABBITMQ_USER` và `RABBITMQ_PASSWORD` bằng giá trị `RABBITMQ_PUBLISHER_USERNAME` và `RABBITMQ_PUBLISHER_PASSWORD` đã cấp qua Compose. Nếu đổi host hoặc cổng AMQP, đặt thêm `RABBITMQ_HOST` hoặc `RABBITMQ_PORT` trong terminal Order. Chờ `rabbitmq-topology` healthy trước khi chạy.

```powershell
mvn -pl order-service spring-boot:run
```

**Inventory và Payment.** Hai service dùng HTTP cho nghiệp vụ. Tắt riêng RabbitMQ health indicator trong từng terminal để kiểm tra sức khỏe phản ánh PostgreSQL và ứng dụng mà không cần cấp quyền broker.

```powershell
$env:MANAGEMENT_HEALTH_RABBIT_ENABLED = "false"
mvn -pl inventory-service spring-boot:run
```

```powershell
$env:MANAGEMENT_HEALTH_RABBIT_ENABLED = "false"
mvn -pl payment-service spring-boot:run
```

Giữ ba terminal mở và đợi mỗi service báo `Started ...Application`. Mở terminal thứ tư để chạy các lệnh kiểm tra bên dưới. Frontend hiện chỉ là placeholder; chưa có giao diện, API đặt hàng hoặc bước chạy `npm`.

Khi cả ba service và hạ tầng đang chạy, kiểm tra endpoint:

```powershell
Invoke-RestMethod http://localhost:8081/actuator/health
Invoke-RestMethod http://localhost:8082/actuator/health
Invoke-RestMethod http://localhost:8083/actuator/health
```

Cả ba endpoint cần trả về `status: UP`. PostgreSQL được kiểm tra ở cả ba service, còn AMQP được kiểm tra ở Order bằng publisher credential. Dùng `docker compose ps` để kiểm tra readiness của topology riêng.

## Dừng ứng dụng

Nhấn `Ctrl+C` trong từng terminal chạy service để dừng ba ứng dụng Spring Boot. Sau đó, tại thư mục gốc repository, dừng hạ tầng và giữ nguyên container/volume để dùng tiếp:

```powershell
docker compose stop
```

Lần chạy sau dùng lại `docker compose up -d --wait` rồi chạy ba service như trên. Nếu muốn gỡ container và network của Compose, vẫn giữ dữ liệu trong named volume:

```powershell
docker compose down
```

Lưu ý: script tạo database của PostgreSQL chỉ chạy khi volume dữ liệu được khởi tạo lần đầu. Nếu dùng volume cũ chưa có ba database, hãy kiểm tra dữ liệu local trước khi quyết định tạo lại volume; lệnh `docker compose down -v` sẽ xóa dữ liệu trong volume.

## Cấu hình

Compose đọc các biến trong `.env`. Khi chạy service bằng Maven, đặt biến kết nối trong môi trường của terminal nếu cần ghi đè giá trị mặc định. Danh sách biến và cổng nằm trong `.env.example`.

## Xử lý lỗi thường gặp

### Không tìm thấy `mvn`, `java` hoặc `javac`

Cài JDK 17 và Maven 3.9+, cấu hình `JAVA_HOME` trỏ tới thư mục JDK và thêm thư mục `bin` của JDK/Maven vào `PATH`. Đóng rồi mở lại terminal/VS Code và chạy lại các lệnh kiểm tra công cụ.

### Docker chưa chạy hoặc container không healthy

Mở Docker Desktop, kiểm tra `docker info`, rồi xem trạng thái và log:

```powershell
docker compose ps -a
docker compose logs --tail 100 postgres rabbitmq rabbitmq-topology
```

### Cổng đang được sử dụng

Kiểm tra các cổng trên Windows:

```powershell
Get-NetTCPConnection -State Listen | Where-Object { $_.LocalPort -in 5432,5672,15672,8081,8082,8083 } | Select-Object LocalAddress,LocalPort,OwningProcess
```

Xác định ứng dụng đang chiếm cổng trước khi dừng nó. Nếu đổi `POSTGRES_PORT` trong `.env`, chạy lại `docker compose up -d --wait` và đặt cùng giá trị trong cả ba terminal service. Nếu đổi `RABBITMQ_PORT`, cập nhật biến trong terminal Order. Với cổng HTTP, dùng `ORDER_SERVICE_PORT`, `INVENTORY_SERVICE_PORT`, `PAYMENT_SERVICE_PORT` và sửa URL kiểm tra tương ứng.

### PostgreSQL báo sai mật khẩu hoặc thiếu database

Kiểm tra service đang kết nối đúng PostgreSQL của Compose, thay vì một PostgreSQL khác trên máy. Đối chiếu các biến `POSTGRES_*` trong terminal service với cấu hình `.env`. Đổi `POSTGRES_USER`/`POSTGRES_PASSWORD` trong `.env` không cập nhật tài khoản đã tồn tại trong volume; cần dùng thông tin của database hiện có hoặc cập nhật tài khoản bằng quyền quản trị phù hợp. Không xóa volume để thử sửa lỗi khi chưa sao lưu dữ liệu.

Nếu log báo thiếu `order_db`, `inventory_db` hoặc `payment_db`, script khởi tạo có thể chưa chạy vì volume đã tồn tại. Kiểm tra danh sách database trước (thay `workflow` nếu dùng tài khoản khác):

```powershell
docker compose exec postgres psql -U workflow -d postgres -c "\l"
```

Chỉ tạo database còn thiếu sau khi kiểm tra. Nếu dùng Linux và log báo `Permission denied` khi đọc `01-databases.sql`, chạy `chmod a+r infra/postgres/init-databases.sql` trên máy host. Nếu lần khởi tạo đã dừng giữa chừng, sửa quyền không tự chạy lại script trên volume cũ; cần kiểm tra và tạo các database còn thiếu.

### Health endpoint không trả `UP`

Kiểm tra container và log bằng các lệnh trên, sau đó xem terminal của service bị lỗi. `Connection refused` thường cho thấy service/hạ tầng chưa chạy hoặc sai cổng. Nếu Maven kết thúc bằng `BUILD FAILURE`, tìm `APPLICATION FAILED TO START` và `Caused by:` phía trên để xác định nguyên nhân; dòng `exit code: 1` chỉ là thông báo kết thúc.

## Continuous Integration (CI)

Dự án sử dụng GitHub Actions để tự động build và chạy kiểm thử Maven khi mở hoặc cập nhật Pull Request vào `dev` hoặc `main`.

**Các nhánh feature tạo PR vào `dev`. Không làm việc trực tiếp trên `main`.**

### Quy trình kiểm tra

Workflow được cấu hình tại `.github/workflows/ci.yml`:

1. Lấy mã nguồn của PR.
2. Thiết lập môi trường Ubuntu và JDK 17.
3. Khôi phục cache dependencies Maven nếu có.
4. Chạy lệnh tại thư mục gốc:

```bash
mvn -B clean verify
```

Maven build và chạy kiểm thử cho cả ba module:

- `order-service`
- `inventory-service`
- `payment-service`

Nếu bất kỳ module nào build hoặc kiểm thử thất bại, CI báo thất bại.

### Xem kết quả và xử lý lỗi

1. Mở PR trên GitHub.
2. Chọn tab **Checks**.
3. Mở job **Maven build and test**.
4. Xem log của bước **Build and test all modules**.

Có thể xem lịch sử chạy trong tab **Actions**, workflow **Maven CI**.

- **Check xanh:** các bước kiểm tra đã chạy thành công.
- **Check đỏ:** có bước thất bại; đọc log để xác định module, test hoặc cấu hình gây lỗi.

Khi CI thất bại:

1. Đọc thông báo lỗi đầu tiên có liên quan trong log.
2. Sửa trên nhánh feature của PR.
3. Chạy lại `mvn -B clean verify` trên máy.
4. Commit và push lên cùng nhánh; CI sẽ tự chạy lại.

Không bỏ qua test hoặc vô hiệu hóa kiểm tra chỉ để làm CI xanh.

### Phạm vi kiểm thử

CI này kiểm tra khả năng build và các bài kiểm thử Maven hiện có. Các smoke test của skeleton không yêu cầu PostgreSQL và RabbitMQ đang chạy.

**CI xanh chưa chứng minh các service kết nối được hạ tầng thực tế.** Kiểm thử tích hợp cần khởi động PostgreSQL, RabbitMQ và các service, sau đó xác minh kết nối và `/actuator/health` theo hướng dẫn chạy local.

Workflow không tự deploy ứng dụng.

### Điều kiện merge

PR cần được review và đáp ứng các quy tắc bảo vệ nhánh trước khi merge vào `dev`.

Sau khi CI hoạt động ổn định, quản trị viên cấu hình ruleset yêu cầu status check **Maven build and test** thành công trước khi merge. Việc thêm workflow không tự bật quy tắc này.

Kết quả CI hỗ trợ review, không thay thế việc kiểm tra mã nguồn và đối chiếu yêu cầu của issue.
