// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.regex.Pattern;

/**
 * 续写接缝去重（QA N11）：中途断开后点「继续」，模型有时把断开的那一行另起编号整行重写
 * （「4. **加入买方单方」→「4. **加入买方单方解除权与终止条款**」），提示词压不住。
 * 续写首行去掉编号与标记后若以断开行的全文开头，就去掉重复的那一截；QA N20：从断开行所在条目的更早一行起
 * 逐行原样重写到断开行，同样去掉（只认原样重写，见 RESTART_LINES）。其余一律原样。
 *
 * <p>与前端 {@code frontend/src/utils/continueSeam.js} 同一规则，共用用例
 * {@code src/test/resources/continue-seam-cases.json}（两边测试都读它）。
 */
final class ContinuationSeam {

    private ContinuationSeam() {
    }

    /** 断开行短于此不判重写。 */
    static final int MIN_SEAM_KEY = 4;

    private static final Pattern TAG = Pattern.compile("<[^<>\\n]*>");
    private static final Pattern LEADING_MARKERS = Pattern.compile("^\\s*(?:(?:[-*+>#]+|\\d+[.、)]|[（(]\\d+[)）])\\s*)+");
    private static final Pattern MARKUP = Pattern.compile("[*_`~\\s<>]");
    private static final Pattern PROCESS = Pattern.compile("(?s)<process\\b.*?(?:</process>|$)");
    private static final Pattern TOOL_OUTPUT = Pattern.compile("(?s)<tool_output\\b.*?(?:</tool_output>|$)");
    // Same bounded, standalone acknowledgement as continueSeam.js; only dropped with a proven restart.
    private static final Pattern PREAMBLE = Pattern.compile(
            "^(?:好的[，,]\\s*我(?:们)?接着(?:上一条回答|上一段)(?:的末尾|被截断的内容)继续(?:撰写)?[。:：]|以下是接续上一条回答被截断处的内容[：:])$");
    private static final int MAX_PREAMBLE = 80;

    /** 去掉标签、行首编号/列表符与 markdown 标记、空白后的正文。 */
    static String seamKey(String line) {
        String s = line == null ? "" : line;
        for (String prev = null; !s.equals(prev); ) { // nested tags need more than one pass
            prev = s;
            s = TAG.matcher(s).replaceAll("");
        }
        s = LEADING_MARKERS.matcher(s).replaceFirst("");
        return MARKUP.matcher(s).replaceAll("");
    }

    /** QA N20：断在条目说明行里、模型把整条（标题 + 说明到断点）重写时，往回看这么多可见行。 */
    static final int RESTART_LINES = 4;

    private static java.util.List<String> visibleLines(String text) {
        String visible = text == null ? "" : text;
        visible = PROCESS.matcher(visible).replaceAll("\n");
        visible = TOOL_OUTPUT.matcher(visible).replaceAll("\n");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String l : visible.split("\n")) {
            if (!l.strip().isEmpty()) out.add(l.strip());
        }
        return out;
    }

    /** 可见正文的最后一个非空行（去掉过程块与工具输出）。 */
    static String cutLine(String text) {
        java.util.List<String> lines = visibleLines(text);
        return lines.isEmpty() ? "" : lines.get(lines.size() - 1);
    }

    /** 最后 RESTART_LINES 个可见行，换行连接；最后一行是断开行。 */
    static String cutTail(String text) {
        java.util.List<String> lines = visibleLines(text);
        return String.join("\n", lines.subList(Math.max(0, lines.size() - RESTART_LINES), lines.size()));
    }

    /** 续写全文已到齐时的去重：是断开行（或它所在条目）的重写就去掉重复部分，否则原样返回。 */
    static String trimRestart(String cut, String cont) {
        String s = cont == null ? "" : cont;
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (String l : (cut == null ? "" : cut).split("\n")) {
            if (!l.strip().isEmpty()) lines.add(l.strip());
        }
        String lead = s.replaceFirst("^\\s+", "");
        if (lines.isEmpty() || lead.startsWith("<")) return s;
        String cutKey = seamKey(lines.get(lines.size() - 1));
        java.util.List<String> leads = new java.util.ArrayList<>();
        leads.add(lead);
        int nl = lead.indexOf('\n');
        if (nl >= 0 && nl <= MAX_PREAMBLE && PREAMBLE.matcher(lead.substring(0, nl).strip()).matches()) {
            leads.add(lead.substring(nl + 1).replaceFirst("^\\s+", ""));
        }
        // m = 1：断开行自己被重写（N11）；m > 1：从更早的行起整条重写（N20）
        for (String candidate : leads) {
            if (candidate.startsWith("<")) continue;
            for (int m = 1; m <= lines.size(); m++) {
                java.util.List<String> tail = lines.subList(lines.size() - m, lines.size());
                if (seamKey(tail.get(0)).length() < MIN_SEAM_KEY || cutKey.isEmpty()) continue;
                int end = restartEnd(tail, candidate);
                if (end >= 0) return candidate.substring(end);
            }
        }
        return s;
    }

    /** 前面各行逐行相同、最后一行以断开行开头：返回重复部分之后的位置，否则 -1。 */
    /** X39 nightly case 1: an earlier line restated with a trailing "continued" mark ("…（续）") still matches; same as continueSeam.js. */
    private static final java.util.regex.Pattern CONTINUED_MARK =
            java.util.regex.Pattern.compile("(?:[（(](?:续|續|接上|cont(?:inued)?\\.?)[)）])$", java.util.regex.Pattern.CASE_INSENSITIVE);

    static String withoutContinued(String key) {
        return key == null ? "" : CONTINUED_MARK.matcher(key).replaceFirst("");
    }

    private static int restartEnd(java.util.List<String> lines, String lead) {
        int pos = 0;
        for (int j = 0; j < lines.size(); j++) {
            boolean last = j == lines.size() - 1;
            while (j > 0 && pos < lead.length() && Character.isWhitespace(lead.charAt(pos))) pos++;
            int nl = lead.indexOf('\n', pos);
            String line = nl < 0 ? lead.substring(pos) : lead.substring(pos, nl);
            String k = seamKey(lines.get(j));
            String fk = seamKey(line);
            if (last && fk.startsWith(k)) {
                for (int i = 1; i <= line.length(); i++) {
                    if (seamKey(line.substring(0, i)).equals(k)) return pos + i;
                }
            }
            if (!last && nl >= 0 && (fk.equals(k) || withoutContinued(fk).equals(k))) {
                pos = nl + 1;
                continue;
            }
            return -1;
        }
        return -1;
    }
}
