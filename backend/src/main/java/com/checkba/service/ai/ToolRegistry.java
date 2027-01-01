// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.ai.tools.ToolMeta;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一工具注册与分发层（能力层核心）。
 *
 * 职责：
 * 1. 启动时扫描所有 {@link AgentToolComponent} Bean 中的 @Tool 方法并注册；
 * 2. 运行时按需注册插件工具（PluginService 加载的 JAR 工具），使插件真正可被 Agent 调用；
 * 3. 按工具名分发调用：反射绑定参数、注入 {@link ToolContext}（projectId 等以服务端上下文为准，
 *    防止 LLM 伪造跨项目 ID）、容错转换 LLM 生成的参数值；
 * 4. 暴露工具元数据（{@link ToolMeta}）供编排层做展示名与文件副作用处理；
 * 5. 按 {@code ctx.userId()} 重建平台通道身份作用域（{@link PlatformAiUserScope}）——
 *    工具分发跑在流式回调线程/子 Agent 线程上，请求线程的 ThreadLocal 不跟着走。
 *
 * 编排器（AgentOrchestrator）不再感知任何具体工具类——新增工具只需实现
 * AgentToolComponent 或作为插件放入 plugins/ 目录。
 */
@Service
@Slf4j
public class ToolRegistry {

    /** 强制从服务端上下文注入的参数名（LLM 传入值一律忽略） */
    private static final Set<String> SERVER_CONTEXT_PARAMS = Set.of("projectId", "conversationId", "userId");

    /** LLM 历史上使用过的参数别名（协议容错，保持向后兼容） */
    private static final Map<String, List<String>> ARG_ALIASES = Map.of(
            "fileName", List.of("name", "filename"),
            "markdownContent", List.of("markdown_content", "content"),
            "filePath", List.of("path"),
            "fileId", List.of("id"),
            // dev-board#466 真机实况：模型第一次就按 name/parentId 调 create_folder，
            // 被判缺参后重试才对上——整理文件的任务本来就卡在 30 步预算上，白烧两步
            "folderName", List.of("name", "folder_name"),
            "parentFolderId", List.of("parentId", "parent_folder_id", "parent_id")
    );

    /**
     * 旧编排器为部分工具提供的缺省参数值（行为保持；键为别名解析后的真实工具名）。
     *
     * <p><b>只许给「可选参数」代填，绝不许给必填参数代填。</b>
     * {@link #bindArguments} 的顺序是<b>先补缺省再转换</b>，所以这里填了值，方法里的
     * null 守卫就永远走不到——等于把一处已经写好的防护重新打开。
     *
     * <p>踩过的坑（dev-board 审计 A4）：这里曾给 {@code doc_get_paragraph.paragraphIndex}
     * 与 {@code doc_modify_paragraph.paragraphIndex} 设缺省值 1，而
     * {@code DocumentEditTools.rejectBadParagraphIndex} 正是为「模型漏传段落号」写的守卫。
     * 结果 doc_modify_paragraph 漏传 paragraphIndex 时不报错，而是对文档的**第 2 段**
     * （0 基 index=1）做一次模型从未主张过的整段替换，用户还很可能直接接受这条修订。
     * 两条已删；{@code doc_find_replace.replaceAll} 也一并搬回工具自身（口径不变：缺省替换全部），
     * 缺省值贴着工具描述放才不会两头漂。回归 {@code ToolRegistryLegacyDefaultsTest}。
     *
     * <p>还留在这里的三条都是真·可选参数：给不给都不会改错东西。
     */
    private static final Map<String, Object> LEGACY_DEFAULTS = Map.of(
            "doc_find_text.matchCase", Boolean.FALSE,
            "list_files.subPath", ".",
            "query_memory.type", "all"
    );

    /**
     * 工具名别名（旧 prompt / 老对话历史 / 模型惯性输出中出现过的名称映射到真实工具）。
     *
     * <p><b>现在是空表，并且应当一直是空表。</b>别名的代价是<b>静默改道</b>：模型以为自己调了 A，
     * 实际跑的是 B，而回喂给它的结果里没有任何一句说明发生过改写。
     *
     * <p>历史：Phase 2.5 灰度更名期间这里曾有 wps_* → doc_* 全量别名（since 0.4.x），
     * 约定 ≥0.6.0 后移除，已于 0.7.9 后清理。最后一条 {@code search_laws → search_web}
     * 于 dev-board#807（审计 A11）删除——它把「查法条」这个意图改道成了一次<b>公网搜索</b>，
     * 而仓里同时有 law_search / law_search_keyword / law_recognition / get_law_article 四个真法源工具。
     * 模型拿到的是网页摘要却当成法条原文引用，在法律场景里是直接的正确性风险，且全程零提示。
     * 现在它会收到 {@link #UNKNOWN_TOOL_HINTS} 里那句指路，下一轮自己改用 law_search。
     *
     * <p>要给模型容错「名字写错了」，正确的位置是这条 not-found 的指路文案，不是这张表。
     */
    public static final Map<String, String> TOOL_NAME_ALIASES = Map.of();

    /**
     * 未命中任何注册工具时的指路文案（工具名 → 该往哪儿去）。
     *
     * <p>与 {@link #TOOL_NAME_ALIASES} 的根本区别：别名<b>替模型做决定</b>且不告诉它，
     * 这里只是<b>把决定权还给模型并给足信息</b>——它下一轮改调对的工具，日志里也看得见
     * 它原本想调什么。代价只有一次 LLM 往返，换来的是模型不会把公网摘要当法条引用。
     *
     * <p>只收录模型按语义惯性最容易写错、且写错后果严重的名字。这不是同义词词典，
     * 别往里堆：每多一条就多一处「本该报错却被兜住」的地方。
     */
    private static final Map<String, String> UNKNOWN_TOOL_HINTS = Map.ofEntries(
            Map.entry("search_laws", "法规检索请用 law_search（语义检索法源；mode=keyword 按法规名+关键词）"
                    + "或 get_law_article（按条文号取北大法宝返回的条文）；"
                    + "search_web 是公网搜索，不是法源，其结果不得当作法条原文引用。"),
            Map.entry("search_law", "法规检索请用 law_search（语义检索法源；mode=keyword 按法规名+关键词）"
                    + "或 get_law_article（按条文号取北大法宝返回的条文）；"
                    + "search_web 是公网搜索，不是法源，其结果不得当作法条原文引用。"),
            // P7：qwen 在 gate-35 g10/g15 反复拼出这个假名（r083 cn 2 次、P7 矩阵 3 次），拿回裸 not-found 后
            // 还要再查两轮目录才找到真名
            Map.entry("list_project_files", "列项目文件与文件夹请用 doc_list_project_files"
                    + "（foldersOnly=true 只列文件夹，取 folderId）；按文件名找用 search_project_files。")
    );

    /** 未注册工具的统一反馈：有指路就带上，没有就保持原样那一句。 */
    public static String unknownToolMessage(String name) {
        // V4/V5 合并后删掉的旧名（V9）：明说改成了什么、新调用怎么写，模型下一轮自己改调
        String renamed = com.checkba.service.ai.tools.ToolShims.renamedMessage(name);
        if (renamed != null) return renamed;
        String hint = name == null ? null : UNKNOWN_TOOL_HINTS.get(name);
        return hint == null
                ? "Tool not found or arguments invalid."
                : "Error: 未知工具 '" + name + "'。" + hint;
    }

    /**
     * 英文工具展示名映射（与 frontend/src/utils/toolDisplayNames.js 的 en 列逐项对齐）。
     * 当 LangText.isEnglish() 为 true 时，RegisteredTool.displayName() 返回对应的英文展示名。
     */
    private static final Map<String, String> ENGLISH_TOOL_DISPLAY_NAMES = Map.ofEntries(
            Map.entry("doc_revisions", "Resolve revisions"),
            Map.entry("office_revisions", "Resolve revisions"),
            Map.entry("doc_update_comment", "Update comment"),
            Map.entry("office_update_comment", "Update comment"),
            Map.entry("office_excel_update_comment", "Update comment"),
            Map.entry("doc_table_insert", "Insert table rows/columns"),
            Map.entry("doc_table_delete", "Delete table rows/columns"),
            Map.entry("office_table_insert", "Insert table rows/columns"),
            Map.entry("office_table_delete", "Delete table rows/columns"),
            Map.entry("doc_insert_note", "Insert footnote/endnote"),
            Map.entry("office_insert_note", "Insert footnote/endnote"),
            Map.entry("doc_select", "Select or move cursor"),
            Map.entry("pdf_pages", "PDF page operations"),
            Map.entry("office_file", "Host file action"),
            Map.entry("pptx_outline", "PPT outline"),
            Map.entry("move_files", "Move files"),
            Map.entry("todo_write", "Update plan"),
            Map.entry("ask_user", "Ask the user"),
            Map.entry("update_project_info", "Update project info"),
            Map.entry("list_project_folders", "List folders"),
            Map.entry("task_create", "Create task"),
            Map.entry("create_assignment", "Set up standing instruction"),
            Map.entry("list_matters", "List matters"),
            Map.entry("list_matter_files", "List matter files"),
            Map.entry("read_matter_file", "Read matter file"),
            Map.entry("list_matter_tasks", "View matter schedule"),
            Map.entry("assistant_remember", "Remember"),
            Map.entry("assistant_forget", "Forget"),
            Map.entry("task_list", "List tasks"),
            Map.entry("task_update", "Update task"),
            Map.entry("deadline_compute", "Compute deadline"),
            Map.entry("search_web", "Web search"),
            Map.entry("browse_url", "Browse page"),
            Map.entry("qichacha_query", "Company registry lookup"),
            Map.entry("qichacha_ipr", "Company IP lookup"),
            Map.entry("qichacha_equity_penetration", "Equity penetration"),
            Map.entry("calculate", "Calculator"),
            Map.entry("tushare_query", "Financial data lookup"),
            Map.entry("law_search", "Search regulations"),
            Map.entry("case_search", "Search judicial cases"),
            Map.entry("courtlistener_verify_citation", "Verify US case citations"),
            Map.entry("courtlistener_search_cases", "Search US cases"),
            Map.entry("courtlistener_get_opinion", "Read US opinion"),
            Map.entry("law_search_keyword", "Keyword law search"),
            Map.entry("law_recognition", "Identify citations"),
            Map.entry("get_law_article", "Look up article"),
            Map.entry("search_project_files", "Search files"),
            Map.entry("search_project_content", "Search file contents"),
            Map.entry("review_files", "Review every file"),
            Map.entry("tabular_list_tables", "List review tables"),
            Map.entry("tabular_query_table", "Query review table"),
            Map.entry("tabular_batch_preview", "Preview batch table edit"),
            Map.entry("tabular_batch_apply", "Apply batch table edit"),
            Map.entry("tabular_batch_undo", "Undo batch table edit"),
            Map.entry("tabular_generate_dd_report", "Generate Word DD report"),
            Map.entry("read_file", "Read file"),
            Map.entry("extract_file_text", "Extract document text"),
            Map.entry("list_attached_files", "List turn attachments"),
            Map.entry("list_files", "List files"),
            Map.entry("list_contributed_templates", "List contributed templates"),
            Map.entry("create_file_from_template", "Create file from template"),
            Map.entry("write_file", "Write file"),
            Map.entry("write_docx", "Create Word doc"),
            Map.entry("generate_documents_batch", "Batch-generate Word docs"),
            Map.entry("docx_inspect_template", "Learn template style"),
            Map.entry("text_write_file", "Write text file"),
            Map.entry("text_find_replace", "Text find and replace"),
            Map.entry("capability_list", "List capabilities"),
            Map.entry("capability_install", "Install capability"),
            Map.entry("capability_apply", "Apply capability upgrade"),
            Map.entry("capability_select", "Switch capability"),
            Map.entry("plugin_dev_scaffold", "Scaffold plugin"),
            Map.entry("plugin_dev_install", "Install plugin locally"),
            Map.entry("create_folder", "Create folder"),
            Map.entry("rename_project_file", "Rename file"),
            Map.entry("move_project_file", "Move file"),
            Map.entry("move_files_batch", "Move files (batch)"),
            Map.entry("move_to_trash", "Move to recycle bin"),
            Map.entry("copy_files", "Copy files"),
            Map.entry("tag_list", "List tags"),
            Map.entry("tag_file", "Tag file"),
            Map.entry("tag_remove_from_file", "Untag file"),
            Map.entry("memory_list", "List memories"),
            Map.entry("memory_read", "Read memory"),
            Map.entry("memory_search", "Search memory"),
            Map.entry("memory_write", "Write memory"),
            Map.entry("memory_edit", "Edit memory"),
            Map.entry("memory_delete", "Delete memory"),
            Map.entry("save_memory", "Save memory"),
            Map.entry("query_memory", "Query memory"),
            Map.entry("vault_search", "Search Team Vault"),
            Map.entry("vault_read", "Read Team Vault note"),
            Map.entry("retrieve_evidence", "Retrieve evidence"),
            Map.entry("dispatch_subtask", "Delegate subtask"),
            Map.entry("list_tools", "Browse tool catalog"),
            Map.entry("use_skill", "Use a skill"),
            Map.entry("create_skill", "Create a skill"),
            Map.entry("run_python", "Run Python"),
            Map.entry("doc_list_project_files", "List project files"),
            Map.entry("doc_open_file", "Open document"),
            Map.entry("doc_start_stream", "Stream to document"),
            Map.entry("doc_get_document_text", "Read document text"),
            Map.entry("doc_get_clauses", "Map contract clauses"),
            Map.entry("doc_audit_structure", "Audit contract structure"),
            Map.entry("doc_review_full_text", "Review full text by section"),
            Map.entry("doc_get_outline", "Get outline"),
            Map.entry("doc_get_cursor_context", "Inspect cursor"),
            Map.entry("doc_get_paragraph", "Read paragraph"),
            Map.entry("doc_goto", "Move cursor"),
            Map.entry("doc_find_text", "Find in document"),
            Map.entry("doc_find_replace", "Find & replace"),
            Map.entry("doc_replace_selection", "Replace selection"),
            Map.entry("doc_insert_at_cursor", "Insert text"),
            Map.entry("doc_modify_paragraph", "Edit paragraph"),
            Map.entry("doc_insert_under_heading", "Insert under heading"),
            Map.entry("doc_export_pdf", "Export to PDF"),
            Map.entry("pdf_inspect_visual", "Inspect page design"),
            Map.entry("doc_view_pages", "View rendered pages"),
            Map.entry("doc_select_anchor", "Select anchor"),
            Map.entry("doc_select_paragraph", "Select paragraph"),
            Map.entry("doc_collapse_cursor", "Collapse cursor"),
            Map.entry("doc_replace_at_anchor", "Replace at anchor"),
            Map.entry("doc_delete_selection", "Delete selection"),
            Map.entry("doc_format_selection", "Format text"),
            Map.entry("doc_set_paragraph_format", "Format paragraph"),
            Map.entry("doc_set_numbering", "Set numbering"),
            Map.entry("doc_format_table", "Format table"),
            Map.entry("doc_insert_table", "Insert table"),
            Map.entry("doc_table_read", "Read table"),
            Map.entry("doc_table_set_cell", "Edit table cell"),
            Map.entry("doc_table_add_row", "Add table row"),
            Map.entry("doc_table_delete_row", "Delete table row"),
            Map.entry("doc_table_add_col", "Add table column"),
            Map.entry("doc_table_delete_col", "Delete table column"),
            Map.entry("doc_get_formatting", "Read formatting"),
            Map.entry("doc_apply_standard_format", "Apply standard format"),
            Map.entry("doc_apply_style_profile", "Apply style profile"),
            Map.entry("doc_insert_toc", "Insert table of contents"),
            Map.entry("doc_set_page_setup", "Page setup"),
            Map.entry("doc_undo", "Undo"),
            Map.entry("doc_redo", "Redo"),
            Map.entry("doc_add_comment", "Add comment"),
            Map.entry("doc_restore_checkpoint", "Restore snapshot"),
            Map.entry("version_status", "Check version status"),
            Map.entry("version_history", "View version history"),
            Map.entry("version_changes", "Inspect version changes"),
            Map.entry("version_commit", "Commit project changes"),
            Map.entry("version_pull", "Pull latest cloud version"),
            Map.entry("version_restore", "Restore historical version"),
            Map.entry("doc_get_comments", "View comments"),
            Map.entry("doc_reply_comment", "Reply to comment"),
            Map.entry("doc_resolve_comment", "Resolve comment"),
            Map.entry("doc_delete_comment", "Delete comment"),
            Map.entry("doc_list_revisions", "List revisions"),
            Map.entry("doc_accept_revision", "Accept revision"),
            Map.entry("doc_reject_revision", "Reject revision"),
            Map.entry("doc_accept_all_revisions", "Accept all revisions"),
            Map.entry("doc_reject_all_revisions", "Reject all revisions"),
            Map.entry("doc_edit_header_footer", "Edit header/footer"),
            Map.entry("doc_insert_break", "Insert break"),
            Map.entry("doc_insert_footnote", "Insert footnote"),
            Map.entry("doc_insert_endnote", "Insert endnote"),
            Map.entry("doc_set_hyperlink", "Set hyperlink"),
            Map.entry("doc_link_evidence", "Link evidence"),
            Map.entry("doc_list_evidence", "List evidence links"),
            Map.entry("dd_export", "Export due-diligence deliverable"),
            Map.entry("compare_docx_summary", "Compare documents"),
            Map.entry("compare_docx_redline", "Build comparison document"),
            Map.entry("web_verify_import", "Import web-verification archive"),
            Map.entry("evidence_verify", "Verify evidence"),
            Map.entry("casefile_crosscheck", "Cross-check against case file"),
            Map.entry("doc_insert_image", "Insert image"),
            Map.entry("doc_set_style", "Apply style"),
            Map.entry("sheet_get_overview", "Sheet overview"),
            Map.entry("sheet_read_range", "Read cells"),
            Map.entry("sheet_write_cells", "Write cells"),
            Map.entry("sheet_select_range", "Select cells"),
            Map.entry("sheet_format_cells", "Format cells"),
            Map.entry("sheet_set_borders", "Set cell borders"),
            Map.entry("sheet_set_row_col", "Set row/column size"),
            Map.entry("sheet_create_file", "Create spreadsheet"),
            Map.entry("sheet_manage_sheets", "Manage sheets"),
            Map.entry("sheet_edit_rows_cols", "Edit rows/columns"),
            Map.entry("sheet_merge_cells", "Merge cells"),
            Map.entry("sheet_sort_range", "Sort range"),
            Map.entry("sheet_set_autofilter", "Set autofilter"),
            Map.entry("sheet_freeze_panes", "Freeze panes"),
            Map.entry("sheet_conditional_format", "Conditional format"),
            Map.entry("sheet_add_comment", "Add cell comment"),
            Map.entry("sheet_get_comments", "Get cell comments"),
            Map.entry("sheet_delete_comment", "Delete cell comment"),
            Map.entry("sheet_set_data_validation", "Set data validation"),
            Map.entry("sheet_add_chart", "Add chart"),
            Map.entry("sheet_add_image", "Insert image into sheet"),
            Map.entry("sheet_search", "Search sheet"),
            Map.entry("sheet_find_replace", "Replace in sheet"),
            Map.entry("sheet_define_name", "Define named range"),
            Map.entry("sheet_protect_sheet", "Protect sheet"),
            Map.entry("sheet_group_rows_cols", "Group rows/columns"),
            Map.entry("sheet_add_pivot_table", "Add pivot table"),
            Map.entry("slide_create_file", "Create presentation"),
            Map.entry("slide_get_overview", "Slide overview"),
            Map.entry("slide_get_page", "Read slide details"),
            Map.entry("slide_read_notes", "Read notes"),
            Map.entry("slide_write_notes", "Write notes"),
            Map.entry("slide_goto", "Go to slide"),
            Map.entry("slide_set_shape_text", "Set shape text"),
            Map.entry("slide_replace_text", "Replace slide text"),
            Map.entry("slide_add_page", "Add slide"),
            Map.entry("slide_delete_page", "Delete slide"),
            Map.entry("slide_move_page", "Move slide"),
            Map.entry("slide_set_layout", "Set layout"),
            Map.entry("slide_add_text_box", "Add text box"),
            Map.entry("slide_add_shape", "Add shape"),
            Map.entry("slide_delete_shape", "Delete shape"),
            Map.entry("slide_set_shape_geometry", "Resize/move shape"),
            Map.entry("slide_format_text", "Format slide text"),
            Map.entry("slide_format_shape", "Format shape"),
            Map.entry("image_generate_asset", "Generate image asset"),
            Map.entry("image_get_generation", "Check image generation"),
            Map.entry("slide_add_image", "Insert slide image"),
            Map.entry("slide_format_chart", "Format native chart"),
            Map.entry("slide_add_chart", "Add native chart"),
            Map.entry("slide_set_transition", "Set slide transition"),
            Map.entry("slide_add_table", "Add table"),
            Map.entry("slide_table_read", "Read table"),
            Map.entry("slide_table_set_cell", "Set table cell"),
            Map.entry("slide_table_set_style", "Set table style"),
            Map.entry("slide_set_hyperlink", "Set hyperlink"),
            Map.entry("ref_list", "Find reference files"),
            Map.entry("ref_read", "Read reference file"),
            Map.entry("ref_edit", "Edit another document"),
            Map.entry("ref_open", "Open project file"),
            Map.entry("office_file_open", "Open project file copy"),
            Map.entry("office_file_create", "Create host file"),
            Map.entry("office_file_save", "Save host file"),
            Map.entry("office_file_export_pdf", "Export host PDF"),
            Map.entry("office_get_text", "Read document"),
            Map.entry("office_get_paragraphs", "Read document paragraphs"),
            Map.entry("office_get_outline", "Read document outline"),
            Map.entry("office_get_clauses", "Read document clauses"),
            Map.entry("office_replace_nth_match", "Replace numbered match"),
            Map.entry("office_audit_structure", "Audit document structure"),
            Map.entry("office_apply_style_profile", "Apply document style profile"),
            Map.entry("office_get_selection", "Read selection"),
            Map.entry("office_search", "Find in document"),
            Map.entry("office_replace_text", "Replace text"),
            Map.entry("office_replace_batch", "Batch replace"),
            Map.entry("office_pass_step", "Section-by-section pass"),
            Map.entry("office_insert_text", "Insert text"),
            Map.entry("office_add_comment", "Add comment"),
            Map.entry("office_format_text", "Format text"),
            Map.entry("office_set_paragraph_format", "Set paragraph format"),
            Map.entry("office_get_formatting", "Read formatting"),
            Map.entry("office_set_numbering", "Set list numbering"),
            Map.entry("office_format_table", "Format table"),
            Map.entry("office_apply_standard_format", "Apply standard format"),
            Map.entry("office_excel_get_range", "Read range"),
            Map.entry("office_excel_set_values", "Write range"),
            Map.entry("office_excel_search", "Find cells"),
            Map.entry("office_excel_replace", "Replace in cells"),
            Map.entry("office_excel_format_cells", "Format cells"),
            Map.entry("office_excel_set_borders", "Set borders"),
            Map.entry("office_excel_edit_rows_cols", "Edit rows/columns"),
            Map.entry("office_excel_merge_cells", "Merge cells"),
            Map.entry("office_excel_sort_range", "Sort range"),
            Map.entry("office_excel_manage_sheets", "Manage sheets"),
            Map.entry("office_excel_freeze_panes", "Freeze panes"),
            Map.entry("office_excel_set_formulas", "Set formulas"),
            Map.entry("office_excel_get_overview", "Read overview"),
            Map.entry("office_excel_select_range", "Select range"),
            Map.entry("office_excel_set_autofilter", "Set autofilter"),
            Map.entry("office_excel_conditional_format", "Conditional format"),
            Map.entry("office_ppt_set_shape_text", "Set shape text"),
            Map.entry("office_ppt_set_shape_geometry", "Set shape geometry"),
            Map.entry("office_ppt_format_shape", "Format shape"),
            Map.entry("office_ppt_goto", "Go to slide"),
            Map.entry("office_ppt_set_layout", "Set slide layout"),
            Map.entry("office_ppt_read_notes", "Read speaker notes"),
            Map.entry("office_ppt_write_notes", "Update speaker notes"),
            Map.entry("office_ppt_table_set_style", "Format slide table"),
            Map.entry("office_ppt_get_slides", "Read slides"),
            Map.entry("office_ppt_replace_text", "Replace slide text"),
            Map.entry("office_ppt_format_text", "Format slide text"),
            Map.entry("office_ppt_add_slide", "Add slide"),
            Map.entry("office_ppt_delete_slide", "Delete slide"),
            Map.entry("office_ppt_add_text_box", "Insert text box"),
            Map.entry("office_ppt_move_slide", "Move slide"),
            Map.entry("office_ppt_add_shape", "Insert shape"),
            Map.entry("office_ppt_add_image", "Insert slide image"),
            Map.entry("office_ppt_add_chart", "Insert slide chart"),
            Map.entry("office_ppt_format_chart", "Format slide chart"),
            Map.entry("office_ppt_set_transition", "Set slide transition"),
            Map.entry("office_ppt_get_slide_details", "Read slide details"),
            Map.entry("office_ppt_delete_shape", "Delete shape"),
            Map.entry("office_insert_table", "Insert table"),
            Map.entry("office_table_read", "Read table"),
            Map.entry("office_table_set_cell", "Edit table cell"),
            Map.entry("office_table_add_row", "Add table row"),
            Map.entry("office_table_delete_row", "Delete table row"),
            Map.entry("office_table_add_col", "Add table column"),
            Map.entry("office_table_delete_col", "Delete table column"),
            Map.entry("office_insert_break", "Insert break"),
            Map.entry("office_set_hyperlink", "Set hyperlink"),
            Map.entry("office_edit_header_footer", "Edit header/footer"),
            Map.entry("office_get_comments", "Read comments"),
            Map.entry("office_reply_comment", "Reply to comment"),
            Map.entry("office_resolve_comment", "Resolve comment"),
            Map.entry("office_delete_comment", "Delete comment"),
            Map.entry("office_insert_toc", "Insert table of contents"),
            Map.entry("office_set_page_setup", "Page setup"),
            Map.entry("office_get_revisions", "Read revisions"),
            Map.entry("office_accept_revision", "Accept revision"),
            Map.entry("office_reject_revision", "Reject revision"),
            Map.entry("office_insert_footnote", "Insert footnote"),
            Map.entry("office_insert_endnote", "Insert endnote"),
            Map.entry("office_insert_image", "Insert image"),
            Map.entry("office_apply_style", "Apply style"),
            Map.entry("office_manage_content_control", "Manage content control"),
            Map.entry("office_set_document_properties", "Set document properties"),
            Map.entry("office_excel_add_comment", "Add comment"),
            Map.entry("office_excel_get_comments", "Read comments"),
            Map.entry("office_excel_reply_comment", "Reply to comment"),
            Map.entry("office_excel_resolve_comment", "Resolve comment"),
            Map.entry("office_excel_delete_comment", "Delete comment"),
            Map.entry("office_excel_set_data_validation", "Set data validation"),
            Map.entry("office_excel_add_chart", "Add chart"),
            Map.entry("office_excel_define_name", "Manage named range"),
            Map.entry("office_excel_protect_sheet", "Protect sheet"),
            Map.entry("office_excel_group_rows_cols", "Group rows/columns"),
            Map.entry("office_excel_add_pivot_table", "Add pivot table"),
            Map.entry("office_ppt_add_table", "Add table"),
            Map.entry("office_ppt_table_read", "Read table"),
            Map.entry("office_ppt_table_set_cell", "Edit table cell"),
            Map.entry("office_ppt_set_hyperlink", "Set hyperlink"),
            Map.entry("pptx_check_service", "Check PPT service"),
            Map.entry("pptx_generate", "Generate slides"),
            Map.entry("pptx_generate_outline", "Outline slides"),
            Map.entry("pptx_refine_outline", "Refine outline"),
            Map.entry("pptx_get_project_pages", "Get slide pages"),
            Map.entry("pptx_export_editable", "Export editable slides"),
            Map.entry("pptx_inspect_format", "Inspect slide formatting"),
            Map.entry("pdf_inspect", "Inspect PDF"),
            Map.entry("pdf_highlight", "Highlight PDF text"),
            Map.entry("pdf_annotate", "Annotate PDF"),
            Map.entry("pdf_redact", "Redact PDF"),
            Map.entry("pdf_replace_text", "Replace PDF text"),
            Map.entry("pdf_to_word", "Convert PDF to Word"),
            Map.entry("pdf_merge", "Merge PDFs"),
            Map.entry("pdf_split", "Split PDF"),
            Map.entry("pdf_extract_pages", "Extract PDF pages"),
            Map.entry("pdf_delete_pages", "Delete PDF pages"),
            Map.entry("pdf_rotate_pages", "Rotate PDF pages"),
            Map.entry("pdf_add_page_numbers", "Add page numbers"),
            Map.entry("litigation_reference", "Read diagram standard"),
            Map.entry("litigation_checkpoint", "Confirm before drawing"),
            Map.entry("litigation_render", "Draw litigation diagram"),
            Map.entry("litigation_timeline_start", "Read timeline materials"),
            Map.entry("litigation_timeline_step", "Advance timeline pipeline"),
            Map.entry("litigation_timeline_render", "Draw case timeline"),
            Map.entry("meeting_list", "List meetings"),
            Map.entry("meeting_list_recordings", "List meeting recordings"),
            Map.entry("meeting_get_transcript", "Read meeting transcript"),
            Map.entry("tmeet_list_meetings", "List Tencent meetings"),
            Map.entry("tmeet_get_transcript", "Read Tencent meeting transcript"),
            Map.entry("baoqingtian_action", "Baoqingtian workspace"),
            Map.entry("dpia_workbench_action", "DPIA workbench action"),
            Map.entry("dpia_workbench_task", "DPIA workbench task"),
            Map.entry("tencent_meeting_action", "Tencent Meeting action")
    );

    /**
     * 一个已注册工具：宿主 Bean + 方法 + LLM 规格 + 产品元数据。
     */
    public record RegisteredTool(Object bean, Method method, ToolSpecification spec, ToolMeta meta, boolean fromPlugin) {

        /**
         * 兜底展示名。**用户实际看到的工具名不在这里**：过程卡按工具代号查前端的
         * `utils/toolDisplayNames.js`（工具元数据不随 SSE 下发，前端自备一份，
         * 完整性由 ToolDisplayNameCoverageTest 钉着）。这里的值只进 `<process name>`
         * 写入历史，以及前端解析不出工具代号时的回退。
         *
         * <p>回退串走 LangText 而不是硬写中文：同一条链路下游的 AgentOrchestrator
         * 早就是 {@code LangText.of("工具执行", "Tool execution")}，这里漏了就成了
         * 英文会话里唯一冒中文的那一处。
         */
        public String displayName() {
            if (spec != null && "list_attached_files".equals(spec.name())) {
                return com.checkba.service.ai.tools.AttachmentMessages.text("listAttachedFiles");
            }
            if (LangText.isEnglish()) {
                String toolName = spec != null ? spec.name() : (method != null ? method.getName() : null);
                if (toolName != null && !toolName.isBlank()) {
                    String en = ENGLISH_TOOL_DISPLAY_NAMES.get(toolName);
                    if (en != null && !en.isBlank()) {
                        return en;
                    }
                    if (meta != null && !meta.displayName().isEmpty()) {
                        return toolName.replace('_', ' ');
                    }
                }
                return "Tool execution";
            }
            if (meta != null && !meta.displayName().isEmpty()) {
                return meta.displayName();
            }
            return LangText.of("工具执行", "Tool execution");
        }
    }

    /**
     * 一次工具分发的结果。found=false 表示注册表中没有该工具。
     */
    /**
     * @param userNotice optional {@code context_notice} kind the chat shows the user in plain words,
     *                   independent of what the model says (only host-service results set it, and only
     *                   for kinds in {@link #USER_NOTICE_KINDS}).
     */
    public record ToolResult(String output, RegisteredTool tool, boolean found, String userNotice) {
        public ToolResult(String output, RegisteredTool tool, boolean found) { this(output, tool, found, null); }

        /**
         * 声明了 {@code fileEffect} 的工具，用它做返回值前缀表达
         * 「这一次执行成功，但什么都没改」。
         *
         * <p>{@code @ToolMeta.fileEffect} 是写死的常量，编排器只看 success()，
         * 于是一次「没找到、文件未改动」的查找替换也会发 file_change(MODIFIED)、
         * 写进会话的文件变更历史——用户被告知本轮改了这个文件，去找却找不到改动。
         * 有了这个前缀，副作用层能把「成功」与「改过」分开。
         */
        public static final String UNCHANGED_PREFIX = "未改动：";

        /** 本次执行是否真的动了文件。仅对声明了 fileEffect 的工具有意义。 */
        public boolean fileChanged() {
            return success() && !output.stripLeading().startsWith(UNCHANGED_PREFIX);
        }

        public boolean success() {
            if (!found || output == null) return false;
            String trimmed = output.stripLeading();
            if (trimmed.startsWith("Error")) return false;
            // 中文失败前缀与英文同等对待：MemoryTools / TagTools / TaskTools /
            // EvidenceTools / PptxTools 共 37 处失败返回写的是「错误：…」，它们**自认为在报错**，
            // 判据却只认英文 "Error"，于是全被判成 SUCCESS——过程卡给失败的调用打绿勾、
            // appendFailureNudge 把 consecutiveFailures 清零（连续失败纠正回路对这些工具
            // 永不触发，模型能对着同一个错误重试到步数上限）、埋点也记成功。
            // 只认**前缀**，不按包含匹配：合同正文里出现「失败」「错误」是家常便饭，
            // 把正常结果误判成失败比漏判更糟。
            if (trimmed.startsWith("错误")) return false;
            // 编辑器桥等工具的失败以 JSON 返回（如 {"error": "操作超时..."}）。
            // 此前只认 "Error" 前缀，这类失败被判成 SUCCESS：失败熔断计数被清零、
            // 前端显示绿勾、file_change 照发——模型一路"成功"空转到步数上限（F-09）。
            String compact = trimmed.replace(" ", "").replace("\t", "");
            return !compact.startsWith("{\"error\"");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.mcp.PluginMcpService pluginMcpService;
    private com.checkba.service.ai.mcp.UserMcpConnectionService userMcpService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUserMcpService(com.checkba.service.ai.mcp.UserMcpConnectionService service) { this.userMcpService = service; }


    public void setPluginMcpService(com.checkba.service.ai.mcp.PluginMcpService service) { this.pluginMcpService = service; }

    /** 声明式工具（manifest tools[].handler.type=service）的执行表；required=false 同 pluginHostFactory（手工 new 的测试不装配）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.plugin.HostServiceRegistry hostServices;

    void setHostServiceRegistry(com.checkba.service.plugin.HostServiceRegistry registry) { this.hostServices = registry; }

    /** 一条可用的声明式工具：所属插件 + manifest 条目 + 给模型的规格（模式同 PluginMcpService.Binding）。 */
    public record DeclaredToolBinding(String pluginId, PluginService.PluginToolInfo tool, ToolSpecification specification) {}

    /**
     * 当前可用的声明式工具：插件已启用、未撤销、未被宿主版本挡住，且 handler=service 且服务表认得。
     * handler=jar 走既有 JAR 路径；connection/view 在 PluginService 加载时已记日志，这里不注册。
     * 名字与内置工具冲突时内置优先。
     */
    public List<DeclaredToolBinding> declaredBindings() {
        List<DeclaredToolBinding> all = new ArrayList<>();
        for (PluginService.DeclaredTool declared : pluginService.getDeclaredTools()) {
            DeclaredToolBinding binding = bind(declared);
            if (binding != null) all.add(binding);
        }
        return all;
    }

    private DeclaredToolBinding bind(PluginService.DeclaredTool declared) {
        PluginService.PluginToolInfo tool = declared.tool();
        String pluginId = declared.pluginId();
        if (hostServices == null || !"service".equals(tool.handlerType()) || builtinTools.containsKey(tool.getName())
                || !pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) return null;
        // 权限升级待用户批准的定义：不下发、不投影、不执行（按对象判，执行用的就是这里返回的同一个对象）
        if (!pluginService.isToolDefinitionApproved(tool)) return null;
        try {
            return new DeclaredToolBinding(pluginId, tool, ToolSpecification.builder()
                    .name(tool.getName())
                    .description(pluginService.localize(pluginId, tool.getDescription()))
                    .parameters(declaredParameters(tool)).build());
        } catch (RuntimeException invalid) {
            log.warn("Declared tool {} of plugin {} skipped: {}", tool.getName(), pluginId, LogSafe.chars(invalid.getMessage()));
            return null;
        }
    }

    /**
     * 权限升级待用户批准的插件工具：只下发一个无参占位规格（不带新定义的入参与说明），
     * 模型若按用户要求去调，{@link #doExecute} 回「请用户到插件中心批准」的说明而不执行——
     * 否则模型只会看到工具消失，对用户说「没装这个插件」。不进 MCP 投影、不过确认闸。
     */
    private List<ToolSpecification> pendingApprovalStubs() {
        List<ToolSpecification> out = new ArrayList<>();
        for (var entry : pluginService.allPendingToolChanges().entrySet()) {
            String pluginId = entry.getKey();
            if (!pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) continue;
            for (PluginToolApprovals.Change c : entry.getValue()) {
                String name = c.name();
                if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{1,63}") || builtinTools.containsKey(name)
                        || pluginService.isAgentHidden(name)) continue;
                out.add(ToolSpecification.builder().name(name)
                        .description(LangText.of(
                                "【待用户批准】该插件工具的权限刚升高，用户在插件中心批准前不可用；调用只会返回待批准说明。",
                                "[Awaiting user approval] This plugin tool's privileges just increased; it is unavailable until the user approves it in Plugin Center. Calling it only returns that notice."))
                        .parameters(dev.langchain4j.model.chat.request.json.JsonObjectSchema.builder().build())
                        .build());
            }
        }
        return out;
    }

    /** userId/conversationId 由服务端注入，不向模型暴露；projectId 在 schema 里声明了才是「目标项目」参数。 */
    @SuppressWarnings("unchecked")
    private static dev.langchain4j.model.chat.request.json.JsonObjectSchema declaredParameters(PluginService.PluginToolInfo tool) {
        Map<String, Object> schema = tool.getInputSchema() == null
                ? Map.of("type", "object") : new java.util.LinkedHashMap<>(tool.getInputSchema());
        if (schema.get("properties") instanceof Map<?, ?> props) {
            Map<String, Object> kept = new java.util.LinkedHashMap<>((Map<String, Object>) props);
            kept.keySet().removeAll(Set.of("userId", "conversationId"));
            schema.put("properties", kept);
            if (schema.get("required") instanceof List<?> req) schema.put("required", req.stream().filter(kept::containsKey).toList());
        }
        return com.checkba.service.ai.mcp.PluginMcpSchema.object(schema);
    }

    /** 声明为 destructive，或绑定的服务操作本身是 destructive（如 calendar/delete）。 */
    private static boolean isDestructive(PluginService.PluginToolInfo tool) {
        if ("destructive".equals(tool.getAccess())) return true;
        var h = tool.getHandler();
        return com.checkba.service.plugin.HostServiceRegistry.spec(h.getService(), h.getOperation())
                .map(spec -> "destructive".equals(spec.access())).orElse(false);
    }

    /**
     * 分发前是否必须先让用户确认（C5 / P2-1）：内置工具 access=DESTRUCTIVE 或 {@code @ToolMeta(confirm=true)}；声明式插件工具 destructive
     * 或 {@code confirm:always}。{@code confirm:never} 对 destructive 无效。插件 JAR @Tool 与 MCP 不在此列。
     */
    public boolean requiresConfirmation(String name) {
        if (name == null) return false;
        name = dispatchName(name);
        RegisteredTool builtin = builtinTools.get(name);
        if (builtin != null) {
            return (builtin.meta() != null && builtin.meta().confirm())
                    || com.checkba.service.ai.capability.CapabilityCatalog.accessOf(name, builtin.meta())
                    == ToolMeta.Access.DESTRUCTIVE;
        }
        DeclaredToolBinding declared = declaredBinding(name);
        if (declared == null) return false;
        return isDestructive(declared.tool()) || "always".equals(declared.tool().getConfirm());
    }

    /**
     * 只读工具：PLAN 模式（计划待确认）下可见、可分发的只有这些（dev-board#1978）：内置工具 access=READ，
     * 或声明式插件工具生效档位为 read。插件 JAR @Tool 与 MCP 工具没有可信的只读声明，一律不算。
     */
    public boolean isReadOnlyTool(String name) {
        if (name == null) return false;
        name = dispatchName(name);
        RegisteredTool builtin = builtinTools.get(name);
        if (builtin != null) {
            return !builtin.fromPlugin() && com.checkba.service.ai.capability.CapabilityCatalog.accessOf(name, builtin.meta())
                    == ToolMeta.Access.READ;
        }
        return declaredReadToolNames().contains(name);
    }

    /**
     * 会改动或删除项目里既有文件的工具（dev-board#2531：用户说「不改文件」的轮次要拦的）：编辑器写入原语、
     * 内置工具 fileEffect=MODIFIED 或 access=DESTRUCTIVE；插件 JAR / MCP / 非只读的声明式插件工具说不清会不会改，按会改算。
     * 新建文件（ADDED）、记忆、事项、计划、子任务不算。
     */
    public boolean changesExistingFiles(String name) {
        if (name == null) return false;
        name = dispatchName(name);
        RegisteredTool builtin = builtinTools.get(name);
        // 内置工具按声明判（写入原语都带 fileEffect=MODIFIED，DocumentEditToolsToolMetaContractTest 钉着）；
        // 按名字推断会把 doc_review_full_text / doc_view_pages 这类只读的也算进去
        if (builtin != null) {
            if (builtin.fromPlugin()) return true;
            return com.checkba.service.ai.capability.CapabilityCatalog.accessOf(name, builtin.meta()) == ToolMeta.Access.DESTRUCTIVE
                    || (builtin.meta() != null && "MODIFIED".equals(builtin.meta().fileEffect()));
        }
        if (ClientCapabilityService.isDocumentWritingTool(name)) return true;
        return !declaredReadToolNames().contains(name);
    }

    DeclaredToolBinding declaredBinding(String name) {
        for (PluginService.DeclaredTool declared : pluginService.getDeclaredTools()) {
            if (Objects.equals(declared.tool().getName(), name)) {
                DeclaredToolBinding binding = bind(declared);
                if (binding != null) return binding;
            }
        }
        return null;
    }

    /** 对外 MCP 投影的候选（docs/plans/agent-app-control.md C7）：规格已摘掉服务端注入参数，needsProject 标明是否要调用方显式给 projectId。 */
    public record McpCandidate(ToolSpecification spec, ToolMeta.Access access, boolean needsProject) {}

    /** 这些前缀的工具依赖编辑器/Office 宿主会话，即使没声明 requiresHost 也不对外投影。 */
    private static final List<String> MCP_HOST_PREFIXES = List.of("doc_", "sheet_", "slide_", "office_", "ref_");

    /** 只对应应用内对话流程（向用户提问、工具目录、本轮附件），对外 Agent 没有可用语义，不投影。 */
    private static final Set<String> MCP_IN_APP_ONLY = Set.of("ask_user", "list_tools", "list_attached_files",
            "todo_write", "use_skill", "dispatch_subtask", "create_skill");

    /**
     * 首批对外投影的内置 write 工具（A10/P2-5）：都不是 destructive、不需确认卡（外部 Agent 答不了），
     * 且不碰文档正文（文档内容只走 propose_revision）。新增须同步 McpToolProjectionTest。
     */
    private static final Set<String> MCP_WRITE_ALLOWED = Set.of("task_create", "task_update", "tag_file", "create_folder");

    /**
     * 按量计费的外部服务工具（搜索/企查查/Tushare/北大法宝，即 {@code ExternalServiceProvider} 的 SEARCH/QICHACHA/TUSHARE/PKULAW）
     * 不对外投影：外部 Agent 可能循环调用、在用户看不见的地方花光积分。工具类上没有可读的「走付费网关」信号
     * （档位判定在各工具方法体内，经 ExternalServiceAvailability），所以这里是显式名单，新增此类工具须同步登记。
     */
    private static final Set<String> MCP_METERED_EXTERNAL = Set.of("search_web", "tushare_query",
            "law_search", "law_search_keyword", "law_recognition", "get_law_article", "case_search");
    private static final String MCP_METERED_PREFIX = "qichacha_";

    /**
     * 可投影到对外 MCP 的工具：内置工具只放 access=READ 且 requiresHost=NONE 且 offerToModel；
     * 声明式插件工具 read 缺省投影、write 须显式 {@code mcp:true}，{@code mcp:false} 一律不投；destructive 永不投影。
     * 此刻不可用的工具（{@link #unusableToolNames()}）与已停用插件的工具不在其中。插件 JAR 的 @Tool 不投影。
     */
    public List<McpCandidate> mcpCandidates() {
        List<McpCandidate> out = new ArrayList<>();
        Set<String> unusable = unusableToolNames();
        Map<AgentToolComponent, Boolean> availability = new java.util.IdentityHashMap<>();
        for (ToolSpecification spec : builtinSpecifications) {
            String name = spec.name();
            RegisteredTool registered = builtinTools.get(name);
            ToolMeta meta = registered.meta();
            boolean writeAllowed = MCP_WRITE_ALLOWED.contains(name) && !requiresConfirmation(name);
            if (unusable.contains(name) || MCP_IN_APP_ONLY.contains(name) || MCP_METERED_EXTERNAL.contains(name)
                    || name.startsWith(MCP_METERED_PREFIX)
                    || MCP_HOST_PREFIXES.stream().anyMatch(name::startsWith)
                    || (meta != null && meta.requiresHost() != ToolMeta.Host.NONE)
                    || (!writeAllowed && com.checkba.service.ai.capability.CapabilityCatalog.accessOf(name, meta) != ToolMeta.Access.READ)) continue;
            if (registered.bean() instanceof AgentToolComponent component
                    && !availability.computeIfAbsent(component, this::componentAvailable)) continue;
            boolean needsProject = registered.method() != null && java.util.Arrays.stream(registered.method().getParameters())
                    .anyMatch(p -> "projectId".equals(p.getName()));
            out.add(new McpCandidate(spec, writeAllowed ? ToolMeta.Access.WRITE : ToolMeta.Access.READ, needsProject));
        }
        for (DeclaredToolBinding b : declaredBindings()) {
            String name = b.specification().name();
            if (unusable.contains(name) || builtinTools.containsKey(name) || pluginService.isAgentHidden(name)) continue;
            // 外部 Agent 答不了确认卡：需要确认的工具（destructive / confirm:always）无论 mcp:true 都不投影
            if (requiresConfirmation(name)) continue;
            // 按生效档位（声明与绑定的服务操作取高者）：声明 read 却绑写操作的工具不能当只读工具投影
            ToolMeta.Access access = com.checkba.service.ai.capability.CapabilityCatalog.accessOfDeclared(name, PluginToolApprovals.effectiveAccess(b.tool()));
            Boolean mcp = b.tool().getMcp();
            boolean projected = access == ToolMeta.Access.READ ? !Boolean.FALSE.equals(mcp)
                    : access == ToolMeta.Access.WRITE && Boolean.TRUE.equals(mcp);
            if (!projected) continue;
            var params = b.specification().parameters();
            out.add(new McpCandidate(b.specification(), access,
                    params != null && params.properties() != null && params.properties().containsKey("projectId")));
        }
        return out;
    }

    /** 声明式 read 工具名：ASK 模式放行（与 AgentOrchestrator.ASK_READ_TOOLS 并集）。 */
    public Set<String> declaredReadToolNames() {
        Set<String> names = new java.util.HashSet<>();
        for (DeclaredToolBinding b : declaredBindings()) {
            if (com.checkba.service.ai.capability.CapabilityCatalog.accessOfDeclared(b.tool().getName(), PluginToolApprovals.effectiveAccess(b.tool()))
                    == ToolMeta.Access.READ) names.add(b.specification().name());
        }
        return names;
    }

    /** 启用中插件的声明式工具 keywords（含 handler=jar 条目，如 tencent_meeting_action），喂工具披露的 plugin-tools 预放回。 */
    public List<String> declaredToolKeywords() {
        List<String> words = new ArrayList<>();
        for (PluginService.DeclaredTool declared : pluginService.getDeclaredTools()) {
            if (declared.tool().getKeywords() != null && pluginService.isEnabled(declared.pluginId())) {
                words.addAll(declared.tool().getKeywords());
            }
        }
        return words;
    }

    /**
     * 启用插件的工具检索词（工具名 → manifest keywords + 插件名 + 插件 id），喂 {@code list_tools(query)}：
     * 用户说「律所管理插件」「应收账款」时模型去搜，命中的应是插件工具而不是空结果。含 handler=jar 的带 keywords 条目。
     */
    public Map<String, List<String>> declaredToolSearchTerms() {
        Map<String, List<String>> terms = new java.util.LinkedHashMap<>();
        for (PluginService.DeclaredTool declared : pluginService.getDeclaredTools()) {
            String pluginId = declared.pluginId();
            if (!pluginService.isEnabled(pluginId)) continue;
            List<String> words = new ArrayList<>();
            if (declared.tool().getKeywords() != null) words.addAll(declared.tool().getKeywords());
            words.add(pluginId);
            var meta = pluginService.getPlugin(pluginId);
            if (meta != null && meta.getName() != null && !meta.getName().startsWith("%")) words.add(meta.getName());
            if (meta != null && meta.getName() != null) words.add(pluginService.localize(pluginId, meta.getName()));
            terms.put(declared.tool().getName(), words);
        }
        return terms;
    }

    private final List<AgentToolComponent> toolComponents;
    private final PluginService pluginService;
    private final ClientCapabilityService clientCapabilityService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.ProjectFileService projectFileService;

    private final Map<String, RegisteredTool> builtinTools = new ConcurrentHashMap<>();
    private final Map<String, RegisteredTool> pluginToolCache = new ConcurrentHashMap<>();
    private final List<ToolSpecification> builtinSpecifications = new ArrayList<>();

    /**
     * 插件宿主 SPI（规范 v2.4 §11）：分发插件工具前把服务端上下文绑到 PluginHostFactory 的 ThreadLocal，
     * 与下面 ToolContextHolder.set 同一处设、同一处清。字段注入 + required=false：
     * 大量 {@code new ToolRegistry(...)} 直接构造的既有测试（含 EvalHarness）不受影响，null 即跳过。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.plugin.PluginHostFactory pluginHostFactory;

    /** 供测试直接装配。 */
    void setPluginHostFactory(com.checkba.service.plugin.PluginHostFactory pluginHostFactory) {
        this.pluginHostFactory = pluginHostFactory;
    }

    /**
     * 工具目录的类目策略（dev-board#1065 T-20）：初始化时把「哪些是插件工具」交给它，
     * 插件工具在 list_tools 里单独成 plugin-tools 类目，不再落 misc。字段注入 + required=false，
     * 理由同上：手工 new 的 ToolRegistry（含 EvalHarness）没有它，null 即跳过。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ToolDisclosurePolicy disclosurePolicy;

    @org.springframework.beans.factory.annotation.Autowired
    private SseEmitterService sseEmitterService;

    /** 助理对话的工具边界（dev-board#2588）：主 Agent、XML 兜底与子 Agent 都从这里分发，所以在这里判。null = 没有助理。 */
    private com.checkba.service.assistant.AssistantChatPolicy assistantChatPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssistantChatPolicy(com.checkba.service.assistant.AssistantChatPolicy policy) {
        this.assistantChatPolicy = policy;
    }

    /** 当前项目是不是助理的工作区（{@code Project.ASSISTANT}）：只看项目类型，不看会话能力或本轮状态。 */
    public boolean isAssistantChat(Long projectId) {
        return assistantChatPolicy != null && assistantChatPolicy.isAssistantWorkspace(projectId);
    }

    /**
     * 助理对话的唯一一道工具闸：名单（{@code ASSISTANT_CHAT_TOOLS}）里的<b>内置</b>工具返回 null，其余一句白话拒绝；
     * 不是助理对话恒为 null。查不出是不是助理对话时按拒绝算，不往外抛。
     */
    public String assistantChatRefusal(String name, Long projectId) {
        String resolved = dispatchName(name);
        if (assistantChatPolicy == null || (inAssistantList(resolved) && builtinTools.containsKey(resolved))) return null;
        try {
            return isAssistantChat(projectId) ? com.checkba.service.assistant.AssistantChatPolicy.refusalFor(resolved) : null;
        } catch (RuntimeException e) {
            log.warn("Could not tell whether project {} is an assistant workspace; tool '{}' not run", projectId, resolved, LogSafe.trace(e));
            return scopeUnknown();
        }
    }

    /** 远程一轮（dev-board#1918）的工具闸：只读名单里的<b>内置</b>工具返回 null，其余一句白话拒绝。调用方已确认这一轮是远程的。 */
    public String remoteTurnRefusal(String name) {
        return inRemoteList(dispatchName(name)) ? null : com.checkba.service.mobile.RemoteTurnPolicy.toolRefusal();
    }

    private boolean inRemoteList(String resolved) {
        return resolved != null && builtinTools.containsKey(resolved)
                && com.checkba.service.mobile.RemoteTurnPolicy.READ_ONLY_TOOLS.contains(resolved);
    }

    /** 远程一轮的全部工具规格：只读名单 ∩ 本会话可见的内置工具；在助理对话里再与助理的名单取交集。 */
    public List<ToolSpecification> remoteTurnSpecifications(String conversationId, boolean assistantChat) {
        return (assistantChat ? assistantChatSpecifications(conversationId) : getAllSpecifications(conversationId)).stream()
                .filter(spec -> inRemoteList(spec.name())).toList();
    }

    private static boolean inAssistantList(String name) {
        return name != null && com.checkba.service.assistant.AssistantChatPolicy.ASSISTANT_CHAT_TOOLS.contains(name);
    }

    private static String scopeUnknown() {
        return "Error: " + LangText.of("暂时查不到这次对话能看哪些案件，这一步没有执行，请稍后再试。",
                "Couldn't check which matters this chat may look at, so this step was not run. Try again shortly.");
    }

    /** 助理对话这一轮的全部工具规格：名单 ∩ 本会话可见的内置工具，加上平时不下发的助理专用工具与参数。 */
    public List<ToolSpecification> assistantChatSpecifications(String conversationId) {
        Map<String, ToolSpecification> specs = new java.util.LinkedHashMap<>();
        for (ToolSpecification spec : getAllSpecifications(conversationId)) {
            if (inAssistantList(spec.name()) && builtinTools.containsKey(spec.name())) specs.put(spec.name(), assistantSpec(spec));
        }
        for (String name : new java.util.TreeSet<>(com.checkba.service.assistant.AssistantChatPolicy.ONLY_TOOLS)) {
            if (inAssistantList(name) && builtinTools.containsKey(name)) resolve(name, conversationId).ifPresent(t -> specs.put(name, t.spec()));
        }
        return new ArrayList<>(specs.values());
    }

    /** 说明以它开头 = 只在助理对话里下发的参数；普通对话的规格里没有（dev-board#2588）。 */
    public static final String ASSISTANT_PARAM_MARKER = "助理对话专用";

    private ToolSpecification assistantSpec(ToolSpecification spec) {
        Method method = builtinTools.get(spec.name()).method();
        return java.util.Arrays.stream(method.getParameters()).map(p -> p.getAnnotation(dev.langchain4j.agent.tool.P.class))
                .anyMatch(p -> p != null && p.value().startsWith(ASSISTANT_PARAM_MARKER))
                ? offerable(builtinSpecification(method), true) : spec;
    }

    public ToolRegistry(List<AgentToolComponent> toolComponents, PluginService pluginService,
                        ClientCapabilityService clientCapabilityService) {
        this.toolComponents = toolComponents;
        this.pluginService = pluginService;
        this.clientCapabilityService = clientCapabilityService;
    }

    @PostConstruct
    public void init() {
        for (AgentToolComponent bean : toolComponents) {
            registerBean(bean);
        }
        if (disclosurePolicy != null) {
            disclosurePolicy.setPluginToolNames(this::pluginToolNames);
            disclosurePolicy.setPluginToolKeywords(this::declaredToolKeywords);
            disclosurePolicy.setPluginToolSearchTerms(this::declaredToolSearchTerms);
        }
        if (clientCapabilityService != null) {
            clientCapabilityService.setWebPluginToolPredicate(this::pluginToolSupportsWeb);
        }
        log.info("ToolRegistry initialized: {} built-in tools from {} components",
                builtinTools.size(), toolComponents.size());
    }

    /**
     * 插件工具（JAR / 声明式 / 插件 MCP）在网页版会话里是否可见：所属插件 manifest 声明了
     * {@code hosts} 含 {@code "web"} 才放行（W1 设计 §4.6）。内置工具与用户自配 MCP 一律 false——
     * 内置工具在 {@link WebClientToolSurface} 里静态归类，用户 MCP 多是本机进程，网页上不可达。
     */
    boolean pluginToolSupportsWeb(String name) {
        if (name == null || builtinTools.containsKey(name)) return false;
        String pluginId = pluginService.getPluginIdForTool(name);
        if (pluginId == null) {
            DeclaredToolBinding declared = declaredBinding(name);
            if (declared != null) pluginId = declared.pluginId();
        }
        if (pluginId == null && pluginMcpService != null) {
            var binding = pluginMcpService.find(name);
            if (binding != null) pluginId = binding.pluginId();
        }
        return pluginId != null && pluginService.supportsWebClient(pluginId);
    }

    /**
     * 运行期由插件 JAR 注册的工具名（活视图：插件热加载 / 卸载后自动跟上）。
     * 不按启停过滤——禁用插件的工具本来就不进候选集，目录里也就不会出现。
     */
    public Set<String> pluginToolNames() {
        Set<String> names = new java.util.HashSet<>(pluginService.getPluginTools().keySet());
        if (pluginMcpService != null) pluginMcpService.bindings().forEach(b -> names.add(b.specification().name()));
        declaredBindings().forEach(b -> names.add(b.specification().name()));
        pendingApprovalStubs().forEach(s -> names.add(s.name()));
        names.removeIf(pluginService::isAgentHidden);
        return java.util.Collections.unmodifiableSet(names);
    }

    /** 组件自报可用性绝不能掀翻工具清单读取：探测里抛出来的一律当"可用"，最坏只是多下发一个工具。 */
    private boolean componentAvailable(AgentToolComponent bean) {
        try {
            return bean.isAvailable();
        } catch (Exception e) {
            log.warn("isAvailable() threw for {}, treating the component as available",
                    bean.getClass().getSimpleName(), LogSafe.trace(e));
            return true;
        }
    }

    /** Keep eligible specs registered; component readiness is checked when a new turn requests them. */
    private void registerBean(Object bean) {
        // getDeclaredMethods() 的顺序 JVM 未规定；重名工具谁覆盖谁也取决于它，所以先定序
        Method[] methods = bean.getClass().getDeclaredMethods();
        java.util.Arrays.sort(methods, Comparator.comparing(Method::getName)
                .thenComparing(m -> java.util.Arrays.toString(m.getParameterTypes())));
        for (Method method : methods) {
            if (!method.isAnnotationPresent(Tool.class)) {
                continue;
            }
            try {
                ToolSpecification spec = offerable(builtinSpecification(method));
                ToolMeta meta = method.getAnnotation(ToolMeta.class);
                RegisteredTool previous = builtinTools.put(spec.name(),
                        new RegisteredTool(bean, method, spec, meta, false));
                // 宿主声明无条件推给可见性服务：它同时管规格下发与分发拒绝，
                // 不能因为这个工具本轮不下发规格就漏掉分发那一头。
                if (meta != null && clientCapabilityService != null) {
                    clientCapabilityService.declareHostRequirement(spec.name(), meta.requiresHost());
                }
                if (previous != null) {
                    log.warn("Duplicate tool name '{}' — {} overrides {}",
                            spec.name(), bean.getClass().getSimpleName(),
                            previous.bean().getClass().getSimpleName());
                } else if (meta == null || meta.offerToModel()) {
                    builtinSpecifications.add(spec);
                }
            } catch (Exception e) {
                log.error("Failed to register tool method {}.{}: {}",
                        bean.getClass().getSimpleName(), method.getName(), e.getMessage());
            }
        }
    }

    /** 参数说明以它开头 = 这个参数只为兼容旧调用保位，不再向模型推荐（dev-board#810 A 档）。 */
    private static final List<String> RETIRED_PARAM_MARKERS = List.of("【已弃用", "[deprecated");

    /**
     * 把「模型不该看见」的参数从规格里摘掉（dev-board#810 A 档的不改行为瘦身）。
     *
     * <p>两类，判据都不靠名字清单：
     * <ul>
     *   <li><b>服务端强注入参数</b>（{@link #SERVER_CONTEXT_PARAMS}）：{@link #bindArguments}
     *       对它们一律 {@code fromContext(...)}，模型传什么都被覆盖。下发它们既白花 token，
     *       又是个货真价实的诱饵——模型会去猜一个 projectId，而猜错也没有任何返回值会戳穿。
     *       XML 兜底路径早就按 {@link #isServerContextParam} 跳过它们做位置映射，
     *       所以摘掉规格里的这几项，两条调用路径的行为都一个字不变。</li>
     *   <li><b>保位弃用的旧参数</b>（说明以 {@code 【已弃用} 开头，K27/A12 的产物）：
     *       签名里留着是为了让旧调用仍能绑定并拿到那句可行动的拒绝，但把它和取代它的新参数
     *       一起摆在模型面前，选哪个就成了随机变量——A12 要治的正是这个。
     *       <b>只摘规格、不摘签名</b>：模型真按旧名传了照样绑得上。</li>
     * </ul>
     *
     * <p>摘空了就让 {@code parameters()} 回到 null——这与本来就没有入参的工具
     *（doc_get_clauses、doc_audit_structure 等）是同一种形态，
     * {@code InternalOpenAiHelper.toOpenAiParameters} 对两者生成同一个空 schema。
     */
    static ToolSpecification offerable(ToolSpecification spec) {
        return offerable(spec, false);
    }

    /** 内置工具的说明写在注解里，只能是常量：品牌令牌在这里换成实际名称。插件与 MCP 工具的说明是别人写的，不替换。 */
    static ToolSpecification builtinSpecification(Method method) {
        ToolSpecification spec = ToolSpecifications.toolSpecificationFrom(method);
        String description = LangText.zh(spec.description());
        return java.util.Objects.equals(description, spec.description()) ? spec : ToolSpecification.builder()
                .name(spec.name()).description(description).parameters(spec.parameters()).build();
    }

    private static ToolSpecification offerable(ToolSpecification spec, boolean assistantChat) {
        dev.langchain4j.model.chat.request.json.JsonObjectSchema params = spec.parameters();
        if (params == null || params.properties() == null || params.properties().isEmpty()) {
            return spec;
        }
        Map<String, dev.langchain4j.model.chat.request.json.JsonSchemaElement> kept =
                new java.util.LinkedHashMap<>();
        params.properties().forEach((name, schema) -> {
            if (!isServerContextParam(name) && !isRetiredParam(schema) && (assistantChat || !isAssistantParam(schema))) {
                kept.put(name, schema);
            }
        });
        if (kept.size() == params.properties().size()) {
            return spec;
        }
        ToolSpecification.Builder rebuilt = ToolSpecification.builder()
                .name(spec.name())
                .description(spec.description());
        if (!kept.isEmpty()) {
            dev.langchain4j.model.chat.request.json.JsonObjectSchema.Builder schema =
                    dev.langchain4j.model.chat.request.json.JsonObjectSchema.builder()
                            .description(params.description())
                            .properties(kept);
            if (params.required() != null) {
                List<String> required = params.required().stream().filter(kept::containsKey).toList();
                if (!required.isEmpty()) {
                    schema.required(required);
                }
            }
            if (params.definitions() != null && !params.definitions().isEmpty()) {
                schema.definitions(params.definitions());
            }
            if (params.additionalProperties() != null) {
                schema.additionalProperties(params.additionalProperties());
            }
            rebuilt.parameters(schema.build());
        }
        return rebuilt.build();
    }

    private static boolean isAssistantParam(dev.langchain4j.model.chat.request.json.JsonSchemaElement schema) {
        String description = describedBy(schema);
        return description != null && description.startsWith(ASSISTANT_PARAM_MARKER);
    }

    private static boolean isRetiredParam(
            dev.langchain4j.model.chat.request.json.JsonSchemaElement schema) {
        String description = describedBy(schema);
        if (description == null) {
            return false;
        }
        String trimmed = description.stripLeading();
        return RETIRED_PARAM_MARKERS.stream().anyMatch(trimmed::startsWith);
    }

    /**
     * 读一个 JSON schema 元素的 description。langchain4j 0.36 的
     * {@code JsonSchemaElement} 接口上<b>没有</b> description()，各具体类型才各有一个，
     * 所以这里按已知类型取——取不到就当没有说明（保守：不摘）。
     */
    private static String describedBy(dev.langchain4j.model.chat.request.json.JsonSchemaElement schema) {
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonStringSchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonIntegerSchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonNumberSchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonBooleanSchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonEnumSchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonArraySchema s) {
            return s.description();
        }
        if (schema instanceof dev.langchain4j.model.chat.request.json.JsonObjectSchema s) {
            return s.description();
        }
        return null;
    }

    /**
     * 全部工具规格（内置 + 已启用插件），传给 LLM 做原生 function calling。
     * 禁用插件的工具规格不下发——LLM 看不到即不会调用。
     */
    public List<ToolSpecification> getAllSpecifications() {
        List<ToolSpecification> all = new ArrayList<>();
        Map<AgentToolComponent, Boolean> availability = new java.util.IdentityHashMap<>();
        for (ToolSpecification spec : builtinSpecifications) {
            Object owner = builtinTools.get(spec.name()).bean();
            if (!(owner instanceof AgentToolComponent component)
                    || availability.computeIfAbsent(component, this::componentAvailable)) all.add(spec);
        }
        if (pluginMcpService != null) pluginMcpService.bindings().forEach(b -> all.add(b.specification()));
        declaredBindings().forEach(b -> { if (!pluginService.isAgentHidden(b.specification().name())) all.add(b.specification()); });
        if (userMcpService != null) userMcpService.bindings().forEach(b -> all.add(b.specification()));
        for (ToolSpecification spec : pluginService.getToolSpecifications()) {
            if (pluginToolEnabled(spec.name()) && !pluginService.isAgentHidden(spec.name())
                    && pluginService.isPluginToolApproved(spec.name())) {
                all.add(offerable(spec));
            }
        }
        Set<String> present = new java.util.HashSet<>();
        all.forEach(s -> present.add(s.name()));
        for (ToolSpecification stub : pendingApprovalStubs()) if (present.add(stub.name())) all.add(stub);
        // 顺序只由规范序决定（见 ToolDisclosurePolicy#canonicalOrder），不取决于 bean 扫描 / 反射方法 / 插件加载顺序
        if (disclosurePolicy != null) return disclosurePolicy.canonicalOrder(all);
        all.sort(Comparator.comparing(ToolSpecification::name));
        return all;
    }

    /**
     * 按会话客户端能力过滤后的全部工具规格（Phase C）：
     * office 会话隐藏 doc_* 与 sheet_*（LOWA 专属远端执行工具），LOWA 会话隐藏 office_*，
     * none 会话两者都隐藏。conversationId 为 null 时按默认能力（LOWA）处理。
     */
    public List<ToolSpecification> getAllSpecifications(String conversationId) {
        return getAllSpecifications(conversationId, null);
    }

    /**
     * 再按 LOWA 活跃文档类型收窄（dev-board#729 ①）：docx 会话不下发 sheet_* 与 slide_* 的 schema。
     *
     * <p><b>只裁 spec、不裁 resolve/execute</b>（与 {@code AgentToolComponent.isAvailable()}
     * 同一口径）：模型看不见即不会去试，而万一经 XML 兜底路径调到了被裁的工具，
     * 拿到的是工具自己那句可行动的错误（"当前打开的不是电子表格…"），
     * 远好过一句 "Tool not found"——后者会让模型以为这个能力整个不存在。
     *
     * @param activeDocKind 见 {@link ClientCapabilityService#isToolVisible(String, String, String)}；
     *                      null = 不裁剪
     */
    public List<ToolSpecification> getAllSpecifications(String conversationId, String activeDocKind) {
        List<ToolSpecification> filtered = new ArrayList<>();
        for (ToolSpecification spec : getAllSpecifications()) {
            if (clientCapabilityService.isToolVisible(spec.name(), conversationId, activeDocKind)) {
                filtered.add(spec);
            }
        }
        return filtered;
    }

    /**
     * 此刻确定用不了的工具名（账户没连、凭证没配这类<b>运行期</b>状态）。
     *
     * <p>调用点只有一个：编排器在每条用户消息起跑时算一次，存进 RunGuard 供本轮所有递归复用。
     * 组件抛异常一律当「没有不可用的工具」——判不准就多下发，绝不把能用的藏掉。
     */
    public Set<String> unusableToolNames() {
        Set<String> all = new java.util.HashSet<>();
        for (AgentToolComponent bean : toolComponents) {
            try {
                Set<String> names = bean.currentlyUnusableTools();
                if (names != null) {
                    all.addAll(names);
                }
            } catch (Exception e) {
                log.warn("currentlyUnusableTools() threw for {}, ignoring it",
                        bean.getClass().getSimpleName(), LogSafe.trace(e));
            }
        }
        return all;
    }

    /**
     * 插件启停过滤：内置工具（不属于任何插件，pid == null）恒可见；
     * 插件工具仅在所属插件启用时可见。
     */
    /** 腾讯会议插件已安装且启用：meeting_list/meeting_get_transcript 的 tencent 来源以插件为准（E4），未装则读内置同步表。 */
    public boolean tencentMeetingPluginActive() {
        String pid = pluginService.getPluginIdForTool("tencent_meeting_action");
        return pid != null && pluginService.isEnabled(pid);
    }

    private boolean pluginToolEnabled(String toolName) {
        String pid = pluginService.getPluginIdForTool(toolName);
        return pid == null || pluginService.isEnabled(pid);
    }

    public boolean hasTool(String name) {
        return resolve(name).isPresent();
    }

    /**
     * 使插件工具缓存失效：插件重扫/在线安装/卸载后，旧 JAR 加载出的 bean 不应再被分发。
     *
     * pluginToolCache 只是 resolve() 的懒加载优化层（省掉每次调用都做的反射方法扫描），
     * pluginService.getPluginTools() 才是事实来源。插件更新后 PluginService.rescan() 会
     * 用新 URLClassLoader 加载出全新的 bean 实例覆盖同名 key，但此前 pluginToolCache 里
     * 一旦缓存过就永不过期——resolve() 命中缓存直接返回，永远看不到新 bean，用户在广场点
     * 「更新/卸载」后 AI 调的还是旧版本的工具，全程零报错。
     *
     * 清空后不会立即重新扫描：下一次 resolve() 撞 miss 时按现有懒加载路径重新解析并回填。
     */
    public void invalidatePluginToolCache() {
        int size = pluginToolCache.size();
        pluginToolCache.clear();
        if (size > 0) {
            log.info("Plugin tool cache invalidated: {} cached entries cleared", size);
        }
    }

    /**
     * 已注册工具名，按长度降序（供 XML 协议解析做最长名优先匹配，
     * 避免 pptx_generate 误匹配 pptx_generate_outline 的调用）。
     */
    public List<String> toolNamesLongestFirst() {
        List<String> names = new ArrayList<>(builtinTools.keySet());
        for (String name : pluginService.getPluginTools().keySet()) {
            if (pluginToolEnabled(name)) {
                names.add(name);
            }
        }
        if (pluginMcpService != null) pluginMcpService.bindings().forEach(b -> names.add(b.specification().name()));
        declaredBindings().forEach(b -> names.add(b.specification().name()));
        if (userMcpService != null) userMcpService.bindings().forEach(b -> names.add(b.specification().name()));
        names.sort(Comparator.comparingInt(String::length).reversed());
        return names;
    }

    /**
     * 会话能力感知的 resolve（Phase C）：能力档位下不可见的工具视同不存在。
     * 无会话语境的元数据查询（展示名等）仍可用单参 {@link #resolve(String)}。
     */
    public Optional<RegisteredTool> resolve(String name, String conversationId) {
        if (name != null && !clientCapabilityService.isToolVisible(name, conversationId)) {
            return Optional.empty();
        }
        return resolve(name);
    }

    public Optional<RegisteredTool> resolve(String name) {
        if (name == null || name.isEmpty()) {
            return Optional.empty();
        }
        RegisteredTool tool = builtinTools.get(name);
        if (tool != null) {
            return Optional.of(tool);
        }
        if (userMcpService != null) {
            var binding = userMcpService.find(name, com.checkba.service.ai.mcp.UserMcpConnectionService.currentUser());
            if (binding != null) return Optional.of(new RegisteredTool(userMcpService, null, binding.specification(), null, false));
        }
        if (pluginMcpService != null) {
            var binding = pluginMcpService.find(name);
            if (binding != null) return Optional.of(new RegisteredTool(pluginMcpService, null, binding.specification(), null, true));
        }
        var declared = declaredBinding(name);
        if (declared != null) return Optional.of(new RegisteredTool(hostServices, null, declared.specification(), null, true));
        // 插件工具：先过启停过滤（禁用插件的工具视同不存在，重新启用即恢复）
        if (!pluginToolEnabled(name)) {
            return Optional.empty();
        }
        // 懒注册（插件可能在运行期热加载）
        RegisteredTool cached = pluginToolCache.get(name);
        if (cached != null) {
            return Optional.of(cached);
        }
        Object pluginBean = pluginService.getPluginTools().get(name);
        if (pluginBean != null) {
            for (Method method : pluginBean.getClass().getDeclaredMethods()) {
                if (method.isAnnotationPresent(Tool.class) && method.getName().equals(name)) {
                    try {
                        ToolSpecification spec = ToolSpecifications.toolSpecificationFrom(method);
                        RegisteredTool registered = new RegisteredTool(
                                pluginBean, method, spec, method.getAnnotation(ToolMeta.class), true);
                        pluginToolCache.put(name, registered);
                        return Optional.of(registered);
                    } catch (Exception e) {
                        log.error("Failed to resolve plugin tool {}: {}", name, LogSafe.why(e));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 分发一次工具调用。
     *
     * @param name     工具名（支持 TOOL_NAME_ALIASES 别名）
     * @param argsJson LLM 生成的 JSON 参数
     * @param ctx      服务端上下文（覆盖同名参数）
     */
    public ToolResult execute(String name, String argsJson, ToolContext ctx) {
        return execute(name, argsJson, ctx, null);
    }

    /** source 显式指定审计来源（agent|mcp|plugin-ui）；null = 按 ctx 推断（conversationId 以 "mcp:" 开头为 mcp，否则 agent）。 */
    public ToolResult execute(String name, String argsJson, ToolContext ctx, String source) {
        long started = System.nanoTime();
        ToolResult result = null;
        try {
            result = doExecute(name, argsJson, ctx);
            // A plugin panel answers the lawyer, who may see every name; everything else answers a model
            if (accessPolicy != null && ctx != null && result != null && !"plugin-ui".equals(source)) {
                result = new ToolResult(accessPolicy.withoutBlockedNames(ctx.projectId(), result.output()),
                        result.tool(), result.found(), result.userNotice());
            }
            return result;
        } finally {
            audit(dispatchName(name), argsJson, ctx, source, result, started);
        }
    }

    /** 插件自己的代码（能经宿主读项目文件，读了哪些看不出来）。 */
    public boolean runsPluginCode(String name) {
        return resolve(name).map(RegisteredTool::fromPlugin).orElse(false);
    }

    // 审计（agent-app-control C8）：只记工具名与参数摘要，绝不记参数值/输出（律师保密）。
    private static final Set<String> AUDIT_SKIPPED = Set.of("list_tools", "use_skill");
    private static final java.util.concurrent.Executor AUDIT_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "tool-audit");
                t.setDaemon(true);
                return t;
            });

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.UserActivityLogService activityLogService;

    /** 测试可替换为同步执行器。 */
    java.util.concurrent.Executor auditExecutor = AUDIT_EXECUTOR;

    private void audit(String name, String argsJson, ToolContext ctx, String source, ToolResult result, long started) {
        try {
            if (activityLogService == null || ctx == null || ctx.userId() == null || name == null
                    || AUDIT_SKIPPED.contains(name) || (result != null && !result.found())) return;
            long durationMs = (System.nanoTime() - started) / 1_000_000;
            boolean ok = result != null && !(result.output() != null && result.output().startsWith("Error"));
            String src = source != null ? source
                    : ctx.conversationId() != null && ctx.conversationId().startsWith("mcp:") ? "mcp" : "agent";
            RegisteredTool tool = result == null ? null : result.tool();
            DeclaredToolBinding declared = tool != null && tool.bean() instanceof com.checkba.service.plugin.HostServiceRegistry
                    ? declaredBinding(name) : null;
            String access = (declared != null
                    ? com.checkba.service.ai.capability.CapabilityCatalog.accessOfDeclared(name, PluginToolApprovals.effectiveAccess(declared.tool()))
                    : com.checkba.service.ai.capability.CapabilityCatalog.accessOf(name, tool == null ? null : tool.meta()))
                    .name().toLowerCase(java.util.Locale.ROOT);
            String pluginId = declared != null ? declared.pluginId() : pluginService.getPluginIdForTool(name);
            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            meta.put("source", src);
            meta.put("access", access);
            if (pluginId != null) meta.put("pluginId", pluginId);
            meta.put("argsDigest", sha256(argsJson == null ? "" : argsJson));
            meta.put("ok", ok);
            meta.put("durationMs", durationMs);
            String metaJson = cn.hutool.json.JSONUtil.toJsonStr(meta);
            Long userId = ctx.userId();
            Long projectId = ctx.projectId();
            auditExecutor.execute(() -> {
                try {
                    activityLogService.logActivity(userId, "ai_tool", null, name, durationMs, metaJson, projectId);
                } catch (Exception e) {
                    log.warn("Tool audit write failed for '{}': {}", name, LogSafe.why(e));
                }
            });
        } catch (Exception e) {
            log.warn("Tool audit failed for '{}': {}", name, LogSafe.why(e));
        }
    }

    private static String sha256(String text) throws java.security.NoSuchAlgorithmException {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(d);
    }

    /**
     * 实际分发用的名字：别名表，再加参数完全相同的已删除旧名（{@link com.checkba.service.ai.tools.ToolShims#sameArgsTarget}）。
     * 确认闸与审计都按它判，旧名调到 destructive 新工具同样过闸。
     */
    private static String dispatchName(String name) {
        String resolved = TOOL_NAME_ALIASES.getOrDefault(name, name);
        String renamed = com.checkba.service.ai.tools.ToolShims.sameArgsTarget(resolved);
        return renamed != null ? renamed : resolved;
    }

    private com.checkba.service.ProjectMemberService projectMembers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectMembers(com.checkba.service.ProjectMemberService projectMembers) {
        this.projectMembers = projectMembers;
    }

    /** 会话项目的工作成员（项目角色里的客户不算）。没有项目或没有用户的调用由工具自己处理。 */
    private boolean worksOnProject(ToolContext ctx) {
        if (projectMembers == null || ctx == null || ctx.projectId() == null || ctx.userId() == null) return true;
        return projectMembers.hasReadPermission(ctx.projectId(), ctx.userId())
                && !projectMembers.isClient(ctx.projectId(), ctx.userId());
    }

    /** 每个工具要的权限与编号参数的核对，按 {@link com.checkba.service.ai.tools.ToolAccessTable} 执行。手工 new 的测试可不给。 */
    private com.checkba.service.ai.tools.ToolAccessPolicy accessPolicy;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAccessPolicy(com.checkba.service.ai.tools.ToolAccessPolicy accessPolicy) {
        this.accessPolicy = accessPolicy;
    }

    /**
     * 这个人在这个项目里能不能用这个工具；null = 能。内置工具与插件 JAR 工具在这里判；
     * 声明式插件工具与 MCP 按各自的目标项目判（HostServiceRegistry / PluginMcpService / UserMcpConnectionService）。
     */
    public String accessRefusal(String name, String conversationId, Long projectId, Long userId) {
        if (accessPolicy == null) return null;
        String resolved = dispatchName(name);
        return resolve(resolved, conversationId).map(t -> accessRefusal(resolved, t, projectId, userId)).orElse(null);
    }

    private String accessRefusal(String resolvedName, RegisteredTool tool, Long projectId, Long userId) {
        if (accessPolicy == null || tool.bean() instanceof com.checkba.service.ai.mcp.PluginMcpService
                || tool.bean() instanceof com.checkba.service.plugin.HostServiceRegistry) return null;
        return accessPolicy.refusal(tool.fromPlugin() ? null : resolvedName, projectId, userId);
    }

    private ToolResult doExecute(String name, String argsJson, ToolContext ctx) {
        String resolvedName = TOOL_NAME_ALIASES.getOrDefault(name, name);
        String sameArgsTarget = com.checkba.service.ai.tools.ToolShims.sameArgsTarget(resolvedName);
        if (sameArgsTarget != null) {
            ToolResult r = doExecute(sameArgsTarget, argsJson, ctx);
            return r.found()
                    ? new ToolResult(com.checkba.service.ai.tools.ToolShims.hint(r.output(), resolvedName), r.tool(), true)
                    : r;
        }
        // 所有工具共用的一道项目闸：新工具不必自己记得查。每次调用现查，对话中途移出或改了角色立即生效
        if (!worksOnProject(ctx)) {
            return new ToolResult("Error: " + LangText.of("这个项目当前不可用。", "This project is not available."), null, true);
        }
        // 远程一轮只读：与下一道同样在各条分支之前判。看外层的调用，工具里再调工具时漏带标记也拦得住
        if (ctx != null && ctx.remoteReadOnly() || com.checkba.service.mobile.RemoteTurnPolicy.inRemoteCall()) {
            String notOnTheList = remoteTurnRefusal(resolvedName);
            if (notOnTheList != null) return new ToolResult(notOnTheList, null, true);
        }
        // 助理对话：在 MCP、声明工具、插件各条分支之前判，名单以外一律到此为止
        String outsideAssistantList = ctx == null ? null : assistantChatRefusal(resolvedName, ctx.projectId());
        if (outsideAssistantList != null) return new ToolResult(outsideAssistantList, null, true);
        if (userMcpService != null && resolvedName.startsWith("user_mcp_")) {
            var binding = userMcpService.find(resolvedName, ctx == null ? null : ctx.userId());
            if (binding == null || !clientCapabilityService.isToolVisible(resolvedName, ctx == null ? null : ctx.conversationId()))
                return new ToolResult(unknownToolMessage(resolvedName), null, false);
            RegisteredTool registered = new RegisteredTool(userMcpService, null, binding.specification(), null, false);
            try {
                return new ToolResult(userMcpService.callAgent(resolvedName, new java.util.LinkedHashMap<>(parseArgs(resolvedName, argsJson)), ctx), registered, true);
            } catch (com.checkba.service.ai.mcp.PluginMcpException e) {
                return new ToolResult("Error: " + e.code() + ": " + e.getMessage(), registered, true);
            } catch (IllegalArgumentException e) {
                return new ToolResult("Error: " + LangText.of("MCP 参数无效。", "Invalid MCP arguments."), registered, true);
            }
        }
        // 会话能力过滤：能力档位下不可见的工具按"不存在"拒绝（模型收到与未知工具一致的反馈）
        Optional<RegisteredTool> toolOpt = resolve(resolvedName, ctx != null ? ctx.conversationId() : null);
        if (toolOpt.isEmpty()) {
            // 插件工具升级待批准（bind / PluginMcpService 已把它摘掉）：给出点名工具的可读原因。
            // 只在这个名字此刻解析不到任何已批准工具时才说，免得别的插件的同名待批准条目挡住真正可用的工具。
            String pendingApproval = pluginService.pendingToolNotice(resolvedName);
            if (pendingApproval != null) return new ToolResult("Error: " + pendingApproval, null, true);
            return new ToolResult(unknownToolMessage(resolvedName), null, false);
        }
        RegisteredTool tool = toolOpt.get();
        if (tool.bean() instanceof com.checkba.service.ai.mcp.PluginMcpService mcp) {
            try {
                return new ToolResult(mcp.callAgent(resolvedName, new java.util.LinkedHashMap<>(parseArgs(resolvedName, argsJson)), ctx), tool, true);
            } catch (com.checkba.service.ai.mcp.PluginMcpException e) {
                return new ToolResult("Error: " + e.code() + ": " + e.getMessage(), tool, true);
            } catch (IllegalArgumentException e) {
                return new ToolResult("Error: invalid MCP arguments.", tool, true);
            }
        }

        if (tool.bean() instanceof com.checkba.service.plugin.HostServiceRegistry) {
            return executeDeclared(resolvedName, argsJson, ctx, tool);
        }

        String refused = ctx == null ? null : accessRefusal(resolvedName, tool, ctx.projectId(), ctx.userId());
        if (refused != null) return new ToolResult(refused, tool, true);

        // 插件工具权限校验（规范 v2）：所需权限未在 manifest permissions 中声明即拒绝
        if (tool.fromPlugin()) {
            if (!pluginService.isPluginToolApproved(resolvedName)) {
                String pendingApproval = pluginService.pendingToolNotice(resolvedName);
                return pendingApproval != null ? new ToolResult("Error: " + pendingApproval, null, true)
                        : new ToolResult(unknownToolMessage(resolvedName), null, false);
            }
            List<String> missing = pluginService.missingPermissionsForTool(resolvedName);
            if (!missing.isEmpty()) {
                log.warn("Tool '{}' rejected: requires undeclared permission(s) {}", resolvedName, missing);
                return new ToolResult("Error: permission denied — tool '" + resolvedName
                        + "' requires permission(s) " + missing
                        + " not declared in the plugin manifest \"permissions\".", tool, true);
            }
        }

        // 可读范围要查库，先算好再碰线程变量：查库失败时线程上什么都不留，回一句可重试的话
        java.util.function.LongPredicate readable;
        try {
            readable = assistantChatPolicy == null || ctx == null ? null
                    : assistantChatPolicy.readableProjects(ctx.projectId(), ctx.userId());
        } catch (RuntimeException e) {
            log.warn("Could not resolve the readable projects for tool '{}'", resolvedName, LogSafe.trace(e));
            return new ToolResult(scopeUnknown(), tool, true);
        }

        // 工具执行途中还能在同一线程上再调别的工具：里层结束时还原外层的上下文，最外层结束时清空
        Runnable leave = ToolContextHolder.get() == null ? this::clearCallContext : outerCallContext();
        try {
            // 宿主 SPI 的调用上下文（projectId/userId 以服务端为准，模型传的参数不可信）
            if (tool.fromPlugin() && pluginHostFactory != null) {
                pluginHostFactory.bindCall(ctx);
            }
            // 装填线程上下文：修复流式回调线程与请求线程不一致导致的 ThreadLocal 丢失/串会话问题
            ToolContextHolder.set(ctx);
            if (ctx != null) {
                if (ctx.projectId() != null) {
                    ProjectContextHolder.setProjectId(String.valueOf(ctx.projectId()));
                }
                if (ctx.conversationId() != null) {
                    ProjectContextHolder.setConversationId(ctx.conversationId());
                }
                if (ctx.userId() != null) {
                    ProjectContextHolder.setUserId(ctx.userId());
                }
                ProjectContextHolder.setReadableProjects(readable);
            }
            // 平台通道身份（PlatformAiUserScope）与上面几个 ThreadLocal 是同一类问题：
            // 作用域在 taskExecutor 线程建立，而工具分发跑在流式回调线程/子 Agent 线程上，
            // ThreadLocal 不跟着走。ctx.userId() 这里本来就有，按它重建即可——
            // 不重建的话，工具内部发起的 LLM 调用（子 Agent、deep_search 的查询扩展）
            // 在云多租户下会命中 PlatformAiChannel 的「未携带用户身份」拒绝，整轮直接终止。
            Long scopedUser = ctx != null ? ctx.userId() : null;
            return scopedUser == null
                    ? invokeTool(resolvedName, tool, argsJson, ctx)
                    : PlatformAiUserScope.call(scopedUser, () -> invokeTool(resolvedName, tool, argsJson, ctx));
        } finally {
            leave.run();
        }
    }

    /** 最外层工具结束：上面装填的几项全部清空，池化线程上不留给下一个任务。 */
    private void clearCallContext() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
        if (pluginHostFactory != null) {
            pluginHostFactory.clear();
        }
    }

    /** 记下外层工具此刻的上下文，返回还原它的动作。doExecute 多装填一项，这里和 {@link #clearCallContext} 都要加上。 */
    private Runnable outerCallContext() {
        ToolContext call = ToolContextHolder.get();
        String projectId = ProjectContextHolder.getProjectId();
        String conversationId = ProjectContextHolder.getConversationId();
        Long userId = ProjectContextHolder.getUserId();
        java.util.function.LongPredicate readable = ProjectContextHolder.getReadableProjects();
        Runnable pluginCall = pluginHostFactory == null ? () -> { } : pluginHostFactory.savedCall();
        return () -> {
            ToolContextHolder.set(call);
            ProjectContextHolder.setProjectId(projectId);
            ProjectContextHolder.setConversationId(conversationId);
            ProjectContextHolder.setUserId(userId);
            ProjectContextHolder.setReadableProjects(readable);
            pluginCall.run();
        };
    }

    /**
     * 声明式工具（handler=service）分发：权限 = 工具声明的 permissions ∪ 服务表要求的 permissions，
     * 必须都在 manifest.permissions 里，否则拒绝；userId 取服务端上下文，模型传的 userId 不可信。
     * 项目级成员权限在 HostServiceRegistry 里按目标 projectId 核。
     */
    /** context_notice kinds a host service may raise (each has a localized chat text). */
    static final Set<String> USER_NOTICE_KINDS = Set.of("sensitive_mapping_not_applied");

    /** Host-service results are our own JSON; a {@code userNotice} key there becomes a chat notice. */
    static String userNoticeOf(String output) {
        if (output == null || !output.contains("\"userNotice\"")) return null;
        try {
            Object kind = cn.hutool.json.JSONUtil.parseObj(output).get("userNotice");
            return kind instanceof String k && USER_NOTICE_KINDS.contains(k) ? k : null;
        } catch (Exception e) {
            return null;
        }
    }

    private ToolResult executeDeclared(String name, String argsJson, ToolContext ctx, RegisteredTool tool) {
        DeclaredToolBinding binding = declaredBinding(name);
        if (binding == null) return new ToolResult(unknownToolMessage(name), null, false);
        var handler = binding.tool().getHandler();
        var plugin = pluginService.getPlugin(binding.pluginId());
        Set<String> granted = plugin == null || plugin.getPermissions() == null ? Set.of() : new java.util.HashSet<>(plugin.getPermissions());
        Set<String> required = new java.util.LinkedHashSet<>();
        if (binding.tool().getPermissions() != null) required.addAll(binding.tool().getPermissions());
        com.checkba.service.plugin.HostServiceRegistry.spec(handler.getService(), handler.getOperation())
                .ifPresent(spec -> required.addAll(spec.requiredPermissions()));
        required.removeAll(granted);
        if (!required.isEmpty()) {
            log.warn("Tool '{}' rejected: requires undeclared permission(s) {}", name, required);
            return new ToolResult("Error: permission denied — tool '" + name + "' requires permission(s) "
                    + required + " not declared in the plugin manifest \"permissions\".", tool, true);
        }
        try {
            Map<String, Object> args = new java.util.LinkedHashMap<>(parseArgs(name, argsJson));
            args.remove("userId");
            args.remove("conversationId");
            String out = hostServices.invoke(handler.getService(), handler.getOperation(),
                    ctx == null ? null : ctx.userId(), ctx == null ? null : ctx.projectId(), args);
            return new ToolResult(out.isEmpty() ? "OK" : out, tool, true, userNoticeOf(out));
        } catch (IllegalArgumentException e) {
            return new ToolResult("Error: " + e.getMessage(), tool, true);
        } catch (RuntimeException e) {
            log.error("Declared tool '{}' failed", name, LogSafe.trace(e));
            return new ToolResult("Error executing tool: " + e.getMessage(), tool, true);
        }
    }

    /** 实际反射调用（参数解析 → 绑定 → invoke），异常一律转成可回喂模型的工具结果。 */
    private ToolResult invokeTool(String resolvedName, RegisteredTool tool, String argsJson, ToolContext ctx) {
        try {
            final cn.hutool.json.JSONObject args;
            try {
                args = parseArgs(resolvedName, argsJson);
            } catch (IllegalArgumentException badArgs) {
                // 参数 JSON 解析失败不能静默降级成空参执行（F-16）：工具会拿着一堆
                // null/默认值跑出无意义结果甚至误改文档。返回可行动错误让模型自纠。
                return new ToolResult("Error: tool arguments are not valid JSON. "
                        + "Please re-emit the call to '" + resolvedName
                        + "' with a well-formed JSON object of named arguments. Parse error: "
                        + badArgs.getMessage(), tool, true);
            }
            if (accessPolicy != null && ctx != null) {
                String refused = accessPolicy.argumentRefusal(resolvedName, tool.fromPlugin(), p -> rawArg(args, p), ctx.userId());
                if (refused != null) return new ToolResult(refused, tool, true);
            }
            String parentParameter = com.checkba.service.ai.tools.GeneratedFileLocation.parentParameter(
                    resolvedName, rawArg(args, "fileId"));
            if (parentParameter != null && projectFileService != null) {
                Long requested = (Long) convert(rawArg(args, parentParameter), Long.class);
                for (String alias : ARG_ALIASES.getOrDefault(parentParameter, List.of())) args.remove(alias);
                args.set(parentParameter, com.checkba.service.ai.tools.GeneratedFileLocation.resolve(
                        projectFileService, ctx == null ? null : ctx.projectId(), requested,
                        ctx == null ? null : ctx.defaultOutputFolderId()));
            }
            if ("move_files".equals(resolvedName)) {
                com.checkba.service.ai.tools.MoveFilesArgs.fold(args);
            }
            Object[] boundArgs = bindArguments(resolvedName, tool.method(), args, ctx);
            Object result = tool.method().invoke(tool.bean(), boundArgs);
            String out = result != null ? result.toString() : "";
            // 只对改文件的工具补注：ask_user 等协议型工具的输出会被编排器解析，不能动
            boolean modifies = tool.meta() != null && "MODIFIED".equals(tool.meta().fileEffect());
            return new ToolResult(modifies ? out + ignoredArgumentsNote(tool.method(), args, out) : out, tool, true);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            ToolResult accountResult = accountActionResult(cause, tool, ctx);
            if (accountResult != null) return accountResult;
            if (cause instanceof com.checkba.service.mobile.RemoteTurnPolicy.Refused) {
                return new ToolResult(com.checkba.service.mobile.RemoteTurnPolicy.toolRefusal(), tool, true);
            }
            log.error("Tool '{}' execution failed", resolvedName, LogSafe.trace(cause));
            return new ToolResult("Error executing tool: " + cause.getMessage(), tool, true);
        } catch (Exception e) {
            log.error("Tool '{}' dispatch failed", resolvedName, LogSafe.trace(e));
            return new ToolResult("Error executing tool: " + e.getMessage(), tool, true);
        }
    }

    /** Account actions are UI notifications, not terminal model errors or a request to retry tools. */
    private ToolResult accountActionResult(Throwable error, RegisteredTool tool, ToolContext ctx) {
        Map<String, Object> payload;
        if (error instanceof com.checkba.service.platform.GatewayException gatewayError) {
            var kind = gatewayError.getKind();
            if (kind != com.checkba.service.platform.GatewayException.Kind.NOT_CONNECTED
                    && kind != com.checkba.service.platform.GatewayException.Kind.UNAUTHORIZED
                    && kind != com.checkba.service.platform.GatewayException.Kind.NO_CREDITS) return null;
            boolean needsCredits = kind == com.checkba.service.platform.GatewayException.Kind.NO_CREDITS;
            payload = new java.util.LinkedHashMap<>();
            payload.put("code", needsCredits ? 1 : com.checkba.service.account.AccountRequired.CODE);
            payload.put("gatewayKind", kind.name());
            payload.put("reason", needsCredits ? "no_credits" : "gateway");
            payload.put("message", needsCredits
                    ? com.checkba.service.account.TopUp.text("creditsUsedUp", "账户余额已用完，这次没有扣费，请充值后重试", "Your account balance has run out; this request wasn't charged. Top up and retry")
                    : LangText.branded("请登录 [[brand]] 账户后重试", "Sign in to your [[brand]] account and retry"));
        } else if (error instanceof com.checkba.service.account.AccountException accountError) {
            if (accountError.getKind() != com.checkba.service.account.AccountException.Kind.NOT_CONNECTED
                    && accountError.getKind() != com.checkba.service.account.AccountException.Kind.UNAUTHORIZED
                    && !"no_credits".equals(accountError.getReason())
                    && !"insufficient_credits".equals(accountError.getReason())
                    && !com.checkba.service.ai.CrossBorderConsentService.REASON.equals(accountError.getReason())) return null;
            payload = com.checkba.service.account.AccountRequired.envelope(accountError);
        } else {
            return null;
        }
        if (sseEmitterService != null && ctx != null && ctx.conversationId() != null) {
            sseEmitterService.send(ctx.conversationId(), "account_action_required",
                    cn.hutool.json.JSONUtil.toJsonStr(payload));
        }
        if (com.checkba.service.ai.tools.LegalTools.pkulawToolNames().contains(tool.spec().name())) {
            return new ToolResult(com.checkba.service.ai.tools.LegalTools.accountBlocked(String.valueOf(payload.get("message"))), tool, true);
        }
        return new ToolResult(payload.get("message") + LangText.of(
                "。本次已跳过该操作，请基于已有信息继续完成任务，不要重复调用。",
                ". This operation was skipped. Continue using the available information without retrying it."), tool, true);
    }

    private cn.hutool.json.JSONObject parseArgs(String toolName, String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return new cn.hutool.json.JSONObject();
        }
        try {
            return cn.hutool.json.JSONUtil.parseObj(argsJson);
        } catch (Exception e) {
            log.warn("Failed to parse the args of tool '{}' as JSON: {}, {}, endsWithBrace={}", toolName,
                    LogSafe.chars(argsJson), e.getClass().getSimpleName(), argsJson.stripTrailing().endsWith("}"));
            // 交给 execute() 转成可行动的工具错误回喂模型，而不是空参硬跑（F-16）
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private Object[] bindArguments(String toolName, Method method, cn.hutool.json.JSONObject args, ToolContext ctx) {
        Parameter[] params = method.getParameters();
        Object[] values = new Object[params.length];

        for (int i = 0; i < params.length; i++) {
            Parameter p = params[i];
            String paramName = p.getName();
            Object value;

            if (SERVER_CONTEXT_PARAMS.contains(paramName)) {
                value = fromContext(paramName, ctx, p.getType());
            } else if ("modelId".equals(paramName)) {
                // modelId：优先 LLM 显式指定，缺省回落到会话所选模型
                Object raw = rawArg(args, paramName);
                value = convert(isBlank(raw) ? null : raw, p.getType());
                if (value == null && ctx != null) {
                    value = ctx.modelId();
                }
            } else {
                Object raw = rawArg(args, paramName);
                if (isBlank(raw) && LEGACY_DEFAULTS.containsKey(toolName + "." + paramName)) {
                    raw = LEGACY_DEFAULTS.get(toolName + "." + paramName);
                }
                value = convert(raw, p.getType());
            }

            if (value == null && p.getType().isPrimitive()) {
                value = primitiveDefault(p.getType());
            }
            values[i] = value;
        }
        return values;
    }

    /**
     * 模型传了本工具没有的参数名（如把 color 写成 textColor）时，langchain 式绑定会静默丢掉它，
     * 工具照常成功、模型就以为改到了（office-tier1：Qwen「改成红色」只加粗了）。不拒绝调用——
     * 多余的无害键很常见——而是在结果末尾点名被忽略的参数与可用参数，让模型下一轮自己补上。
     */
    static String ignoredArgumentsNote(Method method, cn.hutool.json.JSONObject args, String out) {
        if (args == null || args.isEmpty() || out == null || out.startsWith("Error")) return "";
        java.util.Set<String> known = new java.util.LinkedHashSet<>();
        java.util.List<String> offered = new java.util.ArrayList<>();
        for (Parameter p : method.getParameters()) {
            known.add(p.getName());
            known.addAll(ARG_ALIASES.getOrDefault(p.getName(), List.of()));
            if (!SERVER_CONTEXT_PARAMS.contains(p.getName())) offered.add(p.getName());
        }
        java.util.List<String> ignored = new java.util.ArrayList<>();
        for (String key : args.keySet()) {
            if (!known.contains(key) && !SERVER_CONTEXT_PARAMS.contains(key)) ignored.add(key);
        }
        if (ignored.isEmpty()) return "";
        return "\n" + com.checkba.service.LangText.of(
                "[注意] 参数 " + String.join("、", ignored) + " 不是本工具的参数，已被忽略——想靠它们做的修改没有发生，需要的话换成正确参数重调。可用参数：" + String.join(", ", offered),
                "[Note] Argument(s) " + String.join(", ", ignored) + " are not parameters of this tool and were ignored; anything you meant them to change did NOT happen — re-call with the right parameter if needed. Valid parameters: " + String.join(", ", offered));
    }

    /** 显式空串是有效值；只有缺失/null 才尝试历史别名。 */
    private Object rawArg(cn.hutool.json.JSONObject args, String paramName) {
        Object raw = args.get(paramName);
        if (raw == null) {
            for (String alias : ARG_ALIASES.getOrDefault(paramName, List.of())) {
                Object aliased = args.get(alias);
                if (aliased != null) {
                    return aliased;
                }
            }
        }
        return raw;
    }

    private boolean isBlank(Object v) {
        return v == null || (v instanceof String s && s.isEmpty());
    }

    private Object fromContext(String paramName, ToolContext ctx, Class<?> targetType) {
        if (ctx == null) {
            return null;
        }
        Object value = switch (paramName) {
            case "projectId" -> ctx.projectId();
            case "conversationId" -> ctx.conversationId();
            case "userId" -> ctx.userId();
            default -> null;
        };
        return convert(value, targetType);
    }

    /**
     * 容错类型转换：处理 LLM 生成的 "null"/"None" 字符串、数字字符串、字符串布尔值等。
     * 转换失败返回 null（与旧 safeParseXxx 行为一致：记录日志、不抛异常）。
     */
    public static Object convert(Object raw, Class<?> targetType) {
        // JSON 字面量 null（{"fileId": null}）解析成 JSONNull，不是缺省也不是转换失败（dev-board#2238）
        if (raw == null || raw instanceof cn.hutool.json.JSONNull) {
            return null;
        }
        // LLM 常把缺省参数写成字符串 "null"/"None"——对非字符串目标统一归一为 null
        if (raw instanceof String s && targetType != String.class) {
            String trimmed = s.trim();
            if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) || "none".equalsIgnoreCase(trimmed)) {
                return null;
            }
        }
        try {
            if (targetType == String.class) {
                return raw instanceof String ? raw : String.valueOf(raw);
            }
            if (targetType == Long.class || targetType == long.class) {
                return raw instanceof Number n ? n.longValue() : Long.parseLong(raw.toString().trim());
            }
            if (targetType == Integer.class || targetType == int.class) {
                return raw instanceof Number n ? n.intValue() : Integer.parseInt(raw.toString().trim());
            }
            if (targetType == Double.class || targetType == double.class) {
                return raw instanceof Number n ? n.doubleValue() : Double.parseDouble(raw.toString().trim());
            }
            if (targetType == Boolean.class || targetType == boolean.class) {
                return raw instanceof Boolean b ? b : "true".equalsIgnoreCase(raw.toString().trim());
            }
            if (targetType == Map.class) {
                if (raw instanceof cn.hutool.json.JSONObject obj) {
                    return obj.toBean(Map.class);
                }
                return cn.hutool.json.JSONUtil.parseObj(raw.toString()).toBean(Map.class);
            }
            return raw;
        } catch (Exception e) {
            log.warn("Failed to convert tool arg '{}' to {}", LogSafe.chars(raw), targetType.getSimpleName());
            return null;
        }
    }

    private Object primitiveDefault(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0d;
        return null;
    }

    /**
     * 历史参数别名表（供 XML 协议解析器共用）。
     */
    public static List<String> aliasesFor(String paramName) {
        return ARG_ALIASES.getOrDefault(paramName, List.of());
    }

    /**
     * 是否为服务端注入参数（对 LLM 不可见，XML 解析器做位置参数映射时须跳过）。
     */
    public static boolean isServerContextParam(String paramName) {
        return SERVER_CONTEXT_PARAMS.contains(paramName);
    }
}
