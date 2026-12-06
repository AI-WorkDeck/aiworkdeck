// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgentMessage;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;
import java.util.*;

public interface ClientAgentMessageRepository extends JpaRepository<ClientAgentMessage,Long> {
 List<ClientAgentMessage> findByAgentIdAndClientUserIdAndIdGreaterThanOrderByIdAsc(Long agentId, Long clientUserId, Long afterId, Pageable page);
 List<ClientAgentMessage> findByAgentIdAndClientUserIdOrderByIdDesc(Long agentId, Long clientUserId, Pageable page);
 Optional<ClientAgentMessage> findFirstByAgentIdAndClientUserIdAndClientMessageId(Long agentId, Long clientUserId, String clientMessageId);
 boolean existsByClientUserIdAndStatus(Long clientUserId, String status);
 long countByClientUserIdAndRoleAndCreatedAtAfter(Long clientUserId, String role, Instant after);
 long countByAgentIdAndRoleAndCreatedAtAfter(Long agentId, String role, Instant after);
 List<ClientAgentMessage> findByStatus(String status);
 @Modifying @Query("delete from ClientAgentMessage m where m.agentId = ?1") int deleteByAgentId(Long agentId);
}
