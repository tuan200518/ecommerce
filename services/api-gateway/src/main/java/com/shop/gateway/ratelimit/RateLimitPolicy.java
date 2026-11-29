package com.shop.gateway.ratelimit;

import org.springframework.http.HttpMethod;

/** Chọn "xô" giới hạn cho một request. Quy tắc đầu tiên khớp được áp dụng; không khớp → xô mặc định. */
public final class RateLimitPolicy {

    /**
     * @param name    tên xô (dùng trong khóa Redis và nhãn metric)
     * @param perUser true → đếm theo người dùng nếu đã đăng nhập (ngược lại theo IP); false → luôn theo IP
     */
    public record Rule(String name, int limit, boolean perUser) {
    }

    private final RateLimitProperties props;

    public RateLimitPolicy(RateLimitProperties props) {
        this.props = props;
    }

    public Rule match(HttpMethod method, String path) {
        if (HttpMethod.POST.equals(method)) {
            switch (path) {
                case "/api/auth/login" -> {
                    return new Rule("login", props.loginPerMinute(), false);
                }
                case "/api/auth/register" -> {
                    return new Rule("register", props.registerPerMinute(), false);
                }
                // Dò mã / gửi email hàng loạt: đếm theo IP
                case "/api/auth/login/mfa", "/api/auth/password/forgot", "/api/auth/password/reset",
                     "/api/auth/email/verify" -> {
                    return new Rule("auth-sensitive", props.authSensitivePerMinute(), false);
                }
                // Đoán mật khẩu / mã TOTP khi đã đăng nhập: đếm theo người dùng
                case "/api/auth/password/change", "/api/auth/mfa/setup", "/api/auth/mfa/enable",
                     "/api/auth/mfa/disable", "/api/auth/email/resend" -> {
                    return new Rule("auth-account", props.authAccountPerMinute(), true);
                }
                // API công khai ghi dữ liệu thống kê – hạn chế làm giả CTR
                case "/api/recommendations/clicks" -> {
                    return new Rule("rec-clicks", props.recClicksPerMinute(), true);
                }
                case "/api/orders" -> {
                    return new Rule("orders", props.ordersPerMinute(), true);
                }
                case "/api/promotions/quote" -> {
                    return new Rule("promotion-quote", props.promotionQuotePerMinute(), true);
                }
                default -> {
                }
            }
        }
        return new Rule("default", props.defaultPerMinute(), true);
    }
}
