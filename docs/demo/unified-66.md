# #66 · Tổng duyệt checkout và phục hồi

## Phạm vi

Dùng cho kiểm thử cục bộ với CUSTOMER, không kích hoạt production. Ba đơn dùng chung phiên Chromium, tài khoản và dữ liệu. Chỉ đơn thứ hai bị ngắt phản hồi tạo đơn HTTP 202. Người dùng gửi lại cùng yêu cầu. Kiểm tra cùng orderId và correlationId, số dư, debit, sold, admission và Outbox. Đây là mất phản hồi tạo đơn, khác bài Payment bên dưới.

Sáu bài tiếp theo chạy trên dữ liệu riêng. Kết quả hiển thị là kết quả kiểm thử. Không dùng để khẳng định khách hàng nhận email, sáu lỗi trên một đơn, live Undo, dynamic Refund hoặc nghiệm thu tổng thể AC11.6. Giữ nguyên các giới hạn HOLD và các profile HP1/HP2 mặc định.

## Chuẩn bị

Dùng Ubuntu WSL2 với Docker Desktop đang chạy, WSLg có DISPLAY, Java 17, Maven 3.9.x, Node 24+, npm, Python 3.12, Git, openssl, certutil và chromium trong PATH. Dùng checkout sạch đã tích hợp dev và #271. Cần lịch sử Git đầy đủ, gồm Order c9b90e73bd835b2e22e8d4639d972ac557ef5138 và Payment 18c4e9ac7f8666795dfcf0e3d4a7d0f76aae400b. Không cần checkout bên cạnh tên source. Chỉ chạy một phiên. Không áp dụng trực tiếp trên nhánh PR thiếu D01.

Từ thư mục gốc, kiểm tra SHA và tree với người review trước khi ghi nhận mốc chạy. Giữ nguyên XDG_STATE_HOME và đường dẫn checkout giữa các terminal. Dùng chung người dùng Linux.

```bash
git fetch origin
git status --short
git log -1 --format='%H %T'
git merge-base --is-ancestor origin/dev HEAD
git merge-base --is-ancestor 18c4e9ac HEAD
git rev-parse HEAD:payment-service
git diff --exit-code 18c4e9ac HEAD -- payment-service
git cat-file -e 'c9b90e73^{commit}'
docker info --format '{{.ServerVersion}}'
```

Payment subtree phải là 2e176d74227c4d86097643a2eb357db673336728. Full tree của commit D01 là dd5c1a1a29a64581f5b7c534e5f974a445c41160. Dừng nếu sai nguồn, thiếu commit hoặc checkout bẩn. Nếu driver đổi, cần review và cập nhật checksum đã duyệt.

Terminal 1, nhập hai giá trị đã đối chiếu. Chuẩn bị khi có mạng, trên đúng máy thuyết trình.

```bash
read -rp 'Commit tích hợp (40 ký tự) ' ROW_INTERACTIVE_COMMIT
read -rp 'Tree tích hợp (40 ký tự) ' ROW_INTERACTIVE_TREE
export ROW_INTERACTIVE_COMMIT ROW_INTERACTIVE_TREE
bash tests/demo/unified.sh prepare && bash tests/demo/unified.sh verify
```

Prepare tải image, dựng frontend, lint, test, đóng gói backend và làm nóng Maven. Manifest ghi nhận phiên bản công cụ, image, JAR, dist, lock, driver, worker, SHA và tree. Recovery dùng chính checkout này. Refund kiểm tra lại JAR Inventory và Payment. Bài Order/Notification dùng bản sao index và Maven offline. Cần cache đầy đủ dependency của các bài này. Verify không chứng minh mọi dependency offline đã đủ. Tổng duyệt trước khi ngắt mạng. Khi thay đổi phiên bản, không sửa tay manifest.

## Chạy

```bash
bash tests/demo/unified.sh start
```

Terminal 2 ở cùng checkout, ngoài màn hình trình chiếu, khi thấy LOGIN:

```bash
bash tests/demo/unified.sh login
```

Không chia sẻ login.json, mật khẩu, khóa TLS, token hay log thô. Đăng nhập, chọn STORE-001 / SKU-001 giá 100 VND, tích xác nhận. Số dư đầu 1.000 VND, kho 10. Chờ xác nhận trước mỗi lần đặt tiếp.

| Lượt | SL | Thao tác | Số dư | Sold | Debit / admission / Outbox cộng dồn |
|---|---:|---|---:|---:|---|
| 1 | 3 | Đặt một lần | 700 | 3 | 1 / 1 / 1 |
| 2 | 3 | Sau gián đoạn, bấm Gửi lại cùng yêu cầu một lần | 400 | 6 | 2 / 2 / 2 |
| 3 | 2 | Đặt một lần | 200 | 8 | 3 / 3 / 3 |

Chuyển vai người kiểm thử. Bấm Chạy 6 kịch bản. Số trên thẻ là mã hiển thị, bảng sau theo thứ tự chạy.

| Bài | Điều được kiểm tra |
|---|---|
| Payment | Mất phản hồi ở tầng giao dịch với Gate giả lập. Replay không ghi nợ thêm, có cả ca số dư thiếu. |
| Hết hạn | Hai fixture riêng của Order và Inventory Undo. Không phải đợi TTL của đơn vừa mua. |
| Refund | Order ghim c9b90e73 và Payment tích hợp. Hai lần độc lập gồm hoàn thành công và thất bại dự kiến. |
| RabbitMQ | Broker dừng, gửi lỗi, khôi phục topology, phát lại đúng event. |
| Order restart | Dừng sau COMMIT, khởi động lại, phục hồi receipt và đối chiếu hiệu ứng. |
| Notification | Backend nội bộ, PENDING → UNKNOWN → SENT và receipt cùng event. |

Bấm Kết thúc và xuất bằng chứng. Chờ PASS EXIT cleanup PASS, kiểm tra 6/6 và checksum ZIP. Ảnh final được chụp trước xác nhận cuối. Kết luận dựa trên batch và kết quả sau cleanup. Thiếu ACK ảnh hoặc ảnh không hợp lệ không được coi là đạt.

## Kiểm tra, dừng và chạy lại

```bash
bash tests/demo/unified.sh status
# Chỉ khi cần dừng phiên đang chạy
bash tests/demo/unified.sh stop
# Chỉ khi phiên PASS nhưng chưa có ZIP
bash tests/demo/unified.sh export
# Chỉ sau khi kiểm tra cleanup và lưu bằng chứng
bash tests/demo/unified.sh reset --confirm
```

Reset bỏ chọn phiên đã xác minh, giữ evidence. Không xóa volume chung hoặc sửa DB. Nếu timeout, xem trạng thái, cleanup.json và recovery.log riêng tư. Giới hạn checkout tương tác 720 giây, recovery UI 3.300 giây, giám sát toàn phiên 4.600 giây. Khi thoát, supervisor thu hồi tiến trình con, kiểm tra Ryuk và xóa login.json. Nếu cleanup chưa xác nhận, giữ nguyên thư mục để điều tra.

ZIP mặc định ở ~/APP08-DEMO/evidence/66/customer ngoài repo. Có thể đặt ROW_EVIDENCE_DIR ngoài checkout. Kiểm tra sha256sum và python3 -m zipfile -t trên ZIP. Kiểm tra thủ công ảnh và manifest trước khi chia sẻ. Không commit ZIP, log, state hay bản build.

## Kiểm thử nhanh

```bash
node --test tests/demo/test_{customer_c,manual,recovery_ui}.mjs
python3 -B -m unittest discover -s tests/demo -p 'test_interactive*.py'
python3 -B -m unittest discover -s tests/demo -p 'test_unified_lifecycle.py'
```

Các test vòng đời dùng mock, không thay bằng chứng chạy thật. Phiên local 5d6bbe1d ngày 24/12/2026 mất 1.202,2 giây, gồm khoảng 462 giây đến màn hình recovery. Không dự kiến chạy trọn phiên trong 10 phút.

## Tùy chọn Fast cho checkout tương tác

Chỉ áp dụng khi chủ động thêm `--fast` sau tên lệnh. Không truyền cờ thì chu kỳ vẫn là 20 giây. Không truyền cờ này vào HP1/HP2 hay Maven của các fixture phục hồi. Thời gian dưới đây là chu kỳ dispatcher, không phải timeout hoặc SLA. Không thay đổi lease, retry, Gate, TTL hay khóa DB.

Sau khi đối chiếu SHA/tree và export hai biến ở phần chuẩn bị, dùng cùng checkout và XDG_STATE_HOME cho cả hai terminal.

```bash
# Terminal 1
bash tests/demo/unified.sh prepare --fast &&
bash tests/demo/unified.sh verify --fast &&
bash tests/demo/unified.sh start --fast
# Terminal 2 riêng, khi thấy LOGIN
bash tests/demo/unified.sh login
```

Để đối chiếu benchmark 1 → 5 → 2, số dư phải lần lượt là 900, 400 và 200 VND. Đơn 2 gửi lại cùng yêu cầu sau khi mất 202. Tổng sold 8 và 3 debit, admission, Outbox. Bấm chạy sáu bài độc lập và kết thúc như bình thường. Không giảm điều kiện PASS. Ảnh chụp và ZIP thuộc đúng phiên vừa chạy.

Manifest lưu dispatch_mode và dispatch_seconds. Log phải có đúng một dòng forward45 D01 DISPATCH_SECONDS=2 với Fast hoặc =20 với mặc định. Chuyển mode hoặc đổi commit cần prepare lại sau cleanup. Kiểm tra âm bằng verify thiếu --fast sau prepare --fast, phải bị từ chối. Khi cần xuất lại dùng export --fast. Giữ checkout ổn định riêng để dự phòng.

So sánh createdAt → confirmed_at → thời điểm ghi nhận UI cùng orderId. Tách startup, thao tác người dùng và replay khỏi kết luận về DB. Chu kỳ ngắn hơn có thể tăng tần suất dò DB, tranh chấp và thay đổi timing. Đo trước khi kết luận, không suy diễn tải production từ một phiên local.
