# CR-H06-64-01 · Rào ghi bền vững cho quarantine ngoài DB

**APPROVED · Thiết kế và hợp đồng.** [Quyết định của Linh ngày 21/12/2026](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7913598735).
Checkpoint này chỉ tích hợp tài liệu. Sau khi contract merge, phải xác minh lại SHA,
G0, WIP, sole writer và giả định đã review trước checkpoint migration riêng sau V005.
Không bật production, external publish hay ACK. T03 fresh và T17 integration vẫn HOLD.
Theo [mẫu CR](../issue-67/change-request-and-evidence.md) và [AGENTS §13](../../../AGENTS.md).

| Trường | Hồ sơ |
|---|---|
| Người yêu cầu và điều phối | Vũ Thị Hà (@vuha410), H06 [#64](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64) |
| Nguồn | [Thiết kế](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7882182115), [phản chứng Lan Anh](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7887787466), [GO soạn CR](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7887924552) |
| Timeline UTC | Nhận GO 2026-12-20 13:53:51Z. Đánh giá impact tại commit đề xuất ngày 2026-12-20. Phê duyệt lúc 2026-12-21 13:28:31Z. Lịch triển khai và SLA TBD. |
| Thẩm quyền | Lan Anh review delta DB. Linh xác nhận focused independent review PASS và duyệt contract sau [#223](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/223). |
| Implementation / verification | Chưa có revision triển khai admission. Toàn bộ ma trận dưới đây NOT_RUN. #209 chỉ PASS component. V005 là probe độc lập. |

### Truy vết quyết định

Bản duyệt tại [dev c7f266d](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/c7f266d2465f76a92bd2212a3a381af1739d02a5/docs/quality/issue-64/admission-change-request.md),
blob `de2ee14ef2359527724152a97f99010243298eae`. [DB15](../../architecture/15-database-design.md)
§7.3 quy định ranh giới xử lý raw vượt L. §14.4 quy định fence, ACL, snapshot và R/F.
[SD-12](../../architecture/11-sequence-diagrams.md#sd-12--rabbitmq-hoặc-notification-gián-đoạn)
thể hiện hai đường ghi và các điểm dừng. T23 kiểm quyền, T25 kiểm hai thứ tự khóa.
Quyết định không nâng acceptance hoặc chốt provider, L, retention hay SLA.

## Phản chứng trên dev be18ea52dd906e805ce18cca72ad2a0079a67ddc

[DB15 §7.3 L503](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/be18ea52dd906e805ce18cca72ad2a0079a67ddc/docs/architecture/15-database-design.md#L503)
quy định “Chỉ ACK sau commit”. [§14.4 L871–875](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/be18ea52dd906e805ce18cca72ad2a0079a67ddc/docs/architecture/15-database-design.md#L871-L875)
yêu cầu “lưu `raw_body_ref+checksum+size` trong cùng durability boundary trước ACK”.
[V001 L21–40](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/be18ea52dd906e805ce18cca72ad2a0079a67ddc/notification-service/src/main/resources/db/migration/V001__create_notification_inbox_and_quarantine.sql#L21-L40)
cho app INSERT, PK theo UUID và XOR ref/ciphertext theo từng row. Hiện consumer pause khi vượt L.
Nếu chỉ thêm reservation, A commit RESERVED rồi ra ngoài transaction ghi object.
B vẫn INSERT được external ref cùng locator, UUID khác, ciphertext NULL. Cả PK và XOR đều hợp lệ.
Khóa UUID ở hai hàm riêng, probe trước ghi hoặc unique sau publish đều để hở đường B.
Giữ baseline và pause là phương án an toàn trong lúc chờ quyết định.

## Nội dung đã duyệt cho DB15 §7.3

Đối với raw vượt L, không dispatch nghiệp vụ, không tạo Inbox/Task. Giữ nguyên bytes
và tách eventId trong body khỏi messageId của broker theo API14 §8.2 và F02.
Chỉ xét ACK sau khi xác nhận finalize đã commit đúng lần ghi, kiểm chứng object bền vững
và delivery vẫn thuộc đúng channel đang sống. Khi không đủ bằng chứng, pause và giữ
unacked. Không dùng W để gộp delivery. Không thay quy tắc hai hash và giao dịch Inbox/Task.

## Nội dung đã duyệt cho DB15 §14.4

**Mô hình.** Thêm bảng private `notification.quarantine_admission` do migrator sở hữu.
Các trường bắt buộc trừ event_id. Không cấp quyền bảng cho app.

| Trường | Bất biến |
|---|---|
| write_identity | text PK, W đầy đủ 64 hex thường theo F02, bất biến |
| quarantine_id | uuid UNIQUE, derive 16 byte đầu W, version 8 và variant 10xx |
| locator | text UNIQUE, derive chính xác qobj/v1/{W}.bin, namespace độc quyền |
| write_attempt_id | uuid UNIQUE ngẫu nhiên mới của delivery, tách khỏi W và AAD, không cho lấy lại |
| binding bất biến | fingerprint SHA-256, byte_size bigint dương, event_id nullable đúng status, stable JSONB F02 gồm consumer, tuple có kiểu, digest và quan hệ broker, key_id, format_version 2. Giữ wire case, không fallback broker. |
| state và audit | RESERVED với reserved_at, committed_at NULL. Chỉ chuyển một lần sang COMMITTED và điền committed_at. Lưu terminal fence, không TTL, release, reuse, chuyển chủ hay xóa. |

**Thẩm quyền.** Chỉ cấp EXECUTE đúng chữ ký admit, finalize và helper kiểm fence cho từng role được duyệt, revoke PUBLIC
cùng transaction, SQL tĩnh, định danh schema đầy đủ, search_path cố định pg_catalog, pg_temp.
Role finalize riêng NOLOGIN chỉ có quyền tối thiểu để khóa/đọc binding, INSERT ref và
chuyển trạng thái. App không là thành viên, không SET ROLE, không tự thay guard.
Guard của mọi INSERT vào quarantine chạy `SECURITY INVOKER`. Guard kiểm tra effective
role (`current_user`) trước khi gọi helper. Nếu `raw_body_ref` khác NULL, chỉ đường
finalize của role riêng với reservation chính xác được ghi. Từ chối direct INSERT cả
khi đổi UUID, reason, namespace, metadata hoặc đặt session flag. Không chuyển quyết định
này vào helper đặc quyền. Chặn UPDATE/DELETE và writer ngoài quy trình, kể cả import/restore
khi đang phục vụ.

**Inline và quyền đọc fence.** Giữ XOR cũ. Guard không đọc trực tiếp bảng admission.
Helper `SECURITY DEFINER` chỉ nhận UUID của row và trả boolean cho biết có fence
RESERVED hoặc COMMITTED hay không. Không trả trạng thái cụ thể, row, binding hay token.
Owner riêng NOLOGIN chỉ cần USAGE schema và SELECT cột `quarantine_id` trên bảng private
vì mọi fence đều được giữ. Dùng SQL tĩnh, tên bảng đầy đủ schema và
`search_path = pg_catalog, pg_temp`. Revoke PUBLIC và cấp `notification_app` chỉ EXECUTE
đúng chữ ký helper trong cùng transaction. App không được SELECT bảng hoặc SET ROLE
sang owner. Kết quả helper gọi riêng không cấp quyền ghi và không thay thế guard.

**Snapshot sau khóa.** Với READ COMMITTED, guard inline và R đều lấy cùng advisory
lock cấp transaction theo UUID, giữ tới commit/rollback. Sau khi lấy được khóa, guard
gọi helper bằng statement riêng. Guard và helper dùng VOLATILE để truy vấn fence thấy
snapshot mới sau khi chờ, không dùng snapshot của INSERT bên ngoài, kết quả trước khóa
hoặc gộp lấy khóa và đọc trong một statement. Chỉ cho inline đi tiếp khi helper trả
false. Có fence, NULL, lỗi, timeout hoặc không bảo đảm snapshot mới thì từ chối.

**R — nhận quyền.** READ COMMITTED, lock_timeout và statement_timeout hữu hạn.
Dùng chung transaction advisory lock theo UUID dẫn xuất (inline dùng UUID row), kể cả khi
chưa có row. Va chạm khóa chỉ làm tăng chờ. Sau khóa, R dùng statement mới trong
hàm VOLATILE để kiểm tra fence, ref lịch sử theo UUID **hoặc** full W **hoặc**
locator kể cả khác PK, token đã dùng và tính hợp lệ namespace. Không chứng minh sạch,
timeout hoặc conflict thì HOLD chung. Nếu sạch, INSERT RESERVED. Chỉ owner sống nhận
xác nhận commit của lần cấp mới mới được I/O. Rollback chắc chắn trước cấp quyền cho
phép tranh lại bằng attempt mới. R UNKNOWN không publish, không cấp lại, không dùng probe
ref làm bằng chứng reservation.

**Ngoài transaction.** Chỉ owner trên bắt đầu một lần. Locator có sẵn bất ngờ thì HOLD.
Ghi ciphertext v2 vào temp độc quyền, force, close, publish create-only không overwrite,
sync thư mục, mở lại đúng phiên bản cuối. Kiểm tag/AAD, W, key, format, plaintext nguyên
bytes, fingerprint và size. Không giữ khóa DB qua I/O. Nếu publish chưa rõ, chỉ đối soát
read-only và xác nhận sync cho cùng attempt còn bằng chứng. Không publish lần hai.
Giữ temp/object khi crash. Thiếu key, sai binding, mất object hoặc stale writer thì HOLD.

**F — chốt.** READ COMMITTED, cùng khóa và timeout như R. Khóa row RESERVED, kiểm lại
owner, token, toàn bộ binding và bằng chứng read-back. INSERT đúng một ref bất biến
(OVERSIZED, ciphertext NULL, hai business hash NULL, metadata oversized_fixture_v1)
và chuyển đúng một fence COMMITTED trong cùng transaction. Sai số row hoặc lỗi rollback
toàn bộ, object vẫn được bảo vệ. F UNKNOWN kết thúc transaction cũ, probe bằng transaction
mới. 0 chỉ NOT_CONFIRMED, không tạo lại object. 1 chỉ xác nhận tuple/token khớp tại
snapshot. Phải có bằng chứng đường finalize độc quyền và fence COMMITTED tương ứng,
kiểm lại object ngoài transaction và đủ F02 trước khi xét ACK đúng channel/delivery.
Chỉ thử lại F cùng token nếu owner còn sống, xác nhận RESERVED và object còn verified,
tối đa hai lượt F tổng cộng. Chưa rõ thì HOLD. LIMIT_UNVERIFIED luôn HOLD.
ACK UNKNOWN, mất token/channel, crash sau commit hoặc redelivery không ACK tag cũ,
không takeover, không ACK chỉ vì W trùng. DB không thể vô hiệu hóa writer filesystem cũ.

## Impact, chuyển đổi và rollback

- FR-10, AC-08.3/4, MQ16 §7 L149, MQ-07/10 và Q04 Policy A. Giữ raw mã hóa,
  không overwrite conflict, không effect thứ hai, không lộ raw/token trong log.
  Không đổi API/event, routing, producer, inline payload, Task hay worker #65.
  Phạm vi tài liệu gồm DB15 §7.3, §14.4 và SD-12. Provider, L,
  cửa sổ retention, quyền restore và SLA vẫn TBD. HP1/2 BLOCKED, CP4-B FROZEN.
- Ước lượng theo ba đợt phụ thuộc, thời lượng TBD. Sau review, phê duyệt và tích hợp
  contract mới lập migration bổ sung, tiếp theo kiểm guard với mọi writer, sau cùng
  rehearsal restore và fault injection trước đề nghị enable riêng. Không sửa V001–V005.
- Trước upgrade tắt đường external, drain và cô lập writer cũ cả DB lẫn storage,
  chụp mốc nhất quán DB/fence/object/version/key, kiểm kê ref legacy, namespace,
  trùng locator, quyền và lịch sử. Không suy ra COMMITTED từ ref cũ. Bất kỳ gap nào
  giữ OFF. Cài fence, role và guard đồng bộ trước enable. Legacy direct external
  sẽ bị từ chối, cần loại bỏ client cũ. Kiểm inline vẫn ghi được khi không xung đột.
- Khi lỗi hoặc restore lệch, pause, rào mọi writer, rollback ứng dụng về chế độ
  không ghi external, giữ guard, fence, audit, ref và object. Không downgrade mở lại bypass.
  Chỉ đối soát bản khôi phục cùng mốc dưới thẩm quyền được duyệt, kiểm đầy đủ key,
  version, checksum, token binding và writer cũ trước khi đề nghị mở lại. Không tái tạo
  object mất hoặc tự nhận lại reservation. Có thể kẹt vô hạn, cần điều tra thủ công.
  Pending, UNKNOWN, backup, replay, audit, điều tra và reconciliation đều giữ dữ liệu.
  Chỉ đánh dấu ứng viên orphan khi loại trừ mọi ref, writer, transaction và hold cùng mốc.
  Không xóa hoặc bật cleanup #67.

## Ma trận nghiệm thu đề xuất · tất cả NOT_RUN

Môi trường dự kiến PostgreSQL và RabbitMQ thật cô lập, storage fixture có bộ đếm
và fault injection. Ghi SHA, seed, command, role, snapshot, counters sau setup và
broker delivery/ACK đã lọc khi được GO. Mỗi ca lỗi giữ Inbox/Task bất biến và không ACK
khi thiếu bằng chứng. Phải đạt toàn bộ oracle trước khi đề nghị gỡ HOLD.

| Ca | Kích thích và kết quả bắt buộc |
|---|---|
| T03 | L+1 sạch sau khi admission được duyệt. R commit → một publish bền và read-back → F commit → ACK đúng delivery. Một terminal fence, một object, một ref XOR đúng F02. |
| T10–12 | Crash sau R, lỗi temp/force/close, trước/sau link, sync lỗi hoặc link UNKNOWN. Giữ RESERVED, không ref một phần, không publish lại. |
| T13–15 | F rollback, F UNKNOWN cả commit và abort, sai token, ACK UNKNOWN hoặc mất channel. Kiểm snapshot mới, không partial commit, không recreate từ 0, không ACK chỉ từ 1 hay tag cũ. |
| T16 | Restart mất token hoặc key, object sai version/hash. Không takeover, không ACK. |
| T17 A/B | Khi chưa có admission tin cậy, A fresh và B redelivery mất object đã có ref đều phải tới guard. Locator vẫn vắng, 0 temp/write/link/publish/DML/ACK. A không có row mới, B giữ nguyên full row kể cả legacy, token mới/probe 0 hoặc MATCH_OWN. Đóng channel thấy giao lại. Chỉ A sạch sau admission mới chuyển sang T03. |
| T18 | Crash sau publish hoặc sau F trước ACK, restore lệch DB/object/fence. Cô lập namespace, không ghi lại hoặc ACK theo W. |
| T23 | NOT_RUN · Fresh và upgrade có legacy ref. Kết nối thực bằng `notification_app`, kiểm session_user và current_user. SELECT bảng fence và SET ROLE đặc quyền bị từ chối, EXECUTE helper đúng chữ ký thành công, PUBLIC không có EXECUTE. Inline sạch commit đúng một row XOR. Direct external INSERT khác UUID cùng locator bị chặn cả khi giả session flag. Dùng kết nối kiểm toán riêng xác nhận không phát sinh ref hoặc thay đổi fence. |
| T24 | Temp/object không thấy ref nhưng có pending, UNKNOWN, backup hoặc hold. Bảo vệ orphan, không xóa. |
| T25 | NOT_RUN · Hai kết nối READ COMMITTED đăng nhập `notification_app`, A gọi admit, B ghi trực tiếp. Dùng barrier và xác nhận bên chờ bị bên giữ khóa chặn bằng pg_blocking_pids trước khi cho commit. |
| T25 · R trước | A giữ RESERVED chưa commit, B INSERT inline cùng UUID phải chờ. Sau A commit, B thấy fence mới và bị từ chối. Kết nối kiểm toán xác nhận một RESERVED, không có row inline. Ở hai lượt độc lập, B thử direct external khác UUID cùng locator trước hoặc sau R commit. Cả hai đều bị từ chối, không tạo ref. |
| T25 · Inline trước | B giữ INSERT inline chưa commit, A phải chờ cùng khóa. Sau B commit, A đọc lại thấy row, dừng trước RESERVED và I/O. Giữ nguyên đúng một row inline, không có fence mới. |
| T25 · Xung đột | Thử cùng W khác token, hai W đụng UUID và stale writer. Chỉ owner có R commit xác nhận được I/O, loser không ACK. R UNKNOWN không I/O, rollback chắc chắn mới được tranh lại. |
