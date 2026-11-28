# 09. State Machine – Resilient Order Workflow

Order/Saga, Payment và Inventory sở hữu trạng thái ở các DB riêng. Các bảng là thiết kế theo [BA](../requirements/README.md). Mọi guard đọc từ dữ liệu đã lưu, không dựa trên chỉ một phản hồi HTTP. [17](17-saga-persistence-and-recovery.md) định nghĩa clock, khóa, intent, generation và phục hồi; [10](10-saga-workflow-and-compensation.md) định nghĩa thứ tự Commit trước Confirm.

## Order

Trạng thái cuối CONFIRMED, FAILED, EXPIRED bất biến. Khi cập nhật lần đầu, ghi đúng một terminal event trong cùng transaction với Order; ràng buộc một terminal event logic theo Order và eventId ổn định. Saga và Outbox có vòng đời riêng.

| ID | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| T-00 | Chưa tồn tại | PENDING | Create | Principal, consent, payload hợp lệ; replay key mới | Order/Saga và snapshot tiếp nhận cùng tx | Lên lịch Reserve | Replay cùng key, đọc hiện trạng bằng GET | Tạo Order/Saga thứ hai khi replay |
| T-01 | PENDING | CONFIRMED | Bằng chứng Capture và Commit | DB clock trước hạn; SUCCEEDED đúng snapshot; COMMITTED đúng Order; không còn quyền bù trừ | Khóa Order, terminal + OrderConfirmed cùng tx | Publisher xử lý Outbox sau commit | Đọc snapshot hoặc tiếp tục nghĩa vụ còn lại | Confirm tại/sau hạn hoặc khi còn RESERVED |
| T-02 | PENDING | COMPENSATING | Reserve bị từ chối | REJECTED đã xác minh, nhánh đủ điều kiện thắng | Claim nhánh, đóng cấp quyền tiến | Lên lịch xử lý nghĩa vụ | Dùng journal/guard | Capture mới sau claim |
| T-03 | PENDING | COMPENSATING | Capture hoặc Commit không thể tiếp tục | Kết quả cuối và guard nghiệp vụ; không áp dụng nếu Capture được thử lại còn hạn | Claim nhánh, đóng cấp quyền tiến | Xác minh intent, bù trừ khi đủ guard | Tiếp tục theo nhánh thắng | Timeout tự biến thành FAILED |
| T-04 | PENDING | EXPIRING | TTL | Clock tại/sau hạn, Capture khác UNKNOWN; IN_PROGRESS cho claim | Claim, generation và đóng cấp lệnh tiến | Đối soát/closure; chưa cấp bù trừ nếu Capture chưa rõ | Takeover cùng nhánh | Claim khi UNKNOWN hoặc terminal |
| T-05 | COMPENSATING | FAILED | Bù trừ xong | Không intent Capture có thể tạo tác dụng; Refund và tồn kho an toàn; đủ Cancel guard | Terminal + OrderFailed | Event sau commit | Replay terminal | Chốt khi COMMITTED trái phép hoặc còn nghĩa vụ |
| T-06 | COMPENSATING | COMPENSATION_FAILED | Lỗi bù trừ cần phục hồi | Lỗi tạm thời vượt ngưỡng hoặc lỗi cuối cần theo dõi riêng | Lưu lỗi và lịch/hướng xử lý | Cảnh báo | Retry chỉ khi đủ điều kiện | Áp transition này cho EXPIRING |
| T-07 | COMPENSATION_FAILED | COMPENSATING | Tiếp tục được phép | Đến lịch lỗi tạm thời hoặc Operator có bằng chứng theo Runbook | Claim hợp lệ, lưu audit | Tiếp tục cùng nghĩa vụ/key | Replay kết quả | Tự sinh Refund key mới |
| T-08 | EXPIRING | EXPIRED | Nghĩa vụ hoàn tất | Claim hợp lệ; Capture/Refund đã rõ; tồn kho an toàn, guard/hoàn tác và Refund đủ | Terminal + OrderExpired | Event sau commit | Replay terminal | Chốt khi Capture/Commit hoặc Refund chưa rõ |
| T-09 | PENDING | PENDING | Capture FAILED được thử lại hoặc đang đối soát | FAILED phải đã xác minh không thu để cho lần mới; UNKNOWN/IN_PROGRESS chặn lần mới | Lưu Attempt và quyền thử lại/lịch | Hiển thị đúng hiện trạng | Không gia hạn TTL | Tự tạo Attempt nghiệp vụ mới |

## Saga

RUNNING, RECONCILING, RECONCILIATION_REQUIRED, COMPENSATING, COMPENSATION_FAILED, COMPLETED lưu cạnh trường branch. Các trạng thái lỗi không xóa thông tin FAILURE/EXPIRY/LATE_REFUND. Trạng thái theo dõi có thể đổi dù Order terminal.

| ID | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| S-01 | RUNNING | RECONCILING | Command chưa rõ | Đúng intent, chưa có kết quả cuối | Lưu operation và lịch | Query đúng owner | Kế thừa lịch | Gửi key mới vì timeout |
| S-02 | RUNNING | COMPENSATING | Nhánh bù trừ thắng | Claim Order hợp lệ | Lưu branch | Chuẩn bị closure | Phục hồi branch | Bù trừ trước guard |
| S-03 | RECONCILING | RUNNING | Đã xác minh | Tiếp tục luồng chính hợp lệ | Ghi kết quả | Dẫn tới bước còn thiếu | Dùng bằng chứng lưu | Tạo Capture sau query SUCCEEDED |
| S-04 | RECONCILING | COMPENSATING | Kết quả cần bù trừ | Nhánh hợp lệ | Ghi kết quả và branch | Đối soát nghĩa vụ còn lại | Tiếp tục theo branch | Ghi đè terminal |
| S-05 | RECONCILING | RECONCILIATION_REQUIRED | Cạn lịch | Kết quả chưa rõ | Lưu lịch nền và audit | Cảnh báo | Query nền | Coi đã thất bại |
| S-06 | RECONCILIATION_REQUIRED | RECONCILING | Lịch nền hoặc bằng chứng mới | Operation còn đối soát được | Lưu lần query | Query đúng operation | Giữ lịch | Retry Refund FAILED cuối |
| S-07 | COMPENSATING | COMPENSATION_FAILED | Lỗi tạm thời quá ngưỡng | Chứng cứ lỗi và nghĩa vụ chưa xong | Ghi lỗi/lịch | Cảnh báo | Lỗi tạm thời retry nền | Đổi branch |
| S-08 | COMPENSATION_FAILED | COMPENSATING | Đủ điều kiện tiếp tục | Claim và chứng cứ hợp lệ | Lưu chủ sở hữu | Tiếp tục đúng key | Đối soát trước gửi | Đổi key né replay |
| S-09 | COMPENSATING | RECONCILING | Timeout bù trừ | Có intent chưa rõ | Ghi lịch theo operation | Query | Quay về branch cũ khi đủ bằng chứng | Tự chốt |
| S-10 | COMPENSATING | COMPLETED | Chốt nhánh hoặc đã hoàn Refund muộn | Tất cả nghĩa vụ đã xác minh | Ghi kết quả cùng terminal nếu terminal mới | Event chỉ nếu Order vừa terminal | Replay | Lặp OrderExpired |
| S-11 | COMPLETED | COMPENSATING | Capture muộn | Order EXPIRED, Refund muộn chưa hoàn tất | Ghi nghĩa vụ duy nhất, branch LATE_REFUND | Chỉ Refund | Replay cùng nghĩa vụ | Mở lại FAILED, Reserve/Capture |
| S-12 | RUNNING | COMPLETED | Order đã CONFIRMED | Commit và mọi nghĩa vụ Saga đã xác minh | Hoàn tất cùng T-01 nếu đã đủ, hoặc cập nhật sau | Outbox/Notification xử lý riêng | Kiểm nghĩa vụ mở sau restart | Hoàn tất vì chỉ thấy CONFIRMED |
| S-13 | COMPENSATING | RECONCILIATION_REQUIRED | Refund FAILED đã xác minh | Kết quả bền vững, đúng Capture | Audit và giữ nghĩa vụ | Cảnh báo Operator | Runbook | Retry tự động hoặc key v2 |

## Attempt và Refund

Payment là chủ kết quả. NOT_STARTED là chưa có tác dụng đã xác minh bắt đầu; đối với bên gọi, intent dispatch chưa rõ có thể che một Capture đã thu. IN_PROGRESS có bằng chứng đang xử lý; UNKNOWN là thiếu bằng chứng xác định ở bên gọi. FAILED và SUCCEEDED là kết quả cuối bất biến theo operation. Tombstone no-effect là bằng chứng đóng quyền, được ghi riêng hoặc như kết quả cuối không thu đã phân loại; không biến timeout thành lỗi có thể thử lại.

| Owner / operation | From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|---|
| Payment / Capture | NOT_STARTED | IN_PROGRESS hoặc kết quả cuối | Nhận dispatch | Nghĩa vụ lock, Attempt/key đúng, chưa tombstone, gate hợp lệ | Journal và debit mock/kết quả nguyên tử nếu hoàn tất ngay | Thu tối đa một lần cấp Order | Query/replay theo Attempt | Bỏ qua con trỏ thành công hoặc sửa FAILED đã lưu |
| Order / Capture hoặc Refund | NOT_STARTED hoặc IN_PROGRESS | UNKNOWN | Mất phản hồi sau có quyền gửi | Không có snapshot cuối | Lưu chưa rõ/lịch, giữ identity | Query hoặc closure đúng operation | Giữ lịch và branch | Diễn giải 404 là không tác dụng |
| Payment / Capture hoặc Refund | IN_PROGRESS | FAILED hoặc SUCCEEDED | Bằng chứng cuối | Cùng operation, không ghi đè terminal | Ghi kết quả và ledger trong tx mock | Xác nhận tác dụng tương ứng | Replay snapshot | Tác dụng mới khi replay |
| Order / Capture hoặc Refund | UNKNOWN hoặc IN_PROGRESS | IN_PROGRESS, FAILED hoặc SUCCEEDED | Query được chứng cứ | Kiểm model operation, ID, amount/currency và claim | Ghi chứng cứ đã xác minh | Capture SUCCEEDED dẫn nhánh; Refund SUCCEEDED chỉ đóng nghĩa vụ | Đọc lại snapshot | Refund SUCCEEDED kích hoạt Capture |
| Payment / Refund | NOT_STARTED | IN_PROGRESS hoặc kết quả cuối | Nhận lệnh Refund | Đúng Capture thành công, toàn phần, một nghĩa vụ, branch đúng | Khóa nghĩa vụ, journal và credit mock/kết quả cùng tx nếu hoàn tất ngay | Refund tối đa một lần | Truy vấn Refund độc lập | Refund chưa xác minh Capture hoặc tái sinh key |

## Reservation

| From | To | Trigger | Guard | Transaction cục bộ Inventory | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|
| Chưa giữ | RESERVED / REJECTED | Reserve | Lock Order và tồn, gate đúng, không Cancel guard | Guard/snapshot và giữ số lượng nguyên tử | Giữ đúng lượng hoặc từ chối | Query/replay | Reserve đến sau guard |
| Chưa giữ | Chưa giữ | Cancel | Nhánh cho phép và lệnh xác minh được | Ghi guard và snapshot | Chặn Reserve muộn | Replay guard | Trả tồn khi chưa giữ |
| RESERVED | COMMITTED | Commit | Intent và gate còn quyền; đúng reservation | Stock/journal áp dụng đúng một lần | Chuyển từ lượng giữ sang bán, khả dụng không tăng | Query / replay | Commit nếu Release/Cancel đã thắng |
| RESERVED | RELEASED | Release hoặc Cancel | Đúng nhánh, chứng cứ Capture đủ, đúng lượng | Stock/journal, guard khi cần | Trả lượng giữ đúng một lần | Query/replay | Trả tồn của đơn khác |
| COMMITTED | RELEASED | Hoàn tác riêng | Branch đã đóng Confirm, đúng Commit được xác minh | Cùng khóa, đảo tác dụng đúng một lần, lưu guard và audit | Trả lượng cam kết hợp lệ | Query/replay | Release/Cancel thường, hoàn tác cho CONFIRMED |

## Command execution và Outbox

| From | To | Trigger | Guard | Transaction cục bộ | Tác dụng | Phục hồi | Cấm |
|---|---|---|---|---|---|---|---|
| Chưa cấp | Intent đã lưu | Xét quyền | Branch, clock, claim và snapshot hợp lệ | Ghi intent ở Order | Chưa gửi | Đọc lại intent | Gửi trước commit |
| Intent đã lưu | Có quyền dispatch, chưa rõ đã gửi | Worker được cấp quyền | Kiểm clock/claim dưới khóa Order | Ghi quyền gửi | HTTP sau commit, đích kiểm quyền | Query/closure nếu tác dụng chưa rõ | Coi thiếu trace là chưa gửi |
| Có quyền gửi | Đã gửi/chưa rõ | Gửi hoặc timeout | Đúng key và operation | Lưu trace/lịch | Query hoặc retry hợp lệ | Đối chiếu journal | Stale worker ghi đè |
| Có thể đã gửi | Đã xác minh hoặc đã chặn | Kết quả/closure | Chứng cứ đích authoritative hoặc intent chưa từng có quyền gửi | Journal/tombstone tại đích; lưu evidence riêng tại Order | Tiếp tục hoặc chốt nếu đủ guard | Replay | Chốt từ 404 |
| Outbox chưa xác nhận | Đã xác nhận phát | Broker confirm | Không bị return, claim publisher đúng | Cập nhật cùng eventId | Có thể redelivery | Inbox chống trùng, commit Task trước ACK | Event mới khi retry |

## Truy vết các ca SM

| Case | Kiểm chứng |
|---|---|
| SM-01, SM-08, SM-21, SM-25 | AC-03.1, AC-03.2 và AC-10.3 |
| SM-02, SM-09, SM-22 | AC-02.2, AC-02.3, AC-06.2 |
| SM-03, SM-04, SM-05, SM-17 | AC-04.1, AC-05.1, AC-05.4, AC-10.2 |
| SM-06, SM-07, SM-14, SM-15, SM-18 | AC-06.1, AC-06.4, AC-09.2 |
| SM-10, SM-11, SM-12, SM-13, SM-16, SM-19, SM-26 | AC-04.2, AC-06.3, AC-07.1, AC-07.2, AC-07.4 |
| SM-20, SM-23, SM-24 | AC-07.3, AC-08.2, AC-08.3 |
