// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.tabular.TabularAskService;
import com.checkba.service.tabular.TabularBatchEditService;
import com.checkba.service.tabular.TabularDdReportService;
import com.checkba.service.tabular.TabularTableReaderService;
import com.checkba.service.tabular.TabularTableSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目右侧 AI 助手直连「表格审阅」工具集（dev-board#2557）：
 * <ul>
 *   <li>{@code tabular_list_tables}：列出当前项目的所有审阅表及其覆盖度/风险旗标统计；</li>
 *   <li>{@code tabular_query_table}：按列/答案/风险旗标/核对状态/目录结构化检索与聚合，返回带标准格级引用标记的权威数据；</li>
 *   <li>{@code tabular_batch_preview}：预览自然语言批量标色或整列重分类的影响行数与跳过锁定格数（只读）；</li>
 *   <li>{@code tabular_batch_apply}：应用已预览的批量修改（默认不覆盖律师修改/锁定格，留存一键撤销快照）；</li>
 *   <li>{@code tabular_batch_undo}：按 batchId 一键撤销批量修改；</li>
 *   <li>{@code tabular_generate_dd_report}：一键生成符合中文法律文书排版标准的 Word 尽调报告并保存到项目。</li>
 * </ul>
 */
@Component
@Slf4j
public class TabularReviewTools implements AgentToolComponent {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TabularTableReaderService reader;
    private final TabularAskService askService;
    private final TabularBatchEditService batchService;
    private final TabularDdReportService reportService;
    private ProjectMemberService projectMemberService;

    public TabularReviewTools(TabularTableReaderService reader,
                              TabularAskService askService,
                              TabularBatchEditService batchService,
                              TabularDdReportService reportService) {
        this.reader = reader;
        this.askService = askService;
        this.batchService = batchService;
        this.reportService = reportService;
    }

    @Autowired(required = false)
    public void setProjectMemberService(ProjectMemberService projectMemberService) {
        this.projectMemberService = projectMemberService;
    }

    @Tool("列出当前项目中所有的表格审阅表，返回表 ID、名称、列定义、文件可读/未读统计与红黄绿风险旗标计数。")
    @ToolMeta(displayName = "查看审阅表清单", category = "tabular", access = ToolMeta.Access.READ)
    public String tabular_list_tables() {
        try {
            Long projectId = requireProject(false);
            if (projectId == null) return noProjectError();
            List<Map<String, Object>> tables = reader.listTables(TabularTableSnapshot.PLUGIN_ID, projectId);
            if (tables.isEmpty()) {
                return LangText.of("当前项目还没有创建任何表格审阅表。", "No tabular review tables exist in this project yet.");
            }
            return JSON.writeValueAsString(Map.of("tables", tables));
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("对当前项目的表格审阅表进行结构化查询、筛选与聚合统计（律师已修改和已确认结果优先，并如实报告未读/不可读文件数量）。"
            + "返回每格的标准可点击引用标记 [[cell:tableId:fileId:colId|文件名 · 列名]]；回答用户时请原样附带这些引用标记，不要自行编造 ID。")
    @ToolMeta(displayName = "查询审阅表数据", category = "tabular", access = ToolMeta.Access.READ)
    public String tabular_query_table(
            @P(value = "审阅表 ID 或名称；留空时自动选择当前项目最近更新的审阅表", required = false) String tableIdOrName,
            @P(value = "按列名或列 ID 聚焦过滤（可选）", required = false) String columnIdOrTitle,
            @P(value = "按答案或理由包含的关键词过滤（可选）", required = false) String valueContains,
            @P(value = "按风险旗标过滤：red / amber / green（可选）", required = false) String flag,
            @P(value = "按复核状态过滤：confirmed / edited / check / todo / none / stale / pending / nores（可选）", required = false) String reviewCategory,
            @P(value = "按所在文件夹名过滤（可选）", required = false) String folderContains,
            @P(value = "按文件名过滤（可选）", required = false) String fileNameContains,
            @P(value = "最多返回多少行（默认 50，最大 200）", required = false) Integer limit,
            @P(value = "分页偏移量（默认 0）", required = false) Integer offset) {
        try {
            Long projectId = requireProject(false);
            if (projectId == null) return noProjectError();
            TabularAskService.QueryFilter filter = new TabularAskService.QueryFilter(
                    columnIdOrTitle, valueContains, flag, reviewCategory, folderContains, fileNameContains,
                    true, limit == null ? 50 : limit, offset == null ? 0 : offset);
            Map<String, Object> res = askService.queryStructured(TabularTableSnapshot.PLUGIN_ID, projectId, tableIdOrName, filter);
            return JSON.writeValueAsString(res);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("预览针对审阅表的自然语言批量操作（批量标红/标黄/标绿、整列统一归类、或自然语言筛选）。本工具只读不写表，会返回 previewId、预计影响的行数/格数以及被保护跳过的律师已修改/锁定格数。")
    @ToolMeta(displayName = "预览批量操表", category = "tabular", access = ToolMeta.Access.READ)
    public String tabular_batch_preview(
            @P(value = "自然语言指令，例如「把所有需要对方同意才能控制权变更的合同标红」或「把控制权变更列统一归类为：需同意 / 仅通知 / 无限制 / 未约定」") String instruction,
            @P(value = "审阅表 ID 或名称（留空自动选最近审阅表）", required = false) String tableIdOrName,
            @P(value = "显式指定操作类型：flag / reclassify / filter（可选，留空自动识别）", required = false) String operation,
            @P(value = "显式指定目标列 ID（可选）", required = false) String colId,
            @P(value = "是否覆盖律师已手动修改/锁定的格子（默认 false，严禁未经用户明确确认设为 true）", required = false) Boolean overrideLocked) {
        try {
            Long projectId = requireProject(false);
            if (projectId == null) return noProjectError();
            Long userId = currentUserId();
            var doc = reader.resolveTable(TabularTableSnapshot.PLUGIN_ID, projectId, tableIdOrName);
            String lang = LangText.isEnglish() ? "en-US" : "zh-CN";
            TabularBatchEditService.PreviewResult res = batchService.previewNaturalLanguage(
                    TabularTableSnapshot.PLUGIN_ID, projectId, userId, doc.getId(),
                    instruction, operation, colId, Boolean.TRUE.equals(overrideLocked), lang);
            return JSON.writeValueAsString(res.toMap());
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("应用由 tabular_batch_preview 生成的批量操表方案。默认跳过所有律师已修改/已确认锁定格，并保存撤销快照（返回 batchId，可用 tabular_batch_undo 一键撤销）。")
    @ToolMeta(displayName = "执行批量操表", category = "tabular", access = ToolMeta.Access.WRITE)
    public String tabular_batch_apply(
            @P(value = "来自 tabular_batch_preview 返回的 previewId") String previewId,
            @P(value = "审阅表 ID 或名称（留空自动选最近审阅表）", required = false) String tableIdOrName,
            @P(value = "是否覆盖律师已手动修改/锁定的格子（默认 false，只有用户明确要求覆盖时才传 true）", required = false) Boolean overrideLocked) {
        try {
            Long projectId = requireProject(true);
            if (projectId == null) return noProjectError();
            Long userId = currentUserId();
            var doc = reader.resolveTable(TabularTableSnapshot.PLUGIN_ID, projectId, tableIdOrName);
            TabularBatchEditService.ApplyResult res = batchService.apply(
                    TabularTableSnapshot.PLUGIN_ID, projectId, userId, doc.getId(),
                    previewId, Boolean.TRUE.equals(overrideLocked));
            return JSON.writeValueAsString(res.toMap());
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("一键撤销一次已执行的审阅表批量标色或归类操作，将所有受影响的单元格无损恢复到操作前状态。")
    @ToolMeta(displayName = "撤销批量操表", category = "tabular", access = ToolMeta.Access.WRITE)
    public String tabular_batch_undo(
            @P(value = "来自 tabular_batch_apply 返回的 batchId") String batchId,
            @P(value = "审阅表 ID 或名称（留空自动选最近审阅表）", required = false) String tableIdOrName) {
        try {
            Long projectId = requireProject(true);
            if (projectId == null) return noProjectError();
            Long userId = currentUserId();
            var doc = reader.resolveTable(TabularTableSnapshot.PLUGIN_ID, projectId, tableIdOrName);
            TabularBatchEditService.UndoResult res = batchService.undo(
                    TabularTableSnapshot.PLUGIN_ID, projectId, userId, doc.getId(), batchId);
            return JSON.writeValueAsString(res.toMap());
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("基于审阅表一键生成规范的 Word 尽调报告，保存到项目文件夹并返回文件 ID。包含执行摘要、分主题风险与出处分析、结构化汇总表及未读/待核对文件附录。")
    @ToolMeta(displayName = "生成 Word 尽调报告", category = "tabular", access = ToolMeta.Access.WRITE,
            fileEffect = "ADDED", refreshFiles = true)
    public String tabular_generate_dd_report(
            @P(value = "审阅表 ID 或名称（留空自动选最近审阅表）", required = false) String tableIdOrName,
            @P(value = "报告范围：all（全表）/ red_flags（仅红旗与黄旗高风险项）/ filtered（指定 fileIds）；默认 all", required = false) String scope,
            @P(value = "报告语言：zh-CN（中文）/ en-US（英文）；默认跟随界面语言", required = false) String language,
            @P(value = "保存到的项目子目录名（默认「尽调报告」或「DD Reports」）", required = false) String folderPath,
            @P(value = "自定义输出文件名（可选，自动补 .docx 后缀）", required = false) String fileName,
            @P(value = "当 scope=filtered 时指定纳入的文件 ID 列表，逗号分隔（可选）", required = false) String filteredFileIds) {
        try {
            Long projectId = requireProject(true);
            if (projectId == null) return noProjectError();
            Long userId = currentUserId();
            var doc = reader.resolveTable(TabularTableSnapshot.PLUGIN_ID, projectId, tableIdOrName);
            String lang = (language == null || language.isBlank())
                    ? (LangText.isEnglish() ? "en-US" : "zh-CN") : language.trim();
            List<Long> ids = parseCsvLongs(filteredFileIds);
            TabularDdReportService.ReportOptions opts = new TabularDdReportService.ReportOptions(
                    scope == null || scope.isBlank() ? "all" : scope,
                    lang, ids, folderPath, fileName, true);
            TabularDdReportService.GeneratedReport report = reportService.generateAndSave(
                    TabularTableSnapshot.PLUGIN_ID, projectId, userId, doc.getId(), opts);
            Map<String, Object> out = new LinkedHashMap<>(report.toMap());
            out.put("status", "created");
            return JSON.writeValueAsString(out);
        } catch (Exception e) {
            return NewFileFailure.outOfSpace(e) ? NewFileFailure.error(e) : "Error: " + NewFileFailure.detail(e);
        }
    }

    private Long requireProject(boolean write) {
        String raw = ProjectContextHolder.getProjectId();
        if (raw == null || raw.isBlank()) return null;
        Long projectId;
        try {
            projectId = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
        Long userId = currentUserId();
        if (projectMemberService == null || userId == null) {
            throw new SecurityException(LangText.of("无法校验当前用户权限，已拒绝访问审阅表",
                    "Unable to verify user authorization; access to review tables denied"));
        }
        if (projectMemberService.isClient(projectId, userId)) {
            throw new SecurityException(LangText.of("客户角色无权访问内部审阅表", "Client role cannot access internal review tables"));
        }
        boolean allowed = write
                ? projectMemberService.hasWritePermission(projectId, userId)
                : projectMemberService.hasReadPermission(projectId, userId);
        if (!allowed) {
            throw new SecurityException(LangText.of("没有当前项目的访问权限", "No permission for the current project"));
        }
        return projectId;
    }

    private Long currentUserId() {
        ToolContext ctx = ToolContextHolder.get();
        if (ctx != null && ctx.userId() != null) return ctx.userId();
        return null;
    }

    private static String noProjectError() {
        return LangText.of("Error: 当前没有打开的项目，无法访问表格审阅表。",
                "Error: No active project context; cannot access tabular review tables.");
    }

    private static List<Long> parseCsvLongs(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<Long> out = new ArrayList<>();
        for (String part : raw.split("[,;\\s]+")) {
            if (part.isBlank()) continue;
            try {
                out.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }
}
