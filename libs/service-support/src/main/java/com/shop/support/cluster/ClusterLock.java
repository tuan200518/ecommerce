package com.shop.support.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Khóa dùng chung giữa các bản sao của CÙNG một service (cùng database), dạng "thuê có thời hạn" (lease) trên
 * bảng {@code shop_locks} – cùng ý tưởng với thư viện ShedLock, viết gọn để SQL chạy được trên cả PostgreSQL và H2.
 * <ul>
 *   <li>Lấy khóa = một câu {@code UPDATE ... WHERE locked_until <= now OR locked_by = tôi} (nguyên tử ở DB);
 *       chưa có dòng thì {@code INSERT ... ON CONFLICT DO NOTHING}. Hai bản sao tranh nhau thì chỉ một câu thành công.</li>
 *   <li>Khóa luôn có hạn: bản sao giữ khóa chết thì bản sao khác lấy được sau khi hết hạn – không bao giờ kẹt vĩnh viễn.</li>
 *   <li>Thời điểm lưu dạng epoch millis (BIGINT) – không phụ thuộc múi giờ của từng JVM. Các máy phải đồng bộ giờ
 *       (NTP); lệch vài giây vẫn an toàn vì thời hạn khóa tính bằng chục giây trở lên.</li>
 * </ul>
 * Không gọi bên trong transaction nghiệp vụ: câu lệnh khóa cần commit ngay để bản sao khác thấy.
 */
public class ClusterLock {

    private static final Logger log = LoggerFactory.getLogger(ClusterLock.class);

    private final JdbcTemplate jdbc;
    private final String owner;
    private final Clock clock;

    public ClusterLock(JdbcTemplate jdbc, String owner) {
        this(jdbc, owner, Clock.systemUTC());
    }

    public ClusterLock(JdbcTemplate jdbc, String owner, Clock clock) {
        this.jdbc = jdbc;
        this.owner = owner;
        this.clock = clock;
    }

    public String owner() {
        return owner;
    }

    /**
     * Lấy khóa (hoặc gia hạn nếu đang giữ) trong {@code lease}.
     *
     * @return thời điểm hết hạn nếu bản sao này đang giữ khóa; {@code null} nếu bản sao khác đang giữ hoặc DB lỗi
     */
    public Instant tryAcquire(String name, Duration lease) {
        Instant now = clock.instant();
        Instant until = now.plus(lease);
        try {
            int updated = jdbc.update("""
                            UPDATE shop_locks SET locked_by = ?, locked_at = ?, locked_until = ?
                            WHERE name = ? AND (locked_until <= ? OR locked_by = ?)""",
                    owner, now.toEpochMilli(), until.toEpochMilli(), name, now.toEpochMilli(), owner);
            if (updated == 1) {
                return until;
            }
            int inserted = jdbc.update("""
                            INSERT INTO shop_locks (name, locked_by, locked_at, locked_until)
                            VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING""",
                    name, owner, now.toEpochMilli(), until.toEpochMilli());
            return inserted == 1 ? until : null;
        } catch (Exception e) {
            log.warn("Không lấy được khóa {}: {}", name, e.getMessage());
            return null;
        }
    }

    /** Giữ khóa tới {@code until} (đặt về "bây giờ" = nhả ngay). Không làm gì nếu khóa đã thuộc bản sao khác. */
    public void holdUntil(String name, Instant until) {
        try {
            jdbc.update("UPDATE shop_locks SET locked_until = ? WHERE name = ? AND locked_by = ?",
                    until.toEpochMilli(), name, owner);
        } catch (Exception e) {
            log.warn("Không cập nhật được khóa {}: {}", name, e.getMessage());
        }
    }

    public void release(String name) {
        holdUntil(name, clock.instant());
    }

    /** Ai đang giữ khóa còn hạn (null = không ai) – dùng cho metric / kiểm thử. */
    public String holder(String name) {
        long now = clock.millis();
        return jdbc.query("SELECT locked_by FROM shop_locks WHERE name = ? AND locked_until > ?",
                rs -> rs.next() ? rs.getString(1) : null, name, now);
    }

    /**
     * Cho tác vụ định kỳ mà MỌI bản sao đều lên lịch: chỉ một bản sao chạy mỗi lượt.
     * <p>
     * Sau khi chạy xong vẫn giữ khóa tới {@code startedAt + minHold}: nếu nhả ngay, bản sao khác (lịch lệch vài giây)
     * sẽ chạy lại cùng tác vụ đó → mỗi chu kỳ chạy N lần. {@code minHold} nên gần bằng chu kỳ lịch.
     *
     * @param maxRun thời hạn khóa trong lúc chạy – bản sao chết giữa chừng thì sau thời gian này bản sao khác tiếp quản
     * @return true nếu bản sao này đã chạy tác vụ
     */
    public boolean runIfFree(String name, Duration maxRun, Duration minHold, Runnable task) {
        Instant started = clock.instant();
        if (tryAcquire(name, maxRun) == null) {
            log.debug("Bỏ qua {}: bản sao khác đang chạy hoặc vừa chạy", name);
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            Instant minUntil = started.plus(minHold);
            Instant now = clock.instant();
            holdUntil(name, minUntil.isAfter(now) ? minUntil : now);
        }
    }

    /**
     * Cho tác vụ lúc khởi động (seed dữ liệu, migration nhỏ): chờ tới lượt rồi chạy, chạy xong nhả ngay.
     * Bản sao khởi động sau chạy SAU bản sao trước, nên các bước "nếu chưa có thì tạo" không tạo trùng.
     *
     * @param maxRun thời hạn khóa – cũng là thời gian chờ tối đa (cộng 30 giây): khóa của bản sao đã chết luôn hết hạn
     *               trước đó, còn quá thời gian mà vẫn không lấy được thì có lỗi thật (DB) → ném lỗi để khởi động lại
     */
    public <T> T runExclusively(String name, Duration maxRun, Supplier<T> task) {
        Instant deadline = clock.instant().plus(maxRun).plusSeconds(30);
        boolean waited = false;
        while (tryAcquire(name, maxRun) == null) {
            if (clock.instant().isAfter(deadline)) {
                throw new IllegalStateException("Không lấy được khóa " + name + " sau " + maxRun.plusSeconds(30));
            }
            if (!waited) {
                log.info("Chờ bản sao khác hoàn tất {}...", name);
                waited = true;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Bị ngắt khi chờ khóa " + name, e);
            }
        }
        try {
            return task.get();
        } finally {
            release(name);
        }
    }

    public void runExclusively(String name, Duration maxRun, Runnable task) {
        runExclusively(name, maxRun, () -> {
            task.run();
            return null;
        });
    }
}
