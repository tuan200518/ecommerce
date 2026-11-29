package com.shop.auth.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;

public interface OneTimeTokenRepository extends JpaRepository<OneTimeToken, Long> {

    Optional<OneTimeToken> findByTokenHashAndPurpose(String tokenHash, String purpose);

    /** Đánh dấu đã dùng một cách nguyên tử: hai request cùng token chỉ một bên nhận 1. */
    @Modifying
    @Query("update OneTimeToken t set t.usedAt = :now where t.id = :id and t.usedAt is null and t.expiresAt > :now")
    int consume(Long id, Instant now);

    /** Tính một lượt thử TRƯỚC khi so mã → gửi song song cũng không vượt quá số lượt cho phép. */
    @Modifying
    @Query("""
            update OneTimeToken t set t.attempts = t.attempts + 1
            where t.id = :id and t.usedAt is null and t.expiresAt > :now and t.attempts < :max""")
    int tryAttempt(Long id, Instant now, int max);

    @Modifying
    @Query("update OneTimeToken t set t.usedAt = :now where t.userId = :userId and t.purpose = :purpose and t.usedAt is null")
    int invalidate(Long userId, String purpose, Instant now);

    boolean existsByUserIdAndPurposeAndCreatedAtAfter(Long userId, String purpose, Instant after);

    @Modifying
    @Query("delete from OneTimeToken t where t.expiresAt < :before")
    int deleteExpiredBefore(Instant before);
}
