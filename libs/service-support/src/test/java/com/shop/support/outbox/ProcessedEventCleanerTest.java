package com.shop.support.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProcessedEventCleanerTest {

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:cleaner;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));

    @Test
    void removesOnlyMarksOlderThanRetention_acrossSeveralBatches() {
        new SupportSchemaInitializer(jdbc).afterPropertiesSet();
        Instant now = Instant.now();
        int old = ProcessedEventCleaner.BATCH + 7;
        for (int i = 0; i < old; i++) {
            insert("old-" + i, now.minus(Duration.ofDays(31)));
        }
        insert("recent", now.minus(Duration.ofDays(29)));

        assertThat(new ProcessedEventCleaner(jdbc, Duration.ofDays(30)).clean()).isEqualTo(old);
        assertThat(jdbc.queryForList("SELECT event_id FROM processed_events", String.class)).containsExactly("recent");
    }

    @Test
    void rejectsRetentionShorterThanKafkaRetention() {
        assertThatThrownBy(() -> new ProcessedEventCleaner(jdbc, Duration.ofDays(7)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void insert(String id, Instant at) {
        jdbc.update("INSERT INTO processed_events (event_id, consumer, event_type, processed_at) VALUES (?, 'c', 't', ?)",
                id, Timestamp.from(at));
    }
}
