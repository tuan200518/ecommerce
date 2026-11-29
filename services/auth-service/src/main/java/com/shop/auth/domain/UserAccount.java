package com.shop.auth.domain;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

@Entity
@Table(name = "users")
public class UserAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 255)
    private String email;

    @Column(nullable = false, length = 100)
    private String passwordHash;

    @Column(nullable = false, length = 150)
    private String fullName;

    @Column(nullable = false)
    private boolean enabled = true;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
    @Column(name = "role", length = 32)
    private Set<String> roles = new LinkedHashSet<>();

    @Column(nullable = false)
    private Instant createdAt;

    private Instant lastLoginAt;

    // Chống dò mật khẩu (thêm ở phiên bản 2.1 – cho phép NULL để ddl-auto=update thêm vào bảng đã có dữ liệu)
    /** Số lần sai mật khẩu liên tiếp kể từ lần đăng nhập thành công gần nhất. */
    private Integer failedLoginAttempts;

    /** Tạm khóa đăng nhập tới thời điểm này. */
    private Instant lockedUntil;

    // MFA + xác minh email (phiên bản 2.4) – nullable vì bảng đã có dữ liệu
    /** Bí mật TOTP đã mã hóa; null = chưa bật MFA. */
    @Column(length = 255)
    private String mfaSecret;
    /** Bí mật vừa sinh, chờ người dùng nhập mã đầu tiên để xác nhận. */
    @Column(length = 255)
    private String mfaPendingSecret;
    private Long mfaLastStep;
    private Boolean emailVerified;

    protected UserAccount() {
    }

    public UserAccount(String email, String passwordHash, String fullName, Set<String> roles) {
        this.email = email;
        this.passwordHash = passwordHash;
        this.fullName = fullName;
        this.roles.addAll(roles);
        this.createdAt = Instant.now();
    }

    public void setRoles(Set<String> roles) {
        this.roles.clear();
        this.roles.addAll(roles);
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public void recordLogin() {
        this.lastLoginAt = Instant.now();
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
    }

    /** Đang trong thời gian tạm khóa do đăng nhập sai nhiều lần. */
    public boolean isLocked(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    public void changePassword(String hash) {
        this.passwordHash = hash;
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
    }

    public boolean isMfaEnabled() {
        return mfaSecret != null;
    }

    public String getMfaSecret() {
        return mfaSecret;
    }

    public String getMfaPendingSecret() {
        return mfaPendingSecret;
    }

    public void setMfaPendingSecret(String encrypted) {
        this.mfaPendingSecret = encrypted;
    }

    public void enableMfa(long step) {
        this.mfaSecret = mfaPendingSecret;
        this.mfaPendingSecret = null;
        this.mfaLastStep = step;
    }

    public void disableMfa() {
        this.mfaSecret = null;
        this.mfaPendingSecret = null;
        this.mfaLastStep = null;
    }

    /** null = tài khoản có từ trước khi bật xác minh email → coi như đã xác minh. */
    public boolean isEmailVerified() {
        return emailVerified == null || emailVerified;
    }

    public void setEmailVerified(boolean verified) {
        this.emailVerified = verified;
    }

    public int getFailedLoginAttempts() {
        return failedLoginAttempts == null ? 0 : failedLoginAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Long getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getFullName() {
        return fullName;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Set<String> getRoles() {
        return roles;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }
}
