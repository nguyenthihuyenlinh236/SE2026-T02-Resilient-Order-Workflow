# Truy vết yêu cầu và bằng chứng

[AC](../architecture/12-acceptance-criteria.md) · [NFR](../requirements/07-non-functional-requirements.md) · [Kịch bản demo](../demo/unified-66.md)

| Lát cắt | Bằng chứng truy vết | Giới hạn |
|---|---|---|
| [O02/O05/H03/H08](task-breakdown.md#issue-32) · Create, replay và Confirm | [#247](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/247) đối chiếu AC-01.1/01.2 và AC-03.1 trong HP1; [#249](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/249) bổ sung bằng chứng Chromium về phiên thật, Lost HTTP 202, replay và GET Status. | Phạm vi test cụ thể của từng PR. Review nguồn và CI không thay cho việc chạy lại runtime độc lập. |
| [Messaging/HP2](task-breakdown.md#issue-63) · AC-08 | [#260](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/260) ghi Outbox, broker ACK, Task và receipt nội bộ của cùng Order. | Receipt nội bộ trong fixture; kết quả chưa xác nhận provider bên ngoài. |
| [A08/O08](task-breakdown.md#issue-58) · AC-09.1/11.2 và phần AC-13.4 | [#265](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/265) kiểm thử mất phản hồi Closure POST và restart JVM; [bàn giao phạm vi](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/33#issuecomment-7992664936). | Bằng chứng phía Payment theo fixture; chưa xác nhận toàn trace liên dịch vụ. |
| [H10](task-breakdown.md#issue-67) · AC-11.6/NFR-04 | [#263](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/263) đồng bộ điều kiện đo restart, lease và demo takeover trong tài liệu và ma trận kiểm thử. | Thay đổi đặc tả và mô tả test; không có lần chạy recovery mới từ PR này. |

## Demo #66

[#269](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/269) tích hợp offline browser HP1 với internal HP2 recovery. [#271](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/271) bổ sung checkout nhiều đơn trong Chromium, quan sát số dư Payment và đối chiếu admission/debit. [#272](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/272) bổ sung tùy chọn `--fast`, rút dispatcher của harness tương tác từ mặc định 20 giây xuống 2 giây khi chủ động bật.

Tại [HEAD của benchmark](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/commit/94b00225a8f8982a951272c951b40faddd0a59d0), PR báo cáo thời gian trung bình **108,116 giây/đơn** ở baseline và **13,396 giây/đơn** ở Fast Demo, giảm **87,61%**, trên ba đơn có số lượng 1, 5 và 2. Fast Demo mô phỏng mất HTTP 202 ở đơn thứ hai rồi replay cùng yêu cầu để kiểm tra idempotency; baseline không chủ động mô phỏng mất phản hồi. Kết quả đo trên harness local; chưa đo tải production hoặc stress đồng thời.

Run báo cáo 6/6 tình huống recovery và cleanup đạt: mất phản hồi Payment, hết hạn/bù trừ, Refund, RabbitMQ gián đoạn, Order restart và Notification UNKNOWN → SENT. Các tình huống recovery dùng dữ liệu độc lập. PR ghi nguồn gốc run, tree và checksum gói evidence; lần rà soát tài liệu chưa chạy lại runtime hoặc xác minh ZIP gốc. Phạm vi này chưa đủ để kết luận aggregate AC-11.6 hay nghiệm thu toàn hệ thống.
