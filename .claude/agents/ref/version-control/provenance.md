# version-control / 逐段溯源与文件版本身份

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

- `ProvenanceService.java`（`@Service`）—— 逐段溯源：`provenance()`（:150）对外、`precomputeAsync()`（:189）给提交钩子、`compute`/`attribute`/`align`（:269/:363/:407）是算法本体、缓存在 `<gitdir>/awd-cache/provenance/`（:516）。窗口 `MAX_HISTORY = 500`（:94）、请求预算 30 秒（:97）。另有 `putFileVersion`/`toUnit` —— 编辑器顶上那条**文件级**版本身份小条的三个字段（dev-board#672 复测），算在逐段回溯之前，见下方「版本身份小条」。

## 核心契约（节选）

**溯源的自动存档要折进「它所属的那一版」（`ProvenanceService.foldAutosaves`/`foldMap`，v0.44.1 真机反馈 A2）**：归属算的是精确那一笔提交，而工作段内每一次防抖存档都是一笔 `kind=auto` 的无名提交——律师在时间线上根本看不到它们（`VersionTimeline.grouped` 把 auto 折进上一条命名节点），却会在编辑器顶上那条溯源里读到「修改了《采购合同》」而不是他自己起的名字。折叠只发生在**出参侧**（`enrich`，逐版缓存里仍是精确 sha，口径变了不必清缓存），且与时间线**逐字同一套分组口径**：沿 `log(HEAD)`（新在前）走，`session` 开组，其后更旧的每一条 auto 都归到它头上。**还没收尾的那段工作照旧不折**——它的 auto 比任何命名版本都新、找不到归宿，这时说「自动存档」是对的（护栏 `ProvenanceServiceTest.autoCommitIsAttributedWithAutoType` 与 `.autosaveIsFoldedIntoTheNamedVersionItBelongsTo` 是这条规则的两面）。已知取舍：分组按提交时间序，与时间线同样的不精确（跨天的工作段撞上同事推进时可能归到相邻那一版）。**「新在前」必须是拓扑序（dev-board#1012 / #762）**：`ProjectRepoService.log` / `logForPath` / `latestNamedVersionForPath` 统一走 `newestFirst`（COMMIT_TIME_DESC + TOPO，与 `history()` 同口径）。Git 时间戳只到秒，纯按时间倒序时，同一秒里「甲结束工作的 NO_FF 合并」会排到它的子提交「乙的自动存档」前面，乙的 auto 就被折进甲那段工作，溯源把乙改的段落署成甲——这就是 app-e2e J14-③ 的间歇红（红的每一轮 A 的收尾与 B 的自动存档都落在同一秒，与前端改动无关），护栏 `ProvenanceServiceTest.autosaveFoldsIntoItsOwnSessionEvenWhenBothSessionsLandInTheSameSecond`（冻结 JGit 时钟）。**编辑器顶上那条小条 dev-board#672 复测起不走这条路**（它改成文件级了，折叠在 `ProjectRepoService.latestNamedVersionForPath` 里按同一口径做），这里的折叠现在只服务侧栏「溯源」标签的逐段行。

**`version-landed`：落了新的一版就要重问溯源（v0.44.1 真机反馈 A2/C5）**。`VersionPanel` 的 `onVersionLanded`（`@ended`）与 `onReload`（采纳/退回/切线/丢弃）都 emit 它，`project-overview.vue` 接到 `refreshLibreProvenance`（`librePool.js`，逐 `_libreRefs` 实例调 `loadProvenance`，跳过空白备胎、单实例抛错不连带）。**必须独立于 `reload-files` 那条链**：「结束本次工作」一个字节都不改磁盘，走不到重载链，也不会再触发自动保存——不补这一条，溯源小条会一直写着上一版的标题，刚敲过的段落一直挂着「本机未保存的改动」，律师再改一次才刷新。护栏 `frontend/tests/version-history/provenanceRefresh.test.mjs`。（dev-board#672 复测之后「本机未保存的改动」是**文件级**的一位，同样靠这条链灭掉，见下方「版本身份小条」。）

## 三方合并与逐段溯源（2026-09-14，dev-board#630/#631/#632，spec `docs/superpowers/specs/2026-09-14-docx-three-way-merge-design.md`）（节选）

- 溯源：`ProvenanceService` + `ProvenanceUnit`。

**逐段溯源（`ProvenanceService`，dev-board#632，§4.7）：归属规则只有两条**。
沿这份文件的历史从 `ref` 往回走，对每一版 c：① 这一处文字在**某个父版本里原样存在**就继承那个父版本的归属，
**先看第一父、再看第二父**；② 都找不到，这一处就是 c 改的（`attribute` :363）。
**第二父那一步是这套东西里最值钱的一行**：合并提交里来自另一侧的段落必须归**对方那一版**；
归到「我按下确认那一刻」的合并提交上，律师就再也看不出这份合同里哪几段是对方加的。
「同一处文字」的判法是**降级口径**（spike B1：引擎导出 docx 会整类丢掉 `w14:paraId`，注入隐藏书签又会改写用户产物，
所以没有稳定 id 可用）：docx 按归一文字的哈希序列跑一次 `HistogramDiff`、落在未变块里的算同一处（`align` :407）；
xlsx 按单元格键、pptx 按 `sldId` 对齐再比文字。精度损失就这些——改了一个字的段落、被剪切粘到别处的段落归本版
（「移动」本来就该算一次改动），两段一模一样的文字按位置对齐、对错了也是同样的文字。**规格不假装有稳定 id。**
回溯顺序靠 `RevSort.TOPO` 保证「子在父之前」，倒着算就是「先父后子」，每一版算到时父版本一定已经就位（:319-321）。
窗口之外的父版本仍要读出来做文字对齐（否则这一版会把没改过的段落全认成自己改的），但归属只说得出「更早的版本」（:375-383）。
跟着改名走用 `FollowFilter` + `RenameCallback`，回调把历史上的旧路径**攒成一张候选表**、逐版读字节时挨个试（:288-299）——
不靠「第几版之后换路径」去对号入座：JGit 什么时候发现改名与什么时候吐出那一版之间隔着一层重写父提交的生成器，
按顺序对位很容易差一版，**差一版就等于那一版的段落全部错签**。
`renameAwareDiffConfig`（:508）显式把 `diff.renames` 打开：实测（JGit 6.9）`FollowFilter` 不看这个开关照样跟得动改名
（设成 false 测试仍全绿，换成 `PathFilter` 才会让 `followsRename` 转红），显式写上只是为了不把
「改名跟随到底靠什么」交给用户那份仓库配置或某一版 JGit 的默认值去决定。

溯源的三条预算：
- **回溯窗口 `MAX_HISTORY = 500` 版**（:94），更早的只说「更早的版本」（`sha=null`）。
  `truncated` **按结果说话而不是按「走没走到头」**（:343-345）：回溯截断了但每一处都还认到了某一版，
  对律师来说就没有「更早的版本」这回事，不该在界面上多出一句提醒。
- **逐版缓存落 `<gitdir>/awd-cache/provenance/<路径哈希前 16 位>/<sha>.json`**（`cacheDir` :516）。
  放 gitdir 不放工作区，`git add .` 收不到它，也不会混进律师的文件树。缓存命中即停（:322-327）。
  `CACHE_VERSION = 1`（:100）：口径变了就换号，老文件自然失效。缓存读不了就重算、写不了只是下次重算，两条都只 debug 日志。
- **单次请求最多等 `REQUEST_BUDGET = 30s`**（:97），超了回 `computing:true`（后台继续算、前端过几秒再问一次），
  **绝不把一个锦上添花的侧栏挂成几十秒的白屏**。同一个 `(项目, 路径, 版本)` 由 `inflight` 表保证只算一遍（:130），
  三秒后的重试搭同一趟车。后台用既有的 `awd-async` 池（`taskExecutor`），缺席时退回自带的两线程守护池。
  提交钩子 `precomputeAsync`（:189）在**提交已经成功之后**预算本次动过的文档，整段包 try/catch——
  裁决窗口是数据安全窗口，一个只为侧栏提速的旁路绝不能把律师刚裁完的提交推回去
  （`ProjectRepoService.precomputeProvenance` :427；这一次动了哪些路径要在 `git add` **之前**问，:1502-1514）。
  `WHOLE` 那一档不预算（只有一条记录，现算也快）。

出参 `ProvenanceUnit{key, textHash, sha, shortId, authorName, self, when, title, type}`：
`textHash` 是归一文字的 SHA-256（十六进制小写）；`title` 与提交历史同口径（工作段有自己的名字就用它，否则用提交标题）；
署名走 `preferredAuthorName`，**界面永远不显示 username**；读展示名一律 `allowFetch=false`（读列表不该为一个名字卡在网络请求上）。
`GET /version/provenance` 未开版本记录 / 这份文件还没进过版本 / 服务端没装溯源，一律回**空 units + HTTP 200**、不走异常信封
（`VersionController.provenance` :567）：编辑器顶栏那一条溯源是锦上添花，它不该有能力把正文变成一个错误提示；
但**归属校验先做、不因为「还没开版本记录」而跳过**（:576），越权探测在两条路径上是同一个回答。

**前端不按 `key` 硬对，按文本对齐**（`frontend/src/utils/provenanceAlign.js`，纯函数、不许 import）：
后端的 `units` 是**落版那一刻**的段序，而律师此刻画布上的段序会被还没保存的改动推着漂——插一段，后面全错一位。
按 key 硬对的后果是把「同事改的那一段」的名字贴到邻段头上，**溯源贴错名字比不显示更糟**。
所以两侧各自归一后取 sha256 跑一次 LCS（`alignProvenance` :118），落在公共子序列里的段落才继承出处，
其余一律说「本机未保存的改动」。前端**自带一份同步 sha256**：后端只回 `textHash` 不回原文
（一份 400 段的合同全文回一遍既贵又没必要），而 `crypto.subtle` 是异步的、会把这个纯函数染成 Promise。
**与后端的契约因此有三层：归一口径、编码（UTF-8）、算法（SHA-256）。**
LCS 的 DP 表是 O(n·m)，超过 `MAX_CELLS = 1500×1500`（:109）退回「同位置且文本相同才算同一段」——比给出一份错位的溯源诚实。
文案侧 `provenanceLabel`（:174）/ `provenanceSummary`（:189）：本人说「你」、自动存档说「自动存档」、
没对上说「本机未保存的改动」、回溯到头说「更早的版本」。
表格 / 演示文稿的「当前这一格 / 当前这一页」由引擎新原语 `sheet_get_active_cell` / `slide_get_current` 提供，
与段落级的 `get_review_context.paragraphIndex` 是同一个位置（契约见 doc-editor.md）。
**这两条原语自 dev-board#672 复测起没有宿主调用方了**（小条改成文件级，见下一段），但它们是引擎公开 API、
`lowa-e2e` 组 34 有用例，不要当死代码清掉。

**编辑器顶上那条「版本身份小条」是文件级的，不跟光标（dev-board#672 复测，2026-09-16 用户拍板；
spec §5.5 已改，初版口径在那里划掉留痕）**。它原本是「溯源光标条」，逐段跟着光标走——
律师在这里要读的是「我现在看的这份文件，存进版本记录了吗、是哪一版」，而光标随便一动那句话就换一个名字，
落进表格还整条消失（旧的 `provInBody` 那道闸）。现在它只回答那一件事，**逐段归属一个字没动**：
仍在 `ReviewPanel` 的「溯源」标签里（数据是 `provRows`，与光标无关）。
- **取数**：`GET /version/provenance` 一次带回三个新字段 —— `versioned`（这个项目开没开版本记录）、
  `dirty`（这份文件磁盘上是不是领先版本记录）、`fileVersion`（最近一次**有名字**的版本，形状是 `ProvenanceUnit`，
  `key`/`textHash` 为 null）。三者由 `ProvenanceService.putFileVersion` 产出，**算在昂贵的逐段回溯之前**，
  所以 `computing:true` 那条路也带着它们——否则律师要盯着一条空白小条等几十秒。
  `VersionController` 的「没开版本记录」早退分支也回 `versioned:false` + `dirty:false`（`Map.of` 装不了 null，
  `fileVersion` 那个键直接不给；前端读到 undefined 与 null 同义）。
- **「最近一次有名字的版本」= `ProjectRepoService.latestNamedVersionForPath`**：沿**这份文件自己的历史**
  从新往旧走，第一条 `kind != auto`（kind 缺失按 auto，与 `toEntry` 同口径）且触及该路径的版本，命中即早停。
  这就是 `ProvenanceService.foldMap` 的折叠口径施加在文件尺度上——组头就是第一条非 auto；
  折叠落在这份文件自己的历史里是对的而不是巧合：一段工作收尾时的 NO_FF 合并节点带着这段工作对该文件的净变化
  （见地雷 #14），所以 auto 的归宿必然也触及这个路径。还没收尾那段工作里的 auto 比任何命名版本都新、
  找不到归宿，照旧不算有名字。窗口上限沿用 `MAX_HISTORY`（500）。
- **文件版本小条已于 dev-board#1487 移除**：后端单路径 dirty 与 fileVersion 接口仍兼容保留；当前文件保存只读编辑器真实持久化状态，项目提交/同步入口见本文顶部。
