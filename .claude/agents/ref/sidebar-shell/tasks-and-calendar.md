# sidebar-shell / 事项与日程

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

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

## 日程插件左右联动（dev-board#1538，2026-10-27）

真实入口是 `frontend/plugin-app/calendar/Panel.vue`，由 `official-plugins/calendar` 打包；旧 `components/calendar/CalendarPane.vue` / `ProjectCalendarPane.vue` 不是当前插件入口。宿主 `PluginPane` 握手 `surface: sidebar|workspace` 明确视图用途，禁止按窗口宽度猜左栏：左栏 `Sidebar.vue` 只放项目快捷筛选、含今天的近 3/5 个自然日未完成事项和逾期入口；中央承载日/周/月/年/列表、编辑与文件关联。rail 选中日历时同时激活单例工作区标签，其余插件的面板规则不变。

`calendarTabMethods.calendarWorkspace` 持有工作台本次生命周期的唯一展示状态；插件经 `calendar.workspace` 命名操作读/改，沿原 `sidebar.command` 发布 `calendar-state`。状态含项目/类型/完成项筛选、日期、视图、近期天数与文件筛选，递增 revision 防迟到响应回退；不写入用户项目、不扩大数据访问，所有任务/文件请求继续经原权限闸。任一侧修改局部字段不覆盖另一侧字段，初次挂载主动读取状态；左栏打开事项与新建请求只在工作区弹窗。年视图是 12 个月的实际日期网格，点击日期切入日视图，包含闰日。`calendar-focus` / `calendar-file` 旧入口继续接入，任务定位会清除冲突筛选并转到其项目和日期。

宿主发给插件的状态必须复制为可 structured-clone 的普通值，尤其不能直接发送 Vue reactive 的 `projectIds` / `types` 数组；真实 H5 双面板已复现过 `DataCloneError`，状态单测覆盖此回归。

验证：`tests/calendar/workspace-state.test.mjs`、`tests/plugins/collections-services.test.mjs`、`tests/project-home/plugin-workspace-tabs.test.mjs`；`node tests/plugins/calendar-workspace-browser.mjs` 使用两个真实沙箱插件 iframe 和合成 API，覆盖筛选双向联动、3/5 天、日/年切换、关联编辑、刷新失败重试及窄栏。完整 H5 另用 `CALENDAR_WORKBENCH_BASE=http://127.0.0.1:5197 node tests/plugins/calendar-workbench-browser.mjs`（先启动该端口 H5 dev server），实际挂载工作台、PluginPane 与 rail，拦截全部 API 为合成数据，核对两端 revision、关闭再开、单例标签及移除插件入口；截图默认在 `/tmp/calendar-workbench-ui`，可用 `CALENDAR_WORKBENCH_OUT` 改目录。该验证不等于正式客户端/市场安装/真实用户数据验收；包源码修改后需 `node scripts/build-business-plugins.mjs calendar` 同步构建且提高插件版本。注意插件有自己的 `plugin-app/calendar/TaskDialog.vue`（不是 `components/calendar/TaskDialog.vue`），工作台弹窗的修复要同步移植；#1972 的 expectedUpdatedAt 只改了工作台版，插件在 1.1.8 补上，宿主 `pluginCollectionServices` 放行该字段并把 TASK_CHANGED 转成桥错误码 `task_changed`（dev-board#2044）。
