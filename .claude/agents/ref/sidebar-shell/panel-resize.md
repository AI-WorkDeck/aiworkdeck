# sidebar-shell / 面板拖宽

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## CSS 体系（节选）

- **面板拖拽的上限按「面板所在容器的实测宽」算，不按整窗宽算**（2026-09-05，dev-board#459）：
  原来两支都是 `Math.floor(window.innerWidth * 0.75)`，可 `.side-panel-ai` 的父容器
  `.workbench-main` 只拿到「整窗 − rail − 左栏」。`.side-panel{flex-shrink:0}` 让面板不肯
  让宽、`.workbench{overflow:hidden}` 又把溢出裁掉，于是编辑区先塌成 0、面板右半边（输入框
  与发送键）被裁在窗口右缘之外——**看上去就像 Electron 窗口被撑出了屏幕**，把窗口放大
  正好能让它复原，所以很容易被报成窗口 bug。公式外置成零依赖纯函数
  `pages/project-overview/panelWidthLimits.js`（`rightPanelMaxWidth` / `leftPanelMaxWidth` /
  `EDITOR_MIN_WIDTH = 200`，同 `flushDirtyEditors.js` 的先例：本目录其余模块都 import 了
  `@/` 别名，node 直接测不动）。容器几何在 `startResize` 里从 `element.parentElement` 实测
  一次并缓存到 `this.resizing`（右侧量 `.workbench-main`；左栏量 `.main-layout` 再减去实测
  的 `.left-rail` 与 `.side-panel-ai` 宽）——**不要改回硬编码 rail=50 一类常量**，边框、
  紧凑模式与右侧 dock（#180）都会让常量漂。左右两支必须一起用新公式：只修右支的话，拖宽
  左栏就能把同一个症状换个入口复现（接线用例钉着这一条）。**2026-09-07 实测 C2/C7 更新**：
  `handleResponsiveResize` 用同模块 `fitPanelWidths` 按实测布局宽回夹可见面板，窗口缩小及
  恢复旧布局也保留编辑区 200px；正在拖动时仍由原拖拽公式接管。左栏手柄改为完全位于
  容器内（`right:0`），避免 overflow 裁掉外侧热区，语音等所有左栏模式共用。
  **区域截图的临时几何不能持久写入面板宽**：J9 footer 截图实测 Chrome 连发
  `1px → 1440px` resize；旧回夹把展开左栏写成 0 后无法恢复。可用宽连可见面板
  下限（左 160 / 右 240）都装不下时保留原宽，正常窄窗仍回夹；测试运行真实
  `handleResponsiveResize` 的同一时序，不能只断言「左右宽之和不溢出」。
  **2026-11-25 窄窗让位（Q28 / X-S10，取代上面的 `fitPanelWidths` 回夹）**：`EDITOR_MIN_WIDTH`
  提到 480（文档是正事）。`handleResponsiveResize` → `narrowLayout.js` 的 `applyNarrowLayout`，
  规则在纯函数 `planPanels`：文档列不够 480 时按序让位——左栏缩到 200 → 左栏收起 → AI 面板
  缩到 300 → AI 面板收起。被**自动**收起的记 `panelAutoCollapsed`，窗口变宽（回差 24px）只
  自动打开这些；用户自己关的永不自动打开；自动收起不写 `saveSidebarCollapsed`。窄窗只限
  **显示宽**（`narrowWidthCap` → `sidebarShownWidth` / `aiPanelShownWidth`），`sidebarWidth` /
  `aiPanelWidth` 仍是用户宽，变宽后原样还原；拖拽起点用显示宽（tabDragSplit）。用户从任何入口
  打开面板都走 `sidebarCollapsed` / `showAiPanel` 的 watcher → `onPanelOpened`：
  打开**左栏**时 AI 面板先让位（`panelTreeFirst` → `planPanels` 的 `treeFirst`：AI 缩到 300 →
  左栏缩到 200 → AI 自动收起），左栏独自还放不下（主布局 < 736）才作**浮层抽屉**；这个标志
  一直留到用户关左栏或打开 AI 面板，期间拖宽拖窄都不会为了 AI 面板收掉左栏（dev-board#2884，
  此前 736–835 宽点左栏图标毫无反应）。打开 **AI 面板**时放不下就作浮层抽屉。浮层
  （`.as-overlay`）不挤文档；Esc、焦点进编辑器 iframe、点工作区或再点开关关闭；
  同时只开一个；AI 浮层开着时自动收起的左栏不会挤回来。截图临时 1px 几何：两栏被自动
  收起、恢复后自动回来、宽度不变（用例钉着）。审阅面板本来就是编辑器里的浮层，不在规划里。
  主窗口 `minWidth 760 / minHeight 520`。测试 `panel-width-limits.test.mjs`。
  单测 `frontend/tests/project-home/panel-width-limits.test.mjs`（`npm run test:project-home`）。
  同轮把桌面壳建窗尺寸夹进工作区（`desktop/main/main.js` 的 `createMainWindow`：
  `Math.min(1400, screen.getPrimaryDisplay().workAreaSize.width)`，高度同理）——工作区窄于
  1400x900 的屏上，裸常量会让窗口一出生就比屏幕大，而全仓没有任何 `mainWindow.setSize/
  setBounds`，这是「窗口超出屏幕」唯一的代码成因。护栏 `desktop/tests/main-window-bounds.test.js`
  （源码级断言，已挂进 `desktop/package.json` 的 test 脚本；main.js 一 require 就建窗拉服务，
  只能照 `native-theme-light.test.js` 的口径测）。
  **窗口大小 / 位置 / 最大化记忆（dev-board#1713，问题 18）**：`desktop/main/window-state.js` 存取 prefs 键
  `mainWindowStateV1`（最大化 / 全屏时记 `getNormalBounds()`）；建窗时 `restoreWindowOptions` 校验标题栏那条
  至少 100px 宽落在某块显示器工作区里（外接屏拔掉 → 退回默认尺寸、不给坐标），尺寸再夹进该屏工作区，
  经构造参数传入；最大化靠建窗后一次 `mainWindow.maximize()`——护栏里唯一放行的主窗口几何 setter。
  写入点：窗口 `close` 与 `before-quit`（⌘Q 走 `app.exit`，不发 close）。单测 `desktop/tests/window-state.test.js`。
