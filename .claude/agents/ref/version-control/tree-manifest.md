# version-control / 文件树清单 .awd/tree.json

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 核心契约（节选）

**文件树清单 `.awd/tree.json`**：`ProjectTreeManifestService.MANIFEST_PATH`。存在理由——数据库才是文件树真源（软删除不动磁盘文件，改名失败时数据库仍可能已改名），单靠磁盘文件跟踪不出一个版本的完整目录结构/排序/回收站状态。`TreeManifest.CURRENT_VERSION`（v2 起为 `2`，`capture()` 恒产出当前版本，见下方「清单 v2 归一化策略」）。每次 `commitNow`/`revertTo` 都会重新 `capture()` + `writeToWorkTree()`，保证清单跟随每一笔提交。

**清单并集（`unionApply`）与同步（`applyToDatabase`）的语义区别**：两者共用同一个新建/更新节点的内核，`syncDeletions` 参数是唯一开关。`applyToDatabase`（同步语义）用于退回/切线/开稿——这些场景里"目标状态"就是唯一真相（要切到的那条线的那个版本），所以对目标清单里不存在的节点做**删除同步**（标回收站）。`unionApply`（并集语义）只用于采纳——因为采纳是在合并**两条已经分叉的线**，`syncDeletions=false`，即"稿清单没有的节点"不会被同步删除，而是与数据库现有清单取并集（只加不减）。选并集而非同步的理由：如果按同步语义处理，稿在分叉期间对主线新增的文件（稿的清单里天然没有）会被误判成"该删除"而进回收站——采纳一稿不应该销毁主线自己在分叉期间产生的内容。`unionApply` 另有一条现实校验：稿清单里的 `filePath` 在合并后工作区不存在、而数据库现值存在时，保留数据库当前的 name/filePath/parentId（主线改名/移动胜出，git 已经这么合了，数据库跟随磁盘现实）。

**根级文件缓存区不跟清单走（dev-board#1021）**：`__staging_area__`（`ProjectFileService.isRootStagingFolder`）是工作台每次打开懒建的运行时结构，不是版本内容。`capture()` 照常把它写进 `.awd/tree.json`（它名下的文件要靠它当父节点），但 `apply()`（同步与并集两种语义）对它三不做：清单里没有它时不软删（目标版本常早于它出生，旧行为是每退回/切一次版本回收站就多一个空壳、工作台再懒建一个新的）；已有的缓存区行不照清单改存废/改名（复活回收站里的旧壳会多出第二个活缓存区）；清单里记着的旧缓存区行已被彻底删掉时不新建，`remap` 到当前活着的那个，名下文件挂过去。护栏 `TreeManifestStagingTest`。

**清单 v2 归一化策略（`normalizeV2`，`ProjectTreeManifestService.java:279`）**：v2 清单的身份是稳定 `uid`（UUID），跨机器可用；v1 的四个本机字段（`id`/`parentId`/`filePath`/`userId`）在 v2 节点里恒为 `null`（`capture()` 落盘时就没写，见下方已知地雷）。`apply()`（`applyToDatabase`/`unionApply` 共用内核）拿到 `manifest.version() >= 2` 的清单时，先过 `normalizeV2` 把它「翻译」成 v1 形状再喂给同一套 `topoSort`+落库逻辑：按 `uid` 在本机 `ProjectFile` 表里找同 `uid` 的行取其真实 `id`（找不到就分配互不相同的合成负数 `id`，走「清单有、库无」的新建路径，`IDENTITY` 生成真实 id 后 `remap` 修正子节点 `parentId`——v1 既有机制照抄不改）；`relPath` 加回 `projects/{id}/` 本机前缀还原成 `filePath`；`author`（用户名）三级回退解析本机 `userId`（`byUsername` 命中优先，其次沿用本机同 `uid` 行的 `userId`，都没有退到项目所有者）。**`normalizeV2` 完全不读传入节点自己的 `n.id()`/`n.parentId()`/`n.filePath()`/`n.userId()`——这四个字段即使非空也被无条件忽略**，只有翻译后重新计算出的值才会真正落库。
     每个节点必须带非空 `uid`（`capture()` 自产的清单必回填不会触发，但 `.awd/tree.json` 是仓库里外部可编辑的文件——缺 `uid` 显式抛 `VersionException`，不静默按空字符串互相覆盖丢数据）。

**union 复活语义收紧——三方基线感知（v2 Task 7 的「无法区分」裁定已被否决，见下方新裁决）**：`endSession`/`adoptDraft`/`updateFromCloud` 等真合并收尾时都调用 `manifestService.unionApply(projectId, theirs, base)`（`theirs` = 对方那一侧此刻的清单，`base` = 合并前双方 tip 的**合并基线**清单）。v2 Task 7 曾裁定「服务层结构上无法区分'机械复活'与'对方真的救回来了'」，选择不加保护——但这会把律师在这段工作/这一稿里**亲手**软删的文件，在干净合并后又复活回文件树，2026-07-31 被用户否决。三方基线打破了这个僵局：只有当**对方相对合并基线真的做过复活动作**才允许复活，判定矩阵（按 `uid` 匹配，`ProjectTreeManifestService.reviveAllowed()`）——
  1. 基线里该节点是 `deleted`、对方清单是 `active` → 对方真复活了 → 允许。
  2. 基线里**没有**该节点（对方新增，比如稿上新建的文件在切回主线时被清单同步机械软删）→ 允许——这是 v1 就有的关键场景，必须保留，否则「稿上新建文件采纳时复活」会跟着回归。
  3. 基线里该节点也是 `active`（对方没动过删除状态，只是清单陈旧）→ **不复活**，保留本方的回收站状态——这正是本条要堵的口子。
  4. 基线不可得（`base` 为 `null` 或 `version() < 2`，跨不出 `uid` 身份的旧历史分叉点）→ 回退 v1 行为（允许复活）——保守兼容，升级期不炸。

  `base` 由三个调用点各自算出（`ProjectRepoService.mergeBase(projectId, refA, refB)`，标准 JGit `RevFilter.MERGE_BASE`，解析不出或无公共祖先返回 `null` 不抛异常，口径同 `resolveRef`）：`WorkSessionService.completeSessionMerge` 传 `mergeBase(合并前主线 tip, 这段工作的分支)`；`WorkSessionService.completeAdopt` 传 `mergeBase(合并前主线 tip, 稿 tip)`；`CloudSyncService.completeCloudMerge` 传 `mergeBase(合并前本地 tip, 云端 tip)`。三方基线只收紧「`deleted → active`」这一半；「`active → deleted` 绝不发生」的既有并集守卫（`maySoftDelete`，防机械软删标记污染）一字不动，两条守卫独立生效，见 `applyAttributes()` 的 `maySoftDelete`/`mayRevive` 两个参数。

  `unionApply` 保留两参版本（`base` 隐式传 `null`，委托三参版本）——v1 语义原样不变，`TreeManifestSyncTest.unionApplyRestoresFromRecycleBinButNeverSendsAnActiveRowThere` 是它的护栏，护栏测试 `UnionReviveGuardTest`（`handDeletedFileSurvivesSessionEndMerge` 是被否决场景的直接回归；`draftCreatedFileStillRevivesOnAdopt` 是 v1 关键场景不回归的回归；`genuineReviveByPeerIsApplied`/`twoArgUnionApplyKeepsV1Semantics` 分别钉矩阵与两参路径）。

## 已知地雷（节选）

27. **清单 v2 节点的本机字段（`id`/`parentId`/`filePath`/`userId`）必须为 `null`，任何新的清单生产者都不能填它们**——现状 `capture()` 是清单唯一的生产者，落盘时这四个字段就是字面 `null`；`normalizeV2()` 读取时完全不看这四个字段（只认 `uid`/`parentUid`/`relPath`/`author`），所以**现在**填了非空值也不会被信任、不会造成实际后果。风险在于**未来**：如果哪天新增第二个 v2 清单生产者（比如某种导入/合并优化），图省事直接抄本机 `ProjectFile.id` 填进去，而某次重构又想当然地加一条「`n.id()` 非空且本机能查到就直接信任、跳过 `uid` 查找」的快路径——这就会在另一台机器上把本机毫不相干的一行数据错配上去（同一个数字 `id` 在 A 机器和 B 机器指向完全不同的文件，是纯粹巧合的碰撞），这正是「幽灵匹配」的意思：看起来命中了、其实命中的是不相关的行。守住的办法是纪律而不是校验——v2 清单的身份只认 `uid`，本机数字 id 永远是派生值、永远现算，不作为输入可信。
