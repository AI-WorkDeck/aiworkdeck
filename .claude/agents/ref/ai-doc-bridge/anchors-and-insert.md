# ai-doc-bridge / 锚点定位、插入与回读

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 单处修改先定位与锚点原文校验（dev-board#1206）

LOWA 中英提示及工具描述默认“读 → 查找核对上下文 → 锚点局部编辑 → 回读”；仅明确要求全文统一修改时使用 `doc_find_replace`。正文查找排除删除修订，历史通过 `doc_list_revisions` 单独读，不能凭全文唯一的推测跳过定位。

`anchorBookmark` 按引擎实际书签名保存匹配原文；`set_selection` / `replace_at_position` 对 AI 临时锚点比较当前最终文本，原文变化或快照缺失即拒绝并提示重新查找。其他位置编辑导致书签移动但目标文字未变仍可用；目标文字恢复原值亦可用，这是文本校验，不是整个文档的版本锁或上下文语义校验。`dropAiAnchors` 同时清快照。**锚点不进用户文件**（dev-board#2194）：`export_document`（自动保存、另存副本、比对都走它）在 `withoutAiAnchors` 里导出——摘下全部 `__ai_anchor_*`、存完按原名原区间挂回（文字光标记区间；撤销锁、修订记录临时关），所以存盘字节里没有锚点，活文档里同一会话后续回合照旧可用。`export_pdf` 不需要（LO 默认不把书签导成 PDF 目标）。回归 `lowa-e2e/anchor-not-saved.mjs`（master 红：每份 docx 3 个锚点）。`replace_at_position` 选中失败不得继续写。非 AI 书签保持原契约。

`runAgentCommandInMarginView` 尝试 final、margin 后仍为 all 时拒绝读写，不能在混有删除稿的正文中继续操作。原显示模式按既有路径恢复。锚点前后插入仍走后端既有三命令流程，本次不把它宣称为原子写入。

**锚点外原文回声（eval 2026-11-11 g16/s01）**：锚点只覆盖「第三条」、newText 却是整段条文时，替换照样成功、同段原文重复，模型随后 undo/重找/重替换空转到 19 轮。`replace_at_position` 对 AI 锚点在写之前跑 `outsideAnchorEcho`：newText 里有 ≥6 个非空白字的片段在**同段**锚点前/后原样出现（newText 自带换行时连相邻段一起比）、又不在锚点原文里，就退回（`锚点只覆盖「…」`，指引查完整原句/原段再替换，删除传空串），不写。桌面原生编辑器 `native_document_edit_uno.py` 有同口径的 `outside_anchor_echo`。未解决：插入新段落后模型偶尔把插入用的 anchorId 当成新段落去改条号（g19/v01），回执加说明实测无效，未合入。

回归：`anchorSafety.test.mjs`、`revisionView.test.mjs`、`RedlineGranularityContractTest`；`first-agent-edit.mjs` 增加 all/final/margin/balloons 下“已删除30日 + 两处正文30日”、过期锚点拒绝、无关目标继续可用和导出重开。模型遵从、完整客户端和 Microsoft Word/Office.js 插件另行验证，本改动仅嵌入式 LOWA。

## 插入与最终回读（dev-board#1089，2026-09-30）

`doc_insert_at_cursor` 不带 `newParagraph` 时 before/after 只定位锚点文字边界，不自动换段；独立标题/段落依赖 text 中实际换行符（新增条款改走下节 `newParagraph=true`）。多段或结构修订必须在最后一次写入后分页回读改动和相邻段落，核对分段、编号、重复及残句；完整单点回执仍可直接验证单点改动。契约在 LOWA 片段与工具描述，不能恢复成「每会话只读一次」。回归：`RedlineGranularityContractTest`、`DocumentEditToolsAnchorInsertAndPdfExportTest`；真实模型质量仍须实模验收。

## 新增条款一次到位：`doc_insert_at_cursor(newParagraph=true)`（gap 2026-11-11 P3 / R2）

病灶：「在第五条前面加一条保密条款」在 11-11 矩阵里 deepseek 跑出 16/29/42 轮——锚点 before/after 只落在文字边界，模型不会自己补 `\n`，`doc_modify_paragraph` 也只改一段，于是 insert → 回读 → undo 循环到超时（`doc_undo` 单日志 21 次）。

- **扩参不加工具**：`doc_insert_at_cursor` 签名末位加可选 `Boolean newParagraph`（旧会话按位置回放不受影响）。为 true 时后端只发**一条**既有 action `insert_at_cursor {text, newParagraph:'before'|'after', anchor?}`，不走三步串；position 语义改为「相对锚点（无锚点 = 光标）**所在段落**」，坏 position 一条命令都不发。不给/false 与改动前逐字相同。**不新增 worker action、不动 EDITOR_ACTIONS、超时表与去重闸**（参数名仍是 text）。
- **worker `insertNewParagraph`**（office_thread.js，`insert_at_cursor` 第一行分派，先于 nativeKeyDoc；非 Writer 拒绝）：锚点走 `anchorRange` + `anchorEditError`（原文已变即拒）；段首/段末先插 PARAGRAPH_BREAK 再写字（人按回车的做法），before 用 `goLeft(1)` 回到拆出的空段；首尾换行去掉（模型照旧习惯带 `\n` 不会多出空段），中间换行仍分段，带 markdown 标记照走 `insertInlineStyled`。**段末拆分引擎会换成「下一样式」**（Heading 2 → 正文），所以写完把新段 ParaStyleName 对齐到原段——真引擎实测删掉这一步 after 用例当场转红。整个操作一个撤销组（`doc_undo` 一步撤回）；修订开着时段落标记与文字都是插入修订。
- **回执**：`newParagraphIndex`（正文 0 基，与 get_document_text 同口径）、`newParagraphText`、`newParagraphCount`、`previousParagraph`/`nextParagraph` `{index,text}`（各截 200 字加 `…`）、`paragraphStyle`。表格单元格等非正文 story 拿不到段号，只回 `paragraphAfterEdit`。
- 回归：`DocumentEditToolsAnchorInsertAndPdfExportTest`（单条命令与参数、无锚点、false 走旧路、坏 position）；`RedlineGranularityContractTest`（描述点名 newParagraph=true 与相邻段落、参数可选、LOWA 中英片段都写）；lowa-e2e `anchor-insert-export-pdf.mjs` 组 D（段中锚点 before 落到整段之前、沿用 Heading 2、插入修订、一次 undo、after 两段去首尾换行、坏锚点不落字）；矩阵 g02 加 docx outcome、新增 g19（之后版）。
- 未做：按段号（不经锚点）插入；g16「删除第三条」的相邻段回执——那条循环的根因是锚点只覆盖半段，回执已经显示残句，不是缺邻段信息。

## 空替换参数（dev-board#1086）

- 空字符串表示删除，不能与缺少参数混同。`XmlToolCallParser` 命名参数按是否存在提取，`ToolRegistry.rawArg` 保留显式空串且优先于别名；modelId上下文回落和旧默认值语义另行保留。`EmptyStringToolArgumentsTest` 走真实parser→registry→DocumentEditTools，空替换抵达编辑桥，真正缺参不调用编辑器。

## 锚点替换范围（dev-board#1085）

- `doc_find_text` 的 anchorId 只覆盖 `matches[].text`；`contextBefore` / `contextAfter` / `paragraph` 用于定位，不属于替换范围。`doc_replace_at_anchor.newText` 只替换匹配区间，整段重写应取得完整原段锚点或使用 `doc_modify_paragraph`。工具描述、LOWA 中英片段和 contract-review 同步此契约；“逐字照抄未改文字”也只指被替换范围内。
- 真实模型曾以局部匹配替换整段新文本，造成周边重复；不能用 newText 长度阈值拦截，短词扩写成长句本身合法。`RedlineGranularityContractTest` / `BuiltinSkillsTest` 守提示接线，实际模型遵从须另验。
- 长段回执（dev-board#1087）：worker 查找仍返回至多160字 `paragraph`，新增 `paragraphLength` / `paragraphTruncated`；锚点替换仍返回至多200字 `paragraphAfterEdit`，新增 `paragraphAfterEditLength` / `paragraphAfterEditTruncated`。长度按现有 JS 字符串计数。截断时用 `doc_get_paragraph` 回读完整目标段落（未知段号先用 `doc_get_document_text` 定位），不能凭片段宣称整段核验。`paragraphTruncation.test.mjs` 覆盖边界；`first-agent-edit.mjs` 实引擎覆盖200字之后的局部改动、回读、撤销/重做及导出重开。

## 插入回答、列表清除与新文档兼容级别（2026-09-07 实测回归）

- 回答的「插入当前文档」走 `stream_insert {text, complete:true}`，同一 worker 命令里解析 Markdown 并收尾，保留真实表格/标题/粗体。仅此完整插入入口先在光标处隔出独立空段，保护原段前后文字的段落/字符格式；段首/段尾只插所需分隔，空白回复不改文档。普通 Agent chunk 不加分隔。`test:lowa-reply` 真引擎覆盖标题/居中段的中间与首尾插入、富文本/表格落盘，并以 `?uilang=en-US` 启动后核对 `get_ui_lang.ooLocale`。已有 Agent 流还在写时拒绝完整插入并保留其缓冲；完整插入和 `stream_flush` 都在 finally 复位，尾表失败不能吞掉。`stream_insert`/`stream_flush` 都可能一次建完整表，三处桥预算统一为 120 秒（同 insert_table），不对普通 chunk 提前截断。
- `agentClientActions.handleDocStreamEnd` 必须同时检查 `stream_flush` 的失败返回与异常，并写入 `_docStreamFailReason`，交回对话展示。`stream_insert` 缓冲成功不等于尾表已经落字。
- `doc_set_numbering(preset=none)` 同时清除自动编号和项目符号。字号/居中/headingLevel=0 不清列表；worker 派发后读 `NumberingIsNumber`，未明确变为 false 就不能声称成功。模型要选中图注→none→正文/居中→`doc_get_formatting` 核验。`set_paragraph_format` 同次给出样式/headingLevel与alignment时先切样式再应用对齐，否则 Standard 会把刚设置的居中重置为左对齐。

## 已知地雷（节选）

- **`__ai_anchor_*` 是一次会话内的临时句柄，不许在换文档后还活着（K9 锚点错位，2026-09-22 真机实证）**：真机病灶是 `doc_find_text` 报对了正文首段、紧接着同一 requestId 链里的 `doc_select_anchor {anchor:'__ai_anchor_1'}` 却选中文末签章页重复出现的标题，`doc_insert_at_cursor` 于是把字插在签章页（实测证据 `~/aiworkdeck-qa/reports/ai-chat-audit-2026-09-22/ui/t3.json`）。链条：锚点书签**会跟着 docx 存盘**（书签经 export/load 往返存活，自动保存每隔几秒写一次），而 `anchorSeq` 是 worker 级模块变量、**每开一个 webview 都从 0 重来** → 新会话的第一枚锚点与文件里存着的旧锚点同名 → **LO 不报错，静默给新书签改名**（zh-CN 引擎实测改成 `__ai_anchor_1 副本 1`）→ `anchorBookmark()` 却把「申请的名字」当结果返回 → `anchorRange()` 解析到上一次那枚旧书签。现在两道闸：`load_document` 的 `retarget` 里 `dropAiAnchors()` 清掉全部 `__ai_anchor_*`（主闸，顺带不再往用户的 docx 里攒垃圾书签），`anchorBookmark()` 回读 `bm.getName()`（第二道闸）。**新增任何「按名字建书签」的原语都要回读引擎给的真名**——`bookmark_selection` 走的是先 `hasByName` 精确拒绝那条路，不受影响。回归 `frontend/tests/lowa-e2e/run.mjs` 组 35。
- **本轮整段插入去重闸**（dev-board#464）：`EditorBridgeService.duplicateInsertRejection` 在 `executeEditorCommand` 下发前拦截，命中直接返回结构化错误、一个 worker 命令都不发（分发层拦截的先例是 AgentOrchestrator 的 doc_open_file 短路）。命中条件收得很紧：同一会话 + 同一轮 + 同一文档 + 同一 action（只有 insert_at_cursor/insert_under_heading/replace_selection/modify_paragraph 四个进闸）+ **整组参数逐字节相同**（换标题、换段落号、换内容都算另一处）+ 正文 ≥ `BULK_INSERT_MIN_CHARS`（200）。作用域两处要维护：`clearForNewRun(conversationId)` 由 `AgentOrchestrator` 在每条新用户消息开始时调（漏调 = 闸永远不重置，第二轮同一段内容再也插不进去）；`noteActiveDocument` 在 `sendOpenFileAction` 与 `doc_open_file_sync` 两处记会话当前文档（漏记 = 同一段条款插进两份合同被误拦）。**改这四个 action 的参数名要同步 `BULK_INSERT_TEXT_PARAM`**，否则闸静默失效（认不出正文参数就直接放行）。
- **`insert_at_cursor` 对带 markdown 标记的文本走剥离转换**（`MD_MARKER_RE` 判定，**→真粗体、行首 # 剥掉），纯文本原样插入；改插入路径要想到这两条分支。`insert_under_heading` 曾经后端一直派发但 worker 没实现+白名单没收录（静默失败年久失修），已补齐。
