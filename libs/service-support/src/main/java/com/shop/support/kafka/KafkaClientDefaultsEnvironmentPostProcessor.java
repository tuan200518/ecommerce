package com.shop.support.kafka;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Mặc định cho Kafka consumer (độ ưu tiên thấp nhất – application.yml / biến môi trường vẫn ghi đè được).
 * <p>
 * {@code fetch.max.wait.ms}: broker giữ yêu cầu fetch tối đa bao lâu khi CHƯA có message mới. Có message là trả ngay
 * (fetch.min.bytes = 1), nên tăng giá trị này không làm chậm việc nhận sự kiện – chỉ bớt số lần hỏi khi rảnh.
 * Mặc định của Kafka là 500 ms: khoảng 100 consumer của hệ thống tạo ~200 yêu cầu/giây lên broker dù không có việc.
 */
public class KafkaClientDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addLast(new MapPropertySource("shopKafkaClientDefaults", Map.of(
                "spring.kafka.consumer.fetch-max-wait", "${KAFKA_FETCH_MAX_WAIT:5s}")));
    }
}
