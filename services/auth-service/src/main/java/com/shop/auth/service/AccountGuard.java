package com.shop.auth.service;

import com.shop.auth.AuthProperties;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.support.audit.AuditTrail;
import com.shop.support.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * Chống dò mật khẩu / mã MFA: mọi lần sai (đăng nhập, nhập mã MFA, đổi mật khẩu...) cộng vào CÙNG một bộ đếm của tài
 * khoản; đủ {@code max-failed-logins} lần liên tiếp → tạm khóa.
 * <p>
 * Các phương thức chạy trong transaction của caller; caller phải khai báo {@code noRollbackFor = ApiException.class}
 * để bộ đếm và audit được lưu dù request trả lỗi.
 */
@Component
public class AccountGuard {

    private static final Logger log = LoggerFactory.getLogger(AccountGuard.class);

    private final UserAccountRepository users;
    private final PasswordEncoder encoder;
    private final AuditTrail audit;
    private final MeterRegistry meters;
    private final AuthProperties props;

    public AccountGuard(UserAccountRepository users, PasswordEncoder encoder, AuditTrail audit, MeterRegistry meters,
                        AuthProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.audit = audit;
        this.meters = meters;
        this.props = props;
    }

    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiException.class)
    public void requireNotLocked(UserAccount user) {
        Instant now = Instant.now();
        if (user.isLocked(now)) {
            record(user.getId(), user.getEmail(), "LOGIN_BLOCKED", "Đăng nhập khi đang bị tạm khóa");
            throw locked(Duration.between(now, user.getLockedUntil()));
        }
    }

    /** Xác nhận lại mật khẩu trước thao tác nhạy cảm (đổi mật khẩu, bật/tắt MFA). */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiException.class)
    public void requirePassword(UserAccount user, String password) {
        requireNotLocked(user);
        if (!encoder.matches(password, user.getPasswordHash())) {
            throw failed(user, "PASSWORD_CHECK_FAILED", "Sai mật khẩu hiện tại",
                    ApiException.badRequest("Mật khẩu hiện tại không đúng"));
        }
    }

    /**
     * Ghi nhận một lần sai.
     *
     * @return lỗi để caller ném: {@code error}, hoặc 423 nếu lần sai này làm tài khoản bị khóa
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiException.class)
    public ApiException failed(UserAccount user, String action, String what, ApiException error) {
        long id = user.getId();
        String email = user.getEmail();
        int max = props.maxFailedLogins();
        users.incrementFailures(id);
        int attempts = users.findById(id).map(UserAccount::getFailedLoginAttempts).orElse(max);
        if (attempts >= max) {
            users.lockUntil(id, Instant.now().plus(props.lockDuration()));
            log.warn("Tạm khóa tài khoản {} sau {} lần sai liên tiếp", email, max);
            record(id, email, "ACCOUNT_LOCKED", what + " – sai " + max + " lần liên tiếp, tạm khóa "
                    + props.lockDuration().toMinutes() + " phút");
            return locked(props.lockDuration());
        }
        record(id, email, action, what + " (lần " + attempts + "/" + max + ")");
        return error;
    }

    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiException.class)
    public void record(Long userId, String email, String action, String detail) {
        meters.counter("shop.auth.logins", "result", action.toLowerCase(Locale.ROOT)).increment();
        audit.recordFailureInTransaction(userId, email, action, "USER", userId, detail);
    }

    private static ApiException locked(Duration remaining) {
        long minutes = Math.max(1, remaining.toSeconds() / 60 + 1);
        return new ApiException(HttpStatus.LOCKED,
                "Tài khoản tạm khóa do đăng nhập sai nhiều lần. Vui lòng thử lại sau khoảng " + minutes + " phút");
    }
}
