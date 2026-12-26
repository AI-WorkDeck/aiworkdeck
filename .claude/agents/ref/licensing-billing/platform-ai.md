# licensing-billing / 平台 AI 通道、额度与 per-user 密钥

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 百炼平台凭据与计量（2026-10-29，dev-board#1625）

POST ai-key发送 X-AWD-AI-Protocol:2。国内返回限权 awdai_ runtime token（不含百炼共享Key或awdk账户Key），baseUrl必须严格匹配当前账户站点 /api/account/ai/v1。server只加密保存runtime token及provider/baseUrl/defaultModel，awdk仍用完即弃。旧国内OpenRouter机器缓存丢弃重取；已有server用户需重新连接/刷新以换取国内runtime token，不允许退回机器额度。PlatformUsageAccountant对国内调用同站 /usage，读累计usageUsd作观测，不二次扣费；实际扣费在官网网关。国际仍OpenRouter /key。新账本不覆盖旧token_usage或余额。

平台 runtime 缓存须在取 Key 前捕获账户连接代次与归属，回包后与账户锁内当前值核对；换账号或同 Key 重连均不得把旧回包发布为新缓存。用量/听写的密钥验证和拒绝回调携带原请求指纹，机器缓存条件清除，per-user 以 userId + keyFingerprint 原子更新/删除，防止迟到回包误清或续验新密钥。构造模型时的密钥、地址、供应商和缓存指纹从同一 Resolved 快照派生，不分别回读连接。回归见 PlatformAiKeyOwnershipTest、PlatformAiKeyRepositoryTest 与 ChatModelFactoryTest。

## 第三方插件逐份提取的记账路径（dev-board#2506 PR-B）

`service/ai/extraction/ExtractionRunService` 的每次模型调用在池线程里包 `PlatformAiUserScope`，用户是**发起运行的人**（模型与记账 ID 在启动线程取好，池线程不继承），其他成员只能查看，费用全记发起人。每次调用用新增的 `TokenUsageService.recordUsageReturningId(projectId, userId, modelId, usage, null)` 记 `token_usage` 并拿回行 ID，写进 `extraction_run_usage` 关联表；`run.cost.settledCents` = 关联行对账完成后 `token_usage.cost` 之和 × 钱包汇率（含加价，与模型选择器同口径），关联行全部有 cost 或运行结束满 30 分钟（取已对上账的合计）之前为 `null`，界面写「约 X」。结算额在运行结束满 30 分钟后才落库（停止时在途的调用会晚些记账），运行之后钱包币种或通道变了则不折算、保持 `null`。地雷：`PlatformUsageAccountant` 按累计差分记账，同一把 key 上并发的调用有的行永远拿不到单独的 cost，所以不能等「全部行都有 cost」，单次运行的结算额是近似值（总额精确）。平台通道不向律师展示 token 数。估算超过 300 次调用时运行停在 `awaiting_confirmation`，由宿主费用框确认（仅发起人可确认或恢复）。地雷：绕开 `PlatformAiUserScope` 会让调用落到机器级 Key 或错误用户头上；`recordUsageReturningId` 是新方法，原 `recordUsage` 行为不变。

## 关键文件地图（节选）

**平台 AI 通道与计费（PR-B，编排侧见 ref/ai-chat/models-and-providers.md）**
- `backend/src/main/java/com/checkba/service/ai/PlatformAiChannel.java` — **取 key 的唯一路由出口**。
  机器级路径（缓存 `~/.aiworkdeck/platform-ai-key.json`，0600）与 per-user 路径在这里分叉，
  `keyFingerprint()` 供模型实例缓存失效。缓存文件带 `owner`（签发它的账户指纹），
  归属对不上一律丢弃重取（见地雷 22）。`usesMachineKey(userId)` 是余额闸的适用判据。
- `service/ai/PlatformCreditsGate.java` — **余额闸**：确认账户与正余额后才能启动付费调用，
  由 `ChatModelFactory.platformApiKey()` 在取 key 之前调用（那是平台通道每条消息的必经点）。
  三条判据见地雷 23。
- `service/ai/PlatformUsageAccountant.java` — 平台通道真实扣费对账（`GET https://openrouter.ai/api/v1/key` 累计消费差分），
  基线按**密钥指纹**分桶、worker 按指纹分片；兼做吊销探测（401/403 即作废本地密钥）。
- `service/ai/ChatModelFactory.java` — `Provider.AWD_CLOUD` 路由；`demotePlatformProvider()` 在断开账户 / 切站时把供应商降级回落（仅团队服务器；单机版不调，见地雷 8）。
- `model/entity/TokenUsage.java` 的 `costSource`：`platform`（真实扣费）/ `estimate`（BYOK 单价表估算）。
- 前端选平台通道有**两个**入口，前置条件相同（已连接账户 + 已分配额度）但**闸门形态不同**，别照抄：
  - `pages/admin/admin.vue` 的 `aiProviderOptions`——缺条件时展示但 `unavailable`，`hint` 指出下一步
    （「需先连接账户」/「需先在官网分配额度」）；
  - `pages/wizard/wizard.vue` 的 `providerOptions`——`AWD_CLOUD` **恒可选**，选中就地展开连接块把条件补齐，
    闸门挪到 `handleSubmit`（见下方地雷 15：向导里的每一条「下一步」都必须能在向导里做完）。
    向导刻意不预选任何供应商，见下方地雷 14。
    **2026-08-21 起向导也收敛成官方版形态（dev-board#98）**：`providerOptions` / OLLAMA 探测 /
    OpenRouter Key 输入整体删除，步骤 1 改成「连接账户」直述（沿用原 AWD_CLOUD 选中后展开的连接块
    + 跨境同意框），`buildPayload` 固定 `ai.activeProvider='AWD_CLOUD'`，只带 `crossBorderConsent`，
    **不带 `external` / `ollama*` 字段**（`toSettingsUpdates` 对 null 一律跳过，存量 key 不被清空）。
    `handleSubmit` 三道闸原样保留：未连账户 / Credits 为 0 / 未勾同意都拦提交。
    `probeOllama` 的 api.js 封装与后端 `/api/ai/ollama/probe` 端点保留，前端已无调用方。
- 供应商自 2026-08 收敛为**三档**：`AWD_CLOUD`（平台通道）/ `OPENROUTER`（自备 Key）/ `OLLAMA`
  （本地，离线实验档，只支持 ASK）。**2026-08-21 起产品只有官方版（dev-board#98）：桌面端设置页
  前端不露 BYOK——供应商单选、OpenRouter Key、Ollama 字段、平台服务的 21 个 BYOK 凭证表单全部从
  `AdminPane.vue` 删掉，`form` 不再回传 `external` / `ollama*`（`toSettingsUpdates` 跳过 null，
  存量 key 不被清空）；后端三档枚举、设置键、`ExternalProviderBackfill` 等分支一律保留。
  老用户库里 `ai.activeProvider` 仍是 OLLAMA/OPENROUTER 时，AI 面板顶部给「当前仍在使用旧的
  供应商设置」+「切换到官方通道」一键切回（走既有保存路径，跨境同意闸照旧把关）。本地部署版
  另开发，不在主线。下面提到「admin 页的 aiProviderOptions」之处都是这次之前的形态。**`GEMINI` 已下线（Google Key 三个字段与 `external.google.*` 键一并删除，
  Gemini 系列模型经 OpenRouter 的 `google/*` 仍可用）。两个入口的取值合法性由
  `AdminConfigController.toSettingsUpdates` 统一校验（非三档枚举直接 400），
  存量 DB 里的 `ai.activeProvider=GEMINI` 由 `ChatModelFactory` 的启动期迁移改写成 `OLLAMA`。
- AI 相关设置的唯一写入口仍是这两处，写入的键：`ai.activeProvider`、`ai.defaultModel`、`ai.auxModel`、
  `ai.subagentModel`（留空 = 继承 `ai.auxModel`）、`ai.networkRegion`（auto/domestic/international）、
  `ai.ollama.baseUrl` / `ai.ollama.modelName`。三个模型键**空串是合法值**（= 跟随内置默认），
  非空必须在 `AllowedModels` 白名单内，否则报 400 而不是让工厂静默回落。两个入口保存后都调
  `chatModelFactory.clearCache()`。
- `toSettingsUpdates` **跳过 null 字段**（不再把同组其余字段写成空串）：`SystemSettingService` 只在
  行不存在时回退默认值，空串会被当成真实配置，历史上会把 env 提供的 baseUrl / 走
  `wizard/reset` 重跑向导的正确 baseUrl 清掉（受害者 QichachaService / TushareService / TtsService）。
  代价是「清空某字段」需要显式传空串——admin 页整表回传不受影响。

**per-user 平台 AI key（2026-08-07，多租户计费隔离）**
- 设计文档 `docs/superpowers/specs/2026-08-07-per-user-platform-ai-key.md`（含三方案的安全边界比较与已确认决策）。
- `service/ai/PlatformAiKeyService.java` — **per-user 密钥的唯一出口**：`resolve/provision/tryProvision/refresh/evict/markVerified/status`。
  `isBound()`（该用户有 `account_binding`）与 `multiTenant()`（本实例存在任一绑定）是两条路由判据。
- `service/ai/PlatformAiKeyCipher.java` — AES-256-GCM 落库加密，密文形态 `v1:iv:tag:cipher`
  与官网仓 `lib/openrouter-keys.ts` **逐字对齐**；构造器里带**启动强不变式**（见地雷 17）。
- `model/entity/PlatformAiKey.java` + `repository/PlatformAiKeyRepository.java` — 每用户至多一行，
  存密文 + 指纹 + limitUsd + fetchedAt/lastVerifiedAt。**刻意不挂在 `account_binding` 上**：
  那张表是纯身份映射且每次桥接都要读，塞密文会改变它的安全等级。
- `service/ai/PlatformAiUserScope.java` — 「这次调用花谁的额度」的线程作用域。
  设置点共 10 处：`AiAgentController`（对话与 PPT 生成两条异步入口共用这一处 run）、
  `AgentOrchestrator` 四处（handleUserMessage 入口 run、标题生成 runAsync wrap、
  **onComplete / onError 两个回调 run**、LLM 重试 scheduler wrap）、
  **`ToolRegistry.execute`（按 `ctx.userId()` call，2026-08 新增）**、`MemoryPipelineService`、
  `SubAgentService.dispatch`（优先按 `parentCtx.userId()` 显式重建，缺 userId 才回落 `current()`）、
  `MatterClassifierService`、`AutoTaggingService`。**跨线程提交必须 `wrap`**。
  （AiChatService 那一处随 v1 同步对话通道删除消失。）
  ToolRegistry 这一处是 2026-08 补的 P0：工具方法内部发起的 LLM 调用（sub-agent 派发、
  deep_search 的查询扩展）此前跑在没有作用域的线程上，平台通道取不到 per-user 密钥。
- `controller/PlatformAiKeyController.java` — `/api/platform-ai/key/{status,refresh}`，
  **会话级不是机器级**（不走 `MachineAccountGuard`——那道闸管的是整台服务器的账户连接）。
- 插件侧：`office-addin/taskpane/components/SettingsView.vue` 的「AI 额度」卡片
  + `taskpane/lib/api.js` 的 `fetchPlatformAiStatus` / `refreshPlatformAiKey`。

## 已知地雷（节选）

17. **平台通道的 key 是「谁的额度」，多租户下缺身份必须报错而不是回落**。
    OpenRouter 的额度上限是 per-key 的，一把机器级 key 就是一个共享额度池——回落等于拿别人的钱花，
    且对账差分会把 A 的消费记到 B 头上。`PlatformAiChannel.resolveOrThrow` 的四分支要背下来：
    local-mode 恒走机器级（**一字不动**）；server + 已桥接 → per-user；
    server + **本实例存在任一绑定**（`multiTenant()`）时，未桥接用户与缺身份**一律拒绝**；
    server + 一个绑定都没有的团队服务器 → 机器级路径与改动前逐字一致。
    第三条用 `multiTenant()` 而不是「非 local-mode」来收口，是为了让没人桥接的团队服务器
    不会因为某处漏传身份就被打断——严格判据只落在真正的多租户实例上。
    身份靠 `PlatformAiUserScope`（ThreadLocal），**池线程不会自动继承**（继承的是创建者而非提交者），
    每个跨线程提交点都要 `wrap`；漏一处的后果被设计成「那条路报错」而不是「那条路记错账」。
    新增 AI 入口（新的 @Async / executor.submit / runAsync）时必须一并接上，否则多租户下那条路取不到 key。
    另外 `security.platform-key-secret` 在 `awdk-login-enabled=true` 时**缺失即拒绝启动**
    （`PlatformAiKeyCipher` 构造器）——明文降级是典型的潜伏逃生门，这里刻意不留。

23. **「没充值不能用」不能只靠取 key 那一刻的 409**。官网对零余额账户在 `POST /api/account/ai-key`
    回 409 `no_credits`，但那只在**本地没有缓存 key** 时才会被问到；本地已经有一把没花完的 key 时
    `PlatformAiChannel.apiKey()` 根本不联网。OpenRouter 侧的 per-key limit 管的是「这把 key 花了多少」，
    不是「这个人还有没有钱」。补这一段的是 `PlatformCreditsGate`，三条判据顺序不能换：
    ① **只管机器级路径**（`usesMachineKey`）——per-user 路径的额度在官网签发 key 时已按人闸住，
    且本端拿不到对方的 awdk_ Key，查也查不了；
    ② **必须确认正余额**（2026-09-30，dev-board#1083）——未连接账户回 4011；余额为零/负数回
    `CONFLICT + reason=no_credits`；网络失败或缺余额字段阻止新付费请求，保留“无法确认余额”的原因，
    不能伪称余额为零，也不能继续花费。此规则只管外部支出，本地编辑与离线功能不受影响。
    ③ **只在未知/零余额时同步校验**——本账户确认过正余额就直接放行，超过 60 秒在后台重查一次（同一时刻至多
    一个，失败保留旧值，查到零则下一条同步拦）。最近一次确认值按账户落盘（状态目录 `platform-credits.json`，
    0600，带账户指纹；读不了就当未知），重启后第一条也不等。只有未知（本账户从没确认过）、零余额或换了账户才在
    发送前同步查询，网络失败重试一次（QA N1, rc-0.94.0：每分钟同步查一次官网，官网偶发 >5 秒时约四成消息失败；
    负责人决定「发送不等 ai-usage」）。`/api/account/ai-usage` 响应超时与 ai-key 同为 15 秒。花费上限在供应商侧：
    官网把 runtime key 的 limit 同步成账户余额（国际），国内网关回 `no_credits`。
    零余额不复用缓存，充值后的下一次操作即可重查。换账户清缓存，查询途中换账户也拒绝使用旧结果。
    `ChatModelFactory` 在官方桌面 local-mode 对非显式 OLLAMA 强制选择 AWD_CLOUD，旧数据库或 env 的
    OpenRouter Key 不得绕过账户；`ensurePaidAccess(userId)` 给异步任务入口预检，不能代替实际请求前的检查。
    主/子 Agent 每轮重新获取模型，听写与 PPT 的直接取 key 路径也须经过余额闸。
    前端 `requireRecharge` 复用 `RechargeDialog` 就地充值；HTTP（含聊天直连 fetch）与 SSE 按机器码处理，不自动重发付费操作。
    价格、币种、能不能买只看 `utils/siteLinks.js` 的 `activeSite()`（响应式，没查到站点时是空串，弹窗不出）；`siteLinks()` 带国内站兜底，只许用来拼链接。0.97.2 用兜底定价，国际站客户会看到「¥50」而下的是 50 美元的单（`tests/account/site-before-price.test.mjs`）。
    工具内部的账户失败由 `ToolRegistry` 发 `account_action_required` 非终态 SSE，弹账户操作框同时让模型基于已有信息继续，
    不能借用终态 `error` 事件；普通供应商故障不弹账户框。认证表单自身请求不得自动弹登录层，以免等待自身弹框完成。
    编辑器明确查询（lookup/refresh）账户/余额失败须穿透为结构化异常，不能吞成“未配置 Key”或空结果。
    `ExternalProviderResolver` 在运行时保障桌面付费服务走 PLATFORM，仅有效 ASR LOCAL 保留，不能只靠启动迁移。
    护栏：`PlatformCreditsGateTest`、`ChatModelFactoryTest`、`DocInsightServiceTest` 与 `frontend/tests/account`。
