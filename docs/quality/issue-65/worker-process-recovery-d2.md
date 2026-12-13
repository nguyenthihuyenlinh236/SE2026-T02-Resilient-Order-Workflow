# #65 D2 — Worker phục hồi Task sau broker ACK

Baseline `8a6409208973c4abbd7fe2c67c149b876885644d`. #86 và #90 đã tích hợp. [READY và plan PASS](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/65#issuecomment-7585769702)

| Yêu cầu | Evidence và giới hạn |
|---|---|
| AC-08.4, crash trước effect | `workerRecoversAnAckedTaskAcrossProcessDeath(false)`: Order JAR phát qua RabbitMQ thật, Notification process chạy consumer/worker thật. Test dùng advisory lock PostgreSQL chặn INSERT receipt. Broker ACK tăng một, Inbox và Task tồn tại, Attempt/token/lease/retry đã commit, receipt chưa có. Kill process thật và khởi động PID mới trên cùng DB/broker. Sau restart, trigger test làm thất bại INSERT đầu tiên; retry giữ UNKNOWN và cùng notificationId, cuối cùng SENT với một receipt. |
| AC-08.4, crash sau effect | Cùng test với `true`: lock ở T2 khi chuyển SENT, receipt đã commit qua transaction riêng. Kill process thật trước T2 commit, PID mới recovery UNKNOWN và query cùng notificationId, giữ receipt ban đầu. ACK counter không tăng và broker redelivery không tăng khi Worker phục hồi. |
| FR-10, Order terminal | Hai ca so sánh toàn bộ terminal Order row và Outbox row trước/sau fault/recovery, bao gồm status/version và envelope/identity. Không sửa runtime Order/Publisher. |
| MQ-15 fixture | `replayFixtureWithinRetentionDoesNotDuplicateDurableWork`: process Notification thật, RabbitMQ/PG thật, publisher fixture gửi đúng cùng event hai lần trong cửa sổ 10 phút. Broker ACK cả hai, giữ một Inbox/Task/receipt, cùng row/status/attempt và metric không gắn ID. Đây là test dedupe trong fixture. |
| Safe trace | Worker lấy eventId qua Inbox FK, log taskId + event UUID khi retry/recover/query/failure, redact ID ngoài định dạng UUID, không log payload/secret và không dùng ID làm metric label. |
| V004 | Rà statement runtime: Worker ghi status, lịch, lease/token, provider reference và last_error. Worker/Intake không UPDATE result. V004 thu hồi riêng UPDATE(result); giữ V001–V003 và snapshot result cũ. WorkerPostgresTests kiểm role fresh, nâng từ V003, SQLSTATE 42501 và lifecycle hợp lệ. SENT/Attempt final dựa vào repository fencing; grant theo cột không đảm bảo finality cho SQL trực tiếp. |

`mvn -B clean verify` chạy harness bằng Order JAR từ Maven reactor và Notification JVM con từ classpath test. Các cut/fault SQL chỉ tồn tại trong PostgreSQL cô lập của test. Log CI ghi PID, attempt, lease/retry và ACK delta, không ghi credential. Operator replay, production retention #67, audited restore, oversized storage và HP2 ngoài chứng cứ.
