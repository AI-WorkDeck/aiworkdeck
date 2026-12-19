// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util.style;

import java.util.ArrayList;
import java.util.List;

/**
 * 生成文档里表格的列宽与行高估算（dev-board#2516）。纯函数，单位 twips。
 *
 * <p>flexmark 渲染出的表格没有 tblGrid、tblW=auto，编辑器把每列分得一样宽：「序号」和「说明」一样宽，
 * 说明列成了又高又窄的一条。这里按内容算列宽：短列（序号、风险等级、出处这种，最长内容不超过
 * {@link #SHORT_EM} 个字）不折行，长文列拿走余下的宽度；总宽 = 可用版心宽。
 *
 * <p>字宽按「中文/全角 1 个字宽，其余 0.55 个字宽」估，不量真实字形——够分出谁窄谁宽就行。
 */
public final class TableLayout {

    private TableLayout() {}

    /** 最长内容不超过这么多字宽的列算短列：不折行，也不分多余宽度。 */
    static final double SHORT_EM = 10;
    /** 表头尽量不折行，但超过这个字宽的长表头允许折。 */
    static final double HEADER_NOWRAP_EM = 8;
    /** 任何列不窄于两个字宽。 */
    static final double MIN_EM = 2;
    /** 长文列（会折行的列）至少这么宽，避免挤成一条。 */
    static final double PROSE_MIN_EM = 6;
    /** 每列多留的字宽：粗体表头、字形比估算宽时不至于刚好差一点折行（Word 下「序号」会折成两行）。 */
    static final double SLACK_EM = 0.6;
    /** 不可断长串（网址、文件名、编号）最多按这么宽算下限，再长就让它在格里折行。 */
    static final double TOKEN_CAP_EM = 10;
    /** 版心不够、要压缩时，长文列争取到的宽度上限（按内容宽，不超过这个字宽）。 */
    static final double PROSE_WANT_EM = 30;

    /** 表格的一格：文字（格内换行用 \n）与横跨的网格列数（gridSpan，缺省 1）。 */
    public record Cell(String text, int span) {
        public Cell { if (text == null) text = ""; if (span < 1) span = 1; }
        public static Cell of(String text) { return new Cell(text, 1); }
    }

    /** 估算字宽（以字号为 1）。 */
    public static double ems(String s) {
        if (s == null) return 0;
        double w = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            w += isWide(cp) ? 1.0 : 0.55;
        }
        return w;
    }

    private static boolean isWide(int cp) {
        Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
        if (sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA
                || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HANGUL) return true;
        return (cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFF60) || (cp >= 0xFFE0 && cp <= 0xFFE6)
                || cp == 0x2014 || cp == 0x2026 || cp == 0x201C || cp == 0x201D || cp == 0x2018 || cp == 0x2019;
    }

    /**
     * 不能在中间折行的最长一段：连续的非空白西文（数字、金额、英文词）；中文每个字都可断。
     * 网址、路径、文件名、编号里的 / \\ - _ ? & = 后面可以断。
     */
    static double longestUnbreakable(String s) {
        if (s == null) return 0;
        double best = 0, run = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) { run = 0; continue; }
            if (isWide(cp)) { run = 0; best = Math.max(best, 1.0); continue; }
            run += 0.55;
            best = Math.max(best, run);
            if (cp == '/' || cp == '\\' || cp == '-' || cp == '_' || cp == '?' || cp == '&' || cp == '=') run = 0;
        }
        return best;
    }

    /** 不带空白、不含中文、又长过 {@link #TOKEN_CAP_EM} 的一串（网址、文件名、linkKey）。 */
    static boolean isIdentifier(String line) {
        if (line.isEmpty()) return false;
        for (int i = 0; i < line.length(); ) {
            int cp = line.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || isWide(cp)) return false;
        }
        return ems(line) > TOKEN_CAP_EM;
    }

    /** 每格只占一列时的便捷写法。 */
    public static List<Long> contentWidths(List<List<String>> rows, int headerRows, double fontPt,
                                           long available, long cellPadding) {
        List<List<Cell>> cells = new ArrayList<>();
        for (List<String> r : rows) {
            List<Cell> out = new ArrayList<>();
            for (String t : r) out.add(Cell.of(t));
            cells.add(out);
        }
        return contentWidthsOf(cells, headerRows, fontPt, available, cellPadding);
    }

    /** 表格的网格列数：每行各格 span 之和的最大值。 */
    public static int gridColumns(List<List<Cell>> rows) {
        int cols = 0;
        for (List<Cell> r : rows) {
            int n = 0;
            for (Cell c : r) n += c.span();
            cols = Math.max(cols, n);
        }
        return cols;
    }

    /**
     * 按内容算列宽。
     *
     * <p>跨列的格（合并单元格）不参与单列的宽度测量，免得「合计」那一长行把第一列撑宽。
     *
     * <p>每列有三档宽度：硬下限（再窄就挤成一条）、软下限（短列整行放下、长文列 {@link #PROSE_MIN_EM}）、
     * 内容宽。版心放得下内容宽就按内容宽并把多余宽度给长文列；放得下软下限就在软下限与内容宽之间按比例取；
     * 连软下限都放不下时，短列先让出（可以折行），长文列向 {@link #PROSE_WANT_EM} 争取，任何长文列不低于硬下限。
     *
     * @param rows        每行每格（文字 + 跨列数）
     * @param headerRows  表头行数
     * @param fontPt      单元格字号
     * @param available   可用总宽（版心宽减表格缩进）
     * @param cellPadding 单元格左右内边距之和
     * @return 每个网格列的宽度，和恰为 {@code available}；没有列时返回空列表
     */
    public static List<Long> contentWidthsOf(List<List<Cell>> rows, int headerRows, double fontPt,
                                             long available, long cellPadding) {
        int cols = gridColumns(rows);
        List<Long> out = new ArrayList<>();
        if (cols == 0 || available <= 0) return out;
        double emTw = fontPt * 20;
        double[] header = new double[cols], content = new double[cols], token = new double[cols];
        for (int ri = 0; ri < rows.size(); ri++) {
            int g = 0;
            for (Cell cell : rows.get(ri)) {
                if (cell.span() == 1 && g < cols) {
                    for (String line : cell.text().split("\n")) {
                        double e = ems(line.trim());
                        // 整行是网址、文件名、编号这类不带空格的西文长串：按上限算宽，让它在格里折行
                        if (isIdentifier(line.trim())) e = Math.min(e, TOKEN_CAP_EM);
                        if (ri < headerRows) header[g] = Math.max(header[g], e);
                        else content[g] = Math.max(content[g], e);
                        token[g] = Math.max(token[g], Math.min(TOKEN_CAP_EM, longestUnbreakable(line)));
                    }
                }
                g += cell.span();
            }
        }
        double[] hard = new double[cols], soft = new double[cols], want = new double[cols], max = new double[cols];
        boolean[] shortCol = new boolean[cols];
        for (int c = 0; c < cols; c++) {
            double maxEm = Math.max(Math.max(header[c], content[c]), MIN_EM);
            shortCol[c] = maxEm <= SHORT_EM;
            double hardEm = Math.max(MIN_EM, token[c]);
            double softEm = Math.max(hardEm, Math.min(header[c], HEADER_NOWRAP_EM));
            double wantEm;
            if (shortCol[c]) {
                softEm = maxEm;
                wantEm = softEm;
            } else {
                double proseMin = Math.min(maxEm, PROSE_MIN_EM);
                hardEm = Math.max(hardEm, proseMin);
                softEm = Math.max(softEm, proseMin);
                wantEm = Math.max(softEm, Math.min(maxEm, PROSE_WANT_EM));
            }
            hard[c] = (hardEm + SLACK_EM) * emTw + cellPadding;
            soft[c] = (softEm + SLACK_EM) * emTw + cellPadding;
            want[c] = (wantEm + SLACK_EM) * emTw + cellPadding;
            max[c] = (maxEm + SLACK_EM) * emTw + cellPadding;
        }
        double sumHard = sum(hard), sumSoft = sum(soft), sumWant = sum(want), sumMax = sum(max);
        double[] w = new double[cols];
        if (sumMax <= available) {
            // 内容都放得下：多出来的宽度给长文列；全是短列就按内容比例摊开
            double weight = 0;
            for (int c = 0; c < cols; c++) if (!shortCol[c]) weight += max[c];
            boolean allShort = weight == 0;
            if (allShort) weight = sumMax;
            double extra = available - sumMax;
            for (int c = 0; c < cols; c++) {
                double share = allShort || !shortCol[c] ? max[c] / weight : 0;
                w[c] = max[c] + extra * share;
            }
        } else if (sumSoft <= available && !proseNarrowest(interpolate(soft, max, available), shortCol)) {
            w = interpolate(soft, max, available);
        } else if (sumHard <= available) {
            // 软下限放不下（或放下了但长文列会比短列还窄）：从硬下限出发，按各列「还想要多少」摊剩余宽度，
            // 短列折行、长文列不被挤成一条
            w = sumWant <= available ? interpolate(want, max, available) : interpolate(hard, want, available);
        } else {
            for (int c = 0; c < cols; c++) w[c] = hard[c] * available / sumHard;
        }
        long total = 0;
        for (int c = 0; c < cols; c++) { long v = Math.max(1, Math.round(w[c])); out.add(v); total += v; }
        // 取整误差记到最宽的一列上，总宽严格等于 available
        int widest = 0;
        for (int c = 1; c < cols; c++) if (out.get(c) > out.get(widest)) widest = c;
        out.set(widest, out.get(widest) + (available - total));
        return out;
    }

    /** 从 from 到 to 按同一比例取，使总和等于 available（调用方保证 sum(from) <= available < sum(to)）。 */
    private static double[] interpolate(double[] from, double[] to, long available) {
        double room = available - sum(from), span = sum(to) - sum(from);
        double[] w = new double[from.length];
        for (int c = 0; c < w.length; c++) w[c] = from[c] + (span <= 0 ? 0 : (to[c] - from[c]) * room / span);
        return w;
    }

    /** 有长文列比某个短列还窄：短列保住整行的代价是把长文挤成一条，这时改让短列折行。 */
    private static boolean proseNarrowest(double[] w, boolean[] shortCol) {
        double minProse = Double.MAX_VALUE, maxShort = 0;
        for (int c = 0; c < w.length; c++) {
            if (shortCol[c]) maxShort = Math.max(maxShort, w[c]);
            else minProse = Math.min(minProse, w[c]);
        }
        return minProse < maxShort;
    }

    private static double sum(double[] a) {
        double s = 0;
        for (double v : a) s += v;
        return s;
    }

    /** 一格占的宽度：所跨各网格列之和。 */
    public static long spanWidth(List<Long> widths, int firstColumn, int span) {
        long w = 0;
        for (int c = firstColumn; c < firstColumn + span && c < widths.size(); c++) w += widths.get(c);
        return w;
    }

    /**
     * 估一行的高度（twips）：每格按所跨列宽折行数 × 行高，取最高的一格；格内换行（段落、{@code <br>}）各算一行。
     * 用来决定这一行能不能禁止跨页、能不能和相邻行连在一起。
     *
     * @param lineTwips 单元格一行文字的高度
     * @param rowExtra  每格上下内边距与段前段后之和
     */
    public static long estimateRowHeight(List<Cell> cells, List<Long> widths, double fontPt,
                                         long cellPadding, long lineTwips, long rowExtra) {
        double emTw = fontPt * 20;
        long best = 0;
        int g = 0;
        for (Cell cell : cells) {
            if (g >= widths.size()) break;
            double usable = Math.max(emTw, spanWidth(widths, g, cell.span()) - cellPadding);
            long lines = 0;
            for (String line : cell.text().split("\n", -1)) {
                lines += Math.max(1, (long) Math.ceil(ems(line.trim()) * emTw / usable));
            }
            best = Math.max(best, lines * lineTwips + rowExtra);
            g += cell.span();
        }
        return best;
    }
}
