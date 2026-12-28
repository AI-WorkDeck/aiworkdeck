# ai-doc-bridge / PPT / Excel 工具面

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## PPT/Excel 工具面（office-tier1，2026-11-12）

- 评测：`scripts/eval/model-matrix.mjs` 支持 `hostState: pptx:<夹具>` / `xlsx:<夹具>`（默认宿主 案件汇报.pptx / 案件台账.xlsx），outcomeCheck 里 `ctx.pptx(buf)` / `ctx.xlsx(buf)`（`scripts/eval/office-xml.mjs`）、`ctx.hostBytes(name)`；句集 `scripts/eval/sentences/office-18.json`，夹具由 `fixtures/make_office_fixtures.py` 生成。基线（Bailian cn cheap，每句 4 次）：origin/master DeepSeek 52/72、Qwen 42/72 → 本分支 62/72、63/72。
- 披露：xlsx/pptx 会话常用工具进核心集（sheet_format_cells/edit_rows_cols/sort_range/freeze_panes/add_chart/merge_cells/add_comment；slide_delete_page/move_page/format_text/add_table/add_text_box/write_notes/table_set_cell），上游 visibleForDocKind 只在对应会话放行；边框/行高列宽/筛选靠 TOOL_KEYWORDS。每会话核心集上限 32（ToolDisclosurePolicyTest）；「批注」是 revision 类目关键词，不能挂工具关键词（会被抠掉）。
- `slide_delete_page` 改为 WRITE（不再弹确认卡）：编辑器内删页 doc_undo 一步即恢复（实测），检查点与「撤销本次 AI 修改」也覆盖。Office 加载项的 office_ppt_delete_slide 不变。
- 幻灯片要点（巡检 1202-2110；dev-board#2151 统一契约）：`slide_set_shape_text` / `slide_add_page` 的 body / `slide_add_text_box` 同一套写法——「• - * · ▪ –」等加空白开头的行是真列表段，符号前每 2 个空格或 1 个 Tab 进一级；不带符号的行是普通文字（无符号）。版式正文占位（`presentation.OutlinerShape`，含 set_shape_text 改正文占位）走 `setOutlineText`：只设 `NumberingLevel` + `NumberingIsNumber`（两个方向都要设：setString 会沿用首段旧的符号开关），符号/字体交给主题大纲样式；普通文本框走 `setSlideText`：按级 `NumberingRules.replaceByIndex(level)`（0 级 •、更深 –，每级 18pt 悬挂缩进），导出 `a:buChar` + `lvl`/`marL`，普通行导出 `a:buNone`。回包 `paragraphs:[{text,level,bullet}]` 是写后从引擎回读的真值（`slideParagraphs`），`slide_get_page` 的 textDetails 段落也带 level/bullet；模型总结以它为准。地雷：Impress（EditEngine）的 `NumberingRules.replaceByIndex` 只认带类型的 `sequence<PropertyValue>` Any，裸数组报 IllegalArgumentException；文本框段落默认大纲层级 -1，不设 NumberingLevel 就不显示符号；.pptx 重开后 buNone 段的 NumberingLevel 读出为空（按 0 级无符号处理）。真机回归 `frontend/tests/lowa-e2e/ppt-real-bullets.mjs`、`ppt-ai-slide-body.mjs`。
- ToolRegistry：改文件的工具（fileEffect=MODIFIED）收到不认识的参数名时，结果末尾追加「参数 X 不是本工具的参数，已被忽略…可用参数：…」（Qwen 把 color 写成 textColor 曾静默只加粗）。协议型工具（ask_user 等）不追加。
- 活跃 xlsx/pptx 的 <active_document> 改为带坐标正文（`context/OfficeOutlineText`：行号+列标=值、公式「=公式 → 结果」；页码+标题+要点+表格+备注），失败退回 Tika 纯文本。
- XmlToolCallParser 新增 `bareToolTagCalls`：Qwen 把工具名当外层标签、参数各自成子标签（`<slide_write_notes><slideNumber>1</slideNumber>…`）时，仅当外层是已注册工具、子标签全是其参数、整段只有这些块（可带 `<thinking>`）才执行；正文夹带的一律不认。
- 新工具 `doc_view_pages`（DocViewTools，核心集，Word/PPT/Excel 通用、requiresHost=LOWA）：编辑器 export_pdf 字节（不落项目文件）→ PDFBox 渲染 ≤4 页 PNG。主模型能看图时经 `ToolImageInbox` 在本批工具结果后挂一条带图 UserMessage（只保留最新一批，旧的换成一行说明，`AgentOrchestrator.appendViewedPages`）；不能看图（DeepSeek）时交辅助视觉模型描述成文字。pdf_inspect_visual 仍用于参考对照。
