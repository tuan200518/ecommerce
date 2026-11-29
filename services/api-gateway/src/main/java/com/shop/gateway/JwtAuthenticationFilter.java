package com.shop.gateway;

import com.shop.common.security.AuthHeaders;
import com.shop.common.security.AuthenticatedUser;
import com.shop.common.security.JwtService;
import com.shop.common.security.JwtService.VerifiedToken;
import com.shop.common.security.Roles;
import com.shop.gateway.session.SessionRevocations;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * Xác thực JWT cho mọi request đi qua Gateway.
 * <ol>
 *   <li>Luôn xóa các header X-User-* / X-Session-Id do client gửi lên (chống giả mạo danh tính) và gắn X-Client-Ip
 *       do Gateway tự xác định ({@link ClientIp}) cho rate limit / nhật ký kiểm toán.</li>
 *   <li>Đọc token từ header Authorization; query param access_token CHỈ được chấp nhận cho luồng SSE (EventSource
 *       không gửi được header) và bị gỡ khỏi URL trước khi chuyển tiếp để không lọt vào log của service.</li>
 *   <li>Phiên đã bị thu hồi (đăng xuất, đổi mật khẩu, khóa tài khoản, đổi vai trò) → coi như token không hợp lệ.
 *       Luồng SSE đang mở bị cắt khi token hết hạn hoặc phiên bị thu hồi.</li>
 *   <li>Token hợp lệ → gắn X-User-Id / X-User-Email / X-User-Roles cho service phía sau.</li>
 *   <li>Đường dẫn cần đăng nhập mà không có token hợp lệ → 401; thiếu vai trò → 403.</li>
 * </ol>
 * Redis lỗi → không kiểm tra được thu hồi: khách hàng vẫn được phục vụ (token sống ngắn nên rủi ro có giới hạn),
 * còn tài khoản nhân viên bị từ chối (503) vì quyền cao hơn.
 */
@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private enum Check {VALID, REVOKED, UNAVAILABLE}

    private final JwtService jwt;
    private final SessionRevocations revocations;
    private final MeterRegistry meters;
    private final Duration streamRecheck;

    @Autowired
    public JwtAuthenticationFilter(JwtService jwt, SessionRevocations revocations, MeterRegistry meters) {
        this(jwt, revocations, meters, Duration.ofSeconds(15));
    }

    JwtAuthenticationFilter(JwtService jwt, SessionRevocations revocations, MeterRegistry meters,
                            Duration streamRecheck) {
        this.jwt = jwt;
        this.revocations = revocations;
        this.meters = meters;
        this.streamRecheck = streamRecheck;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String raw = extractToken(exchange.getRequest());
        VerifiedToken token = raw == null ? null : verify(raw);
        if (token == null) {
            return proceed(exchange, chain, null, raw != null);
        }
        return check(token).flatMap(result -> {
            if (result == Check.VALID) {
                return proceed(exchange, chain, token, true);
            }
            boolean isPublic = AccessPolicy.isPublic(exchange.getRequest().getMethod(),
                    exchange.getRequest().getPath().value());
            if (result == Check.UNAVAILABLE && !isPublic) {
                return reject(exchange, HttpStatus.SERVICE_UNAVAILABLE,
                        "Tạm thời không xác minh được phiên đăng nhập, vui lòng thử lại sau ít giây");
            }
            return proceed(exchange, chain, null, true);
        });
    }

    private VerifiedToken verify(String raw) {
        try {
            return jwt.verify(raw);
        } catch (Exception e) {
            log.debug("Token không hợp lệ: {}", e.getMessage());
            return null;
        }
    }

    private Mono<Check> check(VerifiedToken token) {
        return Mono.defer(() -> revocations.isRevoked(token.sessionId()))
                .map(revoked -> revoked ? Check.REVOKED : Check.VALID)
                .onErrorResume(e -> {
                    meters.counter("shop.gateway.revocation.check.failed").increment();
                    log.warn("Không kiểm tra được phiên bị thu hồi (Redis lỗi?): {}", e.toString());
                    boolean customerOnly = token.user().roles().stream().allMatch(Roles.CUSTOMER::equals);
                    return Mono.just(customerOnly ? Check.VALID : Check.UNAVAILABLE);
                });
    }

    private Mono<Void> proceed(ServerWebExchange exchange, GatewayFilterChain chain, VerifiedToken token,
                               boolean tokenSent) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();
        boolean isPublic = AccessPolicy.isPublic(request.getMethod(), path);
        AuthenticatedUser user = token == null ? null : token.user();

        if (user == null && !isPublic) {
            return reject(exchange, HttpStatus.UNAUTHORIZED,
                    tokenSent ? "Phiên đăng nhập không hợp lệ hoặc đã hết hạn" : "Yêu cầu đăng nhập");
        }
        if (user != null && !isPublic && !AccessPolicy.isAllowed(user, path)) {
            return reject(exchange, HttpStatus.FORBIDDEN, user.hasRole(Roles.MFA_SETUP)
                    ? "Tài khoản nhân viên phải thiết lập xác thực 2 lớp trước khi sử dụng"
                    : "Bạn không có quyền truy cập chức năng này");
        }

        String clientIp = ClientIp.resolve(request);
        ServerHttpRequest.Builder builder = request.mutate().headers(h -> {
            h.remove(AuthHeaders.USER_ID);
            h.remove(AuthHeaders.USER_EMAIL);
            h.remove(AuthHeaders.USER_ROLES);
            h.remove(AuthHeaders.SESSION_ID);
            h.set(AuthHeaders.CLIENT_IP, clientIp);
            if (user != null) {
                h.set(AuthHeaders.USER_ID, Long.toString(user.userId()));
                h.set(AuthHeaders.USER_EMAIL, user.email() == null ? "" : user.email());
                h.set(AuthHeaders.USER_ROLES, String.join(",", user.roles()));
                h.set(AuthHeaders.SESSION_ID, token.sessionId());
            }
        });
        if (request.getQueryParams().containsKey("access_token")) {
            builder.uri(UriComponentsBuilder.fromUri(request.getURI())
                    .replaceQueryParam("access_token").build(true).toUri());
        }
        Mono<Void> forwarded = chain.filter(exchange.mutate().request(builder.build()).build());
        return token != null && isStream(request) ? forwarded.takeUntilOther(streamEnd(token)) : forwarded;
    }

    /** Phát tín hiệu khi token hết hạn hoặc phiên bị thu hồi → cắt SSE (trình duyệt nối lại bằng token mới). */
    private Mono<Long> streamEnd(VerifiedToken token) {
        Mono<Long> expired = Mono.delay(Duration.between(Instant.now(), token.expiresAt()).plusSeconds(1));
        Mono<Long> revoked = Flux.interval(streamRecheck).onBackpressureDrop()
                .concatMap(i -> check(token).filter(c -> c == Check.REVOKED).map(c -> i), 1)
                .next();
        return Mono.firstWithValue(expired, revoked);
    }

    private static boolean isStream(ServerHttpRequest request) {
        return HttpMethod.GET.equals(request.getMethod()) && request.getPath().value().endsWith("/stream");
    }

    private static String extractToken(ServerHttpRequest request) {
        String header = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring(7).trim();
        }
        String query = isStream(request) ? request.getQueryParams().getFirst("access_token") : null;
        return query == null || query.isBlank() ? null : query;
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String detail) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        String body = "{\"status\":" + status.value() + ",\"title\":\"" + status.getReasonPhrase()
                + "\",\"detail\":\"" + detail + "\"}";
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
