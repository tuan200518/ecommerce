package com.shop.support.cluster;

import com.shop.support.outbox.OutboxAutoConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * Hạ tầng để chạy nhiều bản sao của một service:
 * <ul>
 *   <li>{@link ClusterInstance} – định danh bản sao (bean {@code clusterInstance}, dùng được trong SpEL);</li>
 *   <li>{@link ClusterBroadcast} – {@code shop.cluster.broadcast=local} (mặc định) hoặc {@code redis};</li>
 *   <li>{@link ClusterLock} được tạo ở {@link OutboxAutoConfiguration} (cần bảng do SupportSchemaInitializer tạo).</li>
 * </ul>
 */
@AutoConfiguration(afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        before = OutboxAutoConfiguration.class)
public class ClusterAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public ClusterInstance clusterInstance() {
        return ClusterInstance.detect();
    }

    /** Lớp lồng được xử lý trước các @Bean của lớp ngoài → bản cục bộ bên dưới chỉ tạo khi không có bản Redis. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.data.redis.connection.RedisConnectionFactory")
    @ConditionalOnProperty(prefix = "shop.cluster", name = "broadcast", havingValue = "redis")
    static class RedisBroadcastConfiguration {

        @Bean
        @ConditionalOnMissingBean(ClusterBroadcast.class)
        public ClusterBroadcast redisClusterBroadcast(RedisConnectionFactory connectionFactory,
                                                      @Value("${spring.application.name:unknown-service}") String service) {
            return new RedisClusterBroadcast(connectionFactory, service);
        }
    }

    @Bean
    @ConditionalOnMissingBean(ClusterBroadcast.class)
    public ClusterBroadcast localClusterBroadcast() {
        return new LocalClusterBroadcast();
    }
}
