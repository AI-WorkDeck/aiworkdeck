---
name: client-agent
description: 客户问答助手领域（dev-board#1896）。任务涉及律师用知识库为受邀客户搭建 AI 问答助手、案件库上的助手运行与计费、客户门户的「AI 助手」页签、客户问题转律师待办时，先读本文档再动代码。
---

# 客户问答助手（client agent）领域地图

来源：dev-board#1896（用户 2026-12-01 决定：仅限受邀客户、经现有客户门户访问码使用；只依据律师选定的知识作答并标明是 AI；超出范围或高风险的问题转成律师待办）。B1 搭建与测试、B2 案件库运行与律师计费、B3 客户端与转律师已落地；B4 律师审计看板未做。

## 关键文件

| 层 | 文件 | 作用 |
|---|---|---|
| 共享 | `backend/.../service/clientagent/ClientAgentDefinition.java` | 访谈答案（名称、问候、客户是谁、可答范围、必须转律师、语气、称呼、文件夹）；草稿、测试、发布同一形状，带长度上限 |
| 共享 | `ClientAgentKnowledge.java` | 笔记切块（标题/段落，≤1200 字）+ 关键词检索（拉丁词、数字、汉字二元组，按稀有度加权），摘录 ≤9000 字；发布上限 300 篇 / 200 万字 |
| 共享 | `ClientAgentPolicy.java` | 不问模型直接转律师的判定（本案具体期限/开庭/传票/紧急词、客户要求找律师、律师列的事项；一般流程和大致用时不硬拦，交模型按资料答，dev-board#1999）、系统提示、模型 JSON 回复解析（区分 `lawyer_topic` 与 `out_of_scope` 两种理由，dev-board#2002；不是干净的 answer 一律转律师）、纯文本清理 |
| 共享 | `ClientAgentRunner.java` | 一次作答：`PlatformAiUserScope.call(付费人, getPlatformAnswerModel(60s,1500,空回用量))`，记 `recordPlatformUsage`；`ClientAgentService.generate` 外面套 `PlatformAiUserScope.callAskedBy(客户)`，国际站服务器的地区闸要看客户和付费律师两个人（dev-board#2990） |
| 案件库 | `ClientAgentBudget.java`、`ClientAgentCost.java` | 每位客户每月的 AI 费用上限（dev-board#3010）：提问前按最高可能预留（每次模型调用一行 `client_agent_hold`）、答完按用量结清、没人管的由 `tidy()` 收拾；价格与系数来自 `PlatformModelCatalog` 和付费人的平台密钥 |
| 案件库 | `ClientAgentService.java` + `controller/ClientAgentController.java` | 发布/暂停/删除、客户提问（异步作答、限流）、请律师处理、待办与回复；仅 server 模式（本机回 404） |
| 案件库 | `model/entity/ClientAgent*.java`、`repository/ClientAgent*Repository.java` | 表 `client_agent`（每案卷一个，`owner_user_id` = 最近一次发布人 = 付费人）、`client_agent_doc`（知识快照）、`client_agent_message`、`client_agent_escalation`、`client_agent_spend`（案卷 + 客户 + 月，费用与提醒状态）、`client_agent_hold`（逐次调用的预留、单价与计入金额）。删除助手不删后两张，否则删了重发就能清零；删案卷时前四张同一事务一起删，后两张留着核对花费（`ProjectDeletionRetention.KEPT`；只有编号、模型、时间和金额，没结清的由 `ClientAgentBudget.tidy` 照常结清，不要往里加问答内容）（`ProjectService.PROJECT_SCOPED_ENTITIES`，`client_agent_doc` 没有案卷列、在循环前单独按助手删；与 `legal/PRIVACY.md` 一致，dev-board#3020） |
| 桌面 | `ClientAgentBuilderService.java` + `controller/ClientAgentBuilderController.java` | `/api/client-agent-builder/*`：文件夹（当前 vault）、草稿（`SystemSettingService` 键 `clientAgent.draft.<projectId>`）、测试对话（律师自己的账户）、发布与待办经 `CloudSyncService.proxyClientAgent` 转案件库 |
| 桌面 | `ClientAgentPublishedCopy.java` | 本机记下最近一次发布的笔记路径与内容指纹（不含正文），比对发布后的更新（dev-board#3010） |
| 桌面 | `ClientAgentMessageCenterSource.java` | 消息中心：每个案件库连接一次 `GET /api/client-agent/escalations/mine`（待处理）和一次 `/notices/mine`（费用提醒，不计入待处理数；旧案件库 404 = 没有提醒；读不到时待办照常显示），target `{kind:'client-agent', projectId}` |
| 前端 | `components/client-agent/ClientAgentBuilder.vue`、`pages/project-overview/clientAgentTab.js` | 工作台标签 `tabType:'client-agent'`（单例、随标签快照恢复）；入口在「客户协作」面板 |
| 前端 | `components/dd/ClientAgentChat.vue`、`DdClientWorkspace.vue` | 门户第三个页签（助手开放时才出现；无清单时默认打开） |
| 前端 | `services/clientAgent.js`、`locales/*/clientAgent.js` | 接口与 20 语种文案 |

## 契约

- **知识只走「发布快照」**：案件库没有 vault。改了笔记要重新发布；客户只看得到律师明确发布过的内容。`AI Memory/`（团队内部记忆，dev-board#2000）在服务端多层拦截（`ClientAgentDefinition.isInternalMemoryPath`）：搭建页目录列表不返回、草稿/定义解析剔除、桌面快照/比对不读取、案件库发布 `docsFrom` 与运行期 `load` 一并过滤，绝不暴露给客户。路径里任何一层是它都算；名字只认原名（不分大小写、不计首尾空格）和知识库回收处重名时加的「空格＋序号」（1–99）。名字相近的普通文件夹（「AI Memory 芯片采购」「AI_Memory」「AI Memory 2026」）和单个文件「AI Memory.md」照常可选、可答。
- **删案卷 = 彻底删，助手跟着没**（dev-board#3020，没有「最近删除」）：凡是往一个案卷里写助手内容的事务，先 `lockCase()`（与删案卷同一把 `project` 行锁），锁不到就什么都不写；漏一处，删除同时答完的问题就会留下没人管的行。服务器网页上的删除确认框用 `serverClientAgent` 问本服务器有没有助手，有就写明一起删。正在回答的那次模型请求收不回来，回答丢弃，不再问备用模型。客户再打开拿到 `reason: CASE_CLOSED`（门户显示 `clientAgent.portal.caseClosed`）。 发布也靠这把锁排队：两台电脑同时发布会先后拿到不同版本。去掉它会撞出相同的「编号:版本」，本机以为没被覆盖，答案缓存也会继续用上一份笔记（`ClientAgentBudgetTest` 有并发用例，H2 与 PostgreSQL 都跑）。
  律师只删本机时案件库那份的助手照常开着：两个删除入口都走 `frontend/src/utils/caseLibraryDelete.js`，会写明后果并可先停用；助手状态读不到时用「如果有……」的说法，不当作没有。
- **「只用本机 AI」的文件夹不能选**（dev-board#3009）：所选文件夹在里面、或含有这样的子文件夹，试答和发布都拒绝（`refuseLocalAiFolders`），不悄悄少发几篇；名单读不出或有待确认的文件夹时一律拒绝。已发布的快照不会收回：里面的受限笔记（整个文件夹、只有子文件夹受限、名单读不出都一样）经 `collect` 计入「不给云端 AI 看」的篇数，搭建页与消息中心都排在最前，搭建页的提醒里直接给「暂停」。
- **发布后资料有更新的提醒（dev-board#3010）**：发布成功后在本机存 `clientAgent.published.<projectId>`；`GET /api/client-agent-builder/projects/{id}/updates?agentId=&version=` 拿「现在发布会发出的内容」（同一个 `collect`，上限与「不给 AI 看」的判断一致）与它比对，改、增、删、改名各算一处，发布后才设为不给 AI 看或「只用本机 AI」的单独计数并排在最前。只提醒，不自动发布。
  - **判断不了就说判断不了**：没有本机记录、换了知识库、换了案件库（本机记录里的 `library` 是发布时的案件库地址，由 `CloudSyncService.libraryAddress` 去掉账号、密钥和参数；每台案件库的编号都从 1 排起，地址不同或旧记录没有这一项就不认）、案件库的 `agentId` + `version` 与本机记录不完全相同（别人又发布过，或删掉后重新发布，版本号又从 1 开始）、任何一边缺 `agentId`（较旧的案件库或本机记录）一律 `known:false`，不能当成「没有更新」。`agentId` 是案件库里助手记录的自增编号，删后重建必变，只给律师侧接口，不进客户侧返回；不要用发布时间认版本，相隔几十毫秒就会认错。案件库还没升级（不回每月上限）时，搭建页只写「案件库还没有升级」，不再叫律师更新发布。请求失败是另一回事：搭建页写「这次没能比对」并保留上次结果，消息中心把该来源记为不可用。
  - **读不出的笔记单独计数（`unreadable`）**，不报成删除，也不算没变；能确定的变化照报，之前提醒过的数字保留到能读出为止，读取恢复后已读的不会变回未读。发布时就读不出的不算。有读不出的结果不缓存。
  - **`snapshot` 与 `collect` 分两层**：`collect` 只读取和筛选，比对只用它；「不许发布 / 测试」的规则一律加在 `snapshot`，否则已发布的内容后来被禁时反而比不出来。
  - **缓存靠 `vault.tree()` 的列表实例失效**（文件事件后换新实例），不看大小和修改时间；保留原时间的替换不触发文件事件，所以另有 10 分钟过期。指纹先统一换行，LF / CRLF 不算变化。
  - 草稿、发布指纹、提醒状态三个键（`settingKeys`）由 `ProjectService` 在删案卷的同一事务里删，内存缓存随 `ProjectDeletedEvent` 清；它们属于这台电脑上的案卷，换账号不删。加新键要加进 `settingKeys`。
  - 消息中心每个助手一条（`<projectId>:knowledge`），已读存本机 `clientAgent.updateReminder.<projectId>`，只有「不给 AI 看」的篇数增加才重新变未读；提醒前先向案件库核对助手仍开放、版本一致。
- **谁付钱**：发布人（`owner_user_id`）在案件库上的 per-user 平台密钥。发布人已不是该案卷可写成员 / 密钥不可用 / 模型失败 → 问题转律师（`UNAVAILABLE`；付费人余额不足是 `NO_CREDITS`），不报错给客户、不回退机器密钥。每案卷每天最多 300 次作答，超出直接转律师。
- **每位客户每月上限（dev-board#3010）**：默认 ¥30 / US$5（`client_monthly_limit_cents` 为空 = 默认，已发布的旧助手同样执行），律师在搭建页改，立即生效；0 = 全部转律师、不提醒。剩余额度不够一次最贵的作答时**不问模型**，原因 `BUDGET`。月份按站点时区（国内北京时间，国际 UTC）。
  - **预留三态**：`HELD`（没发给模型）→ `SENT`（发出前先提交，主、备模型各一行）→ `SETTLED`。启动时和每 5 分钟 `tidy()` 收拾超过 10 分钟的：`HELD` 退回，`SENT` 按最高计入并标 `estimated`；全靠带起始状态的条件更新，多台同时跑、迟到的结算都不会重复算。价格在预留时固定，结算不再查目录。
  - **锁的先后固定**：（用户行）→ 案卷行 → 月账行 → 预留行 → 助手行（改上限、结算、收拾都一样），反过来在 PostgreSQL 上会死锁；清余额提醒单独一个事务。
  - **提醒按现在的状态算**：`recompute` 每次按已结清的金额重定档位，不再成立就撤掉；仅仅暂计的钱不触发提醒。
  - **估算保守，对外只说「按模型用量保守估算，未完成的请求可能暂计预估费用」**，不要写「只会偏高」：缺价格、缺系数、没有用量、超时或网关错误一律按最高算；只有 `LlmErrorClassifier.isSurelyUncharged` 认定没扣费的才不计。换模型、加备用模型或改作答长度时，`ClientAgentRunner` 的预留要一起改。
  - **客户什么都看不到**：客户接口的原始返回里不能有金额、上限、余额，也不能有 `BUDGET` / `NO_CREDITS`，一律显示 `UNAVAILABLE`（`ClientAgentBudgetTest.theClientSeesNoTraceOfTheLimit` 守着）。
  - **律师的待办**同时给 `reason`（旧桌面认识的 `UNAVAILABLE`）和 `reasonCode`（真实原因）；新增原因照此办理。
  - **提醒**（`/api/client-agent/notices/mine`）：`LIMIT_NEAR`（80%）、`LIMIT_SHORT`（剩余不够回答刚才那个问题，短的可能还行，不许说「下个月恢复」）、`LIMIT_REACHED`（已用完）、`NO_CREDITS`（下一次成功作答后消失）、`DEFAULT_LIMIT`（升级后对旧助手说明一次）。
  - 案件库的返回里没有 `limit` = 旧案件库，搭建页写明上限还没有生效。律师自己的测试对话不计。
- **客户闸**：每次请求重验访问码（同项目沟通）；只认 `CLIENT_NAMED`；客户只看到自己的对话。律师路由对客户一律 403。新增路由必须进 `ClientAgentRouteClassificationTest` 两张表之一。
- **律师署名（dev-board#2142）**：客户永远看不到律师的手机号或邮箱（官网桥接账号的显示名就是脱敏手机号）。律师回复按 助手 `lawyerName` → 律师显示名（`ContactDetails.looksLike` 为假时）→ 空 存；门户空名显示中性「律师/Lawyer」（`clientAgent.portal.lawyerOnly`），`portal` 返回 `lawyerSignature`。读取时把旧行里像手机号/邮箱的律师名清空；项目沟通给客户看的非客户发送者同样处理。
- **转律师原因**（存英文枚举，前端翻译）：`URGENT` `LAWYER_TOPIC` `ASKED_FOR_LAWYER` `OUT_OF_SCOPE` `HIGH_RISK` `NOT_UNDERSTOOD` `UNAVAILABLE` `BUDGET` `NO_CREDITS`（后两个只给律师看，见上）。
- **消息中心 target 白名单**：`MessageCenterService.targetMap` 的 kind 集合含 `client-agent`；前端 `utils/messageTargets.js` 与 `messageCenterTab.js` 同步。漏一处 = 整个来源显示「部分来源暂不可用」。

## 已知地雷

- 作答在 `afterCommit` 后的线程池里跑；繁忙回退在 `afterCommit` 里同步执行，所以 `TransactionTemplate` 必须 `REQUIRES_NEW`（否则「no transaction is in progress」）。
- 门户里 `<button>` 编译成 `uni-button`；搭建页一律 `<component :is="'button'">` / `<component :is="'input'">` 拿原生控件（uni-input 会被压扁、uni-button 字号偏大）。
- 门户加入时 `selectedId` 先于连接列表落定，watch 看不到门户连接：`load()` 结尾也要 `loadAgentInfo()`（测试守着）。
- 计算 `DdClientWorkspace.vue` 的测试 harness 用 `new Function` 注入依赖：新增 import 要在 `tests/project-home/dd-client-*.test.mjs` 与 `tests/client-agent/harness.mjs` 里补参数。

## 验证

- 后端：`mvn -o test -Dtest='ClientAgent*Test,PlatformAnswerModelTest'`。`ClientAgentBudgetPostgresTest` 在真 PostgreSQL 上重跑全部费用测试，本机没装时跳过，用 `PG_BIN=<PostgreSQL 14 的 bin>` 指定。费用与上限用 `AnswerHost`（真实模型工厂 + 本地假模型，记下收到的请求）。
- 前端：`npm run test:client-agent`，以及 `tests/dd-workflow`、`tests/project-home/dd-client-*`、`check:locales`。
- 真实端到端（本机隔离栈：本地官网 + case profile 后端 + desktop 后端 + 门户静态服务）见 KB `awd-isolated-backend-e2e`（dev-board#1896 小节）。
