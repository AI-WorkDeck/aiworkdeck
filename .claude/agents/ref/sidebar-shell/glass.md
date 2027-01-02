# 毛玻璃

> 从 `.claude/agents/sidebar-shell.md` 的索引进入。

## 毛玻璃（dev-board#2764）

外观菜单「毛玻璃：关闭 / 磨砂 / 通透」；关闭时界面与没有这个功能时一致。

- **设置与生效分开**：`utils/glass.js` 存设置（`awd_glass`），`<html>` 上只挂生效结果——`data-glass="frosted|clear"`（浮层模糊身后的页面）、`data-glass-window`（窗口本身透出桌面）。系统「减少透明度」「增强对比度」、macOS 低电量模式时两个属性都摘掉，菜单里说明原因。
- **窗口**：`desktop/main/window-glass.js`，macOS 用 vibrancy（磨砂 `popover`、通透 `fullscreen-ui`，是八种材质里实测最透的几种），Windows 11 22H2 起用 acrylic；其它系统与浏览器版窗口保持实底，只有浮层模糊。开启时先换窗口再换页面，关闭时先换页面再换窗口，顺序反了会闪黑。**建窗时必须带着材质建**（关闭也是，`created()` 马上摘掉）：后加材质的窗口帧间不清底，任何带模糊的菜单打开时左栏会一帧帧叠成实底，只有真窗口看得出来。全屏时窗口转实底。主进程读 prefs 在建窗时才读（模块加载时 `prefs` 还没初始化）。
- **玻璃面只有两种**，规则全在 `styles/glass.css`：① 外框 = 顶栏、rail、左栏；② `.awd-float` = 菜单、下拉、选择器、气泡。文档、AI 回答、表格、表单、弹窗本体一律实底。
- **新增菜单**：加 `awd-float` 类，自己的实底背景照写（关闭时用）。子菜单嵌在父菜单 DOM 里的，父级再加 `awd-float-parent`（带 backdrop-filter 的元素会挡住内层元素的取景，也会成为 fixed 后代的定位基准）。弹窗遮罩加 `awd-scrim`（模糊值走 `--awd-glass-filter-scrim`：透明窗口里必须带 `url('#awd-glass-opaque')`，否则侧栏和顶栏的清晰文字会叠在模糊层上，Windows 11 实机查到）。组件里不许自己写 `backdrop-filter: blur(数值)`。
- **菜单的透明遮罩必须挂 `v-awd-outside`**（`utils/outsidePress.js`，dev-board#3203）：不挂的话，开着菜单点回文档只会关菜单，接着打的字丢失或落到旧光标处。遮罩照旧用 `@tap`/`@click` 关菜单，指令会替它点。弹窗的暗底不挂。测试里自己 `createApp` 的要登记 `awd-outside`。原理见 doc-editor 的 `input-and-ime.md`。
- **浮层打开不许淡入**：带 `backdrop-filter` 的元素（或它的祖先）一有 `opacity` 动画，淡入期间身后的清晰文字会直接透出来。玻璃和文字第一帧就完整，整体滑 6px（glass.css 统一处理）；也不要逐项给菜单内容加动画，每项会各成一层，菜单先空 0.1 秒；弹窗遮罩让模糊值自己从 0 长起来。
- **项目切换菜单用 `v-glass-through`**（`utils/glassThrough.js`）：左栏按菜单大小开一个口，菜单底下直接是窗口的玻璃，桌面颜色能透出来；菜单为此收在左栏宽度内，放不下就退回普通浮层。口只开在左栏上：开在整页上每帧要多花 4.5 ms（实测），别的菜单也不要用。
- **默认值**：全新安装为磨砂；升级上来的保持关闭，进工作台后提示一次（`takeGlassHint`）。只在带窗口玻璃的桌面壳里判定，浏览器版默认关闭。
- **数值只在** `brand/<品牌>/theme.json` 的 `glass`，改完跑 `node scripts/generate-tokens.mjs`；品牌不写这一段就没有毛玻璃，也没有这个设置。
- 玻璃上的二、三级文字和强调字会自动加深（`--awd-text-2/3`、`--awd-accent-text` 在玻璃范围内重新取值）；`--awd-panel-*` 在 `<html>` 上就算好了，所以要在玻璃范围内再写一遍。
- 回归：`tests/design-system/glass.test.mjs`（对比度 ≥ 4.5:1，全部皮肤；禁止单写模糊）、`desktop/tests/window-glass.test.js`、`tests/project-home/glass-ui.mjs`（无头浏览器走查出图，窗口透出部分是替身，不代表真机）。
