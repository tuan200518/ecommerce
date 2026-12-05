package com.shop.support.outbox;

import com.shop.support.cluster.ClusterLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

/**
 * Dọn bảng processed_events (dấu "đã xử lý" của {@link IdempotencyGuard}) – nếu không bảng lớn dần mãi.
 * <p>
 * Thời hạn giữ phải DÀI HƠN thời gian Kafka lưu message (mặc định 7 ngày, cộng thời gian của segment đang ghi):
 * nếu xóa dấu khi message vẫn còn trong topic, tua lại consumer sẽ xử lý trùng.
 */
public class ProcessedEventCleaner {

    static final int MIN_DAYS = 15;
    static final int BATCH = 5_000;
    private static final Logger log = LoggerFactory.getLogger(ProcessedEventCleaner.class);

    private final JdbcTemplate jdbc;
    private final Duration retention;
    private final ClusterLock lock;

    public ProcessedEventCleaner(JdbcTemplate jdbc, Duration retention) {
        this(jdbc, retention, null);
    }

    /** @param lock nhiều bản sao: chỉ một bản sao dọn mỗi chu kỳ (null = luôn dọn) */
    public ProcessedEventCleaner(JdbcTemplate jdbc, Duration retention, ClusterLock lock) {
        if (retention.toDays() < MIN_DAYS) {
            throw new IllegalArgumentException("shop.outbox.processed-retention phải từ " + MIN_DAYS
                    + " ngày trở lên (dài hơn thời gian Kafka lưu message)");
        }
        this.jdbc = jdbc;
        this.retention = retention;
        this.lock = lock;
    }

    @Scheduled(fixedDelay = 6 * 3_600_000L, initialDelay = 120_000)
    public void scheduled() {
        if (lock == null) {
            cleanAndLog();
        } else {
            lock.runIfFree("processed-events-cleanup", Duration.ofMinutes(30), Duration.ofHours(5), this::cleanAndLog);
        }
    }

    private void cleanAndLog() {
        int removed = clean();
        if (removed > 0) {
            log.info("Đã dọn {} dấu sự kiện đã xử lý cũ hơn {} ngày", removed, retention.toDays());
        }
    }

    /** Xóa theo lô nhỏ để không giữ khóa lâu trên bảng mà mọi consumer đang ghi. */
    public int clean() {
        Timestamp before = Timestamp.from(Instant.now().minus(retention));
        int total = 0;
        int removed;
        do {
            removed = jdbc.update("""
                    DELETE FROM processed_events WHERE (event_id, consumer) IN (
                        SELECT event_id, consumer FROM processed_events WHERE processed_at < ? LIMIT ?)""", before, BATCH);
            total += removed;
        } while (removed == BATCH);
        return total;
    }
}
