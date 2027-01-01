---
name: version-control
description: 项目级版本记录领域。任务涉及版本记录/工作段（work session）、时间线、退回版本、丢弃工作、另起一稿/多稿并行/采纳-放弃-冲突三选一、项目 Git 仓库（com.checkba.version 包）、文件树清单 .awd/tree.json 时，先读本文档再动代码。
---

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：职责边界、工作段与稿的状态机、退回、裁决窗口、三语境方向表、通用地雷。文件地图和单个功能的说明在 `.claude/agents/ref/version-control/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 version-control.md 某一节」而这里没有时，用小节名、类名或卡号搜：`grep -rn "关键词" .claude/agents/ref/version-control/`。原「关键文件地图」「核心契约」「已知地雷」三节按主题拆开了，参考文件里标「（节选）」的就是它们的一部分；正文里的「见下方 / 见上方某契约」同样按名字搜。
- **「地雷 #N」在哪**（编号保持原样，42–46 与 60 原本就各有两条，按内容认）：1–7、20、25、26 在本文件；9、21–23 `sessions-and-drafts.md`；10、11、16–18、56 `reload-open-files.md`；12–15 `compare-and-file-history.md`；24 `panels.md`；27 `tree-manifest.md`；28、30–34、57、58 `cloud-sync.md`；35–37 `memory-sync.md`；39–41、41b `saving-and-locks.md`；38、41a、41c、41d、42–48（自动开启、关闭、删项目）、59、60 `repo-state.md`；42–46（官方案件库、加同事）、48（hutool）、50 `official-library.md`；52–55 `three-way-merge.md`；8、19、29、47（构造器）、49、51 `tests.md`。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。

**工作段、稿与版本库**

- `sessions-and-drafts.md`：在稿上结束工作、切线协议、空稿采纳、采纳前置、里程碑、AI 落版钩子、`endSession` 双路径。红线：稿绝不自动合并，稿分支守卫两处都要有；有进行中的工作就拒绝采纳；切线先停靠、差异在 checkout 之前算；`ALREADY_UP_TO_DATE` 必须整条跳过 `completeAdopt`（否则文件树被静默改回旧版）；采纳的干净与冲突路径用同一种提交方式；删分支失败不能让「结束工作」失败；AI 落版只挂在编排器 `Loop Finished` 分支，只读提问不开工作段。
- `tree-manifest.md`：`.awd/tree.json`、`applyToDatabase` 与 `unionApply`、v2 归一化、复活判定矩阵、缓存区例外。红线：清单与内容进同一笔提交；`active → deleted` 在并集里绝不发生，`deleted → active` 只在对方相对基线真的复活过才允许；v2 节点必须带 `uid`，本机字段（`id`/`parentId`/`filePath`/`userId`）恒为 `null`。
- `ai-blocked-files.md`：标记怎么进 `.awd/tree.json`、退回版本后怎么接回、版本标题里的旧文件名怎么遮。红线：律师明确改回（false）以记录为准；彻底删除前把标记按 `uid` 存进 `remembered_ai_mark`；它与本机文件夹对账的记录互不读。
- `repo-state.md`：「已开启」判据、`RepoState`、续建与重试、`VersionLifecycleService`、GC、仓库位置、忽略规则、归属校验、删项目清理、设置「存储空间」（`nav=storage`）里的「版本记录占用」与「重复占用的空间 / 省出空间」（`VersionSpaceService`，41c/41d）。红线：「已开启」只认主线引用存在；认不出的残留一律 `INCOMPLETE_UNSAFE`、不动；先验归属再用仓库（按项目 id 命名不认人）；关闭版本记录绝不 checkout、不删用户文件；忽略规则两处要分别加，不往律师文件夹写 `.gitignore`；自动开启请求先去重再派任务，监听器用 `@TransactionalEventListener(fallbackExecution = true)`；删除项目时文件、版本库和大文件对象在提交之后才删，没删成的登记在 `project_cleanup` 接着清；`awd-gc-stamp` 只在 `GC.gc()` 真的返回新包时写，不绕过 `gc.pid` 锁；占用数字只用 `diskUsageBytes`，看不了不等于没有；省出空间不删任何版本、不写工作区文件，删旧副本前必须持项目锁当场重算 SHA-256，`baseline` / `checked` 不能授权删除。
- `saving-and-locks.md`：`PathScopedRepoLock`、上传等锁与 423、增量暂存、`ProjectFileContentService`、大文件对象、残留 `index.lock`、JGit 临时文件。红线：不取消保存与版本操作的互斥，不退回全局一把锁；已有 owner 锁时不反向等 repo 锁，内容发布入口不在已有事务里调；423 只在还没写文件时回；指针形状的用户原文件必须强制编码，指针冲突只能整份选、绝不文本合并；大文件恢复走流式，不整份读进内存；分流豁免只有 `METADATA` 登记的文件，不放宽成目录；新增录音录像格式要同步扩展名表；哈希只算克隆件本身，`path == null` 绝不读工作区文件。
- `code-map.md`：`ProjectRepoService`、`WorkSessionService`、`VersionController`、`ProjectTreeManifestService` 的方法一览。红线：端点权限统一走 `requireMember()`，CLIENT 与非成员一律拒绝；吃路径的接口都要过路径校验，不自己重拼；onChangeSignal 不让保存请求拿着连接等仓库锁。
- `local-folders.md`：嵌套本地文件夹、改动信号触发点、`LocalRootWatchService`、磁盘对账通知、手机移动恢复目录。红线：对账以磁盘为真相源，应用里对文件夹做的事必须落到磁盘（否则会被当成已删除）；监听与扫描不占防抖/对账的单线程；子目录的 `.awd/` 不进父项目；`.mobile-moves/` 是未清理的原件，不删不进库；`files/changes` 长连接要排除 OSIV。
- `archive.md`：防篡改案卷归档的导出与核验（零云端依赖）。红线：签名私钥永不入包、不进日志；`SecretPathFilter` 与路径边界不能绕过；导出前先 `flushDirtyEditors`，拒绝 CLIENT；活动记录的过滤写在查询里、不取出后再丢；旧归档仍要能核验。

**界面**

- `exit-and-submit.md`：退出时检查改动、退出回执、「提交本次改动」入口、状态布局、「AI 写说明」。红线：项目里有「只用本机 AI」的知识库文件夹时，「AI 写说明」和 AI 版本工具一律拒绝（dev-board#3009）；提交前等所有编辑器真正存完，失败不提交；未结回执不能按状态快照推断已结束，重试复用原请求 ID、不新增提交；弹窗必须永远有出口；偏好经 `uniStorage`；云端箭头不与文件数相加；退出清单要纳入匿名桌面项目。
- `panels.md`：`VersionPanel`、`WorkSessionBar`、`DraftList`、时间线与节点详情、api.js 与侧栏入口。红线：稿的分叉线与合并连线已画，别按旧「有意降级」删；第一份稿只能从节点详情开；窄侧栏下按钮必须能换行。
- `compare-and-file-history.md`：`VersionCompareTab`、对比方向、「版本对比」署名、`versionText`、单文件历史、新版自带修订。红线：对比宿主只读，绝不接自动保存或保活池；`compare_document` 每个引擎实例只调一次，重试就换实例；webview 宿主始终渲染，不用 `v-show`；单文件历史不用 JGit `addPath`；两个对比入口方向不同。
- `reload-open-files.md`：文件树主动刷新、`reload-files` 链、`reloadFromBackend`。红线：版本操作后靠响应里的 `affectedFileIds` 重载，不靠 SSE，也不靠键变化；**绝不用 `closeFile` 重载**（会把旧字节存回去）；`forceActive` 只给退回；`_reloading` 期间不标脏、不上传；要同时清两个注册表；冲突采纳要并入非冲突的改写文件；AI 写操作前先过保存屏障。

**合并、历史与溯源**

- `three-way-merge.md`：`version/merge/` 包、裁决弹窗、`MergeReviewTab`、待决记录、`Resolution.MERGED`、合并尾注、两侧称呼、自动合并编排、xlsx/pptx 合并。红线：三份稿里原有的待处理修订绝不静默接受；归一口径三端逐字相同；**没有待决记录就拒绝 `MERGED`，落地时一个字节都不再写**；待决记录必须落盘；所有裁决提交都写 `X-AWD-Merge-Context`；同一条 worker 命令里比较加重放，不拆；借来的隐藏引擎在 `finally` 归还；只改格式的段合不过来要列出来；pptx 页序只在明确裁决时才重排；xlsx 写格前先清 inlineStr，否则对方的改动被静默吞掉。
- `history-and-signatures.md`：`/version/history`、泳道、折叠、`VersionAuthorResolver`、展示名、`X-AWD-Resolutions`、任意两版对比、分类器、提交历史标签。红线：写作者名只走 `UserService.signatureName`，邮箱只走 `VersionAuthorResolver`；展示侧翻译、写入侧不动，历史不回填；`user-{id}` 不当别名；只有 `describeRemoteAhead` 可以联网取名；两个版本入参过 `commitExists`；改消息模板必改 `HistoryTypeClassifier`；折叠保住稿的尖端。
- `provenance.md`：`ProvenanceService`、归属规则、自动存档折叠、缓存与预算、文件级版本身份、`version-landed`。红线：先看第一父再看第二父；「新在前」必须是拓扑序；预算在提交之后跑、绝不影响裁决提交；没开版本记录回空结果加 200；`version-landed` 独立于重载链；前端按文本对齐，不按 `key`。

**云端**

- `cloud-sync.md`：`GitHttpController`、`CloudSyncService`、连接、协作状态口径、推送与更新、`prepare-remote`、`pendingIngest`。红线：receive-pack 与本地提交同一把锁，服务器在 MERGING 时拒收 push；push 内容不可信，写磁盘或落库路径都要过校验；冲突窗口期间不 fetch；重推被拒是返回值不是异常，必须转待上传；`prepare-remote` 与自动开启同锁，空仓状态要与从没开过一致；连接按 `userId` 归属；「重新连接云端」走 `reconnectOfficial`，只有账户没变且是律师亲手点的，才连带换写门禁；建项目带幂等键；文件上传下载只认数字 id；联网步骤一律不持 `repoLock`。
- `collab-ui.md`：`CloudSyncBar`、`CollabDialog`、`InviteMemberDialog`、`CloudAcceptDialog`。红线：恰好一条连接才传 `connectionId`，否则交给后端连官方库；查人结果与错误就地显示，不走 toast；状态口径与顶栏一致；有同事或名单读不到时，「连带删除案件库那份」默认不勾。
- `official-library.md`：零配置直连、先查再确认再加入、名录与资格。红线：被拒时姓名、头像、联系方式一律为 null，绝不回手机号、用户名、userId；查人与加人共用一个限频计数；资格条件只落在 `CollaborationPolicy`；`tokenId` 缺失时整个键不下发；hutool 的 JSON 对象不直接当返回值；服务层查重不能删。
- `collab-events.md`：`collab_event` 表、事件代理、成员去重。红线：只增不改、记录失败不影响主流程；`POST` 只收 `PULLED`，不能放开；没有设备身份的不记；云端独有成员的 `userId` 必须抹成 null。
- `memory-sync.md`：记忆仓库、`MemorySyncService`、墓碑。红线：记忆用独立仓库，**绝不进项目文档仓库**；先比语义后比时间；删除只用墓碑，一轮里先回灌后导出；凭据只写不读；网络失败置待上传、不外抛。
- `client-portal.md`：客户访问码、尽调清单上云、审核状态机、门户构建。红线：访问码只放 fragment，不进查询串；签码必须经案件库，本机拒签；`DdCloudProxyFilter` 绝不调 `request.getParameter`；尽调调用一律带 `projectId`（两边 id 空间不同）；客户写权限按白名单，其余 403；客户一律不得读成员名单；被移出的客户不能凭旧码把自己加回来。
- `internal-ref.md`：插件云后端读案件库的内部口。红线：四道闸缺一不可且一律裸 404；开关与密钥分开；回环只认 IP 字面量；正文不落盘、不入库，日志不记正文与路径；业务失败与传输失败两档不混。

**验证**

- `tests.md`：本领域单测清单、三方合并单测、J9–J14 e2e 的跑法与坑、测试自身的地雷。红线：J11 没给 `APP_E2E_JAR` 会 skip，不算绿；测试用裸仓一律关 `receive.autogc`；同一棵树不并行跑两个 `mvn test`；改 `AgentOrchestrator` 构造要同步 `EvalHarness`；测试资源里不放根级 `schema.sql` / `application*`；清存储根用 `ProjectStorageResolver.resolveConfiguredPath`。

# 版本记录 领域地图

职责边界：给每个项目建一个后台 Git 仓库，把「开启版本记录后律师的每一次动作」记成一条对律师不可见的版本历史，界面上只讲「工作」「版本」「稿」「退回」，不出现任何 Git 术语。第 2 期已落地内容对比（「和上一版对比」，桌面 docx 走修订稿、其余走文本红绿对比）与重要版本标记；第 3 期已落地多稿并行——从任意版本另起一稿并命名、主线与稿之间随时双向切换（两线内容与文件树完全隔离）、采纳一稿（冲突时逐文件三选一，可先对比再选，可中止且两边无损）、放弃一稿。spec 第 0-3 期（v1）全部落地。**版本记录现在默认开启（dev-board#438，2026-09-05）**：新建项目之后与存量项目第一个变更信号时各有一个自动触发点（`VersionLifecycleService`），带大文件夹护栏与持久化 opt-out，配套 `POST /version/disable`「关闭并删除历史」。**v2（云端仓库与多人协作）已落地并入本领域文档**：项目可共享到团队服务器（真实 git smart-HTTP 协议，`GitHttpController`/`GitAccessService`）、同事凭设备令牌接入并双向同步（`CloudSyncService`/`CloudController`）、结束工作/上传/更新三个入口各自可能撞上「同事推进了主线」的冲突，复用第 3 期的三选一裁决 UI（`AdoptConflictDialog` 加了 `mode` 语境）。界面延续零 Git 术语纪律，不说 push/pull/clone。**官方案件库零配置直连（dev-board#439，2026-09-05）**：官网账号登录桌面端后不必再填服务器地址——`cloud.collab.base-url` 留空时按 `ai.account.base-url` 派生官方地址（大陆站 `https://case.aiworkdeck.com`，国际站 `https://case.workdeck.ai`），用本机 awdk_ 走 `/api/auth/awdk-login` 换设备令牌 upsert 成一条普通 `CloudConnection`；「放进案件库」不传 connectionId 即自动连官方；加同事改按手机号/邮箱解析；同一远端案卷本机只能落一份。**加同事再往前一步做成「先查→人卡确认→加入」（dev-board#444，2026-09-05）**：`GET .../members/lookup` 回一张只带展示名/头像/打码联系方式的卡片，确认了才加；查人与加人共用一道按项目管理员的限频。**「律所自建服务器」的界面已全部砍掉（dev-board#440，2026-09-05）**：admin 的「团队案件库」与「记忆同步」两个分区整块撤掉、协作抽屉的连库表单与已连库列表撤掉、多连接选择器全部撤掉——普通用户界面上再也见不到任何服务器地址输入框。**能力一字未砍，降级为部署配置**：`cloud.collab.base-url`（`CLOUD_COLLAB_BASE_URL`）把「官方案件库」指到自建服务器，`POST /api/cloud/connect` 与 `MemorySyncController` 端点原样保留供自建用户与 e2e 直接调，配方写进 `deploy/web/README.md`。**协作 UX 律师化（PR-E，2026-08-06）之后术语再翻一层**：团队服务器→「团队案件库」、共享项目→把案卷「放进团队案件库」、push→「交稿」、pull→「取回最新稿」、members→「案件参与人」（负责人/案件管理员/协作人/只读/客户）；**只改人机界面，协作机制（设备令牌、git 传输、成员权限、冲突三选一）一个字没动**。**记忆/上下文 Git 同步层（Phase A，2026-08-06）已落地**：memory_entry 经独立记忆仓库（`com.checkba.version.memory` 包）跨机器同步——一条记忆一个文件 `{scope}/{uid}.md`、LWW 全自动合并（从不停留在 MERGING、无 UI）、删除用墓碑防复活、remote 可自填任意标准 Git URL；`GitHttpController` 的 `/git/{repo}.git` 路由已按仓库键泛化（纯数字=项目文档仓库，`user-{id}-memory`/`project-{id}-memory`=记忆仓库）。

## 核心契约

**工作段状态机**：`ACTIVE → MERGED | DISCARDED`（`WorkSession.Status`，无回头路）。同一项目同一时刻至多一个 ACTIVE 的 `SessionType.WORK`（`findFirstByProjectIdAndStatusAndSessionType`）。`resumeSession()` 用于崩溃/强杀后回到未结束的工作段分支，不改变状态。

**稿生命周期状态机与工作段的本质区别**：稿（`WorkSession.SessionType.DRAFT`）同样是 `ACTIVE → MERGED | DISCARDED`，但三点根本不同——① **绝不自动合并**：工作段有「结束本次工作」把分支 NO_FF 合并回主线这一条隐含在正常流程里的终点，稿没有对应物，唯一让稿并回主线的路径是律师显式点「采纳这一稿」；② **不受空闲结束管辖**：`onChangeSignal` 对 `draft/*` 分支跳过 `armIdleTimer`，稿可以放着几天不动也不会被自动收尾，`autoEndIfIdle` 只认工作段；③ **同一项目允许多个 ACTIVE**（`findByProjectIdAndStatusAndSessionTypeOrderByStartedAtDesc` 返回列表而非单条）——工作段是「律师当下在做的这件事」，稿是「律师想留着以后再决定要不要的平行方案」，语义上就允许并存多份。三者共用同一套 `WorkSession` 实体与状态字段，只用 `sessionType` 区分业务语义，不建单独的表。

**提交消息尾注**：`X-AWD-Kind: auto | session`，可选一行 `X-AWD-Note: ...`。`auto` = 工作段内自动存档；`session` = 工作段本身的合并节点（也用于 `enableVersionRecording` 的初始提交、`revertTo` 的退回提交）。解析见 `ProjectRepoService.extractTrailer()`（:172），按行 `trim()` 后判前缀，容忍消息里混有其他内容。

**退回 = 新建版本**：`revertTo()` 先给当前状态落一笔（保证退回本身可撤销）→ 用 `diffNameStatus(ref, HEAD)` 算出要改的文件 → 逐文件覆盖/删除工作区 → 同步清单到数据库 → 再提交一笔 `kind=session` 的「退回到早先的版本」。**历史只增不减**，且退回会隐式开启一段新工作（因为 `commitNow` 内部调用 `ensureSession`）。返回类型是 `WorkSessionService.RevertResult(String sha, List<Long> affectedFileIds)`——提交成功后把变更路径（滤 `.awd/`）匹配到 `ProjectFileRepository.findByProjectId` 的记录收集 fileId，整段包 try/catch，失败只影响 `affectedFileIds`（退化为空列表），不影响 `sha`。`VersionController.revert` 把 `affectedFileIds` 一并放进响应 `data`，前端凭它决定重载哪些打开中的编辑器标签（见上方「前端集成点」）。

**裁决窗口是数据安全窗口（第 3 期终审 C1，三层）**：冲突采纳后仓库停在 MERGING，这期间 `onChangeSignal` 整体返回、自动存档一律不落地（否则会把冲突标记提交进主线），而律师可能继续编辑好几个小时——那些改动只在磁盘上。① **中止只按路径还原**（`abortMerge`，见上）：窗口外的未提交编辑分毫不动；旧实现的全树 `reset --hard` 会把它们连根销毁，而按钮旁边的提示还写着「你的两份稿件都还在」。护栏 `DraftAdoptTest.abortAdoptKeepsUncommittedEditsOutsideTheMergeWindow`。② **窗口期仍然不提交**（现状取舍，未变）：`commitNow` 在 MERGING 下提交会把冲突标记收进历史，所以这段时间没有版本捕获——第 ① 层消除了数据丢失，剩下的只是"这段编辑晚一点才进历史"。③ **窗口必须在版本面板之外可见**：`AdoptConflictDialog` 随 `VersionPanel` 卸载而消失（展开时的全屏遮罩还挡着侧栏图标，律师要先点「对比」收起弹窗才切得走面板），`project-overview.vue` 据 `/status` 的 `adoptConflict` 在面板外挂固定条 `.adopt-pending-bar`「有一次采纳等待处理 / 去处理」。数据源两条：`VersionPanel` 每次 `refresh()` 发 `adopt-conflict` 事件（面板开着时实时），页面 `onLoad` 调一次 `checkAdoptConflict()`（面板整个会话没开过、比如上次崩在窗口里的场景）。护栏是 app-e2e J10 里那一步（认 `.adopt-pending-bar` 真渲染 + 几何可见）。④ **窗口期工作区里没有冲突标记（C28，dev-board#1850）**：JGit 合并会把 `<<<<<<<` 写进冲突文件，律师在做选择时可能用 Word/访达打开甚至保存它。`mergeCore` 在保留冲突态（`mergeKeepingConflicts`/`mergeNoCommit`）时把每个冲突路径的工作区字节换回 HEAD（合并前那一侧；HEAD 没有的删掉），冲突只留在索引和两个提交里；裁决一律从两个提交复制（`applyResolution`），从不读这份文件。护栏 `DraftAdoptTest.conflictWindowLeavesTheFileReadableWithoutMarkersAndChoicesStillLand` 与 `CloudSyncUpdateTest.openConflictWindow` 的断言。

**MERGING 态即冲突态，崩溃恢复靠 `/status` 反查**：`mergeNoCommit` 冲突时仓库停在 `RepositoryState.MERGING`（`repositoryMerging()` 判真），MERGE_HEAD 与冲突索引都留在磁盘上，不依赖任何应用层状态字段去记「现在正在裁决哪一稿」——`VersionController.adoptConflictStatus()` 每次 `/status` 都用 `mergeHeadRef()` 反查 MERGE_HEAD 指向哪个稿分支，再在 `listDrafts()` 里按分支名匹配回对应的 `WorkSession`。这意味着**崩溃/强杀/换个人重新打开面板**都能正确恢复冲突现场——不需要专门的 crash-recovery 逻辑，`/status` 本身就是幂等的现场快照。反查失败（稿被并发放弃等异常残局）时 `draftId`/`draftName` 给 null，但仍然把 `conflictingPaths`/两个 tip 带出去，前端至少能提供「先不采纳」这道逃生门，不能因为反查失败就对律师隐瞒"仓库停在合并中"这件事。

**三语境冲突判定链（`sessionEnd → cloud → adopt`）与方向表**：三种裁决场景共用同一套底层机制（`RepositoryState.MERGING` + `MERGE_HEAD` 反查，见下方「MERGING 态即冲突态」），后端按固定优先级只暴露其中一个给前端（`VersionController.status()`:65-74）：先查 `sessionEndConflictStatus()`（结束工作撞车：`MERGE_HEAD` 指向当前 ACTIVE 工作段自己的分支）命中就不再查后两者；否则查 `cloudConflictStatus()`（`CloudSyncService` 的自动整合/更新撞车：`MERGE_HEAD` 等于 `origin/master` **或是它的祖先**——窗口语境以开窗时刻的 MERGE_HEAD 为准，窗口期间远端前移不孤儿化窗口，见地雷 #34；祖先判定必须排在活动段 tip 精确相等之后）；都不命中才轮到 `adoptConflictStatus()`（稿采纳撞车：`MERGE_HEAD` 匹配某个稿分支）。三者互斥是后端保证的不变式，`AdoptConflictDialog` 按同一优先级 `v-if`/`v-else-if` 挂载（见上方 `VersionPanel.vue`）。**MAIN/DRAFT 方向在三个语境里不是同一件事**，装反的后果是静默数据覆盖（选「用我这边的」实际却把对方内容写回本地）：

  | 语境 mode | MAIN（基线/`mainlineTip`） | DRAFT（增量/`draftTip`） | 触发场景 |
  |---|---|---|---|
  | `adopt`（第 3 期原有） | 主线的 | 这一稿的 | 稿采纳撞主线 |
  | `cloud`（v2 新增） | 我这边的（本地 `master`） | 云端的（`origin/master`） | 前台「立即上传」被拒自动整合 / 手动「从云端更新」撞车（后台被拒不整合只置待上传，理由见 `uploadToCloud` 方法注释与上方文件地图） |
  | `session-end`（v2 新增） | 同事的（被推进的主线） | 我这边的（工作段分支） | 结束工作时主线已被同事推进 |

  三者 `BOTH`（两份都留着）产生的副本后缀统一是 `（来自：{增量侧标签}）`，取自 `WorkSessionService.applyResolution()` 的 `draftName` 参数——`cloud` 语境传常量 `"团队案件库"`（`CloudSyncService.CLOUD_SIDE_LABEL`，PR-E 从 `"云端"` 改名），`session-end` 传发起结束工作那个人的显示名，`adopt` 传稿名。**注意 `BOTH` 不是把两边内容拼起来**：原路径落 MAIN 侧字节，DRAFT 侧另存成同目录的《原名（来自：X）.扩展名》——`AdoptConflictDialog` 每个选项下那行后果说明就是照这个真实行为写的，改机制要同步改文案。

  **裁决清单的粒度是整份文件，界面上一个字都不许说「同一处」**：`ProjectRepoService.merge*` 全系列都不设 `ContentMergeStrategy`，走 JGit 默认的 `CONFLICT`；`ResolveMerger` 拿二进制 blob 会抛 `BinaryBlobException` 并把整个条目判为 unmerged，而仓库里既没有 `.gitattributes` 也没有任何自定义 merge driver，.docx/.pdf 是原字节入库。**所以文档类只要两边都动过就整份进裁决清单，跟改没改在同一条条款毫无关系**（纯文本才有行级三方合并）。PR-E 初版把提示写成「两边改的是同一处，只能留一份」，律师会以为选「留我这份」只丢那一处重叠，实际丢的是对方对整份文档的全部改动——已改回「两边都改过，没法自动合到一起，请逐份选择整份留哪一边」，三个选项的 desc 也统一以「整份」起头。后端同口径的那句在 `CloudSyncService.uploadToCloud` 的 `UploadStatus.CONFLICT` 消息里。

## 已知地雷

1. **历史永不重写**——硬不变量，理由与 Git 自己一致，为将来推云端仓库（v2）打基础。唯一例外是删除工作段/稿的分支引用（`deleteBranch(force=true)`）——**删的是引用不是历史**：从未合并的那种（`discardSession`/`abandonDraft`）连内容一起丢是本来的语义，已经合并进主线的那种（`endSession` 两条路径、`adoptDraft`）每一笔提交都还从 master 可达，删掉只是不再留一条对律师本就不可见的分支名。护栏测试：`RepoMaintenanceTest.gcPreservesEveryReachableVersion`，GC 前后逐条比对每个 `VersionEntry.sha()`。
2. **结束工作的合并必须禁用快进**（`MergeCommand.FastForwardMode.NO_FF`，`ProjectRepoService.merge()` :330）。单人场景下主线在工作期间几乎不变，默认合并就是快进——快进只挪 ref、不产生提交，调用方传入的工作段标题和 `kind=session` 尾注会无处可去，时间线上出不来这个工作段的命名节点。这个 bug 是端到端测试（`app-e2e` J9）才抓到的，单元测试全部漏了；护栏测试 `ProjectRepoBranchTest.mergeIsFastForwardWhenMainUntouched` 断言 `r.fastForward()` 为 false 且合并提交仍有两个父提交。
3. **`ProjectMemberService.hasReadPermission`/`isClient` 的参数顺序是 `(projectId, userId)`**（`VersionController.requireMember()` :149/:152）。两参数同为 `Long`，写反了能编译、Mockito 按位置匹配桩数据也能过单测，接真实 bean 后权限判断整体失效。`VersionControllerAuthTest.java` 头部注释专门点名了这条，改这段代码前先读那段注释。
4. **JGit 的 `MergeCommand` 没有 `setAuthor`**——真正三方合并如果让 `setCommit(true)` 自动建提交，作者会退化成 `new PersonIdent(repo)`（读不到 git config 再退化成 JVM `user.name`），署名就不是操作者本人了。必须 `setCommit(false)` 让 JGit 只准备工作区/索引（`MERGE_HEAD` 留在磁盘），随后手工 `git.commit().setAuthor(authorName, authorEmail).call()`；`ALREADY_UP_TO_DATE` 分支不受影响，直接沿用 JGit 结果、不必手工建提交。护栏测试：`ProjectRepoBranchTest.mergeOfTrueThreeWayCreatesMergeCommitWithGivenAuthor` 断言署名等于传入的 `authorName`。
5. **版本记录失败绝不能阻断主流程**——`ProjectFileService.signalChange()`/`FileController.signalChange()` 的 try/catch 必须包死；`WorkSessionService`/`ProjectRepoService` 内部方法失败一律抛 `VersionException`（唯一出口）。`VersionException` 分 `userFacing` 两档（`isUserFacing()`）：技术性消息（可能含分支名等 Git 术语，如「合并失败: work/1001」）只写服务端日志；业务性消息（如「当前没有进行中的工作」「本次工作还没能收尾，你的改动都还在」）才用 `VersionException.userFacing(...)` 显式标记、原样回显给前端。`VersionControllerAuthTest.technicalVersionExceptionIsMaskedWithGenericMessage`/`userFacingVersionExceptionIsShownAsIs` 是护栏。
6. **界面零 Git 术语**——包括中文直译。「主线」也算（是 trunk 的直译），空闲态文案已改成「当前没有进行中的工作」（`WorkSessionBar.vue`）。界面上与「稿」相对的那条线一律叫「主稿」（v0.49.0 BUG-56：状态条「回到主稿工作」、完整历史行徽标、合并两侧称呼、后端 `mainline` 引用名都改了），完整历史标签名与入口同为「完整历史」，行与详情都不显示短哈希、对比两版的两侧称呼用「日期 时间」；护栏 `frontend/tests/version-history/historyNoGitTerms.test.mjs` 扫 zh/en 两份 `version.js` 的全部值。改文案前 grep 一下现有组件模板，不要凭直觉猜产品文案；`frontend/tests/app-e2e/run.mjs` J9 段的注释记录过一次「brief 假设的文案与实际组件不符」的教训。
7. **`.awd/tree.json` 对律师不可见**——任何面向用户的文件列表/变更列表都要过滤掉它。`VersionController.changes()`（:88-89）和 `status()`（:52-53）都手工 `filter(c -> !c.path().startsWith(".awd/"))`；`WorkSessionService.describeChanges()`（:1563-1572）同样过滤。新增任何返回文件列表的接口都要记得加这行过滤。
20. **`git add` 在合并窗口里等于「这个冲突我解决了」，`pendingChanges` 因此在 MERGING/MERGING_RESOLVED 下一次 add 都不做**——`/status` 的 changedCount 走 `changedCountLocked` → `pendingChanges`（合并窗口里不加工作段差异），而版本面板每次挂载都会拉一次 `/status`。旧实现无条件做两次 add，律师在采纳的三选一弹窗前刷新一下面板，索引里的冲突记录就被全部抹掉（JGit 探针实证：MERGING → MERGING_RESOLVED、`getConflicting()` 清空），随后 `resolveAdopt` 的「覆盖全部冲突」校验空转、逐文件裁决一次都不执行，带 `<<<<<<<` 标记的半成品被当成裁决结果提交进主线、稿分支还被删掉——不可逆。现在这一档只返回冲突路径（changedCount 在冲突窗口的语义 = 待裁决文件数），`resolveAdopt` 另有一条保险带：仍在合并中却一条冲突记录都没有时抛技术档异常，绝不继续。护栏 `DraftAdoptTest.statusRefreshInConflictWindowKeepsConflictsAndNeverPollutesMainline` / `resolveAdoptRefusesWhenConflictRecordWasWipedOut`。**任何新接口只要在合并窗口里可能被调到，就不要碰索引。**
25. **receive-pack 落地后有一段「工作区陈旧」窗口，一切服务端本地提交路径必须与它同一把锁**——`git push` 让服务器上的 `master` 前进这件事，对服务器上其它正在跑的请求（律师同时在网页端点了「结束工作」、或另一次 push）不是原子可见的。`GitHttpController` 已经把 `ReceivePack.receive()` 整段包进 `WorkSessionService.runLocked()`（与 `repoLock` 同一把可重入锁），`ingestPushedMainline()` 落库也在锁内；但**任何新增的、可能被"服务器正在接收 push"这件事打断或读到中间状态的入口，第一件事都要想清楚它要不要挂 `pendingIngest` 这条退路**（见地雷 #28）——不是每个新入口都天然安全，前车之鉴是 `dockDirtyMainlineForReceive`/`ingestPushedMainline` 已经踩过一轮才定型成现在这个「先停靠、锁内落库、失败转 pending」的形状，新代码抄这个形状，不要重新发明一套不带锁或不带 pending 退路的落库逻辑。
26. **三语境（`adopt`/`cloud`/`session-end`）的 MAIN/DRAFT 方向不是同一件事，装反 = 静默数据覆盖**——完整方向表见上方核心契约「三语境冲突判定链」。最容易搞反的两组：`cloud` 语境 MAIN 是**本地**（我这边）、DRAFT 是**云端**（对方）；`session-end` 语境 MAIN 反过来是**对方**（同事）、DRAFT 是**本地**（我这边）——同一个「MAIN」标签在两个语境里指向的物理侧完全相反。改 `AdoptConflictDialog.vue`、`CloudSyncService`、`WorkSessionService` 里任何一处涉及 `Resolution.MAIN`/`Resolution.DRAFT` 的代码前，先重新对一遍这张表，不要凭直觉套用另一个语境已经验证过的方向——早期实现就在 `adopt` 语境的对比方向上翻过一次车（见「对比方向」契约的历史记录），三语境并存后翻车成本更高：装反的后果不是 UI 显示错了字，是**律师选了「用我这边的」，落盘的却是对方内容，且不会有任何报错**。

## 验证

- **破坏-还原式验证（「还原病灶即转红」）在本仓有一个真会骗人的坑：还原之后必须 `touch` 源文件**。破坏时脚本重写文件 → mtime 变新 → 编译进 `target/classes`；还原若用 `cp`/`mv` 把旧内容搬回来，源文件 mtime 反而**早于**那个被破坏的 `.class`，maven 增量编译判定「没变化」，后续每一次 `mvn test` 跑的都还是被破坏的字节码。dev-board#439 就因此追了半天一个根本不存在的「Hibernate 不生成复合唯一约束」的假故障（DDL 日志里真的没有那条约束——因为加载的是上一轮破坏后的类），还差点为它写了一个不必要的"修复"。凡是脚本化的破坏-还原循环，还原后加一行 `touch`，或者干脆 `mvn clean`。
