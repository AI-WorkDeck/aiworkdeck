// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.UserAssistantMemory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface UserAssistantMemoryRepository extends JpaRepository<UserAssistantMemory, Long> {
    List<UserAssistantMemory> findByAssistantIdAndDeletedFalseOrderByCreatedAtDescIdDesc(Long assistantId);
    Optional<UserAssistantMemory> findByIdAndAssistantIdAndDeletedFalse(Long id, Long assistantId);

    /** 含早先只打了 deleted 标记的行。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from UserAssistantMemory m where m.assistantId=:assistantId")
    void deleteByAssistantId(@Param("assistantId") Long assistantId);
}
