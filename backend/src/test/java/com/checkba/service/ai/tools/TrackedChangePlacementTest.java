// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.checkba.service.ai.tools.TrackedDocx.del;
import static com.checkba.service.ai.tools.TrackedDocx.ins;
import static com.checkba.service.ai.tools.TrackedDocx.p;
import static com.checkba.service.ai.tools.TrackedDocx.part;
import static com.checkba.service.ai.tools.TrackedDocx.run;
import static com.checkba.service.ai.tools.TrackedDocx.whole;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Where a tracked change is reported, and where it must not be. Contracts repeat sentences and change a few characters,
 * so the words alone never say which paragraph a change belongs to.
 */
class TrackedChangePlacementTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String S = "甲方有权单方解除本合同。";
    private static final String FINAL = "第三条 乙方逾期交货的，应按合同总价的5%向甲方支付违约金。";
    private static final String ORIGINAL = "第三条 乙方逾期交货的，应按合同总价的20%向甲方支付违约金。";
    private static final String REPLACED = "正文：删「20%」、加「5%」";

    private final EditorBridgeService bridge = mock(EditorBridgeService.class);
    private final ProjectFileService files = mock(ProjectFileService.class);
    private final DocumentEditTools tools = new DocumentEditTools(files, null, bridge, null, null, null, null, null);

    @BeforeEach
    void project() { ProjectContextHolder.setProjectId("7"); }

    @AfterEach
    void clear() { ProjectContextHolder.clear(); }

    private void file(long id, byte[] bytes) throws Exception {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(7L);
        f.setName("合同.docx");
        doReturn(f).when(files).getFile(id);
        doReturn(bytes).when(files).getFileBytes(eq(id), anyInt());
    }

    private void answers(String action, String fileId, Map<String, ?> content) throws Exception {
        Map<String, Object> reply = new java.util.LinkedHashMap<>(Map.of("success", true));
        reply.putAll(content);
        reply.put("sourceFileId", fileId);
        when(bridge.executeEditorCommand(eq(action), any())).thenReturn(JSON.writeValueAsString(reply));
    }

    private void revisions(String fileId, Map<?, ?>... rows) throws Exception {
        answers("list_revisions", fileId, Map.of("revisions", List.of(rows)));
    }

    private static Map<String, Object> row(String type, String text, int paraKey, int start, String paragraph) {
        Map<String, Object> row = new java.util.HashMap<>(Map.of("type", type, "text", text, "contiguous", false, "paraKey", paraKey,
                "start", start, "end", "Delete".equals(type) ? start : start + text.length()));
        row.put("paragraph", paragraph.substring(0, Math.min(120, paragraph.length())));   // the worker cuts it here
        return row;
    }

    private void text(String fileId, String... paragraphs) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String t : paragraphs) list.add(Map.of("index", list.size(), "text", t));
        answers("get_document_text", fileId, Map.of("paragraphs", list));
    }

    private JsonNode read() throws Exception { return JSON.readTree(tools.doc_get_document_text(null, null)); }

    private static void unmarked(JsonNode read, int paragraph) {
        assertFalse(read.at("/paragraphs/" + paragraph).has("trackedChanges"), read.toString());
    }

    private static String top(JsonNode read) { return read.at("/trackedChanges").toString(); }

    @Test
    @DisplayName("同一句话出现两次：正常的那一段不能带上另一段的修订")
    void repeatedSentence() throws Exception {
        // the deletion of the second one was accepted and not saved yet
        file(42, TrackedDocx.of(p("", run(S)) + whole("del", "", del(S))));
        revisions("42");
        text("42", S);
        JsonNode accepted = read();
        unmarked(accepted, 0);
        assertTrue(top(accepted).contains("正文：删「" + S + "」"), accepted.toString());

        file(42, TrackedDocx.of(p("", run(S)) + whole("ins", "", ins(S))));
        revisions("42", row("Insert", S + "\n", 1, 0, S));
        text("42", S, S);
        JsonNode kept = read();
        unmarked(kept, 0);
        assertTrue(kept.at("/paragraphs/1").has("trackedChanges"), kept.toString());
        assertFalse(top(kept).contains("uncertain"), kept.toString());

        String longer = "第五条 违约救济：" + S + "乙方另应承担律师费。";
        file(42, TrackedDocx.of(p("", run(longer)) + whole("del", "", del(S))));
        revisions("42");
        text("42", longer);
        unmarked(read(), 0);
    }

    @Test
    @DisplayName("长段落第 120 个字以后插入的短字也标到那一段")
    void shortInsertionLateInALongParagraph() throws Exception {
        String before = "第三条 乙方应当严格按照本合同约定的时间、地点及质量标准向甲方交付全部标的物，并提交完整的出厂合格证、质量检验报告、使用说明书及保修凭证等全套技术资料，"
                + "如乙方未能按期履行交货义务或交付的标的物不符合国家标准及本合同约定标准的，乙方应按合同总价的";
        String after = "向甲方支付违约金。";
        assertTrue(before.length() >= 120);
        file(42, TrackedDocx.of(p("", run(before + after))));
        revisions("42", row("Insert", "5%", 0, before.length(), before + "5%" + after));
        text("42", before + "5%" + after);
        JsonNode read = read();
        assertTrue(read.at("/paragraphs/0/trackedChanges").toString().contains("修订插入，尚未接受：「5%」"), read.toString());
    }

    @Test
    @DisplayName("一次插入好几段：逐段标；段内换行不算新的一段；段号对不上文字时只列在最上面")
    void insertionOverSeveralParagraphs() throws Exception {
        file(42, TrackedDocx.of(p("", run("前文"))));
        revisions("42", row("Insert", "新一\n新二\n", 1, 0, "新一"), row("Insert", "上行\n下行", 3, 2, "甲：上行\n下行"),
                row("Insert", "已经挪走的字", 0, 0, "已经挪走的字"));
        text("42", "前文", "新一", "新二", "甲：上行\n下行", "后文");
        JsonNode read = read();
        assertTrue(read.at("/paragraphs/1").has("trackedChanges") && read.at("/paragraphs/2").has("trackedChanges"), read.toString());
        assertTrue(read.at("/paragraphs/3/trackedChanges").toString().contains("「下行」"), read.toString());
        unmarked(read, 0);
        unmarked(read, 4);
        assertTrue(read.at("/trackedChanges/inserted").toString().contains("已经挪走的字"), read.toString());
    }

    @Test
    @DisplayName("用户刚拒绝删除、刚接受插入，还没存盘：说法中立，不能叫 AI 把现在有效的条款当成无效")
    void acceptedOrRejectedWithoutSaving() throws Exception {
        for (String kind : new String[]{"del", "ins"}) {
            byte[] saved = TrackedDocx.of(whole(kind, "", "del".equals(kind) ? del(ORIGINAL) : ins(ORIGINAL)));
            file(42, saved);
            revisions("42");
            text("42", ORIGINAL);
            JsonNode read = read();
            unmarked(read, 0);
            for (String said : new String[]{read.at("/trackedChanges/uncertain").asText(), TrackedChangeNotes.forPassage(saved)}) {
                assertTrue(said.contains("没认出来") && said.contains("刚接受或拒绝过、还没存盘") && said.contains("以 Word 或 WPS 里看到的为准"), said);
                assertFalse(said.contains("不要当作有效"), said);
            }
        }
    }

    @Test
    @DisplayName("同一段里 20% 改成 5%：编辑器不管显示成哪一种，清单都写明删了什么、加了什么")
    void smallReplacementInsideOneParagraph() throws Exception {
        byte[] saved = TrackedDocx.of(p("", run("第三条 乙方逾期交货的，应按合同总价的") + del("20%") + ins("5%") + run("向甲方支付违约金。")));
        file(42, saved);
        assertTrue(TrackedChangeNotes.forPassage(saved).contains(REPLACED));
        revisions("42");
        for (String shown : new String[]{FINAL, ORIGINAL, ORIGINAL.replace("20%", "20%5%")}) {
            text("42", shown);
            JsonNode read = read();
            unmarked(read, 0);
            assertTrue(read.at("/trackedChanges/uncertainItems/0").asText().startsWith(REPLACED + "，前面是「"), read.toString());
        }
        revisions("42", row("Delete", "20%", 0, 19, FINAL), row("Insert", "5%", 0, 19, FINAL));
        text("42", FINAL);
        JsonNode kept = read();
        assertTrue(kept.at("/paragraphs/0/trackedChanges").toString().contains("「5%」"), kept.toString());
        assertFalse(top(kept).contains("uncertain"), kept.toString());
        // only the insertion is missing: the list says so and no more
        revisions("42", row("Delete", "20%", 0, 19, FINAL));
        assertTrue(read().at("/trackedChanges/uncertainItems/0").asText().startsWith("正文：加「5%」"));
    }

    @Test
    @DisplayName("显示着的长修订不能抵消没显示的短修订；同样的字只显示了一部分时说明分不清")
    void oneListedChangeAnswersForOneRecordedChange() throws Exception {
        String shorter = "违约金为合同总价的20%";
        file(42, TrackedDocx.of(whole("del", "", del(shorter)) + whole("del", "", del(shorter + "（含税）"))));
        revisions("42", row("Delete", shorter + "（含税）", 1, 0, ""));
        text("42", shorter);
        JsonNode read = read();
        assertEquals(1, read.at("/trackedChanges/uncertainItems").size(), read.toString());
        assertTrue(top(read).contains("正文：删「" + shorter + "」"), read.toString());

        file(42, TrackedDocx.of(whole("del", "", del(S)) + whole("del", "", del(S))));
        revisions("42", row("Delete", S, 0, 0, ""));
        assertTrue(top(read()).contains("有 2 处修订，编辑器显示了 1 处，分不清是哪一处"));

        // typing on inside an insertion the file already has does not make it "not shown"
        file(42, TrackedDocx.of(p("", ins("并付清全部首款"))));
        revisions("42", row("Insert", "并付清全部首款及税费", 0, 0, "并付清全部首款及税费"));
        text("42", "并付清全部首款及税费");
        assertFalse(top(read()).contains("uncertain"));
    }

    @Test
    @DisplayName("表格：写明哪一格、什么字；页眉、脚注里的修订不标到正文")
    void tablesHeadersAndNotes() throws Exception {
        file(42, TrackedDocx.of("<w:tbl><w:tr><w:tc>" + p("", run("违约金")) + "</w:tc><w:tc>" + p("", ins("5万元")) + "</w:tc></w:tr></w:tbl>"));
        Map<String, Object> whole = row("Insert", "5万元", -1, 0, "5万元");
        whole.putAll(Map.of("inTable", true, "tableName", "表格1", "cellName", "B1"));
        revisions("42", whole);
        answers("table_read", "42", Map.of("table", "表格1", "cells", List.of(List.of("违约金", "5万元"))));
        String table = tools.doc_table_read(0, null, null, null);
        assertTrue(table.contains("表格「表格1」 B1 格里，修订插入，尚未接受：「5万元」"), table);
        whole.put("tableName", "表格2");
        revisions("42", whole);
        assertFalse(tools.doc_table_read(0, null, null, null).contains("trackedChanges"), "another table");

        Map<String, Object> shortOne = row("Insert", "5%", -1, 0, "5%");
        shortOne.put("inTable", true);   // the worker could not name the cell
        file(42, TrackedDocx.of("<w:tbl><w:tr><w:tc>" + p("", ins("5%")) + p("", run("说明文字")) + "</w:tc></w:tr></w:tbl>"));
        revisions("42", shortOne);
        answers("table_read", "42", Map.of("table", "表格1", "cells", List.of(List.of("5%\n说明文字"))));
        assertTrue(tools.doc_table_read(0, null, null, null).contains("表格里，修订插入，尚未接受：「5%」"));

        String title = "设备采购合同";
        file(42, TrackedDocx.ofParts(Map.of("word/document.xml", part("document", "<w:body>" + p("", run(title)) + "</w:body>"),
                "word/header1.xml", part("hdr", p("", ins(title))),
                "word/footnotes.xml", part("footnotes", "<w:footnote w:id=\"1\">" + p("", del("详见附件一说明。")) + "</w:footnote>"))));
        revisions("42", row("Insert", title, -1, 0, title));
        text("42", title);
        JsonNode read = read();
        unmarked(read, 0);
        assertTrue(top(read).contains("正文以外（页眉、页脚、脚注等），修订插入，尚未接受：「" + title + "」"), read.toString());
        assertTrue(top(read).contains("脚注：删「详见附件一说明。」"), read.toString());
        revisions("42");
        assertTrue(top(read()).contains("页眉：加「" + title + "」"));
    }

    @Test
    @DisplayName("只有空段、空白或格式的修订：读到的内容一字不差")
    void nothingToSay() throws Exception {
        String c1 = "第一条 正常条款。";
        file(42, TrackedDocx.of("<w:p/>" + p("", run(c1)) + whole("del", "", "") + p("", del("   "))));
        revisions("42", row("Delete", "\n", 1, 0, ""));
        text("42", "", c1, "");
        assertEquals(bridge.executeEditorCommand("get_document_text", null), tools.doc_get_document_text(null, null));
        file(42, TrackedDocx.of(p(TrackedDocx.formatChange(), run(c1))));
        revisions("42", row("ParagraphFormat", "", 0, 0, c1));
        assertEquals(bridge.executeEditorCommand("get_document_text", null), tools.doc_get_document_text(null, null));
    }

    @Test
    @DisplayName("查找结果的前后文带到了下一段的插入：命中的那一段不标")
    void searchContextOfTheNextParagraph() throws Exception {
        String c2 = "第二条 乙方应于2027年3月1日前交货。";
        file(42, TrackedDocx.of(p("", run(c2)) + whole("ins", "", ins(FINAL))));
        revisions("42", row("Insert", FINAL + "\n", 1, 0, FINAL));
        answers("find_text_locations", "42", Map.of("count", 1, "matches", List.of(Map.of("matchIndex", 0, "text", "交货。",
                "contextBefore", "第二条 乙方应于2027年3月1日前", "contextAfter", "\n" + FINAL, "paragraph", c2))));
        JsonNode found = JSON.readTree(tools.doc_find_text("交货。", null));
        assertFalse(found.at("/matches/0").has("trackedChanges"), found.toString());
        assertTrue(found.at("/trackedChanges/inserted/0").asText().startsWith("段落 1，"), found.toString());
    }

    @Test
    @DisplayName("读和查修订之间换了文件：提示重新读，另一份文件的修订一个字也不带进来")
    void documentSwitchedBetweenTheTwoCalls() throws Exception {
        file(42, TrackedDocx.of(p("", run(ORIGINAL))));
        file(99, TrackedDocx.of(whole("del", "", del(ORIGINAL)) + whole("ins", "", ins(S))));
        Map<?, ?> other = row("Insert", S, 0, 0, S);
        text("42", ORIGINAL);
        answers("get_clauses", "42", Map.of("clauses", List.of(Map.of("no", "第三条", "title", ORIGINAL, "startParagraph", 0, "endParagraph", 0))));
        for (String listedFrom : new String[]{"99", null}) {
            revisions(listedFrom, other);
            for (String raw : new String[]{tools.doc_get_document_text(null, null), tools.doc_get_clauses(), audit()}) {
                assertTrue(raw.contains("请重新读取一次"), raw);
                assertFalse(raw.contains("修订插入") || raw.contains("加「") || raw.contains("删「") || raw.contains(S), raw);
            }
        }
        // a structure audit reads page by page: the switch can also fall between two pages
        when(bridge.executeEditorCommand(eq("get_document_text"), any())).thenReturn(
                "{\"success\":true,\"truncated\":true,\"nextStartParagraph\":1,\"paragraphs\":[{\"index\":0,\"text\":\"" + ORIGINAL + "\"}],\"sourceFileId\":\"42\"}",
                "{\"success\":true,\"paragraphs\":[{\"index\":1,\"text\":\"第四条\"}],\"sourceFileId\":\"99\"}");
        revisions("99", other);
        String report = audit();
        assertTrue(report.contains("请重新读取一次") && !report.contains("删「"), report);
    }

    private String audit() {
        DocumentAuditTools audit = new DocumentAuditTools(bridge);
        ReflectionTestUtils.setField(audit, "projectFileService", files);
        return audit.doc_audit_structure();
    }

    @Test
    @DisplayName("原文件损坏、夹带外部实体、读不出来、太大：正文照给，并说明没有核对")
    void unreadableFiles() throws Exception {
        String c1 = "第一条 正常条款。";
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/hosts\">]>"
                + part("document", "<w:body><w:p><w:del><w:r><w:delText>&xxe;</w:delText></w:r></w:del></w:p></w:body>");
        revisions("42");
        text("42", c1);
        for (byte[] bytes : new byte[][]{"PK\u0003\u0004corrupt".getBytes(StandardCharsets.UTF_8),
                TrackedDocx.ofParts(Map.of("word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:del><unclosed></w:body>")),
                TrackedDocx.ofParts(Map.of("word/document.xml", xxe))}) {
            file(42, bytes);
            saysNotCompared(c1);
            assertTrue(TrackedChangeNotes.forPassage(bytes).contains("没能与原文件核对修订"));
        }
        for (Exception e : new Exception[]{new IOException("disk"), new ProjectFileService.FileReadLimitException()}) {
            doThrow(e).when(files).getFileBytes(eq(42L), anyInt());
            saysNotCompared(c1);
        }
    }

    private void saysNotCompared(String body) throws Exception {
        JsonNode read = read();
        assertEquals(body, read.at("/paragraphs/0/text").asText());
        assertTrue(read.at("/trackedChanges/warning").asText().contains("没能与原文件核对修订"), read.toString());
        assertFalse(read.toString().contains("localhost"), read.toString());
    }

    @Test
    @DisplayName("超过 500 条：清单到了上限，后面的不报成没显示")
    void moreChangesThanTheEditorLists() throws Exception {
        StringBuilder body = new StringBuilder();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 510; i++) {
            String t = "第" + i + "条 修订条款内容。";
            body.append(p("", ins(t)));
            if (i < 500) rows.add(row("Insert", t, i, 0, t));
        }
        file(42, TrackedDocx.of(body.toString()));
        revisions("42", rows.toArray(new Map<?, ?>[0]));
        JsonNode list = JSON.readTree(tools.doc_list_revisions());
        assertFalse(list.at("/trackedChanges").has("uncertainItems"), top(list));
        assertTrue(list.at("/trackedChanges/warning").asText().contains("没有逐条核对"), top(list));
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.atLeastOnce()).executeEditorCommand("list_revisions", Map.of("limit", 500));
    }

    @Test
    @DisplayName("清单太长就截断，并写明还有几处")
    void longListsAreCutAndSaySo() throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 100; i++) body.append(p("", del("第" + i + "条 已删除的条款。")));
        byte[] saved = TrackedDocx.of(body.toString());
        file(42, saved);
        revisions("42");
        text("42", "正文");
        JsonNode items = read().at("/trackedChanges/uncertainItems");
        assertEquals(41, items.size());
        assertEquals("还有 60 处没有列出", items.get(40).asText());
        assertTrue(TrackedChangeNotes.forPassage(saved).contains("还有 80 处没有列出"));
    }
}
