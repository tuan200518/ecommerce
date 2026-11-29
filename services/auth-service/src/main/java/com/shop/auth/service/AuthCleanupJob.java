package com.shop.auth.service;

import com.shop.auth.domain.OneTimeTokenRepository;
import com.shop.auth.domain.UserSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/** Xóa phiên đã kết thúc và token hết hạn quá 7 ngày. */
@Component
@ConditionalOnProperty(prefix = "shop.auth", name = "jobs-enabled", havingValue = "true", matchIfMissing = true)
public class AuthCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(AuthCleanupJob.class);
    private final UserSessionRepository sessions;
    private final OneTimeTokenRepository tokens;

    public AuthCleanupJob(UserSessionRepository sessions, OneTimeTokenRepository tokens) {
        this.sessions = sessions;
        this.tokens = tokens;
    }

    @Transactional
    @Scheduled(fixedDelay = 6 * 3_600_000L, initialDelay = 180_000)
    public void clean() {
        Instant before = Instant.now().minus(Duration.ofDays(7));
        int removed = sessions.deleteEndedBefore(before) + tokens.deleteExpiredBefore(before);
        if (removed > 0) {
            log.info("Đã dọn {} phiên / token cũ", removed);
        }
    }
}
