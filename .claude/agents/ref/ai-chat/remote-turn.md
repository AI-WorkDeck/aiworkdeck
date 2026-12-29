# ai-chat / 远程发起的一轮只读（dev-board#1918）

手机或网页远程发起的一轮，在普通项目里只能查看和检索，不动电脑上的文件。判定只在 `service/mobile/RemoteTurnPolicy`，写法照 `AssistantChatPolicy`（见 `assistant-and-dates.md`「进对话」）。

- **标记跟着轮次走，不跟会话走**：`AgentChatRequest.remoteReadOnly` → 收件箱 `request_json` → `RunGuard.remoteReadOnly`（`launchTurn`、`resumeRestart` 各赋一次）→ `ToolContext.remoteReadOnly` → 子 Agent、插件宿主。不要改放到 `ClientCapabilityService`：它是会话级的，会碰到电脑上正在跑的那一轮，下一轮也未必清掉。
- **白名单、默认拒绝**：`READ_ONLY_TOOLS`。新增的内置工具、全部插件工具与 MCP 工具不用登记就是不许。加进名单前逐行看实现，`@ToolMeta(access = READ)` 不算证明：`docx_inspect_template` 会存画像，`meeting_get_transcript` 原来会顺手改会议归属（现已在远程轮里跳过）。`browse_url` 不在内，网址能夹带内容。
- **两处都拦**：下发、`list_tools`、关键词披露都从 `ToolRegistry.remoteTurnSpecifications` 出发；执行时 `ToolRegistry.doExecute` 最前面判 `remoteTurnRefusal`。编排器在确认闸与检查点之前先问一次，免得出一张确认了也不执行的卡。助理对话里两份名单取交集。
- **工具里再调的工具**：子 Agent 用 `SUB_AGENT_TOOLS`；`PluginHostImpl.enter` 与 `HostServiceRegistry.invoke` 是第二道，看 `RemoteTurnPolicy.inRemoteCall()`。
- **编排器自己写的也不写**：远程轮不把计划落进项目文件夹，不因 `<title>` 改动文件。
- **插话与排队**：`hasPendingSteering` / `claimPendingSteering` 只认性质相同的消息，远程的不并进电脑的一轮，反过来也一样，各自另起一轮。远程回答电脑上留下的确认卡，卡被消耗，操作不执行。
- **入口** `RemoteTurnPolicy.prepare(request)`：开关 `mobile.relay.workbench-enabled`（默认 `false`）关着就抛 `IllegalStateException`；开着就标只读、能力 `none`、去掉当前文档。之后照常 `AgentInboxService.submit` + `AgentOrchestrator.acceptInboxSubmission`。权限、助理已删、同意、付费由接入方照 `POST /api/agent/chat` 做；提交时不要登记会话能力。目前没有调用方，中转的 `WB_SEND` 接上才生效。
- 已带标记的一轮不看开关，关掉开关不会放开它。
- 被拒时的话在 `RemoteTurnPolicy.refusal()`，20 语种。
- 回归：`RemoteToolSurfaceTest`（枚举真实注册表，名单外每一个都要拒）、`AgentOrchestratorInboxTest`（远程 / 重启 / 插话 / 确认卡）、`AgentInboxServiceTest`、`SubAgentServiceTest`、`PluginHostImplTest`、`TencentMeetingToolsTest`。
