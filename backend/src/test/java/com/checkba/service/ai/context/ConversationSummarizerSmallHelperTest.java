// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.context;

import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationSummarizerSmallHelperTest {
    private ConversationSummarizer answering(String answer) {
        var factory = mock(ChatModelFactory.class);
        ChatLanguageModel model = history -> Response.from(AiMessage.from(answer));
        // Both paths return the same answer: these tests must fail on the limit, not on a missing mock.
        when(factory.getSmallHelperModel()).thenReturn(model);
        when(factory.getAuxChatModel()).thenReturn(model);
        return new ConversationSummarizer(factory, new LegalInfoProtector(), mock(TokenUsageService.class));
    }

    @Test
    void quickBodyIsLimitedAtASentenceAndAppendicesAndFullSummaryStayIntact() {
        String answer = "已核对合同。" + "需要继续审阅".repeat(100);
        var summarizer = answering(answer);
        String dates = java.util.stream.IntStream.rangeClosed(1, 12).mapToObj(day -> "2027年1月" + day + "日")
                .collect(java.util.stream.Collectors.joining("、"));
        List<ChatMessage> messages = List.of(UserMessage.from("按《民法典》第五百条，于2026年12月27日支付100万元。" + dates));
        String quick = summarizer.generateQuickSummary(messages);
        assertEquals("已核对合同。", quick.split("\n", 2)[0]);
        assertTrue(quick.contains("【法律引用】《民法典》第五百条"), quick);
        assertTrue(quick.contains("【金额】100万元"), quick);
        assertTrue(quick.contains("【日期】2026年12月27日"), quick);
        assertTrue(quick.contains("2027年1月12日"), quick);
        assertTrue(quick.length() > 100, "the appended facts are outside the body limit");
        assertEquals(answer, summarizer.generateSummary(messages).getSummaryText(), "full summary has no programmatic cap");
        assertEquals(answer, summarizer.generateEpisode(messages, "c", 1L).getSummaryResult().getSummaryText());
    }

    @Test
    void quickLimitNeverSplitsFactsAtAnyPosition() {
        for (String fact : List.of("2026年12月27日", "2026 年 12 月 27 日", "2026-12-27", "2026/12/27", "2026.12.27",
                "December 27, 2026", "27 December 2026", "二〇二六年十二月二十七日",
                "1,234,567.89万元", "人民币 123456.78元", "$1,234.56", "EUR 1,234.56", "1234567890", "12.75%",
                "《中华人民共和国民法典》第五百零九条", "《民法典》第509条", "《民法典》 第 509 条",
                "第509条", "第五百零九条第二款", "第 510 条之一第一款第（三）项", "《民法典》第563条第1款第4项")) {
            for (int inside = 1; inside < fact.length(); inside++) {
                String prefix = "待".repeat(100 - inside);
                String answer = prefix + fact + "后续内容".repeat(30);
                String quick = answering(answer).generateQuickSummary(List.of(UserMessage.from("审查合同")));
                assertEquals(prefix, quick, fact + " cut at " + inside);
            }
        }
    }

    @Test
    void longQuickAnswerIsBoundedEvenWithoutSentencesAndCountsUnicodeCharacters() {
        String answer = "😀".repeat(101);
        String quick = answering(answer).generateQuickSummary(List.of(UserMessage.from("审查合同")));
        assertEquals("😀".repeat(100), quick);
        assertEquals("短摘要。", answering("短摘要。").generateQuickSummary(List.of(UserMessage.from("审查合同"))));
    }
}
