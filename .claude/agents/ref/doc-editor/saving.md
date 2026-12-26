# doc-editor / 保存、关闭与检查点屏障

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 移入回收站的已打开文件（dev-board#2024，2026-12-07）

FileTree 移入回收站（单个/批量）前按 `allFiles` 的 parentId 链算出被删项连同文件夹子孙（`collectSubtreeIds`），经 `beforeSoftDelete` 钩子让工作台把其中已打开、未落盘的 Office/纯文本/draw.io 编辑器先存掉（`utils/deletedFileTabs.js`，判据同 closeFile；存不下就不删并提示），删除后 `file-deleted` 带子孙 id，标签全部关掉。后端对回收站文件的保存回 409 `reason:"FILE_IN_RECYCLE_BIN"`（awd backend，dev-board#2021），LibreOfficeEditor 落成 `binnedSaveFailed`（不是 movedSaveFailed）：改动留在编辑器、保存暂停，提示条「还原」（从最上层仍在回收站的祖先文件夹还原，再补存）/「关闭」（`awd:close-file-tab`）。Word/Excel/PPT 共用此路径；PDF 预览不保存，只随删除关标签；纯文本/draw.io 被拒收时仍是通用保存失败。Excel「删除当前表」先确认。
- 回归：`tests/project-home/recycle-bin-open-tabs.test.mjs`、`tests/toolbar/calc-delete-sheet-confirm.test.mjs`。

## 只打开不许写盘（台账 B10，2026-11-14）

- 现象：Word 2 的 .doc、Excel 5/95 的 .xls 打开几秒后被自动保存按 Word 97/BIFF8 改写原件（标题样式与间距还丢了），用户什么都没做。
- 根因两处，都在 worker：①`retarget` 先装 XModifyListener 再做装载期规范化（修订开关、显示模式、锚点清场），这些改动先向宿主报一声 modified、随后才清标志——**每一份文档装载都会发这声**（旧 open-not-dirty 只数装载之后的，漏了），宿主若此时已 ready 就标脏自动保存，是否写盘全看时序；②`set_chrome{sheetTabs:false}` 改 Calc 的 `HasSheetTabs`，Calc 记成文档改动（连普通 .xlsx 都中）。修法：监听器挪到清标志之后装；`HasSheetTabs` 包进 `withViewOnlyChange`。
- 产品规则：Office 97 之前的格式（`detectPre97Format`：.doc 的 FIB nFib < 0x00C1，.xls 主流叫 Book 或首个 BOF 是 BIFF5）引擎读得进、写不回原格式，按只读打开（`legacyImport`，与带密码旧格式共用 `legacyProtected` 横幅），修改走「另存为 .docx/.xlsx 副本」，原件一个字节不动。Word 97+/BIFF8 的 .doc/.xls 照常可编辑保存。
- 回归：`node tests/lowa-e2e/open-not-dirty.mjs`（装载期间与之后都不许报 modified，含 `fixtures/legacy-import/` 三份旧版格式与表格 sheetTabs）；真机 `node tests/desktop-e2e/legacy-open-no-write.mjs`（打开不写盘、mtime 不变；旧版格式真改一笔仍不写原件，另存副本是合法 zip）。

## 保存提示与审阅加载层（2026-10-26，dev-board#1486/#1487）

- `LibreOfficeEditor` 的 `.libre-save-bar` 只表达当前文件保存状态，删除旧 `.libre-prov-bar` 版本身份小条；逐段溯源与历史跳转保留。真实保存回执后发 `awd:file-saved`，失效上下文/失败不得发成功信号。
- `VersionCompareTab`/`MergeReviewTab` 在 ready 前通过 opacity 隐藏 guest，保持真实尺寸和挂载；不能改为 display:none，否则可能影响引擎排版/绘制。
- 审阅气泡 suspend 对 load/compare/build comparison/build merge 清旧快照，完成后 fresh 读取；迟到读错误按 generation 丢弃。真实缺项/失败提示保留“刷新审阅”，只重读，不重放修改命令。
- 回归：`tests/revision-view/word-review-lifecycle.mjs`（Chrome DOM及实际Vue模板）、保存状态/本地内容回执专项。

## 保存失败与关闭（实测清单 A6/C10）

- `LibreOfficeEditor.uploadBytes` 的 XHR 必须有 60s 超时与中止终态；导出沿用三层 180s 预算。
- 失败保留 `dirty`，停掉打字防抖（`_savePaused`），细栏给「重试保存」。**有界退避自动重试（B7）**：`saveDocument` 的 catch 只给三类失败定 `_saveRetryKind`——上传阶段网络/超时/5xx（结果不明，靠下面的保存序号围栏挡迟到旧稿）、服务端明确未开始写入的 VERSION_BUSY、引擎导出超时；`armSaveRetry` 按 5s→15s→30s→60s 封顶排 `_saveRetryTimer`，到点 `autoRetrySave` → `retrySave` 导出**当前**文档（新序号），成功即归零。引擎超时不代表导出已停止：置 `_exportUnsettled`，重试前先发 `get_doc_kind` 探针（office 线程串行，探针有回应 = 旧导出已结束），探针不回就只再排退避、不再排导出。409/404（movedSaveFailed，保留改名自动重试）、401/403、其他 4xx、引擎导出报错、放弃、检查点失效/待重载、装载失败、检查点屏障一律不排，只留手动入口。细栏文案 `editor.status.saveRetryScheduled`（「保存失败，N 秒后自动重试」）与只能手动的「保存失败」区分。
- `flushSave` 返回布尔结果，默认等完成；交互标签关闭等待真实保存结果，不能用 10s 把慢导出报成失败（dev-board#1174）。LRU 保留 10s 等待预算：超时仅返回 false，不并发另起保存，也不清掉在途操作。
- 同一 Office 实例保存期间的重复关闭去重，完成后重查 dirty/saving；若等待期间有新输入，保留标签并继续自动保存，不弹失败/放弃提示。真实保存失败仍保留明确放弃的出口。
- 保存状态固定显示在版本身份细栏：待保存、保存中、已保存或失败；新建零字节模板在首次上传前只显示“无待保存更改”。保存状态不再使用浮动胶囊，失败的重试/另存为入口随状态留在细栏。
- `closeFile` 保存失败时让用户选「继续编辑 / 放弃并关闭」；不能用 `isError` 跳过保存（保存失败也算 isError）。只有 `docLoadFailed` 才表示空白 boot 文档，不得覆盖后端真文件。
- 读取失败盖住画布（D2，2026-11-24）：`isReadFailure(docLoadFailed, statusKey)`（`downloadFailed` / `loadFailed` / `fileMissingFailed`）为真时 `loadingOverlayVisible` 必须为真——空白 boot 原型露出来会让人以为文档是空的、还能打字，而保存闸会把这些字悄悄丢掉。卡片说明原因并给「重试」；文件已不在磁盘上时不给重试。本机服务恢复后 `onBackendHealth` 自动 `retryLoad()`。**恢复判定**：supervisor 的自动重启序列是 degraded → restarting → starting → healthy，只看「上一条状态」会被 starting 挡住；用 `_backendWasDown` 记「上次健康之后掉过线」，B7 补存也靠这条。回归：`tests/lowa-unit/read-failure-overlay.test.mjs`。
- zh-TW 编辑器界面（X-S2 → E1）：r11 起引擎带 zh-TW 界面语言包，`LOCALE_REGISTRY`（桌面 app-language.js、前端 locales/registry.js、加载项 registry.js 三处同步）里 zh-TW 的 `lowaUiLang` 改为 zh-TW。r10 及更早引擎只有 zh-CN 包，回退到 r10 时要把这三处一起改回 zh-CN，否则繁中用户的引擎界面回落到英文。编辑器内修订气泡/悬浮卡（zetaOfficeReviewBalloons/Hover）对 zh-* 一律用简体文案，属已知小缺口。
- 明确放弃走 `discardPendingSave`：关掉上传闸并中止当前 XHR，迟到导出不得再上传。LRU 遇到失败/超时保留实例。
- flush 期间的修改暂缓自动保存；`_flushPromise` 清除后必须补排仍然 dirty 的内容，否则取消关闭后会永久停在 dirty + ready。
- **保存序号围栏（B7）**：`saveDocument` 的普通上传带 `?saveSession=<本实例随机 id>&saveSeq=<单调序号>`（查询参数，同 `mustExist` 写法：旧后端忽略、不改 CORS 预检头表）；版本忙碌的同份字节重试复用同一序号，每次新导出 +1。后端 `ProjectFileContentService.upload` 在**项目内容锁内**先比对 `fileId → (session → 已落盘最大 seq)`，更小的序号回 **409 `reason:STALE_SAVE`**、一个字节都不写，落盘成功后才记录（仅内存：在途请求随进程消亡，重启不会让旧请求再落地）。不同会话互不围栏，缺参数/格式不对 = 旧行为（office-addin、移动端、录音分片不变）。同一上传还带 `&editSession=<装载文档会话>&editGen=<导出时编辑代次>`（dev-board#2262，`export_document` 在 storeToURL 之前读 `editReceipt()` 并随结果返回；本地内容协议走 `X-AWD-Edit-Session`/`X-AWD-Edit-Gen` 头，`createLocalContentSave(metadata, bytes, edit)`）；后端只在完整保存后记 `fileId → (editSession → 最大 editGen)`，供 AI 兜底判断「已保存」。`editGen` 在 modify 监听器（已修改时）、批量命令恢复监听器时、每条 AI 写命令结束时前进；多前进无害（只会让保存证明得更少）。前端把 `STALE_SAVE` 当「本会话更新的一笔已落盘」，不算失败、不落 movedSaveFailed。本地内容协议（`X-AWD-Content-Protocol`）自带操作 id 回执与 `Expected-SHA256` 比对，不需要这个参数。测试：backend `FileContentCoordinationTest`（staleSaveFence*、uploadsWithoutSaveSequence*），frontend `libre-save-recovery.test.mjs`。
- **Cmd/Ctrl+S = 现在保存（B7）**：WASM 覆盖层 `attachImeOverlay({ onSaveRequested })` 在覆盖层输入框与画布（文档捕获阶段兜底）上都拦下 Cmd/Ctrl+S（不带 Alt/Shift，组字中不拦，长按只算一次），`editor-main.js` 转成 `lo-relay save-request`；原生 LOK 输入（`nativeDocumentInput.js` 的 `onSave`）发的也是同一条消息。宿主收到后走 `retrySave()`（与「重试保存」链接同一路径：清退避定时器、解除暂停、`flushSave`），退避等待中或只能手动的暂停态都立即保存；以前它直接调 `saveDocument()`、绕过 flush 去重且不看 dirty。引擎自带的 `.uno:Save` 只会写进 WASM MEMFS，不能依赖。测试：`tests/revision-view/comment-request.test.mjs`（覆盖层与转发）、`libre-save-recovery.test.mjs`（暂停中保存）。
- 时序回归：`frontend/tests/project-home/libre-save-recovery.test.mjs`；LRU 失败保留：`libre-pool-weighted-keepalive.test.mjs`。
- **外部改名 / 移动（BUG-14，v0.49.0 真机 C4-03）**：旧对账把 Finder 里的改名拆成「旧行进回收站 + 新名一条新行」，编辑器手里的旧 fileId 照旧保存，`save()` 的 createDirectories + REPLACE_EXISTING 在旧路径把旧文件名重新建出来——磁盘两份、三处名字对不上。现在三段：①`LocalProjectService.reconcileProject` 先收集「库里活着、磁盘上已不在」的文件行，导入时遇到没有对应行的新文件，按**大小相同 + 扩展名相同 +（同目录 或 同名）且恰好一个候选**认领，经 `ProjectFileService.relinkExternallyMoved` 原地改 name/parentId/filePath（**id 不变、不碰磁盘**；认不准就退回「旧行出索引 + 新建一行」）；②编辑器保存带 `?mustExist=1`（条件：`file.fileSize > 0` 或本会话已存过一次——新建空白文档的第一笔不带），后端对「行已进回收站 / 目标路径不存在」回 **409 `reason:FILE_MOVED`**，绝不在旧路径重建；前端落成 `statusKey='movedSaveFailed'`（「文件已被移动或改名，改动尚未保存」），留脏、给「重试保存」与「另存为…」（`saveCopyAs`：导出当前内容走 blob + a[download]，桌面主进程接管成系统另存为对话框，绝不上传、改动仍算未保存）；**404 也落到这个状态**——dev-board#903 之后对账认不出的外部删除 / 移出项目直接把行出索引，编辑器按旧 id 保存在 mustExist 围栏之前就撞 404；③工作台订阅 `awd:files-changed`（文件树每次重载的汇聚点）→ `syncOpenTabsFromFileTree()` 按 id 对齐标签/状态栏/窗口标题，编辑器 watch `file.name`：处于 movedSaveFailed 时名字一变就自动 `retrySave()`（对账认领成功 = 行已改指新路径）。不带 `mustExist` 的上传（新建文件先建行再传字节、录音分片）行为不变。测试：backend `LocalProjectServiceTest`（external* / ambiguous* / unrelated*）、`FileControllerMovedFileGuardTest`；frontend `tests/project-home/external-rename-save.test.mjs`。**未做**：不存 inode，改名同时改了大小（外部编辑器改完再改名）认不出。

## 已知地雷（节选）

- **原生「直接导出 PDF / 导出为 PDF…」与工具栏 PDF 图标在 WASM 里静默失败（dev-board#886）**：派发不弹文件选择器也不出文件（探针：ExportDirectToPDF State=FAILURE、ExportToPDF Result=false）。worker 派发拦截器（installReviewCommentInterceptor）把两条命令转成 `export-pdf-request` → editor-main 转发 → `LibreOfficeEditor.exportPdf()` 调 `export_pdf`（writer/calc/impress_pdf_Export，private:stream，复原 modified）→ blob + a[download] 下载 + 提示。`export_pdf` 已入 EDITOR_ACTIONS 与三处超时表（180s）。回归 `npm run test:lowa-pdf-export`。
- **文件树「转 PDF」内置引擎兜底按最终稿排版（dev-board#1967）**：`resumePdfExport` 调 `exportPdf({ finalView: true })` → `export_pdf({ finalView })`；Word 里有未处理修订且不在最终稿视图时，`applyRevisionView('final')` + `refresh()` → 导出 → `applyRevisionView(原视图)` + `refresh()`（同 `withInlineMarkupForExport` 的反向），全程 `exportInFlight`（refresh 会广播 modified）。**地雷**：经最终稿视图重排后所有缓存段落区间（含 park 起来的内联视图索引）都会读成空串、再读会把引擎搞坏（下一次 docx 导出抛 emscripten「unaligned accesses」），所以还原后必须 `invalidateParaIndex()` + `retireParkedParaIndexes()`。回报 `revisionsHidden`，成功提示带 `fileTree.pdfFinalViewNote`。工具栏/菜单的导出 PDF 仍按用户当前视图。Calc/Impress 不碰任何修订属性。回归 `npm run test:lowa-pdf-final-view`（夹具：整段修订删除，显示修订 4 页 vs 最终稿 1 页）。

- **保存状态胶囊只在「慢」和「失败」时出声**：成功保存不报「已保存」（维护者反馈：经常闪变、打扰）。浮层要钉在**画布**上而不是编辑器外层——审阅面板是并排挤宽的，钉外层会压住面板标题行。

## 文档 Generator 元数据（可溯源性设计规范附录 B4）

保存出去的 docx/xlsx/pptx 在 `docProps/app.xml` 的 `<Application>` 里写 `AI WorkDeck <version>`（Word / WPS / LibreOffice 都写这个标准字段，我们此前是唯一不写的）。**只写产品名与版本，不写作者/单位/机器名**；开关 `document.generator.enabled` 缺省开，设置页「文档属性」一栏可关（交付前要 scrub 元数据的律所用）。

- **引擎 API 改不到这个字段**（2026-09-09 真机探针，24.2.8-zhcn-r4，三种试法全否）：`getDocumentProperties()` 上**没有** `setGenerator/getGenerator` 方法（zetajs 把 `Generator` 暴露成属性）；属性写法 `dp.Generator = '...'` **写得进也读得回**，但导出件的 `<Application>` 纹丝不动，仍是 `ZetaOffice/24.2.8.0.beta1$Emscripten_x86 LibreOffice_project/<buildid>`；`UserDefinedProperties.addProperty('Application', …)` 只多出一个 `docProps/custom.xml`，标准字段照旧。结论：oox 导出器硬写 `utl::DocInfoHelper::GetGeneratorString()`。**别再试 API 路线**，引擎哪天改了 lowa-e2e 组 32 第 5 项的「基线」那条会红。
- 实现在**宿主侧**：`frontend/src/utils/docxAppProps.js` 的 `stampApplication(bytes, application)`（async——引擎导出的条目全是 DEFLATE、带 data descriptor，读 app.xml 要 `DecompressionStream('deflate-raw')`），只换 `docProps/app.xml` 这一个条目（新条目 STORED、自算 CRC32），其余条目的本地头与数据**逐字节原样拷贝**、只重写中央目录偏移；ZIP64 / 非 zip / 没有 EOCD / app.xml 里没有 `<Application>` 元素（**只替换不插入**）/ 自检不过——**一律原样返回入参**。不引 jszip：那会把整包重压一遍，大文档在保存路径上不可接受。
- 接线：`LibreOfficeEditor.saveDocument` 在 `uploadBytes` 之前调 `stampGeneratorMetadata(u8)`，开关与串从 `GET /api/document/generator/settings` 取一次、`utils/documentGeneratorSetting.js` 按会话缓存（**读失败不入缓存**，后端刚起来那几秒读不到是常态）。打标链路任何异常都退回导出原字节，绝不影响保存。
- 覆盖边界：lowa-e2e 跑的是 dist 的 editor-main.js，**打标那一步经不过来**——纯函数由 `tests/lowa-unit/docxAppProps.test.mjs` 守，宿主接线由 `tests/project-home/libre-save-generator-stamp.test.mjs` 守（删掉 saveDocument 里那一行即转红），真产物+真引擎回读由 lowa-e2e 组 32 第 5 项守。
- 后端 POI 落盘路径同口径：`DocumentGeneratorStamp.apply(doc, documentGeneratorSettings)` 一行，已接 SensitiveService / MeetingRecordingService / LitigationTimelineTools / DdExportService(xlsx) / DocumentEditTools(xlsx)。**docx4j 的两条路径（`doc_start_stream` 建空白 docx、DdExportService 的 markdown→docx）没接**——docx4j 不走 POI 的属性 API，且前者随即由编辑器接管保存、自然会被宿主打上。

### 检查点恢复的文件保存屏障（dev-board#1088）

`utils/checkpointSaveBarrier.js` 按 projectId/fileId 登记从导出开始到实际 upload promise 结束的保存 lease。prepare 同步建立屏障并等待这些 lease（不依赖 Vue refs）；reload/abort 只能释放同一 restoreId。恢复期间新登记实例使本次恢复失败；文件 generation 同时拦截恢复结束后才登记的旧预取/旧模型，成功加载当前 generation 的后端字节才解除实例失效状态。

上传 rejection 保守保留本页面会话的 uncertain 状态，后续 checkpoint prepare 拒绝，普通 reload 不清除该状态；即使编辑器已卸载也不会遗忘。当前实现不提供跨页面、跨客户端的服务端写入 CAS，因此不能声称 HTTP 超时后本地重开即可证明旧服务端写入停止。普通加载失败可通过现有重试/重载恢复，uncertain 上传则需核对服务端文件与请求结果。回归：`node --test tests/project-home/checkpoint*.test.mjs tests/version-history/reloadChrome.test.mjs`。

本地轻量候选新增的版本化内容协议是上述旧上传路径的例外：`utils/localContentProtocol.js` 只在启动健康明确宣告数字 `coreContentProtocol=1` 后使用，按精确下载字节绑定 UID/身份/SHA，保存冻结字节与操作 UUID。响应丢失后先查同一操作回执；仅明确 `RECEIPT_NOT_FOUND` 才允许重发原字节，不能重新导出新内容冒用旧操作，也不能退回旧 POST。核验过的保存/取消回执仅释放该 UUID 的 uncertain 标记，其他未知上传继续阻止覆盖；有新输入时确认旧保存后再保存新代次。取消回执建立持久栅栏，迟到 PUT 被拒绝；该保证不能泛化到未使用此协议的旧上传或跨页面丢失的客户端状态。回归：`local-content-protocol.test.mjs`、`libre-local-content-save.test.mjs` 及实际保存后丢弃响应的完整应用验收。


页面销毁后丢失 reload/abort 时，恢复锁通过 `checkpoint-restore-state` 查询核对精确 conversationId/fileId/restoreId。服务端在 prepare 前登记“可能写存储”，仅在 prepare/storage.load/save 路径退出后移除，不以 run_state 或取消回执代替写入结束。新页面/普通重试确认 mayWrite=false 后失效旧实例、释放原操作并重新下载；查询失败或仍可能写入保持阻止。原 owner 正常 checkpoint reload 不走此对账；加载 seq 在首次 await 前捕获，迟到查询不能冒用后一次加载身份。该查询只用于已经收到 prepare 并持有本地精确锁的操作，不用于推断任意未知请求状态。同页残留的旧 pending entry 也走同一条对账：新 prepare 先用旧 barrier 自己的 conversationId/restoreId 查写入态，mayWrite=false 才 reconcile 旧操作（failCheckpointRestore 旧实例 + 清 pending）再走全新 prepare；同 restoreId 重复 prepare、查询失败/未知、mayWrite=true 或所有权已变一律保持阻止，不动旧 entry。对账成功不代表新 prepare 成功——旧实例被失效（ready=false/_checkpointInvalidated）后新 prepare 可能仍要在 `prepareCheckpointRestore` 处失败并给出重开指引。
