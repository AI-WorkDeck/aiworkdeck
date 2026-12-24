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

    boolean existsByAccountIdIn(Collection<String> accountIds);

    List<UserCrossBorderConsentRecord> findByAccountIdInOrderByAnsweredAt(Collection<String> accountIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsentRecord r set r.closedAt = :at where r.accountId in :ids and r.closedAt is null")
    int close(@Param("ids") Collection<String> ids, @Param("at") Instant at);

    @Query("select distinct r.accountId from UserCrossBorderConsentRecord r where r.closedAt <= :cutoff")
    List<String> closedBy(@Param("cutoff") Instant cutoff);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from UserCrossBorderConsentRecord r where r.accountId = :id and r.closedAt <= :cutoff")
    int purge(@Param("id") String id, @Param("cutoff") Instant cutoff);
}
