# sidebar-shell / 项目概览

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 相关文件（节选）

> **客户能看到什么（用户 2026-12-23 决定，dev-board#2644，服务端过滤）**：事项只有标题、状态、日期（`ProjectTaskService.forViewer` 的 `CLIENT_FIELDS`）；备注、负责人、关联文件只给律师。`source=next_step` 的事项（`POST /api/tasks` 带 `origin:"next_step"`）与档案的「下一步」（`ProjectProfileService.STAFF_ONLY_KEYS`）只给律师：给客户的 `GET /profile` 里没有这一项（4 条，律师 5 条），项目卡片的 `profile` 里没有这个键。三个字段的写入对客户一律回 `reason:"FORBIDDEN"`。项目的 AI 对话标题客户不可见。参与人数（`overview/stats` 的 `memberCount`，对客户不带这个键）与项目卡片的负责人（`managerId` / `managerName` / `managerAvatarUrl`，对客户为 null）只给律师，前端没有值就不渲染（dev-board#2675 / #2652）。项目群（`ImConversation.projectId` 非空）的 `members`：持访问码的客户，以及在这个项目里角色为 CLIENT / CLIENT_NAMED / CLIENT_GENERIC 的自有账号，都只得到 `{members:[]}`、没有 `humanCount`；不属于项目的群不变。项目群助手（`ImAgentService` → `ImSharedProjectContext.prepare`）只要群里有任何一个客户就不带项目档案，包括暂时没有项目权限、仍留在群里的客户（恢复权限后读得到这期间的回复），这时文件也只带客户可见的；任务在任何群里都不交给助手，客户不能发起助手回复。`LocalCoreStore` 用自己的 SQL 回答同名的几条读接口（项目卡片、成员名单、文件），客户成员按同一套规则返回：改常规路径的规则时两处一起改。工作台对客户账号（`isClientView`）没有 AI 面板、对话模式与共用的事项弹窗；顶栏的负责人按 `overviewIsClient` 隐藏，用自己账号参与的客户成员也一样。
> **概览页的写接口（dev-board#2641）**：「有没有被别人改过、有没有权限」由服务端在写入的那一刻判断。业务上的成败都是 HTTP 200；HTTP 404 只表示对面是没有这个接口的旧服务器。
> - `PUT /api/projects/{id}/profile/{fieldKey}` 的 body 出现 `expected` 键（可为 null）才比对**库里的值**，不同就不写，回 `reason:"PROFILE_CHANGED"` + `data.field`（该字段现状）；不带这个键的是旧客户端，直接写。`source=default` 的立项时间是推算的、库里没有，`expected` 要传 null。比对前两边都过 `ProjectProfileService.normalizeValue`，与前端跑同一份用例 `fixtures/project-overview/profile-value-normalize.json`。
> - `POST .../profile/nextStep/complete` `{expected, taskUid}` → `{field, task}`，`POST .../profile/nextStep/restore` `{taskUid, value}` → `{field, taskKept}`（`ProjectNextStepService`）：记任务与清空、删任务与写回各在一个事务里，同一个 `taskUid` 重发安全。撤销只删建出后没再改过的任务，判据是库里 `updatedAt` 等于 `createdAt`（建时用 `markUntouched` 对齐）。
> - 无写权限的回包（本条三个接口与 `/api/tasks` 的增改删）带 `reason:"FORBIDDEN"`。
> - 锁的次序：项目行（事务第一条语句）→ 任务行 → 字段行，行都按主键锁；按 `(project_id, field_key)` 或 `uid` 去锁在 MySQL 上会锁间隙、锁全表。PUT 回包的 `updatedAt` 在改已有的值时是上一次的，别拿它做比对。三库用例 `ProfileSaveDatabaseTest`（H2）/ `ProfileSavePostgresTest`（CI 会跑）/ `ProfileSaveMysqlTest`（`AWD_MYSQL_SCHEMA_CHECK=1`）。
> 新增一个会答复客户的接口时，`ClientMemberRoutesTest` 通常会失败：先决定客户能不能看，再改 `backend/src/test/resources/security/client-member-routes.txt`。它看不到的（要特殊请求体或上传的接口、`message-center/action` 背后的动作、没有预置的数据）写在该测试的类注释里，照样要自己想清楚。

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
    - **退出应用**：`profileWrites.js` 登记进退出守卫（`registerQuitSave`，App.vue 的 `flushQuitWorkbenches`）。退出前提交正开着的那一格并等在途写入，最多 1.5 秒；后端答了但没存就拦下这次退出，没有应答就不拦。主进程收到回话才停后端，`desktop/main` 不用改。给别的面板加「写到一半」的输入框，同样登记一处。
    - 案件信息的四个请求都带 `logBody: false`：客户名、下一步原文不进控制台。
    - 完成 / 撤销手填的下一步各一个请求。结果回来才有「撤销」；从不自动重发，用户再点同一句用同一个 `taskUid`。HTTP 404 / 405 = 旧服务器：先读、没变才清空，撤销条写明不会记进动态；401、403、4010 不算。每次都先试新接口。
  - **切换器下拉的键盘**：桌面端后面压着编辑器框体，`modalFocusGuard` 会把 Tab 圈进遮罩，而 `.switcher-menu` 是遮罩的兄弟节点；所以下拉开着时由 `trapSwitcherTab` 在 window 捕获段先接住 Tab（同 `AssignmentsPanel.onTab`）。新做「遮罩与内容是兄弟节点」的浮层都要这样，或把内容放进遮罩里。
  - **行内编辑的键盘**：uni input 的 `confirm` 挂在 keyup 上，用回车打开输入框时会被同一次按键立刻提交，所以只认输入框自己的 keydown；与打开时相同（只差首尾空格也算）就不存（系统推算的立项时间不能因为打开看一眼变成用户填写）。
  - **别强制整页布局**：`TransitionGroup` 每次重画都逐行 `getBoundingClientRect`，资源管理器几百行也跟着重排，所以插槽里只读内容不变就不换数组的 `taskRows` / `fileRowList`（`keepRows`）与 `mayEdit`；`FileNameText` 只在 ResizeObserver 回调里读尺寸。整棵文件树先 `toRaw` 再扫、一次响应只扫一遍，摘要 `markRaw`。
  - **宿主接线** `pages/project-overview/projectOverviewPane.js`：身份 `overviewAudience` / `overviewCanEdit` / `overviewUserId`、各组「查看全部」、导入。导入走 `utils/projectImport.js`（同 FileTree 拖入那条 `importDroppedFile` → import-local 链路，左栏收起时也能用）；`App.vue` 的「拖文件夹 = 打开为项目」对 `[data-awd-file-drop]` 让路，这个属性跟着投放区走，导入进行中也留着（那时拖进来的忽略，不导入也不切项目）。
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
