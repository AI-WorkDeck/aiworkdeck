// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.controller.AuthController;
import com.checkba.controller.CloudController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectMemberService;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;

import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * dev-board#2967: the case library's member-removal response may now carry {@code data.sharedCodeRevoked}. The desktop
 * passes it through so the dialog can say the shared code was revoked; an older case library that doesn't send it
 * gets exactly the answer it got before.
 */
class CloudRemoveMemberResponseCompatTest {
    final List<String> deletes = new ArrayList<>();
    String deleteAnswer;
    CloudSyncService cloud;
    CloudController controller;

    @BeforeEach void setup() {
        ProjectRepoService repo = mock(ProjectRepoService.class);
        WorkSessionService sessions = mock(WorkSessionService.class);
        ProjectRemoteRepository remotes = mock(ProjectRemoteRepository.class);
        CloudConnection conn = new CloudConnection();
        conn.setId(1L); conn.setUserId(42L); conn.setServerUrl("https://test.invalid");
        conn.setUsername("shen"); conn.setDeviceToken("synthetic");
        CloudConnectionRepository connections = mock(CloudConnectionRepository.class);
        when(connections.findById(1L)).thenReturn(Optional.of(conn));
        ProjectRemote remote = new ProjectRemote();
        remote.setProjectId(7L); remote.setConnectionId(1L); remote.setRemoteProjectId("5");
        when(remotes.findByProjectId(7L)).thenReturn(Optional.of(remote));
        when(sessions.repoLock(7L)).thenReturn(new ReentrantLock());
        when(repo.mainBranch()).thenReturn("refs/heads/master");
        cloud = new CloudSyncService(repo, sessions, mock(ProjectTreeManifestService.class), mock(ProjectFileRepository.class),
                connections, remotes, mock(ProjectRepository.class)) {
            @Override protected String httpDelete(String url, String token) { deletes.add(url); return deleteAnswer; }
        };
        ProjectMemberService pms = mock(ProjectMemberService.class);
        when(pms.hasReadPermission(7L, 42L)).thenReturn(true);
        when(pms.hasWritePermission(7L, 42L)).thenReturn(true);
        when(pms.isClient(7L, 42L)).thenReturn(false);
        controller = new CloudController(cloud, null, pms, null, null);
    }

    private ResponseEntity<Map<String, Object>> removeWith(String caseLibraryAnswer) {
        deleteAnswer = caseLibraryAnswer;
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(42L);
            return controller.removeMember(7L, 31L, "s");
        }
    }

    @Test void anOlderCaseLibraryAnswerIsUnchanged() {
        ResponseEntity<Map<String, Object>> answer = removeWith("{\"code\":0,\"message\":\"移除成功\"}");

        assertEquals(List.of("https://test.invalid/api/projects/5/members/31"), deletes);
        assertEquals(0, answer.getBody().get("code"));
        assertEquals(Map.of(), answer.getBody().get("data"));
    }

    @Test void theSharedCodeNoticeReachesTheDialog() {
        ResponseEntity<Map<String, Object>> answer = removeWith(
                "{\"code\":0,\"message\":\"移除成功\",\"data\":{\"sharedCodeRevoked\":true}}");

        assertEquals(0, answer.getBody().get("code"));
        assertEquals(Map.of("sharedCodeRevoked", true), answer.getBody().get("data"));
    }

    @Test void aRefusalStillReachesTheLawyer() {
        assertThrows(VersionException.class, () -> removeWith("{\"code\":1,\"message\":\"成员不存在\",\"data\":{\"sharedCodeRevoked\":false}}"));
    }
}
