# ai-doc-bridge / 流式写入与新建文件

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## doc_* 原语速查（工具名 ≠ 下发 action 名）（节选）

**聊天汇报不落文档（dev-board#1392）**：`AgentStreamHandler` 将 `<final>` 整块排除在编辑器流之外，裸 Markdown 正文仍照常写入。正文正常结束但无 final 的情况由编排器补一次无工具的聊天汇报，不能为补总结重放文档写入。`doc_stream_end.wrote` 仅说明后端发过正文，不证明保存/回读；真实消费失败仍经 report 回调显示。分片隔离回归 `AgentStreamHandlerDocumentFinalTest`。

**流式写入去 markdown 化**：doc_stream_data 的消费端不再 `insert_at_cursor` 原样落字，改走 worker 的 `stream_insert`（按行增量剥离 markdown 标记，按律所标准格式落字：楷体_GB2312/Arial、主标题 16 磅粗居中、正文 12 磅两端对齐段后 18 磅首行缩进 2 字符、markdown 表格转真 TextTable 套 Grid 1.5 磅）。流结束时编排器发 SSE `doc_stream_end`（onComplete 与 onError 两处），前端冲缓冲后调 `stream_flush` 收尾（写尾行/建尾表/复位状态机）；`stream_flush {discard:true}` 是换文档前的硬复位（open_sync 步骤 5）。标准格式常量在 office_thread.js 的 `HOUSE`。

**AI 新建文件的目的地与失败可见性（dev-board#465）**：
- #1181：AI 分发入口对白名单先用 `GeneratedFileLocation` 解析目的地：显式 folder 优先、0 明确根目录、省略继承本轮启动时合法活跃源文件所在的可见目录。无有效源文件/隐藏暂存区则根目录；冻结的目录后来失效报错，不静默迁移。`doc_open_file` 不改变本轮默认目录。该预处理在工具计算 `newDocxKey` 前执行；直接内部调用仍须传真实目录。新建流式 Word/表格的成功回执改为 JSON（db_id/相对 file_path/message），已有文件流式编辑回执不变。

- `doc_start_stream` 与 `sheet_create_file` 各有可选末位参数 `parentFolderId`（@P `required=false`，ID 用 `list_project_folders` 取）。两者**共用** `DocumentEditTools.createAgentFile`：`resolveParentFolderId`（null/≤0 = 根目录；不存在／不是文件夹／不属于本项目一律 `IllegalArgumentException`，**不静默落根目录、不自动建文件夹**）→ `projectFileService.createFile(..., ConflictPolicy.RENAME)` 拿 folder-aware `filePath` 与「已存在则加 (n)」→ `storageResolver.resolve(filePath)` 反解物理路径并保留围栏（必须 `startsWith(projectRoot)`；文件名里的 `/`、`\`、`.`、`..` 提前拒）→ 写字节 → 回写 fileSize。**不要按参数是否为空分叉成两条建文件路径**，那正是 write_docx 早年的形态。空白 docx 仍是 docx4j 裸 `createPackage()`——不许改走 flexmark/applyProfile，worker 的 `streamEnsureActive` 靠「文档接近空」判定首个 `#` 是主标题。原先的 `createOrUpdateFile(projectId, null, ...)` 会就地更新同名行（等于覆盖用户已有文档），新路径不再走它，`DocumentEditToolsNewFileFolderTest` 钉着。
- `doc_stream_end` 的载荷从 `{status}` 变成 `{status, wrote}`：`wrote=false` 表示本轮一个字的非空白正文都没送进 `doc_stream_data`（`EditorBridgeService.noteStreamContent` / `hasStreamedContent` 记账，`setStreamingMode(cid,true)` 重置）。最常见的成因是模型把正文包进 `<artifact>`/`<process>` 之类标签——`AgentStreamHandler.HIDDEN_CONTENT_TAGS` 会整段吞掉，编辑器流只剩标签之间漏出的空白。**过滤本身不许放开**（放行 artifact = 把实施计划/任务清单写进用户合同），治法是如实报告 + prompt 里明说流式期间只输出裸 markdown。证据与回归：`DocStreamEmptyBodyTest`。
- **空流式轮只悄悄重来一次，第二次是真错误**（dev-board#2238）：`wrote=false` 的那一轮编排器不执行它的工具调用、不入栈、不发 `doc_stream_end`，保持流式模式，追加一条「没有正文写进文档、直接输出正文、不要调用工具」的提醒再跑一轮（`RunGuard.emptyStreamRetried`，新提交或某轮真写进正文时复位）；再空一次就发 `doc_stream_end wrote=false` + `error`「内容没能写进文档…」结束本轮——**不要放模型自己改用 doc_insert_at_cursor / write_docx 即兴补救**，那一路写出过一份夹着 30 个空段的「(1)」副本。回归 `AgentOrchestratorDocumentSummaryTest`（emptyStream*）。
- **`doc_start_stream(fileId=null, fileName=活跃文档名)` 写进活跃文档**（dev-board#2238）：名字与 `ToolContext.activeFileId` 那份逐字相同（缺 `.docx` 时补上）、且没有指定另一个 `parentFolderId` 时按 fileId=活跃文档处理，不再 RENAME 出「X (1).docx」。只认活跃文档，不做大小写/相似名匹配，其他打开的文件一律不碰。`doc_insert_at_cursor` 的 text 里连续空行收成一个分段（`collapseBlankLines`），不产生空段落。回归 `DocumentEditToolsActiveTargetTest`。
- **写入回执的编辑代次（dev-board#2262）**：worker `execCommand` 的 `finish` 对带 `__agent` 的命令：可能写的（`agentMayWrite`：非读、非导出）先 `editGen++`，再把 `editReceipt()` 的 `{editSession, editGen}` 并进对象结果；`EditorBridgeService.executeEditorCommand` 记进 `lastWriteMark` 后从工具输出里**剥掉这两个键**（模型看不到）。`doc_stream_end`（写过正文的 finished）载荷多 `conversationId`+`receiptId`（`expectStreamEndReceipt` 登记，无人阻塞等待，轮次收尾取消）；前端 `handleDocStreamEnd` 冲刷完用 `sendEditorResult(cid, receiptId, ok, {editSession, editGen}, reason)` 回执，失败回 success=false。旧后端无 receiptId 就不回。改 worker 命令派发或 `resumeModifyListener` 时，切片它们的单测（own-blank-draft、slide-precision、async-view-switch、save-snapshot）要补 `editGen`/`agentMayWrite`/`editReceipt` 依赖。
- 前端 `flushDocStreamBuffer` 三条新规矩：落字被挡住（编辑器未就绪 / 目标文档不匹配，判定抽成 `docStreamBlockReason()`）时**保留缓冲并按 300ms 重试**（上限 100 次），不再静默 return；`stream_insert` 的返回值要读（worker 失败一律 resolve，`success === false` 才算失败，口径同 `handleEditorCommand`）；`handleDocStreamEnd(payload)` 得出失败原因（null = 真写进去了），**经 `action.report` 回调**回传给 `useAgentStream`（**不能只靠返回值**——中间隔着 `ChatInterface` 的 `emit('client-action')`，emit 恒返回 undefined），后者把「正在向文档流式写入内容…」占位符换成 `agentStream.docStreamFailedNotice` 并解掉 `isEditorStreaming`（不解就会被 appendText 继续吞掉）。dev-board#74 的「目标不匹配绝不落字」红线原样保留。

## AI 新建文件的 AIGC 隐藏标识（dev-board#3049，只限国内版桌面端）

- **规则**：AI 从零写出一整份 docx / pptx / xlsx / pdf / png 时盖一次；AI 改律师已有的文件、OCR 与纯格式转换、没有 AI 段落的导出都不盖。已有标识的文件不改、不加第二份，也不提供去除入口。
- **判断**（`service/aigc/AigcFileLabels`）：桌面端（`security.local-mode=true`）+ `AigcProvider.nameFor(sites)` 非空 + 当前走平台模型。自带钥匙和本机模型不写：不能写一个没有提供这次生成的公司名。服务器一律不写。拿不准就不写，且任何失败都原样返回文件，绝不影响保存。
- **写法**（`AigcFileMark`）：Office 三种写 `docProps/custom.xml` 的 `AIGC` 属性，PDF 写 Info `/AIGC`，PNG 写 XMP `TC260:AIGC`；正文字节不碰。内容只有公司名和随机编号，**不许加案卷名、用户、对话号或提问**。
- **编号对回哪次生成**（`AigcLabelLedger`）：只在本机品牌数据目录 `aigc-labels/labels.jsonl`（0600）。**不许挪进数据库或 `metaJson`**，那些会随同步、备份、分享出去。删对话、删案卷（`ProjectCleanupService`）、删账户时删掉对应的行。
- **新增一条「AI 写整份文件」的路径就要接上**：新建用 `stamp`；由已有文件派生用 `carry`；整份重写同一个文件用 `rewrite`（编号不变）；先建空文件再写用 `reserve` / `stampReserved`。文件落盘与记账都在这几个方法里，不要自己拼。
- **转 PDF 会丢标识**：引擎、LibreOffice、Word 都不带过去，所以后端导出由 `ProjectFilePdfService` 抄，编辑器里的导出由 `LibreOfficeEditor.exportPdf` 调 `POST /api/projects/{pid}/files/{fid}/pdf-label` 补（不用补时回 204）。
- 给律师看的说明在设置「隐私与数据」的「文档属性」下（`DocGeneratorSetting.vue`，词条 `account.aigcLabel*`），由 `GET /api/document/generator/settings` 的 `aigcLabel` 决定显示，没有开关。
- 本版没盖：`.md/.txt/.csv/.svg/.drawio`、插件写的文件、Office / WPS 加载项里新建的文件、AI 合成的语音。
- 测试：`AigcFileMarkTest`、`AigcFileLabelsTest`、`AigcLabelLedgerTest`，各写入点的用例在各自的测试类里（夹具 `AigcTestLabels`）；编辑器保存后标识仍在由 `npm run test:lowa-aigc-record` 守。手机助手回答的标识见 `ref/mobile-sync/personal-assistant.md`。

## 可见标识「AI生成内容」：复制、导出回答与 AI 新建的文件（dev-board#3062，只限国内版桌面端）

- **范围**：回答下方的「复制」和「导出为 Word」；AI 直接新建的 docx / pptx / xlsx（`AigcFileLabels.stamp`，与隐藏标识同一处）。插入文档、替换选中文字、改原有文件、存入知识库、表格和代码块的复制、手机端与 Office / WPS 加载项、`.md/.txt/.csv`、图片都不加。由带标识的文件转出的 PDF 自然带着，不再另加。
- **判断**（`service/aigc/VisibleLabelService`）：上面 `AigcFileLabels.enabled()` + 这个对话的用量记录里**有一条**来自平台。隐藏标识要**全部**来自平台才写（它写了公司名），两者不要合并成一个条件。从手机复制来的对话在本机没有用量记录，判断不出，不加。
- **默认带**。不带只有一种情况：当前连着的官网账户，在**现行条款版本**下申请过。换账户、撤回、条款换版本都恢复成带；没有已生效的条款（`GET /api/account/ai-label` 回空或 404）时不问、不给开关、一律带。
- **位置**（`AigcVisibleMark`）：Word 是正文最前面单独一段小灰字；PPT 是第一页空角的小文本框（右下、左下、右上、左上依次找，都有内容就末尾加一页，`AigcSlideMark`）；Excel 是末尾名为「AI生成内容」的工作表，不插行、打开仍停在原表（`AigcSheetMark`）。GB 45438-2025 没有提页眉，不要挪进页眉；文字固定为中文「AI生成内容」，不翻译，前端词条用 `{label}`。复制时是第一行。
- **AI 新建文件不当场问**：先按默认带着写完，一轮从「在跑」到「停了」、窗口又在前面时才问（`pages/project-overview/aiMadeFiles.js`）；没人在就等回来，打开项目时补问。选了「不加」再问要不要把刚才那批（本人、7 天内最近一批、`VisibleLabelFiles`）里的也去掉：只去掉我们写的那一处，改过的不动，存不下盘的文件不动。
- **空白稿里标识先占了第一段**：`office_thread.js` 的 `streamEnsureActive` 要把光标移到标识后面、按空文档算，`stream_insert` 的 `complete` 分支要先调它再拆段；否则首个 `#` 不再是居中主标题、正文沿用小灰字。新建工具的返回里要告诉模型别动标识（`DocumentEditTools.visibleLabelNote`）。
- **留在本机**：每次复制、导出在 `labels.jsonl` 记一行（`source` 为 `copy-answer` / `export-answer`，`visible` 记带没带）。**不许上传**。
- **发给官网**（`VisibleLabelRecordSender`）：只有申请和撤回，四项 `id / answer / answeredAt / termsVersion`；选「保留标识」不发。加字段要先改 `legal/PRIVACY.md` 和官网接口。
- 前端：询问和加那一行都在 `utils/visibleLabel.js`，导出加不加由后端定；设置在「隐私与数据」（`DocGeneratorSetting.vue`，词条 `account.visibleLabel*`）。
- 测试：`AigcVisibleMarkTest`、`AigcVisibleMarkFormatsTest`、`VisibleLabelFilesTest`、`VisibleLabelControllerTest`、`npm run test:lowa-aigc-record`、`VisibleLabelServiceTest`、`VisibleLabelRecordSenderTest`、`frontend/tests/chat/visible-label.test.mjs`。

## 已知地雷（节选）

- **AI 新建文件一律带上目的地**：新增「在项目里建文件」的工具时必须有可选 `parentFolderId` 并走 `createAgentFile`，否则用户指定的文件夹在结构上就无法表达（dev-board#465 的症状：文件默默出现在项目根目录、无任何报错）。`NewFileFolderContractTest` 反射扫 `@P`，漏了即转红。
- **流式写入这条路没有 ack**：`doc_stream_data` 是单向 SSE，后端拿不到落字结果。任何「不写就 return」的分支都必须留下缓冲 + 记原因 + 最终报到对话里，否则症状恒为「文件建好了、正文空白、谁都没报错」。回归 `frontend/tests/project-home/doc-stream-failure-surfaced.test.mjs`。
- **报告类交付物不写进当前文档**（dev-board#464）：`ContextAssemblerService.activeDocumentReminder` 的 docx 分支（zh 与 en 两份）末位有一条输出目标规则——核查/比对/分析/汇总类任务在对话里作答或 `write_docx` 新建文件，不把报告正文写进用户打开的那份文档。它**刻意让路给审查类技能**（命中「合同审查」时以 skill.yml 的 output 为准：文档本身是交付物），也**刻意不动前面那句 doc_link_evidence**（底稿关联机制，dev-board#100）。改这段要 zh/en 一起改，`ContextAssemblerServiceTest` 两条用例钉着。
- 流式中断（onError）也会发 doc_stream_end——新增流式相关终止分支时别忘了这个收尾信号，否则 worker 状态机残留半张表。
