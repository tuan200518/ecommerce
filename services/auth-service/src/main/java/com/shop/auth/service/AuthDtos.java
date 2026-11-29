package com.shop.auth.service;

import com.shop.auth.domain.UserAccount;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class AuthDtos {

    public record UserDto(long id, String email, String fullName, Set<String> roles, boolean enabled,
                          Instant createdAt, Instant lastLoginAt, boolean mfaEnabled, boolean emailVerified) {
        public static UserDto from(UserAccount u) {
            return new UserDto(u.getId(), u.getEmail(), u.getFullName(), Set.copyOf(u.getRoles()), u.isEnabled(),
                    u.getCreatedAt(), u.getLastLoginAt(), u.isMfaEnabled(), u.isEmailVerified());
        }
    }

    /**
     * @param mfaToken         khác null = mật khẩu đúng nhưng còn phải nhập mã MFA ({@code accessToken} là null)
     * @param mfaSetupRequired nhân viên bắt buộc MFA nhưng chưa thiết lập – token chỉ dùng được cho API thiết lập
     */
    public record TokenResponse(String accessToken, String tokenType, long expiresIn, UserDto user, String mfaToken,
                                boolean mfaSetupRequired) {
    }

    /** @param refreshToken đặt vào cookie HttpOnly, không bao giờ nằm trong body; null = giữ nguyên cookie hiện tại */
    public record Issued(TokenResponse body, String refreshToken) {
    }

    /** Thiết bị gọi API, hiển thị trong danh sách phiên đăng nhập. */
    public record ClientInfo(String ip, String userAgent) {
        public static final ClientInfo NONE = new ClientInfo(null, null);

        public ClientInfo {
            ip = cut(ip, 64);
            userAgent = cut(userAgent, 255);
        }

        private static String cut(String s, int max) {
            return s == null || s.length() <= max ? s : s.substring(0, max);
        }
    }

    public record SessionDto(String id, String ip, String userAgent, Instant createdAt, Instant lastUsedAt,
                             Instant expiresAt, boolean current) {
    }

    /** @param qrPath đường vẽ SVG của mã QR (viewBox {@code 0 0 qrSize qrSize}) */
    public record MfaSetup(String secret, String otpauthUri, String qrPath, int qrSize) {
    }

    public record MfaStatus(boolean enabled, boolean required, long recoveryCodesLeft) {
    }

    public record RecoveryCodes(List<String> codes) {
    }

    private AuthDtos() {
    }
}
