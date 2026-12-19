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

    /** 不能在中间折行的最长一段：连续的非空白西文（数字、金额、英文词）；中文每个字都可断。 */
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
        }
        return best;
    }

    /**
     * 按内容算列宽。
     *
     * @param rows        每行每格的文字（一格多段时用换行连接）
     * @param headerRows  表头行数
     * @param fontPt      单元格字号
     * @param available   可用总宽（版心宽减表格缩进）
     * @param cellPadding 单元格左右内边距之和
     * @return 每列宽度，和恰为 {@code available}；列数为 0 时返回空列表
     */
    public static List<Long> contentWidths(List<List<String>> rows, int headerRows, double fontPt,
                                           long available, long cellPadding) {
        int cols = 0;
        for (List<String> r : rows) cols = Math.max(cols, r.size());
        List<Long> out = new ArrayList<>();
        if (cols == 0 || available <= 0) return out;
        double emTw = fontPt * 20;
        double[] min = new double[cols], max = new double[cols];
        boolean[] shortCol = new boolean[cols];
        for (int c = 0; c < cols; c++) {
            double header = 0, content = 0, token = 0;
            for (int ri = 0; ri < rows.size(); ri++) {
                List<String> r = rows.get(ri);
                if (c >= r.size()) continue;
                for (String line : r.get(c).split("\n")) {
                    double e = ems(line.trim());
                    if (ri < headerRows) header = Math.max(header, e);
                    else content = Math.max(content, e);
                    token = Math.max(token, longestUnbreakable(line));
                }
            }
            double maxEm = Math.max(Math.max(header, content), MIN_EM);
            shortCol[c] = maxEm <= SHORT_EM;
            double minEm = Math.max(MIN_EM, Math.max(token, Math.min(header, HEADER_NOWRAP_EM)));
            if (shortCol[c]) minEm = maxEm;
            else minEm = Math.max(minEm, Math.min(maxEm, PROSE_MIN_EM));
            min[c] = (minEm + SLACK_EM) * emTw + cellPadding;
            max[c] = (maxEm + SLACK_EM) * emTw + cellPadding;
        }
        double sumMin = 0, sumMax = 0;
        for (int c = 0; c < cols; c++) { sumMin += min[c]; sumMax += max[c]; }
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
        } else if (sumMin <= available) {
            double room = available - sumMin, span = sumMax - sumMin;
            for (int c = 0; c < cols; c++) w[c] = min[c] + (max[c] - min[c]) * room / span;
        } else {
            for (int c = 0; c < cols; c++) w[c] = min[c] * available / sumMin;
        }
        long total = 0;
        for (int c = 0; c < cols; c++) { long v = Math.max(1, Math.round(w[c])); out.add(v); total += v; }
        // 取整误差记到最宽的一列上，总宽严格等于 available
        int widest = 0;
        for (int c = 1; c < cols; c++) if (out.get(c) > out.get(widest)) widest = c;
        out.set(widest, out.get(widest) + (available - total));
        return out;
    }

    /**
     * 估一行的高度（twips）：每格按列宽折行数 × 行高，取最高的一格。只用来决定这一行要不要禁止跨页。
     *
     * @param lineTwips 单元格一行文字的高度
     * @param rowExtra  每格上下内边距与段前段后之和
     */
    public static long estimateRowHeight(List<String> cells, List<Long> widths, double fontPt,
                                         long cellPadding, long lineTwips, long rowExtra) {
        double emTw = fontPt * 20;
        long best = 0;
        for (int c = 0; c < cells.size() && c < widths.size(); c++) {
            double usable = Math.max(emTw, widths.get(c) - cellPadding);
            long lines = 0;
            for (String line : cells.get(c).split("\n")) {
                lines += Math.max(1, (long) Math.ceil(ems(line.trim()) * emTw / usable));
            }
            best = Math.max(best, lines * lineTwips + rowExtra);
        }
        return best;
    }
}
