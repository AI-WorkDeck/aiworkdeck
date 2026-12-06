// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgentEscalation;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.util.*;

public interface ClientAgentEscalationRepository extends JpaRepository<ClientAgentEscalation,Long> {
 List<ClientAgentEscalation> findByProjectIdOrderByIdDesc(Long projectId, Pageable page);
 List<ClientAgentEscalation> findByStatusOrderByIdDesc(String status, Pageable page);
 long countByProjectIdAndStatus(Long projectId, String status);
 Optional<ClientAgentEscalation> findFirstByQuestionMessageId(Long questionMessageId);
 @Modifying @Query("delete from ClientAgentEscalation e where e.agentId = ?1") int deleteByAgentId(Long agentId);
}
