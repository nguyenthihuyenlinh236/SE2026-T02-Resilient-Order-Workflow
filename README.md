# APP-08 – Resilient Order Workflow

APP-08 mô phỏng xử lý đơn hàng phân tán bằng Java 17, Spring Boot, PostgreSQL và RabbitMQ. Order điều phối Saga qua HTTP, theo thứ tự Reserve (Inventory), Capture (Payment), Commit (Inventory), rồi xác nhận đơn. Saga lưu tiến độ để thử lại và đối soát theo bằng chứng. Idempotency bảo vệ thao tác gửi lại; khả năng bù trừ tự động phụ thuộc từng nhánh nghiệp vụ và cấu hình.

Order ghi sự kiện kết thúc cùng giao dịch vào Transactional Outbox. RabbitMQ chuyển sự kiện tới Notification; Inbox và Task lưu nhận sự kiện và tiến độ xử lý. Xem [kiến trúc](docs/architecture/README.md), [sơ đồ tuần tự](docs/architecture/11-sequence-diagrams.md) và [runbook vận hành](docs/operations/local-runbook.md).

Nhóm SE2026-T02 gồm Nguyễn Thị Huyền Linh, Lan Anh và Vũ Thị Hà. Xem [phân công và sản phẩm bàn giao](docs/tasks/README.md).

- **Khởi động và health check** · [Chạy hạ tầng và ứng dụng](#chạy-hạ-tầng-và-kiểm-tra-health).
- **Demo và phục hồi** · [Hướng dẫn chạy nghiệp vụ](docs/demo/unified-66.md).
- **Kết quả và tệp minh chứng** · [Evidence Index](docs/demo/evidence-index.md).

## Chạy thử nghiệp vụ và kết quả kiểm thử

**Môi trường demo.** Dùng Ubuntu WSL2/WSLg, Docker Desktop, JDK 17, Maven 3.9.x, Node.js 24+, npm, Python 3.12, Git, Chromium, openssl và certutil. Yêu cầu riêng cho demo chặt hơn [khởi động và kiểm tra health](#chạy-hạ-tầng-và-kiểm-tra-health).

**Phiên demo.** Ứng dụng Spring Boot chạy với PostgreSQL, HTTPS và Chromium thật trong môi trường cô lập. JUnit harness dựng môi trường, điều phối phiên và kiểm chứng kết quả nghiệp vụ. Xem [hướng dẫn chi tiết](docs/demo/unified-66.md).

<details>
<summary>Lấy bản bàn giao và chạy Fast Demo trong Bash WSL</summary>

Clone `main` với lịch sử đầy đủ để giữ các commit fixture. Nếu đã có checkout, mở Bash ở thư mục gốc của checkout sạch và bỏ qua hai dòng clone, cd. Bản release 26/12/2026 đã được merge. [PR #275](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/275)

```bash
git clone --branch main https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow.git
cd SE2026-T02-Resilient-Order-Workflow
```

Chạy khi còn kết nối mạng. Đối chiếu SHA và tree được in với revision do nhóm xác nhận cho lượt chạy rồi nhập cả hai. Khối lệnh dừng nếu bất kỳ điều kiện nào không đạt.

```bash
(
  set -euo pipefail
  git fetch origin
  test "$(git rev-parse --is-shallow-repository)" = false
  test -z "$(git status --porcelain)"
  git log -1 --format='%H %T'
  git merge-base --is-ancestor origin/dev HEAD
  git merge-base --is-ancestor 18c4e9ac HEAD
  git cat-file -e 'c9b90e73^{commit}'
  git diff --exit-code 18c4e9ac HEAD -- payment-service
  test "$(git rev-parse HEAD:payment-service)" = 2e176d74227c4d86097643a2eb357db673336728

  read -rp 'SHA đã đối chiếu: ' ROW_INTERACTIVE_COMMIT
  read -rp 'Tree đã đối chiếu: ' ROW_INTERACTIVE_TREE
  test "$ROW_INTERACTIVE_COMMIT" = "$(git rev-parse HEAD)"
  test "$ROW_INTERACTIVE_TREE" = "$(git rev-parse 'HEAD^{tree}')"
  export ROW_INTERACTIVE_COMMIT ROW_INTERACTIVE_TREE

  bash tests/demo/unified.sh prepare --fast &&
  bash tests/demo/unified.sh verify --fast &&
  bash tests/demo/unified.sh start --fast
)
```

Nếu ancestry không đạt, dừng và lấy checkout tích hợp tương thích do nhóm xác nhận. Giữ nguyên ref và verifier. Prepare/verify kiểm driver và manifest theo revision, artifact và mode; verify chưa bảo đảm đủ mọi dependency khi offline. Prepare lại nếu đổi HEAD hoặc mode.

Khi thấy LOGIN, dùng terminal riêng tư trong cùng checkout và cùng `XDG_STATE_HOME`:

```bash
bash tests/demo/unified.sh login
```

Đăng nhập một lần. Chọn STORE-001 / SKU-001, giá 100 VND, số dư đầu 1.000 VND, tồn kho 10. Đặt lần lượt **1 → 5 → 2**. Ở đơn thứ hai, sau khi mất HTTP 202, gửi lại cùng yêu cầu. Theo dõi số dư **900 → 400 → 200 VND**. Sau đó chạy sáu bài phục hồi, kết thúc phiên, xác minh cleanup và lưu ZIP/checksum ngoài repo. Chỉ reset sau khi kiểm tra cleanup.

Để dùng chế độ mặc định 20 giây, xác nhận phiên trước đã cleanup rồi bỏ `--fast` ở cả prepare, verify và start.

</details>

### Maven CI của bản release

**1.587 đạt, 22 bỏ qua, 0 thất bại, 0 lỗi** trong 1.609 test được báo cáo. Số liệu lấy từ log Maven của merge candidate #275, với source candidate `6e6ee8284822ba35ab59a87c584edf3870dd94e8`. CI kiểm build và test; demo nghiệp vụ có minh chứng runtime riêng. [Log Maven CI](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/actions/runs/51825985802/job/160223550458) · [PR #275](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/275)

<details>
<summary>Kết quả theo module</summary>

| Module | Tổng | Đạt | Bỏ qua | Thất bại |
|---|---:|---:|---:|---:|
| Order | 781 | 759 | 22 | 0 |
| Inventory | 344 | 344 | 0 | 0 |
| Payment | 413 | 413 | 0 | 0 |
| Notification | 71 | 71 | 0 | 0 |

</details>

### Kết quả demo có minh chứng

**OWNER_REPORTED:** 3/3 đơn checkout thành công. Đơn thứ hai mất HTTP 202 và gửi lại cùng yêu cầu, không lặp hiệu ứng trong ca kiểm tra. Tổng cộng 3 debit, 3 admission, 3 bản ghi Outbox, bán 8 sản phẩm, số dư cuối 200 VND. Sáu fixture phục hồi và cleanup đều PASS. Xem [PR #272](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/272), [Evidence Index](docs/demo/evidence-index.md) và [ZIP minh chứng](https://github.com/user-attachments/files/36841306/66-FAST-EVIDENCE.zip).

**Benchmark local:** dispatcher mặc định 20 giây, Fast opt-in 2 giây. Trung bình giảm từ **108,116 xuống 13,396 giây/đơn (87,61%)**, với ba đơn mỗi lượt đo. Baseline không chủ động tạo Lost HTTP 202; lượt Fast có replay đơn thứ hai. Số liệu thuộc harness tương tác, giữ nguyên production defaults và không xác lập SLA.

<details>
<summary>Phạm vi sáu bài phục hồi và định danh lượt chạy</summary>

Sáu fixture dùng dữ liệu độc lập với ba đơn checkout. HEAD đã chạy `94b00225a8f8982a951272c951b40faddd0a59d0`, run `run-566248f338b74b3083b1d71b59edd0bc`. Toàn phiên mất 943,8 giây, gồm khởi động, checkout, tương tác, recovery và cleanup.

| Bài | Phạm vi đã chạy |
|---|---|
| P0-02 Payment response loss | Mất phản hồi giao dịch với Gate fixture; kiểm replay không ghi nợ thêm. |
| P0-05 Expiry và compensation | Fixture expiry của Order và Inventory Undo chạy riêng. |
| P0-06 Refund | Payment tích hợp với revision Order đã ghim trong fixture. |
| P0-04 RabbitMQ outage | Dừng broker, khôi phục topology và phát lại đúng event. |
| P0-03 Order restart | Dừng sau COMMIT, khởi động lại và đối chiếu receipt cùng hiệu ứng. |
| HP2 Notification UNKNOWN → SENT | Backend thông báo nội bộ và receipt cùng event. |

</details>

## Thành phần

- `order-service` — cổng mặc định `8081`, database `order_db`.
- `inventory-service` — cổng mặc định `8082`, database `inventory_db`.
- `payment-service` — cổng mặc định `8083`, database `payment_db`.
- PostgreSQL — cổng `5432`; script `infra/postgres/init-databases.sql` tạo ba database.
- RabbitMQ — cổng AMQP `5672`, giao diện quản trị `15672`.
- `notification-service` — module xử lý thông báo với database `notification_db`.
- `frontend/` — giao diện đăng nhập, danh mục, giỏ hàng và checkout. Xem [hướng dẫn frontend](frontend/README.md).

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

Bản bàn giao ngày 26/12/2026 đã được merge vào `main`. `dev` là nhánh tích hợp. [Release PR #275](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/275). Demo cần lịch sử Git đầy đủ để truy cập các commit fixture đã ghim.

Nếu chưa có repository trên máy:

```powershell
git clone -c core.autocrlf=false --branch main https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow.git
cd SE2026-T02-Resilient-Order-Workflow
```

Nếu đã có repository, mở terminal tại thư mục đó:

```powershell
git status
git fetch origin
git switch main
git pull --ff-only origin main
```

Nếu có thay đổi chưa commit hoặc Git báo không thể chuyển/cập nhật nhánh, hãy lưu và xử lý các thay đổi trước; không dùng reset/clean để xóa chúng. Trong VS Code, chọn **File → Open Folder** để mở thư mục gốc có `pom.xml` và `docker-compose.yml`.

<a id="chạy-và-kiểm-tra"></a>

## Chạy hạ tầng và kiểm tra health

Các bước này kiểm tra khả năng khởi động và endpoint health. Kiểm chứng đặt hàng và phục hồi dùng quy trình demo riêng bên dưới.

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

Giữ ba terminal mở và đợi mỗi service báo `Started ...Application`. Mở terminal thứ tư để chạy các lệnh kiểm tra bên dưới. Có thể chạy frontend mock riêng theo [hướng dẫn frontend](frontend/README.md). Chế độ kết nối Order thật cần HTTPS và dữ liệu kiểm thử như hướng dẫn tại đó.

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

Script tạo ba database backend chỉ chạy khi PostgreSQL khởi tạo volume lần đầu. Với volume đã tồn tại, kiểm tra kết nối và database theo runbook trước khi thay đổi dữ liệu.

## Cấu hình

Compose đọc các biến trong `.env`. Khi chạy service bằng Maven, đặt biến kết nối trong môi trường của terminal nếu cần ghi đè giá trị mặc định. Danh sách biến và cổng nằm trong `.env.example`.

## Demo nghiệp vụ và phục hồi

Xem [các lệnh chuẩn bị, chạy và kiểm tra](#chạy-thử-nghiệp-vụ-và-kết-quả-kiểm-thử) ở đầu trang. [Hướng dẫn demo](docs/demo/unified-66.md) mô tả điều kiện chuẩn bị offline và [quy trình status, export, reset](docs/demo/unified-66.md#kiểm-tra-dừng-và-chạy-lại).

## Kiểm thử và tài liệu kỹ thuật

| Nội dung | Tài liệu |
|---|---|
| Yêu cầu | [Requirements](docs/requirements/README.md) |
| Kiến trúc và luồng | [Architecture](docs/architecture/README.md), [State Machine](docs/architecture/09-state-machine.md), [Saga](docs/architecture/10-saga-workflow-and-compensation.md), [Sequence](docs/architecture/11-sequence-diagrams.md) |
| Đặc tả triển khai | [API/Event Contract](docs/architecture/14-api-event-contract.md), [Cơ sở dữ liệu](docs/architecture/15-database-design.md), [RabbitMQ](docs/architecture/16-rabbitmq-design.md) |
| Kiểm thử | [Acceptance Criteria](docs/architecture/12-acceptance-criteria.md), [Resilience](tests/resilience/README.md) |
| Vận hành và demo | [Runbook](docs/operations/local-runbook.md), [Demo](docs/demo/unified-66.md), [Evidence Index](docs/demo/evidence-index.md) |
| Bàn giao | [Phân công và kết quả](docs/tasks/README.md) |

**Giới hạn nghiệm thu.** Quy trình khởi động thông thường kiểm tra hạ tầng và health; luồng demo dùng cấu hình cô lập bật riêng. Phiên bản này chưa có chế độ standalone all-in-one độc lập với JUnit. Các năng lực demo bật theo cấu hình opt-in; production và các cờ tương ứng giữ mặc định OFF.

RELEASE transport và continuation có mã và kiểm thử, phần nối vào runtime tự động chưa đầy đủ. UNDO_COMMIT chưa có bằng chứng tích hợp tự động; Refund được kiểm chứng trong fixture opt-in. Quan sát hiện có gồm mã tương quan, log và health, chưa có Prometheus hoặc distributed tracing xuyên service.

Maven CI kiểm tra build và các test theo cấu hình. [Ma trận nghiệm thu](tests/resilience/matrix.json) đánh giá kịch bản tổng hợp riêng, còn 46 AC và 16 MQ BLOCKED. Kết quả FAIL lịch sử được giữ nguyên. External HP2, alert và restore chưa được nghiệm thu. Canonical CANCEL trong Draft #267 nằm ngoài bản bàn giao.

## Xử lý lỗi thường gặp

### Không tìm thấy `mvn`, `java` hoặc `javac`

Cài JDK 17 và Maven 3.9+, cấu hình `JAVA_HOME` trỏ tới thư mục JDK và thêm thư mục `bin` của JDK/Maven vào `PATH`. Đóng rồi mở lại terminal/VS Code và chạy lại các lệnh kiểm tra công cụ.

### Docker chưa chạy hoặc container không healthy

Mở Docker Desktop, kiểm tra `docker info`, rồi xem trạng thái và log:

```powershell
docker compose ps -a
docker compose logs --tail 100 postgres notification-db-bootstrap rabbitmq rabbitmq-topology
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

Maven build và chạy kiểm thử cho bốn module backend:

- `order-service`
- `inventory-service`
- `payment-service`
- `notification-service`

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

Maven CI chạy build và test của reactor, gồm các ca tích hợp dùng Docker Testcontainers. [Backend Delivery CP1](infra/cd/README.md) kiểm thêm build image và HTTP health của Order, Inventory, Payment trong môi trường tạm. HP1, HP2 và recovery xuyên service cần bằng chứng runtime riêng.

### Điều kiện merge

PR cần được review và đáp ứng các quy tắc bảo vệ nhánh trước khi merge vào `dev`.

Ruleset của `main` yêu cầu status check **Maven build and test** thành công trước khi merge.

Kết quả CI hỗ trợ review, không thay thế việc kiểm tra mã nguồn và đối chiếu yêu cầu của issue.
