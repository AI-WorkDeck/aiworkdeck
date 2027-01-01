// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.plugin.PluginBridgeException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 对整张审阅表提问（Ask Over the Table，dev-board#2557, #2572）。
 *
 * <p>核心契约：
 * <ol>
 *   <li>律师已修改/有效确认的单元格始终作为最高权威，过期或失效确认绝不冒充当前已确认结论；</li>
 *   <li>永远诚实带出可读 / 部分读取 / 未读 / 失败文件计数，以及实际扫描行数、未覆盖行数、失败批次数与截断格数；</li>
 *   <li>大表（500–2,500 行）先在 Java 侧做确定性全表分布统计，再全量分块扫描并通过多层分级归并（hierarchical reduce）汇总，
 *       绝不在 40,000 字符处静默 {@code break} 丢弃尾部行；</li>
 *   <li>所有格级引用 {@code [[cell:tableId:fileId:colId|Label]]} 在服务端逐一校验真实存在，
 *       过滤/剥离任何模型编造的行或列 ID。</li>
 * </ol>
 */
@Service
@Slf4j
public class TabularAskService {

    /** 单次上下文可容纳的紧凑表文本字符上限；超出则走全量分块 + 分级归并。 */
    static final int SINGLE_PASS_MAX_CHARS = 36_000;
    /** 分块归约时每块字符上限。 */
    static final int CHUNK_MAX_CHARS = 28_000;
    /** 单轮归并输入字符上限；超出则自动多层分级归并，绝不静默丢弃后续块。 */
    static final int REDUCE_MAX_CHARS = 40_000;
    /** 最大分级归并层级，防极端输入无限循环。 */
    static final int MAX_REDUCE_LEVELS = 4;
    /** 默认支持全量扫描 2,500 行大表（安全上限 200 块；若仍超出必须如实披露精确未覆盖行数）。 */
    static final int MAX_CHUNKS = 200;

    static final int CELL_VALUE_MAX_CHARS = 360;
    static final int CELL_REASON_MAX_CHARS = 220;
    static final int CELL_QUOTE_MAX_CHARS = 180;

    /** 格级引用语法：[[cell:tableId:fileId:colId|显示名]] */
    public static final Pattern CELL_CITATION_PATTERN = Pattern.compile(
            "\\[\\[cell:([A-Za-z0-9._-]{1,64}):(\\d{1,20}):([A-Za-z0-9._-]{1,64})(?:\\|([^\\]\\r\\n]{1,240}))?\\]\\]");

    private final TabularTableReaderService reader;
    private final ChatModelFactory chatModelFactory;
    private final TokenUsageService tokenUsageService;

    private final int singlePassMaxChars;
    private final int chunkMaxChars;
    private final int reduceMaxChars;
    private final int maxChunks;

    @Autowired
    public TabularAskService(TabularTableReaderService reader,
                             ChatModelFactory chatModelFactory,
                             TokenUsageService tokenUsageService) {
        this(reader, chatModelFactory, tokenUsageService,
                SINGLE_PASS_MAX_CHARS, CHUNK_MAX_CHARS, REDUCE_MAX_CHARS, MAX_CHUNKS);
    }

    /** 供单元测试精确覆盖分块阈值、分层归并阈值与批处理上限的包内构造器。 */
    TabularAskService(TabularTableReaderService reader,
                      ChatModelFactory chatModelFactory,
                      TokenUsageService tokenUsageService,
                      int singlePassMaxChars,
                      int chunkMaxChars,
                      int reduceMaxChars,
                      int maxChunks) {
        this.reader = reader;
        this.chatModelFactory = chatModelFactory;
        this.tokenUsageService = tokenUsageService;
        this.singlePassMaxChars = Math.max(200, singlePassMaxChars);
        this.chunkMaxChars = Math.max(200, chunkMaxChars);
        this.reduceMaxChars = Math.max(400, reduceMaxChars);
        this.maxChunks = Math.max(1, maxChunks);
    }

    public record ValidatedCitation(
            String tableId,
            long fileId,
            String colId,
            String fileName,
            String colTitle,
            String effectiveValue,
            String flag,
            String reviewCategory
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tableId", tableId);
            m.put("fileId", String.valueOf(fileId));
            m.put("colId", colId);
            m.put("fileName", fileName);
            m.put("colTitle", colTitle);
            m.put("effectiveValue", effectiveValue);
            m.put("flag", flag);
            m.put("reviewCategory", reviewCategory);
            return m;
        }
    }

    public record AskResult(
            String tableId,
            String tableName,
            String answer,
            List<ValidatedCitation> citations,
            int strippedInvalidCitations,
            TabularTableSnapshot.CoverageAudit coverage,
            int chunksUsed,
            int totalRows,
            int scannedRows,
            int truncatedRows,
            int failedChunks,
            int truncatedCells,
            int reduceRounds
    ) {
        public AskResult(String tableId, String tableName, String answer, List<ValidatedCitation> citations,
                         int strippedInvalidCitations, TabularTableSnapshot.CoverageAudit coverage, int chunksUsed) {
            this(tableId, tableName, answer, citations, strippedInvalidCitations, coverage, chunksUsed,
                    coverage == null ? 0 : coverage.totalActiveFiles(),
                    coverage == null ? 0 : coverage.totalActiveFiles(),
                    0, 0, 0, 0);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tableId", tableId);
            m.put("tableName", tableName);
            m.put("answer", answer);
            m.put("citations", citations.stream().map(ValidatedCitation::toMap).toList());
            m.put("strippedInvalidCitations", strippedInvalidCitations);
            m.put("coverage", coverage.toMap());
            m.put("chunksUsed", chunksUsed);
            m.put("totalRows", totalRows);
            m.put("scannedRows", scannedRows);
            m.put("truncatedRows", truncatedRows);
            m.put("failedChunks", failedChunks);
            m.put("truncatedCells", truncatedCells);
            m.put("reduceRounds", reduceRounds);
            return m;
        }
    }

    /** 结构化查询过滤条件（供 AI 工具与服务端聚合共用）。 */
    public record QueryFilter(
            String columnIdOrTitle,
            String valueContains,
            String flag,
            String reviewCategory,
            String folderContains,
            String fileNameContains,
            boolean includeUnreadable,
            int limit,
            int offset
    ) {}

    /**
     * 对整张表进行自然语言问答（支持单次直答或大表全量分块 + 多层分级归并），并对回答中的格级引用做服务端校验。
     */
    public AskResult ask(String pluginId, Long projectId, Long userId, String tableId,
                         String question, List<Long> scopedFileIds, String language) {
        if (question == null || question.isBlank()) {
            throw PluginBridgeException.invalid(LangText.of("请输入要向审阅表提出的问题", "Please enter a question to ask over the table"));
        }
        String trimmedQ = question.trim();
        if (trimmedQ.length() > 4000) {
            throw PluginBridgeException.invalid(LangText.of("问题长度不能超过 4000 字", "Question must not exceed 4000 characters"));
        }

        TabularTableSnapshot whole = reader.loadSnapshot(pluginId, projectId, tableId);
        TabularTableSnapshot snap = whole.withoutRows(reader.rowsKeptFromAi(whole));
        List<TabularTableSnapshot.RowEntry> rows = filterScopedRows(snap.activeRows(), scopedFileIds);
        boolean english = isEnglish(language);
        int keptRows = filterScopedRows(whole.activeRows(), scopedFileIds).size() - rows.size();
        String keptNote = keptRows == 0 ? "" : english
                ? "\n\n> " + keptRows + (com.checkba.service.AiBlockedFeature.on() ? " row(s) come from files set as not for the AI" : " row(s) come from files that cannot be read") + " and were left out of this answer."
                : "\n\n> 有 " + keptRows + (com.checkba.service.AiBlockedFeature.on() ? " 行来自已设为不给 AI 看的文件" : " 行来自无法读取的文件") + "，这次回答没有用到。";
        if (scopedFileIds != null && !scopedFileIds.isEmpty() && rows.isEmpty()) {
            String emptyMsg = english
                    ? "No matching rows were found in the selected scope for this table."
                    : "当前筛选范围内未找到匹配的活跃文件行，请调整筛选范围后再提问。";
            return new AskResult(snap.tableId(), snap.tableName(), emptyMsg + keptNote, List.of(), 0, snap.coverage(), 0,
                    0, 0, 0, 0, 0, 0);
        }

        ChatLanguageModel model = resolveModel(userId);
        if (model == null) {
            throw new PluginBridgeException("ai_unavailable", LangText.of("AI 服务暂不可用，请先连接账户或检查模型配置",
                    "AI service is unavailable. Please sign in or check model settings."));
        }

        String header = buildTableSummaryHeader(snap, rows, english);
        AtomicInteger truncatedCellsCounter = new AtomicInteger(0);
        List<String> rowBlocks = rows.stream()
                .map(r -> serializeRowCompact(snap, r, truncatedCellsCounter))
                .toList();
        int totalRows = rows.size();
        int totalChars = rowBlocks.stream().mapToInt(String::length).sum();

        String rawAnswer;
        int chunksActuallyProcessed = 0;
        int scannedRows = 0;
        int failedChunks = 0;
        int reduceRounds = 0;

        boolean reduceOverflowed = false;
        if (totalChars <= singlePassMaxChars) {
            chunksActuallyProcessed = 1;
            scannedRows = totalRows;
            String prompt = header + "\n\n" + String.join("\n", rowBlocks) + "\n\n"
                    + (english ? "User question: " : "用户问题：") + trimmedQ;
            rawAnswer = callModel(model, userId, projectId, buildAskSystemPrompt(snap.tableId(), english), prompt);
        } else {
            List<List<String>> chunks = partitionByChars(rowBlocks, chunkMaxChars, maxChunks);
            List<String> chunkNotes = new ArrayList<>();
            String mapSystem = buildChunkMapSystemPrompt(snap.tableId(), english);

            for (int i = 0; i < chunks.size(); i++) {
                List<String> chunk = chunks.get(i);
                String chunkPrompt = header
                        + "\n[Batch " + (i + 1) + "/" + chunks.size() + "]\n"
                        + String.join("\n", chunk)
                        + "\n\nQuestion: " + trimmedQ;
                try {
                    String note = callModel(model, userId, projectId, mapSystem, chunkPrompt);
                    if (note == null || note.isBlank()) {
                        failedChunks++;
                        log.warn("Tabular ask chunk {}/{} returned empty response for table {}", i + 1, chunks.size(), tableId);
                        continue;
                    }
                    chunksActuallyProcessed++;
                    scannedRows += chunk.size();
                    if (!note.trim().equalsIgnoreCase("NONE")) {
                        chunkNotes.add("[Batch " + (i + 1) + "/" + chunks.size() + "]\n" + note.trim());
                    }
                } catch (RuntimeException e) {
                    failedChunks++;
                    log.warn("Tabular ask chunk {}/{} failed for table {}: {}", i + 1, chunks.size(), tableId, LogSafe.why(e));
                }
            }

            if (chunksActuallyProcessed == 0 && failedChunks > 0) {
                throw new PluginBridgeException("ai_unavailable", LangText.of(
                        "整表问答全部分批调用均失败，请稍后重试",
                        "All batches failed during table ask; please retry shortly."));
            }

            ReduceOutcome reduced = hierarchicalReduce(model, userId, projectId, snap.tableId(),
                    header, trimmedQ, chunkNotes, english);
            reduceRounds = reduced.rounds();
            failedChunks += reduced.failedReduceCalls();
            reduceOverflowed = reduced.overflowed();
            String reducePrompt = header + "\n\n"
                    + (reduced.notes().isEmpty()
                        ? (english ? "No matching rows were found across any inspected batch." : "已扫描的各分批中均未发现符合条件的记录。")
                        : String.join("\n\n", reduced.notes()))
                    + "\n\n" + (english ? "User question: " : "用户问题：") + trimmedQ;
            rawAnswer = callModel(model, userId, projectId, buildAskSystemPrompt(snap.tableId(), english), reducePrompt);
        }

        int truncatedRows = Math.max(0, totalRows - scannedRows);
        int truncatedCells = truncatedCellsCounter.get();

        ValidationOutput validated = validateAndCanonicalizeCitations(rawAnswer, snap);
        String finalAnswer = appendCoverageDisclosureIfNeeded(validated.text(), snap.coverage(), english);
        if (truncatedRows > 0 || failedChunks > 0 || reduceOverflowed) {
            String truncNote = english
                    ? String.format(Locale.ROOT,
                            "\n\n> Partial coverage warning: Inspected %d / %d rows; %d rows were NOT inspected (%d failed batch/reduce call(s)%s). Results above may be incomplete; narrow filters or query remaining rows for complete coverage.",
                            scannedRows, totalRows, truncatedRows, failedChunks,
                            reduceOverflowed ? ", intermediate summary exceeded reduce ceiling" : "")
                    : String.format(Locale.ROOT,
                            "\n\n> 部分覆盖提示：本次整表问答实际已覆盖 %d / %d 行，未覆盖 %d 行（失败批次/归并调用 %d 次%s）。上述结论可能不完整，建议按目录或筛选条件分批复核。",
                            scannedRows, totalRows, truncatedRows, failedChunks,
                            reduceOverflowed ? "，中间归并超出上限" : "");
            finalAnswer = finalAnswer + truncNote;
        }
        if (truncatedCells > 0) {
            String cellTruncNote = english
                    ? String.format(Locale.ROOT,
                            "\n\n> Cell truncation note: %d cell(s) had long answers, reasons, or quotes clipped to fit context limits. Inspect those cells directly via citations for complete text.",
                            truncatedCells)
                    : String.format(Locale.ROOT,
                            "\n\n> 长文本截断提示：本表有 %d 个单元格的答案、理由或引文较长，问答上下文中已做摘要截断；如需核验完整长文细节，请点击对应引用查看原文。",
                            truncatedCells);
            finalAnswer = finalAnswer + cellTruncNote;
        }
        return new AskResult(snap.tableId(), snap.tableName(), finalAnswer + keptNote,
                validated.citations(), validated.strippedInvalidCount(), snap.coverage(),
                chunksActuallyProcessed, totalRows, scannedRows, truncatedRows, failedChunks,
                truncatedCells, reduceRounds);
    }

    private record ReduceOutcome(List<String> notes, int rounds, int failedReduceCalls, boolean overflowed) {}

    /**
     * 多层分级归并：当 map 阶段产出的所有分批笔记总长度超过 {@link #reduceMaxChars} 时，
     * 绝不直接 {@code break} 丢弃后续批次，也不静默截断单条超长笔记；超长笔记按字符边界无损切分为多段，
     * 逐层分组归并直到全部命中信息都装入最终汇总窗口。若达到最大层级仍超长，则显式上报 {@code overflowed=true}。
     */
    private ReduceOutcome hierarchicalReduce(ChatLanguageModel model, Long userId, Long projectId,
                                             String tableId, String header, String question,
                                             List<String> notes, boolean english) {
        if (notes.isEmpty()) return new ReduceOutcome(notes, 0, 0, false);
        int targetGroupLimit = Math.max(300, reduceMaxChars - 100);
        List<String> current = splitAllOversizedNotes(notes, targetGroupLimit);
        int rounds = 0;
        int failedCalls = 0;
        String reduceSystem = buildIntermediateReduceSystemPrompt(tableId, english);

        while (totalLength(current) > reduceMaxChars && rounds < MAX_REDUCE_LEVELS) {
            rounds++;
            List<List<String>> groups = groupNotesForReduce(current, targetGroupLimit);
            List<String> next = new ArrayList<>(groups.size());
            boolean maybeProcessed = false;
            for (int g = 0; g < groups.size(); g++) {
                List<String> grp = groups.get(g);
                if (grp.size() == 1 && grp.get(0).length() <= targetGroupLimit / 2) {
                    next.add(grp.get(0));
                    continue;
                }
                String groupPrompt = header
                        + "\n[Reduce Level " + rounds + " · Group " + (g + 1) + "/" + groups.size() + "]\n"
                        + String.join("\n\n", grp)
                        + "\n\nQuestion: " + question;
                try {
                    String merged = callModel(model, userId, projectId, reduceSystem, groupPrompt);
                    if (merged == null || merged.isBlank()) {
                        failedCalls++;
                        next.addAll(grp);
                    } else if (!merged.trim().equalsIgnoreCase("NONE")) {
                        next.addAll(splitOversizedNote("[Merged L" + rounds + "-" + (g + 1) + "]\n" + merged.trim(), targetGroupLimit));
                    }
                } catch (RuntimeException e) {
                    failedCalls++;
                    maybeProcessed |= com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(e);
                    log.warn("Tabular ask reduce L{} group {}/{} failed for table {}: {}",
                            rounds, g + 1, groups.size(), tableId, LogSafe.why(e));
                    next.addAll(grp);
                }
            }
            current = next;
            // The next level would send the same notes again after a 502, which may have been answered and charged (dev-board#3198)
            if (current.isEmpty() || maybeProcessed) break;
        }
        boolean overflowed = totalLength(current) > reduceMaxChars;
        return new ReduceOutcome(current, rounds, failedCalls, overflowed);
    }

    private static int totalLength(List<String> items) {
        int sum = 0;
        for (String s : items) sum += (s == null ? 0 : s.length()) + 2;
        return sum;
    }

    private static List<String> splitAllOversizedNotes(List<String> notes, int maxPartChars) {
        List<String> out = new ArrayList<>(notes.size());
        for (String n : notes) {
            if (n != null && !n.isBlank()) {
                out.addAll(splitOversizedNote(n, maxPartChars));
            }
        }
        return out;
    }

    static List<String> splitOversizedNote(String note, int maxPartChars) {
        if (note == null || note.isEmpty()) return List.of();
        int cap = Math.max(120, maxPartChars);
        if (note.length() <= cap) return List.of(note);
        List<String> parts = new ArrayList<>();
        int step = Math.max(80, cap - 24);
        int totalParts = (note.length() + step - 1) / step;
        for (int idx = 0, start = 0; start < note.length(); idx++, start += step) {
            int end = Math.min(note.length(), start + step);
            parts.add("[Part " + (idx + 1) + "/" + totalParts + "]\n" + note.substring(start, end));
        }
        return parts;
    }

    private static List<List<String>> groupNotesForReduce(List<String> notes, int targetGroupLimit) {
        List<List<String>> groups = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        int len = 0;
        for (String note : notes) {
            for (String part : splitOversizedNote(note, targetGroupLimit)) {
                if (!cur.isEmpty() && len + part.length() + 2 > targetGroupLimit) {
                    groups.add(cur);
                    cur = new ArrayList<>();
                    len = 0;
                }
                cur.add(part);
                len += part.length() + 2;
            }
        }
        if (!cur.isEmpty()) groups.add(cur);
        return groups;
    }

    /**
     * 结构化查询与聚合（纯 Java 确定性过滤，供 AI Assistant 工具 {@code tabular_query_table} 使用，
     * 避免大表把全量单元格塞进上下文）。
     */
    public Map<String, Object> queryStructured(String pluginId, Long projectId, String tableIdOrName, QueryFilter filter) {
        var doc = reader.resolveTable(pluginId, projectId, tableIdOrName);
        TabularTableSnapshot whole = reader.loadSnapshot(pluginId, projectId, doc.getId());
        TabularTableSnapshot snap = whole.withoutRows(reader.rowsKeptFromAi(whole));

        TabularTableSnapshot.ColumnDef targetCol = resolveColumn(snap, filter == null ? null : filter.columnIdOrTitle());
        String valNeedle = filter == null || filter.valueContains() == null ? "" : filter.valueContains().trim().toLowerCase(Locale.ROOT);
        String flagFilter = filter == null || filter.flag() == null || filter.flag().isBlank()
                ? "" : TabularTableReaderService.normalizeFlag(filter.flag());
        String catFilter = filter == null || filter.reviewCategory() == null ? "" : filter.reviewCategory().trim().toLowerCase(Locale.ROOT);
        String folderNeedle = filter == null || filter.folderContains() == null ? "" : filter.folderContains().trim().toLowerCase(Locale.ROOT);
        String fileNeedle = filter == null || filter.fileNameContains() == null ? "" : filter.fileNameContains().trim().toLowerCase(Locale.ROOT);
        boolean includeUnreadable = filter == null || filter.includeUnreadable();
        int limit = filter == null || filter.limit() <= 0 ? 50 : Math.min(200, filter.limit());
        int offset = filter == null || filter.offset() < 0 ? 0 : filter.offset();

        List<TabularTableSnapshot.RowEntry> matchedRows = new ArrayList<>();
        Map<String, Integer> valueHistogram = new LinkedHashMap<>();

        for (TabularTableSnapshot.RowEntry row : snap.activeRows()) {
            if (!includeUnreadable && row.isUnreadableOrFailed()) continue;
            if (!folderNeedle.isEmpty() && !row.folder().toLowerCase(Locale.ROOT).contains(folderNeedle)) continue;
            if (!fileNeedle.isEmpty() && !row.fileName().toLowerCase(Locale.ROOT).contains(fileNeedle)
                    && !row.filePath().toLowerCase(Locale.ROOT).contains(fileNeedle)) continue;

            if (targetCol != null) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), targetCol.id());
                if (!matchesCellFilter(ec, valNeedle, flagFilter, catFilter)) continue;
                String bucket = ec == null || ec.effectiveValue().isBlank()
                        ? LangText.of("(空/未读)", "(Empty/Unread)")
                        : ec.effectiveValue();
                valueHistogram.merge(bucket, 1, Integer::sum);
            } else if (!valNeedle.isEmpty() || !flagFilter.isEmpty() || !catFilter.isEmpty()) {
                boolean anyHit = false;
                for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
                    if (matchesCellFilter(snap.cell(row.fileId(), c.id()), valNeedle, flagFilter, catFilter)) {
                        anyHit = true;
                        break;
                    }
                }
                if (!anyHit) continue;
            }
            matchedRows.add(row);
        }

        int totalMatched = matchedRows.size();
        int end = Math.min(totalMatched, offset + limit);
        List<Map<String, Object>> pageRows = new ArrayList<>();
        for (int i = offset; i < end; i++) {
            TabularTableSnapshot.RowEntry row = matchedRows.get(i);
            Map<String, Object> rMap = new LinkedHashMap<>();
            rMap.put("fileId", String.valueOf(row.fileId()));
            rMap.put("fileName", row.fileName());
            rMap.put("folder", row.folder());
            rMap.put("fileStatus", row.fileStatus());
            if (!row.failureClass().isEmpty()) rMap.put("failureClass", row.failureClass());

            List<Map<String, Object>> cellMaps = new ArrayList<>();
            List<TabularTableSnapshot.ColumnDef> colsToShow = targetCol != null ? List.of(targetCol) : snap.columns();
            for (TabularTableSnapshot.ColumnDef col : colsToShow) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                if (ec == null) continue;
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("colId", col.id());
                cm.put("colTitle", col.title());
                cm.put("value", ec.effectiveValue());
                cm.put("reviewCategory", ec.reviewCategory());
                cm.put("locked", ec.locked());
                if (ec.stale()) cm.put("stale", true);
                if (ec.hasRiskFlag()) cm.put("flag", ec.flag());
                if (!ec.flagReason().isEmpty()) cm.put("flagReason", ec.flagReason());
                if (!ec.reason().isEmpty()) cm.put("reason", truncate(ec.reason(), 200));
                if (!ec.quotes().isEmpty()) {
                    TabularTableSnapshot.QuoteRef q0 = ec.quotes().get(0);
                    cm.put("quote", truncate(q0.text(), 180));
                    if (q0.fileName() != null && !q0.fileName().isBlank()) {
                        cm.put("quoteSourceFile", q0.fileName());
                    }
                    if (q0.fileId() != null) {
                        cm.put("quoteSourceFileId", String.valueOf(q0.fileId()));
                    }
                }
                cm.put("citation", snap.citationToken(row.fileId(), col.id()));
                cellMaps.add(cm);
            }
            rMap.put("cells", cellMaps);
            pageRows.add(rMap);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tableId", snap.tableId());
        result.put("tableName", snap.tableName());
        result.put("coverage", snap.coverage().toMap());
        result.put("columns", snap.columns().stream().map(c -> Map.of("id", c.id(), "title", c.title(), "type", c.type())).toList());
        result.put("matchedRowCount", totalMatched);
        result.put("returnedRowCount", pageRows.size());
        result.put("offset", offset);
        if (!valueHistogram.isEmpty()) result.put("valueDistribution", valueHistogram);
        result.put("rows", pageRows);
        if (!snap.coverage().unreadableAndPendingFiles().isEmpty()) {
            result.put("unreadableOrPendingFiles", snap.coverage().unreadableAndPendingFiles().stream()
                    .limit(30)
                    .map(u -> Map.of(
                            "fileId", String.valueOf(u.fileId()),
                            "fileName", u.fileName(),
                            "status", u.status(),
                            "failureClass", u.failureClass()))
                    .toList());
        }
        return result;
    }

    private static boolean matchesCellFilter(TabularTableSnapshot.EffectiveCell ec,
                                             String valNeedle, String flagFilter, String catFilter) {
        if (ec == null) return false;
        if (!flagFilter.isEmpty() && !"none".equals(flagFilter) && !flagFilter.equals(ec.flag())) return false;
        if (!catFilter.isEmpty() && !catFilter.equals(ec.reviewCategory())) return false;
        if (!valNeedle.isEmpty()) {
            String hay = (ec.effectiveValue() + " " + ec.reason() + " " + ec.flagReason()).toLowerCase(Locale.ROOT);
            if (!hay.contains(valNeedle)) return false;
        }
        return true;
    }

    public record ValidationOutput(String text, List<ValidatedCitation> citations, int strippedInvalidCount) {}

    /**
     * 校验回答里的所有 {@code [[cell:tableId:fileId:colId|Label]]} 引用：
     * - 属于本表且 (fileId, colId) 真实存在的引用：规范化显示文案为「文件名 · 列名」并收入列表；
     * - 任何跨表、编造的 fileId 或 colId：剥离可点击引用标记，绝不返回无效引用。
     */
    public static ValidationOutput validateAndCanonicalizeCitations(String text, TabularTableSnapshot snap) {
        if (text == null || text.isEmpty()) {
            return new ValidationOutput("", List.of(), 0);
        }
        Matcher m = CELL_CITATION_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        Map<String, ValidatedCitation> unique = new LinkedHashMap<>();
        int stripped = 0;

        while (m.find()) {
            String tId = m.group(1);
            String fIdStr = m.group(2);
            String cId = m.group(3);
            String rawLabel = m.group(4);
            Long fId = parseLongSafe(fIdStr);
            if (snap.tableId().equals(tId) && fId != null && snap.hasValidCell(fId, cId)) {
                TabularTableSnapshot.RowEntry row = snap.findActiveRow(fId);
                TabularTableSnapshot.ColumnDef col = snap.findColumn(cId);
                TabularTableSnapshot.EffectiveCell ec = snap.cell(fId, cId);
                String canonicalToken = snap.citationToken(fId, cId);
                m.appendReplacement(sb, Matcher.quoteReplacement(canonicalToken));
                String key = fId + ":" + cId;
                unique.putIfAbsent(key, new ValidatedCitation(
                        snap.tableId(), fId, cId, row.fileName(), col.title(),
                        ec != null ? ec.effectiveValue() : "",
                        ec != null ? ec.flag() : "none",
                        ec != null ? ec.reviewCategory() : "pending"
                ));
            } else {
                stripped++;
                String fallback = (rawLabel != null && !rawLabel.isBlank()) ? rawLabel.trim() : "";
                m.appendReplacement(sb, Matcher.quoteReplacement(fallback));
            }
        }
        m.appendTail(sb);
        String sanitized = sanitizeLeakedInternalTokens(sb.toString());
        return new ValidationOutput(sanitized, List.copyOf(unique.values()), stripped);
    }

    private static final Pattern LEAKED_FILE_ID_PAREN = Pattern.compile("[（(]\\s*fileId\\s*=\\s*\\d+\\s*[）)]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEAKED_COL_ID_PAREN = Pattern.compile("[（(]\\s*q\\d{1,3}\\s*[）)]");

    /**
     * 清理模型偶发泄漏到正文的内部工程字段（如 (fileId=527)、(q7)、LAWYER_EDITED、NEEDS_CHECK），
     * 仅作用于 [[cell:...]] 格级引用之外的正文片段，绝不破坏合法引用标记（dev-board#2569）。
     */
    static String sanitizeLeakedInternalTokens(String text) {
        if (text == null || text.isEmpty()) return "";
        boolean hasCjk = text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
        Matcher m = CELL_CITATION_PATTERN.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        int last = 0;
        while (m.find()) {
            if (m.start() > last) {
                out.append(sanitizeProseChunk(text.substring(last, m.start()), hasCjk));
            }
            out.append(m.group(0));
            last = m.end();
        }
        if (last < text.length()) {
            out.append(sanitizeProseChunk(text.substring(last), hasCjk));
        }
        return out.toString();
    }

    private static String sanitizeProseChunk(String chunk, boolean hasCjk) {
        String s = LEAKED_FILE_ID_PAREN.matcher(chunk).replaceAll("");
        s = LEAKED_COL_ID_PAREN.matcher(s).replaceAll("");
        String editedLbl = hasCjk ? "律师已修改" : "lawyer edited";
        String checkLbl = hasCjk ? "需核对" : "needs review";
        s = s.replace("（LAWYER_EDITED）", hasCjk ? "（" + editedLbl + "）" : "(" + editedLbl + ")")
             .replace("(LAWYER_EDITED)", hasCjk ? "（" + editedLbl + "）" : "(" + editedLbl + ")")
             .replace("LAWYER_EDITED", editedLbl)
             .replace("（NEEDS_CHECK）", hasCjk ? "（" + checkLbl + "）" : "(" + checkLbl + ")")
             .replace("(NEEDS_CHECK)", hasCjk ? "（" + checkLbl + "）" : "(" + checkLbl + ")")
             .replace("NEEDS_CHECK", checkLbl)
             .replace("（RED FLAG）", "")
             .replace("(RED FLAG)", "")
             .replace("（RED_FLAG）", "")
             .replace("(RED_FLAG)", "");
        return s;
    }

    static String appendCoverageDisclosureIfNeeded(String answer, TabularTableSnapshot.CoverageAudit cov, boolean english) {
        if (cov == null) return answer;
        int gap = cov.unreadableFilesCount() + cov.failedFiles() + cov.missingFiles() + cov.queuedFiles() + cov.partialFiles();
        if (gap <= 0) return answer;
        String lower = answer == null ? "" : answer.toLowerCase(Locale.ROOT);
        boolean mentionsGap = lower.contains("未读") || lower.contains("不可读") || lower.contains("读不了")
                || lower.contains("部分读取") || lower.contains("待读取")
                || lower.contains("unreadable") || lower.contains("unread") || lower.contains("partially read") || lower.contains("not yet read");
        if (mentionsGap) return answer;

        String note;
        if (english) {
            note = String.format(Locale.ROOT,
                    "\n\n> Coverage note: %d of %d active files were fully read (%d partial, %d unreadable/failed/missing, %d not yet read). Totals above reflect only readable files.",
                    cov.readableFiles(), cov.totalActiveFiles(), cov.partialFiles(),
                    cov.unreadableFilesCount() + cov.failedFiles() + cov.missingFiles(), cov.queuedFiles());
        } else {
            note = String.format(Locale.ROOT,
                    "\n\n> 覆盖范围提示：本表共 %d 份活跃文件，已完整读取 %d 份（部分读取 %d 份，不可读/失败/缺失 %d 份，尚未读取 %d 份）。上述统计仅覆盖已读文件，未读文件请单独核查。",
                    cov.totalActiveFiles(), cov.readableFiles(), cov.partialFiles(),
                    cov.unreadableFilesCount() + cov.failedFiles() + cov.missingFiles(), cov.queuedFiles());
        }
        return (answer == null ? "" : answer.trim()) + note;
    }

    static List<List<String>> partitionByChars(List<String> items, int maxChars, int maxChunks) {
        List<List<String>> chunks = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int len = 0;
        for (String item : items) {
            if (!current.isEmpty() && len + item.length() > maxChars) {
                chunks.add(current);
                if (chunks.size() >= maxChunks) return chunks;
                current = new ArrayList<>();
                len = 0;
            }
            current.add(item);
            len += item.length() + 1;
        }
        if (!current.isEmpty() && chunks.size() < maxChunks) chunks.add(current);
        return chunks;
    }

    private static List<TabularTableSnapshot.RowEntry> filterScopedRows(List<TabularTableSnapshot.RowEntry> active,
                                                                        List<Long> scopedFileIds) {
        if (scopedFileIds == null || scopedFileIds.isEmpty()) return active;
        Set<Long> set = new LinkedHashSet<>(scopedFileIds);
        List<TabularTableSnapshot.RowEntry> out = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry r : active) {
            if (set.contains(r.fileId())) out.add(r);
        }
        return out;
    }

    private static TabularTableSnapshot.ColumnDef resolveColumn(TabularTableSnapshot snap, String idOrTitle) {
        if (idOrTitle == null || idOrTitle.isBlank()) return null;
        String needle = idOrTitle.trim();
        for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
            if (c.id().equalsIgnoreCase(needle) || c.title().equalsIgnoreCase(needle)) return c;
        }
        String lower = needle.toLowerCase(Locale.ROOT);
        for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
            if (c.title().toLowerCase(Locale.ROOT).contains(lower)) return c;
        }
        return null;
    }

    private static String buildTableSummaryHeader(TabularTableSnapshot snap,
                                                  List<TabularTableSnapshot.RowEntry> rows,
                                                  boolean english) {
        TabularTableSnapshot.CoverageAudit cov = snap.coverage();
        StringBuilder sb = new StringBuilder();
        sb.append("Table: ").append(snap.tableName()).append(" (tableId=").append(snap.tableId()).append(")\n");
        sb.append(String.format(Locale.ROOT,
                "Coverage: activeFiles=%d (inScope=%d), readable=%d, partial=%d, unreadable=%d, failed=%d, queued=%d, missing=%d; "
                        + "confirmedCells=%d, editedCells=%d, needsCheck=%d, redFlags=%d, amberFlags=%d, greenFlags=%d\n",
                cov.totalActiveFiles(), rows.size(), cov.readableFiles(), cov.partialFiles(),
                cov.unreadableFilesCount(), cov.failedFiles(), cov.queuedFiles(), cov.missingFiles(),
                cov.confirmedCells(), cov.editedCells(), cov.needsCheckCells(),
                cov.redFlagCells(), cov.amberFlagCells(), cov.greenFlagCells()));
        sb.append("Columns (with exact deterministic counts over all in-scope rows):\n");
        for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
            int red = 0, amber = 0, stale = 0;
            Map<String, Integer> dist = new LinkedHashMap<>();
            for (TabularTableSnapshot.RowEntry r : rows) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(r.fileId(), c.id());
                if (ec == null) continue;
                if ("red".equals(ec.flag())) red++;
                else if ("amber".equals(ec.flag())) amber++;
                if (ec.stale()) stale++;
                String v = ec.effectiveValue();
                if (!v.isBlank() && v.length() <= 40 && dist.size() < 8) {
                    dist.merge(v, 1, Integer::sum);
                }
            }
            sb.append("  - ").append(c.id()).append(": ").append(c.title())
                    .append(" (type=").append(c.type());
            if (c.playbookFileName() != null && !c.playbookFileName().isBlank()) {
                sb.append(", playbook=").append(c.playbookFileName());
                if (c.playbookStamp() != null && !c.playbookStamp().isBlank()) {
                    sb.append("@").append(c.playbookStamp());
                }
            }
            if (red > 0) sb.append(", red=").append(red);
            if (amber > 0) sb.append(", amber=").append(amber);
            if (stale > 0) sb.append(", stale=").append(stale);
            sb.append(")");
            if (!dist.isEmpty() && dist.size() <= 6) {
                sb.append(" dist=").append(dist);
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    static String serializeRowCompact(TabularTableSnapshot snap, TabularTableSnapshot.RowEntry row,
                                      AtomicInteger truncatedCellsCounter) {
        StringBuilder sb = new StringBuilder();
        sb.append("ROW[fileId=").append(row.fileId())
                .append(" | file=").append(row.fileName());
        if (!row.folder().isEmpty()) sb.append(" | folder=").append(row.folder());
        sb.append(" | status=").append(row.fileStatus());
        if (!row.failureClass().isEmpty()) sb.append("(").append(row.failureClass()).append(")");
        sb.append("]");
        if (row.isUnreadableOrFailed()) return sb.toString();
        for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
            if (ec == null) continue;
            boolean cellTruncated = false;
            String valClean = normalizeInline(ec.effectiveValue());
            if (valClean.length() > CELL_VALUE_MAX_CHARS) {
                cellTruncated = true;
                valClean = valClean.substring(0, CELL_VALUE_MAX_CHARS) + "…";
            }
            sb.append("\n  ").append(col.id()).append("=").append(valClean);
            List<String> meta = new ArrayList<>();
            if (ec.lawyerEdited()) meta.add("LAWYER_EDITED");
            else if (ec.lawyerConfirmed()) meta.add("CONFIRMED");
            else if (ec.batchEdited()) meta.add("AI_RECLASSIFIED");
            if (ec.stale()) meta.add("STALE_NEEDS_RERUN");
            if (ec.reconfirm()) meta.add("CONFIRMATION_INVALIDATED");
            if (ec.needsCheck()) meta.add("NEEDS_CHECK");
            if (ec.hasRiskFlag()) meta.add("FLAG:" + ec.flag().toUpperCase(Locale.ROOT));
            if (!meta.isEmpty()) sb.append(" {").append(String.join(",", meta)).append("}");
            if (!ec.reason().isEmpty()) {
                String rClean = normalizeInline(ec.reason());
                if (rClean.length() > CELL_REASON_MAX_CHARS) {
                    cellTruncated = true;
                    rClean = rClean.substring(0, CELL_REASON_MAX_CHARS) + "…";
                }
                sb.append(" // ").append(rClean);
            }
            if (!ec.quotes().isEmpty()) {
                TabularTableSnapshot.QuoteRef q = ec.quotes().get(0);
                String qClean = normalizeInline(q.text());
                if (qClean.length() > CELL_QUOTE_MAX_CHARS) {
                    cellTruncated = true;
                    qClean = qClean.substring(0, CELL_QUOTE_MAX_CHARS) + "…";
                }
                sb.append(" «");
                if (q.fileName() != null && !q.fileName().isBlank()) {
                    sb.append("[src=").append(q.fileName());
                    if (q.sourceVersion() != null && !q.sourceVersion().isBlank()) {
                        sb.append("@").append(q.sourceVersion());
                    }
                    sb.append("] ");
                }
                sb.append(qClean).append("»");
            }
            if (cellTruncated && truncatedCellsCounter != null) {
                truncatedCellsCounter.incrementAndGet();
            }
        }
        return sb.toString();
    }

    private static String buildAskSystemPrompt(String tableId, boolean english) {
        if (english) {
            return """
                    You are a legal due diligence analyst answering a lawyer's question strictly from the structured review table provided.
                    Rules (MANDATORY):
                    1. Respect LAWYER_EDITED and CONFIRMED cells as highest authority. NEVER treat STALE_NEEDS_RERUN or CONFIRMATION_INVALIDATED cells as current confirmed truth—disclose that they are stale.
                    2. NEVER fabricate rows, files, clauses, or cell IDs that are not present in the provided table data.
                    3. Whenever referencing a specific contract finding or cell, ALWAYS include an inline clickable citation in this exact format:
                       [[cell:%s:<fileId>:<colId>|<FileName> · <ColumnTitle>]]
                       Use ONLY exact fileId and colId values from the table. When a quote indicates a file-group member [src=...], mention that source file clearly.
                    4. State coverage honestly in your opening line (e.g., total files, readable count, and any unreadable/partial/pending files so none are silently omitted).
                    5. Be concise, well-structured (bullet points or compact Markdown table), and lawyer-ready. NEVER expose raw internal IDs or status enums in visible prose (no "fileId=123", no "(q7)", no "LAWYER_EDITED" / "NEEDS_CHECK" / "RED_FLAG"); keep IDs strictly inside [[cell:...]] citation tags.
                    """.formatted(tableId);
        }
        return """
                你是一名法律尽职调查分析助手，必须严格依据提供的「表格审阅」结构化数据回答律师问题。
                硬性规则：
                1. 标有 LAWYER_EDITED（律师修改）或 CONFIRMED（有效确认）的单元格具有最高权威；标有 STALE_NEEDS_RERUN 或 CONFIRMATION_INVALIDATED 的格子已过期或确认失效，严禁将其表述为当前已确认结论，必须如实提示待重跑/待重新确认。
                2. 严禁编造表中不存在的文件、行号、条款或单元格 ID。
                3. 每当提及具体合同的某项审查结论或条款时，必须在句中附带标准可点击格级引用，格式严格为：
                   [[cell:%s:<fileId>:<colId>|<文件名> · <列名>]]
                   其中的 fileId 与 colId 必须与数据中的精确一致；若引文带有文件组成员来源 [src=...]，请明确指出该出处文件（如主合同或补充协议）。
                4. 回答开头必须如实交代覆盖范围（活跃文件总数、已完整读取数，以及任何不可读/部分读取/尚未读取的文件数，绝不静默漏掉未读文件）。
                5. 结构清晰、说人话、直接给律师可用结论（要点或简洁表格），严禁在正文或表格单元格中输出任何内部编号或英文枚举（不得出现 fileId=xxx、(q7)、LAWYER_EDITED、NEEDS_CHECK、RED_FLAG 等字样，请改用「律师已修改」「需核对」「高风险红旗」等自然法律中文；ID 仅放在 [[cell:...]] 引用标记内）。
                """.formatted(tableId);
    }

    private static String buildChunkMapSystemPrompt(String tableId, boolean english) {
        return english
                ? "Extract ONLY rows in this batch that are relevant to the user's question. For each relevant item, preserve exact [[cell:"
                + tableId + ":<fileId>:<colId>|<FileName> · <ColumnTitle>]] citations, values, stale/flags, member source [src=...], and brief reasons. Reply NONE if nothing in this batch matches."
                : "仅从本批数据中提取与用户问题相关的行与结论。每条必须保留精确的 [[cell:"
                + tableId + ":<fileId>:<colId>|<文件名> · <列名>]] 引用、结论值、过期/风险旗标、组成员出处 [src=...] 及简要理由。如本批无相关项，直接回复 NONE。";
    }

    private static String buildIntermediateReduceSystemPrompt(String tableId, boolean english) {
        return english
                ? "Merge and deduplicate these partial batch findings for the user's question into a compact intermediate summary. You MUST preserve EVERY distinct matching contract and its exact [[cell:"
                + tableId + ":<fileId>:<colId>|<FileName> · <ColumnTitle>]] citation, risk flag, stale status, and member source file. Reply NONE only if there are zero matches."
                : "将以下多批提取笔记合并去重为紧凑的中间汇总。必须保留每一份命中的合同及其精确的 [[cell:"
                + tableId + ":<fileId>:<colId>|<文件名> · <列名>]] 引用、风险旗标、过期状态与组成员出处，严禁丢弃任何尾部或罕见命中项。";
    }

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
                    tokenUsageService.recordPlatformUsage(projectId, userId, "tabular-ask", resp.tokenUsage(), null);
                } catch (Exception e) {
                    log.debug("Failed to record tabular-ask token usage: {}", LogSafe.why(e));
                }
            }
            return resp != null && resp.content() != null && resp.content().text() != null
                    ? resp.content().text().trim() : "";
        });
    }

    private static boolean isEnglish(String language) {
        return language != null && language.toLowerCase(Locale.ROOT).startsWith("en");
    }

    private static Long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeInline(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\r\\n]+", " ").trim();
    }

    private static String truncate(String s, int max) {
        String clean = normalizeInline(s);
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
