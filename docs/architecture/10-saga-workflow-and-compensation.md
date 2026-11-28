# 10. Saga Workflow và Compensation

Thiết kế Phase 2 dựa trên [BA đã duyệt](../requirements/README.md). Order điều phối command/query qua HTTP. Chỉ sự kiện kết thúc đã commit đi qua RabbitMQ. Các contract và schema dưới đây là yêu cầu dẫn xuất, chưa phải API đã hiện thực.

## Quyết định Confirm và Commit Reservation

| Trường hợp | A · Reserve → Capture → Commit → Confirm | B · Reserve → Capture → Confirm → Commit |
|---|---|---|
| Happy Path | Commit được xác minh trước Confirm. Order terminal + Outbox cùng transaction, Saga hoàn tất nếu đủ nghĩa vụ | Confirm + Outbox khi hàng còn RESERVED; Saga mở để Commit |
| Hết hạn trước Reserve/Capture hoặc sau cấp quyền | Chặn cấp tác dụng tiến, đóng intent đã cấp quyền; đối soát lệnh đã bay | Cùng điều kiện |
| Hết hạn sau Capture, trước Commit | Không cấp Commit mới; đóng intent nếu đã cấp. Refund đúng Capture; xử lý hàng | Không Confirm nếu DB clock đã đến hạn. Refund và xử lý hàng |
| Hết hạn sau Commit, trước Confirm | Không Confirm. Nhánh thắng xác minh Commit rồi hoàn tác riêng và Refund | Không có khoảng này |
| Hết hạn sau Confirm | TTL bỏ qua terminal; hàng đã COMMITTED | TTL bỏ qua terminal; bảo vệ RESERVED tới khi Commit đã xác minh |
| Commit mất response/IN_PROGRESS/UNKNOWN | Query cùng ID; chưa Confirm. Nếu đến hạn, đóng quyền tiến và xác minh để hoàn tác nếu cần | Order đã CONFIRMED; phải giữ hàng trong khi đối soát |
| Commit FAILED đã xác minh | Nếu hết khả năng tiếp tục, claim bù trừ hoặc TTL theo guard; xử lý tiền/hàng. Không coi timeout là FAILED | Order vẫn CONFIRMED; cần khả năng phục hồi Commit hoặc can thiệp, không thể tự đảo Order |
| Crash sau Commit trước Confirm | Query journal; thử Confirm chỉ nếu còn hạn. Nếu không, tiếp tục nhánh thắng | Không áp dụng |
| Crash sau Confirm trước Commit | Không áp dụng. Nếu crash sau Confirm, Outbox và Order đã commit cùng nhau | Phải phục hồi Commit từ intent bền vững và dựa vào guard đã dựng trước Confirm |
| Release/Cancel đến muộn; cạnh tranh Commit | Khóa Order tại Inventory; tác dụng nào thắng khóa quyết định trạng thái. COMMITTED từ chối Release/Cancel. Claim cũ phải qua gate ở đích | Cần cơ chế bảo vệ RESERVED bền vững tại Inventory **trước Confirm**, kể cả khi Release/Cancel đã bay. GET Order không đủ |
| Refund/hoàn tác | Nhánh không thể Confirm mới hoàn tiền; nếu Commit đã xảy ra thì dùng hành động hoàn tác riêng theo chứng cứ | Không Refund do TTL nếu CONFIRMED. Phải giữ RESERVED bảo vệ sau terminal; lỗi Commit cần được phục hồi |
| Event và hoàn tất Saga | Một OrderConfirmed cùng tx Confirm; chỉ hoàn tất Saga sau xác minh Commit và nghĩa vụ khác | Cũng phải ghi OrderConfirmed cùng tx Confirm theo D-09, kể cả Commit còn nợ. Trì hoãn ghi event tới Commit sẽ xung đột D-09 |
| Chi phí | Thêm hoàn tác Commit có kiểm soát và kiểm thử cửa sổ trước Confirm | Thêm handshake dựng guard trước Confirm, cách dỡ guard nếu không Confirm, và lộ trạng thái terminal với nghĩa vụ tồn kho chưa hoàn tất |

**Chọn A.** Khi phát OrderConfirmed, Inventory đã ghi bán và đã có cơ chế từ chối Release/Cancel theo trạng thái sở hữu cục bộ. A bảo toàn D-09 và giảm trường hợp phải cứu một Order đã terminal. Đổi lại, phải thiết kế và kiểm thử hoàn tác riêng ngay khi triển khai Commit. B bị loại vì cần thêm bảo vệ RESERVED phân tán trước Confirm và xử lý Commit lỗi sau terminal. Không cần DB chéo, transaction phân tán hoặc exactly-once. Saga CONFIRMED vẫn có thể còn mở nếu công việc Saga chưa hoàn tất; với A, lý do đó không được là Commit chưa xác minh. Outbox delivery và Notification độc lập với điều kiện Saga COMPLETED.

### Hoàn tác Commit

Order chỉ cấp hành động này khi EXPIRING/COMPENSATING hợp lệ và đã khóa cửa Confirm. Inventory xác minh service caller, đúng branch/intent, generation, reservation, Commit ID và số lượng. Cùng khóa cục bộ với Commit/Release/Cancel, chuyển COMMITTED → RELEASED và điều chỉnh tồn đúng một lần, ghi journal và guard chặn Reserve muộn. Replay trả snapshot. Không mở route hoàn tác cho client/Release thường. Nếu Commit chưa rõ, tiến hành closure và query trước khi đổi tồn. Nhánh chỉ chốt sau Refund và tồn kho an toàn. Nếu Release hoặc Cancel thắng trước Commit, Commit từ chối trên trạng thái đã mất quyền giữ, nên Confirm thiếu guard. Với snapshot Commit đã xác minh, tác dụng bình thường duy nhất có thể bỏ cam kết là hoàn tác đã được cấp từ nhánh loại trừ Confirm.

## Hybrid Payment và quyền

Chọn session do Spring Security quản lý ở Order web boundary cho demo cùng origin. Cookie HttpOnly, Secure khi HTTPS, SameSite phù hợp, CSRF cho mutation, session rotation khi đăng nhập; mật khẩu hash theo cơ chế framework. JWT riêng hoặc IdP phân tán thêm quản lý vòng đời token và khóa, chưa cần cho demo. Phase 3 chốt endpoint, session và CSRF contract; Phase 4 chốt lưu trữ.

Frontend gửi lựa chọn phương thức và đồng ý thanh toán khi đặt hàng. Authentication xác lập principal từ session, Authorization đối chiếu principal với owner của Order và quyền tạo Attempt. Order dùng principal tin cậy cho scope replay; X-Client-Id, customerId tự khai và dữ liệu tiền không làm căn cứ cấp quyền. Snapshot Order định giá từ catalog tin cậy; ghi principal, consent, phương thức đã xác minh và thông tin thanh toán cần thiết vào giao dịch Create. Không lưu cookie/token phiên vào intent. Order trả snapshot tiếp nhận bất đồng bộ; replay có thể trả snapshot ban đầu khi Order đã terminal, GET trả trạng thái hiện tại. Replay cùng payload không tạo intent mới. Service-to-service dùng identity riêng, kiểm role/operation và TLS theo môi trường; chuyển tham chiếu consent/Attempt và snapshot tin cậy, không chuyển phiên người dùng.

## Payment Attempt và giao dịch

Order có một nghĩa vụ, nhiều Attempt. Dùng request replay theo principal + Order + operation + client key kèm payload hash; kiểm quyền trước khi trả dữ liệu. Khóa Order/obligation và kiểm DB clock, owner, consent, Reservation, trạng thái Attempt hiện hành. Intent đầu được Saga cấp tự động sau Reserve; lần sau chỉ cấp theo hành động khách khi Attempt trước FAILED cuối, đã xác minh không thu và lỗi cho phép thử lại. Cùng giao dịch ghi Attempt ID, command ID, stable key, replay snapshot và con trỏ Attempt hiện hành. Hai key khác nhau cùng đến bị serialize; lần thua thấy Attempt mới và không tạo lần khác. Cùng key replay trả snapshot, payload khác báo xung đột. UNKNOWN/IN_PROGRESS hoặc intent đã cấp nhưng chưa giải quyết vẫn chiếm vị trí Attempt hiện hành. Đăng xuất không hủy quyền đã cấp; dispatch tiến vẫn phải qua kiểm TTL/nhánh và [fencing](17-saga-persistence-and-recovery.md).

Payment DB khóa một hàng nghĩa vụ duy nhất theo Order ID. Attempt unique theo obligation + attemptId; khóa ổn định unique trong phạm vi operation/caller đã định. Cùng transaction mock: kiểm journal/tombstone, xác minh snapshot tiền và nguồn số dư tin cậy, kiểm con trỏ thành công, kiểm Attempt chưa kết thúc, ghi debit mock, kết quả và con trỏ thành công. Bổ sung ràng buộc duy nhất trên obligation ID của bản ghi debit thành công; unique mỗi Attempt không đủ vì hai Attempt dùng key khác nhau. Nếu debit là gọi provider ngoài DB, chứng minh này hết hiệu lực: cần contract idempotency/đối soát cấp nghĩa vụ của provider trước mở rộng; demo dùng debit mock giao dịch cục bộ. Khóa tài khoản nếu sửa số dư chung, theo thứ tự cố định. Worker cũ gửi Attempt FAILED chỉ replay kết quả đã lưu; không thể sửa thành SUCCEEDED. Attempt cũ thực tế đã thu nhưng Order chưa biết: query snapshot, Order chặn lần mới và Payment từ chối debit khác. TTL trước cấp quyền chặn intent; TTL sau cấp quyền trước dispatch dùng closure; Capture xác minh sau TTL đi nhánh hết hạn, không Confirm.

## Phân loại và đối soát theo operation

| Operation | Bằng chứng và tiếp tục | Lỗi hoặc chưa rõ |
|---|---|---|
| Capture | SUCCEEDED là đã thu; dùng đúng nhánh và chưa tạo lại Capture. FAILED có thể thử lại chỉ khi xác minh không thu và còn hạn | IN_PROGRESS/UNKNOWN giữ nghĩa vụ, query D-04, cảnh báo khi cạn; đóng intent khi không còn quyền tiến |
| Refund | SUCCEEDED chỉ đóng nghĩa vụ hoàn tiền; đúng Capture, toàn phần, khóa riêng ổn định. Một bản ghi Refund logic theo Capture, debit hoàn tiền và kết quả cùng tx mock | UNKNOWN/IN_PROGRESS query Refund, không đọc Capture thay thế. FAILED bền vững báo Operator, không retry key v2 |
| Reserve | Snapshot RESERVED/REJECTED, query theo key; Reserve muộn bị guard chặn | D-03, poll nền 30 giây tham chiếu; 404 không chứng minh an toàn |
| Commit | Snapshot COMMITTED, đối chiếu reservation và Commit ID; mới đủ guard tồn kho cho Confirm | Query/closure; lỗi tạm thời retry cùng key khi còn quyền, FAILED cuối xử lý theo nhánh và bằng chứng |
| Release/Cancel/hoàn tác | Journal kết quả, lượng hàng và guard nếu cần | Lỗi tạm thời retry có giới hạn; UNKNOWN/IN_PROGRESS query; lỗi cuối vào Runbook |
| Notification | Inbox + Task cùng tx rồi ACK; duplicate cùng hash không thêm Task; sai payload cách ly và cảnh báo | Outbox giữ eventId qua retry, confirm và kiểm return. Task phục hồi riêng. Order terminal giữ nguyên |

Dùng lịch cấu hình D-03/D-04/D-06, đếm lần gửi gồm lần đầu; không reset lịch sau crash. Capture chưa rõ chặn Release, Cancel và Refund. EXPIRING giữ nguyên khi bù trừ lỗi. Order FAILED chỉ được chốt nếu mọi intent có chứng cứ kết quả hoặc bị chặn và Refund/tồn kho đã an toàn. Capture muộn sau FAILED vì thế không xảy ra trong mô hình mock và journal còn đầy đủ. Nếu phát hiện lệch ngoài giả định như mất dữ liệu, mở sự cố/audit và chuyển cấp, giữ Order FAILED; chưa có quyền mở lại Saga theo ADR-SYNC-06. Sau EXPIRED chỉ mở lại Saga cho Refund muộn chưa hoàn tất, không phát sự kiện mới.

Runbook demo: Operator được cấp quyền tra cứu Order/Saga/Attempt/Refund/Reservation và journal; đối chiếu đúng ID, owner, amount/currency, generation và dấu thời gian; ghi bằng chứng, lý do và kết quả, cảnh báo và chuyển cấp nếu chưa xác minh; chỉ xác nhận hoàn tất bằng bằng chứng đích. Không sửa tay trạng thái hoặc sinh Refund key mới. Quyền thao tác phục hồi cụ thể chuyển sang contract và thiết kế dữ liệu.
