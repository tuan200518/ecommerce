package com.shop.auth.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/** Token dùng một lần gửi qua email (đặt lại mật khẩu, xác minh email) hoặc thử thách MFA; chỉ lưu bản băm. */
@Entity
@Table(name = "one_time_tokens", indexes = @Index(name = "idx_ott_user", columnList = "userId,purpose"))
public class OneTimeToken {

    public static final String RESET = "PASSWORD_RESET";
    public static final String VERIFY = "EMAIL_VERIFY";
    public static final String MFA = "MFA_LOGIN";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 32)
    private String purpose;

    @Column(nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    /** Đã dùng hoặc bị thay bằng token mới hơn. */
    private Instant usedAt;

    @Column(nullable = false)
    private int attempts;

    protected OneTimeToken() {
    }

    public OneTimeToken(long userId, String purpose, String tokenHash, Instant now, Instant expiresAt) {
        this.userId = userId;
        this.purpose = purpose;
        this.tokenHash = tokenHash;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }
}
