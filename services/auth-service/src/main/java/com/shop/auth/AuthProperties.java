package com.shop.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Set;

/**
 * Cấu hình xác thực (shop.auth.*).
 *
 * @param refreshTtl        phiên không hoạt động quá thời gian này sẽ hết hạn
 * @param sessionMaxAge     tuổi thọ tối đa của phiên, dù vẫn hoạt động
 * @param cookieSecure      true khi chạy sau HTTPS (cookie chỉ gửi qua HTTPS)
 * @param mfaKey            khóa AES-256 (base64) mã hóa bí mật TOTP trong CSDL; trống = không cho thiết lập MFA
 * @param mfaRequiredRoles  vai trò bắt buộc dùng MFA (chưa thiết lập thì chỉ được vào trang thiết lập)
 * @param publicUrl         địa chỉ web dùng trong email – KHÔNG lấy từ header Host để tránh bị chèn link giả
 * @param mailSkipPattern   không gửi email xác minh tới địa chỉ khớp mẫu (khách ảo của simulator)
 */
@ConfigurationProperties(prefix = "shop.auth")
public record AuthProperties(Integer maxFailedLogins, Duration lockDuration, Duration refreshTtl,
                             Duration sessionMaxAge, Boolean cookieSecure, String mfaKey,
                             Set<String> mfaRequiredRoles, Duration mfaChallengeTtl, Duration resetTtl,
                             Duration verifyTtl, String publicUrl, String mailFrom, String mailSkipPattern) {

    public AuthProperties {
        maxFailedLogins = maxFailedLogins == null ? 5 : maxFailedLogins;
        lockDuration = lockDuration == null ? Duration.ofMinutes(5) : lockDuration;
        refreshTtl = refreshTtl == null ? Duration.ofDays(7) : refreshTtl;
        sessionMaxAge = sessionMaxAge == null ? Duration.ofDays(30) : sessionMaxAge;
        cookieSecure = cookieSecure != null && cookieSecure;
        mfaKey = mfaKey == null ? "" : mfaKey;
        mfaRequiredRoles = mfaRequiredRoles == null ? Set.of() : mfaRequiredRoles;
        mfaChallengeTtl = mfaChallengeTtl == null ? Duration.ofMinutes(5) : mfaChallengeTtl;
        resetTtl = resetTtl == null ? Duration.ofMinutes(30) : resetTtl;
        verifyTtl = verifyTtl == null ? Duration.ofDays(2) : verifyTtl;
        publicUrl = publicUrl == null ? "http://localhost:3000" : publicUrl;
        mailFrom = mailFrom == null ? "no-reply@shop.local" : mailFrom;
        mailSkipPattern = mailSkipPattern == null ? "" : mailSkipPattern;
    }
}
