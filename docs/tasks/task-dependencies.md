# Phụ thuộc và checkpoint

[Nguồn ma trận §6](https://github.com/nguyenthihuyenlinh236/SE2026-T02-Resilient-Order-Workflow/blob/72e744787e22754f83a0c9ed9c53d01c96fb82a1/AGENTS.md#6-complete-dependency-matrix) · [WBS](task-breakdown.md)

H chặn tích hợp; P là bàn giao từng phần; S hỗ trợ làm song song; A là điều kiện nghiệm thu. Đầu mối bàn giao là deliverable, schema, contract và bằng chứng tại SHA tương ứng.

```mermaid
flowchart TD
    O03["O03 · schema Order / Outbox"] --> O04["O04 · Gate authority"]
    O04 --> A02["A02 · Forward Inventory Gate"]
    O04 --> A06["A06 · Forward Payment Gate"]
    A01["A01 · Inventory domain"] --> A02
    A03["A03 · Ledger / Obligation"] --> A06
    A02 --> O05["O05 · HP1 thật"]
    A06 --> O05
    O05 --> H08["H08 · Tích hợp HP1 / HP2"]
    O03 --> H05["H05 · Publisher"]
    H04["H04 · Broker / topology"] --> H05
    H05 --> H08
    H06["H06 · Schema / Inbox"] --> H07["H07 · Durable Task Worker"]
    H07 --> H08
    H10["H10 · Policy checkpoint"] --> H06
    H08 --> H09["H09 · E2E / demo"]
    O09["O09 · Runbook có thể chạy"] --> H09
    H09 --> Final["O09 · Tổng hợp bằng chứng"]
```

- H04 và H06 có thể chuẩn bị song song theo interface. H02/H03 có thể dựng UI với mock đã gắn nhãn, sau đó tích hợp backend thật.
- A08 bàn giao fault hooks để O08 chạy kiểm thử. O08 trả evidence lại A08 và cung cấp kết quả cho O09/H09. Full Closure đi trước nghiệm thu resilience.
- H10 bàn giao policy trước phần cleanup của H06/H07; thu thập bằng chứng triển khai sau. O10 checkpoint 1 dùng interface H04; checkpoint 2 chờ HP1, frontend, notification và bằng chứng bắt buộc.
- Sơ đồ thể hiện chuỗi chặn kỹ thuật chính. Thiếu thời lượng checkpoint và lịch nguồn lực để tính critical path theo thời gian.
