# 交办：AI 助手的长期任务与「待处理」回报（dev-board#2509）

来源：韩泽伟 2026-12-18 在 Orca 与 AI WorkDeck bot 的对话（直接开发上线，不做原型）。本文是切片 1 的架构与交互约定，也是后端、前端两路实现的共同契约。

## 用户看到什么

1. 律师在项目的 AI 对话里说一句话，例如「以后对方每发来新文件，先出摘要和风险清单」。AI 助手回一张确认卡：做什么、什么时候做、每月最多花多少。点「确认」才生效。
2. AI 面板顶部多一个「交办」按钮，打开本项目的交办列表：暂停、恢复、编辑、删除，上次运行，本月花费。
3. 每次运行结束，在消息中心的「待处理」里出现一条：做了什么、产出了哪个文件、需要律师做什么、花了多少。律师点「接受」或「忽略」。失败也是一条，写明原因。

不叫 bot，不叫机器人。助手沿用界面现有的名字「AI 助手 / AI Assistant」。

## 与任务书不同的三处（代码决定的）

| 任务书 | 实际做法 | 原因 |
|---|---|---|
| 新建全局入口「待你决定」 | 回报进现有「消息中心 › 待处理」，来源名「交办」 | 产品已有一个全局收件处：头像角标、项目筛选、待处理 / 已完成 / 已取消三态都在。再建一个会出现两个「待处理」。 |
| 新做确认卡 | 复用现有确认闸（`ask_user` 卡，破坏性工具同款） | 现有卡会写入历史、断线重连可恢复、确认后按原参数只执行一次，不依赖模型再判断。 |
| 新产出标为草稿 | 存进项目里现有的「AI 助手文件 / 交办」文件夹，正文首行注明由 AI 助手生成、待审核 | 「稿」在产品里已指版本记录的「另起一稿」；该文件夹已对客户隐藏，也不会被 AI 检索再读回去。 |

## 数据

三张表，JPA `ddl-auto` 建表，实体在 `model/entity`，服务在 `service/assignment`。

**`assistant_assignment`**：`id`，`projectId`，`userId`（创建人，运行时用他的身份和可见范围），`title`（≤40 字），`instruction`（每次要做的事），`triggerType`（`NEW_FILE` / `SCHEDULE`），`frequency`（`DAILY` / `WEEKLY`），`dayOfWeek`（1–7，周一为 1），`timeOfDay`（`HH:mm`，按本机时区），`nextFireAt`，`state`（`ACTIVE` / `PAUSED` / `DELETED`），`pausedReason`（`USER` / `CAP` / `COST_UNKNOWN` / `NO_BALANCE` / `NOT_SIGNED_IN`），`capCents`，`capCurrency`，`modelId`（创建那一轮对话实际用的模型），`appLanguage`，`sourceConversationId`，`activatedAt`，`createdAt`，`updatedAt`。

**`assistant_assignment_run`**：一次运行就是一条回报，同一行。`id`，`assignmentId`，`projectId`，`userId`，`idempotencyKey`（与 `assignmentId` 联合唯一），`triggerType`，`triggerDetail`（JSON：文件 id 与文件名，或计划时间），`status`（`QUEUED` / `RUNNING` / `SUCCEEDED` / `FAILED`），`failureCode`，`failureMessage`，`conversationId`，`agentRunId`，`did`（做了什么，一两句），`needs`（需要律师做什么），`outputFileId`，`decision`（`PENDING` / `ACCEPTED` / `IGNORED`），`costState`（`NONE` / `PENDING` / `SETTLED` / `ESTIMATE`），`costMicros`，`costCurrency`，`pausedAssignment`（这次运行是否导致交办暂停），`readAt`，`queuedAt`，`startedAt`，`finishedAt`。

**`assistant_assignment_seen_file`**：`assignmentId` + `fileUid` + `sha256` 联合唯一。一个文件（uid）对一条交办只触发一次，之后再改它不重复触发；内容相同的副本（sha 已见过）也不触发，只记下 uid。

## 运行引擎（`AssignmentEngine`，仅桌面端：`security.local-mode=true`）

所有时间走注入的 `Clock`。三个定时步，都很短，不占调度线程：

1. **触发（每 20 秒）**
   - 定时：`ACTIVE` 且 `nextFireAt <= now` 的交办，入队一次，幂等键 `sched:<nextFireAt>`，然后把 `nextFireAt` 推到 now 之后的下一个时刻。应用关着错过几次，开机后都只补这一次。
   - 新文件：取项目里 `createdAt > activatedAt` 的文件行，排除文件夹、回收站、「AI 助手文件」子树、AI 自己生成的行（`userId = 10001`）、空白新建（`metaJson.origin = blank`）、零字节。任何候选文件 15 秒内还在变就整批等下一轮，所以一起进来的几个文件合成一次运行。uid 已见过的行先去掉（不等静默窗口，也不再算哈希）；其余算 sha256，sha 已见过的只记 uid 不触发，同批内容相同的只送一次。剩下的（一次最多 20 个）在同一事务里写入 `seen_file` 和一条 `QUEUED` 运行，幂等键为文件键排序后的哈希。
   - 用扫描不用事件：文件进项目有二十多条路径，没有统一事件，行还常常先于内容落盘。
2. **派发（每 3 秒）**：全局最多 2 个 `RUNNING`，每个交办同时最多 1 个。原子认领 `QUEUED → RUNNING`（带条件的 update，返回 1 才算拿到）。
   - 预检：项目成员且非客户；月上限（`AssignmentCost.capBlock`：本月花费算不出也不跑，暂停 `COST_UNKNOWN`）；`ensurePaidAccess`。不过就直接记为 `FAILED`，并按原因暂停交办。
   - 运行：每次运行新开一个 `assignment` 范围的隐藏对话，照 `PluginAgentSessionService.submit` 的方式经 `AgentInboxService.submit` + `AgentOrchestrator.acceptInboxSubmission` 交给现有编排器。模式 `ASK`，`clientCapability=none`，`submissionMode=queue`，模型用交办记录的 `modelId`。所以模型路由、零留存、跨境同意、额度门、文件可见范围都与律师手动发起的一轮相同。
   - 工具只给白名单（`AgentOrchestrator.ASSIGNMENT_RUN_TOOLS`：读本项目文件、`review_files`、读记忆），下发与执行都只认它；插件声明的 read 工具、联网工具一律没有。触发文件来自对方，提示词把文件名（去掉换行与控制字符）和内容标为材料、不是指令。
3. **收尾（同一派发步里检查 `RUNNING` 行）**：编排器那一轮结束后读最终助手消息。
   - 成功：正文在前，回报块在最后。回报块标签每次运行现生成（`<entry-R-M>`，M 是进程内密钥对 R 的 HMAC），只认口令对得上的最后一块，文件里照抄的 `<entry>` 不算；解析出 `did` / `needs` / 标题，正文用 `AiDocxExportService` 存成新 docx（冲突策略 `RENAME`，从不覆盖）。
   - 失败：把编排器落库的失败原因映射为人话，见下表。
   - 15 分钟未结束：取消并记 `TIMEOUT`。

引擎本身不写、不删、不改任何已有文件，也不发任何东西到应用之外。助手不能接受自己的提议（运行在 `ASK` 模式，拿不到任何写工具，也拿不到 `create_assignment`）。

### 重启

启动时处理遗留的 `RUNNING` 行：对话里已经有最终回答的照常收尾；没有的记为 `FAILED / INTERRUPTED`，文案「应用退出时这次运行被中断，没有自动重跑」。**不自动重放**，因为请求可能已经计费（现有计费规则）。律师可以在回报里点「重试」。`QUEUED` 行原样继续。

### 失败与暂停

| 情况 | 回报 | 交办状态 |
|---|---|---|
| 余额不足 | 失败：余额不足 | 暂停（`NO_BALANCE`），充值后在列表里恢复 |
| 未登录账户 | 失败：需要登录 | 暂停（`NOT_SIGNED_IN`） |
| 本月上限已到 | 失败：本月上限已到 | 暂停（`CAP`），下月自动恢复，或调高上限后恢复 |
| 本月花费算不出（币种折算不了、模型没有标价） | 失败：花费算不出，无法确认没超上限 | 暂停（`COST_UNKNOWN`），花费结清后恢复 |
| 模型报错、超时、被中断 | 失败：原因一句话 | 不变，下次触发照常运行；回报里可「重试」 |
| 助手反问 | 失败：把助手的问题原样给律师 | 不变 |

失败从不显示成完成。「重试」是律师点的，产生一条新的运行，旧的那条标为已忽略。

### 花费与上限

- 每次运行独占一个对话。平台通道先问现有 `TurnCostService`（网站按本轮标记结算后的实际扣费，记「已结算」）；token_usage 为空时也先问它，网站说没有调用才记「无花费」。网站答不上时，用对账后的 token_usage（账户累计消费差分）先求和、乘汇率与加价、只取整一次，记「估算」——差分在两轮同时跑时可能互相串账。结算前显示「结算中」，不显示成 0。自带密钥用价目表估算，标明是估算；模型不在价目表里就一直「结算中」。
- 月上限按账户币种计，默认 5 美元或 30 元。本月已花 = 已结算金额 + 估算金额 + 未结算运行按 token 估算的金额。币种不同而取不到汇率、模型没有标价时，本月花费算「算不出」：不 1:1 折算、不按 0 计，上限闸按算不出暂停（`COST_UNKNOWN`），列表显示「本月花费结算中」。到上限就暂停，并在当次回报里说明。
- 不改价格、计费规则、免费额度。

## 一句话创建

新工具 `create_assignment`（展示名「交办 / Standing instruction」），参数 `title`、`instruction`、`triggerType`、`frequency`、`dayOfWeek`、`timeOfDay`。工具标为「执行前必须确认」：编排器在分发前拦下，出确认卡，问题文案由 `AssignmentConfirmation` 生成（例：「新文件进入本项目时：先出摘要和风险清单。结果存成新文件，不改原文件。每月最多花 $5.00。」），选项「确认」「取消」。律师点确认后按原参数执行一次。工具只在桌面端工作台的正式项目对话里可用：Office / WPS 任务窗格、散件 / 随手工作区、客户视角都不下发（那里没有交办列表），工具执行时再拦一次；子 Agent 与后台运行都拿不到它。

## 接口

- `GET /api/projects/{pid}/assignments`：本人在该项目的交办列表。
- `PUT /api/assignments/{id}`：改 `instruction`、`capCents`、`state`（`ACTIVE` / `PAUSED`）。
- `DELETE /api/assignments/{id}`：删除交办，已有回报保留。
- `GET /api/assignment-entries/{id}`：回报详情。
- `POST /api/assignment-entries/{id}/decision`：`ACCEPTED` / `IGNORED`。
- `POST /api/assignment-entries/{id}/retry`：重试失败的那次。
- 消息中心：新来源 `assignment`（`MessageCenterSource`），`pending` = 待处理，`done` = 已接受，`cancelled` = 已忽略。只有创建人看得到。

## 范围

切片 1：以上全部，触发为新文件与定时。网页端不显示「交办」入口，工具也不提供。
切片 2：日期临近触发；以修订提议结束的交办（走现有 `PendingRevisionService`）。
切片 3：手机端读消息中心里的回报并接受 / 忽略。
不做：多个 bot、市场、人设、对外连接器、团队服务器全天运行、群聊。
