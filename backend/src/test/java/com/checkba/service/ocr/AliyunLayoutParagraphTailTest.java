// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.service.ocr.OcrLayout.Align;
import com.checkba.service.ocr.OcrLayout.Kind;
import com.checkba.service.ocr.OcrLayout.Para;
import com.checkba.service.ocr.OcrLayout.Table;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The last words of a wrapped paragraph stay in it instead of becoming a bold line of their own.
 *
 * <p>The three sample fixtures are real RecognizeAllText responses (layout on, 150 DPI, captured
 * 2026-12-30) of the bundled {@code samples/scan-zh.pdf} and {@code samples/scan-en.pdf} and of a
 * fictional delivery notice. The synthetic pages below have the same slant and run at two line spacings:
 * {@link #NORMAL}, where no wrapped line looks like a new paragraph, and {@link #WIDE}, where the gap
 * between the boxes of every wrapped line exceeds the paragraph threshold, as in the bundled scans.
 */
class AliyunLayoutParagraphTailTest {

    static final int LEFT = 145, RIGHT = 1093, NORMAL = 57, WIDE = 62;

    static List<Para> sample(String name) throws Exception {
        try (var in = AliyunLayoutParagraphTailTest.class.getResourceAsStream("/ocr/aliyun-layout-sample-" + name + ".json")) {
            return paras(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static List<Para> paras(String raw) {
        return AliyunLayoutReader.read(raw, 595.9, 842.9, null).blocks().stream()
                .filter(b -> b instanceof Para).map(b -> (Para) b).toList();
    }

    static List<String> texts(List<Para> paras) { return paras.stream().map(Para::text).toList(); }

    static Para find(List<Para> paras, String text) {
        return paras.stream().filter(p -> p.text().equals(text)).findFirst()
                .orElseThrow(() -> new AssertionError(text + " is not a paragraph of its own: " + texts(paras)));
    }

    // ------------------------------------------------------------------ real results

    @Test
    void bundledChineseScanKeepsParagraphTails() throws Exception {
        List<Para> p = sample("zh");
        assertEquals(List.of("催款函", "致：样例设备有限公司",
                "我司与贵司于2026年3月12日签订《设备采购合同》(编号SL-2026-018）。我司已于2026年4月2日交付全部设备，贵司于当日验收合格并签字确认。",
                "按照合同第二条，贵司应于验收合格后30日内支付货款人民币 268,000元。截至本函发出之日，贵司仅支付人民币100,000元，尚欠人民币168,000元。",
                "请贵司在收到本函后10日内将上述欠款支付至合同约定账户。逾期未付的，我司将依法要求贵司支付欠款及逾期付款违约金，并保留提起诉讼的权利。",
                "特此函告。", "示例科技有限公司", "2026年6月8日",
                "（本函为虚构示例，不涉及任何真实的公司或个人）"),
                texts(p));
        assertEquals(Kind.TITLE, p.get(0).kind());
        for (int i = 2; i < p.size(); i++) assertEquals(Kind.BODY, p.get(i).kind(), p.get(i).text());
        assertEquals(Align.RIGHT, p.get(6).align());
        assertEquals(Align.RIGHT, p.get(7).align());
    }

    @Test
    void bundledEnglishScanKeepsParagraphTails() throws Exception {
        List<Para> p = sample("en");
        assertEquals(9, p.size(), texts(p).toString());
        assertEquals(Align.CENTER, p.get(0).align());
        assertTrue(p.get(2).text().startsWith("We refer to") && p.get(2).text().contains("SL-2026-018).")
                && p.get(2).text().endsWith("You inspected it and signed for it on the same day."), p.get(2).text());
        assertTrue(p.get(3).text().startsWith("Under Section 2") && p.get(3).text().contains("after acceptance.")
                && p.get(3).text().endsWith("remains unpaid."), p.get(3).text());
        assertTrue(p.get(4).text().startsWith("Please pay") && p.get(4).text().endsWith("legal proceedings."), p.get(4).text());
        for (int i = 2; i < p.size(); i++) assertEquals(Kind.BODY, p.get(i).kind(), p.get(i).text());
        assertEquals("Sample Technology Ltd.", p.get(6).text());
        assertEquals(Align.RIGHT, p.get(6).align());
    }

    @Test
    void deliveryNoticeKeepsParagraphTails() throws Exception {
        List<Para> p = sample("notice");
        assertEquals(9, p.size(), texts(p).toString());
        assertTrue(p.get(2).text().startsWith("贵公司于") && p.get(2).text().endsWith("600元。"), p.get(2).text());
        assertTrue(p.get(3).text().endsWith("请安排人员验收。"), p.get(3).text());
        for (int i = 2; i < p.size(); i++) assertEquals(Kind.BODY, p.get(i).kind(), p.get(i).text());
    }

    // ------------------------------------------------------------------ short lines that must stay apart

    /** A slanted, widely spaced page: every line rises 6 px over the full text width, as in the samples. */
    static final class PageBuilder {
        final ObjectNode root = new ObjectMapper().createObjectNode().put("width", 1242).put("height", 1756);
        final ObjectNode image = root.putArray("subImages").addObject();
        final ArrayNode blocks = image.putObject("blockInfo").putArray("blockDetails");
        final int LINE, PARA_GAP;
        int y = 300;

        PageBuilder(int line) { LINE = line; PARA_GAP = line + 14; }

        PageBuilder line(int pitch, int x0, int x1, String text) {
            y += pitch;
            add(blocks.addObject().put("blockId", blocks.size() - 1).put("blockContent", text), "blockPoints", x0, x1, y, 30);
            return this;
        }

        static void add(ObjectNode node, String name, int x0, int x1, int top, int height) {
            int rise = (x1 - x0) * 6 / 930;
            ArrayNode points = node.putArray(name);
            points.addObject().put("x", x0).put("y", top);
            points.addObject().put("x", x1).put("y", top - rise);
            points.addObject().put("x", x1).put("y", top - rise + height);
            points.addObject().put("x", x0).put("y", top + height);
        }

        /** Two wrapped lines and a short tail: shows the page's own line spacing. */
        PageBuilder wrapped() {
            return line(PARA_GAP, LEFT + 57, 1070, "买方应于验收合格后三十日内将全部货款支付至卖方指定的银行账户，逾期")
                    .line(LINE, LEFT, 1068, "支付的，每逾期一日按未付金额的万分之五支付违约金，并承担由此产生的")
                    .line(LINE, LEFT, 220, "费用。");
        }

        /** A paragraph whose last line happens to reach the right margin. */
        PageBuilder endsAtMargin() {
            return line(PARA_GAP, LEFT + 57, 1070, "卖方应按约定的时间和地点交付全部设备，并随货提供合格证、说明书和")
                    .line(LINE, LEFT, 1075, "保修卡等随机文件，买方收到后应当场清点数量并在交货单上签字盖章。");
        }

        List<Para> read() { return paras(root.toString()); }
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void chapterHeadingRightUnderAFullLineStaysAHeading(int line) {
        List<Para> p = new PageBuilder(line).wrapped().endsAtMargin()
                .line(line, LEFT, 330, "一、付款方式").wrapped().read();
        assertEquals(Kind.HEADING, find(p, "一、付款方式").kind());
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void unnumberedHeadingRightUnderAFullLineStaysAHeading(int line) {
        List<Para> p = new PageBuilder(line).wrapped().endsAtMargin()
                .line(line, LEFT, 270, "付款方式").wrapped().read();
        assertEquals(Kind.HEADING, find(p, "付款方式").kind());
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void headingUnderAShortTailWithNoExtraSpaceStaysAHeading(int line) {
        List<Para> p = new PageBuilder(line).wrapped().line(line, LEFT, 330, "二、违约责任").wrapped().read();
        assertEquals(Kind.HEADING, find(p, "二、违约责任").kind());
        assertTrue(texts(p).get(0).endsWith("产生的费用。"), texts(p).toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void attachmentLabelStaysOnItsOwnLine(int line) {
        List<Para> p = new PageBuilder(line).wrapped().endsAtMargin()
                .line(line, LEFT, 225, "附件：").line(line, LEFT, 420, "1.设备清单").read();
        assertEquals(line == WIDE ? Kind.HEADING : Kind.BODY, find(p, "附件：").kind());
        find(p, "1.设备清单");
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void signatureAndDateStayApart(int line) {
        List<Para> p = new PageBuilder(line).wrapped().endsAtMargin()
                .line(line, 869, RIGHT, "示例科技有限公司").line(line, 892, RIGHT, "2026年6月8日").read();
        assertEquals(Align.RIGHT, find(p, "示例科技有限公司").align());
        assertEquals(Align.RIGHT, find(p, "2026年6月8日").align());
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void leftAlignedSignatureAndDateStayApart(int line) {
        List<Para> p = new PageBuilder(line).wrapped().endsAtMargin()
                .line(line, LEFT, 370, "示例科技有限公司").line(line, LEFT, 350, "2026年6月8日").read();
        find(p, "示例科技有限公司");
        find(p, "2026年6月8日");
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void lastListItemStaysAnItem(int line) {
        List<Para> p = new PageBuilder(line).wrapped()
                .line(line + 14, LEFT, 1072, "1.卖方逾期交货超过三十日的，买方有权解除合同并要求退还全部已付货款；")
                .line(line, LEFT, 1070, "2.设备经两次维修仍不能正常使用的，买方有权要求卖方更换同型号的设备；")
                .line(line, LEFT, 330, "3.退还押金。").read();
        assertEquals(Kind.BODY, find(p, "3.退还押金。").kind());
        assertTrue(texts(p).stream().anyMatch(t -> t.startsWith("2.") && t.endsWith("设备；")), texts(p).toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void evenlySpacedOneLineParagraphsAreNotGluedTogether(int line) {
        List<Para> p = new PageBuilder(line)
                .line(line + 14, LEFT, 1072, "本合同自双方签字盖章之日起生效，有效期为一年，期满可以协商续签合同。")
                .line(line + 14, LEFT, 1070, "本合同未尽事宜由双方另行协商并签订补充协议，与本合同具有同等效力。")
                .line(line + 14, LEFT, 1075, "本合同一式两份，双方各执一份，自签订之日起生效，两份具有同等效力。").read();
        assertEquals(3, p.size(), texts(p).toString());
    }

    /** A sentence that merely mentions a clause or an attachment is the same paragraph going on. */
    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void sentenceStartingWithAClauseOrAttachmentReferenceIsNotSplitOff(int line) {
        for (String next : List.of("第三条约定的付款期限自买方签收全部设备之日起算，遇法定节假日的，顺", "附件一所列设备由卖方负责运输、安装和调试，运输途中的毁损灭失风险由")) {
            List<Para> p = new PageBuilder(line).wrapped().endsAtMargin().line(line, LEFT, 1070, next).line(line, LEFT, 250, "延计算。").read();
            assertEquals(2, p.size(), texts(p).toString());
            assertTrue(p.get(1).text().endsWith(next + "延计算。"), texts(p).toString());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {NORMAL, WIDE})
    void shortTableCellsStayCells(int line) {
        PageBuilder page = new PageBuilder(line).wrapped().endsAtMargin();
        ObjectNode table = page.image.putObject("tableInfo").putArray("tableDetails").addObject()
                .put("rowCount", 2).put("columnCount", 2);
        ArrayNode cells = table.putArray("cellDetails");
        String[][] text = {{"货款", "元。"}, {"利息", "无。"}};
        for (int r = 0; r < 2; r++) {
            for (int c = 0; c < 2; c++) {
                int x = LEFT + c * 474, top = page.y + 60 + r * 50;
                int id = page.blocks.size();
                PageBuilder.add(page.blocks.addObject().put("blockId", id).put("blockContent", text[r][c]),
                        "blockPoints", x + 10, x + 70, top + 10, 30);
                ObjectNode cell = cells.addObject().put("rowStart", r).put("rowEnd", r)
                        .put("columnStart", c).put("columnEnd", c).put("cellContent", text[r][c]);
                cell.putArray("blockList").add(id);
                PageBuilder.add(cell, "cellPoints", x, x + 474, top, 50);
            }
        }
        PageBuilder.add(table, "tablePoints", LEFT, RIGHT, page.y + 60, 100);
        OcrLayout.Page read = AliyunLayoutReader.read(page.root.toString(), 595.9, 842.9, null);
        Table t = read.blocks().stream().filter(b -> b instanceof Table).map(b -> (Table) b).findFirst().orElseThrow();
        assertEquals(List.of("货款", "元。", "利息", "无。"), t.cells().stream().map(OcrLayout.Cell::text).toList());
        assertTrue(paras(page.root.toString()).stream().allMatch(x -> x.text().length() > 10), "no cell text in the body");
    }

    // ------------------------------------------------------------------ tails without a line above them

    @Test
    void tailCarriedToTheNextPageIsNotAHeading() {
        List<Para> p = new PageBuilder(WIDE).line(0, LEFT, 220, "确认。").wrapped().read();
        assertEquals(Kind.BODY, find(p, "确认。").kind());
        p = new PageBuilder(WIDE).line(0, LEFT, 330, "remains unpaid.").wrapped().read();
        assertEquals(Kind.BODY, find(p, "remains unpaid.").kind());
    }

    @Test
    void wrappedLatinLineEndingInPunctuationKeepsItsSpace() {
        List<Para> p = new PageBuilder(WIDE)
                .line(0, LEFT, 1070, "The Buyer shall pay the full price within thirty days after acceptance,")
                .line(WIDE, LEFT, 500, "without any set-off.").read();
        assertEquals(List.of("The Buyer shall pay the full price within thirty days after acceptance, without any set-off."), texts(p));
    }

    @Test
    void numberSplitAtItsSeparatorGetsNoSpace() {
        assertEquals("USD 268,000", joined("USD 268,", "000"));
        assertEquals("3.5", joined("3.", "5"));
        assertEquals("April 2, 2026", joined("April 2,", "2026"));
        assertEquals("(甲方)2026年", joined("(甲方)", "2026年"));
    }

    static String joined(String line, String next) {
        StringBuilder sb = new StringBuilder(line);
        AliyunLayoutReader.appendLine(sb, next);
        return sb.toString();
    }
}
