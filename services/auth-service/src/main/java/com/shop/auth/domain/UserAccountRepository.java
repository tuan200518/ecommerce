package com.shop.auth.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;

public interface UserAccountRepository extends JpaRepository<UserAccount, Long> {

    Optional<UserAccount> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);

    Page<UserAccount> findByEmailContainingIgnoreCaseOrFullNameContainingIgnoreCaseOrderByIdAsc(
            String email, String fullName, Pageable pageable);

    Page<UserAccount> findAllByOrderByIdAsc(Pageable pageable);

    /** Tăng nguyên tử trong SQL: gửi nhiều mật khẩu sai song song không làm mất lượt đếm. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update UserAccount u set u.failedLoginAttempts = coalesce(u.failedLoginAttempts, 0) + 1 where u.id = :id")
    int incrementFailures(Long id);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update UserAccount u set u.failedLoginAttempts = 0, u.lockedUntil = :until where u.id = :id")
    int lockUntil(Long id, Instant until);

    /** Ghi nhận bước TOTP vừa dùng; trả 0 nếu bước này đã được dùng (chống dùng lại mã vừa bị nhìn trộm). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update UserAccount u set u.mfaLastStep = :step where u.id = :id and (u.mfaLastStep is null or u.mfaLastStep < :step)")
    int useMfaStep(Long id, long step);
}
