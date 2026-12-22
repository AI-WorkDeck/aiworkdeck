// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.UserAssistantMemory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserAssistantMemoryRepository extends JpaRepository<UserAssistantMemory, Long> {
    List<UserAssistantMemory> findByAssistantIdAndDeletedFalseOrderByCreatedAtDescIdDesc(Long assistantId);
    Optional<UserAssistantMemory> findByIdAndAssistantIdAndDeletedFalse(Long id, Long assistantId);
}
