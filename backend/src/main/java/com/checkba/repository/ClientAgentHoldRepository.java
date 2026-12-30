// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgentHold;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;
import java.util.*;

/** Every change of state names the state it starts from: of several servers doing the same, one succeeds (dev-board#3010). */
public interface ClientAgentHoldRepository extends JpaRepository<ClientAgentHold,Long> {
 @Modifying @Query("update ClientAgentHold h set h.state = 'SENT', h.sentAt = ?2 where h.id = ?1 and h.state = 'HELD'") int sent(Long id, Instant at);
 @Modifying @Query("update ClientAgentHold h set h.state = 'SETTLED', h.countedMicros = ?2, h.estimated = ?3, h.settledAt = ?4 where h.id = ?1 and h.state <> 'SETTLED'")
 int settle(Long id, long micros, boolean estimated, Instant at);
 @Modifying @Query("update ClientAgentHold h set h.state = 'SETTLED', h.countedMicros = 0, h.settledAt = ?3 where h.id = ?1 and h.state = 'HELD' and h.createdAt < ?2")
 int giveBack(Long id, Instant before, Instant at);
 @Modifying @Query("update ClientAgentHold h set h.state = 'SETTLED', h.countedMicros = h.mostMicros, h.estimated = true, h.settledAt = ?3 where h.id = ?1 and h.state = 'SENT' and h.sentAt < ?2")
 int countAtMost(Long id, Instant before, Instant at);
 @Query("select h from ClientAgentHold h where h.state <> 'SETTLED' and h.createdAt < ?1 and h.id > ?2 order by h.id")
 List<ClientAgentHold> openSince(Instant before, Long afterId, Pageable page);
 @Query("select coalesce(sum(h.mostMicros), 0) from ClientAgentHold h where h.projectId = ?1 and h.clientUserId = ?2 and h.month = ?3 and h.state <> 'SETTLED'")
 long open(Long projectId, Long clientUserId, String month);
 /** [client, millionths] of what is counted without knowing the real usage: open requests and those that never reported any. */
 @Query("select h.clientUserId, sum(h.mostMicros) from ClientAgentHold h where h.projectId = ?1 and h.month = ?2 and (h.state <> 'SETTLED' or h.estimated = true) group by h.clientUserId")
 List<Object[]> unconfirmed(Long projectId, String month);
}
