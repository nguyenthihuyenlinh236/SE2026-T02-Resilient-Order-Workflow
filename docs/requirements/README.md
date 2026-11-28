# APP-08 – Resilient Order Workflow

Đọc mục tiêu và phạm vi trước khi dùng tài liệu này để dẫn xuất thiết kế hoặc nghiệm thu. BR là nguồn quy tắc nghiệp vụ; D và decision register ghi quyết định đã chốt, thông số demo và câu hỏi còn mở.

| Tài liệu | Vai trò |
|---|---|
| [01 – Business Requirements](01-business-requirements.md) | Mục tiêu, phạm vi, tác nhân và luồng nghiệp vụ |
| [03 – Business Rules](03-business-rules.md) | Bất biến của đơn, tồn kho, thanh toán và thông báo |
| [06 – Design Decisions](06-design-decisions.md) | Quyết định D, ánh xạ 19 ADR-SYNC, decision register và ba bảng quyết định |
| [02 – Functional Requirements](02-functional-requirements.md) | Hành vi có thể kiểm thử theo FR |
| [04 – Failure Scenarios](04-failure-scenarios.md) | Kịch bản lỗi và hai luồng kiểm thử tổng hợp |
| [05 – General Use Cases](05-use-cases.md) | Danh mục UC-01 đến UC-11 |
| [08 – Detailed Use Cases](08-detailed-use-cases.md) | Đặc tả và ma trận truy vết FR, BR, EC, D |
| [07 – Non-Functional Requirements](07-non-functional-requirements.md) | Bằng chứng kiểm chứng, mục tiêu demo và thông số cần thống nhất |

Giữ ổn định các ID. Khi sửa một quy tắc, rà soát FR, EC, UC, NFR liên quan và đánh dấu ảnh hưởng lên kiến trúc hoặc AC. Các tài liệu kiến trúc hiện hành cần được đối chiếu lại trong các phase sau.

Dùng [DT-PAYMENT](06-design-decisions.md#dt-payment), [DT-INVENTORY](06-design-decisions.md#dt-inventory) và [DT-RECOVERY](06-design-decisions.md#dt-recovery) để chọn tổ hợp điều kiện kiểm thử. D-13 giữ hai phương án Confirm/Commit cho Phase 2. Các bước API, lưu trữ và vận hành sẽ được dẫn xuất từ hành vi đã chốt trong BA.
