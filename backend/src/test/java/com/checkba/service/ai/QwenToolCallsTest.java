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
            int n = seed == 0 ? 1 : Math.min(text.length() - i, 1 + rnd.nextInt(17));
            out.append(f.feed(text.substring(i, i + n)));
            i += n;
        }
        return out.append(f.finish()).toString();
    }

    private static void assertStreamed(String expected, String text) {
        for (int seed = 0; seed < 100; seed++) assertEquals(expected, stream(text, seed), "seed " + seed);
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
    }

    @Test
    @DisplayName("代码围栏、行内代码、已包好的 tool_code：整段与流式都一个字不改，怎么切分都一样")
    void codeAndWrappedCallsAreUntouchedHoweverSplit() {
        String oneLine = RECORDED.replace("\n", "");
        for (String text : List.of("写法如下：\n```xml\n" + RECORDED + "\n```\n解释完毕。", "~~~\n" + RECORDED + "\n~~~",
                "写法 `" + oneLine + "` 只是示例。", "``空`` 和 `" + oneLine + "`", "~~~\n```" + RECORDED + "\n~~~",
                "```xml\n<function=todo_write><parameter=todos>只是示例", "```xml\n" + RECORDED + "\n后面还有说明",
                "<tool_code>\n" + RECORDED + "\n</tool_code>", "<tool_code>" + " ".repeat(40) + RECORDED + "</tool_code>",
                "<tool_code>" + " ".repeat(400) + RECORDED + "</tool_code>", "<code>" + RECORDED + "</code>")) {
            assertEquals(text, QwenToolCalls.rewrite(text));
            assertStreamed(text, text);
        }
        // 围栏、tool_code 收尾之后、以及不成对的反引号之后，真正的调用照样改写
        for (String before : List.of("```\n" + RECORDED + "\n```\n", "<tool_code>x()</tool_code>\n", "单个 ` 号\n", "单个 ` 号 ")) {
            String clean = before + QwenToolCalls.rewrite(oneLine) + "完";
            assertEquals(clean, QwenToolCalls.rewrite(before + oneLine + "完"));
            assertStreamed(clean, before + oneLine + "完");
        }
    }

    @Test
    @DisplayName("没写完的示例和普通文字边写边出，不等到流结束")
    void ordinaryTextIsNotHeldBack() {
        QwenToolCalls.StreamFilter f = new QwenToolCalls.StreamFilter();
        String open = "```xml\n<function=todo_write><parameter=todos>";
        assertEquals(open, f.feed(open));
        assertEquals("讲解正文继续输出", f.feed("讲解正文继续输出"));
        QwenToolCalls.StreamFilter g = new QwenToolCalls.StreamFilter();
        assertEquals("单个 ` 号后面", g.feed("单个 ` 号后面"));
        assertEquals("普通文字 ", g.feed("普通文字 <Party>"));
        assertEquals("<Party> 应履约😀", g.feed(" 应履约😀"));
        assertStreamed("可以用 <function=todo_write>", "可以用 <function=todo_write>");
        assertStreamed("<x>\n<para", "<x>\n<para");
    }

    @Test
    @DisplayName("随机拼接：代码边界与解析器同一条正则，流式与整段逐字相同")
    void randomMixMatchesTheCodeSpanRule() {
        String call = "<todo_write><parameter=a>1</parameter></function>";
        String[] parts = {"`", "``", "```", "~", "~~~", "\n", "字 ", "<", "<p>", "</p>", "<function=", "<parameter=", call, call};
        java.util.regex.Pattern rule = java.util.regex.Pattern.compile(
                "(?s)(```.*?(?:```|$)|~~~.*?(?:~~~|$)|`[^`\\n]*`)|" + java.util.regex.Pattern.quote(call));
        Random rnd = new Random(2719);
        for (int round = 0; round < 20000; round++) {
            StringBuilder sb = new StringBuilder();
            for (int n = 1 + rnd.nextInt(12); n > 0; n--) sb.append(parts[rnd.nextInt(parts.length)]);
            String text = sb.toString();
            String expected = rule.matcher(text).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                    m.group(1) != null ? m.group() : "<tool_code>todo_write({\"a\":\"1\"})</tool_code>"));
            assertEquals(expected, QwenToolCalls.rewrite(text), text);
            QwenToolCalls.Scanner scanner = new QwenToolCalls.Scanner(true, List.of());
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); ) {
                int n = Math.min(text.length() - i, 1 + rnd.nextInt(17));
                out.append(scanner.run(text.substring(i, i + n), false));
                i += n;
            }
            assertEquals(expected, out.append(scanner.run("", true)).toString(), text);
        }
    }

    @Test
    @DisplayName("改写前后参数逐字段相同，run_python 的代码也一样")
    void argumentsAreTheSameBeforeAndAfter() {
        String code = "import re\nprint(\"a\", 'b')  # write_docx(title='x')\ns = '''run_python(code=\"1\")'''\nx = {\"k\": \"\\n</tool_code>\"}";
        for (String text : List.of("<function=run_python><parameter=code>print(1)</parameter></function>",
                "<function=run_python><parameter=code>\n" + code + "\n</parameter></function>",
                "<function=write_docx><parameter=content>示例 run_python(code='1')</parameter><parameter=title>甲</parameter></function>",
                "<function=unknown_2719><parameter=a>1</parameter></function>", "<function=do_something></function>",
                "<function=todo_write><parameter=todos>[{broken]</parameter></function>")) {
            List<XmlToolCallParser.ParsedCall> before = parser.parse(text), after = parser.parse(QwenToolCalls.rewrite(text));
            assertEquals(1, before.size(), text);
            assertEquals(1, after.size(), text);
            assertEquals(before.get(0).toolName(), after.get(0).toolName());
            assertEquals(null, after.get(0).parseError());
            assertEquals(cn.hutool.json.JSONUtil.parseObj(before.get(0).argsJson()),
                    cn.hutool.json.JSONUtil.parseObj(after.get(0).argsJson()));
        }
        assertEquals(code, cn.hutool.json.JSONUtil.parseObj(parser.parse(QwenToolCalls.rewrite(
                "<function=run_python><parameter=code>" + code + "</parameter></function>")).get(0).argsJson()).getStr("code"));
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
    @DisplayName("同一条消息已有原生调用：工具名和参数都相同才是回声、拿掉；不同的留下")
    void echoBesideNativeCallIsDropped() {
        ToolExecutionRequest nativeCall = ToolExecutionRequest.builder().id("1").name("todo_write")
                .arguments("{\"todos\": " + TODOS + "}").build();
        AiMessage out = OpenRouterStreamingChatModel.withDsmlCalls(
                Response.from(AiMessage.from("先列清单。" + RECORDED, List.of(nativeCall))), Set.of("todo_write")).content();
        assertEquals("先列清单。", out.text());
        assertEquals(List.of(nativeCall), out.toolExecutionRequests());
        for (String other : List.of(RECORDED.replace("第三条", "第四条"), RECORDED.replace("todo_write", "write_docx"))) {
            AiMessage kept = OpenRouterStreamingChatModel.withDsmlCalls(
                    Response.from(AiMessage.from("先列清单。" + other, List.of(nativeCall))), Set.of("todo_write")).content();
            assertEquals("先列清单。" + QwenToolCalls.rewrite(other), kept.text());
            assertEquals(List.of(nativeCall), kept.toolExecutionRequests());
        }
        AiMessage only = OpenRouterStreamingChatModel.withDsmlCalls(
                Response.from(AiMessage.from(RECORDED)), Set.of("todo_write")).content();
        assertFalse(only.hasToolExecutionRequests());
        assertTrue(only.text().startsWith("<tool_code>todo_write("), only.text());
    }

    @Test
    @DisplayName("回声只认同一份参数：两边都是字符串就逐字比，只有一边不是字符串才换算")
    void echoComparesArgumentsByType() {
        assertTrue(echo("{\"a\":\"甲\"}", "{\"a\":\"甲\"}"));
        assertFalse(echo("{\"a\":\"\\\"甲\\\"\"}", "{\"a\":\"甲\"}"), "带引号的是另一份内容");
        assertFalse(echo("{\"a\":\" true \"}", "{\"a\":\"true\"}"));
        assertFalse(echo("{\"a\":\"[1, 2]\"}", "{\"a\":\"[1,2]\"}"));
        assertTrue(echo("{\"a\":\"[1, 2]\"}", "{\"a\":[1,2]}"));
        assertTrue(echo("{\"a\":60}", "{\"a\":\"60\"}"));
        assertFalse(echo("{\"a\":\"六十\"}", "{\"a\":60}"));
        assertFalse(echo("{\"a\":\"1\"}", "{\"a\":\"1\",\"b\":\"2\"}"));
        assertFalse(echo("{\"a\":\"1\",\"c\":\"2\"}", "{\"a\":\"1\",\"b\":\"2\"}"));
        assertTrue(echo("{}", ""));
        assertFalse(echo("不是 JSON", "不是 JSON"), "读不出来就不算同一步");
    }

    private static boolean echo(String textArgs, String nativeArgs) {
        return QwenToolCalls.echoes("t", textArgs, List.of(
                ToolExecutionRequest.builder().id("1").name("t").arguments(nativeArgs).build()));
    }
}
