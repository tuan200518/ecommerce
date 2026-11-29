package com.shop.gateway.session;

import com.shop.common.security.SessionRevocation;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

@Configuration(proxyBeanMethods = false)
public class SessionConfiguration {

    @Bean
    @ConditionalOnMissingBean(SessionRevocations.class)
    public SessionRevocations sessionRevocations(ReactiveStringRedisTemplate redis) {
        return sessionId -> redis.hasKey(SessionRevocation.key(sessionId));
    }
}
