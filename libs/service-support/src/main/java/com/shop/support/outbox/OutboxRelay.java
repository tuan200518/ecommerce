package com.shop.support.outbox;

import com.shop.common.event.Correlation;
import com.shop.support.cluster.ClusterLock;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Đọc các bản ghi outbox chưa publish (theo thứ tự id) và gửi lên Kafka.
 * Gửi đồng bộ, dừng ở bản ghi lỗi đầu tiên để giữ thứ tự; lần quét sau sẽ thử lại.
 * Đảm bảo at-least-once → phía consumer phải idempotent (xem {@link IdempotencyGuard}).
 * <p>
 * <b>Nhiều bản sao:</b> chỉ MỘT bản sao (leader, giữ khóa {@value #LOCK} của {@link ClusterLock}) được gửi.
 * Nếu mọi bản sao cùng gửi, cùng một dòng outbox lên Kafka nhiều lần, và hai bản sao có thể gửi xen kẽ làm đảo thứ tự
 * sự kiện của cùng một đơn. Leader gia hạn khóa trong lúc quét; chết hoặc tắt thì bản sao khác tiếp quản
 * (tắt bình thường: sau tối đa {@code STANDBY_RETRY}; chết đột ngột: sau tối đa {@code LEASE}). Các bản sao chờ chỉ
 * hỏi DB mỗi 2 giây.
 * <p>
 * <b>Tắt bình thường:</b> nhả khóa ở {@link #stop()} với phase cao nhất → chạy ĐẦU TIÊN khi context đóng, trước khi
 * dừng Kafka listener (vài giây) và web server. Nhả ở {@code destroy()} là quá muộn: Docker/Kubernetes SIGKILL sau
 * thời hạn tắt và khi đó bản sao khác phải chờ hết {@code LEASE} (đo thực tế: ~28 giây thay vì ~2 giây).
 * {@code stop()} chờ lượt gửi đang chạy xong (tối đa một bản ghi) rồi mới nhả, và sau đó không lấy lại khóa nữa,
 * nên không có lúc hai bản sao cùng gửi.
 */
public class OutboxRelay implements SmartLifecycle, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    static final String LOCK = "outbox-relay";
    static final Duration LEASE = Duration.ofSeconds(30);
    /** Còn ít hơn chừng này thì gia hạn (leader quét mỗi 250ms nên gia hạn khoảng mỗi 15 giây). */
    static final Duration RENEW_BEFORE = Duration.ofSeconds(15);
    /** Còn ít hơn chừng này thì dừng gửi: một lần gửi chờ tối đa 10 giây, phải xong trước khi khóa hết hạn. */
    static final Duration STOP_BEFORE = Duration.ofSeconds(12);
    static final Duration STANDBY_RETRY = Duration.ofSeconds(2);

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final int batchSize;
    private final ClusterLock lock;
    private final Clock clock;
    private volatile Instant leaseUntil = Instant.EPOCH;
    private Instant nextAttempt = Instant.EPOCH;
    /** Giữ trong suốt một lượt gửi; {@link #stop()} lấy nó để không nhả khóa giữa chừng một lượt. */
    private final Object sending = new Object();
    private volatile boolean stopping;
    private volatile boolean running;

    /** Không có khóa: luôn gửi (một bản sao, dùng trong test). */
    public OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, int batchSize) {
        this(jdbc, kafka, batchSize, null, Clock.systemUTC());
    }

    public OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, int batchSize, ClusterLock lock,
                       Clock clock) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.batchSize = batchSize;
        this.lock = lock;
        this.clock = clock;
    }

    /** Bản sao này có đang là leader gửi outbox không (metric shop_outbox_relay_leader). */
    public boolean isLeader() {
        return lock == null || clock.instant().isBefore(leaseUntil);
    }

    /** Lấy / gia hạn quyền gửi. Gọi trước mỗi lượt quét, ngoài mọi transaction. */
    boolean ensureLeader() {
        if (lock == null) {
            return true;
        }
        Instant now = clock.instant();
        if (now.isBefore(leaseUntil.minus(RENEW_BEFORE))) {
            return true;
        }
        boolean wasLeader = now.isBefore(leaseUntil);
        if (!wasLeader && now.isBefore(nextAttempt)) {
            return false;
        }
        Instant until = lock.tryAcquire(LOCK, LEASE);
        if (until == null) {
            if (wasLeader) {
                log.warn("Mất quyền gửi outbox (bản sao khác đã tiếp quản)");
            }
            leaseUntil = Instant.EPOCH;
            nextAttempt = now.plus(STANDBY_RETRY);
            return false;
        }
        if (!wasLeader) {
            log.info("Bản sao {} trở thành leader gửi outbox", lock.owner());
        }
        leaseUntil = until;
        return true;
    }

    record Pending(long id, String eventId, String topic, String key, String eventType, String payload,
                   String correlationId) {
    }

    @Scheduled(fixedDelayString = "${shop.outbox.poll-interval-ms:250}", initialDelay = 2000)
    public void relay() {
        synchronized (sending) {
            if (!stopping && ensureLeader()) {
                relayBatch();
            }
        }
    }

    private void relayBatch() {
        List<Pending> batch = jdbc.query("""
                        SELECT id, event_id, topic, message_key, event_type, payload, correlation_id
                        FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT ?""",
                (rs, i) -> new Pending(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)),
                batchSize);
        for (Pending p : batch) {
            if (stopping) {
                return; // đang tắt: nhường phần còn lại cho bản sao tiếp quản
            }
            if (lock != null && clock.instant().isAfter(leaseUntil.minus(STOP_BEFORE))) {
                return; // gần hết hạn khóa: lượt quét sau gia hạn rồi gửi tiếp
            }
            try {
                ProducerRecord<String, String> record = new ProducerRecord<>(p.topic(), p.key(), p.payload());
                record.headers().add(new RecordHeader("eventType", p.eventType().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("eventId", p.eventId().getBytes(StandardCharsets.UTF_8)));
                if (p.correlationId() != null) {
                    record.headers().add(new RecordHeader(Correlation.KAFKA_HEADER,
                            p.correlationId().getBytes(StandardCharsets.UTF_8)));
                }
                kafka.send(record).get(10, TimeUnit.SECONDS);
                jdbc.update("UPDATE outbox_events SET published_at = ?, attempts = attempts + 1 WHERE id = ?",
                        Timestamp.from(Instant.now()), p.id());
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                String msg = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
                jdbc.update("UPDATE outbox_events SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                        msg.length() > 1000 ? msg.substring(0, 1000) : msg, p.id());
                log.warn("Publish outbox event {} ({}) thất bại, sẽ thử lại: {}", p.eventId(), p.eventType(), msg);
                return;
            }
        }
        if (!batch.isEmpty()) {
            log.debug("Đã publish {} sự kiện từ outbox", batch.size());
        }
    }

    /** Dọn các bản ghi đã publish quá 3 ngày. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    public void cleanup() {
        if (lock == null) {
            removeOld();
        } else {
            lock.runIfFree("outbox-cleanup", Duration.ofMinutes(10), Duration.ofMinutes(55), this::removeOld);
        }
    }

    private void removeOld() {
        int removed = jdbc.update("DELETE FROM outbox_events WHERE published_at IS NOT NULL AND published_at < ?",
                Timestamp.from(Instant.now().minus(3, ChronoUnit.DAYS)));
        if (removed > 0) {
            log.info("Đã dọn {} bản ghi outbox cũ", removed);
        }
    }

    @Override
    public void start() {
        running = true;
    }

    /** Tắt bình thường (rolling update): dừng gửi và nhả khóa ngay để bản sao khác gửi tiếp, không chờ hết hạn. */
    @Override
    public void stop() {
        stopping = true;
        synchronized (sending) { // chờ bản ghi đang gửi (nếu có) xong
            running = false;
            if (lock != null && clock.instant().isBefore(leaseUntil)) {
                leaseUntil = Instant.EPOCH;
                lock.release(LOCK);
                log.info("Đã nhả quyền gửi outbox");
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Cao nhất → dừng trước mọi lifecycle khác (Kafka listener: MAX_VALUE - 100, web server: thấp hơn nữa). */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    /** Dự phòng khi context đóng mà không qua lifecycle (ví dụ test tạo relay bằng tay). */
    @Override
    public void destroy() {
        stop();
    }
}
