package com.shop.auth.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.shop.auth.domain.RecoveryCode;
import com.shop.auth.domain.RecoveryCodeRepository;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.security.SecretCipher;
import com.shop.auth.security.Secrets;
import com.shop.auth.security.Totp;
import com.shop.auth.service.AuthDtos.MfaSetup;
import com.shop.auth.service.AuthDtos.MfaStatus;
import com.shop.auth.service.AuthDtos.RecoveryCodes;
import com.shop.auth.service.AuthDtos.UserDto;
import com.shop.common.security.AuthenticatedUser;
import com.shop.support.audit.AuditTrail;
import com.shop.support.web.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/** Xác thực hai lớp bằng ứng dụng sinh mã (TOTP) + mã khôi phục dùng một lần. */
@Service
public class MfaService {

    static final int RECOVERY_CODES = 10;
    private static final ApiException BAD_CODE = ApiException.badRequest("Mã xác thực không đúng hoặc đã được dùng");

    private final UserAccountRepository users;
    private final RecoveryCodeRepository recovery;
    private final SecretCipher cipher;
    private final AccountGuard guard;
    private final SessionService sessions;
    private final AuditTrail audit;
    private final AuthMailer mailer;

    public MfaService(UserAccountRepository users, RecoveryCodeRepository recovery, SecretCipher cipher,
                      AccountGuard guard, SessionService sessions, AuditTrail audit, AuthMailer mailer) {
        this.users = users;
        this.recovery = recovery;
        this.cipher = cipher;
        this.guard = guard;
        this.sessions = sessions;
        this.audit = audit;
        this.mailer = mailer;
    }

    @Transactional(readOnly = true)
    public MfaStatus status(long userId) {
        UserAccount user = load(userId);
        return new MfaStatus(user.isMfaEnabled(), sessions.mfaRequired(user),
                recovery.countByUserIdAndUsedAtIsNull(userId));
    }

    /** Sinh bí mật mới (chưa có hiệu lực tới khi {@link #enable}). Phải nhập lại mật khẩu: token bị lộ là chưa đủ. */
    @Transactional(noRollbackFor = ApiException.class)
    public MfaSetup setup(long userId, String password) {
        UserAccount user = load(userId);
        if (user.isMfaEnabled()) {
            throw ApiException.conflict("Xác thực 2 lớp đã được bật");
        }
        guard.requirePassword(user, password);
        String secret = Totp.newSecret();
        user.setMfaPendingSecret(cipher.encrypt(secret, context(userId)));
        String uri = Totp.uri(secret, user.getEmail());
        BitMatrix qr = qr(uri);
        return new MfaSetup(secret, uri, svgPath(qr), qr.getWidth());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public RecoveryCodes enable(AuthenticatedUser actor, String code, String currentSessionId) {
        UserAccount user = load(actor.userId());
        if (user.isMfaEnabled()) {
            throw ApiException.conflict("Xác thực 2 lớp đã được bật");
        }
        if (user.getMfaPendingSecret() == null) {
            throw ApiException.badRequest("Chưa tạo mã QR thiết lập");
        }
        guard.requireNotLocked(user);
        OptionalLong step = Totp.match(cipher.decrypt(user.getMfaPendingSecret(), context(user.getId())), code, Instant.now());
        if (step.isEmpty()) {
            throw guard.failed(user, "MFA_FAILED", "Sai mã khi bật xác thực 2 lớp", BAD_CODE);
        }
        user.enableMfa(step.getAsLong());
        RecoveryCodes codes = newCodes(user.getId());
        sessions.revokeAll(user.getId(), currentSessionId, "MFA_ENABLED");
        audit.record(actor, "MFA_ENABLED", "USER", user.getId(), user.getEmail());
        mailer.sendNotice(user.getEmail(), "Đã bật xác thực 2 lớp", "Xác thực 2 lớp vừa được bật cho tài khoản của bạn.");
        return codes;
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void disable(AuthenticatedUser actor, String password, String code, String currentSessionId) {
        UserAccount user = load(actor.userId());
        if (!user.isMfaEnabled()) {
            throw ApiException.conflict("Xác thực 2 lớp chưa được bật");
        }
        if (sessions.mfaRequired(user)) {
            throw ApiException.forbidden("Vai trò của bạn bắt buộc dùng xác thực 2 lớp");
        }
        guard.requirePassword(user, password);
        verify(user, code);
        UserAccount fresh = load(actor.userId());
        clear(fresh);
        sessions.revokeAll(fresh.getId(), currentSessionId, "MFA_DISABLED");
        audit.record(actor, "MFA_DISABLED", "USER", fresh.getId(), fresh.getEmail());
        mailer.sendNotice(fresh.getEmail(), "Đã tắt xác thực 2 lớp", "Xác thực 2 lớp vừa bị tắt cho tài khoản của bạn.");
    }

    /** ADMIN gỡ MFA cho người mất cả điện thoại lẫn mã khôi phục. Không tự gỡ được cho chính mình. */
    @Transactional
    public UserDto reset(AuthenticatedUser actor, long userId) {
        if (actor.userId() == userId) {
            throw ApiException.badRequest("Không thể tự gỡ xác thực 2 lớp của chính mình bằng quyền quản trị");
        }
        UserAccount user = load(userId);
        clear(user);
        sessions.revokeAll(userId, null, "MFA_RESET");
        audit.record(actor, "MFA_RESET", "USER", userId, user.getEmail());
        mailer.sendNotice(user.getEmail(), "Xác thực 2 lớp đã được gỡ",
                "Quản trị viên vừa gỡ xác thực 2 lớp của tài khoản bạn.");
        return UserDto.from(user);
    }

    /**
     * Kiểm tra mã TOTP hoặc mã khôi phục; mỗi mã chỉ dùng được một lần.
     * Câu UPDATE có điều kiện xóa persistence context → caller cần nạp lại entity trước khi sửa.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiException.class)
    public void verify(UserAccount user, String code) {
        guard.requireNotLocked(user);
        String input = code == null ? "" : code.trim();
        OptionalLong step = Totp.match(cipher.decrypt(user.getMfaSecret(), context(user.getId())), input, Instant.now());
        if (step.isPresent() && users.useMfaStep(user.getId(), step.getAsLong()) == 1) {
            return;
        }
        if (step.isEmpty() && recovery.use(user.getId(), Secrets.sha256(normalize(input)), Instant.now()) == 1) {
            return;
        }
        throw guard.failed(user, "MFA_FAILED", "Sai mã xác thực 2 lớp", BAD_CODE);
    }

    private void clear(UserAccount user) {
        user.disableMfa();
        recovery.deleteForUser(user.getId());
    }

    private RecoveryCodes newCodes(long userId) {
        recovery.deleteForUser(userId);
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            String raw = Totp.base32(Secrets.bytes(10)); // 80 bit
            recovery.save(new RecoveryCode(userId, Secrets.sha256(raw)));
            codes.add(String.join("-", raw.substring(0, 4), raw.substring(4, 8), raw.substring(8, 12), raw.substring(12)));
        }
        return new RecoveryCodes(codes);
    }

    private static String normalize(String code) {
        return code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
    }

    private static String context(long userId) {
        return "user:" + userId;
    }

    private UserAccount load(long userId) {
        return users.findById(userId).orElseThrow(() -> ApiException.notFound("Không tìm thấy tài khoản"));
    }

    private static BitMatrix qr(String text) {
        try {
            return new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, Map.of(EncodeHintType.MARGIN, 2));
        } catch (WriterException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String svgPath(BitMatrix m) {
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < m.getHeight(); y++) {
            for (int x = 0; x < m.getWidth(); x++) {
                if (m.get(x, y)) {
                    path.append('M').append(x).append(' ').append(y).append("h1v1h-1z");
                }
            }
        }
        return path.toString();
    }
}
