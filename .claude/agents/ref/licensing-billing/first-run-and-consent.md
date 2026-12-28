# licensing-billing / 首启初始化、向导与跨境同意

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 首启初始化归后端（2026-09-29，dev-board#1046）

原来解锁页登录成功时 `completeSetup()` 提交向导（`activeProvider=AWD_CLOUD` + 跨境同意）。登录后置之后那个
时点没有了，改为 **`DataInitializer.defaultToPlatformChannel()`**：local-mode 启动期，`ai.activeProvider`
为空且向导标记不是 `"true"` 时写 `AWD_CLOUD` + `system.wizard.completed=true`（一次 `setMany`）。
**只填空不覆盖**（用户选过 OLLAMA 一个字都不动）；非 local-mode 不动（团队服务器仍走向导）。
不在 `ExternalProviderBackfill`：那个管的是七家外部服务的档位，与 AI 供应商无关。

**跨境同意不在登录时问（0.99.0 起，dev-board#2650）**：登录弹层与设置页粘 Key 只要求勾选协议
（`frontend/src/utils/accountConsent.js` 的 `recordAccountConsents()`：协议版本 `POST /api/license/agreement`，失败不拦路）。
**新增连接账户的入口必须接这一步**，并在连上后调 `AccountSwitchCleanup.afterConnect()`。
跨境同意只在选用可能离开中国内地的模型时问一次，发送前由运行时闸把关。

**同意失效时就地征求，不让用户跳设置页（2026-11-11）**：告知改版、换账户、切站后，已登录的人不会再经过登录弹层，
以前只在对话里撞上一段「到设置 → AI 服务配置勾选」的长报错。现在两处原地征求，都用
`components/account/CrossBorderConsentCard.vue`（措辞按站点取登录弹层同一套 `onboarding.unlock.crossBorder*[Domestic]`）：
① 对话：SSE error 载荷 `reason === 'cross_border_consent_required'` → `useAgentStream` 给气泡置 `consentRequired`，
RootBubble 出同意卡；「同意并继续」后 ChatInterface `retryAfterConsent` 走重新生成同一条链路（截断+存档+原样重发），不再弹确认框。
② 启动：工作台 `loadLicenseMode` 确认已连账户后调 `GET /api/ai/cross-border-consent`，`required` 时弹一次征求框（可「以后再说」）。
判据 `ChatModelFactory.crossBorderConsentRequired` 与运行时闸同一份；记录走 `POST /api/ai/cross-border-consent`
→ `CrossBorderConsentService.record()`（写法同设置页勾选，盖当前账户与站点）。同意从不预设，只在用户点按钮时记。

**撤回同意（dev-board#2650）**：入口是「设置 → 隐私与数据」，勾与不勾都当场生效（`POST`/`DELETE /api/ai/cross-border-consent`，
不经设置页的「保存」，`form.ai` 里没有这个字段）。撤回后新的平台调用一律被拒，已经建好的模型对象也在每次发送前重查
（`ChatModelFactory.consentGate()`：流式、非流式、写作、听写；流式的断线重发与换家也重查）。已经发出去的那一次请求会收完，正在 pptx-service 里跑的演示稿不会中止。
对话在建立轮次之前就被拦（`POST /api/agent/chat` 直接回业务错误，不走 SSE），`useAgentStream` 的发送失败分支同样要置 `consentRequired`。
对话以外的功能被拦时 `api.js` 发 `awd:consent-required`，工作台弹同意框；传了 `accountPrompt:false` 的后台请求不弹。
同意一变就广播 `awd:consent-changed`，开着的设置页据此更新；读配置的旧响应不许盖掉刚做的勾选（`_consentSeq`）。
启动征求框每次启动只问一次（模块级 `consentCheckedThisRun`），不随工作台页面重建重来。
机器级那份同意整台服务器共用（回包 `shared: true`）：任何登录用户都能给予，server 模式下撤回只有管理员能做；用自己平台密钥的用户撤自己那行，不受此限（`MachineAccountGuard.requireServerSettingScope`，匿名统计
开关与汇总、文档属性开关、服务器默认语言、`POST /api/license/agreement` 同一道闸）。非管理员在设置页看到已勾选的共用同意与这些开关是灰的；桌面端不受影响。回归 `ProjectScopedRecordsTest`。
后端 `AdminConfigController` 只在「切换到官方通道」时要求同意；已经在官方通道上的人撤回后仍能保存其他设置。

**桌面同意送官网留痕（dev-board#2650）**：国内站单机版每次同意、撤回都在同一次 `setMany` 里多写一条 `ai.crossBorder.outbox.<随机编号>`（入口只有 `stampIdentity`），
`CrossBorderConsentRecordSender` 每 30 秒看一次，送 `POST /api/account/ai-consent`；没送到停 10 分钟再送，时间不变、`kind` 改 `retry`。升级前的同意由 `queueEarlier` 补一次（`backfill`，`earlierDone` 记着补过没有）。
只送给给出回答的账户与站点；登录弹层里勾的先扣住，等 `bindPendingToCurrentAccount` 定下是谁。**只许这五项**：编号、回答、时间、告知版本、kind；加字段官网会 400，且要先改 `legal/PRIVACY.md`。留痕不影响能不能用 AI。

**云端用户各自的同意（dev-board#2650）**：官方云后端上用自己平台密钥的用户（`PlatformAiChannel.usesUserKey`）不看机器级记录，
看表 `user_cross_border_consent`（一人一行，只有现在的回答）。每次同意、撤回另在 `user_cross_border_consent_record` 留一行（`CrossBorderConsentRecordService`，同一事务，只增不改；字段与官网 `web_ai_consent` 一致，不许加电脑名、IP、邮箱）。注销只写 `closed_at`，满三年由每日任务删；有投诉、争议的写进设置 `ai.crossBorder.recordHold`：官网账户编号或 `user:<app_users.id>`，写一个就留这个人的全部记录（`*` 全部先不删）。同一道闸 `ChatModelFactory.consentGate()` 按用户分流，听写同理；
同一组端点 `/api/ai/cross-border-consent` 在云端只动调用者自己那行。桌面给过的同意**不**带到云端，国际站不征求。
发对话被拦时回包是 HTTP 200 + `code:1`，旧版插件不看这个 code 会一直等，所以 `clientCapability=office` 的请求另从 SSE 发一条 `error`。
征求入口目前只有插件（对话框上方的卡、账户菜单里撤回），所以 `ai.user-consent.check` 默认 `asking`：都要同意，只有在入口用 `ConsentExemption` 明写的不拦：手机采集整理、手机助理、会话助理、客户问答助手，要等桌面端与手机端都能征求后改成 `all`。案件库（profile `case`，自己的库）先 `off`。说过「不」的人（撤回，或 `DELETE` 时还没有同意过）不看开关，所有功能当场停。

**同意按模型、不按通道（dev-board#2650）**：官网模型清单可带 `mainlandModels`（阿里云书面确认留在内地的模型 id；没有这个键 = 一个都没确认，界面不出任何内地字样）。`PlatformModelCatalog.staysInMainland(id)` 是唯一判据，未知一律当可能离开。
留在内地的不需要同意；当面选了可能离开的，出同意卡并给「改用内地模型」（`mainlandModel`，由 `mainlandInsteadOf` 选能力相当的）；没有人在场的任务（交办、后台）自动换成内地模型并在结果里说明，一个都没有才停。
自动选择在有名单时只用内地模型。名单每次发送时现查（目录缓存一分钟）：官网改名单即可纠正，不用发版。做图、听写用固定模型，换不了，走 `requireConsentForFixedModel`。

**云端功能的单独同意（dev-board#2650）**：手机采集整理、手机助理在插件云，会话助理、客户问答助手在案件库，两台服务器各有自己的库。
`ChatModelFactory.cloudConsentState(userId)` → `ask` / `blocked` / `ok`，与 `ai.user-consent.check` 无关；用到的模型都留在内地就是 `ok`，不出问题。
桌面端 `GET/POST/DELETE /api/ai/cloud-consent`（`CloudAiConsentService`，只在本机注册）把一次回答记到两台：同意要两台都记上才算；「不」没送到先记在 `ai.cloudConsent.pendingNo.<账户指纹>`（一个账户一条），此后本机一律按「不」，下次查询补发；中途换了账户就整次作废。
一边最新的回答是「不」而另一边不知道时由桌面端转过去（手机只连插件云）；**「同意」从不代转**。
前端唯一入口 `services/cloudAiConsent.js` 的 `requireCloudConsent()`：插件 `requestPluginIm('agentReply')`、消息中心 `messageCenterRequest('im', agentReply)`、客户助手搭建页、手机收件面板；第一次用到才问，不在启动时问。新增云端 AI 功能要在它的入口调这个函数。

**跨境同意按「账户 + 站点」记录，且有运行时闸（dev-board#1713，问题 130）**：判定与记录只在
`service/ai/CrossBorderConsentService`。键：`ai.crossBorder.consentAt/consentVersion`（原有）+
`consentAccount`（官网 accountId，缺时 `fp:`+Key 指纹）+ `consentSite` + `consentPendingAt`。
版本、账户、站点三者都对上才算同意；切站、换账户后设置页显示未同意、平台调用被拒。
同意先于连接：保存同意时写 pending 时间戳，`afterConnect` 在 30 分钟内把它绑给刚连上的账户；
没有站点字段的旧记录 = 升级前的机器级同意，首次在已连接状态下判定时迁移成当前账户 + 当前站点。
运行时闸在 `ChatModelFactory.platformConnection()`（所有平台模型消费方的共同入口）：机器级账户路径
（`usesMachineKey`）、已连接却无有效同意 → `AccountException(CONFLICT, reason=cross_border_consent_required)`；
未连接放行给下游 4011 登录弹层。本机模型 / 自备 Key 不经过这里。语音听写（`VoiceDictationService`）
直接取平台密钥、不经工厂，目前不在闸内。
**站点可免征（2026-11-23）**：站点表 `ai.account.sites.<id>.cross-border-consent: false`（国际站这样配）→
`SiteProfileService.crossBorderConsentWaived(id)` 为真，`CrossBorderConsentService.hasConsent()` 直接视同已同意
（闸、`isRequired` 一并放行）；站点状态 `GET /api/site` 每个站点带 `crossBorderConsent`，
设置页配置带只读 `ai.crossBorderConsentApplies`，设置页同意区据此隐藏。方法取「免征」方向是为了让 Mockito 默认 false = 照旧征求。

**告知文字（0.99.0 起）**：国内站 `onboarding.unlock.crossBorderNoticeBodyDomestic` 与插件 `consentNoticeBody` 同文，
带官网公开名单 `/legal/ai-models` 的链接。改告知就要换 `CrossBorderConsentService.NOTICE_VERSION`：版本编在各自程序里，
旧版本客户端不受影响；新版本里，默认模型或所选模型可能离开内地的人才会再被问一次。

## 已知地雷（节选）

14. **首启向导不预选 AI 供应商**（2026-08-21 起向导已无供应商单选，本条只剩后端 `WizardController`
    拒空 `activeProvider` 那一道仍在生效；历史如下）。曾经预选「本地 Ollama」，没装 Ollama 的用户一路点「完成设置」，
    要到发第一条消息才收到 Connection refused（`ChatModelFactory` 只在 OPENROUTER 下防回退 Ollama，
    反向没有保护）。现在 `activeProvider` 初值是空串、由用户显式选，唯一的例外是「已连接账户且已分配额度」
    时自动预选平台通道——用账户 Key 解锁的人买的就是这条通道，不该再被引导去配别家的 Key。
    向导提交前的空值拦截在 `handleSubmit`，后端 `WizardController` 也拒空 `activeProvider`（两道都在才算数）。
    取值本身的合法性（三档枚举）在 `AdminConfigController.toSettingsUpdates`，两个入口共用。

15. **向导里每一条「下一步」都必须能在向导里做完**（规则仍然有效；下文的 Ollama 探测实例
    已随 2026-08-21 官方版收敛从向导里删除，只留作此规则的历史例证）。平台通道曾经在未连接账户时置灰 +
    提示「进入产品后在系统管理粘贴 Key」——那是死路：试用码解锁的用户在向导里无论如何都点不亮它，
    只能先随便选一家凑合。现在 `AWD_CLOUD` 恒可选，选中就地展开连接块（`handleConnectAccount` 调
    `POST /api/account/connect`，与 admin 页 `onConnectAccount` 同链路：连接 → 重取状态 →
    `refreshEntitlements(true)`），已连接但没分配额度时给「前往官网分配额度 + 重新检查」两个动作。
    两个前置条件缺任一时 `handleSubmit` 拦住提交并指出下一步——**闸门从「不可选」挪到了「不可提交」，
    不是取消了**。
    同一条规则的第二个实例（2026-08）：选「本地 Ollama」时向导就地探测（`GET /api/ai/ollama/probe`，
    选中即探一次 + 「重新检测」按钮），服务没起或目标模型没 pull 都由 `handleSubmit` 拦住，
    并把 `ollama pull <模型名>` 与下载地址原样摆出来给用户复制。模型名取探测结果而不是前端写死，
    因为它现在可以在 admin 里改（`ai.ollama.modelName`）。探测端点必须允许匿名调用——
    全新安装走向导时还没有任何会话。

16. **全新安装必须先钉 `system.wizard.completed=false`**（`DataInitializer`，仅 admin 不存在时写）。
    `WizardController.isInitialized()` 在标记不存在时退回存量兜底「system_setting 非空即已初始化」，
    而首启链上 `LocalIdentityService.commit()` 解析本机身份就会写下 `local.identity.selectedUserId`
    一行——launch 页查身份在查向导之前，于是**全新安装反而整个跳过首启向导**（真机复现过：
    解锁后直接进个人中心，`ai.activeProvider` 一直空着，要到发第一条消息才发现）。
    护栏 `config/DataInitializerTest`：全新装写标记、存量库一个字都不许改（改了等于把匿名提交窗口重开）。
    **2026-09-29 补充**：单机版（local-mode）紧接着由 `defaultToPlatformChannel()` 把向导收口
    （`AWD_CLOUD` + `completed=true`，只在供应商为空且标记不是 true 时），见核心契约「首启初始化归后端」。
    上面「存量库一个字都不许改」对**团队服务器**仍然成立；单机版存量库只在「从没选过供应商」时补这一行。

18. **切到平台通道不要求跨境同意（0.99.0 起，dev-board#2650）**。原来管理后台与首启向导各有一道保存门禁，已删；
    同意由每次发送前的运行时闸把关（`ChatModelFactory.consentGate`），只管可能离开中国内地的模型。
    护栏：`CrossBorderConsentTest`（记录何时算数、切通道不要求也不代记）
    + `CrossBorderConsentServiceTest`（登录路径绑定新账户）+ `CrossBorderConsentRuntimeGateTest`（撤回即停用）。
    两个保存入口在 `toSettingsUpdates` 之后都要调 `crossBorderConsent.stampIdentity(updates)` 补账户与站点。
