# ai-chat / SSE 事件名清单与载荷

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 同页后台出图与聊天共用 SSE（dev-board#1595）

`useAgentStream` 的 `X-Client-Instance` 是页面身份，后端同会话只有一个 emitter。
同页的诉讼出图和右侧聊天必须通过 `sharedAgentConnection.mjs` 共用传输，否则两者切入同一会话会互踢并无限重连。
共享层按后端 URL、会话 URL、会话认证与页面实例隔离，按完整 SSE 帧分发；每个消费者仍独立维护气泡和状态。
新订阅者加入时轮换一次底层连接，保持既有消费者流不关闭，带已交付游标请求服务端补发与 state_recovery；各解析器沿既有事件 ID 去重，不在共享层自造历史快照。最后一个消费者退出才中止底层请求。
诉讼面板继续仅捕获文件交付编号，不把编辑器指令转发到活动文档。
回归：`frontend/tests/project-home/shared-agent-connection.test.mjs` 包含真实双 composable、完整帧、中文、游标、断开与完成状态验证。

**SSE**
- `service/ai/SseEmitterService.java` — 连接池（cid→SseEmitter，超时 30 分钟，建连发 connected）。**所有事件唯一出口**。生产者：Orchestrator、StreamHandler、Controller、TodoListService(plan_update)、BackgroundTaskService(background_task_*/heartbeat/task_progress)、SubAgentService、EditorBridgeService。**15s 心跳广播**（@PostConstruct 调度器，穿透代理空闲回收 + 前端判活依据）；同 ID 重连会 complete 旧 emitter，回调移除一律用两参 remove(id, emitter) 防摘掉新连接。

## SSE 事件名清单

**context_progress**：附件准备登记进度，`{stage:"preparing",completed,total,name,done}`。登记完成不代表正文已读，终态由既有error/cancelled/bubble_end处理（dev-board#1634）。

**save_wait**：摘要兜底在等「包含 AI 最后一笔的保存」时的非终态通知，`{"waiting":true}` 开始、`{"waiting":false}` 结束（已有覆盖保存时不发）。前端据此在聊天区显示「正在确认文档已保存…」（`chat.saveWaiting`），bubble_end/error/cancelled 时也清掉（dev-board#2407）。

**收费工具的价格卡**（dev-board#2827）：`AgentOrchestrator.priceGate` 与破坏性确认共用同一条暂停链（编排器里统一经 `keepPendingCall` 登记，先登记再把卡发给用户 → `ask_user_question` → 下一轮 `replayPendingCall`）。主回合第一次用到 `PaidServicePrices.TOOL_SERVICES` 里的工具时，在分发之前停下出卡（`PriceCard`）；点「继续」记下并原样执行，点「先不用」不调用，「重试」重新取价。卡带着出价时的付款账户（`PendingCall.payer`），账户或站点变了这张卡作废：不调用，按现在的账户另出一张；分发包在 `PaidCallScope` 里，网关发出前再核对一次（见 ref/licensing-billing/prices.md）。子 Agent 出不了卡：`SubAgentService` 拒绝并让主 Agent 去调。交办运行没人在场，不出卡。**新增按次收费的工具必须加进 `TOOL_SERVICES`**，否则会先花钱。

**account_action_required**：付费工具或异步 PPT 任务需要登录/充值的非终态通知，JSON 包含 `code`、`message` 与 `reason`，并带 `kind` 或 `gatewayKind`。前端打开相应弹框，不据此结束聊天流；模型自身的账户失败仍走终态 `error`。

connected / bubble_start / **model_routed**（智能模式 Auto 下后端 0ms 路由器完成档位/模型分派后立即发出的非终态通知，`{"requestedModel":"auto","modelId":"…","modelName":"…","tier":"FAST|BALANCED|DEEP","reason":"…"}`，前端据此在气泡头部/思考卡展示本次实际命中模型，dev-board#1434）/ text_delta / **reasoning_delta**（思考型模型的 reasoning 增量，`{"content":"…"}`，只进思考卡、不进正文；随消息落 `reasoning` 列，state_recovery 的 `events` 里按序带着它，重连/切回后原样重放，见「思考记录的持久化与断线恢复」）/ artifact / token_usage / bubble_end（status: finished|paused|awaiting_approval|awaiting_input；外加 **documentEdited**，见下）/ error / cancelled / **file_change**（见下）/ client_action / title_update / doc_stream_data（旧名 wps_stream_data 已于 dev-board#816 摘除，出站单名）/ doc_stream_end（编辑器流式写入收尾，前端据此落盘并报失败）/ state_recovery（断线重连快照）/ run_state / plan_update / **skill_update** / background_task_start / background_task_complete / task_progress / heartbeat / subtask_progress / **pass_progress**（整篇分段过卷进度，dev-board#422）/ **context_notice**（附件降级/截断/丢弃 + 上下文超窗，见下）/ inbox_updated / input_applied / **superseded**（本连接已被同会话的另一个客户端实例接管，见下）/ **provider_retry**（首字节前只收到保活、后端已换一家供应商重发，`{"from":"<供应商显示名或 unknown>"}`，只驱动思考卡副文案，dev-board#1061）/ **ask_user**（ask_user 工具的结构化提问，带版本号 `v`，紧跟在同一问题的 `<question kind="ask_user">` 标记之后、`bubble_end status=awaiting_input` 之前，见上文「向用户提问 ask_user 工具」） / **harness_adaptation**（Harness² 运行时自愈动作通知，`{"layer":"INVARIANT|DOMAIN","action":"EXPAND_TOOL_CATEGORY|ANCHOR_PROBE_RECOVERY|MOUNT_DOMAIN_SKILL|CLARIFY_WITH_USER","target","failedTool","diagnosis","recoveryAction"}`，dev-board#1481） / **verification_report**（VeriHarness 声明式收尾证据挑战结构化报告，`{"skillId","status":"VERIFIED_CLEAN|GAPS_FOUND|UNVERIFIED","supportedCount","unverifiedCount","conflictCount","totalChecked","items","summary"}`，dev-board#1481） / **harness_evolution**（对比式用户自进化记忆沉淀通知，`{"id","triggerType","layer","scope","spaceId","topicPath","title","ruleSummary","contrastSummary","promotedSkillId"}`，dev-board#1481）。前端分派均在 useAgentStream.handleEvent。超限 paused 契约见 PR#172。

**`error` 事件有两种载荷**（2026-09-29，dev-board#1046 登录后置）：编排器捕获 `AccountException` 的两处
（主循环 catch、故障转移取模型失败）发 JSON `{message, code, kind, reason?}`（`AgentOrchestrator.accountErrorPayload`，
`NOT_CONNECTED` → `code:4011` + `reason`（缺省 `platform_ai`），其余 kind → `code:1`）；附件等待失败另发 JSON `{code,messageKey,message}`：`CONTEXT_PREPARATION_TIMEOUT`、`ATTACHMENT_READER_BUSY`、`ATTACHMENTS_REQUIRE_TOOLS`；前端按已知code映射20语令牌，历史保存请求语言文案。**其余 error 路径仍是字符串**
（`LlmErrorClassifier` 那几个 `AI_*` 标记照旧 includes 判定）。桌面 `useAgentStream` 在 `const errMsg = dataStr` 锚点之前
用 `parseAccountErrorPayload` 先试 JSON——`tests/project-home/network-unreachable-notice.test.mjs` 按这个锚点把分支抠出来真跑，
改这段要连同那里的 `accountPayload` 参数一起改。插件 `chatSession.js` 本来就 `JSON.parse(data).message`，不用动。
落库的 ASSISTANT 消息仍是那句纯文案，不是 JSON。4011 契约全貌见 ref/licensing-billing/login-in-place.md「就地登录与 4011」。

**载荷一律由调用方自己序列化成字符串**：`SseEmitterService.send(cid, event, data)` 里是 `String.valueOf(data)`，**不替谁转 JSON**。传裸 `Map.of(...)` 出来的是 Java 的 `toString()`（`{content=正文}`），客户端 `JSON.parse` 当场抛错——而抛错往往被 catch 吞成一行 console.error，于是表现为「功能整条静默失效、前后端都不报错」。#663（2026-08-30）把 `send` 从 `SseEmitter.event().data(Object)`（Spring 用 Jackson 转换器序列化）改成 `String.valueOf` 时，全仓只有 `doc_stream_data` / `wps_stream_data` 两行传的是裸 Map，AI 流式写入新建文档的正文因此三周多一个字都没到过编辑器（dev-board#465 描述的症状）。现已改用既有的 `AgentOrchestrator.jsonContentEnvelope(token)`（与 `text_delta` 同一个信封，转义交给 Jackson）。护栏 `SseEventPayloadJsonContractTest` 扫源码，任何 `sseEmitterService.send` 传裸容器即红；前端侧 `useAgentStream` 的 `doc_stream_data` 分支**先 parse 成功再置 `isEditorStreaming` 与占位符**（反过来会让坏载荷表现成「看起来正在写」），护栏 `tests/project-home/doc-stream-bad-payload.test.mjs`。

**事件名与本清单的对拍有测试守着**（`SseEventNameDocContractTest`）：后端发出的每个字面量事件名都必须在这一节里出现——「加了事件、文档没加」不会有任何东西报错，下一个照着文档写客户端的人只会认为那个事件不存在。反向不校验（清单里可以留已经摘掉的旧名，如 wps_stream_data 那条双轨）。

**`file_change` 载荷** `{fileName, changeType: ADDED|MODIFIED, fileId: Long|null, projectId: Long|null}`（`fileId` 是 dev-board#852 新增字段，只加不改，旧客户端不读它）。
由 `AgentOrchestrator.applyToolSideEffects` 按 `@ToolMeta` 发出：新建白名单先取结构化成功结果的真实 ID（见 #1181）；其他有 `fileArg` 的取参数里的文件名、`fileId` 为 null；
没有 `fileArg` 的 doc_\*/sheet_\*/slide_\*（`actsOnActiveDocument`，排除 `sheet_create_file`/`doc_start_stream` 这两个新建类）
用本轮活跃文档（`RunGuard.activeFileId/activeFileName`，名字为空时按 id 查 `ProjectFileService.getFile`）的**真名 + fileId**；
其余没有 `fileArg` 的工具（pdf_\* / text_\* 一族）参数里有数字型 `fileId` 时按它查回**真名 + 该 id**（`fileByIdArg`），查不到则当作不知道；
都说不出时文件名报「当前文档」（`activeDocDisplayName(null)` 口径）、`fileId` 为 null，**仍要发**——改动卡片与检查点依赖这条 MODIFIED。
**不许再出现字面量 `"Current Document"`**：它曾让改动卡片按名字找文件，在用户刚改完的那份表格上弹「未找到文件: Current Document」。
历史落库 `conversation_file_change` 没有 id 列，只存名字（未做 DDL）；前端 `utils/chatFileChange.js` 把旧字面量与「当前文档」
都当占位处理（有活跃标签就切过去，没有就提示先打开文档），`handleOpenFileFromChat` 按 fileId 优先、名字其次，
命中当前活跃标签只 `activateTab` 不重开。回归：`AgentOrchestratorFileChangeTargetTest`、`frontend/tests/project-home/chat-file-change-target.test.mjs`。

**断点续传与窗口移交（`X-Client-Instance` / `Last-Event-ID` / `superseded`，dev-board#803）**：后端 `/connect` 一直支持这两个可选请求头（`AiAgentController.connect` → `SseEmitterService.createConnection`），**桌面端 2026-09-22 起才开始上送**，此前只有 Office 任务窗格带。
- `X-Client-Instance` = 客户端实例身份。换了实例时后端给旧连接发一条 `superseded` 再关（`{"reason":"another_pane"}`），**不带这个头时那段移交逻辑整块不触发**：旧窗口只看到流断了，45 秒心跳判死后退避重连，又把新窗口顶掉，两边无限互顶。桌面端的实例 id 在 `useAgentStream` 模块级的 `clientInstanceId()` 里，存 `sessionStorage`（按标签页/窗口隔离，所以两个窗口天然不同；同一个窗口刷新沿用同一个 id——刷新是同一个窗口重连，不该触发移交）。
- `Last-Event-ID` = SSE 规范的断点续传游标。后端只给**可补发**的事件打 id（`bufferable()`：heartbeat / connected / superseded 除外），重连时补发 `id > since` 的缓冲事件。正文有 `state_recovery` 全量快照兜底；`file_change` 没有。`client_action`（编辑器指令）与 `doc_stream_*` 靠补发加认领保证不丢不重，切走期间由后台跟随代收，见 `ref/ai-doc-bridge/edits-while-away.md`。
- 前端侧三处：`parseSSELineFull` 认 `id:` 行并在**派发之前**推进游标（handleEvent 抛异常也不该让同一条事件下次重连再来一遍）；**id 不大于已收过的一律丢弃**（补发重了的代价是正文凭空多一段、或一条迟到的 `bubble_end` 把新一轮的气泡当场结束掉，两种都不报错）；`handleEvent` 的 `superseded` 分支置闸 + 停重连 + `linkStatus.state='superseded'`。**游标按 conversationId 计数，`resetSSE` 必须清零**（切回还在跑的对话时由 `resumeFrom` 恢复成离开时的序号），否则新会话的前几条事件会被去重当成补发丢掉。
- **`superseded` 闸在建连成功时放掉**（`connectSSE` 里与 `linkStatus='live'` 同处）：用户在这个窗口主动发消息把会话抢回来之后，闸还挂着的话此后任何一次断线都不会再重连。
- **地雷：新增任何自定义请求头都要同步 `config/CorsConfig.java` 的 `Access-Control-Allow-Headers`。** 桌面端页面与后端是两个 origin（页面在 dev/打包端口，后端在 127.0.0.1:52xx），带自定义头一定触发预检；漏了名字的表现是**整条 SSE 建连被浏览器拦在预检上**——对话完全不出字，而后端日志里干干净净（请求根本没到服务器）。本次实测就是这么撞上的，护栏 `CorsPreflightHeadersTest`。
- 护栏：`tests/project-home/agent-stream-connect.test.mjs`（请求头）、`tests/project-home/agent-stream-replay.test.mjs`（游标推进与去重）、`CorsPreflightHeadersTest`。

**`bubble_end.documentEdited`（本轮动过文档没有，dev-board#728）**：布尔，**所有发送点全部带上**（paused 的 reason 现有 max_tokens / no_progress / user_pause），载荷形如 `{"status":"finished","documentEdited":true}`（paused 那两条仍是 `{"status":"paused","reason":"…","documentEdited":…}`，字段顺序 status → reason → documentEdited）。
- **语义**：本轮**成功**调用过 `doc_`/`sheet_`/`slide_` 里的**写入类**工具，**或**成功写了有撤销快照的文本文件（`write_file(mode=overwrite)` / `text_find_replace` 且没回 `未改动：`、`DocumentCheckpointService.hasCheckpoint(conv, fileId)` 为真；dev-board#2087——此前 .md/.txt 被改写后「撤销本次 AI 修改」从不出现）。历史回灌的前端镜像 `documentEditedFromProcesses` 不认这两个工具（参数被截断、看不出 mode），刷新后该轮撤销入口不出。判据 `ClientCapabilityService.isDocumentWritingTool`，记在 `AgentOrchestrator.dispatchTool` 这一个 funnel 上（原生与 XML 两条工具循环都经过它），状态挂 `RunGuard.documentEdited`（轮次级，置位后不清零）。
- **两个判据必须分开，别合并**：`isLowaTool`（宽前缀，回答「要不要 LOWA 编辑器」）给 `isToolVisible` 用——Office 会话里连 `doc_get_document_text` 都执行不了，读取工具必须仍算 LOWA 工具；`isDocumentWritingTool`（前缀 **且** 不匹配只读名模式）给 `documentEdited` 用。合过一次就出过事：按宽前缀判，「先读文档、再起草一条条款」那一轮因为调过 `doc_get_document_text` 被判成「改过文档」，回复下方的按钮被误藏，而那恰恰是最该出按钮的场景。
- **判据是工具名而不是 `@ToolMeta.fileEffect`**：这条不因注解补齐而改。历史上最常用的写入原语（doc_insert_at_cursor / doc_replace_selection / doc_delete_text …）压根没声明 fileEffect，按它判会把真正的编辑漏成「没动过」；审计 B-02 后 DocumentEditTools 已全部补齐（doc_/sheet_/slide_ 共 113 个，现只剩 SlideEditTools 的 5 个**只读**工具没有注解，对副作用无影响），但判据仍**不许**改成读 fileEffect——① 分类不能依赖注解纪律，漏标一个就静默错判；② 两者语义本就不重合：`doc_collapse_cursor` 按名算写入侧（拿不准算写入）却不该建检查点，`doc_start_stream` 反过来要 MODIFIED 但真正落字的是流。
- **只读名模式里有两个真实的坑，改之前先看这两条**：① `doc_find_replace` 以 `find_` 开头却是全仓最常用的**写入**原语，所以 `find` 不能做词头，只有 `find_text` 进精确名单；② `doc_set_selection` 只挪选区（只读）而 `doc_replace_selection` / `doc_delete_selection` / `doc_format_selection` 都是写入，所以 `selection` 不能做子串匹配，只有 `set_selection` 进精确名单。词头一律 `(?:_|$)` 收尾（`inspect` 松绑会咬到 `insert_*`、`list` 会咬到 `link_`）。**拿不准的一律算写入**（doc_undo / doc_redo / doc_restore_checkpoint / doc_collapse_cursor 都在写入侧）。
- **归类的权威清单在 `DocumentWritingToolClassificationTest.EXPECTED_READ_ONLY`（31 条只读 / 113 条总计）**，那条测试扫真实工具类的方法名逐名对拍——**新增 doc_/sheet_/slide_ 工具而没人归类就会当场红**，逼着加卡的人自己决定它改不改文档。
- **新增 bubble_end 发送点必须走 `bubbleEndPayload(guard, status[, reason])`**，不要再手写 JSON。漏一个的表现是前端在那条路径上读到 undefined、按「没编辑过」把按钮放出来，而那恰恰是编辑最多的几条路径之一。
- **消费者**：前端 `useAgentStream` 把它与 `status` 一起落到气泡（`bubble.documentEdited` / `bubble.status`，两者都在 `createAssistantBubble` 里预声明——不预声明就不是响应式的），`RootBubble` 的 `showUseInDocument` 据此决定「用到文档」那组操作出不出。判定全在纯函数 `frontend/src/utils/useInDocumentVisibility.js`：正文非空且流已结束、未动过文档、不是反问态（`bubble.question` 或 `status === 'awaiting_input'`）、且正文纯文本化后 ≥ `USE_IN_DOCUMENT_MIN_CHARS`(50) 或含列表/标题结构。**「多段」刻意不算结构信号**——`bubble.content` 是「调工具前随口说的那句」与 `<final>` 正文拼起来的、中间由解析器补了空行，按段落数放行等于架空长度门槛。
- **历史回灌另有一份镜像判据**：`GET /api/ai/history` 回的是原始协议正文、没有这个字段，`parseAssistantHistory` 用 `documentEditedFromProcesses` 从执行日志里的 `<tool_code>` 工具名 + `<tool_output status="SUCCESS">` 复原。**那份只读名模式是 Java 侧的镜像**，由 `tests/project-home/use-in-document-visibility.test.mjs` 把仓库里全部 113 个工具名喂进前端规则、与后端那份权威清单逐名比对（清单只有一份，两侧各自对着它验），改后端判据要一起改；不补这一份的表现是「刷新前不显示、刷新后按钮全冒出来」。
- Office/WPS 任务窗格（`sse.js` / `chatSession.js`）忽略未知字段，不受影响；缺字段一律按 false（旧后端 / 其它客户端兼容）。
- **第二个消费者在版本记录那一侧（dev-board#822）**：`Loop Finished` 分支把同一个 `guard.documentEdited()` 传给 `workSessionService.commitAiRound(projectId, userId, documentEdited)`，它是「这一轮该不该给案卷开一段工作」的两条判据之一（另一条是工作区真的脏了，见 `version-control.md`）。**为什么非它不可**：`doc_*`/`sheet_*`/`slide_*` 的改动先落在前端编辑器里，字节要等自动保存才回到服务端，落版这一刻工作区往往还是干净的，服务端没有别的办法知道这一轮写过东西。反过来，只读轮（本轮只调了 `doc_list_project_files` 之类）两条判据都不成立，不开工作段——旧实现无条件开段，律师只问一句话案卷就进「工作中」，随后「取回最新稿」「交稿」被 `CloudSyncService.requireCleanForCloudOps` 挡掉，v0.46.3 发版门的 app-e2e J14-准备因此确定性红。所以**这个标志的准确性现在有两处后果**：报错会让「用到文档」按钮出错，还会让案卷的工作段状态出错。护栏 `AgentOrchestratorDocumentEditedFlagTest.readOnlyTurnTellsVersionRecordingNothingWasWritten` / `.writingTurnTellsVersionRecordingToOpenASession`。

**`context_notice`（本轮附件被怎么处理了，dev-board#801 K21 ⑦ / #812 K32 ⑥⑦）**：载荷 `{"kind":"truncated|dropped|ocr_fallback|image_limit|image_too_large|unreadable|budget_exhausted|overflow","fileId":"9","name":"合同.docx","detail":"50000"}`（`name`/`detail` 可缺省）。前六个 kind 的生产者只有 `ContextAssemblerService` 经 `ContextTurnSink`，发生在 assemble 期间（首 token 之前）。另有 `ai_blocked` / `ai_blocked_earlier` 两个 kind（「不给 AI 看」的文件），见 `ai-blocked-files.md`。
- **`budget_exhausted`（K32 ⑦）**：本轮附件正文的**合计**字符额度用完了（`ai.context.files.max-total-attachment-chars`，默认 120000），这一份一个字的正文都没进去（`<file>` 壳仍然保留，模型可以按需 `read_document`）。`detail` 是**字符数**。**刻意不复用 `dropped`**：那句文案写死是「一轮最多带 N 份材料」、detail 是份数，套进去会渲染成「一轮最多带 120000 份材料」。为什么需要这道总闸：单文件 50000 × 文件数 10 乘起来没有总闸，十份长合同 = 50 万字符全进 system，而 system 在压缩的保护区里，一旦它自己超窗，**这个会话此后每发一条消息都必死**。
- **`overflow`（K32 ⑥）**：唯一**不描述某一个附件**的 kind，也是唯一由 `AgentOrchestrator` （不是 assemble）发的——服务商已用 400 证实装不下、`forceCompact` 又返回了原实例（压不动）。载荷只有 `{"kind":"overflow"}`。原来这条路只有一行 warn 日志，用户看到「又失败了」，而唯一的出路（去掉几份附件）没有任何东西指向它。文案必须给出可执行的下一步。
- **八个 kind 不许合并**：它们对用户是八句不同的话，处置也不同——该换模型的（ocr_fallback）、该少贴几张的（image_limit）、该压缩图片的（image_too_large）、该删掉几份材料的（dropped）、该知道只读了前 N 字的（truncated）、该知道这份根本读不出字的（unreadable）、该删掉几份材料的另一种（budget_exhausted：字数而不是份数）、以及整轮装不下的（overflow）。合成一句「未能处理」等于什么都没说，那正是改造前的状态（三条降级路共用一句「超出本轮张数或单张体积上限，或读取失败」）。
- **前端落在最后一条用户气泡上**（`bubble.contextNotices`，`createUserBubble` 里预声明成 `[]`），渲染成气泡下方一行小字，**不弹 toast**——它说的是既成事实，不需要用户点确认。分派放在气泡守卫**之前**（与 plan_update 同理：重连/切回会话时助手气泡指针为 null）。
- **历史回灌不重放**：`GET /api/ai/history` 不带它，`loadMessages` 里 `contextNotices` 恒为 `[]`。降级是「那一轮发生的事」，刷新之后再说一遍只是噪音。
- 认不出的 kind 回退成一句通用说明，**绝不整条吞掉**——那就又变回静默降级了。Office/WPS 任务窗格忽略未知事件名，不受影响。

**`pass_progress`（整篇分段过卷进度）**：载荷 `{"chunk":3,"total":12,"replaced":7,"done":false}`——`chunk`/`total` 是块序号与总块数（1 起），`replaced` 是**全程累计**成功改动处数（不是本块的），`done=true` 表示过卷结束（收尾或 stop）。生产者只有 `OfficeEditTools.office_pass_step`，每次返回后发一条。消费者目前只有 Office/WPS 任务窗格（`office-addin/taskpane/lib/chatSession.js` 的 `passProgress`），主前端 useAgentStream 未消费（桌面端走 LOWA，没有这个工具）。纯展示：发不出去不影响工具结果，客户端收到坏载荷也只是静默忽略。**`done` 之后客户端必须归位**——挂着「12/12 段」比不显示更误导。

**`skill_update`（本轮生效的 skill 清单）**：载荷 `{"skills":[{"id","name","source"}]}`，source ∈ `auto`（触发词自动命中）/ `manual`（用户在面板里主动选的，含旧字段 pinnedSkillId）；`name` 已由 `SkillRouter.displayName` 按应用语言解析（en 优先 name_en）。生产者只有 `AgentOrchestrator`，紧跟 `activateForTurn` 之后发一次。
- **每轮必发、空也发**：前端拿它做整表覆写（`useAgentStream.activeSkills`），漏发一次上一轮的 chip 就一直挂着，用户以为某个技能还生效着。
- **ASK 模式恒发空列表**：该模式不传工具、ContextAssembler 也跳过 skill 注入，手动选择在 ASK 下不参与激活——不让「面板亮着 skill、实际什么都没注入」这种显示与实际不一致的状态出现。
- 前端分派放在**气泡守卫之前**（与 plan_update 同理）：切回会话/重连时 `currentAssistantBubble` 为 null，挂守卫后面就再也收不到。
- 「新出现的自动命中 skill」才触发 chip 闪现 + toast（`skillNotice`），手动选的和连续几轮都命中的同一枚都不闪——那是噪音不是信息。
- **服务器维护（dev-board#3198）**：流断开或发送收到维护回答时，已有对话与草稿保留，恢复后重连，不自动重发提问；AI 通道自己在维护时气泡提示键是 `maintenance`（不带时间）。规则见 `.claude/agents/ref/eng-infra/server-maintenance.md`。
