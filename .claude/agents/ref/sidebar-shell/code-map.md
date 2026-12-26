# sidebar-shell / project-overview.vue 内部地图

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## project-overview.vue 内部地图（4939 行，主战场）

> **下面这份 :xxx 行号地图早于「project-overview 分阶段拆分」，多数已漂（实测：
> project-header :3 → :4、left-rail :172 → :210、sidebar-left :354 → :427、
> workbench :595 → :656、data() :1314 → :1560、computed :1557 → :1814、
> methods :2261 → :2671）。结构描述仍然准确，**引用任何具体行号前自己 grep 一遍**。
> 已实测的锚点：`switchToProject` :2743（内部 reLaunch 在 :2747）、`goAllProjects` :2755、
> `goToUserProfile` :3825、`goToSystemSettings` :3828、`isActiveOverviewInstance` :3439、
> `beforeUnmount` :2084、`onLoad` :2203、`onShow` :2287、`mounted` :2348、
> 顶栏切换器的 `.switcher-all`「全部项目…」:41。`toggleLeftPane` **已不在本文件里**，
> 拆到同目录 `panelSwitching.js:7`。

三大块：template :1-1425 / script :1427-4936 / style **已外置**——`:4939` 只有一行
`<style lang="scss" scoped src="./project-overview.scss">`，样式实体在同目录
`project-overview.scss`（4316 行）。逻辑也已拆出十个同目录 .js 模块：
`agentClientActions` / `clipboardBridge` / `evidenceLinkActions`（拖到编辑器建链、
filelink 点击定位、多 target 弹窗、method 小条；契约见 ref/ai-doc-bridge/evidence-link.md「EvidenceLink 契约 → 前端」）/
`fileOpenTabs` / `librePool` / `ocrActions` / `ocrCapture` / `panelSwitching` / `stagingArea` /
`tabDragSplit`（都以 mixin 形式并进页面）。另有零依赖纯函数模块
`activeTabContext.js`（哪个标签能当活跃文档 / 能拖进 AI 上下文，见下面「非文件标签不能当活跃文档」一节）。侧栏原 `FileLinkDropZone` 已删，拖拽关联的落点是编辑器画布。
布局是四列：常驻 rail（Activity Bar）→ 可收起左栏 sidebar-left → 中间 workbench（含底部工具抽屉）→ 右侧 AI 面板。

**template**
- project-header 顶部条；header-tools（开关：左栏、底栏、右栏、分屏、截图OCR、浏览器、活动记录、客户视图）。
  **账户入口在顶栏右上角**、活动记录右侧：`components/account/AccountEntry.vue`（根 `.header-account`，未登录「登录」按钮
  `.header-login-btn` / 已登录头像 `.avatar-btn` + 下拉），试用 / 宽限 / 余额不足三枚 chip 并进下拉的提醒行，不单独占顶栏
  （见「工作台无项目态与欢迎标签」一节的「顶栏账户入口」）。沿革：dev-board#1047（2026-09-29）曾把它挪到 rail 底部并加了
  设置齿轮，同日 13:22 维护者要求改回右上角（dev-board#1062），齿轮撤掉。
  无项目态下顶栏左侧只有应用名（没有项目切换器 / 协作 chip / 负责人一行），AI 开关、截图、工作记录三个按钮不渲染。
- left-rail：插件按钮 v-for LEFT_SIDEBAR_PLUGINS（@tap toggleLeftPane）、spacer、暂存区、成员堆叠。
  **齿轮与头像都不在 rail 上了**（2026-08-19）；插件广场按钮也不在了，它升成了
  LEFT_SIDEBAR_PLUGINS 数组里的一项（key `market`）。
- sidebar-left：sidebar-header（标题=leftPaneTitle）、sidebar-content 按 leftPaneKey 分支
  （files→FileTree、dd-files→DdFilesPanel（CLIENT 或云端轨道律师）、
  **home→ProjectHomePane compact**、**voice→内联 tab 宿主**（EasyVoicePane /
  MeetingRecordingPanel）、desensitize、search、version、market→MarketSidebarPanel、
  litigation-visual、动态插件→PluginPane）、拖拽手柄。
- :595-911 workbench：Tab 栏（左:602 / 右:639 仅 splitMode）、编辑器区:676（左窗格:688、右窗格:762）、bottom-panel:833（v-if showToolsPanel **且 bottomToolsList 非空**，activeToolKey：停在 bottom 档的面板，见「面板停靠」一节）。
- :912-983 ai-panel（`v-if="aiPanelMounted" v-show="showAiPanel"`：第一次打开才挂、之后只切显隐，**不许改回 v-if showAiPanel**——关右栏会卸掉 ChatInterface，当前会话与进行中的流一起丢，v0.49.0 BUG-20，`tests/project-home/ai-panel-toggle-keeps-conversation.test.mjs` 守着；内容整块交 ChatInterface:924，历史下拉:961）。

- :984-1213 根级弹窗层（AI导出Word/图片预览/截图保存/OCR浮层/文件关联/拖拽蒙层）。

**script**
- :1216-1290 imports（配置 leftSidebarPlugins/fileActions/tools/workbenchActions）；:1291-1313 components。
- :1314-1556 data()：布局状态集中 :1335-1372——sidebarWidth(260)/sidebarCollapsed/leftPaneKey(null)/showAiPanel/aiPanelWidth(360)/showToolsPanel/toolsPanelHeight(260)/activeToolKey('variables')/splitMode/stagingPinned/resizing(统一拖拽对象)/lastActiveIdsByMode；dynamicPlugins :1551。
- :1557-1780 computed：LEFT_SIDEBAR_PLUGINS:1581（合并动态 :1588）、isClientView:1609、leftPaneTitle:1619。
- 生命周期：beforeUnmount:1781（多实例守卫，只清指向自身的活跃指针）、onLoad:1882、onShow:1932（返回时重新接管全局处理器）、mounted:1988（事件监听登记）。注意有个 beforeDestroy 误嵌在 methods 内（~:5344）。
- :2261-6729 methods：**toggleLeftPane :2988**、goToSystemSettings:4498、toggleSidebar:4528、toggleAiPanel:4532、toggleToolsPanel:4544、triggerWorkbenchResize:4550、toggleSplitMode:4817、动态插件加载:6266。
