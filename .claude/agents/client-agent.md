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
| 共享 | `ClientAgentPolicy.java` | 不问模型直接转律师的判定（紧急词、客户要求找律师、律师列的事项）、系统提示、模型 JSON 回复解析（不是干净的 answer 一律转律师）、纯文本清理 |
| 共享 | `ClientAgentRunner.java` | 一次作答：`PlatformAiUserScope.call(付费人, getPlatformAnswerModel(60s,1500,空回用量))`，记 `recordPlatformUsage`；`ClientAgentService.generate` 外面套 `PlatformAiUserScope.callAskedBy(客户)`，国际站服务器的地区闸要看客户和付费律师两个人（dev-board#2990） |
| 案件库 | `ClientAgentService.java` + `controller/ClientAgentController.java` | 发布/暂停/删除、客户提问（异步作答、限流）、请律师处理、待办与回复；仅 server 模式（本机回 404） |
| 案件库 | `model/entity/ClientAgent*.java`、`repository/ClientAgent*Repository.java` | 表 `client_agent`（每案卷一个，`owner_user_id` = 最近一次发布人 = 付费人）、`client_agent_doc`（知识快照）、`client_agent_message`、`client_agent_escalation` |
| 桌面 | `ClientAgentBuilderService.java` + `controller/ClientAgentBuilderController.java` | `/api/client-agent-builder/*`：文件夹（当前 vault）、草稿（`SystemSettingService` 键 `clientAgent.draft.<projectId>`）、测试对话（律师自己的账户）、发布与待办经 `CloudSyncService.proxyClientAgent` 转案件库 |
| 桌面 | `ClientAgentMessageCenterSource.java` | 消息中心「待处理」：每个案件库连接一次 `GET /api/client-agent/escalations/mine`，target `{kind:'client-agent', projectId}` |
| 前端 | `components/client-agent/ClientAgentBuilder.vue`、`pages/project-overview/clientAgentTab.js` | 工作台标签 `tabType:'client-agent'`（单例、随标签快照恢复）；入口在「客户协作」面板 |
| 前端 | `components/dd/ClientAgentChat.vue`、`DdClientWorkspace.vue` | 门户第三个页签（助手开放时才出现；无清单时默认打开） |
| 前端 | `services/clientAgent.js`、`locales/*/clientAgent.js` | 接口与 20 语种文案 |

## 契约

- **知识只走「发布快照」**：案件库没有 vault。改了笔记要重新发布；客户只看得到律师明确发布过的内容。
- **「只用本机 AI」的文件夹不能选**（dev-board#3009）：所选文件夹在里面、或含有这样的子文件夹，试答和发布都拒绝（`refuseLocalAiFolders`），不悄悄少发几篇。已发布的快照不会收回。
- **谁付钱**：发布人（`owner_user_id`）在案件库上的 per-user 平台密钥。发布人已不是该案卷可写成员 / 密钥不可用 / 模型失败 → 问题转律师（`UNAVAILABLE`），不报错给客户、不回退机器密钥。每案卷每天最多 300 次作答，超出直接转律师。
- **客户闸**：每次请求重验访问码（同项目沟通）；只认 `CLIENT_NAMED`；客户只看到自己的对话。律师路由对客户一律 403。新增路由必须进 `ClientAgentRouteClassificationTest` 两张表之一。
- **律师署名（dev-board#2142）**：客户永远看不到律师的手机号或邮箱（官网桥接账号的显示名就是脱敏手机号）。律师回复按 助手 `lawyerName` → 律师显示名（`ContactDetails.looksLike` 为假时）→ 空 存；门户空名显示中性「律师/Lawyer」（`clientAgent.portal.lawyerOnly`），`portal` 返回 `lawyerSignature`。读取时把旧行里像手机号/邮箱的律师名清空；项目沟通给客户看的非客户发送者同样处理。
- **转律师原因**（存英文枚举，前端翻译）：`URGENT` `LAWYER_TOPIC` `ASKED_FOR_LAWYER` `OUT_OF_SCOPE` `HIGH_RISK` `NOT_UNDERSTOOD` `UNAVAILABLE`。
- **消息中心 target 白名单**：`MessageCenterService.targetMap` 的 kind 集合含 `client-agent`；前端 `utils/messageTargets.js` 与 `messageCenterTab.js` 同步。漏一处 = 整个来源显示「部分来源暂不可用」。

## 已知地雷

- 作答在 `afterCommit` 后的线程池里跑；繁忙回退在 `afterCommit` 里同步执行，所以 `TransactionTemplate` 必须 `REQUIRES_NEW`（否则「no transaction is in progress」）。
- 门户里 `<button>` 编译成 `uni-button`；搭建页一律 `<component :is="'button'">` / `<component :is="'input'">` 拿原生控件（uni-input 会被压扁、uni-button 字号偏大）。
- 门户加入时 `selectedId` 先于连接列表落定，watch 看不到门户连接：`load()` 结尾也要 `loadAgentInfo()`（测试守着）。
- 计算 `DdClientWorkspace.vue` 的测试 harness 用 `new Function` 注入依赖：新增 import 要在 `tests/project-home/dd-client-*.test.mjs` 与 `tests/client-agent/harness.mjs` 里补参数。

## 验证

- 后端：`mvn -o test -Dtest='ClientAgent*Test'`。
- 前端：`npm run test:client-agent`，以及 `tests/dd-workflow`、`tests/project-home/dd-client-*`、`check:locales`。
- 真实端到端（本机隔离栈：本地官网 + case profile 后端 + desktop 后端 + 门户静态服务）见 KB `awd-isolated-backend-e2e`（dev-board#1896 小节）。
