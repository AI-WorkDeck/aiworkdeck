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
        var user = new ProjectAiMessage(); user.setId(9L); user.setRole("USER"); user.setProjectId(1L); user.setContent(question);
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
    /** Real-model run: 8 of 8 English questions got a Chinese suggestion. */
    @Test void suggestionIsInTheLanguageOfTheQuestion() {
        turn("When is the hearing?", "The hearing is on December 25.", "把12月25日开庭的材料整理出来");
        assertNull(service.suggest(7L, "c", "chosen"));
        assertTrue(systemSent().contains("Write it in English;"));
        turn("When is the hearing?", "The hearing is on December 25.", "List the evidence for the hearing in 衡川重工诉沐禾贸易");
        assertNotNull(service.suggest(7L, "c", "chosen"));
        turn("哪天开庭？", "12月25日开庭。", "List the evidence");
        assertNull(service.suggest(7L, "c", "chosen"));
        assertTrue(systemSent().contains("Write it in Simplified Chinese;"));
        com.checkba.service.AppLanguageScope.run("de-DE", () -> {
            turn("Wann ist die Verhandlung?", "Am 25.", "Liste die Beweise auf");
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
}
