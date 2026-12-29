// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ChatTurnGuard;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.vault.VaultService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 远程工作台在电脑上读什么（dev-board#1918）：桌面版真容器、真库；AI 是否在跑、知识库在哪是替身。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:workbench-relay;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.license.dir=${java.io.tmpdir}/awd-workbench-relay-license",
        "mobile.relay.enabled=false",
        "mobile.relay.workbench-enabled=true"
})
@ActiveProfiles("desktop")
class DesktopWorkbenchRelayServiceTest {

    static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 9, 0);

    @Autowired DesktopWorkbenchRelayService wired;
    @Autowired RemoteDeviceService remoteDevices;
    @Autowired DesktopAssignmentRelayHandler handler;
    @Autowired LocalIdentityService identity;
    @Autowired ProjectService projectService;
    @Autowired ProjectMemberService memberService;
    @Autowired ProjectAiMessageService messageService;
    @Autowired AgentInboxService inbox;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRemoteRepository remotes;
    @Autowired ProjectAiMessageRepository rows;
    @Autowired ConversationIssuanceService issuance;
    @Autowired AgentInboxItemRepository inboxRows;
    @Autowired AgentRunStateService runStates;
    @Autowired AgentRunRecordRepository runRecords;
    @Autowired ChatModelFactory models;
    @MockBean WebTools webTools;

    final AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
    final VaultService vault = mock(VaultService.class);
    final ObjectMapper json = new ObjectMapper();
    DesktopWorkbenchRelayService service;
    Long me;
    Long colleague;

    @BeforeEach
    void setUp() {
        rows.deleteAll();
        remotes.deleteAll();
        me = identity.localUserId();
        colleague = me + 1000;
        service = new DesktopWorkbenchRelayService(identity, projectService, memberService, files, remotes, messageService,
                orchestrator, inbox, vault, turns(mock(ChatTurnGuard.class)));
    }

    private RemoteChatTurns turns(ChatTurnGuard guard) {
        return turns(guard, messageService);
    }

    private RemoteChatTurns turns(ChatTurnGuard guard, ProjectAiMessageService messages) {
        return new RemoteChatTurns(new RemoteTurnPolicy(true), guard, issuance, messages, inbox, inboxRows, orchestrator, runStates, runRecords, models);
    }

    private Project project(String name, Long owner, String type) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setListedCompanyName("Test Co");
        p.setTargetCompanyName("Test Target");
        p.setUserId(owner);
        p.setCreatedAt(BASE);
        p.setUpdatedAt(BASE);
        return projects.saveAndFlush(p);
    }

    private Project mine(String name) {
        return project(name, me, "BLANK");
    }

    private void join(Project p, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(p.getId());
        m.setUserId(me);
        m.setRole(role);
        members.saveAndFlush(m);
    }

    private ProjectAiMessage say(Project p, Long user, String conversation, String role, String text, LocalDateTime at) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(p.getId());
        m.setUserId(user);
        m.setConversationId(conversation);
        m.setRole(role);
        m.setContent(text);
        m.setCreatedAt(at);
        return rows.saveAndFlush(m);
    }

    private Map<String, Object> call(String action, Map<String, Object> body) {
        try {
            return service.handle(action, json.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> history(Project p, String conversation, String before) {
        Map<String, Object> body = new HashMap<>(Map.of("projectId", p.getId(), "conversationId", conversation));
        if (before != null) body.put("before", before);
        return call("WB_HISTORY", body);
    }

    private void refused(String kind, String action, Map<String, Object> body) {
        assertEquals(kind, assertThrows(MobileAssistantRelayException.class, () -> call(action, body)).getKind(), body.toString());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> reply, String key) {
        return (List<Map<String, Object>>) reply.get(key);
    }

    private static List<Object> each(List<Map<String, Object>> rows, String key) {
        return rows.stream().map(r -> r.get(key)).toList();
    }

    /** 桌面版真的把三个动作接在核对之后；没有别的公开入口。 */
    @Test
    void theDesktopAppWiresItBehindTheDeviceCheck() {
        assertSame(remoteDevices, ReflectionTestUtils.getField(handler, "remoteDevices"));
        assertSame(wired, ReflectionTestUtils.getField(remoteDevices, "workbench"));
        Project p = mine("Unsigned");
        for (String action : DesktopWorkbenchRelayService.ACTIONS) {
            Map<String, Object> reply = handler.handle(Map.of("action", action, "params", Map.of("body", "{\"projectId\":" + p.getId() + "}")));
            assertEquals(false, reply.get("ok"), reply.toString());
            assertFalse(reply.toString().contains("Unsigned"));
        }
    }

    @Test
    void onlyProjectsThisPersonWorksOnAreListed() {
        Project own = mine("Own matter");
        Project shared = project("Shared matter", colleague, "BLANK");
        join(shared, "MEMBER");
        Project asClient = project("Client matter", colleague, "BLANK");
        join(asClient, "CLIENT");
        Project foreign = project("Foreign matter", colleague, "BLANK");
        Project hidden = project("Hidden workspace", me, "SCRATCH");
        assertTrue(hidden.isHiddenWorkspace());
        ProjectRemote remote = new ProjectRemote();
        remote.setProjectId(shared.getId());
        remote.setConnectionId(1L);
        remote.setRemoteProjectId("9");
        remote.setCreatedAt(BASE);
        remotes.saveAndFlush(remote);

        Map<Object, Map<String, Object>> listed = new HashMap<>();
        for (Map<String, Object> r : list(call("WB_PROJECTS", Map.of()), "projects")) listed.put(r.get("id"), r);
        assertEquals(Set.of("id", "name", "updatedAt", "inCaseLibrary", "contentWithheld"), listed.get(own.getId()).keySet());
        assertEquals(false, listed.get(own.getId()).get("inCaseLibrary"));
        assertEquals(true, listed.get(shared.getId()).get("inCaseLibrary"));
        assertTrue(String.valueOf(listed.get(own.getId()).get("updatedAt")).endsWith("Z"));
        for (Project no : List.of(asClient, foreign, hidden)) {
            assertFalse(listed.containsKey(no.getId()), no.getName());
            say(no, me, "c-" + no.getId(), "USER", "secret", BASE);
            refused("PROJECT_GONE", "WB_CONVERSATIONS", Map.of("projectId", no.getId()));
            refused("PROJECT_GONE", "WB_HISTORY", Map.of("projectId", no.getId(), "conversationId", "c-" + no.getId()));
        }
        refused("PROJECT_GONE", "WB_CONVERSATIONS", Map.of("projectId", 99_999_999L));
    }

    @Test
    void onlyThisPersonsConversationsInThisProjectCanBeRead() {
        Project p = project("Team matter", colleague, "BLANK");
        join(p, "MEMBER");
        Project other = mine("Other matter");
        say(p, me, "mine", "USER", "my question", BASE);
        say(p, colleague, "theirs", "USER", "their question", BASE);
        say(other, me, "elsewhere", "USER", "other question", BASE);
        ProjectAiMessage scoped = say(p, me, "scoped", "USER", "scoped question", BASE);
        scoped.setConversationScope("CONTRACT_REVIEW");
        rows.saveAndFlush(scoped);
        // 归属按首条认，混进来的别人的行不给
        say(p, colleague, "mine", "USER", "slipped in", BASE.plusMinutes(1));

        assertEquals(List.of("mine"), each(list(call("WB_CONVERSATIONS", Map.of("projectId", p.getId())), "conversations"), "id"));
        assertEquals(List.of("my question"), each(list(history(p, "mine", null), "messages"), "text"));
        for (String no : List.of("theirs", "elsewhere", "scoped", "missing")) {
            refused("CONVERSATION_GONE", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", no));
        }
    }

    @Test
    void pagingThrough250MessagesMissesNothingAndRepeatsNothing() {
        Project p = mine("Long matter");
        List<Object> expected = new ArrayList<>();
        // 好几条同一时刻；中间整整一页是不给看的行
        for (int i = 0; i < 250; i++) {
            boolean notShown = i >= 100 && i < 160;
            ProjectAiMessage m = say(p, me, "long", notShown ? "SYSTEM" : i % 2 == 0 ? "USER" : "ASSISTANT", "message " + i, BASE.plusSeconds(i / 3));
            if (!notShown) expected.add(String.valueOf(m.getId()));
        }
        List<Object> got = new ArrayList<>();
        String before = null;
        int pages = 0;
        do {
            Map<String, Object> page = history(p, "long", before);
            assertTrue(list(page, "messages").size() <= DesktopWorkbenchRelayService.PAGE_SIZE);
            got.addAll(0, each(list(page, "messages"), "id"));
            before = (String) page.get("nextBefore");
            pages++;
        } while (before != null && pages < 20);
        assertEquals(expected, got);
        assertEquals(5, pages);
    }

    @Test
    void theLargestPageStaysUnderTheRelayLimit() throws Exception {
        Project p = mine("Big matter");
        // 控制符转成 JSON 一个变六个，是最坏的情况
        for (int i = 0; i < 60; i++) say(p, me, "big", "USER", "x" + "\u0007".repeat(25_000) + "x", BASE.plusSeconds(i));
        Map<String, Object> page = history(p, "big", null);
        assertEquals(50, list(page, "messages").size());
        for (Map<String, Object> m : list(page, "messages")) {
            assertEquals(true, m.get("truncated"));
            assertEquals(20_000, String.valueOf(m.get("text")).length());
        }
        int size = json.writeValueAsBytes(page).length;
        assertTrue(size > 5_000_000 && size < 8 * 1024 * 1024, "size " + size);
    }

    @Test
    void conversationPagesKeepPinnedFirstAndSurviveEqualTimes() {
        Project p = mine("Many chats");
        for (int i = 0; i < 120; i++) say(p, me, "c%03d".formatted(i), "USER", "Question " + i, BASE.plusMinutes(i / 10));
        messageService.updateConversationPinned("c005", true);
        List<Object> got = new ArrayList<>();
        String cursor = null;
        do {
            Map<String, Object> body = new HashMap<>(Map.of("projectId", p.getId()));
            if (cursor != null) body.put("cursor", cursor);
            Map<String, Object> page = call("WB_CONVERSATIONS", body);
            got.addAll(each(list(page, "conversations"), "id"));
            cursor = (String) page.get("nextCursor");
        } while (cursor != null && got.size() < 500);
        assertEquals(120, got.size());
        assertEquals(120, new HashSet<>(got).size());
        assertEquals(List.of("c005", "c119"), got.subList(0, 2));
    }

    @Test
    void anAnswerStillBeingWrittenIsNotSent() {
        Project p = mine("Running");
        say(p, me, "run", "USER", "first", BASE);
        say(p, me, "run", "ASSISTANT", "first answer", BASE.plusMinutes(1));
        say(p, me, "run", "USER", "second", BASE.plusMinutes(2));
        say(p, me, "run", "ASSISTANT", "half an ans", BASE.plusMinutes(3));
        when(orchestrator.hasActiveRun("run")).thenReturn(true);
        Map<String, Object> page = history(p, "run", null);
        assertEquals(true, page.get("running"));
        assertEquals(List.of("first", "first answer", "second"), each(list(page, "messages"), "text"));
        when(orchestrator.hasActiveRun("run")).thenReturn(false);
        page = history(p, "run", null);
        assertEquals(false, page.get("running"));
        assertEquals(4, list(page, "messages").size());
    }

    /** 「只用本机 AI」（dev-board#3009）：名称照列，对话列表和正文都不给；查不清也不给。 */
    @Test
    void contentKeptOnThisComputerIsListedByNameOnly(@TempDir Path dir) throws Exception {
        Path library = Files.createDirectories(dir.resolve("work/library"));
        Files.writeString(library.resolve(DesktopWorkbenchRelayService.LOCAL_AI_LIST), "not even json");
        when(vault.rootIfPresent()).thenReturn(library);
        Path linked = Files.createSymbolicLink(dir.resolve("link"), Files.createDirectories(library.resolve("Case B")));
        Map<String, Boolean> folders = new LinkedHashMap<>();
        folders.put(Files.createDirectories(library.resolve("Case A")).toString(), true);
        folders.put(library.toString(), true);
        folders.put(dir.resolve("work").toString(), true);
        folders.put(linked.toString(), true);
        folders.put(library.resolve("already deleted").toString(), true);
        folders.put("bad\0path", true);
        folders.put(Files.createDirectories(dir.resolve("elsewhere")).toString(), false);
        folders.put(null, false);
        for (var folder : folders.entrySet()) {
            Project p = mine("Matter");
            p.setLocalRoot(folder.getKey());
            assertEquals(folder.getValue(), service.contentWithheld(p), String.valueOf(folder.getKey()));
        }
        Project p = mine("Kept here");
        p.setLocalRoot(library.resolve("Case A").toString());
        projects.saveAndFlush(p);
        say(p, me, "kept", "USER", "secret", BASE);
        Map<String, Object> row = list(call("WB_PROJECTS", Map.of()), "projects").stream().filter(r -> p.getId().equals(r.get("id"))).findFirst().orElseThrow();
        assertEquals(List.of("Kept here", true), List.of(row.get("name"), row.get("contentWithheld")));
        refused("CONTENT_WITHHELD", "WB_CONVERSATIONS", Map.of("projectId", p.getId()));
        refused("CONTENT_WITHHELD", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", "kept"));

        Project open = mine("Open here");
        open.setLocalRoot(dir.resolve("elsewhere").toString());
        projects.saveAndFlush(open);
        say(open, me, "open", "USER", "hello", BASE);
        assertEquals(1, list(history(open, "open", null), "messages").size(), "no list, nothing withheld");
        when(vault.rootIfPresent()).thenThrow(new java.io.IOException("unreadable"));
        refused("CONTENT_WITHHELD", "WB_HISTORY", Map.of("projectId", open.getId(), "conversationId", "open"));
    }

    /** 只有占位文件、冲突副本或大小写不同的名单时，同样不给。 */
    @Test
    void anyFormOfTheListKeepsTheContentHere(@TempDir Path dir) throws Exception {
        int n = 0;
        for (String name : List.of(".awd-local-ai-folders.json.icloud", ".awd-local-ai-folders (conflict).json.icloud",
                "awd-local-ai-folders (conflict).json", "AWD-Local-AI-Folders.JSON")) {
            Path library = dir.resolve("library" + n++);
            Project p = mine("Matter");
            p.setLocalRoot(Files.createDirectories(library.resolve("Case A")).toString());
            assertFalse(service.contentWithheld(p), "no list yet");
            Files.writeString(library.resolve(name), "x");
            p.setLocalRoot(Files.createDirectories(library.resolve("Case B")).toString());
            assertTrue(service.contentWithheld(p), name);
        }
    }

    /** 普通项目里用过「只用本机 AI」笔记的对话（dev-board#3009）：列表里没有，直接给编号也读不到，翻页不漏别的。 */
    @Test
    void conversationsThatUsedNotesForAiOnThisComputerAreNotSent() {
        Project p = mine("Ordinary matter");
        for (int i = 0; i < 60; i++) {
            ProjectAiMessage m = say(p, me, "n%02d".formatted(i), "USER", "question " + i, BASE.plusMinutes(i));
            if (i % 10 == 9) messageService.markLocalOnly(m.getId());
        }
        say(p, me, "n59", "ASSISTANT", "secret answer", BASE.plusHours(2));
        Map<String, Object> first = call("WB_CONVERSATIONS", Map.of("projectId", p.getId()));
        assertEquals(50, list(first, "conversations").size());
        Map<String, Object> second = call("WB_CONVERSATIONS", Map.of("projectId", p.getId(), "cursor", first.get("nextCursor")));
        List<Object> ids = new ArrayList<>(each(list(first, "conversations"), "id"));
        ids.addAll(each(list(second, "conversations"), "id"));
        assertEquals(54, new HashSet<>(ids).size());
        assertEquals(54, ids.size());
        assertTrue(ids.stream().noneMatch(id -> id.toString().endsWith("9")), ids.toString());
        assertEquals(1, list(history(p, "n58", null), "messages").size());
        refused("CONVERSATION_GONE", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", "n59"));
    }

    /** 名单文件被删了，这台电脑还记得上次的名单：照样不给。 */
    @Test
    void aDeletedListDoesNotOpenTheProject(@TempDir Path dir) {
        Project p = mine("Remembered");
        p.setLocalRoot(dir.toString());
        assertFalse(service.contentWithheld(p));
        ProjectFileAccessService.LocalAiPlaces before = (ProjectFileAccessService.LocalAiPlaces)
                ReflectionTestUtils.getField(ProjectFileAccessService.class, "localAiPlaces");
        ProjectFileAccessService.LocalAiPlaces places = mock(ProjectFileAccessService.LocalAiPlaces.class);
        when(places.overlaps(p.getId())).thenReturn(true);
        ProjectFileAccessService.setLocalAiPlaces(places);
        try {
            assertTrue(service.contentWithheld(p));
        } finally {
            ProjectFileAccessService.setLocalAiPlaces(before);
        }
    }

    @Test
    void oddRequestsAreRefusedAndNothingIsWritten() {
        Project p = mine("Odd");
        say(p, me, "odd", "USER", "hello", BASE);
        for (String body : List.of("", "[]", "null", "{", "{\"projectId\":\"1\"}", "{\"projectId\":1.5}", "{}")) {
            assertEquals("REQUEST_INVALID", assertThrows(MobileAssistantRelayException.class, () -> service.handle("WB_CONVERSATIONS", body)).getKind(), body);
        }
        Object id = p.getId();
        refused("REQUEST_INVALID", "WB_CONVERSATIONS", Map.of("projectId", id, "cursor", "x"));
        refused("REQUEST_INVALID", "WB_CONVERSATIONS", Map.of("projectId", id, "cursor", "1|yesterday|c"));
        refused("REQUEST_INVALID", "WB_HISTORY", Map.of("projectId", id));
        refused("REQUEST_INVALID", "WB_HISTORY", Map.of("projectId", id, "conversationId", "odd", "before", "-1"));
        refused("REQUEST_INVALID", "WB_HISTORY", Map.of("projectId", id, "conversationId", "odd", "before", 3));
        refused("REQUEST_INVALID", "WB_HISTORY", Map.of("projectId", id, "conversationId", "c".repeat(201)));
        long before = rows.count();
        history(p, "odd", null);
        call("WB_CONVERSATIONS", Map.of("projectId", id));
        assertEquals(before, rows.count());
    }

    /** dev-board#3009: a folder closed to cloud AI, or a chat that read one, while the remote page is being read. */
    @Test
    void whatIsClosedDuringTheReadIsNotSent(@TempDir Path dir) {
        Project p = mine("Closing");
        p.setLocalRoot(dir.toString());
        p = projects.saveAndFlush(p);
        say(p, me, "closing", "USER", "hello", BASE);
        Object id = p.getId();
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean marked = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.atomic.AtomicBoolean> flips = new java.util.concurrent.atomic.AtomicReference<>(closed);
        ProjectAiMessageService racing = mock(ProjectAiMessageService.class, org.mockito.AdditionalAnswers.delegatesTo(messageService));
        org.mockito.Mockito.doAnswer(i -> marked.get()).when(racing).localOnly("closing");
        org.mockito.Mockito.doAnswer(i -> { flips.get().set(true); return messageService.listByConversationIdPage(i.getArgument(0), i.getArgument(1), i.getArgument(2)); }).when(racing)
                .listByConversationIdPage(org.mockito.ArgumentMatchers.eq("closing"), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
        org.mockito.Mockito.doAnswer(i -> { flips.get().set(true); return messageService.listConversations(i.getArgument(0), i.getArgument(1)); }).when(racing)
                .listConversations(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        service = new DesktopWorkbenchRelayService(identity, projectService, memberService, files, remotes, racing, orchestrator, inbox, vault,
                turns(mock(ChatTurnGuard.class), racing));
        ProjectFileAccessService.LocalAiPlaces before = (ProjectFileAccessService.LocalAiPlaces)
                ReflectionTestUtils.getField(ProjectFileAccessService.class, "localAiPlaces");
        ProjectFileAccessService.LocalAiPlaces places = mock(ProjectFileAccessService.LocalAiPlaces.class);
        when(places.overlaps(p.getId())).thenAnswer(i -> closed.get());
        ProjectFileAccessService.setLocalAiPlaces(places);
        try {
            refused("CONTENT_WITHHELD", "WB_HISTORY", Map.of("projectId", id, "conversationId", "closing"));
            closed.set(false);
            refused("CONTENT_WITHHELD", "WB_CONVERSATIONS", Map.of("projectId", id));
            closed.set(false);
            flips.set(marked);
            refused("CONVERSATION_GONE", "WB_HISTORY", Map.of("projectId", id, "conversationId", "closing"));
            marked.set(false);
            assertTrue(list(call("WB_CONVERSATIONS", Map.of("projectId", id)), "conversations").isEmpty());
        } finally {
            ProjectFileAccessService.setLocalAiPlaces(before);
        }
    }
}
