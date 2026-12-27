// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.service.sensitive.SensitiveOoxml;
import com.checkba.service.sensitive.SensitiveTextEngine;
import com.checkba.util.AppLocale;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Party labels of contracts and court papers, and every later mention of a recognized name (dev-board#2803). Invented data. */
class SensitivePartyLabelTest {
    @TempDir Path dir;
    private static final List<String> LABELS = List.of("出租人", "承租人", "出租方", "承租方", "出借人", "借款人", "贷款人", "共同借款人",
            "买受人", "出卖人", "买方", "卖方", "收货人", "劳动者", "员工", "甲方代表", "转让方", "受让方", "转让人", "受让人", "实际控制人",
            "股东", "委托人", "受托人", "委托方", "受托方", "代理人", "保证人", "担保人", "抵押人", "出质人", "债务人", "债权人",
            "原告", "被告", "申请人", "被申请人", "第三人", "上诉人", "被上诉人", "被执行人", "法定代理人", "收款人", "户名");
    private static final List<String> NAMES = List.of("张伟", "应杰", "须明", "陈安平", "应建国", "须志远", "自建国", "单晓光", "欧阳明",
            "诸葛明轩", "司马若曦");

    private static SensitiveTextEngine engine(String text) {
        var engine = new SensitiveTextEngine(List.of("CHINESE_NAME", "COMPANY"), true, List.of(), List.of());
        engine.learn(text);
        return engine;
    }

    private static void hides(String text, String name) {
        var engine = engine(text);
        String output = engine.apply(text);
        assertFalse(output.contains(name), output);
        assertEquals(text, SensitiveTextEngine.apply(output, SensitiveTextEngine.restoreEdits(output, engine.recovery())));
    }

    static Stream<Arguments> labelled() {
        List<String> clauses = List.of("%s：%s", "%s：%s，身份证号见附件。", "%s（签字）：%s", "%s%s应自收到通知之日起三日内付款。", "%s%s未按期付款。",
                "%s%s自愿承担连带责任。", "%s%s不得拖欠款项。", "%s%s（以下简称乙方）", "%s%s已签收。");
        return LABELS.stream().flatMap(label -> clauses.stream().map(clause -> {
            String name = NAMES.get((LABELS.indexOf(label) * 5 + clauses.indexOf(clause)) % NAMES.size());
            return Arguments.of(clause.formatted(label, name), name);
        }));
    }

    @ParameterizedTest
    @MethodSource("labelled")
    void namesAfterPartyLabels(String text, String name) {
        hides(text, name);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "乙方（承租人）：张建国|张建国", "出租人为张建国。|张建国", "保证人系张建国。|张建国", "被告张建国辩称没有收到货物。|张建国",
        "借款人张建国累计借款三次。|张建国", "本人张建国承诺按期付款。|张建国", "经张建国书面确认后生效。|张建国", "由蒋经国签署本合同。|蒋经国",
        "张建国、李四应共同承担责任。|张建国", "被告张建国未向北京星河科技有限公司付款。|张建国", "委托张建国办理登记手续。|张建国",
        // no known word after the name: the usual length is hidden, at worst one character too many
        "出租人傅雷损坏家具。|傅雷", "员工梅长苏试用期为三个月。|梅长苏", "出卖人欧阳锋保留所有权。|欧阳锋",
        "出租人应采薇允许乙方转租。|应采薇", "被告应建国赔偿损失。|应建国", "员工须子豪顶替他人打卡。|须子豪"
    })
    void otherPlacesOfAName(String text, String name) {
        hides(text, name);
    }

    static Stream<String> mentions() {
        return Stream.of("应于每月5日前支付租金", "未付款", "名下的房屋", "或其指定人员签收", "/刘某", "可解除合同", "违约的，应赔偿损失", "所有",
                "配偶已知情", "转交丙方", "去世后由继承人继承", "丧失行为能力", "一次付清", "户籍地", "妻子", "丰先生");
    }

    @ParameterizedTest
    @MethodSource("mentions")
    void aRecognizedNameIsHiddenWhateverFollows(String rest) {
        for (String name : NAMES) hides("出租人：" + name + "。\n上述事项由双方确认，" + name + rest + "。", name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"承租人应按时支付租金。", "出租人为安装设备支付费用。", "买方安装完毕后应及时通知卖方。", "卖方包装应符合标准。",
            "借款人利息应按月支付。", "劳动者全部工资已结清。", "保证人方可免除责任。", "受托方平台应正常运行。", "业主车辆不得占用通道。",
            "债务人单方不得变更。", "被告尚欠原告货款20万元。", "担保人尚未履行担保责任。", "承租人尚未搬离。",
            "出租人第五条约定的义务。", "被告第五次开庭未到庭。", "原告为支持其诉讼请求，提交了以下证据。", "乙方关联方不得从事竞争业务。", "经单位同意，员工可以兼职。",
            "员工宿舍由公司提供。", "继承人范围及顺序。", "出卖人明知标的物存在瑕疵。", "利害关系人利害关系。", "业主居委会同意。", "发包人包工头变更。", "收款人：以合同约定为准。", "房东应付费用未付。", "委托人自行承担费用。", "出租方自交付之日起不再负责。",
            "由平台承担运费。", "乙方曾书面确认收到货物。", "承租人周转困难的，可延期付款。", "出租人单独承担税费。", "由施工方负责安装。", "由全体股东签署后生效。", "经常未按期付款。"})
    void clausesWithoutANameStayAsTheyAre(String text) {
        var engine = engine(text);
        assertEquals(text, engine.apply(text));
    }

    @Test
    void aNameThatIsAlsoAWordIsShownForChecking() throws Exception {
        String text = "出租人：方可\n联系人：张建国\n验收合格后，承租人方可入住。方可签署本合同。";
        Path source = dir.resolve("word.txt");
        Files.writeString(source, text);
        var service = new SensitiveService();
        var options = new SensitiveService.Options(List.of("CHINESE_NAME"), "MASK", List.of(), List.of(), "");
        var preview = service.previewFile(source.toString(), options);
        assertTrue(preview.text().startsWith("出租人：方*"), preview.text());
        assertTrue(preview.text().contains("承租人方可入住"), preview.text());
        assertTrue(preview.suspectItems().stream().anyMatch(item -> item.get("value").equals("方可")), preview.suspectItems().toString());
        assertTrue(preview.warnings().stream().anyMatch(w -> w.contains("请核对") && !w.contains("方可")),
                "the notice gives a number, the panel lists the words: " + preview.warnings());
        assertTrue(preview.suspects().isEmpty(), "that count is about numbers that failed a check");
        assertTrue(service.processFile(source.toString(), options).warnings().stream().anyMatch(w -> w.contains("请核对")));
        var added = new SensitiveService.Options(List.of("CHINESE_NAME"), "MASK", List.of("方可"), List.of(), "");
        var checked = service.previewFile(source.toString(), added);
        assertFalse(checked.text().contains("方可"), checked.text());
        assertTrue(checked.suspectItems().isEmpty());
        assertFalse(engineCheck("承租人张建国未付款。"));
        assertTrue(engineCheck("承租人明月未付款。"));
    }

    @Test
    void thePreviewAlwaysSaysThatDetectionCanMissSomething() throws Exception {
        String line = "自动识别可能有遗漏，请通读一遍再生成。";
        Path text = dir.resolve("a.txt"), word = dir.resolve("a.docx"), pdf = dir.resolve("a.pdf");
        Files.writeString(text, "出租人：张建国");
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(word)) {
            doc.createParagraph().createRun().setText("出租人：张建国");
            doc.write(out);
        }
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            doc.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText("Phone 13800001111");
                content.endText();
            }
            doc.save(pdf.toFile());
        }
        for (Path source : List.of(text, word, pdf)) {
            for (String mode : List.of("MASK", "TOKEN")) {
                var options = new SensitiveService.Options(List.of("CHINESE_NAME", "PHONE"), mode, List.of(), List.of(), "party-label-test");
                var warnings = new SensitiveService().previewFile(source.toString(), options).warnings();
                assertEquals(1, warnings.stream().filter(line::equals).count(), source + " " + mode + " " + warnings);
            }
        }
    }

    @Test
    void theNoticesExistInAllAppLanguages() throws Exception {
        try (var input = getClass().getResourceAsStream("/i18n/redaction.json")) {
            var texts = new com.fasterxml.jackson.databind.ObjectMapper().readTree(input);
            for (String key : List.of("readThrough", "namesToCheck")) {
                for (var locale : AppLocale.values()) assertFalse(texts.at("/" + key + "/" + locale.code()).asText().isBlank(), key + " " + locale);
            }
            texts.get("namesToCheck").forEach(value -> assertTrue(value.asText().contains("{count}"), value.asText()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"合同签订后，张丽芳搬离房屋。", "该车由应宏伟驾驶。", "刘志鹏砸坏门锁。"})
    void aLikelyNameWithoutALabelIsShownForChecking(String text) {
        assertTrue(engineCheck(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"合同签订后，房屋由乙方使用。", "乙方应按约付款，承担运费。", "该车由施工方驾驶。", "合同签订后，张丽芳已签收。"})
    void ordinaryClausesAskForNoChecking(String text) {
        assertFalse(engineCheck(text));
    }

    private static boolean engineCheck(String text) {
        var engine = engine(text);
        engine.apply(text);
        return !engine.namesToCheck().isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "甲方：北京星河科技有限公司（以下简称“星河科技”）。星河科技应按期付款，款项汇入星河科技账户。|星河科技",
        "北京星河科技有限公司（以下简称“甲方”或“星河”）与乙方签约。星河负责交付。|星河",
        "北京星河科技有限公司(下称甲方，简称：星河公司)负责交付。星河公司应开具发票。|星河公司"
    })
    void aShortFormTheDocumentDefinesIsHidden(String text, String shortForm) {
        var engine = engine(text);
        String output = engine.apply(text);
        assertFalse(output.contains(shortForm), output);
        assertTrue(output.contains("甲方"), output);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"被告：李英才，男，1980年出生。|李英才", "法定代表人：马俊才|马俊才", "原告：王小可诉称没有收到。|王小可", "委托代理人孙秀如|孙秀如",
            "姓名：张德才|张德才", "被告：王英也|王英也", "法定代表人李文再。|李文再", "被告李英才未到庭。|李英才"})
    void aNameThatEndsInAClauseWordIsHiddenWhole(String text, String name) {
        String document = text + "\n" + name + "应承担责任。";
        var engine = engine(document);
        String output = engine.apply(document);
        assertTrue(engine.recovery().containsValue(name), output + engine.recovery());
        assertFalse(output.contains("]]" + name.substring(2)), output);
    }

    @Test
    void anOrdinaryWordInAPhraseStaysAndIsShownForChecking() {
        for (String[] c : new String[][]{{"高峰", "承租人应在用电高峰期间错峰。"}, {"张扬", "双方不得张扬。"}, {"华丽", "辞藻华丽。"}}) {
            String text = "出租人：" + c[0] + "\n" + c[1];
            var engine = engine(text);
            assertTrue(engine.apply(text).endsWith(c[1]), c[0]);
            assertTrue(engine.namesToCheck().contains(c[0]), c[0]);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"合同签订后，赵敏未到场。|赵敏", "去年三月，刘洋自费维修。|刘洋", "合同签订后，张丽芳搬离房屋。|张丽芳"})
    void theCheckListShowsTheNameOnly(String text, String name) {
        var engine = engine(text);
        engine.apply(text);
        assertEquals(java.util.Set.of(name), engine.namesToCheck());
    }

    @ParameterizedTest
    @ValueSource(strings = {"目标公司", "上市公司", "集团", "集团公司", "合资企业", "标的资产", "总包", "控股", "产品"})
    void roleNamesAreNotShortForms(String role) {
        String text = "北京星河科技集团控股有限公司（以下简称“" + role + "”）。" + role + "的安排另行约定。";
        assertTrue(engine(text).apply(text).endsWith("。" + role + "的安排另行约定。"));
    }

    @Test
    void aRoleIsNotAShortForm() {
        String text = "北京星河科技有限公司（以下简称“目标公司”）。目标公司的股东应出资。";
        assertTrue(engine(text).apply(text).endsWith("。目标公司的股东应出资。"));
    }

    @Test
    void tablesHeadersAndFootersOfAWordFile() throws Exception {
        Path source = dir.resolve("lease.docx");
        try (var doc = new XWPFDocument()) {
            doc.createHeader(HeaderFooterType.DEFAULT).createParagraph().createRun().setText("房屋租赁合同 出租人应建国与承租人司马若曦");
            doc.createFooter(HeaderFooterType.DEFAULT).createParagraph().createRun().setText("应建国执一份，司马若曦执一份");
            var table = doc.createTable(3, 2);
            table.getRow(0).getCell(0).setText("出租人");
            table.getRow(0).getCell(1).setText("应建国");
            table.getRow(1).getCell(0).setText("承租人（乙方）：");
            table.getRow(1).getCell(1).setText("司马若曦");
            table.getRow(2).getCell(0).setText("保证人：须明");
            table.getRow(2).getCell(1).setText("须明对司马若曦的债务承担连带责任");
            var paragraph = doc.createParagraph();
            paragraph.createRun().setText("司马");
            paragraph.createRun().setText("若曦应按月向应建");
            paragraph.createRun().setText("国支付租金，须明应承担保证责任。");
            try (var out = Files.newOutputStream(source)) { doc.write(out); }
        }
        var service = new SensitiveService();
        for (String mode : List.of("TOKEN", "MASK")) {
            var options = new SensitiveService.Options(List.of("CHINESE_NAME"), mode, List.of(), List.of(), "party-label-test");
            var preview = service.previewFile(source.toString(), options);
            var result = service.processFile(source.toString(), options);
            String output = String.join("\n", new SensitiveOoxml(Path.of(result.path())).texts());
            for (String name : List.of("应建国", "司马若曦", "须明")) {
                assertFalse(output.contains(name), output);
                assertFalse(preview.text().contains(name), preview.text());
            }
            if (mode.equals("TOKEN")) {
                var restored = service.restoreFile(result.path(), result.recoveryKit(), "party-label-test");
                assertEquals(new SensitiveOoxml(source).texts(), new SensitiveOoxml(Path.of(restored.path())).texts());
            }
        }
    }
}
