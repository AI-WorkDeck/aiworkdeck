// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一张表格审阅表在服务端的只读快照（dev-board#2557）。
 * 合并了插件文档（列定义、行清单、律师确认/修改与风险旗标 {@code rv:*}）与宿主抽取结果（{@code extraction_cell}），
 * 供整表追问、自然语言批量整理与一键 Word 尽调报告共用。
 */
public record TabularTableSnapshot(
        String pluginId,
        Long projectId,
        String tableId,
        String tableName,
        long docVersion,
        String updatedAt,
        List<ColumnDef> columns,
        List<RowEntry> rows,
        Map<String, EffectiveCell> cellsByKey,
        Map<String, Map<String, Object>> rawRvByKey,
        Map<String, Long> entryVersions,
        CoverageAudit coverage
) {

    public static final String PLUGIN_ID = "tabular-review";
    public static final String TABLE_KIND = "tabular-review.table";

    public static final Set<String> VALID_FLAGS = Set.of("red", "amber", "green", "none");

    public static String cellKey(long fileId, String colId) {
        return fileId + ":" + colId;
    }

    public static String cellKey(String fileId, String colId) {
        return fileId + ":" + colId;
    }

    public record ColumnDef(
            String id,
            String title,
            String prompt,
            String type,
            int order,
            String guidance
    ) {}

    public record RowEntry(
            long fileId,
            String fileName,
            String filePath,
            String folder,
            int order,
            boolean off,
            /** read | partial | unreadable | failed | queued | missing */
            String fileStatus,
            int readPercent,
            String failureClass,
            String failureDetail
    ) {
        public boolean isUnreadableOrFailed() {
            return "unreadable".equals(fileStatus) || "failed".equals(fileStatus) || "missing".equals(fileStatus);
        }
    }

    public record QuoteRef(
            String text,
            String locatorType,
            Integer page,
            String clauseLabel,
            Integer occurrence,
            String cellAddress,
            String formula
    ) {
        public QuoteRef(String text, String locatorType, Integer page, String clauseLabel, Integer occurrence) {
            this(text, locatorType, page, clauseLabel, occurrence, null, null);
        }
    }

    public record EffectiveCell(
            long fileId,
            String colId,
            /** 展示值（优先级：律师修改 > AI 批量归类 > AI 抽取原值）。 */
            String effectiveValue,
            /** 原始 AI 抽取答案（供对比与审计）。 */
            String aiOriginalValue,
            String reason,
            /** clause | silent | not_read | pending */
            String basis,
            /** confirmed | edited | check | todo | none | stale | pending | nores */
            String reviewCategory,
            boolean locked,
            boolean lawyerEdited,
            boolean lawyerConfirmed,
            boolean batchEdited,
            boolean needsCheck,
            /** red | amber | green | none */
            String flag,
            String flagReason,
            List<QuoteRef> quotes,
            List<QuoteRef> amendedOldQuotes,
            String failureClass,
            String failureDetail
    ) {
        public boolean hasRiskFlag() {
            return "red".equals(flag) || "amber".equals(flag) || "green".equals(flag);
        }
    }

    public record UnreadableFile(
            long fileId,
            String fileName,
            String filePath,
            String folder,
            String status,
            String failureClass,
            String failureDetail
    ) {}

    public record CoverageAudit(
            int totalActiveFiles,
            int readableFiles,
            int partialFiles,
            int unreadableFilesCount,
            int failedFiles,
            int queuedFiles,
            int missingFiles,
            int totalCells,
            int confirmedCells,
            int editedCells,
            int needsCheckCells,
            int redFlagCells,
            int amberFlagCells,
            int greenFlagCells,
            int redFlagFiles,
            int amberFlagFiles,
            List<UnreadableFile> unreadableAndPendingFiles
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("totalFiles", totalActiveFiles);
            m.put("readableFiles", readableFiles);
            m.put("partialFiles", partialFiles);
            m.put("unreadableFiles", unreadableFilesCount);
            m.put("failedFiles", failedFiles);
            m.put("queuedFiles", queuedFiles);
            m.put("missingFiles", missingFiles);
            m.put("totalCells", totalCells);
            m.put("confirmedCells", confirmedCells);
            m.put("editedCells", editedCells);
            m.put("needsCheckCells", needsCheckCells);
            m.put("redFlagCells", redFlagCells);
            m.put("amberFlagCells", amberFlagCells);
            m.put("greenFlagCells", greenFlagCells);
            m.put("redFlagFiles", redFlagFiles);
            m.put("amberFlagFiles", amberFlagFiles);
            return m;
        }
    }

    public List<RowEntry> activeRows() {
        return rows.stream().filter(r -> !r.off()).toList();
    }

    public RowEntry findActiveRow(long fileId) {
        for (RowEntry r : rows) {
            if (!r.off() && r.fileId() == fileId) return r;
        }
        return null;
    }

    public ColumnDef findColumn(String colId) {
        if (colId == null) return null;
        for (ColumnDef c : columns) {
            if (colId.equals(c.id())) return c;
        }
        return null;
    }

    public EffectiveCell cell(long fileId, String colId) {
        return cellsByKey.get(cellKey(fileId, colId));
    }

    /** 校验某个 (fileId, colId) 是否确实是本表中的活跃格子，杜绝编造引用。 */
    public boolean hasValidCell(long fileId, String colId) {
        return findActiveRow(fileId) != null && findColumn(colId) != null;
    }

    /** 构造标准可点击格级引用标记：[[cell:tableId:fileId:colId|Filename · ColumnTitle]] */
    public String citationToken(long fileId, String colId) {
        RowEntry r = findActiveRow(fileId);
        ColumnDef c = findColumn(colId);
        if (r == null || c == null) return "";
        String fLabel = truncateLabel(sanitizeCitationLabel(r.fileName()), 96);
        String cLabel = truncateLabel(sanitizeCitationLabel(c.title()), 56);
        String label = truncateLabel(fLabel + " · " + cLabel, 160);
        return "[[cell:" + tableId + ":" + fileId + ":" + colId + "|" + label + "]]";
    }

    private static String sanitizeCitationLabel(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\[\\]|\\r\\n]+", " ").trim();
    }

    private static String truncateLabel(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, Math.max(1, max - 1)).trim() + "…";
    }
}
