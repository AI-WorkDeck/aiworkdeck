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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
        when(cloud.libraryAddress(5L)).thenReturn(LIBRARY);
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

    /** dev-board#2000: AI Memory is internal team working rules; server hides it from sources and blocks snapshots/drafts/publish. */
    @Test
    @SuppressWarnings("unchecked")
    void aiMemoryFolderIsExcludedFromFoldersDraftsSnapshotsAndPublish() throws Exception {
        vault.create("AI Memory/remember.md", "# 团队内部规矩\n绝不透露给客户的内部报价底线", false);
        vault.create("AI Memory/clients/internal.md", "# 内部备忘\n保密规则", false);

        List<Map<String, Object>> folders = (List<Map<String, Object>>) builder.folders().get("folders");
        List<String> paths = folders.stream().map(f -> (String) f.get("path")).toList();
        assertTrue(paths.contains("客户须知"), "regular folders remain listed");
        assertTrue(paths.stream().noneMatch(p -> p.equalsIgnoreCase("AI Memory") || p.toLowerCase(Locale.ROOT).startsWith("ai memory/")),
                "AI Memory and its subfolders must never be listed: " + paths);

        // Definition parsing strips AI Memory (including case variants and subfolders), so old saved drafts are cleaned too.
        store.put(ClientAgentBuilderService.DRAFT_KEY + 7L,
                "{\"name\":\"旧草稿\",\"folders\":[\"AI Memory\",\"ai memory/clients\",\"客户须知\"]}");
        assertEquals(List.of("客户须知"), builder.draft(7L).get("folders"));
        Map<String, Object> saved = builder.saveDraft(8L, Map.of("name", "草稿", "folders", List.of("AI Memory", "AI Memory/clients")));
        assertEquals(List.of(), saved.get("folders"));

        // Even if a ClientAgentDefinition bypasses from() directly, snapshot() refuses to read AI Memory notes.
        ClientAgentDefinition bypassed = new ClientAgentDefinition("助手", "", "", "", "", "", "", List.of("AI Memory", "AI Memory/clients"));
        assertTrue(builder.snapshot(bypassed).docs().isEmpty());

        // Publish with only AI Memory is rejected (no selectable folders left).
        assertThrows(IllegalArgumentException.class, () -> builder.publish(5L, Map.of("name", "助手", "folders", List.of("AI Memory"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOuterFolderBringsOnlyTheChosenNotes() throws Exception {
        vault.create("团队空间/公开/a.md", "公开条目", false);
        vault.create("团队空间/AI Memory/b.md", "其他条目", false);
        vault.create("团队空间/AI Memory 1/c.md", "其他条目", false);
        vault.create("团队空间/AI_Memory/d.md", "选定条目", false);
        List<Map<String, Object>> folders = (List<Map<String, Object>>) builder.folders().get("folders");
        assertEquals(List.of(Map.of("path", "团队空间", "notes", 2), Map.of("path", "团队空间/AI_Memory", "notes", 1), Map.of("path", "团队空间/公开", "notes", 1)),
                folders.stream().filter(f -> f.get("path").toString().startsWith("团队空间")).toList());
        assertEquals(List.of("团队空间/AI_Memory/d.md", "团队空间/公开/a.md"), builder.snapshot(ClientAgentDefinition.from(Map.of("folders", List.of("团队空间"))))
                .docs().stream().map(ClientAgentKnowledge.Doc::path).toList());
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

    static final String AT = "2026-12-20T04:00:00.123456Z";
    static final long AGENT = 7;
    static final String LIBRARY = "https://case.example";

    void publish() throws Exception { publish(1); }

    void publish(long version) throws Exception { publish("\"agentId\":" + AGENT + ",", version); }

    void publish(String agentId, long version) throws Exception {
        when(cloud.proxyClientAgent(eq(5L), eq("PUT"), eq(""), any())).thenReturn(new CloudSyncService.RawResponse(200, "application/json", null,
                ("{\"code\":0,\"data\":{\"exists\":true," + agentId + "\"version\":" + version + ",\"publishedAt\":\"" + AT + "\"}}").getBytes()));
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
        return compare(AGENT, 1, AT);
    }

    /** What the builder page asks after the case library told it {@code agentId} and {@code version}, published {@code at}: the time says nothing. */
    ClientAgentPublishedCopy.Changes compare(long agentId, long version, String at) throws Exception { return builder.changesSince(5L, agentId, version); }

    static ClientAgentPublishedCopy.Changes changes(int updates, int blocked) { return changes(updates, blocked, 0); }

    static ClientAgentPublishedCopy.Changes changes(int updates, int blocked, int unreadable) { return new ClientAgentPublishedCopy.Changes(updates, blocked, unreadable); }

    /** The real vault, except that {@code path} cannot be read. */
    VaultService unreadable(String path) throws Exception {
        VaultService flaky = spy(vault);
        doThrow(new java.io.IOException("busy")).when(flaky).read(path);
        builder = new ClientAgentBuilderService(flaky, marks, settings, permissions, cloud, runner);
        return flaky;
    }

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

    /** Deleted and published anew elsewhere: another assistant, though its versions start at 1 again (dev-board#3010). */
    @Test
    void anAssistantDeletedAndPublishedAnewIsNotTheOneThisComputerPublished() throws Exception {
        publish();
        assertEquals(changes(0, 0), since());
        for (String at : List.of("2026-12-20T04:00:00.218671Z", AT, "2026-12-20T03:59:59.223456Z", "2026-12-21T04:00:00Z"))
            assertNull(compare(AGENT + 1, 1, at), at);
        assertNotNull(since(), "asking about another assistant forgets nothing");
    }

    @Test
    void publishingAgainFromHereIsRecognised() throws Exception {
        publish();
        publish(2);
        assertEquals(changes(0, 0), compare(AGENT, 2, "2026-12-20T05:00:00Z"));
        assertNull(compare(AGENT, 1, AT));
    }

    @Test
    void withoutTheAssistantsNumberNothingIsKnown() throws Exception {
        publish();
        assertNull(compare(0, 1, AT), "the case library does not tell it");
        String key = ClientAgentBuilderService.PUBLISHED_KEY + 5;
        store.put(key, store.get(key).replaceFirst("\"agentId\":\\d+,?", ""));
        assertNull(compare(AGENT, 1, AT), "recorded here before the number existed");
        assertNull(compare(0, 1, AT), "two missing numbers are not the same assistant");
        publish("", 1);
        assertNull(compare(0, 1, AT), "published to an older case library");
    }

    /** Each case library numbers its assistants from 1: the same number and version in another one is another assistant. */
    @Test
    void theSameNumbersInAnotherCaseLibraryAreNotRecognised() throws Exception {
        publish();
        assertNotNull(since());
        for (String other : Arrays.asList("https://firm.example", null)) {
            when(cloud.libraryAddress(5L)).thenReturn(other);
            assertNull(since(), "case library " + other);
            assertFalse(builder.isMyVersion(5L, AGENT, 1));
            assertNull(builder.changesSinceMyVersion(5L), "the message center asks this first");
        }
        when(cloud.libraryAddress(5L)).thenReturn(LIBRARY);
        assertNotNull(since(), "back in the first one");

        when(cloud.libraryAddress(5L)).thenReturn("https://firm.example");
        publish();
        assertNotNull(since(), "published there from here");
        when(cloud.libraryAddress(5L)).thenReturn(LIBRARY);
        assertNull(since());
    }

    @Test
    void aRecordWithoutItsCaseLibraryIsUnknown() throws Exception {
        publish();
        String key = ClientAgentBuilderService.PUBLISHED_KEY + 5, now = store.get(key);
        store.put(key, now.replace("\"library\":\"" + LIBRARY + "\",", ""));
        assertNotEquals(now, store.get(key));
        assertNull(since(), "recorded before the case library was");
        when(cloud.libraryAddress(5L)).thenReturn(null);
        assertNull(since(), "two missing addresses are not the same case library");
        publish();
        assertNull(since());
        when(cloud.libraryAddress(5L)).thenReturn(LIBRARY);
        assertNull(since(), "published while the address was not known");
    }

    /** The case is put into another case library while the notes are on their way: not known, never mistaken. */
    @Test
    void aCaseMovedWhilePublishingIsUnknown() throws Exception {
        when(cloud.proxyClientAgent(eq(5L), eq("PUT"), eq(""), any())).thenAnswer(i -> {
            when(cloud.libraryAddress(5L)).thenReturn("https://firm.example");
            return new CloudSyncService.RawResponse(200, "application/json", null, ("{\"code\":0,\"data\":{\"agentId\":" + AGENT + ",\"version\":1}}").getBytes());
        });
        builder.publish(5L, Map.of("folders", List.of("客户须知")));
        assertNull(since());
    }

    @Test
    void itDoesNotGuessWhenThisComputerDidNotPublishThatVersion() throws Exception {
        assertNull(since(), "published before this version, or elsewhere");
        publish();
        assertNull(compare(AGENT, 2, AT), "someone published since, at the same moment");
        assertNull(compare(AGENT, 0, AT), "a case library that does not tell the version");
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
        compare(AGENT, 1, AT);
        clearInvocations(counted);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));
        verify(counted, never()).read(any());
    }

    @Test
    void aNoteThatCannotBeReadNowIsNeitherDeletedNorUnchanged() throws Exception {
        publish();
        VaultService flaky = unreadable("客户须知/试用期.md");
        assertEquals(changes(0, 0, 1), compare(AGENT, 1, AT));
        assertFalse(changes(0, 0, 1).none(), "not the same as nothing changed");
        doCallRealMethod().when(flaky).read("客户须知/试用期.md");
        assertEquals(changes(0, 0), compare(AGENT, 1, AT), "not remembered once it can be read");

        Files.writeString(root.resolve("客户须知/年假.md"), "# 年假");
        reopen();
        unreadable("客户须知/试用期.md");
        assertEquals(changes(1, 0, 1), compare(AGENT, 1, AT), "what is certain is still counted");
    }

    @Test
    void aNoteAlreadyUnreadableWhenPublishingIsNothingNew() throws Exception {
        VaultService flaky = unreadable("客户须知/试用期.md");
        publish();
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));
        doCallRealMethod().when(flaky).read("客户须知/试用期.md");
        reopen();
        assertEquals(changes(1, 0), compare(AGENT, 1, AT), "readable now: clients do not have it yet");
    }

    @Test
    void aReminderAlreadyReadStaysReadWhileANoteCannotBeReadAndAfter() throws Exception {
        String uid = com.checkba.service.vault.VaultReview.SOURCE_UID;
        Files.writeString(root.resolve("客户须知/证据.md"), "---\n" + uid + ": u1\n---\n证据");
        reopen();
        publish();
        marks = com.checkba.service.vault.VaultAiMarksTest.keeping("u1");
        assertEquals(changes(0, 1), since());
        builder.remind(5L, changes(0, 1));
        builder.reminderRead(5L);

        unreadable("客户须知/证据.md");
        var unsure = compare(AGENT, 1, AT);
        assertEquals(changes(0, 1, 1), unsure, "what was found stands until the note can be read");
        assertNotNull(builder.remind(5L, unsure).readAt());
        assertNotNull(builder.remind(5L, since()).readAt(), "the same finding again is not news");
        assertNull(builder.remind(5L, changes(0, 2)).readAt(), "one more is");
    }

    @Test
    void nothingCertainMakesNoReminder() throws Exception {
        assertNull(builder.remind(5L, changes(0, 0, 2)));
        assertFalse(store.containsKey(ClientAgentBuilderService.REMINDER_KEY + 5));
    }

    /** The reviewer's case: same length, same modification time, other text. */
    @Test
    void anotherTextWithTheSameSizeAndTimeIsSeen() throws Exception {
        publish();
        VaultService[] now = {vault};
        VaultService switching = mock(VaultService.class, i -> i.getMethod().invoke(now[0], i.getArguments()));
        builder = new ClientAgentBuilderService(switching, marks, settings, permissions, cloud, runner);
        Instant start = Instant.parse("2026-12-20T05:00:00Z");
        builder.clock = Clock.fixed(start, ZoneOffset.UTC);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));

        Path f = root.resolve("客户须知/试用期.md");
        var time = Files.getLastModifiedTime(f);
        long size = Files.size(f);
        Files.writeString(f, "# 试用期\n最长三个月");
        Files.setLastModifiedTime(f, time);
        assertEquals(size, Files.size(f));
        // What the vault does after a file event: a new listing, here with exactly the same entries.
        now[0] = new VaultService(settings, accounts, mock(VaultEventService.class));
        try { assertEquals(changes(1, 0), compare(AGENT, 1, AT)); }
        finally { now[0].shutdown(); }
    }

    /** Replaced with its old time there may be no file event at all: the comparison is made again after a while. */
    @Test
    void withoutAFileEventItIsComparedAgainAfterAWhile() throws Exception {
        publish();
        VaultService noEvents = spy(vault);
        doReturn(vault.tree()).when(noEvents).tree();
        builder = new ClientAgentBuilderService(noEvents, marks, settings, permissions, cloud, runner);
        Instant start = Instant.parse("2026-12-20T05:00:00Z");
        builder.clock = Clock.fixed(start, ZoneOffset.UTC);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));
        Files.writeString(root.resolve("客户须知/试用期.md"), "# 试用期\n最长三个月");
        builder.clock = Clock.fixed(start.plus(ClientAgentBuilderService.COMPARE_AGAIN).minus(Duration.ofSeconds(1)), ZoneOffset.UTC);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));
        builder.clock = Clock.fixed(start.plus(ClientAgentBuilderService.COMPARE_AGAIN), ZoneOffset.UTC);
        assertEquals(changes(1, 0), compare(AGENT, 1, AT));
    }

    @Test
    void lineEndingsAloneAreNoUpdate() throws Exception {
        publish();
        Path f = root.resolve("客户须知/试用期.md");
        Files.writeString(f, "# 试用期\r\n最长六个月");
        assertEquals(changes(0, 0), since());
        Files.writeString(f, "# 试用期\r最长六个月");
        assertEquals(changes(0, 0), since());
        Files.writeString(f, "# 试用期\n\n最长六个月");
        assertEquals(changes(1, 0), since(), "an added line is");
    }

    /** dev-board#3009 will refuse to publish some folders; what clients already have must still be compared. */
    @Test
    void aRuleThatRefusesToPublishDoesNotStopTheComparison() throws Exception {
        String uid = com.checkba.service.vault.VaultReview.SOURCE_UID;
        Files.writeString(root.resolve("客户须知/证据.md"), "---\n" + uid + ": u1\n---\n证据");
        reopen();
        publish();
        marks = com.checkba.service.vault.VaultAiMarksTest.keeping("u1");
        builder = new ClientAgentBuilderService(vault, marks, settings, permissions, cloud, runner) {
            @Override public Snapshot snapshot(ClientAgentDefinition def) { throw new IllegalArgumentException("local AI only"); }
        };
        assertThrows(IllegalArgumentException.class, () -> builder.publish(5L, Map.of("folders", List.of("客户须知"))));
        assertThrows(IllegalArgumentException.class, () -> builder.test(1L, Map.of("definition", Map.of("folders", List.of("客户须知")), "question", "q")));
        assertEquals(changes(0, 1), compare(AGENT, 1, AT));
    }

    @Test
    void deletingTheCaseForgetsTheComparisonInMemory() throws Exception {
        VaultService counted = spy(vault);
        builder = new ClientAgentBuilderService(counted, marks, settings, permissions, cloud, runner);
        publish();
        compare(AGENT, 1, AT);
        builder.onProjectDeleted(new com.checkba.service.ProjectService.ProjectDeletedEvent(6L));
        clearInvocations(counted);
        compare(AGENT, 1, AT);
        verify(counted, never()).read(any());
        builder.onProjectDeleted(new com.checkba.service.ProjectService.ProjectDeletedEvent(5L));
        compare(AGENT, 1, AT);
        verify(counted, atLeastOnce()).read(any());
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

    // ---------------------------------------------------------------- folders only local AI may read (dev-board#3009)

    com.checkba.service.vault.VaultLocalAiFolders localAi;

    /** The real list of folders, as the program finds it after a start. */
    void withLocalAiFolders() {
        localAi = new com.checkba.service.vault.VaultLocalAiFolders(vault, settings, mock(com.checkba.storage.ProjectStorageResolver.class), true);
        when(marks.current()).thenAnswer(i -> new com.checkba.service.vault.VaultAiMarks.Marks(Set.of(), Set.of(), Map.of(), null, localAi.current()));
    }

    /** Published notes that cloud AI may no longer read: said on the builder page and in the message center, and never sent again. */
    void closedAfterPublishing(int notes) throws Exception {
        assertEquals(changes(0, notes), compare(AGENT, 1, AT), "the builder page");

        when(cloud.proxyClientAgent(eq(5L), eq("GET"), eq(""), any())).thenReturn(new CloudSyncService.RawResponse(200, "application/json", null,
                ("{\"code\":0,\"data\":{\"exists\":true,\"status\":\"ACTIVE\",\"agentId\":" + AGENT + ",\"version\":1,\"publishedAt\":\"" + AT + "\"}}").getBytes()));
        var center = messageCenter().list(1L, 50);
        assertEquals(List.of(), center.unavailableSources());
        assertEquals(1, center.unread());
        String item = center.items().get(0).toString();
        assertTrue(item.contains("有 " + notes + " 篇现在不给云端 AI 看") && item.contains("客户仍可能看到") && item.contains("暂停"), item);

        for (var refused : List.<org.junit.jupiter.api.function.Executable>of(() -> builder.publish(5L, Map.of("folders", List.of("客户须知"))),
                () -> builder.test(1L, Map.of("definition", Map.of("folders", List.of("客户须知")), "question", "试用期多久？"))))
            assertTrue(assertThrows(IllegalArgumentException.class, refused).getMessage().contains("只用本机 AI"));
        verify(cloud, times(1)).proxyClientAgent(eq(5L), eq("PUT"), eq(""), any());
        verifyNoInteractions(runner);
        assertEquals(changes(0, notes), compare(AGENT, 1, AT), "a refused publication leaves the reminder standing");
    }

    ClientAgentMessageCenterSource messageCenter() {
        var projects = mock(com.checkba.repository.ProjectRepository.class);
        var remotes = mock(com.checkba.repository.ProjectRemoteRepository.class);
        var connections = mock(com.checkba.repository.CloudConnectionRepository.class);
        var conn = new com.checkba.model.entity.CloudConnection();
        conn.setId(3L); conn.setUserId(1L); conn.setServerUrl("https://case.example"); conn.setUsername("u"); conn.setDeviceToken("t");
        var remote = new com.checkba.model.entity.ProjectRemote();
        remote.setProjectId(5L); remote.setConnectionId(3L); remote.setRemoteProjectId("77");
        when(connections.findById(3L)).thenReturn(Optional.of(conn));
        when(remotes.findAll()).thenReturn(List.of(remote));
        when(permissions.hasWritePermission(anyLong(), eq(1L))).thenReturn(true);
        var none = new CloudSyncService.RawResponse(200, "application/json", null, "{\"code\":0,\"data\":[]}".getBytes());
        when(cloud.clientAgentEscalationsMine(conn)).thenReturn(none);
        when(cloud.clientAgentNoticesMine(conn)).thenReturn(none);
        return new ClientAgentMessageCenterSource(projects, remotes, connections, permissions, mock(AccountService.class), cloud, builder);
    }

    @Test
    void aFolderSetToLocalAiAfterPublishingIsAPriorityReminderAndCannotBePublishedAgain() throws Exception {
        withLocalAiFolders();
        publish();
        assertEquals(changes(0, 0), compare(AGENT, 1, AT));
        localAi.set("客户须知", true);
        closedAfterPublishing(2);
        localAi.set("客户须知", false);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT), "lifted again");
    }

    @Test
    void aSubfolderSetToLocalAiAfterPublishingCountsOnlyItsOwnNotes() throws Exception {
        withLocalAiFolders();
        publish();
        localAi.set("客户须知/劳动", true);
        closedAfterPublishing(1);
    }

    @Test
    void aListThatCannotBeReadAfterPublishingCountsEveryPublishedNote() throws Exception {
        withLocalAiFolders();
        publish();
        localAi.set("内部", true);
        assertEquals(changes(0, 0), compare(AGENT, 1, AT), "another folder says nothing about the published ones");
        Files.writeString(root.resolve("awd-local-ai-folders.json"), "{");
        withLocalAiFolders();
        assertTrue(localAi.state().unreadable());
        closedAfterPublishing(2);
    }
}
