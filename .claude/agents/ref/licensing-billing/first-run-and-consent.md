# licensing-billing / 首启初始化、向导与跨境同意

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 首启初始化归后端（2026-09-29，dev-board#1046）

原来解锁页登录成功时 `completeSetup()` 提交向导（`activeProvider=AWD_CLOUD` + 跨境同意）。登录后置之后那个
时点没有了，改为 **`DataInitializer.defaultToPlatformChannel()`**：local-mode 启动期，`ai.activeProvider`
为空且向导标记不是 `"true"` 时写 `AWD_CLOUD` + `system.wizard.completed=true`（一次 `setMany`）。
**只填空不覆盖**（用户选过 OLLAMA 一个字都不动）；非 local-mode 不动（团队服务器仍走向导）。
不在 `ExternalProviderBackfill`：那个管的是七家外部服务的档位，与 AI 供应商无关。

**跨境同意不在后端默认值里记**：默认成官方通道本身不让内容出境，出境要先有账户，而连账户的入口
（登录弹层、设置页粘 Key）都在提交前取得两项同意并记录（`frontend/src/utils/accountConsent.js` 的
`recordAccountConsents()`：协议版本 `POST /api/license/agreement` + `POST /api/admin/config {ai:{crossBorderConsent:true}}`，
失败不拦路）。**新增连接账户的入口必须接这一步**，并在连上后调 `AccountSwitchCleanup.afterConnect()`
（它把这份 pending 同意绑到新账户）。前端 `getWizardStatus`/`submitWizard` 两个 api 封装随之删除。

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
后端 `AdminConfigController` 只在「切换到官方通道」时要求同意；已经在官方通道上的人撤回后仍能保存其他设置。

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
（闸、`isRequired`、保存门禁一并放行）；站点状态 `GET /api/site` 每个站点带 `crossBorderConsent`，
设置页配置带只读 `ai.crossBorderConsentApplies`，登录弹层、粘 Key、设置页同意区据此隐藏，
`recordAccountConsents({ crossBorder:false })` 不替用户记同意。方法取「免征」方向是为了让 Mockito 默认 false = 照旧征求。

**登录弹层跨境同意的措辞按站点分（dev-board#1713，问题 2+38）**：`AccountLoginDialog.crossBorderKey(name)`
在国内站（`isPhoneSite`）取 `onboarding.unlock.*Domestic`（勾选框 / 告知标题 / 告知正文 / 未勾提示统一
「可能涉及境外处理」口径，国内站接百炼），国际站沿用原 `crossBorderLabel` 等。只分措辞，两站都仍要勾、
后端闸门逻辑不变。设置页（AdminPane 的同意框与粘 Key 路径）不感知站点，仍用通用措辞。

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

18. **切到平台通道有两个入口，跨境同意闸必须两个都设**。同意（个保法第三十九条）的判定与
    拒绝文案在 `AdminConfigController.crossBorderBlockReason(ai, crossBorderConsentService)`（静态，与
    `toSettingsUpdates` 同款），**管理后台 `updateAdminConfig` 与首启向导 `WizardController.initialize`
    都要调它**。这条是踩出来的：闸门最初只在管理后台，而向导走的是 `toSettingsUpdates` 静态映射、
    完全绕过闸门——偏偏向导才是用户选平台通道的主入口（AWD_CLOUD 恒可选，见地雷 15），
    于是勾选框摆在了没人必须经过的页面上，同意形同装饰。
    对应地，向导也必须自带同意勾选框（只加后端闸会让 AWD_CLOUD 在向导里不可提交，违反地雷 15）；
    **两处初值都必须是未勾选**——预先勾选的同意在个保法下无效。
    `crossBorderConsent` 只在选平台通道时才进 payload：其余档位带 `false` 会把已有同意误撤回。
    护栏：`CrossBorderConsentTest`（判定本身：版本作废、文案红线）
    + `CrossBorderConsentGateSharedTest`（这道闸没有第二份实现、没有入口漏掉它；含换账户/切站/旧数据迁移）
    + `CrossBorderConsentServiceTest`（登录路径绑定新账户）+ `CrossBorderConsentRuntimeGateTest`（撤回即停用）。
    两个保存入口在 `toSettingsUpdates` 之后都要调 `crossBorderConsent.stampIdentity(updates)` 补账户与站点。
