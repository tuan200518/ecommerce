package com.shop.support.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.shop.support.MutableClock;
import com.shop.support.cluster.ClusterLock;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Hai bản sao cùng quét một bảng outbox: chỉ leader gửi, không gửi trùng, và tiếp quản khi leader tắt / chết. */
class OutboxRelayLeaderTest {

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:relay;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final List<String> sentBy = new CopyOnWriteArrayList<>();
    private MutableClock clock;
    private OutboxService outbox;

    @BeforeEach
    void setUp() {
        new SupportSchemaInitializer(jdbc).afterPropertiesSet();
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM shop_locks");
        clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        outbox = new OutboxService(jdbc, mapper, "test-service");
    }

    @Test
    void onlyLeaderPublishes_andStandbyTakesOverAfterShutdownOrCrash() {
        OutboxRelay a = relay("pod-a");
        OutboxRelay b = relay("pod-b");

        publish(5);
        a.relay();
        b.relay();
        assertThat(sentBy).hasSize(5).containsOnly("pod-a");
        assertThat(a.isLeader()).isTrue();
        assertThat(b.isLeader()).isFalse();

        // Tắt bình thường (rolling update) → nhả khóa; bản sao chờ thử lại sau tối đa 2 giây
        a.destroy();
        publish(3);
        b.relay();
        assertThat(sentBy).as("bản sao chờ chưa tới lượt hỏi lại DB").hasSize(5);
        advance(OutboxRelay.STANDBY_RETRY);
        b.relay();
        a.relay();
        assertThat(sentBy).hasSize(8);
        assertThat(sentBy.subList(5, 8)).containsOnly("pod-b");

        // pod-b chết đột ngột (không nhả khóa): bản sao mới pod-c phải chờ hết hạn rồi mới tiếp quản
        OutboxRelay c = relay("pod-c");
        publish(2);
        advance(Duration.ofSeconds(10));
        c.relay();
        assertThat(sentBy).hasSize(8);
        advance(OutboxRelay.LEASE);
        c.relay();
        assertThat(sentBy).hasSize(10);
        assertThat(sentBy.subList(8, 10)).containsOnly("pod-c");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL", Integer.class))
                .isZero();
    }

    @Test
    void leaderRenewsWhileActive_soStandbyNeverStealsIt() {
        OutboxRelay a = relay("pod-a");
        OutboxRelay b = relay("pod-b");
        a.relay();
        for (int i = 0; i < 20; i++) { // 20 × 5 giây = 100 giây, quá thời hạn một lần thuê
            advance(Duration.ofSeconds(5));
            publish(1);
            a.relay();
            b.relay();
        }
        assertThat(sentBy).hasSize(20).containsOnly("pod-a");
    }

    /**
     * Tắt bình thường: stop() chạy TRƯỚC Kafka listener (phase cao hơn), nhả khóa ngay, và bản sao đang tắt không
     * lấy lại khóa dù lịch quét còn gọi relay() thêm vài lần trong lúc context đóng.
     */
    @Test
    void stop_releasesFirst_andNeverReacquires() {
        OutboxRelay a = relay("pod-a");
        OutboxRelay b = relay("pod-b");
        a.start();
        publish(2);
        a.relay();
        assertThat(sentBy).containsExactly("pod-a", "pod-a");

        assertThat(a.getPhase()).isGreaterThan(
                org.springframework.kafka.listener.AbstractMessageListenerContainer.DEFAULT_PHASE);
        a.stop();
        assertThat(a.isRunning()).isFalse();
        assertThat(a.isLeader()).isFalse();
        assertThat(jdbc.queryForObject("SELECT locked_until FROM shop_locks WHERE name = 'outbox-relay'", Long.class))
                .as("khóa đã nhả (hết hạn ngay)").isLessThanOrEqualTo(clock.millis());

        publish(3);
        a.relay(); // lịch quét vẫn có thể gọi trong lúc tắt: không được gửi, không được lấy lại khóa
        assertThat(sentBy).hasSize(2);
        b.relay();
        assertThat(sentBy).hasSize(5);
        assertThat(sentBy.subList(2, 5)).containsOnly("pod-b");
    }

    private OutboxRelay relay(String owner) {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            sentBy.add(owner);
            return CompletableFuture.completedFuture(null);
        });
        return new OutboxRelay(jdbc, kafka, 100, new ClusterLock(jdbc, owner, clock), clock);
    }

    private void publish(int n) {
        for (int i = 0; i < n; i++) {
            outbox.publish("order-events", "OrderCreated", "1", Map.of("n", i));
        }
    }

    private void advance(Duration d) {
        clock.advance(d);
    }
}
