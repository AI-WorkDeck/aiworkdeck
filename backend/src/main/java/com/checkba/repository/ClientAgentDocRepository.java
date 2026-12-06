// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ClientAgentDoc;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.util.List;

public interface ClientAgentDocRepository extends JpaRepository<ClientAgentDoc,Long> {
 List<ClientAgentDoc> findByAgentIdOrderByPathAsc(Long agentId);
 @Modifying @Query("delete from ClientAgentDoc d where d.agentId = ?1") int deleteByAgentId(Long agentId);
}
