package com.shop.analytics.streams;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Thư mục trạng thái Kafka Streams cho từng bản sao: {@code <STREAMS_STATE_DIR>/<HOSTNAME>}.
 * <p>
 * Kafka Streams khóa thư mục trạng thái cho riêng một tiến trình; hai bản sao dùng chung volume
 * {@code streams-state} cùng một thư mục → bản sao thứ hai không khởi động được. Kubernetes (StatefulSet) đặt tên pod cố
 * định nên mỗi pod giữ lại đúng thư mục của mình; Docker Compose đổi hostname khi tạo lại container → thư mục cũ
 * không còn ai dùng, được dọn khi đã bỏ không quá {@link #STALE_AFTER} (trạng thái dựng lại được từ changelog topic).
 */
public final class StreamsStateDirs {

    private static final Logger log = LoggerFactory.getLogger(StreamsStateDirs.class);
    static final Duration STALE_AFTER = Duration.ofDays(2);

    private StreamsStateDirs() {
    }

    /** Gọi trong main() trước khi Spring khởi động Kafka Streams. */
    public static void cleanupStale(String baseDir, String ownName) {
        Path base = Path.of(baseDir);
        if (!Files.isDirectory(base)) {
            return;
        }
        Instant cutoff = Instant.now().minus(STALE_AFTER);
        try (Stream<Path> children = Files.list(base)) {
            children.filter(Files::isDirectory)
                    .filter(dir -> !dir.getFileName().toString().equals(ownName))
                    .filter(dir -> lastModified(dir).isBefore(cutoff))
                    .forEach(StreamsStateDirs::delete);
        } catch (IOException | UncheckedIOException e) {
            log.warn("Không dọn được thư mục trạng thái Kafka Streams cũ: {}", e.getMessage());
        }
    }

    /** Thời điểm sửa gần nhất của bất kỳ file nào bên trong (thư mục cha không đổi khi file con được ghi). */
    static Instant lastModified(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.map(p -> {
                try {
                    return Files.getLastModifiedTime(p).toInstant();
                } catch (IOException e) {
                    return Instant.EPOCH;
                }
            }).max(Comparator.naturalOrder()).orElse(Instant.EPOCH);
        } catch (IOException e) {
            return Instant.now(); // không đọc được → coi như đang dùng, không xóa
        }
    }

    private static void delete(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            log.info("Đã dọn thư mục trạng thái Kafka Streams không còn dùng: {}", dir);
        } catch (IOException e) {
            log.warn("Không xóa được {}: {}", dir, e.getMessage());
        }
    }
}
