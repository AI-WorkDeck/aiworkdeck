# sidebar-shell / 顶栏账户与统一设置页

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 账户浮层、左栏收起入口与 AI 首屏（dev-board#1417/#1418/#1419）

`AccountEntry.vue` 的账户下拉通过每实例独立 holder 加入 `overlayState`；menuOpen 同步持有/释放，退出账户或卸载也释放。原生 BrowserView 无法被 DOM z-index 盖住，仍由工作台唯一 `desktopOverlayActive` watcher 隐藏/恢复，不能让组件直接操作主进程显隐。别的浮层未关闭时不恢复网页。

左栏收起入口从 rail 底部移至展开左栏右缘靠顶部的 14×32px 窄左箭头卡；收起后卡片消失，rail 同项点击和顶栏开关继续收展。三条路径仍走 `toggleSidebar`，保留持久化及布局重算，不改变拖拽宽度。

每次 `onLoad` 进入有项目的工作台，默认调用一次既有 `toggleAiPanel` 显示 AI；无项目欢迎态仍不挂 AI。本地免登项目同样可发现入口，不等待账户请求。当前代码没有 AI 关闭状态持久化读取；默认开启不在 `onShow`、账户刷新或焦点恢复中执行，用户本次手动关闭后保持关闭；重新打开/切换项目再默认开启。深链会话先标记不恢复旧会话，不能让首开恢复抢掉指定会话。懒挂载 + v-show 保活契约不变。

回归：`ai-panel-default-open`、`sidebar-collapse`、`account-entry-account-changed`。`tests/project-home/shell-native-ui.mjs` 使用临时 profile、真实账户组件/浮层 watcher/BrowserView 注册表和合成原生网页验证遮挡、恢复与并存浮层，并保留 OS 窗口截图；不连接产品后端，也不等于正式客户端或 Windows 验收。`SHELL_UI_BASELINE=1` 从修复前基线 `9121174e1`（可用 `SHELL_UI_BASELINE_REF` 覆盖）读取旧账户组件作病灶对照。

## 顶栏头像与统一「设置」标签（2026-08-19 立，2026-08-20 并，2026-08-21 撤下拉）

> 历史：2026-09-29（dev-board#1047）头像连同下拉（我的日程 / 设置 / 退出登录）曾搬到 rail 底部的
> `AccountRailEntry.vue`，rail 底部另加一个设置齿轮直开设置标签。
> **2026-09-29 13:22 维护者要求改回顶栏（dev-board#1062）**：入口回到「活动记录」右侧的 `.header-account`，
> 组件改名 `components/account/AccountEntry.vue`，rail 齿轮撤掉，设置入口 = 下拉里的「设置」+ 应用菜单 ⌘,。
> 下文关于「设置标签」本身的契约全部仍然成立；「点头像直开设置、没有下拉」那段是 #96 时期的历史，现在是三项下拉（#205 / #899）。


rail 底部的**齿轮与用户头像都撤了**，收进顶栏右上角「活动记录」右侧的
`.header-account`：头像 `.avatar-btn`，**点击直接 `goToSystemSettings` 开设置标签，
没有下拉了**（dev-board#96）。沿革：2026-08-20 个人中心并进系统设置后下拉只剩一项
「设置」——两个入口各开一整块面板、彼此还互相跳（个人中心侧栏给管理员插一条
「系统设置」走 navigateTo，设置页侧栏又有一条「个人中心」）是用户点名抱怨过的形态；
2026-08-21 连那个只有一项的下拉也撤了，`avatarMenuOpen` / `toggleAvatarMenu` /
`.avatar-menu*` 样式 / App.vue 里菜单那两行 no-drag 全删，`check:nav` 现在断言这些名字
一个都不许回来。头像**不按 `isClientView` 收**：客户也有自己的工作记录与账号安全，
「系统」组由面板内部按 isAdmin 自己收。

- **入口**：`goToSystemSettings(opts)` → `openSettingsTab(opts)`，中栏开单例标签
  （`tabType:'admin-settings'`、`isTabVisible` 常显、直接 push 进 leftFiles 绕过
  `isFileTypeSupported`——与 market-detail / 浏览器 tab 同法）。整页跳转会把标签、
  编辑器、AI 会话整个换掉，改个 API Key 的代价是回来重开一遍文件。
  **`goToUserProfile` / `openUserProfileTab` / `tabType:'user-profile'` 全没了**，
  `check-navigation-contract.mjs` 现在守的是「头像直接指向 goToSystemSettings、没有下拉，
  且这些旧名字一个都不许回来」。
- **深链等价物**：`openSettingsTab({ nav, service })` 对应薄壳页的
  `?nav=platform&service=ocr`（网关错误提示的逃生门指着它）。标签是单例，
  已经开着时再带深链进来只改 props——所以 **`AdminPane` 里加了
  `watch: { initialNav, initialService }`**，没有它第二次深链会停在用户上次看的面板上。
  工作台里 `goToAccountPanel()`（顶栏「已连接账户」chip）也改走这条。
- **AI 聊天管理入口（2026-10-28，dev-board#1573/#1574）**：`ChatInterface` 的
  「记忆」发出 `open-settings({ nav: 'memory' })`，唯一宿主接到 `openSettingsTab`，
  不再挂侧栏内的 `MemoryBrowser` 弹窗。当前 `memory` 是个人组的「AI 记住的」
  （`KeptMemory`，保留项目 ID；较长的笔记 `MemoryBrowser inline` 在它后面），不是下文历史上撤掉的「记忆同步」配置。
  对话模式打开设置时先置 `chatCanvasOpen = true`，确保标签可见。
  「技能管理」发出 `manage-skills`，宿主 `goToPluginMarket()` 在对话模式切工作台，
  并确保 market 左栏展开；重复入口不得反向收起。插件列表本身仍是左栏，详情才是标签页。
- **应用菜单的「设置…」（⌘,）**：命令表**没动**（仍是 `app:openSettings`，
  `test:commands` 因此不受影响）；分流在 `appMenuBridge.js` 的
  `case 'openSettings'`——`state.page === 'workbench'` 时 `uni.$emit(COMMAND_EVENT,
  { verb:'openSettings' })` 交给工作台，否则照旧 navigateTo 薄壳页。
  工作台侧在 `menuCommands.js` 的 `runMenuCommand` 加了一条 `case 'openSettings'`。

**实体是 `frontend/src/components/admin/AdminPane.vue`**（`pages/admin/admin.vue` 退成
~30 行薄壳，只把 `onLoad(query)` 的 `nav` / `service` 转成 props）。侧栏分两组：

| 组 | key | 内容 |
|---|---|---|
| 个人 | `work_log` / `favorites` / `todos` / `personal_settings` | 原个人中心四栏；内容各自成组件，在 `components/userprofile/Personal*Panel.vue` |
| 系统 | `ai` / `platform` / `account` / `components` / `updates` / `telemetry` / `feedback` / `plugins` | `cloud`（团队案件库）与 `memory`（记忆同步）2026-09-05 已撤，见下 |

- **个人组的 key 刻意避开 `account`**（系统组的「账户与用量」已经占了这个 key）。
- **可见性只有 `visibleNavItems` 一处**：`desktopOnly && !isDesktop` 收起，
  `group === 'system' && !isAdminUser` 收起。后一条就是原个人中心 `checkAdminTab`
  那条规则（管理员才多出「系统设置」入口），合并后它换了长处。
- **`isAdminUser` 读不到用户时按管理员处理**：桌面单机免登下本来就没有会话缓存，
  按 false 起步会让整个系统组在首帧消失、默认面板也落空。真值由 `loadUserInfo()`
  拉 `/api/auth/me` 覆盖；转成 false 时若当前面板已不可见就落回 `work_log`。
- **`activeNav` 默认值按 `cachedIsAdmin()` 分流**（管理员 `'ai'`、其余 `'work_log'`）；
  **nav 的 v-if/v-else-if 长链链头仍是 `platform`**，个人组四条是追加在链尾的
  `v-else-if`，动链头仍然会得到「v-else/v-else-if has no adjacent v-if」的编译错。
- **系统组那三条初始加载（`loadConfig` / `loadModelCatalog` / `loadTelemetry`）收进了
  `loadAdminSections()` 并按 isAdmin 跳过**：`/api/admin/*` 对普通账号是 403，会弹
  「请用 admin 账号登录」——个人中心并进来之后非管理员也会打开这一页，不能让他一进门就吃这条。
- 侧栏顶部是**用户信息卡**（`.sidebar-user`，头像可点走 `uploadAvatar`），取代了原来的
  纯 logo 头部；`.sidebar-logo-area` 与它那条 is-embedded 隐藏规则一并删了。
- 个人组四栏的**加载时机是各自组件的 `mounted`**（它们只在被选中时渲染）。
  `PersonalSettingsPanel` 的 `beforeUnmount` 必须继续清那两个验证码倒计时——
  设置标签常驻工作台，不清会跨标签泄漏（修过的坑，契约脚本里有断言守着）。

**`pages/userprofile/userprofile.vue` 薄壳页仍在，但挂的是 `<AdminPane initial-nav="work_log" />`**
（选项 A：一条既有链接都不断）。仓里那些 `navigateTo '/pages/userprofile/userprofile'`
（项目列表页的「个人中心」按钮、应用菜单 `appMenuBridge.js` 的 `case 'openAccount'`）
**全部原样保留**，落点就是个人组第一栏。`UserProfilePane.vue` 已删除。
仓里十来处 `navigateTo '/pages/admin/admin?nav=...'`（MarketPane / MarketDetailPane /
MarketSidebarPanel / CloudAcceptDialog / api.js 的 401 兜底）同样原样保留。

## 工作台无项目态与欢迎标签（dev-board#1047，2026-09-29）（节选）

**顶栏账户入口**（`components/account/AccountEntry.vue`，顶栏 `.header-right` 最右、「活动记录」右侧；dev-board#1047 时在 rail 底部叫
`AccountRailEntry`，dev-board#1062 改回顶栏）：有无项目两态都渲染、不按 `isClientView` 收。
「已登录」= 桌面端 `accountConnected`（授权状态的组合口径，spec §5.3 的唯一判据），浏览器端恒真。未登录显示「登录」，
点击 emit `login` → `onAccountLogin`：就地 `await requireAccount({ reason: 'account' })`（dev-board#1046），不离开工作台，取消什么都不变。
**登录 / 退出后即时刷新**：入口组件自己订 `awd:account-changed`（带 `connected` 的负载先按它翻转「登录 ⇄ 头像」，宿主 `loggedIn`
跟上后以 prop 为准），工作台也订同一事件（`refreshAccountState` 重拉授权状态、余额、用户信息；mounted 挂、beforeUnmount 按引用摘，
不加活跃实例守卫）。退出走 `utils/signOut.js`（单动作，停在当前页）。护栏 `tests/account/account-entry-account-changed.test.mjs`（含「在顶栏、rail 里没有账户入口与齿轮」的宿主摆放断言）+ `check:nav`。
已登录显示头像，下拉 = 消息中心 +「账户与用量」入口（只给入口，**不摆余额数字、等级与试用剩余天数**——录屏投屏会把余额露给旁人，问题 113 / dev-board#1713；`check:nav` 断言 AccountEntry 里没有 walletText / walletTier / trialText，下拉恰好五项）+ 提醒行（原顶栏宽限 / 试用 chip 文案，`accountNoticeText`）+ 我的日程 / 设置 / 退出登录；
余额不足或有提醒时头像右上角挂一个点。下拉从头像下方右对齐展开。顶栏整条是 drag 区：`.header-account` /
`.account-entry-btn` / `.avatar-menu` 在 App.vue 的顶栏 no-drag 名单里，全屏 mask `.account-entry-mask` 在「全屏浮层」名单里。
rail 上**没有设置齿轮**：设置入口是下拉里的「设置」（`goToSystemSettings`）与应用菜单「设置…」（⌘,，`app.settings`）；
未登录时下拉不渲染，设置只走应用菜单（app-e2e J6.3 未登录分支用 `menu.onAction` 桩模拟 ⌘,）。

## 相关文件（节选）

- **admin 的「系统配置」分区（nav key `config`）已整体撤掉**（2026-08-18）。它到最后只剩两样东西，
  各自都有更该待的地方：① OpenRouter 的 Key 与地址 → 「AI 功能设置」的供应商单选下面、
  **选中 OpenRouter 那一档才渲染**（形制同跨境同意块）；② 界面语言 → **设置页「个人 → 账户与安全」**（2026-08-20 前叫「个人中心 → 设置」）
  （语言是每个人自己的偏好：storage 权威源、人人可改、不要 admin 权限，摆在「系统管理」下面
  本身就是错的分类）。`admin.externalTitle` 文案随之改成「OpenRouter 接入参数」，
  七家非 AI 服务的指路条 `externalMovedNote` 挪到 AI 面板底部，`admin.navConfig` 键已删。
  **撤这个分区要一起改的三处**：`navItems` 去掉那一项、`activeNav` 默认值改成 `'ai'`
  （原默认就是 `'config'`，不改会得到一个默认打开却空白的页），以及**把 `v-if` 链头接上**——
  面板是一条 `v-if`/`v-else-if` 长链，删掉链头那块会让编译期直接报
  「v-else/v-else-if has no adjacent v-if」，现在链头是 `platform`。
  app-e2e J7 的 admin 断言文案也从「系统配置」改成了「系统管理」（左侧导航卡标题，不随分区增减变化）。
- **「团队案件库」（nav key `cloud`）与「记忆同步」（nav key `memory`）两个分区 2026-09-05 整块撤掉
  （dev-board#440）**，连同 2026-08-18 才加的那张 `.cloud-help-card` 空态说明卡。那张卡当初是为了
  回答「这三个框到底填什么」；现在的答案是**律师根本不该看见那三个框**——他用自己的 AI WorkDeck
  账号就有官方案件库，自建部署由 `cloud.collab.base-url` 指过来，记忆同步远端直接调
  `POST /api/memory-sync/{repoKey}/remote`。后端能力一字未砍，配方在 `deploy/web/README.md`。
  撤这两块动到的地方与上一条「撤分区要一起改的三处」同款，外加：`cloudForm`/`memoryRepos` 等 data、
  `cloudServerUrlIsHttp` computed、`onNavTap` 里的两个分支与 `wasAlreadyOnMemory` 守卫、
  `api.js` 六个导入、`.cloud-*`/`.memory-*` 样式、两语言各 56 个 i18n 键。
  护栏：`tests/project-home/audit-rf-fe2-batch.test.mjs` 里原来钉「记忆同步页防重拉」的那组
  已改钉仍在的 `account` 分支。
- admin 的「AI 功能设置」面板（nav key `ai`）是 AI 模型设置的唯一入口。**2026-08-21 起产品只有
  官方版（dev-board#98）：前端不露 BYOK，后端分支与设置键原样保留**。面板里只剩
  默认/辅助/子 Agent 三个模型下拉（清单来自 `GET /api/ai/models`，前端不许硬编码）、网络区域三选一
  （auto/境内/境外，附判定依据）、跨境传输同意勾选（原来只在 AWD_CLOUD 下显示，现在恒显示）。
  **供应商三选单、OpenRouter Key/Base URL、本地 Ollama 地址/模型名都从 `AdminPane.vue` 删掉了**
  （连同 `aiProviderOptions` / `onPickProvider` / `accountOutOfCredits` 与对应 i18n 键）。
  兜底：后端回来的 `form.ai.activeProvider` 不是 `AWD_CLOUD`（老用户以前切过）时，
  面板顶部渲染 `legacyProvider` 提示条 + 「切换到官方通道」（`switchToOfficialChannel`：
  置 AWD_CLOUD 走既有 `handleSave`）。`handleSave` 因此返回布尔值，失败时把 activeProvider 还原。
  **`form` 不再带 `external` 与 `ollama*` 字段**——`AdminConfigController.toSettingsUpdates`
  对 null/缺省字段跳过不写（`putIfPresent`），老用户库里的 key 不会被清空；空串才是「显式清空」。
  契约与键名见 ref/ai-chat/models-and-providers.md 与 licensing-billing.md。
- admin 的「平台服务」面板（nav key `platform`，**非 desktopOnly**）是七项外部服务的档位入口
  （平台服务网关 P5）。**2026-08-21 起只有官方版：「使用自己的 Key（高级）」折叠区与七家 21 个
  BYOK 凭证表单整个删掉**（`platformByokOpen` / `togglePlatformByok` / `hasByokCredentials` 一并走），
  面板里也没有「保存配置」按钮了（只剩即时写库的档位下拉与自带保存的花费提醒）。
  档位只露 platform / local 两档（local 是 ASR 的本地隐私档，要留）；生效值若是 byok
  （老用户、或非 local-mode 下后端把 platform 解析成 byok），`platformServiceRows` 会把它
  补进下拉清单让它显示出来，**不让界面空白**（`platform.tierByok` 键因此保留，向导也在用）。
  `initialService` prop 宿主仍会传，但深链 `?nav=platform&service=ocr` 现在只落到面板本身。
  三处必须一起看的约束：
  ① 当前档位一律读 `GET /api/platform-services` 的 `provider`（后端解析后的**生效值**），
     不要按凭证是否为空去猜——存量机器上这两件事经常对不上；
  ② `platformAvailable=false`（团队服务器/云端实例）时「平台代采」这个选项**整个不出现**并给说明，
     不是摆一个置灰项（决策 D5）；
  ③ 档位切换**立刻写库**（`POST /api/platform-services/{service}/provider`），不跟着「保存配置」按钮走；
     面板里已没有走 `handleSave` 的字段。
  服务的展示元数据（名字/描述/本地档就不就绪）在 `frontend/src/config/platformServices.js`，
  文案在新命名空间 `locales/{zh-CN,en-US}/platform.js`（首启向导步骤 2 与本面板共用）。
- 首启向导（`pages/wizard/wizard.vue`）步骤 2 已从「OCR / 语音 / 企业数据」三组共 9 个输入框
  换成「平台服务总览 + 就地连接账户」，**默认展开**（这一段的意义就是让用户看见「其余七项不用配」）。
  它**不拦提交**：没连账户照样能完成设置，向导只拦 AI 供应商那一项（既有行为）。
  e2e 的 J1 钉死了这个形态（`平台服务` 在、`AccessKey`/`企查查 Key`/`Tushare Token`/`北大法宝 Token` 不在）。

## 已知地雷（节选）

- 桌面端内置 Microsoft Office 插件一键安装（`dev-board#71`）：主进程服务 `desktop/main/services/office-addin-service.js`（由 `registerOfficeAddinIpc` 注册 5 条 `checkba:office-addin-*` IPC 并校验 `mainWindow.webContents.mainFrame` 调用来源），打包期由 `desktop/scripts/prepare-office-addin-manifests.mjs` 按品牌各启用站点原子生成 `resources/office-addin/manifest-<site>.xml`（`ids.office` 缺省时跳过生成、`build-record.mjs` 的 `requiredParts(brand)` 放行）。前端卡片 `frontend/src/components/settings/OfficeAddinSection.vue` 挂在 `AdminPane.vue` 的 `components` 分区顶部，`tools.officeAddin`（「工具 → 安装 Office 插件…」）经 `app:openSettings:components` 直达；`PersonalSettingsPanel.vue` 的旧下载行保留独立安装包兜底并新增直达管理入口，三处入口统一受 `HAS_OFFICE_ADDIN` 门控。红线：① macOS 被动 `getStatus()` 无论装前还是装后重启一律只读 `office-addin-state.json`，绝不探测 `~/Library/Containers`（防 WWDC23 10053 授权重置导致打开设置即弹 TCC 窗）；② 覆盖/删除前先核对 `<Id>` 确属本品牌且非符号链接，异源/损坏文件与符号链接保留并报错，同时安全清理同 `<Id>` 且指向本品牌站点的旧手动 `wef/manifest.xml`（指向 `localhost` 等别处的 `wef/manifest.xml` 保留，与 Windows 一致）；③ 授权被拒不回滚已成功宿主并记住 `pendingAction`（卸载被拒重试仍为卸载不回装，普通失败重试亦按 `lastFailedAction` 记住上次动作），「去系统设置授权」只开「隐私与安全性」绝不劝开完全磁盘访问，「手动添加」打开上级目录时提示新建 `wef` 文件夹再放入；④ Windows 注册表读取一律走 `reg.exe export` UTF-16LE（中文用户名无损），安装前先用 `reg add <项> /f` 建好空项再读（不依赖中文 GBK 或多语种 `reg.exe` 报错文字，不覆盖已有他家键值），卸载时读不到仍按失败处理不建空项，键值指向别处时不动并在界面说明，清理旧独立安装程序前三项核对；⑤ 多站品牌未选站前不默认国内站并说明切站会断开账户清除授权，20 语种位于 `frontend/src/locales/<locale>/officeAddin.js`。
- admin 页有「数据统计」分区（nav key `telemetry`）：匿名使用统计两开关 + 本地统计页，
  API 见 api.js 的 getTelemetrySettings/updateTelemetrySettings/getTelemetrySummary。
  页面路由埋点在 App.vue onLaunch 的 uni.addInterceptor（唯一收口，别在 50 处调用点逐个埋）；
  面板切换埋点在 panelSwitching.js 的 toggleLeftPane（区分 staging/收展/切换三分支）。
