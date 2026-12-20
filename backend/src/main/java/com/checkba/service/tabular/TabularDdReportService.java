// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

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

/**
 * 一键生成 Word 法律尽调报告（Red-Flag DD Report，dev-board#2557）。
 *
 * <p>直接基于审阅表的权威结果（律师已修改/已确认优先 + 风险旗标 + 原文逐字引文 + 未读文件审计），
 * 生成符合 {@code rules/writing.md} 排版标准的 {@code .docx} 报告，并直接落盘保存到项目文件夹（默认「尽调报告/」），
 * 供律师立即在 AI WorkDeck Word 编辑器中打开审定。
 */
@Service
@Slf4j
public class TabularDdReportService {

    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");
    private static final DateTimeFormatter DATE_ZH = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    private static final DateTimeFormatter DATE_EN = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final TabularTableReaderService reader;
    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final ChatModelFactory chatModelFactory;
    private final TokenUsageService tokenUsageService;
    private EditorBridgeService editorBridgeService;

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
            boolean includeAiSummary
    ) {}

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
        String aiNarrative = opts.includeAiSummary()
                ? synthesizeExecutiveNarrative(userId, projectId, snap, scopedRows, english)
                : "";

        TabularDdReportDocxBuilder.ReportDocument docModel = composeReportDocument(snap, scopedRows, opts, aiNarrative, english);
        byte[] docxBytes;
        try {
            docxBytes = TabularDdReportDocxBuilder.build(docModel);
        } catch (Exception e) {
            throw PluginBridgeException.invalid(LangText.of("生成 Word 报告失败：" + e.getMessage(),
                    "Failed to build Word report: " + e.getMessage()));
        }

        String folderName = resolveSafeFolderName(opts.folderPath(), english);
        Long folderId = ensureFolder(projectId, folderName, userId);
        String fileName = resolveSafeFileName(opts.fileName(), snap.tableName(), opts.scope(), english);

        ProjectFile created = projectFileService.createFileWithContent(
                projectId, folderId, fileName, "docx", userId,
                ProjectFileService.ConflictPolicy.RENAME, docxBytes, null);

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

        if (english) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "Report Date: %s. Source Review Table: %s. Scope: %s (%d files included out of %d active files in table).",
                    dateStr, snap.tableName(), scopeLabel, scopedRows.size(), cov.totalActiveFiles())));
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "Coverage Audit: %d files were fully read, %d files were partially read, %d files were unreadable/failed/missing, and %d files have not yet been read. Lawyer verification progress stands at %d/%d cells (%d%%; %d confirmed, %d manually edited). Risk flags identified: %d red-flag cells across %d files, %d amber-flag cells across %d files, and %d cells marked needs-check.",
                    cov.readableFiles(), cov.partialFiles(), unreadableTotal, cov.queuedFiles(),
                    verifiedCells, cov.totalCells(), verifiedPct, cov.confirmedCells(), cov.editedCells(),
                    cov.redFlagCells(), cov.redFlagFiles(), cov.amberFlagCells(), cov.amberFlagFiles(), cov.needsCheckCells())));
        } else {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "报告日期：%s；数据来源：审阅表《%s》；本次报告范围：%s（共纳入 %d 份文件，审阅表活跃文件总计 %d 份，涵盖 %d 项核查维度）。",
                    dateStr, snap.tableName(), scopeLabel, scopedRows.size(), cov.totalActiveFiles(), snap.columns().size())));
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(String.format(Locale.ROOT,
                    "核查覆盖情况：全表共 %d 份文件已完整读取，%d 份文件为部分读取，%d 份文件存在不可读、读取失败或文件缺失情形，另有 %d 份文件尚未读取。律师人工复核进度为 %d/%d 格（%d%%，其中已确认 %d 格、已手动修改 %d 格）。风险标记统计：高风险红旗 %d 格（涉及 %d 份文件），中风险黄旗 %d 格（涉及 %d 份文件），待重点核对 %d 格。",
                    cov.readableFiles(), cov.partialFiles(), unreadableTotal, cov.queuedFiles(),
                    verifiedCells, cov.totalCells(), verifiedPct, cov.confirmedCells(), cov.editedCells(),
                    cov.redFlagCells(), cov.redFlagFiles(), cov.amberFlagCells(), cov.amberFlagFiles(), cov.needsCheckCells())));
        }

        if (aiNarrative != null && !aiNarrative.isBlank()) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(aiNarrative));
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
                    "Partial: " + cov.partialFiles() + ", Unreadable/Failed: " + unreadableTotal + ", Pending: " + cov.queuedFiles()));
            kpiRows.add(List.of("Red-Flag Cells", String.valueOf(cov.redFlagCells()),
                    "Across " + cov.redFlagFiles() + " files"));
            kpiRows.add(List.of("Amber-Flag Cells", String.valueOf(cov.amberFlagCells()),
                    "Across " + cov.amberFlagFiles() + " files"));
            kpiRows.add(List.of("Lawyer Verified Cells", String.valueOf(verifiedCells),
                    cov.confirmedCells() + " confirmed, " + cov.editedCells() + " edited (" + verifiedPct + "%)"));
            kpiRows.add(List.of("Needs-Check Cells", String.valueOf(cov.needsCheckCells()),
                    "Requires lawyer verification against source text"));
        } else {
            kpiRows.add(List.of("审阅表活跃文件数", String.valueOf(cov.totalActiveFiles()), "本次报告纳入 " + scopedRows.size() + " 份"));
            kpiRows.add(List.of("已完整读取文件数", String.valueOf(cov.readableFiles()),
                    "部分读取 " + cov.partialFiles() + " 份，不可读/失败 " + unreadableTotal + " 份，未读 " + cov.queuedFiles() + " 份"));
            kpiRows.add(List.of("高风险红旗项", String.valueOf(cov.redFlagCells()), "涉及 " + cov.redFlagFiles() + " 份文件"));
            kpiRows.add(List.of("中风险黄旗项", String.valueOf(cov.amberFlagCells()), "涉及 " + cov.amberFlagFiles() + " 份文件"));
            kpiRows.add(List.of("律师已复核格数", String.valueOf(verifiedCells),
                    "已确认 " + cov.confirmedCells() + " 格，已手动修改 " + cov.editedCells() + " 格（" + verifiedPct + "%）"));
            kpiRows.add(List.of("待重点核对格数", String.valueOf(cov.needsCheckCells()), "需结合原文进一步复核"));
        }
        blocks.add(new TabularDdReportDocxBuilder.TableBlock(kpiHeaders, kpiRows, List.of(26, 12, 62)));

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
            // 为保证 A4 纵向可读性，每张汇总表最多展示 4 个问题列，超过自动拆分分表
            int colsPerTable = 4;
            List<TabularTableSnapshot.ColumnDef> cols = snap.columns();
            for (int start = 0; start < Math.max(1, cols.size()); start += colsPerTable) {
                int end = Math.min(cols.size(), start + colsPerTable);
                List<TabularTableSnapshot.ColumnDef> slice = cols.subList(start, end);
                if (cols.size() > colsPerTable) {
                    String partTitle = english
                            ? String.format(Locale.ROOT, "Summary Table (Part %d: Columns %d–%d)", (start / colsPerTable) + 1, start + 1, end)
                            : String.format(Locale.ROOT, "审阅汇总表（第 %d 部分：第 %d–%d 项核查维度）", (start / colsPerTable) + 1, start + 1, end);
                    blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(partTitle));
                }

                List<String> headers = new ArrayList<>();
                headers.add(english ? "Contract / File" : "文件名称");
                headers.add(english ? "Risk" : "风险等级");
                List<Integer> relW = new ArrayList<>();
                relW.add(23);
                relW.add(13);
                int eachColW = Math.max(12, 64 / Math.max(1, slice.size()));
                for (TabularTableSnapshot.ColumnDef c : slice) {
                    headers.add(c.title());
                    relW.add(eachColW);
                }

                List<List<String>> tableRows = new ArrayList<>();
                List<String> rowShades = new ArrayList<>();
                for (TabularTableSnapshot.RowEntry row : scopedRows) {
                    String rowRisk = highestRiskForRow(snap, row);
                    List<String> line = new ArrayList<>();
                    line.add(row.folder().isEmpty() ? row.fileName() : row.fileName() + "（" + row.folder() + "）");
                    line.add(flagLabel(rowRisk, english));
                    for (TabularTableSnapshot.ColumnDef col : slice) {
                        if (row.isUnreadableOrFailed()) {
                            line.add(fileStatusDisplay(row.fileStatus(), row.failureClass(), english));
                        } else {
                            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                            line.add(formatMatrixCell(ec, english));
                        }
                    }
                    tableRows.add(line);
                    if ("red".equals(rowRisk)) rowShades.add("FAF0EE");
                    else if ("amber".equals(rowRisk)) rowShades.add("F8F1E2");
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
                            "The following %d files were not fully read (scans without OCR, encrypted/corrupt/empty files, partial reads, or not yet run). Partner sign-off should account for these scope limitations:",
                            gaps.size())
                            : String.format(Locale.ROOT,
                            "以下共 %d 份文件未完成完整读取（含未开启 OCR 识别的扫描件、加密/损坏/空文件、仅部分读取或尚未运行的文件），提请项目合伙人及主办律师在签署意见前予以关注并安排补查：",
                            gaps.size())));
            List<String> appHead = english
                    ? List.of("File Name", "Folder", "Status", "Reason / Notes")
                    : List.of("文件名称", "所在目录", "读取状态", "具体原因与说明");
            List<List<String>> appRows = new ArrayList<>();
            for (TabularTableSnapshot.UnreadableFile u : gaps) {
                String reason = !u.failureDetail().isEmpty()
                        ? u.failureDetail()
                        : failureReasonDisplay(u.failureClass(), u.status(), english);
                appRows.add(List.of(
                        u.fileName(),
                        u.folder().isEmpty() ? (english ? "Root" : "根目录") : u.folder(),
                        fileStatusDisplay(u.status(), u.failureClass(), english),
                        reason
                ));
            }
            blocks.add(new TabularDdReportDocxBuilder.TableBlock(appHead, appRows, List.of(28, 20, 16, 36)));
        }

        // Needs-check cells table (if any)
        List<List<String>> checkRows = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry row : scopedRows) {
            if (row.isUnreadableOrFailed()) continue;
            for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
                TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
                if (ec != null && "check".equals(ec.reviewCategory())) {
                    checkRows.add(List.of(
                            row.fileName(),
                            col.title(),
                            ec.effectiveValue().isEmpty() ? "—" : truncate(ec.effectiveValue(), 80),
                            ec.reason().isEmpty() ? (english ? "Requires source verification" : "需结合原文核对") : truncate(ec.reason(), 120)
                    ));
                }
            }
        }
        if (!checkRows.isEmpty()) {
            blocks.add(new TabularDdReportDocxBuilder.ParagraphBlock(
                    english ? String.format(Locale.ROOT, "Cells Marked Needs-Check (%d items requiring lawyer verification):", checkRows.size())
                            : String.format(Locale.ROOT, "另有 %d 个单元格标为「需核对」，建议律师逐项核验原文：", checkRows.size())));
            List<String> chHead = english
                    ? List.of("File Name", "Review Topic", "Current Value", "Verification Note")
                    : List.of("文件名称", "核查维度", "当前结论", "待核对说明");
            blocks.add(new TabularDdReportDocxBuilder.TableBlock(chHead, checkRows, List.of(26, 18, 20, 36)));
        }

        return new TabularDdReportDocxBuilder.ReportDocument(title, english, blocks);
    }

    private record FindingItem(
            TabularTableSnapshot.RowEntry row,
            TabularTableSnapshot.ColumnDef col,
            TabularTableSnapshot.EffectiveCell cell,
            int priority
    ) {}

    private List<FindingItem> collectFindingsForColumn(TabularTableSnapshot snap,
                                                       List<TabularTableSnapshot.RowEntry> scopedRows,
                                                       TabularTableSnapshot.ColumnDef col,
                                                       String scope) {
        List<FindingItem> items = new ArrayList<>();
        for (TabularTableSnapshot.RowEntry row : scopedRows) {
            if (row.isUnreadableOrFailed()) continue;
            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
            if (ec == null) continue;
            int prio = findingPriority(ec, scope);
            if (prio <= 0) continue;
            items.add(new FindingItem(row, col, ec, prio));
        }
        items.sort((a, b) -> Integer.compare(b.priority(), a.priority()));
        return items;
    }

    private static int findingPriority(TabularTableSnapshot.EffectiveCell ec, String scope) {
        if ("red".equals(ec.flag())) return 100;
        if ("amber".equals(ec.flag())) return 80;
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
        }
        if (ec.lawyerEdited()) {
            sb.append(english ? " [Lawyer Edited]" : " [律师已修改]");
        } else if (ec.lawyerConfirmed()) {
            sb.append(english ? " [Confirmed]" : " [律师已确认]");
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
            String loc = formatQuoteLocation(q, english);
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

    private static String formatQuoteLocation(TabularTableSnapshot.QuoteRef q, boolean english) {
        if (q == null) return "";
        if (q.page() != null && q.page() > 0) {
            return english ? "Page " + q.page() : "第 " + q.page() + " 页";
        }
        if (q.clauseLabel() != null && !q.clauseLabel().isBlank()) return q.clauseLabel();
        return "";
    }

    private static String formatMatrixCell(TabularTableSnapshot.EffectiveCell ec, boolean english) {
        if (ec == null) return "—";
        String val = ec.effectiveValue().isEmpty() ? "—" : truncate(ec.effectiveValue(), 90);
        List<String> tags = new ArrayList<>();
        if (ec.hasRiskFlag()) tags.add(flagLabel(ec.flag(), english));
        if (ec.lawyerEdited()) tags.add(english ? "Edited" : "已改");
        else if (ec.lawyerConfirmed()) tags.add(english ? "Verified" : "已确认");
        else if ("check".equals(ec.reviewCategory())) tags.add(english ? "Check" : "需核对");
        return tags.isEmpty() ? val : val + " [" + String.join("/", tags) + "]";
    }

    private static String highestRiskForRow(TabularTableSnapshot snap, TabularTableSnapshot.RowEntry row) {
        String best = "none";
        for (TabularTableSnapshot.ColumnDef col : snap.columns()) {
            TabularTableSnapshot.EffectiveCell ec = snap.cell(row.fileId(), col.id());
            if (ec == null) continue;
            if ("red".equals(ec.flag())) return "red";
            if ("amber".equals(ec.flag())) best = "amber";
            else if ("green".equals(ec.flag()) && "none".equals(best)) best = "green";
        }
        return best;
    }

    private String synthesizeExecutiveNarrative(Long userId, Long projectId, TabularTableSnapshot snap,
                                                List<TabularTableSnapshot.RowEntry> scopedRows, boolean english) {
        if (chatModelFactory == null || scopedRows.isEmpty()) return "";
        try {
            ChatLanguageModel model = PlatformAiUserScope.call(userId, () -> {
                ChatLanguageModel aux = chatModelFactory.getAuxChatModel();
                return aux != null ? aux : chatModelFactory.getChatModel(null);
            });
            if (model == null) return "";

            StringBuilder facts = new StringBuilder();
            facts.append("Table: ").append(snap.tableName()).append("\n");
            facts.append("Coverage: ").append(snap.coverage().toMap()).append("\n");
            int listed = 0;
            for (TabularTableSnapshot.RowEntry r : scopedRows) {
                if (listed >= 30) break;
                for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
                    TabularTableSnapshot.EffectiveCell ec = snap.cell(r.fileId(), c.id());
                    if (ec == null) continue;
                    if ("red".equals(ec.flag()) || "amber".equals(ec.flag()) || ec.lawyerEdited()) {
                        facts.append("- ").append(r.fileName()).append(" | ").append(c.title())
                                .append(" | flag=").append(ec.flag())
                                .append(" | value=").append(truncate(ec.effectiveValue(), 120))
                                .append(" | note=").append(truncate(ec.flagReason().isEmpty() ? ec.reason() : ec.flagReason(), 120))
                                .append("\n");
                        listed++;
                        if (listed >= 30) break;
                    }
                }
            }
            if (listed == 0) return "";

            String sys = english
                    ? "Write a concise 2-paragraph executive legal due diligence summary in formal plain prose (NO markdown symbols like **, ##, bullets, or lists). Ground every statement strictly in the verified facts provided. Do not invent facts or file names."
                    : "用正式、克制、清晰的中文法律尽调书面语写 1–2 段执行摘要，概括主要红旗与重点风险及建议关注方向。严禁使用任何 Markdown 标记（如 **、##、- 列表符号），只输出纯自然段正文，严禁编造事实或文件名。";
            return PlatformAiUserScope.call(userId, () -> {
                Response<AiMessage> resp = model.generate(List.of(SystemMessage.from(sys), UserMessage.from(facts.toString())));
                if (tokenUsageService != null && resp != null && resp.tokenUsage() != null) {
                    try {
                        tokenUsageService.recordPlatformUsage(projectId, userId, "tabular-dd-report", resp.tokenUsage(), null);
                    } catch (Exception ignored) {}
                }
                return resp != null && resp.content() != null && resp.content().text() != null
                        ? TabularDdReportDocxBuilder.cleanPlainText(resp.content().text()) : "";
            });
        } catch (Exception e) {
            log.warn("Executive narrative synthesis skipped (using deterministic summary): {}", e.getMessage());
            return "";
        }
    }

    private List<TabularTableSnapshot.RowEntry> selectRows(TabularTableSnapshot snap, ReportOptions opts) {
        List<TabularTableSnapshot.RowEntry> active = snap.activeRows();
        if ("filtered".equals(opts.scope()) && opts.filteredFileIds() != null && !opts.filteredFileIds().isEmpty()) {
            Set<Long> set = new LinkedHashSet<>(opts.filteredFileIds());
            return active.stream().filter(r -> set.contains(r.fileId())).toList();
        }
        if ("red_flags".equals(opts.scope())) {
            return active.stream().filter(r -> {
                String risk = highestRiskForRow(snap, r);
                return "red".equals(risk) || "amber".equals(risk);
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
                raw.includeAiSummary());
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

    private static String flagLabel(String flag, boolean english) {
        return switch (flag == null ? "none" : flag) {
            case "red" -> english ? "Red Flag" : "高风险红旗";
            case "amber" -> english ? "Amber Flag" : "中风险黄旗";
            case "green" -> english ? "Green" : "低风险绿旗";
            default -> english ? "Normal" : "常规";
        };
    }

    private static String fileStatusDisplay(String status, String failureClass, boolean english) {
        return switch (status == null ? "" : status) {
            case "partial" -> english ? "Partial Read" : "部分读取";
            case "unreadable" -> "no_text_layer".equals(failureClass) || "ocr_not_allowed".equals(failureClass)
                    ? (english ? "Scan (No OCR)" : "扫描件未识别")
                    : (english ? "Unreadable" : "无法读取");
            case "failed" -> english ? "Read Failed" : "读取失败";
            case "missing" -> english ? "Missing File" : "文件缺失";
            case "queued" -> english ? "Not Yet Read" : "尚未读取";
            default -> english ? "Read" : "已读取";
        };
    }

    private static String failureReasonDisplay(String cls, String status, boolean english) {
        return switch (cls == null ? "" : cls) {
            case "no_text_layer", "ocr_not_allowed" -> english
                    ? "Scanned document without text layer; enable OCR in Settings and re-read."
                    : "无文字层扫描件，请在设置中开启扫描件识别（OCR）后重读。";
            case "encrypted" -> english ? "Password-protected or encrypted file." : "文件受密码保护或已加密。";
            case "corrupt" -> english ? "File appears damaged or cannot be parsed." : "文件损坏或无法解析。";
            case "empty" -> english ? "File contains no extractable text." : "文件内容为空。";
            case "unsupported" -> english ? "Unsupported file format." : "暂不支持读取该文件格式。";
            case "too_large" -> english ? "Document exceeded single-file text limit (partially read)." : "文档超过单文件字数上限，仅完成部分读取。";
            case "model_error", "timeout" -> english ? "Temporary AI timeout/error during extraction; retry recommended." : "抽取时出现临时超时或调用异常，建议重试。";
            case "missing" -> english ? "File was removed or moved outside the project." : "文件已从项目中删除或缺失。";
            default -> "partial".equals(status)
                    ? (english ? "Only part of the document was read." : "仅完成部分内容读取。")
                    : (english ? "Pending extraction run." : "尚未执行审阅提取。");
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
