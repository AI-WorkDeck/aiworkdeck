// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.*;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#2793: a branch and the "before rollback" archive copy the old messages under new, higher ids. They must
 * not pass for messages written after the lawyer took the AI's changes back. Real fork, real H2; only the model is a stub.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:chat-suggestion-fork-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ChatSuggestionForkTest {
    @Autowired private ProjectAiMessageRepository rows;
    @Autowired private ChatSuggestionRepository suggestions;
    private ProjectAiMessageService messages;
    private ChatSuggestionService service;
    private final List<String> sent = new ArrayList<>();

    @BeforeEach void setup() {
        messages = spy(new ProjectAiMessageService(rows, new ConversationIssuanceService(false, false),
                mock(AgentRunRecordRepository.class), mock(UserRepository.class)));
        doReturn(true).when(messages).canUseConversation(anyString(), eq(7L));
        AgentRunStateService runs = mock(AgentRunStateService.class);
        when(runs.statusName(anyString())).thenReturn("FINISHED");
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.suggestionModelId(any(), any())).thenReturn("m");
        when(models.resolveEffectiveModelId("m")).thenReturn("m");
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(models.getChatModel(eq("m"), any(), eq(256))).thenReturn(model);
        when(model.generate(any(ChatMessage[].class))).thenAnswer(inv -> {
            sent.add(Arrays.toString(inv.getArguments()));
            return Response.from(AiMessage.from("请逐条列出修改建议。"));
        });
        service = new ChatSuggestionService(messages, runs, models, mock(TokenUsageService.class), suggestions,
                mock(AgentInboxItemRepository.class));
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(1L, 7L)).thenReturn(true);
        service.setMembers(members);
        LocalDateTime before = LocalDateTime.now().minusMinutes(10);
        say("c", "USER", "把违约金改成每日0.1%", before);
        say("c", "ASSISTANT", "已把违约金由每日0.05%改为0.1%。", before.plusMinutes(1));
    }

    private ProjectAiMessage say(String conversation, String role, String text, LocalDateTime at) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(1L); m.setUserId(7L); m.setConversationId(conversation);
        m.setRole(role); m.setContent(text); m.setCreatedAt(at);
        return rows.saveAndFlush(m);
    }

    /** Right after the withdrawal nothing; after one new turn a suggestion that never saw the withdrawn text. */
    private void copiedConversationIsHeldToTheWithdrawal(String copy) {
        assertNull(service.suggest(7L, copy, "m"), "every message here is a copy of one from before the withdrawal");
        assertEquals(List.of(), sent, "no model call either");
        say(copy, "USER", "按合同算一下违约金", LocalDateTime.now().plusSeconds(1));
        say(copy, "ASSISTANT", "按合同现有比例计算如下。", LocalDateTime.now().plusSeconds(2));
        assertNotNull(service.suggest(7L, copy, "m"));
        assertEquals(1, sent.size());
        assertFalse(sent.get(0).contains("0.1%"), sent.get(0));
        assertTrue(sent.get(0).contains("按合同算一下违约金"), sent.get(0));
    }

    @Test void aBranchMadeAfterTheWithdrawal() {
        Long answer = rows.findByConversationIdOrderByCreatedAtAsc("c").get(1).getId();
        service.withdraw(7L, "c");
        copiedConversationIsHeldToTheWithdrawal(messages.forkFromMessage("c", 7L, answer, null));
    }

    @Test void theArchiveKeptBeforeARollback() {
        Long question = rows.findByConversationIdOrderByCreatedAtAsc("c").get(0).getId();
        service.withdraw(7L, "c");
        copiedConversationIsHeldToTheWithdrawal(messages.rollbackWithArchive("c", question, null, 7L));
    }

    /** Nothing open (after a restart, after New chat): the matter is marked, and the old conversation is held to it. */
    @Test void aWithdrawalReportedForTheMatterOnly() {
        service.withdrawMatter(7L, 1L);
        copiedConversationIsHeldToTheWithdrawal("c");
    }
}
