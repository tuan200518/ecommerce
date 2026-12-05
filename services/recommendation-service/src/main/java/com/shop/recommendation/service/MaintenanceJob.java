package com.shop.recommendation.service;

import com.shop.recommendation.RecommendationProperties;
import com.shop.recommendation.store.RecommendationStore;
import com.shop.support.cluster.ClusterLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Xóa hành vi, lượt bấm và thống kê ngày cũ hơn {@code shop.recommendation.interaction-retention}.
 * Nhiều bản sao: cron chạy cùng giờ ở mọi bản sao, chỉ một bản sao dọn (khóa {@code recommendation-prune}).
 */
@Component
@ConditionalOnProperty(prefix = "shop.recommendation", name = "jobs-enabled", havingValue = "true", matchIfMissing = true)
public class MaintenanceJob {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceJob.class);

    private final RecommendationStore store;
    private final RecommendationProperties props;
    private final ClusterLock lock;

    public MaintenanceJob(RecommendationStore store, RecommendationProperties props, ClusterLock lock) {
        this.store = store;
        this.props = props;
        this.lock = lock;
    }

    @Scheduled(cron = "${shop.recommendation.prune-cron:0 30 3 * * *}", zone = "Asia/Ho_Chi_Minh")
    public void prune() {
        lock.runIfFree("recommendation-prune", Duration.ofHours(1), Duration.ofHours(1), this::pruneOld);
    }

    private void pruneOld() {
        int removed = store.prune(Instant.now().minus(props.interactionRetention()));
        if (removed > 0) {
            log.info("Đã dọn {} dòng dữ liệu gợi ý cũ", removed);
        }
    }
}
