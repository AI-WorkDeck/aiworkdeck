// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.service.ocr.OcrLayout.Kind;
import com.checkba.service.ocr.OcrLayout.Para;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Paragraphs that follow each other with little extra space stay apart (dev-board#3125). The pages are the
 * synthetic layouts of the independent review of PR #2933 (its cases 1b, 1c, R1, R3, R4 and R7).
 */
class AliyunLayoutClauseSplitTest {

    static final int LEFT = 145;

    static final class PageBuilder {
        final ObjectNode root = new ObjectMapper().createObjectNode().put("width", 1242).put("height", 1756);
        final ArrayNode blocks = root.putArray("subImages").addObject().putObject("blockInfo").putArray("blockDetails");
        int y = 200;

        PageBuilder line(int dy, int x0, int x1, int h, String text) {
            y += dy;
            int rise = (x1 - x0) * 6 / 930; // the slight slant of the bundled scans
            ArrayNode pts = blocks.addObject().put("blockId", blocks.size() - 1).put("blockContent", text).putArray("blockPoints");
            pts.addObject().put("x", x0).put("y", y);
            pts.addObject().put("x", x1).put("y", y - rise);
            pts.addObject().put("x", x1).put("y", y - rise + h);
            pts.addObject().put("x", x0).put("y", y + h);
            return this;
        }

        PageBuilder wrapped(int line) {
            return line(line + 14, LEFT + 60, 1070, 30, "甲方与乙方经友好协商，就设备采购及后续维护服务事宜达成如下协议，双方共同")
                    .line(line, LEFT, 1070, 30, "遵守本协议项下全部条款约定并按时履行各自义务，任何一方不得无故拖延或拒绝")
                    .line(line, LEFT, 220, 30, "履行。");
        }

        PageBuilder wrappedEnglish(int line) {
            return line(0, LEFT, 1070, 30, "The Buyer and the Seller hereby agree to the terms and conditions set forth in this")
                    .line(line, LEFT, 1070, 30, "Agreement regarding the supply, delivery, installation and warranty of the equipment")
                    .line(line, LEFT, 300, 30, "listed in Schedule A.");
        }

        List<Para> read() {
            return AliyunLayoutReader.read(root.toString(), 595.3, 841.9, null).blocks().stream()
                    .filter(b -> b instanceof Para).map(b -> (Para) b).toList();
        }
    }

    static List<String> texts(List<Para> paras) { return paras.stream().map(Para::text).toList(); }

    /** Every clause fills its line, so only its number shows where it begins. */
    static void assertClausesStayApart(PageBuilder page, int line, int gap, List<String> clauses) {
        for (String c : clauses) page.line(line + gap, LEFT, 1072, 30, c);
        List<Para> p = page.read();
        assertEquals(clauses, texts(p).subList(1, p.size()));
        assertTrue(p.stream().allMatch(x -> x.kind() == Kind.BODY), p.toString());
    }

    @ParameterizedTest
    @CsvSource({"48,0", "48,6", "57,6", "62,0", "62,6"})
    void numberedClausesStayApart(int line, int gap) {
        assertClausesStayApart(new PageBuilder().wrapped(line), line, gap, List.of(
                "1.1 甲方应于本协议签署后五个工作日内向乙方提供全部设备安装所需的场地条件。",
                "1.2 乙方应于收到甲方书面通知后十个工作日内完成全部设备的运输安装及调试工作。",
                "1.3双方在设备调试完成后三个工作日内共同签署书面验收报告并确认验收合格日期。",
                "2.1.1 双方应当对在履行本协议过程中知悉的对方商业秘密承担“严格的保密义务。”",
                "2.1.2 本协议终止后，前款约定的保密义务继续有效，直至相关信息依法公开为止。"));
        assertClausesStayApart(new PageBuilder().wrappedEnglish(line), line, gap, List.of(
                "(a) The Seller shall deliver all equipment to the designated warehouse on or before May 1;",
                "(b) The Buyer shall inspect the equipment within ten days after delivery at the site; and",
                "(c) The Seller shall replace any defective part free of charge within the warranty term.",
                "Article 1. The total purchase price under this Agreement shall be USD 268,000 inclusive.",
                "Article 2 Payment shall be made by wire transfer within thirty days after the invoice date.",
                "Section 2.1 The Buyer shall bear all bank charges arising from the payment of the price."));
    }

    /** A number or a clause reference at the start of a wrapped line does not open a paragraph. */
    @ParameterizedTest
    @ValueSource(ints = {48, 57, 62})
    void referencesAndAmountsAtTheLineStartDoNotSplit(int line) {
        String full = "支付的，每逾期一日按未付金额的万分之五支付违约金并书面通知买方确认。";
        for (String[] pair : List.of(
                new String[]{full, "第三条明确要求卖方在发货前十日向买方提供书面检验报告及产品合格证明"},
                new String[]{full, "第三条载明的违约金计算标准适用于本协议项下全部逾期付款情形并应计入"},
                new String[]{"双方确认，截至本协议签署之日买方尚未支付的设备采购款余额合计为人民币：", "1.2 万元，买方应于本协议签署后五个工作日内一次性支付至卖方指定的账户"},
                new String[]{"双方同意，任何一方逾期履行付款义务的，违约金的计算标准以本协议附件一及第", "1.2 条的约定为准，违约金不足以弥补损失的，违约方还应当赔偿全部损失"})) {
            List<Para> p = new PageBuilder().wrapped(line).line(line + 14, LEFT + 60, 1070, 30, pair[0])
                    .line(line, LEFT, 1070, 30, pair[1]).line(line, LEFT, 250, 30, "文件。").read();
            assertEquals(2, p.size(), texts(p).toString());
            assertEquals(pair[0] + pair[1] + "文件。", p.get(1).text());
        }
        for (String[] pair : List.of(
                new String[]{"The Buyer shall pay all invoiced amounts within thirty days after the date of delivery.", "Section 2 provides that late payment bears interest at the rate agreed by the parties in"},
                new String[]{"The Seller shall deliver the documents that are listed in this Agreement under Schedule No.", "1.2 The documents must be originals and must be sent by registered mail to the address in"},
                new String[]{"The Buyer may withhold payment in the cases that are listed in the second section above.", "(a) and (b) of that section apply only if the Buyer has notified the Seller in writing of"})) {
            List<Para> p = new PageBuilder().wrappedEnglish(line).line(line + 14, LEFT, 1070, 30, pair[0])
                    .line(line, LEFT, 1070, 30, pair[1]).line(line, LEFT, 330, 30, "the contract.").read();
            assertEquals(2, p.size(), texts(p).toString());
        }
    }

    @Test
    void aLongFirstWordDoesNotPullTheNextParagraphUp() {
        List<Para> p = new PageBuilder().wrappedEnglish(48)
                .line(52, LEFT, 920, 30, "The Buyer shall pay all invoiced amounts within thirty days after delivery.")
                .line(52, LEFT, 1070, 30, "Notwithstanding anything to the contrary contained herein, Seller retains title until")
                .line(48, LEFT, 300, 30, "paid in full.")
                .line(52, LEFT, 900, 30, "See the full terms published at the address below.")
                .line(52, LEFT, 1070, 30, "https://example.com/legal/terms-of-service-2026 applies to all orders placed by Buyer")
                .line(48, LEFT, 320, 30, "under this contract.").read();
        assertEquals(List.of(
                "The Buyer shall pay all invoiced amounts within thirty days after delivery.",
                "Notwithstanding anything to the contrary contained herein, Seller retains title until paid in full.",
                "See the full terms published at the address below.",
                "https://example.com/legal/terms-of-service-2026 applies to all orders placed by Buyer under this contract."),
                texts(p).subList(1, p.size()));
    }

    /** The same gap in the middle of a sentence is only the long word that did not fit. */
    @Test
    void aLongWordThatDidNotFitStaysInItsParagraph() {
        List<Para> p = new PageBuilder().wrappedEnglish(48)
                .line(62, LEFT, 920, 30, "The Buyer shall pay all invoiced amounts in full to the Seller and shall do so")
                .line(48, LEFT, 1070, 30, "notwithstanding anything to the contrary contained in the general terms of the Seller").read();
        assertEquals(2, p.size(), texts(p).toString());
    }

    @Test
    void footnotesInSmallPrintStayApart() {
        List<String> notes = List.of(
                "附注一：本合同所称工作日均指中华人民共和国国务院规定的法定工作日，不含周末及节假日。",
                "附注二：本合同所称书面通知包括特快专递、挂号信及双方在本协议载明电子邮箱发送之邮件。",
                "附注三：本合同任何条款之无效或不可执行不影响本合同其他条款之法律效力及继续履行。");
        PageBuilder page = new PageBuilder().wrapped(62);
        for (int i = 0; i < 3; i++) page.line(i == 0 ? 80 : 54, LEFT, 1072, 22, notes.get(i));
        List<Para> p = page.read();
        assertEquals(notes, texts(p).subList(1, p.size()));
    }

    /** A footnote that wraps is still one paragraph, at the spacing of the small print itself. */
    @Test
    void wrappedFootnoteStaysWhole() {
        List<String> expected = new ArrayList<>();
        PageBuilder page = new PageBuilder().wrapped(62).wrapped(62);
        for (String n : List.of("附注一：", "附注二：")) {
            String a = n + "本合同所称书面通知包括特快专递、挂号信以及双方在本协议中载明的电子邮箱所发送", b = "的邮件。";
            page.line(68, LEFT, 1072, 22, a).line(52, LEFT, 260, 22, b);
            expected.add(a + b);
        }
        List<Para> p = page.read();
        assertEquals(expected, texts(p).subList(2, p.size()));
    }
}
