# version-control / 记忆的 Git 同步

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

**记忆 Git 同步 `backend/src/main/java/com/checkba/version/memory/`（Phase A，2026-08-06，5 类 + 1 实体）**

- **红线：记忆用独立 Git 仓库，绝不进项目文档仓库主线**（否则退回版本连记忆一起退回、AI 落记忆弄脏律师时间线/孵出幽灵工作段、MERGING 裁决窗口冻结记忆同步、采纳并集语义需全部重新论证）。仓库拓扑：`repos/user-{userId}-memory.git`（user/global 作用域，owner-only）+ `repos/project-{id}-memory.git`（project/file/conversation 作用域，复用项目成员权限）。
- `MemoryRealm.java` —— repoKey ↔ 领域（本机哪些 memory_entry 行属于这个仓库）的解析与作用域映射。repoKey 是**本机**领域标识，远端指向哪个仓库由 `MemoryRemote.url` 全量给出，两者不要求同名（跨机器数字 id 无意义，地雷 #27 同款纪律）。
- `MemoryRepoService.java` —— 按 repoKey 寻址的 JGit 薄封装（init 空仓不落提交/commitAll/fetch/push/mergeBase/diffNameStatus/readBlobAtCommit/hardResetTo/commitMergeWithSecondParent）。**刻意不与 `ProjectRepoService` 共用**：把 gitDir/锁签名按 repoKey 泛化会 churn 整个布满护栏的 version 包换不来行为收益，记忆合并策略也完全不同（逐文件 LWW 全自动，从不停留在 MERGING）。remote 不落 git config，URL/凭据每次从 `memory_remote` 表现取。workTree = `repos/memory-worktrees/{repoKey}`，**可弃的物化区**——每轮同步开始 `hardResetTo(HEAD)`，杜绝陈旧工作树把已推进的历史提交回去。
- `MemorySyncService.java` —— 同步编排（per-repoKey `ReentrantLock`，`runLocked` 供 GitHttpController 的 memory receive 共用）。循环：重置工作树 → fetch → 整合（快进或 `lwwMerge`）→ 按差异回灌 DB（`importChanged`，只处理变化路径——本机已删而远端没动的行不会被机械复活）→ 导出（`exportRealm`：uid 懒回填 + DB→文件 + 「仓库有 DB 无」的活文件墓碑化）→ commit → push（被拒 → 再整合一轮重推一次 → 仍不成置 `pendingUpload`）。写侧触发：`MemoryPipelineService.onConversationTurnCompleted` 末尾 `onMemoriesTouched`（防抖 30s，只对已配置远端或已有本机仓库的领域生效）；读侧 `@Scheduled` 轮询（`memory.sync.poll-ms`，默认 5 分钟）。网络失败纪律照抄 CloudSyncService：置 pendingUpload 绝不外抛。
- `MemoryFileCodec.java` —— `{scope}/{uid}.md` 编解码：YAML front-matter（snakeyaml，SafeConstructor——远端内容不可信）+ 正文=memoryValue。时间用 epoch 毫秒（LocalDateTime 跨时区会错序）。`semanticallyEquals` 忽略时间戳——**防乒乓不变式**（见下方地雷 #36）。
- `MemorySyncController.java`（`/api/memory-sync/{repoKey}/*`）—— 自填 remote 最小端点：status/remote(POST/DELETE)/sync。鉴权：user 仓 owner-only，project 仓成员读 + 写权限写、拒 CLIENT。**没有桌面配置 UI**：admin 页原来的「记忆同步」面板（nav key `memory`，两张卡=用户记忆仓 + 最近案卷记忆仓）随 dev-board#440 整块撤掉——那是第二处「手填内部地址」的面。端点与 `memory_remote` 表一字未动，自建用户直接调 `POST /api/memory-sync/{repoKey}/remote`（配方在 `deploy/web/README.md`）；`api.js` 的 `getMemorySyncStatus/setMemorySyncRemote/removeMemorySyncRemote/syncMemoryNow` 四个包装保留但暂无界面调用方（函数上方注释已自陈，别当死代码清掉）。**凭据只写不读**：status 只回 `secretMasked`（末 4 位打码），POST 时 secret 留空=沿用已存令牌而非清除（清令牌走 DELETE 断开后重配），护栏 `MemorySyncControllerCredentialTest`。
- `GitHttpController` 路由已泛化：`/git/{repo}.git` 的 repo 位纯数字=项目文档仓库（v2 行为一字未动）、`user-{id}-memory`/`project-{id}-memory`=记忆仓库（`parseRepoName`，其余 404）。记忆仓库**没有 prepare-remote 流程**：鉴权通过后首次访问自动建空仓等首推；receive 无 pre-receive 守卫（从不 MERGING、工作树无用户编辑），post-receive `ingestPushedMemory` 把 push 差异回灌服务端 DB（尽力而为）。`GitAccessService.authorizeUserMemory`：user 仓 owner-only，不咨询成员服务。
- 数据模型：`MemoryEntry.uid`（36 位 UUID 列，存量行由导出懒回填，跨机器只认 uid）；`MemoryRemote.java`（repoKey 唯一 → url/username/secret/pendingUpload/lastSyncAt，凭据本地保存，只用 fetch/push）。删除用墓碑（front-matter `tombstone: true`）不删文件；向量嵌入不进 Git，回灌走 `MemoryManager.saveMemory` 由现有机制重建。

## 已知地雷（节选）

35. **记忆同步的防乒乓不变式：文件↔行的比较必须先比语义、后比时间**（Phase A）——回灌落库会触发 JPA `@PreUpdate` 把 `updatedAt` 推到当前时刻，只按时间戳判断的话：A 导出 → B 回灌（B 行时间变新）→ B 导出「只有时间戳变了」的新文件 → A 回灌 → A 时间又变新……两台机器永远互相「更新」、每轮同步都产生新提交。`MemoryFileCodec.MemoryFileData.semanticallyEquals`（忽略 createdAt/updatedAt）是这道闸：语义相同就既不落库也不重写文件，时间戳只在语义真的分叉时做 LWW 裁决。改导出/回灌逻辑时不许绕过它。护栏 `MemorySyncRoundTripTest.reimportDoesNotPingPong` / `uidBackfillIsIdempotentAndRepeatSyncIsQuiet`。
36. **记忆删除只用墓碑，且回灌只处理「变化的路径」——两者共同保证删除既传播又不复活**（Phase A）——删除的检测点在**导出**（仓库有活文件、DB 领域内没有对应行 → 文件改写为 `tombstone: true`，不删文件）；回灌（`importChanged`）只吃 fetch/merge 前后 diff 出来的路径，本机已删而远端没动的文件不在 diff 里、不会被机械复活成新行。**顺序是硬约定：一轮同步内先整合回灌、后导出**——反过来的话，远端新增的条目会在回灌前被导出阶段误判成「本机已删」而墓碑化。LWW 合并里墓碑对编辑无条件胜（同 uid 重建必然拿到新 uid，不存在合法的墓碑复活场景）。护栏 `MemoryLwwMergeTest.tombstoneBeatsEvenNewerEdit` / `deletionPropagatesWithoutResurrection`。
37. **`MemoryEntry.onCreate` 已改为保留预置时间戳**（Phase A）——`@PrePersist` 原来无条件 `createdAt = now()`，回灌远端条目会把原始创建时间抹成导入时刻（跨机器 LWW 与时间衰减排序双双失真），现改为 null 才补。影响面：任何**预置了** createdAt/updatedAt 再 save 的新建路径现在会保留预置值（常规路径两者皆空，行为不变）。写新的记忆构造代码时别再依赖「save 会帮我盖时间」。
