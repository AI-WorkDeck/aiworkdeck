// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一张表格审阅表在服务端的只读快照（dev-board#2557, #2572）。
 * 合并了插件文档（列定义、行清单、文件组范围、律师确认/修改、显式锁定与风险旗标 {@code rv:*}）
 * 与宿主抽取结果（{@code extraction_cell}），统一计算实时过期（stale_file / stale_prompt /
 * scopeSeq / 依赖列变更）与有效确认语义，供整表追问、自然语言批量整理、Word 尽调报告与对外只读分享共用。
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
            String guidance,
            List<String> choices,
            List<String> dependsOnColumnIds,
            Long playbookFileId,
            String promptHash,
            String playbookFileName,
            String playbookStamp
    ) {
        public ColumnDef(String id, String title, String prompt, String type, int order, String guidance) {
            this(id, title, prompt, type, order, guidance, List.of(), List.of(), null, "", "", "");
        }

        public ColumnDef(String id, String title, String prompt, String type, int order, String guidance,
                         List<String> choices, List<String> dependsOnColumnIds, Long playbookFileId, String promptHash) {
            this(id, title, prompt, type, order, guidance, choices, dependsOnColumnIds, playbookFileId, promptHash, "", "");
        }
    }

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
            String failureDetail,
            List<Long> groupFileIds,
            String groupName,
            long scopeSeq
    ) {
        public RowEntry(long fileId, String fileName, String filePath, String folder, int order, boolean off,
                        String fileStatus, int readPercent, String failureClass, String failureDetail) {
            this(fileId, fileName, filePath, folder, order, off, fileStatus, readPercent, failureClass, failureDetail,
                    List.of(fileId), "", 0L);
        }

        public boolean isUnreadableOrFailed() {
            return "unreadable".equals(fileStatus) || "failed".equals(fileStatus) || "missing".equals(fileStatus);
        }

        public boolean isGroup() {
            return groupFileIds != null && groupFileIds.size() > 1;
        }
    }

    public record QuoteRef(
            String text,
            String locatorType,
            Integer page,
            String clauseLabel,
            Integer occurrence,
            String cellAddress,
            String formula,
            Long fileId,
            String fileName,
            String sourceVersion
    ) {
        public QuoteRef(String text, String locatorType, Integer page, String clauseLabel, Integer occurrence) {
            this(text, locatorType, page, clauseLabel, occurrence, null, null, null, null, null);
        }

        public QuoteRef(String text, String locatorType, Integer page, String clauseLabel, Integer occurrence,
                        String cellAddress, String formula) {
            this(text, locatorType, page, clauseLabel, occurrence, cellAddress, formula, null, null, null);
        }

        public QuoteRef(String text, String locatorType, Integer page, String clauseLabel, Integer occurrence,
                        Long fileId, String fileName) {
            this(text, locatorType, page, clauseLabel, occurrence, null, null, fileId, fileName, null);
        }

        public QuoteRef(String text, String locatorType, Integer page, String clauseLabel, Integer occurrence,
                        Long fileId, String fileName, String sourceVersion) {
            this(text, locatorType, page, clauseLabel, occurrence, null, null, fileId, fileName, sourceVersion);
        }
    }

    public record EffectiveCell(
            long fileId,
            String colId,
            /** 展示值（优先级：律师修改 > AI 批量归类/确认冻结值 > AI 抽取原值）。 */
            String effectiveValue,
            /** 原始 AI 抽取答案（供对比与审计）。 */
            String aiOriginalValue,
            String reason,
            /** clause | silent | not_read | pending */
            String basis,
            /** confirmed | edited | check | todo | none | stale | pending | nores */
            String reviewCategory,
            boolean locked,
            boolean explicitLocked,
            boolean lawyerEdited,
            boolean lawyerConfirmed,
            boolean batchEdited,
            boolean needsCheck,
            boolean stale,
            boolean reconfirm,
            /** red | amber | green | none */
            String flag,
            String flagReason,
            List<QuoteRef> quotes,
            List<QuoteRef> amendedOldQuotes,
            String failureClass,
            String failureDetail
    ) {
        public EffectiveCell(long fileId, String colId, String effectiveValue, String aiOriginalValue, String reason,
                             String basis, String reviewCategory, boolean locked, boolean lawyerEdited,
                             boolean lawyerConfirmed, boolean batchEdited, boolean needsCheck,
                             String flag, String flagReason, List<QuoteRef> quotes,
                             List<QuoteRef> amendedOldQuotes, String failureClass, String failureDetail) {
            this(fileId, colId, effectiveValue, aiOriginalValue, reason, basis, reviewCategory,
                    locked, false, lawyerEdited, lawyerConfirmed, batchEdited, needsCheck,
                    "stale".equals(reviewCategory), false,
                    flag, flagReason, quotes, amendedOldQuotes, failureClass, failureDetail);
        }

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

    /** Ids of the rows that rest on one of these files, alone or as part of a group. */
    public Set<Long> rowsFrom(Set<Long> fileIds) {
        return rows.stream().filter(r -> fileIds.contains(r.fileId())
                        || r.groupFileIds() != null && r.groupFileIds().stream().anyMatch(fileIds::contains))
                .map(RowEntry::fileId).collect(java.util.stream.Collectors.toSet());
    }

    /** The table without these rows, for a model: their cells hold extracts of files it may not read (dev-board#2801). */
    public TabularTableSnapshot withoutRows(Set<Long> rowIds) {
        if (rowIds.isEmpty()) return this;
        java.util.function.Predicate<String> kept = key -> rowIds.stream().noneMatch(id -> key.startsWith(id + ":"));
        Map<String, EffectiveCell> cells = new LinkedHashMap<>(cellsByKey);
        cells.keySet().removeIf(kept.negate());
        Map<String, Map<String, Object>> rv = new LinkedHashMap<>(rawRvByKey);
        rv.keySet().removeIf(kept.negate());
        CoverageAudit c = coverage;
        CoverageAudit named = c == null ? null : new CoverageAudit(c.totalActiveFiles(), c.readableFiles(), c.partialFiles(),
                c.unreadableFilesCount(), c.failedFiles(), c.queuedFiles(), c.missingFiles(), c.totalCells(),
                c.confirmedCells(), c.editedCells(), c.needsCheckCells(), c.redFlagCells(), c.amberFlagCells(),
                c.greenFlagCells(), c.redFlagFiles(), c.amberFlagFiles(),
                c.unreadableAndPendingFiles().stream().filter(f -> !rowIds.contains(f.fileId())).toList());
        return new TabularTableSnapshot(pluginId, projectId, tableId, tableName, docVersion, updatedAt, columns,
                rows.stream().filter(r -> !rowIds.contains(r.fileId())).toList(), cells, rv, entryVersions, named);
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
