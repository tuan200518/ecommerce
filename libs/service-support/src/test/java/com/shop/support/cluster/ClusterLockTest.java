package com.shop.support.cluster;

import com.shop.support.MutableClock;
import com.shop.support.outbox.SupportSchemaInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterLockTest {

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:locks;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
    private ClusterLock a;
    private ClusterLock b;

    @BeforeEach
    void setUp() {
        new SupportSchemaInitializer(jdbc).afterPropertiesSet();
        new SupportSchemaInitializer(jdbc).afterPropertiesSet(); // chạy lại không lỗi
        jdbc.update("DELETE FROM shop_locks");
        a = new ClusterLock(jdbc, "pod-a", clock);
        b = new ClusterLock(jdbc, "pod-b", clock);
    }

    @Test
    void onlyOneInstanceHoldsTheLock_untilItExpires() {
        assertThat(a.tryAcquire("job", Duration.ofSeconds(30))).isEqualTo(clock.instant().plusSeconds(30));
        assertThat(b.tryAcquire("job", Duration.ofSeconds(30))).isNull();
        assertThat(a.holder("job")).isEqualTo("pod-a");

        clock.advance(Duration.ofSeconds(20));
        assertThat(a.tryAcquire("job", Duration.ofSeconds(30))).as("người giữ gia hạn được").isNotNull();
        clock.advance(Duration.ofSeconds(29));
        assertThat(b.tryAcquire("job", Duration.ofSeconds(30))).as("chưa hết hạn sau khi gia hạn").isNull();

        clock.advance(Duration.ofSeconds(2)); // pod-a không gia hạn nữa (đã chết) → hết hạn
        assertThat(b.tryAcquire("job", Duration.ofSeconds(30))).isNotNull();
        assertThat(a.tryAcquire("job", Duration.ofSeconds(30))).isNull();
        assertThat(a.holder("job")).isEqualTo("pod-b");
    }

    @Test
    void release_letsAnotherInstanceTakeOverImmediately() {
        a.tryAcquire("job", Duration.ofMinutes(5));
        b.release("job"); // không phải chủ → không có tác dụng
        assertThat(b.tryAcquire("job", Duration.ofMinutes(5))).isNull();

        a.release("job");
        assertThat(b.tryAcquire("job", Duration.ofMinutes(5))).isNotNull();
    }

    @Test
    void locksAreIndependentByName() {
        assertThat(a.tryAcquire("x", Duration.ofMinutes(1))).isNotNull();
        assertThat(b.tryAcquire("y", Duration.ofMinutes(1))).isNotNull();
    }

    @Test
    void runIfFree_runsOncePerPeriodAcrossInstances() {
        AtomicInteger runs = new AtomicInteger();
        Duration maxRun = Duration.ofMinutes(10);
        Duration minHold = Duration.ofMinutes(55);

        assertThat(a.runIfFree("cleanup", maxRun, minHold, runs::incrementAndGet)).isTrue();
        clock.advance(Duration.ofSeconds(5)); // lịch của pod-b lệch vài giây
        assertThat(b.runIfFree("cleanup", maxRun, minHold, runs::incrementAndGet)).isFalse();
        assertThat(runs).hasValue(1);

        clock.advance(Duration.ofMinutes(56)); // chu kỳ sau: ai đến trước thì chạy
        assertThat(b.runIfFree("cleanup", maxRun, minHold, runs::incrementAndGet)).isTrue();
        assertThat(runs).hasValue(2);
    }

    @Test
    void runIfFree_keepsMinHoldEvenWhenTaskFails() {
        assertThatThrownBy(() -> a.runIfFree("job", Duration.ofMinutes(1), Duration.ofMinutes(10), () -> {
            throw new IllegalStateException("lỗi");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(b.runIfFree("job", Duration.ofMinutes(1), Duration.ofMinutes(10), () -> { })).isFalse();
    }

    @Test
    void runExclusively_releasesAfterwards() {
        assertThat(a.runExclusively("seed", Duration.ofMinutes(5), () -> "ok")).isEqualTo("ok");
        assertThat(a.holder("seed")).isNull();
        assertThat(b.tryAcquire("seed", Duration.ofMinutes(5))).isNotNull();
    }
}
