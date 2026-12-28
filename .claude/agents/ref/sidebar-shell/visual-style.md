# sidebar-shell / 标题、密度、颜色与尺寸

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 左栏面板的标题与密度（2026-08-17）

**左栏标题只有一个出处**：外壳的 `.sidebar-header`（`project-overview.vue`，渲染
`leftPaneTitle`）。此前各面板还各画各的 header，于是「诉讼可视化」「会议录音」
「股东大会核查」的标题在同一屏里出现两次，搜索面板靠把自己那份 `panel-title`
**注释掉**躲过去，dd-files 则让外壳整个跳过它（`leftPaneKey !== 'dd-files'`）——
四种写法并存。现在一律：**外壳出面板标题，面板自己只画分组头**。
dd-files 那个例外已取消，它 header 里的「＋」挪进了面板内部的分组头。

**密度令牌在 `App.vue` 的 `html { --awd-panel-* }`**，基准是插件广场
`MarketSidebarPanel`（维护者点过名的形态）：`--awd-panel-pad-x:10px` /
`--awd-panel-sec-h:26px`（分组头行高）/ `--awd-panel-row-h:28px` /
`--awd-panel-fs-sec:11px`(配 700 字重) / `--awd-panel-fs:12px` /
`--awd-panel-border:#D2DDD7` / `--awd-panel-accent:#1E4D45` 等（值随 `design/tokens/awd-palette.json` 走）。
**用 CSS 自定义属性而不是 scss 变量**：各面板的 `<style scoped>` 有的写 scss
有的写纯 css，自定义属性两边都能用且天然穿透 scoped。已套用：SearchPanel /
EasyVoicePane / DesensitizePane / LitigationVisualPanel / MeetingRecordingPanel /
DdFilesPanel / ShareholderMeetingPanel。新面板照抄这套，不要再自定义边距。

分组头的统一形制（各面板类名前缀不同但结构一致）：
`26px 行高 + 11px/700 标题 + 计数徽章（圆角 999px、#E9E6DC 底）+ spacer + 右侧动作`。

## CSS 体系

- **外壳形态（2026-08 IDE 布局升级；配色维持原浅色体系）**：曾整体深绿化（PR#243）但**维护者明确否决深色配色、已回退**——布局件保留：26px 底部状态条 `.status-bar`（等宽字体；左=variables/favorites/clipboard 工具入口 openToolFromStatusBar()，与底部抽屉联动；右=活跃文件/分屏/录制/版本工作状态真实信号）、顶栏/侧栏图标 SVG 化（config/icons.js ICONS + leftSidebarPlugins svgPaths，双态 PNG 不再新增）、插件广场 workbench 内嵌 tab。**配色现状（2026-08 更新）**：PR#243 那轮硬编码深绿 chrome 被否决回退，但 2026-08-26 起走的是另一条路——PR#625（dev-board#223）落地**颜色语义令牌化 + 浅色/深色双主题**：全部颜色收敛到 `App.vue` 里 `html[data-theme]` 上的 `--awd-*` 令牌，`utils/appTheme.js` 管三态切换（light/dark/system，默认 light）。写样式一律用 `var(--awd-*)`，**禁止再写硬编码浅色背景/深色文字**（uni.scss 的 `$uni-*`/`$brand-*` 是编译期静态值，不响应主题，别用在颜色上）；固定彩底（mint 选中条、深色 tooltip 气泡、登录页深色设备插画）的配对文字保持固定值，专用令牌 `--awd-text-on-mint`。新增令牌要同时更新 `appTheme.js` 的 `THEME_TOKEN_NAMES`（插件 iframe 主题注入的名单，dev-board#274）。
- 全局覆盖：`frontend/src/App.vue`（:15-65 只覆盖 uni-toast——uni-modal 已被 AwdDialog 接管，见「应用内对话框（AwdDialog，dev-board#849）」一节）。
- **awd-\* 类名约定**（King IDE 品牌清零后的通用弹窗/按钮样式，PR#171）：awd-dialog/-mask/-header/-title/-body/-footer、awd-btn/-primary/-secondary/-danger、awd-field/awd-input。**没有集中定义**——在 project-overview.vue（~:10180-10300）、ChatInterface.vue（~:2869 起）、FileTree.vue 各自 scoped 重复定义；改样式要多处同步。
- 外壳布局类：.header-tools:6904、.rail-btn:7009、.sidebar-left:7403/7905、.workbench:7455、.bottom-panel:7283/7510、.compact-mode:7478、.is-resizing:7927。
- **面板拖拽的跟手守卫是三件一套，删一件拖拽就会退化**（2026-08-20）：① `.is-resizing` 禁 transition；② `.is-resizing :deep(iframe)/:deep(webview)` 关 pointer-events——光标滑进嵌入文档父窗口就收不到 mousemove，拖拽会冻住；③ 桌面端浏览器 BrowserView 是原生层 CSS 管不到，靠 `desktopOverlayActive` 里那条 `resizing.active` 在拖拽期间隐藏。另外 `startResize/stopResize`（tabDragSplit.js）会锁/还原 body 的 cursor 与 user-select。编辑器窗格 `.editor-pane`/`.pane-content` 已拉平成方角（圆角卡片残留会在标签栏下沿与分栏缝露出底色弧口），别再给它们加 border-radius。
- **左栏收起把手（dev-board#1459）**：`.sidebar-collapse-anchor` 是 `.sidebar-left` 与 `.workbench` 之间的 14px 同级节点，与工作区同底色且不加分隔线；把手从分隔线向右凸出，不进入侧栏内容、滚动条或编辑器工具栏区域。拖拽与窗口回夹均扣除实测把手宽度，保留编辑区最小宽度。侧栏继续 `overflow:hidden`，宽度拖拽手柄仍在栏内 `right:0`，不要为显示收起按钮而放开整个侧栏的裁剪。

## 已知地雷（节选）

- **`rpx` 在 H5 上是会跟着视口缩放的**：uni-h5 把 rpx 编译成 `rem`（比例 10/320），
  运行时按移动端口径设根字号——`窗口宽 <= rpxCalcMaxDeviceWidth(默认960) ? 窗口宽 : 375`
  再除以 23.4375。桌面端窗口拖到 960 以下，根字号从 16px 一路涨到 40px，**全应用
  rpx 尺寸整体放大到 2.5 倍**（FileTree 149 处 rpx，表现最触目：图标与计数变巨大）。
  已在 `pages.json` 的 globalStyle 加 `rpxCalcMaxDeviceWidth: 0` 恒走 375 分支关掉，
  **别把这一行删了**；桌面端新写的固定尺寸一律用 px，不要再引 rpx。
  实现在 `@dcloudio/uni-h5` 的 `useRem()`。
- **padding 简写会把「让位」整条吃掉**：交通灯/窗口控件的保留区不要写成
  `html.is-mac .某顶栏 { padding-left: 88px }`——组件 scoped 样式里任何一条更高
  权重的 `padding:` 简写都会盖掉它（`.compact-mode .project-header { padding: 0 16px }`
  权重 (0,4,0)，窗口窄于 1360px 时必现，交通灯直接压在项目名上）。正确写法是
  在**页面自己的样式表里**、紧跟自己的 padding 简写写一行
  `padding-left: max(自己的边距, var(--awd-titlebar-safe-inline-start))`
  （变量定义在 App.vue，非桌面/全屏/非 mac 时为 0，max() 自动退回原值）。
  **padding 简写在哪出现，让位就得跟到哪**，包括 media query 里的那一份。
- **不要再用 uni 的 `<picker mode="selector">` 与 `<switch>`**：前者在 H5 上弹的是
  移动端底部抽屉（滚轮 + 取消/确定），后者尺寸写死只能靠 `transform: scale()` 硬缩。
  统一用 `components/AwdSelect.vue`（API 与 picker 对齐：range/value，差别是 change
  直接抛下标；菜单 fixed 定位避开 scroll-view 裁剪，下方装不下时向上开）与
  `components/AwdSwitch.vue`（change 直接抛布尔值）。

## 左栏统一标准（2026-09-15，dev-board#648/#651）

标准与脱敏路径见 `docs/dev-notes/sidebar-ui-standard.md`。项目概览在窄栏使用扁平字段/统计行；脱敏主路径为选文件→核查预览→生成副本，补充词/识别规则折叠，密码在预览后出现。录音保留异步进度/安装入口，统一主题与错误状态。动态尽调 CSS 在独立仓库 PR#2，详见 `docs/dev-notes/addon-sidebar-alignment.md`，未签名发布不能当作客户端已更新。
