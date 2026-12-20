// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.messagecenter.MessageCenterService;
import com.checkba.service.plugin.PluginProjectGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TabularNotificationServiceTest {
    @Test
    @SuppressWarnings("unchecked")
    void mentionsUseOneMembershipSnapshotAndBoundedRecipientBatches() {
        var center = mock(MessageCenterService.class);
        var permissions = mock(ProjectMemberService.class);
        var members = mock(ProjectMemberRepository.class);
        var projects = mock(ProjectRepository.class);
        var users = mock(UserRepository.class);
        Project project = new Project(); project.setId(10L); project.setUserId(1L);
        when(projects.findById(10L)).thenReturn(Optional.of(project));
        List<ProjectMember> memberships = new ArrayList<>();
        Map<Long, User> people = new LinkedHashMap<>();
        StringBuilder body = new StringBuilder("@U1 ");
        for (long id = 1; id <= 210; id++) {
            User user = new User(); user.setId(id); user.setDisplayName("U" + id); user.setRole(id == 209 ? "CLIENT" : "USER");
            people.put(id, user);
            if (id > 1 && id < 210) {
                ProjectMember member = new ProjectMember(); member.setUserId(id); member.setProjectId(10L);
                member.setRole(id == 208 ? "CLIENT_NAMED" : "PARTICIPANT"); memberships.add(member);
            }
            if (id != 207) body.append(" @U").append(id);
        }
        when(members.findByProjectId(10L)).thenReturn(memberships);
        when(users.findAllById(any())).thenAnswer(call -> {
            List<User> found = new ArrayList<>();
            for (Long id : (Iterable<Long>) call.getArgument(0)) found.add(people.get(id));
            return found;
        });
        List<List<Long>> batches = new ArrayList<>(); List<String> kinds = new ArrayList<>();
        when(center.publishAuthorizedBusiness(anyString(), anyString(), anyLong(), anyList(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
            batches.add(List.copyOf(call.<List<Long>>getArgument(3))); kinds.add(call.getArgument(6)); return List.of();
        });
        var service = new TabularNotificationService(center, mock(MessageCenterNoticeRepository.class), permissions,
                members, projects, users, mock(PluginProjectGate.class), new ObjectMapper());
        TabularCellComment comment = new TabularCellComment(); comment.setId("comment"); comment.setPluginId("tabular-review");
        comment.setProjectId(10L); comment.setTableRef("table"); comment.setFileId(11L); comment.setColumnId("law");
        comment.setAuthorUserId(1L); comment.setBody(body.toString());
        service.commented(comment, 207L);
        assertEquals(List.of("COMMENT_MENTION", "COMMENT_MENTION", "COMMENT_MENTION", "COMMENT_REPLY"), kinds);
        assertEquals(List.of(100, 100, 5, 1), batches.stream().map(List::size).toList());
        Set<Long> recipients = new HashSet<>(); batches.forEach(recipients::addAll);
        assertEquals(206, recipients.size());
        assertTrue(Collections.disjoint(recipients, List.of(1L, 208L, 209L, 210L)));
        verify(projects).findById(10L); verify(members).findByProjectId(10L); verify(users).findAllById(any());
        verifyNoMoreInteractions(projects, members, users); verifyNoInteractions(permissions);
    }

    @Test
    void localCenterCachesProjectAccessAndOnlyParsesVisibleRowsWhileIsolatingBadRows() {
        var notices = mock(MessageCenterNoticeRepository.class);
        var center = mock(MessageCenterService.class);
        var permissions = mock(ProjectMemberService.class);
        List<MessageCenterNotice> rows = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            var row = new MessageCenterNotice(); row.setId("n" + i); row.setRecipientId(1L);
            row.setProjectId(i < 500 ? 10L : 20L); row.setCreatedAt(java.time.Instant.now());
            row.setTargetJson("{\"kind\":\"plugin\",\"pluginId\":\"tabular-review\",\"projectId\":10,\"tableId\":\"table\"}");
            rows.add(row);
        }
        rows.get(0).setTargetJson("broken JSON");
        rows.get(1).setTargetJson("{\"kind\":\"plugin\",\"pluginId\":\"tabular-review\",\"projectId\":999}");
        when(notices.findByRecipientIdAndSourceIdOrderByCreatedAtDesc(eq(1L), eq("plugin-tabular-review"), any())).thenReturn(rows);
        when(permissions.hasReadPermission(anyLong(), eq(1L))).thenReturn(true);
        when(permissions.isClient(20L, 1L)).thenReturn(true);
        when(center.targetMap(any())).thenAnswer(call -> call.getArgument(0));
        var source = new TabularMessageCenterSource(notices, center, permissions, new ObjectMapper());
        var snapshot = source.list(1L, 10);
        assertEquals(8, snapshot.items().size()); assertEquals("n2", snapshot.items().get(0).id());
        assertEquals(498, snapshot.unread()); assertTrue(snapshot.hasMore());
        verify(permissions).hasReadPermission(10L, 1L); verify(permissions).isClient(10L, 1L);
        verify(permissions).hasReadPermission(20L, 1L); verify(permissions).isClient(20L, 1L);
        verifyNoMoreInteractions(permissions);
        verify(center, times(9)).targetMap(any()); verifyNoMoreInteractions(center);
        verify(notices, never()).findById(anyString());
    }
}
