# #56 D2-A — Payment Capture historical proof

Refs #56

Baseline kiểm tra là `0c17f7b828cf345ac9c7fbc85934da6984e65054`. G0 qua #41/#34/#42 và các checkpoint #95/#100/#110 đã tích hợp. Payment hiện có Flyway V001–V007. Trước khi triển khai, xác minh lại `origin/dev`, số migration, sole writer và WIP tối đa hai việc. Phạm vi D2-A và schema bên dưới đang chờ duyệt.

## 1. V008 và nâng cấp dữ liệu

- API14 §13.4 B0 và DB15 §14.5.1 yêu cầu proof lịch sử bất biến. `operation_journal` đã giữ intent/command, key/hash, trạng thái cuối, thời điểm hoàn tất và snapshot. Snapshot có Attempt, payment ID, amount, currency, reason, debit evidence và retryable.
- Đề xuất V008 tạo projection append-only trong Payment DB với FK tới `operation_journal.journal_id`. Lưu binding, result B0, `evidenceId`, `resourceVersion`, `observedAt` và `evidenceHash`. Dùng cơ chế chặn UPDATE/DELETE/TRUNCATE hiện có của Payment. Giữ nguyên migration và journal cũ, không backfill metadata thiếu provenance.
- Entity của stream là `attemptId`. Ràng buộc unique cho intent/version, operation/attempt/version trong Payment DB và evidence ID toàn owner. Version đầu là 1, là số nguyên và tối đa 64 chữ số. Cấp version dưới lock Attempt, giữ original intent/command và từ chối binding xung đột.
- Test PostgreSQL fresh và upgrade V007 → V008. Xác nhận giữ nguyên key, hash, snapshot và timestamp của journal có dữ liệu, projection mới rỗng và ràng buộc append-only hoạt động.

## 2. Ghi proof trong transaction Capture

- Nối vào đường `CanonicalCaptureService.captureWithGate` sau Gate ACCEPTED và sau khi ghi operation journal, trong cùng transaction theo lock order write mode → account → obligation → Attempt. Lỗi ghi proof rollback số dư, ledger, Attempt, obligation và journal. Replay giữ snapshot cũ và không cấp version/evidence ID.
- Chỉ lưu kết quả cuối của Capture canonical mới. Lấy `{paymentId,debitEvidence,retryable}` từ journal bất biến. SUCCEEDED dùng POSTED và retryable=false. FAILED dùng NO_DEBIT và retryable đã lưu. Dùng payment ID cho resourceId, giữ amount dưới dạng chuỗi đúng scale và thời điểm UTC. Tính lại SHA-256 theo API14 §3.1.2 từ 15 trường preimage của envelope Evidence 16 trường, loại riêng evidenceHash.
- ADR-SYNC-02/04/16 và AC-10.2/13.3 → kiểm hai kết quả cuối, trọng số debit tối đa một lần qua hai Attempt, rollback khi ép lỗi projection, retry với Gate invocation mới và replay bất biến.

## 3. GET B0 và bàn giao

- Thêm GET `/internal/v1/journal-proofs/{intentId}/versions/{resourceVersion}?operation=CAPTURE&commandId={commandId}`. Mở rộng auth interceptor của Payment để xác thực Order trước lookup, kiểm correlation và bốn tham số exact, trả đúng 20 trường. Đường đọc có giới hạn chờ và chỉ đọc dữ liệu đã commit.
- AC-13.2 và API14 B0 → test 400 cho lookup sai, 401/403 cho auth/quyền, 404 khi thiếu exact proof, 503 khi journal không khả dụng. 404 không chứng minh NO_EFFECT. Kiểm proof Attempt trước giữ nguyên sau Attempt mới, rồi dùng fixture HTTPS với Order B1 thật để xác minh projection/hash từ Payment.
- Draft PR giữ Refs #56 và ghi base/head, seed, lệnh, PostgreSQL, HTTPS fixture và Maven CI. Tách commit V008/upgrade, ghi proof, GET/auth và fixture HTTPS.

HTTP Capture vẫn replay-only. Trusted Attempt authority, activation, evidence delivery, Refund, full Closure và HP1 thuộc checkpoint riêng.
