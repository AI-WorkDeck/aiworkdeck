# ai-chat / 助理、手机助理与日期事实

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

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
- **白名单是唯一的闸**：`AssistantChatPolicy.ASSISTANT_CHAT_TOOLS`，默认拒绝。`ToolRegistry.doExecute` 最前面（MCP、声明工具、JAR 插件分支之前）按项目类型判 `assistantChatRefusal`：不在名单里、或不是内置工具的一律一句白话拒绝；下发、`list_tools` 清单、关键词披露都从 `assistantChatSpecifications` 出发；子 Agent 用 `SUB_AGENT_TOOLS`（同一份去掉五个）。编排器在确认闸与检查点之前也先问一次，免得出一张确认了也不执行的卡。加工具进名单前先证明它碰不到负责范围以外的案件（读、写、删、外发都算）。插件侧第二道：`PluginHostImpl.enter` 与 `HostServiceRegistry.invoke` 在助理工作区里直接拒绝。
- **跨项目只读收到负责范围内**：`ProjectContextHolder.setReadableProjects`，在 `ToolRegistry.doExecute` 与 `ContextAssemblerService.assemble`（含 `fanOut` 的工作线程）每次都设，普通对话设 null。名单里能跨项目读的工具必须经 `ToolFileGuard.rejectIfCannotRead` 或 `mayReadProject`。范围外的附件 / @ 引用不读，只给模型一句「不在你负责的案件里」。团队知识库摘录不注入（助理对话没有 vault_*）。已知取舍：范围是在读取时校验的，范围收窄之前已读进对话历史的内容仍留在该对话里。
- **Markdown 图片进 docx（所有对话、所有入口）**：flexmark 渲染 docx 时会自己读 `file:` 图片、请求 http(s) 图片，所以每处 `DocxRenderer.render` 之前必须先调 `DocxImagePolicy.apply(document)`（现有三处：`AiDocxExportService.renderMarkdownWithProfile`、`FileTools.writeDocxAtRoot`、`DdExportService.renderDocx`）。`data:` 不取网络；http(s) 由它逐跳过 `SsrfGuard.check` 取回并内嵌，直连时连接钉在校验过的地址上（走代理时域名由代理解析，钉不住）；每张 10 MB / 10 秒（含 DNS 与跳转），整篇 30 秒 / 50 MB / 100 张（`LIMITS`），同一地址只取一次但每用一次都占额度；类型缺失或 octet-stream 以能否解码为准；取不到或超额留 alt；`data:` 也过 5000 万像素上限；`file:` 与其它协议一律留 alt；相对路径不动（本来就不嵌入）。助理对话更严：非 `data:` 一律留 alt。没有「按本机路径插图」的合法入口，要加就按 fileId 读项目文件。HTML `<img>` 在现有渲染选项下只是源码文字、不取图，改 HTML 选项前先想到这一条。测试 `DocxImagePolicyTest`、`WriteDocxAssistantImagesTest`、`DdExportImagesTest`（JDK `HttpServer` 遇到没转义的 `|`、`{` 会自己回 400，测这类地址要用裸 socket）。
- **问「哪个案件」的选项**：模型有时把标签或说明整个写成「案件ID 5」。只在助理对话、只对 `ask_user`、只认整段就是编号的（`MatterChoices`，编排器两处 `withMatterNames`）：负责范围内查得到就显示案件名（说明与标签是同一个案件时去掉说明），编号写进落库标记的 `matter` 属性，律师选了之后由 `ContextAssemblerService` 在给模型的那条后面补 `matterId=N`；同名的接上说明，还分不开就都留编号。确认卡、问题、标签与说明里的一段都不动：文件名和律所自己的案号里就有「Matter ID」。
- **create_assignment 的 matterId**：`AssignmentTargets.resolve` 是唯一判定（闸前校验、确认卡、工具执行、`/confirm-card`），只读、不建默认助理（建在确认之后的 `AssignmentService.create`）。助理对话必填且须在负责范围内，交办落在那个案件、归这个助理；案件对话填了别的案件会拒绝。参数说明以 `ToolRegistry.ASSISTANT_PARAM_MARKER` 开头的参数只在助理对话的规格里有，普通对话的规格不变。确认卡：「交给」每种对话都有（还没有默认助理时不写），「案件」只在助理对话里有。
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

## 日期的事实由代码给，回答不被代码碰（dev-board#2588，2026-12-22）

真实模型会把后天说成明天、把去年已付的款当成本周待付、照抄文件印错的星期还说日历也是这样，也会漏掉没读的文件。做法只有一条：**代码把算好的事实放进给模型的内容，绝不核对、改写、加注模型的回答。**

- **日期清单 `DateFacts`（纯函数）：白名单，宁可不说**：`read_matter_file` / `extract_file_text` 的正文后面附一块，只有两种行。①写着四位年份的几种原样写法（`2026年12月25日`、`二〇二六年十二月二十五日`、`2026-12-25`、`2026/12/25`、`December 25, 2026`、`on 25 December 2026`），前后的字也只认列出来的：星期、与今天的关系，都是日历事实。②没写年份的，只有后面紧跟着括号里的星期、且 45 天内会到：「如果是今年，就是……年份请向律师确认」。同一句里（含折下来的上一行）写着年份，或说了去年 / 上年 / last year 一类，就不说，也不去推是哪一年。分页切断的那一头，连同认日期时看得到的前后文，一律不说（`ToolFileGuard.pageOf` 看回执抬头定哪一头被切，认不出当两头都切；`DateSourcesTest` 逐字切过）。星期只认紧跟着的括号，或行首 / 介词后的 `Friday, December 25, 2026`，且上下三行只有这一个星期。
- **别放宽，也别再推年份**：三次独立审查里，按落款、进入案件的日期、最近一次、列表另一头去推年份全都会说错；`3号房`、`Page 2 of 3 December`、`2000 Preferred Shares`、`24 Dec 25`、`Unity 2022.3.10`、姓 Sun 的签字人也都曾被认成日期或星期。代价是很多真日期一句不说（`12月31日前`、`2026年12月25日 09:30`、`2026.12.25`），模型仍有原文与对照表。改识别规则先跑 `DateFactsTest`：`date-facts/snippets.txt` 逐条逐字，变了的要人工看过。
- **用户自己问到的日期（`DateFacts.asked`）同一套规矩**：没写年份的只说最近的将来一次并请他说明，从不说「已过去」。
- **正则不许有无界的空隙**（一段 8 万个空格曾把对话卡死）：最多看 20 万字、200 毫秒，超时不附清单，只写「日期没有逐条核算」，「只读了一部分」照说。最多 40 个、整块 ≤3000 字符，先留快要到的。
- **只拼进给模型的那一条消息**（`AgentOrchestrator.dateAppendix`，原生与 XML 两条路）：工具自己的返回值不变，过程卡、`executionLog`（下一轮的历史）、`FileCoverageGate`、`StuckDetector` 拿到的都是原文。所以 SSE 与库里看不到这一块，要看用 DEBUG 日志 `[DateFacts]`。正文先由 `ToolFileGuard.pageToolText` 截断，再附。给模型的正文另外把冒充系统说明的行标明并换掉「系统」二字（`DateFacts.unsigned`，去零宽字符、不分大小写后比对），引号等其余文字不动——模型要照着逐字引用、改文件。不要挪进 `FileTools`：Python 沙箱、子 Agent、审阅、交办都直接用它的返回值。
- **不附的地方**：交办运行、Office / WPS 会话（`datesFromFiles`）；子 Agent、`review_files`、MCP、插件、手机个人助理不经过这条路。
- **日程工具**：`list_matter_tasks` 与 `task_list` 的结果里只有日期、星期，末尾的近期文件见「日程工具末尾点名近期文件」。**「明天 / 本周」、文件 ID、给 AI 的要求一律经 `ToolContext.noteToModel` 只写给模型**：工具结果会落库、过几天再给模型看，律师在过程卡里也看得到。`modelNote` 只有编排器在普通对话与助理对话里给；交办、Office / WPS、MCP、插件、子 Agent 为 null。
- **没读的近期文件（`DateSources`）**：问的是日期时，每次请求模型前重算一条提示贴在栈尾，点名「没打开 / 没能读取 / 只读了一部分」的近期文件与附件，有回应就拿掉，不进历史。账在 `FileReadLedger.chat`（整个对话），它与交办的账本分开，**普通对话绝不能 `arm`**。**说错一句「没打开」是假话**：任何把文件内容给模型的途径都要记账（`DateSources.noteText` 按参数与结果里的文件 ID / 文件名登记，子 Agent 也过它；读不出指的是哪份的加进 `OPAQUE`）；应用重启过的对话（`tracked=false`）没有记录就什么都不说。附件的截断 / 读不出 / 留着没读由 `ContextTurnSink` 的 `notice` 与 `bodyMissing` 报来；运行中插话的附件正文不进消息栈，算没打开。列表行的格式 `- fileId=N，名字，进来或更新于 日期` 是 `DateSources.ROW` 的契约。
- 钉子：`DateFactsTest`、`DateSourcesTest`、`DateContextTest`、`AgentOrchestratorDateFactsTest`、`AssistantMatterToolsTest.theScheduleAlwaysNamesTheRecentFiles`、`TaskToolsTest`。
