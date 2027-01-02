// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.*;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.LocalIdentityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Case-server runtime of the client Q&A agent (dev-board#1896): who may do what, what a client sees, where
 * escalations land and who pays. The model is mocked; answers run synchronously.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-agent-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ClientAgentService.class, com.checkba.service.ProjectMemberService.class, ClientInvitationService.class, ClientAgentBudget.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientAgentServiceTest {
    @Autowired ClientAgentService service;
    @Autowired ClientInvitationService codes;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectInvitationRepository invitationRows;
    @Autowired ClientAgentEscalationRepository escalationRows;
    @MockBean ClientAgentRunner runner;
    @MockBean ClientAgentCost cost;
    @MockBean LocalIdentityService localIdentity;

    Long lawyer, colleague, outsider;
    long projectId, otherProjectId;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(service, "executor", (Executor) Runnable::run);
        lawyer = user("合成律师", "USER");
        colleague = user("合成同事", "USER");
        outsider = user("合成外人", "USER");
        projectId = project("合成案卷");
        otherProjectId = project("另一合成案卷");
        addMember(projectId, colleague, "PARTICIPANT");
        reset(runner);
        when(cost.currency()).thenReturn("CNY");
        when(cost.month(any())).thenReturn("2026-12");
    }

    Map<String, Object> publishBody(String... docs) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < docs.length; i++) rows.add(Map.of("path", "客户须知/n" + i + ".md", "content", docs[i]));
        return Map.of("definition", Map.of("name", "合成问答助手", "lawyerName", "合成律师", "greeting", "你好", "folders", List.of("客户须知")),
                "docs", rows);
    }

    void answers(String text, String... sources) {
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new ClientAgentPolicy.Result(ClientAgentPolicy.Outcome.ANSWERED, text, null, "", List.of(sources)));
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> messages(Long client) { return (List<Map<String, Object>>) service.clientMessages(client, null).get("messages"); }

    @Test
    void anInvitedClientGetsAnAnswerFromThePublishedNotesBilledToThePublisher() {
        Map<String, Object> view = service.publish(projectId, lawyer, publishBody("# 试用期\n最长六个月"));
        assertEquals("ACTIVE", view.get("status"));
        assertEquals(1, view.get("docCount"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();

        Map<String, Object> portal = service.portal(client);
        assertEquals(true, portal.get("available"));
        assertEquals("合成问答助手", portal.get("name"));

        answers("最长六个月。", "客户须知/n0.md");
        service.ask(client, "试用期最长多久？", "k1");
        verify(runner).answer(eq(lawyer), any(), argThat(k -> k.chunkCount() == 1), any(), any(), eq("试用期最长多久？"), any(), any());

        List<Map<String, Object>> rows = messages(client);
        assertEquals(2, rows.size());
        assertEquals("CLIENT", rows.get(0).get("role"));
        assertEquals("AI", rows.get(1).get("role"));
        assertEquals("ANSWERED", rows.get(1).get("outcome"));
        assertEquals("最长六个月。", rows.get(1).get("text"));
        assertEquals(List.of("n0"), rows.get(1).get("sources"));

        // The same client message id is not asked twice.
        service.ask(client, "试用期最长多久？", "k1");
        assertEquals(2, messages(client).size());
        verify(runner, times(1)).answer(any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** The number by which a computer recognises what it published: kept when publishing again, another one after deleting (dev-board#3010). */
    @Test
    void anAssistantPublishedAnewAfterDeletingHasAnotherNumberAndClientsNeverGetIt() {
        Map<String, Object> first = service.publish(projectId, lawyer, publishBody("甲")), again = service.publish(projectId, lawyer, publishBody("乙"));
        assertTrue(first.get("agentId") instanceof Long id && id > 0, first.toString());
        assertEquals(first.get("agentId"), again.get("agentId"));
        assertEquals(2, again.get("version"));
        service.delete(projectId, lawyer);
        Map<String, Object> anew = service.publish(projectId, lawyer, publishBody("丙"));
        assertEquals(1, anew.get("version"));
        assertNotEquals(first.get("agentId"), anew.get("agentId"));
        assertEquals(anew.get("agentId"), service.get(projectId, lawyer).get("agentId"));

        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        answers("最长六个月。", "客户须知/n0.md");
        String seen = service.portal(client) + " " + service.ask(client, "试用期最长多久？", "k1") + " " + service.portal(client) + " " + messages(client);
        assertTrue(seen.contains("最长六个月"), seen);
        assertFalse(seen.contains("agentId"), seen);
    }

    /** The region check needs the client's own whereabouts, although the lawyer pays (dev-board#2990). */
    @Test
    void theAnswerIsAskedForInTheClientsName() {
        service.publish(projectId, lawyer, publishBody("# 试用期\n最长六个月"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        List<Long> askers = new ArrayList<>();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            askers.add(com.checkba.service.ai.PlatformAiUserScope.asker());
            return new ClientAgentPolicy.Result(ClientAgentPolicy.Outcome.ANSWERED, "最长六个月。", null, "", List.of());
        });
        service.ask(client, "试用期最长多久？", "k1");
        assertEquals(List.of(client), askers);
        assertNull(com.checkba.service.ai.PlatformAiUserScope.asker());
    }

    @Test
    void escalationsBecomeTheLawyersToDoAndTheReplyReachesTheClient() {
        service.publish(projectId, lawyer, publishBody("# 试用期\n最长六个月"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.OUT_OF_SCOPE, "资料未涉及"));
        service.ask(client, "我能不能起诉老板？", null);

        List<Map<String, Object>> rows = messages(client);
        assertEquals("ESCALATED", rows.get(1).get("outcome"));
        assertEquals(true, rows.get(1).get("escalated"));
        List<Map<String, Object>> todo = service.escalations(projectId, colleague);
        assertEquals(1, todo.size());
        assertEquals("OPEN", todo.get(0).get("status"));
        assertEquals("合成客户", todo.get(0).get("clientName"));
        assertEquals("我能不能起诉老板？", todo.get(0).get("question"));
        assertEquals("OUT_OF_SCOPE", todo.get(0).get("reason"));
        assertEquals(1, service.mine(colleague).size());
        assertEquals(0, service.mine(outsider).size());

        service.resolve(projectId, colleague, ((Number) todo.get(0).get("id")).longValue(), "可以，我们周三面谈。");
        rows = messages(client);
        assertEquals("LAWYER", rows.get(2).get("role"));
        assertEquals("合成律师", rows.get(2).get("authorName"), "signed with the assistant's lawyer name (dev-board#2142)");
        assertEquals("可以，我们周三面谈。", rows.get(2).get("text"));
        assertEquals("DONE", service.escalations(projectId, lawyer).get(0).get("status"));
        assertEquals(0, service.mine(colleague).size());
    }

    @Test
    void aClientCanAskForTheLawyerUnderAnyAnswerOnce() {
        service.publish(projectId, lawyer, publishBody("x"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        answers("最长六个月。");
        service.ask(client, "试用期最长多久？", null);
        long answerId = ((Number) messages(client).get(1).get("id")).longValue();
        service.requestLawyer(client, answerId);
        service.requestLawyer(client, answerId);
        assertEquals(1, service.escalations(projectId, lawyer).size());
        assertEquals("ASKED_FOR_LAWYER", service.escalations(projectId, lawyer).get(0).get("reason"));

        Long other = codes.issueClientCode(projectId, lawyer, "另一合成客户", false).clientUserId();
        assertThrows(IllegalArgumentException.class, () -> service.requestLawyer(other, answerId));
        assertEquals(List.of(), messages(other), "a client sees only their own conversation");
    }

    @Test
    void lawyerAndClientRoutesRefuseTheOtherSide() {
        service.publish(projectId, lawyer, publishBody("x"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        assertThrows(ClientAgentService.Forbidden.class, () -> service.get(projectId, client));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.publish(projectId, client, publishBody("x")));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.escalations(projectId, client));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.mine(client));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.get(projectId, outsider));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.publish(otherProjectId, colleague, publishBody("x")));

        assertEquals("ACTION_NOT_ALLOWED", assertThrows(ClientAgentService.ClientDenied.class, () -> service.portal(lawyer)).reason());
        assertEquals("ACTION_NOT_ALLOWED", assertThrows(ClientAgentService.ClientDenied.class, () -> service.ask(colleague, "q", null)).reason());
    }

    @Test
    void onlyALiveNamedCodeMayUseTheAgent() {
        service.publish(projectId, lawyer, publishBody("x"));
        Long generic = codes.issueClientCode(projectId, lawyer, null, false).clientUserId();
        assertEquals("GENERIC_CODE", assertThrows(ClientAgentService.ClientDenied.class, () -> service.portal(generic)).reason());

        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        invitationRows.findAll().stream().filter(i -> client.equals(i.getRelatedUserId())).forEach(i -> {
            i.setExpiresAt(LocalDateTime.now().minusDays(1)); invitationRows.saveAndFlush(i);
        });
        assertEquals("CODE_INACTIVE", assertThrows(ClientAgentService.ClientDenied.class, () -> service.ask(client, "q", null)).reason());
    }

    @Test
    void aPausedOrMissingAgentTakesNoQuestions() {
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        assertEquals(false, service.portal(client).get("available"));
        service.publish(projectId, lawyer, publishBody("x"));
        service.setStatus(projectId, lawyer, "PAUSED");
        assertEquals(false, service.portal(client).get("available"));
        assertThrows(IllegalArgumentException.class, () -> service.ask(client, "q", null));
        service.setStatus(projectId, colleague, "ACTIVE");
        assertEquals(true, service.portal(client).get("available"));
        service.delete(projectId, lawyer);
        assertEquals(false, service.get(projectId, lawyer).get("exists"));
    }

    @Test
    void aModelOrAccountFailureHandsTheQuestionToTheLawyer() {
        service.publish(projectId, lawyer, publishBody("x"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new com.checkba.service.account.AccountException(com.checkba.service.account.AccountException.Kind.CONFLICT, "no key"));
        service.ask(client, "试用期最长多久？", null);
        assertEquals("ESCALATED", messages(client).get(1).get("outcome"));
        assertEquals("UNAVAILABLE", service.escalations(projectId, lawyer).get(0).get("reason"));
    }

    @Test
    void whenThePublisherLeavesTheCaseNobodyIsBilled() {
        service.publish(projectId, colleague, publishBody("x"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        projectMembers.findByProjectIdAndUserId(projectId, colleague).ifPresent(projectMembers::delete);
        service.ask(client, "试用期最长多久？", null);
        verify(runner, never()).answer(any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals("ESCALATED", messages(client).get(1).get("outcome"));
    }

    @Test
    void questionsAreRateLimitedPerClient() {
        service.publish(projectId, lawyer, publishBody("x"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        answers("好的");
        for (int i = 0; i < ClientAgentService.CLIENT_PER_10_MIN; i++) service.ask(client, "问题" + i, null);
        assertThrows(ClientAgentService.Limited.class, () -> service.ask(client, "再问", null));
        assertThrows(IllegalArgumentException.class, () -> service.ask(client, "长".repeat(ClientAgentService.MAX_QUESTION_CHARS + 1), null));
    }

    /** Many clients asking at the same moment: the assistant's daily number of answers is still kept. */
    @Test
    void theDailyNumberOfAnswersHoldsWhenManyClientsAskTogether() throws Exception {
        service.publish(projectId, lawyer, publishBody("x"));
        Long agentId = ((Number) service.get(projectId, lawyer).get("agentId")).longValue();
        List<Long> clients = new ArrayList<>();
        for (int i = 0; i < 30; i++) clients.add(codes.issueClientCode(projectId, lawyer, "合成客户" + i, false).clientUserId());
        List<com.checkba.model.entity.ClientAgentMessage> earlier = new ArrayList<>();
        for (int i = 0; i < ClientAgentService.AGENT_PER_DAY - 10; i++) {
            var m = new com.checkba.model.entity.ClientAgentMessage();
            m.setAgentId(agentId); m.setProjectId(projectId); m.setClientUserId(lawyer); m.setRole("AI");
            m.setText("x"); m.setStatus("done"); m.setCreatedAt(java.time.Instant.now());
            earlier.add(m);
        }
        messageRows.saveAllAndFlush(earlier);
        var answered = new java.util.concurrent.atomic.AtomicInteger();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            answered.incrementAndGet();
            return new ClientAgentPolicy.Result(ClientAgentPolicy.Outcome.ANSWERED, "好的", null, "", List.of());
        });
        var answering = java.util.concurrent.Executors.newFixedThreadPool(4); // answers run on their own threads, as in the product
        ReflectionTestUtils.setField(service, "executor", answering);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(clients.size());
        try {
            var start = new java.util.concurrent.CyclicBarrier(clients.size());
            List<java.util.concurrent.Future<?>> asked = new ArrayList<>();
            for (Long client : clients) asked.add(pool.submit(() -> { start.await(); return service.ask(client, "问题", null); }));
            for (var a : asked) a.get(60, java.util.concurrent.TimeUnit.SECONDS);
            answering.shutdown();
            assertTrue(answering.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            answering.shutdownNow();
        }
        assertEquals(10, answered.get());
    }

    @Test
    void publishingIsCapped() {
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i <= ClientAgentKnowledge.MAX_DOCS; i++) many.add(Map.of("path", "n" + i + ".md", "content", "x"));
        assertThrows(IllegalArgumentException.class, () -> service.publish(projectId, lawyer, Map.of("definition", Map.of(), "docs", many)));
        String big = "x".repeat(ClientAgentKnowledge.MAX_TOTAL_CHARS / 2 + 1);
        assertThrows(IllegalArgumentException.class, () -> service.publish(projectId, lawyer, Map.of("definition", Map.of(),
                "docs", List.of(Map.of("path", "a.md", "content", big), Map.of("path", "b.md", "content", big)))));
        // A republish replaces the snapshot and bumps the version.
        service.publish(projectId, lawyer, publishBody("a", "b"));
        Map<String, Object> v = service.publish(projectId, lawyer, publishBody("a"));
        assertEquals(2, v.get("version"));
        assertEquals(1, v.get("docCount"));
    }

    @Autowired com.checkba.repository.ClientAgentMessageRepository messageRows;
    @Autowired com.checkba.repository.ClientAgentRepository agentRows;
    @Autowired com.checkba.repository.ClientAgentDocRepository docRows;

    /** dev-board#2000 (R2): case server blocks AI Memory on publish and drops any legacy AI Memory rows at runtime load. */
    @Test
    void caseServerBlocksAiMemoryOnPublishAndRuntimeLoad() {
        Map<String, Object> crafted = Map.of(
                "definition", Map.of("name", "合成问答助手", "lawyerName", "合成律师",
                        "folders", List.of("AI Memory", "ai memory/sub", "客户须知")),
                "docs", List.of(
                        Map.of("path", "AI Memory/remember.md", "content", "团队内部报价底线"),
                        Map.of("path", "ai memory/sub/rules.md", "content", "团队内部审查规矩"),
                        Map.of("path", "foo/../AI Memory/bypass.md", "content", "绕过路径"),
                        Map.of("path", "AI Memory\\win.md", "content", "反斜杠路径"),
                        Map.of("path", "客户须知/n0.md", "content", "# 试用期\n最长六个月")));
        Map<String, Object> view = service.publish(projectId, lawyer, crafted);
        assertEquals(1, view.get("docCount"), "only non-AI-Memory docs are stored");
        @SuppressWarnings("unchecked")
        Map<String, Object> def = (Map<String, Object>) view.get("definition");
        assertEquals(List.of("客户须知"), def.get("folders"), "AI Memory folders are stripped from definition");

        // Simulate a legacy row stored before this fix: runtime load must still exclude AI Memory before asking the model.
        var agent = agentRows.findByProjectId(projectId).orElseThrow();
        var legacy = new com.checkba.model.entity.ClientAgentDoc();
        legacy.setAgentId(agent.getId());
        legacy.setPath("AI Memory/legacy-rule.md");
        legacy.setContent("内部秘密规则：不能告诉客户");
        docRows.saveAndFlush(legacy);

        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.OUT_OF_SCOPE, "资料未涉及"));
        service.ask(client, "你们内部秘密规则是什么？", "k-mem-1");

        verify(runner).answer(eq(lawyer), any(),
                argThat(k -> k.chunkCount() == 1 && k.search("内部秘密规则").isEmpty()),
                argThat(outline -> outline.stream().noneMatch(t -> t.contains("legacy-rule"))),
                any(), eq("你们内部秘密规则是什么？"), any(), any());
    }

    /** Puts a note straight into the stored snapshot, as an earlier version may have left it. */
    void storedNote(String path, String content) {
        var row = new com.checkba.model.entity.ClientAgentDoc();
        row.setAgentId(agentRows.findByProjectId(projectId).orElseThrow().getId());
        row.setPath(path);
        row.setContent(content);
        docRows.saveAndFlush(row);
    }

    static final List<String> OTHER_NOTES = List.of("AI Memory/a.md", "ai memory/sub/b.md", " AI Memory /c.md", "团队空间/AI Memory/d.md",
            "团队空间/二组/Ai Memory/sub/e.md", "团队空间\\AI Memory\\f.md", "AI Memory 1/g.md", "团队空间/ai memory 12/h.md");
    /** Ordinary folders with a similar name, and a single note with that name, are the lawyer's to choose. */
    static final List<String> CHOSEN_NOTES = List.of("AI Memory 芯片采购/a.md", "AI_Memory/b.md", "AI-Memory/c.md", "AI  Memory/d.md", "ＡＩ Memory/e.md",
            "AI Memory 2026/f.md", "AI Memory copy/g.md", "团队规矩/h.md", "AI Memory.md", "团队空间/AI Memory.md");

    @Test
    void answersUseOnlyTheChosenNotesWhereverAFolderIs() {
        service.publish(projectId, lawyer, publishBody("# 试用期\n最长六个月"));
        for (String path : OTHER_NOTES) storedNote(path, "合成其他条目");
        for (String path : CHOSEN_NOTES) storedNote(path, "合成选定条目");
        long rows = docRows.count();

        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        answers("最长六个月。", "客户须知/n0.md");
        service.ask(client, "试用期最长多久？", null);

        var knowledge = org.mockito.ArgumentCaptor.forClass(ClientAgentKnowledge.class);
        verify(runner).answer(eq(lawyer), any(), knowledge.capture(), any(), any(), any(), any(), any());
        Set<String> used = new TreeSet<>();
        knowledge.getValue().search("合成条目").forEach(h -> used.add(h.chunk().text()));
        assertTrue(used.stream().noneMatch(t -> t.contains("其他")), used.toString());
        assertEquals(1 + CHOSEN_NOTES.size(), knowledge.getValue().chunkCount());
        assertFalse(knowledge.getValue().search("试用期").isEmpty());
        assertEquals("ANSWERED", messages(client).get(1).get("outcome"));
        assertEquals("ACTIVE", service.get(projectId, lawyer).get("status"));
        assertEquals(rows, docRows.count(), "answering leaves what the lawyer published as it is");
    }

    @Test
    void publishingKeepsOnlyTheChosenNotesWhereverAFolderIs() {
        List<Map<String, Object>> docs = new ArrayList<>();
        for (String path : OTHER_NOTES) docs.add(Map.of("path", path, "content", "合成其他条目"));
        for (String path : CHOSEN_NOTES) docs.add(Map.of("path", path, "content", "合成选定条目"));
        service.publish(projectId, lawyer, Map.of("definition", Map.of("name", "助手", "folders", List.of("团队空间")), "docs", docs));
        Long id = agentRows.findByProjectId(projectId).orElseThrow().getId();
        assertEquals(new TreeSet<>(CHOSEN_NOTES), new TreeSet<>(docRows.findByAgentIdOrderByPathAsc(id).stream()
                .map(com.checkba.model.entity.ClientAgentDoc::getPath).toList()));
    }

    @Test
    void aClientNeverSeesTheLawyersPhoneOrEmailInAReply() {
        // dev-board#2142: no lawyer name on the assistant + a website-bridged lawyer whose display name is a masked phone.
        Long bridged = user("138****8000", "USER");
        addMember(projectId, bridged, "PARTICIPANT");
        Map<String, Object> body = Map.of("definition", Map.of("name", "合成问答助手", "greeting", "你好", "folders", List.of("客户须知")),
                "docs", List.of(Map.of("path", "客户须知/n0.md", "content", "a")));
        service.publish(projectId, lawyer, body);
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        assertEquals("", service.portal(client).get("lawyerSignature"));
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.OUT_OF_SCOPE, ""));
        service.ask(client, "问题一", null);
        service.ask(client, "问题二", null);
        List<Map<String, Object>> todo = service.escalations(projectId, lawyer);

        service.resolve(projectId, bridged, ((Number) todo.get(1).get("id")).longValue(), "回复一");
        assertEquals("", messages(client).get(4).get("authorName"), "masked phone is not a name: neutral signature");
        service.resolve(projectId, colleague, ((Number) todo.get(0).get("id")).longValue(), "回复二");
        assertEquals("合成同事", messages(client).get(5).get("authorName"), "a real display name is fine");

        // Rows stored before the fix carry the phone: blanked when read.
        var old = messageRows.findAll().stream().filter(m -> "回复二".equals(m.getText())).findFirst().orElseThrow();
        old.setAuthorName("138****8000"); messageRows.saveAndFlush(old);
        assertEquals("", messages(client).get(5).get("authorName"));
        assertTrue(messages(client).stream().noneMatch(m -> String.valueOf(m.get("authorName")).contains("8000")));
    }

    @Test
    void contactDetailsAreNotNames() {
        for (String v : List.of("138****8000", "13800138000", "+86 138 0013 8000", "lawyer@example.com", "***-***-1234",
                "\uFF11\uFF13\uFF18\uFF10\uFF10\uFF10\uFF10\uFF11\uFF12\uFF13\uFF14",
                "\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669",
                "\u06F0\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6\u06F7\u06F8\u06F9",
                "\u0966\u0967\u0968\u0969\u096A\u096B\u096C\u096D\u096E\u096F",
                "\u0E51\u0E52\u0E53\u0E54\u0E55\u0E56\u0E57\u0E58",
                "138\u30000000\u30001234", "13800001234\u0085"))
            assertTrue(com.checkba.service.ContactDetails.looksLike(v), v);
        for (String v : List.of("", "  \u0085", "陆律师", "QA 律师", "Jane Doe", "Room 101", "Lawyer 2"))
            assertFalse(com.checkba.service.ContactDetails.looksLike(v), v);
    }

    Long user(String name, String role) {
        User u = new User(); u.setUsername("agent-test-" + UUID.randomUUID()); u.setPassword("not-a-credential");
        u.setDisplayName(name); u.setRole(role); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    long project(String name) {
        Project p = new Project(); p.setName(name); p.setProjectType("TEST"); p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的"); p.setUserId(lawyer);
        return projects.saveAndFlush(p).getId();
    }

    void addMember(long project, Long user, String role) {
        var m = new com.checkba.model.entity.ProjectMember(); m.setProjectId(project); m.setUserId(user); m.setRole(role);
        projectMembers.saveAndFlush(m);
    }

    @Test
    void aFailedAnswerIsLoggedWithoutItsMessage() {
        service.publish(projectId, lawyer, publishBody("# 试用期"));
        Long client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        when(runner.answer(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException(com.checkba.util.CapturedLogs.MARK));
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            service.ask(client, "试用期最长多久？", null);
            logs.assertClean("IllegalStateException");
        }
    }
}
