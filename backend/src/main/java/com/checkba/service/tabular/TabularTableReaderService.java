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
import com.checkba.service.ai.extraction.DocumentReadService;
import com.checkba.service.ai.extraction.ExtractionColumn;
import com.checkba.service.ai.extraction.ExtractionRunService;
import com.checkba.service.plugin.PluginBridgeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端读取并汇总一张表格审阅表的权威视图（dev-board#2557, #2572）。
 * 统一合并 PluginDoc 条目（列、行、文件组范围、律师确认/修改、显式锁定、风险旗标）与 ExtractionCell 抽取结果，
 * 复用与 {@code ExtractionRunService}、{@code table-model.js} 一致的实时过期（{@code stale_file} /
 * {@code stale_prompt} / {@code scopeSeq} / 依赖列变更）与有效确认判定，确保网格、问答、批量改表、尽调报告与外部分享口径统一。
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
    static final int ENTRY_PAGE_SIZE = 2_000;
    static final int MAX_ENTRY_PAGES = 500;
    static final int MAX_CONSISTENCY_RETRIES = 2;

    public record ConsistentEntryLoad(PluginDoc doc, List<PluginDocEntry> entries) {}

    private final PluginDocRepository pluginDocs;
    private final PluginDocEntryRepository pluginDocEntries;
    private final ExtractionCellRepository extractionCells;
    private final ExtractionRunRepository extractionRuns;
    private final ExtractionFileRepository extractionFiles;
    private final ProjectFileRepository projectFiles;
    private DocumentReadService documentReadService;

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

    @Autowired(required = false)
    public void setDocumentReadService(DocumentReadService documentReadService) {
        this.documentReadService = documentReadService;
    }

    public void setDocumentReader(DocumentReadService reader) {
        this.documentReadService = reader;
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

    /** 加载整张表的完整权威快照（支持 2000+ 行与 20000+ 条目完整分页读取，绝不静默截断）。 */
    public TabularTableSnapshot loadSnapshot(String pluginId, Long projectId, String tableId) {
        return loadSnapshot(pluginId, projectId, tableId, this.documentReadService);
    }

    /** The rows a model may not see: they rest on a file set as not for the AI (dev-board#2801). Use with withoutRows. */
    public Set<Long> rowsKeptFromAi(TabularTableSnapshot snap) {
        Set<Long> blocked = com.checkba.service.ProjectFileAccessService.aiBlockedFiles(snap.projectId(), projectFiles).stream()
                .map(ProjectFile::getId).collect(java.util.stream.Collectors.toSet());
        return blocked.isEmpty() ? Set.of() : snap.rowsFrom(blocked);
    }

    TabularTableSnapshot loadSnapshot(String pluginId, Long projectId, String tableId,
                                      DocumentReadService docReadOverride) {
        String pid = (pluginId == null || pluginId.isBlank()) ? TabularTableSnapshot.PLUGIN_ID : pluginId;
        PluginDoc doc = pluginDocs.findById(tableId).orElse(null);
        if (doc == null || !pid.equals(doc.getPluginId()) || !projectId.equals(doc.getProjectId())
                || !TabularTableSnapshot.TABLE_KIND.equals(doc.getKind())) {
            throw PluginBridgeException.notFound(LangText.of("审阅表不存在", "Review table not found"));
        }

        ConsistentEntryLoad consistent = loadConsistentEntries(pluginDocs, pluginDocEntries, doc, "%");
        doc = consistent.doc();
        List<PluginDocEntry> allEntries = consistent.entries();
        List<ProjectFile> allProjectFiles = projectFiles.findByProjectId(projectId);
        List<ExtractionCell> allCells = extractionCells.findByPluginIdAndProjectIdAndTableRef(pid, projectId, tableId);
        List<ExtractionRun> tableRuns = extractionRuns == null ? List.of()
                : extractionRuns.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(pid, projectId, tableId);

        Map<Long, ExtractionFile> latestRunFiles = new HashMap<>();
        if (!tableRuns.isEmpty() && extractionFiles != null) {
            for (ExtractionFile ef : extractionFiles.findByRunIdOrderByIdAsc(tableRuns.get(0).getId())) {
                latestRunFiles.put(ef.getFileId(), ef);
            }
        }

        Map<String, List<Long>> extractedGroupMembersByRunFile = new HashMap<>();
        Set<String> runIdsForCells = new HashSet<>();
        for (ExtractionCell ec : allCells) {
            if (ec.getRunId() != null && !ec.getRunId().isBlank()) runIdsForCells.add(ec.getRunId());
        }
        if (!runIdsForCells.isEmpty() && extractionFiles != null) {
            for (ExtractionFile ef : extractionFiles.findByRunIdIn(runIdsForCells)) {
                List<Long> members = parseCsvLongs(ef.getGroupFileIds());
                if (members.isEmpty()) members = List.of(ef.getFileId());
                extractedGroupMembersByRunFile.put(ef.getRunId() + "|" + ef.getFileId(), members);
            }
        }

        DocumentReadService effectiveDocRead = docReadOverride != null ? docReadOverride : this.documentReadService;
        Map<Long, String> playbookVersions = com.checkba.service.ai.extraction.PlaybookVersions.load(
                allCells, projectFiles, effectiveDocRead);
        return assembleSnapshot(pid, projectId, doc, allEntries, allProjectFiles, allCells,
                latestRunFiles, extractedGroupMembersByRunFile, effectiveDocRead, playbookVersions);
    }

    static TabularTableSnapshot assembleSnapshot(String pid,
                                                 Long projectId,
                                                 PluginDoc doc,
                                                 List<PluginDocEntry> allEntries,
                                                 List<ProjectFile> projectFileList,
                                                 List<ExtractionCell> allCells,
                                                 Map<Long, ExtractionFile> latestRunFiles,
                                                 Map<String, List<Long>> extractedGroupMembersByRunFile,
                                                 DocumentReadService docReadService) {
        return assembleSnapshot(pid, projectId, doc, allEntries, projectFileList, allCells,
                latestRunFiles, extractedGroupMembersByRunFile, docReadService, null);
    }

    /**
     * 共享的权威快照组装引擎（供 {@link #loadSnapshot} 与 {@link TabularShareService} 共用），
     * 保证网格、Ask、批量改表、尽调报告与外部分享对有效值、显式锁、过期状态（含 Playbook 版本变更）与有效确认的语义 100% 一致。
     */
    static TabularTableSnapshot assembleSnapshot(String pid,
                                                 Long projectId,
                                                 PluginDoc doc,
                                                 List<PluginDocEntry> allEntries,
                                                 List<ProjectFile> projectFileList,
                                                 List<ExtractionCell> allCells,
                                                 Map<Long, ExtractionFile> latestRunFiles,
                                                 Map<String, List<Long>> extractedGroupMembersByRunFile,
                                                 DocumentReadService docReadService,
                                                 Map<Long, String> preloadedPlaybookVersions) {
        List<TabularTableSnapshot.ColumnDef> cols = new ArrayList<>();
        List<RawRow> rawRows = new ArrayList<>();
        Map<String, Map<String, Object>> rawRvByKey = new LinkedHashMap<>();
        Map<String, Long> entryVersions = new HashMap<>();

        String tableInstructions = null;
        for (PluginDocEntry e : allEntries) {
            if ("meta".equals(e.getEntryKey())) {
                Map<String, Object> m = parseMap(e.getEntryValue());
                if (m != null && m.get("tableInstructions") != null) {
                    String ti = String.valueOf(m.get("tableInstructions")).trim();
                    if (!ti.isEmpty()) tableInstructions = ti;
                }
                break;
            }
        }

        for (PluginDocEntry e : allEntries) {
            entryVersions.put(e.getEntryKey(), e.getVersion());
            Map<String, Object> val = parseMap(e.getEntryValue());
            if (val == null) continue;
            String key = e.getEntryKey();
            if (key.startsWith("col:")) {
                String cid = key.substring(4);
                List<String> choices = parseStringList(val.get("choices"));
                Object rawDeps = val.get("dependsOnColumnIds") != null ? val.get("dependsOnColumnIds") : val.get("dependsOn");
                List<String> deps = parseStringList(rawDeps);
                Long playbookFileId = parseLongObj(val.get("playbookFileId"));
                String playbookStamp = str(val.get("playbookStamp"), "");
                String outputLang = str(val.get("outputLanguage"), "");
                String pHash = ExtractionColumn.hash(
                        val.get("title"), val.get("prompt"), val.get("type"),
                        val.get("choices"), val.get("guidance"), deps, playbookFileId,
                        outputLang.isEmpty() ? null : outputLang, tableInstructions);
                cols.add(new TabularTableSnapshot.ColumnDef(
                        cid,
                        str(val.get("title"), cid),
                        str(val.get("prompt"), ""),
                        str(val.get("type"), "text"),
                        intVal(val.get("order"), cols.size()),
                        str(val.get("guidance"), ""),
                        List.copyOf(choices),
                        List.copyOf(deps),
                        playbookFileId,
                        pHash,
                        str(val.get("playbookFileName"), ""),
                        playbookStamp
                ));
            } else if (key.startsWith("row:")) {
                Long fid = parseLong(key.substring(4));
                if (fid != null) {
                    List<Long> groupIds = parseLongList(val.get("groupFileIds"), fid);
                    String groupName = str(val.get("groupName"), "");
                    long scopeSeq = longVal(val.get("scopeSeq"), 0L);
                    rawRows.add(new RawRow(
                            fid,
                            str(val.get("pathAtAdd"), ""),
                            intVal(val.get("order"), rawRows.size()),
                            Boolean.TRUE.equals(val.get("off")),
                            groupIds,
                            groupName,
                            scopeSeq
                    ));
                }
            } else if (key.startsWith("rv:")) {
                rawRvByKey.put(key.substring(3), val);
            }
        }
        cols.sort(Comparator.comparingInt(TabularTableSnapshot.ColumnDef::order).thenComparing(TabularTableSnapshot.ColumnDef::id));
        rawRows.sort(Comparator.comparingInt(RawRow::order).thenComparingLong(RawRow::fileId));

        Map<Long, ProjectFile> projectFileMap = new HashMap<>();
        if (projectFileList != null) {
            for (ProjectFile pf : projectFileList) {
                if (pf.getDeletedAt() == null && !Boolean.TRUE.equals(pf.getIsDeleted())) {
                    projectFileMap.put(pf.getId(), pf);
                }
            }
        }

        // 计算所有活跃文件、文件组成员及参考标准（Playbook）的实时文件指纹，供 stale_file 与溯源版本使用
        Map<Long, String> liveFileStamps = new HashMap<>();
        if (docReadService != null) {
            Set<Long> stampIds = new HashSet<>();
            for (RawRow rr : rawRows) {
                stampIds.add(rr.fileId());
                stampIds.addAll(rr.groupFileIds());
            }
            for (TabularTableSnapshot.ColumnDef c : cols) {
                if (c.playbookFileId() != null) stampIds.add(c.playbookFileId());
            }
            if (extractedGroupMembersByRunFile != null) {
                for (List<Long> members : extractedGroupMembersByRunFile.values()) {
                    stampIds.addAll(members);
                }
            }
            for (Long fid : stampIds) {
                ProjectFile pf = projectFileMap.get(fid);
                if (pf != null) {
                    String s = docReadService.stamp(pf);
                    if (s != null) liveFileStamps.put(fid, s);
                }
            }
        }

        // 补齐每列的 Playbook 文件名（P1-1 溯源）；仅在列定义中明确记录了历史版本戳时才展示 playbookStamp，
        // 绝不用当前可变文件指纹伪造历史审阅版本。
        List<TabularTableSnapshot.ColumnDef> enrichedCols = new ArrayList<>(cols.size());
        for (TabularTableSnapshot.ColumnDef c : cols) {
            String pbName = c.playbookFileName() == null ? "" : c.playbookFileName();
            String pbStamp = c.playbookStamp() == null ? "" : c.playbookStamp();
            if (c.playbookFileId() != null) {
                ProjectFile pbFile = projectFileMap.get(c.playbookFileId());
                if (pbFile != null && pbName.isEmpty() && pbFile.getName() != null) {
                    pbName = pbFile.getName();
                }
            }
            enrichedCols.add(new TabularTableSnapshot.ColumnDef(
                    c.id(), c.title(), c.prompt(), c.type(), c.order(), c.guidance(),
                    c.choices(), c.dependsOnColumnIds(), c.playbookFileId(), c.promptHash(),
                    pbName, pbStamp
            ));
        }
        cols = enrichedCols;

        Map<String, TabularTableSnapshot.ColumnDef> colById = new LinkedHashMap<>();
        for (TabularTableSnapshot.ColumnDef c : cols) colById.put(c.id(), c);

        Map<String, ExtractionCell> cellMap = new HashMap<>();
        if (allCells != null) {
            for (ExtractionCell ec : allCells) {
                cellMap.put(TabularTableSnapshot.cellKey(ec.getFileId(), ec.getColumnId()), ec);
            }
        }

        // 若调用方未预加载 playbookVersions，则结合当前项目文件与 docReadService 计算最新 Playbook 内容哈希
        Map<Long, String> playbookVersions = preloadedPlaybookVersions;
        if (playbookVersions == null) {
            playbookVersions = new HashMap<>();
            if (docReadService != null && allCells != null) {
                for (ExtractionCell ec : allCells) {
                    Long pbId = ec.getPlaybookFileId();
                    if (pbId != null && !playbookVersions.containsKey(pbId)) {
                        ProjectFile pbFile = projectFileMap.get(pbId);
                        if (pbFile != null && !Boolean.TRUE.equals(pbFile.getIsFolder())) {
                            String h = docReadService.contentHash(pbFile);
                            if (h != null) playbookVersions.put(pbId, h);
                        }
                    }
                }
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
            String rawFileName = pf != null && pf.getName() != null && !pf.getName().isBlank()
                    ? pf.getName()
                    : lastSegment(path, String.valueOf(rr.fileId()));
            String fileName = (rr.groupFileIds().size() > 1 && !rr.groupName().isBlank())
                    ? rr.groupName()
                    : rawFileName;
            String folder = parentFolder(path);

            ExtractionFile latestRf = latestRunFiles == null ? null : latestRunFiles.get(rr.fileId());
            FileStatusInfo fsi = computeFileStatus(rr.fileId(), pf != null, cols, cellMap, latestRf);
            TabularTableSnapshot.RowEntry row = new TabularTableSnapshot.RowEntry(
                    rr.fileId(), fileName, path, folder, rr.order(), rr.off(),
                    fsi.status(), fsi.readPercent(), fsi.failureClass(), fsi.failureDetail(),
                    rr.groupFileIds(), rr.groupName(), rr.scopeSeq()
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

            // 预计算该行每格的基础过期标志，再按传递依赖图（A -> B -> C，带环路保护）计算实时源过期状态
            Map<String, Boolean> baseStaleByCol = new HashMap<>();
            for (TabularTableSnapshot.ColumnDef col : cols) {
                String key = TabularTableSnapshot.cellKey(rr.fileId(), col.id());
                ExtractionCell ec = cellMap.get(key);
                baseStaleByCol.put(col.id(), isCellBaseStale(
                        row, col, ec, liveFileStamps, extractedGroupMembersByRunFile, playbookVersions));
            }
            Map<String, Boolean> transitiveStaleMemo = new HashMap<>();

            for (TabularTableSnapshot.ColumnDef col : cols) {
                String key = TabularTableSnapshot.cellKey(rr.fileId(), col.id());
                ExtractionCell ec = cellMap.get(key);
                Map<String, Object> rv = rawRvByKey.get(key);
                boolean sourceStale = isColSourceStale(row, col.id(), colById, cellMap, rawRvByKey,
                        baseStaleByCol, transitiveStaleMemo, new HashSet<>());

                TabularTableSnapshot.EffectiveCell eff = buildEffectiveCell(
                        rr.fileId(), col, ec, rv, row, sourceStale, projectFileMap, liveFileStamps);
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

    /**
     * 一致性分页加载 PluginDoc 条目（P1-9）：
     * 使用标量 JPQL 查询（绕过 Hibernate 一级持久化上下文缓存）在分页前后校验实时
     * {@code doc.version} 与 {@code doc.entryCount}；并发变更时自动重试一次，
     * 仍不一致时显式报错拒绝返回半截或错位快照。
     */
    public static ConsistentEntryLoad loadConsistentEntries(PluginDocRepository docRepo,
                                                            PluginDocEntryRepository entryRepo,
                                                            PluginDoc initialDoc,
                                                            String pattern) {
        if (docRepo == null) {
            return loadConsistentEntries((java.util.function.Supplier<PluginDoc>) null, entryRepo, initialDoc, pattern);
        }
        String pat = (pattern == null || pattern.isBlank()) ? "%" : pattern;
        PluginDoc current = initialDoc;
        for (int attempt = 0; attempt < MAX_CONSISTENCY_RETRIES; attempt++) {
            Long liveVerBefore = docRepo.findLiveVersionById(current.getId());
            Integer liveCntBefore = docRepo.findLiveEntryCountById(current.getId());
            long versionBefore = liveVerBefore != null ? liveVerBefore : current.getVersion();
            int expectedCount = liveCntBefore != null ? liveCntBefore : current.getEntryCount();

            List<PluginDocEntry> loaded = loadAllEntries(entryRepo, current.getId(), pat);

            Long liveVerAfter = docRepo.findLiveVersionById(current.getId());
            Integer liveCntAfter = docRepo.findLiveEntryCountById(current.getId());
            PluginDoc after = null;
            if (liveVerAfter == null) {
                after = docRepo.findById(current.getId()).orElse(null);
                if (after != null) {
                    liveVerAfter = after.getVersion();
                    if (liveCntAfter == null) liveCntAfter = after.getEntryCount();
                }
            }
            boolean versionChanged = liveVerAfter != null && liveVerAfter != versionBefore;
            int verifyCount = (liveCntAfter != null && liveCntAfter > 0) ? liveCntAfter : expectedCount;
            boolean countMismatch = "%".equals(pat) && verifyCount > 0 && loaded.size() != verifyCount;

            if (!versionChanged && !countMismatch) {
                PluginDoc resolved = after != null ? after : current;
                if (liveVerAfter != null) resolved.setVersion(liveVerAfter);
                if (liveCntAfter != null) resolved.setEntryCount(liveCntAfter);
                return new ConsistentEntryLoad(resolved, loaded);
            }
            if (attempt < MAX_CONSISTENCY_RETRIES - 1) {
                PluginDoc reloaded = after != null ? after : docRepo.findById(current.getId()).orElse(current);
                if (liveVerAfter != null) reloaded.setVersion(liveVerAfter);
                if (liveCntAfter != null) reloaded.setEntryCount(liveCntAfter);
                current = reloaded;
                continue;
            }
            throw new PluginBridgeException("conflict", LangText.of(
                    "审阅表在读取期间发生并发修改或条目计数不一致，请重试以获取完整一致快照",
                    "Review table changed concurrently or entry count did not match document metadata; please retry for a consistent snapshot"));
        }
        throw new PluginBridgeException("conflict", LangText.of(
                "未能获取审阅表的一致快照，请重试",
                "Failed to load a consistent snapshot of the review table; please retry"));
    }

    public static ConsistentEntryLoad loadConsistentEntries(java.util.function.Supplier<PluginDoc> docReloader,
                                                            PluginDocEntryRepository entryRepo,
                                                            PluginDoc initialDoc,
                                                            String pattern) {
        String pat = (pattern == null || pattern.isBlank()) ? "%" : pattern;
        PluginDoc current = initialDoc;
        for (int attempt = 0; attempt < MAX_CONSISTENCY_RETRIES; attempt++) {
            long versionBefore = current.getVersion();
            int expectedCount = current.getEntryCount();
            List<PluginDocEntry> loaded = loadAllEntries(entryRepo, current.getId(), pat);

            PluginDoc after = (docReloader == null) ? null : docReloader.get();
            boolean versionChanged = after != null && after.getVersion() != versionBefore;
            int verifyCount = after != null && after.getEntryCount() > 0 ? after.getEntryCount() : expectedCount;
            boolean countMismatch = "%".equals(pat) && verifyCount > 0 && loaded.size() != verifyCount;

            if (!versionChanged && !countMismatch) {
                return new ConsistentEntryLoad(after != null ? after : current, loaded);
            }
            if (attempt < MAX_CONSISTENCY_RETRIES - 1 && after != null) {
                current = after;
                continue;
            }
            throw new PluginBridgeException("conflict", LangText.of(
                    "审阅表在读取期间发生并发修改或条目计数不一致，请重试以获取完整一致快照",
                    "Review table changed concurrently or entry count did not match document metadata; please retry for a consistent snapshot"));
        }
        throw new PluginBridgeException("conflict", LangText.of(
                "未能获取审阅表的一致快照，请重试",
                "Failed to load a consistent snapshot of the review table; please retry"));
    }

    /**
     * 完整分页加载 PluginDoc 条目（绝不静默在 20,000 条截断）。
     * 若触及极端分页上限仍有剩余条目，显式抛出异常而不是丢失人工编辑或锁定记录。
     */
    public static List<PluginDocEntry> loadAllEntries(PluginDocEntryRepository repo, String docId, String pattern) {
        List<PluginDocEntry> all = new ArrayList<>();
        String after = "";
        String pat = (pattern == null || pattern.isBlank()) ? "%" : pattern;
        for (int page = 0; page < MAX_ENTRY_PAGES; page++) {
            List<PluginDocEntry> batch = repo.page(docId, after, pat, PageRequest.of(0, ENTRY_PAGE_SIZE));
            if (batch.isEmpty()) return all;
            all.addAll(batch);
            if (batch.size() < ENTRY_PAGE_SIZE) return all;
            String nextAfter = batch.get(batch.size() - 1).getEntryKey();
            if (nextAfter == null || nextAfter.equals(after)) return all;
            after = nextAfter;
        }
        // 检查是否还有未读取条目，杜绝静默丢数
        List<PluginDocEntry> extra = repo.page(docId, after, pat, PageRequest.of(0, 1));
        if (!extra.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of(
                    "审阅表条目数超出安全分页上限，无法保证完整加载",
                    "Review table entry count exceeded pagination safety ceiling; refused to return truncated data"));
        }
        return all;
    }

    private static boolean isCellBaseStale(TabularTableSnapshot.RowEntry row,
                                           TabularTableSnapshot.ColumnDef col,
                                           ExtractionCell ec,
                                           Map<Long, String> liveFileStamps,
                                           Map<String, List<Long>> extractedGroupMembersByRunFile,
                                           Map<Long, String> playbookVersions) {
        if (ec == null || ec.getBasis() == null || "not_read".equals(ec.getBasis())) return false;
        if (ExtractionCell.PENDING.equals(ec.getStatus()) || ExtractionCell.RUNNING.equals(ec.getStatus())) return false;

        // 1. 持久状态标记（stale_prompt / stale_file / stale_playbook）或 Playbook 内容实时变化
        if (ExtractionCell.STALE_PROMPT.equals(ec.getStatus())
                || "stale_file".equals(ec.getStatus())
                || "stale_playbook".equals(ec.getStatus())) {
            return true;
        }
        if (playbookVersions != null && com.checkba.service.ai.extraction.PlaybookVersions.stale(ec, playbookVersions)) {
            return true;
        }
        // 2. 列问题/依赖/标准变更（promptHash 漂移）
        if (ec.getPromptHash() != null && !ec.getPromptHash().isBlank()
                && col.promptHash() != null && !col.promptHash().isBlank()
                && !ec.getPromptHash().equals(col.promptHash())) {
            return true;
        }
        // 3. 文件组范围变更（scopeSeq 或成员集合变更）
        if (row.scopeSeq() > 0 && ec.getSeq() <= row.scopeSeq()) {
            return true;
        }
        List<Long> currentMembers = row.groupFileIds() == null || row.groupFileIds().isEmpty()
                ? List.of(row.fileId()) : row.groupFileIds();
        List<Long> extractedMembers = (extractedGroupMembersByRunFile != null && ec.getRunId() != null)
                ? extractedGroupMembersByRunFile.get(ec.getRunId() + "|" + row.fileId())
                : null;
        if (extractedMembers != null && !currentMembers.equals(extractedMembers)) {
            return true;
        }
        // 若当前为多文件组但原抽取文件戳不是组戳（如旧单文件跑完后合并进组但未设置 scopeSeq）
        if (extractedMembers == null && currentMembers.size() > 1 && ec.getFileStamp() != null && !ec.getFileStamp().isBlank()) {
            String singleStamp = liveFileStamps.get(row.fileId());
            if (singleStamp != null && ec.getFileStamp().equals(singleStamp)) {
                return true;
            }
        }
        // 4. 实时文件内容指纹变更（与 ExtractionRunService.results 同一算法）
        if (ec.getFileStamp() != null && !ec.getFileStamp().isBlank() && !liveFileStamps.isEmpty()) {
            String currentStamp = computeCurrentFileStamp(row, currentMembers, liveFileStamps);
            if (currentStamp != null && !currentStamp.equals(ec.getFileStamp())) {
                return true;
            }
        }
        return false;
    }

    private static String computeCurrentFileStamp(TabularTableSnapshot.RowEntry row,
                                                  List<Long> members,
                                                  Map<Long, String> liveFileStamps) {
        if (members.size() > 1) {
            StringBuilder sb = new StringBuilder();
            boolean anyFound = false;
            for (Long mid : members) {
                if (sb.length() > 0) sb.append(',');
                String ms = liveFileStamps.get(mid);
                if (ms != null) anyFound = true;
                sb.append(mid).append('@').append(ms == null ? "" : ms);
            }
            return anyFound ? ExtractionRunService.compactStamp(sb.toString()) : null;
        }
        return liveFileStamps.get(row.fileId());
    }

    /**
     * 递归计算列在当前行的实时源过期状态（含基础过期 + 传递依赖 A -> B -> C + 批量归类覆盖上游），
     * 带环路检测与记忆化缓存。显式锁（{@code rv.locked=true}）不屏蔽上游过期向下游传播，
     * 仅律师手动覆盖（{@code state="edited"}）视作上游人工真值替代原抽取。
     */
    private static boolean isColSourceStale(TabularTableSnapshot.RowEntry row,
                                            String colId,
                                            Map<String, TabularTableSnapshot.ColumnDef> colById,
                                            Map<String, ExtractionCell> cellMap,
                                            Map<String, Map<String, Object>> rawRvByKey,
                                            Map<String, Boolean> baseStaleByCol,
                                            Map<String, Boolean> memo,
                                            Set<String> visiting) {
        if (memo.containsKey(colId)) return memo.get(colId);
        if (!visiting.add(colId)) return false; // 环路保护
        try {
            if (Boolean.TRUE.equals(baseStaleByCol.get(colId))) {
                memo.put(colId, true);
                return true;
            }
            TabularTableSnapshot.ColumnDef col = colById.get(colId);
            ExtractionCell ec = cellMap.get(TabularTableSnapshot.cellKey(row.fileId(), colId));
            boolean depStale = isDepInputsStale(row, col, ec, colById, cellMap, rawRvByKey,
                    baseStaleByCol, memo, visiting);
            memo.put(colId, depStale);
            return depStale;
        } finally {
            visiting.remove(colId);
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean isDepInputsStale(TabularTableSnapshot.RowEntry row,
                                            TabularTableSnapshot.ColumnDef col,
                                            ExtractionCell ec,
                                            Map<String, TabularTableSnapshot.ColumnDef> colById,
                                            Map<String, ExtractionCell> cellMap,
                                            Map<String, Map<String, Object>> rawRvByKey,
                                            Map<String, Boolean> baseStaleByCol,
                                            Map<String, Boolean> memo,
                                            Set<String> visiting) {
        if (col == null || ec == null || col.dependsOnColumnIds() == null || col.dependsOnColumnIds().isEmpty()) {
            return false;
        }
        long cellSeq = ec.getSeq();
        Instant cellUpdated = ec.getUpdatedAt() == null ? null
                : ec.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant();
        for (String depId : col.dependsOnColumnIds()) {
            if (!colById.containsKey(depId)) continue;
            String dk = TabularTableSnapshot.cellKey(row.fileId(), depId);
            ExtractionCell depCell = cellMap.get(dk);
            Map<String, Object> depRv = rawRvByKey.get(dk);
            if (depCell != null && cellSeq > 0 && depCell.getSeq() > cellSeq) return true;
            boolean depEdited = depRv != null && "edited".equals(str(depRv.get("state"), ""));
            if (depEdited) {
                long editSeq = longVal(depRv.get("editSeq"), -1L);
                if (editSeq >= 0 && cellSeq > 0 && editSeq >= cellSeq) return true;
                String at = str(depRv.get("at"), "");
                if (!at.isEmpty() && cellUpdated != null) {
                    try {
                        if (Instant.parse(at).isAfter(cellUpdated)) return true;
                    } catch (Exception ignored) {}
                }
            }
            // 上游经 AI 批量归类（batchValue / batchShort）改写后，下游依赖结论也必须失效重跑
            boolean depBatchOverridden = depRv != null && !depEdited
                    && (depRv.get("batchValue") != null || depRv.get("batchShort") != null);
            if (depBatchOverridden) {
                String batchAt = "";
                if (depRv.get("batch") instanceof Map<?, ?> bm) {
                    batchAt = str(((Map<String, Object>) bm).get("at"), "");
                }
                if (batchAt.isEmpty()) batchAt = str(depRv.get("at"), "");
                if (!batchAt.isEmpty() && cellUpdated != null) {
                    try {
                        if (Instant.parse(batchAt).isAfter(cellUpdated)) return true;
                    } catch (Exception ignored) {
                        return true;
                    }
                } else {
                    return true;
                }
            }
            // 仅上游人工手动修改（depEdited）屏蔽原抽取过期传播；显式锁（rv.locked=true）不使过期抽取变新，
            // 且支持多层传递依赖（A -> B -> C）。
            if (!depEdited && isColSourceStale(row, depId, colById, cellMap, rawRvByKey,
                    baseStaleByCol, memo, visiting)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断律师 {@code confirmed} 确认是否仍然有效：
     * 只要底层文件变更、文件组成员变更、列问题变更、依赖列变更，或 AI 抽取答案本身发生变化（{@code aiHash}/{@code aiSeq} 不匹配），
     * 旧确认立即失效，不得继续作为当前已确认事实对外展示或跳过复核。
     */
    public static boolean isConfirmationStillValid(TabularTableSnapshot.RowEntry row,
                                                   Map<String, Object> rv,
                                                   ExtractionCell ec,
                                                   boolean sourceStale) {
        if (rv == null || !"confirmed".equals(str(rv.get("state"), ""))) return false;
        if (sourceStale) return false;
        long rowScopeSeq = row == null ? 0L : row.scopeSeq();
        long rvScopeSeq = longVal(rv.get("scopeSeq"), 0L);
        if (rowScopeSeq > 0L && rvScopeSeq < rowScopeSeq) return false;
        if (ec == null || ec.getBasis() == null || "not_read".equals(ec.getBasis())) {
            return true;
        }
        String expectedHash = str(rv.get("aiHash"), "");
        if (!expectedHash.isEmpty()) {
            return expectedHash.equals(answerHash(ec));
        }
        long expectedSeq = longVal(rv.get("aiSeq"), 0L);
        if (expectedSeq > 0L && ec.getSeq() > 0L) {
            return expectedSeq == ec.getSeq();
        }
        return true;
    }

    /** 与 {@code table-model.js} {@code answerHash(cell)} 逐字节一致。 */
    public static String answerHash(ExtractionCell cell) {
        if (cell == null) return "";
        Object basis = cell.getBasis();
        JsonNode valueNode = readTreeSafe(cell.getValueJson());
        List<String> quoteTexts = new ArrayList<>();
        JsonNode quotesArr = readTreeSafe(cell.getQuotesJson());
        if (quotesArr != null && quotesArr.isArray()) {
            for (JsonNode q : quotesArr) {
                quoteTexts.add(q.path("text").asText(""));
            }
        }
        JsonNode conflictNode = readTreeSafe(cell.getConflictJson());
        String conflictKind = (conflictNode != null && conflictNode.isObject() && conflictNode.hasNonNull("kind"))
                ? conflictNode.get("kind").asText()
                : null;
        List<Object> tuple = new ArrayList<>(5);
        tuple.add(basis);
        tuple.add(valueNode);
        tuple.add(quoteTexts);
        tuple.add(conflictKind);
        if (cell.getPlaybookContentHash() != null) tuple.add(cell.getPlaybookContentHash());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsString(tuple).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Failed to hash extraction cell", e);
        }
    }

    private static TabularTableSnapshot.EffectiveCell buildEffectiveCell(long fileId,
                                                                         TabularTableSnapshot.ColumnDef col,
                                                                         ExtractionCell ec,
                                                                         Map<String, Object> rv,
                                                                         TabularTableSnapshot.RowEntry row,
                                                                         boolean sourceStale,
                                                                         Map<Long, ProjectFile> projectFileMap,
                                                                         Map<Long, String> liveFileStamps) {
        String rvState = rv == null ? "" : str(rv.get("state"), "");
        boolean lawyerEdited = "edited".equals(rvState);
        boolean rawConfirmed = "confirmed".equals(rvState);
        boolean validConfirmed = rawConfirmed && isConfirmationStillValid(row, rv, ec, sourceStale);
        boolean reconfirm = rawConfirmed && !validConfirmed;
        boolean explicitLocked = rv != null && Boolean.TRUE.equals(rv.get("locked"));
        // 统一锁定口径（P0-3）：显式锁定 || 律师手动修改 || 当前仍有效的律师确认
        boolean locked = explicitLocked || lawyerEdited || validConfirmed;

        Object rawFlag = rv == null ? null : (rv.get("flag") != null && !str(rv.get("flag"), "").isEmpty()
                ? rv.get("flag") : rv.get("risk"));
        String flag = normalizeFlag(rawFlag);
        String flagReason = rv == null ? "" : str(rv.get("flagReason"), "");

        boolean hasBatchValue = rv != null && (rv.get("batchValue") != null || rv.get("batchShort") != null);
        boolean hasFrozenConfirmedValue = validConfirmed && rv != null
                && (rv.get("confirmedValue") != null || rv.get("confirmedShort") != null);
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
        } else if (hasFrozenConfirmedValue) {
            if ("yesno".equals(col.type()) && rv.get("confirmedShort") != null) {
                effectiveValue = yesnoLabel(str(rv.get("confirmedShort"), "none"));
            } else {
                effectiveValue = str(rv.get("confirmedValue"), aiValue);
            }
            String note = str(rv.get("note"), "");
            if (!note.isBlank()) effectiveReason = note;
        } else if (validConfirmed && ec == null) {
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
        boolean cellStale = !lawyerEdited && !validConfirmed && sourceStale;
        String reviewCat = computeReviewCategory(row, ec, lawyerEdited, validConfirmed, cellStale, reconfirm, needsCheck, basis);

        List<TabularTableSnapshot.QuoteRef> quotes = parseQuotes(ec == null ? null : ec.getQuotesJson(), projectFileMap, liveFileStamps);
        List<TabularTableSnapshot.QuoteRef> oldQuotes = parseAmendedOldQuotes(conflictMap, projectFileMap, liveFileStamps);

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
                explicitLocked,
                lawyerEdited,
                validConfirmed,
                batchEdited,
                needsCheck,
                cellStale,
                reconfirm,
                flag,
                flagReason,
                quotes,
                oldQuotes,
                failureClass,
                failureDetail
        );
    }

    private static String computeReviewCategory(TabularTableSnapshot.RowEntry row, ExtractionCell ec,
                                                boolean edited, boolean confirmed, boolean stale,
                                                boolean reconfirm, boolean needsCheck, String basis) {
        if (row.isUnreadableOrFailed()) return "nores";
        if (edited) return "edited";
        if (confirmed) return "confirmed";
        if (ec == null || ExtractionCell.PENDING.equals(ec.getStatus()) || ExtractionCell.RUNNING.equals(ec.getStatus())) {
            return "pending";
        }
        if ("not_read".equals(basis)) return "nores";
        if (stale) return "stale";
        if (reconfirm || needsCheck) return "check";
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

    private record RawRow(long fileId, String pathAtAdd, int order, boolean off,
                          List<Long> groupFileIds, String groupName, long scopeSeq) {}
    private record FileStatusInfo(String status, int readPercent, String failureClass, String failureDetail) {}

    private static FileStatusInfo computeFileStatus(long fileId, boolean exists,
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

    static List<TabularTableSnapshot.QuoteRef> parseQuotes(String quotesJson, Map<Long, ProjectFile> projectFileMap) {
        return parseQuotes(quotesJson, projectFileMap, Map.of());
    }

    static List<TabularTableSnapshot.QuoteRef> parseQuotes(String quotesJson,
                                                           Map<Long, ProjectFile> projectFileMap,
                                                           Map<Long, String> liveFileStamps) {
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
                Long qFileId = parseJsonLong(q.get("fileId"));
                if (qFileId == null) qFileId = parseJsonLong(loc.get("fileId"));
                String qFileName = q.path("fileName").asText("");
                if (qFileName.isBlank()) qFileName = loc.path("fileName").asText("");
                ProjectFile mf = (qFileId != null && projectFileMap != null) ? projectFileMap.get(qFileId) : null;
                if (qFileName.isBlank() && mf != null && mf.getName() != null) {
                    qFileName = mf.getName();
                }
                // 仅保留引文自身明确记录的历史文件版本戳，绝不用当前实时文件戳替代历史引文版本
                String sourceVersion = q.path("fileStamp").asText("");
                if (sourceVersion.isBlank()) sourceVersion = loc.path("fileStamp").asText("");
                out.add(new TabularTableSnapshot.QuoteRef(
                        text, locType, page, clause, occ,
                        loc.path("cellAddress").asText(null),
                        loc.path("formula").asText(null),
                        qFileId,
                        qFileName.isBlank() ? null : qFileName,
                        sourceVersion.isBlank() ? null : sourceVersion));
            }
            return List.copyOf(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<TabularTableSnapshot.QuoteRef> parseAmendedOldQuotes(Map<String, Object> conflictMap,
                                                                           Map<Long, ProjectFile> projectFileMap,
                                                                           Map<Long, String> liveFileStamps) {
        if (!"amended".equals(str(conflictMap.get("kind"), ""))) return List.of();
        Object raw = conflictMap.get("quotes");
        if (raw == null) return List.of();
        try {
            return parseQuotes(JSON.writeValueAsString(raw), projectFileMap, liveFileStamps);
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

    private static JsonNode readTreeSafe(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readTree(json);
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

    private static long longVal(Object o, long fallback) {
        if (o instanceof Number n) return n.longValue();
        try {
            return o == null ? fallback : Long.parseLong(String.valueOf(o).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Long parseLong(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static Long parseLongObj(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        return parseLong(String.valueOf(o));
    }

    private static Long parseJsonLong(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return null;
        if (n.isNumber()) return n.asLong();
        if (n.isTextual()) return parseLong(n.asText());
        return null;
    }

    private static List<String> parseStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static List<Long> parseLongList(Object raw, long primaryId) {
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                Long id = parseLongObj(o);
                if (id != null && id > 0) out.add(id);
            }
        }
        if (out.isEmpty()) out.add(primaryId);
        return List.copyOf(out);
    }

    private static List<Long> parseCsvLongs(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<Long> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            Long id = parseLong(part);
            if (id != null && id > 0) out.add(id);
        }
        return List.copyOf(out);
    }
}
