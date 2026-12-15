# Evidence và phân công demo

## Bản ghi cho từng ca

Sao chép mẫu vào kho evidence đã duyệt cho từng run. Dùng khóa và convention ở [H08 report](../../tests/happy-path/README.md) và [O08 matrix](../../tests/resilience/README.md). H09 gắn bằng chứng UI vào cùng Order/correlation/event ID của run. Mục không liên quan ghi N/A. Expected lấy từ [rehearsal script](rehearsal-script.md); để Actual trống trước execution.

| Trường | Giá trị cần điền |
|---|---|
| Scenario ID, requirement ID, owner | DEMO, AC/NFR/FR/MQ và người chịu trách nhiệm |
| Expected, actual, result | Assertion cụ thể; quan sát thật; NOT_RUN/BLOCKED/PASS/FAIL |
| Source SHA, build SHA, run ID, UTC | Baseline, candidate, checkout, dirty flag, CI/job và mốc thao tác |
| Seed/config và provenance | ID/profile, JAR checksum, image/digest nếu có, loại evidence và link nguồn |
| Screenshot, browser trace | File đã lọc, route/màn hình, HTTP status và correlation; không lưu raw HAR |
| Application log và DB snapshot | Trace theo Order/command/Attempt ID; Order/Saga/Outbox, stock/Reservation, balance/ledger, Inbox/Task/Quarantine tùy ca |
| MQ evidence | Event ID/hash, queue, publish/consume/commit/ACK theo timeline; nếu cần, receipt và dedupe |
| Defect/blocker và cleanup | Assertion trượt, owner, evidence reference, tài nguyên đúng run đã dọn hay cần follow-up |

| Nhóm ca | Evidence tối thiểu |
|---|---|
| DEMO-01/02 | Screenshot và HTTP trace đã lọc; auth state hoặc Catalog/ETag, lỗi nhập liệu và focus |
| DEMO-03 | Consent/HTTP snapshot, replay key đã lọc, Create 202 và Order/Saga snapshot |
| DEMO-04 | Timeline liên service cùng ID; stock, ledger, terminal Outbox, Inbox/Task/ACK và receipt, ảnh trạng thái Order trên UI |
| DEMO-05/06 | Request/replay/query cùng ID, journal/Attempt/ledger và Reservation/TTL; ảnh retry hoặc wording UNKNOWN |
| DEMO-07 | Clock/profile được duyệt, timeline claim/closure, snapshots và trang trạng thái |
| DEMO-08/09 | HTTP status, audit theo principal đã pseudonymize, Attempt count và UI |
| DEMO-10 | Timeline theo event, snapshot Inbox/Task/Quarantine/receipt, ACK sau commit, Order/Outbox trước và sau |

Ghi rõ loại nguồn: fixture/offline, component, local được owner báo cáo, kiểm độc lập, hoặc E2E runtime. PASS chỉ gắn với đúng loại nguồn và assertion đã chạy. NOT_RUN là chưa thực thi; BLOCKED ghi điều kiện còn thiếu; FAIL ghi assertion và kết quả thật. Maven CI, manifest tổng hợp, seed plan và fixture 1.000 ID không chứng minh HP2 hoặc 1.000 Order thật. Giữ provenance cũ nếu đối chiếu SHA khác.

Lọc token, Authorization, CSRF, cookie, password, private key, thông tin khách và dữ liệu nhạy cảm khỏi ảnh, log, trace và snapshot trước khi lưu/chia sẻ. Giữ correlation/command/event ID đã duyệt. Thu evidence trước cleanup. Không tạo ảnh/file giả để điền template.

## Thứ tự trình bày đề xuất

| Người | Màn hình/bằng chứng và nội dung | Chuyển tiếp và câu hỏi vấn đáp |
|---|---|---|
| Hà | Mở checkpoint, hiển thị SHA và preflight; walkthrough login, Catalog, giỏ, consent và trạng thái dễ hiểu | Chuyển Order/correlation ID cho Linh. UI xử lý session expiry, double submission và UNKNOWN thế nào? |
| Linh | Kiến trúc Order/Saga, Gate, TTL, durable intent, recovery; mở state diagram, journal và terminal Outbox | Chuyển command/Attempt ID sang Lan Anh. Kết quả nào cho phép Confirm trước TTL và vì sao thiếu phản hồi chưa là FAILED? |
| Lan Anh | Inventory/Payment, Reserve/Capture/Refund, ledger và transaction; mở snapshot cùng run và liên kết runbook O09 khi tích hợp | Chuyển bằng chứng terminal/proof lại nhóm. Vì sao replay không debit lần hai và rollback binary cần kiểm schema? |
| Hà | Publisher/RabbitMQ, ACK sau commit, Notification Task/receipt, O08 evidence và CP1 CI/CD preparation | Kết thúc bằng trạng thái gate và blocker thật. Nếu worker chết sau ACK, Task được tìm lại ở đâu? Image digest nào đã được chứng minh? |

Phân công dựa trên [ownership trong AGENTS.md](../../AGENTS.md) và issue hiện tại, dùng cho trình bày, không đổi assignee. Nếu gián đoạn, người trình bày dừng thao tác có effect, ghi mốc và trạng thái, bàn giao incident cho owner. Trình bày tài liệu hoặc evidence lịch sử có link/SHA kèm nhãn lịch sử. Không đổi dữ liệu hay guard để tiếp tục.
