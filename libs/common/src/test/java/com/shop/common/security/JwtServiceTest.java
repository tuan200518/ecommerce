package com.shop.common.security;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String SECRET = "unit-test-secret-unit-test-secret-0123456789";

    @Test
    void roundTrip_keepsIdentityAndSession() {
        JwtService jwt = new JwtService(SECRET, Duration.ofMinutes(5));
        JwtService.VerifiedToken t = jwt.verify(jwt.issue(7, "a@b.c", Set.of(Roles.ADMIN), "sid-1"));
        assertThat(t.user().userId()).isEqualTo(7);
        assertThat(t.user().roles()).containsExactly(Roles.ADMIN);
        assertThat(t.sessionId()).isEqualTo("sid-1");
        assertThat(t.expiresAt()).isAfter(Instant.now().plusSeconds(200));
    }

    @Test
    void missingSampleOrShortSecret_refusesToStart() {
        for (String bad : new String[]{null, "", "  ", "change-me-please-this-is-a-dev-only-secret-0123456789", "short"}) {
            assertThatThrownBy(() -> new JwtService(bad, Duration.ofMinutes(5))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void tokenWithoutSession_isRejected() {
        String legacy = Jwts.builder().issuer("shop-auth-service").subject("1")
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertThatThrownBy(() -> new JwtService(SECRET, Duration.ofMinutes(5)).verify(legacy))
                .isInstanceOf(JwtException.class);
    }
}
