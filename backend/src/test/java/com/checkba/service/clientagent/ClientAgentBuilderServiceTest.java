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
    SystemSettingService settings;
    VaultService vault;
    Path root;
    ObjectProvider<AccountService> accounts;
    com.checkba.service.vault.VaultAiMarks marks = com.checkba.service.vault.VaultAiMarksTest.nothing();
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
        doAnswer(i -> store.remove(i.<String>getArgument(0))).when(settings).remove(anyString());
        this.settings = settings;
        ObjectProvider<AccountService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mock(AccountService.class));
        accounts = provider;
        vault = new VaultService(settings, provider, mock(VaultEventService.class));
        root = Path.of(vault.info(false).path());
        Files.createDirectories(root.resolve("客户须知/劳动"));
        Files.createDirectories(root.resolve("内部/草稿"));
        Files.writeString(root.resolve("客户须知/试用期.md"), "# 试用期\n最长六个月");
        Files.writeString(root.resolve("客户须知/劳动/加班.md"), "# 加班\n150%");
        Files.writeString(root.resolve("客户须知/附件.pdf"), "not a note");
        Files.writeString(root.resolve("内部/草稿/策略.md"), "内部策略，不给客户看");
        cloud = mock(CloudSyncService.class);
        runner = mock(ClientAgentRunner.class);
        permissions = mock(ProjectMemberService.class);
        builder = new ClientAgentBuilderService(vault, marks, settings, permissions, cloud, runner);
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

    // ---------------------------------------------------------------- updates since publishing (dev-board#3010)

    static final String AT = "2026-12-20T04:00:00.123456789Z", AT_FROM_THE_DATABASE = "2026-12-20T04:00:00.123457Z";

    void publish() throws Exception {
        when(cloud.proxyClientAgent(eq(5L), eq("PUT"), eq(""), any())).thenReturn(new CloudSyncService.RawResponse(200, "application/json", null,
                ("{\"code\":0,\"data\":{\"exists\":true,\"publishedAt\":\"" + AT + "\"}}").getBytes()));
        builder.publish(5L, Map.of("folders", List.of("客户须知")));
    }

    /** As after a restart: what the test wrote to disk is seen without waiting for the folder watcher. */
    void reopen() {
        vault.shutdown();
        vault = new VaultService(settings, accounts, mock(VaultEventService.class));
        builder = new ClientAgentBuilderService(vault, marks, settings, permissions, cloud, runner);
    }

    ClientAgentPublishedCopy.Changes since() throws Exception {
        reopen();
        return builder.changesSince(5L, AT_FROM_THE_DATABASE);
    }

    static ClientAgentPublishedCopy.Changes changes(int updates, int blocked) { return new ClientAgentPublishedCopy.Changes(updates, blocked); }

    @Test
    void anEditedAddedDeletedOrRenamedNoteIsOneUpdateEach() throws Exception {
        publish();
        assertEquals(changes(0, 0), since());
        Files.writeString(root.resolve("内部/草稿/策略.md"), "不在所选文件夹里");
        Files.writeString(root.resolve("客户须知/附件.pdf"), "still not a note");
        assertEquals(changes(0, 0), since(), "only published folders and notes count");

        Files.writeString(root.resolve("客户须知/试用期.md"), "# 试用期\n最长三个月");
        assertEquals(changes(1, 0), since(), "edited");
        Files.writeString(root.resolve("客户须知/试用期.md"), "# 试用期\n最长六个月");
        assertEquals(changes(0, 0), since(), "edited back");

        Files.writeString(root.resolve("客户须知/年假.md"), "# 年假");
        assertEquals(changes(1, 0), since(), "added");
        Files.delete(root.resolve("客户须知/年假.md"));

        Files.move(root.resolve("客户须知/试用期.md"), root.resolve("客户须知/劳动/试用期.md"));
        assertEquals(changes(1, 0), since(), "moved");
        Files.delete(root.resolve("客户须知/劳动/试用期.md"));
        assertEquals(changes(1, 0), since(), "deleted");

        reopen();
        publish();
        assertEquals(changes(0, 0), since(), "published again");
    }

    @Test
    void aPublishedNoteKeptFromAiSinceIsCountedApartAndOneNeverPublishedIsNot() throws Exception {
        String uid = com.checkba.service.vault.VaultReview.SOURCE_UID;
        Files.writeString(root.resolve("客户须知/证据.md"), "---\n" + uid + ": u1\n---\n证据");
        Files.writeString(root.resolve("客户须知/早就不给.md"), "---\n" + uid + ": u0\n---\n早就不给");
        marks = com.checkba.service.vault.VaultAiMarksTest.keeping("u0");
        reopen();
        publish();
        assertEquals(changes(0, 0), since(), "kept from AI before publishing: never sent");
        marks = com.checkba.service.vault.VaultAiMarksTest.keeping("u0", "u1");
        assertEquals(changes(0, 1), since());
        Files.move(root.resolve("客户须知/证据.md"), root.resolve("客户须知/劳动/证据二.md"));
        assertEquals(changes(0, 1), since(), "renamed since, still the text clients can see");
    }

    @Test
    void itDoesNotGuessWhenThisComputerDidNotPublishThatVersion() throws Exception {
        assertNull(since(), "published before this version, or elsewhere");
        publish();
        assertNull(builder.changesSince(5L, "2026-12-21T04:00:00Z"), "someone published since");
        assertNull(builder.changesSince(5L, null));
        store.replaceAll((k, v) -> k.startsWith(ClientAgentBuilderService.PUBLISHED_KEY) ? v.replace(root.toString(), root + "-other") : v);
        assertNull(since(), "another vault is open");
        publish();
        assertNotNull(since());
        assertFalse(store.get(ClientAgentBuilderService.PUBLISHED_KEY + 5).contains("最长六个月"), "no note text is kept");

        when(cloud.proxyClientAgent(5L, "DELETE", "", null)).thenReturn(new CloudSyncService.RawResponse(502, "", null, new byte[0]));
        builder.delete(5L);
        assertNotNull(since(), "not deleted there");
        when(cloud.proxyClientAgent(5L, "DELETE", "", null)).thenReturn(new CloudSyncService.RawResponse(200, "application/json", null, "{\"code\":0}".getBytes()));
        builder.delete(5L);
        assertNull(since());
    }

    @Test
    void aRefusedPublishKeepsComparingWithWhatClientsStillSee() throws Exception {
        publish();
        Files.writeString(root.resolve("客户须知/年假.md"), "# 年假");
        when(cloud.proxyClientAgent(eq(5L), eq("PUT"), eq(""), any())).thenReturn(new CloudSyncService.RawResponse(502, "", null, new byte[0]));
        reopen();
        builder.publish(5L, Map.of("folders", List.of("客户须知")));
        assertEquals(changes(1, 0), since());
    }

    @Test
    void unchangedFilesAreNotReadAgain() throws Exception {
        VaultService counted = spy(vault);
        builder = new ClientAgentBuilderService(counted, com.checkba.service.vault.VaultAiMarksTest.nothing(), settings, permissions, cloud, runner);
        publish();
        builder.changesSince(5L, AT);
        clearInvocations(counted);
        assertEquals(changes(0, 0), builder.changesSince(5L, AT));
        verify(counted, never()).read(any());
    }

    @Test
    void aNoteThatCannotBeReadNowIsNotReportedAsDeleted() throws Exception {
        VaultService flaky = spy(vault);
        builder = new ClientAgentBuilderService(flaky, com.checkba.service.vault.VaultAiMarksTest.nothing(), settings, permissions, cloud, runner);
        publish();
        doThrow(new java.io.IOException("busy")).when(flaky).read("客户须知/试用期.md");
        assertEquals(changes(0, 0), builder.changesSince(5L, AT));
    }

    @Test
    void theReminderTurnsUnreadAgainOnlyForMoreNotesKeptFromAi() throws Exception {
        assertNull(builder.remind(5L, changes(1, 0)).readAt());
        builder.reminderRead(5L);
        assertNotNull(builder.remind(5L, changes(4, 0)).readAt());
        assertNull(builder.remind(5L, changes(4, 1)).readAt());
        builder.reminderRead(5L);
        assertNotNull(builder.remind(5L, changes(4, 1)).readAt());
        assertNotNull(builder.remind(5L, changes(4, 0)).readAt());
        builder.reminderOver(5L);
        assertNull(builder.remind(5L, changes(1, 0)).readAt(), "a later change is a new reminder");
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
