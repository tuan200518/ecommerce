package com.shop.auth.service;

import com.shop.auth.domain.UserSessionRepository;
import com.shop.common.security.JwtService;
import com.shop.common.security.SessionRevocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;

/**
 * Báo cho Gateway (qua Redis) các phiên đã thu hồi để access token còn hạn cũng mất hiệu lực ngay.
 * <p>
 * CSDL là nguồn sự thật: job định kỳ ghi lại mọi phiên bị thu hồi trong khoảng sống của access token, nên Redis lỗi
 * đúng lúc thu hồi hoặc Redis khởi động lại (mất dữ liệu) cũng tự hồi phục sau tối đa một chu kỳ.
 */
@Component
public class RevocationPublisher {

    private static final Logger log = LoggerFactory.getLogger(RevocationPublisher.class);

    private final StringRedisTemplate redis;
    private final Duration window;

    public RevocationPublisher(StringRedisTemplate redis, JwtService jwt) {
        this.redis = redis;
        this.window = jwt.ttl().plusMinutes(1);
    }

    /** @return false nếu không ghi được (job định kỳ sẽ ghi lại) */
    public boolean publish(Collection<String> sessionIds) {
        try {
            sessionIds.forEach(id -> redis.opsForValue().set(SessionRevocation.key(id), "1", window));
            return true;
        } catch (Exception e) {
            log.warn("Chưa báo được {} phiên bị thu hồi cho Gateway, sẽ thử lại: {}", sessionIds.size(), e.getMessage());
            return false;
        }
    }

    Duration window() {
        return window;
    }

    @Component
    @ConditionalOnProperty(prefix = "shop.auth", name = "jobs-enabled", havingValue = "true", matchIfMissing = true)
    static class Resync {

        private final RevocationPublisher publisher;
        private final UserSessionRepository sessions;

        Resync(RevocationPublisher publisher, UserSessionRepository sessions) {
            this.publisher = publisher;
            this.sessions = sessions;
        }

        @Scheduled(fixedDelay = 15_000, initialDelay = 1_000)
        public void run() {
            List<String> ids = sessions.findIdsRevokedSince(Instant.now().minus(publisher.window()));
            if (!ids.isEmpty()) {
                publisher.publish(ids);
            }
        }
    }
}
