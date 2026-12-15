// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.model.entity.Project;
import jakarta.persistence.PostPersist;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * dev-board#2207: every newly inserted project clears the id-keyed stores of an earlier database first.
 *
 * <p>Spring Boot's Hibernate integration builds entity listeners through the application context
 * ({@code SpringBeanContainer}), so each context gets a listener bound to its own storage root. Plain Hibernate
 * (no container) uses the no-arg constructor and does nothing.
 */
public class ProjectStoreQuarantineListener {
    private final ObjectProvider<ProjectStoreQuarantine> quarantine;

    public ProjectStoreQuarantineListener() { this.quarantine = null; }

    @Autowired
    public ProjectStoreQuarantineListener(ObjectProvider<ProjectStoreQuarantine> quarantine) { this.quarantine = quarantine; }

    @PostPersist
    void afterInsert(Project project) {
        ProjectStoreQuarantine q = quarantine == null ? null : quarantine.getIfAvailable();
        if (q == null || project.getId() == null) return;
        String localRoot = project.getLocalRoot();
        q.quarantineLeftovers(project.getId(), localRoot == null || localRoot.isBlank());
    }
}
