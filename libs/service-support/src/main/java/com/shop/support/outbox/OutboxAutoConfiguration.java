package com.shop.support.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.support.ShopProperties;
import com.shop.support.audit.AuditTrail;
import com.shop.support.cluster.ClusterInstance;
import com.shop.support.cluster.ClusterLock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@AutoConfiguration(after = {JdbcTemplateAutoConfiguration.class, KafkaAutoConfiguration.class})
@ConditionalOnBean(JdbcTemplate.class)
@EnableConfigurationProperties(ShopProperties.class)
public class OutboxAutoConfiguration {

    @Bean
    public SupportSchemaInitializer supportSchemaInitializer(JdbcTemplate jdbc) {
        return new SupportSchemaInitializer(jdbc);
    }

    @Bean
    public OutboxService outboxService(JdbcTemplate jdbc, ObjectMapper mapper,
                                       @Value("${spring.application.name:unknown-service}") String source,
                                       SupportSchemaInitializer schema) {
        return new OutboxService(jdbc, mapper, source);
    }

    @Bean
    public IdempotencyGuard idempotencyGuard(JdbcTemplate jdbc, SupportSchemaInitializer schema) {
        return new IdempotencyGuard(jdbc);
    }

    /** Khóa giữa các bản sao của service (bảng shop_locks trong DB của chính service). */
    @Bean
    public ClusterLock clusterLock(JdbcTemplate jdbc, ObjectProvider<ClusterInstance> instance,
                                   SupportSchemaInitializer schema) {
        return new ClusterLock(jdbc, instance.getIfAvailable(ClusterInstance::detect).getId());
    }

    @Bean
    public AuditTrail auditTrail(OutboxService outbox) {
        return new AuditTrail(outbox);
    }

    /** Gauge shop_outbox_pending: số sự kiện chưa được relay lên Kafka (tăng dần = Kafka/relay có vấn đề). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterRegistry.class)
    static class OutboxMetricsConfiguration {

        @Bean
        public MeterBinder outboxPendingGauge(JdbcTemplate jdbc, SupportSchemaInitializer schema) {
            return registry -> Gauge.builder("shop.outbox.pending", jdbc, j -> {
                        try {
                            Long n = j.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL",
                                    Long.class);
                            return n == null ? 0 : n;
                        } catch (Exception e) {
                            return Double.NaN;
                        }
                    })
                    .description("Số sự kiện outbox chưa được gửi lên Kafka")
                    .register(registry);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(prefix = "shop.outbox", name = "relay-enabled", havingValue = "true", matchIfMissing = true)
    static class RelayConfiguration {

        @Bean
        public OutboxRelay outboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka,
                                       ShopProperties props, ClusterLock lock) {
            return new OutboxRelay(jdbc, kafka, props.getOutbox().getBatchSize(), lock, Clock.systemUTC());
        }

        @Bean
        public ProcessedEventCleaner processedEventCleaner(JdbcTemplate jdbc, ShopProperties props, ClusterLock lock) {
            return new ProcessedEventCleaner(jdbc, props.getOutbox().getProcessedRetention(), lock);
        }

        /** shop_outbox_relay_leader = 1 ở đúng một bản sao của mỗi service (Grafana: ai đang gửi outbox). */
        @Bean
        @ConditionalOnClass(MeterRegistry.class)
        public MeterBinder outboxRelayLeaderGauge(OutboxRelay relay) {
            return registry -> Gauge.builder("shop.outbox.relay.leader", relay, r -> r.isLeader() ? 1 : 0)
                    .description("1 nếu bản sao này đang gửi outbox lên Kafka")
                    .register(registry);
        }
    }
}
