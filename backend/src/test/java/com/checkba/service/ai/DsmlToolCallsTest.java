// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DeepSeek DSML 工具调用写进正文时的改写（dev-board#2224）。
 *
 * <p>{@link #RECORDED} 按 2026-12-10 deepseek-v4-pro 实录还原：工具 id、两个参数及 string="false" 取自当时的后端日志，
 * 换行排布取自 DeepSeek 原生模板（该日志已被后续运行覆盖，界面侧抄本见 PR）。
 */
class DsmlToolCallsTest {

    static final String RECORDED = "<｜DSML｜tool_calls>\n"
            + "<｜DSML｜invoke name=\"doc_get_document_text\">\n"
            + "<｜DSML｜parameter name=\"maxParagraphs\" string=\"false\">60</｜DSML｜parameter>\n"
            + "<｜DSML｜parameter name=\"startParagraph\" string=\"false\">0</｜DSML｜parameter>\n"
            + "</｜DSML｜invoke>\n"
            + "</｜DSML｜tool_calls>";

    private static final String XML_CALL =
            "<tool_code>doc_get_document_text({\"maxParagraphs\":60,\"startParagraph\":0})</tool_code>";

    @Test
    @DisplayName("实录：没下发工具时改写成文本调用，参数按 JSON 数字读，正文里不剩协议原文")
    void recordedPayloadWithoutToolsBecomesXmlCall() {
        DsmlToolCalls.Rewritten r = DsmlToolCalls.rewrite("我先通读一遍。\n" + RECORDED, Set.of());
        assertEquals("我先通读一遍。\n" + XML_CALL, r.text());
        assertTrue(r.nativeCalls().isEmpty());
        assertFalse(r.text().contains("DSML"));
    }

    @Test
    @DisplayName("实录：下发过的工具还原成原生调用，正文里一个字也不留")
    void recordedPayloadWithOfferedToolBecomesNativeCall() {
        DsmlToolCalls.Rewritten r = DsmlToolCalls.rewrite("我先通读一遍。\n" + RECORDED, Set.of("doc_get_document_text"));
        assertEquals("我先通读一遍。\n", r.text());
        assertEquals(List.of(new DsmlToolCalls.Call("doc_get_document_text", "{\"maxParagraphs\":60,\"startParagraph\":0}")),
                r.nativeCalls());
    }

    @Test
    @DisplayName("半角竖线写法、string=\"true\" 参数按字符串、多个 invoke 都认")
    void asciiBarStringParamAndSeveralInvokes() {
        String text = "<|DSML|tool_calls><|DSML|invoke name=\"doc_find_text\">"
                + "<|DSML|parameter name=\"keyword\" string=\"true\">60</|DSML|parameter></|DSML|invoke>"
                + "<|DSML|invoke name=\"unknown_tool\"><|DSML|parameter name=\"x\" string=\"false\">{\"a\":1}</|DSML|parameter>"
                + "</|DSML|invoke></|DSML|tool_calls>完";
        DsmlToolCalls.Rewritten r = DsmlToolCalls.rewrite(text, Set.of("doc_find_text"));
        assertEquals(List.of(new DsmlToolCalls.Call("doc_find_text", "{\"keyword\":\"60\"}")), r.nativeCalls());
        assertEquals("<tool_code>unknown_tool({\"x\":{\"a\":1}})</tool_code>完", r.text());
    }

    @Test
    @DisplayName("代码围栏与行内代码里的 DSML 原样保留（用户在问语法时）")
    void codeSpansAreLeftAlone() {
        String fenced = "示例：\n```\n" + RECORDED + "\n```\n以上。";
        assertEquals(fenced, DsmlToolCalls.rewrite(fenced, Set.of()).text());
        String inline = "标签 `<｜DSML｜invoke name=\"x\">` 是开头。";
        assertEquals(inline, DsmlToolCalls.rewrite(inline, Set.of()).text());
    }

    @Test
    @DisplayName("解析不出调用的块（没有 invoke / 截断在 invoke 中间）整块丢弃，不留残渣")
    void unparseableBlocksAreDropped() {
        assertEquals("前后", DsmlToolCalls.rewrite("前<｜DSML｜tool_calls>\n</｜DSML｜tool_calls>后", Set.of()).text());
        String cut = "好的。" + RECORDED.substring(0, RECORDED.indexOf("startParagraph"));
        assertEquals("好的。", DsmlToolCalls.rewrite(cut, Set.of()).text());
    }

    @Test
    @DisplayName("没有 DSML 的正文原样返回")
    void plainTextUnchanged() {
        String s = "第三条约定 <b>不变</b>，|DSML| 这个词本身也不动。";
        DsmlToolCalls.Rewritten r = DsmlToolCalls.rewrite(s, Set.of("x"));
        assertEquals(s, r.text());
        assertFalse(r.changed(s));
    }

    @Test
    @DisplayName("流式：实录在任意位置切成两片、以及逐字切片，吐出的正文都与整段改写一致")
    void streamFilterMatchesRewriteAtEverySplit() {
        String text = "我先通读一遍。\n" + RECORDED + "\n读完了。";
        for (Set<String> offered : List.of(Set.<String>of(), Set.of("doc_get_document_text"))) {
            String expected = DsmlToolCalls.rewrite(text, offered).text();
            for (int cut = 0; cut <= text.length(); cut++) {
                DsmlToolCalls.StreamFilter f = new DsmlToolCalls.StreamFilter(offered);
                String out = f.feed(text.substring(0, cut)) + f.feed(text.substring(cut)) + f.finish();
                assertEquals(expected, out, "cut=" + cut + " offered=" + offered);
            }
            DsmlToolCalls.StreamFilter f = new DsmlToolCalls.StreamFilter(offered);
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); i++) {
                String visible = f.feed(text.substring(i, i + 1));
                assertFalse(visible.contains("DSML") || visible.contains("｜"), "逐字流里漏出了协议片段：" + visible);
                out.append(visible);
            }
            out.append(f.finish());
            assertEquals(expected, out.toString(), "逐字 offered=" + offered);
            assertTrue(f.swallowedAny());
        }
    }

    @Test
    @DisplayName("流式：像开头标签但其实不是的尾巴，收尾时原样放出")
    void streamFilterReleasesFalseAlarmTail() {
        DsmlToolCalls.StreamFilter f = new DsmlToolCalls.StreamFilter(Set.of());
        String out = f.feed("比较 a <") + f.feed("｜DS") + f.feed("L 不是标签") + f.finish();
        assertEquals("比较 a <｜DSL 不是标签", out);
        DsmlToolCalls.StreamFilter g = new DsmlToolCalls.StreamFilter(Set.of());
        assertEquals("结尾 <", g.feed("结尾 <") + g.finish());
        assertFalse(g.swallowedAny());
    }

    @Test
    @DisplayName("旁边已有原生调用（dev-board#2867）：相同的拿掉，不同的留成文本调用，没写完的只留名字，围栏里的不动")
    void besideNativeKeepsEveryStepThatIsNotTheSameCall() {
        List<dev.langchain4j.agent.tool.ToolExecutionRequest> same = List.of(dev.langchain4j.agent.tool.ToolExecutionRequest
                .builder().id("1").name("doc_get_document_text").arguments("{\"startParagraph\":0,\"maxParagraphs\":60}").build());
        assertEquals("前后", DsmlToolCalls.besideNative("前" + RECORDED + "后", same));
        assertEquals("前<tool_code>doc_get_document_text({\"maxParagraphs\":61,\"startParagraph\":0})</tool_code>",
                DsmlToolCalls.besideNative("前" + RECORDED.replace("60", "61"), same));
        String cut = "<tool_code>doc_get_document_text(\u2026)</tool_code>";
        assertEquals("前" + cut, DsmlToolCalls.besideNative("前" + RECORDED.substring(0, RECORDED.indexOf("</｜DSML｜invoke>")), same));
        assertEquals("前<tool_code>(\u2026)</tool_code>", DsmlToolCalls.besideNative("前<｜DSML｜tool_calls>\n<｜DSML｜inv", same));
        assertEquals("前后", DsmlToolCalls.besideNative("前<｜DSML｜tool_calls>\n</｜DSML｜tool_calls>后", same));
        String fenced = "```\n" + RECORDED + "\n```";
        assertEquals(fenced, DsmlToolCalls.besideNative(fenced, same));
    }
}
