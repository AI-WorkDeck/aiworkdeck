# sidebar-shell / 外壳模型、侧视图保活与冷启动

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 面板切换状态机

**外壳模型（dev-board#2055，2026-12-07 起，规格 `readiness/specs/S1-shell-model.md`）**：焦点窗格的活跃标签是唯一事实源。纯函数在 `pages/project-overview/shellContext.js`：
有工作区视图的插件标签是「上下文」（`isContextPlugin`）——左栏显示它的侧视图，没有侧视图就收起（不留空标题）；文件 / 欢迎 / 设置等其它标签把残留的上下文插件面板换回上一个工具面板（`lastCorePaneKey`）。
工具面板（资源管理器、搜索、版本、插件中心、暂存区）与只有侧视图的插件不随标签动。rail 只高亮一项：`railActive` = 打开着的工具面板，否则当前上下文（面板收起也照亮）。
`panelSwitching.syncShellToActiveTab` 在焦点标签变化、恢复后、插件清单到达后各跑一次；外壳自己收起的（`shellAutoCollapsed`）换到有面板的上下文再展开，用户手动收起的不动、不改收起偏好；对话模式与客户视角不参与。
rail 点插件 = 聚焦或打开它唯一的工作区标签，再点一次只收起。`reconcilePluginTabs` 先把旧 `calendar` 标签迁成 `plugin-calendar`，再保证两窗格合计每个插件只一个标签（左侧优先）；全局插件标签在无项目态也恢复（`'plugin'` 不在 `PROJECT_ONLY_KINDS`）。
这推翻了 #394/#1493「切标签不动左栏」的旧规则，但文件标签映射到上一个工具面板，改文档时左栏照旧不动。回归 `tests/project-home/shell-context.test.mjs`。
**插件侧视图保活与骨架屏（S1b）**：插件侧视图不再在 `.sidebar-content` 的分支链里按 key 重建，而是在其后的保活池 `sidePluginPool`（最近 4 个，`touchSidePool`）里各挂一个 `PluginPane`，`v-show` 只显示当前那个；池在收起 `v-if` 之外，收起再展开、切到别的面板再回来都不重建 iframe。池显示时 `.sidebar-content` 只 `v-show` 隐藏，FileTree 等照旧常驻。`PluginPane` 每次新会话（`initializeAuthorization`）先显示内联骨架屏（`.plugin-skeleton`；不引组件，插件 SDK 的源码求值测试不认 components），插件发出第一个桥调用或 1.5 秒（`SKELETON_MAX_MS`）后撤掉，不再只显示「正在核验插件状态…」一行字。回归 `tests/project-home/side-view-keepalive.test.mjs`。

**外壳优先冷启动（S2a，规格 `readiness/specs/S2-cold-start.md`）**：桌面端冷启动的大头是内置后端 JVM（Spring 约 5.3 s，异常退出后 H2 锁等待再加约 2.5 s，见 dev-board#2075）。本机显示过工作台（存在 `awd_rail_plugin_cache`）时，`launch.vue` 首次 boot 判定为桌面后直接 `reLaunch` 进工作台，原来的探针与死线（现 120 s，见下）搬进 `pages/launch/shellBoot.js` 的共享等待（`startBackendWait` / `backendWait`）；首次安装与失败后的「重试」仍走原来的进度条等待。等待期间渲染层发给后端的请求由主进程 `backend-request-gate` 暂扣（不报错），状态栏 `BackendHealthStatus` 显示启动中。等待超过 15 s（`SHELL_SLOW_START_MS`）在顶部出一条平静提示「仍在启动（更新后首次启动可能更久）」+ 详情（`workbench.shellStart.*`，voice 插件打包了 workbench 命名空间，改词条要重建 voice）；等待落空 → `leaveWorkbench('/pages/launch/launch?failed=1')` 回原失败页；成功后才做原来在启动页做的本机工作区选择检查。rail 在插件清单到达前画上次的插件（`railPluginCache.js`，只存画按钮所需字段，不存入口 URL、权限、工具），带 `.is-pending` 置灰；点它只记下（`pendingRailKey`），清单到达且仍含该插件才重放，停用/吊销的插件永远不会从缓存打开。缓存只进 `railDynamicPlugins` → rail，侧栏保活池、标签与桥都只认实时清单。回归 `tests/launch/shell-boot.test.mjs`、`tests/project-home/rail-plugin-cache.test.mjs`。

**启动慢时自愈（dev-board#2364）**：探针 `getLicenseStatus({ timeout: 5000 })` 每次自带 5 s 超时（`waitBackend` 的 `probeTimeoutMs` 再兜一层），死线改为与桌面端后端启动超时一致的 120 s（模拟 ARM ×8）。原因：后端启动期间主进程 `backend-request-gate` 暂扣请求，不带超时的探针一次就能吃掉约 60 s。启动页处于失败态时，`utils/localServiceRetry.js` 的 `createLocalServiceRetry` 订阅 `host.backend.onHealthChanged`，并在每次失败后查一次 `host.backend.getHealth()`；本地服务变为 healthy 就原地重跑 `boot()`。规则：每段 healthy 只给一次机会，冷启动 starting → healthy 也算；任何非 healthy 都会作废这次机会；boot 进行中不重跑；重跑失败就回失败页，等下一次 down → healthy；卸载时退订。启动页没有输入框，所以重跑不会丢输入。欢迎页的 Recent 和模型清单用同一个 helper，延迟 1.5 s 重载一次，手点「点此重试」照常可用。浏览器没有 `host.backend`，不做自动重试。`watchLocalServiceRecovery`（C34）不处理 starting → healthy，所以这里没有用它。回归 `tests/launch/shell-boot.test.mjs`、`tests/project-home/welcome-tab.test.mjs`。

## 页面路由（frontend/src/pages.json，全部 navigationStyle: custom）（节选）

**identity（本机工作区选择，2026-08-05）**：单机免登下所有请求解析为同一个「本机用户」，老安装的库里常有多个历史账号（admin 往往是空壳，真实数据在用户自己注册的账号名下）。后端 `LocalIdentityService` 按数据量解析，多个账号都有数据时不猜，`GET /api/local-identity/status` 回 needsSelection，launch 页据此分流到 identity 页；选定经 `POST /api/local-identity/select` 持久化到 SystemSetting，之后不再出现。补救入口在 admin 页「账户与用量」的「本机工作区」卡（候选 >1 才渲染）。
**IDE 化体验对齐第二轮（2026-07-31，同分支）**：① 启动直达——login 页 `tryAutoResume()` 存储会话有效即 reLaunch 上次项目（`utils/recentProjects.js` 的 `checkba_last_project_id`），登录页只在会话失效时出现（**PR-A 去登录后这条只对浏览器访问团队服务器有效**：桌面端启动链已改为 launch 页分流，直达逻辑迁到 `launch.vue`，登录页在桌面端不再出现）；② 桌面应用菜单 `desktop/main/app-menu.js`（文件→打开文件夹 Cmd+O/打开文件/新建项目文件夹/最近打开动态子菜单；编辑菜单是 editMenu role，删了它 mac 输入框 Cmd+C/V 全灭；窗口菜单刻意无 close role——Cmd+W 留给渲染层关标签），动作经 `checkba:menu-action` 到 App.vue 全局处理器（`utils/ideOpen.js` 共用流程）；③ overview 键位 Cmd+P（`QuickOpenPanel.vue` 快速打开，document 捕获段拦键：uni input 不透传 keydown）/Cmd+W 关活跃标签，焦点在 LOWA webview 内收不到属已知边界；④ 顶栏项目名旁最近项目切换器（`.project-switcher`/`.switcher-menu`）与工作状态点（`.work-status-chip`，复用 `checkAdoptConflict` 的 /status，working/onDraft 才渲染）；⑤ 窗口标题「文件 — 项目 — AI WorkDeck」（watch activeFileIdLeft/project.name）；⑥ 拖文件夹到窗口（App.vue capture 段 drop，单目录才接管，`fs.getPathForFile` preload helper）与 macOS open-file 事件（main.js `dispatchOpenPath`，窗口未就绪先存后发）都走 open-local。文件树方向键导航有意缓做（全局拦方向键与编辑器输入冲突）。

**服务器维护（dev-board#3198）**：工作台状态栏与登录页用 `MaintenanceStatus.vue` 显示维护句；浏览器在维护期间打开时登录页不清会话，恢复后 `tryAutoResume()` 自动进入。规则见 `.claude/agents/ref/eng-infra/server-maintenance.md`。
