# 12. Acceptance Criteria – Resilient Order Workflow

Các tiêu chí dưới đây mô tả bằng chứng cần thu khi triển khai; không phải kết quả kiểm thử đã chạy. Giữ các mã AC hiện có.

## 1. Mục đích, quy ước và Definition of Done

Mỗi AC là hợp đồng để viết test, không phải tiêu đề rút gọn. `Given` phải dựng dữ liệu và clock/identity cụ thể; `When` phải nêu điểm tiêm lỗi hoặc thứ tự cạnh tranh; `Then` kiểm cả trạng thái và tác dụng; `Invariant` phải đúng ở mọi interleaving; `Bằng chứng` là artifact assertion phải thu từ các owner DB/journal.

Một AC chỉ đạt khi:

1. Chạy đường chuẩn và các biến thể lỗi/cạnh tranh được nêu, không chỉ happy path.
2. Kiểm số lượng effect (debit, refund, stock delta, event, Task), không chỉ HTTP status.
3. Kiểm operation identity, payload hash, owner, amount/currency và generation liên quan.
4. Khởi động lại worker/service tại boundary được yêu cầu và dùng state bền vững để tiếp tục.
5. Không có obligation/intent mở trái với kết quả terminal.

### 1.1. Bộ dữ liệu kiểm thử chuẩn

| Fixture | Giá trị/điều kiện | Dùng để chứng minh |
|---|---|---|
| USER-A / USER-B | Hai principal, chỉ A sở hữu Order | Authorization, replay scope, data isolation |
| STORE-1 / SKU-1 | Tồn ban đầu biết trước, quantity có thể cấu hình | Reserve/Commit/Release và over-sell |
| ACCOUNT-A | Số dư đủ hoặc thiếu theo case | Capture result và unique debit |
| ORDER-TTL | `createdAt`, `expireAt` từ DB clock | trước/bằng/sau hạn và lock-wait |
| ATT-1 / ATT-2 | Hai Attempt thuộc cùng obligation | retry nghiệp vụ và one-debit invariant |
| EVT-TERM | eventId ổn định, payload hash cố định | Outbox retry, Inbox dedupe/conflict |

Không dùng clock máy test làm bằng chứng quyết định branch. Test phải lấy decision timestamp/DB clock hoặc điều khiển clock DB theo cơ chế được thiết kế.

### 1.2. Ma trận biến thể áp dụng chung

| Biến thể | Điểm tiêm | Assertion chung |
|---|---|---|
| Duplicate | trước/sau response, cùng key/hash | Cùng snapshot/effect; không record nghiệp vụ mới |
| Conflicting replay | cùng key, hash khác | Conflict; state/effect ban đầu không đổi |
| Timeout | sau dispatch trước response | UNKNOWN/reconcile; không tự FAILED |
| Crash-before-commit | trong transaction owner | Không thấy partial state/effect |
| Crash-after-commit | trước response/ACK | Query/redelivery phục hồi cùng identity |
| Stale worker | sau lease expiry/takeover | Không cấp authority mới; evidence cũ vẫn đối soát được |
| Lock wait qua TTL | scan trước hạn, lock sau hạn | Guard dùng clock mới sau lock |

### AC-01.1 – Tạo Order hợp lệ

- **Given** Principal có quyền, consent và dữ liệu hợp lệ.
- **When** Gửi Create.
- **Then** Tạo Order PENDING, Saga và snapshot tiếp nhận; Reserve chạy bất đồng bộ.
- **Invariant** Một Order và TTL bất biến.
- **Bằng chứng** Snapshot Create, Order, Saga và intent.

### AC-01.2 – Replay Create

- **Given** Order đã CONFIRMED hoặc EXPIRED và có snapshot Create.
- **When** Gửi lại cùng principal/key/payload.
- **Then** Trả snapshot gốc; GET trả trạng thái hiện tại.
- **Invariant** Không thêm Saga, intent hay debit.
- **Bằng chứng** Số bản ghi trước/sau và hai response.

### AC-01.3 – Rollback Create

- **Given** Tạo Order đang trong transaction.
- **When** Lỗi trước commit.
- **Then** Không có Order/Saga khả dụng và không dispatch.
- **Invariant** Không tác dụng khi chưa commit intent.
- **Bằng chứng** DB và journal đích.

### AC-01.4 – Xung đột khóa

- **Given** Key đã có snapshot.
- **When** Replay payload khác.
- **Then** Từ chối xung đột.
- **Invariant** Không đổi intent ban đầu.
- **Bằng chứng** Snapshot và số lần gọi đích.

### AC-02.1 – Reserve thành công

- **Given** Tồn đủ và intent hợp lệ.
- **When** Gửi Reserve và replay.
- **Then** Giữ đúng một lần, ghi RESERVED.
- **Invariant** Số khả dụng không âm.
- **Bằng chứng** Stock và journal.

### AC-02.2 – Inventory từ chối

- **Given** Tồn không đủ.
- **When** Reserve trả REJECTED.
- **Then** Không cấp Attempt; claim nhánh lỗi và chỉ chốt khi an toàn.
- **Invariant** Không thu tiền.
- **Bằng chứng** Inventory snapshot, Saga và Outbox.

### AC-02.3 – Reserve chưa rõ

- **Given** Reserve đã có quyền gửi nhưng mất phản hồi.
- **When** GET trả 404, Cancel guard cạnh tranh Reserve.
- **Then** Phân xử ở Inventory; nếu Reserve thắng thì trả đúng lượng, nếu guard thắng thì Reserve không giữ.
- **Invariant** Không chốt từ 404.
- **Bằng chứng** Hai thứ tự khóa, chứng cứ guard và snapshot.

### AC-03.1 – Capture rồi Commit rồi Confirm

- **Given** Capture đúng số tiền; Commit đã xác minh COMMITTED.
- **When** Confirm khi còn hạn.
- **Then** Ghi CONFIRMED + OrderConfirmed cùng tx; Saga chỉ hoàn tất khi đủ nghĩa vụ.
- **Invariant** Không Confirm chỉ với RESERVED.
- **Bằng chứng** Chứng cứ Commit, record giờ phân xử, Order, Saga và Outbox.

### AC-03.2 – Clock và race

- **Given** Worker chờ row lock; chạy biến thể trước, bằng, sau expireAt.
- **When** Chạy ít nhất 1.000 lượt, mỗi lượt Order mới; Confirm, cấp Attempt và claim TTL cạnh tranh ngay trước, đúng bằng và ngay sau `expireAt`, kể cả lock wait.
- **Then** Sau chờ lấy clock mới; từ chối Confirm/Attempt tại hoặc sau hạn; tối đa một nhánh Order thắng, có thể không nhánh nào.
- **Invariant** Chỉ nhánh đủ guard thắng.
- **Bằng chứng** Timeline lock/clock, số row đổi và Outbox.

### AC-04.1 – Lỗi có thể thử lại

- **Given** ATT-1 FAILED cuối do thiếu số dư; không debit; còn TTL.
- **When** Khách đủ quyền yêu cầu thử lại; thử cả cùng key và hai key khác nhau.
- **Then** Giữ hàng và TTL; chỉ một Attempt mới; replay cùng key không cấp lần khác.
- **Invariant** Một Capture thành công tối đa.
- **Bằng chứng** Attempt journal, request snapshot và ledger.

### AC-04.2 – Lỗi compensation

- **Given** Đã claim thất bại hoặc hết hạn.
- **When** Tiêm lỗi tạm thời, UNKNOWN và lỗi cuối.
- **Then** Retry cùng key cho lỗi tạm thời; query UNKNOWN; lỗi cuối cần audit/Operator.
- **Invariant** EXPIRING giữ nguyên; COMPENSATION_FAILED chỉ phục hồi qua COMPENSATING.
- **Bằng chứng** Lịch, statuses, audit và số tác dụng.

### AC-05.1 – Capture chưa rõ

- **Given** ATT-1 đã dispatch.
- **When** Mất phản hồi khi IN_PROGRESS; khách yêu cầu lần mới.
- **Then** Lưu UNKNOWN sau timeout; giữ intent, chặn lần mới và bù trừ.
- **Invariant** Thiếu response không phải FAILED.
- **Bằng chứng** Query cùng ID, không ATT-2 hoặc Release.

### AC-05.2 – Capture đã xác minh

- **Given** Payment đã commit debit, Order chưa ghi.
- **When** Query trả SUCCEEDED.
- **Then** Tiếp tục Commit/Confirm nếu đủ guard hoặc nhánh bù trừ đúng; không gửi Capture mới.
- **Invariant** Một debit.
- **Bằng chứng** Journal Capture và bước kế tiếp.

### AC-05.3 – Kết quả FAILED

- **Given** Capture trả FAILED cuối khi query.
- **When** So sánh lỗi được thử lại với lỗi không thể tiếp tục.
- **Then** Giữ PENDING nếu đủ điều kiện; chỉ claim lỗi nếu guard thất bại hợp lệ.
- **Invariant** Không tự cấp Attempt mới.
- **Bằng chứng** Order/Saga và lịch.

### AC-05.4 – Hết lịch đối soát

- **Given** Kết quả chưa rõ sau ngưỡng cấu hình.
- **When** Cạn lịch chính.
- **Then** Cảnh báo và duy trì query nền, lịch bền qua restart.
- **Invariant** Không chốt bằng ngưỡng retry.
- **Bằng chứng** Đếm lượt, audit, lịch nền.

### AC-06.1 – Claim khác với bù trừ

- **Given** PENDING đến hạn, lần lượt UNKNOWN và IN_PROGRESS.
- **When** TTL worker scan.
- **Then** UNKNOWN chặn claim. IN_PROGRESS có thể claim nhưng chặn bù trừ/chốt.
- **Invariant** Không gửi Release, Cancel hoặc Refund khi Capture chưa rõ.
- **Bằng chứng** Claim log và journal đích.

### AC-06.2 – Bằng chứng tồn kho

- **Given** EXPIRING và Reserve hoặc Commit chưa rõ.
- **When** Query 404 hoặc mất response Commit.
- **Then** Closure/Cancel guard và đối soát; nếu COMMITTED, hoàn tác riêng được cấp quyền.
- **Invariant** Không hoàn tác bằng Release thường.
- **Bằng chứng** Evidence Commit, guard, tồn và intent.

### AC-06.3 – Chốt hết hạn

- **Given** EXPIRING và đã xử lý tiền/hàng.
- **When** Yêu cầu chốt với/không đầy đủ chứng cứ.
- **Then** Chỉ đủ guard mới ghi EXPIRED + OrderExpired.
- **Invariant** Không còn COMMITTED trái phép hoặc intent có thể thu.
- **Bằng chứng** Order, journal và Outbox.

### AC-06.4 – Crash sau claim

- **Given** Worker claim TTL rồi dừng.
- **When** Lease hết và worker khác tiếp quản.
- **Then** Cùng branch, generation mới, đối soát/closure rồi xử lý nghĩa vụ.
- **Invariant** Worker cũ không chốt hoặc cấp quyền mới.
- **Bằng chứng** Hai token, TTL log, journal.

### AC-07.1 – Refund toàn phần

- **Given** Capture đã xác minh, nhánh không thể Confirm.
- **When** Gửi và replay Refund cùng định danh.
- **Then** Đúng Capture, hoàn toàn phần một lần.
- **Invariant** Refund không ghi đè kết quả Capture.
- **Bằng chứng** Ledger và snapshot.

### AC-07.2 – Refund chưa rõ

- **Given** Refund đã dispatch.
- **When** Timeout và query Refund SUCCEEDED.
- **Then** Đóng nghĩa vụ Refund, không tạo Capture/Refund khác.
- **Invariant** R01 tách operation.
- **Bằng chứng** Query log, ledger và bước Saga.

### AC-07.3 – Refund muộn sau EXPIRED

- **Given** EXPIRED và nghĩa vụ muộn chưa hoàn tất.
- **When** Nhận bằng chứng Capture thành công muộn hai lần.
- **Then** Chỉ mở lại Saga một nghĩa vụ, giữ EXPIRED; hoàn tất sau Refund xác minh.
- **Invariant** Không Reserve/Capture hoặc terminal event mới.
- **Bằng chứng** Lịch sử Saga, Order và số Outbox.

### AC-07.4 – Refund thất bại cuối

- **Given** Refund FAILED bền vững.
- **When** Chạy recovery và chuyển cấp.
- **Then** Giữ nghĩa vụ mở, cảnh báo Operator và audit.
- **Invariant** Không sinh key v2, không hoàn tất giả.
- **Bằng chứng** Runbook, audit và Refund record.

### AC-08.1 – Terminal và Outbox

- **Given** Order đủ guard terminal.
- **When** Tiêm lỗi trước và sau commit.
- **Then** Trước commit không có cả hai; sau commit cùng tồn tại.
- **Invariant** Một event logic cho mỗi Order.
- **Bằng chứng** DB Order/Outbox theo eventId.

### AC-08.2 – Publish retry

- **Given** Outbox có eventId.
- **When** Mất confirm, broker down hoặc message bị return.
- **Then** Giữ chưa xác nhận và retry cùng eventId.
- **Invariant** Không tạo Outbox mới.
- **Bằng chứng** Broker confirm/return và số Outbox.

### AC-08.3 – Notification độc lập

- **Given** Terminal event đã commit.
- **When** Crash trước commit Inbox/Task, sau commit trước ACK, và duplicate khác hash.
- **Then** Redelivery phục hồi một Task; payload xung đột bị cách ly; ACK sau commit.
- **Invariant** Order giữ nguyên.
- **Bằng chứng** Inbox, Task, quarantine và Order.

### AC-08.4 – Notification Task phục hồi sau ACK

- **Given** Inbox + Task đã commit và broker đã ACK, nhưng send Task lỗi hoặc worker crash.
- **When** Notification restart/recovery scan.
- **Then** Tìm Task bền vững, retry cùng identity; đánh dấu SENT sau xác nhận, không cần broker redelivery.
- **Invariant** Một event/hash tạo tối đa một Task logic; Order không đổi.
- **Bằng chứng** Inbox, Task attempts/timestamps, channel result và Order version.

### AC-09.1 – Ma trận crash

- **Given** Intent hoặc command tại mỗi mốc mô tả trong 17.
- **When** Crash và restart.
- **Then** Phục hồi từ intent/journal, xử lý đúng operation và cùng identity.
- **Invariant** Không bỏ nghĩa vụ chờ; không terminal thiếu proof.
- **Bằng chứng** Dấu vết từng điểm crash.

### AC-09.2 – Stale dispatch

- **Given** A có intent Capture và mất lease, B xử lý TTL.
- **When** Chạy cả hai thứ tự gate/closure với request A chậm.
- **Then** Nếu closure thắng, A không debit. Nếu gate thắng trước takeover, B nhận kết quả/đối soát rồi xử lý.
- **Invariant** Không cấp authority mới cho stale worker, không chốt mù.
- **Bằng chứng** Generation, gate, tombstone và ledger.

### AC-09.3 – Takeover còn hạn, hết hạn và renewal

- **Given** Lease 30 giây; lần lượt Order còn hạn, đã hết hạn, Capture UNKNOWN và IN_PROGRESS.
- **When** Initial claim, current-claim continue, renewal trước hạn và takeover sau lease hết chạy cạnh tranh.
- **Then** Continue/renew không đổi token/generation; takeover mới tăng generation. Còn hạn tiếp tục đúng operation/key; hết hạn đánh giá TTL; UNKNOWN chặn claim, IN_PROGRESS cho claim nhưng chặn compensation/chốt.
- **Invariant** Renewal không hồi sinh lease hết; conditional update 0 dòng làm worker cũ dừng và đọc lại.
- **Bằng chứng** Token/generation/lease timeline, affected rows, dispatch/closure journal.

### AC-09.4 – Manual reconciliation và stale evidence

- **Given** Refund final FAILED hoặc evidence đến từ worker đã mất claim.
- **When** Operator thực hiện manual reconciliation hoặc evidence intake nhận callback cũ.
- **Then** Xác minh operation/hash/identity/amount/currency; audit reason/manual flag; evidence không ghi đè final result và worker stale không có quyền transition/compensation.
- **Invariant** Refund final FAILED không vào polling UNKNOWN và không sinh key v2.
- **Bằng chứng** Audit actor/reason, evidence dedupe, Saga reason/flag và journal Payment.

### AC-10.1 – Tồn kho hợp lệ

- **Given** Hai lệnh cạnh tranh và một đơn đã COMMITTED.
- **When** Chạy Reserve cạnh tranh, Commit với Release/Cancel, rồi TTL trên CONFIRMED.
- **Then** Không bán vượt; hàng COMMITTED của CONFIRMED không được trả và không Refund do TTL.
- **Invariant** Không COMMITTED trái phép trên FAILED/EXPIRED.
- **Bằng chứng** Stock, journal, Order và audit.

### AC-10.2 – Một tác dụng thanh toán

- **Given** Hai Attempt hoặc nhiều replay, cùng Order.
- **When** Đưa command cũ FAILED và hai key đến Payment.
- **Then** Một debit thành công tối đa và FAILED cũ không đổi.
- **Invariant** Unique theo nghĩa vụ ngoài unique key.
- **Bằng chứng** Ledger, snapshot và DB constraint.

### AC-10.3 – Terminal bất biến

- **Given** Có terminal Order và nhiều request đồng thời.
- **When** Replay, TTL và kết quả trễ.
- **Then** Không chuyển Order terminal hay phát terminal event thứ hai.
- **Invariant** Saga có thể còn mở/được mở lại trong phạm vi được phép.
- **Bằng chứng** Order version, eventId và Saga.

### AC-11.1 – Cấu hình thời gian

- **Given** Cấu hình demo TTL 15 phút, scan 5 giây, lease 30 giây; lịch retry D-03, reconciliation D-04 và closure/TTL D-06; thêm cấu hình test rút ngắn hợp lệ.
- **When** Tạo Order và restart.
- **Then** Giữ expireAt và lịch đã lưu, dùng đúng policy version; D-04 tối đa 30 lượt/10 phút và lịch nền sau ngưỡng; không hard-code giá trị test.
- **Invariant** Retry không gia hạn.
- **Bằng chứng** Clock, expireAt và các lần gửi.

### AC-11.2 – Fault injection

- **Given** Demo bật lỗi có kiểm soát.
- **When** Tiêm mất response, crash và outage.
- **Then** Phục hồi theo SD-07–SD-12.
- **Invariant** Lỗi kỹ thuật không bị suy ra là nghiệp vụ.
- **Bằng chứng** Trace journal, lịch và kết quả.

### AC-11.5 – Idempotency replay tối thiểu

- **Given** Create, Capture, Reserve, Release, Refund và terminal event với key/eventId ổn định.
- **When** Replay từng loại ít nhất 10 lần, gồm mất response sau commit.
- **Then** Một Order, một effect logic cho từng operation và một consumer Task; response replay khớp snapshot.
- **Invariant** Cùng key khác payload bị conflict/quarantine, không đổi effect cũ.
- **Bằng chứng** Count Order/Saga/journal/ledger/stock/Inbox/Task trước và sau 10 lần.

### AC-11.3 – Retention và replay

- **Given** Có nghĩa vụ đang mở và snapshot idempotency.
- **When** Xét cleanup/replay.
- **Then** Bảo toàn bằng chứng trong phạm vi chính sách sẽ duyệt.
- **Invariant** Không cleanup nghĩa vụ mở.
- **Bằng chứng** Bản ghi trước/sau, cấu hình dự kiến.

### AC-11.4 – Audit và Change Request

- **Given** Có lỗi không tự phục hồi hoặc yêu cầu thay đổi.
- **When** Operator đọc tình trạng và truy vết.
- **Then** Có evidence, quyền, chuyển cấp và kết quả; đo theo tiêu chí đã duyệt khi có.
- **Invariant** Không sửa trạng thái tùy tiện.
- **Bằng chứng** Audit và liên kết ADR/AC.

### AC-11.6 – Recovery SLA và log an toàn

- **Given** Saga/Outbox/TTL Worker dở dang và fault `AFTER_CLAIM_BEFORE_RELEASE`.
- **When** Restart service/worker và takeover lease hết.
- **Then** Công việc đủ điều kiện không bị lease của worker khác chặn có hành động xử lý bền vững đã commit trong tối đa 30 giây từ restart. Khi crash giữ claim, hành động này phải xảy ra trong tối đa 30 giây từ mốc muộn hơn giữa restart và thời điểm hết lease đã lưu, đồng thời đạt mục tiêu demo takeover không quá 45 giây từ restart với lease 30 giây, scan 5 giây và dự phòng.
- **Invariant** Log/audit đủ order/operation/correlation nhưng không chứa token phiên, thông tin thanh toán nhạy cảm hoặc dữ liệu không cần thiết.
- **Bằng chứng** DB-clock timeline, recovery trace đã redaction, alert khi vượt SLA.

### AC-12.1 – Quyền thanh toán

- **Given** Có khách đúng owner, sai owner và session hết hạn.
- **When** Yêu cầu lần mới, replay hoặc recovery.
- **Then** Từ chối lần mới thiếu quyền; recovery dùng quyền đã cấp khi guard còn hợp lệ.
- **Invariant** ID tự khai không xác lập danh tính; không tin giá/số dư từ client.
- **Bằng chứng** Auth audit, snapshots và số Attempt.

## AC-13 – Corrective concurrency và closure

### AC-13.1 – Reservation mồ côi và COMMITTED trái phép

- **Given** Fault injection ở Reserve/Release/Commit/undo; khoảng thời gian quan sát được cấu hình (tham chiếu demo 5 phút).
- **When** Quét (a) Reservation `RESERVED` thuộc Order `FAILED`/`EXPIRED`, (b) Reservation `RESERVED` không có Order tương ứng, và (c) Reservation `COMMITTED` thuộc Order `FAILED`/`EXPIRED`.
- **Then** Sau khoảng quan sát, số RESERVED mồ côi ở (a)/(b) bằng 0 và số COMMITTED trái phép ở (c) bằng 0.
- **Invariant** Nghĩa vụ có record/evidence/lịch xử lý thuộc Order `EXPIRING`, `COMPENSATING`, `COMPENSATION_FAILED`, chờ Commit sau CONFIRMED hoặc chờ đối soát UNKNOWN không bị gắn nhầm là orphan; việc được theo dõi không hợp thức hóa COMMITTED sau FAILED/EXPIRED.
- **Bằng chứng** Join Order–Reservation–Saga/obligation, trường hợp missing Order, stock delta, journal và mốc bắt đầu/kết thúc observation window cấu hình.

### AC-13.2 – Sai identity, amount hoặc currency

- **Given** Evidence SUCCEEDED nhưng paymentId/Order, amount hoặc currency không khớp snapshot.
- **When** Confirm hoặc Refund guard đánh giá evidence.
- **Then** Từ chối transition/effect, cách ly và cảnh báo; không sửa evidence thành hợp lệ.
- **Invariant** Chỉ authoritative matching evidence cấp quyền.
- **Bằng chứng** Conditional update 0 row, quarantine/audit và Order version.

### AC-13.3 – Gate timeout và mất response

- **Given** Đích giữ local lock/transaction và gọi Gate.
- **When** Timeout trước decision hoặc Gate commit ACCEPTED nhưng response mất.
- **Then** Local transaction rollback, không effect/journal success; query Gate/operation; transaction mới gọi Gate lại cùng command key.
- **Invariant** Gate decision không tái sử dụng ở transaction mới; connection/lock timeout hữu hạn.
- **Bằng chứng** Transaction rollback, Gate decision, pool/timeout metric, ledger/stock count.

### AC-13.4 – Closure cũ, duplicate và Attempt mới

- **Given** ATT-1 có closure và ATT-2 được cấp hợp lệ.
- **When** Duplicate closure ATT-1, closure response mất, và closure ATT-1 đến sau ATT-2.
- **Then** Replay snapshot/tombstone ATT-1; query cùng closure key; ATT-2/current pointer không đổi.
- **Invariant** Tombstone scope obligation+operation+attempt+command và generation fence; không đồng nghĩa FAILED retryable.
- **Bằng chứng** Hai Attempt journals, tombstone scope, current pointer và debit count.

### AC-13.5 – Commit với Release/Cancel hai thứ tự

- **Given** Reservation RESERVED và các command hợp lệ cạnh tranh.
- **When** Chạy Commit-thắng-lock và Release/Cancel-thắng-lock; thêm Commit thắng nhưng Confirm thua TTL.
- **Then** Một Inventory effect: COMMITTED từ chối Release thường; RELEASED/guard từ chối Commit muộn; trường hợp TTL dùng Refund + undo-commit trước EXPIRED.
- **Invariant** Không vừa bán vừa trả cùng lượng hàng.
- **Bằng chứng** Inventory lock/journal, stock delta, Order branch, Refund/undo evidence.

## Truy vết BA

| ADR-SYNC | FR / BR | EC / NFR | Bảng BA | Kiểm chứng |
|---|---|---|---|---|
| 01 | FR-09; BR-01, BR-15 | EC-11; NFR-02, NFR-07 | DT-PAYMENT | AC-03.1/03.2 |
| 02 | FR-05, FR-14, FR-15; BR-07 | EC-03, EC-05; NFR-05 | DT-PAYMENT | AC-05.1/05.4, AC-06.1 |
| 03 | FR-15; BR-13 | EC-11; NFR-07 | DT-PAYMENT | AC-06.1/06.3 |
| 04 | FR-03, FR-04, FR-07; BR-02, BR-05, BR-14 | EC-04; NFR-03 | DT-INVENTORY | AC-02.1–02.3, AC-06.2 |
| 05 | FR-11, FR-12; BR-04, BR-10, BR-16 | EC-09; NFR-01 | DT-RECOVERY | AC-04.2 |
| 06 | FR-08, FR-13; BR-15, BR-17 | EC-11; NFR-02 | DT-RECOVERY | AC-07.3 |
| 07 | FR-08, FR-14; BR-16, BR-22 | EC-09; NFR-05, NFR-08 | DT-RECOVERY | AC-07.4 |
| 08 | FR-08; BR-08, BR-16 | EC-09; NFR-03 | DT-PAYMENT | AC-07.1/07.2 |
| 09 | FR-01, FR-02, FR-10; BR-12 | EC-07, EC-08; NFR-06 | DT-RECOVERY | AC-01.1–01.4, AC-08.1 |
| 10 | FR-11, FR-13, FR-15; BR-10, BR-13 | EC-06, EC-11; NFR-04, NFR-13 | DT-RECOVERY | AC-09.1, AC-11.1 |
| 11 | FR-14; BR-22 | NFR-09b, NFR-10, NFR-11 | DT-RECOVERY | AC-11.3/11.4 |
| 12 | FR-10; BR-09, BR-11, BR-18 | EC-07, EC-08, EC-10; NFR-03, NFR-06 | DT-RECOVERY | AC-08.2/08.3 |
| 13 | FR-05, FR-16; BR-04, BR-20 | EC-02, EC-05; NFR-05, NFR-12 | DT-PAYMENT | AC-04.1, AC-05.3 |
| 14 | FR-16; BR-19 | NFR-08 | DT-PAYMENT | AC-12.1 |
| 15 | FR-01, FR-05, FR-16; BR-06, BR-19 | EC-01, EC-02; NFR-12 | DT-PAYMENT | AC-01.1, AC-02.2, AC-04.1 |
| 16 | FR-06, FR-16; BR-03, BR-11, BR-20 | EC-02, EC-06; NFR-03, NFR-09a | DT-PAYMENT, DT-RECOVERY | AC-04.1, AC-09.2, AC-10.2 |
| 17 | FR-07, FR-09, FR-17; BR-01, BR-02, BR-05, BR-17, BR-21 | EC-04, EC-11; NFR-02, NFR-09a | DT-INVENTORY | AC-03.1, AC-06.2/06.3, AC-10.1 |
| 18 | FR-13, FR-14; BR-10, BR-22 | EC-06, EC-09; NFR-04, NFR-08 | DT-RECOVERY | AC-07.4, AC-09.1, AC-11.4 |
| 19 | FR-10; BR-09, BR-18 | EC-10; NFR-06, NFR-12 | DT-RECOVERY | AC-08.3, AC-11.2 |
