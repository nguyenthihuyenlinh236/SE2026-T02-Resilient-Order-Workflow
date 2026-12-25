# H09 · Demo HP1 bằng Chromium trên Linux

Phạm vi từ đăng nhập đến OrderConfirmed Outbox. Bản chuẩn bị của #66 theo [GO](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7947045751) và [bàn giao](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7949178749). **Chỉ diễn tập khi #249 đã tích hợp vào dev và H08 đủ điều kiện cho slice này.** Trước đó chỉ chạy prepare, verify và các kiểm tra độc lập. Máy trình chiếu phải nghiệm thu riêng. Một lần thực hiện thành công không chứng minh HP2, H09 tổng, giao Notification hoặc RC.

## Đã có và còn thiếu

| Nguồn | Dùng lại | Cần kiểm tra |
|---|---|---|
| [#128](README.md), [checklist](preflight-checklist.md), [O09](../operations/local-runbook.md) | Phân công, seed, cổng kiểm soát, xử lý lỗi | Freeze SHA, xác nhận thiết bị và thu kết quả mới |
| [#69](../../infra/cd/offline/README.md) và [lượt cũ](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66#issuecomment-7862882843) | Dùng lại thuật toán băm cây frontend. 29249311 là artifact cũ, 10cc6822 chỉ có báo cáo cold start, Auth, Catalog, Cart, Logout | Không trộn JAR, secret, CA, DB, volume hoặc số đo lịch sử. Manifest bên dưới riêng cho fixture HP1, không thay validator CP1 |
| #247 và #32 | Testcontainers, 3 PostgreSQL, Flyway, role/pin, HTTPS, Gate, dispatcher, sender và oracle cùng đơn | Payment chỉ sẵn sàng sau khi cấp Attempt. Broker không nằm trên đường chạy này |
| [#249](../../frontend/README.md) | Frontend thật và giao tiếp riêng giữa driver với trình duyệt | Người trình bày tự bấm. Chỉ quan sát bằng pipe nội bộ Chromium, không cần Playwright cho chế độ này. Thử hai lượt trên máy đích |

## Trước ngày trình bày

Dùng máy Linux x86-64 có desktop X11, tài khoản thường, thư mục riêng được chạy file, Git, Python 3.11+, JDK 17 (javac và keytool), Maven 3.9.x dùng đúng JDK, Docker Engine chạy được Testcontainers, Node 24+, npm, OpenSSL 3, certutil (libnss3-tools), Chromium tại /usr/bin/chromium với sandbox hoạt động. Chưa xác minh Windows, WSL, macOS hay Wayland. Không cần Docker Compose cho profile này. Máy cloud tham chiếu có JDK 17.0.12, Maven 3.9.11, Node 24.22.3, npm 11.19.1, Docker 29.9.2 và Chromium 156.0.8078.79.

Từ gốc checkout sạch, có mạng và đã đối chiếu SHA với leader, chạy:

```bash
git fetch origin --prune
git status -sb
git rev-parse HEAD HEAD^{tree} origin/dev
docker info
df -h . "$HOME"
python3 -B tests/demo/hp1.py prepare
python3 -B tests/demo/hp1.py verify
```

Prepare tải postgres:16-alpine và testcontainers/ryuk:0.12.0, chạy npm ci/build/lint/test, đóng gói Order, Inventory, Payment, làm nóng Surefire rồi kiểm tra Maven -o. Lệnh clean thay target của ba module. Sao lưu evidence cần giữ trước. Trên cloud đo khoảng 97 MiB cho ba JAR, 109 MiB cache Maven và 323 MB hai image theo Docker, chưa gồm toolchain, DB và vùng tạm. Dùng `docker system df` và `du -sh ~/.m2 frontend/dist */target` để đối soát. Không chạy dọn cache trước buổi demo.

Manifest ở đường dẫn mà prepare in ra, dưới `${XDG_STATE_HOME:-$HOME/.local/state}/row-hp1/` theo từng checkout. Kiểm commit, tree, digest và ID image, SHA-256 JAR, lockfile, dist, phiên bản công cụ. Đây là local-build, không phải chữ ký phát hành. Đổi SHA, máy hoặc đường dẫn phải chuẩn bị lại. Giữ profile Docker, PATH, Maven repo, XDG_STATE_HOME và tài khoản nhất quán. Không đưa dữ liệu state vào Git.

Mỗi lần chạy sinh chứng chỉ loopback và NSS tạm riêng. Browser tin chứng chỉ frontend, proxy tin chứng chỉ Order. Không cài CA toàn máy. Không dùng .env production, DB dùng chung, seed tay hoặc thông tin admin MQ. Thử `ROW_BROWSER_PROBE=1 python3 -B tests/demo/test_hp1.py -v` để kiểm tra HTTPS và lỗi Order 502 trên dist đã build. Bài này không tạo đơn.

## Trình bày trong lớp

1. Ngắt Internet, giữ loopback và Docker. Chạy lệnh bên dưới ở terminal A, giữ mở. Start tự băm lại, dùng Maven -o và chỉ khởi động fixture sau kiểm tra. Không chạy npm install hay docker pull. Các port do fixture cấp, không mở 3000 hay 8081 theo phỏng đoán.

   ```bash
   python3 -B tests/demo/hp1.py start
   ```

2. Khi thấy LOGIN và URL https://127.0.0.1 với cổng riêng, dùng cửa sổ Chromium tự mở. Terminal B chạy `python3 -B tests/demo/hp1.py status`. Kiểm tra HTTPS qua proxy đến Order và readiness Inventory. Đừng đợi Payment trước khi đặt. Nếu chưa thấy trang đăng nhập hoặc có cảnh báo TLS, dừng.
3. Mở riêng file login.json của thư mục Run in trên terminal A, **tắt trình chiếu khi lấy mật khẩu**, đăng nhập CUSTOMER forward-fixture-owner. Không in file vào log. File được gỡ sau login 204, xóa clipboard, không lưu password trong trình duyệt. Không thay tab hoặc reload. Thao tác gọn trong khoảng 45 giây sau LOGIN để chừa thời gian cho dispatcher và restart trong giới hạn 240 giây của #247.
4. Nhập STORE-001 → **Xem cửa hàng** → Fixture (SKU-001) 100 VND, số lượng 2 → **Thêm vào giỏ** → **Giỏ hàng (1)**. Kiểm tổng 200 VND. Tích đồng ý MOCK_BALANCE, bấm **Đặt hàng** đúng một lần. Chỉ dùng giỏ này. 202/PENDING là đã tiếp nhận, chưa chứng minh thu tiền. Ghi mã đơn. Khi trạng thái chưa rõ không tạo đơn mới.
5. Chạy status khi cần. Reserve được xác minh mới có cohort Order/Attempt cho Payment. Driver nạp 500 VND vào DB thử riêng trước Capture. Không sửa số dư hoặc tồn kho. Sau Capture và Commit phải thấy GET/UI CONFIRMED và **Đơn hàng đã được xác nhận** cho cùng mã đơn. Trình duyệt tự đóng sau khoảng 5 giây. Chờ kiểm tra replay và restart xong rồi xem ảnh và kết quả. Không ngắt giữa chừng.
6. Terminal B:

   ```bash
   python3 -B tests/demo/hp1.py status
   python3 -B tests/demo/hp1.py stop
   docker ps -a
   python3 -B tests/demo/hp1.py reset --confirm
   python3 -B tests/demo/hp1.py start
   ```

### Dừng và kiểm tra cleanup

Dùng Linux có pidfd, subreaper, /proc và Docker daemon riêng ổn định. Stop chỉ gửi yêu cầu cho run đang chọn. Khi không có run, lệnh báo không có run. Khi run đã kết thúc, lệnh trả kết quả đã kiểm tra. **STOPPED** chỉ xác nhận đã dừng theo yêu cầu hoặc Ctrl+C và đã xác minh cleanup. Hết hạn khởi động 100 giây hoặc tổng thời gian 320 giây vẫn là lỗi dù dọn thành công.

- Tiến trình giám sát nhận lại cả con cháu tách session khi cha thoát. TERM tối đa 12 giây rồi KILL tối đa 5 giây qua pidfd sau kiểm tra cha và thời điểm sinh. Chờ hết con bằng waitid. Không kill theo tên/cổng.
- Lấy đúng ID Ryuk từ log Maven riêng, đối chiếu tên thực với session Testcontainers và ID daemon. Chỉ đọc Docker, chờ dọn tối đa 30 giây kể cả khoảng Ryuk chờ kết nối lại cộng thời gian truy vấn có giới hạn. Kiểm cả container đã thoát theo nhãn org.testcontainers.sessionId và chính ID Ryuk. Không stop hoặc xóa Ryuk, container lạ hay volume.
- Surefire nhận java.io.tmpdir riêng của run ngay khi JVM khởi động. Chỉ xóa thư mục tạm này sau khi xác minh cleanup. Lệnh stop chờ receipt tối đa 60 giây. Xem cleanup.json riêng của run cho business, lifecycle và cleanup. Stop và reset kiểm lại fingerprint gắn với current, boot, session tiến trình và Docker. Thiếu binding (kể cả ngắt trước khi thấy Ryuk), lỗi kiểm tra hoặc tài nguyên còn lại sẽ chặn xác nhận. Giữ current, log và evidence để đối soát với owner. Nếu kiểm tra lại gặp lỗi tạm thời, khôi phục đúng daemon rồi thử status. Với UNKNOWN, dừng diễn tập, không sửa receipt, bỏ pointer bằng tay hoặc prune. Reset thành công chỉ bỏ chọn run, giữ lịch sử. Lần start tiếp tạo DB và mật khẩu mới.

### Thứ tự quan sát và giới hạn bằng chứng

Observer xử lý sự kiện Network theo thứ tự của tab riêng, trả lời lệnh CDP độc lập. Sau login 204 và xác nhận CUSTOMER qua /me, kiểm POST, payload, khóa và trace. GET sau header 202 có thể về trước body POST. Chỉ đối chiếu GET khi admission hợp lệ, cùng Order và trace. Ảnh chạy riêng, kiểm tra UI trước và sau capture. GET/UI CONFIRMED có thể đúng khi ảnh PENDING bị lỡ. Xem pendingShot và confirmedShot trong screen.json. Thiếu một ảnh thì evidence chưa đủ, không báo PASS hoặc dựng lại ảnh.

**F03 tại thời điểm correction 9969b3a · BLOCKED / NOT_RUN.** Regression dùng tiến trình dùng một lần, Docker stub và CDP tổng hợp. Chưa xác minh stop/timeout với service thật và binding Docker thật. Sau khi #249 đã merge, xác nhận H08 và quyền chạy, sync dev, chuẩn bị lại manifest rồi thực hiện hai lượt cold start ngắt mạng trên máy đủ điều kiện. Ghi SHA, thời gian, hash artifact, ảnh, oracle DB và cleanup từng lượt. Tách kiểm tra dừng giữa chừng khỏi hai lượt thành công. Probe frontend riêng cần ROW_FRONTEND_PROBE=1 hoặc ROW_BROWSER_PROBE=1.

## Điều kiện báo đạt

Cần PASS sau khi Maven thoát 0, đúng một test chạy, không skip, ảnh PENDING.png và CONFIRMED.png cùng đơn, và evidence.txt của đúng run. Đối chiếu [AC](../architecture/12-acceptance-criteria.md) 01.1/01.2/01.4, 02.1, 03.1, 08.1, 12.1 với [oracle #247](../../order-service/src/test/java/com/example/orderworkflow/order/RealForwardWorkflowIntegrationTests.java).

- Một Order, một Saga, ba Gate ACCEPTED, proof RESERVED/SUCCEEDED/COMMITTED và ba Evidence đã xác minh. Một Attempt thành công, đúng một DEBIT 200 VND, số dư 500 → 300. on_hand/reserved/sold từ 10/0/0 sang 10/0/2, còn 8 khả dụng.
- Confirm trước expireAt. Một OrderConfirmed cùng xmin với Order và Saga. Replay cùng khóa trả snapshot 202 cũ, không đổi stock, ledger hoặc số đơn. Kiểm thêm xung đột 409, khác owner 403, vô danh 401. Không dùng Outbox để kết luận giao Notification.
- Chế độ này không tiêm mất phản hồi. Dòng mô tả Playwright cố định `forward45 browser` trong log driver #249 không phải bằng chứng retry thủ công và bị loại khỏi evidence. Dùng regression #249 riêng cho mất 202 và ngắt GET.
- Ghi thời gian prepare, start → LOGIN, readiness Payment sau Reserve, createdAt → confirmedAt, createdAt → UI và stop/reset riêng. Không lấy tổng Maven làm latency. Dispatcher fixture quét mỗi 20 giây nên có thể chờ nhiều nhịp. Không chỉnh TTL, chu kỳ hay lease.
- Lưu manifest, evidence, kết quả, ảnh đã lọc và UTC vào [checklist](evidence-checklist.md). Không chia sẻ cả thư mục Run, log thô, profile, token hoặc private key. So hai run độc lập và SHA. Maven -o chỉ xác minh Maven. Ghi riêng tình trạng Wi-Fi, Ethernet, VPN, đường ra và máy trình chiếu thực tế. Không công bố PASS máy đích nếu chưa diễn đủ hai lượt ở đó.

## Khi gặp sự cố

| Dấu hiệu | Kiểm tra và xử lý |
|---|---|
| Docker/ảnh/cache | `docker info`, `docker image inspect postgres:16-alpine testcontainers/ryuk:0.12.0`, `mvn -v`, `node -v`. Nếu thiếu, dừng demo và chuẩn bị lại có mạng. Không lấy tag khác để thay |
| Cổng hoặc chạy trùng | `ss -ltn`, `docker ps`, status rồi stop đúng phiên. Nếu Docker báo bind conflict, đối soát tài nguyên trước khi chạy run mới |
| DB/role/Flyway | Kiểm tên pha trong terminal A, `docker ps -a`, dung lượng và log cục bộ của đúng run. Thiếu migration, sai pin hay lỗi datasource phải dừng, không sửa SQL |
| RabbitMQ | Profile này không khởi động MQ. Nếu chạy nhầm Compose, kiểm `docker compose ps` theo O09 với config hợp lệ, không cấp credential broker cho fixture |
| TLS/X11 | `command -v certutil openssl chromium`, `date -u`, `test -n "$DISPLAY"`. Chạy đúng desktop và cửa sổ được mở. Không bỏ qua kiểm tra TLS hay tắt sandbox |
| Auth/proxy | Kiểm đúng Run và login mới, status kiểm CSRF qua HTTPS. 401 cần xác thực lại, 403 kiểm owner/CSRF. 502 kiểm readiness Order, CA và upstream. Không chụp cookie/header |
| PENDING kéo dài | status, đối chiếu Gate, readiness Payment và phase cuối. GET lỗi chỉ tải lại trạng thái. Nếu thiếu proof hoặc hết hạn, ghi mã đơn, trace và owner tương ứng, dừng. Không tạo đơn khác hoặc ép Confirm |
| Dữ liệu cũ hoặc run bị ngắt | Không sử dụng lại tab cũ. Stop, kiểm tra tiến trình và container theo run, giữ evidence. Nếu không xác nhận được cleanup thì dừng để đối soát, không xóa volume hay dùng prune |

**Fallback:** Nếu live lỗi, nói rõ đang xem bằng chứng đã ghi. Dùng ảnh của run đã đạt, hoặc [handoff lịch sử #249](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/249#issuecomment-7948884786) ở bdd1b85. Giải thích 202, ba bước có Gate, GET và một debit. Nêu điểm dừng của live. Không gắn ảnh lịch sử cho SHA mới.

## HP1 và HP2 internal-only · Refs #66

Chế độ `--with-hp2` mở rộng lượt HP1 trên Chromium bằng
harness H08 internal-only. Dùng chính Order được tạo từ giao diện,
cùng correlation ID và OrderConfirmed event ID cho Notification.
Khi không truyền flag, giữ chế độ HP1 mặc định.

### Chuẩn bị

Dùng checkout sạch, cùng tài khoản và cùng XDG_STATE_HOME
trong cả hai terminal. Chuẩn bị khi còn mạng.

```bash
python3 -B tests/demo/hp1.py prepare --with-hp2
python3 -B tests/demo/hp1.py verify --with-hp2
```

Manifest riêng `manifest-hp2.json` bao gồm bốn service,
Notification Hp2Probe và RabbitMQ pin theo digest.
Chuẩn bị lại khi thay đổi revision hoặc artifact.

### Diễn tập offline

Ngắt kết nối Internet, giữ Docker và loopback.
Terminal A chạy lệnh sau.

```bash
python3 -B tests/demo/hp1.py start --with-hp2
```

Terminal B theo dõi bằng lệnh sau.

```bash
python3 -B tests/demo/hp1.py status --with-hp2
```

1. Đăng nhập riêng tư theo hướng dẫn HP1.
2. Chọn STORE-001, SKU-001, số lượng 2 và tổng 200 VND.
3. Xác nhận MOCK_BALANCE và đặt hàng đúng một lần.
4. Theo dõi PENDING và GET/UI CONFIRMED cùng Order ID.
5. Sau khi Chromium tự đóng, tiếp tục chờ harness hoàn thành
   replay, restart và kiểm tra Notification.
6. Kiểm tra result.txt, evidence.txt, hai ảnh và cleanup.json
   của đúng run.

HP2 chạy ở backend. Không có màn hình Notification riêng trong
checkpoint này. Phần recovery mô phỏng mất phản hồi sau khi mock
provider đã ghi receipt và kiểm tra worker phục hồi tới SENT.

Chỉ reset sau khi đã xác minh cleanup và lưu evidence.

```bash
python3 -B tests/demo/hp1.py reset --confirm
```

Nếu cleanup UNKNOWN, giữ nguyên run để đối soát.
Không sửa current hoặc cleanup.json bằng tay.

### Điều kiện kiểm tra bổ sung

- HP1 CONFIRMED, một debit, một Commit, một terminal Outbox
  và replay không thay đổi dữ liệu.
- Publisher confirm thành công, không có returned message.
- Delivery, intake commit và ACK nội bộ cùng event, channel
  session và delivery tag, đúng thứ tự, multiple=false.
- Notification PENDING → UNKNOWN → SENT.
- Receipt gắn với notification ID của chính OrderConfirmed event.
- Một integration test thực thi thành công, không skip,
  có đủ evidence UI và cleanup PASS.

### Checkpoint rehearsal trên laptop

OWNER_REPORTED ngày 24/12/2026 ICT, WSL2 + WSLg,
Docker 29.9.3 và Google Chrome for Testing 161.0.8219.4
qua launcher Chromium cục bộ.

| Thuộc tính | Kết quả |
|---|---|
| Runtime SHA | `3099b4ab1a49f191653e101eda81a9b85ada7afd` |
| Run ID | `run-d8449fa19aae4f69b21b84a70a1c59e7` |
| Order ID | `ORD-d98a2745-0702-431c-b88d-58cdb462ce41` |
| Event ID | `8af8fa9c-d40a-4ad0-9596-2b1b8cd718fb` |
| Create → DB CONFIRMED | 105.29s |
| Create → UI CONFIRMED | 105.46s |
| Tổng thời gian start | 264.3s |
| HP1 và HP2 internal-only | 1/1 PASS |
| Notification | UNKNOWN → SENT, receipt quan sát được |
| Cleanup | PASS |
| Kiểm tra checksum archive local | 9/9 OK |

Correction `1bfc7258` bổ sung ràng buộc receipt với event gốc.
Validator đã kiểm lại log của lượt trên và đạt 7/7 regression
test riêng. Runtime mới trên correction chưa được chạy.

Đây là một lượt rehearsal tích hợp với số lượng cố định.
Chưa đủ hai lượt độc lập của chế độ tích hợp trên cùng revision.
Không cộng với các lượt HP1 hoặc HP2 độc lập trước đó.

Chưa xác nhận multi-order E2E, external ACK/admission,
HP2 aggregate, H09 tổng hoặc release candidate.
Giữ nguyên các HOLD và production OFF.

Giữ log thô, login.json, browser profile và thông tin xác thực
ngoài Git. Chỉ chia sẻ evidence đã lọc theo checklist.
