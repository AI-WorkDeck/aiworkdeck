# sidebar-shell / 窗口外壳、顶栏、拖拽区与菜单栏

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 原生菜单离开前保存（dev-board#2889）

`appMenuBridge` 的新建项目（含快捷键）、最近项目、切换项目和关闭项目，位于工作台时须交 `menuCommands` 的 `leaveWorkbench`，不能直接 `uni.reLaunch`。打开文件/文件夹沿用 `localOpenCoordinator` 的同一出口；工作台之外保持原导航。回归：`menu-departure-save.test.mjs`。

## 工作台视觉层次（dev-board#1365）

`project-overview.scss` 的 `--awd-workbench-header-height` 统一资源管理器标题、中间标签栏和右侧 dock 页签的实际盒高（37px，含边线）；不要单独缩矮右侧 tab。`--awd-workbench-divider` 使用现有弱分隔令牌，rail 与左栏共用底色，内容区用 surface 区分。FileTree 的奇偶行底色必须保留以便逐行定位；悬停、选中与拖入提示仍独立。用户明确要求斑马纹不能因视觉简化而直接取消。

Windows 顶栏（dev-board#1370）由 `App.vue` 平台样式分成菜单行与项目/工具行，不重复展示中央 Logo，保留原生窗口控件的右侧安全区。全局平台样式必须显式覆盖 `.page-project-overview.compact-mode`：项目 scoped 样式会增加属性选择器权重，单靠全局加载顺序不能覆盖窄屏的高度和 padding。非 Windows 布局中央保留绝对居中的 100px 品牌标志（`left: 50%` 相对 padding-box），`.header-left` 按 `calc(50% - (var(--awd-header-pad-start) - var(--awd-header-pad-end)) / 2 - 64px)` 限制最大宽度，使长协作状态 chip 与 `.project-meta` 在 1440px 等宽度下优先收缩省略、不压中央标志；`.header-left`、`.project-info`、`.project-title-row` 不得设 `overflow: hidden`，否则会截断 `.switcher-menu` 最近项目下拉。原生拖拽验收同时检查顶栏几何不重叠及真实鼠标菜单开关。

**Windows 顶栏中段必须显示（0.98.0）**：中段 `.header-center` 现在是「对话 | 工作台」开关（dev-board#1479），也是两种视图之间唯一的直接切换入口。#1162 为当时的 Logo 加的 `html.is-win .project-header .header-center { display: none; }` 让开关在所有 Windows 版本上都不可见，已删除；不得再按平台隐藏中段。开关在 Windows 第二行，不进右上 148px 原生窗控区。临时项目的两枚按钮（`.scratch-promote-btn`）放不下时整枚收进「⋯」，不缩、不省略（见下段）。回归：`workbench-header-layout.test.mjs`（无 is-win 隐藏规则）与 `titlebar-alignment-ui.mjs`（三平台 × 中/英/阿、临时项目：开关可见、中心可点中、拖拽区、点击切换两向）。

顶栏对齐（dev-board#1567）：普通与 compact 模式共用 40px 内容高度，避免窗口缩窄时相对 macOS 交通灯下移；项目名保留 block 单行省略，以控件高度减边框作为行高，箭头与状态内容显式居中。768px 以下中央模式组进入正常横向布局，不再把固定高度标题栏改成纵向堆叠。`tests/project-home/titlebar-alignment-ui.mjs` 用合成 API 在真实 H5 上检查中英、四种宽度及三种平台 CSS；平台 CSS 模拟不等于 Windows 原生验收。

**顶栏切换不位移、放不下就收进「⋯」（dev-board#3030）**：`.header-left` 与 `.header-right` 都是 `flex: 1 1 0` 且能缩到比内容窄，两段永远等宽，「对话 | 工作台」的位置只由窗口宽度和语言决定；给任何一段加 `flex-shrink: 0` 或按内容撑开，切换模式时开关就会横跳（Windows 实测 28–52px）。选中项是粗体，`.mode-switch-label::after` 按粗体预留宽度。
放不下的内容由 `pages/project-overview/headerFold.js` 实测后逐步收起（ResizeObserver + MutationObserver，不看窗口断点，因为 20 种语言的字长差很多），已收的步骤写在 `.project-header` 的 `data-fold`，`project-overview.scss` 按它隐藏。**顶栏新增按钮要同时做三件事**：在 `START_STEPS` / `END_STEPS` 排好次序、在 scss 的 `data-fold` 表里加一行、在 `headerMoreItems` 里加对应菜单项；只缩短文字的步骤（语言名、协作状态文字等）不进菜单，全文留在 title / aria-label。协作标签剩不到 60px 文字时只留圆点。进菜单的步骤写 `menu: true`：客户视角没有「⋯」，这些步骤在那里一律跳过，否则「设置」「语言」会无处可找。收起的按钮若正有焦点，焦点移到「⋯」。
回归：`tests/project-home/topbar-switch-steady-ui.mjs`（真实浏览器，20 种语言 × 6 档宽度 × 三种平台样式，量位移、遮挡、切字、菜单可达；先起本地 H5，用 `TOPBAR_BASE` 指过去）与 `narrow-topbar-rail.test.mjs`。

## 窗口外壳与菜单栏（2026-08-16）

**工作台主布局不得滚动（dev-board#1503）**：`.main-layout` 使用 `overflow:clip` +
`min-height:0`，只裁切内容、允许 flex 收缩；不要改回 `overflow:hidden`，后者仍可被
后代 `scrollIntoView` / 聚焦带着滚动。rail 内容超高时，定位文件会让整排左栏标题与
文档标签上移到顶栏下方，之后滚回文件列表顶部也无法恢复。浏览器回归
`npm run test:workbench-scroll` 使用真实 SCSS 与合成内容，覆盖三种窗口尺寸的文件定位、
聚焦及滚轮往返，检查标题几何和底栏位置；可用 `CHROME_PATH` 指定 Chromium。

**没有系统标题栏了。** `main.js` 的 `titleBarStyle:'hidden'`：mac 用
`trafficLightPosition:{x:18,y:13}` 把三颗交通灯精确摆进 42px 的 `.project-header`
垂直中心（**不用 `hiddenInset`**——那个按系统默认标题栏高度摆，压不准我们的 42px）；
Windows 用 `titleBarOverlay` 把原生控件覆盖在右上。渲染层一侧在
`utils/windowChrome.js`：往 `documentElement` 挂 `is-desktop / is-mac / is-win /
is-fullscreen`，并在 `<body>` 下补一条 38px 拖拽条给那些没有自己顶栏的页面。

三条改这块必须记得的规矩：
1. **让位规则的选择器一律写 `html.is-xxx`**。组件 scoped 样式带 `[data-v-]`，与
   `.is-mac .project-header` 同权重（0,2,0）但注入更晚会赢，必须靠元素选择器抬到
   (0,2,1) 才压得住 `project-overview.scss` 的 `padding: 0 18px`。
2. **顶栏里每加一个可交互元素，都要在 App.vue 的 no-drag 名单里加一行**。整条
   `.project-header` 是 `-webkit-app-region: drag`，漏一个就是一个点不动的按钮。
3. **只有 login / variable-library / plugin-market 三页左上角压着实体内容**，已逐页
   让位；其余 10 页顶部是空白背景、拖拽条覆盖率 100%（CDP 逐点探测得出，交通灯是
   OS 画的不进截图，别靠肉眼看图判断）。

**拖拽区是壳另算的一套，不受 z-index 与 DOM 顺序管（v0.18.0 顶栏死区的根因，2026-08-18）**：
渲染层把所有带 `-webkit-app-region` 的元素按**布局树**顺序交给壳，壳按顺序
`union(drag)` / `difference(no-drag)` 叠出可拖区域——**后来的覆盖先前的**。
`.awd-window-drag-strip` 是 `position:fixed`，fixed 盒子在布局树里恒挂在 LayoutView 下、
排在所有常规流内容之后，于是它那块 38px 全宽 drag **永远最后合成**，把底下顶栏里所有
no-drag 抠洞整片盖回可拖：v0.18.0 工作台顶栏「项目名切换器 + 右上角面板/截图/AI 七个键」
整条点不动，鼠标事件根本进不了页面。三条实测结论：
- **`z-index` 与 `elementFromPoint` 都会骗人**：顶栏 z-index 200 确实盖在拖拽条上，
  `elementFromPoint` 返回的也确实是按钮本身，可 OS 仍把点击当成拖窗口。判「会不会挡住点击」
  只能看 app-region。
- **改 DOM 顺序没用**（`insertBefore` 到 body 最前面实测同样死），只有让它**不存在**才行。
- **fixed 的 no-drag 排在拖拽条之后能赢**——`.awd-global-back` 同为 body 级 fixed、
  在拖拽条之后 append，一直是好的；别照着它推断顶栏里的常规流按钮也没事。

修法在 `utils/windowChrome.js` 的 `OWN_TITLEBAR_ROUTES` + `refreshDragStrip()`：
自带顶栏的三页（工作台 `.project-header` / 项目概览薄壳页 `.home-topbar` / 登录页 `.top-nav`）
把整条拖拽条 `display:none`，拖窗口交给各自的顶栏。判定**以 DOM 为准**
（`OWN_TITLEBAR_SELECTOR` + `getClientRects().length > 0`），路由名单只当快路径——
`getCurrentPages()` 在 hash 直跳（深链/刷新/e2e goto）时滞后一拍，只信它会让让位整整
错开一次导航；`getClientRects` 那一刀同时排掉页面栈里被 `display:none` 压住的旧实例。
重算挂在 App.vue 路由拦截器的 `complete()`（与 `refreshGlobalBack` 同处）+ popstate/hashchange，
补算窗口 rAF/150/450/900/1600ms。**新增任何自带顶栏的页面，要同时进这两处名单。**

**同一条机制的另一面：全屏浮层必须 `no-drag`，否则 macOS 会把窗口撑成整块工作区**
（B4 / 0907 清单 B10，2026-09-15）。工作台顶栏那 42px 是 drag 区，任何
`position: fixed; inset: 0` 的浮层（蒙层/弹窗遮罩/下拉菜单的关闭层）打开后，
盖在顶栏上的那一条**仍然是 drag**：点它想关掉浮层，DOM 里收不到 click、浮层不关，
用户于是再点一下——两次落在标题栏上的点击就是 macOS 的「双击标题栏 = 缩放」，
AppKit 自己把窗口撑成 workAreaSize（本机 1920×962）。**全仓没有任何改主窗口尺寸的
代码**：`desktop/main` 里的几何 setter 只打在 `ocrSelectWin`/`confirmWin`/BrowserView 上，
preload 也不暴露窗口尺寸通道（`checkba:browser-set-bounds` 是 BrowserView 的 bounds，
不是窗口；BrowserView 比窗口大只会被裁），渲染层的 `handleResponsiveResize` 只写
`sidebarWidth`/`aiPanelWidth` 两个 CSS 宽度——所以「窗口自己变大」永远不是我们的代码干的。
`App.vue` 里那份「全屏浮层退出拖拽区」名单收着 36 个浮层类名，**新增全屏浮层要加进去**；
`frontend/tests/window-chrome/titlebar-drag-region.test.mjs`（`npm run test:window-chrome`，已进 CI）
会扫 `frontend/src` 里所有铺满视口的 fixed 规则并逐个核对，漏一个就红，真不吃鼠标事件的层
（`pointer-events: none`）才进那份 EXEMPT 并写理由。窗口尺寸「只读」这条由
`desktop/tests/main-window-bounds.test.js` 新增的两条断言钉住。

**菜单栏的数据源在渲染层，主进程只把 JSON 渲染成 NSMenu。**

```
config/commands/{app,file,edit,document,ai,view,go,tools,help}.js  纯数据，可 JSON 序列化
        │  index.js: MENU_ORDER / isEnabled(when) / buildMenuPayload(state, lang)
        ├──> utils/appMenuBridge.js ──IPC checkba:menu-state──> desktop/main/app-menu.js
        ├──> components/CommandPalette.vue（⌥⌘P）
        └──> components/AppMenuBar.vue（Windows 自绘，mac 不渲染）
```

- 命令 `run` 只有两个命名空间：`app:*` 桥自己执行，`wb:*` 经 `uni.$emit('awd:command')`
  交给活跃的工作台实例（`pages/project-overview/menuCommands.js`，套活跃实例守卫）。
- **主进程恒定持有系统骨架**（应用菜单 / 编辑 roles / 视图里的重新加载与开发者工具 /
  窗口），下发只替换业务菜单。渲染层白屏时菜单要是也没了，用户连「重新加载」都点不到。
- 菜单里的应用名用 `APP_DISPLAY_NAME` 常量，**不要用 `app.name`**（PR#370 的结论）。
- 文案里**不要出现 `&`**：Electron 当助记符标记吃掉（`Account & License` 会显示成
  `Account  License`）。
- `checkba:recent-projects` 通道已并入 `checkba:menu-state`，不要再另开单推通道。

**加速键是编辑器优先**。外壳里嵌着 Word 编辑器，放进原生菜单的加速键会被永久从编辑器
手里拿走（NSMenu 的 key equivalent 先于响应链）。裸 `⌘+字母` 只保留语义同构的
`⌘O/⌘W/⌘F/⌘,`，其余外壳命令一律 `Alt+CmdOrCtrl+*`；`Esc/Enter/Tab` 永不做加速键；
不碰 `Shift+Cmd+3/4/5`（系统截图，优先级高于应用菜单）。工作台原有的 `⌘P` 快速打开、
`⌘W` 关闭标签**键位保留不动**——它们在编辑器内被 webview 吞掉正好是「编辑器优先」。
这套口径由 `npm run test:commands` 断言，改表时它会拦你。

**客户视图过滤是安全边界不是排版偏好**：`when: ['notClient']` 同时决定菜单项 enabled
和命令能否执行，加速键在客户视图下按下去必须什么都不发生。

## CSS 体系（节选）

- **Windows 右上角原生窗控跟随主题（dev-board#865）**：`titleBarOverlay` 是系统画的覆盖层，不吃 CSS。`main.js` 的 `titleBarOverlayFor(dark)` 出取值（浅色 `#ffffff/#3c4043` 保持改造前原值；深色 = 色源 `roles.dark.surface` / `roles.dark.text-2`，即顶栏 `.project-header` 的 `--awd-surface` 与图标色），`syncTitleBarOverlay()` 按 `nativeTheme.shouldUseDarkColors` 调 `setTitleBarOverlay`，**只在 win32**。两个触发点：`applyNativeTheme`（渲染层 `checkba:set-theme` 每次推主题都经过它）与 `nativeTheme.on('updated')`（「跟随系统」时用户在系统设置里切深浅）。改配色色源时主进程这两个字面量要跟着改，`desktop/tests/titlebar-overlay-theme.test.js` 对拍色源。**不要为此把 `themeSource` 改成按平台分流**：nativeTheme 本来就是应用主题的镜像，mac 交通灯那条不变式照旧。

## 全屏弹窗 vs 文档画布（2026-09-15，v0.44.1 真机 B6）

工作台根节点新增 `modal-overlay-open` 类（`modalOverlayOpen` 计算属性 = 文件选择器 /
邀请成员 / 导出 / 比对 / 截图保存 / 图片预览这几个**全屏** mask），SCSS 在此期间把
`.pane-content` 里的 `iframe` / `webview` 置 `visibility: hidden`。原因与 `.is-resizing`
那条同源：`<webview>` 是独立合成层，HTML `position: fixed` 浮层压在它上面的行为不可靠
（LibreOfficeEditor.vue 模板里有同一条说明），开着文档时弹窗会整个落在画布后面，
用户看到的就是「按钮点了没反应」。

三条不许动：
- **只能用 `visibility`**。`display: none` 会让 Chromium 把 guest 判成不可见，
  LOWA 的 Emscripten/Qt 事件循环跟着冻住（dev-board#539，`.libre-standby` 同款写法）。
- `modalOverlayOpen` **不含** `resizing.active`（拖拽时必须看得见画布才谈得上跟手）
  与 `showOcrOverlay`（框选取词要看得见页面）。这两个由 `desktopOverlayActive` 另行处理。
- 选择器只铺到 `.pane-content`，别放宽成全页 `:deep(webview)`——弹窗自己将来若内嵌
  iframe 就会把自己藏掉。

同批：脱敏面板的「浏览」现在要求工作台同步回执（`handleDesensitizeSelectFile(callback, ack)`
里的 `ack()`），拿不到回执面板就报 `panels.deBrowseUnavailable`，不再静默。
面板侧契约细节见 `.claude/agents/ref/plugin-system/desensitize-files.md`。
