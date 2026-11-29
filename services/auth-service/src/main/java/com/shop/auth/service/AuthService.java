package com.shop.auth.service;

import com.shop.auth.AuthProperties;
import com.shop.auth.domain.OneTimeToken;
import com.shop.auth.domain.OneTimeTokenRepository;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.security.Secrets;
import com.shop.auth.service.AuthDtos.ClientInfo;
import com.shop.auth.service.AuthDtos.Issued;
import com.shop.auth.service.AuthDtos.TokenResponse;
import com.shop.auth.service.AuthDtos.UserDto;
import com.shop.common.event.EventTypes;
import com.shop.common.event.Topics;
import com.shop.common.event.payload.UserEvents.UserLoggedIn;
import com.shop.common.event.payload.UserEvents.UserRegistered;
import com.shop.common.event.payload.UserEvents.UserRolesChanged;
import com.shop.common.security.AuthenticatedUser;
import com.shop.common.security.Roles;
import com.shop.support.audit.AuditTrail;
import com.shop.support.outbox.OutboxService;
import com.shop.support.web.ApiException;
import com.shop.support.web.PageResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final String BAD_CREDENTIALS = "Email hoặc mật khẩu không đúng";

    static final int MFA_ATTEMPTS = 5;

    private final UserAccountRepository users;
    private final OneTimeTokenRepository tokens;
    private final PasswordEncoder encoder;
    private final OutboxService outbox;
    private final AuditTrail audit;
    private final MeterRegistry meters;
    private final AccountGuard guard;
    private final SessionService sessions;
    private final MfaService mfa;
    private final PasswordService passwords;
    private final AuthProperties props;
    /** BCrypt của một chuỗi ngẫu nhiên – chỉ để so khớp "giả" khi email không tồn tại. */
    private final String dummyHash;

    public AuthService(UserAccountRepository users, OneTimeTokenRepository tokens, PasswordEncoder encoder,
                       OutboxService outbox, AuditTrail audit, MeterRegistry meters, AccountGuard guard,
                       SessionService sessions, MfaService mfa, PasswordService passwords, AuthProperties props) {
        this.users = users;
        this.tokens = tokens;
        this.encoder = encoder;
        this.outbox = outbox;
        this.audit = audit;
        this.meters = meters;
        this.guard = guard;
        this.sessions = sessions;
        this.mfa = mfa;
        this.passwords = passwords;
        this.props = props;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    @Transactional
    public Issued register(String email, String password, String fullName, String referralCode, ClientInfo client) {
        UserAccount user = createUser(email, password, fullName, Set.of(Roles.CUSTOMER), referralCode);
        user.setEmailVerified(false);
        passwords.sendVerification(user);
        return sessions.open(user, client);
    }

    /** Dùng chung cho đăng ký và tạo tài khoản mẫu; phát UserRegistered (User Service tạo hồ sơ). */
    @Transactional
    public UserAccount createUser(String email, String password, String fullName, Set<String> roles) {
        return createUser(email, password, fullName, roles, null);
    }

    @Transactional
    public UserAccount createUser(String email, String password, String fullName, Set<String> roles,
                                  String referralCode) {
        String normalized = email.trim().toLowerCase();
        if (users.existsByEmailIgnoreCase(normalized)) {
            throw ApiException.conflict("Email đã được sử dụng");
        }
        UserAccount user = users.save(new UserAccount(normalized, encoder.encode(password), fullName.trim(), roles));
        outbox.publish(Topics.USER_EVENTS, EventTypes.USER_REGISTERED, String.valueOf(user.getId()),
                new UserRegistered(user.getId(), user.getEmail(), user.getFullName(), Set.copyOf(user.getRoles()),
                        referralCode == null || referralCode.isBlank() ? null : referralCode.trim().toUpperCase()));
        return user;
    }

    /**
     * Đăng nhập. Chống dò mật khẩu theo từng tài khoản ({@link AccountGuard}); Gateway giới hạn thêm theo IP.
     * Tài khoản bật MFA: mật khẩu đúng mới chỉ trả về {@code mfaToken}, phải gọi tiếp {@link #loginMfa}.
     * <p>
     * {@code noRollbackFor}: số lần sai và audit vẫn được lưu dù request kết thúc bằng lỗi 401.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued login(String email, String password, ClientInfo client) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        Optional<UserAccount> found = users.findByEmailIgnoreCase(normalized);
        if (found.isEmpty()) {
            encoder.matches(password, dummyHash); // thời gian phản hồi như khi email tồn tại → khó dò email
            guard.record(null, normalized, "LOGIN_FAILED", "Email không tồn tại");
            throw ApiException.unauthorized(BAD_CREDENTIALS);
        }
        UserAccount user = found.get();
        guard.requireNotLocked(user);
        if (!encoder.matches(password, user.getPasswordHash())) {
            throw guard.failed(user, "LOGIN_FAILED", "Sai mật khẩu", ApiException.unauthorized(BAD_CREDENTIALS));
        }
        requireEnabled(user);
        if (user.isMfaEnabled()) {
            // Chưa đặt lại bộ đếm sai: nếu không, kẻ biết mật khẩu có thể đăng nhập lại để dò mã MFA không giới hạn
            Instant now = Instant.now();
            tokens.invalidate(user.getId(), OneTimeToken.MFA, now);
            String token = Secrets.token();
            tokens.save(new OneTimeToken(user.getId(), OneTimeToken.MFA, Secrets.sha256(token), now,
                    now.plus(props.mfaChallengeTtl())));
            return new Issued(new TokenResponse(null, null, 0, null, token, false), null);
        }
        return complete(user, client);
    }

    /** Bước 2 của đăng nhập: mã TOTP hoặc mã khôi phục. */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued loginMfa(String mfaToken, String code, ClientInfo client) {
        Instant now = Instant.now();
        OneTimeToken challenge = tokens.findByTokenHashAndPurpose(Secrets.sha256(mfaToken), OneTimeToken.MFA)
                .filter(t -> tokens.tryAttempt(t.getId(), now, MFA_ATTEMPTS) == 1)
                .orElseThrow(() -> ApiException.unauthorized("Phiên xác thực đã hết hạn, vui lòng đăng nhập lại"));
        UserAccount user = users.findById(challenge.getUserId()).filter(UserAccount::isMfaEnabled)
                .orElseThrow(() -> ApiException.unauthorized("Phiên xác thực đã hết hạn, vui lòng đăng nhập lại"));
        requireEnabled(user);
        mfa.verify(user, code);
        if (tokens.consume(challenge.getId(), Instant.now()) != 1) {
            throw ApiException.unauthorized("Phiên xác thực đã hết hạn, vui lòng đăng nhập lại");
        }
        return complete(users.findById(challenge.getUserId()).orElseThrow(), client);
    }

    private Issued complete(UserAccount user, ClientInfo client) {
        boolean hadFailures = user.getFailedLoginAttempts() > 0;
        user.recordLogin();
        meters.counter("shop.auth.logins", "result", "success").increment();
        // Ghi audit đăng nhập thành công của nhân viên (và của khách vừa có lần sai) – không ghi mọi lượt của khách
        if (hadFailures || user.getRoles().stream().anyMatch(r -> !Roles.CUSTOMER.equals(r))) {
            audit.record(new AuthenticatedUser(user.getId(), user.getEmail(), Set.copyOf(user.getRoles())),
                    "LOGIN_SUCCEEDED", "USER", user.getId(), hadFailures ? "Đăng nhập thành công sau lần nhập sai" : null);
        }
        outbox.publish(Topics.USER_EVENTS, EventTypes.USER_LOGGED_IN, String.valueOf(user.getId()),
                new UserLoggedIn(user.getId(), user.getEmail()));
        return sessions.open(user, client);
    }

    private void requireEnabled(UserAccount user) {
        if (!user.isEnabled()) {
            guard.record(user.getId(), user.getEmail(), "LOGIN_BLOCKED", "Tài khoản đã bị quản trị viên khóa");
            throw ApiException.forbidden("Tài khoản đã bị khóa");
        }
    }

    @Transactional(readOnly = true)
    public UserDto me(long userId) {
        return users.findById(userId).map(UserDto::from)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy tài khoản"));
    }

    // ------------------------------------------------------------------ Quản trị tài khoản

    @Transactional(readOnly = true)
    public PageResponse<UserDto> list(String q, int page, int size) {
        PageRequest pr = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        if (q == null || q.isBlank()) {
            return PageResponse.of(users.findAllByOrderByIdAsc(pr), UserDto::from);
        }
        return PageResponse.of(users.findByEmailContainingIgnoreCaseOrFullNameContainingIgnoreCaseOrderByIdAsc(
                q.trim(), q.trim(), pr), UserDto::from);
    }

    @Transactional
    public UserDto changeRoles(AuthenticatedUser actor, long userId, Set<String> roles) {
        if (roles.isEmpty() || !Roles.ALL.containsAll(roles)) {
            throw ApiException.badRequest("Danh sách vai trò không hợp lệ: " + roles);
        }
        UserAccount user = users.findById(userId).orElseThrow(() -> ApiException.notFound("Không tìm thấy tài khoản"));
        if (actor.userId() == userId && !roles.contains(Roles.ADMIN)) {
            throw ApiException.badRequest("Không thể tự gỡ quyền ADMIN của chính mình");
        }
        Set<String> before = new TreeSet<>(user.getRoles());
        user.setRoles(roles);
        // Token đang lưu hành còn mang vai trò cũ → buộc đăng nhập lại
        sessions.revokeAll(userId, null, "ROLES_CHANGED");
        outbox.publish(Topics.USER_EVENTS, EventTypes.USER_ROLES_CHANGED, String.valueOf(user.getId()),
                new UserRolesChanged(user.getId(), user.getEmail(), Set.copyOf(roles)));
        audit.record(actor, "USER_ROLES_CHANGED", "USER", user.getId(),
                user.getEmail() + ": " + before + " → " + new TreeSet<>(roles));
        return UserDto.from(user);
    }

    @Transactional
    public UserDto setEnabled(AuthenticatedUser actor, long userId, boolean enabled) {
        if (actor.userId() == userId && !enabled) {
            throw ApiException.badRequest("Không thể tự khóa tài khoản của chính mình");
        }
        UserAccount user = users.findById(userId).orElseThrow(() -> ApiException.notFound("Không tìm thấy tài khoản"));
        user.setEnabled(enabled);
        if (!enabled) {
            sessions.revokeAll(userId, null, "ACCOUNT_DISABLED");
        }
        audit.record(actor, enabled ? "USER_ENABLED" : "USER_DISABLED", "USER", user.getId(), user.getEmail());
        return UserDto.from(user);
    }
}
