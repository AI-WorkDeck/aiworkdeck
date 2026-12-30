// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.DocumentTextService;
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

import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the model is given for a contract whose 20% penalty clause is deleted and whose 5% clause is inserted, both as
 * tracked changes. The editor's replies are the ones the real editor gave for these three files.
 */
class TrackedChangeNotesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String C1 = "第一条 合同总价为人民币100万元。";
    private static final String OLD = "第三条 乙方逾期交货的，应按合同总价的20%向甲方支付违约金。";
    private static final String NEW = "第三条 乙方逾期交货的，应按合同总价的5%向甲方支付违约金。";
    private static final String C4 = "第四条 本合同自双方盖章之日起生效。";
    private static final String DELETED = "已用修订删除，尚未接受：「" + OLD + "」";
    private static final String INSERTED = "修订插入，尚未接受：「" + NEW + "」";
    private static final String WHOLE_INSERTED = "这一段全部是修订插入的文字，尚未接受";

    /** What the editor lists when it kept both changes. */
    private static final String BOTH = """
            {"index":0,"type":"Delete","author":"对方律师","text":"%s\\n","contiguous":false,"paraKey":2,"start":0,"end":0,"paragraph":"%s"},
            {"index":1,"type":"Insert","author":"对方律师","text":"%s\\n","contiguous":true,"paraKey":2,"start":0,"end":31,"paragraph":"%s"}
            """.formatted(OLD, NEW, NEW, NEW);
    /** The same with the paragraph format changes of the second file in between. */
    private static final String BOTH_WITH_FORMAT = """
            {"index":0,"type":"Delete","author":"对方律师","text":"%s","contiguous":false,"paraKey":2,"start":0,"end":0,"paragraph":"%s"},
            {"index":1,"type":"ParagraphFormat","author":"对方律师","text":"","contiguous":true,"paraKey":2,"start":0,"end":0,"paragraph":"%s"},
            {"index":2,"type":"Delete","author":"对方律师","text":"\\n","contiguous":true,"paraKey":2,"start":0,"end":0,"paragraph":"%s"},
            {"index":3,"type":"Insert","author":"对方律师","text":"%s","contiguous":true,"paraKey":2,"start":0,"end":30,"paragraph":"%s"},
            {"index":4,"type":"ParagraphFormat","author":"对方律师","text":"%s","contiguous":false,"paraKey":2,"start":0,"end":30,"paragraph":"%s"},
            {"index":5,"type":"Insert","author":"对方律师","text":"\\n","contiguous":true,"paraKey":2,"start":30,"end":31,"paragraph":"%s"}
            """.formatted(OLD, NEW, NEW, NEW, NEW, NEW, NEW, NEW, NEW);

    private final EditorBridgeService bridge = mock(EditorBridgeService.class);
    private final ProjectFileService files = mock(ProjectFileService.class);
    private final DocumentEditTools tools = new DocumentEditTools(files, null, bridge, null, null, null, null, null);

    @BeforeEach
    void project() { ProjectContextHolder.setProjectId("7"); }

    @AfterEach
    void clear() { ProjectContextHolder.clear(); }

    private static byte[] contract(String cellPr, String formatChange) throws Exception {
        String cell = "<w:tc>" + TrackedDocx.p(cellPr, TrackedDocx.run("甲方：测试甲公司")) + "</w:tc>";
        return TrackedDocx.of("<w:tbl><w:tr>" + cell + "</w:tr></w:tbl>" + TrackedDocx.p("", TrackedDocx.run(C1))
                + TrackedDocx.whole("del", formatChange, TrackedDocx.del(OLD))
                + TrackedDocx.whole("ins", formatChange, TrackedDocx.ins(NEW))
                + TrackedDocx.p("", TrackedDocx.run(C4)));
    }

    private static byte[] framePr() throws Exception { return contract("<w:framePr w:wrap=\"around\" w:y=\"1\"/>", ""); }

    private void open(byte[] saved, String revisions, String... paragraphs) throws Exception {
        ProjectFile file = new ProjectFile();
        file.setId(42L);
        file.setProjectId(7L);
        file.setName("合同.docx");
        when(files.getFile(42L)).thenReturn(file);
        when(files.getFileBytes(42L)).thenReturn(saved);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < paragraphs.length; i++) {
            text.append(i == 0 ? "" : ",").append("{\"index\":").append(i).append(",\"text\":\"").append(paragraphs[i]).append("\"}");
        }
        when(bridge.executeEditorCommand(eq("get_document_text"), any()))
                .thenReturn("{\"success\":true,\"totalParagraphs\":" + paragraphs.length + ",\"paragraphs\":[" + text + "],\"sourceFileId\":\"42\"}");
        when(bridge.executeEditorCommand(eq("list_revisions"), any()))
                .thenReturn("{\"success\":true,\"revisions\":[" + revisions + "],\"sourceFileId\":\"42\"}");
    }

    private JsonNode readAll() throws Exception { return JSON.readTree(tools.doc_get_document_text(null, null)); }

    @Test
    @DisplayName("编辑器打开时就丢了修订：删掉的 20% 又成了正文，必须当场写明，并要求告诉用户以 Word 为准")
    void editorLostTheChangesWhileOpening() throws Exception {
        open(framePr(), "", C1, OLD, NEW, C4);
        String raw = tools.doc_get_document_text(null, null);
        JsonNode read = JSON.readTree(raw);
        assertTrue(read.at("/paragraphs/1/trackedChanges").toString().contains(DELETED), raw);
        assertTrue(read.at("/paragraphs/2/trackedChanges").toString().contains(INSERTED), raw);
        assertTrue(read.at("/trackedChanges/uncertain").asText().contains("以 Word 里看到的为准"), raw);
        // a model answered "rely on what the editor shows", where the lost changes cannot be seen
        assertTrue(read.at("/trackedChanges/uncertain").asText().contains("编辑器里看不到这几处修订，请用 Word 或 WPS 打开原文件核对"), raw);
        assertTrue(raw.indexOf("trackedChanges") < raw.indexOf("paragraphs"), "说明放在正文前面，截断时不丢");
        assertEquals(OLD, read.at("/paragraphs/1/text").asText(), "正文一个字不改");
        assertFalse(read.at("/paragraphs/0").has("trackedChanges"), raw);
        assertFalse(read.at("/paragraphs/3").has("trackedChanges"), raw);
    }

    @Test
    @DisplayName("修订还在时：删除的字不给，插入的 5% 写明尚未接受，不说拿不准")
    void insertedWordsAreNamedWhenTheEditorKeptTheChanges() throws Exception {
        for (boolean format : new boolean[]{false, true}) {
            open(contract("", format ? TrackedDocx.formatChange() : ""), format ? BOTH_WITH_FORMAT : BOTH, C1, NEW, C4);
            JsonNode read = readAll();
            assertTrue(read.at("/paragraphs/1/trackedChanges").toString().contains(WHOLE_INSERTED), read.toString());
            assertTrue(read.at("/trackedChanges").has("notice"), read.toString());
            assertTrue(read.at("/trackedChanges/deletedNotShown").asText().contains("doc_list_revisions"), read.toString());
            assertFalse(read.at("/trackedChanges").has("uncertain"), read.toString());
            assertFalse(read.toString().contains("20%"), read.toString());
            assertFalse(read.toString().contains("编辑器里看不到"), "the editor does show them: " + read);
        }
    }

    @Test
    @DisplayName("没存盘的新修订也读得到：文件里没有，编辑器里有")
    void unsavedInsertionIsNamed() throws Exception {
        String edited = "第四条 本合同自双方盖章并付清首款之日起生效。";
        open(TrackedDocx.of(TrackedDocx.p("", TrackedDocx.run(C4))), """
                {"index":0,"type":"Insert","text":"并付清首款","contiguous":false,"paraKey":0,"start":12,"end":17,"paragraph":"%s"}
                """.formatted(edited), edited);
        JsonNode read = readAll();
        assertTrue(read.at("/paragraphs/0/trackedChanges").toString().contains("修订插入，尚未接受：「并付清首款」"), read.toString());
        assertFalse(read.at("/trackedChanges").has("uncertain"), read.toString());
    }

    @Test
    @DisplayName("没有修订的文件：原样返回，一个字不多")
    void cleanDocumentIsUntouched() throws Exception {
        open(TrackedDocx.of(TrackedDocx.p("", TrackedDocx.run(C1))), "", C1);
        assertEquals(bridge.executeEditorCommand("get_document_text", null), tools.doc_get_document_text(null, null));
    }

    @Test
    @DisplayName("查找、单段、条款、表格、修订清单都带同样的说明")
    void everyReadOfTheOpenDocumentCarriesTheNotes() throws Exception {
        open(framePr(), "", C1, OLD, NEW, C4);
        when(bridge.executeEditorCommand(eq("find_text_locations"), any())).thenReturn(
                "{\"success\":true,\"count\":1,\"matches\":[{\"matchIndex\":0,\"text\":\"违约金\",\"paragraph\":\"" + OLD + "\"}]}");
        when(bridge.executeEditorCommand(eq("get_paragraph"), any()))
                .thenReturn("{\"success\":true,\"index\":1,\"text\":\"" + OLD + "\",\"sourceFileId\":\"42\"}");
        when(bridge.executeEditorCommand(eq("get_clauses"), any())).thenReturn(
                "{\"success\":true,\"clauses\":[{\"no\":\"第三条\",\"title\":\"" + OLD + "\"},{\"no\":\"第三条\",\"title\":\"" + NEW + "\"}]}");
        when(bridge.executeEditorCommand(eq("get_outline"), any()))
                .thenReturn("{\"success\":true,\"outline\":[{\"paragraphIndex\":1,\"text\":\"" + OLD + "\"}]}");
        when(bridge.executeEditorCommand(eq("get_cursor_context"), any()))
                .thenReturn("{\"success\":true,\"before\":\"\",\"paragraph\":\"" + OLD + "\"}");
        when(bridge.executeEditorCommand(eq("table_read"), any()))
                .thenReturn("{\"success\":true,\"cells\":[[\"" + OLD + "\"]]}");

        JsonNode found = JSON.readTree(tools.doc_find_text("违约金", null));
        assertEquals(1, found.at("/matches/0/matchIndex").asInt());
        assertTrue(found.at("/matches/0/trackedChanges").toString().contains(DELETED), found.toString());
        JsonNode clauses = JSON.readTree(tools.doc_get_clauses());
        assertTrue(clauses.at("/clauses/0/trackedChanges").toString().contains(DELETED), clauses.toString());
        assertTrue(clauses.at("/clauses/1/trackedChanges").toString().contains(INSERTED), clauses.toString());
        for (String raw : new String[]{tools.doc_get_paragraph(1), tools.doc_get_outline(), tools.doc_get_cursor_context(),
                tools.doc_table_read(0, null, null, null), tools.doc_list_revisions()}) {
            assertTrue(raw.contains(DELETED), raw);
            assertTrue(JSON.readTree(raw).at("/trackedChanges/uncertain").asText().contains("以 Word 里看到的为准"), raw);
        }
    }

    @Test
    @DisplayName("开头或结尾是半截段落的文字（光标上下文、跨段选区）也写明")
    void cutParagraphsAreNamedToo() throws Exception {
        open(framePr(), "", C1, OLD, NEW, C4);
        when(bridge.executeEditorCommand(eq("get_cursor_context"), any())).thenReturn(JSON.writeValueAsString(java.util.Map.of(
                "success", true, "before", OLD.substring(12) + "\n" + NEW.substring(0, 5), "after", C1 + "\n" + OLD.substring(0, 24))));
        String raw = tools.doc_get_cursor_context();
        assertTrue(raw.contains(DELETED) && !raw.contains(INSERTED), raw);
        assertTrue(TrackedChangeNotes.forPassage(OLD.substring(12) + "\n" + C4, framePr()).contains(DELETED));
        assertTrue(TrackedChangeNotes.forPassage(C1 + "\r\n" + NEW.substring(0, 24), framePr()).contains(INSERTED));
        assertEquals("", TrackedChangeNotes.forPassage(C1 + "\n" + C4, framePr()));
    }

    @Test
    @DisplayName("结构审计：报告开头写明拿不准的修订")
    void structureAuditSaysWhatIsUncertain() throws Exception {
        open(framePr(), "", C1, OLD, NEW, C4);
        DocumentAuditTools audit = new DocumentAuditTools(bridge);
        ReflectionTestUtils.setField(audit, "projectFileService", files);
        String report = audit.doc_audit_structure();
        assertTrue(report.contains(DELETED) && report.contains("以 Word 里看到的为准"), report);
    }

    @Test
    @DisplayName("核对不了时照实说：清单读不到、原文件读不到")
    void saysSoWhenNothingCanBeCompared() throws Exception {
        open(contract("", ""), "", C1, NEW, C4);
        when(bridge.executeEditorCommand(eq("list_revisions"), any())).thenReturn("{\"error\":\"timeout\"}");
        JsonNode read = readAll();
        assertTrue(read.at("/trackedChanges/warning").asText().contains("以 Word 里看到的为准"), read.toString());
        assertTrue(read.at("/paragraphs/1/trackedChanges").toString().contains(INSERTED), read.toString());
        when(files.getFileBytes(42L)).thenThrow(new IllegalStateException("gone"));
        assertTrue(readAll().at("/trackedChanges/warning").asText().contains("没能与原文件核对修订"));
    }

    @Test
    @DisplayName("别的项目的文件不去读")
    void fileOfAnotherProjectIsNotRead() throws Exception {
        open(framePr(), "", C1, OLD, NEW, C4);
        ProjectContextHolder.setProjectId("8");
        assertFalse(readAll().at("/paragraphs/1").has("trackedChanges"));
    }

    @Test
    @DisplayName("没开着的文件：三种写法读原文件都分得清删除和插入")
    void readingTheFileItselfMarksBoth() throws Exception {
        for (byte[] docx : new byte[][]{framePr(), contract("", TrackedDocx.formatChange()), contract("", "")}) {
            String text = new DocumentTextService(null).parse(new ByteArrayInputStream(docx));
            assertTrue(text.contains("⟦删:" + OLD + "⟧") && text.contains("⟦增:" + NEW + "⟧"), text);
        }
    }
}
