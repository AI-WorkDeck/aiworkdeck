---
name: sidebar-shell
description: 侧边栏与工作台外壳领域。任务涉及左侧 rail/左栏、工作台四列布局、面板切换、页面路由与页面栈、设置入口、project-overview.vue 结构、CSS 体系时，先读本文档再动代码。
---

# 侧边栏与工作台外壳 领域地图

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：职责边界、离开工作台前落盘、面板切换、页面路由与术语表、页面栈多实例守卫、通用地雷与验证命令。单个功能的说明与清单在 `.claude/agents/ref/sidebar-shell/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 sidebar-shell.md 某一节」而这里没有时，用小节名、组件名或卡号搜：`grep -rn "关键词" .claude/agents/ref/sidebar-shell/`。标「（节选）」的是同一节拆开的一部分；正文里的「见下面某节」同样按名字搜。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制；「页面路由」一节由 `check-navigation-contract.mjs` 读取，不要搬走或改标题。
- `brand.md`：前端的产品名、logo、配色、卖什么都来自品牌目录 `brand/`。改文案、图标、配色、购买入口前先读。红线：前端源码不写产品名、我们的域名或品牌色（写 `[[brand]]` 等令牌）；面板不带产品名，改了面板用到的文案要 `npm run build:plugins`；改完看默认、`acme`、`onesite` 三个品牌。

**外壳骨架**

- `shell-start.md`：外壳模型、插件侧视图保活池与骨架屏、外壳优先冷启动、启动慢时自愈。红线：侧视图用 `v-show` 保活、不按 key 重建 iframe；启动探针必须自带超时，死线与桌面端后端启动超时一致（120 秒）；boot 进行中不重跑，每段 healthy 只重试一次。
- `rail.md`：`LEFT_SIDEBAR_PLUGINS`、rail 顺序与溢出、各入口的来历、`migrateLeftPaneKey`、收展。红线：rail 顺序只有这个数组一个出处；删或改 key 必须同时进 `migrateLeftPaneKey`，否则左栏停在「加载中…」；`PANEL_SKILL_IDS` 要手工补 `meeting-recorder`；两区内按钮禁止 flex 压缩，`.left-rail` 整体不加 overflow 裁剪。
- `panel-dock.md`：`panelRegistry.js`、三个 dock、状态与持久化、rail 排序与整理模式、加一个可停靠面板的步骤。红线：注册表不许 import Vue / uni / i18n；`loadPanelDocks()` 必须排在恢复 `leftPaneKey` 之前；停靠面板分支链的链头是 `v-if`；每个 allowedDocks 都要有显式分支。
- `panel-resize.md`：拖宽的公式、浮层抽屉。红线：上限按容器实测宽算，不按整窗、不用硬编码常量；左右两支一起用新公式；打开左栏时 AI 面板先让位，左栏独自放不下才作浮层。
- `window-chrome.md`：标题栏与让位、拖拽区、应用菜单与加速键、Windows 顶栏、全屏浮层与文档画布。红线：让位选择器写 `html.is-xxx`；顶栏新增可交互元素、全屏浮层都要加进 `App.vue` 的 no-drag 名单（拖拽区不受 z-index 管）；`.main-layout` 用 `overflow:clip`，不改回 `hidden`；菜单 `when: ['notClient']` 是安全边界，加速键同样要拦；外壳命令用 `Alt+CmdOrCtrl+*`，不抢编辑器的键；藏文档画布只能用 `visibility`；顶栏容器不加 `overflow: hidden`，中段不按平台隐藏；应用菜单里会离开工作台的命令必须经 `leaveWorkbench`，不直接 `uni.reLaunch`。
- `code-map.md`：`project-overview.vue` 模板与脚本的分块地图（行号多已漂移，按名字搜）。红线：右栏 AI 面板第一次打开才挂、之后只切 `v-show`，不许改回 `v-if showAiPanel`。
- `restart-recovery.md`：重开自动接续、退出回调。红线：只在冷启动且没有外部打开意图时接续；预览或加载失败不算就绪；退出时保存失败就不退。
- `os-permissions.md`：微信拖入的双通道、首启权限浮窗、弹窗排队。红线：调起 `.app` 拖拽的 `dragstart` 先同步 `e.preventDefault()` 再调 `startAppDrag`。

**标签**

- `workbench-tabs.md`：vault、日程、消息、`insight-entity`、`commit-history`、`merge-review`、法律资料等标签，`activeTabContext.js`，标签快照与恢复范围。红线：新增非文件标签必须进 `fileKind.js` 的 `NON_FILE_TAB_TYPES`，且判据以 id 形态为主（非数字 id 不是活跃文档）；`activateTab` 不改 `leftPaneKey` / `sidebarCollapsed`；快照只存白名单字段，**恢复完成前一律不写**；关闭合并比对稿不动后端待决记录。
- `tab-strip.md`：标签样式、中键关闭、细滑轨、`box-sizing`、滚入视野、跨窗格拖拽、关闭分屏、下拉收起、文件类型配色。红线：跨窗格移动前先落盘（`flushTabBeforePaneMove`）；可编辑文档不许双开；关分屏要并入左窗格，不许只置 `splitMode=false`；`.tab-item` 保留 `flex-shrink: 0`；工具栏不加会产生层叠上下文的 z-index。

**左栏内容**

- `explorer.md`：资源管理器内搜索、新建菜单、录音入口、发送、加入 AI 对话、隐藏系统文件夹、PDF 路由、右键转 PDF / 打印 / 移动 / 压缩、标签视图、图片快览。红线：扁平清单要连隐藏文件夹的子树一起剔除；浮层用独立 holder 接 `overlayState`，关闭与卸载都释放；PDF 必须在 `wpsFileId` 兜底之前排除；回收站不给这些右键动作；菜单项模板保持逐行写法。
- `ai-blocked-files.md`：右键设标记与改回、文件名旁的标记、打开着的标签、脱敏后的那一问。红线：流程只在 `utils/aiAccess.js`；标签的 `aiBlocked` 随文件树刷新，编辑器命令据它拦。
- `explorer-files.md`：`parent_id` 归一、回收站、彻底删除、大小写改名、`openLocalFile`、嵌套文件夹、原子存盘与分块上传。红线：`0`/`null` 归一只走 `ProjectFileService.resolveParentId`；回收站只收应用内亲手删的；彻底删除不碰被活着的同名行占用的物理路径；只差大小写的改名经 `StorageService.move`；上传 offset 不符回 409，不盲目追加。
- `file-drag-drop.md`：`<view>` 上的 drag 事件、本机文件拖入（`import-local`）、无路径 File、拖进 AI 对话、文件拖出到其他应用、多选移动、磁盘变更刷新。红线：`dataTransfer` 必须经 `nativeDataTransfer(e)`；全局 `document.__checkbaDraggedFile` 消费后立刻置 null；file URL 文本不是读取授权；原生拖出先同步 `preventDefault()`，左键已抬起就不开原生会话，一定要有清理；不能移进选中文件夹自身或后代；新旧物理路径相同直接返回（否则会删掉文件自己）；本机拖入走 `import-local`，不回 HTTP 上传（同名会静默丢内容）；该接口只在 `security.local-mode=true` 开放。
- `project-list.md`：目录入口统一、`ProjectListPane`、列表卡片字段、账户项目目录、打开位置、顶部名称原位编辑。红线：推断值绝不回写档案；列表不逐项目调 `getProfile`；「最近修改」读 `lastActivityAt`；本机项目只按 `localProjectId` 认、不按名称合并；`InviteMemberDialog` 与 `CloudAcceptDialog` 一起搬。
- `project-overview.md`：客户能看到什么、`ProjectNextPane`、`ProjectHomePane`、下一步、档案编辑、暂存与写入。红线：给客户的字段只由服务端过滤，客户写入一律 `FORBIDDEN`；绝不调 `/version/status`、不起轮询；「没有文件」只能来自完成的整树加载；等待 15 秒必须给可重试的错误行，不许无限空白；写动作走 `beginWrite()`，事件与暂存带打开时的项目；失败按 `reason` 区分，不看 HTTP 状态；重新可见时先确认身份再取档案，档案接口不拒绝客户；新加「打开时读一次」的数据要接进 `onOverviewRetry`；导入遇到活着的同名项报错，不加编号也不覆盖。
- `tasks-and-calendar.md`：事项组件、`taskStore`、提醒、日程主体、日程插件左右联动。红线：事项只有一套组件，读写都经 `taskStore`；日期输入用 `AwdDatePicker`；左栏还是工作区由握手 `surface` 决定，不按窗口宽度猜；发给插件的状态要复制成普通值；跨项目事项的项目范围用 `getTaskVisibleProjects`，不用 `getUserProjects`。
- `assistants.md`：助理标签、隐藏工作区、助理写的文件、交办列表与通知。红线：**隐藏工作区绝不能当案件打开**；案件对话的编辑器命令读写都不许落到助理的文件上；新增编辑器用 `tabProjectId` / `canWriteTab`；宿主动作经 `assistantHost`。
- `plugin-panels.md`：已迁成插件的业务侧栏、插件与客户协作导航的层级、按声明选择入口。红线：`views: []` 不给 rail、面板或工作区；不回退全局消息页的布局。

**顶栏、右栏与欢迎页**

- `account-and-settings.md`：账户浮层、AI 首屏、`AdminPane` 各分区（AI 功能、平台服务、统计）、登录退出后的刷新。红线：设置是单例标签，不离开工作台；`goToUserProfile` / `tabType:'user-profile'` 不许复活；平台服务的档位读后端 `provider` 生效值，不按凭证是否为空猜；模型清单来自接口、前端不硬编码；`PersonalSettingsPanel` 卸载要清两个倒计时。
- `messages.md`：消息中心入口、手机收件。红线：消息标签是单例，不切换或展开左栏；收件状态不依赖左栏面板。
- `chat-panel.md`：AI 历史下拉、对话导航列。红线：行内操作写 `@tap.stop`；静息刻度占真实的 12px 列、不盖在滚动条上。
- `collab-entry.md`：协作 chip、「加人」两条轨、邀请话术、`dd-client` 标签、客户门户导航流。红线：话术里的每一步都要指向收件人真看得见的入口；客户端构建的页面是独立一套；改 `pages.json` 的规则见本文件「页面路由」。
- `feedback-entry.md`：反馈入口。红线：全局不再有浮球；不按 `isClientView` 收起。
- `welcome-and-chat-mode.md`：无项目态与 `hasProject`、欢迎标签、侧栏缺省、对话 / 工作台双模式、随手工作区与转存、欢迎页模型选择。红线：有没有项目只看 `hasProject`；打开前先 `flushBeforeLeaving()`；转存是复制、保留原件，空选区与保存中禁止提交；弹窗里的复选框用 `<component :is="'input'">`；示例合同要等执行器里有这份文件再发送；示例文件从不自动删，不按名称或内容去认；改示例文案要用真模型重跑。
- `firm-layout.md`：第三种布局「事务所」（助理＋案件左栏、并排对话、右侧文件）、新用户默认布局。红线：切布局和点助理都不卸载对话与编辑器；来自某条对话的动作走 `chatPaneFor()`；软件发话走 `sendToChat`；助理工作区不当案件；走工作台的浏览器测试要先写 `awd_layout_default = 'ide'`。

**样式与平台**

- `visual-style.md`：左栏标题与密度、`--awd-*` 令牌、`awd-*` 类名、跟手守卫、`rpx`、`<picker>` / `<switch>`、视觉层次。红线：左栏标题只由外壳出，面板只画分组头；样式用 `var(--awd-*)`，不写硬编码颜色；桌面端固定尺寸用 px、不用 `rpx`；`padding` 简写会吃掉让位；`.is-resizing` 那三件不能删。
- `glass.md`：毛玻璃设置、窗口材质、浮层与遮罩、项目切换菜单的开口。红线：新增菜单、下拉、气泡加 `awd-float`，弹窗遮罩加 `awd-scrim`，组件里不自己写 `backdrop-filter: blur(数值)`；带模糊的浮层打开时不许淡入；窗口必须带着材质建，开关时窗口与页面的先后顺序不能反；数值只在品牌的 `theme.json`；文档、表格、表单、弹窗本体一律实底。
- `uni-h5-traps.md`：内置元素的默认版式、`<form>` 不提交、`<view>` 事件被重建、`button` / `wheel` 丢字段。红线：`<view>` 回调里的 `button`、`altKey`、`currentTarget` 都不可信，键位用 `mouseButtonOf`，横滚用 `bindHorizontalWheel`；按钮写 `margin: 0`、`type="button"` 加 `@click`；`uni-form > span` 的 `display: contents` 不要删。
- `dialogs.md`：`showDialog` / `showSheet`、接管方式、键位语义、字体令牌、toast。红线：接管 `uni.showModal` 只能用 `uni.addInterceptor`，不直接改写；宿主挂 body，不写进 `App.vue` 模板。

职责边界：工作台整体布局、左侧 rail 与左栏、面板切换状态机、页面路由。各面板内部逻辑归 utility-tools / plugin-system；右栏聊天内容归 ai-chat；编辑器归 doc-editor。

## 离开工作台前必须落盘（已踩）

自动保存是防抖的，用户敲完最后一个字到真正落盘之间有一段窗口。`closeFile`
（fileOpenTabs.js）与 `evictLibreInstance`（librePool.js）都会先 `await inst.flushSave()`
再拆实例，但**离开整个页面**的三条路——切项目 `switchToProject`、返回列表 `goAllProjects`、
退出登录 `handleLogout`——走的是 `uni.reLaunch`，页面组件树直接销毁，一次 flush 都没有。
`LibreOfficeEditor.beforeUnmount` 自己写着「export 需要活的 webview，从这里保存已经太晚」，
所以 Office 文档那几秒的改动**静默丢失且无任何提示**（纯文本有 PlainTextEditor 自己的
beforeUnmount 兜底，Office 没有）。

现在离开工作台只有一个出口 `leaveWorkbench(url)`：先 `flushDirtyEditors`（纯函数，
`pages/project-overview/flushDirtyEditors.js`，零依赖便于单测）再 `uni.reLaunch`。
`handleLogout` 因为要在 `clearSession()` **之前**落盘（会话一清保存就是未授权），
自己显式 flush 而不复用出口。

2026-10-26（dev-board#1489）：这两条出口在保存后都调用 `confirmVersionBeforeLeaving`，使用最新项目状态提供“提交并退出 / 直接退出 / 取消”；提交成功并核验无新改动才继续导航/清除登录态。原生退出通过 `registerQuitSave` 第三个确认回调复用同一守卫，重启恢复内部导航除外。
2026-11-03（dev-board#1658）：版本状态读取或提交异常时，离开守卫提供“重试 / 直接退出”；直接退出仍重新确认编辑器保存成功并检查当前项目有效性，保存失败不放行。重试重新走保存与最新状态检查。账户切换后亦复用该失败恢复，不因恢复选择绕过保存。


**新增任何离开工作台的路径都要走 `leaveWorkbench`**；`npm run check:nav` 已把这条钉住
（goAllProjects 允许直接 reLaunch 或走 leaveWorkbench，走出口时会连带校验出口里有
flushDirtyEditors），单测见 `frontend/tests/project-home/flush-dirty-editors.test.mjs`。

**工作台里渲染的组件要跳出工作台，也走这个出口**（v0.38.2 走查：协作抽屉「去团队设置」直接
`uni.reLaunch`，防抖期内没落盘的文档改动随组件树一起没了）。组件拿不到页面实例，所以
`project-overview.vue` 用 `provide()` 把 `leaveWorkbench` 注入下去，组件 `inject: { leaveWorkbench: { default: null } }`，
有就走它、没有（宿主不是工作台，比如项目列表页里的加人弹窗）才直调。`check:nav` 扫 project-overview
直接 import 的全部组件：出现 `uni.reLaunch/navigateTo/redirectTo` 的方法要么同方法里走了
`this.leaveWorkbench(`，要么进脚本里的 `WORKBENCH_NAV_ALLOWLIST` 并写理由。名单已清空（dev-board#576），不许再新增。
注入的签名是 `leaveWorkbench(url, options)`：要在落盘之后、跳页之前做事（例：设置里「切换本机身份」——
`selectLocalIdentity` 一调用后端身份就换了，之后再保存会记到别人名下或被拒）就传 `{ beforeNavigate }`，
落盘失败它返回 false、beforeNavigate 不会执行。护栏 `tests/project-home/switch-identity-flush.test.mjs`。

**目的地是设置页的根本不该离开工作台**（dev-board#582：加人弹窗「去团队设置」跳出独立设置页，
用户点名「设置应以标签页存在」）。`provide()` 同时注入 `openSettingsTab`，组件
`inject: { openSettingsTab: { default: null } }`，有就 `this.openSettingsTab({ nav })` 开设置标签，
没有（项目列表页等工作台之外的宿主）才跳 `/pages/admin/admin?nav=xxx`。现有四处：加人弹窗与
协作抽屉的 `goTeamSettings`、插件侧栏与插件详情的 `goToAccountSettings`，`check:nav` 逐个钉住。

## 面板切换状态机（节选）

rail 点击 → toggleLeftPane(key)（:2988）：staging 单独分支 → 把当前 activeFile 存 lastActiveIdsByMode[oldKey]（:3005）→ 同 key 则收/展 sidebarCollapsed（:3011），异 key 则设 leftPaneKey 并展开（:3014）→ 动态插件通过 `openPluginTab(pluginId)` 打开/聚焦工作区单例（dev-board#1143/#1144，左栏仅 `PluginWorkspaceSummary`）→ 恢复该模式记忆的左右 tab（:3029）→ 持久化到 uni.storage（:3055）。
顶栏三开关都在 $nextTick 调 triggerWorkbenchResize 派发 window resize 让编辑器/iframe 重排；toggleAiPanel 打开时刷新 AI 上下文 + fetchChatHistory。

## 页面路由（frontend/src/pages.json，全部 navigationStyle: custom）

launch（**启动页**）/ unlock / identity / login / newproject / **project-list** / **project-home** / project-overview / variable-library / userprofile / admin / plugin-market / wizard。

**启动页分流（dev-board#2055）**：`pages/launch/launchHost.js` 的 `resolveLaunchHost` 决定宿主。有 `window.checkbaDesktop` 桥即桌面；无桥且非 `file:` 才是浏览器访问团队服务器，去 login。`file:` 页只可能是桌面壳：桥晚到最多等 3 秒，等不到显示启动失败 +「重试」（重载页面让 preload 重跑），**绝不落团队服务器登录页**。回归 `tests/launch/launch-host.test.mjs`。

**术语表（同名不同物，全篇按此读）**：

| 术语 | 指代 | 路由 |
|---|---|---|
| **工作台** | 现有四列布局的干活界面 | `pages/project-overview/project-overview`（**刻意不改名**，改名要动 9 处硬编码 URL + 九个模块文件 + e2e + 埋点 path 维度） |
| **项目列表页** | 2026-08 从个人中心 projects tab 搬出的独立页；2026-09-29 起退成**直链薄壳**，当前落点是欢迎页全部目录（#1582；原左栏面板已移除） | `pages/project-list/project-list` |
| **助理** | 用户自己的助理（左栏 `assistants` + 工作区标签 `assistant`）；**AI 助手**指右栏里的案件对话 | 工作台内，无独立路由 |
| **项目概览页** | 打开案子现在该做什么（中间：下一步/任务/文件/对话）+ 案件信息与动态（左） | `pages/project-home/project-home` |

代价是「project-overview」在代码里指工作台、在产品语言里指项目概览页。写代码时以路由为准，写文案时以术语表为准。

**两级导航（2026-08 二改，原三级已收）**：项目列表页 → 工作台；**概览是工作台里的一个标签**。
总规则三条——
① **启动一律落工作台外壳（无项目态，不带 `?id=`），中央打开「欢迎」标签**（dev-board#1047，2026-09-29，推翻 2026-08 的「启动一律落项目列表页」）。
`launch.vue` 的分流只剩：非桌面 → login；后端就绪轮询（`/api/license/status` 只当探针，`unlocked` 不参与分流，解锁门删了）；
本机身份 needsSelection → identity；其余 → `uni.reLaunch({ url: '/pages/project-overview/project-overview' })`。
`getMyProjects` 不再是分流条件（拉不到也照样进外壳）。「开机先看见自己有哪些案卷」由欢迎标签的 Recent /「更多」目录列表与顶部完整目录切换器承担（#1582）。**其余四条「直达工作台」的出口一条都不改**（浏览器会话恢复 `login.vue`、应用菜单最近打开 `appMenuBridge.js`、打开本地文件夹/文件 `ideOpen.js`、顶栏最近项目切换器 `switchToProject`）——那几处的用户意图明确指向某一个项目；
② **所有「去我的项目」的落点统一到项目列表页**（`launch.vue` 启动、`login.vue` 四处、`newproject/index.vue` 返回、工作台 `goAllProjects`）；
③ **列表点卡片 `reLaunch` 直达工作台**，中间不再插概览页。

导航流：launch reLaunch→login（非桌面）|identity（本机工作区待选定）|**project-overview 无项目态外壳**（其余一律；2026-09-29 前这里还有 unlock / wizard / project-list 三个落点）；**project-list 薄壳**：进来即 `redirectTo('/pages/project-overview/project-overview?pane=projects')`（栈里还压着别的页时改 `reLaunch`，防两个工作台实例并存），工作台 `onLoad` 读 `?pane=projects` 调 `openProjectsPane()` 打开 IDE 欢迎页全部目录（#1582）；**工作台「全部项目…」`.switcher-all` 不再离开工作台**，调 `openProjectsPane()`；切换器最底部（有命名项目时）是「关闭项目」`.switcher-close`，`closeProjectFromSwitcher` 先落盘再走菜单同一条命令 `file.closeProject`（`app:closeProject`，问题 14，dev-board#1713）；下面这段里「project-overview reLaunch→project-list」是 2026-09-29 之前的形态；unlock/identity 完成后一律 reLaunch 回 launch 重跑分流，不自己跳工作区；**project-list reLaunch→project-overview**（`goToProject`，`onCloudAccepted` 复用同一方法）；**概览在工作台内是左栏面板 + 没开标签时的中栏主列**（见「项目概览」一节；rail 第一个按钮 → `toggleLeftPane('home')`，内容组件 `components/project-home/ProjectHomePane.vue` 传 `compact`；顶栏切换器的 `.switcher-home`「项目概览」调的是同一个 `goProjectHome`）；**project-home 薄壳页只留给直链/深链**（`goWorkbench` 仍 reLaunch 进工作台并透传 `openFileId`；点 AI 对话历史带 `conversationId`，工作台 `onLoad` 消费后调 `loadHistoryChat`——它要 `$refs.chatInterface`，只能在 AI 面板已渲染之后调；**在工作台标签里点历史对话不跳页**，走 `openConversationInPanel` 就地切会话）；**project-home →project-list 条件分流**——上一页 route 是 `pages/project-list/project-list` 就 `navigateBack({delta:1})`，否则 `redirectTo`（**不能无脑 navigateTo**：双向 navigateTo 堆实例）；**project-overview reLaunch→project-list**（顶栏切换器里的「全部项目…」`.switcher-all`，工作台参与的跳转一律 reLaunch）；**overview 既不跳 admin 也不跳 userprofile**：设置是中栏标签，个人中心 2026-08-20 并进了它（见 ref/sidebar-shell/account-and-settings.md）；`pages/userprofile` 与 `pages/admin` 两个薄壳页都还在，只留给直链、浏览器端与仓里既有的 navigateTo（前者现在挂的也是 `AdminPane`，落在个人组的「工作记录」）；admin 内「插件广场」是页内切换（plugin-market 独立页仅直链保留）；newproject reLaunch→overview；**newproject →project-list 同一条件分流**（上一页是列表 `navigateBack`，否则 `redirectTo`；菜单「文件 > 新建项目…」是 reLaunch 进来的单页栈，navigateTo 会压成两层让全局返回键残留，v0.49.0 BUG-07，`check:nav` 守着）；退出 reLaunch login。

**客户门户构建（dev-board#1050）另有一条独立的导航流**：`pages/client-portal/client-portal` 只在 `npm run build:client-portal`（条件编译 `CLIENT_PORTAL`）里注册且是入口页，普通 H5/桌面构建里没有它；门户 reLaunch→project-list（CLIENT 视图）→ project-overview。门户包里只有这三页，`utils/clientPortal.js` 在 `main.js` 用 `uni.addInterceptor` 把其余目标（login/launch/calendar/admin……）改写回门户。pages.json 的条件编译块之间的逗号摆法保证两种构建展开后、以及 `check:nav` 剥注释整份读时都是合法 JSON，改 pages.json 时别打乱。契约全文见 ref/version-control/client-portal.md「客户门户与尽调清单上云」。
**全局返回键**：`utils/globalBack.js`，body 级单例（同拖拽条/反馈浮窗），落在各页顶部那条 38px 拖拽条里；可见判据只有「页面栈深度 > 1」，工作台与 project-home 走豁免名单（自带左上角导航）。新页不需要各自补返回按钮。
**启动链只用 reLaunch，不用 navigateTo**——分流页不该留在页面栈里。
**新页 pages.json 注册必须逐条显式写 `navigationStyle: custom`**：globalStyle 里没有这一项（只有 navigationBarTextStyle / TitleText / BackgroundColor / backgroundColor），漏写会得到一个系统导航栏，与全应用自绘顶栏形制冲突。
**个人内容那条老地雷仍然成立，只是换了长处**（2026-08-20 并进统一设置页之后）：四栏都是懒加载的，加载时机现在是各自组件的 `mounted`（它们只在被选中时渲染）。默认落点落在一个没人给它加载数据的栏目上，就会得到一个默认打开却永远空白的页——`check-navigation-contract.mjs` 有一条断言逐个盯着 `PersonalWorkLogPanel` / `PersonalFavoritesPanel` / `PersonalSettingsPanel` 的 mounted。

## 反馈面板与外壳的接缝（2026-08 立，2026-09-21 入 rail）（节选）

**页面栈地雷（本领域核心机制）**：navigateTo 反复进入 project-overview 不销毁旧实例——页面栈多实例并存，每个都持有全局监听。守卫模式：活跃实例指针 `window.__checkbaActiveOverviewVm` + isActiveOverviewInstance() 判活跃、去重状态挂 window 不挂实例、只清/接管指向自己的指针（beforeUnmount/onShow/mounted 三处配合）。切换项目用 reLaunch 避免堆叠。**外壳里新增任何全局订阅必须套用此模式**（PR#148/#151）。
**新页同样成立**：`project-home.vue` 套同一套守卫，但**必须用自己的指针名** `window.__checkbaProjectHomeVm`——复用工作台的 `__checkbaActiveOverviewVm`（:2086/:2291/:2352 登记与清理，:3444 判活跃）会让工作台的全局事件被概览页拦掉。`project-home` 的轮询纪律：只在 onLoad 与 onShow 各刷一次，不起定时器；**绝不调 `getVersionStatus` / `/version/status`**（enabled 时会一路走到 `ProjectRepoService` 跑两次 `git add "."`，工作台已有 ≥7 处触发点在喂同一份状态，概览页再打第三次是纯浪费且会与工作台争 per-project 锁）。要「最近修改」时间取 `/version/timeline` 最新一条的 when。

## 相关文件

- `frontend/src/services/host.js` — **访问桌面壳能力的唯一出口**（浏览器面板/截图/剪贴板/组件下载/自动更新/本地文件对话框/应用菜单等）。业务代码一律 `import { host } from '@/services/host.js'`，**不要再写 `window.checkbaDesktop`**；「是不是桌面壳」用 `isDesktopHost()`。桌面态逐字段透传、Web 态缺席，所以既有的 `if (host.browser && ...)` 子对象守卫必须保留（守卫就是能力探测）。详见 ref/doc-editor/boot-and-host.md 的「宿主能力层与编辑器容器」。
- `frontend/src/config/panelRegistry.js` — 可停靠面板注册表（**取代了原 `config/tools.js` 的 `WORKBENCH_TOOLS`，那个文件已删**，底栏三项现在是「停在 bottom 档的面板」）；`fileActions.js` — 文件树批量操作；`workbenchActions.js` — OCR/内链 scheme 常量。
- `frontend/src/components/FileTree.vue`（5225 行）— 左栏文件树。
- 各页面（行数实测）：login.vue(931)、newproject/index.vue(680)、wizard.vue(1007，重跑语义见 PR#134)、userprofile.vue（**已是薄壳页**，2026-08-20 起挂 `AdminPane initial-nav="work_log"`，个人中心的四栏内容在 `components/userprofile/Personal*Panel.vue`）、variable-library.vue(543)、admin.vue(**已是薄壳页 ~30 行**，实体在 `components/admin/AdminPane.vue`，含插件广场入口；原来的「记忆同步」面板 nav key `memory` 已随 dev-board#440 撤掉，见 version-control.md)、plugin-market.vue(22，**已是薄壳页**，实体在 `MarketPane`)。

## 已知地雷

- sed 子串替换改类名会误伤（king-*→awd-* 迁移教训，PR#171）。
- **左栏面板要给 AI 面板发 prompt，一律走 `resolveChatInterface()`**（工作台 methods）。
  它做三件事：`showAiPanel` 为 false 时先走既有的 `toggleAiPanel()`（顺带刷 AI 上下文 +
  拉历史，不能绕过去直接改标志位）→ 有界轮询 ~3s（30×100ms）等 `$refs.chatInterface`
  暴露 `sendExternalPrompt` → 真等不到才 toast。**别再各写各的
  `if (!$refs.chatInterface) toast('AI 面板未就绪')`**：AI 面板首次挂载尚未完成时，那条分支
  会误报未就绪，而且它不告诉人该怎么办。现有三个调用方：
  `handleShareholderMeetingStart` / `handleMeetingMinutesStart` / `handleLitigationStart`。
- **rail 上加/改 key 之后自查 `panelSwitching.js`**：`toggleLeftPane` 与
  `lastActiveIdsByMode` 全按 key 工作（`data()` 里那两个字面量种子只写了
  `files` / `dd-files`，其余 key 是运行时补的，不用逐个登记）。改 key 集合时
  同时看 `isTabVisible`（特殊标签的可见性；普通文档始终可见）与
  `migrateLeftPaneKey`（存量 storage 值）。
- **组件里两个同名 `watch:` / `methods:` 键，后写的会把先写的整个覆盖掉**（本次在
  LibreOfficeEditor 上真踩到，加的 watch 静默失效）。往大组件里加块之前先 grep 一遍。
- **读非响应式源（如 `documentElement.classList`）不能写成 computed**，首次求值后一直
  用缓存（AppMenuBar 的平台判定就这么静默失效过）。要 data + 显式刷新。
- uni @tap 在 e2e 驱动下有陷阱（app-e2e 记录）。
- 布局开关后不调 triggerWorkbenchResize 会导致编辑器/iframe 不重排。
- 全站（官网侧）禁 emoji 红线不适用于本仓库 UI，但品牌截图有红线（marketing-screenshots 记录）。

## 验证

- `cd frontend && npm run check:emits`（死绑定护栏）+ `npm run test:app-e2e`（登录→项目→上传→打开文件→独立页面全旅程）。
- 改标签栏/工具栏滚动、标签拖拽语义加跑 `npm run test:project-home`（相关四个文件：
  `horizontal-wheel.test.mjs`（挂载幂等/摘除/passive:false，假 DOM）、`wheel-delta.test.mjs`、
  `tab-strip-overflow.test.mjs`、`tab-drag-move.test.mjs`，外加
  `editor-toolbar-layout.test.mjs` 的 #502/#543 那半边）。
- 改面板停靠/注册表加跑 `npm run test:panel-dock`（`resolveDocks` 回落规则与注册表自洽）。
- 改导航/入口/设置页结构加跑 `npm run check:nav` 与 `npm run check:nav:full`（导航契约静态护栏，
  含「头像下拉只剩一项」「个人组四栏各自有人加载数据」「薄壳页挂的是统一设置面板」等断言）；
  改文案加跑 `npm run check:locales`（zh/en 键对拍）。
- 布局/编辑器联动改动加跑 `npm run test:lowa-e2e`。
- **app-e2e 里不要拿 `waitText('资源管理器')` 当「工作台起来了」的判据**：那个词是左栏
  标题，`leftPaneKey` 被持久化成别的面板（点过一次「项目概览」就会）之后它根本不出现。
  等 rail 上的 `[title="资源管理器"]`（title 属性与 leftPaneKey 无关）。同理，
  想回到文件树时**不能无脑点一下 rail**——`toggleLeftPane` 对同一个 key 是「收起/展开」，
  已经在那个面板上时点它等于把整条左栏收掉。先探测 `[title="上传文件"]` 在不在，
  需要才点，点完还没有就再点一次（上一次那下是收起）。
- **并行会话共用一棵 worktree 时，先确认 dev server 是不是自己这棵树起的**：
  `lsof -p <pid> | grep cwd`。别的 worktree 起的 5174 会让整套 e2e 测的是别人的代码
  ——本次实测撞上过一次「89 步全红」（其实是端口上有别的进程、整页 404）与一次
  「J1-J3 全绿但测的是旧 rail」。
- 改命令表/菜单加跑 `npm run test:commands`（加速键归属与 when 求值断言，已进 CI）。
  真机验菜单不能只看代码：`osascript -e 'tell application "System Events" to tell
  process "Electron" to get name of every menu bar item of menu bar 1'` 能直接读出
  真实 NSMenu，`click menu item "X" of menu 1 of menu bar item "View"` 能真点。
  **例外：`Toggle Full Screen` 点不动**（需要真实用户交互），全屏相关只能人工走查。
