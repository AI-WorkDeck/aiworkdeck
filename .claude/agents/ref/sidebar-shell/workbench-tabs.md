# sidebar-shell / 工作台标签：单例、非文件标签与快照

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 团队知识库标签（dev-board#1895）

`tabType:'vault'` 是全局单例（id `'vault'`），开在聚焦栏，`vaultTab.js` 零依赖方法组；已登记 `NON_FILE_TAB_TYPES`、`SINGLETON_TAB_TYPES`、`SERIALIZERS`、`LOCALIZED_NAME_KEYS`、图标 `GLYPHS.bookSearch`，左右两栏各一条 `<VaultWorkspace v-else-if>`。rail 键 `vault` 是**启动器**：`toggleLeftPane('vault')` 在无项目闸之后直接 `openVaultTab()` 并返回，不改左栏面板；因而进了 `NO_PROJECT_PANE_KEYS`。另有命令 `go.vault`（`wb:goVault`）与深链 `?tab=vault`。领域细节见 `team-vault.md`。

## 文档标签与左栏独立（2026-09-10，dev-board#555/#556）

`fileOpenTabs.activateTab` 不得修改 `leftPaneKey` 或 `sidebarCollapsed`；文件树已挂载时仍可同步选中项。
`isTabVisible` 对普通文档返回 true，左栏停在脱敏等功能区时仍能编辑；尽调/动态插件等特殊标签保留各自规则。
`openFile` 按文件 id（统一字符串比较）和 tabType，在两侧窗格查找已有标签并聚焦，保留已有 id 类型和编辑器实例。
当前窗格优先；另一侧有该文件时转到另一侧。用户明确拖拽分屏仍由 `tabDragSplit` 管理，不与普通重复打开混淆。
回归：`frontend/tests/project-home/file-tab-focus.test.mjs`。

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
渲染组件 `frontend/src/components/version/CommitHistoryTab.vue`，领域契约见 ref/version-control/history-and-signatures.md 的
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
渲染组件 `frontend/src/components/version/MergeReviewTab.vue`，领域契约见 ref/version-control/three-way-merge.md 的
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

## 项目标签恢复的加载范围（dev-board#1473）

`tabSnapshot.snapshotFileIds` 收集左右窗格真实文件和比对两侧的去重 ID；`fetchTabSnapshotFileIndex(ids)` 经 `getProjectFilesByIds` 每批最多 200 个，调用现有 `GET /api/projects/{id}/files?tree=true&ids=…`。该分支仅查询当前项目未删除的指定文件，不读取整棵文件树或 tags；目录仍由宿主过滤。空快照不请求，任一批失败沿用原有保留标签的错误兜底，不能把部分返回当成完整存在性索引误删标签。文件树展示继续使用 tree/parent 路径，鉴权规则不变；切换仍须先 `flushDirtyEditors`。回归：`tab-snapshot.test.mjs`、`tab-file-lookup.test.mjs` 与后端 `ProjectFileControllerIdsTest`。

宿主 `onLoad` 必须在恢复前以具名 `uni.getStorageSync/setStorageSync` 包装注入 `$tabStorage`。H5 构建按方法名改写 API 引用，裸 `uni` 及普通 JS 方法组读到的全局 `uni` 可能只有空壳；不能改成 `$tabStorage = uni`。回归同时覆盖无绑定、裸绑定负对照；实际编译产物和 Electron 项目切换验收见 `docs/dev-notes/verification/2026-10-24-startup-project-word-performance.md`。

## 法律资料阅读页（dev-board#1611）

`legalReferenceTab.js` 方法组由工作台 provide `openLegalReferenceTab`，接 AI 聊天和 Writer 快捷查询的资料卡。`tabType:'legal-reference'` 左右两条渲染链均挂 `LegalReferencePane`；首次打开右侧分屏，重复打开相同资料快照只激活，隐藏的右侧会恢复分屏。`fileKind.NON_FILE_TAB_TYPES` 排除其文档上下文，`tabSnapshot` 保存完整资料快照，不触发重新查询/扣费。资料快照身份包含来源与日期/警告，不能用同标题旧资料覆盖新查询结果。
