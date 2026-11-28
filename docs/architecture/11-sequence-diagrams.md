# 11. Sequence Diagrams

Các diagram là thiết kế. TX chỉ áp dụng trong service sở hữu dữ liệu. HTTP sau commit intent. Gate và closure theo [17](17-saga-persistence-and-recovery.md). Chỉ principal đã xác thực và đủ quyền được yêu cầu Attempt mới. Xem [Acceptance Criteria](12-acceptance-criteria.md).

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
    O->>I: Reserve cùng key
    I->>O: Gate đúng claim và DB clock
    I->>I: TX giữ hàng và journal
    I-->>O: RESERVED
    O->>O: TX lưu evidence và cấp ATT-1
    O->>P: Capture với key ATT-1
    P->>O: Gate quyền dispatch đúng Attempt khi giữ khóa Payment
    P->>P: TX lock nghĩa vụ, debit và snapshot
    P-->>O: SUCCEEDED
    O->>O: TX lưu evidence và cấp Commit intent
    O->>I: Commit cùng key
    I->>O: Gate quyền Commit
    I->>I: TX COMMITTED và journal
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
    B->>O: TX takeover, tăng generation và đóng quyền tiến
    B->>P: Closure cùng Attempt
    P->>P: TX khóa nghĩa vụ. tombstone hoặc trả kết quả nếu Capture thắng trước
    A->>P: Dispatch cũ đến muộn
    P->>O: Gate kiểm generation, lease, branch và clock
    O-->>P: Từ chối quyền mới
    P-->>B: Chứng cứ closure hoặc snapshot
    B->>O: TX lưu evidence. chốt chỉ khi mọi nghĩa vụ xong
```

## SD-09 · Commit cạnh tranh TTL và Release/Cancel

```mermaid
sequenceDiagram
    participant O as Order và Saga
    participant I as Inventory
    participant P as Payment
    O->>I: Commit qua gate, key ổn định
    I->>I: TX COMMITTED
    I--xO: Mất phản hồi Commit
    O->>O: TTL thắng, đóng Confirm
    O->>I: Đóng intent và query Commit
    I-->>O: COMMITTED đúng reservation
    O->>I: Release thông thường đến muộn
    I-->>O: Từ chối COMMITTED
    O->>I: Hoàn tác được cấp từ nhánh EXPIRING
    I->>I: TX cùng khóa, đảo đúng một lần và lưu guard
    O->>O: Chốt EXPIRED sau khi Refund cũng đã xác minh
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
    N->>N: TX Inbox và Task hoặc quarantine
    N-->>Q: ACK sau commit
    N->>N: Phục hồi Task sau crash. cùng hash không thêm Task
    Note over O,N: Lỗi gửi thông báo không đổi Order
```
