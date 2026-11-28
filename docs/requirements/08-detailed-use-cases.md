
# Detailed Use Cases — APP-08 Resilient Order Workflow

## 1. Mục đích và quy ước

Tài liệu mô tả luồng xử lý, điều kiện chuyển trạng thái, các nhánh ngoại lệ, dữ liệu cần ghi và sự kiện cần phát để Người 2 triển khai và Người 3 xây dựng test case.

Tài liệu liên quan:

- `01-business-requirements.md`
- `02-functional-requirements.md`
- `03-business-rules.md`
- `04-failure-scenarios.md`
- `05-use-cases.md`
- `06-design-decisions.md`
- `07-non-functional-requirements.md`

Tên trạng thái và sự kiện trong tài liệu là đề xuất, sẽ được chốt tại `09-state-machine.md` và `14-api-event-contract-draft.md`.

### 1.1. Quy ước trạng thái

**Order:** `PENDING`, `EXPIRING`, `COMPENSATING`, `COMPENSATION_FAILED`, `CONFIRMED`, `FAILED`, `EXPIRED`.

**Saga:** `đang chạy`, `COMPENSATION_FAILED`, `RECONCILING`, `RECONCILIATION_REQUIRED`, `hoàn tất`.

**Payment Attempt:** `NOT_STARTED`, `IN_PROGRESS`, `SUCCEEDED`, `FAILED`, `UNKNOWN`. Order có một nghĩa vụ thanh toán với nhiều Attempt theo D-12. Trạng thái refund phải được lưu riêng, không thay đổi kết quả capture đã xác minh.

**Reservation:** `RESERVED`, `COMMITTED`, `RELEASED`, `REJECTED`, `chưa xác minh`.

Quy tắc chung:

1. Ba nhánh cạnh tranh duy nhất từ `PENDING` là `PENDING → CONFIRMED`, `PENDING → COMPENSATING` và `PENDING → EXPIRING`. Các nhánh đều phải dùng conditional update; chỉ nhánh claim thành công được tiếp tục.
2. Nhánh thất bại phải claim `PENDING → COMPENSATING` trước khi kết thúc `FAILED`, kể cả trường hợp không cần release hoặc refund.
3. `RECONCILING` nghĩa là đang tự động đối soát theo lịch D-04. `RECONCILIATION_REQUIRED` chỉ dùng khi lịch đối soát đã cạn; tiến trình tiếp tục truy vấn nền mỗi 5 phút và cần theo dõi thủ công.
4. Bù trừ lỗi dùng `COMPENSATION_FAILED` theo D-03.2; Refund chưa rõ phải đối soát, Refund FAILED bền vững cần can thiệp theo D-05.3.
5. Điều kiện TTL dùng DB clock UTC tại thời điểm phân xử thực tế. Kiểm tra thời hạn như một phần của conditional update xác nhận theo D-01.1; Phase 2/4 xác định cách lấy thời điểm an toàn.
6. Khi Order chuyển trạng thái kết thúc và cần phát domain event, cập nhật Order và ghi Outbox trong cùng transaction.
7. Timeout không chứng minh rằng một lệnh chưa được thực hiện. Các lệnh retry phải sử dụng cùng khóa idempotency theo D-02.
8. `UNKNOWN` không phải trạng thái Order và không đồng nghĩa với Payment `FAILED`.
9. `expireAt` không được gia hạn khi retry, đối soát hoặc phục hồi.
10. Các bảng dưới đây ghi trạng thái trước → sau. `—` nghĩa là không đổi hoặc không áp dụng.

### 1.2. Phân loại sự kiện

- **Domain event:** biểu diễn kết quả nghiệp vụ đã được ghi bền vững, ví dụ `OrderConfirmed`, `OrderFailed`, `OrderExpired`.
- **Cảnh báo vận hành:** phục vụ giám sát, không phải domain event, ví dụ lỗi retry, message trùng, khóa idempotency xung đột hoặc công việc cần can thiệp.
- **Outbox:** domain event cần bảo đảm phát phải được ghi cùng transaction với thay đổi Order tương ứng.
- **At-least-once:** một event có thể được gửi nhiều lần. Consumer phải chống xử lý trùng; không cam kết exactly-once xuyên qua các hệ thống bên ngoài.

## 2. Sơ đồ use case tổng quát

```mermaid
flowchart LR
    Customer[Khách hàng / Client]
    Order[Order Service]
    Inventory[Inventory Service]
    Payment[Payment Service]
    Notification[Notification Service]
    TTL[TTL Worker]
    Publisher[Outbox Publisher]
    Operator[Người vận hành]

    UC01([UC-01 Place Order])
    UC02([UC-02 Reserve Inventory])
    UC03([UC-03 Process Payment])
    UC04([UC-04 Compensate Failed Order])
    UC05([UC-05 Notify Order Result])
    UC06([UC-06 Expire Order / TTL Cleanup])
    UC07([UC-07 Reconcile Payment UNKNOWN])
    UC08([UC-08 Recover after Crash])
    UC09([UC-09 Query Order Status])
    UC10([UC-10 Handle Duplicate Request or Message])
    UC11([UC-11 Handle Late Payment after Expiry])

    Customer --> UC01
    Customer --> UC09

    Order --> UC01
    Order --> UC02
    Order --> UC03
    Order --> UC04
    Order --> UC05
    Order --> UC07
    Order --> UC08
    Order --> UC09
    Order --> UC11

    UC02 --> Inventory
    UC03 --> Payment
    UC04 --> Inventory
    UC04 --> Payment
    UC05 --> Publisher
    Publisher --> Notification
    TTL --> UC06
    UC06 --> Order
    UC06 --> Inventory
    UC06 --> Payment
    UC07 --> Payment
    UC07 --> Operator
    UC08 --> Order
    UC08 --> Inventory
    UC08 --> Payment
    UC10 --> Order
    UC10 --> Inventory
    UC10 --> Payment
    UC11 --> Payment

    UC02 -. luồng tiếp theo .-> UC03
    UC03 -. thất bại cần bù trừ .-> UC04
    UC03 -. UNKNOWN .-> UC07
    UC06 -. thanh toán đến muộn .-> UC11
```

## 3. Danh sách Use Case

| ID | Tên | Kết quả chính |
|---|---|---|
| UC-01 | FR-01, FR-02, FR-11, FR-14, FR-16 | BR-11, BR-19, BR-20 | EC-06, EC-07 | D-02, D-06, D-07, D-11, D-12 | NFR-03, NFR-04, NFR-07 |
| UC-02 | Reserve Inventory | Đặt trước tồn kho |
| UC-03 | Process Payment | Xử lý thanh toán |
| UC-04 | Compensate Failed Order | Bù trừ nhánh thất bại |
| UC-05 | Notify Order Result | Phát Outbox và gửi thông báo |
| UC-06 | Expire Order / TTL Cleanup | Xử lý hết hạn |
| UC-07 | FR-05, FR-11, FR-14, FR-16 | BR-07, BR-10, BR-19, BR-20 | EC-03, EC-05 | D-04, D-05, D-11, D-12 | NFR-05, NFR-08 |
| UC-08 | Recover after Crash | Khôi phục tiến trình |
| UC-09 | FR-14, FR-16 | BR-09, BR-12, BR-19, BR-20 | EC-06 | D-07, D-11, D-12 | NFR-08, NFR-09b, NFR-12 |
| UC-10 | Handle Duplicate Request or Message | Xử lý yêu cầu/message trùng |
| UC-11 | Handle Late Payment after Expiry | Xử lý thanh toán đến muộn |

---

## 4. UC-01 — Place Order

### 4.1. Tác nhân và thành phần

- **Tác nhân chính:** Khách hàng / Client.
- **Thành phần phối hợp:** API, Order Service, cơ sở dữ liệu Order/Saga/Outbox.

### 4.2. Tiền điều kiện và trigger

Khách chọn phương thức, đăng nhập và đồng ý thanh toán khi đặt hàng. Client gửi `POST /api/v1/orders` với header `Idempotency-Key`; hệ thống kiểm tra danh tính và quyền theo D-11. Trigger là yêu cầu đặt hàng mới hoặc retry do không nhận được phản hồi.

### 4.3. Luồng chính

1. API kiểm tra `Idempotency-Key` và payload.
2. Order Service tra cứu khóa idempotency theo D-02.
3. Lấy `createdAt` từ đồng hồ DB UTC; tính `expireAt = createdAt + TTL` theo D-06.
4. Trong một transaction, ghi Order `PENDING`, Saga `đang chạy`, và bản ghi idempotency.
5. Commit transaction.
6. Trả `202 Accepted` cùng `orderId`, `status`, `createdAt`, `expireAt`, `statusUrl`.
7. Saga tiếp tục UC-02.

`202 Accepted` chỉ xác nhận hệ thống đã tiếp nhận và lưu bền vững yêu cầu.

### 4.4. Luồng thay thế và ngoại lệ

- **UC-01-A — Thiếu khóa:** trả `400 Bad Request`; không tạo Order/Saga/Outbox.
- **UC-01-B — Payload không hợp lệ:** trả `400 Bad Request`; không tạo Order/Saga/Outbox.
- **UC-01-C — Cùng khóa, cùng payload:** trả `202` với cùng `orderId` và kết quả đã lưu; không tạo đơn mới, không gia hạn TTL.
- **UC-01-D — Cùng khóa, payload khác:** trả `409 IDEMPOTENCY_KEY_CONFLICT`; không thay đổi đơn đã lưu.
- **UC-01-E — Crash trước commit:** không có transaction tạo đơn được commit; Client retry cùng khóa theo EC-06.
- **UC-01-F — Crash sau commit, trước response:** retry cùng khóa và payload trả lại `202` cùng `orderId`; không tạo đơn mới.

### 4.5. Hậu điều kiện

Thành công tạo đúng một Order `PENDING`, Saga và kết quả idempotency được lưu bền vững. Validation lỗi hoặc xung đột khóa không tạo đơn mới.

### 4.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | chưa có → PENDING | chưa có → đang chạy | NOT_STARTED → NOT_STARTED | chưa xác minh → chưa xác minh |
| UC-01-A | — → — | — → — | — → — | — → — |
| UC-01-B | — → — | — → — | — → — | — → — |
| UC-01-C | PENDING → PENDING | đang chạy → đang chạy | — → — | — → — |
| UC-01-D | PENDING → PENDING | đang chạy → đang chạy | — → — | — → — |
| UC-01-E | chưa có → chưa có | chưa có → chưa có | NOT_STARTED → NOT_STARTED | chưa xác minh → chưa xác minh |
| UC-01-F | PENDING → PENDING | đang chạy → đang chạy | — → — | — → — |

### 4.7. Sự kiện

- **Domain event:** chưa phát khi tạo Order; D-09 quy định event cho kết quả kết thúc.
- **Cảnh báo vận hành:** ghi nhận lỗi validation, xung đột khóa hoặc crash nếu cần.

### 4.8. Tham chiếu

FR-01, FR-02, FR-11, FR-14; BR-11; EC-06, EC-07; D-02, D-06, D-07; NFR-03, NFR-04, NFR-07.

---

## 5. UC-02 — Reserve Inventory

### 5.1. Tác nhân và thành phần

- **Tác nhân chính:** Order Service.
- **Thành phần phối hợp:** Inventory Service, cơ sở dữ liệu Reservation.

### 5.2. Tiền điều kiện và trigger

Order `PENDING`, Saga đang chạy. Trigger là Saga bắt đầu bước đặt trước tồn kho.

**Khóa idempotency:** `reserve:{orderId}:v1`.

### 5.3. Luồng chính

1. Order Service phân xử quyền Reserve khi Order còn PENDING và còn hạn, theo D-01.5.
2. Gửi lệnh reserve bằng khóa idempotency trên.
3. Inventory Service kiểm tra và cập nhật tồn kho nguyên tử theo BR-02.
4. Nếu đủ hàng, ghi Reservation `RESERVED`.
5. Order Service lưu kết quả vào Saga.
6. Saga tự kích hoạt Attempt đầu theo UC-03 khi đã cấp quyền và Order còn đủ điều kiện.

### 5.4. Luồng thay thế và ngoại lệ

- **UC-02-A — Không đủ hàng (EC-01):** Inventory ghi `REJECTED`. Order Service claim `PENDING → COMPENSATING` bằng conditional update; vì không có Reservation được giữ nên không cần release. Khi xác nhận không còn tác động phải bù trừ, ghi `FAILED`, Saga `hoàn tất` và `OrderFailed` trong cùng transaction. Nếu claim không thắng, đọc lại Order.
- **UC-02-B — Timeout (EC-04):** tra cứu Reservation bằng khóa Reserve. Chỉ gửi lại cùng khóa nếu còn hợp lệ theo D-01.5 và đủ điều kiện retry theo D-03. Nếu `RESERVED`, chỉ tiếp tục UC-03 khi Order còn `PENDING` và trigger đã đủ điều kiện; nếu `REJECTED`, xử lý như UC-02-A; nếu chưa rõ, giữ Saga `đang chạy` và tiếp tục truy vấn nền. Không capture trước khi xác minh `RESERVED`.
- **UC-02-C — Hai đơn tranh chấp lượng hàng cuối:** Inventory cập nhật nguyên tử; không được giữ vượt tồn kho. Đơn thắng nhận `RESERVED`; đơn thua nhận `REJECTED` và đi UC-02-A.
- **UC-02-D — Order rời PENDING khi reserve đang xử lý:** không gửi lệnh mới. Nếu reserve đã hoàn tất muộn, không tiếp tục UC-03. Nếu kết quả Reserve chưa rõ, yêu cầu Cancel guard khi bù trừ an toàn. Giữ nhánh đang xử lý cho đến khi có bằng chứng BR-14.

### 5.5. Hậu điều kiện

Reservation được xác minh là `RESERVED`, `REJECTED` hoặc còn chưa xác minh và tiếp tục được tra cứu. Không capture khi chưa xác minh `RESERVED`.

### 5.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | PENDING → PENDING | đang chạy → đang chạy | NOT_STARTED → NOT_STARTED | chưa xác minh → RESERVED |
| UC-02-A | PENDING → COMPENSATING → FAILED | đang chạy → hoàn tất | NOT_STARTED → NOT_STARTED | chưa xác minh → REJECTED |
| UC-02-B, RESERVED | PENDING → PENDING | đang chạy → đang chạy | NOT_STARTED → NOT_STARTED | chưa xác minh → RESERVED |
| UC-02-B, REJECTED | PENDING → COMPENSATING → FAILED | đang chạy → hoàn tất | NOT_STARTED → NOT_STARTED | chưa xác minh → REJECTED |
| UC-02-B, chưa rõ | PENDING → PENDING | đang chạy → đang chạy | NOT_STARTED → NOT_STARTED | chưa xác minh → chưa xác minh |
| UC-02-C, đơn thắng | PENDING → PENDING | đang chạy → đang chạy | NOT_STARTED → NOT_STARTED | chưa xác minh → RESERVED |
| UC-02-C, đơn thua | PENDING → COMPENSATING → FAILED | đang chạy → hoàn tất | NOT_STARTED → NOT_STARTED | chưa xác minh → REJECTED |
| UC-02-D, reserve đến muộn | trạng thái đã thắng → không đổi | trạng thái hiện tại → tiếp tục xử lý | — → — | chưa xác minh → RELEASED nếu đã RESERVED và release thành công |

### 5.7. Sự kiện

- **Domain event:** `OrderFailed` chỉ khi nhánh thất bại kết thúc và transaction commit.
- **Cảnh báo vận hành:** phát hiện reserve đến muộn hoặc kết quả reserve chưa xác minh.
- Không phát `OrderFailed` chỉ vì timeout.

### 5.8. Tham chiếu

FR-03, FR-04, FR-11; BR-02, BR-05, BR-06; EC-01, EC-04; D-01.5, D-02, D-03; NFR-01, NFR-03, NFR-09a.

---

## 6. UC-03 — Process Payment

### 6.1. Tác nhân và thành phần

- **Tác nhân chính:** Order Service.
- **Thành phần phối hợp:** Payment Service, Inventory Service, cơ sở dữ liệu Order/Saga/Outbox.

### 6.2. Tiền điều kiện và trigger

Reservation đã được xác minh giữ thành công; Order PENDING còn hạn. Attempt đầu dựa trên đồng ý và quyền khi đặt hàng. Attempt sau chỉ do khách đăng nhập, có quyền và chủ động yêu cầu sau lỗi được phép thử lại đã xác minh không thu tiền.

**Khóa idempotency theo Attempt:** dạng đề xuất `payment:capture:{orderId}:{attemptId}:v1` theo D-02/D-12.

### 6.3. Luồng chính

1. Cấp quyền Attempt theo DT-PAYMENT và D-01.5 tại thời điểm phân xử thực tế. Kiểm tra quyền, TTL, Reservation được bảo vệ và Attempt hiện hành; phân xử nguyên tử với yêu cầu cạnh tranh và chuyển nhánh. Đọc PENDING trước khi gửi riêng lẻ không đủ.
2. Phân biệt chưa cấp quyền, đã cấp quyền nhưng chưa rõ đã gửi, đã gửi và Technical Retry. Gửi theo định danh ổn định khi đủ điều kiện; Technical Retry giữ khóa cũ và quyền đã cấp dù phiên hết hạn. Nếu đã cấp quyền hoặc gửi mà kết quả chưa rõ, giữ nghĩa vụ mở và đối soát. Worker mất claim không cấp quyền tác dụng mới hoặc ghi đè kết quả.
3. Payment Service xác minh điều kiện, số dư, amount/currency từ nguồn tin cậy, bảo đảm tối đa một Capture thành công trên Order và lưu kết quả.
4. Khi Capture đã xác minh SUCCEEDED, tiếp tục từ kết quả đã lưu, không tạo Attempt hay Capture khác. Thực hiện các nghĩa vụ xác nhận đơn và cam kết hàng theo một phương án sẽ được chọn ở Phase 2 theo D-13.
5. Tại bước Confirm của phương án được chọn, conditional update chỉ thành công khi Order vẫn PENDING, Capture đã xác minh, hàng được bảo vệ và DB clock tại thời điểm phân xử thực tế còn trước expireAt. Nếu không giành quyền, đọc lại và theo nhánh đã thắng.
6. Duy trì D-09 đối với Outbox. Phase 2 phân tích thời điểm OrderConfirmed, tính bất biến của CONFIRMED và điều kiện Saga COMPLETED cho cả hai phương án. Saga chỉ hoàn tất khi Commit và các nghĩa vụ khác đã xác minh.

### 6.4. Luồng thay thế và ngoại lệ

- **UC-03-A — Payment FAILED đã xác minh (EC-02):** nếu đã xác minh không thu tiền, lỗi được phép thử lại và còn TTL, giữ PENDING và Reservation, hiện khả năng thử lại cho khách đủ quyền. Nếu không thể tiếp tục, áp dụng DT-PAYMENT; chỉ chuyển UC-04 khi claim bù trừ thành công.
- **UC-03-B — Timeout/UNKNOWN (EC-03, EC-05):** lưu kết quả chưa rõ, đặt Payment `UNKNOWN`, Saga `RECONCILING` và chuyển UC-07. Không release hoặc refund. IN_PROGRESS cũng chặn lần mới; Frontend hiển thị đang xử lý hoặc đang đối soát.
- **UC-03-C — Capture thành công nhưng Order đã rời PENDING:** không xác nhận lại Order. Nếu Order `EXPIRING` hoặc `EXPIRED`, chuyển UC-11.
- **UC-03-D — Capture thành công trước expireAt nhưng chỉ xác minh sau expireAt:** theo D-01.4, Order không được `CONFIRMED` bằng phản hồi đến muộn. TTL Worker claim `PENDING → EXPIRING` nếu điều kiện hết hạn thỏa; nếu khoản tiền đã thu, xử lý refund qua UC-11 theo D-05.

### 6.5. Hậu điều kiện

- Thành công hợp lệ: Order CONFIRMED và Outbox OrderConfirmed theo D-09. Saga chỉ COMPLETED sau khi Commit được xác minh theo D-13.
- Thất bại đã xác minh: Order vào `COMPENSATING` nếu đủ căn cứ BR-04 và claim thắng.
- Kết quả chưa rõ: Payment `UNKNOWN`, Saga `RECONCILING`.
- Không chuyển Order từ `EXPIRING` hoặc `EXPIRED` về `CONFIRMED`.

### 6.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | PENDING → CONFIRMED | chỉ COMPLETED sau xác minh Commit | Attempt → SUCCEEDED | cuối luồng COMMITTED |
| UC-03-A | PENDING nếu được thử lại và còn hạn; nếu không, theo DT-PAYMENT | tiếp tục theo nhánh | Attempt → FAILED, lưu kết quả cũ | giữ RESERVED nếu được thử lại |
| UC-03-B | PENDING → PENDING | đang chạy → RECONCILING | NOT_STARTED → UNKNOWN | RESERVED → RESERVED |
| UC-03-C | EXPIRING/EXPIRED → không đổi | trạng thái hiện tại → xử lý UC-11 | UNKNOWN → SUCCEEDED nếu xác minh | RESERVED/RELEASED → xác minh lại |
| UC-03-D | PENDING → EXPIRING nếu TTL claim thắng | đang chạy → tiếp tục xử lý | UNKNOWN → SUCCEEDED | RESERVED → RESERVED, sau đó release nếu cần |

### 6.7. Sự kiện

- **Domain event:** `OrderConfirmed` chỉ ghi khi conditional update thành công.
- **Cảnh báo vận hành:** `PaymentReconciliationStarted` hoặc cảnh báo tương đương khi bắt đầu đối soát.
- Không phát `OrderConfirmed` nếu update trả 0 dòng.

### 6.8. Tham chiếu

FR-05, FR-06, FR-09, FR-11; BR-01, BR-03, BR-06, BR-07, BR-11; EC-02, EC-03, EC-05; D-01, D-02, D-03, D-04, D-05; NFR-01, NFR-02, NFR-03, NFR-05, NFR-06.

---

## 7. UC-04 — Compensate Failed Order

### 7.1. Tác nhân và thành phần

- **Tác nhân chính:** Order Service.
- **Thành phần phối hợp:** Inventory Service, Payment Service.

### 7.2. Tiền điều kiện và trigger

Order đã claim nhánh thất bại `PENDING → COMPENSATING`, do đã đủ căn cứ thất bại theo BR-04, ví dụ Inventory từ chối giữ hàng. Không mặc định một Capture FAILED đã xác minh là thất bại cuối của Order.

### 7.3. Luồng chính

1. Đọc trạng thái Order, Saga, Reservation và Payment đã lưu.
2. Trước Release, Cancel hoặc Refund, xác minh Capture theo D-06, kể cả lệnh đã cấp quyền nhưng chưa rõ đã gửi. Nếu Capture UNKNOWN hoặc IN_PROGRESS, dừng bù trừ và đối soát. Nếu Commit chưa rõ, giữ nghĩa vụ tồn kho mở và xử lý theo D-13 trước thao tác đổi tồn. Hoàn tác Commit nếu cần là hành động riêng có kiểm soát. Nếu Reserve có thể đến muộn, dùng Cancel guard khi đủ điều kiện; GET 404 không đủ. Nếu Reservation RESERVED được phép trả và không cần Cancel, dùng Release idempotent.
3. Khi qua guard và Capture SUCCEEDED đã xác minh có nghĩa vụ hoàn tiền, gửi refund bằng khóa `payment:refund:{orderId}:{paymentId}:v1`.
4. Xác minh riêng kết quả release và refund.
5. Khi tất cả hành động bắt buộc đã hoàn tất, ghi Order `FAILED`, Saga `hoàn tất` và Outbox `OrderFailed` trong cùng transaction.

### 7.4. Luồng thay thế và ngoại lệ

- **UC-04-A — Không có Reservation hoặc khoản thu:** không gọi release/refund cho tác động đã xác minh không tồn tại; cần guard nếu Reserve có thể đến muộn. Khi xác minh không còn việc bù trừ, ghi `FAILED`.
- **UC-04-B — Release/Cancel chưa hoàn tất:** retry lỗi tạm thời đủ điều kiện cùng khóa theo D-03; ghi lỗi nhánh khi vượt ngưỡng và phục hồi về COMPENSATING trước FAILED. Nếu kết quả chưa rõ, đối soát. Nếu xác minh lỗi cuối, giữ nghĩa vụ mở và chuyển xử lý theo D-14.
- **UC-04-C — Refund chưa hoàn tất:** Capture giữ SUCCEEDED. Retry lỗi tạm thời, đối soát UNKNOWN/IN_PROGRESS; Refund FAILED bền vững yêu cầu can thiệp có audit, không tự gửi lại hoặc đổi khóa (D-05.3).
- **UC-04-D — Crash giữa các bước:** khi khởi động lại, xác minh tác động tại Inventory/Payment trước khi gửi lại cùng khóa.
- **UC-04-E — Capture cần xác minh trước refund:** nếu chưa biết chắc khoản tiền đã thu, truy vấn Payment trước khi refund. Nếu Capture UNKNOWN hoặc IN_PROGRESS, chặn Release/Cancel/Refund và chốt; xử lý qua UC-07.

### 7.5. Hậu điều kiện

Bù trừ thành công đưa Order về `FAILED` và Saga `hoàn tất`. Bù trừ thất bại giữ nghĩa vụ mở; retry nền chỉ cho lỗi tạm thời. Phục hồi về COMPENSATING trước khi chốt FAILED.

### 7.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Bù trừ thành công | COMPENSATING → FAILED | đang chạy → hoàn tất | FAILED hoặc SUCCEEDED → kết quả capture không đổi | RESERVED → RELEASED |
| UC-04-A không có tác động | COMPENSATING → FAILED | đang chạy → hoàn tất | NOT_STARTED → NOT_STARTED | REJECTED → REJECTED |
| UC-04-B release lỗi | COMPENSATING → COMPENSATION_FAILED | đang chạy → COMPENSATION_FAILED | — → — | RESERVED → chưa xác minh |
| UC-04-C refund lỗi | COMPENSATING → COMPENSATION_FAILED | đang chạy → COMPENSATION_FAILED | SUCCEEDED (refund chưa rõ/FAILED) → SUCCEEDED (refund FAILED/chưa rõ) | RELEASED → RELEASED |
| UC-04-D crash | COMPENSATING/COMPENSATION_FAILED → tiếp tục xử lý | trạng thái lưu → tiếp tục xử lý | trạng thái capture lưu → xác minh lại | trạng thái lưu → xác minh lại |
| UC-04-E capture chưa rõ | COMPENSATING → COMPENSATING | đang chạy → RECONCILING | UNKNOWN → UNKNOWN | RESERVED → RESERVED |

### 7.7. Sự kiện

- **Domain event:** `OrderFailed` chỉ sau khi các hành động bắt buộc đã được xác minh.
- **Cảnh báo vận hành:** release/refund retry vượt ngưỡng; capture cần xác minh trước refund.
- Không phát `OrderFailed` chỉ vì một lệnh release/refund timeout.

### 7.8. Tham chiếu

FR-07, FR-08, FR-12; BR-04, BR-05, BR-08, BR-10; EC-02, EC-09; D-02, D-03, D-05; NFR-01, NFR-03, NFR-04, NFR-08.

---

## 8. UC-05 — Notify Order Result

### 8.1. Tác nhân và thành phần

- **Tác nhân chính:** Outbox Publisher.
- **Thành phần phối hợp:** Order Service, Notification Service, consumer nhận event.

### 8.2. Tiền điều kiện và trigger

Outbox record đã được commit cùng transaction nghiệp vụ. Publisher tìm thấy record chưa được đánh dấu đã phát.

### 8.3. Luồng chính

1. Publisher đọc Outbox record chưa phát.
2. Publisher gửi event cùng `eventId` ổn định.
3. Publisher đánh dấu đã phát sau khi có xác nhận phát thành công.
4. Notification Service ghi Inbox và Task cùng transaction. Cùng eventId và payload không tạo Task thứ hai; message lỗi hoặc payload khác được cách ly bền vững.
5. Consumer ACK sau khi giao dịch tiếp nhận commit. Worker xử lý Task đã lưu, ghi kết quả và retry lỗi tạm thời theo D-03.
6. Khi restart, tiếp tục các Task chưa hoàn tất; Order giữ nguyên.

Thông báo dùng kênh nội bộ hoặc giả lập. Khóa notification đề xuất theo D-02: `notification:{eventId}:{notificationType}:{channel}`.

### 8.4. Luồng thay thế và ngoại lệ

- **UC-05-A — Crash trước publish (EC-07):** Outbox record còn chưa phát; Publisher tiếp tục sau restart.
- **UC-05-B — Crash sau publish nhưng trước đánh dấu (EC-08):** event có thể được gửi lại; consumer chống trùng bằng cặp `(consumerName, eventId)`.
- **UC-05-C — Notification Service lỗi:** retry nền; khi vượt ngưỡng, retry mỗi 60 giây theo D-03 và phát cảnh báo vận hành.
- **UC-05-D — Event trùng:** không tạo thông báo trùng khi cùng `eventId`, loại thông báo và channel.
- **UC-05-E — Payload không hợp lệ (EC-10):** không gửi thông báo sai; cách ly bền vững và cảnh báo. Crash trước commit cho phép redelivery; crash sau commit trước ACK giữ đúng một Task.

### 8.5. Hậu điều kiện

Outbox đảm bảo khả năng phát lại event; truyền tải là at-least-once. Không cam kết exactly-once xuyên hệ thống bên ngoài.

### 8.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | trạng thái kết thúc → không đổi | trạng thái Saga không đổi | — → — | — → — |
| UC-05-A | — → — | — → — | — → — | — → — |
| UC-05-B | — → — | — → — | — → — | — → — |
| UC-05-C | — → — | — → — | — → — | — → — |
| UC-05-D | — → — | — → — | — → — | — → — |
| UC-05-E | — → — | — → — | — → — | — → — |

### 8.7. Sự kiện

- **Domain event:** `OrderConfirmed`, `OrderFailed`, `OrderExpired` được phát theo trạng thái đã lưu.
- **Cảnh báo vận hành:** retry notification vượt ngưỡng, event payload lỗi hoặc consumer xử lý lỗi.
- Không tạo domain event mới chỉ vì publish/retry.

### 8.8. Tham chiếu

FR-10; BR-09, BR-12; EC-07, EC-08, EC-10; D-02, D-03; NFR-06, NFR-08, NFR-12.

---

## 9. UC-06 — Expire Order / TTL Cleanup

### 9.1. Tác nhân và thành phần

- **Tác nhân chính:** TTL Worker.
- **Thành phần phối hợp:** Order Service, Inventory Service, Payment Service, cơ sở dữ liệu Order/Saga/Outbox.

### 9.2. Tiền điều kiện và trigger

TTL Worker quét định kỳ theo D-06. Worker phải tìm cả:
- Order `PENDING` có DB clock đã đến hoặc vượt `expireAt`.
- Order `EXPIRING` có lease đã hết theo DB clock để tiếp tục công việc bị bỏ dở.

### 9.3. Luồng chính

1. TTL Worker đọc ứng viên hết hạn và các Order `EXPIRING` đã hết lease.
2. Với Order `PENDING`, kiểm tra trạng thái Payment. Nếu Payment `UNKNOWN`, không claim hết hạn; chuyển UC-07.
3. Nếu đủ điều kiện hết hạn, thực hiện một conditional update kiểm tra Order còn `PENDING`, DB clock đã đến hoặc vượt `expireAt` theo DB UTC, đồng thời ghi `claimToken`, `claimedAt`, `leaseUntil`. Update này thực hiện claim và chuyển `PENDING → EXPIRING` trong cùng thao tác.
4. Với Order `EXPIRING` hết lease, worker mới claim tiếp bằng token/lease mới. Worker cũ không được ghi kết quả hoặc chốt. Capture IN_PROGRESS cho phép claim; tiếp tục đối soát và không gửi lệnh tiến hoặc bù trừ không an toàn.
5. Claim không cho phép bù trừ hoặc chốt ngay. Trước Release, Cancel hoặc Refund, xác minh Capture theo D-06, kể cả lệnh đã cấp quyền nhưng chưa rõ đã gửi. Với UNKNOWN hoặc IN_PROGRESS, giữ nhánh và đối soát, chưa gửi bù trừ.
6. Nếu Commit chưa rõ, giữ nghĩa vụ tồn kho mở và áp dụng D-13 trước khi đổi tồn. Sau khi qua guard, Release Reservation được phép trả hoặc dùng Cancel guard nếu Reserve còn có thể đến muộn. GET 404 không đủ.
7. Chỉ Refund toàn phần khi Capture SUCCEEDED đã xác minh, đúng nghĩa vụ trong nhánh EXPIRING và đúng khóa theo D-05.
8. Gia hạn lease khi vẫn đang xử lý để ngăn worker khác đồng thời thực hiện cùng công việc.
9. Chỉ chốt `EXPIRED` khi thỏa đủ các điều kiện D-06.2:
   - Order vẫn thuộc nhánh `EXPIRING` và claim hợp lệ.
   - Capture và Refund liên quan không còn UNKNOWN hoặc IN_PROGRESS.
   - Tồn kho đã an toàn; có Cancel guard nếu Reserve còn khả năng đến muộn và bằng chứng xử lý Commit khi áp dụng.
   - Nếu có khoản tiền đã thu, refund đã được xác minh hoàn tất.
   - Cập nhật Order `EXPIRED`, Saga `hoàn tất` và ghi Outbox `OrderExpired` trong cùng transaction.

### 9.4. Luồng thay thế và ngoại lệ

- **UC-06-A — Order đã CONFIRMED:** giữ CONFIRMED, không Refund/Release/Cancel do TTL; phục hồi Commit nếu còn nghĩa vụ.
- **UC-06-B — Nhánh thất bại đã claim:** không ghi đè `COMPENSATING`.
- **UC-06-C — Payment UNKNOWN trước khi claim:** không claim `EXPIRING`, không release/refund; chuyển UC-07.
- **UC-06-D — Release/Cancel chưa hoàn tất:** giữ EXPIRING. Retry lỗi tạm thời đủ điều kiện cùng khóa, đối soát kết quả chưa rõ, chuyển xử lý lỗi cuối theo D-14. Ghi lỗi tại Saga.
- **UC-06-E — Refund chưa hoàn tất:** giữ Order EXPIRING và ghi lỗi tại Saga; retry lỗi tạm thời, đối soát UNKNOWN/IN_PROGRESS, chuyển can thiệp khi Refund FAILED bền vững.
- **UC-06-F — Worker crash sau claim:** sau khi lease hết hạn, worker khác tiếp quản; đọc lại Order, Reservation và Payment trước khi tiếp tục. Điều kiện chốt `EXPIRED` ở bước 9 vẫn phải được kiểm tra đầy đủ.
- **UC-06-G — Payment chuyển UNKNOWN sau khi Order đã EXPIRING (D-01.3):** dừng release/refund và không chốt `EXPIRED`. Giữ Order `EXPIRING`, Saga `RECONCILING`; chuyển UC-07 để xác minh.
- **UC-06-H — Không có Reservation hoặc khoản tiền:** chỉ chốt khi đủ bằng chứng về cả hai. Nếu Reserve đã gửi chưa rõ, bắt buộc có Cancel guard theo BR-14.

### 9.5. Hậu điều kiện

Order chỉ `EXPIRED` khi đủ năm điều kiện tại bước 9. Không có Order vừa `CONFIRMED` vừa `EXPIRED`; Order `EXPIRED` không quay lại `CONFIRMED`.

### 9.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | PENDING → EXPIRING → EXPIRED | đang chạy → hoàn tất | kết quả đã xác minh → không đổi | RESERVED → RELEASED |
| UC-06-A | CONFIRMED → CONFIRMED | tiếp tục Commit nếu còn nghĩa vụ | SUCCEEDED → SUCCEEDED | COMMITTED hoặc RESERVED được bảo vệ |
| UC-06-B | COMPENSATING → không đổi | đang chạy → không đổi | — → — | — → — |
| UC-06-C | PENDING → PENDING | đang chạy → RECONCILING | UNKNOWN → UNKNOWN | RESERVED → RESERVED |
| UC-06-D | EXPIRING → EXPIRING | đang chạy → COMPENSATION_FAILED | — → — | RESERVED → chưa xác minh |
| UC-06-E | EXPIRING → EXPIRING | đang chạy → COMPENSATION_FAILED | SUCCEEDED (refund chưa rõ/FAILED) → SUCCEEDED (refund chưa rõ/FAILED) | RELEASED → RELEASED |
| UC-06-F | EXPIRING → EXPIRING hoặc EXPIRED sau khi đủ điều kiện | trạng thái đã lưu → tiếp tục xử lý | trạng thái đã lưu → xác minh lại | trạng thái đã lưu → xác minh lại |
| UC-06-G | EXPIRING → EXPIRING | đang chạy → RECONCILING | UNKNOWN → UNKNOWN | RESERVED → RESERVED |
| UC-06-H | PENDING → EXPIRING → EXPIRED | đang chạy → hoàn tất | NOT_STARTED → NOT_STARTED | chưa xác minh → có bằng chứng an toàn theo BR-14 |

### 9.7. Sự kiện

- **Domain event:** `OrderExpired`, chỉ ghi khi năm điều kiện chốt đã thỏa.
- **Cảnh báo vận hành:** Payment UNKNOWN sau claim, release/refund thất bại, lease liên tục hết hạn.
- Không phát `OrderExpired` khi release/refund chưa được xác minh.

### 9.8. Tham chiếu

FR-12, FR-13, FR-15; BR-01, BR-07, BR-10, BR-13; EC-04, EC-06, EC-11; D-01, D-04, D-05, D-06; NFR-02, NFR-04, NFR-07.

---

## 10. UC-07 — Reconcile Payment UNKNOWN

### 10.1. Tác nhân và thành phần

- **Tác nhân chính:** Tiến trình đối soát.
- **Thành phần phối hợp:** Order Service, Payment Service, Inventory Service, Người vận hành.

### 10.2. Tiền điều kiện và trigger

Payment `UNKNOWN`, hoặc có chênh lệch cần xác minh giữa Order, Reservation và Payment.

### 10.3. Luồng chính

1. Ghi nhận yêu cầu đối soát.
2. Đặt Saga `RECONCILING` khi lịch tự động D-04 còn lượt truy vấn.
3. Truy vấn Capture/Refund bằng định danh ổn định theo lịch cấu hình D-04; lưu kết quả và lịch kế tiếp.
4. Nếu Payment `SUCCEEDED`, xử lý theo trạng thái Order:
   - `PENDING`: dùng kết quả đã xác minh để đánh giá D-01/D-13, không khởi tạo hoặc gửi lại Capture.
   - `EXPIRING` hoặc `EXPIRED`: chuyển UC-11.
   - `COMPENSATING`: xác minh capture trước khi quyết định refund.
5. Nếu Capture FAILED đã xác minh, áp dụng DT-PAYMENT; giữ PENDING nếu đủ điều kiện thử lại, chỉ claim bù trừ khi đủ căn cứ. Nếu đối soát Refund, xử lý theo D-05 và D-14.
6. Nếu đã chạm giới hạn số lượt hoặc thời gian theo D-04 mà vẫn UNKNOWN, đặt Saga `RECONCILIATION_REQUIRED`, cảnh báo và đưa vào phạm vi D-14 và tiếp tục truy vấn nền mỗi 5 phút.
7. Khi chưa xác minh được Capture, không chuyển Attempt thành `FAILED`, không Release, Cancel hoặc Refund, không chốt `EXPIRED` và không gia hạn `expireAt`.

### 10.4. Luồng thay thế và ngoại lệ

- **UC-07-A — Payment SUCCEEDED:** ghi và tiếp tục từ Capture đã xác minh theo DT-PAYMENT, bỏ qua bước tạo Attempt và gửi Capture. Chỉ Confirm khi đủ D-01.1 và theo phương án D-13.
- **UC-07-B — Capture FAILED:** áp dụng BR-04 và DT-PAYMENT; chỉ các nhánh đủ điều kiện được cạnh tranh. Xác nhận luôn bị chặn khi DB clock đã đến hạn.
- **UC-07-C — Cạn lịch đối soát:** Saga `RECONCILIATION_REQUIRED`; tiếp tục truy vấn nền mỗi 5 phút, phát cảnh báo và không tự kết thúc đơn.
- **UC-07-D — Payment Service không truy cập được:** ghi lỗi truy vấn, tiếp tục lịch retry; không suy diễn kết quả.
- **UC-07-E — Reservation chưa rõ:** truy vấn bằng khóa reserve; không tạo reservation mới hoặc release trước khi biết kết quả.
- **UC-07-F — Không thống nhất được tác động:** giữ dữ liệu và cảnh báo Người vận hành. Đánh đổi giữ Reservation trong lúc Payment UNKNOWN xử lý theo D-04/Q-03.

### 10.5. Hậu điều kiện

Kết quả Payment được xác minh hoặc Saga chuyển `RECONCILIATION_REQUIRED`. Trạng thái này chỉ có sau khi lịch tự động cạn; việc truy vấn nền vẫn tiếp tục mỗi 5 phút.

### 10.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| UC-07-A thành công, Order PENDING | PENDING → xử lý kết quả đã xác minh theo DT-PAYMENT, không gửi Capture | RECONCILING → đang chạy | UNKNOWN → SUCCEEDED | RESERVED → RESERVED |
| UC-07-B FAILED có thể thử lại, còn hạn | PENDING → PENDING | tiếp tục chờ | Attempt hiện hành → FAILED đã xác minh không thu | RESERVED → RESERVED |
| UC-07-B FAILED, claim thắng | PENDING → COMPENSATING | RECONCILING → đang chạy | UNKNOWN → FAILED | RESERVED → RESERVED |
| UC-07-C cạn lịch | PENDING/EXPIRING → không đổi | RECONCILING → RECONCILIATION_REQUIRED | UNKNOWN → UNKNOWN | trạng thái đã xác minh → không đổi |
| UC-07-D Payment Service lỗi | — → không đổi | RECONCILING → RECONCILING | UNKNOWN → UNKNOWN | — → — |
| UC-07-E Reservation chưa rõ | — → không đổi | RECONCILING → RECONCILING | UNKNOWN → UNKNOWN | chưa xác minh → chưa xác minh |
| UC-07-F cần can thiệp | — → không đổi | RECONCILIATION_REQUIRED → RECONCILIATION_REQUIRED | UNKNOWN → UNKNOWN | trạng thái đã xác minh → không đổi |

### 10.7. Sự kiện

- **Domain event:** chỉ phát nếu kết quả xác minh dẫn đến một chuyển trạng thái nghiệp vụ đã commit.
- **Cảnh báo vận hành:** bắt đầu đối soát, cạn lịch, cần can thiệp thủ công hoặc phát hiện không nhất quán.
- Không phát `OrderFailed`/`OrderExpired` chỉ vì Payment UNKNOWN.

### 10.8. Tham chiếu

FR-05, FR-11, FR-14; BR-07, BR-10, BR-22; EC-03, EC-05; D-04, D-05; Q-02, Q-03; NFR-05, NFR-08.

---

## 11. UC-08 — Recover after Crash

### 11.1. Tác nhân và thành phần

- **Tác nhân chính:** Order Service, Outbox Publisher, TTL Worker và tiến trình phục hồi.
- **Thành phần phối hợp:** cơ sở dữ liệu, Inventory Service, Payment Service.

### 11.2. Tiền điều kiện và trigger

Một service/worker khởi động lại sau crash hoặc phát hiện công việc dang dở.

### 11.3. Luồng chính

1. Khôi phục từ các nguồn công việc:
   - Saga chưa hoàn tất.
   - Outbox chưa phát.
   - Order quá hạn chưa xử lý.
   - Order `EXPIRING` đã hết lease.
   - Lịch đối soát Payment.
   - Retry nền cho release/refund/notification.
2. Đọc trạng thái bền vững và xác định bước cuối đã commit.
3. Phân biệt chưa cấp quyền, đã cấp quyền nhưng chưa rõ đã gửi, đã gửi chưa lưu kết quả và kết quả đã lưu. Nếu đã cấp quyền hoặc gửi mà chưa rõ tác dụng, đối soát đích và giữ nghĩa vụ mở.
4. Chỉ Technical Retry cùng định danh và khóa khi đủ guard; quyền tác dụng mới cần phân xử lại TTL và nhánh. Worker mất claim không cấp quyền mới hoặc ghi đè.
5. Sau restart, service/worker phải phục hồi công việc trong tối đa 30 giây theo NFR-04.
6. Worker khác tiếp quản công việc hết lease theo D-06 và mục tiêu demo của NFR-04. Kết quả của worker mất claim không được ghi đè.
7. Ghi kết quả và tiếp tục đến khi hoàn tất hoặc chuyển Operator theo D-14. Giữ nghĩa vụ mở; lưu nguồn xác minh và kết quả vào Audit Log.

### 11.4. Luồng thay thế và ngoại lệ

- **UC-08-A — Crash trước commit:** dữ liệu transaction chưa commit không được coi là tồn tại; retry bằng cùng khóa.
- **UC-08-B — Crash sau commit, trước response:** trả lại kết quả đã lưu; không tạo Order hoặc giao dịch mới.
- **UC-08-C — Crash sau publish, trước đánh dấu Outbox (EC-08):** publish lại cùng eventId; consumer chống trùng.
- **UC-08-D — Crash sau claim, trước release:** sau lease hết hạn, worker khác kiểm tra Reservation rồi tiếp tục release nếu cần.
- **UC-08-E — Không xác minh được tác động:** giữ công việc dở dang. Payment còn trong lịch thì `RECONCILING`; hết lịch thì `RECONCILIATION_REQUIRED`; release/refund vượt ngưỡng thì `COMPENSATION_FAILED`.
- **UC-08-F — Retry nền thất bại:** compensation lỗi được ghi theo nhánh D-03.2; chỉ lỗi tạm thời mới retry nền; Payment cạn lịch chuyển `RECONCILIATION_REQUIRED` và tiếp tục truy vấn nền mỗi 5 phút.

### 11.5. Hậu điều kiện

Công việc được khôi phục từ dữ liệu bền vững trong giới hạn NFR-04; không tạo trùng tác động do retry.

### 11.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| UC-08-A | dữ liệu đã commit → không đổi | dữ liệu đã commit → không đổi | — → — | — → — |
| UC-08-B | PENDING → PENDING | đang chạy → đang chạy | — → — | — → — |
| UC-08-C | trạng thái kết thúc → không đổi | hoàn tất → hoàn tất | — → — | — → — |
| UC-08-D | EXPIRING → tiếp tục xử lý | đang chạy → tiếp tục xử lý | — → — | RESERVED → xác minh, RELEASED nếu cần |
| UC-08-E, còn lịch | — → không đổi | đang chạy → RECONCILING | UNKNOWN → UNKNOWN | chưa xác minh → chưa xác minh |
| UC-08-F, compensation vượt ngưỡng | COMPENSATING/EXPIRING → COMPENSATION_FAILED | đang chạy → COMPENSATION_FAILED | trạng thái capture → không đổi | trạng thái đã xác minh → không đổi |
| UC-08-F, Payment cạn lịch | Order hiện tại → không đổi | RECONCILING → RECONCILIATION_REQUIRED | UNKNOWN → UNKNOWN | trạng thái đã xác minh → không đổi |

### 11.7. Sự kiện

- **Domain event:** không tạo event kết thúc mới chỉ vì restart.
- **Cảnh báo vận hành:** phục hồi vượt SLA, retry nền lỗi, lease liên tục hết hạn hoặc cần can thiệp.

### 11.8. Tham chiếu

FR-13, FR-14; BR-08, BR-10; EC-06, EC-08; D-02, D-03, D-06, D-08; NFR-04, NFR-13.

---

## 12. UC-09 — Query Order Status

### 12.1. Tác nhân và thành phần

- **Tác nhân chính:** Khách hàng / Client.
- **Thành phần phối hợp:** API, Order Service, cơ sở dữ liệu Order.

### 12.2. Tiền điều kiện và trigger

Client có `orderId` hoặc `statusUrl`. Trigger là `GET /api/v1/orders/{orderId}`.

### 12.3. Luồng chính

1. API nhận yêu cầu tra cứu.
2. Order Service đọc Order bằng `orderId`.
3. Trả trạng thái đã lưu, thời điểm liên quan và thông điệp cho người dùng theo NFR-12 nếu API hỗ trợ.
4. Truy vấn không thay đổi Order, Saga, Payment hoặc Reservation.

### 12.4. Luồng thay thế và ngoại lệ

- **UC-09-A — Order không tồn tại:** trả `404 Not Found`.
- **UC-09-B — Order PENDING:** hiển thị đang xử lý; nếu hiện hành FAILED và đủ điều kiện DT-PAYMENT, cung cấp khả năng thử lại cho khách đủ quyền. Cách truyền thông tin thuộc API Contract.
- **UC-09-C — Payment UNKNOWN hoặc IN_PROGRESS:** hiển thị đang xác minh hoặc xử lý; không mở chức năng thử lại.
- **UC-09-D — Order EXPIRING:** hiển thị đang xử lý hết hạn, chưa thông báo đã hết hạn cho đến khi trạng thái `EXPIRED` được commit.
- **UC-09-E — COMPENSATING/COMPENSATION_FAILED:** hiển thị đang xử lý sự cố; không báo bù trừ hoàn tất khi chưa xác minh.
- **UC-09-F — Order FAILED:** trả thông điệp thất bại theo NFR-12.
- **UC-09-G — Order EXPIRED:** trả trạng thái hết hạn; Saga có thể đang xử lý Refund muộn theo UC-11.
- **UC-09-H — Order CONFIRMED:** trả trạng thái xác nhận chỉ khi đã lưu bền vững.

Quyền thanh toán áp dụng D-11; cơ chế xác thực và quyền truy cập API tra cứu cần đặc tả trong API Contract.

### 12.5. Hậu điều kiện

Chỉ đọc dữ liệu; không thay đổi trạng thái nghiệp vụ.

### 12.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| Thành công | trạng thái hiện tại → không đổi | — → — | — → — | — → — |
| UC-09-A | chưa có → chưa có | — → — | — → — | — → — |
| UC-09-B | PENDING → PENDING | đang chạy → đang chạy | — → — | — → — |
| UC-09-C | PENDING → PENDING | RECONCILING/RECONCILIATION_REQUIRED → không đổi | UNKNOWN → UNKNOWN | RESERVED → RESERVED |
| UC-09-D | EXPIRING → EXPIRING | đang chạy/COMPENSATION_FAILED → không đổi | trạng thái đã xác minh → không đổi | trạng thái đã xác minh → không đổi |
| UC-09-E | COMPENSATING/COMPENSATION_FAILED → không đổi | đang chạy/COMPENSATION_FAILED → không đổi | — → — | — → — |
| UC-09-F | FAILED → FAILED | hoàn tất → hoàn tất | — → — | — → — |
| UC-09-G | EXPIRED → EXPIRED | giữ trạng thái hiện tại, có thể đang xử lý Refund muộn | — → — | RELEASED → RELEASED |
| UC-09-H | CONFIRMED → CONFIRMED | có thể đang phục hồi Commit | SUCCEEDED → SUCCEEDED | COMMITTED hoặc RESERVED được bảo vệ |

### 12.7. Sự kiện

Không phát domain event khi chỉ tra cứu trạng thái. Có thể ghi access log/metric theo NFR-08.

### 12.8. Tham chiếu

FR-14; BR-09, BR-12; EC-06; D-07; NFR-08, NFR-09b, NFR-12.

---

## 13. UC-10 — Handle Duplicate Request or Message

### 13.1. Tác nhân và thành phần

- **Tác nhân chính:** API hoặc consumer.
- **Thành phần phối hợp:** Order Service, Inventory Service, Payment Service, Outbox Publisher, cơ sở dữ liệu idempotency/inbox.

### 13.2. Tiền điều kiện và trigger

Request hoặc message được gửi lại do retry, timeout, crash hoặc truyền tải at-least-once.

### 13.3. Luồng chính

1. Xác định idempotency key hoặc `eventId`.
2. Tra cứu idempotency/inbox theo D-02.
3. Nếu cùng khóa và payload, trả kết quả đã lưu hoặc bỏ qua tác động trùng.
4. Nếu chưa xử lý, thực hiện nghiệp vụ và lưu kết quả bền vững.
5. Consumer chống trùng bằng ràng buộc `UNIQUE(consumerName, eventId)`.

Các khóa theo quy ước D-02; cấu trúc chính thức của khóa Attempt thuộc API Contract:

- **Reserve:** `reserve:{orderId}:v1`
- **Capture:** khóa theo Attempt, dạng đề xuất `payment:capture:{orderId}:{attemptId}:v1`
- **Release:** `inventory:release:{orderId}:{reservationId}:v1`
- **Refund:** `payment:refund:{orderId}:{paymentId}:v1`
- **Consumer:** `UNIQUE(consumerName, eventId)`
- **Notification:** `notification:{eventId}:{notificationType}:{channel}`

### 13.4. Luồng thay thế và ngoại lệ

- **UC-10-A — Cùng khóa, cùng payload:** trả kết quả đã lưu; không tạo tác động nghiệp vụ mới.
- **UC-10-B — Cùng khóa, payload khác:** API tạo đơn trả `409 IDEMPOTENCY_KEY_CONFLICT`; lệnh nội bộ ghi cảnh báo và không thực hiện tác động mới.
- **UC-10-C — Message trùng:** không lặp tác động nghiệp vụ; ghi nhận consumer/eventId.
- **UC-10-D — Crash trước khi ghi kết quả:** truy vấn dịch vụ đích để xác minh tác động trước khi retry.
- **UC-10-E — Crash sau khi ghi kết quả:** retry trả kết quả đã lưu, không tạo tác động mới.
- **UC-10-F — Cùng eventId, payload khác:** cách ly bền vững, không tạo tác dụng từ payload xung đột và phát cảnh báo vận hành.
- **UC-10-G — Kiểm tra NFR-03:** gửi lại cùng request/command/event tối thiểu 10 lần cho từng loại; xác nhận chỉ một tác động logic. Ví dụ, sau ít nhất 10 lần gửi capture cùng khóa, số giao dịch thu tiền phải bằng 1.
- **UC-10-H — Hết thời hạn lưu khóa:** không xóa idempotency record trước cửa sổ retry/replay tối đa theo D-02 và NFR-10.

### 13.5. Hậu điều kiện

Request/message có thể được truyền tải nhiều lần nhưng không lặp tác động nghiệp vụ trong phạm vi khóa idempotency. Consumer phải chống xử lý trùng.

### 13.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| UC-10-A cùng khóa/payload | trạng thái hiện tại → không đổi | — → — | — → — | — → — |
| UC-10-B payload khác | trạng thái hiện tại → không đổi | — → — | — → — | — → — |
| UC-10-C message trùng | trạng thái hiện tại → không đổi | — → — | — → — | — → — |
| UC-10-D crash trước ghi kết quả | dữ liệu đã commit → xác minh lại | dữ liệu đã commit → xác minh lại | dữ liệu đã commit → xác minh lại | dữ liệu đã commit → xác minh lại |
| UC-10-E crash sau ghi kết quả | trạng thái đã ghi → không đổi | trạng thái đã ghi → không đổi | trạng thái đã ghi → không đổi | trạng thái đã ghi → không đổi |
| UC-10-F eventId/payload xung đột | trạng thái hiện tại → không đổi | — → — | — → — | — → — |
| UC-10-G gửi lại ≥10 lần | một kết quả nghiệp vụ → một kết quả nghiệp vụ | không tạo Saga trùng | một giao dịch capture → một giao dịch capture | một Reservation logic → một Reservation logic |
| UC-10-H khóa còn trong thời hạn | trạng thái hiện tại → không đổi | — → — | — → — | — → — |

### 13.7. Sự kiện

- **Domain event:** không tạo event nghiệp vụ mới chỉ vì nhận request/message trùng.
- **Cảnh báo vận hành:** khóa idempotency xung đột, eventId cùng payload khác, consumer lỗi hoặc tác động trùng bị phát hiện.

### 13.8. Tham chiếu

FR-06, FR-11; BR-03, BR-08, BR-11; EC-07, EC-08; D-02; NFR-03, NFR-06, NFR-10.

---

## 14. UC-11 — Handle Late Payment after Expiry

### 14.1. Tác nhân và thành phần

- **Tác nhân chính:** Order Service.
- **Thành phần phối hợp:** Payment Service, Inventory Service, tiến trình đối soát.

### 14.2. Tiền điều kiện và trigger

Capture được xác minh `SUCCEEDED` sau khi Order đã vào `EXPIRING` hoặc `EXPIRED`.

### 14.3. Luồng chính

1. Nhận kết quả capture thành công đến muộn.
2. Đọc trạng thái Order, Payment và Reservation.
3. Nếu Order còn PENDING, áp dụng DT-PAYMENT. Khi đến hạn, chỉ xử lý Refund sau khi nhánh hết hạn claim hợp lệ. Nếu nhánh khác thắng, theo nhánh đó.
4. Với EXPIRING, chuyển xử lý Refund và tồn kho cho UC-06 và kết thúc nhánh này. Không Confirm. Các bước tiếp theo chỉ áp dụng cho EXPIRED.
5. Với EXPIRED, giữ nguyên Order và tồn kho. Chỉ mở lại Saga theo D-05.4 cho Refund muộn chưa hoàn tất, hoặc tiếp tục Saga đã mở.
6. Xác minh Capture SUCCEEDED thuộc đúng Order và nghĩa vụ Refund chưa hoàn tất; dùng khóa ổn định cho Refund toàn phần. Không tạo thêm terminal event.
7. Xác minh refund; nếu chưa rõ hoặc thất bại, ghi trạng thái Refund riêng và xử lý theo D-04, D-05.3 và D-14; không chuyển Order sang nhánh thất bại.
8. Ghi log/cảnh báo vận hành cho khoản thanh toán đến muộn.

### 14.4. Luồng thay thế và ngoại lệ

- **UC-11-A — Capture thành công khi Order EXPIRING:** giữ Order `EXPIRING` và thực hiện UC-06 với đầy đủ guard.
- **UC-11-B — Capture thành công sau EXPIRED:** giữ Order `EXPIRED`; refund khoản tiền đã thu và xác minh kết quả.
- **UC-11-C — Refund timeout:** Capture giữ SUCCEEDED. Đối soát theo D-04; retry cùng khóa chỉ đối với lỗi tạm thời đủ điều kiện.
- **UC-11-D — Refund FAILED bền vững:** Order giữ EXPIRED, Saga ghi lỗi và yêu cầu can thiệp có audit, không tự retry hoặc đổi khóa.
- **UC-11-E — Tồn kho chưa an toàn:** nếu đang EXPIRING, xử lý theo UC-06 trước khi chốt. Nếu đã EXPIRED, ghi nhận vi phạm BR-17 và chuyển vận hành; luồng mở lại Saga chỉ xử lý Refund.
- **UC-11-F — Capture chưa thể xác minh:** chuyển UC-07; không kết luận đã thu hoặc đã refund.

### 14.5. Hậu điều kiện

Order `EXPIRED` không quay lại `CONFIRMED`. Capture thành công được giữ là `SUCCEEDED`; kết quả refund được quản lý riêng. Saga chỉ trở lại COMPLETED khi Refund đã xác minh. Không gửi Reserve/Capture hoặc phát thêm event kết thúc.

### 14.6. Trạng thái trước → sau

| Kịch bản | Order | Saga | Payment | Reservation |
|---|---|---|---|---|
| UC-11-A | EXPIRING → EXPIRING | đang chạy → tiếp tục xử lý | UNKNOWN → SUCCEEDED | RESERVED → RELEASED nếu cần |
| UC-11-B refund thành công | EXPIRED → EXPIRED | COMPLETED → COMPENSATING → COMPLETED sau khi xác minh Refund | SUCCEEDED (refund chưa thực hiện) → SUCCEEDED (refund thành công) | RELEASED → RELEASED |
| UC-11-C refund chưa rõ | EXPIRED → EXPIRED | COMPLETED → COMPENSATING; đối soát kết quả chưa rõ | SUCCEEDED (refund chưa rõ) → SUCCEEDED (refund chưa rõ) | RELEASED → RELEASED |
| UC-11-D refund thất bại | EXPIRED → EXPIRED | COMPLETED → COMPENSATING; ghi yêu cầu can thiệp | SUCCEEDED (refund FAILED) → SUCCEEDED (refund FAILED) | RELEASED → RELEASED |
| UC-11-E Reservation còn giữ | EXPIRED → EXPIRED | mở lại chỉ để Refund nếu đủ điều kiện | SUCCEEDED → SUCCEEDED | vi phạm tồn kho cần ghi nhận |
| UC-11-F capture chưa rõ | EXPIRING/EXPIRED → không đổi | giữ hoặc đối soát theo nhánh; chỉ mở lại Saga sau EXPIRED khi xác minh Capture | UNKNOWN → UNKNOWN | trạng thái đã ghi → không đổi |

### 14.7. Sự kiện

- **Domain event:** không phát `OrderConfirmed` cho Order `EXPIRING`/`EXPIRED`. `OrderExpired` vẫn phản ánh trạng thái Order; refund được theo dõi riêng.
- **Cảnh báo vận hành:** thanh toán đến muộn, refund thất bại, Reservation chưa release.
- `RefundCompleted` có thể là event miền đề xuất nếu hợp đồng event yêu cầu; không dùng thay cho `OrderExpired`.

### 14.8. Tham chiếu

FR-08, FR-12, FR-15; BR-07, BR-08, BR-13; EC-11; D-01, D-05, D-06; NFR-01, NFR-07.

---

## 15. Ma trận truy vết tổng hợp

| UC | FR | BR | EC | D | NFR |
|---|---|---|---|---|---|
| UC-01 | FR-01, FR-02, FR-11, FR-14, FR-16 | BR-11, BR-19, BR-20 | EC-06, EC-07 | D-02, D-06, D-07, D-11, D-12 | NFR-03, NFR-04, NFR-07 |
| UC-02 | FR-03, FR-04, FR-11 | BR-02, BR-05, BR-06, BR-14 | EC-01, EC-04 | D-01.5, D-02, D-03 | NFR-01, NFR-03, NFR-09a |
| UC-03 | FR-05, FR-06, FR-09, FR-11, FR-16, FR-17 | BR-01, BR-03, BR-04, BR-06, BR-07, BR-11, BR-19, BR-20, BR-21 | EC-02, EC-03, EC-05 | D-01–D-05, D-11, D-12, D-13 | NFR-01, NFR-02, NFR-03, NFR-05, NFR-06 |
| UC-04 | FR-07, FR-08, FR-12 | BR-04, BR-05, BR-08, BR-10, BR-14, BR-16, BR-17 | EC-02, EC-04, EC-09 | D-02, D-03, D-05 | NFR-01, NFR-03, NFR-04, NFR-08 |
| UC-05 | FR-10 | BR-09, BR-12, BR-18 | EC-07, EC-08, EC-10 | D-02, D-03, D-09, D-10 | NFR-06, NFR-08, NFR-12 |
| UC-06 | FR-12, FR-13, FR-15 | BR-01, BR-07, BR-10, BR-13, BR-14, BR-17 | EC-04, EC-06, EC-11 | D-01, D-04, D-05, D-06 | NFR-02, NFR-04, NFR-07 |
| UC-07 | FR-05, FR-11, FR-14, FR-16 | BR-07, BR-10, BR-19, BR-20 | EC-03, EC-05 | D-04, D-05, D-11, D-12 | NFR-05, NFR-08 |
| UC-08 | FR-13, FR-14, FR-17 | BR-08, BR-10, BR-21, BR-22 | EC-06, EC-08 | D-02, D-03, D-06, D-08, D-13, D-14 | NFR-04, NFR-13 |
| UC-09 | FR-14, FR-16 | BR-09, BR-12, BR-19, BR-20 | EC-06 | D-07, D-11, D-12 | NFR-08, NFR-09b, NFR-12 |
| UC-10 | FR-06, FR-11 | BR-03, BR-08, BR-11 | EC-07, EC-08 | D-02 | NFR-03, NFR-06, NFR-10 |
| UC-11 | FR-08, FR-12, FR-15 | BR-07, BR-08, BR-13, BR-15, BR-16, BR-17 | EC-09, EC-11 | D-01, D-05, D-06 | NFR-01, NFR-07 |

## 16. Nội dung cần Người 2 và Người 3 rà soát

### Người 2 — triển khai

1. Chốt state machine và hợp đồng API/event trong `09-state-machine.md` và `14-api-event-contract-draft.md`, đặc biệt `RECONCILING`, `RECONCILIATION_REQUIRED`, `COMPENSATION_FAILED`.
2. Tách trạng thái capture và refund; xác nhận các khóa idempotency đúng D-02.
3. Xác nhận UC-03-D/D-01.4 và hành vi khi capture thành công trước `expireAt` nhưng chỉ xác minh sau thời điểm đó.

### Người 3 — kiểm thử

1. Tạo test cho mọi mã UC-xx-A/B..., gồm timeout trước/sau commit, duplicate request/message, crash/restart và race giữa ba nhánh `PENDING`.
2. Kiểm tra NFR-09a: không oversell, không double payment, không vừa `CONFIRMED` vừa `EXPIRED`, không còn orphan Reservation sau fault injection.
3. Kiểm tra lịch đối soát 30 lần/10 phút, polling nền mỗi 5 phút, retry compensation/notification mỗi 60 giây và SLA phục hồi NFR-04.
