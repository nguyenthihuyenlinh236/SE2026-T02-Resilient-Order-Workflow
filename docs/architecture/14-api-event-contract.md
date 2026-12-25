# 14 – API Contract và Event Contract

## 1. Mục tiêu và nguyên tắc thiết kế

Tài liệu thống nhất cách các service trao đổi trong Resilient Order Workflow, bao gồm API đồng bộ, command nghiệp vụ, domain event, dữ liệu trao đổi, lỗi, timeout, idempotency và tương thích schema.

**Thứ tự nguồn chân lý:** BA là nguồn chuẩn nghiệp vụ; State Machine, Saga Workflow và Sequence Diagram là nguồn chuẩn workflow/guard; tài liệu API Contract này là nguồn chuẩn interface, schema, header và HTTP error; Database Design là nguồn chuẩn persistence/constraint; RabbitMQ Design là nguồn chuẩn messaging topology/delivery; Acceptance Criteria là nguồn chuẩn nghiệm thu. Nếu các nguồn mâu thuẫn, xử lý bằng Change Request theo `AGENTS.md`; API Contract không tự thay đổi workflow hoặc quyết định nghiệp vụ.

Các nguyên tắc bắt buộc:

1. Order Service là nơi điều phối Saga và là chủ sở hữu trạng thái Order.
2. Inventory Service là nơi sở hữu trạng thái Reservation; Payment Service là nơi sở hữu kết quả capture/refund.
3. Service không đọc trực tiếp database của service khác. Service gọi API hoặc nhận message theo contract.
4. Các thao tác có tác dụng phụ (reserve, capture, release, refund) phải có idempotency key ổn định; retry cùng hành động dùng lại đúng key.
5. Timeout không chứng minh thao tác thất bại. Kết quả chưa xác minh phải được biểu diễn là `UNKNOWN`, sau đó query/đối soát.
6. Thay đổi trạng thái Order và ghi domain event tương ứng vào Outbox phải nằm trong cùng transaction.
7. Không phát domain event cho mỗi lần retry kỹ thuật. Event chỉ phản ánh thay đổi nghiệp vụ đã commit.
8. Tài liệu này không quy định broker/topic/queue hoặc triển khai Controller, producer, consumer.

### 1.1. Phân biệt API, command và event

| Khái niệm | Ý nghĩa trong dự án | Ví dụ |
|---|---|---|
| API | Giao diện request/response mà service cung cấp | `POST /internal/v1/reservations` |
| Command | Yêu cầu một service thực hiện một hành động nghiệp vụ | `ReserveInventory`, `CapturePayment` |
| Domain event | Sự thật nghiệp vụ đã xảy ra và được commit | `OrderConfirmed` |
| Thông báo kỹ thuật | Thông tin vận hành như retry vượt ngưỡng, worker lỗi | Không phải domain event |

Trong bản thiết kế hiện tại, các bước Saga giữa Order–Inventory–Payment được mô tả theo request/response đồng bộ. Vì vậy, các command dưới đây được thực hiện qua API nội bộ; **không tạo thêm command message qua broker** nếu nhóm chưa quyết định chuyển sang điều phối bất đồng bộ. Domain event được phát qua Outbox cho Notification Service.

## 2. Sơ đồ trách nhiệm giao tiếp

| Bên gọi/phát | Bên nhận | Giao tiếp | Mục đích |
|---|---|---|---|
| Client | Order Service | Public API | Tạo và tra cứu Order |
| Order Service / Saga Orchestrator | Inventory Service | Internal API / command | Reserve, query, release và Cancel theo Order |
| Order Service / Saga Orchestrator | Payment Service | Internal API / command | Capture, query và refund Payment |
| Order Service / Outbox Publisher | Notification Service | Domain event | Thông báo Order đã kết thúc một nhánh nghiệp vụ |
| Notification Service | Consumer inbox | Lưu trữ nội bộ | Chống xử lý event trùng |

Order Service không phát `OrderCreated` trong contract domain event tối thiểu hiện tại: việc tạo Order ở `PENDING` chưa phải một kết quả cuối cần Notification Service xử lý theo các sequence diagram đã thống nhất. Ba domain event kết thúc được xác định tại State Machine là `OrderConfirmed`, `OrderFailed`, `OrderExpired`.

## 3. Quy ước chung cho API

### 3.1. Quy ước đường dẫn và định danh

- Prefix public: `/api/v1`.
- Prefix nội bộ đề xuất: `/internal/v1`.
- Các đường dẫn dưới đây là đường dẫn logic; Dev xác nhận base URL, service discovery và cách xác thực nội bộ.
- ID dùng kiểu chuỗi trong JSON: `orderId`, `reservationId`, `paymentId`, `refundId`.
- Thời gian dùng ISO-8601 UTC, ví dụ `2026-10-29T10:15:30Z`.
- Tiền (nếu mô hình đơn hàng có giá) dùng decimal dạng chuỗi và currency rõ ràng; không dùng số thực dấu phẩy động.

### 3.1.1. Kiểu dữ liệu và validation dùng chung

| Kiểu logic | Kiểu JSON | Quy tắc |
|---|---|---|
| Identifier | string | Không rỗng, tối đa 128 ký tự; dạng `^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$`; Order sinh orderId và reservationId một lần trước Reserve; Payment sinh paymentId/refundId. Inventory lưu caller reservationId, không sinh lại. |
| Idempotency key | header string | Bắt buộc với POST có tác dụng phụ; 1–512 ký tự ASCII hiển thị được, không có khoảng trắng hoặc ký tự điều khiển; giữ nguyên khi retry cùng hành động. |
| UUID kỹ thuật canonical | string | Đúng 36 ký tự hex lowercase theo `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`, parse UUID và serialize lại phải bằng chính xác chuỗi đầu vào; không trim, đổi hoa/thường, ép kiểu hoặc ánh xạ Identifier sang UUID. Không giới hạn version/variant. |
| commandId legacy / correlationId | string | Không trắng, tối đa 128 ký tự; header nội bộ chỉ nhận ASCII hiển thị. Quy tắc commandId của event giữ theo §8.2. |
| quantity | integer | Số nguyên dương; không chấp nhận float, chuỗi số, 0 hoặc âm; tối đa 2147483647, tổng sau gộp mỗi SKU cũng không vượt giới hạn này. |
| amount | decimal string | Khớp toàn bộ chuỗi theo regex `^(0\|[1-9][0-9]{0,11})(\.[0-9]{1,2})?$`; giá trị lớn hơn 0; không dùng float/double. |
| currency | string | ISO 4217 viết hoa gồm 3 chữ cái; hiện chỉ hỗ trợ `VND`. |
| timestamp | string | ISO-8601 UTC có hậu tố `Z`; phải parse được. |
| enum/status | string | Chỉ nhận tập giá trị được endpoint/state machine công bố. |

Trong Saga canonical, `intentId`, `commandId`, `attemptId`, `obligationId` của Payment Obligation, `claimToken`, `invocationId` và `decisionId` của Gate dùng UUID kỹ thuật canonical trong request, response, path/query và header tham chiếu. Quy tắc này áp dụng cả cho public Payment Attempt và `currentAttemptId` khi có giá trị. Giữ nullable theo schema của từng operation. UUID canonical sai định dạng trả `400 VALIDATION_ERROR`; lỗi mismatch, hash, quyền, conflict, fencing và không tìm thấy vẫn theo endpoint.

Order sinh intent, command, Attempt, Payment Obligation, claim token và Gate decision ID. Destination sinh invocation ID cho mỗi local transaction. Mọi service lưu/echo nguyên identity do owner cấp. Replay giữ invocation đã lưu; transaction đích mới dùng cả invocation ID và targetTransactionId mới. Retry/takeover giữ stable identity, key và business hash; chỉ đổi fencing theo quyền hiện hành.

`orderId`, `reservationId`, `paymentId`, `refundId`, `commitId`, `undoId`, `targetTransactionId`, `evidenceId`, `closureId` và `ownerPrincipalId` giữ kiểu Identifier. Kiểu UUID mới không áp dụng cho legacy/event commandId, Operator reconciliation decisionId hoặc ID cục bộ chỉ vì trùng tên trường.

Quy tắc `items` của Create Order/Reserve: mảng 1–100 object non-null; mỗi item có sku string không trắng, tối đa 128 ký tự và quantity integer dương ≤2147483647. Gộp SKU trùng rồi sắp theo SKU trước khi hash/khóa; tổng không được tràn integer. SKU phân biệt hoa/thường, không tự trim. storeId string bắt buộc không trắng, tối đa 100 ký tự; không chọn kho ngầm. Không ép number/boolean thành string; field ngoài schema trả 400.

Key nội bộ giữ nguyên công thức tại mục 10.1, không cắt ngắn. Với ID tối đa 128 ký tự, key Release dài tối đa 278 ký tự và Refund 275 ký tự, đều nằm trong giới hạn 512. Công thức ghép key giữ nguyên, kể cả với thành phần UUID dài 36 ký tự. Validation HTTP và cột lưu key phải hỗ trợ cùng giới hạn này. Khi đưa key vào path tra cứu, client percent-encode toàn bộ key như một path segment; server giải mã trước khi so khớp key gốc.

### 3.1.2. Canonical JSON và SHA-256

Áp dụng cách sắp xếp property và biểu diễn string của [RFC 8785](https://www.rfc-editor.org/rfc/rfc8785) (JCS), với hồ sơ chỉ có JSON integer thay cho quy tắc chuyển số qua IEEE 754 của JCS. Sau khi validate schema, chiếu đúng preimage theo bảng dưới và serialize thành UTF-8 không BOM:

- Array giữ nguyên thứ tự; riêng `items` gộp SKU trùng bằng phép cộng integer có kiểm tra tràn, sau đó sắp tăng theo SKU, so theo đơn vị mã UTF-16 không dấu. Mỗi item chỉ có `sku` và `quantity`. SKU phân biệt hoa/thường, không trim hay chuẩn hóa Unicode.
- Object sắp tăng theo tên property chưa escape, so theo đơn vị mã UTF-16 không dấu ở mọi cấp. Từ chối duplicate keys, UTF-8 lỗi và surrogate lẻ. Không NFC/NFD, không escape dấu `/` hay Unicode thông thường. Escape `"`, `\` và control U+0000–U+001F theo JCS: dùng `\b`, `\t`, `\n`, `\f`, `\r` khi có, còn lại dùng `\u00xx` với hex lowercase. Không thêm whitespace giữa token hoặc newline cuối; giữ whitespace trong string.
- Integer dùng chữ số thập phân chính xác theo schema, không exponent, phần lẻ, dấu cộng hay số 0 đầu; zero serialize thành `0`. Không làm tròn qua float/double. Amount là decimal **string** đã validate, giữ nguyên chữ số và scale (ví dụ `"250000.00"`). Boolean và null lần lượt là `true`, `false`, `null`. Field vắng khác field có null; từ chối thiếu field bắt buộc và giữ nguyên null ở field nullable. Không tự thêm default vào preimage.
- SHA-256 tính trên đúng byte UTF-8 của preimage canonical, hiển thị 64 ký tự hex lowercase. Với object, bảng liệt kê tập property; thứ tự byte tuân quy tắc sắp xếp ở trên. `operation` là literal của bảng; path ID dùng giá trị đã giải mã và validate.

| Business operation | Preimage |
|---|---|
| Reserve | Object `{operation:"RESERVE",orderId,reservationId,storeId,items,intentId}` |
| Release | Array `["RELEASE",orderId,reservationId,intentId,commandId]`; reservationId lấy từ path |
| Cancel | Array `["CANCEL",orderId,reason,intentId,commandId]` |
| Commit | Object `{operation:"COMMIT",orderId,reservationId,commitId,intentId}` |
| Undo Commit | Object `{operation:"UNDO_COMMIT",orderId,reservationId,commitId,undoId,reason,intentId}` |
| Capture | Object `{operation:"CAPTURE",orderId,obligationId,attemptId,ownerPrincipalId,amount,currency,intentId,commandId}` |
| Refund | Object `{operation:"REFUND",orderId,paymentId,reason,intentId,commandId}`; paymentId lấy từ path, amount/currency được xác minh từ Capture thành công |

Dùng nguyên chuỗi UUID canonical đã validate cho các field kỹ thuật thuộc preimage; cùng một chuỗi đi vào key và hash khi công thức có tham chiếu field đó. Business identity, key và hash giữ nguyên khi retry/takeover. Đối chiếu commandId và intentId với journal ngay cả ở operation có preimage không chứa commandId. Tracing, claimToken, generation và Gate invocation không thuộc business hash. Khi replay legacy, chọn công thức theo `hash_schema_version` đã lưu; giữ nguyên snapshot/hash, không backfill hoặc áp công thức target vào record cũ.

| Hash | Preimage / kiểm tra |
|---|---|
| Business `payloadHash` | Receiver xác thực caller, kiểm schema, tự tạo preimage và tính lại hash trước Gate/effect hoặc replay. Kiểm key, operation và identity với journal. |
| Gate request hash | Hash cục bộ trên toàn body Gate đã validate, gồm invocation/transaction, fencing và tham chiếu `payloadHash`. Order so tham chiếu với hash của intent đã lưu; Gate request hash chỉ dùng cho replay đúng invocation. Transaction mới dùng invocation mới. |
| Closure request hash | Hash cục bộ trên body Closure đã validate, loại `claimToken` và `generation` để một closure key giữ nguyên qua takeover. Kiểm fencing riêng khi cấp quyền; đối chiếu `payloadHash` với command/intent đã lưu tại owner có thẩm quyền. Khi journal đích chưa tồn tại, dùng đối chiếu qua Order Gate trước khi ghi tombstone. |
| Event `payloadHash` | Canonical hóa riêng object `payload`; consumer tính lại và xác minh hash trong envelope trước khi tạo Task. |
| Inbox `envelopeDedupeHash` | Hash toàn envelope đã xác minh, gồm event `payloadHash`; lưu riêng trong Inbox, loại metadata AMQP và không có trường dedupe hash trong preimage. |
| Evidence `evidenceHash` | Hash toàn body evidence đã validate trừ `evidenceHash`; `commandPayloadHash` là tham chiếu intent gốc và được đối chiếu riêng. |

Với business mutation, Gate, Closure và Evidence, hash bắt buộc sai định dạng, sai kết quả tính lại hoặc sai hash tham chiếu của đúng intent trả `400 INVALID_PAYLOAD_HASH` trước side effect. Hash hợp lệ cho preimage mới nhưng cùng key đã ràng buộc với preimage khác trả `409 IDEMPOTENCY_KEY_CONFLICT`. Business receiver kiểm hash tự tính rồi đối chiếu key/journal trước khi xin quyền Gate mới. Gate, Closure và Evidence phân biệt hash của request hiện tại với hash tham chiếu; đối chiếu tham chiếu với owner đã lưu, không băm toàn request để thay hash command gốc. Identity sai, lỗi fencing và lỗi quyền vẫn dùng mã riêng tại từng endpoint.

### 3.1.3. Test vectors canonicalization

Các cột dưới là input, canonical JSON (byte UTF-8; không newline cuối) và SHA-256 mong đợi. Chạy Release với cùng key trước và sau takeover: chỉ thay token `00000005-0000-4000-8000-000000000002` → `00000005-0000-4000-8000-000000000005`, generation `4` → `8` và Gate invocation, giữ cùng kết quả hash.

| Case | Input JSON | Canonical JSON | SHA-256 |
|---|---|---|---|
| Cancel | `["CANCEL","ORD-003","ORDER_EXPIRED","00000001-0000-4000-8000-000000000003","00000002-0000-4000-8000-000000000003"]` | `["CANCEL","ORD-003","ORDER_EXPIRED","00000001-0000-4000-8000-000000000003","00000002-0000-4000-8000-000000000003"]` | `e48641f466f86bbd74ddd18fd520197729bc434ec59d254fb9602ce1396ce6d1` |
| Reserve SKU trùng | `{"orderId":"ORD-001","reservationId":"RSV-001","storeId":"DEMO-STORE","items":[{"sku":"SKU-002","quantity":1},{"sku":"SKU-001","quantity":2},{"sku":"SKU-001","quantity":3}],"intentId":"00000001-0000-4000-8000-000000000001"}` | `{"intentId":"00000001-0000-4000-8000-000000000001","items":[{"quantity":5,"sku":"SKU-001"},{"quantity":1,"sku":"SKU-002"}],"operation":"RESERVE","orderId":"ORD-001","reservationId":"RSV-001","storeId":"DEMO-STORE"}` | `8cff81447dfe0bccc09abcc356e52a10ad6161d1b3d961fb555e30b293901776` |
| Release sau takeover | `["RELEASE","ORD-001","RSV-001","00000001-0000-4000-8000-000000000002","00000002-0000-4000-8000-000000000002"]` | `["RELEASE","ORD-001","RSV-001","00000001-0000-4000-8000-000000000002","00000002-0000-4000-8000-000000000002"]` | `56ce2aff0117ca57553f137e824e47aec36171765fde607f6855b9f42ba1d9a5` |
| Unicode và escaping | `{"z":"C\u00e0 ph\u00ea \"\\\n","\ud83d\ude00":"\u00e9","\ue000":"e\u0301"}` | `{"z":"Cà phê \"\\\n","😀":"é","":"é"}` | `801d03c86c92b08bd1b990eea4d6bae4d0ea3e1be975d007cbb86c1d0ed97ce1` |
| Null / field vắng / boolean | `{"z":null,"a":false}` | `{"a":false,"z":null}` | `96ad71e2a18e542835394ea57ba14707065ba5238f0702c18a831b9ebdbed519` |
| Event payload | `{"orderId":"ORD-001","status":"CONFIRMED","confirmedAt":"2026-10-29T10:00:06Z"}` | `{"confirmedAt":"2026-10-29T10:00:06Z","orderId":"ORD-001","status":"CONFIRMED"}` | `daf605286700dabcc56f3ba8a254f60b3d6f6d4dded460134df966f7b565f913` |

### 3.2. Header chuẩn

| Header | Bắt buộc | Quy tắc |
|---|---:|---|
| `Content-Type: application/json` | Với request có body | Body JSON UTF-8 |
| `Idempotency-Key` | Có với POST tạo tác dụng nghiệp vụ | Key ổn định qua retry của cùng hành động |
| `X-Correlation-Id` | Có trong luồng nội bộ | Giữ nguyên xuyên suốt một Order/Saga để truy vết |
| `X-Command-Id` | Bắt buộc với internal mutation | Phải bằng `commandId` trong body; trong Saga canonical dùng đúng UUID kỹ thuật canonical đã cấp và giữ nguyên khi retry cùng business command |
| `Cookie: ROWSESSION=...` | Public API sau login | HttpOnly; Secure khi HTTPS; SameSite=Lax cho demo cùng origin; không ghi log |
| `X-CSRF-TOKEN` | Public mutation | Bắt buộc khớp token phiên; GET không yêu cầu |
| `Authorization` | Internal API | Service identity được xác thực qua cấu hình môi trường/TLS; không nhận identity người dùng tự khai |

Quy tắc định danh:

- `Idempotency-Key` định danh một tác dụng nghiệp vụ để chống lặp.
- `commandId`/`X-Command-Id` định danh yêu cầu command phục vụ truy vết và xác định nguyên nhân.
- `correlationId` liên kết các request, command, event thuộc cùng luồng xử lý.
- `eventId` định danh một event cụ thể; không dùng thay cho commandId hoặc Idempotency-Key.
- Nếu hệ thống dùng chung giá trị cho `commandId` và `Idempotency-Key` thì phải ghi rõ quy ước ở implementation; về ý nghĩa chúng vẫn là hai khái niệm khác nhau.
- Owner journal proof GET (§13.4) dùng HTTPS, Order service credential và `X-Correlation-Id`; Order Evidence GET dùng credential của source và cùng tracing. Hai GET không có mutation headers hay request body.
- Mọi internal endpoint yêu cầu `Authorization` service identity và `X-Correlation-Id`. Mutation còn yêu cầu `X-Command-Id`; nếu body có `commandId`/`correlationId`, header và body phải khớp byte-for-byte, nếu không trả `400 HEADER_BODY_MISMATCH`.
- `intentId`, business `commandId`, operation, target resource/Attempt và canonical business payload tạo identity/hash ổn định. `claimToken`, `generation` và Gate invocation ID là fencing metadata, không được đưa vào business key/hash; takeover chỉ thay fencing metadata.

### 3.3. Error response chuẩn

Lỗi ở tầng giao thức/validation dùng cấu trúc thống nhất:

```json
{
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "Request không hợp lệ",
    "details": [
      {
        "field": "items[0].quantity",
        "reason": "must be greater than zero"
      }
    ],
    "correlationId": "corr-ord-001",
    "retryable": false
  }
}
```

| HTTP status | Ý nghĩa | Hành vi phía gọi |
|---|---|---|
| `400` | JSON sai, thiếu trường hoặc validation không hợp lệ (`VALIDATION_ERROR`, `INVALID_IDENTIFIER`) | Không retry nếu chưa sửa request |
| `401/403` | Chưa xác thực/không có quyền | Không retry mù; xử lý cấu hình/quyền |
| `404` | Không tìm thấy tài nguyên/giao dịch theo ID hoặc key | Kiểm tra ID/key; khi POST timeout, không suy luận command chưa được xử lý |
| `409` | Idempotency key dùng với payload khác hoặc xung đột tài nguyên | Không tạo key mới để né xung đột |
| `422` | Không dùng cho kết quả nghiệp vụ thường lệ của reserve/capture/refund; kết quả đã xác minh trả `200` với trạng thái trong body | Đọc status nghiệp vụ trong body theo endpoint |
| `429` | Bị giới hạn tốc độ | Retry theo hướng dẫn/backoff nếu được phép |
| `5xx` | Lỗi hạ tầng/trạng thái; chưa xác định tác dụng | Query trước; 503 SERVICE_UNAVAILABLE/retryable=true được retry theo D-03; 500 INTERNAL_SERVER_ERROR/retryable=false cần điều tra, không retry mù |
| Timeout / mất kết nối | Không nhận được phản hồi xác định | Kết quả tác dụng phụ có thể là `UNKNOWN`; query hoặc retry cùng key |

Không dùng HTTP status đơn lẻ để suy ra trạng thái nghiệp vụ. Ví dụ timeout khi capture không được chuyển thành `FAILED`.


## 3.4. Ma trận hợp đồng đầy đủ theo endpoint

Bảng này là checklist triển khai ở mức field-level cho tất cả HTTP endpoint được nêu trong tài liệu. “Không áp dụng” có nghĩa endpoint không nhận body hoặc không có header idempotency; không được tự ý suy ra field optional. Mọi request/response dùng JSON UTF-8 khi có body. ID trong path/query phải decode rồi kiểm tra theo kiểu tại §3.1.1: UUID kỹ thuật canonical cho tham chiếu Saga tương ứng, Identifier cho ID nghiệp vụ; path segment phải percent-encode khi chứa ký tự đặc biệt. Trường không ghi là optional đều bắt buộc. Không nhận giá trị `null` cho field bắt buộc.

Business mutation (Reserve/Release/Cancel/Capture/Refund/Commit/Undo) dùng service auth, `X-Correlation-Id`, `X-Command-Id`, `Idempotency-Key` và body `commandId,correlationId,intentId,claimToken,generation,payloadHash` ngoài field nghiệp vụ. `commandId`, `intentId`, `claimToken` và `X-Command-Id` dùng UUID kỹ thuật canonical. Header/body tương ứng phải khớp. Business key/hash ổn định qua takeover, loại trừ claimToken/generation/Gate invocation. Destination transaction mới phải xin Gate invocation mới.

Gate invocation và Closure dùng schema/fencing riêng tại §13.4. Evidence intake dùng service identity và evidence của operation đã cấp, kể cả sau khi lease của worker gửi lệnh đã hết. Manual reconciliation dùng quyền Operator và quyết định có audit theo §13.4.

### 3.4.1. Public API – Order Service

| Endpoint / method | Input (nguồn; kiểu; bắt buộc/null; validation) | Output 2xx | HTTP error và mã lỗi |
|---|---|---|---|
| `POST /api/v1/orders` | Session + CSRF; Idempotency-Key scope `principalId + key`; body không nhận customerId/amount: `storeId`, `items`, `paymentMethod`, `paymentConsent=true`. Catalog thuộc Order xác minh SKU/giá và lưu pricing snapshot, consent, principal, reservationId trước dispatch. | `202 Accepted`: snapshot tiếp nhận ban đầu gồm orderId/status/createdAt/expireAt/correlationId; replay trả đúng snapshot này. | `400/401/403`; `409 IDEMPOTENCY_KEY_CONFLICT`; timeout retry cùng key. Không gia hạn TTL, không tin X-Client-Id/customerId/amount. |
| `GET /api/v1/orders/{orderId}` | Session bắt buộc; CUSTOMER là owner hoặc OPERATOR có quyền hiện hành đúng Order (§13.1). | `200`: schema mục 4.2 gồm Order/time/store/items pricing snapshot, Reservation, obligation/current Attempt, `attempts[]`, `canRetryPayment/retryReason`; không lộ token, balance hay payload nội bộ. | `401 UNAUTHENTICATED`, `403 ORDER_ACCESS_DENIED`, `404 ORDER_NOT_FOUND`; GET không tạo effect. |
| `POST /api/v1/orders/{orderId}/payment-attempts` | Session + CSRF + owner; Idempotency-Key scope principal+Order; body `paymentMethod` và consent reference, không nhận amount. | `202`: Attempt snapshot gồm attemptId, obligationId, commandId (UUID kỹ thuật canonical), status, reasonCode, amount/currency và acceptedAt. | `409` khi key khác payload, Attempt hiện hành UNKNOWN/IN_PROGRESS, không retryable hoặc race thua; `410 ORDER_EXPIRED`; `401/403`. |

### 3.4.2. Internal API – Inventory Service

Tất cả POST business trong §3.4.2–3.4.3 (kể cả Commit/Undo ở §13.3) áp dụng `400 INVALID_PAYLOAD_HASH` và `409 IDEMPOTENCY_KEY_CONFLICT` theo §3.1.2. Quy tắc này bổ sung cho cột lỗi và schema chi tiết của mỗi operation.

| Endpoint / method | Input (nguồn; kiểu; bắt buộc/null; validation) | Output 2xx | HTTP error và mã lỗi |
|---|---|---|---|
| `POST /internal/v1/reservations` | Common mutation envelope + orderId/reservationId/storeId/items; key `reserve:{orderId}:v1`; business hash không chứa fencing. | `200`: immutable Reserve result `RESERVED/REJECTED`, identity/time/reason. | `400 VALIDATION_ERROR/HEADER_BODY_MISMATCH`, `409` key/ID/stale/Gate conflict, auth/5xx; timeout query/retry same key. |
| `GET /internal/v1/reservations/by-order/{orderId}` | Service identity + `X-Correlation-Id`; path `orderId`; không body/key. | `200`: `reservationId`, `orderId`, current `status=RESERVED\|COMMITTED\|RELEASED\|REJECTED`, reserve key, state timestamps, nullable reasonCode. Đây là resource state, không thay immutable operation journal. | `400 INVALID_IDENTIFIER`, `404 RESERVATION_NOT_FOUND`, `401/403`, `5xx`; 404 không chứng minh no-effect hoặc command đang bay sẽ không commit. |
| `POST /internal/v1/reservations/{reservationId}/release` | Service auth; `X-Correlation-Id`, `X-Command-Id`, `Idempotency-Key`; `reservationId` bắt buộc lấy từ path và không lặp trong body; body bắt buộc/non-null `orderId,commandId,correlationId,intentId,claimToken,generation,payloadHash`; `orderId` phải đúng owner của Reservation; body `commandId`/`correlationId` phải khớp header tương ứng; key `inventory:release:{orderId}:{reservationId}:v1`. | `200`: `reservationId,orderId,status=RELEASED,releasedAt` đều non-null; replay cùng business identity/key/hash trả immutable snapshot, không tăng stock. | `400 VALIDATION_ERROR/HEADER_BODY_MISMATCH`; `401/403`; `404 RESERVATION_NOT_FOUND`; `409 RESERVATION_ORDER_MISMATCH/RESERVATION_NOT_RESERVED/RESERVATION_COMMITTED/STALE_GENERATION/GATE_DENIED/IDEMPOTENCY_KEY_CONFLICT`; 5xx/timeout query journal rồi retry cùng key/hash. |
| `POST /internal/v1/orders/{orderId}/cancel` | Service auth; ba header mutation; path/body orderId khớp; body bắt buộc/non-null `orderId,reason,commandId,correlationId,intentId,claimToken,generation,payloadHash`; reason 1–255; key `inventory:cancel:{orderId}:v1`. | `200`: immutable guard snapshot theo §5.4; `reservationId` nullable duy nhất khi `reservationStatus=NOT_CREATED`, các field khác non-null. | `400 VALIDATION_ERROR/HEADER_BODY_MISMATCH`; `401/403`; `409 RESERVATION_COMMITTED/STALE_GENERATION/GATE_DENIED/IDEMPOTENCY_KEY_CONFLICT`; 5xx/timeout chưa cho phép terminal, query/retry cùng key/hash. |
| `GET /internal/v1/operations?idempotencyKey={key}` | Service auth + `X-Correlation-Id`; query key bắt buộc, percent-decode rồi validate 1–512 ASCII hiển thị không whitespace/control; không body hoặc Idempotency-Key. | `200`: legacy-compatible snapshot `operation,idempotencyKey,responseCode,responsePayload,completedAt` theo §5.5, mọi field non-null. | `400 VALIDATION_ERROR`; `401/403`; `404 OPERATION_NOT_FOUND`; 5xx. 404 không chứng minh no-effect. |

### 3.4.3. Internal API – Payment Service

| Endpoint / method | Input (nguồn; kiểu; bắt buộc/null; validation) | Output 2xx | HTTP error và mã lỗi |
|---|---|---|---|
| `POST /internal/v1/payments/captures` | Service identity, tracing headers, key `payment:capture:{obligationId}:{attemptId}:v1`; body theo mục 6.1 gồm stable identity/hash và fencing metadata. | `200`: canonical Capture schema mục 6.1, gồm payment/obligation/Attempt/command identity, status/evidence và amount. | `409` key/hash conflict, stale generation, obligation already debited hoặc tombstoned; timeout ở caller là UNKNOWN. |
| `GET /internal/v1/payments/{paymentId}` | Service identity + correlation; path `paymentId`; không body/key. | `200`: canonical Capture schema mục 6.1; query không cấp quyền và không đổi effect. | `400 INVALID_IDENTIFIER`, `404 PAYMENT_NOT_FOUND`, `401/403`, `5xx`; 404 không chứng minh no-effect. |
| `GET /internal/v1/payments/by-idempotency-key/{key}` | Path key bắt buộc, percent-decode rồi so sánh key nguyên gốc; 1–512 ASCII printable, không whitespace/control; không body. | `200 OK`: cùng schema GetPayment theo paymentId; trả `idempotencyKey` đúng key đã tìm thấy và status `IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN` theo quy tắc mục 6.2. | `400 INVALID_IDEMPOTENCY_KEY`, `404 PAYMENT_NOT_FOUND`, `401/403`, `429`, `5xx`. |
| `POST /internal/v1/payments/{paymentId}/refunds` | Common mutation envelope + orderId/reason; key `payment:refund:{orderId}:{paymentId}:v1`; amount/currency từ successful Capture. | `200`: Refund identity/status/amount/reason/time schema mục 6.3. | `400/404`; `409` key/stale/Gate/not-allowed; timeout UNKNOWN, query same key. |
| `GET /internal/v1/payments/refunds/{refundId}` | Path `refundId` Identifier bắt buộc; không body/key. | `200 OK`: schema Refund tại mục 6.3; status `IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN`; mọi field có mặt, refundedAt có thể null. | `400 INVALID_IDENTIFIER`, `404 REFUND_NOT_FOUND`, `401/403`, `429`, `5xx`. |
| `GET /internal/v1/payments/refunds/by-idempotency-key/{key}` | Path key bắt buộc, percent-decode rồi so sánh nguyên văn; 1–512 ASCII printable, không whitespace/control; không body. | `200 OK`: schema Refund tại mục 6.3; status `IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN`; mọi field có mặt, refundedAt có thể null. | `400 INVALID_IDEMPOTENCY_KEY`, `404 REFUND_NOT_FOUND`, `401/403`, `429`, `5xx`. |

**Quy tắc chung của ma trận:** lỗi giao thức/validation/auth/rate-limit/hạ tầng dùng HTTP error và schema `error` tại mục 3.3; kết quả nghiệp vụ đã xác định dùng `200 OK` với status trong body (riêng Create Order trả 202). `IN_PROGRESS`, `SUCCEEDED`, `FAILED`, `REJECTED` là kết quả nghiệp vụ, không phải HTTP error. `UNKNOWN` là trạng thái đối soát, không phải HTTP status. GET không có Idempotency-Key và không thay đổi trạng thái. Với endpoint có Idempotency-Key, cùng key/cùng payload trả kết quả đã lưu; cùng key/khác payload trả 409.

Order tạo/lưu reservationId, cửa hàng, SKU đã chuẩn hóa và payload Reserve trong cùng transaction tạo Order/Saga. Worker phục hồi dùng snapshot, không dựng lại từ catalog hoặc chọn kho mới. productId chỉ là UUID nội bộ Inventory, không phải trường request Create Order/Reserve.

## 4. API Contract – Order Service

### 4.1. Tạo Order

**Schema request:** session đã xác thực xác lập principal; body `storeId`, `items`, `paymentMethod` và `paymentConsent=true`, tất cả bắt buộc/non-null. Không nhận `customerId`, `amount`, `currency` hoặc `X-Client-Id` làm căn cứ quyền/giá. Order đọc catalog authoritative, lưu unit-price/total/currency snapshot, principal, consent, reservationId và payload Reserve trong transaction Create. Quy tắc items/headers giữ như mục 3.1.1. **Response:** snapshot tiếp nhận ban đầu gồm `orderId`, `status=PENDING`, `createdAt`, `expireAt`, `correlationId`; replay cùng principal/key/hash trả snapshot này, còn GET trả trạng thái hiện tại.

| Thuộc tính | Đặc tả |
|---|---|
| Command | `CreateOrder` |
| API | `POST /api/v1/orders` |
| Bên gọi | Client |
| Bên xử lý | Order Service |
| Header | `Idempotency-Key` bắt buộc; `X-Correlation-Id` khuyến nghị |
| Thành công | `202 Accepted` – Order được tạo ở `PENDING`; Saga bắt đầu |
| Lỗi chính | `400` thiếu key/request không hợp lệ; `409 IDEMPOTENCY_KEY_CONFLICT`; `5xx` lỗi tạm thời |

Request mẫu:

```json
{
  "storeId": "DEMO-STORE",
  "paymentMethod": "MOCK_BALANCE",
  "paymentConsent": true,
  "items": [
    {
      "sku": "SKU-001",
      "quantity": 2
    }
  ]
}
```

Response mẫu:

```json
{
  "orderId": "ORD-001",
  "status": "PENDING",
  "createdAt": "2026-10-29T10:00:00Z",
  "expireAt": "2026-10-29T10:15:00Z",
  "correlationId": "corr-ord-001"
}
```

Quy tắc:
- `Idempotency-Key` do Client tạo cho một yêu cầu đặt hàng logic; gửi lại yêu cầu phải dùng cùng key.
- Cùng key và cùng payload: trả lại Order/response đã lưu, không tạo Order thứ hai.
- Cùng key nhưng payload khác: `409 IDEMPOTENCY_KEY_CONFLICT`.
- Thiếu `Idempotency-Key`: `400 Bad Request`.
- `expireAt` được tạo theo TTL đã thống nhất; retry không tự gia hạn TTL.
- Response `202` không có nghĩa Order đã được xác nhận; Client dùng API tra cứu để xem tiến trình.

### 4.2. Tra cứu Order

**Schema request:** không có body; session bắt buộc; path `orderId` bắt buộc; CUSTOMER phải là owner, OPERATOR phải có quyền chính xác theo §13.1. **Schema response:** các trường Order/time/correlation, Reservation state, Payment Obligation, currentAttemptId, `attempts[]` với status/reasonCode an toàn cho UI và `canRetryPayment/retryReason`. Các giá trị `obligationId`, `currentAttemptId` và `attempts[].attemptId` dùng UUID kỹ thuật canonical, giữ nullable của read model. Không trả claim token, generation nội bộ, ledger/balance, payload hash hoặc credential.

| Thuộc tính | Đặc tả |
|---|---|
| Command/query | `GetOrder` |
| API | `GET /api/v1/orders/{orderId}` |
| Bên gọi | Client hoặc thành phần được cấp quyền |
| Thành công | `200 OK` |
| Lỗi chính | `404 ORDER_NOT_FOUND` |

**CR-O01-GET-01.** GET kiểm tài khoản ACTIVE, vai trò, ownership hoặc quyền chính xác, dữ liệu trả về và quyền retry trong cùng snapshot PostgreSQL read-only REPEATABLE READ. Áp dụng thu hồi đã commit trước snapshot; lượt đọc đang thực hiện có thể hoàn tất theo snapshot đã xác lập. Không dùng quyền cache khi DB lỗi. Không tạo tác dụng nghiệp vụ, trả `Cache-Control: no-store` cả khi lỗi. Không có session hợp lệ trả 401 UNAUTHENTICATED. Với danh tính hợp lệ, Order không tồn tại trả 404 ORDER_NOT_FOUND; Order tồn tại nhưng không có quyền (kể cả đã thu hồi grant) trả 403 ORDER_ACCESS_DENIED. Lỗi không chứa snapshot.

Chỉ công khai `attempts[].reasonCode` thuộc danh sách ban đầu gồm `PROVIDER_DECLINED`; mã khác trả null, giữ nguyên giá trị lưu. Quyền retry theo người gọi xem §13.2.

Response mẫu cho kịch bản retry Payment tại §13.2, độc lập với kịch bản Capture/Refund tại §6:

```json
{
  "orderId": "ORD-001",
  "status": "PENDING",
  "createdAt": "2026-10-29T10:00:00Z",
  "expireAt": "2026-10-29T10:15:00Z",
  "storeId": "STORE-01",
  "items": [
    {"sku": "SKU-01", "quantity": 2, "unitPrice": "150000.00", "lineTotal": "300000.00"}
  ],
  "totalAmount": "300000.00",
  "currency": "VND",
  "consentReference": "CONSENT-ORD-001",
  "reservationStatus": "RESERVED",
  "obligationId": "00000004-0000-4000-8000-000000000002",
  "currentAttemptId": "00000003-0000-4000-8000-000000000003",
  "attempts": [
    {"attemptId": "00000003-0000-4000-8000-000000000002", "paymentId": "PAY-001", "status": "FAILED", "reasonCode": "PROVIDER_DECLINED", "retryable": true},
    {"attemptId": "00000003-0000-4000-8000-000000000003", "paymentId": null, "status": "NOT_STARTED", "reasonCode": null, "retryable": false}
  ],
  "canRetryPayment": false,
  "retryReason": "ATTEMPT_ALREADY_OPEN",
  "correlationId": "corr-ord-001"
}
```

Các trường trạng thái con là bản kết quả đã xác minh/lưu tại Order Service; không phải truy vấn trực tiếp database Inventory hoặc Payment. Chỉ trả các trường mà mô hình dữ liệu thực tế có.

Không đặc tả API Cancel Order trong phiên bản này vì các tài liệu nghiệp vụ/State Machine hiện tại chưa xác định một luồng khách hàng chủ động hủy riêng. Hủy tự động do payment thất bại hoặc TTL được điều phối nội bộ bởi Order Service.

## 5. API Contract – Inventory Service

Các API này là internal API, chỉ Order Service/Saga Orchestrator được gọi theo luồng hiện tại.

### 5.1. Reserve Inventory

**Schema request:** Common mutation envelope mục 3.4 cộng `orderId`, `reservationId`, `storeId` và `items`; tất cả bắt buộc/non-null. Order sinh/lưu reservationId và intent trước gửi. Header key `reserve:{orderId}:v1`; Business hash theo §3.1.2.

**Schema response Reserve:** Tất cả trường dưới đây bắt buộc có mặt.

| Trường | Kiểu | Null / quy tắc |
|---|---|---|
| `reservationId` | Identifier hoặc null | Có giá trị khi `RESERVED`; null khi `REJECTED` |
| `orderId` | Identifier | Không null; đúng Order trong request |
| `status` | string | Không null; `RESERVED` hoặc `REJECTED` |
| `reservedAt` | ISO-8601 UTC hoặc null | Thời điểm giữ hàng khi `RESERVED`; null khi `REJECTED` |
| `reasonCode` | string hoặc null | Null khi `RESERVED`; khi `REJECTED` bắt buộc là một mã bên dưới |

Mã từ chối: `INVENTORY_NOT_AVAILABLE` (thiếu tồn kho), `PRODUCT_NOT_FOUND` (sản phẩm hợp lệ về định dạng nhưng không tồn tại), `ORDER_ALREADY_RELEASED` (Order đã có guard do Release hoặc Cancel, kể cả chưa từng có Reservation). JSON/field sai định dạng trả `400 VALIDATION_ERROR`, không dùng `REJECTED`. Kết quả từ chối phải được lưu theo reserve key để retry/query trả được kết quả đã xác minh.

| Thuộc tính | Đặc tả |
|---|---|
| Command | `ReserveInventory` |
| API | `POST /internal/v1/reservations` |
| Bên gọi → nhận | Order Service → Inventory Service |
| Idempotency key | `reserve:{orderId}:v1` |
| Kết quả nghiệp vụ đã xác định | `200 OK`; body `status = RESERVED` hoặc `REJECTED` |
| Lỗi chưa rõ | Timeout/5xx: Order Service ghi nhận `UNKNOWN`, query trước khi quyết định bước tiếp |

Request mẫu: Header `X-Command-Id: 00000002-0000-4000-8000-000000000001`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: reserve:ORD-001:v1`.

```json
{
  "commandId": "00000002-0000-4000-8000-000000000001",
  "correlationId": "corr-ord-001",
  "intentId": "00000001-0000-4000-8000-000000000001",
  "claimToken": "00000005-0000-4000-8000-000000000001",
  "generation": 3,
  "payloadHash": "a646c1cf2bd558db1b37f0e9d1587b6aafb8d674ce543b01a824e330b6f0e25c",
  "orderId": "ORD-001",
  "reservationId": "RSV-001",
  "storeId": "DEMO-STORE",
  "items": [
    {
      "sku": "SKU-001",
      "quantity": 2
    }
  ]
}
```

Response mẫu:

```json
{
  "reservationId": "RSV-001",
  "orderId": "ORD-001",
  "status": "RESERVED",
  "reservedAt": "2026-10-29T10:00:02Z",
  "reasonCode": null
}
```

Quy tắc:
- Kiểm tra và cập nhật tồn kho phải nguyên tử.
- Một Order không được tạo nhiều reservation có hiệu lực do retry.
- Cùng key/cùng payload trả lại kết quả đã lưu; cùng key/khác payload bị từ chối.
- Nếu reserve timeout, không gửi release khi chưa xác minh kết quả reserve; query theo `orderId` qua API mục 5.2 để đối chiếu reserve key ổn định trước.
- Inventory phải xử lý quy tắc reserve đến muộn sau release của cùng Order theo D-01.5/A-13; Reserve/Release/Cancel khóa cùng guard theo Order. Replay kết quả cũ trước khi xét guard; lệnh Reserve mới sau guard hủy trả REJECTED/ORDER_ALREADY_RELEASED.

Response khi không đủ tồn kho (`200 OK`):

```json
{
  "reservationId": null,
  "orderId": "ORD-002",
  "status": "REJECTED",
  "reservedAt": null,
  "reasonCode": "INVENTORY_NOT_AVAILABLE"
}
```

Hash Reserve mục tiêu theo §3.1.2. Các record legacy giữ nguyên hash theo phiên bản đã lưu, không tính lại bằng công thức mới.

### 5.2. Tra cứu Reservation

Trong contract này, “tra cứu theo reserve key” được thực hiện bằng `GET /internal/v1/reservations/by-order/{orderId}`. Inventory tìm bản ghi kết quả Reserve của Order tương ứng với key `reserve:{orderId}:v1` và trả key đó trong `idempotencyKey`; Order Service đối chiếu với key đã lưu trước khi sử dụng kết quả. GET này trả trạng thái resource hiện tại. Order Orchestrator dùng by-order khi cần current state và canonical operation query §13.3 khi cần immutable journal; §5.5 dành cho snapshot legacy. GET by-ID là route legacy ngoài target contract (§11.1) và Order Orchestrator không phụ thuộc route đó.

**Schema response:** `reservationId`, `orderId`, `status: RESERVED|COMMITTED|RELEASED|REJECTED`, `idempotencyKey`, nullable `reasonCode`, `reservedAt`, `committedAt`, `releasedAt` đều có mặt; timestamp chỉ non-null ở state tương ứng/đã qua. `reservationId` non-null trừ REJECTED. Đây là current resource state; immutable Reserve/Commit/Release/Cancel/Undo nằm ở operation journal. Inventory không trả UNKNOWN. Không có row trả 404 nhưng không chứng minh no-effect.

| Thuộc tính | Đặc tả |
|---|---|
| Query | `GetReservation` |
| API đề xuất | `GET /internal/v1/reservations/by-order/{orderId}` |
| Bên gọi → nhận | Order Service → Inventory Service |
| Thành công | `200 OK`; trả trạng thái Reservation đã lưu |
| Lỗi chính | `404 RESERVATION_NOT_FOUND`; timeout/5xx cần retry query |

Response mẫu:

```json
{
  "reservationId": "RSV-001",
  "orderId": "ORD-001",
  "status": "RESERVED",
  "idempotencyKey": "reserve:ORD-001:v1",
  "reasonCode": null,
  "reservedAt": "2026-10-29T10:00:02Z",
  "committedAt": null,
  "releasedAt": null
}
```

Nếu không tìm thấy bản ghi theo `orderId`, trả `404 RESERVATION_NOT_FOUND`, không trả `200` với `NOT_CREATED`. `NOT_CREATED` không phải trạng thái của GET Reservation; nó được dùng cục bộ ở Order hoặc trong snapshot Cancel chưa có Reservation. Sau timeout, `404` chỉ phản ánh thời điểm tra cứu, không chứng minh command đang trên đường truyền sẽ không được thực hiện; giữ `UNKNOWN` và đối soát hoặc retry cùng key theo chính sách.

### 5.3. Release Inventory

**Schema request:** Path `reservationId`; key `inventory:release:{orderId}:{reservationId}:v1`; body common mutation envelope cộng `orderId`. **Response:** `reservationId/orderId`, `status=RELEASED`, `releasedAt` non-null. Replay giữ timestamp/delta đầu tiên.

| Thuộc tính | Đặc tả |
|---|---|
| Command | `ReleaseInventory` |
| API | `POST /internal/v1/reservations/{reservationId}/release` |
| Bên gọi → nhận | Order Service → Inventory Service |
| Idempotency key | `inventory:release:{orderId}:{reservationId}:v1` |
| Thành công | `200 OK`, `status = RELEASED` |
| Lỗi chính | `404 RESERVATION_NOT_FOUND`; `409 IDEMPOTENCY_KEY_CONFLICT`; timeout/5xx |

Request mẫu cho path `/internal/v1/reservations/RSV-001/release` với `X-Command-Id: 00000002-0000-4000-8000-000000000002`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: inventory:release:ORD-001:RSV-001:v1`:

```json
{
  "commandId": "00000002-0000-4000-8000-000000000002",
  "orderId": "ORD-001",
  "correlationId": "corr-ord-001",
  "intentId": "00000001-0000-4000-8000-000000000002",
  "claimToken": "00000005-0000-4000-8000-000000000002",
  "generation": 4,
  "payloadHash": "56ce2aff0117ca57553f137e824e47aec36171765fde607f6855b9f42ba1d9a5"
}
```

Response mẫu:

```json
{
  "reservationId": "RSV-001",
  "orderId": "ORD-001",
  "status": "RELEASED",
  "releasedAt": "2026-10-29T10:03:00Z"
}
```

Quy tắc:
- Release đúng Reservation của Order; không làm tăng tồn kho hai lần.
- Gửi lại cùng key/cùng payload trả lại kết quả release đã lưu.
- Timeout hoặc lỗi chưa rõ không được coi là đã release; query Reservation hoặc retry cùng key theo D-03.
- Không release khi payment còn `UNKNOWN` hoặc khi reserve chưa được xác minh, theo D-01/D-04.
- **Target hash:** SHA-256 hex lowercase của canonical JSON array `["RELEASE", orderId, reservationId, intentId, commandId]` với giá trị string thực tế theo đúng thứ tự; không gồm correlationId, claimToken, generation hoặc Gate invocation. Stable intent/business identity/key/hash giữ nguyên qua retry/takeover; claimToken/generation được thay khi fencing takeover hợp lệ và destination transaction mới phải dùng Gate invocation mới.
- **Legacy hash đã lưu:** internal handler hiện tại dùng JSON array `RELEASE_INTERNAL_V1, orderId, reservationId, commandId, correlationId`; legacy `/api/v1/inventory/.../release` dùng `RELEASE, orderId, reservationId, reason`. Hai công thức chỉ phục vụ replay record cũ. Không sửa hash/snapshot lịch sử, không diễn giải record legacy theo target và không dùng key mới để né conflict.
- Sai Order trả 409 RESERVATION_ORDER_MISMATCH; REJECTED trả 409 RESERVATION_NOT_RESERVED; thiếu lịch sử releasedAt trả 409 RELEASE_HISTORY_UNAVAILABLE. 404/lỗi không commit guard hoặc snapshot thành công. Release đã thành công ghi guard hủy nhưng không tạo snapshot Cancel giả.

### 5.4. Cancel Inventory theo Order

`POST /internal/v1/orders/{orderId}/cancel`; key `inventory:cancel:{orderId}:v1`. Đây là command nội bộ của Orchestrator sau khi đã claim nhánh hủy/hết hạn hợp lệ, không phải API khách hàng hủy Order. Không gọi chỉ vì timeout hoặc Payment UNKNOWN; áp dụng guard State Machine trước khi gửi.

Request gồm common mutation envelope mục 3.4, orderId khớp path và reason không trắng ≤255. Reason/business identity giữ nguyên qua retry; fencing metadata có thể đổi khi takeover nhưng không đổi hash.

Ví dụ cho path `/internal/v1/orders/ORD-003/cancel` với `X-Command-Id: 00000002-0000-4000-8000-000000000003`, `X-Correlation-Id: corr-ord-003`, `Idempotency-Key: inventory:cancel:ORD-003:v1`:

```json
{
  "orderId": "ORD-003",
  "commandId": "00000002-0000-4000-8000-000000000003",
  "correlationId": "corr-ord-003",
  "intentId": "00000001-0000-4000-8000-000000000003",
  "claimToken": "00000005-0000-4000-8000-000000000006",
  "generation": 4,
  "payloadHash": "e48641f466f86bbd74ddd18fd520197729bc434ec59d254fb9602ce1396ce6d1",
  "reason": "ORDER_EXPIRED"
}
```

Tất cả field response sau bắt buộc có mặt:

| Field | Kiểu / quy tắc |
|---|---|
| orderId | Identifier non-null, đúng request |
| idempotencyKey | string non-null, đúng cancel key |
| status | hằng CANCELLATION_RECORDED |
| reservationId | Identifier hoặc null; null khi NOT_CREATED; có ID khi RELEASED/REJECTED |
| reservationStatus | NOT_CREATED, RELEASED hoặc REJECTED |
| cancelledAt | timestamp UTC non-null, thời điểm guard được ghi nhận |

```json
{
  "orderId": "ORD-003",
  "idempotencyKey": "inventory:cancel:ORD-003:v1",
  "status": "CANCELLATION_RECORDED",
  "reservationId": null,
  "reservationStatus": "NOT_CREATED",
  "cancelledAt": "2026-10-29T10:15:10Z"
}
```

Cancel và Reserve/Release khóa cùng guard theo Order. Reserve thắng trước thì Cancel giải phóng trong cùng transaction; Cancel thắng trước thì Reserve mới bị từ chối mà không giữ tồn. Đã RELEASED/REJECTED không trả tồn thêm.

**Target hash:** SHA-256 hex lowercase của canonical JSON array `["CANCEL", orderId, reason, intentId, commandId]` với giá trị string thực tế theo đúng thứ tự; không gồm correlationId, claimToken, generation hoặc Gate invocation. Stable intent/business identity/key/hash giữ nguyên; takeover hợp lệ chỉ thay fencing metadata và transaction đích mới xin Gate invocation mới. **Legacy hash đã lưu** của handler hiện tại là JSON array `["CANCEL", orderId, reason]`; giữ nguyên để replay snapshot cũ, không backfill hoặc tính lại. Cùng key/hash theo đúng contract version replay snapshot ban đầu; khác hash trả 409 IDEMPOTENCY_KEY_CONFLICT. Validation trả 400; lỗi hạ tầng theo mục 3.3, không báo thành công giả.

Cancel chưa có Reservation chỉ tạo guard; GET Reservation vẫn 404. CANCELLATION_RECORDED là kết quả command, không phải trạng thái Reservation/Order. Cancel response là bằng chứng chặn Reserve muộn sau khi đã commit; 404 của GET hoặc Release không thay thế bằng chứng này. Replay Cancel có thể vẫn NOT_CREATED dù Reserve muộn đã tạo bản ghi REJECTED. Orchestrator phải đối chiếu orderId/key, hoàn tất cả nghĩa vụ Payment/Refund trước khi kết thúc Saga.

### 5.5. Tra cứu snapshot command Inventory

`GET /internal/v1/operations?idempotencyKey={key}`. Service auth và `X-Correlation-Id` bắt buộc; không body/Idempotency-Key header. Query key percent-encode như một query value, decode rồi validate 1–512 ASCII hiển thị không whitespace/control. Không tìm thấy kết quả đã commit trả 404 OPERATION_NOT_FOUND; lỗi validation 400 VALIDATION_ERROR; auth trả 401/403; 5xx không có nghĩa command thất bại.

| Field response | Kiểu / quy tắc |
|---|---|
| operation | RESERVE/RELEASE/CANCEL, bắt buộc/non-null |
| idempotencyKey | string, bắt buộc/non-null, đúng key đã tìm |
| responseCode | integer, hằng 200 |
| responsePayload | object, bắt buộc/non-null; snapshot theo operation bên dưới |
| completedAt | timestamp UTC, bắt buộc/non-null |

Snapshot lưu trong inventory_operations hiện dùng schema gốc, không phải lúc nào cũng trùng response đã ánh xạ của POST nội bộ:

| Operation | responsePayload: tất cả field bắt buộc có mặt |
|---|---|
| RESERVE | reservationId và orderId Identifier non-null (kể cả REJECTED); storeId string; reserveKey string; status RESERVED/REJECTED; rejectionReason null khi RESERVED hoặc INSUFFICIENT_STOCK/PRODUCT_NOT_FOUND/ORDER_CANCELLED khi REJECTED; items gồm sku/quantity đã chuẩn hóa; createdAt timestamp UTC |
| RELEASE | orderId, reservationId Identifier; idempotencyKey string; status RELEASED; releasedAt timestamp UTC; mọi field non-null |
| CANCEL | Schema Cancel mục 5.4; reservationId có thể null theo reservationStatus |

```json
{
  "operation": "CANCEL",
  "idempotencyKey": "inventory:cancel:ORD-003:v1",
  "responseCode": 200,
  "responsePayload": {
    "orderId": "ORD-003",
    "idempotencyKey": "inventory:cancel:ORD-003:v1",
    "status": "CANCELLATION_RECORDED",
    "reservationId": null,
    "reservationStatus": "NOT_CREATED",
    "cancelledAt": "2026-10-29T10:15:10Z"
  },
  "completedAt": "2026-10-29T10:15:10Z"
}
```

Caller phải chọn schema theo operation, kiểm tra key và Order ID. POST Reserve nội bộ ánh xạ createdAt → reservedAt khi RESERVED, ẩn ID/thời điểm khi REJECTED và ánh xạ INSUFFICIENT_STOCK → INVENTORY_NOT_AVAILABLE, ORDER_CANCELLED → ORDER_ALREADY_RELEASED; PRODUCT_NOT_FOUND giữ nguyên. Snapshot đã commit không bị sửa khi GET resource chuyển RELEASED. Không lấy snapshot RESERVED cũ làm bằng chứng hiện vẫn giữ hàng.

404 operation chỉ cho biết chưa thấy kết quả tại thời điểm query, không chứng minh lệnh đang bay đã bị hủy. Retry giữ nguyên stable business identity, business payload, key và hash; takeover hợp lệ thay claimToken/generation và dùng Gate invocation mới mà không đổi các giá trị ổn định đó. Không dùng API cũ và mới luân phiên cho cùng key Release vì hash khác schema.

Endpoint §5.5 là **legacy-compatible journal query** cho snapshot V001–V005 và chỉ trả ba operation hiện có `RESERVE/RELEASE/CANCEL`. Query mục tiêu ở §13.3 là `GET /internal/v1/inventory/operations/{operationId}` hoặc `/by-idempotency-key/{key}` với canonical immutable journal cho Reserve/Commit/Release/Cancel/Undo. Khi rollout, implementation phải cung cấp target endpoint/schema theo kế hoạch version/expand và giữ §5.5 chỉ để replay legacy; không được tùy chọn endpoint hoặc response schema theo từng request. Cùng record phải có mapping xác định giữa legacy key/snapshot và canonical journal, không sửa hash/snapshot đã lưu.

## 6. API Contract – Payment Service

Các API này là internal API. Payment Service sở hữu trạng thái capture/refund; Order Service chỉ lưu bản kết quả đã xác minh.

### 6.1. Capture Payment

**Schema request:** service identity; common mutation envelope gồm command/correlation/intent/claim/generation/hash, cộng `orderId`, `obligationId`, `attemptId`, `ownerPrincipalId` (Identifier), `amount`, `currency`. Order lấy principal từ ownership/consent đã lưu và amount/currency từ pricing snapshot; Payment chỉ nhận từ Order Service đã xác thực, xác minh snapshot đúng intent qua Gate và đối chiếu principal/currency với mapping tài khoản cục bộ. Client không cung cấp accountId hoặc số tiền; mismatch bị từ chối trước debit; key `payment:capture:{obligationId}:{attemptId}:v1`. Retry/takeover giữ business identity/hash; Attempt mới có IDs/key mới.

`obligationId` và `attemptId` của request là UUID kỹ thuật canonical do Order cấp; Capture phải gắn đúng Attempt của lệnh.

**Schema response Capture (POST và GET):** schema này là nguồn chuẩn duy nhất cho response Capture. Tất cả identity được trả để caller xác minh đúng obligation/Attempt/command trước khi dùng evidence.

| Trường | Kiểu | Bắt buộc / null | Quy tắc |
|---|---|---|---|
| `paymentId` | Identifier | Có, không null | ID giao dịch đã được lưu trước khi trả response |
| `orderId` | Identifier | Có, không null | Order liên quan |
| `obligationId` | UUID kỹ thuật canonical | Có, không null | Nghĩa vụ thanh toán; khớp trusted Order snapshot |
| `attemptId` | UUID kỹ thuật canonical | Có, không null | Attempt chính xác nhận command |
| `commandId` | UUID kỹ thuật canonical | Có, không null | Business command ổn định qua retry/takeover |
| `status` | string | Có, không null | `IN_PROGRESS/SUCCEEDED/FAILED/UNKNOWN`; POST không tự sinh UNKNOWN, GET có thể trả UNKNOWN đã lưu |
| `reasonCode` | string/null | Có mặt | Null khi IN_PROGRESS/SUCCEEDED; FAILED/UNKNOWN dùng mã đã lưu |
| `retryable` | boolean | Có, không null | Chỉ là phân loại kết quả; không tự cấp Attempt mới |
| `debitEvidence` | string/null | Có mặt | `POSTED` khi SUCCEEDED, `NO_DEBIT` khi FAILED final đã chứng minh, null khi chưa xác định |
| `idempotencyKey` | string | Có, không null | Key Capture ban đầu |
| `amount` | decimal string | Có, không null | Lớn hơn 0, theo mục 3.1.1 |
| `currency` | string | Có, không null | `VND` |
| `createdAt` | ISO-8601 UTC | Có, không null | Thời điểm Payment nhận Attempt |
| `capturedAt` | ISO-8601 UTC | Có, được null | Có giá trị khi `SUCCEEDED`; null ở các trạng thái khác |

Không có trường optional trong response trên. Lỗi HTTP dùng error response mục 3.3; phân loại lỗi hash của POST theo §3.1.2.

| Thuộc tính | Đặc tả |
|---|---|
| Command | `CapturePayment` |
| API | `POST /internal/v1/payments/captures` |
| Bên gọi → nhận | Order Service → Payment Service |
| Idempotency key | `payment:capture:{obligationId}:{attemptId}:v1` |
| Kết quả sau khi nhận command | `200 OK` với body `IN_PROGRESS`, `SUCCEEDED` hoặc `FAILED` |
| Lỗi HTTP | `400 VALIDATION_ERROR`; `404 ORDER_NOT_FOUND`; `409 IDEMPOTENCY_KEY_CONFLICT`; `5xx` tạm thời. Timeout không có response được caller lưu cục bộ là `UNKNOWN`. |

Request mẫu: Header `X-Command-Id: 00000002-0000-4000-8000-000000000004`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1`.

```json
{
  "commandId": "00000002-0000-4000-8000-000000000004",
  "orderId": "ORD-001",
  "obligationId": "00000004-0000-4000-8000-000000000001",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "ownerPrincipalId": "USER-001",
  "amount": "250000.00",
  "currency": "VND",
  "correlationId": "corr-ord-001",
  "intentId": "00000001-0000-4000-8000-000000000004",
  "claimToken": "00000005-0000-4000-8000-000000000001",
  "payloadHash": "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf",
  "generation": 3
}
```

Response khi thành công:

```json
{
  "paymentId": "PAY-001",
  "orderId": "ORD-001",
  "obligationId": "00000004-0000-4000-8000-000000000001",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "commandId": "00000002-0000-4000-8000-000000000004",
  "status": "SUCCEEDED",
  "reasonCode": null,
  "retryable": false,
  "debitEvidence": "POSTED",
  "amount": "250000.00",
  "currency": "VND",
  "createdAt": "2026-10-29T10:00:04Z",
  "capturedAt": "2026-10-29T10:00:05Z",
  "idempotencyKey": "payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1"
}
```

Response khi đang xử lý trả `200 OK`:

```json
{
  "paymentId": "PAY-001",
  "orderId": "ORD-001",
  "obligationId": "00000004-0000-4000-8000-000000000001",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "commandId": "00000002-0000-4000-8000-000000000004",
  "status": "IN_PROGRESS",
  "reasonCode": null,
  "retryable": false,
  "debitEvidence": null,
  "amount": "250000.00",
  "currency": "VND",
  "idempotencyKey": "payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1",
  "createdAt": "2026-10-29T10:00:04Z",
  "capturedAt": null
}
```

Quy tắc:
- `UNKNOWN` là kết quả chưa xác định, không phải `FAILED`.
- Timeout/mất kết nối có thể xảy ra sau khi Payment đã thực hiện capture; Order Service lưu cục bộ `UNKNOWN` và query theo paymentId hoặc capture key. Nếu Payment đã ghi nhận giao dịch đang chạy, API query trả `IN_PROGRESS`.
- Không gửi capture mới bằng key khác để xử lý timeout.
- Chỉ Order ở `PENDING` mới được bắt đầu lệnh tiến capture; sau khi Order rời `PENDING`, không gửi lệnh tiến mới.
- Order chỉ được xác nhận khi capture `SUCCEEDED` đã xác minh, Inventory Commit đã đưa Reservation sang `COMMITTED`, Gate hiện hành còn cho phép tiến, và conditional update `PENDING → CONFIRMED` hợp lệ theo D-01.

### 6.2. Tra cứu Payment

**Schema request:** Không có body. `paymentId` trên path là Identifier bắt buộc; với endpoint by-idempotency-key, `{key}` bắt buộc, percent-decode rồi validate 1–512 ASCII ký tự printable, không whitespace/control. Không gửi Idempotency-Key header cho GET.

**Schema response:** Dùng schema Capture tại mục 6.1; mọi trường bắt buộc có mặt và áp dụng nullable theo §6.1. Response theo cả hai route echo nguyên UUID canonical của obligation, Attempt và command; capture key tra cứu giữ nguyên các thành phần UUID đã lưu. Không có bản ghi thì trả `404 PAYMENT_NOT_FOUND` theo error response mục 3.3.

| Thuộc tính | Đặc tả |
|---|---|
| Query | `GetPayment` |
| API đề xuất | `GET /internal/v1/payments/{paymentId}` |
| API tra cứu theo key (nếu chưa có paymentId) | `GET /internal/v1/payments/by-idempotency-key/{key}` |
| Bên gọi → nhận | Order Service/Reconciliation Worker → Payment Service |
| Query thành công | `200 OK`; trả `IN_PROGRESS/SUCCEEDED/FAILED`; chỉ trả `UNKNOWN` nếu Payment Service thực sự lưu trạng thái chưa xác minh |
| Lỗi chính | `404 PAYMENT_NOT_FOUND`; timeout/5xx chỉ retry query |

Response mẫu:

```json
{
  "paymentId": "PAY-001",
  "orderId": "ORD-001",
  "obligationId": "00000004-0000-4000-8000-000000000001",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "commandId": "00000002-0000-4000-8000-000000000004",
  "status": "IN_PROGRESS",
  "reasonCode": null,
  "retryable": false,
  "debitEvidence": null,
  "amount": "250000.00",
  "currency": "VND",
  "idempotencyKey": "payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1",
  "createdAt": "2026-10-29T10:00:04Z",
  "capturedAt": null
}
```

Quy tắc:
- Query không tạo tác dụng phụ.
- Nếu kết quả vẫn `UNKNOWN`, tiếp tục lịch đối soát D-04; hết lịch chính thì Saga chuyển `RECONCILIATION_REQUIRED` và polling nền theo quyết định hiện hành.
- Không release Reservation, refund hoặc chốt Order `EXPIRED` chỉ dựa trên kết quả `UNKNOWN`.

Khi không tìm thấy bản ghi, cả tra cứu theo `paymentId` và theo key đều trả `404 PAYMENT_NOT_FOUND`, không trả `200 NOT_STARTED`. Sau timeout, `404` không chứng minh Capture chưa hoặc sẽ không được thực hiện; tiếp tục đối soát hoặc retry cùng key, không tạo key mới.

### 6.3. Refund Payment

**Schema request:** Path `paymentId` (Identifier); key `payment:refund:{orderId}:{paymentId}:v1`; body common mutation envelope cộng `orderId` và reason enum. Amount/currency lấy từ successful Capture, không nhận từ caller. Attempt của Capture thành công chỉ được tham chiếu ở authority Gate/Evidence (§13.4–13.5); Refund POST/GET và preimage giữ nguyên field set.

**Schema response Refund (POST và GET):**

| Trường | Kiểu | Bắt buộc / null | Quy tắc |
|---|---|---|---|
| `refundId` | Identifier | Có, không null | ID giao dịch đã lưu trước khi trả response |
| `paymentId` | Identifier | Có, không null | Capture được hoàn tiền |
| `orderId` | Identifier | Có, không null | Order liên quan |
| `status` | string | Có, không null | POST: `IN_PROGRESS/SUCCEEDED/FAILED`; GET được thêm `UNKNOWN` nếu Payment lưu trạng thái chưa xác minh |
| `idempotencyKey` | string | Có, không null | Key Refund ban đầu |
| `amount` | decimal string | Có, không null | Số tiền hoàn, lấy từ Capture thành công; lớn hơn 0 |
| `currency` | string | Có, không null | Cùng currency của Capture, hiện là `VND` |
| `reason` | string | Có, không null | `ORDER_FAILED/ORDER_EXPIRED/LATE_CAPTURE` |
| `createdAt` | ISO-8601 UTC | Có, không null | Thời điểm tạo giao dịch Refund |
| `refundedAt` | ISO-8601 UTC | Có, được null | Có giá trị khi `SUCCEEDED`; null ở các trạng thái khác |

Không có trường optional trong response trên. Lỗi HTTP dùng error response mục 3.3; phân loại lỗi hash của POST theo §3.1.2.

| Thuộc tính | Đặc tả |
|---|---|
| Command | `RefundPayment` |
| API | `POST /internal/v1/payments/{paymentId}/refunds` |
| Bên gọi → nhận | Order Service → Payment Service |
| Idempotency key | `payment:refund:{orderId}:{paymentId}:v1` |
| Kết quả sau khi nhận command | `200 OK` với body `IN_PROGRESS`, `SUCCEEDED` hoặc `FAILED` |
| Lỗi HTTP | `400 VALIDATION_ERROR`; `404 PAYMENT_NOT_FOUND`; `409 IDEMPOTENCY_KEY_CONFLICT`; `5xx` tạm thời. Timeout không có response được caller lưu cục bộ là `UNKNOWN`. |

Request mẫu cho path `/internal/v1/payments/PAY-001/refunds`: Header `X-Command-Id: 00000002-0000-4000-8000-000000000005`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: payment:refund:ORD-001:PAY-001:v1`.

```json
{
  "commandId": "00000002-0000-4000-8000-000000000005",
  "orderId": "ORD-001",
  "reason": "ORDER_EXPIRED",
  "correlationId": "corr-ord-001",
  "intentId": "00000001-0000-4000-8000-000000000005",
  "claimToken": "00000005-0000-4000-8000-000000000003",
  "generation": 5,
  "payloadHash": "7bb22115ebbc51ee6344bffa76e1b293b5df19f144605eec4b2c902bccc64906"
}
```

Response khi đã hoàn tiền thành công:

```json
{
  "refundId": "REF-001",
  "paymentId": "PAY-001",
  "orderId": "ORD-001",
  "status": "SUCCEEDED",
  "refundedAt": "2026-10-29T10:16:00Z",
  "idempotencyKey": "payment:refund:ORD-001:PAY-001:v1",
  "amount": "250000.00",
  "currency": "VND",
  "reason": "ORDER_EXPIRED",
  "createdAt": "2026-10-29T10:15:50Z"
}
```

Quy tắc:
- Chỉ refund khi capture đã được xác minh `SUCCEEDED` và chính sách nghiệp vụ yêu cầu hoàn tiền.
- Capture và refund là hai trạng thái/giao dịch riêng.
- Timeout refund không có response được caller ghi cục bộ là `UNKNOWN`; query theo refundId/key trước khi retry.
- Cùng key/cùng payload không tạo refund thứ hai; cùng key/khác payload bị từ chối.
- Refund `FAILED` đã xác minh không được tự động né bằng cách tạo key mới; xử lý theo quyết định vận hành/Q-08.
- Khi đang xử lý, Refund API trả `200 OK` với `status = IN_PROGRESS`; response phải gồm `refundId` đã lưu, `paymentId`, `orderId`, `idempotencyKey`, `amount`, `currency`, `reason`, `createdAt` và `refundedAt = null`.

### 6.4. Tra cứu Refund

**Schema request:** Không có body. `refundId` trên path là Identifier bắt buộc; với endpoint by-idempotency-key, `{key}` bắt buộc, percent-decode rồi validate 1–512 ASCII ký tự printable, không whitespace/control. Không gửi Idempotency-Key header cho GET.

Refund có vòng đời riêng; không dùng trạng thái capture để suy ra trạng thái refund. Hai route tra cứu dùng Refund Identifier hoặc key nghiệp vụ đã lưu; response giữ schema Refund tại §6.3.

| Thuộc tính | Đặc tả |
|---|---|
| Theo refundId | `GET /internal/v1/payments/refunds/{refundId}` |
| Theo idempotency key | `GET /internal/v1/payments/refunds/by-idempotency-key/{key}` |
| Bên gọi → nhận | Order Service / Reconciliation Worker → Payment Service |
| Thành công | `200 OK`; body status `IN_PROGRESS/SUCCEEDED/FAILED`; `UNKNOWN` chỉ khi Payment Service lưu rõ tình trạng chưa xác minh |
| Không tìm thấy | `404 REFUND_NOT_FOUND` |
| Lỗi khác | `400 INVALID_IDENTIFIER`; `5xx`; timeout query chỉ retry query |

**Schema response:** Dùng schema Refund tại mục 6.3; mọi trường bắt buộc có mặt, chỉ `refundedAt` được null. Không có bản ghi thì trả `404 REFUND_NOT_FOUND` theo error response mục 3.3.

Response mẫu:

```json
{
  "refundId": "REF-001",
  "paymentId": "PAY-001",
  "orderId": "ORD-001",
  "status": "IN_PROGRESS",
  "idempotencyKey": "payment:refund:ORD-001:PAY-001:v1",
  "amount": "250000.00",
  "currency": "VND",
  "reason": "ORDER_EXPIRED",
  "createdAt": "2026-10-29T10:15:50Z",
  "refundedAt": null
}
```

Quy tắc:
- Query không tạo tác dụng phụ.
- `IN_PROGRESS` xác nhận Payment Service đã nhận command và giao dịch đang xử lý; caller polling.
- `UNKNOWN` nghĩa là chưa thể xác định giao dịch được tiếp nhận/thực hiện; đối soát bằng refund key, không tạo key mới.
- `FAILED` chỉ được trả khi Payment Service xác minh thất bại; không đồng nhất với timeout.
- `404 REFUND_NOT_FOUND` không cho phép tạo key mới; retry command (nếu phù hợp) phải giữ key ban đầu.

Cả tra cứu theo `refundId` và theo key đều trả `404 REFUND_NOT_FOUND` nếu không tìm thấy bản ghi; không trả `200 NOT_STARTED`.

### 6.5. Phân biệt IN_PROGRESS và UNKNOWN

| Trạng thái | Ý nghĩa | API POST | API GET |
|---|---|---|---|
| `NOT_STARTED` | Trạng thái cục bộ của Order trước khi gửi command | Không trả trạng thái này | Không trả trạng thái này; không tìm thấy bản ghi thì trả `404` |
| `IN_PROGRESS` | Payment đã nhận command, giao dịch đang xử lý | `200 OK`, body IN_PROGRESS | `200 OK`, body IN_PROGRESS |
| `SUCCEEDED` | Thành công đã xác minh | `200 OK`, body SUCCEEDED | `200 OK`, body SUCCEEDED |
| `FAILED` | Thất bại đã xác minh | `200 OK`, body FAILED | `200 OK`, body FAILED |
| `UNKNOWN` | Chưa thể xác định command được tiếp nhận/thực hiện hay không | Nếu response timeout, caller tự ghi local UNKNOWN; không phải HTTP status | Chỉ trả nếu Payment Service lưu trạng thái chưa xác minh |

`IN_PROGRESS` khác `UNKNOWN`: trạng thái đầu xác nhận command đã được tiếp nhận; trạng thái sau không khẳng định điều đó. Nếu response POST mất, caller phải query theo idempotency key.

## 7. Danh sách command và API tương ứng

Các command dưới đây là hành động nghiệp vụ được gọi qua API nội bộ trong thiết kế hiện tại, không phải danh sách message broker độc lập.

| Command | Service nhận | API tương ứng | Idempotency key |
|---|---|---|---|
| `ReserveInventory` | Inventory | `POST /internal/v1/reservations` | `reserve:{orderId}:v1` |
| `GetReservation` | Inventory | `GET /internal/v1/reservations/by-order/{orderId}` | Không áp dụng (query) |
| `ReleaseInventory` | Inventory | `POST /internal/v1/reservations/{reservationId}/release` | `inventory:release:{orderId}:{reservationId}:v1` |
| `CancelInventoryOrder` | Inventory | `POST /internal/v1/orders/{orderId}/cancel` | `inventory:cancel:{orderId}:v1` |
| `GetInventoryOperation` | Inventory | `GET /internal/v1/operations?idempotencyKey={key}` | Không áp dụng (query) |
| `CapturePayment` | Payment | `POST /internal/v1/payments/captures` | `payment:capture:{obligationId}:{attemptId}:v1` |
| `GetPayment` | Payment | `GET /internal/v1/payments/{paymentId}` hoặc tra cứu theo key | Không áp dụng (query) |
| `RefundPayment` | Payment | `POST /internal/v1/payments/{paymentId}/refunds` | `payment:refund:{orderId}:{paymentId}:v1` |
| `GetRefund` | Payment | `GET /internal/v1/payments/refunds/{refundId}` hoặc `GET /internal/v1/payments/refunds/by-idempotency-key/{key}` | Không áp dụng (query) |

Order API không dùng idempotency key nội bộ thay cho các key của Inventory/Payment. Mỗi tác dụng phụ có key riêng do Order Service tạo và lưu bền vững.

## 8. Event Contract

### 8.1. Domain event được chốt trong phạm vi hiện tại

| Event | Producer | Consumer | Thời điểm phát |
|---|---|---|---|
| `OrderConfirmed` | Order Service | Notification Service | Sau khi `PENDING → CONFIRMED` thành công và transaction Order + Outbox commit |
| `OrderFailed` | Order Service | Notification Service | Sau khi nhánh thất bại hoàn tất các compensation bắt buộc và Order chuyển `FAILED` |
| `OrderExpired` | Order Service | Notification Service | Sau khi nhánh hết hạn hoàn tất release/refund bắt buộc và Order chuyển `EXPIRED` |

Không đưa `InventoryReserved`, `PaymentSucceeded`, `PaymentFailed`, `PaymentUnknown` thành domain event trong phiên bản contract này: theo luồng sequence hiện tại, Inventory/Payment trả kết quả trực tiếp qua API cho Order Service. Nếu sau này nhóm chuyển sang giao tiếp bất đồng bộ, cần cập nhật contract, Saga và sequence diagram đồng thời; không phát sinh thêm event song song với response đồng bộ nếu chưa có nhu cầu rõ ràng.

### 8.2. Message envelope

Envelope JSON thống nhất:

```json
{
  "eventId": "00000000-0000-4000-8000-000000000001",
  "aggregateId": "ORD-001",
  "aggregateVersion": 7,
  "commandId": "cmd-capture-001",
  "correlationId": "corr-ord-001",
  "schemaVersion": 1,
  "eventType": "OrderConfirmed",
  "occurredAt": "2026-10-29T10:00:06Z",
  "producer": "order-service",
  "payloadHash": "daf605286700dabcc56f3ba8a254f60b3d6f6d4dded460134df966f7b565f913",
  "payload": {
    "orderId": "ORD-001",
    "status": "CONFIRMED",
    "confirmedAt": "2026-10-29T10:00:06Z"
  }
}
```

| Trường | Kiểu logic | Bắt buộc | Ý nghĩa |
|---|---|---:|---|
| `eventId` | string Identifier (UUID dạng chuỗi hợp lệ) | Có | Định danh duy nhất của event; tạo một lần khi ghi Outbox |
| `aggregateId` | Identifier | Có | Bằng `payload.orderId` |
| `aggregateVersion` | integer ≥1 | Có | Version Order sau terminal transition; tăng đơn điệu |
| `commandId` | string/null | Có mặt trong envelope; có thể null nếu không truy được command gây ra event | Truy vết command/causation liên quan; không dùng dedupe thay eventId |
| `correlationId` | string | Có | Liên kết toàn bộ luồng Order/Saga |
| `schemaVersion` | integer | Có | Phiên bản schema payload |
| `eventType` | string | Có | Tên domain event |
| `occurredAt` | ISO-8601 UTC | Có | Thời điểm nghiệp vụ được commit/phát sinh |
| `producer` | string | Có | Service phát event |
| `payloadHash` | string | Có | SHA-256 của canonical JSON `payload`; không hash envelope chứa chính hash |
| `payload` | object | Có | Dữ liệu nghiệp vụ của event |

Quy tắc:
- `eventId` sinh một lần khi ghi Outbox; publish lại phải giữ nguyên eventId và payload.
- `aggregateId`, `aggregateVersion`, `commandId`, `producer`, `payloadHash` và toàn envelope giữ nguyên qua publish retry.
- `payloadHash` chỉ hash canonical payload. Consumer tính riêng `envelopeDedupeHash` trên canonical envelope hoàn chỉnh đã có payloadHash để phát hiện cùng eventId khác nội dung; hash này lưu Inbox, không nhúng vào envelope nên không self-reference.
- `commandId` chỉ phục vụ liên kết nguyên nhân; không thay thế `eventId`.
- `correlationId` được truyền xuyên suốt từ request tạo Order qua các API nội bộ đến Outbox.
- Timestamp dùng UTC.
- Không đưa dữ liệu nhạy cảm hoặc thông tin thanh toán không cần thiết vào event.
- Payload chỉ chứa dữ liệu cần cho consumer; Notification Service không được tự suy diễn trạng thái từ một event khác.

### 8.3. Schema payload và ví dụ

Các trường được liệt kê dưới đây đều bắt buộc và không được null. Field bổ sung optional tuân theo mục 11. `orderId` theo Identifier tại mục 3.1.1; timestamp phải là ISO-8601 UTC. Envelope phiên bản này dùng `schemaVersion = 1`, `producer = order-service`; chỉ `commandId` được null.

| Event | Trường payload | Kiểu / giá trị |
|---|---|---|
| `OrderConfirmed` | `orderId` | Identifier |
| `OrderConfirmed` | `status` | Hằng `CONFIRMED` |
| `OrderConfirmed` | `confirmedAt` | ISO-8601 UTC; thời điểm Order chuyển CONFIRMED |
| `OrderFailed` | `orderId` | Identifier |
| `OrderFailed` | `status` | Hằng `FAILED` |
| `OrderFailed` | `failedAt` | ISO-8601 UTC; thời điểm Order chuyển FAILED |
| `OrderFailed` | `reasonCode` | `INVENTORY_REJECTED` hoặc `PAYMENT_FAILED` |
| `OrderExpired` | `orderId` | Identifier |
| `OrderExpired` | `status` | Hằng `EXPIRED` |
| `OrderExpired` | `expiredAt` | ISO-8601 UTC; thời điểm chốt EXPIRED, không phải hạn expireAt |

`INVENTORY_REJECTED` ứng với nhánh thất bại do Reserve bị từ chối đã xác minh (T-02); `PAYMENT_FAILED` ứng với Capture thất bại đã xác minh (T-03). Lưu nguyên nhân khi claim nhánh thất bại và giữ nguyên qua compensation. Timeout, retry vượt ngưỡng hoặc compensation chưa xong không được biến thành lý do phát `OrderFailed`.

`occurredAt` bằng timestamp chuyển trạng thái trong payload. Producer kiểm tra eventType/status/timestamp khớp nhau trước khi ghi Outbox; consumer kiểm tra schema trước khi xử lý. Thiếu field bắt buộc, null sai quy định hoặc enum không hỗ trợ phải cách ly/ghi lỗi theo mục 10, không tự suy diễn.

**OrderConfirmed**

```json
{
  "eventId": "00000000-0000-4000-8000-000000000001",
  "aggregateId": "ORD-001",
  "aggregateVersion": 7,
  "commandId": "cmd-capture-001",
  "correlationId": "corr-ord-001",
  "schemaVersion": 1,
  "eventType": "OrderConfirmed",
  "occurredAt": "2026-10-29T10:00:06Z",
  "producer": "order-service",
  "payloadHash": "daf605286700dabcc56f3ba8a254f60b3d6f6d4dded460134df966f7b565f913",
  "payload": {
    "orderId": "ORD-001",
    "status": "CONFIRMED",
    "confirmedAt": "2026-10-29T10:00:06Z"
  }
}
```

**OrderFailed**

```json
{
  "eventId": "00000000-0000-4000-8000-000000000002",
  "aggregateId": "ORD-002",
  "aggregateVersion": 5,
  "commandId": "cmd-release-001",
  "correlationId": "corr-ord-002",
  "schemaVersion": 1,
  "eventType": "OrderFailed",
  "occurredAt": "2026-10-29T10:03:00Z",
  "producer": "order-service",
  "payloadHash": "be51da18c21bd230189d39679044bea183ff62960698e67eb2d2f3ce035b32d9",
  "payload": {
    "orderId": "ORD-002",
    "status": "FAILED",
    "reasonCode": "PAYMENT_FAILED",
    "failedAt": "2026-10-29T10:03:00Z"
  }
}
```

**OrderExpired**

```json
{
  "eventId": "00000000-0000-4000-8000-000000000003",
  "aggregateId": "ORD-003",
  "aggregateVersion": 6,
  "commandId": "cmd-expire-001",
  "correlationId": "corr-ord-003",
  "schemaVersion": 1,
  "eventType": "OrderExpired",
  "occurredAt": "2026-10-29T10:15:10Z",
  "producer": "order-service",
  "payloadHash": "8230ef17f7190ff2faade5f4423b50352d2b5a831373b8c290360850335f2a50",
  "payload": {
    "orderId": "ORD-003",
    "status": "EXPIRED",
    "expiredAt": "2026-10-29T10:15:10Z"
  }
}
```

Các giá trị ID và timestamp trong ví dụ chỉ minh họa cấu trúc, không phải dữ liệu cố định. Enum `reasonCode` được quy định tại mục 8.3; thêm giá trị phải tuân theo quy tắc tiến hóa schema tại mục 11.

## 9. Quy tắc Outbox, Inbox và xử lý trùng

### 9.1. Producer / Outbox

- Service sở hữu trạng thái Order ghi thay đổi Order và domain event tương ứng trong cùng transaction DB.
- Outbox tối thiểu lưu toàn canonical envelope gồm `eventId`, aggregate identity/version, command/correlation, event type/schema, producer, occurredAt, payloadHash và payload; thêm routing/status/claim fields vận hành.
- Publisher chỉ phát event đã commit.
- Nếu publish thành công nhưng Publisher crash trước khi đánh dấu, event có thể được phát lại; eventId không đổi.
- Không xóa event chưa được xác nhận publish; chính sách lưu trữ do Dev xác nhận.

### 9.2. Consumer / Inbox

- Consumer Notification Service lưu dấu đã xử lý với unique key `(consumerName, eventId)`.
- Event đã xử lý: acknowledge/skip, không gửi lại tác dụng phụ nghiệp vụ.
- Event mới: ghi nhận xử lý và tạo tác vụ notification theo transaction nội bộ phù hợp.
- Ghi nhận inbox và tác vụ notification phải được thiết kế tránh trường hợp đánh dấu đã xử lý nhưng mất tác vụ gửi.
- Gửi ra hệ thống bên ngoài không được tuyên bố exactly-once nếu nhà cung cấp không hỗ trợ idempotency hoặc tra cứu giao nhận. Mục tiêu hiện tại là chống xử lý logic trùng trong hệ thống và retry at-least-once.

## 10. Timeout, UNKNOWN và ma trận lỗi

| Thao tác | Tình huống | Trạng thái cần lưu ở Order/Saga | Hành động bắt buộc |
|---|---|---|---|
| Reserve | Timeout/mất phản hồi | Reservation `UNKNOWN`; Saga `RECONCILING` | Query theo `orderId` qua API mục 5.2, đối chiếu `idempotencyKey = reserve:{orderId}:v1`; chưa xác minh thì không capture và không release mù |
| Reserve | Không đủ tồn kho đã xác minh | Reservation `REJECTED`; claim nhánh thất bại nếu Order còn `PENDING` | Không capture; hoàn tất nhánh thất bại theo State Machine |
| Capture | Timeout/mất phản hồi | Capture `UNKNOWN`; Saga `RECONCILING` | Query theo paymentId/capture key; không coi là FAILED |
| Capture | `FAILED` đã xác minh | Capture `FAILED` với reason/retryable/no-debit evidence | Nếu retryable + NO_DEBIT, giữ Order PENDING và chờ owner yêu cầu Attempt mới; chỉ lỗi final không retryable mới được claim nhánh thất bại |
| Release | Timeout/mất phản hồi | Release `UNKNOWN`; Saga `RECONCILING` | GET operation theo release key hoặc GET Reservation theo orderId; retry nguyên body/key, không tuyên bố đã release khi chưa xác minh |
| Cancel | Timeout/mất phản hồi | Bước CANCEL UNKNOWN; giữ nhánh Order đã claim | GET operation theo cancel key hoặc retry nguyên body/key; chưa xác minh thì không chốt đã chặn Reserve muộn |
| Refund | Timeout/mất phản hồi | Refund `UNKNOWN`; Saga `RECONCILING` | Query theo refundId/refund key; không tạo refund key mới |
| Refund | `FAILED` đã xác minh | Refund `FAILED`; Saga cần xử lý ngoại lệ/đối soát | Không đánh dấu Saga hoàn tất; xử lý theo Q-08 |
| Bất kỳ POST nào | Cùng key, khác payload | Không thay đổi trạng thái nghiệp vụ | Trả `409 IDEMPOTENCY_KEY_CONFLICT` |
| Event | Nhận lại cùng eventId | Inbox đã có bản ghi | Bỏ qua tác dụng phụ lặp |
| Event | Schema không tương thích | Không xử lý payload không hiểu | Cách ly/ghi lỗi và cảnh báo; không đoán trường bị thiếu |

### 10.1. Idempotency key chuẩn

| Hành động | Key |
|---|---|
| Create Order | Client sinh UUID; lưu cùng payload hash và Order ID |
| Reserve | `reserve:{orderId}:v1` |
| Cancel | `inventory:cancel:{orderId}:v1` |
| Capture | `payment:capture:{obligationId}:{attemptId}:v1` |
| Release | `inventory:release:{orderId}:{reservationId}:v1` |
| Commit | `inventory:commit:{orderId}:{reservationId}:v1` |
| Undo Commit | `inventory:undo-commit:{orderId}:{reservationId}:{commitId}:v1` |
| Refund | `payment:refund:{orderId}:{paymentId}:v1` |
| Outbox event | UUID `eventId` sinh một lần |
| Consumer xử lý event | `UNIQUE(consumerName, eventId)` |
| Notification logic | `notification:{eventId}:{notificationType}:{channel}` |

Ví dụ key Capture tại §6.1: `payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1`. Các thành phần ID kỹ thuật trong key Gate/Closure dùng nguyên UUID tại §13.4; thành phần ID nghiệp vụ giữ nguyên kiểu Identifier.

Cùng key/cùng payload phải trả lại kết quả đã lưu; cùng key/khác payload trả `409 IDEMPOTENCY_KEY_CONFLICT`. Unique constraint phải được áp dụng tại nơi thực hiện tác dụng phụ, không chỉ kiểm tra ở code gọi.

### 10.2. Retry

Áp dụng chính sách D-03 trong `06-design-decisions.md`: retry lỗi tạm thời theo giới hạn và backoff cấu hình; retry cùng hành động phải dùng cùng key. Trước khi retry thao tác có thể đã thành công nhưng mất phản hồi, query trạng thái hoặc gửi lại cùng key theo contract. Không retry tự động lỗi validation, out-of-stock đã xác minh hoặc idempotency conflict.

Reserve/Capture dùng lịch của operation đã được Architecture giao; Payment UNKNOWN dùng D-04. Cancel/Commit/Undo/Closure không được tự gán lịch 30-query/10-phút: sau timeout, query journal/closure rồi retry cùng key/hash khi lỗi transport được phép; worker lưu send/query counters, lịch kế tiếp, policy version và lỗi cuối. Demo kỹ thuật cho Cancel/Commit/Undo/Closure: tối đa 5 lần gửi trong lịch chính, backoff 1/2/4/8 giây (cấu hình được, jitter cấu hình), sau đó cảnh báo, đối soát nền mỗi 60 giây khi nghĩa vụ mở. Query journal trước lần gửi lại đủ điều kiện; query và send có bộ đếm riêng. Cancel/Closure không có final evidence phải giữ nhánh chưa terminal. Commit/Undo phải gọi Gate mới cho mỗi destination transaction; retry transport trong cùng invocation chỉ replay, transaction mới tạo invocation mới nhưng giữ business command/key/hash. Lỗi final/guard denied/stale generation không retry mù; recovery/takeover dùng token mới nhưng không đổi business identity.

## 11. Tương thích và tiến hóa schema

Một cặp `eventType + schemaVersion` xác định duy nhất một cấu trúc và ngữ nghĩa schema.

| Thay đổi | Phân loại | Version |
|---|---|---|
| Thêm field optional; consumer cũ bỏ qua field lạ, semantics cũ không đổi | Tương thích ngược | Có thể giữ version |
| Thêm enum value mà consumer cũ không xử lý | Không mặc nhiên tương thích | Mặc định tăng version nếu chưa quy định fallback an toàn |
| Thêm field bắt buộc | Phá vỡ tương thích | Tăng version |
| Xóa/đổi tên field | Phá vỡ tương thích | Tăng version |
| Đổi kiểu, format, đơn vị hoặc cấu trúc lồng nhau | Phá vỡ tương thích | Tăng version |
| Đổi ý nghĩa hoặc ràng buộc của field hiện có | Phá vỡ tương thích | Tăng version |

Quy tắc:
- Chỉ thay đổi tương thích ngược như thêm field optional mới được phép giữ version; consumer phải bỏ qua field không biết và không giả định field optional luôn có mặt.
- Thay đổi phá vỡ tương thích phải có version mới; không tái sử dụng cùng version cho hai schema/semantics khác nhau.
- Producer và consumer validate payload theo đúng cặp `eventType + schemaVersion`.
- Producer có thể phát nhiều version trong giai đoạn migration chỉ khi consumer hỗ trợ rõ từng version theo kế hoạch.
- Event đã ghi Outbox phải giữ nguyên payload và version khi publish lại.
- Registry và lựa chọn JSON Schema/Avro/Protobuf là quyết định triển khai, không làm thay đổi quy tắc trên.

### 11.1. Đồng bộ với Inventory và giới hạn triển khai

Đối chiếu nhánh Inventory tại commit eb856bc, migration V001–V005. V004 hỗ trợ key 512; V005 hỗ trợ Order/Reservation Identifier 128 ký tự. ProductId vẫn UUID nội bộ. DB Order/Payment phải theo cùng giới hạn trước khi nghiệm thu tích hợp; tài liệu thiết kế không chứng minh các service đó đã triển khai.

Source `inventory-service` tại `eb856bc3f7825ed5f0392b2afce205c8da38d410` trùng nội dung với `origin/dev` tại thời điểm đối chiếu. Mức độ dưới đây đánh giá **so với target contract**, không chỉ theo sự tồn tại của Controller: `IMPLEMENTED` = đủ target và có test xác minh; `PARTIAL` = có luồng nhưng thiếu target field/guard/quyền; `LEGACY` = chỉ phục vụ schema/journal cũ; `NOT_IMPLEMENTED` = không tìm thấy handler/service target.

| Operation / target endpoint | Controller và method thực tế | DTO / response mapping thực tế | Service method | Test hiện có đã xác minh trong source | Mức độ | Khoảng cách tới target contract | Issue hoàn thiện |
|---|---|---|---|---|---|---|---|
| Reserve — `POST /internal/v1/reservations` | `InventoryController.reserve` (dual prefix) | `ReserveRequest`; internal dùng `InventoryContractResponses.reserve`, legacy trả `Reservation` | `InventoryService.reserve` | `InventoryReserveIntegrationTests` reserve/replay/race; `InventoryLifecycleIntegrationTests.internalReserveAndLookupUseContractFieldsAndPreserveReplayAfterRelease` | PARTIAL | Có key/hash/atomic stock/replay nhưng thiếu common mutation envelope, service auth, header-body matching, intent/fencing và Gate | #54, #57 |
| Reservation by-order — `GET /internal/v1/reservations/by-order/{orderId}` | `InventoryController.reservationByOrder` | Internal by-order ánh xạ `ReservationResponse` chỉ có 5 field | `InventoryService.lookup` | `InventoryReserveIntegrationTests.reservesCallerIdAndQueriesByIdOrderAndKey`; integration test internal lookup/404 | PARTIAL | Target của §3.4.2/§5.2; source thiếu đầy đủ timestamps/nullable-field schema và service auth | #54, #57 |
| Reservation by-ID — `GET /internal/v1/reservations/{reservationId}` | `InventoryController.reservation` (dual prefix) | `Reservation` | `InventoryService.reservation` | `InventoryReserveIntegrationTests.reservesCallerIdAndQueriesByIdOrderAndKey` | LEGACY | Ngoài target contract; Order Orchestrator dùng by-order và operation journal. GET by-ID trả current resource state, 404 không chứng minh no-effect. Selector/query và prefix `/api/v1/inventory` phục vụ tương thích cũ. | — |
| Release — `POST /internal/v1/reservations/{reservationId}/release` | `InventoryReleaseController.release`; `legacyRelease` tách route cũ | `InternalReleaseRequest(commandId,orderId,correlationId)` → `ReleaseResponse`; legacy `ReleaseRequest` → `ReleaseResult` | `InventoryLifecycleService.releaseInternal/release` | `internalReleaseUsesContractBodyAndReplaysOriginalTimestamp`, race/rollback/legacy-snapshot tests | PARTIAL | Có hai hash schema và replay, nhưng target thiếu intentId/payloadHash/fencing, mutation headers/auth, Gate, COMMITTED guard và canonical journal | #54, #57 |
| Cancel — `POST /internal/v1/orders/{orderId}/cancel` | `InventoryController.cancel` qua dual prefix | `CancelRequest(orderId,reason)` → `CancelResult` | `InventoryLifecycleService.cancel` | cancel-before-reserve, endpoint, replay, race và rollback tests trong `InventoryLifecycleIntegrationTests` | PARTIAL | Có guard/journal legacy nhưng thiếu target envelope/header/auth/Gate/fencing; chưa từ chối COMMITTED theo target | #54, #57 |
| GET Operation legacy — `GET /internal/v1/operations?idempotencyKey=...` | `InventoryController.operation` qua dual prefix | `OperationResult(operation,key,responseCode,responsePayload,completedAt)` | `InventoryLifecycleService.operation` → `InventoryOperations.find` | operation length/404/query snapshot tests | LEGACY | Đáp ứng §5.5 cho RESERVE/RELEASE/CANCEL; chưa có canonical `operationId`, commandId/intentId/status/reason và hai target route §13.3 | #54, #57 |
| Commit — `POST /internal/v1/reservations/{id}/commit` | Không có | Không có | Không có | Không tìm thấy | NOT_IMPLEMENTED | Thiếu COMMITTED state/effect, Gate, generation/hash, immutable journal và query | #53, #54, #57 |
| Undo Commit — `POST /internal/v1/reservations/{id}/undo-commit` | Không có | Không có | Không có | Không tìm thấy | NOT_IMPLEMENTED | Thiếu commit/undo identity, branch guard, Gate, stock reversal và canonical journal | #53, #54, #57 |
| Gate — Inventory gọi `POST /internal/v1/saga/gate-invocations` | Không có Inventory Gate client trong source Inventory đối chiếu | Không có | Không có | Không tìm thấy | NOT_IMPLEMENTED | Thiếu per-target-transaction invocation, fail-closed timeout và fencing verification | #49, #54, #57 |
| Closure — `POST/GET /internal/v1/operation-closures...` | Không có | Không có | Không có | Không tìm thấy | NOT_IMPLEMENTED | Thiếu closure journal/tombstone, same-lock race, no-effect proof và canonical query | #49, #51, #54, #57 |

Source hiện tại có endpoint legacy chưa kiểm tra đủ header/body. Contract mục tiêu yêu cầu business mutation có service auth, correlation, command header và body matching, intentId/claimToken/generation. Gate, Closure, Evidence và manual reconciliation dùng schema và quyền riêng tại §13.4. Rollout phải version/expand handler và giữ replay snapshot legacy; không đổi hash record cũ. Request mới mismatch trả `HEADER_BODY_MISMATCH`, token/generation chỉ fencing và không đi vào business hash.

Request Create Order chuyển productId sang storeId/SKU và Reserve thêm caller reservationId là thay đổi phá vỡ tương thích với bản draft trước. Chốt bản này trước rollout Order; không replay payload cũ bằng key mới để né xung đột, không sửa migration/checksum hoặc snapshot lịch sử. API cũ /api/v1/inventory giữ riêng để tương thích; mọi ví dụ mới dùng /internal/v1.

Inventory đã có handler cho validation và một số lỗi DB/transaction; auth và chuẩn hóa mọi exception/routing chưa hoàn tất. 401/403/429 trong ma trận là yêu cầu kiến trúc khi triển khai cơ chế tương ứng, không khẳng định đã có trong code. Chưa nghiệm thu tương thích toàn hệ thống chỉ dựa vào tài liệu hay số test Inventory.

### 11.2. Tiêu chí kiểm chứng đồng bộ

- Create Order lưu principal/owner, consent, payment method, pricing snapshot, storeId/SKU, reservationId và payload trước gửi mạng; restart không đổi yêu cầu.
- Reserve hai SKU cùng cửa hàng, SKU trùng/gộp/tràn integer, ID/key tại biên và vượt giới hạn.
- Cùng key đổi storeId/reservationId/quantity trả 409; không oversell hoặc giữ một phần.
- Reserve/Cancel và Release/Cancel cạnh tranh không trả tồn hai lần; Cancel trước Reserve chặn tác dụng muộn.
- GET operation giữ snapshot gốc, GET Reservation phản ánh trạng thái hiện tại; 404 không được suy thành thất bại xác định.
- Release retry giữ nguyên canonical business payload/key/hash thì replay thành công; chỉ thay đổi canonical business payload với cùng key mới trả `409 IDEMPOTENCY_KEY_CONFLICT`. Thay fencing metadata hợp lệ khi takeover không tạo idempotency conflict. Record legacy tiếp tục replay theo đúng hash schema version đã lưu.
- Migrate giữ dữ liệu/hash/snapshot cũ; xác minh ba event kết thúc và không phát OrderCreated.

**Scenario TV-INV-TAKEOVER-01 — retry Inventory sau takeover (AC-09.1, AC-09.2, AC-09.3, AC-09.4):**

| Bước | Thiết lập / hành động | Kết quả và bằng chứng bắt buộc |
|---:|---|---|
| 1 | Tạo Order/Saga/Inventory intent; Worker A giữ lease hợp lệ với `claimToken=A`, `generation=g`, rồi được cấp dispatch cho một command Inventory. | Lưu snapshot `intentId`, business `commandId`, operation identity/resource, `Idempotency-Key`, canonical business payload/hash, Gate invocation/target transaction và lease history. |
| 2 | Cho A mất lease sau khi request có thể đã rời Order; không giả định request thất bại. | Intent và nghĩa vụ vẫn mở; không đổi business identity/key/hash và không phát side effect bù trừ chỉ vì lease hết. |
| 3 | Worker B takeover bằng conditional update dưới lock sau khi lease A hết. | `claimToken=B`, `generation=g+1`; initial claim/takeover mới tăng generation. Current-claim continue/renew trước khi hết lease không đổi token/generation và không hồi sinh lease đã hết. |
| 4 | B query Gate decision và operation journal/closure của command cũ trước khi gửi lại. | Query dùng đúng intent/command/operation/key/hash. Evidence hợp lệ từ request do A gửi vẫn được intake/dedupe theo source/identity/hash dù A stale; evidence không trao orchestration authority cho A. |
| 5 | Nếu cần một destination transaction mới, B retry cùng business command. | Giữ nguyên `intentId`, business `commandId`, operation identity, `Idempotency-Key` và business payload/hash; dùng token/generation của B và **Gate invocation/targetTransactionId mới**. ACCEPTED cũ không authorize transaction mới. |
| 6 | Thử để A renew, dispatch, xin authority mới hoặc ghi đè Saga sau takeover. | Mọi thao tác quyền của A bị từ chối bởi token/generation/lease guard; A chỉ có thể cung cấp evidence hợp lệ qua intake độc lập. |
| 7 | Hoàn tất race giữa request cũ, retry B và closure/query. | Cùng operation/key/hash replay một journal/effect; unique constraint và same-lock serialization chứng minh không có side effect hoặc stock delta trùng. Conflict payload/hash không được né bằng key mới. |

Traceability triển khai/kiểm thử: #27 sở hữu Saga generation/claim persistence; #49 Durable Intent/Gate/Evidence; #51 takeover/recovery; #54 Inventory Gate/Closure; #56 đối xứng Payment Gate/Closure; #57 component contract/race tests; #33 system resilience evidence. Đây là **test specification** cho implementation/integration tương lai; PR tài liệu này không chạy scenario và không báo PASS runtime.

Các mục này là tiêu chí cho contract/integration tests; lần đồng bộ tài liệu không chạy hoặc tuyên bố các test runtime đã pass.

## 12. Bảo mật và quan sát

- API nội bộ chỉ được gọi bởi service/identity được cấp quyền.
- Không ghi thông tin xác thực, token, dữ liệu thẻ hoặc bí mật vào log/event.
- Log tối thiểu các định danh: `orderId`, `correlationId`, `commandId`, `eventId` (khi có), operation key ở dạng được phép ghi log.
- Không log toàn bộ payload nếu chứa dữ liệu cá nhân/nhạy cảm.
- Theo dõi số lần retry, timeout, trạng thái `UNKNOWN`, tuổi của Saga chưa hoàn tất, Outbox chưa publish và notification đang retry.
- `correlationId` phải được giữ qua các hop để có thể truy vết một luồng từ request tạo Order đến event kết thúc.
- Issue #6 – Draft API and Event Contracts
- Issue #20 – Hoàn thiện API Contract và Event Contract giữa các service

## 13. Đồng bộ contract mục tiêu Phase 3

Các contract dưới đây là **mục tiêu thiết kế**. Endpoint hiện có trong source được ghi ở mục 15; việc xuất hiện trong bảng không chứng minh đã implemented.

### 13.1. Session Authentication và Authorization

| Endpoint | Request | Thành công | Lỗi/quyền |
|---|---|---|---|
| `GET /api/v1/auth/csrf` | Không yêu cầu session; cùng origin | `200 {headerName:"X-CSRF-TOKEN", token}`, tạo/đọc CSRF cookie; `Cache-Control: no-store` | `429`, `5xx`; token không phải authentication |
| `POST /api/v1/auth/login` | CSRF bootstrap hợp lệ; username/password qua TLS | `204`, rotate session ID, set ROWSESSION HttpOnly/SameSite; không trả password/token | `401 INVALID_CREDENTIALS`, rate limit; response không tiết lộ user có tồn tại |
| `POST /api/v1/auth/logout` | Session + CSRF | `204`, invalidate session/cookie | Idempotent; session hết hạn vẫn không mở quyền mới |
| `GET /api/v1/auth/me` | Session | `200 {principalId, displayName, roles}` tối thiểu | `401 UNAUTHENTICATED` |

Public Create và Request Attempt chỉ dành cho CUSTOMER. Kiểm session và quyền trước replay; key Create theo `principalId + key`. CUSTOMER chỉ đọc và yêu cầu Attempt cho Order của mình. Ngoại lệ chỉ cho GET Order: OPERATOR phải có grant hiện hành `ORDER_READ:<orderId>` khớp chính xác theo DB15 §14.1. Vai trò OPERATOR không tự cấp quyền đọc, không cấp Create, Attempt, Capture, Refund, thay đổi trạng thái/ledger hoặc reconciliation nội bộ. `/auth/me` chỉ công khai vai trò danh tính trong roles, không trả grant.

Xác minh lại tài khoản và vai trò hiện hành cho session được bảo vệ. Tài khoản mất, bị vô hiệu hóa hoặc danh tính thay đổi/không hợp lệ làm mất hiệu lực session và trả 401 UNAUTHENTICATED. Lỗi DB phải từ chối truy cập, không dùng quyền cũ. Recovery dùng principal/consent snapshot đã commit, không phụ thuộc session còn sống. Internal API chỉ tin service identity và operation role; không chuyển cookie người dùng sang service đích.

Session idle/absolute timeout là cấu hình; hết hạn trả `401 UNAUTHENTICATED`, không làm hủy Order/intent đã commit. Logout idempotent xóa cookie và server session. CSRF token gắn với phiên/anonymous bootstrap, rotate sau login và không được đưa vào URL/log.

Catalog tối thiểu cho UI: `GET /api/v1/catalog/items?storeId={storeId}` yêu cầu session, trả `200 {storeId,currency,priceVersion,items:[{sku,name,unitPrice,availableForOrder}]}`; `unitPrice` là decimal string. Đây là read model do Order sở hữu/đồng bộ từ nguồn giá authoritative, chỉ giúp UI hiển thị. Create vẫn đọc lại catalog hiện hành trong transaction, xác minh SKU/giá/version và lưu snapshot; client không gửi hoặc quyết định amount. `400 INVALID_STORE`, `404 CATALOG_NOT_FOUND`, `401/403`, `5xx`; cache dùng ETag nhưng Create không tin cache client.

### 13.2. Payment Attempt public contract

Trong GET, `canRetryPayment` là gợi ý cho người gọi. CUSTOMER owner dùng cùng quyết định eligibility hiện hành với cấp Attempt, giữ ngữ nghĩa `retryReason` hiện có (`ATTEMPT_ALREADY_OPEN` hoặc null). OPERATOR luôn nhận false và null tương ứng. `attempts[].retryable` vẫn phản ánh kết quả nghiệp vụ đã xác minh. GET không giữ chỗ hay cấp quyền tạo Attempt; khi xử lý lệnh phải kiểm tra lại dưới khóa.

Ví dụ request và response cho cùng Attempt hiện hành tại §4.2. `obligationId`, `attemptId` và `commandId` của response dùng UUID kỹ thuật canonical do Order cấp.

```json
{
  "paymentMethod": "MOCK_BALANCE",
  "consentReference": "CONSENT-ORD-001"
}
```

```json
{
  "orderId": "ORD-001",
  "obligationId": "00000004-0000-4000-8000-000000000002",
  "attemptId": "00000003-0000-4000-8000-000000000003",
  "commandId": "00000002-0000-4000-8000-000000000008",
  "status": "NOT_STARTED",
  "reasonCode": null,
  "amount": "300000.00",
  "currency": "VND",
  "acceptedAt": "2026-10-29T10:05:00Z"
}
```

Create sinh/lưu `consentReference` từ `paymentConsent=true` và trả/hiển thị reference an toàn qua GET Order; Request Attempt phải gửi đúng reference đó, không gửi lại boolean để tạo consent mới. Attempt đầu do Saga cấp sau Reserve. Attempt tiếp theo chỉ do owner yêu cầu khi current Attempt `FAILED` final, no-debit, retryable, Order PENDING, Reservation RESERVED/protected và DB clock trước TTL. Hai request cạnh tranh serialize trên obligation/current pointer; một request tạo Attempt, request còn lại replay hoặc nhận `409 ATTEMPT_ALREADY_OPEN`. UNKNOWN/IN_PROGRESS chặn Attempt mới. Session hết hạn trả 401 và không thay durable intent đã cấp trước đó. Callback cũ được lưu làm evidence cho đúng Attempt, không đổi current pointer sai. Payment DB vẫn phải enforce tối đa một successful debit trên toàn obligation.

### 13.3. Inventory Commit, undo và query

| Operation | Endpoint/key | Final response | Guard chính |
|---|---|---|---|
| Commit | `POST /internal/v1/reservations/{id}/commit`; `inventory:commit:{orderId}:{reservationId}:v1` | `COMMITTED`, commitId, committedAt | RESERVED, Gate accepted, generation/command/hash khớp |
| Query Commit | `GET /internal/v1/reservations/{id}/commits/{commitId}` hoặc operation query | COMMITTED/FAILED/IN_PROGRESS | Authoritative journal; 404 không phải no-effect khi command đang bay |
| Undo Commit | `POST /internal/v1/reservations/{id}/undo-commit`; `inventory:undo-commit:{orderId}:{reservationId}:{commitId}:v1` | RELEASED, undoId, undoneAt | Branch không thể Confirm; đúng Commit; không Order CONFIRMED |
| Query undo | `GET /internal/v1/inventory/operations/by-idempotency-key/{key}` hoặc `GET /internal/v1/inventory/operations/{operationId}` | final/current snapshot | Không suy luận từ timeout |
| Release/Cancel | endpoint hiện có | RELEASED/guard snapshot | Từ chối COMMITTED; Cancel guard chặn Reserve muộn |

Commit, Release, Cancel và undo serialize trên cùng Inventory Order/reservation lock. Hai thứ tự cạnh tranh đều trả journal của operation thắng. COMMITTED được bổ sung vào enum Reservation; Release/Cancel thường trả `409 RESERVATION_COMMITTED`. Undo là operation service-only, không public.

Mọi mutation Inventory dùng service identity, `X-Correlation-Id`, `X-Command-Id`, `Idempotency-Key`; body Commit/Undo bắt buộc `orderId`, `reservationId` (khớp path), `correlationId`, `commandId`, `intentId`, `claimToken`, `generation`, `payloadHash`. Commit body thêm `commitId`; undo thêm `commitId,undoId,reason`. `commandId`, `intentId`, `claimToken` và header `X-Command-Id` dùng UUID kỹ thuật canonical; header/body tracing phải khớp. Preimage Commit/Undo và lỗi hash theo §3.1.2. Commit response `{operation,orderId,reservationId,commitId,status:"COMMITTED",committedAt,idempotencyKey}`; Undo response `{operation:"UNDO_COMMIT",orderId,reservationId,commitId,undoId,status:"RELEASED",undoneAt,idempotencyKey}`. Key Undo dài tối đa 411 ký tự với ba ID ≤128 ký tự; không cắt ngắn. `UNDO_NOT_ALLOWED` nếu sai Commit đã lưu hoặc Order còn quyền Confirm/đã CONFIRMED. `409` dùng `STALE_GENERATION`, `GATE_DENIED`, `RESERVATION_NOT_RESERVED`, `RESERVATION_COMMITTED`, `UNDO_NOT_ALLOWED`, `IDEMPOTENCY_KEY_CONFLICT`; `404` không chứng minh no-effect.

Ví dụ Undo request cho `/internal/v1/reservations/RSV-001/undo-commit` với `X-Command-Id: 00000002-0000-4000-8000-000000000006`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: inventory:undo-commit:ORD-001:RSV-001:COMMIT-001:v1`:

```json
{
  "orderId": "ORD-001",
  "reservationId": "RSV-001",
  "commitId": "COMMIT-001",
  "undoId": "UNDO-001",
  "reason": "ORDER_EXPIRED",
  "intentId": "00000001-0000-4000-8000-000000000006",
  "payloadHash": "355cb286cfb4987c0f1c6ffd511f62ca4c7adde63ee0cfad6f0f830595de3286",
  "commandId": "00000002-0000-4000-8000-000000000006",
  "correlationId": "corr-ord-001",
  "claimToken": "00000005-0000-4000-8000-000000000005",
  "generation": 8
}
```

Query chuẩn: `GET /internal/v1/inventory/operations/{operationId}` hoặc `GET /internal/v1/inventory/operations/by-idempotency-key/{key}`, service identity + correlation, trả immutable journal `{operationId,operation,commandId,intentId,orderId,reservationId,status,reasonCode,responsePayload,completedAt}`. `commandId` và `intentId` của canonical journal là UUID kỹ thuật canonical; `operationId` giữ kiểu định danh của journal. Current Reservation GET chỉ trả resource state; Reserve/Commit/Release/Cancel/Undo journal không bị ghi đè bởi state sau.

### 13.4. Gate, Closure và Evidence

#### Trusted Capture Attempt authority (F01)

`GET /internal/v1/saga/capture-attempt-authorities/{intentId}` dùng HTTPS, đúng một Bearer credential của Payment và đúng một `X-Correlation-Id` và `X-Command-Id`. Xác thực và phân quyền trước validation. `intentId` và command header là UUID kỹ thuật canonical. Request không có body, query hoặc `Idempotency-Key`.

Response 200 có đúng tám field non-null `intentId, commandId, obligationId, attemptId, orderId, ownerPrincipalId, ordinal, payloadHash`. Bốn technical ID là UUID canonical, Order và principal là Identifier, ordinal là số nguyên dương và hash là canonical Capture SHA-256. Order chỉ đọc snapshot committed nhất quán của current Capture Attempt, obligation, SEND đã commit, owner, consent và giá đã lưu. GET không đổi state, không gọi ngược service và không cấp quyền debit.

GET trả 401 khi credential thiếu/trùng/sai, 403 cho service khác, 400 khi request/tracing không hợp lệ, 404 khi binding thật sự không có, 409 khi command xung đột hoặc binding hiện tại không đủ điều kiện, và 503 khi dữ liệu lưu mâu thuẫn hoặc dependency không khả dụng. Không suy NO_EFFECT từ 404 hoặc timeout.

Payment xác thực và kiểm canonical Capture hash của caller trước lookup; hash sai trả 400. Exact authenticated replay từ journal đứng trước GET. Cache miss gọi GET ngoài effect transaction, đối chiếu bảy field với command đã validate và kiểm ordinal dương; 200 sai schema/identity/hash trả 503 và ghi audit an toàn, không dùng replay để che integrity mismatch. Trong target transaction, kiểm lại replay, scope và ordinal dưới khóa, xin Gate mới, rồi commit debit, journal và proof nguyên tử. Mất response sau commit hoặc commit chưa rõ giữ UNKNOWN và đối soát/replay theo định danh cũ.

Profile thử nghiệm 5.000 ms gồm local replay 250 ms, authority GET 750 ms, pool/lock 500 ms, Gate 1.500 ms (connect 500 ms đã tính trong Gate), effect/commit 1.250 ms và transport/reply 750 ms. Dùng ngân sách còn lại theo đồng hồ monotonic ở phía gọi, không reset khi fallback, chừa ngân sách cho các pha sau. Các cap Order-side phải phù hợp với deadline còn lại; không truyền deadline giữa service trong CR này. Các giá trị này phục vụ đo thử, chưa là SLA hoặc mặc định production.


| Contract | Trường bắt buộc | Kết quả |
|---|---|---|
| `POST /internal/v1/saga/gate-invocations` | invocation/intent/business command/target transaction/fencing theo exact contract dưới | `ACCEPTED/DENIED`; chỉ đúng invocation/transaction |
| `GET /internal/v1/saga/gate-invocations/{invocationId}` | service identity + correlation | Decision evidence; không cấp quyền mới |
| `POST /internal/v1/operation-closures` | closure/operation/command/Attempt/resource/fencing theo exact contract | `EFFECT_FOUND/EFFECT_UNRESOLVED/NO_EFFECT` |
| `GET /internal/v1/operation-closures/{closureId}` | service identity + correlation | Closure observation hoặc final snapshot/tombstone theo trạng thái |
| `POST /internal/v1/saga/evidence` | stable evidence identity, operation/result/hash | `202 ACCEPTED/DUPLICATE`; không cấp quyền |

Destination mở local transaction, giữ lock, gọi Gate transaction Order ngắn, rồi commit effect+journal hoặc rollback. Gate timeout/lost response rollback destination transaction; decision không được tái sử dụng ở transaction mới. Closure có thể tạo obligation row/tombstone khi record effect chưa tồn tại, dùng unique constraint và cùng lock với Capture. Closure kỹ thuật cho Capture UNKNOWN quá hạn chỉ xác minh/no-effect; không claim EXPIRING và không cấp Refund/Release.

Exact contract:

- Gate mutation `POST /internal/v1/saga/gate-invocations`: service identity + tracing; body `{invocationId,orderId,intentId,operation,commandId,targetTransactionId,attemptId,payloadHash,claimToken,generation,destinationService}`. Key `gate:{intentId}:{targetTransactionId}:v1`. Response `200 {invocationId,decisionId,decision,reasonCode,decidedAt,generation}`. Mỗi destination transaction có invocation mới; replay chỉ cùng invocation/key/hash. ACCEPTED của transaction cũ không authorize transaction mới. Query `GET /internal/v1/saga/gate-invocations/{invocationId}` chỉ đọc evidence.
- Closure mutation tại owner đích: `POST /internal/v1/operation-closures`, key `closure:{service}:{operation}:{commandId}:{attemptId-or-resource}:v1`. Body `{closureId,orderId,intentId,operation,commandId,attemptId,obligationId,resourceId,ownerPrincipalId,payloadHash,claimToken,generation}`; identity tham chiếu command cần đóng. Capture bắt buộc obligationId, attemptId, commandId và ownerPrincipalId từ Order snapshot đã xác thực, resourceId null. Inventory bắt buộc resourceId là reservationId đã cấp hoặc orderId đối với Cancel theo Order, còn attemptId/obligationId/ownerPrincipalId null. payloadHash là hash command gốc. Gate kiểm quyền closure riêng; tombstone khóa đúng operation/identity và chỉ chặn generation ≤ generation đóng.
- Closure trả `200 {closureId,status,effectId,reasonCode,closedAt}`. `EFFECT_FOUND` là kết quả cuối có effect, effectId bắt buộc. `EFFECT_UNRESOLVED` khi journal còn IN_PROGRESS hoặc kết quả chưa xác định, closedAt null; tiếp tục query đúng operation và closure, giữ mọi guard bù trừ/chốt. `NO_EFFECT` cần kết quả cuối chứng minh không có effect và tombstone bền vững dưới cùng lock với command. Hai kết quả cuối có closedAt và replay bất biến. Query journal closure bằng `GET /internal/v1/operation-closures/{closureId}` (closureId lưu cùng key); query Capture theo key tại §6.2, Inventory theo §13.3. 404 không chứng minh no-effect.
- Evidence intake `POST /internal/v1/saga/evidence`, key `evidence:{sourceService}:{operation}:{evidenceId}:v1`; body `{evidenceId,sourceService,orderId,intentId,operation,commandId,attemptId,resourceId,status,reasonCode,amount,currency,resourceVersion,observedAt,commandPayloadHash,evidenceHash}`. ResourceVersion tăng theo operation journal; amount/currency bắt buộc với bằng chứng tài chính có số tiền, null với operation phi tài chính. Xác thực service nguồn có thẩm quyền với operation, đối chiếu ownership/identity và commandPayloadHash với intent; tính lại evidenceHash trên JSON canonical của evidence (loại chính evidenceHash). Dedupe theo evidence key/hash, từ chối xung đột cùng version và không ghi đè kết quả cuối bằng evidence cũ/chưa rõ. Không kiểm claim/lease của worker đã dispatch; evidence chỉ ghi nhận dữ kiện, không cấp dispatch right hoặc đổi branch. Response `202 {evidenceId,disposition:"ACCEPTED|DUPLICATE|STALE",receivedAt}`. Query `GET /internal/v1/saga/evidence/{evidenceId}`.
- Manual reconciliation: `GET /internal/v1/reconciliation/orders/{orderId}` trả Saga/obligation/evidence/audit read model; `POST /internal/v1/reconciliation/orders/{orderId}/decisions`, key `reconciliation:{orderId}:{decisionId}:v1`, yêu cầu Operator service identity/role, body `{decisionId,action,reason,evidenceIds}`, trả `202 {decisionId,status:"RECORDED",recordedAt}`. Action chỉ thuộc tập đã được Architecture cho phép; không sửa trực tiếp ledger/state.

Lỗi hash tuân §3.1.2. Tùy contract, lỗi giao thức và quyền trả `400 VALIDATION_ERROR/HEADER_BODY_MISMATCH`, `401/403`, `404 INTENT_OR_RESOURCE_NOT_FOUND`, `409 IDEMPOTENCY_KEY_CONFLICT/STALE_GENERATION/GATE_DENIED/DECISION_ALREADY_FINAL`, `5xx`. Timeout luôn query theo ID/key hoặc retry cùng business identity; không dùng ACCEPTED cũ, token mới hay generation mới để đổi hash.

Field contract chung: các ID dùng kiểu UUID kỹ thuật canonical hoặc Identifier theo §3.1.1, bắt buộc có mặt và theo nullable của từng schema; payloadHash là đúng 64 ký tự hex lowercase SHA-256; `generation` integer ≥1; timestamp string UTC. Gate và Evidence dùng `attemptId` của đúng Capture cho CAPTURE và của Capture thành công cho REFUND; operation Inventory dùng `attemptId: null`. Closure dùng identity của operation gốc; Capture Closure giữ đúng Attempt, obligation, owner và `resourceId: null`. Gate response dùng `reasonCode: null` khi ACCEPTED. Hash đều là SHA-256 hex lowercase. Enum operation là `RESERVE/CAPTURE/COMMIT/RELEASE/CANCEL/UNDO_COMMIT/REFUND/CLOSURE`; decision `ACCEPTED/DENIED`; closure `EFFECT_FOUND/EFFECT_UNRESOLVED/NO_EFFECT`. Field lạ hoặc null sai schema trả 400.

#### CR-49-C/O — Liên kết Closure với lệnh gốc

**Điều kiện áp dụng.** Đây là delta contract cho #49, #54 và #56. Chỉ áp dụng sau review độc lập về bảo mật và khóa, thống nhất API14/DB15 và tích hợp contract. Không bật route, dispatcher hoặc worker bằng việc tích hợp tài liệu. Cohort thử nghiệm cô lập mặc định tắt. Không thay đổi authority của REFUND, RELEASE hoặc UNDO_COMMIT.

**Danh tính.** O là intent đã commit quyền SEND của lệnh gốc. C là intent riêng có operation `CLOSURE`, cùng Order và Saga, có UUID intent và command riêng do Order cấp một lần. Không ép `closureId` (Identifier) thành UUID, tra theo current Attempt, lấy dòng mới nhất hoặc suy C từ O. H là hash business O theo §3.1.2, đối chiếu với O, C.payload_hash và C.request_payload.payloadHash. K là hash Closure theo §3.1.2 của đúng mười trường ổn định, kể cả null, sau khi bỏ claimToken và generation. K không thay H. Key O theo §10.1. C dùng đúng key Closure ở trên. K, hai cặp UUID, hai key, closureId và scope không đổi khi retry hoặc takeover.

| O | Owner xác thực | Scope bắt buộc | Null tường minh |
|---|---|---|---|
| RESERVE, COMMIT | inventory-service | resourceId = reservationId đã cấp | attemptId, obligationId, ownerPrincipalId |
| CANCEL | inventory-service | resourceId = orderId | attemptId, obligationId, ownerPrincipalId |
| CAPTURE | payment-service | obligationId, attemptId, ownerPrincipalId đã xác minh | resourceId |

**Header.** Ngoài §3.4, hai POST trong bảng dưới bắt buộc cùng bộ ba giá trị. Tên header không phân biệt hoa thường. Sau khi parse HTTP, mỗi tên phải có đúng một giá trị đơn, cấm thiếu, rỗng, lặp kể cả cùng giá trị, danh sách nối bằng dấu phẩy, whitespace trong giá trị hoặc ép kiểu. UUID phải round-trip theo §3.1.1. Không truyền bộ này trên Gate khác, GET, Evidence hoặc business POST khác. Từ chối khi sai ngữ cảnh.

| Header | Giá trị |
|---|---|
| `X-Closure-Intent-Id` | C.intentId, UUID canonical, khác O.intentId |
| `X-Closure-Command-Id` | C.commandId, UUID canonical, khác O.commandId |
| `X-Closure-Request-Hash` | K, đúng 64 ký tự hex thường |

| POST | Body chính xác theo §13.4 | X-Command-Id | Idempotency-Key |
|---|---|---|---|
| Order → owner `/internal/v1/operation-closures` | 12 trường, intentId, operation, commandId của O, payloadHash = H | O.commandId | `closure:{service}:{O.operation}:{O.commandId}:{attemptId-or-resource}:v1` |
| Owner → Order `/internal/v1/saga/gate-invocations` | 11 trường, intentId và commandId của C khớp header, operation = CLOSURE, payloadHash = H | C.commandId | `gate:{C.intentId}:{targetTransactionId}:v1` |

Giữ nguyên orderId, attemptId (hoặc null), claimToken, generation và X-Correlation-Id trên hai chặng của cùng lần gọi. Owner tự cấp invocationId và targetTransactionId mới cho từng transaction, đặt destinationService theo service đã xác thực. Không chuyển tiếp Authorization. Mỗi chiều dùng credential riêng qua HTTPS đến origin cấu hình cố định, không redirect, không dùng Cookie, session, CSRF hoặc header tự khai làm quyền. Xác thực caller và role trước mọi replay. Không log token, credential hoặc payload.

**Thứ tự xử lý**

1. Order commit C và binding theo [DB15 §14.5](15-database-design.md#145-transaction-sql-chuẩn). Mỗi SEND cần trace và dispatch generation đã commit trước I/O. Không giữ transaction Order khi gọi owner. Kiểm tra O đầy đủ trước khi chấp nhận H, kể cả tập trường, key, thứ tự và nhóm SKU, store, commitId, reason CANCEL, Attempt, consent, principal, amount và currency từ snapshot độc lập. Không sửa payload lỗi để khớp hash.
2. Owner kiểm caller Order, header, schema, key, H tham chiếu nếu có và tự tính K trước replay. So toàn bộ binding bất biến với journal. Exact final trả lại snapshot cũ kể cả khi generation thay đổi, không nâng coverage. Nếu chưa final, khóa cùng guard như O, đọc lại trước ghi. Nếu thiếu O, không lấy tuple tự khai làm bằng chứng. Chỉ Gate xác nhận đúng binding mới cho phép ghi dưới guard. Không tạo Attempt để có khóa. Không gọi Order lookup thứ hai dưới khóa.
3. Gate xác thực owner theo O. So header C với body Gate, tính lại K từ binding đã lưu, kiểm H, key, scope, cùng Saga và owner. Hash Gate §3.1.2 vẫn trên toàn body. Replay yêu cầu **đồng thời** đúng hash Gate, tuple ba header đã kiểm với binding bất biến, caller, key, invocation và target. Không chấp nhận decision legacy thiếu liên kết. Replay đúng trả nguyên quyết định cũ, không cấp quyền mới. Invocation mới phải kiểm lại nhánh, trạng thái, TTL, lease, token và generation bằng DB clock sau khóa. C.dispatch_generation phải bằng g của claim hiện hành, O đã SEND với latest dispatch ≤ g. Giữ điều kiện compensation hợp lệ hoặc duy nhất Closure kỹ thuật CAPTURE UNKNOWN đúng Attempt khi PENDING đã đến hạn, không cho forward. Không gọi ngược owner.
4. Owner chỉ commit với response Gate đúng schema, invocationId, generation, decisionId hợp lệ và ACCEPTED của transaction đang mở. Giữ ngoại lệ gọi Gate dưới khóa đích của Architecture 17 §Gate, không mở rộng ngân sách, pool hoặc retry. DENIED, timeout, mất response hay sai binding phải rollback toàn bộ ghi đích. GET decision chỉ đối soát. Transaction mới dùng invocation và target mới. Commit guard, journal, proof và tombstone khi cần trong cùng transaction trước khi trả kết quả. Giữ nguyên response Gate, response Closure và hai GET §13.4. GET Closure theo closureId đã gắn key, không nhận token claim.
5. Evidence giữ nguyên 16 trường và GET proof 20 trường ở dưới. Dùng identity O, commandKey O, không thay bằng C. Dedupe xác thực theo source trước B0. B0 chỉ đọc đúng version đã commit, ngoài transaction Order. Owner phải chứng minh liên kết với transaction đã commit theo DB15 trước khi trả proof. Order kiểm K, H, C, O, lịch sử ACCEPTED tương ứng và latest dispatch dưới khóa trước ghi. Không yêu cầu worker gửi Evidence còn lease. Không hồi sinh quyền của worker stale.
6. NO_EFFECT đòi guard thật và `closedGeneration = closure.generation >= latestDispatch(O)`. Không lấy generation hiện tại thay generation lịch sử. EFFECT_FOUND giữ effectId và proof gốc riêng, không chuyển thành SUCCEEDED. EFFECT_UNRESOLVED giữ mở và query tiếp. Closure không cấp Attempt, Refund, SEND, nhánh hoặc terminal Outbox. Không có proof, timeout và 404 đều không chứng minh no-effect.

**Lỗi theo thứ tự kiểm tra.** Không thay tập lỗi của các route khác.

| Điều kiện | Kết quả |
|---|---|
| Thiếu, lặp hoặc sai credential / service không có quyền | 401 UNAUTHENTICATED / 403 FORBIDDEN |
| Thiếu/lặp header Closure, UUID sai, sai schema hoặc gửi sai ngữ cảnh | 400 VALIDATION_ERROR |
| Header và body không khớp về ID hoặc tracing | 400 HEADER_BODY_MISMATCH |
| H hoặc K sai định dạng, sai preimage hay tham chiếu của đúng intent | 400 INVALID_PAYLOAD_HASH |
| Không có identity đúng scope khi lookup | 404 INTENT_OR_RESOURCE_NOT_FOUND |
| Preimage hợp lệ nhưng key, closureId, cặp C, invocation hoặc target đã gắn snapshot khác | 409 IDEMPOTENCY_KEY_CONFLICT |
| Fencing thất bại với invocation hợp lệ | Gate 200 DENIED với reasonCode hiện hành. Owner rollback, trả 409 STALE_GENERATION hoặc GATE_DENIED |
| Không thể xác minh, binding legacy thiếu dữ liệu, lỗi hạ tầng hoặc timeout upstream | 503 SERVICE_UNAVAILABLE nếu còn trả được response, giữ nghĩa vụ mở |

[Bộ vector liên dịch vụ](../../order-service/src/test/resources/closure-contract/commands.json) dùng dữ liệu tổng hợp, không chứa credential. Xem ví dụ Capture bên dưới. Không coi vector là bằng chứng endpoint live.

**Bảng kiểm liên dịch vụ bắt buộc trước khi bật cohort** (chạy cho cả bốn vector, trừ ca riêng theo owner). Mỗi ca từ chối phải kiểm tra snapshot hai DB, chỉ cho phép audit và decision đúng quy định. Không dùng response thiếu effect để suy tombstone.

| Đầu vào hoặc lịch cạnh tranh | Quan sát bắt buộc |
|---|---|
| Bỏ lần lượt từng header, hai dòng cùng tên khác casing, giá trị ghép hoặc header trên POST khác | 400, không có Gate ACCEPTED mới |
| Đổi ID của C ở Gate nhưng giữ header, đổi X-Command-Id O thành C ở Closure | 400 HEADER_BODY_MISMATCH |
| Thay H hoặc K một chữ số, đổi principal, resource hoặc Attempt mà giữ K | 400 INVALID_PAYLOAD_HASH khi kiểm preimage sai. Nếu tính lại K trên scope sai thì không được cấp Gate |
| O có H/K tự nhất quán nhưng thiếu commitId, SKU lặp, reason sai hoặc amount/currency khác snapshot | Từ chối trước quyền, không tự sửa payload |
| Đổi credential giữa hai chặng hoặc service khác gọi đúng key đã final | 401 hoặc 403 trước replay, không tiết lộ snapshot |
| Giữ khóa rồi takeover hoặc hết TTL, response ACCEPTED bị mất | DB clock sau khóa, rollback đích khi không nhận ACCEPTED, transaction mới có invocation và target mới |
| C và O cùng tranh guard theo cả hai thứ tự, journal IN_PROGRESS, lỗi giữa các lần ghi | Chỉ effect hợp lệ hoặc guard bao phủ thắng, trạng thái chưa rõ giữ mở, lỗi rollback toàn bộ |
| B0 timeout/404, proof sai version, g thấp hơn latest O, duplicate sau restart | Không suy no-effect. Exact duplicate đã lưu giữ receivedAt, không gọi B0 lại |
| Duplicate Closure ATT-1 sau ATT-2, g lớn hơn snapshot final | Trả đúng snapshot ATT-1. Giữ nguyên closedGeneration, journal ATT-2, current pointer và số debit |

#### Ví dụ command, Gate và Closure

Ví dụ Commit request với `X-Command-Id: 00000002-0000-4000-8000-000000000007`, `X-Correlation-Id: corr-ord-001`, `Idempotency-Key: inventory:commit:ORD-001:RSV-001:v1`:

```json
{
  "orderId": "ORD-001",
  "reservationId": "RSV-001",
  "commitId": "COMMIT-001",
  "commandId": "00000002-0000-4000-8000-000000000007",
  "correlationId": "corr-ord-001",
  "intentId": "00000001-0000-4000-8000-000000000007",
  "claimToken": "00000005-0000-4000-8000-000000000004",
  "generation": 7,
  "payloadHash": "5c929de32c14f5f45d1442a8d53ab67b08021ec4f5cdb7b6eacb7768aa5ede8f"
}
```

Ví dụ Gate invocation và response cho Commit trên: key `gate:00000001-0000-4000-8000-000000000007:ITX-009:v1`, query `GET /internal/v1/saga/gate-invocations/00000006-0000-4000-8000-000000000001`. Header `X-Command-Id: 00000002-0000-4000-8000-000000000007` khớp body, với `X-Correlation-Id: corr-ord-001`. Replay giữ các identity đã cấp.

```json
{
  "invocationId": "00000006-0000-4000-8000-000000000001",
  "orderId": "ORD-001",
  "intentId": "00000001-0000-4000-8000-000000000007",
  "operation": "COMMIT",
  "commandId": "00000002-0000-4000-8000-000000000007",
  "targetTransactionId": "ITX-009",
  "attemptId": null,
  "payloadHash": "5c929de32c14f5f45d1442a8d53ab67b08021ec4f5cdb7b6eacb7768aa5ede8f",
  "claimToken": "00000005-0000-4000-8000-000000000004",
  "generation": 7,
  "destinationService": "inventory-service"
}
```

```json
{
  "invocationId": "00000006-0000-4000-8000-000000000001",
  "decisionId": "00000007-0000-4000-8000-000000000001",
  "decision": "ACCEPTED",
  "reasonCode": null,
  "decidedAt": "2026-12-03T08:00:05Z",
  "generation": 7
}
```

Ví dụ Capture Closure dưới đây dùng thêm ba header sau và `X-Command-Id` của O. Khi gọi Gate, giữ nguyên bộ ba và chuyển `X-Command-Id` sang command của C.

```http
X-Closure-Intent-Id: 00000006-0000-4000-8000-000000000004
X-Closure-Command-Id: 00000007-0000-4000-8000-000000000004
X-Closure-Request-Hash: e75276a5f8cd152caa336c5f4b98af00f7578a1ef7ba9f21ff9ae988ac5c1fce
```

Ví dụ Capture Closure, key `closure:payment-service:CAPTURE:00000002-0000-4000-8000-000000000004:00000003-0000-4000-8000-000000000001:v1`:

```json
{
  "closureId": "CLOSE-001",
  "orderId": "ORD-001",
  "intentId": "00000001-0000-4000-8000-000000000004",
  "operation": "CAPTURE",
  "commandId": "00000002-0000-4000-8000-000000000004",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "obligationId": "00000004-0000-4000-8000-000000000001",
  "resourceId": null,
  "ownerPrincipalId": "USER-001",
  "payloadHash": "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf",
  "claimToken": "00000005-0000-4000-8000-000000000005",
  "generation": 8
}
```

Ví dụ Closure `NO_EFFECT` khi tombstone thắng trước Capture (kịch bản riêng với Capture thành công ở §6.1):

```json
{
  "closureId": "CLOSE-001",
  "status": "NO_EFFECT",
  "effectId": null,
  "reasonCode": "COMMAND_CLOSED_BEFORE_EFFECT",
  "closedAt": "2026-12-03T08:10:00Z"
}
```

Ví dụ Evidence cho Commit sau khi lease của worker gửi lệnh hết hạn, key `evidence:inventory-service:COMMIT:EVID-COMMIT-001:v1`:

```json
{
  "evidenceId": "EVID-COMMIT-001",
  "sourceService": "inventory-service",
  "orderId": "ORD-001",
  "intentId": "00000001-0000-4000-8000-000000000007",
  "operation": "COMMIT",
  "commandId": "00000002-0000-4000-8000-000000000007",
  "attemptId": null,
  "resourceId": "RSV-001",
  "status": "COMMITTED",
  "reasonCode": null,
  "amount": null,
  "currency": null,
  "resourceVersion": 1,
  "observedAt": "2026-12-03T08:00:06Z",
  "commandPayloadHash": "5c929de32c14f5f45d1442a8d53ab67b08021ec4f5cdb7b6eacb7768aa5ede8f",
  "evidenceHash": "b5940a5238e65802e61e5253b6b59aef3861eeb17c6a979238bfc39c01ff9869"
}
```

#### B0. Tra cứu proof lịch sử tại owner

| Endpoint | Caller được phép | Request | Thành công |
|---|---|---|---|
| `GET /internal/v1/journal-proofs/{intentId}/versions/{resourceVersion}?operation={originalOperation}&commandId={commandId}` tại Inventory hoặc Payment | Chỉ Order service đã xác thực và được cấp quyền | `X-Correlation-Id`; bốn tham số lookup bắt buộc, mỗi tham số đúng một lần; không body, không mutation key | `200` với proof của đúng phiên bản đã commit |
| `GET /internal/v1/saga/evidence/{evidenceId}` tại Order | Inventory hoặc Payment đã xác thực, cùng source với record | `X-Correlation-Id`; `evidenceId` Identifier; không body, không mutation key | `200 {evidence,receivedAt}`, hai field bắt buộc và non-null |

Order dùng HTTPS, cấu hình đích tin cậy theo owner của operation, service credential và timeout hữu hạn. `intentId` và `commandId` là UUID canonical §3.1.1. `originalOperation` thuộc tập operation nghiệp vụ dưới đây; closure dùng operation gốc. `resourceVersion` trên path là số thập phân không âm, tối đa 64 chữ số; trong JSON là integer, không phải string. Counter mới bắt đầu từ 1; không tạo phiên bản 0 hoặc metadata giả cho legacy row. Owner tra cứu exact version và kiểm cả operation/command. Request mang identity lookup; không mang snapshot, hash dự kiến hay kết quả để owner echo.

Owner proof GET chỉ đọc committed immutable snapshot từ journal của chính owner. GET không ghi dữ liệu, gọi Gate hoặc callback Order. Current resource state, latest journal version và dữ liệu do Evidence tự khai không thay thế historical snapshot. Owner trả `400 VALIDATION_ERROR` khi lookup sai format, `401/403` cho lỗi xác thực/quyền, `404` khi không có bản ghi khớp chính xác bốn tham số, `503 SERVICE_UNAVAILABLE` khi journal không khả dụng. Timeout hữu hạn và mọi kết quả thiếu proof đều fail closed. Không suy NO_EFFECT từ 404 hay từ lỗi hạ tầng.

**Exact response owner proof.** Tất cả 20 field dưới đây phải có mặt; cấm field ngoài schema. Kiểu Identifier/UUID và UTC theo §3.1.1. Mọi hash là SHA-256 hex lowercase 64 ký tự.

| Field | Kiểu và nullable |
|---|---|
| `sourceService`, `operation` | String enum, non-null. Inventory sở hữu RESERVE/COMMIT/RELEASE/UNDO_COMMIT/CANCEL, Payment sở hữu CAPTURE/REFUND. |
| `orderId`, `evidenceId` | Identifier, non-null; giữ nguyên wire evidence ID do owner cấp. |
| `intentId`, `commandId` | UUID canonical, non-null. |
| `attemptId` | UUID canonical hoặc null theo bảng operation. |
| `resourceId` | Identifier hoặc null theo bảng operation. |
| `status`, `reasonCode` | Status string enum theo bảng; reason code Identifier hoặc null đúng snapshot theo contract operation. |
| `amount`, `currency` | Với CAPTURE/REFUND normal, amount là decimal string dương theo §3.1.1 (giữ nguyên scale) và currency là VND. Với Inventory hoặc mọi closure, cả hai null. |
| `resourceVersion` | JSON integer non-null, không âm, tối đa 64 chữ số. |
| `commandPayloadHash`, `evidenceHash` | Hash non-null của command gốc và Evidence tương ứng. |
| `commandKey` | String non-null, original business idempotency key theo §10.1. |
| `observedAt` | Timestamp UTC non-null của snapshot đã commit. |
| `result`, `closure`, `tombstone` | Object hoặc null theo các bảng bên dưới. |

Mỗi version giữ nguyên `evidenceId`, `resourceVersion`, `observedAt`, `evidenceHash` và snapshot qua retry. Chiếu đúng 16 field của Evidence POST từ proof và so canonical bytes với envelope gốc, kể cả null, amount scale và observedAt; tính lại evidenceHash theo §3.1.2, chỉ loại chính `evidenceHash`. Đối chiếu `commandKey` và `commandPayloadHash` với durable intent của Order. Result/closure/tombstone đều lấy từ owner journal đã commit; không suy result từ status hay từ envelope nhận vào. Giữ nguyên business schema, key và preimage của các POST/GET hiện có.

**Normal proof.** `result` non-null, `closure` và `tombstone` null. Bảng liệt kê exact result field set; tất cả field được nêu là bắt buộc. Các ID trong result giữ Identifier; timestamps UTC. Field nullable trong result theo bảng. Những field trùng envelope, path hoặc key phải khớp nguồn canonical; với Reserve REJECTED, result có thể mang reservationId null dù envelope vẫn chỉ reservationId đã cấp cho intent.

| Operation | Status | attemptId / resourceId trong envelope | Result và nullable |
|---|---|---|---|
| CAPTURE | IN_PROGRESS / UNKNOWN / FAILED / SUCCEEDED | Attempt của Capture; resourceId null hoặc paymentId khớp result | `{paymentId,debitEvidence,retryable}`. paymentId non-null, retryable boolean. SUCCEEDED: POSTED và false; FAILED: NO_DEBIT, retryable theo journal; IN_PROGRESS/UNKNOWN: debitEvidence null và false. |
| REFUND | IN_PROGRESS / UNKNOWN / FAILED / SUCCEEDED | Successful Capture Attempt; resourceId là paymentId của Capture | `{refundId,paymentId}`, cả hai non-null, từ cùng Refund journal. Đối chiếu successful Capture/Attempt, tiền và currency. |
| RESERVE | RESERVED / REJECTED | null; reservationId đã cấp | Snapshot §5.1 `{reservationId,orderId,status,reservedAt,reasonCode}`. RESERVED: reservationId/reservedAt non-null và reasonCode null; REJECTED: reservationId/reservedAt null và reasonCode non-null. |
| RELEASE | RELEASED | null; reservationId | Snapshot §5.3 `{reservationId,orderId,status,releasedAt}`, non-null. |
| COMMIT | COMMITTED | null; reservationId | `{commitId}`, non-null. |
| UNDO_COMMIT | RELEASED | null; reservationId | `{commitId,undoId}`, non-null, đúng Commit gốc. |
| CANCEL | CANCELLATION_RECORDED | null; orderId | `{reservationStatus}`, non-null: RELEASED, REJECTED hoặc NOT_CREATED. |

**Closure proof.** Chỉ áp dụng CAPTURE, RESERVE, COMMIT, CANCEL theo authority hiện hành. `operation` là operation gốc; `result` null và `closure` non-null. CAPTURE giữ Attempt gốc, resourceId null, amount/currency null. Owner bind obligationId và ownerPrincipalId qua original authenticated closure request và guard record; hai field ấy không thuộc proof envelope. Inventory giữ attemptId null và resourceId của intent gốc (reservationId hoặc orderId với CANCEL).

Closure có đúng `{closureId,closureKey,closureRequestHash,generation,closedAt,effectId}`. Bốn field đầu non-null: Identifier, idempotency string, SHA-256 và integer ≥1 theo thứ tự. closureKey theo công thức Closure hiện hành. closureRequestHash theo §3.1.2, loại claimToken và generation, khác vai trò với original commandPayloadHash trong envelope.

| Status | closedAt / effectId | tombstone | Cách dùng |
|---|---|---|---|
| NO_EFFECT | Timestamp UTC / null | Bắt buộc | Chỉ tombstone đã commit và bao phủ latest dispatch mới chứng minh no-effect. |
| EFFECT_FOUND | Timestamp UTC / Identifier | null | Closure snapshot đã kết thúc, giữ cả snapshot generation cũ để đối soát. Trong Evidence, đây là observation, không thay bằng SUCCEEDED của command gốc. |
| EFFECT_UNRESOLVED | null / null | null | Observation chưa xác định, không tự đóng obligation. |

Tombstone có đúng `{intentId,commandId,attemptId,resourceId,commandPayloadHash,closedGeneration}`. Sáu field bắt buộc có mặt. ID/nullability và hash khớp original command trong proof, closedGeneration là integer ≥1, bằng closure.generation và phải bao phủ latest dispatch khi Order kiểm lại dưới lock. Tombstone lấy từ guard đã commit, không được dựng từ closure response khi thiếu proof.

**Identity và namespace Evidence.** Định danh logic là `(sourceService, evidenceId)`. Mỗi owner cấp `evidenceId` duy nhất xuyên mọi operation của mình. Hai source được phép dùng cùng wire Identifier cho hai bằng chứng độc lập nếu mỗi bằng chứng đều hợp lệ. Order lấy source từ service principal đã xác thực và kiểm source khai trong envelope khớp principal được phân quyền cho operation. Lookup và dedupe dùng cặp source đã xác thực và wire ID. Evidence GET giữ path hiện có, chỉ trả record thuộc caller và trả 404 nếu caller không có record tương ứng. Envelope 16 trường, wire Identifier, Evidence key và hash preimage giữ nguyên.

**Order intake và đọc lại.** Order kiểm caller/key/envelope/hash, sau đó trả exact stored duplicate trong namespace của caller trước khi tra owner, kể cả khi owner không khả dụng. Cùng cặp source/ID nhưng envelope hoặc hash khác là conflict, kể cả khi đổi operation. Duplicate hoặc conflict không thay đổi authority hay snapshot đã lưu. Nếu chưa có record, gọi owner ngoài Order database transaction; không giữ Order lock qua network. Khi có proof, adapter tương lai phải xác thực exact response schema, so/recompute 16 field và kiểm metadata bổ sung trước khi chuyển sang `Facts`, `JournalSnapshot`, `ClosureJournal` và `Tombstone`. Những field bổ sung như evidenceId, observedAt, evidenceHash, closureRequestHash và undoId không mặc định được kiểm chỉ nhờ interface hiện có. Trong Order transaction, recheck bound intent, original command key/hash, ownership, Attempt/resource và latest dispatch trước khi ghi. Không cấp dispatch, tạo Attempt hay đổi branch/terminal Order/Outbox từ thao tác xác minh proof.

Giữ mapping intake hiện có: thiếu proof/owner timeout/unavailable → `503 SERVICE_UNAVAILABLE`; format/proof result mismatch → `400 VALIDATION_ERROR`; hash sai → `400 INVALID_PAYLOAD_HASH`; không tìm thấy identity binding → `404 INTENT_OR_RESOURCE_NOT_FOUND`; cùng identity/version hoặc final outcome xung đột → `409 IDEMPOTENCY_KEY_CONFLICT`; auth theo existing contract. Evidence GET chỉ trả `evidence` là exact original 16-field envelope và `receivedAt` là timestamp UTC đã lưu. Unknown hoặc cross-source → 404; STALE có thể không tạo row. GET không cần proof owner để đọc row đã lưu.

##### Ví dụ B0

Proof Inventory cho Commit Evidence đã minh họa ở trên, tại `GET /internal/v1/journal-proofs/00000001-0000-4000-8000-000000000007/versions/1?operation=COMMIT&commandId=00000002-0000-4000-8000-000000000007`.

```json
{
  "evidenceId": "EVID-COMMIT-001",
  "sourceService": "inventory-service",
  "orderId": "ORD-001",
  "intentId": "00000001-0000-4000-8000-000000000007",
  "operation": "COMMIT",
  "commandId": "00000002-0000-4000-8000-000000000007",
  "attemptId": null,
  "resourceId": "RSV-001",
  "status": "COMMITTED",
  "reasonCode": null,
  "amount": null,
  "currency": null,
  "resourceVersion": 1,
  "observedAt": "2026-12-03T08:00:06Z",
  "commandPayloadHash": "5c929de32c14f5f45d1442a8d53ab67b08021ec4f5cdb7b6eacb7768aa5ede8f",
  "evidenceHash": "b5940a5238e65802e61e5253b6b59aef3861eeb17c6a979238bfc39c01ff9869",
  "commandKey": "inventory:commit:ORD-001:RSV-001:v1",
  "result": {
    "commitId": "COMMIT-001"
  },
  "closure": null,
  "tombstone": null
}
```
Proof Payment cho ví dụ Capture Closure NO_EFFECT ở trên, tại `GET /internal/v1/journal-proofs/00000001-0000-4000-8000-000000000004/versions/1?operation=CAPTURE&commandId=00000002-0000-4000-8000-000000000004`. Closure request hash tính từ body Capture Closure ở trên sau khi loại claimToken và generation.

```json
{
  "orderId": "ORD-001",
  "intentId": "00000001-0000-4000-8000-000000000004",
  "operation": "CAPTURE",
  "commandId": "00000002-0000-4000-8000-000000000004",
  "attemptId": "00000003-0000-4000-8000-000000000001",
  "resourceId": null,
  "sourceService": "payment-service",
  "status": "NO_EFFECT",
  "reasonCode": "COMMAND_CLOSED_BEFORE_EFFECT",
  "amount": null,
  "currency": null,
  "resourceVersion": 1,
  "commandPayloadHash": "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf",
  "evidenceId": "EVID-CLOSE-001",
  "observedAt": "2026-12-03T08:10:00Z",
  "evidenceHash": "1cf5cb572f080ee3f8f0c9bbc01ff10f5e8721322a327533016631d53e832759",
  "commandKey": "payment:capture:00000004-0000-4000-8000-000000000001:00000003-0000-4000-8000-000000000001:v1",
  "result": null,
  "closure": {
    "closureId": "CLOSE-001",
    "closureKey": "closure:payment-service:CAPTURE:00000002-0000-4000-8000-000000000004:00000003-0000-4000-8000-000000000001:v1",
    "closureRequestHash": "e75276a5f8cd152caa336c5f4b98af00f7578a1ef7ba9f21ff9ae988ac5c1fce",
    "generation": 8,
    "closedAt": "2026-12-03T08:10:00Z",
    "effectId": null
  },
  "tombstone": {
    "intentId": "00000001-0000-4000-8000-000000000004",
    "commandId": "00000002-0000-4000-8000-000000000004",
    "attemptId": "00000003-0000-4000-8000-000000000001",
    "resourceId": null,
    "commandPayloadHash": "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf",
    "closedGeneration": 8
  }
}
```
Order Evidence GET tại `GET /internal/v1/saga/evidence/EVID-CLOSE-001`, với caller Payment và record đã được chấp nhận.

```json
{
  "evidence": {
    "orderId": "ORD-001",
    "intentId": "00000001-0000-4000-8000-000000000004",
    "operation": "CAPTURE",
    "commandId": "00000002-0000-4000-8000-000000000004",
    "attemptId": "00000003-0000-4000-8000-000000000001",
    "resourceId": null,
    "sourceService": "payment-service",
    "status": "NO_EFFECT",
    "reasonCode": "COMMAND_CLOSED_BEFORE_EFFECT",
    "amount": null,
    "currency": null,
    "resourceVersion": 1,
    "commandPayloadHash": "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf",
    "evidenceId": "EVID-CLOSE-001",
    "observedAt": "2026-12-03T08:10:00Z",
    "evidenceHash": "1cf5cb572f080ee3f8f0c9bbc01ff10f5e8721322a327533016631d53e832759"
  },
  "receivedAt": "2026-12-03T08:10:01Z"
}
```

##### Kiểm chứng thiết kế và bàn giao implementation

| Requirement | Guard / case cần xác minh | Checkpoint dự kiến khi được cấp quyền |
|---|---|---|
| #49 B0 P2, API14 §13.4, DB15 §14.5.1 | Inventory và Payment cùng wire ID đều hợp lệ: intake và GET trả hai record riêng; caller chỉ thấy record của mình, caller không có record nhận 404. Source tự khai không đổi namespace. Cùng source/ID: exact duplicate replay trước owner lookup, payload/hash khác hoặc đổi operation trả 409. Replay legacy UUID và non-UUID giữ PK, audit references và original envelope, kể cả owner down. Kiểm authority và snapshot bất biến khi replay, conflict hoặc sai source. | B1 source-scoped lookup/dedupe và tests legacy, B4 cross-service |
| FR-11/13, BR-10, D-03/D-04, AC-11.5 | v1 đến sau v2: lookup đúng v1; STALE cho observation cũ theo intake, giữ late authoritative result khi hợp lệ. Same-version/final conflict không ghi đè. Stored exact duplicate vẫn replay khi owner down. | B1 adapter/Order boundary, B4 cross-service |
| API14 §3.1.2, BR-20, D-12, AC-13.2/13.4 | Forged identity/hash/result bị từ chối; original command hash khác closure request hash; Capture Closure resourceId null; old-generation EFFECT_FOUND giữ để đối soát, stale NO_EFFECT không đóng obligation. | B1 kiểm proof, B2 Inventory, B3 Payment, B4 fixtures độc lập |
| FR-13, AC-13.3, Arch17 §8 | Owner lookup nằm ngoài Order transaction; source isolation, timeout/404/missing proof không thành NO_EFFECT; owner GET không gọi Gate/callback. Kiểm tombstone đã commit dưới lock. | B1 HTTP/TLS boundary, B2/B3 owner endpoints, B4 lỗi mạng |
| FR-14, BR-22, AC-11.3/11.4, policy #67 | Rollback không tạo proof/version; retry, restart và restore giữ exact history; thiếu history fail closed. | B2/B3 local transaction và restore, B4 tích hợp |
| FR-08/13, BR-20, AC-07.3/08.1, MQ16 | Refund proof giữ successful Capture Attempt; late Refund giữ terminal EXPIRED và terminal Outbox. | B3 Payment binding, B4 end-to-end regression |

B0 quy định interface và test cases. B1–B4 cần quyền riêng. Existing Order Intake, schema logic và F04 tests là căn cứ đối chiếu, chưa chứng minh owner HTTP transport hoặc production owner adapters.

### 13.5. Refund và manual reconciliation

Refund toàn phần tham chiếu successful payment và đúng UUID của successful Capture Attempt đã lưu, với amount/currency authoritative và một refund obligation. Gate/Evidence dùng Attempt đó; Refund không cấp Attempt mới và không thêm `attemptId` vào business POST/GET hay preimage. Query Capture và Refund tách biệt. `FAILED` final đặt compensation reason/manual flag, không polling như UNKNOWN, không key v2 và không báo thành công. Operator contract tối thiểu chỉ gồm GET Order/Saga/obligation/evidence, POST evidence decision có role, reason và audit; không cho sửa trực tiếp ledger/state. Late Refund chỉ áp dụng EXPIRED, mở một Saga obligation và không phát terminal event mới.

### 13.6. Event envelope canonical

Chỉ ba type `OrderConfirmed`, `OrderFailed`, `OrderExpired`. Envelope bắt buộc đúng §8.2: `eventId,eventType,aggregateId,aggregateVersion,commandId,correlationId,schemaVersion,occurredAt,producer,payloadHash,payload`. PayloadHash chỉ hash canonical payload; Inbox tính envelope dedupe hash riêng. Identity/hash bất biến qua retry; payload không chứa session, credential, balance hoặc claim token.

## 14. Ma trận cross-review Phase 3–5

| Capability | BA/ADR | Architecture | API endpoint | DB/table/constraint | Event/MQ | AC/Test |
|---|---|---|---|---|---|---|
| Auth/ownership | ADR-SYNC-14/19 | 10 Hybrid Payment | auth + Create/Get/Attempt | users/principal, orders.owner | Không event auth | AC-12.1 |
| Create replay | D-02, FR-01/02 | 09 T-00 | POST/GET Order | idempotency unique principal+key | — | AC-01.1–01.4 |
| Reserve | BR-02/05/14 | 09 Reservation | Inventory Reserve/query | reservation/journal/guard | HTTP only | AC-02.1–02.3 |
| Capture Attempt/unique debit | ADR-SYNC-13/16 | 09 §5; 10 Attempt | Request Attempt + Capture/query | obligation, attempts, unique successful debit | HTTP only | AC-04.1, AC-10.2 |
| Gate/Closure | ADR-SYNC-02/03 | 17 Gate/Closure | Gate/closure/query/evidence | decision, intent, tombstone unique | HTTP only | AC-09.2, AC-13.3/13.4 |
| Commit/Confirm | ADR-SYNC-01/17 | 10 option A | Commit/query; Order GET | commit journal; terminal+Outbox | OrderConfirmed | AC-03.1/03.2 |
| TTL/Release/Cancel/undo | D-06, BR-13/21 | 09 T-04/T-08 | Inventory operations/query | guard/journal/lease | OrderExpired | AC-06.1–06.4, AC-13.5 |
| Refund/Late Refund/manual | D-05/D-14 | 09 S-11/S-13 | Refund/query; evidence | refund obligation/ledger/audit | Không terminal mới | AC-07.1–07.4, AC-09.4 |
| Recovery | NFR-04/05 | 17 §5–8 | Query/closure/evidence | claimToken/lease/generation/schedule | — | AC-09.1–09.4 |
| Outbox/Inbox/Task | D-09/10 | 10 §9; SD-12 | Event contract | outbox; inbox+task tx | exchange/queue terminal | AC-08.1–08.4 |
| Retention | NFR-09a/09b | 17 evidence checklist | Không public cleanup | không xóa obligation/journal/tombstone mở | giữ dedupe window | AC-11.3, AC-13.1 |

Định danh tối đa 128, key tối đa 512, payload hash canonical, amount decimal string/currency ISO, timestamp UTC. Source of truth là owner DB; không cross-DB FK/query. Retry theo D-03, Payment UNKNOWN theo D-04, TTL/compensation theo D-06. Ma trận đã đối chiếu ADR-SYNC-01..19; không tạo quyết định nghiệp vụ mới.

## 15. Implementation handoff

| Issue | Có thể tái sử dụng | Phải bổ sung/sửa | Dependency | Acceptance test |
|---|---|---|---|---|
| #26 | Create/Get, validation, replay snapshot | Session owner, consent/pricing snapshot, principal-scoped key | Auth + DB Order | AC-01, AC-12.1 |
| #27 | Conditional terminal + Outbox | Commit evidence, DB clock/branch/intent guards | #28–31/#45 | AC-03, AC-08.1 |
| #28/#29 | Reserve/Release/Cancel/query | Gate, COMMITTED, Commit/undo/closure | Inventory DB/API | AC-02, AC-10.1, AC-13.5 |
| #30/#31 | Capture/query skeleton | Obligation/multi-Attempt/ledger/Refund/closure | Payment DB + Auth | AC-04/05/07/10.2 |
| #32/#33 | Test fixtures | Contract/race/fault/replay matrices | all contracts | AC-09/11/13 |
| #45 | Saga persistence pieces | Orchestrator, dispatcher, recovery, evidence/closure | API + DB | AC-06/09 |

Đề xuất cập nhật/tách issue sau review: Authentication; Payment Attempt+ledger; Inventory Commit+undo; Gate+Closure; Saga Orchestrator; Notification Inbox+Task. Chưa tạo/sửa issue. Milestone: HP-1 backend Create→Reserve→Capture→Commit→Confirm; HP-2 UI+Outbox+RabbitMQ+Notification; RP TTL/compensation/Refund/recovery/fault/concurrency/observability. Không bỏ guard để rút ngắn HP-1.
