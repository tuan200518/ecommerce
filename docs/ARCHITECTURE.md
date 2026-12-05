# Kiến trúc hệ thống

## 1. Nguyên tắc

- **Mỗi service một miền nghiệp vụ, một database riêng** (`auth_db`, `order_db`, ...). Không service nào đọc bảng của service khác.
- **REST** cho yêu cầu cần phản hồi ngay (xem sản phẩm, tạo đơn, quản trị). **Kafka** cho mọi tương tác giữa các service.
- Service khác cần dữ liệu sản phẩm (giá, tên) thì **tự duy trì read-model** từ `product-events` (Order: `product_snapshots`, Cart: `catalog_items`, Inventory: `inventories`) → không có lời gọi đồng bộ giữa các service, một service chết không kéo theo service khác.
- **API Gateway** là điểm vào duy nhất: xác thực JWT, gắn `X-User-Id / X-User-Email / X-User-Roles` cho service phía sau và **xóa các header này nếu client tự gửi** (chống giả mạo). Service vẫn kiểm tra quyền chi tiết (phòng thủ 2 lớp).

## 2. Kafka topics

| Topic | Producer | Consumer | Sự kiện |
|---|---|---|---|
| `user-events` | auth | user, analytics, fraud, loyalty | UserRegistered (kèm `referralCode`), UserLoggedIn, UserRolesChanged |
| `product-events` | product | order, cart, inventory, promotion, recommendation | ProductCreated, ProductUpdated, ProductDiscontinued |
| `user-activity-events` | product | analytics, recommendation | ProductViewed, SearchPerformed |
| `cart-events` | cart | analytics, recommendation | CartItemAdded, CartItemUpdated, CartItemRemoved, CartCleared |
| `order-events` | order | inventory, payment, cart, analytics, fraud, shipping, loyalty, review, promotion, support, recommendation | OrderCreated, PaymentRequested, OrderConfirmed, OrderCancelled, OrderStatusChanged |
| `inventory-events` | inventory | order, analytics | InventoryReserved, InventoryRejected, InventoryCommitted, InventoryReleased, StockUpdated, StockLow |
| `payment-events` | payment | order, analytics, fraud | PaymentCompleted, PaymentFailed, PaymentRefunded |
| `fraud-alert-events` | fraud | order, analytics | RiskAssessed (mọi đơn), OrderFlagged (cần xác minh), RiskReviewed |
| `shipping-events` | shipping | order, analytics | ShipmentCreated, ShipmentStatusChanged, ShipmentDelivered |
| `loyalty-events` | loyalty | promotion | PointsEarned, PointsReversed, TierChanged, PointsRedeemed (đổi điểm → voucher) |
| `promotion-events` | promotion | order, analytics | PromotionApplied (mọi đơn, kể cả giảm 0đ), PromotionRejected, PromotionReleased (đơn hủy → hoàn suất/lượt), VoucherIssued |
| `support-events` | support | analytics | TicketCreated, TicketStatusChanged, TicketMessagePosted |
| `audit-events` | mọi service có thao tác quản trị / bảo mật | audit | AuditRecorded |
| `review-events` | review | loyalty, analytics, recommendation | ReviewSubmitted, ReviewVisibilityChanged |
| `notification-events` | order, inventory, payment, fraud, loyalty, review, promotion, audit, support | notification | NotificationRequested |
| `analytics-events` | Kafka Streams (analytics) | analytics (dashboard) | MetricUpdated, AlertRaised |
| `<topic>-dlt` | Spring Kafka error handler | (vận hành) | Message lỗi sau khi hết số lần retry |

Mỗi topic nghiệp vụ có 3 partition; **key = aggregateId** (orderId, productId, userId) nên mọi sự kiện của cùng một đơn hàng nằm trên cùng partition và được xử lý **đúng thứ tự**. Mỗi listener là một consumer group riêng (`order-service.payment-events`, `inventory-service.order-events`, ...) với `concurrency = 3` = số partition (TC10).

### Event schema (envelope)

```json
{
  "eventId": "5b0e0f2e-8d1f-4a3e-9c55-0e7a1f0c2a11",
  "eventType": "OrderCreated",
  "version": 1,
  "occurredAt": "2026-11-19T03:15:22.481Z",
  "source": "order-service",
  "aggregateId": "1024",
  "payload": { "orderId": 1024, "userId": 7, "items": [ ... ], "totalAmount": 3700000, "paymentMethod": "MOCK_CARD",
               "shippingAddress": "1 Lê Lợi, Q1", "shippingFee": 0 },
  "correlationId": "9c1f2a7e-3b4d-4e5f-8a6b-7c8d9e0f1a2b"
}
```

Định nghĩa trong [`libs/common`](../libs/common/src/main/java/com/shop/common/event). `version` cho phép tiến hóa schema (có thể thay bằng Schema Registry ở giai đoạn sau); khi đọc chấp nhận cả tên `eventVersion`. Các trường mới đều được **thêm vào cuối và cho phép thiếu** (message cũ không có `correlationId`, `shippingAddress`, `referralCode` vẫn đọc được) — tiến hóa schema tương thích ngược.

### Truy vết bằng correlationId

```
Client ──X-Correlation-Id──▶ Gateway (tạo nếu thiếu) ──▶ Service (CorrelationFilter → MDC + thread)
   ──▶ OutboxService ghi correlation_id ──▶ OutboxRelay gửi header "correlationId"
   ──▶ Consumer (CorrelationRecordInterceptor gắn vào thread) ──▶ sự kiện phát tiếp mang CÙNG correlationId
```

Một lần đặt hàng → OrderCreated, RiskAssessed, InventoryReserved, PaymentRequested, PaymentCompleted, OrderConfirmed, ShipmentCreated... đều chung một correlationId; log mọi service in dạng `[<correlationId>]` nên có thể lọc trọn luồng Saga. Hạ tầng nằm ở `libs/service-support/.../correlation`.

## 3. Luồng đặt hàng – Saga (orchestration bởi Order Service)

```mermaid
sequenceDiagram
    participant C as Customer
    participant O as Order Service
    participant K as Kafka
    participant I as Inventory Service
    participant F as Fraud Service
    participant PR as Promotion Service
    participant P as Payment Service
    participant S as Shipping Service
    participant N as Notification Service
    C->>O: POST /api/orders
    O->>O: Lưu đơn PENDING + outbox(OrderCreated) [1 transaction]
    O-->>C: 202 Accepted
    O->>K: OrderCreated (order-events)
    par song song
        K->>I: OrderCreated
        I->>I: UPDATE ... WHERE available >= qty (giữ hàng nguyên tử)
    and
        K->>F: OrderCreated → chấm điểm rủi ro (rule-based)
        F->>K: RiskAssessed (fraud-alert-events)
    and
        K->>PR: OrderCreated(voucherCode) → giá flash sale + voucher, giữ suất/lượt (UPDATE có điều kiện)
        PR->>K: PromotionApplied (giảm giá, có thể 0đ) hoặc PromotionRejected → hủy đơn
    end
    alt rủi ro CAO
        K->>O: RiskAssessed(HIGH) → UNDER_REVIEW (hàng vẫn được giữ)
        Note over F: Nhân viên xác minh → RiskReviewed(chấp nhận / từ chối)
    end
    alt đủ hàng + rủi ro được chấp nhận + đã định giá khuyến mãi
        I->>K: InventoryReserved
        K->>O: InventoryReserved + RiskAssessed/RiskReviewed + PromotionApplied → AWAITING_PAYMENT (số tiền sau giảm)
        O->>K: PaymentRequested
        K->>P: PaymentRequested → thu tiền mô phỏng
        alt thành công
            P->>K: PaymentCompleted
            K->>O: → CONFIRMED, phát OrderConfirmed
            K->>I: OrderConfirmed → xuất kho (reserved -= qty)
        else thất bại
            P->>K: PaymentFailed
            K->>O: → CANCELLED, phát OrderCancelled
            K->>I: OrderCancelled → hoàn kho (bù)
        end
    else thiếu hàng / nhân viên từ chối
        I->>K: InventoryRejected (hoặc F: RiskReviewed từ chối)
        K->>O: → CANCELLED → OrderCancelled (Inventory hoàn kho)
    end
    K->>S: OrderConfirmed → tạo vận đơn (CREATED)
    S->>K: ShipmentStatusChanged(HANDED_OVER) / ShipmentDelivered
    K->>O: → SHIPPING → DELIVERED
    O->>K: NotificationRequested (notification-events)
    K->>N: lưu + đẩy SSE tới khách hàng
```

Máy trạng thái đơn hàng ([`OrderStatus`](../services/order-service/src/main/java/com/shop/order/domain/OrderStatus.java)):

```
            ┌─RiskAssessed(HIGH)─▶ UNDER_REVIEW ─duyệt─┐
PENDING ────┴──(đã giữ hàng + rủi ro chấp nhận)───────┴─▶ AWAITING_PAYMENT → CONFIRMED → SHIPPING → DELIVERED
   └──────────────┴─────────────────────┴─────────────────────┴──→ CANCELLED
```

Đơn chỉ được yêu cầu thanh toán khi **đủ ba điều kiện** (lưu trên `orders`: `inventory_reserved`, `risk_cleared`, `promotion_cleared`): Inventory đã giữ hàng, rủi ro được chấp nhận (tự động hoặc do nhân viên) **và** Promotion Service đã định giá (`PromotionApplied` trừ giảm giá vào `total_amount`). Các phản hồi đến theo thứ tự bất kỳ. `FRAUD_CHECK_ENABLED=false` / `PROMOTION_CHECK_ENABLED=false` bỏ qua điều kiện tương ứng; đơn tạo trước phiên bản 2.1 (`promotion_cleared` NULL) không phải chờ.

**Timeout & bù:** `OrderTimeoutJob` quét định kỳ, đơn kẹt ở `PENDING/AWAITING_PAYMENT` quá `ORDER_TIMEOUT` (mặc định 2 phút) hoặc ở `UNDER_REVIEW` quá `ORDER_REVIEW_TIMEOUT` (mặc định 30 phút) bị hủy → `OrderCancelled` → Inventory hoàn kho, Payment **tự hoàn tiền** nếu đã thu (kể cả khi kết quả thanh toán đến muộn), Fraud đóng hồ sơ, Shipping hủy vận đơn chưa giao, Loyalty trừ lại điểm. Khách/admin hủy đơn đã xác nhận cũng đi qua cùng cơ chế.

**Giao hàng:** trạng thái `SHIPPING`/`DELIVERED` không còn được đặt tay ở Order Service mà do Shipping Service phát (`HANDED_OVER`/`IN_TRANSIT` → SHIPPING, `DELIVERED` → DELIVERED). `PUT /api/orders/{id}/status` chỉ còn dùng để hủy.

## 4. Độ tin cậy

| Cơ chế | Hiện thực |
|---|---|
| **Transactional Outbox** | [`OutboxService`](../libs/service-support/src/main/java/com/shop/support/outbox/OutboxService.java) ghi sự kiện vào bảng `outbox_events` trong cùng transaction với dữ liệu nghiệp vụ; [`OutboxRelay`](../libs/service-support/src/main/java/com/shop/support/outbox/OutboxRelay.java) publish theo thứ tự, dừng ở lỗi đầu tiên và thử lại. Không còn trường hợp "DB đã commit nhưng sự kiện mất". |
| **Idempotent consumer** | [`IdempotencyGuard`](../libs/service-support/src/main/java/com/shop/support/outbox/IdempotencyGuard.java): `INSERT INTO processed_events ... ON CONFLICT DO NOTHING` trong cùng transaction với xử lý → sự kiện gửi lại (at-least-once) không gây tác động trùng (TC09). Thêm ràng buộc nghiệp vụ: mỗi đơn chỉ một payment, reservation unique theo (order, product). |
| **Retry + backoff** | `DefaultErrorHandler` với exponential backoff (500ms × 2, 3 lần). |
| **Dead Letter Topic** | Hết retry → message sang `<topic>-dlt`. Message sai định dạng (`MalformedEventException`) vào DLT ngay, không chặn partition (TC07). |
| **Chống bán vượt** | Giữ hàng bằng `UPDATE inventories SET available = available - :q ... WHERE available >= :q`; nhiều dòng được khóa theo thứ tự productId để tránh deadlock. |
| **Truy vết** | correlationId xuyên HTTP → Outbox → Kafka header → consumer → sự kiện kế tiếp; in trong mọi dòng log. |
| **Phục hồi** | Consumer commit offset sau khi xử lý xong; dừng/khởi động lại service sẽ tiếp tục từ offset cuối (TC06). Kafka Streams thread lỗi được thay thế (`REPLACE_THREAD`). |

## 5. Analytics – Kafka Streams

Topology: [`AnalyticsTopology`](../services/analytics-service/src/main/java/com/shop/analytics/streams/AnalyticsTopology.java)

| Chỉ số | Nguồn | Kỹ thuật |
|---|---|---|
| Doanh thu 1 phút / 5 phút / 1 giờ | payment-events (Completed − Refunded) | Tumbling window + aggregate |
| Tổng doanh thu, số giao dịch | payment-events | KTable aggregate |
| Đơn mới / phút + **cảnh báo đột biến** | order-events | Windowed count, alert khi vượt ngưỡng (1 lần/cửa sổ) |
| Thanh toán lỗi / phút + cảnh báo | payment-events | Windowed count |
| Đơn theo trạng thái | order-events | `toTable` (trạng thái mới nhất mỗi đơn) → `groupBy(status).count()` (tự trừ trạng thái cũ) |
| Top sản phẩm bán chạy | OrderConfirmed (trừ lại nếu hủy sau xác nhận) | flatMap item → aggregate theo productId |
| Người dùng hoạt động 5 phút | user/cart/order/user-activity events | Hopping window 5m/1m, tập userId duy nhất |
| Phễu: xem sản phẩm → thêm giỏ → tạo đơn → thanh toán → xác nhận | user-activity + mọi topic | Bộ đếm KTable (kèm số tìm kiếm, giao thành công, đánh giá) |
| Tồn kho thấp | inventory-events | StockUpdated / StockLow → alert |
| Đơn nghi ngờ gian lận | fraud-alert-events | OrderFlagged → alert ORDER_FLAGGED (kèm lý do) |
| Hiệu suất Kafka | AdminClient | Consumer lag theo group, msg/s theo topic ([`KafkaMonitor`](../services/analytics-service/src/main/java/com/shop/analytics/monitor/KafkaMonitor.java)) |

Kết quả ghi lên `analytics-events` → `AnalyticsEventsConsumer` cập nhật trạng thái Dashboard trong bộ nhớ + upsert vào bảng tổng hợp (`sales_aggregates`, `product_statistics`, `event_statistics`, `analytics_alerts`). Dashboard **không bao giờ truy vấn bảng nghiệp vụ**. Trình duyệt nhận snapshot qua SSE tối đa 1 lần/giây (throttle) và cảnh báo ngay lập tức.

## 6. Bảo mật

- Mật khẩu băm BCrypt; JWT HS256 (`JWT_SECRET` chỉ cấp cho Auth và Gateway, bắt buộc đặt – xem mục 11).
- SSE dùng `?access_token=` vì `EventSource` không gửi được header; Gateway chấp nhận cả hai cách.
- Gateway: route công khai (đăng nhập, đăng ký, xem sản phẩm/danh mục, tồn kho khả dụng, đánh giá/hỏi đáp, kiểm tra mã giới thiệu, danh mục phần thưởng, flash sale & voucher công khai); `/api/analytics/**` chỉ cho nhân viên; `/api/auth/users/**` và `/api/audit/**` chỉ ADMIN; `/api/fraud/**` ADMIN/ANALYST; `/api/reviews/admin/**` ADMIN/PRODUCT_MANAGER; `/api/promotions/admin/**` ADMIN/PRODUCT_MANAGER/ANALYST (service chỉ cho ADMIN/PRODUCT_MANAGER ghi); `/api/shipments/**` nhân viên, riêng `/api/shipments/orders/**` cho chủ đơn (service kiểm tra quyền sở hữu).
- **Rate limit** ([`RateLimitFilter`](../services/api-gateway/src/main/java/com/shop/gateway/ratelimit/RateLimitFilter.java), chạy sau JWT filter): cửa sổ cố định 1 phút, bộ đếm trong Redis (đúng khi chạy nhiều instance Gateway). Đăng nhập/đăng ký theo IP, đặt hàng và báo giá voucher theo người dùng (chống bot gom flash sale, chống dò mã), còn lại theo người dùng hoặc IP. Redis lỗi → cho qua (fail-open) để không làm sập cửa hàng.
- **IP client** ([`ClientIp`](../services/api-gateway/src/main/java/com/shop/gateway/ClientIp.java)): chỉ tin `X-Real-IP` (Nginx đặt) khi kết nối đến từ mạng nội bộ; Gateway xóa `X-Client-Ip` do client gửi và gắn lại giá trị tự xác định cho service phía sau.
- **Chống dò mật khẩu**: sai 5 lần liên tiếp → tạm khóa 5 phút (423); email không tồn tại trả cùng lỗi và cùng thời gian xử lý (so khớp BCrypt giả) như sai mật khẩu.
- **Actuator không công khai**: actuator của Gateway chạy ở cổng quản trị 9080 (không publish); các service khác không publish cổng ra host. Prometheus chỉ mở trên `127.0.0.1`.

## 7. Dịch vụ mở rộng (Ecommerce 2.0)

Theo tài liệu "Đề xuất nâng cấp Ecommerce 2.0", đợt này bổ sung nền tảng sự kiện (correlationId, user-activity-events) và giai đoạn 6–7: Fraud, Loyalty, Shipping, Review. Mỗi service có database riêng (`fraud_db`, `loyalty_db`, `shipping_db`, `review_db`), dùng chung Outbox / IdempotencyGuard / Retry + DLT của `service-support`, **không gọi REST sang service khác**.

| Service | Cổng | Tiêu thụ | Phát | Read-model / dữ liệu riêng |
|---|---|---|---|---|
| `fraud-service` | 8092 | order, payment, user-events | fraud-alert-events, notification-events | `order_records`, `payment_failures`, `customer_profiles`, `risk_cases` |
| `shipping-service` | 8094 | order-events | shipping-events | `shipments`, `shipment_events` (timeline) |
| `loyalty-service` | 8093 | user, order, review-events | loyalty-events, notification-events | `loyalty_accounts`, `point_transactions` (sổ cái) |
| `review-service` | 8095 | order-events | review-events, notification-events | `purchases` (ai đã nhận hàng gì), `reviews`, `questions`, `answers` |

### Fraud Detection – chấm điểm rule-based ([`RiskRules`](../services/fraud-service/src/main/java/com/shop/fraud/service/RiskRules.java))

| Luật | Điều kiện mặc định | Điểm |
|---|---|---|
| HIGH_VALUE / VERY_HIGH_VALUE | đơn ≥ 50 triệu / ≥ 100 triệu | +30 / +50 |
| VELOCITY | ≥ 4 đơn khác trong 10 phút | +30 |
| CANCEL_HISTORY | ≥ 3 đơn bị hủy trong 24 giờ | +20 |
| PAYMENT_FAILURES | ≥ 2 thanh toán lỗi trong 1 giờ | +25 |
| NEW_ACCOUNT | tài khoản < 24 giờ đặt đơn ≥ 10 triệu | +25 |
| BULK_QUANTITY | tổng số lượng ≥ 30 | +20 |
| SHARED_ADDRESS | địa chỉ (chuẩn hóa, bỏ dấu) được ≥ 2 tài khoản khác dùng trong 7 ngày | +25 |

Điểm tối đa 100. **Cần xác minh khi tổng ≥ 70 VÀ ≥ 2 tín hiệu** — không luật đơn lẻ nào đủ để chặn đơn (không kết luận gian lận từ một dấu hiệu); MEDIUM (≥ 40) chỉ ghi nhận. Mỗi tín hiệu kèm giải thích tiếng Việt hiển thị cho nhân viên. Ngưỡng cấu hình qua `shop.fraud.*`. Đơn cũ hơn `max-event-age` (khi đọc lại lịch sử topic) chỉ được lưu làm thống kê, không chấm điểm.

### Shipping

Vận đơn tạo khi nhận `OrderConfirmed` (đơn ≥ 10 triệu đi GHN, còn lại chia GHTK / Viettel Post; mã vận đơn = mã ĐVVC + orderId). Vòng đời `CREATED → PACKED → HANDED_OVER → IN_TRANSIT → DELIVERED` (+ `CANCELLED` khi đơn bị hủy); nhân viên chỉ đi được bước kế tiếp, đổi ĐVVC trước khi bàn giao. Các `OrderStatusChanged(SHIPPING/DELIVERED)` cũ được đồng bộ ngược **không phát sự kiện** (tránh vòng lặp, đúng cả khi replay).

### Loyalty

1 điểm / 10.000 ₫ của đơn được xác nhận × hệ số hạng (Đồng 1.0 · Bạc 1.2 từ 5 triệu · Vàng 1.5 từ 20 triệu · Bạch kim 2.0 từ 50 triệu, theo chi tiêu 12 tháng). Nhiệm vụ: đơn đầu tiên +200, đánh giá +50 (tối đa 5 lần/24h). Giới thiệu: mã `SHOPxxxxxx`, người giới thiệu +500 khi người được giới thiệu có đơn đầu tiên. Hủy đơn / ẩn đánh giá → trừ lại mọi khoản thưởng gắn với đơn/đánh giá đó (`REVERSAL`). Ràng buộc duy nhất `(user, type, referenceId)` chặn thưởng trùng. Thông báo chỉ gửi cho sự kiện mới (≤ 10 phút) để replay lịch sử không spam.

Đổi điểm (2.1): `POST /api/loyalty/rewards/{id}/redeem` khóa dòng tài khoản (`SELECT ... FOR UPDATE`), ghi giao dịch `REDEMPTION` (âm, không bị trừ lại khi đơn hủy) và phát `PointsRedeemed` kèm thông số voucher; Promotion Service phát voucher cá nhân (idempotent theo `redemptionId`). Danh mục phần thưởng cấu hình ở `shop.loyalty.rewards`.

### Review

Chỉ người có đơn **đã giao** chứa sản phẩm mới được đánh giá (read-model `purchases` từ OrderConfirmed + OrderStatusChanged(DELIVERED), xóa khi OrderCancelled), mỗi người một đánh giá/sản phẩm. Hỏi đáp: khách hỏi; nhân viên (ADMIN/PRODUCT_MANAGER) hoặc người đã mua trả lời, người hỏi nhận thông báo. Nhân viên có thể ẩn đánh giá (kèm lý do).

### Hành vi người dùng

Product Service ghi `ProductViewed` (xem chi tiết) và `SearchPerformed` (tìm kiếm có từ khóa) lên `user-activity-events` qua Outbox, best-effort (lỗi ghi nhận không làm hỏng request). Analytics dùng cho phễu **xem → thêm giỏ → đặt hàng → thanh toán → xác nhận**, KPI tỷ lệ xem→đặt hàng và người dùng hoạt động; đồng thời là dữ liệu chính của Recommendation Service (mục 10).

### Lưu ý triển khai

- `ddl-auto=update` không sửa ràng buộc CHECK mà Hibernate 6 tạo cho cột enum → `OrderSchemaPatches` bỏ ràng buộc cũ để lưu được `UNDER_REVIEW` trên database cũ (từ khi chuyển sang Flyway, việc này nằm cuối `V1__baseline.sql`, xem §13). Cột mới thêm vào bảng có sẵn đều cho phép NULL.
- `init.sql` chạy lại an toàn; service `db-init` trong docker-compose chạy nó mỗi lần `up` để volume cũ có thêm 4 database mới.
- Các service mới đọc topic từ đầu (`auto-offset-reset: earliest`): Loyalty tự tích điểm cho đơn cũ, Review/Shipping dựng lại read-model; Fraud và thông báo bỏ qua sự kiện cũ.

## 8. Khuyến mãi, bảo mật & vận hành (Ecommerce 2.1)

| Service | Cổng | Tiêu thụ | Phát | Dữ liệu riêng |
|---|---|---|---|---|
| `promotion-service` | 8096 | product, order, loyalty-events | promotion-events, notification-events, audit-events | `catalog_items` (read-model), `flash_sales`, `flash_sale_items`, `vouchers`, `usage_counters`, `redemptions` |
| `audit-service` | 8097 | audit-events | notification-events (cảnh báo bảo mật cho ADMIN) | `audit_entries` (chỉ thêm, không sửa) |

### Định giá khuyến mãi trong Saga

Promotion Service nhận **mọi** `OrderCreated` (kèm `voucherCode` nếu có) và luôn trả lời, nên Order Service biết khi nào giá đã chốt:

1. [`PricingEngine`](../services/promotion-service/src/main/java/com/shop/promotion/service/PricingEngine.java) (thuần, không truy cập DB) – áp giá flash sale từng dòng nếu còn suất và chưa vượt giới hạn mỗi khách; voucher (PERCENT có trần / FIXED / FREE_SHIPPING) tính trên tiền hàng **sau** flash sale; làm tròn xuống đồng. Cùng logic phục vụ `POST /api/promotions/quote` ở checkout.
2. Giữ suất/lượt bằng **UPDATE có điều kiện** ([`PromotionLedger`](../services/promotion-service/src/main/java/com/shop/promotion/service/PromotionLedger.java)): `sold = sold + q WHERE sold + q <= quota`, bộ đếm mỗi tài khoản `used + q <= limit`, voucher `used < usage_limit`. Một bước thất bại (đơn khác vừa giành suất cuối) → hoàn các bước đã làm trong cùng transaction rồi `PromotionRejected`.
3. Có bất kỳ điều kiện nào không thỏa (mã hết hạn/hết lượt, hết suất, đơn chưa đủ mức tối thiểu) → đơn bị **hủy kèm lý do** thay vì tính một giá khác với giá khách đã thấy.
4. `OrderCancelled` → hoàn suất flash sale và lượt dùng mã (bảng `redemptions` ghi lại mọi ưu đãi đã giữ, đồng thời là nguồn số liệu thống kê).

Order Service lưu `item_discount`, `voucher_discount`, giá flash sale từng dòng (`order_items.sale_price`) và tính `total_amount = tiền hàng niêm yết + phí ship − giảm giá`; `PaymentRequested` và `OrderConfirmed` mang số tiền sau giảm (doanh thu trên Dashboard, điểm Loyalty tính theo số tiền thực trả). Fraud chấm điểm trên giá trị tạm tính (trước giảm) – thận trọng hơn.

Voucher cá nhân (`owner_user_id`) chỉ chủ sở hữu dùng được – người khác nhập mã nhận thông báo "không tồn tại". Promotion Service bỏ qua `OrderCreated` cũ hơn `max-event-age` (khi đọc lại topic từ đầu lần chạy đầu tiên).

### Nhật ký kiểm toán

[`AuditTrail`](../libs/service-support/src/main/java/com/shop/support/audit/AuditTrail.java) (service-support) ghi `AuditRecorded` qua **Outbox trong cùng transaction** với thao tác → có nhật ký khi và chỉ khi thao tác được commit; riêng thất bại (đăng nhập sai) ghi bằng transaction riêng (`REQUIRES_NEW`) để không mất khi request lỗi. Mỗi bản ghi kèm người thao tác, vai trò, IP client (do Gateway xác định), service nguồn và **correlationId** – từ một dòng audit tra được toàn bộ log/sự kiện liên quan.

Audit Service phát cảnh báo cho ADMIN khi có tài khoản bị tạm khóa, hoặc khi một IP đăng nhập sai vào ≥ 5 tài khoản khác nhau trong 10 phút (nghi ngờ credential stuffing; cảnh báo một lần khi vượt ngưỡng).

### Giám sát (Prometheus + Grafana)

- Mọi service có `/actuator/prometheus` (Micrometer); nhãn `application` thêm tự động bởi [`MetricsEnvironmentPostProcessor`](../libs/service-support/src/main/java/com/shop/support/metrics/MetricsEnvironmentPostProcessor.java), histogram `http.server.requests` để tính p95.
- Metric riêng: `shop_outbox_pending` (sự kiện chưa relay), `shop_kafka_dlt_total{topic}` (message vào DLT), `shop_gateway_rate_limited_total{rule}`, `shop_auth_logins_total{result}`, `shop_promotion_evaluations_total{result}`, `shop_promotion_discount_amount_total`; kèm metric chuẩn JVM, Hikari, Kafka consumer lag.
- [`infra/prometheus/alerts.yml`](../infra/prometheus/alerts.yml): ServiceDown, HighErrorRate, SlowResponses, OutboxBacklog, MessagesInDeadLetterTopic, KafkaConsumerLag, DatabasePoolExhausted (đúng sự cố "too many clients" từng gặp), HighHeapUsage, LoginFailureSpike, RateLimitTriggered.
- Grafana tự nạp datasource và dashboard [`shop-overview.json`](../infra/grafana/dashboards/shop-overview.json): tình trạng chung, HTTP (rps, p95, lỗi, 429), Kafka & outbox, tài nguyên (heap, kết nối DB), bảo mật & khuyến mãi.

### Lưu ý triển khai (2.1)

- 15 service dùng chung một PostgreSQL: `max_connections=200`, pool mỗi service `DB_POOL_SIZE=5`. Thêm service mới cần kiểm tra lại ngân sách kết nối.
- `point_transactions.type` có giá trị mới `REDEMPTION` → `LoyaltySchemaPatches` bỏ CHECK constraint cũ (cùng cách với `OrderSchemaPatches`; nay thuộc `V1__baseline.sql`, xem §13). Cột mới (`users.failed_login_attempts`, `users.locked_until`, các cột khuyến mãi trên `orders`/`order_items`) đều cho phép NULL.
- Cột giá trị voucher tên `discount_value` (`VALUE` là từ khóa SQL của H2).

## 9. Cảnh báo qua email/chat & Hỗ trợ khách hàng (Ecommerce 2.2)

### Luồng cảnh báo

```mermaid
flowchart LR
    S[17 service<br/>/actuator/prometheus] --> P[Prometheus<br/>alerts.yml]
    A[analytics-service<br/>AlertRaised] -->|shop_analytics_alerts_total| P
    SUP[support-service] -->|shop_support_tickets_overdue| P
    P -->|cảnh báo đang bật| AM[Alertmanager<br/>gom nhóm, chống lặp, inhibit]
    AM -->|webhook + Bearer token| N[notification-service<br/>/internal/alerts]
    N --> IA[Chuông thông báo ADMIN<br/>SSE]
    N --> SL[Slack] & DC[Discord] & TG[Telegram]
    N --> EM[Email SMTP<br/>mặc định Mailpit]
```

- **Alertmanager** ([`alertmanager.yml`](../infra/alertmanager/alertmanager.yml)) gom cảnh báo theo `alertname + service/application/rule/type`, chờ 30 giây (10 giây với `critical`) để gộp, nhắc lại sau 4 giờ (1 giờ với `critical`), gửi cả thông báo **đã khôi phục**. `ServiceDown` chặn các cảnh báo warning/info của cùng service để tránh "bão" tin nhắn; mọi `ServiceDown` gom chung một nhóm và luật chỉ bật sau 3 phút (19 JVM cần 1–2,5 phút để khởi động) → khởi động lại cả hệ thống không còn gửi hàng chục email. notification-service cũng gộp mọi cảnh báo trong một webhook thành **một** tin nhắn liệt kê từng đối tượng.
- **notification-service** ([`AlertRelayService`](../services/notification-service/src/main/java/com/shop/notification/alerting/AlertRelayService.java)) định dạng nội dung tiếng Việt (mức độ, đối tượng, thời điểm theo giờ Việt Nam, link Grafana), tạo thông báo trong ứng dụng cho mọi ADMIN **không qua Kafka** (cảnh báo vẫn đến khi Kafka gặp sự cố), rồi gửi tới từng kênh đã cấu hình. Lỗi một kênh chỉ được ghi lại (`alert_events.deliveries`, metric `shop_alerting_deliveries_total{channel,result}` → cảnh báo `AlertDeliveryFailing`), webhook vẫn trả 200 để Alertmanager không gửi lại gây trùng ở các kênh đã nhận.
- Kênh cấu hình bằng biến môi trường (`ALERT_SLACK_WEBHOOK_URL`, `ALERT_DISCORD_WEBHOOK_URL`, `ALERT_TELEGRAM_BOT_TOKEN` + `ALERT_TELEGRAM_CHAT_ID`, `ALERT_EMAIL_TO` + `SMTP_*`); để trống = tắt. Mặc định email đi vào **Mailpit** (hộp thư giả lập, không gửi ra Internet).
- **Cảnh báo nghiệp vụ** của Kafka Streams (đơn tăng đột biến, thanh toán lỗi, tồn kho thấp, đơn nghi gian lận) được đếm thành `shop_analytics_alerts_total{type,severity}` khi Dashboard nhận cảnh báo mới (bỏ qua khi đọc lại topic lúc khởi động) → luật `BusinessAlert` → cùng đường đi ra email/chat.
- Webhook `/internal/alerts` không có route qua Gateway, cổng service không publish ra host, và vẫn kiểm tra Bearer token (so sánh thời gian hằng).

### Support Service

| Service | Cổng | Tiêu thụ | Phát | Dữ liệu riêng |
|---|---|---|---|---|
| `support-service` | 8098 | order-events | support-events, notification-events, audit-events | `tickets`, `ticket_messages`, `order_refs` (read-model) |

Package Java là `com.shop.helpdesk` (không dùng `com.shop.support` – đã thuộc thư viện `service-support`).

```
OPEN ──CSKH trả lời──▶ IN_PROGRESS ──▶ WAITING_CUSTOMER ──khách trả lời──▶ IN_PROGRESS / OPEN
  │                       │                                                      │
  └───────────────────────┴──────────▶ RESOLVED ──3 ngày không phản hồi──▶ CLOSED
                                         │  ▲
                              khách trả lời└─┘ (mở lại)
```

- Khách chỉ gắn được **đơn của chính mình** (kiểm tra trên read-model `order_refs` từ order-events – không gọi REST sang Order Service). Đơn liên quan đổi trạng thái (giao, hủy kèm lý do...) → tin nhắn hệ thống trong mọi yêu cầu đang mở của đơn đó (chỉ với sự kiện mới).
- **SLA phản hồi đầu tiên** theo mức ưu tiên; chủ đề thanh toán hoặc đơn ≥ 10 triệu mặc định ưu tiên Cao. `SupportJobs` mỗi phút tìm yêu cầu vừa quá hạn → báo nhân viên CSKH (mỗi yêu cầu một lần); gauge `shop_support_tickets_overdue` → cảnh báo `SupportTicketsOverdue` qua Alertmanager. Yêu cầu đã giải quyết tự đóng sau 3 ngày.
- **Chat realtime** qua SSE ([`SupportHub`](../services/support-service/src/main/java/com/shop/helpdesk/service/SupportHub.java)): kênh theo yêu cầu (khách + nhân viên đang mở) và kênh hàng đợi CSKH; chỉ đẩy sau khi transaction commit. Một instance – khi scale ngang cần phát qua `support-events` tới mọi instance.
- Đếm tin chưa đọc riêng cho khách / nhân viên; khách trả lời yêu cầu đã giải quyết → mở lại; đánh giá 1–5 sao một lần sau khi giải quyết. Thao tác của nhân viên (nhận xử lý, đổi trạng thái, ưu tiên) ghi audit.
- Vai trò mới `SUPPORT_AGENT` (tài khoản mẫu `support@shop.local`, tạo cả trên CSDL cũ): xem Dashboard, xử lý hàng đợi CSKH; `ANALYST` chỉ xem.

### Analytics bổ sung

| Chỉ số | Nguồn | Kỹ thuật |
|---|---|---|
| Giảm giá khuyến mãi ròng + số đơn hưởng ưu đãi | promotion-events: `PromotionApplied` (giảm > 0) cộng, `PromotionReleased` (đơn hủy) trừ | KTable aggregate |
| Yêu cầu hỗ trợ tạo mới / đã giải quyết | support-events | Bộ đếm (`TicketStatusChanged` → RESOLVED) |

## 10. Gợi ý sản phẩm & Dashboard khởi động nhanh (Ecommerce 2.3)

### Recommendation Service (cổng 8099, `recommendation_db`)

Bộ gợi ý **lai, học trực tuyến** từ luồng sự kiện – không có job huấn luyện theo lô, không gọi REST sang service khác:

| Nguồn | Học được gì |
|---|---|
| product-events | Danh mục (tên, danh mục, giá, ảnh, còn bán) – read-model `rec_products` |
| order-events (`OrderConfirmed`) | Cặp **mua cùng** (`rec_pairs` kind `BOUGHT`, +1 mỗi cặp trong một đơn), số đơn chứa sản phẩm, lượt mua theo ngày, hành vi `BUY` của khách, **chuyển đổi** từ gợi ý |
| user-activity-events | Cặp **cùng xem** (cùng khách trong 30 phút, kind `VIEWED`), lượt xem theo ngày (cả khách vãng lai), hành vi `VIEW` / `SEARCH` |
| cart-events (`CartItemAdded`) | Lượt thêm giỏ theo ngày, hành vi `CART` |
| review-events | Tổng/số điểm đánh giá đang hiển thị → hệ số chất lượng |

Mọi thống kê dùng `occurredAt` của sự kiện, có `IdempotencyGuard`; consumer đọc từ đầu topic nên khi triển khai lần đầu mô hình được dựng từ toàn bộ lịch sử. Bộ đếm tăng bằng `INSERT … ON CONFLICT DO NOTHING` + `UPDATE x = x + ?` (an toàn với 3 consumer thread).

Chấm điểm ([`Scoring`](../services/recommendation-service/src/main/java/com/shop/recommendation/engine/Scoring.java) – hàm thuần, có test):

- **Độ tương đồng item-item**: cosine `cùng(A,B) / √(n(A)·n(B))` nhân độ tin cậy `cùng / (cùng + 2)` – một cặp chỉ xuất hiện một lần không lấn át cặp có nhiều bằng chứng.
- **Nội dung** (cold start): cùng danh mục 60%, giá tương đương 25% (giảm về 0 khi chênh 4 lần), tên giống nhau 15% (Jaccard, bỏ dấu tiếng Việt).
- **Thịnh hành**: Σ (xem + 3×giỏ + 5×mua) × 0,5^(tuổi/2 ngày) trong 7 ngày.
- **Hồ sơ sở thích**: xem 1, giỏ 3, mua 5, tìm kiếm 0,5 × 0,5^(tuổi/3 ngày), trong 30 ngày.
- **Chất lượng**: điểm đánh giá trung bình Bayes (giả định 3,5★ × 5 đánh giá) → hệ số 0,9–1,1.
- **Đa dạng hóa**: mỗi danh mục tối đa ~1/3 danh sách "Dành cho bạn" trước khi bù.

"Dành cho bạn" = láng giềng (cùng xem 60% / mua cùng 40%) của tối đa 8 sản phẩm khách tương tác mạnh nhất + thịnh hành trong 2 danh mục quan tâm nhất + sản phẩm khớp 3 từ khóa tìm gần nhất; bỏ sản phẩm khách đã tương tác; thiếu thì bù bằng thịnh hành rồi sản phẩm mới. Mỗi gợi ý giữ **lý do** của thành phần đóng góp nhiều nhất.

**Đo hiệu quả**: mỗi lần trả gợi ý cộng `requests`/`impressions` cho vị trí (`rec_placement_stats`); frontend gửi `POST /clicks` khi khách bấm; `OrderConfirmed` chứa sản phẩm khách đã bấm trong 24 giờ → `conversions` + doanh thu (lượt bấm cuối, mỗi lượt bấm tính một lần). Metric `shop_recommendation_served_total`, `_clicks_total`, `_conversions_total` theo `placement`. Trang quản trị `/admin/recommendations` hiển thị CTR, chuyển đổi và giải thích gợi ý của từng khách.

**Danh mục cho service mới**: Kafka chỉ giữ message 7 ngày nên `ProductCreated` lúc seed dữ liệu đã mất; Product Service ([`CatalogRepublisher`](../services/product-service/src/main/java/com/shop/product/service/CatalogRepublisher.java)) phát lại trạng thái mọi sản phẩm (`ProductUpdated` / `ProductDiscontinued`) khi khởi động và mỗi 24 giờ (`CATALOG_REPUBLISH_INTERVAL`) – các consumer đều áp dụng như upsert nên vô hại.

**Tránh deadlock**: các đơn chứa cùng cặp sản phẩm được xử lý song song trên 3 partition; mọi transaction ghi theo cùng thứ tự `rec_daily` → `rec_product_stats` → `rec_pairs`, productId tăng dần.

Giới hạn: một instance tính trên toàn bộ danh mục trong bộ nhớ (phù hợp vài nghìn sản phẩm); giá trong gợi ý là giá niêm yết (flash sale hiển thị ở frontend); đơn bị hủy sau khi xác nhận không trừ khỏi ma trận mua cùng.

### Dashboard khởi động nhanh

Trước đây mỗi lần khởi động, `AnalyticsEventsConsumer` đọc lại **toàn bộ** `analytics-events` (lớn dần theo thời gian, mỗi message một lệnh upsert) → Dashboard mất vài phút mới có số liệu mới nhất. Nay:

1. `DashboardState` ghi nhận offset cuối đã áp dụng của từng partition; `DashboardSnapshotStore` mỗi 15 giây (và khi tắt) lưu trạng thái + offset + id của topic vào bảng `dashboard_snapshot` (JSON). Trạng thái được áp dụng trước rồi mới ghi nhận offset, nên snapshot chụp giữa hai bước chỉ khiến một message được đọc lại (áp dụng idempotent), không bao giờ bỏ sót.
2. Khởi động: nạp snapshot trước khi listener chạy → Dashboard có số liệu ngay; khi được gán partition, consumer `seek` tới offset + 1, chỉ đọc phần phát sinh sau snapshot.
3. An toàn: partition chưa có trong snapshot, topic bị tạo lại (id khác), snapshot hỏng hoặc khác định dạng → dựng lại từ đầu như cũ. Message chồng lấn được áp dụng idempotent. Tắt bằng `DASHBOARD_SNAPSHOT_ENABLED=false`.

## 11. Bảo mật và độ tin cậy (Ecommerce 2.4)

### Phiên đăng nhập và thu hồi token

```mermaid
sequenceDiagram
    participant B as Trình duyệt
    participant G as Gateway
    participant A as Auth Service
    participant R as Redis
    B->>A: đăng nhập
    A-->>B: access token 15 phút (bộ nhớ) + refresh token (cookie HttpOnly, SameSite=Strict)
    B->>G: API + access token (mang sid)
    G->>R: phiên sid bị thu hồi chưa?
    G-->>B: 401 nếu đã thu hồi
    B->>A: POST /refresh (cookie)
    A-->>B: access token mới, refresh token xoay vòng
    Note over A,R: đăng xuất / đổi mật khẩu / khóa / đổi vai trò → CSDL + Redis
```

- **CSDL là nguồn sự thật** (`user_sessions`, chỉ lưu bản băm của refresh token). Redis chỉ báo cho Gateway các phiên bị thu hồi trong 16 phút gần nhất; `RevocationPublisher.Resync` ghi lại mỗi 15 giây nên Redis lỗi hoặc khởi động lại vẫn tự hồi phục.
- **Redis lỗi**: khách vẫn được phục vụ (rủi ro tối đa 15 phút), nhân viên bị từ chối 503; cảnh báo `RevocationCheckFailing`.
- **Chống trộm refresh token**: token cũ bị dùng lại sau 30 giây ân hạn (dành cho nhiều tab) → thu hồi cả phiên + audit.
- **SSE**: Gateway cắt luồng khi token hết hạn hoặc phiên bị thu hồi (kiểm tra lại mỗi 15 giây). Token trên URL chỉ được nhận ở đường dẫn `.../stream`, bị gỡ trước khi chuyển tiếp, và Nginx không ghi query string vào log.
- Đây là ngoại lệ có chủ đích của nguyên tắc "service chỉ giao tiếp qua Kafka": thu hồi cần hiệu lực tức thì và Gateway không có Kafka consumer.

### Mật khẩu, email, MFA

- Mọi lần sai (mật khẩu, mã MFA, mật khẩu hiện tại) cộng vào **một** bộ đếm, tăng nguyên tử trong SQL; mật khẩu đúng chưa đặt lại bộ đếm cho tới khi qua MFA – nếu không, kẻ biết mật khẩu dò mã MFA không giới hạn.
- TOTP (RFC 6238): bí mật mã hóa AES-256-GCM bằng `MFA_KEY` (ngoài CSDL, gắn với từng tài khoản); mỗi mã và mỗi mã khôi phục dùng một lần. `AUTH_MFA_REQUIRED_ROLES` bắt buộc theo vai trò: chưa thiết lập thì token chỉ có vai trò tạm `MFA_SETUP`.
- Email chứa token được auth-service **gửi thẳng qua SMTP**, không qua Kafka: nếu phát sự kiện, token sẽ nằm dạng rõ trong outbox và topic. Token nằm sau dấu `#` nên không lên máy chủ; link dùng `PUBLIC_URL`, không theo header Host.
- Audit thất bại ghi trong cùng transaction (`recordFailureInTransaction`). Trước đó mỗi lần đăng nhập sai giữ một kết nối và xin kết nối thứ hai: vài lần sai đồng thời làm cạn pool 5 kết nối và treo auth-service.

### Bí mật và bề mặt mạng

- Không còn mật khẩu / secret mặc định: `docker compose` từ chối chạy khi thiếu, `JwtService` từ chối giá trị mẫu. `scripts/init-env` sinh `.env` và đồng bộ mật khẩu vào volume PostgreSQL / Grafana đã có.
- `docker-compose.yml` chỉ publish website (3000). Cổng cho máy phát triển (CSDL, Kafka, Grafana… trên 127.0.0.1) nằm ở `docker-compose.dev.yml`, nạp qua `COMPOSE_FILE` trong `.env`.
- Nginx ở mạng `edge`, chỉ thấy Gateway. **Chỉ trọn vẹn khi không nạp file dev**: Docker cho mọi mạng đi vào cổng đã publish của container, kể cả khi chỉ publish ra 127.0.0.1.
- **Còn lại**: Kafka trong mạng Docker chưa xác thực, mọi service dùng chung một tài khoản PostgreSQL; service phía sau tin header `X-User-*`. Ai chiếm được một container nội bộ vẫn giả mạo được service khác. Chạy thật cần thêm SASL/ACL, tài khoản CSDL riêng và HTTPS phía trước cổng 3000.

### Sao lưu

Container `backup` ([`backup.sh`](../infra/backup/backup.sh)) mỗi 24 giờ `pg_dump` mọi database vào `backups/`, kiểm tra checksum, **khôi phục thử từng file**, rồi mới xoay vòng (giữ 7 bản). Chỉ số `shop_backup_*` + cảnh báo `BackupFailing`, `BackupTooOld`, `BackupMetricsMissing`. Bản sao lưu nằm **cùng máy**: cần chép ra nơi khác để chống hỏng ổ đĩa.

### Dọn dữ liệu và CI

- `ProcessedEventCleaner` (service-support) xóa dấu "đã xử lý" quá 30 ngày; từ chối cấu hình dưới 15 ngày vì phải dài hơn thời gian Kafka giữ message.
- GitHub Actions ([`ci.yml`](../.github/workflows/ci.yml)): toàn bộ test kèm PostgreSQL thật, **báo đỏ nếu có test bị bỏ qua**, typecheck + build frontend, kiểm tra cấu hình, cổng mở, sao lưu → khôi phục.


## 12. Chạy nhiều bản sao (scale ngang – bước chuẩn bị cho Kubernetes)

Trước đây mỗi service ngầm giả định "chỉ có một instance". Chạy 2 bản sao (`docker compose up --scale`, hay `replicas: 2` trên Kubernetes) sẽ gây lỗi ở các chỗ sau; bảng ghi cách đã xử lý:

| Thành phần | Vấn đề khi ≥ 2 bản sao | Cách xử lý |
|---|---|---|
| `OutboxRelay` (mọi service) | Mọi bản sao cùng quét bảng outbox → gửi trùng, và gửi xen kẽ có thể **đảo thứ tự** sự kiện của cùng một đơn | **Bầu leader** bằng khóa `outbox-relay` (`ClusterLock`): chỉ leader gửi, gia hạn khóa trong lúc quét; tắt bình thường → nhả khóa ngay đầu quá trình tắt, bản sao khác tiếp quản sau ~1,5–2,5 giây; chết đột ngột → sau 15–32 giây (khi khóa hết hạn). Metric `shop_outbox_relay_leader`, cảnh báo `OutboxRelayNoLeader` / `OutboxRelayMultipleLeaders` |
| Job định kỳ: hủy đơn quá hạn, SLA hỗ trợ + tự đóng, phát lại danh mục, seed khuyến mãi, dọn gợi ý / phiên / outbox / processed_events, snapshot Dashboard | Chạy N lần mỗi chu kỳ (báo SLA trùng, phát lại danh mục N lần...) | `ClusterLock.runIfFree(tên, maxRun, minHold, task)`: một bản sao chạy mỗi chu kỳ, giữ khóa thêm `minHold` để bản sao có lịch lệch vài giây không chạy lại |
| Seed lúc khởi động (`DataSeeder`, `AccountSeeder`, `SampleImageMigration`) | Hai bản sao cùng thấy DB trống → tạo trùng / lỗi unique làm hỏng khởi động | `ClusterLock.runExclusively`: lần lượt từng bản sao; bản sao sau thấy dữ liệu đã có |
| SSE thông báo (`SseHub`) và chat hỗ trợ (`SupportHub`) | Người dùng nối SSE vào bản sao A, sự kiện được xử lý ở bản sao B → không nhận được | `ClusterBroadcast` qua **Redis Pub/Sub** (`shop.cluster.broadcast=redis`): mỗi lần đẩy được phát tới mọi bản sao, bản sao giữ kết nối thì gửi xuống. Gửi và giao tin đều trên một luồng riêng nên tin từ cùng một bản sao giữ đúng thứ tự (mặc định Spring giao mỗi tin trên một luồng mới → tin chat đảo thứ tự). Redis lỗi → vẫn đẩy cho client của bản sao hiện tại, đăng ký lại kênh mỗi 5 giây |
| Dashboard (`AnalyticsEventsConsumer`) | Chung consumer group → mỗi bản sao chỉ được chia một phần partition → Dashboard **thiếu số liệu** | Group riêng cho từng bản sao (`analytics-dashboard.<instance>`), **không commit offset** (vị trí đã nằm trong snapshot) → không để lại group mồ côi có lag |
| Thư mục trạng thái Kafka Streams | Hai bản sao dùng chung volume → Kafka Streams khóa thư mục, bản sao thứ hai lỗi | Thư mục con theo hostname; thư mục của container đã bị thay thế được dọn sau 2 ngày (`StreamsStateDirs`) |
| `SupportSchemaInitializer` | Nhiều bản sao cùng `CREATE TABLE IF NOT EXISTS` trên DB trống → PostgreSQL có thể báo trùng | Thử lại một lần |
| Prometheus | `static_configs` phân giải tên một lần mỗi lần scrape → chỉ thấy một bản sao ngẫu nhiên | `dns_sd_configs` (scrape từng bản sao); `ServiceDown` so với danh sách service mong đợi (service chết hết bản sao thì biến mất khỏi DNS, `up == 0` không bao giờ xuất hiện); thêm `ServiceInstanceDown` cho từng bản sao |
| Nginx → Gateway | `proxy_pass http://api-gateway:8080` phân giải một lần lúc khởi động → chỉ một bản sao Gateway | `resolver` + biến: phân giải lại mỗi 10 giây, chia đều các IP. `NGINX_RESOLVER` / `GATEWAY_UPSTREAM` là biến môi trường (Kubernetes đặt khác Docker) |

Không cần sửa: Gateway (rate limit và phiên thu hồi đã ở Redis), Kafka consumer (consumer group tự chia partition), Kafka Streams (cùng `application.id` tự chia task), cache gợi ý (mỗi bản sao tự làm mới theo TTL), cache sản phẩm (Redis). Các xử lý vốn đã idempotent (`IdempotencyGuard`, `@Version`) vẫn là lưới an toàn cuối cùng.

### ClusterLock

Bảng `shop_locks(name, locked_by, locked_at, locked_until)` trong DB của chính service (thời điểm dạng epoch millis, không phụ thuộc múi giờ). Lấy khóa là **một câu UPDATE có điều kiện** (`locked_until <= now OR locked_by = tôi`), chưa có dòng thì `INSERT ... ON CONFLICT DO NOTHING` → hai bản sao tranh nhau thì chỉ một câu thành công (đã kiểm tra trên PostgreSQL thật với 8 luồng tranh khóa, `ClusterLockPostgresTest`). Khóa luôn có hạn nên bản sao chết không làm kẹt vĩnh viễn. Định danh bản sao = hostname (id container / tên pod) + pid. Cùng ý tưởng với thư viện ShedLock, viết gọn để SQL chạy trên cả PostgreSQL và H2.

### Tắt bình thường (rolling update)

Khi nhận SIGTERM, Spring dừng các `SmartLifecycle` theo phase từ cao xuống thấp rồi mới hủy bean. `OutboxRelay` có phase cao nhất nên **nhả khóa đầu tiên** (chờ bản ghi đang gửi xong, sau đó không lấy lại khóa nữa), trước khi dừng ~20 Kafka consumer (vài giây) và web server. Phiên bản đầu nhả khóa trong `destroy()` – đo thực tế Docker Desktop SIGKILL sau 3,6 giây, JVM chưa tới bước hủy bean, bản sao còn lại phải chờ khóa hết hạn (~28 giây). Compose đặt `stop_grace_period: 30s` cho mọi service Java (bằng mặc định `terminationGracePeriodSeconds` của Kubernetes) để consumer kịp commit offset và đóng kết nối.

### Kết quả kiểm tra end-to-end (4 service × 2 bản sao, simulator chạy liên tục)

| Kiểm tra | Kết quả |
|---|---|
| Prometheus thấy từng bản sao (`dns_sd_configs`) | 8 target cho 4 service đã scale, 19/19 service UP |
| Leader outbox | Mỗi service đúng 1 bản sao `shop_outbox_relay_leader = 1` |
| `docker stop` leader order-service | SIGTERM → nhả khóa sau ~1,1 giây → bản sao kia làm leader sau ~2,5 giây; JVM thoát sạch (exit 143) |
| `docker kill` (SIGKILL) leader | Bản sao kia tiếp quản sau 17 giây (lý thuyết 15–32 giây) |
| Trùng sự kiện qua 2 lần failover | 0 `eventId` trùng trên `order-events` |
| SSE thông báo: gửi vào bản sao A, client nối vào A và B | 20/20 vòng, cả hai chiều, mỗi client nhận đúng 1 lần |
| Đối chứng: tắt Redis | Bản sao A vẫn nhận, B **không** nhận (chứng minh bài kiểm tra phát hiện được lỗi), bật lại Redis → tự đăng ký lại kênh |
| Chat hỗ trợ: tạo ticket + 2 tin nhắn ở A, nghe ở B | Hàng đợi B thấy ticket mới, B nhận 2 tin đúng thứ tự |
| Dashboard analytics | Hai bản sao trả snapshot giống hệt nhau (tạm dừng simulator khi so); group `analytics-dashboard.<id>` không commit offset |
| Tắt hết bản sao của review-service | `ServiceDown` firing sau `for: 3m`; `ServiceInstanceDown` bị Alertmanager inhibit |

### Giới hạn còn lại

- Mỗi topic có 3 partition: thêm bản sao chỉ tăng tốc tiêu thụ tới tối đa 3 consumer / group (bản sao thứ 2 với `concurrency=3` đã đủ 6 consumer – một nửa ngồi chờ, nhưng là dự phòng khi bản sao kia chết). Muốn xử lý song song hơn cần tăng `shop.kafka.partitions` (chỉ áp dụng cho topic mới tạo).
- Redis Pub/Sub giao "nhiều nhất một lần": bản sao đang khởi động lại lỡ tin, trình duyệt nối lại SSE và tải lại dữ liệu từ API.
- `simulator-service` là công cụ tạo tải, luôn chạy **một** bản sao.
- File `docker-compose.dev.yml` publish cổng 8080 của Gateway nên không `--scale api-gateway` được khi nạp file dev (Kubernetes không bị giới hạn này).

### Thử

```bash
docker compose up -d --build
docker compose up -d --scale order-service=2 --scale notification-service=2 --scale support-service=2 --scale analytics-service=2
# Grafana → hàng "Nhiều bản sao": số bản sao theo service, bản sao nào đang gửi outbox
docker stop shop-platform-order-service-1   # nếu nó là leader: bản sao còn lại tiếp quản outbox sau ~2 giây
docker kill shop-platform-order-service-2   # chết đột ngột: tiếp quản khi khóa hết hạn (≤ 32 giây)
docker compose up -d --scale order-service=1 ...   # thu nhỏ lại
```

## 13. Quản lý schema bằng Flyway

Trước đây Hibernate `ddl-auto: update` tự sửa schema khi khởi động. Cách đó không xóa hay đổi tên cột, không sửa CHECK của cột enum (phải vá bằng `OrderSchemaPatches` / `LoyaltySchemaPatches`), không để lại lịch sử, không review được SQL, và nhiều bản sao cùng khởi động sẽ cùng sửa schema một lúc. Giờ mỗi service có migration riêng:

```
services/<service>/src/main/resources/db/migration/
  V1__baseline.sql        schema tại thời điểm chuyển sang Flyway
  V2__<mo_ta>.sql         thay đổi tiếp theo...
```

- Flyway (dependency của `service-support`, nên service nào có DB cũng có) chạy migration khi khởi động, **trước** Hibernate. Hibernate chỉ còn `ddl-auto: validate`: entity không khớp bảng thì service không khởi động.
- Lịch sử nằm trong bảng `flyway_schema_history` của từng DB (phiên bản, checksum, ai/lúc nào chạy).
- **Nhiều bản sao**: Flyway giữ khóa advisory của PostgreSQL trong lúc migrate, các bản sao khác chờ rồi thấy migration đã xong. Có test `FlywayMigrationPostgresTest`: 4 "bản sao" migrate đồng thời, mỗi migration chạy đúng một lần.
- Bảng của thư viện (`outbox_events`, `processed_events`, `shop_locks`) vẫn do `SupportSchemaInitializer` tạo (`IF NOT EXISTS`, dùng chung cho mọi service). Muốn đổi các bảng này thì viết câu lệnh chạy lặp lại được (vd. `ADD COLUMN IF NOT EXISTS`) ngay trong initializer.

### V1 – chuyển một hệ thống đang chạy sang Flyway

V1 của 15 service JPA được **sinh từ chính entity** (Hibernate xuất DDL dialect PostgreSQL qua `jakarta.persistence.schema-generation.scripts`), rồi chỉnh để chạy được trên DB đã có:

| Vấn đề | Cách xử lý |
|---|---|
| DB đang chạy đã có bảng | `CREATE TABLE / INDEX ... IF NOT EXISTS`; khóa ngoại viết trong `CREATE TABLE` (bảng cha trước) vì PostgreSQL không có `ADD CONSTRAINT IF NOT EXISTS` |
| Flyway từ chối DB có bảng mà không có lịch sử | `baseline-on-migrate` với **mốc 0** (`FlywayDefaultsEnvironmentPostProcessor`). Mốc mặc định là 1 thì V1 bị bỏ qua: DB mới (nơi `SupportSchemaInitializer` đã tạo bảng outbox) sẽ thiếu toàn bộ bảng nghiệp vụ – đã thử đổi về 1 thì test đỏ đúng lỗi này |
| CHECK của cột enum | Bỏ khỏi V1 (thêm giá trị enum không cần migration, giá trị hợp lệ do enum Java kiểm soát); cuối V1 `DROP CONSTRAINT IF EXISTS` để DB cũ cùng dạng với DB mới. Thay cho hai lớp `*SchemaPatches` đã xóa |
| `@Column(unique = true)` | DDL `create` viết `unique` trên cột (PostgreSQL đặt tên `users_email_key`), còn `update` đã đặt tên Hibernate `uk6dotk…`. V1 dùng đúng tên Hibernate để migration sau `drop constraint <tên>` được trên mọi DB |

**Kiểm tra lệch (drift)** trước khi áp dụng: áp V1 lên DB trống trên PostgreSQL thật (2 lần, để chắc chạy lặp được), rồi so cột / kiểu / null / identity / index / ràng buộc với 15 DB đang chạy. Lần đầu lệch 24 điểm (đúng 6 ràng buộc unique khác tên, mỗi cái hiện ở 4 dòng); sau khi dùng tên Hibernate: **lệch 0** trên cả 15 service. analytics và recommendation vốn dùng `schema.sql` (`IF NOT EXISTS`) – file đó trở thành V1 của chúng.

### Viết migration mới

1. Tạo `V<số tiếp theo>__<mo_ta>.sql` trong service đó (hai dấu gạch dưới; sai tên thì service lỗi khi khởi động nhờ `validate-migration-naming`).
2. Sửa entity cho khớp. Test của service chạy migration trên H2 rồi `validate` → migration và entity lệch nhau thì test đỏ (đã thử xóa một cột trong V1 của cart: `Schema-validation: missing column [updated_at]`). SQL phải chạy được trên cả PostgreSQL và H2 (`MODE=PostgreSQL`).
3. **Không sửa file đã phát hành** – Flyway so checksum và từ chối khởi động. Sửa sai bằng một migration mới.
4. Rolling update có lúc bản cũ và bản mới cùng chạy trên một schema, nên đổi schema theo kiểu **mở rộng – thu hẹp**:
   - thêm cột: cho phép NULL hoặc có `DEFAULT` (bản cũ không ghi cột này);
   - đổi tên / xóa cột: phiên bản N thêm cột mới và ghi cả hai, phiên bản N+1 đọc cột mới, phiên bản N+2 mới xóa cột cũ;
   - index trên bảng lớn: `CREATE INDEX CONCURRENTLY` trong file riêng có dòng `-- flyway:executeInTransaction=false`.
5. Flyway bản miễn phí không có "undo": lùi phiên bản bằng migration tiến (V5 hoàn tác V4) hoặc khôi phục từ backup (§11).

Test thay `ddl-auto=create-drop` bằng `shop.flyway.clean-before-migrate=true` + `spring.flyway.clean-disabled=false`: xóa sạch schema rồi chạy lại migration mỗi khi một context khởi động. Phải bật cả hai; Flyway mặc định cấm `clean`, nên lỡ đặt thuộc tính thứ nhất ở môi trường thật thì service lỗi chứ không xóa dữ liệu.

### Kết quả kiểm tra khi chuyển sang Flyway

| Kiểm tra | Kết quả |
|---|---|
| Toàn bộ test (`mvn verify`) – mọi service chạy migration trên H2 rồi `validate` | 191 test xanh (gồm 3 test PostgreSQL của Flyway), 0 bỏ qua |
| `FlywayMigrationPostgresTest` (PostgreSQL thật, 4 bản sao migrate đồng thời: DB cũ có dữ liệu, DB mới chỉ có bảng outbox, DB trống) | 3/3 xanh; đổi mốc về 1 → đỏ (`relation "items" does not exist`) |
| Nâng cấp 17 DB đang chạy (≈8.200 đơn) | Mỗi DB `0:BASELINE → 1:SQL`, không mất dòng nào, 0 CHECK enum còn lại, saga chạy tiếp (kể cả `UNDER_REVIEW`), outbox không tồn đọng |
| order / support chạy 2 bản sao trên DB chưa có lịch sử | Bản sao đầu migrate, bản sao sau thấy `up to date` (lần này hai bản sao khởi động lệch nhau ~15 giây nên không tranh khóa thật – trường hợp tranh khóa do test PostgreSQL ở trên chứng minh) |
| Cài mới hoàn toàn (project compose riêng, volume trống) | 17/17 service tạo schema bằng V1, `validate` trên PostgreSQL qua, seed chạy, đơn đi tới `CONFIRMED` |
| Khởi động lại | `Schema "public" is up to date` – không chạy lại gì |

## 14. Triển khai lên Kubernetes (Helm)

Chart [`deploy/helm/shop`](../deploy/helm/shop) triển khai cả hệ thống: 19 service, frontend, PostgreSQL, Kafka (KRaft), Redis, Mailpit. Danh sách service nằm trong `values.yaml` (`services.<tên>`: `port`, `db`, `uses`, `secretEnv`, `env`). Từ danh sách đó chart tự sinh:
- Deployment, Service, PodDisruptionBudget (khi ≥ 2 bản sao) cho từng service;
- biến `*_SERVICE_URL` cho Gateway;
- danh sách database cần tạo;
- nhãn mà NetworkPolicy dùng.

Thêm service mới chỉ cần thêm một mục.

```bash
docker compose stop                                   # nhường RAM (~6,5 GB cho cả cụm)
bash deploy/local/k3d-up.sh                           # tạo cụm k3d, nạp ảnh, tạo Secret từ .env, helm install
bash deploy/local/k3d-up.sh --set replicas.order-service=2    # chạy lại = helm upgrade
kubectl -n shop get pods                              # website: http://localhost:8000
bash deploy/local/k3d-down.sh                         # xóa cụm
```

### Từ Docker Compose sang Kubernetes

| Compose | Kubernetes |
|---|---|
| `depends_on: condition: service_healthy` | `initContainer` chờ cổng TCP của PostgreSQL / Kafka / Redis (`shop.waitFor`) |
| `healthcheck` | `startupProbe` (cho JVM tới 6 phút khi cả cụm khởi động), `livenessProbe` `/actuator/health/liveness`, `readinessProbe` `/actuator/health/readiness`. Liveness **không** kiểm tra DB/Kafka: hạ tầng chập chờn chỉ làm pod bị rút khỏi Service (readiness), không bị khởi động lại hàng loạt |
| `stop_grace_period: 30s` | `terminationGracePeriodSeconds: 30` + `preStop: sleep 5` (đợi Service/Ingress gỡ pod trước khi Spring nhận SIGTERM) + `maxUnavailable: 0` |
| `.env` | Secret `shop-secrets` tạo **ngoài** Helm (`secrets.existingSecret`) → mật khẩu không nằm trong lịch sử release. Mỗi service chỉ nhận khóa nó cần (`secretEnv`): `jwt-secret` chỉ cho gateway và auth |
| mạng `edge` / `default` | NetworkPolicy (bên dưới) |
| `db-init` chạy mỗi lần `up` | `initdb` lần cài đầu + Job hook `pre-upgrade` khi `helm upgrade`. SQL truyền thẳng vào Job vì hook chạy trước khi ConfigMap mới được áp |
| cổng 3000 của frontend | Ingress (Traefik của k3s) → frontend; Nginx phân giải Gateway qua `kube-dns` lúc chạy |

Mọi pod JVM:
- `runAsNonRoot` (uid 1001 của image), `readOnlyRootFilesystem` (`/tmp` là `emptyDir`), bỏ mọi capability, `seccompProfile: RuntimeDefault`, không mount token ServiceAccount;
- `requests` 288Mi / `limits` 512Mi (RSS đo được 200–300 MiB), không giới hạn CPU vì JVM bị throttle thì khởi động rất lâu.

### NetworkPolicy

Mặc định chặn mọi kết nối vào (`default-deny-ingress`), rồi mở từng đường: Ingress controller → frontend → gateway → service nghiệp vụ. Pod có nhãn `shop.local/uses-<postgres|kafka|redis|smtp>` mới vào được hạ tầng tương ứng; các nhãn này do chart gắn theo `uses` trong values. Đã kiểm bằng pod thử, cùng một image, chỉ khác nhãn:

| Pod thử | postgres | kafka | redis | order-service | api-gateway | frontend |
|---|---|---|---|---|---|---|
| không nhãn | chặn | chặn | chặn | chặn | chặn | chặn |
| `uses-postgres`, `uses-redis` | **mở** | chặn | **mở** | chặn | chặn | chặn |
| `component=gateway` | chặn | chặn | chặn | **mở** | chặn | chặn |

Giới hạn:
- Chính sách dựa trên nhãn, nên ai được quyền tạo pod trong namespace thì tự gắn được nhãn. Phải kèm RBAC chặt.
- Chiều ra (egress) đang mở, vì pod cần DNS và có thể gọi Slack/Telegram khi bật cảnh báo.
- Thực thi NetworkPolicy cần CNI hỗ trợ. k3s có sẵn (đã kiểm ở trên); với cụm khác cần kiểm lại bằng pod thử như bảng trên – có cụm tạo object NetworkPolicy nhưng không thực thi.

### Bẫy đã gặp khi chạy thật

- **`enableServiceLinks: false`**. Kubernetes tiêm biến `<SERVICE>_PORT=tcp://10.43.x.x:6379` cho mọi Service trong namespace. Service đọc `${REDIS_PORT:6379}` sẽ nhận nhầm giá trị đó, và script khởi động của image Kafka cũng hiểu sai `KAFKA_PORT`.
- **`helm lint` không bắt được khóa YAML trùng** (`app.kubernetes.io/instance` có trong cả hai nhóm nhãn). `kubeconform -strict` bắt được: 43/60 manifest lỗi. CI chạy cả hai.
- **Nạp ảnh vào k3d**:
  - Với containerd image store của Docker Desktop, `docker save` ảnh nhiều kiến trúc gây lỗi `content digest not found`, nên phải `docker save --platform linux/<arch>`.
  - k3d vẫn in `Successfully imported` khi việc nạp lỗi, nên script tự kiểm tra từng ảnh trong node.

### Kết quả kiểm tra trên k3d (k3s v1.35, một node)

| Kiểm tra | Kết quả |
|---|---|
| `helm lint` + `kubeconform -strict` (K8s 1.35) | 60/60 manifest hợp lệ (62/62 với 2 bản sao + mở metrics) |
| Cài từ đầu | 24/24 pod sẵn sàng sau ~3 phút, 0 lần khởi động lại; Flyway tạo schema 17 DB |
| Từ ngoài vào qua Ingress (`localhost:8000`) | Trang chủ 200, đăng nhập lấy được token, 21 sản phẩm, API ADMIN 200; không token → 401 |
| Saga trong cụm | Đơn của simulator đi tới `CONFIRMED`, outbox không tồn đọng |
| `kubectl rollout restart` gateway (1 bản sao) giữa lúc gọi API liên tục | 89/89 request trả 200. Đối chứng: xóa thẳng pod gateway → 7 lỗi 502 + 1 timeout |
| `helm upgrade` lên 2 bản sao (order, notification, support) | Hook `db-init` chạy xong (qua được NetworkPolicy), có PDB, đúng 1 leader outbox (định danh = tên pod) |
| RAM | 27 pod ~6,4 GB; node 79% |

Bước tiếp theo:
- giám sát trong cụm (kube-prometheus-stack + ServiceMonitor thay cho `dns_sd_configs`);
- ~~CI build và đẩy ảnh lên registry~~ – xong, xem mục 15;
- HPA cho gateway;
- Kafka 3 broker hoặc Kafka được quản lý;
- triển khai lên cloud.

## 15. CI/CD và GitOps (GHCR + Argo CD)

Từ bước này, cụm Kubernetes không nhận `helm upgrade` từ người nữa. **Git là nguồn sự thật duy nhất**: CI build và kiểm tra ảnh rồi ghi tag mới vào git; Argo CD chạy trong cụm và đưa cụm về đúng như git. Cách dùng hằng ngày nằm trong [deploy/gitops/README.md](../deploy/gitops/README.md).

```
push main → ci.yml: backend │ frontend │ helm │ config │ images → scan ──→ deploy
                                                   (GHCR)  (Trivy)   commit "deploy(k3d): sha-…"
                                                                            ↓
                                                Argo CD (hỏi git mỗi ~60 s) → cuộn theo đợt
```

### Build ảnh (`docker-bake.hcl`)

- **Build cả 20 ảnh bằng một lệnh `docker buildx bake`.** Stage Maven giống nhau ở 19 ảnh service, nên BuildKit chỉ chạy nó một lần. Đo bằng cách ép build lại: 1 lượt `mvn package` mất 245 giây, 18 target còn lại báo `CACHED`.
- **`FROM --platform=$BUILDPLATFORM` ở stage build.** Ảnh arm64, dành cho máy ARM trên cloud, chỉ phải giả lập QEMU cho stage cuối gồm vài lệnh nhẹ. 20 ảnh × 2 kiến trúc build trong 1 phút 56 giây (cache ấm). Ảnh arm64 chạy được Java 21 dưới QEMU.
- **Tên và tag ảnh.** Tên là `ghcr.io/<chủ>/<repo>/<service>`, tag `sha-<7 ký tự commit>` là bất biến và truy ngược được về commit; ngoài ra có `main` và `latest`. Ảnh kèm SBOM và provenance. Pull request chỉ build amd64, không push.
- **Luôn ghi `-f docker-bake.hcl`.** Nếu thiếu, bake tự đọc thêm `docker-compose.yml` và gộp các target trùng tên. CI so danh sách target với `services:` của chart.

### Quét lỗ hổng (Trivy)

Lần quét đầu tiên trên ảnh hiện có, Trivy báo CRITICAL ở mọi ảnh, chủ yếu do Spring Boot 3.5.6, Tomcat, Netty, Spring Cloud Gateway (có CVE-2025-41243), bcprov và nginx 1.27-alpine. Đã xử lý như sau:

| Bước | order-service (CRITICAL/HIGH) | api-gateway | frontend |
|---|---|---|---|
| Ban đầu | 9 / 31 | 6 / 35 | 3 / 77 |
| Spring Boot 3.5.16, Spring Cloud 2025.0.3 | 7 / 10 | 4 / 11 | — |
| Ghim `tomcat.version`, `netty.version`, `bouncycastle.version` (bản vá cùng dòng) | 2 / 9 | 2 / 5 | — |
| nginx 1.30-alpine + `apk upgrade` | — | — | 0 / 0 |

2–3 CVE còn lại thuộc Spring Framework 6.2 và chỉ được vá ở 7.x, tức là phải lên Spring Boot 4. Đã kiểm tra code không dùng các tính năng bị ảnh hưởng (XsltView, SSE kèm view fragment, WebFlux functional endpoint trên DispatcherServlet), nên các CVE này được ghi vào `.trivyignore.yaml` kèm lý do và **hết hạn ngày 31/03/2027**.

Chính sách chặn: còn CRITICAL đã có bản vá thì job `deploy` không chạy. HIGH chỉ được báo trong bảng tóm tắt. Đối chứng: bỏ file ignore thì Trivy trả exit 1. 191 test vẫn qua sau khi nâng thư viện.

### Deploy = một commit

Job `deploy` chỉ chạy khi mọi job khác đều qua. Nó dùng `yq` sửa `image.tag` trong `deploy/gitops/envs/k3d/values.yaml` (diff đúng 1 dòng) rồi push lên `main`.

- **Không quay về bản cũ.** Nếu lượt CI chạy sau mang commit là tổ tiên của bản đang chạy, job bỏ qua. Đã thử với một repo git tạm: chạy lại bản cũ hoặc trùng thì bỏ qua; bản mới hơn hoặc lần đầu (tag `sha-0000000`) thì cập nhật.
- **Không tạo vòng lặp CI.** Commit đẩy bằng `GITHUB_TOKEN` không kích hoạt workflow mới.

### Argo CD

- **Application.** `apps/shop.yaml` dùng hai nguồn: chart, và `$values` để đọc file values ngoài thư mục chart. Bật `automated` + `prune` + `selfHeal`. Bí mật không nằm trong git; script tạo Secret từ `.env`.
- **Thứ tự đồng bộ.**
  - Sóng -1: Postgres, và job `db-init` (hook `Sync`, tự chờ `pg_isready`).
  - Sóng 0: hạ tầng còn lại và frontend.
  - Các service: chia **đợt** theo `rolloutBatchSize` (mặc định 5, môi trường k3d dùng 3); Argo CD chờ đợt trước Healthy mới chuyển sang đợt sau.
- **Nhận quản lý cụm đang chạy bằng Helm.** `argocd-up.sh` chỉ xóa hồ sơ release của Helm (giữ tài nguyên) và các PDB, rồi tạo Application. Từ đó `k3d-up.sh` từ chối chạy trên cụm này.

### Kiểm tra trên k3d (một node, máy ảo Docker 10 GB / 16 vCPU)

Thử trước khi có GitHub thật: Gitea tạm trong cụm đóng vai GitHub; ảnh build với đúng tên GHCR rồi nạp sẵn vào node.

| Kiểm tra | Kết quả |
|---|---|
| `argocd-up.sh` trên cụm đang chạy bằng Helm | Argo CD v3.6.4 cài trong ~1 phút; nhận quản lý namespace `shop`; `db-init` chạy ở sóng -1 trước các service |
| Commit `deploy(k3d): sha-local2` | ~2 phút sau commit, Argo CD bắt đầu đồng bộ (đang chờ hết backoff vì repo vừa không truy cập được); 5,5 phút sau commit toàn hệ thống Healthy với ảnh mới; website, đăng nhập, API ADMIN, UI Argo CD (`argocd.localhost:8000`) đều 200 |
| Khởi động nguội theo đợt (19 service từ 0 bản sao) | Đợt 5: 4 đợt xong trong 2 phút 50 giây; đợt 3: 7 đợt trong ~5 phút, không lần khởi động lại nào |
| `git revert` commit deploy (rollback) | Argo CD áp lại tag cũ cho mọi Deployment chỉ từ commit đó. Lượt này trùng lúc cụm quá tải (dòng dưới) nên phải tạm tắt auto-sync để cứu cụm; khi bật lại, cụm về đúng tag cũ theo git |
| Gọi API liên tục khi **không** cuộn bản mới | 529/530 trả 200 |
| Gọi API liên tục khi cuộn **cả 19 service** sang bản mới | Tất cả cùng lúc: **74 % lỗi**, cụm rơi vào vòng xoáy khởi động lại, phải can thiệp. Đợt 5 + liveness cũ: ~50 % lỗi, 39 pod bị liveness giết. Đợt 3 + liveness khoan dung: không còn vòng xoáy, nhưng vẫn ~34 % request timeout (dừng giữa chừng) |

**Kết luận trung thực.** Cơ chế GitOps chạy đúng: đồng bộ, thứ tự sóng, hook, nhận quản lý cụm, rollback bằng `git revert`, chặn quay về bản cũ. Nhưng **cụm một node trên laptop không cuộn được cả 19 JVM mà không gián đoạn**. Mỗi đợt JVM khởi động làm CPU tranh chấp tới 65–87 % (PSI) và đẩy bộ nhớ ra swap, nên các pod đang phục vụ trả lời chậm quá 5 giây.

Ở bước 4, cuộn một service (gateway) vẫn đạt 89/89 request thành công. Trên cụm nhiều node, hoặc khi chỉ các service thay đổi mới cuộn (xem "bước tiếp theo"), vấn đề này không xuất hiện ở quy mô đó. `selfHeal` (tự hoàn tác `kubectl scale` bằng tay) mới chỉ được dùng gián tiếp khi phải tắt auto-sync lúc cứu cụm, chưa đo riêng.

### Bẫy đã gặp

- **Liveness quá gắt gây lỗi dây chuyền.** Cấu hình 3 giây × 3 lần làm kubelet giết các JVM chỉ đang *chậm*; khởi động lại càng tốn CPU, kéo các pod khác trượt theo. Giờ liveness là 5 giây × 6 lần, tức 60 giây mới giết, còn readiness vẫn nhanh để chỉ gỡ pod khỏi Service.
- **Probe mặc định của Argo CD có timeout 1 giây.** repo-server và server bị giết khi node bận, rơi vào CrashLoopBackOff tới 5 phút, và Argo CD không đọc được git. Đã nới timeout trong `argocd/values.yaml`.
- **Frontend thiếu `preStop`.** Khi nginx cũ dừng, Traefik vẫn còn gửi request tới nó, gây 502. Đã thêm `sleep` giống các service Java.
- **Image hỏng sau khi máy ảo Docker hết RAM giữa lúc nạp ảnh.** Lớp đã giải nén dở bị containerd dùng lại vì cùng mã băm nội dung, kết quả là `Invalid or corrupt jarfile` (jar 74 MB thay vì 81 MB). Đừng nạp ảnh khi cả hệ thống đang chạy. Ảnh kéo từ registry thì không gặp lỗi này.
- **`helm --repo` vẫn dò cache của repo trùng URL** đã `helm repo add` trước đó. Script dùng chart OCI `oci://ghcr.io/argoproj/argo-helm/argo-cd` để không phụ thuộc trạng thái `helm repo` trên từng máy.
- **`yq -i` xóa dòng trống**, nên file values do CI sửa không được có dòng trống, để mỗi commit deploy chỉ đổi đúng 1 dòng.

### Bước tiếp theo

- **Build có thể tái lập** (`project.build.outputTimestamp`) và deploy theo digest: service không đổi sẽ ra ảnh giống hệt và không phải cuộn lại. Đây là cách giải quyết gốc cho kết quả đo ở trên.
- Ký ảnh bằng cosign, và để Kyverno kiểm tra chữ ký khi pod khởi động.
- Sealed Secrets hoặc External Secrets thay cho Secret tạo tay từ `.env`.
- Webhook GitHub → Argo CD khi cụm có địa chỉ công khai.
- Giám sát trong cụm (kube-prometheus-stack), và cụm nhiều node trên cloud.
