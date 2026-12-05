# Backend Delivery — APP-08 (checkpoint 1, #69)

## Phạm vi

Giữ nguyên Maven CI hiện tại. Workflow Backend Delivery kiểm thử và đóng gói ba backend đang tồn tại: Order, Inventory, Payment. Không thay nghiệp vụ, migration, topology hoặc Compose gốc (#62). Chưa có Notification/Frontend trong phạm vi checkpoint này. Không triển khai tới máy cá nhân, VPS hoặc production. Môi trường Compose trên GitHub-hosted runner là môi trường kiểm thử tạm thời, không phải staging hoạt động lâu dài.

## Pipeline

- Pull request vào dev khi có thay đổi backend/hạ tầng: Maven clean verify → kiểm JAR executable → Docker build non-root → Compose với PostgreSQL/RabbitMQ thật → kiểm HTTP health UP từng service → thu dọn project CI. Không đăng nhập/push GHCR từ PR. Maven CI cũ vẫn là check độc lập; workflow mới chạy lại verify để đóng gói đúng JAR vừa kiểm thử.
- Push vào dev với thay đổi thuộc phạm vi workflow: kiểm tra ba file thiết kế đã có mặt (chỉ là guard tối thiểu; reviewer vẫn phải xác minh G0), chạy lại toàn bộ verify/smoke trên SHA mới, sau đó push đúng các image đã smoke vào GHCR. Quyền packages: write chỉ ở job push dev; token GitHub cấp tự động. Không commit token/credential.
- Image: ghcr.io/<owner>/<repo-lowercase>-<service>:<full-commit-sha>. Không dùng latest. SHA tag là nhãn version, không phải cam kết bất biến của registry; digest trong job summary mới là định danh nội dung. Chỉ coi bộ release hoàn thành khi cả ba push thành công; nếu push giữa chừng fail có thể còn image riêng lẻ, không coi đó là release hoàn chỉnh.
- Base runtime Java 17 và image hạ tầng theo tag đang dùng; chưa pin digest tất cả dependency, nên không tuyên bố build bit-for-bit reproducible. Kiểm tra quyền package/visibility theo chính sách nhóm, không đổi package thành public chỉ để pull.

## Cách xem kết quả

Mở Actions → Backend Delivery → run theo commit. PR có job pr-smoke; sau merge dev có dev-delivery. Nếu fail thì xem bước Maven/build/Compose/health/publish. Script in logs Compose giới hạn khi lỗi và chỉ xóa container/volume project CI có tên app08-cd-<run-id>-<attempt>. Không chạy script CI này trên máy chứa dữ liệu dự án. Kiểm tra log không có secret trước khi chia sẻ.

Health UP xác nhận ứng dụng khởi động và health indicators hiện tại; không chứng minh HP1, HP2, security, reliability, compensation hoặc recovery đã nghiệm thu. Không ghi đè test/guard để làm smoke xanh.

## Chạy bản đã publish trên máy demo (PowerShell)

Điều kiện: Docker Desktop, quyền đọc package GHCR, checkout đúng release và cấu hình local. Chọn một SHA đã có manifest đủ ba image trong Actions. Dùng credential do nhóm cấp nếu package private; không đưa PAT vào command history hoặc Git. Giữ nguyên dữ liệu local, kiểm tra cổng và backup trước thay đổi.

```powershell
$env:CD_IMAGE_PREFIX = "ghcr.io/nguyenthihuyenlinh236/se2026-t02-resilient-order-workflow"
$env:CD_IMAGE_TAG = "<full-commit-sha>"
docker compose -p app08-demo -f docker-compose.yml -f infra/cd/compose.backend.yml pull order-service inventory-service payment-service
docker compose -p app08-demo -f docker-compose.yml -f infra/cd/compose.backend.yml up -d --wait
docker compose -p app08-demo -f docker-compose.yml -f infra/cd/compose.backend.yml ps
Invoke-RestMethod http://127.0.0.1:8081/actuator/health
Invoke-RestMethod http://127.0.0.1:8082/actuator/health
Invoke-RestMethod http://127.0.0.1:8083/actuator/health
```

Overlay kết nối qua tên service trong Compose, dùng PostgreSQL 5432 và RabbitMQ 5672 nội bộ; host port có thể cấu hình. Chỉ bind localhost. Cấu hình credentials phải đồng nhất với Compose gốc và volume đã tạo. Không dùng cấu hình demo cho production. Chọn project riêng để tránh ảnh hưởng project khác; nếu cổng đã dùng, kiểm tra và chỉnh port trước khi chạy.

## Rollback và giới hạn

Ghi SHA/digest release hiện tại, kiểm tra schema/migration tương thích với phiên bản cũ, backup DB/volume và thống nhất với owner schema trước khi rollback. Nếu tương thích, dùng cùng project/config, chọn SHA cũ có đủ image, pull và up lại ba service; kiểm health và test nghiệp vụ thích hợp. Nếu migration không tương thích, dừng và làm recovery plan theo runbook; không sửa checksum, không tự revert schema, không xóa volume để né lỗi. Không có rollback production tự động.

## Checkpoint 2 (#69)

Sau bàn giao #45, #62, #64/#65, #61: mở rộng pipeline cho Notification/Frontend, phối hợp owner cập nhật overlay/config và smoke, xác minh HP1/HP2 theo #32/#33; bổ sung version/digest và evidence vào #52/#66. Không tự mở rộng API, DB, business rule hoặc topology. G0 phải đạt trước merge implementation. Không đóng #69 khi mới xong checkpoint 1.
