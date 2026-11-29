package com.shop.auth.service;

import com.shop.auth.AuthProperties;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.domain.UserSession;
import com.shop.auth.domain.UserSessionRepository;
import com.shop.auth.security.Secrets;
import com.shop.auth.service.AuthDtos.ClientInfo;
import com.shop.auth.service.AuthDtos.Issued;
import com.shop.auth.service.AuthDtos.SessionDto;
import com.shop.auth.service.AuthDtos.TokenResponse;
import com.shop.auth.service.AuthDtos.UserDto;
import com.shop.common.security.JwtService;
import com.shop.common.security.Roles;
import com.shop.support.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Phiên đăng nhập: phát hành / làm mới / thu hồi token. */
@Service
public class SessionService {

    /** Hai tab làm mới gần như cùng lúc: tab chậm hơn gửi refresh token vừa bị thay – không phải bị đánh cắp. */
    static final Duration ROTATION_GRACE = Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(SessionService.class);
    private static final String EXPIRED = "Phiên đăng nhập đã hết hạn, vui lòng đăng nhập lại";

    private final UserSessionRepository sessions;
    private final UserAccountRepository users;
    private final JwtService jwt;
    private final RevocationPublisher publisher;
    private final AccountGuard guard;
    private final AuthProperties props;

    public SessionService(UserSessionRepository sessions, UserAccountRepository users, JwtService jwt,
                          RevocationPublisher publisher, AccountGuard guard, AuthProperties props) {
        this.sessions = sessions;
        this.users = users;
        this.jwt = jwt;
        this.publisher = publisher;
        this.guard = guard;
        this.props = props;
    }

    @Transactional
    public Issued open(UserAccount user, ClientInfo client) {
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        String secret = Secrets.token();
        sessions.save(new UserSession(id, user.getId(), Secrets.sha256(secret), now, now.plus(props.refreshTtl()),
                client.ip(), client.userAgent()));
        return new Issued(token(user, id), id + "." + secret);
    }

    /**
     * Đổi refresh token lấy access token mới; refresh token được xoay vòng. Dùng lại refresh token cũ (sau thời gian
     * ân hạn) nghĩa là có hai bên cùng giữ token → thu hồi cả phiên.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued refresh(String refreshToken) {
        int dot = refreshToken == null ? -1 : refreshToken.indexOf('.');
        if (dot <= 0) {
            throw ApiException.unauthorized(EXPIRED);
        }
        Instant now = Instant.now();
        UserSession session = sessions.lockById(refreshToken.substring(0, dot))
                .filter(s -> s.isActive(now))
                .orElseThrow(() -> ApiException.unauthorized(EXPIRED));
        UserAccount user = users.findById(session.getUserId()).filter(UserAccount::isEnabled)
                .orElseThrow(() -> ApiException.unauthorized(EXPIRED));
        String hash = Secrets.sha256(refreshToken.substring(dot + 1));

        if (Secrets.sameHash(hash, session.getRefreshHash())) {
            String secret = Secrets.token();
            Instant limit = session.getCreatedAt().plus(props.sessionMaxAge());
            Instant expiry = now.plus(props.refreshTtl());
            session.rotate(Secrets.sha256(secret), now, expiry.isBefore(limit) ? expiry : limit);
            return new Issued(token(user, session.getId()), session.getId() + "." + secret);
        }
        if (Secrets.sameHash(hash, session.getPreviousHash())) {
            if (session.getRotatedAt().plus(ROTATION_GRACE).isAfter(now)) {
                return new Issued(token(user, session.getId()), null);
            }
            log.warn("Refresh token cũ của phiên {} bị dùng lại – thu hồi phiên", session.getId());
            guard.record(user.getId(), user.getEmail(), "SESSION_REUSE_DETECTED",
                    "Refresh token cũ bị dùng lại (có thể bị đánh cắp) – đã thu hồi phiên");
            revoke(List.of(session), "REUSE_DETECTED");
        }
        throw ApiException.unauthorized(EXPIRED);
    }

    /** Đăng xuất: theo phiên của access token, hoặc theo refresh token khi access token đã hết hạn. */
    @Transactional
    public void logout(String sessionId, String refreshToken) {
        String id = sessionId;
        if (id == null && refreshToken != null && refreshToken.indexOf('.') > 0) {
            int dot = refreshToken.indexOf('.');
            String hash = Secrets.sha256(refreshToken.substring(dot + 1));
            id = sessions.findById(refreshToken.substring(0, dot))
                    .filter(s -> Secrets.sameHash(hash, s.getRefreshHash()) || Secrets.sameHash(hash, s.getPreviousHash()))
                    .map(UserSession::getId).orElse(null);
        }
        if (id != null) {
            sessions.findById(id).ifPresent(s -> revoke(List.of(s), "LOGOUT"));
        }
    }

    @Transactional(readOnly = true)
    public List<SessionDto> list(long userId, String currentId) {
        return sessions.findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByLastUsedAtDesc(userId, Instant.now())
                .stream().limit(50)
                .map(s -> new SessionDto(s.getId(), s.getIp(), s.getUserAgent(), s.getCreatedAt(), s.getLastUsedAt(),
                        s.getExpiresAt(), s.getId().equals(currentId)))
                .toList();
    }

    @Transactional
    public void revokeOwn(long userId, String sessionId) {
        UserSession s = sessions.findById(sessionId).filter(x -> x.getUserId() == userId)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy phiên đăng nhập"));
        revoke(List.of(s), "USER_REVOKED");
    }

    /** @param exceptId phiên được giữ lại (thiết bị đang thao tác), null = thu hồi tất cả */
    @Transactional
    public int revokeAll(long userId, String exceptId, String reason) {
        List<UserSession> active = sessions
                .findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByLastUsedAtDesc(userId, Instant.now())
                .stream().filter(s -> !s.getId().equals(exceptId)).toList();
        revoke(active, reason);
        return active.size();
    }

    private void revoke(List<UserSession> list, String reason) {
        Instant now = Instant.now();
        List<String> ids = list.stream().peek(s -> s.revoke(reason, now)).map(UserSession::getId).toList();
        if (ids.isEmpty()) {
            return;
        }
        sessions.saveAll(list);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publisher.publish(ids);
            }
        });
    }

    boolean mfaRequired(UserAccount user) {
        return !Collections.disjoint(user.getRoles(), props.mfaRequiredRoles());
    }

    private TokenResponse token(UserAccount user, String sessionId) {
        boolean setup = mfaRequired(user) && !user.isMfaEnabled();
        Set<String> roles = setup ? Set.of(Roles.MFA_SETUP) : user.getRoles();
        return new TokenResponse(jwt.issue(user.getId(), user.getEmail(), roles, sessionId), "Bearer",
                jwt.ttl().toSeconds(), UserDto.from(user), null, setup);
    }
}
