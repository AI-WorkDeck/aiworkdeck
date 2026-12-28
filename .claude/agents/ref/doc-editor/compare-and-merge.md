# doc-editor / 文档比对与三方合并

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Desktop text comparison isolation (dev-board2446)

The desktop main application forbids workers because Chromium can attribute their requests to the privileged owner frame. `DocDiffViewer.vue` keeps its toolbar but sends text/options through `desktopDiffFrame.js` to an owned, separate loopback iframe served by `zetaoffice-server.js`. Monaco runs there with no preload/backend authority; messages bind source, origin, lifecycle and revision. Document text remains in memory. H5/server comparison is unchanged. The exact Monaco worker HTTP path is the only canvas worker source, with restrictive response CSP. File-worker exceptions are unsafe because Electron does not deliver their response policy reliably. `desktop/tests/doc-diff-worker-policy.electron.cjs` covers actual changed documents, controls, multiple panes, lifecycle, worker attacks and responsiveness; LOWA remains in its existing editor partition.

## 三方合并的引擎原语（dev-board#630/#632，office_thread.js）

律师版三方合并的引擎半边：后端算出「哪几处两边都动了、另一侧该怎么重放」，引擎把它做成一份
**可编辑、两位作者署名分明**的合并比对稿。领域契约（单元键、`plan`/`baseUnits` 的来路、尾注怎么写）
见 ref/version-control/three-way-merge.md 的「三方合并与逐段溯源」，这里只记引擎这一侧。

**两个公共件先看**（`compare_document` 与 `build_merge_draft` 共用）：

- `compareWithBytes(raw, url)`（:2948）—— 把字节写进 MEMFS（`SimpleFileAccess` + `SequenceInputStream`，
  写前先 `kill` 掉同名旧文件）再派发 `.uno:CompareDocuments`，成功回 `{success:true, redlineCount}`，
  失败回 `{success:false, stage, message}`，`stage ∈ input|memfs|dispatch`。派发完必 `invalidateParaIndex()`。
  **修订署名必须由调用方在同一条 worker 命令里先设好**——这个函数自己不碰作者。
  字节形态由 `toUnoByteSeq`（:2936）统一（Uint8Array / ArrayBuffer / 普通数组都收，结构化克隆跨 relay 与 worker
  两跳后形态不定），转成 zeta.js 能喂给 UNO 的 signed 数组。
- `paragraphScan()`（:2985）—— 正文顶层段落的「归一文字 + 格式指纹」快照，每段一条 `{norm, fmt}`。
  指纹取四个段落属性（`ParaStyleName`/`ParaAdjust`/`ParaFirstLineIndent`/`ParaLeftMargin`）+ 七个字符属性
  （`CharWeight`/`CharPosture`/`CharUnderline`/`CharHeight`/`CharColor`/`CharFontName`/`CharFontNameAsian`），
  用 `|` 拼成一串。它存在的唯一理由是找出另一侧「只改了格式没改文字」的段——
  **这件事不能靠 `.uno:CompareDocuments`**：真机实测（24.2.8-zhcn-r5）该命令只产出 Insert/Delete 两类修订，
  整段加粗这种纯格式改动**一条都不报**。归一用 `mergeNormalize`（:2930），与后端 `DocxUnitReader.normalize`
  和前端 `normalizeUnitText` 逐字同口径。

**四条新原语的契约**：

| 原语 | 入参 | 成功出参 | 失败 |
|---|---|---|---|
| `build_merge_draft` | `{baseBytes, mainBytes, otherBytes, mainAuthor, otherAuthor, plan:{mainChunks, otherChunks}, baseUnits, name}` | `{success:true, name, revisions, count, mainCount:0, otherCount, keptPending, replayed, conflicts:[单元键], conflictSides:[{key, paraKey, side:{segs, markRev, unsupported}, mainSide}], formatOnly:[{paraKey, preview}], recreated:[{type, author, text, date, para}], elapsedMs}` | `{success:false, stage, message, elapsedMs}`，`stage ∈ load-other｜load-base｜load-main｜align｜align-other｜replay｜pending-redlines` |
| `merge_take_other` | `{paraKey, side, author, order}`（`side` = `conflictSides[].side`；没有就拒做，免得把另一侧已删的字写回正文） | `{success, paraKey, recreated, revisionCount, text}` | 走 `tableFail`；带着搬不过来的修订时附 `stage:'pending-redlines'` |
| `resolve_merge_mechanics` | `{action:'accept'｜'reject'}` | `{success, resolved, kept}`——只处置署名带 `\u2060` 的合并修订，处置完核对其余修订一条没变 | `tableFail(message)` |
| `sheet_get_active_cell`（:6165） | 无 | `{success:true, sheet, address}`（`address` 是 `B7` 这种 A1 写法） | `{success:false, error, message}`；非 Calc 文档明确拒绝 |
| `slide_get_current`（:6184） | 无 | `{success:true, slideNumber}`（**1 基**，与 `slide_goto` 同口径） | `slideFail(...)`；非 Impress 文档明确拒绝 |

后两条是**逐段溯源**里「当前这一格 / 当前这一页」的取数原语：段落级用 `get_review_context` 的 `paragraphIndex`，
表格与演示文稿这两条是它的对应物。**编辑器顶上那条小条自 dev-board#672 复测（2026-09-16）起是文件级的，不再用它们**
（见 ref/version-control/provenance.md 的「版本身份小条」）；两条原语本身是引擎公开 API，`lowa-e2e` 组 34 有用例，不要当死代码清掉。

**`build_merge_draft` 的链路**（顺序是硬的；台账 B13 起，详见 ref/version-control/three-way-merge.md「待处理修订」）：
① 载入另一侧 → `paragraphScan()` + `docRevisionSegments()`（每段的修订结构：P/I/D/ID 片段 + 段落标记修订）；
② 载入共同的上一版 → `paragraphScan()`，文字相同而指纹不同的落进 `formatOnly`，对不上的段**不猜**；
③ 载入主线侧，**原样，不做原生比较**（比较会和原有的待处理修订叠在一起、还会多出段落）；
④ **对齐核对**：按 `mainChunks` 推段序位移，先比段数总量，再对未被主线改过的段比「接受了修订之后」的文字
（`acceptedText`，与 POI 取字同口径——不用 `para.getString()`，模型里删掉的字也在），对不上整份退回 `stage:'align'`；
⑤ 以「对方 + `\u2060`」署名按 `otherChunks` 里 `conflict=false` 的块**从后往前**重放：正文段落走
`rebuildParagraphFromSide`（清掉这段原有的段内修订 → 写入对方定稿的文字 → 按原作者做回对方的待处理修订），
新增段走 `insertParasAfter`（文字 + 段落标记插在下一段开头），整段是一条待处理插入的以原作者插入；
表格单元：两边格里都没有待处理修订的照旧 `writeTrackedText`；有的，单段格走 `rebuildParagraphWith`（台账 B13b），多段格停在 `pending-redlines`。重建的修订署名带 `\u2061`，宿主导出后还原。
最后恢复 `humanAuthor`。同一段两边都改了的块不重放，另一侧这一段的结构进 `conflictSides` 交给面板。

**三条地雷**：

- **修订作者只在同一条 worker 命令内设得住**（spike A2 实证）——`execCommand` 每条命令开头都会把署名重置回
  `humanAuthor` / `AI WorkDeck`（见 `setRedlineAuthor` 的说明），跨命令切作者必然失效。
  spike 第一轮两侧修订全签成「本地用户」就是这么来的，而合并稿的全部价值就在于「哪一处是谁改的」。
  所以 `build_merge_draft` 是一条巨长的命令、`merge_take_other`（清这段原有修订 → 写入 → 按原作者做回 → 只接受合并修订）同理，
  **不要为了「可读性」把它们拆成几条原语**，也不要在宿主侧用两次 `run()` 去「先设作者再写入」。
  两条命令都在每个出口（含失败出口）恢复 `humanAuthor`（`restoreAuthor` :5872 / :6150、:6153）——漏一条，
  律师接着手打的字就会签成同事的名字。
- **`.uno:EditDoc` 在 r5 上根本不生效**（spike A5 真机实测）——`compare_document` 里那一句派发（:5848）留着是历史，
  版本对比标签页的只读靠的是「宿主没有任何保存路径」，不是靠它。`build_merge_draft` 因此**刻意不派发它**：
  合并稿本来就要可编辑。**别再拿这条命令去实现只读**，也别因为「看起来没用」把 `compare_document` 那句删掉之后
  以为只读性变了——两处的只读性从来都不由它提供。
- **`.uno:CompareDocuments` 会弹 LO 原生的「管理修订」对话框，唯一压得住它的是「派发前把 LayoutManager
  藏掉」**（dev-board#631，2026-09-14 真机实测，无头壳同样复现）：LayoutManager 可见时这条派发顺手
  `ToggleChildWindow(FN_REDLINE_ACCEPT)`，对话框压在正文上、吃掉点击。**`NoAcceptDialog` 属性本引擎不认**
  （带上它对话框照弹，别再往那条路上走）。所以 `compareWithBytes` 在派发之前调 `hideNativeChrome()`
  （`lm.setVisible(false)`，:2948 上方）。位置不能往前挪也不能交给宿主：**`load_document` 会把藏好的 chrome
  重新拉出来**（实测 `set_chrome{all:false}` 之后 `load_document`，`isVisible` 读回 true），而
  `build_merge_draft` 内部连做三次 `load_document`，比较是这条链里最后一个会重建 chrome 的动作。
  顺带这也补上了 dev-board#631 的另一半：`MergeReviewTab` / `VersionCompareTab` 都不是 `LibreOfficeEditor`、
  没有 `EditorToolbar`，而**藏原生外壳的唯一调用点就是 `EditorToolbar.bootstrap()` 里那一句 `applyChrome(true)`**
  ——所以那两个标签页此前整套菜单栏/两排工具栏/状态栏/右侧栏全露着。lowa-e2e 组 13 与组 34 各有一条
  「先把 chrome 全开、命令跑完断言 `set_chrome({}).visible.all === false`」的守卫，摘掉 `hideNativeChrome()` 即转红。
- **字符格式必须从跨整段的文字游标上读，不能问段落对象**（真机实测）——段落对象自己的 `CharWeight` 给的是
  **段落默认值**，整段加粗时读回来仍是 100，只有 `el.getText().createTextCursorByRange(el)` 建出来的游标读得到 150
  （`paragraphScan` :2995）。照段落对象读的话，「另一侧把整段加粗了」这一档会被判成「没改格式」，
  那几段既不重放（文字没变）也不进 `formatOnly`，律师那边表现为**同事的格式改动凭空消失且没有任何提示**。

**对齐核对不许放水**：`baseUnits` 为空直接 `fail('align', …)`（:5885），段数对不上、任一未改段文字对不上也都整份退回。
宿主侧 `useDocumentMerge` 收到 `success:false` 时**一个字节都不写回去**——那份导出件的段落是错位的，写回去比不合更糟。
lowa-e2e 组 34 最后一项就是篡改一条 `baseUnits.norm` 后断言必须回 `stage:'align'`（还原病灶即转红）。

## 两份 DOCX 独立比对稿（dev-board#1120）

文件树 CompareDocDialog → fileOpenTabs 保存屏障 → utils/docxComparison.js 借临时实例 → `build_comparison_document` → 导出并释放 → `POST /api/projects/{id}/files/comparison` → 打开普通 LibreOfficeEditor。DOCX 不再走 DocDiffViewer；非 DOCX 保持文本比较。`compare_document` 仍只供原来的版本展示标签使用。

- 新原语按最终文本比较副本，字符模式临时设置后恢复；基础字节直接交原生比较读取（原生按 ShowInsert 读取基础最终正文），新版仅有旧修订时接受，省去基础版的额外 load/export。压力测试必须加载完整中文字体：缺字体的隔离环境曾导出超时，补齐后同一样本恢复正常；不能把该环境的耗时归因于比较算法。
- ProjectFileController/ProjectFileService.createComparison 校验两来源和 SHA-256；DocxComparisonFinalizer 核对双向正文、补标准 move 标签和批注锚点，结果暂存到 `.awd` 后独立创建，回滚清理文件。源变化 HTTP409 `SOURCE_CHANGED`；成功返回 ProjectFile 直接对象。
- `list_revisions.movedId` 来自原生 RedlineMovedID，>1 才是已配对移动；类型仍为 Insert/Delete。审阅列表和气泡以此显示移出/移入，不根据同色或文字猜类型。
- 导出 DOCX 前用 `repairMoveRangeBookmarks` 按原生 RedlineMovedID 的完整删除/插入组修复配对书签；只修复确定配对，保留普通及孤立书签。RedlineStart/End 是无序 Point/Mark，必须比较范围后取首末，不能假定 Start 在前。只读命令临时切换 final/all 可能破坏书签；不要为规避它改掉既有 margin-view 读取契约。真实客户端已验证移动句内编辑、自动保存、关闭重开两轮，配对与批注仍保留。
- 批注一次扫描并按 run 边界插回，避免逐批注扫描全文。重复条款不猜移动。复杂批注资源不能安全复制时明确失败，不能静默丢内容。
- 原生 CompareDocuments 不比较脚注/尾注内部文字及引用域指令。`DocxComparisonNotes` 按正文双投影的脚尾注引用位置匹配实际 note，补内部文字和整段增删；旧片段依赖按需复制并重映射关系。`DocxComparisonFields` 把完整字段作为原子，补 REF/PAGEREF/CITATION 等指令修订，按字段语义校验两侧，缓存显示重算不算正文丢字。正文批注与脚尾注引用位置都使用同一字段原子坐标，不能重新按缓存字数映射。
- `DocxComparisonTables` 仅将结构、段落属性及文字格式都可保真的普通表格替换细化成单元格内修订；行列/合并单元格/复杂内容保留原生结构修订。候选接受和拒绝侧格式都必须能还原；相同文本不同格式不能只保留新格式。表格源文本计数预先建索引，避免逐表重扫全文。结构修订行中的批注会阻止 Writer 删除空行，故移到稳定正文点锚并在批注中附原稿/新稿与原位置摘录；普通单元格文字修订仍保留原锚点。相邻整表替换间保留一个无文字段落，防止 Writer 合并两表而继承错误列宽；接受/拒绝后该空段仍在。
- 引用域需要资源与指令一起保留：按接受与拒绝两侧位置恢复 REF/PAGEREF 目标书签，避免同名书签仅存在于新增修订中而拒绝后悬空；`DocxComparisonBibliography` 合并双方书目 Sources；同 Tag 不同定义不能悄悄覆盖。全部接受/拒绝后刷新字段缓存，防止 REF 继续显示新旧混合文字。字段缓存内的制表/换行同样纳入原子坐标；引用目标书签仅覆盖缓存一部分时明确失败，不能压成空点。跨段或嵌套字段等尚不能完整处理的结构明确失败；不将这些边界称为全量 Word 格式兼容。
- 交互比对的比较/导出使用专用无截止等待（#1123，见下）；其他调用仍保留预算，超时返回专门提示且不落盘。计算中取消立即释放已取得的隐藏实例，迟到实例也归还；每流程仅释放一次，旧流程收尾不得覆盖新流程状态。保存阶段不可取消。
- #1120 历史压力结果：2000 页稀疏修改样本通过比较、末页显示、编辑保存重开；同规模每页修改样本在原生字符/词/自动三模式均达到 180 秒超时，不能宣称全面支持密集修改。后者峰值浏览器进程树 RSS 约 2.58 GiB，独立页面有响应，但没有完成可用产物。
- 验证：`tests/lowa-e2e/comparison-document.mjs`、`comparison-large.mjs`，`tests/lowa-unit/comparison-document.test.mjs`，project-home `docx-compare-{flow,transport}` 与保存屏障，后端 `DocxComparisonFinalizerTest`、`ProjectFileComparisonTest`、`ProjectFileComparisonControllerTest`。2000 页测试是隔离压力测试，不属于每次 PR 的普通小回归。

- 隐藏实例借用与导出兜底（教程问题 88，dev-board#1713）：`acquireLibreHiddenInstance` 先借已 ready 的空闲预热备胎（只打 `borrowed`，**不翻 `hidden`**——可见/隐藏两桶是不同 v-for 与 key，翻了会卸掉热引擎再冷启一台）；`borrowed` 不许过继、不被低内存策略清掉，归还后 `scheduleLibreSpare`。`isCancelled` 选项让取消比对时立即释放仍在冷启动的实例。`runDocxComparison` 的导出阶段加 5 分钟上限（`EXPORT_STAGE_TIMEOUT_MS`，超时 `editor.compare.failTimeout`）；build 阶段仍按 #1123 不设截止，靠对话框 5 分钟无进展提示 + 取消。回归 `compare-engine-reuse-timeout.test.mjs`。

### 连续载入的模型释放（dev-board#1121）

`load_document` 成功绑定新模型、安装监听器并恢复视图后，清除旧模型修改标志并关闭旧组件；空输入、两种导入都失败或返回同一模型时不关闭当前模型。`_default` 会保留已修改组件，32 次载入曾累积 33 个模型，导出触及固定 1 GiB WASM heap 而超时；操作系统 RSS 不是 WASM 剩余内存。比较完整序列必须在原所有断言通过后验证 components=1。原生压力测试保留完整 console/pageerror，以免把 OOM 误判为计算慢。

### 隐藏实例的响应式释放（dev-board#1122）

`acquireLibreHiddenInstance` 返回的句柄持有原始 spare，而 `libreSpares` 中的条目经 Vue 代理。释放必须按正整数唯一 key 删除，不能用 raw/proxy 身份比较；否则取消或生成结束仍残留隐藏 webview。`libre-hidden-release-reactive.test.mjs` 使用真实 Vue reactive 数组覆盖释放、迟到旧句柄、冷启动超时与无效句柄。


### 大文档比对等待与明确故障（dev-board#1123）

- 交互 `runDocxComparison` 的 build/export 传 `callOpts.waitForCompletion:true`，hidden handle → relay → worker client 全链透传，两个等待层均不设命令截止；仅允许 `build_comparison_document`、`export_document` 选择此策略。普通导出、AI 命令和后端预算表保持原策略，冷启动仍单独有启动上限。
- LibreOffice 24.2 原生 `SwDoc::CompareDoc` 是同步调用，没有逐页/StatusIndicator 回调。worker仅在加载新版、归一已有修订、开始原生比较的真实边界发送stage；编排另报读取/启动/导出/保存。不能用UI计时、CPU活跃或持续动画当作引擎正在取得进展的证据。
- CompareDocDialog宿主计时不依赖worker：总耗时跨stage保留，5分钟无新stage提醒“可能仍在计算，也可能已停滞”。用户选继续等待只重新计警示间隔，不重复发命令、不重启引擎、不清总耗时；无新stage再过5分钟再次提示。关闭、结束、卸载清timer；保存阶段仍禁取消。
- LOWA实际runtime会把enumerable `Module.onAbort` 从pthread转主线程。boot注册onAbort→可选onFatal→editor-main发不含原始诊断的 `engine-failed`，relay以 `EDITOR_ENGINE_FAILED` 结束pending。渲染进程退出在重启防抖前dispose；dispose立即结算全部pending并拒绝后续复用，不能仅退订让无期限请求悬挂。
- 隐藏实例监听engine-failed/boot-failed后释放，冷启动不再为已知失败等满启动预算；运行中finally同样按唯一key释放。原生同步比较收不到协作cancel，用户取消仍依靠销毁专用webview/worker并作废会话。不能将“5分钟无阶段变化”断言为死循环或已确认死机。
- 回归入口：`tests/zeta-relay/{comparison-wait,engine-fatal}.test.mjs`、project-home `{compare-dialog-progress,comparison-engine-exit,docx-compare-flow,libre-hidden-release-reactive}.test.mjs`，以及真实隔离Electron长等待/取消/故障注入验收。onAbort人工注入只能证明回调链，不等同于自然OOM复现。

- #1123 隔离 Electron 实测：同历史 SHA 的 2000 页密集修改样本本轮原生比较 84.2 秒、build 88.1 秒、导出 15.2 秒；两侧 OOXML 文字投影与来源一致，末页中文/修订可见，键盘输入落盘并正常关闭重开。算法未改，不能把耗时差异归因为取消截止。真实时钟无回应注入（未调用 native）超过 180 秒保持等待、约 304 秒提示，继续不重发、取消释放且同页重试成功；onAbort 回调及隐藏 guest 崩溃人工注入分别约 685ms/1060ms 结束等待，随后同页重试成功。证据入口为本机 `~/.codex/handoffs/2026-10-01-docx-compare-progress/host/ACCEPTANCE.md`，不代表任意复杂 2000 页文档或自然 OOM 已验证。
