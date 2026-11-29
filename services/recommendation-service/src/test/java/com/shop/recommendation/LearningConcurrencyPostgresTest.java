package com.shop.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.common.event.EventEnvelope;
import com.shop.common.event.EventTypes;
import com.shop.common.event.payload.ActivityEvents.ProductViewed;
import com.shop.common.event.payload.OrderEvents.OrderLine;
import com.shop.common.event.payload.OrderEvents.OrderStatusChanged;
import com.shop.recommendation.service.LearningService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nhiều đơn / lượt xem chứa cùng các sản phẩm, thứ tự ngẫu nhiên, xử lý song song trên PostgreSQL thật.
 * Lỗi deadlock ở đợt 2.3 lọt qua test vì H2 không khóa dòng giống PostgreSQL.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.kafka.listener.auto-startup=false",
        "shop.outbox.relay-enabled=false",
        "shop.kafka.create-topics=false",
        "shop.recommendation.jobs-enabled=false"
})
class LearningConcurrencyPostgresTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final int ORDERS = 200;

    @Autowired
    LearningService learning;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    JdbcTemplate jdbc;

    private EventEnvelope order(int id, List<Long> products) {
        List<OrderLine> lines = products.stream().map(p -> new OrderLine(p, "SP " + p, 1, BigDecimal.TEN)).toList();
        return EventEnvelope.create(mapper, EventTypes.ORDER_CONFIRMED, "test", String.valueOf(id),
                new OrderStatusChanged(id, 1000 + id, "X", "CONFIRMED", BigDecimal.TEN, null, lines, "addr"));
    }

    @BeforeEach
    void clean() {
        for (String t : List.of("rec_pairs", "rec_daily", "rec_product_stats", "rec_interactions", "processed_events")) {
            jdbc.update("DELETE FROM " + t);
        }
    }

    /**
     * Lượt xem chỉ khóa dòng của chính sản phẩm đang xem, nên hai khách xem A→B và B→A cùng lúc chỉ gặp nhau ở bảng
     * cặp (A,B)/(B,A) – deadlock nếu không cập nhật cặp theo thứ tự cố định.
     */
    @Test
    void customersViewingTheSameProductsInOppositeOrder_neverDeadlock() throws Exception {
        int users = 240;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        for (int u = 0; u < users; u++) {
            long user = 5000 + u;
            List<Long> path = new ArrayList<>(List.of(11L, 12L, 13L, 14L, 15L, 16L));
            Collections.shuffle(path, new Random(u));
            futures.add(pool.submit(() -> path.forEach(p -> learning.handleActivityEvent(EventEnvelope.create(mapper,
                    EventTypes.PRODUCT_VIEWED, "test", String.valueOf(p), new ProductViewed(user, p, "SP", null, BigDecimal.ONE))))));
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(120, TimeUnit.SECONDS)).isTrue();
        assertThat(errors(futures)).isEmpty();
        assertThat(jdbc.queryForList("SELECT weight FROM rec_pairs WHERE kind = 'VIEWED'", Double.class))
                .hasSize(30).containsOnly((double) users);
    }

    private static List<String> errors(List<Future<?>> futures) throws InterruptedException {
        List<String> errors = new ArrayList<>();
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                errors.add(String.valueOf(e.getCause().getMessage()));
            }
        }
        return errors;
    }

    @Test
    void overlappingOrdersAndViews_neverDeadlock_andCountExactly() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        Random random = new Random(42);
        for (int i = 0; i < ORDERS; i++) {
            List<Long> products = new ArrayList<>(List.of(1L, 2L, 3L, 4L));
            Collections.shuffle(products, random);
            EventEnvelope event = order(i, products);
            futures.add(pool.submit(() -> learning.handleOrderEvent(event)));
            long product = products.get(0);
            EventEnvelope view = EventEnvelope.create(mapper, EventTypes.PRODUCT_VIEWED, "test", String.valueOf(product),
                    new ProductViewed((long) (i % 5), product, "SP", null, BigDecimal.ONE));
            futures.add(pool.submit(() -> learning.handleActivityEvent(view)));
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(120, TimeUnit.SECONDS)).isTrue();
        assertThat(errors(futures)).isEmpty();
        // 4 sản phẩm → 12 cặp có hướng, mỗi cặp đúng bằng số đơn (không mất lượt đếm khi cập nhật đồng thời)
        assertThat(jdbc.queryForList("SELECT weight FROM rec_pairs WHERE kind = 'BOUGHT'", Double.class))
                .hasSize(12).containsOnly((double) ORDERS);
        assertThat(jdbc.queryForObject("SELECT SUM(views) FROM rec_daily", Long.class)).isEqualTo(ORDERS);
    }
}
