---
name: plugin-marketplace
description: 插件市场领域。任务涉及插件广场页、在线 Skill 广场 registry 同步、skill 安装/卸载/启停 API、与官网仓库的市场契约时，先读本文档再动代码。
---

# 插件市场（Marketplace）领域地图

## 切站与在线安装（dev-board#1660）

内置官方插件/Skill registry 随当前站点即时解析，显式自建地址保持不变。`MarketPurchaseGate` 复用 `AccountService.ConnectionSnapshot`：安装捕获站点与账户，取凭据后及落盘前校验连接代次；下载只用快照中的 Key，插件多文件下载逐次校验。旧账户的迟到结果不得安装。列表响应同样核对身份。测试：`MarketSiteRoutingTest`、`PluginMarketServiceTest`、`SkillMarketServiceTest`。

非公开插件（dev-board #1933）：已连接账户时，插件列表请求只向**该账户所在站点**带 Key（`siteKey`，自建注册表不带）；条目 `visibility:"private"` 的安装，bundle 与 file 同样带 Key。契约见 `docs/PLUGIN_DISTRIBUTION.md` §6。


职责边界：插件广场页面、在线广场 registry 同步与安装。skill 的解析/注入机制属 plugin-system 领域；官网仓库（website/）不在本仓库。

## 企业洁净版不含的插件（dev-board#1941 A3 a）

`AWD_BUILD_PROFILE=clean` 时 `BuildProfile.excludesPlugin` 对 `litigation-visual`、`dpia-workbench` 为真（与 `legal/licence-policy.json` 的 `profiles.clean.excludePlugins` 一致，`CleanBuildGatingTest` 守）：广场列表给 `notIncluded:true`，三处市场界面（MarketPane / MarketSidebarPanel / MarketDetailPane）显示「本版本不含」且不给安装/更新按钮；`PluginMarketService.install` 在连站之前就拒绝；`PluginBundledInstaller.available()` 跳过；`after-pack.js` 在 clean 安装包里删掉对应的 `official-plugins/<id>`。`excludePacks` 的 `litigation-visual` 经 `OptionalComponents.isExcludedPack` 让所有 pack 安装/升级入口拒绝。

## 关键文件

**前端（2026-08 二改：VS Code 扩展栏形态，主入口）**
- `frontend/src/components/MarketSidebarPanel.vue` — **左栏列表面板**（rail 广场按钮 → `toggleLeftPane('market')` 打开）：顶部搜索（过滤全部分组）+ 两个折叠分组「已安装（含重扫按钮）/ Marketplace」（dev-board#67 起在线 Skill 广场与插件广场收进同一个「Marketplace」组）。**每个分组内部是横向标签**（`.msb-tabs` 下划线）：已安装 = [插件 | Skill]（`installedTab`，插件在前 = 面板型 skill ∪ JAR/Web 插件，Skill = 纯对话型，判据仍是 `isPanelSkill`）；Marketplace = [Skill | 插件]（`marketTab`）。两个主分组现各自滚动、平均分配可用高度；搜索、组头与标签不随列表滚走，折叠任一组会把空间交给另一组（dev-board#1374）。不要改回整栏共用一个滚动区，否则已安装项会把 Marketplace 推出视口。行内布局：分类图标+名称+一行描述+版本·下载·分类，行内快捷安装钮，点行 emit `open-detail`；面板型深底图标（`.msb-row-glyph.is-plugin`）。标签标题复用 `sectionPluginTitle`/`sectionSkillTitle` 词条，与 `MarketPane.vue` 整页版「已安装」tab 的分区一致。
  - 「正在检查更新…」写在 Marketplace 标题行的空位里（dev-board#2883）：标题行高固定，出现和消失都不推动列表；`role="status"` 容器常在，只有字进出，读屏才会念。整句放不下就整句不显示（只看转动的刷新图标，悬停有提示），不露半个词。「加载中…」只在列表为空时出现。不要再往列表上方插会消失的行。
- **「语音」合并插件（dev-board#66）**：概念模型是**左栏一个图标 = 一个插件，skill 只在 AI 对话生效**。语音合成（text-to-speech）与会议录音（meeting-recorder）共占 rail 'voice' 一个面板位，广场三处（左栏列表 / 整页已安装 / 详情页）都必须显示**一个**「语音」条目——分组定义 `VOICE_PLUGIN_GROUP` 与合成视图 `buildVoiceGroupSkill()` 在 `leftSidebarPlugins.js`，detail 的 spec 带 `group:true`（'voice' 不是 registry 条目，详情页不去在线广场查它）。启停一体：开关一次翻全部成员，后端 `SkillRegistry` 每次扫描后还做状态收敛（任一启用 → 全部启用），防「tab 可见但 kick-off 命不中 skill」的静默断裂。新增面板内多 tab 的合并插件时照这套（分组定义 + 三处 UI + 后端收敛名单）。
- `frontend/src/components/MarketDetailPane.vue` — **中栏详情 tab**（overview `openMarketDetail(spec)` 打开，`tabType:'market-detail'`、id=`market-detail_{kind}_{id}`、单例、isTabVisible 常显）：头部图标+衬线标题+作者/版本/下载+动作区（Skill：安装/更新/卸载/生效方式三档；插件：安装带权限确认/启停 switch/卸载），正文触发词「」排版、能力、详细信息（标识/来源/主页，主页 emit open-url 走浏览器 tab）。
- 两件通过 `uni.$emit('awd:market-changed')`（详情→列表）与 `'awd:market-changed-from-sidebar'`（列表→详情）互相刷新；组件卸载时 $off，不涉页面栈多实例地雷。
- 详情页自身的插件开关成功后同时调用 `loadContribution(false)`，不能只广播给左栏：主题/样式贡献取决于后端启用态，当前详情不订阅自己发出的 `awd:market-changed`。贡献加载代次丢弃启停前的迟到响应；设置读取使用独立代次，保留在途设置读取与未保存的设置草稿，不为这个刷新重新请求在线市场。回归：`frontend/tests/plugin-sdk/market-update-detail.test.mjs`（dev-board#1766）。
- `frontend/src/components/MarketPane.vue` — 原整页版（深绿 hero 三 tab），现只剩一个宿主：
  `frontend/src/pages/plugin-market/plugin-market.vue` 薄壳独立页（`:standalone="true"`，仅保留给直链，
  app-e2e J7 直接 goto 这个路由）。**设置页的「插件广场」导航项 2026-08-27（dev-board#206）已删**
  ——入口统一收敛到左 rail 的插件中心，AdminPane 不再 import MarketPane。
  **视觉规范以官网 `aiworkdeckweb/DESIGN.md` 为准**；新两件是浅色工作台密度形态（VS Code 扩展栏/详情页结构 + 产品浅色绿系）。
- **搜索跨语言（patrol 1204-0720）**：后端列表接口会就地把 name/description 换成界面语言，所以三个视图（`SkillController.SkillView`、`SkillMarketService.MarketSkillView`、`PluginMarketService.MarketPluginView`）在本地化**之前**用 `MarketSearchTerms.of(...)` 收集 base 字段 + 每个 `i18n` 覆盖层，下发 `searchTerms`（只搜不显示）。前端两处搜索（`MarketSidebarPanel.vue`、`MarketPane.vue`）统一走 `utils/marketContent.js` 的 `marketSearchMatches`；内置插件名额外取 zh-CN/en-US 两份词条。注册表的 skill 只带 `en`/`zh-hant` 覆盖层，中文在 base 字段里——别在本地化之后才收集。
- **全部更新 / 自动更新（dev-board#2034）**：`utils/marketAutoUpdate.js`（纯函数：`planMarketUpdates` 分 ready/held，held 原因 `permissions`=新版要的权限（插件 `permissions` / 技能 `allowedTools`，按集合比）多于已装、`appVersion`=`requiresHostVersion`；`runMarketUpdates` 逐个跑、失败不停；设置键 `awd_market_auto_update` 默认开）。单个更新路径 `utils/pluginUpdateFlow.js` `applyPluginUpdate` 被整页广场「更新」、全部更新、自动更新共用——装完重读，版本+权限集合与批准的一致才重新启用。`composables/useMarketAutoUpdate.js` 在 `awd:market-update-checked` 后后台跑（工作台 mounted 先挂监听再起检查），同一版本自动失败本次会话不再重试，一条汇总 toast。侧栏「已安装」组头 `全部更新 (N)`；held 行显示「有更新」+ 原因 title。技能安装先写暂存目录再逐文件 ATOMIC_MOVE（失败保留旧版），`SkillRegistry` 扫描跳过点目录。MCP 无注册表版本，不参与。
- `frontend/src/config/icons.js` — `catContract/catLitigation/catCompliance/catResearch/catCorporate/catOffice/catOther` 七枚分类图标，**与官网 `components/skills/CategoryIcon.tsx` 的映射一一对应**，改一边必须同步另一边，否则同一个 Skill 在官网与桌面端长相不同。
- `frontend/src/services/api.js` :407-485 — plugins、skills、skills/market 三组 HTTP 封装。
- 入口：**左 rail 插件中心（`leftSidebarPlugins.js` 的 `key:'market'`）是唯一常规入口**；
  设置页导航项与 `?nav=plugins` 深链 2026-08-27 已撤（dev-board#206），直链兜底走
  `/pages/plugin-market/plugin-market` 独立页。

**后端**
- `backend/src/main/java/com/checkba/controller/ai/SkillController.java` — /api/skills：list、{id}/enable|disable、rescan、market/list|install|uninstall。
- `backend/src/main/java/com/checkba/controller/ai/PluginController.java` — /api/plugins：list、启停、rescan、market/list|install|uninstall、market/sync-revoked。
- `backend/src/main/java/com/checkba/service/ai/PluginMarketService.java` — **在线插件安装与验签**（Ed25519 公钥内置，逐文件 SHA-256 校验，临时目录+原子移动，装后默认禁用）。
- `backend/src/main/java/com/checkba/service/ai/PluginRevocationService.java` — 平台封禁列表同步（启动时 + 每 24h），命中强制禁用且不可重新启用。
- `backend/src/main/java/com/checkba/service/ai/skill/SkillMarketService.java` — 在线广场客户端。市场契约见 `docs/SKILL_SPEC.md` §8 / §8.1（端点表、registry 与 bundle 的字段契约、id 正则与卸载守卫），实现细节以此类 Javadoc 为准。
- `backend/src/main/java/com/checkba/service/ai/skill/SkillRegistry.java` — 本地扫描/启停/rescan。
- `backend/src/main/java/com/checkba/service/ai/skill/SkillProperties.java` — ai.skills.*（dir/base-tools/registry-url/ttl）；registry-url 默认 `https://www.aiworkdeck.com/api/registry/skills`（application.yml ~:163）。

## 插件在线分发（JAR）

**规范：`docs/PLUGIN_DISTRIBUTION.md`（跨仓库契约的权威定义）。改这条链路先读它。**

与 Skill 分发的根本区别：插件是可执行代码、与宿主同 JVM 同权限，因此
**必须人工审核 + 平台签名 + 客户端验签**，且没有自动通过路径。Skill 是纯文本，
登录即发布，两套流程不要混用。

- 状态机 pending → approved（签名上架）/ rejected，已上架可 revoke 封禁。
- 签名 Ed25519，覆盖包内每个文件的 SHA-256；canonical JSON 两端必须逐字节一致
  （键序 files < id < publishedAt < version），改任一侧都要重跑
  `CrossLanguageSignatureTest` 对拍。
- 公钥配 `ai.plugins.registry-public-key`，**默认留空即拒绝一切在线安装**。可并列多个 PEM 块（密钥轮换期新旧并存，dev-board#2310），任一公钥验通即有效；解析/验签唯一出口 `util/RegistryPublicKeys`（插件安装、来源 receipt、资源包三处共用），坏块只 WARN 不连累其它块，全坏 = 未配置。测试：`PluginMarketServiceTest` / `NativePackServiceTest` 的 `keyRing*`。
- 安装后插件默认禁用，配合「禁用即不加载 JAR」，用户确认前不执行任何插件代码。
- 官网侧实现在 aiworkdeckweb：`lib/plugins-store.ts`（受理检查）、
  `lib/plugin-signing.ts`（签名）、`lib/plugin-scan.ts`（常量池扫描 + permissions 交叉验证）、
  `app/[lang]/plugins/submit`（提交页）、`app/[lang]/admin/PluginReview.tsx`（审核台）。

### 三方 Web 插件（Phase B，2026-08-19）

提交包新增 `web/` 目录，`manifest.frontendEntry` 指向其中（`web/index.html`）。
**纯 web 插件可以没有 JAR**——不进 JVM，风险量级低一档；`web/` 下的文件与 JAR 一样进
`files` 哈希表、被同一个签名覆盖。JS 没有常量池，自动扫描降级为「外联 URL 字面量提取 +
权限交叉验证」，以人工审核为主。

客户端侧：`controller/ai/PluginWebController`（`GET /api/plugin-web/{id}/**`，服务
`plugins/<id>/web/`，只服务已启用插件，CSP 按 manifest `network` 权限放开
`connect-src`；带 `Cross-Origin-Resource-Policy: cross-origin`：Web 版页面是 COEP require-corp，
而 sandbox iframe 是 opaque origin，它的 `<script src>`/`<link>` 算跨域 no-cors 请求，缺 CORP 会被
浏览器拦成白屏面板（dev-board#2506；`__icon` 由宿主同源 `<img>` 取，不需要）。这个控制器只有这两个无登录的静态路由，
不要往里加带用户数据的接口）+ `PluginPane.vue` 的 sandbox iframe 与 postMessage 桥。
形态、协议与 SDK 契约见 `docs/PLUGIN_SPEC.md` §8 与 `.claude/agents/ref/plugin-system/web-plugin-bridge.md`。

`manifest.packs: ["<packId>"]`：`PluginMarketService.install` 成功后逐个
`NativePackService.installAsync`；**装不上不回滚插件只记 WARN**——pack 有自己的状态机与重试面，
一次网络抖动不该吃掉刚装好的插件。三方插件要带重资源走这条路，不撑大 registry 的 20 MB 受理线。

## 原生资源包（native pack）分发（2026-08）

**规范：`docs/NATIVE_PACK_DISTRIBUTION.md`（第四种分发形态的权威定义）。**

- 后端 `service/pack/NativePackService` + `controller/PackController`（/api/packs：list、{id}/status、{id}/info、{id}/install、{id}/upgrade、{id}/uninstall）。签名沿用插件 registry 密钥对（`ai.plugins.registry-public-key`，未配置即拒装），但盖在 manifest **原始字节**上（旁挂 .sig），不走 canonical JSON。
- 下载**不经官网应用层**：镜像静态直出 `https://{www.aiworkdeck.com|workdeck.ai}/plugin-packs/<id>/…`（`ai.packs.base-urls`），断点续传（.part + Range）+ 压缩包哈希 + 包内 `contents.sha256` 逐文件复核 + 原子指针切换。
- 前端：MarketSidebarPanel / MarketDetailPane 对 `packId` 非空且 `packReady:false` 的面板 skill 显示「需下载资源包」与字节级进度；LitigationVisualPanel 顶部有下载状态条。
  已就绪且 registry 版本更高时，MarketDetailPane 多一行「有新版本 x.y.z」+「立即升级」（`packUpgrade`）。
- **卸载意图与自动补装（2026-10-30，dev-board#1642）**：`PackAutoInstaller` 使用 `SkillRegistry.isPackAutoInstallEnabled`，同时检查既有 `ai.skills.disabled` 偏好与实际启用状态。诉讼 Web 插件的可见开关仍由插件控制，不改变 `isEnabled`；资源卸载先写入的 disabled 偏好只阻止后台重新下载，重启后仍生效，插件入口与显式安装 API 保留。`enabled_by_default:false` 的首次 seed 也会阻止后台补装；只有偏好被显式改回 AUTO/MANUAL，才恢复自动修复缺失资源。显式安装 API 不读取该自动补装门禁，也不自行改写偏好。
  自动任务入队后，`NativePackService` 还会在实际执行时、持有卸载共用的 per-pack 锁时复核资格；若已停用则撤掉该次待安装状态，不下载、不写资源。已开始的安装与卸载仍由原有锁串行完成，后续卸载最终删除资源，不另加启停状态或重试。
  用户在旧自动任务尚未执行时明确手动安装，会把同一任务提升为显式请求并重新发布 downloading 状态，供面板立即轮询；提升与取消共用 `inFlight` 锁仲裁。取消先完成时移除旧占用，之后的手装创建新任务；已 ready/failed 但尚未清理的任务也不再去重。旧任务按实例收尾，不能吞掉手动重装意图。
- **组件「随插件安装」栏与失败原因（2026-12-09，dev-board#2137）**：该栏用 `PackAutoInstaller.componentsPackSkills()`：自动补装之列（`pluginPackSkills()`，判据不变）加上插件已启用、资源包状态不是 `not_installed`（下载中 / 失败 / 已装）的 skill，所以默认关闭的 seed 在用户点「安装」后也能在这里看到进度与重试；隐藏偏好与后台补装都不动。安装失败带 `PackStatus.errorCode`（`PackFailure`：network / integrity / unsupported / incompatible / disk / interrupted / no_source / internal / other），四处界面（组件栏、图表资源条、插件详情、可选组件卡）一律经 `frontend/src/utils/packFailureText.js` 按代码用界面语言说明，`error` 原文只作排查不显示。失败另写 `packs/.failures/<id>.json`，重启后 `status()` 仍报 failed + 代码；下一次安装开始、成功或卸载时清掉。`tests/plugins/pack-failure-text.test.mjs` 核对后端代码、20 语种与四处界面。
- **轮询响应不得覆盖更新后的状态（2026-10-28，发版门禁 #1589）**：`MarketDetailPane.refreshPackStatus` 发请求时记录 `reloadGeneration`，响应返回时只接受当前轮次；用户确认卸载后，必须先递增轮次并停止轮询，再停用 Skill、删除资源包。仅清除定时器不会取消已经发出的请求：迟到的 `ready` 曾能把卸载后的 `packReady:false` 覆盖成 `true`，甚至再次启用 Skill。正常当前轮次的 `ready` 仍须保留自动启用行为。回归入口：`node --test frontend/tests/litigation-visual/market-pack-state.test.mjs frontend/tests/litigation-visual/packUpdate.test.mjs frontend/tests/plugin-sdk/market-update-detail.test.mjs`；延迟响应行为测试先红后绿，修复后 39/39 通过。本次证据为 `/tmp/office-market-pack-race-red.log`、`/tmp/office-market-pack-race-green.log`。真实浏览器 app-e2e 的 J13 首轮出现卸载后详情仍显示已启用；后续全量 176/176 通过并读回 `packReady:false`，说明异步时序可影响复现，不能仅凭重跑绿判无问题。176 项全量在修复前完成，39 项针对回归在修复后完成；两者不冒称同一代码快照。
- **版本追新**（dev-board#499，规范 §5.1）：`service/pack/PackUpdater` 启动后 45s + 每 24h
  对「已装好且未被封禁、且不是所有引用它的 skill 都被停用」的 pack 比对 registry 版本，
  有新版就走完整安装事务换上（失败静默 WARN 保持旧版），开关 `ai.packs.auto-upgrade`（默认 true）。
  **两个地雷**：① `latestVersion` / `updateAvailable` 是内存快照，list/status 端点
  绝不为它发网络请求（镜像挂了会把广场列表拖死 20s×2），没人拉过就是 null=未知，
  前端此时不显示任何升级提示；② 升级后本地保留 current + 上一版（回滚用），
  与规范早期「只留一版」的写法不同，改 `pruneOtherVersions` 前先看 §4.2-5。
- 三方 pack 提交/审核/签名在官网仓（`lib/packs-store.ts`、admin PackReview、`GET /api/registry/packs/revoked`），发布件出到 outbox 后由服务器侧脚本上架静态目录，新加坡镜像 SG 侧拉取。
- pack 发布链：`.github/workflows/pack-release.yml`（tag `pack-<id>-v<ver>`）出未签名产物，`deploy/publish-pack.sh` 负责服务器侧签名（私钥不离开官网机）、双机上架与指针切换。

## 一句话写 Skill 与发布到 Marketplace（2026-11）

- **创建**：AI 工具 `create_skill`（`service/ai/tools/SkillAuthoringTools`）→ `service/ai/skill/SkillAuthoringService.create`，写 `{ai.skills.dir}/{id}/skill.yml + prompt.md`（与在线安装同目录、同一套扫描/启停），skill.yml 带 `authored_locally: true`、`created_at`（**带引号写入**，裸 ISO 会被 SnakeYAML 解析成 Date）、`languages: [当前应用语言]`。字段上限与官网 `validateSkillInput` 逐条一致（name≤60、description≤200、triggers 1–20 每个≤40、output≤2000、正文≤20000），本机能建的就能发布。同 id 已存在且**不是**本机创建的 → 拒绝（不覆盖别人的 skill）；是本机创建的 → 覆盖更新、版本补丁位 +1、保留 created_at。
- 成功后工具发 SSE `client_action {action:"skill_created", skill:{id,name,description,version,input,rules,output}}`：`useAgentStream` 挂到当轮气泡 `createdSkills`，`RootBubble` 渲染 `AgentMessage/SkillCreatedCard.vue`（只在本次会话视图，不入库）；`ChatInterface` 刷新可选 Skill 并发 `awd:market-changed` + `awd:market-changed-from-sidebar`。卡片「查看与发布」发 `awd:open-market-detail`，工作台据此 `openMarketDetail`。
- **展示**：`SkillView` 新增 `authoredLocally` / `createdAt` / `publishedVersion`；`utils/authoredSkills.mjs`（`isNewlyAuthored` 24h、`publishState`）。左栏「已安装 · Skill」24h 内的本机 skill 标「新建」并排最前；`MentionPicker` 新增 `skills` 列表，输入框 `@` 可点名 skill（选中 = 进 `selectedSkillIds`，不插文件标签）。
- **发布**：`POST /api/skills/{id}/publish`（管理员）→ `SkillAuthoringService.publish` → `AccountService.submitSkill`（官网 `POST /api/skills`，Bearer awdk_）；`id_taken` 时改走 `updatePublishedSkill`（`PUT /api/skills/{id}`）。只许发布 `authored_locally` 的 skill。结果写同目录 `publish.json`（不改 skill.yml）。失败信封带 `reason`（官网机器码或 `not_connected`），详情页对 `not_connected` 就地 `requireAccount` 后重试一次。
- **地雷**：① `AccountService.handle` 对非团队路径的 403 `forbidden` 会判 Key 失效并 `markUnauthorized`；`/api/skills/` 已与团队端点同列为业务拒绝（`AccountSkillPublishTest` 钉住），别删。② 本机创建且已发布的 skill，详情页**不显示「重新安装/更新」**——那会用广场副本覆盖本机原稿并丢掉 `authored_locally`。③ 发布动作不记匿名 telemetry：自建 skill 的 id 可能含客户/案件信息。
- 验证：`SkillAuthoringServiceTest`、`SkillAuthoringToolsTest`、`AccountSkillPublishTest`；`node --test frontend/tests/market/authored-skills.test.mjs frontend/tests/plugins/market-migration.test.mjs`；官网 `npm run test:skill-submit`。真实链路（AI 调 create_skill → 卡片 → 左栏新建 → @ 调用 → 发布到真官网 → 再发布升版本）2026-11-04 在隔离后端 + 本地真官网 + 脚本模型上走通。

## 官网 registry 契约

- **列表**：`GET {registryUrl}` → skill 元数据 JSON 数组，字段对应 MarketSkillView：id/name/description/icon/version/author/authorDisplayName/triggers[]/allowedTools[]/downloads/updatedAt/homepage/**priceCents/pricingModel**（`installed`、`purchased` 由本地判定）。
- **下载**：`GET {registryUrl}/{id}/bundle` → `{id, version, files:{"skill.yml":"…","prompt.md":"…"}}`；只认白名单键 skill.yml/prompt.md（BUNDLE_FILES），值必须字符串，缺任一安装失败。
- HTTP：hutool，连接 5s/读 10s 超时；`httpGet(url, bearer)` 是可覆写测试 seam，返回 `RegistryReply(status, bytes)`（状态码交调用方判，402 不在 seam 里抛）；无鉴权的 `httpGet(url)` 是它的薄包装。

## 付费项（PR-D，2026-08）

> 账户连接、entitlement 判定、官网 API 契约的全貌在 `.claude/agents/licensing-billing.md`；本节只讲广场这条链路。

- **契约**：registry 列表含 `priceCents`（分，0=免费）与 `pricingModel`（当前只有 `once`）；付费项的
  `bundle` / `file` 端点要求 `Authorization: Bearer awdk_` 且已购，否则 402
  `{code:"payment_required", priceCents, itemName}`。已购清单来自官网 `GET /api/account/entitlements`。
- **币种跟站点**（dev-board#2827）：`priceCents` 是本站货币的分，国内 ¥、国际 $；前端 `marketPricing.js`、后端 `SiteProfile.currencySymbol()`，
  固定两位小数，购买按钮旁必须写价格。
- **单一判定出口**：`backend/src/main/java/com/checkba/service/market/MarketPurchaseGate.java`。
  Skill 与插件两条链路共用它做「免费判定 / 未连接账户拦截 / 402 翻译 / 分转元」四件事，
  不要在各自 service 里再写一套文案。
- **feature 命名空间**：`skill:<id>` / `plugin:<id>`，与本地 SKU 键（`clipboard.unlimited` 等
  FeatureCatalog 常量）在同一个 entitlements 列表里但语义不同。只用
  `MarketPurchaseGate.skillFeature/pluginFeature` 构造，**绝不拿条目 id 直接当 feature 查**。
- **降级三条**（都有单测钉住）：
  1. registry 的 `priceCents` 缺失 / 负数 / 超上限（¥100,000，`MarketPurchaseGate.normalizePrice`）
     → 一律归一为 0 = 免费。旧 registry 上不能把免费项锁住；畸形值也不能展示成假价格，
     真付费项由官网 402 兜底，不会因此白拿。前端 `marketPricing.priceCentsOf` 同口径再兜一次；
  2. 安装前查元数据拿价格失败（列表不可达）→ 按免费继续（网络抖动不该连免费项都装不上），
     但**本机有账户 Key 就照样附上 Bearer**（`bearerForUnknownPrice`）：这一步分不清「真免费」
     与「付费但价格没查到」，不带 Key 的话后者官网必 402，一个真已购的用户会被反过来指控没付费；
     免费项的 bundle/file 端点不看 Authorization，附上无副作用；
  3. 免费项**不带** Authorization、不查账户——bundle/file 请求逐字节与改造前一致。
     注意这不等于「不多一次往返」：`install()` 会先拉一次 registry 列表拿价格，**免费项也走这一步**。
- **价格必须服务端自查**：`install()` 先拉一次 registry 列表定价，不信前端传来的 priceCents，
  否则等于让客户端决定付费闸门何时生效。这也是免费项唯一多出来的一次往返，别为了省它按前端值分流。
- **错误信封红线**：付费闸门是业务错误不是掉线，**响应不许带 code=4010**——
  PR4-0 起 `frontend/src/services/api.js` 只认 code=4010 判定未登录（已不做「登录/未授权/请先」
  中文子串匹配），命中就清本地会话，浏览器端还会跳登录页。两个测试文件里的 `assertNotMistakenForLogout` 钉住了这条。
- **402 ≠ 用户没买过**：本机未连账户时官网无从查购买记录，`paymentRequired` 在这种情况下
  说的是「去连接账户」而不是「去购买」。
- **前端**：`frontend/src/utils/marketPricing.js` 是价格展示与状态判定的唯一出口
  （`priceLabel` / `paidState` / `canInstall` / `purchaseUrl`），MarketSidebarPanel、MarketDetailPane、
  MarketPane 三处共用。四态：免费 / 已购（直接装）/ 未购已连账户（「购买」外链）/ 未连账户（「需连接账户」跳设置）。
- **购买外链地雷**：插件的购买按钮在官网列表页的卡片上。官网的 `/{语言}/plugins` 只给 zh、en 转到
  `/{语言}/marketplace/plugins`，其他语言是 404，所以国际站直接写后者。国内站固定 `/zh/`，
  国际站用用户的语言（`getLocaleMeta().slug`），没有就用英文。
  购买链接一律用 `purchaseUrl(kind, id)`，且走 `openExternalUrl`（系统浏览器）——
  支付要用用户已登录的浏览器会话，内嵌 tab 里付不了。
- 广场列表响应额外带 `accountConnected`，省得前端为一个布尔再打一次 `/api/account/status`。
  代价是 `GET /market/list`（Skill 与插件两个）**要求登录**：`purchased` / `accountConnected`
  是账户隐私，团队服务器部署下不能匿名可读（与 EntitlementController 同口径）。
- **账户状态变了要广播**：设置页连接/断开账户后 `admin.vue` 发
  `awd:market-changed` + `awd:market-changed-from-sidebar` 两个事件（两个订阅方：左栏
  MarketSidebarPanel / 中栏 MarketDetailPane，整页 MarketPane 也订了前者）。
  不发的话——设置页是 `navigateTo` 打开的、广场那页并不销毁——用户从「需连接账户」点进设置、
  连完账户返回，广场还是旧数据，再点又回设置页，转不出去。

## 安装/卸载链路

### 插件更新提示（dev-board#1442）

- **工具级权限升级另行征得同意（0.86.1）**：更新确认框只列插件级权限，新版若有权限升高的工具（`/api/plugins/list` 的 `pendingToolChanges` 非空），更新完成后 MarketDetailPane / MarketPane 立即弹 `utils/pluginToolApproval.js` 的提示逐条点名；用户暂不批准时插件照常启用，只有这些工具对 Agent 不可用，详情页留横幅「查看并批准」。规则与闸见 ref/plugin-system/declarative-tools.md「插件工具权限升级必须重新征得同意」。
- `utils/marketUpdates.js` 区分已安装版本与市场版本、严格比较 SemVer，并合并远端与随应用提供的目录。在线同 ID 以远端为准，不能让旧 bundled 条目遮住新版本；确定未安装且随包更新时可选随包，已有独立安装不走 bundled 覆盖。离线时保留已知更新，未安装项可退回随包安装源。
- `composables/usePluginUpdates.js` 是插件更新计数的共享状态：工作台挂载即检查，之后每 30 分钟及窗口恢复焦点时检查（焦点检查间隔至少 5 分钟），不依赖市场面板挂载。检查只读取目录；更新仍由用户点击。入口和 Marketplace 分组显示数字角标，手动检查失败持续提示，不把离线当成全部最新。
- 后台/手动检查完成广播 `awd:market-update-checked`，仅刷新已打开详情的版本元数据，不卸载正文或覆盖未保存设置；初次加载/更新期间不打断当前操作。安装、卸载、启停沿用原有两个 market-changed 事件刷新本地版本、角标与工作台入口。在途检查遇到安装变更会补一次读取，避免旧结果复活角标。工作台 PluginPane 的 key 包含版本，升级后已打开插件重新装载。
- `MarketPluginView.installedVersion/installed/updatable` 只由本机扫描判定，不采信 registry 中的同名状态字段。详情显示“已安装版本 / 最新版本”，不再把云端版本显示成本地版本。
- 更新确认新版声明能力，仍走原验签安装；后端成功后默认禁用。仅原来启用的插件，在读回实际版本及权限与确认快照相同后恢复启用；版本或权限变化、回读失败、恢复失败都保持禁用并提示核对，原停用项不自动启用。
- 安装先在插件根内隐藏暂存目录下载、验签及逐文件校验，再验证 manifest 的 ID/版本与签名清单相符；替换保留旧目录直到新版本扫描成功。替换/扫描失败恢复旧文件及原启用态，不先删除唯一旧副本。
- 验证：`node --test frontend/tests/plugins/market-updates.test.mjs frontend/tests/plugin-sdk/market-update-detail.test.mjs frontend/tests/project-home/market-*.test.mjs`；JDK 21 下 `PluginMarketServiceTest` 覆盖版本判定、签名及失败回滚。

- 安装：前端 POST /api/skills/market/install {id} → admin 校验 → `requireValidId`（正则 `^[a-z0-9][a-z0-9-]{1,49}$`，兼防路径穿越）→ 下载 bundle → 写 `{ai.skills.dir}/{id}/` 两文件 → `rescan()`。**重装即覆盖更新**。
- 卸载：来自插件的 skill 拒绝卸载（走插件管理）；canonical 路径校验防符号链接逃逸，只删 skills 正下方子目录。
- **安装目标目录 == 内置 skill 扫描目录**（默认 `backend/skills/`），在线安装的与内置的（listing-pathway）并列共存、同一套扫描/启停。
- 注册表离线只影响"在线广场"区块（marketError 区块内提示，不 500），本地插件/skill 不受影响。

## 安装来源展示（dev-board#1769）

- `/api/plugins/list.installationSource` 由宿主扫描计算：`local`、`bundled`、`market`。同 ID 的在线目录项不代表本地副本来自广场；本地/开发副本详情使用本地名称、作者与描述，不展示目录下载次数。
- 广场安装在验签与逐文件哈希通过后保留 `.awd-market-receipt`（原签名与文件清单）。扫描时重新验签、比对当前 ID/版本与所有文件、拒绝额外文件及符号链接；只缓存本次扫描的来源，不在每次列表请求重复读完整插件。来源是扫描快照，不是持续完整性监控。
- 开发安装会剔除外带 receipt，`.awd-dev` 优先判为本地；随包使用既有 `.awd-bundled` 标记，不等同平台签名。旧版本未保留 receipt 的已安装插件保守显示本地，下一次经广场安装/更新后才能证明签名来源。这个字段只控制展示，不授予插件权限或替代现有启停/工具审批。
- 回归：`PluginMarketServiceTest` / `PluginDevServiceTest` 与 `frontend/tests/plugin-sdk/market-update-detail.test.mjs`；覆盖本地同 ID、伪造/缺失 receipt、内容更改、额外文件、符号链接、离线显示及未安装目录统计。

## 数据模型

**插件与 skill 不入库，文件系统为准**。数据库唯一相关表 `system_setting`（config_key/value）：`ai.skills.disabled`、`ai.plugins.disabled` 各存禁用 id 的 JSON 数组，内存缓存 TTL 5s，默认全启用。

## 鉴权

写操作（启停/rescan/install/uninstall）需管理员：`X-Session-Id` 头 → userId → AdminAccessService.isAdmin（桌面单机=全员管理员）；list 类登录即可。

## 已知地雷

- 官网侧 Skill 广场在独立仓库（website/，不在本仓库），改契约要两边同步（参考 skill-marketplace 双仓 PR 惯例）；官网提交表单曾因 invalid_id 挡掉投稿，id 校验规则两侧必须一致。
- **registry 的 `icon` 字段是 emoji（如 "◆" "🚀"），前端一律不渲染它**——图标从 category 推导。渲染 `icon` 就等于把 emoji 放回界面，触全站红线。
- 分类筛选依赖后端 `MarketSkillView.category`，该字段 #198 才加。**跑在旧后端（≤ v0.8.0）上时分类会全归「其他」，这是后端版本旧，不是前端 bug**；排查前先 `curl /api/skills/market/list` 看响应里有没有 category。
- 桌面端 9696 是真实后端端口，测试市场功能别 mock 错对象。
- bundle files 白名单意味着官网新增文件类型（如图标文件）需要同时改 BUNDLE_FILES 和官网打包端。
- **Web 插件的 SDK 有四份副本**：源头 `sdk/plugin-sdk/awd-plugin-sdk.js`、官网模板 `lib/plugin-template.ts` 的 `WEB_SDK_JS`、示例 `examples/hello-web-plugin/web/awd-plugin-sdk.js`、后端 plugin-dev 骨架 `backend/src/main/resources/plugin-dev/awd-plugin-sdk.js`，必须逐字节一致（仓内三份由 `npm run test:plugin-sdk` + `PluginDevSdkParityTest` 守，官网那份靠同批 PR）；桥协议还有宿主端实现（`PluginPane.vue`）与官网模板的宿主模拟器。改协议是全部同批次的事，单改一处的表现是插件卡在「等待宿主握手」或方法回 `unknown_method`。SDK 源码**不能含反引号与 `${`**——官网把它内联进模板字符串。
- `evidence.link/list/locate`（dev-board#106）：宿主端纯函数在 `frontend/src/utils/pluginEvidence.js`（`npm run test:evidence`）；PluginPane 经 `getActiveEditor` prop 从 project-overview 拿 `{executor, fileId}`（fileId 从 executor 反查，不信 activeFile）；`evidence.locate` 带 targetId 走 `uni.$emit('awd:open-evidence-target')` 由工作台 `openFileLinkTarget` 打开。权限映射 list→`file_read`、link/locate→`editor`，不新增权限名。
- **本仓 `skills/<id>/skill.yml` 里的 `category` 字段，和这里说的 `MarketSkillView.category`（contract/litigation/compliance/… 七类 + icons.js/CategoryIcon.tsx 图标映射）是两套完全不同的东西，只是字段名撞了**：前者是 `SkillDefinition.category`，取值来自 `MatterCategory` 枚举的中文 display（如「合规监管」「争议解决」），只在命中触发词时喂 `matter.classified` 埋点用（见 `SkillRouter.java`），`SkillController.SkillView` 压根不把它序列化进 `/api/skills/list` 响应；后者是**在线 registry**（网站提交时选的 category）才有的字段，只出现在 `GET /api/skills/market/list` 的 `MarketSkillView` 里。随包本地内置的 skill（诉讼可视化、会议录音、脱敏这类，从未经过官网提交流程）在市场面板「已安装」列表里的图标走的是 `isPanelSkill` 判定出的 `ICONS.panelLeft`，根本不读 `category`——本地 skill.yml 的 `category` 值不需要、也不应该对着 icons.js 的七个英文 key 去选，对着 `MatterCategory.java` 的中文枚举值选就对了（2026-08-19 脱敏改造踩过这个概念混淆，核实后确认两者无关联）。

## 安装后的工作台入口（dev-board#1140，2026-10-08）

- `MarketDetailPane` 的 `awd:market-changed` 与左栏的 `awd:market-changed-from-sidebar` 必须同时刷新 `loadEnabledSkills()` 和 `loadDynamicPlugins()`；侧栏重新扫描成功也广播通知。此前只刷新 Skill，造成“已启用”但 rail 没入口。
- `/api/plugins/list` 包含全部插件；动态 rail 仅接纳 `enabled === true` 且无 `revokedReason` / `incompatibleReason` 的项。迟到的旧请求不能覆盖较新的启停/卸载结果；请求失败保留最后有效列表。
- 用户实际入口是交付必验项：不重载工作台，从广场安装、启用后立即看见 rail 入口，点击能打开面板；禁用/卸载应移除入口和面板。隔离安装器、SDK、单独 iframe 测试都不能替代这条路径。用户原话：“做好了，显示不出来？等于没做啊，记住这次错误，以后不要再犯。”
- 当前旧客户端重进项目可恢复快照，但只能称临时恢复；源码合并不能称用户客户端已更新。测试：`node --test frontend/tests/project-home/market-plugin-rail-refresh.test.mjs`（仓库根目录）。

## 验证

- 后端：`cd backend && mvn test`（JDK 21；SkillMarketService 有测试 seam）。
- 页面：dev 起后端(9696)+前端(5173) 从 admin 页进插件广场手测；或 `npm run test:app-e2e`。

## 腾讯会议独立分发（dev-board#1140）

源码在 `official-plugins/tencent-meeting/`：公开 PluginHost JAR + sandbox Web 面板 + `tencent-meeting-market` 技能。`build.sh` 输出真实 ZIP；由官网 `publish-plugin.mts` 受理、扫描、审核、签名上架，再同步北京已签名文件与目录至新加坡。目录更新无需客户端发版或网站部署。不要把旧内置 `tencent-meeting` 技能上架当作独立插件：旧客户端没有它依赖的宿主实现。

新插件依赖本机官方 `tmeet` CLI；同步由用户主动触发，先取元数据，打开会议再读正文。长操作使用公开 Jobs SPI，Web 每 3 秒轮询；不可降至 1 秒（插件 SPI 配额）。AI 入口先归档到项目，再以短文件引用触发独立技能；不向聊天塞入整份逐字稿。登录账号由操作系统用户共享，缓存按 WorkDeck 用户/项目区分，二者不是同一种隔离。

## 包晴天独立插件（dev-board#1249）

源码在 `official-plugins/baoqingtian/`，Java 公开 SPI + sandbox Web 工作区，最低宿主 0.60.0。复用动态 rail 与 `plugin` 标签，不新增静态入口。连接包晴天官方 PC 认证和律师业务 API；上游仓只读，不复制其实现。用户确认笔记指平台律师图文笔记，非本地私人笔记。会话按宿主用户保留于后端内存；不使用插件 localStorage 储存认证信息。

接口地雷：新增 `/note/add` 与更新 `/note/edit` 分开；编辑用 `noteId`。本人列表用 `/note/lawyer/page`；每次写入前再次校验笔记归属。`status:DRAFT` 才是草稿，`isNoteDraft:Y` 是媒体上传中标识，不能混淆。图文 `content` 是媒体引用、`description` 才是正文，编辑时必须保留媒体、类型及关联字段。构建/单测入口见插件 README；上架仍须按本页真实受理、签名、双站同步与实际工作台安装路径验收，不能把存在目录当成已交付。

**媒体上传补齐（#1249，2026-10-14）**：新建遵循当前APP的暂存→COS上传→`updateAfterUploadSuccess`链路，不能仅依赖DTO有TEXT枚举就开放纯文字新增。`description`是正文，图片`content`用分号连接，视频必须独立封面。客户端分片通过工具桥传到插件后端，不把平台签名交给页面。保存结果未知不得重新add；续传必须绑定原记录和原账号。只有回填响应与读回验证完成才显示保存成功。实际账户及Marketplace实测结果以台账为准。

## 可安装业务面板与服务设置（#1340/#1341，待发版）

搜索/语音/脱敏/诉讼可视化/日历/收藏/剪贴板/洞察改为official-plugins中的真实Web包；MarketSidebarPanel/MarketDetailPane将/api/plugins/bundled的随应用目录与在线广场合并，断网仍可装随包项。PluginBundledInstaller首次复制、保留禁用和卸载意愿，不覆盖独立同名包；desktop extraResources提供只读来源。旧voice skill合成项仅用于旧实现兼容，实际新入口按voice插件启停。PluginConnectionSettings为可信宿主设置面板，负责开发服务授权、令牌输入、OAuth与连接状态；iframe没有授权写接口。主产品插件权益与开发者SaaS付费是两条通道。

## Skill / Plugin / MCP 分类与个人连接（dev-board#1598–1599）

- 市场按对象分类：插件注册表提供 Plugin；真实 AI 方法仍属 Skill，即便由桌面面板发起。`utils/chatSelectableSkills.mjs` 排除 `text-to-speech`、`desensitize` 两个纯面板引导，并在已安装可用的腾讯会议插件工作流存在时去掉重复旧技能；不按 `sourcePluginId` 一律过滤。对话给插件提供的 Skill 标注来源。
- 左栏已安装和 Marketplace 均有 MCP 页签，条目打开设置 `nav=mcp`；整页市场的 MCP 页签与个人设置复用 `components/admin/McpConnectionsPanel.vue`。个人组对普通用户可见；设置受当前用户/账户隔离，不能改成安装级配置。
- `GET /api/mcp/connections` 同时返回脱敏连接与预置目录；保存、测试、启用分步操作。启用的自配优先，失败不回收费平台；企查查/法宝停用或删除自配会恢复官方通道，UI 必须明确确认后续平台积分。其他 MCP 停用后无调用。免除数据调用平台积分不等于 AI 模型免费。
- 凭据只写不回显；无 token 的公共连接用 `revision/saved` 判定已保存，不能用 `configured` 决定能否测试。身份切换清除草稿并丢弃旧响应；所有写请求附带加载时的 `X-MCP-Scope`，由后端拒绝跨账户排队写入；请求禁用正文日志。载入/测试失败持续显示。支持公网 HTTPS Streamable HTTP（无认证、Bearer、自定义请求头、OAuth）及桌面 stdio；高级连接契约见下。
- 验证：`node --test frontend/tests/project-home/chat-selectable-skills.test.mjs frontend/tests/project-home/market-*.test.mjs`；`cd frontend && node tests/chat-presentation-ui/mcp-connections.mjs` 使用真实 ChatInterface、市场和 AdminPane 加合成 HTTP，覆盖分类、设置直达、保存/测试/启用/官方切换、失败、匿名连接、账户切换及窄宽暗色。它不证明真实供应商或正式客户端已验收。

### MCP 高级连接（dev-board#1601–1603）

`UserMcpConnectionService` 统一保存/测试/调用，`UserMcpConfigImport` 解析 `mcpServers`/`servers`；`UserMcpStdioClient` 管子进程，`UserMcpOAuthService` 管标准发现、PKCE、加密令牌、刷新和撤销。原 Bearer 连接延迟迁移，`Connection.options` 缺失兼容。秘密存入隔离的 `.settings` 密文；env/headers 部分更新空对象保留、null 值删除。JSON preview/apply 均要求 `X-MCP-Scope`，apply 先全量验证再事务写入，不覆盖同名配置、不执行命令或网络。

stdio 测试首用或配置改变须 `allowLocalExecution=true` 加 `expectedRevision`，确认绑定确切版本；后端只有 `security.local-mode=true` 可运行。每次操作建立并清理一个进程，默认60/max180秒；账号/配置/权限guard贯穿阻塞读写。OAuth authorize/accessToken 在主服务锁外，status 不走网络；disconnect 立即本地撤权，供应商撤销在事务提交后异步执行。实际后端端口决定桌面 callback，服务器需 `ai.mcp.oauth-redirect-uri`。业务401/403不重放、不回平台收费。

验证新增：`UserMcpAdvancedConnectionTest`、`UserMcpPersistenceTest`、`UserMcpStdioClientTest`（真实进程）、`UserMcpOAuthServiceTest`（真实HTTP）与 `UserMcpOAuthControllerTest`；前端fixture覆盖JSON选择导入、命令版本确认、OAuth轮询/取消/断开与账户切换。Notion加入预置，默认oauth2；预置数量不可写死为5。
