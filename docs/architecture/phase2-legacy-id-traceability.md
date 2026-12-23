# Phase 2 – Traceability mã Architecture từ BASE

BASE: `f82b472ace3167f59a0f54506eda211214e7b21e`. “Ý nghĩa mới” giữ ngữ nghĩa cốt lõi và cập nhật theo BA/ADR-SYNC; không tái sử dụng ID cho kịch bản khác.

## Invariant và workflow

| Mã | Ý nghĩa cũ | Ý nghĩa mới | Vị trí thay thế | AC | Lý do |
|---|---|---|---|---|---|
| INV-01 | Không vừa CONFIRMED vừa EXPIRED | Một terminal branch/Order | 09 §8.1, §9 | AC-03.2, AC-10.3 | Giữ, bổ sung DB clock/lock |
| INV-02 | Confirm cần Reservation + Capture final | Confirm cần Capture SUCCEEDED + Commit COMMITTED matching | 09 §8.1; 10 §4 | AC-03.1, AC-13.2 | Sửa theo ADR-SYNC-17 |
| INV-03 | Không bù trừ/chốt khi UNKNOWN | UNKNOWN chặn Attempt/compensation/terminal | 09 §8.1–8.2 | AC-05.1, AC-06.1 | Giữ |
| INV-04 | expireAt không gia hạn | TTL bất biến qua retry/recovery | 09 §1; 17 §Phân xử | AC-11.1 | Giữ |
| INV-05 | Terminal Order bất biến | Late Refund chỉ mở Saga obligation | 09 §8.1–8.2 | AC-07.3, AC-10.3 | Giữ + làm rõ |
| INV-06 | Nhánh cạnh tranh conditional update | Lock + DB clock + affected rows | 09 §9; 17 §Recovery | AC-03.2, AC-09.3 | Bổ sung lease/token |
| INV-07 | Retry cùng key, consumer dedupe | Stable identity + payload hash + Inbox unique | 09 §8.1; 10 §7 | AC-11.5 | Giữ + mở rộng |
| INV-08 | Capture và Refund độc lập | Hai operation/journal/query riêng | 09 §5.2 | AC-07.1/07.2 | Giữ |
| INV-09 | Terminal sau compensation final | Closure checklist không còn obligation | 17 §8 | AC-06.3, AC-13.1 | Giữ + evidence |
| INV-10 | Order + event cùng transaction | Terminal + stable Outbox event nguyên tử | 09 §8.1; 10 §9 | AC-08.1 | Giữ |
| SW-01 | Reserve/Capture success | Reserve→Capture→Commit→Confirm | 10 §4; SD-01 | AC-03.1 | Sửa theo Commit decision |
| SW-02 | Reserve rejected | Failure branch, không Capture | 10 §5.1; SD-02 | AC-02.2 | Giữ |
| SW-03 | Capture FAILED sau Reserve | Release an toàn hoặc Attempt mới khi đủ guard | 10 §5.2; SD-03 | AC-04.1 | Bổ sung ADR-SYNC-13 |
| SW-04 | Capture timeout | Reconcile/closure, không kết luận | 10 §5.3; SD-04 | AC-05.1 | Giữ |
| SW-05 | Release vượt retry | COMPENSATION_FAILED/retry D-03/D-06 | 10 §8; SD-15 | AC-04.2 | Giữ |
| SW-06 | Payment UNKNOWN cạn lịch | RECONCILIATION_REQUIRED/manual | 10 §8 | AC-05.4, AC-09.4 | Giữ |
| SW-07 | TTL có Reservation | Release/undo final trước EXPIRED | 10 §6; SD-09 | AC-06.2/06.3 | Bổ sung COMMITTED |
| SW-08 | TTL, Capture chưa rõ | UNKNOWN chặn claim; IN_PROGRESS cho claim nhưng chưa bù trừ | 10 §5.3; 17 §Closure | AC-06.1 | Sửa theo D-06 |
| SW-09 | Refund chưa rõ | Query Refund identity riêng | 10 operation table | AC-07.2 | Giữ |
| SW-10 | Publisher replay | Same eventId + Inbox/Task dedupe | SD-12 | AC-08.2/08.3 | Giữ |
| SW-11 | Worker chết sau lease | Takeover conditional, continue state/evidence | 17 §5; SD-08 | AC-09.3 | Bổ sung four operations |
| SW-12 | Capture replay ≥10 | Một debit/obligation | 10 §7 | AC-11.5 | Giữ + unique debit |
| SW-13 | Hai branch cạnh tranh | Một branch thắng guard | 09 §9 | AC-03.2 | Giữ |
| SW-14 | Restart | Phục hồi ≤30s từ restart nếu không bị lease chặn. Khi crash giữ claim, ≤30s từ max(restart, persisted lease expiry) và mục tiêu demo takeover ≤45s từ restart | 17 §5–6 | AC-11.6 | NFR-04 §7 · CR-AC11.6 |

## Payment, Refund, Inventory, Outbox và Notification

| Mã | Ý nghĩa cũ | Ý nghĩa mới | Vị trí thay thế | AC | Lý do |
|---|---|---|---|---|---|
| P-01 | Capture NOT_STARTED→IN_PROGRESS | Dispatch Capture Attempt qua Gate, stable key | 09 Attempt table; SD-01 | AC-04.1, AC-13.3 | Bổ sung Gate/Attempt |
| P-02 | Capture IN_PROGRESS→SUCCEEDED | Final matching debit/evidence | 09 Attempt table | AC-05.2 | Giữ |
| P-03 | Capture IN_PROGRESS→FAILED | Final no-debit; retryable/non-retryable phân loại | 09 Attempt; 10 §5.2 | AC-05.3 | Bổ sung Attempt mới |
| P-04 | Capture timeout→UNKNOWN | Reconcile same Attempt, no new Attempt | 09 Attempt table | AC-05.1 | Giữ |
| P-05 | UNKNOWN→SUCCEEDED | Branch/TTL hiện tại quyết định Commit hay Refund | 10 §3/§5.3 | AC-05.2 | Giữ + branch guard |
| P-06 | UNKNOWN→FAILED | Final evidence; có thể cấp Attempt mới khi đủ guard | 09 §5.1 | AC-05.3 | Bổ sung authorization |
| R-01 | Refund required→not started | Một refund obligation theo successful Capture | 09 §5.2 | AC-07.1 | Giữ |
| R-02 | Refund send→in progress | Stable Refund key qua Gate | 10 §7 | AC-07.1, AC-13.3 | Bổ sung Gate |
| R-03 | Refund→SUCCEEDED | Đóng đúng obligation | 09 Attempt table | AC-07.1 | Giữ |
| R-04 | Refund→FAILED final | COMPENSATION_FAILED + manual flag | 09 S-13 | AC-07.4, AC-09.4 | Sửa sai RECONCILIATION_REQUIRED |
| R-05 | Refund timeout→UNKNOWN | Query Refund riêng | 09 §5.2 | AC-07.2 | Giữ |
| R-06 | Refund UNKNOWN→SUCCEEDED | Đóng obligation, không đổi Capture | 09 Attempt table | AC-07.2 | Giữ |
| R-07 | Refund UNKNOWN→FAILED final | COMPENSATION_FAILED/manual, không polling/key v2 | 09 S-13/S-16 | AC-07.4, AC-09.4 | Sửa theo BA D-05.3/D-14 |
| V-01 | Reserve→RESERVED | Gate + stock/journal atomic | 09 Reservation table | AC-02.1 | Bổ sung Gate |
| V-02 | Reserve→REJECTED | Failure branch, no Capture | 09 Reservation table | AC-02.2 | Giữ |
| V-03 | Reserve timeout→UNKNOWN | Query/Cancel guard, 404 không proof | 09 Reservation table | AC-02.3 | Bổ sung closure |
| V-04 | UNKNOWN→RESERVED | Forward nếu còn guard; khác branch thì Release/Cancel | 10 §3; SD-06 | AC-02.3 | Giữ + branch |
| V-05 | UNKNOWN→REJECTED | Tiếp tục failure/expiry hiện tại | 10 §3 | AC-02.2 | Giữ |
| V-06 | RESERVED→RELEASED | Release stable key; không dùng cho COMMITTED | 09 Reservation table | AC-06.2 | Bổ sung Commit |
| V-07 | Release timeout→UNKNOWN | Query Release same key | SD-15 | AC-04.2 | Giữ |
| V-08 | UNKNOWN→RELEASED | Đóng inventory obligation | SD-15 | AC-06.3 | Giữ |
| V-09 | Release no-effect, vẫn RESERVED | Retry D-06 cùng key khi branch còn quyền | SD-15 | AC-04.2 | Giữ |
| O-01 | NEW→PUBLISHED | Broker confirm và không return | 09 Outbox table | AC-08.2 | Bổ sung confirm/return |
| O-02 | Publish chưa rõ giữ NEW | Retry same eventId | SD-12 | AC-08.2 | Giữ |
| N-01 | Task PENDING→SENT | Send confirmed, Order không đổi | SD-12 | AC-08.4 | Giữ |
| N-02 | PENDING→FAILED_RETRYING | Task bền vững sau ACK | SD-12 | AC-08.3/08.4 | Bổ sung Task recovery |
| N-03 | FAILED_RETRYING→SENT | Retry same Task identity | SD-12 | AC-08.4 | Giữ |
| N-04 | Retry tiếp tục lỗi | Persist schedule/alert, no Order change | 10 §8–9 | AC-08.4, AC-11.6 | Giữ + evidence |

## State-machine cases

| Mã | Ý nghĩa cũ → ý nghĩa mới | Vị trí | AC | Lý do |
|---|---|---|---|---|
| SM-01 | Success → thêm Commit trước Confirm | 09 §11 | AC-03.1 | ADR-SYNC-17 |
| SM-02 | Out of stock → giữ nguyên | 09 §11 | AC-02.2 | Giữ |
| SM-03 | Capture FAILED → giữ, thêm retryable Attempt | 09 §11 | AC-04.1 | ADR-SYNC-13 |
| SM-04 | Capture timeout → giữ UNKNOWN | 09 §11 | AC-05.1 | Giữ |
| SM-05 | UNKNOWN cạn lịch → giữ | 09 §11 | AC-05.4 | Giữ |
| SM-06 | TTL + Capture UNKNOWN → giữ | 09 §11 | AC-06.1 | Khôi phục ID đúng |
| SM-07 | TTL + IN_PROGRESS → giữ, chưa bù trừ | 09 §11 | AC-06.1 | D-06 |
| SM-08 | Confirm/TTL race → giữ | 09 §11 | AC-03.2 | Giữ |
| SM-09 | Reservation UNKNOWN expiry → giữ | 09 §11 | AC-06.2 | Giữ |
| SM-10 | Compensation retry exhausted failure branch → giữ | 09 §11 | AC-04.2 | Khôi phục ID đúng |
| SM-11 | Compensation retry exhausted expiry branch → giữ | 09 §11 | AC-04.2 | Giữ |
| SM-12 | Refund timeout → giữ | 09 §11 | AC-07.2 | Giữ |
| SM-13 | Refund UNKNOWN cạn lịch → giữ | 09 §11 | AC-05.4 | Không nhầm final FAILED |
| SM-14 | Two workers claim → giữ | 09 §11 | AC-09.3 | Bổ sung token/generation |
| SM-15 | Crash after claim → giữ | 09 §11 | AC-09.3, AC-11.6 | Giữ |
| SM-16 | Capture success, Refund unknown → giữ | 09 §11 | AC-07.2 | Giữ |
| SM-17 | Capture replay ≥10 → giữ | 09 §11 | AC-11.5 | Khôi phục ID đúng |
| SM-18 | Capture UNKNOWN while EXPIRING → giữ | 09 §11 | AC-06.1 | Giữ |
| SM-19 | Capture success while EXPIRING → giữ | 09 §11 | AC-07.1 | Khôi phục ID đúng |
| SM-20 | Late success after EXPIRED → giữ | 09 §11 | AC-07.3 | Giữ |
| SM-21 | Complete before, observed after TTL → giữ | 09 §11 | AC-03.2 | Khôi phục |
| SM-22 | Late Reserve → Cancel guard/no orphan | 09 §11 | AC-02.3, AC-13.1 | Cập nhật BA |
| SM-23 | Notification outage → Task recovery | 09 §11; SD-12 | AC-08.4 | Cập nhật Task model |
| SM-24 | Publish then crash → same event replay | 09 §11 | AC-08.2/08.3 | Giữ |
| SM-25 | Wrong Payment identity/amount → thêm currency | 09 §11 | AC-13.2 | Bổ sung BA |
| SM-26 | Refund final FAILED → COMPENSATION_FAILED/manual | 09 S-13, §11 | AC-07.4, AC-09.4 | Sửa state sai |

Kịch bản mới dùng SM-27 trở đi; xem 09 §11 và bảng SM→AC, không tái sử dụng SM-01..26.
