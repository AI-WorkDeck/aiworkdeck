# ai-chat / 远程发起的一轮只读（dev-board#1918）

手机或网页远程发起的一轮，在普通项目里只能查看和检索：不改动文件，不运行命令，不用插件；识别扫描件、查法规和企业信息，按用户在电脑上已同意的设置。检索词和要识别的页面图片照原通道发给外部服务，不要写成「内容不会发到外面」。判定只在 `service/mobile/RemoteTurnPolicy`，写法照 `AssistantChatPolicy`（见 `assistant-and-dates.md`「进对话」）。

- **标记跟着轮次走，不跟会话走**：`AgentChatRequest.remoteReadOnly` → 收件箱 `request_json` → `RunGuard.remoteReadOnly`（`launchTurn`、`resumeRestart` 各赋一次）→ `ToolContext.remoteReadOnly` → 子 Agent、插件宿主。不要改放到 `ClientCapabilityService`：它是会话级的，会碰到电脑上正在跑的那一轮，下一轮也未必清掉。
- **白名单、默认拒绝**：`READ_ONLY_TOOLS`。新增的内置工具、全部插件工具与 MCP 工具不用登记就是不许。加进名单前逐行看实现，`@ToolMeta(access = READ)` 不算证明：`docx_inspect_template` 会存画像，`meeting_get_transcript` 原来会顺手改会议归属（现已在远程轮里跳过）。`browse_url` 不在内，网址能夹带内容。
- **两处都拦**：下发、`list_tools`、关键词披露都从 `ToolRegistry.remoteTurnSpecifications` 出发；执行时 `ToolRegistry.doExecute` 最前面判 `remoteTurnRefusal`。编排器在确认闸与检查点之前先问一次，免得出一张确认了也不执行的卡。助理对话里两份名单取交集。
- **工具里再调的工具**：子 Agent 用 `SUB_AGENT_TOOLS`；`PluginHostImpl.enter` 与 `HostServiceRegistry.invoke` 是第二道，看 `RemoteTurnPolicy.inRemoteCall()`。
- **工具往下一层再取数的来源**：名单只管到工具名，名单内的工具自己还会去别处取东西，加名单时要一直看到最底下。`inRemoteCall()` 读线程变量，换了线程就读不到，跨线程必须把标记当参数传。
  - `retrieve_evidence`：来源声明 `EvidenceRetriever.allowedInRemoteTurn()`，默认 `false`，现在只有 `MemoryEvidenceRetriever` 放行；配置的 MCP 来源、插件来源、没归类的新来源一律跳过，结果里写明有几个来源没查。标记另随 `EvidenceQuery.remoteReadOnly` 传进插件来源自己的线程池，由来源再判一次。
  - 法宝、企查查走用户自配连接：HTTP 照旧；stdio 要在电脑上启动本机程序，`UserMcpConnectionService.call` 抛 `RemoteTurnPolicy.Refused`，`ToolRegistry.invokeTool` 换成「这一步要在电脑上做」。工具里若有 `catch (Exception)`，前面要先把 `Refused` 抛出去。
- **远程的回答不算同意**：
  - 收费检索的价格没在电脑上同意过，不出价格卡、不调用，直接说到电脑上完成（`RemoteTurnPolicy.priceRefusal()`）；同意过的照旧查。电脑上留下的价格卡在手机上点「继续」也不算，不记同意（`AgentOrchestrator.remotePriceRefusal` / `replayPendingCall`）。
  - 扫描件云端识别没同意过，不上传、不弹卡、不登记待确认（`OcrCloudConsent.blockedReason`）；设置里已允许或电脑上刚同意过的照旧识别。
- **被拒的结果不可重试**：`toolRefusal()` / `priceRefusal()` 末尾带「不要重试」的说明，编排器用 `isToolRefusal` 认出来，不附「改正参数重试同一步」，不计连续失败。
- **编排器自己写的也不写**：远程轮不把计划落进项目文件夹，不改文件夹名。自动对话标题照常。
- **仍会写的内部记录**：对话历史、运行状态照常落库；读记忆会顺手建索引、更新访问时间。都在应用自己的数据里，不碰项目文件。
- **插话与排队**：`hasPendingSteering` / `claimPendingSteering` 只认性质相同的消息，远程的不并进电脑的一轮，反过来也一样，各自另起一轮。远程回答电脑上留下的确认卡，卡被消耗，操作不执行。
- **入口** `RemoteTurnPolicy.prepare(request)`：开关 `mobile.relay.workbench-enabled`（默认 `false`）关着就抛 `IllegalStateException`；开着就标只读、能力 `none`、去掉当前文档。之后照常 `AgentInboxService.submit` + `AgentOrchestrator.acceptInboxSubmission`。权限、同意、付费由接入方调 `ChatTurnGuard` 的两个方法（见 `conversations-and-runs.md`），助理已删也由接入方判；提交时不要登记会话能力。唯一的调用方是 `service/mobile/RemoteChatTurns`（见 `../mobile-sync/remote-workbench-send.md`），不要另开入口。
- 已带标记的一轮不看开关，关掉开关不会放开它。
- 被拒时的话在 `RemoteTurnPolicy.refusal()`，20 语种。
- 回归：`RemoteToolSurfaceTest`（枚举真实注册表，名单外每一个都要拒）、`RemoteTurnOutsideSourcesTest`（证据来源、本机程序、不可重试，都带电脑上的对照）、`AgentOrchestratorDestructiveConfirmTest`（价格）、`AiPathOcrConsentTest`（扫描件）、`AgentOrchestratorInboxTest`（远程 / 重启 / 插话 / 确认卡）、`AgentInboxServiceTest`、`SubAgentServiceTest`、`PluginHostImplTest`、`TencentMeetingToolsTest`。

## 退回旧版时不能被领走

0.98.1 及更早的版本不认 `remoteReadOnly`，领到远程消息就会当成可写的来跑。所以落库时用它们不认识的写法：

- 还没跑的远程消息，状态是 `remote_pending`（`AgentInboxService.REMOTE_PENDING`），不是 `pending`。给前端和各端看的仍写 `pending`。
- 重启断点的键是 `_remoteCheckpoint`，不是 `_restartCheckpoint`。
- 查「还没跑的」一律走 `AgentInboxService.isPending` 或仓库里已有的查询，不要自己写 `state = 'pending'`，会漏掉远程的。
- 新版两种都认，自己重启后照常接着跑，仍然只读。
- 2026-12-29 用 0.98.1 程序实测过：排队的和断点都不领，电脑自己的照常领。改这两处的写法要重测。

## 停止

`AgentOrchestrator.stopRemoteTurns()` 停掉在跑的远程轮，丢掉没跑的远程消息和远程断点；电脑发起的不动。退出登录、关远程访问、换账户时调用。
