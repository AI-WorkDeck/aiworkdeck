# sidebar-shell / 欢迎页、无项目态、对话模式与随手工作区

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 欢迎页侧栏缺省与展开（dev-board#1374，2026-10-21）

未保存 `awd_sidebar_collapsed` 的无项目窗口缺省收起左栏，已有项目缺省展开；显式布尔偏好优先。
`loadSidebarCollapsed(uni, !hasNamedProject)` 统一处理缺值、坏值和读取失败。独立文件仍收起，
`?pane=files` 的明确资源管理器意图继续覆盖默认值；#1582 后 `?pane=projects` 改开欢迎目录，空左栏保持收起。点击不同 rail 面板从收起转为展开时，
也走 `toggleSidebar`，确保持久化与编辑区 resize；切换不改变中间的欢迎/文档标签。
插件广场的已安装、Marketplace 两组各占可用空间并独立滚动，组头与搜索保持可见；收起一组后另一组填满。
验证：`sidebar-collapse.test.mjs`；隔离 Vite + 合成 API 的 `welcome-sidebar-ui.mjs`，不连接真实后端。

## 工作台无项目态与欢迎标签（dev-board#1047，2026-09-29）

规格：`docs/superpowers/specs/2026-09-29-defer-login-welcome-tab-design.md` §3 §4 §6。启动落不带 `?id=` 的工作台外壳，
此前这是一个没设计过的半空壳（十来个面板带 `projectId=null` 空转、偶发 `/api/projects/null/...`），现在有明确边界。

**判据只有一个**：计算属性 `hasProject`（`projectId` 非空且是数字）。纯函数与名单在
`pages/project-overview/noProjectShell.js`（零依赖，`NO_PROJECT_PANE_KEYS` / `isPaneAllowedWithoutProject` / `workbenchStorageKey`）。

| 区域 | 有项目 | 无项目 |
|---|---|---|
| rail 上半 | 现状 | 只剩可用全局面板：插件中心、日程（+ 被停到左栏的剪贴板）；项目目录入口移至顶部与欢迎页（#1582），动态插件不上 rail |
| rail 底部 | 暂存区 / 版本 / 成员 / 反馈 | 反馈（账户入口与设置齿轮 dev-board#1062 撤出 rail） |
| 左栏面板 | 现状 | 只挂 `calendar`（读全局事项）/ `market` / `clipboard` / `dd-client`；`toggleLeftPane` 将旧 projects 入口转欢迎目录，其余项目面板继续拦截，默认面板 `null` 并收栏（#1582） |
| 中央 | 标签 | 标签；「启动时显示欢迎页」开着就自动开欢迎标签，关着停在空态（一行提示 + 「打开欢迎页」链接） |
| 右栏 AI | 现状 | **不渲染**（`v-if="aiPanelMounted && hasProject"`，`toggleAiPanel` / `resolveChatInterface` 直接返回并提示）——会话按项目隔离 |
| 顶栏 | 项目名切换器、协作 chip、负责人一行；右上角账户入口 | 应用名；AI 开关、截图、工作记录三个按钮不渲染；右上角账户入口照常（dev-board#1062） |
| 暂存区 | `ensureStagingFolder` | 不调用（它留在 `onLoad` 的 `query.id` 分支里，`check:nav` 守着） |
| 底栏 / 右栏停靠 | 现状 | `panelDocks` 只留剪贴板（收藏夹 / 语音 / 依据都挂在项目上） |
| Cmd+P | 快速打开 | 打开左栏「项目」面板（QuickOpenPanel 不挂载） |
| 存储键 | `project_${id}_leftPaneKey` / `_activeTabsByMode` | `global_leftPaneKey` / `global_activeTabsByMode`（此前写的是 `project_null_*`） |

实测（2026-09-29，隔离后端 + 无头浏览器，启动 → 欢迎 → 访问码弹层 → 关欢迎页重启 → 空态链接重开）：全程 59 个请求、零个 `/api/projects/null/`（项目级请求只有「项目」面板对已存在项目拉成员的 `/api/projects/{1,2,3}/members`）。窗口标题「欢迎 — AI WorkDeck」，
`activityTracker` 收到的 projectId 是 `undefined`（JSON 里省略），不是字符串 `"null"`。

**欢迎标签**（`components/welcome/WelcomePane.vue`，方法组 `pages/project-overview/welcomeTab.js`）：
- `tabType:'welcome'`、id `'welcome'`、单例（左右两窗格任一边开着就只激活），直接 push 进 `leftFiles/rightFiles`，
  形制同 `admin-settings`。`'welcome'` 在 `fileKind.js` 的 `NON_FILE_TAB_TYPES` 里，id 非数字——`isContextEligibleTab` 恒 false，
  不当活跃文档、不能拖进 AI 上下文；标签图标 `GLYPHS.welcome`。左右两条 `v-else-if` 渲染链各一份。
- 结构：品牌标题 / tagline / lead（取 `onboarding.unlock.brand.*`，即 `brand/aiworkdeck/copy.json` 的逐字副本，不自创）→
  **开始**（新建项目文件夹 / 打开已有文件夹 / 打开文件…（以所在文件夹入项目并打开该文件，同菜单 `file.openFile`；与打开文件夹同受 `isDesktopFs` 门槛，dev-board#1059）/ 从团队案件库取一份案卷 / 加入或创建团队（团队服务器设置） / 凭访问码进入案卷）→
  **最近**（最多 8 条，最近打开优先、不足按最近活动补齐，规则在 `components/welcome/welcomeRecent.js`；「更多…」开左栏「项目」面板）→
  **上手指南**三张卡（官网 `/start`、`/showcase`、`/plugins`，在工作台内置浏览器标签里开）→ 底部「启动时显示欢迎页」+ 匿名统计提示。
- 动作归宿：新建 / 打开文件夹 / 打开文件先 `flushBeforeLeaving()` 再 `runCommandById('file.newProject' | 'file.openFolder' | 'file.openFile')`（与菜单「文件」同一条命令）；
  取案卷是同一个 `CloudAcceptDialog`；连接团队服务器 = `openSettingsTab({ nav: 'team' })`；访问码 = `components/account/ClientAccessCodeForm.vue`
  （与登录页「客户」tab 共用，按 `mode` 分两形态）。`mode="login"`（登录页、浏览器端欢迎标签）：api.js 的 `clientLogin`，
  打的就是页面所在的服务器，成功后 CLIENT 进 `?id=<projectId>`。`mode="portal"`（桌面端欢迎标签，**dev-board#1050 定稿契约**）：
  不登录本应用、不经本机回环后端，只收一个访问码，用系统浏览器（`utils/externalLink.js` 的 `openExternalUrl` → `host.shell.openExternal`）
  打开 `{portalBase}/client/#code=<码>`；`portalBase` 是弹层打开时经 `GET /api/cloud/official` 取的 `serverUrl`（后端
  `cloud.collab.base-url`），界面不显示、不给改。**码放 fragment 不放 query**（不随请求发给服务器、不进日志与 Referer），
  门户页读 hash 预填后自己清掉。拼地址的纯函数是组件里导出的 `clientPortalUrl`；取不到根地址时显示 `welcome.portalUnavailable`，不拼假地址。
  原来那套「可编辑的案件库服务器栏 + 直接 POST 远端 client-login」已撤。
  进项目走注入的 `leaveWorkbench`。CLIENT 只看得到 Recent 与访问码入口。
- **先试一件事**（dev-board#2750，`components/welcome/FirstTasks.vue` + `firstTasks.js`，执行在 `pages/project-overview/firstTaskRunner.js`）：
  没有自己的项目、不是客户、没打开项目时出现三行（审合同 / 查法规 / 扫描件转 Word）。点一下在随手工作区里跑，走原有的对话、编辑器与识别文字，不另起一套。
  做过自己的事、三件都试过或点 × 后不再出现，只记本机键 `awd_first_tasks`，不上报。地雷：
  ① 合同那条必须等 `getLibreExecutorMap()` 里有这份文件再发送，早发 AI 读不到文档，会反过来让用户检查编辑器；
  ② 下一步按钮只在 `menuState().lastAnswerOk` 或真的多出一份 Word 时出现，报错、取消都不出；
  ③ 请求文案刻意不含 contract-review 的触发词（整份审查要好几分钟）、只要最关键的几条出处（每次查法条都是付费调用），非中文版写明准据法
  （不写时 AI 实测给纽约州法合同引了中国民法典）。改文案要拿真模型重跑一遍，看时间、花费和出处。
  ④ 登录口径与对话框同一个判断（`requiresAiAccount`）：用自己的 AI 或本机模型时，审合同不要求登录官方账户；查法规与扫描件仍先登录，因为用的是官方账户的服务。读不到配置就照旧先登录。
  示例文件在 `backend/src/main/resources/samples/`（内容全部虚构），由 `scripts/samples/` 生成，`POST /api/projects/{id}/files/sample` 落进工作区。
  **示例文件从不自动删**（取消识别、没出结果也留着；识别的上传提示要服务端先读到文件才知道问不问，所以做不到先问后放）。重试只认上次自己建的编号
  （`madeSamples`，本窗口内存）：没打开、没改名、还在原项目，服务端再核对名称和内容都没动才复用（`reuse` + `reuseName`）；回包到了前端用同一组条件再核一次，任一项不确定就另建一份。不按名称或内容去认。
  换到别的文件时，没改过的示例要求当场从输入框清掉（`watch 'currentActiveTab.id'`），用户改过的字不动。
- 「启动时显示欢迎页」本机键 `awd_welcome_show_on_startup`（默认开）；匿名统计提示只在 `/api/telemetry/settings` 任一开关为真时出现，
  点击开设置的 `telemetry` 栏，「×」关掉后写 `awd_welcome_telemetry_notice_dismissed` 不再出现。
- 入口：无项目态启动自动开；菜单「帮助 → 欢迎」（`help.welcome` → `wb:openWelcome` → `menuCommands` 的 `openWelcome`）；空态链接。

## 对话 / 工作台双模式与随手工作区（dev-board#1479，2026-10-26）

- **单壳正交双模（`对话 | 工作台`）**：`project-overview.vue` 顶栏 `.header-center` 提供 `.mode-switch-capsule`（`viewMode: 'chat' | 'ide'`，在 `App.vue` 登记 `no-drag`），纯逻辑在 `pages/project-overview/chatMode.js`（`STARTUP_ENTRY_MODE_KEY = 'awd_startup_entry_mode'` 默认 `'welcome'`，`VIEW_MODE_STORAGE_KEY = 'awd_last_view_mode'`）。切换模式只在 `project-overview.vue` 内改布局状态，不调 `uni.reLaunch`，不卸载 `ChatInterface`（SSE 流不断）与 `LibreOfficeEditor`（LOWA `<webview>` 保活）。
- **欢迎页快速入口（`WelcomePane.vue`）**：保留欢迎页为默认首屏，顶部新增 `.welcome-quick-chat` 输入框与快捷胶囊（`进入随手对话` / `新建空白文稿` / `新建 Markdown`），emit `start-chat` / `quick-create-doc` 交宿主切入 `chat` 模式。**项目已打开时**（`currentProjectId != null`，即 `hasNamedProject`）按钮与占位改说「在本项目新建对话」，宿主 `handleWelcomeStartChat` 先 `handleChatSidebarNewChat()` 再发送，不续到项目里正在进行的对话（问题 13，dev-board#1713）。
- **随手工作区（`Project.SCRATCH = "SCRATCH"`）**：无项目态切入 `chat` 模式时，宿主调 `ensureScratchProject()`（`POST /api/projects/scratch` → `ProjectService.getOrCreateScratchProject`）幂等获取每用户唯一的隐形托管项目（`versionOptOut = true`，在 `getUserProjects` / 律所目录 / 冲突检索中过滤隐藏），原地绑定 `projectId` 并拉取会话与文件。顶栏与侧栏提供「整体转为新项目」（`POST /api/projects/{id}/promote` → `ProjectService.promoteScratchProject`），原地将 `SCRATCH` 转为 `BLANK` 并解除 `versionOptOut`，文件与对话历史零迁移保留。弹窗预填当前对话标题，取不到回落项目名，项目名只是临时项目默认名时留空（`chatMode.js` 的 `promoteScratchDefaultName`，问题 19）。
- **轻量侧栏与按需画布（`ChatModeSidebar.vue`）**：`chat` 模式下隐藏 `.left-rail` 与 `.sidebar-left`，左侧挂载可折叠 `ChatModeSidebar.vue`（近期对话、当前工作区文稿 `+ Word` / `+ MD`、跨项目调取树 `getMyProjects` + 按需展开 `getProjectFiles(id, null, true)`）。`.workbench-main` 通过 CSS flex `order` 将 `.side-panel-ai` 置左、`.content-area` 置右：无打开文档时 `.side-panel-ai` 居中流式（`max-width: 840px`），`.content-area` 零宽隐藏保活；打开/新建文稿或 AI 产物时 `chatCanvasOpen = true` 自动展开右侧画布（标签栏附「收起画布」按钮）。
- **验证**：`frontend/tests/project-home/chat-mode.test.mjs`、`npm --prefix frontend run check:nav`、`npm --prefix frontend run check:emits`、`Backend ScratchProjectAndCrossProjectReadTest`。

## 随手工作区文件改名刷新（dev-board#1587）

`ChatModeSidebar` 的文件列表来自独立 `chatWorkspaceFiles`，不依赖 `FileTree.allFiles`。AI 的 `refresh_files` 在对话模式同时调用 `loadChatWorkspaceFiles`；加载器按请求序号与项目 ID 丢弃迟到结果，并沿 `handleFileRenamed` 更新左右已开标签、窗口标题与当前文档上下文。不能只刷新 FileTree，否则 AI 已改名但左侧仍显示旧名。回归 `file-rename-sync.test.mjs` 覆盖文件树挂载/未挂载、Word/PPT/Excel/PDF/Markdown 名称同步与跨项目迟到响应；这是合成清单的真实方法执行测试，不替代正式客户端模型调用与编辑器保存重开验收。

## 2026-11-03 临时项目转存（dev-board#1656）

SCRATCH 展示统一为「临时项目」，复用既有对话模式身份。「复制到已有项目…」打开复制对话框，选择文件/对话及已有项目后复制，保留原件；成功后回执，失败保留选择以重试。「整体转为新项目」是另一件事：同一个临时项目原地改名、改类型，不复制。Office 插件默认选择同账户 SCRATCH，不按名字迁移旧项目。前端项目主页套件 1981 条、插件 847 条及两者构建通过；复制服务接口与边界见 ref/mobile-sync/cloud-catalog.md。

## 随手工作区转存弹窗（dev-board#1739）

`ScratchTransferDialog` 的文件与会话复选框必须用 `<component :is="'input'" type="checkbox">` 配显式 checked/change，不能写普通 `<input type="checkbox" v-model="数组">`：Uni H5 会改成仅支持文本类型的 uni-input，暴露内部 ID 且无法选择，确认按钮一直禁用。原生控件样式使用专属 class，不能用 input/button 标签选择器（同样会被 Uni 改写）。目标项目复用 `AwdSelect`，内容按文件/对话分组，选中数量可见；空目标/空选区/保存中禁止提交，保存失败或复制失败保留选择。焦点在弹窗内循环，下拉 Escape 先关菜单，之后再退出弹窗。

回归：`tests/project-home/scratch-transfer.test.mjs`（真实 Vue 选择与提交、错误重试、防重复、保存前置），另需真实 Uni H5 验证 checkbox 类型和确认可用，普通 Vue/JSDOM 无法单独复现标签改写。2026-11-16 本次旧版真实 H5：7 个文本输入显示 ID、0 个 checkbox、选项目后确认禁用；新版 7 个原生 checkbox，选择后合成 HTTP 收到精确文件/对话 ID，亮暗/窄窗长名/RTL/键盘通过。隔离 HTTP 回执不是实际生产文件复制或正式安装包验收。

## 欢迎页模型选择（dev-board#1684）

`WelcomePane` 快速输入区复用 `ModelSelectorDropdown` 与 `fetchAiModels`，初次目录请求传 `accountPrompt:false`，用户主动展开才允许账户提示。欢迎页无项目时聊天实例尚未挂载，因此显式选择随 `start-chat` 的 `model` 交宿主；宿主等待 `ChatInterface` 后先调既有 `selectModel`（持久化及视觉提示），再发首条消息。未显式选择不覆盖聊天默认选择。下拉在欢迎页滚动内容内展开，避免浮层被裁切。回归 `frontend/tests/project-home/welcome-model.test.mjs` 覆盖真实 Vue/JSDOM 组件点击与首条消息选模顺序；不替代正式 Electron 发布验收。
