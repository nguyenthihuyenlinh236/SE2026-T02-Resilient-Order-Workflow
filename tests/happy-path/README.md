# H08 · Kiểm thử tích hợp Order (#32)

Chạy từ root của checkout sạch trên Linux, Python ≥3.11 (stdlib), Git, JDK 17
(có keytool), Maven 3.9 và Docker local qua /var/run/docker.sock. Đặt JAVA_HOME
trỏ tới JDK nếu cần. Chuẩn bị đủ dung lượng Docker cho Testcontainers và bốn JAR.
Không dùng bản build từ branch khác. Sau khi đổi revision, build sạch trước khi chạy.

```sh
python3 -B tests/happy-path/run.py plan --seed 32
python3 -B -m unittest discover -s tests/happy-path -v
docker pull postgres:16-alpine
docker pull rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173
mvn -B clean verify
python3 -B tests/happy-path/run.py smoke --timeout 90 > /tmp/h08-smoke.json
python3 -B tests/happy-path/run.py contract --seed 32 > /tmp/h08-contract.json
python3 -B tests/happy-path/run.py hp1
python3 -B tests/happy-path/run.py hp2
```

Mỗi lệnh runtime dùng một run_id ngẫu nhiên và hạ tầng mới. Chỉ nhận
`--target owned-local`, timeout 1–300 giây mỗi bước readiness. Seed 0..2147483647
quyết định UUID stock/account, key, số lượng mua 1–3 và tồn đầu 10–29.
Dùng STORE-001/SKU-001 của profile demo và tài khoản test một triệu VND.
Hai principal test dùng mật khẩu sinh tạm. TLS tin riêng cert của run.
Không truyền URL, token hay thông tin DB. Chạy từ checkout tin cậy.

## Đọc evidence

* Plan trả NOT_RUN (exit 0), không chạy Docker hay ghi nghiệp vụ.
* Smoke kiểm PostgreSQL, RabbitMQ AMQP, health HTTP Inventory/Payment,
  HTTPS Order và Notification non-web (JVM keep-alive, Spring Started và Inbox).
  Không bật publisher, consumer, worker, retry hoặc driver #115.
* Contract chạy cả smoke rồi kiểm login, CSRF, consent, owner, validation,
  Create 202, GET riêng theo owner và replay/conflict. Owner 200 phải khớp
  projection và pricing snapshot; customer khác trả 403 ORDER_ACCESS_DENIED,
  anonymous 401 UNAUTHENTICATED, ID vắng mặt 404 ORDER_NOT_FOUND. Snapshot theo từng DB
  dùng transaction READ ONLY và tổng số dòng cùng checksum nội bộ để so sánh.
  Chỉ fixture bootstrap ghi dữ liệu trực tiếp. Mỗi DB chỉ có một ca Order hợp lệ.
  Report giữ checksum/count tại baseline, sau Create và sau từng nhóm read/replay;
  nó không đánh giá mutation ngoài các bảng được liệt kê. `owner_get` và
  `foreign_get` bắt đầu NOT_RUN, chỉ PASS sau HTTP, payload và snapshot tương ứng.
  Hai field này tách khỏi `owner_poll` boolean của validator HP1; không cấp PASS cho HP1/HP2.
* PASS (0) chỉ áp dụng cho scenario đã chạy. FAIL (1), BLOCKED (2),
  gián đoạn (130). hp1/hp2 luôn BLOCKED. evidence.py định nghĩa điều kiện
  trên dữ liệu chuẩn hóa tương lai, không nhận input để cấp PASS.
* Đọc sha, baseline, dirty, config, artifacts, timeline, assertions, order_id,
  correlation_id, before/after, stage, cleanup và exit. SHA-256 xác định JAR,
  không tự chứng minh nguồn build. Không đính kèm stdout JVM, cookie hoặc secret.
  Trước bàn giao, đối chiếu SHA build với git và log CI. Maven CI không chạy Python.

## Isolation và cleanup

Dùng LocalRun, wait_for, process lifecycle và fixture_id của #33.
Cổng loopback động, PG16 như test Order, data PG tmpfs 256 MiB.
RabbitMQ diagnostics chạy bằng user rabbitmq. Không cần Compose hoặc sửa #70.
ExitStack dừng JVM, xóa TLS tạm và kiểm ID + label trước khi dọn container,
volume ẩn danh và network của run. Nếu SIGKILL hoặc cleanup lỗi, đối chiếu
`docker ps -a --filter label=app08.issue33.run=RUN_ID` và
`docker network ls --filter label=app08.issue33.run=RUN_ID`. Chỉ sau khi
xác minh label và tên app08-33-RUN_ID, dọn đúng ID bằng
`docker rm -fv CONTAINER_ID`, sau đó `docker network rm NETWORK_ID`.
Không prune. Không dùng report của run gián đoạn để nghiệm thu.

## Mapping checklist #32 theo thứ tự issue

| Mục | Điều kiện và bằng chứng |
|---|---|
| 01 | Regression Maven từng owner, smoke và contract riêng |
| 02 | LocalRun, seed_stack, snapshot, order_service |
| 03 | #48/#26 HTTPS → PENDING trong DB. Harness dùng GET owner/foreign đã tích hợp ở #119. Số liệu 403 lịch sử cho cả hai phiên không chứng minh ownership. HP1 chờ #45, #49, #54/#56 và quyền chạy Gate thật |
| 04 | HP2 chờ terminal thật, #63 → #64/#65, xác nhận ACK và cấp quyền |
| 05 | Auth, owner, consent, replay/conflict. Rollback, thiếu tồn chờ adapter #58 và Reserve thật |
| 06 | JSON theo run, chuyển cho #33/#66 |
| 07 | evidence.hp1, AC-02.1/02.2/03.1, FR-03/09, ADR-SYNC-17. Chưa chạy chuỗi effect |
| 08 | evidence.hp2, AC-08.1–08.4, FR-10/14, MQ-09/14/15. #112 chỉ là component |
| 09 | contract AC-01.1/01.2/01.4 và một phần AC-12.1. AC-01.3 và trace liên service còn thiếu |
| 10 | So sánh HEAD, checkout CI, report local và giới hạn |
| 11 | D-01/02, NFR-01/03/06. TTL #50, recovery #51 chưa được nghiệm thu |
| 12 | git diff --check, không đổi migration |
| 13 | unittest H08/O08, Maven và lệnh runtime ở trên |
| 14 | Draft PR, CI và review độc lập |
| 15 | Handoff #33/#66, giữ issue mở |

Trước khi nối adapter HP phải có PARTIAL GO riêng, đủ dependency trên dev,
Gate thật, proof xác minh, journal và đối chiếu identity. Không dùng event
chèn tay, driver trong test, health hay demo thay nghiệm thu. #57 và #58
cung cấp regression khi đã tích hợp. #62/#69 là hạ tầng, không phải HP.

## Chuẩn bị evidence Capture → Commit cho HP1 (#32)

[PARTIAL GO](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/45#issuecomment-7772485773) chỉ cho Hà chuẩn bị assertion và mapping read-only. #132 cung cấp Create/owner GET, #136 cung cấp fixture B0/B1, #142 nối Reserve thật đến Capture Intent đầu tiên với zero Capture SEND. Tái sử dụng các điểm bàn giao này. `capture_commit_assertions` chỉ nhận observations đã chuẩn hóa trong bộ nhớ. Hàm độc lập với CLI, không kết nối mạng/DB và không phát kết quả HP1. Unit tests dùng fixture tổng hợp để kiểm tra assertion.

| Assertion | Nguồn read-only và cách liên kết | Evidence cần giữ |
|---|---|---|
| TTL và owner (AC-03.2, AC-12.1) | Hai session HTTPS tách biệt. Ghép `/me` với GET của owner và `orders.owner_principal_id`, theo đúng Order do Create trả. Fixture customer khác phải truy vấn cùng Order và nhận 403 `ORDER_ACCESS_DENIED`. Lấy `confirmed_at` và `expire_at` từ Order DB và kiểm dấu <. | HTTP status/error đã lọc, synthetic principal và Order ID, correlation ID, timestamp từ DB. `owner_view.owner_principal_id` là principal đã xác minh bằng session, không phải field trong response GET. |
| Một debit (AC-03.1) | Từ `payment_obligations` và `payment_attempts` phía Order lấy obligation/current và successful Attempt đã xác minh. Ở Payment DB, đọc toàn bộ DEBIT từ `payment_ledger` theo obligation, không lọc riêng Attempt thành công. Đối chiếu amount/currency từ Order snapshot, journal và ledger. | Count theo obligation, Attempt ID, amount/currency và direction. Tái sử dụng baseline và snapshot sau replay để đối chiếu số debit và effect. |
| Payment proof (API14 §13.4) | Ghép durable SEND từ `saga_intents`, `saga_steps`, `saga_attempts` với B0 đã commit của Payment theo Order/intent/command/key/hash và obligationId/attemptId của SEND. B1 phải khớp `verified_evidence` theo wire evidence ID, version và evidence hash, đúng successful Attempt, paymentId và POSTED. Dùng B0 result paymentId khi Capture resourceId là null hợp lệ. | B0 wire identity và B1 local row ID ghi riêng. Chuẩn hóa `command_key` từ intent đã bind và wire ID từ envelope, không dùng local row ID thay wire ID. Chỉ đánh dấu verified khi kiểm persisted evidence, không dựa vào HTTP 2xx. |
| Commit trước Confirm (AC-03.1) | Sau Capture proof được xác minh, đọc Inventory journal `inventory_operations` và `reservations` để đối chiếu COMMIT/COMMITTED, đúng reservationId và commitId trong SEND/proof. Chụp Order PENDING và zero Outbox sau B1 Commit và trước Confirm. Ghi Order ID của snapshot và số thứ tự nguyên của checkpoint cùng run cho Capture B1, Commit B1 và terminal. | Identity của Commit và snapshot Inventory, B1 verified, ba checkpoint theo thứ tự. Không dùng timestamp giữa hai database để suy ra thứ tự commit. |
| Terminal Outbox (AC-08.1, MQ16) | Trong cùng snapshot Order DB ngay sau Confirm, đọc Order và toàn bộ Outbox của aggregate. Kiểm đúng một `OrderConfirmed`, Order version và aggregate version là số nguyên ≥1 và bằng nhau, cùng với correlation và routing. So cùng `xmin::text` trên hai row vừa ghi, trước khi update Outbox hoặc sửa row trong fixture. | Order/Outbox counts, status, version, event ID, timestamps, routing và transaction marker của cùng database. `xmin` chỉ có ý nghĩa trong snapshot fixture này. Giữ envelope/hash gốc cho kiểm chứng MQ riêng. |

Snapshot từng DB dùng transaction `REPEATABLE READ READ ONLY` theo helper H08 hiện có. Ghép bản ghi ở ngoài DB bằng identity đã kiểm, lưu SHA/run ID, schema, nguồn query và thời điểm chụp. Không lưu cookie, token, secret hoặc raw thông tin khách hàng. Thiếu observation thì giữ NOT_RUN/BLOCKED.

Baseline chuẩn bị `fe6e032954d9deb7aa6c5d5bf91781e3f6896626`. Payment vẫn cần route effect đã được xác minh, F02 và xác nhận phạm vi riêng trước mọi Capture SEND hoặc Commit effect. H08 CLI và Reserve tests giữ nguyên. HP1/HP2 BLOCKED, CP4-B FROZEN.

## Thu quan sát H08 sau #238 và #237 (Refs #32)

Theo [điều phối của Linh](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/32#issuecomment-7938927151),
`plan` mô tả seed dùng chung với `seed_stack`, các nhóm dữ liệu và oracle dự kiến.
Theo [GO cho phần độc lập](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/32#issuecomment-7939980059),
thêm `--queue-capacity BYTES` để provision/check topology trên broker mới của lượt
chạy và thu quan sát trong `smoke` hoặc `contract`. Ví dụ dưới dùng 1 MiB riêng
cho fixture. Không đặt giới hạn production.

```sh
python3 -B tests/happy-path/run.py smoke --seed 32 --queue-capacity 1048576
python3 -B tests/happy-path/run.py contract --seed 32 --queue-capacity 1048576
```

Đọc `observations.seed` và (với contract) `observations.pending`. Mỗi mốc
ghi thời gian và số dòng theo DB, queue và counter quan sát được. Seed phải
khớp tồn kho, số dư và không có giao dịch. Sau replay/conflict, dùng lại phiên
owner đọc PENDING một lần thành công trong deadline. Đối chiếu `owner_reads`
với Create và GET đã kiểm, xác nhận đúng một Order và một intent Reserve
chưa dispatch cùng correlation, không Gate/effect/Outbox. Hai lượt đều yêu cầu
queue rỗng và không consumer. `delivery_ack` và `oracles` giữ NOT_RUN.
`observation_plan` mô tả kế hoạch, không phải bằng chứng thực thi.

Với HP2, oracle cần hai quan sát `delivery` và `ack` có cùng `event_id`,
`channel_session` (riêng cho từng lần mở channel) và `tag` nguyên dương.
ACK riêng lẻ phải có `multiple=false`. `broker_ack_delta` đếm ACK gắn với
delivery, không lấy từ `message_stats.ack`. Chưa nối nguồn trace này.

`hp1` và `hp2` vẫn trả BLOCKED trước khi tạo tài nguyên. Không đưa envelope,
session, header xác thực hoặc dữ liệu thô vào report.

| Ranh giới sau khi được phép nối runtime | Quan sát cần giữ cùng run ID và SHA |
|---|---|
| HP1 HTTPS | Dùng lại CSRF, login, Create 202 và phiên owner của H08. Đưa opener HTTPS hiện có, port của Order và snapshot Create vào `poll_owner`. GET có deadline, kiểm no-store và correlation. Giữ lịch sử trạng thái, kể cả nhánh thất bại. Không dùng assertion PENDING của contract hiện tại cho lần đọc terminal. |
| HP1 DB | `database(env, service)` đọc toàn bộ cohort riêng từng DB. Ghép Order và SEND/Gate/proof theo order, intent, command, attempt với journal Inventory/Payment, stock và ledger. Không đếm dòng JOIN thành số effect. Chỉ so write_xid trong cùng snapshot Order trước khi publisher cập nhật. Giữ kiểm auth/owner/consent, conflict và replay của contract riêng. |
| HP2 | Từ terminal thật, đối chiếu eventId, hash và envelope Outbox với hai quan sát publish/consume độc lập. Ghép Inbox → Task → receipt theo inbox_id và notification_id. Lấy `queue_sample` trước và sau trên broker riêng. Counter thiếu là unknown. Không suy ACK từng event hoặc thứ tự commit từ counter queue, không dùng Outbox thay cho wire. |

Chỉ dùng `capture_commit_assertions`, `hp1`, `hp2` trong `evidence.py` khi có đủ
trace thật đã chuẩn hóa. Adapter không tự điền proof, timeline hay kết quả replay.
Các snapshot DB không đồng thời. HP2 còn cần snapshot Order/Outbox sau publish,
khi lỗi và sau recovery, cùng bằng chứng ACK theo delivery và effect mock.

### HP2 cô lập · Refs #32

Theo [GO 7947044691](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/32#issuecomment-7947044691),
[#247](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/247)
đã kiểm HP1 cùng phiên, ba proof v1. Dùng lại thiết kế fixture và oracle.
Không phát lại event lịch sử hoặc ghép log cũ vào một cohort mới.
CLI H08 vẫn dừng trước I/O ở chế độ HP2. T03, T17 và external ACK còn
[HOLD](../../notification-service/admission/README.md). Chưa có nguồn trace
được phép gắn lần commit với ACK quan sát từ bên ngoài.

Khi có admission, cấu hình và nguồn trace phù hợp, giữ các quan sát sau
trong bộ nhớ cùng một lượt. Chỉ ghi định danh và kết quả đã lọc vào báo cáo.

1. Dùng phiên Create thật và kết quả Confirm của chính Order đó làm đầu vào
   `hp1`. Đối chiếu command Commit, eventId và thời điểm Confirm với Outbox.
   Lấy `published`, `publish_metadata`, `consumed` và `delivery` độc lập.
   Tuyến là `row.events.v1` → `order.confirmed.v1` → `row.notification.order-events.v1`.
2. Trong cùng thứ tự quan sát (`seq`) phải có delivery, xác nhận sau commit
   (`intake_commit`) và ACK riêng lẻ của cùng event, phiên channel và tag.
   Không ghép timestamp của nhiều máy, suy ACK từ lệnh gọi basicAck hay lấy
   counter làm bằng chứng. Thiếu nguồn độc lập thì dừng.
3. Lấy `database(env, "notification")["rows"]` ở pha `intake` trước khi
   worker đổi Task và ở pha `sent`. Chỉ so xmin Inbox/Task lúc insert bên
   trong DB Notification. Kiểm snapshot đúng payload, Task SENT, lần thử,
   provider_reference và fingerprint của chuỗi jsonb::text mà mock đã nhận.
4. `hp2_delivery` đối chiếu đường dương tính một channel internal.
   `before` là rows Order sau khi Publisher đã ghi PUBLISHED.
   `hp2` còn yêu cầu bằng chứng lần thử lỗi hoặc UNKNOWN, sau đó SENT
   và rows Order/Outbox không đổi ở `failed`, `recovered`. Không kích hoạt
   fault hoặc recovery từ harness này. Test Python chỉ dùng dữ liệu tổng hợp
   để kiểm điều kiện từ chối, không xác nhận AC-08.1–08.4.

#### Quan sát lỗi và thử lại tuần tự (AC-08.3/08.4)

`hp2_delivery` kiểm cả trường hợp SENT ngay lần đầu. Lịch sử được sắp theo
`sequence_no` liên tục từ 1, cùng Task và khớp `attempt_count`. Mỗi lần thử
phải kết thúc trước hoặc đúng lúc lần sau bắt đầu. Chỉ lần cuối được SENT.
Oracle này không xác minh takeover, lease hết hạn hoặc provider chạy chồng lấn.

`hp2` yêu cầu thêm `failed_notification` là phần `rows` của lần đọc Notification
sau khi ghi lỗi cuối và trước lần thử thành công. Inbox và các trường bất biến
của Task phải khớp với pha SENT. Lịch sử phải khớp toàn bộ các lần thử trước SENT.
RETRYABLE_FAILURE đưa Task về PENDING, UNKNOWN giữ trạng thái UNKNOWN.
Task chưa có provider_reference. Nếu mock đã ghi receipt trước khi mất phản hồi,
receipt đó phải khớp với receipt cuối.

Giữ metadata riêng trong `acquisition`, theo thứ tự sau. Mỗi khóa mang `seq`
nguyên tăng nghiêm ngặt từ cùng bộ ghi với ACK. Đọc tuần tự, hoàn tất một lần
đọc trước mốc kế tiếp. Mỗi lần đọc DB giữ `at` gốc của transaction có timezone.

| Khóa | Nguồn |
|---|---|
| before | Order sau PUBLISHED và ACK, trước thử gửi |
| failed_notification | Notification sau khi ghi lỗi, trước khi thử lại |
| failed | Order/Outbox trong khoảng lỗi này |
| retry_start | Mốc độc lập trước claim thành công, kèm task_id và sequence_no của lần thử cuối |
| sent | Notification sau khi ghi SENT |
| recovered | Order/Outbox sau phục hồi |

Ba mốc `at` của Order phải tăng, các hàng nghiệp vụ phải giống nhau.
Chỉ so giờ Notification với started_at/finished_at của chính DB đó.
Không dùng đồng hồ giữa hai DB hoặc suy thứ tự từ tên pha. Thiếu mốc thực
thì không đủ bằng chứng. Dữ liệu trong unittest là tổng hợp, chưa có collector
runtime được kích hoạt.

### Integrated runtime internal-only (#32, PR #260)

Theo [LEADER GO 7955395580](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/32#issuecomment-7955395580),
harness Maven riêng kiểm HP2 trên cùng cohort HP1 thật, không mở CLI HP2
hoặc external admission.

Chạy từ repo root với Java 17, Maven, Python 3 và Docker:

```bash
mvn -B -ntp clean package -DskipTests
python3 -B -m unittest discover -s tests/happy-path -v

umask 077
dir=$(mktemp -d)
mvn -B -ntp -pl order-service \
  -Dtest=RealForwardWorkflowIntegrationTests#autonomousThreeServices \
  -Dtest.real.forward.workflow=true \
  -Dtest.h08.internal=true \
  -Dtest.h08.scope=internal-only \
  -Djava.io.tmpdir="$dir" \
  -DargLine="-Djava.io.tmpdir=$dir -XX:TieredStopAtLevel=1" \
  test >"$dir/maven.log" 2>&1
```

Harness kiểm Outbox, publisher confirm, delivery, Inbox/Task commit,
ACK nội bộ, mất phản hồi sau receipt và worker recovery tới SENT.
Không dùng production hook hoặc migration mới.

Các mô tả collector chưa nối ở trên áp dụng cho CLI H08, không phải
harness Maven internal-only này. CLI hp1/hp2 vẫn BLOCKED.

Checkpoint OWNER_REPORTED tại revision `fa8eb5a2496f5b7e2b7a2ce5ed712050b273dc3c`:
[xem runtime result và artifact fingerprints](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/260#issuecomment-7979525061).
Không chuyển kết quả lịch sử thành PASS của revision mới.

Adapter giữ counter thiếu là unknown, không tự điền 0.
Provision kiểm broker mới và queue rỗng. Routed yêu cầu publish=1,
ready=1 trước khi consumer khởi động. Counter hoạt động chưa xuất
hiện được giữ unknown; nếu xuất hiện phải đúng giá trị kỳ vọng.
Sau ACK, yêu cầu đủ queue counter và đúng một delivery, một ACK
trên channel consumer cô lập. Kiểm event_id, channel_session, tag,
multiple=false và thứ tự delivery < intake_commit < ACK.
`broker_ack_delta` hiện lấy từ channel ACK counter đã đối chiếu.
Đây là quan sát internal-only, chưa cấp verdict external ACK.
Không đính kèm raw log, envelope, session xác thực hoặc secret.

HP2 aggregate BLOCKED. External ACK/admission và T03/T17 HOLD.
CP4-B FROZEN. Production OFF.
