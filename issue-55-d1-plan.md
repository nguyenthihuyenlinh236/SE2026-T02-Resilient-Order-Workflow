# Plan D1 cho issue #55 — Payment Account, Obligation và Ledger

**Người thực hiện:** Lan Anh  
**Người review:** Linh  
**Trạng thái:** Linh đã đồng ý có điều kiện với plan D1. Phần bổ sung về legacy guard và test mapping đang chờ Linh chốt trước khi viết migration liên quan.

## Preflight

- Baseline đã kiểm tra: `origin/dev` tại `c30c02a148d1b8f5fcb8bc00c783d1b72a8462f1`. Merge commit của #41, #34 và #42 đều là ancestor của baseline. G0 tích hợp tại `dbe5506`. [Baseline](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/commit/c30c02a) · [CI của HEAD #76](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/actions/runs/47659467736/job/146113433575)
- Tại thời điểm preflight, #55 có READY cho D1 Partial Go, #53 đang blocked và WIP theo label là 0/2. Chưa thấy nhánh #55 hoặc PR mở chạm `payment-service`. Nhờ Linh xác nhận Lan Anh là người duy nhất đang sửa schema Payment và kiểm tra lại baseline, WIP trước lúc triển khai. [Phạm vi READY](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/55#issuecomment-7459041343)
- Payment hiện có V001 `captures` và repository legacy xử lý một Capture mỗi Order. Dữ liệu này có kết quả mock và định danh để replay, nhưng thiếu bằng chứng debit và mapping principal/account có thẩm quyền. [V001](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/c30c02a/payment-service/src/main/resources/db/migration/V001__create_captures.sql)

## Phạm vi và kiểm thử

| Yêu cầu | Thay đổi dự kiến | Bằng chứng cần thu |
|---|---|---|
| DB §14.2/14.6 và legacy replay | Thêm migration append-only sau V001 trong Payment. Giữ checksum, ID, key, hash, kết quả và timestamp của captures; giữ đường đọc/replay legacy. | PostgreSQL fresh và upgrade từ V001 có dữ liệu. So sánh snapshot và Flyway validate. |
| FR-05, BR-20 và AC-13.2 | Principal ánh xạ tới mock account từ nguồn tin cậy trong Payment. Một Obligation mỗi Order. GUARD_ONLY chỉ có identity đã xác thực; ACTIVE cần account, amount và currency. Successful pointer phải thuộc Attempt SUCCEEDED của cùng Obligation. | Kiểm account sai principal, amount/currency sai, tổ hợp trường GUARD_ONLY/ACTIVE sai và pointer trỏ Attempt khác Obligation. |
| FR-06, ADR-SYNC-16 và phần Payment của AC-10.2 | Attempt có ordinal, command, key và hash. Ledger append-only, unique operation key và partial unique index bảo vệ một DEBIT suốt vòng đời mỗi obligation. Khóa account → obligation → Attempt/Refund. Balance, ledger, result và journal cùng transaction. | Hai Attempt/key cạnh tranh chỉ tạo một debit. Balance không âm. FAILED/NO_DEBIT và replay không thêm debit. Lỗi ghi giữa các bước rollback toàn bộ. |
| FR-08 và phần schema của AC-13.4 | Chuẩn bị Refund, operation journal, closure journal và tombstone. CREDIT gắn đúng Refund và giữ nguyên debit cũ. Primitive Closure khóa obligation → Attempt. Tombstone scope theo obligation/operation/attempt/command và generation. | Kiểm unique credit, credit không mở lại quyền debit, và tombstone của Attempt cũ không chặn Attempt mới. |

Gate/auth/Closure handler thuộc #56. Capture/Refund production thuộc #30/#31. D1 bàn giao schema, repository/transaction primitives và bằng chứng PostgreSQL; các AC xuyên service được xác minh sau khi tích hợp Gate thật. Phối hợp ba issue dùng chung schema trước khi chốt column, key và interface.

## Bổ sung sau review ngày 07/12/2026

Linh đã chốt giữ V001 và fail closed đối với dữ liệu chưa đối soát. Baseline Linh nêu là `6a9ab8175393b8cebec2815a049d7c7ee795d932`. Trước khi sửa code hoặc migration, xác minh lại latest `origin/dev`, G0, WIP, branch/PR đang mở và quyền sửa schema Payment. [Review của Linh](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/55#issuecomment-7479266249)

### Thiết kế vật lý đề xuất

- Thêm bảng Payment-local `payment_legacy_capture_guards` bằng migration append-only. Dùng `order_id varchar(128)` làm PK và FK nội bộ tới `captures(order_id)`. Các trường còn lại gồm `recorded_at timestamptz` và `reason_code` để audit. Sự hiện diện của dòng guard nghĩa là Order vẫn bị chặn. D1 chỉ cấp thao tác tạo/tra guard, chưa có đường tự động giải phóng.
- Backfill guard cho mọi Order đang có trong `captures`, gồm cả `SUCCEEDED`, `UNKNOWN`, `FAILED` và `IN_PROGRESS`. Thêm trigger `AFTER INSERT` trên `captures` để ghi guard cùng transaction khi writer V001 còn hoạt động. Cài trigger và backfill trong cùng migration transaction, giữ khóa bảng chặn ghi trong lúc cài đặt để tránh bỏ sót Capture đến giữa hai bước. Rollback insert legacy cũng rollback guard.
- Canonical primitive kiểm guard trước khi hydrate Obligation hoặc ghi balance, ledger, result hay journal. Nếu có guard, dừng effect và giữ dữ liệu để đối soát. Đường debit giữ thứ tự khóa account → obligation → Attempt sau khi cutover đã chặn writer legacy. `GUARD_ONLY` vẫn dùng identity xác thực cho Closure theo DB §14.2. Không tạo account, Obligation, Attempt, ledger hoặc successful pointer giả từ dữ liệu V001.
- Giữ key/hash/result/timestamp V001 và công thức replay hiện hữu. `SUCCEEDED` hoặc mock transaction ID cũ không chứng minh đã debit. `FAILED` cũ không chứng minh `NO_DEBIT`. Chỉ xem xét backfill tài chính hoặc giải phóng guard khi có bằng chứng authoritative đúng Order/Capture/account/amount/currency và tác dụng debit, qua quy trình đối soát được duyệt riêng. [Database Design §14.6](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/c30c02a/docs/architecture/15-database-design.md#146-migration-plan-bổ-sung)

### Chuyển đổi writer khi rollout

Đề xuất **cutover một writer**, với hai mốc bàn giao rõ ràng. Trong D1, writer V001 vẫn có thể insert và trigger ghi guard cùng transaction. Canonical effect chưa được bật. Khi #30/#31/#56 sẵn sàng tích hợp, dừng nhận lệnh ghi legacy, drain transaction đang chạy, rồi dùng quyền DB hoặc cơ chế chặn ghi bền vững tương đương để cấm mọi instance cũ ghi `captures` trước khi bật canonical effect. Kiểm tra lại mọi dòng Capture đã có guard trước khi mở đường ghi mới.

Đường replay sau cutover cần đọc journal/capture cũ theo key và so hash trước khi quyết định, vì POST legacy hiện thử INSERT trước rồi mới đọc bản ghi cũ. Bàn giao thay đổi này cho #30, đồng thời giữ GET legacy và snapshot cũ. Nếu phải quay lại writer cũ sau khi canonical đã ghi effect, cần kế hoạch đối soát được duyệt trước khi cho ghi lại. Nhờ Linh chốt cơ chế chặn ghi vật lý và thứ tự cutover; test primitive của D1 không thay bằng chứng rollout runtime.

### Mapping test PostgreSQL cho legacy guard

| Kịch bản | Kết quả cần xác minh |
|---|---|
| Fresh và upgrade từ V001 có `SUCCEEDED`, `UNKNOWN`, `FAILED`, `IN_PROGRESS` | Flyway validate và checksum V001 giữ nguyên. Mỗi Order cũ có một guard. So sánh trước/sau ID, key, hash, trạng thái, kết quả và timestamp. Dữ liệu thiếu bằng chứng không tạo debit, credit, account hoặc canonical Attempt/pointer. |
| Replay V001 đúng và sai hash | Đúng key/hash trả kết quả đã lưu; cùng key khác hash trả conflict. Kiểm cả đường replay sau cutover theo handoff #30. |
| Legacy ghi sau migration, rollback và restart | Capture mới và guard cùng commit hoặc cùng rollback. Sau khi khởi động lại, kiểm guard vẫn chặn canonical debit đối với Order legacy và balance/journal/ledger giữ nguyên. |
| Writer cũ và canonical cạnh tranh tại cutover | Transaction legacy đang chạy phải được drain. Sau khi chặn ghi ở DB, writer cũ thử insert lại phải bị từ chối. Canonical phải chặn Order đã có guard. Order mới cùng lúc vẫn ghi được qua canonical primitive với fixture hợp lệ và giữ unique debit. |
| Legacy `FAILED` hoặc mock `SUCCEEDED` thiếu chứng cứ | Không cấp quyền debit mới từ `FAILED` và không cấp quyền Refund từ mock `SUCCEEDED`; ghi nhận để đối soát. |

### Tương thích định dạng ID

Theo quyết định F03, Payment canonical dùng UUID chữ thường cho `obligationId`, `attemptId`, `commandId` và `intentId`, giữ nguyên khi round-trip. `orderId`, `paymentId`, `refundId` và `ownerPrincipalId` vẫn theo định dạng Identifier áp dụng. Không chuyển ID/hash legacy sang UUID hay đổi preimage lịch sử. Phối hợp #30/#31/#56 về schema và test fixture theo cùng quy ước. [Quyết định F03](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/77#issuecomment-7478801856)

Sau khi plan được duyệt, tạo nhánh riêng từ `origin/dev` đã xác minh, chạy test Payment và `mvn -B clean verify`. PR vào `dev` dùng `Refs #55`, ghi SHA, lệnh kiểm thử, kết quả thực tế, dữ liệu legacy còn thiếu bằng chứng và phần tích hợp bàn giao cho #30/#31/#56.
