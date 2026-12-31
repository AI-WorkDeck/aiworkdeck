// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The shape an earlier assistant turn takes when it is replayed to the model (dev-board#1975 / #1981).
 *
 * <p>A stored assistant row is the whole streamed turn, including the orchestrator's
 * {@code <process><tool_code>…</tool_code><tool_output status="…">…</tool_output></process>} markup.
 * Fed back verbatim as assistant text, a long chat shows the model dozens of examples of "itself"
 * writing tool calls together with their results, and models drift from native calls to writing
 * calls and invented results as text. The replay keeps the prose and replaces the markup with one
 * plain line naming the tools and how they ended, with no call syntax or result payload to copy.
 * Raw results are not replayed: the document may have changed since, and the tool can be called again.
 */
final class HistoryReplayShape {

    /** A process block; an unclosed one (turn cut off mid-call) runs to the end of the text. */
    private static final Pattern PROCESS = Pattern.compile("(?s)<process\\b[^>]*>(.*?)(?:</process>|\\z)");
    private static final Pattern TOOL_CODE = Pattern.compile("(?s)<tool_code\\b[^>]*>(.*?)(?:</tool_code>|\\z)");
    private static final Pattern TOOL_OUTPUT = Pattern.compile("(?s)<tool_output\\b([^>]*)>(.*?)(?:</tool_output>|\\z)");
    private static final Pattern STATUS = Pattern.compile("status=\"([^\"]*)\"");
    private static final Pattern NAME = Pattern.compile("^\\s*([A-Za-z0-9_.:-]+)");
    private static final String NOTE_PREFIX = "[Tools run in this earlier reply: ";
    private static final Pattern NOTE = Pattern.compile(Pattern.quote(NOTE_PREFIX) + "(.*?)\\. Their raw calls");
    private static final Pattern NOTE_ENTRY = Pattern.compile("([A-Za-z0-9_.:-]+) \\(");

    /** Quoted read results per earlier reply / per result (lead 2026-12-08; dev-board#1981 mt3). */
    static final int QUOTE_PER_RESULT = 8_000;
    static final int QUOTE_PER_REPLY = 16_000;

    /**
     * Pipeline tools whose result the next turn works from, quoted like read results (QA N19, dev-board#2114).
     * Charts › Fact Timeline asks the user at every stage, so each answer is a new turn; the numbered sentence
     * list from litigation_timeline_start and each step's parts/capacity lists must still be visible then.
     * v0.93.1 replayed them raw; since #1995 only their names were left and the chart never finished.
     */
    static final java.util.Set<String> PIPELINE_RESULT_TOOLS =
            java.util.Set.of("litigation_timeline_start", "litigation_timeline_step");

    /**
     * Where a pipeline result's guidance for the model begins ("──给你（AI）──…", "────── 以下是给你（AI）的执行指引",
     * "────── For you (AI) only"). That part is instructions for the turn it was returned in, full of
     * {@code <question>}/{@code <option>} wording. Quoted back on later turns, DeepSeek copied it into its reply and the
     * panel showed it as a confirm card ("+" with an option ending "[End of earlier result]"; QA N19 retest, #2125).
     */
    private static final Pattern AI_GUIDANCE = Pattern.compile("(?m)^[ \\t]*─{2,}[^\\n]*?(?:给你（AI）|For you \\(AI\\))");

    private HistoryReplayShape() {
    }

    static String forModel(String content) {
        return forModel(content, name -> false);
    }

    /**
     * Like {@link #forModel(String)}, and the results of successful <b>read</b> tools ({@code quoteResultOf})
     * are kept as quoted plain data after the note (dev-board#1981, honesty-mt-3 mt3). Without them a follow-up
     * about a document read in an earlier turn ("争议走仲裁还是诉讼？") was answered from memory: on master Qwen
     * wrote memos with invented clauses and forums (3/8 correct vs 8/8 on v0.93.1, which replayed raw results).
     * Only the text is kept: no call syntax and no tags (the stored payload already has protocol tags escaped),
     * so the model is not shown itself writing calls. Capped per result and per reply; a cut result says so.
     */
    static String forModel(String content, java.util.function.Predicate<String> quoteResultOf) {
        return forModel(content, quoteResultOf, (call, result) -> false);
    }

    /** {@code withheld} (call, result): results from files now kept from the AI, replaced by one line (dev-board#2801). */
    static String forModel(String content, java.util.function.Predicate<String> quoteResultOf,
                           java.util.function.BiPredicate<String, String> withheld) {
        return forModel(content, quoteResultOf, withheld, HistoryReplayShape::jsonCallArguments);
    }

    /**
     * {@code callArgs} (tool name, stored call text): the arguments the call ran with, as a JSON object, or null when
     * they cannot be read. With a {@link XmlToolCallParser} ({@link #parsedCallArguments}) calls the model wrote as
     * {@code <tool_code>} text are read the same way the executor read them; without one only JSON arguments are read.
     */
    static String forModel(String content, java.util.function.Predicate<String> quoteResultOf,
                           java.util.function.BiPredicate<String, String> withheld,
                           java.util.function.BiFunction<String, String, String> callArgs) {
        content = neutralizeQuoteMarkers(content);
        if (content == null || content.indexOf('<') < 0) return content;
        List<String> tools = new ArrayList<>();
        StringBuilder quotes = new StringBuilder();
        String rest = replace(PROCESS, content, m -> describe(m.group(1), tools, quotes, quoteResultOf, withheld, callArgs));
        // Calls and results streamed outside a process block (stream snapshot after the log).
        // When the log already named the tools, these are the same calls again: drop them silently.
        boolean logged = !tools.isEmpty();
        List<String> loose = new ArrayList<>();
        List<String> looseStatus = new ArrayList<>();
        rest = replace(TOOL_CODE, rest, m -> { loose.add(name(m.group(1))); return ""; });
        rest = replace(TOOL_OUTPUT, rest, m -> { looseStatus.add(status(m.group(1))); return ""; });
        if (!logged) {
            for (int i = 0; i < loose.size(); i++) {
                tools.add(entry(loose.get(i), i < looseStatus.size() ? looseStatus.get(i) : null));
            }
        }
        if (tools.isEmpty() && rest.equals(content)) return content;
        String prose = rest.replaceAll("\\n{3,}", "\n\n").strip();
        if (tools.isEmpty()) return prose.isEmpty() ? content : prose;
        String note = NOTE_PREFIX + String.join(", ", tools) + (quotes.length() == 0
                ? ". Their raw calls and results are not repeated here; call a tool again if you need its result now.]"
                : ". Their raw calls are not repeated here. What the read tools returned is quoted below as plain data, "
                        + "as it was then; state document terms only from text you can see, and call a tool again "
                        + "for anything not quoted or that may have changed.]" + quotes);
        return prose.isEmpty() ? note : prose + "\n\n" + note;
    }

    /**
     * The tools an earlier assistant turn ran, read from its replay note ({@link #forModel}) or, for a stored
     * row that was not reshaped, from its markup. The note keeps the model from re-reading old results; this
     * keeps the orchestrator able to offer the same tool group again on the follow-up turn (dev-board#1981).
     */
    static List<String> toolNamesIn(String content) {
        List<String> names = new ArrayList<>();
        if (content == null || content.isEmpty()) return names;
        Matcher note = NOTE.matcher(content);
        while (note.find()) {
            Matcher entry = NOTE_ENTRY.matcher(note.group(1));
            while (entry.find()) names.add(entry.group(1));
        }
        Matcher code = TOOL_CODE.matcher(content);
        while (code.find()) names.add(name(code.group(1)));
        return names;
    }

    private static String describe(String body, List<String> tools, StringBuilder quotes,
                                   java.util.function.Predicate<String> quoteResultOf,
                                   java.util.function.BiPredicate<String, String> withheld,
                                   java.util.function.BiFunction<String, String, String> callArgs) {
        Matcher code = TOOL_CODE.matcher(body);
        if (code.find()) {
            String name = name(code.group(1));
            Matcher out = TOOL_OUTPUT.matcher(body);
            boolean hasOut = out.find();
            String status = hasOut ? status(out.group(1)) : null;
            tools.add(entry(name, status));
            if (hasOut && "SUCCESS".equals(status) && quoteResultOf.test(name)) {
                String shown = name, args = null;
                if ("law_search".equals(name)) {
                    // 检索方式按这次调用的真实参数读（LegalSourceCheck.lawSearchMode），不按文字猜；语义检索把参数原样带上，
                    // 重启后账本按同一个方法再判一次（FileReadLedger.noteEarlierLookups）。关键词检索、参数读不出来的都标上，不补记
                    String given = callArgs.apply(name, code.group(1));
                    String mode = given == null ? null : LegalSourceCheck.lawSearchMode(given);
                    args = "semantic".equals(mode) ? given : null;
                    if (args == null) shown = "keyword".equals(mode) ? "law_search(keyword)" : "law_search(mode unreadable)";
                } else if ("get_law_article".equals(name)) {
                    // 单条查询带上所查的法名与条号，补记时与回执里那一条的法名、条号对上才算（#2924 r11 BLOCKING 1）
                    args = callArgs.apply(name, code.group(1));
                    if (args == null) shown = "get_law_article(arguments unreadable)";
                }
                quote(shown, args, withheld.test(code.group(1), out.group(2)) ? EarlierReads.removed() : out.group(2), quotes);
            }
        }
        return "";
    }

    /**
     * 「[Earlier result of …]」只能由 {@link #quote} 写出：账本凭它把前几轮的查询结果记作法条出处（{@link FileReadLedger#noteEarlierLookups}）。
     * 助理自己写的字、工具读回来的文件里照抄这两个标记的，插一个看不见的连字符，认不出来（#3050 第八轮复核 BLOCKING 1）。
     */
    static String neutralizeQuoteMarkers(String text) {
        if (text == null || (!text.contains(QUOTE_OPEN) && !text.contains(QUOTE_CLOSE))) return text;
        return text.replace(QUOTE_OPEN, "[Earlier result of\u2060 ").replace(QUOTE_CLOSE, "[End of\u2060 earlier result]");
    }

    private static final String QUOTE_OPEN = "[Earlier result of ", QUOTE_CLOSE = "[End of earlier result]";

    /** 只读 JSON 参数（原生调用的记录「名字({…})」）：紧凑一行的 JSON，读不出来返回 null。 */
    static String jsonCallArguments(String name, String code) {
        String given = callArguments(code);
        return given == null ? null : LegalSourceCheck.compactArgs(given);
    }

    /**
     * 用执行时同一个 {@link XmlToolCallParser} 读调用参数：原生调用记的是 JSON，XML 兜底记的是模型写的原文
     * （{@code law_search(query="违约金")}），两种都按执行时的读法得出参数（#2924 r11 BLOCKING 2）。
     * 截断了的、括号里像 JSON 却读不出来的、解析出别的工具或报错的，都返回 null，不猜。
     */
    static java.util.function.BiFunction<String, String, String> parsedCallArguments(XmlToolCallParser parser) {
        return (name, code) -> {
            String given = callArguments(code);
            if (given == null) return null;
            if (given.strip().startsWith("{")) return LegalSourceCheck.compactArgs(given);
            try {
                var calls = parser.parse("<tool_code>" + code.strip() + "</tool_code>");
                if (calls.size() != 1) return null;
                var call = calls.get(0);
                if (!name.equals(call.toolName()) || call.parseError() != null || call.argsJson() == null) return null;
                return LegalSourceCheck.compactArgs(call.argsJson());
            } catch (RuntimeException e) {
                return null;
            }
        };
    }

    /** 调用记录「名字(参数)」里括号中的参数原文；不是这个形状（截断了、没有括号）返回 null。 */
    static String callArguments(String code) {
        if (code == null) return null;
        String c = code.strip();
        int open = c.indexOf('(');
        if (open < 0 || !c.endsWith(")")) return null;
        return c.substring(open + 1, c.length() - 1);
    }

    /** 语义检索与单条查询引回时带上的参数行，紧跟在「[Earlier result of law_search / get_law_article, …]」那一行后面。 */
    static final String ARGS_LINE = "[Call arguments: ";

    private static void quote(String name, String args, String payload, StringBuilder quotes) {
        String text = payload == null ? "" : payload.strip();
        if (PIPELINE_RESULT_TOOLS.contains(name)) {
            // only the data: the step's instructions to the model stay with the turn they were for
            Matcher guidance = AI_GUIDANCE.matcher(text);
            if (guidance.find()) text = text.substring(0, guidance.start()).strip();
        }
        int room = Math.min(QUOTE_PER_RESULT, QUOTE_PER_REPLY - quotes.length());
        if (text.isEmpty() || room < 200) return;
        // The stored log was already cut at the display limit; that marker means the same as our cut.
        boolean cut = text.length() > room || text.endsWith("...(截断)") || text.endsWith("...(truncated)");
        if (text.length() > room) text = text.substring(0, room);
        quotes.append("\n\n[Earlier result of ").append(name)
                .append(!cut ? ", as read then:]\n" : PIPELINE_RESULT_TOOLS.contains(name)
                        // re-running start would open a new chart and throw the user's answers away
                        ? ", excerpt (cut when it was saved):]\n"
                        : ", excerpt; re-read the file for the rest:]\n");
        if (args != null) quotes.append(ARGS_LINE).append(args).append("]\n");
        quotes.append(text).append("\n[End of earlier result]");
    }

    private static String entry(String name, String status) {
        return name + " (" + (status == null || status.isBlank() ? "no result recorded" : status) + ")";
    }

    private static String name(String code) {
        Matcher m = NAME.matcher(code);
        return m.find() ? m.group(1) : "tool";
    }

    private static String status(String attrs) {
        Matcher m = STATUS.matcher(attrs);
        return m.find() ? m.group(1) : null;
    }

    private static String replace(Pattern p, String text, java.util.function.Function<Matcher, String> f) {
        Matcher m = p.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(f.apply(m)));
        m.appendTail(out);
        return out.toString();
    }
}
