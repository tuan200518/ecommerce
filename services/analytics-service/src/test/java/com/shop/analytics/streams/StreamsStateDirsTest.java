package com.shop.analytics.streams;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class StreamsStateDirsTest {

    @TempDir
    Path base;

    @Test
    void removesOnlyAbandonedDirectoriesOfOtherInstances() throws Exception {
        Path mine = stateDir("pod-a", Instant.now().minus(Duration.ofDays(30))); // của mình: không bao giờ xóa
        Path active = stateDir("pod-b", Instant.now().minus(Duration.ofHours(1)));
        Path abandoned = stateDir("old-container", Instant.now().minus(Duration.ofDays(3)));
        Path oldLayout = stateDir("analytics-streams", Instant.now().minus(Duration.ofDays(5))); // bố cục trước đây

        StreamsStateDirs.cleanupStale(base.toString(), "pod-a");

        assertThat(mine).exists();
        assertThat(active).exists();
        assertThat(abandoned).doesNotExist();
        assertThat(oldLayout).doesNotExist();
    }

    @Test
    void missingBaseDirectory_isIgnored() {
        StreamsStateDirs.cleanupStale(base.resolve("khong-co").toString(), "pod-a");
    }

    /** Thư mục kiểu Kafka Streams: <instance>/analytics-streams/0_1/.checkpoint với thời điểm sửa cho trước. */
    private Path stateDir(String name, Instant modified) throws Exception {
        Path dir = base.resolve(name);
        Path file = dir.resolve("analytics-streams").resolve("0_1").resolve(".checkpoint");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.toList()) {
                Files.setLastModifiedTime(p, FileTime.from(modified));
            }
        }
        return dir;
    }
}
