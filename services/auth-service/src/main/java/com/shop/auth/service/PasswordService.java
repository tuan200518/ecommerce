package com.shop.auth.service;

import com.shop.auth.AuthProperties;
import com.shop.auth.domain.OneTimeToken;
import com.shop.auth.domain.OneTimeTokenRepository;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.security.Secrets;
import com.shop.common.security.AuthenticatedUser;
import com.shop.support.audit.AuditTrail;
import com.shop.support.web.ApiException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

/** Đổi / quên mật khẩu và xác minh email. */
@Service
public class PasswordService {

    /** Mỗi tài khoản tối đa một email cùng loại trong khoảng này (chống dội bom hộp thư nạn nhân). */
    private static final Duration MAIL_INTERVAL = Duration.ofMinutes(1);
    private static final String BAD_LINK = "Liên kết không hợp lệ hoặc đã hết hạn, vui lòng yêu cầu liên kết mới";

    private final UserAccountRepository users;
    private final OneTimeTokenRepository tokens;
    private final PasswordEncoder encoder;
    private final AccountGuard guard;
    private final SessionService sessions;
    private final AuthMailer mailer;
    private final AuditTrail audit;
    private final AuthProperties props;

    public PasswordService(UserAccountRepository users, OneTimeTokenRepository tokens, PasswordEncoder encoder,
                           AccountGuard guard, SessionService sessions, AuthMailer mailer, AuditTrail audit,
                           AuthProperties props) {
        this.users = users;
        this.tokens = tokens;
        this.encoder = encoder;
        this.guard = guard;
        this.sessions = sessions;
        this.mailer = mailer;
        this.audit = audit;
        this.props = props;
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void change(AuthenticatedUser actor, String current, String next, String currentSessionId) {
        UserAccount user = users.findById(actor.userId())
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy tài khoản"));
        guard.requirePassword(user, current);
        if (encoder.matches(next, user.getPasswordHash())) {
            throw ApiException.badRequest("Mật khẩu mới phải khác mật khẩu hiện tại");
        }
        apply(user, next, currentSessionId, "PASSWORD_CHANGED", actor);
    }

    /** Luôn trả kết quả giống nhau dù email có tồn tại hay không (chống dò tài khoản). */
    @Transactional
    public void forgot(String email) {
        users.findByEmailIgnoreCase(email.trim().toLowerCase(Locale.ROOT)).filter(UserAccount::isEnabled)
                .ifPresent(user -> {
                    String token = issue(user.getId(), OneTimeToken.RESET, props.resetTtl());
                    if (token != null) {
                        audit.record(null, "PASSWORD_RESET_REQUESTED", "USER", user.getId(), user.getEmail());
                        mailer.sendReset(user.getEmail(), token);
                    }
                });
    }

    @Transactional
    public void reset(String token, String next) {
        UserAccount user = consume(token, OneTimeToken.RESET);
        if (!user.isEnabled()) {
            throw ApiException.badRequest(BAD_LINK);
        }
        user.setEmailVerified(true); // mở được link trong hộp thư = sở hữu email
        // Không đăng nhập luôn: tài khoản bật MFA vẫn phải nhập mã
        apply(user, next, null, "PASSWORD_RESET", actor(user));
    }

    private void apply(UserAccount user, String next, String keepSession, String action, AuthenticatedUser actor) {
        user.changePassword(encoder.encode(next));
        users.saveAndFlush(user);
        Instant now = Instant.now();
        tokens.invalidate(user.getId(), OneTimeToken.RESET, now);
        tokens.invalidate(user.getId(), OneTimeToken.MFA, now);
        sessions.revokeAll(user.getId(), keepSession, action);
        audit.record(actor, action, "USER", user.getId(), user.getEmail());
        mailer.sendNotice(user.getEmail(), "Mật khẩu đã được thay đổi",
                "Mật khẩu tài khoản của bạn vừa được thay đổi; các thiết bị khác đã bị đăng xuất.");
    }

    @Transactional
    public void sendVerification(UserAccount user) {
        String token = issue(user.getId(), OneTimeToken.VERIFY, props.verifyTtl());
        if (token != null) {
            mailer.sendVerification(user.getEmail(), token);
        }
    }

    @Transactional
    public void resendVerification(long userId) {
        users.findById(userId).filter(u -> !u.isEmailVerified()).ifPresent(this::sendVerification);
    }

    @Transactional
    public void verifyEmail(String token) {
        consume(token, OneTimeToken.VERIFY).setEmailVerified(true);
    }

    /** @return null nếu vừa gửi một email cùng loại */
    private String issue(long userId, String purpose, Duration ttl) {
        Instant now = Instant.now();
        if (tokens.existsByUserIdAndPurposeAndCreatedAtAfter(userId, purpose, now.minus(MAIL_INTERVAL))) {
            return null;
        }
        tokens.invalidate(userId, purpose, now);
        String token = Secrets.token();
        tokens.save(new OneTimeToken(userId, purpose, Secrets.sha256(token), now, now.plus(ttl)));
        return token;
    }

    private UserAccount consume(String token, String purpose) {
        OneTimeToken t = tokens.findByTokenHashAndPurpose(Secrets.sha256(token), purpose)
                .filter(x -> tokens.consume(x.getId(), Instant.now()) == 1)
                .orElseThrow(() -> ApiException.badRequest(BAD_LINK));
        return users.findById(t.getUserId()).orElseThrow(() -> ApiException.badRequest(BAD_LINK));
    }

    private static AuthenticatedUser actor(UserAccount u) {
        return new AuthenticatedUser(u.getId(), u.getEmail(), Set.copyOf(u.getRoles()));
    }
}
