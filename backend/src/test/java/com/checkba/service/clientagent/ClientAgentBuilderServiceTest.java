// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultService;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Desktop builder (dev-board#1896): folders from the real vault, the snapshot that gets published, the test chat. */
class ClientAgentBuilderServiceTest {
    @TempDir Path tmp;
    final Map<String, String> store = new HashMap<>();
    VaultService vault;
    CloudSyncService cloud;
    ClientAgentRunner runner;
    ProjectMemberService permissions;
    ClientAgentBuilderService builder;
    String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        ObjectProvider<AccountService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mock(AccountService.class));
        vault = new VaultService(settings, provider, mock(VaultEventService.class));
        Path root = Path.of(vault.info(false).path());
        Files.createDirectories(root.resolve("客户须知/劳动"));
        Files.createDirectories(root.resolve("内部/草稿"));
        Files.writeString(root.resolve("客户须知/试用期.md"), "# 试用期\n最长六个月");
        Files.writeString(root.resolve("客户须知/劳动/加班.md"), "# 加班\n150%");
        Files.writeString(root.resolve("客户须知/附件.pdf"), "not a note");
        Files.writeString(root.resolve("内部/草稿/策略.md"), "内部策略，不给客户看");
        cloud = mock(CloudSyncService.class);
        runner = mock(ClientAgentRunner.class);
        permissions = mock(ProjectMemberService.class);
        builder = new ClientAgentBuilderService(vault, com.checkba.service.vault.VaultAiMarksTest.nothing(), settings, permissions, cloud, runner);
    }

    @AfterEach
    void tearDown() {
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    @Test
    @SuppressWarnings("unchecked")
    void foldersCountTheirNotesIncludingSubfolders() throws Exception {
        List<Map<String, Object>> folders = (List<Map<String, Object>>) builder.folders().get("folders");
        Map<String, Object> byPath = new HashMap<>();
        for (Map<String, Object> f : folders) byPath.put((String) f.get("path"), f.get("notes"));
        assertEquals(2, byPath.get("客户须知"));
        assertEquals(1, byPath.get("客户须知/劳动"));
        assertEquals(1, byPath.get("内部"));
    }

    @Test
    void onlyNotesInTheSelectedFoldersArePublished() throws Exception {
        ClientAgentDefinition def = ClientAgentDefinition.from(Map.of("folders", List.of("客户须知")));
        var snap = builder.snapshot(def);
        assertEquals(List.of("客户须知/劳动/加班.md", "客户须知/试用期.md"), snap.docs().stream().map(ClientAgentKnowledge.Doc::path).sorted().toList());
        assertTrue(builder.snapshot(ClientAgentDefinition.from(Map.of())).docs().isEmpty());
        // A folder whose name only starts the same is not included.
        assertTrue(builder.snapshot(ClientAgentDefinition.from(Map.of("folders", List.of("客户")))).docs().isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishSendsTheDefinitionAndTheSnapshotToTheCaseServer() throws Exception {
        when(cloud.proxyClientAgent(eq(5L), eq("PUT"), eq(""), any())).thenReturn(new CloudSyncService.RawResponse(200, "application/json", null, "{\"code\":0}".getBytes()));
        builder.publish(5L, Map.of("name", "合成问答助手", "folders", List.of("客户须知")));
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(cloud).proxyClientAgent(eq(5L), eq("PUT"), eq(""), body.capture());
        Map<String, Object> sent = new ObjectMapper().readValue(body.getValue(), Map.class);
        assertEquals("合成问答助手", ((Map<String, Object>) sent.get("definition")).get("name"));
        List<Map<String, Object>> docs = (List<Map<String, Object>>) sent.get("docs");
        assertEquals(2, docs.size());
        assertTrue(docs.stream().noneMatch(d -> String.valueOf(d.get("content")).contains("内部策略")));
        assertEquals("合成问答助手", builder.draft(5L).get("name"), "publishing keeps the draft");

        assertThrows(IllegalArgumentException.class, () -> builder.publish(5L, Map.of("folders", List.of())));
        assertThrows(IllegalArgumentException.class, () -> builder.publish(5L, Map.of("folders", List.of("空的"))));
    }

    @Test
    void theTestChatRunsOnTheLawyersOwnAccount() throws Exception {
        when(runner.answer(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new ClientAgentPolicy.Result(ClientAgentPolicy.Outcome.ANSWERED, "最长六个月。", null, "", List.of("客户须知/试用期.md")));
        Map<String, Object> r = builder.test(9L, Map.of("definition", Map.of("folders", List.of("客户须知")), "question", "试用期多久",
                "history", List.of(Map.of("question", "你好", "answer", "你好！"))));
        assertEquals("ANSWERED", r.get("outcome"));
        assertEquals(List.of("试用期"), r.get("sources"));
        assertEquals(2, r.get("docCount"));
        verify(runner).answer(eq(9L), any(), argThat(k -> k.chunkCount() == 2), any(), argThat(h -> h.size() == 1), eq("试用期多久"), any());

        when(runner.answer(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.URGENT, "传票"));
        Map<String, Object> e = builder.test(9L, Map.of("definition", Map.of("lawyerName", "陆律师"), "question", "收到传票"));
        assertEquals("ESCALATED", e.get("outcome"));
        assertTrue(String.valueOf(e.get("answer")).contains("陆律师"));
    }

    @Test
    void clientsAndReadOnlyMembersCannotBuild() {
        when(permissions.isClient(1L, 2L)).thenReturn(true);
        assertThrows(ClientAgentService.Forbidden.class, () -> builder.requireLawyer(1L, 2L));
        when(permissions.hasWritePermission(1L, 3L)).thenReturn(false);
        assertThrows(ClientAgentService.Forbidden.class, () -> builder.requireLawyer(1L, 3L));
        when(permissions.hasWritePermission(1L, 4L)).thenReturn(true);
        assertDoesNotThrow(() -> builder.requireLawyer(1L, 4L));
    }
}
