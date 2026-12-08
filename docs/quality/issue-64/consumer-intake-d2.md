# #64 D2 — Validation và commit-before-ACK

Baseline `c828a175df9c7ab6d2f9c5476e21239147b70c0c`. G0 và #80/#81/#82/#83 đã tích hợp. #63 đã dừng writer; #64 dùng worktree riêng và WIP 1/2. Phạm vi độc lập theo [READY](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7518865656) và [plan recovery chờ review](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7519566695).

| Yêu cầu | Guard và test |
|---|---|
| API14 §§3.1.2, 8–9/13.6, MQ-07/10/16 | Validator UTF-8/JSON, schema/version, body/routing/properties và hai canonical hashes. Unit tests dùng sáu case, invalid UTF-8, duplicate keys, hash/routing và unsupported version. |
| AC-08.3, MQ-04/05/06/16 | Handler dùng stable consumerName và transaction V001/V002. ACK từng delivery trên chính channel sau commit hoặc duplicate. Broker/PG test có publisher và consumer credentials riêng, ba terminal, duplicate và conflict unacked được redeliver. D1 bao phủ race và rollback ở DB. |
| MQ-07/08/10, recovery | Invalid/conflict trả yêu cầu Quarantine và giữ unacked. Listener activation, prefetch/reconnect, durable Quarantine, raw restore, oversize và fault-injection runtime chờ duyệt plan recovery. |

Retention fixture phải truyền deadline tường minh. Production policy, storage/key management và cleanup/replay còn TBD. Slice này chưa chạy publisher runtime Order→Notification, hai replica qua broker, crash trước/sau commit, outage/storage failure hoặc nghiệm thu MQ/HP2.
