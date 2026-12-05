package com.shop.auth.service;

import com.shop.auth.domain.OneTimeTokenRepository;
import com.shop.auth.domain.UserSessionRepository;
import com.shop.support.cluster.ClusterLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;

/** Xóa phiên đã kết thúc và token hết hạn quá 7 ngày. Nhiều bản sao: mỗi chu kỳ một bản sao dọn. */
@Component
@ConditionalOnProperty(prefix = "shop.auth", name = "jobs-enabled", havingValue = "true", matchIfMissing = true)
public class AuthCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(AuthCleanupJob.class);
    private final UserSessionRepository sessions;
    private final OneTimeTokenRepository tokens;
    private final ClusterLock lock;
    private final TransactionTemplate tx;

    public AuthCleanupJob(UserSessionRepository sessions, OneTimeTokenRepository tokens, ClusterLock lock,
                          TransactionTemplate tx) {
        this.sessions = sessions;
        this.tokens = tokens;
        this.lock = lock;
        this.tx = tx;
    }

    @Scheduled(fixedDelay = 6 * 3_600_000L, initialDelay = 180_000)
    public void clean() {
        // Khóa lấy ngoài transaction (bản sao khác thấy ngay), việc xóa chạy trong transaction riêng
        lock.runIfFree("auth-cleanup", Duration.ofMinutes(30), Duration.ofHours(5),
                () -> tx.executeWithoutResult(status -> removeOld()));
    }

    private void removeOld() {
        Instant before = Instant.now().minus(Duration.ofDays(7));
        int removed = sessions.deleteEndedBefore(before) + tokens.deleteExpiredBefore(before);
        if (removed > 0) {
            log.info("Đã dọn {} phiên / token cũ", removed);
        }
    }
}
