# Chỉ mục minh chứng demo APP-08

Gói minh chứng của [PR #272](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/pull/272) ghi nhận checkout Chromium nhiều đơn và sáu bài phục hồi cô lập. Xem [hướng dẫn chạy](unified-66.md), [runbook](../operations/local-runbook.md) và [issue #66](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/issues/66).

| Mục | Giá trị |
|---|---|
| Tested HEAD | `94b00225a8f8982a951272c951b40faddd0a59d0` |
| Tested tree | `126b828c206c6f357bf1b9e03fed32217720cc2a` |
| Run ID | `run-566248f338b74b3083b1d71b59edd0bc` |
| Môi trường theo báo cáo | Windows, Ubuntu WSL2/WSLg, Docker Engine 29.9.3, OpenJDK 17, Maven 3.9.12, Node.js 24.15.0, Python 3.12.3, Chrome for Testing 161.0.8219.4 |
| Tải gói ngoài | [66-FAST-EVIDENCE.zip](https://github.com/user-attachments/files/36841306/66-FAST-EVIDENCE.zip) |
| SHA-256 gói ngoài | `58d28f4b3b0071b4a49aa856b727ea9ef16fea31439d78854efc94c59874c1d8` |
| ZIP runtime bên trong | `66-C-run-566248f338b74b3083b1d71b59edd0bc.zip` |
| SHA-256 ZIP runtime | `4d144f0286e874c4f19e217aea03b9ad2c95d0fd9ed34389dd905e6bace4df99` |

## Checkout và replay

Một phiên khách hàng, số dư đầu 1.000 VND, tồn kho 10 và đơn giá 100 VND. `sold`, debit, admission và Outbox là số cộng dồn. Kết quả dưới đây là OWNER_REPORTED, có artifact đi kèm.

| Lượt | SL | Số dư (VND) | Sold | Debit / admission / Outbox | Create → DB / DB → UI / tổng (giây) |
|---|---:|---:|---:|---|---|
| 1 | 1 | 900 | 1 | 1 / 1 / 1 | 12,497 / 1,973 / 14,470 |
| 2 | 5 | 400 | 6 | 2 / 2 / 2 | 11,525 / 1,227 / 12,751 |
| 3 | 2 | 200 | 8 | 3 / 3 / 3 | 11,912 / 1,055 / 12,967 |

- Lượt 1: `ORD-dff841e4-a0f6-42f2-bc60-644859c06bc3`.
- Lượt 2: `ORD-e2aa7439-78bd-4e83-aa21-dbb318a5d5c0`. Harness ngắt HTTP 202 rồi gửi lại cùng yêu cầu. Báo cáo đối chiếu cùng Order và không lặp hiệu ứng nghiệp vụ. Event `4c117a80-1dee-453a-9350-f51be72bb74b`, trace `e2514060-93ed-4dfe-a593-5feb02e81f8e`.
- Lượt 3: `ORD-7c26d125-d8d2-4121-b738-9c7286d8d384`.

## Sáu kịch bản phục hồi

| Kịch bản | Run | Kết quả OWNER_REPORTED |
|---|---|---|
| P0-02 Payment response loss | `run-NfANON` | PASS |
| P0-05 Expiry và compensation | `run-njEAyx` | PASS |
| P0-06 Refund | `run-1iLTl8` | PASS |
| P0-04 RabbitMQ outage | `run-MZhMbq` | PASS |
| P0-03 Order restart | `run-oTHewn` | PASS |
| HP2 Notification UNKNOWN → SENT | `run-IXR2SS` | PASS |

`UI SESSION PASS orders=3` và `PASS EXIT cleanup PASS` theo báo cáo. Các run phục hồi dùng dữ liệu riêng. Xem [giới hạn từng fixture](../operations/local-runbook.md#checkpoint-checkout-nhiều-đơn-và-fast-demo-ngày-25122026).

## Benchmark

Dispatcher tương tác mặc định 20 giây, Fast opt-in 2 giây. Trung bình checkout local giảm từ **108,116 xuống 13,396 giây/đơn**, khoảng **87,61%** theo phép tính `(108.116 - 13.396) / 108.116`. Giữ nguyên số liệu gốc đã làm tròn; baseline không chủ động inject Lost HTTP 202.

Toàn phiên mất 943,8 giây và tới màn hình recovery sau khoảng 155,3 giây. Đây là các mốc khác với thời gian xử lý từng đơn; thời gian toàn phiên gồm khởi động, tương tác, phục hồi và cleanup.

## Xác minh gói minh chứng

Chạy Bash trong WSL với `curl`, `sha256sum` và `unzip`, ở thư mục mới ngoài repo.

```bash
(
  set -euo pipefail
  evidence_dir=$(mktemp -d)
  cd "$evidence_dir"
  curl -fL 'https://github.com/user-attachments/files/36841306/66-FAST-EVIDENCE.zip' -o 66-FAST-EVIDENCE.zip
  printf '%s  %s\n' 58d28f4b3b0071b4a49aa856b727ea9ef16fea31439d78854efc94c59874c1d8 66-FAST-EVIDENCE.zip | sha256sum -c -
  unzip -tq 66-FAST-EVIDENCE.zip
  unzip -q 66-FAST-EVIDENCE.zip
  cd 66-FAST-EVIDENCE
  inner=66-C-run-566248f338b74b3083b1d71b59edd0bc.zip
  printf '%s  %s\n' 4d144f0286e874c4f19e217aea03b9ad2c95d0fd9ed34389dd905e6bace4df99 "$inner" | sha256sum -c -
  sha256sum -c SHA256SUMS.txt
  unzip -tq "$inner"
  unzip -q "$inner" -d runtime
  printf 'Minh chứng đã giải nén tại %s/runtime\n' "$PWD"
)
```

Nếu checksum hoặc CRC sai, dừng, tải vào thư mục mới và đối chiếu với attachment từ #272. Không dùng gói sai checksum để chấm kết quả. Trong thư mục `runtime`, ảnh checkout mang tên `order-*.png`; ảnh và summary phục hồi nằm dưới `recovery/run-*/`. Đối chiếu `order-*-proof.json`, `batch.json` và `manifest.json` với run ID và revision.

Lần rà soát tài liệu đã tải attachment không truyền credential, xác minh hai SHA-256, hai CRC và ba mục `SHA256SUMS.txt`. ZIP runtime có 58 file, gồm 42 PNG (8 checkout, 34 recovery), 12 JSON, 3 TXT và 1 file không đuôi. Kiểm tra tên mục ZIP và một số mẫu private key/token không phát hiện trường hợp khớp. Chưa xem trực quan toàn bộ ảnh hoặc kiểm toán bảo mật toàn diện.

## Giới hạn nghiệm thu

Toàn bộ kết quả nghiệp vụ và thời gian chạy là OWNER_REPORTED. Kiểm chứng artifact xác nhận tính toàn vẹn của gói, không tái chạy runtime. Kết quả không mở rộng sang production, SLA, aggregate AC11.6/NFR-04, external HP2, alert hoặc restore. Xem [ma trận resilience](../../tests/resilience/README.md) để phân biệt kết quả fixture, historical FAIL và aggregate BLOCKED.
