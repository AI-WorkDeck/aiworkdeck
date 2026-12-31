# doc-editor / 引擎堆、换引擎与 UNO 代理释放

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 引擎堆 1 GB 与换引擎（R-086 浸泡，2026-11-14）
- 现象：150 页合同（修订开启）在可见标签上每轮自动保存漏约 10 MB，约 30 轮引擎 OOM 中止；中止后画布停在最后一帧像能编辑，保存永远失败。
- 根因三层：① zetajs 代理只在 V8 GC 时释放（FinalizationRegistry），worker JS 堆小到几乎不 GC → 加 `zetajs.release()`，段落索引换下的旧数组在无命令在途时显式释放；② 宿主 `__agent` 读切修订视图再切回，每次切都清索引 → 索引按视图存放（`parkedParaIndexes`），正文没变（`reviewRevision`）就原样取回；③ **LibreOffice 原生侧**逐段 `nextElement` 约 0.9 KB/段、每次 `load_document` 约 22 MB 收不回（释放代理、重装文档都收不回）→ 宿主兜底：保存后 `get_engine_heap`（不分配内存的高水位扫描，**绝不用 malloc 探**），过阈值在安静、已全部保存、不在输入法组字时换新引擎并恢复光标位置（`get_view_position`/`restore_view_position`）。
- 地雷：控制器 `restoreViewData` 运行期调用不生效，位置一律按光标恢复。阈值/间隔可不发版调：localStorage `awd.engineHeap` = `{"recycleAt":0.7,"checkEveryMs":60000,"hardAt":0.85}`。
- 硬上限（dev-board#2174）：一直在打字/撤销时 8 秒安静门永远不开。堆在脏文档上也量；过 recycleAt 后每 3 s 量一次（`watchEngineHeap`）；到 hardAt 走 `renewAtCeiling`：键盘挪到宿主输入框（`memoryRenewing`/`renewTyped`）→ 探针排空引擎 + 等 AI 命令 → `flushSave` 确认成功 → 换引擎 → `finishCeilingRenew` 在恢复的光标处补回记下的字（Writer；Excel/PPT 或位置没恢复则放进 `engineNotice` 供复制）。保存没确认就不换、字还给原引擎、30 s 后再试。软换新在 `memoryRenewing` 期间被挡住。
- 崩溃恢复后的光标（dev-board#2193）：引擎崩了就问不到光标，所以宿主在每次保存成功、每次堆健康（< recycleAt）时调 `noteViewPosition()` → `get_view_position({ ifIndexed: true })` 按文件记一笔（`_lastViewPosition`），`onGuestProcessGone` 把同一文件的那笔带进 `_engineRenewal.position`，`afterEngineRenewed` 先恢复修订视图、再恢复光标（换新与崩溃同一路径）。`ifIndexed` 只在段落索引现成（当前或停放、正文没变，`paraIndexReady()`）时定位，否则答 `indexed:false`——**不许为了记位置重建索引**。
- 引擎中止（`engine-failed`）与渲染进程没了走同一条恢复：换引擎重装最后一次保存的内容，`engineNotice` 写明恢复到哪一刻、之后的改动没保存上；进行中的保存不落 saveFailed。
- 停掉时少了字一定要说（dev-board#3196）：引擎处理完一个键才报 `modified`，停在这个键上就永远不报，宿主会以为文档是干净的。所以编辑器页在 `user-input` 上给可能改字的按键带 `edit: true`（`src/utils/unsavedTyping.js` 的 `keyMayChangeText`；方向键、滚轮、点击、复制不带），宿主 `noteTyping()` 记账：只有「导出开始于这个键之后、且读回核对过的保存」或「引擎答没有变化」（`probeTyping`，停手 1 秒后问一次，只问不标脏）才算已存进文件。`onGuestProcessGone` 据此分三种：`unsaved`（有改动没存上）、`unsure`（可能少了最后几个字，`engineWordsUnsure`）、都没有（不多说一句）；前两种把 `savedThisSession` 置回 false，不许再写「已保存」；提示没关之前（`noticeWordsLost`），之后又存成了也只写「无待保存更改」。上一次停掉时少的字，恢复中再停、或提示还没关就再停，都要接着说；提示之后又存好过一次就不再接着说。重新打开要几趟才成时（装载 30 秒超时后自动换引擎再来一次），每换一个阶段「卡住」的计时就重来，所以从停掉起满 30 秒（`engineLoss.slow`）就把磁盘上是几点的内容、哪些字可能少了说出来，不等某一阶段卡满。
  - 重新打开失败时四处面板（预览条、打不开卡、读取失败卡、加载卡）都显示 `engineLossText`：盘上是几点的内容、可能少字、可以关掉再打开。时间取这笔内容**导出开始**的时刻（`_savedContentAt`），不是上传结束的时刻。10 秒内连停两次不再自动重启，但要落到有「重试」的面板，不许留一块不会动的画面。
  - `dropSaveStateOfLostEngine` 清掉属于旧引擎的重试、失败与待上传状态并推进 `_crashSeq`；途中的保存看到它变了就不碰新文档的状态。旧 webview 迟到的 `render-process-gone` 忽略。守卫：`tests/lowa-unit/engine-crash-words.test.mjs`。
  - 没计入的口子：只用引擎自带的右键菜单粘贴、或只点工具栏命令，紧接着（`modified` 还没到）引擎就停。
- 停住不回话也要自己发现（dev-board#3178）：引擎线程可能不报中止、也不再应答，画面主线程还活着、照样逐条回「超时」。`src/utils/engineWatch.js` 只在「交给了引擎东西（按键、命令）而没得到应答」时计时，按 5 秒一跳累加（电脑睡眠最多算一跳）；安静满 10 秒才发一次 `get_ui_state`，在途时不发第二次（询问命令会漏栈，别改成常驻心跳）。满 max(60 秒, 这份文件打开、导出、或「安静过又应答」最久一次的 4 倍, 在手长命令预算的 1.5 倍) 才判停住（宽限只跟着还没应答的那几条命令走；`get_selection` 等只看一处的小查询不给宽限；读全文类应答过一次后按上次用时的 4 倍），走 `onGuestProcessGone` 同一条恢复。
  - **只有引擎自己的应答算活着**：`EDITOR_RESULT_TIMEOUT`、`EDITOR_DISPOSED`、`EDITOR_ENGINE_FAILED` 是页面或中继说的；`selection` 在光标询问超时后也会发，都不许当成活着。中继先到点、页面自己的「超时」随后才到时会走 `onLateResult`，同样要看 `outcomeUnknown`，不然每 30 秒清零一次，永远判不出来（真引擎实测过）。
  - 60 秒的来历（机器负载 23～67 时实测，单次最长不应答）：600 段合同打开 18.5 s、导出 20.8 s；1500 段、1000 处修订的合同导出 30.1 s、读正文 30.0 s；5000 行表格 4.6 s；150 页演示 5.0 s。一打开含修订的合同就打字，写作辅助在画面里分页读全文，每页 18～29 s，合计有过 42 s 不应答（负载 61；安静打开时单条最长 5.9 s）；这些命令宿主看不见，所以由 `longestMs()` 按实际安静多久学。改阈值先重量。
  - 重新打开时没有进展、启动失败或装载超时，自动再试一次（`reopenOnceMore`，每次停掉只一次），再不行落到能重试、能关闭的面板。重开的装载预算取 `reopenBudgetMs`（至少上次用时的 4 倍，第二次再放宽 3 倍），不用首开的 30 秒。
  - 关文件与退出用 `saveWithin`：引擎安静满 max(20 秒, 4 倍用时) 或总共等满 120 秒就问用户，正文带盘上是几点的内容（`unsavedCloseDetail`），保存本身继续；退出时几份文件共用一段时间，留 10 秒给提问，不许让主进程的 60 秒先到。
- 自动保存的强制上限（`autoSaveGate`，dev-board#3178）：慢导出（≥250 ms）原来写死 60 秒，机器一忙，小文件也落进这一档，崩溃时少一分钟的字。现在是上次导出耗时的 40 倍、夹在 10～60 秒，再与导出耗时的 4 倍取大。`_lastExportMs` 只记成功的导出，等超时的不记。一直不停手时 `scheduleAutoSave` 的 15 秒连打等待先起作用，所以快文件实际约 15 秒存一次。过了 15 秒，已经排好的那次查看不再被后面的按键推后：以前每一键都把计时器重设成 200 毫秒，键距短于 200 毫秒（打字快、按住键不放）就一直到不了点，实测连打 125 秒一次没存。凡是清 `_saveTimer` 的地方都要同时置 `null`，否则后面的排程会以为还有一次在等。
  - 守卫：`tests/lowa-unit/engine-stall.test.mjs`、`tests/project-home/libre-save-recovery.test.mjs`、`tests/project-home/desktop-quit.test.mjs`、`tests/toolbar/autosave-idle.test.mjs`。
- 地雷（dev-board#2166）：worker 里自己建的 UNO 游标/区域（循环里尤其）用完必须 `releaseUno(...)`；缓存（locator cache）用完 `releaseLocatorCache`。漏掉的代理等不到 GC，最终稿视图下每次编辑都要多付它们的代价，自动保存一轮比一轮慢，人手打字约 1 分钟引擎中止（120 处修订即可复现）。守卫 `final-view-edit-signals.mjs`（不强制 GC：活代理/次 + 多次导出后退格 ≤ 2×新开）。
- 地雷（dev-board#2169）：审阅面板与页边卡片的整表读用 `list_revisions({ sliced: true })`：每 40 ms 让出一次（`REVIEW_READ_SLICE_MS`），期间来键立刻执行；切片之间有编辑、换文档或段落索引失效（`paraIndexEpoch`，导出/切视图也算）就返回 `code: 'REVIEW_READ_SUPERSEDED'`，调用方保留旧数据稍后重读（面板 1 s 后、卡片走 stale → FRESH_DELAY），不许当失败报红条。`reviewLayout` 需要重读元数据时因此返回 Promise。worker 内部的同步调用（AI、快照）不带 sliced，照旧同步。新加的整表读跟同一规则：只在空闲读、切片、跨让出点不留 UNO 句柄。
- 地雷（dev-board#2538）：CI 里「Runtime.callFunctionOn timed out」（等满 `_boot.mjs` 的 protocolTimeout 600 s）**不是引擎慢**：每条执行器命令在页内都有至多 180 s 的预算（`ACTION_BUDGET_MS`），预算到了 evaluate 就会带 `EDITOR_RESULT_TIMEOUT` 回来；渲染进程崩溃则是立刻 `Target closed`。等满 600 s 只可能是页面主线程被卡住（与 worker 互等），两次实例都卡在平时 2–8 s 的 `load_document` 上（docx 冷开后第一条、Calc 键入后装 pptx）。别调大 protocolTimeout、别加重试。`openEditor` 起自带 `watchPage` 看门狗：evaluate 过 `LOWA_STALL_MS`（60 s）打出命令名与参数、主线程是否应答、最后的控制台，过 200 s 标 STUCK。不在测试里开 CDP Debugger 取主线程栈：开着它引擎 wasm 慢约 1.6 倍，且卡住以后再开不了。
- 地雷：测试里强制 GC 只能发给 zetajs 所在的 `em-pthread_1`（按 target title 选）；对 `em-pthread_2` 发任何 CDP 调用（连 evaluate）渲染进程直接退出。强制 GC 后只能抓「仍被引用」的泄漏，未释放但已无引用的代理会被回收，那类靠上面的不强制 GC 守卫。
- 代理的造价（dev-board#3159）：`zeta.js` 的 `proxy()` 按接口名记住成员表，每个接口只反射一次；没有它，文档模型每次约 1.6 ms、一个域或一处修订约 0.3～0.5 ms（有它是 0.2 与 0.1），事件监听的 `Source` 也照付，引用多的文件打开时累计约 0.3 s。量速度要用打包后的 `soffice.js`（未处理的原件带 Embind 句柄检查，同一步慢十几倍），`zetaoffice` 目录里的 `cjk*` 字体也要齐，缺了每次打开多约 0.3 s。升级 `zeta.js` 时确认 `readInterface` 还在；`npm run test:lowa-proxy-members` 逐项对照成员、顺序、可写性。
- 回归：`npm run test:lowa-heap-cycles`（每轮至多一次整篇枚举、活代理不增长、高水位与探针一致）；真机 `tests/desktop-e2e/engine-renew.mjs`（三种格式换新 + Word 中止恢复 + 连续输入中撞硬上限一字不丢）；单测 `tests/lowa-unit/engine-heap-ceiling.test.mjs`。即时审校停笔重读 2.5 s → 5 s。

## 引擎线程的栈：每次 UNO 异常都要把栈指针放回去（2027-01-01）
- 现象：在 Word 表格里反复选字，几分钟后引擎中止（`memory access out of bounds` 或 `LOWA aborted`）。Excel、PPT 同一机制，漏得慢。
- 根因：引擎线程（`em-pthread_1`）的栈只有 131,072 字节。UNO 异常从 wasm 直接抛到 JS 时，中间的帧没走收尾，栈指针停在低处，就算 JS 接住了异常，那一段也再没人还。每次至少 368 字节。被 wasm 自己接住的异常不漏。
- 量到的（r17，修前，每条命令）：Word 光标在表格里 `get_ui_state` 736，表格里选了字 368；Excel、PPT 没东西可撤销、重做时 `undo` / `redo` 368；导出失败 368。r16 上表格里的 `get_ai_pointer`、`get_cursor_context`、`get_completion_context`、`capture_writing_context` 也有漏的时候。
- 修法两层：`zeta.js` 的 `keepStack` 在每次代理调用出错时放回该调用进来时的位置；`office_thread.js` 的消息入口再兜一层，接代理之外抛出的异常。嵌套、监听器回调、`await` 之后、几条命令交错都安全：只放回到自己进来时的位置，还在用的外层帧都在它上面；引擎没有 Asyncify 也没有 JSPI，不会有 wasm 帧挂起后还占着栈。
- 红线：升级 `zeta.js` 时确认 `keepStack` 还在；引擎若改用 Asyncify 或 JSPI，上面这条安全依据不再成立，要重新论证。直接调 `Module.xxx` 里会抛异常的函数、又在 `await` 之后或定时器里调，两层都管不到，要自己包。
- 回归：`npm run test:lowa-engine-stack`（三种格式各 500 步，栈指针不低于开头；`LOWA_STACK_WITHOUT=calls|messages|both` 去掉修复，测试必须红）。PDF 预览不走这个引擎。
