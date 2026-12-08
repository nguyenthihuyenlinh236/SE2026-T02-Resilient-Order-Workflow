# #63 — RabbitMQ Publisher Integration

Preflight §17.3: Issue #63, assignee `vuha410`, READY → IN-PROGRESS khi bắt đầu. GitHub, author và committer đã đối chiếu. Baseline `6a9ab8175393b8cebec2815a049d7c7ee795d932` sau fetch/prune. G0, #73/#76, #80 và #81 đã tích hợp. #82 chờ reviewer, fixture v1 đã duyệt và lấy nguyên từ HEAD được cấp quyền. Checkout riêng sạch từ dev, không có branch/PR checkpoint trùng hoặc PR đang sửa publisher. WIP 1/2. **PARTIAL GO** cho publisher; acceptance với consumer #64 vẫn chờ. [Quyền triển khai](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/63#issuecomment-7478542947)

## Thiết kế và kiểm chứng

| Nguồn | Publisher và repository boundary | Kiểm chứng |
|---|---|---|
| FR-10, BR-09, D-03.3/D-10, AC-08.1/08.2, API14 §§8–9, DB15 §§7.2/14.1 | Claim commit trước I/O, lấy envelope đã lưu. Giữ writer và repository #76. | Regression terminal writer, fixture đã duyệt và kiểm tra message/routing trên broker thật. |
| MQ-02/03/12, MQ16 §§5–8/12 | Spring AMQP correlated confirms và mandatory return. Correlation mỗi lần dùng event ID và claim token; chỉ ACK không return mới thử mark qua fencing. | Broker thật nhận thành công, unroutable ACK+return và reject-publish NACK. Timeout kiểm qua fault injection. |
| MQ-04/11, D-03 | Retry do DB quản lý, claim mới giữ nguyên event và snapshot. Hai lần update kết quả đều kiểm token và lease. | Outage/restart có RabbitMQ thật. Mô phỏng dừng worker giữa claim/publish/mark, stale claim và restart từ DB. Dedupe consumer ngoài phạm vi. |

Bật sau khi `rabbitmq-topology` healthy bằng `ORDER_OUTBOX_PUBLISHER_ENABLED=true`; cấu hình Order nhận `RABBITMQ_USER`/`RABBITMQ_PASSWORD` từ publisher #80. Username phải trùng publisher được provision (`RABBITMQ_PUBLISHER_USERNAME`, mặc định `order-outbox-publisher`). Không cấp quyền cấu hình/đọc queue cho runtime. Confirm timeout và chu kỳ poll là tùy chọn vận hành; lịch retry giữ theo #76. Logs ghi eventId, attempt, mã kết quả và fence; metrics có backlog, tuổi event và kết quả. Consumer/worker, MQ-04 end-to-end và HP2 chờ #64/#65.

### Cấu hình retry và verification F01/F02

`ORDER_OUTBOX_BACKOFF` nhận các khoảng chờ phân cách bằng dấu phẩy, mặc định `1s,2s,4s,8s,16s,32s,60s`. Số lần chính bằng số phần tử + 1; `ORDER_OUTBOX_BACKGROUND_INTERVAL` mặc định `60s`. Cấu hình bật publisher kiểm các khoảng dương (tối thiểu một mili giây), rồi dùng cùng policy cho claim và failure. Đổi cấu hình áp dụng cho lần claim mới; lịch đã persist tiếp tục được kiểm khi chọn hàng đến hạn. Cảnh báo được ghi một lần khi claim lần nền đầu tiên (mặc định lần 9), sau lịch đã persist của lần cuối trong nhóm chính. Cách này bao phủ cả crash ở lần 8 và tránh ghi lại cảnh báo ở các lần nền sau. Hậu quả broker vẫn có thể chưa xác định; lịch và token tiếp tục do PostgreSQL giữ.

Test runtime bật Spring configuration thật, gọi bean publisher do ứng dụng cấp; timer được thay bằng scheduler fixture để tránh race với dữ liệu test. PostgreSQL/RabbitMQ, topology và transport vẫn thật. Test cấu hình lỗi chạy context riêng; test crash và confirm timeout là fault injection.
