# Truy vết yêu cầu và acceptance Issue #59

Mapping này cho biết yêu cầu thiết kế và bằng chứng cần có khi review/triển khai. Đề xuất test/evidence chưa phải test đã chạy. Acceptance Criteria gốc vẫn nằm trong [`docs/architecture/12-acceptance-criteria.md`](../architecture/12-acceptance-criteria.md).

| FR / BR / ADR / AC | UI screen / field / action | Contract hoặc state guard | Vị trí tài liệu Issue #59 | Evidence đề xuất / trạng thái |
|---|---|---|---|---|
| FR-01, FR-02; NFR-12 | Catalog, Cart, Checkout validation | Create kiểm SKU/quantity và pricing snapshot authoritative; UI không gửi amount | [Wireframes §2–4](wireframes.md#2-catalog), [API mapping](api-screen-mapping.md) | Review field mapping + negative input cases; **đã thiết kế**, chưa kiểm thử |
| FR-03, FR-04; BR-02; AC-02.2 | Catalog availability, Order detail | Reservation result chỉ từ Order API; insufficient stock không suy từ catalog read | [User flow](user-flow.md#không-đủ-hàng), [State mapping](ui-state-mapping.md#reservation-tồn-kho) | Review reason wording và insufficient stock fixture; **đã thiết kế**, backend result/runtime chưa được xác minh ở Issue #59 |
| FR-05, FR-06; BR-20; D-03, D-11, D-12; AC-04.1 | Payment Waiting, Retry | Một Obligation nhiều Attempt tuần tự; technical retry cùng key; new business Attempt key mới | [User flow](user-flow.md#payment-lỗi-có-thể-thử-lại), [Wireframes](wireframes.md) | Contract review + duplicate/double-click UI test đề xuất; **đã thiết kế** |
| FR-11; BR-07; D-03, D-04; AC-05.1/05.3 | Waiting/Unknown | UNKNOWN/IN_PROGRESS chặn Attempt mới; timeout không đồng nghĩa thất bại | [User flow](user-flow.md#payment-unknown-hoặc-in_progress), [State mapping](ui-state-mapping.md#payment-attempt-state) | Test mất response/5xx giữ wording và key; **chưa chạy** |
| FR-09, FR-15; BR-13; D-01, D-05, D-06; AC-03.2/06.1/06.3 | Order Detail, Expiring, Expired | Backend DB clock phân xử; UNKNOWN chặn claim; EXPIRING không terminal; chỉ EXPIRED sau obligations | [User flow](user-flow.md#hết-hạn-compensation-và-lỗi-cuối), [State mapping](ui-state-mapping.md#terminal-và-non-terminal) | Review wording against state machine; boundary tests thuộc backend AC, **Issue #59 chỉ thiết kế** |
| FR-16; BR-19; AC-12.1 | Login/session, pending Create/Attempt, Order Detail | CSRF bootstrap → rotate → refresh; principal từ `/auth/me`; owner trước GET/replay; pending giữ cùng principal/key/payload | [User flow – session](user-flow.md#session-hết-hạn-và-logout), [State mapping – pending request](ui-state-mapping.md#session-và-pending-request), [Wireframes §1, 4, 6, 8, 10](wireframes.md#10-session-expired), [API mapping](api-screen-mapping.md) | Đã thể hiện CSRF lifecycle, A/B isolation, cùng-key recovery và GET authorization ở mức thiết kế; **chưa có evidence runtime UI/auth** |
| BR-09; D-10; AC-08.3 | Order result / notification region | Notification không quyết định Order status; không notification endpoint nếu thiếu read contract | [User flow](user-flow.md#notification), [API mapping](api-screen-mapping.md#contract-và-trạng-thái-triển-khai) | Review boundary với Issue #64 và Issue #65; không có notification implementation trong Issue #59 |
| D-07; AC-01.1 | Order Accepted | Create 202 = durable acceptance snapshot, không phải CONFIRMED | [Wireframes §4–5](wireframes.md#5-order-accepted), [API mapping](api-screen-mapping.md) | UI test wording “đã tiếp nhận”; **đã thiết kế**, không phải runtime proof |
| NFR-12; AC-12.1 | Tất cả màn hình | Ngôn ngữ ngắn, rõ, không expose nội bộ; kết quả chưa rõ nói rõ chưa xác định | [Wireframes](wireframes.md), [State mapping](ui-state-mapping.md) | Usability walkthrough với người mới và review owner đề xuất; **chưa thực hiện** |

## AC-12.1 nguyên văn

Trích nguyên văn từ baseline `origin/dev` tại `docs/architecture/12-acceptance-criteria.md`:

> ### AC-12.1 – Quyền thanh toán
>
> - **Given** Có khách đúng owner, sai owner và session hết hạn.
> - **When** Yêu cầu lần mới, replay hoặc recovery.
> - **Then** Từ chối lần mới thiếu quyền; recovery dùng quyền đã cấp khi guard còn hợp lệ.
> - **Invariant** ID tự khai không xác lập danh tính; không tin giá/số dư từ client.
> - **Bằng chứng** Auth audit, snapshots và số Attempt.

UI evidence nối tới AC này: wrong owner không render Order data (403); expired session đi qua login rồi GET/authorize lại; replay/Retry không tạo quyền mới từ ID do client khai; amount không xuất phát từ client. Auth audit, snapshots và số Attempt là bằng chứng backend, không thể được chứng minh bằng wireframe.

## Trạng thái evidence

| Mức | Bằng chứng hiện có trong Issue #59 |
|---|---|
| **Đã thiết kế** | Sáu file Markdown trong `docs/ui/`, bảng mapping và Mermaid user flow trên branch Issue #59 |
| **Đã có API contract** | Các endpoint/fields nêu trong API Contract mục 3.4.1, 4.1–4.2, 13.1–13.2; cần owner xác nhận áp dụng cho slice |
| **Đã có implementation** | Chưa được Issue #59 kiểm tra endpoint theo code/runtime. Frontend baseline là placeholder, không có app |
| **Đã kiểm thử** | Issue #59 chưa chạy automated test, renderer Mermaid hay runtime test. Review/link consistency sẽ được chạy riêng và báo đúng kết quả |

## Review cần hoàn tất

- Issue #26 và Issue #45: response schema, `canRetryPayment`, `retryReason`, consent reference, 202/replay semantics, owner-first authorization và polling behavior.
- Inventory/Payment owners: reasonCode và cách diễn đạt Reservation/Payment failure, UNKNOWN, IN_PROGRESS, retryability.
- BA/Order owner: wording cho EXPIRING/COMPENSATING/COMPENSATION_FAILED/terminal và xác nhận không đổi nghiệp vụ BA.
- Issue #60 và Issue #61: khả năng implement từ wireframe, loading/error/empty behavior và giữ cùng key cho transport retry.

Issue #59 chưa có bằng chứng các review này đã hoàn tất; issue chưa thể được coi là đạt DoD chỉ từ tài liệu được soạn.
