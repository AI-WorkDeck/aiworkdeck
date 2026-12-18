// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把一份文件切成窗口（dev-board#2506）：窗口大小按模型上下文定，相邻窗口重叠一段，切口落在段落或句子结尾
 * （同 review-core.js 的切法），每个窗口带上自己的位置和看到的标题，合并时据此判断哪段在后（补充协议在后）。
 * 每个窗口都会送去问，没有提前停止、也没有窗口数上限。
 */
public final class Windowing {

    private Windowing() {
    }

    static final int MAX_HEADINGS = 12;
    private static final Pattern HEADING = Pattern.compile(
            "^\\s*(第[一二三四五六七八九十百零〇两\\d]+[条章节部分]|[一二三四五六七八九十]+[、.．]|\\d{1,2}(\\.\\d{1,2}){0,2}[、.．)）\\s]"
                    + "|(?i:article|section|clause|schedule|annex|appendix|exhibit|part)\\s+[\\dIVXA-Z]"
                    + "|附件|附表|附录|补充协议|补充条款|修订|修正|变更协议|(?i:supplement|amendment|side letter))");

    /** 文本每个 token 大约几个字符：中文约 1，英文约 3.5，按中文字符占比插值。 */
    public static double charsPerToken(String text) {
        if (text == null || text.isEmpty()) return 2.0;
        int step = Math.max(1, text.length() / 20_000);
        int cjk = 0;
        int seen = 0;
        for (int i = 0; i < text.length(); i += step) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) continue;
            seen++;
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HIRAGANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.KATAKANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HANGUL) cjk++;
        }
        double share = seen == 0 ? 0 : (double) cjk / seen;
        return share * 1.0 + (1 - share) * 3.5;
    }

    public static List<ExtractionPrompts.Window> split(String text, int windowChars, int overlap) {
        List<int[]> spans = new ArrayList<>();
        int len = text.length();
        if (len <= windowChars) {
            spans.add(new int[]{0, len});
        } else {
            int start = 0;
            while (start < len) {
                int end = Math.min(len, start + windowChars);
                if (end < len) end = cut(text, start, end);
                spans.add(new int[]{start, end});
                if (end >= len) break;
                int next = Math.max(start + 1, end - overlap);
                // 从一行的开头起读
                int nl = text.indexOf('\n', next);
                if (nl >= 0 && nl < end) next = nl + 1;
                start = next;
            }
        }
        List<ExtractionPrompts.Window> out = new ArrayList<>();
        for (int i = 0; i < spans.size(); i++) {
            int s = spans.get(i)[0];
            int e = spans.get(i)[1];
            String t = text.substring(s, e);
            out.add(new ExtractionPrompts.Window(i + 1, spans.size(), s, e, t, headings(t)));
        }
        return out;
    }

    /** 在窗口后 20% 里找切口：空行 > 换行 > 句末标点；都没有就硬切。 */
    static int cut(String text, int start, int end) {
        int floor = start + (int) ((end - start) * 0.8);
        int i = text.lastIndexOf("\n\n", end - 1);
        if (i >= floor) return i + 2;
        i = text.lastIndexOf('\n', end - 1);
        if (i >= floor) return i + 1;
        for (int k = end - 1; k >= floor; k--) {
            char c = text.charAt(k);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '.' || c == ';' || c == '!' || c == '?') return k + 1;
        }
        return end;
    }

    /** 窗口里看到的标题：前 6 个和后 6 个（中间省掉），每个截到 40 字。 */
    static List<String> headings(String t) {
        List<String> all = new ArrayList<>();
        for (String line : t.split("[\\n\\f]")) {
            String s = line.strip();
            if (s.isEmpty() || s.length() > 120) continue;
            Matcher m = HEADING.matcher(s);
            if (m.find()) all.add(s.length() > 40 ? s.substring(0, 40) : s);
        }
        if (all.size() <= MAX_HEADINGS) return all;
        List<String> out = new ArrayList<>(all.subList(0, MAX_HEADINGS / 2));
        out.add("…");
        out.addAll(all.subList(all.size() - MAX_HEADINGS / 2, all.size()));
        return out;
    }
}
