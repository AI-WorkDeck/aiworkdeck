# doc-editor / 引擎堆、换引擎与 UNO 代理释放

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 引擎堆 1 GB 与换引擎（R-086 浸泡，2026-11-14）
- 现象：150 页合同（修订开启）在可见标签上每轮自动保存漏约 10 MB，约 30 轮引擎 OOM 中止；中止后画布停在最后一帧像能编辑，保存永远失败。
- 根因三层：① zetajs 代理只在 V8 GC 时释放（FinalizationRegistry），worker JS 堆小到几乎不 GC → 加 `zetajs.release()`，段落索引换下的旧数组在无命令在途时显式释放；② 宿主 `__agent` 读切修订视图再切回，每次切都清索引 → 索引按视图存放（`parkedParaIndexes`），正文没变（`reviewRevision`）就原样取回；③ **LibreOffice 原生侧**逐段 `nextElement` 约 0.9 KB/段、每次 `load_document` 约 22 MB 收不回（释放代理、重装文档都收不回）→ 宿主兜底：保存后 `get_engine_heap`（不分配内存的高水位扫描，**绝不用 malloc 探**），过阈值在安静、已全部保存、不在输入法组字时换新引擎并恢复光标位置（`get_view_position`/`restore_view_position`）。
- 地雷：控制器 `restoreViewData` 运行期调用不生效，位置一律按光标恢复。阈值/间隔可不发版调：localStorage `awd.engineHeap` = `{"recycleAt":0.7,"checkEveryMs":60000,"hardAt":0.85}`。
- 硬上限（dev-board#2174）：一直在打字/撤销时 8 秒安静门永远不开。堆在脏文档上也量；过 recycleAt 后每 3 s 量一次（`watchEngineHeap`）；到 hardAt 走 `renewAtCeiling`：键盘挪到宿主输入框（`memoryRenewing`/`renewTyped`）→ 探针排空引擎 + 等 AI 命令 → `flushSave` 确认成功 → 换引擎 → `finishCeilingRenew` 在恢复的光标处补回记下的字（Writer；Excel/PPT 或位置没恢复则放进 `engineNotice` 供复制）。保存没确认就不换、字还给原引擎、30 s 后再试。软换新在 `memoryRenewing` 期间被挡住。
- 崩溃恢复后的光标（dev-board#2193）：引擎崩了就问不到光标，所以宿主在每次保存成功、每次堆健康（< recycleAt）时调 `noteViewPosition()` → `get_view_position({ ifIndexed: true })` 按文件记一笔（`_lastViewPosition`），`onGuestProcessGone` 把同一文件的那笔带进 `_engineRenewal.position`，`afterEngineRenewed` 先恢复修订视图、再恢复光标（换新与崩溃同一路径）。`ifIndexed` 只在段落索引现成（当前或停放、正文没变，`paraIndexReady()`）时定位，否则答 `indexed:false`——**不许为了记位置重建索引**。
- 引擎中止（`engine-failed`）与渲染进程没了走同一条恢复：换引擎重装最后一次保存的内容，`engineNotice` 写明恢复到哪一刻、之后的改动没保存上；进行中的保存不落 saveFailed。
- 地雷（dev-board#2166）：worker 里自己建的 UNO 游标/区域（循环里尤其）用完必须 `releaseUno(...)`；缓存（locator cache）用完 `releaseLocatorCache`。漏掉的代理等不到 GC，最终稿视图下每次编辑都要多付它们的代价，自动保存一轮比一轮慢，人手打字约 1 分钟引擎中止（120 处修订即可复现）。守卫 `final-view-edit-signals.mjs`（不强制 GC：活代理/次 + 多次导出后退格 ≤ 2×新开）。
- 地雷（dev-board#2169）：审阅面板与页边卡片的整表读用 `list_revisions({ sliced: true })`：每 40 ms 让出一次（`REVIEW_READ_SLICE_MS`），期间来键立刻执行；切片之间有编辑、换文档或段落索引失效（`paraIndexEpoch`，导出/切视图也算）就返回 `code: 'REVIEW_READ_SUPERSEDED'`，调用方保留旧数据稍后重读（面板 1 s 后、卡片走 stale → FRESH_DELAY），不许当失败报红条。`reviewLayout` 需要重读元数据时因此返回 Promise。worker 内部的同步调用（AI、快照）不带 sliced，照旧同步。新加的整表读跟同一规则：只在空闲读、切片、跨让出点不留 UNO 句柄。
- 地雷（dev-board#2538）：CI 里「Runtime.callFunctionOn timed out」（等满 `_boot.mjs` 的 protocolTimeout 600 s）**不是引擎慢**：每条执行器命令在页内都有至多 180 s 的预算（`ACTION_BUDGET_MS`），预算到了 evaluate 就会带 `EDITOR_RESULT_TIMEOUT` 回来；渲染进程崩溃则是立刻 `Target closed`。等满 600 s 只可能是页面主线程被卡住（与 worker 互等），两次实例都卡在平时 2–8 s 的 `load_document` 上（docx 冷开后第一条、Calc 键入后装 pptx）。别调大 protocolTimeout、别加重试。`openEditor` 起自带 `watchPage` 看门狗：evaluate 过 `LOWA_STALL_MS`（60 s）打出命令名与参数、主线程是否应答、最后的控制台，过 200 s 标 STUCK。不在测试里开 CDP Debugger 取主线程栈：开着它引擎 wasm 慢约 1.6 倍，且卡住以后再开不了。
- 地雷：测试里强制 GC 只能发给 zetajs 所在的 `em-pthread_1`（按 target title 选）；对 `em-pthread_2` 发任何 CDP 调用（连 evaluate）渲染进程直接退出。强制 GC 后只能抓「仍被引用」的泄漏，未释放但已无引用的代理会被回收，那类靠上面的不强制 GC 守卫。
- 代理的造价（dev-board#3159）：`zeta.js` 的 `proxy()` 按接口名记住成员表，每个接口只反射一次；没有它，文档模型每次约 20～50 ms、一个域或一处修订约 4 ms，事件监听的 `Source` 也照付，打开和导出就慢在这里。升级 `zeta.js` 时确认 `readInterface` 还在；`npm run test:lowa-proxy-members` 逐项对照成员、顺序、可写性。
- 回归：`npm run test:lowa-heap-cycles`（每轮至多一次整篇枚举、活代理不增长、高水位与探针一致）；真机 `tests/desktop-e2e/engine-renew.mjs`（三种格式换新 + Word 中止恢复 + 连续输入中撞硬上限一字不丢）；单测 `tests/lowa-unit/engine-heap-ceiling.test.mjs`。即时审校停笔重读 2.5 s → 5 s。
