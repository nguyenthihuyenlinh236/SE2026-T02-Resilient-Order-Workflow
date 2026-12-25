# 15. Database Design – Resilient Order Workflow

## 1. Mục đích và phạm vi

Tài liệu thiết kế dữ liệu PostgreSQL cho Order Service, Inventory Service và Payment Service. Schema bảo đảm lưu bền vững tiến trình Saga, chống tác dụng nghiệp vụ trùng, không giữ vượt tồn kho và hỗ trợ phục hồi sau sự cố.

Phạm vi gồm ERD, Data Dictionary, khóa và ràng buộc, index, transaction, lịch retry/đối soát, retention và quy ước migration. Migration SQL và Repository được triển khai trong các issue xây dựng service.

## 2. Nguyên tắc và quy ước

- Mỗi service sở hữu một database: `order_db`, `inventory_db`, `payment_db`. Chỉ service sở hữu được ghi dữ liệu của mình.
- Order Service sở hữu `product_catalog` trong `order_db` làm nguồn tên, giá hiện tại, currency và trạng thái cho phép đặt mua. Inventory Service chỉ sở hữu tồn kho và khả năng Reserve; hai phía liên kết logic bằng `(store_id, sku)`.
- Không tạo Foreign Key, JOIN hoặc transaction xuyên database. Các ID liên service là tham chiếu logic, được kiểm tra qua API/command/event.
- Order Service lưu bản kết quả đã xác minh từ Inventory và Payment để kiểm tra chuyển trạng thái trong transaction cục bộ.
- Tên bảng/cột dùng `snake_case`; ID trao đổi Order/Reservation/Payment/Refund và event dùng `varchar(128)` theo Identifier API; ID kỹ thuật cục bộ (Saga, step, attempt, claim, mock transaction) vẫn dùng `uuid`. Khóa idempotency dùng `varchar(512)`; payload hash dùng `char(64)` chứa SHA-256 của payload nghiệp vụ đã chuẩn hóa.
- Timestamp dùng `timestamptz`; kết nối DB đặt timezone UTC. So sánh hạn và lease bằng `clock_timestamp()` tại DB, không dùng đồng hồ của từng tiến trình. `CURRENT_TIMESTAMP` không dùng để phân xử hết hạn trong transaction kéo dài.
- Số lượng dùng `integer`; số tiền dùng `numeric(19,2)`, không dùng số thực. Currency dùng `varchar(3)` và thống nhất giữa Order, Capture, Refund.
- Trạng thái dùng `varchar(32) NOT NULL` với `CHECK` giới hạn giá trị. Chuyển trạng thái phải có guard; CHECK danh sách giá trị không tự bảo vệ thứ tự chuyển.
- Timeout không làm mất kết quả đã commit và không chứng minh nghiệp vụ thất bại. Retry giữ nguyên khóa; `EXPIRED` không có nghĩa là xóa Order.
- Payload/response JSON dùng `jsonb`; các trường truy vấn, liên kết và ràng buộc chính phải có cột riêng.

Identifier có CHECK `^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$`; UUID dạng chuỗi vẫn hợp lệ. PK và mọi cột tham chiếu cùng ID phải dùng cùng kiểu/giới hạn, kể cả Outbox/Inbox. `product_id` tiếp tục là UUID nội bộ Inventory; không dùng thay SKU trong Reserve.

Kiểu wire của Saga canonical theo API14 §3.1.1: `intentId`, `commandId`, `attemptId`, Payment `obligationId`, `claimToken`, `invocationId` và Gate `decisionId` là JSON string UUID lowercase canonical. Kiểu vật lý theo schema của từng service: PostgreSQL `uuid` hoặc chuỗi UUID canonical nguyên dạng trong cột `varchar` hiện có. PK/FK và quy tắc nullable giữ theo thiết kế lưu trữ hiện hành. Identifier nghiệp vụ, event/legacy commandId, Operator decisionId và ID cục bộ tiếp tục dùng quy tắc tương ứng. Replay legacy giữ nguyên identity, hash và snapshot theo phiên bản đã lưu.

## 3. Tổng quan quyền sở hữu

| Database | Bảng | Trách nhiệm |
|---|---|---|
| `order_db` | `product_catalog` | Danh mục sản phẩm, giá hiện tại, currency và trạng thái cho phép đặt mua |
| `order_db` | `orders`, `order_items` | Đơn và snapshot các dòng sản phẩm tại thời điểm tạo |
| `order_db` | `sagas`, `saga_steps`, `saga_attempts` | Điều phối, retry, đối soát và lịch sử xử lý |
| `order_db` | `idempotency_records`, `outbox_events`, `inbox_messages` | Chống trùng và phát/nhận event bền vững |
| `inventory_db` | `inventory`, `inventory_order_guards` | Tồn kho và bảo vệ trước lệnh đến muộn |
| `inventory_db` | `reservations`, `reservation_items`, `inventory_operations` | Giữ/giải phóng hàng và kết quả lệnh |
| `payment_db` | `payment_obligations`, `payment_attempts`, `payment_ledger`, `refund_obligations`, `operation_journal`, `closure_tombstones` | Thu/hoàn tiền giả lập, nhiều Attempt, journal và closure |
| `notification_db` (schema/module Notification sở hữu) | `inbox_messages`, `notification_tasks`, `notification_quarantine`, `notification_attempts` | Dedupe event, Task bền vững, retry/quarantine/audit |

Một Order có nhiều dòng sản phẩm, một Reservation logic và một Payment Obligation; obligation có nhiều Attempt tuần tự nhưng tối đa một debit thành công. Refund hoàn toàn bộ successful Capture; không hoàn tiền một phần. Mỗi service chỉ truy cập DB/schema của mình, không FK/JOIN xuyên DB.

## 4. Order Database

### 4.1. ERD

```mermaid
erDiagram
    PRODUCT_CATALOG ||--o{ ORDER_ITEMS : supplies_snapshot
    ORDERS ||--|{ ORDER_ITEMS : contains
    ORDERS ||--|| SAGAS : orchestrates
    SAGAS ||--|{ SAGA_STEPS : tracks
    SAGA_STEPS ||--o{ SAGA_ATTEMPTS : records
    ORDERS ||--o{ IDEMPOTENCY_RECORDS : identifies
    ORDERS ||--o{ OUTBOX_EVENTS : emits
    PRODUCT_CATALOG {
        varchar store_id PK
        varchar sku PK
        varchar product_name
        numeric unit_price
        varchar currency
        boolean active
    }
    ORDERS {
        varchar order_id PK
        varchar store_id
        varchar status
        timestamptz expire_at
        varchar payment_id
        varchar reservation_id
    }
    ORDER_ITEMS {
        varchar order_id PK,FK
        varchar sku PK
        uuid product_id
        integer quantity
    }
    SAGAS {
        uuid saga_id PK
        varchar order_id FK,UK
        varchar status
        varchar branch
        uuid claim_token
        timestamptz claimed_at
        timestamptz lease_until
        bigint generation
    }
    SAGA_STEPS {
        uuid step_id PK
        uuid saga_id FK
        varchar operation
        varchar idempotency_key UK
        uuid intent_id FK,UK
    }
    INBOX_MESSAGES {
        uuid inbox_id PK
        varchar consumer_name
        varchar event_id
        char payload_hash
        char envelope_dedupe_hash
    }
```

Quan hệ `PRODUCT_CATALOG`–`ORDER_ITEMS` biểu diễn bước tra cứu và chốt snapshot bằng cặp `(orders.store_id, order_items.sku)`, không phải FK: Order đã tạo phải giữ được snapshot ngay cả khi sản phẩm đổi giá hoặc ngừng bán. Inbox không có FK tới Order vì có thể tiếp nhận event sai tham chiếu cần cách ly. ERD chỉ thể hiện quan hệ trong `order_db`.

### 4.2. Bảng `product_catalog`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `store_id` | `varchar(100)` | PK thành phần, NOT NULL, CHECK không trắng | Cửa hàng bán sản phẩm |
| `sku` | `varchar(128)` | PK thành phần, NOT NULL, CHECK không trắng | Mã sản phẩm trong cửa hàng, phân biệt hoa/thường |
| `product_name` | `varchar(255)` | NOT NULL, CHECK không trắng | Tên sản phẩm phục vụ đặt hàng |
| `unit_price` | `numeric(19,2)` | NOT NULL, CHECK > 0 | Đơn giá hiện tại |
| `currency` | `varchar(3)` | NOT NULL, CHECK `^[A-Z]{3}$` | Mã tiền tệ viết hoa gồm ba chữ cái ASCII |
| `active` | `boolean` | NOT NULL, default true | Sản phẩm hiện được phép đặt mua |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Thời điểm tạo/cập nhật danh mục |

PRIMARY KEY `(store_id, sku)` đồng thời phục vụ truy vấn một hoặc nhiều SKU trong cùng store bằng điều kiện `store_id = ? AND sku IN (...)`. Các CHECK được đặt tên rõ ràng khi triển khai: `length(btrim(store_id)) > 0`, `length(btrim(sku)) > 0`, `length(btrim(product_name)) > 0`, `unit_price > 0`, currency khớp `^[A-Z]{3}$`, và `updated_at >= created_at`. CHECK không sửa dữ liệu đầu vào: SKU hợp lệ được lưu nguyên ký tự, phân biệt hoa/thường; service không tự trim, đổi hoa/thường hoặc chuẩn hóa SKU.

Không tạo FK hoặc JOIN sang `inventory_db`. Cặp `(store_id, sku)` phải có cùng giá trị ở Catalog và Inventory, nhưng mỗi service tự xác minh phần dữ liệu mình sở hữu. Bảng chỉ chứa dữ liệu trực tiếp cần để tạo Order; quản trị danh mục, lịch sử giá và khuyến mãi nằm ngoài phạm vi.

### 4.3. Bảng `orders`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `order_id` | `varchar(128)` | PK | Định danh Order |
| `owner_principal_id` | `varchar(128)` | NOT NULL, Identifier | Principal từ session; nguồn ownership authoritative |
| `payment_method` | `varchar(32)` | NOT NULL, CHECK | Phương thức đã xác minh khi Create |
| `payment_consent_at` | `timestamptz` | NOT NULL | Consent snapshot; recovery không phụ thuộc session |
| `store_id` | `varchar(100)` | NOT NULL, không trắng | Snapshot cửa hàng đã xác định khi tiếp nhận Order; nguồn storeId cho Reserve |
| `status` | `varchar(32)` | NOT NULL, default `PENDING`, CHECK | Trạng thái Order |
| `total_amount` | `numeric(19,2)` | NOT NULL, CHECK > 0 | Tổng tiền từ các dòng đơn |
| `currency` | `varchar(3)` | NOT NULL | Loại tiền |
| `reservation_id` | `varchar(128)` | NOT NULL, UNIQUE | Order Service sinh một lần khi tạo Order, lưu trước khi gửi Reserve; tham chiếu logic Inventory |
| `reservation_status` | `varchar(32)` | NOT NULL, default `NOT_CREATED`, CHECK | Bản trạng thái Reservation cục bộ |
| `reservation_verified` | `boolean` | NOT NULL, default false | Kết quả đã được Inventory xác minh |
| `unknown_operation` | `varchar(16)` | NULL hoặc `RESERVE`/`COMMIT`/`RELEASE`/`CANCEL`/`UNDO_COMMIT` | Thao tác Reservation cần đối soát |
| `payment_id` | `varchar(128)` | NULL cho đến khi nhận kết quả | Tham chiếu Capture |
| `capture_status` | `varchar(32)` | NOT NULL, default `NOT_STARTED`, CHECK | Bản trạng thái Capture cục bộ |
| `capture_verified` | `boolean` | NOT NULL, default false | Kết quả Capture đã xác minh |
| `captured_amount` | `numeric(19,2)` | NULL hoặc > 0 | Số tiền Capture đã xác minh |
| `captured_currency` | `varchar(3)` | NULL trước khi xác minh | Currency Capture |
| `refund_id` | `varchar(128)` | NULL trước khi cần Refund | Tham chiếu logic Refund |
| `refund_status` | `varchar(32)` | NOT NULL, default `NOT_REQUIRED`, CHECK | Trạng thái Refund độc lập |
| `refund_verified` | `boolean` | NOT NULL, default false | Refund đã được xác minh |
| `claim_token` | `uuid` | NULL khi chưa có claim | Projection legacy để quan sát; quyền thuộc Saga |
| `claimed_at` | `timestamptz` | NULL khi chưa có claim | Thời điểm claim |
| `lease_until` | `timestamptz` | NULL khi chưa có claim | Hạn quyền xử lý |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Thời điểm tạo/cập nhật |
| `expire_at` | `timestamptz` | NOT NULL, CHECK > `created_at` | Hạn thanh toán cố định |
| `confirmed_at`, `failed_at`, `expired_at` | `timestamptz` | NULL trước khi kết thúc | Thời điểm kết thúc theo nhánh |
| `terminal_at` | `timestamptz` | NULL trước khi kết thúc | Mốc lưu giữ Order |
| `version` | `bigint` | NOT NULL, default 0, CHECK >= 0 | Chống cập nhật từ bản đọc cũ |

Order có đúng 7 trạng thái: `PENDING`, `CONFIRMED`, `COMPENSATING`, `COMPENSATION_FAILED`, `EXPIRING`, `FAILED`, `EXPIRED`.

Reservation cục bộ: `NOT_CREATED`, `RESERVED`, `COMMITTED`, `RELEASED`, `REJECTED`, `UNKNOWN`. Nếu là `UNKNOWN`, bắt buộc có `unknown_operation`; khi đã rõ phải xóa trường này. Trước khi gửi Reserve, đặt `reservation_verified = false`; không dùng `NOT_CREATED` ban đầu làm bằng chứng không có lệnh đang xử lý.

Capture: `NOT_STARTED`, `IN_PROGRESS`, `SUCCEEDED`, `FAILED`, `UNKNOWN`. Refund: `NOT_REQUIRED`, `NOT_STARTED`, `IN_PROGRESS`, `SUCCEEDED`, `FAILED`, `UNKNOWN`. Các bản kết quả phải được kiểm tra Order ID, transaction ID, số tiền và currency khi nhận; timeout không được ghi đè kết quả cuối đã xác minh.

CHECK bảo đảm `terminal_at` và timestamp tương ứng tồn tại khi Order ở trạng thái cuối. Với trạng thái trung gian, `terminal_at` là NULL. Ba cột claim cùng NULL hoặc cùng có giá trị, với `lease_until > claimed_at`.

### 4.4. Bảng `order_items`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `order_id` | `varchar(128)` | PK thành phần, FK → orders | Đơn sở hữu |
| `sku` | `varchar(128)` | PK thành phần, NOT NULL, không trắng | Snapshot mã sản phẩm từ yêu cầu đặt hàng |
| `product_id` | `uuid` | Nullable, không FK xuyên DB | Tham chiếu logic dòng Inventory nếu đã xác minh qua API; không dùng làm khóa gửi Reserve |
| `quantity` | `integer` | NOT NULL, CHECK > 0 | Số lượng |
| `unit_price` | `numeric(19,2)` | NOT NULL, CHECK > 0 | Giá tại thời điểm đặt |

PK `(order_id, sku)` loại bỏ dòng SKU trùng trong một Order; mỗi Order thuộc một `orders.store_id`. Request được gộp các dòng trùng SKU và chuẩn hóa trước khi hash. `unit_price` được lấy từ `product_catalog`, không nhận từ client. Trong transaction tạo Order, xác minh có ít nhất một dòng và `total_amount = SUM(quantity * unit_price)` bằng số thập phân chính xác. Đây là kiểm tra nhiều dòng trong nghiệp vụ, không dùng CHECK truy vấn bảng khác. SKU, quantity và unit price là snapshot được cố định khi tiếp nhận, không cập nhật theo danh mục về sau.

#### 4.4.1. Ánh xạ Order–Inventory và phục hồi Reserve

- Client bắt buộc gửi customerId, storeId và items[{sku, quantity}]. StoreId không trắng, tối đa 100 ký tự; không chọn kho mặc định ngầm. Order lưu customerId cùng snapshot cửa hàng và SKU trước khi chấp nhận.
- `order_items.sku` lưu nguyên SKU đã xác thực từ request (tối đa 128 ký tự, phân biệt hoa/thường, không tự trim); quantity lưu tổng sau gộp. Với một Order, cặp `(orders.store_id, order_items.sku)` là định danh logic dùng để yêu cầu giữ hàng.
- Inventory phân giải cặp `(store_id, sku)` sang `inventory.product_id` bằng UNIQUE tương ứng trong database của nó. Order không suy ra SKU từ UUID, không JOIN Inventory DB và không cần product_id để gửi Reserve. Cột product_id ở Order chỉ được bổ sung nếu Order nhận được ánh xạ đã xác minh qua API Inventory, ví dụ tra cứu tồn theo store/SKU; có thể để NULL, không giả định luôn tồn tại sản phẩm trước Reserve.
- Khi tạo Order, Order Service sinh reservationId và ghi Order, items, Saga cùng bước RESERVE với key `reserve:{orderId}:v1` trong transaction cục bộ. `saga_steps.request_payload` lưu snapshot `{"orderId":..., "reservationId":..., "storeId":..., "items":[{"sku":..., "quantity":...}]}` đã gộp/sắp SKU và phiên bản schema của command. Bước đã lưu bền vững trước khi gửi mạng.
- Sau restart, worker đọc bước đã lưu, query trạng thái Reservation bằng `GET /internal/v1/reservations/by-order/{orderId}` và đối chiếu idempotencyKey. Để đọc snapshot lệnh bất biến, dùng canonical operation journal theo ID hoặc key ([API §13.3](14-api-event-contract.md#133-inventory-commit-undo-và-query)); `GET /internal/v1/operations?idempotencyKey={key}` chỉ phục vụ snapshot legacy (§5.5). Route Reservation by-ID là legacy, ngoài luồng recovery mục tiêu; chỉ gửi lại cùng payload/key khi cần. Không sinh reservationId mới, đổi store theo cấu hình mới, tra danh mục hiện tại để dựng lại SKU hoặc thay đổi số lượng. Hash được tính từ cùng dữ liệu nghiệp vụ đã chuẩn hóa; metadata retry không làm đổi hash. Order/items và payload của bước Reserve không được sửa sau khi lệnh đã có thể được gửi.
- Nếu worker tiếp quản khi Order đã rời PENDING, không gửi Reserve mới; tiếp tục đối soát hoặc nhánh bù trừ theo State Machine. Các tham chiếu product_id là thông tin bổ sung, không phải nguồn tái dựng lệnh.

### 4.5. Bảng `sagas`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `saga_id` | `uuid` | PK | Định danh Saga |
| `order_id` | `varchar(128)` | NOT NULL, UNIQUE, FK → orders | Một Saga cho một Order |
| `status` | `varchar(32)` | NOT NULL, default `RUNNING`, CHECK | Tiến trình điều phối |
| `branch` | `varchar(16)` | NOT NULL, default `SUCCESS`, CHECK | `SUCCESS`, `FAILURE`, `EXPIRY`, `LATE_REFUND` |
| `claim_token` | `uuid` | NULL trước initial claim | Token canonical |
| `claimed_at`, `lease_until` | `timestamptz` | Cùng null với token; lease_until > claimed_at khi có claim | Mốc cấp và hạn lease theo DB |
| `forward_dispatch_open` | `boolean` | NOT NULL DEFAULT true | Guard cấp forward dispatch; kiểm thêm branch, lease, TTL và intent |
| `generation` | `bigint` | NOT NULL DEFAULT 0 CHECK >= 0 | Fencing tăng đơn điệu |
| `next_action_at` | `timestamptz` | Nullable | Lịch recovery |
| `current_operation` | `varchar(16)` | NULL hoặc RESERVE/CAPTURE/COMMIT/RELEASE/CANCEL/UNDO_COMMIT/REFUND/CLOSURE | Bước đang xử lý |
| `last_error` | `text` | NULL khi chưa lỗi | Nguyên nhân lỗi gần nhất |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc tạo/cập nhật |
| `completed_at` | `timestamptz` | NULL khi chưa hoàn tất | Mốc hoàn tất gần nhất |
| `version` | `bigint` | NOT NULL, default 0 | Kiểm soát cạnh tranh |

Saga có các trạng thái `RUNNING`, `RECONCILING`, `RECONCILIATION_REQUIRED`, `COMPENSATING`, `COMPENSATION_FAILED`, `COMPLETED`.

Migration ánh xạ branch FORWARD → SUCCESS và EXPIRATION → EXPIRY, giữ FAILURE; không dùng EXPIRING làm Saga status. Khi Capture thành công được phát hiện sau `EXPIRED`, giữ Order `EXPIRED`; dùng lại Saga để theo dõi Refund muộn, đặt branch LATE_REFUND, chuyển `COMPLETED → COMPENSATING` và xóa `completed_at` trong khi xử lý. Khi Refund hoàn tất mới đặt lại `completed_at`. Không tạo Saga thứ hai hoặc phát thêm terminal event.

### 4.6. Bảng `saga_steps`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `step_id` | `uuid` | PK | Định danh bước |
| `saga_id` | `uuid` | NOT NULL, FK → sagas | Saga sở hữu |
| `operation` | `varchar(16)` | NOT NULL, CHECK | RESERVE/CAPTURE/COMMIT/RELEASE/CANCEL/UNDO_COMMIT/REFUND/CLOSURE |
| `intent_id` | `uuid` | NOT NULL, UNIQUE, FK → saga_intents | Một lịch theo durable intent; Gate invocation lưu riêng |
| `idempotency_key` | `varchar(512)` | NOT NULL, UNIQUE | Khóa tác dụng nghiệp vụ |
| `request_payload` | `jsonb` | NOT NULL | Dữ liệu để gửi lại cùng lệnh |
| `status` | `varchar(32)` | NOT NULL, CHECK | NOT_STARTED/IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN |
| `result_payload` | `jsonb` | NULL trước khi có kết quả | Kết quả đã ghi nhận |
| `attempt_count` | `integer` | NOT NULL, default 0, CHECK >= 0 | Tổng số lần gửi lệnh |
| `next_attempt_at` | `timestamptz` | NULL nếu không cần gửi | Lịch retry |
| `unknown_since` | `timestamptz` | NULL nếu chưa UNKNOWN | Mốc bắt đầu lịch đối soát |
| `query_count` | `integer` | NOT NULL, default 0, CHECK >= 0 | Số truy vấn lịch chính |
| `background_query_count` | `integer` | NOT NULL, default 0, CHECK >= 0 | Số truy vấn nền |
| `policy_version` | `varchar(64)` | NOT NULL | Policy theo operation, D-04 chỉ cho Payment UNKNOWN |
| `next_query_at` | `timestamptz` | NULL nếu không cần đối soát | Lịch truy vấn |
| `claim_token`, `saga_generation` | `uuid`, `bigint` | NULL khi chưa claim | Lease job con gắn generation của Saga; không cấp quyền dispatch |
| `claimed_at`, `lease_until` | `timestamptz` | NULL khi chưa claim | Lease của bước |
| `last_error` | `text` | NULL khi chưa lỗi | Lỗi gần nhất |
| `created_at`, `updated_at`, `completed_at` | `timestamptz` | Hai cột đầu NOT NULL | Mốc xử lý |

Thay UNIQUE(saga_id, operation) legacy bằng UNIQUE(intent_id) và UNIQUE(idempotency_key). Intent có UNIQUE(saga_id, operation, command_id), Capture có một intent cho mỗi Attempt và kiểm cùng obligation/Attempt/command khi ghi; nhiều Attempt tuần tự có key riêng. Các bản ghi SEND/QUERY ở §4.7 là lần vận chuyển/đối soát của intent, không phải Payment Attempt. `FAILED` ở đây là kết quả nghiệp vụ đã xác minh; lỗi mạng ghi `last_error` và lịch retry/đối soát, không tự biến thành kết quả cuối.

### 4.7. Bảng `saga_attempts`

| Cột | Kiểu | Ràng buộc | Ý nghĩa |
|---|---|---|---|
| `attempt_id` | `uuid` | PK | Định danh lần thực hiện |
| `step_id` | `uuid` | NOT NULL, FK → saga_steps | Bước liên quan |
| `kind` | `varchar(16)` | NOT NULL, CHECK SEND/QUERY/BACKGROUND_QUERY | Loại lần thực hiện |
| `sequence_no` | `integer` | NOT NULL, CHECK > 0 | Thứ tự theo loại |
| `started_at`, `finished_at` | `timestamptz` | Cột đầu NOT NULL | Thời gian thực hiện |
| `outcome`, `error_code` | `varchar(64)` | NULL khi đang chạy | Kết quả và mã lỗi |
| `error_message` | `text` | NULL khi không lỗi | Mô tả đã loại dữ liệu nhạy cảm |

`UNIQUE(step_id, kind, sequence_no)`. Ghi lần thử và tăng bộ đếm trong transaction trước khi gọi mạng; sau crash, lần thử chưa có kết quả được đối soát, không mặc định chưa tạo tác dụng.

## 5. Inventory Database

### 5.1. ERD

```mermaid
erDiagram
    INVENTORY_ORDER_GUARDS ||--o| RESERVATIONS : protects
    INVENTORY_ORDER_GUARDS ||--o{ INVENTORY_OPERATIONS : records
    INVENTORY_OPERATIONS {
        varchar idempotency_key PK
        varchar order_id FK
        varchar operation
        jsonb response_payload
    }
    RESERVATIONS ||--o{ RESERVATION_ITEMS : contains
    INVENTORY ||--o{ RESERVATION_ITEMS : allocates
    INVENTORY_ORDER_GUARDS {
        varchar order_id PK
        boolean cancellation_recorded
    }
    INVENTORY {
        uuid product_id PK
        integer on_hand_quantity
        integer reserved_quantity
    }
    RESERVATIONS {
        varchar reservation_id PK
        varchar order_id FK,UK
        varchar store_id
        varchar reserve_key UK
        varchar status
    }
    RESERVATION_ITEMS {
        varchar reservation_id PK,FK
        varchar sku PK
        uuid product_id FK
        integer quantity
    }
```

### 5.2. Bảng `inventory`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `product_id` | `uuid` | PK | Định danh sản phẩm |
| `sku` | `varchar(128)` | NOT NULL, không trắng | Mã sản phẩm trong cửa hàng |
| `store_id` | `varchar(100)` | NOT NULL, không trắng | Cửa hàng sở hữu tồn kho |
| `product_name` | `varchar(255)` | NOT NULL | Tên phục vụ kiểm thử |
| `on_hand_quantity` | `integer` | NOT NULL, CHECK >= 0 | Tổng tồn có thể phân bổ |
| `reserved_quantity` | `integer` | NOT NULL, default 0, CHECK >= 0 | Tổng lượng đang giữ |
| `sold_quantity` | `integer` | NOT NULL, default 0, CHECK >= 0 | Lượng đã Commit, chưa Undo; không còn available |
| `other_commitments` | `integer` | NOT NULL, default 0, CHECK >= 0 | Cam kết khác, ngoài Reservation |
| `updated_at` | `timestamptz` | NOT NULL | Thời điểm cập nhật |

`UNIQUE(store_id, sku)` xác định một dòng tồn trong cửa hàng; `product_id` là UUID nội bộ. Command Reserve dùng `storeId` và `items[{sku,quantity}]`, không dùng productId thay SKU. SKU phân biệt hoa/thường và không tự trim. `on_hand_quantity` là tổng vật lý làm baseline; `available_quantity = on_hand_quantity - reserved_quantity - sold_quantity - other_commitments`, tính khi truy vấn. CHECK dùng bigint: `reserved_quantity + sold_quantity + other_commitments <= on_hand_quantity`.

Trong demo `other_commitments = 0`. Reserve `q`: `reserved += q`; Commit-before-Confirm: `reserved -= q, sold += q`, nên available không đổi; Release/Cancel từ RESERVED: `reserved -= q`, available tăng q; Undo từ COMMITTED trước terminal: `sold -= q`, available tăng q. Order CONFIRMED phải có Reservation COMMITTED, không giữ RESERVED.

Ví dụ `on_hand=10, reserved=0, sold=0`: Reserve 3 → `(available=7,reserved=3,sold=0)`; duplicate Reserve không đổi; Commit → `(7,0,3)`; duplicate Commit không đổi. Nếu Release/Cancel thắng trước Commit → `(10,0,0)` và Commit bị từ chối. Nếu Commit thắng, Release/Cancel bị từ chối; Undo hợp lệ → `(10,0,0)`. Hai transaction khóa cùng guard/reservation/inventory nên race chỉ có một delta thắng.

### 5.3. Bảng `inventory_order_guards`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `order_id` | `varchar(128)` | PK | Tham chiếu Order logic, không FK xuyên DB |
| `cancellation_recorded` | `boolean` | NOT NULL, default false | Đã nhận nhánh hủy/giải phóng |
| `cancelled_at` | `timestamptz` | NULL trước khi hủy | Mốc ghi dấu hiệu hủy |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc dữ liệu |

Khi `cancellation_recorded = true`, `cancelled_at` phải có giá trị. Dấu hiệu này chỉ chuyển false → true. Guard chỉ lưu dấu hủy và thời điểm; snapshot Reserve/Release/Cancel lưu tại inventory_operations. Release có thể ghi dấu hủy nhưng không tạo bản ghi Cancel giả. Cả Reserve, Release và Cancel đều tạo/khóa cùng dòng guard bằng `SELECT ... FOR UPDATE` trước khi thay đổi dữ liệu.

Cancel theo Order là lệnh bổ sung cho tình huống chưa có `reservation_id`: ghi dấu hiệu hủy và giải phóng Reservation nếu đã tồn tại. Kết quả trả về phải phân biệt không có Reservation với đã giải phóng. Release đã biết Reservation cũng ghi dấu hiệu hủy trong cùng transaction. Hai lệnh có khóa riêng nhưng chỉ một chuyển trạng thái Reservation được cộng trả tồn kho.

### 5.4. Bảng `reservations`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `reservation_id` | `varchar(128)` | PK | Order Service sinh một lần và truyền trong Reserve; Inventory lưu nguyên ID |
| `order_id` | `varchar(128)` | NOT NULL, UNIQUE, FK → inventory_order_guards | Một Reservation logic mỗi Order |
| `store_id` | `varchar(100)` | NOT NULL, không trắng | Store dùng để phân giải SKU trong Reserve |
| `reserve_key` | `varchar(512)` | NOT NULL, UNIQUE | `reserve:{orderId}:v1` |
| `payload_hash` | `char(64)` | NOT NULL | Hash Reserve đã chuẩn hóa, đồng bộ với record lệnh |
| `status` | `varchar(32)` | NOT NULL, CHECK | RESERVED/COMMITTED/RELEASED/REJECTED |
| `rejection_reason` | `varchar(128)` | NULL nếu không bị từ chối | Lý do REJECTED |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc dữ liệu |
| `released_at` | `timestamptz` | NULL, bắt buộc khi RELEASED | Mốc giải phóng |

Inventory lưu trạng thái thực tế của Reservation; `UNKNOWN` là nhận thức cục bộ tại Order khi mất phản hồi, không ghi đè Reservation đã commit tại Inventory. Yêu cầu không đủ hàng được lưu `REJECTED`; dữ liệu đầu vào sai bị từ chối trước khi tạo tác dụng.

### 5.5. Bảng `reservation_items`

| Cột | Kiểu | Ràng buộc | Ý nghĩa |
|---|---|---|---|
| `reservation_id` | `varchar(128)` | PK thành phần, FK → reservations | Reservation sở hữu |
| `sku` | `varchar(128)` | PK thành phần, NOT NULL | Snapshot SKU trong request |
| `product_id` | `uuid` | Nullable, FK → inventory | Tham chiếu tồn đã phân giải; NULL nếu SKU không tồn tại và Reserve bị từ chối |
| `quantity` | `integer` | NOT NULL, CHECK > 0 | Số lượng của dòng |

PK `(reservation_id, sku)`. Reservation `RESERVED`/`RELEASED` có ít nhất một dòng và product_id được phân giải trong đúng store_id của Reservation. Reserve nhiều sản phẩm thành công toàn bộ hoặc từ chối toàn bộ. Với SKU không tồn tại, lưu dòng request có product_id NULL và kết quả REJECTED/PRODUCT_NOT_FOUND; không tạo FK giả. Dữ liệu request ban đầu cũng được lưu trong record chống trùng để truy vết cả kết quả từ chối. Kiểm tra store/SKU/reference của nhiều bảng được thực hiện trong transaction, không dùng CHECK truy vấn xuyên bảng.

### 5.6. Bảng `inventory_operations`

| Cột | Kiểu | Ràng buộc / ý nghĩa |
|---|---|---|
| `idempotency_key` | `varchar(512)` | PK; đúng công thức theo operation |
| `order_id` | `varchar(128)` | NOT NULL, FK → inventory_order_guards |
| `operation` | `varchar(24)` | NOT NULL; RESERVE/COMMIT/RELEASE/CANCEL/UNDO_COMMIT/CLOSURE |
| `payload_hash` | `char(64)` | NOT NULL; hash theo schema command |
| `response_code` | `integer` | NOT NULL, CHECK = 200 |
| `response_payload` | `jsonb` | NOT NULL; snapshot bất biến của kết quả lệnh |
| `completed_at` | `timestamptz` | NOT NULL; default clock_timestamp() |

Target dùng `UNIQUE(order_id, operation, command_id)` và `UNIQUE(idempotency_key)`; constraint legacy `UNIQUE(order_id,operation)` chỉ tồn tại đến migration contract. Thêm `operation_id`, `command_id`, `intent_id`, `generation`, `status`, `reason_code`; operation enum là RESERVE/COMMIT/RELEASE/CANCEL/UNDO_COMMIT/CLOSURE. Journal immutable lưu final snapshot; intent/worker table lưu IN_PROGRESS/UNKNOWN, không dùng current Reservation state thay journal. GET operation trả snapshot, GET Reservation trả trạng thái hiện tại; 404 không chứng minh no-effect.

## 6. Payment Database

### 6.1. ERD

```mermaid
erDiagram
    PAYMENT_OBLIGATIONS ||--o{ PAYMENT_ATTEMPTS : contains
    PAYMENT_ATTEMPTS ||--o| REFUND_OBLIGATIONS : reimburses
    PAYMENT_OBLIGATIONS {
        varchar obligation_id PK
        varchar order_id UK
    }
    PAYMENT_ATTEMPTS {
        varchar payment_id PK
        varchar obligation_id FK
        varchar attempt_id UK
        varchar idempotency_key UK
        numeric amount
        varchar status
    }
    REFUNDS {
        varchar refund_id PK
        varchar payment_id FK,UK
        varchar order_id
        varchar idempotency_key UK
        numeric amount
        varchar status
    }
```

### 6.2. Bảng `captures` hiện tại và ánh xạ sang `payment_attempts`

Tên `captures` phản ánh migration hiện tại trên `dev`. Thiết kế mục tiêu đổi vai trò logic thành `payment_attempts`; không sửa checksum migration cũ. Migration mới tạo obligation/ledger/journal, backfill Attempt legacy rồi mới bỏ `UNIQUE(order_id)` ở bước tương thích thích hợp. Chỉ bỏ unique mà không thêm constraint cấp obligation là không đủ.

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `payment_id` | `varchar(128)` | PK | Định danh Capture |
| `obligation_id` | `varchar(128)` | NOT NULL, FK logic → payment_obligations | Nghĩa vụ thanh toán của Order |
| `attempt_id` | `varchar(128)` | NOT NULL, UNIQUE | Attempt nghiệp vụ riêng |
| `order_id` | `varchar(128)` | NOT NULL | Snapshot Order; không UNIQUE ở Attempt |
| `idempotency_key` | `varchar(512)` | NOT NULL, UNIQUE | `payment:capture:{obligationId}:{attemptId}:v1` |
| `payload_hash` | `char(64)` | NOT NULL | Hash lệnh Capture |
| `amount` | `numeric(19,2)` | NOT NULL, CHECK > 0 | Số tiền thu |
| `currency` | `varchar(3)` | NOT NULL | Loại tiền |
| `status` | `varchar(32)` | NOT NULL, default `IN_PROGRESS`, CHECK | IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN |
| `mock_transaction_id` | `uuid` | UNIQUE, NULL trước khi có | Tham chiếu thanh toán giả lập |
| `failure_code` | `varchar(64)` | NULL nếu không lỗi | Lý do thất bại đã xác minh |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc dữ liệu |
| `completed_at` | `timestamptz` | NULL khi chưa có kết quả cuối | Mốc thành công/thất bại |
| `version` | `bigint` | NOT NULL, default 0 | Chống ghi đè kết quả |

Không có bản ghi Capture chỉ nghĩa query hiện tại chưa thấy row; nó không chứng minh chưa dispatch/no-effect. Order chỉ dùng `NOT_STARTED` khi durable intent chưa cấp; intent đã dispatch mà chưa có evidence là UNKNOWN và cần query/closure. `SUCCEEDED`/`FAILED` chỉ từ Payment authoritative; timeout không ghi đè kết quả final.

capturedAt trong API lấy từ completed_at khi SUCCEEDED; còn lại null. API giới hạn amount 12 chữ số nguyên, tối đa 2 chữ số lẻ, >0 và currency=VND; DB numeric(19,2) không làm mở rộng miền hợp lệ của API.

### 6.3. Bảng `refunds`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `refund_id` | `varchar(128)` | PK | Định danh Refund |
| `payment_id` | `varchar(128)` | NOT NULL, UNIQUE, FK → captures | Một Refund toàn phần mỗi Capture |
| `order_id` | `varchar(128)` | NOT NULL | Order của Capture |
| `idempotency_key` | `varchar(512)` | NOT NULL, UNIQUE | `payment:refund:{orderId}:{paymentId}:v1` |
| `reason` | `varchar(32)` | NOT NULL, CHECK ORDER_FAILED/ORDER_EXPIRED/LATE_CAPTURE | Reason đã lưu để retry và trả response |
| `payload_hash` | `char(64)` | NOT NULL | Hash yêu cầu |
| `amount` | `numeric(19,2)` | NOT NULL, CHECK > 0 | Số tiền hoàn toàn phần |
| `currency` | `varchar(3)` | NOT NULL | Loại tiền |
| `status` | `varchar(32)` | NOT NULL, default `IN_PROGRESS`, CHECK | IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN |
| `mock_transaction_id` | `uuid` | UNIQUE, NULL trước khi có | Tham chiếu hoàn tiền giả lập |
| `failure_code` | `varchar(64)` | NULL nếu không lỗi | Lý do thất bại |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc dữ liệu |
| `completed_at` | `timestamptz` | NULL khi chưa kết thúc | Mốc kết quả cuối |
| `version` | `bigint` | NOT NULL, default 0 | Kiểm soát cập nhật |

refundedAt lấy completed_at khi SUCCEEDED, còn lại null; createdAt lấy created_at. Không đổi reason sau khi gửi lệnh.

Thêm `UNIQUE(payment_id, order_id)` trên Capture và FK kép từ Refund để bảo đảm Refund thuộc đúng Order. Khi tạo Refund, khóa Capture, kiểm tra `SUCCEEDED`, số tiền và currency khớp Capture trong transaction. CHECK không dùng để so sánh dữ liệu hai bảng. Refund lỗi không thay đổi trạng thái Capture; Refund `FAILED` đã xác minh được chuyển xử lý can thiệp, không tự tạo khóa v2.

## 7. Các bảng hạ tầng

### 7.1. `idempotency_records` tại Order và Payment

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `scope` | `varchar(128)` | PK thành phần | Client ID cho tạo đơn; namespace nội bộ cho command |
| `idempotency_key` | `varchar(512)` | PK thành phần | Định danh tác dụng ổn định |
| `operation` | `varchar(32)` | NOT NULL | CREATE_ORDER/RESERVE/RELEASE/CAPTURE/REFUND |
| `payload_hash` | `char(64)` | NOT NULL | Hash payload nghiệp vụ |
| `request_payload` | `jsonb` | NOT NULL | Payload đã chuẩn hóa, không chứa bí mật |
| `status` | `varchar(16)` | NOT NULL, CHECK IN_PROGRESS/COMPLETED | Trạng thái xử lý lệnh |
| `response_code` | `integer` | NULL trước khi có kết quả | Mã trả về theo contract |
| `response_payload` | `jsonb` | NULL trước khi có kết quả | Phản hồi ban đầu/kết quả xử lý |
| `resource_id` | `varchar(128)` | NULL trước khi xác định | ID Order/Reservation/Payment/Refund |
| `created_at`, `updated_at` | `timestamptz` | NOT NULL | Mốc dữ liệu |
| `completed_at` | `timestamptz` | NULL trước khi hoàn tất | Mốc hoàn tất |
| `retain_until` | `timestamptz` | NULL khi chưa đủ điều kiện tính | Hạn lưu tối thiểu |

Trong `order_db`, thêm `order_id varchar(128)` nullable, FK → orders để liên kết yêu cầu tạo đơn thành công. PK `(scope, idempotency_key)` tương ứng `UNIQUE(clientId, idempotencyKey)` cho tạo Order. Với command nội bộ dùng scope cố định của service; không đưa operation vào scope để tránh cùng khóa bị tái sử dụng cho nghiệp vụ khác.

Business hash của command dùng đúng preimage từng operation, canonical JSON và SHA-256 hex lowercase theo [API §3.1.2](14-api-event-contract.md#312-canonical-json-và-sha-256). Không hash claimToken, generation, Gate invocation, attempt_count hay send time. Lưu `hash_schema_version` cùng hash tại bản ghi dùng để dispatch/replay (durable intent, idempotency record hoặc operation journal tương ứng). Replay chọn công thức theo phiên bản đã lưu. Khi migrate chỉ gắn phiên bản legacy từ nguồn có thể xác minh; giữ nguyên hash và snapshot, không tính lại hoặc dùng hash legacy cho command target mới. Inventory journal là nguồn snapshot lệnh bất biến. Gate/Closure request hash và evidence hash tuân preimage riêng tại API §3.1.2.

Với business command, receiver tự tính và xác minh hash theo API §3.1.2; hash không hợp lệ trả `400 INVALID_PAYLOAD_HASH`. Cùng khóa/cùng hash đã xác minh: đọc record đã lưu. Cùng khóa/khác hash đã xác minh: trả `409 IDEMPOTENCY_KEY_CONFLICT`, không đổi dữ liệu. Record `COMPLETED` phải có response code, payload và completed_at. Record `IN_PROGRESS` trả trạng thái đang xử lý hoặc được truy vấn; không cho worker thứ hai thực hiện tác dụng mới. Không coi response tiến trình ban đầu là kết quả cuối và không ghi đè Capture/Refund đã xác minh bằng UNKNOWN.

Tạo Order luôn lưu phản hồi `202` ban đầu để replay; client lấy trạng thái mới bằng GET. Với các command, giữ kết quả cuối cùng của chính lệnh; GET resource trả trạng thái hiện tại. Ví dụ Reserve replay có thể trả kết quả giữ hàng ban đầu dù Reservation hiện đã RELEASED, và không được giữ lại hàng.

### 7.2. `outbox_events` trong `order_db`

| Cột | Kiểu | Ràng buộc / mặc định | Ý nghĩa |
|---|---|---|---|
| `event_id` | `varchar(128)` | PK | Sinh một lần khi ghi event |
| `order_id` | `varchar(128)` | NOT NULL, FK → orders | Aggregate sở hữu |
| `aggregate_id` | `varchar(128)` | NOT NULL, CHECK = order_id | Giá trị envelope `aggregateId` |
| `aggregate_version` | `bigint` | NOT NULL | Phiên bản Order |
| `event_type` | `varchar(64)` | NOT NULL | OrderConfirmed/OrderFailed/OrderExpired |
| `schema_version` | `integer` | NOT NULL, default 1 | Phiên bản payload |
| `producer` | `varchar(64)` | NOT NULL, CHECK = order-service | Producer canonical |
| `correlation_id` | `varchar(128)` | NOT NULL | Tracing xuyên Saga |
| `command_id` | `varchar(128)` | Nullable | Command gây chuyển trạng thái |
| `occurred_at` | `timestamptz` | NOT NULL | Bằng mốc chuyển trạng thái trong payload |
| `payload`, `envelope` | `jsonb` | NOT NULL | Business payload và canonical envelope bất biến |
| `payload_hash` | `char(64)` | NOT NULL | SHA-256 canonical payload; envelope hash tính riêng ở Inbox |
| `exchange_name`, `routing_key` | `varchar(128)` | NOT NULL | Routing snapshot theo file 16 |
| `status` | `varchar(16)` | NOT NULL, default NEW, CHECK | NEW/PUBLISHED |
| `attempt_count` | `integer` | NOT NULL, default 0, CHECK >= 0 | Số lần publish |
| `next_attempt_at` | `timestamptz` | NOT NULL khi NEW | Lịch publish |
| `claim_token`, `lease_until` | `uuid`, `timestamptz` | NULL khi chưa claim | Quyền publish |
| `last_error` | `text` | NULL nếu không lỗi | Lỗi gần nhất |
| `created_at`, `published_at` | `timestamptz` | Cột đầu NOT NULL | Mốc tạo/phát |

`UNIQUE(order_id, aggregate_version, event_type)` chống ghi event trùng cho một chuyển trạng thái. Event chỉ chuyển `NEW → PUBLISHED` khi broker xác nhận. Publish lại không tạo event ID mới. Phiên bản này chỉ phát ba event kết thúc từ Order; Inventory/Payment trả kết quả qua HTTP, không phát domain event riêng. Tạo Order PENDING không ghi event OrderCreated.

### 7.3. `inbox_messages` tại service nhận event

| Cột | Kiểu | Ràng buộc | Ý nghĩa |
|---|---|---|---|
| `inbox_id` | `uuid` | PK | Khóa Task FK |
| `consumer_name` | `varchar(128)` | NOT NULL; UNIQUE(consumer_name,event_id) | Định danh consumer |
| `event_id` | `varchar(128)` | NOT NULL | ID từ producer |
| `payload_hash` | `char(64)` | NOT NULL | payloadHash nhận từ envelope, xác minh bằng SHA-256 canonical business payload |
| `envelope_dedupe_hash` | `char(64)` | NOT NULL | Hash canonical envelope hoàn chỉnh, không gồm AMQP delivery metadata |
| `received_at`, `processed_at` | `timestamptz` | NOT NULL | Mốc nhận và commit xử lý |
| `retain_until` | `timestamptz` | NOT NULL | Hạn chống trùng |
| `disposition` | `varchar(16)` | NOT NULL; CHECK ACCEPTED/IGNORED | Kết quả xử lý hợp lệ; conflict ghi quarantine riêng |

Insert Inbox và tạo 0..N Notification Task trong cùng local transaction; rollback cả hai nếu xử lý lỗi. processed_at đánh dấu xử lý event vào storage, không phải gửi Task thành công. Hash payload không chứa chính payloadHash; envelope hash bao gồm payloadHash đã xác minh và không chứa chính envelope_dedupe_hash. Chỉ ACK sau commit. Event trùng cùng hash được bỏ qua; khác hash bị cách ly và cảnh báo. Không đánh dấu processed trước khi tác dụng nội bộ commit. Tác dụng bên ngoài như gửi thông báo cần idempotency phía nhận; không cam kết exactly-once xuyên hệ thống.

**Quarantine ngoài DB.** L là giới hạn inline theo cấu hình. Xem §14.4 và
[SD-12](11-sequence-diagrams.md#sd-12--rabbitmq-hoặc-notification-gián-đoạn) cho nhánh vượt L.

Đối với raw vượt L, không dispatch nghiệp vụ, không tạo Inbox/Task. Giữ nguyên bytes
và tách eventId trong body khỏi messageId của broker theo API14 §8.2 và F02.
Chỉ xét ACK sau khi xác nhận finalize đã commit đúng lần ghi, kiểm chứng object bền vững
và delivery vẫn thuộc đúng channel đang sống. Khi không đủ bằng chứng, pause và giữ
unacked. Không dùng W để gộp delivery. Không thay quy tắc hai hash và giao dịch Inbox/Task.

## 8. Transaction, cạnh tranh và Idempotency

### 8.1. Tạo Order

Order Service xác định giá và tạo Order theo trình tự sau:

1. Tiếp nhận `storeId` và `items[{sku, quantity}]`; không nhận hoặc tin `unitPrice`, currency hay `totalAmount` do client cung cấp.
2. Xác thực store/SKU/quantity, gộp SKU trùng bằng phép cộng có kiểm tra tràn, rồi sắp SKU theo quy ước chuẩn hóa payload hiện tại. SKU hợp lệ giữ nguyên ký tự và phân biệt hoa/thường.
3. Tính payload hash và xử lý Idempotency Key theo phạm vi hiện tại. Nếu đã có record hoàn tất với cùng hash, trả nguyên Order/response đã lưu trước đó mà không đọc lại Catalog, tính lại giá hoặc gia hạn `expire_at`; khác hash thì trả xung đột.
4. Trong transaction cục bộ của `order_db`, lấy toàn bộ dòng `product_catalog` bằng một truy vấn tập hợp theo đúng `store_id` và danh sách SKU, có khóa đọc phù hợp (`FOR SHARE`) đến khi lưu xong snapshot. Cách này tạo một ảnh nhất quán cho yêu cầu và ngăn cập nhật các dòng đã chọn xen giữa bước đọc giá và ghi Order; không truy vấn từng SKU ở các thời điểm khác nhau.
5. Đối chiếu số SKU duy nhất sau gộp với số dòng trả về; mọi dòng phải thuộc đúng store, có `active = true`, giá dương và cùng một currency hợp lệ. Thiếu bất kỳ dòng nào thì toàn bộ yêu cầu thất bại.
6. Tính từng thành tiền `quantity × unit_price` và tổng bằng kiểu decimal tương ứng `numeric`, không dùng `float`/`double`. Kiểm tra từng phép nhân, phép cộng và tổng cuối không vượt `numeric(19,2)` cũng như giới hạn amount của API/Payment; không làm tròn âm thầm ngoài scale tiền đã quy định.
7. Cũng trong transaction đó, phân xử record Idempotency bằng unique constraint, rồi ghi `orders`, các `order_items` với unit price đã chốt, Saga, reservationId và bước RESERVE/payload ban đầu. `orders.currency` là currency chung đã xác minh; `orders.total_amount` phải bằng tổng snapshot các dòng.
8. Commit toàn bộ dữ liệu tạo Order. Chỉ sau commit worker mới được gửi Reserve; lỗi ở bất kỳ bước nào trước commit rollback toàn bộ và không gửi Reserve/Payment.

Unique constraint vẫn là cơ chế phân xử các request đồng thời, không dựa vào một lần SELECT trước INSERT. Transaction thua unique đọc record đã commit và so hash: cùng payload trả kết quả ban đầu, kể cả khi Catalog đã đổi; khác payload bị từ chối. Nếu record Idempotency đang được transaction khác tạo, request chờ kết quả phân xử thay vì tự tạo Order thứ hai.

`order_items.unit_price`, `orders.total_amount` và `orders.currency` là snapshot bất biến của Order. Capture lấy amount/currency từ Order đã chốt; Refund lấy đúng amount/currency của Capture/Order tương ứng. Cả hai không tra lại Catalog. Thay đổi giá hoặc `active` sau commit chỉ tác động Order mới, không sửa Order, Reserve, Capture hoặc Refund đã tồn tại.

#### 8.1.1. Ngoại lệ khi xác định giá

| Tình huống | Cách xử lý |
|---|---|
| SKU không tồn tại trong Catalog của store yêu cầu | Từ chối toàn bộ yêu cầu; không tìm SKU cùng tên ở store khác |
| SKU chỉ tồn tại ở store khác | Xử lý như không tồn tại trong store yêu cầu; không đổi `store_id` ngầm |
| `active = false` | Từ chối sản phẩm đã ngừng bán, kể cả Inventory vẫn còn hàng |
| Không lấy đủ giá cho mọi SKU sau gộp | Từ chối toàn bộ; không tạo Order một phần và không dùng giá mặc định |
| Các dòng có currency khác nhau | Từ chối toàn bộ; không tự quy đổi currency |
| Giá, thành tiền hoặc tổng tiền không hợp lệ/vượt miền API Payment | Từ chối trước khi tạo Order; không cắt số, làm tròn để né giới hạn hoặc chia Capture |
| Giá/active thay đổi đồng thời | Transaction tạo Order khóa đọc các dòng đã chọn và lưu một snapshot nhất quán; cập nhật Catalog chờ transaction kết thúc. Order commit trước giữ giá cũ, Order bắt đầu tra cứu sau cập nhật dùng giá mới |
| Retry cùng Idempotency Key và cùng payload sau khi Catalog đổi | Replay nguyên response ban đầu, gồm cả kết quả từ chối đã lưu; không tra giá lại. Cùng key khác payload vẫn xung đột |

Với yêu cầu không hợp lệ, transaction chỉ được hoàn tất record Idempotency chứa response từ chối ổn định nếu request đã có Idempotency Key hợp lệ; không tạo `orders`, `order_items`, Saga hoặc bước RESERVE và không gửi Reserve/Payment. Điều này giữ semantics retry mà không biến yêu cầu lỗi thành Order. Lỗi hạ tầng chưa tạo được kết quả có thẩm quyền không được ghi giả thành một từ chối nghiệp vụ.

### 8.2. Phân xử ba nhánh Order

Mỗi đoạn cập nhật dưới đây chạy trong một local transaction riêng. Khóa Order → Saga → obligation/current Attempt → intent/evidence và các guard liên quan, dùng thứ tự cố định trong từng tập. Đọc lại hàng sau khóa; mọi writer của guard lấy cùng Order lock, kể cả khi current Attempt chưa tồn tại. Gán một lần `:db_now = clock_timestamp()` sau khi lấy đủ khóa. Các bind về evidence/quyền bên dưới lấy từ hàng đã khóa, không lấy từ request.

**Confirm.** Kiểm token/generation hiện hành, lease còn hạn, branch SUCCESS được phép tiến và state cho phép T-01. Xác minh authoritative evidence đúng Order, obligation/current Attempt, Capture command, paymentId, hash, amount/currency và status SUCCEEDED; Commit evidence đúng Order, reservationId, Commit command/hash và COMMITTED. Kiểm mọi nghĩa vụ còn mở trước khi chọn Saga state theo file 09. Sau đó:

```sql
UPDATE orders
SET status = 'CONFIRMED', confirmed_at = :db_now, terminal_at = :db_now,
    version = version + 1, updated_at = :db_now
WHERE order_id = :order_id AND status = 'PENDING'
  AND expire_at > :db_now
  AND reservation_id = :verified_reservation_id
  AND total_amount = :verified_amount AND currency = :verified_currency;

UPDATE sagas
SET forward_dispatch_open = false, status = :post_confirm_saga_status,
    completed_at = CASE WHEN :post_confirm_saga_status = 'COMPLETED' THEN :db_now ELSE NULL END,
    version = version + 1, updated_at = :db_now
WHERE order_id = :order_id AND branch = 'SUCCESS'
  AND claim_token = :token AND generation = :generation AND lease_until > :db_now;

INSERT INTO outbox_events
(event_id, order_id, aggregate_id, aggregate_version, event_type, schema_version,
 producer, correlation_id, command_id, occurred_at, payload, envelope, payload_hash,
 exchange_name, routing_key, next_attempt_at, created_at)
VALUES (:event_id, :order_id, :order_id, :updated_order_version, 'OrderConfirmed', 1,
 'order-service', :correlation_id, :command_id, :db_now, :payload, :envelope, :payload_hash,
 :exchange_name, :routing_key, :db_now, :db_now);
```

Kiểm đúng một dòng sau mỗi UPDATE trước khi INSERT, và đúng một INSERT trước commit. Payload, envelope, occurred_at và aggregate version dùng cùng kết quả phân xử. Lỗi hoặc số dòng sai phải rollback toàn bộ rồi đọc lại. Đóng forward intents theo closure checklist; cờ thu hồi quyền gửi mới, giữ evidence của dispatch đã cấp.

**TTL claim.** Từ PENDING + SUCCESS, Saga có thể ở RUNNING/RECONCILING/RECONCILIATION_REQUIRED. Dùng current Attempt và intent/evidence làm nguồn Capture status: command đã được cấp dispatch nhưng chưa có kết quả có thẩm quyền là UNKNOWN; chỉ dùng NOT_STARTED khi chưa cấp dispatch. UNKNOWN chặn claim. IN_PROGRESS cho claim nhưng giữ Saga RECONCILING và chặn bù trừ/chốt đến khi có evidence cuối. Các case cho claim còn lại chuyển COMPENSATING để xử lý closure và nghĩa vụ. Claim branch EXPIRY thu hồi generation tiến cũ theo file 09, kể cả khi worker hiện hành giữ lease; không cho worker khác chiếm lease còn hạn. Initial claim hoặc takeover đủ guard dùng cùng bước tăng generation (một lần cho lần cấp quyền này); continue/renewal đơn thuần không đổi token/generation, renewal hết hạn bị từ chối.

```sql
UPDATE orders
SET status = 'EXPIRING', version = version + 1, updated_at = :db_now
WHERE order_id = :order_id AND status = 'PENDING' AND expire_at <= :db_now;

UPDATE sagas
SET branch = 'EXPIRY', status = :expiry_saga_status, forward_dispatch_open = false,
    claim_token = :new_token, generation = generation + 1,
    claimed_at = :db_now, lease_until = :db_now + :lease,
    version = version + 1, updated_at = :db_now
WHERE order_id = :order_id AND branch = 'SUCCESS'
  AND status IN ('RUNNING','RECONCILING','RECONCILIATION_REQUIRED')
  AND generation = :observed_generation
  AND :current_capture_status <> 'UNKNOWN'
  AND (claim_token IS NULL OR lease_until <= :db_now
       OR (claim_token = :current_token AND lease_until > :db_now));
```

Hai UPDATE phải tác động đúng một dòng mỗi câu; rollback cả hai và đọc lại nếu điều kiện không còn đúng. Claim EXPIRING không ghi terminal event. Gate và dispatcher đọc forward_dispatch_open dưới khóa cùng branch/generation; dispatch đã bay phải query/closure theo §14.

Nhánh thất bại dùng `PENDING → COMPENSATING` khi Reserve REJECTED hoặc Capture FAILED final không-retryable đã xác minh. Capture FAILED retryable + NO_DEBIT giữ PENDING và chờ owner yêu cầu Attempt mới. Chỉ một nhánh cập nhật thành công; nhánh tác động 0 dòng phải đọc lại. Lỗi compensation vượt ngưỡng đưa Order/Saga sang `COMPENSATION_FAILED`; nhánh hết hạn giữ Order `EXPIRING` khi Saga lỗi.

Chốt `EXPIRED` kiểm tra trong transaction: token đúng, lease còn hiệu lực, Capture/Refund không UNKNOWN hoặc IN_PROGRESS; Reservation được xác minh RELEASED/REJECTED/không tồn tại và đã chặn Reserve đến muộn; Capture SUCCEEDED thì Refund SUCCEEDED đã xác minh. Cập nhật Order, Saga COMPLETED và Outbox OrderExpired cùng commit. Không dùng thời điểm Capture phía ngoài để xác nhận sau hạn; không mở lại Order đã kết thúc.

### 8.3. Reserve nhiều sản phẩm

1. Tạo guard nếu chưa có bằng INSERT ON CONFLICT DO NOTHING; khóa guard theo Order.
2. Kiểm tra idempotency record. Record đã hoàn tất thì replay, không sửa tồn kho.
3. Nếu guard đã hủy, lưu kết quả từ chối; không tạo Reservation còn hiệu lực.
4. Phân giải và khóa tất cả dòng Inventory theo thứ tự SKU cố định trong đúng store_id để giảm deadlock.
5. Xác minh mọi sản phẩm và tồn khả dụng. Nếu thiếu bất kỳ dòng nào, lưu kết quả REJECTED và không tăng reserved_quantity.
6. Nếu đủ, tăng reserved_quantity có điều kiện, tạo Reservation/items và kết quả idempotency trong cùng transaction.
7. Nếu ghi bất kỳ dòng nào lỗi, rollback toàn bộ. Không để đơn giữ một phần ngoài ý muốn.

CHECK tồn kho là lớp bảo vệ cuối; lock/cập nhật có điều kiện và transaction mới bảo đảm các dòng tồn khớp tổng Reservation. Không chỉ đọc tồn rồi cập nhật không có guard.

### 8.4. Release, Cancel và Reserve đến muộn

Release dùng khóa `inventory:release:{orderId}:{reservationId}:v1`, khóa guard trước, kiểm tra đúng cặp Order/Reservation và khóa idempotency. Nếu Reservation không thuộc Order, từ chối và không ghi dấu hủy cho Order khác. Với Reservation hợp lệ, ghi dấu hủy, khóa Inventory theo thứ tự SKU trong store, chuyển có điều kiện RESERVED → RELEASED, giảm reserved_quantity đúng số lượng đã giữ, không tăng on_hand_quantity, và lưu kết quả cùng transaction.

Nếu Reservation đã RELEASED, replay snapshot Release nếu có; nếu Cancel đã giải phóng thì tạo snapshot Release từ released_at đã xác minh, không cộng hàng lần nữa. Nếu chưa tìm thấy Reservation, không hoàn trả tồn kho và không khẳng định release thành công; tra cứu theo Reserve key hoặc dùng Cancel theo Order.

Không chuyển REJECTED thành RELEASED. Release không tồn tại/sai chủ sở hữu/validation lỗi không commit dấu hủy hoặc snapshot thành công; NOT_FOUND không lưu thành kết quả cuối vì Reserve đang bay có thể xuất hiện sau đó. Cancel trả trạng thái lệnh CANCELLATION_RECORDED và reservationStatus riêng (NOT_CREATED/RELEASED/REJECTED), không tạo trạng thái Reservation mới. GET operation theo key trả snapshot lệnh; GET Reservation trả resource hiện tại. Contract HTTP thống nhất nằm trong 14-api-event-contract.md, mục 5; tài liệu 14-inventory-api-contract.md trên nhánh Inventory mô tả API cũ và trạng thái triển khai.

Cancel khóa cùng guard rồi ghi dấu hủy. Nếu Reserve đã thắng trước đó, Cancel giải phóng Reservation trong cùng transaction; nếu Cancel thắng trước, Reserve bị từ chối. Tra cứu không thấy Reservation chỉ an toàn để kết thúc khi không còn khả năng Reserve đang bay tạo giữ hàng mới; kết quả Cancel là bằng chứng chặn tác dụng muộn. Gửi lại Cancel cùng khóa khác hash phải xung đột.

### 8.5. Capture và Refund

Khóa idempotency Attempt, khóa `payment_obligations` và unique successful debit cấp obligation cùng bảo vệ trước request đồng thời; `captures.order_id` chỉ là constraint legacy cần migration. Với mô phỏng thanh toán thuần DB, journal, debit/credit ledger và final result cùng commit. Nếu mô phỏng có bước xử lý bất đồng bộ, ghi IN_PROGRESS trước, thực hiện bằng cùng transaction ID và cập nhật có điều kiện; crash phục hồi bằng query cùng ID, không tạo giao dịch mới.

Capture/Refund khóa account → obligation → Attempt/Refund theo §14.2. Gate HTTP ngắn là ngoại lệ giữ transaction đích qua I/O; không giữ transaction qua publish hoặc dispatch nghiệp vụ. Kết quả SUCCEEDED/FAILED đã xác minh không bị ghi đè bởi timeout; trạng thái UNKNOWN được đối soát đến khi có bằng chứng cuối.

## 9. Index và phục hồi Worker

Ngoài PK/UNIQUE tự tạo index, bổ sung các index theo truy vấn:

| Database / bảng | Index | Truy vấn phục vụ |
|---|---|---|
| product_catalog | PK `(store_id, sku)` | Lấy đồng thời toàn bộ SKU của một Order trong đúng store; không cần index riêng trùng PK |
| orders | `(expire_at, order_id) WHERE status = 'PENDING'` | Quét Order đến hạn |
| sagas | `(lease_until, order_id) WHERE claim_token IS NOT NULL AND status <> 'COMPLETED'` | Tiếp quản canonical claim hết lease |
| orders | `(terminal_at) WHERE terminal_at IS NOT NULL` | Ứng viên retention |
| sagas | `(status, updated_at)` | Tìm Saga chưa hoàn tất |
| saga_steps | `(next_attempt_at) WHERE next_attempt_at IS NOT NULL` | Retry đến lịch |
| saga_steps | `(next_query_at) WHERE next_query_at IS NOT NULL` | Đối soát đến lịch |
| saga_steps | `(lease_until) WHERE status = 'IN_PROGRESS'` | Bước đang xử lý bị gián đoạn |
| saga_attempts | `(step_id, started_at)` | Lịch sử lần thử |
| outbox_events | `(next_attempt_at, created_at) WHERE status = 'NEW'` | Publish đến lịch |
| inbox_messages / idempotency_records | `(retain_until)` | Tìm ứng viên dọn dẹp |
| reservations | `(status, updated_at)` | Đối soát Reservation |
| reservation_items | `(product_id)` | Tổng lượng giữ theo sản phẩm |
| captures / refunds | `(status, updated_at)` | Giao dịch cần xác minh |
| captures / refunds | `(completed_at)` | Ứng viên retention |

Worker claim batch nhỏ bằng khóa dòng/`FOR UPDATE SKIP LOCKED`, ghi token và lease trong transaction ngắn rồi mới gọi mạng. Gia hạn lease bằng điều kiện token và lease hiện tại còn hạn; worker đã mất lease không được gia hạn hoặc ghi kết quả bằng quyền cũ. Kết quả dịch vụ đến sau được tiếp nhận/xác minh qua luồng xử lý hợp lệ, không ghi đè nhánh Order.

TTL mặc định 15 phút, scan 5 giây, lease 30 giây, gia hạn khoảng 10 giây. Đây là cấu hình runtime hiện hành, không phải lịch UNKNOWN chung. Initial claim/takeover nguyên tử tăng generation và token; continue/renewal không đổi chúng, renewal chỉ khi lease còn hạn. `orders.claim_*` legacy nếu còn trong schema chỉ là mirror quan sát, không cấp quyền. Step worker tham chiếu `sagas.generation/claim_token` và không tự tạo quyền.

| Công việc | Lịch lưu bền vững |
|---|---|
| Reserve/Capture transport | Lịch D-03 của operation; cùng key/hash; Capture UNKNOWN theo D-04 |
| Release/Refund | D-03 theo operation; query journal khi chưa rõ |
| Cancel/Commit/Undo/Closure | Demo cấu hình được theo API §10.2: 5 lần gửi, backoff 1/2/4/8 giây và jitter cấu hình; cảnh báo, đối soát nền mỗi 60 giây nếu còn mở; query trước retry, đếm send/query riêng |
| Payment UNKNOWN | 12 query mỗi 5 giây, tiếp 18 query mỗi 30 giây theo D-04 |
| UNKNOWN hết lịch chính | Saga RECONCILIATION_REQUIRED; query nền mỗi 5 phút |
| Release/Refund lỗi tạm thời vượt ngưỡng | Saga COMPENSATION_FAILED; retry nền mỗi 60 giây |
| Refund FAILED đã xác minh | Can thiệp/đối soát; không tự tạo lệnh mới hoặc retry né kết quả |
| Publish Outbox | 8 lần đầu với backoff 1, 2, 4, 8, 16, 32, 60 giây; sau đó mỗi 60 giây |

Query timeout vẫn tính một lượt của đúng schedule. Sau downtime không phát dồn query; thực hiện lượt đến hạn tiếp theo. Retry, TTL, lease và lịch đối soát cấu hình được. UNKNOWN không cho phép effect bù mù hoặc gia hạn expire_at; `unknown_operation/current_operation` target lưu operation identity đầy đủ, gắn intent tương ứng; Gate invocation tra riêng theo invocation_id.

## 10. Chính sách lưu giữ dữ liệu

Dữ liệu nghiệp vụ, chống trùng và kiểm toán được giữ theo chính sách cấu hình của môi trường, phù hợp NFR-10. Thời lượng retention không phải một giá trị cố định dùng chung cho toàn dự án. Cấu hình phải nêu thời lượng theo từng loại dữ liệu, mốc bắt đầu tính, cửa sổ retry/replay và cách xử lý sau thời hạn; kịch bản kiểm thử ghi rõ giá trị lựa chọn. TTL nghiệp vụ của Order không phải thời hạn xóa dữ liệu.

| Dữ liệu | Mốc bắt đầu tính retention cấu hình | Điều kiện dọn dẹp |
|---|---|---|
| Order, items | terminal_at | Saga và mọi tác vụ liên quan đã hoàn tất |
| Saga, steps, attempts | completed_at gần nhất của Saga | Không còn retry, đối soát hoặc can thiệp |
| Reservation, items, guard | Kết quả kết thúc Order đã được Inventory xác minh qua giao tiếp service | Không còn Reservation cần xử lý; bảo vệ replay còn đủ hạn |
| Capture, Refund | Mốc muộn hơn giữa hoàn tất giao dịch và kết thúc xử lý liên quan | Không UNKNOWN/IN_PROGRESS hoặc còn khoản cần hoàn |
| Idempotency | completed_at; với tạo đơn không sớm hơn terminal_at | Hết thời hạn cấu hình và không ngắn hơn cửa sổ retry/replay |
| Outbox | Mốc muộn hơn giữa published_at và terminal_at | Đã PUBLISHED; hết cửa sổ replay |
| Inbox | processed_at | Hết thời hạn cấu hình và cửa sổ replay của producer |
| Log kiểm toán | Thời điểm ghi | Không thuộc hồ sơ đang điều tra |

`retain_until` là hạn sớm nhất được xét dọn theo chính sách, không phải lệnh xóa ngay khi đến hạn. Tính hạn từ mốc trong bảng và thời lượng cấu hình; với dữ liệu chống trùng, hạn không được sớm hơn khi kết thúc cửa sổ retry/replay đã công bố. Chưa có cấu hình retention/cửa sổ replay hợp lệ thì không tự xóa dữ liệu. Với bảng nghiệp vụ, tiến trình cleanup tính eligibility từ các mốc và trạng thái tương ứng. Inventory/Payment chỉ xác nhận eligibility qua thông tin service cung cấp, không JOIN Order DB. Chưa có bằng chứng hoàn tất thì tiếp tục giữ dữ liệu.

Saga được mở lại để Refund muộn làm mất điều kiện cleanup và tính lại retention sau khi hoàn tất. Guard chống Reserve muộn, record chống trùng và định danh nghiệp vụ không bị xóa khi producer còn có thể replay. Cửa sổ replay chưa giới hạn thì giữ tiếp bản ghi chống trùng/guard. Không xóa sớm để tiết kiệm dung lượng rồi cho phép tác dụng cũ chạy lại.

Cleanup chạy batch, kiểm tra lại trạng thái dưới lock trước khi xóa và xóa bảng con trước bảng cha. FK mặc định RESTRICT; không CASCADE xóa lịch sử giao dịch hoặc Outbox chưa phát. Không lưu dữ liệu thẻ, mã xác thực, secret hoặc thông tin thanh toán thật.

## 11. Migration và dữ liệu kiểm thử

### 11.1. Công cụ và quy ước

Sử dụng Flyway với migration SQL có phiên bản, mỗi service quản lý lịch sử schema riêng trong database của mình. Đường dẫn khi khởi tạo service: `src/main/resources/db/migration` trong từng module service.

- Tên migration theo VNNN__description.sql tăng dần trong mỗi service; giữ nguyên tên/checksum V001–V005 đã có của Inventory.
- Migration đã áp dụng không được sửa; thay đổi schema bằng migration mới.
- Không để ORM tự sửa schema; ORM chỉ validate schema đã migration.
- Index/constraint có tên rõ ràng để truy vết lỗi; migration PostgreSQL thông thường chạy trong transaction. Thao tác không hỗ trợ transaction như CREATE INDEX CONCURRENTLY cần migration riêng theo cấu hình Flyway.
- Không tự reset database dùng chung hoặc production. Thay đổi phá vỡ tương thích đi theo thêm cột → chuyển dữ liệu → đổi code → bỏ cột ở phiên bản sau.

### 11.2. Thứ tự khởi tạo

| Database | Thứ tự |
|---|---|
| order_db | product_catalog → orders → order_items/sagas → saga_intents → saga_steps → saga_attempts → idempotency/outbox/inbox → index |
| inventory_db | inventory → inventory_order_guards → reservations → reservation_items → inventory_operations → index |
| payment_db | captures → refunds → idempotency → index |

Database/role được provision trước migration; cấp quyền theo service, không dùng tài khoản truy cập toàn bộ dữ liệu các service cho runtime.

Inventory #28 đã có V001 và V002: V002 thêm SKU/store và caller Reservation ID contract, đổi PK items sang `(reservation_id, sku)`, giữ tồn kho và Reservation cũ. Không sửa V001 đã áp dụng. Migration #29 đã có V003 thêm released_at, guard hủy và inventory_operations; V004 mở rộng reserve_key/idempotency_key lên 512; V005 chuyển Order/Reservation ID cùng FK sang varchar(128), giữ UUID dưới dạng chuỗi. Order/Payment phải triển khai migration tương ứng trước khi công bố tương thích API. Khi nâng cấp, backfill Reserve từ dữ liệu có thể xác minh trước khi Release sửa trạng thái. Hash legacy giữ nguyên; không replay legacy như payload mới hoặc dựng kết quả RESERVED giả từ resource đã RELEASED.

### 11.3. Tái tạo môi trường kiểm thử

Khởi tạo PostgreSQL rỗng tách biệt, chạy toàn bộ migration, nạp seed chỉ ở test/demo, rồi chạy kiểm thử. Product Catalog mẫu trong `order_db` có tối thiểu ba sản phẩm active với SKU, tên, giá dương và cùng currency hợp lệ; thêm ít nhất một sản phẩm `active = false`. Dữ liệu `inventory_db` dùng đúng giá trị `store_id` và `sku` tương ứng cho các sản phẩm cần kiểm thử Reserve, nhưng không sao chép giá sang Inventory. Trường hợp SKU không tồn tại được kiểm thử bằng một SKU không seed trong Catalog; có thể seed tồn kho lệch có chủ ý ở fixture riêng để chứng minh Catalog và Inventory được xác minh độc lập.

Dùng UUID cố định cho sản phẩm Inventory và các mức tồn kho đủ/thiếu/hết; tạo Order mới mỗi lượt cạnh tranh. Fixture phải bao phủ nhiều SKU trong cùng store, SKU khác store, currency không đồng nhất, giá/tổng vượt giới hạn, thay đổi giá đồng thời và retry cùng key sau khi giá đổi. Seed chỉ thuộc profile test/demo; không cung cấp UI/API quản trị danh mục, nhập hàng hoặc cập nhật giá trong Issue #21. Reset dữ liệu trong database test riêng và reset fault injection giữa các lượt. CI kiểm tra cả migrate từ rỗng và nâng cấp từ schema phiên bản trước.

## 12. Ma trận truy vết và kiểm chứng

| Thiết kế | Căn cứ | Kiểm chứng chính |
|---|---|---|
| Product Catalog và snapshot giá | Issue #21, PR #34 | Tra đủ SKU active trong đúng store; currency thống nhất; `order_items.unit_price` và `orders.total_amount` khớp phép tính decimal |
| Giá thay đổi và retry tạo Order | D-02/07, AC-01 | Cập nhật đồng thời không trộn phiên bản giá; retry cùng key/payload replay giá và response ban đầu, không tính lại |
| Catalog–Inventory–Payment | Issue #21 | Catalog và Inventory dùng cùng `(store_id, sku)` nhưng không FK/JOIN; Reserve không mang giá; Capture/Refund dùng amount/currency đã chốt của Order |
| Order, idempotency tạo đơn | FR-01/02, D-02/07, AC-01 | Trùng request trả cùng Order và response 202; payload khác bị từ chối |
| Tồn kho và Reservation | FR-03/04, BR-02/05, AC-02/10 | Đặt đồng thời không oversell; nhiều sản phẩm rollback toàn bộ |
| Capture, Refund độc lập | FR-05/06/08, D-05, AC-03/07 | Không thu/hoàn trùng; timeout không đổi thành FAILED |
| Guard hủy theo Order | D-01.5, BR-08, SM-22 | Cancel/Release cạnh tranh Reserve không để giữ hàng muộn |
| Conditional update, version | D-01, NFR-02, AC-10.3 | Ba nhánh cạnh tranh, chỉ một UPDATE thành công |
| Saga, steps, attempts, lease | FR-11/12/13/14, D-03/04/06 | Crash và tiếp quản không tạo tác dụng lần hai |
| Outbox/Inbox | BR-09/12, NFR-06, AC-08 | Rollback không để event rời trạng thái; publish lại cùng ID |
| Retention | NFR-10, AC-11.3 | Không xóa công việc dang dở hoặc mất khóa trong cửa sổ replay; kiểm tra theo thời lượng cấu hình |
| Migration | Issue #21 | Tạo database từ rỗng, ràng buộc/index có đủ và nâng cấp được |

Các kiểm thử triển khai phải bao phủ ít nhất 10 lần gửi trùng từng lệnh, cùng khóa khác payload, crash trước/sau commit, publish trước mark, worker chết sau claim, Refund UNKNOWN/FAILED, Reserve muộn và rollback khi ghi dữ liệu lỗi. Kiểm thử cạnh tranh trạng thái sử dụng ít nhất 1.000 Order độc lập theo NFR-02. Mỗi kịch bản tải công bố số người dùng/yêu cầu đồng thời, thời lượng, dữ liệu tồn kho ban đầu, môi trường và căn cứ chọn tải. Không áp đặt một quy mô tải cố định cho mọi môi trường hoặc suy ra request/giây chỉ từ số người dùng. Kiểm thử retention sử dụng thời lượng cấu hình của chính kịch bản, kiểm tra trước/sau retain_until và các trường hợp Saga, compensation hoặc replay còn tồn đọng.

### 12.1. Kiểm tra đồng bộ contract

- ID dài 128 và key dài 512 được API/DB tiếp nhận; vượt giới hạn bị từ chối trước ghi DB.
- Reserve dùng caller reservationId, storeId/SKU; SKU trùng được gộp, tổng không vượt 2147483647; restart giữ nguyên snapshot.
- Cancel trước Reserve: guard tồn tại, GET Reservation vẫn 404; Reserve muộn bị từ chối và không giữ tồn.
- Reserve trước Cancel: chỉ trả tồn một lần; replay Reserve giữ snapshot gốc.
- Release nội bộ đổi tracing body cùng key trả 409; retry nguyên body không tạo tác dụng mới.
- Tạo PENDING không phát OrderCreated; mỗi nhánh kết thúc ghi đúng một trong ba event cùng transaction.
- Catalog thiếu SKU, SKU sai store, inactive, khác currency hoặc tổng vượt miền: không có Order/Saga/Reserve/Payment; retry cùng key replay response từ chối đã lưu.
- Ba SKU hợp lệ được lấy bằng một truy vấn theo store; tổng Order bằng `SUM(quantity × unit_price)` với decimal và bằng amount/currency Capture. Đổi giá sau commit không thay Order/Capture/Refund.

Đây là tiêu chí nghiệm thu thiết kế, không phải tuyên bố đã chạy kiểm thử Order/Payment/Saga. Nguồn triển khai Inventory đối chiếu: commit eb856bc, migration V001–V005.

## 13. Tài liệu tham chiếu

- [Issue #21 – Thiết kế Database Schema cho ba microservice](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/21)
- [Functional Requirements](../requirements/02-functional-requirements.md)
- [Business Rules](../requirements/03-business-rules.md)
- [Design Decisions](../requirements/06-design-decisions.md)
- [Non-functional Requirements](../requirements/07-non-functional-requirements.md)
- [Detailed Use Cases](../requirements/08-detailed-use-cases.md)
- [State Machine](09-state-machine.md)

## 14. Physical model đồng bộ Phase 4

Đây là physical model mục tiêu canonical; ERD/bảng §4–7 ghi rõ cột/constraint legacy cần migration theo §14.6. Các bảng Saga, Inbox và ràng buộc target được định nghĩa thống nhất ở §4.5–4.7, §7.3 và mục này.

```mermaid
erDiagram
  USERS ||--o{ ORDERS : owns
  ORDERS ||--|| SAGAS : coordinates
  SAGAS ||--o{ SAGA_INTENTS : grants
  SAGA_INTENTS ||--o| SAGA_STEPS : schedules
  SAGA_INTENTS ||--o{ GATE_INVOCATIONS : checks
  ORDERS ||--|| PAYMENT_OBLIGATIONS : requires
  PAYMENT_OBLIGATIONS ||--o{ PAYMENT_ATTEMPTS : contains
  PAYMENT_ATTEMPTS ||--o{ PAYMENT_LEDGER : posts
  PAYMENT_ATTEMPTS ||--o| REFUND_OBLIGATIONS : refunded_by
  MOCK_ACCOUNTS ||--o{ PAYMENT_LEDGER : balances
  ORDERS ||--o{ VERIFIED_EVIDENCE : receives
  ORDERS ||--o{ OUTBOX_EVENTS : emits
  INBOX_MESSAGES ||--o{ NOTIFICATION_TASKS : creates
  NOTIFICATION_TASKS ||--o{ NOTIFICATION_ATTEMPTS : retries
```

### 14.1. Order: ownership, obligation, intent và evidence

**CR-O01-GET-01 — quản trị quyền đọc.** Dùng `users.roles TEXT[]` hiện có, không migration. Tài khoản public có đúng một vai trò danh tính CUSTOMER hoặc OPERATOR. Chỉ OPERATOR được kèm các phần tử `ORDER_READ:<orderId>` với Identifier hợp lệ theo API14 và Order tồn tại khi cấp. So khớp nguyên giá trị, phân biệt hoa thường. Cấm wildcard, khớp tiền tố, vai trò hỗn hợp, service, quyền lạ hoặc sai định dạng. Không cấp quyền qua dữ liệu client.

Chỉ quản trị viên được chỉ định dùng danh tính riêng thuộc nhóm `order_access_admin`. DBA tách quyền quản trị khỏi tài khoản runtime, không dùng superuser hoặc tài khoản chung. Trong một transaction khóa dòng users theo principal_id FOR UPDATE, kiểm danh tính OPERATOR và khi cấp kiểm Order đích FOR KEY SHARE. Thêm đúng một grant nếu chưa có, xóa đúng grant khi thu hồi hoặc đặt status DISABLED khi vô hiệu hóa. Cập nhật updated_at trong cùng transaction. Không ghi đè mảng từ snapshot cũ. Thay đổi trong DB là nguyên tử. Lỗi kiểm tra hoặc thực thi SQL trước COMMIT làm hủy transaction.

Mọi thay đổi phải có audit theo NFR-08. Trước khi thao tác, phải bảo đảm thu thập PostgreSQL LOG và lưu biên nhận psql trong kênh kiểm toán được bảo vệ. Dừng nếu chưa bảo đảm các điều kiện này. Script `infra/postgres/operator-access.sql` phát LOG `applied_pending_commit` kèm thời điểm, quản trị viên, tài khoản đích, thao tác, Order ID khi áp dụng, correlation ID và transaction ID. Sau COMMIT thành công, psql xuất biên nhận `committed` với cùng transaction ID. Đối chiếu hai bản ghi với yêu cầu đã duyệt qua correlation ID. LOG trước COMMIT không chứng minh thay đổi đã commit.

Thu thập LOG và lưu biên nhận nằm ngoài transaction. Lỗi thu thập không tự rollback dữ liệu. Nếu mất kết nối, thiếu bằng chứng hoặc kết quả COMMIT chưa rõ, dừng thao tác, báo DBA và đối chiếu trạng thái trong DB, lịch sử thay đổi, log và biên nhận theo các ID trên. Ghi lại kết quả xử lý trong kênh kiểm toán. Không mặc định thành công, thất bại hoặc chạy lại khi chưa xác minh.

Demo chỉ dùng credential tiêm lúc chạy và hash bằng encoder hiện có, chỉ INSERT khi chưa có, không tự cấp grant, khôi phục quyền hoặc kích hoạt lại khi restart.

Order sở hữu UUID của intent, command, Attempt, Payment Obligation, claim và Gate decision. Các khóa/tham chiếu kỹ thuật tương ứng của Order có kiểu PostgreSQL `uuid` theo migration hiện hành, kể cả invocation UUID do destination sinh. Order serialize nguyên giá trị thành chuỗi UUID canonical khi trao đổi, kể cả con trỏ current Attempt khi có giá trị.

Giữ `orders` làm aggregate root nhưng tách collection có cardinality nhiều để tránh hai nguồn trạng thái:

| Bảng | Khóa/ràng buộc chính | Trách nhiệm |
|---|---|---|
| `order_idempotency` | UNIQUE(owner_principal_id, idempotency_key); payload_hash | Replay snapshot ban đầu sau auth/owner check |
| `payment_obligations` (Order view) | UNIQUE(order_id); current_attempt_id FK nullable | Một nghĩa vụ, con trỏ Attempt hiện hành |
| `payment_attempts` (Order view) | UNIQUE(obligation_id, attempt_id), UNIQUE(obligation_id, ordinal) | Attempt status/evidence/retry authorization |
| `saga_intents` | UNIQUE(saga_id, operation, command_id); key/hash/generation | Durable intent và dispatch right |
| `gate_invocations` | invocation_id PK; UNIQUE(intent_id,target_transaction_id); generation; decision immutable | Mỗi destination transaction có decision riêng; decision cũ không authorize transaction mới |
| `verified_evidence` | UNIQUE(source_service, operation, entity_id, evidence_version) | Evidence intake chống stale overwrite |
| `saga_obligations` | UNIQUE(order_id, type, related_entity_id) | Closure checklist trước terminal |
| `saga_audit` | PK audit_id; actor/reason/old/new/correlation | Manual reconciliation và điều tra |

Saga branch/state, claimToken, generation và lease có **một nguồn chuẩn** tại `sagas`. Nếu `saga_steps` có lease để claim job con, nó phải tham chiếu saga generation và không được cấp quyền branch/terminal độc lập. Lock order: `orders → sagas → obligation → intent/attempt`; DB clock lấy bằng `clock_timestamp()` sau khi khóa đủ guard. Initial claim/takeover tăng generation; continue/renewal không đổi token/generation; renewal yêu cầu lease còn hiệu lực và affectedRows=1.

Confirm transaction khóa `orders→sagas→obligations/evidence`, lấy DB clock sau lock, kiểm Saga token/generation/branch, Order PENDING trước TTL, Capture SUCCEEDED đúng Attempt và Reservation COMMITTED, rồi update Order+Saga và insert canonical Outbox trong cùng commit. TTL claim đổi Order PENDING → EXPIRING, nhánh Saga EXPIRY cùng quyền và đóng forward dispatch trong cùng transaction §8.2; takeover yêu cầu lease hết. Terminal FAILED/EXPIRED khóa cùng thứ tự, kiểm closure checklist/không UNKNOWN và commit Order+Saga+Outbox nguyên tử. `saga_steps` giữ lịch theo intent; claim legacy trên `orders` là projection. Chỉ Saga cấp dispatch/terminal authority.

Compensation lưu `compensation_reason`, `manual_intervention_required`, `next_action_at`; Order chỉ FAILED khi mọi obligation đóng theo D-14. Pricing snapshot nằm ở `order_items.unit_price/currency` và `orders.total_amount`; consent/principal/method nằm trên Order. Recovery không đọc lại catalog hoặc session.

### 14.2. Payment obligation, Attempt, ledger và closure

Payment nhận và lưu nguyên UUID canonical của Payment Obligation, Attempt, intent và command do Order cấp theo kiểu cột hiện có. Capture gắn đúng Attempt; Refund tham chiếu successful Capture Attempt và không sinh Attempt mới. Capture Closure giữ nguyên obligation/Attempt/command/owner, còn `resourceId` trên wire là null. Các identity ledger/account cục bộ giữ quy tắc riêng.

| Bảng | Trường/ràng buộc bắt buộc |
|---|---|
| `payment_obligations` | obligation_id PK; order_id UNIQUE; owner_principal_id; account_id/amount/currency nullable cùng nhau khi GUARD_ONLY; successful_attempt_id nullable; version |
| `payment_attempts` | attempt_id PK; obligation_id FK; ordinal; command_id; key UNIQUE; payload_hash; status; final_at; UNIQUE(obligation_id, ordinal) |
| `payment_ledger` | ledger_id PK; obligation_id; attempt_id/refund_id; direction DEBIT/CREDIT; amount/currency; UNIQUE(obligation_id) WHERE direction=DEBIT; operation identity UNIQUE |
| `refund_obligations` | refund_id PK; successful_attempt_id UNIQUE; amount/currency; status; key UNIQUE; manual flag/reason |
| `operation_journal` | owner+operation+identity UNIQUE; request_hash; immutable response snapshot |
| `closure_tombstones` | obligation_id+operation+attempt_id+command_id UNIQUE (Capture Attempt NOT NULL); closed_generation; no_effect_at; request_hash |

Data dictionary bắt buộc:

| Bảng | Cột tối thiểu và constraint |
|---|---|
| `users` | `principal_id varchar(128) PK`, username UNIQUE, password_hash, display_name, roles TEXT[] (danh tính và grant chính xác theo §14.1), status, created/updated; không lưu session secret dạng rõ |
| `mock_accounts` | `account_id varchar(128) PK`, principal_id logical trusted/UNIQUE (không FK tới Order users), currency, balance numeric CHECK >=0, version bigint |
| `payment_obligations` | obligation_id PK, order_id UNIQUE, owner_principal_id NOT NULL, account_id FK nội bộ, amount CHECK >0, currency, successful_attempt_id nullable, status, version; GUARD_ONLY yêu cầu account_id/amount/currency/successful_attempt_id đều NULL, ACTIVE yêu cầu account_id/amount/currency có giá trị; pointer chỉ tới SUCCEEDED cùng obligation |
| `payment_attempts` | attempt_id PK, payment_id UNIQUE, obligation_id FK, ordinal CHECK >0, command_id, intent_id, idempotency_key UNIQUE, payload_hash, status, reason_code, retryable, debit_evidence, timestamps; UNIQUE(obligation_id,ordinal) |
| `payment_ledger` | ledger_id PK, account_id FK, obligation_id FK, attempt_id/refund_id nullable có CHECK đúng một nguồn, direction DEBIT/CREDIT, status POSTED, amount/currency, operation_key UNIQUE; partial UNIQUE(obligation_id) WHERE direction='DEBIT'; debit/credit append-only, giữ khóa unique suốt đời obligation |
| `refund_obligations` | refund_id PK, obligation_id FK, successful_attempt_id UNIQUE/FK, key UNIQUE, status/reason/manual flag, amount/currency, timestamps |
| `operation_journal` | journal_id PK, owner_service, operation, command_id, intent_id, target_transaction_id, key UNIQUE, request_hash, response_snapshot, final_status, completed_at; UNIQUE(owner_service,operation,command_id,target_transaction_id) |
| `closure_journal` | closure_id PK, idempotency_key UNIQUE, obligation_id FK, operation, attempt_id NOT NULL, command_id, request_hash, status CHECK EFFECT_FOUND/EFFECT_UNRESOLVED/NO_EFFECT, effect_id, reason_code, closed_at nullable khi unresolved |
| `closure_tombstones` | closure_id PK/FK → closure_journal, obligation_id FK, operation CHECK CAPTURE, attempt_id NOT NULL (không FK tới Attempt chưa tồn tại), command_id NOT NULL, request_hash, closed_generation, no_effect_at; UNIQUE(obligation_id,operation,attempt_id,command_id) |

Capture transaction khóa mock account→obligation theo thứ tự ID cố định, kiểm Gate invocation của chính `target_transaction_id`, tombstone và successful pointer; `balance -= amount`, insert POSTED DEBIT, final Attempt/journal và pointer cùng commit. Full Refund khóa cùng rows; `balance += amount`, insert POSTED CREDIT, final Refund/journal cùng commit. CHECK balance và unique debit là lớp bảo vệ cuối; không cập nhật balance ngoài ledger transaction.

Capture/closure khóa hoặc tạo `payment_obligations` bằng upsert theo unique order/obligation rồi `SELECT FOR UPDATE`. Khi obligation chưa có, closure tạo GUARD_ONLY với order_id/obligation_id/owner_principal_id từ Order đã xác thực, không tạo dữ liệu tài chính. Capture xác thực principal/currency qua Gate và mapping mock_accounts do Payment quản lý, không tin client và không cross-DB FK. Capture lấy account lock trước obligation lock; nếu Attempt mới hợp lệ, hydrate GUARD_ONLY sau khi kiểm ownership/Gate/tombstone. Closure chỉ cần obligation → Attempt và không lấy account lock. Closure ghi minimal obligation/tombstone atomically cho NO_EFFECT; Capture muộn cùng identity phải thấy tombstone. Tombstone chỉ chặn Attempt/command tương ứng với generation ≤ closed_generation. Gate không cấp lại quyền cho intent đã đóng. Journal theo closureId/key lưu EFFECT_FOUND hoặc NO_EFFECT bất biến; EFFECT_UNRESOLVED có thể được cập nhật khi có evidence cuối, không ghi tombstone khi Attempt còn IN_PROGRESS/UNKNOWN. Final SUCCEEDED/FAILED bất biến. Trong cùng transaction mock: Gate accepted cho transaction hiện tại → kiểm tombstone/success pointer → cập nhật account balance → ghi ledger → final Attempt/journal. Gate timeout rollback toàn bộ local transaction; decision không được tái sử dụng.

Một refund logic toàn phần khóa account → obligation → successful Attempt/Refund; credit ledger + refund final + journal commit cùng nhau. Refund FAILED final giữ obligation/manual audit, không tạo key v2. Account mock có version/balance CHECK >=0; lock account theo thứ tự ID cố định nếu nhiều row.

### 14.3. Inventory COMMITTED, journal và guard

Các cột `inventory_operations.command_id` và `intent_id` hiện là `varchar(128)` theo Inventory V007, đủ để lưu nguyên 36 ký tự của UUID canonical. `operation_id` là identity của journal; Commit/Undo, resource và closure IDs giữ Identifier theo API14. Inventory dùng `attemptId: null` trên các schema wire yêu cầu trường này.

`reservations` bổ sung `commit_id`, `committed_at`, `undo_id`, `undone_at`, `generation`. `inventory_operations` không còn UNIQUE(order_id, operation) cho mọi thời đại nếu operation có identity riêng; dùng UNIQUE(order_id, operation, command_id) và unique idempotency key. Commit/Release/Cancel/undo/closure đều khóa `inventory_order_guards → reservation → inventory rows theo SKU`.

Physical columns: `inventory(on_hand_quantity,reserved_quantity,sold_quantity,other_commitments)` đều integer non-negative với tổng ≤ on_hand; `reservations` có status CHECK RESERVED/COMMITTED/RELEASED/REJECTED và timestamps phù hợp status; `inventory_operations` có operation_id PK, idempotency_key UNIQUE, command_id, intent_id, generation, payload_hash, final status/reason/response, completed_at và UNIQUE(order_id,operation,command_id). `inventory_closure_tombstones` dùng UNIQUE(order_id,operation,command_id,resource_id) với resource_id NOT NULL (reservationId đã cấp hoặc orderId với Cancel), và tranh cùng guard lock. Phạm vi fencing là ≤ closed_generation. Inventory closure journal theo closure_id PK/idempotency_key UNIQUE, cùng status và snapshot như §14.2, thay obligation/Attempt bằng order_id/resource_id; tombstone tham chiếu closure_id. Index `(status,updated_at)`, journal command/key và guard order_id phục vụ recovery/query.

- Commit: RESERVED→COMMITTED, giảm reserved_quantity và tăng sold_quantity (hoặc journal cam kết tương đương) trong cùng transaction; không tăng available.
- Release/Cancel: chỉ RESERVED→RELEASED; COMMITTED trả `RESERVATION_COMMITTED`.
- Undo: COMMITTED→RELEASED trước terminal, đúng Commit/branch/Gate; đảo sold effect đúng một lần; key `inventory:undo-commit:{orderId}:{reservationId}:{commitId}:v1` UNIQUE (varchar(512)), lưu commit_id và undo_id cùng final journal. Query theo operation_id hoặc idempotency_key, trả UNDO_NOT_ALLOWED khi sai Commit hoặc branch/Order không cho undo.
- Cancel guard tồn tại cả khi chưa có Reservation; Reserve muộn bị từ chối.
- Closure journal/tombstone cạnh tranh trên cùng guard/reservation lock; GET 404 không thay thế closure.

Constraint/check và reconciliation test phải chứng minh available không âm, không release hai lần, không undo CONFIRMED, không orphan RESERVED sau observation window và không COMMITTED trên FAILED/EXPIRED sau closure checklist.

### 14.4. Notification storage

Notification module sở hữu `notification_db` (hoặc schema riêng chỉ Notification role truy cập):

| Bảng | Ràng buộc |
|---|---|
| `inbox_messages` | inbox_id PK; UNIQUE(consumer_name,event_id); payload_hash (canonical business payload đã xác minh); envelope_dedupe_hash (canonical envelope hoàn chỉnh, không gồm AMQP metadata và chính dedupe hash); event_type/version; raw_ref; received_at/processed_at/retain_until; disposition theo §7.3 |
| `notification_tasks` | task_id PK; stable notification_id UNIQUE; inbox_id FK (không UNIQUE); notification_type/channel; UNIQUE(inbox_id,notification_type,channel); status/next_attempt_at/claim_token/lease_until/result |
| `notification_attempts` | UNIQUE(task_id,sequence_no); started/finished/outcome/redacted_error |
| `notification_quarantine` | quarantine_id PK; event_id nullable; observed_hash/original_hash; reason; raw_body_ref hoặc encrypted raw bytes; AMQP metadata jsonb; fingerprint; size; audit timestamps |

Inbox + Task commit cùng transaction trước ACK. Task worker claim/lease/retry độc lập broker redelivery; crash sau ACK vẫn phục hồi Task. Cùng consumer/eventId và cả hai hash replay không thêm Task; khác hash vào quarantine. Retention chỉ xóa khi dedupe window hết, Task final và không điều tra.

Quarantine inline raw bytes chỉ đến giới hạn cấu hình; lớn hơn phải ghi nguyên vẹn vào blob/object storage bền vững, mã hóa và lưu `raw_body_ref+checksum+size` trong cùng durability boundary trước ACK. Metadata AMQP cần thiết được redaction, quyền đọc theo least privilege và audit; không cắt body rồi coi là đã lưu. Nếu storage/quarantine transaction lỗi, consumer pause và không ACK.

#### Admission cho quarantine ngoài DB

[CR-H06-64-01](../quality/issue-64/admission-change-request.md) xác định mô hình đích.
Chỉ áp dụng trong môi trường cô lập, mặc định tắt. Chưa cấp quyền bật external ACK.
Các đường ghi liên quan chỉ chấp nhận READ COMMITTED và từ chối mức cô lập khác.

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

**Chuyển đổi và phục hồi.** Trước khi mở đường ghi, cô lập mọi writer cũ ở DB và
storage. Đối soát cùng mốc namespace, ref legacy kể cả khác UUID, toàn bộ lịch sử
fence, object/version, key và quyền. Không suy COMMITTED từ ref cũ. Khi restore lệch
hoặc chưa loại trừ writer cũ, giữ OFF, pause và bảo vệ dữ liệu. Rollback ứng dụng
không được gỡ guard, xóa fence, ref, object hay audit. Mọi giới hạn policy còn TBD
giữ nguyên. Xem [điều kiện chuyển đổi và rollback](../quality/issue-64/admission-change-request.md#impact-chuyển-đổi-và-rollback).

### 14.5. Transaction SQL chuẩn

Gate lưu invocation theo destination transaction và giữ nguyên invocation/decision khi replay. Transaction mới có invocation và target transaction mới. Evidence giữ nguyên `evidenceId` Identifier do nguồn cung cấp và duy trì ánh xạ định danh logic `(sourceService, evidenceId)` tới PK UUID nội bộ `verified_evidence.evidence_id` của Order theo yêu cầu B1 tại §14.5.1. PK nội bộ phục vụ liên kết lưu trữ/audit; wire và replay giữ nguyên identity của nguồn. Canonical intent/command/Attempt references giữ nguyên identity do Order cấp; giữ nullable theo operation và giữ riêng command, Gate, Closure và Evidence hashes.

Confirm không dùng một UPDATE đọc snapshot cũ. Transaction chuẩn: lock Order→Saga→evidence, lấy `clock_timestamp()` sau lock, kiểm Capture SUCCEEDED matching và Reservation COMMITTED matching, rồi update terminal + insert Outbox. SQL §8.2 dùng authoritative Commit evidence theo đúng identity, không dựa vào status projection; kiểm affectedRows và rollback Order/Saga/Outbox nếu sai.

Gate là ngoại lệ có chủ ý: Payment/Inventory giữ local transaction/lock qua HTTP Gate ngắn; Order Gate dùng transaction riêng và không callback. Gate timeout/lock timeout rollback destination transaction. Closure/compensation dùng operation Gate riêng.

`saga_intents(intent_id PK,saga_id FK,operation,command_id,business_key,payload_hash,status,attempt_id,dispatch_generation,dispatch_authorized_at,created_at)` có UNIQUE(saga_id,operation,command_id). `gate_invocations(invocation_id PK,intent_id FK,target_transaction_id,generation,claim_token_hash,decision,reason_code,decided_at)` có UNIQUE(intent_id,target_transaction_id); ACCEPTED chỉ hợp lệ cho đúng target transaction và generation. `verified_evidence(evidence_id PK,source_service,order_id,intent_id,operation,command_id,attempt_id,resource_id,entity_id,evidence_version,command_payload_hash,evidence_hash,status,reason_code,amount,currency,observed_at,received_at)` unique theo source/operation/entity/version. `saga_audit(audit_id PK,order_id,actor,action,reason,evidence_ids,created_at)` là append-only.

#### 14.5.1. B0 — Lịch sử proof tại owner (thiết kế logic)

`journal_proof_history` là tên đề xuất cho projection append-only của authoritative operation/closure journal trong chính DB owner. Projection lưu đủ immutable lookup và proof snapshot API14 §13.4, gồm original intent/command/key/hash, result hoặc closure/tombstone, evidenceId/version/hash/observedAt. Authority cho stock, ledger và guard vẫn nằm ở các journal/record tương ứng. Không có cross-database FK hoặc query. B0 chưa quy định DDL, migration hay triển khai adapter.

| Identity logic | Quy tắc |
|---|---|
| `(source_service, operation, entity_id, resource_version)` | Unique trong stream bằng chứng; cùng original operation cho closure. |
| `(intent_id, resource_version)` | Unique tại owner; lookup đồng thời xác minh operation/command. |
| `(source_service, evidence_id)` | Identity logic, với wire `evidence_id` unique trong mỗi owner xuyên operation. Hai owner có thể cấp cùng wire ID cho hai snapshot độc lập. |

**Yêu cầu compatibility của B1 tại Order.** Hiện tại `storageId(evidenceId)` chỉ dựa vào wire ID, nên xác thực source sau khi đọc PK chưa đủ để lưu hai bằng chứng hợp lệ cùng wire ID. B1 phải phân giải và dedupe theo cặp authenticated source/wire ID, kể cả khi có ghi đồng thời, và giữ đúng source isolation. Khi tìm bản ghi legacy theo UUID lưu trữ cũ, chỉ nhận record nếu source đã xác thực và wire ID gốc trong envelope cùng khớp; row của source khác không được coi là duplicate hay conflict của caller. Giữ nguyên UUID lưu trữ đã cấp cho cả wire ID UUID và non-UUID, các tham chiếu audit và exact replay của original envelope. Không rewrite lịch sử. B0 chỉ quy định kết quả compatibility, chưa chọn thuật toán ánh xạ mới hoặc thay đổi schema.

| Operation | entity_id | Nguồn authoritative |
|---|---|---|
| CAPTURE | attemptId | Payment Attempt, obligation/ledger và operation journal |
| REFUND | refundId | Refund journal và successful Capture/ledger binding |
| RESERVE / COMMIT / RELEASE / UNDO_COMMIT | reservationId | Inventory operation journal và reservation/stock guard |
| CANCEL | orderId | Inventory Order guard và Cancel journal |
| Closure | entity của original operation | Closure journal và tombstone khi NO_EFFECT, cùng stream với operation gốc |

Theo `OrderEvidenceIntake.readStream`, Order đọc cùng source/operation theo entity **hoặc** intent, rồi yêu cầu cả entity lẫn intent khớp. Giữ một intent/command gốc ổn định trong mỗi stream được phép; retry, query và closure không sinh stream thay thế. Nếu xuất hiện trường hợp nghiệp vụ hợp lệ với nhiều intent dùng cùng source/operation/entity, báo mâu thuẫn theo AGENTS §13 trước khi mở compatibility; không reset counter hoặc che conflict bằng version mới.

Cấp version từ 1 dưới canonical owner lock, trong cùng local transaction với effect, observation hoặc guard/tombstone và ghi immutable snapshot. Commit mới mới xuất bản version; rollback không để lại proof/version đã commit, replay không cấp version mới. Version là số nguyên không âm tối đa 64 chữ số trên wire, độc lập với timestamp và fencing generation. Không giả lập version 0, backfill metadata chưa xác minh, đổi hash hoặc rewrite identity legacy.

Giữ proof còn cần cho open obligation, retry, in-flight command, reconciliation, investigation và backup/replay theo [policy #67](../quality/issue-67/retention-policy.md). Q-04 và retention threshold vẫn TBD. Restore effect/journal/guard/proof/counter từ boundary nhất quán trước khi mở ingress. Missing history hoặc counter/proof mismatch sau restore phải fail closed; tránh tái dùng version/cùng evidence ID với nội dung khác.

#### 14.5.2. CR-49-C/O — liên kết bất biến, SEND và lịch sử quyết định

Delta logic đi cùng [API14 §13.4](14-api-event-contract.md#134-gate-closure-và-evidence). Chỉ dành cho cohort cô lập sau review và tích hợp contract. Tên bảng mới dưới đây là tên logic của migration kế tiếp, không mô tả schema đã deploy. Không chia sẻ DB, FK, transaction hay quyền đọc giữa dịch vụ.

**Order.** Các trường bên dưới bắt buộc trừ null theo scope. UUID kỹ thuật lưu bằng UUID, Identifier tối đa 128, key tối đa 512, H/K hex thường 64 ký tự, generation BIGINT dương, timestamp UTC từ DB. Các bản ghi liên kết/lịch sử chỉ thêm, cấm sửa, xóa hoặc truncate trong runtime.

| Quan hệ | Dữ liệu và ràng buộc |
|---|---|
| `closure_dispatch_bindings` | PK c_intent_id, UNIQUE c_command_id, UNIQUE o_intent_id, UNIQUE closure_id, UNIQUE closure_key. Lưu saga_id, order_id, o_command_id, original_operation, destination_service, original_key, original_payload_hash H, closure_request_hash K, hash_schema_version = canonical-v1, attempt_id, obligation_id, owner_principal_id, resource_id, created_at. Hai FK đến saga_intents và cùng saga của Order. Kiểm cặp command/intent, key, scope, hash và cùng Saga bằng khóa ghép hoặc trigger ràng buộc trong giao dịch. C và O khác intent và khác command. Không ánh xạ một O sang C khác sau takeover. |
| `closure_dispatch_sends` | PK send_attempt_id tham chiếu saga_attempts loại SEND của step C. FK c_intent_id đến binding. Lưu generation, original_dispatch_generation quan sát khi gửi và authorized_at. Index (c_intent_id,generation). Nhiều SEND cùng generation có trace riêng, không ghi đè trace cũ. |
| `closure_gate_bindings` | PK invocation_id FK gate_invocations, FK c_intent_id đến binding. Invocation phải có intent_id = C, destination đúng, giữ UNIQUE(intent_id,target_transaction_id) và decision_id duy nhất. K lấy từ binding bất biến. Index (c_intent_id,invocation_id). Ghi cùng decision và audit kể cả DENIED có binding hợp lệ. Chỉ ACCEPTED mới bắt buộc có SEND C đã commit ở đúng generation. Không tự gán một send_attempt_id khi có nhiều lần gửi cùng g. |
| `closure_evidence_bindings` | PK evidence storage UUID của verified_evidence, FK c_intent_id, lưu closure_generation, resource_version, K và closed_generation bắt buộc với NO_EFFECT, null với hai trạng thái còn lại. Giữ unique namespace source/evidenceId và stream §14.5.1. Không lấy wire ID làm PK hoặc receipt làm chứng cứ quyền. |

1. Khóa theo thứ tự chuẩn Order → Saga → obligation/Attempt → obligations → intents → Evidence, giữ thứ tự xác định trong từng tập. Khóa binding sau intent liên quan, trước đánh giá quyền, đọc clock sau khi đã lấy đủ khóa. Không đảo thứ tự trong intake, Gate hay dispatcher. Tạo C và binding cùng transaction khi O đã có quyền SEND bền vững. C.request_payload đúng mười trường ổn định, C.payload_hash = H. Không lưu claimToken trong binding, proof hoặc audit. Kiểm O và C đúng canonical-v1, không lấy original_key hoặc H từ dữ liệu caller để thay bản ghi gốc. Ràng buộc scope như API14, CAPTURE tham chiếu đúng Attempt trong obligation của Order. Dùng CHECK với IS NULL/IS NOT NULL tường minh. Không trông vào UNIQUE trên cột nullable để chặn duplicate.
2. Khi cấp SEND cho C, kiểm lại quyền dưới khóa. Commit step, trace SEND, dispatch_generation và closure_dispatch_sends atomically. Không có SEND khi rollback. Sau commit mới được gọi mạng. Nếu C đã được gửi mà chưa rõ kết quả thì giữ O ở trạng thái cần đối soát, không cấp lại forward O chỉ vì takeover. Không thay token/lease bằng thông tin trong lookup lịch sử.
3. Gate đọc lại O, C, binding và scope. So đúng cả ba header trước replay. Với invocation mới cần C.dispatch_generation = g hiện hành, latest O.dispatch_generation ≤ g, SEND C đã commit, branch và fence hợp lệ. Không cấp quyền từ GET hoặc từ decision cũ. Giữ hash Gate trên body theo API14 và so riêng binding trong cùng transaction. Exact replay vẫn đọc được sau mất lease, không cấp lại quyền. ID xung đột không tạo audit quyết định thứ hai. Timeout hoặc thiếu dữ liệu đều fail closed.
4. Intake xác thực và lấy B0 ngoài transaction. Trong transaction khóa lại, so O và binding duy nhất, K, owner, scope và lịch sử SEND/ACCEPTED của C tại generation trong proof. Có thể có nhiều ACCEPTED vì rollback đích. Không chọn đại một invocation hoặc suy effect từ ACCEPTED. Xác minh transaction thắng thuộc trách nhiệm owner theo quy tắc dưới đây. Ghi Evidence và closure_evidence_bindings cùng transaction. Khi NO_EFFECT phải kiểm closedGeneration = closure.generation ≥ latest dispatch O dưới khóa, kể cả khi O được cấp lại trong lúc B0 đang chạy. Kiểm lại coverage khi dùng proof cho transition sau đó. Nếu thiếu coverage, giữ mở để đối soát, không nâng generation trên snapshot hoặc tạo C thay thế. Không dùng lease hiện tại để bác bỏ một fact lịch sử hợp lệ.

**Inventory và Payment.** Bổ sung projection append-only `closure_proof_bindings` trong từng DB owner. PK (original_intent_id, resource_version) liên kết snapshot §14.5.1. UNIQUE invocation_id, UNIQUE (c_intent_id,target_transaction_id), UNIQUE decision_id. Lưu closure_id, c_intent_id, c_command_id, original_command_id, operation, original_key, closure_key, H, K, owner, scope, generation, invocation_id, target_transaction_id, decision_id và decided_at của ACCEPTED. Một binding ổn định cho mỗi closure_id, c_intent_id, c_command_id, closure_key và original_intent_id qua mọi version, bảo đảm bằng quan hệ cha bất biến có các khóa unique riêng. Không thêm unique trên generation. Không FK đến Order. Không yêu cầu Payment Attempt row tồn tại trước guard.

- Inventory dùng khóa Order của command gốc, scope (order_id, operation, command_id, resource_id) và đối chiếu inventory_closure_journal/tombstones V011–V012. Payment khóa obligation/Attempt hoặc guard tối thiểu cùng phạm vi (obligation_id, CAPTURE, attempt_id, command_id) như V004. Đối chiếu owner principal trước khi sử dụng, không tạo Attempt, debit, stock mutation hoặc đổi current pointer từ Closure.
- Dưới cùng khóa, exact final replay không gọi Gate mới và không tăng version. Chuyển observation chưa final sang version mới cần invocation/target mới. Commit decision reference, journal, projection, B0 và tombstone nếu NO_EFFECT atomically. Rollback không để lại phiên bản hoặc guard mới. Chỉ trả B0 Closure nếu join đúng một quyết định đã commit của transaction thắng và toàn bộ tuple khớp. Nếu metadata thiếu thì fail closed. Không thêm field vào proof 20 trường. Order tin owner đã xác thực để xác nhận transaction thắng, không suy invocationId từ generation.
- Nếu O thắng, giữ proof gốc riêng. Quy tắc SUCCEEDED/IN_PROGRESS của Architecture 17 mô tả kết quả O, không phải enum trả về của Closure. EFFECT_FOUND cần effect đã xác minh, EFFECT_UNRESOLVED không được ghi tombstone. Tombstone chỉ chặn đúng scope và generation được bao phủ. ATT-1 không sửa ATT-2. Không suy FAILED retryable hay cấp Refund từ NO_EFFECT.

**Migration và rollback.** Migration append-only kế tiếp từng DB sau review, không sửa checksum cũ. Trên baseline này mốc đã dùng là Order V013, Inventory V012 và Payment V009. Kiểm lại số trước PR migration. Test fresh và upgrade với dữ liệu legacy, trigger append-only, race trùng khóa, rollback từng điểm ghi và chống xóa. Không backfill C, K, g, invocation hoặc metadata từ giá trị hiện tại. Row thiếu liên kết chỉ được đối soát, không cho effect. Triển khai schema trước reader/validator trước sender. Cả hai chiều cùng phiên bản mới được mở cohort cô lập. Khi rollback, ngừng admission, drain, giữ query và mọi binding/journal/proof để phục hồi. Không downgrade sang POST thiếu header, không replay effect hoặc xóa tombstone. Giữ retention §14.7.

### 14.6. Migration plan bổ sung

Không sửa V001–V005 hoặc checksum. Kế hoạch theo expand/backfill/validate/contract:

1. Tạo bảng/cột nullable, index/constraint mới chưa phá code cũ.
2. Backfill owner/pricing/consent chỉ từ dữ liệu có nguồn xác minh; record thiếu chuyển audit/manual, không dựng giả.
3. Tạo Payment obligation cho Capture legacy; mỗi Capture thành Attempt ordinal 1, giữ ID/key/hash/result.
4. Backfill successful pointer/ledger từ final SUCCEEDED và xác minh không có duplicate; nếu vi phạm thì dừng migration.
5. Thêm unique successful debit partial index và FK/refund constraint, validate.
6. Bổ sung Inventory COMMITTED/operation journal; Reservation legacy của CONFIRMED chỉ chuyển khi có bằng chứng, không tự coi RESERVED là COMMITTED.
7. Deploy code đọc kép/ghi schema mới theo kế hoạch; sau kiểm chứng mới bỏ constraint/cột legacy bằng migration sau.
8. Backfill `sagas` từ claim legacy, so khớp token/generation/lease rồi chuyển mọi claim/TTL/terminal query sang Saga; chỉ sau quan sát mới bỏ hoặc giữ cột Order ở chế độ projection read-only.
9. Tạo Inbox surrogate PK, backfill Task FK/cardinality và stable notification identity trước khi bỏ FK/UNIQUE cũ; dữ liệu quarantine raw được chuyển sang storage bền vững có checksum/reference.

Migration failure rollback transaction hoặc dừng Flyway; không sửa history. Demo seed cập nhật principal, catalog snapshot, obligation/Attempt và Notification Task nhưng chỉ trong profile demo/test.

### 14.7. Index, retention và recovery

Index due scan: Saga lease/next action; intent dispatch; Attempt/Refund query; Outbox NEW/claim; Notification Task status/nextAttempt/lease. D-03 chỉ retry lỗi tạm thời, D-04 chỉ Payment UNKNOWN, D-06 cho TTL/compensation; không dùng một lịch chung.

Không cleanup obligation mở, journal/tombstone trong replay window, Refund unresolved, Outbox chưa publish, Inbox/Task cần dedupe, quarantine/audit đang điều tra. Retention cấu hình theo loại dữ liệu; không dùng giá trị cá nhân. Cleanup recheck dưới lock và không cross-DB JOIN.

## 15. Implementation gap và kiểm chứng

Dev hiện có Order/Saga persistence, Inventory Reserve/Release/Cancel và một bảng Payment Capture UNIQUE(order_id). Chưa có đầy đủ auth, multi-Attempt/ledger, Commit/undo, Gate/Closure, Refund, Notification DB. Tài liệu này là target schema/migration plan, không chứng minh migration/runtime đã chạy.

Cross-review canonical nằm ở [14 §14](14-api-event-contract.md); RabbitMQ mapping ở [16](16-rabbitmq-design.md). Contract test phải kiểm ID/key/hash/enum/error/amount/time/lock order, 10 replay, 1.000 race Order mới, crash boundaries, migration empty+upgrade và retention safety.
- [Saga Workflow and Compensation](10-saga-workflow-and-compensation.md)
- [Sequence Diagrams](11-sequence-diagrams.md)
- [Acceptance Criteria](12-acceptance-criteria.md)
