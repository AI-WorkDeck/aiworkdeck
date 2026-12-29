# licensing-billing / 双主站：站点解析、切站与请求归属

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 切站后的官方案件库与消息中心（dev-board#1657）

`OfficialCloudService` 在调用时从 `SiteProfileService` 解析当前账户站点，不得缓存启动站点；显式自建地址仍优先。国际站派生 `https://case.workdeck.ai`，与大陆案件库独立，不得回落大陆；服务上线与客户端代码交付须分别验收（dev-board#1659）。消息中心连接阶段的案件库业务异常与网络异常须进入既有云端不可用状态，保留本地来源；账户变化守卫仍拒绝旧账户结果。回归见 `OfficialCloudServiceTest` 与 `MessageCenterGatewayTest`。
国际案件库未部署期间，品牌配置 `sites.intl.caseLibraryOpen=false`（唯一开关，上线改 true；显式 `cloud.collab.base-url` 不受影响）令国际站 `resolve` 回 null：`connectOfficial` 不发请求，已登录抛 `OfficialCloudService.NotProvided`、未登录仍 4011；消息中心列表回 `cloudStatus:"none"`（无 cloudError、不计 partial）。


## 切站请求归属（dev-board#1660）

账户请求使用 `AccountService.ConnectionSnapshot` 同时捕获站点、凭据与连接代次；切站发布与断开旧账户共用账户锁。案件库、手机桥接、平台网关和付费广场不得分开读取当前 Key 与地址，旧回包发布前校验代次。平台网关重试仍使用原快照，发现切站即停止，不能把旧 Key 重试到新站。快照的日志表示不包含凭据。

广场官方地址即时跟随站点，自建地址保留。匿名统计也即时跟随：每条数据记着收集时的站点，只发给那个站点；切走后没发完的留在本机，30 天内切回来再发，过期删除；没有站点归属的旧数据不发（`TelemetryStaysOnItsSiteTest`）。头像/昵称更新等原子身份写入可能等待既有网络超时后才允许切站。验证范围与生产上线以 #1659/#1660 台账为准。

## 关键文件地图（节选）

**站点（双主站，2026-08-08）**
- 设计文档 `docs/superpowers/specs/2026-08-08-dual-site-architecture.md`（含实施记录一节，与设计有出入以那节为准）。
- 两个站分的是**商业与合规**：币种、支付通道、发票、适用法、ICP 备案、默认语言、
  telemetry 落点、registry 落点。国内站 `www.aiworkdeck.com`（北京 ECS、微信支付、人民币、中国法），
  国际站 `www.workdeck.ai`（新加坡 ECS、Stripe、美元、香港主体）。**两站账户不互通**是接受的代价。
- **绝不按站点过滤模型清单**：桌面端所有 OpenRouter 请求从用户本机直连 openrouter.ai
  （`ai.model.open-router.base-url`，平台通道 AWD_CLOUD 刻意只读 yml 的 baseUrl），
  能不能用某个模型由出口 IP 决定、由 OpenRouter 运行时返 403，我们没有任何开关能用注册地解锁境外模型。
- `service/site/SiteProfileService.java` — 站点的**唯一解析出口**：`currentSite/profile/baseUrl/
  displayName/availableSites/multiSite/otherSites/isPinned`。`pinnedTo(baseUrl)` 是单测与
  「站点无关」场景的构造入口。
- `service/site/SiteEnvironmentPostProcessor.java` + `resources/META-INF/spring.factories`
  （**必须是 spring.factories**：Spring Boot 3.x 只从这里发现 EnvironmentPostProcessor；
  0.91.0 之前只登记在不起作用的 `.imports` 文件里（该文件保留但无效，删它会触发 CI 的 revert guard），处理器从没在真实应用里跑过，国际站用户每次
  重启都回到国内站。`SiteEnvironmentPostProcessorRegistrationTest` 守着）— 启动期按 `site.json`
  改写属性（`ai.account.base-url`、`ai.plugins.registry-url`、`ai.skills.registry-url`、
  `telemetry.ingest-url`，0.91.0 起还有 `ai.packs.revoked-url` 与 `ai.packs.base-urls`）。
  没有 site.json、但本机已有数据库的老安装记为 `ai.account.legacy-install`（只判定、不写盘）；
  全新安装 `SiteProfileService.siteChosen()` 为 false，此时不发任何站点相关请求（插件/Skill 广场、
  封禁表、组件包、匿名统计；桌面壳的更新检查同理）。被另一个站点拒绝（401/403）不清账户权益：
  `AccountService.keyBelongsToCurrentSite()`（account.json 记 Key 的站点）。**在属性层解析，是为了让 `service/ai/` 下的三个消费方一行都不用改。**
  属性源插在 `systemEnvironment` 之后：压过 application.yml，输给环境变量（本地联调靠这条）。
- `service/site/SiteStateFile.java` — `~/.aiworkdeck/site.json`，**刻意不依赖 Spring 与 Jackson**
  （要在容器起来之前读一次）。站点是**机器级**状态，与 license/account 同目录同规格；
  刻意不进数据库——`local.identity.selectedUserId` 进数据库是因为它是指向库内 user 表的外键必须同生共死，
  站点描述的是「这台机器面向哪个商业实体」，还原旧库不该把站点还原掉。
- `service/site/SiteSwitchService.java` — 切站编排，**是 `persistSelection` 的唯一合法调用方**。
  「记下当前站点」另有 `SiteProfileService.recordCurrentIfUnchosen`（dev-board#1899）：只在没有 site.json 时写、
  不改指向、不清凭据；调用点是 `switchTo` 同站分支、`AccountService.connect()`（所有登录方式的汇合点）、
  启动后（ApplicationReadyEvent）已连接且 Key 属于当前站的账户。0.91.0–0.92.0 中文首装因「预选站 == 默认站」从不写
  site.json，组件包/封禁表/广场/统计全被拦，桌面壳 `update-service.js` 的更新检查（含手动）也因此不跑。
  **地雷**：容器启动期起的线程（如 `NativePackService` 的 `native-pack-revocation-init`）里不能调 `LangText.of`——
  它经 `AppLanguageService` 读库，会与主线程的单例锁死锁，后端永远起不来（#1899 实测 3/3）。
- `controller/SiteController.java` — `GET /api/site`、`POST /api/site/select`，**匿名端点**
  （选站发生在解锁之前），靠 `LocalModeAccessFilter` 兜着，做法同 `POST /api/license/deactivate`。
- `ai.account.sites.*`（application.yml）— 站点表；**`intl.enabled` 自 2026-09-23 起为 true**
  （国际站上线，dev-board#846，PR#955；`SiteProfileServiceTest` 钉住），可选站点 < 2 时前端
  整个不渲染站点 UI（这一条判据不变，只是现在两站都开着，常态就会渲染）。

## 已知地雷（节选）

19. **切站不是「换个域名」，是换了一个商业实体，清理表必须背下来**（双主站设计 §2.4）。
    删：`account.json`、`entitlements.json`、`platform-ai-key.json`、`license.json` 中 **mode=account** 的票据。
    留：`license.json` 中 **mode=trial** 的票据（试用码是内置公钥离线验签的，与站点无关；
    抹掉等于把一个只想换站看看的试用用户直接踢回未解锁页）、`storage-location`、项目数据库。
    AI 供应商降不降级与地雷 8 同一口径（2026-09-29 改）：团队服务器调 `ChatModelFactory.demotePlatformProvider()`；
    **单机版不降级**，切站后的下一条 AI 消息由 4011 → 登录弹层承接（判据 `LicenseService.isLocalMode()`）。
    护栏 `SiteSwitchServiceTest`（含 `localModeKeepsPlatformProvider`）。
    账户、解锁门、广场与统计上报都**当场**改指向；`select` 仍回 `restartRecommended:true`，只为既有客户端保留。

20. **站点错配的文案不许指控用户的 Key**（双主站设计 §2.6）。另一个站的 Key 拿到本站必然
    「verify-key 回 `valid:false`」或「账户端点 401」，而 Key 是好的——只说「Key 无效或已被撤销」
    会让用户去官网重新生成一把，回来再撞一次，且没有任何线索指向真正的原因。
    多站形态下 `LicenseService.invalidKeyMessage` 与 `AccountService.unauthorizedMessage`
    会点名当前站与另一站。**信封照旧不得带 code=4010**（地雷 1；文案写「切换站点后重试」是当年子串判定时代的遗留措辞，保留无害）。护栏 `SiteMismatchMessageTest`。
    **刻意不做「拿同一把 Key 依次探测两个站」**：`awdk_` 是明文 bearer 凭据，
    把它发给一个不是它签发方的服务器等于向第三方泄露一把有效凭据；
    两站由同一团队运营不改变这个判断——今天成立不等于第二方托管实例出现后仍成立。

21. **官网侧的反代绝不能对 `/api/` 做 301/302**。桌面端 `HttpAccountTransport` 用 JDK HttpClient，
    默认 `Redirect.NEVER`；一个 301 会被 `AccountService.handle` 判成「预期外状态」→ MALFORMED，
    用户看到「官网返回了预期外的状态」而无从下手。这条在 workdeck.ai 的新加坡 vhost 上是真实风险：
    那里按访客 IP 做 geo 分流，境内访客默认 301 回国内站，而「注册在国际站、人在境内」是合理场景。
    必须给 `^~ /api/` 与 `^~ /update/` 加优先级更高的 location 绕开 geo 判断。
