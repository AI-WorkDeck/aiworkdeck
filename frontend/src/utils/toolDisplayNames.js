// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// toolDisplayNames.js — 工具代号 → 人性化名称（按软件语言环境取 zh/en）。
//
// 卡片里的「search_web」「doc_open_file」对律师用户是噪音；这里维护一份与后端
// @ToolMeta(displayName) 对齐的映射（后端元数据不随 SSE 下发，前端只能自备一份）。
// 后端新增工具时同步补一行；未收录的代号按 snake_case → 空格分词兜底展示。
// wps_* 是 doc_* 的灰度别名（PR#87），查表前先归一化。

import { t } from '@/i18n'

import { isEnglish } from '@/utils/appLanguage.js'

const LOCALIZED_NAMES = {
  "courtlistener_verify_citation": "courtlistener.verifyTool",
  "courtlistener_search_cases": "courtlistener.searchTool",
  "courtlistener_get_opinion": "courtlistener.opinionTool",
  "deadline_compute": "editor.officeToolNames.deadline_compute",
  "list_attached_files": "editor.officeToolNames.listAttachedFiles",
  "case_search": "legalReference.caseSearch",
  "office_ppt_add_image": "editor.officeToolNames.office_ppt_add_image",
  "office_ppt_add_chart": "editor.officeToolNames.office_ppt_add_chart",
  "office_ppt_format_chart": "editor.officeToolNames.office_ppt_format_chart",
  "office_ppt_set_transition": "editor.officeToolNames.office_ppt_set_transition",
  "office_file_create": "editor.officeToolNames.office_file_create",
  "office_file_save": "editor.officeToolNames.office_file_save",
  "office_file_export_pdf": "editor.officeToolNames.office_file_export_pdf",
  "office_file_open": "editor.officeToolNames.office_file_open",
  "office_ppt_goto": "editor.officeToolNames.office_ppt_goto",
  "office_ppt_set_layout": "editor.officeToolNames.office_ppt_set_layout",
  "office_get_paragraphs": "editor.officeToolNames.office_get_paragraphs",
  "office_get_outline": "editor.officeToolNames.office_get_outline",
  "office_get_clauses": "editor.officeToolNames.office_get_clauses",
  "office_replace_nth_match": "editor.officeToolNames.office_replace_nth_match",
  "office_apply_style_profile": "editor.officeToolNames.office_apply_style_profile",
  "office_ppt_table_set_style": "editor.officeToolNames.office_ppt_table_set_style",
  "office_ppt_read_notes": "editor.officeToolNames.office_ppt_read_notes",
  "office_ppt_write_notes": "editor.officeToolNames.office_ppt_write_notes",
  "office_audit_structure": "editor.officeToolNames.office_audit_structure",
  "tabular_list_tables": "editor.officeToolNames.tabular_list_tables",
  "tabular_query_table": "editor.officeToolNames.tabular_query_table",
  "tabular_batch_preview": "editor.officeToolNames.tabular_batch_preview",
  "tabular_batch_apply": "editor.officeToolNames.tabular_batch_apply",
  "tabular_batch_undo": "editor.officeToolNames.tabular_batch_undo",
  "doc_add_comments": "editor.officeToolNames.doc_add_comments",
  "office_add_comments": "editor.officeToolNames.office_add_comments",
  "tabular_generate_dd_report": "editor.officeToolNames.tabular_generate_dd_report"
}

const NAMES = {
  // tool-system-v2 V4 合并后的新名（旧名条目保留：老会话过程卡与兼容壳期内的调用仍显示友好名）
  doc_revisions: { zh: '处置修订', en: 'Resolve revisions' },
  office_revisions: { zh: '处置修订', en: 'Resolve revisions' },
  doc_update_comment: { zh: '更新批注', en: 'Update comment' },
  office_update_comment: { zh: '更新批注', en: 'Update comment' },
  office_excel_update_comment: { zh: '更新批注', en: 'Update comment' },
  doc_table_insert: { zh: '插入表格行列', en: 'Insert table rows/columns' },
  doc_table_delete: { zh: '删除表格行列', en: 'Delete table rows/columns' },
  office_table_insert: { zh: '插入表格行列', en: 'Insert table rows/columns' },
  office_table_delete: { zh: '删除表格行列', en: 'Delete table rows/columns' },
  doc_insert_note: { zh: '插入脚注尾注', en: 'Insert footnote/endnote' },
  office_insert_note: { zh: '插入脚注尾注', en: 'Insert footnote/endnote' },
  doc_select: { zh: '选中定位', en: 'Select or move cursor' },
  pdf_pages: { zh: 'PDF页面操作', en: 'PDF page operations' },
  office_file: { zh: '宿主文件操作', en: 'Host file action' },
  pptx_outline: { zh: 'PPT大纲', en: 'PPT outline' },
  move_files: { zh: '移动文件', en: 'Move files' },
  // 注：tool-system-v2 V3 已删除 22 个长期隐藏工具（get_user_profile、read_document、pptx_open_file 等），
  // 它们在下面保留的条目是 history-only：只为老会话的过程卡继续显示友好名，不对应任何现存工具。
  // 计划 / 项目
  todo_write: { zh: '更新任务清单', en: 'Update plan' },
  ask_user: { zh: '向用户提问', en: 'Ask the user' },
  get_project_context: { zh: '获取项目信息', en: 'Get project context' },
  update_project_info: { zh: '更新项目信息', en: 'Update project info' },
  get_conversation_summary: { zh: '回顾会话记录', en: 'Recall conversation' },
  list_project_folders: { zh: '列出项目文件夹', en: 'List folders' },
  version_status: { zh: '查看版本状态', en: 'Check version status' },
  version_history: { zh: '查看版本历史', en: 'View version history' },
  version_changes: { zh: '查看版本变更', en: 'View changed files' },
  version_commit: { zh: '提交项目改动', en: 'Commit project changes' },
  version_pull: { zh: '取回云端最新版本', en: 'Get latest cloud version' },
  version_restore: { zh: '恢复历史版本', en: 'Restore a past version' },
  // 日程/日历（dev-board #53）：项目级任务/里程碑，与上面 todo_write 的
  // AI 单次工作步骤条是两个概念，不要合并成一个分组。
  task_create: { zh: '创建日程任务', en: 'Create task' },
  task_list: { zh: '查询日程任务', en: 'List tasks' },
  deadline_compute: { zh: '计算法定期限', en: 'Compute deadline' },
  task_update: { zh: '修改日程任务', en: 'Update task' },
  create_assignment: { zh: '设置交办', en: 'Set up standing instruction' },
  // 助理对话（dev-board#2588）
  list_matters: { zh: '查看负责的案件', en: 'List matters' },
  list_matter_files: { zh: '查看案件文件', en: 'List matter files' },
  read_matter_file: { zh: '读取案件文件', en: 'Read matter file' },
  list_matter_tasks: { zh: '查看案件日程', en: 'View matter schedule' },
  assistant_remember: { zh: '记一条', en: 'Remember' },
  assistant_forget: { zh: '忘掉一条', en: 'Forget' },
  // 网络
  search_web: { zh: '网络搜索', en: 'Web search' },
  browse_url: { zh: '浏览网页', en: 'Browse page' },
  deep_search: { zh: '深度检索', en: 'Deep search' },
  search_knowledge_base: { zh: '搜索知识库', en: 'Search knowledge base' },
  // 企业与金融数据。P4 起是 Java 侧一等工具（原来由 AI 写 Python 脚本直连上游，
  // platform 档下没有可注入的凭证，失败会表现成「查不到数据」而不是「未配置」）。
  // 文案与后端 @ToolMeta(displayName) 逐字对齐，两侧有护栏用例钉着，别改措辞。
  qichacha_query: { zh: '查询企业工商信息', en: 'Company registry lookup' },
  qichacha_ipr: { zh: '查询企业知识产权', en: 'Company IP lookup' },
  qichacha_equity_penetration: { zh: '股权穿透计算', en: 'Equity penetration' },
  calculate: { zh: '计算器', en: 'Calculator' },
  tushare_query: { zh: '查询金融数据', en: 'Financial data lookup' },
  // 法律
  law_search: { zh: '检索法规', en: 'Search regulations' },
  law_search_keyword: { zh: '关键词搜索法规', en: 'Keyword law search' },
  law_recognition: { zh: '法条识别与溯源', en: 'Identify citations' },
  get_law_article: { zh: '查询法条', en: 'Look up article' },
  // 文件
  read_document: { zh: '读取文档', en: 'Read document' },
  search_project_files: { zh: '搜索项目文件', en: 'Search files' },
  search_across_projects: { zh: '跨项目搜索文件', en: 'Search files across projects' },
  search_project_content: { zh: '搜索文件内容', en: 'Search file contents' },
  review_files: { zh: '逐份核查文件', en: 'Review every file' },
  search_across_projects: { zh: '跨项目检索', en: 'Search across projects' },
  read_file: { zh: '读取文件', en: 'Read file' },
  extract_file_text: { zh: '提取文档全文', en: 'Extract document text' },
  list_files: { zh: '列出文件', en: 'List files' },
  list_contributed_templates: { zh: '列出插件模板', en: 'List contributed templates' },
  create_file_from_template: { zh: '从模板新建文件', en: 'Create file from template' },
  write_file: { zh: '写入文件', en: 'Write file' },
  write_docx: { zh: '生成Word文档', en: 'Create Word doc' },
  generate_documents_batch: { zh: '批量生成Word文档', en: 'Batch-generate Word docs' },
  // 模板画像（TemplateTools，dev-board#110）
  docx_inspect_template: { zh: '学习模板格式', en: 'Learn template style' },
  // 纯文本直读直写（TextFileEditTools，dev-board#37）
  text_write_file: { zh: '写入文本文件', en: 'Write text file' },
  text_find_replace: { zh: '文本查找替换', en: 'Text find and replace' },
  // 插件开发形态（PluginDevTools，dev-board#61）
  capability_list: { zh: '查看能力实现', en: 'List capabilities' },
  capability_install: { zh: '安装能力包', en: 'Install capability' },
  capability_apply: { zh: '执行能力升级', en: 'Apply capability upgrade' },
  capability_select: { zh: '切换能力实现', en: 'Switch capability' },
  plugin_dev_scaffold: { zh: '创建插件骨架', en: 'Scaffold plugin' },
  plugin_dev_install: { zh: '安装插件到本机', en: 'Install plugin locally' },
  scan_files: { zh: '扫描项目文件', en: 'Scan files' },
  delete_file: { zh: '删除文件', en: 'Delete file' },
  move_file: { zh: '移动文件', en: 'Move file' },
  create_folder: { zh: '新建文件夹', en: 'Create folder' },
  rename_project_file: { zh: '重命名文件', en: 'Rename file' },
  move_project_file: { zh: '移动文件', en: 'Move file' },
  move_files_batch: { zh: '批量移动文件', en: 'Move files (batch)' },
  move_to_trash: { zh: '移入回收站', en: 'Move to recycle bin' },
  copy_files: { zh: '复制文件', en: 'Copy files' },
  // 标签（TagTools，标签类型维度 dev-board#63）
  tag_list: { zh: '查看项目标签', en: 'List tags' },
  tag_file: { zh: '给文件打标签', en: 'Tag file' },
  tag_remove_from_file: { zh: '移除文件标签', en: 'Untag file' },
  // 记忆
  memory_list: { zh: '查看记忆目录', en: 'List memories' },
  memory_read: { zh: '读取记忆', en: 'Read memory' },
  memory_search: { zh: '搜索记忆', en: 'Search memory' },
  memory_write: { zh: '写入记忆', en: 'Write memory' },
  memory_edit: { zh: '修改记忆', en: 'Edit memory' },
  memory_delete: { zh: '删除记忆', en: 'Delete memory' },
  save_memory: { zh: '保存记忆', en: 'Save memory' },
  vault_search: { zh: '搜索团队知识库', en: 'Search Team Vault' },
  vault_read: { zh: '读取团队知识库笔记', en: 'Read Team Vault note' },
  query_memory: { zh: '检索记忆', en: 'Query memory' },
  retrieve_evidence: { zh: '检索证据', en: 'Retrieve evidence' },
  get_user_profile: { zh: '获取用户画像', en: 'Get user profile' },
  // 子任务 / Python
  dispatch_subtask: { zh: '委派子任务', en: 'Delegate subtask' },
  // 工具目录（dev-board#810 渐进披露）：模型查「还有哪些工具」时走它
  list_tools: { zh: '查看工具目录', en: 'Browse tool catalog' },
  // 调用技能（dev-board#1065）：模型自己决定按某个 skill 的流程干活时走它
  use_skill: { zh: '调用技能', en: 'Use a skill' },
  // 一句话写 Skill：把用户描述的流程落成本机 skill
  create_skill: { zh: '创建 Skill', en: 'Create a skill' },
  run_python: { zh: '执行Python代码', en: 'Run Python' },
  // 文档编辑（LibreOffice 拟人式原语）
  doc_list_project_files: { zh: '列出项目文件', en: 'List project files' },
  doc_open_file: { zh: '打开文档', en: 'Open document' },
  doc_start_stream: { zh: '流式写入文档', en: 'Stream to document' },
  doc_get_document_text: { zh: '通读文档', en: 'Read document text' },
  doc_get_clauses: { zh: '识别合同条款', en: 'Map contract clauses' },
  doc_audit_structure: { zh: '结构审计', en: 'Audit contract structure' },
  doc_review_full_text: { zh: '逐段全文审查', en: 'Review full text by section' },
  doc_get_outline: { zh: '获取文档大纲', en: 'Get outline' },
  doc_get_selection: { zh: '读取选区', en: 'Read selection' },
  doc_get_cursor_context: { zh: '查看光标位置', en: 'Inspect cursor' },
  doc_get_paragraph: { zh: '读取段落', en: 'Read paragraph' },
  doc_goto: { zh: '跳转光标', en: 'Move cursor' },
  doc_set_selection: { zh: '设置选区', en: 'Set selection' },
  doc_find_text: { zh: '查找定位', en: 'Find in document' },
  doc_find_replace: { zh: '查找替换', en: 'Find & replace' },
  doc_replace_nth_match: { zh: '替换指定匹配', en: 'Replace match' },
  doc_delete_match: { zh: '删除匹配文本', en: 'Delete match' },
  doc_delete_text: { zh: '删除文本', en: 'Delete text' },
  doc_replace_selection: { zh: '替换选区', en: 'Replace selection' },
  doc_insert_at_cursor: { zh: '插入文本', en: 'Insert text' },
  doc_modify_paragraph: { zh: '修改段落', en: 'Edit paragraph' },
  doc_insert_under_heading: { zh: '标题下插入', en: 'Insert under heading' },
  doc_export_pdf: { zh: '导出为PDF', en: 'Export to PDF' },
  doc_search_related_docs: { zh: '搜索相关文档', en: 'Find related docs' },
  doc_select_anchor: { zh: '选中定位点', en: 'Select anchor' },
  doc_select_paragraph: { zh: '选中段落', en: 'Select paragraph' },
  doc_collapse_cursor: { zh: '收起光标', en: 'Collapse cursor' },
  doc_replace_at_anchor: { zh: '锚点替换', en: 'Replace at anchor' },
  doc_delete_selection: { zh: '删除选区', en: 'Delete selection' },
  doc_format_selection: { zh: '设置文字格式', en: 'Format text' },
  doc_set_paragraph_format: { zh: '设置段落格式', en: 'Format paragraph' },
  doc_set_numbering: { zh: '设置编号', en: 'Set numbering' },
  doc_format_table: { zh: '设置表格格式', en: 'Format table' },
  doc_insert_table: { zh: '插入表格', en: 'Insert table' },
  doc_table_read: { zh: '读取表格', en: 'Read table' },
  doc_table_set_cell: { zh: '修改单元格', en: 'Edit table cell' },
  doc_table_add_row: { zh: '插入表格行', en: 'Add table row' },
  doc_table_delete_row: { zh: '删除表格行', en: 'Delete table row' },
  doc_table_add_col: { zh: '插入表格列', en: 'Add table column' },
  doc_table_delete_col: { zh: '删除表格列', en: 'Delete table column' },
  doc_get_formatting: { zh: '读取格式', en: 'Read formatting' },
  doc_apply_standard_format: { zh: '应用标准格式', en: 'Apply standard format' },
  doc_apply_style_profile: { zh: '套用模板画像', en: 'Apply style profile' },
  doc_insert_toc: { zh: '插入目录', en: 'Insert table of contents' },
  doc_set_page_setup: { zh: '页面设置', en: 'Page setup' },
  doc_undo: { zh: '撤销修改', en: 'Undo' },
  doc_redo: { zh: '重做修改', en: 'Redo' },
  doc_add_comment: { zh: '添加批注', en: 'Add comment' },
  doc_debug_revisions: { zh: '检查修订记录', en: 'Inspect revisions' },
  doc_restore_checkpoint: { zh: '恢复文档快照', en: 'Restore snapshot' },
  // Word 二期批注/修订/结构面（能力矩阵 §4.2）
  doc_get_comments: { zh: '查看批注', en: 'View comments' },
  doc_reply_comment: { zh: '回复批注', en: 'Reply to comment' },
  doc_resolve_comment: { zh: '解决批注', en: 'Resolve comment' },
  doc_delete_comment: { zh: '删除批注', en: 'Delete comment' },
  doc_list_revisions: { zh: '查看修订', en: 'List revisions' },
  doc_accept_revision: { zh: '接受修订', en: 'Accept revision' },
  doc_reject_revision: { zh: '拒绝修订', en: 'Reject revision' },
  doc_accept_all_revisions: { zh: '接受全部修订', en: 'Accept all revisions' },
  doc_reject_all_revisions: { zh: '拒绝全部修订', en: 'Reject all revisions' },
  doc_edit_header_footer: { zh: '设置页眉页脚', en: 'Edit header/footer' },
  doc_insert_break: { zh: '插入分页分节符', en: 'Insert break' },
  doc_insert_footnote: { zh: '插入脚注', en: 'Insert footnote' },
  doc_insert_endnote: { zh: '插入尾注', en: 'Insert endnote' },
  doc_set_hyperlink: { zh: '设置超链接', en: 'Set hyperlink' },
  doc_link_evidence: { zh: '关联底稿', en: 'Link evidence' },
  doc_list_evidence: { zh: '查看底稿关联', en: 'List evidence links' },
  compare_docx_summary: { zh: '比对两份文档摘要', en: 'Compare documents' },
  compare_docx_redline: { zh: '生成修订比对稿', en: 'Build comparison document' },
  dd_export: { zh: '导出尽调交付件', en: 'Export due-diligence deliverable' },
  web_verify_import: { zh: '导入网核压缩包', en: 'Import web-verification archive' },
  evidence_verify: { zh: '勾稽核查', en: 'Verify evidence' },
  casefile_crosscheck: { zh: '对照卷宗核对', en: 'Cross-check against case file' },
  doc_insert_image: { zh: '插入图片', en: 'Insert image' },
  doc_set_style: { zh: '应用样式', en: 'Apply style' },
  // 电子表格（Calc / xlsx）sheet_* 原语
  sheet_get_overview: { zh: '查看工作表结构', en: 'Sheet overview' },
  sheet_read_range: { zh: '读取单元格区域', en: 'Read cells' },
  sheet_write_cells: { zh: '写入单元格', en: 'Write cells' },
  sheet_select_range: { zh: '选中单元格区域', en: 'Select cells' },
  sheet_format_cells: { zh: '设置单元格格式', en: 'Format cells' },
  sheet_set_borders: { zh: '设置单元格边框', en: 'Set cell borders' },
  sheet_set_row_col: { zh: '设置行高列宽', en: 'Set row/column size' },
  sheet_create_file: { zh: '新建表格文件', en: 'Create spreadsheet' },
  sheet_manage_sheets: { zh: '管理工作表', en: 'Manage sheets' },
  sheet_edit_rows_cols: { zh: '插入删除行列', en: 'Edit rows/columns' },
  sheet_merge_cells: { zh: '合并单元格', en: 'Merge cells' },
  sheet_sort_range: { zh: '区域排序', en: 'Sort range' },
  sheet_set_autofilter: { zh: '设置自动筛选', en: 'Set autofilter' },
  sheet_freeze_panes: { zh: '冻结窗格', en: 'Freeze panes' },
  sheet_conditional_format: { zh: '设置条件格式', en: 'Conditional format' },
  sheet_add_comment: { zh: '添加单元格批注', en: 'Add cell comment' },
  sheet_get_comments: { zh: '查看单元格批注', en: 'Get cell comments' },
  sheet_delete_comment: { zh: '删除单元格批注', en: 'Delete cell comment' },
  sheet_set_data_validation: { zh: '设置数据验证', en: 'Set data validation' },
  sheet_add_chart: { zh: '插入图表', en: 'Add chart' },
  sheet_add_image: { zh: '表格插入图片', en: 'Insert image into sheet' },
  sheet_search: { zh: '表格内查找', en: 'Search sheet' },
  sheet_find_replace: { zh: '表格内替换', en: 'Replace in sheet' },
  sheet_define_name: { zh: '管理命名区域', en: 'Define named range' },
  sheet_protect_sheet: { zh: '保护/取消保护工作表', en: 'Protect sheet' },
  sheet_group_rows_cols: { zh: '行列分组', en: 'Group rows/columns' },
  sheet_add_pivot_table: { zh: '插入数据透视表', en: 'Add pivot table' },
  // 演示文稿（Impress / pptx）slide_* 原语（Phase 1：打开/读取/文本编辑）
  slide_create_file: { zh: '新建演示文稿', en: 'Create presentation' },
  slide_get_overview: { zh: '查看幻灯片总览', en: 'Slide overview' },
  slide_get_page: { zh: '读取幻灯片明细', en: 'Read slide details' },
  slide_read_notes: { zh: '读取备注', en: 'Read notes' },
  slide_write_notes: { zh: '写入备注', en: 'Write notes' },
  slide_goto: { zh: '定位幻灯片', en: 'Go to slide' },
  slide_set_shape_text: { zh: '设置形状文字', en: 'Set shape text' },
  slide_replace_text: { zh: '替换幻灯片文字', en: 'Replace slide text' },
  // 演示文稿 slide_* 原语（Phase 2：页与形状结构）
  slide_add_page: { zh: '插入幻灯片', en: 'Add slide' },
  slide_delete_page: { zh: '删除幻灯片', en: 'Delete slide' },
  slide_move_page: { zh: '移动幻灯片', en: 'Move slide' },
  slide_set_layout: { zh: '设置版式', en: 'Set layout' },
  slide_add_text_box: { zh: '插入文本框', en: 'Add text box' },
  slide_add_shape: { zh: '插入形状', en: 'Add shape' },
  slide_delete_shape: { zh: '删除形状', en: 'Delete shape' },
  slide_set_shape_geometry: { zh: '调整形状位置尺寸', en: 'Resize/move shape' },
  // 演示文稿 slide_* 原语（Phase 3：格式与表格）
  slide_format_text: { zh: '设置文字格式', en: 'Format slide text' },
  slide_format_shape: { zh: '设置形状样式', en: 'Format shape' },
  image_generate_asset: { zh: '生成图片素材', en: 'Generate image asset' },
  image_get_generation: { zh: '查询图片素材', en: 'Check image generation' },
  slide_add_image: { zh: '插入幻灯片图片', en: 'Insert slide image' },
  slide_format_chart: { zh: '设置图表样式', en: 'Format native chart' },
  slide_add_chart: { zh: '插入原生图表', en: 'Add native chart' },
  slide_set_transition: { zh: '设置翻页过渡', en: 'Set slide transition' },
  slide_add_table: { zh: '插入表格', en: 'Add table' },
  slide_table_read: { zh: '读取表格', en: 'Read table' },
  slide_table_set_cell: { zh: '写表格单元格', en: 'Set table cell' },
  slide_table_set_style: { zh: '设置表格样式', en: 'Set table style' },
  slide_set_hyperlink: { zh: '设置超链接', en: 'Set hyperlink' },
  // 跨文件参考（dev-board#717-720）ref_* 工具：同 office_* 一样只在插件会话可见，收录作兜底
  ref_list: { zh: '查找参考文件', en: 'Find reference files' },
  ref_read: { zh: '读取参考文件', en: 'Read reference file' },
  ref_edit: { zh: '修改另一个文档', en: 'Edit another document' },
  ref_open: { zh: '打开项目文件', en: 'Open project file' },
  // Office 插件（Word 任务窗格）office_* 工具桥
  // 正常情况下主前端（lowa 会话）看不到这些工具（会话能力过滤），收录仅作兜底
  office_get_text: { zh: '读取文档', en: 'Read document' },
  office_get_selection: { zh: '读取选区', en: 'Read selection' },
  office_search: { zh: '查找文本', en: 'Find in document' },
  office_replace_text: { zh: '替换文本（修订）', en: 'Replace text (tracked)' },
  office_replace_batch: { zh: '批量替换（修订）', en: 'Batch replace (tracked)' },
  office_pass_step: { zh: '分段过卷', en: 'Section-by-section pass' },
  office_insert_text: { zh: '插入文本（修订）', en: 'Insert text (tracked)' },
  office_add_comment: { zh: '插入批注', en: 'Add comment' },
  office_format_text: { zh: '设置文字格式', en: 'Format text' },
  office_set_paragraph_format: { zh: '设置段落格式', en: 'Set paragraph format' },
  office_get_formatting: { zh: '读取格式', en: 'Read formatting' },
  office_set_numbering: { zh: '设置自动编号', en: 'Set list numbering' },
  office_format_table: { zh: '设置表格格式', en: 'Format table' },
  office_apply_standard_format: { zh: '套用标准格式', en: 'Apply standard format' },
  office_excel_get_range: { zh: '读取区域', en: 'Read range' },
  office_excel_set_values: { zh: '写入区域', en: 'Write range' },
  office_excel_search: { zh: '查找单元格', en: 'Find cells' },
  office_excel_replace: { zh: '替换单元格文本', en: 'Replace in cells' },
  office_excel_format_cells: { zh: '设置单元格格式', en: 'Format cells' },
  office_excel_set_borders: { zh: '设置边框', en: 'Set borders' },
  office_excel_edit_rows_cols: { zh: '编辑行列', en: 'Edit rows/columns' },
  office_excel_merge_cells: { zh: '合并单元格', en: 'Merge cells' },
  office_excel_sort_range: { zh: '排序', en: 'Sort range' },
  office_excel_manage_sheets: { zh: '管理工作表', en: 'Manage sheets' },
  office_excel_freeze_panes: { zh: '冻结窗格', en: 'Freeze panes' },
  office_excel_set_formulas: { zh: '写入公式', en: 'Set formulas' },
  office_excel_get_overview: { zh: '读取总览', en: 'Read overview' },
  office_excel_select_range: { zh: '选中区域', en: 'Select range' },
  office_excel_set_autofilter: { zh: '设置自动筛选', en: 'Set autofilter' },
  office_excel_conditional_format: { zh: '设置条件格式', en: 'Conditional format' },
  // Office 插件（PowerPoint 任务窗格）office_ppt_* 工具桥（批次7；含此前遗漏的基础两项）
  office_ppt_set_shape_text: { zh: '设置形状文字', en: 'Set shape text' },
  office_ppt_set_shape_geometry: { zh: '设置形状位置尺寸', en: 'Set shape geometry' },
  office_ppt_format_shape: { zh: '设置形状样式', en: 'Format shape' },
  office_ppt_get_slides: { zh: '读取幻灯片', en: 'Read slides' },
  office_ppt_replace_text: { zh: '替换幻灯片文本', en: 'Replace slide text' },
  office_ppt_format_text: { zh: '设置幻灯片文字格式', en: 'Format slide text' },
  office_ppt_add_slide: { zh: '新增幻灯片', en: 'Add slide' },
  office_ppt_delete_slide: { zh: '删除幻灯片', en: 'Delete slide' },
  office_ppt_add_text_box: { zh: '插入文本框', en: 'Insert text box' },
  office_ppt_move_slide: { zh: '移动幻灯片', en: 'Move slide' },
  office_ppt_add_shape: { zh: '插入形状', en: 'Insert shape' },
  office_ppt_get_slide_details: { zh: '读取幻灯片明细', en: 'Read slide details' },
  office_ppt_delete_shape: { zh: '删除形状', en: 'Delete shape' },
  office_insert_table: { zh: '插入表格', en: 'Insert table' },
  office_table_read: { zh: '读取表格', en: 'Read table' },
  office_table_set_cell: { zh: '修改单元格', en: 'Edit table cell' },
  office_table_add_row: { zh: '插入表格行', en: 'Add table row' },
  office_table_delete_row: { zh: '删除表格行', en: 'Delete table row' },
  office_table_add_col: { zh: '插入表格列', en: 'Add table column' },
  office_table_delete_col: { zh: '删除表格列', en: 'Delete table column' },
  office_insert_break: { zh: '插入分页符', en: 'Insert break' },
  office_set_hyperlink: { zh: '设置超链接', en: 'Set hyperlink' },
  office_edit_header_footer: { zh: '编辑页眉页脚', en: 'Edit header/footer' },
  office_get_comments: { zh: '读取批注', en: 'Read comments' },
  office_reply_comment: { zh: '回复批注', en: 'Reply to comment' },
  office_resolve_comment: { zh: '解决批注', en: 'Resolve comment' },
  office_delete_comment: { zh: '删除批注', en: 'Delete comment' },
  office_insert_toc: { zh: '插入目录', en: 'Insert table of contents' },
  office_set_page_setup: { zh: '页面设置', en: 'Page setup' },
  // Office 插件（批次 9：Word 修订/脚注尾注/图片/样式/内容控件/文档属性）
  office_get_revisions: { zh: '读取修订', en: 'Read revisions' },
  office_accept_revision: { zh: '接受修订', en: 'Accept revision' },
  office_reject_revision: { zh: '拒绝修订', en: 'Reject revision' },
  office_insert_footnote: { zh: '插入脚注', en: 'Insert footnote' },
  office_insert_endnote: { zh: '插入尾注', en: 'Insert endnote' },
  office_insert_image: { zh: '插入图片', en: 'Insert image' },
  office_apply_style: { zh: '应用样式', en: 'Apply style' },
  office_manage_content_control: { zh: '管理内容控件', en: 'Manage content control' },
  office_set_document_properties: { zh: '设置文档属性', en: 'Set document properties' },
  // Office 插件（批次 9：Excel 批注/数据验证/图表/命名区域/保护/分组/透视表）
  office_excel_add_comment: { zh: '添加批注', en: 'Add comment' },
  office_excel_get_comments: { zh: '读取批注', en: 'Read comments' },
  office_excel_reply_comment: { zh: '回复批注', en: 'Reply to comment' },
  office_excel_resolve_comment: { zh: '解决批注', en: 'Resolve comment' },
  office_excel_delete_comment: { zh: '删除批注', en: 'Delete comment' },
  office_excel_set_data_validation: { zh: '设置数据验证', en: 'Set data validation' },
  office_excel_add_chart: { zh: '插入图表', en: 'Add chart' },
  office_excel_define_name: { zh: '管理命名区域', en: 'Manage named range' },
  office_excel_protect_sheet: { zh: '保护工作表', en: 'Protect sheet' },
  office_excel_group_rows_cols: { zh: '分组行列', en: 'Group rows/columns' },
  office_excel_add_pivot_table: { zh: '创建透视表', en: 'Add pivot table' },
  // Office 插件（批次 9：PPT 表格/超链接）
  office_ppt_add_table: { zh: '插入表格', en: 'Add table' },
  office_ppt_table_read: { zh: '读取表格', en: 'Read table' },
  office_ppt_table_set_cell: { zh: '修改表格单元格', en: 'Edit table cell' },
  office_ppt_set_hyperlink: { zh: '设置超链接', en: 'Set hyperlink' },
  // PPT
  pptx_check_service: { zh: '检查PPT服务', en: 'Check PPT service' },
  pptx_generate: { zh: '生成PPT演示文稿', en: 'Generate slides' },
  pptx_generate_outline: { zh: '生成PPT大纲', en: 'Outline slides' },
  pptx_refine_outline: { zh: '优化PPT大纲', en: 'Refine outline' },
  pptx_open_file: { zh: '打开PPT', en: 'Open slides' },
  pptx_list_files: { zh: '列出PPT文件', en: 'List slide files' },
  pptx_search_files: { zh: '搜索PPT文件', en: 'Search slide files' },
  pptx_get_project_pages: { zh: '读取PPT页面', en: 'Get slide pages' },
  pptx_edit_page: { zh: '编辑幻灯片', en: 'Edit slide' },
  pptx_export_editable: { zh: '导出可编辑PPT', en: 'Export editable slides' },
  pptx_inspect_format: { zh: '读取PPT格式', en: 'Inspect slide formatting' },
  pptx_apply_format: { zh: '设置PPT格式', en: 'Format slides' },
  // PDF
  pdf_list_files: { zh: '列出PDF文件', en: 'List PDF files' },
  pdf_inspect_visual: { zh: '检查页面设计', en: 'Inspect page design' },
  doc_view_pages: { zh: '查看页面画面', en: 'View rendered pages' },
  pdf_inspect: { zh: '读取PDF内容', en: 'Inspect PDF' },
  pdf_highlight: { zh: '高亮PDF文本', en: 'Highlight PDF text' },
  pdf_annotate: { zh: '添加PDF批注', en: 'Annotate PDF' },
  pdf_redact: { zh: 'PDF脱敏', en: 'Redact PDF' },
  pdf_replace_text: { zh: '替换PDF文本', en: 'Replace PDF text' },
  pdf_to_word: { zh: 'PDF转Word', en: 'Convert PDF to Word' },
  // 页级组织（dev-board#805）：都产出项目内新文件、原件不动
  pdf_merge: { zh: '合并PDF', en: 'Merge PDFs' },
  pdf_split: { zh: '拆分PDF', en: 'Split PDF' },
  pdf_extract_pages: { zh: '提取PDF页', en: 'Extract PDF pages' },
  pdf_delete_pages: { zh: '删除PDF页', en: 'Delete PDF pages' },
  pdf_rotate_pages: { zh: '旋转PDF页', en: 'Rotate PDF pages' },
  pdf_add_page_numbers: { zh: 'PDF编页码', en: 'Add page numbers' },
  // 诉讼可视化
  litigation_reference: { zh: '查阅制图规范', en: 'Read diagram standard' },
  litigation_checkpoint: { zh: '出图前确认', en: 'Confirm before drawing' },
  litigation_render: { zh: '生成诉讼图', en: 'Draw litigation diagram' },
  litigation_timeline_start: { zh: '读入时间轴材料', en: 'Read timeline materials' },
  litigation_timeline_step: { zh: '推进时间轴管线', en: 'Advance timeline pipeline' },
  litigation_timeline_render: { zh: '生成案件时间轴', en: 'Draw case timeline' },
  // 会议录音与腾讯会议
  meeting_list: { zh: '列出会议', en: 'List meetings' },
  // 旧名保留给历史对话（V5 合流后不再下发）
  meeting_list_recordings: { zh: '列出会议录音', en: 'List meeting recordings' },
  meeting_get_transcript: { zh: '读取会议转写稿', en: 'Read meeting transcript' },
  tmeet_list_meetings: { zh: '列出腾讯会议', en: 'List Tencent meetings' },
  tmeet_get_transcript: { zh: '读取腾讯会议转写稿', en: 'Read Tencent meeting transcript' },
}

// code 可以是纯工具名，也可以是 <tool_code> 里的 `tool_name({...})` 完整调用串。
// 语言判定只走应用自己的语言设置（utils/appLanguage.js），不信系统 locale：
// 此前按 uni.getLocale() 取语言，Electron 常返回 en-*，导致面板里中英文混杂
//（用户反馈后曾统一写死 zh）。现在 zh/en 两列都在用，随语言设置切换。
// english 缺省按应用语言设置；插件 iframe 里语言来自宿主上下文（vue-i18n locale），由调用方传入。
export function toolDisplayName(code, english = isEnglish()) {
  if (!code) return ''
  const m = String(code).match(/^\s*([\w.]+)\s*\(/)
  let name = m ? m[1] : String(code).trim()
  if (name.startsWith('wps_')) name = 'doc_' + name.slice(4) // 灰度别名归一
  if (LOCALIZED_NAMES[name]) {
    // 业务插件只打包部分语言命名空间，缺 key 时 t 原样返回 key：落到下面的兜底，不把 key 给用户看
    const label = t(LOCALIZED_NAMES[name])
    if (label && label !== LOCALIZED_NAMES[name]) return label
  }
  const entry = NAMES[name]
  if (entry) return english ? entry.en : entry.zh
  // 兜底：未收录的代号按 snake_case 分词，至少可读
  return name.replace(/_/g, ' ')
}

export function toolRawName(code) {
  if (!code) return ''
  const m = String(code).match(/^\s*([\w.]+)\s*\(/)
  return m ? m[1] : String(code).trim().split(/\s/)[0]
}

// 回答正文里不出现内部工具代号（QA N8；honesty-mt-3 里 Haiku 对用户说「用 `todo_write` 整表更新」）。
// 只换收录在本表里的 snake_case 代号（含 wps_ 别名、可带调用括号），整段 ``` 代码块原样保留——
// 用户自己在聊代码时不误伤。渲染时做，流式每次重绘都重算，代号被拆在两段 token 里也没关系。
const CALL = /`([a-z][a-z0-9]*(?:_[a-z0-9]+)+)(\([^)`\n]*\))?`|\b([a-z][a-z0-9]*(?:_[a-z0-9]+)+)(\([^)\n]*\))?/g

function knownTool(name) {
  const n = name.startsWith('wps_') ? 'doc_' + name.slice(4) : name
  return Object.prototype.hasOwnProperty.call(NAMES, n) || Object.prototype.hasOwnProperty.call(LOCALIZED_NAMES, n)
}

export function humanizeToolNames(text, english = isEnglish()) {
  if (!text || text.indexOf('_') < 0) return text
  return String(text).split(/(```[\s\S]*?(?:```|$))/).map((seg, i) => (i % 2 ? seg : seg.replace(CALL,
    (m, quoted, quotedCall, bare) => {
      const name = quoted || bare
      return knownTool(name) ? toolDisplayName(name, english) : m
    }))).join('')
}
