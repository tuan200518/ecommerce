package com.shop.analytics;

import com.shop.analytics.streams.StreamsStateDirs;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class AnalyticsServiceApplication {

    public static void main(String[] args) {
        // Mỗi bản sao một thư mục trạng thái (xem application.yml: state-dir); dọn thư mục của container đã bị thay thế
        String base = System.getenv().getOrDefault("STREAMS_STATE_DIR", "/tmp/kafka-streams");
        StreamsStateDirs.cleanupStale(base, System.getenv().getOrDefault("HOSTNAME", "local"));
        SpringApplication.run(AnalyticsServiceApplication.class, args);
    }
}
