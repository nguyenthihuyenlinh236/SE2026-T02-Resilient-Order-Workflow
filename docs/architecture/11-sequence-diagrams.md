# 11. Sequence Diagrams

Các diagram là thiết kế. TX chỉ áp dụng trong service sở hữu dữ liệu. HTTP sau commit intent. Gate và closure theo [17](17-saga-persistence-and-recovery.md). Chỉ principal đã xác thực và đủ quyền được yêu cầu Attempt mới. Xem [Acceptance Criteria](12-acceptance-criteria.md).

## 1. Cách đọc và phạm vi

Mũi tên tới `Order và Saga` có thể là Order API, orchestrator, dispatcher hoặc recovery worker; vai trò cụ thể được ghi trong bước. `TX` chỉ bao quanh dữ liệu một service. Mũi tên HTTP không nằm trong TX nguồn. Response nét đứt là evidence chỉ sau khi Order xác minh operation identity, entity ID, payload hash và kết quả từ owner authoritative.

Mỗi kịch bản dưới đây có contract kiểm thử tại mục cuối: mục đích, tiền điều kiện, participant, kết quả, invariant và AC. Diagram mô tả thứ tự; contract ngăn người đọc bỏ qua guard khi chuyển diagram thành test.

## SD-01 · Happy Path

```mermaid
sequenceDiagram
    participant U as Khách hoặc Operator
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    U->>O: Đăng nhập và đặt hàng có consent
    O->>O: TX tạo Order Saga và snapshot replay
    O-->>U: Tiếp nhận bất đồng bộ
    O->>O: TX lưu Reserve intent và quyền gửi
    O->>I: Reserve cùng key (Order không giữ TX)
    I->>I: BEGIN TX, lock Inventory Order/SKU
    I->>O: Gate đúng claim/command/hash
    O->>O: TX ngắn commit Gate decision
    O-->>I: ACCEPTED
    I->>I: Giữ hàng + journal, COMMIT TX
    I-->>O: RESERVED
    O->>O: TX lưu evidence và cấp ATT-1
    O->>P: Capture với key ATT-1 (ngoài TX Order)
    P->>P: BEGIN TX, lock payment obligation
    P->>O: Gate đúng ATT-1/command/hash
    O->>O: TX ngắn commit Gate decision
    O-->>P: ACCEPTED
    P->>P: Debit + journal + snapshot, COMMIT TX
    P-->>O: SUCCEEDED
    O->>O: TX lưu evidence và cấp Commit intent
    O->>I: Commit cùng key
    I->>I: BEGIN TX, lock reservation
    I->>O: Gate quyền Commit
    O-->>I: Gate decision commit: ACCEPTED
    I->>I: COMMITTED + journal, COMMIT TX
    I-->>O: Bằng chứng Commit
    O->>O: TX kiểm clock, Confirm và Outbox. Saga đủ nghĩa vụ
    O-->>U: GET trả CONFIRMED
```

## SD-02 · Inventory không đủ hàng

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>O: TX chuẩn bị Reserve
    O->>I: Reserve cùng key, qua gate
    I->>I: TX kiểm tồn và lưu REJECTED
    I-->>O: REJECTED đã xác minh
    O->>O: Claim COMPENSATING và kiểm không còn intent/tác dụng
    O->>O: TX FAILED và OrderFailed
    Note over O,P: Không cấp Attempt
```

## SD-03 · Capture FAILED có thể thử lại

```mermaid
sequenceDiagram
    participant U as Khách hoặc Operator
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>P: ATT-1 đã cấp quyền, stable key
    P->>P: TX lưu FAILED, không debit
    P-->>O: Thiếu số dư đã xác minh
    O-->>U: PENDING, có thể thử lại, TTL giữ nguyên
    U->>O: Yêu cầu thử lại và request key
    O->>O: TX kiểm session, owner, clock và khóa Order. cấp ATT-2
    O->>P: Capture ATT-2 qua gate
    P->>P: TX khóa nghĩa vụ và debit một lần
    P-->>O: SUCCEEDED
    O->>O: Tiếp tục Commit rồi Confirm như SD-01
```

## SD-04 · Capture UNKNOWN chặn lần mới

```mermaid
sequenceDiagram
    participant U as Khách hoặc Operator
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>O: TX lưu quyền gửi ATT-1
    O->>P: Capture ATT-1 qua gate
    P--xO: Mất phản hồi
    O->>O: Lưu UNKNOWN và lịch query
    U->>O: Xin Attempt mới
    O-->>U: Đang xác minh. chặn yêu cầu
    O->>P: Query ATT-1 theo key cũ
    Note over O,I: Giữ hàng và không claim hết hạn khi UNKNOWN
```

## SD-05 · Capture xác minh sau TTL

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>P: Query ATT-1 sau hạn
    P-->>O: SUCCEEDED đã lưu
    O->>O: TX lưu chứng cứ. claim EXPIRING, không Confirm
    O->>I: Query/đóng intent Commit. Release hoặc hoàn tác nếu đủ guard
    I-->>O: Chứng cứ tồn kho và guard
    O->>P: Refund toàn phần, khóa ổn định
    P->>P: TX khóa nghĩa vụ, credit và snapshot
    P-->>O: Refund SUCCEEDED
    O->>O: TX EXPIRED, Saga hoàn tất và OrderExpired
```

## SD-06 · Reserve đến muộn sau Cancel

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>I: Query Reserve
    I-->>O: 404, chưa có snapshot
    O->>O: Kiểm closure Capture và branch trước Cancel
    O->>I: Cancel cùng key
    I->>I: TX khóa Order, ghi guard kể cả khi chưa giữ
    I-->>O: Chứng cứ guard
    O->>I: Reserve đã bị chậm trên mạng
    I-->>O: Từ chối, không đổi tồn
    O->>O: Chốt nếu tất cả nghĩa vụ đều đủ chứng cứ
```

## SD-07 · Crash khi Capture có thể đã thành công

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>O: TX lưu quyền dispatch
    O->>P: Capture qua gate
    P->>P: TX debit và snapshot
    P--xO: Crash trước lưu kết quả
    O->>O: Phục hồi intent, không tin thiếu trace gửi
    O->>P: Query cùng Attempt/key
    P-->>O: SUCCEEDED đã commit
    O->>O: Ghi chứng cứ với claim hiện tại, tiếp tục theo TTL
```

## SD-08 · Mất lease và tiếp quản

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    participant A as Worker A
    participant B as Worker B
    A->>O: TX cấp quyền gửi rồi bị treo
    B->>O: TX takeover lease hết, tăng generation
    alt Order còn hạn và branch còn quyền
        B->>P: Retry cùng command/key, generation mới
        P->>P: BEGIN TX, lock obligation
        P->>O: Gate generation mới
        O-->>P: ACCEPTED
        P->>P: Effect/journal COMMIT
    else Order hết hạn
        B->>P: Closure đúng ATT-1/command
        alt Closure thắng khóa trước Capture cũ
            P->>P: TX tombstone no-effect ATT-1
            A->>P: Capture cũ tới muộn
            P-->>A: Replay tombstone, không debit
        else Capture cũ đã Gate/effect trước
            P-->>B: SUCCEEDED/IN_PROGRESS snapshot
            B->>O: Lưu evidence và xử lý Refund
        end
    end
    Note over A,O: A không dispatch/compensate mới; response cũ chỉ vào evidence intake
```

## SD-09 · Commit cạnh tranh TTL và Release/Cancel

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    alt Commit thắng Inventory lock trước
        O->>I: Commit qua gate, key ổn định
        I->>I: TX COMMITTED + journal
        I--xO: Mất phản hồi Commit
        O->>O: TTL thắng Order lock, đóng Confirm
        O->>I: Query Commit
        I-->>O: COMMITTED đúng reservation
        O->>I: Release thường đến muộn
        I-->>O: Từ chối COMMITTED
        O->>I: Undo-commit được EXPIRING cấp quyền
        I->>I: TX đảo đúng một lần + guard
    else Release/Cancel thắng Inventory lock trước
        O->>I: Release/Cancel đúng branch
        I->>I: TX RELEASED/guard + journal
        O->>I: Commit đến muộn
        I-->>O: Từ chối, replay journal
    end
    O->>O: EXPIRED chỉ sau Refund và Inventory evidence
```

## SD-10 · Refund FAILED bền vững

```mermaid
sequenceDiagram
    participant U as Khách hoặc Operator
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>P: Refund đúng Capture và stable key
    P->>P: TX lưu FAILED cuối
    P-->>O: FAILED đã xác minh
    O->>O: TX lưu audit, giữ nghĩa vụ và trạng thái Order
    O-->>U: Cảnh báo Operator
    U->>O: Tra cứu, đối chiếu chứng cứ và chuyển cấp
    Note over O,P: Không key v2 và không tự tuyên bố đã hoàn tiền
```

## SD-11 · Capture muộn sau EXPIRED

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    P-->>O: Bằng chứng khoản thu muộn
    O->>O: TX mở lại Saga chỉ cho LATE_REFUND nếu nghĩa vụ chưa xong
    O->>P: Refund toàn phần với key ổn định
    P->>P: TX journal và credit đúng một lần
    P-->>O: Refund SUCCEEDED đã xác minh
    O->>O: TX Saga COMPLETED
    Note over O,I: EXPIRED bất biến, không Reserve/Capture hoặc terminal event mới
```

## SD-12 · RabbitMQ hoặc Notification gián đoạn

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    participant Q as RabbitMQ
    participant N as Notification
    O->>O: TX Order terminal và Outbox
    O->>Q: Publish với eventId ổn định
    Q--xO: Broker down hoặc mất confirm
    O->>Q: Retry cùng eventId khi phục hồi
    Q-->>O: Confirm, không return
    Q->>N: Deliver hoặc redeliver
    alt Event hợp lệ trong giới hạn inline
        N->>N: TX Inbox và 0..N Task, replay cùng hai hash không thêm Task
        N-->>Q: ACK sau commit
        opt Có Task cần gửi
            N->>N: Worker gửi Task sau ACK
            N--xN: Task send lỗi/crash
            N->>N: Recovery scan Task bền vững, retry cùng identity
            N->>N: Đánh dấu SENT khi kênh xác nhận
        end
    else Lỗi inline hoặc conflict hash
        N->>N: Guard invoker khóa UUID, helper definer chỉ đọc có fence hay không bằng statement VOLATILE mới
        alt Không có fence và inline XOR commit thành công
            N-->>Q: ACK sau commit quarantine
        else Có fence, timeout hoặc lỗi
            N->>N: Pause, không ACK
        end
    else Raw vượt L
        N->>N: Không tạo Inbox/Task, theo nhánh admission SD-12 bên dưới
    end
    Note over O,N: Lỗi gửi thông báo không đổi Order
```

**SD-12 · Nhánh vượt L theo [CR-H06-64-01](../quality/issue-64/admission-change-request.md).**
Đây là thiết kế đích theo [DB15 §7.3 và §14.4](15-database-design.md), mặc định tắt.
Khi chưa có admission tin cậy, dừng trước cả bước tạo file tạm. External ACK vẫn HOLD.

```mermaid
sequenceDiagram
    participant Q as RabbitMQ
    participant N as Notification
    participant D as Notification DB
    participant S as Kho object
    Note over N,D: READ COMMITTED, khóa UUID cấp transaction dùng chung với inline
    N->>D: R lấy khóa, statement VOLATILE mới kiểm fence và ref legacy theo UUID, W, locator
    Note over D: Guard invoker chặn mọi external INSERT ngoài finalize kể cả khác UUID cùng locator
    alt Conflict, timeout hoặc R UNKNOWN
        N->>N: HOLD, không I/O, không cấp lại, không ACK
    else Owner nhận xác nhận commit RESERVED mới
        Note over N,S: Ngoài transaction, dừng nếu locator đã tồn tại bất ngờ
        N->>S: Force và close temp mã hóa, publish create-only một lần
        N->>S: Sync, đọc lại và kiểm binding, version, bytes, hash và size
        alt Không chứng minh được độ bền hoặc mất quyền sở hữu
            N->>N: HOLD, giữ fence và object, không publish lại
        else Object đã xác minh
            N->>D: F khóa lại, kiểm RESERVED, token và binding, finalize bằng role riêng
            D->>D: INSERT ref và chuyển COMMITTED nguyên tử, lỗi rollback cả hai
            opt F UNKNOWN
                N->>D: Probe trong transaction đọc mới, 0 không chứng minh rollback
                Note over N,D: 1 chỉ xác nhận tuple và token, phải chứng minh finalize và fence COMMITTED
                N->>S: Kiểm lại object ngoài transaction, không recreate
            end
            alt Chứng minh finalize đã commit, object verified, đủ F02 và đúng delivery/channel
                Note over N,Q: Chỉ xét ACK cho delivery hiện tại khi được cấp quyền, ACK UNKNOWN không dùng lại tag
            else Không đủ bằng chứng hoặc mất channel
                N->>N: HOLD, không ACK tag cũ, không takeover
            end
        end
    end
    Note over N,D: Giữ terminal fence, không TTL, release, reuse hay xóa
```

## SD-13 · Gate timeout và mất response

```mermaid
sequenceDiagram
    participant O as Order Gate
    participant D as Payment hoặc Inventory
    D->>D: BEGIN local TX, lock obligation/Order
    D->>O: Gate(command, attempt, hash, generation)
    alt Gate timeout trước decision
        D->>D: ROLLBACK, không effect/journal success
    else Gate commit ACCEPTED nhưng response mất
        O->>O: TX Gate decision COMMIT
        D--xO: Mất response
        D->>D: ROLLBACK local TX
        Note over D: Không tái sử dụng quyền trong TX mới
    end
    D->>O: Query Gate/operation cùng identity
    D->>D: Lần mới lock lại và gọi Gate lại cùng command key
```

## SD-14 · Replay Create sau terminal

```mermaid
sequenceDiagram
    participant U as Principal sở hữu Order
    participant O as Order API
    participant D as Destination services
    U->>O: Replay Create cùng key/payload sau CONFIRMED/EXPIRED
    O->>O: TX kiểm principal + hash, đọc replay snapshot
    O-->>U: Snapshot tiếp nhận gốc
    U->>O: GET Order
    O-->>U: Trạng thái terminal hiện tại
    Note over O,D: Không tạo Saga/intent và không gọi đích
```

## SD-15 · Release timeout, đối soát và retry

```mermaid
sequenceDiagram
    participant O as Saga/Recovery
    participant I as Inventory
    O->>I: Release stable key
    I->>I: BEGIN TX + lock reservation + Gate
    I--xO: Timeout/mất response
    O->>I: Query Release cùng key
    alt RELEASED đã commit
        I-->>O: RELEASED journal
        O->>O: Đóng inventory obligation
    else UNKNOWN/IN_PROGRESS
        I-->>O: Chưa final
        O->>O: Lưu lịch D-06, không chốt terminal
    else Retryable no-effect
        I-->>O: FAILED retryable đã xác minh
        O->>I: Retry Release cùng key khi đến lịch D-06
    end
```

## 14. Contract chi tiết cho từng kịch bản

### SD-01 – Happy Path

- **Mục đích:** chứng minh lựa chọn Reserve → Capture → Commit → Confirm và terminal Outbox.
- **Tiền điều kiện:** session hợp lệ, consent và pricing snapshot tin cậy, tồn/số dư đủ, clock trước TTL.
- **Thành phần:** Client, Order API/Saga/Dispatcher, Inventory, Payment; Outbox Publisher sau bước cuối.
- **Các bước cần quan sát:** Create commit trước response; mỗi intent commit trước HTTP; destination gate trước effect; Confirm đọc clock sau khóa.
- **Kết quả:** Order CONFIRMED, Reservation COMMITTED, một debit, một OrderConfirmed Outbox; Saga không còn obligation.
- **Invariant:** không Confirm từ RESERVED hoặc Capture chưa final; retry giữ identity.
- **AC:** AC-01.1, AC-02.1, AC-03.1, AC-08.1, AC-10.1/10.2.

### SD-02 – Inventory không đủ hàng

- **Mục đích:** kết thúc an toàn mà không tạo payment effect.
- **Tiền điều kiện:** Create đã commit; Inventory authoritative xác định lượng khả dụng không đủ.
- **Thành phần:** Order/Saga, Inventory; Payment chỉ dùng để khẳng định không có call.
- **Các bước cần quan sát:** Reserve journal REJECTED; Order lưu evidence; failure branch claim; kiểm intent mở trước terminal.
- **Kết quả:** FAILED + OrderFailed đúng một lần, không Attempt/debit.
- **Invariant:** response timeout/404 không được thay REJECTED final.
- **AC:** AC-02.2, AC-08.1, AC-10.3.

### SD-03 – Capture FAILED và Attempt mới

- **Mục đích:** phân biệt retry transport với Attempt nghiệp vụ mới.
- **Tiền điều kiện:** ATT-1 final FAILED/no-effect/retryable, Reservation RESERVED, còn TTL, principal còn quyền.
- **Thành phần:** Client, Order/Saga, Payment, Inventory giữ reservation.
- **Các bước cần quan sát:** khóa obligation/current Attempt; hai request cạnh tranh; ATT-2 có identity riêng; Payment unique successful debit theo obligation.
- **Kết quả:** tối đa một ATT-2 được cấp; happy path có thể tiếp tục mà TTL không đổi.
- **Invariant:** ATT-1 không đổi FAILED; không có hai successful debit.
- **AC:** AC-04.1, AC-05.3, AC-10.2, AC-12.1.

### SD-04 – Capture UNKNOWN

- **Mục đích:** chứng minh mất response không mở quyền Attempt/bù trừ mới.
- **Tiền điều kiện:** ATT-1 có dispatch right; chưa có final snapshot.
- **Thành phần:** Client, Order/Saga/Recovery, Payment, Inventory.
- **Các bước cần quan sát:** lưu UNKNOWN/lịch; từ chối ATT-2; query cùng Attempt; thử claim TTL khi UNKNOWN.
- **Kết quả:** PENDING/RECONCILING và reservation được bảo vệ cho tới evidence/closure.
- **Invariant:** không Release, Cancel, Refund hay terminal từ UNKNOWN.
- **AC:** AC-05.1, AC-05.4, AC-06.1.

### SD-05 – Capture được xác minh sau TTL

- **Mục đích:** không Confirm sau hạn nhưng vẫn hoàn lại tiền và làm hàng an toàn.
- **Tiền điều kiện:** Capture intent cũ; query sau `expireAt` trả SUCCEEDED.
- **Thành phần:** Order/Saga, Payment, Inventory.
- **Các bước cần quan sát:** claim EXPIRY bằng DB clock; đóng/query Commit; chọn Release hoặc undo từ evidence; Refund đúng Capture.
- **Kết quả:** EXPIRED bất biến, Refund SUCCEEDED, Inventory RELEASED/no-effect, một OrderExpired.
- **Invariant:** không Confirm/Commit mới sau nhánh TTL; không chốt trước compensation.
- **AC:** AC-05.2, AC-06.2/06.3, AC-07.1.

### SD-06 – Reserve muộn sau Cancel guard

- **Mục đích:** chứng minh `404` được thay bằng closure có thể cạnh tranh tuyến tính.
- **Tiền điều kiện:** Reserve có thể đang bay; Order đã đóng forward branch hợp lệ.
- **Thành phần:** Order/Saga, Inventory; Payment dùng để bảo đảm Capture đã đóng.
- **Các bước cần quan sát:** Cancel tạo guard ngay cả khi chưa có reservation; Reserve muộn lấy cùng khóa; replay guard.
- **Kết quả:** hoặc Reserve thắng rồi được Release, hoặc guard thắng và Reserve bị từ chối; tồn cuối giống nhau.
- **Invariant:** không chốt chỉ dựa GET 404; không trả tồn hai lần.
- **AC:** AC-02.3, AC-06.2, AC-10.1.

### SD-07 – Crash sau Capture effect

- **Mục đích:** phục hồi từ destination journal thay vì gửi lại mù.
- **Tiền điều kiện:** dispatch right đã commit; Payment có thể đã debit; Order chưa lưu response.
- **Thành phần:** Dispatcher/Recovery, Order/Saga, Payment.
- **Các bước cần quan sát:** restart đọc intent; query ATT-1; xác minh amount/currency/hash; tiếp tục theo clock/branch hiện tại.
- **Kết quả:** một debit; evidence được lưu; không ATT mới do thiếu trace.
- **Invariant:** log/trace không phải source of truth.
- **AC:** AC-05.2, AC-09.1, AC-10.2.

### SD-08 – Lease mất và takeover

- **Mục đích:** chứng minh fencing không dựa riêng vào lease cục bộ.
- **Tiền điều kiện:** A có intent/dispatch state; lease hết; B tăng generation.
- **Thành phần:** Worker A/B, Order gate, Payment; Inventory áp dụng tương tự.
- **Các bước cần quan sát:** cả thứ tự gate-thắng và closure-thắng; stale A không được authority mới; response cũ vẫn có thể là evidence.
- **Kết quả:** debit hoặc tombstone duy nhất; B tiếp tục đúng branch.
- **Invariant:** takeover không phủ nhận request đã được gate chấp nhận trước đó.
- **AC:** AC-06.4, AC-09.2.

### SD-09 – Commit/TTL/Release race

- **Mục đích:** xử lý cửa sổ Commit thành công nhưng chưa Confirm.
- **Tiền điều kiện:** Capture SUCCEEDED, Commit dispatch, TTL có thể thắng Order lock.
- **Thành phần:** Order/Saga, Inventory, Payment Refund.
- **Các bước cần quan sát:** query Commit; Release thường bị từ chối khi COMMITTED; undo-commit có branch/generation/command riêng.
- **Kết quả:** nếu TTL thắng, Refund + undo trước EXPIRED; nếu Confirm thắng trước hạn, không compensation.
- **Invariant:** Commit và Release/undo serialize; không dùng Release để đảo COMMITTED.
- **AC:** AC-03.2, AC-06.2/06.3, AC-10.1.

### SD-10 – Refund FAILED cuối

- **Mục đích:** không che giấu nghĩa vụ tiền bằng retry identity mới hoặc terminal giả.
- **Tiền điều kiện:** successful Capture và Refund final FAILED.
- **Thành phần:** Order/Saga, Payment, Operator/Runbook.
- **Các bước cần quan sát:** lưu evidence/audit; cảnh báo; tra cứu đúng Capture/Refund; không mutation thủ công.
- **Kết quả:** obligation mở và trạng thái theo dõi phản ánh lỗi cho tới khi có quyết định được audit.
- **Invariant:** không key v2, không báo đã hoàn tiền.
- **AC:** AC-04.2, AC-07.4, AC-11.4.

### SD-11 – Late Capture sau EXPIRED

- **Mục đích:** xử lý sai lệch đến muộn mà không sửa terminal Order.
- **Tiền điều kiện:** Order EXPIRED; evidence mới chứng minh debit chưa refund.
- **Thành phần:** Order/Saga Recovery, Payment; Inventory không chạy lại.
- **Các bước cần quan sát:** dedupe evidence; mở đúng một LATE_REFUND obligation; replay Refund stable key.
- **Kết quả:** Order vẫn EXPIRED, Saga COMPLETED sau Refund, không terminal event mới.
- **Invariant:** không Reserve/Capture/Confirm lại.
- **AC:** AC-07.2/07.3, AC-10.3.

### SD-12 – Broker/Notification outage

- **Mục đích:** chứng minh delivery độc lập với terminal transaction.
- **Tiền điều kiện:** terminal Order + Outbox đã commit.
- **Thành phần:** Outbox Publisher, RabbitMQ, Notification Inbox/Task, quarantine, fence và kho object.
- **Các bước cần quan sát:** mất confirm, mandatory return, redelivery, crash trước/sau Inbox commit và duplicate khác hash.
- **Kết quả:** cùng eventId được publish lại; không nhân đôi Task logic; conflict quarantine; raw vượt L không tạo Inbox/Task; Order không đổi.
- **Invariant:** ACK theo đúng nhánh sau commit; với raw vượt L còn phải xác minh object và delivery/channel theo §14.4. Lỗi Notification không rollback terminal.
- **AC:** AC-08.1–08.3, AC-11.2.

## 15. Quy tắc chung và điều kiện hoàn thành

Tất cả diagram phải được test với duplicate, mất response và crash tại boundary có commit. Test log phải phân biệt “request sent”, “gate accepted”, “effect committed”, “evidence persisted” và “terminal committed”. Một scenario chưa đạt nếu chỉ chứng minh trạng thái cuối mà không chứng minh số effect, identity replay, Outbox/Inbox hoặc inventory/payment ledger liên quan.
