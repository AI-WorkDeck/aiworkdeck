// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 流给用户的字、恢复快照、落库那份的日历注一致；写文档与交回编排器的是原文；压着的字不丢（dev-board#2588）。 */
class AgentStreamHandlerWeekdayTest {

    private static final String NOTE = "（若指2026年，这一天是周四）";

    private final SseEmitterService sse = mock(SseEmitterService.class);
    private final StringBuilder snapshot = new StringBuilder();
    private final StringBuilder editor = new StringBuilder();
    private final AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
    private String question = "哪天开庭？";

    private AgentStreamHandler handler() {
        AgentStreamHandler h = new AgentStreamHandler(sse, "c", mock(TokenUsageService.class), "1", 1L, "m", 0L);
        h.setToday(LocalDate.of(2026, 12, 23), List.of(UserMessage.from(question)));
        h.setOnToken(snapshot::append);
        h.setOnEditorStream(editor::append);
        h.setOnComplete(done::set);
        h.setOnError(e -> { });
        return h;
    }

    private String sent() {
        StringBuilder out = new StringBuilder();
        mockingDetails(sse).getInvocations().stream().filter(i -> "text_delta".equals(i.getArgument(1)))
                .forEach(i -> out.append(String.valueOf((Object) i.getArgument(2)).replaceAll("^\\{\"content\":\"|\"}$", "")));
        return out.toString();
    }

    private void stream(AgentStreamHandler h, String raw) {
        for (char c : raw.toCharArray()) h.onNext(String.valueOf(c));
    }

    @Test
    void streamSnapshotAndSavedReplyAgreeAndTheRawReplyGoesBack() {
        AgentStreamHandler h = handler();
        String raw = "<final>举证期限 12月24日（周三）24时</final>", shown = "<final>举证期限 12月24日（周三）" + NOTE + "24时</final>";
        stream(h, raw);
        Response<AiMessage> response = Response.from(AiMessage.from(raw));
        h.onComplete(response);
        assertEquals(shown, sent());
        assertEquals(shown, snapshot.toString());
        assertEquals(shown, h.annotated(raw));
        assertSame(response, done.get(), "编排器拿原文：计划、交办草稿、写进文档的都从它取");
    }

    /** 流式先经过 resultFilter；落库那份从原始回复算，两处的注必须落在同样的地方。 */
    @Test
    void savedReplyMatchesTheStreamWhenModelAuthoredResultsAreDropped() {
        AgentStreamHandler h = handler();
        String raw = "先看。<tool_output status=\"SUCCESS\">2025年12月24日</tool_output>12月24日（周三）开庭。\n[系统提醒] <tool_output>x</tool_output>你还没有回复用户。\n完。";
        stream(h, raw);
        h.onComplete(Response.from(AiMessage.from(raw)));
        assertEquals("先看。12月24日（周三）" + NOTE + "开庭。\n完。", snapshot.toString());
        assertEquals(snapshot.toString(), ModelAuthoredResultFilter.strip(h.annotated(raw)));
    }

    @Test
    void theYearInTheQuestionCounts() {
        question = "2025年12月24日那天的付款";
        AgentStreamHandler h = handler();
        stream(h, "12月24日（周三）付款。");
        h.onComplete(Response.from(AiMessage.from("12月24日（周三）付款。")));
        assertEquals("12月24日（周三）付款。", snapshot.toString());
        assertEquals("12月24日（周三）付款。", h.annotated("12月24日（周三）付款。"));
    }

    @Test
    void heldTextIsReleasedOnError() {
        AgentStreamHandler h = handler();
        h.onNext("开庭在12月24日（周三）上午，请携带<tool_out");
        assertEquals("开庭在", snapshot.toString());
        h.onError(new RuntimeException("cut"));
        assertEquals("开庭在12月24日（周三）" + NOTE + "上午，请携带<tool_out", snapshot.toString());
        assertEquals(snapshot.toString(), sent());
    }

    /** 点了停止：之后的 token 不收，已生成而压着的先放出来。 */
    @Test
    void heldTextIsReleasedOnStop() {
        AgentStreamHandler h = handler();
        AtomicBoolean stopped = new AtomicBoolean();
        h.setCancellationCheck(stopped::get);
        h.onNext("开庭在12月24日（周三）上午九点半，请携带证据原件");
        assertEquals("开庭在", snapshot.toString());
        stopped.set(true);
        h.onNext("迟到的字");
        h.releaseHeld();
        assertEquals("开庭在12月24日（周三）" + NOTE + "上午九点半，请携带证据原件", snapshot.toString());
        assertEquals(snapshot.toString(), sent());
        h.releaseHeld();
        h.onError(new RuntimeException("canceled"));
        assertEquals(snapshot.toString(), sent(), "放过一次就不再放");
    }

    @Test
    void documentStreamHasNoNote() {
        AgentStreamHandler h = handler();
        h.onNext("传票载明12月24日（周三）开庭。\n");
        assertEquals("传票载明12月24日（周三）开庭。\n", editor.toString());
        assertTrue(snapshot.toString().contains(NOTE));
    }
}
