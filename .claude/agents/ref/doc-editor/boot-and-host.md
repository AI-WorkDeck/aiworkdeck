# doc-editor / 启动、宿主与保活池

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 交互卡顿根因（office-tier1 O8，2026-11-12）

整机测量：`frontend/tests/desktop-e2e/office-interaction-latency.mjs`（真 Electron + 备胎 + 正常自动保存，Word/PPT/Excel 同链路；`OFFICE_LATENCY_*` 环境变量传本机文件）。根因与处理：
- **soffice.js 是 Embind ASSERTIONS 版**：`attachFinalizer` 给每个传到 JS 的智能指针造 `new Error`+`captureStackTrace`+`.stack`，只为 GC 时打印「leaked C++ instance」。整机 trace 占 office worker CPU 约 40%。`desktop/scripts/fetch-lowa-assets.js` 取件时经 `lowa-js-patches.js` 摘掉这段（保留 finalizer 注册），引擎内实测 get_ui_state 114→28ms、读页 110→16、写格 127→17、首存 article.docx 11.5→3.6s。下次重烧引擎改用非 ASSERTIONS 构建从源头去掉。
- **自动保存空闲门**固定 1.5s → 大演示文稿每次停笔都整篇导出（14MB 冻 2.5–4s）。改为 `autoSaveIdleMs` = 上次导出耗时×2，夹在 1.5–8s；`forceAfter` 兜底不变。
- **Calc 逐键不重绘**：`postNativeKeys` 原只给 Impress 唤醒 Qt 空闲循环，Calc 连打时最后一键才上屏；现两者都按批唤醒一次（不逐键、不轮询）。
- **审阅气泡轮询**：非 Writer 文档回 `available:false` 后，逐键 resume/documentChanged 不再排 `get_review_layout`；换文档（load_document/比对构建）复位。
- **后台写作调用**（设置/词表/学习/自动补全）`accountPrompt:false`：会话失效时静默失败，不在打字途中弹登录框；改写/采用等主动操作照常提示。
- 待办：三个写作辅助宿主各自分页通读全文（大文档 Word 主因），宜按 revision 共享一次读取；PPT 缩略图与备胎启动在打开后 10s 内与交互争 worker。

## 备胎只在多文档时补、不再 warm_engine（dev-board#1939，2026-12-04）

`librePool.js`：物理内存 < 32 GiB（或未知）时，只开着一份文档（`libreDocumentInstanceCount()===1`，原生 DOCX 不计）时不补空白备胎（≥ 32 GiB 照旧在首份文档就绪、停手后补，`singleDocumentWithoutSpare`），并卸掉已有的空白备胎；没有文档时照旧预热，开到第二份文档后照旧补。实测（真 Electron 隐藏窗口，同文件同机，单轮）：一份文档时整机 4466 → 3046 MiB，回到一份文档 4146 → 2172 MiB；代价是第二份文档冷开 615 ms → 2875 ms（仅一次）。`LibreOfficeEditor` 不再对空白备胎发 `warm_engine`：r11 上首开只快约 75 ms（docx/pptx/xlsx 同），却多占约 90 MiB、后台跑约 1.3 s（`desktop/scripts/bench-lowa.js` 的 spare* 字段）。worker 的 `warm_engine` 保留给 `open-format-timing.mjs` 对比用。

## QuickLook 借预热备胎后原样归还（台账 B5，2026-11-13）

- 空格预览演示文稿借用预热备胎渲染（`renderSlidesForPreview`）。过去用完即弃，紧接着打开文件就要冷启动（真机 3.1s）；现在 `releaseLibreHiddenInstance(handle, { recycle: true })` 先发 `load_document{blank:true}`（worker 新建空白 Writer 文档、经 retarget 关掉预览的那份），成功才把 `borrowed` 清掉归还池子，紧接着打开落在热引擎上（真机 0.43–0.47s）。清场期间保持 borrowed，不会被过继；清场失败/拒收才按老规矩丢掉重排预热。
- 三方合并等其他借用方**不走**回收（它们端着别人的文档跑重活，仍用完即弃）。
- `load_document{blank}` 不是「空字节」：空字节保持当前文档不变（新建空文件的语义），清场必须用 blank。
- 回归：`tests/project-home/libre-hidden-release-reactive.test.mjs`（回收/失败回退/冷实例不回收）、`node tests/lowa-e2e/blank-reset.mjs`（真引擎：预览→清场无残留→再装三种格式可编辑）、`node tests/desktop-e2e/quicklook-slides.mjs` 末段 B5（预览后马上打开 Word：热引擎、打字自动保存落盘、关闭重开核对；再开同一份演示文稿）。

## 换屏后页面偏右被裁（台账 B1，2026-11-13）

- 现象：窗口拖到/最大化到像素比不同的屏幕（Retina 2x ⇄ 外接 1x）后，Word 页面放大、偏右、右半截被裁、标尺对不上；PPT 缩放跳变、Excel 单元格放大。之后怎么拉窗口都不恢复。单纯改窗口宽度（前台/后台标签、加载中、动画式最大化、备胎过继）都**不会**出问题——别再往 resize 上找。
- 根因：Qt 每次布局都重读 `devicePixelRatio`（引擎唯一读取点是 `emscripten_get_device_pixel_ratio`），LibreOffice 的排版比例在启动时定死，两边一错开就是上面的样子。
- 修法：`editor.html` 头部内联脚本把 `window.devicePixelRatio` 钉在启动值（必须在 `editor-main.js` 之前）。代价：换到更高像素比的屏后画布略发虚，重新打开文件即按新屏启动。**别删这段，也别在客体页别处读 `devicePixelRatio` 当真实像素比用**（读到的是启动值）。
- 回归：`node --test tests/lowa-unit/pinned-device-pixel-ratio.test.mjs`；真机 `node tests/desktop-e2e/resize-recenter.mjs`（默认 `RESIZE_MODE=dpr`，用 CDP 把客体像素比 2→1 仿真换屏，三种格式各一，去掉钉值即转红）。PDF 走 pdf.js iframe，不经 LOWA，不受影响。

## 关键文件（节选）

**打开编辑器的重复工作（dev-board#1474）**：`LibreOfficeEditor.tryDocxPreview` 的自动预览只在引擎尚未就绪时开始，避免热备胎过继时与 `load_document` 同时解包、布局同一 DOCX；动态加载预览模块后再次核验。冷启动预览与失败后的显式 `force` 只读预览仍保留；热备胎探活失败转冷启动时，复用已下载且曾跳过预览的字节补回预览，文件、装载世代、检查点或缓存已失效则不重放，尚在下载的原回调只执行一次。`EditorToolbar.bootstrap` 先隐藏原生外壳、应用视图偏好并回读真实状态，再拉样式/字体清单；清单尚未返回不阻止视图按钮启用。设置偏好失败仍回读一次状态，不用默认值冒充引擎真实状态。`tests/toolbar/open-critical-path.test.mjs` 覆盖三文种顺序、慢清单、视图失败、热/冷启动预览及模块加载中的就绪竞争；保存、失败诊断与保活预算不变。

**Word 只读预览的版面要和引擎一致（dev-board#3182）**：文件没写纸张和边距时，`LibreOfficeEditor.vue` 与 `FilePreview.vue` 给 `section.docx` 补引擎的默认值（宽 612pt、四边 72pt，r17 实测）；窗格比纸窄时 `composables/docxPreviewFit.js` 照引擎的「适合页宽」收（只缩不放，611px 宽＝70%），窗格宽度变了跟着变。`docx-preview` 在画完 500ms 后按屏幕坐标排制表位，那一刻必须是原大，所以量之前先放回、量完再收。只影响 Word：表格第一屏铺满窗格、演示文稿卡片 `width:100%`、PDF 由 pdf.js 自己适配，都不经过它。回归 `tests/project-home/docx-preview-fit.test.mjs`。

**非空文件冷开的首个模型（dev-board#1474）**：`LibreOfficeEditor.mountEditor` 只在挂载时已知 `fileSize>0` 才向 guest 传 `initialDocument=1`，`editor-main`→`bootZetaOffice` 的 pthread bootstrap shim 转给 worker。worker 先建立 UNO desktop，首个模型直接由既有 `load_document` 装入，避免先建空白 Writer 再替换；spare、隐藏合并实例（file=null）、新空文件和大小未知的旧入口仍用空白 boot。relay ready 表示命令通道已接好，`ui_ready` 只在首个模型真正成功后发出，失败不得显示可编辑空白。模型出现前，模型命令回 `DOCUMENT_NOT_READY`；主题、右键配置和样式画像这三种引擎级配置仍可执行。缺 `bytes` 的 `load_document` 只更新署名，绝不能被异步作者解析抢先触发空白模型；显式空字节才允许必要的空白初始化。宿主空文件支路明确传空字节，无模型实例初始化失败继续落保存保护；已有空白实例的署名失败沿用容错。回归：`tests/lowa-unit/first-document-boot.test.mjs`、`tests/revision-view/boot-resize.test.mjs`、`tests/project-home/libre-redline-author.test.mjs`、`tests/toolbar/open-critical-path.test.mjs`。完整性能必须另测未预热实例的正文首帧、IME 和原文件保存，不能把跳过的 blank span 全当净收益（首次 native 公共初始化仍由真实文档承担）。

**空工作台预热挂载（dev-board#1474）**：`.editors-grid` 必须常驻，空态用同级绝对定位覆盖层呈现。原 `v-else` 导致空标签时虽在 4 秒后创建 spare 条目，却没有组件/webview；首开 Word 才冷启，关闭最后一个欢迎标签还会销毁已热实例。常驻网格保留原父容器与 key，空态、过继及分屏切换都不搬 webview、不使用 `display:none`；4 秒调度、低内存预算和关闭保存链路不变。`tests/project-home/libre-spare-mount.test.mjs` 编译实际相关模板并用 Vue renderer 验证首开前挂载、过继实例恒等和欢迎/分屏切换不卸载。宿主 `ready` 只表示装载应答，完整性能验证还须单独观察实际纸张墨迹与编辑保存，不把 ready 截图点当首次可用首屏。

**前台装载优先于补胎（dev-board#1474）**：`librePool.initLibreSpare` 在实际建胎前核验两个窗格应挂载的文档；尚未注册 ref 或尚未 ready 且未失败的文档会将同一个预热计时器延后 4 秒。普通和过继文档的 `onLibreReady` 统一重计完整 4 秒，为首次绘制留出时间；失败、关标签或收起右栏后，下次计时自然恢复预热。空工作台仍为 4 秒，已有备胎不销毁，隐藏合并、低内存预算和 inactive/unmount 防护不变。回归 `tests/project-home/libre-pool-memory-policy.test.mjs`，必须用点击前无引擎的真实冷开检查第二套引擎是否仍抢在文档 ready 前启动。

**桌面壳服务**
- `desktop/main/zetaoffice-server.js` — 同源本地 HTTP 服务（editor.html + /lowa/* 本地优先、CDN 兜底；**洁净版不兜底**，缺内置文件直接本地 404，`tests/zetaoffice-clean-cdn.test.js`，dev-board#1941）；memoized `startEditorServer()`。**固定端口 47613**（占用回退随机；渲染层/webview/LOWA 代理一律用 IPC 回的实际 origin，别处不许写死 47613，`desktop/tests/editor-port-fallback.test.js`，问题 23）+ /lowa/* ETag/304 复验（PR#220）：origin 稳定才能让 Chromium 跨启动复用 HTTP 缓存与 V8 WASM 代码缓存（150MB soffice.wasm 免重编译）；引擎 URL 跨版本不变所以是 no-cache 复验而非 immutable，别改成长缓存。
- `desktop/main/zetaoffice-session.js` — persist:zetaoffice 分区注入 COOP/COEP/CORP（webview 跨源隔离，SharedArrayBuffer 可用，不污染主窗口）。
- `desktop/main/zetaoffice-verify.js` — ⌘⇧L 验证窗口（?verify=1，零副作用验证引擎/中文/AI 命令）。
- IPC：`checkba:zetaoffice-editor`（main.js ~:1373，返回 {url, preload, partition}）；`desktop/preload/zetaoffice-webview-preload.js` 暴露 `window.zetaHostBridge`（通道 lo-relay）。

**前端 boot 与桥**
- `frontend/src/zetaoffice/editor.html` + `editor-main.js` — webview 页面入口：选传输、startEditorEndpoint、IME 覆盖层、modified 节流（1/500ms）、boot-log 里程碑。
- `frontend/src/zetaoffice/public/`：zeta.js（vendored zetajs）、**office_thread.js（worker 内全部 UNO 操作实现，本领域最核心文件）**。
- composables：`zetaOfficeBoot.js`（emscripten Module、注入 CJK 字体+fontconfig 别名 conf、locale shim、resolve office-worker port）、`zetaOfficeEditorEndpoint.js`（boot+executor+serve 三件套）、`zetaOfficeRelay.js`（跨隔离命令中继：serveExecutor/createRelayExecutor/portTransport）、`libreofficeExecutorClient.js`（EDITOR_ACTIONS 白名单+请求应答）、`useLibreOfficeBridge.js`、`useZetaOfficeWebview.js`（webview/iframe/lokSidecar 传输适配与 executeCommand 契约）、`useLokTileCanvas.js`（LOK 256×256 CSS px 瓦片 Canvas 渲染器：twips↔CSS px 换算、HiDPI 物理像素、可见视口瓦片网格、LRU `TileCache`、失效矩形合并与 `createLokTileViewportController`，单测 `frontend/tests/lok-transport-and-tile-canvas.test.mjs`）、`zetaOfficeImeOverlay.js`（canvas 透明 IME 层，中文输入+控制键转发）、`zetaOfficeReviewHover.js`（正文鼠标悬停展示修订者浮动气泡，dev-board#1126）。
- `frontend/vite.zetaoffice.config.js` — editor 页专用 Vite 构建（脱离 uni-app），产出 dist/zetaoffice/。

**宿主能力层与编辑器容器（两种壳，一套 relay）**
- `frontend/src/services/host.js` — **前端访问壳的唯一出口**。业务代码一律 `import { host } from '@/services/host.js'`，禁止再直接读 `window.checkbaDesktop`（那会把 Electron 焊回业务代码）。惰性 Proxy 解析（与原先逐次读 window 的语义一致，注入时机不影响调用点）；桌面态逐字段透传，Web 态只提供浏览器里真能实现的能力、其余字段缺席（调用点原有的 `if (host.x && ...)` 守卫因此原样成立）。`isDesktopHost()` 是「是不是桌面壳」的判据。
- `host.zetaoffice.getEditor()` 返回**带 kind 的描述符**：桌面默认 `{kind:'webview', url, preload, partition}`（若 preload 返回显式 `kind` 如 `{kind:'lok', engine:'lok', ...}` 则原样透传）、Web `{kind:'iframe', url}`。`host.zetaoffice` 在宿主没有这一项时必须缺席（app-e2e 给浏览器目标注入的最小桩只有 shell.openExternal）——无条件包一层会让调用点的 `typeof getEditor === 'function'` 守卫通过后再抛 TypeError。
- `useZetaOfficeWebview.js` — 三个宿主侧传输适配器：`webviewTransport`（Electron webview IPC）、`iframeTransport`（同源 postMessage，收发都钉死 `location.origin` 且校验 `e.source`）与 `lokSidecarTransport`（桌面 LOK 侧车桥接，`createLokSidecarEditorExecutor` 封装同款 `{executeCommand, onEvent, dispose}` 契约）。差异只在这几个 `{send, subscribe}` 里，relay/executor/worker 一字不改。
- Web 态部署布局见 `deploy/web/nginx.conf.example`（站点 root 下 `zetaoffice/`，全站 COOP/COEP）；`host.zetaoffice.isAvailable()` 在 Web 态探一次（`host.js` `probeWebEditor`）：GET `editor.html` 须含 qtcanvas 画布 id（引号与空格写法都认），再带 `Range: bytes=0-0` GET `lowa/soffice.js` 须非 HTML（不用 HEAD，兼容只放行 GET 的网关），每步 8 秒超时、`cache: 'no-store'`——开发服务器对缺失路径回应用首页 200，只看状态码会误判（dev-board#1940）。结论三态：已装缓存；404/410 或认得出的本应用首页（含 `<div id="app">`，dev server / SPA 回退）判「没装」，只缓存 60 秒（`MISSING_TTL_MS`），过期后再问就重探；5xx、429、其他状态、认不出的 HTML（登录页、维护页、网关错误页）、断网、超时判「说不准」，`isAvailable()` 以 reject 表达且不缓存，调用方不显示「没装」。站点挂在子路径（如 `/workdeck/`）下时探测仍查根路径 `/zetaoffice/`，属已知限制。没部署就让宿主退回只读预览并由 `FilePreview` 显示「未找到网页编辑器，现在只能预览；没装过就去装，装过就刷新再试」（词条在 `editor` 命名空间；探测分不清没装与登录页、维护页、临时 404，文案不得断言「未安装」，dev-board#1940），而不是挂一个永远起不来的 iframe。改编辑器页的 canvas id 或引擎文件名要同步这个探测。
- 前端与 `shared/` 里解析后端地址一律用 `shared/page-url.mjs` 的 `pageUrl()`，不直接 `new URL()`。网页版不设 `VITE_API_BASE_URL` 时 `getApiBaseUrl()` 是空串，`getFileBytesUrl()` 给相对地址，直接解析会抛错：存盘被拦时不弹选择、恢复栏每打开一份文件都报错。桌面由外壳注入绝对地址，只在桌面走查发现不了。

**宿主 UI（保活/实例管理/自动保存）**
- `frontend/src/components/EvidenceStaleBar.vue` + `composables/useEvidenceAnchors.js`（dev-board#105）：锚点核对状态机全在 composable——`classifyAnchorResults(cache, items, hashFn)`（`!exists || text===''` → orphan；orphan 不因 exists 复活；hash 变 → stale，**已是 stale 的不重复上报**）、`applyReport(cache, reports, changed)`、`resolveKeepText(exec, key, fallback)`（「保留关联」先问 worker 当前文字，问不到才用缓存）、`createAnchorChecker(deps)`（3s 防抖 `schedule()`、`_cmdBusy>0` 1s 重试、**重入时 defer 而非丢弃**（`state.recheck` → finally 里再排一次）、`flush()` 在有防抖或 defer 时立刻跑、每批 ≤200）；单测 `tests/evidence/anchorCheck.test.mjs`。LibreOfficeEditor 只接线：ready 后 `initEvidence()`（拉 `_evidenceCache` → 仅 writer 跑 `adopt_legacy_links`，有收编即 onDocModified 落盘 → `checker.run()`）；`onDocModified` → `scheduleAnchorCheck`；`flushSave` 前 `checker.flush()`、`reloadFromBackend` 后 `schedule`；`onStale` 回调经 `StaleQueue`（`utils/evidenceStaleQueue.js`：同 key 3s 内只弹一次、ignore 本会话不再弹）flush 进 `staleItems` 渲染提示条。提示条绝对定位钉在 `.libre-canvas-wrap` 顶部（与状态胶囊同一条「钉画布不钉外层」规矩）。**`listEvidenceLinks` 缓存为空时整条链路静默不跑**，没建过链的文档零开销。
- `frontend/src/components/LibreOfficeEditor.vue` — 单文档编辑器组件：webview 创建、prefetch、load/export、autoSave、flushSave、reloadFromBackend。支持**备胎过继**（watch file 仅 null→文档；引擎已就绪走 finishDocLoad，未就绪由 onEndpointReady 接手）与**只读预览接力**（字节预取完成即 docx-preview 本地渲染，previewReady 后 overlay 变成可滚动阅读 + 顶部细进度条，ready 后整体消失）。
- `frontend/src/pages/project-overview/librePool.js` — 保活池方法组（Phase 1 外置）：libreLruKeys/touchLibreLru/evictLibreInstance、syncLibreExecutor 活跃指针、`_libreRefs`/`_libreExecMap` 非响应式注册表、reloadActiveLibreInstances（版本退回/检查点恢复后就地重载）。**按文档体积计权**（尽调模块 P3 稳定性余项 #2，dev-board#100，取代旧的固定 `LIBRE_KEEPALIVE_MAX = 3`）：`LIBRE_SIZE_UNIT_BYTES`=2MB 是 1 个权重单位，`LIBRE_WEIGHT_BUDGET`=6 是总权重上限，`libreInstanceWeight(fileSize)` = `max(1, ceil(fileSize / 2MB))`（体积未知按最小权重 1，退化成旧的按数量语义）。`touchLibreLru(pane, fileId, fileSize)` 新增第三参——刚激活那份的体积由调用方 `onActiveOfficeFileChanged` 直接传入，池里其它 key 的体积经 `libreWeightOf(key)` 从 `_libreRefs` 已挂载实例的 `file.fileSize` 反查（未挂载按权重 1）；从最近使用往回累计权重，一旦超预算，该 key 起（含自身）全部是淘汰候选，交给 `evictLibreInstance` 逐个判活动文件保护再淘汰。150 页/6.6MB 级文档权重=4，两份即超预算，避免旧版"三个大文档同时驻留吃到约 2.4GB"（实测基线）；普通几百 KB 文档权重恒为 1，同时保活数量不降反升（旧固定 3 → 最多可到 6）。活动文件保护不变：`evictLibreInstance` 对 `left:activeFileIdLeft`/`right:activeFileIdRight` 一律跳过，与体积无关。**预热备胎**（PR#220）：libreSpares（{key, file}，file=null 是后台预 boot 的空白隐藏实例），onActiveOfficeFileChanged 里 maybeAdoptLibreSpare（须在 touchLibreLru 之前，靠"不在 lru 记账"识别无实例）过继给池外首开文档，过继后按 'left:fileId' 常规记账；补胎在过继 ready 后（scheduleLibreSpare，4s 延迟）。仅左窗格设备胎（webview 不能跨容器移动）；h5 无 checkbaDesktop 不建胎；常驻多一个空白实例内存（数百 MB）。
- **低内存引擎预算（dev-board#721）**：上述体积权重之外，宿主 `host.systemMemory.totalBytes` ≤ 8GiB 或缺失/无效时（Windows 为 < 12GiB，dev-board#2218）仅在没有常规文档引擎时预热首套空白引擎，已有文档（包括尚未 mounted）或备胎已过继后不再补第二套空白；全部文档关闭后延迟 4 秒恢复首开预热，期间重开文档则取消补胎。常规驻留目标限制为 2 个引擎（单窗格 = 当前文档 + 最近后台文档；双窗格的活动文档优先占名额）；**Windows < 12GiB 限 1 个**（`windowsOneEngine()`，dev-board#2218：单窗格只留当前文档，切回别的文档先经 flushSave 保存再冷开，可编辑约 3–4 s、只读预览即时；双窗格两份活动文档各留一个）。macOS/Linux 不走 1 个引擎：8 GB Mac 实测第二个引擎不造成换页，每次切换冷开得不偿失（lead 2026-12-10）。已知 >8GiB（Windows ≥12GiB）设备保留原策略。读取的是 Electron 主进程传给 preload 的物理内存快照，不用浏览器 `navigator.deviceMemory` 的截断值。实例上限与体积预算任一超限即沿既有 `flushSave` 淘汰链处理；保存失败必须留住，保存期间重新激活/回到预算内也不淘汰。三方合并的 hidden 实例仍按需创建/释放，不属于后台预热。**不要恢复 Chromium 后台节流或 display:none**，会重新触发 #539 的冻结问题。测试：`frontend/tests/project-home/libre-pool-memory-policy.test.mjs`。
- **分屏两份都开着、内存不够时收起一份（0.100.0，只在 Windows < 12GiB）**：`scheduleLibrePressureCheck` 每 30 秒查一次；没有后台引擎可淘汰、又是 `visibleLibrePair()`（两格都就绪）时，对**没聚焦**的那格调 `LibreOfficeEditor.rest()`。标签和组件都留着，只拆引擎（`teardownEngine()`，与 `remountEditor()` 共用），原位换成只读画面，写着「电脑内存不够，先收起了这份。点一下接着编辑」。
  - **不收**：60 秒内律师碰过、8 秒内有 AI 命令、正在输入法选字或单元格里打字、正在重载／退回版本、`flushSave` 没回 `true`、取不回刚存的字节、有打开密码、原生引擎（`_nativeSurface`）。收的途中只要有新动作（`undisturbed()`）就放弃。
  - **恢复** `wake({focus})`：律师点那一格、聚焦或切回那个标签 → `wakeLibreInFront` 立刻恢复，不看内存也不等另一边；AI 要改、要打开、检查点要暂停它 → `wakeRestingLibre(fileId, matter)`，一律不抢焦点。内存还紧且另一格的 AI 正在改时先等它停（画面写「等另一边改完」），最多 `REST_WAIT_MAX_MS` 20 秒，到时照常恢复，不让这边的活失败。
  - **收起着时**：`flushSave`、`prepareCheckpointRestore` 直接回 `true`（收起前已存好、没有引擎会盖掉退回的版本），`reloadFromBackend` 只换只读画面。拿执行器的新代码要认 `inst.resting`，不能把它当成「没打开」。
  - **各格式**：Word 用 docx-preview 画全文并停在光标所在段（段号只数正文段，与 `get_view_position` 一致）；Excel 的快速预览只有第一屏，有图片、按钮时不显示，只剩文件名和那句话；PPT 用已缓存的渲染页，没缓存同样只剩文件名。恢复后 Word 回到光标处、Excel 回到原表原格、PPT 回到原页。PDF 不走这个引擎，不适用。
  - **已知限制**：恢复后撤销记录没了（与淘汰、重启引擎一致）；只用滚轮滚过、没点过的位置回不去；拖证据到收起的那格会提示先打开文件。
  - 分屏两份都开着时这个检查会一直每 30 秒续上，页面卸载时清；单测用真定时器开分屏的，要自己 `clearTimeout(vm._librePressureTimer)`，否则进程不退。测试：`frontend/tests/project-home/libre-rest-wake.test.mjs`。

## 启动链路（打开 docx → 可编辑）

激活文档 → 渲染 LibreOfficeEditor → getEditor() IPC（装隔离+起服务）→ 建 webview（persist:zetaoffice）+ 并行 prefetch 文档字节 → editor.html/editor-main.js 选传输 → bootZetaOffice（校验 crossOriginIsolated、fetch CJK 字体、fontconfig conf、加载 soffice.js、uno_main resolve worker port）→ office_thread.js boot（Desktop.create → 空白 swriter、RecordChanges=true、installModifyListener → ui_ready）→ executor 握手 ready → loadDocument：`load_document {bytes}` 写 MEMFS + loadComponentFromURL 重定位 xModel → ready → onLibreReady 注册 executor + syncLibreExecutor。

## Quickstart 浏览器编辑器与降级契约（dev-board#1940）

- `./scripts/quickstart.sh` 默认执行 `npm run build:zetaoffice` + `DEMO_STRICT_ENGINE=1 node demo/tools/fetch-lowa.mjs`（无需环境变量；`AWD_NO_EDITOR=1` 排错关闭）。引擎从 `www.aiworkdeck.com`、`www.workdeck.ai` 取，字体从上游 jsDelivr、GitHub 取（`LOWA_FONT_BASE` 可指定副本）；公开桶 `awd-gf-demo-image` 里没有引擎和字体，不作来源（dev-board#2971）。校验仅信任仓库内 `demo/lowa-engine.sha256.json` 与 `desktop/scripts/fetch-lowa-assets.js`（`FONT_PINS` / `METRIC_FONT_PINS`），不信任下载源旁边的 `.sha256`；源码包剔除 `.github/` 时 `demo/tools/lowa-pin.sh` 读取打包生成的 `scripts/quickstart/lowa-pin.txt`。
- `frontend/scripts/quickstart-editor-plugin.mjs` 在 Vite quickstart 模式（仅监听 `127.0.0.1`、`cors: false`）下托管 `/zetaoffice/*` 并按 `lowa/.encodings.json` 回放 `Content-Encoding: br`、下发 `COOP: same-origin` / `COEP: require-corp`，且同源代理 `/api` 与 `/git` 到本机回环后端（保留全部后端安全头、未登录仍 401/403、外站 Origin 与 CORS 预检回 403）。该中间件排在 Vite 自带 host 检查之前，所以自己先校验 `Host`：只认 `127.0.0.1` / `localhost` / `[::1]`（可带端口），其余一律 403（防 DNS rebinding）。页面「示例」标注只给 seed 建的演示项目：`seed-demo.mjs` 输出的项目 id 经 `quickstart.sh` 导出为 `VITE_QUICKSTART_DEMO_PROJECT_ID`、由插件注入，`isQuickstartSampleProject` 按 id 比对，用户自建项目不标。
- 构建、下载或校验任一失败时，清除未校验引擎文件、`/zetaoffice/*` 一律返回 404（绝不加载未通过校验的引擎），演示照样启动，终端与工作台/FilePreview 页面（`utils/quickstartNotice.js`，20 语种）均显示「编辑器没装上，现在只能预览」。回归：`node --test scripts/quickstart/editor.test.mjs demo/tools/fetch-lowa.test.mjs`。

## 改尺寸时不露黑（2026-12-31）

- 现象：窗口、左栏、AI 助手、分栏线、全屏一改编辑区宽度，Word / Excel / PPT 正文就变黑几十到几百毫秒，连续拖动时一直黑，停手后自己恢复；只影响画面，内容与保存不受影响。
- 根因有两处，都在引擎画布里（把客体底色、画布清屏色分别染色后实测，父合成器露出的是客体底色，不是黑）：
  1. Qt 给 OffscreenCanvas 赋 `width/height`（同值也算）会立刻把不透明 WebGL 画布清成黑色，重画排在后面的任务里，连续改尺寸时一再推后。
  2. 重画的第一帧只是把旧画面放在更大的表面上，新露出的部分 LibreOffice 稍后才画，这时像素全零，显示为黑。
- 修法 `src/composables/zetaOfficeCanvasResize.js`：新尺寸先记账，到下一次 `clear/drawArrays/drawElements` 的同一任务里才应用；新表面的整幅上传里，全零像素在**副本**中填成工作区底色（不改引擎内存，画过的像素 alpha 恒为 255）。累计两次整幅都已画满即停止检查，每次改尺寸最多补 8 次，平时打字、滚动不扫描像素。整幅按画布尺寸 ±1 像素认（125%、150% 缩放下画布截断、Qt 四舍五入）。要替换的成员有一个换不了就整个不装，退回会闪黑的原样，编辑器照常打开。
- 依赖的引擎行为：Qt 换尺寸时先 `texImage2D(..., null)` 分配与画布等大的贴图，再整幅上传两次（RGBA 不透明副本，随后 BGRA 覆盖）。**重烧引擎或升 Qt 后要重测**。底色取 `self.__awdEditorColours` 与 `self.__awdAppTheme`，后者由 `office_thread.js` 的 `set_app_theme` 随主题更新。
- PDF 预览是 pdf.js 页面，没有这块画布，不受影响（实测修复前也没有黑帧）。
- 回归：`node --test tests/lowa-unit/canvasResizeKeepsPicture.test.mjs`。
