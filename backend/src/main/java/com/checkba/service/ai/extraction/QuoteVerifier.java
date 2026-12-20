// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 服务端逐字核验模型给的引文（dev-board#2506）。比对前两边同样归一：去掉空白与引号，全角 ASCII 转半角，
 * 中文句号顿号、各式破折号与括号统一，英文字母不分大小写（同插件 review-core.js normalizeWithMap 的思路）。
 * 找到了就给出原文里的那一段、所在页（按页读的 PDF）和一个能在编辑器里查到的定位句：
 * 原文同一段落里最长的一截（≤120 字）加上它是第几处出现（从文首数）。
 *
 * <p>模型用省略号略去中间的，按省略号拆开，各段须按顺序都找得到。
 */
public final class QuoteVerifier {

    /** 归一后少于这么多字的引文不算能核验（「是」「甲方」这类到处都有）。 */
    static final int MIN_CHARS = 4;
    static final int LOCATOR_MAX = 120;
    static final int QUOTE_MAX = 300;
    private static final Pattern ELLIPSIS = Pattern.compile("…+|\\.{3,}|⋯+");

    /** 归一后的文本与每个字符在原文里的下标。 */
    public record Normalized(String text, int[] map) {}

    /** 多文件组里单份成员文件在拼接正文中的区间与原始分页信息。 */
    public record FileSpan(Long fileId, String fileName, String locatorType, int start, int end,
                           DocumentReadService.RunText runText) {}

    /**
     * 一处核验通过的引文。text 是原文里的那段（≤300 字），locatorQuote 是定位句，occurrence 从 1 起。
     * 多文件组时另带 fileId / fileName / locatorType 指向该引文所属的具体成员文件。
     */
    public record Match(int start, int end, String text, String locatorQuote, int occurrence, Integer page,
                        Long fileId, String fileName, String locatorType, String cellAddress, String formula) {
        public Match(int start, int end, String text, String locatorQuote, int occurrence, Integer page,
                     Long fileId, String fileName, String locatorType) {
            this(start, end, text, locatorQuote, occurrence, page, fileId, fileName, locatorType, null, null);
        }
        public Match(int start, int end, String text, String locatorQuote, int occurrence, Integer page) {
            this(start, end, text, locatorQuote, occurrence, page, null, null, null);
        }
    }

    private final String original;
    private final Normalized norm;
    private final DocumentReadService.RunText pages;
    private final List<FileSpan> fileSpans;
    private final QuoteVerifier[] spanVerifiers;

    public QuoteVerifier(String text) {
        this(text, (DocumentReadService.RunText) null);
    }

    public QuoteVerifier(String text, DocumentReadService.RunText pages) {
        this.original = text == null ? "" : text;
        this.norm = normalize(this.original);
        this.pages = pages;
        this.fileSpans = null;
        this.spanVerifiers = null;
    }

    /** 多文件组核验器：在拼接全文中核验引文，再精确归属到所属成员文件及其页码与出现次序。 */
    public QuoteVerifier(String compositeText, List<FileSpan> fileSpans) {
        this.original = compositeText == null ? "" : compositeText;
        this.norm = normalize(this.original);
        this.pages = null;
        this.fileSpans = fileSpans == null || fileSpans.isEmpty() ? null : List.copyOf(fileSpans);
        this.spanVerifiers = this.fileSpans == null ? null : new QuoteVerifier[this.fileSpans.size()];
    }

    public String original() {
        return original;
    }

    /** 核验一条引文；找不到返回 null。 */
    public Match verify(String quote) {
        return find(quote, 1);
    }

    /** 优先在指定窗口区间 [rangeStart, rangeEnd] 内核验引文（避免多文件组中同句误归属到先出现的成员文件），找不到再退回全文首次匹配。 */
    public Match verifyInRange(String quote, int rangeStart, int rangeEnd) {
        if (rangeStart <= 0 && rangeEnd >= original.length()) return verify(quote);
        Match first = null;
        for (int occ = 1; occ <= 50; occ++) {
            Match m = find(quote, occ);
            if (m == null) break;
            if (first == null) first = m;
            if (m.start() >= rangeStart && m.end() <= rangeEnd) return m;
            if (m.start() > rangeEnd) break;
        }
        return first;
    }

    /** 第 occurrence 处（从 1 起）出现的位置；找不到返回 null。 */
    public Match find(String quote, int occurrence) {
        if (quote == null) return null;
        List<String> pieces = new ArrayList<>();
        for (String p : ELLIPSIS.split(quote)) {
            String n = normalize(p).text();
            if (!n.isEmpty()) pieces.add(n);
        }
        int total = pieces.stream().mapToInt(String::length).sum();
        if (pieces.isEmpty() || total < MIN_CHARS) return null;
        // 每段一个只往前走的 KMP 扫描器：插件可随意传引文（extract.passage），朴素的 indexOf 循环在 200 万字的正文上
        // 会退化成「首段的每处出现 × 扫到文末」，一次请求就能占满 CPU 几分钟。这里每段最多扫一遍全文。
        String text = norm.text();
        Scanner[] scan = new Scanner[pieces.size()];
        for (int i = 0; i < pieces.size(); i++) scan[i] = new Scanner(text, pieces.get(i));
        int from = 0;
        int seen = 0;
        while (true) {
            int at = scan[0].next(from);
            if (at < 0) return null;
            int end = at + pieces.get(0).length();
            boolean ok = true;
            int[][] spans = new int[pieces.size()][];
            spans[0] = new int[]{at, end};
            for (int i = 1; i < pieces.size(); i++) {
                int next = scan[i].next(end);
                // 后面这一段在这里之后再也没有：再往后的出现也不会有
                if (next < 0) return null;
                // 省略号略去的不该太长：两段相隔超过 2,000 字多半不是同一句
                if (next - end > 2000) {
                    ok = false;
                    break;
                }
                spans[i] = new int[]{next, next + pieces.get(i).length()};
                end = next + pieces.get(i).length();
            }
            if (ok && fileSpans != null) {
                int[] map = norm.map();
                int matchStart = map[spans[0][0]];
                int matchEnd = map[spans[spans.length - 1][1] - 1] + 1;
                if (spanContaining(matchStart, matchEnd) == null) ok = false;
            }
            if (ok && ++seen >= occurrence) return build(spans);
            from = at + 1;
        }
    }

    /**
     * 在 text 里按出现先后找 pattern（可重叠）的 KMP 扫描器。查询位置只增不减时（find 的用法），
     * 全部查询合计只扫一遍 text。
     */
    private static final class Scanner {
        private final String text;
        private final String pattern;
        private final int[] fail;
        private int pos;
        private int matched;
        private int last = -1;
        private boolean done;

        Scanner(String text, String pattern) {
            this.text = text;
            this.pattern = pattern;
            this.fail = new int[pattern.length()];
            for (int i = 1, k = 0; i < pattern.length(); i++) {
                while (k > 0 && pattern.charAt(i) != pattern.charAt(k)) k = fail[k - 1];
                if (pattern.charAt(i) == pattern.charAt(k)) k++;
                fail[i] = k;
            }
        }

        /** 起点 ≥ min 的第一处出现；没有返回 -1。min 须不小于上一次的 min。 */
        int next(int min) {
            if (last >= min) return last;
            while (!done) {
                last = advance();
                if (last < 0) done = true;
                else if (last >= min) return last;
            }
            return -1;
        }

        private int advance() {
            int m = pattern.length();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                while (matched > 0 && c != pattern.charAt(matched)) matched = fail[matched - 1];
                if (c == pattern.charAt(matched)) matched++;
                if (matched == m) {
                    matched = fail[m - 1];
                    return pos - m;
                }
            }
            return -1;
        }
    }

    private Match build(int[][] spans) {
        int[] map = norm.map();
        int start = map[spans[0][0]];
        int end = map[spans[spans.length - 1][1] - 1] + 1;
        String text;
        if (spans.length == 1 || end - start <= QUOTE_MAX) {
            text = original.substring(start, end);
        } else {
            StringBuilder sb = new StringBuilder();
            for (int[] s : spans) {
                if (sb.length() > 0) sb.append('…');
                sb.append(original, map[s[0]], map[s[1] - 1] + 1);
            }
            text = sb.toString();
        }
        text = text.replace('\f', '\n').strip();
        if (text.length() > QUOTE_MAX) text = cutAtBoundary(text, QUOTE_MAX);
        // 定位句：最长那段引文里、同一段落内最长的一截
        int[] best = spans[0];
        for (int[] s : spans) if (s[1] - s[0] > best[1] - best[0]) best = s;
        int bs = map[best[0]];
        int be = map[best[1] - 1] + 1;
        String piece = original.substring(bs, be);
        int segStart = 0;
        int bestLen = -1;
        int bestStart = 0;
        int bestEnd = 0;
        boolean paged = pages != null && pages.pageStarts() != null && pages.pageStarts().length > 0;
        for (int i = 0; i <= piece.length(); i++) {
            // 按页读的 PDF 每行末都有换行：句子没说完的换行是排版折行，不是分段（film round 2 #16：定位句停在「…但违约金总额不超」）
            if (i == piece.length() || piece.charAt(i) == '\f'
                    || ((piece.charAt(i) == '\n' || piece.charAt(i) == '\r') && !(paged && softWrap(piece, i)))) {
                String seg = piece.substring(segStart, i).strip();
                if (seg.length() > bestLen) {
                    bestLen = seg.length();
                    int lead = piece.substring(segStart, i).indexOf(seg);
                    bestStart = segStart + Math.max(0, lead);
                    bestEnd = bestStart + seg.length();
                }
                segStart = i + 1;
            }
        }
        String locator = piece.substring(bestStart, bestEnd);
        if (paged) locator = joinWraps(locator);
        if (locator.length() > LOCATOR_MAX) {
            // 截在句末或分句处；实在没有才退到整词（film #8：「…prior written con|sent」，round 2 #16：「…总额不超」）
            locator = cutAtBoundary(locator, LOCATOR_MAX);
        }
        int locatorAbs = bs + bestStart;
        FileSpan span = spanContaining(start, end);
        if (span != null) {
            int localStart = Math.max(0, start - span.start());
            int localLocatorAbs = Math.max(0, locatorAbs - span.start());
            Integer page = span.runText() == null ? null : span.runText().pageOf(localStart);
            QuoteVerifier localVerifier = verifierForSpan(span);
            int occurrence = localVerifier != null ? localVerifier.occurrenceOf(locator, localLocatorAbs) : 1;
            var cell = span.runText() == null ? null : span.runText().cellAt(localStart, end - span.start());
            return new Match(start, end, text, locator, occurrence, page, span.fileId(), span.fileName(), span.locatorType(),
                    cell == null ? null : cell.address(), cell == null ? null : cell.formula());
        }
        int occurrence = occurrenceOf(locator, locatorAbs);
        Integer page = pages == null ? null : pages.pageOf(start);
        var cell = pages == null ? null : pages.cellAt(start, end);
        return new Match(start, end, text, locator, occurrence, page, null, null, null,
                cell == null ? null : cell.address(), cell == null ? null : cell.formula());
    }

    /** 仅当整个引文区间 [start, end) 严格落在同一份成员文件正文内时才返回该成员（拒绝跨文件拼接与合成标题）。 */
    private FileSpan spanContaining(int start, int end) {
        if (fileSpans == null) return null;
        for (FileSpan s : fileSpans) {
            if (start >= s.start() && end <= s.end()) return s;
        }
        return null;
    }

    private QuoteVerifier verifierForSpan(FileSpan span) {
        if (fileSpans == null || spanVerifiers == null || span.runText() == null || span.runText().text() == null) return null;
        int idx = fileSpans.indexOf(span);
        if (idx < 0) return null;
        QuoteVerifier v = spanVerifiers[idx];
        if (v == null) {
            v = new QuoteVerifier(span.runText().text(), span.runText());
            spanVerifiers[idx] = v;
        }
        return v;
    }

    private static final String SENTENCE_END = "。！？；;!?";
    private static final String CLAUSE_END = "，,、：:";

    /** 换行前一个非空白字符不是句末标点：PDF 的排版折行。 */
    static boolean softWrap(String s, int nl) {
        int i = nl - 1;
        while (i >= 0 && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\r')) i--;
        if (i < 0) return false;
        char c = s.charAt(i);
        return SENTENCE_END.indexOf(c) < 0 && c != '.' && c != ':' && c != '：';
    }

    /** 折行接回一行：中日文之间直接接上，其余补一个空格。定位时两边都去空白，接法不影响查找。 */
    static String joinWraps(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\n' && c != '\r') {
                sb.append(c);
                continue;
            }
            while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') sb.setLength(sb.length() - 1);
            int j = i + 1;
            while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
            if (sb.length() > 0 && j < s.length() && !(cjk(sb.charAt(sb.length() - 1)) && cjk(s.charAt(j)))) sb.append(' ');
            i = j - 1;
        }
        return sb.toString();
    }

    private static boolean cjk(char c) {
        if (Character.isWhitespace(c)) return false;
        Character.UnicodeScript sc = Character.UnicodeScript.of(c);
        return sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA
                || (c >= '\u3000' && c <= '\u303f') || (c >= '\uff00' && c <= '\uffef');
    }

    /**
     * 截到最多 max 字，截在句末（。；!? 等）或分句（，、：）之后，不停在半句话上（film round 2 #16）。后一半里都没有标点才退到整词。
     */
    static String cutAtBoundary(String s, int max) {
        if (s.length() <= max) return s;
        for (int i = max - 1; i > max / 2; i--) if (SENTENCE_END.indexOf(s.charAt(i)) >= 0 || sentenceDot(s, i)) return s.substring(0, i + 1).strip();
        for (int i = max - 1; i > max / 2; i--) if (CLAUSE_END.indexOf(s.charAt(i)) >= 0 && !(i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
            return s.substring(0, i + 1).strip();
        }
        return cutAtWord(s, max);
    }

    /** 英文句号：后面是空白或结尾（不是 5.1、e.g. 中间的点）。 */
    private static boolean sentenceDot(String s, int i) {
        return s.charAt(i) == '.' && (i + 1 >= s.length() || Character.isWhitespace(s.charAt(i + 1)))
                && i > 0 && Character.isLetter(s.charAt(i - 1)) && !(i > 1 && s.charAt(i - 2) == '.');
    }

    /**
     * 截到最多 max 字：落在一个用空格分词的词中间（拉丁、西里尔、希腊、阿拉伯等）就退到这个词之前；
     * 中日文、泰文等不用空格分词的按字截。退得太多（超过一半）就照字截。
     */
    static String cutAtWord(String s, int max) {
        if (s.length() <= max) return s;
        int cut = max;
        if (wordChar(s.charAt(max - 1)) && wordChar(s.charAt(max))) {
            int i = max - 1;
            while (i > max / 2 && wordChar(s.charAt(i))) i--;
            if (i > max / 2) cut = i + 1;
        }
        return s.substring(0, cut).strip();
    }

    private static boolean wordChar(char c) {
        if (!Character.isLetterOrDigit(c)) return c == '\'' || c == '\u2019';
        Character.UnicodeScript sc = Character.UnicodeScript.of(c);
        return sc != Character.UnicodeScript.HAN && sc != Character.UnicodeScript.HIRAGANA && sc != Character.UnicodeScript.KATAKANA
                && sc != Character.UnicodeScript.THAI && sc != Character.UnicodeScript.LAO && sc != Character.UnicodeScript.KHMER
                && sc != Character.UnicodeScript.MYANMAR;
    }

    /** locator 在原文里第几处出现（按归一后的文本数，数到 absStart 这一处为止）。 */
    private int occurrenceOf(String locator, int absStart) {
        String n = normalize(locator).text();
        if (n.isEmpty()) return 1;
        int target = normIndexAtOrAfter(absStart);
        int count = 0;
        Scanner scan = new Scanner(norm.text(), n);
        for (int at = scan.next(0); at >= 0 && at <= target; at = scan.next(at + 1)) count++;
        return Math.max(1, count);
    }

    private int normIndexAtOrAfter(int abs) {
        int[] map = norm.map();
        int lo = 0;
        int hi = map.length - 1;
        int ans = map.length;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (map[mid] >= abs) {
                ans = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return ans;
    }

    /** 原文第 occurrence 处引文前后各取若干字（extract.passage）。 */
    public String[] passage(String quote, int occurrence, int before, int after) {
        Match m = find(quote, occurrence);
        if (m == null) return null;
        int b = Math.max(0, m.start() - before);
        int a = Math.min(original.length(), m.end() + after);
        return new String[]{original.substring(b, m.start()).replace('\f', '\n'),
                original.substring(m.start(), m.end()).replace('\f', '\n'),
                original.substring(m.end(), a).replace('\f', '\n'),
                m.page() == null ? null : String.valueOf(m.page())};
    }

    // ------------------------------------------------------------------ normalisation

    public static Normalized normalize(String s) {
        if (s == null) return new Normalized("", new int[0]);
        StringBuilder sb = new StringBuilder(s.length());
        int[] map = new int[s.length()];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = fold(s.charAt(i));
            if (c == 0) continue;
            sb.append(c);
            map[n++] = i;
        }
        int[] trimmed = new int[n];
        System.arraycopy(map, 0, trimmed, 0, n);
        return new Normalized(sb.toString(), trimmed);
    }

    /** 0 = 丢掉这个字符。 */
    static char fold(char c) {
        if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\f' || c == '\u200b' || c == '\ufeff') return 0;
        switch (c) {
            case '"': case '\'': case '`': case '\u00b4':
            case '\u201c': case '\u201d': case '\u2018': case '\u2019': case '\u201e': case '\u201a':
            case '\u300c': case '\u300d': case '\u300e': case '\u300f': case '\uff02': case '\uff07':
            case '\u00ab': case '\u00bb':
                return 0;
            case '\u3002': return '.';
            case '\u3001': return ',';
            case '\u2010': case '\u2011': case '\u2012': case '\u2013': case '\u2014': case '\u2015': case '\u2212': case '\uff0d':
                return '-';
            case '\u3010': case '\u3014': return '[';
            case '\u3011': case '\u3015': return ']';
            default:
                break;
        }
        if (c >= '\uff01' && c <= '\uff5e') c = (char) (c - 0xFEE0);
        if (c >= 'A' && c <= 'Z') c = (char) (c + 32);
        return c;
    }
}
