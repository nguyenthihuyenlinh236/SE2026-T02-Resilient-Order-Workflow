# Phase 2 – Báo cáo bảo toàn nội dung

Nguồn đối chiếu: BASE `f82b472ace3167f59a0f54506eda211214e7b21e`; quyết định Phase 2 tại `8cf29cde0112acdd4f0cd40189742d27ffbe6586`; BA đã merge tại `869ef9755ccdb1282822c9922c264ab4d01edeb1`. Báo cáo này theo dõi section nghiệp vụ/kỹ thuật của BASE, không dùng số dòng làm tiêu chí chất lượng.

| File | Section cũ | Vị trí mới | Giữ/Sửa/Bổ sung/Hợp nhất/Loại bỏ | Lý do |
|---|---|---|---|---|
| 09 | 1, 1.1, 1.2 – Mục đích, thời gian, xử lý | 1, 1.1, 1.2 | Sửa + bổ sung | Giữ quy ước; chốt DB clock sau khóa, UNKNOWN và ownership |
| 09 | 2 – Tổng quan trạng thái | 2 | Giữ + sửa | Khôi phục sơ đồ; tách Order terminal và Saga obligation |
| 09 | 3.1–3.3 – Order definitions/diagram/transitions | 3.1, 3.2 và bảng Order | Giữ + sửa | Giữ đầy đủ trạng thái; thêm Attempt, Commit-before-Confirm và branch guard |
| 09 | 3.4 T-01/T-04/T-08 – điều kiện/pseudo-SQL | 3.2, 10 và 17 §Phân xử | Sửa + hợp nhất | Pseudocode dùng lock order, clock mới, durable evidence/closure |
| 09 | 3.5 – Payment trước hạn xác minh sau hạn | 9, 10 `tryExpire`, SD-05 | Giữ + sửa | Không Confirm sau TTL; Refund và tồn kho an toàn trước EXPIRED |
| 09 | 4.1–4.3 – Saga definitions/diagram/table | 4.1 và bảng Saga | Giữ + sửa | Giữ lifecycle; branch lưu riêng, thêm late-refund/reconciliation-required |
| 09 | 4.4–4.5 – lỗi tạm thời/UNKNOWN/lịch | Attempt/Refund, 8, 11 | Giữ + bổ sung | UNKNOWN không FAILED; lịch bền vững, cạn lịch không chốt |
| 09 | 4.6 – Refund muộn | Saga S-11, 8, SM-20 | Giữ + sửa | Chỉ mở Saga obligation; Order terminal bất biến |
| 09 | 5.1–5.5 – Capture/Refund state machine | Attempt và Refund §5.1/5.2 + bảng | Giữ + bổ sung | Thêm multiple Attempt, unique debit và Refund identity riêng |
| 09 | 6.1–6.2 – Reservation | Reservation §6.1 + bảng | Giữ + bổ sung | Thêm COMMITTED, undo-commit và cùng khóa với Release/Cancel |
| 09 | 7.1–7.2 – Outbox/Notification | Command execution/Outbox, invariants, SD-12 | Hợp nhất + bổ sung | Inbox/Task commit-before-ACK và quarantine payload conflict |
| 09 | 8 – Order/Saga mapping | §2, Order/Saga definitions, invariant 8 | Hợp nhất | Mapping được thể hiện tại lifecycle và nghĩa vụ mở |
| 09 | 9 – Forbidden transitions | 8.2 | Giữ + bổ sung | Thêm cấm timeout→FAILED, Release COMMITTED, Refund key v2 |
| 09 | 10, 10.1, 10.2 – invariants/idempotency/orphan | 8.1, Command execution, Race matrix | Giữ + sửa | Orphan được thay bằng obligation/closure có evidence rõ hơn |
| 09 | 11, 11.1 – thời gian/cấu hình/ghi chú DB | 1, 3.2, 9, 10 và tài liệu 17 | Giữ + sửa | Clock/lock/transaction boundary trở thành quy tắc bắt buộc |
| 09 | 12 – state-machine tests | 11 | Giữ + bổ sung | 20 ca gồm race, stale worker, multiple Attempt, late Capture |
| 09 | 13 – traceability | Truy vết các ca SM + 12 | Giữ + bổ sung | Map SM↔AC↔BA/ADR |
| 09 | 14–15 – handoff/Issue #22 clarification | 12 và 17 I22-01..08 | Hợp nhất + sửa | Tách rõ dependency Phase 3 API, Phase 4 DB; không bỏ invariant |
| 10 | 1–2 – mục đích/nguyên tắc | 1 | Giữ + bổ sung | Khôi phục orchestration/idempotency/evidence principles |
| 10 | 3 – thành phần | 2 | Giữ + bổ sung | Thêm Dispatcher, Recovery, Outbox, Notification và giới hạn trách nhiệm |
| 10 | 4 – workflow tổng quát | 3 + sơ đồ | Giữ + sửa | Tích hợp lựa chọn A và multiple Attempt |
| 10 | 5 – success flow | 4 | Giữ + bổ sung | Từng bước nêu durable state, command/evidence, kết quả |
| 10 | 6.1–6.5 – failure/timeout/expiry/retry | 5.1–5.5 | Giữ + sửa | Timeout đi reconciliation/closure; Commit có undo riêng |
| 10 | 7 – compensation table | 6 | Giữ + bổ sung | Matrix theo evidence, hành động cấm và closure condition |
| 10 | 8 – idempotency key | 7 | Giữ + bổ sung | Scope Create/Inventory/Attempt/Refund/Event/Consumer |
| 10 | 9 – retry/reconciliation | 8 + operation table | Giữ + sửa | Lịch theo operation; cạn lịch không biến thành failure |
| 10 | 10 – Outbox/notification | 9 + SD-12 | Giữ + bổ sung | Confirm/return, Inbox/Task và ACK boundary |
| 10 | 11 – recovery | 5.5, 8 và tài liệu 17 | Giữ + bổ sung | Takeover/fencing/closure và pseudocode |
| 10 | 12 – sequence diagrams | Tài liệu 11 | Hợp nhất | Tránh hai bản diagram lệch nhau; dẫn chiếu canonical 12 scenario |
| 10 | 13 – phối hợp Người 2/3 | 9 dependency + 13 handoff | Sửa | Chuyển thành dependency Phase 3 API/Phase 4 DB rõ trách nhiệm |
| 10 | 14–16 – acceptance/related/handoff | 13 | Giữ + bổ sung | Nêu evidence và liên kết 11/12 |
| 10 | 17 – Issue #22 progress | Tài liệu 17 I22-01..08 | Hợp nhất | Một nguồn canonical cho persistence/recovery decisions |
| 11 | 1–2 – mục đích/thành phần | 1 + contract mỗi SD | Giữ + bổ sung | Quy ước evidence/TX và participant cụ thể |
| 11 | 3 – Happy path | SD-01 + contract | Giữ + sửa | Thêm Commit-before-Confirm, gate và durable intent |
| 11 | 4 – hết hàng | SD-02 + contract | Giữ + bổ sung | Chứng minh không cấp Attempt/debit |
| 11 | 5 – Payment failed | SD-03 + contract | Sửa + bổ sung | Cho Attempt mới có authorization/one-debit guard |
| 11 | 6 – Payment timeout | SD-04, SD-05 + contracts | Giữ + bổ sung | Tách UNKNOWN và xác minh sau TTL |
| 11 | 7 – TTL | SD-05, SD-09 + contracts | Giữ + sửa | Commit closure/undo và Refund trước EXPIRED |
| 11 | 8 – Release failure/unknown | SD-06, SD-09, SD-10 | Sửa + bổ sung | Cover Cancel guard, Commit race và compensation final failure |
| 11 | 9 – crash/recovery | SD-07, SD-08 + contracts | Giữ + bổ sung | Tách crash-after-effect và lease takeover |
| 11 | 10 – duplicate/idempotency | SD-03, SD-07, SD-12 + §15 | Hợp nhất + bổ sung | Replay theo operation; consumer duplicate/conflict |
| 11 | 11.1–11.6 – common rules | §1, §14, §15 | Giữ + sửa | Mỗi scenario gắn guard, expected result, invariant, AC |
| 11 | 12–13 – requirements/completion | Contract `AC` + §15 | Giữ + bổ sung | Test phải chứng minh effect count/evidence, không chỉ state cuối |
| 12 | 1–2 – mục đích/quy ước | 1, 1.1, 1.2 | Giữ + bổ sung | Definition of Done, fixtures và matrix biến thể chung |
| 12 | AC-01.1–01.4 – Create | AC cùng ID | Giữ + sửa | Principal scope, async accepted snapshot, rollback/conflicting replay |
| 12 | AC-02.1–02.3 – Inventory | AC cùng ID | Giữ + bổ sung | 404 không proof; Cancel guard cạnh tranh Reserve |
| 12 | AC-03.1–03.2 – Payment success | AC cùng ID | Sửa + bổ sung | Capture→Commit→Confirm và clock-after-lock race |
| 12 | AC-04.1–04.2 – Payment/compensation failure | AC cùng ID | Sửa + bổ sung | Multiple Attempt, same-key retry và durable final failure |
| 12 | AC-05.1–05.4 – timeout/UNKNOWN | AC cùng ID | Giữ + bổ sung | Query correct operation, no retry-threshold terminal |
| 12 | AC-06.1–06.4 – expiry | AC cùng ID | Giữ + sửa | UNKNOWN vs IN_PROGRESS claim, evidence/undo, takeover |
| 12 | AC-07.1–07.3 – Refund | AC cùng ID + AC-07.4 | Giữ + bổ sung | Full refund, separate query, late refund và final FAILED |
| 12 | AC-08.1–08.3 – Outbox/notification | AC cùng ID | Giữ + bổ sung | Broker return, Inbox/Task/quarantine |
| 12 | AC-09.1–09.2 – recovery | AC cùng ID | Giữ + bổ sung | Crash matrix và stale dispatch/closure interleavings |
| 12 | AC-10.1–10.3 – concurrency | AC cùng ID | Giữ + bổ sung | Commit race, unique debit per obligation, terminal immutability |
| 12 | AC-11.1–11.4 – config/testing/audit | AC cùng ID | Giữ + sửa | Persisted schedule, fault injection, retention, Runbook audit |
| 12 | 14–15 – traceability/completion | Truy vết BA + §1 DoD | Giữ + bổ sung | ADR-SYNC↔BA↔AC và required evidence |
| 17 | 1 – scope/basis | 1 | Giữ + bổ sung | Mô hình dữ liệu logic và constraints |
| 17 | 2 – decision flow | Intent state table + Durable Intent/Gate/Closure | Sửa + bổ sung | Tách bốn khái niệm quyền/effect/closure |
| 17 | 3 – durable data | 1 + Quyền/intent | Giữ + bổ sung | Field groups, Attempt/Evidence/Schedule/Audit |
| 17 | 4 – transaction boundary | Ranh giới + chi tiết | Giữ + bổ sung | Boundary cho Create/Attempt/Terminal/owner DB/consumer |
| 17 | 5 – claim/lease/race | Phân xử, destination fencing, §7 | Giữ + bổ sung | Token/generation/gate và race matrix |
| 17 | 6 – recovery sequence | Dispatcher §4, Recovery §5, crash matrix | Giữ + bổ sung | Pseudocode và rule query-before-retry |
| 17 | 7 – reconciliation/open decisions | Retry §6 + I22-01..08 | Giữ + sửa | Chốt phần Phase 2; ghi dependency API/DB còn mở |
| 17 | 8 – verification/handoff | Evidence §8, dependency §9, verification §12 | Giữ + bổ sung | Evidence bundle, fault injection và bàn giao Phase 3/4 |

## Corrective review – đối chiếu đầy đủ 10 finding

| Finding | Đoạn sai tại HEAD `6f6fc67` | Nội dung đã sửa | File/dòng mới | Commit | Bằng chứng |
|---|---|---|---|---|---|
| P2-F01 – Gate và Transaction Boundary | 17:65 nói giữ lock qua Gate nhưng 17:184–202 đặt mọi HTTP ngoài tx | Chốt destination local tx/lock → Order Gate tx ngắn → effect/journal commit; ngoại lệ I/O, timeout/rollback/pool/lock, no token reuse | 17:63–69, 196–216; 10:68; SD-01/13 | `68ddd31` | AC-13.3 |
| P2-F02 – Closure, Takeover và Generation | Closure/tombstone chưa scope đủ; takeover bị diễn giải như đóng quyền tiến | Scope obligation+operation+attempt+command; duplicate/lost response/old closure; no-effect ≠ FAILED retryable; takeover còn/hết hạn, UNKNOWN/IN_PROGRESS, stable key | 17:71–77, 128–165; SD-08 | `68ddd31` | AC-09.3, AC-13.4 |
| P2-F03 – State Machine | S-13 đưa Refund final FAILED vào RECONCILIATION_REQUIRED | S-13→COMPENSATION_FAILED với reason/manual flag; thêm S-14..16 và Order↔Saga mapping | 09:108–111, 178–189 | `28cbbf1` | AC-07.4, AC-09.4 |
| P2-F04 – Recovery Worker | `recover()` luôn tăng generation/đổi token | Tách initial claim, expired takeover, continue và renewal; 0 row phải dừng; stale evidence intake độc lập | 17:128–165 | `68ddd31` | AC-09.3/09.4, AC-11.6 |
| P2-F05 – Sequence Diagrams | Mermaid chưa thể hiện local tx/lock/Gate và thiếu các interleaving | Sửa trực tiếp SD-01/08/09/12; thêm SD-13 Gate timeout, SD-14 Create replay, SD-15 Release recovery | 11:8–37, 147–194, 232–326 | `28cbbf1` | AC-08.4, AC-13.3–13.5 |
| P2-F06 – Acceptance Criteria | Chỉ thêm DoD/fixture, thiếu ngưỡng BA và subcase | Khôi phục 1.000 race, replay ≥10, recovery ≤30s/takeover ≤45s, TTL/scan/lease, D-03/04/06; thêm Gate/closure/manual/log/orphan/COMMITTED | 12:106–112, 250–258, 274–288, 330–412 | `28cbbf1` | AC-03.2, 08.4, 09.3/09.4, 11.5/11.6, 13.1–13.5 |
| P2-F07 – Traceability | Báo cáo section không map từng legacy ID | Lập migration mapping từng INV-01..10, SW-01..14, SM-01..26, P/R/V/O/N và AC/lý do | `phase2-legacy-id-traceability.md`:1–104 | `28cbbf1` | Đối chiếu BASE và bảng SM→AC 09:302–311 |
| NEW-01 – SM identity | SM-03/06/10/17/19 bị tái sử dụng khác nghĩa; thiếu SM-21..26 | Khôi phục nghĩa cốt lõi SM-01..26; kịch bản mới dùng SM-27..32 | 09:260–295 | `28cbbf1` | Legacy mapping §State-machine cases |
| NEW-02 – Requirement ID không tồn tại | 09:270 dùng BA-ORD/BA-NOT không có trong BA | Thay bằng FR/BR/EC/UC/D/NFR/ADR-SYNC thật; rà không còn BA-ORD/BA-NOT | 09:298–300 | `28cbbf1` | `rg` requirement IDs + BA HEAD |
| NEW-03 – Workflow recovery | Flow reconciliation luôn quay về Reserve | Rẽ theo Reserve/Capture/Commit/Refund/Release evidence; đọc lại branch/TTL/claim/guard | 10:29–66 | `68ddd31` | Mermaid flow + AC-09.1/09.3 |

Không finding nào được tự đánh dấu approved. Bảng ghi vị trí và bằng chứng để independent reviewer re-review.
