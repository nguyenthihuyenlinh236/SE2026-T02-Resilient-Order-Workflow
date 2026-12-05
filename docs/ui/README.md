# Issue #59 — User flow và wireframe

Tài liệu thiết kế UI cho người dùng lần đầu của Resilient Order Workflow, thuộc Issue [#59](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/59).

## Phạm vi

Issue #59 bàn giao user flow, wireframe, ánh xạ trạng thái/API và truy vết yêu cầu cho Issue #60 và Issue #61. Mục tiêu là giúp khách biết đơn đang ở bước nào, hiểu khi kết quả thanh toán còn chưa rõ, và chỉ gửi yêu cầu thử lại khi backend cho phép.

Đây là thiết kế, không phải xác nhận rằng màn hình hoặc endpoint đã chạy trong môi trường thực. Baseline thiết kế là `origin/dev` tại `af138942805dfe8a095f91f380d46a1ed3adfd41`. `frontend/README.md` trên baseline mô tả frontend là placeholder; không có ứng dụng hay build step frontend. Contract trong tài liệu kiến trúc là nguồn cho API dự kiến; trạng thái triển khai và runtime cần được xác minh riêng.

## Tài liệu

- [User flow](user-flow.md) — happy path và các nhánh lỗi, chờ, retry, expiry, session.
- [Wireframes](wireframes.md) — màn hình và trạng thái cần bàn giao.
- [Ánh xạ trạng thái UI](ui-state-mapping.md) — Order, Reservation và Payment Attempt riêng biệt.
- [Ánh xạ màn hình/API](api-screen-mapping.md) — endpoint đã duyệt, trường contract, lỗi và phần cần xác nhận.
- [Truy vết acceptance](acceptance-traceability.md) — FR/BR/ADR/AC tới yêu cầu UI và evidence dự kiến.

## Giới hạn và dependency

- Theo `AGENTS.md` §6, dependency Issue #59 với Issue #26, Issue #45 và các contract Inventory/Payment là loại soft (`S`): thiết kế được phép dựa trên contract đã duyệt mà không chờ các issue nguồn đóng. Issue #59 không khẳng định các issue đó đã hoàn tất.
- API/state mapping cần chủ sở hữu Issue #26, Issue #45 và đại diện Inventory/Payment rà soát. Review trạng thái cần BA/Order owner; đây là điều kiện bàn giao/đóng issue chưa được chứng minh bằng tài liệu này.
- Không thiết kế endpoint mới cho catalog, notification, trạng thái operator hay consent. Catalog chỉ dùng endpoint Order Service đã có trong API Contract §13.1. Không có public notification contract trong phạm vi đã đọc.
- Không thay đổi BA, Architecture, API, database, RabbitMQ hay ownership. UI wording là cách trình bày trạng thái có thẩm quyền, không tạo thêm trạng thái nghiệp vụ.

## Quy ước bằng chứng

Các tài liệu này chứng minh **đã thiết kế**. API Contract chứng minh **đã được đặc tả**. Chúng không chứng minh endpoint **đã được triển khai**, hoạt động trong runtime, hay **đã được kiểm thử**. Các mức đó chỉ được ghi nhận khi có code, kết quả chạy và review tương ứng.
