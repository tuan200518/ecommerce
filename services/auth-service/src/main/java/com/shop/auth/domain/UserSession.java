package com.shop.auth.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Phiên đăng nhập. Access token (JWT) sống ngắn và mang id phiên; refresh token được xoay vòng sau mỗi lần dùng,
 * CSDL chỉ giữ bản băm.
 */
@Entity
@Table(name = "user_sessions", indexes = {
        @Index(name = "idx_session_user", columnList = "userId"),
        @Index(name = "idx_session_revoked", columnList = "revokedAt")
})
public class UserSession {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 64)
    private String refreshHash;

    /** Refresh token ngay trước đó – dùng lại sau thời gian ân hạn nghĩa là token đã bị đánh cắp. */
    @Column(length = 64)
    private String previousHash;

    private Instant rotatedAt;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant lastUsedAt;

    @Column(nullable = false)
    private Instant expiresAt;

    private Instant revokedAt;

    @Column(length = 64)
    private String revokeReason;

    @Column(length = 64)
    private String ip;

    @Column(length = 255)
    private String userAgent;

    protected UserSession() {
    }

    public UserSession(String id, long userId, String refreshHash, Instant now, Instant expiresAt, String ip,
                       String userAgent) {
        this.id = id;
        this.userId = userId;
        this.refreshHash = refreshHash;
        this.createdAt = now;
        this.lastUsedAt = now;
        this.expiresAt = expiresAt;
        this.ip = ip;
        this.userAgent = userAgent;
    }

    public boolean isActive(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }

    public void rotate(String newHash, Instant now, Instant newExpiry) {
        previousHash = refreshHash;
        refreshHash = newHash;
        rotatedAt = now;
        lastUsedAt = now;
        expiresAt = newExpiry;
    }

    public void revoke(String reason, Instant now) {
        if (revokedAt == null) {
            revokedAt = now;
            revokeReason = reason;
        }
    }

    public String getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getRefreshHash() {
        return refreshHash;
    }

    public String getPreviousHash() {
        return previousHash;
    }

    public Instant getRotatedAt() {
        return rotatedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastUsedAt() {
        return lastUsedAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public String getIp() {
        return ip;
    }

    public String getUserAgent() {
        return userAgent;
    }
}
