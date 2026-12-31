---
name: ai-doc-bridge
description: AI↔文档编辑桥接领域。任务涉及 doc_*/sheet_*/slide_* 编辑原语、EditorBridgeService、editor_command 契约、修订（redline）、文档检查点、EDITOR_ACTIONS/ui_command 白名单时，先读本文档再动代码。
---

# AI↔文档编辑桥接 领域地图

职责边界：AI 侧发出编辑指令 → 编辑器执行 的整条链路。不含编辑器内核本身（那是 doc-editor 领域），不含对话编排（ai-chat 领域）。

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：职责边界、段落号基数、核心数据流、命名、通用地雷与验证命令。单个工具族或功能的说明在 `.claude/agents/ref/ai-doc-bridge/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 ai-doc-bridge 某一节」而这里没有时，用小节名、工具名或卡号搜：`grep -rn "关键词" .claude/agents/ref/ai-doc-bridge/`。标「（节选）」的是同一节拆开的一部分；正文里的「见下面某节」同样按名字搜。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。

**桥与路由**

- `code-map.md`：前后端关键文件逐个说明。红线：改 `office_thread.js` 后先 `npm run build:zetaoffice` 再验证；`TIMEOUT_RESULT_JSON` 里不许点名任何读取工具；每个 `@Tool` 都带 `@ToolMeta`，新工具同步加中文名。
- `open-and-routing.md`：新建文档打开与下一步编辑、项目版本操作的保存与回执、EDITOR_BOOTING。红线：命令认可信的 `targetFileId`，不用模型参数里的 fileId，也不借用仍活动的参考文档执行器；版本操作必须先 flush 成功，不能反过来调用会丢弃脏态的检查点 prepare；重载失败或写入结果未知时不解开旧实例的保存保护；EDITOR_BOOTING 可以重试，超时不许重发，两者不能混。
- `edits-while-away.md`：用户切走时编辑器指令由谁执行、认领、没写进去怎么说。红线：动文件的事件在气泡守卫之前转交；先认领再执行；「没有写入」与「不确定」不能混。
- `checkpoints.md`：撤回 / 接受后的下一轮、检查点恢复确认。红线：失败或上传结果未知时不写回快照；只有实际重载完成才报告恢复成功；重放前必须先设当前会话；`AI WorkDeck` 署名与 `EditStateLedger.AI_AUTHOR` 同步改；普通 `doc_reload_file` 不能当作已恢复的依据。

**Word 文档**

- `anchors-and-insert.md`：单处修改先定位、锚点原文校验、插入与最终回读、`newParagraph`、空替换参数、锚点范围、去重闸、插入回答与兼容级别。红线：选中失败不得继续写；混有删除稿的视图里拒绝读写；空字符串是删除，不等于缺参数；不用 newText 长度拦截；`__ai_anchor_*` 不许在换文档后还活着；同一整段本轮只插一次。
- `redline.md`：修订机制与颗粒度契约、后端抽取的 docx 修订口径、编辑器读取里的修订标注（新的正文读取工具要套 `withTrackedChanges`，正文不改字；只按段号标，不靠文字相同猜段落）、`compare_docx_files`、按原生 id 处置、即时审校范围。红线：AI 写入一律留痕；`minimalEdits` 不加长度上限，`find_replace` 的原生 replaceAll 不绕过 `replaceAllIsSingleBlock`；多处修订从右到左应用；被截断的审计报告不当完整报告；开不了修订（`TRACKING_UNAVAILABLE`）就一字不写、先问律师，答复后不重放原调用；编辑命令不许自己再开一次 RecordChanges；回执只说停下的那一步；整词修订只由 `applyMinimalRedline` 在 `isPlainPiece()` 成立时写，拿不准就退回按字小改（否则丢脚注、链接、书签）；把换行写成另起一段的调用方要给 `applyMinimalRedline` 传 `asParagraphs`；`recordChanges` 回执分三态，读失败是 null，不许当成「没留痕」；`runTracked` 只在真的读到「关」时才写回「关」。
- `structure-audit.md`：`doc_audit_structure`、原生编号元数据（编号契约）、通读里的表格。红线：读不到编号按未知报，不当成「无列表」。
- `word-tools.md`：锚点插入与删除口径、导出 PDF、批注 / 修订 / 结构面、表格与列宽、长文完整性、自动编号定位。红线：区间批注走 `.uno:InsertAnnotation`；表格删行 / 删列不进修订；部分失败不许把已生效的项一起报成失败；列宽参数由后端就地拒绝，不下发。
- `streaming-and-new-files.md`：流式写入、聊天汇报不落文档、新建文件、报告类交付物。红线：目标不匹配绝不落字；聊天正文的过滤不许放开；为补总结不重放写入；新建文件带上目的地，不静默落根目录、不自动建文件夹；flush 失败要报到对话；中断也会发 `doc_stream_end`；AI 写整份新文件的路径都要接 `AigcFileLabels`（国内版隐藏标识），改已有文件不许盖。
- `style-profile.md`：styleProfile v1、house-default 标准格式、`DocxStyleHelper`、打开文件追发画像。红线：改 `house-default.json` 一处，三处对拍测试一起过，位置与文件名不动；画像不能由后端直接 `executeEditorCommand` 下发；不用裸 `Parser.builder().build()`。

**其他格式**

- `ppt-excel-surface.md`：两族的 PPT / Excel 工具面与能力差异。红线：「批注」是 revision 类目关键词，不挂成工具关键词。
- `slide-tools.md`：`slide_*` 原语、精确编辑与参考复核、进阶素材与原生图表。红线：有定位约束时不退回全稿替换；新增工具沿用 `slide_` 前缀；编辑回执切到目标文件身份，不沿用参考文档的；结构、保存重开、图片、放映四种证据不能互相替代。
- `sheet-tools.md`：`sheet_*` 原语、公式、筛选、批注。红线：公式用分号参数与 `Sheet.A1` 写法；`sheet_find_replace` 省略 replace 要报错，跳过数要回给模型；替换上限三个宿主保持一致；散点替换不用 `sheet_write_cells` 整块回写。
- `text-tools.md`：`text_*` 直读直写。红线：不加进 lowaOnly（没有编辑器也要能用）；写回入口不在已有数据库事务内调用。
- `office-bridge.md`：`office_*` 第二条桥、超时表、新增工具三件套。红线：批量原语要进超时表；失败回 `{"error":…}`；工具名前缀决定哪个宿主能看见。

**依据链与待审**

- `evidence-link.md`：数据模型、后端、前端、AI 面、地雷、勾稽核查。红线：`AnchorHash` 前后端同步改；书签名等于 linkKey；`contradicts` 必须有真实 target；缺证据不等于矛盾；locator 的页码 1 基、paragraphIndex 0 基；`exists` 缺失不当 false；回执走 method 小条，不用 `uni.showToast`；`EvidenceLinkService` 不注入 ProjectService。
- `evidence-delivery.md`：底稿索引等交付件导出、网核 zip 接入。红线：网核只留接口、只收导出的 zip，不做任何自动抓取；zip 里有 `..` 或绝对路径就整包拒绝；不认识的站点筛选值直接报错，不退成全收。
- `pending-revision.md`：外部 Agent 提交的待审修订。红线：外部 Agent 永不直接改文件，只落 `PendingRevision`；基线版本不一致就标 STALE、不套用；处置权限排除 CLIENT。

## 段落号基数：doc_* 全族 0 基（已踩）

编辑器侧一律 0 基——`office_thread.js` 的 `get_paragraph` / `modify_paragraph` /
`select_paragraph` 都是从 `i = 0` 起数、`i === idx` 命中，`get_document_text` 返回的也是
`index: i`（0 起）。可 `doc_get_paragraph` 与 `doc_modify_paragraph` 的 `@P` 曾写
「段落索引，从 1 开始」，而同族的 `doc_get_document_text`、`doc_select(target=paragraph)` 写的是 0 开始。

模型先用 `doc_get_document_text` 拿 0 基编号，再照「从 1 开始」的说明去调
`doc_modify_paragraph`，就整体差一段——**在修订模式下改错条款**，用户还很可能直接接受。

**新增任何段落定位参数，说明里必须写明 0 基**，并且缺参要在 Java 侧拦下：编辑器的
`Number(p.index) || 0` 会把 null／非数字静默当成第 0 段，「没给段落号」于是变成「改第一段」。
回归用例 `ParagraphIndexBaseTest`（反射扫 `@P`，写成 1 基即转红）。

**缺参守卫只写在方法里还不够，还要确认 `ToolRegistry.LEGACY_DEFAULTS` 没有替它代填**（审计 A4，
2026-09-22 修掉）。`bindArguments` 是**先补缺省再转换**，所以 LEGACY_DEFAULTS 里
`doc_get_paragraph.paragraphIndex` / `doc_modify_paragraph.paragraphIndex` 的缺省值 1 让
`rejectBadParagraphIndex` 永远走不到：漏传段落号不报错，而是对**第 2 段**（0 基 index=1）
做一次模型从未主张过的整段替换——同一份代码库里两处互相取消的防护。两条已删，
`doc_find_replace.replaceAll` 一并搬回工具自身（口径不变：不传即替换全部，只想改第一处必须显式 `false`，
已写进 `@P`）。回归 `ToolRegistryLegacyDefaultsTest`——它走**整条 execute→bindArguments→方法**的链路，
`ParagraphIndexBaseTest` 直接调方法、绕过 bindArguments，那一层的病它看不见。

**matchIndex 是唯一的例外：模型面 1 基、worker 0 基，在后端归一**（2026-09-02 顺带修掉）。（dev-board#1065 起这两个工具已不下发，归一逻辑保留给老会话回放与 XML 兜底路径。）`doc_replace_nth_match` / `doc_delete_match` 的描述、system prompt 第 7 节第 3 条、`ToolRegistry.LEGACY_DEFAULTS`（缺省 1）都对模型说「第 N 处，从 1 开始」，而 worker 的 `replace_nth_match` / `delete_match` 与它的其它整数定位一样从 `i = 0` 起数——原先后端原样透传，模型说第 1 处改的是第 2 处。归一落在 `DocumentEditTools` 下发前减 1，**不改 worker**：JAR/Web 插件经 `PluginHostImpl.DOC_ACTIONS` / `pluginDocActions.js` 直接按 worker 契约调这两个 action。回归 `MatchIndexBaseTest`（后端换算）+ lowa-e2e 组 11 末两步（worker 0 基钉住）。
**归一必须两个方向都做**（dev-board#369）：worker 的 `find_text_locations` 返回的 `matchIndex` 同样 0 起，
`doc_find_text` 回给模型前在 `DocumentEditTools.oneBasedMatchIndexes` 加 1——否则模型从查找结果看到
「第二个匹配 matchIndex=1」照传给 `doc_replace_nth_match`，减一后改的是第一个。描述里「只计算用户可见的匹配」
不是 worker 过滤出来的，靠页边模式成立：删除型修订文本不在正文流、`XSearchable` 搜不到（e2e 组 11 实测
删掉第二处后再找只剩两处），关掉 ShowChangesInMargin 就不再成立。

同类：`doc_goto` 的描述曾宣告 `paragraph/bookmark/line` 三种定位，而 `office_thread.js` 的
`goto()` 只实现 `start/end`，其余一律返回 "goto type not supported yet"——
**描述里挂着做不到的能力 = 模型反复往死路上撞、白烧步数预算**。已收窄成只宣告 start/end，
并指向 `doc_select(target=paragraph|anchor)`（V4 起 `doc_goto` 并入 `doc_select`）。

## 核心数据流（以 doc_find_replace 为例）

1. `DocumentEditTools.doc_find_replace` 校验参数 → `executeEditorCommand("find_replace", …)`。
2. 编排器在此前已因 `fileEffect="MODIFIED"` 对 activeFileId 建检查点（幂等，一轮一次）。
3. EditorBridgeService 生成 requestId、Future 入 pendingRequests，经 SSE client_action **发一份**（`tool=editor_command`），然后按 `timeoutSecondsFor(action)` 阻塞。
4. 前端 useAgentStream → `agentClientActions.handleClientAction` → `handleEditorCommand` 附 `__agent:true` → executor。
5. executor 校验 EDITOR_ACTIONS → worker postMessage → office_thread.js 执行（RecordChanges=true → 逐处 applyMinimalRedline，失败回退 setString）。
6. 结果按 reqId 回流 → `POST /api/ai/agent/editor-result` → completeEditorAction 解锁 Future → 工具返回给模型。

## doc_* 原语速查（工具名 ≠ 下发 action 名）

全集见 DocumentEditTools.java。易混对照：`doc_find_text`→`find_text_locations`、`doc_select_anchor`→`set_selection`、`doc_replace_at_anchor`→`replace_at_position`、`doc_collapse_cursor`→`collapse_selection`、`doc_start_stream`→`doc_open_file_sync`+setStreamingMode。批注 `doc_add_comment`→`add_comment`。格式面：`doc_apply_standard_format`→`apply_house_style`、`doc_set_numbering`→`set_numbering`、`doc_format_table`→`format_table`、`doc_insert_table`→`insert_table`（rowsJson 后端解析成 rows 数组下发）、`doc_get_formatting`→`get_formatting`。

EDITOR_ACTIONS 全集在 `libreofficeExecutorClient.js:15-174`（含宿主自发的 load_document/export_document/insert_image/var_*/*_hyperlink 与诊断类 get_ui_lang/probe_modules/list_fonts/debug_revisions）。`ui_command` 是其中一个 action，worker 端再经 UI_COMMANDS 二级白名单映射 `.uno:` 槽（IME 快捷键用，非 AI 管线）。**后端 `executeEditorCommand("...")` 字面量对拍**（2026-09-22 复算：`grep -o 'executeEditorCommand("[a-z_]*"' -r backend/src/main/java/com/checkba/service/ai/ | sort -u | wc -l` = 101，K24/K25 等并行卡落地后数字会再变）：与本白名单逐一比对，只有 `doc_open_file_sync` 不在其中——它经 `EditorBridgeService.executeEditorCommand` 双发到前端后，`agentClientActions.js:84` 在进 `libreofficeExecutorClient` 白名单闸之前就单独拦下处理（绑定 `targetFileId` 等），不走 `executeCommand(action)` 那条要过 EDITOR_ACTIONS 的路，不是遗漏。

## 命名双轨已摘（PR#192 起双发，dev-board#816 / K36 摘除；出站一律单名）

**出站 SSE 一条指令只发一份**，旧名全部摘除：`editor_command`（不再有 `wps_command`）、`doc_open_file`、`doc_reload_file`、`doc_open_file_sync`、`doc_stream_data`。后端侧 `sendDualNamedAction` 已删，两个调用点改走既有的单名 `sendClientAction(action, conversationId, fields)`；前端 `agentClientActions.handleClientAction` 的 latch `_editorContractV2` 与全部 `wps_*` 分支一并删除。
- **判据**：旧名的唯一消费者是桌面端自己（`agentClientActions.js`），与后端同一个安装包一起发版；Office/WPS 任务窗格 `office-addin/taskpane/lib/chatSession.js` 的 `handleClientAction` 第一行就 `action.tool !== 'office_command'` 直接 return，从不读 `editor_command`，更不读 `wps_command`（`office-addin/wps/` 只有 ribbon + manifest，没有独立的 SSE 消费者）。没有会掉队的已发布客户端。
- **代价收益**：双发把整份载荷推两遍，正文有多长就白推多长——实测一条 5000 字的 `doc_insert_at_cursor`，client_action 从 30518 字节降到 15259 字节（`EditorBridgeSingleDispatchTest`）。
- **两样仍保留、别顺手删**：入站路由别名 `POST /api/ai/agent/wps-result`（`EditorResultController` 的第二个 `@PostMapping` 值，出站改单名不影响它）；`toolDisplayNames.js` 把 `wps_*` 归一为 `doc_*`（服务的是**历史会话**里落库的工具名，与 SSE 无关）。
- 护栏：`EditorBridgeSingleDispatchTest`（单发 + 后端源码里不许再出现 `"wps_command"`/`"wps_open_file"`/`"wps_reload_file"`/`"wps_stream_data"`/`"wps_open_file_sync"` 字面量）、`frontend/tests/project-home/editor-command-legacy-names-removed.test.mjs`（新名照常分发 + 旧名一律不再被识别 + latch 不许回来）。
**`wpsFileId` 不属于命令双轨**——是持久化字段名（ProjectFile 实体），贯穿前后端，无改名计划，别动。

## 已知地雷

- **新增 doc_*/sheet_*/slide_* 编辑原语要同步四处，漏一处 CI 就红**（2026-09-22 K24 实证，PR#934 连红三次）：① `PluginHostImpl.DOC_ACTIONS` 白名单（`PluginHostImplTest.docActionsCoverDocumentEditToolsDispatch` 扫 DocumentEditTools 源码）；② `docs/PLUGIN_SPEC.md` §11 清单；③ `frontend/src/config/pluginDocActions.js` 镜像（`tests/plugin-sdk/doc-actions-parity.test.mjs` 与后端逐项对拍）；④ `scripts/check-tool-parity.mjs` 的 MATRIX（两族对拍，CI 的 spdx-check job 里跑）。


- **新增 doc_* 工具四件套**：DocumentEditTools 加 @Tool + EDITOR_ACTIONS 白名单加 action + office_thread.js 加实现 + toolDisplayNames.js 加中文名。漏任何一环都是静默失败（PR#180 教训）。
- **@ToolMeta 是四件套之外的第五件，写入类必须写 `fileEffect = "MODIFIED"`**（审计 B-02，2026-09-22 修掉）。编排器只对 MODIFIED 的工具在执行前建本轮检查点（`AgentOrchestrator.dispatchTool`），而 `applyToolSideEffects` 在 `meta() == null` 时**直接提前返回**——连 `refresh_files` 与 `file_change` 也一并不发。该文件里最常用的十个写入原语（doc_replace_nth_match / doc_delete_match / doc_delete_text / doc_replace_selection / doc_insert_at_cursor / doc_insert_under_heading / doc_replace_at_anchor / doc_delete_selection / doc_format_selection / doc_set_paragraph_format，另加 doc_undo / doc_redo / doc_start_stream）曾**一个注解都没有**：一轮对话只用它们（「选中这句改成 X」「在光标处插入这段条款」正是最常见的用法）的话，`doc_restore_checkpoint` 因为没有快照而无法恢复，前端也不知道文档被 AI 改过——「恢复本轮快照」这条产品承诺在最常用的路径上是空的。现已全部补齐，**每个 @Tool 都要有 @ToolMeta**（读取类只填 displayName/category，`fileEffect` 留空；**不要**给 doc_* 配 `fileArg`，它们改的是编辑器里当前那一份，副作用层会用本轮活跃文档的真名并带上 `fileId`，见 ref/ai-chat/sse-events.md 的 `file_change` 契约，dev-board#852）。两道回归：`DocumentEditToolsToolMetaContractTest`（每个 @Tool 都有 @ToolMeta + 十二个写入原语必须 MODIFIED + **只读工具不许声明 fileEffect**；只读判定复用 `ClientCapabilityService.isDocumentWritingTool` 但**只用单向**——反方向会把 `doc_collapse_cursor` 这类纯光标操作误判成漏标）+ 回放评测 `insert-at-cursor-creates-checkpoint-xml`（`expect.checkpointForFileId`，一轮只用 doc_insert_at_cursor 也必须留下快照）。
- **文案里点名的工具必须真的注册着**（审计 A5/B-01，2026-09-22 修掉）：`doc_read_paragraphs` 从来没有被实现过，却在 5 处生产代码里被当作推荐工具点名——最要命的是 `ToolFileGuard.capToolText` 的截断说明（每次超长读取必定回给模型）与 `EditorBridgeService.duplicateInsertRejection`（去重闸拦下时必定回给模型）。全部改成 `doc_get_document_text(startParagraph=…, maxParagraphs=…)`。注意 `EditorBridgeService` 里两条相邻的失败文案策略**相反**，别顺手统一：`TIMEOUT_RESULT_JSON`（超时）**不许**点名任何读取工具——读取命令会与超时的那条在同一编辑器上排队连锁超时（dev-board#729 ③，`EditorBridgeServiceTest` 钉着）；`duplicateInsertRejection` 是分发层直接拦下、一个 worker 命令都没发出去，编辑器没被占住，点名读回是对的。
- **worker 失败返回都写 `error` 字段（历史遗留建议，已不是硬要求）**：2026-09-22 复核确认前端 `agentClientActions.js:597` 的 `handleEditorCommand` 早已改成 `result.error || result.message || null`，只写 `message` 不再丢失原因，回归见 `frontend/tests/project-home/editor-command-failure-reason.test.mjs`（下文「已知地雷」那条）。这条曾经是「现存地雷」，**已修复，回退逻辑不许再删**；`doc_table_*` 的 `tableFail()` 仍然同时写两个字段，是保险不是必须。
- **office 线程会被 export 冻结**：长 export 期间同步命令假死是已知模式，autoSave 需让路（PR#182）。
- **桥超时按 action 分级**（dev-board#108，dev-board#464 补齐插入类）：`EditorBridgeService.ACTION_TIMEOUT_SECONDS`（doc_open_file_sync/export_document 180s，find_replace/apply_house_style/apply_style_profile/resolve_all_revisions/resolve_revisions/insert_table 与**四个插入类** insert_at_cursor/insert_under_heading/replace_selection/modify_paragraph 以及 replace_at_position 120s，**sheet_/slide_ 两族除 sheet_select_range / slide_goto 外全部 120s**（dev-board#806：读取类早在 dev-board#729 ③ 就进了表，写入类却一条没进、全吊在 30s 上，而写入超时的代价是重复写入，且 `BULK_INSERT_TEXT_PARAM` 去重闸只覆盖四个 doc_ 插入 action、完全不管这两族；立的规矩是**整族登记**而不是挑几个，护栏 `EditorBridgeSheetSlideTimeoutTest` 从工具层源码抽 action 名逐条对拍），其余 30s），与前端两处 `ACTION_BUDGET_MS` 同表——三处同表现在有用例守着（`frontend/tests/zeta-relay/action-budget-parity.test.mjs` 直接读三份源码比键集合与秒/毫秒换算，漏登记即转红），`Map.of` 已到十对上限，新增走 `Map.ofEntries`。新增会跑很久的批量原语要三处一起加，否则后端先放弃、模型重发一次造成双改。`find_replace` 全部替换走引擎原生 replaceAll 一次完成（150 命中 0.2s），纯插入型回退逐命中路径并在命中 > 50 时分批回传进度；`apply_house_style` 在 worker 内分批并回传进度（契约见 doc-editor.md），结果可能带 `cancelled:true`（用户中途取消）——工具描述里已告诉模型不要重复调用。
- **超时不等于没执行，模型不许重发**（dev-board#464）：worker 打不断，后端超时那一刻内容很可能已经落进文档。回执改成 `EditorBridgeService.TIMEOUT_RESULT_JSON`（「可能已写入…不要重发同一命令，先用读取工具确认」），旧文案「操作超时。请确保编辑器已打开并可用。」把「不再等」说成「没执行」。**但这层只是提示**：`ToolRegistry` 仍按 `{"error"` 前缀判失败、`AgentOrchestrator` 还会在末位追一句 "the operation did NOT take effect"，末位最强指令会赢——真正拦住双写的是「本轮整段插入去重闸」（ref/ai-doc-bridge/anchors-and-insert.md）。页面还没认领就放弃的是另一回事：确知没执行，回 `EDITOR_NOT_EXECUTED`，可以重做（ref/ai-doc-bridge/edits-while-away.md）。
- **工具位置参数按签名映射为命名参数**（PR#193），改工具签名要考虑旧会话回放。
- 改 AgentOrchestrator 构造器必须同步 EvalHarness（踩过两次）。
- **两族对拍有 CI 护栏**（dev-board#806，审计 A10/B-16）：`scripts/check-tool-parity.mjs`（进 CI 的 `spdx-check` job）把
  doc_/sheet_/slide_ 与 office_/office_excel_/office_ppt_ 按「同一件事」配对成 72 项能力，**对两族全覆盖**——
  新加一个编辑工具而没人归类即转红，逼着加工具的人回答「另一族要不要跟着加」；只有一族有的必须进
  `LOWA_ONLY`/`OFFICE_ONLY` 并写清理由。同一个脚本还查**每个 skill 的 `allowed_tools`**：一族列了、另一族没列即失败
  （审计 A10 就是 contract-review 列了 `doc_reply_comment` 却漏了 `office_reply_comment`，同一个 skill 在 Word 插件里比在工作台里弱一截）。
- **能力过滤靠工具名前缀**（doc_/sheet_/office_，office 内再按 office_excel_/office_ppt_ 细分宿主）：新增 LOWA 专属或插件专属工具必须沿用对应前缀，否则会漏到不该见它的会话里（Excel 面起名不带 office_excel_ 前缀 = 漏进 Word 会话的死路径）；ToolRegistry 构造器加了 ClientCapabilityService，改它要同步 RecordingToolRegistry（EvalHarness）与各测试构造点。

## 验证

- worker 纯函数（`minimalEdits` 一族）改动后先跑秒级用例：`cd frontend && npm run test:lowa-unit`（`tests/lowa-unit/`，靠 `_workerFns.mjs` 从 `office_thread.js` 里按函数名抠出顶层纯函数在 node 里执行——被抠的函数不能碰 UNO 对象、字符串/注释里不能有花括号）。
- 编辑器三件套（原语/白名单/worker）改动后必跑：`cd frontend && npm run test:lowa-e2e`（基线随批次增长，2026-09-02 dev-board#369 组 11 再补 matchIndex 四步后为 479 步全绿；2026-09-22 dev-board#788 新增组 35「锚点错位」12 步后为 588 步；2026-09-02 dev-board#365 组 11 补七步 + matchIndex 契约两步后为 475 步；2026-08-08 slide_* Phase 3 落地后为 324 步，含组 21 Impress 冒烟 27 步 + 组 22 Impress 结构 44 步 + 组 23 Impress 格式与表格约 59 步）。**改 `office_thread.js` 后必须先 `npm run build:zetaoffice` 再跑 e2e**——测试服务器serve 的是 `frontend/dist/zetaoffice/office_thread.js`（构建产物），不是 `frontend/src/zetaoffice/public/office_thread.js`（源文件）；只改源文件不重新构建，e2e 会静默测着旧代码（本次 Phase 2 debugging 踩过一次，白跑了好几轮"改代码→跑测试→结果一模一样"才发现）。跑之前先 `diff frontend/src/zetaoffice/public/office_thread.js frontend/dist/zetaoffice/office_thread.js` 确认两边一致。
- 全链路回归：`npm run test:app-e2e`；前端事件契约 `npm run check:emits`。
- 后端：`cd backend && mvn test`（JDK 21，默认 25 会 SIGBUS）；EvalHarness 回放评测在其中。
- 原语级测试不够，必须走完 UI 链路验证（用户明确要求过）。

- **worker 失败原因不能丢**：`agentClientActions.handleEditorCommand` 回传失败时 `error` 缺省要退到 `message` —— worker 里大量失败分支只填 `message`（`delete_match` 的「match index out of range」之类），只取 `error` 的话模型收到 `{"error": "null"}`，只能瞎猜着重试。回归用例 `frontend/tests/project-home/editor-command-failure-reason.test.mjs`。
