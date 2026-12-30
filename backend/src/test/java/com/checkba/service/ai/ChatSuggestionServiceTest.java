// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectAiMessageService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ChatSuggestionServiceTest {
    ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
    AgentRunStateService runs = mock(AgentRunStateService.class);
    ChatModelFactory models = mock(ChatModelFactory.class);
    TokenUsageService usage = mock(TokenUsageService.class);
    ChatSuggestionRepository repo = mock(ChatSuggestionRepository.class);
    AgentInboxItemRepository inbox = mock(AgentInboxItemRepository.class);
    ChatLanguageModel model = mock(ChatLanguageModel.class);
    ChatSuggestionService service = new ChatSuggestionService(messages, runs, models, usage, repo, inbox);
    ProjectAiMessage assistant;
    @BeforeEach void setup() {
        when(messages.canUseConversation("c", 7L)).thenReturn(true);
        when(runs.statusName("c")).thenReturn("FINISHED");
        assistant = new ProjectAiMessage(); assistant.setId(10L); assistant.setRole("ASSISTANT");
        assistant.setProjectId(1L); assistant.setContent("<process>private tool payload</process>已梳理三项风险。");
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt())).thenReturn(List.of(assistant));
        when(runs.turnModel("c")).thenReturn("ran");
        when(models.suggestionModelId("chosen", "ran")).thenReturn("chosen");
        when(models.resolveEffectiveModelId("chosen")).thenReturn("chosen");
        when(models.getChatModel(eq("chosen"), any(Duration.class), eq(256))).thenReturn(model);
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("请逐条列出修改建议。"), new TokenUsage(10, 5)));
    }
    @Test void actualModelSuggestionIsBoundedBilledAndStoredWithoutToolPayloads() {
        var result = service.suggest(7L, "c", "chosen");
        assertEquals("请逐条列出修改建议。", result.text());
        assertEquals(10L, result.sourceMessageId());
        verify(models).getChatModel("chosen", Duration.ofSeconds(15), 256);
        verify(usage).recordUsage(eq(1L), eq(7L), eq("chosen"), any(), eq("c"));
        verify(model).generate(any(dev.langchain4j.data.message.SystemMessage.class), argThat(message ->
                !message.toString().contains("private tool payload") && message.toString().contains("三项风险")));
        verify(repo).save(argThat(item -> item.getUserId().equals(7L) && item.getOutcome().equals("shown")));
        assertNull(PlatformAiUserScope.current());
    }
    private void turn(String question, String answer, String suggestion) {
        var user = new ProjectAiMessage(); user.setId(9L); user.setRole("USER"); user.setProjectId(1L); user.setContent(question); user.setCreatedAt(LocalDateTime.now());
        assistant.setContent(answer);
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt())).thenAnswer(inv -> inv.getArgument(2).equals(1) ? List.of(assistant) : List.of(user, assistant));
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from(suggestion)));
    }
    private String systemSent() {
        return mockingDetails(model).getInvocations().stream().flatMap(i -> Arrays.stream(i.getArguments())).filter(m -> m instanceof dev.langchain4j.data.message.SystemMessage)
                .map(m -> ((dev.langchain4j.data.message.SystemMessage) m).text()).reduce((a, b) -> b).orElseThrow();
    }
    /** dev-board#2588: a suggestion names the matter, never the day; the prompt gives neither a calendar nor an example date. */
    @Test void aSuggestionThatNamesADayIsDropped() {
        turn("哪天开庭？", "12月25日（周五）开庭。", "把12月25日开庭的材料整理出来");
        assertNull(service.suggest(7L, "c", "chosen"));
        String instructions = systemSent();
        assertTrue(instructions.contains("Never write a date, a weekday") && instructions.contains("Never write as the assistant"), instructions);
        assertFalse(java.util.regex.Pattern.compile("\\d{1,2}月|\\d{4}|(?:January|December)|违约金|Current time").matcher(instructions).find(), instructions);
        turn("哪天开庭？", "12月25日（周五）开庭。", "明天开庭的材料都准备好了吗？");
        assertNull(service.suggest(7L, "c", "chosen"));
        turn("When is the hearing?", "December 25.", "Prepare for Friday's hearing");
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(repo, never()).save(any());
        turn("哪天开庭？", "12月25日（周五）开庭。", "把开庭要用的材料清单列出来");
        assertEquals("把开庭要用的材料清单列出来", service.suggest(7L, "c", "chosen").text());
    }
    /** dev-board#2821: these four were shown to users; no such person, company or case existed. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "根据王先生案卷宗，整理关键事实和争议焦点",
            "Summarize the key issues in the Chen v. Riverstone matter",
            "收到。请就信邦智能IPO问询函回复，先整理核心结论摘要，再附详细分析依据。",
            "结论：请根据《刑事审判排期表》准备张三案开庭材料清单。"})
    void inventedNamesAreDropped(String invented) {
        boolean english = invented.startsWith("Sum");
        turn(english ? "Remember: I like conclusions first" : "记住：我习惯先看结论再看依据", english ? "Noted." : "已记住。", invented);
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(repo, never()).save(any());
    }
    @Test void namesFromTheConversationTheMatterItsFilesAndTheOpenDocumentAreKept() {
        turn("整理王先生案", "已整理。", "根据王先生案卷宗整理时间线");
        assertNotNull(service.suggest(7L, "c", "chosen"));
        var projects = mock(ProjectRepository.class); var files = mock(ProjectFileRepository.class);
        var project = new Project(); project.setId(1L); project.setName("张三案");
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(files.findNames(eq(1L), any())).thenReturn(List.of("排期表.xlsx"));
        service.setMatterFacts(projects, files);
        assistant.setConversationId("c");
        when(runs.turnDocument("c")).thenReturn(new AgentRunStateService.TurnDocument("保密协议.docx", "甲方：信邦智能"));
        for (String kept : List.of("准备张三案的开庭材料", "核对排期表.xlsx", "总结保密协议.docx的要点", "列出信邦智能的保密义务")) {
            turn("还有什么要做", "没有了。", kept);
            assertNotNull(service.suggest(7L, "c", "chosen"), kept);
        }
        // a store that cannot be read leaves the conversation as the only evidence
        when(files.findNames(any(), any())).thenThrow(new RuntimeException("db"));
        turn("还有什么要做", "没有了。", "准备张三案的开庭材料");
        assertNull(service.suggest(7L, "c", "chosen"));
    }
    private void marked(long upTo) {
        var mark = new ChatSuggestion(); mark.setSourceMessageId(upTo); mark.setOutcome("withdrawn"); mark.setCreatedAt(LocalDateTime.now().minusMinutes(1));
        when(repo.findFirstByUserIdAndConversationIdAndOutcomeOrderBySourceMessageIdDesc(7L, "project-1", "withdrawn")).thenReturn(Optional.of(mark));
    }
    /** dev-board#2793: rejecting or undoing AI changes voids what was suggested in every conversation of the matter, without a model call. */
    @Test void withdrawingAiChangesVoidsEarlierSuggestionsWithoutAModelCall() {
        when(messages.latestMessageId(1L)).thenReturn(12L);
        service.withdraw(7L, "c");
        verify(repo).save(argThat(m -> m.getOutcome().equals("withdrawn") && m.getConversationId().equals("project-1") && m.getSourceMessageId() == 12L && m.getText() == null));
        marked(12L);
        turn("把违约金改成0.1%", "已改。", "列出修改建议");
        assertNull(service.suggest(7L, "c", "chosen"));
        verifyNoInteractions(model);
        assertThrows(ResponseStatusException.class, () -> service.withdraw(8L, "c"));
    }
    /** Rejected while the answer was still being written: the answer is stored later, but its turn began before. */
    @Test void anAnswerWhoseTurnBeganBeforeTheWithdrawalIsNotBuiltOn() {
        turn("把违约金改成0.1%", "已改为0.1%。", "列出修改建议");
        marked(9L);   // the question is 9, the answer 10
        assertNull(service.suggest(7L, "c", "chosen"));
        verifyNoInteractions(model);
        marked(8L);
        assertNotNull(service.suggest(7L, "c", "chosen"));
    }
    /** After a restart or New chat no conversation is open: the workbench reports the matter. */
    @Test void withoutAnOpenConversationTheMatterIsMarked() {
        when(messages.latestMessageId(1L)).thenReturn(12L);
        assertThrows(ResponseStatusException.class, () -> service.withdrawMatter(7L, 1L));
        var members = mock(com.checkba.service.ProjectMemberService.class); service.setMembers(members);
        assertThrows(ResponseStatusException.class, () -> service.withdrawMatter(7L, 1L));
        assertThrows(ResponseStatusException.class, () -> service.withdrawMatter(null, 1L));
        verify(repo, never()).save(any());
        when(members.hasReadPermission(1L, 7L)).thenReturn(true);
        service.withdrawMatter(7L, 1L);
        verify(repo).save(argThat(m -> m.getOutcome().equals("withdrawn") && m.getConversationId().equals("project-1") && m.getSourceMessageId() == 12L));
        // nothing new since the last mark: repeated undos do not pile up rows
        marked(12L); service.withdrawMatter(7L, 1L); service.withdraw(7L, "c");
        verify(repo, times(1)).save(any());
        verifyNoInteractions(model);
    }
    @Test void theEndpointTakesAConversationOrAMatter() {
        var target = mock(ChatSuggestionService.class);
        var controller = new com.checkba.controller.ai.ChatSuggestionController(target);
        controller.withdrawn(new com.checkba.controller.ai.ChatSuggestionController.Request(null, null, null, 1L), null);
        verify(target).withdrawMatter(any(), eq(1L));
        controller.withdrawn(new com.checkba.controller.ai.ChatSuggestionController.Request("c", null, null, null), null);
        verify(target).withdraw(any(), eq("c"));
        verifyNoMoreInteractions(target);
    }
    @Test void aWithdrawalDuringGenerationDropsTheResult() {
        var mark = new ChatSuggestion(); mark.setSourceMessageId(10L); mark.setCreatedAt(LocalDateTime.now());
        when(repo.findFirstByUserIdAndConversationIdAndOutcomeOrderBySourceMessageIdDesc(7L, "project-1", "withdrawn"))
                .thenReturn(Optional.empty(), Optional.of(mark));
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(repo, never()).save(any());
    }
    /** The case on the card: 0.05% -> 0.1% by AI, all rejected, next answer uses 0.05%, the chip still said 0.1%. */
    @Test void afterAWithdrawalTheNextSuggestionDoesNotRestOnTheWithdrawnChange() {
        var asked = msg("USER", "把违约金改成每日0.1%"); asked.setId(5L);
        var changed = msg("ASSISTANT", "已把违约金由每日0.05%改为0.1%。"); changed.setId(6L);
        var again = msg("USER", "按合同算一下违约金"); again.setId(9L); again.setCreatedAt(LocalDateTime.now());
        assistant.setContent("按每日0.05%计算；0.1%的修改已被拒绝。"); assistant.setConversationId("c");
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt()))
                .thenAnswer(inv -> inv.getArgument(2).equals(1) ? List.of(assistant) : List.of(asked, changed, again, assistant));
        when(runs.turnDocument("c")).thenReturn(new AgentRunStateService.TurnDocument("合同.docx", "违约金为每日0.05%"));
        marked(6L);
        var old = item(); old.setSourceMessageId(6L); old.setOutcome("accepted"); old.setText("改成新比例后再算一遍");
        when(repo.findTop3ByUserIdAndConversationIdAndOutcomeInOrderByCreatedAtDesc(eq(7L), eq("c"), any())).thenReturn(List.of(old));
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("违约金比例已是0.1%，请重新计算")));
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(model).generate(any(dev.langchain4j.data.message.SystemMessage.class), argThat(m ->
                !m.toString().contains("改为0.1%") && !m.toString().contains("新比例") && m.toString().contains("按合同算一下")));
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("按0.05%列出违约金的计算步骤")));
        assertNotNull(service.suggest(7L, "c", "chosen"));
    }
    /** Real-model run: 8 of 8 English questions got a Chinese suggestion. */
    @Test void suggestionIsInTheLanguageOfTheQuestion() {
        turn("When is the hearing?", "The hearing is on December 25.", "把12月25日开庭的材料整理出来");
        assertNull(service.suggest(7L, "c", "chosen"));
        assertTrue(systemSent().contains("Write it in English;"));
        turn("When is the hearing?", "The hearing in 衡川重工诉沐禾贸易 is on December 25.", "List the evidence for the hearing in 衡川重工诉沐禾贸易");
        assertNotNull(service.suggest(7L, "c", "chosen"));
        turn("哪天开庭？", "12月25日开庭。", "List the evidence");
        assertNull(service.suggest(7L, "c", "chosen"));
        assertTrue(systemSent().contains("Write it in Simplified Chinese;"));
        com.checkba.service.AppLanguageScope.run("de-DE", () -> {
            turn("Wann ist die Verhandlung?", "Am 25. Die Beweise fehlen noch.", "Liste die Beweise auf");
            assertNotNull(service.suggest(7L, "c", "chosen"));
        });
        assertTrue(systemSent().contains("Write it in German;"), systemSent().substring(0, 200));
    }
    @Test void zeroRetentionFollowsTheModelTheServerRecordedForTheTurnNotTheBrowser() {
        when(models.suggestionModelId("auto", "ran")).thenReturn("zdr-helper");
        when(models.resolveEffectiveModelId("zdr-helper")).thenReturn("zdr-helper");
        when(models.resolveEffectiveModelId("auto")).thenReturn("settings-default");
        when(models.getChatModel(any(), any(Duration.class), eq(256))).thenReturn(model);
        assertNotNull(service.suggest(7L, "c", "auto"));
        verify(models).getChatModel("zdr-helper", Duration.ofSeconds(15), 256);
        verify(usage).recordUsage(eq(1L), eq(7L), eq("zdr-helper"), any(), eq("c"));
        verify(models, never()).getChatModel(eq("auto"), any(), any());
    }
    @Test void nothingIsSentWhenNoZeroRetentionRouteCanBeEnsured() {
        when(models.suggestionModelId("auto", "ran")).thenReturn(null);
        when(models.getChatModel(any(), any(Duration.class), eq(256))).thenReturn(model);
        assertNull(service.suggest(7L, "c", "auto"));
        verify(models, never()).getChatModel(any(), any(), any());
        verifyNoInteractions(model, usage);
    }
    /** dev-board#2320: a saved failure notice is not an answer; a suggestion must not be built on it. */
    @Test void savedFailureNoticesAreLeftOut() {
        var marked = new ProjectAiMessage(); marked.setId(8L); marked.setRole("ASSISTANT"); marked.setProjectId(1L);
        marked.setContent("Marked notice text"); marked.setDisplayContent(AiFailureNotices.mark("Marked notice text"));
        var old = new ProjectAiMessage(); old.setId(9L); old.setRole("ASSISTANT"); old.setProjectId(1L);
        old.setContent("Your Credits balance is insufficient. Top up to continue");
        when(messages.listByConversationIdPage(eq("c"), isNull(), eq(6))).thenReturn(List.of(marked, old, assistant));
        when(messages.listByConversationIdPage(eq("c"), isNull(), eq(1))).thenReturn(List.of(assistant));
        assertNotNull(service.suggest(7L, "c", "chosen"));
        verify(model).generate(any(dev.langchain4j.data.message.SystemMessage.class), argThat(message ->
                message.toString().contains("三项风险") && !message.toString().contains("Marked notice") && !message.toString().contains("Top up")));
    }
    @Test void unauthorizedAndRunningOrRecoveryNeverCallModel() {
        assertThrows(ResponseStatusException.class, () -> service.suggest(8L, "c", "chosen"));
        when(runs.statusName("c")).thenReturn("RUNNING", "AWAITING_INPUT", null);
        for (int i=0; i<3; i++) assertNull(service.suggest(7L, "c", "chosen"));
        verifyNoInteractions(models);
    }
    @Test void changedConversationDiscardsLateSuggestion() {
        when(runs.statusName("c")).thenReturn("FINISHED", "RUNNING");
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(repo, never()).save(any());
    }
    @Test void malformedOutputAndNoneDoNotCreateSuggestions() {
        for (String text : List.of("NONE", "<tool>run</tool>", "two\nlines", "x".repeat(241))) {
            when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from(text)));
            assertNull(service.suggest(7L, "c", "chosen"));
        }
        verify(repo, never()).save(any());
    }
    ChatSuggestion item() {
        var item = new ChatSuggestion(); item.setId("s"); item.setUserId(7L); item.setConversationId("c");
        item.setText("请列出建议"); item.setOutcome("shown"); item.setCreatedAt(LocalDateTime.now().minusMinutes(1));
        when(repo.findById("s")).thenReturn(Optional.of(item)); return item;
    }
    @Test void feedbackRequiresDurableReceiptAndDoesNotTrustClientAcceptance() {
        var item = item();
        assertThrows(ResponseStatusException.class, () -> service.feedback(7L,"s","not-received",false));
        assertEquals("shown",item.getOutcome());
        var receipt = new AgentInboxItem(); receipt.setMessage("只列第 3 条"); receipt.setCreatedAt(LocalDateTime.now());
        when(inbox.findByConversationIdAndUserIdAndClientRequestId("c",7L,"received")).thenReturn(Optional.of(receipt));
        service.feedback(7L,"s","received",false);
        assertEquals("edited",item.getOutcome()); assertEquals("只列第 3 条",item.getCorrection());
        service.feedback(7L,"s","received",false);
        verify(repo,times(1)).save(item);
    }
    @Test void acceptedAndDismissedAreDistinctAndCrossUserFeedbackRejected() {
        var item = item();
        assertThrows(ResponseStatusException.class, () -> service.feedback(8L,"s",null,true));
        var receipt = new AgentInboxItem(); receipt.setMessage(item.getText()); receipt.setCreatedAt(LocalDateTime.now());
        when(inbox.findByConversationIdAndUserIdAndClientRequestId("c",7L,"received")).thenReturn(Optional.of(receipt));
        service.feedback(7L,"s","received",false); assertEquals("accepted",item.getOutcome());
        item.setOutcome("shown"); service.feedback(7L,"s",null,true); assertEquals("dismissed",item.getOutcome());
    }
    @Test void duplicateRequestsReuseStoredSuggestionAndFeedbackGuidesNextRequest() {
        var item = item(); item.setSourceMessageId(10L);
        when(repo.findFirstByUserIdAndConversationIdAndSourceMessageIdAndModelIdOrderByCreatedAtDesc(7L,"c",10L,"chosen")).thenReturn(Optional.of(item));
        assertEquals("s",service.suggest(7L,"c","chosen").id()); verifyNoInteractions(model);
        when(repo.findFirstByUserIdAndConversationIdAndSourceMessageIdAndModelIdOrderByCreatedAtDesc(7L,"c",10L,"chosen")).thenReturn(Optional.empty());
        item.setOutcome("edited"); item.setCorrection("只列第 3 条");
        when(repo.findTop3ByUserIdAndConversationIdAndOutcomeInOrderByCreatedAtDesc(eq(7L),eq("c"),any())).thenReturn(List.of(item));
        service.suggest(7L,"c","chosen");
        verify(model).generate(any(dev.langchain4j.data.message.SystemMessage.class), argThat(message -> message.toString().contains("只列第 3 条")));
    }

    @Test void suggestionAfterATurnIsBilledToThatTurn(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var identity = new com.checkba.service.telemetry.InstallIdentityService(dir.toString());
        var field = ChatSuggestionService.class.getDeclaredField("installIdentity");
        field.setAccessible(true);
        field.set(service, identity);
        String[] seen = new String[1];
        when(models.getChatModel(eq("chosen"), any(Duration.class), eq(256))).thenAnswer(inv -> { seen[0] = PlatformTurnScope.current(); return model; });
        service.suggest(7L, "c", "chosen", "0b6c2f1e-1111-4222-8333-944455556666");
        assertEquals(identity.turnTag("c", "0b6c2f1e-1111-4222-8333-944455556666"), seen[0]);
        assertNull(PlatformTurnScope.current());
    }

    private static com.checkba.model.entity.ProjectAiMessage msg(String role, String content) {
        com.checkba.model.entity.ProjectAiMessage m = new com.checkba.model.entity.ProjectAiMessage();
        m.setRole(role);
        m.setContent(content);
        return m;
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("拍摄走查 s1 #9：设好（或取消）交办的这一轮不给下一句建议；别的轮照常")
    void noSuggestionForATurnThatEndsWithAStandingInstruction() {
        String card = "<process name=\"设置交办\"><tool_code>create_assignment({\"title\":\"t\"})</tool_code></process>请确认";
        String answer = "<" + AskUserQuestion.ANSWER_TAG + " id=\"q1\">确认</" + AskUserQuestion.ANSWER_TAG + ">";
        assertTrue(ChatSuggestionService.endsWithAssignment(java.util.List.of(
                msg("USER", "以后新文件来了先出摘要"), msg("ASSISTANT", card), msg("USER", answer), msg("ASSISTANT", "交办已设好：……"))),
                "confirmed through the card");
        assertTrue(ChatSuggestionService.endsWithAssignment(java.util.List.of(
                msg("USER", "x"), msg("ASSISTANT", card), msg("USER", answer.replace("确认", "取消")), msg("ASSISTANT", "好的，没有设置。"))),
                "cancelled on the card");
        assertTrue(ChatSuggestionService.endsWithAssignment(java.util.List.of(msg("USER", "x"),
                msg("ASSISTANT", "<process name=\"设置交办\"><tool_code>create_assignment({})</tool_code></process>交办已设好"))));
        assertFalse(ChatSuggestionService.endsWithAssignment(java.util.List.of(
                msg("USER", "以后新文件来了先出摘要"), msg("ASSISTANT", card), msg("USER", "这份合同有什么风险？"), msg("ASSISTANT", "风险如下……"))),
                "a later ordinary turn gets its suggestion again");
        assertFalse(ChatSuggestionService.endsWithAssignment(java.util.List.of(msg("USER", "x"), msg("ASSISTANT", "回答"))));
        // dev-board#2588: the reply names the assistant it went to
        for (String reply : java.util.List.of("好，已交给小周：新文件摘要。", "Okay, Zhou will take care of it: New file summary.")) {
            assertTrue(ChatSuggestionService.endsWithAssignment(java.util.List.of(msg("USER", "x"), msg("ASSISTANT", reply))), reply);
        }
    }

    private static final String NOTE = "SYNTHETIC-NOTE-3009";
    /** dev-board#3009: a turn that reads a closed note marks the chat first and saves its answer after. */
    private void nextTurnAnswers(java.util.concurrent.atomic.AtomicBoolean marked) {
        marked.set(true);
        assistant.setContent("答：" + NOTE);
    }
    /** The next turn starts right after the last one and saves its answer while this one is being read. */
    @Test void anAnswerSavedWhileTheChatIsReadNeverReachesTheModel() {
        var marked = new java.util.concurrent.atomic.AtomicBoolean();
        when(messages.localOnly("c")).thenAnswer(i -> marked.get());
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt())).thenAnswer(i -> { nextTurnAnswers(marked); return List.of(assistant); });
        assertNull(service.suggest(7L, "c", "chosen"));
        verifyNoInteractions(model);
        verify(repo, never()).save(any());
    }
    /** The suggestion was already being written when the next turn read a closed note: it is not kept. */
    @Test void aSuggestionWrittenWhileTheNextTurnStartsIsDropped() {
        var marked = new java.util.concurrent.atomic.AtomicBoolean();
        when(messages.localOnly("c")).thenAnswer(i -> marked.get());
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenAnswer(i -> {
            marked.set(true);
            return Response.from(AiMessage.from("请逐条列出修改建议。"), new TokenUsage(10, 5));
        });
        assertNull(service.suggest(7L, "c", "chosen"));
        verify(repo, never()).save(any());
    }
    /** Both really run at once, many times, in whatever order the machine gives. */
    @Test void suggestingWhileTheNextTurnRunsNeverSendsItsAnswer() throws Exception {
        var marked = new java.util.concurrent.atomic.AtomicBoolean();
        var store = new java.util.concurrent.CopyOnWriteArrayList<ProjectAiMessage>();
        var sent = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        when(messages.localOnly("c")).thenAnswer(i -> marked.get());
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt())).thenAnswer(i -> List.copyOf(store));
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenAnswer(i -> {
            sent.add(Arrays.toString(i.getArguments()));
            return Response.from(AiMessage.from("请逐条列出修改建议。"), new TokenUsage(10, 5));
        });
        var next = new ProjectAiMessage(); next.setId(11L); next.setRole("ASSISTANT"); next.setProjectId(1L); next.setContent("答：" + NOTE);
        var random = new Random(3009);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 300; round++) {
                marked.set(false); store.clear(); store.add(assistant);
                int early = random.nextInt(400), late = random.nextInt(400);
                var go = new java.util.concurrent.CyclicBarrier(2);
                var suggestion = pool.submit(() -> { go.await(); java.util.concurrent.locks.LockSupport.parkNanos(early * 1000L); return service.suggest(7L, "c", "chosen"); });
                var turn = pool.submit(() -> { go.await(); java.util.concurrent.locks.LockSupport.parkNanos(late * 1000L); marked.set(true); store.add(next); return null; });
                suggestion.get(30, java.util.concurrent.TimeUnit.SECONDS); turn.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally { pool.shutdownNow(); }
        assertTrue(sent.stream().noneMatch(text -> text.contains(NOTE)));
        assertFalse(sent.isEmpty(), "some rounds do ask the model, or this proves nothing");
        assertTrue(sent.size() < 300, "and some are stopped");
    }
}
