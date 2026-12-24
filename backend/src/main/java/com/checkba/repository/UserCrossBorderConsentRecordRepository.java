// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.UserCrossBorderConsentRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface UserCrossBorderConsentRecordRepository extends JpaRepository<UserCrossBorderConsentRecord, String> {

    boolean existsByUserId(Long userId);

    List<UserCrossBorderConsentRecord> findByUserIdOrderByAnsweredAt(Long userId);

    List<UserCrossBorderConsentRecord> findByAccountIdIn(Collection<String> accountIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsentRecord r set r.closedAt = :at, r.accountId = coalesce(r.accountId, :accountId) where r.userId = :userId and r.closedAt is null")
    int close(@Param("userId") Long userId, @Param("accountId") String accountId, @Param("at") Instant at);

    @Query("select distinct r.userId from UserCrossBorderConsentRecord r where r.closedAt <= :cutoff")
    List<Long> closedBy(@Param("cutoff") Instant cutoff);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from UserCrossBorderConsentRecord r where r.userId = :userId and r.closedAt <= :cutoff")
    int purge(@Param("userId") Long userId, @Param("cutoff") Instant cutoff);
}
