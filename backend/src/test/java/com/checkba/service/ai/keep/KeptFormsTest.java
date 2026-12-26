// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2816：记下的两种字面写法由程序写对；认不准的一律不动。 */
class KeptFormsTest {

    private static final String LETTER = "起草一份催款函";
    private static final String SPACES = "日期里的数字和年月日之间都空一格，例如 2027 年 5 月 6 日";

    private static String write(String kept, String text) {
        return KeptForms.of(List.of(kept), List.of(LETTER)).apply(text);
    }

    @Test
    void theLongFormInsteadOfTheShortOneHoweverItWasPut() {
        for (String kept : List.of("写“贵公司”而不是“贵司”", "将“贵司”统一改为“贵公司”", "我写的函一律用“贵公司”，不用“贵司”",
                "提到对方时写“贵公司”而不写“贵司”", "函里不用「贵司」，用「贵公司」", "“贵司”都改成“贵公司”", "一律写贵公司，不写贵司", "把贵司都改成贵公司",
                "Use \"贵公司\" instead of \"贵司\"")) {
            assertEquals("请贵公司付款，贵公司逾期。", write(kept, "请贵司付款，贵公司逾期。"), kept);
        }
        assertEquals("请贵司付款。", write("函里用“贵司”，不用“贵公司”", "请贵公司付款。"));
    }

    @Test
    void datesWithOrWithoutSpaces() {
        for (String kept : List.of(SPACES, "日期中年、月、日之间加空格", "在日期数字与‘年’、‘月’、‘日’之间保留空格，例如2026 年 10 月 15 日")) {
            assertEquals("于2026 年 10 月 15 日付款，12 月 12 日至 18 日期间，11 月底前。", write(kept, "于2026年10月15日付款，12月12日至18日期间，11月底前。").replace("至18", "至 18"), kept);
        }
        assertEquals("2026年10月15日", write("日期的年、月、日之间不空格", "2026 年 10 月 15 日"));
    }

    @Test
    void aPeriodOrANumberIsNotADate() {
        for (String text : List.of("收到本函后7日内", "逾期16日", "满3年", "编号A2026年", "61,000元", "第13月")) assertEquals(text, write(SPACES, text));
    }

    @Test
    void whatNeedsReadingIsLeftToTheModel() {
        for (String kept : List.of("不写“违约”，写“未按约定”", "交货日期改成 12 月 24 日", "金额的数字和单位之间加空格", "对接人不是“赵一”，写“沈渔”",
                "给远帆的函用“贵公司”，不用“贵司”", "只在催款函里用“贵公司”，不用“贵司”", "写“青砚文化有限公司”，不写“青砚公司”", "函的首行写“致：”", "用“贵公司”")) {
            assertTrue(KeptForms.of(List.of(kept), List.of(LETTER)).isEmpty(), kept);
        }
        assertTrue(KeptForms.of(List.of(), List.of(LETTER)).isEmpty());
    }

    @Test
    void whatIsQuotedStaysAsItIs() {
        for (String text : List.of("合同写明“贵司应付款”。", "见《致贵司函》", "`贵司`", "[贵司来函](贵司.docx)", "> 贵司应付款", "原文：贵司应付款", "已把贵司改为贵公司",
                "贵司法局", "<title>贵司</title>", "<tool_code>x(\"贵司\")</tool_code>")) {
            assertEquals(text, write("用“贵公司”，不用“贵司”", text));
        }
        assertEquals("“贵司”\n贵公司", write("用“贵公司”，不用“贵司”", "“贵司”\n贵司"));
        assertEquals("“没有收尾\n贵公司", write("用“贵公司”，不用“贵司”", "“没有收尾\n贵司"));
        assertEquals("<final>贵公司</final>", write("用“贵公司”，不用“贵司”", "<final>贵司</final>"));
    }

    @Test
    void whatTheLawyerSaysNowCounts() {
        List<String> kept = List.of("函里用“贵公司”，不用“贵司”", SPACES);
        assertEquals("贵司，2026 年 3 月 5 日", KeptForms.of(kept, List.of("这份函还是用贵司")).apply("贵司，2026年3月5日"));
        assertEquals("贵公司，2026年3月5日", KeptForms.of(kept, List.of("这份函日期的年月日不要空格")).apply("贵司，2026年3月5日"));
        assertTrue(KeptForms.of(kept, List.of("把函的原文摘录出来")).isEmpty());
        assertEquals("贵公司", KeptForms.of(kept, List.of("以后写函都用“贵公司”，不用“贵司”")).apply("贵司"));
        // 记的是函，这次说的是合同
        assertEquals("贵司，2026 年 3 月 5 日", KeptForms.of(kept, List.of("改一下合同")).apply("贵司，2026年3月5日"));
        assertEquals("贵公司", KeptForms.of(kept, List.of("再短一点", LETTER)).apply("贵司"));
    }

    @Test
    void theFirstOfTwoOppositeLinesCounts() {
        assertEquals("贵公司 贵公司", KeptForms.of(List.of("用“贵公司”，不用“贵司”", "用“贵司”，不用“贵公司”"), List.of(LETTER)).apply("贵司 贵公司"));
    }

    /** 不管模型怎么分段吐字，出来的都一样；再过一遍也不变。 */
    @Test
    void theSameHoweverTheTextArrives() {
        KeptForms forms = KeptForms.of(List.of("用“贵公司”，不用“贵司”", SPACES), List.of(LETTER));
        String text = "<thinking>贵司 2026年</thinking><final>致贵司：\n贵司于2026年10月15日至18日签收，“贵司2026年”照旧。\n> 贵司\n12月1日前，贵司逾期16日，a<3，贵司";
        String whole = forms.apply(text);
        assertEquals("<thinking>贵司 2026年</thinking><final>致贵公司：\n贵公司于2026 年 10 月 15 日至18 日签收，“贵司2026年”照旧。\n> 贵司\n12 月 1 日前，贵公司逾期16日，a<3，贵公司", whole);
        assertEquals(whole, forms.apply(whole));
        for (int size = 1; size < 9; size++) {
            KeptForms.Stream s = forms.stream();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); i += size) out.append(s.feed(text.substring(i, Math.min(text.length(), i + size))));
            assertEquals(whole, out.append(s.flush()).toString(), "in pieces of " + size);
        }
    }

    @Test
    void onlyAFewCharactersWait() {
        KeptForms.Stream s = KeptForms.of(List.of("用“贵公司”，不用“贵司”", SPACES), List.of(LETTER)).stream();
        assertEquals("请", s.feed("请贵"));
        assertEquals("贵公司付", s.feed("司付"));
        assertEquals("款", s.feed("款"));
    }

    @Test
    void inADocumentOnlyTheNewWordsChange() {
        KeptForms forms = KeptForms.of(List.of("用“贵公司”，不用“贵司”"), List.of(LETTER));
        assertEquals("{\"searchText\":\"贵司\",\"replaceText\":\"贵公司\"}", forms.applyToToolArgs("doc_replace_text", "{\"searchText\":\"贵司\",\"replaceText\":\"贵司\"}"));
        assertEquals("{\"rowsJson\":\"[[\\\"贵公司\\\",1]]\"}", forms.applyToToolArgs("doc_insert_table", "{\"rowsJson\":\"[[\\\"贵司\\\",1]]\"}"));
        for (String tool : List.of("sheet_write", "doc_add_comment", "search", "office_excel_write")) {
            assertEquals("{\"text\":\"贵司\"}", forms.applyToToolArgs(tool, "{\"text\":\"贵司\"}"), tool);
        }
        assertEquals("{ \"text\": 1 }", forms.applyToToolArgs("doc_insert_text", "{ \"text\": 1 }"), "nothing to change, not even the spaces");
        assertEquals("{broken", forms.applyToToolArgs("doc_insert_text", "{broken"));
    }
}
