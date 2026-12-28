# sidebar-shell / 项目目录、项目列表与新建入口

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 目录入口统一（dev-board#1582，2026-10-28）

`projects` 不再占 rail 或左栏面板。顶部具名项目与无项目态共用完整目录切换器，支持搜索，按本机最近访问优先排列；不再只截取最近几项。欢迎页「更多」展开 `components/welcome/FolderCatalog.vue` 的完整本机目录列表，账户项目由 `components/project-list/AccountProjectCatalog.vue` 承载，保留协作入口和 CLIENT 权限边界。

旧 `pages/project-list` 薄壳仍传 `?pane=projects`，旧 `toggleLeftPane('projects')` 也保留兼容；两者统一进入 `openProjectsPane()`，切到 IDE 模式、打开欢迎标签并递增 `welcomeCatalogRequest` 展开全部目录，不再切左栏。已有项目的存储值 `projects` 经 `migrateLeftPaneKey` 回到 `files`；无项目默认 `NO_PROJECT_DEFAULT_PANE=null`，空面板收栏，不主动展开插件广场。显式选择合法全局面板仍可展开，文件树等项目级面板继续受无项目守卫保护。

这轮只调整入口与列表承载，不迁移文件、记忆或项目 ID。项目切换继续经过原保存出口；当前项目选择不重建工作台。回归入口：`folder-entry-shell.test.mjs`、`welcome-tab.test.mjs`、`loose-files-workspace.test.mjs` 与 `check:nav:full`；下方旧日期实测记录保留为历史证据，旧 projects 面板描述以本节为准。

## 更新状态与项目打开入口（dev-board#1401/#1403）

工作台顶栏右侧工具组左边挂 `components/DesktopUpdateIndicator.vue`，直接消费 `host.update` 的 `{type,state}` 事件，挂载先订阅后取快照，旧快照不得覆盖更新的事件。检查/下载/原生准备持续显示；下载百分比只取真实字节，`preparing` 不显示虚构进度，`ready` 才允许点击原有 `host.update.restart()` 保存退出链。失败保留详情和重试；退出取消后恢复可点击。详情浮层用独立 holder 接入 `overlayState`，避免被 BrowserView 盖住，卸载必须退订及释放。菜单检查完成、后台就绪、工作台重挂载都不自动弹重启框；旧 `appUpdate` 底栏与自动提示已移除。

`ProjectListPane` 桌面顶部顺序为打开文件夹（主按钮）、打开文件（次按钮），然后团队案件库。用说明文字交代该面板查找/切换已有项目，具体文件在资源管理器；不再有独立新建目录弹窗，目录选择器既有 `createDirectory` 支持新建，浏览器仍保留托管项目创建。复用 `ideOpen` / `localOpenCoordinator`，切换前保存，取消不换项目，单文件走隐藏 loose-files 工作区。CLIENT 仍隐藏这些操作；协作入口不删。回归 `desktop-update-indicator.test.mjs`、`project-list-open-actions.test.mjs` 与导航契约。

## 工作台无项目态与欢迎标签（dev-board#1047，2026-09-29）（节选）

**历史左栏「项目」面板（#1582 已移除该入口，保留以下旧契约记录）**（`key: 'projects'`，`LEFT_SIDEBAR_PLUGINS` 第二项）：`<ProjectListPane :current-project-id="projectId">`，
两态都可用；当前项目那张卡描边高亮、点它不重进；改当前项目的名字 emit `project-renamed`，顶栏跟上；
删掉的正是当前项目时回无项目态外壳。面板里的弹窗经 `overlayState.setGlobalOverlay` 让工作台藏 BrowserView。

## 相关文件（节选）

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
