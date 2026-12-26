// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 每个内置工具要什么权限、它的编号参数怎么核对——唯一一份声明，{@link ToolAccessPolicy} 按它执行。
 * 新加工具不登记，{@code ToolAccessTableTest} 就失败；没登记的工具按「写当前项目」处理。
 *
 * <p>格式：{@code ## 权限 [权限…] [: 理由]} 起一节；节内一行是几个没有编号参数的工具，或一个工具加
 * {@code 参数=核对方式}，{@code --} 后面写工具自己怎么核对。
 */
public final class ToolAccessTable {

    private ToolAccessTable() {}

    /** 所需权限。对话项目的工作成员（客户不算）这一条对所有工具都先查，见 ToolRegistry.worksOnProject。 */
    public enum Need {
        /** 对话项目的工作成员即可。 */
        PROJECT_READ,
        /** 写当前项目的数据：要项目写权限。 */
        PROJECT_WRITE,
        /** 会写东西、但不是当前项目的数据，或由工具自己按目标核对；必须写理由。 */
        SELF,
        /** 影响整个实例：要管理员（桌面单机本人即管理员）。 */
        ADMIN,
        /** 只在单人桌面版运行，由工具按 DesktopMode 判。 */
        DESKTOP
    }

    /** 编号参数的核对方式。 */
    public enum Check {
        /** 当前项目里未删除的文件或文件夹。 */
        FILE,
        /** 同上，一次多个（JSON 数组或逗号分隔），逐个都要符合。 */
        FILES,
        /** 本人能读的文件，可以在别的项目里（引用材料）。 */
        READABLE_FILE,
        /** 当前项目里的目标文件夹；缺省与 0 是项目根。 */
        FOLDER,
        /** 工具自己核对，方式写在行末。 */
        TOOL,
        /** 不是库里某条记录的编号：内容、键名，或已打开文档里的位置。 */
        DATA
    }

    public record Entry(Set<Need> needs, String reason, Map<String, Check> params, String note) {}

    private static final String TABLE = """
            ## PROJECT_READ
            capability_list list_contributed_templates ask_user list_matters calculate search_project_content
            courtlistener_verify_citation courtlistener_search_cases deadline_compute doc_list_project_files qichacha_query
            qichacha_equity_penetration qichacha_ipr retrieve_evidence law_search case_search law_recognition get_law_article
            litigation_reference meeting_list memory_list memory_search pptx_check_service ref_list tabular_list_tables tag_list
            list_tools vault_search version_status version_history version_changes search_web browse_url doc_view_pages
            doc_audit_structure doc_find_text doc_get_paragraph doc_get_outline doc_get_document_text doc_get_clauses
            doc_get_cursor_context doc_table_read doc_get_formatting doc_get_comments doc_list_revisions sheet_get_overview
            sheet_read_range sheet_select_range sheet_get_comments sheet_search doc_review_full_text slide_get_overview
            slide_get_page slide_read_notes slide_goto slide_table_read office_get_paragraphs office_get_outline office_get_clauses
            office_audit_structure office_get_text office_get_selection office_search office_get_formatting office_table_read
            office_get_comments office_excel_get_range office_excel_search office_excel_get_overview office_excel_select_range
            office_ppt_get_slides office_ppt_read_notes office_ppt_get_slide_details office_excel_get_comments office_get_revisions
            pptx_get_project_pages serviceProjectId=TOOL  -- PPT 服务的项目号须由当前项目生成
            list_matter_files matterId=TOOL  -- 案件须在这个助理的负责范围内（AssistantService.covers）
            read_matter_file matterId=TOOL fileId=TOOL  -- 案件须在负责范围内，文件须属于该案件
            list_matter_tasks matterId=TOOL  -- 案件须在这个助理的负责范围内
            list_attached_files messageId=TOOL afterId=DATA  -- 消息须是本人、本项目、本会话的
            casefile_crosscheck docFileId=FILE
            courtlistener_get_opinion clusterId=DATA opinionId=DATA
            compare_docx_summary baseFileId=READABLE_FILE revisedFileId=READABLE_FILE
            doc_list_evidence docFileId=TOOL fileId=TOOL sectionPath=DATA  -- 只当筛选条件，链接按当前项目查
            tushare_query paramsJson=DATA
            review_files folderPath=TOOL  -- 逐份按 canRead
            search_project_files dirPath=TOOL  -- 路径围栏在当前项目；scope=all 按 readFilterForProject
            read_file filePath=TOOL  -- 路径必须落在当前项目目录内
            list_files subPath=TOOL  -- 路径必须落在当前项目目录内
            extract_file_text fileId=READABLE_FILE
            meeting_get_transcript meetingId=TOOL  -- 录音按当前项目查，腾讯会议记录按本人查
            query_memory sourceFileId=TOOL  -- 只当筛选条件，记忆按当前项目与本人查
            memory_read path=TOOL  -- 空间由当前用户与项目决定（MemoryDocumentService）
            pdf_inspect fileId=FILE
            pdf_inspect_visual fileId=READABLE_FILE referenceFileId=READABLE_FILE
            pptx_inspect_format fileId=FILE
            ref_read ref=TOOL  -- 每个来源按本人核（ReferenceSourceService）
            tabular_query_table tableIdOrName=TOOL  -- 审阅表按当前项目取
            tabular_batch_preview tableIdOrName=TOOL colId=DATA  -- 审阅表按当前项目取
            task_list project=TOOL  -- 按项目称呼在本人能看的项目里找（ProjectTaskService.listForUser）
            docx_inspect_template fileIds=FILES
            vault_read path=TOOL  -- 本机知识库，只在桌面端
            doc_open_file fileId=FILE
            doc_select anchorId=DATA
            office_ppt_goto shapeId=DATA
            office_ppt_table_read shapeId=DATA

            ## PROJECT_WRITE
            doc_export_pdf update_project_info doc_restore_checkpoint version_commit version_pull doc_find_replace
            doc_replace_selection doc_modify_paragraph doc_insert_under_heading doc_delete_selection doc_format_selection
            doc_set_paragraph_format doc_set_numbering doc_format_table doc_table_set_cell doc_table_insert doc_table_delete
            doc_apply_standard_format doc_apply_style_profile doc_insert_toc doc_set_page_setup doc_undo doc_redo doc_revisions
            doc_edit_header_footer doc_insert_break doc_set_style sheet_format_cells sheet_set_borders sheet_set_row_col
            sheet_manage_sheets sheet_edit_rows_cols sheet_merge_cells sheet_sort_range sheet_set_autofilter sheet_freeze_panes
            sheet_conditional_format sheet_add_comment sheet_delete_comment sheet_set_data_validation sheet_add_chart
            sheet_find_replace sheet_define_name sheet_protect_sheet sheet_group_rows_cols sheet_add_pivot_table
            slide_set_transition slide_write_notes slide_set_shape_text slide_replace_text slide_add_page slide_delete_page
            slide_move_page slide_set_layout slide_add_text_box slide_add_shape slide_delete_shape slide_set_shape_geometry
            slide_format_text slide_format_shape slide_table_set_cell slide_set_hyperlink
            create_assignment sourceTaskId=TOOL matterId=TOOL  -- AssignmentTargets：案件须能写；sourceTaskId 须是该案件的事项
            generate_documents_batch recordsJson=DATA documentsJson=DATA signatureBlocksJson=DATA parentFolderId=FOLDER styleProfileJson=DATA
            create_file_from_template pluginId=DATA templateId=DATA parentFolderId=FOLDER
            doc_start_stream fileId=FILE parentFolderId=FOLDER
            slide_create_file parentFolderId=FOLDER
            sheet_create_file parentFolderId=FOLDER
            write_file parentFolderId=FOLDER fileId=FILE
            write_docx parentFolderId=FOLDER styleProfileJson=DATA
            move_files movesJson=TOOL  -- 每一条都只在当前项目的路径索引里找
            move_to_trash targetsJson=TOOL  -- 每一项都核属于当前项目
            create_folder parentFolderId=FOLDER
            rename_project_file fileId=FILE
            copy_files fileIds=FILES targetFolderId=FOLDER
            litigation_timeline_render parentFolderId=FOLDER modelFilesJson=DATA
            litigation_render semanticMapJson=DATA parentFolderId=FOLDER
            pdf_highlight fileId=FILE
            pdf_annotate fileId=FILE
            pdf_redact fileId=FILE textsJson=DATA
            pdf_replace_text fileId=FILE
            pdf_merge fileIdsJson=FILES
            pdf_delete_pages fileId=FILE
            pdf_pages fileId=FILE
            pdf_add_page_numbers fileId=FILE
            pdf_to_word fileId=FILE parentId=FOLDER
            pptx_export_editable serviceProjectId=TOOL modelId=DATA  -- PPT 服务的项目号须由当前项目生成
            tag_file fileId=FILE
            tag_remove_from_file fileId=FILE
            task_update taskId=TOOL  -- 事项须属于当前项目
            dd_export docFileId=FILE
            compare_docx_redline baseFileId=FILE revisedFileId=FILE
            doc_link_evidence docFileId=FILE anchorId=DATA targetsJson=TOOL  -- 底稿逐条核属于当前项目
            evidence_verify docFileId=FILE linkKey=TOOL  -- 链接按当前项目查，写回前核写权限
            image_generate_asset requestKey=DATA parentFolderId=FOLDER
            image_get_generation generationId=TOOL  -- 任务按本人与当前项目查
            pptx_generate parentId=FOLDER
            tabular_batch_apply previewId=TOOL tableIdOrName=TOOL  -- 预览绑定项目与表
            tabular_batch_undo batchId=TOOL tableIdOrName=TOOL  -- 批次绑定项目与表
            tabular_generate_dd_report tableIdOrName=TOOL folderPath=TOOL filteredFileIds=TOOL  -- 审阅表与文件按当前项目取
            text_find_replace fileId=FILE
            version_restore ref=TOOL  -- 版本按当前项目的仓库查
            web_verify_import fileId=FILE docFileId=FILE
            doc_insert_at_cursor anchorId=DATA
            doc_replace_at_anchor anchorId=DATA
            doc_insert_table rowsJson=DATA
            doc_add_comment anchorId=DATA
            doc_add_comments commentsJson=DATA
            doc_update_comment commentId=DATA
            doc_delete_comment commentId=DATA
            doc_insert_note anchorId=DATA
            doc_set_hyperlink anchorId=DATA
            doc_insert_image fileId=FILE
            sheet_write_cells rowsJson=DATA
            sheet_add_image fileId=FILE
            slide_add_chart categoriesJson=DATA seriesJson=DATA
            slide_format_chart seriesColorsJson=DATA showGrid=DATA
            slide_add_table rowsJson=DATA
            slide_table_set_style columnWidthsJson=DATA rowHeightsJson=DATA
            slide_add_image fileId=READABLE_FILE

            ## SELF : 改的是本人 Office / WPS 里打开的文档，不写项目文件
            office_ppt_set_transition office_apply_style_profile office_replace_nth_match office_replace_text office_insert_text
            office_add_comment office_format_text office_set_paragraph_format office_set_numbering office_format_table
            office_apply_standard_format office_table_set_cell office_table_insert office_table_delete office_insert_break
            office_set_hyperlink office_edit_header_footer office_insert_toc office_set_page_setup office_excel_replace
            office_excel_format_cells office_excel_set_borders office_excel_edit_rows_cols office_excel_merge_cells
            office_excel_sort_range office_excel_manage_sheets office_excel_freeze_panes office_excel_set_autofilter
            office_excel_conditional_format office_ppt_write_notes office_ppt_add_slide office_ppt_delete_slide
            office_ppt_add_text_box office_ppt_move_slide office_ppt_add_shape office_excel_add_comment
            office_excel_update_comment office_excel_delete_comment office_excel_set_data_validation office_excel_add_chart
            office_excel_define_name office_excel_protect_sheet office_excel_group_rows_cols office_revisions office_insert_note
            office_apply_style office_manage_content_control office_set_document_properties office_ppt_set_hyperlink
            office_ppt_add_image fileId=FILE
            office_ppt_add_chart categoriesJson=DATA seriesJson=DATA
            office_ppt_format_chart seriesColorsJson=DATA showGrid=DATA
            office_file fileId=FILE
            office_replace_batch editsJson=DATA
            office_add_comments commentsJson=DATA
            office_pass_step editsJson=DATA
            office_insert_table rowsJson=DATA
            office_update_comment commentId=DATA
            office_delete_comment commentId=DATA
            office_excel_set_values valuesJson=DATA
            office_ppt_set_shape_text shapeId=DATA
            office_ppt_set_shape_geometry shapeId=DATA
            office_ppt_format_shape shapeId=DATA
            office_ppt_set_layout layoutId=DATA
            office_ppt_replace_text shapeId=DATA
            office_ppt_table_set_style shapeId=DATA
            office_ppt_format_text shapeId=DATA
            office_ppt_delete_shape shapeId=DATA
            office_excel_add_pivot_table rowFieldsJson=DATA valueFieldsJson=DATA
            office_insert_image fileId=FILE
            office_ppt_add_table rowsJson=DATA
            office_ppt_table_set_cell shapeId=DATA
            ref_edit ref=TOOL argsJson=DATA  -- 窗格按本人查

            ## SELF : 只影响本次对话（子任务里的工具逐个再过这道检查）
            todo_write dispatch_subtask
            litigation_timeline_start materialFileIds=TOOL  -- 逐个核属于当前项目，不合格的跳过
            litigation_timeline_step modelFilesJson=DATA
            litigation_checkpoint semanticMapJson=DATA
            use_skill skillId=DATA

            ## SELF : 本人的记忆与设备
            assistant_remember
            assistant_forget memoryId=TOOL  -- 只认当前助理自己的记忆
            ref_open ref=TOOL  -- 设备按本人查

            ## SELF : 个人记忆属于本人；写项目记忆时工具核项目写权限
            save_memory key=DATA sourceFileId=FILE
            memory_write path=TOOL expectedRevision=TOOL  -- 空间由当前用户与项目决定；项目空间要写权限
            memory_edit path=TOOL expectedRevision=TOOL  -- 空间由当前用户与项目决定；项目空间要写权限
            memory_delete path=TOOL expectedRevision=TOOL  -- 空间由当前用户与项目决定；项目空间要写权限

            ## SELF : 目标项目由参数点名，工具按该项目的写权限核
            task_create fileId=TOOL fileIds=TOOL assigneeId=TOOL project=TOOL  -- 项目按本人能写的找；文件与负责人须属于该项目

            ## SELF : 只改 PPT 服务里的大纲，不写项目文件
            pptx_outline serviceProjectId=TOOL  -- PPT 服务的项目号须由当前项目生成；大纲不是本项目的数据

            ## ADMIN
            capability_install planId=TOOL  -- 只认本次运行里上一步生成的计划，没有或已过期就拒绝，能否自动安装在安装时再判一次
            capability_select ref=DATA
            create_skill id=DATA

            ## ADMIN PROJECT_WRITE
            plugin_dev_install folderId=FILE
            plugin_dev_scaffold pluginId=DATA

            ## DESKTOP
            run_python
            """;

    public static final Map<String, Entry> ENTRIES = parse();

    private static Map<String, Entry> parse() {
        Map<String, Entry> out = new LinkedHashMap<>();
        Set<Need> needs = Set.of();
        String reason = null;
        for (String raw : TABLE.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            if (line.startsWith("## ")) {
                String[] head = line.substring(3).split(" : ", 2);
                needs = EnumSet.noneOf(Need.class);
                for (String n : head[0].strip().split(" ")) needs.add(Need.valueOf(n));
                reason = head.length > 1 ? head[1].strip() : null;
                continue;
            }
            String[] parts = line.split("  -- ", 2);
            Map<String, Check> params = new LinkedHashMap<>();
            java.util.List<String> names = new java.util.ArrayList<>();
            for (String word : parts[0].strip().split(" ")) {
                int eq = word.indexOf('=');
                if (eq < 0) names.add(word);
                else params.put(word.substring(0, eq), Check.valueOf(word.substring(eq + 1)));
            }
            for (String name : names) {
                if (out.put(name, new Entry(needs, reason, params, parts.length > 1 ? parts[1].strip() : null)) != null) {
                    throw new IllegalStateException("Declared twice: " + name);
                }
            }
        }
        return java.util.Collections.unmodifiableMap(out);
    }
}
