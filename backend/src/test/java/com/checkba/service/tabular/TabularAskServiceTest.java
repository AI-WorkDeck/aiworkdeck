// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.PluginDoc;
import com.checkba.service.ai.ChatModelFactory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class TabularAskServiceTest {

    private static TabularTableSnapshot sampleSnapshot(int readableCount, boolean includeUnreadable) {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需要对方同意", "yesno", 0, ""),
                new TabularTableSnapshot.ColumnDef("q2", "违约金上限", "违约金比例或上限", "amount", 1, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = new ArrayList<>();
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        List<TabularTableSnapshot.UnreadableFile> unreadList = new ArrayList<>();

        for (int i = 1; i <= readableCount; i++) {
            long fid = 100L + i;
            String fname = String.format("CJ-CG-2019-%03d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fname, "重大合同/" + fname, "重大合同", i - 1, false, "read", 100, "", ""));
            boolean isConsent = (i % 2 == 1);
            cells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1",
                    isConsent ? "是" : "否",
                    "是",
                    isConsent ? "第12条约定控制权变更需提前书面同意。" : "无控制权变更限制。",
                    "clause", i == 1 ? "edited" : "todo",
                    i == 1, i == 1, false, false, false,
                    isConsent ? "red" : "green",
                    isConsent ? "需对方事先书面同意" : "",
                    List.of(new TabularTableSnapshot.QuoteRef("第十二条 如乙方实际控制人变更，须经甲方书面同意。", "docx", null, "第十二条", 1)),
                    List.of(), "", ""
            ));
            cells.put(TabularTableSnapshot.cellKey(fid, "q2"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q2",
                    "合同总额 20%", "合同总额 20%", "详见违约责任条款。",
                    "clause", "confirmed", true, false, true, false, false,
                    "none", "", List.of(), List.of(), "", ""
            ));
        }
        if (includeUnreadable) {
            long ufid = 999L;
            rows.add(new TabularTableSnapshot.RowEntry(ufid, "扫描合同.pdf", "重大合同/扫描合同.pdf", "重大合同", readableCount, false,
                    "unreadable", 0, "no_text_layer", "扫描件无文字层"));
            unreadList.add(new TabularTableSnapshot.UnreadableFile(ufid, "扫描合同.pdf", "重大合同/扫描合同.pdf", "重大合同",
                    "unreadable", "no_text_layer", "扫描件无文字层"));
        }

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                rows.size(), readableCount, 0, includeUnreadable ? 1 : 0, 0, 0, 0,
                rows.size() * cols.size(), readableCount, 1, 0,
                (readableCount + 1) / 2, 0, readableCount / 2,
                (readableCount + 1) / 2, 0, unreadList
        );
        return new TabularTableSnapshot("tabular-review", 1L, "tbl1", "并购尽调表", 3L, "2026-12-19T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);
    }

    @Test
    void validatesAndStripsHallucinatedCitations() {
        TabularTableSnapshot snap = sampleSnapshot(3, false);
        String raw = "存在控制权变更风险的合同包括 [[cell:tbl1:101:q1|任意别名]]、"
                + "编造行 [[cell:tbl1:99999:q1|幽灵合同 · 控制权变更]]、"
                + "编造列 [[cell:tbl1:101:q99|假列]] 与跨表 [[cell:other:101:q1|别表]]。";

        TabularAskService.ValidationOutput out = TabularAskService.validateAndCanonicalizeCitations(raw, snap);

        assertEquals(1, out.citations().size());
        assertEquals(101L, out.citations().get(0).fileId());
        assertEquals("q1", out.citations().get(0).colId());
        assertEquals(3, out.strippedInvalidCount());
        assertTrue(out.text().contains("[[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]"));
        assertFalse(out.text().contains("99999"));
        assertFalse(out.text().contains("q99"));
        assertFalse(out.text().contains("other"));
        assertTrue(out.text().contains("幽灵合同 · 控制权变更"));
    }

    @Test
    void appendsCoverageDisclosureWhenUnreadableFilesExistAndModelOmitsThem() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        ChatModelFactory factory = Mockito.mock(ChatModelFactory.class);
        ChatLanguageModel fakeModel = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                return Response.from(AiMessage.from("共找到 1 份需同意合同 [[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]。"));
            }
        };
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(sampleSnapshot(2, true));
        when(factory.getAuxChatModel()).thenReturn(fakeModel);

        TabularAskService service = new TabularAskService(reader, factory, null);
        TabularAskService.AskResult res = service.ask("tabular-review", 1L, 7L, "tbl1", "哪些合同控制权变更需同意？", null, "zh-CN");

        assertEquals(1, res.citations().size());
        assertEquals(1, res.chunksUsed());
        assertTrue(res.answer().contains("覆盖范围提示"), "Must disclose unreadable files when model omits them");
        assertTrue(res.answer().contains("不可读/失败/缺失 1 份"));
    }

    @Test
    void scalesLargeTablesViaChunkedMapReduceWithoutBlowingContext() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        ChatModelFactory factory = Mockito.mock(ChatModelFactory.class);
        AtomicInteger calls = new AtomicInteger();
        ChatLanguageModel fakeModel = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                int c = calls.incrementAndGet();
                return Response.from(AiMessage.from("批次摘要 #" + c + "：命中 [[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]。"));
            }
        };
        // 350 rows exceeds SINGLE_PASS_MAX_CHARS (36,000), forcing map-reduce chunking
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(sampleSnapshot(350, false));
        when(factory.getAuxChatModel()).thenReturn(fakeModel);

        TabularAskService service = new TabularAskService(reader, factory, null);
        TabularAskService.AskResult res = service.ask("tabular-review", 1L, 7L, "tbl1", "汇总控制权变更条款", null, "zh-CN");

        assertTrue(res.chunksUsed() > 1, "Large table should split into multiple chunks");
        assertEquals(res.chunksUsed() + 1, calls.get(), "Should run N map calls + 1 reduce synthesis call");
        assertEquals(1, res.citations().size());
    }

    @Test
    void structuredQueryFiltersByFlagAndReturnsAuthoritativeValues() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDoc doc = new PluginDoc();
        doc.setId("tbl1");
        when(reader.resolveTable("tabular-review", 1L, "tbl1")).thenReturn(doc);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(sampleSnapshot(4, true));

        TabularAskService service = new TabularAskService(reader, null, null);
        Map<String, Object> out = service.queryStructured("tabular-review", 1L, "tbl1",
                new TabularAskService.QueryFilter("q1", null, "red", null, null, null, true, 50, 0));

        assertEquals(2, out.get("matchedRowCount"));
        assertNotNull(out.get("unreadableOrPendingFiles"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) out.get("rows");
        assertEquals(2, rows.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cells = (List<Map<String, Object>>) rows.get(0).get("cells");
        assertEquals("[[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]", cells.get(0).get("citation"));
    }

    @Test
    void sanitizesLeakedInternalIdsAndEnumsOutsideCellCitations() {
        TabularTableSnapshot snap = sampleSnapshot(2, false);
        String raw = "2.1 控制权变更条款（q1）\n"
                + "- CJ-CG-2019-001.docx（fileId=101）：LAWYER_EDITED 风险极高（NEEDS_CHECK）"
                + " [[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]。";
        TabularAskService.ValidationOutput out = TabularAskService.validateAndCanonicalizeCitations(raw, snap);
        assertFalse(out.text().contains("fileId=101"), "Must strip leaked fileId= in prose");
        assertFalse(out.text().contains("（q1）"), "Must strip leaked column id in prose");
        assertFalse(out.text().contains("LAWYER_EDITED"), "Must localize leaked LAWYER_EDITED enum");
        assertFalse(out.text().contains("NEEDS_CHECK"), "Must localize leaked NEEDS_CHECK enum");
        assertTrue(out.text().contains("律师已修改"));
        assertTrue(out.text().contains("[[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]"), "Must preserve valid citation token intact");
    }
}
