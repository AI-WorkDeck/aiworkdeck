// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The desktop app and a project on the case library whose owner closed their account (dev-board#2715). */
class CloudOwnerlessTest {
    private static final String GONE = "{\"code\":0,\"data\":[{\"username\":\"\",\"displayName\":\"已注销用户\",\"role\":\"ADMIN\",\"owner\":true,\"deleted\":true},"
            + "{\"username\":\"lu\",\"displayName\":\"陆知微\",\"role\":\"PARTICIPANT\",\"owner\":false}]}";
    private static final String MINE = "{\"code\":0,\"data\":[{\"username\":\"lu\",\"displayName\":\"陆知微\",\"role\":\"ADMIN\",\"owner\":true}]}";

    ProjectRepoService repo;
    ProjectRemote remote;
    CloudSyncService cloud;
    String members = GONE;
    String details = details("OWNERLESS", true);
    int detailReads;
    final List<String> posts = new ArrayList<>();
    int claimStatus = 200;
    String claimAnswer = "{\"code\":0,\"data\":{\"ownerState\":\"ACTIVE\",\"ownerRevision\":4}}";

    @BeforeEach void setup() {
        repo = mock(ProjectRepoService.class);
        WorkSessionService sessions = mock(WorkSessionService.class);
        CloudConnection conn = new CloudConnection();
        conn.setId(1L); conn.setUserId(42L); conn.setServerUrl("https://test.invalid");
        conn.setUsername("lu"); conn.setDeviceToken("synthetic");
        CloudConnectionRepository connections = mock(CloudConnectionRepository.class);
        when(connections.findById(1L)).thenReturn(Optional.of(conn));
        remote = new ProjectRemote();
        remote.setProjectId(7L); remote.setConnectionId(1L); remote.setRemoteProjectId("5");
        ProjectRemoteRepository remotes = mock(ProjectRemoteRepository.class);
        when(remotes.findByProjectId(7L)).thenReturn(Optional.of(remote));
        when(sessions.repoLock(7L)).thenReturn(new ReentrantLock());
        when(repo.mainBranch()).thenReturn("refs/heads/master");
        cloud = new CloudSyncService(repo, sessions, mock(ProjectTreeManifestService.class), mock(ProjectFileRepository.class),
                connections, remotes, mock(ProjectRepository.class)) {
            @Override protected String httpGet(String url, String token) {
                if (url.endsWith("/api/projects/5/members")) return members;
                assertEquals("https://test.invalid/api/projects/5", url);
                detailReads++;
                return details;
            }
            @Override protected RawResponse httpRaw(String method, String url, byte[] body, String type, String token) {
                posts.add(method + " " + url + " " + new String(body, StandardCharsets.UTF_8));
                return new RawResponse(claimStatus, "application/json", null, claimAnswer.getBytes(StandardCharsets.UTF_8));
            }
        };
        cloud.backgroundRetryDelaysMs = new long[0];
    }

    @Test void theCheckSaysThereIsNoOwnerAndWhoMayTakeOver() {
        Map<String, Object> st = cloud.checkCloud(7L);
        assertEquals("OWNERLESS", st.get("ownerState"));
        assertEquals(3L, st.get("ownerRevision"));
        assertEquals(true, st.get("canClaim"));
        assertEquals(false, st.get("firmMatter"));
        assertEquals("OWNERLESS", cloud.cloudStatus(7L, 42L).get("ownerState"), "the local snapshot keeps what was last seen");
    }

    @Test void aFirmsMatterIsRecognisable() {
        details = details("OWNERLESS", false).replace("}", ",\"firmMatter\":true}");
        assertEquals(true, cloud.checkCloud(7L).get("firmMatter"));
    }

    @Test void aProjectWithAnOwnerCostsNoExtraRequest() {
        members = MINE;
        Map<String, Object> st = cloud.checkCloud(7L);
        assertFalse(st.containsKey("ownerState"));
        assertFalse(st.containsKey("canClaim"));
        assertEquals(0, detailReads);
    }

    @Test void anOlderLibraryOffersNoTakeover() {
        details = "{\"id\":5}";
        assertFalse(cloud.checkCloud(7L).containsKey("canClaim"));
    }

    @Test void aRefusedSubmissionStaysWaitingOnThisComputer() {
        refusePush();
        VersionException e = assertThrows(VersionException.class, () -> cloud.uploadToCloud(7L, false));
        assertEquals(VersionException.PROJECT_OWNERLESS, e.getKind());
        assertTrue(e.isUserFacing());
        assertTrue(e.getMessage().contains("改动已保存在此电脑，尚未同步"), e.getMessage());
        assertTrue(e.getMessage().contains("接手后就能继续编辑"), e.getMessage());
        assertEquals(true, remote.getPendingUpload(), "sent once there is an owner again");
    }

    @Test void someoneWhoMayNotTakeOverIsNotToldTheyCan() {
        details = details("OWNERLESS", false);
        refusePush();
        VersionException e = assertThrows(VersionException.class, () -> cloud.uploadToCloud(7L, false));
        assertFalse(e.getMessage().contains("接手"), e.getMessage());
    }

    @Test void inTheBackgroundTheChangesQuietlyWait() {
        refusePush();
        assertEquals(CloudSyncService.UploadStatus.OFFLINE_PENDING, cloud.uploadToCloud(7L, true).status());
        assertEquals(true, remote.getPendingUpload());
    }

    @Test void aLargeFileRefusedBeforeThePushIsTheSameCase() {
        when(repo.pushMainlineToOrigin(eq(7L), any(), any())).thenThrow(new VersionException("版本对象上传失败",
                new java.io.UncheckedIOException(new java.io.IOException("Object endpoint status 403"))));
        assertEquals(VersionException.PROJECT_OWNERLESS,
                assertThrows(VersionException.class, () -> cloud.uploadToCloud(7L, false)).getKind());
    }

    @Test void aReadOnlyMemberOfAnOwnedProjectIsStillToldSo() {
        members = MINE.replace("ADMIN", "READ_ONLY").replace("true", "false");
        refusePush();
        VersionException e = assertThrows(VersionException.class, () -> cloud.uploadToCloud(7L, false));
        assertTrue(e.getMessage().contains("只读成员"), e.getMessage());
        assertNotEquals(true, remote.getPendingUpload());
    }

    @Test void takingOverGoesToTheLibraryAndAdoptsTheNewOwnersPermission() {
        cloud.checkCloud(7L);
        members = MINE;
        Map<String, Object> st = cloud.proxyClaimOwnership(7L, 3L, true, 42L);
        assertEquals(1, posts.size());
        assertTrue(posts.get(0).startsWith("POST https://test.invalid/api/projects/5/claim-ownership {"), posts.get(0));
        assertTrue(posts.get(0).contains("\"expectedOwnerRevision\":3") && posts.get(0).contains("\"confirmed\":true"), posts.get(0));
        verify(repo).bindCloudEpoch(7L, "https://test.invalid/git/5.git", "lu", "synthetic");
        assertEquals("OWNER", st.get("myRole"));
        assertFalse(st.containsKey("canClaim"));
    }

    @Test void aTakeoverIsDoneEvenIfTheNewPermissionCannotBeReadYet() {
        doThrow(new VersionException("offline")).when(repo).bindCloudEpoch(anyLong(), any(), any(), any());
        members = MINE;
        assertEquals("OWNER", cloud.proxyClaimOwnership(7L, 3L, true, 42L).get("myRole"));
    }

    @Test void aRefusedTakeoverKeepsTheLibrarysReason() {
        claimStatus = 409;
        claimAnswer = "{\"code\":1,\"message\":\"已由他人接手\",\"errorKind\":\"owner_changed\"}";
        VersionException e = assertThrows(VersionException.class, () -> cloud.proxyClaimOwnership(7L, 3L, true, 42L));
        assertEquals("owner_changed", e.getKind());
        assertEquals("已由他人接手", e.getMessage());
        verify(repo, never()).bindCloudEpoch(anyLong(), any(), any(), any());
    }

    // ---------- the owner asks this person to take over ----------

    private static final String ASKED = MINE.replace("true}]}", "false}],\"handoverInvitation\":{\"id\":9,\"from\":\"林岚\",\"ownerRevision\":3,\"bytes\":1234}}");

    @Test void anInvitationArrivesWithTheMemberList() {
        members = ASKED;
        Map<?, ?> asked = (Map<?, ?>) cloud.checkCloud(7L).get("handoverInvitation");
        assertEquals("林岚", asked.get("from"));
        assertEquals(asked, cloud.cloudStatus(7L, 42L).get("handoverInvitation"), "the local snapshot keeps what was last seen");
        assertEquals("ACTIVE", cloud.checkCloud(7L).get("ownerState"), "the page shows it only for a project with an owner");
        assertEquals(0, detailReads, "no request more than before");
    }

    @Test void agreeingGoesToTheLibraryAndAdoptsTheNewOwnersPermission() {
        members = ASKED;
        cloud.checkCloud(7L);
        members = MINE;
        Map<String, Object> st = answer("accept");
        assertTrue(posts.get(0).startsWith("POST https://test.invalid/api/projects/5/handover-invitations/9/accept {"), posts.get(0));
        assertTrue(posts.get(0).contains("\"expectedOwnerRevision\":3") && posts.get(0).contains("\"confirmed\":true"), posts.get(0));
        verify(repo).bindCloudEpoch(7L, "https://test.invalid/git/5.git", "lu", "synthetic");
        assertEquals("OWNER", st.get("myRole"));
        assertFalse(st.containsKey("handoverInvitation"));
    }

    @Test void decliningChangesNoPermissionHere() {
        members = MINE.replace("true}]}", "false}]}");
        assertEquals("ADMIN", answer("decline").get("myRole"));
        assertTrue(posts.get(0).startsWith("POST https://test.invalid/api/projects/5/handover-invitations/9/decline {"), posts.get(0));
        verify(repo, never()).bindCloudEpoch(anyLong(), any(), any(), any());
    }

    private Map<String, Object> answer(String what) {
        return cloud.proxyHandoverAnswer(7L, 9L, "accept".equals(what), 3L, true, 42L);
    }

    private void refusePush() {
        when(repo.pushMainlineToOrigin(eq(7L), any(), any())).thenThrow(new VersionException("push failed",
                new RuntimeException("https://test.invalid/git/5.git: git-receive-pack not permitted")));
    }

    private static String details(String state, boolean canClaim) {
        return "{\"id\":5,\"ownerState\":\"" + state + "\",\"ownerRevision\":3,\"canClaim\":" + canClaim + "}";
    }
}
