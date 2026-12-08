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

    private HistoryReplayShape() {
    }

    static String forModel(String content) {
        if (content == null || content.indexOf('<') < 0) return content;
        List<String> tools = new ArrayList<>();
        String rest = replace(PROCESS, content, m -> describe(m.group(1), tools));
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
        String note = NOTE_PREFIX + String.join(", ", tools)
                + ". Their raw calls and results are not repeated here; call a tool again if you need its result now.]";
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

    private static String describe(String body, List<String> tools) {
        Matcher code = TOOL_CODE.matcher(body);
        if (code.find()) {
            Matcher out = TOOL_OUTPUT.matcher(body);
            tools.add(entry(name(code.group(1)), out.find() ? status(out.group(1)) : null));
        }
        return "";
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
