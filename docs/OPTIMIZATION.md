# Tối ưu tài nguyên hệ thống – phương pháp và kết quả

Tài liệu này ghi lại cách Claude (trợ lý AI, làm việc trong Claude Code) đã tối ưu mức dùng RAM của project ngày 03–04/12/2026: đo như thế nào, vì sao chọn từng thay đổi, kiểm chứng ra sao, và những chỗ chưa đạt.

## 1. Bài toán

Máy phát triển có 15 GB RAM. Máy ảo Docker (WSL2) được giới hạn 10 GB trong `.wslconfig` và chạy toàn bộ hệ thống: 19 service Spring Boot cùng Kafka, PostgreSQL, Redis, Prometheus, Grafana… Ở các lần chạy trước đã có dấu hiệu thiếu bộ nhớ:

- Windows chỉ còn khoảng 0,2 GB RAM trống.
- Máy ảo phải dùng swap.
- Ngay sau khi khởi động, có request mất hơn 20 giây và Prometheus tạm báo service "ngừng hoạt động".

**Mục tiêu:** giảm RAM để demo chạy mượt trên chính máy này, **không** đổi chức năng và không làm chậm luồng nghiệp vụ.

## 2. Nguyên tắc làm việc

1. **Đo trước khi sửa.** Không đổi cấu hình theo cảm tính: mọi thay đổi phải nhắm vào một khoản tiêu tốn đã đo được.
2. **Mỗi thay đổi đi kèm giả thuyết và đánh đổi** (được gì, mất gì, khi nào nên bỏ).
3. **Thử trên một nhóm nhỏ, có nhóm đối chứng**, rồi mới áp dụng cho toàn hệ thống.
4. **Đo lại trong cùng điều kiện** (cùng thời gian chạy ổn định, simulator vẫn tạo tải) và so sánh.
5. **Kiểm tra không hồi quy:** chạy test, đo độ trễ nghiệp vụ, xác nhận cấu hình thật sự có hiệu lực.
6. **Ghi lại cả sai sót trong quá trình đo** (mục 5), vì một phép đo sai có thể dẫn tới kết luận sai.

## 3. Công cụ đo

| Nguồn | Dùng để |
|---|---|
| `docker stats` | RAM (RSS) và CPU thực tế của từng container. Lấy trung bình 6 mẫu cách nhau 10 giây |
| Prometheus + Micrometer (`jvm_memory_*`, `jvm_threads_*`, `http_server_requests_*`, `kafka_consumer_*`) | Bên trong mỗi JVM: heap đang dùng / được cấp, metaspace, code cache, số luồng; độ trễ p50/p95/p99 ở Gateway; số lần consumer hỏi Kafka |
| `/proc/<pid>/smaps_rollup`, `/proc/<pid>/task/*/comm` trong container | Tách RSS thành heap và bộ nhớ native; đếm luồng theo loại |
| GC log của Kafka (`/opt/kafka/logs/kafkaServer-gc.log`) | Lượng heap Kafka thật sự cần (heap còn lại sau mỗi lần GC) |
| `/proc/meminfo` của máy ảo; `Win32_OperatingSystem` của Windows | RAM còn trống và swap ở cả hai tầng |

Một script nhỏ (`measure.py`) gom tất cả số liệu trên vào một file JSON, nên mỗi lần đo đều theo cùng một cách.

## 4. Số liệu gốc và phân tích

Đo sau khi hệ thống chạy ổn định khoảng 7 phút:

| Chỉ số | Giá trị |
|---|---|
| Tổng RAM các container | **8 524 MiB** |
| 19 JVM | 6 252 MiB (trung bình ~330 MiB / service) |
| Kafka broker | 1 194 MiB |
| Kafka UI | 320 MiB |
| RAM trống trong máy ảo / swap đang dùng | 1 193 MiB / 601 MiB |
| Số lần consumer hỏi Kafka | ~194 lần/giây |

Phân tích:

- **Mỗi JVM chiếm ~330 MiB nhưng heap thực dùng chỉ ~50 MiB.** Phần còn lại:
  - heap được cấp dư (81 MiB cấp so với 50 MiB dùng), vì heap không co lại sau GC;
  - metaspace (~93 MiB, chứa class của Spring/Hibernate/Kafka – khó giảm);
  - code cache của trình biên dịch JIT (~35 MiB);
  - khoảng 100 MiB bộ nhớ native khác. Thủ phạm thường gặp là thư viện `malloc` của glibc: nó tạo nhiều vùng nhớ riêng cho các luồng, mặc định tới 8 vùng cho mỗi nhân CPU.
- **Kafka giữ cố định 1 GB heap** (`-Xms1G -Xmx1G` mặc định của image), dù GC log cho thấy heap còn lại sau GC chỉ ~170 MiB lúc bình thường. Tuy vậy, có lúc nó lên tới **~430 MiB** sau nhiều giờ tải nặng, nên không thể hạ quá sát.
- **Kafka UI** – chỉ là công cụ xem topic – được JVM tự cho phép dùng tới ~2,5 GB heap (1/4 RAM máy ảo).
- **~100 consumer Kafka hỏi broker 2 lần/giây ngay cả khi không có message** (mặc định `fetch.max.wait.ms = 500`).
- Phát hiện phụ: **Kafka, PostgreSQL, Redis không có chính sách `restart`**. Nếu bị hệ điều hành dừng vì hết bộ nhớ, chúng sẽ không tự chạy lại.

## 5. Thử nghiệm A/B

**Lần 1 – phép đo không hợp lệ.** Claude đổi cấu hình JVM của 3 service rồi so với số gốc, nhưng mắc hai lỗi:

- Tác vụ đo nền chạy trễ đã **ghi đè file số liệu gốc sau khi** cấu hình đã đổi, nên hai cột trùng nhau.
- Nhóm thử vừa khởi động lại còn nhóm đối chứng thì không, mà JVM mới khởi động luôn chiếm ít RAM hơn JVM đã chạy lâu.

Kết quả lần này bị bỏ.

**Lần 2 – thiết kế lại cho đúng.** Khởi động lại **cùng lúc** 6 service:

- 3 service dùng cấu hình mới (order, auth, recommendation);
- 3 service giữ cấu hình cũ làm đối chứng (loyalty, review, product).

Sau 7 phút chạy với cùng tải:

| Service | Cấu hình | RSS |
|---|---|---|
| order-service | mới | 254 MiB |
| auth-service | mới | 263 MiB |
| recommendation-service | mới | 184 MiB |
| loyalty-service | cũ | 417 MiB |
| review-service | cũ | 379 MiB |
| product-service | cũ | 418 MiB |

Order và loyalty có cấu trúc tương tự (nhiều consumer Kafka): 254 so với 417 MiB, tức giảm khoảng 39%. CPU và thời gian khởi động hai nhóm tương đương. Đến đây mới áp dụng cho toàn hệ thống.

## 6. Các thay đổi đã áp dụng

| Thay đổi | Ở đâu | Lý do | Đánh đổi |
|---|---|---|---|
| `-XX:TieredStopAtLevel=1`, `-XX:ReservedCodeCacheSize=48m` | `JAVA_OPTS` (Dockerfile, compose, `.env`) | Chỉ dùng trình biên dịch C1: code cache và bộ nhớ cho việc biên dịch nhỏ hơn nhiều | Khi tải nặng kéo dài, code chạy chậm hơn / tốn CPU hơn. Chạy thật tải lớn: bỏ cờ này |
| `-Xms32m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30` | `JAVA_OPTS` | Heap co lại sau GC thay vì giữ mức cao nhất từng dùng | GC chạy thường hơn một chút (không thấy khác biệt ở tải demo) |
| `-Xss512k` | `JAVA_OPTS` | Giảm bộ nhớ dành sẵn cho mỗi luồng | Đệ quy rất sâu có thể tràn stack (code hiện tại không có) |
| `MALLOC_ARENA_MAX=2` | `docker/service.Dockerfile`, Kafka UI | Giới hạn số vùng `malloc` của glibc | Không đáng kể với số luồng của các service này |
| Kafka: `-Xms256m -Xmx768m -XX:G1PeriodicGCInterval=60000` thay cho 1 GB cố định | `KAFKA_HEAP_OPTS` | Dùng ít khi rảnh, trả bộ nhớ thừa về hệ điều hành mỗi phút; trần 768 MiB vẫn gấp ~1,8 lần mức cao nhất đã ghi nhận | Nếu tải lớn hơn nhiều mức demo, cần nâng trần |
| Kafka UI: `-Xmx256m` | `JAVA_TOOL_OPTIONS` | Công cụ xem topic không cần 2,5 GB | Topic cực lớn có thể xem chậm |
| `fetch.max.wait.ms` 500 ms → 5 s | `KafkaClientDefaultsEnvironmentPostProcessor` (thư viện dùng chung), biến `KAFKA_FETCH_MAX_WAIT` | Bớt số lần hỏi broker khi không có message. Có message thì broker trả ngay, nên không làm chậm việc nhận sự kiện | Không có (đã đo, mục 8) |
| `restart: unless-stopped` cho Kafka, PostgreSQL, Redis | `docker-compose.yml` | Tự chạy lại nếu bị dừng vì hết bộ nhớ | – |

`scripts/init-env` tự nâng giá trị `JAVA_OPTS` cũ trong `.env` lên cấu hình mới. Nếu người dùng đã tự đặt giá trị khác thì script giữ nguyên.

## 7. Kết quả toàn hệ thống

Cùng cách đo, sau khi khởi động lại toàn bộ và chạy ổn định ~8 phút:

| Chỉ số | Trước | Sau | Thay đổi |
|---|---|---|---|
| Tổng RAM các container | 8 524 MiB | 6 617 MiB | **−1 907 MiB (−22%)** |
| 19 JVM | 6 252 MiB | 5 155 MiB | −1 097 MiB (−18%; trung bình 330 → 271 MiB/service) |
| Kafka broker | 1 194 MiB | 550 MiB | −644 MiB |
| Kafka UI | 320 MiB | 239 MiB | −81 MiB |
| RAM trống trong máy ảo | 1 193 MiB | 3 420 MiB | gần gấp 3 |
| Swap đang dùng trong máy ảo | 601 MiB | 103 MiB | −83% |
| Số lần consumer hỏi Kafka | ~194 lần/giây | ~32 lần/giây | −84% |
| Khởi động lạnh toàn bộ (tới khi 20 target "up") | 117 giây | 108 giây | chênh lệch nhỏ, chưa đủ để kết luận |

Mức giảm của JVM (−18%) thấp hơn kết quả A/B (−39%). Lý do: A/B so các service mới khởi động với nhau, còn bảng này so trạng thái đã chạy vài phút, khi heap và metaspace đã nạp đủ.

## 8. Kiểm chứng không hồi quy

- **Cấu hình có hiệu lực:** đọc dòng lệnh của tiến trình Java trong container và log cấu hình Kafka consumer (`fetch.max.wait.ms = 5000`). Consumer nội bộ của Kafka Streams vẫn giữ 500 ms, đúng như dự kiến vì cấu hình riêng.
- **Test tự động:** thư viện dùng chung và toàn bộ test Saga đặt hàng (`OrderSagaIntegrationTest`, 11 test) đều đạt.
- **Độ trễ nghiệp vụ trên hệ thống thật:** đặt 8 đơn qua website, đo từ lúc đặt tới khi xác nhận thanh toán. **Trung vị 0,74 giây**, không đơn nào bị chậm thêm 5 giây – xác nhận việc tăng `fetch.max.wait` không làm chậm luồng sự kiện. (Chỉ đo sau khi đổi, không có số trước để so trực tiếp.)
- **Độ trễ ở Gateway:** p95 từ 72 ms xuống 21 ms, p99 từ 255 ms xuống 101 ms. Lưu ý lưu lượng hai lần đo khác nhau (5,6 và 2,8 request/giây), nên đây chỉ là dấu hiệu "không tệ hơn", không phải bằng chứng là nhanh hơn.

## 9. Những gì chưa đạt / cần biết

- **RAM trống của Windows gần như không đổi** (236 → 239 MiB). Bộ nhớ được giải phóng nằm *bên trong* máy ảo Docker. WSL2 không tự trả RAM cho Windows trừ khi bật tính năng thu hồi, và máy ảo vẫn được phép dùng tới 10 GB. Muốn Windows hưởng lợi, sửa `C:\Users\<tên>\.wslconfig` rồi chạy `wsl --shutdown`:
  - hạ `memory=10GB` xuống khoảng 8 GB (hệ thống hiện dùng ~6,6 GB), hoặc
  - thêm `autoMemoryReclaim=gradual` vào mục `[experimental]`.
  Claude chưa đổi file này vì nó thuộc cấu hình máy của bạn.
- **CPU không giảm rõ rệt.** Các mẫu `docker stats` dao động mạnh (Kafka có lúc 3%, có lúc 170%), nên mức chênh trước/sau không đáng tin.
- Chưa chạy lại toàn bộ bộ test và kịch bản E2E sau đợt này, chỉ chạy các phần bị ảnh hưởng trực tiếp. CI trên GitHub sẽ chạy đủ khi push.
- Trần heap Kafka 768 MiB dựa trên mức cao nhất *đã ghi nhận* (~430 MiB). Nếu chạy tải nặng nhiều giờ, nên xem lại GC log của Kafka.

## 10. Hoàn tác và điều chỉnh

- **Quay về cấu hình JVM cũ:** trong `.env` đặt `JAVA_OPTS=-Xms64m -Xmx320m -XX:+UseSerialGC`, rồi `docker compose up -d`.
- **Tải lớn kéo dài:** bỏ `-XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=48m` khỏi `JAVA_OPTS`.
- **Heap Kafka:** đặt `KAFKA_HEAP_OPTS` trong `.env`, ví dụ `-Xms1g -Xmx1g` như trước.
- **Thời gian chờ fetch:** `KAFKA_FETCH_MAX_WAIT=500ms` trả về mặc định của Kafka.

## 11. Hướng tối ưu tiếp theo (chưa làm)

- Cho các consumer dùng chung một bộ lập lịch đo metric. Hiện mỗi consumer có một luồng metric riêng, nên order-service có 99 luồng.
- Giảm tần suất `OutboxRelay` quét CSDL: 19 service × 4 lần/giây ≈ 76 truy vấn/giây ngay cả khi rảnh.
- Thêm profile "demo gọn" để tắt simulator, Grafana, Kafka UI khi không cần.
