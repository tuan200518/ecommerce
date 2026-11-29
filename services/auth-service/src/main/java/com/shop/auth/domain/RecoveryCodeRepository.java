package com.shop.auth.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;

public interface RecoveryCodeRepository extends JpaRepository<RecoveryCode, Long> {

    @Modifying
    @Query("update RecoveryCode c set c.usedAt = :now where c.userId = :userId and c.codeHash = :hash and c.usedAt is null")
    int use(Long userId, String hash, Instant now);

    long countByUserIdAndUsedAtIsNull(Long userId);

    @Modifying
    @Query("delete from RecoveryCode c where c.userId = :userId")
    int deleteForUser(Long userId);
}
