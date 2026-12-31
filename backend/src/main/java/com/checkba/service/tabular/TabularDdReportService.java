// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一键生成 Word 法律尽调报告（Red-Flag DD Report，dev-board#2557, #2572）。
 *
 * <p>核心契约：
 * <ul>
 *   <li>严格区分「审阅状态」与「风险评级」：无风险旗标（{@code none}）一律标注「未评级」，
 *       未读/不可读/失败文件主状态为「未审阅 / 不可读」，绝不标成「常规」；</li>
 *   <li>若单元格正文出现红旗/重大风险措辞但结构化旗标仍为 {@code none}，自动标示「待复核」并纳入重点汇总；</li>
 *   <li>执行摘要按风险优先级（红旗 > 黄旗 > 文本风险待复核 > 律师修改）全表全量聚合，取消前 30 格截断，
 *       顶部明确披露人工复核比例（{@code 已人工复核 X / Y 格}）与核查范围限制；</li>
 *   <li>文件组引文准确带出成员文件名（主合同 vs 补充协议），读者正文绝不夹带软件 OCR 设置或计费说明。</li>
 * </ul>
 */
@Service
@Slf4j
public class TabularDdReportService {

    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");
    private static final DateTimeFormatter DATE_ZH = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    private static final DateTimeFormatter DATE_EN = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final int MAX_DIRECT_RED_DIGEST_ITEMS = 100;
    private static final int MAX_DIRECT_SUMMARY_FACTS = 120;

    /** 检测未打结构化旗标、但正文明确存在高风险/交割红旗措辞的单元格。 */
    private static final Pattern HIGH_RISK_LANGUAGE = Pattern.compile(
            "(?:交割红旗|重大风险|高风险|实质性障碍|交割障碍|一票否决|单方解除权|违约解除|重大违约|重大不利影响"
                    + "|red[\\s-]?flag|deal[\\s-]?breaker|high[\\s-]?risk|material\\s+adverse|closing\\s+impediment|unilateral\\s+termination)",
            Pattern.CASE_INSENSITIVE);

    /** 仅过滤软件内部 OCR 设置与计费操作指引短语，绝不误删合法的商业/法律正文词汇（如 billing dispute / 账户余额 / 计费争议）。 */
    private static final Pattern INTERNAL_APP_HINT = Pattern.compile(
            "(?:打开\\s*OCR\\s*设置|在设置中开启(?:\\s*OCR|扫描件识别)?|开启扫描件识别|扫描件识别设置|不含扫描件识别（另行计费）|扫描件识别（另行计费）|OCR\\s*另行计费|扫描件另行计费"
                    + "|enable\\s+ocr\\s+in\\s+settings|open\\s+ocr\\s+settings|ocr\\s+settings\\s+in\\s+(?:the\\s+)?app|scan\\s+recognition\\s*\\(billed\\s+separately\\)|ocr\\s+(?:is\\s+)?billed\\s+separately)",
            Pattern.CASE_INSENSITIVE);

    private final TabularTableReaderService reader;
    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final ChatModelFactory chatModelFactory;
    private final TokenUsageService tokenUsageService;
    private EditorBridgeService editorBridgeService;

    /** dev-board#3049: the implicit label of files the AI makes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.aigc.AigcFileLabels aigcLabels;

    public void setAigcLabelsForTest(com.checkba.service.aigc.AigcFileLabels labels) { this.aigcLabels = labels; }

    public TabularDdReportService(TabularTableReaderService reader,
                                  ProjectFileService projectFileService,
                                  ProjectFileRepository projectFileRepository,
                                  ChatModelFactory chatModelFactory,
                                  TokenUsageService tokenUsageService) {
        this.reader = reader;
        this.projectFileService = projectFileService;
        this.projectFileRepository = projectFileRepository;
        this.chatModelFactory = chatModelFactory;
        this.tokenUsageService = tokenUsageService;
    }

    @Autowired(required = false)
    public void setEditorBridgeService(EditorBridgeService editorBridgeService) {
        this.editorBridgeService = editorBridgeService;
    }

    public record ReportOptions(
            /** all | red_flags | filtered */
            String scope,
            /** zh-CN | en-US */
            String language,
            List<Long> filteredFileIds,
            String folderPath,
            String fileName,
            boolean includeAiSummary,
            /** 可选委托背景参数（P1-7）：客户立场、交易背景、重要性标准、审查截止日。 */
            String clientPosture,
            String transactionContext,
            String materiality,
            String cutoffDate
    ) {
        public ReportOptions(String scope, String language, List<Long> filteredFileIds,
                             String folderPath, String fileName, boolean includeAiSummary) {
            this(scope, language, filteredFileIds, folderPath, fileName, includeAiSummary, "", "", "", "");
        }
    }

    public record GeneratedReport(
            Long fileId,
            String fileName,
            String filePath,
            String folderPath,
            String scope,
            String language,
            int includedFiles,
            int redFlagCount,
            int amberFlagCount,
            int unreadableCount
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fileId", fileId == null ? null : String.valueOf(fileId));
            m.put("fileName", fileName);
            m.put("filePath", filePath);
            m.put("folderPath", folderPath);
            m.put("scope", scope);
            m.put("language", language);
            m.put("includedFiles", includedFiles);
            m.put("redFlagCount", redFlagCount);
            m.put("amberFlagCount", amberFlagCount);
            m.put("unreadableCount", unreadableCount);
            return m;
        }
    }

    /** 生成并保存 Word 尽调报告至项目目录。 */
    public GeneratedReport generateAndSave(String pluginId, Long projectId, Long userId, String tableId,
                                           ReportOptions options) {
        TabularTableSnapshot snap = reader.loadSnapshot(pluginId, projectId, tableId);
        ReportOptions opts = normalizeOptions(options);
        boolean english = isEnglish(opts.language());

        List<TabularTableSnapshot.RowEntry> scopedRows = selectRows(snap, opts);
        // The report itself is the lawyer's and stays complete; only the paragraph a model writes leaves these rows out
        java.util.Set<Long> kept = reader.rowsKeptFromAi(snap);
        String aiNarrative = opts.includeAiSummary()
                ? synthesizeExecutiveNarrative(userId, projectId, snap.withoutRows(kept),
                        scopedRows.stream().filter(r -> !kept.contains(r.fileId())).toList(), opts, english)
                : "";

        TabularDdReportDocxBuilder.ReportDocument docModel = composeReportDocument(snap, scopedRows, opts, aiNarrative, english);
        byte[] docxBytes;
        try {
            docxBytes = TabularDdReportDocxBuilder.build(docModel);
        } catch (Exception e) {
            throw PluginBridgeException.invalid(LangText.of("生成 Word 报告失败：" + e.getMessage(),
                    "Failed to build Word report: " + e.getMessage()));
        }

        // Only the summary is written by the AI now; the cells can be older and from another channel (dev-board#3049)
        if (aigcLabels != null && aiNarrative != null && !aiNarrative.isBlank()) docxBytes = aigcLabels.stamp(docxBytes, "docx", "review-table-report", userId, null);

        String folderName = resolveSafeFolderName(opts.folderPath(), english);
        Long folderId = ensureFolder(projectId, folderName, userId);
        String fileName = resolveSafeFileName(opts.fileName(), snap.tableName(), opts.scope(), english);

        ProjectFile created = projectFileService.createFileWithContent(
                projectId, folderId, fileName, "docx", userId,
                ProjectFileService.ConflictPolicy.RENAME, docxBytes, null);
        if (scopedRows.stream().anyMatch(r -> kept.contains(r.fileId()))) {
            created.setAiBlocked(true);
            com.checkba.service.ProjectFileAccessService.storeAiBlock(created, projectFileRepository);
        }

        if (editorBridgeService != null) {
            try {
                editorBridgeService.sendRefreshFilesAction();
            } catch (Exception ignored) {
                // 非活跃编辑器连接时忽略
            }
        }

        int redCount = countFlagInScope(snap, scopedRows, "red");
        int amberCount = countFlagInScope(snap, scopedRows, "amber");
        int unreadCount = snap.coverage().unreadableAndPendingFiles().size();
        String logicalPath = folderName.isEmpty() ? created.getName() : folderName + "/" + created.getName();

        return new GeneratedReport(
                created.getId(), created.getName(), logicalPath, folderName,
                opts.scope(), opts.language(), scopedRows.size(),
                redCount, amberCount, unreadCount
        );
    }

    /** 仅生成 DOCX 字节数组（便于单元测试与格式门禁检验，不写库）。 */
    public byte[] buildReportBytes(TabularTableSnapshot snap, ReportOptions options, String optionalNarrative) throws Exception {
        ReportOptions opts = normalizeOptions(options);
        boolean english = isEnglish(opts.language());
        List<TabularTableSnapshot.RowEntry> scopedRows = selectRows(snap, opts);
        TabularDdReportDocxBuilder.ReportDocument docModel = composeReportDocument(
                snap, scopedRows, opts, optionalNarrative == null ? "" : optionalNarrative, english);
        return TabularDdReportDocxBuilder.build(docModel);
    }

    TabularDdReportDocxBuilder.ReportDocument composeReportDocument(TabularTableSnapshot snap,
                                                                    List<TabularTableSnapshot.RowEntry> scopedRows,
                                                                    ReportOptions opts,
                                                                    String aiNarrative,
                                                                    boolean english) {
        List<TabularDdReportDocxBuilder.Block> blocks = new ArrayList<>();
        TabularTableSnapshot.CoverageAudit cov = snap.coverage();
        String dateStr = english ? LocalDate.now().format(DATE_EN) : LocalDate.now().format(DATE_ZH);
        String scopeLabel = scopeDisplay(opts.scope(), english);

        String title = english
                ? snap.tableName() + " — Legal Due Diligence Red-Flag Report"
                : snap.tableName() + "法律尽职调查报告";

        // ---- Section 1: Executive Summary ----
        blocks.add(new TabularDdReportDocxBuilder.HeadingBlock(
                english ? "1. Executive Summary and Review Scope" : "一、尽职调查核查范围与执行摘要"));

        int verifiedCells = cov.confirmedCells() + cov.editedCells();
        int verifiedPct = cov.totalCells() > 0 ? Math.round((verifiedCells * 100f) / cov.totalCells()) : 0;
        int unreadableTotal = cov.unreadableFilesCount() + cov.failedFiles() + cov.missingFiles();

        List<FindingItem> allExecutiveFindings = collectRankedExecutiveFindings(snap, scopedRows);
        long redFindingsCount = allExecutiveFindings.stream().filter(f -> "red".equals(f.cell().flag())).count();
        long amberFindingsCount = allExecutiveFindings.stream().filter(f -> "amber".equals(f.cell().flag())).count();
        long discrepancyCount = allExecutiveFindings.stream().filter(FindingItem::riskLanguageDiscrepancy).count();
        long staleCellsCount = countStaleCells(snap, scopedRows);

        if (english) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "Report Date: %s. Source Review Table: %s. Scope: %s (%d files included out of %d active files in table, across %d review topics).",
                    dateStr, snap.tableName(), scopeLabel, scopedRows.size(), cov.totalActiveFiles(), snap.columns().size())));
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "Verification and Coverage Status: Lawyer verified %d / %d cells (%d%%; %d confirmed, %d manually edited). %d of %d active files were fully read, %d partially read, %d unreadable/failed/missing, and %d not yet read. Risk ratings in scope: %d red-flag cells, %d amber-flag cells, %d unflagged cells containing risk wording requiring review, and %d stale cells requiring re-run.",
                    verifiedCells, cov.totalCells(), verifiedPct, cov.confirmedCells(), cov.editedCells(),
                    cov.readableFiles(), cov.totalActiveFiles(), cov.partialFiles(), unreadableTotal, cov.queuedFiles(),
                    redFindingsCount, amberFindingsCount, discrepancyCount, staleCellsCount)));
            if (cov.totalCells() > 0 && verifiedCells < cov.totalCells()) {
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                        "Review Caveat: This draft reflects %d / %d lawyer-verified cells (%d%%). Unverified cells remain preliminary AI extractions and should be verified against source contracts before final sign-off.",
                        verifiedCells, cov.totalCells(), verifiedPct)));
            }
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(buildEngagementContextLine(opts, true)));
        } else {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "报告日期：%s；数据来源：审阅表《%s》；本次报告范围：%s（共纳入 %d 份文件，审阅表活跃文件总计 %d 份，涵盖 %d 项核查维度）。",
                    dateStr, snap.tableName(), scopeLabel, scopedRows.size(), cov.totalActiveFiles(), snap.columns().size())));
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "核查覆盖与复核进度：已人工复核 %d / %d 格（%d%%，其中律师有效确认 %d 格、律师手动修改 %d 格）。全表活跃文件共 %d 份，已完整读取 %d 份，部分读取 %d 份，不可读、读取失败或文件缺失 %d 份，尚未读取 %d 份。本次范围内共识别高风险红旗 %d 格、中风险黄旗 %d 格、正文含风险表述但未标旗的待复核项 %d 格，以及因文件或问题变更待重跑格 %d 格。",
                    verifiedCells, cov.totalCells(), verifiedPct, cov.confirmedCells(), cov.editedCells(),
                    cov.totalActiveFiles(), cov.readableFiles(), cov.partialFiles(), unreadableTotal, cov.queuedFiles(),
                    redFindingsCount, amberFindingsCount, discrepancyCount, staleCellsCount)));
            if (cov.totalCells() > 0 && verifiedCells < cov.totalCells()) {
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                        "审阅状态提示：当前已人工复核 %d / %d 格（%d%%），其余单元格仍为初筛提取草稿，正式签发前请由主办律师结合原件完成复核。",
                        verifiedCells, cov.totalCells(), verifiedPct)));
            }
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(buildEngagementContextLine(opts, false)));
        }

        // Deterministic full-table executive red-flag & discrepancy digest (no 30-cell cap!)
        appendExecutiveFindingsDigest(blocks, allExecutiveFindings, english);

        if (aiNarrative != null && !aiNarrative.isBlank()) {
            String sanitizedNarrative = sanitizeReaderCopy(aiNarrative, english);
            if (!sanitizedNarrative.isBlank()) {
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(sanitizedNarrative));
            }
        }

        // KPI Overview Table
        List<String> kpiHeaders = english
                ? List.of("Metric", "Count", "Notes")
                : List.of("核查指标", "数量", "说明");
        List<List<String>> kpiRows = new ArrayList<>();
        if (english) {
            kpiRows.add(List.of("Active Files in Table", String.valueOf(cov.totalActiveFiles()),
                    "Included in this report: " + scopedRows.size()));
            kpiRows.add(List.of("Fully Read Files", String.valueOf(cov.readableFiles()),
                    "Partial: " + cov.partialFiles() + ", Unreadable/Failed: " + unreadableTotal + ", Not Yet Read: " + cov.queuedFiles()));
            kpiRows.add(List.of("Red-Flag Cells", String.valueOf(cov.redFlagCells()),
                    "Across " + cov.redFlagFiles() + " files"));
            kpiRows.add(List.of("Amber-Flag Cells", String.valueOf(cov.amberFlagCells()),
                    "Across " + cov.amberFlagFiles() + " files"));
            kpiRows.add(List.of("Risk-Language Discrepancy", String.valueOf(discrepancyCount),
                    "Unflagged cells with red-flag wording requiring review"));
            kpiRows.add(List.of("Lawyer Verified Cells", verifiedCells + " / " + cov.totalCells(),
                    cov.confirmedCells() + " confirmed, " + cov.editedCells() + " edited (" + verifiedPct + "%)"));
            kpiRows.add(List.of("Needs-Check / Stale Cells", String.valueOf(cov.needsCheckCells() + staleCellsCount),
                    cov.needsCheckCells() + " needs-check, " + staleCellsCount + " stale"));
        } else {
            kpiRows.add(List.of("审阅表活跃文件数", String.valueOf(cov.totalActiveFiles()), "本次报告纳入 " + scopedRows.size() + " 份"));
            kpiRows.add(List.of("已完整读取文件数", String.valueOf(cov.readableFiles()),
                    "部分读取 " + cov.partialFiles() + " 份，不可读/失败 " + unreadableTotal + " 份，未读 " + cov.queuedFiles() + " 份"));
            kpiRows.add(List.of("高风险红旗项", String.valueOf(cov.redFlagCells()), "涉及 " + cov.redFlagFiles() + " 份文件"));
            kpiRows.add(List.of("中风险黄旗项", String.valueOf(cov.amberFlagCells()), "涉及 " + cov.amberFlagFiles() + " 份文件"));
            kpiRows.add(List.of("正文风险待复核项", String.valueOf(discrepancyCount), "未标风险旗标但正文含高风险表述，需人工确认评级"));
            kpiRows.add(List.of("已人工复核格数", verifiedCells + " / " + cov.totalCells(),
                    "有效确认 " + cov.confirmedCells() + " 格，手动修改 " + cov.editedCells() + " 格（" + verifiedPct + "%）"));
            kpiRows.add(List.of("待核对 / 待重跑格数", String.valueOf(cov.needsCheckCells() + staleCellsCount),
                    "待核对 " + cov.needsCheckCells() + " 格，已过期/待重跑 " + staleCellsCount + " 格"));
        }
        blocks.add(new TabularDdReportDocxBuilder.TableBlock(kpiHeaders, kpiRows, List.of(28, 14, 58)));

        // ---- Section 2: Red-Flag & Key Findings by Topic/Column ----
        blocks.add(new TabularDdReportDocxBuilder.HeadingBlock(
                english ? "2. Red-Flag and Key Findings by Review Topic" : "二、核心风险与重点事项分析"));

        int totalHighlightedTopics = 0;
        for (int cIdx = 0; cIdx < snap.columns().size(); cIdx++) {
            TabularTableSnapshot.ColumnDef col = snap.columns().get(cIdx);
            List<FindingItem> findings = collectFindingsForColumn(snap, scopedRows, col, opts.scope());
            if (findings.isEmpty()) continue;
            totalHighlightedTopics++;

            String subHead = english
                    ? String.format(Locale.ROOT, "2.%d %s (%d items)", totalHighlightedTopics, col.title(), findings.size())
                    : String.format(Locale.ROOT, "（%s）%s（共 %d 项重点记录）", chineseNumeral(totalHighlightedTopics), col.title(), findings.size());
            blocks.add(new TabularDdReportDocxBuilder.HeadingBlock(subHead));
            if (col.playbookFileName() != null && !col.playbookFileName().isBlank()) {
                String pbLine = english
                        ? "Reference Standard (Playbook): " + col.playbookFileName()
                        + (col.playbookStamp() != null && !col.playbookStamp().isBlank() ? " (version: " + col.playbookStamp() + ")" : "") + "."
                        : "参考审查标准（Playbook）：《" + col.playbookFileName() + "》"
                        + (col.playbookStamp() != null && !col.playbookStamp().isBlank() ? "（版本标识：" + col.playbookStamp() + "）" : "") + "。";
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(pbLine));
            }

            for (int i = 0; i < findings.size(); i++) {
                FindingItem item = findings.get(i);
                String entry = formatFindingParagraph(i + 1, item, english);
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(entry));
            }
        }
        if (totalHighlightedTopics == 0) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? "No red-flag, amber-flag, lawyer-edited, or clause-backed key findings were identified within the selected scope."
                            : "在当前选定核查范围内，暂未发现高风险红旗、中风险黄旗、律师修改或已触发条款的重点事项。"));
        }

        // ---- Section 3: Structured Summary Table ----
        blocks.add(new TabularDdReportDocxBuilder.HeadingBlock(
                english ? "3. Structured Review Summary Matrix" : "三、审阅结果汇总表"));

        if (scopedRows.isEmpty()) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? "No files match the selected scope." : "当前选定范围内无匹配文件。"));
        } else {
            // 为保证 A4 纵向可读性，每张汇总表包含：文件名称 + 审阅状态 + 风险评级 + 最多 3 个问题列
            int colsPerTable = 3;
            List<TabularTableSnapshot.ColumnDef> cols = snap.columns();
            for (int start = 0; start < Math.max(1, cols.size()); start += colsPerTable) {
                int end = Math.min(cols.size(), start + colsPerTable);
                List<TabularTableSnapshot.ColumnDef> slice = cols.subList(start, end);
                if (cols.size() > colsPerTable) {
                    String partTitle = english
                            ? String.format(Locale.ROOT, "Summary Table (Part %d: Columns %d–%d)", (start / colsPerTable) + 1, start + 1, end)
                            : String.format(Locale.ROOT, "审阅汇总表（第 %d 部分：第 %d–%d 项核查维度）", (start / colsPerTable) + 1, start + 1, end);
                    blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(partTitle, true));
                }

                List<String> headers = new ArrayList<>();
                headers.add(english ? "Contract / File" : "文件名称");
                headers.add(english ? "Review Status" : "审阅状态");
                headers.add(english ? "Risk Rating" : "风险评级");
                List<Integer> relW = new ArrayList<>();
                relW.add(24);
                relW.add(13);
                relW.add(13);
                int eachColW = Math.max(14, 50 / Math.max(1, slice.size()));
                for (TabularTableSnapshot.ColumnDef c : slice) {
                    headers.add(c.title());
                    relW.add(eachColW);
                }

                List<List<String>> tableRows = new ArrayList<>();
                List<String> rowShades = new ArrayList<>();
                for (TabularTableSnapshot.RowEntry row : scopedRows) {
                    RowAssessment assessment = assessRow(snap, row);
                    List<String> line = new ArrayList<>();
                    line.add(row.folder().isEmpty() ? row.fileName() : row.fileName() + "（" + row.folder() + "）");
                    line.add(rowReviewStatusLabel(row, assessment, english));
                    line.add(rowRiskRatingLabel(row, assessment, english));
                    for (TabularTableSnapshot.ColumnDef col : slice) {
                        if (row.isUnreadableOrFailed() || "queued".equals(row.fileStatus())) {
                            line.add(fileStatusDisplay(row.fileStatus(), row.failureClass(), english));
                        } else {
                            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                            line.add(formatMatrixCell(ec, english));
                        }
                    }
                    tableRows.add(line);
                    if ("red".equals(assessment.riskFlag())) rowShades.add("FAF0EE");
                    else if ("amber".equals(assessment.riskFlag()) || assessment.hasRiskLanguageDiscrepancy()) rowShades.add("F8F1E2");
                    else rowShades.add("");
                }
                blocks.add(new TabularDdReportDocxBuilder.TableBlock(headers, tableRows, relW, rowShades));
            }
        }

        // ---- Section 4: Appendix — Unreadable, Partial, Pending & Needs-Check Audit ----
        blocks.add(new TabularDdReportDocxBuilder.HeadingBlock(
                english ? "4. Appendix: Unreadable, Partial, Pending, and Needs-Check Files" : "四、附录：未读、部分读取及待核对清单"));

        List<TabularTableSnapshot.UnreadableFile> gaps = cov.unreadableAndPendingFiles();
        if (gaps.isEmpty()) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? "All active files in the review table were completely read without unreadable or pending exclusions."
                            : "本审阅表全部活跃文件均已完整读取，无不可读、读取失败或遗漏未读文件。"));
        } else {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? String.format(Locale.ROOT,
                            "The following %d files were not fully read (image-based scans without an extractable text layer, encrypted/corrupt/empty files, partial reads, or not yet reviewed). Partner sign-off should account for these scope limitations:",
                            gaps.size())
                            : String.format(Locale.ROOT,
                            "以下共 %d 份文件未完成完整读取（含无可选中文字层的扫描件、加密/损坏/空文件、仅部分读取或尚未审阅的文件），构成核查范围限制，提请项目合伙人及主办律师在签署意见前予以关注并安排补查：",
                            gaps.size()), true));
            List<String> appHead = english
                    ? List.of("File Name", "Folder", "Review Status", "Scope Limitation Notes")
                    : List.of("文件名称", "所在目录", "审阅状态", "核查范围限制说明");
            List<List<String>> appRows = new ArrayList<>();
            for (TabularTableSnapshot.UnreadableFile u : gaps) {
                String reason = sanitizeReaderFailureReason(u.failureClass(), u.failureDetail(), u.status(), english);
                appRows.add(List.of(
                        u.fileName(),
                        u.folder().isEmpty() ? (english ? "Root" : "根目录") : u.folder(),
                        fileStatusDisplay(u.status(), u.failureClass(), english),
                        reason
                ));
            }
            blocks.add(new TabularDdReportDocxBuilder.TableBlock(appHead, appRows, List.of(28, 18, 18, 36)));
        }

        // Needs-check / discrepancy / stale cells table (if any)
        List<List<String>> checkRows = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry row : scopedRows) {
            if (row.isUnreadableOrFailed()) continue;
            for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                if (ec == null) continue;
                boolean disc = hasRiskLanguageDiscrepancy(ec);
                if ("check".equals(ec.reviewCategory()) || ec.stale() || disc) {
                    String note;
                    if (ec.stale()) {
                        note = english ? "Source file, group, or review question changed; requires re-extraction and re-verification."
                                : "源文件、文件组或核查问题已变更，旧结论已过期，需重跑并重新复核。";
                    } else if (disc) {
                        note = english ? "Text indicates elevated risk while structured risk rating is unrated; confirm risk rating."
                                : "正文包含高风险/红旗表述但尚未标注结构化风险等级，请人工复核并确认评级。";
                    } else {
                        note = ec.reason().isEmpty() ? (english ? "Requires source verification" : "需结合原文核对") : truncate(ec.reason(), 120);
                    }
                    checkRows.add(List.of(
                            row.fileName(),
                            col.title(),
                            ec.effectiveValue().isEmpty() ? "—" : truncate(ec.effectiveValue(), 80),
                            note
                    ));
                }
            }
        }
        if (!checkRows.isEmpty()) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? String.format(Locale.ROOT, "Cells Requiring Follow-Up Verification (%d items — needs-check, stale, or risk-rating discrepancy):", checkRows.size())
                            : String.format(Locale.ROOT, "另有 %d 个单元格标为待核对、已过期或评级待复核，建议律师逐项核验原文：", checkRows.size()), true));
            List<String> chHead = english
                    ? List.of("File Name", "Review Topic", "Current Value", "Verification Note")
                    : List.of("文件名称", "核查维度", "当前结论", "待复核说明");
            blocks.add(new TabularDdReportDocxBuilder.TableBlock(chHead, checkRows, List.of(26, 18, 20, 36)));
        }

        return new TabularDdReportDocxBuilder.ReportDocument(title, english, blocks);
    }

    private record FindingItem(
            TabularTableSnapshot.RowEntry row,
            TabularTableSnapshot.ColumnDef col,
            TabularTableSnapshot.EffectiveCell cell,
            int priority,
            boolean riskLanguageDiscrepancy
    ) {}

    private record RowAssessment(
            String riskFlag,
            boolean hasRiskLanguageDiscrepancy,
            int verifiedCount,
            int totalTopics,
            boolean hasStaleCell
    ) {}

    private static String buildEngagementContextLine(ReportOptions opts, boolean english) {
        List<String> items = new ArrayList<>();
        if (opts.clientPosture() != null && !opts.clientPosture().isBlank()) {
            items.add((english ? "Client Posture: " : "客户立场：") + opts.clientPosture());
        }
        if (opts.transactionContext() != null && !opts.transactionContext().isBlank()) {
            items.add((english ? "Transaction Context: " : "交易背景：") + opts.transactionContext());
        }
        if (opts.materiality() != null && !opts.materiality().isBlank()) {
            items.add((english ? "Materiality Threshold: " : "重要性标准：") + opts.materiality());
        }
        if (opts.cutoffDate() != null && !opts.cutoffDate().isBlank()) {
            items.add((english ? "Review Cutoff Date: " : "审查截止日：") + opts.cutoffDate());
        }
        if (items.isEmpty()) {
            return english
                    ? "Engagement Parameters: Not specified in table metadata (client posture, transaction context, materiality threshold, and review cutoff should be confirmed by lead counsel before external issuance)."
                    : "委托背景参数：本次生成未指定客户立场、交易背景、重要性标准或审查截止日，对外出具前请由主办律师补充确认。";
        }
        return (english ? "Engagement Parameters: " : "委托背景参数：")
                + String.join(english ? "; " : "；", items) + (english ? "." : "。");
    }

    static boolean hasRiskLanguageDiscrepancy(TabularTableSnapshot.EffectiveCell ec) {
        if (ec == null || ec.hasRiskFlag()) return false;
        if ("not_read".equals(ec.basis()) || "pending".equals(ec.basis())) return false;
        String combined = (ec.effectiveValue() == null ? "" : ec.effectiveValue()) + " "
                + (ec.reason() == null ? "" : ec.reason()) + " "
                + (ec.flagReason() == null ? "" : ec.flagReason());
        return HIGH_RISK_LANGUAGE.matcher(combined).find();
    }

    private static RowAssessment assessRow(TabularTableSnapshot snap, TabularTableSnapshot.RowEntry row) {
        String best = "none";
        boolean discrepancy = false;
        int verifiedCount = 0;
        int totalTopics = snap.columns().size();
        boolean stale = false;
        for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
            if (ec == null) continue;
            if (ec.lawyerConfirmed() || ec.lawyerEdited()) verifiedCount++;
            if (ec.stale()) stale = true;
            if (hasRiskLanguageDiscrepancy(ec)) discrepancy = true;
            if ("red".equals(ec.flag())) best = "red";
            else if ("amber".equals(ec.flag()) && !"red".equals(best)) best = "amber";
            else if ("green".equals(ec.flag()) && "none".equals(best)) best = "green";
        }
        return new RowAssessment(best, discrepancy, verifiedCount, totalTopics, stale);
    }

    private static String rowReviewStatusLabel(TabularTableSnapshot.RowEntry row, RowAssessment a, boolean english) {
        if (row.isUnreadableOrFailed()) {
            return english ? "Not Reviewed (Unreadable)" : "未审阅（不可读）";
        }
        if ("queued".equals(row.fileStatus())) {
            return english ? "Not Reviewed (Pending)" : "未审阅（未读取）";
        }
        if ("partial".equals(row.fileStatus())) {
            return english ? "Partially Read" : "部分读取";
        }
        if (a.hasStaleCell()) {
            return english ? "Stale (Needs Re-run)" : "已过期（待重跑）";
        }
        if (a.totalTopics() > 0 && a.verifiedCount() >= a.totalTopics()) {
            return english ? "Reviewed (All)" : "已全部复核";
        }
        if (a.verifiedCount() > 0) {
            return english
                    ? String.format(Locale.ROOT, "Partially Reviewed (%d/%d)", a.verifiedCount(), a.totalTopics())
                    : String.format(Locale.ROOT, "部分复核（%d/%d）", a.verifiedCount(), a.totalTopics());
        }
        return english ? "AI Draft (Unverified)" : "待复核（初筛）";
    }

    private static String rowRiskRatingLabel(TabularTableSnapshot.RowEntry row, RowAssessment a, boolean english) {
        if (row.isUnreadableOrFailed() || "queued".equals(row.fileStatus())) {
            return english ? "Not Reviewed" : "未审阅";
        }
        if (!"none".equals(a.riskFlag())) {
            return flagLabel(a.riskFlag(), english);
        }
        if (a.hasRiskLanguageDiscrepancy()) {
            return english ? "Needs Review (Risk Language)" : "待复核（含风险表述）";
        }
        return flagLabel("none", english);
    }

    /**
     * 全表全量按优先级采集执行摘要发现（红旗 > 黄旗 > 文本风险待复核 > 律师修改），
     * 绝不按网格行列顺序在前 30 格截断。
     */
    List<FindingItem> collectRankedExecutiveFindings(TabularTableSnapshot snap,
                                                     List<TabularTableSnapshot.RowEntry> scopedRows) {
        List<FindingItem> items = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry row : scopedRows) {
            if (row.isUnreadableOrFailed()) continue;
            for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                if (ec == null) continue;
                boolean disc = hasRiskLanguageDiscrepancy(ec);
                int prio = 0;
                if ("red".equals(ec.flag())) prio = 100;
                else if ("amber".equals(ec.flag())) prio = 80;
                else if (disc) prio = 75;
                else if (ec.lawyerEdited()) prio = 70;
                if (prio > 0) {
                    items.add(new FindingItem(row, col, ec, prio, disc));
                }
            }
        }
        items.sort((a, b) -> {
            int cmp = Integer.compare(b.priority(), a.priority());
            if (cmp != 0) return cmp;
            cmp = Integer.compare(a.row().order(), b.row().order());
            return cmp != 0 ? cmp : Long.compare(a.row().fileId(), b.row().fileId());
        });
        return items;
    }

    private static void appendExecutiveFindingsDigest(List<TabularDdReportDocxBuilder.Block> blocks,
                                                      List<FindingItem> rankedFindings,
                                                      boolean english) {
        List<FindingItem> reds = rankedFindings.stream().filter(f -> "red".equals(f.cell().flag())).toList();
        List<FindingItem> discrepancies = rankedFindings.stream().filter(FindingItem::riskLanguageDiscrepancy).toList();
        if (reds.isEmpty() && discrepancies.isEmpty()) return;

        if (!reds.isEmpty()) {
            if (reds.size() <= MAX_DIRECT_RED_DIGEST_ITEMS) {
                StringBuilder sb = new StringBuilder();
                sb.append(english
                        ? String.format(Locale.ROOT, "Executive Red-Flag Register (%d total across all rows): ", reds.size())
                        : String.format(Locale.ROOT, "全表高风险红旗总览（共 %d 项，按优先级全量列示）：", reds.size()));
                for (int i = 0; i < reds.size(); i++) {
                    FindingItem f = reds.get(i);
                    if (i > 0) sb.append(english ? "; " : "；");
                    sb.append(f.row().fileName()).append("（").append(f.col().title()).append("：")
                            .append(truncate(f.cell().effectiveValue().isEmpty() ? f.cell().flagReason() : f.cell().effectiveValue(), 60))
                            .append("）");
                }
                sb.append(english ? "." : "。");
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(sb.toString()));
            } else {
                // 超大红旗集按核查维度分组并逐项保留全部红旗合同名与结论，绝不省略 100 项以后的实质内容
                Map<String, List<FindingItem>> byTopic = new LinkedHashMap<>();
                for (FindingItem f : reds) {
                    byTopic.computeIfAbsent(f.col().title(), k -> new ArrayList<>()).add(f);
                }
                blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(english
                        ? String.format(Locale.ROOT, "Executive Red-Flag Register (%d total across all rows, grouped by topic with full item coverage):", reds.size())
                        : String.format(Locale.ROOT, "全表高风险红旗全量总览（共 %d 项，按核查维度分组并逐项列示全部红旗）：", reds.size())));
                for (Map.Entry<String, List<FindingItem>> e : byTopic.entrySet()) {
                    StringBuilder sb = new StringBuilder();
                    sb.append(e.getKey()).append(english ? " (" + e.getValue().size() + "): " : "（" + e.getValue().size() + " 项）：");
                    for (int i = 0; i < e.getValue().size(); i++) {
                        FindingItem f = e.getValue().get(i);
                        if (i > 0) sb.append(english ? "; " : "；");
                        sb.append(f.row().fileName()).append("：")
                                .append(truncate(f.cell().effectiveValue().isEmpty() ? f.cell().flagReason() : f.cell().effectiveValue(), 45));
                    }
                    sb.append(english ? "." : "。");
                    blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(sb.toString()));
                }
            }
        }

        if (!discrepancies.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append(english
                    ? String.format(Locale.ROOT, "Unflagged Risk-Language Alerts (%d items requiring rating confirmation): ", discrepancies.size())
                    : String.format(Locale.ROOT, "正文含风险表述但未标旗的待复核项（共 %d 项）：", discrepancies.size()));
            int show = Math.min(discrepancies.size(), 25);
            for (int i = 0; i < show; i++) {
                FindingItem f = discrepancies.get(i);
                if (i > 0) sb.append(english ? "; " : "；");
                sb.append(f.row().fileName()).append("（").append(f.col().title()).append("）");
            }
            if (discrepancies.size() > show) {
                sb.append(english
                        ? String.format(Locale.ROOT, " and %d more (see Section 2 and Appendix)", discrepancies.size() - show)
                        : String.format(Locale.ROOT, " 等共计 %d 项（详见第二部分及附录）", discrepancies.size()));
            }
            sb.append(english ? "." : "。");
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(sb.toString()));
        }
    }

    private List<FindingItem> collectFindingsForColumn(TabularTableSnapshot snap,
                                                       List<TabularTableSnapshot.RowEntry> scopedRows,
                                                       TabularTableSnapshot.ColumnDef col,
                                                       String scope) {
        List<FindingItem> items = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry row : scopedRows) {
            if (row.isUnreadableOrFailed()) continue;
            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
            if (ec == null) continue;
            boolean disc = hasRiskLanguageDiscrepancy(ec);
            int prio = findingPriority(ec, scope, disc);
            if (prio <= 0) continue;
            items.add(new FindingItem(row, col, ec, prio, disc));
        }
        items.sort((a, b) -> Integer.compare(b.priority(), a.priority()));
        return items;
    }

    private static int findingPriority(TabularTableSnapshot.EffectiveCell ec, String scope, boolean discrepancy) {
        if ("red".equals(ec.flag())) return 100;
        if ("amber".equals(ec.flag())) return 80;
        if (discrepancy) return 75;
        if ("red_flags".equals(scope)) return 0;
        if (ec.lawyerEdited()) return 70;
        if ("check".equals(ec.reviewCategory())) return 60;
        if ("clause".equals(ec.basis()) && !ec.effectiveValue().isBlank()) return 40;
        return 0;
    }

    private static String formatFindingParagraph(int index, FindingItem item, boolean english) {
        TabularTableSnapshot.RowEntry r = item.row();
        TabularTableSnapshot.EffectiveCell ec = item.cell();
        StringBuilder sb = new StringBuilder();
        sb.append(index).append(". ").append(r.fileName());
        if (!r.folder().isEmpty()) {
            sb.append(english ? " (Folder: " + r.folder() + ")" : "（目录：" + r.folder() + "）");
        }
        if (ec.hasRiskFlag()) {
            sb.append(" [").append(flagLabel(ec.flag(), english)).append("]");
        } else if (item.riskLanguageDiscrepancy()) {
            sb.append(english ? " [Needs Review — Risk Language]" : " [待复核（含风险表述）]");
        }
        if (ec.lawyerEdited()) {
            sb.append(english ? " [Lawyer Edited]" : " [律师已修改]");
        } else if (ec.lawyerConfirmed()) {
            sb.append(english ? " [Confirmed]" : " [律师已确认]");
        } else if (ec.stale()) {
            sb.append(english ? " [Stale — Re-run Required]" : " [已过期待重跑]");
        } else if ("check".equals(ec.reviewCategory())) {
            sb.append(english ? " [Needs Check]" : " [需核对]");
        }
        sb.append(english ? ": " : "：").append(stripTrailingStop(ec.effectiveValue().isEmpty() ? "—" : ec.effectiveValue()));
        if (!ec.flagReason().isEmpty()) {
            sb.append(english ? ". Risk note: " : "。风险说明：").append(stripTrailingStop(ec.flagReason()));
        }
        if (!ec.reason().isEmpty() && !ec.reason().equals(ec.flagReason())) {
            sb.append(english ? ". Analysis: " : "。核查要点：").append(stripTrailingStop(truncate(ec.reason(), 260)));
        }
        if (!ec.quotes().isEmpty()) {
            TabularTableSnapshot.QuoteRef q = ec.quotes().get(0);
            String loc = formatQuoteLocation(q, r, english);
            sb.append(english ? ". Source" : "。原文出处");
            if (!loc.isEmpty()) sb.append("（").append(loc).append("）");
            sb.append(english ? ": \"" : "：「").append(truncate(q.text(), 220)).append(english ? "\"" : "」");
        }
        sb.append(english ? "." : "。");
        return sb.toString();
    }

    private static String stripTrailingStop(String s) {
        if (s == null) return "";
        return s.trim().replaceAll("[。.]+$", "");
    }

    static String formatQuoteLocation(TabularTableSnapshot.QuoteRef q, TabularTableSnapshot.RowEntry row, boolean english) {
        if (q == null) return "";
        List<String> parts = new ArrayList<>();
        if (q.fileName() != null && !q.fileName().isBlank()) {
            boolean showMember = (row != null && row.isGroup())
                    || (row != null && !q.fileName().equals(row.fileName()));
            if (showMember) {
                String label = english ? q.fileName() : "《" + q.fileName() + "》";
                if (q.sourceVersion() != null && !q.sourceVersion().isBlank()) {
                    label = label + (english ? " [v." + q.sourceVersion() + "]" : "（版本 " + q.sourceVersion() + "）");
                }
                parts.add(label);
            }
        } else if (q.sourceVersion() != null && !q.sourceVersion().isBlank()) {
            parts.add(english ? "v." + q.sourceVersion() : "版本 " + q.sourceVersion());
        }
        if (q.page() != null && q.page() > 0) {
            parts.add(english ? "Page " + q.page() : "第 " + q.page() + " 页");
        } else if (q.clauseLabel() != null && !q.clauseLabel().isBlank()) {
            parts.add(q.clauseLabel());
        }
        return String.join(english ? ", " : "，", parts);
    }

    private static String formatMatrixCell(TabularTableSnapshot.EffectiveCell ec, boolean english) {
        if (ec == null) return "—";
        String val = ec.effectiveValue().isEmpty() ? "—" : truncate(ec.effectiveValue(), 90);
        List<String> tags = new ArrayList<>();
        if (ec.hasRiskFlag()) tags.add(flagLabel(ec.flag(), english));
        else if (hasRiskLanguageDiscrepancy(ec)) tags.add(english ? "Needs Review" : "待复核");
        if (ec.lawyerEdited()) tags.add(english ? "Edited" : "已改");
        else if (ec.lawyerConfirmed()) tags.add(english ? "Verified" : "已确认");
        else if (ec.stale()) tags.add(english ? "Stale" : "待重跑");
        else if ("check".equals(ec.reviewCategory())) tags.add(english ? "Check" : "需核对");
        return tags.isEmpty() ? val : val + " [" + String.join("/", tags) + "]";
    }

    private static String highestRiskForRow(TabularTableSnapshot snap, TabularTableSnapshot.RowEntry row) {
        return assessRow(snap, row).riskFlag();
    }

    private static long countStaleCells(TabularTableSnapshot snap, List<TabularTableSnapshot.RowEntry> rows) {
        long n = 0;
        for (TabularTableSnapshot.RowEntry r : rows) {
            for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(r.fileId(), c.id());
                if (ec != null && ec.stale()) n++;
            }
        }
        return n;
    }

    String buildExecutiveSummaryFacts(TabularTableSnapshot snap, List<TabularTableSnapshot.RowEntry> scopedRows) {
        return buildExecutiveSummaryFacts(snap, scopedRows, normalizeOptions(null));
    }

    String buildExecutiveSummaryFacts(TabularTableSnapshot snap, List<TabularTableSnapshot.RowEntry> scopedRows,
                                      ReportOptions opts) {
        List<FindingItem> ranked = collectRankedExecutiveFindings(snap, scopedRows);
        if (ranked.isEmpty()) return "";
        return formatFindingSliceFacts(snap, opts, ranked, 0, ranked.size());
    }

    private static String formatFindingSliceFacts(TabularTableSnapshot snap, ReportOptions opts,
                                                  List<FindingItem> allRanked, int from, int to) {
        StringBuilder facts = new StringBuilder();
        facts.append("Table: ").append(snap.tableName()).append("\n");
        if (opts != null) {
            facts.append(buildEngagementContextLine(opts, true)).append("\n");
        }
        facts.append("Coverage: ").append(snap.coverage().toMap()).append("\n");
        facts.append("Total ranked notable findings across ALL rows: ").append(allRanked.size()).append("\n");

        Map<String, Integer> byTopic = new LinkedHashMap<>();
        for (FindingItem f : allRanked) {
            String key = f.col().title() + " [" + (f.riskLanguageDiscrepancy() ? "discrepancy" : f.cell().flag()) + "]";
            byTopic.merge(key, 1, Integer::sum);
        }
        facts.append("Aggregate counts by topic & risk: ").append(byTopic).append("\n");
        facts.append(String.format(Locale.ROOT, "Findings slice %d–%d of %d (highest risk first):\n",
                from + 1, to, allRanked.size()));

        for (int i = from; i < to; i++) {
            FindingItem f = allRanked.get(i);
            TabularTableSnapshot.EffectiveCell ec = f.cell();
            String verStatus;
            if (ec.lawyerEdited()) verStatus = "LAWYER_EDITED";
            else if (ec.lawyerConfirmed()) verStatus = "LAWYER_CONFIRMED";
            else if (ec.stale()) verStatus = "STALE_UNVERIFIED";
            else if (ec.reconfirm()) verStatus = "CONFIRMATION_INVALIDATED";
            else verStatus = "AI_DRAFT_UNVERIFIED";
            facts.append("- ").append(f.row().fileName()).append(" | ").append(f.col().title())
                    .append(" | rating=").append(f.riskLanguageDiscrepancy() ? "needs_review_risk_language" : ec.flag())
                    .append(" | verification=").append(verStatus)
                    .append(" | value=").append(truncate(ec.effectiveValue(), 120))
                    .append(" | note=").append(truncate(ec.flagReason().isEmpty() ? ec.reason() : ec.flagReason(), 120))
                    .append("\n");
        }
        return facts.toString();
    }

    private String synthesizeExecutiveNarrative(Long userId, Long projectId, TabularTableSnapshot snap,
                                                List<TabularTableSnapshot.RowEntry> scopedRows,
                                                ReportOptions opts, boolean english) {
        if (chatModelFactory == null || scopedRows.isEmpty()) return "";
        try {
            ChatLanguageModel model = PlatformAiUserScope.call(userId, () -> {
                ChatLanguageModel aux = chatModelFactory.getAuxChatModel();
                return aux != null ? aux : chatModelFactory.getChatModel(null);
            });
            if (model == null) return "";

            List<FindingItem> ranked = collectRankedExecutiveFindings(snap, scopedRows);
            if (ranked.isEmpty()) return "";

            String finalInput;
            if (ranked.size() <= MAX_DIRECT_SUMMARY_FACTS) {
                finalInput = formatFindingSliceFacts(snap, opts, ranked, 0, ranked.size());
            } else {
                // 全量分层归并：超过 120 项时逐批提取所有实质发现（不丢弃第 121 项及以后的红旗），再汇总生成执行摘要
                String mapSys = english
                        ? "Summarize every distinct risk finding in this batch concisely in plain prose (no markdown), preserving exact contract names, risk ratings, and verification status (LAWYER_EDITED/LAWYER_CONFIRMED vs AI_DRAFT_UNVERIFIED/STALE_UNVERIFIED)."
                        : "用简洁纯文本概括本批次全部风险发现（不使用 Markdown），保留关键合同名、风险等级以及复核状态（已人工复核 vs 初筛草稿/已过期），不遗漏任何红旗项。";
                List<String> batchDigests = new ArrayList<>();
                for (int start = 0; start < ranked.size(); start += MAX_DIRECT_SUMMARY_FACTS) {
                    int end = Math.min(ranked.size(), start + MAX_DIRECT_SUMMARY_FACTS);
                    String sliceFacts = formatFindingSliceFacts(snap, opts, ranked, start, end);
                    String digest = callSummaryModel(model, userId, projectId, mapSys, sliceFacts);
                    if (!digest.isBlank()) {
                        batchDigests.add(String.format(Locale.ROOT, "[Findings %d–%d]\n%s", start + 1, end, digest));
                    }
                }
                finalInput = "Table: " + snap.tableName() + "\n"
                        + buildEngagementContextLine(opts, true) + "\n"
                        + "Coverage: " + snap.coverage().toMap() + "\n"
                        + "Total notable findings across ALL rows: " + ranked.size() + "\n\n"
                        + String.join("\n\n", batchDigests);
            }

            String sys = english
                    ? "Write a concise 2-paragraph executive legal due diligence summary in formal plain prose (NO markdown symbols like **, ##, bullets, or lists). Tailor emphasis to the Engagement Parameters when provided. Ground every statement strictly in the structured findings provided, explicitly distinguishing lawyer-verified items from preliminary AI drafts and stale items; never present unverified or stale items as confirmed truth. NEVER echo raw internal status codes (such as AI_DRAFT_UNVERIFIED, LAWYER_EDITED, LAWYER_CONFIRMED, STALE_UNVERIFIED, CONFIRMATION_INVALIDATED, RED_FLAG, AMBER_FLAG, NEEDS_CHECK, or needs_review_risk_language) in visible prose; use natural legal English instead. Note lawyer verification coverage and scope limitations (unread/scan files), and NEVER include desktop software instructions, OCR settings hints, or billing notes."
                    : "用正式、克制、清晰的中文法律尽调书面语写 1–2 段执行摘要，结合委托背景参数（如已提供客户立场、交易背景、重要性标准、审查截止日）概括全部主要红旗与重点风险及建议核查方向。必须严格区分已人工复核项、初筛未复核草稿及已过期项，严禁将未复核或已过期结论表述为已确认事实；严禁在正文中直接输出任何英文状态枚举代码（如 AI_DRAFT_UNVERIFIED、LAWYER_EDITED、LAWYER_CONFIRMED、STALE_UNVERIFIED、CONFIRMATION_INVALIDATED、RED_FLAG、AMBER_FLAG、NEEDS_CHECK、needs_review_risk_language）或生硬直译（如「琥珀项」），统一使用「律师已修改」「律师已确认」「初筛未复核草稿」「已过期待重跑」「红旗项」「黄旗项」等自然法律中文；严禁使用任何 Markdown 标记（如 **、##、- 列表符号），只输出纯自然段正文，严禁编造事实或文件名，严禁在报告正文中出现软件 OCR 设置操作指引或计费说明。";
            String raw = callSummaryModel(model, userId, projectId, sys, finalInput);
            return sanitizeReaderCopy(raw, english);
        } catch (Exception e) {
            log.warn("Executive narrative synthesis skipped (using deterministic summary): {}", LogSafe.why(e));
            return "";
        }
    }

    private String callSummaryModel(ChatLanguageModel model, Long userId, Long projectId, String sys, String userPrompt) {
        return PlatformAiUserScope.call(userId, () -> {
            Response<AiMessage> resp = model.generate(List.of(SystemMessage.from(sys), UserMessage.from(userPrompt)));
            if (tokenUsageService != null && resp != null && resp.tokenUsage() != null) {
                try {
                    tokenUsageService.recordPlatformUsage(projectId, userId, "tabular-dd-report", resp.tokenUsage(), null);
                } catch (Exception ignored) {}
            }
            return resp != null && resp.content() != null && resp.content().text() != null
                    ? TabularDdReportDocxBuilder.cleanPlainText(resp.content().text()) : "";
        });
    }

    private List<TabularTableSnapshot.RowEntry> selectRows(TabularTableSnapshot snap, ReportOptions opts) {
        List<TabularTableSnapshot.RowEntry> active = snap.activeRows();
        if ("filtered".equals(opts.scope()) && opts.filteredFileIds() != null && !opts.filteredFileIds().isEmpty()) {
            Set<Long> set = new LinkedHashSet<>(opts.filteredFileIds());
            return active.stream().filter(r -> set.contains(r.fileId())).toList();
        }
        if ("red_flags".equals(opts.scope())) {
            return active.stream().filter(r -> {
                RowAssessment a = assessRow(snap, r);
                return "red".equals(a.riskFlag()) || "amber".equals(a.riskFlag()) || a.hasRiskLanguageDiscrepancy();
            }).toList();
        }
        return active;
    }

    private Long ensureFolder(Long projectId, String folderName, Long userId) {
        if (folderName == null || folderName.isBlank()) return null;
        List<ProjectFile> roots = projectFileRepository.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(projectId, null);
        for (ProjectFile pf : roots) {
            if (pf.getDeletedAt() == null && Boolean.TRUE.equals(pf.getIsFolder())
                    && folderName.equals(pf.getName())) {
                return pf.getId();
            }
        }
        ProjectFile created = projectFileService.createFolder(projectId, null, folderName, userId);
        return created.getId();
    }

    private static ReportOptions normalizeOptions(ReportOptions raw) {
        if (raw == null) return new ReportOptions("all", "zh-CN", List.of(), "", "", true);
        String scope = raw.scope() == null ? "all" : raw.scope().trim().toLowerCase(Locale.ROOT);
        if (!scope.equals("all") && !scope.equals("red_flags") && !scope.equals("filtered")) scope = "all";
        String lang = raw.language() == null || raw.language().isBlank() ? "zh-CN" : raw.language().trim();
        return new ReportOptions(scope, lang, raw.filteredFileIds() == null ? List.of() : raw.filteredFileIds(),
                raw.folderPath() == null ? "" : raw.folderPath().trim(),
                raw.fileName() == null ? "" : raw.fileName().trim(),
                raw.includeAiSummary(),
                raw.clientPosture() == null ? "" : raw.clientPosture().trim(),
                raw.transactionContext() == null ? "" : raw.transactionContext().trim(),
                raw.materiality() == null ? "" : raw.materiality().trim(),
                raw.cutoffDate() == null ? "" : raw.cutoffDate().trim());
    }

    private static String resolveSafeFolderName(String raw, boolean english) {
        String candidate = (raw == null || raw.isBlank()) ? (english ? "DD Reports" : "尽调报告") : raw.trim();
        // 防路径穿越：只允许单层安全目录名
        candidate = candidate.replace("\\", "/").replaceAll("/+", "/").replaceAll("^/+|/+$", "");
        if (candidate.contains("..") || candidate.contains("/")) {
            int slash = candidate.lastIndexOf('/');
            candidate = slash >= 0 ? candidate.substring(slash + 1) : candidate;
            candidate = candidate.replace("..", "");
        }
        candidate = candidate.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "").trim();
        while (candidate.startsWith(".")) candidate = candidate.substring(1).trim();
        if (candidate.isEmpty()) return english ? "DD Reports" : "尽调报告";
        return candidate.length() > 60 ? candidate.substring(0, 60) : candidate;
    }

    private static String resolveSafeFileName(String raw, String tableName, String scope, boolean english) {
        String base;
        if (raw != null && !raw.isBlank()) {
            base = raw.trim();
        } else {
            String cleanTable = (tableName == null ? "" : tableName).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ").trim();
            if (cleanTable.isEmpty()) cleanTable = english ? "Tabular-Review" : "审阅表";
            if (cleanTable.length() > 48) cleanTable = cleanTable.substring(0, 48).trim();
            String suffix = switch (scope) {
                case "red_flags" -> english ? "RedFlag-DD-Report" : "红旗尽调报告";
                case "filtered" -> english ? "Filtered-DD-Report" : "筛选尽调报告";
                default -> english ? "DD-Report" : "法律尽调报告";
            };
            base = cleanTable + "-" + suffix + "-" + LocalDateTime.now().format(FILE_STAMP) + ".docx";
        }
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_").replace("..", "").trim();
        while (base.startsWith(".")) base = base.substring(1).trim();
        if (base.isEmpty() || base.equalsIgnoreCase("docx") || base.equalsIgnoreCase(".docx")) {
            base = (english ? "DD-Report-" : "法律尽调报告-") + LocalDateTime.now().format(FILE_STAMP) + ".docx";
        }
        if (!base.toLowerCase(Locale.ROOT).endsWith(".docx")) base = base + ".docx";
        if (base.length() > 110) base = base.substring(0, 105) + ".docx";
        return base;
    }

    private static int countFlagInScope(TabularTableSnapshot snap, List<TabularTableSnapshot.RowEntry> rows, String flag) {
        int n = 0;
        for (TabularTableSnapshot.RowEntry r : rows) {
            for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(r.fileId(), c.id());
                if (ec != null && flag.equals(ec.flag())) n++;
            }
        }
        return n;
    }

    private static String scopeDisplay(String scope, boolean english) {
        return switch (scope) {
            case "red_flags" -> english ? "Red & Amber Flag Items Only" : "仅高/中风险旗标项";
            case "filtered" -> english ? "Current Filtered View" : "当前筛选结果";
            default -> english ? "Full Review Table" : "全表全部活跃文件";
        };
    }

    static String flagLabel(String flag, boolean english) {
        return switch (flag == null ? "none" : flag) {
            case "red" -> english ? "Red Flag" : "高风险红旗";
            case "amber" -> english ? "Amber Flag" : "中风险黄旗";
            case "green" -> english ? "Low Risk" : "低风险绿旗";
            default -> english ? "Unrated" : "未评级";
        };
    }

    private static String fileStatusDisplay(String status, String failureClass, boolean english) {
        return switch (status == null ? "" : status) {
            case "partial" -> english ? "Partially Read" : "部分读取";
            case "unreadable" -> "no_text_layer".equals(failureClass) || "ocr_not_allowed".equals(failureClass)
                    ? (english ? "Not Reviewed (Image Scan)" : "未审阅（扫描件）")
                    : (english ? "Not Reviewed (Unreadable)" : "未审阅（不可读）");
            case "failed" -> english ? "Not Reviewed (Read Interrupted)" : "未审阅（读取中断）";
            case "missing" -> english ? "Not Reviewed (File Missing)" : "未审阅（文件缺失）";
            case "queued" -> english ? "Not Reviewed (Pending)" : "未审阅（未读取）";
            default -> english ? "Read" : "已读取";
        };
    }

    static String sanitizeReaderFailureReason(String cls, String rawDetail, String status, boolean english) {
        // 扫描件、权限与读取中断一律使用纯粹的法律核查范围限制说明，绝不透出软件 OCR 设置或计费操作指引
        if ("no_text_layer".equals(cls) || "ocr_not_allowed".equals(cls)) {
            return failureReasonDisplay(cls, status, english);
        }
        if (rawDetail != null && !rawDetail.isBlank() && !INTERNAL_APP_HINT.matcher(rawDetail).find()) {
            return rawDetail.trim();
        }
        return failureReasonDisplay(cls, status, english);
    }

    private static final String INTERNAL_ENUM_TOKEN =
            "(?:AI_DRAFT_UNVERIFIED|LAWYER_EDITED|LAWYER_CONFIRMED|STALE_UNVERIFIED|CONFIRMATION_INVALIDATED|RED_FLAG|AMBER_FLAG|GREEN_FLAG|NEEDS_CHECK|needs_review_risk_language)";
    private static final Pattern LEAKED_INTERNAL_ENUM_PAREN = Pattern.compile(
            "[（(][ \\t]*+" + INTERNAL_ENUM_TOKEN
                    + "(?:[ \\t]*+(?:[、,，/;；]|或|及|和|与|[aA][nN][dD]|[oO][rR])[ \\t]*+" + INTERNAL_ENUM_TOKEN + ")*+[ \\t]*+[）)]");
    private static final Pattern SINGLE_INTERNAL_ENUM_PAREN = Pattern.compile(
            "^[（(][ \\t]*+(" + INTERNAL_ENUM_TOKEN + ")[ \\t]*+[）)]$");

    static String sanitizeReaderCopy(String text, boolean english) {
        if (text == null || text.isBlank()) return "";
        String cleaned = text;
        if (INTERNAL_APP_HINT.matcher(cleaned).find()) {
            // 逐句剔除混入软件设置/计费说明的句子，保留合规法律正文
            String[] sentences = cleaned.split("(?<=[。！？.!?])\\s*");
            StringBuilder sb = new StringBuilder();
            for (String s : sentences) {
                if (s.isBlank() || INTERNAL_APP_HINT.matcher(s).find()) continue;
                if (sb.length() > 0 && english) sb.append(' ');
                sb.append(s.trim());
            }
            cleaned = sb.toString().trim();
        }
        // 清理模型偶发回显到读者正文的内部状态枚举与生硬直译（dev-board#2569）：
        // 仅当单枚举括号紧接在等价的肯定法律标签末尾时才去重；任何独立限定语或多枚举括号一律保留并转译为自然法律表述
        Matcher pm = LEAKED_INTERNAL_ENUM_PAREN.matcher(cleaned);
        if (pm.find()) {
            StringBuilder out = new StringBuilder(cleaned.length());
            int lastEnd = 0;
            do {
                out.append(cleaned, lastEnd, pm.start());
                int prefixStart = Math.max(0, pm.start() - 40);
                String prefix = cleaned.substring(prefixStart, pm.start());
                String group = pm.group();
                if (!isExactRedundantSingleEnumParenthetical(prefix, group)) {
                    String translated = translateInternalEnums(group, english);
                    if (english) {
                        translated = translated.replace(" OR ", " or ").replace(" AND ", " and ");
                    }
                    out.append(translated);
                }
                lastEnd = pm.end();
            } while (pm.find());
            out.append(cleaned, lastEnd, cleaned.length());
            cleaned = out.toString();
        }
        cleaned = translateInternalEnums(cleaned, english);
        if (!english) {
            cleaned = cleaned
                    .replace("琥珀项", "黄旗项")
                    .replace("琥珀旗", "黄旗")
                    .replace("琥珀色风险", "中风险黄旗");
        }
        return normalizeSpacesLinear(cleaned, english);
    }

    private static String translateInternalEnums(String text, boolean english) {
        return text
                .replace("AI_DRAFT_UNVERIFIED", english ? "preliminary AI draft" : "初筛未复核草稿")
                .replace("LAWYER_CONFIRMED", english ? "lawyer-confirmed" : "律师已确认")
                .replace("LAWYER_EDITED", english ? "lawyer-edited" : "律师已修改")
                .replace("STALE_UNVERIFIED", english ? "stale and pending re-verification" : "已过期待重跑")
                .replace("CONFIRMATION_INVALIDATED", english ? "pending re-confirmation" : "待重新确认")
                .replace("RED_FLAG", english ? "red flag" : "高风险红旗")
                .replace("AMBER_FLAG", english ? "amber flag" : "中风险黄旗")
                .replace("GREEN_FLAG", english ? "low risk" : "低风险绿旗")
                .replace("NEEDS_CHECK", english ? "needs review" : "需核对")
                .replace("needs_review_risk_language", english ? "unrated risk-language item" : "含风险表述待复核项");
    }

    private static boolean isExactRedundantSingleEnumParenthetical(String prefix, String parenGroup) {
        Matcher single = SINGLE_INTERNAL_ENUM_PAREN.matcher(parenGroup);
        if (!single.matches()) {
            return false;
        }
        String trimmed = prefix.stripTrailing().toLowerCase(Locale.ROOT);
        String tok = single.group(1);
        return switch (tok) {
            case "LAWYER_CONFIRMED" -> endsWithAny(trimmed, "律师已确认", "已确认", "并确认", "lawyer-confirmed");
            case "LAWYER_EDITED" -> endsWithAny(trimmed, "律师已修改", "律师修改", "律师已编辑", "律师编辑", "lawyer-edited");
            case "AI_DRAFT_UNVERIFIED" -> endsWithAny(trimmed, "初筛未复核草稿", "未复核草稿", "preliminary ai draft");
            case "STALE_UNVERIFIED" -> endsWithAny(trimmed, "已过期待重跑", "stale and pending re-verification");
            case "CONFIRMATION_INVALIDATED" -> endsWithAny(trimmed, "待重新确认", "确认已失效", "pending re-confirmation");
            case "RED_FLAG" -> endsWithAny(trimmed, "高风险红旗", "红旗", "red flag", "red flags");
            case "AMBER_FLAG" -> endsWithAny(trimmed, "中风险黄旗", "黄旗", "amber flag", "amber flags");
            case "GREEN_FLAG" -> endsWithAny(trimmed, "低风险绿旗", "绿旗", "green flag", "green flags", "low risk");
            case "NEEDS_CHECK" -> endsWithAny(trimmed, "需核对", "needs review", "needs check");
            case "needs_review_risk_language" -> endsWithAny(trimmed, "含风险表述待复核项", "unrated risk-language item");
            default -> false;
        };
    }

    private static boolean endsWithAny(String text, String... suffixes) {
        for (String suffix : suffixes) {
            if (text.endsWith(suffix)) return true;
        }
        return false;
    }

    private static String normalizeSpacesLinear(String s, boolean english) {
        int n = s.length();
        StringBuilder sb = new StringBuilder(n);
        int i = 0;
        while (i < n && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        while (i < n) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t') {
                int j = i + 1;
                while (j < n && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) j++;
                if (j >= n) break; // trailing horizontal whitespace
                char next = s.charAt(j);
                boolean beforePunct = isSpaceStripPunct(next);
                boolean betweenCjk = !english && sb.length() > 0 && isCjk(sb.charAt(sb.length() - 1)) && isCjk(next);
                if (!beforePunct && !betweenCjk) {
                    sb.append(' ');
                }
                i = j;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString().trim();
    }

    private static boolean isSpaceStripPunct(char c) {
        return c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?'
                || c == '。' || c == '，' || c == '；' || c == '：' || c == '！' || c == '？';
    }

    private static boolean isCjk(char c) {
        return c >= '\u4E00' && c <= '\u9FFF';
    }

    private static String failureReasonDisplay(String cls, String status, boolean english) {
        return switch (cls == null ? "" : cls) {
            case "no_text_layer", "ocr_not_allowed" -> english
                    ? "Image-based scan without an extractable text layer; not reviewed and requires separate manual review or a searchable copy."
                    : "无可选中文字层的扫描件，尚未完成文字识别与审阅，需另行人工审阅原件或补充可检索版本。";
            case "encrypted" -> english ? "Password-protected or encrypted file; not reviewed." : "文件受密码保护或已加密，未能审阅。";
            case "corrupt" -> english ? "File appears damaged or cannot be parsed; not reviewed." : "文件损坏或无法解析，未能审阅。";
            case "empty" -> english ? "File contains no extractable text; not reviewed." : "文件内容为空，未能审阅。";
            case "unsupported" -> english ? "Unsupported file format; requires separate manual review." : "该文件格式未纳入自动提取范围，需另行人工审阅。";
            case "too_large" -> english ? "Document exceeded single-file text extraction limit; only partially reviewed." : "文档篇幅超出单文件提取上限，仅完成部分审阅，剩余部分需另行补查。";
            case "model_error", "timeout" -> english ? "Automated review was interrupted; file not reviewed and requires follow-up." : "自动提取过程发生中断，该文件尚未审阅，需安排补查。";
            case "missing" -> english ? "File was removed or missing from the data room; not reviewed." : "文件已从资料库移除或缺失，未能审阅。";
            default -> "partial".equals(status)
                    ? (english ? "Only part of the document was reviewed; remaining text requires follow-up." : "仅完成部分内容审阅，剩余部分需另行核查。")
                    : (english ? "Not yet reviewed; excluded from current findings." : "尚未纳入审阅提取，未计入当前结论。");
        };
    }

    private static String chineseNumeral(int n) {
        String[] digits = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        if (n >= 0 && n <= 10) return digits[n];
        if (n < 20) return "十" + digits[n - 10];
        if (n < 100) {
            int tens = n / 10;
            int ones = n % 10;
            return digits[tens] + "十" + (ones == 0 ? "" : digits[ones]);
        }
        return String.valueOf(n);
    }

    private static boolean isEnglish(String lang) {
        return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("en");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("[\\r\\n]+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
