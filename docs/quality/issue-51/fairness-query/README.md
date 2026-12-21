# #51 — Scheduler fairness và autonomous QUERY-only

Checkpoint review độc lập, base be18ea52dd906e805ce18cca72ad2a0079a67ddc. Scoped GO 7885465374 cùng leader-attested #51 design/test WIP thứ ba. Không cấp quyền production. Issue #51 OPEN status:review. G0 #34/#40/#41/#42/#47 là ancestor. PR #220 Ready 9266224791a936327d5183eb62b09eb174868fd3, giữ nguyên. #217 b0b6103f, #221 339eb4ad, #224 ca9a9d1a đều OPEN, #224 integration HOLD. Workspace chính sạch ở test/51-recovery-timing 82ea0a60; #220 worktree sạch tại đúng HEAD review. Không checkout/sửa #50.

## Trạng thái bằng chứng

- REPORTED — archive cũ /workspace/shared/downloads/pg51.zip và SHA c99250185dcec4e6da7e0ae87774818ac360c1eb1e507130c0c13b91d68d441c không có trong môi trường. Chưa xác minh SHA hay exact proposal.sql cũ. Số 16.16, 59 indexes, 174 plans, 120/6000 Saga, ordinary 4.434/5.572ms và chunk 0.185/0.204ms median/max, continuous 300-page sweep 509.612ms, late wake tối đa 15.668ms, stale hint rejected, fresh takeover 30.005404s là reported.
- VERIFIED mới — PG16.11 Unix-socket disposable, migrations thật V001–V013, 59 indexes. Six-row synthetic selector test, RED 0/3 cho đã SEND thiếu Evidence trên cả hai current selectors; legacy due và enrolled UNKNOWN positive controls theo đúng selector riêng; no-SEND excluded. Zero QUERY/Evidence/Outbox rows. Không chạy Java authority. Seed cố tình dùng state shape, không giả là SEND đã chạy từ Java hoặc owner Evidence.
- VERIFIED mới — draft SQL tái dựng từ source thực tế vì archive cũ không có. EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON): start 0.365ms / 14 shared hits / 6 output; resume 0.069ms / 19 hits / 4 output. Start Seq Scan 6 steps, resume saga_steps_pkey 4 rows/1 loop, saga_pkey 4 lookups; orders_order_currency_unique theo order_id. Small warm fixture, không suy ra plan 6000 Saga hoặc thời gian end-to-end. File explain-*.json có raw plans.
- VERIFIED mới — Python deterministic scheduler/model oracle. Output simulation.json và query-oracle.json; không phải Java, PostgreSQL scheduler, HTTP, hoặc acceptance evidence.
- NOT RUN — 174 plans cũ, fresh process SLA, Java focused suites/hosted CI, owner HTTP/Evidence, production scheduler. Đây là checkpoint documentation/test-only.

## A. Scheduler bounded discovery, fairness và expiry wake

### SQL và cursor

proposal-exact.sql là exact draft đã chạy. Read-only SELECT, không DDL/migration. Đọc upper fence từ saga_steps_pkey theo thứ tự DESC tại đầu sweep, rồi dùng start hoặc step_id > cursor AND step_id <= fence, ORDER BY step_id LIMIT 1..20 trong MATERIALIZED chunk. Join Saga/Order qua existing indexes, sample DB clock một lần, trả cả row SKIP để cursor tiến qua gaps. Chỉ advisory READY/FUTURE cho foreign takeover. Current-owner continuation, unclaimed handling, và exhaustion giữ lane/bounded primitive hiện hành. Không mở rộng ordinary scope. Không dùng hint thay intent/evidence/final proof check.

Giữ fence cố định suốt sweep, không reset khi có candidate mới. Insert key thấp hơn cursor hoặc >fence và row đổi eligibility sau cursor đợi wrap nếu không có hint, row insert trước frontier và <=fence có thể vào sweep hiện tại. Fence UUID không phải snapshot MVCC, cần bound insert trong phạm vi fence để bảo đảm số chunk hữu hạn. Khi đầy queue, lưu last classified key, không advance qua READY chưa admitted, source row đọc lại wake sau. Cursor advance khi classify kết thúc, DB fail giữ cursor tương ứng chunk chưa đọc. Empty range wrap ở activation sau, không spin. Deferred/future overflow bỏ hint cache, không bỏ row durable; safety-net sweep rediscover. Một candidate lặp không thể reset cursor.

### Budgets và pseudocode

Các số mô phỏng, không phải giá trị cấu hình được duyệt: D=3 chunks x 20 rows mỗi wake, ready cap=40, future cap=16, retry cap=12, E=8 admissions tối đa hoặc end-of-budget, một active invocation mỗi lane. Đặt discovery statement timeout và tổng elapsed budget D_ms, execution E_ms có pool acquisition/lock/txn bounds; trước bất kỳ admission nào phải còn budget cho work bounded. Tất cả giá trị thời gian chưa đo ở mức service cần review. Ready/retry dedupe theo Saga/step/generation/revision; giữ tối đa một admitted action mỗi Saga trên process, canonical DB serialization giữa process.

```text
fallback = monotonic deadline sau tick fallback trước, theo fixed delay 5s như baseline
wake(epoch, timer_reason):
  nếu stopped, epoch sai, hoặc invocation khác active: return
  serialize admission; snapshot deadline hiện tại
  giữ deadline fallback nếu đây là early wake; tiêu thụ allowance duy nhất của cửa sổ
  promote due hints từ heap bounded sang FIFO nếu có chỗ; không lấy claim
  trong D chunks và D_ms:
      read chunk trong tx read-only ngắn; kết thúc tx trước khi recover
      classify, dừng trước READY row chưa có chỗ; update cursor last-classified
      nếu EOF: đánh dấu wrap ở invocation sau, không drain
  trong E slots và E_ms:
      chọn ready FIFO hoặc due-retry FIFO round robin có capacity riêng
      skip stale hint; chỉ bây giờ mới lấy claim và xử lý một bước dưới canonical guard
      rollback lock/DB failure; backoff bounded và requeue cuối due-retry
      nếu retry queue đầy hoặc đã hết số retry của sweep: rediscover ở sweep khác
  schedule earliest(due future hint, fallback) chỉ nếu allowance, delay > 0 và chưa stale
  nếu fallback đến lúc active: xử lý serialized khi active xong, không tick chồng
  nếu lookup lỗi hoặc timer trễ: giữ fallback dương, không immediate retry
stop: invalidate epoch + stop admission; cancel timer; drain admitted bounded work;
      chỉ khởi động epoch mới sau invocation cũ thoát, không tái dùng cursor/claim cache
```

Ordinary và exhaustion có fallback riêng 5s. Early wake ordinary không refill budget ngay hoặc thay deadline fallback. Mẫu DB sample trả relative delay, Java chuyển sang monotonic deadline với bound on sampling uncertainty. Nếu renewal/generation đổi hoặc hint sai, DB clock dưới Order/Saga locks quyết định; phát hiện stale không gia hạn/steal. DB outage không mở authority, cursor không tiến cho chunk fail, retry qua fallback dương. Khi lock lâu, yield retries; E sát thời gian hết lease hoặc thiếu downstream timeout budget thì defer trước khi claim. DB transaction không span qua page, queue hoặc network.

F02 #217: claim-ahead rồi enqueue tạo vòng C/D lease rollover trước lượt, E không được cấp. Simulator tái hiện 60 tick và 29 grants mỗi C/D, chỉ A/B tới action. Claim-on-admission đạt 5/5 trong model, không tái dùng handle cũ. Cần regression Java/PG trên #217 riêng, không dùng kết quả #51 để đóng finding của #45.

### Finite progress và SLA

Fixed fallback + E=8 cho 120/6000 hoàn tất ở 70s/3745s trong thời gian mô phỏng, cap ready 40. E=1 thì 120 ở 595s. Overload 11 nhập/3 ra mỗi tick: 300 hoàn tất, backlog 920; 120 ban đầu vẫn tới lượt trong trace. Finite progress chỉ khi sweep có số row hữu hạn ở mỗi fence, arrival/load và retry đủ thấp so với service admission sau các failure, TTL còn đủ, DB/lock và việc shutdown có eventual progress, và chính sách queue bảo đảm fresh và retry đều nhận lượt. Không có bound tổng quát khi DB treo, lease tiếp tục được gia hạn, backlog hoặc arrival không bounded. Bound điều kiện lấy số chunk trước target/chunk budget, cộng backpressure waits, FIFO depth và execution/retry service; mỗi missed window thêm fallback + execution/jitter có cận đã kiểm. Số 180/300 pages lúc D=1 tương ứng 900s/1500s theo gross cadence, chỉ là lý thuyết sweep. 509.612ms continuous sweep reported không gồm waiting/cursor/claim contention. Không ngoại suy từ SQL milliseconds sang recovery SLA.

SLA launch→durable action >= max(startup,residual lease) + wake/cursor/lock/commit. Residual 29.99s + 50ms sau expiry = 30.04s kể cả wake hoàn hảo. #220 33.085–33.423s near-fresh FAIL; 17.927–18.163s aged; hai mẫu trong 45s fixture, không full AC-11.6. Leader/BA lựa chọn (1) giữ policy, cải thiện observed latency nhưng giữ 30s unresolved; (2) duyệt CR cho ngân sách/target phù hợp worst-case lease và bounded load; hoặc (3) review mô hình handoff/fencing khác với proof an toàn trước khi bàn SLA. Không chọn option hoặc sửa policy/mốc đo trong checkpoint.

## B. Autonomous QUERY-only bootstrap

### Scope và exact change proposal

SagaRepository.java:200 findReconciliationDue() chọn **unenrolled** retry_revision IS NULL, UNKNOWN/IN_PROGRESS, due next_query_at; không phải enrolled selector. DurableRetryRepository.java:61 enroll() chỉ pristine, không nhận original dispatched/SEND; :133 scanRecovery() chỉ enrolled. insertFirstForwardSend() commit DISPATCH_AUTHORIZED và SEND + counters; status có thể vẫn NOT_STARTED, lịch NULL. ForwardRunner chỉ first SEND hoặc advance từ exact Evidence. #217 takeover của forward không cấp QUERY. Khoảng trống còn trên dev be18ea52.

Tương lai, sau scoped GO + review:
1. Dedicated Order-only read selector cho exact scope ba operation. Dùng SagaRepository hoặc dedicated OriginalSendReconciliationRepository, stable keyset và cap; candidate chỉ advisory.
2. Narrow DurableRetryRepository.bootstrapOriginalSendQuery: nhận (orderId,sagaId,stepId,intentId,commandId,key,hash,operation,SEND attempt id,dispatch generation, observed claim generation, scope). Khóa và kiểm original FIRST_FORWARD intent DISPATCH_AUTHORIZED, một matching committed SEND, canonical binding đầy đủ, last dispatch generation khớp lịch sử, no existing retry state/new send/final Evidence. CAPTURE khóa exact obligation/current Attempt, principal, amount/currency, không cấp Attempt. Validate original committed audit/binding sufficient ở source thực tế; thiếu hoặc legacy mơ hồ fail closed. Branch SUCCESS, PENDING còn TTL cho slice đầu. Current claim hợp lệ hoặc exact observed expired generation takeover trong cùng transaction; foreign live không bootstrap. Nếu claim/step guard fail rollback. Immutable QUERY_ONLY discriminator phải persist và được validate ở bootstrap/consume/recover/complete; thiết kế encoding tương thích retry_config phải review. Nếu không thể giữ immutable với schema hiện tại thì báo CR, không thêm migration trong phạm vi này. Không gọi enroll cũ, không seed SEND slot và không chuyển sang SEND kể cả retryable owner result.
3. Reuse existing slot counters, completion/recovery, giữ anchor/version/revision/due theo policy và kế thừa consumed counts. CAPTURE D-04 12×5s, 18×30s, background 5 phút; RESERVE unresolved poll 30s; COMMIT journalPoll 60s. Transition từ first missing response sang unknown_since cần quyết định anchor được duyệt: giữ mốc UNKNOWN hiện hữu nếu đã persist; khi không có thì durable original SEND time là conservative proposal để tránh làm mới window ở restart. Không tự cấp budget mới/đổi anchor hay burst missed slots.
4. Dedicated default-OFF Order caller/coordination adapter. Bounded read-only owner GET sau commit QUERY authority và journal, một slot consume thắng ở DB. Verify schema, status, exact identity và committed owner proof theo contract; route qua verifier/intake đã có sau review. Evidence đến muộn có thể intake độc lập claim. Chỉ current claimant tiến state. QUERY GET trùng ở wire có thể xảy ra nếu sender cũ đã ra mạng; chỉ một durable budget debit/slot và không có duplicate effect SEND.

### Transition và transaction

Canonical locks theo SagaPersistenceRepository.lock: Order → Saga → payment obligation/current Attempt → saga obligations (ID sorted) → intents (ID sorted) → Evidence (ID sorted) → exact step, rồi clock_timestamp(). Recheck token/gen/lease, Order TTL, branch, original exact identity, revision và final Evidence. Short tx bootstrap/claim, short tx consume/query journal+counter, commit rồi mới network. Intake proof dùng existing boundaries, complete chỉ exact current owner/revision/in-flight. Không thay generation gốc của SEND, identity, business key hoặc payload.

| Event | Guard/transition | Điều không phát sinh |
|---|---|---|
| Original SEND commit rồi crash | Successor đọc exact journal/dispatch, bootstrap QUERY-only sau lease expiry và fresh recheck | SEND, Attempt hoặc reset lịch |
| Timeout/mất response | Thiếu final Evidence → unresolved, persist lịch theo approved anchor | NO_EFFECT hay resend |
| Owner effect có, Evidence trễ | Read đúng original key, đợi exact proof/B0 hoặc authenticated push | Effect mới hoặc terminal Outbox từ GET |
| UNKNOWN/404/timeout/malformed | Ghi observation, tính budget và due theo policy, giữ unresolved | Success/NO_EFFECT/close obligation |
| Lease hết trước QUERY | Stale consume bị từ chối, không HTTP | QUERY budget debit từ stale caller |
| Lease hết khi QUERY đã ra mạng | Completion stale bị từ chối, late verified fact có thể intake | Restore stale claim |
| Successor takeover | CAS generation theo DB clock, resolve in-flight QUERY uncertainty, giữ budget đã consume và skip missed slots | Replay SEND hoặc reset counters |
| Evidence đồng thời | In-lock check trước bootstrap/consume; nếu đến sau commit, verified fact dedupe và re-read trước progress | Duplicate adjustment/Outbox |
| TTL expiry | Slice đầu fail closed theo current scope; chỉ đọc final Evidence qua cơ chế hiện hành. QUERY-only sau TTL cần scoped guard riêng. Technical Closure vẫn phụ thuộc #49/#56 | EXPIRING chỉ vì UNKNOWN, bù trừ, Attempt mới |
| Budget exhaustion | Giữ unresolved, background duy nhất theo cadence đã duyệt hoặc operational hold khi đúng contract | New business key, owner SEND, terminal |

### Owner compatibility

| Op | GET thực tế | Thiếu để làm B0, dependency |
|---|---|---|
| RESERVE | InventoryForwardQueryController by original key hoặc operation ID. DTO có intent/command/order/reservation, outcome và completedAt | ForwardOperationResult không có resourceVersion, original hash hoặc canonical proof envelope. #54 cần exact immutable version discovery hoặc certified metadata. Không dùng reservation snapshot chung. |
| COMMIT | Cùng Inventory forward operations GET; bind original commitId/result đúng reservation, original intent/command/hash | Cùng thiếu metadata, #54 xác nhận discovery riêng cho COMMIT; current COMMITTED không chứng minh exact commit. |
| CAPTURE | PaymentController.byIdempotencyKey + CanonicalCaptureReplayRepository; bind Attempt/obligation/order/command/key/amount/currency và principal, phân biệt canonical và legacy fallback | By-key business result không đủ exact proof version/hash/envelope; #56 cần canonical lookup/discovery ràng buộc version. Legacy fallback không được chấp nhận. |

B0 /internal/v1/journal-proofs/{intentId}/versions/{resourceVersion}?operation=...&commandId=... yêu cầu exact committed version, authenticated owner HTTPS và X-Correlation-Id theo contract. Correlation là tracing, không cấp quyền; các GET DTO hiện tại không thay được proof ràng buộc toàn identity. Không đoán version/hash, không chuyển tiếp credential khác hướng hoặc dựng Evidence từ HTTP 200. Authenticated Evidence push có envelope identity/version/hash đúng namespace và verifier B0, tách biệt owner query. Đợi owner contract review/discovery; không sửa API14, DB15 hoặc owner trong checkpoint. Technical Capture Closure chờ #49 tích hợp và #56 tương thích. NO_EFFECT cần proof/tombstone có coverage qua contract Closure.

## Future deltas và regression

- A: OrdinaryRecoveryWorker / OrdinaryRecoveryConfiguration, RecoveryCoordinator và narrow read-only DurableRetryRepository selector. Dedicated clock/simulation/PG tests. Không sửa exhaustion path trừ integration review riêng, giữ 5s fallback. Review EXPLAIN real schema trên 120/6000, restart/fault/late arrival, stale timer, dual JVM takeover, shutdown drain, queue/backpressure, starvation và app/DB timestamps. Không index mới theo checkpoint này.
- B: dedicated OriginalSendReconciliationCoordinator/worker/properties, narrow DurableRetryRepository bootstrap/slot mode, candidate projection và adapter B0/intake only after owner contract. Reuse PG16 Forward/Recovery test fixtures: real committed original SEND, kill/lost response, successor two workers, TTL boundary, wrong canonical identity/branch/gen, Evidence race before/after consume, owner success and delayed publish, timeout/404/malformed, D04 phase and budgets across restart. Snapshots payment Attempt/debit, inventory stock, SEND and terminal Outbox exact. Model and SQL files in archive are isolated regression preparation.
- Serialize with #45 first on SagaRepository; wait #217 F02/integration before consuming original SEND seam. #49 #221 edits DurableRetryRepository, OrderStateRepository, SagaPersistenceRepository and recovery tests; resolve F02 precedence and integrate before touching shared guards. #50 #224 touches DurableRetryRepository and OrderStateRepository and is on HOLD pending #221; serialize any shared-file deltas after reconciliation with its owner. Independent SQL/tests/docs can review now. Closure caller remains separate downstream after #49/#56.
- HOLD: focused §17.3 PASS for scheduler; scoped autonomous QUERY authorization + design PASS + owner proof contract for B; BA decision for universal SLA. HP1/HP2 BLOCKED, CP4-B FROZEN, Refund HOLD. No source, migration, deployment or policy changes.

## Reproduce

Python 3.10+. Run python3 scheduler_sim.py and python3 query_oracle.py. For SQL only, start disposable PostgreSQL 16 over Unix socket /dev/shm/51-fairness/pg/socket with postgres DB and libpq available. Start with no design51 schema, then python3 pg_regress.py /path/to/repo from the unpacked directory. Script reads V001–V013 directly from pinned Git commit, applies them to isolated design51 schema, seeds test rows, checks current selectors and emits EXPLAIN for exact rendered proposal SQL. Do not use a business database.

References: #51 issue and GO 7885465374; PR #217 review 6431359373; PR #220 comment 7889741004; API14 §13.3, B0, DB15 §9/14, Architecture17 §5–6, AC-11.6/NFR-04.
