# licensing-billing / 团队面板：入口地图、看板与界面口径

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 「本周」看板、职务与待分派（2026-11）

- 官网 summary 新增 `members[].daily[]/title/agentEditActions/currentProject` 与 `kpi.agentEditActions/activeProjects/unassignedTasks`（契约见官网仓 `doc/desktop-contract.md`）。职务 `title` 是展示标签不涉权限：OWNER/ADMIN 可设任何人，`PUT /api/account/team/members/{id}` 透传 `{role?, title?}`（title 空串 = 清除）。
- `TeamUsageRollupService.unassignedTasks`：本人名下（非散件/草稿工作区）项目里 OPEN 且 `assigneeId` 为空的事项**计数**，上报时刻的快照；只计数不带标题。它不计入 `isEmptyDay`。
- 前端 `components/admin/TeamWeekBoard.vue`（TeamPanel 在 scope=team、range=7 时渲染）+ 纯函数 `utils/teamWeek.js`。**负荷口径按「已结束的工作日」**：上报只覆盖昨天及更早，今天的工时永远不在数据里，算进分母会让每周一全员「有余力」；周一本周还没有过完的工作日，改看上周一至周五（`boardWeek`，标题与工时 KPI 换成「上周」并加一行说明；7 天档的窗口够不着上周一，`TeamPanel` 周一另取一次 30 天档的成员日数据传给看板，dev-board#1713），看板注明「数据截至昨天」。「AI 修订次数」是最近 7 天保留在文档里的 AI 编辑动作数，不是文档篇数，文案必须这么写。
- 验证：`node --test frontend/tests/team/team-week.test.mjs`；`TeamUsageRollupServiceTest`；官网 `npm run test:team`。
- 工作量看板须管理者同意（dev-board#1890）：成员面板的 20 秒刷新会同步开关变化，撤回时清掉统计与上周数据；未同意时不请求 summary，撤回前发出的迟到响应也不显示；看板未开时显示 `boardOffEmpty` 并隐藏空项目卡；关闭看板弹确认框说明不删旧数据。断网（`loadError`）仍读本机共享开关并允许随时关闭。周看板无数据成员显示「未共享或暂无数据」（不标「有余力」），`.wcol-hours` 固定 116px 防英文表头重叠，底部注明工时口径。回归 `frontend/tests/team/team-firm-optin.test.mjs`、`frontend/tests/team/team-week.test.mjs`。

### 入口地图（验收清单，缺一项算没做完；设计 §10.4）

尽调插件的教训：核心能力做好了、UI 上没入口，用户不知道怎么用，只能重新发版。六条都有源码级护栏
（`frontend/tests/team/team-panel-source.test.mjs`）：

1. 设置导航「团队」**常显**——`navItems` 里那一项不挂 `desktopOnly`、落 `personal` 组
   （`system` 组对非管理员整组收起，落进去等于对普通成员隐身）。
2. 设置页「账户与用量」的账户卡里一行「团队：未加入 / 团队名 · 律所名」+「前往团队」，
   点了在 `AdminPane` 内部 `onNavTap({key:'team'})` 切分区。**问不到时整行不渲染**
   （`teamLine.loaded`），不拿「未加入」去顶「没问出来」。
3. 官网账户页「我的团队」页签——官网侧，不在本仓。
4. 无团队态三条路**并排**（`.join-paths` 是 flex）：创建团队 / 输入 8 位邀请码 / 收到的邀请。
   竖着叠三张卡等于把第三条藏在一屏之外。
5. 团队看板「律所」区**常显**：未入所给「创建律所」「输入律所邀请码并入」（仅 OWNER 可操作，
   其余人看到的是「只有负责人可以」的说明，而不是这一层整个消失），入所后给律所名、团队列表
   （总部标记 + 人数）、总部管理者可见律所邀请码与「移出团队」、子团队 OWNER 可「退出律所」；
   看板顶部「本团队 / 全所」切换**只在入所后出现**（没律所时「全所」不是真实存在的视角），
   退出律所时 `scope` 要复位回 `team`，否则会一直打必然被拒的请求。
   同一区里还有「缺负责人的案卷」（`FirmOwnerlessProjects.vue`，dev-board#2715）：只给能管理律所的人，
   第一次读不到名单时整块不出现（老案件库没有这个接口）；被拒后重读名单，案卷与人选还在就把原因留在确认框里。
6. 数据共享开关与「立即上报」在看板**顶部**，不在最底下——它决定「这个团队有没有数据可看」，
   压在底下等于让用户滚过两张空表才发现自己一直没开。

团队邀请码在**成员区顶部**（邀请人的第一动作就是把码发出去），仅 OWNER/ADMIN 可见——
码等于一张入场券。

### 界面口径（走查 2026-09-07 修的一批，改 TeamPanel 前对一遍）

- **KPI 磁贴用 `grid-template-columns: repeat(5, minmax(0, 1fr))`**，两种更「聪明」的写法实测都不行：
  `flex: 1 1 140px`（改前的写法）在 1440 窗口下裂成 4+1，`auto-fit + minmax(120px,1fr)` 只是把
  这个断点挪到容器 600px 附近——对应 1280 宽的窗口，最常见的笔记本尺寸，照样 4+1。
  固定五列实测容器 600px 以上五块同排且文字零裁切。`minmax` 的下界必须是 `0`（`auto` 下界
  等于内容宽，长文案会把列撑开又变回换行）。这一页整个没有 `@media`，别为这一处开先例：
  容器宽 ≈ 窗口宽 − 628px 是量出来的经验值，不是契约。
- **KPI 第一块叫「使用人数」不叫「本周使用人数」**：档位可切 7/30/90，写死「本周」在另外两档上是错的；
  「几人里有几人」走 caption（`kpiActiveMembersCaption`），**分母取不到时整行不显示**，
  不拿活跃数顶成分母。
- **`.team-btn` 必须 `inline-flex` + `align-self: flex-start` + `width: auto`**：`.section-body`
  是竖向 flex，块级按钮会被拉满整张卡。
- **开关行不许把上面那行标题原样念第二遍**（`sharingSwitchDesc` 是说明不是标题）：同一张卡上
  出现两遍同一句话，用户会以为这是两个不同的开关。
- **服务端没给的值不编**：邀请到期时间取不到就说「以官网为准」（绝不自己按「7 天」算一个日期），
  律所各团队合计只在 `summary.teams` 存在时才渲染（`firm.teams` 只有名册没有统计数字）。
- **会换邀请码的三个动作先说清、做完给新码**（官网 #279）：移除成员换团队码；移除或降级总部团队的管理员、移出团队换律所码。
  确认框写明旧码会失效，以及 `members[].openInvites` 条他发出的邀请会一并关闭（大于 0 才写）；响应带 `joinCode` / `firmJoinCode` 才弹 `TeamNewCodesDialog`（逐个可复制），旧官网不带就只刷新。
  自己退出不换码，不提示。回归 `tests/team/team-new-codes.test.mjs`。
- 项目**已有别名时**按钮说「改别名」；待接受邀请行里「撤销」与角色标签至少隔 16px。
- `.team-pane` 留 `padding-bottom: 72px`：右下角反馈浮窗是全局元素、不改，但要给它让出高度，
  保证面板最后一行仍可点。
