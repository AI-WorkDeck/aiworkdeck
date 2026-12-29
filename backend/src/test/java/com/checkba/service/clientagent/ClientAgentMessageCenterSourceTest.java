// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.*;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountService;
import com.checkba.version.CloudSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Client-agent escalations show up as pending to-dos in the lawyer's desktop message center (dev-board#1896). */
class ClientAgentMessageCenterSourceTest {
    ProjectRepository projects = mock(ProjectRepository.class);
    ProjectRemoteRepository remotes = mock(ProjectRemoteRepository.class);
    CloudConnectionRepository connections = mock(CloudConnectionRepository.class);
    ProjectMemberService permissions = mock(ProjectMemberService.class);
    AccountService account = mock(AccountService.class);
    CloudSyncService cloud = mock(CloudSyncService.class);
    ClientAgentMessageCenterSource source;
    CloudConnection conn = new CloudConnection();

    @BeforeEach
    void setUp() {
        source = new ClientAgentMessageCenterSource(projects, remotes, connections, permissions, account, cloud);
        conn.setId(3L); conn.setUserId(1L); conn.setServerUrl("https://case.example"); conn.setUsername("u"); conn.setDeviceToken("t");
        when(connections.findById(3L)).thenReturn(Optional.of(conn));
        when(remotes.findAll()).thenReturn(List.of(remote(10L, "77"), remote(11L, "78")));
        when(remotes.findByProjectId(10L)).thenReturn(Optional.of(remote(10L, "77")));
        Project p = new Project(); p.setName("合成案卷");
        when(projects.findById(10L)).thenReturn(Optional.of(p));
        when(permissions.hasWritePermission(anyLong(), eq(1L))).thenReturn(true);
        when(cloud.clientAgentNoticesMine(conn)).thenReturn(json(404, "")); // a case library from before the reminders
    }

    ProjectRemote remote(Long local, String remoteId) {
        ProjectRemote r = new ProjectRemote(); r.setProjectId(local); r.setConnectionId(3L); r.setRemoteProjectId(remoteId); return r;
    }

    CloudSyncService.RawResponse json(int status, String body) {
        return new CloudSyncService.RawResponse(status, "application/json", null, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void openEscalationsBecomePendingItemsOnTheLocalCase() {
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(200, "{\"code\":0,\"data\":[{\"id\":5,\"projectId\":77,\"clientName\":\"合成客户\","
                + "\"question\":\"能不能起诉？\",\"status\":\"OPEN\",\"createdAt\":\"2026-12-06T01:00:00Z\",\"readAt\":null},"
                + "{\"id\":6,\"projectId\":999,\"question\":\"别的案卷\",\"createdAt\":\"2026-12-06T01:00:00Z\"}]}"));
        var snap = source.list(1L, 50);
        assertEquals(1, snap.items().size(), "only cases bound on this desktop");
        var item = snap.items().get(0);
        assertEquals("10:5", item.id());
        assertEquals("pending", item.actionState());
        assertEquals(10L, item.projectId());
        assertTrue(item.title().contains("合成客户") && item.title().contains("能不能起诉？"));
        assertEquals(Map.of("kind", "client-agent", "projectId", 10L), item.target());
        assertEquals(1, snap.unread());
        verify(cloud, times(1)).clientAgentEscalationsMine(conn);
    }

    @Test
    void theMessageCenterAcceptsTheTarget() {
        var center = new com.checkba.service.messagecenter.MessageCenterService(null, null, null, null, null, null, null,
                new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals(Map.of("kind", "client-agent", "projectId", 10L), center.targetMap(Map.of("kind", "client-agent", "projectId", 10L)));
    }

    @Test
    void aCaseLibraryWithoutTheFeatureIsQuietAndAnOutageIsReported() {
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(404, ""));
        assertEquals(List.of(), source.list(1L, 50).unavailableSources());
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(502, ""));
        assertEquals(List.of("client-agent:3"), source.list(1L, 50).unavailableSources());
    }

    /** dev-board#3010: reminders are something to know, not a client waiting. */
    @Test
    void moneyRemindersAreShownButAreNotPendingAndAnUnknownKindIsSkipped() {
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(200, "{\"code\":0,\"data\":[]}"));
        when(cloud.clientAgentNoticesMine(conn)).thenReturn(json(200, "{\"code\":0,\"data\":["
                + notice("spend-5", "LIMIT_NEAR", 77, ",\"clientName\":\"合成客户\",\"usedCents\":2450") + ","
                + notice("spend-6", "LIMIT_REACHED", 77, ",\"clientName\":\"另一客户\",\"usedCents\":3000") + ","
                + notice("spend-7", "LIMIT_SHORT", 77, ",\"clientName\":\"第三客户\",\"usedCents\":2900,\"questionCents\":150") + ","
                + notice("balance", "NO_CREDITS", 77, "") + "," + notice("default", "DEFAULT_LIMIT", 78, "") + ","
                + notice("later", "SOMETHING_NEW", 77, "") + "," + notice("balance", "NO_CREDITS", 999, "") + "]}"));
        var snap = source.list(1L, 50);
        assertEquals(List.of(), snap.unavailableSources());
        assertEquals(0, snap.pending());
        assertEquals(5, snap.unread());
        assertEquals(Set.of("10:spend-5", "10:spend-6", "10:spend-7", "10:balance", "11:default"), new HashSet<>(snap.items().stream().map(i -> i.id()).toList()));
        assertTrue(snap.items().stream().allMatch(i -> "none".equals(i.actionState())));
        var near = snap.items().stream().filter(i -> i.id().equals("10:spend-5")).findFirst().orElseThrow();
        assertTrue(near.title().contains("合成客户") && near.title().contains("八成"), near.title());
        assertTrue(near.toString().contains("约 24.5 元") && near.toString().contains("约 30 元"), near.toString());
        var full = snap.items().stream().filter(i -> i.id().equals("10:spend-6")).findFirst().orElseThrow();
        var little = snap.items().stream().filter(i -> i.id().equals("10:spend-7")).findFirst().orElseThrow();
        assertTrue(full.toString().contains("下个月 1 日"), full.toString());
        assertFalse(little.toString().contains("下个月 1 日"), "a shorter question may still be answered: " + little);
        assertTrue(little.title().contains("第三客户") && !little.title().equals(full.title().replace("另一客户", "第三客户")), little.title());
        var upgraded = snap.items().stream().filter(i -> i.id().equals("11:default")).findFirst().orElseThrow();
        assertTrue(upgraded.title().contains("30 元") && upgraded.toString().contains("改"), upgraded.toString());
    }

    String notice(String key, String kind, long project, String more) {
        return "{\"key\":\"" + key + "\",\"kind\":\"" + kind + "\",\"projectId\":" + project
                + ",\"currency\":\"CNY\",\"monthlyCents\":3000,\"at\":\"2026-12-28T01:00:00Z\",\"readAt\":null" + more + "}";
    }

    @Test
    void remindersThatCannotBeReadDoNotHideAWaitingClient() {
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(200, "{\"code\":0,\"data\":[{\"id\":5,\"projectId\":77,\"question\":\"q\",\"createdAt\":\"2026-12-06T01:00:00Z\"}]}"));
        when(cloud.clientAgentNoticesMine(conn)).thenReturn(json(502, ""));
        var snap = source.list(1L, 50);
        assertEquals(1, snap.pending());
        assertEquals(List.of("client-agent:3"), snap.unavailableSources());
    }

    @Test
    void anotherUsersConnectionOrAClientViewIsSkipped() {
        conn.setUserId(2L);
        assertTrue(source.list(1L, 50).items().isEmpty());
        verify(cloud, never()).clientAgentEscalationsMine(any());
        conn.setUserId(1L);
        when(permissions.isClient(anyLong(), eq(1L))).thenReturn(true);
        assertTrue(source.list(1L, 50).items().isEmpty());
    }

    @Test
    void readingGoesToTheCaseServerAndOpeningTargetsTheCase() {
        source.markRead(1L, "10:5");
        verify(cloud).proxyClientAgent(eq(10L), eq("POST"), eq("/escalations/5/read"), any());
        source.markRead(1L, "10:spend-5");
        verify(cloud).proxyClientAgent(eq(10L), eq("POST"), eq("/notices/spend-5/read"), any());
        assertThrows(IllegalArgumentException.class, () -> source.markRead(1L, "10:spend-5/../../limit"));
        assertEquals(Map.of("kind", "client-agent", "projectId", 10L), source.target(1L, "10:5"));
        assertThrows(IllegalArgumentException.class, () -> source.target(1L, "10:5/../x"));
        assertThrows(IllegalArgumentException.class, () -> source.target(1L, "12:5"));
    }
}
