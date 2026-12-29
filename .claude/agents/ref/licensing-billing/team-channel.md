# licensing-billing / 团队通道、律所级同意与三层结构

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 团队通道（2026-09-07，dev-board#496）

律所管理者在 IDE 内看全所使用统计。设计 `docs/superpowers/specs/2026-09-07-law-firm-team-usage-design.md`
（**与实现有出入以代码为准**；本节记的是桌面侧，官网侧的表与端点在官网仓）。

**红线一条，先背下来：团队通道与匿名 telemetry 物理分离，永不合并。**
`legal/PRIVACY.md`、README 两版、官网 `lib/db.ts` 的建表注释三处都公开承诺了
「随机安装标识与设备、账户、个人身份无关」。团队统计恰恰相反——它带 `Bearer awdk_`、
按 accountId 落库。两条通道的**端点、表、开关、上报体全部独立**：
- 匿名：`telemetry.ingest-url` + `POST /rollup`，无鉴权，开关 `telemetry.rollup.enabled`（默认开）；
- 团队：`POST {site}/api/account/team/usage`，Bearer，开关 `team.usage.enabled`（**默认关**）。
给 `telemetry_event` 加 userId/projectId 来「省事」是这条红线最典型的破法——加了就毁掉匿名承诺，
所以团队侧宁可重算一遍六个计数（见 `TeamUsageRollupService` 的类注释）。

**文件**
- `service/team/TeamUsageSettings.java` — 本机开关 + 上报台账（`team.usage.enabled` /
  `.lastUploadAt` / `.uploadedDates`，都在 `system_setting`）。**刻意不复用 `TelemetrySettings`**。
- `service/team/TeamUsageRollupService.java` — `rollupFor(date, userId)` 出日聚合 payload。
  纯读、不写库、不发网络。数据源三处：`work_session`（投入时长，按 **startedAt 落日**，
  排除 DRAFT 与 ACTIVE，总数与每个项目行都封顶 16 小时）、本机 `telemetry_event` 当日计数
  （六个，派生口径与 `TelemetryRollupService` 逐条对齐，改那边要跟着改）、`token_usage`
  （按 costSource 分 platform/estimate 两桶，**不得合并**）。
- `service/team/TeamUsageUploadService.java` — 启动 + 24h，静默失败；`uploadNow()` 给设置页按钮用，
  **如实回传跳过原因**（disabled / not_local_mode / not_connected / no_team）。
- `service/team/TeamSettingsCache.java` — 本机只读缓存「共享项目名」，读不到一律 false。
- `service/team/TeamProjectNameNotice.java` — 项目名上云前的**一次性确认**（C4，v0.44.1）：
  三态 `decided/granted/declined` + 版本号 + 告知正文，形态照 `MeetingRecordingNotice`
  （**正文与版本号同源在这个文件里**，改文案就推 `VERSION`、旧决定作废）。
- `WorkSessionRepository.findByUserIdAndStartedAtBetween` — 新增 finder；状态与段类型的过滤
  **刻意留在聚合层**，那是统计口径的一部分。
- `InstallIdentityService.projectKey(projectId)` — `HMAC-SHA256(install-secret, "project:"+id)` 前 16 hex。
- `AccountController` 的 `/team*` 一组透传（照 membership 模板）+ `AccountService` 的对应方法
  （`sendJson` 是 POST/PUT/PATCH/DELETE 的统一出口，HTTP 缝仍是 `AccountTransport`）。
- 前端 `components/admin/TeamPanel.vue`（设置页 personal 组的 `team` 分区，接在 `AdminPane`
  `activeNav` 链尾）、`services/api.js` 的 13 个团队函数、`locales/{zh-CN,en-US}/team.js`。

**上报四道闸，缺一不发**（`TeamUsageUploadService.run()`，顺序即判定顺序）：
开关开 → **local-mode** → 账户已连接 → 确实在某个团队里。
第二道最容易被当成多余：server 模式（团队案件库 / 插件云实例）下账户是**机器级**状态，
而使用数据是**每个租户各自的**，照发等于把全服所有人的活动记在管理员账户名下。
同理 `GET /api/account/team/usage-sharing` 回的 `available` 由后端下发，前端不许靠
「有没有桌面壳」猜——猜错就是给用户一个永远不生效的开关。

**四道闸之后还有第五关：项目名的一次性确认**（C4，v0.44.1 真机实测——团队看板里直接出现了
用户其他客户的真实项目名）。`shareProjectNames` 默认 true 的裁决（设计 §9 第 1 条）**不变**，
变的是第一次真的要把名字发出去之前先问一句。四条要点：
- **拦的是名字，不是整条通道**：`settleProjectNames()` 三分支——那天本来没名字 → 放行；
  已同意 → 原样上传；已拒绝 → `label` 抹成 null 再上传。还没决定过 → 整轮跳过
  （reason `project_names_pending`），**那一天不记成已传**，否则确认之后历史永远缺一块。
- **拒绝只落本机，不去改官网的团队设置**：那是整个团队的开关（成员改不动，官网 403），
  一台机器的决定不该替其他成员做主。本机这一关管的是「从这台机器出去的字节」。
- **端点与状态**：`GET/POST /api/account/team/usage-sharing/project-names`（名字清单 + 告知正文 /
  记下决定），另外 `GET .../usage-sharing` 的回包多一个 `projectNames:{decided,granted,pending,version}`。
  状态那一路**刻意不跑聚合**（它挂在每次读开关的路径上）；名字清单那一路才跑，且**一个网络请求都不发**。
  控制器经 `TeamUsageUploadService` 的四个门面方法取用，**不新注入 `TeamProjectNameNotice`**——
  给 `AccountController` 加第 11 个构造器参数会牵动七个与此无关的测试。
- **前端三个入口**（`TeamPanel.vue`）：开启共享开关那一刻问一次、待确认时开关卡里的
  「查看并确认」、决定之后的「更改」。`doUploadNow(allowPrompt)` 的那个参数是防
  「确认 → 上报 → 又待确认」绕回去的。弹窗取不到答复一律按未同意处理。

**换账户要清团队台账**（同地雷 22）：`AccountSwitchCleanup.invalidateAll()` 里加了
`teamUsageSettings.resetLedger()` + `teamSettingsCache.clear()` + `teamProjectNameNotice.reset()`。「哪些天传过了」记的是
「传给**那个**账户」，换了人必须从头传；「共享项目名」是上一个团队的设置，留着会让
下一个团队的日聚合按旧团队口径带上项目名；项目名那一次确认同理——它是对着**那个团队**的
听众给的，换了听众必须重新问（`GET /api/account/team` 回「已不在团队里」时也 reset 一次）。

**动词的一处刻意偏差**：官网侧「改团队设置」「改成员角色」是 PATCH，本机透传层用 PUT。
前端只有 `uni.request` 一个出口，它的 method 枚举里根本没有 PATCH。出站到官网那一跳仍是 PATCH。

**已知口径缺口（写在代码注释里，不要当 bug 修掉）**：
1. `telemetry_event` 没有 userId/projectId，所以六个计数是**整机口径**，一机多人时全记在当前本机用户名下；
2. 项目行的 `editActions` 恒为 0（编辑动作只在匿名表里，那张表没有 projectId）；
3. 项目行的 `aiTurns` 用当日该项目的 `token_usage` **行数**近似（一行 = 一次 LLM 调用），
   带工具循环的一轮对话会产生多行，所以它偏大且各项目之和 ≠ 顶层 aiTurns。相对比较可信，绝对值不可信；
4. 项目短码是 `HMAC(install-secret, localProjectId)`，**跨机器不可关联**——版本记录模块
   今天没有远端仓标识（全仓 grep 零命中），所以同一个案件在两位律师机器上是两个短码。
   将来有了远端标识改成 `HMAC(teamId, remoteId)` 即可聚成一行；
5. 「节约时间」是带系数的估算，公式由**服务端下发**（`savedMinutesFormula`），
   前端只负责把它印在脚注上。**绝不在前端写死系数**，也绝不把它做成一个看起来精确的数字。

**待官网补的契约字段**：「退出团队」需要知道自己的 accountId，而设计 §6 的 `GET /api/account/team`
只写了 `{team, myRole, members[], pendingInvites[]}`。前端读 `data.myAccountId`，
**取不到就不显示这个动作**——绝不自己编一个 `me` 之类的 id 去打 DELETE，猜错会把别人踢出团队。

### 律所级同意（2026-11-30，dev-board#1890，设计 `rfcs/2026-11-30-team-workload-board.md`）

- 功能开关 `team.usage.firm-opt-in.enabled`（`@Value`，**默认开**；官网 PR #142 已上线 `team.workloadBoardEnabled`）。打开后上报多第五道闸：`TeamSettingsCache.workloadBoardEnabled()` 不是 true 就跳过，reason `firm_not_opted_in`。**缺字段 = 没开**（与「共享项目名」缺字段 = true 相反，别抄错），`remember` 每次覆盖、`clear` 回 false。
- `firmOptIn:{required,enabled}` 挂在 `GET /team/usage-sharing`；`required=false` 时 `TeamPanel` 整块不渲染。管理者开关：入所走 `PUT /team/firm {workloadBoardEnabled}`（`AccountService.updateFirmWorkloadBoard`），未入所走 `PUT /team` 白名单字段；判权在官网，`canManageWorkloadBoard` 只管显示。
- 回归：`TeamSettingsCacheTest`、`TeamUsageUploadServiceTest`、`TeamUsageReviewFixesTest`、`WorkSessionServiceTest`（启动收尾遗留工作段）、`AccountControllerTeamTest.workloadBoardSwitchIsForwarded`、`frontend/tests/team/team-firm-optin.test.mjs`、`frontend/tests/team/team-firm-optin-source.test.mjs`。
- 复核加固（dev-board#1890）：
  - **统一起算日与同意后起算**：新官网统一算出 `usageStartDate`（看板开启、本人入队、团队并入律所三者最晚时刻在本站日历下的次日：国内站 UTC+8，国际站 UTC+14）随 `GET /api/account/team` 下发；桌面经 `TeamSettingsCache.usageStartDate()` 直接采用并与本机 `TeamUsageSettings.enabledAt()` 取更晚者（旧官网缺字段时回退时间戳计算），同意当天经 `rollupFor(date, userId, since)` 只算同意时刻之后，关闭/撤回期间不补传。
  - **归属变化撤销与 403 处理**：换账户（`AccountSwitchCleanup`）、换团队、入所/换所（`reconcileTeamView` / `revokeForOrgChange` / `memberConsentRequired`）立即关闭本地共享开关、清同意范围、台账与老版本日期快照、重置 `TeamProjectNameNotice`。上报途中遇 403：`firm_reconsent_required` 立即关共享并跳过，`workload_board_off` 清看板缓存并转 `firm_not_opted_in`，`date_before_usage_start` / `date_before_firm_join` 跳过该日继续后续合法日。
  - **上传中途即停**：`TeamUsageUploadService.run()` 每传一天前重查本机开关、账户连接、归属范围与项目名决定。
  - **工时、多设备与老桌面升级去重**：`WorkSessionService.recoverStaleActiveSessionsOnStartup()` 启动按 `lastActivityAt` 收尾遗留 `ACTIVE WORK` 段（不动 `DRAFT`）；`hasActiveWorkSession` 为真时当天跳过且不记已传；payload 携带 `InstallIdentityService.teamDeviceId()`（与匿名 `install-id` 密码学隔离）供官网按设备分开存再相加。原地从老桌面升级时沿用 `uploadedDates` 不重传老版本报过的日子，并快照到 `legacyUploadedDates`；确需重传其中某日时带 `replaceLegacy: true` 通知官网在同一事务里替换该日 `legacy` 行（第二台新机不带，照旧相加）。官网先上线（数据库只加不删，兼容旧桌面与新桌面）。

### 三层结构与加入流程（设计 §10）

```
个人（官网注册） → 团队 team（一人一团队；OWNER/ADMIN/MEMBER） → 律所 firm（多团队并入，由总部团队管理）
```

律所**没有独立人员名单**：管理者就是总部团队的 OWNER/ADMIN，这样不破坏「一人一团队」。
桌面侧新增的透传端点（`AccountController` + `AccountService`，一律只转发）：
`POST /team/join`、`POST /team/join-code/regenerate`、`POST /team/firm`、`POST /team/firm/join`、
`PUT /team/firm`（**出站 PATCH**，同上面那处动词偏差）、`POST /team/firm/join-code/regenerate`、
`DELETE /team/firm/teams/{teamId}`；`GET /team/summary` 多收一个 `scope=team|firm`。

**归一化不是鉴权。** `range`（7/30/90）与 `scope`（team/firm）在桌面端只做「值在枚举内」的
归一，**能不能看全所由官网按角色判**。把角色判定抄一份到桌面端，等于给了「改本机一个布尔值
就看全所」的机会，而真正的闸本来就在服务端——`TeamPanel` 的 `canManage` / `canManageFirm`
同理，只决定按钮显不显示。「是不是总部团队」读服务端下发的 `firm.isHead`，
不拿 `firm.headTeamId === team.id` 自己推（两个字段哪个缺了都会推错）。

**「退出律所」与「移出团队」是同一个端点**（`DELETE /team/firm/teams/{teamId}`），
本团队退出时拿的是自己的 `team.id`——**取不到就不发**，猜一个 id 出去会把别人的团队踢出律所
（同上面 `myAccountId` 那条）。
