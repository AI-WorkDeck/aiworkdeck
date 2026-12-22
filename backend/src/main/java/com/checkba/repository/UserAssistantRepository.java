// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.UserAssistant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserAssistantRepository extends JpaRepository<UserAssistant, Long> {
    /** 默认助理在前，其余按建立先后。 */
    List<UserAssistant> findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(Long userId);
    Optional<UserAssistant> findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(Long userId);
    Optional<UserAssistant> findByIdAndUserIdAndDeletedFalse(Long id, Long userId);
    Optional<UserAssistant> findFirstByHomeProjectIdAndDeletedFalse(Long homeProjectId);
}
