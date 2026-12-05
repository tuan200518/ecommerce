package com.shop.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.common.security.AuthenticatedUser;
import com.shop.support.cluster.ClusterBroadcast;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Quản lý các kết nối SSE đang mở và đẩy thông báo tới đúng người nhận.
 * <p>
 * Nhiều bản sao: người dùng nối SSE vào một bản sao bất kỳ, còn thông báo được tạo ở bản sao nhận sự kiện Kafka
 * (hoặc webhook cảnh báo). Vì vậy mỗi thông báo được phát qua {@link ClusterBroadcast} tới mọi bản sao, và bản sao
 * nào đang giữ kết nối của người nhận thì đẩy xuống.
 */
@Component
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);
    static final String CHANNEL = "notifications";

    private record Client(long userId, Set<String> roles, SseEmitter emitter) {
    }

    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final ClusterBroadcast broadcast;
    private final ObjectMapper mapper;

    public SseHub(ClusterBroadcast broadcast, ObjectMapper mapper) {
        this.broadcast = broadcast;
        this.mapper = mapper;
    }

    @PostConstruct
    void listen() {
        broadcast.subscribe(CHANNEL, this::deliver);
    }

    public SseEmitter connect(AuthenticatedUser user) {
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        Client client = new Client(user.userId(), user.roles(), emitter);
        clients.add(client);
        emitter.onCompletion(() -> clients.remove(client));
        emitter.onTimeout(() -> clients.remove(client));
        emitter.onError(e -> clients.remove(client));
        try {
            emitter.send(SseEmitter.event().name("connected").data("ok"));
        } catch (IOException e) {
            clients.remove(client);
        }
        return emitter;
    }

    public void sendToUser(long userId, Object payload) {
        publish("user", String.valueOf(userId), payload);
    }

    public void sendToRole(String role, Object payload) {
        publish("role", role, payload);
    }

    private void publish(String kind, String target, Object payload) {
        try {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("kind", kind);
            message.put("target", target);
            message.put("data", payload);
            broadcast.publish(CHANNEL, mapper.writeValueAsString(message));
        } catch (Exception e) {
            log.warn("Không phát được thông báo realtime: {}", e.getMessage());
        }
    }

    /** Chạy ở MỌI bản sao: đẩy cho client đang nối vào bản sao này. */
    void deliver(String json) {
        try {
            JsonNode message = mapper.readTree(json);
            String target = message.path("target").asText();
            JsonNode data = message.get("data");
            if ("user".equals(message.path("kind").asText())) {
                long userId = Long.parseLong(target);
                clients.stream().filter(c -> c.userId() == userId).forEach(c -> send(c, data));
            } else {
                clients.stream().filter(c -> c.roles().contains(target)).forEach(c -> send(c, data));
            }
        } catch (Exception e) {
            log.warn("Thông điệp realtime không hợp lệ: {}", e.getMessage());
        }
    }

    public int connectedClients() {
        return clients.size();
    }

    /** Heartbeat giữ kết nối qua proxy/gateway. */
    @Scheduled(fixedRate = 20_000)
    public void heartbeat() {
        clients.forEach(c -> {
            try {
                c.emitter().send(SseEmitter.event().comment("ping"));
            } catch (Exception e) {
                clients.remove(c);
            }
        });
    }

    private void send(Client c, Object payload) {
        try {
            c.emitter().send(SseEmitter.event().name("notification").data(payload));
        } catch (Exception e) {
            log.debug("Ngắt kết nối SSE của user {}: {}", c.userId(), e.getMessage());
            clients.remove(c);
        }
    }
}
