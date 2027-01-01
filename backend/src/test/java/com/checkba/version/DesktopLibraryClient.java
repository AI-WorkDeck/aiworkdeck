// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;

import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The desktop app's side of a project on the case library, fed with that library's own answers; the library refuses every push. */
public record DesktopLibraryClient(CloudSyncService cloud, ProjectRemote remote) {
    public static final long LOCAL = 7L;

    /** @param library answers a GET for this path, starting at /api */
    public static DesktopLibraryClient of(long project, long user, String username, Function<String, String> library) {
        ProjectRepoService repo = mock(ProjectRepoService.class);
        WorkSessionService sessions = mock(WorkSessionService.class);
        CloudConnection connection = new CloudConnection();
        connection.setId(1L);
        connection.setUserId(user);
        connection.setServerUrl("https://test.invalid");
        connection.setUsername(username);
        connection.setDeviceToken("synthetic");
        CloudConnectionRepository connections = mock(CloudConnectionRepository.class);
        when(connections.findById(1L)).thenReturn(Optional.of(connection));
        ProjectRemote remote = new ProjectRemote();
        remote.setProjectId(LOCAL);
        remote.setConnectionId(1L);
        remote.setRemoteProjectId(String.valueOf(project));
        ProjectRemoteRepository remotes = mock(ProjectRemoteRepository.class);
        when(remotes.findByProjectId(LOCAL)).thenReturn(Optional.of(remote));
        when(sessions.repoLock(LOCAL)).thenReturn(new ReentrantLock());
        when(repo.mainBranch()).thenReturn("refs/heads/master");
        when(repo.pushMainlineToOrigin(eq(LOCAL), any(), any())).thenThrow(new VersionException("push failed",
                new RuntimeException("https://test.invalid/git/" + project + ".git: git-receive-pack not permitted")));
        CloudSyncService cloud = new CloudSyncService(repo, sessions, mock(ProjectTreeManifestService.class), mock(ProjectFileRepository.class),
                connections, remotes, mock(ProjectRepository.class)) {
            @Override protected String httpGet(String url, String token) { return library.apply(url.substring("https://test.invalid".length())); }
        };
        cloud.backgroundRetryDelaysMs = new long[0];
        return new DesktopLibraryClient(cloud, remote);
    }
}
