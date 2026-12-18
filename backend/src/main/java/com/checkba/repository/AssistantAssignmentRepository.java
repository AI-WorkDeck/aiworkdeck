// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;

public interface AssistantAssignmentRepository extends JpaRepository<AssistantAssignment, Long> {
    List<AssistantAssignment> findByProjectIdAndUserIdAndStateNotOrderByCreatedAtDesc(Long projectId, Long userId, String state);
    List<AssistantAssignment> findByStateAndTriggerType(String state, String triggerType);
    List<AssistantAssignment> findByStateAndTriggerTypeAndNextFireAtLessThanEqual(String state, String triggerType, LocalDateTime now);
    List<AssistantAssignment> findByStateAndPausedReason(String state, String pausedReason);
}
