package com.shop.order.service;

import com.shop.support.cluster.ClusterLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Quét định kỳ các đơn bị kẹt trong Saga (không nhận được phản hồi) và hủy chúng.
 * Nhiều bản sao: mỗi lượt chỉ một bản sao quét (khóa {@code order-timeout-scan}); Order còn có @Version nên hai bản sao
 * có lỡ cùng hủy một đơn thì một bên bị từ chối, không phát OrderCancelled hai lần.
 */
@Component
public class OrderTimeoutJob {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutJob.class);

    private final OrderService orderService;
    private final ClusterLock lock;

    public OrderTimeoutJob(OrderService orderService, ClusterLock lock) {
        this.orderService = orderService;
        this.lock = lock;
    }

    @Scheduled(fixedDelayString = "${shop.order.timeout-scan-interval-ms:15000}", initialDelay = 15000)
    public void cancelExpiredOrders() {
        lock.runIfFree("order-timeout-scan", Duration.ofMinutes(2), Duration.ofSeconds(10), this::scan);
    }

    void scan() {
        for (Long id : orderService.findExpiredOrderIds()) {
            try {
                orderService.expire(id);
                log.warn("Đơn #{} bị hủy do quá thời gian xử lý", id);
            } catch (Exception e) {
                // Có thể do đơn vừa được cập nhật song song (optimistic lock) → lần quét sau xử lý tiếp
                log.debug("Không thể hủy đơn #{}: {}", id, e.getMessage());
            }
        }
    }
}
