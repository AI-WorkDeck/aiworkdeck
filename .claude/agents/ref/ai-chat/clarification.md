# ai-chat / 反问、澄清与问题卡

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 参数式提问兼容（2026-11-04，dev-board#1708）

`XmlToolCallParser` 支持完整的 `<ask_user><parameter=question>…</parameter>…</ask_user>`，字段仅 question/options/header/multi_select，沿原严格协议块边界及 AskUserQuestion 校验；代码、引用、thinking/final 或普通正文混合输出不据此执行。前端 `legacyAskUserMarkup.mjs` 可将合法独立行包装显示为兼容提问卡，流式与历史共用；非法/截断保留字面文本，不猜执行、不伪造服务端等待状态。混合正文的停机问题与模型把内部分析写入 content 的来源仍需原始回执，不能将显示兼容称为两者均已修复。回归 XmlToolCallParserTest 与 legacy-ask-user-stream.test.mjs。

## 澄清回答续轮（dev-board#1116）

W6（2026-11-14）：核验员曾编造不存在的来源文件（「股权关系说明.docx」「验资报告摘要.pdf」）。现在 ①任务附项目真实文件清单（`ProjectFileService.listRelativePaths`，ID + 相对路径，清单外即不存在）；②核验输出里的文件名/ID 按清单校验（`OpinionCompletionCheck.unknownSources`，后缀匹配防误报），不存在的在接回消息与过程卡前置「[系统校验]」，要求主助手视依赖发现为无效、不得据此修改/寻找/新建；③核验员改用本轮主模型（`SubAgentService.dispatch` 第 5 参 modelOverride，其余调用方不变）；④删掉无从满足的「LOWA 回执 sourceFileId 等于目标」要求——没有任何工具回该字段，核验员永远确认不了目标；编排器派发前已校验目标即活跃文档。回归同在 `AgentOrchestratorOpinionCompletionCheckTest`。
W6 后续（2026-11-14，#1595）：staging 卡片「有据 0 / 待核 24」——核验员一轮就交卷、**一次工具都没调**（本地复现：`[SubAgent] … tools offered=6 used=[]`，doc_get_document_text 明明在），编的命题被正则计成 24 项待核。现在 ①派发前服务端经编辑器桥读当前稿（与 doc_get_document_text 同源、最终文本、分页 ≤4 万字、带【段号】），附进核验任务，读不出就不派付费核验、如实接回；②`OpinionCompletionCheck.validateVerifierResult`：一次工具都没调 → 核验失败（卡片 UNVERIFIED）；每条整句判定「有依据」须引用核验员**经读文件工具实际读过**的底稿（`SubAgentResult.filesRead`，来自 extract_file_text/read_document 的 fileId；按 ID 或清单文件名对上），否则改判「待核实」并注明——只引当前稿段号或随手调一次工具再编结论都过不了；③`SubAgentService` 记每轮工具请求、越权拒绝、收尾时轮数/可用/实用工具与答案形状。地雷：qwen3.8-max 在子 Agent 里会不调工具直接作答（原因待下次 staging 日志定位）。回归：`OpinionVerifierGroundingTest`、`AgentOrchestratorOpinionCompletionCheckTest`（+3）、`SubAgentServiceTest.filesReadRecordsSuccessfulFileReads`。

`ask_user` 停机时，原请求范围（含依序插话）、自动技能与原目标身份写入既有 inbox 的 `requestJson` 服务端元数据；回答凭 questionId、会话、项目、用户匹配原快照，不接受客户端自报原授权。成功匹配原文档才消费快照，跨后端重启可恢复，同问题重复回答不再继承旧范围，新无关任务使旧问题失效。回答仍是新 run，步数与收尾补检次数按新 run 有界；核验目标保持原文件，回答文字按序加入范围。

桌面 `handleQuestionAnswer` 发送当前合格文档身份，并标 `staleBody:true` 让模型从编辑器读取实时稿；这只用于核对原目标，不能授权偷绑新打开文档。切文件/关闭原稿时在调用主模型前止步，保留未消费快照，提示重开原稿再发请求；旧客户端未传身份同样保守止步。回答明确只审不改或仅限错字时不派可能接回纠正的收尾补检。持久续轮只适用于已进入 inbox 的请求；普通裸 `<question>` 无匹配 id，不从任意历史猜原任务。

回归：`AgentOrchestratorOpinionCompletionCheckTest` 真编排器两轮脚本模型验证问答→原范围/目标→一次补检，以及切文件、只读/机械收窄；`AgentInboxServiceTest` 真实服务快照序列化、跨实例重载、身份/旧问题/重复回答边界；`frontend/tests/chat-presentation-ui/ask-user.mjs` 真 ChatInterface+SSE+问题卡点击核对发送 activeContext。脚本模型/合成HTTP回归不等于正式安装包实模复测。

## 澄清工具的裸标签兼容（dev-board#1078，2026-09-30）

- 真实模型偶发输出自闭合 `<ask_user question="..." options='[...]' />`，不是原生调用也不是 `<tool_code>`；仅加提示仍复现，原编排不会发提问事件，混合批次还会执行后续写入。
- `XmlToolCallParser` 只在顶层/过程协议壳恢复这一种别名，按原文位置与既有工具调用合并；参数交给原 `ToolRegistry` / `AskUserQuestion` 校验，成功后沿现有 SSE、落库与等待回答停机路径。只兼容已知四字段，不泛化任意标签为工具；歧义/非法参数显式返回原参数错误。
- 代码围栏、普通示例文字及 thinking/final/其他容器内部不识别为新别名；不恢复非自闭合或不完整输出。ASK 仍经原工具权限闸，未改 PLAN 既有行为。
- 回归：`XmlToolCallParserTest` 保存完整实际失败形态；`AskUserOrchestratorFlowTest` 验证提问事件、持久化、同批后续写入不执行及 ASK 拒绝。`AskUserLiveEvaluationTest` 只量提问/进入编辑工具的行为，不代表真实文档删改成功。

## 嵌套提问标记的显示兼容（dev-board#1175，2026-10-10）

- 用户截图中的 `<ask_user><question>…</question><options>[JSON]</options></ask_user>` 不属于标准工具协议；旧前端先拿走 question 建卡，把外壳和选项 JSON 留在正文。`legacyAskUserMarkup.mjs` 在通用解析器之前暂存该容器，仅对独立行、有效 question 与 options 结构生成现有问题卡，保留选项说明与“其他”输入。正常 SSE `ask_user` 事件仍以服务端 id 覆盖。
- 这是显示兼容，不增加工具执行别名、不生成授权 id；后端仍按嵌套 `<question>` 走原 AWAITING_INPUT 路径。回答走既有结构化回答格式；旧形态没有服务端问题 id，因此不恢复 ask_user 工具专有的授权快照。
- 流式、断线恢复、历史回灌同路，历史解析须保存/恢复实时解码器实例。围栏/行内代码和普通示例、thinking/tool 作用域不建问题卡；无法校验的 JSON、未知容器与不完整问题保留原文，不静默丢内容。只缺容器的最后闭合而问题/选项已经完整时，终态可恢复问题卡。
- 回归 `legacy-ask-user-stream.test.mjs` 覆盖五种分片、旧实现失败、上下文隔离、事件覆盖与恢复；`chat-presentation-ui/ask-user.mjs` 覆盖真实 ChatInterface 的嵌套原文 → 点选 → POST → 历史选中状态。合成浏览器验证不等于正式桌面包或用户原会话实测。

## XML 命名字符串的引号拒绝（dev-board#1117，2026-10-01）

- 命名字符串内未转义的同型引号可能把批注等参数静默截为前缀。`XmlToolCallParser.ParsedCall.parseError` 在提取前拒绝此类歧义，参数不成为可执行的半截 JSON；合法转义、单双引号与既有三引号路径继续沿用原解析。
- 主、子编排器都必须先检查 `parseError`，不派发工具，沿既有工具失败结果回喂模型纠正；不能把 `argsJson=null` 交给工具默认参数，也不因单次解析错误终止整轮。
- `XmlToolCallParserTest`、`AgentOrchestratorBlankToolOutputTest`、`SubAgentServiceTest` 覆盖实际残句、合法尾随参数与错误后合法重试。此契约限定命名参数；位置参数的歧义与新版正式包验收仍未验证。

- **反问卡（`AgentMessage/QuestionCard.vue`）**：`<question>`/`<option>` 由 useAgentStream 解析成气泡上的 `question={text,options,answered}`，**反问正文不进 `bubble.content`**——卡片不接这个字段等于正文对用户不可见。`<option>` 只在 question 作用域内当标签（正文里的字面量 `<option>` 不造问题卡）。卡片挂在 RootBubble 的 main-content 之后，正文为空时只渲染选项（兼容正文仍在 content 的旧格式，防显示两遍）；可操作性沿用 `isLatest && !isStreaming && !answered` 那条链；问题卡**刻意挂在时间线循环之外**（`v-if="bubble.question"`），所以「只有 question、没有正文」的那一轮照样渲染得出来——原先靠 `RootBubble.isReady/hasContent` 把 question 算作可见产出的那条地雷已随 #646 消失，别再去找那两个计算属性。点选项 = `sendMessage({prompt: 选项原文})`，**不拼「我选择了 X」**（契约 D：选项本来就短、像用户自己打的）。**「已发送」闩 `sent` 在卡片重新变为可答（`actionable` 由假转真：回退那条回答、同一会话重新载入）时必须清掉**，只按 questionId/text 变化重置的话，同一问复用组件实例时选项看着能点、点了无反应（`chat-presentation-ui` 第二次答同一问即复现）。
- **历史回灌的 question 分支**（`ChatInterface.loadMessages`）：剥离时机必须在 `<process>` 之后（否则工具输出里复述的 `<question>` 字样会被误判成真反问）；未闭合也要认（后端 `containsQuestion` 只认起始标签）；`answered` 由「这条助手消息之后还有没有 USER 消息」判定，**刻意不学 artifact 硬写 `status:'draft'`**——那样重开会话会让已答过的问题又长出一排可点按钮。`cleanTitle` 的剥离清单也含 question，否则纯反问收尾那轮会把问题正文当会话标题。
- **反问停机的前端状态**：独立的 `agentAwaitingInput` ref，**不复用 `agentPaused`**（那个驱动「继续」按钮，而反问要的是「回答」，塞一起等于给律师一个点了没用的按钮）；`AWAITING_INPUT` 下**不置 `isStreaming`**（后台没东西在跑，输入框必须可用）。bubble_end 两处 + run_state 一处共三处都要认。

## 2026-09-07 实测回归（B4/B7）

- 活跃文档提醒在中英两路明确要求新表整表 `doc_insert_table(rowsJson)` 一次提交，再做合并/格式，避免逐行写表耗尽 30 步；不放大全局步数限制。
- 回答菜单「插入当前文档」复用 LOWA `stream_insert({text, complete:true})` 富文本路径，单命令冲出尾表；拒绝并行 Agent 写入，失败不显示成功。覆盖 `tests/project-home/ai-message-insert.test.mjs`；worker 契约见 ai-doc-bridge。

### 2026-10-11 问题卡与本轮文件成果（dev-board #1200–1202）

- 普通对话和插件/技能共用 ContextAssemblerService 的末位交互契约：确需用户决定或补充信息才提问；AGENT 调 `ask_user`，无此工具的 ASK/PLAN 用既有 `<question>`。不得把普通正文中的 A/B 选择正则转成授权卡。QuestionCard 的兼容问题也能在卡内输入/提交，结构化回答仍保留服务器 question id；已回答历史不可再次提交。
- ProcessCard 只隐藏 `litigation_reference`、`list_tools`、`use_skill` 的内部原始输出；业务文件内容和用户要求的代码答案仍可展示，不全局剥除 Markdown 代码块。
- `file_change` 携带 conversationId、clientRequestId、assistantMessageId；前端按原请求/持久消息匹配，已知但不匹配的事件不能塞当前气泡。ConversationFileChange 新增可空 fileId/projectId/assistantMessageId，历史旧行仍保留独立入口，不冒充新一轮计数。RootBubble 末尾成果与本轮改动/新增数使用同一去重口径。
- FileChangeTurn 随助手段创建，锁内绑定真实消息 ID、排队保存和去重；子 Agent listener 冻结此对象，超时后工具真实成功返回仍可归原段。待存队列与去重同锁，保存失败保留待存、后续保存/重复回执重试。无法确认的 ID/外项目/已删除/目录不生成文件成果。
- 子 Agent 接收可信 activeFileId；成功 doc_open_file/doc_start_stream 或打开新编辑文档的 doc_start_stream/sheet_create_file/pdf_to_word 才更新当前文档身份，普通 write_file 不切换。确认产物经 listener 即时上报，同时保留子任务结果快照；部分失败保留此前真实成功文件。
- 回归：chat-turn-files.test.mjs、question-card-response.test.mjs；ConversationFileChangeServiceTest、AgentOrchestratorFileChangeTargetTest、ContextAssemblerAskUserTest、SubAgentServiceTest。

## 2026-11-09 新建标题文档与矩阵 ask_user 判停（s07 / s17）

- **DeepSeek 把原生 DSML 收尾泄漏进 XML 兜底**：模型写 `<tool_code>write_docx(...)` 却以 `</｜DSML｜parameter></｜DSML｜invoke></｜DSML｜tool_calls>` 收尾，没有 `</tool_code>`。解析器提不出调用、`endsWithUnclosedTag` 判截断，两轮「请重发」后整轮以截断说明收尾，文档没建而内容其实完整。`XmlToolCallParser.normalizeLeakedClosers` 在编排器取到 `content` 后立刻把第一个 DSML 收尾标签当作缺失的 `</tool_code>`、其余 DSML 标签丢弃；已闭合或真截断不动。回归：`XmlToolCallParserTest`（含真实日志原文回放）。
- **「只有类型+标题」的新建请求不要问**：基底 Clarification 的「起草类缺要素就问、不要占位符」会让模型反问事项或编整套模板（长参数更易被截断）。「什么时候不要问」里加了一条（zh/en），回归：`SystemPromptTitleOnlyCreateTest`。
- **矩阵编辑器句子的判停**：`ask_user` 停机不打印 `Agent Loop Finished`，只打 `Detected <question> for <conv>`；`model-matrix.mjs` 原先只认前者，把每次反问记成 300 秒 timeout。现两者都认，反问记 `awaiting_input`，且 `awaiting_input` 算「正常结束」（是否合格仍由 mustUse 决定：s17 的 mustUse 接受 ask_user，s07 不接受）。
- **回归门禁集 gate-35（2026-11-10）**：`scripts/eval/sentences/gate-35.json`（core-17 + 18 新句）与英文版 `gate-35-en.json`；`model-matrix.mjs` 新增 `--profile cn|intl`（语言 zh-CN/en-US，intl 实例设 `AI_ACCOUNT_BASE_URL=https://www.workdeck.ai`）、`--tier cheap|release`、逐句中位数/四处看看率/ask_user 率/门禁判定/回退清单/成本估算，供应商瞬时故障自动重跑，`stream_error` 立即判停。策略与已知失败见 `scripts/eval/README.md`。
- **同批「读后跟写」推迟（XML 2026-12-05 #1987；原生 2026-12-08）**：同一批调用里，排在「会提供结果的只读调用」之后的写调用不执行，本条及其后全部回 CANCELLED `WRITE_AFTER_READ_DEFERRED`（原生路径每个 tool_call 都配结果），模型看过结果再重发。判据 `AgentOrchestrator.informsLaterCalls`：`ToolRegistry.isReadOnlyTool` 且不在 `POSITIONING_TOOLS`（`doc_select` 及其旧名：选中后操作是设计好的一批两步，写入依赖选区状态而非返回内容）。原生依据：2026-12-08 honesty-mt-3 实测 Haiku 4.5 原生同批 deadline_compute + task_create 4 次，日期先猜且标 dateBasis=COMPUTED（1 次错）；原生多调用批次本身少见（每模型每 9 次运行 0–5 批），所以多一轮的代价只落在这种形状上。≥2 个调用的原生批次另打 `[NativeBatch] conv=… size=… writeAfterRead=…` 供 model-matrix 统计；推迟时打 `Deferring N XML|native write call(s) for <conv>`。
- **矩阵的百炼路由（2026-11-11）**：`model-matrix.mjs --route bailian` 不改后端——实例仍是 BYOK OpenRouter 档、模型 id 仍是白名单 OpenRouter id，只用 `-Dai.model.open-router.base-url` 指向脚本内的本机转发口，由它换成百炼 id（`deepseek-v4.1-flash-1017` / `qwen3.7-flash` …）、按官网网关 `validateChat` 收敛请求体并带 `DASHSCOPE_API_KEY` 发往 `BAILIAN_BASE_URL`。直接把百炼 id 传给后端不行：白名单外的 id 会被 `resolveTarget` 回落成默认模型。
- 「记住」硬保险（AgentOrchestrator.rememberNudgeIfNeeded）：用户消息含明确记住请求（记住/记一下/帮我记/请记下/note that/keep in mind/祈使句 remember），模型要无工具收尾而本轮未成功调 save_memory/memory_write/update_project_info 时，注入一次 `[系统提醒]` 让它先保存；每轮仅一次，ASK 模式不触发。原生与 XML 共用「4. Default」前的收尾点。回放用例在 cases-memory.json 的 remember-*；新增含「记住」措辞的用例要多留一轮脚本。
- **「继续」续写的接缝去重（X39；QA N11，2026-12-08）**：模型有时把断开的那一行另起编号整行重写（「4. **加入买方单方」→「4. **加入买方单方解除权…」），加提示词实测无改善（列表断点 2/4 → 2/4）。改为确定性去重：续写首行去掉编号/列表符/markdown 标记/空白后若以断开行全文开头（键长 ≥4），去掉重复那一截，其余一律原样（以标签开头的续写不动）。两处同一规则：前端 `utils/continueSeam.js`（useAgentStream 的 `appendAnswerText` 在续写开头攒字直到能判定，`flushSeam` 在别的标签/收尾时定案）与后端 `ContinuationSeam`（`joinContinuation` 落库）；共用用例 `backend/src/test/resources/continue-seam-cases.json`（`ContinuationSeamTest` 与 `tests/continue-seam/*.test.mjs` 都读）。改规则两边一起改。模型侧 `scripts/eval/continue-eval.mjs` 按去重后判分，夜跑 cn 一路跑。

  - **续写前言（dev-board#2929）**：首行是短的「好的，我接着上一段被截断的内容继续撰写：」或「以下是接续上一条回答被截断处的内容：」等明确接续前言时，再尝试下一行的同一精确接缝匹配；只有匹配成功才一起删除前言与重复内容。流式前言最多等待 80 字符，正文不匹配、前言未完、工具标签及四行窗口外的重启一律保留。前后端共享真实夜跑 52179457493 的六类样本，阈值与评分器不变。
