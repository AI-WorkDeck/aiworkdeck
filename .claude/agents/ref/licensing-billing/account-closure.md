# 账户注销的执行、无主项目与署名（dev-board#2715）

登记规则（每张表怎么处理）见 `account-deletion-registry.md`。这里写流程、开关和不能破坏的约束。代码在 `service/account/`。

## 流程

`AccountDeletionService` 是应用内注销和官网通知（`SignInChangeService`）共用的唯一实现；进度只记在 `account_deletion_job`（`AccountClosureRegister`）。

`PREPARING`（问官网之前，什么都没删）→ `ACCEPTED`（官网已受理）→ `REGISTERED`（登录作废、账号行已删）→ `RUNNING` / `BLOCKED` / `NEEDS_REVIEW` → `ONLINE_DONE`。官网明确拒绝写 `ABORTED`。

- `PREPARING` 和 `ABORTED` 不算已登记注销。官网结果不明时停在 `PREPARING`，不删任何东西。
- 登记账号时本人负责的项目先一律置 `UNVERIFIED`，提交后再判归属（`settle`），判归属不删东西，也不受执行开关影响。本人的定时交办和同事在这些项目上的定时交办同时暂停（`ACCOUNT_CLOSED` / `NO_OWNER`）；引擎开跑前也查一次负责人，不预留额度。
- 服务器回 `code: 0`、`data.status: "PROCESSING"`、「已受理，正在处理」；只有桌面本机账号回 `DONE`。旧客户端靠 `code: 0` 退回登录页，不能改。
- 请求体可带 `confirmedProjectIds`：本人确认「没有别人参与过」的项目。没确认的进待核，不自动删。
- `checkpointJson` 只放编号、对象定位符和步骤标记，不放正文和密钥值。

锁顺序：`AwdkLogin.exclusively` → 项目仓库锁 → 记忆仓库锁 → 账号行（id 升序）→ `account_deletion_job` → 项目行。持行锁时不出网。

## 执行器

`account.deletion.execution-enabled` 默认关，只管 `AccountDeletionExecutor`；登记、停登录、无主禁写、判归属始终生效。上线后只向前修：旧 JAR 不认识无主禁写和注销登记，不能退回。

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

## 署名

`AccountNames` 是唯一出口：账号不在了就显示「已注销用户」（令牌 `identity.deleted`，20 语种）。**界面或接口要显示存下来的姓名、用户名、版本作者时都经它**，不要直接返回快照列。

- 只在服务器端替换。桌面用户表里没有云端同事，查不到不等于注销。
- 判断结果缓存 30 秒。
- 只按账号编号替换，不按姓名全文替换（会误伤同名的人）；没有编号的自由文本姓名不改。
- 不改写 Git 历史和律所审计的库内值（后者有哈希链），只换显示。快照列由执行器改成哨兵值。

## 测试

`AccountDeletionExecutorTest`、`AccountClosure*Test`、`ProjectOwner*Test`、`ClosedAccountNamesTest`、`ProjectReadOnlyEndpointsTest`、`DeletionPolicyRegistryTest`、`ProjectDeleteCoverageTest`。
