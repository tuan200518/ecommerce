package com.shop.support.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Phát tới mọi bản sao qua Redis Pub/Sub, kênh {@code shop:broadcast:<service>:<channel>}.
 * <ul>
 *   <li>Bản sao phát cũng nhận lại thông điệp của chính nó qua Redis → mỗi bản sao giao đúng một lần.</li>
 *   <li>Gửi trên MỘT luồng riêng và giao tin nhận được trên MỘT luồng riêng khác: không làm chậm request /
 *       transaction, và giữ thứ tự theo từng bản sao phát (tin nhắn chat không đảo).</li>
 *   <li>Redis là phụ: Redis lỗi lúc khởi động không làm service lỗi (đăng ký kênh được thử lại mỗi 5 giây), Redis lỗi
 *       lúc gửi → giao cục bộ như khi chỉ có một bản sao; cảnh báo ghi tối đa mỗi phút một lần.</li>
 * </ul>
 */
public class RedisClusterBroadcast implements ClusterBroadcast, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RedisClusterBroadcast.class);
    private static final long WARN_EVERY_MS = 60_000;
    private static final long RETRY_SECONDS = 5;

    private final StringRedisTemplate redis;
    private final RedisConnectionFactory connectionFactory;
    private final String prefix;
    private final LocalClusterBroadcast local = new LocalClusterBroadcast();
    /** Một luồng: giữ thứ tự gửi; cũng chạy việc thử đăng ký lại kênh. */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cluster-broadcast");
        t.setDaemon(true);
        return t;
    });
    /**
     * Một luồng giao tin nhận từ Redis cho handler. Mặc định container giao MỖI tin trên một luồng mới
     * (SimpleAsyncTaskExecutor) → tin chat đến client sai thứ tự (test đã bắt được). Không giao thẳng trên luồng I/O
     * của Lettuce vì đẩy SSE có thể chậm.
     */
    private final ExecutorService delivery = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cluster-broadcast-delivery");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, MessageListener> listeners = new LinkedHashMap<>();
    private RedisMessageListenerContainer container;
    /** Đã đăng ký mọi kênh với Redis chưa – chưa thì bản sao này tự giao cho mình (không nhận lại qua Redis được). */
    private volatile boolean subscribed = true;
    private boolean retryScheduled;
    private volatile long lastWarn;

    public RedisClusterBroadcast(RedisConnectionFactory connectionFactory, String service) {
        this.connectionFactory = connectionFactory;
        this.redis = new StringRedisTemplate(connectionFactory);
        this.prefix = "shop:broadcast:" + service + ":";
    }

    @Override
    public void publish(String channel, String message) {
        worker.execute(() -> {
            try {
                redis.convertAndSend(prefix + channel, message);
                if (!subscribed) {
                    local.deliver(channel, message);
                }
            } catch (Exception e) {
                warn("Redis Pub/Sub lỗi ({}) – chỉ đẩy realtime tới client của bản sao này", e.getMessage());
                local.deliver(channel, message);
            }
        });
    }

    @Override
    public synchronized void subscribe(String channel, Consumer<String> handler) {
        local.subscribe(channel, handler);
        // Một listener Redis cho mỗi kênh; nhiều handler cùng kênh do LocalClusterBroadcast chia lại
        if (!listeners.containsKey(channel)) {
            listeners.put(channel, (message, pattern) ->
                    local.deliver(channel, new String(message.getBody(), StandardCharsets.UTF_8)));
            subscribed = false;
            connect();
        }
    }

    /** (Tạo lại) container và đăng ký mọi kênh; lỗi → thử lại sau. Container hỏng giữa chừng được bỏ hẳn. */
    private synchronized void connect() {
        if (subscribed) {
            return;
        }
        RedisMessageListenerContainer fresh = new RedisMessageListenerContainer();
        try {
            if (container != null) {
                destroyQuietly(container);
                container = null;
            }
            fresh.setConnectionFactory(connectionFactory);
            fresh.setTaskExecutor(delivery::execute); // giữ thứ tự giao (FIFO, một luồng)
            fresh.setRecoveryInterval(RETRY_SECONDS * 1000); // mất kết nối sau khi đã đăng ký: container tự nối lại
            fresh.afterPropertiesSet();
            fresh.start();
            listeners.forEach((channel, listener) -> fresh.addMessageListener(listener, new ChannelTopic(prefix + channel)));
            container = fresh;
            subscribed = true;
            log.info("Đã đăng ký kênh Redis {} cho realtime giữa các bản sao", listeners.keySet());
        } catch (Exception e) {
            destroyQuietly(fresh);
            warn("Chưa đăng ký được kênh Redis ({}) – thử lại sau " + RETRY_SECONDS
                    + " giây; trong lúc đó chỉ đẩy realtime tới client của bản sao này", e.getMessage());
            if (!retryScheduled) {
                retryScheduled = true;
                worker.schedule(() -> {
                    synchronized (this) {
                        retryScheduled = false;
                    }
                    connect();
                }, RETRY_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    private void warn(String format, String detail) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > WARN_EVERY_MS) {
            lastWarn = now;
            log.warn(format, detail);
        }
    }

    private static void destroyQuietly(RedisMessageListenerContainer c) {
        try {
            c.destroy();
        } catch (Exception ignored) {
            // đang dọn container lỗi – không còn gì để làm
        }
    }

    @Override
    public void destroy() throws Exception {
        worker.shutdown();
        worker.awaitTermination(2, TimeUnit.SECONDS);
        synchronized (this) {
            if (container != null) {
                container.destroy();
            }
        }
        delivery.shutdown();
    }
}
