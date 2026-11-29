package com.shop.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Phát hành và xác thực JWT (HMAC-SHA256) dùng chung giữa Auth Service và API Gateway. */
public class JwtService {

    private static final String ISSUER = "shop-auth-service";

    /**
     * Access token đã xác thực.
     *
     * @param sessionId phiên đăng nhập (bảng user_sessions của Auth Service) – Gateway từ chối nếu phiên bị thu hồi
     */
    public record VerifiedToken(AuthenticatedUser user, String sessionId, Instant expiresAt) {
    }

    private final SecretKey key;
    private final Duration ttl;

    public JwtService(String secret, Duration ttl) {
        // Secret mẫu nằm công khai trong mã nguồn – ai cũng có thể tự ký token ADMIN, nên từ chối khởi động
        if (secret == null || secret.isBlank() || secret.startsWith("change-me")) {
            throw new IllegalArgumentException("JWT_SECRET chưa được đặt hoặc vẫn là giá trị mẫu. "
                    + "Chạy scripts/init-env để sinh secret ngẫu nhiên.");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalArgumentException("JWT secret phải dài tối thiểu 32 bytes");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
        this.ttl = ttl;
    }

    public String issue(long userId, String email, Set<String> roles, String sessionId) {
        Instant now = Instant.now();
        return Jwts.builder()
                .issuer(ISSUER)
                .id(UUID.randomUUID().toString())
                .subject(Long.toString(userId))
                .claim("email", email)
                .claim("roles", List.copyOf(roles))
                .claim("sid", sessionId)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key)
                .compact();
    }

    /** @throws JwtException nếu token sai chữ ký, hết hạn hoặc không gắn với phiên đăng nhập nào. */
    public VerifiedToken verify(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .requireIssuer(ISSUER)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        String sessionId = claims.get("sid", String.class);
        if (sessionId == null || sessionId.isBlank() || claims.getExpiration() == null) {
            throw new JwtException("Token không có phiên đăng nhập");
        }
        Set<String> roles = new LinkedHashSet<>();
        Object raw = claims.get("roles");
        if (raw instanceof List<?> list) {
            list.forEach(r -> roles.add(String.valueOf(r)));
        }
        return new VerifiedToken(new AuthenticatedUser(Long.parseLong(claims.getSubject()),
                claims.get("email", String.class), roles), sessionId, claims.getExpiration().toInstant());
    }

    public Duration ttl() {
        return ttl;
    }
}
