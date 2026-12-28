---
name: sidebar-shell
description: 侧边栏与工作台外壳领域。任务涉及左侧 rail/左栏、工作台四列布局、面板切换、页面路由与页面栈、设置入口、project-overview.vue 结构、CSS 体系时，先读本文档再动代码。
---

# 侧边栏与工作台外壳 领域地图

## 原生菜单离开前保存（dev-board#2889）

`appMenuBridge` 的新建项目（含快捷键）、最近项目、切换项目和关闭项目，位于工作台时须交 `menuCommands` 的 `leaveWorkbench`，不能直接 `uni.reLaunch`。打开文件/文件夹沿用 `localOpenCoordinator` 的同一出口；工作台之外保持原导航。回归：`menu-departure-save.test.mjs`。

## 目录入口统一（dev-board#1582，2026-10-28）

`projects` 不再占 rail 或左栏面板。顶部具名项目与无项目态共用完整目录切换器，支持搜索，按本机最近访问优先排列；不再只截取最近几项。欢迎页「更多」展开 `components/welcome/FolderCatalog.vue` 的完整本机目录列表，账户项目由 `components/project-list/AccountProjectCatalog.vue` 承载，保留协作入口和 CLIENT 权限边界。

旧 `pages/project-list` 薄壳仍传 `?pane=projects`，旧 `toggleLeftPane('projects')` 也保留兼容；两者统一进入 `openProjectsPane()`，切到 IDE 模式、打开欢迎标签并递增 `welcomeCatalogRequest` 展开全部目录，不再切左栏。已有项目的存储值 `projects` 经 `migrateLeftPaneKey` 回到 `files`；无项目默认 `NO_PROJECT_DEFAULT_PANE=null`，空面板收栏，不主动展开插件广场。显式选择合法全局面板仍可展开，文件树等项目级面板继续受无项目守卫保护。

这轮只调整入口与列表承载，不迁移文件、记忆或项目 ID。项目切换继续经过原保存出口；当前项目选择不重建工作台。回归入口：`folder-entry-shell.test.mjs`、`welcome-tab.test.mjs`、`loose-files-workspace.test.mjs` 与 `check:nav:full`；下方旧日期实测记录保留为历史证据，旧 projects 面板描述以本节为准。

## 团队知识库标签（dev-board#1895）

`tabType:'vault'` 是全局单例（id `'vault'`），开在聚焦栏，`vaultTab.js` 零依赖方法组；已登记 `NON_FILE_TAB_TYPES`、`SINGLETON_TAB_TYPES`、`SERIALIZERS`、`LOCALIZED_NAME_KEYS`、图标 `GLYPHS.bookSearch`，左右两栏各一条 `<VaultWorkspace v-else-if>`。rail 键 `vault` 是**启动器**：`toggleLeftPane('vault')` 在无项目闸之后直接 `openVaultTab()` 并返回，不改左栏面板；因而进了 `NO_PROJECT_PANE_KEYS`。另有命令 `go.vault`（`wb:goVault`）与深链 `?tab=vault`。领域细节见 `team-vault.md`。

## 助理（dev-board#2588）

rail 键 `assistants`（排在 `home` 之后，角标 = 所有助理待决定数之和）开左栏面板 `components/assistants/AssistantsPane.vue`；只有一个助理时点 rail 顺手打开它。门是宿主的 `assistantsAvailable`（`isDesktopHost() && !isClientView`），无项目态可用（在 `NO_PROJECT_PANE_KEYS` 里）。

rail 短标签走 `workbench.railLabelAssistants`（按钮与 rail 同宽 56px，标签 10px 字、两边各留 3px，可用 50px；超了会截断，不留就压到左边的选中条）。

`tabType:'assistant'` **不是单例**：每个助理一个标签，id `assistant:<助理 id>`，方法组 `assistantTab.js`（零依赖，接口走宿主的 `assistantsApi()`）。已登记 `NON_FILE_TAB_TYPES`、`SERIALIZERS`、图标是它的头像（标签条两处 `AssistantAvatar small`，别处回落 `GLYPHS.user`）；不进 `SINGLETON_TAB_TYPES`、`PROJECT_ONLY_KINDS`、`LOCALIZED_NAME_KEYS`（名字是助理名，随清单刷新对齐）。恢复快照前核对清单，删掉的助理不恢复；读不到清单时先留着，下一次刷新再关。没发出去的草稿存进快照（写快照前 `keepAssistantDrafts()` 从输入框收）。深链 `?tab=assistant&assistantId=&conversationId=`，命令 `go.assistant`。

- 清单只有一份：宿主 `assistantState`（左栏、角标、助理页头部都读它），搭 `messageCenterTab` 的 30 秒节拍（`pollAssistants`）、看得见助理时每 5 秒（`pollVisibleAssistants`）加 `awd:message-center-changed` / `awd:assignments-changed` 刷新。左栏与助理页的宿主动作一律经注入的 `assistantHost`。
- **隐藏工作区绝不能当案件打开**：`homeProjectId` 指向 `projectType === 'ASSISTANT'` 的项目。拿着外来项目 id 要跳转的地方先问 `assistantWorkspaceOf(projectId)`（重启恢复 `restartRecovery.js`、消息跳转 `openMessageTarget` 已接）；总兜底在 `loadProjectInfo`，读到 ASSISTANT 就 `leaveHiddenWorkspace()` 换成无项目态并打开那个助理。
- **一个画面一个对话**：任一看得见的窗格是助理（`assistantVisible`，不看焦点）且右栏正是 AI 对话（`rightPaneKey === 'ai'`）时，`syncAiPanelForAssistant` 收起右栏（只切 `showAiPanel`，ChatInterface 不卸载），都不是了才恢复；停着别的插件不动；期间用户自己打开了右栏就不再替他动。对话模式下打开助理先回工作台模式。
- 助理对话是第二个 ChatInterface 实例（`assistant-mode`，`projectId` = 助理的 `homeProjectId` 隐藏工作区）。`$refs.chatInterface` 仍只指右栏那一个；助理页的编辑器指令由 `AssistantChat` 直接回绝，不进 `handleClientAction`。AI 菜单命令在助理标签有焦点时作用于它（`focusedAssistantWorkspace()`），「模式」三项此时禁用（`aiModeFixed`）。
- **助理写的文件**：`openAssistantFile` 先在它的隐藏工作区里找，开成普通文件标签，另带 `workspaceProjectId` 与 `assistantId`。编辑器的 `project-id` / `can-write` 一律用 `tabProjectId(file)` / `canWriteTab(file)`，新增编辑器或预览时照做；这种标签不当活跃文档（`isContextEligibleTab`、`getActiveAiTargetFile`、`isInsightDoc`、`getPluginActiveEditor` 都排除），快照按助理恢复、无项目态也恢复。**案件对话的编辑器命令读写都不许落到它上面**：后端这时没有目标编号可给，`agentClientActions.editorHoldsAssistantFile()` 在派发那一刻按执行器反查（Word / Excel / PPT 同一条路），没指明别的文档时回执与对话里用户消息下的一行都是 `assistants.file.notInMatter`（`rejectAgentEditorTarget` → `ChatInterface.addContextNotice`）；发消息时另带 `assistantFileOpen`（`ChatInterface` 的 `sendMessage` 包装默认带上，各条发送路径不用自己写；普通发送取 `attempt` 快照里的），编排器据此在用户消息尾部说明实情，免得模型不调工具直接答「没有打开的文档」；编辑器右键与段落面板的「交给 AI」由 `onEditorAiPrompt` 拦下。它也不计入当前案件的工作记录（`activityTracker` 四处调用点）。助理删掉时这些标签一起关。新增「把当前编辑器交给谁」的入口时照此排除。文档上方 `AssistantFileBar` 与对话里的文件卡片（`fileActions`）给「存到案件…」。
- 「交办」「待你决定」由 `AssistantWorkspace` 每 5 秒重读（窗口不可见时停）；这一拍与清单那一拍都走 `utils/pollGate.js`：上一次没回来就跳过，连着出错放慢到 15、60 秒，成功即恢复；看得见助理时交办跑完不弹提示，只有数字亮一下。其他页面的交办提示 6 秒自动收起、同一时刻只有一条（`messageCenterTab.showNotice`）。
- **模板名与默认助理的名字跟着界面语言**（`utils/assistantNames.js`）：模板名按 `key` 取 `assistants.templates.*`，接口的 `name` 只作兜底（后端只有中英两版，设定全文也是）。默认助理没改过名时（库里仍是「我的助理」/「My assistant」，即 `AssistantTemplates.DEFAULT_NAME_*`）显示 `assistants.defaultName`，库里不改；清单统一在 `nameAssistants()` 换（`name` 是显示用的，`storedName` 是库里的），交办行看 `assistantIsDefault`。新加显示助理名的地方照此办。
- 版式：助理页各处的左右边线都是 `--ast-gutter`（定义在 `.ast-page`），新分页用它做 `padding-inline`，顶部 20px。

## 文件树的「不给 AI 看」（dev-board#2801）
右键「不给 AI 看 / 改回给 AI 看」（显示条件同客户权限那项），文件名旁有标记；流程在 `utils/aiAccess.js`，脱敏后的那一问共用它。打开着的标签也带 `aiBlocked`（`tabSnapshot.js` 的 `FRESH_FILE_FIELDS`，随文件树刷新），编辑器命令据它拦。`awd:open-settings {nav:'memory', service:'project'}` 直接停在本项目的记忆。

## 资源管理器内的搜索（dev-board#1471）

搜索入口在资源管理器标题栏、新建之前；`plugin-search` 仍是搜索态的面板 key，旧 `search` 别名和菜单调用继续走原路。`isExplorerPane` 将 files / plugin-search 统一为资源管理器标题与 rail 高亮，顶部按钮可返回文件目录。FileTree 继续用 v-show 保活，搜索期间不重建树；`syncFileTreeSelectionWithActiveTab` 在搜索态跳过隐藏树定位，打开结果不改变返回目录的位置。搜索本体仍为原 PluginPane + search 插件，启停、全文、标签、打开文件及取消请求契约不变；SearchPanel 挂载时聚焦输入框。

独立搜索图标在 `panelDocking.applyPanelDocks` 最后过滤，不能从 dynamicPlugins 删除，也不能只滤 base 数组（停靠 extras 会补回来）。搜索按钮遵循插件可用性；禁用/卸载仍按动态插件加载链回落 files。

回归：`frontend/tests/project-home/explorer-search.test.mjs`（真实模板/事件、菜单、停靠回补、旧 key、隐藏树定位），搜索业务与打包浏览器测试仍使用原入口。

职责边界：工作台整体布局、左侧 rail 与左栏、面板切换状态机、页面路由。各面板内部逻辑归 utility-tools / plugin-system；右栏聊天内容归 ai-chat；编辑器归 doc-editor。

## 账户浮层、左栏收起入口与 AI 首屏（dev-board#1417/#1418/#1419）

`AccountEntry.vue` 的账户下拉通过每实例独立 holder 加入 `overlayState`；menuOpen 同步持有/释放，退出账户或卸载也释放。原生 BrowserView 无法被 DOM z-index 盖住，仍由工作台唯一 `desktopOverlayActive` watcher 隐藏/恢复，不能让组件直接操作主进程显隐。别的浮层未关闭时不恢复网页。

左栏收起入口从 rail 底部移至展开左栏右缘靠顶部的 14×32px 窄左箭头卡；收起后卡片消失，rail 同项点击和顶栏开关继续收展。三条路径仍走 `toggleSidebar`，保留持久化及布局重算，不改变拖拽宽度。

每次 `onLoad` 进入有项目的工作台，默认调用一次既有 `toggleAiPanel` 显示 AI；无项目欢迎态仍不挂 AI。本地免登项目同样可发现入口，不等待账户请求。当前代码没有 AI 关闭状态持久化读取；默认开启不在 `onShow`、账户刷新或焦点恢复中执行，用户本次手动关闭后保持关闭；重新打开/切换项目再默认开启。深链会话先标记不恢复旧会话，不能让首开恢复抢掉指定会话。懒挂载 + v-show 保活契约不变。

回归：`ai-panel-default-open`、`sidebar-collapse`、`account-entry-account-changed`。`tests/project-home/shell-native-ui.mjs` 使用临时 profile、真实账户组件/浮层 watcher/BrowserView 注册表和合成原生网页验证遮挡、恢复与并存浮层，并保留 OS 窗口截图；不连接产品后端，也不等于正式客户端或 Windows 验收。`SHELL_UI_BASELINE=1` 从修复前基线 `9121174e1`（可用 `SHELL_UI_BASELINE_REF` 覆盖）读取旧账户组件作病灶对照。

诉讼可视化（dev-board#1627）选择 `plugin-litigation-visual` 时收起右侧普通 AI 面板，保留已挂载的 ChatInterface 和原会话；右侧其他插件不受影响。确认、后续提问及专属记录在左侧完成，通用历史不能接管专属实时连接；普通项目的 AI 首开规则不变。回归见 `ai-panel-default-open.test.mjs` 与诉讼领域文档。

## 更新状态与项目打开入口（dev-board#1401/#1403）

工作台顶栏右侧工具组左边挂 `components/DesktopUpdateIndicator.vue`，直接消费 `host.update` 的 `{type,state}` 事件，挂载先订阅后取快照，旧快照不得覆盖更新的事件。检查/下载/原生准备持续显示；下载百分比只取真实字节，`preparing` 不显示虚构进度，`ready` 才允许点击原有 `host.update.restart()` 保存退出链。失败保留详情和重试；退出取消后恢复可点击。详情浮层用独立 holder 接入 `overlayState`，避免被 BrowserView 盖住，卸载必须退订及释放。菜单检查完成、后台就绪、工作台重挂载都不自动弹重启框；旧 `appUpdate` 底栏与自动提示已移除。

`ProjectListPane` 桌面顶部顺序为打开文件夹（主按钮）、打开文件（次按钮），然后团队案件库。用说明文字交代该面板查找/切换已有项目，具体文件在资源管理器；不再有独立新建目录弹窗，目录选择器既有 `createDirectory` 支持新建，浏览器仍保留托管项目创建。复用 `ideOpen` / `localOpenCoordinator`，切换前保存，取消不换项目，单文件走隐藏 loose-files 工作区。CLIENT 仍隐藏这些操作；协作入口不删。回归 `desktop-update-indicator.test.mjs`、`project-list-open-actions.test.mjs` 与导航契约。

## 客户协作标签与账号边界（dev-board#1421）

`ddClientTab.js` 打开全局单例 `tabType:'dd-client'`；静态 rail 的 `dd-client` 与欢迎页 `open-client-workspace` 事件共用这一入口，无项目态也可见。客户在标签内输入邀请码，只建立独立项目连接，不写主会话或改变 `currentUser.role`。两侧编辑区挂 `DdClientWorkspace`，快照仅保存标签元数据，不保存连接凭据；`fileKind` 排除其文档上下文。工作台每 15 秒查询已连接项目通知（非活跃页面实例不查询），卸载停止；客户 rail 显示未读数，律师云端尽调 rail/侧栏显示提交与申诉通知。`panelSwitching` 对当前云端/CLIENT 的 `dd-files` 保留原 key，只有已不适用的旧偏好才迁回 files。

## 工作台视觉层次（dev-board#1365）

`project-overview.scss` 的 `--awd-workbench-header-height` 统一资源管理器标题、中间标签栏和右侧 dock 页签的实际盒高（37px，含边线）；不要单独缩矮右侧 tab。`--awd-workbench-divider` 使用现有弱分隔令牌，rail 与左栏共用底色，内容区用 surface 区分。FileTree 的奇偶行底色必须保留以便逐行定位；悬停、选中与拖入提示仍独立。用户明确要求斑马纹不能因视觉简化而直接取消。

Windows 顶栏（dev-board#1370）由 `App.vue` 平台样式分成菜单行与项目/工具行，不重复展示中央 Logo，保留原生窗口控件的右侧安全区。全局平台样式必须显式覆盖 `.page-project-overview.compact-mode`：项目 scoped 样式会增加属性选择器权重，单靠全局加载顺序不能覆盖窄屏的高度和 padding。非 Windows 布局中央保留绝对居中的 100px 品牌标志（`left: 50%` 相对 padding-box），`.header-left` 按 `calc(50% - (var(--awd-header-pad-start) - var(--awd-header-pad-end)) / 2 - 64px)` 限制最大宽度，使长协作状态 chip 与 `.project-meta` 在 1440px 等宽度下优先收缩省略、不压中央标志；`.header-left`、`.project-info`、`.project-title-row` 不得设 `overflow: hidden`，否则会截断 `.switcher-menu` 最近项目下拉。原生拖拽验收同时检查顶栏几何不重叠及真实鼠标菜单开关。

**Windows 顶栏中段必须显示（0.98.0）**：中段 `.header-center` 现在是「对话 | 工作台」开关（dev-board#1479），也是两种视图之间唯一的直接切换入口。#1162 为当时的 Logo 加的 `html.is-win .project-header .header-center { display: none; }` 让开关在所有 Windows 版本上都不可见，已删除；不得再按平台隐藏中段。开关在 Windows 第二行，不进右上 148px 原生窗控区。临时项目的两枚按钮（`.scratch-promote-btn`）可缩、省略并带 title，否则 760px 时会盖住开关。回归：`workbench-header-layout.test.mjs`（无 is-win 隐藏规则）与 `titlebar-alignment-ui.mjs`（三平台 × 中/英/阿、临时项目：开关可见、中心可点中、拖拽区、点击切换两向）。

顶栏对齐（dev-board#1567）：普通与 compact 模式共用 40px 内容高度，避免窗口缩窄时相对 macOS 交通灯下移；项目名保留 block 单行省略，以控件高度减边框作为行高，箭头与状态内容显式居中。768px 以下中央模式组进入正常横向布局，不再把固定高度标题栏改成纵向堆叠。`tests/project-home/titlebar-alignment-ui.mjs` 用合成 API 在真实 H5 上检查中英、四种宽度及三种平台 CSS；平台 CSS 模拟不等于 Windows 原生验收。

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
## 新建空白文档与文件比对（dev-board#1102）

`LocalFileStorageService.createFromTemplate` 在配置模板不存在时使用 POI 生成有效的空白 DOCX，不能落成零字节文件，否则 Tika 全文读取与比对会失败；读取缺失文件仍抛错，不在读路径创建模板。回归 `BlankTemplateCompareRegressionTest` 覆盖有内容 A、空白 B 及真实缺失负例。

`onCompareDialogConfirm` 先保存本次两份文档已打开且待保存的 Office 实例，最后重查 dirty/saving；失败保留对话框重试，不保存无关文档。等待期间取消、换比较对象或切项目，不打开过期比对。回归 `compare-flush-before-diff.test.mjs`。差异数等待 Monaco `onDidUpdateDiff` 更新，不能只在 `nextTick` 读取尚未完成的结果（dev-board#1104）；关闭标签释放监听。

## 资源管理器新建菜单（dev-board#1444/#1445）

顶部新建由 `FileTree.openCreateMenu` 打开 `ExplorerCreateMenu.vue`：Word / PPT / Excel / Markdown（.md）/ 纯文本（.txt）/ 录音。空白处右键的新建文件带相同文件类型子菜单，文件夹直接建 `Untitled Folder`（同目录重名从 `Untitled Folder 2` 递增），不弹命名框；文件保留命名框与 Word 插件模板入口。MD/TXT 复用命名、落点与重名处理；LocalFileStorageService 为两者创建零字节文本，不能回落到 DOCX 模板（dev-board#1557）。工具栏使用选中项对应目录，空白右键使用当前浏览层级；打开菜单时捕获落点，回收站不提供新建。

新建文件夹成功后通过 `revealFile` 定位到新条目（dev-board#1469）；标签视图切回文件夹视图。定位成功同步 `activeFolderId`，后续新建文档落在当前选中的新目录。定位时既展开父目录，也补足目标和父目录所在的每目录 100 项渲染窗口，然后在当前 FileTree 实例内滚动，不能只刷新列表后提示成功。`loadFiles` 保留最新请求的 Promise，创建定位等待当前请求与下一帧标签选中态同步；旧请求被通知/聚焦刷新作废时不能提前定位或提示成功。创建或刷新期间切换项目，不选择旧项目的新条目。回归 `file-tree-created-folder-visible.test.mjs`；`created-folder-visible-ui.mjs` 用真实 Uni 工作台、合成 API 验证 148 个同级文件夹后的根目录/子目录创建、选中与可见滚动、继续在新目录创建文档，不代表用户客户端或真实落盘已验。

子菜单按实际尺寸贴近主项，靠右边缘时向左翻转、垂直限制在视口内；`utils/menuAim.js` 判断鼠标到子菜单近侧上下角的安全三角区，穿越其他行时暂不关闭，停留 350ms 或离开三角区后切换。这是 [safe polygon/menu aim](https://floating-ui.com/docs/useHover#safepolygon) 思路，没有固定“三角形比例”；按鼠标与实际菜单位置计算。支持键盘方向键、Enter、Escape 和焦点返回。浮层按每实例 holder 接入 `overlayState`，由工作台统一隐藏原生 BrowserView，关闭/卸载必须释放。

录音由 `explorerRecording.js` 接收可信宿主点击，打开 voice 插件录音 tab、检查原有转写告知并调用全局 recorder。沿用 `recording-focus` 排队消息，不引用已经移出工作台的旧面板 ref；插件自行发起的录音仍走原有确认。插件未启用引导现有详情页；已有录音只定位，启动中离页通过 signal 取消，真正开始后切面板不断录。用户首次麦克风授权仍由系统处理。

欢迎页快捷栏的“开始录音”同样走 `explorerRecording.onWelcomeStartRecording`（dev-board#1618）：无项目时先准备既有随手工作区，准备期间复用启动锁和离页取消；已有项目沿用当前写权限。左右欢迎标签均接线，文案复用 `meeting.startRecording`。

空白 PPTX/XLSX 在 `LocalFileStorageService.createFromTemplate` 按扩展名生成一张幻灯片／一个工作表，不能复用 Word 模板。`BlankOfficeTemplateTest` 实际重新解析文件。前端回归：`file-tree-new-file-naming`、`file-tree-create-target`、`menu-aim`、`meeting-recorder/explorer-recording`；`tests/project-home/explorer-create-ui.mjs` 用隔离浏览器和合成 HTTP 验实际工作台入口、三格式创建、目录编号、子菜单斜向路径和键盘操作，不代表正式客户端与真实麦克风权限已验。

## 文档标签与左栏独立（2026-09-10，dev-board#555/#556）

`fileOpenTabs.activateTab` 不得修改 `leftPaneKey` 或 `sidebarCollapsed`；文件树已挂载时仍可同步选中项。
`isTabVisible` 对普通文档返回 true，左栏停在脱敏等功能区时仍能编辑；尽调/动态插件等特殊标签保留各自规则。
`openFile` 按文件 id（统一字符串比较）和 tabType，在两侧窗格查找已有标签并聚焦，保留已有 id 类型和编辑器实例。
当前窗格优先；另一侧有该文件时转到另一侧。用户明确拖拽分屏仍由 `tabDragSplit` 管理，不与普通重复打开混淆。
回归：`frontend/tests/project-home/file-tab-focus.test.mjs`。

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
filelink 点击定位、多 target 弹窗、method 小条；契约见 ai-doc-bridge.md「EvidenceLink 契约 → 前端」）/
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

**AI 历史下拉（`.ai-dropdown-panel`，dev-board#796）**：顶部过滤框 + 每行悬停出「重命名 / 置顶 / 删除」。
- 过滤是**纯前端**的（computed `filteredChatHistoryList`，标题 + 末条预览子串匹配，忽略大小写），不发请求。
  **只影响展示**：`historyBadge`、未读判定、深链查找读的都是全量的 `chatHistoryList`，别改成读过滤后的那份。
- 三个端点后端一直都有（`AiChatController` 的 `POST /conversation/{id}/title`、
  新增的 `POST /conversation/{id}/pin`、`DELETE /conversation/{id}`），F10 说的「用户改不了标题」
  是**前端没接线**，不是能力缺失。
- **行内操作必须 `@tap.stop`**：整行点击就是打开会话，不拦住的话点「删除」会先把它打开一遍。
- 重命名是行内 input：`:maxlength="60"`（后端校验 1-60），提交走 `@confirm` + `@blur` 两个入口，
  所以 `commitRenameConversation` 自带防重入（回车之后紧跟一次 blur）；取值优先读事件自带的
  `detail.value`——uni 的 v-model 有 100ms 节流，打完字立刻回车时 `renameDraft` 还是旧值。
- 置顶排序**在后端做**（`ProjectAiMessageService.listConversations` 稳定排序，置顶项在前），
  前端只渲染 `chat.pinned` 标记并在切换后重拉列表，不自己排。
- 删除确认框要写明「产物与检查点不随删」（后端 `deleteConversation` 只删消息本体）。
  删的是当前打开的那条时，页面与 ChatInterface 都要回到空会话——留在原地会是一个指向已不存在
  会话的空壳，再发一条消息还会把它复活。
- :984-1213 根级弹窗层（AI导出Word/图片预览/截图保存/OCR浮层/文件关联/拖拽蒙层）。

**script**
- :1216-1290 imports（配置 leftSidebarPlugins/fileActions/tools/workbenchActions）；:1291-1313 components。
- :1314-1556 data()：布局状态集中 :1335-1372——sidebarWidth(260)/sidebarCollapsed/leftPaneKey(null)/showAiPanel/aiPanelWidth(360)/showToolsPanel/toolsPanelHeight(260)/activeToolKey('variables')/splitMode/stagingPinned/resizing(统一拖拽对象)/lastActiveIdsByMode；dynamicPlugins :1551。
- :1557-1780 computed：LEFT_SIDEBAR_PLUGINS:1581（合并动态 :1588）、isClientView:1609、leftPaneTitle:1619。
- 生命周期：beforeUnmount:1781（多实例守卫，只清指向自身的活跃指针）、onLoad:1882、onShow:1932（返回时重新接管全局处理器）、mounted:1988（事件监听登记）。注意有个 beforeDestroy 误嵌在 methods 内（~:5344）。
- :2261-6729 methods：**toggleLeftPane :2988**、goToSystemSettings:4498、toggleSidebar:4528、toggleAiPanel:4532、toggleToolsPanel:4544、triggerWorkbenchResize:4550、toggleSplitMode:4817、动态插件加载:6266。

## 全局消息入口（dev-board#1490，2026-10-26）

消息中心入口在顶栏右上角 `AccountEntry.vue`：已登录头像显示未读数字（超过 99 显示 `99+`），下拉首个动作是「消息中心」。消息来自现有 `messageCenterTab.js` 轮询；来源暂不可用时不能把未读归零，未知且部分失败显示 `·`，并保留不可用说明。余额/宽限提醒小点与消息角标共存。未连接统一账户时，登录按钮旁仍提供消息图标，因为受邀 DD 连接可独立于统一账户使用；旧 CLIENT 视角仍不开放消息入口。

头像动作直接调用 `openMessageCenterTab`，沿用跨左右窗格的单例标签，不切换或展开左栏。`messages` 不再属于 rail / 无项目左栏白名单；旧有项目 `leftPaneKey=messages` 迁移成 `files`，无项目恢复默认空面板并收栏（#1582）。`MessageCenterPane.vue` 保留对话、通知、待处理分类及原业务跳转；阅读不替代业务确认，项目切换仍走落盘出口，账号切换仍清除旧内容和迟到响应。「去处理」指向已安装但限项目使用的插件、而当前没开项目时，`openMessageTarget` 抛带 `projectRequired` 的错误，面板显示「请先打开一个项目」并给「打开项目…」按钮（`openProjects` prop = `openProjectsPane`）；只有插件确实不在可用列表里才说「尚未安装或启用」（QA D3，`tests/messages/message-navigation.test.mjs`）。对话里的「邀请码」不再一键签发成员码，见 plugin-system.md 的 QA D1 段。

验证：`node --test tests/messages/*.test.mjs tests/account/account-entry-account-changed.test.mjs`（`frontend/`），`npm run check:nav:full`。头像浏览器测试使用实际组件与单例方法、合成账户状态，隔离夹具把 uni `tap` 映射为 H5 点击；不代表正式 Electron 客户端、真实账户或跨设备已验。

## 交办（AI 助手的长期任务，dev-board#2509，2026-12-18）

规格 `docs/superpowers/specs/2026-12-18-assistant-assignments-design.md`。**v1 仅桌面端**：网页端所有入口都不渲染（不留死入口）。

- 入口一：AI 面板顶栏「历史」右侧的 `listChecks` 图标（`ChatInterface.vue` prop `assignmentsAvailable` / `assignmentsOpen`，emit `toggle-assignments`）。可见条件在工作台 computed `assignmentsAvailable` = `isDesktopHost() && hasNamedProject && !isScratchWorkspace && !isClientView`。
- 列表与历史下拉同一种浮层：`project-overview.vue` 里 `showAssignmentsDrawer` 控制的 `.ai-dropdown-panel` + `.dropdown-fixed-mask`，内容是 `components/assignments/AssignmentsPanel.vue`（行内「⋯」菜单与编辑框 Teleport 到 body；Esc 先关菜单再关面板；编辑框开着时持有 `setGlobalOverlay`）。开历史会关交办，反之亦然。刷新时机：打开、窗口回焦、`awd:assignments-changed`（ChatInterface 收到 SSE `client_action` `assignment_changed` 时按项目发出）。
- 入口二：消息中心「待处理」。`sourceId === 'assignment'` 的通知在 `MessageCenterPane.vue` 详情区换成 `components/messages/AssignmentEntryDetail.vue`（同一张 `notice-paper`，不再套卡；不显示通用的「阅读通知不会代替业务确认」与「去处理」）。接受 / 忽略 / 重试先改界面再请求，失败复原并就地报错，成功后发 `awd:message-center-changed`。
- 打开产出文件走目标机制：`utils/messageTargets.js` 白名单 `{kind:'assignment', projectId, recordId}`；`messageCenterTab.js` 的 `openMessageTarget` 同项目取回报后经 `openFileLinkTarget({fileId})` 打开，跨项目走现有 `leaveWorkbench(...&messageId=)`。
- 等待落定（拍摄走查 F1）：列表行带 `waitingFiles` 时，`refreshAssignmentRuns` 置 `assignmentsWaiting`，交办按钮显示静止的点（tooltip 同提示文案），每批只出一条 `showActionToast`（`assignments.notice.waitingOne/waitingMany`，点开交办列表），并保持 4s 快读直到开跑；开跑后点改为跳动，不再出第二条。列表行显示 `assignments.lastRun.waiting`。交办列表打开时 Tab / Shift+Tab 在列表自己的控件（每行「⋯」）里循环（`AssignmentsPanel.onTab`，window 捕获段先于 `utils/modalFocusGuard.js`；不处理的话那个守卫看到全屏遮罩盖住编辑器，把焦点停在遮罩上）。交办抽屉加 `.is-sheet` 铺满 AI 面板头部以下（历史下拉不变：它的 scroll-view 自带 350px 高）。
- 消息中心保留视图（拍摄走查 F2）：工作台按活动标签 `v-else-if` 渲染，切走即卸载；`MessageCenterPane` 的 `viewState` prop 收宿主的标签对象，分类 / 项目筛选 / 搜索 / 选中项写在 `tab.messageCenterView`，重挂时同账户同项目才恢复；已处理过的 noticeFocus 不重放，新的 toast 焦点照常覆盖。不进标签快照。
- 文件树新鲜度：`refreshMessageCenterBadge` 发现未读数上涨时调一次 `refreshFilesForAssignments`（`list` 取 20 条，`takeNewAssignmentNotice` 判是否本项目新回报），命中就 `fileTree.loadFiles()`（它自己发 `awd:files-changed`），树没挂载时直接发该事件。
- 文案与格式：`locales/<locale>/assignments.js`；句子拼装是纯函数 `utils/assignmentFormat.js`；接口 `services/assignments.js`。

验证（`frontend/`）：`node --test tests/assignments/*.test.mjs tests/messages/message-center.test.mjs tests/messages/message-navigation.test.mjs tests/messages/message-badge.test.mjs`。组件测试用 jsdom 与假接口，不代表真实 Electron 窗口里看过。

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

rail 点击 → toggleLeftPane(key)（:2988）：staging 单独分支 → 把当前 activeFile 存 lastActiveIdsByMode[oldKey]（:3005）→ 同 key 则收/展 sidebarCollapsed（:3011），异 key 则设 leftPaneKey 并展开（:3014）→ 动态插件通过 `openPluginTab(pluginId)` 打开/聚焦工作区单例（dev-board#1143/#1144，左栏仅 `PluginWorkspaceSummary`）→ 恢复该模式记忆的左右 tab（:3029）→ 持久化到 uni.storage（:3055）。
顶栏三开关都在 $nextTick 调 triggerWorkbenchResize 派发 window resize 让编辑器/iframe 重排；toggleAiPanel 打开时刷新 AI 上下文 + fetchChatHistory。

## 左栏入口（frontend/src/config/leftSidebarPlugins.js）

**侧栏溢出（dev-board#1546）**：普通工具放在 `.rail-tools`，保留既有排序，独立纵向滚动；`.rail-footer` 固定暂存区、版本控制、项目成员和反馈。两区内按钮禁止 flex 压缩；`.rail-tools` 与 `ProjectListPane` 根节点复用 `.awd-hairline-scroll`（dev-board#1575），4px 滑轨静止透明、悬停显形，不再在 rail 写常驻 thumb。不要给整个 `.left-rail` 加 overflow 裁剪，否则成员浮层会被裁掉。隔离布局验证：`node frontend/tests/project-home/rail-overflow-ui.mjs`（需 Chrome）；覆盖30工具、480/640/900窗口高度、滚动后点击末项与成员浮层，非正式客户端验收。


**rail 从上到下的顺序就是 `LEFT_SIDEBAR_PLUGINS` 数组的顺序，只有这一个出处。**
2026-08-19 起「项目概览」与「插件中心」也收进了数组——它们走的都是普通的
`toggleLeftPane` 语义，单独硬编码成 rail 按钮只会让顺序有两个出处。
当前顺序：**home(项目概览) → projects(项目，dev-board#1047) → files(资源管理器) → search(搜索) → market(插件中心) →
dev(插件开发，requiresSkill 'plugin-dev' 门控，dev-board#61) → voice(语音) →
desensitize(文件脱敏) → litigation-visual(门控) → calendar(日历)**。
**版本记录同一天又挪出了这个数组**（一进一出）：维护者认为它视觉上该挨着
「暂存区」（都是围绕本机改动/存档的动作），不该跟文件树/搜索这类常驻浏览面板
混排。定义照 `DD_FILES_PLUGIN` 的先例独立导出成 `VERSION_PLUGIN`，进
`OFF_RAIL_PLUGINS`（`getLeftSidebarPlugin('version')` 与 `leftPaneTitle` 兜底照常能查到），
rail 底部（spacer 之后由模板单独渲染）现在是**暂存区 → 版本记录 → 成员堆叠 → 反馈**
（暂存区 / 版本 / 成员在无项目态不渲染，无项目态只剩反馈；dev-board#1047 一度在末尾加过账户入口与设置齿轮，
dev-board#1062 撤回、账户入口回到顶栏右上角），最初的三项是**暂存区 → 版本记录 → 成员堆叠**，
版本记录夹在中间；`toggleLeftPane('version')` 语义、面板本身一行未动。

- **home（项目概览）**：左栏是 `components/project-home/ProjectHomePane.vue`（传 `compact`），只放案件信息与动态；
  任务、文件、对话在中栏的 `ProjectNextPane.vue`，见下面「项目概览」一节。顶栏切换器的 `.switcher-home`
  与 rail 第一个按钮是同一个动作（`goProjectHome` → `toggleLeftPane('home')`），只开左栏、不动中栏标签。
  密度按 `.project-home-pane` 的容器宽（`container-name: home-pane`），`.is-compact` 只管「铺满并自己滚动」。
- **voice（语音）**：语音合成 + 会议录音的合并入口。宿主是 `project-overview.vue`
  模板里一段内联的 `.voice-pane`（tab 条 + v-if），**两个面板组件本身一行没改**
  （不做包装组件是为了免掉五个事件的转发与 check:emits 的连带风险）。
  入口常显（语音合成本来就无门控）；「会议录音」tab 由 `meetingRecorderEnabled`
  门控——`enabledSkillIds` **是数组不是 Set**，`null`（还没拉到）按启用处理，
  与 `LEFT_SIDEBAR_PLUGINS` 那处同一个口径。
  它不再占 rail 位，所以 **`PANEL_SKILL_IDS` 里必须手工补上 `'meeting-recorder'`**
  （那张表原本是从数组的 requiresSkill 扫出来的），漏掉会让广场把这个面板型插件
  当成对话型 skill 呈现「生效方式三档」。录音单例 `utils/meetingRecorder.js` 是
  页面树外的模块，不受影响。
- **dd-files(尽调文件) 对律师隐藏**（2026-08-19，同股东大会先例：入口移除即等于
  功能隐藏，`DdFilesPanel.vue` / `/api/dd/*` / 后端全保留）。它**不能从这个文件里
  删掉**——`getPluginsForUser('CLIENT')` 只返回它，所以定义搬成了独立导出的
  `DD_FILES_PLUGIN`，`getLeftSidebarPlugin` 在数组之外再找它一遍（`OFF_RAIL_PLUGINS`）。
  **CLIENT 行为一字未改。**
- **`migrateLeftPaneKey(key)`**：`project_<id>_leftPaneKey` 的存量值映射表
  （easyvoice / meeting-recorder → voice；shareholder-meeting / dd-files → files；
  project-home → home）。工作台 onLoad 恢复时必须过它——落在一个没有面板分支命中的
  key 上，左栏是「加载中…」占位符、rail 上一个高亮按钮都没有，看上去就是坏了。
  **CLIENT 不过这张表**（dd-files→files 对客户是错的，他看不到资源管理器）。
- easyvoice 的展示名沿革：路由键曾是 `easyvoice`（`EasyVoice` 是早已停用的 Docker
  服务代号，不当产品名用；该目录已于 2026-09-09 删除），#389 改展示名为「语音合成」，
  2026-08-19 它成了 voice 面板里的一个 tab，rail 上的名字是「语音」。

版本记录 version→VersionPanel 见 `.claude/agents/version-control.md`。
**shareholder-meeting(股东大会核查) 已于 2026-08-17 下线**：入口从本数组移除即等于功能隐藏，`ShareholderMeetingPanel.vue` / `api.js` 的 `/api/shareholder-meeting/*` / 后端 controller 与实体全部保留（存量案卷数据还在库里），skill 改成 `enabled_by_default: false`。注意 `SkillRegistry` 的种子化只在「第一次见到这个 id」时生效，**存量安装里它仍是启用状态**，要在插件广场手动停用。`EvalHarness` 里显式 `setEnabled(..., true)` 把它开回去——那条回放用例守的是编排契约，与业务在不在产品里无关。requiresSkill 门控入口：litigation-visual(诉讼可视化)；meeting-recorder(会议录音→MeetingRecordingPanel，**2026-08-19 起不占 rail 位，是「语音」面板里的一个 tab**，skill 启用才出现；录音本体是页面树外的模块级单例 `utils/meetingRecorder.js` + body 级浮动指示器 `utils/recordingIndicator.js`，见 plugin-system.md)。辅助函数 getLeftSidebarPlugin(key)（数组里找不到再找 OFF_RAIL_PLUGINS，都没有才回退第一项）、getPluginsForUser(role, { cloudTrack })（CLIENT 只见尽调文件，返回 DD_FILES_PLUGIN；律师在云端轨道案卷上 rail 末尾追加 DD_FILES_PLUGIN，本机项目不给，dev-board#1050，判据见工作台 `ddCloudTrack`）。动态插件后端拉取后追加 rail 并用 PluginPane 渲染。**设置入口不在 rail 上了**，见顶栏头像下拉那一节；admin 页/接口后端仍 requireAdmin（用户名 admin）。
**插件广场入口（2026-08 二改：VS Code 扩展栏形态；三改：rail 按钮升成数组里的 market 项，动作不变）**：rail market 项 → `toggleLeftPane('market')` 开左栏列表面板（`MarketSidebarPanel`，leftPaneKey='market'，leftPaneTitle 特判）；点列表行 → `openMarketDetail(spec)` 在中栏开详情 tab（`MarketDetailPane`，`tabType:'market-detail'`、单例、isTabVisible 常显、直接 push 进 leftFiles/rightFiles 绕过 isFileTypeSupported——与浏览器 tab 同法）。独立页面路由保留给 admin 入口与直链（薄壳页 + `<MarketPane :standalone="true">`）。详见 plugin-marketplace.md。

## 事项（任务/日程）系统的外壳挂载点（2026-08-20 建，2026-09-25 重做，dev-board #48-#53 / #895-#901）

产品语言：条目叫**事项**，日历视图叫**日程**；「任务」只留在代码与 AI 工具名里，AI 单轮的 todo_write 叫「进度」。
spec：`docs/superpowers/specs/2026-09-25-task-calendar-redesign.md`（数据模型、组件契约、入口三层、提醒口径都在这里，先读它）。

数据模型是后端 `project_task`（`ProjectTaskService`/`TaskController(/api/tasks)`/`CalendarController(/api/calendar,
/api/calendar/summary)`，项目级 `GET /api/projects/{id}/tasks?fileId=` 与 `/tasks/summary`）；2026-09-25 起有
type/priority/notes/assigneeId/remindBefore 与多文件关联表 `project_task_file`（旧 fileId = 关联首个，保留）。
错误走 `{code:1,message}`（HTTP 200），前端看 code。

**跨项目事项的项目范围是 `ProjectService.getTaskVisibleProjects`，不是 `getUserProjects`**：`ProjectTaskService.listForUser`（`/api/calendar`，即「我的待办」、日程标签、本机提醒 `taskReminders.js`、AI `task_list` 跨项目、插件 `calendar.listForUser`）与 `/api/calendar/summary` 都走它。它在 `getUserProjects` 之上加回**本人自己的**临时项目（SCRATCH）与独立文件工作区（LOOSE_FILES）；别人的隐藏工作区（即使有成员行）与助理工作区（ASSISTANT）不收。项目列表、切换器、欢迎页、`/api/projects/my` 仍用 `getUserProjects`，照旧不显示这些工作区。护栏 `TemporaryProjectTasksVisibleTest`。

**前端只有一套事项组件，四处清单全部复用，别再各画一份**（`components/calendar/`）：
- `TaskDialog.vue`：唯一的事项弹窗（标题 @ 关联、类型分段、日期/时间/提醒、项目/负责人、关联文件芯片、备注、Esc 关、Cmd/Ctrl+Enter 存）。
  新建时 type=DEADLINE/HEARING 默认「提前 1 天」提醒（`taskUtils.defaultRemindFor`）。
  欢迎页先开弹窗再异步加载项目，`selectableProjects` watcher 补齐首个可写项目的表单值（已有选择不覆盖）；
  `AwdSelect` 对同一下标不 emit change，不能只让界面显示首项而不写 `form.projectId`（dev-board#1137）。
- `TaskRow.vue`：唯一的事项行（根类 `task-row`，锚点 `data-task-id`）。已完成行右侧显灰色日期不显「逾期」；唯一文件与标题同名时不重复显示芯片。
- `MentionInput.vue` + `mentionText.js`：原生 textarea 的 `@` 选择器（复用 `AgentMessage/MentionPicker.vue`，加了 `item.kind='member'` 分支）；
  选文件 emit `mention-file`（加入关联），选成员 emit `mention-member`（设负责人）；文字里只留 `@名字` 纯文本。
- `AgendaPanel.vue`：日程页右栏议程（已逾期/今天/本周/之后 + 已完成折叠 + 空态引导）。
- `taskUtils.js`：仍是唯一出处（typeMeta/groupByDue/dueBadge/remindAtOf/REMIND_OPTIONS…）；`personalCollections.groupTodos` 只是 re-export。
- `utils/taskStore.js`：模块级响应式缓存，**所有读写都经它**（loadProjectTasks/loadGlobal/loadSummary/createTask/updateTask/deleteTask/tasksForFile/subscribe），
  写后就地更新，徽标与四处清单靠它同步；别再直接调 api.js 的任务函数。
- `utils/taskReminders.js`：本机提醒调度（HTML5 Notification，Electron 直通；每 5 分钟一轮；localStorage 去重；超过 24h 的旧提醒静默；
  不可用时降级应用内 toast）+ `todayDigest()` 当日摘要（每天一次）。**不新增任何出站请求**。工作台与项目列表页挂载时各调一次 `startTaskReminders()`，幂等。

入口三层：
- **项目列表页**：概览条 `项目 N | 已逾期 N | 今天 N | 本周 N` + 「查看日程」（数据 `/api/calendar/summary`；沿用 `.projects-stats-row`/`.stat-card` 类名，
  `check:nav` 断言它们存在）；顶栏「日程」按钮带徽标；客户角色不显示。
- **工作台**：rail `calendar` 项标签「日程」+ `.rail-badge` 徽标（当前项目 overdue+today，逾期>0 变红，直读 `taskStore` 响应式缓存）；
  `ProjectCalendarPane.vue` 是议程式面板（**不再用 FullCalendar**，可静态 import；`fileFilter` prop 支持只看某文件）；
  `project-overview.vue` 挂**一个**全局 `<TaskDialog>`（`openTaskDialog`），面板/文件树/命令/概览页共用；
  账户下拉「我的日程」与命令 `go.calendar` 都走 `goCalendar` → `openCalendarTab()` 开中栏「日程」标签（dev-board#1048，不再离开工作台；
  `check:nav` 守着，下拉动作项恰好三项）；日程面板底部「查看全盘日程」emit `open-calendar` 同样落到这个标签；命令 `task.new` 开弹窗。
- **文件树**：右键「添加事项…」（presetFileIds）/「查看事项 (N)」（打开日程面板并按文件过滤）；文件名右侧到期徽标按 `fileDueIndex` 一次建索引，
  名字省略号优先于徽标。旧的内联「设置截止日」弹窗已删。
- **日程主体 `components/calendar/CalendarPane.vue`**（dev-board#1048 从 `pages/calendar/calendar` 抽出）：自绘页头（`headerToolbar:false`），
  FullCalendar 主题接 `--awd-*` 令牌，`eventContent` 自定义；props `focus`（定位并开编辑）/ `group`（overdue|today|week|later 议程滚到分组）。
  `loadSeq` 竞态护栏保留（`tests/project-home/calendar-load-race.test.mjs` 注入 `loadGlobal`）。宿主是工作台中栏「日程」标签，
  契约见下面「日程标签与标签快照」一节。`pages/calendar/calendar` 退成直链薄壳（进来即 reLaunch 工作台开日程标签），
  仍在 `utils/globalBack.js` 的 `SELF_NAV_ROUTES` 里（本页不渲染内容）。
- **设置页 `PersonalTodosPanel.vue`**：TaskRow + 全局 TaskDialog；根类名 `panel-todos` 是 app-e2e 锚点。客户账号（角色 CLIENT）只读：没有新增、勾选、编辑、删除，类型图标不显示；勾选与类型用 `.is-read-only` 样式隐藏，因为 `TaskRow.vue` 在日程插件包的指纹里。概览的任务列表（`ProjectNextPane.vue`）不用 TaskRow，读写仍一律经 taskStore。

测试：`npm run test:calendar`（tests/calendar/）、`test:project-home` 里的 project-calendar-pane / workbench-task-entries / project-next-pane / calendar-load-race。

**地雷：uni-h5 的 `<input>` 把 type 收窄成白名单**（text/number/idcard/digit/password/tel），
`type="date"/"time"` 会静默降级成文本框。日期/时间输入一律用 `components/AwdDatePicker.vue`
（mounted 手工挂真原生 input 绕开 uni 模板劫持；只监听 change 防中间值上抛）。同理 `MentionInput` 用 `<component :is="'textarea'">` 绕开 uni 的 textarea（140 字上限/100ms 节流/不透传 keydown）。

## 地雷：uni-h5 内置元素的默认版式（2026-11 设置页/插件版式排查）

- **`<button>` → `<uni-button>`，自带 `margin-left/right: auto` 且是块级**：在 flex 行里被挤到中间，
  在块容器里撑满整行。按钮类一律写 `margin: 0`（`.comp-btn` / `.btn-save` 已补）。
- **`<form>` → `<uni-form><span>…</span></uni-form>`**：写在 form 上的 flex/grid/gap 只作用到中间那层 span，
  子元素全挤在一起。`App.vue` 已全局 `uni-form > span { display: contents }`，不要删。
- **`<form @submit>` 在应用里不会提交（QA D1 第二轮）**：uni-button 只有 `form-type="submit"` 才触发表单提交
  （`type="submit"` 被忽略），uni-input 回车只发 `@confirm`，uni-form 的 submit 事件对象没有 `preventDefault`。
  表单里的按钮一律 `type="button"` + `@click` 直接调处理函数（输入框回车用 `@confirm`）。同理模板里的
  `<textarea>`/`<input>` 是 uni 组件，input 事件的值在 `detail.value`，读 `$event.target.value` 会丢字
  （消息中心输入框曾因此永远点不亮「发送」）；要原生元素就写 `<component :is="'textarea'">`。jsdom/Chrome
  单测里挂的是原生元素，派发 submit 照样全绿——守卫 `frontend/tests/design-system/uni-form-buttons.test.mjs`
  （CI 首个 job）静态拦这两类；真页面回归 `npm run test:message-center-e2e`（uni 编译产物 + 真实鼠标点击）。
- **模板里用了类名却没写样式不会报错**（团队看板 `scope-tab` 曾渲染成三行裸大字），
  `<text>` 不设字号会继承 16px。新组件交付前按 `sdk/plugin-sdk/UI-GUIDELINES.md` 第 8 条截图自检。
- `var(--awd-xxx)` 名字写错同样静默失效；`scripts/check-design-system.mjs` 只查 MIGRATED_FILES 里的文件。

## 地雷：uni-app H5 把 `<view>` 上的事件重建成普通对象，`button` 一类字段全丢

uni-h5 的 `createNativeEvent` 收到 `<view>`（以及别的内置元素）上的原生事件后，
**重新造一个普通对象**交给回调，只有 `{ type, timeStamp, target, currentTarget,
detail }` 加两个转发方法；随后按类型补字段，而补的分支只有四类——
`click` / `mouse` 开头（含 `contextmenu`）/ `touch` 系 / 键盘——**并且补的只是坐标**
（`normalizeMouseEvent` 抄 pageX/clientY 一类，`button` 谁都没抄）。

后果：`@auxclick`、`@mousedown` 这类靠 `e.button` 分左右中键的写法在 H5/桌面端**恒不成立**。
dev-board#97 的「中键关闭标签」就这么静默失效了一整轮：auxclick 确实派发到了标签上、
`onTabAuxClick` 确实被调用，但 `e.button === undefined`，`e.button !== 1` 恒真一路 return。

判定与修法（`fileOpenTabs.js` 的 `mouseButtonOf`）：键位从**当前正在派发的原生事件**
（`window.event`）上取，回调里带 `button` 时优先用回调的（原生事件没被包装的平台走那条）。
同理，凡是要读 `dataTransfer` / `clientX` / `key` 一类原生字段的 `<view>` 事件处理器，
先确认这一类在不在上面那四个补字段分支里；`tabDragSplit.js` 的 `onTabDragStart`
就是靠 `if (evt && evt.dataTransfer)` 兜住的（拖拽状态记在组件上，不依赖 dataTransfer）。

**wheel 是最狠的一个：`currentTarget` 被换成普通对象，`@wheel` 整条没救
（dev-board#543，2026-09-09）**。重建后的 `currentTarget` 是
`{ id, dataset, offsetTop, offsetLeft }`——不是 DOM，没有 `querySelectorAll`、
没有 `scrollWidth`；`wheel` 又不在那四个补字段分支里，连 `deltaX/deltaY` 都没有。
于是「从 currentTarget 找滚动容器」第一道守卫就 return，横滚彻底是死的。
真渲染对照实验：同一套算法用原生 `addEventListener` 挂到真实 DOM 上，同一次滚轮
`scrollLeft` 0 → 600；走模板 `@wheel` 时 0 → 0。
**所以横滚一律不写模板事件**，改成 **`frontend/src/utils/horizontalWheel.js` 的
`bindHorizontalWheel(el)`**（返回 unbind，按元素幂等——重复绑定返回同一个函数；
内部先 `wheelDeltaOf(evt)` 取位移，再找真正 overflow 的元素，**滚不动就不
`preventDefault`**；`{ passive: false }` 不能省，否则 Chromium 按 passive 处理，
横滚的同时页面还会纵向滚一下）。两个挂载点：`EditorToolbar` 的
`mounted → bindToolbarWheel`（`this.$el.querySelector('.etb-scroll')`）、
工作台的 `mounted → rebindTabsWheel`（`tabDragSplit.js`，
`bindHorizontalWheelAll(this.$el, '.tabs-scroll')`，**`splitMode` 的 watcher 里还要
再挂一次**——右侧那条标签栏是分屏开关新建出来的元素，老监听留在旧元素上），
两处都在 `beforeUnmount` 摘。位移本身仍在 `utils/wheelDelta.js` 的 `wheelDeltaOf`
（回调自带 delta 优先，否则回退 `window.event`；`|deltaX| > |deltaY|` 取 deltaX；
都没有返回 0）。`altKey` 同理——标签拖拽的修饰键判定在
`tabDragSplit.js` 的 `altKeyOf`，且**只能在 dragstart 那一下取**（dragover/drop
阶段连原生事件都没有），起手记进 `draggingTab.copy`，drop 时读那一份。

**drag 系事件是重灾区（dev-board#363，2026-09-02）**：`dragover/drop/dragleave` 的
`dataTransfer` / `relatedTarget` 在 `<view>` 上一律拿不到——文件树内部拖拽一直是靠
`document.__checkbaDraggedFile` 那个全局兜底在跑，`FileStagingArea.onDrop` 为 #74 加的
「第 3 分支读 `e.dataTransfer.files`」在真机上也是死的。统一修法在
`utils/fileTreeExternalDrop.js`：`nativeDataTransfer(e)`（回调自带优先，否则 `window.event`）
+ `isExternalFileDrag(dt)`（dragover 阶段 `files` 恒空，只能看 `types` 含 `'Files'`）+
`claimExternalDrop(native)`（同一原生事件在节点与容器各到一次，只认领一次）。
**Finder / 微信文件拖进资源管理器**就靠它：`FileTree.handleDrop` / `onRootDrop` 各加了 Case 0、
`.tree-content` 上新加容器级 `onTree*` 四个处理器（空白区落项目根、`externalDragActive`
点亮根投放区与容器描边），落点定了统一走 `importExternalDrop`。App.vue 那条「拖单个文件夹到
窗口 = 打开为项目」的 capture 段 drop 现在**对落点在 `.file-tree` 里的事件让路**——拖文件夹
进目录节点是导入进去。单测 `tests/project-home/file-tree-external-drop.test.mjs`
（`npm run test:project-home`）。

**落点定了之后只有一条路：import-local（dev-board#409 立，#513 收敛为唯一通道）**。
`importExternalDrop(dt, targetParentId)` 在 drop 同步阶段用 `captureDroppedFiles` 取 `dataTransfer.files`（为空则回退 `items.getAsFile()`）里的**顶层条目**
（每条可能是文件，也可能是目录），逐个由共享 helper 用 `host.fs.getPathForFile`（
Electron 的 webUtils）解析出本机绝对路径，交给
**`POST /api/projects/{id}/files/import-local`**（`{sourcePath, parentId}`，
`ProjectFileController.importLocal` → `ProjectFileService.importLocalFile`），
让后端把它**复制**进项目目录；**目录由后端递归建行、递归复制**，前端不再用
`webkitGetAsEntry` 展开目录。纯浏览器没有 `host.fs` 时提示 `fileTree.importDesktopOnly`（「拖入导入仅桌面端支持」）——工作台的 H5 部署
已于 2026-08-19 下线，资源管理器是桌面端专属。逐条循环 + 一次 `loadFiles()` 收尾的
`importDroppedLocalFiles(fileList, parentId)` 是**公开方法**，暂存区
（`stagingArea.js#onStagingDropFiles`）直接调它，不另起一套。
理由是老的 HTTP 上传路那两颗雷：① 微信/Finder 拖过来的 File 指向那一次拖拽的临时目录，
等 `createFile` 那一趟往返回来 blob 常常已经失效（Chromium `ERR_UPLOAD_FILE_CHANGED`，
xhr 只给一句 `Network Error`，后端看到 `ClientAbortException`），三次重试全挂；
② `createFile` 早就按模板物化出一份空白 docx 躺在用户目录里，那行还点得开，
编辑器把空白模板当正文加载、自动保存再写回磁盘——同名时是**静默的内容丢失**。
桌面端项目本来就是本机的一个文件夹，同机 copy 既没有这个窗口，也不必让 5GB 证据包
绕一圈 HTTP。import-local **只在 `security.local-mode=true` 开放**（它让调用方指名
服务器磁盘上的绝对路径，只有「服务器就是用户这台电脑」时才成立；同 open-local 那道闸的
理由），拒符号链接、同名仍是**报错**（不改名不覆盖），行由 `createFile` 建、
后置钩子（RAG 增量索引 + 自动打标签）与上传完成时同源。
**这条路径不插乐观行**——没有传输阶段，返回时字节已经在目录里，`loadFiles()` 一刷即最终形态。
后端测试 `ProjectFileServiceImportLocalTest` / `ProjectFileControllerImportLocalTest`。

**无路径 File 的兼容（dev-board#1182）**：树、暂存区和 AI 对话共用 `captureDroppedFiles`，在原生 drop 回调返回前提取 files/items，并立刻开始读取无路径 File 的字节（暂存区创建文件夹可能先 await）。真实本机路径仍直接 import-local。仅有非空可读字节时，桌面 `fs:stageDroppedFile` 写入独立临时目录，返回当前窗口所属的随机 token；import-local 成功或失败后均 `releaseDroppedFile(token)`，窗口销毁也清理。只收字节与单段文件名，不收读写路径；100 MB/批字节预算不限制原生路径的大文件。无路径的空壳、目录、不可读 File、仅 file URL 文本或仅 promise 声明均不创建项目行，明确提示先保存到本机文件夹再拖入，不能误说“仅桌面端支持”。**file URL 文本不是本机文件读取授权**，不得解析后直接交 import-local。当前合成来源/隔离 Electron 已验证 items-only、字节无路径和 Finder 等价的磁盘 File；未采集微信原生 payload，不宣称覆盖全部微信来源，未增加 NSFilePromiseReceiver 原生桥。回归：`file-tree-external-drop.test.mjs`、`drop-byte-import.test.mjs`、`chat-external-drop.test.mjs`、`staging-drop-external-files.test.mjs`、`desktop/tests/dropped-files.test.js`。

**拖进 AI 对话区是另一条路，别与文件树那条混用（dev-board#779 K6，2026-09-22）**：
落点是整块 `.side-panel-ai`（`handleAiDrop`），但**高亮画在输入框卡片上**——
ChatInterface 的 `.input-card.is-drop-target`，由新 prop `:drag-active="dragOverAiPanel"`
驱动；原来是整块面板描边，而输入框占位文案写的是「拖拽文件/文件夹至此」，提示与高亮
指两处。ChatInterface 里那两块 `isDragging` 的 `Drop files here` 浮层是**永不为真的死 UI**
（全文没有赋值点也没绑 drag 事件），连同 ref 一并删了，别照着它推断组件自己处理拖拽。
`handleAiDrop` 现在按四种来源依次判：
1. **编辑器标签页**（`this.draggingTab`，排在最前）——标签拖拽写的是 `application/json` +
   `draggingTab`，与下面三种文件树格式全对不上，原来一路落到 else 弹「未获取到拖拽数据」。
   按 fileId 在 `leftFiles/rightFiles` 里取那条 tab；**非文件标签静默忽略**（同 dev-board#220
   的口径），判据是 `activeTabContext.js` 的 `isContextEligibleTab`。
2. `application/x-checkba-file` / 3. `text/checkba-file-json` / 4. 全局兜底
   `document.__checkbaDraggedFile`——**全局这一条消费后必须立刻置 null**（`// Consume`，
   同 FileTree.vue / LibreOfficeEditor.vue 两处既有消费点）。不清的话下一次落空的 drop
   会捡到上一个文件，用户拖了别的东西却看见「已添加: 上一个文件」（实测复现过）。
5. **本机文件**（Finder / 资源管理器）：三种应用内格式都落空才轮到它，`dataTransfer` 走
   `utils/fileTreeExternalDrop.js` 的 `nativeDataTransfer(e)` 取（uni 重建 `<view>` 事件对象
   的老地雷）。**桌面壳同样走 `import-local`，无路径 File 走上述受限字节暂存；纯浏览器才保留 HTTP 上传**：对话区加材料的
   落点是「项目里多一份文件 + 挂进本轮上下文」，复用 ChatInterface 暴露的
   `uploadLocalFilesAndAddContext(fileList)`（内部与上传对话框共用 `uploadFilesAndAttach`：
   桌面 import-local + addFile；纯浏览器 createFile + uploadFileContent + addFile）。**落点固定项目根目录**——工作台没有「当前
   文件夹」这个概念（文件树的选中项跟着编辑器标签走，是一份文件不是一个目录），toast 里
   点名落点。目录条目在 `dataTransfer.files` 里是 0 字节空壳，照传会在项目里建出空文件，
   所以先用 `webkitGetAsEntry` 挡一道，请用户拖到左侧资源管理器（那条有整套递归导入）。
全都落空时不再说「未获取到拖拽数据」（用户看不懂、也不知道下一步），改
`workbench.dragUnsupported`。`handleAiDragOver` 也照 drop 的口径排掉 rail 排序 /
面板停靠的拖拽——高亮画在输入框上就是一句「松手即进上下文」的承诺，不能对不接收的拖拽亮。

**资源管理器的「上传」概念整体撤除（dev-board#513，2026-09-09）**：上传对话框（含文件夹
上传）、`btn-upload` 底栏按钮与面板头快捷键、分片/断点续传队列（`confirmUpload` /
`uploadSingleFile` / `processChunkedUpload` / `resumeUpload` / `saveUploadState` 一整套）、
行内进度条、左下角 `.upload-status-footer-fixed` 底栏（dev-board#462 那轮
`activeUploads` / `showInterruptedOnly` 计数加固随之一起删）、`upload_state_v2_project_<id>`
的落盘恢复、`upload-status` 轮询、以及 `fileTree.upload*` 那批文案全部删除；
`file-tree-upload-zombie.test.mjs` 一并删。文件树的文件夹选择器只剩批量移动/复制/剪切
一种用途（`folderSelectorMode` 随之消失）。**`/api/files/{id}/upload` 本身没动**——
它仍是编辑器保存正文的通道（LibreOfficeEditor 的 `uploadBytes`）。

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
  不再挂侧栏内的 `MemoryBrowser` 弹窗。当前 `memory` 是个人组的 Markdown 记忆页
  （`MemoryBrowser inline`，保留项目 ID），不是下文历史上撤掉的「记忆同步」配置。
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

## 协作入口（PR-E，2026-08-06）

顶栏项目名区在 `.work-status-chip` 旁新增 `.collab-chip`（`collab-chip-green/-blue/-amber` 三态），底部 `.status-bar` 同源加一格，两处都 `v-if="collabLinked"`——**只有这份案卷真的放进过团队案件库才渲染任何协作元素**，没连案件库的律师在界面上看不到一个协作字样（「以自己工作为主」的定位要求零打扰）。点开的是页面级 `components/collab/CollabDialog.vue`（**两 tab**：这份案卷 / 案件参与人；第三个 tab「团队案件库」连同连库表单随 dev-board#440 撤掉），交稿、取回最新稿、放进案件库、加人全部收在这里，是**唯一**动作入口；版本面板的 `CloudSyncBar` 只剩一行只读状态 + 一个 `open-collab` 链接。admin 页的「团队案件库」分区同期整块撤掉（见本文件 admin 分区那一节）。
没有动 rail 配置、没有动 `leftPaneKey` 状态机、没有拆 `VersionPanel` 组件树——`LEFT_SIDEBAR_PLUGINS` 仍是纯静态数组，rail 上有哪些入口不依赖运行时状态。角色展示文案的唯一来源是 `frontend/src/config/memberRoles.js`（`ROLE_LABELS`/`ASSIGNABLE_ROLES`/`MEMBER_GROUP_LABELS`），`CloudSyncBar`/`InviteMemberDialog`/`groupedMembers` 三处各写各的历史已清；**枚举键名是后端 `ProjectMember.Role` 的值也是接口字段值，只改 label 不改 key**。协作状态口径与刷新机制见 `.claude/agents/version-control.md`。
**「加人」的两条轨（本机参与人表 / 团队案件库成员表）现在由 `InviteMemberDialog` 自己按环境选**（dev-board#527，2026-09-09）：自建多用户服务器走本机轨；桌面 local-mode 且案卷已入库走云端轨（与协作抽屉「案件参与人」同一张表）；桌面 local-mode 且未入库只给「放进团队案件库」按钮。原来常驻的「案卷进了案件库还要在顶栏协作里再加一次」那句只在本机轨且 `linked` 时显示。判定与查人规则见 `.claude/agents/version-control.md` 的 `InviteMemberDialog.vue` 条目。**成员堆栈**（`loadProjectMembers`）在 `collabCloud.linked` 时并入 `getCloudMembers` 的名单（按 username 去重、id 加 `cloud-` 前缀、**userId 抹成 null**——云端 userId 与本机 `user.id` 是两个 id 空间，撞上会让 `canWriteProject` 把别人的角色当成自己的）。**uni 弹层层级修正**（style id `awd-uni-modal-zfix`，挂在 `App.vue` 模块级，所有页面生效）现在只覆盖 `uni-toast { z-index: 10001 !important }`——`uni-modal` 那半已经不需要了：`uni.showModal` 整个转发给 AwdDialog，`<uni-modal>` 不会再出现，详见「应用内对话框（AwdDialog，dev-board#849）」一节。
**邀请话术里的每一步都要指向收件人真看得见的入口**：`CollabDialog.inviteText` 是发给一个此刻手上还没有这份案卷的人的，他打开软件停在项目列表页——那里的协作入口只有「从团队案件库取一份案卷」（空项目态与有项目态都渲染）。dev-board#440 之后话术只剩官方那一版（同事用自己的 AI WorkDeck 账号登录桌面端就有这个库，不必连任何服务器），带「填地址」的两个键已删；「去连一个」那条路也没了（目的地是已撤的连库表单）。别写「打开左下角设置」：项目列表页左侧的「设置」面板里没有团队案件库。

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

导航流：launch reLaunch→login（非桌面）|identity（本机工作区待选定）|**project-overview 无项目态外壳**（其余一律；2026-09-29 前这里还有 unlock / wizard / project-list 三个落点）；**project-list 薄壳**：进来即 `redirectTo('/pages/project-overview/project-overview?pane=projects')`（栈里还压着别的页时改 `reLaunch`，防两个工作台实例并存），工作台 `onLoad` 读 `?pane=projects` 调 `openProjectsPane()` 打开 IDE 欢迎页全部目录（#1582）；**工作台「全部项目…」`.switcher-all` 不再离开工作台**，调 `openProjectsPane()`；切换器最底部（有命名项目时）是「关闭项目」`.switcher-close`，`closeProjectFromSwitcher` 先落盘再走菜单同一条命令 `file.closeProject`（`app:closeProject`，问题 14，dev-board#1713）；下面这段里「project-overview reLaunch→project-list」是 2026-09-29 之前的形态；unlock/identity 完成后一律 reLaunch 回 launch 重跑分流，不自己跳工作区；**project-list reLaunch→project-overview**（`goToProject`，`onCloudAccepted` 复用同一方法）；**概览在工作台内是左栏面板 + 没开标签时的中栏主列**（见「项目概览」一节；rail 第一个按钮 → `toggleLeftPane('home')`，内容组件 `components/project-home/ProjectHomePane.vue` 传 `compact`；顶栏切换器的 `.switcher-home`「项目概览」调的是同一个 `goProjectHome`）；**project-home 薄壳页只留给直链/深链**（`goWorkbench` 仍 reLaunch 进工作台并透传 `openFileId`；点 AI 对话历史带 `conversationId`，工作台 `onLoad` 消费后调 `loadHistoryChat`——它要 `$refs.chatInterface`，只能在 AI 面板已渲染之后调；**在工作台标签里点历史对话不跳页**，走 `openConversationInPanel` 就地切会话）；**project-home →project-list 条件分流**——上一页 route 是 `pages/project-list/project-list` 就 `navigateBack({delta:1})`，否则 `redirectTo`（**不能无脑 navigateTo**：双向 navigateTo 堆实例）；**project-overview reLaunch→project-list**（顶栏切换器里的「全部项目…」`.switcher-all`，工作台参与的跳转一律 reLaunch）；**overview 既不跳 admin 也不跳 userprofile**：设置是中栏标签，个人中心 2026-08-20 并进了它（见下一节）；`pages/userprofile` 与 `pages/admin` 两个薄壳页都还在，只留给直链、浏览器端与仓里既有的 navigateTo（前者现在挂的也是 `AdminPane`，落在个人组的「工作记录」）；admin 内「插件广场」是页内切换（plugin-market 独立页仅直链保留）；newproject reLaunch→overview；**newproject →project-list 同一条件分流**（上一页是列表 `navigateBack`，否则 `redirectTo`；菜单「文件 > 新建项目…」是 reLaunch 进来的单页栈，navigateTo 会压成两层让全局返回键残留，v0.49.0 BUG-07，`check:nav` 守着）；退出 reLaunch login。

**客户门户构建（dev-board#1050）另有一条独立的导航流**：`pages/client-portal/client-portal` 只在 `npm run build:client-portal`（条件编译 `CLIENT_PORTAL`）里注册且是入口页，普通 H5/桌面构建里没有它；门户 reLaunch→project-list（CLIENT 视图）→ project-overview。门户包里只有这三页，`utils/clientPortal.js` 在 `main.js` 用 `uni.addInterceptor` 把其余目标（login/launch/calendar/admin……）改写回门户。pages.json 的条件编译块之间的逗号摆法保证两种构建展开后、以及 `check:nav` 剥注释整份读时都是合法 JSON，改 pages.json 时别打乱。契约全文见 version-control.md「客户门户与尽调清单上云」。
**全局返回键**：`utils/globalBack.js`，body 级单例（同拖拽条/反馈浮窗），落在各页顶部那条 38px 拖拽条里；可见判据只有「页面栈深度 > 1」，工作台与 project-home 走豁免名单（自带左上角导航）。新页不需要各自补返回按钮。
**启动链只用 reLaunch，不用 navigateTo**——分流页不该留在页面栈里。
**新页 pages.json 注册必须逐条显式写 `navigationStyle: custom`**：globalStyle 里没有这一项（只有 navigationBarTextStyle / TitleText / BackgroundColor / backgroundColor），漏写会得到一个系统导航栏，与全应用自绘顶栏形制冲突。
**个人内容那条老地雷仍然成立，只是换了长处**（2026-08-20 并进统一设置页之后）：四栏都是懒加载的，加载时机现在是各自组件的 `mounted`（它们只在被选中时渲染）。默认落点落在一个没人给它加载数据的栏目上，就会得到一个默认打开却永远空白的页——`check-navigation-contract.mjs` 有一条断言逐个盯着 `PersonalWorkLogPanel` / `PersonalFavoritesPanel` / `PersonalSettingsPanel` 的 mounted。
**identity（本机工作区选择，2026-08-05）**：单机免登下所有请求解析为同一个「本机用户」，老安装的库里常有多个历史账号（admin 往往是空壳，真实数据在用户自己注册的账号名下）。后端 `LocalIdentityService` 按数据量解析，多个账号都有数据时不猜，`GET /api/local-identity/status` 回 needsSelection，launch 页据此分流到 identity 页；选定经 `POST /api/local-identity/select` 持久化到 SystemSetting，之后不再出现。补救入口在 admin 页「账户与用量」的「本机工作区」卡（候选 >1 才渲染）。
**IDE 化体验对齐第二轮（2026-07-31，同分支）**：① 启动直达——login 页 `tryAutoResume()` 存储会话有效即 reLaunch 上次项目（`utils/recentProjects.js` 的 `checkba_last_project_id`），登录页只在会话失效时出现（**PR-A 去登录后这条只对浏览器访问团队服务器有效**：桌面端启动链已改为 launch 页分流，直达逻辑迁到 `launch.vue`，登录页在桌面端不再出现）；② 桌面应用菜单 `desktop/main/app-menu.js`（文件→打开文件夹 Cmd+O/打开文件/新建项目文件夹/最近打开动态子菜单；编辑菜单是 editMenu role，删了它 mac 输入框 Cmd+C/V 全灭；窗口菜单刻意无 close role——Cmd+W 留给渲染层关标签），动作经 `checkba:menu-action` 到 App.vue 全局处理器（`utils/ideOpen.js` 共用流程）；③ overview 键位 Cmd+P（`QuickOpenPanel.vue` 快速打开，document 捕获段拦键：uni input 不透传 keydown）/Cmd+W 关活跃标签，焦点在 LOWA webview 内收不到属已知边界；④ 顶栏项目名旁最近项目切换器（`.project-switcher`/`.switcher-menu`）与工作状态点（`.work-status-chip`，复用 `checkAdoptConflict` 的 /status，working/onDraft 才渲染）；⑤ 窗口标题「文件 — 项目 — AI WorkDeck」（watch activeFileIdLeft/project.name）；⑥ 拖文件夹到窗口（App.vue capture 段 drop，单目录才接管，`fs.getPathForFile` preload helper）与 macOS open-file 事件（main.js `dispatchOpenPath`，窗口未就绪先存后发）都走 open-local。文件树方向键导航有意缓做（全局拦方向键与编辑器输入冲突）。
**newproject 已 IDE 化（2026-07-31）**：桌面态三动作「打开文件夹/新建项目文件夹/打开文件」走 `window.checkbaDesktop.fs.showOpenDialog` + `POST /api/projects/open-local`（同一 localRoot 重复打开复用项目并幂等重扫导入，见 `LocalProjectService`）；浏览器降级为托管空白项目（BLANK）；成功后 reLaunch 进 overview，单文件过渡版带 `openFileId` 查询参数（`fileOpenTabs.js` 的 `openPendingLocalFile`）。项目类型选择表单已删除（`config/projectTypes.js` 仅剩 `getProjectTypeLabel` 供存量项目卡片显示）。FileTree 右键新增「在访达中显示」（`reveal-file` → overview `onRevealFile` → `/local-path` 端点 + `fs.showItemInFolder` IPC）。

**文件「发送…」（dev-board#382，2026-09-02）**：FileTree 右键（仅文件）`share-file` → overview `onShareFile` → 同一个 `/local-path` 端点 → `host.fs.shareFile(path)`（`fs:shareFile` IPC，`desktop/main/file-service.js` 的 `shareFile(platform, path, win)`）；菜单「文件 > 发送…」（`file.share` → `wb:shareFile` → `menuShareFile`）复用同一条。分平台：macOS `new ShareMenu({filePaths})` 弹系统分享面板（隔空投送/信息/邮件/微信/QQ/钉钉……都在里面，选微信后由微信自己弹对话选择器）；Windows 微信没有任何第三方接口也不是系统分享目标，退化为 PowerShell `Set-Clipboard -LiteralPath` 放剪贴板 + 按注册表拉起微信 + toast 提示 Ctrl+V；其他平台返回 `unsupported`。两个地雷：(1) 第三方分享扩展要用户在「系统设置 > 通用 > 登录项与扩展 > 共享」里勾选后才出现在面板里，未勾选时面板只有苹果自家项；(2) 被 WeChatTweak 之类 ad-hoc 重签过的微信，其 WeChatMacShare.appex 无法向 pluginkit 登记，面板里永远没有微信——排查用 `pluginkit -m -v -p com.apple.share-services`。测试 `desktop/tests/share-file.test.js`。

**文件右键「加入 AI 对话」（dev-board#794 K15，2026-09-22）**：FileTree 右键（文件与文件夹都给）`add-to-ai` → overview `onAddFileToAiContext` → **先 `await this.resolveChatInterface()`** → 既有的 `addDraggedFileToAiContext`。那一步 await 是必须的：AI 面板此刻可能根本没开（或右侧停在别的面板上），`$refs.chatInterface` 不在就等于「点了菜单什么都没发生」——拖拽那条路没有这个问题是因为用户正拖在面板上。文件夹的 10 文件上限判据已收进 `frontend/src/utils/aiContextFiles.js`（`countDescendantFiles` + `AI_CONTEXT_FOLDER_FILE_LIMIT`），overview 里那段手写递归删了；同一份判据还服务 AI 输入框的 `@` 引用与「+」对话框的「从项目选择」页签，见 ref/ai-chat/chat-ui-input.md。

**隐藏系统文件夹的单一名单**：`frontend/src/utils/fileTreeBuild.js` 的 `HIDDEN_SYSTEM_FOLDER_NAMES`（`.stagezone` / `__staging_area__`）。文件树只要不展示那个文件夹就够了（`groupByParent` 跳过它，子树自然到不了），但**凡是扁平清单都必须连子树一起剔**——`aiContextFiles.excludeSystemFolders` 干这件事，Cmd+P 快速打开与 AI 的两个「挑一份文件」入口都过它。不这么做的话暂存区里的文件会一条条列出来（真机实测：「从项目选择」页签第一行就是 `__staging_area__`）。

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

## 反馈面板与外壳的接缝（2026-08 立，2026-09-21 入 rail）

反馈面板**不在页面树里**：`App.vue onLaunch` 经 `utils/feedbackWidget.js`
在 `<body>` 下单独 `createApp` 挂一个实例（因此天生免疫下面那条页面栈多实例地雷）。
它与外壳的接缝：① `utils/overlayState.js` 的 `globalOverlayActive` 被
`desktopOverlayActive` 或进去（面板自己不调 `setViewsVisible`，否则和那个 watcher 抢
BrowserView 显隐）；② admin 页新增 nav key `feedback`（用户反馈看板）。详见
`.claude/agents/feedback-optimizer.md`。

**入口在 rail 底部，全局不再有浮球（dev-board#755）**：原来右下角那颗可拖动的浮钮
（`.awdfb-launcher`）撤了——维护者判词「整个界面浮球太多、看起来非常混乱」。现在三处入口：
工作台 rail 最底下那个图标（`GLYPHS.feedback`，`@tap="openFeedback"`，排在成员堆叠之后、
**不按 `isClientView` 收**——客户也该报得出问题）、项目列表页页头的「反馈」按钮
（那页没有 rail，而它是启动的唯一落点；浏览器端没有应用菜单，这里没入口就等于报不了问题）、
桌面应用菜单「帮助 > 报告问题…」。三处都调
**`utils/feedbackWidget.js` 的 `openFeedbackWidget()`**（内部 `uni.$emit('awd:open-feedback')`）——
面板是 body 级单例，页面组件够不到它的实例，**别各写各的 `uni.$emit`**。
面板本身跟着钉在窗口左下角（`left:58px` = rail 50 + 8，`bottom:34px` 让开 26px 状态条），
不可拖动、不持久化位置；「浮钮避开主操作区」那套让路机制（`utils/keepClear.js` +
`data-awd-keep-clear`）随浮钮一起删了。
护栏 `frontend/tests/feedback-widget/rail-entry.test.mjs`（`npm run test:feedback-widget`，已进 CI）
钉着「浮钮与拖动一行都不许回来」。

**页面栈地雷（本领域核心机制）**：navigateTo 反复进入 project-overview 不销毁旧实例——页面栈多实例并存，每个都持有全局监听。守卫模式：活跃实例指针 `window.__checkbaActiveOverviewVm` + isActiveOverviewInstance() 判活跃、去重状态挂 window 不挂实例、只清/接管指向自己的指针（beforeUnmount/onShow/mounted 三处配合）。切换项目用 reLaunch 避免堆叠。**外壳里新增任何全局订阅必须套用此模式**（PR#148/#151）。
**新页同样成立**：`project-home.vue` 套同一套守卫，但**必须用自己的指针名** `window.__checkbaProjectHomeVm`——复用工作台的 `__checkbaActiveOverviewVm`（:2086/:2291/:2352 登记与清理，:3444 判活跃）会让工作台的全局事件被概览页拦掉。`project-home` 的轮询纪律：只在 onLoad 与 onShow 各刷一次，不起定时器；**绝不调 `getVersionStatus` / `/version/status`**（enabled 时会一路走到 `ProjectRepoService` 跑两次 `git add "."`，工作台已有 ≥7 处触发点在喂同一份状态，概览页再打第三次是纯浪费且会与工作台争 per-project 锁）。要「最近修改」时间取 `/version/timeline` 最新一条的 when。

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
`.claude/agents/utility-tools.md`「变量库」一节，恢复/彻底拆除都先读那里。它是编辑器工具栏「解析」按钮的联动窗格，要和正文并排看，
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

## AI 面板里的钢琴键导航列（2026-09-22，dev-board#791）

长会话（律师一轮尽调常有二三十问）靠 `components/AgentMessage/ChatTurnRail.vue` 变成可寻址的：
贴在 AI 面板消息区右缘的一列 12px 刻度，每轮一格，hover / 键盘聚焦展开成 200px 浮层逐轮列出提问。
**它在 AI 面板内部，不是工作台的第五列**——面板默认 360px、下限 240px，再切一列会把正文压到 200 以下。
数据与跳转契约见 `.claude/agents/ref/ai-chat/chat-ui-rendering.md` 的「钢琴键会话导航」，外壳这一侧只有三条：

- **它需要一个可定位的容器，而滚动容器自己给不了**：`.message-list` 没有 `position: relative`
  且 `overflow-y:auto` + `overflow-x:hidden`，`.message-list-content` 再叠一层 `overflow:hidden`——
  绝对定位的浮层挂在里面会随内容滚走、展开的部分被两层 overflow 裁掉。所以 `ChatInterface.vue`
  给 `.message-list` 加了**兄弟包裹层 `.message-area`**（`position: relative; display: flex;
  flex: 1; min-height: 0;`），rail 与 `.message-list` 是它的两个 flex 子元素，浮层按 `.message-area`
  定位。形制与同文件 `.return-to-latest`（挂在滚动容器之外）同源。
- **静息刻度占一个真的 12px 列，不覆盖在消息上**：覆盖会把 `.message-list` 右缘的滚动条一起吃掉
  （macOS 的浮层滚动条就在那条线上，点不到）。展开层才是 `position: absolute` 的覆盖层，
  `max-width: calc(100% - 12px)` 让窄面板（<300px）自动收窄——**百分比按 `.message-area` 算，
  这就是浮层必须挂在包裹层而不是 12px 的 rail 根节点上的原因**。
- **z-index 6**：历史上是为了盖住 `.return-to-latest` 的 5。dev-board#870 起 `.return-to-latest` 已改成 `.message-area` **之下**的常驻留白带（36px，在流内、无 z-index），两者不再重叠，6 保留无害。

改这块时 `node tests/chat-presentation-ui/run.mjs` 有一整段真渲染断言守着（刻度数 = 用户轮数、
点第 N 格后那一轮进视口顶部、滚动时当前轮跟随、单轮不渲染、键盘 Enter 可跳、窄面板浮层收在消息区内）。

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
- **Windows 右上角原生窗控跟随主题（dev-board#865）**：`titleBarOverlay` 是系统画的覆盖层，不吃 CSS。`main.js` 的 `titleBarOverlayFor(dark)` 出取值（浅色 `#ffffff/#3c4043` 保持改造前原值；深色 = 色源 `roles.dark.surface` / `roles.dark.text-2`，即顶栏 `.project-header` 的 `--awd-surface` 与图标色），`syncTitleBarOverlay()` 按 `nativeTheme.shouldUseDarkColors` 调 `setTitleBarOverlay`，**只在 win32**。两个触发点：`applyNativeTheme`（渲染层 `checkba:set-theme` 每次推主题都经过它）与 `nativeTheme.on('updated')`（「跟随系统」时用户在系统设置里切深浅）。改配色色源时主进程这两个字面量要跟着改，`desktop/tests/titlebar-overlay-theme.test.js` 对拍色源。**不要为此把 `themeSource` 改成按平台分流**：nativeTheme 本来就是应用主题的镜像，mac 交通灯那条不变式照旧。
- **编辑器标签（`.tab-item`）在 project-overview.scss 里只有一份定义了**。此前有两份：
  靠前那份是 VS Code 式贴合标签，被靠后那份整个覆盖成死代码，实际生效的是一排
  10px 全圆角 + 四面描边 + `min-width:100px` 的「筛选 chip」，与下方编辑器完全断开。
  死代码那 140 行已删（`.tab-icon` 与 close 的 hover/active 配色是其中唯一还活着的
  片段，已折进现存那份）。现在的形制：36px 满高、方角、无四面描边、右侧 1px 分隔线、
  激活态白底 + 2px mint 顶线、12px/500 文件名、× 悬停或激活才显形。
  **`.tab-item` 的高度写死 36px 不用 `height:100%`**：中间隔着 uni `scroll-view`
  的内层包裹元素，那条 100% 链断了标签会塌成 0 高。
- **标签支持鼠标中键关闭（2026-08-21，dev-board#97）**：`.tab-item` 上挂
  `@mousedown="onTabMouseDown"` + `@auxclick="onTabAuxClick"`（两个方法在
  `fileOpenTabs.js`，紧挨 `closeFile`），中键走的就是 `closeFile(file.id, pane)`——
  与点 × 同一条路径，脏改动落盘/BrowserView 销毁等闸门一个不少。mousedown 与 auxclick
  两处都对 `button===1` preventDefault（压掉 Linux/Windows 的中键自动滚动）。
  uni-h5 的 `<view>` 默认 inheritAttrs，原生 `auxclick` 直接落到 `<uni-view>` 上。
  标签没有「固定/不可关」概念，所以没有例外分支；要加固定标签时先在这里加判断。
  app-e2e J6.3 末尾用 `page.mouse.click(..., { button: 'middle' })` 关设置标签兼作覆盖。
- **标签栏与工具栏的悬浮细滑轨 `.awd-hairline-scroll`（2026-09-09，dev-board#543）**：
  定义在 **`App.vue` 的全局 `<style>`**（不是 scoped——uni `<scroll-view>` 真正
  overflow 的是内层 `div.uni-scroll-view`，组件的 scope id 只落在 `<uni-scroll-view>`
  根元素上），**4px** 轨、thumb 圆角、静止透明、容器 `:hover` 才用
  `--awd-border-strong` 显形。用在 `.etb-scroll`（EditorToolbar）与左右两条
  `.tabs-scroll`；`:show-scrollbar="false"` 与那几条 `display:none` 兜底一起删掉了
  （它们会让 uni 给内层元素挂 `.uni-scroll-view-scrollbar-hidden`，把细滑轨也灭掉）。
  **直接滚动容器（dev-board#1575）**：侧栏复用时发现，当前 Chrome 仅设置
  `:hover::-webkit-scrollbar-thumb` 可能不刷新直接滚动容器的滑块，而内层滚动结构正常。
  现由宿主设置 `--awd-scrollbar-thumb`（静止透明、hover 为边框色），伪元素读变量。
  回归 `hairline-scroll-ui.mjs` 对照直接/内层、横/纵向；不能将不显形先入为主归为截图局限。
  **标准属性 `scrollbar-width` 被关在 `@supports not selector(::-webkit-scrollbar)` 里**：
  Chromium 一看到它就整个忽略 `::-webkit-scrollbar` 那套，4px 会退化成 thin（约 8px），
  把按 4px 算好的两处偏移带歪。
  滑轨占的 4px 是从内容盒里扣的，两处各自的补偿不一样，**改这个数前先看这两条**：
  - `.etb-scroll` 是 `height: calc(100% - 8px)` + `margin-bottom: -4px`。按
    「行高 38 / 行内内容 26 / 滑轨 4」算：边框盒 = 26+4 = 30px（= `100% - 8px`），
    负外边距让外边距盒回到 26px，`align-items:center` 之后内容盒恰好 y6..32，与
    `.etb-right` 对齐，且**有没有滑轨都一样**（不定高的话两种情况会各偏，正是 #502
    那种错位）。三个数任何一个变了都要重算，别只改滑轨那一项。
  - `.tabs-scroll` 是 `height: calc(100% + 4px)` + `position: relative; **z-index: 2**`
    （`.tab-item` 是写死的 36px，内容盒少 4px 会被 uni 挂的 `overflow-y:hidden` 裁掉
    激活标签那块白底；多出的 4px 溢出到编辑区头上，`.editors-container` 与
    `.editor-pane` 都是 `position:relative` 且有背景色、排在更后面，**z-index 只到 1
    时下面 3px 会被盖掉**——真渲染对照实测：z2 时 hover 后 y79.0..82.5 全是
    `#C3BCA9`，改回 z1 只剩 y79.0..79.5 那 1px，其余是编辑器白底）。
  z-index 只给 `.tabs-scroll`，**不要给 `.etb-scroll` 或 `.etb-wrap`**——工具栏下拉是
  `position:fixed` 弹层，多一个层叠上下文就把它们框住了。
  **截图验证边界**：#543 的历史环境曾出现 CDP 截图拍不到滑轨、系统截图可见的
  对照。#1575 在 Chrome 156 中实测，Puppeteer 显式去掉默认 `--hide-scrollbars`
  后可拍到原生滑块；测试必须先确认没有隐藏滑轨，再联合截图、真实 hover 与滚动验证。
  若当前环境仍拍不到，可用系统区域截图做对照，不要直接断言所有 CDP 截图都不支持。
- **工具栏那一行里带边框的定高控件必须 `box-sizing: border-box`（dev-board#543）**：
  本仓没有全局 `* { box-sizing }`（uni 只给 `uni-page-wrapper/uni-page-body` 设了），
  `.etb-field` 与 `.etb-stepper` 写的是 `height: 26px` + `1px` 边框，边框盒因此是 28px，
  成了 `.etb-row` 里最高的一件，把整行撑到 28、26px 的按钮在里面一居中就比右侧
  `.etb-right` 低 1px（走查实测 leftTop 93 / rightTop 92；两个都加 border-box 之后
  940 / 1240 / 1640 三种窗口宽下差值都是 0）。往这一行加新控件时照此办理。
- **`.tab-item` 必须有 `flex-shrink: 0`（dev-board#543）**：没有它，标签一多是整行被
  压扁而不是溢出，滚动条永远不出现。`max-width` 同轮从 200px 收到 160px——它是
  **content-box**，不含左右 20px 内边距与 1px 右边框，实测渲染宽 181px，按「标签实际
  多宽」调的时候要连带算上那 21px。
- **活动标签滚入视野（dev-board#543）**：两条 `.tabs-scroll` 各有一个
  `:scroll-into-view="tabsScrollIntoView{Left,Right}"` + `scroll-with-animation`，
  锚点是每个 `.tab-item` 上的 `:id="tabDomId(pane, file.id)"`（`fileOpenTabs.js`
  的模块级纯函数，非法字符换下划线——uni 对这个 id 的形状有硬要求
  `/^[_a-zA-Z][-_a-zA-Z0-9:]*$/`，不合只 `console.error` 然后什么都不做）。
  驱动挂在 **`activeFileIdLeft/Right` 的 watcher** 上，不是 `activateTab` 里：
  `openFile`、`moveTabTo`、`closeFile` 的相邻接管、按模式恢复都是直接写
  `activeFileId*` 的，watcher 才是唯一入口。`ensureActiveTabVisible` 先把值清空再在
  `$nextTick` 里赋（同一个 id 再次激活时属性值不变，uni 那个 watch 不会重新触发），
  并且**本来就整条可见就不滚**（scroll-into-view 是对齐到容器最左，点一个眼前的标签
  也会把整条抽一下）。
  **`tabDomId` 刻意不 export**：`tab-middle-click-close` 一类测试用
  `new Function` 把整个 mixin 源码包起来跑，模块级 `export` 会让那个工厂语法出错。
- **标签跨窗格拖拽 = 移动，按住 Alt/Option 才是复制，可编辑文档除外（2026-09-09，dev-board#542；#987）**：
  `moveTabTo(fileId, fromPane, toPane, beforeFileId, opts = { copy: false })`。
  默认从源列表 splice 掉再插进目标（源侧若移走的是活动标签，按 `closeFile` 同一条
  `min(idx, len-1)` 规则让相邻的顶上，空了置 null）；`copy:true` 才 `{ ...source }`
  留下双开那一份（`.tab-dual-open` 样式与 `isOpenInOtherPane` 保持不变，`closeFile`
  里那条「另一侧还开着就不销毁 BrowserView」的判断照旧成立）。
  修饰键在 dragstart 记进 `draggingTab.copy` 并写进 dataTransfer payload。
  **跨窗格移动前必须先落盘**（`flushTabBeforePaneMove`，两个 drop 落点共用的
  `commitTabDrop` 调它）：移动会把源侧的编辑器实例卸掉，而
  `LibreOfficeEditor.beforeUnmount` 自己写着「export 需要活的 webview，从这里保存
  已经太晚」——落不下来就不搬，toast `editor.moveTabSaveFailed`。
  **可编辑文档不许双开（dev-board#987）**：`commitTabDrop` 经 `canDualOpenTab` 判，
  会各自整份写回的实例（`useLibreEditor` / `isPlainTextFile` / `isDrawioFile` /
  非只读的 `merge-review` 标签）Alt 拖拽一律降成移动
  （照样先落盘）并 toast `editor.dualOpenEditableBlocked`；只读类（pdf / 图片 / 浏览器等）
  照旧双开。理由：两侧各一个活实例，一侧落盘后另一侧仍是旧内容、再保存就整份覆盖；
  `reloadFromBackend` 无条件丢本地未保存态且不保留光标，不能充当同步。
  单测 `tests/project-home/tab-dual-open-editable.test.mjs`。
- **关闭分屏 = 右窗格标签并入左窗格末尾（v0.49.0 C9-02）**：`toggleSplitMode` 关分屏时
  先对右侧每个标签走 `flushTabBeforePaneMove`（落不下就不关分屏，toast
  `editor.closeSplitSaveFailed`），再把右侧标签追加进 `leftFiles`（左右双开同一份只留左侧那个）、
  清空 `rightFiles`/`activeFileIdRight`；焦点在右或左侧没有活动标签时，右侧活动标签接任左侧活动标签。
  **不许退回「只置 splitMode=false」**：右窗格是 v-if，留着的标签看不见却仍被
  `pickActiveContextTab` 当成 AI「当前文档」，资源管理器点它还会让 `openFile` 把分屏自己打开。
  单测 `frontend/tests/project-home/split-close-merge.test.mjs`。
  `closeFile` 关掉右侧最后一个标签后自动走 `toggleSplitMode` 退出分屏（教程问题 76，dev-board#1713）；
  左侧关空不退出。单测 `split-auto-exit-on-right-empty.test.mjs`。
- **工具栏下拉在布局变化时收起（v0.49.0 C9-01）**：`EditorToolbar` 的下拉是打开瞬间的
  `position:fixed` 快照；除 #999 的 mousedown/Esc/blur/横滚四路收口外，另挂 `window resize`
  → `closeMenus`。工作台布局变化（分屏开关、标签跨窗格、面板开合）经 `triggerWorkbenchResize`
  派发 window resize，真实窗口缩放本身也是 window resize，菜单加速键开分屏这类不经 mousedown
  的路径靠它收口。已知、可接受：`triggerWorkbenchResize` 250ms 后的补派发会把这 250ms 内刚打开的下拉关掉。
  单测在 `frontend/tests/project-home/editor-toolbar-overflow.test.mjs` 的 BUG-70 段。
- **标签按文件类型着色（2026-09-09，dev-board#504）**：Word 蓝 / PPT 橙 / Excel 绿 /
  PDF 红 / Markdown 灰 / 图片紫，六色令牌 `--awd-file-*` 在 App.vue 里浅深各一套
  （也进了 `appTheme.js` 的 `THEME_TOKEN_NAMES`）。fileType → kind key 的**唯一出处**
  是零依赖纯函数 `pages/project-overview/fileKind.js`（`fileKindKey` / `fileKindClass`），
  经 `fileOpenTabs.js` 的 `tabKindClass(file)` 落成模板上的 `kind-*` class，
  **左右两个窗格的 `:class` 都要带**（数组语法，`[tabKindClass(file), { active: … }]`）。
  样式只在 `.tab-item` 那一份里：每个 `kind-*` 只设一个局部变量 `--awd-tab-kind`，
  图标 `color` 与激活指示条 `&::before` 各消费一次，缺席时用 `var(…, 回落)` 落回
  原来的 inherit / `--awd-accent-text` / `--awd-mint`——所以**非文件标签（浏览器、
  设置、插件、版本对比…）与未收录的扩展名一个像素都不变**。着色只落在图标与那条
  2px 顶线上，**文件名保持墨色不染**（12px 彩字在浅色外壳上读着吃力）。
  加类型：`fileKind.js` 加映射 + App.vue 加两处令牌 + scss 加一行 `&.kind-x`，
  单测 `frontend/tests/tab-visibility/file-kind.test.mjs` 里那条「三处一一对上」的
  断言会拦下只改一头的改法（`npm run test:tab-visibility`）。

## 应用内对话框（AwdDialog，dev-board#849）

`utils/dialog.js` 的 `showDialog`/`showSheet` 两个 Promise 入口 + 对 `uni.showModal`/
`uni.showActionSheet` 的全局接管，纯逻辑拆在同目录零依赖的 `dialogCore.js`（好让单测
`tests/dialog/awd-dialog.test.mjs` 用 node 直接 import）。

- **接管方式是 `uni.addInterceptor`，不是直接改写 `uni.showModal`——这是地雷**：发行构建
  默认开摇树（manifest 没关 `h5.optimization.treeShaking`），uni 的 vite 插件
  （`@dcloudio/uni-h5-vite/dist/plugins/inject.js`）会把源码里每一处 `uni.showModal`
  静态改写成 `import { showModal } from '@dcloudio/uni-h5'` 的直接引用，而 `window.uni`
  在发行包里只是个空对象（`plugins/pagesJson.js` 的 `registerGlobalCode`）——运行时去改
  `uni.showModal` 这个属性，开发服务器上看着生效，打出来的桌面包里一处都不生效。
  拦截器表是两条路径共用查询点：uni 的 `promisify` → `invokeApi` 每次调用都会查它，
  `invoke` 返回 `false` 即放弃原生弹窗（`uni-h5.es.js` 的 `queue()`）。所以现有 71 处
  调用点**一行不改**，开发与发行两种构建行为一致。装配入口 `installUniDialogBridge()`
  只在 `main.js` 调一次。
- **宿主挂 body，不写进 App.vue 模板**：uni-h5 的 `setupApp` 会把 `App` 组件的 `render`
  整个换成 `LayoutComponent`（`comp2.render = render`），App.vue 模板里写的任何元素都不会
  被渲染。所以 `AwdDialogHost.vue` 照 `utils/feedbackWidget.js` 的先例，由 `dialog.js` 的
  `ensureHost()` 在 `document.body` 下单独 `createApp` 挂载（容器 id `awd-dialog-host`），
  全应用一个实例；同一时刻只显示队首那一个，关掉后下一个接上（uni 原生是后一个直接覆盖
  前一个、前一个的回调永远不回）。
- **调用点零改动**：缺省按钮走 `common.confirm`/`common.cancel`（i18n），修的病灶是
  uni-h5 原生缺省给的是写死的英文 OK/Cancel；传空串也按缺省处理。`danger:true` 或
  `confirmColor` 命中 `dialogCore.js` 的 `DANGER_COLORS` 集合（几种历史写法 + `red`/
  `var(--awd-danger)`）映射危险态样式。
- **键位语义**（`resolveDialogKey`）：Esc → 取消（`showCancel:false` 也照样关，回包按
  取消）；Enter 且焦点在对话框内某个按钮上 → 按那个按钮（danger 打开时焦点在「取消」，
  回车因此是安全的取消而不是确认）；Enter 且焦点不在按钮上 → confirm（sheet 没有确认）；
  Tab/Shift+Tab → 组件内循环焦点；输入法组字中的回车不算（是上屏不是提交）。
- **新代码想直接用就不必经 uni.showModal**：`import { showDialog, showSheet } from
  '@/utils/dialog.js'`，两个 Promise 入口直接返回 `{confirm, cancel, content?}` /
  `{tapIndex}`。
- **全局字体令牌与 `<html lang>` 同步**（同一轮 dev-board#849 顺带修的）：App.vue 的
  `--awd-font-serif/-sans/-mono` 与 `uni.scss` 的 `$awd-font-serif/-sans/-mono` 逐字一致，
  `html, body { font-family: var(--awd-font-sans) }`——此前只有正文元素吃令牌，`uni.showModal`
  生成的 `<uni-modal>` 却直接掉到浏览器默认衬线字。`index.html` 的 `<html lang="zh-CN">`
  只是首帧写死值，运行时由 `utils/appLanguage.js` 的 `syncDocumentLang()` 跟应用语言走
  （浏览器按 `lang` 选 CJK 字形与断行规则，标成 en 时中文会落到日文/西文字形回退上）。
- **toast 仍是原生弹层，只改样式**：`App.vue` 挂的 `awd-uni-modal-zfix` style 现在只剩
  `uni-toast { z-index: 10001 !important; }`——`uni-modal` 那一半已经不需要了，
  `uni.showModal` 整个转发给 AwdDialog，`<uni-modal>` 不会再出现。

## 非文件标签不能当活跃文档（dev-board#779 K8，2026-09-22）

`currentActiveTab()` 是交给 AI 的「用户此刻正在看的文档」，现在只是
`pages/project-overview/activeTabContext.js` 里 `pickActiveContextTab()` 的一行转发
（零依赖纯函数，单测 `frontend/tests/tab-visibility/active-tab-context.test.mjs`，
跟着 `npm run test:tab-visibility` 跑）。取值规则与原来逐条对应（聚焦窗格优先，
否则 `left || right`），只是**不合格的标签当作「这一侧没开文档」**。

判据以 **id 形态为主**：真实项目文件的 id 是后端 Long 主键，字符串化后整串是数字；
虚拟标签一律不是（`web_xxx` / `artifact-<id>` / `vcmp-…` / `commit-history_<pid>` /
`merge-review_<pid>_<path>` / `insight-entity_<kind>_<id>` …）。**`NON_FILE_TAB_TYPES`
那道只是第二层**：AI 计划 artifact 标签的 `tabType` 是 `'markdown'`、`fileType` 是
`'md'`，光看类型它就是一份正常的 md，只有 id 认得出来——所以**新增虚拟标签时不要
指望在 fileKind 的名单里加一行就够，id 形态那一条才是承重的**。

病灶：AI 刚输出完计划、artifact 标签自动打开并激活，用户紧接着说「按这个改」，
后端 `read_document` 对 `artifact-12` 走 `Long.parseLong` 抛异常，把
`Error reading document: For input string: "artifact-12"` 当返回值交回来；那个串非空，
通过了 `ContextAssemblerService` 只判 `isBlank()` 的守卫，被当成文档正文写进
`<active_document>` CDATA。后端同批补了第二道（`isToolFailureText`，见 ref/ai-chat/prompt-context.md）。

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
- 结构：品牌标题 / tagline / lead（取 `onboarding.unlock.brand.*`，即 `design/copy/brand-copy.json` 的逐字副本，不自创）→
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

**历史左栏「项目」面板（#1582 已移除该入口，保留以下旧契约记录）**（`key: 'projects'`，`LEFT_SIDEBAR_PLUGINS` 第二项）：`<ProjectListPane :current-project-id="projectId">`，
两态都可用；当前项目那张卡描边高亮、点它不重进；改当前项目的名字 emit `project-renamed`，顶栏跟上；
删掉的正是当前项目时回无项目态外壳。面板里的弹窗经 `overlayState.setGlobalOverlay` 让工作台藏 BrowserView。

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

## 日程标签与标签快照（dev-board#1048 / #1049，2026-09-29）

规格：`docs/superpowers/specs/2026-09-29-defer-login-welcome-tab-design.md` §7 §8。

### 日程标签（`tabType:'calendar'`）

- **单例**：id 恒为 `'calendar'`，左右两窗格任一边开着就只激活并更新深链，不开第二个；新开落当前焦点窗格（未分屏恒为左）。
  开法在 `pages/project-overview/calendarTab.js`（零依赖方法组，照 `welcomeTab.js`）：`openCalendarTab({ focus, group })` /
  `closeCalendarTab()` / `onCalendarOpenProject` / `onCalendarOpenFile`。`provide()` 同时注入 `openCalendarTab` 给子组件。
- **不是文档**：`'calendar'` 在 `fileKind.js` 的 `NON_FILE_TAB_TYPES` 里，id 非数字，`isContextEligibleTab` 恒 false；图标 `ICONS.calendar`。
- **全局视图**：左右两条 `v-else-if` 渲染链各一份 `<CalendarPane embedded :project-id="null" …>`——有项目态也传 null，
  跨项目事项全列，筛选弹层里按项目收窄（CalendarPane 在 projectId 为空时才显示项目筛选段）。CalendarPane 是
  `defineAsyncComponent` 懒加载（带着 FullCalendar，没开过日程标签的会话不付这份成本）。
- **宿主高度**：`.pane-content` 是定高 flex 列，CalendarPane 根 `flex:1; height:100%`，FullCalendar 按宿主高度排版不会塌成 0；
  窗格尺寸变化走 `triggerWorkbenchResize` 派发的 window resize，FullCalendar 自己响应。标签形态按**窗格宽**收窄：
  `.calendar-pane.is-embedded` 开 `container-type: inline-size`（`cal-pane`），≤1080 页头换行、≤860 议程收到 280px、
  ≤640 上下排（日历定高 460px，主体整块滚动）——媒体查询按窗口宽算，分屏时对不上。
- **深链**挂在标签对象的 `calendarFocus` / `calendarGroup` 上；同值再点一次要先清空、下一拍写回（watch 才会触发，同 `openSettingsTab` 的 adminNav）。
- **标签内的跳转**（CalendarPane embedded 时只 emit，先收掉自己的 TaskDialog）：「进入项目」同项目就地不动、跨项目 `leaveWorkbench`
  进该项目；文件芯片同项目 `onTaskOpenFile` 就地打开、跨项目 `leaveWorkbench` 带 `openFileId`。页头「返回」在 embedded 时不渲染。
- **入口**：账户下拉「我的日程」/ 命令「日程」（`goCalendar`）、左栏日程面板「查看全盘日程」（emit `open-calendar`）、
  左栏「项目」面板的事项概览格 / 「查看日程」/ 下一件（`openSchedule`，带 group / focus，走注入的 `openCalendarTab`）、
  设置「个人 → 事项」的查看日程（`PersonalTodosPanel`，注入存在时开标签，薄壳页里照旧 navigateTo）。
  提醒通知点击走 `taskReminders.openReminderTarget`：页面栈顶是工作台且活跃实例指针指着它就开标签，否则 navigateTo 薄壳页。
- **直链薄壳** `pages/calendar/calendar`：进来即 `reLaunch('/pages/project-overview/project-overview?[id=]&tab=calendar&focus=&group=')`
  （`calendarShellTarget`，带 `?projectId` 才进该项目，否则进无项目态外壳）；工作台 `onLoad` 在标签快照恢复之后消费 `?tab=calendar`。
- 两个全屏遮罩 `.cal-filter-mask` / `.task-dialog-mask` 在 App.vue 的拖拽区退出名单里（`calendar-tab.test.mjs` 断言）。
- 无项目态 rail 上的「日程」仍是左栏议程面板（`ProjectCalendarPane`），不变。
- 护栏：`check:nav` 三条（四处入口 / 渲染分支 / 薄壳与提醒落点），单测 `tests/project-home/calendar-tab.test.mjs`。

### 标签快照（`pages/project-overview/tabSnapshot.js`）

- **两份**：无项目态 `global_tabs`，有项目 `project_${id}_tabs`（`workbenchStorageKey(projectId, 'tabs')`），存 `uni.storage`。
  形状 `{ v:1, left:[], right:[], activeLeft, activeRight, splitMode, focusedPane }`。
- **只存白名单字段**（`SERIALIZERS`，逐类型）：文件 `{id,name,fileType,wpsFileId,filePath}`；尽调清单 `{id,requestId,name,type,fileType}`；
  web `{url}`；welcome / calendar / commit-history 只有 id+name；admin-settings `{adminNav,adminService}`；market-detail `{marketSpec}`；
  insight-entity `{entitySpec}`；diff `{diffSource,diffTarget}`；version-compare `{compareSpec}`；version-text-diff `{versionSpec}`。
  **一次性深链不存**（`pendingLocator`、日程 focus/group、提交历史 focus/focusSha/token）——重启再弹一次定位/编辑框是打扰；恢复时补默认值。
- **不存的标签**：合并比对稿（裁决只在引擎实例里；后端待决记录让版本面板再给入口）、AI 产物 markdown（内容只在内存）、
  任何认不出来的 tabType（新类型没进白名单就不恢复）。动态插件 `tabType:plugin` 只存规范 id/pluginId/name，项目限定、跨窗格单例；清单核验后才挂载，运行权限与入口不从快照读取。**新增标签类型要在 `SERIALIZERS` 登记才会被恢复。**
- **恢复**（`restoreTabSnapshot`，onLoad 调，在 activeTabsByMode 那段之后）：快照里有文件 / 对比标签时发**一个**
  `GET /api/projects/{id}/files?tree=true`（`fetchTabSnapshotFileIndex`，回收站里的不在其中），不存在的文件标签静默丢弃，对比标签两份都在才留；
  清单拉失败就不核对（原样保留）。无项目态只恢复全局标签（欢迎 / 日程 / 设置 / 插件详情 / 网页）。单例（`SINGLETON_TAB_TYPES`）跨两窗格按 id
  去重（先左后右），同窗格重复 id 只留第一个；未分屏时右侧并进左侧。快照对象也过一遍白名单。单例名按当前语言重取。
  与恢复期间已开的标签合并（`mergeRestored`：恢复的在前，已开且激活的保持激活）。**快照优先于 `activeTabsByMode` 的旧记忆。**
- **欢迎页**：无项目态启动时「启动时显示欢迎页」只在**什么都没恢复出来**时生效（同 VS Code `startupEditor`：恢复了编辑器就不另开）；
  快照里有欢迎标签则照恢复，不管开关。
- **引擎文档不会一次全拉起**：恢复只恢复标签条，LOWA 保活池只挂「激活 + LRU」（`leftLibreFiles`，LRU 初始为空），
  其余标签点到时才加载；文本编辑器与网页标签同理（v-if 单实例 / 网页保活池只收激活 + LRU）。不需要额外的 lazy 标记。
- **写入**：计算属性 `tabSnapshotSignature`（只读白名单字段的 JSON）变化 → `scheduleTabSnapshotSave` 节流 300ms 尾写；
  `leaveWorkbench` 第一行、`beforeUnmount`、`pagehide` 同步写（`flushTabSnapshot`）。**恢复完成前一律不写**（否则恢复那个 GET 的往返里
  空标签条会先把快照覆盖掉）。
- 护栏：`check:nav`「标签快照」一条，单测 `tests/project-home/tab-snapshot.test.mjs`。

## 非文件标签 `insight-entity`（dev-board#541）

「依据」实体浮窗上的「在新标签页打开」会在中栏开一个实体详情标签：
`tabType:'insight-entity'`、id `insight-entity_<kind>_<id>`、单例（跨两侧查重）、
直接 push 进 `rightFiles` 绕过 `isFileTypeSupported`——与 `market-detail` / 浏览器 tab 同法，
渲染分流在左右两条 `v-else-if` 链里各一份 `<InsightEntityDetailPane>`。

两条与外壳有关的口径：
- **未分屏时强制开分屏并落右侧**（`splitMode=true` + `focusedPane='right'`）。
  这个动作的意义就是「正文与详情并排看」，开在左边会把用户正在读的那份文档顶掉。
- `'insight-entity'` 必须进 `pages/project-overview/fileKind.js` 的 `NON_FILE_TAB_TYPES`，
  否则标签会被按扩展名上色。

开法本身外置在 `pages/project-overview/insightEntityTab.js`（方法组，同 tabDragSplit.js 的先例），
单测 `frontend/tests/insight/insightEntityTab.test.mjs`（`npm run test:insight`）。
浮窗本身**不是标签**：它挂在页面根节点、position:fixed 贴点击点，详见 doc-insight.md。

## 非文件标签 `commit-history`（dev-board#624）

「提交历史」= 程序员那份 `git log --graph --all`（主线 + 各进行中稿 + 案件库最新稿的统一历史），
渲染组件 `frontend/src/components/version/CommitHistoryTab.vue`，领域契约见 version-control.md 的
「协作历史」一节。标签管道口径：

- **`tabType:'commit-history'`、id `commit-history_<projectId>`、单例（跨两侧查重）**，
  直接 push 进 `leftFiles`/`rightFiles` 绕过 `isFileTypeSupported`——与 `market-detail` /
  `insight-entity` / 浏览器 tab 同法；开法在 `pages/project-overview/fileOpenTabs.js`
  的 `openCommitHistoryTab(spec)`。**单例是硬要求**：重开一次等于把筛选、滚动位置、
  选中的那一版全抹掉，而三个入口常常被同一个人在几秒内连点。
- **三个入口**：顶栏协作 chip（`project-overview.vue` 的 `.collab-chip`，整块可点，
  `focus: collabCloud && collabCloud.remoteAhead ? 'remote' : ''`）、协作抽屉
  `CollabDialog` 里那个按钮、版本面板顶部的「查看完整历史」链接——后两者都是
  `$emit('open-history')` 冒泡到页面上的 `@open-history="openCommitHistoryTab({})"`。
- **`historyFocus` + `historyFocusToken` 成对存在**。`focus` 说这次要定位到哪儿
  （`'remote'` = 第一条还没取回的版本，从「同事交了新稿」那个 chip 进来时用）；
  `focusToken` 每次点击自增一，**没有它的话 focus 值不变时 props 也不变、已经挂载的
  组件不会重新定位，用户会以为按钮坏了**。两个都要透传给 `<CommitHistoryTab>`
  （`:focus` / `:focus-token`，左右两条 `v-else-if` 链里各一份）。
- `'commit-history'` 已在 `pages/project-overview/fileKind.js` 的 `NON_FILE_TAB_TYPES` 里
  （否则会被按扩展名上色）；标签图标走 `fileOpenTabs.js` 里 `GLYPHS.history` 的特判。
- **关闭走通用的 `closeFile`，标签管道里不需要为它加任何特判**：没有引擎实例、
  没有保活池/LRU 注册、没有 `flushSave`（它只是 `GET /version/history` 的只读视图）。
  组件自己在 `mounted` 挂了三个全局监听（`keydown`/`mousedown` 捕获阶段 + `window focus`
  自动刷新）与一个关键词防抖 `setTimeout`，四样都在它自己的 `beforeUnmount` 里摘干净——
  **加新的全局监听要记得同步加到那个 `beforeUnmount`**，标签页是随时会被关掉的。

## 非文件标签 `merge-review`（dev-board#630）

「合并比对稿」= 同一段两边都改了的那几处交给律师逐处裁决的**可编辑**稿，
渲染组件 `frontend/src/components/version/MergeReviewTab.vue`，领域契约见 version-control.md 的
「三方合并与逐段溯源」一节。标签管道口径：

- **`tabType:'merge-review'`、id `merge-review_<projectId>_<path>`、单例到「一个项目的一条路径」**，
  直接 push 进 `leftFiles`/`rightFiles` 绕过 `isFileTypeSupported`——与 `commit-history` / `market-detail` /
  `insight-entity` 同法；开法在 `pages/project-overview/fileOpenTabs.js` 的 `openMergeReviewTab(spec)`（:579）。
  **id 里带 path 是硬要求**（`commit-history` 一个项目一个就够，这里不行）：一次冲突常常有好几份文件，
  每份各是一份稿。**单例同样是硬要求**：裁决总览那一行的按钮常被连点，重开一次等于把已经处理过的那几处裁决、
  已经接受/拒绝的修订全部丢掉重来——**而那份合并稿只在引擎实例里，关掉就没了**，后端不存它。已经开着时只激活。
- `spec` 的形状是 `{projectId, path, name, ctx, mergeBase, mainRef, otherRef, sides:{main, other}, readonly?, fileId?}`，
  由 `AdoptConflictDialog` 的「打开合并比对稿」按钮 `$emit('open-merge-review', spec)`，
  经 `VersionPanel`（三个语境的 `v-if` 分支各透传一次）冒泡到页面上的 `@open-merge-review="onOpenMergeReview"`。
  三个 ref 的物理侧随语境不同，**页面这一层不做任何方向推导**，原样透传。
- **不分屏时落左窗格、已分屏时落当前焦点窗格**（`targetPane = splitMode ? focusedPane : 'left'`，:592），**不像 `insight-entity` 那样强制开分屏**：这份稿就是律师此刻要干的活本身，不是「并排看的详情」，把它挤到半边反而难裁。
- `'merge-review'` 已在 `pages/project-overview/fileKind.js` 的 `NON_FILE_TAB_TYPES` 里（:17）。
  **这条不只是「别上色」**：标签名里带的是那份 docx 的文件名，跟着 Word 蓝走会让律师以为自己开的就是正文，
  保存/关闭的心智全错——它是一份临时比对稿，关掉不影响那份文件。
- **关闭走 `closeMergeReviewTab(file)`（:613），它只关标签页、不动后端的待决记录**：
  「先不处理」与「已经裁完了」在后端是同一个状态（有没有那条待决记录），关标签页不是撤销。
  引擎实例随标签页销毁（不进保活池、不注册 LRU、没有 `flushSave`——它没有任何 upload 路径）。

## 相关文件

> **客户能看到什么（用户 2026-12-23 决定，dev-board#2644，服务端过滤）**：事项只有标题、状态、日期（`ProjectTaskService.forViewer` 的 `CLIENT_FIELDS`）；备注、负责人、关联文件只给律师。`source=next_step` 的事项（`POST /api/tasks` 带 `origin:"next_step"`）与档案的「下一步」（`ProjectProfileService.STAFF_ONLY_KEYS`）只给律师：给客户的 `GET /profile` 里没有这一项（4 条，律师 5 条），项目卡片的 `profile` 里没有这个键。三个字段的写入对客户一律回 `reason:"FORBIDDEN"`。项目的 AI 对话标题客户不可见。参与人数（`overview/stats` 的 `memberCount`，对客户不带这个键）与项目卡片的负责人（`managerId` / `managerName` / `managerAvatarUrl`，对客户为 null）只给律师，前端没有值就不渲染（dev-board#2675 / #2652）。项目群（`ImConversation.projectId` 非空）的 `members`：持访问码的客户，以及在这个项目里角色为 CLIENT / CLIENT_NAMED / CLIENT_GENERIC 的自有账号，都只得到 `{members:[]}`、没有 `humanCount`；不属于项目的群不变。项目群助手（`ImAgentService` → `ImSharedProjectContext.prepare`）只要群里有任何一个客户就不带项目档案，包括暂时没有项目权限、仍留在群里的客户（恢复权限后读得到这期间的回复），这时文件也只带客户可见的；任务在任何群里都不交给助手，客户不能发起助手回复。`LocalCoreStore` 用自己的 SQL 回答同名的几条读接口（项目卡片、成员名单、文件），客户成员按同一套规则返回：改常规路径的规则时两处一起改。工作台对客户账号（`isClientView`）没有 AI 面板、对话模式与共用的事项弹窗；顶栏的负责人按 `overviewIsClient` 隐藏，用自己账号参与的客户成员也一样。
> **概览页的写接口（dev-board#2641）**：「有没有被别人改过、有没有权限」由服务端在写入的那一刻判断。业务上的成败都是 HTTP 200；HTTP 404 只表示对面是没有这个接口的旧服务器。
> - `PUT /api/projects/{id}/profile/{fieldKey}` 的 body 出现 `expected` 键（可为 null）才比对**库里的值**，不同就不写，回 `reason:"PROFILE_CHANGED"` + `data.field`（该字段现状）；不带这个键的是旧客户端，直接写。`source=default` 的立项时间是推算的、库里没有，`expected` 要传 null。比对前两边都过 `ProjectProfileService.normalizeValue`，与前端跑同一份用例 `fixtures/project-overview/profile-value-normalize.json`。
> - `POST .../profile/nextStep/complete` `{expected, taskUid}` → `{field, task}`，`POST .../profile/nextStep/restore` `{taskUid, value}` → `{field, taskKept}`（`ProjectNextStepService`）：记任务与清空、删任务与写回各在一个事务里，同一个 `taskUid` 重发安全。撤销只删建出后没再改过的任务，判据是库里 `updatedAt` 等于 `createdAt`（建时用 `markUntouched` 对齐）。
> - 无写权限的回包（本条三个接口与 `/api/tasks` 的增改删）带 `reason:"FORBIDDEN"`。
> - 锁的次序：项目行（事务第一条语句）→ 任务行 → 字段行，行都按主键锁；按 `(project_id, field_key)` 或 `uid` 去锁在 MySQL 上会锁间隙、锁全表。PUT 回包的 `updatedAt` 在改已有的值时是上一次的，别拿它做比对。三库用例 `ProfileSaveDatabaseTest`（H2）/ `ProfileSavePostgresTest`（CI 会跑）/ `ProfileSaveMysqlTest`（`AWD_MYSQL_SCHEMA_CHECK=1`）。
> 新增一个会答复客户的接口时，`ClientMemberRoutesTest` 通常会失败：先决定客户能不能看，再改 `backend/src/test/resources/security/client-member-routes.txt`。它看不到的（要特殊请求体或上传的接口、`message-center/action` 背后的动作、没有预置的数据）写在该测试的类注释里，照样要自己想清楚。

- `frontend/src/services/host.js` — **访问桌面壳能力的唯一出口**（浏览器面板/截图/剪贴板/组件下载/自动更新/本地文件对话框/应用菜单等）。业务代码一律 `import { host } from '@/services/host.js'`，**不要再写 `window.checkbaDesktop`**；「是不是桌面壳」用 `isDesktopHost()`。桌面态逐字段透传、Web 态缺席，所以既有的 `if (host.browser && ...)` 子对象守卫必须保留（守卫就是能力探测）。详见 doc-editor.md 的「宿主能力层与编辑器容器」。
- `frontend/src/config/panelRegistry.js` — 可停靠面板注册表（**取代了原 `config/tools.js` 的 `WORKBENCH_TOOLS`，那个文件已删**，底栏三项现在是「停在 bottom 档的面板」）；`fileActions.js` — 文件树批量操作；`workbenchActions.js` — OCR/内链 scheme 常量。
- `frontend/src/components/FileTree.vue`（5225 行）— 左栏文件树。
- 各页面（行数实测）：login.vue(931)、newproject/index.vue(680)、wizard.vue(1007，重跑语义见 PR#134)、userprofile.vue（**已是薄壳页**，2026-08-20 起挂 `AdminPane initial-nav="work_log"`，个人中心的四栏内容在 `components/userprofile/Personal*Panel.vue`）、variable-library.vue(543)、admin.vue(**已是薄壳页 ~30 行**，实体在 `components/admin/AdminPane.vue`，含插件广场入口；原来的「记忆同步」面板 nav key `memory` 已随 dev-board#440 撤掉，见 version-control.md)、plugin-market.vue(22，**已是薄壳页**，实体在 `MarketPane`)。
- **项目列表**（2026-09-29 起）：内容本体 `frontend/src/components/project-list/ProjectListPane.vue` + 同目录 `project-list-pane.scss`（根 `.project-list-pane`，开容器查询 `project-list-pane`，≤520px 收成紧凑项目行）；`pages/project-list/project-list.vue` 是直链薄壳（根仍是 `.page-project-list`）。下面这段描述的内容、类名与门控全部跟着搬进了 Pane，只有三处不同：没有页面大标题（外壳 `.sidebar-header` 出「项目」）、页头的「日程 / 反馈 / 个人中心」按钮不搬（rail 上各有入口）、离开工作台的跳转（进项目 / 删当前项目 / 去日程 / 浏览器端新建）一律走注入的 `leaveWorkbench`。首次启动的「可选组件」面板搬到工作台 `onLoad`（只在无项目态触发），当日事项摘要 `todayDigest` 搬到工作台 `mounted`。
- **项目列表页（2026-09-29 前的形态）** `frontend/src/pages/project-list/project-list.vue` + 同目录 `project-list.scss`（样式 `@import` 引入，照 project-overview.vue + .scss 的既有形制）。整块搬自 `userprofile.vue` 的 projects tab，卡片类名 `.project-item-card` 保持不变（e2e 锚点）；页面根 `.page-project-list`。**新建入口在列表下方**（`.create-section`，两张 `.create-card`：打开文件夹 / 新建项目文件夹，走 `utils/ideOpen.js` 的 `openFolderFlow`/`createFolderFlow`，命名弹窗同页）；「单独打开一个文件」已去掉——它造出的是没有归属的临时项目（`openFileFlow` 仍留给应用菜单与拖拽）。浏览器版没有系统文件夹对话框，降级为 navigateTo `newproject` 页填表建托管空白项目。承载 `InviteMemberDialog` 与 `CloudAcceptDialog`（**这两个必须一起搬**，`CloudAcceptDialog` 的两个入口是协作唯一入口，`CollabDialog.vue:271` 的邀请话术还指着它）。CLIENT 隐藏「+ 新建项目」「从团队案件库取一份案卷」与卡片上的删除/重命名/邀请。角色文案唯一来源是 `config/memberRoles.js`（搬迁时把原来硬编码的 `getRoleLabel` 映射表换掉）。**不要搬**「进行中/已完成」那两张统计卡——它们是写死的字面量 0，Project 实体根本没有状态字段。
**统一列表（2026-10-11，dev-board#1205）**：用户明确窄侧栏只要言简意赅的高密度项目行。已删除 grid/list 切换、网格分支与旧 `checkba_project_list_view` 偏好读取；旧值不影响布局。列表根 `.project-table`、行 `.ptable-row`，E2E 使用 `.project-list-pane .ptable-row`。账户目录同样单行呈现名称和“本机 / 云端 / 可获取 / 待电脑开启”，完整位置放 title，“其他位置”独立按钮保留。
**项目档案接进列表了（2026-08-18 二改）**：`ProjectCardDTO.profile` 是
`fieldKey → 值` 的 map，**只含已填的**，键就是 `ProjectProfileService.FIELD_KEYS`
（client / matterType / openedAt / nextStep / counterparty）。取数是
`ProjectProfileFieldRepository.findByProjectIdIn` 一次 IN 后在内存分组——
**别改成逐项目调 `ProjectProfileService.getProfile`**，那条是概览页档案头用的、
每次查五个字段，列表页 N 个项目照着调等于给已经 N+1 的页面再加一层。
（此前这里写着「Project 实体没有客户字段、要另立一件事」——**那句是错的**，
客户一直是既有的档案字段，缺的只是列表没去读它。）
- **客户是一等列，常显**；`clientText()` 先读 `profile.client`（律师手填、`source='user'`
  锁定、AI 抽取只写 pending 永不覆盖），**没填过才**回落到推断：① CLIENT 系角色成员
  ② listedCompanyName ③ targetCompanyName ④ `—`。列表视图给推断值加灰字 +「推断」小标，
  免得律师以为那是自己填的（`clientIsInferred()`）。
- **推断值绝不回写档案**：档案字段的语义是「谁说的算」，把猜的混进去会稀释掉那把手填锁。
- 其余四项收在**页头的「详情」开关**后面（`.detail-toggle`，`checkba_project_list_detail`，
  默认关，统一列表沿用同一个开关）。列表视图渲染成主行下面的第二行（`.ptable-detail`，
  因此 `v-for` 挂在外层 `.ptable-item` 上、边框与悬停也上提到那一层，主行只剩高度）；
  **一项没填的案卷整条详情行不渲染**——空行只占地方。
  显示顺序是「事项类型 / 对方 / 立项时间 / 下一步」，不照搬 FIELD_KEYS（那是档案头的排版序）：
  先认这是哪一类活、跟谁打，`nextStep` 常常是一整句话，放末位才不会把前面几项挤没。
- 想再加字段：后端不用动（map 是全量的），前端在 `detailFields()` 里加一行 + 补两条 locale。
**「最近修改」读 `lastActivityAt`，不是 `updatedAt`**：`Project.updatedAt` 只在建项目与改项目名时
写过（`ProjectService` 两处），拿它当修改时间会得到一个恒等于创建日期的假列。本次在后端加了
`ProjectCardDTO.lastActivityAt` = 项目下未删除文件的 `MAX(ProjectFile.updatedAt)`
（`ProjectFileRepository.findLastActivityByProjectIds`，一次 group by，不给已经 N+1 的列表页再加一层），
没有文件时回落到 `Project.updatedAt`。**同时补了一处真正的漏记**：
`FileController.uploadFile` 此前只写字节不动文件行，编辑器自动保存一整天 `ProjectFile.updatedAt`
仍停在建文件那一刻——现在挂在 `uploadComplete` 上回写一次（分片上传只写一次，失败只 warn 不影响上传）。
**新建入口现在有两处**：页头主按钮 `.btn-create-primary`（桌面端 `uni.showActionSheet` 两选一：
打开文件夹 / 新建项目文件夹；浏览器端直接进 newproject），列表下方 `.create-section` 两张卡保留
（零项目新用户的落点）。**`.create-card` 的张数是 app-e2e 断言的**（浏览器降级恰好 1 张），
页头那个是 `<button>` 不是 `.create-card`，不影响计数。
- **项目概览（dev-board#2641 重做）**：一页只答「打开案子，我现在该做什么」。都在 `frontend/src/components/project-home/`：
  - **宿主与分工**：中间 `ProjectNextPane.vue`（+ `project-next-pane.scss`）= 主角 → 其他任务 → 最近文件 → 最近对话；左栏 `ProjectHomePane.vue` = `ProfileHeader`（案件信息）+ `ActivityFeed`（版本 / 后台任务 / 已完成任务合成一条动态）。工作台里中间那块在 `overviewCenter`（命名项目、不分屏、没有任何标签；对话模式还要画布展开）时占原空态的位置，盖在常驻的 `.editors-grid` 上，预热备胎照常 boot；标签快照恢复完（`tabsRestored`）才画。中间是律师的概览主列时 `.tabs-bar` 用 **v-show** 收起（`overviewHidesTabs`；客户、身份未知、主列还没有内容（`ready-change`）时标签栏与「＋」都在）（v-if 会丢掉 `rebindTabsWheel` 挂的滚轮监听），「＋」的能力由页内「新建文档」打开同一个 `TabsPlusMenu`。无项目态与散文件工作区仍是原空态 `.empty-workspace`。`pages/project-home` 薄壳页挂同样两块（宽屏左 280 + 右，窄屏上下排），自己取一次身份、自带 TaskDialog 与 TabsPlusMenu。
  - **规则全在纯函数**：`overviewNext.js`（主角、按钮映射、切 5 行、时间文案、最近文件筛选、动态合并）；全部写入在 `profileWrites.js`（见下「写入」）。换主按钮规则只改 `heroActions`。
  - **取数**：`utils/projectOverviewStore.js` 按项目缓存 profile / conversations / files 摘要 / stats / versions / template，左栏与中间共用，在途复用、3 秒内不重取、`restart` 作废在途旧响应；任务一律走 taskStore。**一次打开只发一次整树请求**：资源管理器在场时，概览经 `setProjectTreeSource`（宿主 `registerOverviewTree`）等它的 `_fileLoadPromise`、直接用 `allFiles`，之后 `awd:files-changed` 由 `syncOverviewFiles` 跟着更新；左栏收起、直链页或它加载失败时才自己取。`allFiles` 已滤掉暂存区文件夹，所以**找不到父目录的文件按隐藏处理**。**绝不调 `/version/status`**，不起轮询。
  - **首帧与两次到达**：`onLoad` 里的 `startOverviewEarly` 在第一次渲染前跑：没有标签可恢复就直接置 `tabsRestored`（不让整页白画一遍），任务与档案同项目信息一拍发出。主列 `ready` 之前整块 `v-show` 隐藏（底色同原空态）；主角与任务列表一起出现，只有轮到「最近的文件」或空项目时才等文件；文件、对话、页脚依次在下面加，不推动上面。缓存里有数据时挂载即完整。
  - **「没有文件」只能来自确实完成的整树加载**：借资源管理器的 `allFiles` 之前必须过 `explorerHasTree`（`_treeLoadedBy === fileLoadRequest`）。它初始就是空数组，窄窗口自动收起左栏会在加载途中卸载它，只看「是不是数组」会把有文件的案子画成空项目。
  - **不许无限空白**：任务 / 档案 / 文件等 `SLOW_MS`（15 秒）没回来先给可重试的错误行，迟到的响应照样接上；用户、项目、成员三样等同样久（`overviewIdentityLate`）或当前用户读失败（`permissionUserFailed`）按客户处理，回前台自动重读当前用户。每次重查用户或成员都重新起算（`armIdentityDeadline`），名单有结论时 `onMembersConcluded` 撤掉。
  - **重新可见时先认人再取数**：不能当场确定是律师的（非桌面本机、非项目主人），`refreshProjectOverview` 只记一笔，等成员名单有结论才取新的——档案接口不拒绝客户，抢先取回来就会画给刚被改成客户的人。直链页 `recheck` 同理。变成客户时任务弹窗一起关。
  - **换身份清缓存**：`utils/auth.js` 的 `onSessionChanged`（登录、换账号、清会话都通知，另一个页签改的经 `storage` 事件带 `otherTab: true` 通知；本来就没会话时清除不通知）清空 `overviewStore`、`taskStore` 与主列的本地状态；回调里不许发请求（401 会再清一次会话）。taskStore 在途的旧响应没法作废，`projectOverviewStore.js` 让它第一次落地不算数：当场抹掉再取一次，日程、文件树与 rail 徽标一起受益。
  - **写入**（`profileWrites.js`，契约见上面后端那段）：直接发，不先查身份、不先重读；有没有被改过、有没有权限由后端在写入那一刻判断。
    - `saveField` 带 `expected` = 打开编辑时**库里**的值（`storedValue`：`source='default'` 按 null）。同一案卷同一字段的写一个接一个（`inLine`，每个 15 秒按失败放行），后一次拿前一次存成的值作 `expected`；不同字段互不等。归一化 `normalizeField` 与后端同跑 `fixtures/project-overview/profile-value-normalize.json`。
    - 结果只看 `state`：`changed`（`reason=PROFILE_CHANGED`，五个字段同一套提示；没带回 `data.field` 才再读一次）、`forbidden`（只认 `reason=FORBIDDEN`：收起编辑，发 `access-refused` 请宿主重新认人；那段字摆在左栏顶上能选中复制，见 `refusedDrafts`）、`expired`（登录过期，字已留好，只要说一声）、其余 `failed`（字放回输入框加提示，失焦不自动重存）。带 `code` 的错误不等于无权。
    - 三种「中间没东西」分开画：读到且为空 → 引导；`GET /profile` 被拒（`reason=FORBIDDEN`，`projectRefused()`：非成员、被移出、项目不在了）→ 中栏左栏各一句「打不开这个项目」，不管左栏开着什么，没有按钮；其余失败 → 错误行加重试，不许说成前两种。后端内部错误也是 HTTP 200 + `code:1`，只能靠 `reason` 分。
    - 请求回来之后说话一律走 `saySaveFailed` 或全局的 `t`，不用 `this.$t`：vue-i18n 在组件卸载时把 `$t` 从组件上删掉，左栏收起后再用会报错，「没存上」就没人说了（测试夹具 `_overview-mount.mjs` 的 `i18nLikeProduct` 照此模拟）。
    - uni 的 `<input>` 不写 `maxlength` 只收 140 字，多的悄悄截掉；字段列宽是 2048。
    - 没存成的字在内存里按「账号 + 案卷 + 字段」留着（`keepDraft` / `takeDraft`），再打开那一格还给他，没动过就离开不算保存。面板不在了就只提示一次。只在内存，刷新、退出应用就没有了。
    - **会话过期不等于换人**：`services/api.js` 收到 4010 先 `clearSession({ expired: true })` 再报错，通知里带过期前的 `userId`。过期时暂存不清、写到一半的也留下并提示；同一个人重新登录后还给他；自己退出（不带 `expired`）、换了另一个人登录就清掉。另一个页签发现过期时在本地存储写 `checkba_session_expired`（只有用户编号），本页签据此同样按过期处理。
    - 暂存带序号：比这一格最近存成的更早的不收，后面还排着保存时不因「内容一样」就清。重读现值这类等待之后要再核对一次会话，换了人就谁的名下都不留。落库回填输入框（`rebase`）只在他没真的改过时做，拼音组合途中不碰输入框。uni 的 `<input>` 在自己的输入框上拦下 `input` / `compositionstart` / `compositionend` 的冒泡（监听要挂捕获段），对外节流、对内防抖各 100 毫秒：回填要等停手 150 毫秒，刚回填时从框里读到的旧字不算。
    - 事件与暂存都带「打开那一格时的项目」（`editingProject`），收到的一方不许再取当前 `projectId`。自己的写入落库后经 `onFieldSaved` 把正开着的那一格的原值换新，否则慢网下会把自己写的当成别人改的。
    - **退出应用**：`profileWrites.js` 登记进退出守卫（`registerQuitSave`，App.vue 的 `flushQuitWorkbenches`）。退出前提交正开着的那一格并等在途写入，最多 1.5 秒；后端答了但没存就拦下这次退出，没有应答就不拦。主进程收到回话才停后端，`desktop/main` 不用改。给别的面板加「写到一半」的输入框，同样登记一处。存的是案件信息就带 `{ profile: true }`，没存上时弹窗据此说案件信息、文档还是两样都有（`projects.quitErrors`）。
    - 案件信息的四个请求都带 `logBody: false`：客户名、下一步原文不进控制台。
    - 完成 / 撤销手填的下一步各一个请求。结果回来才有「撤销」；从不自动重发，用户再点同一句用同一个 `taskUid`。HTTP 404 / 405 = 旧服务器：先读、没变才清空，撤销条写明不会记进动态；401、403、4010 不算。每次都先试新接口。
  - **没读到之后怎么回来**：`loadProjectInfo` 只在 onLoad 发一次，失败后项目名、`canWriteProject`、成员名单都没着落。项目信息或当前用户没读到（`overviewIdentityFailed`）时，别的都读到了也显示错误行：中间主列说，中间是文档时左栏说；此时按客户处理的人不给「选择文件开始工作」，只给错误行。两块面板的「重试」都 emit `retry`，宿主 `onOverviewRetry` 把项目信息、当前用户、成员里没读到的一起补；回前台也补；桌面端再听 `host.backend` 的健康信号（`createLocalServiceRetry`，页面 watch `overviewUnread`），每次恢复只自动试一次，请求还挂着时不算。新加「打开时读一次」的数据，要一并接进这里。
  - **下一步的换行**：主角（三行）与左栏编辑列表（`.profile-next-text`，六行）都是 `pre-line` 加多行省略；任务行仍是一行。
  - **切换器下拉的键盘**：桌面端后面压着编辑器框体，`modalFocusGuard` 会把 Tab 圈进遮罩，而 `.switcher-menu` 是遮罩的兄弟节点；所以下拉开着时由 `trapSwitcherTab` 在 window 捕获段先接住 Tab（同 `AssignmentsPanel.onTab`）。新做「遮罩与内容是兄弟节点」的浮层都要这样，或把内容放进遮罩里。
  - **行内编辑的键盘**：uni input 的 `confirm` 挂在 keyup 上，用回车打开输入框时会被同一次按键立刻提交，所以只认输入框自己的 keydown；与打开时相同（只差首尾空格也算）就不存（系统推算的立项时间不能因为打开看一眼变成用户填写）。
  - **别强制整页布局**：`TransitionGroup` 每次重画都逐行 `getBoundingClientRect`，资源管理器几百行也跟着重排，所以插槽里只读内容不变就不换数组的 `taskRows` / `fileRowList`（`keepRows`）与 `mayEdit`；`FileNameText` 只在 ResizeObserver 回调里读尺寸。整棵文件树先 `toRaw` 再扫、一次响应只扫一遍，摘要 `markRaw`。
  - **宿主接线** `pages/project-overview/projectOverviewPane.js`：身份 `overviewAudience` / `overviewCanEdit` / `overviewUserId`、各组「查看全部」、导入。导入走 `utils/projectImport.js`（同 FileTree 拖入那条 `importDroppedFile` → import-local 链路，左栏收起时也能用）；`App.vue` 的「拖文件夹 = 打开为项目」对 `[data-awd-file-drop]` 让路，能写的案卷里整个主列都带这个属性：已有文件时平时不显示投放区，拖着文件进来整列高亮（`is-dropping`），松手走同一个 `import-files`；文件夹也归它（导入，不是「打开为项目」）；导入进行中拖进来的忽略。只认文件，网页链接不算（`carriesFiles`）。一次几份、只进来一部分时，`projectImport.js` 的提示点名没进来的几份和原因（资源管理器的拖入是另一份提示，没有点名）。同名规则在后端 `importName`：活着的完全同名项**报错、不另加编号也不覆盖**，其余占用才加编号。
  - **给谁看**（`overviewAudience.js`）：客户的首屏中栏只有一行 `.client-quiet`（没有任务、不取任务），他自己打开左栏「项目概览」（`leftPaneKey === 'home'` 且没收起）时中栏才是客户版概览。律师与左栏无关，且**首帧就画、不等身份请求**：桌面本机、本机记着的上次身份（`awd_overview_access`，按登录用户分）、项目主人就是当前用户，都能立刻判断；只有网页版首次进一份不是自己建的案卷时才等，期间什么都不画。读不到成员名单按客户处理（后端正是不给客户名单），直链页读不到自己的角色也一样。重查期间沿用上一次的结论（失败标志有了新结果才改，两块面板各自锁存）。名单被后端拒绝（`isRefusal`：业务 code 或 401/403）就删掉这份案卷的记录，断网、超时不删。**只凭上次的记录**判成律师时（`overviewProvisional`）只提前画任务、文件与按钮；手填的下一步、负责人、对话等这次确认后再补，其中下一步先在列表的最终位置留一个等高空行（`is-reserved`，不带文字、`aria-hidden`），确认后原位换成它、别的行不动；主角该是手填的下一步时整列等确认，左栏也等确认。
  - **权限**：`canEdit` 为假时没有任何写操作，任务行点不开（弹窗里全是写按钮）。客户身份没有主角、没有手填下一步，任务只列标题与日期、点不开，左栏没有动态；不请求文件树、对话、版本与统计，任何地方不出现文件名、负责人与对话标题；任务对象缺 assignee / notes / files 字段不许报错。
  - **任务列表与挑主角同一个次序**：逾期 / 今天 / 明天 → 手填的下一步 → 以后的，每段按截止先后，5 条封顶；「查看全部」就地展开、可收起，不跳日程。手填的下一步会被急事挤出前 5 条时，折叠状态下第 5 行留给它。
  - **同屏不重复**：主角是最近文件时列表不再列它，「添加任务」也只在主角块里；动态里只有没了结的 AI 任务（交办除外）；右侧面板正列着「近期对话」（`overviewHideConversations`：面板开着、停在 AI、会话 id 为空、有对话可列）时主列不列「最近对话」，只由 prop `hideConversations` 控制，它是最后一组，显隐不推动前面。哪一组没画，它的入口（添加任务 / 新建文档）就落到页脚那一行，都不需要时没有页脚。打开着项目时欢迎页从顶栏切换器的 `.switcher-welcome` 进。
  - **当日摘要**（`todayDigest`，每天一次）显示在底部状态栏的 `.status-digest`：全局 toast 的位置正好盖住主角。文案在 `projects.dailyDigest`，不要加回 `calendar` 命名空间（它打进了日历插件包）。
  - **左栏动态的速度**：本机就能确定是律师时（桌面本机、项目主人）`accessReady` 挂载时已为真，`/version/timeline` 与 `/profile` 在同一拍最先发出，时间线一回来就画，不等统计、任务与文件树。身份未知时不发版本请求、不画动态，客户永远不发。
  - **文件名中间省略**：`FileNameText.vue` 量宽度后拼成一整句，别改回两段 flex（省略号后面的空隙会忽宽忽窄）。行的焦点框画在 `.next-row::before` 上，不要用负的 `outline-offset`（圆角会被减成直角）。
  - **RTL 标题分两层**：外层不写 `dir`（随界面靠行首），内层 `dir="auto"`；直接给外层写 `dir=auto` 会把中文标题甩到行尾。
  - **手填下一步点「完成」**：一律记成任务，前端不判断有没有客户成员——后端对客户隐藏由下一步记下的任务。
  - **刷新与写操作重叠**：列表请求在途时有写操作落地，`ProjectNextPane` 用 `written` 盖住旧响应，并在它回来后再强制取一次，取回即清空。`utils/taskStore.js` 不管这件事：它在日历插件包的指纹里（`business-plugin-stamps/calendar.json`），改它要重建插件包并提版本。
  - **防误触**（规则只在 `actionGuard.js`）：① 程序移动焦点时不落在会写数据的按钮上，只放在行的主体、主角标题、编辑入口上；唯一例外是键盘完成后移到「撤销」，它对键盘多等 1.2 秒。② 按钮底下换了东西（列表展开、任务弹窗开合、撤销条出没、主角换人或换了一句、换项目后首帧、刚关掉标签露出来、刚点掉盖在上面的菜单或遮罩）就 `guard.cool()`，600ms 内整个主列的点击都不算。新的写动作一律走 `beginWrite()`；会弹出「回车就保存」的东西之前先 `shieldEnter()`。
  - **误触矩阵** `tests/project-home/overview-slip-*.test.mjs`（夹具 `_slip-matrix.mjs`）：全部写入口 × 连按、按住、双击、键鼠交替 × 网络（快慢、失败、登录过期（4010：照真实次序先清会话再报错、去登录页，由同一个人重新登录后再看结果）、回包丢失、超时后才落地、旧服务器、被别人改过、无权）× 两个真宿主 × 面板卸载与离开页面的时刻。假后端的写接口在 `_profile-server.mjs`。给这一页加写入口时加一行 `table(...)`。字去了哪里（过期、换人、换项目、慢网、无权、马上离开）在 `overview-save-review.test.mjs`。
  - **撤销条与焦点**：指针停在上面或焦点在里面时 6 秒不走；键盘完成后焦点到「撤销」，撤销条没了回到原来那一行的主体，行不在就到主角标题。列表行有离场动画，判断行没了看列表数据，不看 `isConnected`。
  - **e2e 锚点**：`.project-home-pane` / `.profile-header`（`.profile-edit-btn` / `.profile-done-btn` / `.profile-field-input`）/ `.activity-feed` / `.project-next-pane`（`.next-hero` / `.next-open` / `.next-complete` / `.next-undo` / `.next-task-row` / `.next-file-row` / `.next-conversation-row` / `.next-drop` / `.next-footer`）；薄壳页 `.page-project-home` / `.btn-workbench` / `.btn-project-list`，项目列表页 `.page-project-list`。没有内容的组整组不渲染，别拿 `.activity-feed` 当「页面起来了」的判据。改名要同步 `frontend/tests/app-e2e/run.mjs` 与 `tests/marketing-screenshots/run.mjs`。
  - 单测：`overview-next` / `project-next-pane`（jsdom 挂真组件真 store，只假网络，夹具 `_overview-mount.mjs`）/ `project-overview-host`。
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

## 已知地雷

- admin 页有「数据统计」分区（nav key `telemetry`）：匿名使用统计两开关 + 本地统计页，
  API 见 api.js 的 getTelemetrySettings/updateTelemetrySettings/getTelemetrySummary。
  页面路由埋点在 App.vue onLaunch 的 uni.addInterceptor（唯一收口，别在 50 处调用点逐个埋）；
  面板切换埋点在 panelSwitching.js 的 toggleLeftPane（区分 staging/收展/切换三分支）。
- sed 子串替换改类名会误伤（king-*→awd-* 迁移教训，PR#171）。
- **`parent_id` 的 `0` 与 `NULL` 在前后端不是一回事，归一只有服务层一个出处**
  （dev-board#457）。前端 `utils/fileTreeBuild.js` 的 `normalizeParentId` 把
  `null/undefined/0` 一律当「根」画；后端的同名查重却是
  `(:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId)`——`0` 与 `NULL`
  是两个不同的父节点，根下同名的那个不算冲突。Agent 的 `create_folder` 把「放根目录」
  写成 `parentFolderId=0`（LLM 的惯用写法）就会落一批 `parent_id=0` 的孤儿行：
  资源管理器顶部看着多出一个「空的」重复文件夹，刷新重启都在（孤儿那条的物理路径在
  缺失的父节点处断链、正好落回根，目录确实存在，本地对账的删除同步就判它「还在」，
  永不清理），而没能落到磁盘的那几个孤儿会在几十秒后被同一次对账静默软删除。
  归一与校验现在只有 `ProjectFileService.resolveParentId` 一处（`createFolder` /
  `createFile` / `move` 三个入口首行调用，`0`/`null` → 根，其余必须是本项目里一个活着的
  文件夹）；`ProjectFileController.checkParentFolder` 只是 HTTP 路径上更早的一道，
  AI 工具、插件宿主、内部落盘服务都不经过它。**新写「读了 parentId 再自己查同级」的
  代码，先过一遍 `resolveParentId`**（`LitigationVisualTools.createFolderTolerant`
  就是这么栽的：不归一的话兜底查同级永远查空，本该复用同名文件夹变成硬报错）。
  存量脏行由启动期对账 `service/maintenance/OrphanParentReconciler` 一次性修复
  （归位 / 并进根下同名文件夹 / 去掉指向同一份字节的重复行，只动数据库不碰磁盘）。
- **回收站只收应用内亲手删的东西（v0.49.0 BUG-02/03）**：本地文件夹项目对账
  （`LocalProjectService.reconcileProject`）发现「行在库、盘上没了」走
  `ProjectFileService.forgetVanished`——连子孙（含其中回收站行）直接出索引、不碰磁盘、照发版本信号，
  **不再**软删进回收站（此前 Finder 一次删 100 个文件，回收站多 100 条还原不了的幽灵）。
  彻底删除对「记录已不在」幂等成功：`permDelete` 服务层与控制器 `/{fileId}/permanent` 都先查
  `findFile`，不存在直接回 `code:0`。前端批量彻底删除先用 `fileTreeRecycle.collapseToTopmostSelected`
  折叠掉被勾选祖先覆盖的子孙，删完从服务端重拉回收站。别再写「按 HTTP 404 判已不存在」——
  全站 HTTP 恒 200，那个分支永远不会走到。
- **回收站标题计数 = 可见行数（dev-board#1019）**：回收站视图的 `displayFiles` 走
  `fileTreeRecycle.computeDisplayFiles`，**不套**文件视图的系统文件夹名 / 暂存区 id 两道过滤——
  标题按 `recycleBin.length` 计数，藏掉的行就是「回收站 (2)、列表空」、用户删不掉的幽灵。
  后端 `getRecycleBinFiles` 不列根级 `__staging_area__` 空壳（`isRootStagingFolder` 且
  `countByParentId==0`，v0.49.0 前对账攒下的，一个项目几十个）；装着文件的缓存区照常列出，
  前端 `displayName` 显示成「文件暂存区」。彻底删除根级缓存区**不删目录**（与活着的缓存区同一个
  物理目录），子文件按各自 `filePath` 删。护栏 `ProjectFileServiceRecycleBinGhostTest`、
  `tests/project-home/file-tree-recycle.test.mjs`。
- **彻底删除不碰被活着的同名行占用的物理路径（dev-board#1020）**：软删除不动磁盘，
  `createFolder` 的同名查重只看活着的行（`createFile(FAIL)` 遇到名字只被旧内容占着时加编号，见 `NewFileHeldPlaceTest`），于是「删 A → 再建 A」后回收站里的旧 A
  与新 A 是同一个目录，两边同名子文件的 `filePath` 逐字相同。`purgeRecursive` 删磁盘前过
  `physicalPathUsedByOtherRow`：文件看有无别的登记指着同一个磁盘文件，文件夹看有无别的文件夹算出同一目录、
  或别的登记的文件放在这个目录里；路径不分大小写、不分 Unicode 写法比较（`foldPath`，与系统语言无关，不用 SQL 的 LOWER），再用 `StorageService.isSameFile` 向磁盘核对；一次彻底删除只取一遍登记（`otherRows`）。
  回收站里的登记也算占用，这次一起删掉的不算。占用就只删行不删磁盘（本地存储的目录删除本身不递归，新 A 里不同名的文件原本就撞不上；
  撞上的是同名子文件被删字节、空的新 A 目录被删后对账把它判成已删除）。护栏 `ProjectFileServicePurgeSameNameTest`、`ProjectFileNameCaseTest`。
- **文件名只差大小写**（Mac / Windows 的磁盘不分大小写）：改名与移动走 `StorageService.move` 一步完成，
  不拆成「写新、删旧」；磁盘改名失败整笔不改，事务回滚时搬回原名（`onRollback`，后登记的先撤销）。
  本机导入（`importLocalPath`，含文件夹）只有活着的完全同名项报错，其余位置被占的情形（只差大小写或 Unicode 写法、
  回收站里的、磁盘上没登记的）一律加序号另存，前端用 `editor.copySavedPlain` 说清实际名字。判断「目录名变没变」要比字符串：
  Windows 的 `Path.equals` 不分大小写。`ConflictPolicy.RENAME` 的查重在登记层面同样不分大小写。
  上传、新建文件、移动、改名、复制、解压先按精确名字查重（那条查询不动），再由 `diskNameUsedByLiveRow` 向磁盘问一句：
  那个位置已有文件（夹）、而且另一条活着的登记指着同一个，就按各自的同名规矩办（报错或加序号），不替换。
  只被回收站里的登记或没登记的文件占着的情形不在这里管。对账（`LocalProjectService`）自己成批建行，不走这些入口。
  护栏 `ProjectFileNameCaseTest`（自己探测所在的盘；`desktop-build.yml` 在 Windows 与 macOS 上也跑它）。
  版本退回 / 切线也不再把活着的缓存区软删进回收站（#1021，见 version-control.md）。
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

## 左栏统一标准（2026-09-15，dev-board#648/#651）

标准与脱敏路径见 `docs/dev-notes/sidebar-ui-standard.md`。项目概览在窄栏使用扁平字段/统计行；脱敏主路径为选文件→核查预览→生成副本，补充词/识别规则折叠，密码在预览后出现。录音保留异步进度/安装入口，统一主题与错误状态。动态尽调 CSS 在独立仓库 PR#2，详见 `docs/dev-notes/addon-sidebar-alignment.md`，未签名发布不能当作客户端已更新。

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
面板侧契约细节见 `.claude/agents/plugin-system.md`。

### 工作台底栏手机收件（dev-board#1171）

`MobileReceiveStatus` 位于底栏 spacer 之前，桌面态常驻（含无项目态），点击展开本机收件详情；不依赖左栏面板或当前项目。设备完整 ID 与当前项目编号/本地路径用于和手机核对同名项目；列表为全设备最近 100 件本次运行记录。新收到且保存完成的当前项目资料抛 `received`，工作台直接调用已挂载的 `fileTree.loadFiles()` 刷新目录（dev-board#1437）。不能接到 `onVersionReloadFiles([])`：它只重载指定的已打开文档，空编号数组会直接返回。树未挂载时跳过，重新挂载会拉取最新目录；不重载正在编辑的文档。后端定时取件、状态生命周期和验证边界见 mobile-sync.md 的 #1171 节。回归除 `tests/media/mobile-receive.test.mjs` 的事件绑定外，`tests/mobile-receive/ui.mjs` 必须验证保存后目录自动出现、展开日期文件夹能看到照片；只验证收件提示不代表资源管理器已刷新。

## PDF 路由（2026-10-10，dev-board#1178）

`isEditorOpenableFile` 必须在 `wpsFileId` 兼容兜底之前明确排除 PDF；FileTree 会为导入文件合成这个旧字段，不能据此把 PDF 送进 Writer。PDF 继续走 FilePreview 的 Chromium iframe，不改导出字节。回归 `project-home/pdf-editor-routing.test.mjs` 包括有/无旧ID及大写扩展名。

## 账户统一项目目录（dev-board#1188，2026-10-11）

桌面左栏 `ProjectListPane` 在本机项目视图旁挂 `AccountProjectCatalog`，通过本机代理读取账户云目录。
同一个项目只有一个 projectUid，可从此处查看云附件与其他设备文件，包括已有本地副本的项目。
目标本机项目必须明确选择；云文件直接取回，桌面文件先报价确认，再持久化 requestId 后 PULL；
读取各来源失败保留已成功加载部分并说明原因。账户scope守卫、落盘/ACK顺序见 mobile-sync.md。

## 账户项目入口与等待（dev-board#1195/#1199）

`AccountProjectCatalog` 的 `localProjectId` 由本地后端按本设备 deviceId、项目 key 和项目所有者核对，只以此判断本机项目，禁止按名称合并。本机项目点击 emit `open-project`，`ProjectListPane.goToProject` 走注入的 `leaveWorkbench`（保留 flushDirtyEditors）并带 `pane=files`。当前项目点击只 emit `activate-current-project` 打开文件面板，不能重建工作台丢编辑器状态；客户角色仍走 dd-files。

本机项目若存在其他文件来源，显示独立兄弟按钮“其他位置”，调用 openLocations 查看云附件及其他设备，不与主按钮嵌套。远程项目就地展开文件清单，不阻塞其他项目按钮。目录加载、LIST 等待和单文件导入各自有状态。项目选择/关闭递增 generation，LIST 每次 await 后及轮询前后核对；请求固定 accountScope，不再从可能已切换的 selected 动态取值。关闭仅停止 UI 等待，不冒称撤销已发往设备的服务端任务。云端快照文件可在其他设备 LIST 等待时按需获取，仍沿用目标本机项目、报价确认、幂等下载及 ACK 既有链路。

律师可见状态改为“这台电脑·可直接打开 / 可获取·设备名 / 需打开电脑·设备名 / 云端文件”；长设备名省略，title 保留完整操作说明，不直接显示 deviceId。只有服务端确定的本机映射才能使用本机入口。

## 项目页面密度（dev-board#1196）

项目侧栏统一紧凑列表，移除双视图与旧偏好读取。圆角/主字号/间距消费全局 token；窄于 360px 隐藏固定宽日期列，保留搜索和日期排序。Catalog 为边界分隔的整行按钮，不再是大圆角卡片包小卡片；项目概览 Profile/Stats 保留容器查询，主信息使用 body13，减少块间留白而非缩字。

验证：项目入口行为回归、脏编辑器保护、迟到响应与本机来源核验通过；主任务用QA账号真实H5工作台验证点击进入pane=files并显示测试文件，用独立真实组件合成夹具验证220/260px入口和其他位置。正式桌面发布不包含在本次源码修复交付中。

## 顶部项目名称原位编辑（dev-board#1204）

名称点击进入原位输入，Enter/confirm保存、Esc取消；小箭头独立打开项目切换菜单，不再放重命名菜单项。按ProjectController所有者规则显示入口，CLIENT不编辑。uni会把button编译为uni-button，必须显式role/tabindex与Enter/Space处理，不能仅靠HTML标签假定键盘可用。草稿从input/confirm实时值取，防IME、重复请求和confirm后blur；失败保留草稿，迟到结果不覆盖已切换的项目。主任务用独立QA项目实际验证修改、取消及恢复原名。


## 独立文件工作区（dev-board#1212）

系统打开方式与文件菜单共用 `utils/ideOpen.js` / `localOpenCoordinator.js`，单文件调用 `POST /api/projects/open-local-file {path}`；返回隐藏的每用户 `projectType=LOOSE_FILES` 工作区和 `file`。单文件不再切父目录项目；不同目录的文件进入同一工作区标签，重复打开聚焦已有标签。`hasProject` 保留编辑/AI上下文，`hasNamedProject` 控制项目管理入口；内部工作区不进最近项目/项目列表，不初始化暂存区、协作、版本和成员面板。

工作台 mounted + restoreTabSnapshot 完成后注册打开接收器；只在 unload/销毁注销，不能在最小化的 onHide 注销。切工作区先等 `leaveWorkbench` 保存和导航回执，失败留原页；目标就绪超时从导航完成后计算，不把旧文档保存时间算进去。

后端 `LocalProjectService.openLocalFile` 只登记明确选中的真实文件，`ProjectFile.externalPath` 不出 JSON。`ProjectStorageResolver` 按精确 key 映射外部文件，不授予父目录/兄弟文件访问；原文件保存先完整写同目录临时文件再替换，缺失或符号链接重绑失败，不重建原件。独立文件不启用 Git 项目版本，也不参与自动手机目录/备份；结构改动（删除/移动/改名）由 Finder/资源管理器处理。后端回归 `LooseFileWorkspaceTest`，前端 `loose-files-workspace.test.mjs`、`local-open-coordinator.test.mjs`。

## 资源管理器右键转 PDF 与多选合并为 PDF（dev-board#1291，2026-10-15）

- 前端 `FileTree.vue` 与 `utils/fileTreePdfActions.js`：单选可转 PDF 文件（`doc/docx/ppt/pptx/xls/xlsx` 及图片）右键菜单显示「转为 PDF」；多选（含已有 `pdf`）2 个及以上文件时右键菜单显示「合并为 PDF」。
- 后端 `ProjectFileController`（`POST /api/projects/{projectId}/files/{fileId}/convert-pdf`、`POST /api/projects/{projectId}/files/batch/merge-pdf`）与 `ProjectFilePdfService`：Office 文档优先调本机 LibreOffice，不可用时走内置 POI + PDFBox 中文字体渲染兜底，在原目录生成同名（自动递增序号）PDF 并刷新文件树。回归：`ProjectFilePdfServiceTest`、`fileTreePdfActions.test.mjs`。

## 资源管理器右键：打印 / 移动到… / 压缩为 ZIP / 解压到此处（2026-11-10）

- 判定在 `frontend/src/utils/fileTreeExtraActions.js`：「打印…」单选、扩展名同可合并 PDF 集合（PDF/Office/图片）；「解压到此处」单选 zip/7z/rar 且非只读；「移动到…」「压缩为 ZIP」单选多选都给（文件夹连子孙勾着时只算文件夹，同 `contextTargetItems`）；回收站一律不给。
- 打印：`GET /api/projects/{p}/files/{id}/print-pdf`（只读权限、`@CloudMeteredDownload`、不落新文件，`ProjectFilePdfService.renderPrintablePdf`）→ `printPdfBlob` 把 Blob 放进隐藏 iframe 调 `contentWindow.print()`，走 Chromium 内置 PDF 引擎。
- 移动到…：复用批量选择的「选择文件夹」弹窗；对象存在 `contextActionIds`，`executeBatchAction` 优先用它、用完清空，`openBatchAction` 也会清，避免和勾选串味。
- 压缩：`POST /api/projects/{p}/files/batch/zip`（写权限）→ `ProjectFileService.compressToZip`，先写临时文件再流进存储，条目数/总量沿用解压护栏（5000 条、1GB）；同一 zip 内重名条目加「 (2)」。解压复用既有 `archive/extract`。
- 回归：`ProjectFileServiceArchiveTest`（compressToZip*）、`frontend/tests/project-home/file-tree-extra-menu.test.mjs`。
- 菜单版式：六个 `.context-menu-group`（AI/内容 → 编辑 → 事项与权限 → 输出与转换 → 位置与历史+其他 → 删除），分隔线只画在非空组之间（`:empty` 隐藏全被 v-if 掉的组，依赖 Vue 把空白文本节点压掉）；行高 32、4px 内边距、accent 悬停，同 `ExplorerCreateMenu`。打开后 `clampContextMenu` 把菜单挪回视口。
- 子菜单「识别文字（OCR）」「其他」悬停展开为侧边浮层（`ctxSub` + `.context-menu-flyout`，放不下翻到左侧），离开触发行走 `utils/menuAim.js` 的斜移宽限。「其他」里放「复制路径」（桌面、仅文件，走 `/local-path`）与「复制相对路径」（父链拼项目内路径）。刻意不做「下载」「用其他应用打开」（本地应用，访达里就有）。
- 现有测试按「`<view v-if=` 紧挨 `$t('key')`」在模板里找菜单项（BUG-73），菜单项保持模板逐行写法，不要改成数据驱动渲染。

## 资源管理器与暂存区文件向外拖拽（dev-board#1288）

`FileTree` 与 `FileStagingArea` 支持将文件直接拖到软件窗口外部（如微信聊天、Finder/资源管理器）。微信等外部桌面应用只认 OS 级文件拖拽（macOS `NSFilenamesPboardType` / Windows `CF_HDROP`），不认 Chromium HTML5 `dataTransfer`。

- 桌面主进程 `desktop/main/file-service.js` 注册 `fs:startDrag`（`ipcMain.on` + `ipcMain.handle`），校验路径为已存在的本地文件后调 `event.sender.startDrag({ files, icon })`（内置非空 32×32 PNG `nativeImage` 图标），preload 暴露 `host.fs.startDrag(path)`，用 `ipcRenderer.invoke` 返回实际启动结果（只表示已调用原生 API，不表示用户已经松手）。
- 前端 `utils/fileLocalDrag.js` 在行悬停/按下时通过 `prefetchLocalFilePath(file)` 调 `/files/{id}/local-path` 预取并缓存本地绝对路径（`file.localPath` 已有时直接复用），`dragstart` 同步解析路径并在写入应用内 `dataTransfer` 后调 `startExternalFileDrag`。
- `webContents.startDrag` 会向 `dataTransfer.types` 注入 `'Files'`、将 `effectAllowed` 锁为 `'copy'`，且拖到软件外松手时可能吞掉 DOM `dragend`：① `isExternalFileDrag(dt)` 在 `document.__checkbaDraggedFile` 存在时返回 `false`，避免应用内文件树把自己拖出的文件误判为外部上传；② 内部树移动/暂存区拖回/编辑器建链统一走 `compatibleDropEffect(dt, preferred)`，当 `effectAllowed === 'copy'` 时返回 `'copy'` 防止目标区拒绝落点；③ `installExternalDragCleanup` 监听窗口级 `mousemove (buttons === 0)` / `mousedown` / `dragend` / `drop`，兜底清理 `document.__checkbaDraggedFile` 与拖拽残留态。
- 回归：`desktop/tests/file-drag.test.js`、`frontend/tests/project-home/file-tree-external-drop.test.mjs`。


## 嵌套文件夹打开（dev-board#1305）

`LocalProjectService.openLocalFolder` 在新项目与已有同账号项目有父子目录关系时，先抛 `NestedFolderConfirmationRequired`；`ProjectController` 返回 `code:0`、`data.requiresNestedConfirmation` 与 `overlappingProjectNames`，此时没有创建目录、项目或导入文件。共用入口 `ideOpen.launchProject` 展示「继续打开 / 取消」，确认后带 `allowNested:true` 重试同一路径，创建/打开所选目录的独立项目。已登记的相同目录照常复用，不重复提示；精确查询与列表查询之间并发登记的同一路径也须排除出嵌套判断，复用权限仍由锁内 `resolveProject` 校验（dev-board#1466，确定性 H2 时序回归覆盖所有者、授权协作者与无权限账号）；跨账号重叠仍拒绝且不泄漏项目名；案件库 clone 的非空与嵌套限制未放开。

父子项目引用同一批真实文件，编辑、删除、退回版本彼此可见；数据库文件行和根 `.awd` 清单分别属于各项目。版本层排除子目录 `.awd` 并保护旧历史，详见 version-control.md。验证覆盖取消不落盘、两个方向、重开幂等、各项目独立索引与对账、前端系统打开/新建/菜单共用流程。

## 资源管理器基本键盘操作与多选外拖（dev-board#1306/#1307/#1308）

`FileTree.handleKeyDown` 只在当前树获得焦点且不在输入/对话框/菜单中处理按键。上下按 `displayFiles` 选择，不调用 `handleItemClick` 打开文件或改变复选框；左右展开/收起文件夹和进入子项/回到父项。超过每目录 100 项渲染窗口时先补 `revealCounts` 再滚动。Delete 与 Mac Backspace（含 Cmd+Delete）复用原删除确认和回收站逻辑；Enter 仅单选时重命名；重命名 Enter 提交原生输入值，Esc 取消，IME 组合期不提交。焦点用本实例 `$el`，不可全局找第一棵树；行 click 后补焦点以覆盖浏览器 mousedown 默认行为。uni-h5 Input 的 Enter keyup 会触发 confirm 并 blur，所以重命名显式 `confirm-hold`、忽略 keyup confirm，仅 keydown 提交，避免打开重命名的同一次 Enter 立即把输入框关闭。

外拖以 `externalDragItems` 取当前有效选区：起拖项在选区则传整组，否则只传起拖项。`fileLocalDrag` 整组解析/去重，不允许漏掉缺路径的一项后部分拖出。preload `fs.startDrag` 接受字符串或字符串数组，主进程校验所有路径后以 `webContents.startDrag({files,icon})` 交给系统。文件夹混选或路径不可用提示失败；不自动发送微信消息。

原生拖拽开始前登记清理，全部路径解析成功后，必须在同步 `dragstart` 内先对捕获的原生事件 `preventDefault()`，再调用 `fs.startDrag`；否则浏览器默认拖拽和系统拖拽同时启动，可能令宿主吞掉点击，清除 Vue 蒙层也不能修复（#1307 复测追修）。文件树与暂存区都传 `nativeEv`，保留全局文件身份供原生内部 drop 消费。非桌面、文件夹和路径解析失败不取消 HTML 拖拽；取消默认后原生启动失败则清理并提示，不能再宣称恢复了已经取消的 HTML 会话。两个组件均消费异步启动结果，成功回执不提前清理。

**左键已抬起就不开原生会话（dev-board#916）**：极小距离误拖时 dragstart 只需移动几像素，用户随即松手；startDrag 经一次 IPC 才到主进程，到那时左键已抬起，macOS 照样开会话、等一个永远不来的 mouseUp——拖拽徽标卡在光标上、吞掉所有点击，直到按 Esc。主进程 `file-service.trackPointerButtons` 在每个 webContents（`web-contents-created` + 启动时已有的）上听 `input-event` 的左键 mouseDown/mouseUp（鼠标事件先进主进程，IPC 到达时一定已见过那次抬起；Electron 45 实测会报），`startFileDrag` 与权限引导的 `startAppBundleDrag` 见「本次按下后已抬起」即回 `{ok:false, reason:'released'}` 不开会话；一次按键都没见过（未知）不拦。渲染层对 `released` 与 `unsupported` 一样不弹「拖出失败」，照常清理。回归 `desktop/tests/file-drag.test.js`、`tests/permissions-service.test.js`、`frontend/tests/project-home/external-drag-released.test.mjs`。

除 DOM dragend/drop 外，宿主回焦、松开鼠标/pointer、Esc 也撤销拖拽状态并发 `file-drag-end`，解除编辑器 `evidenceDropArmed` 透明层。暂存区即使全局身份已被消费者清空也必须广播结束；新拖拽替换旧清理器时将旧闭包标为完成，防止旧 IPC 迟到失败清掉新会话。不要在 blur 时立即清理，鼠标可能仍按住跨窗拖动；焦点监听只处理窗口本身，不能把内部控件 focus 当拖拽结束。

回归：`file-tree-keyboard.test.mjs`、`file-tree-external-drop.test.mjs`、`staging-drop-external-files.test.mjs`、桌面 `file-drag.test.js`。2026-10-19 隔离 Electron 30.5.1 原生鼠标对照：无取消默认时拖后宿主按钮不响应，取消默认后按钮响应；该最小窗口未完成真实文件接收，不能代表完整工作台/微信端到端通过。微信接收端与正式安装版本需要分别验收，不把原生 API 桩和浏览器合成环境称为真实微信投放。

## 业务侧栏真实插件迁移（#1340，待发版）

8个业务包为search/voice/desensitize/litigation-visual/calendar/favorites/clipboard/insight；tmeet由已有tencent-meeting包承接。布局从manifest contributes.views解析，动态PluginPane承载sidebar/workspace，global无项目可开，project受项目/CLIENT门控。源在frontend/plugin-app，构建npm run build:plugins；npm run build:h5先构建8包。业务服务桥分pluginBusinessServices/pluginCollectionServices/pluginVoiceServices/pluginInsightServices，账号与本机设备仍在宿主。日历深链转插件workspace视图，保留task/file/focus过滤。核心保留home/files/dev/market/version/staging/members及受限CLIENT dd-files；projects入口于#1582迁到欢迎目录，详见PLUGIN_SPEC §17盘点。验证除了单元测试还需真实Uni+opaque sandbox：ES模块静态资产需要仅plugin-web路由ACAO:*；不增加allow-same-origin或unsafe-eval。


## 插件与客户协作导航的层级（dev-board#1493/#1494）

通用 `PluginWorkspaceSummary` 以一行工作区导航显示 `workspaceTabState`（当前显示/已打开/打开），简介默认折叠，业务阶段与 AI 动作保留为轻量行。客户协作使用相同导航方式，左栏和中栏名称一致；不再重复大介绍卡与“打开工作区”按钮。状态读取真实左右窗格，定位隐藏右分屏中的已有插件时恢复 splitMode；不创建重复实例，不令普通切标签自动切左栏。回归 `plugin-workspace-tabs` / `dd-client-i18n`。

消息会话与项目沟通插件把上下文、过程状态、附件、输入和发送包在同一输入表面，内部不重复加框；保留云端处理范围与原有发送、附件和重试逻辑。项目沟通实测须使用真实 SDK/opaque iframe，见 `official-plugins/project-im/tests/agent-browser-sandbox.mjs`。全局消息页及入口重整由 #1490 / PR #1223 承接，勿回退它的布局。

## 文件标签浏览（dev-board#1446）

主资源管理器给 FileTree 传 `enable-tag-view`，显示下方标签分组；选择器等复用方默认关闭。
标签视图跨折叠目录列出已标记文件，显示原父目录，多选标签 AND，不改文件实际位置和文件夹展开状态。
资源管理器共用 `TagFilter.vue` 的 `sidebar` 形态（dev-board#1491）：取消顶部“文件夹／标签”切换，在文件列表下方显示可折叠的“标签”分组，圆点+名称；超过 8 项才出现名称过滤。点击标签进入跨目录筛选，清空/返回文件夹恢复目录，`showAllTaggedFiles` 单独处理“空 ids + 标签视图”的全部已标记文件。折叠保留所选条件，回收站和其他嵌入文件树不显示此入口；搜索沿用默认形态，契约见 utility-tools.md。
过滤改变时清空选择；后台刷新移除命中项时清除隐藏选择，并关闭含失效目标的右键菜单。
`fileOpenTabs.syncFileTreeSelectionWithActiveTab` 不能重新选中筛选外文件；批量操作取当前可见选择。
标签列表按一个根窗口分页，键盘跨第 100 项必须同步扩展根窗口，不再按文件原父目录计数。
右键加减标签同步 allFiles、当前列表与快照并发 `awd:files-changed`；项目标签管理关闭后重载文件及弹窗目标，
后续加减标签以最新文件数据为准，防止已删除标签被旧弹窗重新带回。项目切换/卸载丢弃迟到的标签加载。
回归 `file-tree-tag-filter` / `file-tab-focus`；`file-tag-filter-ui.mjs` 在真实 Uni H5 配合合成 API
验证右键变更、鼠标/键盘、220/260/420px 与双主题，尚非正式 Electron 安装包验收。

## Finder 式图片快览（dev-board#1359，2026-10-19）

图片单击只选中；已有普通图片预览标签时单击/上下键安全替换当前图片，不增加标签、不覆盖编辑文档。
空格打开 `QuickLookDialog`，上下键沿树的可见文件切换，空格/Esc关闭并恢复树焦点；双击打开正式标签。
其他文档原单击打开习惯保留。FileTree 新事件 `file-navigate` / `quick-look` / `file-open` 接至
`fileOpenTabs` 方法组；双击在真实DOM根委托，避免uni的事件包装。输入框、重命名、回收站和选择模式有守卫。
弹窗复用 FilePreview、独立 overlay holder，`quick-look-open` 只以 visibility 隐藏后台 pane-content 原生画布；
不能隐藏弹窗自己的预览。所有蒙层 no-drag；卸载按 holder 释放，不清其他弹窗的状态。
回归 `file-tree-keyboard` / `file-tab-focus`；`finder-preview-ui.mjs` 使用真实工作台
与合成API验证原生键鼠、首次单击不建标签、双击标签、上下联动、关闭焦点及overlay模块实际状态。

## 桌面重开恢复入口（dev-board#1356）

`restartRecovery.js` 只在桌面冷启动且没有外部打开意图时自动接续一个安全检查点；先导航原项目，等待项目资料/标签快照，再打开原会话和文件。Office 文件必须由相同 fileId 的 LOWA 实例与 executor 报 ready，预览或加载失败不算就绪。其余待恢复任务保留提示条供选择，不轮流切换用户编辑器。用户导航、指针/键盘操作、账户变化和外部打开取消迟到恢复。

`App.vue` 的宿主退出回调先取消启动恢复，经 `desktopQuitGuard.js` 等后端安全暂停，再对所有已注册工作台执行 `flushDirtyEditors` 与标签快照。保存失败或退出取消恢复原任务；恢复条件已变时保留检查点并明确提示。成功 ACK 后保持输入遮罩直到主进程隐藏窗口，只有主进程确认取消才解除退出屏障。正常退出契约与安装边界见 ref/ai-chat/conversations-and-runs.md / eng-infra.md。回归为 desktop-quit(-app)、restart-recovery、restart-resume；合成行为测试不代替正式安装包与真实 LOWA 跨升级验收。


## 多选移动与磁盘状态刷新（dev-board#1381/#1383）

`FileTree.handleDragStart` 固定完整选区；内部节点/根目录落点的多选使用 `batchMoveFiles`，文件夹及其选中子孙折叠为最上层，禁止整组移入选中文件夹或后代，同父条目不重复搬动。原地判定按文件 id，不能比较可能已被后台刷新重排的行下标。旧移动请求不得清除新拖拽的选区/状态（`dragSequence`）。

文件树刷新按请求序号只接收最新响应，刷新开始与完成均失效原生拖出路径缓存；`fileLocalDrag` 的预取回填/清理须核对 Promise 身份，避免旧路径在清除后被迟到响应重新写回。宿主 `not-found` 回执仅失效本次仍匹配的缓存路径。不能靠一分钟 TTL 等待恢复。

桌面文件树挂载时经 `services/api.subscribeLocalProjectFileChanges` 订阅本机项目 `/api/projects/{id}/files/changes`。`ready` 补读，`files_changed` 在 watcher 对账返回后重读，心跳不拉树；切项目/卸载清理旧订阅，旧项目事件不刷新当前树。后端只在 local-mode、项目有 localRoot、具备读取权限且非客户端成员时开放；长连接排除 OSIV，发送前再次校验权限。具体流契约见 version-control.md。

单文件同目录排序最终会走 `ProjectFileService.movePhysicalFile`，旧新路径相同时必须直接返回，保留排序元数据更新；否则“复制再删除”会删除自身。回归必须使用真实 `LocalFileStorageService` 与临时文件核对字节，存储 mock 无法发现该问题。

验证：`npm --prefix frontend run test:project-home`、`ProjectFileMovePhysicalTest`、`LocalRootWatchNotificationTest`、`LocalProjectFileChangeControllerTest`、`LocalProjectFileChangeOsivTest`。浏览器组件夹具不等于正式 Electron/Finder 原生拖放验收。

## macOS 权限引导与微信沙盒拖入（dev-board#1433，2026-10-22）

- **微信拖入根因与双通道兜底**：macOS 微信（`WeChat.app`）聊天中的文件位于 App Sandbox 容器 `~/Library/Containers/com.tencent.xinWeChat/Data/...`（及 `Group Containers`），受 macOS TCC `kTCCServiceSystemPolicyAllFiles`（完全磁盘访问权限）保护，未授权时直接返回 `EPERM` 且系统不自动弹窗。`frontend/src/utils/fileTreeExternalDrop.js` 对命中 `/Library/(Group )?Containers/` 的路径在同步 `drop` 事件内预读 `File.arrayBuffer()` 字节流；当后端 `import-local` 因 TCC 失败时自动回退到 `stageDroppedFile` 上传字节；若字节流与直接路径均被 TCC 拒绝，抛出 `dropCode = 'importDropPermissionDenied'` 并触发全局事件 `awd:open-permission-onboarding`（`focus: 'fullDiskAccess', reason: 'wechat-drop'`）。后端 `ProjectFileService.throwIfSourceAccessDenied` 将 `AccessDeniedException` / `Operation not permitted` 转为明确提示开启「完全磁盘访问权限」的异常，同时对真实缺失文件保留原错误。
- **Codex 式首启权限排查与拖拽授权浮窗**：桌面主进程 `desktop/main/permissions-service.js` 提供 `fullDiskAccess`（探测 `/Library/Preferences/com.apple.TimeMachine.plist` 与微信容器可读性）、`screenRecording`、`microphone`、`accessibility` 四项状态检测，打开对应 `x-apple.systempreferences:com.apple.preference.security?Privacy_*` 页，并通过 JXA `CGWindowListCopyWindowInfo` 追踪系统设置窗口位置，在旁侧贴靠置顶无边框拖拽引导浮窗（`showHelperWindow` + `desktop/preload/permission-helper-preload.js`），支持通过 `webContents.startDrag({ file: appBundlePath, icon })` 将 `AI WorkDeck.app` 直接拖入系统设置列表，后台 800ms 轮询授权成功后自动收起浮窗并广播 `checkba:permissions-updated`。
- **前端全局引导与设置页入口**：`App.vue` 挂载独立根实例 `mountPermissionOnboarding()`（`PermissionOnboardingModal.vue` + `utils/permissionOnboarding.js`），macOS 桌面端首次启动存在未授权推荐项时自动弹出（推荐项＝完全磁盘访问、麦克风；屏幕录制只是截图兜底，非推荐，问题 34/62；「稍后设置」标记经 `host.prefs.get(key)`/`set(key, value)` 按位置传参落盘），并在 `AdminPane.vue`「系统 → 系统权限」提供常驻体检与一键开启入口。所有调起原生 `.app` 拖拽的 `dragstart` 必须先同步 `e.preventDefault()` 再调 `startAppDrag`。
- **首启弹窗排队（dev-board#1713，问题 4/40）**：`utils/permissionOnboarding.js` 的 `whenPermissionOnboardingStartupSettled()` 在权限窗启动检查结束（判定不弹 / 弹了且关闭 / 不支持或挂载失败）时放行；`project-overview.vue` 的 `maybePromptOptionalComponents` 要弹「可选组件」前先 await 它，两个首启弹窗不叠。新增首启弹窗同样排在它后面。
- **验证**：`desktop/tests/permissions-service.test.js`、`frontend/tests/project-home/drop-byte-import.test.mjs`、`frontend/tests/project-home/permission-onboarding.test.mjs`。

## 项目标签恢复的加载范围（dev-board#1473）

`tabSnapshot.snapshotFileIds` 收集左右窗格真实文件和比对两侧的去重 ID；`fetchTabSnapshotFileIndex(ids)` 经 `getProjectFilesByIds` 每批最多 200 个，调用现有 `GET /api/projects/{id}/files?tree=true&ids=…`。该分支仅查询当前项目未删除的指定文件，不读取整棵文件树或 tags；目录仍由宿主过滤。空快照不请求，任一批失败沿用原有保留标签的错误兜底，不能把部分返回当成完整存在性索引误删标签。文件树展示继续使用 tree/parent 路径，鉴权规则不变；切换仍须先 `flushDirtyEditors`。回归：`tab-snapshot.test.mjs`、`tab-file-lookup.test.mjs` 与后端 `ProjectFileControllerIdsTest`。

宿主 `onLoad` 必须在恢复前以具名 `uni.getStorageSync/setStorageSync` 包装注入 `$tabStorage`。H5 构建按方法名改写 API 引用，裸 `uni` 及普通 JS 方法组读到的全局 `uni` 可能只有空壳；不能改成 `$tabStorage = uni`。回归同时覆盖无绑定、裸绑定负对照；实际编译产物和 Electron 项目切换验收见 `docs/dev-notes/verification/2026-10-24-startup-project-word-performance.md`。

## 对话 / 工作台双模式与随手工作区（dev-board#1479，2026-10-26）

- **单壳正交双模（`对话 | 工作台`）**：`project-overview.vue` 顶栏 `.header-center` 提供 `.mode-switch-capsule`（`viewMode: 'chat' | 'ide'`，在 `App.vue` 登记 `no-drag`），纯逻辑在 `pages/project-overview/chatMode.js`（`STARTUP_ENTRY_MODE_KEY = 'awd_startup_entry_mode'` 默认 `'welcome'`，`VIEW_MODE_STORAGE_KEY = 'awd_last_view_mode'`）。切换模式只在 `project-overview.vue` 内改布局状态，不调 `uni.reLaunch`，不卸载 `ChatInterface`（SSE 流不断）与 `LibreOfficeEditor`（LOWA `<webview>` 保活）。
- **欢迎页快速入口（`WelcomePane.vue`）**：保留欢迎页为默认首屏，顶部新增 `.welcome-quick-chat` 输入框与快捷胶囊（`进入随手对话` / `新建空白文稿` / `新建 Markdown`），emit `start-chat` / `quick-create-doc` 交宿主切入 `chat` 模式。**项目已打开时**（`currentProjectId != null`，即 `hasNamedProject`）按钮与占位改说「在本项目新建对话」，宿主 `handleWelcomeStartChat` 先 `handleChatSidebarNewChat()` 再发送，不续到项目里正在进行的对话（问题 13，dev-board#1713）。
- **随手工作区（`Project.SCRATCH = "SCRATCH"`）**：无项目态切入 `chat` 模式时，宿主调 `ensureScratchProject()`（`POST /api/projects/scratch` → `ProjectService.getOrCreateScratchProject`）幂等获取每用户唯一的隐形托管项目（`versionOptOut = true`，在 `getUserProjects` / 律所目录 / 冲突检索中过滤隐藏），原地绑定 `projectId` 并拉取会话与文件。顶栏与侧栏提供「转为正式项目」（`POST /api/projects/{id}/promote` → `ProjectService.promoteScratchProject`），原地将 `SCRATCH` 转为 `BLANK` 并解除 `versionOptOut`，文件与对话历史零迁移保留。弹窗预填当前对话标题，取不到回落项目名，项目名只是临时项目默认名时留空（`chatMode.js` 的 `promoteScratchDefaultName`，问题 19）。
- **轻量侧栏与按需画布（`ChatModeSidebar.vue`）**：`chat` 模式下隐藏 `.left-rail` 与 `.sidebar-left`，左侧挂载可折叠 `ChatModeSidebar.vue`（近期对话、当前工作区文稿 `+ Word` / `+ MD`、跨项目调取树 `getMyProjects` + 按需展开 `getProjectFiles(id, null, true)`）。`.workbench-main` 通过 CSS flex `order` 将 `.side-panel-ai` 置左、`.content-area` 置右：无打开文档时 `.side-panel-ai` 居中流式（`max-width: 840px`），`.content-area` 零宽隐藏保活；打开/新建文稿或 AI 产物时 `chatCanvasOpen = true` 自动展开右侧画布（标签栏附「收起画布」按钮）。
- **验证**：`frontend/tests/project-home/chat-mode.test.mjs`、`npm --prefix frontend run check:nav`、`npm --prefix frontend run check:emits`、`Backend ScratchProjectAndCrossProjectReadTest`。

## 规则编辑与侧栏收展（2026-10-27，#1532/#1536）

内置工作流规则从 ChatInterface 通过 provide/inject 的 `openWorkflowEditorTab` 打开单例 `builtin-workflow-settings` 标签；`BuiltinWorkflowEditor.vue` 与 `useBuiltinWorkflows.js` 复用既有版本 API，版本修改广播刷新聊天卡片。两侧标签池用 v-show 保留编辑草稿，切项目重选版本，虚拟标签不进入文件上下文。菜单 Teleport 到 body 并按视口限宽限高，不能再放进聊天栏的裁剪/定位上下文。回归 `builtin-workflow-tab.test.mjs` 与真实 Uni 编辑器测试。

移除侧栏外缘收起按钮及14px占位；再次点当前 rail 入口复用 `toggleSidebar` 收起/展开，保留顶栏/快捷键。收起动态插件时不重新打开工作区；宽度回夹不再扣外缘占位。

## 日程插件左右联动（dev-board#1538，2026-10-27）

真实入口是 `frontend/plugin-app/calendar/Panel.vue`，由 `official-plugins/calendar` 打包；旧 `components/calendar/CalendarPane.vue` / `ProjectCalendarPane.vue` 不是当前插件入口。宿主 `PluginPane` 握手 `surface: sidebar|workspace` 明确视图用途，禁止按窗口宽度猜左栏：左栏 `Sidebar.vue` 只放项目快捷筛选、含今天的近 3/5 个自然日未完成事项和逾期入口；中央承载日/周/月/年/列表、编辑与文件关联。rail 选中日历时同时激活单例工作区标签，其余插件的面板规则不变。

`calendarTabMethods.calendarWorkspace` 持有工作台本次生命周期的唯一展示状态；插件经 `calendar.workspace` 命名操作读/改，沿原 `sidebar.command` 发布 `calendar-state`。状态含项目/类型/完成项筛选、日期、视图、近期天数与文件筛选，递增 revision 防迟到响应回退；不写入用户项目、不扩大数据访问，所有任务/文件请求继续经原权限闸。任一侧修改局部字段不覆盖另一侧字段，初次挂载主动读取状态；左栏打开事项与新建请求只在工作区弹窗。年视图是 12 个月的实际日期网格，点击日期切入日视图，包含闰日。`calendar-focus` / `calendar-file` 旧入口继续接入，任务定位会清除冲突筛选并转到其项目和日期。

宿主发给插件的状态必须复制为可 structured-clone 的普通值，尤其不能直接发送 Vue reactive 的 `projectIds` / `types` 数组；真实 H5 双面板已复现过 `DataCloneError`，状态单测覆盖此回归。

验证：`tests/calendar/workspace-state.test.mjs`、`tests/plugins/collections-services.test.mjs`、`tests/project-home/plugin-workspace-tabs.test.mjs`；`node tests/plugins/calendar-workspace-browser.mjs` 使用两个真实沙箱插件 iframe 和合成 API，覆盖筛选双向联动、3/5 天、日/年切换、关联编辑、刷新失败重试及窄栏。完整 H5 另用 `CALENDAR_WORKBENCH_BASE=http://127.0.0.1:5197 node tests/plugins/calendar-workbench-browser.mjs`（先启动该端口 H5 dev server），实际挂载工作台、PluginPane 与 rail，拦截全部 API 为合成数据，核对两端 revision、关闭再开、单例标签及移除插件入口；截图默认在 `/tmp/calendar-workbench-ui`，可用 `CALENDAR_WORKBENCH_OUT` 改目录。该验证不等于正式客户端/市场安装/真实用户数据验收；包源码修改后需 `node scripts/build-business-plugins.mjs calendar` 同步构建且提高插件版本。注意插件有自己的 `plugin-app/calendar/TaskDialog.vue`（不是 `components/calendar/TaskDialog.vue`），工作台弹窗的修复要同步移植；#1972 的 expectedUpdatedAt 只改了工作台版，插件在 1.1.8 补上，宿主 `pluginCollectionServices` 放行该字段并把 TASK_CHANGED 转成桥错误码 `task_changed`（dev-board#2044）。

### 插件入口按声明选择（dev-board#1531）

`contributes.views: []` 不提供 rail、panel 或工作区。仅 workspace 的插件保留 rail，点击只打开/聚焦标签，不切换当前左栏；rail 高亮取真实工作区状态。仅 sidebar 不自动开标签，两者兼有可通过 SDK `ui.openWorkspace()` 打开自己的 workspace。缺省/null 沿用旧入口。新规则集中在 `utils/pluginViews.js` 与 `pluginWorkspaceTabs.js`，快照恢复及直达入口使用同一闸；每个视图按自己的 scope 检查项目上下文，不能借另一个 global 视图越过 project 限制。旧纯皮肤 gallery（无业务权限、工具及其他贡献）仅作预览，更新宿主即隐藏其入口并清理旧标签；非 gallery 的主题编辑器等业务视图仍按声明显示。


## 随手工作区文件改名刷新（dev-board#1587）

`ChatModeSidebar` 的文件列表来自独立 `chatWorkspaceFiles`，不依赖 `FileTree.allFiles`。AI 的 `refresh_files` 在对话模式同时调用 `loadChatWorkspaceFiles`；加载器按请求序号与项目 ID 丢弃迟到结果，并沿 `handleFileRenamed` 更新左右已开标签、窗口标题与当前文档上下文。不能只刷新 FileTree，否则 AI 已改名但左侧仍显示旧名。回归 `file-rename-sync.test.mjs` 覆盖文件树挂载/未挂载、Word/PPT/Excel/PDF/Markdown 名称同步与跨项目迟到响应；这是合成清单的真实方法执行测试，不替代正式客户端模型调用与编辑器保存重开验收。

## 法律资料阅读页（dev-board#1611）

`legalReferenceTab.js` 方法组由工作台 provide `openLegalReferenceTab`，接 AI 聊天和 Writer 快捷查询的资料卡。`tabType:'legal-reference'` 左右两条渲染链均挂 `LegalReferencePane`；首次打开右侧分屏，重复打开相同资料快照只激活，隐藏的右侧会恢复分屏。`fileKind.NON_FILE_TAB_TYPES` 排除其文档上下文，`tabSnapshot` 保存完整资料快照，不触发重新查询/扣费。资料快照身份包含来源与日期/警告，不能用同标题旧资料覆盖新查询结果。

## 2026-11-03 临时项目转存（dev-board#1656）

SCRATCH 展示统一为「临时项目」，复用既有对话模式身份。项目概览新增转存对话框，选择文件/对话及正式项目后复制，保留原件；成功后回执，失败保留选择以重试。原「转为正式项目」仍可用。Office 插件默认选择同账户 SCRATCH，不按名字迁移旧项目。前端项目主页套件 1981 条、插件 847 条及两者构建通过；复制服务接口与边界见 mobile-sync.md。

## 随手工作区转存弹窗（dev-board#1739）

`ScratchTransferDialog` 的文件与会话复选框必须用 `<component :is="'input'" type="checkbox">` 配显式 checked/change，不能写普通 `<input type="checkbox" v-model="数组">`：Uni H5 会改成仅支持文本类型的 uni-input，暴露内部 ID 且无法选择，确认按钮一直禁用。原生控件样式使用专属 class，不能用 input/button 标签选择器（同样会被 Uni 改写）。目标项目复用 `AwdSelect`，内容按文件/对话分组，选中数量可见；空目标/空选区/保存中禁止提交，保存失败或复制失败保留选择。焦点在弹窗内循环，下拉 Escape 先关菜单，之后再退出弹窗。

回归：`tests/project-home/scratch-transfer.test.mjs`（真实 Vue 选择与提交、错误重试、防重复、保存前置），另需真实 Uni H5 验证 checkbox 类型和确认可用，普通 Vue/JSDOM 无法单独复现标签改写。2026-11-16 本次旧版真实 H5：7 个文本输入显示 ID、0 个 checkbox、选项目后确认禁用；新版 7 个原生 checkbox，选择后合成 HTTP 收到精确文件/对话 ID，亮暗/窄窗长名/RTL/键盘通过。隔离 HTTP 回执不是实际生产文件复制或正式安装包验收。

## 欢迎页模型选择（dev-board#1684）

`WelcomePane` 快速输入区复用 `ModelSelectorDropdown` 与 `fetchAiModels`，初次目录请求传 `accountPrompt:false`，用户主动展开才允许账户提示。欢迎页无项目时聊天实例尚未挂载，因此显式选择随 `start-chat` 的 `model` 交宿主；宿主等待 `ChatInterface` 后先调既有 `selectModel`（持久化及视觉提示），再发首条消息。未显式选择不覆盖聊天默认选择。下拉在欢迎页滚动内容内展开，避免浮层被裁切。回归 `frontend/tests/project-home/welcome-model.test.mjs` 覆盖真实 Vue/JSDOM 组件点击与首条消息选模顺序；不替代正式 Electron 发布验收。

## 存储写入与还原契约（隐藏缺陷 B1）

- `LocalFileStorageService.save()` 托管文件改为同目录 `~$awd-save-*.tmp` + 原子替换，写入失败原文件不变。
- 分块上传 `ProjectFileContentService.publishUpload`：offset>0 时 `当前大小==offset` 才追加；`==offset+len` 视为重试已落盘、幂等成功；否则 409 `UPLOAD_OFFSET_MISMATCH`。
- `ProjectFileService.restore` 原位置有同名活行时抛 `IllegalArgumentException`（前端沿用通用还原失败提示），不做自动改名。
