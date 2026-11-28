# 06 – Design Decisions

## 1. Quy ước bắt buộc

### 1.1. Quy tắc nền

- `UNKNOWN` không đồng nghĩa với `FAILED`. Timeout không phải bằng chứng thanh toán thất bại.
- `eventId` định danh một sự kiện; `commandId`/`idempotencyKey` định danh một tác dụng nghiệp vụ. Không dùng thay thế cho nhau.
- `EXPIRED` là trạng thái nghiệp vụ, không phải thao tác xóa bản ghi Order.
- Payment thành công đến muộn sau khi Order đã `EXPIRED` không làm Order được mở lại; hệ thống phải đối soát và hoàn tiền nếu tiền đã được thu.
- Một Order không được vừa `CONFIRMED` vừa `EXPIRED`.
- Không giải phóng reservation hoặc hoàn tiền khi kết quả payment còn `UNKNOWN`.
- Các thao tác có tác dụng phụ phải có khóa idempotency ổn định và lưu kết quả xử lý.
- Các thời điểm nghiệp vụ lưu theo UTC.

### 1.2. Thuật ngữ trạng thái dùng trong file này

Các tên dưới đây là **đề xuất**; tên cuối cùng được chốt trong `09-state-machine.md`.

| Loại trạng thái | Giá trị dùng trong file này |
|---|---|
| Order | `PENDING`, `EXPIRING`, `COMPENSATING`, `COMPENSATION_FAILED`, `CONFIRMED`, `FAILED`, `EXPIRED` |
| Payment Attempt / Refund | `NOT_STARTED`, `IN_PROGRESS`, `UNKNOWN`, `FAILED`, `SUCCEEDED`; trạng thái Refund được lưu riêng |
| Reservation | `RESERVED`, `COMMITTED`, `RELEASED`, `REJECTED`; "chưa xác minh" nghĩa là kết quả reserve chưa rõ |
| Saga (bổ sung) | `COMPENSATION_FAILED`, `RECONCILIATION_REQUIRED` |
| Notification/Outbox | Có trạng thái "chờ gửi lại" (tên chốt ở `09`) |

`EXPIRING` là trạng thái trung gian, không phải trạng thái cuối. Nó đánh dấu nhánh hết hạn đã giành quyền xử lý Order.

---

## 2. Các quyết định thiết kế

### D-01 – Phân xử cạnh tranh giữa xác nhận thanh toán và hết hạn

#### Bối cảnh

FR-09 và BR-13.5 yêu cầu dùng DB clock tại thời điểm cập nhật, kể cả khi kết quả Capture đến đồng thời với TTL Worker. EC-11 yêu cầu ngăn hai worker cùng xử lý một đơn và không cho phép một đơn vừa `CONFIRMED` vừa `EXPIRED`.

#### Giải pháp: Cập nhật trạng thái Order có điều kiện và nguyên tử; nhánh nào chuyển Order khỏi `PENDING` thành công trước thì thắng, nhánh còn lại không được ghi đè.

**D-01.1. Xác nhận đơn.** Chỉ được chuyển `PENDING -> CONFIRMED` khi đồng thời thỏa mãn:

1. Reservation của chính Order đã được xác minh giữ thành công và hàng vẫn được bảo vệ cho Order. Trạng thái tại lúc Confirm phụ thuộc Q-12; Phương án A dùng COMMITTED, Phương án B dùng RESERVED được bảo vệ.
2. Payment ở trạng thái `SUCCEEDED` và hợp lệ: `paymentId` thuộc đúng Order, số tiền khớp tổng đơn (nếu mô hình dữ liệu có giá), kết quả đã được Payment Service lưu bền vững; không phải `UNKNOWN`.
3. Order đang `PENDING` và thời điểm hiện tại theo đồng hồ DB nhỏ hơn `expireAt`.

**D-01.2. Claim hết hạn.** Conditional update yêu cầu Order còn `PENDING`, DB clock đã đến hoặc vượt `expireAt` và Capture khác `UNKNOWN`. Capture `IN_PROGRESS` cho phép claim; tiếp tục đối soát và chưa bù trừ khi nghĩa vụ Payment chưa rõ.

Chỉ worker cập nhật thành công (1 dòng) mới được xử lý nhánh hết hạn. Toàn bộ so sánh thời gian dùng **một nguồn thời gian duy nhất là đồng hồ DB (UTC) tại thời điểm phân xử thực tế**, không dùng đồng hồ của từng service, để tránh lệch giờ. Phase 2/4 cần chứng minh cách lấy thời điểm này khi có chờ khóa hoặc transaction kéo dài; BA không ấn định hàm SQL.

**D-01.3. Xử lý bên thua và các tình huống cạnh tranh.**

| Tình huống | Quy tắc bắt buộc |
|---|---|
| `PENDING -> CONFIRMED` thành công trước | TTL Worker không được chuyển Order sang `EXPIRING` hoặc `EXPIRED`. |
| `PENDING -> EXPIRING` thành công trước | Callback payment không được chuyển Order thành `CONFIRMED`. |
| `PENDING -> COMPENSATING` (nhánh thất bại đã đủ căn cứ theo BR-04 và DT-PAYMENT) thành công trước | TTL Worker không claim; nhánh thất bại tiếp tục. |
| Payment thành công sau khi Order đã vào nhánh hết hạn | Đối soát payment; nếu tiền đã thu thì refund theo D-05. Không mở lại Order. |
| Payment đang `UNKNOWN` khi đến hạn | Không claim, không giải phóng reservation, không hoàn tiền cho đến khi xác minh. |
| Payment chuyển sang `UNKNOWN` sau khi Order đã `EXPIRING` | Đối soát theo D-04; không release, không refund, không chốt `EXPIRED` cho đến khi xác minh. |
| Hai cập nhật xảy ra đồng thời | DB chỉ cho phép một cập nhật có điều kiện từ `PENDING` thành công; bên thua đọc lại trạng thái. |

Claim `EXPIRING` không phải bằng chứng reservation đã được giải phóng hoặc refund đã hoàn tất.

**D-01.4. Hệ quả cần chấp nhận (quy tắc nghiêm ngặt).** Quyết định này ưu tiên thứ tự chuyển trạng thái nguyên tử khỏi `PENDING`, không ưu tiên thời điểm callback đến hay timestamp của payment. Hệ quả:

- Nếu payment thực tế hoàn tất trước `expireAt` nhưng chỉ được **xác minh** sau `expireAt` (ví dụ do `UNKNOWN` kéo dài), Order **không** được `CONFIRMED`. Nhánh hết hạn claim Order và tiền được hoàn theo D-05.


**D-01.5. Cấp quyền, gửi lệnh và phân xử khi Order đổi nhánh.**

- Chỉ cấp quyền tác dụng Reserve/Capture mới khi Order còn PENDING, DB clock tại lúc phân xử còn trước expireAt và đủ guard. Việc đọc trạng thái trước khi gửi riêng lẻ không bảo vệ được trước race với TTL hoặc nhánh khác. Worker mất claim không được ghi đè kết quả hay cấp quyền tác dụng mới.
- Phân biệt command chưa cấp quyền, đã cấp quyền nhưng chưa rõ đã gửi, đã gửi và Technical Retry của cùng command. Capture đã cấp quyền hoặc đã gửi mà chưa rõ kết quả vẫn là nghĩa vụ cần xác minh. Không suy ra chưa thu tiền từ việc thiếu dấu vết gửi hoặc thiếu phản hồi. Technical Retry chỉ dùng định danh cũ khi còn hợp lệ và an toàn.
- Phase 2 đặc tả durable intent, dispatch, fencing, locking và transaction boundary để thực thi các bất biến này.
- Nếu Reserve còn có thể đến muộn và bù trừ đã qua guard Capture/Commit theo D-06, yêu cầu Inventory lưu Cancel guard bền vững theo Order. Cancel giải phóng reservation đã tồn tại hoặc lưu guard khi chưa có reservation, đồng thời trả bằng chứng cho Saga. GET 404 chỉ phản ánh thời điểm truy vấn. Reserve đến sau guard phải bị từ chối hoặc vô hiệu mà không giữ hàng.

#### Lý do

Ngăn hai nhánh cùng chốt kết quả cho một Order, có cơ chế phân xử cụ thể, kiểm thử được. Phù hợp BR-07, BR-11, BR-12, BR-13 và EC-11.

#### Tác động

- **Người 2:** cập nhật Order có điều kiện và kiểm tra số dòng; lưu `expireAt`, `EXPIRING`, claim token, lease; dùng đồng hồ DB; kiểm tra Order còn `PENDING` trước mỗi lệnh tiến; chỉ phát sự kiện sau khi trạng thái đã lưu bền vững.
- **Người 3:** kiểm thử xác nhận thắng trước hạn; claim thắng và callback đến sau; hai cập nhật đồng thời; payment `UNKNOWN` lúc hết hạn; payment đến muộn sau `EXPIRED`; payment hoàn tất trước hạn nhưng xác minh sau hạn; Reserve đến muộn sau Cancel.

#### Truy vết

FR-09, FR-13, FR-15 · BR-01, BR-07, BR-10, BR-12, BR-13 · EC-03, EC-04, EC-05, EC-06, EC-11 · UC-03, UC-04, UC-06.

---

### D-02 – Quy ước idempotency key cho lệnh và sự kiện

#### Bối cảnh

BR-03, BR-08, BR-11 yêu cầu chống tác dụng phụ lặp, phân biệt định danh sự kiện với định danh tác dụng nghiệp vụ, và từ chối cùng khóa nhưng khác payload. W1 chưa quy định cách sinh khóa, nơi lưu và hành vi khi trùng.

#### Quyết định đề xuất

- Mỗi tác dụng nghiệp vụ có một `commandId`/`idempotencyKey` ổn định; retry cùng tác dụng dùng lại đúng khóa.
- `eventId` sinh một lần khi ghi bản ghi Outbox; publish lại giữ nguyên `eventId`.
- Nơi thực hiện tác dụng nghiệp vụ lưu khóa, payload hash và kết quả xử lý.
- Cùng khóa, cùng payload: trả lại kết quả đã lưu, không lặp tác dụng phụ.
- Cùng khóa, khác payload: trả `409 IDEMPOTENCY_KEY_CONFLICT`, không thực hiện tác dụng phụ mới.
- Áp dụng unique constraint tại nơi lưu dữ liệu, không chỉ kiểm tra bằng code trước khi ghi.
- Hậu tố `v1` chỉ tăng khi có một **tác dụng nghiệp vụ mới có chủ đích**. Trong demo, mọi khóa luôn là `v1`; retry do timeout/lỗi tạm thời **không** được đổi phiên bản.
- Thiếu header `Idempotency-Key` khi tạo Order: trả `400 Bad Request`.

#### Bảng quy tắc khóa

| Lệnh/sự kiện | Bên sinh khóa | Công thức / quy tắc | Nơi lưu và ràng buộc duy nhất | Cùng khóa, cùng payload | Cùng khóa, khác payload |
|---|---|---|---|---|---|
| Tạo Order | Client | UUID ngẫu nhiên cho một yêu cầu đặt hàng logic; retry gửi lại đúng khóa | Order DB: unique theo scope đã duyệt*; lưu payload hash và response ban đầu | Trả cùng `orderId` và response đã lưu | `409 IDEMPOTENCY_KEY_CONFLICT` |
| Giữ hàng | Order Service | `reserve:{orderId}:v1` | Inventory DB: unique theo `idempotencyKey`; unique reservation theo Order | Trả lại reservation đã lưu | Từ chối, không đổi tồn kho |
| Thu tiền | Order Service | Khóa theo Attempt; đề xuất `payment:capture:{orderId}:{attemptId}:v1` | Payment DB: unique theo `idempotencyKey`; tối đa một tác dụng thu tiền thành công cho cả Order | Trả lại `paymentId` và kết quả đã lưu | Từ chối, không tạo capture mới |
| Giải phóng reservation | Order Service | `inventory:release:{orderId}:{reservationId}:v1` | Inventory DB: unique theo `idempotencyKey` và tác dụng release trên reservation | Trả lại kết quả release đã lưu | Từ chối, không cộng tồn kho lần hai |
| Hoàn tiền | Order Service | `payment:refund:{orderId}:{paymentId}:v1` | Payment DB: unique theo `idempotencyKey` và tác dụng refund trên payment | Trả lại `refundId` và kết quả đã lưu | Từ chối, không tạo refund mới |
| Tạo Outbox event | Service sở hữu trạng thái | UUID sinh một lần khi ghi event | Outbox DB: `UNIQUE(eventId)` | Giữ nguyên event khi publish lại | Cùng `eventId` nhưng payload hash khác: cách ly và cảnh báo, không xử lý payload thứ hai |
| Tiếp nhận event | Consumer | Dùng nguyên `eventId` từ producer | Inbox/processed-message store: `UNIQUE(consumerName, eventId)` | Bỏ qua xử lý nghiệp vụ đã hoàn tất | Ghi lỗi dữ liệu, không thực hiện tác dụng phụ từ payload xung đột |
| Gửi notification | Notification Service | `notification:{eventId}:{notificationType}:{channel}` | Notification DB: unique theo `eventId`, loại và kênh | Trả lại kết quả đã lưu, không tạo giao nhận mới | Từ chối xung đột và ghi lỗi |

* Phạm vi khóa tạo Order và cơ chế truyền danh tính thuộc thiết kế (Q-09); quyền thanh toán dựa trên danh tính đã xác thực. Replay trả response ban đầu; GET trả trạng thái hiện tại.

Cancel, Commit và hành động hoàn tác Commit nếu D-13 yêu cầu đều phải idempotent theo từng tác dụng, dùng lại định danh khi gửi lặp, lưu kết quả và phát hiện xung đột payload. Công thức khóa và ràng buộc triển khai thuộc thiết kế.

#### Giới hạn quan trọng của notification

Unique constraint chỉ ngăn tạo giao nhận logic trùng trong DB. Nếu tiến trình crash sau khi bên nhận đã gửi thông báo nhưng trước khi lưu kết quả, hệ thống có thể không biết thông báo đã gửi hay chưa. Để bảo đảm không gửi trùng ra hệ thống bên ngoài cần bên nhận hỗ trợ idempotency hoặc tra cứu giao nhận. Nếu demo không có, phải ghi rõ: hệ thống chống trùng ở lớp xử lý nội bộ, **không tuyên bố exactly-once** cho tác dụng phụ bên ngoài.

#### Tác động

- **Người 2:** khóa ổn định, payload hash, unique constraint, lưu kết quả, inbox/outbox.
- **Người 3:** retry cùng khóa, cùng khóa khác payload, duplicate message, duplicate publish, retry capture/release/refund, thiếu header khóa.

#### Truy vết

FR-01, FR-03, FR-06, FR-07, FR-08, FR-10, FR-11 · BR-03, BR-05, BR-08, BR-09, BR-11, BR-12 · EC-04, EC-07, EC-08, EC-09, EC-10 · UC-01 đến UC-06.

---

### D-03 – Chính sách retry và backoff

#### Bối cảnh

FR-11, FR-12, EC-09 yêu cầu retry có giới hạn, backoff, theo dõi trạng thái và cảnh báo. W1 chưa có số lần gửi tối đa hay khoảng cách giữa các lần.

#### Quyết định đề xuất

Giá trị áp dụng cho cấu hình demo, **cấu hình được** (xem D-08.4). "Tổng lần gửi" tính cả lần đầu. Chỉ retry lỗi tạm thời. Lịch truy vấn trong D-04 độc lập với số lần gửi lệnh.

| Thao tác | Tổng lần gửi tối đa | Backoff giữa các lần | Khi vượt ngưỡng |
|---|---|---|---|
| Reserve inventory | 5 | 1s, 2s, 4s, 8s | Tra cứu reservation theo khóa reserve. Nếu vẫn chưa rõ: Saga chờ xác minh, truy vấn nền mỗi 30 giây, **không gọi capture** khi chưa xác nhận `RESERVED`. Nếu Order hết hạn trong lúc chờ thì xử lý theo D-01.5 và D-06 |
| Capture payment | 5 lần gửi cùng khóa cho một Attempt | 1s, 2s, 4s, 8s | Tra cứu payment. Nếu vẫn `UNKNOWN`: payment ở `UNKNOWN`, **bắt đầu lịch đối soát D-04**; không tạo khóa capture mới. `RECONCILIATION_REQUIRED` chỉ xảy ra khi D-04 cạn |
| Release reservation | 5 | 1s, 2s, 4s, 8s | Lưu bước release chưa hoàn tất, cảnh báo, retry nền mỗi 60 giây (xem D-03.2 về trạng thái Order) |
| Refund payment | 5 | 1s, 2s, 4s, 8s | Lưu refund chưa hoàn tất, Saga ở trạng thái compensation lỗi, cảnh báo, retry nền mỗi 60 giây cho lỗi tạm thời; kết quả chưa rõ thì đối soát; FAILED bền vững chuyển Q-02 |
| Publish Outbox | 8 | 1s, 2s, 4s, 8s, 16s, 32s, 60s | Giữ event chưa xác nhận, cảnh báo, tiếp tục thử mỗi 60 giây; không xóa event |
| Xử lý notification | 8 | 1s, 2s, 4s, 8s, 16s, 32s, 60s | Giữ ở trạng thái chờ gửi lại, tiếp tục retry nền mỗi 60 giây để tự phục hồi khi Notification Service sống lại (EC-10), cảnh báo; không đổi Order status. message độc hoặc payload xung đột được cách ly theo D-10 |

**D-03.1. Điều kiện retry.**

- Retry tự động: lỗi kết nối, HTTP 5xx hoặc lỗi tạm thời tương đương khi đủ bằng chứng cho phép gửi lại, xung đột lock có thể thử lại mà không đổi ý nghĩa nghiệp vụ.
- Không retry tự động: request không hợp lệ, thiếu trường bắt buộc, cùng khóa khác payload, lỗi nghiệp vụ xác định (ví dụ không đủ tồn kho).
- Sau timeout của lệnh có thể đã tạo tác dụng phụ: ưu tiên truy vấn trạng thái. Chỉ gửi lại **cùng khóa** khi chính sách cho phép và lệnh vẫn hợp lệ theo nhánh nghiệp vụ. Không suy luận lệnh thất bại chỉ vì không có phản hồi.

**D-03.2. Trạng thái Order khi compensation lỗi.**

- Nhánh thất bại đi qua `PENDING → COMPENSATING → COMPENSATION_FAILED → COMPENSATING → FAILED` nếu gặp lỗi rồi phục hồi. Chỉ retry lỗi tạm thời; giữ nghĩa vụ chưa giải quyết khi cần can thiệp.
- Nhánh hết hạn: Order **giữ `EXPIRING`** (để không mất thông tin đang xử lý hết hạn); trạng thái lỗi nằm ở Saga (`COMPENSATION_FAILED`). Order chỉ sang `EXPIRED` khi đủ điều kiện D-06.2.

**D-03.3. Độ bền.** Bộ đếm retry, thời điểm thử kế tiếp và trạng thái vượt ngưỡng phải lưu bền vững để tiếp tục sau khi service restart.

#### Tác động

- **Người 2:** bộ đếm retry bền vững, lịch backoff cấu hình được, retry nền.
- **Người 3:** kiểm thử số lần gửi chính xác, khóa không đổi qua retry, trạng thái khi vượt ngưỡng, phục hồi sau restart.

#### Truy vết

FR-06, FR-07, FR-08, FR-11, FR-12, FR-13 · BR-03, BR-07, BR-08, BR-10, BR-11 · EC-03, EC-04, EC-05, EC-06, EC-08, EC-09, EC-10, EC-11.

---

### D-04 – Đối soát payment `UNKNOWN`

#### Bối cảnh

EC-03, EC-05 cho thấy timeout có thể xảy ra dù payment đã được xử lý; BR-07 cấm xem timeout là thất bại. W1 chưa chốt tần suất query, thời gian tối đa và cách xử lý khi vẫn chưa rõ.

#### Quyết định đề xuất

Khi chưa xác minh được kết quả của Capture đã gửi, bắt đầu đối soát; áp dụng cùng nguyên tắc cho Refund chưa rõ hoặc thao tác `IN_PROGRESS`:

1. Lưu kết quả chưa rõ hoặc IN_PROGRESS cho đúng Attempt/Refund, giữ nguyên khóa thao tác đã gửi.
2. Bắt đầu lịch đối soát bền vững; lưu `unknownSince`, số lần query và thời điểm query kế tiếp.
3. Đối soát chỉ **truy vấn**, không gửi lại capture bằng khóa mới.

| Giai đoạn | Tần suất | Số lần tối đa |
|---|---|---|
| 60 giây đầu kể từ khi vào `UNKNOWN` | Mỗi 5 giây | 12 |
| Sau 60 giây đến hết 10 phút | Mỗi 30 giây | 18 |
| **Tổng** | Tối đa 10 phút | **30 lần query** |

Query timeout cũng tính là một lần. Lịch tính theo UTC, lưu bền vững và tiếp tục sau restart.

**D-04.1. Kết quả đối soát.**

- Xác minh được `SUCCEEDED`: lưu kết quả; Capture theo D-01/D-04.3, Refund dùng làm bằng chứng hoàn tất theo D-05.
- Xác minh được `FAILED`: áp dụng BR-04 cho thất bại của Capture và D-05.3 cho Refund.
- Hết cửa sổ 10 phút hoặc chạm giới hạn 30 lượt mà kết quả vẫn chưa xác định: Saga chuyển `RECONCILIATION_REQUIRED`, phát cảnh báo.

**D-04.2. Khi đã `RECONCILIATION_REQUIRED`.**

- Không tự đổi payment thành `FAILED`; không release reservation; không hoàn tiền; không chốt `EXPIRED` chỉ vì TTL đã qua.
- Tiếp tục **truy vấn nền mỗi 5 phút** (không tính vào 30 lần) và cho phép xử lý thủ công (xem Q-02).
- Ghi nhận đánh đổi: reservation tiếp tục bị giữ cho đến khi xác minh. Đây là hệ quả có chủ đích của BR-07 (không giải phóng mù quáng) và phải được cảnh báo.
- Không tự gia hạn `expireAt`.

**D-04.3. Quan hệ với TTL.** Nếu Order còn `PENDING` và đã quá `expireAt` trong lúc payment `UNKNOWN`, Order giữ `PENDING` (không claim). Sau khi xác minh:

- `SUCCEEDED` khi DB clock tại lúc phân xử đã đến hoặc vượt `expireAt`: Order Service không `CONFIRMED` (D-01.1); TTL Worker claim như thường; tiền được hoàn theo D-05 (D-01.4).
- `FAILED`: chỉ cạnh tranh giữa các nhánh đủ điều kiện; nếu đã xác minh không thu tiền và đủ điều kiện thử lại thì giữ PENDING khi còn hạn; các trường hợp khác theo DT-PAYMENT.

#### Tác động

- **Người 2:** API/command truy vấn payment theo `paymentId` hoặc khóa capture; lưu bộ đếm và lịch query bền vững; truy vấn nền sau khi cạn.
- **Người 3:** `UNKNOWN` kéo dài; thành công ở lần query cuối; thất bại; restart giữa lịch query; TTL đã quá hạn khi payment còn `UNKNOWN`; xác minh không có release/refund trong lúc `UNKNOWN`.

#### Truy vết

FR-05, FR-06, FR-11, FR-13, FR-14, FR-15 · BR-07, BR-10, BR-13 · EC-03, EC-05, EC-06, EC-11 · UC-03, UC-04, UC-06.

---

### D-05 – Hoàn tiền khi Order không thể xác nhận

#### Bối cảnh

FR-08 yêu cầu hoàn tiền khi tiền đã thu nhưng đơn không thể hoàn tất. EC-11 nêu payment thành công đến muộn sau `EXPIRED` không làm Order mở lại. W1 chưa xác định điều kiện kích hoạt, khóa refund và cách xử lý refund chưa rõ kết quả.

#### Quyết định đề xuất

**D-05.1. Điều kiện kích hoạt.** Chỉ gửi lệnh refund khi Payment Service đã xác minh payment `SUCCEEDED` **và** Order không thể được `CONFIRMED`, gồm:

- Order đã vào nhánh hết hạn và payment được xác minh thành công sau đó.
- Order đã `EXPIRED` nhưng phát hiện payment thực tế đã thu tiền.
- Payment đã thu tiền nhưng Order không thể xác nhận do nhánh nghiệp vụ khác (ví dụ thua cập nhật có điều kiện ở D-01).

Không gửi refund khi payment đang `UNKNOWN`; phải đối soát trước. Demo chỉ hoàn **toàn bộ** số tiền đã thu (hoàn một phần ngoài phạm vi).

**D-05.2. Khóa refund.** `payment:refund:{orderId}:{paymentId}:v1`. Retry dùng cùng khóa; không sinh khóa mới vì timeout hoặc lỗi tạm thời.

**D-05.3. Kết quả refund.**

- Chỉ coi refund hoàn tất khi Payment Service xác minh và lưu bền vững refund thành công.
- Refund timeout: truy vấn theo `paymentId` hoặc khóa refund theo lịch giống D-04 trước khi kết luận.
- Refund `UNKNOWN` hoặc `IN_PROGRESS`: tiếp tục đối soát, không sinh khóa mới.
- Refund `FAILED` đã xác minh và lưu bền vững: chuyển sang yêu cầu can thiệp thủ công, lưu nguyên nhân, bằng chứng, trạng thái và audit. Không tự retry kết quả đã lưu hoặc đổi sang khóa v2. Nghĩa vụ Refund vẫn chưa hoàn tất.
- Lỗi tạm thời: retry theo D-03; vượt ngưỡng thì ghi nhận compensation chưa hoàn tất, cảnh báo, retry nền mỗi 60 giây.

**D-05.4. Hai trường hợp phân biệt.**

| Trường hợp | Quy tắc |
|---|---|
| Payment đã được xác minh `SUCCEEDED` khi Order đang `EXPIRING` | Refund phải hoàn tất và được xác minh **trước khi** chốt `EXPIRED` (D-06.2). |
| Payment thành công chỉ được phát hiện sau khi Order đã `EXPIRED` | Order giữ `EXPIRED`, không mở lại. Chuyển Saga `COMPLETED → COMPENSATING` chỉ cho Refund muộn; không chạy Reserve/Capture và không phát thêm sự kiện kết thúc Order. Chỉ trở lại `COMPLETED` khi Refund được xác minh hoàn tất. |

#### Tác động

- **Người 2:** refund idempotent; tra cứu trạng thái refund; theo dõi refund chưa hoàn tất.
- **Người 3:** late payment sau `EXPIRED`; refund timeout, duplicate, `UNKNOWN`; retry sau khi vượt ngưỡng.

#### Truy vết

FR-08, FR-12, FR-13, FR-14, FR-15 · BR-07, BR-08, BR-13 · EC-03, EC-05, EC-09, EC-11 · UC-04, UC-06.

---

### D-06 – TTL và cơ chế claim Order hết hạn

#### Bối cảnh

BR-13.1 đã đề xuất TTL 15 phút. BR-13.2 và EC-11 yêu cầu claim đơn quá hạn để ngăn nhiều worker cùng xử lý. W1 chưa chốt chu kỳ quét và cách phục hồi sau crash.

#### Quyết định đề xuất

| Thuộc tính | Giá trị / quy tắc |
|---|---|
| TTL mặc định | 15 phút (cấu hình được) |
| Công thức | `expireAt = createdAt + TTL` |
| Mốc hết hạn | DB clock tại lúc phân xử đã đến hoặc vượt `expireAt` (đồng hồ DB, UTC) |
| Chu kỳ quét | Mỗi 5 giây |
| Trạng thái trước / sau claim | `PENDING` / `EXPIRING` |
| Lease claim | 30 giây, gia hạn khi worker còn đang xử lý |
| Dữ liệu lưu | `createdAt`, `expireAt`, `claimedAt`, `claimToken`, `leaseUntil` (UTC) |
| Retry tạo đơn | Không tự động gia hạn TTL |

**D-06.1. Quy trình claim.**

1. Worker tìm Order `PENDING` đã đến `expireAt`.
2. Nếu payment `UNKNOWN`: không claim. Nếu **reservation chưa xác minh**: vẫn được claim, nhưng phải áp dụng D-01.5 trước khi chốt. Capture `IN_PROGRESS` cho phép claim nhưng chặn bù trừ không an toàn và chặn chốt.
3. Worker thực hiện cập nhật có điều kiện `PENDING -> EXPIRING` như D-01.2.
4. Chỉ worker cập nhật thành công mới xử lý tiếp. Các bước compensation chạy như bước Saga bền vững (không phụ thuộc bộ nhớ của worker).
5. Trong lúc xử lý, worker gia hạn `leaseUntil` (ví dụ mỗi 10 giây).
6. Worker cũng quét Order `EXPIRING` có lease đã hết theo DB clock tại lúc phân xử. Worker tiếp quản chỉ khi claim lại thành công bằng thao tác nguyên tử, sau đó đọc lại trạng thái Order, Saga, Payment, Reservation và không lặp tác dụng phụ đã hoàn tất.
7. Idempotency bảo vệ tác dụng ở dịch vụ đích. Worker mất lease/token không được ghi kết quả hoặc chốt Order bằng claim cũ.

**Guard trước bù trừ.** Claim chỉ cấp quyền xử lý nhánh. Trước Release, Cancel hoặc Refund, xác minh nghĩa vụ Capture, kể cả lệnh đã cấp quyền nhưng chưa rõ đã gửi. Với Capture UNKNOWN hoặc IN_PROGRESS, đối soát; không gửi lệnh bù trừ. Nếu Commit chưa rõ, giữ nghĩa vụ tồn kho mở và chặn thao tác làm thay đổi tồn kho đến khi có bằng chứng theo D-13. Refund chỉ áp dụng cho Capture SUCCEEDED đã xác minh trong nhánh có nghĩa vụ hoàn tiền. GET 404 không chứng minh Reserve không thể đến muộn; dùng guard bền vững khi áp dụng.

**D-06.2. Điều kiện chốt `EXPIRED`.** Chỉ chốt khi đồng thời:

1. Order đã quá hạn và không được `CONFIRMED`.
2. Capture và Refund liên quan không còn `UNKNOWN` hoặc `IN_PROGRESS`.
3. Đã xác minh tồn kho an toàn, gồm giải phóng reservation, bằng chứng Cancel guard khi Reserve có thể đến muộn và bằng chứng xử lý Commit nếu áp dụng.
4. Nếu payment đã xác minh `SUCCEEDED` thì refund theo D-05 đã được xác minh hoàn tất.
5. Trạng thái Order và event `OrderExpired` được lưu bền vững (cùng transaction với Outbox).

Nếu chưa đủ, Order giữ `EXPIRING`, tiếp tục theo dõi và phân loại lỗi: retry lỗi tạm thời đủ điều kiện, đối soát kết quả chưa rõ, chuyển xử lý lỗi cuối; không tuyên bố hoàn tất.

#### Tác động

- **Người 2:** worker quét lại, claim nguyên tử, lease có gia hạn, phục hồi các bước chưa hoàn tất.
- **Người 3:** hai worker cùng claim; worker crash sau claim; lease hết hạn và tiếp quản; TTL khi payment `UNKNOWN`; TTL khi reserve chưa xác minh.

#### Truy vết

FR-13, FR-14, FR-15 · BR-10, BR-12, BR-13 · EC-04, EC-06, EC-11 · UC-06.

---

### D-07 – API tạo đơn đồng bộ hay bất đồng bộ

#### Bối cảnh

UC-01 yêu cầu tạo Order, khởi tạo Saga và trả Order ID/trạng thái ban đầu. W1 chưa chốt API có chờ toàn bộ Saga hay không.

#### Quyết định đề xuất: `POST` chỉ xác nhận đã tiếp nhận bền vững; client truy vấn trạng thái riêng.

**D-07.1. Tạo Order.** `POST /api/v1/orders`

- Header bắt buộc: `Idempotency-Key: <client-generated-key>`. Thiếu header: `400`.
- Request tối thiểu gồm sản phẩm và số lượng; schema chi tiết thuộc đợt đồng bộ API/Event Contract.
- Chỉ trả `202 Accepted` **sau khi** Order, Saga và kết quả idempotency đã được lưu bền vững.

```json
{
  "orderId": "<order-id>",
  "status": "PENDING",
  "createdAt": "<UTC timestamp>",
  "expireAt": "<UTC timestamp>",
  "statusUrl": "/api/v1/orders/<order-id>"
}
```

Header đề xuất: `Location: /api/v1/orders/{orderId}`, `Retry-After: 1`.

`202` chỉ nghĩa là hệ thống đã tiếp nhận yêu cầu, **không** nghĩa là đã thanh toán hay xác nhận.

**D-07.2. Theo dõi trạng thái.** `GET /api/v1/orders/{orderId}` chỉ đọc, không tạo tác dụng phụ nghiệp vụ.

| Mã | Ý nghĩa |
|---|---|
| `200 OK` | Order tồn tại |
| `202 Accepted` | Tạo đơn đã được tiếp nhận (cả khi gửi lại cùng khóa, cùng payload) |
| `400 Bad Request` | Request không hợp lệ hoặc thiếu `Idempotency-Key` |
| `404 Not Found` | Không tìm thấy Order |
| `409 Conflict` | Cùng `Idempotency-Key` nhưng payload khác |
| `5xx` | Lỗi hệ thống, yêu cầu chưa được xác nhận đã lưu bền vững |

Nếu `POST` gặp lỗi mạng và client không biết server đã tiếp nhận hay chưa, client phải retry với **cùng** `Idempotency-Key`.

#### Tác động

- **Người 2:** API trạng thái Order; lưu kết quả của yêu cầu idempotent.
- **Người 3:** kiểm thử `202`, duplicate POST, cùng khóa khác payload, thiếu header, `GET` không có side effect, retry sau lỗi mạng.

#### Truy vết

FR-01, FR-02, FR-10, FR-14 · BR-09, BR-11, BR-12 · EC-06, EC-07 · UC-01, UC-05, UC-06.

---

### D-08 – Fault injection phục vụ demo và kiểm thử

#### Bối cảnh

EC-03 đến EC-11 yêu cầu kiểm thử timeout, duplicate message, crash, Outbox publisher lỗi, compensation lỗi và Notification ngừng hoạt động. W1 chưa có quy ước thống nhất để tái tạo các tình huống này.

#### Quyết định đề xuất

Fault injection chỉ hoạt động trong profile demo/test. Mặc định `FAULT_INJECTION_ENABLED=false`; không bật ở môi trường production.

**D-08.1. Các chế độ lỗi.**

| Chế độ | Ý nghĩa |
|---|---|
| `NONE` | Không chèn lỗi |
| `FAIL` | Trả lỗi tạm thời tại operation được chọn |
| `TIMEOUT` | Trì hoãn phản hồi quá thời gian chờ của client |
| `DUPLICATE` | Phát lại cùng command/event với cùng định danh |
| `CRASH` | Dừng xử lý tại điểm crash được cấu hình |

**D-08.2. Cấu hình fault.**

| Trường | Ý nghĩa |
|---|---|
| `service` | `order`, `inventory`, `payment` hoặc `notification` (`order` gồm Outbox publisher và TTL Worker) |
| `mode` | Một trong các chế độ D-08.1 |
| `targetOperation` | Tên command hoặc consumer cần chèn lỗi |
| `occurrences` | Số lần chèn lỗi còn lại, số nguyên dương; giảm sau mỗi lần áp dụng |
| `effectTiming` | `BEFORE_EFFECT` hoặc `AFTER_EFFECT` (side effect đã commit hay chưa) |
| `delayMs` | Độ trễ cho `TIMEOUT`; mặc định 3000 ms |
| `duplicateCount` | Tổng số bản sao được phát; mặc định 2 |
| `crashPoint` | `BEFORE_COMMIT`, `AFTER_COMMIT_BEFORE_RESPONSE`, `AFTER_PUBLISH_BEFORE_MARK`, `AFTER_CLAIM_BEFORE_RELEASE` |

**D-08.3. Quy tắc từng chế độ.**

- `FAIL`: mặc định `effectTiming=BEFORE_EFFECT` (lỗi xảy ra trước side effect).
- `TIMEOUT`: mặc định `effectTiming=AFTER_EFFECT` (side effect **đã commit** nhưng phản hồi bị trễ), vì đây là tình huống nguy hiểm của EC-03/EC-05. Test phải kiểm tra query hoặc retry idempotent.
- `DUPLICATE`: giữ nguyên `eventId`/`commandId`; không sinh định danh mới để mô phỏng cùng một thông điệp.
- `CRASH`: tiến trình dừng đúng điểm cấu hình; test harness khởi động lại service để kiểm tra recovery.
- Sau mỗi test, cấu hình fault phải được reset để không ảnh hưởng test kế tiếp.

**D-08.4. Cấu hình rút ngắn thời gian cho test.** TTL, chu kỳ quét, lease, backoff và lịch đối soát phải cấu hình được (ví dụ TTL 30 giây, backoff 100 ms) hoặc dùng đồng hồ giả, để kiểm thử không phải chờ 15 phút thật. Giá trị mặc định ở D-03, D-04, D-06 là giá trị demo, không hard-code.

Endpoint điều khiển fault (nếu có) là API nội bộ của profile test/demo, không phải API nghiệp vụ công khai; Người 2 xác nhận cách triển khai.

#### Tác động

- **Người 2:** cơ chế fault injectable; dừng/restart service tại điểm xác định; cấu hình thời gian rút ngắn.
- **Người 3:** thiết lập/reset fault tự động; xác minh side effect trước/sau crash; chạy lại cùng kịch bản nhiều lần.

#### Truy vết

FR-11, FR-12, FR-13, FR-14 · BR-08, BR-10, BR-11, BR-12 · EC-03 đến EC-11 · UC-02 đến UC-06.

---

### D-09 – HTTP Orchestration và RabbitMQ

Order/Saga gọi command và query nghiệp vụ của Inventory và Payment qua HTTP. Order ghi đúng một event kết thúc (`OrderConfirmed`, `OrderFailed` hoặc `OrderExpired`) cùng transaction chuyển trạng thái. Publisher chuyển event đã commit từ Transactional Outbox sang RabbitMQ. Retry publish giữ nguyên eventId.

### D-10 – Durable Notification

Trong demo, thông báo sử dụng kênh nội bộ hoặc giả lập; không yêu cầu email, SMS hoặc nhà cung cấp thật. Notification Service sở hữu Inbox và Notification Task. Lưu cả hai trong một transaction rồi mới ACK. Cùng eventId và cùng payload không tạo Task thứ hai. Message lỗi hoặc eventId trùng với payload khác phải được cách ly bền vững và cảnh báo, không tạo Task từ payload lỗi. Task đã lưu tiếp tục retry và phục hồi sau restart. Notification không thay đổi Order đã kết thúc. Không cam kết exactly-once khi bên nhận không hỗ trợ idempotency.

### D-11 – Quyền thanh toán và trigger hybrid

Khách chọn phương thức, đăng nhập và đồng ý thanh toán khi đặt hàng. Hệ thống kiểm tra danh tính, quyền đối với Order và quyền thực hiện lần thanh toán trước khi cấp quyền cho tác dụng thu tiền. X-Client-Id hoặc customerId tự khai báo không chứng minh danh tính. BA không quy định JWT, Session, Spring Security hoặc User Database.

Create Order tiếp nhận bất đồng bộ. Saga tự khởi tạo Attempt đầu tiên khi Reserve đã xác minh và Order còn đủ điều kiện. Sau lỗi được phép thử lại, chỉ yêu cầu chủ động đã xác thực và được cấp quyền của khách mới có thể tạo Attempt mới. Technical Retry và recovery tiếp tục nghiệp vụ đã cấp quyền, kể cả khi phiên người dùng hết hiệu lực. API Contract sẽ đặc tả cách Frontend lấy kết quả và hiển thị khả năng thanh toán lại hoặc trạng thái đang xử lý/đối soát.

### D-12 – Một nghĩa vụ thanh toán, nhiều Attempt

Mỗi Attempt có định danh riêng, khóa ổn định và kết quả cuối lưu bền vững. Retry kỹ thuật dùng định danh cũ; một Attempt FAILED không bị ghi đè thành Attempt mới. Hai yêu cầu tạo Attempt cạnh tranh phải được phân xử nguyên tử, đồng thời dịch vụ thu tiền bảo đảm tối đa một lần thu thành công cho toàn Order. Payment tự xác minh điều kiện và số dư từ nguồn đáng tin cậy; dữ liệu amount, currency hoặc số dư tự khai báo không là căn cứ thu tiền. Refund toàn phần liên kết đúng Capture thành công.

Attempt đầu theo D-11. Cấp quyền Attempt tại thời điểm phân xử theo D-01.5; PENDING riêng lẻ không đủ nếu DB clock đã đến hạn. Attempt đã được cấp quyền nhưng chưa rõ đã gửi phải được giữ như nghĩa vụ mở, không thay bằng Attempt mới. Chỉ cho phép Attempt tiếp theo nếu Order PENDING còn hạn, giữ hàng đã xác minh và được bảo vệ, chưa có Capture thành công, và kết quả trước đã xác minh không thu tiền với lỗi được phép thử lại. Không đủ số dư là ví dụ. UNKNOWN hoặc IN_PROGRESS chặn Attempt mới; tiếp tục đối soát hoặc retry kỹ thuật cùng khóa nếu đủ điều kiện. Xem DT-PAYMENT.

### D-13 – Inventory Commit

RESERVED là giữ tạm, COMMITTED là cam kết bán, RELEASED là đã trả phần giữ, REJECTED là từ chối Reserve. Commit idempotent và không bán vượt tồn kho. Release/Cancel thông thường không được trả hàng COMMITTED về khả dụng. Với Order CONFIRMED đang chờ Commit, nếu thiết kế cho phép, phải bảo vệ cả Reservation còn RESERVED trước yêu cầu đến muộn. Hoàn tác Commit trước khi Order kết thúc, nếu cần, phải là nghiệp vụ riêng có điều kiện và bằng chứng. Giao hàng, đổi trả và quản lý kho đầy đủ nằm ngoài phạm vi.

| Phương án cần phân tích ở Phase 2 | Rủi ro cần giải quyết |
|---|---|
| A. Reserve → Capture → Commit → Confirm | Commit thành công nhưng Confirm thua TTL hoặc claim khác. Thiết kế hoàn tác Commit có kiểm soát và xử lý Refund trước khi chốt nhánh tương ứng. |
| B. Reserve → Capture → Confirm → Commit | Order giữ CONFIRMED nếu Commit lỗi, chưa rõ hoặc chậm. Bảo vệ phần giữ, phục hồi Commit và giữ Saga mở. |

Cả hai phương án phải chứng minh guard TTL theo DB clock, phân xử cạnh tranh, phục hồi sau crash, idempotency, compensation, xử lý Reserve/Release/Cancel đến muộn, Cancel guard và tính bất biến của Order cuối. Phase 2 phải xác định thời điểm OrderConfirmed, duy trì ghi Outbox cùng chuyển trạng thái như D-09, và chỉ hoàn tất Saga khi nghĩa vụ Commit đã được xác minh.

### D-14 – Manual Reconciliation

Demo gồm tra cứu Order/Saga, Payment/Refund/Reservation liên quan, cảnh báo, Audit Log, Recovery Runbook, lưu bằng chứng và kết quả xử lý. Runbook phải nêu cách xác minh, quyền hạn, bằng chứng, chuyển cấp và điều kiện xác nhận thành công. Thiết kế sẽ xác định thao tác cụ thể của Operator; sửa tùy tiện trạng thái hoặc xây dựng hệ thống quản trị tài chính đầy đủ nằm ngoài phạm vi.

Vượt ngưỡng hoặc không thể tự phục hồi an toàn phải giữ nghĩa vụ mở. Không đánh dấu Refund thành công, đổi Refund key hoặc chốt FAILED/EXPIRED khi còn nghĩa vụ. Refund muộn sau EXPIRED theo D-05.4.

## 3. Decision register

| ID | Chủ đề | Trạng thái |
|---|---|---|
| Q-01 | Capture trước hạn, xác minh sau hạn | Chốt D-01.1 và D-01.4 theo DB clock |
| Q-02 | Can thiệp thủ công | Chốt phạm vi demo theo D-14. Thiết kế còn phải chốt quyền cụ thể, bằng chứng, chuyển cấp và thao tác phục hồi trong Runbook |
| Q-03 | Giữ Reservation khi Capture UNKNOWN | Chốt tiếp tục đối soát, cảnh báo, không claim hoặc gia hạn TTL theo D-04 |
| Q-04 | Retention và cửa sổ replay | Chờ quyết định theo NFR-10, không dọn nghĩa vụ chưa giải quyết |
| Q-05 | Quy trình và thời gian Change Request | Chờ thống nhất theo NFR-11 |
| Q-06 | Quy mô tải và ngưỡng hiệu năng | Chờ thống nhất theo NFR-09b |
| Q-07 | Saga sau Capture muộn | Chốt chỉ mở lại Saga để Refund, Order giữ EXPIRED theo D-05.4 |
| Q-08 | Phạm vi Refund | Chốt hoàn toàn phần trong demo, không tạo thế hệ Refund tự động |
| Q-09 | Authentication và Authorization | Chốt bắt buộc đăng nhập và kiểm quyền thanh toán theo D-11. Cơ chế xác thực, truyền danh tính và scope idempotency thuộc thiết kế |
| Q-10 | Trigger và Payment Attempt | Chốt trigger hybrid, Retry chủ động và một nghĩa vụ với nhiều Attempt theo D-11/D-12. Contract, phân loại lỗi chi tiết và cơ chế phân xử thuộc thiết kế |
| Q-11 | Notification channel | Chốt kênh nội bộ hoặc giả lập; cách hiển thị và cơ chế mô phỏng theo thiết kế D-10 |
| Q-12 | Inventory Commit | Chốt RESERVED, COMMITTED, RELEASED, REJECTED theo D-13. Phase 2 phân tích thứ tự Confirm/Commit và điều kiện phục hồi, chưa chọn phương án |
| Q-13 | Uptime và MTTR | Chờ xác nhận có mục tiêu nghiệm thu hay không theo phần 7 của tài liệu NFR |

TTL, lease, chu kỳ quét, retry, backoff, polling và retention phải cấu hình được. Giá trị D-03, D-04 và D-06 là giá trị tham chiếu demo. Đề xuất kỹ thuật cho Cancel là tái sử dụng lịch lỗi tạm thời của Release để giữ một chính sách vận hành nhất quán; xác minh vẫn dựa trên bằng chứng guard, không dựa trên hết lượt gửi.

| Quyết định được cung cấp | Quy tắc thiết kế |
|---|---|
| ADR-SYNC-01 | D-01 |
| ADR-SYNC-02, ADR-SYNC-03 | D-01, D-04, D-06 |
| ADR-SYNC-04 | D-01.5, D-06 |
| ADR-SYNC-05 | D-03.2, D-06 |
| ADR-SYNC-06, ADR-SYNC-07, ADR-SYNC-08 | D-05, Q-02 |
| ADR-SYNC-09 | D-09 |
| ADR-SYNC-10, ADR-SYNC-11 | D-03, D-04, D-06, Q-04 đến Q-06 |
| ADR-SYNC-12 | D-02, D-10 |

| ADR bổ sung | Quy tắc thiết kế |
|---|---|
| ADR-SYNC-13 | D-12, DT-PAYMENT |
| ADR-SYNC-14 | D-11, Q-09 |
| ADR-SYNC-15 | D-07, D-11 |
| ADR-SYNC-16 | D-02, D-12 |
| ADR-SYNC-17 | D-13, Q-12, DT-INVENTORY |
| ADR-SYNC-18 | D-14, Q-02, DT-RECOVERY |
| ADR-SYNC-19 | D-10, Q-11 |

## Bảng quyết định

### DT-PAYMENT

| Attempt hoặc điều kiện | Order và quyền | Hành động | Tồn kho và Refund |
|---|---|---|---|
| NOT_STARTED | PENDING còn TTL, Reserve đã xác minh và hàng được bảo vệ, đã xác thực/kiểm quyền và có đồng ý ban đầu | Saga tự tạo Attempt đầu | Giữ Reservation; chưa Refund |
| Yêu cầu mới thiếu đăng nhập hoặc quyền | Bất kể TTL | Từ chối tạo Attempt | Không thay đổi nghĩa vụ; recovery đã cấp quyền vẫn hoạt động |
| IN_PROGRESS | PENDING còn TTL hoặc đến hạn | Chặn Attempt mới; đối soát hoặc retry kỹ thuật hợp lệ cùng khóa. Đến hạn có thể claim EXPIRING | Giữ hàng khi nghĩa vụ còn chưa rõ; chưa Release, Cancel, Refund hoặc chốt |
| UNKNOWN | PENDING bất kể TTL; hoặc EXPIRING đã claim | Chặn Attempt mới và claim hết hạn mới; đối soát/cảnh báo | Giữ hàng; chưa Release, Cancel, Refund hoặc chốt |
| FAILED đã xác minh không thu, lỗi được phép thử lại | PENDING còn TTL, Reservation đã xác minh và được bảo vệ | Giữ PENDING; chỉ yêu cầu chủ động đủ quyền mới được tranh quyền tạo Attempt | Giữ hàng; không Refund, không gia hạn |
| FAILED đã xác minh không thu, lỗi không thể tiếp tục | PENDING | Claim nhánh đủ điều kiện theo D-01/D-06; không tạo Attempt | Xử lý tồn kho khi an toàn; không Refund khoản chưa thu |
| NOT_STARTED hoặc FAILED có thể thử lại | PENDING và đến hạn, đã xác minh không còn nghĩa vụ Capture chưa rõ | Không tạo Attempt, xử lý TTL theo D-06 | Giải phóng có bằng chứng an toàn; không Refund khoản chưa thu |
| SUCCEEDED đã xác minh | PENDING còn TTL và đủ guard | Đánh giá Confirm/Commit theo D-01 và D-13; chặn Attempt mới | Bảo vệ hàng cho Order; chưa Refund nếu đang đi nhánh thành công |
| SUCCEEDED đã xác minh | PENDING và đến hạn | Không Confirm; claim EXPIRING khi đủ guard, rồi xử lý theo UC-06 | Refund toàn phần đúng Capture sau khi nhánh hết hạn giành quyền; xử lý tồn kho theo guard |
| SUCCEEDED đã xác minh | CONFIRMED, kể cả sau hạn | Giữ CONFIRMED, phục hồi Commit nếu còn nghĩa vụ | TTL không cấp quyền Refund, Release hoặc Cancel |
| SUCCEEDED đã xác minh | EXPIRING | Giữ nhánh hết hạn, áp dụng UC-06 | Refund bắt buộc và xử lý tồn kho trước khi chốt |
| SUCCEEDED đã xác minh | COMPENSATING hoặc COMPENSATION_FAILED | Theo nhánh thất bại UC-04, phục hồi claim hợp lệ nếu cần | Xử lý Refund và tồn kho theo nghĩa vụ nhánh |
| SUCCEEDED đã xác minh | EXPIRED, có Refund muộn chưa hoàn tất | Chỉ mở lại Saga theo D-05.4 hoặc tiếp tục Saga đã mở | Refund đúng Capture và khóa cũ nếu đã cấp; giữ Order và tồn kho, không phát lại OrderExpired |
| SUCCEEDED phát hiện muộn | FAILED | Giữ trạng thái cuối; ghi nhận tình huống cần đặc tả ở Phase 2 | ADR-SYNC-06 chỉ áp dụng EXPIRED |
| NOT_STARTED hoặc FAILED được thử lại | PENDING còn TTL nhưng Reservation chưa xác minh hoặc hàng chưa được bảo vệ | Chặn cấp quyền; xác minh hoặc xử lý nhánh đủ điều kiện | Không thu tiền hay giải phóng dựa trên giả định |
| Hai yêu cầu mới đủ điều kiện | PENDING còn TTL, khách đã xác thực và đủ quyền | Phân xử nguyên tử với nhau và với chuyển nhánh; tối đa một yêu cầu được cấp Attempt | Yêu cầu thua không tạo tác dụng thu tiền |
| Yêu cầu Attempt mới | Order đã rời PENDING | Từ chối; tiếp tục nghĩa vụ đã có theo nhánh hiện hành | Không tạo Capture mới |

### DT-INVENTORY

| Kết quả hoặc cạnh tranh | Bằng chứng cần có | Hành vi mong đợi |
|---|---|---|
| Reserve thành công / thất bại | RESERVED / REJECTED đã lưu | Giữ đúng lượng hoặc không đổi tồn; chỉ tiếp tục sang thanh toán khi đủ điều kiện |
| Reserve timeout | Định danh lệnh ổn định | Đối soát; GET 404 không đủ để chốt. Khi bù trừ an toàn, yêu cầu guard nếu Reserve có thể đến muộn |
| Cancel đến trước Reserve | Guard đã lưu khi chưa giữ hàng | Reserve muộn không giữ hàng |
| Reserve đến trước Cancel | Reservation của đúng Order và guard | Giải phóng đúng một lần và chặn lần Reserve đến muộn nếu chưa có nghĩa vụ bán cần bảo vệ |
| Commit thành công | COMMITTED đã xác minh | Hàng vẫn không khả dụng; Saga chỉ hoàn tất khi mọi nghĩa vụ đã xong |
| Commit UNKNOWN | Chưa có kết quả xác minh | Đối soát cùng định danh; giữ hàng và Saga mở. Phase 2 thiết kế recovery theo phương án A/B |
| Commit trùng | Cùng định danh và payload | Replay kết quả, không cam kết hai lần hoặc đổi lượng khả dụng |
| Commit FAILED | Kết quả cuối đã xác minh, phân biệt với lỗi tạm thời hoặc UNKNOWN | Giữ nghĩa vụ mở nếu chưa có cách xử lý an toàn. Phase 2 đặc tả phục hồi hoặc bù trừ theo A/B; giữ nguyên CONFIRMED nếu đã xác nhận |
| Commit cạnh tranh Release/Cancel | Quyền và trạng thái có thể phân xử nhất quán | Không vừa cam kết vừa đưa cùng lượng hàng về khả dụng; Phase 2 đặc tả cơ chế phân xử |
| Hoàn tác Commit | Có quyền, nhánh đủ điều kiện và đúng lượng hàng cam kết | Nếu A/B cần, dùng hành động riêng idempotent, bảo vệ hàng của CONFIRMED, xác minh kết quả trước khi chốt bù trừ |
| Release trùng | Cùng tác dụng đã lưu | Trả lại kết quả đã lưu, không cộng tồn lần hai |
| Release hoặc Cancel đến muộn | COMMITTED hoặc Order CONFIRMED đang đợi Commit | Không giải phóng hàng; Phase 2 đặc tả guard và phân xử nếu Commit đang cạnh tranh |
| Hết TTL khi Commit đang xử lý | DB clock, Order và bằng chứng Commit hiện tại | Nếu còn PENDING, không Confirm từ lúc đến hạn. Nếu đã CONFIRMED hợp lệ, giữ trạng thái và phục hồi nghĩa vụ. Phase 2 thiết kế hoàn tác Commit riêng nếu cần, không chốt khi tồn kho chưa an toàn |

### DT-RECOVERY

| Điểm lỗi | Bằng chứng kiểm tra | Xử lý và kết quả |
|---|---|---|
| Crash trước cấp quyền | Chưa có quyền cho tác dụng | Đánh giá lại TTL, nhánh và quyền hiện tại; không dispatch dựa trên trạng thái cũ |
| Crash sau cấp quyền, chưa rõ đã gửi | Quyền và định danh đã có, thiếu bằng chứng xác định việc gửi | Xem nghĩa vụ còn mở và xác minh đích; chỉ tiếp tục cùng định danh khi đủ guard, không cấp Attempt khác |
| Crash sau gửi, trước lưu kết quả | Kết quả chưa rõ | Đối soát đích; chỉ retry cùng khóa khi an toàn |
| Crash trước/sau commit kết quả | Kết quả chưa commit / kết quả đã lưu | Trước commit đối soát; sau commit tiếp tục bước còn thiếu, không lặp tác dụng |
| Payment UNKNOWN | Attempt hiện hành và lịch đối soát | Giữ nghĩa vụ, không Attempt mới, không chốt dựa trên timeout |
| Refund FAILED đã xác minh | Kết quả bền vững và Capture liên kết | Cảnh báo, Audit Log, Operator theo Runbook; không retry tự động hay sinh khóa khác |
| Notification down | Event chưa tiếp nhận hoặc Task đã commit | Redelivery hoặc tiếp tục Task; Order giữ trạng thái |
| RabbitMQ down | Outbox chưa xác nhận phát | Giữ event và eventId, retry sau phục hồi |
| Duplicate event | Inbox có eventId và payload | Cùng payload không tạo Task; khác payload cách ly và cảnh báo |
| Stale worker | Token hoặc lease hết hiệu lực | Kết quả cũ không ghi đè, không chốt, không tạo event hay cấp quyền tác dụng mới |
| Manual Reconciliation | Nguồn xác minh, quyền Operator và audit | Lưu bằng chứng, kết quả và chuyển cấp khi cần; chỉ xác nhận xử lý khi đủ điều kiện Runbook |

## 4. Giả định cần Người 2 xác nhận khả thi

| ID | Giả định/đề xuất | Trạng thái |
|---|---|---|
| A-01 | Cập nhật Order và tạo Outbox record trong cùng transaction cục bộ của Order Service | Chờ xác nhận |
| A-02 | Payment Service truy vấn được trạng thái theo `paymentId` hoặc khóa capture ổn định | Chờ xác nhận |
| A-03 | Payment Service cung cấp kết quả capture và refund đã lưu bền vững | Chờ xác nhận |
| A-04 | Timestamp Payment phục vụ audit; DB clock quyết định điều kiện xác nhận | Đã chốt Q-01 |
| A-05 | Inventory hỗ trợ reserve/release idempotent và truy vấn trạng thái reservation | Chờ xác nhận |
| A-06 | Dùng được conditional update hoặc cơ chế nguyên tử tương đương để claim Order khỏi `PENDING` | Chờ xác nhận |
| A-07 | Lưu được lease/claim token để phục hồi khi TTL Worker crash | Chờ xác nhận |
| A-08 | Triển khai được Outbox publisher và consumer chống xử lý event trùng | Chờ xác nhận |
| A-09 | Lưu được bộ đếm retry và lịch đối soát bền vững qua restart | Chờ xác nhận |
| A-10 | Payment mock hỗ trợ capture, query, refund và các fault mode cần cho demo | Chờ xác nhận |
| A-11 | Bật/tắt được fault injection riêng trong profile demo/test | Chờ xác nhận |
| A-12 | Notification lưu được kết quả giao nhận; mức bảo đảm không gửi trùng ra ngoài phụ thuộc khả năng bên nhận | Chờ xác nhận |
| A-13 | Inventory lưu Cancel guard theo `orderId` và cung cấp bằng chứng chặn Reserve đến muộn | Chờ xác nhận |
| A-14 | Scope khóa và cơ chế truyền danh tính đã xác thực theo Q-09 | Cần đặc tả kỹ thuật |
| A-15 | Dùng một nguồn thời gian duy nhất (đồng hồ DB, UTC) trong conditional update; TTL, backoff, lease cấu hình được cho test | Chờ xác nhận |
| A-16 | Worker gia hạn được lease khi đang xử lý và quét được Order `EXPIRING` có lease hết hạn | Chờ xác nhận |

---

## 5. Giả định cần Người 3 xác nhận kiểm thử được

| ID | Giả định/đề xuất | Trạng thái |
|---|---|---|
| T-01 | Kiểm thử được hai conditional update cạnh tranh và chứng minh chỉ một nhánh thắng | Chờ xác nhận |
| T-02 | Cấu hình được TTL rút ngắn hoặc dùng đồng hồ giả để không phải chờ 15 phút thật | Chờ xác nhận |
| T-03 | Mô phỏng được payment `UNKNOWN` kéo dài và trả kết quả ở một lần query xác định | Chờ xác nhận |
| T-04 | Đếm chính xác số lần capture/refund/release ở service mock | Chờ xác nhận |
| T-05 | Dừng service ở các điểm crash và khởi động lại trong test harness | Chờ xác nhận |
| T-06 | Phát cùng event nhiều lần với cùng `eventId` để kiểm thử consumer idempotent | Chờ xác nhận |
| T-07 | Xác minh trạng thái Order, Saga, Payment, Reservation và Outbox sau mỗi kịch bản | Chờ xác nhận |
| T-08 | Xác minh retry/backoff mà không phụ thuộc thời gian chờ dài thực tế | Chờ xác nhận |
| T-09 | Kiểm thử Notification ngừng hoạt động rồi phục hồi mà không đổi trạng thái Order | Chờ xác nhận |
| T-10 | Xác minh không release hoặc refund trong khi payment còn `UNKNOWN` | Chờ xác nhận |
| T-11 | Kiểm thử reserve đang xử lý khi Order hết hạn, và Reserve đến muộn sau Cancel (D-01.5) | Chờ xác nhận |
| T-12 | Kiểm thử payment hoàn tất trước `expireAt` nhưng xác minh sau `expireAt`: kết quả phải theo D-01.4 | Chờ xác nhận |
| T-13 | Kiểm thử worker tiếp quản khi lease hết hạn và gia hạn lease khi còn xử lý | Chờ xác nhận |

---
