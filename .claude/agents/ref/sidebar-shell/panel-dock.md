# sidebar-shell / 面板停靠

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 面板停靠（dev-board#180，2026-08-27）

「录音窗格拖到右侧就在右侧开、变量库拖到左侧就在左侧开」。三个 dock 就是工作台
本来就有的三块可收起区域：`left`（左栏 sidebar-left，rail 上一个按钮 = 一个面板）/
`right`（右侧 `.side-panel-ai`，AI 对话之外的 tab 宿主）/ `bottom`（底部抽屉）。

**唯一出处 `frontend/src/config/panelRegistry.js`**：`MOVABLE_PANELS`（key / labelKey /
defaultDock / allowedDocks / svgPaths）+ 纯函数 `resolveDocks(overrides)` →
`{left:[],right:[],bottom:[]}`（非法或 allowedDocks 之外的 override 一律回落 defaultDock）
+ `sanitizeDockOverrides` / `resolveDock` / `isDockAllowed` / `isMovablePanel` / `getMovablePanel`。
v1 收录四个：variables / favorites / clipboard（默认 bottom，三档都行）、voice（默认 left，
left|right，**不给 bottom**——底栏放不下它内部那两个 tab）。
2026-08-27 加第五个：**insight（依据）**，默认 **right**、left|right（同样不给 bottom——
底栏放不下判决书全文）。
**同日 'variables'（变量库）从注册表隐藏（dev-board#216，前端隐藏非拆除）**：现役成员
只剩 favorites / clipboard / voice / insight 四个；变量库的死分支与休眠件清单见
`.claude/agents/ref/utility-tools/misc-panels.md`「变量库」一节，恢复/彻底拆除都先读那里。它是编辑器工具栏「解析」按钮的联动窗格，要和正文并排看，
内容是 `components/InsightPane.vue`（外部检索 / 一致性校验两个 tab），详见
`.claude/agents/doc-insight.md` 的「前端」一节。
**它带来一处视觉变化**：`rightDockPanels` 从此默认非空，AI 面板顶部恒有一条
dock tab 条（「AI 助手 | 依据」）——在它之前那条 tab 条只有用户主动搬过面板才出现。
**问题 12（dev-board#1713）**：「依据」只认 Word 文稿（`documentAvailablePlugins` 按 `insightDocFileId` 过滤），原来没打开 Word 时
整条 tab 条消失、AI 头部随开关文档上下跳 36px。现在 tab 条按 `rightDockTabs`（`resolveDocks(overrides, allDockPanels)`）渲染，
此刻不可用的「依据」标 `is-disabled`（不可点、不可拖、title 提示 `workbench.insightNeedsDoc`）；`dockPanels` / `rightDockPanels`
仍只含可用面板，左栏、右键菜单、拖放判定不变。Word / PPT / Excel / PDF 打开时 tab 条一致（只差「依据」可不可点）。
**这个文件不许 import Vue / uni / `@/i18n`**（照 `config/commands/index.js` 的先例，
它要能被 `node --test` 直接导入），所以只给 `labelKey`，文案由宿主 `$t` 渲染；
图标从同目录 `icons.js` 取（变量库是新加的 `ICONS.braces`）。单测
`frontend/tests/panel-dock/dock-resolve.test.mjs`（`npm run test:panel-dock`）。

**状态与持久化**：`data()` 里 `panelDockOverrides`（panelKey→dock，只存被移动过的）
与 `rightPaneKey`（`'ai'` 或某个右侧面板 key），并进页面的模块是同目录
`pages/project-overview/panelDocking.js`（`panelDockingData()` + `panelDockingMethods`）。
持久化键 **`awd_panel_docks` 是全局的、不带 projectId**——面板停哪儿是本机使用习惯，
跟着人走不跟着案卷走（同 `checkba_project_list_view` 的先例）。
`onLoad` 里 **`loadPanelDocks()` 必须排在恢复 `leftPaneKey` 之前**，紧跟着
`normalizeDockSelections()`：存量 `leftPaneKey` 可能指向一个已经被搬去右/底的面板，
不校正就是「左栏『加载中…』占位符 + rail 上一个高亮都没有」那个老地雷。
底部抽屉选中的 tab 记在全局键 **`awd_tools_drawer_tab`**（`switchToolTab` → `rememberToolTab`），
`normalizeDockSelections` 校正 `activeToolKey` 时依次取：记住的 → 剪贴板 → 底栏第一个；插件异步加载，
`toggleToolsPanel` 打开前若当前 key 不在底栏会再校正一次（dev-board#1713）。
左栏 `sidebar-content` 的 v-if 链里 `files` 有一个空 `<template v-else-if>` 分支：FileTree 在链外 `v-show` 常驻，
少了这条 files 会落进兜底「加载中…」占位（教程问题 115）。

**rail 拖动排序（dev-board#204，2026-08-27）**：与停靠平行的另一层状态，模块
`pages/project-overview/railSort.js`（`railSortData()` + `railSortMethods`，同 panelDocking
形制）。全局键 **`awd_rail_order`** 存 key 数组；`applyRailOrder()` 套在
`applyPanelDocks()` **之后**（只改先后、不增删项），没记过的新增项按默认顺序排在
已记项之后。rail 按钮 `draggable="!isClientView"`，`onRailDragStart` 会级联调
`onPanelDragStart`（可停靠面板拖出去落投放区仍走停靠，rail 内松手即排序），
dragover 实时改 `railOrderDraft` 草稿、dragend 提交并持久化。
**整理模式（dev-board#215）**：rail 底部 `.rail-edit-btn`（GLYPHS.sort）切换
`railEditMode`——页面根挂 `.rail-edit-mode`，可拖项（`.rail-btn.is-sortable` 与
两处 `.is-movable` tab）抖动+虚线框（iPhone 编辑主屏幕隐喻，prefers-reduced-motion
下只留框不抖）；编辑态下 `onRailBtnTap` 拦截点击不打开面板。不持久化。
由来：0.26.x 里可拖的 rail 图标只有语音一个、无任何指引，被复测判「根本没实现」。

**顶栏头像下拉（dev-board#205，2026-08-27）**：恢复成两项（设置 / 退出登录，
`avatarMenuOpen` + `.avatar-menu`），退出走 `utils/signOut.js` 唯一编排。
（现状：#899 加「我的日程」成三项；开合状态自 #1047 起归 `AccountEntry` 组件自己，`avatarMenuOpen` 已不在页面里；
dev-board#1062 起入口回到顶栏右上角。）
`check-navigation-contract` 钉着「恰好三项」；**别把新方法插在 `goToSystemSettings`
与 `openSettingsTab` 之间**——该脚本的方法提取按「call site 后第一个 `{`」配对，
中间夹方法会截断窗口、报「标签没有带 tabType」的假错。菜单与 mask 都在 App.vue
的 no-drag 名单里。

三处宿主的契约：
- **左栏**：`applyPanelDocks()` 在 `LEFT_SIDEBAR_PLUGINS` 计算属性末尾做两件事——
  把不在 left 档的可移动面板从 rail 摘掉、把搬到 left 的工具面板追加在静态数组之后
  （追加位置与动态插件同法，rail 的**成员**仍然只有 `LEFT_SIDEBAR_PLUGINS` 一个出处；
  **顺序**从 2026-08-27 起由 `applyRailOrder` 按 `awd_rail_order` 重排，见上）。
  CLIENT 视图整个不参与。工具面板在左栏的宿主是 `.dock-tool-pane`（一条紧凑搜索行 +
  面板体）——这三个面板的搜索早就外置给宿主了，不给就等于没有搜索。
  **`isTabVisible` 对普通文档始终放行**（2026-09-10 起不再逐个枚举左栏模式）：
  它们的动作全是「往当前文档里插入 / 从当前文档取值」，把编辑器标签藏死等于功能没了
  （同「语音合成要在编辑器里取正文」那条）。
- **右栏**：`rightDockPanels` 非空才渲染 `.right-dock-tabs`（平时右侧只有 AI 对话，
  零视觉回归）。**ChatInterface 那段模板与九个 @event 绑定一行没动，只在外面包了一层
  `.right-dock-body` + `v-show`**——挂 v-if 会丢整段会话状态，`$refs.chatInterface`
  也会消失（`resolveChatInterface()` 靠它，它现在顺带把 `rightPaneKey` 切回 `'ai'`）。
  因为上面那块是 v-show，**下面停靠面板的分支链链头必须是 `v-if` 而不是 `v-else-if`**，
  否则编译期直接报「v-else/v-else-if has no adjacent v-if」。
- **底栏**：`bottomToolsList`（= bottom 档）取代原来的 `toolsList`，底栏 tab 条与
  status-bar 工具入口**同源消费**；空了则底部抽屉、顶栏那个开关、状态条入口一起收起，
  `toggleToolsPanel()` 也会直接 return（不开一个空抽屉）。

**移动的两条路**：右键菜单是保底（`openDockMenu` → `.dock-menu`，只列 allowedDocks、
当前那档置灰），HTML5 拖拽是增强（`.dock-drop-layer` 三块投放区，几何由
`dockZoneStyle(dock)` 按左右栏的**实时宽度**算——两栏都可拖宽，写死常量会让高亮框
和它代表的区域对不上）。拖拽状态记在 `draggingPanelKey` 上、**不依赖 dataTransfer**
（uni 重建 `<view>` 事件对象的老地雷）；`openDockMenu` 的坐标同样先读回调再回退
`window.event`，`preventDefault` 在方法里做而不在模板上写 `.prevent`——rail 上不是每个
按钮都能移动，不能移动的要把右键让回系统默认行为。
搬家动作是 `movePanelToDock(key, dock)`：搬之前开着的，搬完 `openPanelInItsDock` 跟到
新位置继续开着（右栏不可见时顺带 `toggleAiPanel()`），否则只 `triggerWorkbenchResize`。

**加一个可停靠面板的步骤**（后续「依据」面板照此接入）：
1. `panelRegistry.js` 加一条（含 `svgPaths`，图标进 `config/icons.js`，禁 emoji）；
2. `project-overview.vue` 在**每个** allowedDocks 对应的显式 `v-else-if` 分支链里加一条渲染
   （`rightPaneKey === '<key>'` / `leftPaneKey === '<key>'` / `activeToolKey === '<key>'`），
   props 与 `@event` **逐个显式写**——`check-emit-bindings.mjs` 是静态扫描，
   改成 `<component :is>` 会静默失去覆盖，`check-navigation-contract.mjs` 也认字面量；
3. 文案补 `locales/{zh-CN,en-US}` 两份；
4. 跑 `npm run test:panel-dock`（注册表自洽断言会拦下 defaultDock 不在 allowedDocks、
   缺图标一类错误）+ `check:emits` + `check:nav` + 一次真构建。
