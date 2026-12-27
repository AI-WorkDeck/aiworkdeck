// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.TabularBatchSnapshot;
import com.checkba.repository.TabularBatchSnapshotRepository;
import com.checkba.service.LangText;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 自然语言批量操表与风险标色（dev-board#2557, #2572）。
 *
 * <p>支持三类操作：
 * <ol>
 *   <li>{@code flag}：批量风险标色（{@code red} / {@code amber} / {@code green} / {@code none}）；</li>
 *   <li>{@code reclassify}：整列统一归类/规范化（写入 {@code rv.batchValue}，保留原 AI 值并记入 {@code rv.batch}）；</li>
 *   <li>{@code filter}：自然语言筛选视图（返回结构化筛选条件，不改表数据，明确区分「不匹配」与「解析失败/未知」）。</li>
 * </ol>
 *
 * <p>安全与完整性护栏（不可妥协）：
 * <ul>
 *   <li>全量分页扫描所有候选行（取消 40×20=800 行隐式截断），绝不静默吞掉单批 JSON 解析失败或调用异常；</li>
 *   <li>预览与应用均返回精确的 {@code totalCandidates / inspectedCount / failedCount / uninspectedCount / failedRowIds / plannedEditCount}；</li>
 *   <li>默认绝不覆盖显式锁定（{@code rv.locked=true}）、律师已手动修改（{@code edited}）或有效确认（{@code confirmed}）的格子，
 *       且在写入事务内重新校验最新锁定态与乐观并发版本 {@code ifVersions}；</li>
 *   <li>每次写入落盘 {@link TabularBatchSnapshot}，支持一键无损撤销。</li>
 * </ul>
 */
@Service
@Slf4j
public class TabularBatchEditService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final int PATCH_CHUNK = 400;
    static final int LLM_ROW_BATCH = 40;
    private static final int MAX_PREVIEW_CACHE = 500;
    private static final long PREVIEW_TTL_MS = 30 * 60_000L;

    private final TabularTableReaderService reader;
    private final PluginDocService pluginDocService;
    private final TabularBatchSnapshotRepository snapshotRepository;
    private final ChatModelFactory chatModelFactory;
    private final TokenUsageService tokenUsageService;

    /** 短期内存预览缓存：previewId -> 预览计划（按 pluginId/projectId/tableId/userId 绑定校验，有界容量防堆耗尽）。 */
    private final Map<String, CachedPreview> previewCache = new ConcurrentHashMap<>();
    /** 表级互斥锁，防止并发 apply / undo 交错。 */
    private final Map<String, Object> tableLocks = new ConcurrentHashMap<>();

    private Object tableLock(String pluginId, Long projectId, String tableId) {
        return tableLocks.computeIfAbsent(pluginId + ":" + projectId + ":" + tableId, k -> new Object());
    }

    public TabularBatchEditService(TabularTableReaderService reader,
                                   PluginDocService pluginDocService,
                                   TabularBatchSnapshotRepository snapshotRepository,
                                   ChatModelFactory chatModelFactory,
                                   TokenUsageService tokenUsageService) {
        this.reader = reader;
        this.pluginDocService = pluginDocService;
        this.snapshotRepository = snapshotRepository;
        this.chatModelFactory = chatModelFactory;
        this.tokenUsageService = tokenUsageService;
    }

    public record ProposedChange(
            long fileId,
            String fileName,
            String colId,
            String colTitle,
            String beforeValue,
            String afterValue,
            String beforeFlag,
            String afterFlag,
            String reason,
            boolean locked
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fileId", String.valueOf(fileId));
            m.put("fileName", fileName);
            m.put("colId", colId);
            m.put("colTitle", colTitle);
            m.put("beforeValue", beforeValue);
            m.put("afterValue", afterValue);
            m.put("beforeFlag", beforeFlag);
            m.put("afterFlag", afterFlag);
            m.put("reason", reason);
            m.put("locked", locked);
            return m;
        }
    }

    public record FilterSpec(
            String search,
            List<String> riskFlags,
            String chip,
            Map<String, List<String>> columnFilters,
            List<String> matchingFileIds,
            String summary,
            int totalCandidates,
            int inspectedCount,
            int failedCount,
            int uninspectedCount,
            List<String> failedRowIds,
            Integer nextOffset
    ) {
        public FilterSpec(String search, List<String> riskFlags, String chip,
                          Map<String, List<String>> columnFilters, List<String> matchingFileIds, String summary) {
            this(search, riskFlags, chip, columnFilters, matchingFileIds, summary,
                    matchingFileIds == null ? 0 : matchingFileIds.size(),
                    matchingFileIds == null ? 0 : matchingFileIds.size(),
                    0, 0, List.of(), null);
        }

        public FilterSpec(String search, List<String> riskFlags, String chip,
                          Map<String, List<String>> columnFilters, List<String> matchingFileIds, String summary,
                          int totalCandidates, int inspectedCount, int failedCount, int uninspectedCount,
                          List<String> failedRowIds) {
            this(search, riskFlags, chip, columnFilters, matchingFileIds, summary,
                    totalCandidates, inspectedCount, failedCount, uninspectedCount, failedRowIds, null);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("search", search == null ? "" : search);
            m.put("riskFlags", riskFlags == null ? List.of() : riskFlags);
            m.put("chip", chip == null ? "" : chip);
            m.put("columnFilters", columnFilters == null ? Map.of() : columnFilters);
            m.put("matchingFileIds", matchingFileIds == null ? List.of() : matchingFileIds);
            m.put("summary", summary == null ? "" : summary);
            m.put("totalCandidates", totalCandidates);
            m.put("inspectedCount", inspectedCount);
            m.put("failedCount", failedCount);
            m.put("uninspectedCount", uninspectedCount);
            m.put("failedRowIds", failedRowIds == null ? List.of() : failedRowIds);
            if (nextOffset != null) m.put("nextOffset", nextOffset);
            return m;
        }
    }

    public record PreviewResult(
            String previewId,
            String tableId,
            String operation,
            String summary,
            boolean overrideLocked,
            int affectedCells,
            int affectedRows,
            int skippedLockedCount,
            List<ProposedChange> changes,
            List<ProposedChange> skippedLockedSamples,
            FilterSpec filterSpec,
            int totalCandidates,
            int inspectedCount,
            int failedCount,
            int uninspectedCount,
            List<String> failedRowIds,
            int plannedEditCount,
            Integer nextOffset
    ) {
        public PreviewResult(String previewId, String tableId, String operation, String summary,
                             boolean overrideLocked, int affectedCells, int affectedRows, int skippedLockedCount,
                             List<ProposedChange> changes, List<ProposedChange> skippedLockedSamples,
                             FilterSpec filterSpec) {
            this(previewId, tableId, operation, summary, overrideLocked, affectedCells, affectedRows, skippedLockedCount,
                    changes, skippedLockedSamples, filterSpec,
                    0, 0, 0, 0, List.of(),
                    affectedCells + skippedLockedCount, null);
        }

        public PreviewResult(String previewId, String tableId, String operation, String summary,
                             boolean overrideLocked, int affectedCells, int affectedRows, int skippedLockedCount,
                             List<ProposedChange> changes, List<ProposedChange> skippedLockedSamples,
                             FilterSpec filterSpec, int totalCandidates, int inspectedCount, int failedCount,
                             int uninspectedCount, List<String> failedRowIds, int plannedEditCount) {
            this(previewId, tableId, operation, summary, overrideLocked, affectedCells, affectedRows, skippedLockedCount,
                    changes, skippedLockedSamples, filterSpec, totalCandidates, inspectedCount, failedCount,
                    uninspectedCount, failedRowIds, plannedEditCount, null);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("previewId", previewId);
            m.put("tableId", tableId);
            m.put("operation", operation);
            m.put("summary", summary);
            m.put("overrideLocked", overrideLocked);
            m.put("affectedCells", affectedCells);
            m.put("affectedRows", affectedRows);
            m.put("skippedLockedCount", skippedLockedCount);
            m.put("plannedEditCount", plannedEditCount);
            m.put("totalCandidates", totalCandidates);
            m.put("inspectedCount", inspectedCount);
            m.put("failedCount", failedCount);
            m.put("uninspectedCount", uninspectedCount);
            m.put("failedRowIds", failedRowIds == null ? List.of() : failedRowIds);
            if (nextOffset != null) m.put("nextOffset", nextOffset);
            m.put("changes", changes.stream().limit(80).map(ProposedChange::toMap).toList());
            m.put("totalChangesCount", changes.size());
            m.put("skippedLockedSamples", skippedLockedSamples.stream().limit(20).map(ProposedChange::toMap).toList());
            if (filterSpec != null) m.put("filter", filterSpec.toMap());
            return m;
        }
    }

    public record ApplyResult(
            String batchId,
            String tableId,
            String operation,
            int appliedCells,
            int appliedRows,
            int skippedLockedCount,
            boolean overrideLocked,
            String summary,
            int totalCandidates,
            int inspectedCount,
            int failedCount,
            int uninspectedCount,
            List<String> failedRowIds,
            int plannedEditCount
    ) {
        public ApplyResult(String batchId, String tableId, String operation, int appliedCells, int appliedRows,
                           int skippedLockedCount, boolean overrideLocked, String summary) {
            this(batchId, tableId, operation, appliedCells, appliedRows, skippedLockedCount, overrideLocked, summary,
                    0, 0, 0, 0, List.of(), appliedCells + skippedLockedCount);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("batchId", batchId);
            m.put("tableId", tableId);
            m.put("operation", operation);
            m.put("appliedCells", appliedCells);
            m.put("appliedRows", appliedRows);
            m.put("skippedLockedCount", skippedLockedCount);
            m.put("overrideLocked", overrideLocked);
            m.put("summary", summary);
            m.put("totalCandidates", totalCandidates);
            m.put("inspectedCount", inspectedCount);
            m.put("failedCount", failedCount);
            m.put("uninspectedCount", uninspectedCount);
            m.put("failedRowIds", failedRowIds == null ? List.of() : failedRowIds);
            m.put("plannedEditCount", plannedEditCount);
            return m;
        }
    }

    public record UndoResult(
            String batchId,
            String tableId,
            int restoredEntries,
            int removedEntries,
            int skippedModifiedEntries
    ) {
        public UndoResult(String batchId, String tableId, int restoredEntries, int removedEntries) {
            this(batchId, tableId, restoredEntries, removedEntries, 0);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("batchId", batchId);
            m.put("tableId", tableId);
            m.put("restoredEntries", restoredEntries);
            m.put("removedEntries", removedEntries);
            m.put("skippedModifiedEntries", skippedModifiedEntries);
            return m;
        }
    }

    private record ScanStats(
            int totalCandidates,
            int inspectedCount,
            int failedCount,
            int uninspectedCount,
            List<String> failedRowIds,
            Integer nextOffset
    ) {
        static ScanStats complete(int count) {
            return new ScanStats(count, count, 0, 0, List.of(), null);
        }
    }

    private record WriteScanOutcome(List<ProposedChange> changes, ScanStats stats) {}

    private record CachedPreview(
            String previewId,
            String pluginId,
            Long projectId,
            String tableId,
            Long userId,
            String operation,
            String instruction,
            String summary,
            List<ProposedChange> allCandidates,
            ScanStats stats,
            long expiresAtMs
    ) {}

    /**
     * 预览自然语言批量操作（或确定性规格），绝不写表。
     * 全量分页扫描所有候选行，返回影响行数/格数、跳过锁定格数、失败/未查明细以及预览 ID（供 {@link #apply} 使用）。
     */
    public PreviewResult previewNaturalLanguage(String pluginId, Long projectId, Long userId, String tableId,
                                                String instruction, String explicitOperation, String targetColId,
                                                boolean overrideLocked, String language) {
        return previewNaturalLanguage(pluginId, projectId, userId, tableId,
                instruction, explicitOperation, targetColId, overrideLocked, language, 0, 0);
    }

    /**
     * 支持显式分页续跑（{@code startOffset} / {@code maxRowsToInspect}，均为 0 表示全表完整扫描）的自然语言批量预览。
     */
    public PreviewResult previewNaturalLanguage(String pluginId, Long projectId, Long userId, String tableId,
                                                String instruction, String explicitOperation, String targetColId,
                                                boolean overrideLocked, String language,
                                                int startOffset, int maxRowsToInspect) {
        if (instruction == null || instruction.isBlank()) {
            throw PluginBridgeException.invalid(LangText.of("请输入批量操作指令", "Please enter a batch edit instruction"));
        }
        String trimmed = instruction.trim();
        if (trimmed.length() > 2000) {
            throw PluginBridgeException.invalid(LangText.of("指令不能超过 2000 字", "Instruction must not exceed 2000 characters"));
        }

        TabularTableSnapshot whole = reader.loadSnapshot(pluginId, projectId, tableId);
        TabularTableSnapshot snap = whole.withoutRows(reader.rowsKeptFromAi(whole));
        ChatLanguageModel model = resolveModel(userId);
        if (model == null) {
            throw new PluginBridgeException("ai_unavailable", LangText.of("AI 服务暂不可用，请先连接账户或检查模型配置",
                    "AI service is unavailable. Please sign in or check model settings."));
        }

        ParsedPlan plan = parseInstructionPlan(model, userId, projectId, snap, trimmed, explicitOperation, targetColId, language);

        if ("filter".equals(plan.operation())) {
            FilterSpec filterSpec = evaluateFilterPlan(model, userId, projectId, snap, trimmed, plan, startOffset, maxRowsToInspect);
            return new PreviewResult(
                    "", snap.tableId(), "filter", filterSpec.summary(), overrideLocked,
                    0, filterSpec.matchingFileIds().size(), 0, List.of(), List.of(), filterSpec,
                    filterSpec.totalCandidates(), filterSpec.inspectedCount(), filterSpec.failedCount(),
                    filterSpec.uninspectedCount(), filterSpec.failedRowIds(), 0, filterSpec.nextOffset());
        }

        WriteScanOutcome outcome = evaluateWritePlan(model, userId, projectId, snap, trimmed, plan, startOffset, maxRowsToInspect);
        return buildAndCachePreview(pluginId, projectId, userId, snap, plan.operation(), trimmed,
                plan.summary(), outcome.changes(), outcome.stats(), overrideLocked);
    }

    /**
     * 基于明确的结构化变更列表生成预览（供确定性调用、AI 工具或单元测试使用，无需额外模型往返）。
     */
    public PreviewResult previewExplicitChanges(String pluginId, Long projectId, Long userId, String tableId,
                                                String operation, String instruction,
                                                List<ExplicitCellChange> requested, boolean overrideLocked) {
        String op = normalizeOperation(operation);
        if (!"flag".equals(op) && !"reclassify".equals(op)) {
            throw PluginBridgeException.invalid(LangText.of("operation 必须是 flag 或 reclassify", "operation must be flag or reclassify"));
        }
        TabularTableSnapshot whole = reader.loadSnapshot(pluginId, projectId, tableId);
        TabularTableSnapshot snap = whole.withoutRows(reader.rowsKeptFromAi(whole));
        List<ProposedChange> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (ExplicitCellChange req : requested == null ? List.<ExplicitCellChange>of() : requested) {
            if (req == null || !snap.hasValidCell(req.fileId(), req.colId())) continue;
            String key = TabularTableSnapshot.cellKey(req.fileId(), req.colId());
            if (!seen.add(key)) continue;
            TabularTableSnapshot.RowEntry row = snap.findActiveRow(req.fileId());
            TabularTableSnapshot.ColumnDef col = snap.findColumn(req.colId());
            TabularTableSnapshot.EffectiveCell ec = snap.cell(req.fileId(), req.colId());
            if (ec == null) continue;

            String afterFlag = "flag".equals(op) ? TabularTableReaderService.normalizeFlag(req.flag()) : ec.flag();
            String afterVal = "reclassify".equals(op)
                    ? truncate(req.newValue() == null ? "" : req.newValue().trim(), 2000)
                    : ec.effectiveValue();
            if ("flag".equals(op) && afterFlag.equals(ec.flag()) && (req.reason() == null || req.reason().isBlank())) {
                continue;
            }
            if ("reclassify".equals(op) && (afterVal.isEmpty() || afterVal.equals(ec.effectiveValue()))) {
                continue;
            }
            candidates.add(new ProposedChange(
                    row.fileId(), row.fileName(), col.id(), col.title(),
                    ec.effectiveValue(), afterVal, ec.flag(), afterFlag,
                    truncate(req.reason() == null ? "" : req.reason(), 300),
                    ec.locked()
            ));
        }

        String summary = instruction != null && !instruction.isBlank() ? instruction.trim()
                : ("flag".equals(op) ? LangText.of("批量风险标色", "Batch risk flagging") : LangText.of("批量归类整理", "Batch reclassification"));
        return buildAndCachePreview(pluginId, projectId, userId, snap, op, summary, summary,
                candidates, ScanStats.complete(snap.activeRows().size()), overrideLocked);
    }

    public record ExplicitCellChange(long fileId, String colId, String flag, String newValue, String reason) {}

    /**
     * 应用预览的批量操作（按 previewId），在写入互斥锁内重新核对最新锁定态（含显式锁/确认锁/编辑锁）
     * 与乐观并发版本 {@code ifVersions}，防预览后锁定或并发编辑竞争，并写入撤销快照。
     */
    public ApplyResult apply(String pluginId, Long projectId, Long userId, String tableId,
                             String previewId, boolean overrideLocked) {
        if (userId == null) {
            throw PluginBridgeException.invalid(LangText.of("无法识别操作人，已拒绝执行批量修改",
                    "Missing user identity; batch apply denied."));
        }
        purgeExpiredPreviews();
        synchronized (tableLock(pluginId, projectId, tableId)) {
            CachedPreview cached = previewId == null ? null : previewCache.get(previewId);
            if (cached == null || !cached.pluginId().equals(pluginId) || !cached.projectId().equals(projectId)
                    || !cached.tableId().equals(tableId)
                    || cached.userId() == null || !cached.userId().equals(userId)) {
                throw PluginBridgeException.notFound(LangText.of("预览已过期或不存在，请重新预览后再应用",
                        "Preview expired or not found. Please run preview again before applying."));
            }
            // 原子认领预览，避免并发双击重复执行
            if (!previewCache.remove(previewId, cached)) {
                throw PluginBridgeException.notFound(LangText.of("该预览已被应用或已过期，请重新预览",
                        "Preview was already applied or expired. Please preview again."));
            }

            TabularTableSnapshot snap = reader.loadSnapshot(pluginId, projectId, tableId);
            // 重新核对当下每格的最新锁定状态（涵盖显式 rv.locked=true、confirmed、edited 以及预览后才加的锁！）
            List<ProposedChange> toApply = new ArrayList<>();
            int skippedLocked = 0;
            for (ProposedChange c : cached.allCandidates()) {
                if (!snap.hasValidCell(c.fileId(), c.colId())) continue;
                TabularTableSnapshot.EffectiveCell live = snap.cell(c.fileId(), c.colId());
                Map<String, Object> liveRawRv = snap.rawRvByKey().get(TabularTableSnapshot.cellKey(c.fileId(), c.colId()));
                boolean liveExplicitLocked = liveRawRv != null && Boolean.TRUE.equals(liveRawRv.get("locked"));
                boolean liveLocked = (live != null && live.locked()) || liveExplicitLocked;
                if (liveLocked && !overrideLocked) {
                    skippedLocked++;
                    continue;
                }
                toApply.add(c);
            }

            ScanStats st = cached.stats() != null ? cached.stats() : ScanStats.complete(0);
            int plannedEditCount = cached.allCandidates().size();

            if (toApply.isEmpty()) {
                return new ApplyResult("", tableId, cached.operation(), 0, 0, skippedLocked, overrideLocked,
                        cached.summary(), st.totalCandidates(), st.inspectedCount(), st.failedCount(),
                        st.uninspectedCount(), st.failedRowIds(), plannedEditCount);
            }

            String batchId = Ulid.next();
            String nowIso = Instant.now().toString();
            Map<String, Object> beforeMap = new LinkedHashMap<>();
            Map<String, Object> patchSet = new LinkedHashMap<>();
            List<String> patchRemove = new ArrayList<>();
            Map<String, Long> ifVersions = new LinkedHashMap<>();
            Set<Long> affectedRowIds = new LinkedHashSet<>();

            for (ProposedChange c : toApply) {
                String ck = TabularTableSnapshot.cellKey(c.fileId(), c.colId());
                String entryKey = "rv:" + ck;
                Map<String, Object> existing = snap.rawRvByKey().get(ck);
                beforeMap.put(entryKey, existing == null ? null : deepCopyMap(existing));
                // 乐观并发版本锁：原先不存在的 key 传 0L，防止并发期间被律师新建/编辑/加锁后覆盖
                ifVersions.put(entryKey, snap.entryVersions().getOrDefault(entryKey, 0L));

                TabularTableSnapshot.EffectiveCell live = snap.cell(c.fileId(), c.colId());
                TabularTableSnapshot.ColumnDef col = snap.findColumn(c.colId());

                Map<String, Object> next = existing == null ? new LinkedHashMap<>() : deepCopyMap(existing);
                if ("flag".equals(cached.operation())) {
                    next.remove("risk");
                    if ("none".equals(c.afterFlag())) {
                        next.remove("flag");
                        next.remove("flagReason");
                    } else {
                        next.put("flag", c.afterFlag());
                        if (!c.reason().isEmpty()) next.put("flagReason", c.reason());
                    }
                } else if ("reclassify".equals(cached.operation())) {
                    if (live != null && live.lawyerEdited() && overrideLocked) {
                        if (col != null && "yesno".equals(col.type())) {
                            String ys = inferYesNoShort(c.afterValue());
                            if (ys != null) {
                                next.put("short", ys);
                                next.remove("value");
                            } else {
                                next.remove("short");
                                next.put("value", c.afterValue());
                            }
                        } else {
                            next.put("value", c.afterValue());
                        }
                        if (!c.reason().isEmpty()) next.put("note", c.reason());
                    } else {
                        if (col != null && "yesno".equals(col.type())) {
                            String ys = inferYesNoShort(c.afterValue());
                            if (ys != null) next.put("batchShort", ys);
                            else next.remove("batchShort");
                        }
                        next.put("batchValue", c.afterValue());
                        if (!c.reason().isEmpty()) next.put("batchNote", c.reason());
                    }
                }

                Map<String, Object> batchMeta = new LinkedHashMap<>();
                batchMeta.put("batchId", batchId);
                batchMeta.put("op", cached.operation());
                batchMeta.put("at", nowIso);
                batchMeta.put("by", "ai");
                if (live != null) {
                    batchMeta.put("originalAiValue", truncate(live.aiOriginalValue(), 500));
                    batchMeta.put("previousValue", truncate(live.effectiveValue(), 500));
                    batchMeta.put("previousFlag", live.flag());
                }
                next.put("batch", batchMeta);

                boolean meaningful = next.containsKey("state") || next.containsKey("flag")
                        || Boolean.TRUE.equals(next.get("locked"))
                        || next.containsKey("batchValue") || next.containsKey("batchShort");
                if (!meaningful) {
                    if (existing != null) patchRemove.add(entryKey);
                } else {
                    patchSet.put(entryKey, next);
                }
                affectedRowIds.add(c.fileId());
            }

            Set<String> appliedKeys = new LinkedHashSet<>(patchSet.keySet());
            appliedKeys.addAll(patchRemove);
            int lockedSkipped = skippedLocked;
            // 改格子和记撤销快照在同一个事务里：任何一步失败都整批回滚，不会出现改了却撤不回来。
            try {
                pluginDocService.inDocTransaction(tableId, () -> {
                    applyPatchInChunks(pluginId, projectId, userId, tableId, patchSet, patchRemove, ifVersions);
                    if (!appliedKeys.isEmpty()) {
                        Map<String, Object> appliedBefore = new LinkedHashMap<>();
                        for (String k : appliedKeys) {
                            appliedBefore.put(k, beforeMap.get(k));
                        }
                        TabularBatchSnapshot snapshot = new TabularBatchSnapshot();
                        snapshot.setId(batchId);
                        snapshot.setPluginId(pluginId);
                        snapshot.setProjectId(projectId);
                        snapshot.setTableId(tableId);
                        snapshot.setUserId(userId);
                        snapshot.setOperation(cached.operation());
                        snapshot.setInstruction(truncate(cached.instruction(), 600));
                        snapshot.setAffectedCells(appliedKeys.size());
                        snapshot.setAffectedRows(affectedRowIds.size());
                        snapshot.setSkippedLocked(lockedSkipped);
                        snapshot.setOverrideLocked(overrideLocked);
                        snapshot.setBeforeJson(toJson(appliedBefore));
                        snapshot.setUndone(false);
                        snapshot.setCreatedAt(LocalDateTime.now());
                        snapshotRepository.save(snapshot);
                    }
                    return null;
                });
            } catch (PluginBridgeException e) {
                throw e;
            } catch (RuntimeException e) {
                // 什么都没写成，预览还能原样再应用一次
                previewCache.put(previewId, cached);
                log.warn("Tabular batch apply rolled back: project={} table={} {}", projectId, tableId, LogSafe.why(e), LogSafe.trace(e));
                throw new PluginBridgeException("invoke_failed", LangText.of(
                        "批量修改没有执行：保存撤销记录或写入单元格失败，已全部回滚，表格没有任何改动。请稍后重试。",
                        "The batch edit was not applied: saving the undo record or writing the cells failed, so everything was rolled back and the table is unchanged. Please try again."));
            }

            return new ApplyResult(batchId, tableId, cached.operation(),
                    appliedKeys.size(), affectedRowIds.size(), skippedLocked, overrideLocked, cached.summary(),
                    st.totalCandidates(), st.inspectedCount(), st.failedCount(), st.uninspectedCount(),
                    st.failedRowIds(), plannedEditCount);
        }
    }

    /**
     * 一键撤销本次批量操作：在表级锁与乐观版本校验下还原条目，绝不覆盖此后律师手动编辑、确认、显式加锁或新批次写入的单元格。
     */
    public UndoResult undo(String pluginId, Long projectId, Long userId, String tableId, String batchId) {
        synchronized (tableLock(pluginId, projectId, tableId)) {
            TabularBatchSnapshot snapshot = snapshotRepository
                    .findByIdAndPluginIdAndProjectIdAndTableId(batchId, pluginId, projectId, tableId)
                    .orElseThrow(() -> PluginBridgeException.notFound(LangText.of("找不到可撤销的批量操作记录", "Batch operation snapshot not found")));
            if (snapshot.isUndone()) {
                throw PluginBridgeException.invalid(LangText.of("本次批量操作已经撤销过了", "This batch operation has already been undone"));
            }

            TabularTableSnapshot liveSnap = reader.loadSnapshot(pluginId, projectId, tableId);
            Map<String, Object> beforeMap = parseMap(snapshot.getBeforeJson());
            Map<String, Object> restoreSet = new LinkedHashMap<>();
            List<String> removeKeys = new ArrayList<>();
            Map<String, Long> ifVersions = new LinkedHashMap<>();
            int skippedModified = 0;

            for (Map.Entry<String, Object> e : beforeMap.entrySet()) {
                String entryKey = e.getKey();
                String ck = entryKey.startsWith("rv:") ? entryKey.substring(3) : entryKey;
                Map<String, Object> liveRv = liveSnap.rawRvByKey().get(ck);
                if (!canSafelyUndoEntry(liveRv, e.getValue(), batchId)) {
                    skippedModified++;
                    continue;
                }
                ifVersions.put(entryKey, liveSnap.entryVersions().getOrDefault(entryKey, 0L));
                if (e.getValue() == null) removeKeys.add(entryKey);
                else restoreSet.put(entryKey, e.getValue());
            }

            // 还原和「已撤销」标记同样放在一个事务里：不会还原一半，也不会还原了却仍记成未撤销。
            try {
                pluginDocService.inDocTransaction(tableId, () -> {
                    applyPatchInChunks(pluginId, projectId, userId, tableId, restoreSet, removeKeys, ifVersions);
                    snapshot.setUndone(true);
                    snapshot.setUndoneAt(LocalDateTime.now());
                    snapshotRepository.save(snapshot);
                    return null;
                });
            } catch (PluginBridgeException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Tabular batch undo rolled back: project={} table={} batch={} {}", projectId, tableId, batchId, LogSafe.why(e), LogSafe.trace(e));
                throw new PluginBridgeException("invoke_failed", LangText.of(
                        "撤销没有执行：还原单元格或更新撤销记录失败，已全部回滚，表格保持撤销前的样子。请稍后重试。",
                        "Undo was not applied: restoring the cells or updating the undo record failed, so everything was rolled back and the table is as it was before this undo. Please try again."));
            }

            return new UndoResult(batchId, tableId, restoreSet.size(), removeKeys.size(), skippedModified);
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean canSafelyUndoEntry(Map<String, Object> liveRv, Object beforeVal, String batchId) {
        if (liveRv == null) {
            return true;
        }
        Object batchObj = liveRv.get("batch");
        String liveBatchId = null;
        if (batchObj instanceof Map<?, ?> bm) {
            Object bid = bm.get("batchId");
            liveBatchId = bid == null ? null : String.valueOf(bid);
        }
        if (!batchId.equals(liveBatchId)) {
            return false;
        }
        String beforeState = "";
        boolean beforeLocked = false;
        if (beforeVal instanceof Map<?, ?> bm) {
            if (bm.get("state") != null) beforeState = String.valueOf(bm.get("state"));
            beforeLocked = Boolean.TRUE.equals(bm.get("locked"));
        }
        String liveState = liveRv.get("state") == null ? "" : String.valueOf(liveRv.get("state"));
        if (!liveState.equals(beforeState) && ("edited".equals(liveState) || "confirmed".equals(liveState))) {
            return false;
        }
        // 批次执行后若律师对单元格显式加锁，同样不得由撤销回滚破坏
        if (Boolean.TRUE.equals(liveRv.get("locked")) && !beforeLocked) {
            return false;
        }
        return true;
    }

    private PreviewResult buildAndCachePreview(String pluginId, Long projectId, Long userId,
                                               TabularTableSnapshot snap, String operation, String instruction,
                                               String summary, List<ProposedChange> allCandidates,
                                               ScanStats stats, boolean overrideLocked) {
        purgeExpiredPreviews();
        evictOldestPreviewsIfFull();
        List<ProposedChange> activeChanges = new ArrayList<>();
        List<ProposedChange> skippedLocked = new ArrayList<>();
        Set<Long> affectedRows = new LinkedHashSet<>();

        for (ProposedChange c : allCandidates) {
            if (c.locked() && !overrideLocked) {
                skippedLocked.add(c);
            } else {
                activeChanges.add(c);
                affectedRows.add(c.fileId());
            }
        }

        ScanStats safeStats = stats != null ? stats : ScanStats.complete(0);
        String previewId = Ulid.next();
        previewCache.put(previewId, new CachedPreview(
                previewId, pluginId, projectId, snap.tableId(), userId,
                operation, instruction, summary, List.copyOf(allCandidates), safeStats,
                System.currentTimeMillis() + PREVIEW_TTL_MS));

        return new PreviewResult(
                previewId, snap.tableId(), operation, summary, overrideLocked,
                activeChanges.size(), affectedRows.size(), skippedLocked.size(),
                activeChanges, skippedLocked, null,
                safeStats.totalCandidates(), safeStats.inspectedCount(), safeStats.failedCount(),
                safeStats.uninspectedCount(), safeStats.failedRowIds(), allCandidates.size(),
                safeStats.nextOffset()
        );
    }

    private void applyPatchInChunks(String pluginId, Long projectId, Long userId, String tableId,
                                    Map<String, Object> set, List<String> remove,
                                    Map<String, Long> ifVersions) {
        if (!set.isEmpty()) {
            List<Map.Entry<String, Object>> list = new ArrayList<>(set.entrySet());
            for (int i = 0; i < list.size(); i += PATCH_CHUNK) {
                Map<String, Object> chunk = new LinkedHashMap<>();
                Map<String, Long> chunkVersions = new LinkedHashMap<>();
                for (int j = i; j < Math.min(list.size(), i + PATCH_CHUNK); j++) {
                    String k = list.get(j).getKey();
                    chunk.put(k, list.get(j).getValue());
                    if (ifVersions != null && ifVersions.containsKey(k)) {
                        chunkVersions.put(k, ifVersions.get(k));
                    }
                }
                Map<String, Object> res = pluginDocService.patch(pluginId, projectId, userId, tableId,
                        chunk, null, chunkVersions.isEmpty() ? null : chunkVersions);
                assertNoPatchConflicts(res);
            }
        }
        if (!remove.isEmpty()) {
            for (int i = 0; i < remove.size(); i += PATCH_CHUNK) {
                List<String> chunk = remove.subList(i, Math.min(remove.size(), i + PATCH_CHUNK));
                Map<String, Long> chunkVersions = new LinkedHashMap<>();
                if (ifVersions != null) {
                    for (String k : chunk) {
                        if (ifVersions.containsKey(k)) chunkVersions.put(k, ifVersions.get(k));
                    }
                }
                Map<String, Object> res = pluginDocService.patch(pluginId, projectId, userId, tableId,
                        null, chunk, chunkVersions.isEmpty() ? null : chunkVersions);
                assertNoPatchConflicts(res);
            }
        }
    }

    private static void assertNoPatchConflicts(Map<String, Object> res) {
        if (res != null && res.get("conflicts") instanceof List<?> conflicts && !conflicts.isEmpty()) {
            throw new PluginBridgeException("conflict", LangText.of(
                    "部分单元格刚被修改、确认或锁定，为避免覆盖最新编辑已中止本次写入，请重新预览后再应用",
                    "Some cells were modified or locked concurrently; aborted to avoid overwriting recent edits. Please preview again."));
        }
    }

    private void evictOldestPreviewsIfFull() {
        while (previewCache.size() >= MAX_PREVIEW_CACHE) {
            String oldestKey = null;
            long oldestExp = Long.MAX_VALUE;
            for (Map.Entry<String, CachedPreview> e : previewCache.entrySet()) {
                if (e.getValue().expiresAtMs() < oldestExp) {
                    oldestExp = e.getValue().expiresAtMs();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            previewCache.remove(oldestKey);
        }
    }

    // ------------------------------------------------------------------ LLM Planning & Evaluation

    private record ParsedPlan(
            String operation,
            List<String> targetColIds,
            String targetFlag,
            List<String> categories,
            String criteria,
            String summary
    ) {}

    private ParsedPlan parseInstructionPlan(ChatLanguageModel model, Long userId, Long projectId,
                                            TabularTableSnapshot snap, String instruction,
                                            String explicitOperation, String targetColId, String language) {
        StringBuilder colDesc = new StringBuilder();
        for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
            colDesc.append("- id=").append(c.id()).append(" | title=").append(c.title())
                    .append(" | type=").append(c.type()).append("\n");
        }
        String sys = """
                You convert a lawyer's natural-language command on a legal review table into a strict JSON execution plan.
                Output ONLY a single JSON object (no markdown fences, no commentary) with fields:
                {
                  "operation": "flag" | "reclassify" | "filter",
                  "targetColIds": ["<existing colId>", ...],
                  "targetFlag": "red" | "amber" | "green" | "none" | "",
                  "categories": ["<label1>", "<label2>", ...],
                  "criteria": "<concise condition describing which rows/cells match>",
                  "summary": "<one short sentence in the user's language summarizing this action>"
                }
                Rules:
                - "flag": user wants to color/flag/highlight risk (e.g. 标红/标黄/标绿/取消标色/flag red/amber/green).
                - "reclassify": user wants to normalize/standardize/reclassify values in a column into fixed categories.
                - "filter": user only wants to filter/view a subset of rows (e.g. 只看/筛选/filter/show only) without modifying data.
                - targetColIds MUST only use valid colIds from the column list. If the command applies to the whole row, pick the single most relevant column (or columns mentioned).
                """;
        String usr = "Columns:\n" + colDesc
                + (explicitOperation != null && !explicitOperation.isBlank() ? "\nHint operation: " + explicitOperation : "")
                + (targetColId != null && !targetColId.isBlank() ? "\nHint targetColId: " + targetColId : "")
                + "\nLanguage: " + (language == null ? "zh-CN" : language)
                + "\nInstruction: " + instruction;

        String raw = callModel(model, userId, projectId, sys, usr);
        JsonNode node = parseJsonObject(raw);
        if (node == null && (explicitOperation == null || explicitOperation.isBlank())) {
            throw new PluginBridgeException("ai_unavailable", LangText.of(
                    "模型未能解析该批量指令，请换一种更明确的表达重试（例如指明列名与标色/归类规则）",
                    "Could not parse the batch instruction from model output. Please rephrase with explicit column and rule."));
        }
        String op = normalizeOperation(explicitOperation != null && !explicitOperation.isBlank()
                ? explicitOperation : (node != null ? node.path("operation").asText("") : inferOperationHeuristic(instruction)));
        if (op.isEmpty()) op = inferOperationHeuristic(instruction);

        List<String> targetCols = new ArrayList<>();
        if (targetColId != null && !targetColId.isBlank() && snap.findColumn(targetColId) != null) {
            targetCols.add(targetColId);
        } else if (node != null && node.path("targetColIds").isArray()) {
            for (JsonNode cn : node.path("targetColIds")) {
                String cid = cn.asText("");
                if (snap.findColumn(cid) != null && !targetCols.contains(cid)) targetCols.add(cid);
            }
        }
        if (targetCols.isEmpty() && !snap.columns().isEmpty()) {
            targetCols.add(snap.columns().get(0).id());
        }

        String flag = node != null ? TabularTableReaderService.normalizeFlag(node.path("targetFlag").asText("")) : "none";
        if ("flag".equals(op) && "none".equals(flag) && !instruction.contains("清除") && !instruction.contains("取消") && !instruction.toLowerCase(Locale.ROOT).contains("clear")) {
            flag = inferFlagHeuristic(instruction);
        }

        List<String> categories = new ArrayList<>();
        if (node != null && node.path("categories").isArray()) {
            for (JsonNode cn : node.path("categories")) {
                String s = cn.asText("").trim();
                if (!s.isEmpty()) categories.add(s);
            }
        }
        String criteria = node != null ? node.path("criteria").asText(instruction) : instruction;
        String summary = node != null && !node.path("summary").asText("").isBlank()
                ? node.path("summary").asText("").trim() : truncate(instruction, 120);

        return new ParsedPlan(op, targetCols, flag, categories, criteria, summary);
    }

    private WriteScanOutcome evaluateWritePlan(ChatLanguageModel model, Long userId, Long projectId,
                                               TabularTableSnapshot snap, String instruction, ParsedPlan plan,
                                               int startOffset, int maxRowsToInspect) {
        List<TabularTableSnapshot.RowEntry> activeRows = snap.activeRows().stream()
                .filter(r -> !r.isUnreadableOrFailed())
                .toList();
        int totalCandidates = activeRows.size();
        int from = Math.max(0, Math.min(startOffset, totalCandidates));
        int end = (maxRowsToInspect > 0) ? Math.min(totalCandidates, from + maxRowsToInspect) : totalCandidates;

        List<ProposedChange> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> failedRowIds = new ArrayList<>();
        int inspectedCount = 0;
        int failedCount = 0;

        String sys = "flag".equals(plan.operation())
                ? """
                  You evaluate rows from a legal review table against a risk-flagging rule.
                  Return ONLY a JSON array of matching cell edits (empty array [] if none match):
                  [{"fileId": 123, "colId": "q1", "flag": "red"|"amber"|"green"|"none", "reason": "<short reason <= 60 chars>"}]
                  Only include cells that genuinely match the criteria. Use exact fileId and colId from the input.
                  """
                : """
                  You normalize/reclassify cells in a legal review table according to the lawyer's taxonomy.
                  Return ONLY a JSON array of cell updates:
                  [{"fileId": 123, "colId": "q1", "newValue": "<one of the requested categories>", "reason": "<short reason <= 60 chars>"}]
                  Only include cells whose value changes or maps cleanly. Use exact fileId and colId from the input.
                  """;

        int batchesRun = 0;
        int failedBatches = 0;
        for (int i = from; i < end; i += LLM_ROW_BATCH) {
            batchesRun++;
            List<TabularTableSnapshot.RowEntry> slice = activeRows.subList(i, Math.min(end, i + LLM_ROW_BATCH));
            StringBuilder prompt = new StringBuilder();
            prompt.append("Instruction: ").append(instruction).append("\n");
            prompt.append("Operation: ").append(plan.operation()).append("\n");
            prompt.append("Criteria: ").append(plan.criteria()).append("\n");
            if ("flag".equals(plan.operation())) {
                prompt.append("Default target flag: ").append(plan.targetFlag()).append("\n");
            } else if (!plan.categories().isEmpty()) {
                prompt.append("Allowed categories: ").append(String.join(" / ", plan.categories())).append("\n");
            }
            prompt.append("Target columns: ").append(String.join(", ", plan.targetColIds())).append("\n\nRows:\n");
            for (TabularTableSnapshot.RowEntry row : slice) {
                prompt.append("fileId=").append(row.fileId()).append(" | file=").append(row.fileName());
                if (!row.folder().isEmpty()) prompt.append(" | folder=").append(row.folder());
                prompt.append("\n");
                for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
                    TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                    if (ec == null) continue;
                    prompt.append("  ").append(col.id()).append("(").append(col.title()).append("): ")
                            .append(truncate(ec.effectiveValue(), 160));
                    if (!ec.reason().isEmpty()) prompt.append(" | ").append(truncate(ec.reason(), 120));
                    if (ec.hasRiskFlag()) prompt.append(" [flag=").append(ec.flag()).append("]");
                    prompt.append("\n");
                }
            }

            JsonNode arr;
            try {
                String raw = callModel(model, userId, projectId, sys, prompt.toString());
                arr = parseJsonArray(raw);
            } catch (RuntimeException e) {
                log.warn("Batch write evaluation failed on slice offset {}: {}", i, LogSafe.why(e));
                arr = null;
            }
            if (arr == null || !isValidWriteResultSchema(arr, snap, plan)) {
                failedBatches++;
                failedCount += slice.size();
                for (TabularTableSnapshot.RowEntry row : slice) {
                    failedRowIds.add(String.valueOf(row.fileId()));
                }
                continue;
            }
            inspectedCount += slice.size();
            for (JsonNode item : arr) {
                if (!item.isObject()) continue;
                long fid = item.path("fileId").asLong(-1L);
                if (fid <= 0 && item.path("fileId").isTextual()) {
                    try { fid = Long.parseLong(item.path("fileId").asText().trim()); } catch (Exception ignored) {}
                }
                String cid = item.path("colId").asText("").trim();
                if (cid.isEmpty() && !plan.targetColIds().isEmpty()) cid = plan.targetColIds().get(0);
                if (!snap.hasValidCell(fid, cid)) continue;
                String key = TabularTableSnapshot.cellKey(fid, cid);
                if (!seen.add(key)) continue;

                TabularTableSnapshot.RowEntry row = snap.findActiveRow(fid);
                TabularTableSnapshot.ColumnDef col = snap.findColumn(cid);
                TabularTableSnapshot.EffectiveCell ec = snap.cell(fid, cid);
                if (ec == null) continue;

                String reason = truncate(item.path("reason").asText(""), 240);
                if ("flag".equals(plan.operation())) {
                    String nextFlag = item.has("flag") && !item.path("flag").asText("").isBlank()
                            ? TabularTableReaderService.normalizeFlag(item.path("flag").asText(""))
                            : plan.targetFlag();
                    if (nextFlag.equals(ec.flag()) && reason.isEmpty()) continue;
                    out.add(new ProposedChange(fid, row.fileName(), cid, col.title(),
                            ec.effectiveValue(), ec.effectiveValue(), ec.flag(), nextFlag, reason, ec.locked()));
                } else {
                    String nextVal = truncate(item.path("newValue").asText("").trim(), 2000);
                    if (nextVal.isEmpty() || nextVal.equals(ec.effectiveValue())) continue;
                    out.add(new ProposedChange(fid, row.fileName(), cid, col.title(),
                            ec.effectiveValue(), nextVal, ec.flag(), ec.flag(), reason, ec.locked()));
                }
            }
        }
        if (batchesRun > 0 && failedBatches == batchesRun) {
            throw new PluginBridgeException("ai_unavailable", LangText.of(
                    "模型返回结果格式异常，未能生成批量预览，请重试",
                    "Model returned malformed batch results; please retry."));
        }
        int uninspectedCount = Math.max(0, totalCandidates - inspectedCount - failedCount);
        Integer nextOffset = end < totalCandidates ? end : null;
        return new WriteScanOutcome(out, new ScanStats(
                totalCandidates, inspectedCount, failedCount, uninspectedCount, List.copyOf(failedRowIds), nextOffset));
    }

    private static final Set<String> RECOGNIZED_FLAG_TOKENS = Set.of(
            "red", "high", "红", "红旗", "高风险",
            "amber", "yellow", "medium", "warn", "黄", "黄旗", "中风险",
            "green", "low", "ok", "绿", "绿旗", "低风险",
            "none", "clear", "无", "清除"
    );

    /**
     * 校验批量写回结果数组结构：空数组 [] 合法（表示本批无命中），但凡包含非法对象、不存在的 (fileId, colId)、
     * reclassify 缺失非空文本 newValue、或 flag 给出无法识别的非空旗标值（防止被静默归一为 none 误清风险旗标），
     * 均判定为本批格式异常并记入 failedCount / failedRowIds。
     */
    private static boolean isValidWriteResultSchema(JsonNode arr, TabularTableSnapshot snap, ParsedPlan plan) {
        if (arr == null || !arr.isArray()) return false;
        for (JsonNode item : arr) {
            if (!item.isObject()) return false;
            long fid = extractPositiveLong(item.get("fileId"));
            if (fid <= 0) return false;
            String cid = item.path("colId").asText("").trim();
            if (cid.isEmpty() && !plan.targetColIds().isEmpty()) cid = plan.targetColIds().get(0);
            if (cid.isEmpty() || !snap.hasValidCell(fid, cid)) return false;
            if ("reclassify".equals(plan.operation())) {
                if (!item.has("newValue") || !item.get("newValue").isTextual()
                        || item.get("newValue").asText("").trim().isEmpty()) {
                    return false;
                }
            } else if ("flag".equals(plan.operation())) {
                if (item.has("flag") && !item.get("flag").isNull()) {
                    String rawFlag = item.get("flag").asText("").trim().toLowerCase(Locale.ROOT);
                    if (!rawFlag.isEmpty() && !RECOGNIZED_FLAG_TOKENS.contains(rawFlag)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** 校验自然语言筛选结果对象结构：必须包含 matchingFileIds 数组且元素均为合法数字或数字字符串。 */
    private static boolean isValidFilterResultSchema(JsonNode obj) {
        if (obj == null || !obj.isObject()) return false;
        JsonNode ids = obj.get("matchingFileIds");
        if (ids == null || !ids.isArray()) return false;
        for (JsonNode n : ids) {
            if (extractPositiveLong(n) <= 0) return false;
        }
        return true;
    }

    private static long extractPositiveLong(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return -1L;
        if (n.isIntegralNumber()) return n.asLong(-1L);
        if (n.isTextual()) {
            try {
                return Long.parseLong(n.asText().trim());
            } catch (Exception ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private FilterSpec evaluateFilterPlan(ChatLanguageModel model, Long userId, Long projectId,
                                          TabularTableSnapshot snap, String instruction, ParsedPlan plan,
                                          int startOffset, int maxRowsToInspect) {
        List<TabularTableSnapshot.RowEntry> activeRows = snap.activeRows();
        int totalCandidates = activeRows.size();
        int from = Math.max(0, Math.min(startOffset, totalCandidates));
        int end = (maxRowsToInspect > 0) ? Math.min(totalCandidates, from + maxRowsToInspect) : totalCandidates;

        List<String> matchingIds = new ArrayList<>();
        List<String> failedRowIds = new ArrayList<>();
        List<String> riskFlags = new ArrayList<>();
        String chip = "";
        String search = "";
        int inspectedCount = 0;
        int failedCount = 0;

        String sys = """
                You evaluate which rows of a legal review table match a lawyer's natural-language filter query.
                Return ONLY a JSON object:
                {
                  "matchingFileIds": [123, 456],
                  "riskFlags": ["red"|"amber"|"green"],
                  "chip": "" | "c:todo" | "c:check" | "c:confirmed" | "c:edited" | "c:none" | "f:bad" | "f:partial",
                  "search": "<optional file/folder keyword or empty>",
                  "summary": "<one short sentence describing the filter>"
                }
                Only include fileIds from the input that strictly satisfy ALL conditions in the lawyer's query.
                """;

        int batchesRun = 0;
        int failedBatches = 0;
        boolean metaCaptured = false;
        for (int i = from; i < end; i += LLM_ROW_BATCH) {
            batchesRun++;
            List<TabularTableSnapshot.RowEntry> slice = activeRows.subList(i, Math.min(end, i + LLM_ROW_BATCH));
            StringBuilder prompt = new StringBuilder();
            prompt.append("Filter request: ").append(instruction).append("\nRows:\n");
            for (TabularTableSnapshot.RowEntry row : slice) {
                prompt.append("fileId=").append(row.fileId()).append(" | file=").append(row.fileName())
                        .append(" | folder=").append(row.folder()).append(" | status=").append(row.fileStatus()).append("\n");
                for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
                    TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                    if (ec == null) continue;
                    prompt.append("  ").append(col.id()).append("(").append(col.title()).append("): ")
                            .append(truncate(ec.effectiveValue(), 120))
                            .append(" [cat=").append(ec.reviewCategory())
                            .append(",flag=").append(ec.flag()).append("]\n");
                }
            }
            JsonNode obj;
            try {
                String raw = callModel(model, userId, projectId, sys, prompt.toString());
                obj = parseJsonObject(raw);
            } catch (RuntimeException e) {
                log.warn("Batch filter evaluation failed on slice offset {}: {}", i, LogSafe.why(e));
                obj = null;
            }
            if (obj == null || !isValidFilterResultSchema(obj)) {
                failedBatches++;
                failedCount += slice.size();
                for (TabularTableSnapshot.RowEntry row : slice) {
                    failedRowIds.add(String.valueOf(row.fileId()));
                }
                continue;
            }
            inspectedCount += slice.size();
            if (obj.path("matchingFileIds").isArray()) {
                for (JsonNode n : obj.path("matchingFileIds")) {
                    long fid = n.asLong(-1L);
                    if (fid <= 0 && n.isTextual()) {
                        try { fid = Long.parseLong(n.asText().trim()); } catch (Exception ignored) {}
                    }
                    if (fid > 0 && snap.findActiveRow(fid) != null) {
                        String idStr = String.valueOf(fid);
                        if (!matchingIds.contains(idStr)) matchingIds.add(idStr);
                    }
                }
            }
            if (!metaCaptured) {
                metaCaptured = true;
                if (obj.path("riskFlags").isArray()) {
                    for (JsonNode n : obj.path("riskFlags")) {
                        String nf = TabularTableReaderService.normalizeFlag(n.asText(""));
                        if (!"none".equals(nf) && !riskFlags.contains(nf)) riskFlags.add(nf);
                    }
                }
                chip = obj.path("chip").asText("").trim();
                search = obj.path("search").asText("").trim();
            }
        }
        if (batchesRun > 0 && failedBatches == batchesRun) {
            throw new PluginBridgeException("ai_unavailable", LangText.of(
                    "模型返回结果格式异常，未能生成筛选方案，请重试",
                    "Model returned malformed filter results; please retry."));
        }
        int uninspectedCount = Math.max(0, totalCandidates - inspectedCount - failedCount);
        Integer nextOffset = end < totalCandidates ? end : null;
        return new FilterSpec(search, riskFlags, chip, Map.of(), matchingIds, plan.summary(),
                totalCandidates, inspectedCount, failedCount, uninspectedCount, List.copyOf(failedRowIds), nextOffset);
    }

    // ------------------------------------------------------------------ Helpers

    private ChatLanguageModel resolveModel(Long userId) {
        if (chatModelFactory == null) return null;
        return PlatformAiUserScope.call(userId, () -> {
            ChatLanguageModel m = chatModelFactory.getAuxChatModel();
            return m != null ? m : chatModelFactory.getChatModel(null);
        });
    }

    private String callModel(ChatLanguageModel model, Long userId, Long projectId, String system, String user) {
        return PlatformAiUserScope.call(userId, () -> {
            Response<AiMessage> resp = model.generate(List.of(SystemMessage.from(system), UserMessage.from(user)));
            if (tokenUsageService != null && resp != null && resp.tokenUsage() != null) {
                try {
                    tokenUsageService.recordPlatformUsage(projectId, userId, "tabular-batch", resp.tokenUsage(), null);
                } catch (Exception e) {
                    log.debug("Failed to record tabular-batch token usage: {}", LogSafe.why(e));
                }
            }
            return resp != null && resp.content() != null && resp.content().text() != null
                    ? resp.content().text().trim() : "";
        });
    }

    private void purgeExpiredPreviews() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, CachedPreview>> it = previewCache.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAtMs() < now) it.remove();
        }
    }

    private static String normalizeOperation(String raw) {
        if (raw == null) return "";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "flag", "color", "risk_flag", "highlight", "标色", "标红", "标黄", "标绿" -> "flag";
            case "reclassify", "normalize", "classify", "归类", "重分类", "标准化" -> "reclassify";
            case "filter", "view", "筛选", "过滤" -> "filter";
            default -> "";
        };
    }

    private static String inferOperationHeuristic(String instruction) {
        String s = instruction.toLowerCase(Locale.ROOT);
        if (s.contains("只看") || s.contains("筛选") || s.contains("过滤") || s.contains("filter") || s.contains("show only")) {
            return "filter";
        }
        if (s.contains("归类") || s.contains("重分类") || s.contains("统一为") || s.contains("规范")
                || s.contains("reclassify") || s.contains("normalize") || s.contains("categorize")) {
            return "reclassify";
        }
        return "flag";
    }

    private static String inferFlagHeuristic(String instruction) {
        String s = instruction.toLowerCase(Locale.ROOT);
        if (s.contains("黄") || s.contains("amber") || s.contains("yellow") || s.contains("中风险")) return "amber";
        if (s.contains("绿") || s.contains("green") || s.contains("低风险")) return "green";
        return "red";
    }

    private static String inferYesNoShort(String val) {
        if (val == null) return null;
        String s = val.trim().toLowerCase(Locale.ROOT);
        if (s.equals("是") || s.equals("yes") || s.equals("true")) return "yes";
        if (s.equals("否") || s.equals("no") || s.equals("false")) return "no";
        if (s.equals("未约定") || s.equals("none") || s.equals("not stated")) return "none";
        return null;
    }

    private static JsonNode parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = stripCodeFences(raw);
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        try {
            JsonNode n = JSON.readTree(s.substring(a, b + 1));
            return n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonNode parseJsonArray(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = stripCodeFences(raw);
        int a = s.indexOf('[');
        int b = s.lastIndexOf(']');
        if (a < 0 || b <= a) return null;
        try {
            JsonNode n = JSON.readTree(s.substring(a, b + 1));
            return n.isArray() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripCodeFences(String s) {
        String t = s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) t = t.substring(nl + 1);
            if (t.endsWith("```")) t = t.substring(0, t.length() - 3);
        }
        return t.trim();
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> src) {
        try {
            return JSON.readValue(JSON.writeValueAsString(src), MAP_TYPE);
        } catch (Exception e) {
            return new LinkedHashMap<>(src);
        }
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String toJson(Object obj) {
        try {
            return JSON.writeValueAsString(obj);
        } catch (Exception e) {
            throw PluginBridgeException.invalid("Failed to serialize batch snapshot");
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("[\\r\\n]+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max);
    }
}
