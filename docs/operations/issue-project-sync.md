# APP-08 Implementation Tracker · P1 ngoại tuyến

[Issue #79](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/79) quy định luồng một chiều từ nhãn trạng thái Issue sang trường Status của Project V2 số 2 thuộc `nguyenthihuyenlinh236`. P1 chỉ dùng dữ liệu giả lập. Chưa có kết nối REST hay GraphQL, không cần token và không được bật đồng bộ thật.

## Chạy lại từ gốc repository

Dùng Python 3.10 trở lên và thư viện chuẩn. Không cần Maven, Docker hoặc thiết lập biến môi trường.

```bash
d=.github/scripts/project-sync
python3 -B -m unittest discover -s "$d" -v
python3 -B "$d/sync.py" "$d/demo.json"
python3 -B "$d/sync.py" "$d/demo.json" --action closed
python3 -B "$d/sync.py" "$d/demo.json" --simulate
```

Hai lượt đầu sau test trả `would-update × 1`. Sự kiện closed đến muộn vẫn đọc Issue mẫu đang mở và có nhãn ready. Lượt cuối trả `simulated × 1`. Mọi thay đổi chỉ tồn tại trong bộ nhớ của lần chạy đó. Không ghi lại file. Không cung cấp dữ liệu thật hay bí mật cho fixture.

## Quy tắc

Project ID `PVT_kwHOD-KHZM4BudVc`. Trường Status kiểu single select có ID `PVTSSF_lAHOD-KHZM4BudVczhshvrM`. Xác minh owner, số, ID, kiểu trường và tập option trên từng trang.

| Trạng thái Issue hiện tại | Status | ID |
|---|---|---|
| Open, không có nhãn status | Backlog | `796abade` |
| Open, `status:ready` | Ready | `e4ed5b78` |
| Open, `status:in-progress` | In Progress | `47fc9ee4` |
| Open, `status:blocked` | Blocked | `be412779` |
| Open, `status:review` | Review | `24c3b05e` |
| Open, `status:integrating` | Integrating | `6dadeb02` |
| Closed, completed | Done | `98236657` |

Nhiều nhãn status hoặc nhãn status lạ làm dừng xử lý, kể cả khi đã đóng. Closed với lý do `duplicate` hoặc `not_planned` chỉ ghi `skipped-policy`, chờ chốt chính sách. Lý do đóng không rõ trả lỗi. Không tạo option, thêm item, bỏ archive, sửa Issue, PR hoặc draft.

## Dữ liệu và đối soát

- Sao chép demo.json ra thư mục tạm để thử. `issues` mô phỏng REST GET Issue theo số, gồm danh sách nhãn hiện tại đầy đủ. `pages` mô phỏng các trang GraphQL của Project, bắt đầu với `after: null`. Khi hasNextPage là true, trang sau phải có after bằng endCursor. Dùng `fieldValueByName: null` cho Status trống.
- Nếu có `event` trong JSON, truyền action, repository.full_name và issue.number. Chỉ dùng định danh sự kiện để tìm Issue. Cờ `--action` tự dựng sự kiện cho Issue mẫu đầu tiên khi chưa có event. Không có event hoặc cờ này thì đối soát toàn bộ item hợp lệ.
- Chỉ xét Issue chưa archive của đúng repository, duy nhất theo số. Duyệt hết trang trước khi sửa. Bỏ qua PR, draft, item mất nội dung, repo khác và item archive. Sự kiện thiếu item hợp lệ trả `missing`. Status đã đúng trả `unchanged`.
- Chỉ mô phỏng `updateProjectV2ItemFieldValue` cho Status. Mỗi lần đọc hoặc ghi thử tối đa ba lần với lỗi kết nối, timeout, HTTP 429 hoặc 5xx. Mất phản hồi ghi phải đọc lại. Nếu đã đúng, trả `confirmed`. Nếu giá trị cũ còn nguyên trên cùng item, đọc lại Issue trước lần thử tiếp. Dừng nếu đọc lại thất bại, item đổi hoặc biến mất, giá trị khác dự kiến, lỗi quyền hay lỗi GraphQL. Không tự đảo thay đổi trước đó. Sửa fixture rồi chạy đối soát để kiểm tra lại.
- Job Summary chỉ ghi mã cố định và số lượng. Mã thoát 1 báo lỗi. Không đưa response, nhãn, thông tin xác thực hoặc nội dung Issue vào log.

## Workflow và giới hạn

Workflow kiểm thử PR vào dev khi đổi file P1. Các sự kiện opened, labeled, unlabeled, reopened, closed chỉ truyền loại hành động vào demo. Lịch phút 17 mỗi giờ UTC và workflow_dispatch mặc định dry-run đều đối soát dữ liệu mẫu. Chọn dry_run=false làm job thất bại an toàn. Concurrency gom theo số PR, Issue hoặc nhóm đối soát. Sự kiện có thể bị thay thế khi chờ, vì vậy cần đọc trạng thái mới nhất và đối soát định kỳ cả khi automation liên kết PR làm lệch Status.

Job offline chỉ có contents:read và checkout không lưu credential. Job project bị khóa cứng bằng false, giới hạn repo, default branch dev, ref dev và cờ bật riêng. Job không có token, chỉ có lệnh từ chối. Thay đổi cấu hình không thể bật P1. Không tạo secret hoặc variable. Để dừng thử nghiệm, vô hiệu hóa workflow theo quy trình quản trị hoặc revert PR sau phê duyệt. Không có dữ liệu Project thật cần hoàn tác.

P2 đọc thật, P3 ghi cách ly và P4 kích hoạt cần từng quyết định riêng. Trước khi ghi phải xác nhận Auto-close OFF, Item closed chỉ cho PR, giữ automation liên kết PR, chốt chính sách duplicate/not_planned, kiểm quyền tối thiểu và kiểm chứng retry theo rate limit thật. Chưa có bằng chứng API hay đồng bộ thực tế. HP1/HP2 BLOCKED, CP4-B FROZEN.
