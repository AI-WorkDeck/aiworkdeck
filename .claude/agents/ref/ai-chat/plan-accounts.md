# ai-chat / 用自己的 ChatGPT、Claude 套餐回答

从 `.claude/agents/ai-chat.md` 的索引进来。按量计费的密钥账户见同目录 `models-and-providers.md`「走用户自己的 AI 账户」，那里的规则（绝不悄悄换、先问再用官方 AI）对套餐一样有效。

## 接法（dev-board#2863，0.100.0）

- provider 名 `chatgpt-plan`、`claude-plan`。后端启动用户电脑上没改过的官方程序（`codex app-server` / `claude -p`），登录由官方程序自己完成。**我们不读、不复制、不转发它的登录文件和令牌**，也不冒充官方客户端。代码都在 `service/ai/own/plan/`。
- 桌面主进程找程序、管登录，再用控制令牌 `PUT /api/desktop/own-ai/plans` 整表告诉后端（`PlanDesktopController` → `PlanPrograms`，只在内存）。少带的一家等于移除；`restart` 只结束点名的那一家；`rechecked` 只清「额度用完」的记录。邮箱不送后端。
- 最低版本写在 `PlanProvider`：Codex 0.177.4、Claude Code 2.1.355。

### 同一家保留多个登录

设置页的「添加」走官方登录，单独分配目录。原目录继续使用，新增成功后由用户点选切换。主进程的 `plan-profiles.js` 只在应用索引里存各目录的随机编号、登录代次（`loginGeneration`）、状态序号（`stateRevision`）、加盐身份校验与当前选择，邮箱只在内存，重启后未选账户先显示序号。切换前用对应的官方程序重新核验，失败不改变当前选择。新目录不能从渲染进程指定，索引坏了只停用对应一家。暂停/退出/重登前，桌面主进程先落盘 `.pausing` 意图文件并推进状态序号，向后端发送带 `suspension` 票据的 `PUT /api/desktop/own-ai/plans`，仅在收到与该次操作（`provider`、`profileId`、`loginGeneration`、`stateRevision`、`state`、`attempt`、`ackStatus=confirmed`）完全匹配的结构化回执后才清除身份校验与待办标记；后端 `PlanPrograms` 按 `(provider, profileId)` 维护单调水位（旧代次或乱序迟到 `ok` 不得重开权限），且 `PlanProfileAuthStore` 在每次 `requireReady`/`unusableReason` 时核验磁盘索引与 `.pausing` 文件，未知或未确认一律拒用（`signed_out`）。

## 一轮对话怎么走

1. `ChatModelFactory` → `OwnAiRouting` 给出 `PlanChatModel`，它和别的模型一样是流式模型，编排器不为它另写循环。
2. 官方程序要用工具时，请求打到 `POST /internal/ai-plan/mcp`（`PlanMcpEndpoint`）。**这个入口自己绝不执行工具**：它把请求变成 `AiMessage` 的工具调用交回 `AgentOrchestrator`，确认卡、权限、记录都走原来那条路；下一次调用模型时再把结果按编号还给等着的官方程序。
3. 确认卡会结束本轮，会话随之释放；用户点完另开一段，历史放进第一条消息。同一对话的工具清单与开会话时不同，也另开一段。
4. 收尾由 `AgentOrchestrator.releasePlanSession` 做，必须在摘掉 `activeRuns` 登记**之前**调，且只有当前轮次能关：旧轮收尾时，同一个对话编号上挂的已经是新一轮的会话。

## 地雷

- **套餐会话只在本机模式装配**：`PlanMcpEndpoint`、`PlanConversationManager` 都标了 `security.local-mode=true`，依赖它们的也要照标，或像 `OwnAiRouting` 那样允许没有，否则服务器模式的后端起不来（`PlanWiringTest` 守着）。
- **对话范围由编排器显式给**：`PlanConversationManager.inConversation(...)` 包住 `startGeneration`。不能拿线程上下文当依据：工具跑完会清空它，子任务的线程上带着父对话的编号。范围外的调用（标题、记忆、工具里的小请求）一律是一次性会话，用完即关，否则会占掉所在对话正等着的那一段。
- `/internal/ai-plan/mcp` 的令牌每段对话一个、绑定用户与对话、结束即作废；`LocalModeAccessFilter.hasPlanToken` 只对这一个路径放行，带 `Origin` 的拒绝。GET、DELETE 要放到端点由它回 405：官方程序会先试 GET，收到 403 会当成没有权限。`Mcp-Session-Id` 写字面量。
- 启动时要清掉继承来的 `ANTHROPIC_*`、`CLAUDE_CODE_*`、`OPENAI_*`、`CODEX_*`，否则可能用到别的账户（`PlanProcessSupport`）。Codex 的 `code_mode_host` 不能关，关了我们的工具也调不动。
- 套餐没有单价：`/api/ai/models` 的 `priceDisplay.channel` 照旧报 `byok`（已发布的界面靠它认出「不走官方 AI」），另加 `plan: true`；`/api/ai/config` 另有 `ownAccountPlan`。
- 报错仍是 `AI_OWN_ACCOUNT:<provider>:<reason>`，套餐多了 `signed_out`、`not_installed`、`outdated`、`broken`、`usage_limit@<unix 秒>`（没有恢复时间就不带 `@`）。
- 官方程序的 JVM 退出钩子要随 Spring 环境关闭取消（`CodexAppServer`、`ClaudeProcess` 的 `close()`）。不取消，关掉的整套环境会一直留在内存里，整套后端测试跑到后面内存用满（`PlanWiringTest` 守着）。
- 自动补全默认不走套餐，要用户在设置里开（`PUT /api/ai/own-account/plan-autocomplete`），后端 `WritingSuggestionService` 也拦。
- 两家的 `hasImageModel()` 都是 false：生图、整份生成 PPT 走官方图片的确认卡，许可绑定套餐名，重新登录或换账户即作废。

## 验证

`cd backend && mvn test -Dtest='Plan*Test,OwnAi*Test,AgentOrchestrator*Test,LocalAccess*Test,LocalMode*Test'`。测试只用假程序，**不许登录真实账户、不许碰 `~/.codex` 和 `~/.claude`**。`PlanSecretAndPrivacyLeakTest` 里「确实写过日志」的断言不能删，删了就成空测。真实登录、Windows 启动不在单测里，发版前要在真机走。
