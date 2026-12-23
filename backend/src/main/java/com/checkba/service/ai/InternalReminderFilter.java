// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 模型把给它的内部提醒整行抄进回答时，这一行不给用户看（dev-board#2588）。只认我们自己那几句提醒的原话，
 * 光有「【系统提醒】」这个标签不算：法院短信原文就是这样开头的。别的字一个不动；流式与整段同一套判断。
 */
final class InternalReminderFilter {

    /**
     * 「[系统提醒] 」「[System reminder] 」之后的开头几个字，逐字照抄产生提醒的地方（{@code <n>} 是数字）。
     * 改了那边的措辞这里要跟着改：{@code InternalReminderFilterTest} 逐条到源码里找。
     */
    static final List<String> OPENINGS = List.of(
            // EnterpriseFiguresPolicy
            "以下是给你的内部提醒，不要在回答里复述或提到。", "This reminder is internal: do not repeat or mention it in the answer.",
            // OpinionCompletionCheck、FileCoverageGate、ReviewCoverageGate、LawSourceDownPolicy、PostWriteCheck
            "收尾核验发现（系统按法律意见书审查流程执行的独立只读核验", "Findings of the completion check (an independent read-only verification",
            "收尾核验未能完成（原因：", "The completion check could not be completed (reason: ",
            "你用 review_files 逐份核查过，但回答第一行没有写", "You ran review_files, but the first line of your answer",
            "逐份核查没有读全（", "The file review did not cover every file (",
            "你只用关键词搜索找了文件，没有逐份读完，", "You only ran a keyword search and did not read every file,",
            "本轮上下文只装下了《",
            "本轮北大法宝法源不可用，你的回答引用了具体条文，", "The PKULaw legal source was unavailable in this run and your answer cites specific",
            "系统在你最后一次修改后回读了改动处", "After your last edit the system re-read the changed paragraphs",
            // AgentOrchestrator
            "本轮已执行 <n> 轮工具调用。", "This run has used <n> tool rounds.", "你已撤销/重做 <n> 次，", "You have undone/redone <n> times and are in an",
            "你的回答说已经完成了，但本轮没有", "Your answer says it is done, but no write tool", "你的回答说已经改好了，但本轮没有", "Your answer says the change is done, but no tool ran",
            "用户要你列出事项，但本轮没有查询事项。", "The user asked for the list of items, but you did not query the schedule in this turn.",
            "用户要求记住内容，但本轮尚未调用 ", "刚才这一轮没有任何正文写进文档，", "Nothing from the last round reached the document;",
            "这一轮不能调用任何工具，", "No tools can be called in this round;", "你还没有回复用户。", "You have not replied to the user yet.",
            "文档正文生成已结束，但你尚未给用户书面汇报。", "Document text generation ended without a written report to the user.",
            "文档修改已完成，但你尚未给用户书面汇报。", "The document edits are done, but there is no written report to the user.",
            // 「你上一条输出……」谁都可能这么开头：要到这一句的结尾都是我们的原话
            "你上一条输出只有分析，没有调用工具，也没有给出回答，用户什么都没看到。", "Your last output contained only analysis: no tool call and no answer, so the user saw nothing. ",
            "你上一条输出把工具调用写成了文字，系统没有执行它，任务没有推进。", "Your last output wrote a tool call as text. It was NOT executed and nothing happened. ",
            "你上一条输出里的工具调用格式不对，系统没有执行它，任务没有推进。",
            "你上一条输出因达到单次输出长度上限被截断，其中的工具调用参数不完整、没有被执行。", "Your last output hit the per-response length limit and was cut off; the tool call's arguments were incomplete and it was NOT executed. ",
            "你上一条输出中的标签未闭合（<tool_code> / <todo_write> / <final> 之一，内容被截断），这次输出没有生效。",
            "编辑器已连续多次仍在启动、");

    private static final Pattern MARK = Pattern.compile("[ \\t>*_]{0,6}(?:"
            + "(?:[\\[【]系统提醒[\\]】]|\\[System reminder\\])[*_]{0,2} ?(?:"
            + OPENINGS.stream().map(o -> Stream.of(o.split("<n>", -1)).map(Pattern::quote).collect(Collectors.joining("\\d{1,4}"))).collect(Collectors.joining("|")) + ")"
            // EnterpriseFiguresPolicy 旧版附在回答末尾的那一句，历史回答里还有
            + "|系统复算：「[^」\\n]{1,200}」写作 [^，\\n]{1,60}，应为 |System recomputation: \"[^\"\\n]{1,200}\" written as )");
    private static final String FINAL_OPEN = "<final>";

    /** 还没定下来的行首。 */
    private final StringBuilder held = new StringBuilder();
    private final StringBuilder tail = new StringBuilder();
    private boolean lineStart = true;
    private boolean dropping;
    /** 喂进来的第几个字被丢了。 */
    private final BitSet dropped = new BitSet();
    private int decided;

    static String strip(String text) {
        if (text == null || text.isEmpty()) return text;
        // 先后与流式一致：先去掉模型自写的工具结果（那一段落库时照留），再认提醒
        ModelAuthoredResultFilter results = new ModelAuthoredResultFilter();
        InternalReminderFilter f = new InternalReminderFilter();
        f.feed(results.feed(text) + results.flush());
        if (f.dropped.isEmpty()) return text;
        List<int[]> skipped = new ArrayList<>(results.droppedRanges());
        StringBuilder out = new StringBuilder();
        for (int i = 0, seen = 0; i < text.length(); i++) {
            while (!skipped.isEmpty() && skipped.get(0)[1] <= i) skipped.remove(0);
            if (!skipped.isEmpty() && skipped.get(0)[0] <= i || !f.dropped.get(seen++)) out.append(text.charAt(i));
        }
        return out.toString();
    }

    String feed(String text) {
        held.append(text);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < held.length()) {
            if (lineStart) {
                Matcher m = MARK.matcher(held).region(i, held.length());
                if (m.lookingAt()) dropping = true;
                else if (m.hitEnd()) break;
                lineStart = false;
            }
            char c = held.charAt(i++);
            decided++;
            if (dropping) {
                // 「[系统提醒] …</final>」：标签是结构，不能跟着丢
                if (c == '<') dropping = false;
                else {
                    if (c == '\n') {
                        dropping = false;
                        lineStart = true;
                    }
                    dropped.set(decided - 1);
                    continue;
                }
            }
            out.append(c);
            tail.append(c);
            if (tail.length() > FINAL_OPEN.length()) tail.deleteCharAt(0);
            lineStart = c == '\n' || c == '>' && tail.toString().equals(FINAL_OPEN);
        }
        held.delete(0, i);
        return out.toString();
    }

    String flush() {
        String rest = held.toString();
        held.setLength(0);
        return rest;
    }
}
