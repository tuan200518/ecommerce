package com.shop.auth;

import com.shop.auth.security.SecretCipher;
import com.shop.auth.security.Totp;
import com.shop.support.web.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityPrimitivesTest {

    /** Vector kiểm thử của RFC 6238 (khóa ASCII 12345678901234567890, SHA-1) – 6 số cuối. */
    @Test
    void totp_matchesRfc6238Vectors() {
        String secret = Totp.base32("12345678901234567890".getBytes(StandardCharsets.US_ASCII));
        assertThat(secret).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        assertThat(Totp.code(secret, 59 / 30)).isEqualTo("287082");
        assertThat(Totp.code(secret, 1111111109L / 30)).isEqualTo("081804");
        assertThat(Totp.code(secret, 1111111111L / 30)).isEqualTo("050471");
        assertThat(Totp.code(secret, 1234567890L / 30)).isEqualTo("005924");
        assertThat(Totp.code(secret, 2000000000L / 30)).isEqualTo("279037");
        assertThat(Totp.code(secret, 20000000000L / 30)).isEqualTo("353130");
    }

    @Test
    void totp_acceptsOneStepOfClockSkew_only() {
        String secret = Totp.newSecret();
        Instant now = Instant.parse("2026-11-29T00:00:15Z");
        long step = Totp.step(now);
        for (int d = -1; d <= 1; d++) {
            assertThat(Totp.match(secret, Totp.code(secret, step + d), now)).hasValue(step + d);
        }
        assertThat(Totp.match(secret, Totp.code(secret, step - 3), now)).isEmpty();
        assertThat(Totp.match(secret, Totp.code(secret, step + 3), now)).isEmpty();
        for (String bad : new String[]{null, "", "12345", "1234567", "abcdef", "١٢٣٤٥٦"}) {
            assertThat(Totp.match(secret, bad, now)).isEmpty();
        }
    }

    private static SecretCipher cipher(String key) {
        return new SecretCipher(new AuthProperties(null, null, null, null, null, key, Set.of(), null, null, null, null,
                null, null));
    }

    @Test
    void cipher_isRandomized_boundToOwner_andKeyDependent() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        SecretCipher c = cipher(key);
        String sealed = c.encrypt("SECRET", "user:1");
        assertThat(c.encrypt("SECRET", "user:1")).isNotEqualTo(sealed);
        assertThat(c.decrypt(sealed, "user:1")).isEqualTo("SECRET");
        assertThatThrownBy(() -> c.decrypt(sealed, "user:2")).isInstanceOf(IllegalStateException.class);
        byte[] other = new byte[32];
        other[0] = 1;
        assertThatThrownBy(() -> cipher(Base64.getEncoder().encodeToString(other)).decrypt(sealed, "user:1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher("").encrypt("x", "user:1")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> cipher("c2hvcnQ=")).isInstanceOf(IllegalArgumentException.class);
    }
}
