package com.shop.support.cluster;

import java.net.InetAddress;

/**
 * Định danh của bản sao (instance) đang chạy – dùng làm chủ khóa ({@link ClusterLock}) và hậu tố consumer group
 * riêng cho từng bản sao.
 * <p>
 * Lấy từ hostname: Docker đặt hostname = id container (khác nhau giữa các bản sao khi {@code --scale}),
 * Kubernetes đặt = tên pod. Thêm pid để hai tiến trình trên cùng một máy (chạy tay ngoài Docker) không trùng.
 * Container khởi động lại giữ nguyên hostname và pid 1 → cùng định danh: tiến trình mới tiếp quản luôn khóa của
 * tiến trình cũ (đã chết), không phải chờ hết hạn.
 */
public final class ClusterInstance {

    private final String id;

    public ClusterInstance(String id) {
        this.id = sanitize(id);
    }

    public static ClusterInstance detect() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                host = "unknown";
            }
        }
        return new ClusterInstance(host + "-" + ProcessHandle.current().pid());
    }

    /** Chỉ giữ ký tự an toàn cho tên consumer group / khóa Redis. */
    static String sanitize(String raw) {
        String s = raw.toLowerCase().replaceAll("[^a-z0-9._-]", "-");
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    public String getId() {
        return id;
    }

    @Override
    public String toString() {
        return id;
    }
}
