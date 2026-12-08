// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.regex.Pattern;

/**
 * 续写接缝去重（QA N11）：中途断开后点「继续」，模型有时把断开的那一行另起编号整行重写
 * （「4. **加入买方单方」→「4. **加入买方单方解除权与终止条款**」），提示词压不住。
 * 续写首行去掉编号与标记后若以断开行的全文开头，就去掉重复的那一截；其余一律原样。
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

    /** 可见正文的最后一个非空行（去掉过程块与工具输出）。 */
    static String cutLine(String text) {
        String visible = text == null ? "" : text;
        visible = PROCESS.matcher(visible).replaceAll("\n");
        visible = TOOL_OUTPUT.matcher(visible).replaceAll("\n");
        String[] lines = visible.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].strip();
            if (!l.isEmpty()) return l;
        }
        return "";
    }

    /** 续写全文已到齐时的去重：是断开行的重写就去掉重复部分，否则原样返回。 */
    static String trimRestart(String cut, String cont) {
        String k = seamKey(cut);
        String s = cont == null ? "" : cont;
        if (k.length() < MIN_SEAM_KEY) return s;
        String lead = s.replaceFirst("^\\s+", "");
        if (lead.startsWith("<")) return s;
        int nl = lead.indexOf('\n');
        String first = nl < 0 ? lead : lead.substring(0, nl);
        if (seamKey(first).startsWith(k)) {
            for (int i = 1; i <= first.length(); i++) {
                if (seamKey(first.substring(0, i)).equals(k)) return lead.substring(i);
            }
        }
        return s;
    }
}
