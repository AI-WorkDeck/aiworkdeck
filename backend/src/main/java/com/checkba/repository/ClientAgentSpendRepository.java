// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgentSpend;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;
import java.util.*;

public interface ClientAgentSpendRepository extends JpaRepository<ClientAgentSpend,Long> {
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select s from ClientAgentSpend s where s.projectId = ?1 and s.clientUserId = ?2 and s.month = ?3")
 Optional<ClientAgentSpend> lock(Long projectId, Long clientUserId, String month);
 @Lock(LockModeType.PESSIMISTIC_WRITE)
 @Query("select s from ClientAgentSpend s where s.projectId = ?1 and s.month = ?2 order by s.id")
 List<ClientAgentSpend> lockAll(Long projectId, String month);
 List<ClientAgentSpend> findByProjectIdAndMonthOrderByIdAsc(Long projectId, String month);
 List<ClientAgentSpend> findByMonthAndNoticeLevelGreaterThanOrderByIdDesc(String month, int level);
 // Only the read mark: the amount may be changing at the same moment. A higher reminder that came meanwhile stays unread.
 @Modifying @Query("update ClientAgentSpend s set s.readAt = ?3 where s.id = ?1 and s.noticeLevel = ?2") int read(Long id, int level, Instant at);
}
