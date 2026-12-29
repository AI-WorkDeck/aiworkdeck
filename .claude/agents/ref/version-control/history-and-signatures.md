# version-control / 提交历史、署名与裁决尾注

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 核心契约（节选）

**时间线署名是读时本地化的，不是存储值**（dev-board#351）：`ProjectRepoService.toEntry()` 把
`c.getAuthorIdent().getName()` 过一道 `LocalIdentityService.displayNameOf` 再放进 `VersionEntry.authorName`。
单机模式的提交作者名就是库里那个中文哨兵「本机用户」，它随提交写进了 Git 对象；历史永不重写，
作者名还派生了提交邮箱（`WorkSessionService.email`），所以**只能在出参侧换**，写入侧一字不动——
否则同一个人在中英文界面下会往版本库里留下两种署名。真实用户名（含云端协作方）原样透传。
护栏测试：`ProjectRepoHistoryTest.localUserAuthorIsLocalizedOnReadWithoutRewritingHistory`
（同一个仓库中/英/中读三遍，值必须来回切得回去，证明提交对象没被改写）。

**新写入的署名是展示名，不是用户名**（spec 2026-09-10 §4，dev-board#564-#567）：
`VersionController.userName(userId)` 由「`username`，取不到才回『用户』」改成
「`displayName` → 空则 `username` → 都空才回『用户』」。以前手机号注册的同事在时间线与文档修订里
就是一串 `awd_upoxwcdtg`——用户名现在是内部标识，任何界面都不再当名字显示。
**写进 Git 的作者名只有一个取法：`UserService.signatureName(User)`**（v0.38.2 发版走查补齐）：
展示名 → 空则用户名 → 都空回 null，兜底文案（「用户」/「AI WorkDeck」）由调用方给。
PR#797 当时只改了 `VersionController`，自动存档（`ProjectFileService.resolveUserName`）、
自动开启的「初始版本」（`VersionLifecycleService.authorName`）、AI 改纯文本
（`TextFileEditTools.resolveUserName`）、云端整合/裁决（`CloudController.userName`）四处仍取 username，
时间线上一半「陆律师」一半 `admin`。**新增任何往版本库写作者名的入口都走这个方法，不要再手写一份。**
护栏：`ChangeSignalWiringTest`、`VersionAutoEnableAuthorTest`、`TextFileEditToolsTest`、`CloudControllerTest` 各一条。
**改动信号查不到人时退到项目负责人**（v0.49.0 BUG-59）：诉讼可视化等 AI 路径落盘带占位 userId 10001
（`AGENT_USER_ID`，库里没有这一行），`ProjectFileService.signalChange` 以前回落泛称「用户」，这一笔成了工作段
最后的操作者，30 分钟空闲自动结束时整段署成「用户」且不认作「你」。现在 userId 与署名一起换成项目负责人，
两者都查不到才回「用户」。护栏 `service/ProjectFileServiceSignalActorTest`。

`work_session` 的 `lastActivityAt`（每次变更信号落库）与 `idleEnded`（空闲定时器结束时打标）两列可空，由 `ddl-auto=update` 加列（H2/PostgreSQL 均可）。仅供团队日聚合 `TeamUsageRollupService.activeMinutes` 对空闲结束的段按 `lastActivityAt` 计工时（扣掉 30 分钟挂机尾巴）；`endedAt` 语义不变，老数据照旧按 `endedAt`（dev-board#1713）。

**官方案件库上的自己的展示名也要跟官网走**：案件库只在桥接（`awdk-login` → `resolveUser`）时刷新展示名，
而 `OfficialCloudService.connectOfficial` 指纹不变就一直复用旧连接。现在 `AccountIdentitySync` 每次按官网同步到
展示名都发 `DisplayNameSynced` 事件，`OfficialCloudService.onDisplayNameSynced`（`@Async`）比对连接上的
`displayName`，不一致就**重桥一次让案件库刷新展示名**（案件库侧没有新端点，旧案件库也兼容），但连接**继续用旧令牌**、
新签出的那枚当场撤掉（`CloudSyncService.revokeRemoteToken`，与断开连接共用）——令牌参与已入库案卷的
`awdCloudScope` 写门禁指纹，改名换令牌会让已入库案卷的后台同步全部卡在「请明确重新连接」且无重绑入口
（问题 126，dev-board#1713，护栏 `OfficialCloudServiceTest.renamingKeepsAlreadySharedProjectsPassingTheCloudWriteFence`）。
账户真的换了仍走 `connectOfficial` 的指纹判断换令牌，门禁照拦。重桥回来的名字若仍是旧的（旧版案件库），
本机连接照样记官网那份——否则两边永远对不上，每次 `/api/account/status` 都会换一枚令牌。

**已写入的历史 `authorName` 不回填**（Git 提交对象不重写，同上一条纪律）。
护栏测试 `version/VersionAuthorNameTest`（两条：展示名优先、空展示名回落用户名）。

**参与人列表的头像与展示名也随官网刷新**（同一份 spec §4）：
`ProjectMemberController.getMembers`（成员行与 owner 行）的 `avatarUrl` 改走
**public** 的 `ProjectMemberService.avatarUrlFor(user)`——本机上传过就用本机那份（自建服务器的人工账号），
否则按 `account_binding` 拼 `{ai.account.base-url}/api/avatar/{accountId}`，两样都没有才是 null，
与「加同事」确认卡同一个口径。桥接进来的同事本机表里根本没有头像，旧的 `user.getAvatarUrl()`
在参与人列表里就是一片空白首字母。`username` 字段**保留一版**给老客户端，前端不再读它。
展示名的刷新点有两处：`AwdkLoginService.resolveUser`（每次桥接）与 `CollaboratorAdmission`
（每次名录回查，用 `DirectoryReply.account().displayName`），共用唯一写入点
`UserService.refreshDisplayNameFromWebsite`（**非空且不同才写，username 一个字不动**）。
`CloudSyncService.proxyMembers` 透传不改。
护栏测试：`service/ProjectMemberAvatarSourceTest`（真 service + 真 controller 跑 getMembers 四条）、
`service/account/AwdkLoginServiceTest` 的展示名三条、`service/collab/CollaboratorAdmissionTest` 的刷新两条。
桌面侧的编辑入口与同步落点见 ref/licensing-billing/identity-display.md「身份展示」一节。

## 协作历史（2026-09-14，dev-board#623/#624/#625，spec `docs/superpowers/specs/2026-09-14-collab-history-git-parity-design.md`）

把「程序员在 IDE 里的 git 体验」逐条翻成律师的词：一份统一历史、任意两版对比、署名跨机器对得上、
「谁在什么时候动了这份案卷」的旁白。界面零 Git 术语的纪律一字未松。

**`VersionAuthorResolver` 是提交署名的唯一出口**（`com.checkba.version`）。病根：邮箱此前有两套合成公式
（`{展示名}@aiworkdeck.local` 与 `user-{本机userId}@aiworkdeck.local`），前者改个昵称就换一个身份，
后者是**本机自增主键**——同一个官网账户在两台电脑上是两个 id，两个不同的人又常常都是 `user-1`，
「这一版是不是我交的」既漏判也误判。现在两条规则：项目已绑案件库 →
`{CloudConnection.username}@collab.aiworkdeck.local`（`awd_xxx` 是官网账户在案件库侧的账号名，
跨机器稳定、跨人唯一）；未绑定 → `{本机 username}@local.aiworkdeck.local`。
**域名本身是判据**：`isSelf()` 先比邮箱，只有这两个新域才可信（`isAccountScoped`），
旧公式的存量提交回落比署名——历史永不重写（地雷 #1），存量只剩这一条线索，
不能因为比不准就对全部旧历史一律判否。**回落这一侧比的是「我历史上用过的全部署名」**
（dev-board#647，`SelfIdentity.aliases`）：当前展示名、本机 username（那阵子 `signatureName`
还取用户名）、案件库账号名 `awd_xxx`、官网账户展示名（`AccountService.currentDisplayNameOrNull`，
字段注入、缺席就少一条别名），外加旧公式邮箱 `{name}@aiworkdeck.local` 的 name 部分。
理由是真机上同一个人的 6 版新稿跨了三个年代的署名（9 月 10 日前是 `luzhiwei`，11 日起是
「陆知微」），只比当前展示名就会把自己的旧署名数成几个同事，顶栏说「陆知微等 3 人交了新稿」。
**放宽只作用在「是本人」这一侧**：新域邮箱那一支直接 return，同名的另一个账户不会因为别名多了
就被认成我；`user-{本机userId}@aiworkdeck.local` 的本地部分**绝不当别名**——「两个不同的人都叫
`user-1`」正是这套邮箱当初被换掉的病根。「我是谁」是一份 `SelfIdentity` 快照，
`/history` 一页与 `describeRemoteAhead` 那趟 200 版各只算一次（别名要查几次库、读一次 account.json）。`sanitize()` 对非 ASCII 用户名**丢掉不安全字符再补一段
原值 SHA-256 前 6 位**，不是逐字换 `-`：后者会让所有三字中文名都变成 `---@local.…`，
把两个同事判成同一个人。名字一律走 `UserService.signatureName`。

**署名的「写入」与「显示」是两件事，出参侧再翻一道**（2026-09-14 收尾）：写进 Git 的作者名是
`UserService.signatureName`，也就是**提交那台机器上的本机展示名**——单机模式下那是哨兵「本机用户」，
于是两个不同的同事在提交历史里显示成同一个人，而同一屏的协作事件行（「律师乙 交了稿」）取的是
案件库账户的展示名，一屏两种叫法。修法只动出参：邮箱是 `xxx@collab.aiworkdeck.local` 时，
拿 `xxx`（案件库账号名）去案件库参与人表换展示名，**命中才换、未命中原样保留 git 署名、本人那一行
不走特例**。唯一入口 `VersionAuthorResolver.preferredAuthorName(entry, remoteNames)` +
`collabUsernameOf(email)`；字典由 `CloudSyncService.remoteDisplayNames(projectId, allowFetch)` 提供
（按项目的内存缓存，TTL 10 分钟，**空表也缓存**——案件库连不上时不能让每次 120 秒轮询都重试一趟；
`proxyMembers`/`ensureRemoteUserId` 拿到成员表时顺手回填）。**`allowFetch` 只有 `describeRemoteAhead`
传 true**（案件库确实领先了、这句话非说清是谁不可），`/history`、`/timeline`、`/drafts/{id}/timeline`
一律传 false——读列表不该为一个名字卡在一次网络请求上。`VersionEntry.withAuthorName` 只在出参侧用，
Git 对象一字节不碰（历史永不重写，地雷 #1）。**`self` 仍然只按邮箱/别名判，不受这道翻译影响**：
护栏 `HistoryEndpointTest.remoteDisplayNamesReplaceTheGitSignature` 同时断言换名之后 self 不变。
**判为本人、且案件库那边也没有我的名字时，`/history` 的 `authorName` 用当前 `signatureName`
顶掉那一行的历史旧署名**（dev-board#647，`preferredAuthorName` 的三参重载）——顺序是刻意的：
**案件库参与人表永远优先**（它是展示名的权威源，本人那一行也走同一条映射，这是本列上线时定下的
口径），只有映射没命中才轮到当前署名，否则律师会在自己的历史里看到一串当年的用户名还以为是别人。

**`X-AWD-Resolutions` 尾注**（`ProjectRepoService`）：冲突裁决的结果写进提交消息，
格式 `<path>=<MAIN|DRAFT|BOTH>; ...`，按路径排序（同一次裁决在任何机器上生成同一行文本）。
只编码会破坏这一行的五个字符（`%` 必须**第一个**换，否则二次编码；`;` `=` `\r` `\n`），
中文文件名原样留着——律师把仓库 clone 出去用 `git log` 是能读的。
干净合并**不带**这条尾注。三个写入点共用 `commitMergeResolution(projectId, message, resolutions, …)`：
`WorkSessionService.completeSessionMerge`（结束工作撞车裁决）、`WorkSessionService.completeAdopt`（采纳裁决）、
`CloudSyncService.completeCloudMerge`（取回最新稿裁决）。
**MAIN/DRAFT 在三个语境里指向的物理侧不同**，读这条尾注时必须带上语境——方向表见上方
「三语境冲突判定链」，尾注里只有裸的 MAIN/DRAFT，它自己说不出「我这边」是哪边。
读侧 `parseResolutions` 回 `VersionEntry.Resolution(path, kept)` 列表。

**`cloudStatus(projectId, userId)` 的 remoteAhead 四个键**（`CloudSyncService.describeRemoteAhead`）：
`remoteAheadCount`（案件库领先几版）、`remoteAheadAuthors`（去重作者名，**最多 3 个**，新的在前）、
`remoteAheadAuthorCount`（去重作者**总数**）、`remoteAheadBySelf`（**全部**都是我才为真——
掺进一版同事的，界面就该说同事的名字）。**去重前先把 `isSelf` 为真的那些归并成一个「本人」**
（dev-board#647）：本人不管用过几个旧署名都只占 `SELF_AUTHOR_KEY` 那一格，显示成我现在的署名；
哨兵键与真名分开，恰好与我同名的同事不会被并进来（护栏
`CloudStatusAuthorsTest.aColleagueWhoHappensToShareMyNameIsStillSomeoneElse`）。四个键都只在 `remoteAhead` 为真时出现，
且统计失败时一个都不给（`remoteAhead` 与整条状态照常回，见那个方法的注释）：
这是一个常驻状态指示，为一句更准的话把云端状态打成 500 比笼统的「同事交了新稿」糟得多。
**缺席即降级**，不是错误——老服务端不回这几个键，前端 `collabWording.js` 落回旧那句话。
量纲上限是 `REMOTE_AHEAD_WALK_CAP`（200）这一趟 walk。单参重载 `cloudStatus(projectId)` 是
userId 未知时的纯 ref 快照，`remoteAheadBySelf` 恒 false（不谎称是本人）。
`VersionController.putSyncCounters` 把这四个键连同 `ahead`/`behind` 转发进 `/version/history`。

**`GET /version/history`**（`VersionController`，spec §2.4）= 程序员那份 `git log --graph --all`。
一次给回 `{enabled, head:{branch, draftName}, entries[], nextCursor, ahead, behind, remoteAhead*}`。
四类 walk 根（`historyRoots`）：主线、每个 ACTIVE 稿的分支、`origin/master`（案件库）、`HEAD`（本机）；
解析不出的根由 `ProjectRepoService.history` 自己跳过。筛选 `HistoryQuery{limit, cursor, author, relPath, q, from, to, includeAuto}`：
`author` 匹配作者邮箱**或**展示名（整串比，不模糊）、`q` 是标题/完整消息的子串、
`from`/`to` 只写日期时按**本机时区**理解成那一天的起止（按 UTC 切会把当天早八小时切到前一天）。
未开版本记录回 `enabled:false` + 空列表、HTTP 仍 200（同 `/timeline` 的早退口径，否则引导页显示成「读取失败」）。

**`ProjectRepoService.history` 的 RevFlag/TOPO 依赖**：`RevSort.COMMIT_TIME_DESC` + `RevSort.TOPO`
两个都要开——TOPO 保证每个父提交排在它全部子提交之后，这既是泳道图能连上线的前提，
**也是两个 `RevFlag` 能正确传播的前提**。`remote` 位（「同事交了、我还没取回」）的算法是：
案件库那条线的尖端点 `AWD_REMOTE`、本机各线的尖端点 `AWD_LOCAL`，`RevWalk.carry` 让旗标顺父边带下去，
拿到 REMOTE 却没拿到 LOCAL 的就是本机走不到的。这比「先把本机历史整个 walk 一遍收进 Set 再比对」
便宜一趟完整历史。分页游标是上一页最后一行的 sha；游标那一页尾巴上可能还跟着几笔已折进上一行的
自动存档，下一页要 `swallowAutos` 原样跳掉，否则同一笔会在两页里各算一次。
`HISTORY_MAX_SCAN`（20000）防「筛选把所有行都排除掉」时把整部历史走穿。

**折叠自动存档时必须保住「稿」那几条线的尖端（`HistoryRoot.keepTip`，桌面端 v0.44.1 真机 B1）**——
一稿的全部内容可能只有一笔自动存档（另起一稿 → 在稿上改了文件 → 回到主线，还没结束工作）。
默认折叠把这唯一一笔折进别的行，于是**整条线从提交历史里消失**：`refs` 标签只打在尖端那一行上，
那一行没了，标签与泳道分叉一起没了，律师会以为这一稿丢了（切回稿时左栏版本面板还看得到那笔存档，
更像是数据丢了）。更糟的是那一笔会顺延成**主线上另一条提交**名下的「自动存档 N 次」。
修法不是全局开 `includeAuto`（那会把每一段工作的几十笔存档全摊给律师）：
`historyRoots` 只给**稿**那几条根带 `keepTip=true`，`history()` 收成 `keepTips` 集合，
带标签的那一笔照常成行（标签与折叠计数都落在它身上），后面更旧的存档折进它。
`ProjectRepoService` 仍然不认识「稿」——它只认这个开关，业务语义留在 `VersionController`。
**主线与「本机」刻意不给这个开关**：它们尖端之外总还有别的版本撑着，折掉尖端只少一个标签、
不会整条线消失；给了反而会让「还没收尾的这段工作」那笔存档天天顶在列表第一行
（护栏 `HistoryEndpointTest.foldsAutosavesIntoTheRowAbove` 钉的正是这条现有行为）。
两条新护栏：`draftWhoseOnlyCommitIsAnAutosaveStillShowsUp`（标签在尖端、parents 连得上分叉点、
初始版本不背这笔计数）、`draftWithSeveralAutosavesShowsOnlyItsTip`（只尖端成行、其余折进它）。
**遗留缺口**：主线/本机的尖端恰好是一笔自动存档时，那一行的「主线」「本机」标签仍然跟着折走
（线本身照常可见，只是没有标签）——与上面那条刻意的取舍是同一个取舍，要动请另开卡。

**`GET /version/compare?from=&to=`**：任意两版之间的文件清单，两个入参可以是任何引用或 sha，
`.awd/` 照例滤掉。**两个入参必须过 `commitExists` 而不是 `resolveRef`**——JGit 的
`Repository.resolve` 对一个**格式合法但库里根本没有**的完整 sha 会原样把 ObjectId 还给你
（它只做解析、不做存在性检查），要等拿去 diff 才炸成技术档异常，律师看到的是通用的
「操作失败，请重试」。`commitExists` 对缺对象/类型不对回 false，其余异常照常上抛
（那是仓库本身出问题，不该被说成「找不到这一版」）。

**`HistoryTypeClassifier` 与消息模板是硬耦合的，改模板必改分类器**：七类
`initial/session/pull/adopt/revert/auto/upgrade` 靠**提交标题字符串匹配**认出来，
不是新加尾注——历史永不重写，而律师最想看清类型的恰恰是既有历史，提交消息是那些提交身上
唯一可用的线索。生成侧都是 `LangText.of(zh, en)`，**同一个仓库里可能同时存在中英两种写法**
（提交时界面是什么语言就写什么），所以每条都认两个字面量。五个生成点：
`ProjectRepoService.init`（初始版本）、`WorkSessionService.prepareRemoteRepository`（升级版本记录格式）、
`WorkSessionService.revertTo`（退回到早先的版本）、`WorkSessionService.adoptMessage`（「采纳：」前缀）、
`CloudSyncService.cloudMergeTitle`（取回最新稿）。判定顺序有意义：**先按消息认出这五种具体动作，
再退回 `X-AWD-Kind`**——「初始版本」「退回」身上的 kind 都是 `session`，先看 kind 会把它们
一律归成「结束工作」。`HistoryTypeClassifierContractTest` 真的去调生成侧产出消息再来分类，
谁改了文案没改这里，那条测试当场转红。

**前端「提交历史」标签页**：`frontend/src/components/version/CommitHistoryTab.vue` +
三个纯函数模块（`utils/historyRows.js` 说人话、`utils/historyGraph.js` 画泳道、`utils/mergeMembers.js` 去重），
标签管道见 `ref/sidebar-shell/workbench-tabs.md` 的 `commit-history` 一条。
