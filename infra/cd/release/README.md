# Chuẩn bị release backend CP1 · #69

| Trạng thái | Phạm vi |
|---|---|
| IMPLEMENTED AND VERIFIED | Nền #70 chạy Maven, đóng gói tested JAR bằng Java 17 non-root, kiểm HTTP health và dọn stack tạm trong PR CI. |
| OFFLINE VALIDATED | Template inert, schema, fixture tổng hợp và validator cấu trúc/nhất quán. |
| PROPOSED / NOT EXECUTED | Phát hành theo SHA và digest, pull/run, xác minh phiên bản và rollback. |
| BLOCKED / REQUIRES LEADER APPROVAL | Registry write, publish, triển khai, rollback thật và kích hoạt workflow. |

Chỉ áp dụng cho Order, Inventory và Payment. [CP1 #70](../README.md) sở hữu
verify/build/smoke. Giữ nguyên Compose/provision của #62. Phối hợp với #52
về runbook local và incident escalation. #32/#33 bổ sung bằng chứng kiểm thử,
#66 bổ sung evidence demo. Health smoke CP1 chưa nghiệm thu HP1/HP2.
Notification, Frontend và full-stack thuộc checkpoint sau.

## Điều kiện chuẩn bị

- Chốt full SHA thực tế đã tích hợp trên `dev` cùng run CI, JAR checksum và
  owner phê duyệt. Đối chiếu SHA checkout với SHA đã chốt trước khi build.
- Dùng runner tạm, JDK 17, Docker/Compose và PostgreSQL/RabbitMQ theo interface
  #62. Giữ database/broker trên mạng dự án, các HTTP health endpoint của ba
  service qua loopback. Dùng quyền đọc repo mặc định.
- Trước mọi rollout hoặc rollback, owner DB kiểm lịch sử Flyway, khả năng
  tương thích của binary với schema hiện hành, bản backup và quy trình
  phục hồi đã kiểm chứng. Ghi mã evidence tương thích vào manifest.
- Credential dùng theo môi trường, cấp qua kênh được duyệt. PR không tin cậy
  không nhận secret. Lọc log và evidence, không đưa credential vào image.

## Release đề xuất

1. Checkout detached đúng SHA đã tích hợp. Dùng
   `bash infra/cd/verify-backend.sh` trên runner tạm để chạy
   `mvn -B clean verify`, kiểm JAR và build bằng Dockerfile #70.
2. Smoke cả ba service với timeout và xác minh UID non-root, Java 17 và
   checksum JAR. Chặn release nếu verify, build, smoke hoặc cleanup lỗi.
   Script #70 dọn tag local khi thoát; khi activation được duyệt, cần một
   handoff artifact riêng giữ **đúng image đã smoke** hoặc chỉnh quy trình
   cleanup có review. Rebuild riêng sau smoke không chứng minh cùng bytes.
3. Publish tương lai cần gate phê duyệt và job tách riêng, có quyền ghi
   giới hạn theo registry/repository. Định danh discovery bằng full Git SHA.
   Xác minh digest registry của cả ba image và chỉ commit metadata release
   sau khi cả ba immutable references đã được đối chiếu với build evidence.
   Local image ID và kết quả verify riêng không chứng minh registry digest.
4. Sinh manifest từ provenance thật. Ghi SHA, timestamp UTC, run ID,
   verify/smoke, digest mỗi image, review tương thích migration và previous
   known-good release nếu có. Lưu evidence đã lọc. Gắn release ID vào inventory
   triển khai để có thể truy vết một bộ đủ ba image.

## Deployment đề xuất

Sau khi được duyệt môi trường, đối chiếu manifest với CI, approval, digest
registry và review migration. Pull từng `imageReference` dạng
`ghcr.io/namespace/service@sha256:...`. Dùng cấu hình triển khai đã duyệt
để đặt **đúng ba** image reference theo digest. Overlay smoke #70 dùng tag
local và `pull_policy: never`, nên cần cấu hình deploy riêng khi activation
được duyệt. Kiểm tra rendered service/image references trước khi start.
Sau start, đối chiếu image đang chạy với digest đã pull, xác minh HTTP 200
và DB health UP cho Order, Inventory, Payment, cùng Rabbit health của Order.
Lưu run ID, digest, health và thời điểm kiểm.

## Rollback và xử lý lỗi đề xuất

1. Chọn previous known-good manifest và xác minh lại đủ ba digest. Chỉ tiến
   hành nếu owner xác nhận binary cũ tương thích với schema/data hiện hành
   và bản backup phù hợp. Giữ project, dữ liệu và credentials hiện hành.
2. Restore bộ image theo ba digest cũ. Kiểm lại image đang chạy và health
   như khi rollout, lưu timeline và báo owner. Nếu schema không tương thích,
   dừng rollback và escalate theo #52 tới owner DB. Không tự downgrade schema,
   sửa checksum migration hoặc xóa volume/database để hồi phiên bản.
3. Verify/build lỗi hoặc smoke timeout thì dừng release, lưu phase/exit
   code đã lọc. Digest thiếu hoặc lệch thì chặn manifest/deploy và điều tra
   provenance. Registry không khả dụng thì giữ bản đang chạy và báo owner.
   Nếu tương lai publish một phần, đánh dấu release chưa hoàn tất, giữ
   previous known-good và không phát hành manifest đủ điều kiện cho bộ thiếu.
4. Cleanup ephemeral chỉ theo project/run ID đã tạo. Khi cleanup tự động
   không hoàn tất, đối chiếu ID và label rồi dọn đúng các tài nguyên của
   project đó. Không prune Docker hoặc xóa tài nguyên dữ liệu thật.

## Kiểm tra offline

Chạy từ root, Python 3.9+ standard library:

```sh
python3 -B infra/cd/release/validate.py
python3 -B -m unittest discover -s infra/cd/release -v
```

`manifest.synthetic.json` là **SYNTHETIC FIXTURE / EXAMPLE ONLY**. SHA,
digest và PASS trong fixture không phải evidence runtime. Manifest là JSON
Schema draft 2020-12. Validator kiểm subset keyword dùng trong schema này
và thêm kiểm tra tag/digest/reference, timestamp và duplicate JSON members.
Có thể truyền `--manifest` và `--template`. Exit 0 là cấu trúc hợp lệ, 1 là
validation lỗi, 2 là lỗi cú pháp CLI. Validator không xác minh registry,
migration evidence, danh tính runner hay quyền release.

Template dùng tập con JSON của YAML, được kiểm bằng JSON parser và allowlist
cấu trúc: ngoài `.github/workflows`, hậu tố `.yml.example`, trigger/jobs
rỗng và chỉ `contents: read`. Phần plan là prose, workflow không chạy được
ngay cả khi đổi hậu tố. Validator không parse YAML tùy ý hoặc xác nhận một
workflow đã được kích hoạt.
