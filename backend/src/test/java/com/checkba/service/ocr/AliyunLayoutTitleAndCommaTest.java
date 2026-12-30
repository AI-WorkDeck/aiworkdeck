// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.service.ocr.OcrLayout.Align;
import com.checkba.service.ocr.OcrLayout.Kind;
import com.checkba.service.ocr.OcrLayout.Para;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Address lines are not headings, a centred English title is a title, and the full-width commas
 * RecognizeAllText puts into English text become ordinary ones (dev-board#3125). The samples are the
 * real responses for the two bundled scans and a fictional delivery notice.
 */
class AliyunLayoutTitleAndCommaTest {

    static String raw(String name) throws Exception {
        try (var in = AliyunLayoutTitleAndCommaTest.class.getResourceAsStream("/ocr/aliyun-layout-sample-" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static List<Para> paras(String raw) {
        return AliyunLayoutReader.read(raw, 595.9, 842.9, null).blocks().stream()
                .filter(b -> b instanceof Para).map(b -> (Para) b).toList();
    }

    static Para starting(List<Para> paras, String text) {
        return paras.stream().filter(p -> p.text().startsWith(text)).findFirst()
                .orElseThrow(() -> new AssertionError(text + " not found in " + paras));
    }

    /** Blocks given as x0, x1, y0, height, text on the samples' 1242 x 1756 page. */
    static final class PageBuilder {
        final ObjectNode root = new ObjectMapper().createObjectNode().put("width", 1242).put("height", 1756);
        final ArrayNode blocks = root.putArray("subImages").addObject().putObject("blockInfo").putArray("blockDetails");

        PageBuilder block(int x0, int x1, int y0, int h, String text) {
            ArrayNode points = blocks.addObject().put("blockId", blocks.size() - 1).put("blockContent", text).putArray("blockPoints");
            points.addObject().put("x", x0).put("y", y0);
            points.addObject().put("x", x1).put("y", y0);
            points.addObject().put("x", x1).put("y", y0 + h);
            points.addObject().put("x", x0).put("y", y0 + h);
            return this;
        }

        PageBuilder body() {
            return block(202, 1070, 700, 31, "买方应于验收合格后三十日内将全部货款支付至卖方指定的银行账户，逾期")
                    .block(145, 1068, 750, 31, "支付的，每逾期一日按未付金额的万分之五支付违约金，并承担由此产生的")
                    .block(145, 1066, 800, 31, "全部费用，包括但不限于诉讼费、律师费、保全费以及为实现债权而支出的");
        }

        List<Para> read() { return paras(root.toString()); }
    }

    // ------------------------------------------------------------------ address line

    @Test
    void addressLineIsBodyText() throws Exception {
        assertEquals(Kind.BODY, starting(paras(raw("zh")), "致：").kind());
        assertEquals(Kind.BODY, starting(paras(raw("notice")), "致：").kind());
        assertEquals(Kind.BODY, starting(paras(raw("en")), "To").kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"致：样例设备有限公司", "致:样例设备有限公司", "致　样例设备有限公司：", "To: Example Ltd.", "TO： Example Ltd."})
    void addressLineSpellings(String text) {
        assertEquals(Kind.BODY, starting(new PageBuilder().block(145, 460, 600, 31, text).body().read(), text).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"付款方式", "一、付款方式", "附件：", "致谢", "Tolerance: general", "Payment terms"})
    void otherShortLinesStayHeadings(String text) {
        assertEquals(Kind.HEADING,
                starting(new PageBuilder().block(145, 330, 600, 31, text).body().read(), text).kind());
    }

    // ------------------------------------------------------------------ title

    @Test
    void centredEnglishTitleIsATitle() throws Exception {
        List<Para> p = paras(raw("en"));
        assertEquals("Demand for Payment", p.get(0).text());
        assertEquals(Kind.TITLE, p.get(0).kind());
        assertEquals(Align.CENTER, p.get(0).align());
        assertEquals(1, p.stream().filter(x -> x.kind() == Kind.TITLE).count());
    }

    @Test
    void centredLinesInBodySizeAreNotTitles() throws Exception {
        for (String name : List.of("zh", "en", "notice")) {
            List<Para> p = paras(raw(name));
            assertEquals(Kind.BODY, p.get(p.size() - 1).kind(), p.get(p.size() - 1).text());
        }
        List<Para> p = new PageBuilder().block(480, 740, 600, 34, "编号：SL-2026-018").body().read();
        assertEquals(Kind.BODY, starting(p, "编号").kind());
    }

    /** The box of a long line grows with the slant of the scan, so its height says little about its size. */
    @Test
    void longCentredLineOnASlantedPageIsNotATitle() {
        List<Para> p = new PageBuilder().block(230, 1000, 600, 39, "（本函为虚构示例，不涉及任何真实的公司或个人，仅供演示使用）").body().read();
        assertEquals(Kind.BODY, starting(p, "（本函").kind());
    }

    @Test
    void slightlyTallerLineAtTheMarginIsNotATitle() {
        List<Para> p = new PageBuilder().block(145, 560, 600, 40, "Demand for Payment").body().read();
        assertEquals(Kind.HEADING, starting(p, "Demand").kind());
    }

    // ------------------------------------------------------------------ commas

    @Test
    void englishSampleHasNoFullWidthCommas() throws Exception {
        String text = String.join("\n", paras(raw("en")).stream().map(Para::text).toList());
        assertFalse(text.contains("，"), text);
        assertTrue(text.contains("March 12, 2026") && text.contains("USD 42,000") && text.contains("Yours faithfully,")
                && text.contains("June 8, 2026"), text);
        assertFalse(OcrResult.lines(raw("en"), "").contains("，"));
        assertTrue(AliyunLayoutReader.searchLines(raw("en")).lines().stream().noneMatch(l -> l.text().contains("，")));
    }

    @Test
    void chineseSamplesKeepTheirCommas() throws Exception {
        for (String name : List.of("zh", "notice")) {
            var details = new ObjectMapper().readTree(raw(name)).path("subImages").path(0).path("blockInfo").path("blockDetails");
            StringBuilder before = new StringBuilder();
            details.forEach(b -> before.append(b.path("blockContent").asText().strip()).append('\n'));
            String after = OcrResult.lines(raw(name), "") + "\n";
            // Only the separators inside amounts differ.
            assertEquals(before.toString().replaceAll("(?<=\\d)，(?=\\n?\\d{3}(?!\\d))", ","), after);
            assertTrue(after.matches("(?s).*[\\p{IsHan}]，.*"), after);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "dated March 12， 2026 (No.|dated March 12, 2026 (No.",
            "Example Ltd.， a company|Example Ltd., a company",
            "(the \"Seller\")， and|(the \"Seller\"), and",
            "USD 1，234，567.89 in cash|USD 1,234,567.89 in cash",
            "甲方，乙方|甲方，乙方",
            "第1，2条|第1，2条",
            "共12，3456|共12，3456",
            "采用A，B两种方案|采用A，B两种方案",
            "签订于2026，ABC公司|签订于2026，ABC公司",
            "合计1，200，000元，已付USD 5，000|合计1,200,000元，已付USD 5,000",
            "12，3456|12，3456",
    })
    void commaInsideALine(String line, String expected) {
        assertEquals(expected, OcrResult.commas(line, ""));
    }

    @Test
    void commaAtTheEndOfALineLooksAtTheNextOne() {
        assertEquals("Yours faithfully,", OcrResult.commas("Yours faithfully，", "Sample Technology Ltd."));
        assertEquals("Yours faithfully，", OcrResult.commas("Yours faithfully，", ""));
        assertEquals("ABC Ltd.，", OcrResult.commas("ABC Ltd.，", "以下简称甲方"));
        assertEquals("支付货款人民币268,", OcrResult.commas("支付货款人民币268，", "000元。"));
        assertEquals("合同签订于2026，", OcrResult.commas("合同签订于2026，", "100台设备"));
        assertEquals("编号为268，", OcrResult.commas("编号为268，", "2026年签订"));
    }
}
