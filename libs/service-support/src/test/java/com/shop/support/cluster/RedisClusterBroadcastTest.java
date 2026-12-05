package com.shop.support.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Hai "bản sao" nối cùng một Redis thật: tin phát ở bản sao nào cũng đến mọi bản sao, đúng một lần, đúng thứ tự. */
@Testcontainers(disabledWithoutDocker = true)
class RedisClusterBroadcastTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    /** Đủ nhiều để việc giao song song (nếu có) chắc chắn làm đảo thứ tự. */
    private static final int N = 200;

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : closeables) {
            c.close();
        }
    }

    @Test
    void messageReachesEveryInstanceExactlyOnce_inOrder() throws Exception {
        RedisClusterBroadcast a = broadcast(redis.getHost(), redis.getMappedPort(6379), "support-service");
        RedisClusterBroadcast b = broadcast(redis.getHost(), redis.getMappedPort(6379), "support-service");
        RedisClusterBroadcast other = broadcast(redis.getHost(), redis.getMappedPort(6379), "notification-service");
        List<String> gotA = new CopyOnWriteArrayList<>();
        List<String> gotB = new CopyOnWriteArrayList<>();
        List<String> gotOther = new CopyOnWriteArrayList<>();
        a.subscribe("sse", gotA::add);
        a.subscribe("sse", m -> { }); // nhiều handler cùng kênh không làm nhân đôi tin
        b.subscribe("sse", gotB::add);
        other.subscribe("sse", gotOther::add);
        Thread.sleep(500); // chờ SUBSCRIBE đăng ký xong với Redis

        for (int i = 1; i <= N; i++) {
            (i % 2 == 0 ? a : b).publish("sse", "tin-" + i);
        }

        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= N; i++) {
            expected.add("tin-" + i);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> gotA.size() >= N && gotB.size() >= N);
        Thread.sleep(300); // không có tin thừa đến muộn
        assertThat(gotA).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(gotB).containsExactlyInAnyOrderElementsOf(expected);
        // Thứ tự giữ đúng theo từng bản sao phát (so theo số, không theo chuỗi: "tin-10" < "tin-8")
        for (List<String> got : List.of(gotA, gotB)) {
            assertThat(got.stream().map(m -> Integer.parseInt(m.substring(4))).filter(n -> n % 2 == 0).toList())
                    .isSorted().hasSize(N / 2);
            assertThat(got.stream().map(m -> Integer.parseInt(m.substring(4))).filter(n -> n % 2 == 1).toList())
                    .isSorted().hasSize(N / 2);
        }
        assertThat(gotOther).as("kênh tách theo service").isEmpty();
    }

    @Test
    void redisDown_doesNotBreakStartup_andFallsBackToLocalDelivery() {
        RedisClusterBroadcast down = broadcast("localhost", 1, "support-service"); // không có Redis ở cổng 1
        List<String> got = new CopyOnWriteArrayList<>();
        down.subscribe("sse", got::add); // service gọi lúc khởi động (@PostConstruct): không được ném lỗi
        down.publish("sse", "vẫn đến client của bản sao này");
        await().atMost(Duration.ofSeconds(15)).until(() -> got.size() == 1);
    }

    private RedisClusterBroadcast broadcast(String host, int port, String service) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
        factory.afterPropertiesSet();
        factory.start();
        RedisClusterBroadcast broadcast = new RedisClusterBroadcast(factory, service);
        closeables.add(() -> {
            broadcast.destroy();
            factory.destroy();
        });
        return broadcast;
    }
}
