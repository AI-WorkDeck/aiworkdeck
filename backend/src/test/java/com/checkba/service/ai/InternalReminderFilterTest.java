// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 内部提醒整行不进给用户看的正文，别的字不动（dev-board#2588）。 */
class InternalReminderFilterTest {

    private static void check(String expected, String text) {
        assertEquals(expected, InternalReminderFilter.strip(text));
        for (int size : new int[] {1, 2, 5}) {
            InternalReminderFilter stream = new InternalReminderFilter();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); i += size) out.append(stream.feed(text.substring(i, Math.min(text.length(), i + size))));
            assertEquals(expected, out + stream.flush(), "分块 " + size);
        }
    }

    @Test
    void onlyTheInternalLineGoes() {
        check("是星期二。\n\n完。", "是星期二。\n\n> 系统复算：「68÷7」写作 9，应为 9.71429。请以复算结果为准。\n完。");
        check("<final>更正：300 元。</final>", "<final>[系统提醒] 以下是给你的内部提醒，不要在回答里复述或提到。收尾核对发现问题，请更正后再结束：\n更正：300 元。</final>");
        check("<final></final>好", "<final>系统复算：「68÷7」写作 9，应为 9.71429。</final>好");
        check("A.\n", "A.\n[System reminder] You have not replied to the user yet. Answer now.\n");
        for (String kept : new String[] {"会计系统复算：无误", "系统复核：无误\n系统", "> 系统\n**系统提醒**功能怎么开", "", "[系统", "[System",
                // 引用的原文：只有标签一样
                "以下为短信原文：\n【系统提醒】您有案件12月24日开庭\n请准时到庭", "【系统提示】您的案件已立案\n开庭", "[系统提醒] 请更正\n正文", "[System reminder] Your hearing is on December 24.\n",
                "系统复算：100 × 3 = 300\n正文",
                // 只有开头几个字一样、不是我们那一句
                "[系统提醒] 你上一条输出里的日期写错了\n正文", "[System reminder] Your last output had a wrong date.\nBody", "[系统提醒] 你上一条输出只有分析，请补上结论\n正文"}) check(kept, kept);
        check("", "[系统提醒] 本轮已执行 12 轮工具调用。若任务仍在推进");
        check("", "**[系统提醒]** 你还没有回复用户。");
        check("完。", "[系统提醒] 你上一条输出只有分析，没有调用工具，也没有给出回答，用户什么都没看到。请继续：需要工具就调用\n完。");
        check("Done.", "[System reminder] Your last output wrote a tool call as text. It was NOT executed and nothing happened. Issue the call again\nDone.");
    }

    /** 标签与自写的工具结果在同一行：整段（落库）与流式先后一致，工具结果那一段落库时照留。 */
    @Test
    void sameOrderAsTheStream() {
        String raw = "好。\n[系统提醒] <tool_output>x</tool_output>你还没有回复用户。\n完。<tool_output>\n[系统提醒] 你还没有回复用户。\n</tool_output>";
        assertEquals("好。\n<tool_output>x</tool_output>完。<tool_output>\n[系统提醒] 你还没有回复用户。\n</tool_output>", InternalReminderFilter.strip(raw));
        InternalReminderFilter stream = new InternalReminderFilter();
        String streamed = stream.feed(ModelAuthoredResultFilter.strip(raw)) + stream.flush();
        assertEquals(streamed, ModelAuthoredResultFilter.strip(InternalReminderFilter.strip(raw)));
    }

    /** 每一句都逐字出自产生提醒的地方：那边改了措辞，这里会红。 */
    @Test
    void openingsAreCopiedFromTheSource() throws IOException {
        StringBuilder all = new StringBuilder();
        try (var files = Files.list(Path.of("src/main/java/com/checkba/service/ai"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java") && !f.endsWith("InternalReminderFilter.java")).toList()) all.append(Files.readString(file));
        }
        String source = all.toString().replaceAll("\"\\s*\\+\\s*\"", "").replaceAll("\" \\+ budget\\.\\w+\\(\\) \\+ \"", "<n>");
        for (String opening : InternalReminderFilter.OPENINGS) {
            assertTrue(source.contains("[系统提醒] " + opening) || source.contains("【系统提醒】" + opening) || source.contains("[System reminder] " + opening), opening);
        }
    }
}
