// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.List;
import java.util.Set;

/**
 * 网页版客户端（{@link ClientCapabilityService.Capability#WEB}）的工具面：<b>白名单</b>，不是黑名单
 *（W1 设计 §4.2 / §4.6，readiness/w1/W1-design.md）。
 *
 * <p>网页工作台（官网 {@code /web/}）跑在浏览器里：编辑器是同一个 LOWA 执行器
 *（{@code createIframeEditorExecutor}），但只开 DOCX；没有本机文件夹、终端、Python、git、
 * PPT 服务、浏览器面板，也没有 Office 任务窗格。远端执行类工具在客户端没有执行器时就是
 * 30 秒超时死路径，所以 WEB 档只放这里点名的工具，<b>其余一律不可见</b>（含插件工具，
 * 见 {@link ClientCapabilityService#isToolVisible}）。
 *
 * <p><b>每个已注册的内置工具都必须在这里被归类</b>（三张表之一，或命中 {@link #DENIED_PREFIXES}）：
 * {@code ClientCapabilityWebSurfaceTest} 枚举真实注册表，新增工具没归类就红——新工具不会
 * 悄悄漏到网页上，也不会悄悄缺席。
 */
public final class WebClientToolSurface {

    private WebClientToolSurface() {
    }

    /**
     * 由网页里的编辑器执行的 Writer 工具：经 {@code client_action editor_command} 下发到浏览器 iframe LOWA，
     * 发出的每个编辑器 action 都必须在网页 vendor 版本导出的执行器能力清单里
     *（{@code ClientCapabilityWebEditorActionsTest} 逐工具映射到 action，对拍
     * {@code src/test/resources/web-client/editor-capabilities.json}）。仍受活跃文档类型闸约束。
     *
     * <p>W1 只开 DOCX：{@code sheet_* / slide_*} 等 W2。不在这里的 doc_* 见 {@link #DENIED_TOOLS}。
     */
    public static final Set<String> EDITOR_EXECUTED_TOOLS = Set.of(
            // 看
            "doc_get_document_text", "doc_get_clauses", "doc_get_paragraph", "doc_get_outline",
            "doc_get_cursor_context", "doc_get_formatting", "doc_get_comments", "doc_audit_structure",
            "doc_list_revisions", "doc_table_read",
            // 找 / 选
            "doc_find_text", "doc_select",
            // 改（带修订）
            "doc_replace_at_anchor", "doc_replace_selection", "doc_find_replace", "doc_insert_at_cursor",
            "doc_insert_under_heading", "doc_modify_paragraph", "doc_delete_selection", "doc_insert_break",
            "doc_insert_note", "doc_insert_image", "doc_insert_table", "doc_insert_toc", "doc_set_hyperlink",
            "doc_undo", "doc_redo",
            // 格式
            "doc_format_selection", "doc_set_paragraph_format", "doc_set_style", "doc_set_numbering",
            "doc_set_page_setup", "doc_edit_header_footer", "doc_format_table", "doc_apply_standard_format",
            "doc_apply_style_profile",
            // 表格
            "doc_table_insert", "doc_table_set_cell", "doc_table_delete",
            // 批注与修订
            "doc_add_comment", "doc_add_comments", "doc_update_comment", "doc_delete_comment", "doc_revisions",
            // 证据链接（经 EvidenceAnchorService 在编辑器里套书签与超链接）
            "doc_link_evidence");

    /**
     * 桌面端由<b>宿主页面</b>而不是编辑器处理的 doc_* 工具：它们发的不是编辑器 action，网页客户端
     *（W1 P5）要自己实现对应的宿主处理器——
     * {@code doc_open_file} → {@code client_action doc_open_file}；
     * {@code doc_start_stream} → {@code editor_command doc_open_file_sync}（宿主拦截）+ {@code doc_stream_*}；
     * {@code doc_restore_checkpoint} → {@code client_action doc_checkpoint_restore}。
     * 它们仍过活跃文档类型闸（三个都在 kind 无关表里）。
     */
    public static final Set<String> HOST_HANDLED_TOOLS = Set.of(
            "doc_open_file", "doc_start_stream", "doc_restore_checkpoint");

    /** 编辑器路由的工具（编辑器执行 ∪ 宿主处理）：可见性按白名单且过活跃文档类型闸。 */
    public static final Set<String> EDITOR_TOOLS = union(EDITOR_EXECUTED_TOOLS, HOST_HANDLED_TOOLS);

    /** 纯后端工具（在云后端执行，不依赖任何客户端执行器或本机环境）。 */
    public static final Set<String> BACKEND_TOOLS = Set.of(
            // 带 doc_ 前缀但纯后端：项目文件权威清单、证据链接清单（只查库，不经编辑器桥）
            "doc_list_project_files", "doc_list_evidence",
            // 编排
            "ask_user", "list_tools", "use_skill", "dispatch_subtask", "todo_write", "list_attached_files",
            // 项目文件
            "read_file", "extract_file_text", "list_files", "search_project_files", "search_project_content", "review_files",
            "write_docx", "generate_documents_batch", "write_file", "create_folder", "copy_files", "move_files", "rename_project_file",
            "move_to_trash", "update_project_info", "create_file_from_template", "list_contributed_templates",
            "docx_inspect_template", "compare_docx_summary", "web_verify_import", "dd_export",
            // PDF（纯后端读与产出新文件；改原文件的 pdf_* 声明了 LOWA，在拒绝表里）
            "pdf_inspect", "pdf_inspect_visual", "pdf_pages", "pdf_merge", "pdf_delete_pages",
            "pdf_add_page_numbers",
            // 法规、检索与外部数据
            "law_search", "law_recognition", "get_law_article", "case_search", "search_web", "browse_url",
            "courtlistener_verify_citation", "courtlistener_search_cases", "courtlistener_get_opinion",
            "qichacha_query", "qichacha_ipr", "qichacha_equity_penetration", "tushare_query", "calculate",
            // 记忆与证据
            "memory_list", "memory_read", "memory_search", "memory_write", "memory_edit", "memory_delete",
            "save_memory", "query_memory", "retrieve_evidence", "evidence_verify",
            "casefile_crosscheck",
            // 事务
            "deadline_compute", "tag_file", "tag_list", "tag_remove_from_file", "task_create", "task_list",
            "task_update",
            // 表格审阅（纯后端查表、批量标色/归类与生成 Word 尽调报告，dev-board#2557）
            "tabular_list_tables", "tabular_query_table", "tabular_batch_preview", "tabular_batch_apply",
            "tabular_batch_undo", "tabular_generate_dd_report");

    /**
     * 点名拒绝的内置工具（设计 §4.2「W2 再评估」与「永不」两行）。前缀族见 {@link #DENIED_PREFIXES}。
     */
    public static final Set<String> DENIED_TOOLS = Set.of(
            // 编辑器里的视觉/导出与修订比对：要编辑器隐藏引擎或画面导出（W2 再评估）
            "doc_view_pages", "doc_export_pdf", "compare_docx_redline",
            // 逐段全文审查（dev-board#1902）：一次并行派十几个子 Agent 读编辑器，网页执行器未验证（W2 再评估）
            "doc_review_full_text",
            // 纯文本标签（text_*）：网页没有文本标签
            "text_find_replace",
            // 改原 PDF：收尾要在编辑器里打开/重载 PDF，网页不开 PDF
            "pdf_highlight", "pdf_annotate", "pdf_redact", "pdf_replace_text", "pdf_to_word",
            // PPT 素材生成（slides 类目）
            "image_generate_asset", "image_get_generation",
            // 会议录音 / 腾讯会议：桌面专属
            "meeting_list", "meeting_get_transcript",
            // 本机执行与扩展：Python 沙箱、把 skill 写到本机
            "run_python", "create_skill",
            // 团队知识库（A3）：vault 是桌面本机文件夹，网页没有
            "vault_search", "vault_read",
            // 交办（dev-board#2509）：后台引擎只在桌面端跑
            "create_assignment",
            // 助理（dev-board#2588）：只在桌面端的助理对话里有
            "list_matters", "list_matter_files", "read_matter_file", "list_matter_tasks",
            "assistant_remember", "assistant_forget");

    /**
     * 整族拒绝的前缀：Office 任务窗格（office_*）、参考来源（ref_*，只为任务窗格服务）、
     * 表格与演示（sheet_* / slide_*，W2）、PPT 服务（pptx_*，云端没有）、诉讼可视化出图（litigation_*）、
     * 项目版本库（version_*，git）、插件开发与能力安装（plugin_dev_* / capability_*）。
     */
    public static final List<String> DENIED_PREFIXES = List.of(
            "office_", "ref_", "sheet_", "slide_", "pptx_", "litigation_", "version_", "plugin_dev_",
            "capability_");

    private static Set<String> union(Set<String> a, Set<String> b) {
        java.util.Set<String> all = new java.util.HashSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }

    /** 内置工具在 WEB 档是否可见（插件工具另走 manifest 声明，见 {@link ClientCapabilityService}）。 */
    static boolean allowsBuiltin(String toolName) {
        return EDITOR_TOOLS.contains(toolName) || BACKEND_TOOLS.contains(toolName);
    }

    /** 被显式拒绝（点名或前缀族）。 */
    static boolean denies(String toolName) {
        if (DENIED_TOOLS.contains(toolName)) {
            return true;
        }
        for (String prefix : DENIED_PREFIXES) {
            if (toolName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
