package com.shop.helpdesk.service;

import com.shop.helpdesk.domain.TicketRepository;
import com.shop.support.cluster.ClusterLock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Tác vụ định kỳ + metric cho Prometheus:
 * {@code shop_support_tickets_active}, {@code shop_support_tickets_overdue} (→ cảnh báo SupportTicketsOverdue qua
 * Alertmanager), {@code shop_support_tickets_unassigned}.
 * <p>
 * Nhiều bản sao: mỗi lượt chỉ một bản sao chạy (ClusterLock) – nếu không, cùng một yêu cầu quá hạn bị báo cho nhân viên
 * nhiều lần. Gauge thì bản sao nào cũng báo cùng một giá trị (đếm trong DB) → luật cảnh báo dùng max().
 */
@Component
@ConditionalOnProperty(prefix = "shop.support", name = "jobs-enabled", havingValue = "true", matchIfMissing = true)
public class SupportJobs {

    private static final Logger log = LoggerFactory.getLogger(SupportJobs.class);

    private final SupportService service;
    private final ClusterLock lock;

    public SupportJobs(SupportService service, TicketRepository tickets, MeterRegistry meters, ClusterLock lock) {
        this.service = service;
        this.lock = lock;
        Gauge.builder("shop.support.tickets.active", tickets,
                        t -> safe(() -> SupportService.ACTIVE.stream().mapToLong(t::countByStatus).sum()))
                .description("Yêu cầu hỗ trợ đang mở").register(meters);
        Gauge.builder("shop.support.tickets.overdue", tickets,
                        t -> safe(() -> t.countOverdue(SupportService.ACTIVE, Instant.now())))
                .description("Yêu cầu quá hạn phản hồi đầu tiên (SLA)").register(meters);
        Gauge.builder("shop.support.tickets.unassigned", tickets,
                        t -> safe(() -> t.countByStatusInAndAssigneeIdIsNull(SupportService.ACTIVE)))
                .description("Yêu cầu đang mở chưa có người xử lý").register(meters);
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
    public void slaWatch() {
        lock.runIfFree("support-sla-watch", Duration.ofMinutes(5), Duration.ofSeconds(50), this::checkSla);
    }

    private void checkSla() {
        try {
            int n = service.notifySlaBreaches();
            if (n > 0) {
                log.warn("{} yêu cầu hỗ trợ vừa quá hạn phản hồi", n);
            }
        } catch (Exception e) {
            log.warn("Kiểm tra SLA thất bại: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 600_000)
    public void autoClose() {
        lock.runIfFree("support-auto-close", Duration.ofMinutes(10), Duration.ofMinutes(9), this::closeResolved);
    }

    private void closeResolved() {
        try {
            int n = service.autoClose();
            if (n > 0) {
                log.info("Tự động đóng {} yêu cầu đã giải quyết", n);
            }
        } catch (Exception e) {
            log.warn("Tự động đóng yêu cầu thất bại: {}", e.getMessage());
        }
    }

    private static double safe(java.util.function.LongSupplier s) {
        try {
            return s.getAsLong();
        } catch (Exception e) {
            return Double.NaN;
        }
    }
}
