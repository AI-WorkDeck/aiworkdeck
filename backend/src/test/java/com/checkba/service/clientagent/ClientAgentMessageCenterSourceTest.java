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
    ClientAgentBuilderService builder = mock(ClientAgentBuilderService.class);
    ClientAgentMessageCenterSource source;
    CloudConnection conn = new CloudConnection();

    @BeforeEach
    void setUp() {
        source = new ClientAgentMessageCenterSource(projects, remotes, connections, permissions, account, cloud, builder);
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

    static final String PUBLISHED = "2026-12-20T04:00:00.123456Z";

    /** The notes of case 10 moved on, and the case library answers {@code agent} for its assistant. */
    void outdated(int updates, int blocked, String readAt, String agent) throws Exception { outdated(new ClientAgentPublishedCopy.Changes(updates, blocked, 0), readAt, agent); }

    void outdated(ClientAgentPublishedCopy.Changes changes, String readAt, String agent) throws Exception {
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(json(200, "{\"code\":0,\"data\":[]}"));
        when(builder.changesSinceMyVersion(10L)).thenReturn(changes);
        when(builder.isMyVersion(10L, 7, 4)).thenReturn(true);
        when(builder.remind(10L, changes)).thenReturn(changes.found() ? new ClientAgentBuilderService.Reminder("2026-12-28T01:00:00Z", changes.updates(), changes.blocked(), readAt) : null);
        when(cloud.proxyClientAgent(eq(10L), eq("GET"), eq(""), any())).thenReturn(json(200, "{\"code\":0,\"data\":" + agent + "}"));
    }

    static String agent(String status, String publishedAt) { return agent(status, 7, 4, publishedAt); }

    static String agent(String status, long agentId, long version, String publishedAt) {
        return "{\"exists\":true,\"status\":\"" + status + "\",\"agentId\":" + agentId + ",\"version\":" + version + ",\"publishedAt\":\"" + publishedAt + "\"}";
    }

    @Test
    void notesThatMovedOnRemindTheLawyerOnceWithTheDateClientsSee() throws Exception {
        outdated(3, 0, null, agent("ACTIVE", PUBLISHED));
        var snap = source.list(1L, 50);
        assertEquals(List.of("10:knowledge"), snap.items().stream().map(i -> i.id()).toList());
        assertEquals(0, snap.pending());
        assertEquals(1, snap.unread());
        var item = snap.items().get(0);
        String day = java.time.Instant.parse(PUBLISHED).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
        assertTrue(item.title().contains("3 处更新") && item.toString().contains("仍是 " + day + " 的版本"), item.toString());
        assertEquals(Map.of("kind", "client-agent", "projectId", 10L), item.target());

        source.markRead(1L, "10:knowledge");
        verify(builder).reminderRead(10L);
        verify(cloud, never()).proxyClientAgent(anyLong(), eq("POST"), any(), any());
        outdated(3, 0, "2026-12-28T02:00:00Z", agent("ACTIVE", PUBLISHED));
        assertEquals(0, source.list(1L, 50).unread(), "read stays read");

        outdated(3, 1, null, agent("ACTIVE", PUBLISHED));
        var blocked = source.list(1L, 50).items().get(0);
        assertTrue(blocked.title().contains("不给云端 AI 看") && blocked.toString().contains("仍可能看到") && blocked.toString().contains("暂停"), blocked.toString());
    }

    @Test
    void noReminderWhenNothingChangedOrNoClientSeesThatVersion() throws Exception {
        outdated(1, 0, null, agent("PAUSED", PUBLISHED));
        assertEquals(List.of(), source.list(1L, 50).items());
        outdated(1, 0, null, "{\"exists\":false}");
        assertEquals(List.of(), source.list(1L, 50).items());
        outdated(1, 0, null, agent("ACTIVE", 7, 5, PUBLISHED));
        assertEquals(List.of(), source.list(1L, 50).items(), "someone else published since");
        outdated(1, 0, null, agent("ACTIVE", 8, 4, PUBLISHED));
        assertEquals(List.of(), source.list(1L, 50).items(), "deleted and published anew elsewhere");
        outdated(1, 0, null, agent("ACTIVE", PUBLISHED).replace("\"agentId\":7,", ""));
        assertEquals(List.of(), source.list(1L, 50).items(), "an older case library does not tell which assistant it is");
        verify(builder, never()).remind(any(), any());

        outdated(0, 0, null, agent("ACTIVE", PUBLISHED));
        clearInvocations(cloud);
        assertEquals(List.of(), source.list(1L, 50).items());
        verify(builder).reminderOver(10L);
        verify(cloud, never()).proxyClientAgent(anyLong(), any(), any(), any());
    }

    @Test
    void anAnswerWithoutAReadablePublishingTimeNeverCountsAsReminded() throws Exception {
        for (String time : List.of("", "yesterday")) {
            outdated(3, 0, null, agent("ACTIVE", time));
            clearInvocations(builder);
            var snap = source.list(1L, 50);
            assertEquals(List.of(), snap.items());
            assertEquals(List.of("client-agent:3"), snap.unavailableSources());
            verify(builder, never()).remind(any(), any());
        }
    }

    @Test
    void notesThatCannotBeReadAreSaidAndNeverClearAReminder() throws Exception {
        outdated(new ClientAgentPublishedCopy.Changes(2, 0, 1), "2026-12-28T02:00:00Z", agent("ACTIVE", PUBLISHED));
        var snap = source.list(1L, 50);
        assertEquals(0, snap.unread());
        var both = snap.items().get(0);
        assertTrue(both.title().contains("2 处更新") && both.toString().contains("1 篇笔记这次读不出"), both.toString());

        outdated(new ClientAgentPublishedCopy.Changes(0, 0, 3), null, agent("ACTIVE", PUBLISHED));
        snap = source.list(1L, 50);
        assertEquals(0, snap.unread(), "listed, but nothing certain to read");
        var only = snap.items().get(0);
        assertTrue(only.title().contains("3 篇笔记这次读不出"), only.toString());
        assertFalse(only.toString().contains("处更新"), only.toString());
        verify(builder, never()).reminderOver(any());
    }

    @Test
    void aFailedComparisonMarksTheSourceUnavailableAndKeepsTheOtherCases() throws Exception {
        outdated(2, 0, null, agent("ACTIVE", PUBLISHED));
        when(builder.changesSinceMyVersion(11L)).thenThrow(new java.io.IOException("vault gone"));
        var snap = source.list(1L, 50);
        assertEquals(List.of("10:knowledge"), snap.items().stream().map(i -> i.id()).toList());
        assertEquals(List.of("client-agent:3"), snap.unavailableSources());
        verify(builder, never()).reminderOver(any());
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
