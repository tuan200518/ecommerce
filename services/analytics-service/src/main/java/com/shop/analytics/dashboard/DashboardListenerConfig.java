package com.shop.analytics.dashboard;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ContainerPostProcessor;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties.AckMode;

/** Cấu hình riêng cho consumer Dashboard (xem {@link AnalyticsEventsConsumer}). */
@Configuration(proxyBeanMethods = false)
public class DashboardListenerConfig {

    static final String NO_COMMIT = "dashboardNoCommitPostProcessor";

    /**
     * Ack thủ công mà listener không bao giờ ack → container không commit offset nào cho group riêng của bản sao.
     * (Container của Spring Kafka tự commit bất kể {@code enable.auto.commit}, nên phải đổi AckMode.)
     */
    @Bean(NO_COMMIT)
    public ContainerPostProcessor<String, String, AbstractMessageListenerContainer<String, String>> dashboardNoCommit() {
        return container -> container.getContainerProperties().setAckMode(AckMode.MANUAL);
    }
}
