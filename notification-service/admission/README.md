# CR-H06-64-01 · PostgreSQL fixture

[Quyết định](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/64#issuecomment-7917206993)
· [DB15 §14.4](../../docs/architecture/15-database-design.md)
· [Oracle T23/T25](../../docs/quality/issue-64/admission-change-request.md)

Chỉ chạy từ root của checkout tin cậy trên Linux x86_64, Docker local,
Python 3.10+, Maven 3.9 và JAVA_HOME trỏ đến JDK 17. Dùng tài khoản
không phải root và UID khác postgres trong image (999).

    python3 -B infra/postgres/admission/suite.py

Không đưa thư mục này vào classpath mặc định. Không chạy từng SQL bằng tay.
Suite biên dịch test Notification và hai lớp Java riêng. CI mặc định không chạy
suite opt-in. Dùng exit code cùng log revision, digest, history, hai thứ tự
pg_blocking_pids và hai dòng PASS fresh/upgrade để bàn giao.

## H04 · ranh giới tin cậy

- cluster.py chỉ tạo container mới theo digest, network none, không publish
  port, không restart tự động, PGDATA anonymous riêng. Tên DB notification_db
  giữ nguyên để kiểm bootstrap H04, không có route tới DB Compose. Không chạy
  consumer, import, restore hay writer storage bên ngoài. Không attach volume cũ.
- Job admin dùng peer qua Unix socket dưới OS postgres, không có mật khẩu
  admin, không cấp TCP admin. Quyền kết thúc cùng tiến trình exec. Docker
  daemon, tài khoản điều khiển Docker và checkout là trusted. Không chia sẻ chúng.
  Login app/migrator SCRAM dùng secret ngẫu nhiên riêng, truyền qua stdin từng
  job. Không chạy Flyway dưới postgres. JVM test chạy dưới UID không đặc quyền.
- suite.py pin SHA256SUMS độc lập. Manifest pin bootstrap, harness, SQL,
  V001–V005, V006. Review thay đổi digest với diff SQL và catalog thật. Không
  tự học fingerprint từ DB đang kiểm tra. Fingerprint nhạy với phiên bản server,
  DDL, ACL và định dạng deparse. Thay image phải review lại.
- Backup pg_dump trong container upgrade chỉ để kiểm tra fixture. Không phải
  backup production. Teardown chỉ hủy container và anonymous volume vừa tạo.
  Nếu runner mất giữa chừng, giữ cô lập và đối chiếu container ID/label trước
  khi xử lý. Không mount lại vào app.

## H06 · cài đặt và khôi phục

1. Fresh tới 005 hoặc upgrade từ 004 với inline legacy qua 005. So sánh
   history và row cũ. Namespace khởi tạo rỗng theo cấu trúc fixture. Ref
   legacy không có proof bị HOLD, không backfill. Không hỗ trợ tiếp nhận
   kho ngoài, khóa cũ hoặc DB restore chưa đối soát.
2. lock.sql mở transaction, khóa installer rồi quarantine, history và fence
   nếu có. baseline.sql xác minh catalog sạch trước install.sql. Dùng cùng
   assert V006 trước commit và audit ở session mới. Sau crash chỉ thử lại khi
   baseline sạch hoặc package khớp hoàn toàn. Sai khác phải dừng.
3. Migration.java dùng migrator áp V006 ở location riêng. Flyway kiểm checksum
   V006, script kiểm catalog gồm history đến V005, chữ ký, body, owner, ACL
   bảng/cột, trigger và enabled flag. Startup chạy lại H04 check, audit,
   Flyway validate và SQL sống. Không mở ứng dụng thật.
4. App chỉ EXECUTE has_fence, admit, finalize_ref và probe V005 theo chữ ký
   trong SQL. Không có SELECT/DML fence. Owner migrator là trusted DDL owner.
   Hai NOLOGIN không CREATE schema, không có membership. Reader chỉ đọc UUID.
   Finalizer chỉ đọc binding/state, UPDATE state/committed_at và INSERT cột
   ref. Trigger invoker kiểm current_user, không tin session flag.
5. READ COMMITTED, timeout hữu hạn, khóa UUID rồi đọc VOLATILE riêng. R mới
   commit rõ ràng mới cho phép owner thử publish một lần. F chạy transaction
   mới sau verify ngoài DB. Token là capability của fixture. DB kiểm binding,
   không chứng minh liveness, thao tác filesystem hay durability. Không để
   caller ngoài fixture truy cập. Các timestamp mẫu không ấn định retention.
6. UNKNOWN trong test mô phỏng phía caller với oracle commit/rollback đã biết.
   Probe 0 chỉ NOT_CONFIRMED, 1 chỉ snapshot. Khi thiếu bằng chứng độc lập
   về owner, trạng thái và object, phải HOLD. Không publish lại, takeover,
   gỡ guard, sửa history, downgrade hoặc xóa dữ liệu để khôi phục writer.

T03 fresh, T17 integration và external ACK vẫn HOLD. Không có đường activation
production, policy mới hoặc thay đổi acceptance matrix.
