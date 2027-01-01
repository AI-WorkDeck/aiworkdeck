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

    @Test
    void p0_1_scansAll2000RowsAndFindsSoleMatchAtRow1999() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需要同意", "yesno", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = new ArrayList<>(2000);
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>(2000);
        for (int i = 1; i <= 2000; i++) {
            long fid = 100L + i;
            String fname = String.format("CONTRACT-%04d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fname, fname, "", i - 1, false, "read", 100, "", ""));
            boolean soleTarget = (i == 1999);
            cells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1",
                    soleTarget ? "是（唯一触发项）" : "否",
                    soleTarget ? "是（唯一触发项）" : "否",
                    soleTarget ? "控制权变更必须经甲方书面同意。" : "无控制权变更条款。",
                    "clause", "todo", false, false, false, false, false,
                    soleTarget ? "red" : "none", "", List.of(), List.of(), "", ""
            ));
        }
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                2000, 2000, 0, 0, 0, 0, 0, 2000, 0, 0, 0, 1, 0, 0, 1, 0, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "2000份合同表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        ChatModelFactory factory = Mockito.mock(ChatModelFactory.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        ChatLanguageModel fakeModel = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                String prompt = messages.get(messages.size() - 1).toString();
                if (prompt.contains("用户问题：") || prompt.contains("User question:")) {
                    // Final synthesis
                    assertTrue(prompt.contains("2099:q1"), "Final synthesis prompt must include sole match at row #1,999");
                    return Response.from(AiMessage.from("全表 2000 份合同中唯一需同意合同为 [[cell:tbl1:2099:q1|CONTRACT-1999.docx · 控制权变更]]。"));
                }
                if (prompt.contains("fileId=2099")) {
                    return Response.from(AiMessage.from("命中第 1999 行 [[cell:tbl1:2099:q1|CONTRACT-1999.docx · 控制权变更]]"));
                }
                return Response.from(AiMessage.from("NONE"));
            }
        };
        when(factory.getAuxChatModel()).thenReturn(fakeModel);

        TabularAskService service = new TabularAskService(reader, factory, null);
        TabularAskService.AskResult res = service.ask("tabular-review", 1L, 7L, "tbl1", "找出所有需同意合同", null, "zh-CN");

        assertEquals(2000, res.totalRows());
        assertEquals(2000, res.scannedRows(), "All 2,000 rows must be scanned without silent truncation");
        assertEquals(0, res.truncatedRows());
        assertEquals(0, res.failedChunks());
        assertTrue(res.chunksUsed() > 1);
        assertEquals(1, res.citations().size());
        assertEquals(2099L, res.citations().get(0).fileId(), "Sole match at row #1,999 must be surfaced");
    }

    @Test
    void p0_1_hierarchicalReduceExceeding40kNotesPreservesTailAndHonestPartialDisclosureWhenCapped() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        ChatModelFactory factory = Mockito.mock(ChatModelFactory.class);
        // 120 rows where each map batch emits a huge 600-char note, exceeding our 1000-char test reduce ceiling
        TabularTableSnapshot snap = sampleSnapshot(120, false);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        ChatLanguageModel hierarchicalModel = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                String prompt = messages.get(messages.size() - 1).toString();
                if (prompt.contains("用户问题：") || prompt.contains("User question:")) {
                    // Final synthesis sees merged tail citation
                    assertTrue(prompt.contains("220:q1"), "Hierarchical reduce must carry tail citation to final synthesis");
                    return Response.from(AiMessage.from("最终结论包含尾部命中 [[cell:tbl1:220:q1|CJ-CG-2019-120.docx · 控制权变更]]。"));
                }
                if (prompt.contains("[Reduce Level ")) {
                    String tail = prompt.contains("220:q1") ? " [[cell:tbl1:220:q1|CJ-CG-2019-120.docx · 控制权变更]]" : "";
                    return Response.from(AiMessage.from("MERGED_SHORT" + tail));
                }
                String tail = prompt.contains("fileId=220") ? " [[cell:tbl1:220:q1|CJ-CG-2019-120.docx · 控制权变更]]" : "";
                return Response.from(AiMessage.from("LONG_NOTE_" + "X".repeat(500) + tail));
            }
        };
        when(factory.getAuxChatModel()).thenReturn(hierarchicalModel);

        // Part A: Exceed reduce threshold -> hierarchical reduce runs and covers 100% of rows
        TabularAskService hierService = new TabularAskService(reader, factory, null, 1_000, 2_500, 1_000, 50);
        TabularAskService.AskResult hierRes = hierService.ask("tabular-review", 1L, 7L, "tbl1", "汇总全部", null, "zh-CN");
        assertEquals(120, hierRes.totalRows());
        assertEquals(120, hierRes.scannedRows());
        assertEquals(0, hierRes.truncatedRows());
        assertTrue(hierRes.reduceRounds() >= 1, "Must run hierarchical reduce instead of breaking early");
        assertTrue(hierRes.citations().stream().anyMatch(c -> c.fileId() == 220L));

        // Part B: Cap maxChunks=2 -> exact non-zero truncatedRows, accurate chunksUsed, and disclosure banner
        TabularAskService cappedService = new TabularAskService(reader, factory, null, 1_000, 2_500, 40_000, 2);
        ChatLanguageModel simpleModel = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                return Response.from(AiMessage.from("命中 [[cell:tbl1:101:q1|CJ-CG-2019-001.docx · 控制权变更]]。"));
            }
        };
        when(factory.getAuxChatModel()).thenReturn(simpleModel);
        TabularAskService.AskResult cappedRes = cappedService.ask("tabular-review", 1L, 7L, "tbl1", "汇总全部", null, "zh-CN");
        assertEquals(2, cappedRes.chunksUsed(), "chunksUsed must reflect actual processed chunks");
        assertTrue(cappedRes.scannedRows() < 120);
        assertEquals(120 - cappedRes.scannedRows(), cappedRes.truncatedRows());
        assertTrue(cappedRes.truncatedRows() > 0);
        assertTrue(cappedRes.answer().contains("已覆盖 " + cappedRes.scannedRows() + " / 120 行，未覆盖 " + cappedRes.truncatedRows() + " 行"),
                "Must disclose exact partial coverage counts when capped: " + cappedRes.answer());
    }

    /** dev-board#3198: the next reduce level would send the same notes again, and they may have been answered and charged. */
    @Test
    void reduceStopsAfterA502InsteadOfSendingTheSameNotesAgain() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        ChatModelFactory factory = Mockito.mock(ChatModelFactory.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(sampleSnapshot(120, false));
        List<String> reduces = new ArrayList<>();
        ChatLanguageModel model = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                String prompt = messages.get(messages.size() - 1).toString();
                if (prompt.contains("用户问题：") || prompt.contains("User question:")) return Response.from(AiMessage.from("结论。"));
                int at = prompt.indexOf("[Reduce Level ");
                if (at >= 0) {
                    reduces.add(prompt.substring(at, at + 15));
                    throw new dev.ai4j.openai4j.OpenAiHttpException(502, "{\"error\":\"bad gateway\"}");
                }
                return Response.from(AiMessage.from("LONG_NOTE_" + "X".repeat(300)));
            }
        };
        when(factory.getAuxChatModel()).thenReturn(model);
        TabularAskService.AskResult res = new TabularAskService(reader, factory, null, 1_000, 2_500, 1_000, 50)
                .ask("tabular-review", 1L, 7L, "tbl1", "汇总全部", null, "zh-CN");
        assertFalse(reduces.isEmpty());
        assertEquals(List.of("[Reduce Level 1"), reduces.stream().distinct().toList());
        assertEquals(1, res.reduceRounds());
    }

    @Test
    void p1_1_preservesFileGroupMemberSourceInAskAndQueryStructured() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "违约金上限", "上限", "text", 0, "")
        );
        TabularTableSnapshot.RowEntry grpRow = new TabularTableSnapshot.RowEntry(
                101L, "战略采购协议组", "合同/主合同.docx", "合同", 0, false, "read", 100, "", "",
                List.of(101L, 102L), "战略采购协议组", 1L);
        TabularTableSnapshot.EffectiveCell ec = new TabularTableSnapshot.EffectiveCell(
                101L, "q1", "合同总额 30%", "合同总额 30%", "补充协议一将原 20% 提高至 30%。",
                "clause", "confirmed", true, false, false, true, false, false, false, false,
                "amber", "",
                List.of(new TabularTableSnapshot.QuoteRef("第三条 违约金上限变更为 30%。", "docx", 2, "第三条", 1, 102L, "补充协议一.docx")),
                List.of(), "", "");
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                1, 1, 0, 0, 0, 0, 0, 1, 1, 0, 0, 0, 1, 0, 0, 1, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "组测试表", 1L, "2026-12-20T00:00:00Z",
                cols, List.of(grpRow), Map.of("101:q1", ec), Map.of(), Map.of(), cov);

        String compact = TabularAskService.serializeRowCompact(snap, grpRow, null);
        assertTrue(compact.contains("[src=补充协议一.docx]"), "Compact ask serialization must retain member source file");

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDoc doc = new PluginDoc();
        doc.setId("tbl1");
        when(reader.resolveTable("tabular-review", 1L, "tbl1")).thenReturn(doc);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);
        TabularAskService service = new TabularAskService(reader, null, null);
        Map<String, Object> out = service.queryStructured("tabular-review", 1L, "tbl1", null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outRows = (List<Map<String, Object>>) out.get("rows");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outCells = (List<Map<String, Object>>) outRows.get(0).get("cells");
        assertEquals("补充协议一.docx", outCells.get(0).get("quoteSourceFile"));
        assertEquals("102", outCells.get(0).get("quoteSourceFileId"));
    }

    @Test
    void p0_1_round2_blankMapResponseCountsAsFailedChunkAndTruncatedCellsAndOversizedReduceNotesDisclosed() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "text", 0, "",
                        List.of(), List.of(), 900L, "ph1", "M&A_Playbook_v2.docx", "pb-stamp-2")
        );
        List<TabularTableSnapshot.RowEntry> rows = new java.util.ArrayList<>();
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        String longAnswer = "A".repeat(420) + " — DECISIVE_EXCEPTION_TAIL";
        for (int i = 1; i <= 40; i++) {
            long fid = 300L + i;
            String fname = String.format("LONG-%03d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fname, fname, "", i - 1, false, "read", 100, "", ""));
            cells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1", i == 1 ? longAnswer : "普通条款", "普通条款", "", "clause", "todo",
                    false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        }
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                40, 40, 0, 0, 0, 0, 0, 40, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "大长文表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        com.checkba.service.ai.ChatModelFactory factory = Mockito.mock(com.checkba.service.ai.ChatModelFactory.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        java.util.concurrent.atomic.AtomicInteger mapSeq = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<String> seenPrompts = new java.util.ArrayList<>();
        ChatLanguageModel model = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            seenPrompts.add(p);
            if (p.contains("用户问题：")) {
                return Response.from(AiMessage.from("综合结论：[[cell:tbl1:301:q1|LONG-001.docx · 控制权变更]]。"));
            }
            if (p.contains("[Reduce Level ")) {
                return Response.from(AiMessage.from("归并保留：[[cell:tbl1:301:q1|LONG-001.docx · 控制权变更]]" + (p.contains("TAIL_MARKER_999") ? " TAIL_MARKER_999" : "")));
            }
            int idx = mapSeq.incrementAndGet();
            if (idx == 2) {
                // Blank response from model must count as failed chunk, NOT scannedRows!
                return Response.from(AiMessage.from("   "));
            }
            if (idx == 1) {
                // Oversized single map note (> reduceMaxChars=600) must be split without silently dropping TAIL_MARKER_999
                return Response.from(AiMessage.from("命中 [[cell:tbl1:301:q1|LONG-001.docx · 控制权变更]] " + "X".repeat(700) + " TAIL_MARKER_999"));
            }
            return Response.from(AiMessage.from("NONE"));
        };
        when(factory.getAuxChatModel()).thenReturn(model);

        TabularAskService svc = new TabularAskService(reader, factory, null, 400, 700, 600, 50);
        TabularAskService.AskResult res = svc.ask("tabular-review", 1L, 7L, "tbl1", "检查例外", null, "zh-CN");

        assertEquals(1, res.failedChunks(), "Blank model map response must count as a failed chunk");
        assertTrue(res.truncatedRows() > 0, "Rows in blank-response chunk must count as truncatedRows");
        assertEquals(40 - res.scannedRows(), res.truncatedRows());
        assertEquals(1, res.truncatedCells(), "Clipped 420-char cell must be counted in truncatedCells");
        assertTrue(res.answer().contains("长文本截断提示"), "Server answer must disclose truncatedCells > 0: " + res.answer());
        assertTrue(res.answer().contains("部分覆盖提示"), "Server answer must disclose failed blank chunk: " + res.answer());
        assertTrue(seenPrompts.stream().anyMatch(p -> p.contains("playbook=M&A_Playbook_v2.docx@pb-stamp-2")),
                "Ask summary header must preserve Playbook provenance");
        assertTrue(seenPrompts.stream().anyMatch(p -> p.contains("[Reduce Level ") && p.contains("TAIL_MARKER_999")),
                "Oversized intermediate note must be split, not clipped, so tail marker survives into reduce");
    }
}
