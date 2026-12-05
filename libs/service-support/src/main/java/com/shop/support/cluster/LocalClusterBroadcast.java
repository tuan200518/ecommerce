package com.shop.support.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Chỉ một bản sao: giao thẳng cho handler trong cùng tiến trình. Cũng là đường dự phòng khi Redis lỗi. */
public class LocalClusterBroadcast implements ClusterBroadcast {

    private static final Logger log = LoggerFactory.getLogger(LocalClusterBroadcast.class);

    private final Map<String, List<Consumer<String>>> handlers = new ConcurrentHashMap<>();

    @Override
    public void publish(String channel, String message) {
        deliver(channel, message);
    }

    @Override
    public void subscribe(String channel, Consumer<String> handler) {
        handlers.computeIfAbsent(channel, c -> new CopyOnWriteArrayList<>()).add(handler);
    }

    /** Lỗi của một handler (vd. client SSE vừa ngắt) không chặn các handler khác. */
    void deliver(String channel, String message) {
        for (Consumer<String> h : handlers.getOrDefault(channel, List.of())) {
            try {
                h.accept(message);
            } catch (Exception e) {
                log.debug("Handler của kênh {} lỗi: {}", channel, e.getMessage());
            }
        }
    }
}
