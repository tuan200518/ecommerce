package com.shop.support.cluster;

import java.util.function.Consumer;

/**
 * Phát một thông điệp tới MỌI bản sao của cùng service (kể cả chính nó) – dùng cho dữ liệu đẩy realtime (SSE):
 * người dùng nối SSE vào bản sao A, còn sự kiện lại được xử lý ở bản sao B.
 * <p>
 * Chỉ dành cho tín hiệu tạm thời giữa các bản sao của MỘT service, không thay Kafka giữa các service: thông điệp
 * không được lưu, bản sao đang khởi động lại sẽ lỡ (trình duyệt nối lại SSE rồi tải lại dữ liệu từ API).
 * Bản cài đặt: {@link LocalClusterBroadcast} (một bản sao, mặc định) hoặc {@link RedisClusterBroadcast}
 * ({@code shop.cluster.broadcast=redis}).
 */
public interface ClusterBroadcast {

    /** Gửi tới mọi bản sao; không ném lỗi (lỗi hạ tầng → tối thiểu vẫn giao cho bản sao hiện tại). */
    void publish(String channel, String message);

    /** Nhận thông điệp của kênh – handler được gọi ở MỌI bản sao, kể cả bản sao đã phát. */
    void subscribe(String channel, Consumer<String> handler);
}
