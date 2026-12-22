// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.UserAssistantMatter;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface UserAssistantMatterRepository extends JpaRepository<UserAssistantMatter, Long> {
    List<UserAssistantMatter> findByAssistantId(Long assistantId);
    List<UserAssistantMatter> findByAssistantIdIn(Collection<Long> assistantIds);
    List<UserAssistantMatter> findByProjectId(Long projectId);
    boolean existsByAssistantIdAndProjectId(Long assistantId, Long projectId);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from UserAssistantMatter m where m.assistantId=:assistantId")
    void deleteByAssistantId(@Param("assistantId") Long assistantId);
}
