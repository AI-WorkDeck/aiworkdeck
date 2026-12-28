// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.ai.keep.KeptForms;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 记下的写法：恢复快照、写进文档的字和交回编排器的回答是同一份，最后几个字不丢。 */
class AgentStreamHandlerKeptFormsTest {

    private final StringBuilder shown = new StringBuilder();
    private final AtomicReference<AiMessage> done = new AtomicReference<>();

    private void answer(KeptForms forms, AiMessage whole, String... pieces) {
        AgentStreamHandler h = new AgentStreamHandler(mock(SseEmitterService.class), "kept", mock(TokenUsageService.class), "1", 1L, "m", 0L);
        h.setKeptForms(forms);
        h.setOnToken(shown::append);
        h.setOnComplete(r -> done.set(r.content()));
        for (String p : pieces) h.onNext(p);
        h.onComplete(new Response<>(whole));
    }

    private static KeptForms forms() {
        return KeptForms.of(List.of("用“贵公司”，不用“贵司”"), List.of("写函"));
    }

    @Test
    void whatIsShownIsWhatIsKept() {
        answer(forms(), AiMessage.from("请贵司付款，贵司"), "请贵", "司付款，", "贵", "司");
        assertEquals("请贵公司付款，贵公司", shown.toString());
        assertEquals("请贵公司付款，贵公司", done.get().text());
    }

    @Test
    void toolCallsStayWithTheMessage() {
        ToolExecutionRequest call = ToolExecutionRequest.builder().id("1").name("doc_read").arguments("{}").build();
        answer(forms(), AiMessage.from("先看贵司来函", List.of(call)), "先看贵司来函");
        assertEquals("先看贵公司来函", done.get().text());
        assertEquals(List.of(call), done.get().toolExecutionRequests());
    }

    @Test
    void withNothingKeptNothingChanges() {
        AiMessage whole = AiMessage.from("请贵司付款，贵");
        answer(KeptForms.NONE, whole, "请贵司", "付款，贵");
        assertEquals("请贵司付款，贵", shown.toString());
        assertSame(whole, done.get());
    }
}
