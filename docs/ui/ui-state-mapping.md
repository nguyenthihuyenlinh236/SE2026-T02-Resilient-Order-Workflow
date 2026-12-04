# Ánh xạ trạng thái backend → UI

Đây là quy tắc trình bày, không phải API enum mới. Order state, Saga state, Reservation state và Payment Attempt state là các trục riêng; không gộp thành một badge hoặc suy ra trục này từ trục khác.

## Order state

| Backend Order state | UI state | Nội dung người dùng nhìn thấy | Action được phép trên UI | Không được làm |
|---|---|---|---|---|
| `PENDING` | Đang được xử lý | Đơn hàng đã được tiếp nhận và đang xử lý | Tải lại/truy vấn; hiển thị retry CTA chỉ khi `canRetryPayment=true` | Không báo đã xác nhận chỉ vì Create trả 202 |
| `EXPIRING` | Đang xử lý hết hạn | Đơn hàng đang được xử lý hết hạn | Theo dõi GET | Không báo `EXPIRED`, thất bại, hoàn tiền xong; không tạo Attempt |
| `COMPENSATING` | Đang xử lý đơn | Hệ thống đang xử lý các bước cần thiết | Theo dõi GET | Không cho retry nghiệp vụ; không hiển thị terminal |
| `COMPENSATION_FAILED` | Cần hỗ trợ | Việc xử lý đơn chưa hoàn tất, cần được hỗ trợ | Xem chi tiết/thông tin hỗ trợ đã có | Không tạo Attempt; không nói FAILED/EXPIRED nếu Order chưa terminal |
| `CONFIRMED` | Đã xác nhận | Đơn hàng đã được xác nhận | Xem chi tiết | Không mở lại checkout/payment |
| `FAILED` | Không thể hoàn tất | Đơn hàng không thể hoàn tất (reason chỉ khi đã duyệt) | Xem kết quả đã xác minh | Không kết luận từ timeout; không tự mở lại retry |
| `EXPIRED` | Đã hết hạn | Đơn hàng đã hết hạn | Xem chi tiết | Không quay lại luồng xử lý; refund muộn không đổi Order state |

`PENDING` là trạng thái Order; Payment `UNKNOWN`/`IN_PROGRESS` có thể tồn tại trong lúc Order vẫn PENDING. Luôn dùng response hiện hành và field trục tương ứng.

## Payment Attempt state

| Backend Attempt/payment state | UI state | Nội dung người dùng nhìn thấy | Action được phép | Retry rule |
|---|---|---|---|---|
| `NOT_STARTED` | Chưa bắt đầu/đang chờ xử lý | Chưa có kết quả thanh toán cuối | Theo dõi Order | Không hiển thị retry nếu `canRetryPayment` không true |
| `IN_PROGRESS` | Đang xử lý thanh toán | Thanh toán đang được xử lý | GET trạng thái | Không tạo Attempt mới |
| `UNKNOWN` | Chưa xác định kết quả | Chưa xác định được kết quả thanh toán, vui lòng chờ | GET trạng thái | Tuyệt đối không retry nghiệp vụ; không báo FAILED/SUCCEEDED |
| `FAILED` (final, no-debit đã xác minh) | Không thành công; có thể thử lại nếu được phép | Chỉ dùng reason thân thiện đã được duyệt | CTA khi `canRetryPayment=true` | FAILED tự nó không cấp quyền; backend kiểm tra lại |
| `SUCCEEDED` | Thanh toán đã được xác minh | Hiển thị như dữ liệu payment, không khẳng định Order thành công | Theo dõi Order | Không retry; chỉ Order `CONFIRMED` là đơn đã xác nhận |

Attempt trước đã final không bị ghi đè. `attempts[]` là lịch sử; quyền hiện tại đến từ `canRetryPayment` của response Order hiện hành. `retryable` trên một Attempt lịch sử không thay thế cờ hiện hành.

## Reservation / tồn kho

| Backend Reservation state | UI presentation | Action/guard |
|---|---|---|
| Chưa xác minh / request chưa rõ | Đang xác minh khả năng giữ hàng | Không báo hết hàng hoặc đã giữ; theo dõi Order |
| `RESERVED` | Đã giữ hàng cho đơn (chỉ khi field hiện hành trả về) | Chưa đồng nghĩa Order CONFIRMED; cho phép backend xét retry nếu các guard khác đạt |
| `COMMITTED` | Hàng đã được cam kết cho đơn | Hiển thị trong chi tiết khi phù hợp; không suy Order terminal chỉ từ Reservation |
| `RELEASED` / `REJECTED` | Hàng không còn được giữ / không thể giữ (reason đã duyệt) | Không cho retry payment dựa vào Reservation này |

## Retry eligibility và request semantics

Nút `Thử thanh toán lại` chỉ xuất hiện khi GET Order trả `canRetryPayment=true`. Backend là authority cuối; UI không mô phỏng eligibility bằng logic tự tính từ các status.

Theo contract, retry nghiệp vụ mới cần: principal đã xác thực là owner; Order `PENDING`; còn trước `expireAt` theo DB clock; Reservation `RESERVED` và còn được bảo vệ; Attempt cuối đã xác minh FAILED/no-debit/retryable; không có intent Capture đang mở hoặc debit thành công; `consentReference` đúng. `UNKNOWN`, `IN_PROGRESS`, Attempt đã được cấp quyền gửi nhưng chưa rõ, `COMPENSATING`, `EXPIRING`, terminal Order, hết TTL, owner sai hoặc consent sai đều chặn Attempt mới.

| Tình huống | Idempotency key |
|---|---|
| Retry kỹ thuật cùng một POST Create / POST Attempt sau timeout hoặc mất response | Dùng lại key ban đầu của request đó; giữ nguyên payload |
| Khách chủ động yêu cầu một Attempt mới sau khi GET cho phép | Key mới cho Attempt nghiệp vụ mới; gửi `consentReference` đã cấp, không gửi amount |
| Polling/tải lại status | GET không có Idempotency-Key, không tạo effect |
| Double-click/race hai request mới | Disable UI ngay; backend serialize và chỉ cấp tối đa một Attempt; request thua tải lại GET |

## Session và pending request

`principalId` lấy từ `GET /api/v1/auth/me`, không lấy từ form hoặc Order ID do client tự khai. Pending context của một POST chỉ ràng buộc `principalId`, operation, Idempotency-Key và payload ban đầu; CSRF token không nằm trong context này.

| Tình huống | UI state / hành động | Identity, key và giới hạn |
|---|---|---|
| Trước login | Lấy CSRF bootstrap bằng `GET /api/v1/auth/csrf`, rồi mới gửi login | Không hiển thị/log/đưa token vào URL; nếu không lấy được token thì không POST |
| Login trả 204 | Server rotate session/CSRF; lấy CSRF mới rồi `GET /api/v1/auth/me` | Không mở POST Create/Attempt/Logout trước token mới; principal hiện hành lấy từ `/auth/me` |
| POST Create/Attempt timeout, mất response hoặc 5xx | Giữ request ở trạng thái chưa rõ, không báo thất bại | Giữ principal gốc, operation, key và payload; transport retry dùng đúng key/payload, không tạo key khác |
| Session hết hạn khi request còn pending | Khóa pending, ẩn Order data và yêu cầu đăng nhập | Session hết hạn không chứng minh POST thất bại; không replay trước khi xác minh lại principal |
| Đăng nhập lại đúng principal gốc | Mở recovery trong cùng identity; GET Order nếu đã biết ID hoặc replay POST được contract cho phép | Replay Create/Attempt giữ nguyên key/payload; POST dùng CSRF mới |
| Principal hiện tại khác principal gốc (ví dụ A gửi, B đăng nhập) | Cô lập pending của A và xóa/ẩn dữ liệu A khỏi màn hình; B bắt đầu state riêng | Không gửi POST, không GET Order A bằng session B, không hiển thị snapshot A, không chuyển key/request sang B |
| GET trạng thái Order | Chỉ truy vấn khi principal hiện tại đã được xác thực là owner hoặc có quyền contract cấp | GET không dùng Idempotency-Key và không tạo effect; 401 ẩn dữ liệu, 403 không lặp login để vượt quyền |
| New business Attempt | Chỉ mở khi GET hiện hành trả `canRetryPayment=true` | Đây là tác dụng mới với key mới; không dùng key mới để thay thế pending Attempt chưa rõ |

## Terminal và non-terminal

- Terminal Order: `CONFIRMED`, `FAILED`, `EXPIRED`; bất biến. Chỉ hiển thị kết luận sau khi API trả state đã xác minh.
- Non-terminal Order: `PENDING`, `EXPIRING`, `COMPENSATING`, `COMPENSATION_FAILED`. `COMPENSATION_FAILED` cần trợ giúp nhưng không phải trạng thái Order terminal.
- Payment `UNKNOWN`/`IN_PROGRESS` không tương đương FAILED/SUCCEEDED; HTTP timeout, 5xx, thời gian chờ lâu hoặc GET 404 không chứng minh no-effect.
- Order `CONFIRMED` đòi hỏi backend đã xác minh Capture và Commit trước TTL. UI không tự phân xử DB clock.
- Notification success/failure không thay đổi Order state.

## Nội dung an toàn cho khách

Chỉ hiển thị mã Order/Attempt, snapshot giá backend, thời điểm, status và reasonCode đã được ánh xạ/duyệt. Không hiển thị claim/fencing token, generation, ledger/balance, payload hash, service credential, nội dung thô của exception, internal reason chưa duyệt hoặc dữ liệu Order của người khác.

| Response đã xác minh | Wording UI đề xuất | Điều kiện và giới hạn |
|---|---|---|
| Reservation `REJECTED` với reason đã được owner xác nhận là không đủ hàng | “Sản phẩm hiện không đủ số lượng để đặt.” | Chỉ hiện sau khi Order API phản ánh kết quả; không suy từ Catalog availability. Tên enum reason chưa được chốt ở public UI contract. |
| Attempt `FAILED` cuối, no-debit và `canRetryPayment=true` | “Thanh toán chưa hoàn tất. Bạn có thể thử lại.” | Chỉ hiện khi backend cấp quyền retry; không nói đã thu tiền hoặc hiển thị CTA từ reasonCode đơn lẻ. |
| Attempt `UNKNOWN` | “Chưa xác định được kết quả thanh toán. Vui lòng chờ.” | Không kèm chi tiết reason nội bộ; không có nút retry nghiệp vụ. |
| Attempt `IN_PROGRESS` | “Thanh toán đang được xử lý.” | Không kết luận thành công/thất bại; không có nút retry nghiệp vụ. |
| Order `COMPENSATION_FAILED` | “Việc xử lý đơn chưa hoàn tất. Vui lòng liên hệ hỗ trợ.” | Chỉ khi Order state đúng; không hiển thị reason nội bộ, không tạo Attempt mới. |
| `reasonCode`/`retryReason` chưa có mapping được duyệt | “Chưa thể cập nhật kết quả lúc này. Vui lòng kiểm tra lại sau.” | Fallback an toàn; không render enum thô. Cần chủ sở hữu Issue #26, Issue #45 và đại diện Inventory/Payment duyệt bảng code → câu chữ trước triển khai. |

Các câu trên là đề xuất nội dung giao diện, không phải chuỗi response hoặc enum contract mới. Bảng mapping cụ thể giữa mọi `reasonCode`/`retryReason` và tiếng Việt vẫn **NEEDS OWNER CONFIRMATION**.
