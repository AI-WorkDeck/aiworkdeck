// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignmentSeenFile;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AssistantAssignmentSeenFileRepository extends JpaRepository<AssistantAssignmentSeenFile, Long> {
    boolean existsByAssignmentIdAndFileUid(Long assignmentId, String fileUid);

    boolean existsByAssignmentIdAndSha256(Long assignmentId, String sha256);
}
