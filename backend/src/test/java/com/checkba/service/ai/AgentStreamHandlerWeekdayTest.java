// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** 流式出口上的星期核对（dev-board#2662）：屏幕与快照同一份；编辑器流是原文；流断在括号中间时不丢字。 */
class AgentStreamHandlerWeekdayTest {

    private final StringBuilder screen = new StringBuilder(), snapshot = new StringBuilder(), editor = new StringBuilder();
    private boolean stopped;

    private AgentStreamHandler handler(WeekdayFix.Sources sources) {
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> screen.append(cn.hutool.json.JSONUtil.parseObj(String.valueOf((Object) inv.getArgument(2))).getStr("content")))
                .when(sse).send(any(), eq("text_delta"), any());
        AgentStreamHandler h = new AgentStreamHandler(sse, "conv-weekday", mock(TokenUsageService.class), "1", 1L, "m", 0L, () -> true);
        h.setCancellationCheck(() -> stopped);
        h.setOnToken(snapshot::append);
        h.setOnEditorStream(editor::append);
        h.setOnComplete(r -> { });
        h.setOnError(e -> { });
        h.setWeekdays(sources);
        return h;
    }

    private static WeekdayFix.Sources sources() {
        return WeekdayFix.Sources.ofTexts("举证期限至2026年12月28日24时止");
    }

    private void check(String shown, String raw) {
        assertEquals(shown, screen.toString());
        assertEquals(shown, snapshot.toString());
        assertEquals(raw, editor.toString());
    }

    @Test
    @DisplayName("逐字流出：屏幕与快照是改过的，编辑器流是原文")
    void correctedOnScreenRawInTheEditor() {
        AgentStreamHandler h = handler(sources());
        String raw = "举证期限 2026 年 12 月 28 日（本周日）24 时";
        for (char c : raw.toCharArray()) h.onNext(String.valueOf(c));
        h.onComplete(Response.from(AiMessage.from(raw)));
        check("举证期限 2026 年 12 月 28 日（周一）24 时", raw);
    }

    @Test
    @DisplayName("写完、出错、用户点停止时正停在括号中间：压着的字原样放出")
    void nothingIsLostWhenTheStreamEndsInsideABracket() {
        for (String end : new String[] {"complete", "error", "stop"}) {
            screen.setLength(0);
            snapshot.setLength(0);
            editor.setLength(0);
            stopped = false;
            AgentStreamHandler h = handler(sources());
            h.onNext("举证期限 2026 年 12 月 28 日（本周");
            stopped = end.equals("stop");
            if (end.equals("complete")) h.onComplete(Response.from(AiMessage.from("x")));
            else h.onError(new java.io.IOException("closed"));
            check("举证期限 2026 年 12 月 28 日（本周", "举证期限 2026 年 12 月 28 日（本周");
        }
    }

    @Test
    @DisplayName("往文档里写正文的那一轮不核对：一个字不动")
    void documentRoundsAreLeftAlone() {
        AgentStreamHandler h = handler(null);
        h.onNext("2026年12月28日（周日）");
        h.onComplete(Response.from(AiMessage.from("x")));
        check("2026年12月28日（周日）", "2026年12月28日（周日）");
    }

    @Test
    @DisplayName("模型自写的工具结果从屏幕上滤掉，不影响星期的判断：屏幕与落库（整段先核对再滤）一致")
    void filteredTextDoesNotChangeTheDecision() {
        String raw = "举证期限 2026年12月28日（周二）<tool_output status=\"SUCCESS\">x</tool_output>（周二）。";
        AgentStreamHandler h = handler(sources());
        for (char c : raw.toCharArray()) h.onNext(String.valueOf(c));
        h.onComplete(Response.from(AiMessage.from(raw)));
        assertEquals("举证期限 2026年12月28日（周一）（周二）。", screen.toString());
        assertEquals("举证期限 2026年12月28日（周一）（周二）。", snapshot.toString());
        assertEquals("举证期限 2026年12月28日（周二）（周二）。", editor.toString(), "the editor stream hides the block itself and is never corrected");
        assertEquals("举证期限 2026年12月28日（周一）<tool_output status=\"SUCCESS\">x</tool_output>（周二）。", WeekdayFix.fix(raw, sources()));
    }

    @Test
    @DisplayName("要改的那句话没说完就停了、出错了：原样放出，不丢字；正常写完才按规则改")
    void anUnfinishedSentenceIsLeftAsItIs() {
        String raw = "举证期限 2026 年 12 月 28 日（本周日）24 时";
        for (String end : new String[] {"complete", "error", "stop"}) {
            screen.setLength(0);
            snapshot.setLength(0);
            editor.setLength(0);
            stopped = false;
            AgentStreamHandler h = handler(sources());
            h.onNext(raw);
            stopped = end.equals("stop");
            if (end.equals("complete")) h.onComplete(Response.from(AiMessage.from(raw)));
            else h.onError(new java.io.IOException("closed"));
            check(end.equals("complete") ? "举证期限 2026 年 12 月 28 日（周一）24 时" : raw, raw);
        }
    }

    @Test
    @DisplayName("用户停止之后才收到正常写完的回调：压着的原样放出，不改")
    void cancelledThenCompletedIsLeftAsItIs() {
        String raw = "2027年1月5日（周一）前";
        AgentStreamHandler h = handler(WeekdayFix.Sources.ofTexts());
        h.onNext(raw);
        stopped = true;
        h.onComplete(Response.from(AiMessage.from(raw)));
        check(raw, raw);
    }

    @Test
    @DisplayName("记下的写法与星期同时要改：屏幕、快照与落库同一份；编辑器流只改写法；出错时两边压着的字都不丢")
    void keptFormsAndWeekdaysTogether() {
        com.checkba.service.ai.keep.KeptForms forms = com.checkba.service.ai.keep.KeptForms.of(
                java.util.List.of("用“贵公司”，不用“贵司”"), java.util.List.of("写函"));
        String raw = "请贵司在 2026年12月28日（周日）前答复贵司";
        for (String end : new String[] {"complete", "error"}) {
            screen.setLength(0);
            snapshot.setLength(0);
            editor.setLength(0);
            java.util.concurrent.atomic.AtomicReference<AiMessage> done = new java.util.concurrent.atomic.AtomicReference<>();
            AgentStreamHandler h = handler(sources());
            h.setKeptForms(forms);
            h.setOnComplete(r -> done.set(r.content()));
            String sent = end.equals("complete") ? raw : raw.substring(0, raw.length() - 1);
            for (char c : sent.toCharArray()) h.onNext(String.valueOf(c));
            if (end.equals("complete")) {
                h.onComplete(Response.from(AiMessage.from(raw)));
                check("请贵公司在 2026年12月28日（周一）前答复贵公司", "请贵公司在 2026年12月28日（周日）前答复贵公司");
                assertEquals(screen.toString(), WeekdayFix.fix(done.get(), sources()).text());
            } else {
                h.onError(new java.io.IOException("closed"));
                assertEquals("请贵公司在 2026年12月28日（周日）前答复贵", screen.toString());
                assertEquals(screen.toString(), snapshot.toString());
            }
        }
    }
}
