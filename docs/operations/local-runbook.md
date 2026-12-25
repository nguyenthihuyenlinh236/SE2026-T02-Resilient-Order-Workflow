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

Nếu rehearsal gồm giao diện, chuẩn bị **Node.js và source proxy frontend cùng revision** trước khi ngắt mạng. `frontend/dist/` chỉ có file trình duyệt. Từ thư mục `frontend`, chạy `npm run dev` với `FRONTEND_MODE=real`, `FRONTEND_ORIGIN=https://localhost:3443`, khóa/chứng chỉ frontend ở `FRONTEND_TLS_KEY`/`FRONTEND_TLS_CERT`, `ORDER_UPSTREAM=https://127.0.0.1:3444` và `ORDER_CA_FILE` trỏ tới CA thử nghiệm. Đối chiếu hostname trong chứng chỉ với URL cấu hình; nếu không khớp, dùng hostname hợp lệ thay vì tắt kiểm TLS. Xem [cấu hình proxy](../../frontend/README.md#chạy-với-order-thật). Dừng nếu thiếu source proxy hoặc TLS lỗi.

Ghi UTC lúc ngắt mạng **trước** khi chạy Compose từ trạng thái dừng. Sau Compose và ba JAR, khởi động proxy frontend từ source đã chuẩn bị, kiểm HTML ở HTTPS 3443 và đường proxy đến Order HTTPS 3444, rồi thử Auth/Catalog/Cart. Ghi từng lệnh, response, revision và thời gian. Kết thúc bằng dừng proxy/JAR, dọn đúng project thử và gỡ CA demo khỏi trust store nếu đã cài cho rehearsal; lưu kết quả cleanup. Xem [kết quả rehearsal offline](#kết-quả-kiểm-tra-runbook).

Ngày 18/12, Hà đã kiểm trên máy demo Windows 11/WSL2 với project riêng `app08demo66`, kit `29249311` và runbook tại `b48606b`. Hà báo đăng nhập, xem catalog và cập nhật giỏ thành công sau khi ngắt Internet lúc dịch vụ đang chạy. Khởi động từ trạng thái dừng khi đã ngắt Internet vẫn cần log riêng. [Log máy demo #66](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7818248619)

### Checklist preflight trên máy demo

Thực hiện checklist này trên một project Compose cô lập sau khi Hà chốt candidate và cung cấp artifact. Mỗi dòng phải có
revision, thời gian UTC, lệnh đã chạy, expected, actual và đường dẫn log đã lọc. Không ghi credential, private key,
session hoặc log daemon thô vào repository. Cột trạng thái bên dưới ghi **kit cũ `29249311`** theo log máy demo #66; candidate `10cc682` được báo riêng ở phần Kết quả kiểm tra runbook.

| Hạng mục | Cách kiểm | Điều kiện đạt | Trạng thái hiện tại |
|---|---|---|---|
| Platform và artifact | Đối chiếu Linux amd64, candidate SHA, manifest, `SHA256SUMS` và 15 checksum của kit | SHA, kích thước và revision khớp artifact đã chốt | PASS trên kit 16902528409, 15/15 checksum, frontend dist 8/8 |
| Preload image | Đối chiếu `images.json`, reference, platform và digest bằng `docker image inspect`; dùng `--pull never` | Tất cả image được nạp sẵn đúng digest, không cần registry | PASS đối chiếu digest/platform 3/3; cold start offline chưa chạy đủ chuỗi |
| TLS/CA | Kiểm tra endpoint loopback, hostname trong certificate và trust store bằng CA được cấp | Handshake thành công với CA/hostname đúng; không dùng `-k` hoặc bỏ kiểm tra hostname | PASS TLS 1.3 cho Order 3444 và frontend 3443 trên máy demo |
| Config và credential | Dùng credential thử mới qua env/file ngoài repo cho Compose và từng JAR. `docker compose config --quiet` chỉ kiểm cú pháp. Xác minh override hiệu lực qua log/cấu hình đã lọc | Không còn fallback hoặc placeholder ngoài phạm vi fixture, project trỏ đúng DB/port cô lập, không lộ giá trị | NOT_VERIFIED cho override Inventory/Payment; Hà đã đối chiếu PostgreSQL và publisher của Order |
| Seed | Nạp seed thử vào DB riêng, ghi version và số dòng kiểm tra qua công cụ được cấp | Seed đúng revision, không sửa thủ công ledger, journal, stock hoặc state nghiệp vụ | PASS profile demo: STORE-001 có 3 sản phẩm (2 active), 1 CUSTOMER active, 0 đơn |
| Health và migration | Chạy Compose hạ tầng với `--pull never --no-build`, rồi khởi động ba JAR đã kiểm bằng external config. Kiểm `docker compose ps` và `/actuator/health` trên cổng cấu hình (máy demo: Order HTTPS 3444, Inventory 8082, Payment 8083) | Ba backend trả HTTP 200/UP và Flyway không báo lỗi checksum | PASS 30 migration (13/9/8), bốn container healthy, ba backend và frontend đạt 4/4 |
| Offline rehearsal | Tắt network sau preload, chạy đúng kịch bản đã chốt, lưu log và trạng thái cuối | Không có bước tải image/dependency; kết quả kịch bản khớp expected | Hà đã chạy Auth/Catalog/Cart sau khi ngắt mạng; cold start, cleanup và gỡ CA còn NOT_VERIFIED |

Health theo profile: HTTP 8081–8083 cho cấu hình local mặc định; profile demo của máy Hà dùng Order HTTPS 3444, Inventory 8082, Payment 8083 và frontend HTTPS 3443. Kiểm CA và hostname trước request; ba backend phải trả HTTP 200 với `status=UP`. Frontend cần trả HTML và proxy Auth/Catalog tới Order, không suy ra proxy khỏe chỉ từ HTML. Trên máy demo, đối chiếu từng JAR đã nhận external override của DB/TLS bằng cấu hình hiệu lực hoặc log đã lọc, chỉ ghi tên biến và endpoint, không in giá trị bí mật. Inventory/Payment dùng HTTP, đặt `MANAGEMENT_HEALTH_RABBIT_ENABLED=false` trong từng JVM và kiểm không có kết nối MQ/fallback; chỉ Order dùng publisher credential ngoài repo. Linh đã duyệt `RABBITMQ_QUEUE_MAX_LENGTH_BYTES=1048576` **riêng project rehearsal cô lập**, không phải ngưỡng baseline. Profile `demo` cùng seed được duyệt phải tạo CUSTOMER và Catalog; profile mặc định có thể health UP khi users/catalog rỗng. Xem [quyết định cấu hình #66](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7833143657) và [Order demo](../../order-service/README.md).

Nếu một mục thiếu artifact, digest, CA, seed, credential thử hoặc health thì dừng tại mục đó và ghi `BLOCKED` hoặc
`NOT_RUN` cùng nguyên nhân. Không suy ra runtime readiness từ checksum kit, CI xanh hoặc file inventory. Sau rehearsal,
chỉ dọn container, network và volume thuộc project cô lập đã tạo, rồi ghi kết quả cleanup.

## Quan sát và xử lý

| Tình huống | Kiểm tra và điểm dừng |
|---|---|
| Service không lên hoặc migration lỗi | Kiểm `docker compose ps -a`, health và lỗi Flyway đầu tiên. Đối chiếu revision, DB/role và migration history theo quyền đọc. Dừng khi checksum lệch hoặc kết nối nhầm DB. Chuyển owner xử lý. |
| Mất phản hồi sau Commit/Capture | Đối chiếu correlation ID, command ID, intent ID, key và journal/proof qua giao diện đã xác thực hoặc test fixture. Kết quả chưa rõ cần giữ nguyên identity để đối soát. Dừng nếu evidence lệch hoặc thiếu. |
| Outbox tồn đọng | Khi publisher đã được bật trong môi trường được duyệt, source đăng ký `order.outbox.pending`, `order.outbox.oldest.seconds`, `order.outbox.publish.attempts` (tag `outcome`), cùng counter `order.outbox.publish.stale` và `order.outbox.publish.retry`. Dùng collector đã cấu hình hoặc log đã lọc; health riêng không xác minh đã publish. |

### Phân biệt môi trường và kiểm tra kết nối

Baseline cho các lệnh dưới đây là `dev` tại `399d8e5`. JDK 17, Maven 3.9+ và Docker chạy được Linux containers là đủ cho các ca Maven ở phần diễn tập. Fixture HTTPS bằng Python bên dưới cần thêm Python 3, `psql`, OpenSSL, `keytool` từ JDK và PostgreSQL thử riêng. Trên máy offline, chuẩn bị image, dependencies và JAR đúng revision theo [hướng dẫn kit](../../infra/cd/offline/README.md).

Chạy PowerShell từ thư mục gốc. Sau khi cấu hình môi trường ngoài repo theo README, kiểm tra trước khi cho client kết nối:

```powershell
git rev-parse HEAD
docker compose config --quiet
docker compose ps -a
```

`config --quiet` phải thoát 0. Trong `ps -a`, kiểm từng service bootstrap và topology bên cạnh hai service DB/broker. Khi PostgreSQL unavailable, kiểm project, cổng, DB đích, role và lỗi Flyway đầu tiên. Dùng `docker compose exec -T postgres pg_isready` để kiểm server nhận kết nối. Readiness của role ứng dụng còn cần Flyway thành công và health của chính service. Nếu nhầm volume, sai checksum hoặc credential chưa khớp, dừng trước khi retry.

Với ba JAR đã build của cùng revision, mỗi terminal giữ đúng external config của một service. Có thể lấy đường dẫn JAR như sau (ví dụ Payment):

```powershell
$paymentJar = @(Get-ChildItem payment-service/target -Filter '*-SNAPSHOT.jar' -File)
if ($paymentJar.Count -ne 1) { throw 'Cần đúng một Payment JAR tại revision đang kiểm' }
java -jar $paymentJar[0].FullName
```

Cho phép Flyway của từng service hoàn tất. Dùng scheme, hostname và port thực tế của profile. Với TLS, CA phải thuộc fixture/candidate đã cấp, hostname phải khớp SAN. Ví dụ health Payment trong profile HTTPS, sau khi đặt `$paymentOrigin` và `$caFile` trỏ đến môi trường thử:

```powershell
curl.exe --fail --silent --show-error --noproxy "*" --cacert "$caFile" "$paymentOrigin/actuator/health"
```

Kỳ vọng HTTP 200 và `status=UP`. Lỗi trust/hostname cần sửa CA, tên máy hoặc cấu hình chứng chỉ trước khi gửi request nghiệp vụ. Dừng JAR bằng Ctrl+C ở từng terminal, rồi `docker compose stop` trong đúng project. Khởi động lại với cùng cấu hình, revision và volume. Giữ nguyên hai cờ `fixture-enqueue-enabled` và `fixture-sender-enabled` mặc định tắt trong namespace `inventory.evidence-delivery` và `payment.evidence-delivery`. Chỉ fixture được duyệt tự cấu hình cờ.

### Quyết định khi có sự cố

Nếu PostgreSQL báo `SQLSTATE 22023` với timezone `Asia/Saigon`, ghi lại revision, lệnh và thông báo đã lọc. Chạy JAR thử với JVM timezone UTC (`-Duser.timezone=UTC`) và kiểm lại cấu hình timestamp theo profile. Chạy validator unit test liên quan trên WSL nếu Windows trả `WinError 1314`; nếu môi trường này chưa chạy được thì ghi `NOT_VERIFIED`. Không sửa dữ liệu hay migration để né lỗi timezone.

| Dấu hiệu | Đọc gì và kỳ vọng gì | Xử lý hoặc chuyển người phụ trách |
|---|---|---|
| Timeout, mất phản hồi hoặc lookup 404 sau dispatch | Ghép Order intent với journal của service đích theo operation, key, commandId và intentId. Đọc snapshot theo ID/key. Một lần Gate ACCEPTED xác minh quyền của invocation, chưa xác minh transaction đã commit. Timeout/404 không chứng minh no-effect. | Giữ nguyên identity và Reservation khi Capture còn UNKNOWN/IN_PROGRESS. Không mở Attempt, Refund, Release hoặc Cancel khi chưa có kết quả cuối và authority tương ứng. UNKNOWN chặn TTL claim; IN_PROGRESS có thể claim hợp lệ nhưng chặn bù trừ/chốt terminal. Linh đối chiếu evidence, lease, generation, TTL và lịch query bền. Dừng thao tác thủ công nếu evidence thiếu hoặc mâu thuẫn. |
| Capture FAILED hoặc đề nghị Refund | Kiểm kết quả cuối, reason, retryable và debitEvidence. Chỉ FAILED/NO_DEBIT retryable mới là ứng viên cho Attempt mới sau đầy đủ guard Order. Refund cần khớp successful debit, Order, owner, amount và currency. | Lan Anh kiểm ledger và query domain. Refund FAILED cuối cần manual intervention có audit. Giữ key và bản ghi gốc. Ở baseline này test dùng grant fixture. Refund Gate/Payment Closure và kích hoạt xuyên service còn chờ GO. |
| Reserve/Commit trùng, đến muộn hoặc yêu cầu bù | So snapshot gốc với key/hash/identity. Reserve/Commit có forward Gate. Stock sau Commit phải giữ nguyên available. COMMITTED cần Undo đúng Commit và branch khi có authority. | Giữ dữ liệu khi gặp conflict, stale generation hoặc GATE_DENIED. Lan Anh đối chiếu journal, Linh xác minh branch. Dừng Release/Cancel/Undo mới khi thiếu compensation authority. 404 không đủ để lập tombstone NO_EFFECT. |
| Worker dừng hoặc mất lease | Ghi thời điểm DB, intent, generation, trạng thái UNKNOWN và lịch retry/query đã lưu. Worker kế tiếp cần claim hợp lệ. | Dùng fixture takeover bên dưới để kiểm trên DB thử. Nếu lịch bị reset, evidence muộn lệch identity hoặc worker cũ còn ghi effect, dừng dispatch và chuyển Linh. |
| Broker unavailable hoặc duplicate/out-of-order event | Kiểm broker và topology healthy. Theo dõi backlog Outbox, tuổi bản ghi pending, số lần retry. Đối chiếu eventId, Order terminal và bản ghi Inbox/Task trước khi quyết định replay. | Dừng replay thủ công khi broker/topology chưa healthy hoặc chưa đối chiếu xong Outbox với Inbox/Task. Giữ pending cho cơ chế retry, giữ nguyên eventId; payload conflict tiếp tục ở quarantine. Hà kiểm queue/dedupe, Linh kiểm Outbox. Notification lỗi không hoàn tác giao dịch Order. |
| Cần backup/restore | Chốt candidate, bản backup được duyệt, thời điểm DB và broker, danh sách volume, version Flyway. Đối chiếu ledger, journal, guard, Outbox, Inbox, Task và bản ghi đang hold sau restore. | Hà và từng DB owner diễn tập trên bản sao cô lập, giữ ingress/worker tắt đến khi đối soát xong. Dừng nếu thiếu snapshot đồng bộ hoặc mất dữ liệu dedupe. Quyền restore, thời gian retention, RPO/RTO cần xác nhận riêng theo [policy](../quality/issue-67/retention-policy.md). |

**Tra cứu khi mất phản hồi.** Qua client Order được ủy quyền, dùng `GET /internal/v1/inventory/operations/by-idempotency-key/{key}` cho journal Inventory hoặc `GET /internal/v1/payments/by-idempotency-key/{key}` cho Capture có định danh tương ứng. Mã hóa key đúng một lần trong path, gửi correlation của lượt tra cứu và dùng TLS đã xác minh. Đối chiếu identity với snapshot gốc. Nếu bị 401/403, dừng và kiểm service identity cùng owner. Với 503, giữ lịch đối soát hiện có. Đọc [API14](../architecture/14-api-event-contract.md) §§5–6, 13 và [recovery](../architecture/17-saga-persistence-and-recovery.md) trước khi phân loại kết quả.

**Đọc DB khi cần khoanh vùng.** Chỉ DB owner dùng role đọc trên đúng DB được bàn giao. Trên `payment_db`, nhóm số lượng theo trạng thái để tìm hồ sơ cần đối soát. Đối chiếu kết quả với cùng revision và thời điểm ghi nhận của Order. Số lượng UNKNOWN riêng lẻ không chứng minh double debit hoặc cấp quyền bù trừ.

```sql
BEGIN READ ONLY;
SELECT status, count(*) FROM payment_attempts GROUP BY status ORDER BY status;
SELECT status, manual_intervention, count(*) FROM refund_obligations
GROUP BY status, manual_intervention ORDER BY status, manual_intervention;
ROLLBACK;
```

### Ba ca diễn tập component

Chạy tại gốc repo với Docker hoạt động và Maven cache đã có dependencies cho `-o`. Các lớp sau tự tạo tài nguyên thử. Ca broker chủ động ngắt rồi khởi động lại RabbitMQ **của Testcontainers**. Không tiêm lỗi trên Compose của nhóm.

```powershell
mvn -o -B -pl order-service,payment-service -am "-Dtest=RecoveryCoordinatorIntegrationTests#successorRecoversInFlightAsUnknownWithoutRewritingCountersOrIdentity,RabbitOutboxIntegrationTests#brokerOutageAndRestartRecoverSameEvent,PaymentCaptureIntegrationTests#finalFailedRefundIsReadOnlyAndCannotPostCreditOnReplay" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

| Ca | Expected trong Surefire |
|---|---|
| Order takeover khi command đang bay | Worker kế tiếp giữ identity và counters, phục hồi trạng thái UNKNOWN. |
| Outbox khi broker ngắt kết nối | Outbox giữ pending qua lỗi kết nối, phục hồi cùng event sau khi broker trở lại. |
| Refund đã có FAILED cuối được xác minh | Query theo ID và key trả cùng snapshot, refundedAt null. Replay giữ nguyên bản ghi manual và ledger chỉ có debit ban đầu. Fixture seed kết quả cuối. |

Đếm đủ ba method đã chạy trong `order-service/target/surefire-reports` và `payment-service/target/surefire-reports`. Trong báo cáo ghi riêng failures/errors/skips, revision, UTC, module, expected/actual và liên kết log đã lọc.

Để kiểm mất phản hồi thật sau Reserve đã commit, dùng [fixture Reserve restart](../../inventory-service/src/test/reserve_http_response_loss.py) đã merge. Trên PostgreSQL riêng cho test, role cần tạo và dọn hai database tạm. Cung cấp credential qua môi trường riêng của tiến trình. Sau khi khai báo `$pgPort`, `$pgUser`, `$psqlExe`, `$opensslExe`:

```powershell
mvn -o -B -pl order-service,inventory-service -am -DskipTests package
python -B -u inventory-service/src/test/reserve_http_response_loss.py --restart-inventory --pg-port $pgPort --pg-user $pgUser --psql "$psqlExe" --openssl "$opensslExe"
```

Kỳ vọng JVM mới healthy, query và replay cùng key trả snapshot ban đầu, giữ hàng một lần và Gate chỉ ACCEPTED một lần. Kiểm tiến trình fixture đã dừng và hai DB tạm đã dọn. [Bằng chứng Reserve restart](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/158).

### Bàn giao evidence và điều kiện dừng

Lưu revision/artifact digest, config profile đã lọc, UTC, operation, correlationId, commandId/intentId hoặc eventId, expected/actual, số lần retry và kết quả cleanup. Đối với UNKNOWN, Outbox, lease và Task, ghi tuổi theo timestamp DB và số bản ghi theo trạng thái tại thời điểm đo, nêu rõ nguồn, đơn vị và owner. Ngưỡng alert, uptime và MTTR giữ TBD cho đến khi có quyết định và log thực đo. Chỉ xuất ID thử cần cho đối soát. Loại Authorization, cookie, claimToken, mật khẩu, khóa TLS và payload cá nhân trước khi chia sẻ.

Lan Anh bàn giao evidence component, Linh đối chiếu [registry O08](../../tests/resilience/evidence-registry.json), Hà ghi kết quả rehearsal từ máy demo. Kit revision `29249311` đã [PASS checksum 15/15](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/52#issuecomment-7797546185). Xem checklist trên cho số đo máy demo. Cảnh báo thực tế, restore và nghiệm thu xuyên service cần log của đúng candidate. Để truy vết component trên dev, xem Capture domain [#92](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/92) (`d37886a`), Refund domain [#117](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/117) (`1ac4d35`), Inventory Commit/Undo [#78](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/78) (`a5bf983`), ledger [#84](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/84) (`373dfb0`), Capture conflict [#161](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/161) (`3023d8d`) và Inventory restart trước commit [#168](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/168) (`567569e`). Các SHA này là merge commit; đối chiếu ancestry với revision kit trước khi dùng fixture.

## Provenance của các checkpoint đã tích hợp

Đối chiếu trên dev `8e7e065d24387be5cd920a544a59789ce45d7bea`.
Các kết quả dưới đây thuộc revision và phạm vi riêng của từng checkpoint,
không thay thế evidence rehearsal lịch sử hoặc nghiệm thu xuyên service.

| Checkpoint | Evidence và phạm vi |
|---|---|
| CP1 validator [#200](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/200) | Merge `393fa9b`. Validator kiểm resolved path, hash thực tế, thứ tự POSIX và repository/digest. Backend Delivery attempt 2 SUCCESS, health 3/3 UP, cleanup thành công. Attempt 1 FAIL, nguyên nhân UNKNOWN. Không publish/deploy. |
| Inventory RELEASE [#255](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/255) | Merge `4f230dd`, focused correction HEAD `15340c5`. OWNER_REPORTED 14/14 PASS và PG16/HTTPS PASS cho negative input, historical replay và flag OFF. Seeded compensation authority và direct B1 admission; chưa nghiệm thu autonomous caller. |
| Payment Closure delivery [#256](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/256) | Merge `8e7e065d`, final HEAD `b1ee26d3`, independent SOURCE PASS, hai required CI SUCCESS. OWNER_REPORTED focused rollback/fencing 8/8, sender regression 35/35, PG16/HTTPS lost receipt, restart/takeover và V009 -> V012 writer cutover PASS. Không cộng các checkpoint thành một final suite. |

Nguồn review:
[#200 CP1](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/200#issuecomment-7868822345),
[#255 final correction](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/255#issuecomment-7955290179),
[#256 final merge gate](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/256#issuecomment-7962649334).

### Evidence resilience bổ sung ngày 24/12/2026

Đối chiếu trên dev `7a776286192f34c9b2f42b0aee10e23067d9c51f`.
Giữ riêng revision đã chạy, revision tích hợp và phạm vi nghiệm thu.
Các kết quả runtime dưới đây là OWNER_REPORTED, không chạy lại trong
checkpoint tài liệu #52.

| Checkpoint | Evidence và giới hạn |
|---|---|
| Inventory RELEASE replay [#262](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/262) | Tested SHA `93f8422a`, final HEAD `89bf99ba`. PG16/HTTPS replay 10/10 PASS; journal/proof 1/1, không thêm Gate request/decision, snapshot không đổi. Seeded compensation authority; chưa nghiệm thu autonomous expiry. |
| Payment Refund B2 [#264](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/264) | Payment HEAD `a562991c`, HTTPS SUCCEEDED/FAILED 2/2 PASS. Ca S ghép Order `a9ca18de`: một DEBIT 100, một CREDIT 100, balance về 500 VND, Order/Outbox bất biến. Snapshot EXPIRED dựng trong DB test; tick do probe điều khiển. Không suy ra aggregate AC07. |
| Payment Closure lost reply [#265](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/265) | Reported runtime SHA `3e755dda`, final HEAD `2a528dce`. Fixture `payment_closure_lost_reply_https.py`: POST thật, xác nhận commit qua kết nối PG độc lập trước khi đóng socket, dừng JVM và GET/replay trên JVM mới. Seeded authority, không thêm Gate/debit; ATT2 và autonomous dispatch chưa nghiệm thu. |
| Inventory Undo [#244](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/244) | Reported test SHA `2c251474`, final HEAD `c3a5a6b3`. Component PG: focused 1/1, combined 3/3 PASS. Mất phản hồi mô phỏng, fresh service/repository instances; không chứng minh real HTTP disconnect hoặc JVM restart. Live Undo authority HOLD. |

Chỉ tái sử dụng fixture khi đã đối chiếu source delta, dependency,
profile và authority với candidate cần chạy. Không seed kết quả cuối
để thay cho autonomous workflow, không sửa ledger/journal/proof thủ công.

### Hướng dẫn đối soát bổ sung

- **Offline validator:** dùng hướng dẫn hiện hành tại
  [offline kit README](../../infra/cd/offline/README.md).
  Không thay checksum hoặc manifest của kit lịch sử.
- **RELEASE:** Gate ACCEPTED không chứng minh transaction đã commit.
  Khi mất phản hồi, giữ identity gốc và đối chiếu journal/proof.
  Không mở CANCEL hoặc bù trừ khác khi thiếu authority.
- **Payment Closure:** khi mất receipt, giữ nguyên evidence identity và
  đối soát exact historical proof. Worker cũ không được hoàn tất delivery
  sau khi mất lease. Không sửa queue, proof hoặc ledger bằng SQL thủ công.
- **V009 -> V012:** chỉ thực hiện cutover trong môi trường được duyệt.
  Dừng toàn bộ writer cũ trước migration, kiểm database identity và
  historical effect/proof/delivery snapshot. Dừng nếu snapshot lệch hoặc
  còn writer cũ. Xem quy trình và evidence tại #256.

Các checkpoint mới không thay đổi kết quả rehearsal `10cc682`.
Không suy ra final RC, HP1/HP2 hoặc aggregate AC PASS từ evidence component.
Refund B2 có scoped evidence tại #264; aggregate Refund runtime chưa nghiệm thu. QUERY B HOLD, CP4-B FROZEN.
Giữ production/default OFF theo phạm vi đã duyệt.
Alert thực tế và restore vẫn NOT_RUN; #69 publish/rollback runtime
chưa verified.

### Đo recovery theo AC11.6

Áp dụng [CR-AC11.6/NFR-04](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/67#issuecomment-7957094755)
và policy đã tích hợp tại [#263](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/263).
Xem thêm [hướng dẫn resilience](../../tests/resilience/README.md).

| Trường hợp | Mốc bắt đầu | Điều kiện đo |
|---|---|---|
| Công việc đủ điều kiện, không bị live lease chặn | Restart | Durable committed action trong 30 giây |
| Crash giữ claim, lease chưa hết hạn | max(restart, persisted lease expiry) | Durable committed action trong 30 giây |
| Demo takeover | Restart | Mục tiêu takeover trong 45 giây |

Ghi riêng thời điểm restart, persisted lease expiry và thời điểm
durable action đã commit; báo thời gian restart-to-action,
thời gian chờ lease và expiry-to-action nếu áp dụng.
Không đặt lại mốc tại readiness. Claim hoặc log đơn lẻ chưa đủ.

Đối chiếu cùng intent/event, generation, identity và trạng thái
bền vững qua nguồn đọc được cấp quyền. Dừng nếu thiếu authority,
clock provenance hoặc bằng chứng commit.

Policy đã tích hợp; runtime AC11.6 trên candidate tích hợp
chưa được nghiệm thu tại checkpoint tài liệu này.
Không thay ngưỡng alert, uptime, MTTR hoặc production SLA.

## Kết quả kiểm tra runbook

### Rehearsal offline ngày 19/12/2026 (UTC+7)

**Candidate rehearsal-only** là `local-build:10cc6822b641bd88225e0ab87ad75cb9a85e3e01`, được Linh duyệt riêng cho `app08rehearsal66`. Hà báo build backend **844 PASS / 6 skipped**, frontend **22/22 REPORTED**, checksum nội bộ **15/15** và image digest/platform **3/3**. [Bàn giao của Hà](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7833087626) · [Quyết định của Linh](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7833143657).

**OWNER_REPORTED PASS** trên Windows, frontend REAL và artifact dựng sẵn. Hà đã chạy lại từ trạng thái dừng với volume có sẵn. Xem [báo cáo theo từng mốc](https://github.com/user-attachments/files/36580378/APP08-rehearsal-66.md), [đối soát của Hà](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7862882843) và [phạm vi Linh duyệt](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/52#issuecomment-7862333295). Báo cáo tổng hợp từ PowerShell và xác nhận thủ công, không đính kèm 56 tệp gốc. Chưa xác minh độc lập trên máy demo. Kết quả kit cũ `29249311` được ghi riêng trong checklist.

| Mốc | Kết quả Hà ghi nhận |
|---|---|
| Chuẩn bị | Migration Order 13/13, Inventory 10/10, Payment 9/9. Seed 3 sản phẩm (2 active), 1 demo user, 0 đơn. OpenSSL xác minh chứng chỉ frontend và Order. Curl dùng `--ssl-revoke-best-effort` vì Schannel không kiểm tra được thu hồi. |
| Trước khi bật lại | Dừng 4 ứng dụng và 4 container, giải phóng 7 cổng. Hai container phụ thoát 137, `OOMKilled=false`, chưa rõ nguyên nhân. Lúc 00:35:17 và khi kiểm cuối phiên, Wi-Fi ngắt, không có default route Connected/Unknown. Chỉ có mẫu tại các mốc kiểm tra. |
| 00:35:18–00:35:53 | Compose `up -d --wait --pull never --no-build` exit 0, 4/4 container healthy. Ba JAR và frontend mở đủ cổng sau **35,29 giây** từ lúc chạy Compose. Số đo chỉ phản ánh thời gian mở cổng. |
| 00:35:54 và sau demo (00:43) | HTTP 200 tại cả 4 endpoint, ba backend `UP`. Người chạy xác nhận thủ công Login, Catalog, Cart và Logout lúc 00:49:56. |
| Cleanup | Theo console của lượt `app08rehearsal66`, đã dừng 4 ứng dụng, Compose down exit 0, xóa 4 container và mạng, giải phóng 7 cổng. Người chạy giữ lại image và volume của lượt rehearsal, chưa kiểm kê lại từng volume. Đã gỡ CA demo khỏi `CurrentUser/Root` lúc 00:53. |

- **NOT_VERIFIED** — cài mới trên máy trống, checksum ngay lúc cold-start, override từng JVM, DB role/MQ sau restart, kiểm kê volume sau cleanup và SHA phát hành cuối.
- **Runtime queue capacity · NOT_VERIFIED.** Preflight ban đầu ghi `EMPTY` cho `RABBITMQ_QUEUE_MAX_LENGTH_BYTES`. Giá trị `RABBITMQ_QUEUE_MAX_LENGTH_BYTES=1048576` chỉ được duyệt cho isolated rehearsal. Chưa có bằng chứng runtime độc lập xác nhận dung lượng queue thực tế.
- **NOT_RUN** — Checkout, Payment, Order Status, Wait, Retry, Expiry, UNKNOWN, session expiry, owner verification, HP2, alert thực tế và restore. Lượt này chưa đủ nghiệm thu toàn bộ #52.

### Rehearsal tích hợp HP1 -> HP2 ngày 24/12/2026 (UTC+7)

Nguồn: [#269](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/269).
Tested SHA `5a57c7b7210e478776946fdd129d8196802b9f22`,
merge dev `7a776286192f34c9b2f42b0aee10e23067d9c51f`.
Maven CI 51402448187 SUCCESS.

Hà báo OWNER_REPORTED PASS 2/2 trên laptop demo, WSL2/WSLg,
Docker Desktop 29.9.3, Chrome for Testing 161.0.8219.4.
Profile `--with-hp2`, internal-only, fixed quantity 2.

| Observation | Run 1 | Run 2 |
|---|---|---|
| Start -> LOGIN | 28.1s | 27.2s |
| Create -> DB CONFIRMED | 108.86s | 106.43s |
| Create -> UI CONFIRMED | 109.48s | 107.46s |
| Total duration | 261.7s | 261.6s |
| RESERVE/CAPTURE/COMMIT | PASS | PASS |
| Debit/Commit/Outbox | 1/1/1 | 1/1/1 |
| Balance | 300 VND | 300 VND |
| Stock on-hand/reserved/sold | 10/0/2 | 10/0/2 |
| Replay/restart invariants | PASS | PASS |
| Publisher confirm | PASS | PASS |
| Intake commit before internal ACK | PASS | PASS |
| Notification UNKNOWN -> SENT | PASS | PASS |
| Receipt và cleanup | PASS | PASS |
| Archive checksum | 9/9 | 9/9 |

Hai lượt dùng Order/event riêng biệt; HP2 dùng đúng Order/event
của HP1 trong từng lượt. Run identity và log fingerprints xem #269.
Raw archive và network isolation chưa được xác minh độc lập.

Kết quả này không thay evidence lịch sử `10cc682` hoặc `29249311`.
Không dùng thời gian LOGIN/CONFIRMED làm số đo recovery AC11.6.
D01 multi-order #268 vẫn chờ integrated acceptance.
External ACK/admission, T03/T17 và QUERY B giữ HOLD;
CP4-B FROZEN, production/default OFF.
Không kết luận HP1/HP2 aggregate, final RC hoặc alert/restore PASS.

### Kiểm tra riêng trên máy phát triển

Trên Windows với source `399d8e5`, lệnh Maven ở mục ba ca diễn tập chạy PASS 3/3 (Order 2, Payment 1), không failure/error/skip. Khi Docker Desktop tắt, Testcontainers dừng ở khởi tạo. Sau khi Docker Linux Engine sẵn sàng, cả ba method chạy thành công. Compose config với giá trị thử riêng và các liên kết nội bộ đã được kiểm. Kết quả này thuộc component trên máy phát triển. Log máy demo do Hà cung cấp tại #66 được đối chiếu riêng trong checklist preflight.

Ngày 14/12/2026, kiểm hạ tầng từ source commit `da257d9` trên Windows với Docker Engine 29.9.2 và Compose v5.6.1. Sau khi xuất source giữ LF, `docker compose up -d --wait` báo cả bốn container healthy. Truy vấn `pg_database` trả `order_db`, `inventory_db`, `payment_db` và `notification_db`. Project kiểm thử dùng cổng và credentials riêng, rồi chạy `docker compose down`. Kiểm frontend bằng `npm --prefix frontend run lint` và `npm --prefix frontend run build`, cả hai đạt trên Node 24.16.0.

Ở revision `e790c82`, build ba JAR bằng `mvn -o -B -pl order-service,inventory-service,payment-service -am -DskipTests package` rồi chạy với `java -jar` và Compose cô lập. Log Flyway ghi Order V013, Inventory V009 và Payment V008. Cả ba endpoint `/actuator/health` trên các cổng thử 28081–28083 trả HTTP 200 và `UP` khi kiểm trực tiếp qua loopback bằng `curl.exe --noproxy "*"`. Đã dừng ba tiến trình và hạ project thử sau khi kiểm.

### Checkpoint checkout nhiều đơn và Fast Demo ngày 25/12/2026

Theo [#268](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/268), D01 đã tích hợp cơ chế admission giới hạn cho dữ liệu demo. Dòng chờ tích hợp ở checkpoint 24/12 phản ánh thời điểm của #269. Các lần chạy [#271](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/271) và [#272](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/272) bổ sung kết quả tích hợp D01 trong phạm vi demo cô lập. Các giới hạn nghiệp vụ của Payment và trạng thái nghiệm thu chung tiếp tục áp dụng.

Trong run Fast Demo, khách hàng đăng nhập Chromium một lần, xem số dư Payment và tạo ba đơn khác nhau với số lượng 1, 5 và 2. Ở đơn thứ hai, harness ngắt phản hồi Create HTTP 202. Thao tác gửi lại cùng yêu cầu giữ định danh đơn và correlation, không tăng debit, admission hoặc Outbox ngoài kết quả dự kiến. Số dư cuối 200 VND, sold 8, mỗi bộ đếm debit/admission/Outbox bằng 3. Các kết quả runtime là OWNER_REPORTED. Xem [dữ liệu từng đơn và replay](../demo/evidence-index.md#checkout-và-replay).

Sau checkout, chuyển sang chế độ kiểm thử phục hồi. Sáu bài dùng fixture riêng với bằng chứng theo run, tách khỏi ba đơn vừa đặt.

| Bài | Thao tác và kết quả quan sát theo báo cáo | Phạm vi |
|---|---|---|
| P0-02 Payment | Làm mất phản hồi giao dịch, replay và đối chiếu ledger không ghi nợ thêm; có ca thiếu số dư. | Gate giả lập trong fixture. |
| P0-05 Expiry | Chạy fixture expiry của Order và Inventory Undo riêng, đối chiếu kết quả bù trừ. | Không chờ TTL hay thực hiện Undo trực tiếp trên đơn checkout. |
| P0-06 Refund | Dùng Order ghim revision và Payment tích hợp để kiểm tra Refund thành công và thất bại dự kiến trong hai ca độc lập. | Authority và dữ liệu được chuẩn bị cho fixture; chưa chứng minh Refund động toàn luồng. |
| P0-04 RabbitMQ | Dừng broker, quan sát lỗi gửi, khôi phục topology và kiểm tra phát lại đúng event. | Broker và dữ liệu của fixture. |
| P0-03 Order restart | Dừng sau COMMIT, khởi động lại, phục hồi receipt và so sánh hiệu ứng. | Chỉ cutpoint đã chạy. |
| HP2 Notification | Kích hoạt lỗi trên backend nội bộ, kiểm tra PENDING → UNKNOWN → SENT và receipt cùng event. | Internal-only; chưa nghiệm thu external HP2. |

Tested HEAD `94b00225a8f8982a951272c951b40faddd0a59d0`, tree `126b828c206c6f357bf1b9e03fed32217720cc2a`, run `run-566248f338b74b3083b1d71b59edd0bc`. Xem [run ID và checksum](../demo/evidence-index.md#sáu-kịch-bản-phục-hồi) và [cách chuẩn bị](../demo/unified-66.md). [Phân công bàn giao](../tasks/README.md) được lưu riêng.

Fast Demo chỉ đặt dispatcher của interactive checkout harness thành 2 giây khi bật `--fast`; mặc định 20 giây. Benchmark local 108,116 → 13,396 giây/đơn. Gate, retry, TTL, lease và transaction giữ nguyên. Kết quả này không dùng làm SLA production. Giữ kết quả FAIL lịch sử, aggregate BLOCKED, các HOLD/FROZEN nêu trên và production/default OFF. Alert và restore chưa được nghiệm thu. Không đổi AC11.6 hoặc NFR-04.
