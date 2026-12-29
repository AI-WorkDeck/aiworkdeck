// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ProjectTranscriptConsent;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface ProjectTranscriptConsentRepository extends JpaRepository<ProjectTranscriptConsent, Long> {
    Optional<ProjectTranscriptConsent> findByProjectId(Long projectId);
}
