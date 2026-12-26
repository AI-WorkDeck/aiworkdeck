// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Qwen 工具模板写进正文（dev-board#2867）。RECORDED 按 2026-12-26 Windows 走查截图还原。 */
class QwenToolCallsTest {

    private static final String TODOS = "[{\"content\":\"修订第三条（验收与质量异议期）并加批注\",\"activeForm\":\"正在修订第三条\",\"status\":\"pending\"}]";
    private static final String RECORDED = "<todo_write>\n<parameter=todos>\n" + TODOS + "\n</parameter>\n</function>";

    private final XmlToolCallParser parser = parser();

    private static XmlToolCallParser parser() {
        ToolRegistry registry = org.mockito.Mockito.mock(ToolRegistry.class);
        org.mockito.Mockito.when(registry.hasTool(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        return new XmlToolCallParser(registry);
    }

    private static String stream(String text, int seed) {
        QwenToolCalls.StreamFilter f = new QwenToolCalls.StreamFilter();
        StringBuilder out = new StringBuilder();
        Random rnd = new Random(seed);
        for (int i = 0; i < text.length(); ) {
            int n = seed == 0 ? 1 : Math.min(text.length() - i, 1 + rnd.nextInt(9));
            out.append(f.feed(text.substring(i, i + n)));
            i += n;
        }
        return out.append(f.finish()).toString();
    }

    private static void assertStreamed(String expected, String text) {
        for (int seed = 0; seed < 40; seed++) assertEquals(expected, stream(text, seed), "seed " + seed);
    }

    @Test
    @DisplayName("实录：原文不留在正文里，改写后解析出的调用与原来相同")
    void recordedTextIsRewrittenAndStillRunsTheSame() {
        for (String block : List.of(RECORDED, RECORDED.replace("<todo_write>", "<function=todo_write>"))) {
            String text = "先列清单。\n" + block + "\n好的。";
            String clean = QwenToolCalls.rewrite(text);
            assertFalse(clean.contains("<parameter") || clean.contains("</function>"), clean);
            assertTrue(clean.startsWith("先列清单。\n<tool_code>todo_write(") && clean.endsWith("</tool_code>\n好的。"), clean);
            List<XmlToolCallParser.ParsedCall> before = parser.parse(text), after = parser.parse(clean);
            assertEquals(1, after.size());
            assertEquals(before.get(0).toolName(), after.get(0).toolName());
            assertEquals(cn.hutool.json.JSONUtil.parseObj(before.get(0).argsJson()),
                    cn.hutool.json.JSONUtil.parseObj(after.get(0).argsJson()));
            assertStreamed(clean, text);
        }
    }

    @Test
    @DisplayName("多个参数、引号、括号、换行和参数里的 </tool_code> 都原样到工具")
    void valuesSurvive() {
        String value = "第一行 \"引号\" (括号) \\n\n第二行 </tool_code> <b>粗</b>";
        String text = "<function=write_docx><parameter=title>合同</parameter><parameter=content>" + value + "</parameter></function>";
        List<XmlToolCallParser.ParsedCall> calls = parser.parse(QwenToolCalls.rewrite(text));
        assertEquals(1, calls.size());
        assertEquals("write_docx", calls.get(0).toolName());
        cn.hutool.json.JSONObject args = cn.hutool.json.JSONUtil.parseObj(calls.get(0).argsJson());
        assertEquals("合同", args.getStr("title"));
        assertEquals(value, args.getStr("content"));
    }

    @Test
    @DisplayName("普通标签、讲解用的代码、不成形的写法一个字不少")
    void ordinaryTextIsUntouched() {
        for (String text : List.of("a < b 且 c > d", "<thinking>想</thinking><final>答 <b>粗</b></final>", "结尾是 <", "<todo_write>",
                "<todo_write> 这个工具", "<x><parameter=a>1</parameter> 后面是正文 </function>", "<p>\n<param>")) {
            assertEquals(text, QwenToolCalls.rewrite(text));
            assertStreamed(text, text);
        }
        String fenced = "写法如下：\n```\n" + RECORDED + "\n```";
        assertEquals(fenced, QwenToolCalls.rewrite(fenced));
        String wrapped = "<tool_code>\n" + RECORDED + "\n</tool_code>";
        assertEquals(wrapped, QwenToolCalls.rewrite(wrapped));
        assertStreamed(wrapped, wrapped);
    }

    @Test
    @DisplayName("没写完的调用：不显示，全文留给「没执行」守卫")
    void unfinishedCall() {
        String cut = "先列清单。" + RECORDED.substring(0, RECORDED.length() - 20);
        assertStreamed("先列清单。", cut);
        assertEquals(cut, QwenToolCalls.rewrite(cut));
        assertTrue(XmlToolCallParser.containsUnexecutedCallAttempt(cut));
    }

    @Test
    @DisplayName("同一条消息已有原生调用：正文里的是回声，拿掉，不执行两遍")
    void echoBesideNativeCallIsDropped() {
        ToolExecutionRequest nativeCall = ToolExecutionRequest.builder().id("1").name("todo_write").arguments("{}").build();
        AiMessage out = OpenRouterStreamingChatModel.withDsmlCalls(
                Response.from(AiMessage.from("先列清单。" + RECORDED, List.of(nativeCall))), Set.of("todo_write")).content();
        assertEquals("先列清单。", out.text());
        assertEquals(List.of(nativeCall), out.toolExecutionRequests());
        AiMessage only = OpenRouterStreamingChatModel.withDsmlCalls(
                Response.from(AiMessage.from(RECORDED)), Set.of("todo_write")).content();
        assertFalse(only.hasToolExecutionRequests());
        assertTrue(only.text().startsWith("<tool_code>todo_write("), only.text());
    }
}
