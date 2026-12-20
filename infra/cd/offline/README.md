# Chuẩn bị artifact rehearsal offline · O10 #69

Inventory này phục vụ [runbook O09 #52](../../../docs/operations/local-runbook.md#chuẩn-bị-demo-offline) và [checklist H09 #66](../../../docs/demo/preflight-checklist.md). [CP1 #70](../README.md) vẫn kiểm ba backend. [Chuẩn bị release #123](../release/README.md) vẫn quản lý manifest, image publish/rollback đề xuất. Inventory offline không cấp quyền deploy, chạy full E2E hoặc kích hoạt publisher, dispatcher, Payment Attempt, CP2 hay CP4-B.

## Chốt revision và stage

1. Ghi full SHA của dev dùng đối chiếu trong `baseline`. Ghi full SHA được nhóm chọn và ID comment xác nhận trong `candidate.sha` và `candidate.source` (`github-issue-comment:ID`). Khi nhóm chưa chốt, điền revision chuẩn bị, giữ `source: null`. `kind: fixture` dùng cho mẫu/unit test; chỉ chuyển `observed` với số liệu thực.
2. Dùng checkout sạch tại candidate. Với mỗi JAR Order/Inventory/Payment, ghi đường dẫn chứa tên/version, SHA-256, revision đã build, và nguồn `actions:RUN/JOB` hoặc `local-build:FULL_SHA`. Validator từ chối ba JAR backend dùng chung đường dẫn sau resolve hoặc SHA-256 tính từ bytes thực tế. Kiểm log checkout, checksum và khả năng truy xuất JAR trước khi nhập. CI #70 kiểm JAR và dùng trong smoke; job xanh không thay cho file JAR có thể truy xuất. Inventory không tự tải GitHub provenance.
3. Với frontend, dùng build output thật theo [frontend README](../../../frontend/README.md) và lockfile từ revision đã chốt. Ghi mode intended REAL hoặc MOCK, rồi đối chiếu khi chạy #66. Mode không nằm trong checksum của static output. Checkout/status/retry mô phỏng vẫn là MOCK. Frontend không thuộc image backend CP1.
4. Chuẩn bị PostgreSQL, RabbitMQ và Python bootstrap đúng [Compose](../../../docker-compose.yml). Đối chiếu cặp repository Docker Hub chính thức và expected registry digest, OS/arch và metadata trên chính máy demo. Với PostgreSQL unpinned, đội cần lấy expected digest từ nguồn đã duyệt; tag và local image ID không thay thế registry digest. Không lấy fixture #123 làm nguồn digest.
5. Stage config, TLS cert/CA/key và seed thử bên ngoài repo. Mỗi đường dẫn trong inventory tương đối với staging root; giữ inventory thật ngoài Git. Chọn project cô lập và HTTPS loopback có port. Kiểm tra cert được trust, cấu hình endpoint và seed phù hợp theo #52. Công cụ chỉ xác nhận sự hiện diện, không đọc nội dung file config, TLS hoặc seed.
6. Dùng `prebuilt` nếu rehearsal chỉ chạy artifact có sẵn. Khi dùng `rebuild`, kê cache Maven/npm riêng và thực hiện offline build/test có bằng chứng trên máy được phép; thư mục cache tồn tại không chứng minh dependency closure. Kiểm versions JDK/Node/npm và Compose theo runbook trước khi chạy.

Dùng `sha256sum` cho JAR và lockfile. Frontend dùng hash UTF-8 của JSON compact chứa danh sách cặp đường dẫn tương đối POSIX và SHA-256 file, sắp theo đường dẫn. Có thể tính đúng thuật toán bằng helper kiểm tra:

```sh
PYTHONPATH=infra/cd/offline python3 -B -c 'from pathlib import Path; from verify_offline import tree_sha; import sys; print(tree_sha(Path(sys.argv[1])))' /path/to/stage/frontend-dist
```

## Kiểm và bàn giao

```sh
python3 -B infra/cd/offline/verify_offline.py /path/to/inventory.json --stage /path/to/stage
python3 -B infra/cd/offline/verify_offline.py /path/to/inventory.json --stage /path/to/stage --docker
python3 -B -m unittest discover -s infra/cd/offline -v
```

Mặc định chỉ đọc file, cả khi không có daemon. `--docker` truy vấn socket local bằng `info` và `image inspect`. Công cụ không tải image/dependency, không build, không khởi động Compose. `PASS`/exit 0 nghĩa là các kiểm tra inventory bắt buộc đã đạt theo đầu vào đã được đối chiếu; `FAIL`/1 nghĩa là cấu trúc sai hoặc có sai lệch; `BLOCKED`/2 nghĩa là thiếu đầu vào hoặc kiểm tra bắt buộc chưa thực hiện. `NOT_RUN` là chưa kiểm. Job runtime luôn `NOT_RUN` trong công cụ. Validator không xác thực comment xác nhận candidate hoặc log CI từ xa, nên người bàn giao phải đối chiếu link và revision đã khai trước khi dùng.

Lưu JSON với run ID, UTC, SHA, status, expected/actual, nguồn và blocker. Báo cáo chỉ in metadata đã lọc, không in đường dẫn stage, credential, log daemon thô hay nội dung secret. Giữ cache và artifact thật ngoài repo. Bàn giao #52 bảng artifact và phần còn thiếu; bàn giao #66 chỉ sau khi candidate, source, checksums, preload và config đã được xác minh. Dùng lệnh trong runbook `docker compose up -d --wait --pull never --no-build` chỉ trên project/máy được cấp, đúng Compose và env. Thu evidence health/rehearsal rồi dọn đúng tài nguyên thuộc project đã tạo. Giữ volume và cache ngoài project.

HP1/HP2 vẫn BLOCKED, CP4-B FROZEN. Checkpoint này hỗ trợ truy vết và tái lập theo NFR-08/11/13 và luồng bàn giao AC-11.4. Kiểm kê không chứng minh recovery SLA hoặc nghiệm thu NFR-04/AC-11.6.
