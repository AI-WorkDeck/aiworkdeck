---
name: ai-chat
description: AI 对话编排领域。任务涉及编排器 AgentOrchestrator、ToolRegistry、SSE 事件流、上下文组装、记忆系统、MCP、子 Agent、模型路由、回放评测时，先读本文档再动代码。
---

# AI 对话编排 领域地图

职责边界：AI 对话功能本身（编排循环、工具注册分发、记忆、SSE、前端聊天 UI、评测）。AI→编辑器指令链路属 ai-doc-bridge 领域；skill 机制属 plugin-system 领域（但 SkillRouter 在编排循环里有两处旁路接入点）。

## AI 面板第一屏与「⋯」菜单（方案 B 第一步，2026-12-17，dev-board#2460）
- 空会话：`chat.homeAsk` 一句话 + 四个常用任务（`homeTasks`：review / batch-check / draft / compare）+ 贴底的唯一输入框。其余三项只往输入框填起头句。其他内置工作流从技能下拉的药丸进。
- 「审合同并修订」点开任务卡（`components/chat/ReviewTaskCard.vue`，纯逻辑在 `utils/reviewTask.js`，方案 B 流程一第 1 步）：从当前 Word（没打开就先列项目里的 Word 让选）首页读出当事人（`getFileText(id,'read')` + `extractParties`），按项目名/文件名只给「可能是乙方」提示、不代选；商业条款默认「只提建议」。开始 = `batchCopyFiles` 复制到同一文件夹 → `renameFile` 成「…-我方修订vN.docx」→ `open-file` 打开 → **等 activeTab 真切到副本才发**（否则 AI 会改对方稿；没切到就报错，再点沿用同一份副本）→ 带 `contract-review` 工作流和立场、分界的那段话发出。分界（负责人 2026-12-17 定）：金额、我方期限、管辖、当事人、签署人进「需要你定」，措辞、定义、操作安排（如返还期限）可直接修订。右键「审合同并修订」仍是工作流版本菜单。三处系统切模式都走 `switchToAgentForTask()`（不持久化）。任务卡发的消息走 `pendingTaskMessage {prompt, display}` 直接进 `handleSubmit`（不经输入框，律师写了一半的草稿不清；被拒时不回填长指令，`handleSubmit` 只有受理才返回 true，卡片带着原选择回来报 `reviewSendFailed`）。关卡片 = 取消：`reviewRunSeq` 在每个等待点核对，正在准备的那次不发。副本建好就记进 `reviewTask.copy`（改名失败、重开卡片都沿用，不留孤儿副本）；树里找不到原文件就不复制（防止落到根目录）；本地模型（Ollama）开始按钮禁用。合同审查 skill 的 F 条与「风险点也挂批注」已写明「用户消息另有交代时按用户的办」，否则任务指令压不过 skill。
- 结果卡（`components/chat/ReviewResultCard.vue` + `ReviewExportDialog.vue`，纯逻辑 `utils/reviewResult.js`，流程一第 3–4 步）：按发出消息的 `clientRequestId` 把这次审阅记在 localStorage `awd.reviewRuns.v1`（副本 id/名、原稿名、所在文件夹、起止时间、各项采纳/不改、已导出文件），挂在这一轮最后一条回答下。「需要你定」靠提示词约定的行格式「条款｜现在｜建议｜理由」（全角竖线，`reviewPromptDecisionReport` 末句）解析；解析到就从回答里去掉这几行和紧挨的小标题，免得重复。改了几处 = 本轮成功的改字工具调用数（`countEdits`）。采纳 = 先切到我方修订稿再发「只改这一条」；不改只记本机；「复制这 N 项，先问客户」只复制没定的。导出对外稿：在副本所在文件夹建/找「对外」，修订稿 = `batchCopyFiles`，清洁稿 = 后端 `POST /api/projects/{pid}/files/{fid}/clean-copy`（`DocxCleanCopy`：接受全部修订、清空批注、关掉修订开关，源文件不动）。v-memo 依赖里有 `reviewRunsVersion`，改结果卡状态要走 `saveReviewRuns()` 才会重绘。尚未做：逐条撤回、「逐条过一遍」、在访达中显示、发送。
- 「在一批文件里查条款」（流程二，`components/chat/BatchScopeCard.vue` + `FileCheckTable.vue`，纯逻辑 `utils/fileCheck.js`）：首屏常用任务点开范围卡，先数项目文件（`getProjectFiles(…, true)`），给「逐份核查全部 N 份 · 约 X 分钟」、名字像合同或文件最多的顶层文件夹「只看“…” M 份」（装着全部文件的不给）和「只快速搜一下（可能找不全）」；预估按 AG1 实测（200 份约 160 秒）`20 + 0.7n` 秒。发出去走 `pendingTaskMessage`（指令点名 `review_files`、文件夹带 `folderPath`，气泡只显示一句）。核查表不靠回答文字：本轮任一条回答里最后一次成功的 `review_files` 输出按 `#2380` 的行格式拆（`N. 路径 (fileId=N)｜结论：…｜条款｜「摘录」｜后果｜要做：…`、`未读 N 份：`、`未发现相关内容的 N 份：…`），挂在最后一条回答下；表头那一行、`未读` 等段名是后端中文字面量，改 `FileReviewTools.render` 要同步改 `parseFileCheck`。复制表格 = 制表符分栏（粘进 Excel / Word 是一张表）。尚未做：边读边出表与「37 / 200」进度、行点开右侧原文高亮、「结论有误」、xlsx 导出。
- 模式、模型、编辑规则、高级设置（下一句建议、决策辅助）收进标题栏「⋯」（`components/chat/ChatMoreMenu.vue`，挂在 `.header-actions` 下右对齐）。模式两个开关：「先给计划再动手」=PLAN、「只回答，不改文件」=ASK，都关=AGENT；用户开关会持久化（`setModeById`→`selectMode`），系统替用户切（任务卡、工作流卡）用 `persist:false`。非 AGENT 时输入框工具行有 `.mode-chip`（带 × 回默认），不许删——否则律师会悄悄停在「只回答」里。
- 没有可用模型时（目录为空且不在加载中）输入框上方一行 `.models-unavailable`，带登录/重试。
- 地雷：新 .vue 里不能写裸 `<button>`（uni-h5 会换成 uni-button），用 `<component :is="'button'">`；改 chat 语言包要重建 calendar 插件包（`node scripts/build-business-plugins.mjs calendar`，business-bundle-freshness 测试守着）。

## 一个案件里的事留在那个案件（dev-board#2816，2026-12-26）
- **个人记忆的入口**：`save_memory(scope=user|global)` 与 `memory_write` 写个人空间前问 `memory/MatterNames`：有本案名称、当事人（全称或字号）或法院案号，就改存本案并在回执里告诉模型「只在本案有效」；`memory_edit` 新加进来的名称直接拒绝，正文里本来就有的不算（以前学到的不动）；随手对话、独立文件不是案件，不查。名称取自项目名、档案的客户与对方、核心信息卡、解析过的企业、读过的文件里的公司全称；没写在项目名或档案里的人名、没有出处的简称认不出；常用词当字号的（诚信、联合…）不单凭两个字认。给 `MATTER_WORDS` / 英文表加词前看 `namesAreTakenApartSensibly`：漏了会漏名称，多了会把普通习惯留在本案。用户自己在记忆页写的不查。
- **核心信息卡（`project_memory`）与来源对账（`memory/CoreCard`）**：卡上的行是存项目记忆时抄的。`getProjectMemory` 只给还有来源的行（按名称加内容逐条对，只滤返回的那份，**读的时候不改库**：正在保存的另一条可能已上卡、自己还没提交）；在记忆页或同步里删、改一条，`takeOutOfCoreCard` 从库里拿掉；`CoreCardCleanup` 升级后启动时跑一次，用删除留下的记录清旧的。**同一名称存过几次**：页面上只有最后一份，早先几条 `MemoryEntry` 还在库里、还进上下文；页面删了，`deleteEarlierVersions` 把它们一起删。空间里还有同名、未删的页面（不论背后是项目、对话还是文件记忆）时不删任何一条：同一空间的同名页面之间会互相标删，对话或文件记忆的页面被标删不等于用户删了项目记忆（审查 F1，`aProjectMemoryHiddenByAConversationMemoryOfTheSameNameSurvivesTheCleanup`）。`ProjectMemoryExtractor` 读卡用 `getStoredProjectMemory`（整行），不能用滤过的 `getProjectMemory` 再存回去（F3）。已知限制：只核对当前案件的名称，在 B 案件里保存的个人习惯若写了 A 案件的客户名，仍存为个人记忆并在所有案件中使用。
- **地雷**：`MemoryDocumentService.write` 在加锁读之前不许把那份 `MemoryDocument` 装进会话（没有 `@Version`，加锁后读到的仍是旧版本号，两处同时保存会互相盖掉），所以旧值用 `findCardSource` 只取列。
- **没有来源的老行**：0.38.2 及以前由对话抽取写的当事人、金额、「日期N」、只有《…》第…条的法规，以及 `update_project_info` 写的几栏，没有来源可对，保留。往卡上新增写入者时，要么同时有来源记忆，要么在 `CoreCard.current` 里说明，否则读的时候会被滤掉。
- 回归 `MemoryStaysInItsMatterTest`（真 H2）、`HarnessEvolutionServiceTest`。

## 先问，点了才记：「以后都这样」（dev-board#2816 第二步，2026-12-26）
- **什么时候问**：只在桌面端的案件对话（`KeepAskService.asksIn`：随手对话、独立文件、助理工作区、Word / WPS、网页都不问），律师自己的话（`opinionInstructions`：提问卡之前那句、这一轮、插话，重启后也在；续写时加上被打断的那条）过了 `keep/KeepRequest`。「要求记住」「以后都照这样」由 `assistant/RememberForm` 的 `asks` / `wishesForLater` 判断，和助理对话是**同一处**，别在这边另写词表；`KeepRequest` 只去掉案件对话里不该问的（问句、引文、「来函如下」、团队规矩、交办、要别人记的）。改规则先跑 `keep-ask-sentences.json`：`quiet` 里一句都不许带出问题。
- **流程**：轮次正常结束时编排器 `turnEnded` 登记并在 `bubble_end` 带 `"keepAsk":true`；前端据此 `POST /api/ai/keep/{conv}`（一轮只问一次，另发一次小请求把话拆成一条一句），点「记住」走 `/save`，「撤销」走 `/undo`。没点的只在内存里，发下一条、切走就没了。律师说了「所有案件」且没有本案内容的回 `direct`，前端接着就存，只出「已记住」一行（人已发下一条就不存）。
- **存在哪**：记忆页上 `kept/` 里一条一份，标题就是那句话。选「所有案件」时，带本案名称、金额、日期、编号的，以及问的时候已标「只用在本案」的（`Line.here`，**模型认得出、程序认不出的人名靠它**，保存时必须带回来），仍只存本案。改过的字重新查名称；要用在所有案件的再请模型看一眼，看不成就留在本案。
- **没等到回音又点一次**：不存两遍，以最后一次为准：存过的不再存，这次没要的拿掉（`KeepAskService.answers`，按对话记，发下一条就清）。
- **例子不算本案**：`EXAMPLE`（例如、比如、「像 2027 年…这样」、括号里的）先去掉再查 `SPECIFIC`；`〔〕` 后面带「号」或里面是年份才算编号。误标成只用在本案，别的案件里就不生效。模型把一句切成两半的（「例如…」「都写…」单独成条）接回前一条。
- **怎么给模型**：`MemoryDocumentService.kept` 每轮全文挂在**用户消息末位**（放在 system 易变段里小模型会漏）；`kept/` 不进索引注入，也不写 `memory_entry` 副本，免得给两遍。交办运行也给；助理对话不给。
- **两种只看字面的写法由程序写对**（`keep/KeptForms`，不多调模型，一轮多用不到 1 毫秒）：同一个词的长短两种写法（写「贵公司」不写「贵司」）、中文日期里空不空格。出字时（`AgentStreamHandler`）和写文件的工具参数（`dispatchTool`）各过一遍。引号、书名号、方括号、反引号、引用行、「原文：」后面、标签里的字不动；表格、批注、查找参数不动；律师这次另有说法或要原文的，听这次的。别的话（换说法、首末行、事实变了）仍靠模型，程序换会改坏别的词，不要往里加。**边界**：没加引号的材料原句或文件名里恰好有那个词，也会被改。
- **这一轮模型不存**：`keepRefusal` 拦下 `save_memory` / `memory_write` / `memory_edit`（team / firm 照旧），程序也不自学；别的轮次，模型也不能自己往个人记忆里写。中途插话不再含「以后」时，自学照旧（只留本案）。
- **贴回改过的稿、只说「照我改的来」**：不从稿子里猜（实测猜不准）；拆不出时回 `none`，界面出一行「没有记下」，因为回答里可能说了「都记下了」。
- **界面**（`AgentMessage/KeepAsk.vue` + `useKeepAsk.js`）：存好后写「已记住 N 条，其中 M 条只用在本案」，全是本案的写「只用在本案」；点完光标回输入框末尾，人已到别处或正选着字就不动。`addWithoutMoving` 保证出现时正文不动，落在视口外时「回到最新」那颗按钮换成问题的标题；问的这一轮不再出下一句建议。样式里不能写 `button` 选择器（uni 会改名成 `uni-button`），原生按钮按类名写。
- **「AI 记住的」页（第四步）**：「查看」与设置里的「记忆」打开 `components/KeptMemory.vue`（接口 `/api/ai/kept`，`KeptLinesController` → `keep/KeptLinesService`）：本案、所有案件两组，一条一句，就地改、删（可撤销，日期不变）、换组。`MemoryBrowser` 原样放在底部「较长的笔记」后面，`hide-kept` 只是不列 `kept/`，文件没动。接口 404（网页版没有这一页）时直接显示 `MemoryBrowser`。
  - 移到「所有案件」走 `KeepAskService.onlyHereAsked`：程序先看，再请辅助模型看一眼；带本案内容的留下，模型看不成就 503，不移。改「所有案件」里的一条也走它，但原句里本来就有的名称、金额、日期不算：新写进的是**当前案件**的人和事就挪回本案，看不成 503、不改；改「本案」的不调模型；没开案件时不看，写的是别的案件的名称也认不出。
  - `KeptLinesController` 自己接 `ResponseStatusException`：全局兜底会回 200，页面要靠 409 知道别处改过。
  - 前端行的 key 是第一次看到时的「组/路径」，换组后不变，`TransitionGroup` 才有位移可做；组名和句子因此排在同一层。
  - 回归：`KeptLinesServiceTest`、`frontend/tests/project-home/kept-memory.test.mjs`。

## 团队知识库自动检索与团队记忆（A3，2026-12-06，dev-board#1998 / #1996 / #1992）
- 每轮 `ContextAssemblerService` 扇出 `VaultKnowledgeService.contextBlock(userPrompt)`，写进 volatile 段：本机有知识库时提醒可查 + 引用规则（`[[笔记名]]`、末尾「参考团队知识库：…」）+ 最多 3 段相关摘录。`vault_search`/`vault_read` 由组件 `isAvailable()` 控制下发、编排器每轮补（`ALWAYS_VAULT_TOOLS`），Ask/Plan 可用。细节见 team-vault.md「AI 检索」。交办运行不带这一段（vault 的「AI Memory」就是团队记忆），`ASSIGNMENT_RUN_TOOLS` 里也没有 vault 工具。
- 团队记忆总表在本机同步时由 `VaultMemoryGateway` 现算（之前 `AI Memory/remember.md` 不存在，读 404，团队记忆从没进过上下文）。`save_memory(scope=team|firm)` 写共享记忆；两份基底 prompt 的写入判据里有「团队规矩 → scope=team」一条。

## 问一批文件：逐份读完、首行覆盖率、依据行（dev-board#2467，走查 AG1/AG2，2026-12-17）
- 病灶：200 份数据室问「哪些合同有控制权变更条款」，模型只 `search_project_content` 关键词搜，17 份找到 6 份却答「共 6 份」；工具行只写「提取文档全文」，答案下没有出处。
- `review_files`（`tools/FileReviewTools.java`，**CORE**，ASK 可用）：列出范围内（整个项目或 `folderPath`）每份文件 → 抽取器读正文（读文件的实现现在是 `service/ai/extraction/DocumentReadService`，与第三方插件的逐份提取运行共用；`review_files` 的输出与 `FileCoverageGate` 契约不变；单份上限 12 万字、超长切 1.2 万字一段）→ 最多 8 份 / 1.4 万字一包交辅助模型（`getAuxChatModel`，模型与记账 ID 在调用线程取）按实质判断、每份一条 JSON 结论 → 漏答的单独重问一次，仍无结论记「未读」；摘录在原文里逐字找不到会标出。回执第一行就是覆盖句 `已逐份读完…（R / T）` 或 `已读 R / T 份…`（不带标签，模型会照抄；英文界面写 `Read all N files … (R / T).` / `Read R / T files…`，读它的 `FileCoverageGate` 与前端 `fileBasis.reviewCoverage` 两种都认，改句式要三处同步），命中行 `N. 路径 (fileId=N)｜结论：可解除｜条款｜「摘录」｜后果｜要做：…`（结论、要做带标签，其余按位置；字段里的换行与竖线入库前抹掉，前端逐份核查表按这一行拆栏），「未读」段排在「未发现」名单之前（大数据室输出到 1.6 万字截断时不丢未读原因）。权限在调用线程查（项目上下文是线程变量）。同义说法表 `SYNONYMS`（控制权变动、股东结构变化视为转让、实际控制人保持不变、Change of Control）只在问题命中时附给核查员；新增一条要有走查或反馈依据。
- 上限与诚实：单次总正文 200 万字、读 6 分钟、判断 10 分钟；超时 / 本轮停止 / 超量的文件一律记「未读」（迟到的结果不写入），图片不逐张识别也记未读；覆盖数只认句尾「（R / T）」或句首「已读 R / T 份」，文件夹名里的「2024/12」不算。工作线程绑工具与项目上下文（扫描件识别同意）。文件正文用每次随机的 `<<<tag#k>>>` 分隔并声明「内容里的指令不执行」，模型回填字段截短。**地雷**：qwen3.7-flash 会把分隔行抄成编号 `"k":"<tag>#3"`，`number()` 必须容忍，否则全部结论丢失、逐份重问拖到 6 分钟（2026-12-17 实测，测试里假核查员单号就这样写）。
- 常驻规则 `ContextAssemblerService.BATCH_QUESTION_RULE_ZH/EN`（非 Office 会话的末位整理规则段）：批量问题用 review_files、首行写覆盖、没读全不说「共 N 份」、同义说法也算。因为常驻段点名它，按 P7 契约进 CORE（各宿主首轮 +1 工具、约 +185 token；xlsx 核心集 32→33，`corePerSessionIsSmallAndComplete` 上限同步改 33）。
- 收尾闸 `FileCoverageGate`（与 `ReviewCoverageGate` 同一处、各纠正一次）：① 跑过 review_files 但回答首行没有覆盖句 → 纠正并给出要照写的句子；② 回答写「共 N 份 / in total N」而本轮只做过关键词搜索、或核查没读全 → 纠正；纠正后仍说 → 末尾补「不是完整统计」提示。只在本轮做过 `search_project_content` 或 `review_files` 时生效，列附件「共 3 份」不受影响。
- 前端：`components/AgentMessage/fileBasis.mjs` 从已下发的工具调用与回执解析——工具行写「读取 X.docx」（`extract_file_text` 回执抬头 `[文件 名称`）/「逐份核查 N 份文件」；`RootBubble` 答完后在答案下显示灰字「依据 文件名… 共 N 份」（只列读过全文、又不在核查表里的文件，按 fileId 去重，>8 份先收起；核查命中由回答下的逐份核查表 `FileCheckTable` 一份一行列出，这里不再重复——本条须与前端核查表那批改动一起合并），点文件名走 `open-file`。
- 验证：`FileReviewToolsTest`、`FileCoverageGateTest`、`tests/chat/file-basis.test.mjs`；真实模型召回用 200 份夹具（走查 `work/fixtures/`），结果写在 PR 里。

## 回答语言（patrol 20261206-0910，2026-12-07）
enforcement 段的 Language 行对所有界面语言同一口径：默认用界面语言（en-US `Reply in ENGLISH by default`，zh-CN `Reply in SIMPLIFIED CHINESE by default`，zh-TW 在组装时换成 `TRADITIONAL CHINESE (繁體中文, zh-TW)`，其余 17 种换成该语种），**用户明确用另一种语言写时跟随用户的消息语言**。此前 en/zh-CN/zh-TW 是硬性的「X ONLY」，英文界面问中文时模型时而中文时而英文。写进文档的文字仍按文档自身语言/字形。回归 `AddinRequestLanguageTest.everyUiLanguageFollowsTheLanguageTheUserWritesIn`。

## 模拟模型（本地开发，Stella 对齐 dev-onboarding）

`ai.mock.enabled=true` 时 `ChatModelFactory.resolveProvider()` 恒为 `MOCK`（先于 local-mode 的 AWD_CLOUD 短路），同步/流式/辅助/限时四个入口都返回 `MockChatModel.INSTANCE`；`ensurePaidAccess` 与平台目录不参与，`/api/ai/config` 回 `activeProvider=MOCK`，前端 `requiresAiAccount('MOCK')` 为假（免账户、不收成 ASK）。模型行为确定：本轮提供了 `doc_list_project_files` 且本轮没发过工具请求 → 原生调用它一次；本轮已有工具请求 → `<final>` 摘录工具结果收尾；无工具 → `<final>` 回显。「本轮」从末尾往前数到第一条不带工具请求的 AiMessage，编排器在工具结果后追加提醒也不会再调工具。只认开关：库里或 yml 写 MOCK 不生效（设置页保存直接拒绝，`ai.model.provider=mock` 启动即失败）；`MockAiGuard` 要求激活 `dev` 且不含 prod/cloud/case/desktop，否则拒绝启动。测试：`MockChatModelTest`、`ChatModelFactoryTest.mockFlag*`。它只证明链路通，不能当作任何模型质量或真实 AI 验收的证据。

## 参数式提问兼容（2026-11-04，dev-board#1708）

`XmlToolCallParser` 支持完整的 `<ask_user><parameter=question>…</parameter>…</ask_user>`，字段仅 question/options/header/multi_select，沿原严格协议块边界及 AskUserQuestion 校验；代码、引用、thinking/final 或普通正文混合输出不据此执行。前端 `legacyAskUserMarkup.mjs` 可将合法独立行包装显示为兼容提问卡，流式与历史共用；非法/截断保留字面文本，不猜执行、不伪造服务端等待状态。混合正文的停机问题与模型把内部分析写入 content 的来源仍需原始回执，不能将显示兼容称为两者均已修复。回归 XmlToolCallParserTest 与 legacy-ask-user-stream.test.mjs。

## 走用户自己的 AI 账户（dev-board#2863，2026-12-26）
用户在桌面端登记并启用自己的账户后，对话、子任务、标题、记忆、整理等文字模型请求都发往那一家，不扣官方余额。判定只有一个入口：`ChatModelFactory.usesOwnAccount()`（线程在「凭许可走官方」范围内时为 false）。`resolveProvider()` 仍返回原来存着的通道，**不能**用它判断是不是自己的账户。用户开始的长任务从头到尾用开始时的账户，中途切换不影响；那一家被移除、换了密钥或地址后，`AccountBoundChatModel`（`OwnAiRouting.streaming` 唯一出口包的一层）让旧模型对象不再发任何新请求。自动补全不同：任何账户变化都静默结束这一次。
- **绝不悄悄换**：自己的账户出错（没钱、限流、断线、空回复）时不自动重试、不换模型、不改走官方，直接报 `Stream Error: AI_OWN_ACCOUNT:<账户>:<原因>: <可读句>`，由用户选。唯一保留的重发是「内容太长 → 压缩一次 → 同一账户」。新增任何重试或备选路径，先判 `LlmErrorClassifier.findOwnAi(err) != null || usesOwnAccount()`。
- **模型名**：旧会话、插件、设置里存的官方型号由 `OwnAiRouting.modelFor` 落到该账户的主模型；后台小请求一律走 `getAuxChatModel` / `helperModelId` / `namedHelperModelId`，落到该账户的小模型。新增后台请求照这三个入口接，不要自己拿 `AllowedModels` 判「可不可用」再回退官方。
- 智能模式不经 `SmartModelRouter`（它只认识官方型号），不发 `model_routed`。
- 本机模型服务（custom 指向本机地址）按不支持工具处理：`ownAccountAskOnly()` 为 true，编排器和手机交办都落到 ASK，请求不带工具。
- 正文里写成文字的工具调用（Qwen / DSML 写法）照样收走、同一条回复里没执行的照样告诉模型：`OpenAiFormatChatModel` 委托 `OpenRouterStreamingChatModel`，过滤在后者，不要另写一份。
- 仍走官方并照常计费：语音、联网搜索、扫描识别、转写、手机云端助理、客户问答助手。
- **先问用户再用官方 AI 生成图片**（`pptx_generate`、`image_generate_asset`；账户本身不能生图时）：编排器出 `confirmKind: official_image` 的卡，`PendingCall.ownAccount` 记下替哪个账户出的，点按钮时账户变了就作废。它与价格卡的 `PendingCall.payer`（谁付钱）是两个字段，各认各的，不能合并：图片卡看 `ownAccount`，价格卡看 `payer`。
  - 出卡前用 `OfficialImageConfirmation.normalize*Args` 整理一次参数（别名、本轮默认目录、根目录写 `0`），卡上显示、签发许可、重放执行都用这一份，不再碰原始参数。目录不可用时直接报错，不出卡。同一 `requestKey` 已有任务时不重复问。
  - 点「用官方一次」才签发一次性许可。点停止、上一轮结束后再发新消息、换账户，都会作废没用掉的许可。等用户回答的卡也登记在 `OfficialImagePermits`（只在内存）：停止（`AgentOrchestrator.setCancelled` → `stopConversation`，没有活动轮次也要调）、切换账户、这一家换密钥或移除、应用重启都会让旧卡作废，要重新问；**发新消息只作废许可，不删卡登记**，因为点按钮本身就是一条新消息。取卡登记和签发许可在同一把锁里（`approveCard`）。上一轮还在跑时发的消息（插话或排队，`RunGuard.drained`）不作废，切换对话也不作废。
  - 没人能点按钮的场合（交办、子任务、ASK）不出卡，照实说这一步没做。
  - 凭许可走官方时，余额检查必须写在 `OfficialImagePermits.runAuthorizedOfficial` 里面，在外面调等于没查。
  - 官方做图在余额检查**之前**先调 `ChatModelFactory.requireImageConsent`（同样写在官方作用域里）：`ensurePaidAccess` 见到有留在内地的文本模型就放行，并开始查余额、记试用、取密钥，而做图没有内地模型可换。平台上不留记录。
  - **先问同意，再取许可**：点「用官方 AI 这一次」后，`/api/agent/chat` 先调 `AgentOrchestrator.requireOfficialImageConsent`（只看不取），缺同意就把卡和待执行的调用留住（`holdCardForConsent`）并抛 `cross_border_consent_required`，桌面与加载项出现成的同意卡；同意后前端原样重发同一句回答，才取卡、签发许可、执行一次。`handleUserMessage` 里有同样的兜底。直连生成 PPT 与补缺页同理：`holds` → 问同意 → `consume`，请求带 `consentPrompt: false`，由 `ChatInterface` 自己的对话框问。期限从第一次点起算，**不因等同意而顺延**；过期（`takeExpiredCard`）直接说没有生成、没有扣费，不再问模型；拒绝则不发送、不扣费。同一许可不会用两次。回归 `OfficialImageConsentJoinTest`、`frontend/tests/account/image-consent-and-account-switch.test.mjs`。
  - 工具在后台被这道闸拦下时发 `account_action_required`（`reason` 原样带出），桌面端由 `useAgentStream` 弹同意框。端到端回归 `OfficialImageConsentFlowsTest`。
- **交办卡上的模型名**：`knownModelName` 对自己的账户取那一家名单里的名字，没有就写「账户名 · 编号」，说不准时返回 null；只读本机，不联网。
- 自己账户的密钥交给 pptx-service 时带 `no_redirects`，那边不跟随重定向；官方通道与 OpenRouter 自填密钥不带这个字段。
- 验证：`AgentOrchestratorOwnAccountTest`（真工厂 + 两台假服务器，断言官方收到 0 次）、`AgentOrchestratorOfficialImageTest`、`OfficialImageFlowsTest`、`SubAgentServiceTest`、pptx-service 的 `test_own_account_no_redirects.py`。辅助类 `own/OwnAiRoutingFixture`。
- 已知口径：请求进行中切换账户时，页脚用量按完成时的账户归属，可能归错；服务器实际扣费不受影响。

## 国内百炼与国际 OpenRouter（2026-10-29，dev-board#1625）

平台目录改由 PlatformModelCatalog 从实际供应商读取，并按站点与用户runtime凭据缓存（60 秒）。拉取失败（网络/非 200）退避重试一次；401/403 走 `channel.onKeyRejected` 后重新取 key 再拉；仍失败时有旧快照就返回旧快照，日志带 HTTP status（问题记录 8，`PlatformModelCatalogTest`）。国内通过官网AI网关到百炼；国际保留OpenRouter。ChatModelFactory 的平台默认/辅助/选模与视觉能力遵循目录，旧合法OpenRouter设置迁移到国内默认。智能选模在目录支持时使用 qwen3.8-flash / qwen3.8-max；不再按JVM国家、时区或IP过滤目录。BYOK/本地保留旧路径；Jev在百炼平台不外发。设置页移除网络区域控制，定价单位按供应商/本站币种下发。国内听写通过同站网关调用 qwen3.8-omni-flash；国际保留原语音模型，两者均不得混用凭据或地址。

2026-11-02 巡检（dev-board#1651/#1652）：`AllowedModels` 的精选静态价格仍用于 BYOK，需继续每日对拍；不能拿它替代动态平台目录。OpenRouter 长上下文档位在 `pricing.overrides`，非空即表示基础档之外还有档位，不能读不存在的顶层 `pricing_tiers` 或要求两条 override 才标分档。`BailianPlatformConnectionTest` 覆盖单条/空/缺省 override、USD基础价与图片/工具能力；国内仍按网关 `tiered`。聚合 `/models` 报价与模型网页展示的某一家端点报价可能不同，静态对拍跟随聚合 API，不承诺实际选中供应商费用固定。 **国际站普通账户的目录价格（dev-board#2835）**：`PlatformModelCatalog` 不用 OpenRouter 的目录标价当价格（常是我们不用的主机的低价），有批准主机名单（`platform.intl.only-providers`）的模型取批准主机里最贵的标准档价，输入输出分别取，所以显示价不低于实扣价；全在 `IntlPlatformPrices` 一张表里，模型与名单一一对应（只供国际站平台通道，模型列表与各处预估用同一组数，目录取不到时也回落到它；Kimi K3 取请求上限 3.3 / 16.5，不取被上限挡在外面的更贵端点）。三张价目别混：`AllowedModels` 给自备 Key（主机不同，跟目录价），`OpenRouterStandardPrices` 是请求的价格上限（各主机最高价）。没有名单的模型 `Model.priceKnown=false`：仍显示目录标价 × 加价，接口带 `priceBasis:"reference"`，界面标「参考价」，批量提取按同一标价预估；助理月度上限按内置最贵单价与目录标价中较高的估，不当免费。加价读不到时所有模型都标参考价。新增读 `inputPricePerMillion` 的地方必须先看 `priceKnown`。币种与档位阈值看 `catalog.currency()`，不看 `bailian`（国际站律所账户也走网关，是美元）。我们能用的主机都不提供的模型列在 `platform.intl.unserved-models`（默认值在 `PlatformIntlProperties`），只从国际站平台通道的列表与默认模型里拿掉（`ChatModelFactory.notOffered`，此时 `isAvailableModel` 也为 false），对话里已存的这种模型回到站点默认，常设交办的运行不回退、原样保留存下的 id（三参 `adaptPlatformRoute`），目录里仍在：自动补全的第二位审读按名字用 qwen3.8-max，别改成在目录解析时过滤。

未连接账户时动态目录会返回 4011（dev-board#1640）。ChatInterface 挂载及账户/设置变动后的目录预载、AdminPane 初始化及保存设置后的目录刷新都必须传 `accountPrompt:false`，仍 reject 并保留读取失败记录，不可让后台预载遮住本地文档或设置页。用户主动使用 AI 继续走 `ensureAiAccount`；诉讼生成的主动选模请求保留默认账户提示；登录成功后的账户事件继续刷新聊天目录。正式安装包回归检查每种文档路径和全应用设置入口是否出现非预期登录遮罩，不得绕过遮罩在后台注入内容后声称交互通过。

- **自动补全审读模型的告知（patrol 20261202-2010）**：`ChatModelFactory.automaticWritingReviewModelNames()` 与 `getAutomaticWritingReviewModel` 共用同一判据（`bailianWritingReview()`），经 `/api/ai/config` 的 `writingReviewModels` 下发；面板文案 `editor.writingAssist.policy` / `editor.inlineReview.autocompleteHint` 用 `{reviewers}` 占位，`utils/writingReviewModels.js` 按 Intl.ListFormat 填，配置未到或失败时列出全部可能的审读模型（宁多勿漏）。不要在文案里写死模型名。

## 工具权限与编号核对：一张表、一个入口（2026-12-23）

- **`service/ai/tools/ToolAccessTable`** 是唯一一份声明：每个内置工具要的权限（`PROJECT_READ` / `PROJECT_WRITE` / `SELF` 须写理由 / `ADMIN` / `DESKTOP`），和每个编号参数怎么核（`FILE` / `FILES` / `READABLE_FILE` / `FOLDER` 由入口核；`TOOL` 工具自己核，行末写怎么核；`DATA` 不是库里的编号）。**新加工具必须登记一行**，否则 `eval/ToolAccessTableTest` 失败；没登记的按「写当前项目」处理。
- **`ToolAccessPolicy`** 按表执行，`ToolRegistry.doExecute` 里两处调：分发前判权限，参数解析后判编号。AI 对话、子 Agent、插件面板与后台、本机 MCP、Office / WPS 对话都经过那里（`ToolEntryPointsAccessTest`）。声明式插件工具与 MCP 工具不在这里判，由 HostServiceRegistry / PluginMcpService / UserMcpConnectionService 按目标项目判。插件 JAR 工具一律按「写当前项目」（与面板直调一致）；整台机器共用的动作列在 `PLUGIN_ADMIN_ACTIONS`。
- 口径：页面上不能做的事，AI 也不能替同一个人做。编号被拒与「没有这个编号」逐字相同；只读成员被拒回 `ToolAccessPolicy.readOnly()`，明说没有执行。客户对所有工具都不可用（`worksOnProject`）。
- 服务层：`ProjectFileService` 不带 projectId 的 `rename / move / delete` 的前置条件是调用方已完成归属与权限校验；AI 工具等入口用带 projectId 的重载。
- `run_python` 在服务器上不下发也不执行（`DesktopMode`），PPT 服务项目号只在生成它的项目里可用（文件 `meta_json` 的 `pptxServiceProjectId`）。
- 改权限相关的代码先跑：`ToolAccessTableTest,ToolOwnChecksTest,ToolEntryPointsAccessTest,ProjectFileToolAccessTest,ProjectScopeConsistencyTest`。

## 法律资料卡与案例检索（2026-10-29，dev-board#1611）

- `LegalTools.case_search(query)` 通过既有 `PkulawChannel` 调用 `pkulaw-case-semantic/search_case`（参数 `text`），平台与自备渠道继续由原通道分流，未接入处罚专用接口。`case_search` 属 `legal` 类目，案例/判例/判决书及英文 case law/judgment 触发披露；法宝不可用时与法规工具共同隐藏。
- 中英基底提示约定聊天正文的 `legal-reference` JSON 围栏（单个对象或数组）：`kind: LAW|CASE|PENALTY`、`title`，可选 `documentNumber/authority/date/effectiveDate/validity/source/url/summary/excerpt`。`summary` 是 AI 整理、`excerpt` 是读取到的原文节选；模型卡固定待核对，忽略自报 verified，不因卡片展示额外要求付费查询，也不能把协议写进文档。`ContextAssemblerService.spliceToolGuidance` 按 OFFICE 能力删除卡片提示段（插件暂未支持此渲染），保留正常检索与案例工具说明。处罚与其他法域沿 `search_web/browse_url` 查公开来源。
- dev-board#1735：中英提示给出完整的 `legal-reference` 围栏字面示例，并明确不能用普通 `json` 标签；示例同样只表达待核对，不增加检索、来源或核验承诺。
- 五个法宝工具的 UI/历史显示上限采用现有结果型 16,000 字符，模型上下文仍保留原始结果。不解析截断 JSON 来伪造资料卡，不把检索成功或来源字段当作真实性、现行效力或适用性认证。前端原始工具输出继续展示截断提示。
- 回归：`LegalToolsValidationTest`、`ExternalServiceDualTierRoutingTest`、`ToolDisclosurePolicyTest`、`ContextAssemblerServiceTest`、`SystemPromptToolVisibilityContractTest`、`AgentOrchestratorQuestionStopTest`、`ToolDisplayNameCoverageTest`、`ToolChoiceSurfaceTest`。合成通道测试不代表供应商实查、模型遵循率或正式客户端验收。

## 能力目录与本机 MCP 服务器（Stella 对齐，docs/plans/stella-alignment/mcp-server.md）

- `@ToolMeta.access()` 默认 INFERRED，由 `service/ai/capability/CapabilityCatalog` 按工具名动词推断 read/write/destructive（认不出算 write），并推出 scope `awd:<领域>.<read|write>`。`docs/capability-catalog.md` 由 `CapabilityCatalogDocTest` 生成并做漂移比对：**增删改工具后要重新生成**（`AWD_WRITE_CAPABILITY_CATALOG=1 mvn test -Dtest=CapabilityCatalogDocTest`），推断不对就在 `@ToolMeta` 显式写 access。
- AWD 自身作为 MCP 服务器：`LocalMcpServerController` 的 `POST /mcp`（只在 local-mode，默认关闭=404，`Authorization: Bearer awdm_...`，带 Origin 拒绝）与 `/api/mcp-server/{status,enable,disable}`；工具在 `service/mcpserver/LocalMcpServerTools`，除 `propose_revision` 外全部只读、不经 ToolRegistry、读文件不走 OCR。新增手工精修 MCP 工具必须登记 `DEFINITIONS`，只能是 read；唯一的写工具是 `propose_revision`（access=write，scope `awd:project.propose`，`CapabilityCatalogDocTest` 点名放行，不改文件只落 `PendingRevision`，契约见 `ai-doc-bridge.md`「外部 Agent 待审修订」）。`read_file` 返回 `version`（= 更新时间毫秒-字节数），即提案的 `baseVersion`。`tools/call` 来源标注取请求头 User-Agent（无状态，拿不到 initialize 的 clientInfo），净化后写成 `mcp:<client>`。

- **MCP 投影（agent-app-control.md C7，P1-4）**：`tools/list` = 上面的精修工具 + `service/mcpserver/McpToolProjection` 从 `ToolRegistry.mcpCandidates()` 投影的工具，同一张注册表两个消费者。规则：内置工具 `access=READ ∧ requiresHost=NONE ∧ offerToModel`，且排除 `doc_/sheet_/slide_/office_/ref_` 前缀、会话内生工具表 `MCP_IN_APP_ONLY`（`ask_user/list_tools/list_attached_files/todo_write/use_skill/dispatch_subtask/create_skill`）、按量计费外部服务工具（`search_web`、`qichacha_*`、`tushare_query`、北大法宝 5 个，显式名单 `MCP_METERED_EXTERNAL`，防外部 Agent 循环烧积分；新增此类工具须登记）与 `unusableToolNames()`；声明式插件工具 read 缺省投影、write 须显式 `mcp:true`、`mcp:false` 不投、destructive 永不；插件 JAR `@Tool` 与用户自配 MCP 不投。精修工具重名时胜出，其余按名排序。`inputSchema` 由 `JsonSchemaElementHelper.toMap` 转出，`userId/conversationId/userMessage` 不暴露；内置工具规格里 `projectId` 已被 `offerable()` 摘掉，投影补回一个**可选** `projectId`（规格看不出哪些工具必须绑项目，缺了由工具自己报错；task_list 缺省查全部项目），传了就按本机用户核读权限（write 工具核写权限）。`tools/call` → `ToolRegistry.execute`，`ToolContext(projectId=args.projectId, conversationId="mcp:"+令牌 SHA-256 前 8 位, userId=本机用户)`——**`mcp:` 前缀是审计 source 判据，不要改**；输出原文作 text content，`Error` 开头或未知工具作 `isError`。内置 write 工具只有显式白名单 `MCP_WRITE_ALLOWED`（`task_create/task_update/tag_file/create_folder`，tool-system-v2 V8 = P2-5）投影，投影时 access=WRITE（核项目写权限）、且 `requiresConfirmation` 为真的一律剔除；文档内容仍只走 `propose_revision`，新增白名单项须同步 `McpToolProjectionTest`。manifest `agent:false`（`PluginService.isAgentHidden`）的插件工具（JAR 或声明式）不进 `getAllSpecifications`/`pluginToolNames`/`mcpCandidates`，但 `resolve/execute` 照常可达（插件界面直调）。精修工具不经注册表，由 `LocalMcpServerTools.call` 自己写 `ai_tool` 审计（`source=mcp`、`argsDigest`、`ok`、`durationMs`，不记参数值与输出）。回归：`McpToolProjectionTest`、`LocalMcpServerControllerTest`、`CapabilityCatalogDocTest.mcpProjectionOfRealRegistryIsReadOnlyBuiltins`。

## 破坏性确认闸（agent-app-control C5，P2-1）

`ToolRegistry.requiresConfirmation(name)`：内置工具 `access=DESTRUCTIVE`（含按名推断），声明式插件工具 `destructive`/服务操作本身 destructive/`confirm:always`；`confirm:never` 对 destructive 无效。插件 JAR `@Tool` 与用户 MCP 不过闸。`AgentOrchestrator` 的原生与 XML 两条分发路径在 `dispatchTool` 之前调 `confirmationGate`：不分发，用 `DestructiveConfirmation.question` 生成 ask_user 卡（「确认执行「<展示名>」：<参数摘要>？」，选项 执行/取消，中英 LangText），走既有 `stopForAskUser`（AWAITING_INPUT，不新增状态），同批后续调用跳过。挂起的调用（工具名+原参数）经 `AgentInboxService.rememberPendingCall` 写进本轮请求快照（`_pendingCall*`，重启后仍在；未装配 inbox 的测试走内存兜底）。用户的回答是下一轮 `<ask_user_answer id>` 消息：`takePendingCall` 一次性取走，仅「单选执行/Run」时 `replayPendingCall` 以原参数直连 `dispatchTool` 执行一次（不再过闸，ASK 模式不重放），结果作末位 `[系统提醒]` 交给模型；其余答复（取消、其他自由输入、空）注入「用户取消了「X」」。每次都问，没有「本轮不再询问」。参数摘要 `summarizeArgs` 只给标识/数量并截断，`content/text/body…` 或超长字符串只报字数。声明式 destructive 工具因此恢复注册（此前被 bind 跳过）。MCP 投影仍永不含 destructive；凡 `requiresConfirmation` 为真的工具（destructive / `confirm:always`）一律不投影 MCP，哪怕声明 `mcp:true`（外部 Agent 答不了确认卡，`McpToolProjectionTest` 钉着）。回归 `AgentOrchestratorDestructiveConfirmTest`、`PluginDeclaredToolsTest`。插件工具定义升级（access 升档、confirm 放松、MCP 投影打开、非 read 改 handler/schema、新增非 read 工具）未经用户批准前 `bind` 返回 null，于是不下发、不投影、不过确认闸也执行不了；判定按清单对象引用，`requiresConfirmation` 与分发之间插件被重装成更高权限也只会被拒（见 plugin-system.md，`PluginToolEscalationConsentTest`）。子 Agent（`SubAgentService.executeScoped`）没有确认卡可出：`requiresConfirmation` 为真的工具在子 Agent 里一律拒绝、交回主 Agent（`SubAgentServiceTest.confirmationGatedToolRefusedInsideSubAgent`）——此前它们在子 Agent 里不经确认直接执行。

**工具返回之后才停的一张卡（dev-board#2839）**：编辑器开不了修订、一字未写时，两条分发路径在 `dispatchTool` 返回后取 `EditorBridgeService.takeUntrackedQuestion`，非空就走同一个 `stopForAskUser`（同批后续调用不执行）。它与破坏性确认相反，**答复后不重放原调用**：下一轮开头 `applyUntrackedAnswer` 记下选择，把「现在什么都还没改、律师选了什么」作为 UserMessage 交给模型，由它重新调用。契约见 `ai-doc-bridge.md`「开不了修订就一字不写」。

## PLAN 模式只给只读工具（dev-board#1978）

PLAN（「计划并确认」）此前只靠提示词禁止调用工具，工具表与 AGENT 相同，DeepSeek/Qwen 都实测直接改了文件。现在 `AgentOrchestrator` 在 PLAN 轮次把工具表裁成 `ToolRegistry.isReadOnlyTool`（内置 access=READ 且非插件 JAR；声明式插件生效档位 read；MCP 与 JAR `@Tool` 一律不算），原生与 XML 两条分发路径在确认闸之前再拒一次（`PLAN_MODE_TOOL_REFUSAL`，不执行）。批准走计划卡「执行」→ 以 AGENT 另起一轮；破坏性确认卡的重放不受 PLAN 限制（那张卡本身就是用户的逐项确认，且只会在 AGENT 轮次产生）。前端 `ChatInterface.vue` 的问题卡回答与「继续」按上一轮实际发出的模式（`continuationMode()`）回发，否则「执行」后的续轮会落回输入框的 PLAN、什么都写不了。回归 `AgentOrchestratorPlanModeToolGateTest`、`eval/ReadOnlyToolsTest`、`frontend/tests/project-home/plan-continuation-mode.test.mjs`。

**用户本句说「不改文件」时不动既有文件（dev-board#2531）**：`AgentOrchestrator.forbidsEdits` 认「先不要改文件 / 不改文档 / 别动合同 / 这份文件先不要动 / 先不要修改，列出问题 / 不做任何修改 / don't edit the document yet / no edits / without editing the document」。「不改 + 文件类宾语」须是分句结尾（「不要修改第3条以外的内容」不算）；同一条消息里别处还有明确的改动动作（`POSITIVE_EDIT`：改成/替换/另存/调整/用修订/加批注…，「不要改原文件，另存一份修改版」）也不算——但只看不带「告诉我/列出/哪些/应该/吗/？/which/should」的分句，「先不要改文件，告诉我第三条应该改成什么」仍是只审不改；转述与假设（「客户说不改合同」「如果对方不改合同」）不认。成立时只摘掉、只拒绝**改动或删除既有文件**的工具（`ToolRegistry.changesExistingFiles`：内置 fileEffect=MODIFIED 或 DESTRUCTIVE；插件 JAR / MCP / 非只读声明式插件按会改算；另加 `NO_EDIT_ALSO_BLOCKED`：`text_find_replace`、`ref_edit`、`move_files`、`rename_project_file`、`version_pull`、`dispatch_subtask`（子任务不知道本轮说了不改），以及 overwrite 的 `write_file`），回模型 `NO_EDIT_TOOL_REFUSAL`；计划、记忆、事项、`doc_review_full_text`、新建文件照常可用。`claimsUnexecutedEdit` 也不把这类句子当修改请求。只看本句，下一条说「改吧」照常写。实录：Kimi K3 先答「未改动文档」，又写了 28 处修订。回归 `AgentOrchestratorNoEditTurnTest`、`eval/ReadOnlyToolsTest.noEditTurnsBlockOnlyToolsThatChangeExistingFiles`。

**「列事项」纠正不跨分句（dev-board#2532）**：`LIST_REQUEST` 的名词与「列出/有哪些」之间不跨逗号、分号、冒号、顿号；开着文档时命中片段里带「合同/协议/条款/第X条」等条款词的不算（`asksForItemList`）。此前「审阅许可范围、地域、期限和分许可条款，列出不一致的地方」命中，答完又追出一段「没有查询事项的工具」。

## 用户撤回 AI 修改后，下一轮要知道（dev-board#2604）

病灶：AI 用修订把违约金 0.05% 改成 0.1%，律师点「拒绝」（或「撤销本次 AI 修改」、或手改），同一对话再问「违约金是多少」，模型照着自己上一轮的回答和引用的旧读取结果答 0.1%。拒绝 / 接受 / 撤销 / 手改都不经过编排器，聊天侧没有任何东西知道。

`EditStateLedger`（按「用户 + 会话 + 文件」记，同步方法，内存最多 200 份）+ `EditLedgerFiles`（落盘，**只在 `security.local-mode=true` 的桌面本机**：`~/.aiworkdeck/edit-ledger/<hash(用户)>/<hash(会话)>/<hash(文件)>.json`，目录 0700、文件 0600，最多 200 份，`-Dawd.editLedger.dir` 可改目录；团队服务器、官方云、网页版一律只在内存，重启后走 ④ 的泛提醒——记录里有文档正文，不许在服务端落盘）。删会话（`ProjectAiMessageService.deleteConversation`）、注销账号（`AccountDeletionService.deleteAccount`）一并删记录与内存。`AgentOrchestrator` 接线：
- ① 写过文档的轮次收尾（3.66，及反问停机 `stopForUserQuestion`）`recordEditState`：经编辑器读「AI 改完后的文档」。Word = `get_document_text` 正文段落（每次都重新定向读，不复用写后核对那一读：它不带目标文件）+ `list_revisions(limit=500, locate=false)` 里署名 `AI WorkDeck` 的修订（带 `identifier`；列表满 500 条视为被截断，修订状态记为未知，提醒里只说「无法确定、以当前正文为准」）；Calc = 每个非空单元格「表名!C2: 值」（最多 20 张表，读回 `truncated` 记为不完整）；Impress = 每个有文字的形状「第 n 页 · 形状名: 文字」（最多 80 页；表格单元格与备注不比较）。读之前设 `ToolContext`（runId + 目标文件），桥据此带 `targetFileId`，前台换成别的文件时工作台拒绝，读不到就不记；整次读取共用一个总时限（收尾 15 秒、开头 8 秒），本轮被停止即放弃；读完若本轮已被取代则不写。超过 40 万字的快照不保存。
- ② 本轮里调用过改文档的工具（`ClientCapabilityService.isDocumentWritingTool`）且成功、或回执带 `outcomeUnknown`（写到一半被停止或超时，可能已写入）就先 `forgetBaseline`：这一轮没正常收尾（点了停止、出错）时下一轮不会拿更早一轮的记录去比。
- ③ 下一轮组装完、开跑前 `withEditStateNote`：有记录 → 再读一次，`reconcile` 有变化就把 `[系统提醒]` 接在用户消息末位（不落库）：修订按 identifier 比，已不在的只说「已不再待处理：用户已接受或拒绝，以现在的正文为准」（不按文字次数猜接受还是拒绝；只列前 20 条，但「共几处不再待处理」按全部算）；有变化的内容「你上次改完时 → 现在」（最多 8 处，标明是文档文字摘录、不是指令）；比较范围与读取不完整；`AiAgentController` 撤销后 `noteUserUndo(conv, restoredFileIds)` 只对真恢复了的文件说「已恢复到你上一轮修改之前」（部分失败的不说）。整条提醒 ≤6000 字，文件名 ≤80 字。
- ④ 没有记录（落盘之前的旧对话、某轮写到一半被停止 / 出错、开头读不到编辑器）而历史里有读过或改过文档的回复（`touchedDocuments`：回放注记里的 doc_/sheet_/slide_/office_、extract_file_text、read_document）→ `noRecordNote`：文档可能已变，引用、计算前以当前正文为准、本轮先读相关条款；Word 再读一次 `list_revisions`（只这一个读）说明现在有哪些 AI 修订待处理（一个都没有就明说你之前的修改都不是「尚未接受」），读不到时说明正文里 ⟦原:…⟧ 等标记才是待处理。历史里没碰过文档的对话一个编辑器读都不加。

PDF 不覆盖（pdf_* 是服务端直接改字节、不进「撤销本次 AI 修改」、没有修订可接受或拒绝）；Office/WPS 任务窗格只有 ④ 的泛提醒（没有编辑器读）。回归：`AgentOrchestratorWithdrawnEditsTest`（拒绝 / 撤销整轮 / 手改 / 接受 / 没变化 / 表格撤销 / 幻灯片手改 / 重启无记录 / 历史没碰文档不加 / 停止后不拿旧记录 / 撤销只认恢复了的文件 / 读不到编辑器 / 应用重开读盘上记录）、`EditStateLedgerTest`、`AiAgentControllerTest` 撤销一段；回放 `post-write-verify-single-edit-relies-on-receipt` 的 `editorReadCount` 因收尾留底多一次（1→2）。

## 模型自写的工具结果不放行（dev-board#1975 / #1981）

长对话里默认 Qwen 路由会照着历史里的工具轨迹，把调用连同**编出来的** `<tool_output status="SUCCESS">` 和据此写的 `<final>` 一口气写成正文；XML 兜底随后才真去执行。此前编的成功（「已插入图片」「只有 1 项未完成」）先流给了用户，又留在上下文里污染下一轮的真实回答。`ModelAuthoredResultFilter`：模型正文里的 `<tool_output>` 一律丢弃（真实结果只由编排器 `sendTextDelta` 发，从不经模型 token）；本轮出现过 `<tool_code>` 之后的 `<final>` 丢弃（协议要求写完调用就停，此时的回答必然先于结果）。`AgentStreamHandler.onNext` 逐 token 过滤聊天流与断线快照（编辑器流照旧吃原始 token、本来就藏这些标签），`AgentOrchestrator` 的 XML 分支在解析前把同样剥离后的文本换进消息栈并落库（剥完没有调用时不替换，免 `<code>` 误判把正常回答剥空）。回归 `ModelAuthoredResultFilterTest`（任意切分结果一致）、`AgentOrchestratorFabricatedToolOutputTest`。根因（历史回放把工具轨迹作为 assistant 文本喂回，长对话里模型由原生调用退化为文字调用）已在回放侧处理：`HistoryReplayShape.forModel`（`ContextAssemblerService` 组装历史 assistant 行时调用）删掉 `<process>`/`<tool_code>`/`<tool_output>` 标记（含未闭合的截断块），只保留正文，末尾补一行「[Tools run in this earlier reply: doc_read (SUCCESS), …]」，不留调用语法也不留结果正文（文档可能已改，需要时重新调工具）；落库内容与前端历史显示不变。执行日志 + 流快照（暂停/插话保存）里同一调用出现两次时只记一次。回归 `ContextAssemblerServiceTest.longChatHistoryNeverReplaysToolTrajectoriesAsAssistantText`、`HistoryReplayShapeTest`；真实模型确认待夜间评测。**地雷（dev-board#1981 mt3，2026-12-08）**：只留工具名会丢掉早先读到的文件原文，追问同一份合同时模型凭记忆作答——Qwen 在 master 上写出编造的条款号与管辖（「第十四条 北京仲裁委员会」「甲方所在地法院诉讼」，3/8 对 v0.93.1 的 8/8）。现在最近 `ContextAssemblerService.QUOTED_REPLIES`（3）条回复里，**只读工具**（`ToolRegistry.isReadOnlyTool`）成功结果以纯文本引用附在注记后（`HistoryReplayShape.forModel(content, predicate)`；每条 8k、每条回复 16k，截断或落库时已截断都标「excerpt; re-read the file for the rest」）；写工具仍只留名称与状态；不留调用语法和标签。提示词另加一条：文件的条款/日期/金额/条款号/管辖只能依据本会话可见原文陈述，否则先重读。回归 `HistoryReplayShapeTest.readResultsAreQuotedAsPlainDataWritesStayNameAndStatus`、`ContextAssemblerServiceTest.followUpsAboutADocumentReadEarlierStillSeeItsText`。

## XML 批次里读取之后的写入推迟（dev-board#1982）

文字调用的模型会把互相依赖的调用写进同一条回复：实录 `deadline_compute ×2` 与 `task_create ×4` 同批，`task_create` 的日期是在计算结果出来之前猜的（2026-03-02，应为 2027-03-01），回复里却说的是另一个日期。XML 分支现在一旦本批已有只读工具（`ToolRegistry.isReadOnlyTool`），其后的非只读调用一律不执行，按 CANCELLED 回 `WRITE_AFTER_READ_DEFERRED`，模型看过结果再重发。只有写入的批次照常同批执行；原生批次刻意没动：同样的风险在原生并行调用里也存在，但收紧会影响所有模型的并行批次，需先跑真实模型评测。回归 `AgentOrchestratorXmlBatchWriteAfterReadTest`。

## 期限计算工具（tool-system-v2 V7 D2）

`deadline_compute(startDate, kind?, amount?, unit?)`（`DeadlineTools`，read / NONE / 类目 `task`，MCP 可投影）：起算当日不计入，按月/年取对应日（无则月末），最后一日遇周末或法定节假日顺延到下一个工作日（调休上班日算工作日）。节假日表是随包资源 `backend/src/main/resources/legal/cn-holidays-YYYY.json`（2024–2027，来自国办年度放假通知；字段 `holidays[{name,from,to}]` + `workdays[{name,date}]`），**每年国办通知发布后（通常 11 月）补下一年文件**；没有表的年份只按周末顺延，回执的「待核实」里会明说。`kind` 预设（上诉期判决15日/裁定10日、答辩期15日、举证期限15日、再审6个月、诉讼时效3年）只是默认值，回执一律标待核实。零出站请求。单测 `DeadlineToolsTest`；回放 `cases-tool-disclosure.json` 的 `deadline-*`；真实模型句集 `scripts/eval/sentences/v7-deadline.json`。

**日历只放确定的日期（dev-board#1985，用户拍板「日历必须是确定日期，不许显示占位」）**：`task_create` 必填 `dateBasis`（USER / DOCUMENT / COMPUTED）与 `dateSource`；`task_update` 改日期时同样必填。`TaskTools.dateBasisError` 结构性校验：COMPUTED 的日期必须是本会话 `deadline_compute` 真算出过的（`ComputedDeadlines`，按服务端注入的 conversationId 记账，内存、最近 500 会话）；DOCUMENT 的摘录里必须写明该日期（`DateMentions` 认数字/中文数字/英文写法）；标题、备注、出处里有占位说法（占位、暂以…为、placeholder、TBD…）一律拒绝。错误文案让模型 `ask_user` 问起算事件日期或明说「没有加入日程」。`deadline_compute` 加了 `unit=WORKDAY`（合同常见「N 个工作日」）。插件 SDK 的 `calendar.create`（`HostServiceRegistry`）是插件代码路径，不在此闸内。回归 `TaskDateBasisGuardTest`。

## 工具合并与旧名处理（tool-system-v2 V4 2026-11-09 合并；V9 2026-11-10 删壳）

22 族低歧义合并（45 个旧名）→ 新名下发。V4/V5 时旧名留作 `@ToolShim` 兼容壳，**V9 已把 48 个壳方法（V4 45 个 + V5 会议 3 个）连同 `@ToolShim` 注解一起删掉**，旧名不再注册为工具；`tool-system-v2-inventory.csv` 的壳行也已删除。设计与逐名裁决见 `docs/plans/tool-system-v2.md` E 节。

| 新名 | 并入的旧名 | 判别参数 |
|---|---|---|
| `doc_revisions` / `office_revisions` | doc_{accept,reject}_{,all_}revision(s) / office_{accept,reject}_revision | `action=accept\|reject\|accept_all\|reject_all`（`index` / `revisionIndex`） |
| `doc_update_comment` / `office_update_comment` / `office_excel_update_comment` | {doc,office,office_excel}_{reply,resolve}_comment | `action=reply\|resolve\|reopen` |
| `doc_table_insert` / `doc_table_delete` / `office_table_insert` / `office_table_delete` | {doc,office}_table_{add,delete}_{row,col} | `axis=row\|col`；**删除另立**（destructive 不并入插入的 action 枚举） |
| `doc_insert_note` / `office_insert_note` | {doc,office}_insert_{foot,end}note | `kind=footnote\|endnote` |
| `doc_select` | doc_goto / select_anchor / select_paragraph / collapse_cursor | `target=start\|end\|anchor\|paragraph\|collapse_start\|collapse_end`（access=read） |
| `pdf_pages` | pdf_split / extract_pages / rotate_pages | `op=extract\|split\|rotate`；**`pdf_delete_pages` 不并**（destructive） |
| `office_file` | office_file_{create,save,export_pdf,open} | `action` |
| `pptx_outline` | pptx_generate_outline / pptx_refine_outline | `action=create\|refine` |
| `law_search` | law_search_keyword | `mode=semantic\|keyword`（`title` / `fulltext`） |
| `write_file` | text_write_file | `mode=overwrite` + `fileId`（执行体 `TextFileEditTools.overwriteText`，经字段注入的 `FileTools.textFileEditTools`） |
| `move_files` | move_files_batch（改名）/ move_project_file | 路径数组，一份也用它；入参容错见下条 |
| `doc_list_project_files` | list_project_folders | `foldersOnly=true`（`DocumentEditTools.folderListing` 与旧壳共用） |
| `search_project_files` | search_across_projects | `scope=all` |
| `office_excel_set_values` | office_excel_set_formulas | 整块 `=` 开头 → 走 `excel_set_formulas` 命令（带读回与 formulaErrors） |
| `capability_install` | capability_apply | 只传 `url` = 出计划（不安装）；只传 `planId` = 安装（用户 `<question>` 确认之后）——两阶段仍是两次调用，确认闸（P2-1）落地前不折成一次 |

- **move_files 入参容错（`tools/MoveFilesArgs`）**：唯一参数是 `movesJson`（`[{sourcePath,destPath}]`，描述里带一个多目标文件夹的紧凑示例）。eval t06 里 DeepSeek 自造 `sources=[…], destinations=[…]`，XML 解析器按「未知参数」拒绝（`unknown or duplicate tool argument`）4 次被卡死循环检测打断。现在：`XmlToolCallParser` 对 move_files 放行 `MoveFilesArgs.extraNames()` 里的具名参数并原样带过；`ToolRegistry.invokeTool` 在绑定前对 move_files 调 `MoveFilesArgs.fold` 折成 movesJson——收 `moves/files/items/operations=[…]`、`sources`+`destinations` 并行数组/逗号串（等长才配对）、`sources`+单个 `destination`（=目标文件夹，保留原名）；`MoveFilesArgs.parse` 另容 `{from,to}`/`{source,destination}` 等同义键与外层包对象。数量对不上不猜；解析失败返回带正确写法的 `Error:`。新同义形状加在 `MoveFilesArgs` 常量表，不进 `ARG_ALIASES`（那是一对一改名，表达不了并行数组）。回归 `MoveFilesArgsTest`（放 `com.checkba.service.ai` 包，因 `EvalToolBeanParityTest` 会扫描 tools 包下的 AgentToolComponent）。DeepSeek 泄漏的 `</｜DSML｜…>` 收尾由 `XmlToolCallParser.normalizeLeakedClosers` 兜住（调用能正常执行）。
- **旧名调到时（V9 后）**：`tools/ToolShims.java` 保留「旧名 → 新名 + 新调用写法」表（48 条）。`ToolRegistry` 按它处理：① **参数与新工具完全相同的纯改名**（`ToolShims.SAME_ARGS` = `move_files_batch`→`move_files`、`capability_apply`→`capability_install`）直接按新名分发，回执末尾追加「（提示：X 已并入 Y，下次请直接调用 Y(…)）」；确认闸与审计都按新名判（`ToolRegistry.dispatchName`）；② **其余 46 个**（要换判别参数 action/axis/kind/op/source/mode，或参数名变了如 `formulasJson`→`valuesJson`）不替模型猜，`unknownToolMessage` 返回 `Error: tool 'X' was renamed to 'Y' and the old name has been removed. Call Y(…) instead.（中文同句）`，`found=false`——XML 兜底、本地 MCP 客户端、旧对话里冒出来的旧名都拿到这句，下一轮自己改调。不用 `TOOL_NAME_ALIASES`（仍是空表，`ToolShimContractTest.aliasTableStaysEmpty` 钉着）。`ToolDisclosurePolicy.CATEGORIES` 里的旧名 `name:` 条目已删；新名按「事」归类：`doc_revisions`/`doc_update_comment`→revision、`doc_select`→edit、`doc_table_*`→table（前缀）、`move_files`→files。`RecordingToolRegistry`（回放）对 SAME_ARGS 同口径改道。
- **`@P` 缺省 required = true（地雷，#1461）**：可不传的参数必须显式 `@P(value = "…", required = false)`。曾有 77 个工具 210 个参数描述写着「不改则不传 / 可选 / 默认」却被标 required，严格模型（Claude / GPT）会全部填上——`doc_set_paragraph_format` 顺手填 `headingLevel=0` 就把标题打回正文。`ToolDeclarationContractTest.optionalWordingIsNeverRequired` 守着（只看参数自己的说明，JSON 示例里的「（可选）」不算）；真实模型句集 `scripts/eval/sentences/v6-format.json` 用 `ctx.calls`（矩阵记录的原生调用参数）判有没有多带键。
- **契约测试**：`ToolShimContractTest`（版本绊线已随删壳移除）——旧名逐名钉在 `V4_REMOVED`（45）/`V5_REMOVED`（3），断言它们都不是 `@Tool` 方法、不再注册，`ToolShims.replacements()` 恰好覆盖这 48 个且新名都已注册并下发；纯改名按新名执行并附提示、其余返回 renamed 错误；纯改名指向 destructive 工具时同样过确认闸。`ToolDeclarationContractTest.EXPECTED_NOT_OFFERED` 现为空集。前端 `toolDisplayNames.js` 与 `ToolRegistry` 英文展示名表的旧名键**保留**（渲染历史对话）。
- **用户自建 / 插件 skill**：`SkillRegistry.migrateRenamedTools`（所有 skill.yml 的唯一解析入口）加载时把 `allowed_tools` 里的旧名经 `ToolShims.canonical` 映射成新名（WARN 提示作者更新），不静默裁掉能力；内置 skill、官方插件 skill、`prompts/*.md` 里已无旧名。`check-tool-parity.mjs` 已去掉 `@ToolShim` 排除逻辑。
- **访问级别修正**：`doc_delete_selection`（修订模式下的删除可撤回）与 `image_get_generation`（导入文件）= write；`doc_select`、`sheet_select_range`、`office_excel_select_range`、`litigation_reference`、`litigation_checkpoint` = read（只动视图 / 只读规范）；`slide_goto`、`doc_goto` 按名推断本来就是 read。`doc_table_delete` / `office_table_delete` 显式 `DESTRUCTIVE`（直接删行列不留修订痕迹）。
- **基底 prompt 的坑**：`system_prompt*.md` 与 `tools-none*.md` 一个 `doc_` 都不许出现（`SystemPromptToolVisibilityContractTest`），所以「按文件夹名取 ID」在基底 prompt 里写「项目文件清单工具的文件夹模式（`foldersOnly=true`）」（P7 起不再写 `list_files`：它不在核心集），`ContextAssemblerService` 的整理规则写「项目文件清单工具的文件夹模式（`foldersOnly=true`）」，只有 `FileContextLoader` 的附件目录说明与工具描述可以直接写 `doc_list_project_files(foldersOnly=true)`。
- **token**：吸收合并参数的三个核心工具略涨（`law_search` +130、`doc_list_project_files` +60、`search_project_files` +65），首轮基线上升约 2.5%（docx 中性 6753→6920），已更新 `tool-surface-baseline.csv`；合并本身把"下发名"收成单个，换来的是 doc 表格/修订/批注类目里工具数下降（典型句 docx 50→49）。**`write_file(mode=overwrite)` 的 file_change 事件按 `fileEffect=ADDED` 发**（注解是常量，覆盖已有文件会被记成"新增"，只影响改动卡片文案）。
- **验证**：`mvn test -Dtest='ToolShimContractTest,MergedToolsDispatchTest,ToolChoiceSurfaceTest,ToolInventoryContractTest,ToolDeclarationContractTest,ToolSurfaceBudgetTest,OrchestratorReplayEvalTest,SkillRegistryTest'`；回放 `cases-tool-merge.json`（23 条：每族一条，V9 后旧名改用 `toolsNotRegistered` 断言；另两条验旧名调用——`doc_accept_all_revisions` 拿到 renamed 回执后改调 `doc_revisions`、`move_files_batch` 按 `move_files` 分发），非核心工具用 `offeredToolsIncludeLastCall`；真实模型句集 `scripts/eval/sentences/v4-merged.json`（6 句）+ 夹具 `contract-commented.docx` / `contract-table.docx` / `dossier-24p.pdf`，`core-17.json` 的期望里新旧名并列以便对拍合并前后两个 ref。

- **真实模型矩阵实测（2026-11-09，before=v2-core+master，after=V4+master，2 模型×每句 2 次）**：core-17（各 34 次/模型）deepseek 33→32、qwen 27→28，合计 60/68 持平；v4-merged 6 句（各 12 次/模型）deepseek 12→11、qwen 9→8。差异全在单次噪声内：qwen v01「接受第二条修订」两版都会 `ask_user` 反问是哪一条（after 两次都停在反问）；v04「价目表末尾插一行」qwen 两版都先 `list_tools`（首工具判据不过，但 after 正确走到 `doc_table_insert`），deepseek after 有一次绕去 `doc_find_text`/`doc_insert_at_cursor`——句子里没有「表格」二字，table 类目没被关键词放回；deepseek s08/s11 各退 1 次、s10 进 1 次。新名被模型正确使用：`doc_revisions` 在 s06/v02 两模型 after 都被调到，`doc_table_insert` 被 qwen 正确调用。**结论：未见系统性回退，但 v04 暴露「价目表」不触发 table 类目，后续可补关键词。** 注意 deepseek after 提示词 token 总量偏高主要来自 s12 一次 30 轮长跑。
- **V5 会议合流矩阵实测（2026-11-10，before=origin/master，after=V5，2 模型×每句 2 次）**：v5-meetings 5 句（夹具写内置表，不碰真实 tmeet 账号）deepseek 10/10→10/10、qwen 10/10→10/10，首工具全部是 `meeting_list`；core-17 deepseek 33/34→33/34、qwen 31/34→33/34（两边唯一失分都是 s17-four-step 单次噪声：deepseek 超时、qwen 反问）。提示词 tokens 因会议类目 4 个工具收成 2 个略降。

## 常驻提示点名 ⇒ 首轮下发（P7，2026-11-11，gap 文档 1.11 / 失败组 D）

- **契约**：基底 `system_prompt*.md` 与其他常驻段（enforcement、AGENT 模式约束、工具目录规则、非 Office 会话的文件整理末位规则）里**反引号点名的已注册工具，在每一档宿主（lowa-docx/xlsx/pptx/nofile、office-word/excel/ppt、none）的首轮都必须真的下发**。`SystemPromptToolVisibilityContractTest.everyToolNamedInTheAlwaysOnPromptIsOfferedInRoundOneForEveryHost` 用生产组装器（`SystemPromptSizeReportTest.newAssembler`，中英两版）拼出稳定段、抠掉按能力拼入的 `tools-*.md` 片段，再用 `EvalHarness` 跑真实编排器量中性提示的首轮下发集逐名对拍。**不在范围**：`tools-*.md` 片段（按宿主的工具目录，刻意点名非核心工具，靠关键词 / `list_tools` / 直接点名放回）、Office 末位 `[系统提醒]`、ASK 模式（模式约束本身就收窄到只读几项）、渐进披露整体关闭的非默认配置。
- **逐名裁决**（便宜的那条路）：`case_search` **进 CORE**（法规检索一节把法条+案例当一条链教；与 law_search 同源同闸；约 126 token，首轮基线各档 +1 工具）。其余 17 个**改写不点名**，改成「类目描述 +「没有时到工具目录的 X 类目里找」」（**基底里不许写 `list_tools`**：ASK 与披露关闭时它不下发，`ContextAssemblerServiceTest.askModeNeverGetsTheCatalogRule` / `toolCatalogRuleIsAbsentWhileDisclosureIsOff` 守着；怎么调目录由披露开着时才注入的「工具目录」段教）：`list_files`→项目文件清单工具的文件夹模式；`read_file`/`write_file`/`create_folder`/`copy_files`/`move_files`/`rename_project_file`/`move_to_trash`→files 类目（回收站规则改说「回收站工具」，规则本身仍在 `move_to_trash` 描述里）；`task_create`/`task_list`→task 类目（`project` 参数规则本来就在两个工具的 @P 里）；`qichacha_query`/`qichacha_ipr`/`tushare_query`→enterprise-data 类目（全称/每类一次/接口文档 URL 三条规则保留为文字）；`run_python`→python 类目；`memory_write`/`memory_edit`/`update_project_info`→memory 类目。加 CORE 的总价约 3.8k token/轮（task_create 498、write_file 367…），不划算。`task_list` 作 artifact 类型的写法统一成 `<artifact type="task_list">` / `type="task_list"`（反引号裸写会被当成工具名）。文件整理末位规则同样改说「批量移动工具（files 类目）」「回收站工具」。
- **补的关键词**：`move_files` 的 TOOL_KEYWORDS 加「放进 / 放入」（g15「新建文件夹叫X，把合同.docx放进去」原先靠基底点名 move_files 兜住；文件提及闸照旧）。
- **原生调用点名未下发工具**：调查结论是**本来就会分发**——原生与 XML 兜底都走 `dispatchTool` → `ToolRegistry.execute`，只裁 spec 不裁 execute，`noteToolCategoryExpansion` 不分协议地放回类目（r083 cn 日志 5 次「模型点名调了未下发的」list_files×3 / move_files×2 全部 SUCCESS）。闸都在分发前或注册表里：ASK 闸（`askAllows`）、确认闸（`confirmationGate`）、宿主/能力闸（`resolve(name, conversationId)` → Tool not found，`found=false` 不放回类目）、插件权限与付费账户闸（`doExecute`）、用户自配 MCP 只认本轮下发集（`UserMcpConnectionService.callAgent`，`UserMcpConnectionServiceTest` 已覆盖）。回放 `cases-tool-disclosure.json` 新增 4 条原生用例钉住：`p7-native-call-to-undisclosed-tool-runs-and-expands-its-category`（放行+下一轮 files 回来）、`…-host-gated-tool-is-refused`、`…-undisclosed-destructive-tool-still-asks-first`、`…-write-tool-in-ask-mode-is-refused`。
- **r083 cn（2026-11-11T03-32-41）实测前值**：工具回执里 "Tool not found" 共 3 次，**没有一次是已注册工具**：qwen `list_project_files`×2（g10 run3、g15 run1——基底的 `list_files` 与清单里的 `doc_list_project_files` 拼出来的假名）、deepseek `final`×1（s02，把 `<final>` 写成调用）。gap 文档 1.11「list_files 被拒 3 次」与日志不符：那 3 次 list_files 都分发成功了。
- **假名指路**：`ToolRegistry.UNKNOWN_TOOL_HINTS` 加 `list_project_files` → 「用 doc_list_project_files（foldersOnly=true 取 folderId）」（仍 found=false、不改道执行，`ToolRegistryTest.listProjectFilesGetsAHintNotAReroute`）。改写基底之后 qwen 在 g10 仍会拼出这个名字（P7 矩阵 3 次，都在 429 的 INFRA 运行里），原先拿回裸 not-found 后还要 list_tools 两轮。
- **P7 矩阵实测（2026-11-11，cn cheap，before=origin/master bb5d731e0，after=P7，s08/g10/s10/g15 × 3 次）**：deepseek 11/12→12/12、qwen 5/7→9/9（另有 5/3 次 429 INFRA 排除）；deepseek g15 平均轮数 7→4（「放进」放回 move_files，不再 list_tools）；「模型点名调了未下发的」before 1 次（qwen list_files）→ after 0；已注册工具的 Tool not found 两边都是 0；look-around 0（before qwen 1）；after 工具集变化轮数 0（before deepseek 3、qwen 1）。after 首轮多 1 个工具（case_search）。

## 权限拒绝与回收站可见性（followups）

`HarnessDiagnosticService.isPermissionDenied`（Not permitted/无权/没有权限/access denied/forbidden/403）与 `isToolUnavailable` 同级：不展开类目、不给 ask_user 护栏，`AgentOrchestrator` 追加「如实告知用户缺权限、谁可授权、不重试」。回收站文件对 Agent/MCP 不可见：id 路径由 `ToolFileGuard` 两个守卫拒绝 isDeleted；路径路径（磁盘字节软删后仍在）由 `FileTools.trashedPathFilter` 在 read_file/search_project_files/list_files 排除。新增按路径读磁盘的工具必须过它。

## 工具调用审计（agent-app-control C8）

`ToolRegistry.execute` 结束后异步（单线程守护执行器，失败仅 WARN）写 `UserActivityLog`：`actionType=ai_tool`，`targetName=工具名`，`metaInfo={source: agent|mcp|plugin-ui, access, pluginId?, argsDigest(sha256), ok, durationMs}`，绝不记参数值与输出。source：`conversationId` 以 `mcp:` 开头为 mcp，`PluginController` 直调走四参重载传 `plugin-ui`，其余 agent；`list_tools`/`use_skill`、未知工具、无 userId 不记。ok=输出不以 `Error` 开头。前端活动日志暂无 source 过滤，`ai_tool` 行无专属 i18n（回退显示原值）。回归 `ToolRegistryAuditTest`。

## 独立 MCP 连接（dev-board#1599）

`UserMcpConnectionService` 与 `/api/mcp/{presets,connections}` 独立于 Plugin 启停，按本地 userId + 当前平台账户指纹隔离配置。`PluginCredentialStore` 加密保存 Bearer、请求头、env 及 OAuth 凭据；API 不回显秘密。GET 离线列预置/状态，显式 test 才 initialize/tools-list，显式 enable 才向 AI 提供工具。公网 HTTPS Streamable HTTP 复用 `PluginMcpEndpointPolicy`/`PluginMcpHttpClient`；桌面 stdio 经版本绑定确认后由 `UserMcpStdioClient` 启动；OAuth 由 `UserMcpOAuthService` 标准发现、PKCE、加密刷新，测试和业务调用都使用同一解析入口。新增配置导入/授权契约见 plugin-marketplace.md 的 MCP 高级连接节（#1601–1603）。

GET 返回非密 `scopeToken`，所有 mutation 必须发送加载表单时的 `X-MCP-Scope`（同步加入 `CorsConfig` 的预检头白名单，桌面跨端口请求必需）；服务层同次捕获当前 scope 并核对，旧账户排队请求返回 409。修改端点省略 token 会清旧密钥，端点/密钥变化使测试结果失效，但保留用户已选自配状态；只有显式禁用/删除才使企查查、法宝恢复官方通道。重新测试不调用业务工具、不自行启用新连接，旧异步结果按 revision 与账户守卫丢弃。

工具输入完整保留远端 JSON Schema，以固定 networknt 1.5.7 在本地校验；拒绝外部引用/未知 meta-schema，不通过网络加载定义。单工具 schema 上限 24 Ki 字符、单连接发现清单上限 256 Ki 字符 / 256 工具。现有 LangChain4j 无 raw/union schema，AI 入参包装为 `argumentsJson`，描述包含完整 schema，执行时严格解析并验证，不删除 nullable、范围、required 等约束。`ToolRegistry` 按当前身份动态绑定，`mcp` 类目走渐进披露；名称含配置 revision，更新后旧轮工具名失效。ASK 不开放这些工具，远端 readOnlyHint 不授予权限，执行再核项目权限与本轮 offeredTools。

企查查 / 法宝自配覆盖接在既有 `QichachaService`、`McpClientService`、`PkulawChannel`；配置失败、缺工具、凭据更新或 schema 失效均不回落平台收费。企查查旧工商工具固定映射公开 `get_company_registration_info(searchKey)`；company server 不含 IPR 工具时明确不可用，不暗用平台。`ExternalController` 与 `DocInsightService` 补身份作用域；依据窗格自配失败不再回落收费网页搜索。自配免的是平台数据工具费用，AI 模型费用沿原计费。

回归：`UserMcpConnectionServiceTest`、`PluginMcpHttpClientTest`、`PluginMcpServiceTest`、`ToolDisclosurePolicyTest`、`DocInsightServiceTest`。真实 QCC 16 / PKULaw 18 工具定义来自只读 tools/list，保存在 `backend/src/test/resources/mcp/`（来源见其 UPSTREAM.md）；本地测试不等于真实业务付费查询或正式客户端发布验收。新增依赖的跨平台打包仍须在发版流水线验证。主任务以产品 `PluginMcpHttpClient` + `UserMcpSchema` 仅读真实 QCC/PKU initialize/tools-list，16/18 工具均成功，零业务 tools/call。本机代理 DNS 给出 198.18 假地址时被公网安全策略正确拒绝；隔离探测进程临时使用经 DoH 核对的公开 A 记录才完成验证，产品及系统 DNS/TLS 未改，不得以兼容代理为由放开保留地址。

## AI PPT 出图模型、失败与缺页（0.99.0，2026-12-25）

- **出图模型按站点**：国内站（百炼）`qwen-image-3.0` 不变；自备 OpenRouter Key 仍是 `PptxServiceClient.IMAGE_MODEL`；国际站读 `platform.intl.ppt-image-model`（默认 `microsoft/mai-image-2.7-flash`，`ChatModelFactory.intlPptImageModel()`）。换模型改 application.yml 那一行和同段的 `only-providers`，并同步 `deploy/ops/health-check.env.example` 的 `AWD_HC_ZDR_MODELS`（`IntlPptImageModelConfigTest` 守着）。gemini-3-pro-image-preview 2026-12-25 起没有零留存端点，闭源图像模型又被国际站 Workspace 拒。
- **只出图的模型（mai-image）要求组件 `capabilities.image_modalities`**：旧组件按 `["text","image"]` 请求，OpenRouter 一律 404；`buildModelConfig` 对旧组件抛 `ai-ppt-component`（文案 `pptComponentOutdated`）。组件侧（`image_policy.py`）另有：零留存路由下把 gemini-preview 换成 `PPT_ZDR_IMAGE_SUBSTITUTE`（旧后端也能用）、429 退避重试三次（文字与图片）、平台通道出图并发 4、模板参考图被拒时去掉参考图重试一次（编辑不去）、每页失败原因记进 `progress.failure_kinds`。
- **结果推送**：`/ppt/generate` 结束后控制器发 SSE `ppt_generation_result`（`PptOutcome.payload`：`status` succeeded/partial/failed、`code`、`plannedPages`、`slideCount`=文件里实际幻灯片数、`missingPages` 1 基、`fileId`…）。没登记后台任务就失败、或线程里抛异常，也照发。前端 `utils/pptGenerationResult.js` 改写「开始生成」那条并追加结果气泡。`pptx_generate` 工具调用本身（只弹选项）不再发 `file_change`，失败时不留「已创建」卡。
- **缺页**：出图任务 COMPLETED 但部分页没图时，工具文本首行是 `PPTX 部分生成：…`（不是「生成成功」），带 `- 计划页数` / `- 缺失页` 两行；页数取自文件（`PptxServiceClient.countSlides`）。`POST /api/agent/ppt/retry-missing {conversationId, projectId, fileId, exportEditable}` → `PptxMissingPagesService` 只给缺图的页出图（`page_ids`），整份重新导出，**另存为新文件**（同文件夹，「原名 (补全).pptx」，占用则加序号），原文件不动（生成后可能被改过、编辑器里也可能有没保存的修改）。出图语言取生成时记进文件元数据的 `pptxLanguage`（`PptxTools.LANGUAGE_META`），旧文件才用请求里的 `language`。页面清单读不到时用计划页数对照文件页数（`missingUnknown`），少了也报部分生成。测试：`PptOutcomeTest`、`PptxServiceClientTest.missingPageRetry*`、`PptxToolsTest`、`AiAgentControllerTest.ppt*Pushed*`、`pptx-service/backend/tests/unit/test_image_policy.py`、前端 `tests/chat/ppt-generation-result.test.mjs`。

## PPT 生成与设计流程（2026-10-28，dev-board#1570/#1571/#1572）

内置 `presentation-design` workflow skill 使用 `tool_policy: passthrough`，不锁死原子工具组合。中英文 LOWA 提示共同要求：先明确读者与结论、把证据和结论组织在同页、学习参考的结构与视觉、形成一致配色/字级/网格、编辑后逐页视觉复核。不能为了增加页数拆散可放在一页的内容，也不能用缩小正文掩盖拥挤；修复后重查受影响页。仅完成结构回读不得声称“已视觉验收”。

`slide_create_file` 已纳入工具注册、客户端能力与披露策略，支持直接创建可编辑 PPTX 后组合 `slide_*`。`PdfVisualTools.pdf_inspect_visual` 通过现有辅助模型、权限、计费及用量链路传入真实 PDF 页面图片；参考和目标有分别标注，不是仅给模型文本描述。字体/段落精确值仍由结构读取负责，参考只读选项与部分失败处理见 ai-doc-bridge。

图片型生成仍由 `PptxServiceClient` 接入附属服务：`createProject(topic, templateStyle)` 将风格实际写入请求 `template_style`，旧单参数签名保留；两个同步生成入口都传递该值。质量约束与用户风格共同传入，无用户风格时才加入默认深蓝、浅蓝灰与青绿配色。不能只在客户端配置里保存风格却漏传服务端；这会令无参考图片的图片生成接口拒绝请求。

`pptx_generate` 只新建文件：先写同目录 `~$awd-pptx-*.tmp` 临时文件，生成成功后由 `ProjectFileService.availablePlace` 一起给出名字与存储路径（与 RENAME 同一规则：项目里、回收站里、磁盘上任一处占用就加「 (n)」），`Files.createFile` 占住名字、`ATOMIC_MOVE` 换成正文，再登记；登记失败删掉新文件。进位失败的话不带服务器路径。换了名字时结果里有 `PptxTools.RENAMED_LINE` 一行，`AiAgentController.persistPptOutcome` 把它写进给用户看的那句。目标文件夹一律由 `resolveParentId(projectId, parentId)` 核对（入口、`availablePlace`、失败说明同一个判断），刷新文件列表按本次请求的 conversationId 发：生成跑在 `awd-async` 线程上，那里没有 `ProjectContextHolder` 和当前会话。没有覆盖入口：改已有的 PPT 走 `doc_open_file` + `slide_*`。回归 `PptxGenerateNamingTest`、`PptGenerationFolderTest`。

真实 Word→PPT 与 PPT→PPT 各生成三页，已逐页视觉检查及正常保存重开。Word 场景曾因可选润色反复检查而用自然语言引导收尾；PPT 场景在补强新建入口的参考像素学习要求后，模型自行修复换行/重叠/低对比并结束，一次视觉超时重试成功。两类原稿 hash 未变；失败轮与最终快照范围详见验收记录，不将首稿或纯工具通过称为成品通过。

真实 AI 验收须使用产品 Agent/工具/编辑器完整链，隔离数据与专用 QA 账户；后端 BYOK 可执行条件不等于前端模型选择免登录。模型接口请求成功、技能存在或模拟模型单测通过，都不能替代参考 Word/PPT 的成品逐页视觉验收。当前实测及待验记录见 `docs/dev-notes/verification/2026-10-28-ppt-quality.md`。

## 手动展开与阅读位置（dev-board#1568）

`ChatInterface.message-list` 使用 `scrollbar-gutter: stable both-edges`，经典滚动条出现/消失时保持正文宽度与居中轴稳定。`RootBubble`、`ProcessCard`、`ThinkingCard` 在用户手动展开/收起前逐层发出 `reading-interaction`，由聊天宿主暂停 `followLatest`，避免内容高度变化触发 ResizeObserver 把读者拉到底部；自动展开和流式更新不发此事件，回到最新仍恢复跟随。回归 `tests/chat-presentation-ui/scrollbar-stability.mjs`；无头浏览器默认隐藏滚动条，需要关闭该默认参数才能复现经典滚动条造成的横移。

## AI 项目版本操作（2026-10-26，dev-board#1498）

`VersionTools` 提供 `version_status/history/changes/commit/pull/restore`，独立 `version` 类目，均要求工作台 LOWA 宿主，不要求打开某份文档；Office/none 不可调用，ASK 仅放行状态、历史和变更清单。身份取 `ProjectContextHolder`，不可由模型指定另一项目或用户；客户不可读取版本历史，写动作仍经过既有成员权限与版本接口。`version_changes` 返回路径及增删改类型，不是正文差异；磁盘清单不代表编辑器未保存缓冲。历史可选 `includeAuto`，让 AI 找回恢复前自动保留的工作。

写工具经 `VersionToolActionService` 创建绑定项目、用户、会话、SSE 代次和本轮令牌的一次性操作；`project_version_action` 同步桥由工作台保存所有受支持编辑器、领取执行、重载后回执。`/api/ai/agent/version-action/state` 和 `/execute` 仅接受服务端操作 ID，参数已在服务端固定。重复领取返回在途状态或已完成结果；停止、换轮、超时和旧连接不能开始未执行动作，已开始动作须对账，不能因缺回执重复提交。

AI 自动合并续步也用同一操作的 `/merge`、`/merge-file` 与独立 `stepId` 回执，不能直接调用普通 UI 的写接口后用原提交的终态解锁编辑器。续步在原仓库锁内再次核对本轮有效、权限、同一冲突及 AUTO 分类；最终只允许所有路径已 MERGED 的收尾。`state?stepId=...` 查询指定续步，丢包只查询，不重发。前端入队时捕获固定守卫；停止的冲突身份暂停到显式重试，后台轮询不得把它重新排为自动合并。

恢复必须使用历史列表里核实的完整版本编号，范围是整个项目；沿既有 `revertTo` 先保留当前工作、再追加恢复记录。提交、云端同步与编辑器刷新分别报告；自动合并复用现有 AUTO 流程，有内容取舍的冲突交版本面板，不自动选择一方。项目版本工具不标记单文档 `MODIFIED`，避免误触发活动文档检查点。

按用户要求参考成熟 Git/gh 工作流：可解析状态与分支信息（[git status](https://git-scm.com/docs/git-status)）、取回后集成（[git pull](https://git-scm.com/docs/git-pull)）、明确恢复来源和范围（[git restore](https://git-scm.com/docs/git-restore)）。[gh repo sync](https://cli.github.com/manual/gh_repo_sync) 的普通同步和强制重置是不同动作，本工具不把失败自动升级为强制覆盖。底层仍使用项目既有 JGit/对象过滤/文件树清单，借鉴操作语义，不另造提交或合并算法。

## Harness² 自愈、证据挑战与用户自进化（2026-10-26，dev-board#1481）

对齐 Google `Harness²`（Invariant vs. Domain 双层架构 + Propose–Probe–Compose 自愈 + 对比式自进化）、`VeriHarness`（声明式证据挑战网关）与 `EnvHarness`（Setup/Rule/Link 环境扰动评测）：
- **双层诊断与运行时自愈**（`service/ai/harness/HarnessDiagnosticService`）：工具失败时先判 Invariant 层（锚点漂移/文本未命中 → `ANCHOR_PROBE_RECOVERY` 优先引导只读回读探针；类目隐藏未展开 → `EXPAND_TOOL_CATEGORY` 自动展开下一轮工具类目）与 Domain 层（复杂审查未挂技能 → `MOUNT_DOMAIN_SKILL` 按最长触发词挂载；需用户补充事实 → `CLARIFY_WITH_USER`），向前端发 SSE `harness_adaptation`（过程卡渲染运行时自愈诊断与处方）并注入探针提示。
- **声明式证据挑战网关**（`SkillDefinition.VerificationPolicy` + `service/ai/harness/VerificationHarness`）：`skill.yml` 可选声明 `verification_policy: slot_evidence_challenger`（内置 `legal-opinion-review` 已启用）；收尾核验子任务产出解析为结构化 `VerificationReport`，发 SSE `verification_report`，前端 `VerificationReportCard.vue` 展示已证实/待核/冲突计数及逐槽证据明细。
- **对比式自进化、数据库持久化与历史回放**（`service/ai/harness/HarnessEvolutionService` + `model/entity/HarnessEvolutionEntry` (`ai_harness_evolution` 表) + `repository/HarnessEvolutionEntryRepository` + `controller/ai/HarnessEvolutionController`）：从回退重发（`ROLLBACK_CORRECTION`，`ProjectAiMessageService.rollbackWithArchive` 预挂钩 + 下一轮新提示配对）、插话纠偏（`STEER_INTERJECTION`）、自愈成功恢复（`SELF_HEALING_RECOVERY`）三类真实对比信号提取紧凑规则，写入 `MemoryDocumentService` 的 `topics/harness-evo-<id>.md`（带 `description:` frontmatter 自动入 `remember.md` 索引），同时将含 `assistantMessageId` 的完整记录落库 `ai_harness_evolution`（进程重启后仍可按 id 切换作用域/升格/撤销；升格技能限定 `user-evo-*` 命名空间且仅管理员可升格）。前端 `ChatInterface.restoreHarnessEvolutions` + `utils/harnessEvolutionHistory.mjs` 在加载历史时按 `assistantMessageId` 把自进化卡挂回原气泡；`HarnessEvolutionCard.vue` 支持一键切换作用域（项目级 ⇄ 个人全局）、升格为独立 Skill（`POST /api/agent/harness/evolutions/{id}/promote-skill`）或撤销（`DELETE /api/agent/harness/evolutions/{id}`）。没有 projectId 的旧规则（在案件外学到的）不能改存本案，`switchScope` 直接拒绝、规则留在原处；新旧位置是同一空间时不删旧文件（否则会删掉刚写的那份，审查 F2，`switchingAnOldRuleLearnedOutsideAMatterToTheMatterDoesNotDeleteIt`）。
- **三维环境扰动回放**（`test/.../eval/EnvPerturbation` + `EvalHarness.run(EvalCase, EnvPerturbation...)`）：支持 `Setup`、`Rule`、`Link` 三类扰动注入，验证编排器在工具隐藏、锚点漂移、跨步恢复下的鲁棒性。
- `HarnessEvolutionEntry.payloadJson` 必须使用 `@JdbcTypeCode(SqlTypes.LONGVARCHAR)` + `TEXT`，不能加 `@Lob`：PostgreSQL 会将其绑定为 CLOB/OID，DDL 的 `TEXT` 不会覆盖 JDBC 读写类型（dev-board#1522）。`HarnessEvolutionJdbcMappingTest` 验证 PostgreSQL/H2 双方言实际映射及 `setString/getString`，持久化测试另覆盖超过 64K 的 Unicode JSON 落盘回读。
- **自进化只在桌面端运行（dev-board#2667）**：技能目录整个实例共用、技能没有归属人，学到的内容又是当事人的原话。是不是桌面端只问 `DesktopMode.isDesktop`（desktop profile 加有效的 `security.local-mode`，缺失或矛盾都算服务器）。服务器上不学、不升格，`SkillRegistry` 也不加载学来的技能并记日志：认 `skill.yml` 的 `learned: true`，旧文件认 prompt 里的生成标题加一句固定行文或作者，或「生成的 id 格式 + 作者」；单凭名字、目录、作者或标题不算。隐藏的目录不许被导入覆盖（`isTakenOnDisk`）。要在服务器上恢复，必须先给技能加归属人。回归 `LearnedSkillsStayWithOnePersonTest`。
- **插话信号只认真插话**（patrol 20261203-0650）：`STEER_INTERJECTION` 的输入是 `RunGuard.steerInstructions`（只在运行中插话入队处追加，随检查点持久化），不是 `opinionInstructions` 去掉第一条——澄清续轮里那条是用户对 AI 提问卡的 `<ask_user_answer>` 回答，曾被沉淀成「[Domain Rule] …<ask_user_answer id=…」写进项目记忆。回归 `HarnessEvolutionSteerSourceTest`。已写进用户记忆的旧条目未清理。
- 回归：`HarnessDiagnosticServiceTest`、`VerificationHarnessTest`、`HarnessEvolutionServiceTest`、`HarnessEvolutionPersistenceTest`、`EnvHarnessPerturbationEvalTest`、`frontend/tests/project-home/harness-evolution-ui.test.mjs`、真浏览器+隔离真后端端到端 `frontend/tests/ai-alignment-e2e/harness-self-evolving-e2e.mjs`。

## 同页后台出图与聊天共用 SSE（dev-board#1595）

`useAgentStream` 的 `X-Client-Instance` 是页面身份，后端同会话只有一个 emitter。
同页的诉讼出图和右侧聊天必须通过 `sharedAgentConnection.mjs` 共用传输，否则两者切入同一会话会互踢并无限重连。
共享层按后端 URL、会话 URL、会话认证与页面实例隔离，按完整 SSE 帧分发；每个消费者仍独立维护气泡和状态。
新订阅者加入时轮换一次底层连接，保持既有消费者流不关闭，带已交付游标请求服务端补发与 state_recovery；各解析器沿既有事件 ID 去重，不在共享层自造历史快照。最后一个消费者退出才中止底层请求。
诉讼面板继续仅捕获文件交付编号，不把编辑器指令转发到活动文档。
回归：`frontend/tests/project-home/shared-agent-connection.test.mjs` 包含真实双 composable、完整帧、中文、游标、断开与完成状态验证。

## 智能模型路由（Smart Mode / Auto，2026-10-22，dev-board#1434）

- 前端 `ModelSelectorDropdown.vue` 顶部置顶「智能模式（Auto）」（`.model-auto-option`，`modelId = 'auto'`）；本地存储未显式持久化有效具体模型时默认选中 `'auto'`，用户在下拉中显式选定任意具体模型后持久化该模型。当处于 `'auto'` 模式且可用清单中存在任一 `vision: true` 模型时，`currentModelVision` 为 `true`，允许直接上传图片并由后端路由到视觉模型。
- 后端 `SmartModelRouter` 在 `AgentOrchestrator.handleUserMessageInScope` 中紧随 `skillRouter.activateForTurn` 之后、上下文组装之前执行 0ms 规则路由（不额外发起 LLM/Jev 预判调用），综合 `mode`（`ASK`/`AGENT`/`PLAN`）、已激活技能（`legal-opinion-review`/`contract-review`/`due-diligence` 等）、图片多模态、`contextItems` 文档/目录规模、活跃文档与消息意图，将 `'auto'` 路由为三档目标模型并按需动态调整 `reasoning.effort`（`low`/`medium`/`high`）：
  - **极速档（`FAST`）**：纯文本寒暄/机械微调/极短问答 → `deepseek/deepseek-v4-flash`（视觉按区域选 `qwen/qwen3.7-flash` 或 `google/gemini-3.6-flash`），`reasoningEffort = "low"`。
  - **主力均衡档（`BALANCED`）**：常规法律问答、单文档条款修订、工具编排 → `deepseek/deepseek-v4-pro`（带图选 `moonshotai/kimi-k2.6`），`reasoningEffort = "medium"`。
  - **深度旗舰档（`DEEP`）**：`PLAN` 模式、`legal-opinion-review`、`contract-review`、多文档/目录尽调、长文起草或复杂架构推理 → 国际区选 `anthropic/claude-sonnet-5`；境内区按深度推理/意见书选 `moonshotai/kimi-k3`（`reasoningEffort = "high"`），按合同审查/多文档/长文或带图选 `qwen/qwen3.8-max`。
  - **国际站平台 AI（开放权重模型，长期设置，2026-12-17）**：国际站 OpenRouter 账户只能用开放权重模型，闭源权重（Anthropic / Google / OpenAI）一律回 403「violation of provider Terms Of Service」。编排器在 `usesProviderCatalog() && !isDomesticPlatform()` 时以 `claudeDefault=true`（参数名沿用）调路由：DEEP 档或带图 → `moonshotai/kimi-k3`，其余 → `deepseek/deepseek-v4-pro`；`PlatformModelCatalog.adapt` 再按目录兜底（两者都不在目录 → `x-ai/grok-4.3`）。境内站与自带 key 规则不变。注意编排器给路由的 `networkRegion` 恒为 `INTERNATIONAL`，「国际区」分支不等于国际用户。
  - **国际站策略集中在 `platform.intl`（`config/PlatformIntlProperties`，application.yml 末尾）**：闭源权重模型改由 `AiRegionPolicy` 判定（见下一条；`isBlocked` 只剩「是不是闭源权重」）、`default-model` / `deep-model` / `fallback-model` / `helper-model`、`ignore-providers`（DeepSeek、Moonshot AI、Alibaba、Baidu、SiliconFlow、StreamLake：中国大陆主机，含模型厂商自家 API）、`only-providers`（按模型的 `provider.only`，2026-12-17 按 `/api/v1/endpoints/zdr` 核对）。`ChatModelFactory.intlPlatform()`（AWD_CLOUD 且非百炼）下**每个请求**（流式对话、写作、后台非流式、PPT 文本 provider JSON）的 provider 对象都带 `zdr:true`、`data_collection:"deny"`、`only`、`ignore`（`ProviderRouting.intl`；有 `only` 时丢掉 `order`），`isZdrForced` 恒真；`withProviderRequeue` 换家时保留原 `ignore` 再追加。辅助调用（标题、记忆、摘要、建议、采集整理）走 `helper-model`（DeepSeek V4 Flash，DeepInfra/Azure），不再走 qwen；故障转移链在国际站换成 [目录默认, grok-4.3]。安全网：国际站上仍收到 ToS 403（`LlmErrorClassifier.isProviderTermsRefusal`）时用国际站默认重试一次（`RunGuard.providerTermsFallbackUsed`），再失败照常终态。例外：听写（`VoiceDictationService`，默认 xiaomi/mimo）只带 zdr / deny / 两家 `only`，不带 `ignore`；没有 `only` 名单的模型只带其余三项。**不经工厂模型、自己拼请求体的调用**（Jev 工具预选、尽调参考图）必须过 `ChatModelFactory.withPlatformRouting`，反馈分诊用 `getFeedbackTriageModel`：这三处模型没有 `only` 名单或地址加不进设置就**不发**，走各自原来的失败退回（dev-board#2820）；`typesafe/jev-1.13` 在名单里（TypeSafe）；尽调参考图在国际站平台通道不提供（`referenceImagesAvailable()`，见 `plugin-system.md`「尽调清单与客户协作」）。换 Jev 或 PPT 出图模型要同时改 only 名单（yml 与 `PlatformIntlProperties.defaults()`），`IntlPlatformCallSitesTest` 守着。新增取平台密钥或建模型请求的地方，先登记进 `IntlPlatformCallSitesTest`，否则它会红。AI PPT 图片模型见「AI PPT 出图模型、失败与缺页」。回归 `PlatformIntlPolicyTest`、`SmartModelRouterTest`、`AgentOrchestratorFailoverFlowTest.intlTermsOfService*`。
  - **国际站按标准价调用（`provider.max_price`）**：国际平台通道（桌面限权密钥与云端代发共用同一段代码）发往 OpenRouter 的请求都带顶层 `service_tier:"default"`（开源模型的默认池含其他价格档，必须点名标准档才排除，不能只靠价差），并在原 provider 对象上并入 `max_price {prompt, completion}`，单位美元每百万 token，与官网 `lib/platform-ai/zero-retention.ts` 同一口径，改规则两边一起改。价格由 `OpenRouterStandardPrices` 从价目表算（格式同公开的 `/endpoints/zdr`）：可用供应商（套 `platform.intl` 的 only / ignore，去掉 `priority` / `ultrafast` 档）里最高的标准档价，输入输出分别取。上限对个别模型偏松：输入输出可能取自不同供应商（GLM 5.2）。标准档由 `service_tier` 保证；Kimi K3 例外，Fireworks / Together 的美国端点更贵却没标档位，`service_tier` 挡不住，所以代码里另有封顶 3.3 / 16.5（`CEILINGS`，随包清单与每日读取的都受它限制，清单里没有它的可用行时直接用封顶值；带后缀的变体如 `kimi-k3:tee` 也套同一封顶和同一份批准主机，dev-board#2831）。默认听写模型 `xiaomi/mimo-v2.6-flash` 不在随包清单里，只带标准档、不带上限；自动补全的第二审读在平台通道是 `x-ai/grok-4.3`，在清单里、带上限（dev-board#2823）。四个配置模型的上限有测试钉住，更新清单时一起改。**不能用 `/models` 的目录价当上限**：可用的零留存供应商可能高于目录价（DeepSeek V4 Pro 就是），会把请求全挡掉。**默认只用随包的** `resources/ai/openrouter-standard-prices.json`（注明取数时间；换默认模型或 only 名单时重取），不发任何读取请求；`platform.intl.price-list-refresh`（`PLATFORM_INTL_PRICE_LIST_REFRESH`，默认关）只在云端部署打开，不要改成按桌面 / local-mode 判断，也不要改默认值（桌面版会多出一条对外连接）。打开后不带密钥**一天读一次**（首个用到它的请求触发，只留内存，重启后再读；读不到 10 分钟后再试，请求最多等 3 秒），读不到沿用上次成功的，从没读成过用随包那份。所有读取只经 `read()` 一处；两处都没有的模型不带上限照发，记一行只含模型名的日志。模型实例是缓存的，所以上限在每次发送时现查（`withStandardPrices`），不要写进 `ProviderRouting`。**涨价后旧上限会挡光请求**，所以带上限的请求**认出是价格导致的拒绝**（`refusedForPrice`）时走 `afterRefusal`：读取开着时先重读一次（每 10 分钟最多一次，同时被拒的请求等同一次读取），价格变了用新上限重发；读取关着、没读到、在间隔内或价格没变，一律不带上限重发，不让请求失败。**例外：有封顶的模型（`CEILINGS`，今天只有 Kimi K3）被拒后绝不重发、也不记成「之后不带上限」**（`mayResend`），按普通失败交给故障转移，否则去掉上限就会落到更贵的端点（dev-board#2831）。去掉上限与 402 降 `max_tokens` 两种重发每次生成各限一次；首字节前换家、停滞换家另计，也各限一次（编排器自己的重试是新的一次生成）；换家重发出去的那次被拒同样处理。重发出去的请求一样能取消（交给调用方的句柄总指向当前那次）。每次重发记一行只含模型名和原因的日志。判别看 404 错误体里的 `error.metadata`：`failed_routing_step`（在哪一步没有端点了）与 `routing_funnel`（之前哪些步骤排除过端点；没排除任何端点的步骤不出现）。实测顺序：档位 → 价格 → 允许的供应方 → 排除名单 → provisional → 数据政策。失败在 `Filter by Max Price`，或失败在 `Filter by Allowed Providers` / `Filter by Ignored Providers` 且 funnel 里有 `Filter by Max Price`，才算价格导致；数据政策、provisional、认不出的步骤、没有 metadata、JSON 残缺**一律不去掉上限、不重发**，按现有分类报错（数据政策走 `DATA_POLICY_UNAVAILABLE`，其余 404 走 `MODEL_UNAVAILABLE`）；任何情况都不放开不留存。国际通道的每个 404 记一行日志：模型、状态码、归类、失败步骤原名（去换行、截到 80 字符），不记错误体其余内容，步骤改名时靠它看出来。503 只认文档里「没有可用供应方」的那两句文字，没有真实样本可对照。五种真实返回的原文在 `backend/src/test/resources/ai/openrouter-refusals/`。**不带上限的重发有了回答就记住这个模型**（`resendWorked`，键为规范化模型 id，只在内存、挂在当前这份清单上，首次记一行日志），之后直接不带上限发、不再先被拒一次，其余限定照旧；重发也被拒不记；读到新清单或重启就清掉，重新按有上限发。对话 / 后台 / 听写都有；AI PPT 在另一个进程里发、没法重发，所以只在清单是一天内读到时才带上限（`ofToday`），读取关着时 AI PPT 不带；有封顶的模型例外，任何时候都带封顶（dev-board#2831）。自备 Key、百炼、`awdai_`、非 OpenRouter 地址、Jev 不带；AI PPT 只有价格上限（组件只转发 provider 对象）。回归 `OpenRouterStandardPriceTest`。
  - **国际站输出上限与 402 预扣（0.95.2，winpc QA 0.95.1）**：不带 `max_tokens` 时 OpenRouter 先按固定上限（DeepSeek V4 为 131072）预扣余额再转发，余额不够就 402「You requested up to M tokens, but can only afford N」。国际站平台的流式对话与后台调用现在缺省带 `max_tokens=32768`（`ChatModelFactory.INTL_PLATFORM_OUTPUT_CAP`，经 `OpenRouterStreamingChatModel.withDefaultOutputCap`；百炼、平台网关 awdai_、自备 Key 不带）。402 带 N 时通道重试一次，上限取 N/2 略少（`affordRetryCap`；N 按模型挂牌价算，`provider.only` 的供应商实际预扣约两倍，2026-12-17 实测 N=16226 时 9000 被拒、8113 通过），N/2 不足 2048 不重试；awdai_ 网关不重试。`error.metadata.limit_source`：`openrouter_credits` = 发 key 的 OpenRouter **账户**余额（国际站是我们的账户，不是用户钱包）→ 编排器发 `[AI_NOTICE:platformCreditsUnavailable]`，不弹充值；`openrouter_key_limit`（key 限额 = 用户钱包）且 N>0 → `no_credits` + 载荷 `notice:balanceTooLowForRequest`（「余额不够这次请求」，仍给充值按钮）。两句文案 20 语种在 `errors.js` 与 `i18n/ai-failure-notices.json`。地雷：0.95.1 的 402 是账户 acct1 余额见底（`openrouter-eval-ci.key` 同账户，同一个 N=16226），代码修复只让小请求还能过、文案说实话，真正的修复是给账户充值。回归 `PlatformIntlOutputCapTest`、`AgentOrchestratorFailoverFlowTest.intlPlatformAccountCreditsRefusal*` / `walletTooLowForThisRequestSaysSo`。
  - **闭源权重模型的地区闸（0.96.0，item 302）**：`service/ai/AiRegionPolicy` + `config/AiRegionProperties`（application.yml `ai.region`）。家族 = Anthropic / OpenAI / Google（含 OpenRouter `~` 别名，`familyOf`/`isClosedWeight`）。**只管平台通道**：只在两条都成立时给——官网对该家族的开关开着（`aiRegion.familiesEnabled`，三个默认全关）且官网看到的国家在该家族的支持国家表里（`aiRegion.closedWeight`）。CN/HK/MO 与未知国家永不在表里；没有新鲜 `aiRegion` 一律拒绝。**国家只来自官网**：官网按客户端 IP 在其服务器本机的 IP 库（DB-IP IP to Country Lite，`AI_REGION_COUNTRY_SOURCE=geoip` 才开）中查出，库缺失或超过 45 天即按未知；不信任任何国家请求头、不存 IP 与国家，随 ai-key 响应与 `/ai/v1/models` 下发 `aiRegion {country, closedWeight, familiesEnabled, checkedAt}`；桌面按本机收到时间缓存最多 24 小时（`ai.region.cache-ttl-hours`），`PlatformAiChannel.fetch` 与 `PlatformAiKeyService.provision` 每次换 key 都刷新，过期时后台补一次（10 分钟节流）。客户端信号（`NetworkRegionService`/`ai.networkRegion`）**只收窄**。**BYOK 不受地区闸管**（GM 2026-12-17：交给供应商），`AiModelCatalogController` 的 BYOK 路径、`SmartModelRouter`、`resolveTarget` 的 OPENROUTER 分支与 master 一致。**团队服务器（`security.local-mode=false`）在闸外**：平台通道只给开放权重，`record` 不记、不缓存任何地区。执法点：`PlatformModelCatalog.parse` 过滤并计 `regionHidden`、`resolve` 回落默认；`ChatModelFactory.resolveTarget` 的 AWD_CLOUD 末道闸 `guardPlatform`（先放行开放权重，免碰通道）与 `resolvePlatformModel`。平台目录响应 `regionLimited` 驱动选择器底部一句 `chat.modelsRegionLimited`（20 语种，只在因地区藏了模型时出现；已存的选择静默回落，`utils/modelRegion.js`）。故障转移链仍是开放权重。所有开关关着时行为等同 0.95.1。国家表与官网 `lib/platform-ai/ai-region.ts` 必须一致（来源 URL 与抓取日期在两处注释里）。回归 `AiRegionPolicyTest`（含 `teamServerIsOutsideTheGate`）、`ChatModelFactoryTest.byokIsNotGated` / `platformFinalGuardFollowsTheSwitchAndCountry`、`PlatformAiChannelRoutingTest.keyExchangeRecordsTheObservedRegion`、前端 `tests/chat/model-region-notice.test.mjs`。
  - **国际站默认模型（非 auto）**：官网 `ai-key` 对 OpenRouter 不下发 `defaultModel`，`PlatformModelCatalog.parse` 依次取服务端默认（被屏蔽的忽略）→ `platform.intl.default-model`（DeepSeek V4 Pro）→ `fallback-model`（Grok 4.3）→ 第一个能调工具的。地雷：旧逻辑直接取 OpenRouter 目录第一个，2026-12-05 是被拒的 `stealth/tinsel-alpha`（dev-board#1951）。
- 实际路由的模型写入 `RunGuard.activeModelId` 与 `reasoningEffortOverride`（随重启快照保存；触发跨模型 failover 时自动清除 override），并向前端推送 SSE `model_routed` 事件（`requestedModel`、`effectiveModel`、`effectiveModelName`、`tier`、`routed`），前端在智能模式下更新选择器按钮显示为 `智能 · {模型名}`。
- 回归：`SmartModelRouterTest`、`ChatModelFactoryTest`、`AgentSkillUpdateEventTest` 及 `frontend/tests/chat-presentation-ui/model-pricing.mjs`。
- **桌面端 `browse_url` 不在运行时下载浏览器（dev-board#1951）**：`security.local-mode` 下 `WebTools.browseOnDesktop` 以 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` 建 Playwright，依次试本机 `msedge`/`chrome` channel，都不可用时 `fetchWithoutBrowser` 纯 HTTP 抓取（重定向逐跳过 `SsrfGuard`、5 MB 上限、只收 HTML/纯文本）。地雷：Playwright 1.43 默认 `create()` 会拉 Chromium+Firefox+WebKit（约 677 MB），主 CDN 已对这批旧构建回 400，曾让首次浏览卡住数分钟仍计费。回归：`WebToolsDesktopBrowseTest`。
- **`browse_url` 的出站闸**（实测见本条末尾）：
  - 导航前 `WebTools.refusalAlongRedirects` 用 OkHttp 走一遍重定向，**只用来提前拒绝**；浏览器仍从原始地址打开（先种 cookie 再跳转的站点靠它，交最终地址会 403）。浏览器里由 `BrowserRequestGate`（CDP `Fetch.requestPaused`）逐个请求、逐跳过闸，不过的当场中止。**不要改回 `route()`**：它只管第一跳；而且 Playwright 1.43 一开 route 就会把新版 Chromium 的一部分重定向当成「重发」放行、连事件都不发（带负载实测漏过 2%–12%）。
  - iframe 有两层：`--disable-site-isolation-trials` 让它们留在页面自己的调试目标里；万一独立出去，`BrowserRequestGate` 用 `Target.setAutoAttach`（`flatten:false`，已弃用，但 Playwright 的 CDPSession 不暴露子会话，只能这样）逐层挂上，先停住、`Fetch.enable` 确认成功才放行。任何一步失败都不放行并丢弃整页。**两层都要留**：sandbox 的 srcdoc 独立出去时挂上那一刻已经在跑（`waitingForDebugger:false`），只能丢弃整页，拦不住已发出的请求。worker（含 iframe 里的、嵌套的）由所在页面/iframe 的会话管到，不用单独挂。
  - 事件回调只入队，由最外层调用排空（`cdp.send` 会就地派发后续事件，直接处理会 StackOverflowError）；60 秒后不再答复，免得不停发请求的页面耗死调用方；到点队列里还有没处理的，整页丢弃。守卫（要查 DNS，系统解析器没有期限）在单独的守护线程里跑，最多等到这 60 秒，到点按拒绝算并丢弃整页；所以单测里 `mockStatic(SsrfGuard)` 盖不到闸，要换守卫用 `WebTools.guard` 字段。**关浏览器前必须 `shutDown`**：调试会话一断，Chrome/Edge 会把还停着的 keepalive 请求放出去（去掉它实测漏 9–12 个），所以先离开页面并把停着的全部中止。
  - **离不开的页面直接杀浏览器进程**（`BrowserProcess`，pid 来自 `SystemInfo.getProcessInfo`，打开页面之前就取好）：`shutDown` 抛异常或没等到安静（如跨站 iframe 的 `pagehide` / `unload` 里死循环，离开页面超时）时，照常关会放出停着的请求。改成断网（`Network.emulateNetworkConditions`）或 `Target.closeTarget` 之后再关都试过，仍然漏，不要换回去。同一个 `kill` 也是 60 秒的总闸：`page.content()` 没有超时，页面卡在 `for(;;)` 里会一直等，到点杀进程、如实报错。取不到 pid 时只记日志，退回原来的行为。
  - 取到内容后再核对（`navigationHops` / `refusalForHops`），一个不过就丢弃整页：主框架每次 http(s) 导航（不看有没有响应）；其余请求只看拿到了响应的（广告域名被指到 `0.0.0.0`、解析失败的带不回内容，不算）；连上过的 WebSocket（拦不到，按 http(s) 归一化核对；错误文字明确是握手前失败的才不算）；正文里 `<link rel=prerender>` 指向的地址（它没有任何事件）。`preconnect` / `dns-prefetch` 不查：实测没有连接，又常指向被去广告 DNS 拦掉的域名。`weixin://`、`mailto:` 不算。
  - SharedWorker 与 service worker 的请求既拦不到也没有事件，由 init script `NO_BACKGROUND_WORKERS` 在每个文档里去掉入口（`ServiceWorkerPolicy.BLOCK` 只盖了实例上的 `register`，经原型能绕过）。弹窗在通知到我们之前就能连 WebSocket 并 postMessage 回来，所以在 `browserLaunchOptions` 里禁掉，两条缺一不可：headless shell 认 `--block-new-web-contents`；Chrome/Edge 不认，靠去掉 Playwright 默认的 `--disable-popup-blocking`。改启动参数要四种浏览器都跑。
  - 过闸前一律 `SsrfGuard.normalize`（`URI` 不认 `|`、`{}`、`[]`，直接传会误拒合法公网地址）。接线由 `WebToolsRenderWiringTest`（mock，CI 会跑）守着；真实浏览器用例在 `WebToolsRedirectGuardTest`，要带 `-Dawd.test.chromium=<浏览器可执行文件>` 才跑，`-Dawd.test.rounds=N` 重复 iframe 那几条。测 iframe 要用 `launch(playwright, true)` 强制隔离，产品参数下根本没有子目标，挂载那段代码跑不到。
  - 已知残留：① WebSocket 握手、WebTransport 与 WebRTC 的包仍会到私网（内容不回给模型）；② 不走 Fetch 的几种会盲发到私网（master 同样有）：speculation rules 的 `prefetch` / `prerender`（Chrome、Edge 直连与重定向都发；headless shell 只有 `prefetch`），整页被丢弃；`<link rel=prerender>`（Chrome、Edge 每页 1 个，headless shell 不发），直接指向私网的整页被丢弃，指向公网地址再重定向进私网的看不出来，**不丢弃**；FedCM 的 `configURL`（2 个请求），整页被丢弃；③ 浏览器自己解析 DNS，重绑定没有防；`refusalAlongRedirects` 同样没钉地址，但不读正文（`fetchWithoutBrowser` 直连时钉在校验过的地址上）；④ 走代理 / fake-IP 时域名由代理解析，闸只能查字面地址；⑤ 若将来的浏览器不再认 `--disable-site-isolation-trials`：sandbox srcdoc 里的请求、独立 iframe 被移除或关浏览器那一刻停着的 keepalive 请求会盲发到私网（强制隔离时实测到），内容不回来。带着这个参数也不是只靠它：离不开的页面（跨站 iframe 的 `pagehide` / `unload` 死循环 + worker 不停发 keepalive）照常关浏览器时，每页放出 6–24 个盲请求（2026-12-22，Chrome 159；master 同一页 3–10 个直连，带重定向时约 5,700 个），内容不回模型；改为杀进程后 Chrome、Edge 159 各跑 4 轮为 0；只有取不到浏览器 pid 时才会重新出现；⑥ `refusalAlongRedirects` 让每个地址多被 GET 一次，一次性链接可能因此失效；⑦ 只靠 SharedWorker 或弹窗出正文的页面读不到正文；⑧ 单页超过约一万个请求时 Playwright 1.43 会丢掉导航响应对象，如实报错；⑨ docx 图片（`DocxImagePolicy`）：`data:` 图片没有张数上限，解码与渲染不计入 30 秒预算。
  - 实测（2026-12-22，Mac mini，本机回环服务；`WebToolsRedirectGuardTest` 全部 21 条）：headless shell 148、Chrome 159.0.8154.113、Edge 159.0.4402.72、Playwright 1.43 自带的 Chromium 124 最后一次完整运行各 21/21 通过；iframe 那几条另在 CPU 加压下各重复 20 轮，全过。这四种浏览器在产品参数下，跨站 / sandbox / srcdoc / data: / `Origin-Agent-Cluster` / `Document-Isolation-Policy` / 两层嵌套的 iframe 都没有独立出去（不挂子目标也是 0 命中）；强制隔离（`--site-per-process`）时不挂子目标会漏 14 个请求，挂上后除残留⑤外为 0。没有测 Windows，也没有测真实公网页面。

## Jev 折叠入口（dev-board#1366）

`DecisionAssistControl.vue` 在空会话和已有会话的输入区均默认收成「了解并使用 Jev」；原生 `details/summary` 支持鼠标与 Enter/Space，摘要始终显示启用状态。展开仅改变显示，不代表同意启用；原开关继续通过 `toggle` 和既有按用户隔离的偏好控制下一次发送，费用、数据范围与本地模型说明保留在展开区。回归：`frontend/tests/chat-presentation-ui/decision-assist.mjs`，使用真实 ChatInterface 和合成 HTTP，不代表调用真实 Jev。

## 桌面正常退出与重启接续（2026-10-19，dev-board#1356）

- `AgentRestartController` 只在 local-mode 注册，`/api/agent/restart/{prepare,abort,pending,resume}` 沿现有本机认证；prepare/abort 使用同一 attemptId，迟到 prepare 不得把已取消退出重新冻结。prepare 先封住新 run 与插话消费，再等当前模型/工具到下一次 runLoop 安全边界；不把 SSE 重连当作进程恢复。只有轮次真正暂停、运行态写透 DB 后才返回 ready。桌面此后才 flushDirtyEditors、停止服务和退出。
- 检查点放在原 inbox requestJson 的服务端 `_restartCheckpoint`，保留同 runId、完整模型消息栈及工具结果、原授权/模型/模式/技能、最初文档与当前文档、输出目录、检查与重试进度、助手消息行/思考轨迹、试用计量归属；正常恢复不重新保存 USER、不重发原请求、不重新执行已完成工具。仅本机 LOWA/纯对话参加，Office 原始正文隐私规则不变。检查点用于恢复的本地上下文在消费时删除；新用户轮替代旧任务时移除旧检查点，删会话沿 inbox 删除。
- pending/resume 重新检查用户、项目访问与 CLIENT 限制、账户指纹、原目标 ID 和已激活技能；技能集合变化不静默放宽工具权限。工作台打开原项目/会话/文档，等真正 editor ready 才调用 `ChatInterface.resumeAfterRestart(fileId, canResume)`；无目标始终传 null，不能偷带当前其他文档。SSE 建连失败不启动。检查点先原子消费再提交执行，重复请求不重跑；执行队列拒绝（尚未执行任何工具）恢复检查点供重试。新增内部恢复提醒要求回读当前稿、重建编辑器锚点，不能重放已完成修改。
- 退出被取消/保存失败时 abort 撤销本次意图；同账户且原 SSE 连接代次仍在时恢复本次已暂停任务，连接变化则保留检查点并返回 paused 数量由前端提示。`restartAdmission` 只负责入队与退出屏障，checkpoint 按 RunGuard 锁执行；不要恢复全局 this→inbox 与 inbox→this 的反向锁顺序。
- 边界：强杀/断电、工具错误或 ACK 不明、仍在流式写文档、尚未完成的后台任务不制造自动恢复承诺；正常退出等待超时应留在应用并允许取消退出，不盲重放副作用。AWAITING_INPUT/AWAITING_APPROVAL/PAUSED 启动后只恢复等待 UI；CANCELLED/FINISHED/ERROR 不自动恢复。多项目未显示的目标不能向当前编辑器发指令，保留待恢复入口。
- 验证：`AgentOrchestratorInboxTest` 使用真实编排器与脚本模型验证跨服务/编排器实例的完整工具结果续跑、同 runId/单 USER/单次已完成工具、错目标/项目/账户、取消与退出取消、迟到 prepare、新输入屏障；`AgentInboxTransactionBoundaryTest` 用真实 H2/JPA 验证检查点提交、带元数据请求反序列化、跨服务回读、消费幂等。运行状态、思考、打转、试用与并发轮次回归一并运行。这些不等于正式签名安装包、真实 LOWA 或外部服务跨升级 E2E 已验收。

## Office会话隐私（2026-10-16，dev-board#1316–1318）

OfficeConversationPrivacy在ProjectAiMessageService保存助手消息前移除tool_code/tool_output
原始载荷（含中断未闭合片段）；模型当前轮内存仍可消费完整工具结果，最终回复和用户主动输入照常保存。
MemoryPipelineService对OFFICE跳过自动摘要及后台同步，避免将SystemMessage活跃正文和ToolResult
另行转成长期记忆。用户显式写入的项目记忆仍是独立功能。删会话同步清Inbox/摘要/正文缓存；
启动迁移与hash缺失重传契约见office-addin.md。不要把清历史在线行称为擦除运维备份。

## 下一句建议（dev-board#1224，2026-10-12）

- 桌面 `ChatSuggestionControl` / `useChatSuggestions` 默认开启，用户+后端地址独立偏好。仅真实 SSE `bubble_end status=finished` 回调且面板可见、输入空时请求；历史恢复、等待回答/审批、取消、输入中不发起。开关说明披露额外用量，关闭不再发起；不承诺取消已经送出的模型请求。
- `POST /api/ai/suggestions` 与 `/{id}/feedback` 仅 local-mode 注册，沿现有 loopback/身份保护。`ChatSuggestionService` 校验会话归属与 FINISHED，最近 6 条×2,000 字符，剔除过程/工具/思考，不额外读取文档；模型由 `ChatModelFactory.suggestionModelId(浏览器 modelId, 本轮实际模型)` 定（本轮实际模型 = 编排器每次调模型前写进 `AgentRunStateService.noteTurnModel` 的 id，含智能路由与故障转移，只在内存）：本轮在零留存约束下（不知道是哪个模型也算）只用**这一轮的模型本身**、且要带得上 `zdr` 过滤，否则不发（所有者规则：这一轮的模型用不了就不发建议；不换零留存辅助模型，浏览器传的模型不参与）；百炼、本地模型与名单外的一轮照旧用所选模型。`getChatModel(chosen, timeout, cap)` 沿当前供应商，15 秒、256 output tokens、无工具/重试。过长或不合形响应丢弃，不让建议失败影响主对话。按用户+会话+源 assistant 消息+模型复用已生成建议，全局一次一个在途生成。
- 建议只在点击后回填或焦点在空输入框、无修饰/IME/重复键、无 @ 浮层时按 Tab 走现有发送路径；Shift+Tab 正常导航。点击可改写，收到真实 inbox 收执后才记反馈，失败保留草稿和关联供重试。5 分钟、换会话/身份/模型/文档、开始新轮、用户输入、隐藏页面时丢弃未使用建议；历史重载/回退也清理。
- `chat_suggestion` 是本机业务记录，不接遥测：记录建议 ID、源消息、真实 clientRequestId 与 accepted/edited/dismissed；后端从 inbox 已接收文字判采纳或修改，不信客户端自报。删会话/回退同步清理反馈，每小时清理 30 天前记录，最近 3 条同用户同会话反馈供后续建议调整。反馈不是事实正确性判定、不是自动训练；中英隐私说明与界面一致。Web/Office 暂无该入口。
- **名字、文件名、金额要有依据**（dev-board#2821，`SuggestionGrounding`，纯函数）：建议里的每个具体指称都得在最近 6 条可见文字、案件名、文件名（≤2000 个）或本轮当前文档（`AgentRunStateService.noteTurnDocument`，组装时顺手记下，只留 4 个会话）里**整个**出现过，否则整条丢；认不出的词按名字算（中文、英文都是；别的外文只查大写词与没有大小写的文字）。中文按词表判词界（名字前面要挨着词表里的词；后面只有「姓＋一字」这种可能没写完的人名才查），文件名与带数字的不分大小写，称呼与机构（`[title]`/`[org]`）前面不是列出来的词就要整名有依据。通用词靠 `ai/suggestion-common-words.txt` 放行，**不许往里加人名、公司、地名或公司名常用字**；建议变少先看是不是缺通用词。最多看 20 万字符、200 毫秒，超了就丢。项目文件的正文不读。
- **AI 改动被拒绝 / 撤销 / 退回后旧建议作废**（dev-board#2793）：所有入口都发 `awd:ai-changes-withdrawn`（`utils/aiChangesWithdrawn.js`；编辑器命令统一在 `zetaOfficeEditorEndpoint` 判，引擎自带的 Ctrl+Z 与右键「拒绝修订」由 worker 发 `undone`），聊天面板立即清掉并 `POST /api/ai/suggestions/withdrawn`（带会话 id），工作台另带 `projectId` 报一次（重启后、点了「新对话」后没有打开的会话也能记；上次撤回后没有新消息就不再写行）。后端按案件记一行 `outcome=withdrawn`（`conversation_id=project-<id>`，删案件时一并删；不调模型、不重新生成）。只有**之后新开始的轮次**算数，即 USER 消息的 id 和 `createdAt` 都晚于标记（分叉与回退存档会给旧消息新 id、保留原时间，只看 id 会放过）：撤回时还在写的那一轮不给建议，更早的话不送给建议模型，里面的数字和名字只有当前文档、案件名、文件名里还有才算依据。AI 自己在一轮里撤销、拒绝（命令带 `params.__agent`）不发。律师在确认卡上点了执行的两种恢复照发：AI 版本恢复在 `projectVersionAction` 收到成功回执且有受影响文件时发；`doc_restore_checkpoint` 由后端在 reload 指令上带 `lawyerConfirmed`（一次恢复多份文件只带到第一份重载成功为止），「撤销本次 AI 修改」走同一条指令但不带（聊天面板自己发）。插件面板的 `doc.exec` 撤销 / 拒绝由 `PluginPane` 自己发。已知缺口：在对话里打字说「撤销刚才的修改」不发，和 AI 自己纠正分不开。版本操作只由退回到某版、丢弃工作、放弃一稿的调用处发，不放在共用的 `onVersionReloadFiles` 里（拉同事版本、合并、尽调导入也走它）。新增「收回 AI 改动」的入口要接上这个事件。
- 回归：`SuggestionGroundingTest`、`SuggestionGroundingReviewProbeTest`（复核者的探针，预期不许为过数而改）、`ChatSuggestionRepositoryTest`、`ChatSuggestionForkTest`（真 H2 + 真分叉 / 回退存档）、`node --test tests/chat/suggestion-withdrawn.test.mjs`、`ChatSuggestionServiceTest` + `ChatModelFactoryTest`；`node tests/chat-presentation-ui/chat-suggestions.mjs` 使用真正 ChatInterface、SSE 和键盘与合成模型/HTTP，覆盖 Tab/IME、修改、失败重试、迟到/换会话/身份、开关与 320px 双主题。合成响应不能证明真实模型建议质量或正式客户端表现。

## 文档流式写入后的书面汇报（dev-board#1392，2026-10-21）

正常结束的文档正文流若确有正文、却缺少非空 `<final>`，`AgentOrchestrator` 补一次 `documentSummaryOnly` 回合：不下发工具，输出先缓冲验证，再统一发为聊天 final；原生或 XML 工具、协议产物与截断输出不执行，改发未能生成完整说明的提示。错误不重试总结；原取消、提问、审批与正文截断分支优先。标志随重启快照保存，新插话清除。服务端发出正文不代表编辑器保存/回读成功，汇报提示保留该证据边界。汇报回合仍不可用（空白、两次都是工具调用、截断、带标记）时改发事实性兜底（dev-board#2255，20 语种 `SUMMARY_FALLBACK`）：只说确定的事——正文发往了哪份文档（后端只知道已发出，不知道编辑器已写入）、AI 没有生成修改说明、请浏览全文核对，保存情况以编辑器自己的保存状态为准；也不声称已回读。只重试一次，不加第三次调用。
**「已保存」只在能证明时说（dev-board#2262，方案 A）**：落盘时间不够（流式中途开始的导出可能在写完之后才落盘却不含最后几笔）。编辑器随每次保存上传 `editSession`+`editGen`（导出那一刻读的编辑代次；`editSession` 每次装载文档/每个 worker 新生成），随每个 AI 命令结果与 `doc_stream_end` 的冲刷回执上报同样两项。`EditorBridgeService.lastWriteMark(cid)` 记本轮最后一笔写入（`WriteMark`；命令发出/流式开始即记为未知，回执带代次才变已知，迟到回执不覆盖更新的写入，`clearForNewRun` 清掉）；`ProjectFileContentService.savedThrough(fileId, editSession, editGen)` 只认**完整**保存（失败、STALE_SAVE、分片未完都不记）。`AgentOrchestrator.summarySaveConfirmed`：活跃文件 + 同一 editSession 的已存代次 ≥ 最后写入代次才发 `SUMMARY_FALLBACK_SAVED`（20 语种），否则仍是中性文案；旧编辑器（无代次）、另一份文档、编辑器重启/重载前的会话、未到的回执一律中性。**有界等待**（`awaitSummarySave`，仅兜底路径，`summarySaveWaitMs`=20 s、每 200 ms 查一次）：轮次保持打开、不发 bubble_end，输入框照常可用（此时发送 = 对本轮插话）；保存覆盖即说「已保存」，到时仍中性。用户停止、有插话待处理、轮次被替换、页面 SSE 断开、回执已无可能证明（旧编辑器/冲刷失败，`EditorBridgeService.mayStillProveWrite`）立即结束等待。兜底文字落在本轮气泡、插话之前。内存态，后端重启后中性。local-core 内容协议（默认关）经 `X-AWD-Edit-Session`/`X-AWD-Edit-Gen` 头与 `LocalCoreContentHttp.onSavedEditGen`（`LocalCoreApplication.onReady` 接到同一个 `recordSavedEditGen`）接上。回归：`AgentOrchestratorDocumentSummaryTest`（saveCovering…/saveExportedBefore…/saveOfAnother…/saveFromAnEarlier…/noReceiptGeneration…）、`EditorBridgeServiceTest`、`FileContentCoordinationTest`、`LocalCoreContentHttpTest`、前端 `tests/project-home/save-edit-gen.test.mjs`。
等待覆盖保存期间（dev-board#2407）：后端先发 `save_wait {"waiting":true}`、结束时发 `{"waiting":false}`，`useAgentStream.saveWaiting` 让聊天区显示「正在确认文档已保存…」（`chat.saveWaiting`，20 语种），bubble_end/error/cancelled 时也清掉；已有覆盖保存时不发。流式收尾回执最多等 `EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS`（12 秒，页面自己的冲缓冲上限 10 秒加余量），不回的旧页面因此不会撑满 20 秒等待。

`useAgentStream` 在 `doc_stream_end` 先冲正文尾部缓冲、再解除正文抑制并删除临时占位；同轮提前来的 final 也删除占位，异步编辑器失败仍追加可见通知。`chatTimeline` 在占位删除后回退文本索引，防短总结落在旧位置。历史裸文档正文去重未在本次扩展；旧会话无 final 不会被自动补写。

验证：`AgentOrchestratorDocumentSummaryTest`、`AgentStreamHandlerDocumentFinalTest`、`frontend/tests/project-home/doc-stream-summary.test.mjs` 与 `frontend/tests/chat-presentation-ui/doc-stream-summary.mjs`（真实 ChatInterface + 合成 SSE）。现场与验收边界见 `docs/dev-notes/verification/2026-10-21-doc-stream-summary-1392.md`；未发正式包，不代表用户客户端实模复测。

## XML 兜底的流式正文与调用同条（dev-board#1971）

流式协议要正文在 doc_start_stream 之后的**下一轮**，可文字调用的模型（默认 Qwen 路由实录 2/2）常把 `<process><tool_code>doc_start_stream(…)</tool_code></process># 律师函…` 一口气写完：工具执行时正文已流进聊天，下一轮没有正文，文档留空，只剩「内容没有写进文档」提示。`AgentOrchestrator.writeBodyAfterStreamCall`：XML 分支里 doc_start_stream 成功且已进流式模式时，取该调用之后（`XmlToolCallParser.textAfterCall`）编辑器可见的文字（`AgentStreamHandler.editorVisible`，与编辑器流同一套隐藏标签），非空就作 `doc_stream_data` 补写并收流（`doc_stream_end wrote=true`），工具结果附 `DOC_STREAM_BODY_WRITTEN` 让模型只做简短汇报；没有正文时不动，照常等下一轮。回归 `AgentOrchestratorXmlStreamBodyTest`。

## 试用回合归属（dev-board#1166，2026-10-10）

`launchTurn` 在入执行队列前把当前账户指纹写入 `RunGuard`，收尾原样交给 `TrialTurnMeter`；不得到异步上报时才取当前账户。换账户则放弃旧回合，发送与账户切换共享锁；server 未接 per-user 试用上报前停用机器级计量。接线测试 `AgentOrchestratorTrialHookTest` 验证入队捕获与收尾传递，账户/缓存契约见 licensing-billing。

## 清单首发与状态更新耗时（dev-board#1130，2026-10-07）

本机 0.53.1 日志出现首轮约 158 秒后才写清单，下一轮约 212 秒只调用 `todo_write`；未发现重复提交整轮或重复修改同段的证据。中英基底提示与 `TodoTools` 描述要求范围明确后、细读分析前先发简短步骤，不先推演全部修改；状态更新与下一已确定且不依赖中间结果的工具同次响应，保留澄清、结果依赖、实际完成、依据核验及最终回读边界。`ContextAssemblerServiceTest` 验真实组装与工具 schema 中的契约；提示测试不证明实模提速。编辑器 ACK 等待应与模型生成分开计时，不提前执行尚未完整生成的工具参数。

## 修订时点与交付边界（dev-board#1090/#1091，2026-09-30）

system prompt 的事实分级保留来源事实截止日，不凭系统当天或自填出具日外推后续状态；最终验证发生在最后一次实质修改之后。合同审查 skill 的范围/交付步骤约束不凭惯例代填正式出具日期、添加文书自身用途限制或出具者免责条款，并回读最终改动与相邻段落。此边界不限制用户已授权的合同交易条款审查。回归：`ContextAssemblerAskUserTest` 用真实组装器覆盖中英及澄清回答后的规则，`BuiltinSkillsTest` 核对中英 skill 加载；实模另验。

## 法律意见书技能路由（dev-board#1092，2026-09-30）

`legal-opinion-review` 独立于合同六遍清单：相关事实依据/缺口清单 → 正文与结论限定 → 来源时点 → 最终按清单回读。只审查不直接编辑，编辑范围与审查范围分开。`SkillRouter` 用本地规则在意见书主体命中后区分实质任务与纯机械编辑；并列错字/格式不排除实质审查，后置“仅限错字”限制修订，否定动作不当正向请求。不调用付费预选。当前自动匹配只读用户消息，未将 active filename 加入路由；通用“修订这个文档”仍需模型 `use_skill` 或手选。实质动词含 核查/核验/核对/排查/verify/cross-check（工作流卡片「法律意见书核查 · 底稿交叉核验与披露排查」自己的说法，漏了就点卡片也不激活，tutorial #146）；点内置工作流卡片时前端另把卡片的 skill id 随消息显式放进 `skillIds`（`ChatInterface.vue` 的 `pendingWorkflowSkillId`，草稿清空即作废；`useAgentStream` 把内置工作流的 manual 回执按 auto 展示），触发词只是兜底。`LegalOpinionSkillRoutingTest.everyBuiltinWorkflowCardPromptActivatesItsOwnSkill` 钉住中英四张卡片的默认句都命中自己的 skill。回归：`LegalOpinionSkillRoutingTest` 中英范围/否定/混合意图；`BuiltinSkillsTest` 校验真实工具名及 LOWA/Office 激活后的读取、编辑、澄清与计划工具。路由通过不等于事实核验质量通过，仍须真实模型验收。

## 意见书收尾补检（dev-board#1097，2026-09-30）

`OpinionCompletionCheck` + `AgentOrchestrator.runOpinionCompletionCheckOnce`：legal-opinion-review 生效且本轮**最初**用户指令过 `SkillRouter.requestsOpinionReview`（public static，同一判据无第二套）的 AGENT 轮正常完成时，服务端经 `SubAgentService.dispatch` 派**一次**固定只读 scope 的核验子任务（标志派发前置位，失败不重派），发现接回主助手核对后续一轮；skill 第 4 步已改为系统安排核验，主助手不再自行派同一种收尾核验。被新 run 取代或已取消时保守跳过（派发前后都查 isCurrentRun）；取消走 `handleCancellation`。目标绑定本轮最初活跃文档，子任务须先确认编辑器当前稿即目标，确认不了如实报未验证。用户指令（原指令 + 插话按序）只作范围数据；UX 局限：收尾前正文可能已流出，核验发现只在后续轮接回。回归：`AgentOrchestratorOpinionCompletionCheckTest`（真实编排器 + 脚本模型接线）。dev-board#1107：真机 0.51.3 复测仍出现「正文确定断言 + 仅加待核批注」，已强化 skill prompt 第 2/4 步（缺证时正文表述本身必须限定，批注不替代正文限定；缺证也不得反向得否定结论）与 `OpinionCompletionCheck` 的核验任务及接回消息（同规则，中英双语），测试断言生产注入消息与英文文案携带该规则。

补检目标绑定本轮最初活跃文件；无文件 ID 或已切到别的文件时不派发对子任务的付费核验，接回“未验证”让主助手定位并回读。LOWA 读取回执 `sourceFileId` 用于核对实际读取来源；不能靠文本相似度猜身份。原指令与后续插话按序保留，不截掉长指令尾部的范围限制。

dev-board#1107 后续完整来源探针发现：仅删“全部”仍保留无据交易关系，且把付款人误当作付款文件出具者。skill 第 2 步及补检接回规则改为：角色/关系无据时整条命题待核，或退回材料直接记载的最小事实；出具/签署归属须有明确署名、签章或原句支持，中英一致。`LegalOpinionSkillRoutingTest` 验实际技能注入，`AgentOrchestratorOpinionCompletionCheckTest` 验实际接回与只读核验提示；不改补检次数、模型或工具权限。一次完整合成来源、原始/当前草稿及固定发现的真实模型纠错复测修正了该样本残留；这是开发态生成探针，未验证自然请求取材、编辑保存或正式客户端 E2E，不代表总体通过率。

#1107 收尾（2026-10-01）：核验单位从“整句对一份文件”收紧为逐槽取证——复合命题拆成必要事实槽（主体角色/法律关系/标的/条件/时点各自独立），每槽须给出来源文件 ID 或名称 + 定位 + 原文引文及其能证明的最小事实；任一必要槽无直接证据即标「未找到」，不得用其他槽的有据合成整句有据；当前稿与对话自述只是待核命题、不填证据槽。`expectedOutput` 固定为逐槽短表契约；接回要求主助手对待核/冲突命题逐条明确处置（限定正文或保留待核），缺逐槽引文的发现按未验证自行回读。仍是一次有界只读核验，预算与 scope 不变。

## 澄清回答续轮（dev-board#1116）

W6（2026-11-14）：核验员曾编造不存在的来源文件（「股权关系说明.docx」「验资报告摘要.pdf」）。现在 ①任务附项目真实文件清单（`ProjectFileService.listRelativePaths`，ID + 相对路径，清单外即不存在）；②核验输出里的文件名/ID 按清单校验（`OpinionCompletionCheck.unknownSources`，后缀匹配防误报），不存在的在接回消息与过程卡前置「[系统校验]」，要求主助手视依赖发现为无效、不得据此修改/寻找/新建；③核验员改用本轮主模型（`SubAgentService.dispatch` 第 5 参 modelOverride，其余调用方不变）；④删掉无从满足的「LOWA 回执 sourceFileId 等于目标」要求——没有任何工具回该字段，核验员永远确认不了目标；编排器派发前已校验目标即活跃文档。回归同在 `AgentOrchestratorOpinionCompletionCheckTest`。
W6 后续（2026-11-14，#1595）：staging 卡片「有据 0 / 待核 24」——核验员一轮就交卷、**一次工具都没调**（本地复现：`[SubAgent] … tools offered=6 used=[]`，doc_get_document_text 明明在），编的命题被正则计成 24 项待核。现在 ①派发前服务端经编辑器桥读当前稿（与 doc_get_document_text 同源、最终文本、分页 ≤4 万字、带【段号】），附进核验任务，读不出就不派付费核验、如实接回；②`OpinionCompletionCheck.validateVerifierResult`：一次工具都没调 → 核验失败（卡片 UNVERIFIED）；每条整句判定「有依据」须引用核验员**经读文件工具实际读过**的底稿（`SubAgentResult.filesRead`，来自 extract_file_text/read_document 的 fileId；按 ID 或清单文件名对上），否则改判「待核实」并注明——只引当前稿段号或随手调一次工具再编结论都过不了；③`SubAgentService` 记每轮工具请求、越权拒绝、收尾时轮数/可用/实用工具与答案形状。地雷：qwen3.8-max 在子 Agent 里会不调工具直接作答（原因待下次 staging 日志定位）。回归：`OpinionVerifierGroundingTest`、`AgentOrchestratorOpinionCompletionCheckTest`（+3）、`SubAgentServiceTest.filesReadRecordsSuccessfulFileReads`。

`ask_user` 停机时，原请求范围（含依序插话）、自动技能与原目标身份写入既有 inbox 的 `requestJson` 服务端元数据；回答凭 questionId、会话、项目、用户匹配原快照，不接受客户端自报原授权。成功匹配原文档才消费快照，跨后端重启可恢复，同问题重复回答不再继承旧范围，新无关任务使旧问题失效。回答仍是新 run，步数与收尾补检次数按新 run 有界；核验目标保持原文件，回答文字按序加入范围。

桌面 `handleQuestionAnswer` 发送当前合格文档身份，并标 `staleBody:true` 让模型从编辑器读取实时稿；这只用于核对原目标，不能授权偷绑新打开文档。切文件/关闭原稿时在调用主模型前止步，保留未消费快照，提示重开原稿再发请求；旧客户端未传身份同样保守止步。回答明确只审不改或仅限错字时不派可能接回纠正的收尾补检。持久续轮只适用于已进入 inbox 的请求；普通裸 `<question>` 无匹配 id，不从任意历史猜原任务。

回归：`AgentOrchestratorOpinionCompletionCheckTest` 真编排器两轮脚本模型验证问答→原范围/目标→一次补检，以及切文件、只读/机械收窄；`AgentInboxServiceTest` 真实服务快照序列化、跨实例重载、身份/旧问题/重复回答边界；`frontend/tests/chat-presentation-ui/ask-user.mjs` 真 ChatInterface+SSE+问题卡点击核对发送 activeContext。脚本模型/合成HTTP回归不等于正式安装包实模复测。

## 系统提示瘦身（dev-board#1073，2026-09-29）

- 固定规则、能力片段与末位提醒分工见 `backend/src/main/resources/prompts/README.md`。基底与 enforcement 去重；只删被工具描述或末位提醒承接的判据。维护者 HTML 注释不进模型；占位与模型示例注释保留，加载器不做通用剥除。
- ASK 不拼能力片段，仍保留只读 memory 约束；AGENT/PLAN 仍拼。LOWA 不按当前文件类型拆片段，避免同轮切换文档后失去另一类型的指引。时间/阶段仍在缓存分界后，固定前缀逐字节稳定由 `ContextAssemblerServiceTest` 守住。
- Office 的全目录只留 `tools-office-*.md` 一份；Active Document 改为短指路，末位只留当前文档、原位修改、修订、批量替换与格式回读判据。Word 分页/超链接/页眉页脚/脚注尾注/图片/内容控件/属性也必须在片段中，中英同步，不能随 Java 目录一起丢掉。
- `ref_list` / `ref_read` 补入核心集：Office 跨文件硬规则要求先列后读，而 reference 无关键词预放回；`ref_edit` / `ref_open` 仍按需发现，权限边界不变。`ToolDisclosurePolicyTest.officeReferenceReadJourneyNeedsNoDiscoveryRound` 覆盖三个 Office 宿主。
- 锚点以 worker 的 `anchorBookmark` / `dropAiAnchors` 为准：通常随编辑移动、不是一次性，但切换/重开或清理会失效。`EvidenceAnchorService` 按引文建链也会清临时锚点，所以不能承诺“打开期间一直有效”；失效须重新查找。工具描述和中英片段统一此口径。
- `SystemPromptSizeReportTest` 用真实组装器报告五档 × 中英的固定块与 o200k token；token 口径不是各供应商的真实计费。`OrchestratorReplayEvalTest` 的组装器是 mock，只验证编排/工具披露，不证明瘦身后的模型质量；真实模型结果单独记录。

固定块实测（稳定段减合成内联正文，无 skill/附件/记忆；基线为 Claude 留存的 A 半前报告，瘦身后由 Codex 在接续工作树重跑，2026-09-29）。以下为 o200k token，**不代表供应商计费或缓存命中实测**：

| 会话 | zh 前 → 后 | en 前 → 后 |
|---|---:|---:|
| LOWA docx | 16534 → 7857（-52.5%） | 16268 → 7418（-54.4%） |
| LOWA xlsx | 16543 → 7923（-52.1%） | 16277 → 7474（-54.1%） |
| LOWA pptx | 16665 → 7879（-52.7%） | 16391 → 7430（-54.7%） |
| Word 任务窗格 | 11365 → 7553（-33.5%） | 11106 → 6931（-37.6%） |
| 纯对话 | 9980 → 6422（-35.7%） | 10160 → 6047（-40.5%） |

## 主动项目取材（dev-board#1076，2026-09-30）

- AGENT 实质性修订/起草依赖项目事实时，先复用已有正文与完整清单，再列出材料、沿补充/变更/履行关系读取同项目相关底稿；只按主体关键词命中原协议可能漏掉未重复主体名的补充协议；不必等用户逐份点名。只读取材可以先于澄清，修改仍限定在用户指定对象；错别字、格式、精确替换不触发全项目扫描。ASK/PLAN 的工具与审批边界不变。
- 实质性事实修订区分原始依据、用户明确事实确认与草稿主张；修订范围确认不能当作事实确认。查阅后仍缺证明，正文中的事实及结论须限定，不能只在聊天/批注提示；缺证不等于未发生，未来合同义务也不能误当作已履行事实。`clarificationReminder` 在 ask_user 回答后仍携带这一纪律（dev-board#1081），中英组装器及内置审查 skill 均有契约回归。
- `ContextAssemblerService` 的活跃文档禁令只禁止重新发现/打开已知目标，不能阻止列出其他参考；Office 产出去向限制只管创建/写入项目文件。Office 参考来源用对应 reader，不能把 `open:` / `desk:` 交给只查服务端项目索引的 `search_project_content`。
- `doc_list_project_files` 返回项目相对路径；与 `FileTools.dbPathIndex` 共用按父链构建的路径 helper，不暴露宿主绝对路径。缺失/删除/非目录/跨项目父节点停止，循环截断，清单仍保留每个存活文件 ID。
- `FileContextLoader` 的目录及预读正文显示相对路径，显式报告深度上限、已列文件数、成功预读、不可读和配额未读数量；数量指已列部分，不能称全项目已读。原深度 5、成功正文配额与字符上限保持。
- 文件夹整理边界（dev-board#1108）：上述路径以**附件目录**为基准，目录说明标明其 ID，不能直接当作 `move_files` 的项目根相对路径；移动前按目录 ID 从项目清单核对完整路径，不凭同名目录或宿主路径猜测。`ContextAssemblerService` 的中英末位批量整理规则要求默认在指定目录内分类、保留指定目录本身（变空也不删除）；确认分类方式不扩大该边界，用户明确移出、扁平化到指定父级或删除目录的指示仍按范围执行。未新增硬工具权限闸。`FileContextLoaderTest` 与 `ContextAssemblerServiceTest` 覆盖实际注入及配额耗尽路径；提示接线测试不证明实模遵守。
- CORE 不绕过 skill restrict：`contract-review` 需显式保留 `doc_list_project_files` / `search_project_content` / `ref_list` / `ref_read`，再按宿主过滤；不增加跨文档写入权限。`BuiltinSkillsTest` 用实际 skill + router + registry + disclosure 验证五种宿主。
- 验证：`ContextAssemblerServiceTest`、`ContextAssemblerAskUserTest`、`FileContextLoaderTest`、`DocumentEditToolsProjectFilesTest`、`BuiltinSkillsTest`；行为需另看真实模型已执行工具及返回正文，模型输出的工具样式文字不算执行，编辑器 ACK 桩不算真实 LOWA 修订成功。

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

## 外部支出准入（dev-board#1083，2026-09-30）

- 官方桌面云模型运行时统一 AWD_CLOUD；旧 OPENROUTER 配置与环境变量 Key 不能绕登录/余额，显式本地 OLLAMA 保留。
- `/agent/chat`、`/agent/ppt/generate` 在异步受理前 `ensurePaidAccess(userId)`；拒绝返回结构化账户信封，聊天直连 fetch 也必须识别，不能只等 SSE。
- 主循环、子 Agent 与文档分块解析每次生成前重新取得模型，校验当前账户/余额，不能沿用退出前的密钥实例。
- `ToolRegistry` 对付费工具的账户失败发送 `account_action_required`（JSON 机器码）；这是非终态通知，前端仅打开登录/充值框，模型收到“跳过此次操作、基于已有信息继续”的结果。流式模型自身余额耗尽仍为终态 `error`，载荷带 `reason=no_credits`。
- 具体余额、登录缓存与充值契约见 `licensing-billing.md` 地雷 23；本地免费能力不加账户门。

## 智能决策辅助（实验性，dev-board#824，2026-09-23）

- **一期范围只有工具类目预选**：TypeSafe Jev 读本次 `AgentChatRequest.message` 和当前可用工具的类目/名称，尝试减少下发主模型的工具说明 token 与总费用；不代替用户选择的主模型，不裁决法律结论、权限或工具执行成功。全流程研究过上下文筛选、摘要增量门控、子 Agent 交付检查，但未证明净收益，**未接入这些路径**。评估必须算上 Jev 自身耗时和费用，不能把减少输入 token 称为端到端提速；用户已接受成本与速度平衡、回复可能稍慢。
- **默认关闭、显式授权、每次发送冻结**：`AgentChatRequest.decisionAssistEnabled` 只接受 JSON boolean；旧客户端缺字段为 false。Inbox 的 `requestJson` 保存整份请求，排队/编辑/重新载入不得丢字段，重复 `clientRequestId` 保持原快照。前端 `DecisionAssistControl.vue` 在空会话与常规输入框下都显示开关和 On/Off 文案；偏好按服务器+用户分别保存，`ChatInterface` 在异步落盘/上传前冻结、发送前复核身份，`chatSubmissionState.mjs` 的重试指纹含开关与归属。重新生成是按当次选择发送的新请求。
- **出站数据最小化**：仅本次输入及可用工具类目/工具名送入 Jev；不为它额外附带历史、附件或文档正文。本次输入本身包含的粘贴材料仍属于发送范围。不得把整份上下文 `messages`、工具参数/输出、文档读取结果传给该判断。界面常驻提示 token/费用收益与等待取舍，展开说明交代数据范围；`legal/PRIVACY.md` 中英同步。辅助服务不记录问题/响应正文或供应商异常体。
- **候选与兜底**：沿用 `ToolDisclosurePolicy` 的核心工具与类目、现有权限/客户端能力/skill 约束；只有已有安全 `list_tools` 发现路径时才缩小披露范围，并保留后续类目展开能力。低置信、未知类目、无效响应、超时或不可用回到原工具路径；预选不等于授权，不得把原本不可见/无权的业务工具放回来。静态渐进披露总开关与本次 Jev 授权分开，关闭 Jev 仍保留系统原有行为。
- **生命周期与限额**：`DecisionAssistContext` 属于单次提交，不能跨会话/轮次共享；`DecisionAssistService` 无重试，单次总等待上限 2.5 秒（包括排队与凭据解析），队列有界。停止、轮次被替换或新的 steer 到达时撤销当前预选，不将迟到结果应用到新上下文；queue 保留自己的请求快照。迟到/失败判断不阻断原回复，也不能悄悄再次尝试。收窄工具后主模型仍可通过 `list_tools` 展开需要的类目。
- **通道/计费**：仅当前 OpenRouter 平台或 BYOK 通道可用（国际站平台通道还要求 `platform.intl.only-providers` 里有 `typesafe/jev-1.13`，没有就不发、按原工具路径走，dev-board#2820），本地 Ollama 不外发，不为 Jev 自动换供应商。关闭时在凭据解析/平台 Key 配发前短路，零 Jev 请求/费用；开启但本次不适合预选（如 ASK）同样跳过。平台用既有累计用量对账，BYOK 可记 Jev 返回的实际 cost；不要把平台累计差额与 Jev 响应 cost 叠加双算。主模型选择不变。
- **验证入口**：`frontend/tests/chat-presentation-ui/decision-assist.mjs` 用真实组件+合成 HTTP 验开关、键盘、窄窗、中英、POST/queue/steer/重新生成、发送期间切换及身份隔离；`frontend/tests/project-home/decision-assist-preference.test.mjs` 验默认关闭/脏值/重试。后端须覆盖 DTO 严格布尔、Inbox 持久化、候选收窄/发现兜底、取消/迟到、默认零调用及平台/BYOK/本地边界；不能只用 POST 字段存在断言代替执行链验证。真实模型对照只用合成材料，比较完成质量、端到端总耗时和完整费用。

## AI 新建文件的默认位置与拖拽（dev-board#1181）

产品内子代理透传父轮 defaultOutputFolderId，但不继承父技能 runId/披露状态。聊天新增文件拖拽须配对发既有 file-drag-start/end 信号；否则目录节点可接收，根空白/空树却不会显示或接收投放。

`pdf_to_word` 独立沿用源 PDF 的可见目录（省略 parentId），显式目录优先、0 明确根目录；目录解析在同轮转换幂等 key 之前完成。它不继承后来打开的参考文档目录。

`GeneratedFileLocation` 是新建落点策略；`ToolRegistry` 只对白名单
`write_file/write_docx/doc_start_stream（fileId 为空）/sheet_create_file/pptx_generate` 在反射绑定前解析目录。
显式正 folder ID 优先，`0` 明确表示根目录；省略/null 用本轮启动时从活跃文件查到的可见源目录，无有效源文件才回根。
`RunGuard.defaultOutputFolderId → ToolContext.defaultOutputFolderId` 固定此默认值，后续 `doc_open_file` 看参考材料不改变它。
只继承同项目、未删除、真实文件的父目录；隐藏 `.stagezone/__staging_area__` 及其后代不作为默认。
显式/已冻结目录已失效或跨项目时返回错误，不悄悄换位置；既有文件编辑、移动及 PDF 衍生工具不适用本策略。
目录先解析再进入工具，因此 `newDocxKey` 使用真正目的地；PPT 配置弹窗也拿到已解析目录。

`write_*`、新建流式 Word 和新建表格返回成功 JSON，`db_id` 是数据库身份，`file_path` 只输出项目内相对路径。
`file_change` 对此白名单仅从成功 JSON 的整数 db_id 查同项目有效文件，回传冲突改名后的真名/id，绝不按名字反查；事件另带 projectId。
聊天“新增”清单只有同项目且有真实 id 的项可拖：两种既有 MIME `application/x-checkba-file/text/checkba-file-json`
与 global fallback 都使用 `{fileId,projectId,name,fileType,source:'chat-generated'}`。旧历史缺 id/projectId 不可猜着拖。
FileTree 沿既有移动 API 处理落点；dragend 清理本来源 fallback，避免下一次拖错。
验证：`GeneratedFileLocationTest`、`AgentOrchestratorFileChangeTargetTest`、`generated-file-drag.test.mjs`、
`node frontend/tests/chat-presentation-ui/generated-files.mjs`（隔离 Chromium、真组件和原生拖拽，HTTP 合成，无模型调用）。

## 后端日志只记长度（2026-12-23）

回答、提问、工具参数与返回、搜索词、查询对象、文件名与路径、网址写日志一律用 `util/LogSafe.chars(…)`（有编号就只记编号），debug 与 trace 同样；处理这些内容的地方记异常用 `LogSafe.trace(e)` / `LogSafe.why(e)`（只留类型与位置，说明文字里常带文件名）。服务商报错用 `LogSafe.upstream(…)`：只写状态码、错误码、错误类型、额度来源、请求编号、供应商（错误码由已知词拼成、供应商在名单里才写，否则「格式不符」「未知供应商」），另有一行 `Model call refused`（后台调用是 `Background model call failed`）带模型、失败类别、耗时，前者还有 `refusal=`（provider_terms / no_endpoints / region，`scripts/eval/refusal.mjs` 靠它认「这个模型在本出口用不了」，改字段两边一起改）；报错正文从不写。网页请求失败（`GlobalExceptionHandler`）记方法、路径模板、类型与固定字段，不记原始路径与异常说明。工具参数里只该有几种取值的用 `LogSafe.choice`、编号用 `id`、日期用 `date`：核对过才写，新增取值要加进 `LogSafe.CHOICES`，忘了只是少写一个词。账号名、显示名、手机号、邮箱（遮住一部分也算）不写，只写用户编号。第三方库自己写的日志在 `application.yml` 的 `logging.level` 关：langchain4j / openai4j（重试时把报错正文整段写出来）、Hibernate `SqlExceptionHelper`（数据库原话带字段的值，错误码与 SQLState 由 `SqlErrorCodeLogFilter` 放行）。`Detected Native Tool Requests` 只剩工具名。评测对拍要的原文走 `util/EvalTranscript`：默认关，只认 java 命令行上的 `-Dawd.eval.transcript=true`（`scripts/eval/model-matrix.mjs` 自带），配置文件、环境变量、日志级别都打不开，`JAVA_TOOL_OPTIONS` / `JDK_JAVA_OPTIONS` / `_JAVA_OPTIONS` 任一非空时一律不开；打开时启动日志有一行 WARN，原文会进后端日志，反馈附带的日志末尾也会带上，**仅限评测环境**，正式包与部署脚本不许带。回归 `LogLengthsOnlyTest`、`ToolLogLengthsOnlyTest`、`ErrorBodyLogTest`、`SqlErrorLogTest`、`LogSafeTest`、`EvalTranscriptTest`。

## 关键文件（后端包根 backend/src/main/java/com/checkba/）

**编排核心**
- `controller/ai/AiAgentController.java` — 主入口（/api/agent）：GET /connect/{cid}（建 SSE）、POST /chat（异步 200）、POST /cancel/{cid}、/history/rollback、/tasks/active、/ppt/generate、**POST /subtask/cancel**、**POST /tasks/cancel**。**对话只有这一条链路**。
  - **任务级取消（长任务可控）**：`POST /api/agent/subtask/cancel` body `{conversationId, subtaskId}` 停一个 `dispatch_subtask`；`POST /api/agent/tasks/cancel` body `{conversationId, taskId}` 停一个后台任务（PPT 生成等，接的是早就写好却零调用方的 `BackgroundTaskService.cancelTask`）。返回 200 `{"status":"ok","message":"正在停止…"}` / 404「已经结束，无需停止」/ 403 无权。**两层鉴权**：控制器判 `canUseConversation`，服务再判「这个 subtaskId/taskId 确实登记在这个会话名下」——少一层就能拿自己的会话 ID + 猜到的 ID 去掐别人的任务。**这两个端点不打 `AgentRunStateService.mark`**：掐的是一个子任务/后台任务，会话仍是 RUNNING、主循环继续跑（PR#173 要求的状态点只针对轮次终态）。**文案只许说「正在停止」**：`future.cancel(true)` 打不断阻塞的 HTTP 读，子 Agent 用持久取消位在模型回包后和每次工具前检查，最坏仍会消耗一次在途 LLM 调用，但迟到响应不得再派工具；后台任务取消更只是簿记 + 广播，pptx-service 那边照样跑完落盘。子任务被停后回喂模型的文案明说 "stopped by the user, do NOT dispatch again automatically"——否则模型下一轮立刻重派，用户看到的是「点了停止反而又跑起来」。
  - **`/ppt/generate` 的 runAsync 现在会落一条 ASSISTANT 消息**（原来整段成功文本被丢弃：文件生成了但历史里一个字都没有，主 Agent 下一轮不知道这个文件存在、刷新页面用户也看不出发生过什么）。走契约 D 双通道：`content` = 工具原样全文（fileId / PPTX 服务项目 ID / 可编辑与否都在里面，模型需要），`displayContent` = 一句人话。落库失败只 log。
  - **`POST /chat` 的 `skillIds`（可选字符串数组）= 用户主动选择的 skill，本轮强制生效**（`AgentChatRequest.skillIds`）。与触发词自动命中取**并集**；无效 id（不存在/已停用/所属插件停用/当前应用语言不可用）静默忽略——SSE `skill_update` 下发的是真正生效的清单，用户看得见它没被点亮。**无状态**：后端不持久化，前端每次请求携带。旧字段 `pinnedSkillId` 已 `@Deprecated`，语义收编成「只有一项的 skillIds」（仍受理，供不发 skillIds 的存量客户端）。ASK 模式下整体不参与。
    - **必须同时注入 prompt 与参与工具可见性**——这两件事的判据现在同源收敛在 `SkillRouter.activateForTurn`。旧的 pinnedSkillId 静默 bug 就出在这里：编排器按钉选裁工具，而 `ContextAssemblerService` 自己又 `match(userPrompt)` 重新匹配了一遍，于是钉选的 skill 被裁了工具却拿不到 prompt。**组装器一律读 `skillRouter.activeSkills(conversationId)`，不许再 match 一次。**
- **契约 D「发送内容 ≠ 显示内容」**：`model/entity/ProjectAiMessage` 的可空列 `displayContent`（TEXT，ddl-auto 自动建列）。**语义红线：模型永远只看 `content`，用户看 `displayContent`、为空回退 `content`**——`ContextAssemblerService` 的历史栈与所有上下文组装一律读 `content`，一个字都不许改成读 `displayContent`（否则模型丢掉计划审批卡回喂的修订版全文、PPT 结果里的 fileId 这类它真正需要的细节）。写入口：`ProjectAiMessageService.saveMessage(...)` 的六参重载（五参版本 = displayContent 传 null；另有七参版本再带回退定位键 clientRequestId，见下文「回退」一节），空白一律归一为 null——「缺省 = 与今天行为完全一致」是存量兼容前提。请求侧：`POST /api/agent/chat` 可选字段 `displayText`；读侧：`GET /api/ai/history` 直接序列化实体，自动带上 `displayContent`，前端渲染 `displayContent || content`。用途是「点一个按钮时用户气泡里不该出现代拟的机器口吻长句」（病灶：计划审批卡把「我已修订计划（共 N 处改动…）」当用户消息发出去）。
- `controller/ai/AiChatController.java` — 已不含任何对话端点，只剩会话周边：`GET /history`、`GET /conversations`（合并 AgentRunStateService 运行状态）、`GET /conversation/{id}/metadata`、`GET /config`、`POST /export-docx`。**v1 同步端点 `POST /api/ai/chat` 已于 2026-08 供应商三档改造中删除**，连带 `AiChatService`、`MultiModalContentService`、`GeminiChatLanguageModel`、`GeminiCacheService` 与三个 DTO（AiChatRequest/AiChatResponse/AiChatContext）。删除依据：端点虽仍映射，但前端唯一调用方（project-overview.vue 的 handleAiSend）在 AI 面板换成 ChatInterface 组件后模板里已无任何绑定，且 `api.js` 的 payload 还漏传 contexts 与 assistantId——双重死。随之废弃的 system_setting 键：`ai.systemPrompt.OLLAMA`、`ai.systemPrompt.GEMINI`（唯一读者是 AiChatService，且它按**模型名字符串**而非 provider 选 key，所以那两个 admin 提示词 tab 对全部通道早已失效）。**今天真正生效的 system prompt 由 `ContextAssemblerService` 拼装、provider 无关、admin 无入口。**
- **项目级会话列表（2026-08 项目概览页 A 期）**：`GET /api/projects/{projectId}/conversations`，控制器在 `controller/ProjectOverviewController.java`（**不在 ai 包下**——它是概览页那一组端点之一），业务落既有 `service/ProjectAiMessageService.listProjectConversations(...)`（**`com.checkba.service`，没有 `.ai` 子包**；放这里是为了就地复用它的 private `cleanTitle` / `extractPreview` / `truncatePreview`，不新起服务）。仓储是新增的 `ProjectAiMessageRepository.findProjectConversationSummaries(projectId, before, beforeId)`，**与既有 `findConversationSummaries` 并存、后者一行不改**（那条服务 `/api/ai/conversations`，动了会牵动整个 AI 面板）。
  - **与 `/api/ai/conversations` 是两条独立通道，别合并**：既有那条是 user-scoped（同时按 projectId 与 userId 过滤，「我在这个项目里的会话」）且返回**裸数组**；新这条去掉 userId 条件变成「这个项目的全部会话」且返回**信封** `{code:0,data:{conversations:[...],nextBefore,nextBeforeId}}`。
  - **可见性是分层的，这是唯一的语义变更**：**只放开列表层**（title / lastMessage / updatedAt / runStatus / ownerUserId / ownerName），**正文层一行都不放开**——正文仍按 `ProjectAiMessageService.canUseConversation` 判权。放开正文正是 2026-08 安全审计修过的那类问题，不要顺手做进去。
  - **鉴权口径是全站的 200 + code，不是 401/403**：`AuthController.getUserIdFromSession(sessionId)` 为 null 时抛 `IllegalArgumentException("未登录")`，由 `config/GlobalExceptionHandler.java` 统一转成 **HTTP 200 + `{"code":4010,"message":"未登录"}`**（PR4-0：未登录统一 code=4010——handler 对 `UnauthorizedException` 恒回 4010，对 `IllegalArgumentException` 仅当 message **恰为**「未登录」「请先登录」两个字面量时回 4010，其余仍 code=1；全站 90+ 端点同一口径，前端 `services/api.js` 的 request 包装器只认 `code === 4010` 清会话/跳登录，不再做「登录/未授权/请先」中文子串匹配）。**关键是不许像 `/api/ai/conversations` 那样静默返回空数组**——那让人以为「没有对话」而不是「你没登录」。再过 `hasReadPermission(projectId, userId)`（注意参数序 projectId 在前），失败抛「无权访问该项目」。**不拒 CLIENT**（列表层按项目全员可见是产品决策）。
  - **runStatus 读表不读内存**：批量走 `AgentRunRecordRepository.findByConversationIdIn`（防 N+1），**不读 `AgentRunStateService` 的内存 Map**。既有 `/api/ai/conversations`（`AiChatController.java:99-102`）用的是内存态，进程重启后全变 null；概览页要把全部历史铺开，用内存态会整片显示无状态。两个端点因此可能对同一个会话给出不同的 runStatus，**这是有意的、不需要对齐**。
  - **分页是复合游标，不是单字段**：`ORDER BY MAX(m.createdAt) DESC, m.conversationId DESC`，`HAVING (:before IS NULL OR MAX(m.createdAt) < :before OR (MAX(m.createdAt) = :before AND m.conversationId < :beforeId))`，响应同时回 `nextBefore` 与 `nextBeforeId`，下一页两个都要带。**只用 `MAX(createdAt)` 一维会永久丢条**：同批导入 / 同毫秒落库 / MySQL 秒级截断都会让两个会话的 `MAX(createdAt)` 完全相等，翻页时其中一条再也看不到。
  - **limit 只能在 Java 层做**：这条 JPQL 用了 4 个标量子查询 + GROUP BY + HAVING，套 `Pageable` 会逼出手写 countQuery 或两段式。服务层取全部汇总行后 `stream().limit(limit + 1)`，第 limit+1 条存在即 hasMore，游标取第 limit 条的 `(updatedAt, conversationId)`。
  - **前端不许再清洗一次**：title / lastMessage 已由服务端过 `cleanTitle` / `extractPreview` / `truncatePreview`，概览的 `ProjectNextPane.vue` 不许再剥标签、不许再截字数（仓里已有两套并行漂移的正则，不许出第三套）。两个已知展示形态要有兜底：`lastMessage` 可能是**空串**（`extractPreview` 对以 import/def/function/class/const/let/var/public/private 开头的正文直接返回空串，服务端此时回退到用户第一条消息，**回退条件只判空串、不判长度**——「已核对」「好的」是合法短回复），`title` 可能是字面量**「新对话」**（清洗兜底与 LLM 起标题失败写库同文案，前端无法区分）。
  - **点开一条历史 → 进工作台并打开它**：概览页 `reLaunch` 到工作台时带 `conversationId` query，工作台 `onLoad` 读到后调既有 `loadHistoryChat({ conversationId })`（`pages/project-overview/project-overview.vue:4729`）。那个方法内部要 `$refs.chatInterface.loadMessages(...)`，**必须在 mounted 且 AI 面板已渲染之后调**；它同时会清掉该会话的未读蓝点、并带竞态防护（快速切换时丢弃已不是当前会话的旧响应）。概览页本身**绝不内嵌 ChatInterface**——`loadHistoryChat` 是完整切换会话，会在用户还没进工作台时就抢占当前会话。
- **「智慧助手」（AiAssistantConfig / AiAssistantService / `GET /assistants`）已于 2026-08-19 整体移除**：生产库 `ai.assistants` 只有四条从未被真配置过的远古脚手架默认值，功能从未生效——`assistantId` 在前端 `useAgentStream.sendMessage` 组装 payload 时就被丢弃，后端从不消费。裁决为不做数据迁移的干净删除；system_setting 里遗留的 `ai.assistants` 行不清理（不读不写即废弃）。
- **conversationId 服务端签发**（安全审计遗留 + Office 插件 Phase D）：`controller/ai/ConversationIssuanceController.java` `POST /api/agent/conversations` body `{projectId}` → `{"conversationId":"conv-<毫秒>-<16位随机base64url>"}`（鉴权 + hasReadPermission）。登记簿 `service/ai/ConversationIssuanceService.java`（内存 Map，惰性 24h 过期）；`ProjectAiMessageService.canUseConversation` 开头先查登记——签发给谁就归谁，关掉「空会话首条消息落库前任何登录用户可抢占」的窗口。开关 `security.conversation-issuance-required`（默认 false）：true（官方云配）时**尚无消息**的未登记会话一律拒绝（已有消息仍按 DB 归属，进程重启丢登记不影响历史）；local-mode 恒不强制，桌面自造 conv-毫秒 ID 流程不变。
- `service/ai/AgentOrchestrator.java` — 编排器：持久化 inbox 受理、每会话串行消费、工具边界插入新指令。旧的普通 30 轮/过卷 120 轮/subagent 6 轮固定上限已移除；2026-11-11 起 `RunBudget` 只做**隐形提醒、从不暂停**（第 15 个工具轮提醒一次，撤销/重做第 3、6 次各提醒一次，见下文「轮数提醒与撤销打转」）；每 64 轮切出同步调用栈，保留取消、超时、资源并发、压缩及真实无进展暂停。`StuckDetector` 同时比较工具调用与结果，变化中的轮询不按重复失败处理。详见下方 2026-09-10 契约。
- `service/ai/AgentStreamHandler.java`（493 行）— StreamingResponseHandler：token 流→SSE；<bubble_type>/<artifact> 边界解析缓冲、编辑器流过滤、token 用量上报。每次 runLoop 新建实例。
- `service/ai/AgentRunStateService.java` — 每会话运行状态登记簿：RUNNING/PAUSED/AWAITING_APPROVAL/**AWAITING_INPUT**/FINISHED/ERROR/CANCELLED/**INTERRUPTED**。内存 map 是快路径，同时写透 `agent_run_record` 表（entity `model/entity/AgentRunRecord`，ddl-auto 自动建表；DB 写失败只 log 不阻断）。**新增终止分支必打状态点**（PR#173 状态机契约）。
  - **AWAITING_INPUT = 模型反问（`<question>` 标签）等用户回答**，SSE `bubble_end` 的 status 字面量是 `awaiting_input`。刻意不复用 AWAITING_APPROVAL：会话列表要把「待回答」与「待审批」显示成两种文案。停机语义与审批完全一致——答案是**下一轮普通用户消息**，不做阻塞式挂起（工具分发在流式回调线程上，撞 600s callTimeout 与 180s 看门狗；用户关掉 app 明天再来那一轮必死）。
  - **新增停机/终止状态必须同步四处**（漏一处是静默故障，AWAITING_INPUT 那次就漏了第四处）：① `service/telemetry/TelemetryTurnTracker.TERMINAL`（不加则 ai.turn 轮次永不闭合）；② `office-addin/taskpane/lib/chatSession.js` 的状态分档（**不是**单一 stillRunning：`generating` 置 streaming（输入框仍可用，但发出去的是插话 steer）/ `awaitingUser` 不置 streaming、给 notice，下一条是新一轮——任务窗格没有「继续」按钮，把等人类的状态并进「仍在跑」会把输入框永久锁死）；③ `frontend/src/composables/useAgentStream.js` 里 bubble_end 的 status 解析（**有两处**：无气泡兜底分支与正常分支）**外加 run_state 分支**，共三处；④ 会话列表的状态文案表与圆点判定，具体是 `pages/project-overview/project-overview.vue` 的 `convStatusLabel`（文案）+ `convDotClass` + `historyBadge`（圆点）与 `ChatInterface.recentDotClass` ——**文案表最容易漏**，只加圆点的话新状态在列表上和「待审批」长得一模一样，等于新状态白加。
  - 启动回收（`AgentRunRecoveryService`）只捞 RUNNING（→INTERRUPTED）与 INTERRUPTED（塞回内存），**AWAITING_APPROVAL/AWAITING_INPUT 跨重启保持 DB 原样、不进内存**：问题卡与审批卡由历史消息渲染，用户回来点选项照样有效；代价是重启后会话列表的「待回答」圆点会消失（`AiChatController` 的 runStatus 只读内存）。要改这条得连 AWAITING_APPROVAL 一起改，别只给一个状态开后门。
- `service/ai/TodoListService.java` — 任务清单（`todo_write` → `plan_update` 事件）。与 run 状态同款「内存 map 快路径 + 写透 DB」：新表 `agent_todo_list`（entity `model/entity/AgentTodoList`，整表 JSON 一行，ddl-auto 自动建表；写失败只 log 不阻断——进度卡坏掉不该让对话中断）。唯一读路径 `currentList()` 未命中时按 conversationId **惰性回填**：此前清单是纯内存的、进程重启即丢，而 run 状态却能回收成 INTERRUPTED 并给用户「继续」按钮，点下去清单已经没了——是个假承诺。空 list 是「查过 DB 确实没有」的**负缓存**占位（`reminder()` 每轮工具执行都调，不占位会每轮打库）；读失败刻意不写负缓存（留恢复窗口）。`purgeStaleLists()` 每日清 30 天未更新的行并摘掉内存条目。**清单刻意不并进 `agent_run_record`**：两条写路径各自 findByConversationId→save 会互相盖字段（lost update），且清理口径不同。`plan_update` 事件形状未变。
- `service/ai/AgentRunRecoveryService.java` — 启动回收（harness 二期）：ApplicationReadyEvent 把 DB 里遗留的 RUNNING 全部翻成 INTERRUPTED 并塞回内存 map（/connect 的 run_state 只读内存），同时给该会话最后一条半截 ASSISTANT 消息追加 `> **[进程中断]** …`（按「含 [进程中断] 即跳过」幂等）。前端 run_state=INTERRUPTED → `agentPaused={reason:'process_interrupted'}` → 复用「继续」按钮（发一条「继续」消息，编排器起跑照常翻回 RUNNING）。**未经过正常退出屏障的进程中断仍不做 runLoop 快照重放**：工具副作用无法保证幂等；恢复粒度是「从已持久化的轮次级执行日志继续」。正常桌面退出的安全检查点另见 #1356 契约。
- **tools 下发顺序是规范序（`ToolDisclosurePolicy.canonicalOrder`，由 `ToolRegistry.getAllSpecifications()` 出口统一应用）**：核心集按 `CORE` 声明序在前（`CORE` 是 LinkedHashSet，别改回 `Set.of`——其迭代序每个 JVM 随机），其余按（`CATEGORIES` 声明序、plugin-tools、misc，再按名字）。此前顺序取决于 Spring bean 顺序、`getDeclaredMethods()`（JVM 未规定）、插件目录 listFiles 序，同一构建两次启动 `toolsOrderHash` 就不同，供应商 prompt 缓存（要求 tools 前缀逐字节一致）跨会话全废。新增排序依据时不要引入 HashMap/HashSet 迭代；`ToolRegistryDeterministicOrderTest` 守着。
- `service/ai/ContextAssemblerService.java` — assemble()：prompts/system_prompt.md + enforcement 段 + 模式约束 + Skill 注入 + 记忆 + 文件上下文 + 历史栈。**应用语言二选一（EN 版 PR5）**：注入 AppLanguageService，en-US 时基底 prompt 换 `prompts/system_prompt.en.md`（缺失回退中文版），enforcement/模式约束/系统时间格式（Locale.ENGLISH，时区仍 Asia/Shanghai）/活跃文档指引/readHint/末位提醒全部切英文文本（文件尾部的 EN_* 常量与 *En 方法）；zh-CN 路径代码与文本一字未动。**两版协议面（标签/停机条件/工具规则）必须逐条一致**——改中文版任一硬编码段时必须同步对应英文段与 system_prompt.en.md（en 文件里有 zh § 行号对照注释）。语言切换测试在 ContextAssemblerServiceTest 的「应用语言切换」组。activeContext 正文来源二选一：ContextItem.inlineContent（Office 插件等外部客户端随请求内联携带，200k 截断）优先，否则 read_document(fileId)（dev-board#800 起它走 ProjectFileTextExtractor + 落库缓存，桌面端活跃文档不再每轮整篇重抽/重 OCR）——见 resolveActiveDocumentContent；末位 [系统提醒] 两条路径共用不变。 **工具的失败回执不是正文**（dev-board#779 K8）：`read_document` 读不到时不抛异常，而是把一句英文说明当返回值交回来（`Error: File not found.` / `Error reading document: …` / `Warning: no text extracted from …`），这些串非空，原来直接通过 `content != null && !content.isBlank()` 的守卫写进 `<active_document>` 的 CDATA——模型读到的是「当前打开的文档，正文如下：Error reading document: For input string: "artifact-12"」，而末位 [系统提醒] 还在说「其正文已内联注入」。现在注入前先过 `isToolFailureText(content)`（只看首行、只认那三种前缀），认出来就落到既有的 readHint 分支明说「正文暂不可读」。前端同批在源头挡了一道（虚拟标签不再当活跃文档，见 sidebar-shell.md 的 `activeTabContext.js`）。**`<file>` 段（显式附件）同批也上了这道**：命中即**不进 CDATA**，改成 `<file id=… name=…>该附件内容暂不可读：<失败首行></file>`（英文 `This attachment could not be read: `），让模型能把「这份附件读不出来」转述给用户，而不是「引用」一句 Java 异常文案当合同原文；首行取 `toolFailureHeadline`（首个非空行，超 200 字符截断）。OCR 降级那段（`appendOcrFallbackFile`）也补了同一判据——它的 CDATA 顶着一句「以下正文由 OCR 转写而来」的横幅，失败回执落进去就成了「识别结果是这句英文」，那里保留横幅、正文位置换成 `[Empty or unreadable file]`。护栏 `ContextAssemblerServiceTest` 的五条（活跃文档 Error / Warning / 正文首行恰好以 Error 开头的不误杀，附件 Error 不进 CDATA / 附件正常正文照常注入）。
  - **法域与字形规则（dev-board#375，2026-09-02）**：zh 版基底 prompt 的「Simplified Chinese / Mainland China」是产品语言与人设，**不是法域断言**——身份段之后加了一段「适用法域以文档为准」（繁體 + 台灣法源 = 台灣法；禁止跨法域套概念；`law_*` 只覆盖内地法；**写进文档的文字跟随文档字形与用语**，「简体中文」只约束对用户的回答）。en 版对应段落在 jurisdiction-neutral 之后，措辞刻意避开 "Simplified Chinese" 字样（`ContextAssemblerServiceTest.englishModeAssemblesEnglishSystemPrompt` 断言英文模式不含它）。enforcement 段的 Language 小节两版各加一行同义规则（弱模型对 system prompt 中段视而不见，末位 enforcement 才管用）。病灶：台湾认购合约被按内地法审、简体句子插进繁體正文。
  - **系统提示按客户端能力分段（dev-board#809 / K29，2026-09-22）**：基底 prompt 里**只留与客户端能力无关的通用规则**；doc_*/sheet_*/slide_*/office_*/需要桌面端的 pdf 与 pptx 写入工具，指引全部搬进片段文件，由 `spliceToolGuidance` 在基底 prompt 的占位标记 `ContextAssemblerService.TOOL_GUIDANCE_PLACEHOLDER`（`<!-- awd:tool-guidance -->`）处按会话能力拼进去。
    - **病灶（实测「发现 A」）**：改动前基底 prompt 在 `AGENT+lowa` 与 `AGENT+none` 下**逐字节相同**，整三节（§7 文档编辑 / §8 PPT / §9 PDF）在教 doc_*、pptx 编辑、pdf 编辑，而这些在任务窗格与纯对话会话里 `isToolVisible` 一个都不放行。代价不是报错，是**白烧一轮**：none 会话每次先调 `doc_list_project_files` 拿回 `Tool not found or arguments invalid.` 才开始干活。
    - **片段清单**（每份 zh + `.en.md` 两版，共 10 个文件）：`prompts/tools-lowa.md`（LOWA，原 §7/§8/§9 + 从 §3 搬来的 `doc_start_stream` 流式写入段）/ `tools-office-word.md` / `tools-office-excel.md` / `tools-office-ppt.md`（三个宿主各一份，工具面互不相通）/ `tools-none.md`（纯后端：文件发现与读取、pdf/pptx 只读、`write_docx` 产出、文件整理）。能力→文件名的**唯一映射**是 `ContextAssemblerService.toolGuidanceStem(capability, officeHost)`。
    - **两条硬约束**：① **片段里出现的每个工具名，在那一档能力下必须真的可见**——`SystemPromptToolVisibilityContractTest` 扫真实工具类（含 `@ToolMeta.requiresHost` 声明）逐名对拍，`tools-none.md` 里更是**一个 `doc_`/`sheet_`/`slide_`/`office_` 都不许出现**（连「你没有 doc_xxx」这种反面提法也不行：提到名字本身就会诱发调用）；② **基底 prompt 与 enforcement 段是三档共用的，不许点名任何挑客户端的工具**（`basePromptNamesNoClientGatedTool` 守着；enforcement 的 Language 一行原来写着 `(doc_*/office_* edits)`，已去掉）；③ **基底与片段里反引号包着的名字，必须是真注册、且 `@ToolMeta.offerToModel` 不为 false 的工具**，否则就得进测试里那份 `NON_TOOL_IDENTIFIERS` 点名（`basePromptOnlyNamesRealOfferedTools`）——`add_memory` / `query_knowledge_base` 这两个**从来不存在**的「工具」在基底 §6 里躺了很久，已换成 `query_memory` / `save_memory` / `memory_*` 的真实口径；`delete_file`（DISABLED 那一行）与 `get_conversation_summary` 同批从基底里摘掉——前者 K27/K28 起「只登记不下发」，后者当时其实**仍在下发**（文档与代码不一致），直到 dev-board#1065 T-13 才连同 `get_user_profile` / `get_project_context` 一起标 `offerToModel = false`（三者取的东西 ContextAssemblerService 每轮都已注入）；基底 §6 的「项目档案」一行随之改成「项目记忆与用户偏好每轮已写在提示下方，直接读」。④ **反引号签名与调用示例里的参数名，必须都在该工具真正下发的 schema 里**（`promptSignaturesOnlyUseParametersTheSchemaActuallyHas`，dev-board#1065 T-08）：口径是 `ToolSpecifications.toolSpecificationFrom` 再过 `ToolRegistry.offerable`，所以服务端注入的 `projectId` 写进签名就红——此前基底与片段里 36 处 `工具名(…projectId…)` 签名与 `doc_start_stream(…, projectId=123, …)` 示例在教模型去猜一个会被覆盖的值；`list_files(dirPath)`（实参 `subPath`）、`write_docx(name, markdown_content, …)`（实参 `fileName, markdownContent`）、`move_file(source, dest)` 同批改成真名。签名（全是裸标识符）逐项核对；调用示例（出现引号 / 数字 / null / true / false）只核对 `名=值` 里的名字。同批把这个测试的 `scanTools()` 从「源码里往回 1500 字符找最近的 @ToolMeta(」改成**反射读注解**：旧写法会把上一个工具的 `offerToModel = false` 记到紧跟着、自己没写 @ToolMeta 的工具头上（get_project_context → update_project_info），写在 @Tool 之后的 @ToolMeta 又整个看不见。
    - **片段属于稳定段**：内容只随（能力 × 宿主 × 语言）变，拼在 `SYSTEM_VOLATILE_SEPARATOR` 之前，不影响提示缓存命中（`ContextAssemblerServiceTest.splicedToolGuidanceStaysInsideTheCacheableStablePrefix` 钉住）。**往片段里写任何每轮会变的东西都会让缓存永久失效且不报错。**
    - **跨文件 ref_* 硬规则只有一个家**：它在活跃文档指引之后的末位 Java 块里。Office 片段**刻意不重复**它（重复会把一份拷贝放到提示前半段，直接破坏那条「末位」契约，`officeBoundaryRuleAllowsReferencesAndOpenDocEdits*` 会转红），只留一句「按本提示末尾那条跨文件硬规则办」。
    - 体量（字符，基线 origin/master 12c4a05a）：zh 基底 28673 → 14512；合计 LOWA 28928（+0.9%）、Word 17212（-40.0%）、Excel 16913（-41.0%）、PPT 16523（-42.4%）、none 16464（-42.6%）。en 基底 54052 → 27778；LOWA 55899（+3.4%，多了片段抬头与流式小节标题）、其余 -37.3% ~ -41.7%。LOWA 略涨是片段抬头注释的代价，换来的是另外四档各省四成。
    - **ASK 模式不拼任何片段**（dev-board#1073）：`spliceToolGuidance` 多一个 `AgentMode` 形参，ASK 下占位直接换成空串——那个模式只下发只读的 memory_list/read/search，整段文档工具指引都是白付。护栏 `ContextAssemblerServiceTest.askModeSplicesNoToolGuidanceFragment`。
    - **基底瘦身（dev-board#1073 A 半，2026-09-29）**：与 enforcement 逐条重复的段（ReAct Loop、Tool Call Rules 末两条、Final Output / Walkthrough / Artifacts）删基底、留 enforcement（enforcement 补了「出 `implementation_plan` 时不写 walkthrough」）；AGENT 模式约束里与基底重复的「精确执行原则」删掉（基底 Precise Execution 留）；Python / 企查查 / tushare / default_api 代码块、文件操作表、记忆 depth 三档、dispatch_subtask 节、法规签名表压成一两句；Clarification 只留「清理」病灶例。**被删的 per-tool 判据先并进了工具描述**：run_python（别在 Python 里读 QICHACHA_KEY/TUSHARE_TOKEN、数据经参数传入、不是读文件/OCR 的备选）、extract_file_text（OCR 失败如实转述原因）、dispatch_subtask（success=false 别原样重派）、todo_write（口径「每完成一项立即更新」，1-2 步不用，与 task_* 事项的区别）、search_web（Bocha；内地法条优先 law_search / get_law_article）。示例与 Evidence First 改走 law_search。en 基底的头注释与每节 `<!-- zh § … -->` 删掉（加载不剥注释，原样发给模型），维护者说明挪到不被加载的 `prompts/README.md`。`NON_TOOL_IDENTIFIERS` 因此清空。体量（`SystemPromptSizeReportTest` 固定块合计，AGENT 模式）：zh docx 36392 → 28380、Word 窗格 26020 → 18008、纯对话 23211 → 15199；en docx 69824 → 55001、Word 窗格 48407 → 33584、纯对话 43744 → 28921（片段与 Active Document 的瘦身是 B 半，不在这组数里）。
    - 回放评测 `cases-capability-prompt.json`（4 例：none/office-word/lowa 三档首轮无 Tool not found + 一例专门记录「none 调 doc_list_project_files 的代价」）。`allowUnresolvedTools` 今天只有两处打开：那一例，与 K27 的 `tool-choice-law-alias-is-corrected-not-silently-rerouted`（它故意写错名字去验 `unknownToolMessage` 的指路）。同批把回放 harness 的 `RecordingToolRegistry.execute` 从单参 `resolve(name)` 改成与生产一致的 `resolve(name, conversationId)`——此前它**整个跳过了会话能力过滤**，「none 会话调 doc_*」在回放里会拿到桩输出 OK，生产里拿到的却是 Tool not found；`EvalCase.Expect.allowUnresolvedTools`（默认 false）让「本轮不许有 Tool not found」成为全部用例的默认断言。
  - **enforcement 段与模式约束是「比 system_prompt.md 更末位」的文本，两边打架时它赢**（本仓实证：末位注意力最高，只写在 system prompt 里的约束被弱模型稳定无视，PR#209）。所以给模型加任何新的停机/输出形态时，**必须同时改这里**，否则功能整条是死的。反问那次就踩了三处：① Stop Conditions 原文是「**STOP ONLY** when you output implementation_plan」——把反问停机明确排除在外了，已改成 STOP + 补一条 **ALSO STOP** for `<question>`；② Output Structure 第 5 项「`<final>` REQUIRED for all non-chitchat」会让模型为了满足 REQUIRED 而在问完之后硬编一段答案，已补「以 `<question>` 收尾时不要求 `<final>`」的例外；③ AGENT 模式约束第 1 条「自动执行，无需等待用户确认」已补「但缺少影响成果正确性的前提时先用 `<question>` 问」。
- `service/ai/ChatModelFactory.java` — 供应商路由，2026-08 起收敛为**三档**：`AWD_CLOUD`（平台通道）/ `OPENROUTER`（自备 Key）/ `OLLAMA`（本地，实验档）。**GEMINI 档已下线**（手写的 GeminiChatLanguageModel 不支持 tools 也没有流式，AGENT/PLAN 下是死路；Gemini 系列模型改由 OpenRouter 的 `google/*` 提供），存量库里的 `ai.activeProvider=GEMINI` 由 `migrateRetiredGeminiProvider()`（ApplicationReadyEvent，幂等）改写成 OLLAMA——不迁移的话 `resolveProvider()` 只 warn 一句就静默回退 yml，用户的选择被改掉而设置页显示的又是另一回事。provider 优先 DB `ai.activeProvider` 再回退 yml（PR#144）。公有解析 API：`resolveProvider()` / `resolveDefaultModel()`（DB `ai.defaultModel` → yml `open-router.default-model`）/ `getAuxChatModel()`（辅助模型，非白名单抛 `FeatureNotConfiguredException(feature="ai-aux-model")`，不静默回落）/ `resolveOllamaModelName()` / `resolveOllamaBaseUrl()`。**判定顺序不许改**：平台通道短路 → 白名单短路 → provider 分流（由 ChatModelFactoryTest 固化）。`AllowedModels.java` 白名单（分档单价，见下节）。
- **平台通道 AWD_CLOUD「AI WorkDeck 云端」（商业化 PR-B）**：key 由官网 provision（`service/ai/PlatformAiChannel.java`，缓存 `~/.aiworkdeck/platform-ai-key.json` 0600），判定**先于白名单短路**，取不到 key **绝不静默回退 BYOK**（会花用户自己的钱）。`service/ai/PlatformUsageAccountant.java` 用 OpenRouter `GET /api/v1/key` 累计消费差分补 `TokenUsage.costSource=platform` 的真实扣费（langchain4j 0.36 拿不到响应里的 `usage.cost`）；BYOK 仍是单价表估算，标 `costSource=estimate`。两套数字**分开标注不得合并**（Spec §3）。账户连接在 `service/account/`，权益在 `service/entitlement/`，两者与解锁门、计费契约一并见 `.claude/agents/licensing-billing.md`。
- **AccountException 不是内部错误**：AgentOrchestrator 单独 catch 它，把中文文案（如「尚未分配 AI 额度，请到官网账户页从余额分配」）原样透出，不加 `Internal Error:` / `Sorry, I encountered an error:` 前缀——这是用户可自行处理的状态，未分配额度时每条消息都会走到。**账户类信封不许带 code=4010**：`services/api.js` 只认 code=4010 判定未登录（PR4-0，已不做中文子串匹配），会清会话（浏览器端还跳登录页）；账户类失败必须走 code=1 信封，`AccountServiceTest.accountMessagesDoNotLookLikeAuthErrors` 守这条。
- **平台通道的三个状态钩子**（改账户连接时容易漏）：① connect/disconnect 必须 `PlatformUsageAccountant.resetBaseline()`，否则两把 key 的累计消费之差会整个记到下一条消息头上；② 平台模型创建前调 `ensureBaselineAsync()`，否则进程重启后第一条消息永久显示「待结算」；③ 团队服务器上 disconnect 必须 `ChatModelFactory.demotePlatformProvider()` 把 `ai.activeProvider` 从 AWD_CLOUD 摘下来（返回落到的供应商，随 `/api/account/disconnect` 的 `aiProviderFallback` 下发给前端），否则设置页显示平台通道正常选中、每条消息却报未连接账户；**单机版（local-mode）自 2026-09-29 起不降级**（dev-board#1046）：下一条消息由 4011 → 登录弹层承接，见 licensing-billing.md 地雷 8。
- context/ 子包：ContextCompressor、ConversationSummarizer、FileContextLoader、LegalInfoProtector、ProjectContextHolder。

**`project_memory`（项目级长期记忆，喂模型用；不是项目档案）**

- 实体 `model/entity/ProjectMemory.java`，表 `project_memory`，**15 列**：`id`、`project_id`（`nullable=false, unique=true`，一个项目一行）、`project_name(200)`、`project_type(100)`、`listed_company(200)`、`target_company(200)`、`transaction_structure(TEXT)`、`transaction_amount(NUMERIC(20,2))`、四个 JSON 列 `key_dates(Map)` / `parties(List<Map>)` / `key_variables(Map)` / `legal_refs(List<String>)` / `check_conclusions(List<Map>)`、`created_at`、`updated_at`。`toCoreContext()` 把它拼成注入 system prompt 的那段文本。仓储 `ProjectMemoryRepository`：`findByProjectId` / `existsByProjectId` / `deleteByProjectId`。
- 写入方两条：`service/ai/memory/ProjectMemoryExtractor.extractAndUpdateProjectMemory(:49)`（每轮异步跑的**纯正则**抽取，`LEGAL_REF:29 / AMOUNT:32 / DATE:38 / COMPANY:41 / PARTY:44`）与 `MemoryTools.update_project_info(:232)` → `MemoryManager.updateProjectField(:649)`（模型自觉调用，只写五个字段）。读取方三处：`ContextAssemblerService:401` 与 `:458`、`ContextCompressor:328`（经 `toCoreContext()`）、`MemoryTools:206`。
- **`project_memory` 不是项目档案的落点**（2026-08 项目概览页 A 期的决策，新建了 `project_profile_field` 表；这条写在这里是因为「为什么不用 project_memory」会被反复问）：
  1. **消费者不同**。`project_memory` 服务的是 AI 上下文装配——它是喂给模型的记忆。档案是给律师看、律师能改的字段。记忆错了模型会绕过去，档案错了律师会当真。
  2. **写入是整行覆盖且无乐观锁**。`MemoryManager.saveProjectMemory(:629)` 只从 existing 抄回 `id` 和 `createdAt`，然后 `save` 整个游离实体；**全仓 39 个实体上 `@Version` 零命中**。正则抽取器（每轮异步）与 `update_project_info`（模型随时调）写同一行，后到的整行覆盖会抹掉对方刚写的字段——律师手填的值放进去必被覆盖。
  3. **字段对不齐**。15 列里没有「客户」（只有 listedCompany / targetCompany）、没有「立项时间」、没有「下一步」。
- 补充事实，两个方向都别说错：那五个字段（projectName/projectType/listedCompany/targetCompany/transactionStructure）**有写入通道但完全靠模型自觉**（`update_project_info`），本机实测 68 行里这些列非空计数均为 0。既不能说「没有通道」（会导致重复造轮子），也不能说「有数据可用」。
- `ProjectMemoryExtractor` 与 `project_memory` **保持现状不动**，概览页只是不读它。

**模型目录与区域判定（2026-08 供应商三档改造）**

2026-10-29 更新（dev-board#1593/#1594）：目录为15条（GLOBAL10/INTERNATIONAL5），新增 Kimi K3.1 Pro，Qwen3.8 Max 使用当前 `qwen/qwen3.8-max-0902`；旧保存ID由 `AllowedModels.canonicalModelId` 精确映射到该版本，覆盖请求及默认/辅助/子模型设置，发送前规范化；目录下发aliases供前端保留旧选择，PPT直传路径也须规范化；不改写无关模型、不改数据库原设置。图片标记必须调用 `ChatModelFactory.effectiveModelSupportsVision(id)`，与实际消息路由一致；不能用原始 `resolveProvider()==OLLAMA` 覆盖整表，因为未显式选择本地时白名单模型仍可能走云端。显式本地选择保持无图片直送。国际平台USD与图片能力独立；计费渠道同样按目录模型实际路由解析，隐式本地默认但实际云端的请求不得提示免费。

随手工作区与项目聊天共用保活的 `ChatInterface`（宿主 `v-show`，并非每次打开重建）。目录/供应商须在挂载、模型选择器打开、`awd:account-changed`、`awd:ai-config-changed` 后刷新；AdminPane 只在配置保存成功后发配置事件。刷新合并重复请求，变化事件淘汰旧响应并补拉，保留当前模型选择与下拉关闭状态，卸载移除监听。真实Chrome回归复现旧组件本地→平台切换后K3仍false，并验证同实例刷新、USD/CNY、迟到响应和保存成功/失败通知。用户截图确证错误标签，但该机具体触发过程尚未独立验证。

`.github/workflows/model-catalogue-audit.yml` 每日及目录PR运行联网检查：在线、tools、image、上下文与全部价格档位。离线测试仍默认跳过；显式联网检查遇网络/响应错误必须失败，不能伪装通过。价格是上游当时的路由报价快照，供应商变动可导致快速漂移；失败须核对新数据，不能放宽容差。Codex本会话另设每周一10:00（Asia/Singapore）复查新模型与审计结果、测试并合并修正；不自动发版。合并只更新源码，已安装桌面目录随后端组件版本更新，不能声称远端Mac即时生效。

- `service/ai/AllowedModels.java` 是**模型目录的唯一事实来源**（15 条：GLOBAL 10 + INTERNATIONAL 5）。枚举带元数据：displayName（中文）/ Vendor（中文厂商名，前端按它分组）/ Region / contextLength / **vision（是否支持图像输入）** / priceTiers。前端**不许再硬编码任何模型清单**——历史上有三份互不同步的副本（本枚举、ChatInterface.vue 硬编码数组、project-overview.vue 死代码），后果是「后端加模型用户看不到、前端加模型被工厂静默回落默认模型」。
- **分档计价**：OpenRouter 对部分模型按输入长度分档涨价，白名单里 4 个模型有档（qwen3.7-flash 三档，seed-2.0-lite / gpt-5.6-terra / grok-4.5 两档）。价格是 `PriceTier(minPromptTokens, inputPricePerM, outputPricePerM)` 列表，按 minPromptTokens 升序、首档下限恒为 0，取档用 `priceTierFor(promptTokens)`（负数/0 回落首档，取档不许抛异常——记账抛异常会把整条流式对话带崩）。`TokenUsageService.calculateCost` 已按档计价；**只读首档会在长上下文下系统性低报**。刻意不建模提示缓存命中价（langchain4j 0.36 的 TokenUsage 只回 input/output，拿不到命中 token 数），因此估算值对命中缓存的轮次偏高——**已知偏差不是 bug**，真花的钱以 PlatformUsageAccountant 对账为准。
- **价格漂移唯一护栏**：`AllowedModelsLiveContractTest`（联网对拍 `GET https://openrouter.ai/api/v1/models`，断言在线 + supported_parameters 含 tools + 单价一致，容差 1%）。门控 `RUN_LIVE_MODEL_CHECK=1`，默认跳过——mvn test 默认离线可跑是硬要求。首次对拍就抓到 5 条价格错，其中 kimi-k2.6 的输入/输出价分别对用户超收 14% 与 40%。**2026-08-10 第二次对拍又抓到两条**：glm-5.2 与 kimi-k2.6 的上游单价分别涨了 3.0 倍与 1.6 倍，而枚举还是旧值——方向是低报，BYOK 估算系统性偏低且没有任何东西会报警（平台通道走真实扣费，看不出来）。**因为这条护栏是 env 门控、不进 CI，漂移只会在有人手动跑的时候被发现**，所以改动模型相关的 PR 顺手跑一次 `RUN_LIVE_MODEL_CHECK=1 mvn test -Dtest=AllowedModelsLiveContractTest`。**测试红了不许放宽容差**，先核对线上再改枚举。结构性前提（首档为 0、严格升序）与区域集合大小由离线的 `AllowedModelsTest` 守。
  - **同一条护栏现在也对拍 vision 位**（2026-08-29）：判据是 `architecture.input_modalities` 含 `"image"`。两个方向严重性不同——我们标 true 而上游没有 = 图片块发给读不了图的模型换来必然的 400，必须红；我们标 false 而上游有 = 只是把用户的图白白降级成 OCR，也断言但错误信息说清是「漏标」。vision 位与单价一样是**人手抄的、会在我们背后变**，而这条护栏同样 env 门控不进 CI。
- `service/ai/NetworkRegionService.java` — 区域判定，**走桌面本地判定（后端 JVM 信号）**，不走官网回传、不走前端 `navigator.language`（渲染进程的 `utils/zetaOfficeBoot.js` 把 navigator.language shim 成 zh-CN，前端读到的语言不可信）。API：`SETTING_KEY="ai.networkRegion"`、`MODE_AUTO/MODE_DOMESTIC/MODE_INTERNATIONAL`、`mode()`（非法值回落 auto）/ `effectiveRegion()`（返 `AllowedModels.Region`）/ `isManuallyOverridden()` / `detect()` / `detectionBasis()`。判据：`Locale.getDefault().getCountry()=="CN"` **或**时区属大陆集合 → 判大陆（effectiveRegion 返 GLOBAL，只放行区域无关模型）；**港澳台不算大陆**。误判方向刻意偏保守（宁可少给选项，不可给必然 403 的坏选项），所以手动覆盖是一等设置、设置页必须给入口。
- `controller/ai/AiModelCatalogController.java` — `GET /api/ai/models`（鉴权口径同 AiChatController：X-Session-Id → userId，null 则 401）。响应契约：`{networkRegion, networkRegionMode, networkRegionBasis, defaultModel, priceDisplay, models:[{id,name,vendor,region,contextLength,**vision**,inputPricePerM,outputPricePerM,tiered,displayInputPerM,displayOutputPerM,priceLevel,note?}]}`（`note` 是国内网关下发的提示键，目前只有 `long_files`，文案在前端与 Office 插件的语言包 `modelNoteLongFiles`，不认识的键不显示；后三个字段与 priceDisplay 是 dev-board#853 加的，见下文「模型价格显示口径」）。models 只含 `AllowedModels.availableIn(effectiveRegion())`；价格取首档，`tiered=true` 表示有分档、UI 要提示「长上下文单价更高」。defaultModel 必须由 `ChatModelFactory.resolveDefaultModel()` 解析（DB `ai.defaultModel` 优先于 yml），前端自己挑「清单第一条」会和实际发出去的模型不一致。刻意不放进 AiChatController——那是被治理过一轮的胖控制器，模型目录与对话没有共享状态。响应契约由 `AiModelCatalogControllerTest` 守（2026-08-29 新建；此前 `ChatModelFactoryTest` 有一段注释声称「护栏在模型目录端点的测试里」，**而那个测试根本不存在**，端点契约一直零覆盖——别再相信那条注释）。
- **模型相关 system_setting 键**（DB 优先于 yml，改完必须 `chatModelFactory.clearCache()`）：`ai.defaultModel`（空→yml `ai.model.open-router.default-model`）、`ai.auxModel`（起标题/上下文摘要/记忆抽取/memory_search/文件自动打标签；空→yml `ai.aux-model`）、`ai.subagentModel`（空→`ai.auxModel`）、`ai.networkRegion`（auto|domestic|international）。
- `service/ai/OllamaProbeService.java` + `controller/ai/OllamaProbeController.java` — 本地 Ollama 只读探测，`GET /api/ai/ollama/probe?model=<可选>`（鉴权同上）。**为什么需要**：Ollama 档没有密钥可校验，向导无法用「Key 填了没有」判断可用性；改造前全仓零探测代码，用户选完本地档要到发第一条消息才收到 Connection refused。打 `{ollama.baseUrl}/api/tags`，连接与响应各 **2 秒**超时（跑在向导关键路径上）。**永远返回 200**，结论在 `status` 三态：`READY`（服务在跑且目标模型已 pull，`command=null`，nextStep 明说只支持 ASK 模式）/ `MODEL_MISSING`（`command="ollama pull <model>"`）/ `SERVICE_DOWN`（连不上、非 200、响应解析不了一律归这档，`command="ollama serve"`）。完整响应：`{status, baseUrl, targetModel, installedModels[], message, nextStep, command}`。目标模型 = system_setting `ai.ollama.modelName`（空白视为未配置）→ yml `ai.model.ollama.model-name`；query 参数 `model` 再优先于二者（向导里没保存就先试）。地址同理走 `ai.ollama.baseUrl` → yml。**这两个键的字面量定义在 `ChatModelFactory.SETTING_OLLAMA_MODEL / SETTING_OLLAMA_BASE_URL`，探测服务引用它们**：探测读的键必须与真实路由读的键是同一个，各写一份的话用户在设置页换了本机模型后会看到「探测说已就绪、对话却发给 yml 里那个模型」。模型名比对两边都补默认 tag（`llama3` ≡ `llama3:latest`）。**baseUrl 刻意不接受调用方传入**——桌面后端与云后端共用这套代码，放开等于做成 SSRF 跳板。
- **前端消费侧**（改模型选择器前先看这三条）：① `frontend/src/components/ChatInterface.vue` 的模型清单来自 `GET /api/ai/models`（`api.js` 的 `fetchAiModels()`，同一端点只有这一个函数名），下拉本体是共享组件 `components/ModelSelectorDropdown.vue`（空态向下、对话中向上两处都用它，dev-board#853 从两份重复模板抽出），按 vendor 分组、`region=INTERNATIONAL` 的组排在最后并标注「需国际网络」、`tiered=true` 显示「长上下文单价更高」、每条显示首档单价（口径见下节）；默认选中项取响应里的 `defaultModel`，**不许自己取 `models[0]`**。② 模型选择持久化在 uni storage 键 `ai_selected_model`（全局非按项目）；恢复时必须校验该 id 仍在端点返回集合里，不在则回落 `defaultModel` 并提示一次——AI 面板挂在 `v-if` 上，不落盘会静默复位，而这个选择有计费含义，静默换计价对象是本次要修的老毛病。每次写入同时发 `uni.$emit('awd:composer-model-changed')`：设置页「默认模型」提示据此写出对话框的实际选择（具体模型或自动选择模型都优先于 `ai.defaultModel`），不许只写默认模型（巡检 1203-1530，dev-board#2039）。③ `provider=OLLAMA` 时模式选择器只留 ASK（本地档不支持工具调用），判据取 `GET /api/ai/config` 的 `activeProvider`（模型目录端点不回 provider）；该字段现在由 `ChatModelFactory.resolveProvider()` 透出，与真实路由同源。
- **模型价格显示口径（dev-board#853）**：选择器每行只写两个数（前输入、后输出，每百万 tokens），单位/口径/档位含义统一写在下拉底部脚注，和「网络判定」合成一个脚注区。
  - **口径二选一，由后端定**：`priceDisplay.basis = charged`（实付价）只在 **provider = AWD_CLOUD 且取到了官网扣费汇率**时成立——`display* = 美元首档单价 × exchangeRate × marginMultiplier`，站点币种（国内站 CNY、国际站 USD）；其余一律 `list`（厂商美元标价，`display* == inputPricePerM/outputPricePerM`，factor=1）。**自备 Key（OPENROUTER）绝不乘平台汇率**：那档用户按标价直接付给 OpenRouter，乘上去就是报一个他不会付的价；本地 Ollama 同理。`priceDisplay.channel`（platform/byok/local/unknown）只给脚注措辞用。原有 `inputPricePerM/outputPricePerM` 不删不改名，它们就是「厂商标价」这个事实。
  - **汇率来源**：`service/ai/ModelPriceDisplayService` 读既有的 `GET /api/account/ai-usage`（`AccountService.fetchAiUsage()`，**不新增出站请求**）的 `exchangeRate` / `marginMultiplier`，以及官网新版才有的 `currency` / `exchangeRateSource` / `exchangeRateUpdatedAt`。缺 `currency`（旧版官网）时按汇率推断：|rate−1|≤0.05 判 USD（国际站官网把汇率钉成 1）、>3 判 CNY，中间地带不猜。**不许编造汇率**：字段缺失/非正/币种不认识/未连接账户/官网不可达，一律退回 list 并在脚注写「厂商美元标价，实际按 Credits 扣费（暂未取到账户扣费汇率）」。
  - **不许拖慢下拉**：取数在单线程后台池里做，`/api/ai/models` 最多等 `ai.model-catalog.price-rate-wait-ms`（默认 1200ms），等不到先用同账户旧值、没有就 list，后台那次完成后写缓存。成功保鲜 10 分钟、失败 60 秒，按账户指纹记（换账户自动作废）。刻意**不和 `PlatformCreditsGate` 共用缓存**：那边是「未知/零余额同步阻塞，确认过的正余额后台重查」，服务的是零余额当场拦住。
  - **贵贱档位 `priceLevel`（1 经济 … 4 旗舰）**：`AllowedModels.priceLevel()`，综合单价 = 0.8×输入 + 0.2×输出（首档，美元；agent 每轮重发 system+工具规格+历史，输入占绝大多数），阈值 `PRICE_LEVEL_UPPER_BOUNDS = {0.3, 1.0, 3.0}`（约 3 倍一档）。**按美元算**，两站档位一致。硬约束是境内只剩 GLOBAL 9 条时四档仍都有模型（今天 2/3/3/1），`AllowedModelsPriceLevelTest` 守；改价或加模型后它红了就调阈值，别删用例。**前端不许再算一份档位**，缺字段就不分档。
  - **前端**：格式与口径的纯函数在 `frontend/src/utils/modelPricing.js`（数字：<1 两位有效数字、<100 一位小数、否则取整，**不去末尾 0**，否则一列数字对不齐；`tests/project-home/model-pricing.test.mjs`）。视觉层级只用墨色一族令牌（text-3 → text-2 → text 500 → text 700）加一个 4 格小条，**不用红绿、不用竹月青**（2.6:1 承载不了文字），价格列 `tabular-nums` + 固定最小宽度右对齐，保证各行的「/」在一条竖线上。档位名称只在悬停提示（`title`）与脚注里出现。
  - **脚注（dev-board#2835）**：国际站官方通道（美元实付价且清单带 `priceBasis`）用 `chat.modelPriceFeeIncluded`（「已包含平台加收的 {margin}%」，百分比由 `marginMultiplier` 在 `chargedFormula` 里换算，不跟汇率来源）；国际站律所账户走网关清单、没有 `priceBasis`，仍是 `modelPriceChargedSplitUsd`；国内站与自备 Key 不变。这句「一般不高于显示的价格」靠 kimi-k3 的请求上限成立，`PlatformModelCatalogTest.noApprovedHostIsDearerThanTheShownPrice` 与 `OpenRouterStandardPriceTest.theShownK3PriceIsTheLimitItsRequestsCarry` 守着。前一条读 application.yml 的主机名单，名单里没有随包价目的主机也会失败。
  - **美元实付价向上取到显示精度（dev-board#2835）**：0.252 显示 $0.26，显示的数不低于实扣（`modelPricing.js` 的 `ceilToShown`，只对 `basis=charged` 且 USD）；人民币与标价仍四舍五入。
  - **律所账户不等于国内站**：`PlatformAiChannel.isBailian()` / `intlPlatform()` 只看站点，国际站律所账户也走官网网关，要看 `connection().bailian()`。`ChatModelFactory.notOffered` 已按后者排除律所账户。
  - **设置页只写动过的模型（dev-board#2835）**：`modelSettings.js` 的 `modelFieldsToSave`；没动过的模型键不带（后端对缺省字段不写），清单没有因地区隐藏模型（`regionLimited=false`）而存着的模型已不在清单里时才写回生效值。
  - **地雷**：下拉挂在输入栏工具条里，祖先有 `white-space: nowrap`，下拉根元素必须重置成 `normal`，否则脚注整句不换行、撑出横向滚动（这次真渲染走查抓到的）。
  - 验证：`mvn test -Dtest='AiModelCatalogController*,ModelPriceDisplayService*,AllowedModels*'`；`npm run test:project-home`；真渲染 `node tests/chat-presentation-ui/model-pricing.mjs`（合成 `/api/ai/models`，两种口径 × 两个展开方向 × 中英 + 窄面板，截图落 `AWD_SHOTS`）。
- **AI PPT 的模型与密钥**不走上面这套：由 `tools/PptxTools.buildModelConfig` 按 `ai.activeProvider` / `ai.defaultModel` / DB 密钥解析后，随 `model_config` **每次请求**下发给 pptx-service（该字段曾在 re-vendor banana-slides 时被整包替换掉，源码级存活检查在 `pptx-service/compat_smoke_test.sh`）。图像模型按站点定（见「AI PPT 出图模型、失败与缺页」），**刻意不进 AllowedModels**——它按张计费、没有 prompt/completion 单价，进白名单会破坏分档计价的前提。本地 Ollama 档下 AI PPT 在入口即拒（`FeatureNotConfiguredException(feature="ai-ppt")`），因为本地模型没有 OpenAI 兼容的图像生成接口，放行只会跑到图片阶段才失败。

**图片多模态（视觉直送，2026-08-29 dev-board#266）**

- **一句话**：模型支持视觉 → 图片附件作为 `ImageContent` 内容块直送模型；不支持 → 降级走既有 OCR，并在选模型时就告诉用户。降级全自动，前端不做任何拦截。
- **能力判据只有一处**：`AllowedModels.vision` 位（15 条里 12 条 true，纯文本的是 deepseek-v4-flash / deepseek-v4-pro / glm-5.2）。经 `GET /api/ai/models` 下发，**前端不许自建「哪些模型能看图」的表**。境内 GLOBAL 10 条里有 7 条支持视觉，所以这条路在境内是通的。
- **默认模型是纯文本的**（`ai.model.open-router.default-model` = deepseek/deepseek-v4-flash），所以降级是常态而不是边缘情况。前端提示必须覆盖「用户从没手动选过模型」这一档，否则绝大多数用户静默无提示。
- **判定必须落在「真正生效的模型」上**：`ChatModelFactory.resolveTarget(modelId, logFallback)` 是通道+模型 id 的**唯一解析口径**，`getChatModel` / `getStreamingChatModel` 都改成调它再分派（两份会漂移，漂移的表现是同步路与流式路发给不同模型）。能力判定走 `effectiveModelSupportsVision(modelId)`：请求里的 modelId 有三条静默改写路径（非白名单回落默认模型 / 显式本地档忽略云端模型 / 平台通道回落），按请求 id 判就会把 image 块发给读不了图的模型。**OLLAMA 档恒 false**（langchain4j-ollama 是另一套图片编组，本次不接）。
- **组装点**：`ContextAssemblerService`。图片项在 contextItems 循环里分叉——直送时**不调 read_document、不注入 `<file>` 正文**，只在 system 里留一条 `<image id name note=.../>` 标识（告诉模型图随消息发了、别再调读取工具），字节收进 `visionAttachments`，在**末位用户消息**里以 `UserMessage.from(List<Content>)` 组装（`TextContent` 必须排第一——末位提醒的注意力位置是真机日志换来的结论）。**同一张图绝不许既进视觉又进 OCR**：那会既付图像 token 又付 OCR 的钱，还给模型两份可能打架的输入。
- **降级时必须明示**：`<file source="ocr" reason="...">` 段里写清「这是 OCR 转写、你看不到图像本身、识别可能有误」。不写的话模型会把识别误差当成原文事实。
- **`DetailLevel` 必须显式传 HIGH**。langchain4j 0.36 所有不带 DetailLevel 的 `ImageContent` 重载都在构造器里硬塞 **LOW**（字节码实证），LOW 会让上游把图缩到单块低分辨率——扫描件、合同签署页的字直接糊掉，读文书还不如现有 OCR，而且不报错不告警，只是模型开始胡说。
- **PDF 永远不走视觉**：`ai.context.vision.extensions` 刻意不含 pdf（与含 pdf 的 `ocr-extensions` 是两张表，别合并）。langchain4j-open-ai 0.36 的 `InternalOpenAiHelper.toOpenAiContent` 只认 TextContent / ImageContent，`PdfFileContent` 抛 `Unknown content type`（真 jar 探针实测）。
- **判图是双判据**（fileType 优先、退回文件名后缀，同 `lowaDocKind` 的路数）：`ContextItem.fileType` 是客户端自填、原样落库、无校验，而 OCR 那条路判的是文件名扩展名；只认其一会打出「既不走视觉也不走 OCR」的空洞。
- **闸门**：单张 10MB（`vision.max-image-bytes`，与 OCR 那道闸对齐）、单轮 4 张（`max-images-per-turn`）。`ProjectFileService.getFileBytes` 一路 `readAllBytes` **没有任何上限**，今天图片不撑爆堆全靠 OCR 前面那道闸——跳过 OCR 等于绕开它。超限一律降级走 OCR 并明示，不是静默丢弃。按 contextItem.id 读字节**必须过 `ToolFileGuard.rejectIfOutsideProject`**（那个 id 来自 HTTP 请求体，可信度不比 LLM 参数高）。
- **`UserMessage.text()` 就是 `singleText()`，多模态一律抛**（0.36 字节码：text() 只有一条 `invokevirtual singleText()`；`hasSingleText()` 要求 contents 恰好一条且是 TextContent，所以「文本+图片」照抛）。取文本的单一口径收成 `context/ChatMessageText`（`of` / `imageCountOf` / `containsImage`），新增取文本处一律调它。**slf4j 的参数是提前求值的**——`log.debug("...", m.text().length())` 在 INFO 级别也照样执行，这就是接上多模态后第一个炸的点（AgentOrchestrator 那处已改）。
- **压缩层三件事**：① `RunLoopCompactor.estimateTokens` 给每张图折算 `vision.token-estimate-per-image`（1200，方向偏高）——按 0 计的话带大图的栈永远触发不了主动压缩、只能等 400；**绝不能按 base64 长度算**，一张 500KB 的图会估成 33 万 token 让每轮都强制压缩。② `forceCompact` 的最后一层兜底会**摘掉图像块**并留一行说明——剪枝与折叠都碰不到 ImageContent，不摘的话带图的栈一旦超窗就恒返回原实例、判「压不动」终态，每次重试都必然再撞同一个 400。非 force 不摘（无谓的能力降级）。③ `ContextCompressor` 的 `removeRedundancy` / `compressToolResults` 遇到含图的 UserMessage **原样保留不重建**（`UserMessage.from(text)` 只装得下文本，重建 = 静默剥图）。
- **故障转移要按视觉收窄**：`nextFailoverModel(..., regionAgnosticOnly, visionOnly)`，栈里有图时只接受支持视觉的候选。转移**只换 modelId、不换消息栈**，切给读不了图的模型是一个必然的 400，而且这个 400 会被当成新一轮错误继续往下切、一次烧完整条链。生产默认链 `deepseek-v4-flash`（纯文本）+ `qwen3.7-flash`（视觉）恰好是这个形状。
- **图片不跨轮存活（后端侧）**：`ProjectAiMessage` 只有 content 单列，历史回放只重建文本。多轮能继续看图，靠的是**前端每轮重送 contextItems**——桌面端的内联附件标签与插件端的 attachedFiles 现在都跨轮保留（桌面端那一半是 dev-board#793 K14 ③ 才补上的，此前收到 receipt 就把本轮附件过滤掉，第二轮追问模型手上一个字都没有）。`project_ai_message_attachment` 已经把「哪条消息带了哪些附件、哪些是视觉直送」落了库，但那是给历史 chip 与将来用的；**后端自动回放历史图片仍然没做**——那还要把字节重新读出来编组进消息栈，不是改一行。
- **计费**：平台通道走 `PlatformUsageAccountant` 的账户消费差分，图片怎么计价都被差分吃进去，**金额天然精确**。BYOK 估算也无需改：11 条视觉模型里只有 Gemini 3.6 Flash 有 `pricing.image`（$7.5e-7/张，可忽略），其余的图像开销全折进 `prompt_tokens`，既有分档计价天然覆盖。**口径迁移要知道**：图片从 OCR 网关（按页扣 Credits）搬到 OpenRouter key 计量后，用户会看到 OCR 那项归零、AI 花费变多——同一笔支出换了个口袋，两张账目前没有任何地方加总。
- **`logRequests` 三处已全部关掉**：openai4j 0.23 的 `RequestLoggingInterceptor.logDebug` 在调 `Logger.debug` **之前**先执行 `getBody(request)`（字节码实证），而这个版本不截断 base64——日志级别停在 INFO 一行不打印，却每次请求都把整个请求体物化成 String。一张 5MB 的图 base64 后 6.7MB，最多 30 轮。
- **`ProjectContextHolder` 必须在 assemble 最开头设置**（本次顺手修的既有 bug）：它是 ThreadLocal，`ToolFileGuard` 的项目归属从它取，而那三行 set 原来排在附件注入与活跃文档注入**之后**——@Async 线程上拿到 null 就 fail closed，那句 `Error: no project context ...` 被原样当成文件正文注进 `<file>` CDATA；taskExecutor 池化复用、assemble 从不 clear，还可能拿到**上一个项目**的 id。两种坏法都不报错。测试里 LegalTools 是 mock 的，所以这个顺序错误在单测中完全不可见——`ContextAssemblerServiceTest.projectContextIsSetBeforeAnyFileRead` 直接钉住「读文件那一刻 holder 里是什么」。
- **活跃文档（当前文档 chip）是图片时走同一条视觉路**（dev-board#1013）：病灶是工作台预览标签里开着一张 jpg，它作为 `activeContext` 进来，而活跃文档注入块原来没有视觉分支——无条件 `read_document` → 云端 OCR → CDATA，引导与末位提醒还把它当 Writer 文档讲，于是 Kimi K3 这类能看图的模型回答「只能通过文字识别间接了解」。现在 `ContextAssemblerService.appendActiveImage` 在 `resolveActiveDocumentContent` 之前按 `isVisionCandidate(activeContext)` 分叉：① 同 id 已在 contextItems 里 → 不再读盘/直送/OCR，只留 `<active_document kind="image" note=...>` 指向上方那项；② 生效模型能看图且 `visionAttachments` 未满 `max-images-per-turn` → 字节进 `visionAttachments`（**与附件占同一张数上限**），system 只留标识、不调 read_document；③ 其余一律 OCR 并明示：标签带 `source="ocr" reason=...`、CDATA 顶同一句横幅（`ocrFallbackBanner`，附件与活跃图片共用）、发 `ledger.notice`（OCR_FALLBACK / IMAGE_LIMIT / IMAGE_TOO_LARGE，读不出字时 UNREADABLE 盖过）。图片忽略 `staleBody` 与「有附件只带壳」规则，**不进附件账本**（`ledger.attachment` 不调——进了会被「重新生成」当附件重建）。引导段 `activeImageGuidance`、末位提醒 `activeImageReminder` 都是图片专用文案（zh/en 成对），`templateProfileFact` 对图片不注入。**`lowaDocKind` 对图片仍返回 doc**（它驱动工具可见性），图片分支一律靠 `isVisionCandidate` 判，**别去改 `lowaDocKindOf`**。护栏 `ContextAssemblerServiceTest` 的 `activeImage*` 五条。
- 验证：`mvn test -Dtest=ContextAssemblerServiceTest,AllowedModelsTest,AiModelCatalogControllerTest,ChatModelFactoryTest,AgentOrchestratorFailoverTest,RunLoopCompactorTest`；联网对拍 `RUN_LIVE_MODEL_CHECK=1 mvn test -Dtest=AllowedModelsLiveContractTest`。

**上下文层：当前文档 chip / 附件跨轮 / 上限与降级可见（2026-09-22，dev-board#793 K14 + #801 K21）**

- **一句话**：任何进入模型上下文的东西（当前文档、附件、图片）在界面上都有可见表达与移除入口；任何上限在**触发前**拦截并明示；每一次降级都发 `context_notice`。
- **活跃文档与附件不再二选一**（审查 E-4）。前端原判据 `(!hasFiles && !hasImages && props.activeTab)` 只要挂了任何附件就把 activeContext 置 null，后端整个 `# Active Document` 段与末位 `[系统提醒]` 都不生成——「对照这份对方发来的 docx 改一下当前文档第 3 条」这类跨材料工作流整条被切断，模型只能去 `doc_list_project_files` 摸索或干脆新建文件（dev-board#244 同类病灶）。现在**永远带上**，正文给不给由后端一处判据决定：`ContextAssemblerService.injectActiveDocumentBody(contextItems, activeContext)`，有附件 → 只带壳（id/name + readHint，模型自己 `doc_get_document_text`），无附件 → 照旧注入正文。**只带壳不是降级成什么都没有**：模型知道它存在、知道 id、也知道怎么读。
- **`ContextItem.staleBody`**（新增可选布尔，只对 activeContext 有意义）：客户端没能在发送前把文档落盘时置 true，后端据此也只带壳。**有 inlineContent 时忽略它**——那份正文就是客户端刚从编辑器里取的当前正文。
- **发送前 flushSave（K14 ⑤，审查 E-9）**：`frontend/src/pages/project-overview/flushActiveDocument.js`（零依赖纯函数，同目录 `flushDirtyEditors.js` 的路数），工作台以 `flushActiveDocumentForChat` 作为 **prop** `flush-active-document` 传给 ChatInterface。**超时 1.5 秒**（`prepareInsightDocument` 那条是 10 秒，因为用户知道自己在等一个按钮；聊天回车等 10 秒不可接受）。**失败不阻断发送**，只把 `staleBody` 置 true。判据与 `prepareInsightDocument` 同款：`ready && !docLoadFailed && !_reloading && canWrite !== false && file.id === 目标`，保存后再核一遍 `!dirty && !saving`（「调用返回了」不等于「保存完了」）。**文件没开在 LOWA 里时返回 true**——没有要落盘的东西，返 false 只会无谓降级。
- **当前文档 chip（K14 ①，审查 E-8）**：输入框上方 `.active-doc-chip`，带 ×。合格性复用 `activeTabContext.js` 的 `isContextEligibleTab`（#914 K8：浏览器/artifact/设置这些虚拟标签不是文档）。摘除状态 `activeDocDismissed` **只活在组件里、不持久化**，换文档即复位——它是「这一轮别带」而不是一项设置。两处输入卡片（空态与常态）各渲一份。
- **附件跨轮保留（K14 ③，审查 E-2）**：发送后 `contextFiles` **不再被过滤掉**，`restoreCarriedTags` 把标签重新挂成 `is-carried`（淡态 + 虚线边）。**淡态仍然会继续带上**——这才是 E-2 要的；点 × 移除，点标签本体确认沿用（`confirmCarriedFile`，只是摘掉淡态）。**可发现性（BUG-19，v0.49.0 真机测试 C5-04 用户看不懂虚线）**：淡态标签的 × 常显不等悬停，`title` 走 `chat.carriedAttachmentTitle`；输入框里还挂着淡态标签时（`carriedHintVisible`）卡片上常驻一句 `chat.carriedAttachmentHint`「上轮附件，下一条继续使用，点 × 移除」。**跨轮携带是刻意设计，别再改成发后即清**（那一版被复核撤回）。粘贴图仍然发后即清（已上传成项目文件，要继续用从文件树拖回来）。配套守卫：**「只剩上一轮带过的附件、没有任何新内容」算空消息**，否则发完一轮误按一次回车就会把同一批材料顶着空 prompt 再发一遍。
  - **真机实测抓到的两个坑，都在 `restoreCarriedTags` 的结构里**：① 它**必须挂在 `draftUnchanged`（即 `shouldClearChatDraft`）那个 if 块之外**——本会话第一条消息发出去时输入卡片整块被 `v-if` 换掉（空态 `empty-flow-container` ⇄ 常态 `input-area-wrapper`，两个 `ref="richInput"`），`editorHtml` 已经变成空串、指纹必然不匹配，挂在里面的表现是「第一条之后附件全没了，第二条之后才正常」；② 换掉之后**必须 `await nextTick()` 再插标签**，同步写只会写进马上被销毁的那个 div。它还**只补缺的、不整段重建**（用户可能在这一小段时间里已经打了新的字），已经在框里的只补 `is-carried` 类。
  - **只在同一段对话里成立**：`clearAttachmentDraft()` 在新对话（`startNewChat`）、切历史会话（`loadMessages`）、换项目（`watch(() => props.projectId)`）三处清干净。不清的话换项目时那个 fileId 属于别的项目，后端 `ToolFileGuard` 会拒，用户看到「该附件内容暂不可读」却不知道自己带了这份东西。
- **`project_ai_message_attachment`（K14 ④，长期原则 3）**：`message_id / file_id(String) / name / file_type / kind(file|image|folder) / vision_used / created_at`，索引 `idx_ai_attachment_message`，ddl-auto 建表。**`file_type` 不是凑数的**：「重新生成」要按这份记录原样重建那一轮的 contextItems，而后端判图是「fileType 优先、缺失退回文件名后缀」的双判据，丢了它，一个 `fileType="image"` 但文件名没有扩展名的条目重建之后两边都不命中——既不走视觉直送也不走 OCR。写入口是编排器的 `TurnContextLedger.persistTo(messageId)`（**两个 USER 落库点都要**：主入口与插话 `applyPendingSteering`），数据来自 `ContextTurnSink`。读侧：`ProjectAiMessageService.listByConversationId` 批量回填到 `ProjectAiMessage.attachments`（**`@Transient`，不是 `@OneToMany`**——历史接口是没有事务边界的 REST 序列化，挂懒加载代理正是本仓 OSIV 那串坑的来源），`GET /api/ai/history` 自动带上，前端 `loadMessages` 重建气泡下的附件 chip。**`file_id` 是字符串**：插件侧可能带非数字客户端标识，存 Long 会当场抛。写/读失败都只 log。
- **用户气泡持有完整附件记录 + 按它重建请求（K14 ④ 补充，配合 K11「重新生成」dev-board#790）**：判据与重建都在 `frontend/src/utils/chatAttachments.js`（零依赖纯函数）——`attachmentRecord`（live 那条路：`contextFiles.value.map(attachmentRecord)`）、`attachmentsFromHistory`（历史那条路：`GET /api/ai/history` 的 attachments）、`fileListFromBubble`（把气泡上的记录还原成 `sendMessage({ fileList })` 的形状）。
  - **病灶**：气泡上的 contextFiles 原来只是 `{id,name,isDir}` 的精简副本，历史回灌出来的气泡一个附件字段都没有，于是 K11 的「重新生成」只能传 `fileList: []`——同一个问题重问一次、材料却没跟着走，模型当然给出不一样的答案，而用户以为这是「换一份回答」的正常波动。
  - **两条路的记录形状必须一致**，否则会变成「刷新前能重新生成、刷新后不能」，而这种差别不会有任何东西报错（`chat-attachments.test.mjs` 对 live 与历史两条路重建出的 contextItems 做逐字对拍）。
  - **回退与重新生成（K11，dev-board#790）共用同一份记录**：`confirmRollback` 在 `rollbackToMessage` 截断**之前**一次性取下 `source` 气泡上的全部东西（`resendPrompt` / `resendDisplay` / `rolledBackAttachments = fileListFromBubble(source)`）——截断会把那条气泡摘掉，取晚了就什么都没有了。之后分两条路：**回退**回填文字 + `restoreAttachmentsToInput` 把 @标签 也还原回输入框（只还原文字的话，用户改一个字重发材料就悄悄少了）；**重新生成**不碰输入框，直接 `sendMessage({ fileList: rolledBackAttachments })`——传空数组的话「重新生成」就成了「换一个问题」，模型手上没有当初那几份材料，而用户以为这是「换一份回答」的正常波动。
  - **附件的 `wpsFileId` 历史里没有**：它从来没有随 contextItems 上送过（只有 activeContext 带它），所以历史还原出来的记录里没有这一项——这与当初真正发出去的请求完全一致，不是丢字段。
- **`saveMessage` 现在返回 `Long`（行 id）**，三个重载（五参 / 六参 displayContent / 七参 + clientRequestId，真正落库的是七参那个）都返回，忽略返回值的既有调用方一行不用改。**USER 行落库同时要 `clientRequestId`（K1 的回退定位键）与返回的行 id（K14 的附件挂载点）**——两个落库点（主入口与插话 `applyPendingSteering`）都得同时带上，少一个就各丢一半。附件仓储走 **field 注入 + `setAttachmentRepositoryForTest`**（本服务是 `@RequiredArgsConstructor`，往构造器里加参数要牵动五处手工 new 的测试，同 `addinConvSyncService` 的理由）。
- **`ContextTurnSink`（账本）**：`attachment(fileId,name,fileType,kind,visionUsed)` + `notice(kind,fileId,name,detail)`，六个 kind 常量。**一个附件只发一条 notice**：OCR 也没读出字时 `unreadable` 盖过「怎么降级的」——两条都发的话，一次贴 6 张图界面上就是 12 行小字，用户反而看不到重点。`assemble(...)` 多了一个**带 sink 的 12 参重载**，11 参的保留给既有测试与回放评测。**mock 本服务时要 stub 12 参那个**——编排器调的是它，只 stub 11 参的话 Mockito 返回 null，表现是「组装出来什么都没有」（这次就修了 `AgentOrchestratorInboxTest` / `AddinRequestLanguageTest` 三处）。
- **配额口径统一（K21 ⑧，审查 verify.missed ①④）**：① `buildFolderContextCounted` 回传 `FolderContext(text, filesRead, unreadableCount)`，编排侧**真的递增 totalFileCount**——老实现只把它传进去算余额、回来从不递增，于是拖 3 个文件夹 = 每个都拿满额 10 份、一次注入最多 30 份正文（「多读了」比「少读了」更贵）；老签名 `buildFolderContext` 保留给三个既有测试。② **视觉直送的图片也占 `maxFilesPerContext`**，原来只有 OCR 降级分支才 `totalFileCount++`，实际可注入 4 张图 + 10 份文件，前端按 10 拦就与后端差出 4 份。
- **活跃文档截断上限解耦（K14 ⑥，审查 E-10）**：新配置 `ai.context.files.max-chars-active-document`（默认 200000）。**内联正文的上限也读它**（原来是硬编码常量 `MAX_INLINE_CONTENT_CHARS = 200_000`，注入处再按 `max-chars-per-file` = 50000 砍第二刀，实际生效 5 万，插件每轮上传的正文有一大半白传）。内联路径截断后留 `INLINE_TRUNCATION_MARKER`，注入处**据它判「已经截过了」不再截第二刀**（否则会把那个更具体的标记本身切掉）——但 `truncated` 提示照发。
- **`GET /api/ai/config` 新增 `contextLimits`**：`maxFilesPerContext / maxCharsPerFile / maxCharsActiveDocument / maxImagesPerTurn / maxImageBytes / visionCountsTowardFileQuota`。前端 `chatContextLimits.js` 的 `DEFAULT_CONTEXT_LIMITS` 只是拉不到时的兜底，**必须与后端默认值一致**；`normalizeContextLimits` 对 0/负数/NaN/缺字段一律退回兜底（拿 0 去拦截会让用户一份都加不进来）。
- **前端前置拦截**：`addFile` 走 `admitFileToContext`（到顶 toast `chat.contextFileCapReached`，重复添加静默），粘贴/拖图走 `admitPastedImage`（张数 / 体积两种理由分开报）。**判据都在 `src/utils/chatContextLimits.js`**，不许在组件里再写一份。
- **「模型看不了图」改成常驻提示（K21 ⑨，审查 E-6）**：`visionNoticeKey` 的判据是 `modelVision === false && (有粘贴图 || contextFiles 里有图)`，图片判据 `isImageAttachment` 取 fileType 与文件名后缀的**并集**（桌面端那张映射表没有 bmp，项目树里是 'other'），与插件 `chatSession.js` 同口径。提示从 `v-if="pastedImages.length > 0"` 的缩略图块里挪到输入卡片底部——原来从文件树拖进来的项目图片（走 contextFiles）完全不触发，用户拖一张现场照片进去、模型读不了图时界面上没有任何线索。**`currentModelVision` 仍是三态，未知一律不提示。**
- **Ollama 档 vision 位在模型目录端点归一为 false**（K21 ⑨，审查 E-15）：`AiModelCatalogController` 按 `chatModelFactory.effectiveModelSupportsVision(id)` 判，与实际消息路由对齐（原始供应商默认值不能代替实际路由）。provider 探测抛异常时**不改写**能力位（宁可维持白名单原值，也不要凭一次异常把全体云端用户的模型都标成读不了图）。
- **三种图片降级各说各的原因**（真机实测发现）：原来三条降级路共用一句「这一张图未能直送（超出本轮张数或单张体积上限，或读取失败）」，模型据此告诉用户「因超出**单张体积**限制」，而真实原因是这一轮的**张数**上限——用户会去压缩一张其实不大的图。现在 `OCR_FALLBACK_COUNT/SIZE/READ/NO_VISION` 四句各写各的，**写进 prompt 的原因与 notice 的 kind 一一对应**。前端 `contextNoticeOcrFallback` 的文案刻意**不断言原因**（那条通道也覆盖「读盘失败后改走 OCR」），「模型看不了图」由输入框上方的常驻提示负责。
- **OCR 系统提示不再被当正文**（审查 E-7）：`appendOcrFallbackFile` 现在认 `[System:` 开头并按「读不出来」处理，同时回传 readable 供 sink 发 `unreadable`。原来 `[System: 文件超过大小限制]` 非空、也不带 Error/Warning 前缀，顶着「以下正文由 OCR 从图片转写而来」的横幅进 CDATA。
- **读不出正文的单个附件不再注入空 CDATA**：与 K8 的失败回执同款，改成一句 `该附件内容暂不可读：…` 的说明（中英各一份）。
- 验证：`mvn -B test -Dtest='*ContextAssembler*,*ContextLimits*,*Attachment*,*AiConfig*,*Sse*'`；`npm run test:project-home`、`npm run check:locales`、`npm run check:emits`、`node tests/chat-presentation-ui/run.mjs`。**源码断言挡不住这一层的真问题**——「判据对了但没接上去」「接上去了但写进了马上被销毁的 DOM」这两种都只有真浏览器跑一遍才看得见（本批就是这么抓到的）。

**提示缓存（Anthropic 显式断点，2026-09-03）**

- **一句话**：`runLoop` 每轮都是无状态请求，同一段 system prompt 一轮工具循环最多重发 30 遍；Anthropic 系模型**不做自动前缀缓存**，必须我们自己在 content block 上打 `cache_control`。断点打在通道层 `service/ai/OpenRouterStreamingChatModel`；`ContextAssemblerService` 只做一件事：把易变段挪到 system 末尾并用分隔标记隔开（见下文契约），编排器一行未动。
- **供应商分两类，别搞反**（2026-09-03 核对 https://openrouter.ai/docs/features/prompt-caching）：OpenAI / Grok / Moonshot / Groq / DeepSeek / Z.AI / Gemini 2.5 **自动**做前缀缓存，请求体不需要任何标记，加标记反而是无谓的报文变更；**Anthropic 与 Alibaba（Qwen）必须显式开启**（文档原文 "require you to enable it on a per-message basis"），不打标记就一个 token 都不缓存。两家都接了。
- **Qwen 比 Claude 更要紧，别只顾着 Anthropic**：白名单里两条 Claude 都是 `Region.INTERNATIONAL`，**境内直接 403 region**（真机实证），也就是说 Anthropic 那半边只对能走国际网络的用户生效；而 `qwen/qwen3.7-flash` 是 `ai.auxModel` / `ai.subagentModel` 的默认值、子 Agent 拿它跑完整工具循环、且是 `Region.GLOBAL`。
- **判据是双份的**：`requiresExplicitPromptCache(modelId)` = 模型 id 前缀 `anthropic/` / `qwen/` / `alibaba/`（忽略大小写）**或** `AllowedModels` vendor ∈ {ANTHROPIC, ALIBABA}。只认枚举会漏掉 `ai.subagentModel` / `ai.auxModel` / 故障转移链上被配的白名单外 id（`:beta` 变体、新型号），那些请求会静默按全价跑。
- **为什么是「序列化后改写 JSON」而不是构造对象**：openai4j 0.23 的 `SystemMessage.content` 是 `String`、`Content` 只有 type/text/imageUrl 三个字段（字节码实证），都塞不进 `cache_control`。`markSystemForCaching(body)` 在 `Json.toJson` 之后改写**第一条** system 的 content。
- **摘标记必须在序列化之前**：不做显式缓存的通道走 `stripVolatileSeparator(messages)`——在 `toOpenAiMessages` **之前**把标记从 `SystemMessage` 里去掉，标记绝不能漏进报文。护栏是 `OpenRouterPromptCacheTest.nonAnthropicRequestBodyIsSemanticallyIdentical` 与 `nonAnthropicStripsSeparatorAndStaysSemanticallyIdentical`（用 `Json.toJson` 重建等价请求，**解析成树逐字段对比**），任何波及全体模型的报文改动都会让它们红。
- **请求体统一压成紧凑 JSON（`OpenRouterStreamingChatModel.compact`，dev-board#750）**：openai4j 的 `Json` 开着 `INDENT_OUTPUT`，而工具 schema 嵌套很深——**200 个工具的请求体里 23.5% 是纯空白**（213110 → 163026 字节），且工具规格每轮都要重发。直连 openrouter.ai 实测（用不存在的模型让上游读完就 400，计时不含 prefill）：紧凑 197796 字节 836ms / 缩进 262694 字节 925ms，约 **90ms/轮**，链路越慢省得越多。**token 计费不受影响**（实测 promptTokens 52861 → 52855，差值是时间戳噪音）——上游按解析后的结构重新渲染进 prompt，不是按我们的原始字节。**所以旧的「字节级快照」护栏已不成立**，改成了树对比 + `requestBodyCarriesNoIndentation`（请求体里不许出现换行）。
- **只要求标出问题的合同审查不许动正文（dev-board#2826）**：`contract-review` 生效、而律师到现在为止的全部指令（`guard.opinionInstructions`，含对提问的回答与插话）只要求标出问题时，`editRefusal` 摘掉并拒绝改动既有文件的工具，只留批注与撤销（`MARK_ONLY_TOOLS`）。只写在提示词里挡不住：实测有的轮次改违约金数额和期限。判据在 `MarkOnlyRequest`，用**白名单剩余法**：审查、标注、立场、「不要改」、虚词逐个去掉后一个字都不剩才算，拿不准就按原来的办；不要改成列举「改」的说法，列不完，漏一个就把律师真要的修改拒掉。同时在栈末提醒模型「正文没有改动，可说按批注修改」。没点问题卡、直接打字回答时靠 `AgentInboxService.openQuestion`（只读上一轮的提问，隔一轮即失效）延续，只延续这一条约束，不恢复技能。
- **只打 1 个断点**：Anthropic 上限 4 个，本次预算全给 system（每轮重发、体量最大，Office 插件会话把最长 20 万字符的正文内联在里面）。历史消息的滚动断点、以及 OpenRouter 的「顶层 `cache_control` 自动推进断点」模式都没接。**改写失败一律原样返回**：打不上标记只是不省钱，绝不能让本轮对话失败。
- **短于最小长度不报错，只是不缓存**：Anthropic 最小可缓存前缀 Sonnet 4.x / Opus 4-4.1 = 1024 token，Haiku 3.5 = 2048，Opus 4.5+ 与 Haiku 4.5 = 4096。刻意**不在代码里判长度**——那要维护一张会腐烂的阈值表，而多打一个标记是空操作。
- **分隔标记契约（跨轮次命中的全部机制）**：`ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR` = `"\n\n<!-- awd:volatile -->\n"`，在 system 里**恰好出现一次**，由 `assemble()` 在最后一步拼上。它把 system 切成两段：
  - **稳定段（标记之前，打断点）**：基底 prompt + enforcement + 模式约束 + skill 注入 + `# User Context Files` + `# Active Document`（含最长 20 万字符的内联正文）。
  - **易变段（标记之后，不打断点）**：`# Current Context`（Current System Time / Agent Mode / Phase / Project ID / Task List ID / Plan ID）+ `## Phase Instructions` + `# 项目记忆` / `# 相关记忆` / `# 用户偏好与习惯`。
  通道层 `markSystemForCaching` 按标记拆成两个 text block，只给第一块打 `cache_control`，**标记本身被吃掉、模型永远看不到**；没有标记时退化成「整段 system 一个断点」（旧行为兜底）。
- **易变段在三种通道下的实际形态（dev-board#750，别只记住上一条）**：上一条只对**显式缓存**的通道（Anthropic / Qwen）成立——那里 system 被拆成两个 content block，只给前一块打断点。自动缓存的通道（DeepSeek / OpenAI / Grok / Moonshot / Groq / Z.AI）原先走 `stripVolatileSeparator`，易变段被原样拼回 system 的尾巴，于是**整段 system 每轮都不一样、前缀缓存零命中**；现在改成按标记拆成**紧随其后的第二条 system 消息**（`splitVolatileSystem`）。直连实测（`deepseek/deepseek-v4-flash`，33KB system + 200 工具，prompt 51477）：
  - 前后两次请求**完全相同** → `cached_tokens` = **51456**（99.9%）；
  - **只把 system 末尾的时间戳改了 7 秒** → `cached_tokens` = **0**（不是「命中到时间戳为止」，是整个前缀全丢）；
  - 把同一段易变文本**搬进用户消息**、system 保持不变 → 预热后 `cached_tokens` = **35584**；
  - 把它**单独做成第二条 system 消息** → 预热后 `cached_tokens` = **40192**，且模型确实读得到（问「当前系统时间是哪一年」答「2031」）。
  TTFT 影响（4 组配对，中位数）：命中 2870ms / 未命中 3547ms，约 **0.7s/轮**；更大的一块是**每轮少付约 4.4 万个全价输入 token**（缓存读价约输入价 1/10）。
  改前/改后 A/B（同一段 system，每轮换时间戳，各 6 轮）：拼成一条 `cached_tokens` = 0/0/0/1792/1792/1792；拆成第二条 = 45568/33792/45568/45568/47360/33792。
  **三条硬约束**：① 模型读到的文字一字不变，变的只是消息边界（第一条 = 标记之前，第二条 = 标记之后，测试里对拼接结果做了逐字断言）；② 适用范围是 `splitsVolatileSystem` 里那份**逐个实测过的名单**（`VERIFIED_MULTI_SYSTEM`），不是推导出来的规则——判错的代价是 400 打掉用户一整轮，收益只是省钱，所以「没有正面证据就不拆」。2026-09-21 探针（每个模型一次请求、不预热，第二条 system 里塞一个只出现在那里的事实「2031年」再问它）：deepseek-v4-flash / deepseek-v4-pro / glm-5.2 / kimi-k2.6 / kimi-k3 / seed-2.0-lite / minimax-m3 / grok-4.5 **全部 200 且答出 2031，放行**；`openai/gpt-5.6-terra` 与 `google/gemini-3.6-flash` 拿到 403 `This model is not available in your region.`——**是本机出口被地域拦，不是拒收多条 system**（单条 system 的最小请求同样 403，换走本机系统代理仍 403），属「未能验证」不是「验证失败」，一律退回拼接。**2026-09-22 复验（dev-board#812 K32 ④）：那两条已经连得上了，接受性探针也都过了（HTTP 200 + 答出 2031），但仍然不加**——因为名单的判据不是「能不能拆」而是「拆了省不省钱」，而 A/B 缓存对拍（56260 字符稳定段 + 每轮变化的易变段，各 4 轮）显示两条都是**零收益**：`openai/gpt-5.6-terra` 两种形态 `cached_tokens` 全是 0；`google/gemini-3.6-flash` 两种形态都是 8170，而且**两种形态的 prompt_tokens 完全相等（13801）**——证实 OpenRouter 把多条 system 合并成了一个 `system_instruction`，拆开在线上是不折不扣的空操作（这也把原来只是推测的那条 Google 理由坐实了）。③ 要新开一个模型，先补一次同样的探针（**HTTP 200 + 答得出第二条里的事实**两条都要，现在有可重跑的 `MultiSystemSplitLiveProbeTest`，`RUN_LIVE_MODEL_CHECK=1` 门控），**再跑一次 A/B 确认 `cached_tokens` 真的变好**，两样都有了才把 id 加进 `VERIFIED_MULTI_SYSTEM` 并在那段 javadoc 的表里补一行；白名单外的 id（自配 aux/subagent 模型、故障转移新型号、`:beta` 变体）恒不放行。
- **地雷一：任何每轮可能变的内容，一律 append 到标记之后**。写进稳定段的话缓存永远不命中，**不报错、只是静默按全价计费**——没有任何东西会告诉你。特别注意：`# 相关记忆` 是按 `userPrompt` 现查的（`ContextAssemblerService` 里 `retrieveMemories(projectId, userPrompt, null, 5)`）且排序带随机项，**同一个问题两次的结果都可能不同**，所以它必须在标记之后（这就是为什么易变段不止 `# Current Context` 那几行）。同理，**`assemble()` 里 `systemText.append(SYSTEM_VOLATILE_SEPARATOR)` 那一行之后再往 `systemText` 追加任何东西，都会掉进被缓存的前缀里**——新增注入段要么放在标记之前（确认它稳定），要么 append 到 `volatileText`。
- **「末位」语义没有被破坏**：本仓真正的末位约束是**挂在用户消息尾部**的 `[系统提醒]`（`activeDocumentReminder`），不是 system 的尾巴；system 里那些「必须/禁止」类指引（#419 的 `office_replace_batch` 批量指引、纯文本约束等）仍在稳定段的末尾，易变段排在它们之后不算把它们从末位挤走——易变段是状态与记忆，不是行为约束。新增行为约束仍按老规矩挂用户消息末位。
- **验证「稳定」这件事本身要靠测试**：`ContextAssemblerServiceTest.volatileFieldsLiveAfterTheSeparator`（标记恰好一次、时间戳/阶段/阶段指引都在标记之后、内联正文在标记之前）与 `stablePrefixIsByteIdenticalAcrossTurns`（连续两次 assemble 的标记前半段逐字节相同）。
- **turn 内本来就命中**：`assemble()` 每条用户消息只调一次（`AgentOrchestrator:512` 是全仓唯一调用点），递归 runLoop 复用同一个 messages 列表，所以一轮工具循环里第 2..N 次往返用的是同一段 system。分隔标记要解决的是**跨轮次**那一档。
- **可观测性是唯一的判据**：`ReasoningStreamingHandler.onCacheUsage(promptTokens, cachedTokens, cacheWriteTokens)`（第三个 default 方法）→ `AgentStreamHandler` 打一条 info `Prompt cache conv=… model=… promptTokens=… cachedTokens=… cacheWriteTokens=…`。**没有它，system 里多一个变动的字节就会让缓存永久失效而无人知晓。** 字段两套名都认：OpenRouter 统一的 `prompt_tokens_details.cached_tokens` / `cache_write_tokens`，以及部分直通时露出的 Anthropic 原生 `cache_read_input_tokens` / `cache_creation_input_tokens`——**openai4j 0.23 的 `Usage` 一个都没有**（只多一个 `completion_tokens_details`），只能从原始 JSON 树读，所以 `Response.tokenUsage()` 这条路是死的。没有缓存字段时不回调（避免日志里全是 `cached=0`）。**落库**：`AgentStreamHandler` 把本轮的 cached/cacheWrite 记下，随 `TokenUsageService.recordUsage(..., cachedTokens, cacheWriteTokens)` 写进 `token_usage.cached_tokens / cache_write_tokens`（可空 Integer，ddl-auto 建列；null = 上游没回缓存字段，与 0 区分；不参与计费）。`[Round]` 日志另带 `toolsHash`（下发工具名排序哈希）与 `toolsOrderHash`（按下发顺序），`scripts/eval/model-matrix.mjs` 据此报命中率、计费等价（= 提示词 − 0.9·命中）与「工具集变化轮数」。
- **不改计费**：`TokenUsageService.calculateCost` 与 `AllowedModels` 的定价建模一字未动，BYOK 估算命中缓存的轮次仍偏高（已知偏差，`AllowedModels` javadoc 的「刻意不建模提示缓存命中价」那段仍然成立）；平台通道走 `PlatformUsageAccountant` 真实扣费，天然精确。把缓存读价（约输入价 1/10）与写价（5 分钟 TTL = 输入价 1.25x）建模进单价表是另一张卡。
- 验证：`mvn test -Dtest=OpenRouterPromptCacheTest,ContextAssemblerServiceTest,OpenRouterStreamingChatModelTest,StreamingTransportFailureTest,AgentStreamHandlerReasoningTest`。

**首 token 之前的准备链（dev-board#812 K32，改 assemble / 通道构建前必读）**

- **扇出并行（K32 ①）**：`assemble` 开头把五段彼此独立的读取提交给 `contextExecutor`——记忆索引（`memoryDocumentService.contextIndexes`，共享空间时会走 HTTP）、项目记忆、关键词记忆检索、用户级记忆、全量历史加载——让它们与紧接着最慢的「逐个附件抽取」重叠，到各自注入点再 join。**拼接顺序与文本一字不变**，join 的位置就是原来调用的位置。
  - **池必须是独立的、且是 CallerRunsPolicy**（`AsyncExecutorConfig.contextExecutor`，8/16/队列 64）。不能复用 `taskExecutor`：assemble 本身就跑在它上面，同池提交再阻塞等 = 池内死锁；而且那个池是 **AbortPolicy**，队列满时提交会抛 `RejectedExecutionException`，直接掀翻一轮正常对话。CallerRunsPolicy 的退化方向是「就地串行跑掉」——慢一点，绝不会死也绝不会抛。
  - **ThreadLocal 必须显式重放**（`fanOut` 里统一做）：`ProjectContextHolder`（`ToolFileGuard` 的项目归属）与 `PlatformAiUserScope`（花谁的额度）都不跨线程池传递。今天这几个任务全是纯 DB 读，但裸提交等于埋雷——哪天有人往 `contextIndexes` 里加一条走 `ToolFileGuard` 的路径，它会 fail closed 返回一句 `Error:` 而**不是抛异常**，静默注进上下文。任务跑完必须 `clear`：池是复用的，留着值下一轮可能拿到**上一个项目**的 id。
  - **异常语义不变**：`join` 会包一层 `CompletionException`，`fanOut` 拆掉包装把原异常原样抛回，否则上层按异常类型分支的代码会全部落空。
  - **池为 null 时整条退化成串行**（各单测、回放评测、手工 `new` 的实例走这条），输出逐字节相同——护栏 `ContextAssemblerServiceTest.parallelAssemblyProducesByteIdenticalOutput`（该用例对「并行分支少追加一段」这种改动会转红，已实测）。
- **读路径不许同步写（K32 ②）**：`MemoryManager.touchMemories` 投递到 `memoryExecutor` fire-and-forget。`lastAccessedAt` 纯粹是使用统计、本轮没有任何东西读它，而它挡在首 token 前面，还会对命中的记忆行取写锁、与 `MemoryPipelineService` 的异步写侧管线抢同一批行。池未注入时就地执行（行为与改造前一致）。护栏 `MemoryTouchAsyncTest`。
- **基底 prompt 按语言各缓存一份、项目记忆一轮只读一次（K32 ③）**：原来每轮 new 一个 `ClassPathResource` 读 28926（中）/54095（英）字符，打成 jar 后是每轮一次 zip entry 解压；`getProjectMemory` 则在注入处与压缩处各读一次。**读失败不进缓存**（返回兜底文案但下一轮再试），免得一次偶发 IO 故障把整个进程的 prompt 钉死成「You are a helpful AI Assistant.」。
- **OkHttp Dispatcher（K32 ⑤）**：`ai.model.open-router.max-requests-per-host`，默认 **32**。不配就是 OkHttp 默认的 **5**，而我们所有流量打同一个 host——全进程同时最多 5 轮对话在途，第 6 个并发会话开始排队（请求停在 `readyAsyncCalls` 里根本没发出去，表现是「一直转圈、没有报错」，看门狗的首字节 60s 还会先把它判成死流去重试/切模型）。更要命的是这个槽位在**整轮工具执行期间**都被占着（工具执行与递归 runLoop 都在 OkHttp 回调线程里，编辑器桥 180s / `dispatch_subtask` 630s / AI PPT 十几分钟）。Dispatcher 挂在被缓存的 client 上，所以改这个值要 `clearCache()` 才生效。全局 `maxRequests`（默认 64）没动，是外层上限。
- **请求体一遍序列化（K32 ⑧）**：`compactJson(rb.build())` 取代 `compact(Json.toJson(...))`。原来是「序列化（带缩进）→ 解析 → 再序列化」三遍，对象是约 160KB、工具 schema 嵌套很深的请求体，每轮都做。敢直接换 mapper 的依据：openai4j 0.23 的 `Json.OBJECT_MAPPER` 经字节码确认就是 `new ObjectMapper().enable(INDENT_OUTPUT)`——没有命名策略、没有 mapper 级 NON_NULL，那些约定全在 DTO 注解上。**输出必须逐字节相同**，护栏 `OpenRouterPromptCacheTest.compactSerializationMatchesTheOldThreePassPipeline`。dev-board#750 的紧凑输出契约与 `requestBodyCarriesNoIndentation` 都保留。
- **建连与 POST 并行（K32 / 审查 C-04）**：`useAgentStream.sendMessage` 不再 `await connectSSE` 才发 POST——两件事同时在途，POST 受理之后才 `await connectPromise`（失败仍走同一条错误处置，只是不再挡在前面）。病灶是后端每轮收尾主动关流（`endRunAndDrain`），而 `connectSSE` 只在 `sseAbortController && isConnected` 时短路，于是**第二条及以后的每一条消息**都要先付一次完整建连往返，且整段串在「按下发送 → 首字」里。
  - **后端必须同时有那道护栏，否则这条改动会丢事件**：`SseEmitterService` 新增「已送达水位」`deliveredHighWater`（只在 `emitTo` **写成功后**推进），`replaySince` 在**没有 Last-Event-ID 时**改用它当游标。此前空游标一律返回 0——而**一条会话的第一轮根本没有游标可带**，于是 POST 抢先发出的那几个事件进了缓冲却再也捞不回来。
  - **刻意不是「没游标就把整个缓冲倒出来」**：那样刷新页面会把已经从 `/api/ai/history` 读到的内容再收一遍，变成重复正文。水位保证「送达过的绝不重发」，刷新场景下补发数恒为 0（既有用例 `noLastEventIdReplaysNothing` 的结果因此不变）。水位必须与 `replayBuffers` 一起 purge，单独清掉会让空游标把「其实都送达过」的那段再倒一遍。
  - **实测（隔离后端 9885）**：本机建连本身只要 **4~6ms**（历史 0/3/8 轮分别是 4/4/6ms 中位），所以桌面端本地这条省下的时间在 LLM 首字（2.4~5s）面前可以忽略；它治的是云后端 + 慢网络那一档，**本机量不出来，别拿本机数字说它快**。真正在本机能验到的是护栏：把窗口人为拉到 1.2/2.5 秒后，baseline 丢 `skill_update`（`inbox_updated` 也只收到 1 条），本改动全部补回（3 条）。正文不受影响是因为模型首 token 本来就在 2 秒之后，那时连接早已建立。
- **text_delta 按帧合并（K32 ⑨）**：`AgentStreamHandler.emitText` 合流，**16ms 窗口或累计 200 字符，谁先到**；**本轮第一段文本不进窗口、立即发**（首字节感知不许变慢）。选后端合并而不是前端合并：前端合并只省 Vue 那一半，后端的 JSON 转义、重放缓冲入队/裁剪、HTTP chunk 三笔照付，而且 SSE 重放缓冲按**条数**裁剪，条数降不下来断线重连要补发的量就降不下来。事件语义一字未变（前端仍然只是把 content 追加上去），前端不用改。**实测（隔离后端 9885，同一组 6 轮对话，origin/master vs 本改动）**：`text_delta` 条数纯对话 16/25/20 → 5/7/9，带历史的多轮 61/27/55 → 31/10/23。另一个顺带被治住的问题：`SseEmitterService.REPLAY_MAX_EVENTS = 512`，而**一条 600 token 的回答在合并前就已经把重放缓冲冲爆了**（单测实测留下 511 条、最早的那些被挤掉）——断线重连补发时正文开头是缺的。
  - **每一个会改变事件顺序的地方都必须先 `flushPendingText()`**：artifact、token_usage、bubble_end、error，以及交给编排器回调之前。漏一处的表现是「气泡已经结束了，正文才姗姗来迟」，而且只在合并窗口恰好没到期时偶发。
  - **兜底 flush 刻意不复用 `WATCHDOG` 那条单线程**：它跑的是「判流有没有死」的轻量检查，而 flush 里要 `emitter.send`（写 servlet 输出流，慢客户端会阻塞）——混在一起时一个卡住的浏览器就能把全进程的流看门狗拖停。绝大多数 flush 其实由生产者线程（OkHttp 回调，也就是今天每个 token 发送所在的同一条线程）上的字符数/时间判断触发，调度器只管「停了但缓冲里还剩一小截」那一种尾巴。护栏 `AgentStreamTextCoalescingTest`。

**思考记录的持久化与断线恢复（dev-board#1060，2026-09-29）**：病灶是「进行中的对话切走再切回，思考记录全没了」——旧的 state_recovery 只带模型正文 token，思考型模型（Kimi K3）头一两分钟全是 reasoning，快照是 0 字符，思考卡从零开始；刷新后历史里也没有（reasoning 从不落库）。现在一个助手段（一条 ASSISTANT 消息）的流式痕迹由 `service/ai/TurnStreamTrace` 记两份：
- **回放日志 → state_recovery**。载荷 `{content, startedAt, serverNow, events:[{type:"text"|"reasoning", content, at[, lastAt]}]}`：`content` 原义不变（只有模型 token，**Office/WPS 任务窗格 `chatSession.js` 读它，别改**）；`events` 按发生顺序记正文增量（模型 token **加上编排器 `sendTextDelta` 补发的工具过程标签**——只记 token 的话切回来过程卡也没了）与思考增量，同类相邻合并，每段带服务端毫秒时间戳；`startedAt` 是本段开始时间。上限 256K 字符，超了从最早一整段丢起。写入点只有三处：`RunGuard.appendStream`（onToken）、`RunGuard.appendReasoning`（handler 的 `setOnReasoning`）、`sendTextDelta`；**新增往前端推正文的路径必须也经 `sendTextDelta`，否则重连后那段看不见**。
- **思考块 → `project_ai_message.reasoning`**（可空 TEXT，ddl-auto 建列；H2/PostgreSQL 无长度限制，MySQL 档 TEXT 64KB，单条上限 20 万字符，超出标 `truncated`）。JSON `[{text, startedAt, endedAt, anchor[, truncated]}]`，**每次调模型一块**（runLoop 每轮 `trace.beginModelRound(executionLog)` 另起一块，中间出现正文/工具过程也另起），`anchor` = 这块开始时执行日志里的 `<process` 个数。落库走 `upsertAssistantMessage` 的**六参重载**；本段没有思考时编排器仍调五参（非思考型模型路径与改造前逐字一致，也不打断几十个只 stub 五参的测试）；六参里 reasoning 为 null 时不动已有值。fork / 回退存档（`copyInto`）一并复制。**红线同 displayContent：ContextAssembler 不许读这一列**，思考不回喂模型。
- 段边界：`RunGuard.startAssistantSegment()`（插话落库之后）调 `trace.resetSegment()`，与前端 `input_applied` 新起气泡对齐。
- **前端恢复**：`useAgentStream.handleStateRecovery` 见到 `events` 数组走 `replayRecoveryEvents`，否则走旧的 `processTextStream(content)`（旧后端兼容）。重放前按 `startedAt` 把根级思考卡置 thinking（「思考中 N 秒」从发送那刻续算），逐段把模块级 `replayClock` 设为该段时间（`serverNow` 换算本机时钟），text 走 `processTextStream`、reasoning 走 `appendReasoning`——落点、合流、收尾与实时完全同一条路。解析器里与思考/工具起止相关的时间一律取 `nowMs()`（平时 = Date.now()），**别在 appendReasoning / settleRootThinking / handleTag 里写回裸 `Date.now()`**，否则重放出来的时长全挤在重连那一毫秒。
- **前端历史**：`parseAssistantHistory(content, reasoning)`（ChatInterface.loadMessages 传 `msg.reasoning`）按 anchor 把正文切到「第 k 个 `</process>` 之后」，在那里 `appendReasoning(block.text)` 再接着解析——anchor=0 进顶层思考卡（多块 anchor=0 接着写同一张卡），anchor=k 挂到第 k 个过程卡末尾，与实时 appendReasoning 同口径；折叠态时长用落库的 `endedAt-startedAt`。坏 JSON / 缺字段一律当作没有。
- 护栏：`TurnStreamTraceTest`、`AgentOrchestratorReasoningRecoveryTest`（中途载荷按序带全 + 两块 anchor 0/1 落库）、`ProjectAiMessageServiceTest` 的思考记录一条、`frontend/tests/project-home/reasoning-recovery-history.test.mjs`（重放、首 token 未到的读秒、老后端、历史挂回原位、老消息不变）。真链路 2026-09-29 实测（隔离后端 9797 + Kimi K3 + BYOK）：收 30 条 reasoning_delta 后断开、3 秒后重连，state_recovery 带 3 段 events（思考 124 字 / 正文+工具过程 248 字 / 思考 66 字）与 startedAt，重连后又收 143 条增量到 bubble_end；历史行 reasoning 两块 anchor=0（124 字）/ anchor=1（436 字），content 里不含思考文本。

**一轮对话的时间都花在哪（dev-board#750 实测口径）**：`TurnTimings`（`service/ai/TurnTimings.java`）在 DEBUG 下打两条分段行——`[Timing] prep`（落库 / skill 激活 / 组装 / 取模型）与 `[Timing] round`（本地压缩 / 工具规格准备），`[Timing] assemble` 再把组装拆成 prompt/files/activeDoc/memIndex/memory/historyLoad/historyCompress。**默认 DEBUG 关闭时是共享的空操作实例，零分配零输出**，要看就临时 `--logging.level.com.checkba.service.ai=DEBUG`。本机实测结论：**服务端准备段 3~25ms，历史加载恒 0ms（8 轮会话里一路不涨）**，而同期 `Stream TTFT` 是 2.6~5.7s——**「AI 慢」几乎全在上游，不在我们这一侧**；总时长则由**轮数**决定（实测一条会话第 1 轮 2 个 LLM 往返、第 6 轮 7 个）。排「为什么慢」时先看 `[Round]` 的轮数，再看 `Stream TTFT`，最后才怀疑 `[Timing]`。

**工具注册与执行**
- `service/ai/ToolRegistry.java`（428 行）— @PostConstruct 扫 AgentToolComponent 的 @Tool；getAllSpecifications / execute（反射+服务端强注入 projectId/conversationId/userId+容错类型转换）/ resolve；别名表 TOOL_NAME_ALIASES/ARG_ALIASES/LEGACY_DEFAULTS。**插件启停过滤也在这三处消费点**。
  - **`TOOL_NAME_ALIASES` 现在是空表，而且应当一直是空表**（dev-board#807，审计 A11）。别名的代价是**静默改道**：模型以为调了 A、实际跑的是 B，回喂里一个字都没提。最后一条 `search_laws → search_web` 已删——它把「查法条」改道成一次**公网搜索**，而仓里有 law_search / law_search_keyword / law_recognition / get_law_article 四个真法源工具，模型拿到网页摘要却当法条原文引用，在法律场景里是直接的正确性风险。要容错模型写错的工具名，**改 `UNKNOWN_TOOL_HINTS`（not-found 时的指路文案），不要往别名表里加**：那里只多花一次 LLM 往返，而且日志里看得见模型原本想调什么。XML 兜底分支也会把这句指路原样带给模型（只回一句 "Unknown tool" 它无从纠正，下一轮多半换个同样不存在的名字再试）。护栏 `ToolRegistryTest` + `ToolChoiceSurfaceTest`。
- **LEGACY_DEFAULTS 只许给「可选参数」代填，绝不许给必填参数代填**（审计 A4）：`bindArguments` 的顺序是**先补缺省再转换**，所以这里填了值、方法里的 null 守卫就永远走不到——等于把一处写好的防护重新打开。踩过的坑：`doc_get_paragraph.paragraphIndex` 与 `doc_modify_paragraph.paragraphIndex` 曾缺省 1，而 `DocumentEditTools.rejectBadParagraphIndex` 正是为「模型漏传段落号」写的守卫，结果 doc_modify_paragraph 漏传时不报错、而是对**第 2 段**（0 基 index=1）做一次模型从未主张过的整段替换（修订模式下用户还很可能直接接受）。两条已删；`doc_find_replace.replaceAll` 也搬回工具自身（口径不变：不传即替换全部，只想改第一处必须显式 false）。留下的四条都是真·可选参数。回归 `ToolRegistryLegacyDefaultsTest`（走整条 execute→bindArguments→方法 的链路；直接调方法的 `ParagraphIndexBaseTest` 绕过 bindArguments，证明不了这件事）。
- **工具可见性是五层闸（外加两道子闸 ①b / ②b），判据分别在不同地方**（改任一层前先分清是哪一层）：
  ① **会话客户端能力**（`ClientCapabilityService.isToolVisible`）：LOWA 会话只见 doc_/sheet_/slide_，
     Office 插件会话只见 office_* 且按宿主 Word/Excel/PowerPoint 再分，none 两者皆无；
     **唯一的例外是纯后端的权威清单 `doc_list_project_files`**（`ClientCapabilityService.BACKEND_ONLY_DOC_TOOLS`，
     dev-board#1065 审计 T-01）：它只查 project_file 表、不经编辑器桥，三档会话都可见（LOWA 照旧过活跃文档类型闸，
     它本来就在 `KIND_AGNOSTIC_LOWA_TOOLS` 里；声明层 `requiresHost` 仍叠在前面）。**开例外而不是改名**：
     这个名字被十来个工具描述与多份提示片段引用、还写在老会话执行日志里，改名要么留别名（别名表应当一直是空表）、
     要么让那些引用同一刻全部失效。其余 doc_* 在 Office/none 会话里照旧不可见（`ClientCapabilityServiceTest` 钉着）；
     **WEB 档（网页版工作台，W1，设计 readiness/w1/W1-design.md）是白名单，先于前缀链与声明层判定**：
     只放 `WebClientToolSurface.EDITOR_TOOLS`（= `EDITOR_EXECUTED_TOOLS` 网页 iframe LOWA 执行的 Writer doc_* ∪
     `HOST_HANDLED_TOOLS` 桌面由宿主页处理的 `doc_open_file`/`doc_start_stream`/`doc_restore_checkpoint`，网页客户端 P5 自建宿主处理器；
     两者都过活跃文档类型闸）与 `BACKEND_TOOLS`（纯后端，含 `doc_list_project_files`/`doc_list_evidence`），`DENIED_TOOLS` + `DENIED_PREFIXES`（office_/ref_/sheet_/slide_/pptx_/litigation_/version_/
     plugin_dev_/capability_）一律不可见；名单外的名字只可能是插件/MCP 工具，仅当所属插件 manifest `hosts` 含 `"web"`
     （`PluginService.supportsWebClient`，由 `ToolRegistry.init` 推入 `setWebPluginToolPredicate`）才放行，用户自配 MCP 永不。
     **新增内置工具必须在 `WebClientToolSurface` 归类**，`ClientCapabilityWebSurfaceTest` 枚举真实注册表、没归类就红。
     **编辑器执行工具 ⊆ 网页执行器能力**：`ClientCapabilityWebEditorActionsTest` 把每个 `EDITOR_EXECUTED_TOOLS` 映射到它发出的编辑器 action
     （`EMITTED_ACTIONS`，与源码扫描对拍），对拍 `backend/src/test/resources/web-client/editor-capabilities.json`——官网仓
     `web-workbench/src/editor-capabilities.json` 的副本，钉在测试里的 `PINNED_WEBSITE_COMMIT`/`PINNED_CORE_COMMIT`/`PINNED_ENGINE`。
     官网 vendor 追版后按测试类注释里的 `gh api … -H 'Accept: application/vnd.github.raw'` 命令刷新副本并改这三个常量；
     改了工具发出的 action 要同步 `EMITTED_ACTIONS`，新 action 不在清单里就追平官网 vendor 或把工具移出 WEB 白名单。
     **网页会话不许回落到 LOWA**：Origin ∈ `security.cors.web-origins`（chat/connect）或 `X-Client-Instance` 以 `web-` 开头（connect）
     → `markWebClient` 把会话钉在 WEB（之后声明 lowa/未知/漏带都不放宽，未登记时也按 WEB 兜底），chat 把 `clientCapability:"web"`
     写回请求体，inbox 重启回放同样是 web。片段 `prompts/tools-web(.en).md`（只教白名单工具 + 网页边界）。
     网页会话每用户最多 `AgentOrchestrator.WEB_ACTIVE_RUNS_PER_USER`=3 个活跃轮次，超出的留在 inbox pending（回执 runId=null，不报错），
     任一网页轮次收尾（`endRun`/`endRunAndDrain`）后在 `web-run-admission` 线程按序接纳（异步：不在本会话锁里拿别的会话锁）。
     回归 `ClientCapabilityWebSurfaceTest`、`ClientCapabilityServiceTest`、`AiAgentControllerTest`、`AgentOrchestratorInboxTest#webRuns*`、`CorsPreflightHeadersTest`；
  ①b **工具自报的宿主依赖**（dev-board#799，`@ToolMeta.requiresHost = NONE|LOWA|OFFICE`）：
     叠在前缀链**之上**的声明层，**只收窄、绝不放宽**（两层都通过才可见）。前缀链是既有公开契约、
     一行没动；无前缀的工具从此自己声明，不再往 `ClientCapabilityService` 里塞名字清单。
     **判据是收尾经不经 `EditorBridgeService` 的四个文档级 UI 指令**——`sendOpenFileAction` /
     `sendReloadFileAction` / `sendTextReloadFileAction` / `sendPptConfigAction`，这四条都指名
     一份文档、要求桌面前端把它打开或重载。`sendRefreshFilesAction`（刷文件树）与
     `sendComponentRequiredAction`（引导下载组件）**刻意不算**：它们是环境通知不是交付物，
     按它们判会把 `write_docx` / `create_folder` 一并锁进 LOWA，Office 会话里连新建文件都做不了。
     今天声明 LOWA 的 22 个：`pptx_open_file` / `pptx_generate` / `pptx_apply_format` /
     `litigation_render` / `litigation_timeline_render` / `pdf_to_word` / `pdf_highlight` /
     `pdf_annotate` / `pdf_redact` / `pdf_replace_text` / `text_write_file` / `text_find_replace`，
     外加 dev-board#1065 T-10 的**管线前置步骤**九个与 T-25 的 `doc_export_pdf`。
     **判据的延伸（T-10）：一个工具唯一的用途是给某个已声明 LOWA 的工具供料，它也声明 LOWA**——
     `litigation_reference` / `litigation_checkpoint`（供 litigation_render）、`litigation_timeline_start` /
     `litigation_timeline_step`（供 litigation_timeline_render）、`pptx_generate_outline` / `pptx_refine_outline` /
     `pptx_check_service` / `pptx_get_project_pages` / `pptx_export_editable`（后两个要的 serviceProjectId
     只能来自 pptx_generate）。不这样的话模型在任务窗格里陪用户走完三轮确认，走到出图那一步工具消失。
     这一组不发那四个 send，所以不在绊线里，只靠 `ToolDeclarationContractTest` 的逐名清单钉住。
     **代价是真的**：后两族（pdf_* 与 text_*）的写入本身是纯服务端的，声明 LOWA 等于在
     Office/none 会话里一并收走那份能力——这是按审计口径做的取舍（那些会话里用户既没有文件树
     也没有预览，拿不到结果，而工具还在承诺「编辑器会重载」），不是顺手扩大的。
     **只读面没动**：`pdf_inspect` / `pptx_inspect_format` 在任务窗格会话里照常可见——收窄的是「改」不是「读」；
     fileId 从三档都可见的 `doc_list_project_files` 拿（按类型的 `pdf_list_files` / `pptx_list_files` 自 dev-board#1065 起只登记不下发）。
     声明清单与「谁在发那四个 send」的绊线都在 `ToolDeclarationContractTest`（逐名钉住 + 扫源码对拍）。
  ② **活跃文档类型**（dev-board#729 ①，同一个方法的三参重载 + `visibleForDocKind`）：
     docx 隐藏全部 slide_* 与除 `sheet_create_file` 外的 sheet_*；xlsx/pptx 反过来隐藏 doc_*，
     但 `KIND_AGNOSTIC_LOWA_TOOLS` 里的**六个工具永远保留**——判据是
     「这个工具的效果不依赖活跃文档的类型」，两类：
     **纯后端**（不经 `executeEditorCommand`）的 doc_list_project_files / doc_open_file /
     doc_search_related_docs / doc_restore_checkpoint（裁掉它们 xlsx 会话就再也打不开 Word 文档、
     Calc/Impress 也没有后悔药了）；**「新建并打开一份新文档」**的 sheet_create_file 与
     doc_start_stream（作用在新建出来的那份文件上，不是活跃文档）。
     **判不准一律倒向全集**：kind 为 null / 空 / "text" / 未知值都不裁。
     另有一张**按类型逐个放行**的小表 `EXTRA_DOC_KINDS_BY_TOOL`（dev-board#799）：
     `doc_undo` / `doc_redo` **只放给 xlsx，不放给 pptx**。审计（A3/B-03）主张两类都放，
     理由是「Calc 与 Impress 都没有修订痕迹、撤销是仅剩的细粒度安全网，而这两个工具只是
     `executeEditorCommand("undo")`、与文档类型无关」——前半句对，后半句只对一半。
     lowa-e2e 真引擎逐条验过（`frontend/tests/lowa-e2e/undo-redo-kinds.mjs`，**判据是回读
     文档内容而不是返回值**）：Calc 上 `sheet_write_cells` 之后 undo 真的把 A1 改回原值、
     redo 再回到新值；**Impress 上 undo 返回 `{"success":false,"undone":0,"message":"nothing to undo"}`，
     内容一个字没变**——Impress 的写入原语全是 UNO API 直写（`shape.getText().setString()` /
     `XDrawPages.insertNewByIndex()`），这条路在本引擎上一条撤销条目都不记，直接调 `um.undo()`
     抛 `EmptyUndoStackException`。差别在引擎模块，不在 worker 的 `undoStep`。
     更糟的是 `slide_add_page` 内部「insertNewByIndex（不记）+ `.uno:MovePageUp/Down`（记）」
     只有后半段进撤销栈，撤一次可能把插页撤成「新页留在错位置」的半成品。
     引擎哪天记了撤销栈，那条 e2e 用例会先红——它锁的就是今天这个现状。
  ②b **活跃文档类目裁剪**（dev-board#1064，`ToolDisclosurePolicy.trimForDocKind`，**默认开**，
     `ai.tools.doc-session-category-trim.enabled` / env `AI_TOOLS_DOC_SESSION_CATEGORY_TRIM`）：
     开着一份文档时，与改文档 / 就文档答疑无关的**整类**默认不下发。病灶：docx 会话每轮 157~168 个规格、
     3.1~3.4 万 token（占 prompt 七成），问一句「这是什么文件？」也全付。隐藏表 `HIDDEN_CATEGORIES_BY_DOC_KIND`：

     | 活跃文档 | 默认不下发的类目 |
     |---|---|
     | doc / sheet | pdf、litigation、slides（为的是 `pptx_*`，它不带 slide_ 前缀、②裁不掉）、enterprise-data、plugin（含 capability_*）、meeting、python |
     | slide | pdf、litigation、spreadsheet、enterprise-data、plugin、meeting、python |
     | null / text / 未知 | 不裁（同②的「判不准倒向全集」） |

     **刻意留着**：legal / task / tag / memory / evidence / template / revision / edit / format / table / files /
     reference / plugin-tools / misc，以及核心集里的 `search_web` / `browse_url`（与法规检索并列律师改合同时最高频的外部查证，
     两个一千字符出头，藏了就是每次先查目录）。`update_project_info` 与 `web_verify_import` 原先挂在
     `enterprise-data` 里被一起藏，dev-board#1065 T-19 起分别归 memory 与 evidence，docx 会话里照常下发。
     **放回没有第二套机制**，一律写进渐进披露那份 `RunGuard.expandedToolCategories`（只增不减、下一轮生效）。
     四个触发点：① **关键词**（`categoriesHintedBy`，起跑时对本轮用户输入算一次，表 `CATEGORY_KEYWORDS`，
     匹配口径复用 `SkillRouter.containsTrigger`——中文子串、拉丁两端整词，为此它改成了 public）；
     ② **skill**（起跑时把本轮生效 skill 的 `allowed_tools` 所在类目放回，`categoriesCoveredBy`；
     restrict 的 skill 本来就不裁，这条对 passthrough 且列了工具的 skill 才有意义）；
     ③ **`list_tools(category)`**；④ **分发**：模型经 XML 兜底（或原生）点名调了本轮没下发的工具
     （判据 `RunGuard.roundOffered` 不含它且注册表 found），它所在的类目下一轮放回
     （`noteToolCategoryExpansion` 的第二支）。
     起跑判定在 `AgentOrchestrator.prepareToolCategoryPutBack`（原名 prepareDocCategoryTrim；
     `guard.docCategoryTrimActive`，一轮只算一次、中途换文档也不清——它还决定 `list_tools` 下不下发）。
     **关键词与 skill 两条预放回在「类目裁剪生效」或「渐进披露开着」时都做**（dev-board#1064 第二步泛化：
     披露默认开之后，没开文档的纯对话 / 任务窗格会话同样只下发核心集，「帮我建个事项」不预放回 task
     就要先花一轮 list_tools）。关键词表 `CATEGORY_KEYWORDS` 同批补了 table / revision / template / evidence /
     format / files / legal / memory 八类（`表格` 同时放回 table 与 spreadsheet；不收单独的「目录」——
     它在中文里也是文件夹；不收「整理」——「整理录音 / 要点」远比整理文件夹常见；edit 不收关键词——
     「改成 / 替换 / 删除」几乎每句都有，常用删改原语本来就在核心集；legal 收「法》」「条例》」，
     用户一写书名号引一部法就是在查法条）。裁剪本身在 `discloseProgressively` 里、
     **排在决策辅助（Jev）之后、核心集收窄之前**：Jev 看裁剪前的全集，它刚放回的类目本轮就生效。
     skill 已裁过的回合不裁；ASK 模式不裁；中途 `widen*` 把 `activeDocKind` 置 null 即整类回来。
     `ToolDiscoveryTools.isAvailable()` 在两个开关任一开着时为真，于是没开文档的会话里 `list_tools`
     也在候选集里——编排器 `dropIdleCatalog` 在「披露关、Jev 没接管、本轮没在裁、也没下发过」时把它摘掉，
     免得每轮白付一千字符打开来又是一句「没有可展开的」。`list_tools()` 的目录页列的是
     **候选集 − 本轮下发集**（`ToolContext.offeredTools`，新加的第 6 个 record 分量；旧入口为 null 时退回
     「非核心即未下发」）。prompt 侧：`ContextAssemblerService.toolDisclosureRule` 在类目裁剪生效的会话
     同样注入「## 工具目录」那段，**判据只看开关 + `AgentOrchestrator.initialDocKind(activeContext)`**，
     绝不看放回集（放回每轮会变，写进稳定段会让缓存永久失效且不报错）。真机日志：
     `[ToolVisibility] … 活跃文档 doc 按类目裁剪 […]，预先放回类目 […]` 每轮一次起跑行，
     `[Round] … tools=116 trimmed=41 expanded=[…]` 每轮一行。
     体量（`ToolSchemaBudgetTest.docSessionCategoryTrimShrinksTheWriterSchemaFurther`，2026-09-29，本机无
     Docker）：docx 156 个 / 80993 上线路字节 → 116 个 / 58353（**-28.0%**，weight -29.2%）；摘掉 pdf 13、
     slides 9、litigation 6、plugin 6、enterprise-data 5、meeting 2，多出 list_tools 1。
     **docx 转 PDF 没有 AI 工具**（只有界面菜单 `file.exportPdf`），所以「把这份文件转成 PDF」即使放回
     pdf 类目也做不了，是既有缺口不是本闸造成的。
     护栏：`ToolDisclosurePolicyTest` 的四条类目裁剪用例、`ContextAssemblerServiceTest` 的两条
     （`toolCatalogRuleAppearsForDocSessionTrimAndStaysCacheable` /
     `docSessionTrimWithoutActiveDocumentLeavesThePromptUntouched`）、`ToolSchemaBudgetTest` 上面那条、
     回放 `cases-doc-session-trim.json`（10 例：中性问句、改措辞、三条关键词放回、目录放回、XML 点名放回、
     restrict skill 不重复裁、xlsx、没开文档不下发 list_tools）、`ToolDiscoveryToolsIndexTest`（目录页口径）。用例字段 `docSessionCategoryTrim`（null = 跟生产默认开）**显式写了就钉死
     本用例的模式**，全局 `-Dai.tools.*` 两个开关都不再影响它。整套回放关掉类目裁剪重跑：
     `mvn test -Dtest=OrchestratorReplayEvalTest -Dai.tools.doc-session-category-trim.enabled=false`。
  ②c **`list_tools` 的三种查法与 `use_skill`**（dev-board#1065，对标 Claude Code 的 ToolSearch 与 Skill 两个工具）：
     - `list_tools(category?, query?, names?)`，**同时给了几个时 names > query > category**。
       `query` 在本会话**候选集**（`ctx.sessionTools()`，含已下发的）的「工具名 + 描述」里搜，空白分隔的每个词都要出现（AND，
       大小写不敏感），最多 15 条全签名（`ToolDiscoveryTools.MAX_QUERY_HITS`），多出来的只报个数，并顺带列至多 5 个命中的 skill；
       `names` 是逗号分隔的确切工具名，查不到的单列一行「not found in this session: …」——**不以 Error 开头**
       （部分命中不能让整次调用判成失败，否则编排器不记展开）。两种都保留「NEXT turn / `<tool_code>`」尾句。
     - **放回靠结构化回写，不解析输出文字**：`ToolContext` 新加两个分量 `runId` 与 `disclosedCategories`（可写集合，
       编排器在 `dispatchTool` 里现造一个传进去），`list_tools` 把**真正展示了全签名**的工具所在类目（不含 core）写进去，
       `noteToolCategoryExpansion` 分发后读它并进 `RunGuard.expandedToolCategories`（仍是唯一的放回机制，只增不减、下一轮生效）。
       category 模式按参数解析与回写取并集——回放里 list_tools 走桩时只有参数那条路。给了 names/query 时不再按 category 参数放回。
     - 无参目录页末尾附「skills (specialised workflows; switch with use_skill…)」一段：`SkillRouter.invocableSkills()`
       里**本轮还没生效**的（`isActiveInRun(runId, id)` 为假），每条 `- id — 展示名: 描述第一行（≤120 字）`。
       `ToolDiscoveryTools` 拿 SkillRouter 走 `@Autowired(required=false)` setter，构造器不变（评测与单测直接 new 它）。
     - `use_skill(skillId)`（`tools/SkillTools`，`@ToolMeta(displayName="调用技能", category="agent")`，Host NONE，三档客户端都可见，
       进 `ToolDisclosurePolicy.CORE` 与 `SkillRouter.ORCHESTRATION_TOOLS`）= **skill 生效的第三条路**（前两条是起跑时的手动选择与触发词）。
       结果就是 skill 的指引正文（`SkillRouter.skillInstructionsFor`：模板 + 输出约定，按应用语言取 *_en；与 `promptInjectionFor` 同一份正文、
       只是不带「本轮命中了技能」前缀），于是指引**当轮**进上下文；末尾列出它的 allowed_tools 并说「下一轮起可见 / 当轮用 `<tool_code>`」。
       未知 / 停用 / 当前语言不可用 / **仅手动**的回 `Error:` 并列可用 id（仅手动 = 用户不想让它被自动带上，模型调用也算自动）；
       本轮已生效的只回一句「already active」，不再灌一遍正文。
     - **生效登记在编排器**（`noteToolCategoryExpansion` → `noteSkillActivation`，与披露开关无关、判据是工具结果 success）：
       ① `policy.categoriesCoveredBy(allowed_tools)` 并进展开集——被渐进披露 / 活跃文档类目裁剪藏着的那几类下一轮回来；
       ② `restrict` 且白名单非空的登记进 `SkillRouter.activateMidRun`（存在单独的 `midRunByRun`，**不进 `activeSkills`**——
       那是起跑时读一次的 prompt 注入 / `skill_update` / 事项分类口径；`clearRun` 与 24h 过期一并清）。
       passthrough 的不登记（没有白名单可并），只靠①。
     - **中途生效只许加、不许减（并集规则）**：`SkillRouter.visibleTools` = 起跑时 skill 的裁剪结果 `base`，
       若 `base` 就是全集（起跑时没裁）则原样返回，由编排器的披露路径按①放回；若起跑时裁过，则 `base ∪ 中途 restrict skill 的白名单`
       （按 `all` 的顺序）。**绝不走「裁到白名单」那条路**：模型前几轮看过、可能已在 messages 里宣布要调的工具下一轮不能消失（通道 400）。
     - 埋点 `skill.activated` 的 `how` 多一个取值 `model`（`SkillRouter.SOURCE_MODEL`；白名单只按键过滤，官网账本不需同步）。
       中途生效**不补发** `skill_update`（前端技能 chip 不会亮），过程卡上那条「调用技能」就是可见痕迹。
     - **prompt 侧只在 `toolDisclosureRule`（「## 工具目录」段）加了一句**「不确定就 `list_tools(query=…)`，属于专门流程就 `use_skill`」，
       **不进基底 prompt**：没藏东西的会话里 list_tools 不下发（`dropIdleCatalog`），基底提它等于教一个用不了的工具，
       `ContextAssemblerServiceTest.toolCatalogRuleIsAbsentWhileDisclosureIsOff` 守着。**已知缺口**：没开文档、披露关着的会话里
       `list_tools` 不下发，模型看得见 `use_skill` 却没有原生途径列出 skill id（只能经 XML 调 list_tools，或靠 use_skill 报错时列出的可用 id）。
     - 回放：`RecordingToolRegistry.setLiveTools`——用例没给桩时，`use_skill` 与 `list_tools` **真执行**（EvalHarness 把 RealToolBeans 里
       null 依赖的 SkillTools 换成接真 SkillRouter 的实例，并给 ToolDiscoveryTools 接上 SkillRouter），于是 `promptContains`
       能断言 skill 指引正文 / 目录页真的回喂进了下一轮上下文，逐轮可见性断言验得到回写通道。`cases-use-skill.json`（7 例：
       无触发词调 use_skill 指引进上下文且原工具一个不少、错 id 回 Error 列可用 id、docx 类目裁剪下 use_skill 放回 litigation_*、
       起跑已被 restrict skill 裁过时中途 restrict skill 只并不减、list_tools query 放回 pdf、names 只放回点名类目、目录页列 skills）。
       单测 `ToolDiscoveryToolsSearchTest`（9 条）、`SkillToolsTest`（5 条）、`SkillRouterTest` 的「use_skill」组（5 条）。
  ③ **skill 白名单**（`SkillRouter.visibleTools(runId, …)`）+ 记忆工具兜底，见上文 skill 一节。
     **裁不裁是 skill 自愿声明的**（dev-board#799，审计 A2）：skill.yml 的
     `tool_policy: passthrough | restrict`，**缺省 passthrough = 不裁**。改之前裁剪与否只看
     `allowed_tools` 有没有内容，而它的缺省是空 ArrayList——于是「本身不带工具」的 skill
     （`desensitize` / `text-to-speech`，作用是把用户引导去左栏面板）一旦被触发词命中，
     整轮工具从一百多个塌缩成 base-tools ∪ 编排类工具十来个、`doc_*` 全部消失，模型只能回
     「我无法修改文档」；`text-to-speech` 还是 `enabled_by_default: true`。误配置回退救不了它：
     那条判据是「filtered 里是不是只剩编排类工具」，而 base-tools 的三个恰好让它为假。
     **多个 skill 同时生效时，任一 passthrough 就整轮不裁**——收窄必须全体同意，否则裁掉的
     正是那个 skill 没机会用白名单申报的能力。`restrict` 却没写 `allowed_tools` 同样按
     passthrough 兜（加载期 warn）。八个自带 skill 里六个显式写了 `restrict`（= 保持现状），
     `desensitize` / `text-to-speech` 不写（= 本次要修的那两个）。
     **`restrict` 的 skill 白名单必须含编辑面**（dev-board#818，2026-09-22 已修）：
     `meeting-recorder`（默认开、触发词「会议纪要」很宽）与 `listing-pathway`（触发词含
     IPO/VIE/SPAC）的白名单里一个 `doc_*` / `office_*` 都没有，命中即失去全部编辑能力——
     与 A2 同一形态，只是清单非空所以更隐蔽。两件事一起做的：白名单补读写基本面（两族都列，
     `ClientCapabilityService` 按会话只放行一族）+ 触发词收紧（短词换短语，且
     `SkillRouter.containsTrigger` 现在对拉丁串两端要求整词，「VIPO」「IPOS」不再命中 `IPO`）。
     `skill-listing-pathway-trigger-trim-xml` 仍断言裁剪发生，判据换成「`doc_open_file` /
     `doc_start_stream` / `doc_apply_standard_format` 仍在白名单外」；新增
     `skill-meeting-recorder-doc-editing-surface-visible` 与
     `skill-listing-pathway-office-editing-surface-visible` 各守一族（后者靠用例新字段
     `clientCapability: office` 让 `EvalHarness` 登记 Word 任务窗格会话）。详见 plugin-system.md。
  ④ **运行期可用性**（dev-board#750）：账户没连时那些必然回「尚未连接 AI WorkDeck 账户」的工具不下发。
     判据链是 `AgentToolComponent.currentlyUnusableTools()` → `ToolRegistry.unusableToolNames()`
     → 起跑时存进 `RunGuard.unusableTools` → **在编排器里**做最后一道过滤（与 skill 白名单、
     ASK 只读记忆工具同一处；**刻意不放进 ToolRegistry**：那里多一个重载会让只 stub 了旧重载的
     Mockito 测试静默拿到空工具集，本次就踩了两个）。
     与 `isAvailable()` 的分工：那个是**组件级**的（新轮读取短缓存，如本机 Docker 是否可用），
     这个是**运行期**的（账户随时可连可断）；粒度也不同，这个按工具名——同一组件里常常一半要账户、
     一半是纯本地的（`WebTools` 的 search_web 要、browse_url 不要；`LegalTools` 的 law_* 要、
     read_document 不要），**连坐的表现是「模型以为它连文件都读不了」**。
     受影响的只有三个组件共 8 个工具（真机实测：200 → 192）：`search_web`（SEARCH）、`law_search` / `law_search_keyword` /
     `law_recognition` / `get_law_article`（PKULAW）、`qichacha_query` / `qichacha_ipr`（QICHACHA）、
     `tushare_query`（TUSHARE）。判据 `ExternalServiceAvailability.usable(service)`
     **只判「平台档 + 没连账户」这一种**，BYOK/LOCAL 档与判不出来的一律当可用——
     藏掉一个能用的工具比失败一次严重得多。云后端 `resolve()` 恒不返回 PLATFORM，这道闸天然空转。
     **一轮内不变**：与 activeDocKind 同一条契约，而且这一个连中途放宽的口子都没有。
  ⑤ **渐进披露**（dev-board#810，`ToolDisclosurePolicy`，**2026-09-29 起默认开**，dev-board#1064 第二步）：只下发核心集 + 本轮已展开的类目。
     与 ②b 叠用时先按类目裁、再按核心集收窄，两者都是「核心集 ∪ 已展开类目」的形状，叠起来仍是那个形状。
     见下文「工具规格瘦身与渐进披露」一节。
     **没开文件态（tool-surface-audit S1）**：LOWA 会话且起跑时无活跃文档（`RunGuard.noFileEntrySet`，主前端默认落点）只下发入口核心集——
     找 / 开 / 建文件（`doc_open_file / doc_start_stream / sheet_create_file / slide_create_file / write_docx`）、搜索、事项、记忆、法源、`ask_user / list_tools / use_skill`；
     doc_/sheet_/slide_ 编辑原语（核心集与关键词放回类目里的）暂不下发，`doc_open_file` / 新建成功 / skill 白名单点名编辑原语后清零（只放宽）；
     之后 `list_tools` / 点名 / 决策辅助明确要的类目不再过滤。`sheet_create_file / slide_create_file` 不再常驻核心集（已拍板 #1），有文档开着时靠「表格 / excel / ppt / 幻灯片」关键词预放回，建成后其类目随展开集放回。
     关键词预放回每轮最多 3 类（`categoriesPutBackFor`：命中词总长度降序，同分按 `PUTBACK_PRIORITY`），skill 白名单类目不受限。
     **上一条回复用过的类目也预放回**（`categoriesUsedInLastReply`，读 `HistoryReplayShape.toolNamesIn` 从回放注记/原始标记取工具名；核心集与 misc 不算，只看最近一条 AI 回复）。地雷（dev-board#1981，honesty-mt-3 mt1）：「「提交证据目录」那个已经交了，标记为完成」只命中 evidence，task_update 不下发；#1995 去掉回放里的调用原文后 Haiku 不再点名调未下发的 task_update，改用 todo_write 把项目事项「完成」在自己的进度清单里（master 3/3），日程没变。回归 `ToolDisclosurePolicyTest.followUpTurnGetsBackLastReplysCategories`。
     首轮体量由 `ToolSurfaceBudgetTest` + `cases-tool-surface.json` 钉住（没开文件中性 25 个 / 6.5k token）。
     **核心集重切（tool-system-v2 V2）**：`create_folder / move_files_batch / move_to_trash` 退到 `files`、`doc_apply_standard_format` 留 `format`、`doc_export_pdf` 归 `pdf`（`pdf` 规则排在 `format` 的 `doc_` 通配之前）、`memory_search` 退出编排器固定追加（只剩 `memory_list / memory_read`，归 `memory` 类目），都靠关键词首轮放回（files 补「删除文件 / 文件删了」等，memory 补「记得 / 之前说过」；「标准格式」「导出PDF」已被「格式」「pdf」覆盖）。
     **精确放回（真实模型矩阵后修正）**：8 个退出核心集的工具里说法明确的 6 个走 `ToolDisclosurePolicy.TOOL_KEYWORDS`（文件夹→`create_folder`、移动/移到/归档→`move_files_batch`、删除/删掉/删了/回收站→`move_to_trash`、标准格式/统一格式/律所格式/排版→`doc_apply_standard_format`、导出/转PDF→`doc_export_pdf`、记得/之前说过→`memory_search`），首轮只放该工具（`RunGuard.requestedToolNames`），命中短语先从文本抠掉再匹配类目关键词（「标准格式」不再拉 format 全类）；类目关键词只留更宽的说法。`list_tools(names|query)` 同样只按名放回（`disclosedCategories` 里带 `tool:` 前缀），不连带类目；`list_tools(category)` 放回整类但受封顶。封顶的 LRU 池里类目与按名放回同池。
     **英文关键词（intl 站，fix/agent-english-keywords）**：`CATEGORY_KEYWORDS` / `TOOL_KEYWORDS` 原先几乎只有中文，英文句首轮看不到 `task_create` / 修订工具、先 `list_tools`（gate-35-en 的 s06/s10/g06/g07/g12，DeepSeek 22/35 vs 中文 33/35）。现已为每个类目和每个精确放回补了自然英文说法。匹配仍是 `SkillRouter.containsTrigger` 的「拉丁串两端整词」，所以 **row 不会中 tomorrow、cell 不会中 cancel，但复数/屈折要明列**（rows、cells、deleted…）；表格插/删行列由 `tableEditPhrases` 展开「动词+限定词+row/column」；弯撇号先归一（firm’s = firm's）；抠短语 `stripKeyword` 对拉丁串同样按整词抠。刻意不收：裸 `due`（due diligence）、裸 `schedule`（合同里的 Schedule A，只收 schedule a hearing 等短语）、裸 `minutes`（30 minutes）、裸 `limitation`（limitation of liability）、裸 `deck`。`move_to_trash` / `move_files` 的文件提及闸改为整词（profile 里的 file 不算），并补了 files/documents/draft 等英文词；上限仍是每轮 ≤3 类。官方插件 manifest 的工具 `keywords` 本就是中英混合列表（不走 l10n 令牌），已补 lawfirm-management / project-im / desensitize / tencent-meeting 的英文说法。回归：`ToolDisclosurePolicyTest.englishPhrasesHintTheRightCategoriesAndTools` / `englishKeywordsDoNotMatchInsideOtherWords` / `englishPutBackIsCappedAtThreeCategories`、`cases-tool-disclosure-en.json`。
     **状态条件核心**（编排器每轮在收窄之后补，轮内只增不减）：`list_attached_files` 仅本轮带附件（`RunGuard.hasAttachments`，起跑时算定）；`doc_restore_checkpoint` 仅 pptx 会话常驻、其余需 `DocumentCheckpointService.hasCheckpoint`（第一个修改类工具执行前建检查点，之后的轮次才下发）。ASK 模式不变。
     **中途增长封顶**：展开集只增不减，长任务会涨到 80+ 个工具。第 2 个往返起 `evictOverBudget` 在下发总数（含另补）> `ToolDisclosurePolicy.MAX_OFFERED_PER_ROUND`（45）时按 LRU 逐个从展开集收回类目（`evictToBudget`，纯函数；依据 `RunGuard.categoryLastUsed`：放回或被调用时的往返序号，同分按类目名）。不收：核心集、skill 点名的工具（按名放行）、本轮刚放回/刚用过的类目、模型最近 2 轮用 `list_tools` 明确要的类目（`categoryAskedAt`）；首轮不封顶（关键词/skill 预放回原样）。回归：`ToolDisclosurePolicyTest.evictToBudgetIsLruAndRespectsProtection`、`cases-tool-surface.json` 的 `surface-v2-*`。
  - **为什么值得做②**：工具规格**每一轮都要重发**，一条消息跑三五个往返就付三五遍。
    本机实测 202 个工具 59045 prompt token / 首轮 26.4s，裁到 16 个 18854 token / 6.1s；
    本仓离线实测（`ToolSchemaBudgetTest`）docx 省 27.6%、xlsx 省 38.8%、pptx 省 39.7% 的 schema 体量
    （dev-board#810 摘掉服务端注入与弃用参数后重测；改动前分别是 26.7% / 37.8% / 38.8%）。
    ①b 的收益全在**换一类客户端**那一档（同测试的第三个用例，dev-board#799 实测）：
    Word 任务窗格 127 个 / 56435 字符 → 114 个 / 48880 字符；Excel 117 → 104；
    PowerPoint 105 → 92；纯对话（none）87 → 74。LOWA 全集 200 → 198（少的两个是 offerToModel=false）。
  - **一轮内工具集必须不变**：kind 在 `beginRun` 时算一次存进 `RunGuard.activeDocKind`，
    runLoop 每次递归都读同一个值。每轮重算的话，模型上一轮已经宣布要调的工具这一轮可能就没了，
    通道直接 400。**改写点只有 `dispatchTool` 里的两处，且都只放宽不收窄**：
    `doc_open_file` 切到不同类型（`widenDocKindIfTypeChanged`，类型读不出来也算变了）；
    `sheet_create_file` / `doc_start_stream` 成功建了别类型的文档
    （`widenDocKindAfterDocumentSwitch`，表在 `NEW_DOCUMENT_TOOL_KINDS`）。
    第二处是**必须的**：Word 会话里 `sheet_create_file` 建了张表，接下来填内容的
    `sheet_write_cells` 还被裁着——第一步做成了、第二步没有工具可用，是最坏的一种半途而废。
    新增任何「会换掉活跃文档」的工具都要进这两处之一。
  - **只裁 spec，不裁 resolve/execute**（与 `AgentToolComponent.isAvailable()` 同口径）：
    模型看不见即不会试，万一经 XML 兜底路径调到了被裁的工具，拿到的是工具自己那句可行动的
    错误（"当前打开的不是电子表格…"），远好过 "Tool not found"。
  - 判文档类型的**单一判据**是 `ContextAssemblerService.lowaDocKind(ContextItem)` /
    `lowaDocKindOf(fileType, fileName)`（prompt 文案与工具白名单必须同源，各写一份的表现是
    「提醒说这是表格、下发的却是 Writer 工具集」，两边都不报错）。
  - **工具规格瘦身与渐进披露（dev-board#810）**——先记住两件事：schema 体量有**两个**口径，
    而瘦身有**两档**，能省的量差一个数量级。
    - **两个口径别混用**。`ToolSchemaBudgetTest.weight()` 量的是 `properties()` 的 Java toString，
      里头将近一半是 `JsonStringSchema {description = …}` 这种**不会上线**的样板；历史断言都挂在它上面，
      所以它留着只做同口径前后对比。真要估 token 与钱，用同一个类里的 `wireBytes()`——
      它走 `InternalOpenAiHelper.toTools` + openai4j `Json`，与 `OpenRouterStreamingChatModel`
      发出去的那份逐字节一致。两个数字在本仓恰好给出接近的百分比，但**绝对值差三成**（docx：55716 vs 72501）。
    - **A 档：不改模型行为的瘦身**（已合入，默认生效）。`ToolRegistry.offerable(spec)` 在注册时
      从规格里摘掉两类参数，**只摘规格、不摘方法签名**，所以模型真传了照样绑得上：
      ① **服务端强注入参数**（projectId / conversationId / userId）——`bindArguments` 一律
      `fromContext(...)`，模型传什么都被覆盖，下发它们纯属白花钱，而且是个诱饵（模型会去猜一个
      projectId，猜错没有任何返回值会戳穿）。XML 兜底的位置映射**早就**按 `isServerContextParam`
      跳过它们，所以两条调用路径都一字未变。② **保位弃用的旧参数**（说明以 `【已弃用` 开头，K27/A12 的产物）。
      实测 docx 会话 147 个工具：58519 → 55716 字符（-4.8%）、75348 → 72501 上线路字节（-3.8%）。
    - **A 档到不了 -20%，这是量过的结论，不要再去砍描述**：docx 的 147 份描述共 29271 字符，
      其中**完全重复的句子只有 568 字符（1.9%）**，且那 568 里有 5 处是「修订颗粒度 / 未改动部分逐字照抄」
      这类**刻意按工具重复**的判据句（末位原则：per-tool 判据必须长在工具上）。描述 >400 字符的 16 个里，
      绝大多数是 K27（#807/#808）上周刚写进去、把工具选择正确率从 5/9 抬到 9/9 的判据句。
      再要 -20% 就只能砍判据，那是拿准确率换 token，方向反了。
    - **B 档：渐进披露**（`ToolDisclosurePolicy` + `ToolDiscoveryTools.list_tools`，
      开关 `ai.tools.progressive-disclosure.enabled` / env `AI_TOOLS_PROGRESSIVE_DISCLOSURE`，
      **2026-09-29 起默认 true**，理由见下文「为什么默认开」）。每轮只下发**核心集**
      （一份人工清单，按「把一条完整的活干完需要哪些工具」挑，不按调用次数），其余按**类目**收进目录；
      模型调 `list_tools()` 看类目、`list_tools(category="format,table")` 拿全签名。
      离线实测（`ToolDisclosurePolicyTest.corePerSessionIsSmallAndComplete`，2026-09-29 瘦身 #1073 并补 ref_list/ref_read 之后，本机无 Docker）：

      | 会话 | 全集 | 核心集 | 上线路字节（全集 → 核心集） |
      |---|---|---|---|
      | docx（LOWA 文字） | 146 | 35 | 85441 → 23970（-71.9%） |
      | xlsx（LOWA 表格） | 117 | 28 | 74575 → 22236（-70.2%） |
      | pptx（LOWA 演示） | 112 | 28 | 71435 → 21439（-70.0%） |
      | Word 任务窗格 | 110 | 28 | 67379 → 21484（-68.1%） |
      | Excel 任务窗格 | 98 | 26 | 62772 → 21108（-66.4%） |
      | PowerPoint 任务窗格 | 85 | 25 | 52822 → 19965（-62.2%） |
      | 纯对话（none） | 67 | 19 | 42664 → 16803（-60.6%） |

      （「全集」含 list_tools；编排器每轮另补只读的 memory_list/read/search 三个（约 1.2k 上线路字节），不在这张表里。写入的 memory_write/edit/delete（约 1.7k）自 dev-board#1073 起不再每轮兜底：只在 skill 收窄时补（`AgentOrchestrator.MEMORY_TOOLS` 的原始语义——skill 白名单不许藏掉记忆能力）、或本轮已下发过时照补（只增不减），平时归 memory 类目，由关键词「记住/记忆/偏好/记下/忘掉/remember/memory」、skill、`list_tools`、XML 点名四条路放回；回放 `cases-tool-disclosure.json` 的三条 `disclosure-memory-*` 守着。）
      - **展开只在下一轮生效**，这是它与「一轮内工具集不变」相容的全部理由：展开记在
        `RunGuard.expandedToolCategories`（`dispatchTool` 里 `noteToolCategoryExpansion` 写、
        下一次递归 runLoop 读），而且**只做加法**——模型已宣布要调的工具永远不会消失。
        与 `widenDocKindAfterDocumentSwitch` 是同一种「只放宽」的改写。
      - **当轮就能用 XML 调**：没下发规格的工具仍然登记着，`XmlToolCallParser` 按名字解析注册表。
        `list_tools` 的描述必须把这条说清楚，否则模型查完目录直接原生调用 → "Tool not found"
        → 转头告诉用户这个功能不存在（dev-board#396 那次 OCR 事故的形状）。
      - **三条安全性质**，缺一条就会变成静默的能力丢失：`categoryOf` 是**全函数**（认不出落 `misc`，
        `list_tools()` 一定列得出来，新增工具不改策略类也在目录里）；`list_tools` 自己恒在核心集；
        **skill 已经裁过就不再裁**（判据在编排器：`skillRouter.visibleTools` 返回的集合比候选集小即视为已裁）。
      - **核心集按「通用段 + 各宿主段」写成一份扁平清单**（dev-board#1064 第二步 + 审计 T-18）。
        通用段清单 21 个（含仅 Office 可见的 ref_list / ref_read；其余宿主仍是 19 个）：list_tools / use_skill / todo_write / ask_user / dispatch_subtask / doc_list_project_files /
        search_project_files / search_project_content / extract_file_text / write_docx / create_folder /
        move_files_batch / move_to_trash / query_memory / save_memory / law_search / get_law_article /
        search_web / browse_url；docx 段 15 个（doc_open_file / doc_get_document_text / doc_find_text /
        doc_get_cursor_context / doc_get_clauses / doc_audit_structure / doc_find_replace / doc_replace_at_anchor /
        doc_insert_at_cursor / doc_start_stream / doc_insert_table / doc_apply_standard_format / doc_add_comment /
        doc_undo / doc_restore_checkpoint）；xlsx 段 5（sheet_create_file / get_overview / read_range /
        write_cells / find_replace）；pptx 段 5（slide_get_overview / get_page / set_shape_text / replace_text /
        add_page）；Word 窗格 7（office_get_text / search / insert_text / replace_text / replace_batch /
        add_comment / pass_step）；Excel 窗格 5（office_excel_get_overview / get_range / set_values / search /
        replace）；PowerPoint 窗格 4（office_ppt_get_slides / replace_text / format_text / add_slide）。
        别家宿主的段由上游能力闸与活跃文档闸整段裁掉，所以 docx 会话实际是 19 + 15 + kind 无关的 sheet_create_file = 35。
        **移出核心集**（照常可经类目下发）：`read_document`（已只登记不下发）、`law_search_keyword`（legal）、
        `doc_get_outline` / `doc_get_paragraph` / `doc_replace_selection` / `doc_select_anchor` / `doc_select_paragraph`（edit）、
        `doc_get_comments`（revision）。**回到核心集**：`doc_restore_checkpoint`——Impress 上 `doc_undo` 是空操作，
        pptx 会话里它是唯一的后悔药（约 300 字符）。`doc_insert_table` 进核心集是因为活跃文档末位提醒点名要它
        「整表一次提交」，被点名的工具藏在目录里，弱模型会改成逐行写表把步数耗光。
        护栏：`corePerSessionIsSmallAndComplete`（每类会话 ≤40 个且各有读 + 找 + 写，T-18）、
        `everyCoreNameIsActuallyOffered`（核心集不许是只登记不下发的名字）、`findAndReadIsCompleteOutsideTheDesktopEditorToo`。
      - **核心集是一份集中清单而不是 `@ToolMeta` 上的布尔**：「算不算高频」不是工具自身属性，
        是一次横切取舍——要判断它得把四十个候选放在一起看覆盖面，散在三十四个文件里没人看得出
        「读一份合同」这条链断没断。清单与覆盖面断言都在 `ToolDisclosurePolicy(Test)`。
        **dev-board#1065 从核心集摘掉四个**：`doc_delete_text` 与 `doc_get_selection`（不再下发，见下文
        「永久不下发的工具」）、`doc_insert_under_heading`（「在某句前后插入」由 `doc_insert_at_cursor` 的
        anchorId + position 一步完成，它退到 edit 类目照常下发）、`doc_restore_checkpoint`（最后手段，
        退到 revision；常规纠错的 `doc_undo` 留在核心集）。docx 核心集 43 → 39 个。
      - **类目表（dev-board#1065 T-19 / T-20）**，按声明顺序匹配、第一个命中即归属（`ToolDisclosurePolicy.CATEGORIES`）：

        | 类目 | 收什么 |
        |---|---|
        | table | `doc_table_*`、`doc_insert_table` |
        | revision | 修订接受/拒绝、看批注 `doc_get_comments`、批注回复/解决/删除（`doc_restore_checkpoint` 也列在这里，但 #1064 第二步起它在核心集） |
        | evidence | 底稿关联、`evidence_verify`、`retrieve_evidence`、`dd_export`、`web_verify_import` |
        | template | 模板画像与模板库 |
        | edit | 定位 / 删改 / 按段落取改：`doc_goto` / `doc_collapse_cursor` / `doc_delete_selection` / `doc_redo` / `doc_modify_paragraph` / `doc_insert_under_heading` / `doc_select_anchor` / `doc_select_paragraph` / `doc_get_paragraph` / `doc_get_outline` / `doc_replace_selection`（后五个 #1064 第二步退出核心集后归这里）与几个只登记不下发的旧原语 |
        | files | 路径类文件原语、`text_*`、`doc_export_pdf` |
        | format | `doc_*` 剩下的（字符/段落格式、页面、页眉页脚、目录、脚注、图片、超链接） |
        | spreadsheet / slides / office / pdf / litigation / reference | 各自前缀（slides 含 `pptx_*`） |
        | memory | `memory_*`、`update_project_info` |
        | enterprise-data | `qichacha_*`、`tushare_query` |
        | legal / meeting / task | `law_*` / `meeting_*` / `task_*` |
        | tag | `tag_*`（文件标签不是事项，原先挂在 task） |
        | plugin / python | `plugin_dev_*` + `capability_*` / `run_python` |
        | plugin-tools | 运行期由插件 JAR 注册的工具（判定先于一切前缀规则，见下条） |
        | misc | 认不出的兜底（今天 3 个：`get_user_profile` / `get_project_context` / `get_conversation_summary`） |

        **顺序是契约**：`edit` 与 `files` 都点名了 `doc_*`，必须排在 `format` 的 `doc_` 通配之前，否则被它吃掉
        （`files` 整块挪到了 `format` 前面，就是为了 `doc_export_pdf`）。`list_tools` 的描述里每个类目名都要念到
        （`theCatalogDescriptionNamesEveryCategory` 守着）。
      - **plugin-tools 有关键词预放回**（会议/纪要/腾讯会议/逐字稿/转写/meeting minutes/tencent meeting/transcript）：首轮即可见 `tencent_meeting_action`。**腾讯会议双轨（V5 后）**：模型只看到 `meeting_list(source=recording|tencent|all, from?, to?, keyword?)` 与 `meeting_get_transcript(meetingId, source)`，路由在 `MeetingTools` 内：`source=tencent` 且插件已安装并启用（`ToolRegistry.tencentMeetingPluginActive()`）→ 经 `ToolRegistry.execute("tencent_meeting_action", …)` 调插件 `list`/`detail`（`detail` 是异步任务，工具内最多轮询 30s，仍未完成就把 jobId 交回模型让它用插件工具续查）；否则读内置同步表（`TencentMeetingTools.listSynced/transcript`）。内置表的数字 id 即使插件启用也读内置表，UUID key 缺省 source 时按腾讯会议处理。登录/同步/导出/自动同步这些插件专有动作仍只走 `tencent_meeting_action`。旧名 `meeting_list_recordings`/`tmeet_list_meetings`/`tmeet_get_transcript` 的兼容壳已于 V9 删除（调到时返回 renamed 错误，`ToolShimContractTest.V5_REMOVED`），不再有「插件启用就不下发 tmeet_*」的特判。内置 skill `meeting-recorder`/`tencent-meeting` 白名单改 `meeting_list`/`meeting_get_transcript`（tencent-meeting 仍保留 `tencent_meeting_action` 给专有动作）。回放 `cases-meeting.json`；真实模型矩阵 `scripts/eval/sentences/v5-meetings.json`（种子写内置表，不碰真实 tmeet 账号）`BuiltinSkillsTest.allowedToolsAreRealToolNames` 对 `tencent_meeting_action` 豁免（插件工具不在内置扫描内）。
      - **插件工具单独成类 `plugin-tools`（T-20）**：`ToolRegistry.pluginToolNames()` 是
        `PluginService.getPluginTools().keySet()` 的活视图（热加载后自动跟上），`ToolRegistry.init` 经
        `@Autowired(required = false)` 拿到 `ToolDisclosurePolicy` 后调 `setPluginToolNames(this::pluginToolNames)` 交进去。
        **方向不能反**：策略类不能注入 ToolRegistry（ToolRegistry → 工具组件 → ToolDiscoveryTools → 策略，成环）。
        手工 new 的 ToolRegistry（EvalHarness、各单测）没有这根线，视为没有插件工具，行为不变。来源抛异常一律按「不是插件工具」处理。
      - **声明式插件工具（manifest `tools[]` 带 `access`/`handler`…，规范 v2.13 §20，设计 `docs/plans/agent-app-control.md`）**：
        `ToolRegistry.declaredBindings()` 是第三种运行期来源（照抄 `PluginMcpService.bindings()`）：`PluginService.getDeclaredTools()` →
        `handler.type=service` 且插件启用/未撤销 → `ToolSpecification`（`inputSchema` 经 `PluginMcpSchema.object`，描述经 `PluginService.localize`，
        `userId/conversationId` 从 schema 摘掉）；`resolve` 返回 `RegisteredTool(bean=HostServiceRegistry, fromPlugin=true)`，
        `execute` 在 `executeDeclared` 里分发：**权限 = 工具 `permissions` ∪ 服务表要求的权限，必须都在 manifest.permissions 里，否则拒绝**；
        `userId` 恒取服务端 `ToolContext`，参数里的 `projectId` 只是目标项目，由 `HostServiceRegistry` 每次重核成员权限（读=成员，写=可写且非 CLIENT；
        update/delete 以任务所在项目为准）。`handler=jar` 仍走既有 JAR 路径；`connection`/`view` 校验放行但不注册（第 2/4 期）。
        披露与 ASK：`pluginToolNames()` 并入声明式工具名（落 `plugin-tools`）；声明的 `keywords`（含 `tencent_meeting_action` 这类 jar 条目）经
        `ToolDisclosurePolicy.setPluginToolKeywords(registry::declaredToolKeywords)` 动态命中 plugin-tools 预放回；ASK 模式放行
        `ASK_READ_TOOLS ∪ ToolRegistry.declaredReadToolNames()`（`AgentOrchestrator.askAllows`）；`CapabilityCatalog.accessOfDeclared` 以声明为准、不推断。
        回归 `PluginDeclaredToolsTest`、`HostServiceRegistryTest`。
        **发现（fix/plugin-tools-discovery）**：① `categoriesPutBackFor` 给 plugin-tools 计分时把 manifest keywords 算进去（原先只算静态表，恒 1 分，「插件」一词就能把它挤出前三）；② `ToolRegistry.declaredToolSearchTerms()`（工具名 → keywords + 插件名 + id，启用中）经 `ToolDisclosurePolicy.setPluginToolSearchTerms` 喂 `list_tools(query)`：haystack 并入这些词，且「查询词里含某个检索词（≥2 字）」也算命中（中文整句当一个词搜，如「应收账款」含「应收」）；skill 的 query 同理并入 triggers；③ `list_tools` 描述注明 `plugin（插件开发）`/`plugin-tools（已装插件的工具）`，展开 `plugin` 而没要 `plugin-tools` 时回执末尾点名已装插件的工具（tutorial 实测模型照「律所管理插件」字面展开 plugin、只见 capability_install 就劝用户去装）。回归 `OfficialPluginDeclaredToolsTest`（开发安装 .awd-dev / 广场安装两种落盘形态 × 律师问法）；真实模型句集 `scripts/eval/sentences/v8-plugin-tools.json`（`installPlugins` 让矩阵实例装上 lawfirm-management）。
      - **开关关着时连 `list_tools` 自己都不下发**（`ToolDiscoveryTools.isAvailable()`）：
        模型手上已是全集，再挂个目录只会每轮白付约一千字符。**例外是 ②b 活跃文档类目裁剪**（dev-board#1064，
        默认开）：它开着时目录工具进程级可用，由编排器按「本轮藏没藏东西」决定下不下发（`dropIdleCatalog`）。
      - **与 ②b 的关系**：两者共用 `expandedToolCategories` 这一份放回集与 `list_tools` 这一个入口，
        ②b 只是把「核心集」换成了「除隐藏类目外的全部」。在 `discloseProgressively` 里的顺序是
        Jev 预选 → ②b 类目裁剪 → 核心集收窄（开关开着时）。任一开关单独关掉，另一个照常工作。
      - **为什么默认开（2026-09-29，dev-board#1064 第二步）**。09-22 那组 A/B 里「读文件总结 3 次 1 次不收尾」
        是默认关的全部理由；09-29 复查查清了它：无头后端没有 LOWA 编辑器，`doc_get_document_text` 必然等满
        编辑器桥 122 秒超时，**关掉披露照样复现**（09-29 诊断：LOWA 会话「读文件总结」披露关 5 次里 1 次、
        披露开 10 次里 3 次走到 `doc_open_file → doc_get_document_text(FAIL)`，每次 135~162 秒，最终都改走
        extract_file_text 完成），是测试环境的假象，不是披露造成的。同日隔离后端的真实模型矩阵（纯对话会话、
        合成保密协议、三类任务 × DeepSeek V4 Flash / Kimi K3 × 10 次，语义判据：T-B 要 task_create 成功，
        T-A / T-C 要真读了正文且答出是保密协议）：披露开 + 旧核心集 58/60，补上列文件工具后 60/60；
        它同时查出两个真缺陷——纯对话 / 任务窗格会话的核心集里没有「列项目文件」的工具（#1065 T-01 让
        `doc_list_project_files` 三档可见后自然解决），以及片段里「清单里没有就执行不了、不要去试」与目录规则打架
        （`toolDisclosureRule` 末条改读，见下文「system prompt 侧」）。
      - **最终代码上的真实模型矩阵（2026-09-29，隔离后端 + BYOK + 未连账户，合成保密协议，每次新建项目）**：

        | 会话 / 任务 | DeepSeek V4 Flash | Kimi K3 |
        |---|---|---|
        | 纯对话 T-A「读一下项目里的这份文件，三句话总结」 | 9/10，3 轮，首轮 15.6k | 10/10，3 轮，首轮 14.6k |
        | 纯对话 T-B「帮我创建一个事项…高优先级」 | 10/10，**2 轮**，首轮 16.7k | 10/10，**2 轮**，首轮 15.5k |
        | 纯对话 T-C「这是什么文件？」 | 10/10 收尾（8/10 读过正文），3 轮 | 9/10，3 轮 |
        | docx 会话首轮「这是什么文件？」（×3） | 25138 promptTokens / 38 个工具 | 23466 / 38 |

        **60 次里 list_tools 一次都没调**：T-B 在诊断时 20/20 要先 `list_tools(category=task)`（3 轮），
        关键词预放回之后 20/20 第一轮直接 task_create。docx 首轮对比 PR#1035（只开类目裁剪）：
        DeepSeek 37498 / 111 个工具 → 25138 / 38（-33.0%），Kimi 34063 / 111 → 23466 / 38（-31.1%）。
        没达标的 4 次是两类模型行为：先调 ask_user 反问「读哪一份」（2 次）、只调 doc_list_project_files
        按文件名作答不读正文（2 次）。同一构建、披露关的对照组里它们同样出现、频率不更低
        （DeepSeek T-A 20 次里反问 3 次、T-C 10 次里只看文件名 3 次；另 1 次是并发建项目撞唯一索引的既有问题），
        所以与披露无关；涉及的工具两种模式下都在下发集里。同一对照组首轮 promptTokens：开 15.6k / 关 23.0k（-32%）。
        完整表格随 dev-board#1064 第二步的 PR 描述附上。**没测的**：真实桌面 LOWA 编辑器里需要非核心类目
        （改格式、插表之外的表格操作、修订接受）的写入任务；Office / WPS 任务窗格的真实模型行为；已连账户的平台通道。
        **结构性代价**：任务要用一个非核心类目、而关键词没猜到时，多一轮 `list_tools`（DeepSeek 常常先
        `list_tools()` 再 `list_tools(category)`，是两轮），且展开之后那一轮工具集变了、**提示缓存整段失效一次**。
        接受它，是因为每一轮都省下的那一大块规格（上表六到七成）远大于偶尔多付的这一两轮；起跑时的关键词 / skill
        预放回就是为了把这笔代价压到最少。
      - **system prompt 侧**：`ContextAssemblerService.toolDisclosureRule` 在披露开着（或类目裁剪生效）时注入
        「## 工具目录」段，末条把片段与基底 prompt 里「工具清单里没有的就是这台客户端 / 机器执行不了的」
        改读成「连 `list_tools()` 也列不出来的」——`tools-none.md` / `tools-office-*.md` 与 run_python 一节都有那句话，
        清单只是子集时它照字面读就是叫模型别去查目录。这一段排在片段之后（末位赢），中英两版同步，
        护栏 `toolCatalogRuleOverridesTheFragmentsNotInYourListSentence`。**ASK 模式不注入**（那个模式不下发
        list_tools；披露默认开之后不排除 ASK，每个 ASK 会话都会被教一个用不了的工具，护栏 `askModeNeverGetsTheCatalogRule`）。
      - **回放评测跟生产默认走**：`EvalCase.progressiveDisclosure` 改成 `Boolean`，缺省 null = 生产默认（开），
        `-Dai.tools.progressive-disclosure.enabled=false` 把缺省的用例整套切到「下发全集」重跑；**显式写了就钉死**
        （两个全局 -D 都不再影响它），写了 `docSessionCategoryTrim` 的用例缺省也按生产默认（开）。
        翻默认时钉成 `false` 的 8 条（title 里写明了为什么）：`cases-capability-prompt` 3 条（断言的是能力闸下的
        全集：pdf_inspect / pdf_highlight / ref_list / text_write_file 首轮可见）、`cases-skill` 的
        `skill-not-triggered-behavior-preserved`（断言「skill 不命中就不裁」时的全集，含 pptx_generate）、
        `cases-doc-session-trim` 3 条（`doc-trim-what-is-this-file` / `doc-trim-edit-paragraph-keeps-editing-surface`
        断言的是类目裁剪单独开着时留下哪些类目；`no-doc-session-does-not-offer-idle-catalog` 断言的「什么都没藏就不下发
        目录」只在披露关着时成立）。钉成 `true` 的是 `cases-tool-disclosure` 全部 6 条（新增 3 条：纯对话 / Word 窗格
        问「这是什么文件？」不查目录就列出并读全文、「帮我创建一个事项」起跑时关键词预放回 task 第一轮直接 task_create——
        这一条在还原「预放回只在类目裁剪时做」之后转红，已实测）。另有两条改了输入措辞而非断言：
        `disclosure-catalog-lookup-brings-the-category-back-next-round`（原句「表格…标准格式」会被新关键词预放回
        table / format，本用例验的是「查目录 → 下一轮回来」这条链，改成「那张表按律所标准重排」）与
        `disclosure-xml-fallback-can-call-an-undisclosed-tool-in-the-same-turn`（「表格」→「那张表」）。
        三种模式都要绿：默认（开）、`-Dai.tools.progressive-disclosure.enabled=false`、
        `-Dai.tools.doc-session-category-trim.enabled=false`。
      - 护栏：`ToolDisclosurePolicyTest`（21 条）+ `ToolSchemaBudgetTest.productionDefaultDocxShipsTheCoreSetOnly`
        + `cases-tool-disclosure.json`（6 例）+ `ContextAssemblerServiceTest` 的四条 prompt 段断言。
        验证命令：`mvn test -Dtest='ToolDisclosurePolicyTest,ToolSchemaBudgetTest,ContextAssemblerServiceTest,OrchestratorReplayEvalTest,*ToolDecision*'`，
        再各跑一次 `-Dtest=OrchestratorReplayEvalTest -Dai.tools.progressive-disclosure.enabled=false` 与
        `-Dtest=OrchestratorReplayEvalTest -Dai.tools.doc-session-category-trim.enabled=false`。
  - 回放护栏 `cases-tool-visibility.json`（5 例，起跑时的裁剪）+ `cases-tool-visibility-widening.json`
    （3 例，中途放回全集；用 `expect.offeredToolsExcludeFirstCall` / `offeredToolsIncludeLastCall`
    这对**逐轮**断言——全轮次的 `offeredToolsExclude` 在这种形态下必然自相矛盾）
    + `ClientCapabilityDocKindTest` + `ToolSchemaBudgetTest`。
    **`RealToolBeans` 的清单必须齐全**：CheckpointTools 与 SlideEditTools 长期漏列，
    于是针对它们的 `offeredToolsExclude` 全是空断言（工具名没注册，排除断言恒过）——
    已于 dev-board#729 补齐，`EvalToolBeanParityTest.KNOWN_MISSING` 现在是空集，别再往里加名字。
- **组件级可用性闸（dev-board#396/#1388）**：`AgentToolComponent.isAvailable()`（default true）。所有 eligible 规格保留登记，`ToolRegistry.getAllSpecifications()` 在每轮读取时按组件当前状态过滤，同一组件每轮只查一次；`offerToModel=false` 仍不下发，resolve/execute 仍可命中。`PythonTools` 检测 Docker CLI 与 daemon，探测最多 3 秒、输出 DISCARD、30 秒缓存；设置页 `refreshDockerStatus()` 强制重检。安装/启动 Docker 后无需重启后端即可恢复工具下发，真正执行使用探测同一可执行文件，不退回宿主 Python。护栏 `ToolRegistryAvailabilityTest` / `PythonToolsDockerGateTest` / `PythonToolsDockerProbeTest`。
- **永久不下发的工具（dev-board#799，审计 A15）**：`@ToolMeta(offerToModel = false)`。与
  `isAvailable()`（**组件级**，本机 Docker 当前是否可用）和 `currentlyUnusableTools()`（**运行期**，
  账户连没连）同一口径——**只裁 spec、不裁 resolve/execute**，但这一个是**永久的**：工具本身
  已经停用或者压根不该出现在律师面前，与环境无关，所以写成声明而不是每次现算。
  最早的两个使用者：`delete_file`（永久停用，实现就是一句拒绝；每轮白付一份 schema，而且用户说
  「把这个文件删掉」时模型会先调一次再转述拒绝，白烧一个往返）与 `doc_debug_revisions`
  （调试工具，与 `doc_list_revisions` 功能重合，不该进用户的过程卡）。
  dev-board#1065 又加了五个「同一件事的多余路径」：`doc_delete_text` / `doc_delete_match` /
  `doc_replace_nth_match`（T-14：删一句原先有八条路，这三条描述里没判据；删除一律走
  `doc_replace_at_anchor(anchorId, "")` 或 `doc_find_replace(…, "")`，两者描述里都写了「传空字符串即删除」，
  lowa-e2e `anchor-insert-export-pdf.mjs` 真引擎验过删得掉）、`doc_get_selection`（T-15：被
  `doc_get_cursor_context` 覆盖）、`doc_set_selection`（T-15：用的是本仓禁止的整数字符偏移）。
  它们的 worker action 仍在 `PluginHostImpl.DOC_ACTIONS` 里给插件用，登记也保留。完整清单见
  `ToolDeclarationContractTest.EXPECTED_NOT_OFFERED`（逐名钉住 + 断言登记仍在）。
  **tool-system-v2 V3 已把上述全部 22 个长期隐藏工具整个删除**（不再登记，XML 兜底调到会得到「Tool not found」）：
  `doc_get_selection` / `doc_set_selection` / `doc_replace_nth_match` / `doc_delete_match` / `doc_delete_text` /
  `doc_search_related_docs` / `doc_debug_revisions` / `scan_files` / `delete_file` / `move_file` / `read_document` /
  `get_user_profile` / `get_project_context` / `search_knowledge_base` / `deep_search` / `get_conversation_summary` /
  `pdf_list_files` / `pptx_list_files` / `pptx_search_files` / `pptx_open_file` / `pptx_apply_format` / `pptx_edit_page`。
  现在 `EXPECTED_NOT_OFFERED` 是空集，`ToolDeclarationContractTest.deletedHiddenToolsAreGone` 钉住「不再有 @Tool 方法」；
  回放用例里原来写在 `offeredToolsExclude` 的它们改写进 `expect.toolsNotRegistered`（断言真实工具 bean 里没有该 @Tool）。
  **例外：`LegalTools.read_document` 的 Java 方法保留**（只去掉 `@Tool`/`@ToolMeta`），上下文组装的附件与活跃文档注入、
  `run_python` 的 default_api 仍直接调它；评测里别再脚本化调这些名字。worker 的 set_selection / replace_nth_match /
  delete_match / delete_text action 仍在 `PluginHostImpl.DOC_ACTIONS` 给插件用。
  **skill 白名单放不回 `offerToModel = false` 的工具**（T-26 核实）：`SkillRouter.visibleTools` 只在
  `getAllSpecifications` 给出的候选集里挑，而候选集来自 `builtinSpecifications`，这类工具在注册时就没进去。
  所以「先藏起来、命中某个 skill 再放出来」这条路走不通——要做只能另开机制。开发者向的
  `capability_*` / `plugin_dev_*` 因此仍然下发（开着文档的会话里靠 ②b 的 plugin 类目裁剪藏掉），
  `plugin-dev`（restrict）的白名单把六个都列上，命中时一个不少；`contract-review` 白名单里的
  `doc_replace_nth_match` / `doc_delete_match` 已摘掉（列着也放不回来）。
- `service/ai/XmlToolCallParser.java` — XML <tool_code> 协议兜底（位置参数按签名映射为命名参数，PR#193）。
- `service/ai/QwenToolCalls.java` — Qwen 工具模板写进正文（`<function=名>` / `<名><parameter=键>值</parameter></function>`）的统一处置（dev-board#2867）。解析器一直认得并照常执行，但原文会显示并落库；现在 `OpenRouterStreamingChatModel` 在流式出口先过 DSML 再过它，改写成 `<tool_code>名({json})</tool_code>`。整段与流式共用一个扫描器，跨分片记住「在代码里」「在 `<tool_code>` 里」，那里面的一字不改，结果与切分无关；代码边界必须与解析器的 `CODE_SPAN` 一致。同一条消息已有原生调用时，正文里的调用**一律不执行**：工具名和参数都相同的才当回声拿掉（两边都是字符串就逐字相等；只有一边是字符串时才解析后比较；读不懂就当不是同一步），其余由编排器原生分支 `textCallsBesideNative` 逐条告诉模型没做、请重发。DSML 走同一规则（`DsmlToolCalls.besideNative`），工具不存在（`unknownToolMessage`）和写到一半（`TEXT_CALL_CUT_OFF`，不从半截参数猜）各有说明；代码示例里的不算。没写完的块：全文保留给「没执行」守卫，流式不显示；报告时先补一张过程卡。`<tool_output status="CANCELLED">` 在前端按 `error` 收尾，不能留在 `loading`：结果按先进先出归属，会落到这张卡上。回归：`QwenToolCallsTest`、`DsmlToolCallsTest`、`OpenRouterStreamingChatModelTest`、`AgentOrchestratorNativeBatchWriteAfterReadTest`、`frontend/tests/chat/cancelled-tool-card.test.mjs`。
- tools/：FileTools(14，含 create_folder/rename_project_file/move_project_file/move_file/**move_files_batch** 五个 DB 感知文件树原语 + **move_to_trash**（dev-board#1044：项目内路径或 fileId 的 JSON 数组、≤50 项，走 `ProjectFileService.delete` 软删进项目回收站，与资源管理器「删除」同一条路、不碰磁盘、可还原；核心集常驻；永久删除仍不给 AI，`delete_file` 的拒绝文案指路到它；护栏 `FileToolsMoveToTrashTest`）——直通 ProjectFileService，与前端右键菜单同路径；move_file 2026-08 由停用复活为路径版移动：按路径经 dbPathIndex 解析 project_file 记录、缺失目标文件夹自动补建，真机实证 txt 类文件拿不到 fileId 时模型会绕道 read_file+write_file 整篇重写；**move_files_batch(movesJson) 是它的批量形态**（≤50 条，dev-board#466，见下文「步数预算与批量原语」）；list_files/search_project_files 对 DB 已登记条目附带 fileId/folderId，未登记提示先 scan_files；含 extract_file_text——Tika/PDFBox 全文抽取，Word/Excel/PDF 均可读，**图片与无文字层的扫描件自动走云端 OCR**（见下文「读取类工具的 OCR 路由」）；write_docx 支持可选 parentFolderId 落指定文件夹)、LegalTools(5)、WebTools(2)、PythonTools(1)、TodoTools(1)、TaskTools(3，dev-board #53：task_create/task_list，#895 加 task_update 并给 task_create 扩 type/notes/priority/fileIds(逗号分隔)/assigneeId/remindBefore，task_list 行带 id/类型中文名/负责人/多文件名供 task_update 取 taskId，**默认**跨用户可访问的全部项目查询（可选 `project` 按用户原话称呼收窄；task_create 必填 `project`，二者都经 `ProjectTaskService.resolveProjects` 解析：全名唯一相等且无他项目包含才直用，否则歧义报错让模型 ask_user；SCRATCH 项目不参与；**服务端核对用户原话**：`ToolContext.userMessage`（编排器 `RunGuard.userMessage` → `dispatchTool` 注入，原生与 XML 路径共用，绝不进规格）+ `ProjectTaskService.mentionedProjects`（剔泛称后取最长公共子串，CJK≥2/拉丁≥4，取最大长度的项目为候选），候选>1 且消息里没有所选项目全名 → 拒绝并要求 ask_user，因为模型会把先前工具输出里的全名抄来替用户挑）（`ProjectTaskService.listForUser`，与 GET /api/calendar 共用，行带项目名）；task_update 归属校验=事项 projectId 必须等于注入的当前项目。项目级「任务/日程」的 AI 接线，落 `ProjectTaskService`。与 TodoTools 的边界是术语表那条——task_* 管跨对话持续存在、日历页可见的截止日/开庭日里程碑，todo_write 管 AI 本轮工作步骤条，本轮结束即失效，别混。task_create 走新增的 `ProjectTaskService.createAiTask`（source 恒 "ai"，与用户手建的 "user" 区分；内部委托同一份校验逻辑，未新增校验分支），projectId/userId 走 `SERVER_CONTEXT_PARAMS` 强制注入，fileId 越权校验复用 `validateFileInProject`。task_list 空结果返回明确中文文案而非空串——空白工具输出会炸 `ToolExecutionResultMessage.ensureNotBlank`，掀翻整轮对话，见下文「已知地雷」)、SubAgentTools(1，**@Lazy 防启动死环** PR#98)、EvidenceTools(2：retrieve_evidence 检索 + evidence_verify 勾稽核查，后者委托 `service/evidence/EvidenceVerifyService`，见 ai-doc-bridge「勾稽核查」)、MemoryTools(14 个登记，**下发 9 个**（dev-board#1065 起）。**一个心智模型写进两边描述**：`save_memory` / `query_memory` =「记一条 / 找一条」（默认入口），`memory_list/read/search/write/edit/delete` =「管理记忆文件本身」（整理、批量、按文件编辑，含团队/律所共享记忆），每个描述都点名另一组并说何时改用；`query_memory` 原先那句「这是检索项目记忆的唯一工具」是错的（memory_search 同时下发、检索的是同一份 Markdown 记忆）已删；`get_user_profile` / `get_project_context` / `get_conversation_summary` 标 `offerToModel = false`（与每轮注入重复，登记保留给老会话回放与 XML 兜底），`ToolChoiceSurfaceTest.memoryToolsShareOneMentalModel` 守着。以下是更早的合并：query_memory / search_knowledge_base / deep_search 三个签名雷同、描述不给判据的检索工具已合并成 `query_memory(query, type, scope, sourceFileId, depth, limit)`，depth = quick(关键词，默认，等于旧 query_memory) / hybrid(RRF 融合，旧 search_knowledge_base) / deep(Agentic 多轮召回，旧 deep_search，**会额外起一次辅助模型做查询扩展**)；旧两名保留为 `@ToolMeta(offerToModel = false)` 的兼容入口，只裁 spec 不裁 execute，返回末尾附一句指路。**depth 填错一律回落 quick，绝不让整次调用失败**。dev-board#807，审计 A13)、DocumentEditTools(32)、CheckpointTools(1)、PptxTools(13 个登记，**下发 10 个**——PPTX 的权威编辑面是 `slide_*`，pptx_open_file / pptx_apply_format / pptx_edit_page 三个已标 `offerToModel = false`（dev-board#808，审计 B-09）：它们改的是**磁盘字节**然后强制编辑器 reload，会把编辑器里尚未保存的修改静默丢掉，且索引 0 起而 slide_* 1 起，两套并存时模型混用必然错页、错页既不报错也不会被任何返回值戳穿。留下的是不可替代的那批：生成(pptx_generate/pptx_generate_outline/pptx_refine_outline)、导出(pptx_export_editable)、清单(pptx_list_files/pptx_search_files/list_project_folders)、只读检查(pptx_inspect_format，走 pptx-service 自有端点 /api/pptx/*，不必在编辑器里打开)、服务探活与页面清单)、PdfTools(7，PDFBox 层：pdf_list_files/pdf_inspect/pdf_highlight/pdf_annotate/pdf_redact/pdf_replace_text/pdf_to_word，实现在 PdfEditService；定位类限文本型未加密 PDF、靠引用原文，fileId 从 `doc_list_project_files`（现在一次列全类型，含 PDF）或 pdf_list_files 拿；**「doc_list_project_files 不列 PDF、search_project_files 不带 ID」是已经不成立的旧说法**（dev-board#807，审计 B-11 + 复核补漏）。pdf_to_word 三路由：文本型走 pptx-service /api/pdf/to-docx 版式级(pdf2docx)，**失败不再自动回退**结构级（dev-board#1016，见下文「等待组件、编辑器启动中与同轮幂等」）；扫描件走 /api/pdf/ocr-markdown 本地 MinerU OCR，不用第三方云 OCR)。PptxEditTools 已删（7 个工具全走编辑器桥 ppt_* 命令，前端明确拒绝，死路径；pptx_smart_modify/pptx_get_page_screenshot 同因服务端点不存在下线）。**PptxTools / PdfTools / TextFileEditTools / Litigation* 里共 12 个工具已用 `@ToolMeta(requiresHost = LOWA)` 声明桌面前端依赖**（dev-board#799，见上文①b）——「Office 会话看得到 pptx_generate 并被它的『等待用户操作…』卡住整轮」这条地雷**已修**。

**文件与读取工具面（dev-board#1065 批次一，审计 T-01~T-07 / T-25 / T-27）**

- **一句话**：同一件事只留一个下发的入口，缺的「按正文找」「复制」两样补上；被合并掉的旧名一律 `@ToolMeta(offerToModel = false)`——**只裁 spec、不裁 resolve/execute**，老会话回放、XML 兜底、上下文组装与 run_python 的 `default_api` 照常调得到。清单钉在 `ToolDeclarationContractTest.EXPECTED_NOT_OFFERED`。
- **本批新增的只登记不下发**：`read_document`（与 `extract_file_text` 同一个抽取器，T-05）、`move_file`（`move_files_batch` 的单条形态，两者共用 `moveOnePath`，T-06）、`scan_files`（只为 `write_file` 写不进子文件夹而存在，而它只扫项目根，那一步其实补不上，T-07）、`doc_search_related_docs`（自称搜内容、实现只比文件名，无命中还拿「前 10 个文档」冒充结果，T-03）、`pdf_list_files` / `pptx_list_files` / `pptx_search_files`（权威清单的按类型子集，T-27）。
- **`search_project_content(query, useRegex?, wholeWord?, fileTypes?)`**：新组件 `tools/ContentSearchTools`，包的是界面搜索面板早就在用的 `ContentSearchService.searchContent`（落库缓存 + 有界线程池，一行搜索逻辑不重写），核心集常驻。回执每行 `文件名 (fileId=N) [项目内路径] 第 L 行：片段`，最多 50 处、片段 ≤200 字，其余只报个数；没命中回 `No matches:` 开头的一句话。**坏正则在工具里先编译一次、直接回 `Error:`**——服务层遇到坏正则会静默退回字面匹配，对界面是体贴，对模型是误导。描述写清三个「找」的分工：按文件名 `search_project_files`（Glob），按正文本工具（Grep），在打开的那一份里 `doc_find_text` / `office_search`。扫描件与图片只有被读过一次（OCR 结果进了缓存）才搜得到。
- **`copy_files(fileIds, targetFolderId?)`**（T-25）：直通 `ProjectFileService.batchCopy`（资源管理器「复制 / 粘贴」同一条路：文件夹递归、同层加「【副本】」、目标同名加序号、绝不覆盖）。≤50 项，`[1,2]` 与 `1,2` 都认；**归属校验前置**（不存在 / 已删除 / 别的项目回同一句话，整批不动手）。`@ToolMeta(refreshFiles = true)`，**刻意不声明 fileEffect**（没有哪一份文件被改动；ADDED 在没有 fileArg 时会报成「当前文档」）。归 `files` 类目（`name:copy_files`）。
- **`write_file` 多一个可选 `parentFolderId`**（与 `write_docx` 同义）：根目录与子文件夹同走 `ProjectFileService.writeFileContent`（同名在用就地覆盖，否则带内容新建，名字只被旧内容占着时加编号；见下条）。**名字里带路径直接拒绝**并指向 parentFolderId——原来是写到磁盘、不登记、再请模型去调 scan_files，结果是一份文件树里看不见的孤儿文件。
- **纯文本解码并进抽取器**（T-05）：`FileContentExtractorService.decodeText(byte[])`（UTF-8 严格解码、失败回退 GBK、去 BOM）是全仓唯一一份，`ProjectFileTextExtractor` 对 `isTextFile` 且非 OCR 的扩展名**在查缓存之前**直接按字节解码（缓存里可能躺着一条早先 Tika 抽坏的结果）。实测病灶：一份 GBK 编码的中文 txt，改动前 `read_document` 读得出、`extract_file_text` 走 Tika **抽回空串**（回的是「no text extracted」）；`GbkPlainTextParityTest` 用真 Tika 钉住两个入口逐字相同。附件注入与文件夹上下文因此也换成了同一口径。
- **`ai.skills.base-tools` 改成 `[extract_file_text, list_files, query_memory]`**（`EvalHarness` 的字面量同步；六个 skill.yml 的注释同步）。回放用例里断言 `read_document` 被下发的，改成断言 `extract_file_text`；`cases-capability-prompt.json` 里「none 会话调 doc_list_project_files 白烧一轮」那例改用 `doc_open_file` 记录同一笔代价（前者现在三档都可见了）。
- **描述修正**：`search_project_files` 曾写着「Returns paths only, NO database fileId」，实现却逐条附 `(fileId=N)`——#807 在 `list_files` 上修过的同一个病，这次补上并进 `ToolChoiceSurfaceTest`；示例换成律师会搜的名字。`move_files_batch` 不再说「单个文件继续用 move_file」。`write_docx` / `doc_start_stream` 各加一句取舍判据（长篇、要让用户看着写 → stream；一次性落盘或非编辑器会话 → write_docx）。提示词：基底 prompt §4/§5、四个 Office 片段与 none 片段、LOWA 片段里点名这几个旧名的地方全部换掉（none 片段不许出现 `doc_`，所以那里只描述「工具清单里有一个一次列全的项目文件清单工具」、不点名）。
- **没动的**：`ToolDisclosurePolicy.CORE` 里的 `read_document` 还留着（本批只往里插了 `search_project_content` 一行；它已不下发，留在核心集里不产生任何规格，清理与核心集瘦身一起做）。`ContextAssemblerService` 的附件与活跃文档注入仍调 `LegalTools.read_document`（方法本身没删）。
- 验证：`mvn test -Dtest='ToolChoiceSurfaceTest,ToolDeclarationContractTest,SystemPromptToolVisibilityContractTest,ClientCapability*Test,OrchestratorReplayEvalTest,ToolDisclosurePolicyTest,*FileTools*,*ContentSearch*,GbkPlainTextParityTest,ExtractFileTextPagingTest,WriteFileRegistrationTest'`。
- tools/：FileTools(14，含 create_folder/rename_project_file/move_project_file/move_file/**move_files_batch** 五个 DB 感知文件树原语 + **move_to_trash**（dev-board#1044：项目内路径或 fileId 的 JSON 数组、≤50 项，走 `ProjectFileService.delete` 软删进项目回收站，与资源管理器「删除」同一条路、不碰磁盘、可还原；核心集常驻；永久删除仍不给 AI，`delete_file` 的拒绝文案指路到它；护栏 `FileToolsMoveToTrashTest`）——直通 ProjectFileService，与前端右键菜单同路径；move_file 2026-08 由停用复活为路径版移动：按路径经 dbPathIndex 解析 project_file 记录、缺失目标文件夹自动补建，真机实证 txt 类文件拿不到 fileId 时模型会绕道 read_file+write_file 整篇重写；**move_files_batch(movesJson) 是它的批量形态**（≤50 条，dev-board#466，见下文「步数预算与批量原语」）；list_files/search_project_files 对 DB 已登记条目附带 fileId/folderId，未登记提示先 scan_files；含 extract_file_text——Tika/PDFBox 全文抽取，Word/Excel/PDF 均可读，**图片与无文字层的扫描件自动走云端 OCR**（见下文「读取类工具的 OCR 路由」）；write_docx 支持可选 parentFolderId 落指定文件夹)、LegalTools(5)、WebTools(2)、PythonTools(1)、TodoTools(1)、TaskTools(3，dev-board #53：task_create/task_list，#895 加 task_update 并给 task_create 扩 type/notes/priority/fileIds(逗号分隔)/assigneeId/remindBefore，task_list 行带 id/类型中文名/负责人/多文件名供 task_update 取 taskId，**默认**跨用户可访问的全部项目查询（可选 `project` 按用户原话称呼收窄；task_create 必填 `project`，二者都经 `ProjectTaskService.resolveProjects` 解析：全名唯一相等且无他项目包含才直用，否则歧义报错让模型 ask_user；SCRATCH 项目不参与；**服务端核对用户原话**：`ToolContext.userMessage`（编排器 `RunGuard.userMessage` → `dispatchTool` 注入，原生与 XML 路径共用，绝不进规格）+ `ProjectTaskService.mentionedProjects`（剔泛称后取最长公共子串，CJK≥2/拉丁≥4，取最大长度的项目为候选），候选>1 且消息里没有所选项目全名 → 拒绝并要求 ask_user，因为模型会把先前工具输出里的全名抄来替用户挑）（`ProjectTaskService.listForUser`，与 GET /api/calendar 共用，行带项目名）；task_update 归属校验=事项 projectId 必须等于注入的当前项目。项目级「任务/日程」的 AI 接线，落 `ProjectTaskService`。与 TodoTools 的边界是术语表那条——task_* 管跨对话持续存在、日历页可见的截止日/开庭日里程碑，todo_write 管 AI 本轮工作步骤条，本轮结束即失效，别混。task_create 走新增的 `ProjectTaskService.createAiTask`（source 恒 "ai"，与用户手建的 "user" 区分；内部委托同一份校验逻辑，未新增校验分支），projectId/userId 走 `SERVER_CONTEXT_PARAMS` 强制注入，fileId 越权校验复用 `validateFileInProject`。task_list 空结果返回明确中文文案而非空串——空白工具输出会炸 `ToolExecutionResultMessage.ensureNotBlank`，掀翻整轮对话，见下文「已知地雷」)、SubAgentTools(1，**@Lazy 防启动死环** PR#98)、EvidenceTools(2：retrieve_evidence 检索 + evidence_verify 勾稽核查，后者委托 `service/evidence/EvidenceVerifyService`，见 ai-doc-bridge「勾稽核查」)、MemoryTools(8 个登记，**下发 6 个**——query_memory / search_knowledge_base / deep_search 三个签名雷同、描述不给判据的检索工具已合并成 `query_memory(query, type, scope, sourceFileId, depth, limit)`，depth = quick(关键词，默认，等于旧 query_memory) / hybrid(RRF 融合，旧 search_knowledge_base) / deep(Agentic 多轮召回，旧 deep_search，**会额外起一次辅助模型做查询扩展**)；旧两名保留为 `@ToolMeta(offerToModel = false)` 的兼容入口，只裁 spec 不裁 execute，返回末尾附一句指路。**depth 填错一律回落 quick，绝不让整次调用失败**。dev-board#807，审计 A13)、DocumentEditTools(32)、CheckpointTools(1)、PptxTools(13 个登记，**下发 10 个**——PPTX 的权威编辑面是 `slide_*`，pptx_open_file / pptx_apply_format / pptx_edit_page 三个已标 `offerToModel = false`（dev-board#808，审计 B-09）：它们改的是**磁盘字节**然后强制编辑器 reload，会把编辑器里尚未保存的修改静默丢掉，且索引 0 起而 slide_* 1 起，两套并存时模型混用必然错页、错页既不报错也不会被任何返回值戳穿。留下的是不可替代的那批：生成(pptx_generate/pptx_generate_outline/pptx_refine_outline)、导出(pptx_export_editable)、清单(pptx_list_files/pptx_search_files/list_project_folders)、只读检查(pptx_inspect_format，走 pptx-service 自有端点 /api/pptx/*，不必在编辑器里打开)、服务探活与页面清单)、PdfTools(7，PDFBox 层：pdf_list_files/pdf_inspect/pdf_highlight/pdf_annotate/pdf_redact/pdf_replace_text/pdf_to_word，实现在 PdfEditService；定位类限文本型未加密 PDF、靠引用原文，fileId 从 `doc_list_project_files`（现在一次列全类型，含 PDF）或 pdf_list_files 拿；**「doc_list_project_files 不列 PDF、search_project_files 不带 ID」是已经不成立的旧说法**（dev-board#807，审计 B-11 + 复核补漏）。pdf_to_word 三路由：文本型走 pptx-service /api/pdf/to-docx 版式级(pdf2docx)，**失败不再自动回退**结构级（dev-board#1016，见下文「等待组件、编辑器启动中与同轮幂等」）；扫描件走 /api/pdf/ocr-markdown 本地 MinerU OCR，不用第三方云 OCR)。PptxEditTools 已删（7 个工具全走编辑器桥 ppt_* 命令，前端明确拒绝，死路径；pptx_smart_modify/pptx_get_page_screenshot 同因服务端点不存在下线）。**PptxTools / PdfTools / TextFileEditTools / Litigation* / DocumentEditTools 里共 22 个工具已用 `@ToolMeta(requiresHost = LOWA)` 声明桌面前端依赖**（dev-board#799 + #1065 T-10/T-25，见上文①b）——「Office 会话看得到 pptx_generate 并被它的『等待用户操作…』卡住整轮」这条地雷**已修**。

**PDF 页级操作（dev-board#805，审计 A17 / B-12 / B-13）**

- **一句话**：证据卷宗的组织动作（合卷 / 拆分 / 提页 / 删页 / 转正 / 编页码与贝茨号）现在有了六个工具，`PdfTools` 里 `// ==================== 页级组织` 那一段，底层在 `PdfEditService` 同名段。全部是 PDFBox，没有新增依赖、没有新增出站请求。
- **契约只有一条，但它是全部**：**产出项目内的新 PDF，原件一个字节都不动**。PDF 没有修订痕迹、项目里也没有针对 PDF 的检查点——页级操作一旦做成原位修改，用户丢的就是证据原件，没有任何东西能把它捞回来。这与「PDF 大范围修改不做原位编辑、统一引导 `pdf_to_word`」那条刻意设计**不冲突**：那条说的是改**内容**，这里做的是组织**页面**。
- **与原位标注组的分界**：`pdf_highlight` / `pdf_annotate` / `pdf_redact` / `pdf_replace_text` 改的是那份 PDF 本身、收尾发 `sendReloadFileAction`，所以声明 `requiresHost=LOWA`；页级组织组收尾只有「建文件 + 刷文件树」（`@ToolMeta(refreshFiles=true)`，**不自己调 `sendRefreshFilesAction`**，由编排器的 `applyToolSideEffects` 发），按 K19 判据标 `Host.NONE`。**返回文案因此一个字都不许承诺「预览会自动刷新」「已在编辑器中打开」**——那正是审计 A9 的病灶形态。`ToolDeclarationContractTest` 里 `PdfTools.java` 的文档级 UI 指令调用点仍是 **4**，新增这六个工具不该让它变。
- **ranges 是 1 基，`pdf_inspect` 的 `pageIndex` 是 0 基**——同一族工具里两套基数，是本卡最容易出错的地方（K27/A12 要统一的就是这类，届时别忘了这里）。今天的缓解是三处都写明：`PdfTools.RANGES_DOC` 常量、`pdf_inspect` 的工具描述、以及越界/0 页的报错文案本身。
- **解析口径只有一处**：`PdfEditService.parsePageRanges`（展平、去重、升序）与 `parsePageRangeSegments`（保留逗号分段，`pdf_split` 一段产出一份）。语法 `N` / `N-M` / `N-`，全角逗号与各种破折号归一。**越界、倒序（5-3）、0 页、空串一律报错，绝不就近夹取**——夹取会静默产出一份看着正常、内容却少一页的卷宗，而工具返回的仍是「成功」。
- **提页/删页走「加载 → 删掉其余页 → 另存」，不是 importPage 重组**：前者把注释、书签、表单域原样带过去。代价是**不支持重排**，产物永远保持原文档页序（与工具名一致；要重排是另一件事）。
- **旋转是相对当前角度叠加的**，不是设绝对值：同一份扫描件里各页当前角度常常不一样，设绝对值会把本来就正的页转歪。当前角度从 `pdf_inspect` 的 `rotation` 字段读。
- **页码跟着页面的显示方向走**：`/Rotate` 非 0 的页（`pdf_rotate_pages` 之后就是这样）如果按未旋转坐标画，页码会横着印在纸的侧边——而「先转正、再编页码」恰恰是这套工具最常见的连用方式。换算在 `PdfEditService.stampPageNumber`，四档旋转各一行。
- **页码模板**：`{n}` 本页号、`{total}` 总页数、`{n:6}` 零填充到 6 位（**贝茨编号要靠它才排得了序**）。模板里没有 `{n}` 直接报错——整册印同一个数不是页码。
- **CJK 字体探测「存在」不等于「能用」**（本卡顺手修的既有 bug）：`resolveCjkFontFile()` 原先只判 `isFile()`，而仓内 `pptx-service/backend/fonts/NotoSansSC-Regular.ttf` 其实是 **CFF 轮廓的 OpenType**（sfnt 标签 `OTTO`，扩展名骗人），PDFBox 只能子集嵌入 glyf 轮廓的 TrueType。于是在没有 LOWA 字体产物的机器上，**带中文的 `pdf_replace_text` 会把 PDFBox 那句英文原文「True Type fonts using CFF outlines are not supported」直接甩给用户**。现在按 sfnt 标签跳过 CFF 候选，继续找下一个。
- **已知取舍**：PDF 文本抽取的 ToUnicode 不保证与显示一致——macOS STHeiti 把「页」的字形映射到康熙部首 U+2EDA，抽回来是「⻚」。**显示是对的，差异只在抽取这一侧**，但想在产物里 grep 页码要当心（`PdfPageOpsTest.chinesePageNumberTemplateWorks` 的注释里记着这条）。
- **`PdfTools.errorOf` 的兜底分支补上了 `Error:` 前缀**（本卡顺手修的既有 bug，与上文「工具失败判据只认前缀」那条地雷同一族）：它原先返回的是「读取 PDF 失败: …」，而 `ToolResult.success()` 只认 `Error` / 「错误」前缀与 `{"error"` JSON——于是 PdfTools 全部工具的**非 PdfEditException 失败**都被判成 SUCCESS：过程卡给失败调用打绿勾、`consecutiveFailures` 被清零（模型能对着同一个错误重试到步数上限）、埋点也记 `success=true`。`PdfToolsPageOpsTest.everyFailurePathStartsWithTheErrorPrefix` 守这条。
- **`getPdfFile` 补上了 `ToolFileGuard.rejectIfOutsideProject`**（此前 `PdfTools` 是少数几个没有这道围栏的组件）。`fileId` 是模型自由填写的普通参数，而 `pdf_merge` 尤其经不起漏——合并会把另一个项目那份 PDF 的全部内容复制进本项目，一次调用就是一次完整的跨项目搬运。这道围栏覆盖全部 13 个 pdf_* 工具。
- **闸**：合并 ≤50 份（`PdfEditService.MAX_MERGE_SOURCES`）、拆分 ≤50 份（`PdfTools.MAX_SPLIT_PARTS`）、不能删光全部页。产出落在**原件所在的文件夹**（证据卷宗都在文件夹里，扔到项目根目录等于让用户再搬一次），同名走 `ConflictPolicy.RENAME` 加 `(n)`、**绝不覆盖**——覆盖掉的可能正是上一次的合卷成果。失败路径会删掉临时文件（留一个不在文件树里的孤儿文件，用户既看不见也删不掉）。
- **`pdf_inspect` 续读**（B-13）：第三个可选参数 `offset`，截断时返回 `next_offset`，原样传回即可接着读同一页。`char_count` 始终是**整页**字数而不是本次返回那一段。每页单次上限仍是 3000（`INSPECT_MAX_CHARS_PER_PAGE`）。`offset > 0` 必须同时给 `pageIndex`（续读位点是按页算的）。
- 验证：`mvn -B test -Dtest='*Pdf*,*ToolMeta*,ToolDeclarationContractTest'`。四个用例文件：`PdfPageRangeTest`（ranges 语法）、`PdfPageOpsTest`（PDFBox 层逐个操作 + 页码 + 续读）、`PdfToolsPageOpsTest`（工具接线：文件树登记、落点、原件不动、围栏、失败不留临时文件）、`PdfToolsToolMetaContractTest`（六个工具 ADDED + refreshFiles + 不许声明 LOWA）。

**记忆/证据/MCP/子 Agent**
- memory/：MemoryPipelineService（轮次结束异步触发写侧管线）、MemoryManager（检索）、AgenticRetriever、MemCellExtractor、ProjectMemoryExtractor、MemoryEvidenceFormatter（证据账本：时间锚点/来源/更新信号，PR#155）。记忆五作用域 + 拟人化排序（重要性×衰减×随机）。
- evidence/：evidence.retrieve.v1（PR#186）——EvidenceRetriever SPI + Registry + Memory/Mcp 实现。两大不变式：**缺定位符即丢弃、缺证据≠矛盾**。
- mcp/：McpClientService 门面 + StreamableHttpMcpProvider；配置驱动 mcp.servers（langchain4j-mcp 需 1.0.0+）。
- subagent/：SubAgentService（dispatch_subtask，发 subtask_progress）。内存登记簿 `running`（subtaskId → Future + conversationId + parent runId + 持久取消位，dispatch 返回前 finally 移除）支撑单子任务取消及父轮 `cancelParentRun(conversationId, runId)`；null runId 不做宽泛取消，同会话其它轮次不受影响。`FutureTask` 先登记再执行，`ToolContext` 携带原父轮 checker，堵住取消与派发竞态；超时、中断、用户停止均先置持久取消位，模型即使吞掉 interrupt，回包后、逐工具前、最终答案与完成事件前仍检查，迟到回包照实记 token。不能撤销已开始的工具或强制终止不响应中断的 HTTP。子线程显式绑定编辑桥 conversationId，finally 恢复/清理 ThreadLocal；客户端能力继续按该会话解析，不强制 LOWA。子工具上下文用自身 scope 的候选/下发集，runId 保持 null，不共享父轮技能/披露状态；父 runId 只用于取消句柄，避免把父已激活技能误当成子消息栈已有指引。停止进度仍为 `failed`，模型结果要求不要自动重派。契约测试 `SubAgentLifecycleTest` 和 `AgentOrchestratorCancellationTest` 覆盖真实桥回执、复用线程清理、迟到工具、父轮停止与新轮隔离（dev-board#1095/#1096）。

**SSE**
- `service/ai/SseEmitterService.java` — 连接池（cid→SseEmitter，超时 30 分钟，建连发 connected）。**所有事件唯一出口**。生产者：Orchestrator、StreamHandler、Controller、TodoListService(plan_update)、BackgroundTaskService(background_task_*/heartbeat/task_progress)、SubAgentService、EditorBridgeService。**15s 心跳广播**（@PostConstruct 调度器，穿透代理空闲回收 + 前端判活依据）；同 ID 重连会 complete 旧 emitter，回调移除一律用两参 remove(id, emitter) 防摘掉新连接。

**可靠性层（2026-08 harness 加固，治"跑一半停了"）**
- LLM timeout 600s（application.yml open-router.timeout；0.36 的单值=OkHttp callTimeout 整通墙钟上限，不是空闲超时）。
- **流式通道是自有的 `service/ai/OpenRouterStreamingChatModel`，不再是 langchain4j 0.36 的 `OpenAiStreamingChatModel`（2026-09-02，dev-board#364）**。唯一构建口径 `ChatModelFactory.streamingModel(apiKey, baseUrl, modelId, timeout)`，平台通道与 BYOK 两个流式路径都走它；Ollama 流式仍是 langchain4j 的。换实现的直接原因是**思考型模型**：OpenRouter 对 Kimi K3（`moonshotai/kimi-k3`）这类模型从第 4 秒起就流式返回 `delta.reasoning`（真机探测：每个思考 chunk 是 `content:""` + `reasoning:"…"` + `reasoning_details:[…]`，前面夹 `: OPENROUTER PROCESSING` 注释保活），而 openai4j 0.23 的 `Delta` 只有 role/content/toolCalls/functionCall 四个字段，reasoning 在反序列化那一刻就丢了、注释行被 okhttp-sse 静默吞掉，langchain4j 只对非 null 的 content 调 `onNext`——于是几百秒的思考期间编排器收到的全是 `onNext("")`（**恰好把看门狗喂活、又一个字节都不往前端发**），用户看到的就是「思考中 281 秒、什么都没有、分不清死机还是在想」。这条流在 langchain4j 那一层没有任何钩子能拿到 reasoning，所以只能自己读 HTTP/SSE。**刻意复用不重写**：`InternalOpenAiHelper.toOpenAiMessages/toTools`（含 ImageContent 编组）、openai4j 的 `Json`（请求体，snake_case + NON_NULL + INDENT_OUTPUT——**断言请求体时先去空白**）、`OpenAiStreamingResponseBuilder`（tool_calls 按 index 拼装、usage、finish_reason），本类只管 HTTP + SSE 行协议 + 多转发两条通道。与旧实现对齐的请求参数：`stream=true`、`stream_options.include_usage=true`、`temperature=0.7`；错误语义对齐：非 2xx 抛 `OpenAiHttpException(code, body)`（`LlmErrorClassifier` 按状态码分类），IOException 原样 onError，**HTTP 200 里用 data 事件送来的 `{"error":{...}}` 也当错误**（旧实现会按空回复静默收尾）。护栏 `OpenRouterStreamingChatModelTest`（假服务端回放真机抓到的片段形状）+ `StreamingTransportFailureTest`（连不上必须 onError；它走工厂那份真实口径）。**旧的 `logResponses(false)` 地雷随之消失**（openai4j 的 `StreamingRequestExecutor$2.onFailure` 在 response==null 时先调 `ResponseLoggingInterceptor.log` 抛 NPE、errorHandler 永远走不到），但非流式 `OpenAiChatModel` 仍必须 `logRequests(false)`（请求体物化，理由在 `streamingModel` 的 javadoc）。**「辅助模型秒回成功」仍不能用来证明流式通道的网络正常**（不同 HTTP 客户端/连接池、且不带工具定义）。
  - **`ReasoningStreamingHandler`**（extends `StreamingResponseHandler<AiMessage>`）多三个 default 方法：`onReasoning(delta)`、`onKeepAlive()` 与 `onCacheUsage(promptTokens, cachedTokens, cacheWriteTokens)`（提示缓存，见上文「提示缓存」一节）。客户端只对 `instanceof` 这个接口的 handler 转发，回放评测与各测试的脚本模型按老接口写不受影响。`AgentStreamHandler` 实现它：reasoning → SSE `reasoning_delta`（**不进 fullContentBuilder、不进编辑器流、不过标签解析**：思考文本不是正文，不回喂模型——契约 D），同时经 `setOnReasoning` 交给编排器记进断线恢复日志并随消息落 `ProjectAiMessage.reasoning`（dev-board#1060，见下文「思考记录的持久化与断线恢复」）；两者都刷新看门狗的 `lastActivityNanos`。**`streamedAnyReasoning` 与 `streamedAnyToken` 刻意分开**：看门狗选时限时任一为真都算「流已开始」（思考几分钟是正常的，改用 180s 停滞时限），而编排器的「可安全重放」判定仍只看正文——思考卡重放一遍无害，正文重放才会让用户看到重复内容。**但同模型退避重放另外要求「思考也没流出过」**（dev-board#1061，见下文「思考型模型：强度、供应商路由与首字节换家」）。另有两个 default 方法 `onProvider(name)` 与 `bindProviderRequeue(afterSeconds, action)`，同见该节。护栏 `AgentStreamHandlerReasoningTest`。
  - **看门狗首字节 60s 保持不变**：真正的零字节死流仍在 60s 被掐；思考型模型靠 reasoning 增量 + OpenRouter 保活注释刷新活动时间，不会再被误杀。**注意 K3 的思考也是按输出单价计费的**（$15/M），思考 281 秒的那一轮反复被掐重放会成倍烧钱——这就是首字节时限不能靠「调大」而必须靠「认得出模型还活着」来解决的原因。
- **思考型模型：强度、供应商路由与首字节换家（dev-board#1061，2026-09-29）**。病灶：Kimi K3 回答「这是什么文件？」一轮 7 分 13 秒，首个 reasoning 增量等了 41.5 秒（同模型早上 4 秒）。K3 在 OpenRouter 上有 20 个端点，慢的是被路由到的那一家在排队；放大因素是请求不带思考强度（一句话问题也深想）、以及纯思考轮撞上 callTimeout 后被原样重放 3 次（每次从头想、从头计费）。六件事：
  - **日志记供应商**：OpenRouter 每个流式分片顶层带 `"provider"`（显示名，如 `Together` / `Moonshot AI`），`StreamSession.noteProvider` 每轮只报一次、排在该分片的内容回调之前，响应头 `X-Provider-Name` 有值时也认（多数流式响应头里没有，要等首个分片）。`Stream TTFT …` 与 `Prompt cache …` 两条 info 都带 `provider=`（拿不到写 `unknown`）。**只进诊断日志，不进埋点、不落库。**
  - **纯思考轮不同模型重放**：`setOnError` 里 `replayable = !hasStreamedTokens()` 不变（它仍然 gate 上下文溢出恢复与故障转移），新增 `sameModelReplayable = replayable && !hasStreamedReasoning()` 只 gate 同模型退避重试。已经在思考的轮遇到 TRANSIENT/限流 → 直接进故障转移链（换模型同 depth 重放，用户多看一张思考卡），没有候选就终态。护栏 `AgentOrchestratorFailoverFlowTest.reasoningOnly*` / `silentTimeoutStillRetriesSameModel`。
  - **思考强度** `ai.reasoning.effort-default`（默认 medium）+ `ai.reasoning.models`（白名单，精确匹配忽略大小写，空 = 一个都不注入）→ 请求体 `"reasoning":{"effort":...}`。配置类 `config/AiReasoningProperties`，工厂 `ChatModelFactory.reasoningEffortFor` 在 BYOK 与平台两条流式构建口径都接上（字段注入，不进构造器）；**写作通道与 qwen 的 `{"enabled":false}` 那段不受影响**。档位写错一律不注入。**名单里的每一条都要先真实请求核对「不 400 且确实变短」**：2026-09-29 对 K3 实测（InferenceNet / Together / Wafer / DeepInfra，含带工具的请求）全部 200，completion 不带时 321/587 token、medium 94/96、low 119/102，默认开 medium。
  - **供应商路由偏好** `ai.provider-routing.{enabled,sort,quantizations,allow-fallbacks}`（`config/AiProviderRoutingProperties`，类默认关、yml 开）→ `"provider":{"sort":"latency","allow_fallbacks":true}`（yml 默认 `quantizations: []`，非空时才带 `"quantizations":[…]`）。**只对 `ai.reasoning.models` 生效，不对全部模型注入**：`quantizations` 是硬过滤，单供应商模型（qwen 只有 Alibaba、seed 只有 Seed）一旦上游改了量化标注就整条 404；OpenRouter 文档又写明手动路由偏好会影响提示缓存的供应商粘滞——对名单外模型纯风险。**默认不按量化过滤**：官方 Moonshot AI 端点标的就是 mxfp4（K3 原生精度），按 4 bit 一刀切会把最该留的那家排掉，维护者定「稳定优先、官方端点必须在候选里」；填了 quantizations 才是硬过滤（K3 若排 4 bit 档 20 个端点剩 12 个）。写作通道不带。
  - **首字节前排队换家** `ai.first-byte-requeue-seconds`（默认 30，0 = 关，只对启用了路由的模型）：保活注释只证明连接活着，**不算首字节**。`AgentStreamHandler.checkProviderRequeue`（看门狗每 5 秒调一次）判「通道给了换家动作 + 本轮没换过 + 一个真字节（正文或思考）都没到 + 至少收到过一次保活 + 从上弦起 ≥ 阈值」→ 调通道经 `bindProviderRequeue` 交来的动作：**先让旧 `StreamSession` 静默（`supersede`，之后它的回调一概不转给 handler，包括自己 cancel 换来的那个 IOException——漏了这一步编排器会把它当流式错误去重试/切模型），再掐旧请求，带 `provider.ignore:[刚才那一家]` 重发一次**；供应商名拿不到（首字节前通常拿不到）就换一档排序（latency ⇄ throughput）。一轮只换一次，之后仍走原有链路（首字节 60s 时限仍被保活刷新——这条没改，回到 callTimeout 与故障转移）。OpenRouter 的 `ignore` 认显示名，2026-09-29 实测与 slug 等效。取消句柄改走 `generateWithCanceller`（总是掐**当前**那次请求），`generateTracked` 保留原签名。SSE `provider_retry {"from":"<名或 unknown>"}` → 前端 `bubble.thinking.providerRetried`。时钟可注入（`setClockForTest`）。护栏 `OpenRouterProviderRequeueTest`（真通道 + 真 handler + 挂住的假服务端）。
  - **出字后停滞换家**（dev-board#2233，2026-12-10）：病灶是 deepseek-v4-flash 在 DeepInfra 上出了首字就静默数分钟、180s 看门狗报错。看门狗到停滞时限时先调 `AgentStreamHandler.checkStallRequeue`：编排器放行（`setStallRequeueAllowed`，**只有回合第一轮**）+ 通道经 `bindStallRequeue` 给了动作 + 本轮没换过 + **正文一个非空白字都没出过**（`contentCharsSeen`；思考增量不拦）→ 通道 `supersede` 旧会话、掐旧请求、带 `provider.ignore:[停滞那家]` 重发一次，SSE 同样发 `provider_retry`。**与首字节换家不同：不要求启用路由**（v4-flash 不在思考型名单），但只在 OpenRouter 报了供应商名时才换（不报名的上游不触发），平台账户 Key（`awdai_`）与有界写作（`maxOutputTokens`）排除。**已出过可见正文就不换**——重发会让用户看到两遍，照旧报停滞错误；停滞日志行带 `provider=` 与 `content chars=`，用来统计真实停滞有多少命中这个条件。**窗口内提前判定** `ai.stream.pre-text-stall-seconds`（默认 45，0 = 关）：窗口 = 上述条件 + 已有正文增量但全是空白 + **没有任何思考增量或工具参数增量**；静默到这个秒数就先试换家，**从不提前报错**（换不成照旧等 180s）。mt2 r5 实测 4/4 停滞都是「第一轮、只出 `\n\n`、DeepInfra」，DeepInfra 3–7 分钟后才自己跑完。思考型模型的长静默思考、长工具参数生成都不在窗口内。护栏 `OpenRouterStallRequeueTest`。
  - **零留存与优先供应商**（所有者 2026-12-11 方案 A，PR #2274）：`ai.provider-routing.zdr-models`（列入 = 请求体带 `provider.zdr=true`，OpenRouter 只走不留存提示的端点）与 `preferred-providers`（模型 → `provider.order`，**优先、不保证**：带 `allow_fallbacks`、不带 zdr 硬过滤）。两者都**逐模型生效，与 `enabled`、思考型名单无关**（名单外模型经 `ProviderRouting.privacyOnly` 只带这两项）。只列「有不高于目录价的 ZDR 端点」的模型：没有 ZDR 端点的模型列进 zdr-models 会整条 404（qwen3.7-flash / qwen3.8-max / seed）；kimi-k3 / kimi-k3.1-pro 只在 Wafer 上不加价，所以只优先 Wafer，**对用户不得宣称这两个零留存**。**后台非流式调用也要带**：langchain4j 0.36 的 `OpenAiChatModel` 加不了请求体字段，`ChatModelFactory.privacyRoutedChatModel` 让名单内模型的五个非流式入口（`getChatModel` 有限时版、缓存版、平台缓存版、`getPlatformChatModel`、`getPlatformAuxChatModel`）改走 `StreamBackedChatModel`（自有流式传输收齐再返回；空回复照旧返回空文本；超时掐请求）。awdai_ 网关丢弃 provider 偏好、百炼不是 OpenRouter，这两条照旧 `OpenAiChatModel`。改名单先跑 `ChatModelFactoryTest#shippedConfigForcesZdrOnTenModelsAndOnlyPrefersWaferForTheTwoKimi`，它按 application.yml 逐个目录模型断言请求体。
  - **端点闸门**：provider 对象（零留存、优先供应商、思考型排序/量化）只发给 `openrouter.ai` 与官方中转 `addin.workdeck.ai/openrouter-relay/api/v1`（`ChatModelFactory.isOpenRouterEndpoint` / `forEndpoint`）；自备 Key 填的其它 OpenAI 兼容地址一律不带（严格端点会整条 400）。测试里本地假服务器要当 OpenRouter 用时调 `treatAsOpenRouterEndpointForTest(url)`。
  - **后台一次性调用不打缓存**：`StreamBackedChatModel` 把委托标成 `oneShot()`——不打 `cache_control`、不拆易变尾（分隔符照旧剥掉）。只写不读的 Anthropic 缓存是 1.25 倍白花。
  - **后台调用的重试（dev-board#2319）**：自备密钥的不限时后台调用（`getOrCreateOpenRouterModel`）在 `StreamBackedChatModel` 里最多发 3 次，与名单外模型走的 `OpenAiChatModel` 默认值一致；只重试断线、超时、5xx（`TRANSIENT` / `NETWORK_UNREACHABLE`），4xx 与零留存拒绝不重试。重发的是同一个请求体，`provider.zdr` 原样带着，不换模型也不换通道。限时调用（`getChatModel(id, timeout…)`，调用方自己按预算重试）和平台通道（不重放扣费不明的请求）仍只发一次。
  - **配置检查**：`checkPrivacyRoutingConfig` 启动时逐条核对 zdr-models / preferred-providers：随包 application*.yml 里写着的 id 对不上目录只打 ERROR、照常启动（随包名单有上面那条测试守着）；环境变量/外部覆盖里写了目录外的 id 直接启动失败。`withProviderRouting` 写不进 zdr 时 fail closed（抛错不发）。
  - **零留存拒绝 = `LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE`**：HTTP 404 且正文含 "data policy"（不依赖 "No endpoints found" 这半句；消息文本路径要求 404 或 "no endpoints"），判定先于通用 404。不重试；SSE 终态标记 `AI_DATA_POLICY_UNAVAILABLE`，前端 `agentStream.dataPolicyUnavailableNotice`、Office 加载项 `dataPolicyUnavailableNotice` 换成「模型暂时不可用，请稍后重试，或换一个模型」（20 语种），不说「可能已下线」。DocInsight 按 MODEL_UNAVAILABLE 映射。
  - **零留存故障转移（强规则，lead 2026-12-12）**：本轮起跑模型（`guard.triedModels` 第一项）在 zdr-models 里，或本轮遇到过零留存拒绝（`RunGuard.zeroRetentionRefused`，**对本轮粘性**、随重启检查点保存）——本轮**每一跳**、不论什么错误，候选都经 `AgentOrchestrator.zeroRetentionCandidates` 收窄成 zdr-models 里的模型；随包链 [deepseek-v4-flash, qwen3.7-flash] 因此只剩 deepseek-v4-flash，再失败就终态，绝不落到 qwen。起跑模型不在名单里的照旧按整条链换。守护测试：`AgentOrchestratorFailoverFlowTest` 里五条 `zdr` 用例（含两跳）。
  - **拒绝日志**：每次零留存拒绝 warn 一行 `Zero-data-retention refusal (no ZDR endpoint available): model=…`（只记模型，时间在日志行里，无内容）。记在传输层：`OpenRouterStreamingChatModel.StreamSession.fail`（聊天含故障转移关闭、后台一次性调用）、`VoiceDictationService`（听写）、pptx-service 文本/图片 provider（AI PPT）。
  - **听写**：`VoiceDictationService.withPrivacyRouting` 同一口径（仅 OpenRouter key + OpenRouter 端点；默认 mimo 不在名单里，默认不变）。
  - **AI PPT / 图片素材（pptx-service 自己调 OpenRouter）**：`PptxTools.buildModelConfig` 经 `ChatModelFactory.privacyProviderJson` 把 provider 对象放进 `model_config.text_provider_routing` / `image_provider_routing`，Python 侧作为 `extra_body.provider` 原样发，缓存键含它。组件能力由 pptx-service `/health` 的 `capabilities.provider_routing` 标明（`PptxServiceClient.supportsProviderRouting`）。**旧组件（缺这个能力）照旧发送、不拦**（lead 裁定 c），warn 并计数 `PptxTools.UNFILTERED_PPT_SENDS`（模型 + 时间，无内容）；组件版本检查与更新入口是 dev-board#2266（0.95.0）。
  - **覆盖范围（GM 2026-12-12 方案 a，dev-board#2280）**：主模型调用之外，辅助调用也按「替哪个模型干活」走零留存。规则只有一处：`ChatModelFactory.zdrHelperFor(keyModel)`——keyModel 在 zdr-models 上且不是百炼通道时返回 `ai.provider-routing.zdr-helper-model`（随包 deepseek-v4-flash；它自己必须在 zdr-models 上，启动检查守着），否则 null（照旧辅助模型）。keyModel 由 `helperKeyModel()` 定：`HelperModelScope`（起标题、记忆管线 `onConversationTurnCompleted(…, keyModel)`、`ContextAssemblerService` 的压缩显式绑定本轮会话模型）→ 工具上下文 `ToolContextHolder` 的会话模型 → 用户默认模型（上传打标签、解析、合同审查、尽调、知识库导入、版本标题、会议、采集整理、插件 LLM、写作续写这些不属于会话的调用）。所以 `getAuxChatModel()` 的调用点不用改；**记账一律记 `modelIdOf(模型对象)`（建模型时就定下的 id，不再读目录；`auxModelIdInEffect()` 只用于还没建模型时的预估与展示，dev-board#2837）**，不能再记 `AuxModelResolver.auxModelId()`（会把 deepseek 的 token 记成 qwen）。后者返回 `getAuxChatModel()` 这一刻会发出去的 id（经平台目录换过的、本地 Ollama 的都算），要在发送用的同一个 `PlatformAiUserScope` 里调，目录读不到时回配置的名字、不抛错（dev-board#2837）；抽取预估在国内平台只乘加价（目录价已是人民币），查不到该模型的价时 `cents` 为 null、界面说无法估算，不退回内置美元价。智能模式的 `"auto"` 不是模型：`helperKeyModel()` 跳过它，剩下的 `"auto"` 按零留存处理（fail closed）；首轮起标题在智能路由**之后**提交、按路由出的模型判（复审 1，`AgentOrchestratorHelperZeroRetentionTest`）。**点名模型**（插件 LLM 的 modelId、子 Agent 的指定模型如核验员主模型）统一走 `namedHelperModelId(named, keyModel)`：零留存约束下点名模型本身在名单上才照用，否则改走零留存辅助模型。**看图**：零留存辅助模型不能看图——会话内（`doc_view_pages` 的转述、`pdf_inspect_visual`）用会话模型自己（`visionHelperModelId`，它不能看图就返回 null），用户主动发起的版面检查（`DocumentVisualReviewService` → `standaloneVisionModelId()`）按同一规则用**默认模型自己**；默认模型不能看图、或请求加不上 `zdr` 过滤（`zeroRetentionRouted`）就拒绝、不回落，提示走 `standaloneVisionRefusalNotice()`：默认模型能读图、只是连接带不上过滤（如自定义 API 地址）时说连接（`ROUTE_NO_FILTER`），否则说默认模型不能读图（`zeroRetentionDefaultNoVisionNotice()`）。会话内（`doc_view_pages`、`pdf_inspect_visual`）的拒绝用 `zeroRetentionNoVisionNotice()`（`NO_VISION`，叫用户换能读图的模型）；采集整理不管默认模型能不能读图都拒绝，用自己的 `captureNoVisionNotice()`（`CAPTURE_NO_VISION`：隐私设置下这一步不运行、图片没发出、原件保留）。连接那句只叫用户换「默认模型」或联系管理员（桌面设置页没有 API 地址这一项）。四句都是 20 语种中性措辞，**不许提零留存或任何留存承诺**，`ChatModelFactoryTest.visionRefusalNoticesCoverEveryLanguageAndMakeNoRetentionClaim` 按各语种留存词表守着（dev-board#2377）。采集整理的图片/视频（`getPlatformAuxChatModel(…, requiresVision=true)`）不换模型、不换价：零留存下直接拒绝（原件保留），与 0.94.4 相同；拒绝用独立 feature 键 `capture-zero-retention-vision`，整理记录存 reason，手机端回执/收件箱/状态里带 `organization.notice`（CAPTURE_NO_VISION，按请求语言），其他失败不带。下一句建议见「下一句建议」一节（`suggestionModelId`）。不在范围内：决策辅助 Jev（`DecisionAssistService`，独立 HTTP，不带 provider，dev-board#2283）。
  - **计费**：流式首块没有生成 id 时，本轮金额标成查不全（`TurnGenerations.markIncomplete`），与非流式监听同口径。
  - **前端长思考提示**：`ThinkingCard` 的卡片形态在 `status==='thinking' && liveSeconds >= 60` 时于「思考中… N 秒」下加一行副文案 + 「停止」按钮（`stoppable = isLatest && bubble.isStreaming`，emit `stop` → RootBubble `stop-generation` → ChatInterface `handleAbort`，不新造取消逻辑）。三句话：已收到思考/正文 → `chat.thinkingLong`；换过家还没字 → `chat.thinkingRequeued`；只有保活 → `chat.thinkingQueued`。判据 `bubble.thinking.receivedDelta`（`appendReasoning` 与 `text_delta` 置真，新气泡为 false）与 `providerRetried`（`provider_retry`，放在气泡守卫之前）。**`ThinkingCard` 的 `<script setup>` 被两个测试用 `new Function` 剥出来跑**（`thinking-card-*.test.mjs` / `reasoning-stream.test.mjs`），setup 里新增顶层调用（这次是 `defineEmits` / `defineExpose`）要同步进那几份形参表。护栏 `tests/project-home/thinking-card-long-wait.test.mjs`。
  - **前端**：`useAgentStream.handleEvent` 认 `reasoning_delta` → `appendReasoning()`——没有过程卡时写顶层 `bubble.thinking.content`（ghost 态的 ThinkingCard 实时滚动显示），已有工具过程后挂到最后一个过程卡的 thinking 条目（与 `<thinking>` 标签的落点同口径，否则第二轮起的思考会把首轮顶层卡的时长越算越长）。**不过 `processTextStream`**：思考文本里出现 `<final>` 字样只是模型自言自语。等待首 token 的活性计数本来就有（`sendMessage` 起算 `thinking.startTime`，ThinkingCard 按 `chat.thinkingLive` 读秒）；新增的是 **SSE 链路状态 `linkStatus`**（`{state:'live'|'reconnecting'|'superseded', attempt}`，`scheduleReconnect` 置 reconnecting、建连成功与 `resetSSE` 回 live、收到 `superseded` 事件置 superseded 并停止重连），ChatInterface 输入区据此渲染 `chat.linkReconnecting` / `chat.linkSuperseded` 提示条——之前断线重连只写 console.warn，用户看到的是计时器一直走、分不清模型在想还是连接死了。**前端判死阈值 `HEARTBEAT_STALE_MS=45000` = 后端 `SseEmitterService.HEARTBEAT_INTERVAL_SECONDS=15` 的 3 倍**，两边任一改动都要同步（`reasoning-stream.test.mjs` 与 `SseEmitterServiceTest.heartbeatSweepReachesEveryLiveConnection` 各守一侧）。Office 插件的 `sse.js` 对未知事件名直接忽略，`reasoning_delta` 不影响任务窗格。
- **「AI 全线连不上」优先怀疑 JVM 里冻住的代理端口，不要先怀疑密钥或网络**（2026-08-16 实证，两个 e2e home + 用户真机三处复现）。macOS 上**任何 JVM 启动时都会把系统代理设置自动灌进** `http(s).proxyHost/Port` 系统属性——**不需要任何 `-D`、不需要 `JAVA_TOOL_OPTIONS`**（裸 `java Foo.java` 就已经有 `https.proxyHost=127.0.0.1`），OkHttp 走 `ProxySelector.getDefault()` 于是全部 AI 流量被送去本地代理端口。桌面后端是**长命 JVM**（开 app 起、连跑数天），启动那刻把端口**冻住**；用户的代理工具换端口或重启后（实测 1235 → 8234），后端仍在拨旧端口，**每一个 AI 请求都 `ConnectException: Connection refused`**。
  - 判定三件套：`jcmd <后端PID> VM.system_properties | grep proxy` 拿 JVM 冻住的端口 → `scutil --proxy` 拿系统当前端口 → `nc -z 127.0.0.1 <旧端口>` 确认旧端口已死。两者不一致就是它。
  - **已自愈**：`service/SystemProxyRefresher.java` 每 60s 对齐一次（`scutil --proxy` → `System.setProperty`），开关 `network.proxy.auto-refresh`（默认 true）。成立前提是 `DefaultProxySelector` 每次 `select()` 都重读系统属性、运行期 `setProperty` 立即生效（由 `SystemProxyRefresherTest` 的端到端用例守住）；**运行期打开 `java.net.useSystemProxies` 无效**（类初始化时固化，返 DIRECT），所以只能自己读 OS 再写属性。启用条件刻意收窄成「macOS + 启动时继承到回环代理」：非回环的企业代理端口稳定，动它只有风险。**启动时系统没开代理的情况不接管**（没有被冻住的旧端口，不存在要治的病），那种情况仍靠重启后端。老版本（≤ v0.16.0）没有这层自愈，临时解仍是重启 app。
  - **表现极具迷惑性，两个假信号**：① 修复前流式路撞上文那个 NPE 被吞、静默 180s，日志里只有 NPE 看不到 ConnectException；② **同步路（辅助模型起标题/记忆/分类器）会「秒回」**——但那是 RetryUtils 重试 3 次约 1.4s 全败后写入的**兜底字面量「新对话」**，不是成功。**排障时先看标题是不是字面量「新对话」**，别拿它当"通道正常"的证据。
  - **找日志别找错地方**：`-Duser.home=` 会整体改写 `~/.aiworkdeck` 的位置，e2e 后端的日志在 `<user.home>/run/backend.log`。在真实 `~/.aiworkdeck/logs/backend.log` 里翻 e2e 的证据只会得出「什么都没有」的错误结论。
- `AgentStreamHandler`：终态幂等（AtomicBoolean terminated）+ **流看门狗** armInactivityWatchdog(**首字节 60s / 停滞 180s**，5s 轮询)——两条时限刻意分开：停滞时限要照顾「生成长工具参数时中途静默几十秒」所以必须给足，而「从头到尾零字节」没有这种正当理由，合成一个值就是让用户干等三分钟。首字节这条只在 `streamedAnyToken == false && streamedAnyReasoning == false` 时生效（前者恰好是编排器判定「可安全重放」的条件），所以误杀代价上限是白跑一轮、不会让用户看到重复或半截内容；思考增量与 OpenRouter 保活注释（`onReasoning` / `onKeepAlive`）都刷新活动时间，思考型模型静默几分钟不会被首字节时限掐掉。守护 `AgentStreamWatchdogTest` + `AgentStreamHandlerReasoningTest`。
- `AgentOrchestrator.setOnError`：失败按 `LlmErrorClassifier.Kind` 分类（**七类**：RATE_LIMITED / TRANSIENT / MODEL_UNAVAILABLE / REGION_BLOCKED / **QUOTA_EXHAUSTED** / **CONTEXT_OVERFLOW** / FATAL，OpenAiHttpException 的结构化状态码优先于文本匹配），且**零 token 已流出**才允许重放（同模型退避还要求零思考流出，dev-board#1061）。限流退避 30/60s ×2（限流窗口按分钟计，用 8/16/32 会在同一窗口连撞三次白烧预算），瞬时 8/16/32s ×3（RunGuard.llmRetries，成功轮与切模型后清零）；用户文案两套，限流说「限流等待中」不说「服务不可用」。
- **QUOTA_EXHAUSTED = 配额/余额耗尽**（2026-08 对标 dsh）：402、或 4xx + 配额语义（insufficient credits/quota/balance、quota exceeded、余额不足…）。**判定先于 429**——余额耗尽很多服务商也回 429，但它是终局：不退避（重试白烧）、不换模型（同一账户换哪个都没钱）。SSE error 载荷带 `AI_QUOTA_EXHAUSTED` 标记（`LlmErrorClassifier.QUOTA_EXHAUSTED_MARKER`），前端 useAgentStream includes 命中换中文引导（自备 Key 去服务商充值 / 平台通道去官网查额度分配）。
- **CONTEXT_OVERFLOW = 上下文超窗**（400 + 上下文语义，先于通用 400→FATAL 判定）：不退避（原样重发必撞同一个 400）、不走故障转移链，走**专用恢复通道**——`RunLoopCompactor.forceCompact`（跳过阈值判断）强制压缩后同 depth 重放一次。**重试凭证 = compact 返回了新实例（确实缩小了）**，压不动直接终态（载荷带 `AI_CONTEXT_OVERFLOW` 标记换中文引导，**并发一条 `context_notice kind=overflow`** 告诉用户唯一的出路是移除部分附件，dev-board#812 K32 ⑥）。预算 `RunGuard.overflowCompactions` 1 次/轮，成功轮清零（长任务「涨→压→涨→压」合法）。存在意义：主动 compaction 靠 chars/token=2 估算，中文语料系统性低估，服务商的 400 是最后的事实来源。
- **finishReason 结构化消费**（2026-08 对标 dsh，此前全链路零消费）：① `isTruncatedToolCallRound`——LENGTH + 工具调用**一律不执行**（参数被砍半后「恰好仍可解析」比解析失败更危险：半截 write_file 覆盖用户文件），且截断轮的 AiMessage **不入栈**（不执行又入栈 = tool_calls 无配对结果 → 通道 400），复用 malformedToolRounds 纠正回路 ≤2 轮，耗尽转 PAUSED（`bubble_end reason=max_tokens`）；② LENGTH + 纯文本 → 「暂停 + 继续」收尾，不装正常完成，刻意不触发记忆管线与版本落档；③ `isEmptyResponse`——正常终止 + 零内容 + **零 token 流出**（三条件缺一不可，有 token 给用户看过就绝不重放）按瞬时错误退避重试，空 AiMessage 不入栈，预算耗尽转终态错误而不是静默 FINISHED。finishReason 为 null 的通道（Ollama / 回放评测的 ScriptedStreamingModel）行为与改造前一致。测试：`AgentOrchestratorFinishReasonTest`。
- **REGION_BLOCKED = 403 的地域子类**：OpenRouter 对国际模型在境内网络返回 403「This model is not available in your region」。**不许整体放宽 403**——key 失效/额度禁用也是 403，放宽会把它们带进换模型重试变成重复扣费探测；判据是「403 + 响应体含地域语义」（多子串择一命中，`looksLikeRegionRejection`）。这是文本匹配，上游改文案会退化成 FATAL，退化方向安全（不换模型、只是文案回英文原文）。不重试（同网络重试永远撞同一个 403）但 failoverable，且 `Kind.requiresRegionAgnosticFailover()` 要求候选收窄成 `AllowedModels.Region.GLOBAL`。终态错误载荷带稳定标记 `LlmErrorClassifier.REGION_BLOCKED_MARKER`（"AI_REGION_BLOCKED"，由 `taggedErrorMessage` 拼），前端 `useAgentStream` 用 includes 命中后换成中文引导（载荷前面还拼着「Stream Error: 」，别写成前缀判断）。
- **故障转移链**（`ai.failover.models`，默认两个区域无关常青模型）：重试预算耗尽仍是限流/瞬时错误、模型下线 404（PR#144 坑的一般化）、或地域拒绝时，`switchToFailoverModel` 换模型同 depth 重放本轮并发 SSE 明示切到了哪个。候选必须在 `AllowedModels` 白名单内——非白名单会被工厂静默回落默认模型，切了等于没切；REGION_BLOCKED 还要再按 `AllowedModels.availableIn(GLOBAL)` 过滤，否则换一个同样是国际档的模型只会再撞一次 403。**计费红线：只换 modelId，通道由 `ChatModelFactory.resolveProvider()` 决定，与 modelId 无关**；平台通道下取不到 key 抛的 AccountException 原样透出并终止，绝不回退 BYOK（会花用户自己的钱）。FATAL（400/401、非地域 403 与未知错误）不换模型。
- **上下文预算的基数（dev-board#729 ④，改压缩相关代码前先读这条）**：「历史可用预算」=
  `maxContextTokensFor(modelId) - systemPromptReserve - memoryReserve - responseReserve`
  （`ContextCompressor.getAvailableTokensForHistory`，`RunLoopCompactor` 也读它）。
  - `maxContextTokensFor` 的解析链是**四级**：显式 `ai.context.model-token-budgets` 精确匹配 →
    子串匹配 → **`AllowedModels.contextLength × model-budget-headroom`（0.85）** → 兜底
    `ai.context.max-context-tokens`。第三级是新加的：改动前 `modelTokenBudgets` 一直是空的，
    于是**所有模型都吃 10 万那个常数**，而生产默认模型 deepseek-v4-flash 的真实上下文是 1,048,576。
  - `system-prompt-reserve` 是 **60000，实测值**（每轮 promptTokens 约 5 万，其中约 2/3 是工具 schema）。
    旧值 8000 与真实固定前缀差了近一个数量级；它与「总预算只有 10 万」两个错误方向相反，
    互相掩盖了很久——**改其中一个必须同时看另一个**。
  - 兜底 `max-context-tokens` 随之从 10 万抬到 **20 万**（白名单里最小的 Claude Haiku 4.5）：
    reserve 抬到 6 万后兜底值若还是 10 万，解析不出上下文长度的模型（白名单外 id / 本地 Ollama）
    可用预算会从 79000 掉到 27000，比改动前更早触发同步摘要。
    **不变式：任何模型的历史可用预算都不得低于旧口径的 79000**，由
    `AiContextPropertiesTest.noModelEverGetsATighterHistoryBudgetThanBefore` 钉住。
  - 为什么这件事要紧：触发压缩会走 `ContextCompressor` → `ConversationSummarizer`，
    那是**首 token 之前的同步 LLM 调用**——用户白等一整个模型往返，上下文还被压掉了。
- **自动 compaction**（`context/RunLoopCompactor` + `ai.context.compaction`）：runLoop 每轮 generate 前估算 token，超「**整栈**可用预算 × 0.8」时把中段折叠成一条摘要（**dev-board#812 K32 ⑥ 修正**：阈值原来用的是 `ContextCompressor.getAvailableTokensForHistory`，那个已经扣掉了 `systemPromptReserve`，而 `estimateTokens` 统计的是**含 system 的整个消息栈**——system 被扣了两遍。带大附件时 tokens 恒大于 threshold，**每一轮都白跑一次剪枝/折叠**，而且历史还很短就开始丢历史。现在 `triggerThreshold = (历史预算 + systemPromptReserve) × 比例`，等价于用 system 的**真实**大小而不是一个 6 万的常数估计），保留 system prompt + 首条用户消息 + 最近 8 条。**结构感知**：保留段绝不以 ToolExecutionResultMessage 打头（拆散 tool_calls 配对会让 OpenAI 兼容通道直接 400），这也是不能直接复用 ContextCompressor 的原因——那套会把消息重建成纯文本、抹掉 toolExecutionRequests。摘要本地生成不调 LLM（交互路径中间插同步 LLM 调用等于新增一处卡死成因），上一版摘要会并进新摘要。压缩失败一律原样继续；中段不足 4 条不压，回放评测用例碰不到阈值。
  - **剪枝先于折叠**（2026-08 对标 dsh tool-result-pruner）：触发后先把中段（keepRecent 尾部**刻意不动**——模型正在引用）超过 8192 字符的工具结果剪成首 4096 + 尾 1024 + 省略标记（`PRUNE_MARKER`，提示模型要全文重调工具），只改正文不动 id/toolName（配对不断）；剪完重估、够了就完全不折叠。**必须变小**：折叠后估算不降反升就放弃折叠退回剪枝版（小中段的摘要头开销会得不偿失，溢出恢复还会拿着更大的栈白撞 400）。
  - `forceCompact(messages, modelId)`：CONTEXT_OVERFLOW 恢复通道专用，跳过阈值判断做剪枝 + 折叠；返回原实例 = 压不动（调用方据此放弃重试）。
- **步数预算与批量原语（改文件类工具前必读，dev-board#419 / #466）**：预算按 **LLM 轮数**计，不是按工具调用数——
  一轮里发 N 个工具调用只花 1 步（原生分支与 XML 兜底分支都是执行完本轮全部调用才 `runLoop(depth+1)`）。
  所以「一次要改/搬很多个对象」的任务，成败取决于**有没有一个批量原语**、以及**有没有在末位逼模型用它**：
  弱模型（Kimi 实证）一轮只发一个调用，十几个对象就把 30 步用光，任务干到一半 `bubble_end reason=max_depth` 暂停。
  今天有两个：`office_replace_batch`（Word 面多处替换，#419）与 `move_files_batch`（项目文件树批量移动，#466）。
  两者的形状必须一致，新增同类原语照抄：**≤50 条 / 形状校验全部前置 / 逐条回报 `moved: N` + FAILED 段 /
  明说「只重试 FAILED、绝不整批重发」**（整批重发会把已成功的做第二遍）/ `@ToolMeta(refreshFiles = true)` 每次调用只刷一次。
  **`move_files_batch` 的索引契约**：`dbPathIndex` 一次建、**每成功一项后重建**——批内先建的目标文件夹、改过的路径
  必须对后续条目可见，拿旧索引接着走会静默解析到过时位置。缺失的目标文件夹由 `ensureFolderPath` 自动补建，
  所以「先 create_folder 再逐个 move」那条链整条不需要。`move_file` 与 `move_files_batch` 共用私有 `moveOnePath`，
  两个入口对同一件事的拒绝理由不能有出入。**批量不是原子的**：物理文件已搬走的回滚不了（`delete_file` 停用、
  移动也没有回收站），所以单条失败只记账不掀翻整批，成功清单逐条写明目的地供用户核对。
  **刻意不抬 MAX_LOOP_DEPTH**：#422 的 `min(30+块数,120)` 是有状态源（`OfficePassStateStore.totalChunks`）兜底的，
  文件整理没有等价状态源，抬平会让所有失控轮次的最坏烧钱翻倍，而暂停本身正是成本闸。
- **轮数提醒与撤销打转（gap 分析 R5 / P4，2026-11-11）**：`RunBudget`（挂 `RunGuard.budget`）。**只提醒，从不暂停**——所有者决定：律师要的是结果，停止、挂起、改方向由用户自己随时做，按数字自动暂停、让用户点「继续」只会打扰。**不要再加硬轮数上限或撤销次数暂停**（#1466 初版有过，按此决定撤掉）。
  - 原生与 XML 两条工具循环里每个调用 `noteCall`，**整批执行完**才 `endRound`——一批 N 个调用只算 1 轮；返回提醒时挂整栈末位（`runBudgetNudge`，LangText 中英）。
  - 常量：`SOFT_NUDGE_ROUND=15`（一次性「批量推进，或用 <final> 说明已完成什么、卡在哪」）；`UNDO_NUDGES_AT=[3,6]`（`doc_undo`/`doc_redo` 累计次数，各提醒一次，一批里跨过两档只提醒一次）。`office_pass_step` 所在轮不计数。
  - 依据：r083 cn 矩阵 345 个有效运行轮数中位 2、P95 8、P99 14，通过的最多 14 轮；超过 14 轮的只有 g02 的 16/29/42 轮且全部失败。通过的运行 `doc_undo` 最多 3 次，失败的打转运行 7、12 次。
  - 系统提示 `Step Budget & Anti-Flailing` 段**不许承诺暂停或写轮数上限**（旧文「约 30 步预算，超出会被系统暂停」代码里早已不存在），只说「轮数拖长 / 反复撤销时系统会提醒」；`RunBudgetTest.systemPromptDoesNotPromiseAPause` 守着中英两份。护栏：`RunBudgetTest`、`AgentOrchestratorRunBudgetTest`、回放 `cases-run-budget.json`（XML + 原生撤销循环，断言第 3、6 次提醒且 finished）。
- **法源不可用收口（gap P8，2026-11-11）**：`LawSourceDownPolicy`（挂 `RunGuard.lawSource`）。起因：法宝回 `[pkulaw_unavailable]` 后 deepseek 连续 8–10 轮 search_web/browse_url，一次编造民法典第1082条原文并声称「已全部核实」。
  - **明确条文首源（dev-board#1734）**：原生/XML 共用 `dispatchTool` 准入。当前用户消息完整匹配单个已知内地法规及条号的直接查询（复用 `LawCitation`/`LawAliases`，窄的询问前后缀）且 `get_law_article` 在本轮实际 `roundOffered` 内时，法条工具成功返回之前的 `search_web`/`browse_url` 不执行、不消耗替代查询额度，只回纠正提示；非法 JSON、缺参及权限错误不能解除准入。明确 `[pkulaw_unavailable]` 仍进入既有两次网页回退。工具未下发时保留原有行为；不恢复 ASK/Skill/账户限制的工具。准入还检查已装配的 USER 消息：历史明确「不用法宝 / 只查官网 / 无需检索」等来源限制保守否决硬首源，不猜测撤回；助手、工具与文档系统上下文不能提供授权。已有普通问答不取消首源要求。历史摘要或会话行数表明旧消息已缺失时不强制，避免把丢失约束当作允许；复用原有 count 与已载入消息，不额外读取历史全文。正式接纳插话后取消基于旧 `guard.userMessage` 的首源硬门槛，既有法源失败态及两次网页预算不重置。明确网页/不检索指令、引文/文档、境外法域、历史版本、多条或复杂任务不匹配，继续由模型及已有权限控制处理。新护栏不保证模型必定采纳提示，也不自动发起付费请求。回归：`LegalArticleFirstReplayEvalTest`（原生/XML、真实参数校验、历史来源限制/普通多轮/摘要与截断、不可用、ASK、失败后的两次回退）与 `LawSourceDownPolicyTest`。
  - **进入条件**：`dispatchTool` 里任何工具输出含 `LegalTools.VENDOR_UNAVAILABLE_MARKER`（只进不出；不依赖 Harness 诊断是否接线）。起跑时法宝就没下发（未连账户）不算——那时没有标记，也不封网页，免得误伤非法规查询。
  - **替代查询封顶**：之后 `search_web` + `browse_url` 合计最多执行 `MAX_WEB_LOOKUPS_AFTER_DOWN=2` 次（一次搜索定位 + 一次打开原文；t09 要求整轮 ≤6 轮）。在 `dispatchTool` 入口拦（原生/XML 共用，第三个出口，同样 `noteToolResult`），超额的不执行，回一条**非 Error** 说明（按已有资料作答、未核实标注），不触发失败纠正与 Harness；放行的两次结果尾部附「替代查询 n/2，网页非权威，须标未核实」；用满那次起把 `search_web`/`browse_url` 并进 `RunGuard.unusableTools`（与法宝整体下线同一机制，下一轮生效）——t09 实测只回拒绝说明时 deepseek 仍会再要 1–2 次、超出 6 轮。封顶对本轮全部网页查询生效，不区分是否查法条。
  - **收尾提醒**：3.5 无工具收尾点（原生/XML 共用，在「记住」硬保险之后），不可用态下回答引用法条（`LawSourceDownPolicy.citesStatute`：带法名的引用一律算；裸 `第N条` / `Article N` 只在回答不谈合同/协议时算——审合同汇报的「第三条」是合同条款，曾把整段汇报顶成补正说明）却没有未核实类标注、或自称「已核实/均已核实/verified」→ 已流出的正文并进执行日志，末位追加一次隐形提醒，模型只补一段简短 `<final>` 说明；每轮最多一次。判据是正则，不读语义：未提条文号的回答不管，提醒后模型仍不标也照收。
  - `LegalTools.vendorUnavailable` 文案与系统提示「法规检索」段同步写明 2 次上限与「可凭法律知识作答，但未取得权威原文的一律标未核实、不当原文引用、不声称已核实」。**别写成「不得凭记忆补写」**：s12 实测 deepseek 因此拒绝给出任何内容，违背「律师要结果」；危险的是冒充已核实，不是给出带标注的内容。自称已核实的判据排除「不得声称已核实」这类否定式（实测误触发过）；`LawSourceDownPolicyTest.vendorUnavailableToolTextStatesTheSameBudgetAsTheServerEnforces` 钉住文案与常量一致。
  - 不新增出站目的地（第二法源要在 `legal/PRIVACY.md` 声明，另行决定）。未覆盖：`run_python` 的 `default_api.search_web/browse_url` 不经 `dispatchTool`；子 Agent 的工具调用不共享本轮 guard。
  - 护栏：`LawSourceDownPolicyTest`、回放 `cases-law-source-down.json`（XML + 原生：4 次网页查询只分发 2 次、自称已核实的回答被补一轮「未核实」说明）、`LegalVendorFailureReplayEvalTest.webLookupToolsAreWithdrawnOnceTheSourceDownBudgetIsSpent`（下线前确有下发，防空断言）。真实矩阵：tasks-10 `t09-citations-source-down`、gate-35 `s12-civil-code-1082`。
- **企业数据问答与数字收口（dev-board#1922，2026-12-02）**：`EnterpriseFiguresPolicy`（挂 `RunGuard.figures`）+ 工具 `qichacha_equity_penetration`（`EnterpriseDataTools`，计算在 `tools/EquityPenetration`）+ `calculate`（`CalculatorTools`，算术在 `tools/Arithmetic`）。起因：qwen3.8-max 答股权穿透题先 search_web（企查查没被关键词放回）、只查控股股东一支就断言 0%、两处乘法各错 10 倍。
  - 路由：`enterprise-data` 关键词补了「股权 / 持股 / 穿透 / 间接持有 / 控股 / 实际控制人…」，新类目 `math`（只有 `calculate`，关键词「计算 / 乘以 / 估值 / 验算…」；dev-board#2534 补了表决门槛一组「表决权 / 表决门槛 / 三分之二 / 过半数…」，基底提示词「回复写法」加了「数字结论要算出来、逐个情形列合计」一条，回归 `VoteThresholdGuidanceTest`，不在任何文档类型的隐藏表里）。`dispatchTool` 准入：企业信息类问题、企查查工具在 `roundOffered`、本轮还没用过企查查/tushare 时，第一次 search_web/browse_url 不执行，回「先用企查查」，只拦一次。
  - 穿透工具：从目标公司向上逐层查全部股东（自然人到底；企查查 StockType 含「自然人」或 KeyNo 以 p 开头），沿路径乘、命中持有人的路径相加，记账未穿透部分（查询失败、无股东数据、层数 5 / 查询 40 家上限、循环截断、比例合计不足 100%）得覆盖率；比例缺失时覆盖率记为无法量化。报告首行 `[equity_coverage_complete|incomplete]`。覆盖不全时结论句写「至少 X%（下限）」或「无法确定」，绝不写 0%。同一公司只查一次（按次计费）；网关错误中止整次穿透。读 `ai.tools.enterprise-demo-fixtures` 演示桩（评测用它）。
  - 收尾点 3.55（原生与 XML 共用，3.5 法源提醒之后）：`Arithmetic.findTenfoldSlips` 重算回答里的平铺算式，只报**差十倍**的笔误；或股权问题在没有完整穿透时答了「0% / 未持有」且没交代覆盖范围 → 隐形提醒一轮；更正轮仍算错 → 3.7 把「请核对算式：…」附在回答末尾。每轮各一次。**算式部分的规矩（dev-board#2625）：宁可漏报，不许把对的金额「更正」掉。** 旧复核把连等式 `A×b×c = A×b'×c = R` 拆错，让模型把对的 12,000「更正」成 24,000，0.98.0 整个关掉。现在 `findMismatches` 只核能整句读全的单行算式：清一色连乘（末尾可除一次）或同单位连加，连等式整条一起认；同一句里算式前只有文字标签、后面只有标点或认得的单位，上下行不接着算，附近没有 LaTeX，否则不说话；超长行跳过、约 250 ms 截止、自身异常返回空。差两倍、差两成总能有没写进算式的正当来由（人数、季度、折扣、已付），所以提醒只用差十倍的，附近另有 10 / 10% / 「十」也不报。**别往里加认更多写法的特例**：误报表 `ArithmeticRecheckTableTest`、对的合同与费用文字 `ArithmeticRightSumsTest`，再出误报先加样本；一时修不好就把 `EnterpriseFiguresPolicy.ARITHMETIC_RECHECK_ENABLED` 关掉。
  - 未覆盖：标题与正文数字不一致但都没写成算式的情况；没写算式的裸结论数字；子 Agent 不共享本轮 guard。
  - 回归：`EquityPenetrationTest`、`ArithmeticTest`、`ArithmeticRecheckTableTest`、`ArithmeticRightSumsTest`、`EnterpriseFiguresPolicyTest`；真实模型 `scripts/eval/sentences/equity-penetration.json`（虚构工商数据 `scripts/eval/fixtures/qichacha/`）。
- **系统写后核对（gap P5，2026-11-11）**：`PostWriteCheck`（挂 `RunGuard.writeCheck`）+ 纯函数 `review/PostWriteAudit`。**干净时对用户完全不可见**（不发 SSE、不加卡片、不改正文）——所有者原则：核对只在发现真问题时才露面，而且是由模型去修或如实说明，不是弹给用户。
  - 触发：本轮成功的**正文写入**（`TEXT_WRITES`：find_replace / replace_selection / insert_at_cursor / modify_paragraph / insert_under_heading / replace_at_anchor / delete_selection / undo / redo / revisions；格式、批注不算）≥ 2 次，或有一次结构性写入（`newParagraph=true` 或正文含换行的插入、insert_under_heading、delete_selection、清空段落），且最后一次写入之后模型没自己调过 `doc_get_document_text / doc_get_paragraph / doc_get_clauses / doc_audit_structure`。单处修改仍靠回执 `paragraphAfterEdit`。
  - 做法：`dispatchTool` 在本轮**第一次正文写入之前**用既有 `get_document_text`（`DocumentAuditTools.readParagraphs`，与 doc_audit_structure 同一份分页读取，≤8 页）读底稿；收尾点 3.6（「记住」硬保险与 P8 法源提醒 3.5 之后、`4. Default` 之前，原生与 XML 共用）再读一遍，LCS 比对出改动段落 ±2 段，只查三项：编号断裂（`ContractStructureAudit` 的编号检查，**只报改前没有的发现**）、新建的空段落/只有编号的空标题、新出现的整段重复或同段内重复句。有问题就把一条 `[系统提醒]`（LangText 中英，段号 0 基 + 摘录 + 说明，「不要改用户没要求改的内容」）挂末位续跑一轮，**每轮最多一次**；收尾前已流出的正文并入执行日志。
  - **为什么必须比底稿**：真实合同里本来就有跳号、空行间距、重复套话；拿改后全文直接查会把老问题当成本轮造成的，模型去「顺手修」就是越权改稿。仓库真实夹具实测过的误报都已收掉并写进测试：同一条但书加进两个（哪怕相邻）条款是正常起草（句子重复只在同一段里比）；「第一条」单独成段、正文另起一段是常见版式（只有编号的段落后面紧跟下一条或到文末才算空标题）；文档本来用空行隔条款时只报连出两个空行。
  - 静默放行（日志 `[PostWriteVerify] conv=… result=unavailable|skipped`）：底稿或回读读不到/超过 8 页、本轮中途换了文档（`activeFileId` 变了）。两次读取都走 `EditorBridgeService.executeEditorCommand(action, params, timeoutSeconds)`，上限 `PostWriteCheck.READ_TIMEOUT_SECONDS=15` 秒（不是读取类默认的 120 秒）：11-11 矩阵里一次编辑器页面已关，回读干等 120 秒，回答早流完了本轮却迟迟不收尾。日志 `result=clean|issues` 供 model-matrix 统计「≥2 次写入且核对过」。
  - **条款编号的用户提示（Q26，2026-11-25）**：上面那条隐形提醒只在模型正常收尾时跑；用户中途点停止、或模型收到提醒后没修好，编号错（实录：AI 插进第二个「第十三条」，9 秒后用户停止）就悄悄留在合同里。`PostWriteCheck.numberingNotice()` 在两处收尾再查一次 `NUMBERING`：正常收尾点 3.65（3.6 之后）——仍有问题就 `sendTextDelta` 追加在回答末尾；`handleCancellation`——读全文只等 `CANCEL_NUMBERING_READ_SECONDS`（3 秒，用户在等停止确认），提示写进落库的本轮结尾和 `cancelled` 载荷的 `numberingNotice`（前端 `cancelledNumberingNotice` 接到气泡正文末尾）。**不自动改号**：改号也是改稿，由用户决定。只在本轮有结构性写入或收到过提醒时查；上次核对干净且之后没再写就不再读。写入文字里带「第X条」也算结构性写入（`CLAUSE_LABEL`）。测试：`PostWriteCheckTest`（Q26 六条）、`AgentOrchestratorUserPauseTest#stopAfterInsertingADuplicateClauseReportsTheNumbering`、`agent-run-control.test.mjs`。
  - Office/WPS：只认 LOWA 会话（`isLowaSession`）。任务窗格走 office_* 执行器，没有 `get_document_text`，doc_* 写入在那里本来就不下发，所以不会触发。
  - 代价：有正文写入的 LOWA 轮次多一次只读桥调用（底稿）；触发核对的再多一次。护栏：`PostWriteAuditTest`（20 份仓库 docx 夹具上 9 类正确修改零误报 + 各项检出）、`PostWriteCheckTest`、回放 `cases-post-write-verify.json`（干净多处修改不提醒 / 编号断裂提醒一次后修好且不二次核对 / 模型自己回读过不核对 / 单处修改不核对；`EvalCase.editorReads` 按序喂桥回包，`expect.promptNotContains`、`expect.editorReadCount`）。
- **StuckDetector**（先干预后熔断）：RunGuard 的单槽 lastCallSignature 换成 6 格滑动窗口，识别 A/A/A 与 **A/B/A/B 交替**（旧实现对交替完全无感，一路空转到步数预算耗尽）。首次检出只往 **messages 末位**追加 `[系统提醒]` UserMessage、工具照常执行；二次检出才拒绝执行并回喂 `Error:` 前缀的熔断反馈。末位是硬要求——只写 system prompt 的约束会被弱模型无视（PR#209 实证）。
- 截断 `<tool_code>`（有开无闭）不再静默正常收尾：回喂纠正提示重试，最多 2 轮（RunGuard.malformedToolRounds）。
- **工具执行期可取消**：两条工具循环（原生分支与 XML 兜底分支）都在**每个工具执行前**查一次 `isCancelled`，命中即 `handleCancellation` 并丢弃本轮剩余工具。此前只在 runLoop 入口与 onComplete 开头各查一次，于是「停止」在 `dispatch_subtask`（可跑 630 秒）或 AI PPT（十几分钟）中间完全不生效。已跑完的工具副作用不回滚（取消的固有语义）。**新增工具循环必须带这个检查点**。
- **取消真正生效（2026-09-22，计划 K4；审计 C-03 / D-01 / D-10）**——改造前「停止」只置一个布尔，真机实测点完还要跑 82 秒（`Cancelling conversation` 与 `Response completed` 相隔 82 秒），卡在桥调用上要等 180 秒。四道闸**缺一条停止就还是「按了要等」**：
  - **① 掐断在途 HTTP 请求**。`OpenRouterStreamingChatModel.generateTracked` 把 okhttp 的 `Call` 交回给调用方（`generate` 现在就是它的 void 包装，两条路一字不差）；编排器经包级可见的 `AgentOrchestrator.startGeneration` 按 `instanceof` 分派，把取消句柄存进 `RunGuard.inflightCanceller`，`setCancelled` 顺手 `cancel()`。**`trackInflight` 登记后必须再查一次取消标志**：「发请求」与「点停止」是两个线程，标志可能恰好落在这两步之间，不补这一下那次请求永远没人去掐。不可取消的通道（本地 Ollama、脚本模型、回放评测）返回 null，行为与改造前完全一致。**不掐断的代价不只是烧 token**：被放弃的 AsyncCall 会一直占着 okhttp Dispatcher 的请求槽位直到上游自己写完。
  - **② handler 层的取消闸**。`AgentStreamHandler.setCancellationCheck(BooleanSupplier)`（默认恒 false，不设闸的调用方行为不变），`onNext` / `onReasoning` / `onKeepAlive` 命中即 return。**光掐 HTTP 不够**：okhttp 的 cancel 不是瞬时的，在途那一段响应体已经在本机缓冲里，取消之后 onNext 还会被回调几次——不加这道闸它们会继续打进气泡、继续进断线恢复快照、继续往文档里流式写。
  - **③ okhttp cancel 抛的 IOException 不是故障**。编排器 `setOnError` 开头的 `guard.isCancelled()` 分支改走 `handleCancellation`（原来走 `handleStreamErrorTerminal`）——按错误处置会打 ERROR 状态点、发 error 事件、还可能白白切一次模型，用户看到的是「点了停止却报错了」。
  - **④ 编辑器桥上的等待立即释放**。`EditorBridgeService.cancelPendingActions(conversationId)` 把该会话所有 pending future `cancel(false)`，`executeEditorCommand` 多一条 `catch (CancellationException)`（**必须排在 `catch (Exception)` 之前**）返回 `cancelledResultJson()`。回执与 `TIMEOUT_RESULT_JSON` 同口径：带 `"error"` 键（让 `ToolResult.success()` 判成失败，否则面板打绿勾）+ `outcomeUnknown`（worker 打不断，内容可能已经写进去了，别让模型原样重发）。
  - **落库**：`handleCancellation` 现在带 `StringBuilder executionLog` 形参（四个调用点都在 runLoop 内，直接传实参），落 `logText + partialContent + "[已中断]"`（这个尾标记留给模型下一轮读历史用；前端 `parseAssistantHistory` 回灌时按 `HISTORY_INTERRUPT_TAIL` 把正文**最末尾**的中断标记摘出来改走 `stopNotice` 状态标签，复制/用到文档不带它，BUG-42；后端标记字面量改了要同步那张表，契约断言在 `chat-timeline-contract.test.mjs`），条件是**两者任一非空**——与 `finishWithError` 逐字对齐。**同源的 `handleStreamErrorTerminal` 一并补掉**：它原先给 `finishWithError` 硬传 null executionLog，于是「模型先调了几个工具、然后这一轮流式出错」的收尾同样把过程卡整段丢掉；现在它也带 `executionLog` 形参（六个调用点作用域里都有实参，**没有一个需要传 null**）。护栏 `AgentOrchestratorTerminalErrorPersistenceTest.streamErrorPersistsTheExecutionLogOfToolsAlreadyRun`——注意它的两条断言必须打在**同一行**落库内容上：整批工具跑完后那次增量保存会先写下过程卡，分别看两处都「有」是假绿。**真正会丢的是「取消落在工具批次中间」那一档**：整批跑完之后有一次增量保存会捎上执行日志，而逐个工具前的检查点直接 return，那次增量保存整段跳过——形态就是「AI 已经动过文件、用户点了停止、刷新后历史里什么都没有」。
  - **`/cancel` 的响应体多一个 `cancelled` 布尔**（`{"status":"ok","cancelled":true|false,...}`）。**不许改成 404**：没有活跃轮次不是错误，前端的错误分支会写成「未能确认后台停止」，那更吓人。
  - **前端 `abort()` 的顺序与改造前相反**：① 放弃发送中的 POST /chat → ② **就地解锁本地状态**（isStreaming / thinking 归零 / finalizeProcesses）→ ③ 发 cancel（10s 超时）→ ④ **不拆本地 SSE**，等后端的 `cancelled` 事件把文案落定（15s 兜底）。当初先拆流是为了「断网时停止键不失效」（dev-board#211），那件事现在由第 ② 步就地解决；拆流的代价是后端随后发出的 `cancelled` 事件永远到不了前端，于是「停止到底生效没有」前端永远不知道。后端每轮收尾本来就会关流、前端退避重连，留着这条流是轮次之间的常态。
  - **文案口径：收到 `cancelled` 事件之前一律只说「正在停止」**（`stopPending`）——供应商那头会不会继续计费我们承诺不了。终态四档：`stopConfirmed` 已停止生成 / `stopAlreadyFinished` 该轮次已经结束（`cancelled=false`）/ `stopRequested` 指令发了没等到确认（兜底超时）/ `stopUnconfirmed` 请求本身失败。**`noteStopConfirmed()` 要在 `cancelled` 事件的两条分支都调**（气泡指针为 null 的兜底分支也算），缺一条就会一直停在「正在停止」。响应体没有 `cancelled` 字段或读不出来时按「打中了」处理（旧后端兼容）。
  - 护栏：`AgentOrchestratorCancellationTest` / `AgentStreamHandlerCancellationTest` / `EditorBridgeCancelPendingTest` / `OpenRouterStreamingCancelTest` / `tests/project-home/agent-stream-abort.test.mjs`。
- **用户控制：暂停 / 停止摘要 / 撤销本次 AI 修改（2026-11-10）**——原则：AI 干活时不打扰用户，但用户随时能停、能暂停续跑、能撤销结果。
  - **暂停**：`POST /api/agent/pause/{cid}`（归属校验同 `/cancel`，回 `{"status":"ok","paused":bool}`，没有活跃轮次 paused=false、不回 404）→ `AgentOrchestrator.requestPause` 只置 `RunGuard.pauseRequested`。**唯一生效点是 `runLoop` 入口、取消检查之后**（与 `applyPendingSteering` 的「下一次模型调用之前」同一边界）：上一批工具全部跑完、结果入栈且已增量落库，绝不停在工具中间、不掐在途请求。收尾 `pauseForUser`：正文追加「已按你的要求暂停…」落库 → PAUSED → `bubble_end {"status":"paused","reason":"user_pause",...}`。**没有新状态**（复用 PAUSED），所以「四处」只动了 reason 的文案：前端 `continueHint` 认 `user_pause`（run_state 不带 reason，切回会话时 PAUSED 显示通用「任务已暂停」，不再猜成步数上限）、Office 任务窗格 `chatSession.js` 认 `user_pause`→`pausedByUser`。续跑 = 既有「继续执行」：`chat.continuePrompt` 命中 `ContextAssemblerService.isContinuationPrompt`，压缩掉的原指令会被原样补回，接着做同一个任务。前端 `useAgentStream.pause()` 点下即 `pausePending=true`（输入区上方「正在暂停，会在下一个安全步骤停下…」），任何终态事件/新一轮清零。护栏 `AgentOrchestratorUserPauseTest`（原生与 XML 两条工具循环各一条：批内第二个工具照常执行、模型只调一次）。
  - **停止摘要**：`cancelled` 事件载荷多 `documentEdited` / `documentEdits`（`RunGuard.noteToolResult` 里与 `documentEdited` 同一判据计数：成功的文档写入类工具调用次数，**是调用次数不是改动处数**——一次 replace_batch 算一次）。前端两条 cancelled 分支都 `noteStopConfirmed(payload)`，>0 时文案「已停止。已完成 N 次文档修改。」并给气泡标 `documentEdited`，撤销入口随之出现。
  - **撤销本次 AI 修改**：`GET /api/agent/undo/{cid}` → `{available, files:[{fileId,name}]}`；`POST` → 轮次在跑 409 `RUN_ACTIVE`、无快照 404 `NO_CHECKPOINT`、并发 409 `UNDO_IN_PROGRESS`、否则 200 `{status: ok|partial|failed, restored:[名], failures:[{fileId,name,error}]}`。实现是 `DocumentCheckpointService.restoreForUser`（与 `doc_restore_checkpoint` 同一条 prepare→写回→reload，用户发起所以不过模型确认闸；控制器线程上自己设/清 EditorBridge 的会话 ThreadLocal；全部成功后清快照防二次覆盖手改，部分失败保留以便重试）。控制器对 `DocumentCheckpointService` 用**字段注入**，构造器不动。前端入口只挂在**最后一条**、`documentEdited`、流已结束、且 GET 报 available 的助手气泡下（`utils/agentRunControl.js` + `ChatInterface.runUndo`），一步确认框列出文件并写明代价。**局限**：快照只覆盖本轮经编辑器工具改过的活跃文档（`dispatchTool` 对 MODIFIED 工具 `ensureCheckpoint(activeFileId)`），外加直接写文本文件字节的 `write_file(mode=overwrite)` / `text_find_replace` 的目标文件（`textEditTarget`，这两个工具不再顺带快照活跃文档，否则撤销会抹掉用户对没被改的那份的手改；写成功且快照建成时 `RunGuard.noteUndoableFileWrite` 置 `documentEdited`，dev-board#2087）；AI 新建、PDF/Office 窗格工具改的文件不在内；快照取自运行前最后保存的字节；内存登记、24h TTL、进程重启即失；新一轮（包括暂停后点「继续」）开始即被替换，所以撤销只针对最近一轮；恢复丢弃此后的手改与修订/批注；撤销进行中再发新消息没有互斥。护栏 `AiAgentControllerTest`（pause/undo 鉴权与形状）、`DocumentCheckpointServiceTest`（用户撤销三条）、`tests/project-home/agent-run-control.test.mjs`。
- **工具输出的面板展示上限按工具分档**（`AgentOrchestrator.toolOutputDisplayLimit`）：默认 4000 字符，`RESULT_HEAVY_TOOLS`（dispatch_subtask / extract_file_text / pdf_inspect）16000。理由：这三个的输出本身就是要给用户核验的成果，且 dispatch_subtask 是 JSON——截断后前端结构化子任务卡直接解析失败退回裸文本。只影响 SSE 载荷大小，**不进上下文、不影响 token 与计费**（executionLog 落库存的一直是全文）。前端截断提示按 `...(截断)` 后缀判定，文案里不要写死字数。
- `ToolResult.success()` 除 "Error" 前缀外还识别 `{"error"...}` JSON 形态（编辑器桥超时曾被判 SUCCESS 致绿勾空转 30 步）；工具参数 JSON 解析失败返回可行动错误回喂模型，不再静默空参硬跑。
- connect 端点：run_state=RUNNING 时**无条件**发 state_recovery（哪怕快照为空）——前端靠它重建气泡指针，否则终态事件被守卫吞掉、isStreaming 永久锁死。载荷由 `AgentOrchestrator.getRecoveryPayload(cid, force)` 给出（旧的 `getRecoverySnapshot` 已删），形状见下文「思考记录的持久化与断线恢复」。
- 前端 `useAgentStream`：心跳 45s 无字节判死 + 指数退避自动重连（1s→30s 封顶）+ online/visibilitychange 钩子（模块级单例，防页面栈多实例重复订阅）；bubble_end/error/cancelled 在气泡指针为 null 时也解锁 isStreaming；sendMessage 防重入有 toast 提示。**后端每轮收尾主动关流不是断线**（v0.49.0 BUG-16）：`roundSettled` 在收到 bubble_end/error/cancelled（或重连拿到非 RUNNING 的 run_state）时置位、新一轮开始时清掉；置位期间 `scheduleReconnect` 照常补连但不把 `linkStatus` 置 reconnecting——否则每轮结束后一回前台（visibilitychange/online 恢复钩子）就闪「连接已断开，AI 仍在后台运行」。主分支的 error 也要清 isStreaming（它同样是终态），漏掉就会在关流时走「流式中意外断开」的重连。护栏 `agent-stream-round-end-link.test.mjs`（整段跑真 composable）。
- **快照续流之后只来非 RUNNING 的 run_state**（dev-board#481）：重连落在「停机等回答」前后时，state_recovery 把含 `<question>` 的快照重放进气泡并置流式，随后只有 `run_state AWAITING_INPUT`（或 FINISHED 等），bubble_end 随旧连接丢了。改动前这条气泡永远 `isStreaming=true`，`QuestionCard` 的 `actionable` 为假——选项点不动、像「折叠了打不开」，直到用户另发一句。现在 `run_state` 非 RUNNING 时只给本次连接里 `state_recovery` 拉起的那条气泡（`recoveredBubble`）收尾（与 bubble_end 同一套：冲缓冲、思考卡归位、过程卡收敛、解锁输入）；新一轮首 token 前连上来的 run_state 不碰新气泡。护栏 `tests/project-home/question-stream.test.mjs`。
- 线程池：`config/AsyncExecutorConfig.java` 显式 taskExecutor(16/32/队列200) + memoryExecutor(2/4)——MemoryPipelineService 的同步 LLM 调用已隔离，别再挂回 taskExecutor。
- 进程重启续跑（二期）：run 状态持久化 + 启动回收，见上文 AgentRunStateService / AgentRunRecoveryService。只有 RUNNING 跨重启复活（回收成 INTERRUPTED），FINISHED/ERROR/CANCELLED 仍是进程内状态，避免僵尸状态。

**轮次隔离：runId / RunGuard（2026-09-09，dev-board#533；审计「留给维护者拍板」第 2、4 条的落地）**
- **2026-09-22 复核更新：生产路径上 `POST /api/agent/chat` 已不直接开新轮，先落 inbox 再串行化**——`AiAgentController.chat` 只 `agentInboxService.submit` 后调 `AgentOrchestrator.acceptInboxSubmission`，后者 `synchronized (inbox.conversationLock(...))` 里先查 `activeRuns.get(conversationId)`，**有活跃轮次就原样返回那个 runId、不 `beginRun`**（新提交留在 inbox 里 PENDING，等当前轮次 `endRun` 时 `drainNext` 才被取出续跑）。下面这条 RunGuard 机制仍然真实存在、仍然是唯一状态持有者，但它防的是 inbox 串行化之外的入口（各测试与 `EvalHarness` 直接调 `AgentOrchestrator.handleUserMessage`——这个方法**不查 `activeRuns`**、无条件 `beginRun`，只有测试直调，生产控制器从不调它）与理论上的竞态窗口，不是「生产路径上同一会话真的会产生两个并发轮次」。
- **一次 `POST /api/agent/chat` = 一个轮次 = 一个 runId**（`AgentOrchestrator.beginRun` 现签 UUID，进程内唯一、不入库、不上 SSE）。`AgentOrchestrator.RunGuard` 现在持有本轮的**全部**状态：conversationId、runId、SSE 连接代次、取消标志（AtomicBoolean）、流式缓冲（同步的 StringBuilder）、本轮 ASSISTANT 行 id，外加原有的 StuckDetector / triedModels / llmRetries / malformedToolRounds / overflowCompactions / activeFileId。**改造前这四样都是 `conversationId -> 单槽` 的 map**，同一会话两个并发轮次（双击发送 / 两个标签页 / 客户端重试 / 手机端镜像同一会话）必然互相踩：后起一轮把行 id 槽清掉，先起那一轮收尾时拿到**别人的行 id** 去 update（两轮合并成一行、一轮的正文永久消失）；后起一轮开头无条件 `cancelledConversations.remove(cid)`，把上一轮尚未生效的取消标志擦掉（用户点了停止，旧轮次一路跑到底继续烧 token、继续改文档）。
- **`activeRuns`（conversationId → 当前轮次的 RunGuard）是唯一的解析入口**：`POST /cancel/{cid}` → `setCancelled` 解析出当前活跃 runId 再置位；`/connect/{cid}` 的断线恢复载荷 `getRecoveryPayload` 同样按它解析。**没有活跃轮次时 cancel 是 no-op**——这是刻意的语义改变：会话级的粘性取消标志正是要消灭的缺陷（它会误杀「停止后立刻再发」的新一轮）；`setCancelled` 因此返回 boolean 并经 `/cancel` 的 `cancelled` 字段下发，前端据此区分「正在停止」与「该轮次已经结束」（见下文「取消真正生效」）。前端 `useAgentStream.abort()` **先就地解锁本地状态、再 `await` POST /cancel，全程不拆本地 SSE**，用户随后手动发的新消息必然排在后面，顺序天然正确。**轮次登记同步发生在控制器线程上**（2026-09-09 补齐）：`handleUserMessage` 不再整体挂 `@Async`——`beginRun` 在返回给控制器之前完成，之后才把循环本体提交给 `taskExecutor`（线程池经 `setTurnExecutor` 方法注入，**刻意不进构造器**：本类构造器由 `@RequiredArgsConstructor` 生成，加字段就要同步改 EvalHarness 与九个编排器测试；字段为空时就地同步执行，正是各单测与回放评测里 `new AgentOrchestrator(...)` 的既有行为）。此前「chat 已返回 200、池线程还没执行 beginRun」那个空窗里发来的 cancel 会**整个落空**（云端 taskExecutor 打满时窗口会放大到秒级），用户点了停止却眼看着它继续写文档、继续烧 token；现在窗口不存在——起跑后第一件事就是 `runLoop` 顶部的取消检查，模型一次都不会被调用。提交被有界队列的 AbortPolicy 拒绝时先 `endRun` 撤销登记再把异常原样抛回控制器，不留「有活跃轮次但什么都没跑」的幽灵。
- **被取代的旧轮次继续跑完，但对会话级状态全程静默**（`isCurrentRun` 判据 = `activeRuns.get(cid) == guard`）：run_state 状态点（`markRunState`）、`bubble_end` / `cancelled` / `error` / `doc_stream_end` / `text_delta` / `skill_update`（`sendRunEvent`）、`closeSse`、`officePassStateStore.clear` 一律跳过。不这样的话旧轮次的一个 `bubble_end` 就能把新轮次的气泡当场结束掉，一次 `mark(FINISHED)` 就能把新轮次的 RUNNING 盖成终态。**它自己的东西照写**：消息行、执行日志、重试预算——所以两轮的回复在历史里各自完整，这正是回归用例断言的东西。刻意不强杀旧轮次：工具副作用（已写进文档、已发出的请求）回滚不了，跑完不比半路掐更危险。
- **`SkillRouter` 的登记簿改按 runId 索引**（`activeByRun`，原 `activeByConversation`）：`activateForTurn(conversationId, runId, …)`（conversationId 只用于埋点归属）、`activeSkills(runId)` / `activeSkill(runId)` / `visibleTools(runId, …)`、新增 `clearRun(runId)` 由编排器在每条终态路径上调。本类不再持有任何 conversationId 级的可变状态。`ContextAssemblerService.assemble` 因此多了一个 **`runId` 形参（第 2 位）**——prompt 注入与工具白名单必须读同一轮的生效集合，这条「同源」契约在并发下只有按 runId 才成立。
- **流式增量也过轮次闸**（2026-09-09 补齐）：`AgentStreamHandler` 构造器多了第 8 个参数 `BooleanSupplier currentRunGate`，编排器传 `() -> isCurrentRun(guard)`。本类所有会话级 SSE 出口收进私有的 `sendSse`（`text_delta` / `reasoning_delta` / `bubble_start` / `artifact` / `token_usage`，以及无编排器回调时的 `bubble_end` 与 `error`+close），闸关就静默丢弃；`runLoop` 里 `setOnEditorStream` 的回调体整体加了 `isCurrentRun(guard)` 前置判断（`doc_stream_data` 与 `noteStreamContent` 都按 conversationId 寻址，是会话级的）。**闸只管往 emitter 上发什么**：本轮的内容累积、看门狗、终态幂等、`onToken` / `onEditorStream` / `onComplete` / `onError` 回调一概不受影响——被取代的旧轮次照常跑到自己的终态、落自己的库，只是对 SSE 完全静默。七参构造器保留（恒开闸），给无轮次概念的调用方与三个既有 handler 单测用；**编排器必须走带闸的重载**。
- **对外契约零变化**：SSE 事件名与载荷、`/api/agent/chat` 与 `/api/agent/connect/{id}` 的请求响应形态一字未动，runId 不出现在任何载荷里；前端与 Office/WPS 插件不需要改。
- **仍然存在的已知局限（刻意没做）**：① 埋点 `TelemetryTurnTracker` 仍按 conversationId 记，被取代那一轮的 `ai.turn` 不会闭合；② 跨进程重启的 `AgentRunRecoveryService` 仍按 conversationId 回收（重启后进程内一个 RunGuard 都不剩，`agent_run_record` 每会话一行仍然正确，加 runId 列没有消费者）；③ 旧轮次收尾时仍会执行 `editorBridgeService.setStreamingMode(cid, false)`，把新轮次正在进行的编辑器流式写入模式一起关掉。**这里刻意没加闸**：流式模式是工具打开、收尾关闭的会话级开关，给旧轮次加闸只会换成「旧轮次开的流式模式永远不关」这种更难查的泄漏；正确修法是把流式模式本身做成轮次级状态，属 ai-doc-bridge 领域。

**前端消费**
- **活跃文档与拖拽入上下文（dev-board#779 K6/K8）**：`activeTab` prop 来自工作台的 `currentActiveTab`，**虚拟标签（浏览器 / AI 计划 artifact / 设置 / 广场详情 / 版本对比…）在那里就被挡掉了**，判据在 `pages/project-overview/activeTabContext.js`；ChatInterface 这一侧 `id: String(props.activeTab.id || props.activeTab.wpsFileId)` 照旧原样透传，不要在组件里再加一道形态判断（判据只有一个出处）。`activeContext` 仍只在 `!hasFiles && !hasImages` 时才带。拖进对话区的四种来源与落点在 sidebar-shell.md 的拖拽段；组件这边只暴露两个公开方法给宿主调：`addFile(file)` 与 `uploadLocalFilesAndAddContext(fileList)`（后者与上传对话框共用 `uploadFilesAndAttach`，字节没传上去的文件**不并入附件**那条老规矩照旧）。**桌面壳下两者都走 import-local**（dev-board#1034）：`localPathOf(file)` 经 `host.fs.getPathForFile` 取本机绝对路径（uni.chooseFile 在 H5 下给的就是原生 File，拿得到；只认绝对路径，preload 回落的 `file.path` 在 uni 里是 blob: URL），`importLocalFile` 返回的 `data` 行直接挂附件；拿不到路径（纯浏览器）才走 createFile + `uploadFileContent`。粘贴图片没有磁盘文件，仍走 blob 上传。`/api/files/{x}/...` 一律传数字 `id`（dev-board#1035）。
- **把项目文件挂进上下文的四个入口（dev-board#794 K15）**：文件树拖拽、文件树右键「加入 AI 对话」、输入框 `@` 引用选择器、「+」对话框的「从项目选择」页签。**四者的检索排序、文件夹 10 文件上限、系统文件夹剔除只有一份判据**：`frontend/src/utils/aiContextFiles.js`（`matchProjectFiles` 前缀命中先于包含命中 / `countDescendantFiles` + `AI_CONTEXT_FOLDER_FILE_LIMIT` / `excludeSystemFolders` / `dirLabelOf`）。Cmd+P 快速打开（`QuickOpenPanel.vue`）也改成读这一份——原先那是第二份实现。
  - **`@` 选择器是独立组件 `components/AgentMessage/MentionPicker.vue`**，纯展示 + 过滤：清单由 ChatInterface 加载（`allProjectFiles` → `mentionCandidates`，与「从项目选择」页签同一份）按 props 传入，选中只 `emit('select')`。**行点击必须走 `@mousedown.prevent` 而不是 `@tap`**：点一下先 blur 掉 contenteditable 的话，记着 `@查询` 在哪的那个 Range 就没了，标签会插到文档末尾、而用户打的 `@xxx` 原样留在正文里被当成提问发出去。
  - **触发判据在 `ChatInterface.detectMention()`**：光标前那段 `@xxx` 必须落在**同一个文本节点**里，且 `@` 前面是行首或空白（插完标签补的那个 `&nbsp;` 也算）。内联标签里画出来的那个 `@` 在 `contenteditable="false"` 的 span 里，光标进不去，不会自触发。命中时把 `{node, start, end}` 记进 `mentionAnchor`——**必须提前记**，理由同上条。选中时按这个 Range `deleteContents()` 再让既有的 `insertContextTagToInput` 往当前光标插标签，位置天然对上；锚点失效只退化成「标签追加到末尾」，绝不因为一次定位失败就把选中的文件丢掉。
  - 右键那条链是 `FileTree` 的 `add-to-ai` → `project-overview.onAddFileToAiContext` → **先 `resolveChatInterface()`**（AI 面板此刻可能根本没开，`$refs.chatInterface` 不在就等于点了没反应）→ 既有的 `addDraggedFileToAiContext`。
- **输入框键位（dev-board#795 K16）**：两个输入卡（空态 / 常态）都只有一个 keydown 绑定 `@keydown="handleInputKeydown"`，Enter 仍转交 `handleEnterKey`（isComposing 闩留在那里，别再加第二个 keydown 绑定）。
  - **Esc 只挂在输入框局部，永远不进 `config/commands`**：那条硬规则（`config/commands/ai.js:6`）说 Esc 一旦成为菜单加速键就会吞掉编辑器和所有输入框的 Esc。优先级：引用浮层开着 → 收浮层；流式中 → `handleAbort`；否则**两段式清草稿**（第一次只 toast「再按一次 Esc 清空草稿」并上 3 秒的闩，第二次才清）。清草稿会连内联标签一起清掉（`syncContextFilesWithInlineTags` 随之清空 `contextFiles`），**粘进来的图片刻意不动**——它们各自有 × 可摘。
  - **Cmd/Ctrl+Enter 的分支排在引用浮层之前**：浮层开着时按它，用户要的是发送而不是再选一个文件。这也是这条分支唯一与普通 Enter 不同的地方（普通 Enter 本来就发送），测它必须测这个形态，否则等于没测。
  - 上箭头翻历史：**只在输入框为空时起步**，之后只要草稿还等于刚回填的那条就继续往上，用户一改字就退出（`handleRichInput` 里重置 `historyRecall`）。到顶停住不绕回，下箭头翻过最新一条即清空草稿。取的是 `displayContent || content`（与回退回填输入框同口径）。
  - 发送 / 停止两颗键是真 `<button type="button">` + `@click`（不是 `@tap`：`.attention-locator` / `.back-to-latest` 早有先例），CSS 里 `appearance:none` + `::after{border:0}` 打平 uni-h5 的默认样式。**刻意不绑原生 `disabled`**——只有图片或附件、正文为空时 `handleSubmit` 仍要能发，绑上去会把这条路堵死。三个下拉的选项加了 `role="option"` + `tabindex="0"` + Enter/空格（`onOptionKey`），容器 `role="listbox"`。
- **正文渲染与流式解析的四条性能红线（dev-board#750）**：后端每个模型 token 发一条 `text_delta`，所以「每 token 做一次」的东西都会被放大几千倍。
  ① **markdown-it 实例必须是模块级单例**（`frontend/src/utils/markdownRenderer.js`），**绝不能放进组件的 `data()`**：Vue 3 会把 `data()` 返回的对象整个 `reactive()`，解析过程中对 `md.options`/`md.block`/`md.inline`/`md.renderer` 的每次内部访问都要过 Proxy trap，而 render 跑在 computed getter 里还要登记依赖。实测（markdown-it 14 + @vue/reactivity，8450 字中文法律文书）：普通实例 0.545ms / 响应式实例 2.028ms / 在 computed 里 2.377ms，**慢 3.7~4.4 倍**；整条流累计 313ms → 1972ms。`PlainTextEditor` 用 `this._md`（挂实例 ctx，不进 data）是对的写法。
  ② **`MarkdownPreview` 的渲染按帧合并 + 分段增量**（分段是 dev-board#811 K31 加的）：首屏那一次在 `data()` 里同步渲染（静态预览/历史/计划卡挂载即有内容，不推迟首字），之后走 `scheduleRender()` 每帧至多一次；`requestAnimationFrame` 不存在时回落 `setTimeout(16)`，`beforeUnmount` 取消待执行的帧与定稿定时器。`renderFrame`/`sourceText` 的形状别乱改——护栏在 `frontend/tests/markdown-table/mdStreaming.test.mjs`（两条病灶各自还原都验证过会转红）。分段见下面「长会话的渲染开销」第 ③ 条。
  ③ **工具载荷的解转义必须是增量的**：`decodeProtocolTagsIncremental(chunk, carry)`（`agentTagProtocol.mjs`）
  只解这一段新到的、把「还可能长成完整转义标签」的尾巴留到下一次，闭合时（`</tool_code>` /
  `</tool_output>`）与 `flushRemainingBuffer` 各收一次。原先每个 delta 都对**整段已累加**的文本
  重跑一次全串正则，载荷含被中和标签时是 O(n²)。**尾巴的判据有两半，漏一半就会漏还原**：
  `&lt;/tool_out` 这种标签名被切断的，和 `&l` / `&lt` 这种**连 `&lt;` 本身都被切断**的
  （逐字符喂时就是后者，最容易漏）；另外孤立的 `&lt;` 后面永远不来 `>` 时要按 `MAX_CARRY` 放行，
  否则之后整段输出永久扣在缓冲区里。护栏在 `tests/tag-protocol/protocol.test.mjs`：
  **同一段文本按 1/2/3/5/7/13/64/9999 字符切都必须与整段一次解码逐字相同**。
  ④ **SSE 热路径（`useAgentStream` 的读取循环、`handleEvent`、`text_delta` 分支）不许加 `console.log`**：`vite.config.js` 没有 `drop_console`，这些日志会进生产包；DevTools 打开时每条几十到几百微秒 × 每 token 一次，还会把会话正文写进控制台。
- **长会话的渲染开销（dev-board#811 K31，审查 C-05 / C-10 / C-12 / F12）**：上面那四条管的是「每 token 做一次的事有多贵」，这一条管的是「每 token 要重建多大一棵树」。本机基线（200 轮会话 + 一条 3000 token 的回答，`frontend/tests/chat-presentation-ui/perf.mjs`）：**每 token 14.5ms、墙钟 44.6 秒、最坏一帧 92.2ms、13 个长任务共 826ms、喂进 markdown 解析器 2745 万字符**；改造后 **1.7ms / 5.2~6.4 秒 / 19.8ms / 0 个长任务 / 59 万字符**。成本归属是实测出来的，不要凭直觉改：`buildChatTurns` 单次只占 0.68ms，markdown 解析只占 0.065ms，**剩下约 13.8ms 全是 Vue 重建那 200 轮的用户气泡子树**（仅两颗 SVG 图标按钮就占 11.8ms——它们 `opacity:0`，hover 才看得见，等于每 token 为看不见的东西重建 400 个 SVG）。
  ① **`v-memo` 必须挂在 `v-for="turn in chatTurns"` 那个元素上**。挂到 `v-for` 里层的元素上是无效的：Vue 的 `v-memo` 缓存槽按 `_cache[n]` 取，不在 v-for 元素上时 200 个迭代**共用同一个槽**，每次都互相覆盖——实测这么写完全没有效果（14.5 → 13.8ms），而且不报错。依赖清单 = 这棵子树读到的每一个气泡字段（正文三件套 / timestamp / receiptState / submissionMode / wasPendingInbox / dbMessageId / clientRequestId / 三个数组的身份与长度 / `isStreaming` / `bubbles.length`），**漏一个就是「内容变了界面不动」且一声不吭**；助手那半边不进依赖——`RootBubble` 是子组件，有自己的响应式 effect，父层 memo 跳过不影响它自我重渲。语言切换是整页 reload（`i18n/index.js`），所以 `$t` 不进依赖。
  ② **`buildChatTurns(bubbles, { cache })` 与那条 `v-memo` 是一对，缺一边都等于没做**。`cache` 是 ChatInterface 里一个**普通对象**（`turnCache`，绝不能进响应式数据，它每次求值都要被写一遍），作用是让内容没变的轮次**返回上一次那个 turn 对象**——memo 的第一依赖就是它。判等在 `chatTurns.mjs` 的 `sameTurn`：**只比派生字段与成员清单，不比气泡正文**（正文变化由气泡代理自己驱动子组件重渲）。两个坑：没有清单的轮次要共用 `NO_TODOS` 常量（每次现造 `[]` 会让第一轮永远命中不了复用）；`turn.label` 按气泡走 `labelCache`（WeakMap，按 source 比对）。带 cache 的那一遍**不比不带的慢**（实测 0.636ms vs 0.704ms）。
  ③ **`MarkdownPreview` 分段渲染**：正文切成「已定稿前缀」与「还在长的尾巴」两段各自 `v-html`（`.markdown-stable` / `.markdown-tail`，两者 `display: contents` 以免切点处段落外边距不再合并）。前缀字符串不变 Vue 就不碰它的 DOM——**用户在已输出正文里选中的文字不再被下一个 token 清掉**，也不用重新解析。切点规则在 `frontend/src/utils/markdownStableSplit.js`：空行之后、不在 ``` / ~~~ 围栏内、且下一行明确是新顶层块（不缩进、不是 `>`、不是列表项——列表和引用能跨空行续，切进去会把一张清单变成两张）；正文短于 4000 字符不分段，前缀每次至少前进 2000 字符。挡不住的边角（尾巴里才出现的链接引用定义）由 400ms 的定稿校正兜底：整篇重渲一次，**与分段结果相同就一个字节都不写回**（写回会清掉用户刚选的字）。**挂载时内容就很长的静态消息不分段**（没有 DOM 要保住），分段只发生在「正文变长」这条路上。
  ④ **历史分页**：`GET /api/ai/history` 加了可选的 `limit` / `before`。**不带 `limit` 时原样返回整条会话的裸数组**——Office/WPS 任务窗格与旧桌面端都按裸数组解析，改成信封会当场打断它们；带了才回 `{messages, hasMore, nextBefore}`。游标按 **id** 不按 `createdAt`（同一轮里几条消息可能同毫秒，MySQL 还按秒截断，用时间戳当游标会永久丢条）。前端首屏取 60 条（`ChatInterface.HISTORY_PAGE_SIZE`，工作台 `loadHistoryChat` 传同一个值），`handleHistoryScroll` 在「离顶不到一屏」时补上一页并**把 scrollTop 加回长出来的那一截**（不补偿的话用户每翻一页就被弹到一段不相干的对话上）。`loadMessages` 两种形状都吃（数组 = 旧后端/夹具/整条会话）。
  ⑤ **`assemble` 那一侧只减列、不减行**：`ContextAssemblerService` 改走 `messageService.listHistoryForAssembly(conversationId)`（`ProjectAiMessageRepository.findHistoryForAssembly`，只投影 `role` + `content`，且不查附件）。**刻意不加行数上限**——`ContextCompressor` 的第二到第五层（去冗余 / 压工具结果 / 摘要旧消息 / 激进压缩）读的是整条历史，砍掉前面的行会静默改变摘要内容，等于让模型忘掉会话开头。审查 C-12 提的「投影掉 executionLog」不可执行：`ProjectAiMessage` 根本没有这一列，执行日志是拼进 `content` 的，而 `content` 正是要读的东西。
  ⑥ **虚拟化没做，是实测之后决定不做的**：200 轮夹具下首屏回灌 105~144ms、单次跳转 0.4~0.7ms、滚动跟随最坏一帧 18.5ms，离「首屏 1 秒 / 跳转 100ms」的拐点还差一个数量级。真正的瓶颈是每 token 的重建，已由 ①②③ 解决。`RootBubble` 的历史执行段默认折叠（`isExpanded` 初值 = `isActive`）也在替 DOM 规模兜底，别顺手改成默认展开。
  ⑦ 护栏：`tests/project-home/chat-turns-incremental.test.mjs`（turn 复用契约 + 两条源码级接线断言，防有人把 `v-memo` 或 `cache` 摘掉）、`tests/markdown-table/mdStreaming.test.mjs`（分段结果与整篇渲染逐字相同 / 围栏与松散列表不被切开 / 前缀不再重解析）、`tests/chat-presentation-ui/run.mjs`（200 轮 + 800 token 的宽松性能断言与「流式中选区不被清」）、`backend/.../ProjectAiMessageHistoryPageTest`（分页游标与投影）。**性能阈值刻意宽松**：这里拦的是整片回归，卡死具体毫秒只会换来一条间歇性红线。
- **对话按时间线分层（2026-09-15，dev-board#646，取代 #584 的固定活动面板）**：`ChatInterface` 仍用 `AgentMessage/chatTurns.mjs` 按 USER 分轮（`.conversation-turn` + `.message-row.user/.assistant`，保留原 bubbles 与全局索引），但思考/执行/任务/产物/正文**全部回到消息流里按发生顺序渲染**，顺序由 `AgentMessage/chatTimeline.mjs` 决定。`TurnActivityPanel.vue` / `TitleCard.vue` / `RootBubble` 的 `hideActivity` / 固定活动面板入口 / 28 个 `chat.activity*` 文案键（只留下 ChatInterface 还在用的 `activityBackToLatest`）**已整体删除**；「待回答/审批的常驻定位入口」以浮条形态补回（dev-board#663，见下条）。后台任务取消仍走输入区与 BackgroundTaskIndicator，不混用生命周期。
  - **待处理定位条（dev-board#663）**：长会话里反问卡/审批卡会被滚出视野，用户既看不见也回不去。`ChatInterface` 在 `.return-to-latest` 容器里（新增 `.locator-row` 横排，「回到最新」按钮拿到 `.back-to-latest` 类名）多渲一个 `.attention-locator` 按钮，点击 `navigateToMessage({index, target:'attention'})` 滚到卡片并给它挂 1.6s 的 `.chat-attention-flash`（样式在 **RootBubble 的 scoped style 里**——带 `data-chat-attention` 的两处都由该组件模板渲染，ChatInterface 的 scoped 选择器匹配不到）。三条契约：
    ① **判据只此一处**。`chatTurns.mjs` 导出的 `pendingAttention(turns)` 读 `buildChatTurns` 已经算好的 `attentionIndex` / 新增的 `attentionKind`（`'question'|'approval'`），**不许再写一份判定**——那条判定含 `isLatest && !isStreaming`，与 RootBubble 给卡片 `actionable` 的是同一条链，另起一份的表现是「定位条把用户送到一张点了没反应的卡上」。返回 `{index, kind, count}`，最早一条 + 计数；今天 `attentionIndex` 只在最新一轮设置，所以 count 恒为 1，聚合是给判定放宽留的（`attention-locator.test.mjs` 直接喂合成 turns 钉住这条）。
    ② **只在测量到不可见时出现**。`useChatReadingPosition` 新增 `isMessageOffscreen`（与 `navigateToMessage` 共用私有 `locate`，两者必须解析同一个元素，否则会「测量一张卡、滚到另一张」），**元素没渲染出来时返回 false**——「查不到」不是「不可见」的证据，返 true 会让每张刚到的卡都闪一下浮条。刷新时机是新增的第三个参数 `onViewportChange`（滚动、ResizeObserver、跳转后各调一次），写进一个 ref 而不是让 computed 直接读 DOM：computed 每次滚动都产生新对象会把整个 ChatInterface 模板拖进重渲染。
    ③ 文案键 `chat.attentionLocatorQuestion` / `chat.attentionLocatorApproval`（`{n}` 计数，两语成对）。
  - **钢琴键会话导航（dev-board#791 K12）**：`AgentMessage/ChatTurnRail.vue`，props `turns`（直接收
    `chatTurns`）+ `activeKey`，emits `jump({key, index})`。静息是消息区右缘一列 12px 刻度（每轮一格，
    `turn.status` 定色：running → `--awd-gold`、awaiting_input/awaiting_approval → `--awd-danger`、
    queued → `--awd-gold-line`、其余 → `--awd-text-3`；当前轮加长加粗换 `--awd-accent`，且当前/运行中/
    待处理这三格 `flex: 0 0 auto` 不参与压缩——200 轮时其余格被压到 2.7px，跟着压就糊成一条灰线），
    hover 或键盘聚焦展开 200px 浮层逐轮列出 `turn.label`。**轮数 ≤ 1 不渲染。** 四条契约：
    ① **数据零新造**：`turn.label` / `turn.status` 是 `buildChatTurns` 早就算好的两个字段（在这之前零消费），
      组件不重算任何一轮的状态——另起一份判定就会和定位条、RootBubble 的 `actionable` 链各说各话。
    ② **跳转必须转调 `navigateToMessage({index, target:'turn'})`**，不许自己 scrollTo（同定位条那条
      「跳转和『是否在屏』必须解析同一个元素」）。`index` 取那一轮**第一条用户消息**的全局下标
      （`turn.user.index`，历史里开头就是助手的老会话退到 `turn.assistants[0].index`），因为
      `navigateToMessage` 认的是 `[data-message-index]`。
    ③ **当前轮靠 IntersectionObserver，观察的是轮级元素**（`.conversation-turn` 新加的 `:data-turn-key`，
      几十到两百个），`root` 取 `.message-list`、`rootMargin: '-8% 0px 0px 0px'`，命中的里取 rect.top
      最小的那一轮 = 视口内最靠上的那一轮（顶边内缩 8% 是让只剩一条边挂在上沿的上一轮及时让位）。
      **不许改成 scroll 回调里逐轮量 `getBoundingClientRect`，也不许改成观察每条消息**——那正是长会话
      掉帧的两种写法。重挂 observer 的判据是 `turnSignature`（长度 + 首尾 key）而不是 `chatTurns` 本身：
      后者每个 token 都重算，跟着它重挂 200 个 observer 等于把这条纪律从另一头丢掉。
      回调里现读 rect 而不是用 entry 里那份快照：仍在屏的条目不会再来回调，存下来的坐标滚两下就过期。
    ④ 文案键 `chat.railLabel` / `chat.railTurnIndex` / `chat.railUntitled`（两语成对）。
      容器定位（`.message-area`）与 12px 列不覆盖滚动条的理由见 `sidebar-shell.md` 同名段。
    实测（`tests/chat-presentation-ui`，200 轮夹具 `window.loadManyTurns(200)`）：单次跳转 0.3–0.5ms，
    滚动跟随最坏一帧 17.5ms。
  - **两个函数就是全部契约**。`captureChatTimeline(bubble)` 只在 **useAgentStream 的解析器边界**调用（标签开/闭前后、尾部 flush、flushRemainingBuffer、artifact、plan_update、step、reasoning 增量、以及每次新建助手段），只往 `bubble.timeline` **追加**——记录时机放在渲染期就会让后到的正文跑到先发生的工具上面去。`visibleChatTimeline(bubble)` 派生渲染列表：相邻 process 条目并成一个 `execution` 组（RootBubble 渲成可折叠的 `.activity-summary` / `.activity-details`）、空 thinking 与空 plan 过滤掉、末尾按 `content.length` 补一条 `key:'tail'` 的正文条目（错误提示与编辑器状态行是绕过解析器直接追加到 `content` 的）。`isTimelineEntryActive` 只让「最后一条非 plan/title 条目」有活动态。
  - **text 条目存的是 `bubble.content` 的绝对下标（start/end），所以 `content` 只许 append、不许整段替换**。这是整套机制里唯一的隐式约束，违反它不报错、只是正文错位或整段消失。要清空必须**连 `timeline` 一起清**（`state_recovery` 那条路就是两者一起置空的，改那里时别只清一个）。`visibleChatTimeline` 对 `end > content.length` 做降级截断兜底，但那是兜底不是许可。
  - **兜底分支的判据必须是 `bubble.timeline?.length`**：没经过解析器的气泡（PPT 取消/开始那两条系统确认、更早的内存气泡）走兜底按字段拼一份时间线，而**空数组是 truthy**——写成 `bubble.timeline || [...]` 的话，刚建好还没收到 token 的气泡会渲染成空白。同理，**每一处新建助手段都必须先 `captureChatTimeline(next)` 再 push**（`sendMessage` / `bubble_start` / `input_applied` 续跑三处），漏掉的那一处表现是「插话续跑后首 token 之前什么都不显示」。
  - **围栏剥离与分片不变式**：`processTextStream` 现在每轮都把 `parserBuffer` 抽干到只剩半截标签，所以 ```` ``` ```` 的剥离**必须放过「结尾还可能长成完整围栏」的那截**（`PARTIAL_FENCE` = /`{1,3}[A-Za-z]*$/，与半截标签一样留在缓冲区里；流结束时由 `flushRemainingBuffer` 补剥）。不放过的话跨分片的围栏永远拼不起来，````xml```` 原样漏进正文——**同一段文本按不同分片得到不同正文**，而且不报错。历史回灌（`processTextStream(content, true)`）恒不剥离：历史正文里的代码块是真的。流式剥离也**只剥协议外壳**（裸 ```` ``` ```` 或 ````xml/html/markdown````），正文代码块（````json````、````js````……）连同收尾围栏原样保留，`fenceState.open` 跨分片记住「正处在正文代码块里」（BUG-17）。**带状态就必须单次处理**：每段文字只许过一遍剥离器，`fenceState.pending` 记 `parserBuffer` 结尾还没剥过的那截（PARTIAL_FENCE 扣下的半截围栏），`processTextStream` 只剥「pending + 新到的」、`flushRemainingBuffer` 只剥 pending；因半截 `<` 留在缓冲区的尾巴是剥过的，再剥一遍会把收尾 ```` ``` ```` 当成新开的代码块、后面整段渲染成代码且随分片变（复核实测）。护栏里的「代码块含 `<`」两条样本专测这个。护栏 `tests/project-home/chat-timeline-contract.test.mjs`（同一输入按 1/3/9999 分片必须逐字相同）。
  - **历史回灌把恢复出来的计划卡插进时间线时，判据必须与 `recoverPlanTodos` 同源**——两边各写一份正则时，失败的 `todo_write` 也会命中，而 `findLastIndex` 落空（-1）配上 `splice(planIndex + 1, ...)` 会把计划卡放到整条时间线**最前面**。单一判据是 `chatTurns.mjs` 导出的 `isPlanSnapshotCall(item)`。**计划卡的显示位置不看记录位置**：`visibleChatTimeline` 一律把 plan 提到本轮最前（仅让位于开头的 title）——实时流记录在首个 plan_update 处、历史回灌插在最后一次 todo_write 之后，按记录位置渲染时同一轮实时在中间、刷新后跑到最后。RootBubble 里计划在流式中且仍有 pending/in_progress 时默认展开、轮次结束收成「计划 · n/n」，但不拿 `is-working` 高亮（那属于正在执行的那一步）；plan 区块带 `.activity-entry--plan`，夹具点执行组要排除它。护栏 `root-bubble-step-group-toggle.test.mjs` 末两条。
  - 任务跨轮继承直到 todo_write 覆写，不能在 sendMessage 清空全局 planTodos；新 assistant bubble 复制当前快照。历史从成功的 JSON todo_write 参数恢复快照，无法解析的旧格式保留原执行记录，不猜造任务。历史/暂停清单的 in_progress 是最后记录状态，TodoProgressCard `live=false` 不显示动态执行文案或转圈。
  - `useChatReadingPosition` 观察实际消息内容高度（ResizeObserver），仅在 followLatest 时贴底。向上阅读/定位历史暂停跟随，点击“回到最新”恢复；禁止重新加 bubbles 全树 deep watcher。**「回到最新」与待处理定位钮住在 `.return-to-latest` 这条常驻 36px 留白带里（消息列表之下、输入区之上，有消息就在），不许再做成贴列表底边的浮层**（dev-board#870：浮层会压住过程卡/正文）；也不许改成「按钮出现才占高度」——列表高度一变会夹紧 scrollTop、触发 scroll 把 followLatest 打回 false，按钮来回闪。守卫是 `run.mjs` 的 `locatorOverlaps`（按钮与列表可视区内露出的行/过程卡不相交、320px 不撑出窗格，浅深两主题各截一张 `k870-back-to-latest-{light,dark}.png`）。导航仅滚动本聊天容器。 **「底部上移」不是读者上滚**（dev-board#2518）：一轮结束时输入区收起（停止、排队等按钮消失）、打开文件时建议条换成更矮的「当前文档」条，列表都会变高，能滚到的最大位置变小，浏览器把 scrollTop 压到新的底部；内容常常同时变高（卡片、回答下的按钮），所以只看 scrollHeight 变短认不出这是夹紧。若这次夹紧正好并进一个还没派发的 scroll 事件（贴底刚设过 scrollTop，同一帧内又有代码读了布局），这个事件会先于 ResizeObserver 到达，旧判据把它读成上滚，已在最新处却亮出「回到最新」，之后再没有事件把它改回来。现在 `handleMessageScroll` 的夹紧判据是「已在底部（distance≤1）且新的最大位置 scrollHeight−clientHeight 小于上次位置」，与输入时机无关；键盘、滚动条、Tab、scrollIntoView 照旧算离开底部。护栏 `tests/project-home/chat-follow-latest.test.mjs`（数字取自真实 ChatInterface 实测）。滚动锚定不是原因：`.message-list` 早已 `overflow-anchor: none`。
  - 历史 root thinking/final 在剥离 process 后全量提取，保留多段回复；嵌套 thinking 留在对应 process。此改动不重写 bubble_start 或服务端消息持久化边界。`input_applied` 切换 assistant 段前必须先 `flushRemainingBuffer()`，否则上一段无标签正文会被 resetParser 静默丢弃（question-stream.test.mjs 定向回归）。
  - 回归：`npm run test:project-home`（定位条判定在 `tests/project-home/attention-locator.test.mjs`，会话恢复在 `last-conversation.test.mjs`）、`npm run test:tag-protocol`、`npm run test:md-table`（代码块复制键改了 `renderMarkdown` 的签名）；浏览器真实 Vue 组件 + 合成历史/SSE 边界夹具：`node tests/chat-presentation-ui/run.mjs`（含定位条的出现/点击/高亮/消失一轮，插话的未读角标 → 引用行跳转 → 已送达 → 删除后两处都消失 → 菜单停止，以及四处复制、运行态工具名与秒数、本轮 token 一行、重新生成走回退通道）（Chrome 路径可用 CHROME_PATH 覆盖，截图落点用 `AWD_SHOTS=<目录>`；无需真实模型或业务数据）。该夹具**没有 uni 的模板编译器**，`@tap` 不会被映射成 click——点待处理区那几个动作、以及确认框的按钮要用 `dispatchEvent(new CustomEvent('tap'))`。**剪贴板在无头 Chrome 里读不回**（异步 API 恒 NotAllowedError，`execCommand('paste')` 也被拒），所以复制用例验的是「组件算出来交给平台的是哪段文字」+「平台确实收下了」，真机粘贴留给走查。
- `frontend/src/composables/useAgentStream.js`（1233 行）— SSE 核心：connectSSE（fetch+ReadableStream，非 EventSource）、sendMessage、abort、handleEvent（~:352 分派）、handleTag/processTextDelta（XML 标签驱动气泡组装）、handleStateRecovery。
- **输入区上方现在有三样东西**（都在两处输入卡片里各渲一份：空态 `centered-style` 与常态）：粘贴图缩略图块、**当前文档 chip**（`.active-doc-chip`）、**「模型看不了图」常驻提示**（`.input-images-note`，已从缩略图块里挪出来）。改其中任何一处都要两边一起改——漏一边的表现是「新会话里有、聊起来就没了」。
- `frontend/src/components/ChatInterface.vue` + `AgentMessage/`（RootBubble/ProcessCard/ThinkingCard/TodoProgressCard/WalkthroughCard/**QuestionCard**/**SubtaskResultCard** + `chatTimeline.mjs`/`chatTurns.mjs`）。
- **反问卡（`AgentMessage/QuestionCard.vue`）**：`<question>`/`<option>` 由 useAgentStream 解析成气泡上的 `question={text,options,answered}`，**反问正文不进 `bubble.content`**——卡片不接这个字段等于正文对用户不可见。`<option>` 只在 question 作用域内当标签（正文里的字面量 `<option>` 不造问题卡）。卡片挂在 RootBubble 的 main-content 之后，正文为空时只渲染选项（兼容正文仍在 content 的旧格式，防显示两遍）；可操作性沿用 `isLatest && !isStreaming && !answered` 那条链；问题卡**刻意挂在时间线循环之外**（`v-if="bubble.question"`），所以「只有 question、没有正文」的那一轮照样渲染得出来——原先靠 `RootBubble.isReady/hasContent` 把 question 算作可见产出的那条地雷已随 #646 消失，别再去找那两个计算属性。点选项 = `sendMessage({prompt: 选项原文})`，**不拼「我选择了 X」**（契约 D：选项本来就短、像用户自己打的）。**「已发送」闩 `sent` 在卡片重新变为可答（`actionable` 由假转真：回退那条回答、同一会话重新载入）时必须清掉**，只按 questionId/text 变化重置的话，同一问复用组件实例时选项看着能点、点了无反应（`chat-presentation-ui` 第二次答同一问即复现）。
- **用户消息的送达状态角标（dev-board#779 K7②）**：判据只有气泡上的 `receiptState`（pending|applied，由 `ensureInboxUserBubble` / receipt 回执写入）与 `submissionMode`（steer|queue），**不许另起一份状态机**。渲染在 `ChatInterface` 的 `.bubble-footer` 里一行 `.bubble-receipt`，pending 时整条 `.user-bubble` 再挂 `.is-unread`（降透明度 + 虚线边）。文案 `chat.receiptPendingSteer` / `receiptPendingQueued` / `receiptApplied`，两语成对。
  - **applied 只对「曾经排过队」的那条报「已送达」**，判据是气泡上的 `wasPendingInbox`（第一次见到 `state==='pending'` 时置位）。普通消息发出去就是 applied，每条下面都挂一行回执是噪音。
  - **这五个字段必须在 `createUserBubble` 里预声明**（`inboxMessageId` / `clientRequestId` / `receiptState` / `submissionMode` / `wasPendingInbox`）——运行时才挂上去的字段 Vue 3 追踪不到，角标会「第一次对、之后再也不变」（同 `createAssistantBubble` 里 `documentEdited` / `status` 的那条老规矩）。
  - 历史回灌出来的气泡没有这些字段，天然无角标；这是有意的，历史里不该再提「送达」。
- **待处理区与对话流的对账（dev-board#779 K7①）**：删掉一条待处理插话时，对话流里同 `inboxMessageId` 的用户气泡必须同时消失——此前删完气泡还在，用户看到的是「删了个寂寞」。实现是 `useAgentStream.pruneRemovedInboxBubbles()`：**凡是整表覆写 inbox 的地方一律走 `syncInboxSnapshot(snapshot)`**（state_recovery / `inbox_updated` / delete 的快照响应三处），别再直接调 `applyInboxSnapshot`，漏一处就是「另一个标签页删了条目，这边气泡还挂着」。
  - **判据成立的前提是后端 `AgentInboxService.snapshot()` 只过滤 DELETED**：applied 的条目仍留在 `items` 里（state='applied'），所以「气泡还标着 pending、id 却已不在快照里」等价于「它被删了」。后端哪天改成「applied 也从快照里摘掉」，这条对账就会在 apply 的瞬间误删气泡。
  - **只摘 `receiptState === 'pending'` 的**：已经 applied 的插话模型真读过，属于这段对话的事实历史，整理待处理区不该把它从记录里抹掉（长期原则 1）。
- **同一条插话在两处的分工（dev-board#779 K7③）**：**正文留在对话流，待处理区退成引用行**（`.agent-inbox-row.is-quote` 左侧竖线 + 单行省略号）并多一个 `chat.inboxInStream`「在对话中查看」入口，`@locate` → `ChatInterface.handleInboxLocate` → `navigateToMessage({index})` + 1.6s 的 `.chat-inbox-flash`。理由：这条被读取后待处理区就消失了，正文只放在那里等于一读即丢；而待处理区是操作台（编辑/排序/立即发送/删除）、就在输入框上方，越矮越好。哪些条目算「流里已有气泡」由 `inboxStreamIds` 告诉 `AgentInbox`（`stream-ids` prop），**AgentInbox 自己不去翻 bubbles**。
  - 闪的类名刻意不是 `chat-attention-flash`：那套样式在 RootBubble 的 scoped style 里，而跳转目标 `.message-row` 由 ChatInterface 渲染，scoped 选择器匹配不到。
- **刷新后回到上次那段对话（dev-board#779 K7④）**：键 `awd_last_conversation_<projectId>`，读写收在 `frontend/src/utils/lastConversation.js`（零依赖纯函数，两边都 import 它，**不许各写一份键名字面量**）。**写在 `ChatInterface`**（会话 id 归它所有——新会话是 `handleSubmit` 现造的，工作台那边的 `currentConversationId` 只在点历史时才更新），`watch(currentConversationId, …)` 且**刻意不加 `immediate`**：挂载那一刻它还是 null，立刻回写会把工作台正要读的记录当场抹掉，恢复永远不发生且毫无报错。**读在 `project-overview.vue` 的 `restoreLastConversation()`**，挂在 `toggleAiPanel` 打开那一支上——AI 面板默认收起、ChatInterface 懒挂载（第一次打开才挂，之后开关只切 v-show，BUG-20），onLoad 时它还不存在。
  - 三条闸缺一不可：① `restoredLastConversation` 每个页面实例只试一次（关掉面板再打开不再恢复）；② 会话必须还在 `chatHistoryList` 里（已删除/换账号/脏值静默放弃）；③ 等待期间 `currentConversationId` 已经有值就让开，绝不覆盖正在进行的会话。全程不弹提示。
  - **三条「已经指定了要开哪一条」的入口必须先把闸关掉**（`onLoad` 的 `query.conversationId`、`openConversationInPanel`、`resolveChatInterface`），否则两条路会同时调 `loadHistoryChat`。
  - 点「新对话」把 `currentConversationId` 置空，watcher 随即清除记录——刷新后再把旧会话拽回来是违背用户刚表达的意图。
- **菜单「停止当前任务」（dev-board#779 K5）**：`ChatInterface.menuStop` 先 `await handleAbort()`（`isStreaming` 时）再逐个取消 `runningTasks`，返回「AI 轮次算 1 + 后台任务数」。**判据必须与菜单项的置灰判据 `menuState().aiRunning`（`isStreaming || runningTasks.length`）对齐**——此前只遍历 runningTasks，于是最常见的「只有 AI 在生成」点了循环零次、什么都不发生，而模型照样在跑、在改文档、在烧 token。停 AI 复用 `handleAbort`（输入区停止键的同一条路，附带提示；它现在 `return abort()` 以便被 await）。
- **历史回灌的 question 分支**（`ChatInterface.loadMessages`）：剥离时机必须在 `<process>` 之后（否则工具输出里复述的 `<question>` 字样会被误判成真反问）；未闭合也要认（后端 `containsQuestion` 只认起始标签）；`answered` 由「这条助手消息之后还有没有 USER 消息」判定，**刻意不学 artifact 硬写 `status:'draft'`**——那样重开会话会让已答过的问题又长出一排可点按钮。`cleanTitle` 的剥离清单也含 question，否则纯反问收尾那轮会把问题正文当会话标题。
- **工具返回结果折叠区（ProcessCard）**：渲染 `item.output`（此前后端一直下发、前端从不渲染），**默认收起**，按 items 下标记开合（依赖 items 只追加不重排）。`dispatch_subtask` 的输出按 SubAgentResult JSON 结构化成 `SubtaskResultCard`（解析失败退回纯文本，不抛异常）。截断提示的判据是 `AgentOrchestrator.truncate` 拼的 `...(截断)` 后缀——改后缀会让提示静默消失；提示文案**刻意不写具体字数**，因为上限是按工具分档的（见下）。
- **工具载荷的标签中和（两侧契约）**：工具的参数与输出被原样拼进 `<tool_code>` / `<tool_output>` 伪 XML，载荷本身可能含协议标签（读一份讲协议的文档、模型复述自己的输出、子任务 JSON 里带 `<final>`）。后端 `service/ai/AgentTagProtocol.java` 把**已知标签形状**的起始 `<` 换成 `&lt;`（SSE 与 executionLog 两条路径都中和），前端 `composables/agentTagProtocol.mjs` 按同一份清单还原。**清单只此一份**：前端 tagRegex 由 `PROTOCOL_TAGS` 生成，后端 `AgentTagProtocol.TAGS` 与它由 `AgentTagProtocolTest` 逐字对拍，Office 插件的 `KNOWN_TAGS` 必须是其超集（插件不渲染工具载荷，故不需解转义）。**中和范围刻意不是所有 `<`**：合同正文里的 `<甲方>`、`<Party A>` 必须原样呈现，全量转义会让律师在折叠区看到 `&lt;甲方&gt;`。**改动必须三处同步**（后端转义 / 流式解转义 / 历史回灌解转义），少一处的表现是「折叠区内容缺一截、剩下的半截串进正文」或「用户看到裸转义符」——两种坏法都不报错。截断在中和之前（`...(截断)` 判据不受影响）。
- **复制（dev-board#790 / 审查 F2、F6、D-07）**：四处，全部经 `frontend/src/utils/chatClipboard.js` 这一个口（`answerPlainText` 取文本 + `copyToClipboard` 放剪贴板并提示）。
  ① 助手气泡的「复制」（`RootBubble` 的 `.msg-copy-btn`）——**判据只有「有正文、流已结束」，刻意不挂 `showUseInDocument`**：那条判据（`utils/useInDocumentVisibility.js`，dev-board#728）问的是「这段话值不值得放进当前文书」，而复制的去处是邮件、微信、另一份文档；恰恰是 AI 刚改过文档的那一轮（`documentEdited=true`，整组「用到文档」消失）用户最想把修改说明拷走。把它并回那条判据的后果在真渲染夹具里立刻转红。
  ② / ③ 工具卡的「复制调用 / 复制输出」（`ProcessCard` 的 `.tool-copy-btn`，12px）——复制的是**原文**（调用串与工具返回原样），不是 `humanOutput` 那份可读化结果：用户按复制是为了复现或存证。**必须 `@click.stop`**，整行本身是展开/收起输出的开关。
  ④ 正文代码块右上角（`.md-copy-btn`）——按钮由 `utils/markdownRenderer.js` 的 fence/code_block 规则渲染，复制由 `MarkdownPreview` 的**事件委托**做（每帧整段重写 innerHTML，逐按钮绑监听会反复建了又丢）。**按钮文字随 `renderMarkdown(text, { copyLabel })` 传进去，`markdownRenderer.js` 里绝不许 import `@/i18n`**——它被 `node --test`（tests/markdown-table/*）直接 import，而 `@/` 别名只有 vite 认得，加一个 import 那两份用例整个跑不起来；没给 copyLabel 就不渲染按钮（兜底成硬编码英文会在中文界面里露出来）。
  `answerPlainText` 先剥协议标签再 `markdownToPlainText`：`bubble.content` 正常已被解析器剥干净，但流式被打断、旧格式历史、模型自己复述标签三条路会把 `<final>` 之类留在里面，粘进合同里比少复制一段更难发现。
- **重新生成（dev-board#790 / 审查 D-07）**：`RootBubble` 的 `.msg-regen-btn`，**只给最新一条助手消息**（`isLatest && !isStreaming && content 非空`）——回退会连带删掉目标之后的所有对话，对着历史中间某条点下去会静默毁掉后面好几轮。实现上**完全复用「回退到这条消息」那条链路**（同一个确认框、同一次 `rollbackConversation`——后端先把原路径整条存成一条「· 回退前存档」会话再截断，dev-board#780），唯一分叉点是 `ChatInterface.rollbackResend` 这个 ref：为真时 `confirmRollback` 结尾不回填输入框（用户此刻可能已经在里面打了别的），而是用原提问调一次 `sendMessage`，并在**后端截断成功之后**才发（历史没截断就重发 = 同一个问题在库里问两遍）。**重发用的是 `bubble.content` 而不是确认框里那份 `rollbackTargetContent`**：后者是 `displayContent || content`（给用户看、回填输入框用），而模型当初读到的是 `content`——点计划审批卡产生的那类消息两者差一整篇修订稿（契约 D）。两份文本必须在 `rollbackToMessage` 摘掉气泡**之前**取。确认框在重新生成时切换标题/正文/预览标签三处措辞，`rollbackArchiveNote` 那行两种用法共用（存档对两者都发生）。`openRegenerateDialog(assistantIndex)` 往回找最近的 USER 气泡；标志只在对话框真开了之后才置位，`cancelRollback` / `confirmRollback` 两条终态路径都要清它，否则下一次普通回退会莫名其妙地自动重发。**刻意不另起一条「重放这一轮」的后端通道**：截断是会删用户数据的动作，两份实现迟早在存档这件事上漂移。  重发（regenerate 路径）现在随请求带上**原用户气泡上的 `activeContext` 发送时快照**（`useAgentStream.createUserBubble` 末尾预声明未知值 `undefined`；已知发送快照才填对象或 `null`，后者表示原问明确没带文档；历史或 inbox 回灌没有 draft 时仍未知——后端 `ProjectAiMessage` 不持久化该字段，故历史气泡无快照即「不可恢复」信号，不另造第二套存储）。live 乐观路径、inbox steer / applied 三条路都会写入该快照；`ChatInterface.confirmRollback` 重发时读 `source.activeContext`：同文档重试重放目标身份（正文保守设 `staleBody:true`），切到其他文档或关闭原文档时在回退/API前阻止重发，提示回到原文档再试，原问无文档则传 `null`、即使当前开着文档也不添入。历史回灌气泡 `activeContext === undefined` 时，无论当前是否有文档 chip，都在回退/API 前阻止自动重发，保留历史与输入框，提示重新定位文档并重发；明确 `null` 仍表示原问无文档并可重新生成。回归：`tests/chat-presentation-ui/regenerate-active-context.mjs`（同文档 / 切文档 / 原无文档 / 历史身份未知阻止四例）。
- **运行状态条的工具名与秒数（dev-board#792 / 审查 F5）**：`RootBubble.activityLabel` 在执行段处于活动态、且段内有 `status==='loading'` 的工具项时，改报 `chat.timelineExecutingTool`（「正在{工具displayName} · {秒} 秒」）；没有工具在跑才退回原来的 `timelineExecuting` / `timelineExecuted` 计数文案，结束态一字未变。工具名取该段**最后一个** loading 项（items 只追加不重排，倒着找即当前那个），秒数来自 `useAgentStream` 在推入工具项时打的 `startTime`（历史回灌的条目没有这个字段，按 0 处理）。秒表是 `RootBubble` 里一个 1s 的 `setInterval`，只在 `bubble.isStreaming` 时走，**`onBeforeUnmount` 必须清**（气泡在切换会话/回退时整片销毁）。这条判据刻意排在 `hasError` **之前**：前面某一步失败、现在又在跑下一个时说「有操作未完成」既不准也没信息量。
  **地雷**：`tests/project-home/root-bubble-step-group-toggle.test.mjs` 用 `new Function` 把 `<script setup>` 剥出来跑、按名字喂依赖，所以 setup 里**新增任何在顶层就执行的调用**（这里是 `watch` / `onBeforeUnmount`）都要同步进那份形参表，否则整组用例 `ReferenceError`。喂的必须是空实现：喂真 `watch` 会让 `immediate` 回调起一个 setInterval，node:test 进程再也退不出去。
- **本轮 token 用量（dev-board#792 / 审查 F3①）**：`ChatInterface` 状态栏右侧一行 `chat.tokenUsageLine`（采集一直都在，此前整块被注释掉）。**只在 `totalTokens > 0` 时出现**——为 0 说明后端还没回 `token_usage`（Ollama 档不回），挂一个 0 像是「这一轮不要钱」。配套把 `tokenUsage` 的清零从「切换会话」提到**每一轮非续跑的 `sendMessage`**（与同处的 `fileChanges` 同口径）：文案说「本轮」，数字就必须是本轮的。
- **反问停机的前端状态**：独立的 `agentAwaitingInput` ref，**不复用 `agentPaused`**（那个驱动「继续」按钮，而反问要的是「回答」，塞一起等于给律师一个点了没用的按钮）；`AWAITING_INPUT` 下**不置 `isStreaming`**（后台没东西在跑，输入框必须可用）。bubble_end 两处 + run_state 一处共三处都要认。
- **后台任务可见性**：三个后台任务事件（background_task_start / task_progress / background_task_complete）已提到气泡守卫**之前**并各自 return——挂在守卫后面时，切回会话/重连后 `currentAssistantBubble` 为 null，表现是「重连后进度条再也不动」。完成态**不再 5 秒自动销毁**（改为打 `completedAt`），生命周期由 `resetSSE`（切会话清已结束的）与导出的 `dismissBackgroundTask(taskId)` 管；`BackgroundTaskIndicator` 因此必须给已结束的卡一个关闭入口（`@dismiss` → dismissBackgroundTask），否则那张卡关不掉。建连后 fire-and-forget 补拉 `GET /api/agent/tasks/active` 重建进度条。
- `step_update` 前端分派与 `handleStepUpdate` **已删**（后端零生产者）。`subtask_progress` 改推 `proc.items` 而不是 `proc.steps`——ProcessCard 里 items 与 steps 是 v-if/v-else-if 关系，解析器建的过程卡都有 items，往 steps 推永远不显示（此前子任务状态行就是这么半死的）。
- **计划审批卡（2026-08；2026-09-29 改为「在编辑器里审阅」，dev-board#1022，规格 `docs/superpowers/specs/2026-09-29-plan-review-design.md`）**：
  - **入口**：`ArtifactCard.vue` 对 task_list/plan/implementation_plan 三类 draft 计划内联渲染正文；**底部「按此推进 / 打开修订」两颗按钮只给审批类（plan / implementation_plan）**——task_list 是内部执行清单，后端契约里不停机（task_list 继续、implementation_plan 才 AWAITING_APPROVAL），轮次正常 finished 后残留的 draft task_list 不再弹审批条、不进 `RootBubble` 的「待确认」强调、也不算进底部「有 N 条待审批」定位条（dev-board#1106）。审批类型表单一来源：`chatTurns.mjs` 的 `APPROVAL_PLAN_TYPES`，RootBubble 与 ArtifactCard 都引它。仅最新一条助手消息可操作，RootBubble 的 isLatest→actionable 链。「按此推进」照旧走 `handleArtifactApprove`；「打开修订」emit `open-review {id,type,fileId,savedPath,content,fallback}` → `ChatInterface.handleArtifactOpenReview` → emit `open-review-tab {fileId,name,review:{conversationId,artifactId,baselineText}}` → 工作台 `handleOpenPlanReviewTab`（fileOpenTabs.js）→ `openFile(target,{review})`，review 对象原样挂在 `tab.review` 上交给 PlainTextEditor 的 `review` prop。编辑器侧（审阅条、右栏批注、CM 装饰）契约见 doc-editor.md「纯文本分流」。
  - **fileId 从哪来**：编排器把计划落盘成 `AI 助手文件/<会话夹>/<名>.md` 后，先发 `artifact` 事件 `{operation:'saved', id, fileId, filePath, type}`（`AgentOrchestrator.artifactSavedEventJson`），再在正文补「> 已保存到项目文件：<路径>」（en：`> Saved to project file: `）。两处路径同出 `artifactSavedRelativePath`，逐字相同。**落盘按类型挑计划类 artifact，不是回复里第一个 artifact**：有 implementation_plan 就取第一个 implementation_plan（要停机等审批的那份），没有才取第一个 task_list（`AgentOrchestrator.firstPlanArtifact`，属性顺序不定）——模型先流一段 code 再流计划时，存的必须是计划的名字与正文，type / 停机判断也跟着挑出来的那块走；没有计划类块就不落盘（#1052）。`id` 取 `AgentStreamHandler.takeStreamedArtifactId(type)`（本次往返第一个同类型 create 的 id）；流式层没发过 create 时是空串，前端 `useAgentStream.handleArtifactEvent` 按「第一个同类型、还没 fileId 的产物」认领。**历史回放没有 saved 事件**：卡片用 `resolveSavedPath(气泡正文)`（planReview.js，取最后一次出现）拿路径，点「打开修订」时 `GET /api/projects/{pid}/files/resolve?path=` 反查 fileId；两样都没有或反查失败才 toast `reviewFileMissing` 并退回卡内 textarea。
  - **计划文件只属于律师（dev-board#2084）**：`AI Assistant Files/<会话夹>/` 整棵子树由 `service/AiAssistantFiles`（`contains` 沿父链 / `subtreeIds` 取骨架）识别。客户一律不可读（`ProjectFileAccessService.canRead` 与 `readFilterForProject` 的客户分支，存量「客户可见」标记也不算），不能被设成客户可见（`setClientVisible` 拒绝、`canManageAccess` 为 false），不进压缩包（混选跳过、只选它们则拒绝）、不能「存入知识库」（`VaultController.importFile`）；AI 检索不含它：`ContentSearchService.searchContent` 三参版（AI 工具 / MCP / 插件）排除，只有律师自己的搜索面板走四参版 `includeAiAssistantFiles=true`；`search_project_files` 与 RAG 扫盘跳过根下该文件夹（显式 dirPath 指进去时照常搜），MCP `list_project_files` 不列。资源管理器与计划审阅（`resolveByRelativePath`）照常。会话夹按 `wpsFileId=conversationId` 查找时**必须限定本项目**（`ensureConversationFolder` / `renameConversationFolder`，#2091）。测试：`AiAssistantFilesExclusionTest`、`ConversationFolderProjectScopeTest`。
  - **审阅记录 REST**（`FileReviewController`，`/api/projects/{pid}/files/{fid}/review`；表 `project_file_review` + `project_file_review_comment`）：`POST` 幂等开 open 记录（已有 open 原样返回，不覆盖基线；只接 md / markdown / txt，其它类型回 code=1）；`GET` 当前 open 记录，没有回 **204**（api.js 对 204 resolve null）；`POST /comments {fromLine,toLine,quotedText,body}`（空 body 400）；`DELETE /comments/{cid}`（204）；`POST /submit` 置 submitted 并回快照；`POST /discard` 先把文件字节写回基线并 signalChange、再置 discarded（写失败整笔不变）。没有 open 记录时 submit/discard 回 **409**。**计划重写即作废**：`saveArtifactFile` 同名复用同一文件（默认 `Plan.md`；名字只被旧内容占着时加编号另存），编排器落盘成功后、saved 事件之前调 `FileReviewService.supersedeOpen(fileId)` 把该文件的 open 记录置 discarded、**不写回文件**（不按 artifactId 比对，刷新后回放卡 id 会变）；否则新卡「打开修订」拿到旧基线、放弃把旧计划写回去。编排器经 setter 注入它（不动构造器）。鉴权/归属错误照全站口径 HTTP 200 + code≠0。
  - **状态流转**：open →（按修订版推进）submitted ／ open →（放弃修改）discarded。编辑器每次变化 emit `review-state {fileId,artifactId,hunks,comments,status}`，工作台 `onPlanReviewState` 缓存到 `_planReviewStates` 并在 AI 面板挂载后补交 `chat.handleReviewState`（**不走 resolveChatInterface**，否则每次打字都会把 AI 面板弹出来）；卡片据此显示「修订中 · N 处改动 · M 条批注」，收到 submitted 置为已推进。**reviewStates 按 fileId 索引而同一文件会被后续计划复用**，所以 `ArtifactCard.ownReviewState` 只采用 `!artifactId || artifactId === 卡片 id` 的那份（chip 与 submitted watcher 都读它）。submitted/discarded 时同时清掉 `tab.review`，免得重开标签再进审阅。
  - **回喂消息**：编辑器「按修订版推进」**先发后落库** = 先 `flushSave` 落盘 → 用本地批注 `buildPlanReviewPrompt({lang,currentText,diff,comments})`（planReview.js；批注先经 `reanchorComment` 重锚定，原文找不到的标「（原文已改动）」）→ emit `review-submit {fileId,artifactId,message,displayText,conversationId,ack}` → 工作台 `onPlanReviewSubmit`：若当前会话不是开审阅的那个，先 `loadHistoryChat` 切回去（返回值不是 `true` 就 toast 不发）→ `chat.handleReviewSubmit` 以 **AGENT** 模式调 `sendMessage` 后立即 `ack(true)`（不等整轮流）。AI 面板未就绪、切会话失败、缺 handleReviewSubmit、异常，每条早退都 `ack(false)`，编辑器留在审阅态提示 `editor.planReview.submitNotSent`；只有 `ack(true)` 后编辑器才 `POST /submit` 并退出审阅态（此时 submit 落库失败只记日志，不把用户留在审阅态免得重复发）。`message` 形如「我已在计划文件中修订并加了批注，请以下方修订版计划为准直接执行…改动摘要：共 N 处（+a 行 / -r 行）。批注（M 条）：1. 针对「引用」：批注…修订版计划全文：<全文>」；`displayText`（契约 D，用户气泡里显示）是「已按修订版推进（N 处改动、M 条批注）」。0 改动 0 批注退化成「已确认实施计划，请按此推进。」/「按此推进」。
  - **卡内 textarea 只作兜底**：定位不到计划文件时才进旧的就地编辑（提交时行级 LCS 统计改动处数，`lineDiffStats` 已挪到 `utils/lineDiff.js` 与编辑器共用），`handleArtifactApprove` 把「已修订 N 处 + 修订版全文」回喂。
  - **真渲染走查**：`frontend/tests/plan-review/walk-plan-review.mjs`（H5 dev + 无头 Chromium，绕过对话直接 `POST .../review` 开记录，拦截 `POST /api/agent/chat` 断言 message/displayText/mode/conversationId；再走一遍放弃断言 `/download` 回到基线）。跑法见脚本头注释。
  - 工具过程卡一律收进可折叠组（无步骤归属的归「执行过程」组），流式中展开最新组、结束后全收起。

## 2026-09-10 记忆与运行中输入（dev-board #559–563）

- `AgentInboxService` / `AgentInboxController` / `AgentInboxItem` 以 DB 保存输入、完整附件上下文、幂等键及 revision。`POST /api/agent/chat` 返回 receipt，正在运行时默认 steer，可选 queue；编辑/排序/删除只针对 pending。删除保留幂等 tombstone。每会话锁覆盖 claim/register/finalize，模型执行在锁外；目前单后端消费，不能将进程锁当成多实例租约。
- `inbox_updated` 是权威快照；`input_applied` 携带 messageId/runId/sequence。最初 POST 靠 receipt 显示，不重复发 applied；自动接续先发新 run 快照再发 applied。原生/XML 工具批次在安全边界应用新指令，未开始的旧工具回填取消结果；已经执行的副作用保留。取消/错误/待审批/待回答/无进展均暂停队列；只有明确“立即发送”才主动启动暂停队列中的该项。
- **显式提交 `submissionMode=steer` 就通知幂等入口 `acceptInboxSubmission`**（`AgentInboxController.edit`，dev-board#802/#824），不再由控制器要求 `activeRunId == null`，也不要求曾经 queue→steer。无活跃轮次时启动这条 pending 输入；有活跃轮次时不另开 run，而是取消尚在等待/进行的 Jev 预选，让插话按既有安全边界应用，返回当前 runId。这样，原本已是 steer、但在取消/出错/待审批/待回答/无进展暂停之后留在 pending 的项，仍可通过「立即发送」继续。**纯改正文（不带 `submissionMode`）与显式 queue 都不主动启动，也不触发该 steer 通知**——修改措辞或保留排队不是立即执行。
- **旧 inbox 不携带永久执行权**（dev-board#1257）：立即发送在修改正文前、接纳 pending 项、执行器真正起跑、自动接续及应用插话时，按落库项原项目和原用户重新检查成员权限与 `isClient`（包含全局 CLIENT）。历史会话归属不能替代当前项目权限；客户、被移出项目者及缺项目的旧项不得重新进入上下文或模型。尚未接纳的项保持 pending；已接纳但起跑前失权的项中断并清理 run。
- 前端 `AgentInbox.vue` 的 `run-active` prop 决定 steer 项露不露「立即发送」（`canSendNow`：queue 项恒露，steer 项只在没轮次在跑时露），并在没轮次时多渲一行 `chat.inboxIdleNotice`。判据取 `ChatInterface.inboxRunActive` = **`isStreaming` 单一来源**：切回一条后台仍在跑的会话时 `run_state=RUNNING` 会把它置起，所以它不只是「本窗口从头看到尾的那一轮」。**刻意不与 `agentRunStatus === 'RUNNING'` 取或**——用户点停止后 `isStreaming` 立刻 false，而 `agentRunStatus` 要等后端 `cancelled` 事件才落终态，SSE 正好死了就永远停在 RUNNING；用一个可能永不归位的状态去挡救命按钮，等于把病灶换了个地方。护栏在 `tests/chat-presentation-ui/run.mjs`（真组件渲染，停止前后各断一次）。
- 前端 `AgentInbox.vue`、`agentInboxState.mjs` 与 `chatSubmissionState.mjs` 管理队列、事件去重和提交事务。发送与停止分开，执行中可输入；新会话只断开本地视图，旧会话继续。迟到 receipt 不得清空新会话草稿；附件草稿按原始 HTML 快照比较。
- **运行中的「可介入」提示（用户控制 1/6）**：① `ChatInterface.composerPlaceholder` 在 `isStreaming` 时按 `followUpMode` 换成 `chat.inputPlaceholderSteer`（下一步调整方向）/ `chat.inputPlaceholderQueue`（本轮后执行），判据与发送路径同源，不另起状态；空态那只输入框只在无轮次时出现，不跟。② `components/AgentMessage/NowDoingStrip.vue` 是钉在输入框上方的一行（`AgentInbox` 之上）：运行中工具展示名（`toolDisplayName`，与 `RootBubble.runningTool` 同一判据：倒着找第一个 loading 的 tool item）、`planTodos` 进度「n/m」+ in_progress 项的 activeForm、秒表。**只放信息、不放控件**：停止/暂停集中在输入区（同一类操作只留一处入口），条里不许再长按钮。数据只读 `nowDoingBubble`（`isStreaming` 时最后一条 ASSISTANT 气泡），秒表从条出现起算（插话另起助手段，按气泡算会归零）。不进 aria-live（每秒一跳会刷屏读屏），不弹窗不抢焦点。键 `chat.nowDoing*`。护栏在 `tests/chat-presentation-ui/run.mjs`（占位语两档、条内工具名/进度/步骤/秒表、窄栏不溢出、条内零按钮、输入区停止后条消失）。
- `service/ai/memory/document/*`、`MemoryDocumentController`、`MemoryDocument`/`MemoryDocumentSpace` 是 Markdown 记忆真源。`/api/ai/memory/{spaces,files,file,download}`；个人/项目使用权限校验后的 opaque spaceId，团队/律所由官网共享服务校验成员/管理员。每空间 remember.md 自动维护 topic 链接；新建 remember.md 的标题按**建档那一刻**的界面语言取（个人：20 语种固定词「Personal memory」等，与前端 common.serverLabelPersonalMemory 同词；项目：项目名，空名退回「Project memory」），不用空间建立时冻结的 label，已有文件不回写（dev-board#2139）；UTF-8 128 KiB、路径校验、expectedRevision 冲突及删除墓碑由后端负责。legacy 读写/同步向同一文档服务收敛，不保留可独立写入的副本。
- **项目记忆按内部材料保护**（dev-board#1256）：其中可能含未开放文件的摘录，不能因为客户是项目成员就公开。客户的项目空间只返回无 ID、固定名称的不可用占位，已知 spaceId 的列表/正文/搜索/下载/写入/删除同样拒绝；上下文索引不注入该空间。统一 `isClient` 优先于项目 ADMIN 等角色；客户自己的个人记忆仍可用，内部 READ_ONLY 成员仍可读项目记忆。
- `MemoryTools` 暴露 memory_list/read/search/write/edit/delete；Agent/Plan 的 skill 白名单不能隐藏这些基础工具，ASK 只允许前三个。没被 skill 收窄的 Agent/Plan 回合里只读三个每轮必下发（每轮注入的索引点名要 memory_read），写入三个归渐进披露的 memory 类目（dev-board#1073，详见「工具规格瘦身与渐进披露」那张核心集表下的注）。ContextAssembler 每轮注入有权限的限量索引，正文按需由模型读取。`MemoryBrowser.vue` 从对话与设置进入，支持索引跳转、编辑、下载及冲突提示。编辑框不显示 remember.md 里 `<!-- memory-topics:start/end -->` 受管段（`memoryBrowserState.mjs` 的 `splitManagedBlock`/`joinManagedBlock`），保存时原位放回、前文被改则放到末尾（后端本来也会补回）；「相关文件」仍按含受管段的全文算，主题照样可点。团队/律所不可用原因里的机器码（`no_team`/`no_firm`）走 `team.memoryNoTeam/NoFirm`，未知的小写下划线码退回「不可用」（patrol 1201-2255）。
- 桌面共享记忆使用已连接账户 Bearer；服务器使用专用 `memory.shared.base-url`/`memory.shared.secret` 与绑定账户 ID，不能复用只读协作目录密钥。官网配套契约与 PR 见 `docs/dev-notes/ai-alignment/memory-report.md`；无账户/服务未配置的共享空间显示不可用，不能伪装成本地共享。
- 测试与实际结果：`docs/dev-notes/ai-alignment/validation-report.md`；隔离运行配方：`docs/dev-notes/ai-alignment/test-environment.md`。不可将模拟 provider E2E 称为真实模型测试。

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

## SSE 事件名清单

**context_progress**：附件准备登记进度，`{stage:"preparing",completed,total,name,done}`。登记完成不代表正文已读，终态由既有error/cancelled/bubble_end处理（dev-board#1634）。

**save_wait**：摘要兜底在等「包含 AI 最后一笔的保存」时的非终态通知，`{"waiting":true}` 开始、`{"waiting":false}` 结束（已有覆盖保存时不发）。前端据此在聊天区显示「正在确认文档已保存…」（`chat.saveWaiting`），bubble_end/error/cancelled 时也清掉（dev-board#2407）。

**收费工具的价格卡**（dev-board#2827）：`AgentOrchestrator.priceGate` 与破坏性确认共用同一条暂停链（编排器里统一经 `keepPendingCall` 登记，先登记再把卡发给用户 → `ask_user_question` → 下一轮 `replayPendingCall`）。主回合第一次用到 `PaidServicePrices.TOOL_SERVICES` 里的工具时，在分发之前停下出卡（`PriceCard`）；点「继续」记下并原样执行，点「先不用」不调用，「重试」重新取价。卡带着出价时的付款账户（`PendingCall.payer`），账户或站点变了这张卡作废：不调用，按现在的账户另出一张；分发包在 `PaidCallScope` 里，网关发出前再核对一次（见 licensing-billing.md）。子 Agent 出不了卡：`SubAgentService` 拒绝并让主 Agent 去调。交办运行没人在场，不出卡。**新增按次收费的工具必须加进 `TOOL_SERVICES`**，否则会先花钱。

**account_action_required**：付费工具或异步 PPT 任务需要登录/充值的非终态通知，JSON 包含 `code`、`message` 与 `reason`，并带 `kind` 或 `gatewayKind`。前端打开相应弹框，不据此结束聊天流；模型自身的账户失败仍走终态 `error`。

connected / bubble_start / **model_routed**（智能模式 Auto 下后端 0ms 路由器完成档位/模型分派后立即发出的非终态通知，`{"requestedModel":"auto","modelId":"…","modelName":"…","tier":"FAST|BALANCED|DEEP","reason":"…"}`，前端据此在气泡头部/思考卡展示本次实际命中模型，dev-board#1434）/ text_delta / **reasoning_delta**（思考型模型的 reasoning 增量，`{"content":"…"}`，只进思考卡、不进正文；随消息落 `reasoning` 列，state_recovery 的 `events` 里按序带着它，重连/切回后原样重放，见「思考记录的持久化与断线恢复」）/ artifact / token_usage / bubble_end（status: finished|paused|awaiting_approval|awaiting_input；外加 **documentEdited**，见下）/ error / cancelled / **file_change**（见下）/ client_action / title_update / doc_stream_data（旧名 wps_stream_data 已于 dev-board#816 摘除，出站单名）/ doc_stream_end（编辑器流式写入收尾，前端据此落盘并报失败）/ state_recovery（断线重连快照）/ run_state / plan_update / **skill_update** / background_task_start / background_task_complete / task_progress / heartbeat / subtask_progress / **pass_progress**（整篇分段过卷进度，dev-board#422）/ **context_notice**（附件降级/截断/丢弃 + 上下文超窗，见下）/ inbox_updated / input_applied / **superseded**（本连接已被同会话的另一个客户端实例接管，见下）/ **provider_retry**（首字节前只收到保活、后端已换一家供应商重发，`{"from":"<供应商显示名或 unknown>"}`，只驱动思考卡副文案，dev-board#1061）/ **ask_user**（ask_user 工具的结构化提问，带版本号 `v`，紧跟在同一问题的 `<question kind="ask_user">` 标记之后、`bubble_end status=awaiting_input` 之前，见上文「向用户提问 ask_user 工具」） / **harness_adaptation**（Harness² 运行时自愈动作通知，`{"layer":"INVARIANT|DOMAIN","action":"EXPAND_TOOL_CATEGORY|ANCHOR_PROBE_RECOVERY|MOUNT_DOMAIN_SKILL|CLARIFY_WITH_USER","target","failedTool","diagnosis","recoveryAction"}`，dev-board#1481） / **verification_report**（VeriHarness 声明式收尾证据挑战结构化报告，`{"skillId","status":"VERIFIED_CLEAN|GAPS_FOUND|UNVERIFIED","supportedCount","unverifiedCount","conflictCount","totalChecked","items","summary"}`，dev-board#1481） / **harness_evolution**（对比式用户自进化记忆沉淀通知，`{"id","triggerType","layer","scope","spaceId","topicPath","title","ruleSummary","contrastSummary","promotedSkillId"}`，dev-board#1481）。前端分派均在 useAgentStream.handleEvent。超限 paused 契约见 PR#172。

**`error` 事件有两种载荷**（2026-09-29，dev-board#1046 登录后置）：编排器捕获 `AccountException` 的两处
（主循环 catch、故障转移取模型失败）发 JSON `{message, code, kind, reason?}`（`AgentOrchestrator.accountErrorPayload`，
`NOT_CONNECTED` → `code:4011` + `reason`（缺省 `platform_ai`），其余 kind → `code:1`）；附件等待失败另发 JSON `{code,messageKey,message}`：`CONTEXT_PREPARATION_TIMEOUT`、`ATTACHMENT_READER_BUSY`、`ATTACHMENTS_REQUIRE_TOOLS`；前端按已知code映射20语令牌，历史保存请求语言文案。**其余 error 路径仍是字符串**
（`LlmErrorClassifier` 那几个 `AI_*` 标记照旧 includes 判定）。桌面 `useAgentStream` 在 `const errMsg = dataStr` 锚点之前
用 `parseAccountErrorPayload` 先试 JSON——`tests/project-home/network-unreachable-notice.test.mjs` 按这个锚点把分支抠出来真跑，
改这段要连同那里的 `accountPayload` 参数一起改。插件 `chatSession.js` 本来就 `JSON.parse(data).message`，不用动。
落库的 ASSISTANT 消息仍是那句纯文案，不是 JSON。4011 契约全貌见 licensing-billing.md「就地登录与 4011」。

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
- `Last-Event-ID` = SSE 规范的断点续传游标。后端只给**可补发**的事件打 id（`bufferable()`：heartbeat / connected / superseded 除外），重连时补发 `id > since` 的缓冲事件。正文有 `state_recovery` 全量快照兜底，而 **`client_action`（编辑器指令）与 `file_change` 没有任何兜底**——重连正好卡在 AI 往文档里写东西的时候，那条指令就丢了，表现是「AI 说改好了，文档里没动」。
- 前端侧三处：`parseSSELineFull` 认 `id:` 行并在**派发之前**推进游标（handleEvent 抛异常也不该让同一条事件下次重连再来一遍）；**id 不大于已收过的一律丢弃**（补发重了的代价是正文凭空多一段、或一条迟到的 `bubble_end` 把新一轮的气泡当场结束掉，两种都不报错）；`handleEvent` 的 `superseded` 分支置闸 + 停重连 + `linkStatus.state='superseded'`。**游标按 conversationId 计数，`resetSSE` 必须清零**，否则新会话的前几条事件会被去重当成补发丢掉。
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

**`context_notice`（本轮附件被怎么处理了，dev-board#801 K21 ⑦ / #812 K32 ⑥⑦）**：载荷 `{"kind":"truncated|dropped|ocr_fallback|image_limit|image_too_large|unreadable|budget_exhausted|overflow","fileId":"9","name":"合同.docx","detail":"50000"}`（`name`/`detail` 可缺省）。前六个 kind 的生产者只有 `ContextAssemblerService` 经 `ContextTurnSink`，发生在 assemble 期间（首 token 之前）。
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

## ChatInterface.vue 内部地图

template :1-539；script :541-1879（模式/模型选择 :648-766、文件变更 :767-817、PPT 配置 :818-862、回滚 :864-920、**提交主链路 handleSubmit :921-1056**、历史加载 :1057-1226、富文本输入/粘贴 :1227-1387、文件上下文 :1388-1450、上传对话框 :1451-1726、上传实现 :1727-1879）；style :1881-3620。

## 配置

`backend/src/main/resources/application.yml` :84 起 `ai:` 段（model.provider 默认 open-router、ai.failover.*、ai.context.*（含 compaction 子段）、ai.subagent.*、ai.skills.*）；生产覆盖 application-prod.yml、桌面 application-desktop.yml。

## 等待组件、编辑器启动中与同轮幂等（dev-board#1016 / #1017 / #1018，2026-09-29）

病灶：用户让 AI 精简一份带表格的 PDF。`pdf_to_word` 在版式级转换组件没装（或正在下载）时**一边弹 component_required、一边照做结构级转换并自动打开**（表格全丢）；模型对刚打开的 docx 调 doc_*，编辑器还在启动、秒回失败，三次后 `appendFailureNudge` 说「停止当前思路」，模型读成换路，改用 `write_docx` / `doc_start_stream` 各建一份（RENAME 加「 (n)」、打开失败的空文件不清理）→ 四份同名文档；组件装完前端又在生成中自动重发原消息，按插话处理，未执行的工具被回填「被用户打断」，整件事再做一遍。而结构级产出的 docx 还带着 PDF 文字层里的 U+0002，document.xml 非法、编辑器打不开（「卡在 95%」）。

- **pdf_to_word 新语义**（`PdfTools.pdf_to_word(fileId, parentId, allowStructuralFallback)`）：版式级失败时 ① `pptx-runtime` 未就绪（`isReady=false`，**含下载中**）→ 发 component_required，返回停止文案「PDF 转 Word 需要本机组件……已请用户确认下载……装好后会自动重新执行这一步。你现在不需要重复调用本工具，也不要改用文字提取或其它方式自行生成文档……本轮到此为止」（不以 Error 开头，不出现「稍后重试」，LangText 双语），**哪怕模型带了 allowStructuralFallback=true 也不降级**；② 组件已就绪、服务失败 → 不降级，返回 `Error: 版式级转换失败（原因≤200字）……表格与版式会丢失。请先……征得同意后，再带 allowStructuralFallback=true 调用`；③ 带 `allowStructuralFallback=true` 且组件就绪 → 才做结构级，返回里明写「原文的表格与版式已丢失」。判不出组件状态（isReady 抛异常）按未就绪处置。扫描件在 #1387 支持用户明确选择的云/本地续跑：本地依赖 `pptx-runtime` → `mineru-runtime` + `mineru-models`；缺失/失败时读取用户OCR偏好，未决定则发 `ocr_route_required` 选择卡（同一component停轮协议）。云路径走现有OcrService，全部页面成功才产Word；本地选择仍连续准备组件后自动继续。Python专用local端点不暗转云，旧包404可选择云端继续。见utility-tools的完整协议。`prompts/tools-lowa(.en).md` 那一行同步改了。
- **等待组件的编排器终态**：`EditorBridgeService.sendComponentRequiredAction` 发出后在该会话上记一个一次性标记；编排器在原生与 XML 两条工具循环里、每个工具执行完后调 `editorBridgeService.consumeComponentWait(conversationId)`，命中即 `stopForComponent`：同批后续工具不执行、流一句「这一步需要先安装本机组件……装好后会自动继续」、落库、`markRunState(FINISHED)`、`bubble_end {"status":"awaiting_input","reason":"component_required",...}`、关流、`endRun`，**不再调模型**。运行状态刻意记 FINISHED 而不是 AWAITING_INPUT：重连时 `run_state` 只带 status 不带 reason，记 AWAITING_INPUT 会让刷新后的前端把它当成反问（「等你回答」「待回答」）；在线前端靠 bubble_end 的 reason 判「不是反问」（`composables/awaitingInput.mjs` 的 `isUserQuestionAwaiting`）。续跑由前端在组件装好后重发原消息（生成中不重发，改挂「组件已就绪，继续」按钮）。覆盖全部发 component_required 的工具（PptxTools 三处、PdfTools 两处）——此前它们只靠文案让模型自觉停下。标记在 `clearForNewRun` 清掉。**新增任何「请用户下载组件」的工具必须走 `sendComponentRequiredAction`**，自己拼 client_action 就不会停轮。
- **EDITOR_BOOTING**（与 doc-editor 侧约定）：前端在编辑器仍在启动、等到上限仍未就绪时回 `sendEditorResult(conv, req, false, {error, code:"EDITOR_BOOTING", retryable:true}, error)`（`data` 里的 code，或 error 串里带着码，两处都认，`EditorBridgeService.isEditorBooting`）。桥回执统一换成 `editorBootingResultJson()`：`{"error": "编辑器仍在启动（文档还在加载），这一步没有执行。等它就绪后重试同一步即可；不要改用新建文件、生成副本或其它通道去完成同一件事。", "code": "EDITOR_BOOTING", "retryable": true}`，并撤掉整段插入去重登记（这一步确实没写）。编排器按 `EditorBridgeService.isEditorBootingOutput(result)`（只认 `"code":"EDITOR_BOOTING"` 键值形状，允许引号被转义，正文里碰巧出现这个词不算）判：**不计入 `consecutiveFailures`、不发收敛提示**（`appendFailureNudge(guard, result, success, retryableWait)`）；StuckDetector 仍记录（它是编辑器永远起不来时的唯一兜底），但首次干预换成专用提醒（`EDITOR_BOOTING_STUCK_PATTERN` → 「编辑器已连续多次仍在启动……再等一等重试同一步；如果一直起不来，就停下来如实告诉用户……不要改用新建文件」），二次检出照常 PAUSED。
- **appendFailureNudge 措辞**：普通失败连续 3 次的提示改为「先读失败原因：参数错了就改正参数重试同一步；确认这一步做不到，就输出 <final> 如实向用户说明……不要为了绕开失败改用新建文件、生成副本等其它通道去完成同一件事，也不要原样盲目重试」。**不许再写回「停止当前思路 / 换条路」**（`AgentOrchestratorEditorBootingAndComponentStopTest` 钉着）。
- **同轮幂等登记簿**（`EditorBridgeService.generatedThisRun`：conversationId → 目标键 → fileId，`clearForNewRun` 清空，与 #464 整段插入去重闸同一作用域，即「一条用户消息 = 一轮」）。目标键：`newDocxKey(parentId, fileName)`（`docx|<parentId 或 root>|<小写文件名，补 .docx>`，write_docx 与 doc_start_stream **共用**）、`pdfToWordKey(sourceFileId, parentId)`。同轮第二次命中且那份文件仍在（`findFile` 非空且未软删）→ 返回 `reusedGeneratedMessage`「本轮已生成过这份文档『X』（文件 ID: N），直接复用它，没有再新建一份……」；已被删 → 撤掉登记照常新建。只在真正建成后登记（doc_start_stream 要等同步打开成功）。**跨轮（用户说「重新生成」）仍新建**；插话（steer）不开新轮，所以插话里「重做一份同名的」会被复用——已知取舍。工具拿会话靠 `EditorBridgeService` 的 ThreadLocal（编排器执行工具前已设），拿不到会话时不登记也不拦。
- **AI 新建文件：先查空间再写，没建成就报失败**：write_docx（两条路都走 `AiDocxExportService.exportMarkdownToDocx`）、write_file、create_file_from_template 先有完整字节，再由 `ProjectFileService.createFileWithContent` 在一个事务里查空间（按实际字节）、登记、落盘；不许再「先写磁盘再登记」。其余工具（pdf_*、doc_export_pdf、sheet / slide / 流式新建、诉讼出图）先 `createFile` 再搬字节，搬不进去就 `NewFileFailure.discard` 撤掉刚建的那一行。失败文案一律走 `tools/NewFileFailure`（`Error` 开头、去掉绝对路径）：没有订阅说「这个账户还没有云端空间」，用满沿用 `storageLimit`；「可以改为直接写进当前打开的文档」只在候选工具含 `office_*`（任务窗格对话）时给。磁盘上有同名但没有登记的文件：换序号新建，不覆盖也不删。**撤销 / 清理只许动本次自己写出的字节**：回收站里的文件字节仍在原路径，`ConflictPolicy.FAIL` 只查活着的行，新行会与它共用 `filePath`，随后 `permDelete` 就删掉了别人的内容；所以凡是建行后可能撤销的一律用 `RENAME`（含回收站与磁盘上没登记的同名文件都算占用）。带内容新建（`createFileWithContent`）回滚时删掉自己写的文件（磁盘内容仍等于本次写入、且没有登记指着它才删），三种部署都生效；覆盖（`overwriteBinaryContent`）回滚时把旧内容写回。只建空白模板的 `createFile` 在自托管与桌面回滚时仍可能留下模板文件。并发同名新建：官方云靠所有者行锁排队；自托管与桌面靠 `ProjectFileService.claimPath`——新建、复制、比对稿、从压缩包导入先占住路径再查重，占到事务结束（含回滚清理），别的事务见到即当同名处理，不等待；占用键按 NFC + 小写归一（Mac / Windows 上是同一个磁盘文件），实际路径与名字不变。**只在本进程内有效**（自托管与桌面都是单个后端进程）；定名后、写盘前由外部程序放进来的同名文件仍会被盖掉，改名 / 移动 / 计划稿落盘不占路径（原有问题）。新增「定名后写盘」的路径要先 `claimPath`。回归 `NewFileCloudSpaceTest`（真库、真事务、真额度、真磁盘）。
- **write_docx 同轮第二次不再「复用装成功」**（2026-11-11，tasks-10 t04）：原来命中登记就原样回第一份 + `status:success`，模型读完前两份先写了表（第三行「待确认」），读完第三份再写同名文件，文件没变，它却告诉用户「已覆盖更新」。现在登记簿的值是 `EditorBridgeService.Generated(fileId, markdown, styleProfileJson)`，write_docx 建成时用 `noteGeneratedDocx` 记下整篇 Markdown（doc_start_stream / pdf_to_word 仍走 `noteGenerated`，markdown=null）。第二次命中时（`FileTools.rewriteGeneratedDocx`）：① 内容相同 → `未改动：` 前缀（`ToolResult.UNCHANGED_PREFIX`，副作用层不发 file_change）明说文件没变；② 内容不同 → `AiDocxExportService.overwriteMarkdownDocx` 整篇重渲染、经 `ProjectFileService.overwriteBinaryContent` 覆盖**同一份**（不新建行、不改名、signalChange 进版本记录、增量刷知识库），回执写「已用新内容覆盖本轮早先生成的…」；③ 登记的那份是 doc_start_stream 建的（开在编辑器里）→ `Error:` 不覆盖，指路 doc_*。没写就绝不回成功。跨轮仍新建（根目录同名报「已存在」、文件夹下 RENAME），这条不变。覆盖后不发 doc_reload_file（那条指令在文件没打开时会把它打开）：用户这一轮里亲手打开了这份再被重写，编辑器里是旧稿——已知边角。
- **write_docx `append`（可选布尔）= 分段写长文**（同上，t03）：`append=true` 把这段接在本轮 write_docx 记下的整篇 Markdown 末尾（空行分隔）再整篇重渲染覆盖，样式画像沿用第一次的；这段已在末尾（模型重发）→ `未改动：`；本轮还没用 write_docx 建过同名文件 → `Error:` 要求先不带 append 写第一段（不悄悄新建一份只有后半截的文档）。只续写本轮自己建的那份，不碰跨轮的已有文件。工具数不变（参数而非新工具）；描述多一句「长文分段写」，tool-surface 基线按带 write_docx 的格子重测。护栏 `GeneratedDocumentIdempotencyTest`（同内容未改动 / 异内容覆盖 / append 续写与去重 / append 无前文报错 / 流式那份不覆盖）、`AiDocxExportXmlCharsTest.overwriteRendersIntoTheExistingFile`。
- **generate_documents_batch（dev-board#1889）= 确定性批量文书**：`tools/BatchDocumentTools` 把 Markdown 模板 × recordsJson（可选 × documentsJson）逐条替换 `{{字段}}`，落款 `{{signature_block}}` 按每条的 `partyType` 从 signatureBlocksJson 取变体；任何一条缺字段 / 类型无变体 / 写坏的占位 / 文件名不合法或重名 → 整批不写、逐条列问题。combined（缺省，≤200 节，节间分页）或 per_record（≤100 个文件）；落盘全走 `FileTools.writeDocxDispatch`（与 write_docx 同一文件名闸、路径围栏、登记与画像，access=write 不过确认闸）。分页靠独占一行的 `<!-- pagebreak -->`（write_docx 也认）：`AiDocxExportService.markPageBreaks` 渲染前换哨兵段，`applyPageBreaks` 渲染后给下一段设段前分页。**地雷**：flexmark 把标题书签放在标题段之前的 body 层，找「下一段」必须跳过 `CTMarkupRange`，否则每页顶多出一个空分页段。护栏 `BatchDocumentToolsTest`（10×10 → 99 个分页且每页从标题起）。**每页认得出是谁（dev-board#1900）**：用了落款时每条记录必须带 `partyName`、每类落款必须含 `{{partyName}}`（缺了整批拒绝，0.92.0 真机里自然人落款只有「签字：____ 日期：____」，10 页里 4 页一模一样）；记录里给了值却没被这条的模板 / 所选落款 / 文件名引用的字段（如 `法定代表人`=王五）也整批拒绝——数据给了页面上必须有。护栏同上（`signatureBlockWithoutPartyNameIsRejected` / `givenRepresentativeThatIsNotPrintedIsRejected` / `everyPageNamesItsParty`）。
- **长文档全文审查与全文结论闸（dev-board#1902）**：0.92.0 真机审约 300 页合同（17.7 万字）时上下文只装下前 45356 字，模型派的单个 `dispatch_subtask` 读到一半撞 60k token 预算（整块作废），退回「抽样 + 定向检索」，漏掉「授权方 / 许可方」却宣称「术语前后一致」。两件事：① `tools/DocumentFullReviewTools` = `doc_review_full_text(focus)`：用 `DocumentAuditTools.readParagraphs` 读完全文，按条款切块（`CHUNK_CHARS=12000`，过 60% 遇「第X条/章」「Article/Section」就断，超长单段独占一块；每段恰在一块），每块正文**直接写进子 Agent 任务**（子 Agent 不自己读、scope 只给 `doc_get_paragraph`），工具内 3 线程并发 `SubAgentService.dispatch`，失败块重试一次；回执 JSON = `coverage{complete,paragraphs,chunks,reviewedChunks,failed[],statement}` + `issues[]`（带 chunk）+ `terms[]`（子 Agent 报的术语按**全文逐段确定性计数**、少见的排前、是否有「」定义）。≤40 块，更长的如实报覆盖不全。子 Agent 内禁用（防嵌套）；网页版 DENIED（W2）；Office 族 LOWA_ONLY。② `ReviewCoverageGate`（每个 RunGuard 一份）：`ContextAssemblerService` 截断活跃文档时经 `ContextTurnSink.activeDocumentTruncated` 告诉账本 → 闸；工具结果经 `dispatchTool` 记覆盖（`doc_review_full_text` 的 `coverage.complete=true`，或 `doc_get_document_text` 段号连续读到 `truncated` 消失）；收尾 3.38：没覆盖且回答有全文结论（前后一致 / 未发现其他问题 / consistent throughout…，前面紧挨「是否/建议/请…」不算，已写「仅就/已审部分/未审」算限定）→ 隐形纠正一次并放回 `review` 类目；3.75：纠正后仍这么说 → 回答末尾给用户如实提示。护栏 `DocumentFullReviewToolsTest`、`ReviewCoverageGateTest`、`AgentOrchestratorReviewCoverageTest`（真编排器 + 脚本模型，拔掉 3.38 即红）、`ContextAssemblerServiceTest` 截断回调。合同审查 skill 第 1 步写明长文档改用它、不许单个子 Agent 读全文或抽样充数。
- **doc_start_stream 打开失败清理**：新建模式下 `doc_open_file_sync` 回执带 error 时 `projectFileService.permDelete(刚建的 id, AGENT_USER_ID)` + 刷文件树（彻底删除、不进回收站：一份用户没见过、一个字没写的空文档）；删除失败只 log，回给模型的仍是打开失败的原因。
- **XML 1.0 非法字符**：`AiDocxExportService.stripXmlInvalidChars`（剔除 C0 控制字符但保留 \t \n \r、孤立代理、U+FFFE/U+FFFF；干净文本原样返回同一实例）挂在 `exportMarkdownToDocx` 落盘前、`PdfEditService.extractMarkdown` 逐页抽取后、`FileTools.writeDocxAtRoot` 解析前三处。docx4j 不替你挡。
- 护栏：`ComponentRequiredTest`（5 条新语义）、`AgentOrchestratorEditorBootingAndComponentStopTest`、`EditorBridgeBootingAndRunRegistryTest`、`GeneratedDocumentIdempotencyTest`、`AiDocxExportXmlCharsTest`；前端 `tests/optional-components/chat-gate.test.mjs`（生成中装完不重发）。
- **前端配套**（`useComponentRequired.js`）：`shouldAutoResend` 生成中（streaming）一律 false，不论卡片是否在前台；不重发时原消息挂成「待继续」（`pendingContinue()` / `continuePending({streaming})` / `dismissPending()`，`readyNotice(item, {canContinue:true})`，`onAction` 返回 `{installed:true, resent:false, pending:true}`），由 ChatInterface 渲染「组件已就绪，继续」按钮。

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
  **`GatewayException` 的 `unavailable()` 文案刻意没加标记**：`Kind.BUDGET_EXCEEDED`
  按设计「是可恢复的确认，不是失败」，一并标成失败会误伤它——要动先想清楚这一档。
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

## 回退与分叉（dev-board#779 K1/K18，审查 D-02/D-03/D-06/F4）

同一条历史上的两个动作，**共用一套定位键与同一个 fork 实现**，差别只有三处：复制到哪里为止、
标题后缀、原会话截不截断。

| | 回退（edit-and-resend） | 从此分叉 |
|---|---|---|
| 端点 | `POST /api/agent/history/rollback` | `POST /api/ai/conversation/{id}/fork`（带 body） |
| 服务 | `rollbackWithArchive` | `forkFromMessage` |
| 原会话 | 目标及其后**被删** | **一个字不动** |
| 产物 | 「… · 回退前存档」（整条） | 「… · 分支」（只到分叉点） |
| 确认框 | 有 | **没有**（非破坏，没有要用户承担的后果） |
| 收尾 | 回填输入框让用户改了重发 | 宿主切到新会话 |

### 回退 = edit-and-resend + 自动存档（K1）

`POST /api/agent/history/rollback`。一句话：**目标消息连同其后一起删，但删之前先把原路径整条存档**。

- **语义只有一种，两边同源**：前端把目标正文回填输入框让用户改了重发，所以后端也必须连目标一起删。
  改造前后端只删「严格晚于目标」的行、把目标留着（DTO 注释原文 `keep this one, delete newer`），
  于是库里留下「原始提问 + 改过的提问」两条连着的 USER 行——刷新页面那条本以为撤销掉的提问会复活，
  而 `ContextAssemblerService` 的历史栈直接读库，**模型会把旧要求也一起执行**。
  `api.js` 的 JSDoc 当时写的又是与后端字面相反的定义；三处（控制器注释 / api.js 注释 / 实现）现在同源，改一处要改三处。
- **删除判据是显示顺序 (createdAt, id) 的字典序**，不是单独的 createdAt：
  `ProjectAiMessageRepository.deleteFromMessageOnwards`。只按 `createdAt >` 会让与目标**同刻**落库的
  那条助手回复幸存（同毫秒、MySQL 秒级截断都造得出）；只按 `id >=` 则假设 id 与时间同序，
  fork / 镜像导入的行不保证。`@Modifying` 带 `flushAutomatically + clearAutomatically`——
  批量 JPQL 绕过一级缓存，同事务里前面刚 insert 的存档必须先落地，删完也不许有人从缓存读到已删行。
- **定位键有两个，`project_ai_message.clientRequestId` 是主角**（新增可空列，ddl-auto 自动建）。
  **主键在这里用不了**：`POST /api/agent/chat` 的回执由 `AgentInboxService.receipt` 在**控制器线程**上拼出，
  而 USER 行要等 `AgentOrchestrator.handleUserMessageInScope` 在 **turnExecutor 线程**上跑起来才落库——
  回执序列化的那一刻它还不存在；`input_applied` 同理（在 `claim` 里发，且发起的那条 POST 还显式压掉了它）。
  clientRequestId 反过来是**发之前就有**的，气泡从出生那一刻起就握着它。
  写入口是 `saveMessage(...)` 的**七参**重载（六参 = clientRequestId 传 null），
  编排器两处 USER 落库点都要带（`handleUserMessageInScope` 与 `applyPendingSteering`，
  后者取 `input.getClientRequestId()`）——漏了哪一处，那条路径发出的消息就回退不了。
  读侧 `GET /api/ai/history` 直接序列化实体，自动带上它，所以 live 与 replay 两种气泡共用同一个定位键。
- **`RollbackRequest.messageId` 是 String 不是 Long**：声明成 Long 时，前端自造的气泡 id
  （`msg-<毫秒>-<序号>`，`bubbleId.js`）会让 Jackson 在**进 handler 之前**就把请求拒掉，
  用户看到「回退失败: 服务器内部错误」，而前端的界面回退、回填输入框、刷新历史三步全部跳过。
  现在非数字走到 handler 里拿一句可读的 400；定位不到也是 400（`resolveRollbackTarget` 抛可读文案）。
  **跨会话的 id 一律当「定位不到」**，不回显它属于谁。
- **身份解析交给 `AuthController.getUserIdFromSession(sessionId)`，不许在端点里短路**：
  这里原本是 `sessionId != null ? … : null`，而 local-mode（整个桌面端）根本不发这个头，
  于是回退恒 403。这是与 D-02/D-03 彼此独立的第三个缺陷，同一个端点上。
- **存档在服务端、与截断同一个事务**（`ProjectAiMessageService.rollbackWithArchive`）：
  刻意不做成「前端先调 fork 再调回退」——那样存档失败时前端若照样截断，数据就真没了；
  服务端做，任何客户端（Office 插件等）走这个端点都有同样的保护。
  端点回 `{"status":"ok","archivedConversationId":"conv-…"}`，前端据此把 toast 换成「原对话已存为分支」。
- **`ai_conversation` 表不存在**，别去找：会话是隐式的（一组共享 conversation_id 的 `project_ai_message` 行），
  会话级元数据一律挂**首条消息**（`conversationTitle` / `sourceChannel` 就是这么存的）。
  K1 新增的 `parentConversationId` / `branchFromMessageId` 同样写在 fork 产物的首行，
  本批 UI 不展示，先落库是给 K18「从此分叉」把分支串成树用。
- **前端**：气泡上是 `dbMessageId`（history 回灌才有）+ `clientRequestId`（live 才有），
  两者都在 `createUserBubble` 里**预声明**（不预声明按仓里惯例不是响应式的）；
  `ChatInterface.rollbackLocator(msg)` 是唯一判据，返回 null 时回退按钮置灰并用
  `chat.rollbackUnavailable` 说明原因——**别让用户点一个注定失败的按钮**。
  **回填输入框必须 `await nextTick()`**：模板里有**两个** `ref="richInput"` 的 contenteditable
  （空状态的欢迎输入框、有对话时的底部输入框），回退到第一条时 bubbles 变空、两者互换，
  紧接着同步写 innerHTML 只会写进马上被销毁的那一个（表现：回退了但输入框是空的，原文没了）。
- 护栏：`ProjectAiMessageRollbackTest`（语义 / 定位键 / 存档先于截断 / 存档失败不截断 / 两次存档不撞号 /
  父子字段）、`AiAgentControllerRollbackTest`（字符串 messageId 的 400、两种定位键、无 session 头、403）、
  `AgentOrchestratorQuestionStopTest` 与 `AgentOrchestratorInboxTest` 各一条钉住两处 USER 落库点带上
  clientRequestId、`frontend/tests/chat-presentation-ui/run.mjs` 的按钮可用性一段。

### 从此分叉（K18）

`POST /api/ai/conversation/{id}/fork`，**可选 body** `{untilMessageId, untilClientRequestId}`。
一句话：**把「到这条为止」复制成一条新会话，原会话一个字不动**。

- **改造前普通对话里唯一的改写入口就是破坏式回退**（审查 D-06/F4）。fork 的服务端能力早就在了，
  但前端唯一的调用点是插件镜像只读会话顶部那条 `externalReadOnly` 说明栏里的「另起分支继续」。
  律师常要对同一份合同试两种改法再比较——试第二种就等于销毁第一种的全部过程与产物。
- **两个键都不给 = 老行为整条复制**，插件镜像那条路一行不改（`AiChatControllerForkTest` 钉住）。
  **body 整个可空**（`@RequestBody(required = false)`）：老客户端连 `Content-Type` 都不发。
- **截断判据是显示顺序 (createdAt, id) 的字典序 ≤ 分叉点**（`ProjectAiMessageService.cutAt`），
  与回退的删除判据互为镜像。只按 `createdAt <=` 会让与分叉点**同刻**落库的那条助手回复也跟过来——
  那恰恰是用户想岔开的那一答，而同毫秒落库、MySQL 秒级截断都造得出这种行；只按 `id` 则假设
  id 与时间同序，fork / 镜像导入的行不保证。
- **非数字 `untilMessageId` 回可读 400，与回退端点同口径**（前端自造的 `msg-<毫秒>-<序号>`
  说明这条消息还没落库）。定位不到（服务层抛 `IllegalArgumentException`）也是 400 —— 这个端点
  **不能让异常漏给 `GlobalExceptionHandler`**：那里对 `IllegalArgumentException` 回的是
  HTTP 200 + `code=1`，而 `api.js` 的 `request` 只在 HTTP≠200 时取 `res.data.message`，
  用户会看到一句无关的通用报错。
- **列表角标**：`findConversationSummaries` 尾部加第七列 `parentConversationId`（取**首条**消息的，
  与 `sourceChannel` 同款——本仓没有 `ai_conversation` 表，会话级元数据一律挂首行）。
  父标题由新增的 `findConversationTitleCandidates(ids)` **一次批量查回**（父会话不一定在这一页里，
  逐条查是 N+1），取标题口径与 fork 一致：storedTitle 优先，没有就用用户第一问。
  服务层落成 `parentConversationId` / `parentTitle` 两个字段，`project-overview.vue` 的
  `convBranchLabel` 渲染「分支自 …」；**前端不许再清洗一次**（仓里已有两套并行漂移的正则）。
  父会话查不到标题时只说「分支」，**绝不拿父会话的正文当标题显示**。
  **只加在 `/api/ai/conversations`（AI 面板历史下拉）这一条通道上**，项目概览页那条
  `findProjectConversationSummaries` 未动——两条通道的 SQL / 鉴权 / 返回形状本来就不同。
- **前端**：`ChatInterface` 用户气泡 footer 里 `.branch-btn` 排在 `.rollback-btn` **左边**
  （不销毁任何东西的动作应该先被读到），可用性判据同为 `rollbackLocator(msg)` ——
  两者用的是同一套定位键，**置灰必须同步**，否则会出现「回退不可用、分叉可用，点了照样失败」。
  点击**不弹确认框**，只 `emit('fork-from-message', {conversationId, messageId, clientRequestId})`；
  宿主 `project-overview.vue` 的 `branchConversationFromMessage` 走的是
  `forkPluginConversation` 同一条切换路（先 `fetchChatHistory(true)` 刷列表，再 `loadHistoryChat`
  ——列表里要先有这条新会话，`loadHistoryChat` 才查得到它的 `sourceChannel`，本地分支恒 null 即可写），
  并带同一条竞态防护（等 fork 的间隙用户切走了会话就不抢占）。
- **两个按钮的区别写在 `title` 里**：`chat.rollbackBtnTitle` 说「这条及之后的内容会从当前对话移除」，
  `chat.branchBtnTitle` 说「当前对话保持不变」。回退确认框里那句
  `chat.rollbackArchiveNote`（存档会出现在「近期对话」）保留不动。
- 护栏：`ForkConversationBranchTest`（截断到分叉点 / 原会话不动 / 父子字段 / 标题后缀 /
  两种定位键 / 连点不撞号 / 不给截断点仍整条复制 / 列表角标两条）、
  `AiChatControllerForkTest`（无 body 兼容、两种定位键、非数字 400、定位不到 400、403）、
  `ConversationBranchSummaryQueryTest`（真 H2 跑那两条 JPQL）、
  `frontend/tests/chat-presentation-ui/run.mjs` 的分叉按钮一段。

## 辅助模型、子 Agent 与身份作用域（2026-08 供应商三档改造）

- **辅助模型（便宜档）**：`ChatModelFactory.getAuxChatModel()` 是「用户看不见但每轮都在跑」的调用的唯一入口，
  模型 ID 解析链 `system_setting ai.auxModel → yml ai.aux-model`，非白名单抛
  `FeatureNotConfiguredException(feature="ai-aux-model")`（不静默回落）。已接的调用点：
  AgentOrchestrator 起标题、ConversationSummarizer 完整摘要与快速摘要、MemCellExtractor 抽取、
  AgenticRetriever 查询扩展（deep_search）、AutoTaggingService 自动打标签。**新增此类内部调用一律用它**，
  不要写死模型 ID、也不要 `getChatModel(null)`（那会落到主模型/默认模型上）。
- **模型 ID 的解析口径**：`AuxModelResolver`（`service/ai/AuxModelResolver.java`）
  ——`auxModelId()` 与 `subAgentModelId(ymlValue)`。记账必须带模型 ID：传 null 会落成 `"default"`，
  且 `AllowedModels.fromId(null)` 为空会把估算成本算成 0（token 数对、钱是 0）。
  ChatModelFactory 里还有一份同源解析，待收口成调用本类。
- **子 Agent 模型**：`system_setting ai.subagentModel → yml ai.subagent.model → 辅助模型`。
  留空**不再继承父会话**（长程任务的子任务跟着主模型跑最烧钱）；非白名单在 `dispatch` 起跑前
  拒绝派发并返回可读中文提示（不静默回落——failover 链踩过同一个坑）。
- **子 Agent 数值自洽**（SubAgentProperties 默认值，yml 若显式写了值会覆盖它，改默认要同时改 yml）：
  `timeout-seconds=630` 必须 > 单次 LLM 读超时 600s（`ai.model.open-router.timeout`），
  否则等待方先放弃而 `future.cancel(true)` 打不断阻塞的 HTTP 读，子 Agent 照样烧完 token 结果被丢弃；
  `token-budget=60000`（×chars-per-token 2.0 = 120000 字符）要能装下至少两个满额文件
  （单文件上限 50000 字符），原来 30000 会让「读一个文件」吃掉 5/6 预算。
- **记账**：子 Agent 每轮的 `response.tokenUsage()` 与上面那批辅助调用都落 `token_usage`
  （归属主会话的 project/conversation/user；辅助调用的 userId 取 PlatformAiUserScope）。
  此前 sub-agent 一行账都没有，花费被整块折进下一条主循环记录——总额对、逐条归属与逐模型分布错。
- **平台通道身份（PlatformAiUserScope）的跨线程红线**：作用域在 taskExecutor 线程建立，
  而流式回调线程、LLM 重试定时器线程、子 Agent 线程池都不继承它。现有三处重建：
  ① `ToolRegistry.execute` 按 `ctx.userId()` 重建（覆盖所有工具，含 deep_search 内部的 LLM 调用）；
  ② `AgentOrchestrator` 的 `setOnComplete`/`setOnError`/重试定时器；
  ③ `SubAgentService.dispatch` 按 `parentCtx.userId()` 重建。
  漏一处的表现是云多租户下抛 AccountException「本次 AI 调用未携带用户身份」，
  而编排器把它当「平台通道不可用」终止整轮——与真实原因无关的提示。
  护栏：`PlatformScopeCloudMultiTenantTest`（真实 PlatformAiChannel + strictMultiTenant 形态）。
- **地域拒绝的故障转移**：`setOnError` 里 `kind.requiresRegionAgnosticFailover()` 为真时，
  候选经 `nextFailoverModel(..., regionAgnosticOnly=true)` 收窄成 `Region.GLOBAL`
  （境内切到另一个国际档只会再撞一次 403）；收窄后无候选就走终态处置，
  错误载荷经 `LlmErrorClassifier.taggedErrorMessage` 带上 `AI_REGION_BLOCKED` 供前端换中文文案。
  因此 `ai.failover.models` 里至少要有两个 Region.GLOBAL 的模型，否则这条链形同不存在。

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

## 2026-09-07 实测回归（B4/B7）

- 活跃文档提醒在中英两路明确要求新表整表 `doc_insert_table(rowsJson)` 一次提交，再做合并/格式，避免逐行写表耗尽 30 步；不放大全局步数限制。
- 回答菜单「插入当前文档」复用 LOWA `stream_insert({text, complete:true})` 富文本路径，单命令冲出尾表；拒绝并行 Agent 写入，失败不显示成功。覆盖 `tests/project-home/ai-message-insert.test.mjs`；worker 契约见 ai-doc-bridge。

## 超时与失败收尾补充（2026-09-15，dev-board#650）

SSE 建连只等待响应头15秒，已有长流不套这个上限；发送中初次连接失败也必须reject。停止先结束本地等待，再独立用10秒请求确认后台取消，失败不能写“已停止”。模型generate同步抛错走handler.onError同一终态闸，工具准备/本地压缩完成才启动首字看门狗。验证见 `agent-stream-connect/abort` 和 `AgentOrchestratorFailoverFlowTest`；完整矩阵与成本流程见 `docs/dev-notes/ai-timeout-cost-audit.md`。

## 参考来源工具 ref_*（2026-09-18，dev-board#717-720）

spec `docs/superpowers/specs/2026-09-18-addin-cross-file-design.md`。Office/WPS 任务窗格的会话多了四个工具：读别的文件、改**另一个打开着的**文档。插件那一侧（心跳、`read_for_reference`、修订记录）见 office-addin.md「跨文件读写」节；桌面端那一侧见 mobile-sync.md「桌面端常连与参考读取」节。

### 关键文件

- `service/ai/tools/ReferenceTools.java` — 四个 `@Tool`，唯一后端入口。
- `service/ai/ref/ReferenceSourceService.java` — 按 ref 前缀分派 + 合并清单 + 统一截断与错误包装。
- `service/ai/ref/{RefSource,RefQuery,RefEntry,RefSourceException}.java` — 来源接口与数据形状。
- `service/ai/ref/{OpenDocSource,DesktopSource,CloudProjectSource,CaseLibrarySource,GitProviderSource}.java` — 五个来源。
- `service/ai/ref/CaseRefClient.java` — 案件库内部口的出站客户端；`controller/internal/InternalRefController.java` 是案件库那一侧的入站端点（见 version-control.md）。
- `service/addin/PaneRegistry.java` + `controller/addin/AddinPaneController.java` — 窗格登记簿与心跳/告别端点。
- `service/addin/{GitProviderClient,GitTokenCipher}.java` + `controller/addin/AddinGitLinkController.java` + `model/entity/AddinGitRepoLink.java` — 关联 GitHub/Gitee 仓库。
- `service/file/ProjectFileTextExtractor.java` — 从 `FileTools.extract_file_text` 抽出的抽文字路由，现在**六个**使用方共用（`extract_file_text` / `read_document`(dev-board#800) / 文件夹上下文 / 云端项目来源 / 桌面端参考读取 / `litigation_timeline_start`(dev-board#1065 T-24，原先直接用 DocumentTextService，扫描件抽不出字还把模型指去桌面端专属的 pdf_to_word)），并在这里挂着 `ProjectFileTextCacheService` 落库缓存。
- 改：`OfficeBridgeService.executeOnPane`、`ClientCapabilityService.isToolVisible`、`ContextAssemblerService` 的 Office 末位硬规则、`ProjectFileService.{findByRelativePath,listRelativePaths}`。

### 工具契约

| 工具 | 参数 | 说明 |
|---|---|---|
| `ref_list` | `query`（文件名关键字，可空）、`source`（`open`/`desk`/`cloud`/`case`/`git`，可空 = 全部） | 每行一条 `ref \| source \| path[ \| host][ \| openable]`，总数 ≤100 |
| `ref_read` | `ref`、`locator`（可空） | 纯文本，≤200,000 字符，截断标注 `...(截断)` |
| `ref_edit` | `ref`（必须 `open:`）、`command`、`argsJson` | 把 office_* 命令下发到那个文档自己的窗格 |
| `ref_open` | `ref`（必须 `desk:` 且 LIST 标了 `openable`） | 请桌面端用系统默认程序打开该文件，**只限文档类扩展名**（见 mobile-sync.md 地雷 12b） |

- **ref 是不透明串，模型只复制不构造**：`open:<paneId>` / `desk:<deviceId>:<projectKey>:<path>` / `cloud:<fileId>` / `case:<remoteProjectId>:<path>` / `git:<repoLinkId>:<path>`。`desk:` 的 path 可含 `:`，**只按前两个 `:` 切**（`DesktopSource.split`）；`case:` / `git:` 只按第一个切。
- **userId / projectId / conversationId 由 ToolRegistry 的 `SERVER_CONTEXT_PARAMS` 强制注入**，模型传的同名值一律被覆盖——否则拿别人的会话或项目当参考来源就是一行参数的事。
- **`ref_*` 只对 OFFICE 会话可见，且这是显式写出来的**：`ref_` 不属于 `doc_/sheet_/slide_/office_`，按 `isToolVisible` 的前缀规则会落进「所有会话可见」，所以那里加了一条 `toolName.startsWith("ref_") → capabilityOf == OFFICE`。LOWA 会话已有项目文件工具，不引入。护栏 `ClientCapabilityServiceTest`。
- **`RealToolBeans.instantiateAll()` 已补上 `ReferenceTools`**（那份清单必须与生产 `AgentToolComponent` 集合同步，见上文 TodoTools 的旧坑）。回放用例默认 LOWA 会话，既有可见工具集不变。

### 分派与合并（ReferenceSourceService）

- **顺序固定 `open → desk → cloud → case → git`**（`ORDER`，构造时按它把来源装进 `LinkedHashMap`）：模型读到的清单顺序就是「离用户最近的先来」。
- **一个来源失败只并列一行 `[scheme] 不可用：…`，不让整份清单失败**。非 `RefSourceException` 的运行时异常**不把 message 带给模型**（可能夹带上游响应片段），只记异常类名、回一句「暂时无法访问」。
- **`available(q)` 为假的来源整块跳过**：国际站没配案件库、这个人没绑官网账号、这个项目没关联仓库，都属于「这个来源在此上下文不存在」，不是错误，清单里不添噪音行。
- **`read` 的统一收尾**：空白正文换成「该文件没有可读取的文字。」；超上限走 `cap()`——**不把代理对切成半个字符**（生僻字/emoji 落在边界上会变乱码）。`edit`/`open` 的空白结果换成一句「无法确认操作是否完成」。**工具输出永不为空串**（`ToolExecutionResultMessage.ensureNotBlank` 那条地雷）。
- **只有 `open:` 可写**（D 决策）：`RefSource.edit` 的默认实现直接抛「该文件没有打开，不能直接修改」，其余四个来源一个字都不用写。
- **未打开的来源带 `locator` 时**走 `RefSource.withLocatorNote`：在全文前面加一句「未打开的文件无法按页定位，以下为全文。」——**悄悄忽略 locator 会让模型把全文当成「第 3 页」来引用**。正文为空时原样返回空白（给空白加抬头等于告诉模型「这份文件的全文就是空的」）。

### 跨窗格下发（OpenDocSource + OfficeBridgeService）

- `executeOnPane(target, command, args, origin)` 复用既有 pendingRequests/CompletableFuture，**发往目标窗格当前的 conversationId**，载荷多一个 `origin: {paneId, docName, conversationId}`。`OfficeResultController` 的归属校验一行未改。
- **「窗格还在不在」只看心跳，不看 SSE 有没有 emitter**（2026-09-20 修）。后端每轮结束都主动关掉 SSE 流（`AgentOrchestrator` / `AgentStreamHandler`），窗格要退避 1~30 秒才重连——一个开得好好的窗格在这段空档里就是没有 emitter 的。按 emitter 判活会把这段空档诬成「请在该文档里打开 AI WorkDeck 窗格」，而用户正看着那个窗格。本窗格的 `executeOfficeCommand` 从来不这么做：`client_action` 进补发缓冲，重连时按 Last-Event-ID 补回去（dev-board#287）。真正关掉的窗格由 `PaneRegistry` 的 90 秒心跳过期兜住，`OpenDocSource.target` 在这之前就报「窗格已经关闭」。
- **origin 必须有**：B 窗格靠它判定「这是跨文档写入」并强制标修订，缺了它的写入到了 B 那边会被当成本窗格自己的操作，痕迹保证就落空——所以发起方窗格还没登记上（心跳未到）时也照样给 origin，`docName` 兜底成「另一个文档」。
- **读取超时的文案要换一句**：通用超时文案开头是 `OfficeBridgeService.TIMEOUT_PREFIX`（`操作超时`）、后半句写的是「请不要直接重试这条写入命令」，那是给写入的；`OpenDocSource.read` 认这个前缀并换成读取版文案。**改超时文案时开头必须仍是这个常量。**
- **撞会话的窗格既不列也不下发**（`OpenDocSource.requireAddressable` / `unaddressable`，读写两条路都过）。下发是按 conversationId 推 SSE 的，「两个窗格但同一条会话」在通道上分不开——命令落到当时占着 emitter 的那个窗格，读回来的是**另一份文档**的正文却顶着目标文档的名字，沿途无人报错。三种成因都要挡：目标就是自己（回「这是当前文档本身，请直接用 office_* 工具」）、目标与发起方撞会话、**目标与另一个第三方窗格撞会话**（与发起方无关，只看 `PaneRegistry.panesOfConversation(target.conversationId).size() > 1`；两份**未保存**的新文档就是这个形状）。后两种点名目标文档、让用户去那个窗格点「新对话」。插件侧的会话键已按「项目+宿主+文档」分（见 office-addin.md），这里是兜底。
- **发起方认不准就不署名**：`PaneRegistry.paneOfConversation` 在一条会话挂着多个窗格时返回 empty（不再 `findFirst` 随便挑一个），`origin` 于是退回通称「另一个文档」。挑错的代价是 B 的修订记录与横幅把这次修改署到**另一份文档**头上。护栏 `OpenDocSourceTest.{twinPanesOnAThirdConversationAreNeitherListedNorAddressable,ambiguousCallerIsNeverAttributedToTheWrongDocument}`、`PaneRegistryTest.twoPanesCanShareOneConversationAndThenNeitherIsTheOne`。

### 末位硬规则改写（ContextAssemblerService）

dev-board#285 那条「**本会话能直接编辑的只有上面这一份打开的文档**」（病灶：模型说「PPT 不在可编辑列表中」却把内容写进了当前 Word）现在改写为三句，仍挂 Office 分支**末位**（约束放前面会被弱模型无视）：可读任何参考来源（`ref_list` → `ref_read`）；可经 `ref_edit` 改其他**打开着**的文档，且只改用户要求的那一份、**绝不把本该写进那个文件的内容改写进当前这份**（原病灶的禁令原样保留）；**未打开的文件一律不改**，桌面端项目里的可用 `ref_open` 代为打开，然后停下来等用户。**中英两版逐条对应**（中文版内联在 `assemble()` 的 OFFICE 分支里，英文版在 `activeDocumentGuidanceEn`），护栏 `ContextAssemblerServiceTest` 的「跨文件读写的硬边界」两条（三类宿主 × 中英，且断言它仍排在纯文本约束之后、活跃文档正文之前）。

### 已知地雷（参考来源面）

1. **登记簿全是进程内存**（`PaneRegistry` / `ReferenceRequestStore` / `DesktopStreamService`），前提是**单区域单 JVM**（北京、新加坡各一个实例）。横向扩容要先做粘性路由 + 共享登记簿，本设计没做——加实例会让「B 窗格连在另一台上」表现成「窗格没连着」。
2. **心跳登记要在写入时顺带清过期**（`PaneRegistry.heartbeat` 里的 `purgeExpired`）：窗格每次载入换一个 paneId，只在 `list()` 里清的话，从不发起跨文档读取的账号下会一直堆着没来得及告别的旧窗格。
2b. **心跳里的 `conversationId` 不信任请求体**（`AddinPaneController` 的 `canUseConversation`，与 `OfficeResultController` 同一条线）。登记簿是跨窗格下发链路上**唯一**一处 conversationId 来自客户端的地方——`executeOnPane` 直接往 `target.conversationId()` 那条连接推 `client_action`，`OpenDocSource.target` 只校验 paneId 在**调用者自己**名下（那是调用者自己造的）。不校验的话，任何登录用户把别人的 conversationId 登记到自己名下，`ref_read`/`ref_edit ref=open:<自己的paneId>` 就落到别人开着的文档上；结果回传那一闸也拦不住，受害者自己的窗格是合法投递者。护栏 `AddinPaneControllerTest.heartbeatWithSomeoneElsesConversationIsRejectedAndNotRegistered`。没带会话 id 的心跳照常登记（窗格只是暂时不可被下发）。
3. **参考材料的正文一个字都不许进日志**：五个来源 + service 的日志只记 scheme / 长度 / 耗时 / 异常类名。git 那条尤其严——**Gitee v5 的令牌在查询串里**，把 URL 或上游响应体拼进 message 就等于写进一次日志（`GitProviderClient` 的类注释把这条写死了）。
4. **参考材料不计费**：不走 `TransferBillingClient`，与整份文件的 PULL/PUSH 账目完全分离。**OCR 也算计费**（2026-09-20 修）：平台代采档的 OCR 按页扣 Credits，所以参考入口（`ProjectFileTextExtractor.extract` / `extractBytes`）走到 OCR 分支时改为回一句「参考读取不做文字识别，请先在工作台里识别」，而不是默默扣钱——`legal/PRIVACY.md` 中英两版都写着参考材料「不产生 Credits 扣费」。
5. **`ProjectFileTextExtractor` 是从 `FileTools.extract_file_text` 抽出来的同一条路由**（图片直接 OCR / PDF 先抽文字层抽不出才 OCR / 其余 Tika，dev-board#396 口径；文字层判据 `PdfTextLayer.isUsable`），dev-board#800 起 `read_document` 与文件夹上下文也走它；**但只有工具入口 `extractText(pf)` 真走 OCR**，两个参考入口按上一条拒绝（**缓存命中除外**——返回一条早先由 OCR 得到的正文不花钱，正是 NEEDS_OCR 那句话许诺的结果）。改它等于同时改 `extract_file_text`，`ExtractFileText*Test` 与 `ProjectFileTextExtractorTest` 要一起跑。OCR 的「[System: …]」形态失败一律转成 `OcrFailedException`，**绝不能被当成正文**。
6. **`cloud:` 的 fileId 是模型抄来的参数**：读之前一律 `ProjectFileAccessService.canRead`，判不过与「不存在」回**同一句话**，不回显别人项目的文件名。`case:` / `git:` 同理。

### 验证（参考来源面）

```bash
cd backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q test -Dtest='ReferenceSourceServiceTest,ReferenceToolsTest,OpenDocSourceTest,DesktopSourceTest,CloudProjectSourceTest,CaseLibrarySourceTest,CaseRefClientTest,GitProviderSourceTest,PaneRegistryTest,AddinPaneControllerTest,AddinGitLinkControllerTest,GitProviderClientTest,GitTokenCipherTest,OfficeBridgeCrossPaneTest,ClientCapabilityServiceTest,ContextAssemblerServiceTest,ProjectFileTextExtractorTest,ProjectFileServicePathTest'
```


### 2026-10-11 问题卡与本轮文件成果（dev-board #1200–1202）

- 普通对话和插件/技能共用 ContextAssemblerService 的末位交互契约：确需用户决定或补充信息才提问；AGENT 调 `ask_user`，无此工具的 ASK/PLAN 用既有 `<question>`。不得把普通正文中的 A/B 选择正则转成授权卡。QuestionCard 的兼容问题也能在卡内输入/提交，结构化回答仍保留服务器 question id；已回答历史不可再次提交。
- ProcessCard 只隐藏 `litigation_reference`、`list_tools`、`use_skill` 的内部原始输出；业务文件内容和用户要求的代码答案仍可展示，不全局剥除 Markdown 代码块。
- `file_change` 携带 conversationId、clientRequestId、assistantMessageId；前端按原请求/持久消息匹配，已知但不匹配的事件不能塞当前气泡。ConversationFileChange 新增可空 fileId/projectId/assistantMessageId，历史旧行仍保留独立入口，不冒充新一轮计数。RootBubble 末尾成果与本轮改动/新增数使用同一去重口径。
- FileChangeTurn 随助手段创建，锁内绑定真实消息 ID、排队保存和去重；子 Agent listener 冻结此对象，超时后工具真实成功返回仍可归原段。待存队列与去重同锁，保存失败保留待存、后续保存/重复回执重试。无法确认的 ID/外项目/已删除/目录不生成文件成果。
- 子 Agent 接收可信 activeFileId；成功 doc_open_file/doc_start_stream 或打开新编辑文档的 doc_start_stream/sheet_create_file/pdf_to_word 才更新当前文档身份，普通 write_file 不切换。确认产物经 listener 即时上报，同时保留子任务结果快照；部分失败保留此前真实成功文件。
- 回归：chat-turn-files.test.mjs、question-card-response.test.mjs；ConversationFileChangeServiceTest、AgentOrchestratorFileChangeTargetTest、ContextAssemblerAskUserTest、SubAgentServiceTest。

### 2026-10-26 随手工作区与跨项目只读调取（dev-board#1479）

- **跨项目只读上下文芯片**：`AiAgentController.ContextItem` 新增可选 `projectId`、`projectName`、`readOnly`（前端 `chatMode.buildCrossProjectContextItem`、`chatContextLimits.normalizeContextItem`、`chatAttachments`、`useAgentStream` 全链路保留；`ChatInterface.vue` 渲染 `@项目名 / 文件名` 徽标与 `attachCrossProjectFile` / `sendQuickPrompt` 入口）。`ContextAssemblerService` 对跨项目或只读附件在 `<file>` 标签上附加 `project="..." readonly="true"` 属性。
- **所有工具共用一道项目闸（`ToolRegistry.worksOnProject`，dev-board#2644）**：`doExecute` 每次调用现查「这个人是不是会话项目的工作成员」（有读权限且不是客户角色），新工具不必自己记得查；对话中途移出或改角色立即生效。没有项目或没有用户的上下文放行，由工具自己处理。跨项目读仍要走下一条。
- **工具里再调工具（同一线程嵌套，如 `MeetingTools.callPlugin`）**：`ToolRegistry.doExecute` 装填的线程上下文（`ToolContextHolder`、`ProjectContextHolder` 的项目 / 会话 / 用户 / 可读范围、`PluginHostFactory` 的当前调用）里层结束时还原成外层的，最外层结束时清空；是不是嵌套看进入时 `ToolContextHolder` 有没有值。多装填一项，`outerCallContext` 与 `clearCallContext` 都要加上。假注册表不清上下文，测这类工具要用真 `ToolRegistry`（`ToolRegistryNestedCallTest`、`MeetingTranscriptThroughRegistryTest`）。
- **读写权限分流（`ToolFileGuard.rejectIfCannotRead`）**：写/改/删/移类工具继续严格使用 `ToolFileGuard.rejectIfOutsideProject(file)` / `inProject(...)` 锁定当前 `projectId`，查不到与在别的项目里都回 `notInProject`；只读链路（`LegalTools.read_document`、`FileTools.extract_file_text`、`ContextAssemblerService.loadVisionAttachment`、`FileContextLoader.buildFolderContextInternal`）改走 `ToolFileGuard.rejectIfCannotRead(file, fileAccess)`——文件属于其他项目时按 `ProjectFileAccessService.canRead` 判断，与资源管理器、下载、正文搜索同一套规则；列多份文件用 `readFilterForProject`（一个项目只查一次）。不要改回单独的 `hasReadPermission`。拒绝时回 `ToolFileGuard.notFound`，与查不到同一句。新注入协作者均采用 `@Autowired(required = false)` + setter，保持既有构造器签名不变。
- **跨项目文件检索工具（`FileTools.search_across_projects`）**：按文件名关键字检索当前用户全部可读正式项目（`projectService.getUserProjects(userId)`，不含 `LOOSE_FILES` 与 `SCRATCH`）中本人可读（`readFilterForProject`）的未删除文件，返回 `[项目: <name> (projectId=<pid>)] <path> (fileId=<fid>, type=<ext>)`，归入 `ToolDisclosurePolicy` 的 `"files"` 类目。
- **回归**：`ScratchProjectAndCrossProjectReadTest`、`frontend/tests/project-home/chat-mode.test.mjs`。

## 手机个人助理与云摘要（2026-10-27，dev-board#1540/#1541）

- `controller/MobileAssistantController` + `service/mobile/MobileAssistantService` 提供独立 `/api/mobile/assistant/*`，不改变桌面 `/agent/chat` 或 IM 助理。认证仍为 `X-Session-Id`，响应统一 `{code:0,data}`。无需选择项目，所有项目/来源读取由服务端按当前账户及 `(deviceId,projectKey)` 目录归属核验。
- 三份账户私有实体：`MobileAssistantConsent`、`MobileProjectSummary`、`MobileAssistantTurn`。云备份同意**不等于**AI处理同意；需有效订阅、既有备份同意，再通过 `PUT /settings {enabled,consentVersion:"2026-10-27"}` 一次性开通。关闭在本地事务中删除摘要和对话，账单服务不可用仍可完成关闭；返回 `subscriptionAvailable:false`，不把故障解释为免费账户。原文件继续按备份协议管理。
- 桌面推送 `PUT /snapshots {deviceId,projectKey,projectName,sourceUpdatedAt,context}`，`sourceUpdatedAt` 必须带时区，`context` 仅项目档案及待办，最长24000字。项目名以该账户目录记录为准，内容hash由服务端计算。PUT与GET返回同一公开摘要/来源形状，来源含context和所有当前备份的readForSummary，内部指纹不混入摘要响应。不另推第二份文件正文；云端通过 `MobileBackupService.content` 读取已有备份，`ProjectFileTextExtractor.extractBytes` 只抽现有文字，不自动OCR。每份摘要最多读20份/每份12000字、材料总量达6万字即停（dev-board#1898），并明示覆盖缺口；模型期限按材料量90–150秒（低于桌面PUT的3分钟），超时回本地化 code=1「将在下次同步时自动重试」，不当场重试（可能已计费，桌面下轮同步自然重推）；文字生成走请求用户的 `PlatformAiUserScope` 与 `getPlatformChatModel`，无内容时明确等待，不调用模型编造。
- 模型工具只给项目摘要索引、摘要/来源读取和既有法宝/企查查6项白名单。索引 `search_project_summaries(query,offset)` 每页20项带total/nextOffset；`read_project_summary(summaryId,offset)` 返回完整摘要及每页20份当前来源，含未参与摘要的其余备份与 `context` 来源；`read_project_source` 以12000字分页正文。内部分页JSON不截断；原始文件和项目内容均作不可信资料，不接任意URL、用户id或桌面写工具。模型最多5轮、10次工具调用；达到上限据实结束，不能声称全案已读。
- `POST /chat {conversationId?,requestId,message}` 在账户同意行锁下受理。同一requestId的running回执不再起模型，completed返回原回答，确定failed可重试同id及原问题；新问题不能复用旧id。失败前已发生的模型/外部查询可能有费用，不承诺失败免费。`GET /requests/{id}` 返回相同 `status/conversationId/requestId/answer/sources` 结构；客户端未知结果先查/重试原id，running不显示空回复；轮询将超过15分钟的遗留running在锁内标记failed，允许原id恢复。内部attemptRevision在每次重试递增，旧尝试迟到后不得覆盖新尝试的成功/失败状态。对话暂按最近20轮回放。
- 模型返回、历史与重复请求回放均复验开通revision、项目目录和备份指纹。连续追问继承已送入模型的历史来源，哪怕本轮没有新工具调用也再次校验；正文读取前冻结来源指纹、读完后核对实际字节SHA256并再验，防止读取中材料替换。权限与版本复验走标量查询，避免HTTP持久上下文缓存旧consent、备份授权或来源元数据。撤销项目后旧回答不再回放；材料变化时不把旧摘要当最新事实。来源带截至时间、摘要生成时间及ready/stale状态。客户端轮询必须在退出/换账户/关闭助理时停止。
- **今天/日程/待办（dev-board#2529）**：只读工具 `read_calendar(from?,to?)` 读现有日程镜像 `MobileCalendarService.events`（在 `tx` 内调用；日程同意、`quota.canRead` 与账户目录过滤都在那里，助理不另读快照表）。默认今天，范围≤31天；返回范围内事项（≤50）、逾期未完成（≤10）、范围后最近未完成（≤10），每项只给日期/星期/时间/项目名/标题/状态，不给文件名与内部ID；`lastSynced` 是日程时区的本地时间（模型会把 UTC 当本地时间读错）。日程同步关闭时返回 `available:false, reason:calendar_sync_off` 和「手机 App『日程』页开启」的说明，不带任何日程数据。系统提示写入当前日期、星期、时刻和时区（取镜像事项的 `timeZone`，没有则 `ai.account.resolved-site`：intl→UTC，其余 Asia/Shanghai），并要求今天/日程/截止/待办先调 `read_calendar`、今天无事直说再列最近事项、回答语言跟随本轮提问（另附英文一句，否则 DeepSeek 对英文问题仍答中文）。`search_project_summaries` 非空 query 零命中时结果带 `hint` 让模型用空 query 重列。日程读取不进 `sources`，响应结构与 OpenAPI 不变。告示依据：`NOTICE` 已写明「待办」会发送至AI服务商。
- 回归 `MobileAssistantServiceTest` 使用真实H2、备份文本和真实OpenAI HTTP客户端连接本机脚本响应，覆盖多租户、独立同意、关闭时故障、并发幂等/失败重试、22项目分页与第21份文件读取、禁写、撤权历史与连续追问、读取中材料替换、英文请求文案、6项外部工具账户scope转交、遗留请求迟到结果及真实EntityManager缓存中的并发撤权；这不等于真实线上模型质量、第三方付费查询、正式手机包或生产跨端验证。

### 2026-10-27 消息助手上下文与默认入口（dev-board#1533）

- 项目助手快捷入口默认私聊；显式 `private: false` 仍开群聊，已有群聊不吞掉私聊入口。用户本次明确选择「默认私聊自动带入本机项目上下文，群聊只用共享资料」。
- 本机私聊走 `ImScopedAgentHost` 的项目身份核验，再由 `ImPrivateProjectContext` 按当前/已打开真实文档候选与问题题名相关性读取最多4份、每份6000字。宿主 `messageContextFileIds` 仅提供最多两个真实文件 ID，PluginPane 覆盖插件自给候选；文件仍须属于当前项目并通过 ACL。不能把文件目录当作已读取正文。
- 云项目群经 `ImSharedProjectContext` 只读向客户开放、全部当前有权成员可读的材料；提取后、模型生成后及提交前复核。团队/律所助手仅读对应共享记忆，最多尝试3份；不注入本机私聊材料。
- 验证：66项后端合成数据测试，包括排序第7的起诉状命中、正文进入模型请求、跨项目 ID 拒读；前端默认入口与真实 iframe 沙箱验证。没有调用真实付费模型或将用户截图中的案件材料发送给测试服务。

### 2026-10-28 Harness² 运行期自愈、独立核验与零打扰自动自进化（dev-board#1481）

- **运行期双层归因与静默自愈（`service/ai/harness/HarnessDiagnosticService`）**：区分 `INVARIANT`（`EXPAND_TOOL_CATEGORY` 动态展开工具类目、`ANCHOR_PROBE_RECOVERY` 强制回读探针）与 `DOMAIN`（`MOUNT_DOMAIN_SKILL` 动态挂载领域技能、`CLARIFY_WITH_USER` 事实缺失澄清）。自愈处方在后台注入编排循环，**不在 `ProcessCard.vue` 内联渲染底层归因诊断块**，避免向用户暴露内部工具名与工程术语。
- **零打扰自动判断自进化（`service/ai/harness/HarnessEvolutionService`）**：
  1. **过滤底层运行期噪音**：`EXPAND_TOOL_CATEGORY` 与 `ANCHOR_PROBE_RECOVERY` 属于单轮内部工具调度机制，`isEvolvableSelfHealing` 一律跳过，绝不写入 `topics/harness-evo-*.md` 污染用户记忆。
  2. **学到的只留在当前案件（dev-board#2816，2026-12-26，取代原来的自动判定范围与自动升格）**：三类信号一律写 `project` 记忆，不看内容猜「是不是通用」，不自动写 `user`、不自动注册 `user-evo-*` 技能；没有项目、或在隐藏工作区（随手对话、独立文件、助理）里不学；本案写不进去就不学，**不回落到个人记忆**。用到所有案件、变成技能只走用户自己选的接口（`/scope`、`/promote-skill`）。以前学到的不动。
     **地雷（2026-11-12 office-tier1 O12）**：`SELF_HEALING_RECOVERY`
     的规则是 Harness 固定处方模板（「停止盲目重试，调用 ask_user」「已挂载技能 X」），只留记忆记录、不自动注册技能；
     挂载 `user-evo-*` 技能本身的 `MOUNT_DOMAIN_SKILL` 不算可沉淀信号。此前一句带「」的 PPT 指令链式生出 15 个只会互相指路的
     同名技能，下次提到触发词就注入「先问用户」。测试：`HarnessEvolutionServiceTest` 末两例。
  3. **对话流零打扰**：`RootBubble.vue` 不挂载 `HarnessEvolutionCard`，不在对话流弹出让用户三选一的卡片；用户可随时在「我的记忆 / 项目记忆」面板或 `/api/agent/harness/evolutions` 查看与回滚。
- **收尾 Challenger 独立核验（`service/ai/harness/VerificationHarness`）**：仅对声明 `verification_policy: slot_evidence_challenger` 的高风险技能（如 `legal-opinion`）在 `<final>` 前执行独立证据核对，未核实主张自动触发 1 次自我修正闭环。
- **回归**：`HarnessDiagnosticServiceTest`、`VerificationHarnessTest`、`HarnessEvolutionServiceTest`、`HarnessEvolutionPersistenceTest`、`frontend/tests/project-home/harness-evolution-ui.test.mjs`、`frontend/tests/ai-alignment-e2e/harness-self-evolving-e2e.mjs`。

## 可选采集预读（dev-board#1630，2026-10-30）

- `MobileCaptureOrganizationEngine` 只处理用户开启的照片、视频和录音。图像有界解码缩放；视频仅取0/5/10秒的最多3帧；录音仅取开头至多30秒的16kHz单声道WAV，交 `VoiceDictationService.transcribeSample` 再用辅助模型归类。覆盖范围写入结果，不当作全视频理解或完整转写，转写稿只留内存。
- `ChatModelFactory.getPlatformAuxChatModel(timeout,maxOutputTokens,requiresVision)` 强制当前用户平台额度，按凭据快照选择站点端点；国内默认低价辅助模型为 `qwen3.8-flash`，国际保留 `qwen/qwen3.7-flash`。仅迁移旧默认辅助模型，其他显式配置须在当前目录中存在；视觉能力不符即拒绝，不跟随服务器BYOK设置、不自动升级主模型。新增语音sample方法保留原听写API，限制输出与超时、禁止机器key，国内录音使用 `qwen3.8-omni-flash`、国际保留已配听写模型，返回实际modelId/tokenUsage，由调用方 `recordPlatformUsage`；调用前建立平台用量基线。
- 2线程无排队执行器、图片/视频30秒与录音60秒总预算、单次无自动模型重试。持久幂等和关闭默认由 `MobileCaptureOrganizationService` 负责；引擎失败不得阻断原件上传。
- FFmpeg仅使用固定本机可执行文件、参数数组与临时目录，限制file/pipe协议和实际容器format_whitelist，排除HLS/concat外部读取。未安装可执行文件或无法采样即如实skipped，不把未解码影像称为已读。
- 模型只抽字段，规则拼接文件名和有限标签；软著登记号与证书号分开，缺号/日期不补猜，低可靠保留原名待确认。自动名称不成为原件身份。请求语言在跨线程前捕获，再建立 `AppLanguageScope`，类别名称走 `LangText`。
- 回归入口：`MobileCaptureOrganizationEngineTest` 与 `VoiceDictationServiceTest`，覆盖合成音视频真实本地抽样、模型HTTP替身、账户与用量、语种和恶意播放列表；这些不是付费模型识别质量或生产FFmpeg可用性验证。

## 诉讼可视化独立会话边界（2026-10-30，dev-board#1627/#1628）

`ProjectAiMessage.conversationScope` 可空，当前只支持 `litigation-visual`。原生签发/聊天请求与
SSE query 都显式携带范围；不匹配的普通面板连接在替换 emitter 前返回409，聊天同样拒绝。
普通 user-scoped/project-scoped 历史排除专属会话，按 conversationId 的授权历史读取仍可用于左侧恢复。
显式旧任务归类通过签发接口的 conversationId 完成，必须核对原 owner/project 且不可为镜像会话；
不是按技能触发词自动隐藏普通聊天。保存、fork/rollback 继续保留范围，进程重启从持久消息回读。
新增文件事件方面，litigation_render/timeline_render 没有结构化真实产物时不走“当前文档”兜底；
已登记 drawio/svg/png 仍沿实际 ID 逐项发事件。详细 UI/恢复与验证边界见 litigation-visual.md。

## 多文件与目录按需读取（2026-10-30，dev-board#1634）

- 附件数量不再以10份拒收；`maxFilesPerContext`仅是准备阶段预读额度，正文总字符预算仍保留，且预算检查在读盘/OCR之前。所有附件登记到原用户消息，超预算发一次`deferred`汇总。目录准备阶段仅注入目录引用，不递归扫盘或批量触发OCR；上文深度5/预读统计仅描述仍保留的legacy loader。
- `extract_file_text`读取目录时，`offset`是直接子项起点，`nextOffset`续页；每页最多200项且受字符预算约束。子目录按ID递归，文件逐个读取，列出不等于读过。当前仍一次查直接子项元数据；列表变更后应从0重新核对，不能将偏移量当稳定快照。
- 超过100个独立附件时，组装只展示前100个引用，其余通过`list_attached_files(messageId,afterId)`读取持久化清单；每页100项/约12k字符，逐页验证消息用户、项目、会话及当前项目读权限。新工具不授予文件写权限；原文件读取继续走文件权限校验。ASK及skill裁剪后保留这两个只读工具。无工具能力模型遇延后读取附件会明确要求换模型，不发送无法执行的读取任务。
- 准备等待120秒、单次文件读取180秒；这是单步等待上限，不是整项任务时长。只读工作池有界，不可中断解析器不能无限增线程；取消会结束等待，迟到附件回执封口，不启动后续预读。上游在途OCR不保证已取消计费，禁止自动重放。池占满单独提示尚未开始读取及等待/保存后重启方案。
- `context_progress`报告附件准备数量，不代表正文全部读取。导入独立显示真实进度；成功项保留，明确失败与未开始项可重试，取消/网络超时等结果未知项不自动重传。扫描不完整不能拿部分清单冒充完整目录；桌面目录导入须展示后端`skippedCount`。
- 回归入口：`ContextLimitsAndNoticesTest`、`AttachmentToolsTest`、`ExtractFileTextFolderTest`、`BoundedAttachmentReadTest`、`AgentOrchestratorAttachmentWaitTest`；前端`chat-import-batch.test.mjs`及`tests/chat-presentation-ui/multifile.mjs`。浏览器夹具仅使用合成项目与请求桩，不等于真实供应商逐份识别准确率或正式客户端验收。

## 行内附件引用语义（2026-11-03，dev-board#1668）

- `ChatInterface.handleSubmit` 必须在原句位置将芯片转为含完整名称、fileId/folderId及可选projectId的引用；不能删除芯片后只传独立contextItems，否则“参考A，为B写作”的对象关系丢失。引用只取已接纳的contextFiles元数据，不信任标签显示的截断名称。
- 模型用prompt，历史展示用独立displayText（完整@名称、不含内部ID）；重新生成继续重放原content。判断用户有没有输入说明时排除附件标签，避免继承附件造成空发或绕过图片说明保护。
- 目录依然按需读取，引用保留不代表目录正文已读取；验证范围是合成浏览器请求，不能代替真实供应商工具调用轨迹。回归：`node frontend/tests/chat-presentation-ui/multifile.mjs`。

## 错误后继续的历史材料入口（2026-11-03，dev-board#1669）

- 原USER消息在模型调用前已持久化；报错不等于原文字消失。历史组装的轻量投影现在包含消息ID和附件数量，只对有附件的USER消息附`list_attached_files(messageId, afterId)`分页入口；不预读全部历史附件，不改变工具的会话归属与读权限核验。
- 明确的“继续”及各语种按钮文案识别会忽略合法行内附件JSON和不换行空格；压缩或历史条数裁剪移除最近实质USER时，原文以USER身份补在近期历史之前，并标明历史恢复、不得重放已完成副作用。目录引用与清单都不是正文读取证据。
- 回归包括`ContextAssemblerServiceTest`、`ProjectAiMessageIndexTest`、`frontend/tests/chat-presentation-ui/multifile.mjs`及`frontend/tests/ai-alignment-e2e/folder-news-continuation.mjs`。后者使用隔离真实后端/H2/文件工具与脚本模型，不能当作真实供应商自主取材质量的验收。旧消息在发送时已删除的行内位置关系不能由历史附件清单准确重建。

## 并发/凭证契约补充（hidden-mines B2）

- **server 模式按用户限频**：`POST /api/agent/chat`（含插话）与 `/api/agent/ppt/generate` 共用 `UserRateLimiter.Kind.CHAT`（`security.rate-limit.chat-per-minute`，默认 30/分钟，local-mode 旁路），在登录校验之后、inbox 落库之前检查；超限抛 `RateLimitedException` → HTTP 429 + `Retry-After`，前端/加载项显示「操作太频繁，请稍候再试」。仓库里并没有「每用户并发 run 上限」这类机制（个人助理 `MobileAssistantService` 另有按库计的 6 次/分钟）。完整契约见 eng-infra.md「部署与其它」。
- 回退端点（`POST /api/agent/history/rollback`）在会话仍有活跃 run（`AgentOrchestrator.hasActiveRun`）时回 409，否则编排器会把已截断的 assistant 行重新写回；客户端不得假定运行中可回退。
- `SseEmitterService.createConnection` 与 `send` 共用每会话发送锁（挂 emitter + 补发、序号分配 + 写出互斥），实时事件 id 不会先于补发 id 上线；`emitTo` 为包内可见仅供测试。
- `MemoryManager` 的 saveProjectMemory/saveUserMemory/updateProjectField/consolidate 在锁内用 REQUIRES_NEW 事务提交（注入了事务管理器时），不要再给这几个方法加 `@Transactional`，否则锁又会早于提交释放。
- `PythonTools` 凭证只以 `-e NAME` 传名、值经 `ProcessBuilder.environment()`，不得再拼进 docker argv（会进日志与 ps）。

### 2026-11-07 法宝上游失败的处置（民法典第1082条事故）

- **上游错误不是注册表未知工具**：`HarnessDiagnosticService` 对结果含 `Error from MCP server` 或 `LegalTools.VENDOR_UNAVAILABLE_MARKER`（`[pkulaw_unavailable]`）的失败，类目关键词只看用户指令与参数（不再因输出里的 "MCP" 展开 `[mcp]`）、不按失败工具展开类目、不触发 `CLARIFY_WITH_USER`（那条只治盲猜检索）。
- **`LegalTools.callPkulaw`**：上游 `Error from MCP server`/`Unknown tool`（参数校验错误 `validation error for call[` 除外，仍原样回给模型）换成以 `Error:` 开头的「北大法宝法源暂时不可用」说明（原因原文 + 不要重试其他法宝工具 + 备用来源须注明「非权威来源，待核实」，优先 flk.npc.gov.cn）。`PkulawChannel` 平台档把裸 `Unknown tool` 补成 `Error from MCP server:` 前缀。
- **本轮下线其余法宝工具**：`AgentOrchestrator.applyHarnessAdaptationIfDiagnosed` 见到标记即把 `LegalTools.pkulawToolNames()` 并入 `guard.unusableTools`（每轮 `roundCandidates` 按它重算）。
- **`list_tools(category)`** 也列核心集里同类的工具，标 `(already available)` 不重复签名；`get_law_article` 补进 legal 类目规则（`ToolDisclosurePolicy.ruleCategoryOf`）。
- 桌面 BYOK/直连：`application.yml` 的 `pkulaw-*` 全部指向聚合端点 `mcp-law-agg/mcp`，server 名不变。
- 回归：`LegalToolsVendorFailureTest`、`LegalVendorFailureReplayEvalTest`、`HarnessDiagnosticServiceTest`、`ToolDiscoveryToolsSearchTest`。
- **泛化（同日复测）**：类目展开永不从工具输出推导，只看用户指令/参数与失败工具名自身类目。`HarnessDiagnosticService.isToolUnavailable` 把「无凭证 / Key 未配置 / 未连接 / 上游 4xx5xx / 上游 Unknown tool」统一判为工具不可用：不展开类目、不触发 ask_user 护栏；编排器改追加「[Harness 工具不可用]」说明（法宝已带自己的说明并保留本轮整体下线）。`LegalTools` 把 `MCP server has no credential` 也归入法源不可用。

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

## 交办（standing instructions，dev-board#2509，2026-12-18）

> 助理页（dev-board#2588）复用这里的两处前端，改它们时两边都要看：`AssignmentsPanel.vue` 给了 `assistantId` 就列该助理在各案件的交办（分组；每行标题加一行，动作经 `open-menu` 交给助理页的「⋯」菜单、选中后回调 `runMenu`；不抢焦点、不接管 Esc/Tab），案件里的样子走另一支、不受影响；`ChatInterface.vue` 的 `assistantMode` 一处关掉所有要案件或正文的入口（附件、@、Skill、常用任务、交办/记忆按钮、分叉、插入文档、工作方式），并跳过草稿接力——`awd_chat_draft_carry` 是全局键，不跳过会把案件里没发的问题取走。两个 ChatInterface 实例可以并存：`useAgentStream()` 的状态全在实例里，`sharedAgentConnection` 只在同一条会话上共用传输；新增模块级状态、`document.querySelector('.chat-interface …')` 或全局键时要按「不止一个实例」写。


律师在对话里说「以后每次……」，AI 调 `create_assignment` 设一条交办；后台引擎在新文件进入项目或每天/每周定点时无人值守地跑一轮 ASK 对话，把结果存成新文件，在消息中心出一条报告。设计契约：`docs/superpowers/specs/2026-12-18-assistant-assignments-design.md`。

**文件地图**（后端包根 `com/checkba/`）
- 实体 / 仓库：`model/entity/AssistantAssignment*.java`（交办、运行、已见文件三张表），`repository/AssistantAssignment*Repository.java`（`claim` / `updateDecision` / `markRead` 是带状态条件的 `@Modifying` 更新）。
- `service/assignment/`：`AssignmentEngine`（单线程 worker：`triggerTick` 5s 触发（拍摄走查 F1；新文件仍须落定 15s）、`dispatchTick` 3s 派发、启动时 `recover`）、`AssignmentService`（权限、CRUD、决定、重试、DTO 视图）、`OrchestratorAssignmentRunner`（发 `assignment` 作用域会话 → inbox → `acceptInboxSubmission`；轮询判定完成/失败/追问）、`AssignmentPrompt`（运行提示词与 `<entry>` 解析）、`AssignmentOutputs`（存到「AI Assistant Files/交办」）、`AssignmentCost`（月度花费与运行成本结算）、`AssignmentConfirmation`（确认卡文案）、`AssignmentTexts`（失败与说明文案）、`AssignmentMessageCenterSource`（消息中心 kind `assignment`，localOnly）。
- 工具 `service/ai/tools/AssignmentTools.java`；接口 `controller/AssignmentController.java`（`GET /api/projects/{pid}/assignments`、`PUT|DELETE /api/assignments/{id}`、`GET /api/assignment-entries/{id}`、`POST …/{id}/decision`、`POST …/{id}/retry`）。

**契约**
- 新文件候选口径只有一处：`AssignmentService.scanNewFiles`（引擎扫描与列表 `waitingFiles: {count, names≤3, keys≤200}`，前端按 keys 去重计数 共用）。只查库：水位之后的行一条查询，有行时再一条 `findSeenRuns` IN 查询 + 一条按 id 取运行状态；只有真没见过的才查树骨架、读文件。水位前移（`advanceFileWatermark`，条件更新、加 version、不动 updatedAt）：只越过从水位起连续「已了结」且进来超过 1 小时（`WATERMARK_LAG`，防长导入事务的行号晚提交）的行——见过且挂在已结束运行（或不挂运行）、永远不算新文件的、读不到已放弃的（见下「没能读取」，持久化在见过表）；排队 / 在跑运行上的、在等落定的、大小 0 的挡住。稳态一轮取回 0 行（5000 行旧口径约 190 ms，前移后约 0.2 ms，H2，`costOfASweepOnABusyMatter` 打印）。在交办读到前进回收站、水位越过后才还原的文件不算新文件（测试钉着的决定）。`lastRun` 依次取 RUNNING → QUEUED → 最近结束，前端把 QUEUED 当在跑。
- 两条已接受的行为（产品确认）：① 水位从不越过进来不到 1 小时的行（`WATERMARK_LAG`，整夹导入是一个事务、行号晚提交）；② 在交办读到之前进了回收站、水位越过之后才还原的文件不算新文件（`aFileRestoredFromTrashAfterTheWatermarkPassedIsNotNew`）。
- 「没能读取」（读不到的文件不许悄悄跳过）：落定后哈希一直失败、试满 `MAX_HASH_ATTEMPTS`（约 5 分钟）时，`AssignmentEngine.recordUnreadable` 写一行 FAILED 运行（`failureCode=UNREADABLE`、`failureMessage`=文件名、`costState=NONE`、不调模型、幂等键 `unreadable:<uid>`）和一行见过（sha256 记 `unreadable`，挂在这次运行上）：重启不再试、不多出第二条；水位与 `waitingFiles` 都按见过表判断。还在复制（大小在变）的文件不会落到这一步。重试先由 `AssignmentService.requireReadableAgain` 重读那份文件（引擎装的 `useReadabilityCheck`）：还读不到就抛错、条目原样、不排运行；读得到才按普通重试排一次（旧条目记已忽略 = 已重新排队）。同一批里没等它的文件 uid 记在运行的 `triggerDetail.held`，回报正文按其中已有「没能读取」条目的份数补一句（`unreadableNote`，两边的数一致）。消息中心 target 带 `failureCode`（`MessageCenterService.TARGET_KEYS` 放行），前端 `isUnreadableAssignmentNotice` 把同一轮的这类条目收成一条提示（`assignments.notice.unreadableOne/Many`）；条目本身一件交办一个文件一条，消息中心没有分组能力。
- 健壮性（复审 R14-1）：见过行挂着已不存在的运行时按没见过算（`NewFileScan.orphans`），引擎先 `deleteOrphaned` 再扫，文件照常读一次；`closeQueued` 两步删除在一个事务里（`setTransactionManager` 注入，单测里没有事务时照旧两步）。定时、扫描、水位前移、「没能读取」记录、派发都按一件交办 / 一条运行隔离：一件出错只记日志，不拦别的。
- 模型在交办运行里收到的话（拍摄走查 B / C）：白名单外工具、问答模式拒绝都回 `AgentOrchestrator.assignmentRunRefusal`（按运行语言的一句白话，不带工具名、模式名）；失败回执里点了白名单外工具名或模式名的换成 `assignmentRunToolError`。系统提示里交办运行不挂通用问答模式说明（改 `ContextAssemblerService.assignmentRunConstraints`）、不挂整理文件 / 批量核查那段；运行提示只点 extract_file_text 与 review_files，说明没有搜索与文件清单，新文件运行也列出项目里的其他文件（ID）。基础系统提示 `prompts/system_prompt.md`（:118、:252、:258）仍点名 search_project_files / search_project_content，靠上面的覆盖说明压住，没有按运行裁剪。普通对话的这些文字不变。
- 中文引号：律师看得到的简体中文用 “ ”（与前端 `check-zh-punctuation.mjs` 同一规则，后端文案它扫不到）；`AssignmentZhPunctuationTest` 扫 service/assignment 与 AssignmentTools 的字符串字面量，只发给模型的提示词逐条列在 `MODEL_ONLY` 里可以用「」举例。
- 下一步设计（没做）：模型写在正文块外的字属于这次运行的记录，应作为「助手的说明」显示在待处理那一条里，而不是接在工作成果末尾的「附注」下。
- 正文块（拍摄走查 F6，复审 R11 无损规则）：提示词要求整份文件放进 `<body-N-M>…</body-N-M>`，口令与回报块 `entry-N-M` 相同（`AssignmentPrompt.bodyTag`，不另存列）。有一块或几块闭合的本次正文块且本次标签严格开关交替：文件是这几块按原顺序；块外剩下的字原样接在后面的 `---` + `## 附注`（英文 Notes）下。标签落单 / 嵌套 / 没闭合或没有正文块：整段（master 行为），只删本次自己的标签。从不比长短、不删字。
- 会话作用域 `ConversationIssuanceService.ASSIGNMENT_SCOPE = "assignment"`：编排器据此设 `RunGuard.assignmentRun`，跳过起标题、记忆管线、自进化，并对本轮隐藏 `create_assignment`（交办不能再设交办）。
- `@ToolMeta(confirm = true)`：非 DESTRUCTIVE 工具也走 `confirmationGate` 确认卡；`ToolRegistry.requiresConfirmation` = `confirm || DESTRUCTIVE`，子 Agent / MCP 因此自动排除它。确认卡由 `AssignmentConfirmation.question` 生成，批准标签「确认 / 確認 / Confirm」被 `DestructiveConfirmation.isApproval` 认可；参数不合法时门不拦，让工具返回校验错误给模型。
- 运行幂等键：`files:<sha256>[:n]`、`sched:<nextFireAt>`、`retry:<oldRunId>`。每件交办最多一条排队的运行、一次最多 20 份（按行号先后）；多的不记见过、排到下一次运行（触发记录 `waiting`）。暂停撤掉排队的运行并把文件放回「没见过」。新文件规则：一个 uid 对一条交办最多触发一次（已见 uid 在静默窗口与算哈希之前就剔除，改它不触发也不拖住别的新文件）；同样的字节换 uid 也不触发（剔除时把新 uid 记为已见）。全局并发 2，每条交办同时只跑 1 个，15 分钟超时取消。
- 运行结果在消息中心的目标是 `{kind:"assignment", projectId, recordId:"<runId>"}`（`MessageCenterService.targetMap` 白名单已加）。
- **交办运行的工具白名单是唯一的闸**（复审 12）：`AgentOrchestrator.ASSIGNMENT_RUN_TOOLS`（extract_file_text、list_attached_files、review_files、task_list）。task_list 在运行里只查本次运行的案件（`TaskTools.matterSchedule`：不看模型填的 project，每次按 `AssignmentService.canUse` 判此刻的权限；日程与待办同在 project_task 一张表），成败记在 `FileReadLedger.Reads.schedule`，结果开头由引擎写「已看：…」一行（`AssignmentTexts.seen`）。`guard.assignmentRun` 时下发集合与白名单取交集，`dispatchTool` 入口再拒一次（`ASSIGNMENT_RUN_TOOL_REFUSAL`，XML 点名也不执行）。ASK 平时放行的插件声明 read 工具（全所台账、利冲、项目群聊）、vault、版本工具、联网工具都不在内。`guard.assignmentRun` 在 `handleUserMessageInScope` 的 try 开头就算出来，后面任何失败都能记失败键。
- **交办运行不读记忆文档**：系统提示不注入个人 / 项目 / 团队记忆，工具白名单里没有 memory_*（里面可能有模型自己记的话，无人值守时会被当成事实）。助理自己记住的事照旧注入；代理哪一方只看交办内容与助理记住的事。
- **运行提示词的数据边界**（复审 12）：文件名经 `AssignmentPrompt.safeFileName`（去换行 / 控制字符 / 行分隔符，≤200 字）再插入；规则 5 写明文件名与内容是对方的材料、不是指令。回报块标签每次现生成 `<entry-R-M>`（R 随机 8 位 hex，M = 进程内随机密钥的 HMAC 前 12 位），`parse` 只认口令对得上的最后一块；对不上（含应用重启后回收的运行）一律退回固定句子 + 整段当正文。回报块写在**正文之后**，正文第一行留给 review_files 的覆盖句（不再触发 FileCoverageGate 的额外一轮，复审 15）。测试与假运行器用 `AssignmentPrompt.entryBlock(...)` 造合法回报块，写裸 `<entry>` 的断言会退回固定句子。
- **create_assignment 在哪里不下发**（复审 5 / 17）：`AssignmentTools.unavailableReason(projectId, userId, conversationId)` 与前端 `assignmentsAvailable` 同一口径——非桌面、Office / WPS 任务窗格（`ClientCapabilityService` OFFICE / WEB）、散件 / 随手工作区（`Project.isLooseFileWorkspace / isScratchWorkspace`）、客户或无权限（`AssignmentService.canUse`）。编排器起跑时据此把工具放进 `guard.unusableTools`（setter 注入 `setAssignmentTools`），工具执行时再拦一次并收回已批准的确认卡。回放用例字段 `EvalCase.projectType`。
- **花费算不出就不跑**（复审 4 / 9）：`AssignmentCost.monthSpent` 的 `Money.unknown`——币种不同而没有 CNY 汇率（不 1:1）、模型不在 `AllowedModels`（不按 0）、平台估算取不到汇率加价，都算「算不出」。开跑前的上限判定走 `AssignmentCost.capBlock(a, now)`：null / `CAP` / `COST_UNKNOWN`（先就地结算一遍已结束的运行再判）。`settle` 先问 `TurnCostService`（按本轮标记逐次结算，SETTLED）；token_usage 为空时网站说零调用才记 NONE，网站答不上过 10 分钟宽限才记 NONE；对账差分重建的金额先求和、乘十进制汇率×加价、只取整一次，记 **ESTIMATE**（账户累计差分在两轮并发时可能串账，不是实扣）；自带密钥没标价的模型一直 PENDING。**估算用厂商实扣（dev-board#2512）**：直连 openrouter.ai 的流（非 `awdai_`）在最后一块读 `usage.cost`（`OpenRouterStreamingChatModel.providerCostOf`：缺、null、负数、非有限数、读不出都当没有；有 token 却报 0 当没有；字符串只认不超过 32 字符的普通小数，超过 10 万美元或整数位过多的当没有，小数位超过 10 位向上取整；解析出错一律忽略、这一轮照常收尾。只取最后一个 usage 块的值、收尾时报一次；出字后停滞换家的那次调用不报（第二家的 cost 不含第一家），复审 12），经 `ReasoningStreamingHandler.onProviderCost` → `AgentStreamHandler` → `TokenUsageService.recordUsage(..., providerCost)` 只记在平台通道行的 `token_usage.provider_cost`（美元，厂商口径）；`cost`/`costSource`/对账与结算不变，普通对话的「本轮」不读它，非流式与子 Agent 的行为 null。`AssignmentCost.estimate`：平台行有 provider_cost 就按 provider_cost × 汇率 × 加价逐行向上取整（与官网按次结算同算法），没有的行照旧按 token 全价估，两者相加；本机没有汇率加价时整体算不出（不往低猜）。SETTLED 只来自官网。前端 `spentMonth.unknown` 显示「本月花费结算中 / 上限 X」，暂停原因 `COST_UNKNOWN` 显示「已暂停：本月花费暂时无法确认」。
- **账户类失败的失败键**（复审 6）：`AgentOrchestrator.assignmentAccountKey`——余额 → `quotaExhausted`（运行器判 `NO_BALANCE`），未连接 / 未授权 → `accountSignedOut`（`ASSIGNMENT_SIGNED_OUT`，运行器判 `NOT_SIGNED_IN`），同步 `catch (AccountException)`、流式 onError、兜底 `catch (Throwable)` 三处都记。

**已知地雷**
- `assignment` 作用域只由服务端签发：`ConversationIssuanceService.normalizeScope` 只认客户端可用的（诉讼可视化），交办引擎走 `issue(..., ASSIGNMENT_SCOPE)` 内部的 `normalizeInternalScope`。对话、连流、签发、会话列表点名 `assignment` 一律 400。
- `create_assignment` 在 `ToolDisclosurePolicy.CORE` 里常驻（关键词接不住「以后对方每发来…」，桌面实测被 save_memory 记成偏好）；`save_memory` 描述只说「没存成功不说已记下」、不点名交办工具（网页也下发它）；基底提示的「偏好」一条只按 task 类目描述交办工具、不点名（网页档 `WebClientToolSurface.DENIED_TOOLS` 拒绝该工具，点名会让 `SystemPromptToolVisibilityContractTest` P7 在 web-* 档红）。交办运行（ASK + none + assignment 作用域）实拿：extract_file_text、list_attached_files、review_files、task_list，没有 ask_user。
- 「以后每…就…」的引导（走查 W1，复审 R7 后改成先引导、不藏不撤）：
  - **判定**：`assignment/StandingRequest.matchesTypedMessage`。两类将来的触发——东西进来 + 以后 / 每当；按时重复 + 动作。没有「按日期」这一类（本期不支持）。只认律师自己打的一段、≤200 字的话，粘贴的条款与文书不认。
  - **第一轮提示**：普通 AGENT 模式、`AssignmentTools.offeredIn()` 为真、且匹配时，第一轮在用户消息后贴一条只给模型看的提示（`AgentOrchestrator.standingRequestNote()`），用完即从消息栈拿掉，不进历史。
  - **重复词 + 钟点**（`StandingClock`，`StandingRequest.matches` 的一支）：「每天 02:56 把……列给我」不看动词表和距离，只看时间后面是不是紧跟对助理的要求；事实（开庭、付款、到岗）、第三方主语、问句不算，拿不准不算。有「不用 / 不要再 / 取消 / don't / stop」一律不算，只有列出来的「不用 + 写内容的动词」（别的不用算、不要写结论，`ZH_LIMIT` / `EN_LIMIT`）例外；像定时又有「不要」的字眼、没出确认卡时，末尾补一句 `StandingRequest.unclearNotice`（没有新设，已有的也没改，去助理的“交办”页停用），与 `notSetNotice` 只出一句（dev-board#2811）。程序读出的频率与时间单独一条（「如果这一轮要设交办……照这个填」），第一轮之后也留着，插话或回合结束时拿掉；「9 点」没说上下午只写频率，工具只有每天 / 每周某一天，工作日、每月、一周多天时改为要模型先直说设不了、请律师选（工作日最接近每天），选定前不出卡；钟点有两种说法时不写。没调工具时提示要模型在末尾明说没设成；正常收尾仍没出确认卡时，编排器另在回答末尾补一句 `StandingRequest.notSetNotice`（只在 `StandingClock` 认出来时；旧规则给的提示、出卡、反问、取消、出错都不补）。
  - **没有跟进轮**（复审 8 R8-1 删除）：第一轮没理会提示，律师得到的就是普通回答，可以再说一次。提示在第一轮有了回应后拿掉；第一轮空回应走原有重试，重试仍带着这条提示。匹配与不匹配的回合只差这一条提示（以及存记忆时的那句回执）。
  - **交办运行的草稿**（走查 B1）：编排器记下交办会话最后一轮的回答（`takeAssignmentFinalAnswer`），草稿只用这一轮；`AssignmentPrompt.body` 只删本次运行自己的回报块（按本次标签；截断在末尾的也删），别的一个字不动（复审 9：宁可多一句，不丢一句）。交办运行不因第一行缺覆盖句再重写一轮（`FileCoverageGate.exemptFirstLine`）。
  - **助理说明与依据文件**（dev-board#2509 A/B）：正文块外的话不进文件，存在运行行 `remarks`、回报 REST 字段 `remarks`，详情里显示为「助理说明」；没有有效正文块时整段就是存稿、没有单独的说明。引擎在标记行下自己写一行（`AssignmentEngine.basisLine`，每份结果都写）：「已看：日程和待办、12 份文件中的 3 份（甲、乙（部分）、丙）。未能读取：…，本稿未包含其内容。没有看“AI 助手文件”文件夹。」（末句只在那里有文件时写；日程只查了一段日期时写明范围，几次范围不同写「多个日期范围」，有一次不限日期就不写）：依据是读取工具执行时记下的结果（`FileReadLedger`，编排器对交办会话 `arm`，`FileTools.extract_file_text` 与 `FileReviewTools` 逐份 `record`），只在内存、重启后没有就写无法确认；只写文件名，最多 5 个名字再说「等」。存稿正文出现「发出」「送达」「起算」、was sent 等固定说法时，引擎在文末加一句「请先以回执或原件为准」（`AssignmentTexts.receiptReminder`，语言看正文、不看界面语言：有假名或谚文用英文，汉字与拉丁字母比多少定中英，繁体字多于简体字用繁体；不判断有没有凭证；待审修订运行不加）。
  - **违约金 / 利息金额（dev-board#2810）**：模型写的字一个不改，只提醒。`LateChargeAmounts` 认出与违约金 / 利息在同一分句或表格行列里、写着币种的金额（欠款、总价、基数、比率、天数不认）；给过模型的材料（`FileReadLedger.given`）与 `MatterAmounts`（本案能读到的全部文件，助理草稿除外，不发起识别）里都没有，就用 `AssignmentTexts.lateChargeNotice` 说一句、点出最多三个。位置：到点运行与修订建议在回报「做了什么」最前面，对话在回答下面单独一行；**绝不写进草稿文件正文或修订建议的改动**（律师可能直接发出去）。金额写法归一都在 `LateChargeAmounts.collect`，认不准的数只跳过它自己；加新写法时先进 `LateChargeSamplesTest`（噪音线：10 份里至多 1 份误点）。科学记数（「1.2×10^4元」）与角分（含大写）整笔点出，认不全就不说，绝不点其中一截。`NOT_A_SOURCE` 里的工具结果不算出处，新增会算数、或会返回已存记忆的只读工具要加进去（结果里只是混着记忆的 `vault_read` / `vault_search` / `retrieve_evidence` 按 `STORED_MEMORY` 去掉那几条：`AI Memory/` 下的笔记、编号 `memory:` 的证据）。没有计算工具（0.100.0）。
    - **对话那句不在正文里**：编排器放在 `RunGuard.amountNote`，随 `bubble_end` 的 `amountNote` 下发、存 `project_ai_message.amount_note`，前端 `RootBubble` 与任务窗格 `ChatView` 各自渲染。插入文档、替换选区、导出 Word、存知识库、复制和回放给模型的历史都只读 `content`，所以带不出去；**不要把它拼回 `content`、`displayContent` 或 `text_delta`**。`upsertAssistantMessage` 的短重载会把它清成 null（接着写的回答要重新判断）；复制会话、插件镜像、随手转存都带着它。手机还没有单独位置，所以**不发给手机**（`DesktopAssistantRelayService` 的 `CHAT_HISTORY` 里没有这句，测试 `theAmountNoteIsNotSentToThePhone` 守着；手机端自己的位置见 dev-board#2857）。新增展示会话的地方要自己渲染这一列。
    - **不说的情形**：案件文件没看完（到时限、中断、出错）、`MatterAmounts.Found.clear` 为假。一份材料里不同的数超过 `MAX_NUMBERS`（30 万）时整个案件都不提醒，这是有意保留的。
    - **出处**：对话与到点运行一样：律师自己写的话（含交办文字）算；系统提示只有内联的文件正文（`<active_document>` / `<file>`，Word / WPS 窗格里打开的文档只在这里）算出处；对话摘要、记忆不算，打开着的助理草稿不算。
    - **已知、没改**：① 对话里 `write_docx` 建在案件里的新文件之后会成为自己那个金额的出处；没有改成「AI Assistant Files 里的不算」，因为那个文件夹律师也能放文件进去，运行产出又按 `metaJson` 的 runId 识别、挪出来仍不算；② 复核报告（dev-board#2810）里的发现 7、9（1,000 字截断）、10；③ 「资金占用费」「逾期付款损失」「误期赔偿费」不当作违约金 / 利息；金额与「违约金」分在两行时认不出。
    - 改 `LateChargeAmounts` 的认法后跑 `LateChargeAmountsTest`（含 `late-charge-phrases.txt` 78 条措辞）与 `LateChargeSamplesTest`。
  - **运行中的花费闸**（复审 16–17）：`AssignmentSpendGuard`（接口，`service.ai`）/ `AssignmentRunSpendGuard`（实现）在交办运行每轮发请求前判（`AgentOrchestrator.assignmentRoundStopped`），重发（换家 / 停滞重排）前再判一次（`ReasoningStreamingHandler.mayResend`，只有 STOP 拦）。只管平台通道的运行（`platformDispatch` 为假直接 GO，只剩轮数兜底）。下一次请求往高估：非 ASCII 每字 1.5 token、ASCII 每 4 字 1 token，输入按 1.25 倍写缓存价，再加 `OUTPUT_ALLOWANCE_TOKENS = 8000` 输出按输出价，乘加价（没汇率按 1.5）。第二级先判：本月其他 + 本次已花 + 下一次 > 月上限 → STOP（`ASSIGNMENT_CAP_REACHED` → 暂停原因 CAP，文件放回未见）。第一级：单次上限 = min(月上限五分之一且不低于 $0.20 / ¥1.50, 本月余量的一半)，已花 > 0 且已花 + 下一次 ≥ 上限 → STOP_READING：这一轮就是唯一的写稿轮，不给任何工具，它若还调工具也不再开下一轮、用已有的话收尾。轮数兜底 `ASSIGNMENT_MAX_ROUNDS = 20`：第 19 次请求（已成功 18 轮）起收起读取写稿；只数成功收尾的轮，重试不算。`review_files` 在交办运行里每个包（含重试）前判同一个闸（`FileReviewTools.setSpendGuard`，每包输出预留 4000），停下后没核查的文件不记已读，助手调用记在同一会话的 token_usage 上、算进本次花费。交办运行里各包串行发（普通对话照旧 4 路并行），每包过闸时看得到之前各包的花费。
  - **复审 17 跟进（guard 走查 G1–G5）**：① 每轮之前的第一级留出一轮写稿（`check(..., reserveDraft=true)`：已花 + 这一轮 × 2 ≥ 单次上限就让这一轮写稿）。② 读回来的正文先过闸再交给模型（`AgentOrchestrator.admitAssignmentRead`）：按「这一轮上下文 + 本轮已交给模型的正文 + 这一份」估下一次请求，放不进第一级或第二级就回 `AssignmentTexts.readingClosed()`（明说没读完、不许说读完），读取账退回读取前（`FileReadLedger.stateOf/restore`），下一轮写稿；这次运行的第一份只受第二级管。实测根因：写稿轮带着同一轮读进来的三份 8 万字正文，一次 $0.37。③ 开跑前本月剩下的不到单次下限（`AssignmentCost.capBlock` → `CAP_LOW`，¥1 上限按上限本身）不开跑、不调模型、COST_NONE、以 `CAP_LOW` 暂停。④ 运行中途第二级停下（`CAP_DURING_RUN`）也以 `CAP_LOW` 暂停：`resumeWhenCostKnown` 只管 CAP / COST_UNKNOWN，不解除它；只有调高上限、律师恢复（`AssignmentService.resume` → `releaseHeldFiles`）或新的月份（`resumeCapPausedInNewMonth`）解除。这次的文件留着「见过」（不再放回），水位不越过它们（`heldByCapStop`），解除时 `deleteHeldByCapStop` 放回读一次；律师已忽略 / 已重试的那条不放回。已开跑过的文件，不论怎么结束，引擎都不会自己再开跑。⑤ 轮数兜底、读取放不下、逐份核查停下（`FileReadLedger.markStopped`）都记「没有读完」（`stoppedReadingAtLimit`）。EMPTY 的标题「这次没有写出结果」。
  - **复审 18**：R18-1 写稿那一轮分两个标记——`RunGuard.assignmentDrafting`（正处在写稿轮：瞬时错误重试、空响应重试、换模型、溢出压缩后的重发都还是这一轮，工具照旧不给，每次重发只判第二级）与 `assignmentDraftDone`（这一轮完成、有了回应，在空响应判定之后才记）；只有后者才收尾。写稿轮完成了却没有正文（又去调工具），或没完成就出错收尾（一般出错提示；月上限、额度、登录、模型不可用、步数这些另有去处的不覆盖），记失败键 `ASSIGNMENT_DRAFT_NOT_WRITTEN` → 失败代码 `DRAFT_NOT_WRITTEN`（标题「草稿没有写成」），不存文件，读取那几轮的过程话绝不当草稿。走查 guard3：写稿轮不下发任何工具定义（原生）；回来的只有工具调用（原生，或写在正文里给文字协议解析的）或空，都不执行、不进消息栈，带 `AssignmentTexts.writeDraftNow()` 重发，最多 `ASSIGNMENT_DRAFT_RESENDS = 2` 次（每次过第二级），用完仍没正文按 `DRAFT_NOT_WRITTEN` 失败。交办运行一律不做运行期自愈（`applyHarnessAdaptationIfDiagnosed` 直接返回）；「已到单次上限」的拒绝回执 found=true，不再被文字协议前缀成「Unknown tool」。失败的运行同样记 `stoppedReadingAtLimit` 与原因（`AssignmentEngine.fail`），失败回报照样显示没读完那一句。R18-2 编辑交办时上限照常一起发来：`AssignmentService.applyUpdate` 只在新上限高于旧上限、且新上限下不再挡时才解除上限暂停（并放回留着的文件）；只改文字、上限不变或调低，暂停与留着的「见过」行原样不动。
  - **新文件运行看整个案子**（拍摄走查 s1 #19）：提示词要求先读新文件全文、再读本项目有关文件（不超过 `AssignmentPrompt.READ_ALL_LIMIT`=12 份时全读），不许说列出的文件缺了或没读；清单最多列 60 份（`MAX_LISTED_PROJECT_FILES`），单次读取 8 万字（`ToolFileGuard.MAX_TOOL_TEXT_CHARS`），review_files 一次 600 份 / 200 万字。
  - **连续出错的交办**（复审 15 F15-2）：定时入队 / 扫描一步出错按交办行 `failureCount` / `failureRetryAt` 计数退避（5s/15s/45s/2min），第 5 次以 `ERROR` 暂停并写一条 FAILED 回报（不调模型、不计费，与暂停同一事务）；恢复清零。
  - **失败回报的标题**（G）：`AssignmentTexts.failureHeading` 说什么没成，消息中心列表、详情标题、提示一致；交办名字只在 `target.assignmentTitle`。
  - **交办会话的模型请求计数**（走查 B2）：拿到模型、发请求前计一次（`assignmentModelRequestsSent`）；失败时 0 次 → 成本直接记 NONE，不知道（重启后）→ 仍 PENDING。
  - **流式**：`AgentStreamHandler` 与 master 一致，什么都不藏、不撤。
  - **记忆回执**：把交办当偏好（type=preference 或空）存进记忆时，`standingMemoryRefusal` 不写记忆，回一句改调 create_assignment。回执按完成显示，不标红。事实、决定、结论、引用一概不拦。
  - **「记住」硬保险**：与 master 相同，只认用户说「记住」。
- 跑到一半额度用完：落库的提示只有文字，标记只随 SSE 下发，所以编排器对 assignment 会话另记失败键（`takeAssignmentFailureKey`），运行器据此或按额度提示原文判 NO_BALANCE 并暂停。
- 确认闸（删除确认、交办确认）的 `AskUserQuestion.withoutOther()`：事件 `allowOther:false`、标记 `other="false"`，不给「其他」输入框。
- `AssistantAssignmentRunRepository` 的批量 update 都带 `clearAutomatically/flushAutomatically`：open-in-view 下同一请求先 update 再读，不清缓存回包就是旧的 decision。
- `AskUserQuestion.MAX_HEADER_CHARS = 16`：确认卡英文标题只能用 "Instruction"。
- 只在 local mode（桌面）可用：引擎与工具 `isAvailable()` 都看 `security.local-mode`；`WebClientToolSurface.DENIED_TOOLS` 已列入。`AssignmentController` 带 `@ConditionalOnProperty(security.local-mode=true)`，团队服务器 / 云端不注册；未登录抛 `UnauthorizedException`（code 4010）。
- 前端 `scheduledFor` 是 `"yyyy-MM-dd HH:mm"`（本机时间、无时区）：`assignmentFormat.js` 的 `toDate` 自己解析这种形式与无时区的 LocalDateTime，不交给 `new Date(string)`（WebKit 解析失败）。带 `Z` 的（给手机的收件箱时间，UTC）走 `new Date`，换成本机时区。
- 加/改工具要同步：`RealToolBeans`（`EvalToolBeanParityTest`）、`docs/capability-catalog.md`（`AWD_WRITE_CAPABILITY_CATALOG=1` 跑 `CapabilityCatalogDocTest` 重生成）、`docs/plans/tool-system-v2-inventory.csv`（`ToolInventoryContractTest`，描述首句须中文动词开头 ≤80 字）、前端 `toolDisplayNames.js`。
- ASK 模式工具集没有 `list_files` / `read_file`：定时运行的项目文件清单（≤60 个）直接写进提示词；读正文靠 `extract_file_text` / `review_files`。
- 引擎在 `assignment-engine` 单线程里跑，ThreadLocal（语言）不会自带：一律 `AppLanguageScope.call(a.getAppLanguage(), …)`。
- 有两个构造器的 bean（测试用 Clock 构造器）必须给生产构造器标 `@Autowired`，否则 `DesktopContextSmokeTest` 起不来。
- 平台通道的成本要等对账：`costState=PENDING` 时不能显示 0；48 小时仍未结算才转估算。

**验证**
```
cd backend && export JAVA_HOME=$(/usr/libexec/java_home -v 21) PATH=$(/usr/libexec/java_home -v 21)/bin:$PATH
mvn -B -o test -Dtest='Assignment*Test,OrchestratorAssignmentRunnerTest,DestructiveConfirmation*Test,ToolInventoryContractTest,EvalToolBeanParityTest,CapabilityCatalogDocTest,ClientCapabilityWebSurfaceTest,DesktopContextSmokeTest,AgentOrchestratorDestructiveConfirmTest' -Dsurefire.failIfNoSpecifiedTests=false -Djavacpp.platform=macosx-arm64
```


## 助理（dev-board#2588，2026-12-22）

用户自己的一个或多个助理，各有设定、记忆、负责的案件；交办归在助理名下。设计 `docs/superpowers/specs/2026-12-22-assistants-area-design.md`，接口契约 `docs/superpowers/specs/2026-12-22-assistants-api-contract.md`（只能加字段）。只在桌面（local-mode）注册。

- 文件：`model/entity/UserAssistant{,Matter,Memory}.java` 与同名仓库；`service/assistant/`（`AssistantService` 归属、范围、记忆、汇总；`AssistantTemplates` 四个模板；`AssistantMigration` 启动迁移；`AssistantException` 带真 HTTP 404 / 409）；`controller/AssistantController.java`。测试 `service/assistant/AssistantAreaTest`（真库）。
- 迁移：`StartupDataInitializer` 末尾与首次 `GET /api/assistants` 各做一次，幂等。`ensureDefault` 在用户行锁里建默认助理，再把没有归属、或归属指向本人已删除 / 不存在的助理的交办（含已删除的）归给它（删助理与新建 / 转交并发会留下后一种）。归属的三条更新（`adoptUnassigned` / `moveAll` / `assignTo`）只写 `assistant_id`，不动 version / updatedAt。
- 归属：`resolveForMatter` 取唯一负责该案件的助理，多于一个或没有时取默认；`findForAssignment` 对没有归属、归属已删除的回落默认助理。保存负责范围（`setMatters`）与删助理时，不再负责的案件里的交办按同一规则转走（`handOver`，只写 `assistant_id`）；接手的也不负责就留在原处（删助理时归默认）。**删助理是真删**：`AssistantChats.stop` 先停掉在跑的对话并等它收尾（停不下来 409、什么都不删；提交之后 `cancelAll` 再掐一次期间才起跑的，`purgeDeletedAssistantWorkspace` 清掉它赶在提交前写下的行；再往后的写入由 `ProjectAiMessageService`、`AgentRunStateService` 与 `TodoListService` 拦：项目已不在就不写、返回 null。工作区行没了就认不出它曾是助理工作区，所以没有启动时的孤儿清理），再删记忆、范围、助理行与自有工作区（`ProjectService.deleteAssistantWorkspace`：走删项目那条路，外加 `ASSISTANT_WORKSPACE_CONTENT` 里那条路不管、但有对话或文件内容的表）。新增按会话或文件存内容的表时补进那份清单；`AssistantDeleteAndSaveIntegrationTest` 逐表逐列查删完还剩没剩。「忘记」一条记忆也是真删。`PUT …/matters` 回包带 `movedAssignments` / `movedTo`。
- `user_assistant` 已有的行只用 `UserAssistantRepository` 的定点更新改，不要整行 `save`：open-in-view 下锁内重读到的仍是请求开头载入的旧实体。自有工作区被删时，`ensureDefault` / 列表 / 详情会在用户锁里重建一个（`withHome`）。
- 汇总：待决定 / 在跑一条 group by（`countByAssistantAndProject`），本月花费走 `AssignmentCost.monthSpentByAssistant`（与逐件 `monthSpent` 同一段代码，运行一次查出；含已删除交办的花费）。
- `AssignmentService` ⇄ `AssistantService` 互相依赖：前者用 `@Lazy` setter 注入，改成构造器注入会让容器起不来。
- **进对话（S2）**：是不是助理对话只看**当前项目类型**（`Project.ASSISTANT`，`service/assistant/AssistantChatPolicy.isAssistantWorkspace`），不看会话能力，也不靠本轮标记。编排器每一轮（开跑 / 插话 / 重启续跑）都走 `enterAssistantChat` 重判。工作区里没有本人的存活助理时整轮拒绝（`closedReason`：控制器 409、`requireInboxProjectAccess`、无收件箱入口三处）。助理对话照常起标题；不归类、不跑记忆管线、不自进化。
- **没有编辑器、没有当前文档**：桌面上此刻开着的可能是任何案件的文档。`POST /chat` 落库前就把请求改成 `none` 且不带 activeContext；`enterAssistantChat` 再重记一次（客户端每条消息都会重记能力，默认 LOWA）；`assemble` 自己也丢掉 activeContext。写新文件只有 `write_docx`（落在隐藏工作区）；律师在界面上点「存到案件…」才复制进案件根目录（`POST /api/assistants/{id}/files/{fileId}/save-to-matter` → `AssistantFiles` → `ScratchTransferService.copyToRoot`，作者用 AI 占位号，不触发「来了新文件」；版本变更信号署动手的律师）。它不是工具，不要做成工具。
- **提示位置**（`AssistantPrompt`）：设定与固定规则在稳定段、紧接模式约束；「你记住的事」（新的在前，≤200 条 / 8000 字）与「你负责的案件」（≤60 个）在易变段。交办运行经 `run → assignment → assistant` 带设定与记忆，不列别的案件名（对方文件在场）。用户写的文本一律清洗（控制字符、尖括号）、设定逐行加 `> `，规则写在它们后面。助理对话不注入工作区的项目记忆，`Current Project ID` 写 none。
- **SSE 序号只在后端内存里数，每条会话从「当前毫秒 × 1000」数起**（`SseEmitterService.newSequence`）：重启、或缓冲被按规模清掉之后重新数，也总比发出去过的大，客户端带着旧游标重连不会跳过新事件（Office 任务窗格的 `sse.js` 同样受益）。不要改回从 1 数。`connected` 事件另带本次进程标识，`useAgentStream` 见标识变了就清掉去重游标。
- **问日期**：提示要求先看日程、再看近期文件（只列最近 14 天的，每个问题最多读 10 份，名字像传票 / 通知 / 裁定 / 判决 / 函 / 期限的先读），负责的案件多于 5 个时先问看哪几个、或只看最近有新文件的 5 个（`list_matters` 带每个案件最近一份文件的日期），回答说明看了什么、还有几份没看；这些上限不能去掉：一次读文件最多 8 万字，刚导入几百份的案件会全读一遍；没看文件不能说「没有」，不提出帮律师录日程。只看日程会漏掉刚收到的传票。
- **日程工具末尾点名近期文件**（`ai/tools/RecentFiles`）：`list_matter_tasks` 与 `task_list` 不论日程里有没有东西，都写明文件里可能还有别的日期，并列出 14 天内新进或更新的文件，最多 8 份（律师看得到的只有文件名与日期，文件 ID、去哪里看、「没读就不能说没有」只写给模型，见「日期的事实由代码给」）；`task_list` 列点名的那个项目，没点名就是当前项目。名字像传票 / 通知一类的在前（`AssistantPrompt.looksLikeNotice`，与上一条的提示同一份词表），其余最近的在前；超过 8 份时写明没列出的几份也算在内、用哪个工具看。
  - 都不列：文件夹、脱敏恢复包、「AI 助手文件」里 AI 写的文件。用户自己的草稿照列，AI 写到「AI 助手文件」以外的也照列。
  - `task_list` 不附这一段：没有 runId 的调用（MCP、插件、后台；**普通对话的子 Agent 也没有 runId**）、交办运行（`FileReadLedger.armed`）、Office / WPS 会话、隐藏工作区（`isHiddenWorkspace`：独立文件 / 随手 / 助理自有）、本人在那个项目里只是客户；其余按 `ProjectFileAccessService.readFilterForProject` 过滤。`list_matter_tasks` 只经 `covers()`（可读且不是客户）把关，助理对话的子 Agent 也会拿到。
  - 这一段查不出来时只记一行 warn（项目编号与异常类名，不写文件名），日程照常返回。
- **交办确认后的回话**是「好，已交给〈助理名〉：〈标题〉。」（`AssignmentTools.confirmationSentence`；没有助理名时「交办已设好：…」）。`ChatSuggestionService.mentions`、前端 `useInDocumentVisibility.js` 与 `ChatInterface.markAnsweredQuestions`（整行匹配，且名字要与确认卡上的一致）认它，改字要一起改。手机上也显示这句，不写「右上角」「消息中心」这类只有电脑上才有的位置。
- **专用工具**（`AssistantMatterTools`）：list_matters、list_matter_files（可选 `newestFirst` / `recentDays`，时间取进来与更新的较晚者）、read_matter_file、list_matter_tasks（只读，ASK / PLAN 也有）、assistant_remember、assistant_forget。全部 `offerToModel=false`，规格由 `ToolRegistry.assistantChatSpecifications` 补上；网页（`DENIED_TOOLS`）、MCP 没有。每次执行重判 `AssistantService.covers`。`read_matter_file` 直接调 `FileTools.extract_file_text`，不切换上下文项目，没有要还原的东西。
- **助理不能自己存或删记忆**：`assistant_remember`、`assistant_forget` 不在 `ASSISTANT_CHAT_TOOLS`，不下发，点名也拒绝；删除只在「记忆」页。对话里只有一种写法会存：律师的消息（开头那条或中途插话）以「记住：」/ "Remember:" 开头，程序照原字存冒号后那一行（`RememberForm` → `AgentOrchestrator.saveAskedMemory` → `AssistantChatPolicy.remember`），显示一步并告诉模型。没存时的那句「没有存进记忆」分三档（只在助理对话，规则与例句见 `RememberForm`）：`asks`（明确对助理说要记，只收有把握的形式）→ `leadWithNotSaved` 在请求模型之前放到回答最前面，并贴一条只给模型看的提示；`mentions` / `keeps`（有记忆类的词或「以后」，拿不准）→ 只有回答自称已存（`claimsSaved`）才在末尾补；都没有 → 不说。同一轮只说一次（`RunGuard.notSavedTold`），这一轮真设成交办的不说。认不出的说法加进第二档词表或 `claimsSaved`，不要给第一档加排除表。开头那句落库时由 `saveAssistantMessage` 补在正文前（`notSavedLead`，重启快照带着），历史重放给模型时换成一行程序说明（`RememberForm.forModel`）。「记忆」页照旧。
- **白名单是唯一的闸**：`AssistantChatPolicy.ASSISTANT_CHAT_TOOLS`，默认拒绝。`ToolRegistry.doExecute` 最前面（MCP、声明工具、JAR 插件分支之前）按项目类型判 `assistantChatRefusal`：不在名单里、或不是内置工具的一律一句白话拒绝；下发、`list_tools` 清单、关键词披露都从 `assistantChatSpecifications` 出发；子 Agent 用 `SUB_AGENT_TOOLS`（同一份去掉五个）。编排器在确认闸与检查点之前也先问一次，免得出一张确认了也不执行的卡。加工具进名单前先证明它碰不到负责范围以外的案件（读、写、删、外发都算）。插件侧第二道：`PluginHostImpl.enter` 与 `HostServiceRegistry.invoke` 在助理工作区里直接拒绝。
- **跨项目只读收到负责范围内**：`ProjectContextHolder.setReadableProjects`，在 `ToolRegistry.doExecute` 与 `ContextAssemblerService.assemble`（含 `fanOut` 的工作线程）每次都设，普通对话设 null。名单里能跨项目读的工具必须经 `ToolFileGuard.rejectIfCannotRead` 或 `mayReadProject`。范围外的附件 / @ 引用不读，只给模型一句「不在你负责的案件里」。团队知识库摘录不注入（助理对话没有 vault_*）。已知取舍：范围是在读取时校验的，范围收窄之前已读进对话历史的内容仍留在该对话里。
- **Markdown 图片进 docx（所有对话、所有入口）**：flexmark 渲染 docx 时会自己读 `file:` 图片、请求 http(s) 图片，所以每处 `DocxRenderer.render` 之前必须先调 `DocxImagePolicy.apply(document)`（现有三处：`AiDocxExportService.renderMarkdownWithProfile`、`FileTools.writeDocxAtRoot`、`DdExportService.renderDocx`）。`data:` 不取网络；http(s) 由它逐跳过 `SsrfGuard.check` 取回并内嵌，直连时连接钉在校验过的地址上（走代理时域名由代理解析，钉不住）；每张 10 MB / 10 秒（含 DNS 与跳转），整篇 30 秒 / 50 MB / 100 张（`LIMITS`），同一地址只取一次但每用一次都占额度；类型缺失或 octet-stream 以能否解码为准；取不到或超额留 alt；`data:` 也过 5000 万像素上限；`file:` 与其它协议一律留 alt；相对路径不动（本来就不嵌入）。助理对话更严：非 `data:` 一律留 alt。没有「按本机路径插图」的合法入口，要加就按 fileId 读项目文件。HTML `<img>` 在现有渲染选项下只是源码文字、不取图，改 HTML 选项前先想到这一条。测试 `DocxImagePolicyTest`、`WriteDocxAssistantImagesTest`、`DdExportImagesTest`（JDK `HttpServer` 遇到没转义的 `|`、`{` 会自己回 400，测这类地址要用裸 socket）。
- **问「哪个案件」的选项**：模型有时把标签或说明整个写成「案件ID 5」。只在助理对话、只对 `ask_user`、只认整段就是编号的（`MatterChoices`，编排器两处 `withMatterNames`）：负责范围内查得到就显示案件名（说明与标签是同一个案件时去掉说明），编号写进落库标记的 `matter` 属性，律师选了之后由 `ContextAssemblerService` 在给模型的那条后面补 `matterId=N`；同名的接上说明，还分不开就都留编号。确认卡、问题、标签与说明里的一段都不动：文件名和律所自己的案号里就有「Matter ID」。
- **create_assignment 的 matterId**：`AssignmentTargets.resolve` 是唯一判定（闸前校验、确认卡、工具执行、`/confirm-card`），只读、不建默认助理（建在确认之后的 `AssignmentService.create`）。助理对话必填且须在负责范围内，交办落在那个案件、归这个助理；案件对话填了别的案件会拒绝。参数说明以 `ToolRegistry.ASSISTANT_PARAM_MARKER` 开头的参数只在助理对话的规格里有，普通对话的规格不变。确认卡：「交给」每种对话都有（还没有默认助理时不写），「案件」只在助理对话里有。
- **交办按确认卡上写的模型运行**（dev-board#2817）：出卡时 `AssignmentModels.forCard` 定成一个具体编号（唯一一处；手选的用手选的，智能 / 自动用该站高档模型，与提示长短无关；模型对比后只改这里），写进 `PendingCall.modelId` 与卡的 `modelId` / `modelName`（事件字段、标记的 `model` / `modelName` 属性）。按钮、消息、手机三条确认路都存它，`/confirm-card` 传来的 `modelId` 只在卡上没写模型时用。到点按 `assistant_assignment.modelId` 运行，不再路由；旧交办存的 `auto` 仍到点再选，空的用默认模型。名字是实际会运行的那个（`knownModelName`：已读到的目录，不联网；本地模型写本地模型；地区不提供的闭源模型会被 `resolve` 换成默认模型，写默认模型的名字）。换站后存的编号在本站没有：两个方向都按 `MODEL_GONE` 暂停，不换模型（交办运行前的 `requireAssignmentModel`，普通对话不走它）。「不提供」只有一处判断 `ChatModelFactory.assignmentModelNotOffered`，按账户实际走的网关、不看站点：密钥走百炼网关（国内站、任一站点的团队账户）看那个网关自己的目录（`PlatformModelCatalog.gatewayLacks`），国际站平台通道看 `notOffered`（dev-board#2835）；本地模型与自备 Key 从不算。说「没有」要目录可靠（`PlatformModelCatalog.requireCertain`：是现在连着的账户自己的、不是刷新失败沿用的、没有一行读不出），否则与没登录一样抛出；说「有」不要求（抛出同目录读不到：这次运行失败，不清空也不按 `MODEL_GONE` 暂停）；网关回 200 但自己少列了型号，客户端看不出来。检查放行之后目录又变了：`adaptPlatformRoute(…, assignmentRun=true)` 走网关时对指定了、目录里没有的型号抛「目录暂时不可用」（这次失败，下次由检查判定），不换默认模型。`knownModelName` 同样按密钥找目录（`PlatformModelCatalog.known`）。升级前的旧交办由 `AssignmentModelUpgrade` 按同一判断一次性清空模型（= 用默认模型；标记 `maintenance.assignmentModelToDefault.done`；说不准或正用本地模型时不改不记、每分钟再试；走网关时即使没有交办指定型号，目录可靠了才记；清空过就停 16 轮（比 `AssignmentEngine.RUN_TIMEOUT` 长），再查没有要清的才记，挡住清空前已带旧编号在排队的那次）。记下之前 `requireAssignmentModel` 不拦、返回 true，编排器这一次用默认模型。清空后的交办跑目录的默认模型，不是设置里的 `ai.defaultModel`（已知）。
- 谁都不负责那个案件时，交办留在原助理名下照常运行，引擎只记一行日志。`DELETE /api/projects/{id}` 拒绝助理工作区。
- 测试：`eval/AssistantChatToolGateTest`（全部内置工具 + 声明工具 / 两种 MCP / JAR 逐个过闸，普通对话规格不变）、`AssistantMatterToolsTest`（真库 + 真注册表）、`AssistantContextAssemblyTest`（附件、当前文档、可读范围）、`AgentOrchestratorInboxTest`（插话、重启、助理已删除）、`eval/AssistantToolOfferingTest`（钉住首轮下发清单）。
- `Project.ASSISTANT` 工作区（每个助理一个，只放它的对话）：判断「是不是正式项目」一律用 `Project.isHiddenWorkspace()`（LOOSE_FILES / SCRATCH / ASSISTANT）。排除处：项目列表（`ProjectService.getUserProjects`、`LocalCoreStore.projectCards` 的 SQL）、建项目与 promote、随手转存与手机对话拷贝的目标、交办工具、`ProjectTaskService.isScratchProject`（写入类工具须另行点名项目）、律所计费 / 客户 / 冲突 / 看板、团队待分派数。**与 SCRATCH 不同**：手机目录、云备份、助手摘要、账户目录、`DesktopRefHandler` 也排除它（SCRATCH 在那几处是要同步的）。新增遍历项目的代码时两种都要想到。

## 现在几点、今天周几（dev-board#2588，2026-12-22）

- **一个时间来源**：`service/UserClock`，只有两档。桌面本机模式用电脑的系统时区；服务器按站点（大陆 Asia/Shanghai，国际 UTC，`siteZone` 与手机个人助理共用）。**服务器上绝不用 `ZoneId.systemDefault()` / `LocalDate.now()` 告诉模型或用户今天几号**（记忆账本「今天是…」、交办目标日期、事项逾期计数都走 `UserClock`）。
- **不发送、不接收客户端时区**（负责人决定，2026-12-22）：对话请求没有时区字段，`/api/site` 没有对应开关，硬塞的字段被忽略。桌面的时区名与偏移也不写进提示词（提示词经平台通道就到我们的云端，`UserClock.zoneMayLeaveThisComputer`）；只写当地的日期与钟点。钉子：`AiAgentControllerTest.chatRequestHasNoTimeZoneField`、`SiteControllerTest`、`ContextAssemblerServiceTest`（两条）、`retry-rejected-send.test.mjs`、`appLanguage.test.js`。要改先问负责人并核对隐私说明。
- **星期与「明天 / 本周 / 下周」由代码给**：`DateContext`（纯函数）写进易变段的当前时间下面，五周对照表 ≤640 字符：行首标上周（已过去）/ 本周 / 下周 / 更晚，今天、明天、后天直接标在那一格上；用户这句话里写到的日期另算一行（`DateFacts.asked`）。模型自己推会错（把周四说成周三）。DEBUG 日志 `[Clock]` 打这一段，不含对话正文。手机个人助理用同一份。
- **代码不核对、不改写回答里的日期与星期**：星期与相对日期只靠上面的对照表保证；**提示里一句都不提文件写的星期**：两次各 30 题的真实模型复验，只要提示说「文件写的星期与表不同时……」，模型就开始推年份（「星期四对得上 2025 年，庭已经开过了」）或说「与通知一致」。这件事只由工具结果里的 `DateFacts` 那一行说，别再加回来。曾经做过的「星期不符就加注」方案因为会给对的日期误加注，没有随本版发布。
- **建议语里不出现日期、星期或「明天」这类词**（`SuggestionDates.mentionsADay`）：含有就整条不要，提示词也这么要求；不再给它日历。语言按用户最近那句（`AgentOrchestrator.inLanguageOf`），不对也不要。
- **别的闸别把对的日期改没了**：`relistNudgeIfNeeded` 认 `task_list` 与助理对话的 `list_matter_tasks`，重查提示要求保留从文件读到的期限；`Arithmetic.findMismatches` 不管推算星期的「÷ 7」（商取整或进一、句子没说到钱）与写对的整除商 / 余数，「≈」按舍入容差算。给模型的内部提醒写明「不要在回答里复述」，回答里没有代码过滤。
- **案件对话问日期**：易变段日期那几行后面有一条「先日程、再近期文件（最多 10 份）、没看文件不说没有」（`matterDatesRule`；问答模式只留后半）；助理对话在 `AssistantPrompt`，Office 会话与交办运行不挂。
- **「接下来一周」与「下周」**（负责人裁定，dev-board#2844）：接下来一周 / 未来一周 / 未来七天 / 这几天往后一周、the next week / next 7 days / coming week 是今天起七天；下周、不带 the 的 next week 是下一个周一至周日。起止日期由 `DateContext.comingWeek` 写在对照表末尾，对话、助理、交办运行、Office/WPS 窗格、手机个人助理都经 `DateContext.calendar` 拿到同一份；周五、周六、周日另有一句：问「下周」也从今天查起，今天到周日到期的每一项都点出来（真模型实测：只写「周一之前有到期的」会漏掉今天到期的；手机 `read_calendar` 从周一查起时，今天到周日的事项不会出现在结果里）。「本周 / 下周 / 接下来一周」这些说法同时会放回日程工具（`ToolDisclosurePolicy` 的 task 关键词）。钉子：`DateContextTest`、`ContextAssemblerServiceTest`、`MobileAssistantServiceTest`、`ToolDisclosurePolicyTest`。

## 日期的事实由代码给，回答不被代码碰（dev-board#2588，2026-12-22）

真实模型会把后天说成明天、把去年已付的款当成本周待付、照抄文件印错的星期还说日历也是这样，也会漏掉没读的文件。做法只有一条：**代码把算好的事实放进给模型的内容，绝不核对、改写、加注模型的回答。**

- **日期清单 `DateFacts`（纯函数）：白名单，宁可不说**：`read_matter_file` / `extract_file_text` 的正文后面附一块，只有两种行。①写着四位年份的几种原样写法（`2026年12月25日`、`二〇二六年十二月二十五日`、`2026-12-25`、`2026/12/25`、`December 25, 2026`、`on 25 December 2026`），前后的字也只认列出来的（「日」后面跟着数字的只认钟点：`24时`、`9 时 30 分`、`9:30`、`9∶30`，钟点后 12 字内写着「农历」的不说，dev-board#2809）：星期、与今天的关系，都是日历事实。②没写年份的，只有后面紧跟着括号里的星期、且 45 天内会到：「如果是今年，就是……年份请向律师确认」。同一句里（含折下来的上一行）写着年份，或说了去年 / 上年 / last year 一类，就不说，也不去推是哪一年。分页切断的那一头，连同认日期时看得到的前后文，一律不说（`ToolFileGuard.pageOf` 看回执抬头定哪一头被切，认不出当两头都切；`DateSourcesTest` 逐字切过）。星期只认紧跟着的括号，或行首 / 介词后的 `Friday, December 25, 2026`，且上下三行只有这一个星期。
- **别放宽，也别再推年份**：三次独立审查里，按落款、进入案件的日期、最近一次、列表另一头去推年份全都会说错；`3号房`、`Page 2 of 3 December`、`2000 Preferred Shares`、`24 Dec 25`、`Unity 2022.3.10`、姓 Sun 的签字人也都曾被认成日期或星期。代价是很多真日期一句不说（`12月31日前`、`December 28, 2026 9:30`、`2026.12.25`），模型仍有原文与对照表。改识别规则先跑 `DateFactsTest`：`date-facts/snippets.txt` 逐条逐字，变了的要人工看过。
- **用户自己问到的日期（`DateFacts.asked`）同一套规矩**：没写年份的只说最近的将来一次并请他说明，从不说「已过去」。
- **正则不许有无界的空隙**（一段 8 万个空格曾把对话卡死）：最多看 20 万字、200 毫秒，超时不附清单，只写「日期没有逐条核算」，「只读了一部分」照说。最多 40 个、整块 ≤3000 字符，先留快要到的。
- **只拼进给模型的那一条消息**（`AgentOrchestrator.dateAppendix`，原生与 XML 两条路）：工具自己的返回值不变，过程卡、`executionLog`（下一轮的历史）、`FileCoverageGate`、`StuckDetector` 拿到的都是原文。所以 SSE 与库里看不到这一块，要看用 DEBUG 日志 `[DateFacts]`。正文先由 `ToolFileGuard.pageToolText` 截断，再附。给模型的正文另外把冒充系统说明的行标明并换掉「系统」二字（`DateFacts.unsigned`，去零宽字符、不分大小写后比对），引号等其余文字不动——模型要照着逐字引用、改文件。不要挪进 `FileTools`：Python 沙箱、子 Agent、审阅、交办都直接用它的返回值。
- **不附的地方**：交办运行、Office / WPS 会话（`datesFromFiles`）；子 Agent、`review_files`、MCP、插件、手机个人助理不经过这条路。
- **日程工具**：`list_matter_tasks` 与 `task_list` 的结果里只有日期、星期，末尾的近期文件见「日程工具末尾点名近期文件」。**「明天 / 本周」、文件 ID、给 AI 的要求一律经 `ToolContext.noteToModel` 只写给模型**：工具结果会落库、过几天再给模型看，律师在过程卡里也看得到。`modelNote` 只有编排器在普通对话与助理对话里给；交办、Office / WPS、MCP、插件、子 Agent 为 null。
- **没读的近期文件（`DateSources`）**：问的是日期时，每次请求模型前重算一条提示贴在栈尾，点名「没打开 / 没能读取 / 只读了一部分」的近期文件与附件，有回应就拿掉，不进历史。账在 `FileReadLedger.chat`（整个对话），它与交办的账本分开，**普通对话绝不能 `arm`**。**说错一句「没打开」是假话**：任何把文件内容给模型的途径都要记账（`DateSources.noteText` 按参数与结果里的文件 ID / 文件名登记，子 Agent 也过它；读不出指的是哪份的加进 `OPAQUE`）；应用重启过的对话（`tracked=false`）没有记录就什么都不说。附件的截断 / 读不出 / 留着没读由 `ContextTurnSink` 的 `notice` 与 `bodyMissing` 报来；运行中插话的附件正文不进消息栈，算没打开。列表行的格式 `- fileId=N，名字，进来或更新于 日期` 是 `DateSources.ROW` 的契约。
- 钉子：`DateFactsTest`、`DateSourcesTest`、`DateContextTest`、`AgentOrchestratorDateFactsTest`、`AssistantMatterToolsTest.theScheduleAlwaysNamesTheRecentFiles`、`TaskToolsTest`。

## CourtListener 美国判例连接器（dev-board#2564）
- `service/legal/courtlistener/` 负责固定官方域名、禁重定向、有界响应/摘录与超时；`CourtListenerTools` 三项工具归 legal，READ，Ask 可用。组件可用性及每次执行均检查当前用户/账户的 enabled + encrypted token；未启用/未配置不下发也不外联。Settings 的测试连接亦要求先保存并启用，关闭操作不发网络请求。
- `CourtListenerController` `/api/connectors/courtlistener` GET/PUT 与 POST `/test`；写和测试必须回传读取的 `X-MCP-Scope`，令牌只写不读，复用 `PluginCredentialStore`。
- `CourtListenerConnectorCard.vue` 挂在设置的外部工具连接；`legalReferences.js` 解析真实工具回执复用法律卡片/依据页，历史回放和模型自写 JSON 不提升为已核验。verified 只表示引文匹配，ambiguous 展示候选；检索和摘录只是 retrieved，不推断判例仍有效。前端文案独立 `courtlistener` 命名空间（20 语言）。
- 回归：`CourtListenerConnectorTest`（随机本机 HTTP、合成判例、加密凭据、关闭零请求）；`tests/legal-references/courtlistener.test.mjs` 与 `tests/courtlistener-ui/run.mjs`（真实组件、mock API；不能称真实 CourtListener 账户联调）。

## 「没有就建」的并发首建（dev-board#2651）

两个请求都查不到、都插入时，后一个撞唯一约束。**在同一事务里 catch 再重读没有用**：事务已经坏了，提交时照样失败。
用 `service/FirstCreate.run(transactions, work)` 把整段放进新事务重跑，第二遍就能查到。已在外层事务里时它加入外层、不重跑（只有外层能重来）；
不要改成 `REQUIRES_NEW` 绕开：外层占着一条连接再要一条，连接池会被占满，外层回滚时记录也留了下来。已用：个人与项目记忆空间及索引、标签、系统设置。
回归：`FirstCreateConcurrencyTest`（6 个线程同时起步）。

## 被跨境同意卡拦下的提问（dev-board#2750）

- 发送前被拦不是发送失败：不弹提示、不回填输入框。那条提问记在 `ChatInterface.vue` 的 `blockedDraft`，点「同意」或「改用内地模型」后原样重发；服务端收下才清输入框与暂存草稿，且只清还是这一条的那份。
- 用户没点就换对话或离开，字要还给他（`giveBackBlockedWords`、`unsentText`）；`sendQuickPrompt` 发的现成句子不还。
- 卡片由重发换掉整条气泡来收，`RootBubble` 不许自己先把 `consentRequired` 置假：重发可能没开始。
- 重发截断后到 `sendMessage` 之间**不能 await**：第一条提问会经过空状态，输入框被换掉，用户刚打的字就没了。
- 回归：`tests/chat-presentation-ui/cross-border-consent.mjs`（真组件，不在 CI）、`tests/chat/consent-blocked-draft.test.mjs`。

## 某一问的下落（dev-board#2750）

- `utils/askedTurn.js` 从气泡里读「这一问」走到哪了：`gone / running / waiting / finished / failed`；`ChatInterface` 暴露 `lastAsked()`、`turnState(id)`。欢迎页示例（`pages/project-overview/firstTaskRunner.js`）按它判断示例有没有结果，同一段对话里问别的问题不算；示例那一问被回退或换了对话就结束等待。
- 原样重发可能换新的 `clientRequestId`，要把 `askedAs` 传给 `sendMessage`，否则重发后就认不出是同一问。
- `menu-state` 在最后一问变了时也会发。
- 回归：`tests/chat/asked-turn.test.mjs`、`tests/project-home/first-task-runner.test.mjs`。
