// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.service.telemetry.InstallIdentityService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real repository + work-session + auto-enable services for one project, with the identity guard on
 * (dev-board#2536). The database is mocked: one project row with a fixed uid.
 */
final class VersionTestRig {

    final ProjectRepoService repo;
    final WorkSessionService sessions;
    final VersionLifecycleService lifecycle;
    final Project project;
    final ProjectRepository projects;
    final UserRepository users;

    private VersionTestRig(ProjectRepoService repo, WorkSessionService sessions, VersionLifecycleService lifecycle,
                           Project project, ProjectRepository projects, UserRepository users) {
        this.repo = repo;
        this.sessions = sessions;
        this.lifecycle = lifecycle;
        this.project = project;
        this.projects = projects;
        this.users = users;
    }

    /** A lifecycle service over the given (e.g. spied) work-session service, sharing this rig's repository. */
    VersionLifecycleService lifecycleOver(WorkSessionService sessions) {
        return lifecycleOver(sessions, Runnable::run);
    }

    /** Same, with the given executor (e.g. one that queues, like production's asynchronous task executor). */
    VersionLifecycleService lifecycleOver(WorkSessionService sessions, java.util.concurrent.Executor executor) {
        return new VersionLifecycleService(sessions, repo, projects, users, mock(ProjectRemoteRepository.class), executor);
    }

    /** Managed project: work tree {@code {storage}/projects/{id}}, repository {@code {storage}/repos/project-{id}.git}. */
    static VersionTestRig managed(Path storage, long id, String uid) {
        return create(storage, id, uid, null, false);
    }

    /** Managed project whose auto-enable requests reach the lifecycle service synchronously. */
    static VersionTestRig managedForwardingAutoEnable(Path storage, long id, String uid) {
        return create(storage, id, uid, null, true);
    }

    /** Local-folder project: the work tree is the user's own folder; the repository still lives under storage. */
    static VersionTestRig localFolder(Path storage, long id, String uid, Path folder) {
        return create(storage, id, uid, folder, false);
    }

    @SuppressWarnings("unchecked")
    private static VersionTestRig create(Path storage, long id, String uid, Path folder, boolean forward) {
        Project project = new Project();
        project.setId(id);
        project.setUid(uid);
        project.setUserId(9100L);
        if (folder != null) project.setLocalRoot(folder.toString());
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(id)).thenReturn(Optional.of(project));

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(storage.toAbsolutePath().toString());
        ProjectRepoService repo = new ProjectRepoService(new ProjectStorageResolver(props, projects));
        ObjectProvider<ProjectRepository> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(projects);
        ObjectProvider<ProjectCatalogService> c = mock(ObjectProvider.class);
        ObjectProvider<InstallIdentityService> i = mock(ObjectProvider.class);
        repo.setIdentityGuardForTest(new RepoIdentityGuard(p, c, i));

        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findByProjectId(any())).thenReturn(new ArrayList<>());
        UserRepository users = mock(UserRepository.class);
        User u = new User();
        u.setUsername("陆知微");
        when(users.findById(any())).thenReturn(Optional.of(u));
        ProjectTreeManifestService manifests = new ProjectTreeManifestService(
                files, repo, new ObjectMapper(), users, projects);

        WorkSessionRepository rows = mock(WorkSessionRepository.class);
        when(rows.findByProjectIdOrderByStartedAtDesc(any())).thenReturn(List.of());
        when(rows.findFirstByProjectIdAndStatusAndSessionType(any(), any(), any())).thenReturn(Optional.empty());
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        VersionLifecycleService[] lifecycleRef = new VersionLifecycleService[1];
        WorkSessionService sessions = new WorkSessionService(repo, manifests, rows, scheduler, files, e -> {
            if (forward && e instanceof WorkSessionService.AutoEnableRequest request) {
                lifecycleRef[0].onAutoEnableRequest(request);
            }
        });
        sessions.setDebounceMillis(600_000);

        VersionLifecycleService lifecycle = new VersionLifecycleService(sessions, repo, projects, users,
                mock(ProjectRemoteRepository.class), Runnable::run);
        lifecycleRef[0] = lifecycle;
        return new VersionTestRig(repo, sessions, lifecycle, project, projects, users);
    }
}
