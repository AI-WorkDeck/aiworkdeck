# 账户注销的执行、无主项目与署名（dev-board#2715）

登记规则（每张表怎么处理）见 `account-deletion-registry.md`。这里写流程、开关和不能破坏的约束。代码在 `service/account/`。

## 流程

`AccountDeletionService` 是应用内注销、官网通知和官网已注销账户清单（都在 `SignInChangeService`）共用的唯一实现；进度只记在 `account_deletion_job`（`AccountClosureRegister`）。

`PREPARING`（问官网之前，什么都没删）→ `ACCEPTED`（官网已受理）→ `REGISTERED`（登录作废、账号行已删）→ `RUNNING` / `BLOCKED` / `NEEDS_REVIEW` → `ONLINE_DONE`。官网明确拒绝写 `ABORTED`。

- `PREPARING` 和 `ABORTED` 不算已登记注销。官网结果不明时停在 `PREPARING`，不删任何东西。
- 登记账号时本人负责的项目先一律置 `UNVERIFIED`，提交后再判归属（`settle`），判归属不删东西，也不受执行开关影响。本人的定时交办和同事在这些项目上的定时交办同时暂停（`ACCOUNT_CLOSED` / `NO_OWNER`）；引擎开跑前也查一次负责人，不预留额度。
- 服务器回 `code: 0`、`data.status: "PROCESSING"`、「已受理，正在处理」；只有桌面本机账号回 `DONE`。旧客户端靠 `code: 0` 退回登录页，不能改。
- 请求体可带 `confirmedProjectIds`：本人确认「没有别人参与过」的项目。没确认的进待核，不自动删。
- `checkpointJson` 只放编号、对象定位符和步骤标记，不放正文和密钥值。
- 网页请求从头到尾共用一个持久化上下文，`REQUIRES_NEW` 也不会换新的。问官网前后要各开事务时，后一段先 `entityManager.clear()` 再取锁，否则拿到的是旧行，报乐观锁冲突。直接调服务的测试测不出来，要走 `webAppContextSetup`。

锁顺序：`AwdkLogin.exclusively` → 项目仓库锁 → 记忆仓库锁 → 账号行（id 升序）→ `account_deletion_job` → 项目行。持行锁时不出网。

## 执行器

`account.deletion.execution-enabled` 默认关，只管 `AccountDeletionExecutor`，开了还要配 `account.deletion.ledger-file` 才会删；登记、停登录、无主禁写、判归属始终生效。上线后只向前修：旧 JAR 不认识无主禁写和注销登记，不能退回。

- 顺序：个人文件 → 个人行 → 自己的会话 → 访问入口 → 账务 → 记忆 → 共享内容（等记忆）→ 反馈 → 设置 → 项目 → 存储对象（等个人文件和行）→ 录音中转件（等项目）。一步失败记 `BLOCKED` 和异常类名，下轮重试，不挡别的步骤。
- **认不出是谁的就不删**：不在本人前缀下的文件、早于账号创建的对象、早于案卷或不在本人名下的插件材料、按编号对不上 UID 的留底，记进 `left` 并转 `NEEDS_REVIEW`。旧案卷编号会被新案卷重新用到，绝不能只凭编号删 `orphaned`。
- 头像按 `avatars/<编号>[_<毫秒>].<扩展名>` 列目录找，早于账号创建的留给人核。`/api/user/avatar/{文件名}` 在账号行不在时直接回 404，不等文件删掉。
- 本人的手机备份不论是否在 30 天保留期里都立即删。
- 对象存储先查桶版本控制，只有从未开启过才删；查不到或开过就 `BLOCKED`。删后读回确认。账号需要「读版本控制状态、列分片、终止分片」三项权限。
- 需要 `awd.storage.quarantine.enabled` 开着才删项目；隔离记录读不出也不删。
- 账务行只清正文，不删费用列；复查日见登记清单。
- 设置：只删登记时记下指纹的本人凭据。机器级的键（`price.agreed.*`、`vault.local_ai_seen` 等）不动。
- 团队知识库、项目里的会议和转写同意，不因某个成员注销而删。

## 无主项目

`Project.firmId`、`ownerState`、`ownerRevision` 只由服务端写。`ProjectOwnershipGuard` 判断负责人是否有效：`ownerState` 非 `ACTIVE`，或为空而账号已不在，都算失效。注销后 `project.userId` 不改成空，所以**不要拿 `project.getUserId()` 直接当负责人**。

- `ProjectWriteGate`、`countWithoutOwner` 和 `ProjectOwnershipGuard` 三处口径必须一致。
- 读和下载照常；项目记忆也照常读，不查余额、不补建索引和空间；会增加云端数据的动作全部拒绝，错误带 `reason: "project_ownerless"`。清理走 `hasCleanupPermission`。旧负责人一律无权。
- 新的写入口走 `hasWritePermission`。漏掉的由 `ProjectWriteGate` 在插入带 `projectId` 的行时兜底；无主时仍须能写的表要列进它的 `WITHOUT_OWNER`。列进 `ProjectDeletionRetention.KEPT`（删案卷时保留）不等于无主时能写，两份名单分开看。它不拦更新，更新和删除的路径要自己接守卫（`requireActiveOwner`）。只查读权限的写接口由 `ProjectReadOnlyEndpointsTest` 列出，新增的要么补检查，要么写明理由。
- 桌面端不受影响。
- 律所归属用 `LawFirmAuthority.firmOf`（四种结果），不要用会把「查不到」和「不属于律所」混在一起的 `current()`。普通云端没配名录时，有官网绑定的账号一律进待核。

## 接手、指定与邀请

唯一实现是 `ProjectHandoverService`（`ProjectHandoverController`）。三种方式最后都走 `change()`，不要另写改 `project.userId` 的路径。

- **接手**：项目无主、没有 `firmId`，本人是有效的内部成员且能编辑；有有效管理员时只有管理员能接手。能不能由服务器算成 `Standing.canClaim`，界面照着画。
- **指定**：无主的律所案卷只由同一律所的管理员指定（`firmMatter`）。律所身份在事务外查名录，查不到回 503 `directory_unavailable`，不放行。新负责人必须是本所的有效成员。律所管理员可看这类案卷的成员、加人，不能改角色、移除，也不因此成为负责人；以这个身份加人时只能加为参与人，不能加自己、客户账号和正在注销的账号（所里只剩管理员一人时也一律拒绝）；项目详情读权限不放宽。
- **邀请**：负责人注销前逐个项目邀请一位能编辑的同事（`project_handover_request`，14 日有效，结束后 180 日由 `tidyInvitations` 删行）。同一项目同时只有一份待答邀请。律所案卷不能邀请。对方点同意才换人；登记注销时把本人发出和收到的待答邀请作废。
- 改动都带 `expectedOwnerRevision` 和 `confirmed: true`。版本不符回 409 `owner_changed`；「负责人已经是我且版本正好加一」当作重放，回成功。不另存请求编号。
- 对方同意邀请后，原负责人在真正注销前仍是项目成员；空间从换人那一刻算在新负责人名下；案件库的交稿令牌换新纪元，接手的那台电脑立即换绑，其他成员重新连接。
- 桌面端从云端成员名单的 `ownerState` 判断无主（负责人在任时不带这个字段）：改动留在本机并记 `pendingUpload`；`UNVERIFIED` 只说归属正在核对，不给接手按钮。
- 锁顺序在上面「流程」的项目行之后再加：`project_handover_request` → `ProjectInvitation`。收件人账号行要在发通知之前按 id 升序锁好。
- 注销页用 `GET /api/account/closure-preview` 逐个列项目：`DELETE_WITH_ACCOUNT`（须本人确认才删）、`SHARED`、`FIRM`、`REVIEW`，带可邀请的同事和最近一份邀请。注销页在官网和手机仓，本仓没有。占用读不到回 null，界面不能当成 0。官网注销前用 `POST /api/account/closure-confirmations {projectIds}` 交来本人确认过的项目，记在 `PREPARING` 行里（只留本人名下的，以最后一次为准，空清单即作废）；它不注销、不锁任何东西，之后官网的注销通知登记时沿用。
- 被邀请人在项目概览里答复（`handoverInvitation` 只随本人的项目详情 / 成员名单返回）；通知只提示，不带跳转目标。
- 部署：这一部分不能晚于无主禁写上线，否则无主项目没有人能接手。

## 登记文件、恢复后的重放与到期

运维步骤和两个文件的格式在 `deploy/backup/README.md`，这里只写改代码时不能破坏的。

- `AccountClosureLedger` 把注销和换负责人写到数据库之外（`account.deletion.ledger-file`，JSONL，同一键最后一行算数）。只写编号、时间、状态。`checkpointJson` 按白名单写（`OF_CHECKPOINT`、`OF_PROJECT`）：**重放要用的新字段得加进白名单**，不能放姓名、正文、密钥值；路径可能带姓名，`left` 只写哈希，`inbox`、`moved` 不写。状态改成 RUNNING 之前必须先 `ledger.begin()`；库里已开始删而文件不知道的，拒绝启动。文件落后别的内容属正常，不要改成比版本号。账号先删、文件后写：删账号、换负责人的事务提交后马上 `ledger.write()`，新增这类入口要照做。末尾半行只在现在的库会逐字补写它时才截掉；隔离恢复时一律拒绝启动、不动文件。
- 执行器删任何东西之前先 `sync()`；没配文件或写不进去就什么都不删。新加的删除步骤要放在这之后。
- 启动核对 `requireComplete()`：数据库比文件旧、有没做完的重放、删过东西而文件不在，都拒绝启动。桌面跳过。换负责人必须让 `ownerRevision` 加一，否则文件和核对都看不到。
- `account.restore.isolated=true` 时 `RestoreIsolation` 对全部请求回 503、不开定时任务，`AccountRestoreReplay` 每分钟补做一轮。`@EnableScheduling` 因此只写在 `RestoreIsolation` 里，不要在别处再加。它挡不住启动时就出网的代码，靠防火墙。补做走到的代码一律不许出网（本站对象存储除外），`aWholeReplayAsksNobodyOutside` 守着；用量只对已有样本的账号记本机样本。账号创建时间任一方为空都算不能确认，停下等人核；时间按库内原样存，不带时区。
- 重放走同一套删除实现（`deleteAgain` 和执行器），期限沿用原注销时间。编号要连同账号创建时间、项目 `uid` 一起对上才动；对不上就不删、报问题、不开放。
- 重放先把自增编号推到文件里最大的编号之后，两种数据库各有写法（`startAfter`）。
- 新增一张按用户记的表，`AccountPersonalData.remaining` 会一起核对，不用另写。
- `AccountClosureRetention` 读备份清单定到期日：最后一份覆盖它的备份到期后 `COMPLETED`，再过 30 日先从文件去掉、再删行。清单不完整或过旧时不动。`NEEDS_REVIEW` 不进入到期。
- 官网逐实例确认（#2970）的接口还没有；现在 `COMPLETED` 只表示本实例做完。

## 署名

`AccountNames` 是唯一出口：账号不在了就显示「已注销用户」（令牌 `identity.deleted`，20 语种）。**界面或接口要显示存下来的姓名、用户名、版本作者时都经它**，不要直接返回快照列。

- 只在服务器端替换。桌面用户表里没有云端同事，查不到不等于注销。
- 判断结果缓存 30 秒。
- 只按账号编号替换，不按姓名全文替换（会误伤同名的人）；没有编号的自由文本姓名不改。
- 不改写 Git 历史和律所审计的库内值（后者有哈希链），只换显示。快照列由执行器改成哨兵值。

## 测试

`ProjectHandoverTest`、`CloudOwnerlessTest`、`AccountDeletionExecutorTest`、`AccountClosure*Test`、`AccountRestoreReplayTest`（PostgreSQL 版用 `pg_dump` / `psql` 真备份、真恢复，要本机有 `initdb`）、`RestoreIsolationTest`、`ProjectOwner*Test`、`ClosedAccountNamesTest`、`ProjectReadOnlyEndpointsTest`、`DeletionPolicyRegistryTest`、`ProjectDeleteCoverageTest`。
