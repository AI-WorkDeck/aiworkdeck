---
name: licensing-billing
description: 授权与计费领域。任务涉及解锁门（试用码/账户 Key）、与官网账户的连接、entitlement 权益判定、免费额度与付费解锁、平台 AI 通道计费、广场付费项闸门、本机免登身份解析时，先读本文档再动代码。
---

# 授权与计费 领域地图

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：职责边界、配置、计费两套口径、通用地雷与验证命令。单个机制的说明在 `.claude/agents/ref/licensing-billing/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 licensing-billing.md 某一节」或「地雷 N」而这里没有时，用小节名、编号或卡号搜：`grep -rnE "^N\. |关键词" .claude/agents/ref/licensing-billing/`。地雷编号沿用原号：4 → `local-identity.md`；6、11 → `entitlements.md`；9、10 → `account-connection.md`；12、13 → `server-mode-login.md`；14-16、18 → `first-run-and-consent.md`；17、23 → `platform-ai.md`；19-21 → `sites.md`；24-28、33-35、41、42 → `platform-gateway.md`；29-32、36-40、43 → `gateway-transcription.md`。标「（节选）」的是同一节拆开的一部分；正文里的「见下方某节」同样按名字搜。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。
- `brand.md`：站点地址、公钥、卖什么、数据目录名与文案令牌都来自品牌目录 `brand/`。改站点地址、价格或带产品名的文案前先读。红线：品牌缺的值是空，绝不回落到默认品牌；Java 里不写死我们的品牌 id、域名、`.aiworkdeck`；随站点走的地址用的时候问 `SiteProfileService`，不在启动时存下来；充值提示要有「不卖充值」的另一套（`TopUp.text`）。

**解锁、登录与账户**

- `unlock-gate.md`：解锁门、`awdt1` 试用码验签、解锁状态与宽限、「必须账户登录」。红线：绝不回写 `license.json`；试用码签名与插件 registry 签名是两套独立密钥对；连接失败不回滚解锁但必须可见。
- `account-connection.md`：账户连接与 `awdk_` Key、失效恢复（#1623）、设置页账户状态、换账户提示与断开、团队权限的 403。红线：旧回包不得覆盖新登录；供应商 key 的 `UNAUTHORIZED` 先复核账户，不直接判 Key 已撤销；Key 绝不回给前端，只给 `keyMasked`；凭据类 JSON 一律用 `stateMapper()`；换账号机器级缓存必须作废；`beforeUnmount` 后迟到的回包不得写状态。
- `account-deletion-registry.md`：注销时每张表怎么处理的登记清单与只读计数计划。红线：新增实体必须显式登记，没登记测试即红。
- `account-closure.md`：注销流程与执行器、无主项目禁写、接手 / 律所指定 / 注销前邀请、「已注销用户」署名、登记文件与恢复后重放。红线：认不出归属的只登记不删；没写进登记文件不删；不拿 `project.getUserId()` 直接当负责人；显示存下来的姓名一律经 `AccountNames`；上线后不退回旧 JAR。
- `login-in-place.md`：退出登录 `signOut.js`、就地登录与 4011 `account_required`、`accountLoginOpen` 让路、登录后的跳转。红线：需要账户的功能就地登录并回到原动作，绝不踢回启动页；不新增自拼 disconnect/deactivate 的退出入口。
- `login-verification.md`：server 模式的统一密码登录、二次验证（TOTP）、国内与境外短信、邮箱验证码、手机号强制绑定。红线：密码不得 trim；新增密码入口必须接二次验证；`disable` 必须带当前码；免密邮箱登录默认关、验码失败计入登录锁定；拒登落在 `issue()` 之前；拒登码是 4006，绝不用 4010；绑定期限与官网同值，改一边必须改另一边；`User.email` 不加唯一约束；大陆手机号一律存 11 位裸号；审核账号限次那行日志原文不改，线上健康检查按它匹配。
- `captcha-and-login-card.md`：登录卡、阿里云验证码、Turnstile 托管页与 webview、受限网络的兼容验证。红线：国际站验证必须走官网托管页；「装不出来」绝不盲发码，兼容验证也不能借此放行；切站前先 `teardownCaptcha()`；联系方式错误不得显示为验证码错误；不许把主窗口 `webSecurity` 当修法；IP 不信客户端字段。
- `server-mode-login.md`：server 模式加固、注册模式、`awdk_` 桥接登录、设备令牌 `awdt_`。红线：映射键只认官网 `accountId`，绝不回落 username、绝不绑到已有的同名用户；签发 `awdt_` 的桥接路径走同一把锁；锁定拒绝不计入失败次数；取客户端 IP 走 `ClientIp.of`；多实例必须前置限流。
- `local-identity.md`：单机免登的身份解析、候选与展示名出口。红线：local-mode 必须绑回环，否则拒绝启动；不许就地改实体的 `creatorName`；新增读出口要跟着补；真实账号不许被误排。
- `identity-display.md`：展示名与头像的读写与同步。红线：官网是唯一权威源；未连接或官网不可达时不动本机行也不报错；`uni.$on` 在 `beforeUnmount` 里按引用 `uni.$off`。
- `first-run-and-consent.md`：首启初始化、向导、跨境同意。红线：跨境同意不在登录或切通道时问，由发送前的 `ChatModelFactory.consentGate()` 把关，同意从不预设；桌面同意送官网留痕只许五项，加字段先改 `legal/PRIVACY.md`；改告知就换 `NOTICE_VERSION`；「不」要转给另一台服务器，「同意」从不代转；新增云端 AI 功能在入口调 `requireCloudConsent()`；新增连接账户的入口必须接 `recordAccountConsents()` 并调 `afterConnect()`；向导每一条「下一步」都要能在向导里做完；全新安装先钉 `system.wizard.completed=false`；存量团队服务器一个字都不改。

**站点与官网**

- `sites.md`：大陆站与国际站的解析、切站清理、请求归属、官方案件库。红线：不缓存启动站点；国际站不回落大陆；Key 与地址取自同一快照，不把旧 Key 重试到新站；绝不按站点过滤模型清单；站点错配的文案不指控用户的 Key，也不带 4010；官网反代不对 `/api/` 做 301/302；切站清理表要背下来。
- `website-contract.md`：官网 API 契约摘要、汇率与币种。红线：改端点必须同时改官网的契约文档与校验脚本；绝不编造汇率；取不到剩余额度显示「—」，不当成 0。

**权益与计费**

- `entitlements.md`：entitlement 框架与命名空间、广场付费项。红线：启动刷新不许改回 `@PostConstruct`；不再用 `clipboard.unlimited` / `stage.unlimited` 限制任何功能；`skill:` / `plugin:` 只用 `MarketPurchaseGate` 的工厂方法构造；`features` 与 `catalog` 不混用；付费项价格由服务端自查。
- `subscription-and-trial.md`：Pro 订阅、充值分账、试用缓存、Apple 订阅审核能力。红线：离线宽限不能延长订阅权益；云端配额不借机器管理员账户；旧账户的回合不用新账户凭据上报。
- `platform-ai.md`：平台 AI 通道、百炼与 OpenRouter 凭据、模型三档、per-user 密钥、付费准入、逐份提取记账。改取 key、模型工厂或异步 AI 入口前必读。红线：密钥、地址与供应商取自同一快照；多租户缺身份必须报错，不回落机器级 key；跨线程提交必须 `wrap`，新增异步 AI 入口一并接上；付费请求前必须确认正余额，判据顺序不换；模型非空必须在白名单内；账户或余额失败不能吞成「未配置 Key」；费用记发起人。
- `own-ai-accounts.md`：用户自己的 AI 账户：密钥加密存放、交给后端、旧明文密钥迁移、设置页。红线：密钥只由桌面主进程加密保存，系统加密不可用就拒绝，没有明文分支；不进数据库、日志、设置接口、反馈包，返回值不含密钥；只推给本壳自己的后端子进程；旧明文读回一致后才清；前端最先识别 `AI_OWN_ACCOUNT`，绝不弹官方充值或自动换账户；测试一律用假 secretStore。套餐两家（ChatGPT、Claude）只在桌面版：登录由官方程序自己完成，不读登录文件；邮箱只在设置页显示，不交后端、不进日志；登录后不自动切换。
- `prices.md`：应用里的价格、币种与文案、付费前的价格确认、付款账户核对、晚到的回答。**改任何价格、余额或购买界面前先读。** 红线：应用里不写死价格，取不到就少一行，绝不显示旧数或 0；首次价与标准价一起出现；界面不写 Credits / 积分 / 额度（包晴天积分除外）；站点未知时不写金额；花钱前先给价格，取不到价就不调用；账户或站点变了旧卡作废，发出前再核对 `payer`，换线程用 `PaidCallScope.wrap`；晚到的回答不许盖掉新画面。
- `cloud-postpaid.md`：云按量账务、后付费、欠费清理。红线：新增云写入必须带当前 `X-Cloud-Epoch`；repo 锁必须先于 owner 锁；归属不明时不执行破坏清理；清理仅限云 profile，不发普通 `ProjectDeletedEvent`；付费身份与项目权限分开。
- `bqt-and-circle.md`：Circle 与包晴天扫码、包晴天积分通道。红线：`pollToken` 不进 URL 或二维码；包晴天的错误在状态码分类前识别，否则账户会被误标失效。

**平台服务网关**

- `platform-gateway.md`：七项外部服务的档位、路由、契约、报价与失败分类。红线：OpenRouter 的模型调用不进网关；只在 local-mode 开放；余额不足是 `409 no_credits`，绝不 401/403；扣费的 POST 必须带 `Idempotency-Key`；平台档失败不回落 BYOK；存量档位显式回填；同意文本与版本号同源；Python 工具的出站凭证取值与过滤都要做；企查查与 Tushare 必须看响应体，非成功一分不扣；用量取不到给 null；`budget_exceeded` 尚不通，界面不许说成硬性封顶。
- `gateway-transcription.md`：语音转写（听悟）、会议录音告知、本地 ASR。红线：预签名 PUT 绑不住体积，时长在服务端核；`Content-Type` 逐字用 ticket 下发的值；中转音频的两道删除都要；计价以上游真实计量为准；`gatewayTaskId` 与 `tingwuTaskId` 不合并；引擎未就绪不许停在「录音不出本机」；探测要分开「服务没起」与「模型没下」；录音告知绝不预勾选；OSS 生命周期天数必须长于 `GW_HOLD_TTL_MINUTES`。

**团队与内部口**

- `team-channel.md`：团队用量通道、数据边界、律所级同意、三层结构。红线：团队通道与匿名 telemetry 物理分离，永不合并；platform 与 estimate 两桶不合并；换账户要清台账、换听众要重新问；绝不写死系数；id 取不到就不显示动作，不自造；同意字段缺失等于没开。
- `team-ui.md`：团队面板入口地图、「本周」看板、界面口径。改 `TeamPanel` 前必读。红线：入口地图缺一项算没做完；服务端没给的值不编；AI 修订次数不是文档篇数。
- `internal-channels.md`：跨设备传输记账口、同事名录口。红线：内部密钥互不复用、不下发凭据；扣费失败绝不免费放行。

职责边界：**谁被允许用、用多少、钱怎么记**。包括桌面解锁门、账户连接、entitlement 框架、
本地 SKU 的免费额度执行、平台 AI 通道的取 key 与对账、广场付费项闸门、单机免登的身份解析与准入闸。
不含：广场的页面形态与安装链路本身（plugin-marketplace）、AI 编排与供应商路由的其余部分（ai-chat）、
剪贴板/缓存区/存储位置这些功能自身的实现（utility-tools）、协作与团队案件库（version-control）。
这四个领域各自的文档里都有本领域的落点，跨领域任务两份都读。

商业化改造（2026-08-05/06）由六个已合并 PR 落地：PR-A #247（去登录 + 解锁门）、PR-B #248
（entitlement + 账户连接 + 平台 AI 通道）、PR-C #249（自选存储位置；当时的剪贴板/缓存区免费额度已由 dev-board#2827 删除）、
#250（身份解析修正）、PR-D #251（广场付费项）、PR-E #252（协作 UX，本领域只涉术语）。
总 Spec 见 `docs/superpowers/specs/2026-08-05-commercialization-redesign.md`，
**Spec 与实现有偏差时以代码为准**，偏差逐条记在该文件末尾「实现与 Spec 的偏差记录」一节。

## 关键文件地图（节选）

**配置**
- `security.local-mode`（`application-desktop.yml:36` 为 true，默认 false = 团队服务器模式）。
- `ai.account.base-url`（`application.yml:97-98`，默认 `https://www.aiworkdeck.com`；**强制 https**，回环 http 例外供本地联调）。
- `security.license.dir`（默认 `${user.home}/.aiworkdeck`）——license/account/entitlements/platform-ai-key/storage-location 五个状态文件都落这里。
- `cloud.collab.base-url`（`CLOUD_COLLAB_BASE_URL`，默认空）——团队案件库地址。留空时按 `ai.account.base-url` 所属站点派生官方案件库（大陆站 `https://case.aiworkdeck.com`，国际站不提供）；派生与校验的唯一出口是 `com.checkba.version.OfficialCloudEndpoint`，机制见 version-control 领域文档。
- `security.registration-mode`（默认 open）与 `security.awdk-login-enabled`(默认 false)——两者都只影响 server 模式；官方托管的插件云后端应配 closed + true。
- **官方托管实例已上线**（2026-08-07）：addin.aiworkdeck.com，北京 ECS 与官网共机；专用 profile
  `application-cloud.yml`（PG + pgvector、RemoteIpValve——不开的话反代后按 IP 的失败锁定退化成全站一把锁）；
  部署材料与实录见 `deploy/cloud/README.md`。
- `security.platform-key-secret`（`AWD_PLATFORM_KEY_SECRET`，默认空）——per-user 平台密钥的落库加密密钥。
  **`awdk-login-enabled=true` 时必配，缺失直接拒绝启动**（见地雷 17）。
- `sms.enabled`（`SMS_AUTH_ENABLED`，默认 false）——大陆短信通道开关，仅 server 模式生效；官方托管的插件云后端应配 true + 注入 AK/SK 环境变量。
  可选备用账号 `sms.backup.*`（`SMS_BACKUP_*` 四项齐才启用）：首选没受理或没送达时用同一个码补发，见 login-verification。
- `sms.intl.enabled`（`SMS_INTL_ENABLED`，默认 false）+ `TWILIO_ACCOUNT_SID/AUTH_TOKEN/MESSAGING_SERVICE_SID`——境外短信通道。
  **认证器（TOTP）不需要任何配置**，server 模式恒可用，是国际用户的推荐路径。

## 核心契约

### 计费两套口径不得合并

`TokenUsage.costSource` 区分：`platform`（平台通道，cost 先留空、由 `PlatformUsageAccountant` 异步补真实扣费）
与 `estimate`（BYOK，单价表本地估算，**不是账单**）。`GET /api/account/usage` 把 `local`（本机统计）
与 `platform`（官网结算）分成两段返回，界面上分别标注，不做加总。

**「最近用量」一行 = 一轮对话（dev-board#2632）**，由 `service/ai/RecentUsageService` 算，**不读平台行的 `cost`**：
那是整把 key 的累计差分，用户别的设备的花费也在里面。每行一个 `state`：`charged`（官网 `turn-cost` 已结清的实扣额，
存在 `platform_turn_charge`，重启后还在）→ `estimate`（本机调用 × 汇率 × 加价，界面写「平台估算」）→ `settling`
（刚结束且估不出，只在 20 分钟内）→ `unavailable`。状态按时间算，不靠后台任务，所以没有永远待结算的行。
- `TokenUsage.turnTag` 把行归到轮次；流式主循环记账跑在 HTTP 线程上，要靠 `AgentStreamHandler` 自己带标记。
- 国际站：每次平台调用（流式、非流式、听写、决策辅助）都经 `TurnGenerations.platformCall`，由 `TurnCostService` 3 秒后上报
  生成 id，不再依赖页脚在屏幕上。官网 PR #267 起两条扣费路都是「成本 × 加价」精确计、共用一个余数，所以报不报不影响扣多少钱。
  轮次之外的调用各有自己的标记，用量行按 token 数认领（`TurnGenerations.claim`）。自带 Key 的调用绝不上报；换了账户也不上报给新账户。
  新增直连平台通道的调用时必须接 `platformCall` + `finished`，否则那一行永远是估算。
- 上报成功后后台自己去读金额（20 秒、1 分钟、3 分钟、10 分钟），打开设置页时通常已经是实扣额。
- 扣了钱却没有用量行的（中途停止、出错的消息）也单列一行，模型写「未知模型」。
- `knownCalls` 是本机知道的调用数，落库；官网账上不够这个数就不算结清，重启后也一样。
- 能不能当实扣显示，唯一判据是 `RecentUsageService.covers`：已结清、查询晚于最后一次调用、调用数够、没有在跑或没有 id 的调用、
  付款账户一致。官网说还没结清时把 `platform_turn_charge` 那条改成 `settled=false`，不要删：留着时间戳才能挡住迟到的旧回包。
- `TokenUsage.billedTo`（站点 + 账户）在请求发出时取，不是记账时；不是当前账户的平台行不显示、不进合计；没有这一项的行只会是估算。
- 一部分由订阅额度或点数付时，金额列只写钱包付的部分，其余写在来源旁边。
- 合计 `local.platformTotals` 按币种分开，实扣与估算分两个数；界面目前不显示合计。
- `PlatformUsageAccountant` 的基线只升不降。别把 `providerCost` 混进基线：累计值里可能已含还没轮到对账的调用，会重复计。

## 已知地雷

0. **客户端定期外发通道现有四条**：entitlement 刷新（10 分钟陈旧阈值）、插件吊销名单（24h）、
   启动 license 复验，以及**匿名使用统计上报**（TelemetryUploadService，启动 + 24h，
   POST {telemetry.ingest-url}/rollup 与 /events；开关在 system_setting 的
   telemetry.rollup.enabled 默认开 / telemetry.events.enabled 默认关，设置页「数据统计」可关）。
   每条事件、用量与日聚合都记着收集时的站点（`telemetry_event.site`、`token_usage.site`、`telemetry_site_rollup`），只发往那个站点；
   没有站点的旧数据不出本机。新增写入处要带上站点（`SiteProfileService.statisticsSite`）（dev-board#2645，`TelemetryStaysOnItsSiteTest`）。
   发往哪里只问 `SiteProfileService.statisticsAddress`：桌面端的官方地址（换种写法也算）跟着用户选的站点走，服务器上运维直接写的地址
   优先；没写 `AI_ACCOUNT_RESOLVED_SITE` 的服务器按账户地址认站点（`StatisticsSiteTest`，含新加坡服务器的实际设置）。
   README 隐私口径已随 PR 改为「匿名聚合统计默认开启可关闭」，动上报行为要同步 legal/PRIVACY.md。
1. **响应带 code=4010 会被前端当成掉线**。PR4-0 起 `frontend/src/services/api.js` 只认
   code=4010 判定未登录（已不做「登录/未授权/请先」中文子串匹配），命中就清本地会话
   （浏览器端还跳登录页）。账户未连接、未分配额度、付费项未购买全是**业务错误不是掉线**，
   必须走 code=1 信封、绝不带 4010。**「这台电脑还没登录账户」自 2026-09-29 起有自己的码 4011**
   （`AccountRequired`，见核心契约「就地登录与 4011」）：前端就地弹登录层，同样不清会话、不跳页。
   两个码绝不能合并——4010 在浏览器端会跳登录页，把「点一下 OCR」变成被踢出去。
   护栏：`AccountServiceTest.accountMessagesDoNotLookLikeAuthErrors`、两个 market 测试里的 `assertNotMistakenForLogout`、
   `GlobalExceptionHandlerAccountRequiredTest.neverFourTen`、`frontend/tests/account` 里「4011 分支不清会话不跳页」。
   **「跳登录页」这条链自己会喂自己**（2026-08-17 现网事故，addin.aiworkdeck.com 打开即整页无限刷新）：
   `App.vue` 的导航拦截器给**每一次跳转**补一条 `ui.nav` 埋点，而 `/api/telemetry/event` 同样需要会话——
   4010 → reLaunch 登录页 → 埋点 → 又 4010 → 又跳，8 秒 100 次导航。两道闸缺一不可：
   `utils/telemetryClient.js` 的 track 在**浏览器态未登录时一条都不发**（桌面 local-mode 免登录恒可发），
   `services/api.js` 的 4010 分支在**已经停在登录页时只清会话不再跳**。
   护栏 `frontend/tests/auth-redirect`。往登录前的页面（launch/login/wizard）新加任何需要会话的请求，
   或给导航拦截器再挂 fire-and-forget 调用，都要回看这条。
2. **local-mode 与团队服务器模式行为差异是一整套，不是一个开关**。`EntitlementService` 是**按本机**的
   （数据源是 `~/.aiworkdeck` 的 license/account 状态，没有 userId 维度），团队服务器上权益恒为空集。
   因此这些地方必须「非 local-mode 一律不限制 / 恒为正式版」：`LicenseService.status/activate/deactivate`、
   `LocalIdentityController` 三个端点、`StorageLocationController`（整块仅 local-mode 可用）。反过来，`AccountController` / `EntitlementController` /
   两个 `market/list` 必须**要求登录**——`LocalModeAccessFilter` 在 server 模式整体短路，
   而 `deploy/web/nginx.conf.example` 把 `/api/` 整段反代出去，漏检等于把账户隐私与「断开连接」暴露给匿名请求。
3. **免登消掉了事实上的 CSRF 防线，靠 `LocalModeAccessFilter` 补**。免登前「必须带自定义头 `X-Session-Id`」
   会让跨源请求触发预检而被浏览器拦死；免登后不带任何头也能过鉴权，而 `CorsConfig` 只是不回显 ACAO、
   并不阻断请求本身（multipart 表单提交这类简单请求照样执行到 controller）。过滤器补三条，
   **只在 local-mode 生效，server 模式一字不变**：
   - 非安全方法（非 GET/HEAD/OPTIONS/TRACE）带了 Origin 且不在白名单 → 403（字面量 `"null"` 也不在白名单）。
     **缺 Origin 一律放行**——实测打包态渲染进程（`file://` + `webSecurity=false`）发出的 POST/multipart 完全不带 Origin，
     开发态与 e2e 是 `localhost:5173/5174` 命中白名单。改这条判据前先确认这三种形态都还能通。
   - `remoteAddr` 非回环 → 403（只信 `getRemoteAddr()`，不看 `X-Forwarded-For`）。
   - 出现任何反代痕迹头（`X-Forwarded-*` / `X-Real-IP` / `Forwarded`）→ 403。这不是信任这些头，
     而是把它们的出现当作「这台机器被反代了」的信号（团队版基线里 nginx 与后端同机，反代过来的 remoteAddr 恰是 127.0.0.1）。
   过滤器 order 是 `HIGHEST_PRECEDENCE`，排在 `CorsConfig` 之前——被拒的请求不该拿到任何 CORS 响应头。
   Origin 白名单判据复用 `CorsConfig.isTrustedOrigin`，而它第一行是 `if (allowAll) return true`：
   `security.cors.allow-all=true` 会把上面第一条闸整体打开。该项目前任何 yml 里都没配（默认 false），
   属潜伏逃生门——排查「闸门为什么没触发」时先看它。
   `POST /api/license/deactivate`、`POST /api/local-identity/select` 这类匿名 POST 全靠它兜着。
5. **搬家不删原件**。自选存储位置的迁移是**复制 → 校验 → 换指针，原目录完整保留为备份**，绝不先删后搬。
7. **付费闸门在官网侧，本地缓存只用于标注**。`entitlements.json` 未签名是**有意接受**的：
   两个本地 SKU 的判定本就完全在本地执行，签名只是抬高门槛；真要钱的两条路各有服务端闸门
   （付费 bundle 下载由官网 402 把关、平台 AI 额度由 OpenRouter 侧的 key limit 强制执行）。
   因此 `MarketPurchaseGate.purchased()` 只做 UI 标注，缓存陈旧时按已购乐观放行、由 402 兜底——
   比在本地拦住一个真已购的用户更不容易出错。
8. **平台 AI 通道取不到 key 时绝不静默回退 BYOK**（会花用户自己的钱）；未连接账户时该供应商展示但不可选，
   点击给引导——隐藏会让用户发现不了，直接可选会拖到发消息才报错。
   **断开账户后降不降级按模式分（2026-09-29，dev-board#1046）**：团队服务器仍要 `demotePlatformProvider()`
   （那里没有登录弹层承接，不降级就是「界面显示平台通道选中、每条消息都报未连接账户」）；
   **单机版（local-mode）不降级**——「平台通道选中 + 未连接账户」正是全新安装的常态（`DataInitializer`
   就这么初始化），下一条消息由 4011 → 登录弹层承接，旧理由在单机版上已不成立；而降到 OLLAMA 会让同一台机器
   出现两种默认值，官方版界面又没有 BYOK 入口，用户下一条消息会静默发给一个多半没装的本地模型。
   判定在 `AccountSwitchCleanup.afterDisconnect()`（`security.local-mode`），护栏 `AccountSwitchCleanupTest`。
22. **机器级缓存装的是账户级内容，换账号必须整套作废——而且不能只靠调用方记得**。
    连接账户有两个入口，作废动作原先只写在 `AccountController.connect` 里；
    解锁页粘 `awdk_` 走的 `LicenseController.activate` 只调了 `entitlementService.refreshAsync()`，
    于是从解锁页换一个**没充值的新账号**进来时，上一个账号的平台 AI 密钥、已购权益、用量基线
    三样原封不动留着：新账号照样能花上一个账号的 OpenRouter 额度，也继承了它买过的付费项。
    偏偏解锁页才是主入口（用账户 Key 解锁的人走的就是那条路）。
    修法是**两层都要在**：① 动作收进 `AccountSwitchCleanup`，两个入口共用；
    ② 平台密钥缓存自己记 `owner` 指纹，归属对不上就丢弃重取——
    「记得清缓存」是会忘的，「归属对不上就不认」不会。
    存量缓存文件没有 `owner`，读到 null 视为不匹配、重取一次重新绑定；平台通道本来就要联网打
    OpenRouter，不存在「离线靠这份缓存续命」的场景。护栏：`PlatformAiKeyOwnershipTest`、
    `LicenseControllerEditionTest.activateReportsAccountConnected`。

## 验证

- 后端：`cd backend && mvn test`（**JDK 21，系统默认 25 会 SIGBUS**）。本领域相关用例：
  `service/LicenseServiceTest`、`service/TrialCodeVerifierTest`、`service/LocalIdentityServiceTest`、
  `service/LocalIdentityRealShapeIntegrationTest`（真机形态种子库跑选择链路）、
  `service/account/AccountServiceTest`、`service/account/AccountEndpointTest`、
  `service/account/AccountIdentitySyncTest`、`controller/AccountControllerProfileTest`（身份展示那一组），
  `service/entitlement/EntitlementServiceTest`、`service/entitlement/FeatureCatalogTest`、
  `service/StagingAreaNoLimitTest`、`controller/StorageLocationControllerTest`、`service/storage/StorageLocationServiceTest`、
  `service/ClipboardHistoryTest`、`service/ai/PlatformUsageAccountantTest`、`service/ai/ChatModelFactoryTest`、
  `service/ai/{PluginMarketServiceTest, skill/SkillMarketServiceTest}`、
  `config/LocalModeAccessFilterTest`、`config/LocalModeLoopbackGuardTest`；
  server 模式加固：`service/AuthAbuseGuardTest`、`service/account/AwdkLoginServiceTest`、
  `service/account/MachineAccountGuardTest`、`controller/AuthControllerHardeningTest`、
  `controller/SignInAttemptLimitConcurrencyTest`、`controller/ReviewAccountAttemptResetTest`、`config/ReviewAccountGateTest`、
  `controller/AccountControllerMachineScopeTest`、`service/UserServiceTest`（无密码账户分支）；
  站点：`service/site/SiteProfileServiceTest`（三级优先级、钉住判定、启动期校验全部 enabled 站点）、
  `service/site/SiteEnvironmentPostProcessorTest`（属性注入与优先级，含「环境变量必须压过站点注入」）、
  `service/site/SiteSwitchServiceTest`（切站清理表逐项）、
  `service/site/SiteMismatchMessageTest`（错配文案点名站点 + 三个掉线子串的红线）；
  per-user 平台密钥：`service/ai/PlatformAiKeyCipherTest`、`service/ai/PlatformAiKeyServiceTest`、
  `service/ai/PlatformAiChannelRoutingTest`（四种形态的取 key 路由）、
  `service/ai/PlatformAiUserScopeTest`、`controller/PlatformAiKeyControllerTest`；
  白嫖闸：`service/ai/PlatformCreditsGateTest`（余额闸三条判据）、
  `service/ai/PlatformAiKeyOwnershipTest`（换账号不复用旧 key、存量文件重新绑定）；
  平台服务网关：`service/platform/ExternalServiceDualTierRoutingTest`（P4 五家的双档路由：
  平台档不碰 BYOK 实现 / BYOK 档一次网关都不打 / 平台档失败不静默回落；
  另含 `PythonTools.credentialEnvArgs` 的注入判据与两个新工具的中文显示名）、
  `service/platform/PlatformGatewayClientTest`（错误分类、幂等重试带同一个键、
  七种失败形态的文案都不含三个掉线子串）、`service/platform/ExternalProviderResolverTest`
  （D5 的 local-mode 闸）、`service/platform/ExternalProviderBackfillTest`（存量回填四种形态）、
  `service/meeting/MeetingTranscriptionPlatformPathTest`（platform 档不碰 OSS/听悟两个接口、
  失败不回落 byok、轮询路由跟落库的 taskId 走）、`service/meeting/MeetingTranscriptionServiceTest`
  （byok 档行为不变的基线）、`service/meeting/MeetingRecordingNoticeTest`（告知默认未确认 /
  版本作废 / 正文说全四件事 / 三个掉线子串与 emoji）、
  `controller/PlatformServiceControllerTest`（另含用量 null≠0、两个阈值的往返与拒非法、
  告知端点缺字段不算确认）；
  团队通道：`service/team/TeamUsageRollupServiceTest`（DRAFT/ACTIVE 排除、16h 上限、
  短码稳定且不泄露原 id、共享项目名默认关、六个计数的派生口径、token 分桶）、
  `service/team/TeamUsageUploadServiceTest`（四道闸 + 补传窗口 + 今天永不传 +
  项目名那一关的四种形态与预览不发网络）、
  `service/team/TeamProjectNameNoticeTest`（默认没决定过 / 版本作废 / 正文说全四件事 /
  三个掉线子串与 emoji）、
  `controller/AccountControllerTeamTest`（透传不裁字段、range/scope 归一、scope 归一不是鉴权、
  层级七个动作原样转发、参数校验回业务信封、usage-sharing 与项目名两条都不打官网）、
  `service/account/AccountServiceTest`（层级动作的方法与路径逐条对齐官网契约、改律所名出站仍是
  PATCH、路径段编码、summary 带 scope 且老签名默认 team）、
  `service/account/AccountSwitchCleanupTest`（换账户清团队台账 + 重新问一次项目名）；
  `controller/ExternalControllerEnvelopeTest`
  （网关失败原样抛出、回落不吞掉网关原因、查无结果是 code=1 不是 4010）。
- 官网侧（`aiworkdeckweb`）：`scripts/verify-gateway.mts` 45 项 + `contract-check.mts` 的网关段，
  **必须在空目录里跑、必须用 nvm v22 全路径**（`/usr/bin/node` v20 碰库会段错误）。
- 登录后置（dev-board#1046）：后端 `GlobalExceptionHandlerAccountRequiredTest`、`AgentErrorAccountPayloadTest`、
  `AccountControllerLoginSyncTest`、`controller/ai/VoiceDictationControllerEnvelopeTest`、`DataInitializerTest`
  （local-mode 首启默认官方通道四种形态）、`AccountIdentitySyncTest`（resetToLocal）、`AccountSwitchCleanupTest`
  （换账户标志）；前端 `npm run test:account`（requireAccount 判定 + 七个接入点与 api.js 4011 分支的源码契约）、
  `npm run test:unlock`（登录卡组件化后的语言接线）。
- 前端：`cd frontend && npm run check:emits` + `npm run build:h5`；
  团队分区另跑 `npm run test:team`（已进 ci.yml frontend job）：文案红线（两语言键对拍、禁 emoji、
  中文不含三个掉线子串、「估算」二字）+ 源码级契约（三态分支、入口地图六条、KPI 布局规则、
  `.team-btn` 不撑满、邀请行显示角色与到期、scope 传参）。
- 端到端（同样在 `frontend/` 下跑）：`cd frontend && npm run test:app-e2e`
  （**J1 就是首启解锁门旅程**，用试用码解锁；其余旅程 local-mode 免登直达）。
  `cd frontend && npm run test:desktop-e2e` 的 provision 会自动用试用码解锁并置向导。改解锁门/启动链必跑这两套。
- 手工复验跨站防护（PR-A 安全修复时用过的配方）：`curl` 分别打无 Origin、`http://localhost:5174`、
  恶意 Origin、带 `X-Forwarded-For` 四种形态的 POST，前两者应通过、后两者应 403。
- 试用码本身可离线复验：base32 解码后应为 70 字节、`payload[0..1] == 0x01 0x01`，
  再用 `backend/src/main/resources/license/trial-public-key.pem` 验 Ed25519 签名。
