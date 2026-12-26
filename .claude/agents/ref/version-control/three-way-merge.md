# version-control / 三方合并与冲突裁决界面

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

**三方合并与逐段溯源 `backend/src/main/java/com/checkba/version/merge/`（2026-09-14，dev-board#630/#631/#632，22 个类）**

- `ThreeWayAnalyzer.java` —— 纯静态判定内核：`kindOf(path)` 认类型、`analyze(path, base, main, other)` 出 `Analysis`。docx 走 JGit `MergeAlgorithm`（:91），xlsx 比键集交集（:228），pptx 按 `sldId` 对齐 + 单判页序（:273）。体积闸 `MAX_BYTES = 20MB`（:38）、页序保留键 `ORDER_KEY = "order"`（:41）都在这里。
- `DocxUnitReader.java` / `XlsxCellReader.java` / `PptxSlideReader.java` —— 三个读单元器（POI）。`DocxUnitReader.normalize`（:66）是**归一口径的唯一出处**，引擎与前端各有一份必须逐字相同的副本。
- `MergeAnalysisService.java`（`@Service`）—— 合并窗口里的编排：按 `(projectId, HEAD, MERGE_HEAD)` 缓存（:83/:98）、单路径 5 秒闸 + 守护线程池（:47/:54）、`documentMerges`（:127）给 `/status`、`conflictExtras`（:159）给三个冲突对象。
- `PendingMergeStore.java`（`@Service`）—— 待决记录，落 `<gitdir>/awd-merge-pending.json`（:48）。`put`/`get`/`all`/`clear` 四个方法，生命周期与合并窗口同寿。
- `XlsxMerger.java` / `PptxMerger.java` —— 后端按 `decisions` 拼合并件（docx 那一半在引擎里）。pptx 有 sldId 与相似度两条对齐路径，阈值 `SIMILARITY_FLOOR = 0.6`（:58）。
- 记录类型：`Unit`（单元键 + 原文 + 归一）、`Chunk`（一侧的一处改动，**坐标永远落在基线上**）、`Overlap`（三栏文字）、`Analysis`、`MergePlan`、`MergeKind`、`MergeDecision`、`MergeReason`、`Decision`（`key`/`side`/`action`，逐字进用户产物）、`MergeRecord`、`Slide`、`ProvenanceUnit`。

- `AdoptConflictDialog.vue` —— 第 3 期新增，`/status` 带 `adoptConflict` 时由 `VersionPanel` 自动弹出（含崩溃恢复后重开面板的场景，见下方「MERGING 态即冲突态」）。**v2 加了 `mode` prop（`'adopt'`默认/`'cloud'`/`'session-end'`）**，三语境共用同一套模板（`.adopt-dialog`/`.adopt-row-name`/`.radio-item`/`.adopt-collapsed-bar`），只有标题/选项标签/退出按钮文案/调用的 API 函数按 `mode` 分支（`choiceOptions`/`compareLabels`/`abortLabel` 三个 computed；确认按钮三语境同为「就按我选的来」，PR-E 起直接写在模板里不再过 computed），方向表见下方核心契约；`session-end` 语境额外需要 `session-id` prop（`resolveSessionEnd` 必填参数）。逐文件三选一（`.radio-item`），每行可选「对比」（仅 `mainlineTip`/`draftTip` 都在时渲染，`newRef=draftTip, oldRef=mainlineTip`，标签按 `mode` 换）；「对比」会先收起弹窗（`.adopt-collapsed-bar`，不销毁已选状态）避免全屏遮罩挡住编辑区的对比标签；`draftId` 为 null（仅 `adopt` 语境下反查失败的异常残局；`cloud`/`session-end` 不依赖 `draftId` 这个概念）时只给「先不采纳」逃生门，不渲染选择区。全部选完才能点确认按钮（`allChosen` 校验）。根类名 `.adopt-dialog`/行选择器 `.adopt-row-name` 是 e2e 断言认组件真渲染的独有选择器。
- `MergeReviewTab.vue` —— 三方合并新增（dev-board#630），**可编辑**的合并比对稿宿主：主线那份文件原样载入（台账 B13 起不再与共同的上一版做原生比较），另一侧不重叠的改动被逐段重放成合并自己的修订（署名带 U+2060 标记），同一段两边都改了的那几处刻意没重放、交给右栏 `ReviewPanel`（`mode="merge"`）三选一。与 `VersionCompareTab` 一样**没有 upload 路径**（导出字节只走 `POST /version/merge/resolve-file`，绝不写回 `ProjectFile`）、不进保活池、不派发 `.uno:EditDoc`（spike A5 实测 r5 上不生效，只读靠的是「没有保存路径」）。标签管道见 `ref/sidebar-shell/workbench-tabs.md` 的 `merge-review` 一条。
- **三方合并的前端纯函数与编排**：`composables/useDocumentMerge.js`（自动合并编排，纯工厂）、`services/mergeDraft.js`（`fetchMergeInputs` + `buildMergeDraft`，自动合并与比对稿标签页共用）、`utils/mergeRows.js`（裁决总览行态与文案）、`utils/mergeReviewDecisions.js`（`collectDecisions`）、`utils/historyMerges.js`（把两条新尾注翻成人话）、`utils/provenanceAlign.js`（溯源 LCS 对齐 + 自带同步 sha256）、`utils/mergeSideNames.js`（两侧的称呼与喂给引擎的署名 = 修订分桶键，见下方「两侧的称呼与分桶键」）。后五个是纯函数，`node --test` 直接跑（`mergeSideNames` 只 import `historyMerges`，其余零依赖）。

## 三方合并与逐段溯源（2026-09-14，dev-board#630/#631/#632，spec `docs/superpowers/specs/2026-09-14-docx-three-way-merge-design.md`）

**待处理修订（台账 B13，0.86.1）——合并绝不许把三份稿里原有的待处理修订静默接受掉**。AI 改稿默认带修订、律师多开着修订改，三份稿里都有待处理修订是常态，交付物就是修订稿。契约：
- 合并稿 = 主线那份文件原样载入 + 另一侧的改动；**不再对主线侧做 `.uno:CompareDocuments`**（真机实测：比较修订会套在律师原有的插入上、把共同的上一版已删的字再删一遍；共同的上一版或两侧有待处理插入段时多出段落，「段数对不上：当前 6，按计划应为 5」）。主线与共同的上一版里原有的修订因此一条不动。比对稿里看不到「主线改了哪几处」的修订，这是有意的取舍。
- 合并自己产生的修订署名 = 该侧名 + `\u2060`（`office_thread.js` 的 `MERGE_MECH_MARK`，前端 `utils/mergeRevisionView.js`）。收尾一律 `resolve_merge_mechanics`（只处置带标记的，处置完核对其余修订一条没变），**不许再用 `resolve_all_revisions` 收尾**。`ReviewPanel.mergeSideOf` 只认带标记的修订，`list_revisions` 回 `mergeMechanics:true`。
- 另一侧的段落按它真实的修订结构重建（`rebuildParagraphFromSide`）：先清掉合并稿这段原有的段内修订（普通删除逐条拒绝，插入的字关掉修订记录直接删——拒绝一条「叠在 AI 插入上的删除」会把插入翻出来另起一条、还会和段落标记上的插入并在一起），以合并署名写入对方定稿的文字，再按原作者逐条做回待处理的插入 / 删除 / 「删掉别人的插入」（LO 把它表示成一条 Delete，`RedlineSuccessorData` 里是底下那条 Insert）。新增一整段待处理插入的，以原作者插在下一段开头（文字 + 段落标记），不插在锚点段末尾。
- 引擎里修订日期只读：按原作者重建的修订署名先带 `\u2061`（`MERGE_RECREATED_MARK`），`build_merge_draft` / `merge_take_other` 回 `recreated[]`（原作者、原日期、单元序 `para`）。宿主导出后用 `services/mergeRedlineDates.js` 只认带 `\u2061` 的：去掉标记、按文档顺序改回原日期（被引擎并成一条的按原来几条拆回去）；**不按「日期晚于合并开始」认**——同事在别的时区时原有修订的日期可能比本机还晚（B13b 真机实测）。最后核对存出的文件里 `\u2060` / `\u2061` 一个都不剩，有就按失败处理、不落盘。
- 表格单元格（台账 B13b）：只有一段的格与正文段落同一套重建（`rebuildParagraphWith` 的段落取自格里那一段）；多段的格带待处理修订、格式类修订、修订套修订（除「删掉别人的插入」）、段里有域/脚注又带修订，停在 `stage:'pending-redlines'`，裁决总览给整份二选一并说明原因，绝不猜。块里段落与表格单元混在一起时（后端会把挨着的段落与首格并成一块）段序位移按**单元数**算，不按段落数。
- 对齐核对与后端同口径：POI `XWPFParagraph.getText()` **不含 `w:delText`**（接受了修订之后的字），引擎侧按段的修订结构算出同一口径（`acceptedText`）再比；不要用 `para.getString()`（模型里删掉的字也在）。
- 后端 `Unit.rev`（`DocxUnitReader.revisionSignature`）：段落/单元格里待处理修订的签名，同类型同作者同日期相邻的几条并成一条（引擎导出会把一条修订拆成几个 `w:ins`）。没有修订时为空串，`ThreeWayAnalyzer.hashLines` 与以前逐字节相同——普通文档的比对结果不变。
- **相邻段落：只裁决两侧都改了的，只一侧改的自动合入但列出请过目**（2026-11-15）：`ThreeWayAnalyzer.analyzeSequence` 在 JGit 冲突区里三侧段数相同时逐单元判（与 `hashLines` 同一身份 `identity()`）。两侧改得不一样的进 overlaps（要裁决）；只一侧改的出成非冲突块并记进 `Analysis.neighbors`——不静默：比对稿右栏折叠块（`MergeNeighborList`）、自动合并时总览行 `neighborCount` + 本机提示 `utils/mergeNeighborNotices.js`（`MergeNeighborNotices.vue` 挂在左栏版本面板上方，版本入口 `versionEntryState({review})` 小角标，点开「过目」一次才消失）、尾注 `X-AWD-Merges` 的 action `N`（自动那一笔追加 `Np3T`，`ThreeWayAnalyzer.neighborDecisions` 把段序换成合并结果里的）。注意：`VersionPanel.vue` / `ReviewPanel.vue` 各有单测用「剥 import + new Function 喂依赖」的方式编译（`tests/_lib/review-panel-vm.mjs` 等），给它们加 import 要同步改这些桩。
- 测试：`frontend/tests/lowa-e2e/merge-pending-redlines.mjs`（真引擎；A 自动合并走真宿主 `useDocumentMerge`，B 同段两边都带修订的两种选法，C 发版前回归的原样三份稿 `fixtures/merge/b13-rc086/`）、`DocxPendingRevisionTest`。

裁决界面此前只有「整份三选一」：同事改了第 3 段、我改了第 200 段，律师也只能二选一整份丢掉一边的工。
这一节把裁决从「整份」降到「一段 / 一格 / 一页」，再加一条反向的问句——「这一段是谁写的」。
零 Git 术语与「历史永不重写」两条纪律一字未松：合并只往前写新提交，溯源只读历史。

**新增包 `backend/src/main/java/com/checkba/version/merge/`（22 个类）**，只认字节与单元、不认业务语义，
与 `WorkSessionService`/`CloudSyncService` 的分工照 `ProjectRepoService` 的老规矩：
- 读单元：`DocxUnitReader`（docx → `Unit` 序列）、`XlsxCellReader`（xlsx → `Sheet1!B7 → 值`）、`PptxSlideReader`（pptx → `Slide`）。
- 判定：`ThreeWayAnalyzer`（纯静态）产出 `Analysis{kind, decision, reason, mainChanges, otherChanges, overlaps, mainOnly, otherOnly, plan, baseUnits}`。
- 编排：`MergeAnalysisService`（缓存 + 超时 + `/status` 的精简清单）、`PendingMergeStore`（待决记录）。
- 拼合并件：`XlsxMerger`、`PptxMerger`（docx 那一半在引擎里，见 ref/doc-editor/compare-and-merge.md 的 `build_merge_draft`）。
**单元键是跨端契约，不是实现细节**（`Unit`）：docx 正文段落 `p12`、docx 表格单元 `t1.2.3`（表序.行.列，都从 0 起）、
xlsx 单元格 `Sheet1!B7`、pptx 页 `s3`（1 基页序）。这四种写法同时出现在四个地方——`/status` 的 `documentMerges`、
引擎重放计划、裁决清单、提交尾注 `X-AWD-Merges`，其中最后一个**进了律师的仓库**，clone 出去 `git log` 读得到；
改写法就是破坏兼容。`p{i}` 的 i 是**正文顶层段落**的枚举序（表格里的段落不占号，`DocxUnitReader.read` :46-59），
与引擎 `get_paragraph`/`select_paragraph` 的下标同构——错一位就写错段。
归一口径固定为 **NFC + 连续空白折一个 + trim**（`DocxUnitReader.normalize` :66），比对与溯源一律按归一结果；
引擎侧 `mergeNormalize`（`office_thread.js` :2930）与前端 `normalizeUnitText`（`utils/provenanceAlign.js` :20）
必须与它逐字相同，**三处任何一处改了另两处都要跟着改**，否则对齐核对当场把正常文档判成 `stage:'align'`。

**docx 的判定是「把单元序列当成行喂给 JGit `MergeAlgorithm`」**（`ThreeWayAnalyzer.analyzeSequence` :91）：
每行的内容是该单元归一文字的 SHA-256（`hashLines` :218），这样文字里的换行/制表符不会把一个单元劈成两行。
**相邻也算冲突**——JGit 与 git 同口径，两侧的改动之间没有未改动的单元隔开时判冲突。这条保守口径是**刻意保留的**：
spike A3 试过的 `.uno:MergeDocuments` 对挨着的两处改动不报冲突、静默叠加成病句，律师事后根本发现不了，宁可多问一次。
又因为表格单元 `t{表}.{行}.{列}` 是**紧跟在该表的 body 位置之后插进同一条序列**的（`DocxUnitReader.read` :50），
「同事改了表里一格、我改了表上面那一段」天然相邻，按同一口径进人工裁决——这也是刻意的，不是漏判。
**不读 `w14:paraId`**：引擎导出 docx 会整类丢弃它（spike B1），靠它对齐必然假绿。
xlsx 是无序集合，按单元格键比交集（`analyzeCells` :228），公式格取**公式字符串**（带前导等号）而不是算出来的值——
两位律师改的是公式本身，比值会把「公式换了但结果碰巧一样」判成没改；空格子不进 map，于是「新增一格」与「删除一格」
在键集上就是有/无，判定不需要额外分支。pptx 按 `sldId` 对齐页，页序另判一条、占用保留键 `order`（`ORDER_KEY` :41），
且**只看两边都还留着的那些页的相对次序**（`orderOf` :372），新增/删除不算「调了页序」。

**`MergeDecision` 三档**：`AUTO`（两边改的地方不重叠，静默合、不打扰律师）、`MANUAL`（逐处裁决）、
`WHOLE`（退回整份选择）。`MergeReason` 七个值全都要有对应文案（`utils/mergeRows.js` 的 `WHOLE_REASON_KEYS`），
**加一个值就要同步加一句人话**，否则界面落到那句兜底。`MergePlan{mainChunks, otherChunks}` 是给引擎的重放计划，
引擎只重放 `otherChunks` 里 `conflict=false` 的块。

**`MergeAnalysisService` 只在仓库停在 `MERGING` 时工作，且只认两个物理侧**：
`main = 当前 HEAD 那一侧，other = MERGE_HEAD 那一侧`。哪一侧是「我」哪一侧是「同事」由语境决定、翻译是前端的事
（方向表见上方「三语境冲突判定链」）。缓存键是 `(projectId, HEAD sha, MERGE_HEAD sha)`：
合并窗口里这两个 sha 都不动，而 `/status` 每 120 秒轮一次、裁决面板还会再刷，每轮把几 MB 的 docx 重解一遍是白烧 CPU；
离开 MERGING（裁决提交或中止）后这两个 sha 必然变或消失，条目当场作废，不会把上一次窗口的判定端给下一次。
单路径分析上限 `PER_PATH_TIMEOUT_MILLIS = 5_000`（:47），超时的那一份降级成 `WHOLE + UNSUPPORTED`——
三语境的冲突弹窗、协作状态条、顶栏 chip 全挂在 `/status` 这一条轮询上，它卡住等于整个界面装死。
**超时只能「不等了」，掐不停已经跑起来的 POI 解析**（`Future.cancel` 对纯 CPU 解析不起作用），
所以跑在一个守护线程池 `merge-analyzer` 里：跑飞的任务自己结束、不拦 JVM 退出、不占 HTTP 工作线程。
体积闸 `ThreeWayAnalyzer.MAX_BYTES = 20MB`（:38）**只判在分析器这一处**，比 `version.max-tracked-file-size-bytes`（50MB）更紧；
别在 `MergeAnalysisService` 里再判一次——两处判等于两个答案。
`conflictExtras(projectId, userId, remoteNames)`（:159）拼三个冲突对象共用的那三个新字段
（`mergeBase` / `documentMerges` / `sides`），**三语境的 `*ConflictStatus` 都调这一个方法，不许各自复制一份**：
三份独立实现一定会在某一次改动里走散，而前端对三个语境用的是同一套渲染代码。
`sides` 里的署名走 `VersionAuthorResolver.preferredAuthorName`，**任何情况下都不回账号名**（界面不显示 username）。

**待决记录 `PendingMergeStore`：落在 `<gitdir>/awd-merge-pending.json`，不是工作区**。
两个「为什么」都不能省——① 裁决收尾走的是 `commitMergeResolution` 的 `git add .`，放工作区的话这个内部文件会被原样
收进律师的版本历史里，他不认识它，而且它只是本次裁决的中间态；gitdir 不在工作树里，`git add .` 收不到。
② **必须落盘不能放内存**：裁决窗口是数据安全窗口，律师逐处裁完一份文件、还没点「确认选择」时把桌面端关了，
重开之后 `/status` 要能说出「这份已经合好了」，否则他会被要求把同一份文件再裁一遍——
而工作区里躺着的**已经是合并结果、不是冲突态**，第二遍裁出来的东西是错的。
`documentMerges` 里的 `state` 就来自它：有记录 = `MERGED`，没有 = `PENDING`（`MergeAnalysisService.documentMerges` :140-141）。
生命周期与合并窗口同寿：裁决提交成功后 `clear`（**提交成功之后才清**，提交失败时记录还在、律师重试一次照样能收尾），
中止合并时也 `clear`（`WorkSessionService.abortAdopt` / `CloudSyncService` :1083）。
读写两档的失败处理是反着的、都是有意的：**读不回来按空处理**（后果是律师重裁一遍，比拿一份解不回来的记录去收尾安全）、
**写不进去当场抛 `VersionException`**（写不进去 = 合好的文件没人记得，收尾时会被当成没合过）。

**四个新端点（`VersionController`，spec §4.3–§4.5、§4.7）**：

| 端点 | 干什么 | 要点 |
|---|---|---|
| `GET /version/merge/analysis?path=` | 一份冲突文件的完整 `Analysis`（含 overlaps 三栏文字、`plan`、`baseUnits`） | 裁决界面**按需**拉，**不塞进 `/status`**——一份几百段的合同这几个字段是几十 KB，每 120 秒推一遍纯属浪费。响应的 `data` 直接就是 `Analysis`（不再裹一层），前端 `services/mergeDraft.js` 按这个形状读 |
| `POST /version/merge/resolve-file` | docx：客户端把引擎导出的字节传上来落盘 + 记一条待决记录 | multipart（`decisions` 是一段 JSON 数组文本，multipart 字段装不下结构化对象）。**只是「这一份我处理完了」，不是收尾** |
| `POST /version/merge/resolve-structured` | xlsx/pptx：合并件由后端 POI 按 `decisions` 拼 | 这两类不需要引擎，字节不必在客户端和服务端之间走一个来回；`decisions` 为空即自动模式（另一侧独有的改动全部合入） |
| `GET /version/provenance?fileId=&ref=` | 这份文件每一段 / 每格 / 每页最后是哪一版改的，外加编辑器顶上那条小条要的三个文件级字段（`versioned`/`dirty`/`fileVersion`） | 见下方「逐段溯源」与「版本身份小条」 |

两个 resolve 端点共用 `landMerged`（:793）落盘 + 记录 + 回执，计数**取自分析结果而不是信客户端报上来的数**，
且只在自动模式下有意义（逐处裁决的账在 `decisions` 里）。
入口校验是 `requireConflictPath(projectId, path, ctx)`（:826），**两道都不能省**：
路径不在本次冲突清单里 = 这个端点成了「往项目里任意写文件」的口子，而随后的 `git add .` 会把它收进律师的历史；
`ctx` 对不上 = 客户端手里那份冲突对象是上一个合并窗口的，往当前窗口里写的是另一件事的字节。
`ctx` 的判定链 `currentMergeContext`（:851）与 `/status` **逐字同序**（sessionEnd → cloud → adopt），只是不拼 payload。
三方合并服务缺席（老部署 / 手工 new 的单测）时 `requireMergeServices`（:867）回一句 userFacing 的
「逐处合并现在用不了，请整份选择」——冲突窗口退回 v2 的老形状，`documentMerges` 为空即全部整份三选一。
**收尾不在这四个端点里**：真正落成版本的仍是三个既有 resolve 端点（`/session/resolve-end`、`/draft/{id}/resolve`、
云端取回裁决），逐处合好的那些文件在裁决清单里的值填 `MERGED`。

**`Resolution.MERGED` 是第四档裁决，它的护栏在两个类里各写了一份、口径必须逐字相同**：
`WorkSessionService.requireMergedHasPendingRecord`（:161，采纳 + 结束工作撞车）与
`CloudSyncService.requireMergedHasPendingRecord`（:1212，云端取回）。
这个值的意思是「这份文件的最终字节已经在工作区里了」，而那份字节是 `resolve-file` 写下去的、同时留了待决记录；
**没有记录就说明工作区里躺着的还是合并前一侧的原文（C28 之前是带冲突标记的半成品）**，认下去 = 把半成品提交进主线并推给同事，历史永不重写、不可逆。
`pendingMergeStore` 缺席时一律判「没有记录」（宁可让律师重裁一遍）。
落地侧 `WorkSessionService.applyResolution`（:1668）对 `MERGED` **一个字节都不许再写**（:1675 直接 return）：
写 = 用合并前某一侧的原文把律师刚裁完的成果覆盖掉，而他不会收到任何提示。
`switch` 里那条 `case MERGED -> { }`（:1680）只为让穷尽性检查留着，别当它是实现。

**两条新尾注（`ProjectRepoService`，spec §4.6）**，与 `X-AWD-Resolutions` 同写在 `commitMergeResolution`（:1493）里：

- **`X-AWD-Merge-Context: adopt|cloud|session-end`**（:298）——**所有裁决提交都写，含这一版只有整份三选一、
  一处逐段合并都没有的**。理由：裁决尾注里只有裸的 `MAIN`/`DRAFT`，同一个标签在三语境里指向的物理侧完全不同
  （方向表见上方），没有这一行，提交历史就只能把「留了你这边」猜着写，**结束工作撞车那一档会把话说反**。
  值不在三个之内时只记一条 warn 并跳过这一行，**不为一行说明把律师的裁决提交打回去**。
  三个字面量在 `MERGE_CONTEXT_ADOPT`/`_CLOUD`/`_SESSION_END`（:903-905），三个调用点各拿一个、别再各写字符串。
- **`X-AWD-Merges: <path>=<mode>:<list>; ...`**（:307，`mergesTrailerValue` :917）——按路径排序
  （同一次合并在任何机器上生成同一行文本，理由同 `resolutionsTrailerValue`）。`mode=auto` 时 list 是
  `M<n>,T<m>`（两边各合入几处）；`mode=manual` 时是逐处 `<key><side><action>` 用 `,` 连接，
  `X`（律师自己改的）与 `F`（另一侧只改了格式）没有侧别，写成 `p9X`、`p20F`。整行的样子：
  `合同.docx=manual:p3MA,p7TA,p12MA,p9X,p20F,t1.2.3MA`。只有整份三选一的裁决**不带**这条尾注。
  上限 `MERGES_TRAILER_MAX_ITEMS = 500`（:896），超出截断并追加 `+N`；读侧 `parseDecisionItem`（:1029）
  认得 `+N` 不是一处裁决、回 null。编码：路径复用 `encodeResolutionPath`，单元键再多编一个 `,`（`encodeMergeKey` :981）——
  正常的键一个字符都不会变，这层只防工作表名里带分隔符时把一行截成几条假记录。
  side/action 不合法的条目**整条丢掉**（`decisionItem` :962）：写进去的是用户产物，宁可少记一条，也不能留一条解不回来的。
  读侧 `parseMerges`（:986）→ `VersionEntry.MergeSummary`，与写入侧的 `MergeRecord` 字段同构，
  分成两个类型只因为一个属合并包、一个属版本记录的出参。
- 两条尾注都由 `VersionController` 原样转进 `/version/history` 的 entry（`mergeContext` + `merges`，:513-514），
  老提交分别是 `null` 与空表。

**前端把尾注翻回人话**：`frontend/src/utils/historyMerges.js`（纯函数，**不许 import**）。
病灶是既有裁决文案把 `MAIN` 一律说成「你这边」，而 `MAIN` 的物理侧三语境不同——
`mergeSideLabels(t, mergeContext, names)`（:32）按语境取两侧称呼，**老提交没有语境尾注时两侧都用中性词、不猜**；
`historyMergeLines`（:101）每份文件一行，折叠阈值 `FOLD_AT = 6`（:24）、被折的处数单独回 `more` 供详情区展开；
`resolutionLine`（:135）管整份三选一那一条，语境缺席就保持旧文案——历史怎么写的就怎么读，不追认。
裁决清单的产出侧是 `utils/mergeReviewDecisions.js` 的 `collectDecisions`（:76），三块来源（同段冲突三选一 /
逐条修订 / 另一侧只改格式）按顺序拼，**同一段里若干条修订同样处置只记一次**（`pushUnique` :57）——
这是「哪一处、留了哪一边」的账，不是修订条数的账；脏值（侧别没映射上、处置缺席）宁可整条丢也不写进尾注。
裁决总览每一行的行态与文案在 `utils/mergeRows.js`：`mergeRowState`（:28）的判定顺序
（已合好 > 整份文件 > 需引擎但没引擎 > 自动合并失败 > 还在自动合 > 逐处裁决）**别按「看着顺」重排**——
把 `MERGED` 排最前是因为崩溃恢复后 `/status` 会同时给出 `decision=AUTO` 与 `state=MERGED`，
再显示成「正在合并」会让律师等一个永远不来的结果；把「整份文件」排在「非桌面端」前面是因为 pdf 在桌面端也只能整份选，
说成「去桌面端就能逐处合」是假承诺。`needsEngine` 只认 `DOCX`（:24）——判据错了 Web 端会把表格行也白白降级成整份三选一。
两个前端组件：裁决总览是既有的 `AdoptConflictDialog.vue`（三语境共用，加了逐处合并那几行与「打开合并比对稿」「重试自动合并」
两个动作），合并比对稿是新标签页 `components/version/MergeReviewTab.vue`（标签管道见 `ref/sidebar-shell/workbench-tabs.md` 的 `merge-review` 一条）。

**两侧的称呼与分桶键：人分不开时一律退到线上（`utils/mergeSideNames.js`，桌面端 v0.44.1 真机 A3）**——
`resolveMergeSideNames(t, sides, {mode, draftName})` 是这件事的**唯一**判定点，
`MergeReviewTab` / `AdoptConflictDialog` / `useDocumentMerge` 三处共用，不许各自再按 `self`/`authorName` 推一遍。
病根：一个律师用「稿」管对方的回稿——主线是他写的、稿也是他签的——两侧 `sides.*.authorName`/`self` 完全相同，
于是抬头、裁决总览那一行、右栏三选一按钮全写着「你」：「你改了 11 处 · 你改了 0 处」、「用你的 / 用你的 / 自己改」。
一个人拿「稿」管对方回稿是常见用法，不是边角。规则两条：
① **称呼**：两侧署名非空且不同 → 照旧（本人说「你」、对方说展示名，`byPerson=true`，一字不变）；
否则退到线的称呼，直接借 `historyMerges.mergeSideLabels`（提交历史那几句用的就是它，两处说法必须一致），
采纳语境另有稿名 `version.mergeSideDraftNamed`（「稿《对方第三版回稿》」）。
② **`mainKey`/`otherKey` 是喂给引擎的署名，也就是修订的分桶键，出参保证互不相同**——
引擎 `build_merge_draft` 按修订作者分桶，ReviewPanel 的 `mergeSideOf` 也按它分（B13 起只认带 `\u2060` 标记的合并修订），
两侧署名一样就把两边的修订全算进一桶，块 2 的分组与 `X-AWD-Merges` 尾注里的 M/T 一起错（进用户产物）。
`byPerson` 时 key 仍是两位的**真名**（引擎署名不变）；分不开时 key 就是线的称呼。
稿名只有 `AdoptConflictDialog` 知道，所以它经 `openMergeReviewTab` 的 `mergeSpec.draftName` 传给标签页。

**「改了几处」只认后端的三方比对，绝不用引擎按作者分桶的那两个数**——
`Analysis.mainChanges()`/`otherChanges()` 数的是两边各改了几个**单元**（`countChanges`，与署名无关），
这正是律师心里那个数（主线改 2 处、稿改 5 处）。`MergeReviewTab` 的抬头取 `analysis.mainChanges/otherChanges`，
`useDocumentMerge` **刻意不把** `draft.mainCount/otherCount` 挂到行上（引擎那两个是「这个作者名下有几条修订」，
两侧同名时就是 11/0），`mergeRows.mergeRowText` 因此退回 `mainChanges/otherChanges`。
配套：`MergeAnalysisService.documentMerges` 只在待决记录 `mode=auto` 时才放 `mainCount`/`otherCount`——
逐处裁决的记录上那两个是 0（账在 `decisions` 里），端出去界面就写成「已合并：主线改的 0 处、稿《X》改的 0 处」，
而律师刚亲手裁过好几处。**键缺席是契约**，前端据「有没有这个键」决定退不退回 `mainChanges`。

**自动合并的编排在前端** `frontend/src/composables/useDocumentMerge.js`（纯工厂，依赖全注入，`node --test` 直接跑）。
三语境共用同一个入口 `onConflictStatus(conflict, ctx)`（:177）：`AUTO` 的 docx 借一个**不绑标签页的隐藏引擎实例**
比较 + 重放 + 全部接受 + 导出 → `resolve-file(mode=auto)`；`AUTO` 的 xlsx/pptx 直接 `resolve-structured`（不碰引擎）；
`MANUAL`/`WHOLE` 不动、交给裁决总览。三条不变式各有一个用例：
① **有任何一份不是 `MERGED` 就不收尾**（`finalize` :139）——律师还没被问过，收尾等于替他做了决定；
② **幂等**：按 `(另一侧 tip, path)` 记账（:46-52），`/status` 120 秒一轮、面板每次刷新也会再调一次，同一份文件不重放、
同一次冲突不重复收尾；用 tip 而不是 projectId 做前缀，是因为中止一次合并后重新撞车时 MERGE_HEAD 会变、那时应该重跑；
③ **引擎回 `success:false`（尤其 `stage:'align'`）时一个字节都不写回去**——那份导出件的段落是错位的，写回去比不合更糟。
另一侧「只改了格式」的段带不过来（文字重放带不动格式），这**不是失败而是「不能静默合」**：整份降成 `MANUAL`（:96），
让律师在合并比对稿里看见那几段自己套格式。
`state.rows` 每轮要把上一轮挂在行上的前端字段（`failed`/`formatOnlyCount`/实际处数）保留下来（:192-195）——
`/status` 每轮都给一份全新的 `documentMerges`，直接覆盖会把「自动合并失败」抹成「正在合并」，
律师看到的是一个永远转不完的圈。
借来的隐藏实例**必须在 `finally` 里归还**（`withHiddenEngine` :63）：不还的话每撞一次车就多留一个常驻 LOWA 实例（数百 MB），
律师那边表现为越用越卡。
两个准备动作（取三份字节 + 拉分析、喂给引擎）抽在 `services/mergeDraft.js`，**自动合并与合并比对稿标签页共用这一份**——
两处的输入必须完全一致，否则「自动合出来的」和「律师在比对稿里看到的」是两份不同的文档，而这件事没有任何测试能自动发现。
三语境里「另一侧」的 tip 字段名不同（`adopt=draftTip` / `cloud=cloudTip` / `session-end=sessionTip`，`otherRefOf` :26）：
取错只是幂等键与取字节的 ref 错，**不会静默写错数据**（后端按 `MERGE_HEAD` 反查、不信客户端），但拿不到字节就合不成。

**xlsx/pptx 的合并件由后端 POI 拼，一律以主线侧文件为底逐格 / 逐页改，不重新拼一份**
（`XlsxMerger.merge` :45 / `PptxMerger.merge` :66）：表格里除单元格值以外的一切（条件格式、数据验证、图表、打印区域、
冻结窗格、透视表）与演示文稿的母版、版式、主题、页面尺寸**没人动过就不该被合并动到**，而 POI 重建工作簿 / 文稿必丢这些。
xlsx 只 `setCellValue`/`setCellFormula` 那几格，别的一律不碰；另一侧把某格清空了要**删掉**主线那一格而不是写空串
（空串会留下一个「看着是空、其实有格子」的脏格）；改了公式要 `setForceFormulaRecalculation(true)`（缓存里是上一版算出来的值）。
逐格 / 逐页裁决时，**另一侧独有的、没被问到的改动仍然自动合入**（`keysToTake` :86 / `accept` :346）——
律师只被问了两边都动过的那几处，没被问到的不该因为进了裁决界面就丢掉。
「判给另一侧」的判据两处同源：`side=T action=A`，或等价的「拒绝主线这边」`side=M action=R`（`takesOther`/`isTakeOther`）。
pptx 另有**两条对齐路径**：正常按 `sldId`，两份文件的 sldId 一个都对不上时退回按「标题 + 文本」相似度对齐
（字符二元组 Dice 系数，`SIMILARITY_FLOOR = 0.6`，:58/:249），退回路径**不信 `plan`**（它是按 sldId 算的、
这时必然是「整份删光再整份新增」），改用 `baseUnits` 里的共同上一版页文本自己做一遍三方比较。
**实测（2026-09-14，LOWA 24.2.8-zhcn-r5，无头）：引擎导出的 pptx 不保留 sldId**——三页 pptx 的 `901/777/512`
往返一次变成 `256/257/258`（即「页序 + 256」，页数 / 页内容 / 页序都没变），也就是说
**凡是经过编辑器保存过的 pptx，它的 sldId 只是页码的另一种写法，不是页的身份**。
两份都出自引擎、页数相同时 sldId 会「碰巧全对上」，这时按 sldId 对齐等同于按页序对齐，一旦中间插过页就整体错位；
判据 `sharesAnyId`（:85）只识别得了「一个都对不上」，识别不了「对上了但没意义」——
**这一层要在 `ThreeWayAnalyzer` 一起改才自洽**（页键与 overlaps 也是按 sldId 算的），不要在 `PptxMerger` 里单独绕开，
否则裁决界面上的页键与这里的对齐会各说各话。

**已知限制（都是取舍，不是待修的 bug）**：
- **另一侧「只改了格式没改文字」的段自动合不过来**——文字重放带不动格式。这一档不静默丢掉：引擎把它列进 `formatOnly`，
  整份文件降成 `MANUAL`，律师在合并比对稿第 3 块看到那几段自己套；尾注里记一条 `F`（只记录、没有侧别也没有处置）。
- **样式表、页面设置、页眉页脚、编号定义一律不进比对单元**——三个读单元器只读段落 / 单元格 / 页的**文字**。
  两边同时改了样式表，合并结果取主线那一份，界面上不会有任何提示。
- **耗时**：单路径 5 秒闸之外没有并行，一次冲突窗口里 N 份文件就是 N 次串行分析（缓存之后每轮 `/status` 才是 O(1)）；
  溯源第一次对着老文件回溯几百版会超过 30 秒请求预算、回 `computing`，这是设计里就接受的（提交钩子预算正是为了摊掉它）。
- **`XlsxMerger` 写值前必须先清掉目标格的 inlineStr 形态**（`copyValue` 首行 `clearInlineString`）：POI 的 `XSSFCell.setCellValue(String)` 碰上 `t="inlineStr"` 的格子只写 `<v>`、不动 `<is>`，而读回走 `<is>`——另一侧的改动会被静默吞掉、合并「成功」但内容是旧值（SXSSF inline-string 模式与部分 JS 导出库产出的工作簿都是这形态，app-e2e J14 那轮用 POI 探针抓出来的）。护栏 `XlsxMergerTest.inlineStringCellsTakeOtherSideValue` / `.inlineStringCellOverwrittenByNumber`。
- **pptx 页序只在律师显式裁决 `order` 这一处时才重排**（`PptxMerger.merge` :73 的 `takesOther(decisions, ORDER_KEY)`）：
  自动模式下页序一律保持主线那一份。

## 已知地雷（节选）

52. **`MergeChunk` 的坐标不是基线坐标，转成基线区间是 `analyzeSequence` 自己做的事**（dev-board#630）——JGit 的 `MergeChunk.getBegin()/getEnd()` 是**它自己那条序列**（`sequenceIndex` 0=base / 1=ours / 2=theirs）上的下标：非冲突块拿到的是 ours 或 theirs 的下标，冲突组里 BASE 那一片才是基线下标。`ThreeWayAnalyzer.analyzeSequence`（:104-151）因此自己维护一个 `basePos` 游标，非冲突块的基线终点靠 `nextBaseBegin`（:163）往后找下一个 base 片的起点；冲突组里没有 BASE 片（两边在同一处各插了东西）时 `baseStart == baseEnd`，`toChunk` 据此判成 `INSERT`。**`Chunk.baseStart/baseEnd` 是对外承诺的基线坐标**——引擎的重放计划、`overlapsOf` 取三栏原文、pptx 的页键全按它算，直接把 `MergeChunk` 的下标当基线下标用，后果是整份文档的重放位置系统性偏移，而对齐核对（`stage:'align'`）只会告诉你「对不上」、不会告诉你偏了几位。改这段前先看懂 `basePos` 是怎么推进的。

53. **修订作者只在同一条 worker 命令内设得住，所以「比较 + 重放」整条链必须在一条命令里跑完**（spike A2 实证）——`execCommand` 每条命令开头都会把署名重置成本机用户，跨命令切作者必然失效：spike 第一轮两侧修订全签成「本地用户」就是这么来的，而合并稿的全部价值就在于「哪一处是谁改的」。`build_merge_draft` 因此是一条巨长的命令（office_thread.js :5869），`merge_take_other`（:6125，拒旧修订 → 切作者 → 写入 → 接受）同理。**不要为了「可读性」把它拆成几条原语**，也不要在宿主侧用两次 `run()` 去「先设作者再写入」。契约细节见 ref/doc-editor/compare-and-merge.md 的「三方合并的引擎原语」。

54. **`MERGED` 没有待决记录时走的是 userFacing 异常，不是 400**——两处护栏（`WorkSessionService.requireMergedHasPendingRecord` :161 / `CloudSyncService` :1212）抛的是 `VersionException.userFacing`，本控制器的异常处理器把它转成 **HTTP 200 + `code != 0` + 原文 message**（「这份文件还没有合并好的结果，请重新处理一遍」）。前端不要按状态码判这一档，按 `code`/`message` 判；也不要把它当成「请求非法」去加参数校验——它是一个**状态**问题（工作区里躺的是半成品），律师重走一遍逐处合并就好了。

55. **pptx 页序只在律师显式裁决 `order` 那一处时才重排，自动模式一律保持主线页序**（`PptxMerger.merge` :73）——`adoptOtherOrder` 取的是 `takesOther(decisions, ORDER_KEY)`，`decisions` 为空（自动合）时恒 false。这是有意的：页序冲突在 `ThreeWayAnalyzer.analyzeSlides`（:319-324）里只有**两边都改了页序**才会记成一条 overlap，而一旦记了这份文件就进 `MANUAL`、根本不会走自动合；反过来「只有另一侧改了页序」不算冲突、也**不会**被自动搬过来。要改这条行为，判定侧（`orderOf` 的口径）与合并侧（`adoptOtherOrder`）必须一起改，只动一头会出现「界面上问了、落盘没动」或「没问就重排了」两种都很难查的形态。
