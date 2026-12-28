# sidebar-shell / 助理与交办

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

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
