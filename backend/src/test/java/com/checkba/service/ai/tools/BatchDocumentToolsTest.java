// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.docx4j.XmlUtils;
import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import org.docx4j.wml.Br;
import org.docx4j.wml.P;
import org.docx4j.wml.R;
import org.docx4j.wml.STBrType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** generate_documents_batch（dev-board#1889）：真实渲染到临时项目目录，再用 docx4j 打开产物核对。 */
class BatchDocumentToolsTest {

    private static final long PROJECT_ID = 42L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String TEMPLATE = "# {{文件}}签字页\n\n本页为《{{文件}}》之签字页，无正文。\n\n{{signature_block}}\n";
    private static final String BLOCKS = """
            {"natural_person": "股东（签字）：__________ \\n\\n姓名：{{partyName}}",
             "company": "股东（盖章）：{{partyName}}\\n\\n法定代表人或授权代表（签字）：__________",
             "partnership": "股东（盖章）：{{partyName}}\\n\\n执行事务合伙人或委派代表（签字）：__________"}""";

    private static BatchDocumentTools tools(Path root) {
        ProjectFileService files = mock(ProjectFileService.class);
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.projectRoot(anyLong())).thenReturn(root);
        AtomicLong ids = new AtomicLong(100);
        when(files.createOrUpdateFile(anyLong(), any(), anyString(), anyString(), any(), anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> {
                    ProjectFile f = new ProjectFile();
                    f.setId(ids.incrementAndGet());
                    f.setProjectId(PROJECT_ID);
                    f.setName(inv.getArgument(2));
                    f.setFilePath(inv.getArgument(5));
                    return f;
                });
        FileTools fileTools = new FileTools(files, null, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        return new BatchDocumentTools(fileTools);
    }

    /** 10 位股东：自然人 4、公司 3、合伙企业 3。 */
    private static String shareholders() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= 10; i++) {
            String type = i <= 4 ? "natural_person" : i <= 7 ? "company" : "partnership";
            String name = i <= 4 ? "自然人" + i : i <= 7 ? "公司_" + i + "*有限公司" : "合伙" + i + "（有限合伙）";
            if (i > 1) sb.append(',');
            sb.append("{\"partyName\":\"").append(name).append("\",\"partyType\":\"").append(type).append("\"}");
        }
        return sb.append(']').toString();
    }

    private static String documents() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= 10; i++) sb.append(i > 1 ? "," : "").append("{\"文件\":\"决议").append(i).append("\"}");
        return sb.append(']').toString();
    }

    private static List<P> paragraphs(Path docx) throws Exception {
        List<P> out = new ArrayList<>();
        for (Object o : WordprocessingMLPackage.load(docx.toFile()).getMainDocumentPart().getContent()) {
            if (XmlUtils.unwrap(o) instanceof P p) out.add(p);
        }
        return out;
    }

    private static boolean startsNewPage(P p) {
        if (p.getPPr() != null && p.getPPr().getPageBreakBefore() != null && p.getPPr().getPageBreakBefore().isVal()) return true;
        for (Object o : p.getContent()) {
            if (XmlUtils.unwrap(o) instanceof R r) {
                for (Object c : r.getContent()) {
                    if (XmlUtils.unwrap(c) instanceof Br br && br.getType() == STBrType.PAGE) return true;
                }
            }
        }
        return false;
    }

    private static String text(P p) {
        StringBuilder sb = new StringBuilder();
        for (Object o : p.getContent()) {
            if (XmlUtils.unwrap(o) instanceof R r) {
                for (Object c : r.getContent()) {
                    if (XmlUtils.unwrap(c) instanceof org.docx4j.wml.Text t) sb.append(t.getValue());
                }
            }
        }
        return sb.toString();
    }

    @Test
    @DisplayName("10 位股东 × 10 份文件 → 一个 docx、100 节、99 个分页，落款按主体类型逐条正确")
    void tenByTenCombinedIsOneHundredPages(@TempDir Path root) throws Exception {
        String out = tools(root).generate_documents_batch("股东会签字页.docx", TEMPLATE, shareholders(), documents(),
                BLOCKS, null, PROJECT_ID, null, null);

        JsonNode r = JSON.readTree(out);
        assertEquals("success", r.path("status").asText(), out);
        assertEquals(100, r.path("manifest").path("sections").asInt());
        assertEquals(99, r.path("manifest").path("pageBreaksBetweenSections").asInt());
        assertEquals(40, r.path("manifest").path("partyTypes").path("natural_person").asInt());
        assertEquals(30, r.path("manifest").path("partyTypes").path("company").asInt());
        assertEquals(1, r.path("files").size());
        assertTrue(r.path("files").get(0).path("db_id").asLong() > 0);

        List<P> ps = paragraphs(root.resolve("股东会签字页.docx"));
        assertEquals(99, ps.stream().filter(BatchDocumentToolsTest::startsNewPage).count());
        // 每一页都从标题开始：分页落在下一节的标题上，没有空段
        assertTrue(ps.stream().filter(BatchDocumentToolsTest::startsNewPage).allMatch(p -> text(p).endsWith("签字页")));
        List<String> texts = ps.stream().map(BatchDocumentToolsTest::text).toList();
        assertEquals(40, texts.stream().filter(t -> t.startsWith("股东（签字）")).count());
        assertEquals(60, texts.stream().filter(t -> t.startsWith("股东（盖章）")).count());
        assertEquals(30, texts.stream().filter(t -> t.startsWith("执行事务合伙人")).count());
        assertEquals(30, texts.stream().filter(t -> t.startsWith("法定代表人")).count());
        // 名称里的 _ 与 * 原样落地，不被当成 Markdown 强调吃掉
        assertEquals(10, texts.stream().filter(t -> t.equals("股东（盖章）：公司_5*有限公司")).count());
        assertEquals(10, texts.stream().filter(t -> t.equals("姓名：自然人1")).count());
        assertFalse(texts.stream().anyMatch(t -> t.contains("{{") || t.contains("AWDPAGEBREAK")));
    }

    @Test
    @DisplayName("per_record：10 × 10 → 100 个独立 docx，文件名逐条替换")
    void tenByTenPerRecordIsOneHundredFiles(@TempDir Path root) throws Exception {
        String out = tools(root).generate_documents_batch("{{文件}}-{{partyName}}-签字页", TEMPLATE, shareholders(), documents(),
                BLOCKS, "per_record", PROJECT_ID, null, null);

        JsonNode r = JSON.readTree(out);
        assertEquals("success", r.path("status").asText(), out);
        assertEquals(100, r.path("files").size());
        try (Stream<Path> s = Files.list(root)) {
            assertEquals(100, s.filter(p -> p.toString().endsWith(".docx")).count());
        }
        List<String> texts = paragraphs(root.resolve("决议3-合伙9（有限合伙）-签字页.docx")).stream()
                .map(BatchDocumentToolsTest::text).toList();
        assertTrue(texts.contains("股东（盖章）：合伙9（有限合伙）"), texts.toString());
        assertTrue(texts.contains("执行事务合伙人或委派代表（签字）：__________"), texts.toString());
    }

    @Test
    @DisplayName("落款变体按 partyType 选：自然人签字、公司盖章；没有对应变体或缺 partyType 整批拒绝")
    void partyTypeSelectsTheSignatureBlock() {
        var plan = BatchDocumentTools.plan("x.docx", "{{signature_block}}",
                "[{\"partyName\":\"张三\",\"partyType\":\"natural_person\"},{\"partyName\":\"甲公司\",\"partyType\":\"company\"}]",
                null, BLOCKS, false);
        assertTrue(plan.problems().isEmpty(), plan.problems().toString());
        assertTrue(plan.sections().get(0).contains("姓名：张三") && !plan.sections().get(0).contains("盖章"));
        assertTrue(plan.sections().get(1).contains("股东（盖章）：甲公司") && plan.sections().get(1).contains("法定代表人"));

        var bad = BatchDocumentTools.plan("x.docx", "{{signature_block}}",
                "[{\"partyName\":\"乙\",\"partyType\":\"trust\"},{\"partyName\":\"丙\"}]", null, BLOCKS, false);
        assertEquals(2, bad.problems().size(), bad.problems().toString());
        assertTrue(bad.problems().get(0).contains("trust"), bad.problems().toString());
    }

    /** 0.92.0 真机 QA F4（dev-board#1900）的原样调用：自然人落款只有「签字：____ 日期：____」，法定代表人姓名不打印。 */
    private static final String QA_RECORDS = """
            [{"partyName":"张三","partyType":"natural_person"},
             {"partyName":"李四","partyType":"natural_person"},
             {"partyName":"北京青禾科技有限公司","法定代表人":"王五","partyType":"company"},
             {"partyName":"上海示例投资有限公司","法定代表人":"赵六","partyType":"company"},
             {"partyName":"深圳示例创投合伙企业（有限合伙）","委派代表":"钱七","partyType":"partnership"}]""";

    @Test
    @DisplayName("dev-board#1900：落款变体不印 {{partyName}} → 整批拒绝，指明哪一类缺名称")
    void signatureBlockWithoutPartyNameIsRejected(@TempDir Path root) throws Exception {
        String blocks = """
                {"natural_person": "签字：__________ 日期：__________",
                 "company": "{{partyName}}（盖章）\\n\\n法定代表人：{{法定代表人}}（签字）\\n\\n日期：__________",
                 "partnership": "{{partyName}}（盖章）\\n\\n委派代表：{{委派代表}}（签字）\\n\\n日期：__________"}""";
        String out = tools(root).generate_documents_batch("签字页汇总.docx", TEMPLATE, QA_RECORDS,
                "[{\"文件\":\"股东会决议\"},{\"文件\":\"股权转让协议\"}]", blocks, null, PROJECT_ID, null, null);
        assertTrue(out.startsWith("Error:"), out);
        assertTrue(out.contains("natural_person") && out.contains("{{partyName}}"), out);
        try (Stream<Path> s = Files.list(root)) {
            assertEquals(0, s.count());
        }
    }

    @Test
    @DisplayName("dev-board#1900：用了 {{signature_block}} 的记录必须带 partyName")
    void recordWithoutPartyNameIsRejected() {
        var plan = BatchDocumentTools.plan("x.docx", "{{signature_block}}",
                "[{\"姓名\":\"张三\",\"partyType\":\"natural_person\"}]", null,
                "{\"natural_person\":\"签字：____ {{partyName}}\"}", false);
        assertEquals(1, plan.problems().size(), plan.problems().toString());
        assertTrue(plan.problems().get(0).contains("partyName"), plan.problems().toString());
    }

    @Test
    @DisplayName("dev-board#1900：记录给了法定代表人 / 委派代表姓名，而这条用到的模板与落款都不印它 → 整批拒绝")
    void givenRepresentativeThatIsNotPrintedIsRejected() {
        String blocks = """
                {"natural_person": "{{partyName}}（签字）：__________",
                 "company": "{{partyName}}（盖章）\\n\\n法定代表人或授权代表（签字）：__________",
                 "partnership": "{{partyName}}（盖章）\\n\\n委派代表：{{委派代表}}（签字）：__________"}""";
        var plan = BatchDocumentTools.plan("x.docx", TEMPLATE, QA_RECORDS, "[{\"文件\":\"股东会决议\"}]", blocks, false);
        assertEquals(2, plan.problems().size(), plan.problems().toString());
        assertTrue(plan.problems().stream().allMatch(p -> p.contains("法定代表人")), plan.problems().toString());
        assertTrue(plan.problems().get(0).contains("王五") && plan.problems().get(1).contains("赵六"), plan.problems().toString());
    }

    @Test
    @DisplayName("dev-board#1900：5 位股东 × 2 份文件，每一页都印主体名称与代表人姓名，没有两页落款相同")
    void everyPageNamesItsParty(@TempDir Path root) throws Exception {
        String blocks = """
                {"natural_person": "股东（签字）：__________\\n\\n姓名：{{partyName}}\\n\\n日期：__________",
                 "company": "股东（盖章）：{{partyName}}\\n\\n法定代表人：{{法定代表人}}（签字）\\n\\n日期：__________",
                 "partnership": "股东（盖章）：{{partyName}}\\n\\n委派代表：{{委派代表}}（签字）\\n\\n日期：__________"}""";
        String out = tools(root).generate_documents_batch("签字页汇总.docx", TEMPLATE, QA_RECORDS,
                "[{\"文件\":\"股东会决议\"},{\"文件\":\"股权转让协议\"}]", blocks, null, PROJECT_ID, null, null);
        assertEquals("success", JSON.readTree(out).path("status").asText(), out);

        List<P> ps = paragraphs(root.resolve("签字页汇总.docx"));
        List<List<String>> pages = new ArrayList<>();
        for (P p : ps) {
            if (pages.isEmpty() || startsNewPage(p)) pages.add(new ArrayList<>());
            pages.get(pages.size() - 1).add(text(p));
        }
        assertEquals(10, pages.size());
        String[] names = {"张三", "李四", "北京青禾科技有限公司", "上海示例投资有限公司", "深圳示例创投合伙企业（有限合伙）"};
        String[] reps = {null, null, "法定代表人：王五（签字）", "法定代表人：赵六（签字）", "委派代表：钱七（签字）"};
        for (int i = 0; i < 10; i++) {
            List<String> page = pages.get(i);
            String name = names[i % 5];
            assertTrue(page.stream().anyMatch(t -> t.contains(name)), "page " + (i + 1) + " " + page);
            if (reps[i % 5] != null) assertTrue(page.contains(reps[i % 5]), "page " + (i + 1) + " " + page);
        }
        assertEquals(10, pages.stream().map(Object::toString).distinct().count());
    }

    @Test
    @DisplayName("缺字段 / 写坏的占位：整批不写任何文件，回执逐条列出")
    void unresolvedPlaceholdersAreRejected(@TempDir Path root) throws Exception {
        BatchDocumentTools t = tools(root);
        String out = t.generate_documents_batch("签字页.docx", "{{名称}}：{{持股比例}}",
                "[{\"名称\":\"张三\",\"持股比例\":\"10%\"},{\"名称\":\"李四\"}]", null, null, null, PROJECT_ID, null, null);
        assertTrue(out.startsWith("Error:"), out);
        assertTrue(out.contains("持股比例") && out.contains("2"), out);

        String malformed = t.generate_documents_batch("签字页.docx", "{{名称}：x", "[{\"名称\":\"张三\"}]",
                null, null, null, PROJECT_ID, null, null);
        assertTrue(malformed.startsWith("Error:"), malformed);

        String noBlocks = t.generate_documents_batch("签字页.docx", "{{signature_block}}", "[{\"名称\":\"张三\"}]",
                null, null, null, PROJECT_ID, null, null);
        assertTrue(noBlocks.startsWith("Error:"), noBlocks);
        try (Stream<Path> s = Files.list(root)) {
            assertEquals(0, s.count());
        }
    }

    @Test
    @DisplayName("路径穿越：文件名或记录值带 ../ 一律拒绝，项目目录外与目录内都不落文件")
    void pathTraversalIsRejected(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("projects/42"));
        BatchDocumentTools t = tools(root);
        String combined = t.generate_documents_batch("../41/伪造.docx", "{{名称}}", "[{\"名称\":\"张三\"}]",
                null, null, null, PROJECT_ID, null, null);
        assertTrue(combined.startsWith("Error:"), combined);

        String perRecord = t.generate_documents_batch("{{名称}}", "{{名称}}",
                "[{\"名称\":\"张三\"},{\"名称\":\"../../escape\"},{\"名称\":\"a/b\"}]", null, null, "per_record",
                PROJECT_ID, null, null);
        assertTrue(perRecord.startsWith("Error:"), perRecord);
        try (Stream<Path> s = Files.walk(dir)) {
            assertEquals(0, s.filter(Files::isRegularFile).count());
        }
    }

    @Test
    @DisplayName("超出上限整批拒绝；per_record 文件名重名拒绝")
    void capsAndDuplicateNames() {
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 101; i++) many.append(i > 0 ? "," : "").append("{\"n\":\"").append(i).append("\"}");
        many.append(']');
        try {
            BatchDocumentTools.plan("{{n}}", "{{n}}", many.toString(), null, null, true);
            throw new AssertionError("expected cap rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("100"), expected.getMessage());
        }
        var dup = BatchDocumentTools.plan("{{n}}", "{{n}}", "[{\"n\":\"甲\"},{\"n\":\"甲\"}]", null, null, true);
        assertEquals(1, dup.problems().size(), dup.problems().toString());
    }

    @Test
    @DisplayName("write_docx 也认独占一行的 <!-- pagebreak -->")
    void writeDocxHonoursPageBreakMarker(@TempDir Path root) throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.projectRoot(anyLong())).thenReturn(root);
        ProjectFile f = new ProjectFile();
        f.setId(7L);
        f.setProjectId(PROJECT_ID);
        f.setName("两页.docx");
        when(files.createOrUpdateFile(anyLong(), any(), anyString(), anyString(), any(), anyString(), anyString(), anyLong()))
                .thenReturn(f);
        FileTools ft = new FileTools(files, null, mock(EditorBridgeService.class), null, resolver, null, null, null, null);

        ft.write_docx("两页.docx", "第一页\n\n<!-- pagebreak -->\n\n第二页", PROJECT_ID, null, null, null);

        List<P> ps = paragraphs(root.resolve("两页.docx"));
        assertEquals(1, ps.stream().filter(BatchDocumentToolsTest::startsNewPage).count());
        assertEquals("第二页", text(ps.stream().filter(BatchDocumentToolsTest::startsNewPage).findFirst().orElseThrow()));
    }
}
