// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.file;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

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
 * 画错位置比不画更坏）。没有文字层的扫描件自然找不到，不抛错。只读，不写任何文件。
 */
public final class PdfQuoteLocator {

    /** 引文上限，与接口一致：再长的引文定位没有意义，也挡住拿超长串折腾解析。 */
    public static final int MAX_QUOTE_CHARS = 500;

    private PdfQuoteLocator() {}

    /** 一行上的引文框，0..1，左上原点；page 1 起。 */
    public record Rect(int page, double x, double y, double w, double h) {}

    /**
     * @param page    命中页（1 起）；没找到为 null
     * @param rects   该处引文的行矩形；旋转页为空
     * @param rotated 命中页是旋转页
     */
    public record Result(Integer page, List<Rect> rects, boolean rotated) {
        static Result notFound() { return new Result(null, List.of(), false); }
        public boolean found() { return page != null; }
    }

    /**
     * @param pageHint   定位符自带的页码（1 起），先查这一页；可空
     * @param occurrence 全文第几处（1 起）；可空。不足这么多处时回落到 pageHint 页的第一处或全文第一处
     */
    public static Result locate(byte[] pdf, String quote, Integer pageHint, Integer occurrence) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return locate(doc, quote, pageHint, occurrence);
        }
    }

    public static Result locate(PDDocument doc, String quote, Integer pageHint, Integer occurrence) throws IOException {
        String target = fold(quote);
        if (target.isEmpty()) return Result.notFound();
        int pageCount = doc.getNumberOfPages();
        Integer hint = pageHint != null && pageHint >= 1 && pageHint <= pageCount ? pageHint - 1 : null;
        int wanted = occurrence != null && occurrence >= 1 ? occurrence : 0;

        // 没指定第几处：定位符的页码最可信，先在那一页找
        if (wanted == 0 && hint != null) {
            Result onHint = firstOnPage(doc, hint, target);
            if (onHint != null) return onHint;
        }
        Result first = null, firstOnHint = null;
        int seen = 0;
        for (int pi = 0; pi < pageCount; pi++) {
            PageText text = pageText(doc, pi);
            int idx = text.chars.indexOf(target);
            while (idx >= 0) {
                seen++;
                Result r = toResult(doc, pi, text.positions.subList(idx, idx + target.length()));
                if (first == null) first = r;
                if (firstOnHint == null && hint != null && hint == pi) firstOnHint = r;
                if (wanted == 0 || seen == wanted) return r;
                idx = text.chars.indexOf(target, idx + 1);
            }
        }
        if (firstOnHint != null) return firstOnHint;
        return first != null ? first : Result.notFound();
    }

    private static Result firstOnPage(PDDocument doc, int pi, String target) throws IOException {
        PageText text = pageText(doc, pi);
        int idx = text.chars.indexOf(target);
        return idx < 0 ? null : toResult(doc, pi, text.positions.subList(idx, idx + target.length()));
    }

    private static Result toResult(PDDocument doc, int pi, List<TextPosition> hit) {
        int rotation = ((doc.getPage(pi).getRotation() % 360) + 360) % 360;
        if (rotation != 0) return new Result(pi + 1, List.of(), true);
        return new Result(pi + 1, lineRects(pi + 1, hit), false);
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

    private record PageText(String chars, List<TextPosition> positions) {}

    private static PageText pageText(PDDocument doc, int pi) throws IOException {
        Collector c = new Collector();
        c.setSortByPosition(true);
        c.setStartPage(pi + 1);
        c.setEndPage(pi + 1);
        c.getText(doc);
        return new PageText(c.chars.toString(), c.positions);
    }

    private static final class Collector extends PDFTextStripper {
        final StringBuilder chars = new StringBuilder();
        final List<TextPosition> positions = new ArrayList<>();

        Collector() { super(); }

        @Override
        protected void writeString(String string, List<TextPosition> textPositions) {
            for (TextPosition tp : textPositions) {
                String folded = fold(tp.getUnicode());
                for (int i = 0; i < folded.length(); i++) {
                    chars.append(folded.charAt(i));
                    positions.add(tp);
                }
            }
        }

        // 换行与词间分隔都不进序列：引文与页面两边一样去掉空白再比
        @Override protected void writeLineSeparator() {}
        @Override protected void writeWordSeparator() {}
    }

    /** 去空白 + 逐字兼容分解 + 引号横线归一 + 小写。 */
    static String fold(String s) {
        if (s == null || s.isEmpty()) return "";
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
