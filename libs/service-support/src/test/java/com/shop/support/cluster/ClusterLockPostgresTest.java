package com.shop.support.cluster;

import com.shop.support.outbox.SupportSchemaInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tranh khóa thật trên PostgreSQL (H2 không tái hiện được khóa dòng / xung đột INSERT đồng thời như PG).
 * Mỗi luồng đóng vai một bản sao với định danh riêng.
 */
@Testcontainers(disabledWithoutDocker = true)
class ClusterLockPostgresTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final int INSTANCES = 8;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()));
    }

    @Test
    void schemaInitializer_survivesInstancesStartingTogetherOnEmptyDatabase() throws Exception {
        jdbc.execute("DROP TABLE IF EXISTS shop_locks, outbox_events, processed_events");
        List<Future<?>> results = runTogether(i -> new SupportSchemaInitializer(jdbc).afterPropertiesSet());
        for (Future<?> f : results) {
            f.get(30, TimeUnit.SECONDS); // ném lỗi nếu một "bản sao" khởi động thất bại
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shop_locks", Integer.class)).isZero();
    }

    @Test
    void firstAcquireOnMissingRow_exactlyOneWinner() throws Exception {
        new SupportSchemaInitializer(jdbc).afterPropertiesSet();
        jdbc.update("DELETE FROM shop_locks");
        AtomicInteger winners = new AtomicInteger();
        List<Future<?>> results = runTogether(i -> {
            if (new ClusterLock(jdbc, "pod-" + i).tryAcquire("race", Duration.ofMinutes(1)) != null) {
                winners.incrementAndGet();
            }
        });
        for (Future<?> f : results) {
            f.get(30, TimeUnit.SECONDS);
        }
        assertThat(winners).hasValue(1);
    }

    @Test
    void mutualExclusion_underContention() throws Exception {
        new SupportSchemaInitializer(jdbc).afterPropertiesSet();
        jdbc.update("DELETE FROM shop_locks");
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        List<Future<?>> results = runTogether(i -> {
            ClusterLock lock = new ClusterLock(jdbc, "pod-" + i);
            long end = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < end) {
                if (lock.tryAcquire("critical", Duration.ofSeconds(10)) != null) {
                    int now = inside.incrementAndGet();
                    maxInside.accumulateAndGet(now, Math::max);
                    entries.incrementAndGet();
                    sleep(5);
                    inside.decrementAndGet();
                    lock.release("critical");
                }
                sleep(1);
            }
        });
        for (Future<?> f : results) {
            f.get(30, TimeUnit.SECONDS);
        }
        assertThat(maxInside).as("không bao giờ có hai bản sao cùng giữ khóa").hasValue(1);
        assertThat(entries.get()).as("các bản sao lần lượt lấy được khóa").isGreaterThan(INSTANCES);
    }

    private interface Task {
        void run(int instance) throws Exception;
    }

    private static List<Future<?>> runTogether(Task task) {
        ExecutorService pool = Executors.newFixedThreadPool(INSTANCES);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < INSTANCES; i++) {
            int id = i;
            futures.add(pool.submit(() -> {
                start.await();
                task.run(id);
                return null;
            }));
        }
        start.countDown();
        pool.shutdown();
        return futures;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
