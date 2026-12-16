# H08 · Kiểm thử tích hợp Order (#32)

Chạy từ root của checkout sạch trên Linux, Python ≥3.11 (stdlib), Git, JDK 17
(có keytool), Maven 3.9 và Docker local qua /var/run/docker.sock. Đặt JAVA_HOME
trỏ tới JDK nếu cần. Chuẩn bị đủ dung lượng Docker cho Testcontainers và bốn JAR.
Không dùng bản build từ branch khác. Sau khi đổi revision, build sạch trước khi chạy.

```sh
python3 -B tests/happy-path/run.py plan --seed 32
python3 -B -m unittest discover -s tests/happy-path -v
docker pull postgres:16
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
