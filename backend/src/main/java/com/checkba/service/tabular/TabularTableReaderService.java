// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.ExtractionFile;
import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.ExtractionFileRepository;
import com.checkba.repository.ExtractionRunRepository;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端读取并汇总一张表格审阅表的权威视图（dev-board#2557）。
 * 统一合并 PluginDoc 条目（列、行、律师确认/修改、风险旗标）与 ExtractionCell 抽取结果，
 * 确保律师确认/修改始终具有最高优先级，且未读/失败/部分读取文件永远透明统计。
 */
@Service
public class TabularTableReaderService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Set<String> UNREADABLE_CLASSES = Set.of(
            "no_text_layer", "ocr_not_allowed", "empty", "corrupt", "encrypted", "unsupported", "no_permission");
    private static final Set<String> RETRYABLE_CLASSES = Set.of("model_error", "timeout");
    private static final Pattern CHARS_RATIO = Pattern.compile("^(\\d+)/(\\d+)$");
    private static final Pattern ZH_CLAUSE = Pattern.compile("第[一二三四五六七八九十百零〇两\\d]{1,6}条");
    private static final Pattern EN_CLAUSE = Pattern.compile("\\b(?:Clause|Section|Article)\\s+\\d+(?:\\.\\d+)*", Pattern.CASE_INSENSITIVE);
    private static final int ENTRY_PAGE_SIZE = 2_000;
    private static final int MAX_ENTRY_PAGES = 100;

    private final PluginDocRepository pluginDocs;
    private final PluginDocEntryRepository pluginDocEntries;
    private final ExtractionCellRepository extractionCells;
    private final ExtractionRunRepository extractionRuns;
    private final ExtractionFileRepository extractionFiles;
    private final ProjectFileRepository projectFiles;
    private com.checkba.service.ai.extraction.DocumentReadService documentReader;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentReader(com.checkba.service.ai.extraction.DocumentReadService reader) { documentReader = reader; }

    public TabularTableReaderService(PluginDocRepository pluginDocs,
                                     PluginDocEntryRepository pluginDocEntries,
                                     ExtractionCellRepository extractionCells,
                                     ExtractionRunRepository extractionRuns,
                                     ExtractionFileRepository extractionFiles,
                                     ProjectFileRepository projectFiles) {
        this.pluginDocs = pluginDocs;
        this.pluginDocEntries = pluginDocEntries;
        this.extractionCells = extractionCells;
        this.extractionRuns = extractionRuns;
        this.extractionFiles = extractionFiles;
        this.projectFiles = projectFiles;
    }

    /** 列出当前项目下的所有表格审阅表摘要。 */
    public List<Map<String, Object>> listTables(String pluginId, Long projectId) {
        String pid = (pluginId == null || pluginId.isBlank()) ? TabularTableSnapshot.PLUGIN_ID : pluginId;
        List<Map<String, Object>> out = new ArrayList<>();
        for (PluginDoc doc : pluginDocs.findByPluginIdAndProjectIdOrderByCreatedAtAsc(pid, projectId)) {
            if (!TabularTableSnapshot.TABLE_KIND.equals(doc.getKind())) continue;
            TabularTableSnapshot snap = loadSnapshot(pid, projectId, doc.getId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tableId", doc.getId());
            item.put("name", doc.getName());
            item.put("version", doc.getVersion());
            item.put("updatedAt", snap.updatedAt());
            item.put("columnCount", snap.columns().size());
            item.put("columns", snap.columns().stream().map(c -> Map.of("id", c.id(), "title", c.title(), "type", c.type())).toList());
            item.put("coverage", snap.coverage().toMap());
            out.add(item);
        }
        return out;
    }

    /** 按名称或 ID 解析项目中的审阅表（tableId 缺省且项目仅有一张表时自动选中）。 */
    public PluginDoc resolveTable(String pluginId, Long projectId, String tableIdOrName) {
        String pid = (pluginId == null || pluginId.isBlank()) ? TabularTableSnapshot.PLUGIN_ID : pluginId;
        List<PluginDoc> all = pluginDocs.findByPluginIdAndProjectIdOrderByCreatedAtAsc(pid, projectId).stream()
                .filter(d -> TabularTableSnapshot.TABLE_KIND.equals(d.getKind()))
                .toList();
        if (all.isEmpty()) {
            throw PluginBridgeException.notFound(LangText.of("当前项目还没有表格审阅表", "No tabular review tables exist in this project"));
        }
        if (tableIdOrName == null || tableIdOrName.isBlank()) {
            if (all.size() == 1) return all.get(0);
            return all.stream()
                    .max(Comparator.comparing(PluginDoc::getUpdatedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                    .orElse(all.get(0));
        }
        String needle = tableIdOrName.trim();
        for (PluginDoc d : all) {
            if (d.getId().equals(needle)) return d;
        }
        for (PluginDoc d : all) {
            if (d.getName() != null && d.getName().equalsIgnoreCase(needle)) return d;
        }
        for (PluginDoc d : all) {
            if (d.getName() != null && d.getName().toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT))) {
                return d;
            }
        }
        throw PluginBridgeException.notFound(LangText.of("未找到指定的审阅表：" + needle, "Review table not found: " + needle));
    }

    /** 加载整张表的完整权威快照（支持 2000+ 行分页读取）。 */
    public TabularTableSnapshot loadSnapshot(String pluginId, Long projectId, String tableId) {
        String pid = (pluginId == null || pluginId.isBlank()) ? TabularTableSnapshot.PLUGIN_ID : pluginId;
        PluginDoc doc = pluginDocs.findById(tableId).orElse(null);
        if (doc == null || !pid.equals(doc.getPluginId()) || !projectId.equals(doc.getProjectId())
                || !TabularTableSnapshot.TABLE_KIND.equals(doc.getKind())) {
            throw PluginBridgeException.notFound(LangText.of("审阅表不存在", "Review table not found"));
        }

        List<PluginDocEntry> allEntries = loadAllEntries(doc.getId());
        List<TabularTableSnapshot.ColumnDef> cols = new ArrayList<>();
        List<RawRow> rawRows = new ArrayList<>();
        Map<String, Map<String, Object>> rawRvByKey = new LinkedHashMap<>();
        Map<String, Long> entryVersions = new HashMap<>();

        for (PluginDocEntry e : allEntries) {
            entryVersions.put(e.getEntryKey(), e.getVersion());
            Map<String, Object> val = parseMap(e.getEntryValue());
            if (val == null) continue;
            String key = e.getEntryKey();
            if (key.startsWith("col:")) {
                String cid = key.substring(4);
                cols.add(new TabularTableSnapshot.ColumnDef(
                        cid,
                        str(val.get("title"), cid),
                        str(val.get("prompt"), ""),
                        str(val.get("type"), "text"),
                        intVal(val.get("order"), cols.size()),
                        str(val.get("guidance"), "")
                ));
            } else if (key.startsWith("row:")) {
                Long fid = parseLong(key.substring(4));
                if (fid != null) {
                    rawRows.add(new RawRow(
                            fid,
                            str(val.get("pathAtAdd"), ""),
                            intVal(val.get("order"), rawRows.size()),
                            Boolean.TRUE.equals(val.get("off"))
                    ));
                }
            } else if (key.startsWith("rv:")) {
                rawRvByKey.put(key.substring(3), val);
            }
        }
        cols.sort(Comparator.comparingInt(TabularTableSnapshot.ColumnDef::order).thenComparing(TabularTableSnapshot.ColumnDef::id));
        rawRows.sort(Comparator.comparingInt(RawRow::order).thenComparingLong(RawRow::fileId));

        Map<Long, ProjectFile> projectFileMap = new HashMap<>();
        for (ProjectFile pf : projectFiles.findByProjectId(projectId)) {
            if (pf.getDeletedAt() == null && !Boolean.TRUE.equals(pf.getIsDeleted())) {
                projectFileMap.put(pf.getId(), pf);
            }
        }

        Map<String, ExtractionCell> cellMap = new HashMap<>();
        for (ExtractionCell ec : extractionCells.findByPluginIdAndProjectIdAndTableRef(pid, projectId, tableId)) {
            cellMap.put(TabularTableSnapshot.cellKey(ec.getFileId(), ec.getColumnId()), ec);
        }
        var playbookVersions = com.checkba.service.ai.extraction.PlaybookVersions.load(cellMap.values(), projectFiles, documentReader);

        Map<Long, ExtractionFile> latestRunFiles = new HashMap<>();
        List<ExtractionRun> tableRuns = extractionRuns.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(pid, projectId, tableId);
        if (!tableRuns.isEmpty()) {
            for (ExtractionFile ef : extractionFiles.findByRunIdOrderByIdAsc(tableRuns.get(0).getId())) {
                latestRunFiles.put(ef.getFileId(), ef);
            }
        }

        List<TabularTableSnapshot.RowEntry> rows = new ArrayList<>(rawRows.size());
        Map<String, TabularTableSnapshot.EffectiveCell> effectiveCells = new LinkedHashMap<>();
        List<TabularTableSnapshot.UnreadableFile> unreadableAndPending = new ArrayList<>();

        int activeCount = 0;
        int readableCount = 0;
        int partialCount = 0;
        int unreadableCount = 0;
        int failedCount = 0;
        int queuedCount = 0;
        int missingCount = 0;

        int confirmedCells = 0;
        int editedCells = 0;
        int needsCheckCells = 0;
        int redFlagCells = 0;
        int amberFlagCells = 0;
        int greenFlagCells = 0;
        Set<Long> redFlagFileIds = new HashSet<>();
        Set<Long> amberFlagFileIds = new HashSet<>();

        for (RawRow rr : rawRows) {
            ProjectFile pf = projectFileMap.get(rr.fileId());
            String path = resolveLogicalPath(pf, projectFileMap, rr.pathAtAdd());
            String fileName = pf != null && pf.getName() != null && !pf.getName().isBlank()
                    ? pf.getName()
                    : lastSegment(path, String.valueOf(rr.fileId()));
            String folder = parentFolder(path);

            FileStatusInfo fsi = computeFileStatus(rr.fileId(), pf != null, cols, cellMap, latestRunFiles.get(rr.fileId()));
            TabularTableSnapshot.RowEntry row = new TabularTableSnapshot.RowEntry(
                    rr.fileId(), fileName, path, folder, rr.order(), rr.off(),
                    fsi.status(), fsi.readPercent(), fsi.failureClass(), fsi.failureDetail()
            );
            rows.add(row);

            if (rr.off()) continue;
            activeCount++;
            switch (fsi.status()) {
                case "read" -> readableCount++;
                case "partial" -> {
                    partialCount++;
                    unreadableAndPending.add(new TabularTableSnapshot.UnreadableFile(
                            rr.fileId(), fileName, path, folder, "partial", fsi.failureClass(), fsi.failureDetail()));
                }
                case "unreadable" -> {
                    unreadableCount++;
                    unreadableAndPending.add(new TabularTableSnapshot.UnreadableFile(
                            rr.fileId(), fileName, path, folder, "unreadable", fsi.failureClass(), fsi.failureDetail()));
                }
                case "failed" -> {
                    failedCount++;
                    unreadableAndPending.add(new TabularTableSnapshot.UnreadableFile(
                            rr.fileId(), fileName, path, folder, "failed", fsi.failureClass(), fsi.failureDetail()));
                }
                case "missing" -> {
                    missingCount++;
                    unreadableAndPending.add(new TabularTableSnapshot.UnreadableFile(
                            rr.fileId(), fileName, path, folder, "missing", "missing", ""));
                }
                default -> {
                    queuedCount++;
                    unreadableAndPending.add(new TabularTableSnapshot.UnreadableFile(
                            rr.fileId(), fileName, path, folder, "queued", "", ""));
                }
            }

            for (TabularTableSnapshot.ColumnDef col : cols) {
                String key = TabularTableSnapshot.cellKey(rr.fileId(), col.id());
                ExtractionCell ec = cellMap.get(key);
                Map<String, Object> rv = rawRvByKey.get(key);
                TabularTableSnapshot.EffectiveCell eff = buildEffectiveCell(rr.fileId(), col, ec, rv, row,
                        com.checkba.service.ai.extraction.PlaybookVersions.stale(ec, playbookVersions));
                effectiveCells.put(key, eff);

                if (eff.lawyerConfirmed()) confirmedCells++;
                if (eff.lawyerEdited()) editedCells++;
                if ("check".equals(eff.reviewCategory())) needsCheckCells++;
                if ("red".equals(eff.flag())) {
                    redFlagCells++;
                    redFlagFileIds.add(rr.fileId());
                } else if ("amber".equals(eff.flag())) {
                    amberFlagCells++;
                    amberFlagFileIds.add(rr.fileId());
                } else if ("green".equals(eff.flag())) {
                    greenFlagCells++;
                }
            }
        }

        TabularTableSnapshot.CoverageAudit coverage = new TabularTableSnapshot.CoverageAudit(
                activeCount, readableCount, partialCount, unreadableCount, failedCount, queuedCount, missingCount,
                activeCount * cols.size(), confirmedCells, editedCells, needsCheckCells,
                redFlagCells, amberFlagCells, greenFlagCells,
                redFlagFileIds.size(), amberFlagFileIds.size(),
                List.copyOf(unreadableAndPending)
        );

        String updatedAt = doc.getUpdatedAt() == null ? null
                : doc.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant().toString();

        return new TabularTableSnapshot(
                pid, projectId, doc.getId(), doc.getName(), doc.getVersion(), updatedAt,
                List.copyOf(cols), List.copyOf(rows), effectiveCells, rawRvByKey, entryVersions, coverage
        );
    }

    private List<PluginDocEntry> loadAllEntries(String docId) {
        List<PluginDocEntry> all = new ArrayList<>();
        String after = "";
        for (int page = 0; page < MAX_ENTRY_PAGES; page++) {
            List<PluginDocEntry> batch = pluginDocEntries.page(docId, after, "%", PageRequest.of(0, ENTRY_PAGE_SIZE));
            if (batch.isEmpty()) break;
            all.addAll(batch);
            if (batch.size() < ENTRY_PAGE_SIZE) break;
            after = batch.get(batch.size() - 1).getEntryKey();
        }
        return all;
    }

    private TabularTableSnapshot.EffectiveCell buildEffectiveCell(long fileId,
                                                                  TabularTableSnapshot.ColumnDef col,
                                                                  ExtractionCell ec,
                                                                  Map<String, Object> rv,
                                                                  TabularTableSnapshot.RowEntry row, boolean stalePlaybook) {
        String rvState = rv == null ? "" : str(rv.get("state"), "");
        boolean lawyerConfirmed = "confirmed".equals(rvState) && !stalePlaybook;
        boolean lawyerEdited = "edited".equals(rvState);
        boolean locked = lawyerConfirmed || lawyerEdited;

        Object rawFlag = rv == null ? null : (rv.get("flag") != null && !str(rv.get("flag"), "").isEmpty()
                ? rv.get("flag") : rv.get("risk"));
        String flag = normalizeFlag(rawFlag);
        String flagReason = rv == null ? "" : str(rv.get("flagReason"), "");

        boolean hasBatchValue = rv != null && (rv.get("batchValue") != null || rv.get("batchShort") != null);
        boolean batchEdited = !lawyerEdited && hasBatchValue;

        Map<String, Object> valueMap = ec == null ? Map.of() : safeMap(ec.getValueJson());
        Map<String, Object> conflictMap = ec == null ? Map.of() : safeMap(ec.getConflictJson());
        Map<String, Object> failureMap = ec == null ? Map.of() : safeMap(ec.getFailureJson());

        String basis = ec == null || ec.getBasis() == null ? "pending" : ec.getBasis();
        String aiValue = extractAiAnswerText(ec, col, valueMap, conflictMap);
        String aiReason = extractAiReason(ec, valueMap, conflictMap);

        String effectiveValue;
        String effectiveReason = aiReason;
        if (lawyerEdited) {
            if ("yesno".equals(col.type()) && rv.get("short") != null) {
                effectiveValue = yesnoLabel(str(rv.get("short"), "none"));
            } else {
                effectiveValue = str(rv.get("value"), "");
            }
            String note = str(rv.get("note"), "");
            if (!note.isBlank()) effectiveReason = note;
        } else if (batchEdited) {
            if ("yesno".equals(col.type()) && rv.get("batchShort") != null) {
                effectiveValue = yesnoLabel(str(rv.get("batchShort"), "none"));
            } else {
                effectiveValue = str(rv.get("batchValue"), aiValue);
            }
            String bNote = str(rv.get("batchNote"), "");
            if (!bNote.isBlank()) effectiveReason = bNote;
        } else if (lawyerConfirmed && ec == null) {
            if ("yesno".equals(col.type()) && rv.get("short") != null) {
                effectiveValue = yesnoLabel(str(rv.get("short"), "none"));
            } else {
                effectiveValue = str(rv.get("value"), "");
            }
            effectiveReason = str(rv.get("note"), "");
        } else {
            effectiveValue = aiValue;
        }

        boolean needsCheck = computeNeedsCheck(ec, col, valueMap, conflictMap);
        String reviewCat = computeReviewCategory(row, ec, locked, lawyerEdited, lawyerConfirmed, needsCheck, basis);
        if (stalePlaybook && !lawyerEdited) reviewCat = "stale";

        List<TabularTableSnapshot.QuoteRef> quotes = parseQuotes(ec == null ? null : ec.getQuotesJson());
        List<TabularTableSnapshot.QuoteRef> oldQuotes = parseAmendedOldQuotes(conflictMap);

        String failureClass = str(failureMap.get("class"), "");
        String failureDetail = str(failureMap.get("detail"), "");

        return new TabularTableSnapshot.EffectiveCell(
                fileId, col.id(),
                effectiveValue == null ? "" : effectiveValue,
                aiValue == null ? "" : aiValue,
                effectiveReason == null ? "" : effectiveReason,
                basis,
                reviewCat,
                locked,
                lawyerEdited,
                lawyerConfirmed,
                batchEdited,
                needsCheck,
                flag,
                flagReason,
                quotes,
                oldQuotes,
                failureClass,
                failureDetail
        );
    }

    private static String computeReviewCategory(TabularTableSnapshot.RowEntry row, ExtractionCell ec,
                                                boolean locked, boolean edited, boolean confirmed,
                                                boolean needsCheck, String basis) {
        if (row.isUnreadableOrFailed()) return "nores";
        if (edited) return "edited";
        if (confirmed) return "confirmed";
        if (ec == null || ExtractionCell.PENDING.equals(ec.getStatus()) || ExtractionCell.RUNNING.equals(ec.getStatus())) {
            return "pending";
        }
        if ("not_read".equals(basis)) return "nores";
        if (ExtractionCell.STALE_PROMPT.equals(ec.getStatus()) || "stale_playbook".equals(ec.getStatus())) return "stale";
        if (needsCheck) return "check";
        if ("silent".equals(basis)) return "none";
        return "todo";
    }

    private static boolean computeNeedsCheck(ExtractionCell ec, TabularTableSnapshot.ColumnDef col,
                                             Map<String, Object> valueMap, Map<String, Object> conflictMap) {
        if (ec == null || !"clause".equals(ec.getBasis())) return false;
        String conflictKind = str(conflictMap.get("kind"), "");
        if (!conflictKind.isEmpty() && !"amended".equals(conflictKind)) return true;
        if (!ec.isVerified()) return true;
        if (valueMap.get("check") != null) return true;
        if ("yesno".equals(col.type()) && !(valueMap.get("bool") instanceof Boolean)) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static String extractAiAnswerText(ExtractionCell ec, TabularTableSnapshot.ColumnDef col,
                                              Map<String, Object> valueMap, Map<String, Object> conflictMap) {
        if (ec == null) return "";
        if ("not_read".equals(ec.getBasis())) return "";
        if ("silent".equals(ec.getBasis())) return LangText.of("未约定", "Not stated");
        if ("yesno".equals(col.type())) {
            String conflictKind = str(conflictMap.get("kind"), "");
            if ((!conflictKind.isEmpty() && !"amended".equals(conflictKind)) || !ec.isVerified()) {
                return LangText.of("需核对", "Needs check");
            }
            Object b = valueMap.get("bool");
            if (Boolean.TRUE.equals(b)) return LangText.of("是", "Yes");
            if (Boolean.FALSE.equals(b)) return LangText.of("否", "No");
            return LangText.of("需核对", "Needs check");
        }
        if ("date".equals(col.type()) && valueMap.get("date") != null) {
            return String.valueOf(valueMap.get("date"));
        }
        if ("amount".equals(col.type()) && valueMap.get("text") == null && valueMap.get("amount") instanceof Map<?, ?> amt) {
            Object v = ((Map<String, Object>) amt).get("value");
            String cur = str(((Map<String, Object>) amt).get("currency"), "");
            if (v != null) return (cur.isEmpty() ? "" : cur + " ") + v;
        }
        if (valueMap.get("text") != null) return String.valueOf(valueMap.get("text"));
        if (valueMap.get("choice") != null) return String.valueOf(valueMap.get("choice"));
        if (valueMap.get("date") != null) return String.valueOf(valueMap.get("date"));
        return ec.getDetail() != null ? ec.getDetail() : "";
    }

    private static String extractAiReason(ExtractionCell ec, Map<String, Object> valueMap, Map<String, Object> conflictMap) {
        if (ec == null) return "";
        if ("words_vs_figures".equals(str(conflictMap.get("kind"), ""))) {
            String t = str(valueMap.get("text"), "");
            if (!t.isEmpty()) return t;
            String n = str(conflictMap.get("note"), "");
            if (!n.isEmpty()) return n;
        }
        String r = str(valueMap.get("reason"), "");
        return !r.isEmpty() ? r : (ec.getDetail() == null ? "" : ec.getDetail());
    }

    private static String yesnoLabel(String shortVal) {
        return switch (shortVal == null ? "" : shortVal.toLowerCase(Locale.ROOT)) {
            case "yes" -> LangText.of("是", "Yes");
            case "no" -> LangText.of("否", "No");
            case "none" -> LangText.of("未约定", "Not stated");
            default -> LangText.of("需核对", "Needs check");
        };
    }

    public static String normalizeFlag(Object raw) {
        if (raw == null) return "none";
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "red", "high", "红", "红旗", "高风险" -> "red";
            case "amber", "yellow", "medium", "warn", "黄", "黄旗", "中风险" -> "amber";
            case "green", "low", "ok", "绿", "绿旗", "低风险" -> "green";
            default -> "none";
        };
    }

    private record RawRow(long fileId, String pathAtAdd, int order, boolean off) {}
    private record FileStatusInfo(String status, int readPercent, String failureClass, String failureDetail) {}

    private FileStatusInfo computeFileStatus(long fileId, boolean exists,
                                             List<TabularTableSnapshot.ColumnDef> cols,
                                             Map<String, ExtractionCell> cellMap,
                                             ExtractionFile rf) {
        if (!exists) return new FileStatusInfo("missing", 0, "missing", "");

        boolean anyCell = false;
        boolean anyAnswered = false;
        boolean partial = false;
        int pct = 100;
        String firstFailureClass = "";
        String firstFailureDetail = "";

        for (TabularTableSnapshot.ColumnDef col : cols) {
            ExtractionCell ec = cellMap.get(TabularTableSnapshot.cellKey(fileId, col.id()));
            if (ec == null) continue;
            anyCell = true;
            Map<String, Object> looked = safeMap(ec.getLookedJson());
            String chars = str(looked.get("chars"), "");
            Matcher m = CHARS_RATIO.matcher(chars);
            if (m.matches()) {
                long read = Long.parseLong(m.group(1));
                long total = Long.parseLong(m.group(2));
                if (total > 0 && read < total) {
                    partial = true;
                    pct = (int) Math.max(0, Math.min(99, (read * 100) / total));
                }
            }
            if ("not_read".equals(ec.getBasis())) {
                Map<String, Object> fail = safeMap(ec.getFailureJson());
                String fc = str(fail.get("class"), "");
                if (!fc.isEmpty() && firstFailureClass.isEmpty()) {
                    firstFailureClass = fc;
                    firstFailureDetail = str(fail.get("detail"), "");
                }
            } else if (!ExtractionCell.PENDING.equals(ec.getStatus()) && !ExtractionCell.RUNNING.equals(ec.getStatus())) {
                anyAnswered = true;
            }
        }

        if (rf != null && rf.getFailureClass() != null && !rf.getFailureClass().isBlank()
                && !"cancelled".equals(rf.getFailureClass()) && !"too_large".equals(rf.getFailureClass())) {
            String fc = rf.getFailureClass();
            String fd = rf.getFailureDetail() != null ? rf.getFailureDetail() : firstFailureDetail;
            if (UNREADABLE_CLASSES.contains(fc)) return new FileStatusInfo("unreadable", 0, fc, fd);
            if (RETRYABLE_CLASSES.contains(fc) && !anyAnswered) return new FileStatusInfo("failed", 0, fc, fd);
        }

        if (rf != null && rf.getCharsTotal() > 0 && rf.getCharsRead() < rf.getCharsTotal()
                && ExtractionFile.DONE.equals(rf.getStatus())) {
            partial = true;
            pct = (int) Math.max(0, Math.min(99, (rf.getCharsRead() * 100) / rf.getCharsTotal()));
        }

        if (!anyCell) return new FileStatusInfo("queued", 0, "", "");
        if (!anyAnswered && !firstFailureClass.isEmpty()) {
            if (UNREADABLE_CLASSES.contains(firstFailureClass)) {
                return new FileStatusInfo("unreadable", 0, firstFailureClass, firstFailureDetail);
            }
            if (RETRYABLE_CLASSES.contains(firstFailureClass)) {
                return new FileStatusInfo("failed", 0, firstFailureClass, firstFailureDetail);
            }
        }
        if (partial || "too_large".equals(firstFailureClass)) {
            return new FileStatusInfo("partial", pct, firstFailureClass, firstFailureDetail);
        }
        return new FileStatusInfo("read", 100, "", "");
    }

    private static List<TabularTableSnapshot.QuoteRef> parseQuotes(String quotesJson) {
        if (quotesJson == null || quotesJson.isBlank()) return List.of();
        try {
            JsonNode arr = JSON.readTree(quotesJson);
            if (!arr.isArray()) return List.of();
            List<TabularTableSnapshot.QuoteRef> out = new ArrayList<>();
            for (JsonNode q : arr) {
                if (!q.isObject()) continue;
                JsonNode loc = q.path("locator");
                String text = q.path("text").asText("");
                if (text.isBlank()) text = loc.path("quote").asText("");
                if (text.isBlank()) continue;
                String locType = loc.path("type").asText("");
                Integer page = loc.has("page") && loc.get("page").isInt() ? loc.get("page").asInt() : null;
                Integer occ = loc.has("occurrence") && loc.get("occurrence").isInt() ? loc.get("occurrence").asInt() : null;
                String clause = extractClauseHint(text);
                out.add(new TabularTableSnapshot.QuoteRef(text, locType, page, clause, occ,
                        loc.path("cellAddress").asText(null), loc.path("formula").asText(null)));
            }
            return List.copyOf(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<TabularTableSnapshot.QuoteRef> parseAmendedOldQuotes(Map<String, Object> conflictMap) {
        if (!"amended".equals(str(conflictMap.get("kind"), ""))) return List.of();
        Object raw = conflictMap.get("quotes");
        if (raw == null) return List.of();
        try {
            return parseQuotes(JSON.writeValueAsString(raw));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String extractClauseHint(String text) {
        if (text == null || text.isBlank()) return "";
        Matcher zm = ZH_CLAUSE.matcher(text);
        if (zm.find()) return zm.group();
        Matcher em = EN_CLAUSE.matcher(text);
        if (em.find()) return em.group();
        return "";
    }

    private static String resolveLogicalPath(ProjectFile pf, Map<Long, ProjectFile> byId, String fallback) {
        if (pf == null) return fallback == null ? "" : fallback;
        List<String> parts = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        ProjectFile cur = pf;
        while (cur != null && seen.add(cur.getId())) {
            if (cur.getName() != null && !cur.getName().isBlank()) parts.add(0, cur.getName());
            Long pid = cur.getParentId();
            cur = (pid == null || pid <= 0) ? null : byId.get(pid);
        }
        return parts.isEmpty() ? (fallback == null ? "" : fallback) : String.join("/", parts);
    }

    private static String lastSegment(String path, String fallback) {
        if (path == null || path.isBlank()) return fallback;
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static String parentFolder(String path) {
        if (path == null || path.isBlank()) return "";
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "";
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> safeMap(String json) {
        Map<String, Object> m = parseMap(json);
        return m == null ? Map.of() : m;
    }

    private static String str(Object o, String fallback) {
        if (o == null) return fallback;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static int intVal(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return null;
        }
    }
}
