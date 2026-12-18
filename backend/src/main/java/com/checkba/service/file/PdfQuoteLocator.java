// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.file;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 在 PDF 文字层里找一段引文，回答它在第几页、页面上哪几行（dev-board#2506）。
 *
 * <p>给「打开证据定位」用：插件引文、依据窗格、AI 引用带着 {@code {type:'pdf', quote}} 打开 PDF 时，
 * 内置阅读器没有可编程的查找接口，宿主据此拼 {@code #page=N} 并在定位卡上画出引文的位置。
 *
 * <p>匹配口径：去掉全部空白（PDF 排版硬换行、词间距是否落成空格字符都不可靠），逐字做兼容分解
 * （全角半角、连字 ﬁ）、弯引号与各式横线归一、拉丁字母不分大小写。字符序列与 PDFBox 的
 * {@link TextPosition} 一一对应，命中后按行聚成矩形。
 *
 * <p>坐标：0..1，左上角为原点，相对页面宽高。旋转页只回页码不回矩形（版面方向换算不可靠，
 * 画错位置比不画更坏）。没有文字层的扫描件自然找不到，不抛错（{@link Result#hasText()} 为 false）。只读，不写任何文件。
 *
 * <p>开销有上限：只扫前 {@link #MAX_PAGES} 页、总耗时 {@link #TIME_BUDGET_MS} 毫秒，整份文档只抽一遍文字
 * （一个 stripper 顺序走完，命中即停），解析出的流缓存在临时文件而不是堆里。超出上限时 {@code truncated}。
 */
public final class PdfQuoteLocator {

    /** 引文上限，与接口一致：再长的引文定位没有意义，也挡住拿超长串折腾解析。 */
    public static final int MAX_QUOTE_CHARS = 500;
    /** 最多扫这么多页；再往后的页不查（truncated）。 */
    public static final int MAX_PAGES = 2000;
    /** 单次定位的抽字时间预算；超时停在已扫到的页（truncated）。 */
    public static final long TIME_BUDGET_MS = 10_000;

    private PdfQuoteLocator() {}

    /** 一行上的引文框，0..1，左上原点；page 1 起。 */
    public record Rect(int page, double x, double y, double w, double h) {}

    /**
     * @param page      命中页（1 起）；没找到为 null
     * @param rects     该处引文的行矩形；旋转页为空
     * @param rotated   命中页是旋转页
     * @param hasText   扫到的页里有文字层（false = 扫描件之类，「没找到」不代表引文不在里面）
     * @param truncated 页数或时间超出上限，后面的页没查
     */
    public record Result(Integer page, List<Rect> rects, boolean rotated, boolean hasText, boolean truncated) {
        static Result notFound(boolean hasText, boolean truncated) { return new Result(null, List.of(), false, hasText, truncated); }
        public boolean found() { return page != null; }
        Result withScan(boolean truncated) { return new Result(page, rects, rotated, true, truncated); }
    }

    /**
     * @param pageHint   定位符自带的页码（1 起），先查这一页；可空
     * @param occurrence 全文第几处（1 起）；可空。不足这么多处时回落到 pageHint 页的第一处或全文第一处
     */
    public static Result locate(byte[] pdf, String quote, Integer pageHint, Integer occurrence) throws IOException {
        // 解析出的流走临时文件，不在堆里再复制一份
        try (PDDocument doc = Loader.loadPDF(pdf, null, null, null, IOUtils.createTempFileOnlyStreamCache())) {
            return locate(doc, quote, pageHint, occurrence);
        }
    }

    public static Result locate(PDDocument doc, String quote, Integer pageHint, Integer occurrence) throws IOException {
        return locate(doc, quote, pageHint, occurrence, MAX_PAGES, TIME_BUDGET_MS);
    }

    static Result locate(PDDocument doc, String quote, Integer pageHint, Integer occurrence, int maxPages, long budgetMs) throws IOException {
        String target = fold(quote);
        if (target.isEmpty()) return Result.notFound(false, false);
        int pageCount = doc.getNumberOfPages();
        int lastPage = Math.min(pageCount, Math.max(1, maxPages)); // 1 起，含
        Integer hint = pageHint != null && pageHint >= 1 && pageHint <= lastPage ? pageHint - 1 : null;
        int wanted = occurrence != null && occurrence >= 1 ? occurrence : 0;
        long deadline = System.currentTimeMillis() + Math.max(0, budgetMs);
        boolean[] hasText = {false};

        Result[] first = {null}, firstOnHint = {null}, chosen = {null};
        int[] seen = {0};
        final Integer hintPage = hint;
        Predicate<PageText> onPage = text -> {
            if (!text.chars.isEmpty()) hasText[0] = true;
            int idx = text.chars.indexOf(target);
            while (idx >= 0) {
                seen[0]++;
                Result r = toResult(doc, text.index, text.positions.subList(idx, idx + target.length()));
                if (first[0] == null) first[0] = r;
                if (firstOnHint[0] == null && hintPage != null && hintPage == text.index) firstOnHint[0] = r;
                if (wanted == 0 || seen[0] == wanted) { chosen[0] = r; return true; }
                idx = text.chars.indexOf(target, idx + 1);
            }
            return false;
        };
        boolean timedOut = false;
        try {
            // 没指定第几处：定位符的页码最可信，先单独抽那一页；全文扫描时跳过它，不抽第二遍
            boolean hintFirst = wanted == 0 && hint != null;
            if (hintFirst) extract(doc, hint + 1, hint + 1, -1, deadline, onPage);
            if (chosen[0] == null) extract(doc, 1, lastPage, hintFirst ? hint : -1, deadline, onPage);
        } catch (OutOfBudget e) {
            timedOut = true;
        }
        boolean truncated = timedOut || lastPage < pageCount;
        if (chosen[0] != null) return chosen[0];
        if (firstOnHint[0] != null) return firstOnHint[0].withScan(truncated);
        if (first[0] != null) return first[0].withScan(truncated);
        return Result.notFound(hasText[0], truncated);
    }

    private static Result toResult(PDDocument doc, int pi, List<TextPosition> hit) {
        int rotation = ((doc.getPage(pi).getRotation() % 360) + 360) % 360;
        if (rotation != 0) return new Result(pi + 1, List.of(), true, true, false);
        return new Result(pi + 1, lineRects(pi + 1, hit), false, true, false);
    }

    /** 按行分组（基线跳变超过字高的七成算换行），每行一个外接框。 */
    private static List<Rect> lineRects(int page, List<TextPosition> hit) {
        List<Rect> rects = new ArrayList<>();
        List<TextPosition> line = new ArrayList<>();
        TextPosition prev = null;
        for (TextPosition tp : hit) {
            if (tp == prev) continue; // 一个 TextPosition 展开成多个字符（连字）时只算一次
            if (!line.isEmpty() && Math.abs(tp.getYDirAdj() - line.get(0).getYDirAdj()) > tp.getHeightDir() * 0.7f + 1f) {
                rects.add(rectOf(page, line));
                line.clear();
            }
            line.add(tp);
            prev = tp;
        }
        if (!line.isEmpty()) rects.add(rectOf(page, line));
        return rects;
    }

    private static Rect rectOf(int page, List<TextPosition> line) {
        float pw = line.get(0).getPageWidth(), ph = line.get(0).getPageHeight();
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, top = Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
        for (TextPosition tp : line) {
            // XDirAdj / YDirAdj 已是左上原点（YDirAdj 是基线到页顶的距离）
            minX = Math.min(minX, tp.getXDirAdj());
            maxX = Math.max(maxX, tp.getXDirAdj() + tp.getWidthDirAdj());
            top = Math.min(top, tp.getYDirAdj() - tp.getHeightDir());
            bottom = Math.max(bottom, tp.getYDirAdj());
        }
        if (!(pw > 0) || !(ph > 0)) return new Rect(page, 0, 0, 0, 0);
        double x0 = clamp(minX / pw), x1 = clamp(maxX / pw), y0 = clamp(top / ph), y1 = clamp(bottom / ph);
        return new Rect(page, x0, y0, Math.max(0, x1 - x0), Math.max(0, y1 - y0));
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }

    // ---------- 页文字：去空白、逐字归一，字符与 TextPosition 一一对应 ----------

    /** index 0 起。 */
    private record PageText(int index, String chars, List<TextPosition> positions) {}

    private static final class OutOfBudget extends RuntimeException {
        OutOfBudget() { super(null, null, false, false); }
    }

    private static final class Stop extends RuntimeException {
        Stop() { super(null, null, false, false); }
    }

    /**
     * 一个 stripper 顺序抽 [from, to] 页（1 起），每抽完一页交给 onPage；onPage 回 true 就停。
     * skipIndex（0 起）那一页不抽。超出 deadline 抛 {@link OutOfBudget}。
     */
    private static void extract(PDDocument doc, int from, int to, int skipIndex, long deadline,
                                Predicate<PageText> onPage) throws IOException {
        Collector c = new Collector(skipIndex, deadline, onPage);
        c.setSortByPosition(true);
        c.setStartPage(from);
        c.setEndPage(to);
        try {
            c.getText(doc);
        } catch (Stop stop) {
            // 命中即停
        }
    }

    private static final class Collector extends PDFTextStripper {
        private final int skipIndex;
        private final long deadline;
        private final Predicate<PageText> onPage;
        private StringBuilder chars = new StringBuilder();
        private List<TextPosition> positions = new ArrayList<>();

        Collector(int skipIndex, long deadline, Predicate<PageText> onPage) {
            super();
            this.skipIndex = skipIndex;
            this.deadline = deadline;
            this.onPage = onPage;
        }

        @Override
        public void processPage(PDPage page) throws IOException {
            if (getCurrentPageNo() - 1 == skipIndex) return;
            if (System.currentTimeMillis() >= deadline) throw new OutOfBudget();
            super.processPage(page);
        }

        @Override
        protected void startPage(PDPage page) {
            chars = new StringBuilder();
            positions = new ArrayList<>();
        }

        @Override
        protected void endPage(PDPage page) {
            if (onPage.test(new PageText(getCurrentPageNo() - 1, chars.toString(), positions))) throw new Stop();
        }

        @Override
        protected void writeString(String string, List<TextPosition> textPositions) {
            for (TextPosition tp : textPositions) {
                String folded = fold(tp.getUnicode());
                for (int i = 0; i < folded.length(); i++) {
                    char ch = folded.charAt(i);
                    // 分解形（e + 组合重音分成两个 TextPosition）与引文一侧的合成形对齐：能合成就并进前一个字
                    if (isMark(ch) && !chars.isEmpty()) {
                        String composed = Normalizer.normalize("" + chars.charAt(chars.length() - 1) + ch, Normalizer.Form.NFC);
                        if (composed.length() == 1) { chars.setCharAt(chars.length() - 1, composed.charAt(0)); continue; }
                    }
                    chars.append(ch);
                    positions.add(tp);
                }
            }
        }

        // 换行与词间分隔都不进序列：引文与页面两边一样去掉空白再比
        @Override protected void writeLineSeparator() {}
        @Override protected void writeWordSeparator() {}
    }

    private static boolean isMark(char ch) {
        int t = Character.getType(ch);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK || t == Character.ENCLOSING_MARK;
    }

    /** 整串先 NFKC 合成（分解形重音与合成形对齐）+ 去空白 + 逐字兼容分解 + 引号横线归一 + 小写。 */
    static String fold(String s) {
        if (s == null || s.isEmpty()) return "";
        s = Normalizer.normalize(s, Normalizer.Form.NFKC);
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            String n = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC);
            for (int i = 0; i < n.length(); i++) {
                char ch = n.charAt(i);
                if (Character.isWhitespace(ch) || Character.isSpaceChar(ch) || ch == '\u200B' || ch == '\uFEFF') continue;
                switch (ch) {
                    case '\u2018', '\u2019', '\u201A', '\u2032' -> ch = '\'';
                    case '\u201C', '\u201D', '\u201E', '\u2033' -> ch = '"';
                    case '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2212' -> ch = '-';
                    default -> ch = Character.toLowerCase(ch);
                }
                out.append(ch);
            }
        });
        return out.toString();
    }
}
