// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;
import java.util.*;

public interface ClientAgentRepository extends JpaRepository<ClientAgent,Long> {
 Optional<ClientAgent> findByProjectId(Long projectId);
 List<ClientAgent> findByNoBalanceAtIsNotNullOrLimitNoticeAtIsNotNull();
 // Single columns: these run beside a publish, which writes the whole row.
 @Modifying @Query("update ClientAgent a set a.noBalanceAt = ?2, a.noBalanceReadAt = null where a.id = ?1 and a.noBalanceAt is null") int noBalance(Long id, Instant at);
 @Modifying @Query("update ClientAgent a set a.noBalanceAt = null, a.noBalanceReadAt = null where a.id = ?1 and a.noBalanceAt is not null") int balanceBack(Long id);
 @Query("select a.id from ClientAgent a where a.clientMonthlyLimitCents is null and a.limitNoticeAt is null and a.id > ?1 order by a.id") List<Long> withoutLimitNotice(Long afterId, org.springframework.data.domain.Pageable page);
 @Modifying @Query("update ClientAgent a set a.limitNoticeAt = ?2 where a.id in ?1 and a.clientMonthlyLimitCents is null and a.limitNoticeAt is null") int announceDefaultLimit(Collection<Long> ids, Instant at);
 @Modifying @Query("update ClientAgent a set a.noBalanceReadAt = ?2 where a.projectId = ?1 and a.noBalanceAt is not null and a.noBalanceReadAt is null") int noBalanceRead(Long projectId, Instant at);
 @Modifying @Query("update ClientAgent a set a.limitNoticeReadAt = ?2 where a.projectId = ?1 and a.limitNoticeAt is not null and a.limitNoticeReadAt is null") int limitNoticeRead(Long projectId, Instant at);
}
