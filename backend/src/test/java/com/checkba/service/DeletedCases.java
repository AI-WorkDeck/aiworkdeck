// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The real ProjectPresence over a case table held in memory: every case is there until a test deletes it. */
public final class DeletedCases {

    private final Set<Long> gone = ConcurrentHashMap.newKeySet();
    public final ProjectPresence presence;

    public DeletedCases() {
        this(mock(PlatformTransactionManager.class));
    }

    public DeletedCases(PlatformTransactionManager tx) {
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.existsById(any())).thenAnswer(i -> !gone.contains(i.<Long>getArgument(0)));
        when(projects.lockForImWrite(any())).thenAnswer(i ->
                gone.contains(i.<Long>getArgument(0)) ? Optional.empty() : Optional.of(new Project()));
        presence = new ProjectPresence(projects, tx);
    }

    public void delete(long projectId) {
        gone.add(projectId);
    }
}
