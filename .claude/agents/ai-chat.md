---
name: ai-chat
description: AI 对话编排领域。任务涉及编排器 AgentOrchestrator、ToolRegistry、SSE 事件流、上下文组装、记忆系统、MCP、子 Agent、模型路由、回放评测时，先读本文档再动代码。
---

# AI 对话编排 领域地图

职责边界：AI 对话功能本身（编排循环、工具注册分发、记忆、SSE、前端聊天 UI、评测）。AI→编辑器指令链路属 ai-doc-bridge 领域；skill 机制属 plugin-system 领域（但 SkillRouter 在编排循环里有两处旁路接入点）。

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：完整链路、配置、已知地雷、验证、跨主题契约。文件地图、清单和单个功能的说明在 `.claude/agents/ref/ai-chat/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 ai-chat.md 某一节」而这里没有时，用小节名或类名搜：`grep -rn "关键词" .claude/agents/ref/ai-chat/`。
- 本文件下文说的「关键文件」一节（契约 D 的定义）现在在 `conversations-and-runs.md`，「工具规格瘦身与渐进披露」在 `tool-disclosure.md`。
- **新功能的说明写进对应的参考文件**，不写进本文件；只有每个任务都要知道的契约或地雷才加到这里。新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。

**对话与运行**

- `conversations-and-runs.md`：`AiAgentController` / `AiChatController`、会话列表与权限、`displayContent`、运行状态、任务清单、runId / `RunGuard` 轮次隔离、inbox 与运行中插话、断线恢复与思考记录、重启接续、线程池。红线：模型只看 `content`，不读 `displayContent` 与 `reasoning`；skill 由 `skillRouter.activeSkills` 取，组装器不再 match 一次；新增停机/终止状态同步四处；推正文一律经 `sendTextDelta`；正文权限不放开；旧 inbox 项起跑前按原项目、原用户重查成员权限与 `isClient`。
- `run-control.md`：自动压缩、步数预算与批量原语、轮数提醒、写后核对、StuckDetector、取消 / 暂停 / 撤销本次修改。红线：压缩保留段不以工具结果打头；批量失败只重试 FAILED、不整批重发；新增工具循环必须带取消检查点，`trackInflight` 登记后再查一次取消；提示词不承诺暂停或步数上限。
- `rollback-and-undo.md`：回退（edit-and-resend）、自动存档、从此分叉、用户撤回 AI 修改后的提醒。红线：回退连目标消息一起删，前后端同源；服务器上不落盘撤回记录；父会话正文不当标题显示。
- `sse-events.md`：**SSE 事件名清单**与各载荷、`SseEmitterService`、续传游标、检查点判据、`context_notice`。红线：新增事件必须写进那份清单（`SseEventNameDocContractTest` 对拍）；载荷由调用方自己序列化；`bubble_end` 走 `bubbleEndPayload`；八个 `context_notice` kind 不合并；不许出现 `"Current Document"`。
- `clarification.md`：`<question>` / ask_user、反问卡、续轮、标签兼容、本轮文件成果。红线：`parseError` 先检查、不派发工具；`AWAITING_INPUT` 不置 `isStreaming`；不用正则把正文里的 A/B 转成授权卡。

**提示词与上下文**

- `prompt-context.md`：`ContextAssemblerService`、system_prompt 与能力片段、enforcement、提示缓存、首 token 准备链、耗时口径 `TurnTimings`。红线：每轮会变的内容一律放到 `SYSTEM_VOLATILE_SEPARATOR` 之后（放错不报错，只是缓存全废）；中英两版协议面逐条一致；基底提示与 enforcement 不点名挑客户端的工具；新的停机/输出形态必须同时改 enforcement；线程池里重放并清掉 ThreadLocal；读路径不同步写；只要求标出问题的合同审查不许动既有文件正文，判据 `MarkOnlyRequest` 用白名单剩余法，不许改成列举「改」的说法。
- `attachments-and-images.md`：附件、当前文档 chip、跨轮携带、配额与截断、图片视觉直送与 OCR 降级、逐份读一批文件、采集预读。红线：同一张图不许既进视觉又进 OCR；降级必须明示；读字节过 `ToolFileGuard.rejectIfOutsideProject`；能不能看图只看后端目录下发的值；图片 token 不按 base64 长度算；不自动重放在途 OCR；`ProjectContextHolder` 必须在 `assemble` 最开头设置（否则可能拿到上一个项目的 id，不报错）。
- `memory-and-knowledge.md`：`project_memory`、团队知识库自动检索、主动项目取材、Office 会话隐私。红线：`project_memory` 不是项目档案的落点；活跃文档禁令不能拦住列出其他参考；Office 会话保存前移除工具原始载荷，且不自动摘要成长期记忆；写个人记忆前先问 `MatterNames`，带本案名称的只存本案；个人习惯只由律师点头才记（`KeepAskService`），记下的话不给交办运行；核心信息卡的新写入者要有来源记忆或在 `CoreCard.current` 里说明；`ProjectMemoryExtractor` 读卡用 `getStoredProjectMemory`；`MemoryDocumentService.write` 加锁前不装载 `MemoryDocument`。

**模型与供应商**

- `models-and-providers.md`：`ChatModelFactory`、平台通道、模型目录、区域判定、价格显示、Ollama、百炼、支出准入、模拟模型。红线：判定顺序不变；平台通道取不到 key 绝不回退 BYOK；两套费用分开标注；账户类失败不带 `code=4010`；前端不硬编码模型清单、不自取 `models[0]`；价格测试红了不放宽容差；不编造汇率，自备 Key 不乘平台汇率；账户指纹在入执行队列前写入 `RunGuard`；connect / disconnect 必须 `resetBaseline()`；读 `inputPricePerMillion` 前先看 `priceKnown`；三张价目不混用；是不是用户自己的账户只问 `usesOwnAccount()`，不看 `resolveProvider()`；自己的账户出错绝不自动重试、换模型或改走官方；后台请求只走 `getAuxChatModel` / `helperModelId` / `namedHelperModelId`；`PendingCall.ownAccount` 与 `payer` 不合并；用官方生图先问同意再取许可，同一许可不用两次，余额检查写在 `runAuthorizedOfficial` 里面。
- `smart-routing.md`：智能模式（Auto）、价格上限、Jev / 决策辅助、辅助模型与子 Agent 的模型和身份作用域。红线：预选不等于授权，不放回无权工具；不把整份 messages、工具参数或文档内容传给判断模型；`PlatformAiUserScope` 跨线程必须带过去；记账带模型 ID；国际平台通道的请求都带 `service_tier:"default"`，价目表里有的模型并带 `max_price`；平台累计差额与 Jev 的 cost 不叠加；自己拼请求体的平台调用必须过 `withPlatformRouting`，新增取平台密钥或建模型请求的地方先登记进 `IntlPlatformCallSitesTest`。
- `provider-streaming-and-errors.md`：`OpenRouterStreamingChatModel`、思考强度、供应商路由与换家、零留存、看门狗、失败分类、故障转移、预算基数、代理端口。红线：不整体放宽 403；故障转移只换 modelId、通道不变、候选必须在白名单；零留存模型只转移到零留存模型，对用户不提零留存；有 token 流出就不重放；历史可用预算不低于 79000；辅助调用记账一律用 `modelIdOf(模型对象)`。

**工具**

- `tool-registry.md`：`ToolRegistry` 执行与绑定、`tools/` 全表、权限与编号核对、破坏性确认、PLAN 只读、工具合并与旧名、XML 兜底、审计。红线：新工具必须在权限表登记一行；`LEGACY_DEFAULTS` 只给可选参数；可不传的参数显式 `@P(required = false)`；按路径读磁盘的工具必须过统一核对；模型自写的工具结果不放行；下发顺序不引入 HashMap 迭代；事项的项目由服务端核对用户原话；审计绝不记参数值与输出；编辑器开不了修订的那张卡，答复后不重放原调用；新增按次收费的工具必须加进 `TOOL_SERVICES`，否则会先花钱；付款账户变了价格卡作废，子 Agent 遇收费工具一律拒绝；同一条消息已有原生调用时，正文里的调用一律不执行，也不能不告诉模型。
- `tool-visibility.md`：会话能力（LOWA / Office / WEB / none）、`requiresHost`、活跃文档类型、skill 白名单、账户可用性、一轮内工具集。红线：新增内置工具必须在 `WebClientToolSurface` 归类；网页会话不许回落 LOWA；声明层只收窄不放宽；文档类型判不准倒向全集；任一 passthrough skill 生效就整轮不裁；一轮内工具只增不减；skill 白名单放不回 `offerToModel = false` 的工具。
- `tool-disclosure.md`：渐进披露、核心集、类目裁剪、`list_tools` / `use_skill`、关键词放回、规格体量、提示点名即首轮下发。红线：常驻提示点名的工具必须首轮下发；中途生效只加不减；放回集不写进提示的稳定段；类目规则顺序是契约；声明式插件工具所需权限必须都在 manifest 里，`HostServiceRegistry` 每次重核成员权限。
- `ai-blocked-files.md`：「不给 AI 看」的文件：唯一判断 `ProjectFileAccessService.canAiRead`、标记怎么存、谁能改、旧对话与记忆、`AiBlockedReadersTest` / `AiBlockedFileAcceptanceTest` 两张登记表。红线：**新写任何一处把文件内容或文件名交给模型的代码，先过这个判断**；新工具在 `ai-blocked-tools.json` 登记一行；拒绝的话绝不带原件名；查不到记录、没有检查服务都拒绝；标记只走 `storeAiBlock`，在实体上 set 再 save 不生效；不给 AI 工具、插件或 MCP 开改标记的口。
- `file-and-pdf-tools.md`：找文件、正文搜索、复制、写文件、PDF 合并/拆分/提页/页码/续读。红线：PDF 页级操作只产出新文件，原件一个字节不动、同名不覆盖；页码范围越界直接报错、不就近夹取；回执不承诺「已打开」「会自动刷新」。
- `mcp-and-subagents.md`：本机 MCP 服务器与能力目录、用户自配 MCP 连接、`dispatch_subtask`、记忆与证据组件。红线：手工精修的 MCP 工具必须登记 `DEFINITIONS` 且只读；配置变更必须带 `X-MCP-Scope`；不放开保留地址。

**专题能力**

- `document-output.md`：新建文件落点、`write_docx`、批量文书、`doc_start_stream`、等待组件、`EDITOR_BOOTING`、修订边界、法律意见书与收尾补检、AI 版本操作。红线：要用户下载组件的工具必须走 `sendComponentRequiredAction`；没写成绝不回成功；`file_change` 不按名字反查文件；失败提示不写「停止当前思路 / 换条路」；缺证时正文本身要限定；新建文件先查空间再写；撤销与清理只动本次写出的字节；新增「定名后写盘」的路径先 `claimPath`；AI 写整份新文件要接 `AigcFileLabels`（见 `ref/ai-doc-bridge/streaming-and-new-files.md`）。
- `legal-sources.md`：法规与案例检索、法宝失败处置、法源不可用收口、企业数据、CourtListener、期限计算。红线：日历只放确定日期（`dateBasis` + `dateSource`，COMPUTED 必须真算过）；覆盖不全写下限或「无法确定」、不写 0%；法源失败不许说成已核实；算式复核宁可漏报，不许把对的金额「更正」掉；法条 / 利率没有出处只提醒「未核实」，不改正文、文件里有的绝不标。
- `reference-sources.md`：`ref_*` 参考来源、跨窗格下发、随手工作区跨项目只读调取。红线：参考材料正文一个字不进日志；OCR 失败不当正文；跨窗格写入必须带 origin；窗格心跳里的 `conversationId` 必须过 `canUseConversation`；只改用户要求的那一份。
- `ppt.md`：AI PPT 生成流程、出图模型、失败与缺页提示。红线：只做结构回读不得声称已视觉验收。
- `standing-instructions.md`：交办（文件夹触发、定时、草稿、额度与上限）。红线：读不到的文件要报告、不跳过；读正文先过闸；过程话绝不当草稿；测试构造器并存时给生产构造器标 `@Autowired`；违约金 / 利息的金额提醒绝不写进草稿正文或修订建议的改动；交办运行不读记忆文档。
- `assistant-and-dates.md`：助理、手机个人助理、消息助手、`UserClock`、`DateFacts`。红线：云备份同意不等于 AI 处理同意；服务器不用 `ZoneId.systemDefault()` / `LocalDate.now()` 算用户的今天；日期事实由代码给，绝不改写模型回答、不推年份（唯一例外：写着年份的日期后面括号里的星期，`WeekdayFix`）；普通对话绝不 `arm` `FileReadLedger`；跨项目读的工具过 `ToolFileGuard`；docx 渲染前先调 `DocxImagePolicy.apply`；助理不能自己存或删记忆；交办按确认卡上写的模型运行，本站没有就按 `MODEL_GONE` 暂停、不换模型。
- `default-assistant-duplicates.md`：默认助理创建入口、数据库锁、只读重复计数和保留内容的处理。红线：锁后重读不复用 H2 旧结果；不通过删除助理消除重复。
- `remote-turn.md`：手机 / 网页远程发起的一轮只读。红线：标记跟轮次走，不放会话能力；`RemoteTurnPolicy.READ_ONLY_TOOLS` 默认拒绝，加工具前看实现，不只看 `@ToolMeta`；下发与执行两处都拦；名单内工具往下一层的来源（插件、配置的 MCP、本机程序）也不许进，跨线程要显式传标记；远程的回答不算同意付费或上传。
- `self-healing.md`：Harness² 自愈、证据挑战、自进化。红线：运行期噪音不写进用户记忆；`payloadJson` 不加 `@Lob`；隐藏的技能目录不被导入覆盖；学到的只留在当前案件，不自动写个人记忆、不自动升格技能，写不进本案就不学；没有 `projectId` 的旧规则不能改存本案。

**聊天界面**

- `chat-ui-input.md`：第一屏与「⋯」菜单、输入框键位、`@` 引用、拖拽入上下文、待处理区、回到上次对话、下一句建议。红线：`.mode-chip` 不许删；引用选择走 `@mousedown.prevent`；整表覆写 inbox 一律走 `syncInboxSnapshot`；气泡字段在 `createUserBubble` 预声明；恢复旧会话不覆盖正在进行的会话；建议的通用词表不许加人名、公司、地名；新增「收回 AI 改动」的入口必须发 `awd:ai-changes-withdrawn`；`RootBubble` 不许自己把 `consentRequired` 置假；重发截断后到 `sendMessage` 之间不能 `await`；原样重发要传 `askedAs`。
- `chat-ui-rendering.md`：`useAgentStream`、`markdownRenderer`、时间线、`v-memo`、过程卡、复制、重新生成、计划审批卡、token 用量。红线：markdown-it 是模块级单例、不进 `data()`；SSE 热路径不加 `console.log`；`bubble.content` 只 append；不加 bubbles 全树 deep watcher；`markdownRenderer.js` 不 import `@/i18n`；协议标签中和三处同步。

## 后端日志只记长度（2026-12-23）

回答、提问、工具参数与返回、搜索词、查询对象、文件名与路径、网址写日志一律用 `util/LogSafe.chars(…)`（有编号就只记编号），debug 与 trace 同样；处理这些内容的地方记异常用 `LogSafe.trace(e)` / `LogSafe.why(e)`（只留类型与位置，说明文字里常带文件名）。服务商报错用 `LogSafe.upstream(…)`：只写状态码、错误码、错误类型、额度来源、请求编号、供应商（错误码由已知词拼成、供应商在名单里才写，否则「格式不符」「未知供应商」），另有一行 `Model call refused`（后台调用是 `Background model call failed`）带模型、失败类别、耗时，前者还有 `refusal=`（provider_terms / no_endpoints / region，`scripts/eval/refusal.mjs` 靠它认「这个模型在本出口用不了」，改字段两边一起改）；报错正文从不写。网页请求失败（`GlobalExceptionHandler`）记方法、路径模板、类型与固定字段，不记原始路径与异常说明。工具参数里只该有几种取值的用 `LogSafe.choice`、编号用 `id`、日期用 `date`：核对过才写，新增取值要加进 `LogSafe.CHOICES`，忘了只是少写一个词。账号名、显示名、手机号、邮箱（遮住一部分也算）不写，只写用户编号。第三方库自己写的日志在 `application.yml` 的 `logging.level` 关：langchain4j / openai4j（重试时把报错正文整段写出来）、Hibernate `SqlExceptionHelper`（数据库原话带字段的值，错误码与 SQLState 由 `SqlErrorCodeLogFilter` 放行）。`Detected Native Tool Requests` 只剩工具名。评测对拍要的原文走 `util/EvalTranscript`：默认关，只认 java 命令行上的 `-Dawd.eval.transcript=true`（`scripts/eval/model-matrix.mjs` 自带），配置文件、环境变量、日志级别都打不开，`JAVA_TOOL_OPTIONS` / `JDK_JAVA_OPTIONS` / `_JAVA_OPTIONS` 任一非空时一律不开；打开时启动日志有一行 WARN，原文会进后端日志，反馈附带的日志末尾也会带上，**仅限评测环境**，正式包与部署脚本不许带。回归 `LogLengthsOnlyTest`、`ToolLogLengthsOnlyTest`、`ErrorBodyLogTest`、`SqlErrorLogTest`、`LogSafeTest`、`EvalTranscriptTest`。

## 一条消息的完整链路

ChatInterface.handleSubmit（~:927）→ useAgentStream.sendMessage（确保 SSE 已连 → POST /chat）→ Controller 异步 200 → handleUserMessage（@Async：存 USER 消息→标题→SkillRouter.activateForTurn（手动 skillIds ∪ 自动命中）→发 skill_update→assemble→取流式模型→mark(RUNNING)→runLoop）→ StreamHandler.onNext 逐 token 发 SSE → onComplete 回调检测工具请求（原生 function calling 或 XML 兜底）→ dispatchTool→ToolRegistry.execute→副作用（file_change/refresh_files）→ 结果追加 messages → **递归 runLoop(depth+1)** → 无工具时收尾：artifact 解析（implementation_plan 停机待审批/task_list 继续）→ **反问停机（`<question>` → AWAITING_INPUT）** → 存 ASSISTANT → MemoryPipeline 异步 → mark(FINISHED) → bubble_end → 关 SSE。

**反问停机（`<question>`）的实现契约**（`AgentOrchestrator.containsQuestion` / `stopForUserQuestion`）：
- 判据只认**起始标签** `<question` 后接空白/`/`/`>`（正则 `QUESTION_TAG_START`，忽略大小写）。刻意不要求闭合标签：模型漏掉 `</question>` 时问句已经流给用户看了，按「有问题」停机远好过静默收尾——后者会留下一个没有下文的问句而状态显示已完成。`<questionnaire>` 这类同前缀标签不会误命中（有测试钉住）。
- **三处短路**，一处漏掉就会出现「问完了又自己猜下去」：原生 function calling 分支（递归前）、XML `<tool_code>` 兜底分支（递归前）、收尾段 3.2。截断 `<tool_code>` 的纠正回路（2.5）也加了 `!containsQuestion` 排除——不然模型「既问问题又被截断」时会被催着重发工具调用。
- **优先级契约**：`implementation_plan` 审批 > 反问 > 正常收尾。同一轮既给计划又反问时收尾为 `awaiting_approval`（那条路本来就要用户点头，且要落 artifact 文件），由回放用例 `question-loses-to-implementation-plan-approval` 钉住。
- 收尾形态照抄待审批那 6 行：saveAssistantMessage → mark(AWAITING_INPUT) → `bubble_end {"status":"awaiting_input"}` → close → return，**不递归**。刻意不触发记忆管线与版本落档（本轮未结束，用户答完那轮一并跑）。
- 连续反问不会被守卫误伤：RunGuard（StuckDetector 窗口/步数预算/重试预算）每次 handleUserMessage 新建，用户的回答是**新一轮消息**即新的 run；StuckDetector 只记录工具调用签名，反问根本不进窗口。若哪天把 RunGuard 改成跨轮复用，必须让反问轮不计入打转窗口与步数预算。
- 回放用例 `backend/src/test/resources/ai-eval/cases/cases-question.json`（5 例：带选项/纯开放式/工具后反问/同轮工具+反问不递归/审批优先）+ 单测 `AgentOrchestratorQuestionStopTest`。
- 契约 D（发送内容 ≠ 显示内容，定义见上文「关键文件」一节）在对话主链路上的接线点只有一处：`AgentOrchestrator` 存 USER 消息那一行调 `saveMessage(..., request.getMessage(), request.getDisplayText(), request.getClientRequestId())`（七参重载，返回行 id 供挂附件）。改动这一行等于让 `displayText` 整条通道失效（不报错，只是气泡里又回到机器口吻长句）。
- 提问时机写在 `prompts/system_prompt.md` 的 Clarification 一节（该问/不该问各四条 + 一次只问一组 + `<option>` 语法）。**刻意不做分发层强制兜底**（决策 3）：先看真机调用率，只写 prompt 的约束对弱模型是概率性的。

**向用户提问 `ask_user` 工具（dev-board#868，对标 Claude Code 的 AskUserQuestion）**：与上面的 `<question>` 标签并存，是「拿不准先问」的**首选**入口（结构化选项、可多选、界面自带「其他」自由输入）。病灶：「你能帮我清理已经打开的这个文档么」——疑问句、「清理」没说标准——模型读完全文自己判定哪些是「混入的审查报告」开删。
- **一份口径**：`service/ai/AskUserQuestion`（参数校验 / SSE 载荷 `toEventJson` / 落库标记 `toMarkup` / 回答识别 `isAnswerMessage`）。工具本体 `tools/AskUserTools.ask_user(question, options?, multi_select?, header?)` **只做校验**（2-4 个选项或不给、标签去重、模型自写的「其他」静默丢掉，不合格回 `Error:` 让模型改参数重发），停机由编排器做。
- **编排器接线**（`AgentOrchestrator`，原生与 XML 兜底两条分支都接）：分发成功后 `askUserFrom(name, argsJson)` **按参数**重建问题（不读工具输出——回放评测里工具输出是桩），过程卡那一行的输出换成人话 `askUserProcessNote()`，**同批后续工具一律不执行**（紧跟着的写入正是还没被授权的动作），然后 `stopForAskUser`：text_delta 流出标记 → SSE `ask_user` 事件 → 落库（执行日志 + 标记）→ 复用 `stopForUserQuestion`（AWAITING_INPUT、`bubble_end status=awaiting_input`、不递归、不跑记忆管线）。**顺序固定：标记在前、事件在后、bubble_end 最后**（`AskUserOrchestratorFlowTest` 钉住），前端靠它让事件覆盖解析器从标记里拼出的那份。参数不合格（`askUserFrom` 返回 null）按普通工具回喂、不停机。
- **标记格式** `<question kind="ask_user" id="ask-…" header="…" multi="true">问题<option description="…">标签</option></question>`：属性值实体转义（前端 `decodeAttr` 还原），正文与标签只中和协议标签形状。它同时服务三件事：历史回灌（桌面解析器读 kind/id/header/multi/description）、**Office/WPS 任务窗格**（插件只认文本流里的 `<question>`/`<option>`、忽略属性，于是不改一行也能显示问题与单选按钮——但**没有**说明、多选与「其他」，点选项发的是选项原文而不是回答标记，这是已知降级）、模型下一轮读到的历史。`containsQuestion` 天然认得它。
- **SSE 事件 `ask_user`**：`{"v":1,"id","question","header","options":[{"label","description"}],"multiSelect"}`，`v` 只加不改。前端 `useAgentStream` 在气泡守卫之前处理（断线补发时气泡指针可能为 null），整块覆盖 `bubble.question` 但保留已作答状态。
- **回答回填**：前端 `utils/askUserAnswer.mjs` 的 `formatAskUserAnswer` 拼 `<ask_user_answer id="ask-…">\nQuestion: …\nSelected:\n- 标签\nOther: 补充\n</ask_user_answer>` 作为下一条**普通用户消息**的 `message`，`displayText` 只放所选项（契约 D）。**后端不新增 DTO 字段**，只在 `ContextAssemblerService.clarificationReminder` 里按 `isAnswerMessage`（只认开头）把末位提醒换成「这是对 ask_user 的回答，按回答继续，别再问同一件事」。改回答格式必须两边一起改（`ask-user-answer.test.mjs` 读 Java 源码对拍标签名）。
- **提示词三处**：enforcement 的 Stop Conditions 加「ALSO STOP once you call ask_user」、Output Structure 的 `<final>` 例外加 ask_user；AGENT 模式约束第 1 条加「要求本身含糊时也先问 + 指令明确就直接做」；基底 prompt 的 Clarification 一节改成 `ask_user` 首选（中英两版同步，含「清理」例子与「删第 12-21 段」反例）。**真正起作用的是末位**：`clarificationReminder` 只在 AGENT 模式挂到用户消息最末尾（排在活跃文档提醒之后），三条判据 + 反例 + 「用户回答前不要改文档、不要写任务清单」。2026-09-23 真实模型实测（deepseek-v4-flash、温度 0.7、合成 30 段认购协议）：末位只写一句泛泛的规则时「清理」5 次都先问了、但 3 次用的是旧 `<question>` 标签；点名「调 ask_user 工具、不要只写 <question> 标签」后 5 次里 4 次走工具、1 次先写任务清单然后直接开删；最终版（三条判据 + 句末「吗/么/？」+「回答前不要改文档、不要写任务清单」）8/8 走 ask_user，「把第 12 到 21 段删掉」8/8 直接执行、0 次反问。**改这句末位提醒之前先重跑 `AskUserLiveEvaluationTest`**——措辞的细微差别就是上面这几档的差别。
- **可见性**：`SkillRouter.ORCHESTRATION_TOOLS` 与 `ToolDisclosurePolicy.CORE` 都含 `ask_user`（skill 白名单与渐进披露都裁不掉）；三档客户端能力都可见；**子 Agent 里排除**（`SubAgentService.resolveScope` + `executeScoped` 双拦：子任务没有用户可问，也停不了父轮次）；ASK 模式不下发工具，自然不可用。不经编辑器桥，不进 DOC_ACTIONS / PLUGIN_SPEC / pluginDocActions / check-tool-parity 四处清单。
- **前端问题卡** `AgentMessage/QuestionCard.vue` 的 `kind="ask_user"` 分支：选项是真 `<button>`（单选点一下即作答；多选勾完再「发送回答」），「其他」点开才出现的单行输入（uni input 的 100ms 节流用 DOM 值兜底、IME 组合回车不提交、只发一次），作答后整卡只读并按回答高亮（live 由 `handleQuestionAnswer` 就地写 `question.answer`，历史由 `markAnsweredQuestions` 用 `parseAskUserAnswer` 读下一条用户消息）。旧 `<question>` 标签的卡片形态一行没动。样式只用 `--awd-*`，选项有 0.15s 底色过渡（截图/取色要等它走完）。
- 验证：`mvn test -Dtest='AskUserQuestionTest,AskUserOrchestratorFlowTest,ContextAssemblerAskUserTest,OrchestratorReplayEvalTest'`（回放用例 `cases-ask-user.json` 6 例）；真实模型 `RUN_LIVE_MODEL_CHECK=1 OPENROUTER_API_KEY=… mvn test -Dtest=AskUserLiveEvaluationTest`（`AI_EVAL_RUNS` / `AI_EVAL_SMOKE_MODEL` 可调，用生产 ContextAssembler + docx 会话工具集 + 生产 XmlToolCallParser，合成材料）；前端 `node --test tests/project-home/ask-user-answer.test.mjs`、真渲染 `node tests/chat-presentation-ui/ask-user.mjs`（单选 / 多选 + 其他 + 键盘 / 开放式 / 只读高亮 / 历史回灌 / 窄栏 / 浅深主题 / 英文）。

## 配置

`backend/src/main/resources/application.yml` :84 起 `ai:` 段（model.provider 默认 open-router、ai.failover.*、ai.context.*（含 compaction 子段）、ai.subagent.*、ai.skills.*）；生产覆盖 application-prod.yml、桌面 application-desktop.yml。

## 已知地雷

- **工具描述是模型唯一的判据——描述与实现不一致 = 能力被自己的文案藏起来**（dev-board#807，审计 A14/B-10/B-11 + 复核补漏）。
  `list_files` 的描述曾写着「returns paths only, **NO database fileId**」，而它的实现逐条附
  `(fileId=N)`、末尾还提示这些 id 能喂给 move/rename——模型只读描述，于是纯文本文件
  「看起来拿不到 fileId」，审计员据此都推出了错误结论。同一类问题还有：`read_document` 只有一句
  79 字的英文（「Read document content…Provide fileId」），既没说支持哪些格式、会 OCR、会截断，
  也没说 id 是文件夹时该转 `extract_file_text`——而它恰好是 `ai.skills.base-tools` 三个兜底工具之一，
  无 skill 时模型大概率挑它，于是「把一个卷宗文件夹当材料范围交进来」这条能力永远不会被发现。
  **改工具行为时必须同时改描述**，反过来也一样；护栏是 `ToolChoiceSurfaceTest`
  （逐条断言互指还在：read_document↔extract_file_text↔read_file、
  pdf_list_files / pptx_list_files → doc_list_project_files、list_files 里必须出现 fileId）。
- **同一个意图摆几个同义工具 = 模型选哪个是随机变量，而选错不会被任何返回值戳穿**
  （dev-board#807/#808）。今天收敛掉的三组，判据与代价各不相同：
  ① 记忆检索三合一（A13）——选错的代价是多花一次辅助模型调用（deep 那档要做查询扩展），
  现在是 `query_memory` 的一个 `depth` 参数，「要不要多花这一次」变成模型能明确判断的事；
  ② PPTX 编辑面二选一（B-09）——选错的代价是**一份被 reload 丢掉的未保存修改**，加上
  0 基/1 基混用导致的错页；③ 法规检索的假名字（A11）——选错的代价是**网页摘要被当成法条原文引用**。
  再加同义工具前先问：选错时用户看得见吗？看不见的，就只能留一个。
- **`doc_list_project_files` 现在是全类型清单**（dev-board#807，审计 B-11）：docx/doc/xlsx/xls/pptx/ppt
  之外，PDF、txt/md/csv、图片、其它文件也一并列出，每条带 `[可编辑文档]/[PDF]/[纯文本]/[图片]/[其他]`
  标注与该用哪组原语的说明，并过滤 `isDeleted`。改动前 **txt / md / 图片没有任何工具能给出它们的
  fileId**，而「看看我项目里有什么」要连调三四个专用清单才拼得齐。
  分桶判据**只看扩展名**，不看 `ProjectFile.fileType`——那一列是客户端自填、原样落库、无校验的，
  拿它分桶等于让「用户随手填的一个 doc」变成模型的行动依据。
  `pdf_list_files` / `pptx_list_files` / `pptx_search_files` 自 dev-board#1065（审计 T-27）起 `offerToModel = false`
  （只登记不下发，旧会话回放与 XML 兜底照常执行）：权威清单在每一类会话里都可见之后，它们只剩重复；
  描述仍自报「等价于 doc_list_project_files 过滤后的子集」。清单一次列全之后，模型更容易拿一个
  PDF/图片的 fileId 去调 `doc_open_file`，所以那里的拒绝文案也补了指路（PDF → pdf_inspect / pdf_*，
  其它 → extract_file_text），**别让它以为这份文件整个读不了**。

- **SSE 长连接端点不许持有 JPA EntityManager（v0.38.3 走查 D1）**：`spring.jpa.open-in-view` 从未配置、走默认 true，
  OSIV 会把 connect 里归属校验拿到的 JDBC 连接一直占到流结束（Spring 下 Hibernate 是 DELAYED_ACQUISITION_AND_HOLD），
  客户端断开走 onError 时 OSIV 甚至不关 EntityManager，连接永久泄漏；池子 10 条，切几次会话后端整体卡死。
  现由 `config/OpenEntityManagerInViewConfig` 替换 Boot 自动配置的拦截器并排除 `/api/agent/connect/**`（其余路径 OSIV 不变，
  **不要全局关 OSIV**）。新增任何 SseEmitter / 长轮询端点必须加进 `LONG_LIVED_STREAM_PATHS`。护栏 `SseConnectPoolReleaseTest`
  （真 Tomcat + Hikari 活跃数）。另：Spring 6.1 的 `ResponseBodyEmitter.complete()` 在 I/O 发送失败后是空操作，
  断线收尾靠容器 onError 分派，`SseEmitterService.emitTo` 里的 complete() 只兜非 I/O 失败。
- **uni-h5 的 `<textarea>`/`<input>` 缺省 maxlength=140，且 v-model 有 100ms 节流**：新增输入控件必须显式 `:maxlength`
  （记忆编辑器 -1 + 保存时按 128 KiB UTF-8 校验）；「打完字立刻点按钮」的提交路径要读 confirm 事件值或控件 DOM 值
  （`MemoryBrowser.liveFieldValue`，同 `utils/identityProfile.js` 的 submittedInputValue）。e2e 必须真按键输入，
  原生 value setter 会绕过这两类缺陷。
- **「立即发送」会恢复停住的队列**：停止时本地 SSE 已断开，`useAgentStream.updateInbox` 对 `submissionMode=steer`
  的补丁先 `connectSSE` 再发 PATCH（前端不带 Last-Event-ID，连晚了会丢 input_applied）。
- **队列自动接续不许先关流**：正常收尾由 `AgentOrchestrator.endRunAndDrain` 在 inbox 锁内判断——还有下一条待处理就
  **不关流**，接续那一轮沿用同一条连接（`beginRun` 记的是当前代次，它自己收尾时再关）；队列跑空才 `closeSse`。
  曾经是「bubble_end → closeSse → drain」，接续那一轮的事件全部发进没有 emitter 的会话，前端看不到、条目一直挂在待处理。
  护栏 `AgentOrchestratorInboxTest.finishingWithQueuedFollowUpKeepsTheStreamOpenForTheContinuedRun`。

- **改 AgentOrchestrator 构造器必须同步 EvalHarness**（已踩三次；现构造器末三参是
  TelemetryService/TelemetryTurnTracker/OfficePassStateStore）。
- **事项类型只从 skill 来，没有 AI 兜底分类**（dev-board#2787，0.99.0）：`MatterClassifierService` 与
  `telemetry.classifier-model` 已删。它曾在未命中 skill 的新会话把首句（≤500 字）发给模型猜类型，只为统计却记在
  用户账上。现在 `matter.classified`（source=skill）只由 `SkillRouter.recordActivation` 在带 category 的 skill 生效时记；
  未命中 skill 不打标签、不调模型。不要再加任何「为统计而调模型」的调用。护栏
  `AgentOrchestratorNoMatterClassifierTest`、`SkillMatterCategoryTelemetryTest`。
- **编排器里凡是「会话级」的写操作，一律走 `markRunState` / `sendRunEvent` / `closeSse(guard)`，不要直接调
  `agentRunStateService.mark` 或 `sseEmitterService.send(conversationId, …)`**（dev-board#533）。直接调等于
  绕过 `isCurrentRun` 判据，被新一轮取代的旧轮次会把新轮次的气泡与状态点一起终结掉——而这类 bug 只在
  并发轮次下才现形，单轮跑一百遍都是绿的。工具副作用类通知（`client_action` refresh_files / `file_change`）
  是例外：它们描述的是已经发生的文件变化，与哪一轮在前台无关。
- **新增终态分支必须调 `endRun(guard)`**：漏了会在 `activeRuns` 里留一条僵尸轮次，此后这个会话的
  「停止」会打到一个已经死掉的 run 上（用户看到点了没反应），断线重连还会拿到过期快照。
- **`SkillRouter` / `ContextAssemblerService` 拿的是 runId，不是 conversationId**：两处签名里它们都是
  `String`，传错了编译照过、单轮也照跑，只有并发轮次才会露出「A 轮的 prompt 配 B 轮的工具」。
- **工具返回空白会掀翻整轮**：`ToolExecutionResultMessage.from(req, text)` 的
  `ensureNotBlank(text, "text")` 对空串直接抛异常，用户看到的是
  「Callback Error: text cannot be null or blank」——一个返回空串的工具就能打掉整轮对话。
  两条入栈点（`AgentOrchestrator` 原生分支、`SubAgentService.executeScoped`）现在都把空白归一成
  `AgentOrchestrator.BLANK_TOOL_OUTPUT` 并**按 FAILURE 处理**（进连续失败纠正回路）。
  **新增任何往 messages 里塞工具结果的路径都要带这条归一**；XML 兜底分支因为有模板包裹不受影响。
  上游诱因是抽取层：`read_document`/`read_file` 对 **Office 格式**必须走
  `DocumentTextService`（Tika/PDFBox，与 `extract_file_text` 同一套）——docx 既不在
  `FileContentExtractorService.ALLOWED_TEXT_EXTENSIONS` 也不在 `ai.context.ocr-extensions`，
  只按那两个白名单分支就恒返回空串。抽不出正文时**返回一句可行动的说明，绝不返回空白**。
  `ContextAssemblerService` 注入文件正文的两处守卫（`<file>` 段与 `<active_document>` 段）
  也一律**判空白而不只判 null**，否则模型看到一段空 CDATA 会转头自己再调一次读取工具。
- **轮次异常终止必须落库**：`onComplete` 的 catch 走 `finishWithError(...)`（与
  `handleStreamErrorTerminal` 共用），把 `executionLog` + 已流出的部分内容 + 「[生成出错，已中断]」
  一并写进 ASSISTANT 消息。只发 SSE 不落库 = 那一轮在历史里一个字都没有（「历史对话吃消息」）。
  同理**执行日志的 `executionLog.append` 必须排在 `ToolExecutionResultMessage.from` 入栈之前**：
  入栈抛异常时排在后面的 append 不会执行，崩溃轮的过程卡整段丢失。
  内部一致性错误的 SSE 载荷带 `LlmErrorClassifier.INTERNAL_ERROR_MARKER`（`AI_INTERNAL_ERROR`），
  前端 `useAgentStream` 据此换成人话（`agentStream.internalErrorNotice`，两套 locale 成对）——
  这个标记**不由 `classify()` 产出**，是编排器直接拼的，别往 `Kind` 枚举里加。
- **已流出的正文一律经 `foldShownText` 并进执行日志（#3050 B5）**：十条纠正轮（声称做了、列事项、全文结论、文件覆盖、记住、法源、算式、写后核对、补汇报、改语言）与原生 / XML 工具轮（`toolRoundLead` 去掉模型自写的调用）都在分支开头调它：追加到执行日志、清流式缓冲、作废 `savedContent`。增量保存直接存 `executionLog`，于是实时流、增量保存、空末轮与取消落库同一顺序、各出现一次。新增纠正轮照此调用，别只 append 不清 `savedContent`（空末轮会退回旧保存，丢掉刚流出的正文）。回归 `AgentOrchestratorInboxTest` 的 `textShownBefore*` / `textBefore*ToolCall*`；意见书收尾补检的续轮与原生 LENGTH / XML 未闭合 tool_code 的纠正轮同样先 fold。工具轮里停机（ask_user、等组件）只存 `executionLog`（引导语已在日志里，再拼一次就重复）。**恢复内容与保存缓冲分开**：`RunGuard.recoveryContent` 是 state_recovery 的 `content`（Office/WPS 窗格只读它，旧窗格不用升级），整轮累积，只在 `startAssistantSegment` 清空，fold 不清；重启检查点另存 `recoveryContent`（旧检查点退回 `streamContent`）。各调用点清什么、存什么的表在 #3031 的 PR 描述里。回归另见 `AgentOrchestratorShownTextTest`、`AgentOrchestratorReviewCounterexampleTest`。
- **一个字都没出就失败也要落库（dev-board#2320）**：正文与执行日志都空时，`finishWithError` 落 `AiFailureNotices` 的本地化提示
  （`backend/src/main/resources/i18n/ai-failure-notices.json`，20 语种，与前端 `agentStream.*Notice` / `errors.*` 逐字相同，
  `frontend/tests/chat/saved-failure-notice.test.mjs` 守着；改前端那几条文案要同步这份 JSON）。**不带中断标记**：没有可接着写的正文，
  不该出「继续」。附件类失败由调用方自己落库，传 null。
  **选哪一句只判一次**：`AiFailureNotices.keyFor(kind, err)` 定键，经 `tag(key)`（` [AI_NOTICE:<key>]`）拼在 error 载荷尾部，
  前端 `userMessage.toUserMessage` 见到就照用（已出部分正文时仍按「中断」处理），落库取同一个键的文案——别在前端再加一套按原文猜的分支。
  **认提示靠标记，不靠措辞**：失败提示落库时，助手行的 `displayContent` 存 `AiFailureNotices.mark(提示)`（不可见前缀 U+2063 + content 末尾那段提示，账户类、兜底异常同样；
  没有前缀的助手 displayContent 是契约 D 的人话，如 PPT 结果——一行失败时它与 content 相同，绝不能当提示删掉），
  模型读到的是 `AiFailureNotices.forModel(content, displayContent)`（上下文组装的 `HistoryLine.modelText()`、续写建议、回退纠偏信号三处）；
  只有提示的一行对模型是空的，前面已完成的过程照留。本标记上线前的旧行按 `i18n/ai-old-failure-notices.json` 的旧账户提示原文认（只增不减）。
  后续任何一次正常保存（`upsertAssistantMessage` 不带提示）会清掉标记。
  **续写失败**存成「半段 + 提示 + `\n\n[生成出错，已中断]`」：仍可「继续」，模型读到半段 + 中断标记（`withoutNotice` 只去提示）；
  再次续写时 `prepareContinuation` 先去掉提示与标记再接着写。
  **没配模型不是「请重试」（dev-board#2611）**：`ChatModelFactory.requireByokKey` 抛 `ChatModelFactory.ModelNotConfiguredException`（仍是 `IllegalStateException`），
  `keyFor` 沿异常链先认它 → `modelNotConfigured`（「这台服务器还没有配置 AI 模型…设置 `OPENROUTER_API_KEY` 并重启后端」）；前端 `ACTION.modelNotConfigured = ''`，不给「重试」按钮。
  自建服务器首次启动（默认 profile、`ai.activeProvider` 未写、静态供应商 open-router、没有 Key）就走这条。回归 `ChatModelFactoryTest.blankByokKeyFailsFastOnStreamingPath`、`AgentOrchestratorTerminalErrorPersistenceTest.noModelConfiguredSaysSoInsteadOfRetry`。
- **XML 兜底路径的工具反馈不许谎报成功**：`<tool_code>` 分支回喂模型的
  「[System Tool Execution Log]」文案里，"The tool executed successfully." 曾是**无条件**拼进去的，
  与同一条消息里的 `Status: FAILURE` 直接打架，紧跟着还催「output `<final>` IMMEDIATELY」。
  XML 兜底是弱模型的主路径，而末位/最强指令会赢（PR#209 实证）——工具失败时模型被引导去宣布任务完成，
  用户看到的就是「AI 说做完了，其实什么都没发生」。现按 `xmlToolSuccess` 二选一：成功给原收敛指令，
  失败给纠错指令。**同一分支还补了原生分支早就有的空输出归一**（空白 → `BLANK_TOOL_OUTPUT` + FAILURE）：
  模板包裹让它不会像原生分支那样抛 `ensureNotBlank`，但「Output: 空 + 断言成功」照样把模型骗去收尾。
  回归用例 `AgentOrchestratorXmlToolFeedbackTest`。
- **读取类工具的 OCR 路由：一条路由、一份判据、一份缓存**（dev-board#396 + #800）。
  `read_file`（按路径）、`read_document`（按 fileId，LegalTools）、`extract_file_text`（按 fileId，FileTools）
  与**文件夹上下文**（`FileContextLoader.extractForFolder`）全部收敛到
  `service/file/ProjectFileTextExtractor`：扩展名表 `ai.context.ocr-extensions`
  （jpg/jpeg/png/gif/bmp/webp/pdf），**图片直接 OCR、PDF 先抽文字层抽不出（扫描件）才 OCR**——
  图片抽 Tika 是纯浪费，文本型 PDF 走 OCR 是白花钱。
  「文字层够不够用」的判据**全仓只有 `service/file/PdfTextLayer.isUsable`** 一份
  （实义字符 ≥16；只判 `hasText` 会把扫描件残留的几个页码当成整份判决书的全文）。
  - **#800 之前 pdf 在 ocr-extensions 里就等于「一律 OCR」**：`read_document` / `read_file` 把每一份
    PDF 都逐页 150DPI 渲染送云端识别、只看前 20 页，而 `extract_file_text` 走文字层不设页数上限，
    **同一份 PDF 走不同入口得到的正文与账单完全不同**，文件夹里的那份又是第三种。现已统一。
  - **页数上限 `ai.context.ocr-max-pdf-pages`（默认 20）只约束 OCR 路径**；文字层整篇抽取不设限，
    触发上限时正文末尾明写「这是扫描件、以上由文字识别得到、共 N 页仅识别前 M 页、不要当作全文」。
  - **扣费点全仓只有 `OcrService.recognizeGeneral`（按次，PDF 每页一次）**，所以
    `verify(ocr, never()).recognizeGeneral(...)` 就是「这份文件没花钱」的断言。文本型 PDF 零调用。
  - **扫描件识别同意闸（dev-board#1901）**：AI 读文件的所有云端 OCR 入口（`ProjectFileTextExtractor`
    → extract_file_text / read_document / casefile_crosscheck / 诉讼时间轴；`FileContentExtractorService.extractTextWithOcr`
    → read_file；`EvidenceTextExtractor` → 勾稽核查 / 尽调；插件 `host.text().ocr`）在真正上传前问
    `service/ocr/OcrCloudConsent`。「允许云端识别并计费」（当前说明版本）直接识别；**「每次询问」在对话里真的问**：
    一轮 AI 里按 fileId 读到的图片/扫描件记进待确认，工具返回后编排器 `requestOcrConsentIfPending` 把整批变成一张
    `ocr_consent_required` 卡（`OcrConsentCard.vue`：允许本次 / 始终允许云端识别 / 跳过），本轮按「等组件」收尾；
    选择经 `POST /api/ocr/consent/choice`（`OcrConsentController`，「始终」同时存偏好并校验说明版本），
    前端复用 `useOcrRouting` 的续跑在本轮结束后重发原消息，工具据授权重读（30 分钟、限本会话这批文件）或带「已跳过」说明继续。
    只有工作台对话（LOWA / WEB）弹卡；Office/WPS 任务窗格与纯对话客户端、「准备本地引擎」、无用户上下文一律不停轮，回说明。
    资源管理器右键「识别文字」的结果按源文件 ID 写进 `project_file_text_cache`，AI 再读、勾稽核查都直接命中缓存。
    勾稽核查与尽调读不到被挡的图片时说明原因与放行办法（`EvidenceTextExtractor.ocrConsentNote`）。
    新增 AI 读图/读扫描件入口必须过这道闸，回归 `AiPathOcrConsentTest`、`tests/chat-presentation-ui/ocr-consent.mjs`。
  - **抽取结果落库缓存**：表 `project_file_text_cache`（实体 `ProjectFileTextCache`，ddl-auto 建表），
    键 fileId，**失效判据是物理文件的 mtime+size**（不是 project_file.updatedAt——编辑器保存、
    版本回退、插件写回都可能只动磁盘不动那一行），配置 `ai.context.text-cache.*`
    （enabled / max-text-chars 100 万 / max-entries 2000）。写入与查询失败一律只 log、按未命中处理。
    与 `DocumentTextService` 那份 32 条内存 LRU **并存不替代**：内存那层吃「同一轮里的重复抽取」，
    落库这层吃「跨轮次、跨重启」——扫描件的 OCR 结果没有内存缓存兜底，只有它救得了重复扣费。
    读回来时还会校验 `text_chars` 与实际长度是否一致（MySQL 档的 TEXT 只有 64KB），对不上当未命中重抽。
  - **参考材料入口（`extract` / `extractBytes`）仍然不走 OCR**（`NEEDS_OCR`，PRIVACY.md 承诺参考材料
    不产生 Credits 扣费）；但**命中缓存照样返回正文**——那正是 NEEDS_OCR 那句话许诺的结果，且不花钱。
  - **文件夹上下文刻意不做 OCR**（批量路径，拖一个照片文件夹进来不该默默花一笔钱），
    但从此在 unreadable 名单里**逐条写明原因**（「请先做一次文字识别」等），不再只给一个光秃秃的文件名。
  - 实测（dev-board#800，本机隔离后端 + nda.pdf 附件连问两轮）：第一轮 `[Timing] prep total=274ms`
    （assemble 254ms，其中 files=223ms）；第二轮 `prep total=25ms`（assemble 16ms，files=3ms），
    `project_file_text_cache` 落一行 `source=text`，OCR 网关零调用。
  - **音频走第三条分支，且它排在缓存之前**（dev-board#814）。mp3/m4a/wav/aac/flac/ogg/opus/amr/wma/webm
    既不在 `ocr-extensions` 也不在纯文本白名单，改动前落进 Tika 抽出空串或 ID3 标签里的艺术家/专辑，
    `read_document` 于是回一句「the file may be empty, or an image whose OCR recognised nothing …
    try extract_file_text」——对音频这三条建议**没有一条成立**，模型据此告诉用户「我看不到这个文件」，
    而这个产品自己就带着会议录音、听悟转写与文件树右键「转写音频」。现在：
    - **扩展名表全仓只有 `MeetingRecordingService.AUDIO_EXTENSIONS` 一份**（`isAudioFileName` 是它的
      唯一判据），抽取器直接引用它；前端那份在 `frontend/src/utils/audioAttachment.js`，由
      `tests/project-home/audio-attachment.test.mjs` 读 Java 源码逐项对拍——两边判错都不报错，
      前端漏判 = 右键没有「转写音频」也不提示，前端多判 = 点了转写后端回「该文件不是音频文件」。
    - **音频的「正文」就是它的转写稿**。关联用既有的 `meeting_recording.audio_file_id`（面板录音建档与
      右键「转写音频」两条路径都写这一列），**没有在 project_file 上新开字段**；查询是
      `MeetingRecordingRepository.findByProjectIdAndAudioFileIdOrderByCreatedAtDesc`
      → `MeetingRecordingService.findByAudioFile(projectId, fileId)`，带 projectId 是防越界。
      注入时顶一句横幅（口径同 OCR 降级的「明示」）：这是机器语音识别、可能有误差、你听不到音频本身——
      不写的话模型会把识别误差当成庭审原话来引用。
    - 没有转写稿时抛 `ProjectFileTextExtractor.AudioNotTranscribedException`（`extends IOException`，
      与 `OcrFailedException` 同一套路数），message 按会议状态分档（尚未转写 / 转写进行中 /
      上次失败可重试 / 未识别到人声 / 录音未结束 / 已转写但转写稿是空的）并指向真实入口。
      `read_document` 与 `extract_file_text` 把它转成 **`Warning: ` 前缀**而不是 `Error: `——
      文件本身好好的，只是这一步还没做；两种前缀都会被 `isToolFailureText` 认出来、
      **不进 `<file>` 的 CDATA**（K8 守卫路径，ContextAssembler 一行没改）。
    - **必须排在 `textCache.find` 之前**：转写稿是会后才出现的，而音频字节一个都没变、
      mtime+size 指纹也就一个字节都没变。把「请先转写」写进 `project_file_text_cache`，
      用户转写完成之后这份文件在本机**永远**读不到转写稿——而且不报错。
      护栏 `ProjectFileTextExtractorTest.audioNeverTouchesTheTextCacheInEitherDirection`。
    - 参考入口（`extract` / `extractBytes`）走同一条分支：裸字节查不到转写稿，但同样不交给 Tika。
    - **`read_file`（按路径）另有一份说法 `audioNoticeByPath`**，别套用上面那句。它拿不到 fileId
      也就查不到会议记录，说「尚未转写」会在音频其实早就转写完时直接说反；它只陈述事实
      （这是音频、正文是转写稿）再指向 `extract_file_text` + fileId。**这条不是可选的**：
      Tika 对 mp3 抽回来的是 ID3 标签里的标题/艺术家/专辑，**非空**，会被当成「文件正文」
      原样喂给模型——比那句误导性 Warning 更坏。
    - 前端在**发送之前**就说：`ChatInterface` 的 `.audio-transcribe-bar`（输入框正上方，
      判据 `audioNeedingTranscription`，已转写的不提示），「转写」按钮 `emit('transcribe-audio')`
      → 工作台 `onTranscribeAudio`，**与文件树右键是同一条动作**（register-file + 打开录音面板）。
      已转写集合来自既有的 `GET /api/meetings/projects/{id}`，只在真挂了音频附件时拉一次，
      **不新增任何出站请求**；拉不到就按「都没转写」提示（多说一次好过让用户以为 AI 听过录音）。
  `extract_file_text` 此前<b>没有</b>这条分支（只有 Tika），项目里的 jpg 恒抽不出正文，
  返回的提示又只说「try read_file with OCR for **image PDFs**」——模型据此认定图片读不了，
  转头调 `run_python` 想自己跑 OCR，撞上 "Cannot run program docker" 后**自己下结论**
  「OCR 环境（docker）不可用」并这样告诉用户。三处修复缺一不可：路由（工具真能读）、
  @Tool 描述与 system prompt（模型知道它能读，不去另找路子）、run_python 的可用性闸
  （没有 Docker 就别摆出这条死路）。
  **OCR 失败一律 `Error:` 开头并把底层原因原样带出**：`extractTextWithOcr` 的失败是
  `[System: ...]` 形态（非空、无 Error 前缀），直接透传会被 `ToolResult.success()` 判成成功、
  当作正文喂给模型。Credits 不足、OCR 未开通、上游报错长得都不一样，模型要转述真实原因而不是自己编。
  护栏 `ExtractFileTextOcrTest`。
- **读取类工具的正文必须有上限，单一来源是 `ToolFileGuard.capToolText`（80k）**：
  `extract_file_text` 一直有这个上限，`read_file` / `read_document` 没有——一次读一份几 MB 的合同
  就产生几十万字符的单条 `ToolExecutionResultMessage`，下一轮必然被服务商以上下文超限 400 挡回。
  **而且救不回来**：这条超长结果落在 `RunLoopCompactor` 的 keepRecent **尾区**（尾部平时刻意不剪），
  中段又往往不够 `minMiddleMessages` 条数，于是 `forceCompact` 恒返回原实例、编排器判「压不动」终态，
  同一份文档每次重试都必然再撞同一个 400。两道防线都要在：工具侧截断 +
  `forceCompact` 兜底剪尾（**只在 force 下**；非 force 的尾部豁免是刻意设计，别一起改掉）。
  回归用例 `OversizedToolResultRecoveryTest`。
- **截断说明里点名的工具必须真的注册着**（审计 A5/B-01）：这条说明每次超长读取都会回给模型，
  它曾点名一个注册表里从来没有过的分段读取工具（`doc_read_paragraphs`，全仓 5 处引用、0 处定义），
  模型照做只会拿到「Tool not found」，白烧一整个 LLM 往返，弱模型还会据此判定「这份文档读不完」而放弃。
  现在写的是 `doc_get_document_text(startParagraph=…, maxParagraphs=…)`（返回值的 `nextStartParagraph`
  就是下一段起点），并保留「否则先检索定位再读该段」那半句——`capToolText` 服务的是
  `extract_file_text / read_file / read_document` 这类读**项目文件**的工具，而 doc_* 读的是编辑器里那一份，
  PDF/xlsx 这类还没有分页读取原语的类型只能走后半句。`OversizedToolResultRecoveryTest` 现在反射
  DocumentEditTools 的真实 @Tool 名单，核对文案点名的工具确实存在。
  **dev-board#1065（审计 T-04）起主路是 `extract_file_text(fileId, offset)`**：id 式读取原来只有 fileId 一个参数，
  超过 8 万字符的未打开文件后半段谁也读不到。现在 `extract_file_text` 多两个可选参数 `offset` / `maxChars`
  （形状照抄 `office_get_text`：0 起、缺省与上限都是 `MAX_TOOL_TEXT_CHARS`），回执给 `nextStart=N` 与「还有 N 字符未读」，
  截断文案把 `extract_file_text(fileId=…, offset=…)` 写全供模型照抄；分页与截断同一口径 `ToolFileGuard.pageToolText`
  （从头读且读得完时原样返回同一实例、切点不切代理对、offset 越过文末回 `Error:`）。
  两个参数都是**可选**的，所以不进 `LEGACY_DEFAULTS` 也无妨；护栏 `ExtractFileTextPagingTest`（三页拼回全文逐字相同）。
- **文件夹上下文要走 `ProjectFileTextExtractor.extract`，不是 `FileContentExtractorService.extractText`**：
  后者的白名单（java/js/md/txt/csv…）不含 docx/xlsx/pptx/doc/pdf，恒返回空串，
  `buildFolderContext` 随后 `if (!text.isEmpty())` 把这些文件**静默跳过**——
  上下文里「### Folder Document Contents」标题下一个字都没有。17ca80d7 修的是**单文件**路径
  （`read_document` 改走 Tika）与 `<file>` 段守卫，**文件夹路径当时漏了**；
  dev-board#800 起两条路径收敛到同一个抽取器（同一份文字层判据、同一份落库缓存），
  所以「直接拖一份 PDF」与「把它放在文件夹里拖」现在逐字得到同一份正文。
  抽不出正文的文件在 `[System Note: ...]` 里**带原因**点名留痕，不再凭空消失、也不再只给文件名。
  回归用例 `FolderContextOfficeFormatTest` + `PdfExtractionParityTest`。
  （同文件的 `extractFileText` / `collectFolderContent` 有同样的白名单缺陷，但**零生产调用方**，
  本次刻意没动——要用它们之前先照 `buildFolderContext` 改。）
- **工具失败判据只认前缀，中英文各一个**：`ToolRegistry.ToolResult.success()` 认
  `Error` 前缀、`错误` 前缀与 `{"error"` JSON 形态。中文前缀是补的——MemoryTools / TagTools /
  TaskTools / EvidenceTools / PptxTools 共 37 处失败返回写的是「错误：…」，它们**自认为在报错**，
  判据却只认英文，于是全被判成 SUCCESS：过程卡给失败调用打绿勾、`appendFailureNudge` 把
  `consecutiveFailures` 清零（连续失败纠正回路对这些工具永不触发，模型能对着同一个错误
  重试到步数上限）、埋点也记 `success=true`。
  **新增失败返回必须以 `Error` 或「错误」开头**，别写成「XX 失败：…」——判据看不见。
  反过来也别改成按包含匹配：合同正文里出现「失败」「违约」是家常便饭，误判成失败比漏判更糟
  （回归用例 `ToolFailureClassificationTest` 把这条也钉住了）。
  **`GatewayException` 在法宝工具里分三档（dev-board#3047）**：上游/平台故障（5xx、超时、不可达、未开放）与无错误标记的法宝 900001 积分耗尽返回 `Error: [pkulaw_unavailable]`；账户受阻（未登录、登录失效、余额不足）经 `ToolRegistry.accountActionResult` 发 `account_action_required` 并回 `LegalTools.accountBlocked`（带 `[pkulaw_unavailable]` 触发未核实与本轮下线，刻意不带 `Error` 前缀以免计入连续失败纠正）；仅 `BUDGET_EXCEEDED` / `BAD_REQUEST` 保留中英软跳过文案（不带 `Error` 前缀，不算出处）。
  **#3050 补齐（PR #2924）**：自配/直连法宝的 `PluginMcpException` 与 `Error calling MCP server|tool` 同样换成不可用标记；900001 只在作错误码时认（不吞 1900001、900001元、第900001条）。`LawSourceDownPolicy` 按 `noteRoundOffered`（编排器每轮记下发集合）认出本轮从未下发法宝工具（问答模式、交办运行、未登录），与「查过但一条没查到」一并按严格态标未核实；问答模式只是引用条文、没写「已核实」时不再补一轮，由 `finalNotice` 直接附说明；「未查到」按分句豁免，同句另引的条文照标；查到一部分、另一部分失败又不点条号写「经核实」时另有更正提醒。回归 `Law*3050Test`（五个类，从 0.99.1 搬来）。
  **现在有源码扫描守着**（dev-board#1065 T-11）：`ToolFailureClassificationTest.everyFailureLiteralReturnedByAToolCarriesTheMarker`
  扫 `tools/*.java` 的每个 return，按顶层三元拆分支，分支以字面量 / `String.format(` / `LangText.of(` / 「变量 + 字符串」开头、
  且任一字面量含「失败」「出错」时，第一个字面量必须以 `Error` 或 `错误` 开头（`errorOf(...)` 这类帮手函数交给它自己的 return 去查）。
  那一批补了 35 处（MemoryTools 10 / PptxTools 13 / LitigationVisualTools 7 / LitigationTimelineTools 7，含
  `MemoryTools.documentError` 帮手）。刻意不带前缀的软失败只有两条、列在 `SOFT_FAILURE_ALLOW_LIST`：
  LegalTools「法规检索本次不可用」（跳过法规检索、继续干活才是正确的下一步）与 MeetingTools「该会议不属于当前项目」，
  两处源码都有注释说明是维护者裁决；名单里的条目若在源码里找不到了，`softFailureAllowListStillPointsAtRealCode` 会红。
- **下发工具的描述与参数说明不许点名 `offerToModel = false` 的工具**（dev-board#1065 T-09）：模型只读描述，点名一个不下发的工具，
  它就会经 XML 兜底把那个工具调出来——`pptx_inspect_format` 曾写着「再用 pptx_apply_format 执行修改」，恰好撞上下线它要防的
  reload 丢未保存修改与 0 基错页。`ToolChoiceSurfaceTest.offeredDescriptionsNeverPointAtRetiredTools` 从注解里现取不下发名单
  （只认 `@ToolMeta.offerToModel`，不认 `isAvailable()` 这类随机器而变的进程级闸），对全部下发规格的描述 + 参数说明做整词匹配，
  **没有例外名单**。工具**返回文本**不在它的扫描面里：`pptx_generate` / `pptx_get_project_pages` 的回执同批手工改掉了；
  `pptx_list_files` / `pptx_search_files` 回执里的「使用 pptx_open_file 打开」还留着（清单工具归另一批改）。
- **langchain4j 0.36 对不带 `@P` 的参数一律标 required 且没有说明**（`ToolParameterRequiredDefaultTest` 钉住；`@P` 缺省也是
  required，只有 `required = false` 才退出）。dev-board#1065 T-21 给 law_search / law_search_keyword / law_recognition /
  get_law_article / search_web / browse_url / qichacha_query / qichacha_ipr / tushare_query / run_python / dispatch_subtask
  补了中文 `@P`，实现里本就可选的标 `required = false`（law_search_keyword 的 title/fulltext、tushare_query 的 paramsJson/fields、
  dispatch_subtask 的 expected_output/tool_scope）。**参数名一个没改**：XML 兜底按位置绑定、`ARG_ALIASES` 按名字绑定。
- **聊天输入框的 Enter 必须先判输入法组合**：中文/日文/韩文输入时，按 Enter「上屏候选词」
  同样会派发 keydown（`isComposing=true`，部分浏览器只给 `keyCode=229`）。
  `ChatInterface.handleEnterKey` 不挡住的话，这一下会把**还没上屏的拼音**直接当消息发出去。
  编辑器侧（`zetaOfficeImeOverlay` / `zetaoffice/editor-main.js`）早就为同一类问题做了
  composing 闩，聊天输入框一直漏着。守卫必须排在 `handleSubmit` 之前。
  回归用例 `frontend/tests/project-home/frontend-audit-batch.test.mjs`。
- **聊天气泡 ID 必须走 `nextBubbleId()`，不许用裸 `Date.now()`**：用户气泡与助手气泡是在
  **同一个同步块**里先后创建的（`useAgentStream` 里 `push(createUserBubble(...))` 紧接着
  `createAssistantBubble()`），同一毫秒 = 同一个 ID。而 `ChatInterface` 的列表是
  `:key="msg.id || index"`——key 撞了之后 Vue 的 diff 会**复用错节点**：一条消息的正文
  渲染进另一条气泡、用户/助手样式串位、旧内容残留，也就是「历史对话记录杂乱无序」的一种成因。
  新增任何气泡创建点都要用 `composables/bubbleId.js` 的 `nextBubbleId()`（单调序号 + 时间戳）。
  回归用例 `frontend/tests/project-home/bubble-id.test.mjs`。
- **埋点体系**（`com.checkba.service.telemetry`，设计 docs/ANALYTICS_TELEMETRY_DESIGN.md）：
  唯一采集入口 TelemetryService.record/recordConv，字段过 TelemetryAttrWhitelist 白名单
  （新事件/字段要同步白名单 + TelemetryServiceTest + 官网仓 lib/telemetry-store.ts 的 EVENT_WHITELIST）。
  ai.turn 由 AgentRunStateService.mark 单点合成（新增终止分支走 mark 即自动覆盖）；
  ai.tool 在 dispatchTool；真实模型分布在 ChatModelFactory 的 getOrCreate* 处（请求 modelId 会被白名单改写，别埋 controller）。
  隐私红线：消息文本/文件名/原始 conversationId 永不入账本，convKey 用 InstallIdentityService 派生。
  **ai.turn 的 `rounds` 与 `promptTokensFirstRound`（dev-board#729 ⑥）**：前者由
  `TelemetryTurnTracker.noteRound`（runLoop 每次 generate 前）累计，后者由 `notePromptTokens`
  只记第一次（后续轮次叠着工具结果，混在一起就看不出固定前缀体量了）；两者都只由
  **当前轮次**记账（`isCurrentRun` 闸），拿不到 usage 时 `promptTokensFirstRound` **整个字段不写**
  （写 0 会让「拿不到」与「真的很小」在账本里长得一模一样）。有了这两个数才分得清
  「一轮很慢」与「跑了八轮」——此前账本里只有总时长。官网仓 lib/telemetry-store.ts 的
  EVENT_WHITELIST 只按事件名过滤（ai.turn 已在内），attrs 原样落库，字段级不需跨仓同步（2026-09-20 核对）。
  配套还有两条 INFO 日志：`[Round] conv=… depth=… round=… tools=… messages=…`（每轮工具数与栈深）
  与 `Stream TTFT conv=… model=… kind=token|reasoning ms=…`（首字节耗时，零点是看门狗上弦那一刻，
  即工具准备与本地压缩都做完、马上要发请求；kind 区分正文与思考增量，混看会把「思考了 4 秒」
  误读成「正文 4 秒就出来了」）。
- 新增工具不要改编排器（Phase 1 五条不变式）：实现 AgentToolComponent + @Tool + @ToolMeta 即自动注册；显示名要同步 toolDisplayNames.js。
- SubAgentTools 注入必须 @Lazy（启动死环）。
- 30 秒覆盖启发式曾致历史丢回复，现为轮次级 upsert（PR#153）——改历史持久化先读该记录。
- **只写进 system prompt 的行为约束会被弱模型稳定无视**：活跃文档声明（连正文一起注入）曾放在
  system prompt，真机日志实证注入后 6 秒模型照样调 doc_list_project_files 重新发现文档（PR#187 加强
  措辞无效）。现改为在**用户消息尾部**追加 `[系统提醒]`（ContextAssemblerService.activeDocumentReminder，
  PR#209）——末位是注意力最高的位置。**新增"必须/禁止"类约束一律挂末位，不要只写 system prompt。**
  末位提醒仍是概率性的，确定性兜底在分发层：`dispatchTool` 短路"打开活跃文档本身"的 doc_open_file、
  给 doc_list_project_files 结果钉活跃文档提示（`activeDocOpenShortCircuit` / `appendActiveDocNotice`，
  PR#210）。**跨文档场景不拦截**——改这两个 helper 前先确认别把"对比另一份合同"之类的正常流程堵死。
- **外部服务凭证有两个来源，工具侧只读一个就会静默失效**：企查查 / Tushare 的 Key 在设置页写进
  `system_setting`（`external.qichacha.key` / `external.qichacha.secret` / `external.tushare.token`），
  yml 只是兜底。`PythonTools` 注入 Python 子进程的那三个环境变量曾只读 `@Value`，于是用户填了 Key
  脚本照样拿空值——还不报「未配置」，只是查不到数据，AI 据此回答「没有查到该公司的信息」。
  取值统一走 `PythonTools.resolveExternalCredentials()`（库优先、yml 兜底、每次调用现取，
  `PythonToolsCredentialSourceTest` 钉住）。platform 档下这三个变量刻意不注入是另一条口径
  （设计文档 §5.5，随 P4 落地），别与本条混为一谈。
- 排障需要后端日志时注意：桌面端复用已在跑的后端进程时不会重建日志管道，`~/.aiworkdeck/logs/backend.log`
  会停止更新（表现为日志停在几天前）。要拿新日志先彻底退出 app 让后端随之重启。
- 防走神注入/todo_write 进度卡/文档检查点机制见 PR#161/162。
- RunGuard 阈值改动影响回放评测断言。
- 本地 Ollama 的地址与模型名有 DB 覆盖键（`ai.ollama.baseUrl` / `ai.ollama.modelName`，admin 页「本地 Ollama」分区写入）。
  **探测端点与真实路由必须读同一对键**：字面量定义在 `ChatModelFactory.SETTING_OLLAMA_BASE_URL / SETTING_OLLAMA_MODEL`，
  `OllamaProbeService` 引用它们。各写一份字面量的后果是「探测说就绪、对话却发给 yml 里那个模型」——
  这类「显示与实际不一致」正是三档改造要消灭的主线问题。改完写入侧记得 `clearCache()`
  （缓存键含模型名，但不含 baseUrl，只改地址时靠 clearCache 生效）。
- **`project_ai_message` 的索引是 2026-08 随项目概览页 A 期才补上的**：`idx_ai_message_project_created (project_id, created_at)` 与 `idx_ai_message_conversation_created (conversation_id, created_at)`，定义在实体的 `@Table(indexes = {...})` 上，由 `ProjectAiMessageIndexTest` 读 INFORMATION_SCHEMA 钉住。在此之前这张表零 `@Index`、线上只有主键索引，项目级会话汇总是全表扫描套全表扫描。四个 profile 全是 `ddl-auto: update`、无 flyway/liquibase、无 schema.sql，**索引被谁顺手删掉不会报错、只会悄悄变慢**——所以才用测试守着。（配套的「删项目清 AI 数据」级联清理仍属后续批次。）
- **会话列表有两条通道，改一条前先确认改的是哪条**：user-scoped 的 `/api/ai/conversations`（裸数组、内存态 runStatus、AI 面板历史下拉在用）与 project-scoped 的 `/api/projects/{id}/conversations`（信封、表态 runStatus、复合游标、项目概览页在用）。两者的 SQL、鉴权口径、返回形状全都不同，**共用的只有 `ProjectAiMessageService` 那三个 private 清洗方法**。改清洗逻辑会同时影响两条，改 SQL/鉴权只影响一条。`pinned`（dev-board#796）只加在 user-scoped 那条上（`findConversationSummaries` 的第 7 列 + `listConversations` 的稳定排序），project-scoped 那条一行没动。
- **项目级会话列表第一页与游标页是两条查询（dev-board#2848）**：`ProjectAiMessageRepository.findProjectConversationSummaries`（第一页）/ `...Before`（游标页，`before` 非空）。不要合回「`:before IS NULL OR …`」——时间型空参在 PostgreSQL 上报 42P18，整页 500，H2 测不出来；`ProjectConversationSummaryQueryPostgresTest` 守着。
- **会话置顶挂在首条消息上**（`ProjectAiMessage.conversationPinned`，`conversation_pinned` 列，ddl-auto 自动建列），与 `conversationTitle` 同一存储位、同一取值口径（「首条非空值」）。写入 `updateConversationPinned` / 单查 `isConversationPinned`，端点 `POST /api/ai/conversation/{id}/pin`（缺字段按取消置顶——这条只改排序，没有破坏性，为缺字段回 400 是无谓的摩擦）。**读取要过 `truthy()`**：JPQL 标量子查询的返回类型按方言而异（H2 回 Boolean，部分 MySQL 驱动把 BIT(1) 回成 Number），按 Boolean 强转会在某一端静默失败，表现是「置顶点了没反应」而没有任何地方报错。

- **插件对话镜像与只读会话（dev-board#298，2026-08-30）**：`project_ai_message` 新增可空列
  `sourceChannel`（office-word / wps-excel 等六值）与 `sourceMessageId`（云端消息 id，导入幂等键）。
  云后端上，绑定项目（addin_project_link 有映射）的每条消息落库后经
  `AddinConvSyncService.record` 进 outbox（挂在 `ProjectAiMessageService` 三个落库口的
  `mirror()`，**可选 field 注入**，桌面端 link 表恒空零成本）；桌面端 `MobileRelayClientService.
  pollConversationSync` 拉取并经 `importExternalMessage` 导入（幂等 upsert、content 空白/坏 role
  拒收、**createdAt 严格递增钳制**——历史回放只按 created_at 排序无 tiebreaker）。
  两条会话列表通道的 summary 都多了 `sourceChannel` 尾列（JPQL 各加一个标量子查询）。
  **镜像会话在桌面端只读**：`/api/agent/chat` 对 `isMirroredConversation` 的会话回 409
  （插件那头还在续写，双头写会交错）；续聊走 `POST /api/ai/conversation/{id}/fork`
  （`forkConversation`：整条复制成新会话，标题加「（分支）」、来源字段清空、
  userId 改发起者、原始时间保留；新 id 是 `conv-<毫秒>-<8位随机>`，随机尾巴是
  dev-board#779 K1 加的——纯 conv-<毫秒> 在同一毫秒里 fork 两次会落进同一条会话、
  后一份把前一份吞掉，而回退存档正是为了不丢数据）。前端只读态在 ChatInterface 的 `externalReadOnly` prop
  （值=来源文案，`utils/conversationSource.js` 是 sourceChannel→文案的唯一映射）。
  `officeFamily`（office/wps）随 chat 请求上送，ClientCapabilityService 内存登记，
  只用于镜像来源标注、不参与工具过滤。护栏：`ProjectAiMessageImportForkTest` /
  `AddinConvSyncServiceTest` / `MobileRelayClientHttpTest` 的对话镜像组。

## 验证

- `cd backend && mvn test`（JDK 21！默认 25 SIGBUS）——含回放评测 OrchestratorReplayEvalTest（用例 `backend/src/test/resources/ai-eval/cases/cases-*.json`，**16 组**）+ DesktopContextSmokeTest。新增 cases-file-tree（整理文件夹/重命名的 create_folder→move_project_file→rename_project_file 链）、cases-harness-recovery（截断 tool_code 纠正回路 F-10、编辑器桥 `{"error"}` 判 FAILURE F-09）与 **cases-question**（反问停机：awaiting_input / 执行日志随停机落库 / 同轮工具+反问不递归 / 计划审批优先于反问）。**cases-tool-choice**（9 条，dev-board#807）是「工具选择」这一面的基线组：法规名写错要收到指向 law_search 的可行动错误而不是被静默改道、记忆检索一个意图只 offer 一个工具、depth 是参数不是第三个工具、改幻灯片只走 slide_*、读 docx 走 list→extract、清单一次答完、闲聊不触发检索。**改工具面之前先跑它拿基线**（改动前 5/9 通过，改动后 9/9；那 4 条红的正是本卡要修的病灶）；它的上游——「一个意图摆着几个同义工具」——由 `ToolChoiceSurfaceTest` 量化钉住。`expect.promptContains` 断言编排器回喂的系统提醒确实进了下一轮上下文；`expect.checkpointForFileId` 断言本轮为活跃文档建过检查点——判据是 `@ToolMeta(fileEffect="MODIFIED")`，所以漏标注解的写入原语会在这里现形（`cases-revision.json` 的 `insert-at-cursor-creates-checkpoint-xml` 就是一轮只用 doc_insert_at_cursor 的最小复现，审计 B-02）。
  - **地雷：`eval/RealToolBeans.instantiateAll()` 的清单必须与生产 `AgentToolComponent` 集合同步。** TodoTools 曾长期漏列，于是 `todo_write` 在整个回放评测里根本没注册——`offeredToolsInclude` 永远失败、`offeredToolsExclude` 永远通过，相关可见性断言全是空的（已补 TodoTools）。CheckpointTools 与 SlideEditTools 已于 dev-board#729 补齐，`EvalToolBeanParityTest.KNOWN_MISSING` 现在是空集，**别再往里加名字**；新增工具组件时同步这份清单，否则针对它的 offeredToolsExclude 会变成空断言。
  - **跨类 `public static final` 常量在编译期内联**：只跑 `mvn test` 的增量编译会留下「源码一致、字节码不一致」的假失败，验证阶段一律 `mvn clean test`。
  - **`mvn clean test` 里有 16 条 skip 是常态**（2026-09-22 K32 后实测：Tests run 4870 / Skipped 16；同日 K31 时是 4758 / 15，更早 4676 / 15，2026-09-20 是 4321 / 15，2026-09-09 是 3410 / 14），不是回归。逐条门控：ProjectProfileFieldMysqlSchemaTest **3** 条与 ProjectAiMessageIndexMysqlTest **1** 条要 `AWD_MYSQL_SCHEMA_CHECK=1`（真 MySQL）；LitigationPngServiceTest **4** 条要本机有随包字体与已生成的示例 SVG（`node desktop/scripts/fetch-lowa-assets.js`）；RealVisionSmokeTest **3** 条与 RealLlmSmokeTest **1** 条要 `OPENROUTER_API_KEY`；WritingLiveEvaluationTest **1** 条同样要 key；AllowedModelsLiveContractTest **1** 条与 MultiSystemSplitLiveProbeTest **1** 条要 `RUN_LIVE_MODEL_CHECK=1`（后者还要 `OPENROUTER_API_KEY`）；CrossLanguageSignatureTest **1** 条要 python。数字对不上再查，别默认「skip 反正是常态」。
  - **Mockito 陷阱（踩过）**：`String.valueOf(inv.getArgument(n))` 会被 Java 重载决议挑成 `String.valueOf(char[])`（泛型 `<T> T` 推成 `char[]`），运行时抛 ClassCastException；若该 mock 的调用方把异常吞掉只 log（如 `SubAgentService.sendProgress`），表现就是「队列永远空、断言说没收到事件」，看着像生产代码不发事件。写 `inv.getArgument(n, String.class)`。
- 只跑回放：`mvn test -Dtest=OrchestratorReplayEvalTest`（**回放跟生产默认走：渐进披露与类目裁剪都开**；另跑两遍
  `-Dai.tools.progressive-disclosure.enabled=false` 与 `-Dai.tools.doc-session-category-trim.enabled=false`，三种模式都要绿，
  用例字段 `progressiveDisclosure` / `docSessionCategoryTrim` 显式写了就钉死该用例的模式，见「工具规格瘦身与渐进披露」）。
- 渐进披露（dev-board#810/#1064）：`mvn test -Dtest='ToolDisclosurePolicyTest,ToolSchemaBudgetTest,ContextAssemblerServiceTest,ToolDiscoveryTools*Test,SkillToolsTest,DecisionAssist*,*ToolDecision*,AgentOrchestratorInboxTest'`。
- 只跑回放：`mvn test -Dtest=OrchestratorReplayEvalTest`；真实 LLM 冒烟：`OPENROUTER_API_KEY=… mvn test -Dtest=RealLlmSmokeTest`（默认模型已换成 deepseek/deepseek-v4-flash，境内可跑）。
- 工具选择面（dev-board#807/#808）：`mvn test -Dtest=ToolChoiceSurfaceTest,FormatTableColumnWidthTest,MemoryToolsScopeTest,ToolRegistryTest,ToolDeclarationContractTest,OrchestratorReplayEvalTest`。
- 工具清单与描述门禁（tool-system-v2 V0）：`ToolInventoryContractTest` 把注册表（内置 + 官方插件 manifest/JAR）与 `docs/plans/tool-system-v2-inventory.csv` 对拍——增删工具必须同提交改 CSV（新工具补一行 `verdict=new`）；描述首句 ≤80 字符、单一中文、动词开头，CSV 裁决为 `keep`/`new` 的行强制，其余只打印清单。描述重写后把该行改成 `keep` 即纳入强制。
- 两份 docx 比对（tool-system-v2 V7 D1）：`DocCompareTools` 两个工具——`compare_docx_summary`（READ、纯后端、任何会话与 MCP 可用；`DocxUnitReader` 取段落 → `ParagraphDiff` 去空白后求 LCS，夹着的删/增按字符二元组 Dice ≥0.4 顺序配成「修改」，每处带最近的「第X条」；`includeEdits=true` 另附 propose_revision 同形 edits，新增段不出 edit）与 `compare_docx_redline`（WRITE、`requiresHost=LOWA`，发宿主动作 `compare_docx_files`，前端 `agentClientActions.handleCompareDocxFiles` 复用工作台「比对稿」的 `runDocxComparison`：隐藏引擎 `build_comparison_document`（原生 CompareDocuments）→ `export_document` → `createComparisonFile` 落成新文件，两份原件不写；结果走 `GeneratedFileLocation` 的 db_id 通知）。**刻意不叫 `doc_compare_*`**：`doc_` 前缀会被能力闸判成需要活跃 Word 文档的 LOWA 工具。类目 `compare`（关键词 比对/对比/回稿/差异…）。`compare_docx_files` 是宿主动作，不在 EDITOR_ACTIONS 里，但超时预算要在后端 `ACTION_TIMEOUT_SECONDS` 与两张前端 `ACTION_BUDGET_MS` 三处同表登记（240s）。评测：`scripts/eval/sentences/v7-compare.json`，引擎侧 `frontend/tests/lowa-e2e/comparison-contract-versions.mjs`。
- 身份作用域与模型解析：`mvn test -Dtest=PlatformScopeCloudMultiTenantTest,AuxModelResolverTest,SubAgentServiceTest,AgentOrchestratorFailoverTest,AgentOrchestratorFailoverFlowTest`。
- 工具可见性声明化 / skill tool_policy（dev-board#799）：
  `mvn test -Dtest=ToolDeclarationContractTest,ClientCapabilityServiceTest,ClientCapabilityDocKindTest,SkillRouterTest,BuiltinSkillsTest,ToolSchemaBudgetTest,OrchestratorReplayEvalTest`。
  Calc/Impress 的 undo 真机判据：`cd frontend && npm run test:lowa-undo-redo`
  （借 `/Applications/AI WorkDeck.app` 的引擎载荷，本树 `npm run build:zetaoffice` 出 glue，无头）。
  **写新 skill 或改 skill.yml 的 tool_policy 会撞到两处**：`BuiltinSkillsTest.toolPolicyOfEveryBuiltinSkillIsPinned`
  （八个自带 skill 的 policy 逐个钉住）与那些**自己造 skill 夹具**的测试——夹具不写
  `tool_policy: restrict` 就根本没有裁剪可言，针对裁剪的断言会变成空断言
  （`SkillRouterTest` 与 `AgentOrchestratorConcurrentTurnsTest` 的 writeSkill 都已补上）。
- 并发轮次隔离：`mvn test -Dtest=AgentOrchestratorConcurrentTurnsTest`（五条：两轮并发各占一行消息、「停止后立刻再发」只停旧轮、两轮各自命中各自的 skill、旧轮次被取代后 `text_delta` / `reasoning_delta` / `doc_stream_data` 全部静默而新轮次照常、chat 返回后循环起跑前发来的 cancel 不落空；交错点全用 CountDownLatch 钉死，不靠 sleep 赌时序——最后一条用一个只在放行后才跑任务的假 executor 卡住「已提交未起跑」这个窗口）。
- 状态持久化/启动回收：`mvn test -Dtest=AgentRunRecoveryServiceTest`（mark 写透、RUNNING→INTERRUPTED+补标记、幂等、续跑翻回 RUNNING）。
- 工具空输出与崩溃轮落库：`mvn test -Dtest=AgentOrchestratorBlankToolOutputTest,ReadDocumentOfficeFormatTest`
  （空串工具不掀翻整轮 + 按 FAILURE 回喂；onComplete 异常路径把执行日志与错误摘要落库、error 载荷带
  `AI_INTERNAL_ERROR`；read_document 对真实 docx fixture 返回非空正文、空文档给可行动说明）。
- 前端：`npm run check:emits`；标签协议编解码 `npm run test:tag-protocol`（node:test，零依赖）；UI 链路 `npm run test:app-e2e`。
- Office 插件的标签解析：`node --test office-addin/taskpane/lib/sse.test.js`（零依赖，未进 CI）。

- **工具参数太长会把模型输出撑到截断**（实测：一章起草里 4 次）。编排器检测到 `<tool_code>` 未闭合会回喂提示让模型重发，最多两轮；**两轮还截断就把原因写进最终正文**（「参数太长…没有执行完」，`truncatedToolNoticeDelta()`），不再静默收尾。**那条说明必须 `sendTextDelta` 发一遍、而且必须包在 `<final>` 里**（dev-board#768）：截断恰恰发生在 `<tool_code>` 里、标签没闭合，裸接在 content 后面的文字对两端解析器而言就落在工具载荷作用域内，插件端与桌面端**都整块丢弃**——用户看到的是一个空白气泡加一行「已完成 · N 秒」，任务其实做了一半。`<final>` 在两端的路由里都优先于未闭合的工具作用域，是唯一能把它捞回正文的包裹。根治办法不是调 max_tokens，而是别让模型回抄大参数：让工具自己把内容写进文档（尽调插件 `dd_table`/`dd_phrases` 的 `docFileId` 就是这么做的）。截断守卫覆盖 `<tool_code>` / `<todo_write>` / `<final>` 三个「开了必须闭」的标签，且**开标签自己被切断也算**（实测最短一次只输出了 `<todo_write`）；只守 tool_code 的话模型在 todo 清单里被切断就静默收尾，一轮丢四个回合。回归用例 `cases-harness-recovery.json` 的 `truncated-tool-code-persists-tells-the-user` 与 `truncated-todo-write-also-corrected`。纠正提醒统一由 `AgentOrchestrator.truncationCorrection(nativeLength, truncatedSource)` 生成（原生 LENGTH 与 XML 标签未闭合两条路，LangText 双语）：被截断的调用是 `write_docx`（原生看工具名，XML 看最后一个 `<tool_code` 起的尾巴）时追加精确恢复办法——先写开头一两节，再同名 `append=true` 逐段续写、每段约 1500 字以内（tasks-10 t03：deepseek 把整份差异说明塞进参数，连截两次、一份文件都没写成）。回归 `AgentOrchestratorFinishReasonTest.truncationCorrectionNamesTheWriteDocxRecovery` 与回放用例 `truncated-write-docx-recovers-by-appending`。

## 并发/凭证契约补充（hidden-mines B2）

- **server 模式按用户限频**：`POST /api/agent/chat`（含插话）与 `/api/agent/ppt/generate` 共用 `UserRateLimiter.Kind.CHAT`（`security.rate-limit.chat-per-minute`，默认 30/分钟，local-mode 旁路），在登录校验之后、inbox 落库之前检查；超限抛 `RateLimitedException` → HTTP 429 + `Retry-After`，前端/加载项显示「操作太频繁，请稍候再试」。仓库里并没有「每用户并发 run 上限」这类机制（个人助理 `MobileAssistantService` 另有按库计的 6 次/分钟）。完整契约见 ref/eng-infra/server-ops.md「部署与其它」。
- 回退端点（`POST /api/agent/history/rollback`）在会话仍有活跃 run（`AgentOrchestrator.hasActiveRun`）时回 409，否则编排器会把已截断的 assistant 行重新写回；客户端不得假定运行中可回退。
- `SseEmitterService.createConnection` 与 `send` 共用每会话发送锁（挂 emitter + 补发、序号分配 + 写出互斥），实时事件 id 不会先于补发 id 上线；`emitTo` 为包内可见仅供测试。
- `MemoryManager` 的 saveProjectMemory/saveUserMemory/updateProjectField/consolidate 在锁内用 REQUIRES_NEW 事务提交（注入了事务管理器时），不要再给这几个方法加 `@Transactional`，否则锁又会早于提交释放。
- `PythonTools` 凭证只以 `-e NAME` 传名、值经 `ProcessBuilder.environment()`，不得再拼进 docker argv（会进日志与 ps）。
