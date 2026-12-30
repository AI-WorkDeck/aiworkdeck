# version-control / 协作事件表

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 协作历史（2026-09-14，dev-board#623/#624/#625，spec `docs/superpowers/specs/2026-09-14-collab-history-git-parity-design.md`）（节选）

**案件库侧 `collab_event` 表**（`com.checkba.version.cloud`，spec §2.3）= 远端 reflog：
git 历史只记得「产出了哪一版」，记不住「谁交了稿」「谁签出了一份」「谁被加进来了」。
表落在服务端，桌面端经 `GET /api/cloud/projects/{id}/events` 代理读（`CloudSyncService.proxyCollabEvents`）。
**只增不改**（删整个项目时随项目一起删，dev-board#3020），`CollabEventService.record` 整段吞异常——事件是旁白，
不能为一行旁白让 push / 加人 / 建项目失败。八种 kind 与各自的记录点：

| kind | 记在哪 | 要点 |
|---|---|---|
| `SHARED` | `ProjectController.recordSharedIfFromDesktop`（`POST /api/projects`） | 判据是**这次建项目用的是设备令牌**。刻意**不**挂在 `prepare-remote` 上（那条看着更像「共享」）：`cloneFromCloud` 也调它，每有一位同事取回一份就会多出一条「他把案卷放进了案件库」 |
| `CHECKOUT` | `GitHttpController` 的 upload-pack 鉴权后，`recordCheckoutOnce` | 按 `(projectId, tokenId)` **首次**才记——每次 fetch 都是 upload-pack，不去重的话日常同步会把表刷成洪流。`tokenId` 为空（老令牌、自建服务器的口令登录）一律不记：没有设备身份就没法去重 |
| `PUSH` | `GitHttpController` 的 **post-receive 钩子里**，`ingestPushedMainline` **之前** | 顺序是刻意的：`ingestPushedMainline` 有「延后」（`pendingIngestBase`，地雷 #28）与「失败转待同步」两条不落库的出路，而主线此刻已经真的前进了——「谁交了稿」是既成事实，不该跟着服务端本地物化的成败一起丢。`commitCount` 走 `countCommits`（首推时 old 是全零，数到根为止；数不出来回 0） |
| `PULLED` | `CollabEventController` 的 `POST`，客户端上报（`CloudSyncService.reportPulled`） | **唯一由客户端上报的 kind**：取回这件事服务端那一侧就是一次普通的 upload-pack，跟日常轮询分不开。`POST` 因此**只收 PULLED**，其余一律 400——这是一个写别人历史的口子，放开 kind 等于让任何有写权限的成员伪造「某某交了稿」 |
| `MEMBER_ADDED` / `MEMBER_REMOVED` | `ProjectMemberService`（字段注入 `collabEventService`，可为 null） | 成员事件没有设备，`tokenId` 为 null |
| `MEMBER_ROLE_CHANGED` | **目前没有写入口** | 枚举里先留着（库里存 `Enum.name()` 不存序号，加值不会错位既有行）；改角色的路径还没接上来，读侧与前端已经能渲染它 |
| `OWNER_CHANGED` | `ProjectHandoverService.change`（接手、律所指定、同意邀请） | 操作人与新负责人是同一人时前端说「接手」，否则说「指定」（`historyRows.js`） |

读端点权限只要求项目成员（**CLIENT 也可读**，与只读成员同口径：谁能看这份案卷，谁就该知道它被谁动过）。
`device.name` **只对事件本人下发**（`CollabEventController.toDto` 比 `actorUserId == callerId`）——
界面唯一用到它的地方是「你（{设备名}）」那一句，同事那一侧显示的是展示名；
把别人机器的主机名摊给全项目成员是白给的信息。设备名的来路：
`DeviceTokenService.ResolvedToken(userId, tokenId)` 是鉴权解析出的设备身份（`GitAccessService` 与
`ProjectController` 都用它），令牌行上的 `name` 由签发时传入；桌面端连官方案件库时
`OfficialCloudService` 把本机主机名当 `deviceName` 塞进 `POST /api/auth/awdk-login` 的 body，
`AwdkLoginService.login(rawKey, deviceName)` 落到令牌行上（空则回落「账户桥接」/「Account bridging」）。

**`CloudConnection.remoteUserId` = 我在案件库那一侧的 userId**（不是本机的）。事件表记的全是案件库侧的
userId，本机 userId 与它毫无关系，所以 `proxyCollabEvents` 外层补 `selfUserId`/`selfTokenId` 两个字段，
界面据此把行说成「你」「你（某台电脑）」还是同事的名字。写入点两处：`CloudSyncService.connect` 与
`OfficialCloudService.connectOfficial`（都取 `data.userId`）。**本列上线前建的连接为空，
靠 `CloudSyncService.ensureRemoteUserId` 自动回填、不必断开重连**：判据是官网账户 id
（两侧 members 现在都带 `accountId`），拿 `AccountService.currentAccountIdOrNull()` 去案件库
`GET /api/projects/{rid}/members` 里对一行，命中就把那行的 `userId` 存回连接。
**只挂在协作事件代理这一条路上**，不挂 `cloudStatus`/`checkCloud`——那两个 120 秒轮询一次，
为一件一次性的补写每两分钟多打一趟成员请求不值当；回填成功后 `remoteUserId` 非空，此后直接返回。
整段吞异常：认不出「我是谁」只是让事件行一律按他人渲染（本列上线前的既有行为），
不值得为它把整个「提交历史」标签页打不开。

**成员的 `accountId` 与前端三级去重**：参与人「2 人」的病根是同一个官网账户在两张表里叫两个名字
（本机 `luzhiwei`，案件库 `awd_luzhiwei`），旧去重只比 username 字符串。
两侧 members 现在都带 `accountId`（`ProjectMemberService.accountIdFor(user, callerId)`：
先查 `account_binding`，查不到且问的就是调用者自己时用本机连着的官网账户——桌面 local-mode 下
本机用户从不桥接、库里没有他的绑定行）。前端 `frontend/src/utils/mergeMembers.js` 的
`sameMember` 按可靠度试三把键：① `accountId` 相同（两边都补了之后这是唯一权威判据）→
② `username` 字面相同（自建多用户服务器的本机轨，两边本来就是同一张用户表）→
③ 云端 `username === 'awd_' + 本机 username`（桥接前缀，老数据里 `accountId` 可能为 null）。
合并后**保留本机那条**（它带得动本机 userId 与权限语义），role/joinedAt 以案件库为准覆盖；
云端独有的人追加时 id 加 `cloud-` 前缀避开 `:key` 撞号、**`userId` 一律抹成 null**
（两个 id 空间，撞上会把别人的角色当成自己的）。

**四处同源文案走 `frontend/src/utils/collabWording.js`**（纯函数，**不许 import**）：顶栏协作 chip、
底部状态条、版本面板的 `CloudSyncBar`、协作抽屉 `CollabDialog` 四处显示同一句「同事交了新稿」。
`remoteAheadText(t, status, {fallbackKey})` 三态：`remoteAheadBySelf` → 「你在另一台电脑上交了 N 版」；
一个作者 → 带名字；多个 → 「{第一个名字}等 {people} 人」，**`people` 取 `remoteAheadAuthorCount`
（去重总数），缺席才退回名单长度**——名单后端最多给 3 个，拿它算的话四个人以上永远说成 3 人。
`remoteAheadCount` 缺席（老服务端）落回调用方给的老文案，不编一个「· 0 版」出来。
