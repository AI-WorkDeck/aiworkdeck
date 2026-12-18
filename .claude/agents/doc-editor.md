---
name: doc-editor
description: 文档编辑器（LOWA/zetaoffice）领域。任务涉及 LibreOffice WASM 引擎、编辑器启动/boot、字体/IME、保活池与 LRU、自动保存、.uno: 命令、zetajs 编组时，先读本文档再动代码。
---

# 文档编辑器（LOWA）领域地图

职责边界：编辑器内核与宿主集成。AI 发编辑指令的链路属 ai-doc-bridge 领域。引擎 = LibreOffice 24.2.8 自建 zh-CN 版（LO core 分支 distro/allotropia/zeta-24-2）。

## Desktop text comparison isolation (dev-board2446)

The desktop main application forbids workers because Chromium can attribute their requests to the privileged owner frame. `DocDiffViewer.vue` keeps its toolbar but sends text/options through `desktopDiffFrame.js` to an owned, separate loopback iframe served by `zetaoffice-server.js`. Monaco runs there with no preload/backend authority; messages bind source, origin, lifecycle and revision. Document text remains in memory. H5/server comparison is unchanged. The exact Monaco worker HTTP path is the only canvas worker source, with restrictive response CSP. File-worker exceptions are unsafe because Electron does not deliver their response policy reliably. `desktop/tests/doc-diff-worker-policy.electron.cjs` covers actual changed documents, controls, multiple panes, lifecycle, worker attacks and responsiveness; LOWA remains in its existing editor partition.

## 交互卡顿根因（office-tier1 O8，2026-11-12）

整机测量：`frontend/tests/desktop-e2e/office-interaction-latency.mjs`（真 Electron + 备胎 + 正常自动保存，Word/PPT/Excel 同链路；`OFFICE_LATENCY_*` 环境变量传本机文件）。根因与处理：
- **soffice.js 是 Embind ASSERTIONS 版**：`attachFinalizer` 给每个传到 JS 的智能指针造 `new Error`+`captureStackTrace`+`.stack`，只为 GC 时打印「leaked C++ instance」。整机 trace 占 office worker CPU 约 40%。`desktop/scripts/fetch-lowa-assets.js` 取件时经 `lowa-js-patches.js` 摘掉这段（保留 finalizer 注册），引擎内实测 get_ui_state 114→28ms、读页 110→16、写格 127→17、首存 article.docx 11.5→3.6s。下次重烧引擎改用非 ASSERTIONS 构建从源头去掉。
- **自动保存空闲门**固定 1.5s → 大演示文稿每次停笔都整篇导出（14MB 冻 2.5–4s）。改为 `autoSaveIdleMs` = 上次导出耗时×2，夹在 1.5–8s；`forceAfter` 兜底不变。
- **Calc 逐键不重绘**：`postNativeKeys` 原只给 Impress 唤醒 Qt 空闲循环，Calc 连打时最后一键才上屏；现两者都按批唤醒一次（不逐键、不轮询）。
- **审阅气泡轮询**：非 Writer 文档回 `available:false` 后，逐键 resume/documentChanged 不再排 `get_review_layout`；换文档（load_document/比对构建）复位。
- **后台写作调用**（设置/词表/学习/自动补全）`accountPrompt:false`：会话失效时静默失败，不在打字途中弹登录框；改写/采用等主动操作照常提示。
- 待办：三个写作辅助宿主各自分页通读全文（大文档 Word 主因），宜按 revision 共享一次读取；PPT 缩略图与备胎启动在打开后 10s 内与交互争 worker。

## 批注范围的结尾锚点（dev-board#2180，2026-12-10）

- 带范围的批注在正文里有一个不可见的结尾锚点字符（文本段类型 `AnnotationEnd`）。Writer 自己的退格/删除把它当普通字符删：不跟踪修订时整条批注消失，跟踪修订时批注丢范围（docx 里没有 commentRangeStart/End）。
- worker `delete_backward` / `delete_forward` 先 `stepOverCommentEnds`：光标贴着锚点就跨过去再交给引擎。**光标不一定是折叠的**：新建批注后点回正文、点在批注文字末尾，视图光标可能是「只选中锚点」的不可见选区（getString 为空），必须先收拢再跨（RC 0.94.1 退回，Q 的真实审阅稿）。
- 回归：`test:lowa-comment-anchor-keys`，含 Q 的审阅稿夹具 `tests/lowa-e2e/fixtures/review-tracked-comment.docx`（同段有他人修订）与鼠标点击路径。

## 新建文档的随包模板（dev-board#2022，2026-12-07）

「新建 Word/Excel/PPT」由后端 `LocalFileStorageService.createFromTemplate` 复制 `backend/src/main/resources/new-document/` 的随包模板（安装包里原来没有 `docs/template.docx`，旧的裸 `XWPFDocument` 没有页面尺寸，引擎按 Letter 落盘；表格 Letter；演示 4:3 且首页空白）。纸张由 `NewDocumentTemplates.paperFor(地区, 界面语言)` 决定：桌面版取操作系统地区（JVM `Locale.Category.FORMAT`），在 `LETTER_REGIONS`（美、加、墨、菲等）里用 Letter，其他已知地区一律 A4；地区未知（云端进程）才看界面语言，en-US → Letter。页边距 2.54 cm（= 页面设置「常规」），字体未定（仍是引擎默认，E2 另议）。演示文稿 16:9、首页标题版式带空标题/副标题占位。服务器显式配置的 `storage.local.template-path` 文件存在时仍优先用于 .docx（源码目录下跑后端会用到仓库里的 `docs/template.docx`，是 A4）。
- **没有缺省字号的 docx 存一次字号就变（dev-board#2357）**：引擎缺省是中文 10.5、西文 11（工具栏只显示中文那个），docx 的缺省字号只有一格，导出写的是西文的 11，于是中文变大、分页移动。规则（产品决定）：①新建文档按界面语言写进文件自己的样式——中文界面 10.5，其他语言 11；后端凡 `new XWPFDocument()` 一律经 `util/DocxDefaults.apply`（`DocxDefaultsTest` 扫源码守着，不许裸建），新建模板按语言分份；新建文件的段落缺省（段前段后 0、单倍行距、不开孤行控制）与中文字体（Noto Serif SC）也写明编辑器显示并存盘的值，否则 Word 用自己的段后 8 磅 / 1.16 倍行距 / 微软雅黑，第一次保存后 Word 里页数会变。②外来文件没有样式部件、或样式部件里没有 `docDefaults` 的（Word 这时按自己的 Normal 模板显示），由 `office_thread.js` 的 `applyNoStylesDefaults` 在打开时按正文定：汉字占「字母+汉字」一半及以上用中文 Windows Word 的 11 磅等线、段后 8 磅、1.16 倍行距（owner 12-16 决定，G-9 实测；`noStylesDocxProfile` 里的 `ZH_SCREEN_LIKE_WINDOWS_WORD`，关掉回到 #2357 的 10.5 磅、0 磅单倍），否则（含空文件）用英文版 Microsoft 365 Word 的 12 磅 Aptos/DengXian、段后 8 磅、1.16 倍行距；都开孤行控制（Word 缺省开、引擎缺省关）。只管屏幕：存盘不写这些缺省（见下一条）。docDefaults 为空（rPrDefault、pPrDefault 都没有）的中文正文文件也按这套补；写了段落缺省、只缺字体字号的中文文件保持原样（编辑器里等线单倍行距比 Word 高，补了反而多一页，G-9 e-pPrOnly-zh）。`docDefaults` 在而没写字号的（Word 显示 10 磅，引擎一致）不动。③docDefaults 里字体字号、段落缺省都写了的文件这段代码不碰（存出的 styles.xml 与改前逐字节相同）。打开时记下的原文件属于当前模型：只换署名（`load_document({authorName})`）、空字节、换文档被拒都不清记录；第一种打开方式失败走 `private:stream` 的，同样从 MEMFS 里的原字节记下，原字节没写进 MEMFS 时不补屏幕缺省（复核 P1/P2，`default-font-size.mjs` 的「换署名 / 换文档被拒 / stream 打开」三条路径）。已经存成 11 的旧文件不自动改。回归：`npm run test:lowa-default-font-size`、`tests/lowa-unit/no-styles-docx-profile.test.mjs`。
- **存盘只写回原文件写过的缺省（dev-board#2375）**：上面②那套缺省只管屏幕。没写缺省的文件，每种 Word 用自己的一套（G-9 实测：中文 Windows Word 11 磅等线、段后 8 磅、1.16 倍；英文 Mac Word 12 磅 Aptos、段后 8 磅、1.16 倍），存盘写死哪一套都会让另一种 Word 变样。所以 `export_document` 之后由 `restoreStatedDocx` 按打开时记下的原 styles.xml（`recordStatedDocx` / `statedDefaults`）改写：docDefaults 与缺省段落样式里字体、字号、段距、孤行控制等属性，原文件（docDefaults 或缺省段落样式任一处）没写的就删（`pruneUnstatedDefaults`）；原文件没有主题部件就去掉引擎生成的主题（连同 rels、Content_Types、themeFontLang），有的话放回原文件的主题字节——引擎重写的主题丢了按文种的字体表（Hans=等线 等），Windows Word 的中文字体会跟着变。打开后缺省被改过（`defaultsSnapshot` 不同，如 AI 改正文样式）就不删、照常写出。占位字体（OpenSymbol 等）仍写成空名（`dropDocDefaultFonts`）。ZIP 改写用 `zipRewrite`（换部件或删部件，其余逐字节拷贝）。**已知不能对齐**：原文件根本没有样式部件时，中文 Word 用内置「正文」（孤行控制关），英文 Word 开着；存盘必然带样式部件，只能随 Word 的通常缺省（开），中文 Word 里分页位置可能移一段，字号段距页数不变。回归：`default-font-size.mjs` 的「存盘不多写原文件没写的缺省」「主题部件与原文件一致」，`lowa-unit/docx-standin-fonts.test.mjs`。
- **限制编辑与「标记为最终版本」照原文件写回（dev-board#2430）**：引擎导出会去掉 `edit="trackedChanges"` 的 `w:documentProtection`，其余的把 hash/salt 写空、丢掉 algorithmName/hashValue/saltValue/spinCount（Word 里密码失效，谁都能不输密码解除）；只读保护还会被加上 docProps/custom.xml 的 `_MarkAsFinal`（Word 显示为最终版本）。`restoreStatedDocx` 里 `restoreDocumentProtection` 把原 settings.xml 的元素逐字节写回（原文件没有就不写，引擎去掉了就按架构顺序插回），`dropMarkAsFinal` 只在原文件没有时删这一条属性，custom.xml 是引擎只为它建的就连部件、`_rels/.rels` 关系和 Content_Types 一起去掉。编辑器打开受保护文件仍可直接编辑、不提示（另卡）。回归：`npm run test:lowa-document-protection`。
- 模板由 `NewDocumentTemplatesGenerator`（测试树，`-Dawd.regenNewDocTemplates=true`）生成，别手改。POI 从版式复制占位时会带上「单击此处编辑…」提示字，生成器清空并补一个空 `<a:p>`。
- 地雷：引擎把副标题装成 `presentation.SubtitleShape`，worker `shapeKind` 只认 `*TextShape` 服务名，报成 `'text'`（大纲占位 `OutlinerShape` 同理）。
- 回归：`mvn -Dtest=NewDocumentTemplatesTest,BlankOfficeTemplateTest test`；真引擎 `npm run test:lowa-new-document-templates`（Word/Excel 打开、编辑、导出重开、转 PDF 的纸张；PPT 16:9 与占位；`NEW_DOC_TEMPLATE_DIR` 指向旧模板即转红）。字号与分页：`npm run test:lowa-default-font-size`。

## 移入回收站的已打开文件（dev-board#2024，2026-12-07）

FileTree 移入回收站（单个/批量）前按 `allFiles` 的 parentId 链算出被删项连同文件夹子孙（`collectSubtreeIds`），经 `beforeSoftDelete` 钩子让工作台把其中已打开、未落盘的 Office/纯文本/draw.io 编辑器先存掉（`utils/deletedFileTabs.js`，判据同 closeFile；存不下就不删并提示），删除后 `file-deleted` 带子孙 id，标签全部关掉。后端对回收站文件的保存回 409 `reason:"FILE_IN_RECYCLE_BIN"`（awd backend，dev-board#2021），LibreOfficeEditor 落成 `binnedSaveFailed`（不是 movedSaveFailed）：改动留在编辑器、保存暂停，提示条「还原」（从最上层仍在回收站的祖先文件夹还原，再补存）/「关闭」（`awd:close-file-tab`）。Word/Excel/PPT 共用此路径；PDF 预览不保存，只随删除关标签；纯文本/draw.io 被拒收时仍是通用保存失败。Excel「删除当前表」先确认。
- 回归：`tests/project-home/recycle-bin-open-tabs.test.mjs`、`tests/toolbar/calc-delete-sheet-confirm.test.mjs`。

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

## 引擎堆 1 GB 与换引擎（R-086 浸泡，2026-11-14）
- 现象：150 页合同（修订开启）在可见标签上每轮自动保存漏约 10 MB，约 30 轮引擎 OOM 中止；中止后画布停在最后一帧像能编辑，保存永远失败。
- 根因三层：① zetajs 代理只在 V8 GC 时释放（FinalizationRegistry），worker JS 堆小到几乎不 GC → 加 `zetajs.release()`，段落索引换下的旧数组在无命令在途时显式释放；② 宿主 `__agent` 读切修订视图再切回，每次切都清索引 → 索引按视图存放（`parkedParaIndexes`），正文没变（`reviewRevision`）就原样取回；③ **LibreOffice 原生侧**逐段 `nextElement` 约 0.9 KB/段、每次 `load_document` 约 22 MB 收不回（释放代理、重装文档都收不回）→ 宿主兜底：保存后 `get_engine_heap`（不分配内存的高水位扫描，**绝不用 malloc 探**），过阈值在安静、已全部保存、不在输入法组字时换新引擎并恢复光标位置（`get_view_position`/`restore_view_position`）。
- 地雷：控制器 `restoreViewData` 运行期调用不生效，位置一律按光标恢复。阈值/间隔可不发版调：localStorage `awd.engineHeap` = `{"recycleAt":0.7,"checkEveryMs":60000,"hardAt":0.85}`。
- 硬上限（dev-board#2174）：一直在打字/撤销时 8 秒安静门永远不开。堆在脏文档上也量；过 recycleAt 后每 3 s 量一次（`watchEngineHeap`）；到 hardAt 走 `renewAtCeiling`：键盘挪到宿主输入框（`memoryRenewing`/`renewTyped`）→ 探针排空引擎 + 等 AI 命令 → `flushSave` 确认成功 → 换引擎 → `finishCeilingRenew` 在恢复的光标处补回记下的字（Writer；Excel/PPT 或位置没恢复则放进 `engineNotice` 供复制）。保存没确认就不换、字还给原引擎、30 s 后再试。软换新在 `memoryRenewing` 期间被挡住。
- 崩溃恢复后的光标（dev-board#2193）：引擎崩了就问不到光标，所以宿主在每次保存成功、每次堆健康（< recycleAt）时调 `noteViewPosition()` → `get_view_position({ ifIndexed: true })` 按文件记一笔（`_lastViewPosition`），`onGuestProcessGone` 把同一文件的那笔带进 `_engineRenewal.position`，`afterEngineRenewed` 先恢复修订视图、再恢复光标（换新与崩溃同一路径）。`ifIndexed` 只在段落索引现成（当前或停放、正文没变，`paraIndexReady()`）时定位，否则答 `indexed:false`——**不许为了记位置重建索引**。
- 引擎中止（`engine-failed`）与渲染进程没了走同一条恢复：换引擎重装最后一次保存的内容，`engineNotice` 写明恢复到哪一刻、之后的改动没保存上；进行中的保存不落 saveFailed。
- 地雷（dev-board#2166）：worker 里自己建的 UNO 游标/区域（循环里尤其）用完必须 `releaseUno(...)`；缓存（locator cache）用完 `releaseLocatorCache`。漏掉的代理等不到 GC，最终稿视图下每次编辑都要多付它们的代价，自动保存一轮比一轮慢，人手打字约 1 分钟引擎中止（120 处修订即可复现）。守卫 `final-view-edit-signals.mjs`（不强制 GC：活代理/次 + 多次导出后退格 ≤ 2×新开）。
- 地雷（dev-board#2169）：审阅面板与页边卡片的整表读用 `list_revisions({ sliced: true })`：每 40 ms 让出一次（`REVIEW_READ_SLICE_MS`），期间来键立刻执行；切片之间有编辑、换文档或段落索引失效（`paraIndexEpoch`，导出/切视图也算）就返回 `code: 'REVIEW_READ_SUPERSEDED'`，调用方保留旧数据稍后重读（面板 1 s 后、卡片走 stale → FRESH_DELAY），不许当失败报红条。`reviewLayout` 需要重读元数据时因此返回 Promise。worker 内部的同步调用（AI、快照）不带 sliced，照旧同步。新加的整表读跟同一规则：只在空闲读、切片、跨让出点不留 UNO 句柄。
- 地雷（dev-board#2169 c1）：段内退格/删除不重建段落索引，但最终稿/页边视图里有「删到段落标记」的修订时要丢掉索引。是否有这种修订只读缓存 `spanningDeletionCache`（`knownSpanningOrYes()`，未知按「有」= 旧行为）；`buildParaIndex` 和按键路径**不许**调 `hasParagraphSpanningDeletion()`（1000 处修订约 850 ms）。缓存只在视图切换/导出时重算；打字、段内删除、回车、段内选区删除把它带到下一版本（`textOnlyEditDepth` / `spanningKeepDepth`）。新增的编辑路径若可能删到段落标记，不许带。
- 地雷（dev-board#2209；**dev-board#2237 起用户的最终稿不再走这条绕行**，引擎直接处理，绕行只剩页边/批注框）：最终稿视图 + 记录修订时，引擎拒绝「同段后面有被隐藏的删除段落标记」之前的退格/删除（不标记、不报错、光标照走；页边视图、未留痕、隐藏的删除词都正常）。`deleteKey` 用 `charBeforeHiddenMark()` 只读该字符到段尾的文本片段（不许读整篇 redlines）判定：之后开始、段内不闭合的删除修订是候选，但最终稿会丢掉「删到段尾为止」那条删除的结束片段，所以候选的 RedlineText 必须含段落分隔（两段）才算隐藏段落标记，命中时在最终稿里先选中那个可见字符，`deleteInline()` 切到 inline 视图、`oneCharAtEdge()` 只删最终稿显示的那一个字（两端都对不上就什么也不删），再切回 final（finally 里）。实测（tracked-1000）：结构变动后首个绕行键约 420 ms 一次，之后每键约 55 ms（普通键约 35 ms）；CDP 录屏 0 个过渡帧。真引擎回归 `npm run test:lowa-final-view-joined-delete`。
- 地雷（dev-board#2234，P1，0.94.x 已发版受影响）：选区**跨过或位于**隐藏的删除段落标记之前时，最终稿只删标记之后的部分；页边/批注框视图（margin/balloons）更糟：别人待定的段落标记删除被**静默接受**（两段存成一段、无修订，全部拒绝也恢复不了），之前留痕删掉的字会丢失，后段正文被记成那位审阅人的删除。键盘退格/删除/剪切、覆盖输入（`typeOverSelection`）、粘贴/替换（`replace_selection`）、工具 `delete_selection` 全都中招（UNO `setString('')` 也一样，是引擎行为）。这些入口统一走 `acrossHiddenMark(fn)`：`selectionBeforeHiddenMark()` 在最终稿/页边/批注框 + 记录修订下，读选区起点到**选区终点所在段末**的文本片段找隐藏标记，命中就 `deleteInline` 切 inline 视图、整段选区原样重选后执行，**一个撤销组**，切回用户原来的视图（不是写死 final）；页边类视图还要 `rememberInlineUndo()`，否则撤销在页边视图里撤 inline 记录的条目会错乱（dev-board#587）。新的选区编辑入口一律包 `acrossHiddenMark`。e2e 在存盘 docx 层断言 w:del 作者与段落标记。
- 地雷（dev-board#2244，QA AI-3）：页边/批注框视图里别人的隐藏删除（删除的字词，不只段落标记）是一个零宽点，任何跨过它的区间写入（`setString`/`applyMinimalRedline` 打在查找命中、锚点、段落对象上）都会把它丢掉；跨隐藏段落标记还会合段并把后段正文记成那位审阅人的删除。所以 margin 视图的选区门槛认**任何**隐藏删除（`hiddenMarkAfter(..., 'any')`，`marksInside` 取所有删除起点），而**对已有正文区间的写入一律走 `writeRangeTracked(range, text)`**（`rangeCrossesHiddenDeletion` 先只读判定，不命中时原样写、不动视图）：`replace_at_position`（AI 默认改字工具 doc_replace_at_anchor）、`find_replace`（隐藏视图不走原生 replaceAll）、`replace_nth_match`、`delete_match`、`delete_text`、`modify_paragraph`、`apply_review_edit`、两个补全替换、拖放移动源。单元测试 `range-writes-hidden.test.mjs` 钉着这些命令不许直接写区间；新增区间写入命令照此接入。**只覆盖正文**：判定读 `xModel.getText()`，表格单元格、页眉页脚、脚注、文本框里的区间仍走旧写法（单元格内已证实会丢，P1，dev-board#2259）。跨隐藏删除却选不中的区间一律拒写（不回退旧写法），调用方必须检查返回值（拖放在插入前中止，补全/审校建议整组回滚）。真引擎回归 `tests/lowa-e2e/range-writes-hidden-deletions.mjs`；`apply_review_edit`、补全、拖放目前只有单元测试，e2e 待补。
- 地雷：测试里强制 GC 只能发给 zetajs 所在的 `em-pthread_1`（按 target title 选）；对 `em-pthread_2` 发任何 CDP 调用（连 evaluate）渲染进程直接退出。强制 GC 后只能抓「仍被引用」的泄漏，未释放但已无引用的代理会被回收，那类靠上面的不强制 GC 守卫。
- 回归：`npm run test:lowa-heap-cycles`（每轮至多一次整篇枚举、活代理不增长、高水位与探针一致）；真机 `tests/desktop-e2e/engine-renew.mjs`（三种格式换新 + Word 中止恢复 + 连续输入中撞硬上限一字不丢）；单测 `tests/lowa-unit/engine-heap-ceiling.test.mjs`。即时审校停笔重读 2.5 s → 5 s。

## 只打开不许写盘（台账 B10，2026-11-14）

- 现象：Word 2 的 .doc、Excel 5/95 的 .xls 打开几秒后被自动保存按 Word 97/BIFF8 改写原件（标题样式与间距还丢了），用户什么都没做。
- 根因两处，都在 worker：①`retarget` 先装 XModifyListener 再做装载期规范化（修订开关、显示模式、锚点清场），这些改动先向宿主报一声 modified、随后才清标志——**每一份文档装载都会发这声**（旧 open-not-dirty 只数装载之后的，漏了），宿主若此时已 ready 就标脏自动保存，是否写盘全看时序；②`set_chrome{sheetTabs:false}` 改 Calc 的 `HasSheetTabs`，Calc 记成文档改动（连普通 .xlsx 都中）。修法：监听器挪到清标志之后装；`HasSheetTabs` 包进 `withViewOnlyChange`。
- 产品规则：Office 97 之前的格式（`detectPre97Format`：.doc 的 FIB nFib < 0x00C1，.xls 主流叫 Book 或首个 BOF 是 BIFF5）引擎读得进、写不回原格式，按只读打开（`legacyImport`，与带密码旧格式共用 `legacyProtected` 横幅），修改走「另存为 .docx/.xlsx 副本」，原件一个字节不动。Word 97+/BIFF8 的 .doc/.xls 照常可编辑保存。
- 回归：`node tests/lowa-e2e/open-not-dirty.mjs`（装载期间与之后都不许报 modified，含 `fixtures/legacy-import/` 三份旧版格式与表格 sheetTabs）；真机 `node tests/desktop-e2e/legacy-open-no-write.mjs`（打开不写盘、mtime 不变；旧版格式真改一笔仍不写原件，另存副本是合法 zip）。

## PPT/Excel 一流化（office-tier1，2026-11-12）

2026-11-12 在真实 LOWA 引擎实测。
- Impress 标题占位符：`slideReplaceTextRange` 写后不回读就导出，会按旧长度截断（「案件概况」→「案件基本情况」落盘成「案件基本」）；写后 `text.getString()` 回读修复。
- Impress 部分 UNO 写入（slide_write_notes、slide_format_text 等）不置 modified、不发修改事件 → 宿主不自动保存、关掉即丢。`execCommand` 末尾 `markSlideWriteModified` 对成功的 slide_* 写命令统一标脏（读类按 `SLIDE_READ_ACTION_RE` 排除）。
- 文字颜色与主题色：pptx/docx 文字常带主题色，只写 CharColor 导出仍是 schemeClr。统一走 `setCharColor`（同时 CharColorTheme=-1）。Calc 单元格区域没有 CharColorTheme，CharComplexColor 断不开；`setCalcFontColor` 走 `.uno:Color` 派发（实测导出 rgb），失败退回属性写入。
- `sheet_write_cells` 字符串类型判定 `sheetTypedInput`：>15 位数字串（身份证/银行卡）保文本；千分位、¥金额、百分比、ISO/年月日日期写数值，「常规」格式时配格式；3/4、TRUE、12:30、001 不猜。回执新增 `cellsAfterWrite`（首行、末行、公式格的地址=值）。
- `slide_move_page`：.uno:MovePage* 是界面派发，两种静默失效——刚插页/刚打开时（让出事件循环重试最多约 1.5s 可恢复）；宿主把菜单栏、状态栏、工具栏三样同时藏掉后（set_chrome 此时整个 LayoutManager 不可见）一律失效。`slideMoveRetry` 进入重试时 `showHiddenLayout()` 打开 LayoutManager，整轮重试（最多约 1.5s）都开着，在 finally 里藏回；只在单次派发那一下打开不够（2026-12-08 新模板下 5/5 移页落空）。**地雷（dev-board#2023）**：旧做法「显示状态栏再藏回」借的是 set_chrome 显示任一项就 `setVisible(true)`、藏回单项却不 `setVisible(false)` 的副作用，LayoutManager 从此可见，原生「幻灯片」窗格和属性侧栏露在编辑器里；别再用局部 set_chrome 开关来「唤醒」派发。回归 `npm run test:lowa-ppt-move-hidden-chrome`（`PPT_MOVE_WORKER=dist` 旧 worker 负对照即红）。真机矩阵 p07 由 0/4 → 4/4。
- **移页只由幻灯片浏览器（slide sorter）执行**（dev-board#2301）：LO 24.2 里 `SID_MOVE_PAGE_*` 只在 `SlideSorterViewShell` 实现，普通视图靠左侧幻灯片窗格里那个 sorter。宿主刚加载就 `set_chrome` 全藏时，窗格从没建出来（LayoutManager 不可见时 `KnowsChildWindow_Impl` 报未知），sd 的 `ConfigurationUpdater` 按 100 ms、1 s、10 s 退避重试；新建幻灯片后空闲几秒再移页，下一次重试在 10 s 后，`slideMoveRetry` 的 1.5 s 等不到，第一次「上移本页」就落空。`movePageTo` 开头调 `ensureSlideSorterShell()`：`.uno:PagesPerRow`（只有 sorter 处理）不可用且 LayoutManager 藏着时，在同一个 worker 调用里显示 LayoutManager → `getConfigurationController().update()` + `processEventsToIdle()` → 藏回，约 120 ms，每个文档一次。另外交换法移到末页后要 `ctrl.setCurrentPage(page)`，否则界面停在 N-1。回归 `tests/lowa-e2e/ppt-move-after-insert.mjs`：第 1 部分按宿主顺序装载→藏 chrome→空闲 `SORTER_IDLE_MS`（默认 25000）→移页，靠测试注入的 `get_ui_state {__sorterProbe}` 先确认 sorter 不存在、移后存在，去掉 `ensureSlideSorterShell()` 即转红；后半段（`MOVE_IDLE_MS` 默认 6000，设 0 看不到这个病）守「移至末页选中被移页」。
- **新幻灯片的版式与字号**（dev-board#2302）：PPTX 每个版式导入成一个母版，新页沿用当前页的母版；在「标题页」母版上套「标题和内容」版式，正文框会压到标题上面。`slide_add_page` 设完 Layout 后若正文顶在标题底之上（`bodyOverTitle`），改用一个一标题一正文、正文在下的母版（优先名为 'Title and Content'），再经 Layout 20 → 原版式重建占位符。新占位符取样式默认 18 pt，导入的母版占位符字号是直接值，`matchMasterTextSize` 把母版同类占位符（副标题对正文框）的字号抄到没有自己字号的空占位符上。工具栏母版名经 `editor.pptMasters.*` 翻译，未收录的名字原样显示。回归 `tests/lowa-e2e/new-document-templates.mjs`。
- `sheet_read_range`：日期/时间格式的数值回显示文本（`sheetDateText`，按格式键缓存），不再给序列号。`sheet_write_cells` 回执另有 `overwrote`（被替换的原非空值，最多 20 格），模型写错格能看出并写回。
- Word 导出慢：`repairMoveRangeBookmarks` 每次导出逐条取 redline（本引擎每条 2–7ms），4107 条修订的定稿每次自动保存白耗 10s。改为按「模型 + redline 条数 + 纪元」缓存「无移动」结论：条数只增 0/1 且纪元（接受/拒绝/撤销/重做/重载时递增，见 `noteRedlinesMayHaveBeenRemoved`）未变则跳过。实测同稿保存 11.7s → 首次全扫后约 1s。已知取舍：新插入与既有同文删除配成移动只 +1 条时会漏补一次书签（Word 里显示为删除+插入），正文不丢。
- 结构改动回执带新现状：slide_add_page/delete/move 返回 `slides`（页码+标题），add_page 另返回新页 `shapes`；sheet_edit_rows_cols 返回 `usedRange` 与 `headerRow`。
- 插入类操作都要能一步撤销（dev-board#2146）：`XDrawPages.insertNewByIndex` 不记撤销（`pages.remove` 记），所以工具栏「新建幻灯片」（`slide_add_page` 带 layout、不带 title/body）改走原生 `.uno:InsertPage`（`insertPageNatively`），版式设置包在同一个 `enterUndoContext` 里；AI 调用（带 title/body 或不带 layout）仍走 API 插页、结果不变。Excel 新建工作表、Word 插入分页符原本就是一步撤销。真机回归 `tests/lowa-e2e/insert-undo.mjs`（`undo-redo-kinds.mjs` 同步改成「可撤销」）。
- 冷启动只读预览扩到 PPT（pptx-preview，≤15MB，`PPTX_PREVIEW_MAX_BYTES`），表格仍无预览。
- 性能实测（引擎内计时，带 CJK 字体，备胎预热后；`frontend/tests/lowa-e2e/open-format-timing.mjs` / `open-format-postload.mjs`，`OPEN_TIMING_FILES` 可传本机文件）：装载 xlsx 5000 行 1.1s、pptx 5MB 1.8s / 14MB 3.9s、docx 3.3MB 2.1s；导出 xlsx 0.26s、pptx 5MB 1.0s / 14MB 2.7s、docx 3.3MB（含 2.6MB PNG）11.5s（Word 导出偏慢，待查）。
- 地雷：e2e 页面的 CJK 字体从页面同目录取，`dist/zetaoffice` 里没有 cjk* 时中文全走回退，xlsx 装载虚高到 16s；计时必须在页面内做，导出字节经 CDP 回传 node 要多花数秒。图片是 pptx 装载/导出的主要成本（同稿去图后导出 0.2s）；JPEG 原样写回、不重编码。

## PPT 局部格式与视觉复核（2026-10-28，dev-board#1570/#1571/#1572）

`office_thread.js` 的 PPT 替换按具体页/形状和可选完整原文校验后，用文字范围游标局部写入，保留其余混合字形；插页按 LO 24.2 前驱页索引语义定位，并在后续填充失败时报告已创建页，不能让上层盲目重试。段落读取增加 runs 与背景/几何信息；段距、行距、首行/左缩进写入共用 Impress 专属处理。非零右缩进当前导出 PPTX 不保留，因此在任何其他格式写入前拒绝；不以运行时成功回包代替保存重开验证。

表格创建必须先扩充行列再设整表尺寸，否则第一行会占满传入高度。真实 LOWA 已核对 5×3 表格总高 220 pt 时每行 44 pt，随后显式行高 36/38/38/38/38 pt、深蓝表头白字及白底深字可导出重开；回读 pt 值允许引擎单位换算造成的舍入。单元格样式写入由 `slide_table_set_style` 承担，整形状填充不能替代单元格色彩。专项证据见 `/tmp/ppt-precision-table.log`。

新增 AI 工具 `PdfVisualTools.pdf_inspect_visual` 与工具栏 `DocumentVisualReviewService` 分属两条入口：AI 工具接收已导出的 PDF 文件，实际渲染目标页与可选参考页交给支持视觉的辅助模型；工具栏仍沿用用户发起、revision 守卫与当前编辑器导出流程。两者均不能用结构数据冒充像素核验，也不自动修改文档。参考 Word/PPT 须先读格式再导出对照，精确字号/缩进以结构为准，视觉判断覆盖布局、密度、颜色与裁切。

专项 `frontend/tests/lowa-e2e/ppt-precision.mjs` 覆盖真实引擎插页、局部替换、陈旧目标拒绝、背景、段距/行距/缩进及导出重开；`frontend/tests/lowa-unit/slide-precision.test.mjs` 覆盖部分失败与无副作用拒绝。全套 LOWA 回归、专项结果与真实 AI 验收边界见 `docs/dev-notes/verification/2026-10-28-ppt-quality.md`，不能用 PPT 结果替代 Word/Excel/PDF 对应路径的验证。

## Calc 排序的原生契约（2026-10-28，dev-board#1576）

`office_thread.js` 的 `sheet_sort_range` 已移除“读单元格→JS排序→逐格写回”路径。旧路径移动了公式文本，却不重定位相对引用，且字体/底色不随记录移动；真实引擎负对照中，应为200/600/300的结果变成400/900/100，不能再将此作为可接受的功能边界。

当前WASM的 `XSortable.createSortDescriptor()` 会因未绑定的 `TableSortField` 序列报 `unregistered UNO type`。改走同一Calc原生排序的 `.uno:DataSort` 标量调度：选定目标sheet和range，`ByRows=true`，显式 `HasHeader`/`Ascending1`，`IncludeAttribs/IncludeComments/IncludeImages=true`，`Col1`为工作表绝对列号（1开始，UNO long），`Col2/Col3=0`，`UserDefIndex=0`，不继承旧的多字段或自定义顺序。依据为 [scalc.sdi 的 DataSort](https://github.com/LibreOffice/core/blob/master/sc/sdi/scalc.sdi) 和 [ScCellShell 的 SID_SORT](https://github.com/LibreOffice/core/blob/master/sc/source/ui/view/cellsh2.cxx)，不是猜测的dispatch参数。

排序仍先拒绝受保护表、无效/越界排序列和超过5000格的范围；单行/单格明确no-op，防止Calc自动扩大单格选区。原生排序负责移动单元格内容、随行样式和行内相对公式引用，不覆盖用户的外部引用策略。本轮默认配置下，范围外 `H1=D2` 保持指向D2坐标，排序后跟随D2当前值；不能承诺外部公式自动跟随原记录。错误回执为 `SHEET_SORT_FAILED`，detail保留宿主异常。

独立 `frontend/tests/lowa-unit/sheet-sort.test.mjs` 5项通过；`frontend/tests/lowa-e2e/sheet-sort.mjs` 真实Calc覆盖非A1范围、表头、升序/无表头降序、公式结果与文本、字体底色随行、保存重开及单格不扩大目标。默认读取当前worker源码并经测试服务内存替换；`SHEET_SORT_WORKER`可指定旧源码负对照。详细命令、日志及临时产物见 `docs/dev-notes/verification/2026-10-28-excel-desktop-quality.md`。该专项不是完整AI编排，也不证明Office/WPS实机通过。

## 输入法中间态光标（dev-board#1597）

LOWA 与原生候选在组合期间显示同一个持有焦点的真实 input，保留浏览器的中间选区与长串水平滚动；测量节点保持隐藏，不再用纯文本预览冒充输入过程。LOWA 将可见输入框放在正文光标上方，结束恢复透明锚点，避免 #606 正文下划线重叠。原生候选在撤权、暂停、离开视口时隐藏。Word/Calc/Impress共用 LOWA 路径；PDF 的 FilePreview 浏览器 iframe 不经过它。验证含 ime-composition、document-input 与真实 LOWA ime-underline 像素回归；真实 Calc 单元格与 Impress 文本框的中间光标、取消、中文提交及 XLSX/PPTX 显式导出重开分别由 ime-calc-preedit、ime-impress-preedit 验证；这不代替产品自动保存。搜狗真机与原生候选完整保存重开仍需另验。

## PPT 交互状态读取（dev-board#1629）

`EditorToolbar` 的画布选区/修改刷新对 Impress 使用 `get_ui_state({scope:'selection'})`：只读当前页计数、实际选中对象及字符/几何/撤销状态，不枚举全页、不命名对象、不读备注和母版。完整无参接口继续供初始化、切页、显式菜单和插件使用；打开 PPT 属性菜单后仍完整刷新。不要把高频读取改回 `activeImpressContext()`，该函数含整页形状服务类型、文字与几何扫描。

局部回包按 `documentSeq + slideNumber` 合并同页菜单快照，换页先丢弃旧快照再补完整读取；显式完整请求可升级已排队的局部读取。真实画布选区撤销旧菜单对象 override，不能在重开菜单后又编辑旧对象。局部结果的未知下标为 -1，空选区不回退首个对象，完整接口保留既有契约。新增页的原有标题保留检查仅查询 TitleTextShape 服务；实际写入期间暂停修改监听，并在 finally 恢复与补发一次修改通知，仍保留标题捕获、恢复和部分失败保护。不要对逐键原生事件照搬此同步批处理。 每批 PPT 原生按键投递后和新增页恢复监听后，在 Office pthread 显式唤醒 Qt 空闲循环；回包只是按键已投递，不能替代画布已更新。仅沿用既有 Module.resumeMainLoop 契约，不引入轮询、强制 resize 或原生 chrome。

PPT 内容修改立即失效缩略图，但全篇导航清单等宿主允许后台工作时才读；Calc 保留原即时更新，防止同数量工作表重命名在保存失败时停留旧名。页增删、移动和撤销/重做由 worker 完成后发带 documentSeq 的结构事件，覆盖宿主按钮及 guest IME 快捷键，宿主只接受当前已就绪文档。结构刷新不受内容空闲门限制。

回归：`tests/lowa-unit/ppt-interaction-read.test.mjs`、`slide-precision.test.mjs`、`tests/toolbar/ui-state-refresh.test.mjs`。完整桌面性能入口 `tests/desktop-e2e/ppt-interaction-latency.mjs` 使用合成文件、隔离路径/端口、正常自动保存与关闭重开；基线模式只恢复完整状态读取，非完整历史版本。计时用 compositor 帧匹配稳定后的实际画面，排除光标闪烁；首个变化像素可能只是形状边框，不能当作文字已经出现。须审阅匹配帧及新页连续帧、核验实际文字与原生 chrome 隐藏，不能用接口耗时替代画布体验。PPT_LATENCY_SOURCE_ROOT 可指定另一个完整旧源码构建作全链路基线；详见 docs/dev-notes/verification/2026-10-30-ppt-edit-latency.md。Word/Calc 保持原状态路径，PDF 使用 Chromium 预览，不经过本路径；四格式联查继续用 `tests/desktop-e2e/electron-upgrade.mjs`。

## Calc 标题与输入时钟候选（dev-board#1509 / #1511）

当前正式基线是 **24.2.8-zh-r11**（E1，0.92 起打包；= r10 + zh-TW 界面语言包，构建分支 engine/e1-zh-tw，启动冒烟 40/40、lowa-e2e 610/0；r10 留在架上作回退）。r10 为 **24.2.8-zhcn-r10**（2026-11-13 发布，0.86 起打包；= r8 配方 + Emscripten #28186 代理死锁回移补丁 `desktop/lowa-build/patches/apply-emscripten-patches.py`，修启动偶发挂住；四个产物 SHA 与验证见 `desktop/lowa-build/RECIPE.md`；r8 留在架上作回退，切回只改 desktop-build.yml / model-matrix.yml 的 LOWA_BASE_URL）。任何重编引擎发布前必须跑启动冒烟 ≥40 次（不能只看 run.mjs）。下文历史段落的 r5/r6 描述不能当作当前未完成清单。

Calc 行列标题由原生 `ScHeaderControl` 绘制，字体在构造时缓存，CSS 与事后 UNO `ApplicationFont` 设置不能可靠替换。构建补丁将标题字体设为包内 Liberation Sans 9pt，经 VCL 设备DPI换算；在 Paint 中用独立 StyleSettings 副本映射产品深浅令牌，以现有 `AppBackground` 判主题，不修改正文格式或全局Qt调色板。高对比保留原生路径；这不等于滚动条/菜单等全部Qt chrome已深色化。`Color(sal_uInt32)` 在该基准可为 consteval，动态主题须写成 `dark ? Color(常量) : Color(常量)`。

Qt WASM 的鼠标/滚轮分支把 `emscripten_date_now()` 纪元毫秒 double 传给32位ulong，存在越界转换；候选改用Qt自带的无timestamp重载和应用QElapsedTimer。**原生源码并非字面传零**。`apply-qt-patches.py` 钉死qtbase SHA并在configure前执行。旧r6的真实同点慢击会误选整词；生产`zetaOfficeSelectionDrag`远点点击补偿仍保留。新旧对照入口：`test:lowa-mouse-clock`（`LOWA_MOUSE_CLOCK_DRAG=1`另验取消补偿的测试构建）及`test:lowa-calc-chrome`。补丁单测不能代替实际编译、像素与交互结果。

## WASM 提示框输入穿透（dev-board#1515，补充候选）

Calc 隐藏原生 chrome 后，表头贴画布顶部，尺寸提示框可落在鼠标旁；旧 compositor 的 5px 命中外圈会截走后续移动/释放。VCL `HelpTextWindow` 本身已鼠标穿透，但 QtFrame 与 WASM 命中层丢失此语义。源码补丁仅在 WASM 的 `SalFrameStyleFlags::TOOLTIP` 分支附加 `WindowTransparentForInput`，Qt `windowAt` 跳过带此标记的窗口。不能按 `Qt::ToolTip` 类型一概排除，LO 的交互式组合框 popup 也用该类型。补充候选 r7b 已编译，旧r7裸画布列拖动失败/新r7b两种DPR114项通过，原生字体下拉框两种DPR可选可撤销；实际结果与未归因的首轮初始化超时见 `desktop/lowa-build/RECIPE.md`；禁止仅隐藏提示框或用原生工具栏有上方空白的路径冒充裸画布通过。

## 拖选期间滚轮翻页（dev-board#1393）

`get_cursor_rect()` 默认只读光标，不再读取 `selectionRects`。端点测量会通过 `gotoRange` 临时移动视光标，后台审校在 wheel 后调用它会拉回视口并打断正在进行的鼠标选区。只有 `zetaOfficeSelectionDrag.refreshSelection` 在鼠标松开后显式请求 `{selectionRects:true}`；普通 IME/审校读取不得隐式开启。非空选区的普通光标回包不清除已缓存的端点，折叠光标仍清除；键盘选区通过 `sel_changed` 刷新。

Qt 滚轮本身不更新静止鼠标下的选区终点。原生左键拖选期间，画布 wheel 后同步补两次 mousemove（偏移 1px 再回实际位置，避开 Qt 同坐标过滤）；Ctrl+wheel、已选文字搬移、mouseup/blur 后不补。回归 `npm run test:lowa-drag-wheel` 使用真实引擎、多页带修订文档与开启的审校状态，覆盖上下滚轮、反向选择、快速松手、全文与修订保留；同时跑 `selected-text-drag-move.mjs` 防止破坏选中文字搬移。松手后的显式端点测量仍可能产生小幅原生可见性调整，本修复不承诺所有选区几何读取零滚动。

## 大段粘贴与文本边界（dev-board#1172/#1173，2026-10-10）

覆盖层 Cmd/Ctrl+V 读取剪贴板纯文本后走 `replace_selection`，不是 `insert_at_cursor`。整次替换（含字符级修订分支）须配对 `lockModel/unlockModel`，用 `finally` 释放；否则多段粘贴会逐段触发布局与 JS 修改监听。`test:lowa-paste-large` 通过真实键盘和浏览器剪贴板测试 180 段约 1.8 万字、HTML+纯文本剪贴板、长单段、继续输入及导出重开全文一致；富文本剪贴板仍沿用原有纯文本粘贴语义，不代表保留 HTML 格式。

Writer 的 `ShowTextBoundaries` 与格式标记联动：打开 ¶ 时会把文本范围画成整页矩形。`EditorToolbar.applyViewPrefs` 显式传 `textBoundaries:false`，保留既有 ¶ 和标尺偏好；`set_view_options` 无参依旧只读，返回原生真实状态。不要改页边距、段落边框或使用 toggle。`test:lowa-view-boundaries` 用 r5 有头引擎核对矩形前后截图、格式标记/标尺、页尺寸与边距、干净/已脏状态及重载。

语义补全事实审读须检查 before/after 与候选组成的完整判断：光标前已经写出的因果、比较或范围框架也需依据，不因候选后缀逐字见于材料就放行。普通文书合并跨行依据时，独立的当事人主张标记（有无冒号均可）仍保留 CLAIM，引用段号仅涵盖实际保留的非空起始段至完整句末段。开发集增加同一后缀的有据／无据因果、主体、地点和条件配对回归。事实审读按正常中文句义比较依据和本次插入形成的实质断言，再给决定，不能替未限定维度添加限制，也不能把原句改成另一种更强解释来制造反例；语法审读接受现代汉语的自然省略、受事主语和无标记被动。自动 READY 只发布已审正文及引用，清空未经审读的生成式 explanation；内部候选及手动说明不改。 事实审读通过 checks 分别对照 content/scope/relation 的材料含义与拼接含义，三类均须覆盖且逐项 supported、没有缺少前提；证据 factId 必须来自本次候选所引 facts，quote 必须是对应原引文的连续片段。再与完整文字绑定、无需事实修订及无反例的总决定共同校验；有效引用只是结构与来源校验，不等于语义正确，仍需真实模型评测。

## 空内容与结构型修订的读取（dev-board#1309）

`list_revisions` 的定位优化不能改变修订正文。Writer 的单元格边界可能与正文段落位置可比较，但正文 `XTextCursor` 不能进入该单元格；用缓存正文游标读取失败时，须退回 `RedlineStart.getText()` 自己的游标，并把 `paraKey` 降为 -1，继续返回真实文字和表格元数据。否则 `locate:false` 气泡清单读到占位字符、`locate:true` 身份围栏读成空串，同一条未变化的修订也会被永远拒为过期。不得通过取消 `expectedRevisions` 身份/文字校验或改成接受全部绕过。

回归 `tests/lowa-unit/review-list-locator-cache.test.mjs` 覆盖可比较但不可跨入的单元格；`tests/lowa-e2e/revision-empty-content.mjs` 用合成段落符号、空段落和空单元格占位字符删除，核对内联/气泡、接受/拒绝、实际气泡按钮、保留其他修订及 DOCX 导出重开。共用启动器支持 `LOWA_DIST_DIR` 指向独立编辑器构建，`LOWA_ENGINE_DIR` 仍只读外部引擎。该用例不读取客户原稿。 气泡接受/拒绝失败时保留 worker 返回的可读 error/message（仅有界首行，非字符串和堆栈用现有中英文兜底）；动作失败提示不能被紧随其后的布局刷新清掉，下一次动作或加载文档时清除。`tests/revision-view/word-review-lifecycle.mjs` 覆盖两按钮、逐项失败、错误展示和原身份围栏。

## 修订往返守卫（dev-board#1939，2026-12-04）

引擎瘦身或换引擎前后必须保持绿：`npm run test:lowa-revision-roundtrip`（CI job「LOWA revision round-trip (real engine)」，TZ=Asia/Shanghai）把 12 份带修订的 docx（含 4 份压力夹具：嵌套/合并单元格、脚注尾注、页眉页脚 PAGE 域、多级编号中英数字，`fixtures/contracts/gen-revision-stress.py`）原样打开再导出，逐条比对 w:ins/w:del/移动/w:rPrChange/w:pPrChange 的类型、作者、文字、顺序与日期，以及批注和「全部接受/全部拒绝」后的正文；页眉/页脚（按引用类型命名，如 `footer:first`，部件改号不算损失）、脚注、尾注各自成一个 story 同样比对，并比对各 story 的域名（PAGE 等）；比对规则在 `tests/lowa-e2e/_revision-structure.mjs`，它自己的单测在 `tests/lowa-unit/revision-structure.test.mjs`。已知损失写进测试里的 `KNOWN_LOSSES`（不再发生也报红）。日期逐字比对。**w:date 按 Word 惯例是作者本地时间、后缀 Z 无意义**（真 UTC 在 Word 365 的 `w16du:dateUtc`，MS-DOCX 2.12.2.1），引擎新修订同样写本地时间——这是对的，**不要改成写 UTC**，否则 Word 里显示偏一个时区差；测试断言新修订 w:date＝本地挂钟。已知损失（r11）：引擎导入时丢掉 `w16du:dateUtc`、新修订也不写（`KNOWN_LOSSES`）。不含内容的 w:del/w:ins（只有空 w:r）引擎丢弃，Word 里本就看不见，不算损失。后端对应：`DocxRevisionRoundTripTest`（脱敏/复敏）。

## 自动补全开关（dev-board#1226）

本地候选卡可直接「关闭自动补全」，审校浮球菜单和右侧审校面板均显示权威开关状态并可重新开启。沿用 `awd_writing_preferences_${userId}` 的 enabled 和原默认值；关闭只停止自动弹出，Alt+/ 手动补全、有据续写、AI 审校及浮球收起相互独立。写入成功后才同步同用户各文档状态，失败回报并保留原偏好；切文档用写作会话校验，浮球请求还须审校会话一致。独立开关提交 #1226 本身不引入自动模型请求；合入语义分支后，自动模式仍使用该分支的模型链，不代表自动语义补全的质量已经验收。新增样式引用 App.vue 的语义令牌；客体 editor.html 尚未注入间距/字号令牌，新增菜单样式的 var fallback 与现有 space-1/space-2/font-size-body 保持 4px/8px/13px 一致，不另建主题通道。

验证：`test:completion`、`test:inline-review`、`tests/project-home/review-panel-inline-check-tab.test.mjs`；真实 LOWA 合成材料交互脚本 `tests/lowa-e2e/autocomplete-controls.mjs`，使用隔离端口与本工作树构建，显式用 Alt+/ 调出本地候选，验证关闭候选、菜单重开、收起恢复、短输入不自动弹词库，以及手动与审校独立，不调用付费模型；语义自动关闭/重开另由 `automatic-writing-ui.mjs` 回放覆盖。

## 编号与可选版面检查（dev-board#1176/#1177，2026-10-10）

段落正文不包含自动编号。`get_document_text` / `get_paragraph` / `get_review_context` 返回独立的 `numbering` 元数据；不能为了让 AI 看见编号而往正文拼标签，否则字符偏移与修订定位会失真。原生项目符号可能有 listId、hasLabel 而没有可读 label，不能当作数字编号。文本审阅检测见 ai-doc-bridge 的编号契约。

工具栏「版面检查」由用户选连续 1–6 页、确认耗时和用量后才导出当前编辑器 PDF；`documentVisualReview.mjs` 在导出前后及返回结果时核对 revision 和当前编辑器，变化则丢弃旧结果。后端 `DocumentVisualReviewService` 校验项目权限和文档归属，用 PDFBox 将选页转成图片，调用支持视觉的辅助模型一次（默认模型在零留存名单上时改用默认模型自己，它不能看图就拒绝）；不支持视觉即提示，不暗中降级 OCR。每次 PDF 上限 12MB，报告说明实际页码和是否覆盖全文。它不自动运行、不自动改文档，也不能把文本读取检查称为视觉验收。

当前位置接受/拒绝要完整经过宿主和客体两侧 `EDITOR_ACTIONS`。旧 0.56.0 安装包的客体 bundle 缺 `resolve_revision_at_cursor` 会报 Unknown action；源码白名单已有修复，还须重建客体产物。r5 的 RedlineStart/RedlineEnd 可能倒置，命中比较前排序区间；`revisionIndexAtCursor` 返回 `{ hit, touches, after }`（条目 `{ index, identifier, type, author }`）：hit 是严格相交（折叠光标严格在修订内部，或选区与修订非零重叠），touches 是只在端点贴合的全部修订（修订起点/终点、段落标记删除的接缝、页边视图的零宽删除），after 是往后第一个修订（dev-board#1287，含表格锚点跨 story 兜底）。`resolve_revision_at_cursor` 的契约（dev-board#2253）：hit 永远第一次就处置；touches 只有一条且是当前登录用户（`humanAuthor`）自己的修订时也一次处置（`isOwnRevisionAuthor`：`humanAuthor` 为空、是免登占位名 `PLACEHOLDER_AUTHOR_NAMES` 或引擎兜底的未知作者/Unknown Author 时不算自己的，审查 r3 M2）；其余情况（别人的贴合修订、多条贴合、after）第一次只选中并回 `success:false`、`code:'MOVED_TO_NEXT_REVISION'`、`identifier`（读不到 RedlineIdentifier 时是 `index:N`）、`type`、`author`。第二次调用：`runRevisionResolution` 在用户所在视图里核对上一次选中时记下的光标区间、撤销栈顶和文档（`atCursorPending`，一次性），都没变且那条仍贴着光标才处置它；带 `expectedIdentifier`（工具条 `utils/revisionAtCursor.js`）时还须相同，不带（插件/web 调用方，`editor-capabilities.json` 列了此动作，该文件是官网仓副本，契约说明跟进在 dev-board#2258）时同样的第二次调用即确认。点别处、编辑、撤销、换文档都会作废第一次（撤销栈满时栈顶看不出新编辑，所以还比修订条数）。第一次的记录不记动作：第一次按接受、第二次按拒绝，处置的是拒绝。最终稿视图里删除不可见，一律 `HIDDEN_IN_FINAL_VIEW`；注意最终稿里光标处的插入仍是一次处置、且看不到修订痕迹（审查 r2 S6，既有行为，未改）。`runRevisionResolution` 在 `p.__revisionViewBefore` 写入用户所在视图；页边视图下凡是撤销栈顶变了（或处置成功）就记 inline undo，失败的派发留下的空插入也要记，否则页边撤销会走 #587 卡死。选区跨多条修订只处置第一条（与 Word 不同，dev-board#2257）。不要为规避命中问题调用接受全部。`tests/toolbar/revision-resolve-toolbar.test.mjs`（路由、hit/touches/after、命令判定、两次按下与确认、页边 undo 记账）与真实引擎 `tests/lowa-e2e/revision-at-cursor.mjs`、`tests/lowa-e2e/resolve-at-cursor-target.mjs` 覆盖插入/删除、行内/页边/气泡/最终稿、接受/拒绝、边界光标、他人修订两次按下、本人修订一次按下、选中他处的严格命中优先、保留其他修订、撤销和导出重开。

选中文字鼠标拖拽移动（dev-board#1286）：LOWA Emscripten/VCL 画布未接入平台原生 DnD，左键在非空选区内按下会立即把选区清掉。`get_cursor_rect` 在 `collapsed === false` 时经 `readSelectionCaretRects`（`suppressSelectionEvent` 屏蔽临时游标移动的 `sel_changed`）返回 `selectionRects: { start, end }`；`zetaOfficeSelectionDrag.js` 在 `#canvas` capture 阶段命中选区包络盒时拦截 `mousedown`，调 `stash_selection_for_drag`（属 `FINAL_TEXT_READ_ACTIONS` / `DOC_READONLY_ACTIONS`，先清理临时 `__ai_anchor_*` 书签再保存源 TextRange 与 `getTransferable()`）；移动 <5px 松开则补发合成点击正常落光标，≥5px 进入拖拽则放行 `mousemove` 让原生光标跟随落点，松开时调 `complete_selection_drag` 在单次 `UndoContext('移动文字')` 内对比源/落点、删源插目标（保留富文本格式与修订开启时的删+插 redline）并重选新位置文字。`editor-main.js` 存在 1Hz 合成 `window.resize` 心跳，几何缓存失效须比对真实视口与 canvas 尺寸。回归：`tests/lowa-unit/selection-drag.test.mjs`、`tests/lowa-e2e/selected-text-drag-move.mjs`。

## AI 逐段修订与显示切换（dev-board#1131/#1132，2026-10-07）

`modify_paragraph` 的字符级差异须在既有 `lockModel/unlockModel` 内一次落完，并用 `finally` 解锁；否则每个差异片段触发布局及 JS 修改监听器，累计修订越多越慢。不得以整段替换或丢弃修订换取提速。异步最终文本命令由 `agentViewPending` 串行等待；显式 `set_revision_view` 在批次结束后执行，不能中途改变最终正文语义，也不能被旧显示态恢复覆盖。命令署名在真正执行的闭包内设置，排队时不改变在飞命令的作者。

宿主同文件 AI 完成的即时审阅刷新取消此前已覆盖的 modified 停笔计时器；后续真实编辑仍重新排刷新。回归 `test:lowa-paragraph-performance` 用真实引擎核对 60 段合成正文中 24 段修改、批注框切换、DOCX 原稿/目标稿双向还原及重开续改；`async-view-switch.test.mjs` 覆盖全部初始显示态、异常、重叠批次及排队署名。不得把合成引擎测试称为已安装客户端升级后的用户原稿复测。

**原生候选的页边审阅（dev-board#1474，默认关闭）**：`nativeOfficeSurface` 复用 `zetaOfficeReviewBalloons`，卡片用原生修订 ID 关联完整元数据，定位采用宿主当前 tile 视口，不能用 headless UNO 的整篇视口。侧栏与气泡对同一模型/修订世代共用在途清单读取，完成后不长期缓存。气泡裁决内部切回正文显示时，Writer 的删除摘要会重新展开；只有明确的内部显示切换、Insert/Delete 且完整文字可用时允许该显示摘要差异，原生 ID、作者、类型、时间、UNO 唯一标识和完整文本仍逐一验证。格式修订不放宽。视图重排可能让已排队绘制的页面宽度过期；主进程返回当前尺寸，宿主重新绘制，不把它当引擎崩溃，不重放写操作。完整窗口已验证实际菜单、气泡接受/撤销、三态切换、侧栏批注回复/解决/重开、历史与比较；其他原生编辑能力与最终正常负载门槛仍待验。

原生 `get_review_context`、`goto_review_range`、`apply_review_edit` 复用正文最终稿、UTF-16 坐标及 revision/原文校验；即使非 `__agent` UI 请求也不能读到删除层。最终稿全文与审校读取在缺少证明时分批建立现有完整审阅快照，不能依赖用户先打开侧栏，否则自身显示切换会把刚返回的 revision 弄过期；真实修改仍使旧建议失效。采用建议形成一个跟踪修改撤销组；普通校验拒绝返回确认无变化的回执，写入后异常仅撤回自己新增的组并核验原文，因 redo 身份不确定仍锁定后续写入。`desktop/tests/test_native_review_actions.py` 含便携测试和显式运行时门控的真实读/定位/采用/撤销/重开/故障回滚验收。600 修订诊断仍有约2秒级首次建立证明、随后数百毫秒读取成本，不代表完整 UI 无延迟；正文浮球和自动补全接线另验，不能把三个动作通过称为全部审校体验通过。

## 关键文件

原生补全/续写与右键上下文：`native_completion_uno.py` 保持既有五个写作动作及右键两动作；token 同时校验文档、revision、权限代次、实际选区和前后文，IME/只读/旧 token 拒绝须确认零改动。成功写入后的后续资料 token 必须在宿主确认 revision、重新建立最终稿证明并核对刚写完的位置后取得；期间有新输入则返回空 token，不重放写入。资料为真实多段/表格，默认表格字体、边框、行段距与数字对齐读取同一份 `house-default.json`，缺失/损坏明确失败；项目覆盖画像尚未接线。`test_native_completion.py` 真实引擎覆盖采用、失败回滚、撤销重做、格式和 DOCX 重开。会话元数据（包括 `nativePermissionSeq`）必须在调用工具栏严格参数校验前剥除，`test_native_toolbar.py` 覆盖缩放/视图/外壳分派，防补全接入破坏已有按钮。

`nativeOfficeAssistance` 复用原审校、补全与语义写作组件，但原生同页多实例必须使用各自容器、输入事件目标和视口边界；不能用全 document 查询另一份文档的菜单或监听它的 IME。正文提交应答后才通知补全/学习；权限待确认、撤回、换文档、销毁均撤掉可写状态与旧响应。原 WASM 默认参数不变。真实完整窗口验收独立于 jsdom 的双实例与生命周期回归。

补全、语义写作、审校和标尺的上下文读取，以及 `get_document_text(__agent:true)` 最终正文读取，统一等待当前输入队列提交，宿主通用 transport 与组件直调都必须经过该屏障；返回后再核对模型、输入实例及权限代次，撤权后再授权也不能接回旧结果。补全写操作自身的通知仅在本次操作范围内延后失效，且须有成功回执、写后新 token 与未被真实输入打断的证明；不能用全局 busy 忽略选区或权限变化。`native-office-surface.test.js` 包含回读自触发、输入顺序、换文档与权限往返的负向回归。

Writer 切换修订显示会发出大量 `Modify` 通知，不能一律算真实修改。会话保留完整修订身份并分批核对 UNO 全文，完成一轮后核对 CAPI 映射；纯显示变化保留语义缓存、另读几何。同一个串行写操作只失效一次，仍发 `modified` 触发保存。只有正文、story/选区、撤销、脏状态、跟踪和权限证明一致的回读通知可标 `origin:'view-read'`；原始光标通知照常处理。丢弃 guard 时，待核验或正在核验的 Modify 必须保守失效，未知选区按普通事件发布；替换完整修订列表后不得继续使用旧证明。审校采用、三类补全与标尺写入在同一队列任务内先经过 worker 屏障，再最多核验一轮完整列表，避免合法建议因未完成的只读通知而自过期；不刷新调用者 revision，正文变化、未知回调、撤权或超过核验上限仍拒绝旧请求，普通逐键输入不等待这轮核验。`test_native_revision_read.py` 是独立 600 修订真实引擎验收，包含未完成显示通知时立即采用、精确正文回读与单步撤销；便携回归另覆盖列表替换、权限撤回与在途核验。

原生 PDF 使用 `storeToURL` 导出当前可见修订态的副本，允许只读；不切换源 URL，不改变脏状态、作者、跟踪或撤销栈，输出路径由会话拥有并清理。标尺支持四边页边距与三个段落缩进，每次拖动先取当前页/选区 token，松手只写一次；跨段混合上下文不显示伪一致手柄。锁定的 Writer 26.2 页边距 slot 参数名为 `Page`、单位整数 twip，不能沿用旧版本 property 名或传 mm/100；直接写页样式属性虽会变值却不产生可撤销记录，应走原生命令并回读验证。`test_native_ruler.py` 覆盖七项单步撤销、分数值量化、权限/过期拒绝与全部值保存重开。制表位、镜像页/复杂分节与完整签名包仍未验，不能据此默认替换所有文档引擎。

**打开编辑器的重复工作（dev-board#1474）**：`LibreOfficeEditor.tryDocxPreview` 的自动预览只在引擎尚未就绪时开始，避免热备胎过继时与 `load_document` 同时解包、布局同一 DOCX；动态加载预览模块后再次核验。冷启动预览与失败后的显式 `force` 只读预览仍保留；热备胎探活失败转冷启动时，复用已下载且曾跳过预览的字节补回预览，文件、装载世代、检查点或缓存已失效则不重放，尚在下载的原回调只执行一次。`EditorToolbar.bootstrap` 先隐藏原生外壳、应用视图偏好并回读真实状态，再拉样式/字体清单；清单尚未返回不阻止视图按钮启用。设置偏好失败仍回读一次状态，不用默认值冒充引擎真实状态。`tests/toolbar/open-critical-path.test.mjs` 覆盖三文种顺序、慢清单、视图失败、热/冷启动预览及模块加载中的就绪竞争；保存、失败诊断与保活预算不变。

**表格冷启动预览（office-tier1 O10）**：`composables/xlsxQuickPreview.js` 直接从 xlsx 读「打开后的第一屏」
（活动表、保存时的 topLeftCell、冻结窗格、前 60 行 × 26 列、值 + 粗体/填充/对齐/列宽/数字格式/合并），首次打开就有、不需缓存。
流式解压读够就停（20 000 行 < 1.5 s，实测台账 3–17 ms）。**第一屏有图片/图表/按钮（drawing 锚点或 VML 非 Note 对象）一律返回 null**，
保持进度卡片——宁可不显示也不显示错的画面（与 PPT 缓存渲染同一原则）。地雷：
- 内置格式 14/22 按引擎的 zh-CN 区域显示 `2025-03-02`；
- styles 里自闭合 `<xf/>` 与 `<xf>…</xf>` 混排，必须用同一个元素正则切（先找 `</xf>` 会吞掉前一个，样式序号整体错位）；
- 流式循环里用过的 g 正则别再拿去 `matchAll`（沿用 lastIndex，中途停下的大表会全空）。

测试 `tests/lowa-unit/xlsx-quick-preview.test.mjs`。

**设了打开密码的 Word/Excel/PPT（office-tier1 O14）**：LOWA 24.2 引擎带不带 `Password` 都拒收加密 OOXML（真机探针：
三种格式、file/stream 两条路、带/不带 FilterName 一律返回 null），所以由宿主解：`utils/officeEncryption.js`
（MS-OFFCRYPTO Agile，WebCrypto + `cfb` 读写复合文档）。链路：`loadDocument` 发现 CFB 头 → 手里没有密钥就抛
`DOC_ENCRYPTED`（**密文不发给引擎**）→ 加载面板显示密码框（`passwordPromptVisible`/`submitPassword`）→ 宿主验密码、
拿到文件密钥 `_pendingCrypto` → 重走装载，引擎拿明文 → `_docCrypto` 记下密钥。`saveDocument` 与 `saveCopyAs`
在 stamp 之后过 `sealForStorage`：同一文件密钥重新加密（只换 keyData 盐与 HMAC，不需要密码、不重做 10 万次哈希），
**加密失败整笔保存失败，绝不写明文**。保存后的重载/引擎重启用内存里的密钥直接解；新开的实例重新要密码；密码本身不保存。
地雷：
- WebCrypto 的 AES-CBC 只做 PKCS#7；Agile 是无填充整块——解密要补一个特制尾块（见 `aesDecryptRaw`）；
- `CFB.find` 是模糊匹配，会把 `EncryptedPackage` 找成 `EncryptionInfo`，按完整路径精确取；
- 演示文稿冷启动预览缓存（IndexedDB 明文）对加密文件一律不写不读；
- 只支持 Agile（Office 2010+ / WPS 默认）；Standard 等报 `UNSUPPORTED_ENCRYPTION`，面板回到「请先去掉密码」的说明；
- 版本合并、比对等隐藏引擎路径直接拿后端字节，加密文件在那里仍会被引擎拒收（安全失败，不写明文）；入口（`VersionCompareTab`、`MergeReviewTab`、`services/mergeDraft.js` 的 `fetchMergeInputs`）先经 `utils/officeCompareGuard.js` 的 `assertNotPasswordProtected` 判定（`isEncryptedOoxml` + `detectLegacyEncryption`，只读字节头、不解密不落盘），抛 `DOC_ENCRYPTED`，界面显示 `version.officePasswordProtected`（请先另存为无密码副本）。xlsx/pptx 等走文本对比（`DocDiffViewer` + 后端 `file-text`）：后端 Tika 遇加密抛 `EncryptedDocumentException` 时回 `kind=DOC_ENCRYPTED`，前端同样显示 `version.officePasswordProtected`。不复用编辑器内存里的会话密钥：隐藏引擎实例与编辑器是不同实例，复用要跨实例传密钥且比对稿会带出明文，得不偿失。
- 未加密但引擎拒收（`DOC_REJECTED`）的 .doc/.xls/.ppt：`legacyOfficeDecrypt.detectLegacyFormat` 确认是结构完整的复合文档（含对应主数据流）时，加载面板显示 `editor.openFailed.legacyTitle`（格式过旧，请另存为 .docx/.xlsx/.pptx），否则仍是「引擎无响应或文件损坏」。测试 `tests/lowa-unit/office-compare-guard.test.mjs`。
测试：`tests/lowa-unit/office-encryption.test.mjs`（夹具由独立实现 msoffcrypto-tool 加密，含 node:crypto 独立核 HMAC）、
`tests/project-home/libre-load-budget-retry.test.mjs`、`external-rename-save.test.mjs`；真机 `tests/desktop-e2e/office-password.mjs`。

**带密码的旧格式 .doc/.xls/.ppt（O14b）**：引擎带密码只开得了 .doc，.xls/.ppt 一律不行（真机探针，含 Office 原生样本），
统一由宿主解：`utils/legacyOfficeDecrypt.js`（msoffcrypto-tool 6.1.0 移植，MIT，见根 `UPSTREAM.md` §4），引擎拿明文旧格式。
旧格式写不回加密，所以**只读**：`saveDocument`/`scheduleAutoSave`/`sealForStorage` 对 `_docCrypto.legacy` 一律拒绝，
保存栏给「另存为加密 .docx/.xlsx/.pptx 并打开」（`saveProtectedCopy`：导出画布当前内容 → `createEncryptionSession(密码)`
新建 Agile 加密 → 同目录建文件（重名加 ` (1)`）→ `handOffSession` 把会话交给副本的编辑器，副本不再问密码）。
旧格式没有可复用的文件密钥，密码只留在该编辑器实例内存里。加密 .ppt 的 Pictures 流按 POI 规则逐字段、每段从块 0 重起 RC4（用户真实 17 MB 样本核对；msoffcrypto 未实现这一段）；认不出的图片记录（如 FBSE）报不支持。
- 4 版复合文档（4096 字节扇区，Mac PowerPoint 会写）里的 .ppt 引擎与桌面 LibreOffice 都打不开，解密后重打包成 3 版（`writeCfb`）。
地雷：
- `submitPassword` 不能提前撤 `docLoadFailed`——失败那轮已把 `ready` 置 true，提前撤闸会让装载途中的 modified 把文档标脏；
- 旧 .ppt 形状没名字，`ensureShapeNames` 起内部名曾把文档标 modified，打开即被自动保存改写成 10 倍大（已包进 `withViewOnlyChange`，
  `lowa-e2e/open-not-dirty.mjs` 守着）。

**非空文件冷开的首个模型（dev-board#1474）**：`LibreOfficeEditor.mountEditor` 只在挂载时已知 `fileSize>0` 才向 guest 传 `initialDocument=1`，`editor-main`→`bootZetaOffice` 的 pthread bootstrap shim 转给 worker。worker 先建立 UNO desktop，首个模型直接由既有 `load_document` 装入，避免先建空白 Writer 再替换；spare、隐藏合并实例（file=null）、新空文件和大小未知的旧入口仍用空白 boot。relay ready 表示命令通道已接好，`ui_ready` 只在首个模型真正成功后发出，失败不得显示可编辑空白。模型出现前，模型命令回 `DOCUMENT_NOT_READY`；主题、右键配置和样式画像这三种引擎级配置仍可执行。缺 `bytes` 的 `load_document` 只更新署名，绝不能被异步作者解析抢先触发空白模型；显式空字节才允许必要的空白初始化。宿主空文件支路明确传空字节，无模型实例初始化失败继续落保存保护；已有空白实例的署名失败沿用容错。回归：`tests/lowa-unit/first-document-boot.test.mjs`、`tests/revision-view/boot-resize.test.mjs`、`tests/project-home/libre-redline-author.test.mjs`、`tests/toolbar/open-critical-path.test.mjs`。完整性能必须另测未预热实例的正文首帧、IME 和原文件保存，不能把跳过的 blank span 全当净收益（首次 native 公共初始化仍由真实文档承担）。

**空工作台预热挂载（dev-board#1474）**：`.editors-grid` 必须常驻，空态用同级绝对定位覆盖层呈现。原 `v-else` 导致空标签时虽在 4 秒后创建 spare 条目，却没有组件/webview；首开 Word 才冷启，关闭最后一个欢迎标签还会销毁已热实例。常驻网格保留原父容器与 key，空态、过继及分屏切换都不搬 webview、不使用 `display:none`；4 秒调度、低内存预算和关闭保存链路不变。`tests/project-home/libre-spare-mount.test.mjs` 编译实际相关模板并用 Vue renderer 验证首开前挂载、过继实例恒等和欢迎/分屏切换不卸载。宿主 `ready` 只表示装载应答，完整性能验证还须单独观察实际纸张墨迹与编辑保存，不把 ready 截图点当首次可用首屏。

**复杂文档首开与修订悬停（dev-board#1135）**：`zetaOfficeReviewHover` 启动、文档变化、滚动和 resize 只失效缓存，不读取修订；真实鼠标停留 160ms 后才读几何，命中后通过 `list_revisions({index, locate:false, documentSeq, revision})` 读取单条元数据。worker 用原生 indexed access，先检查文档与修订世代，不带 index 的原清单契约不变。编辑及视图命令期间由 `editor-main` 配对 suspend/resume，恢复不主动扫描。不要恢复首开/resize 时全量 list_revisions：600 处修订本地实测这一步约 5.3 秒，会阻塞首次工具栏初始化。回归 `test:lowa-open-revisions` 使用有头真实引擎验证首屏、鼠标悬停和导出修订保留；私有文档仅本地测量，不入库。

**前台装载优先于补胎（dev-board#1474）**：`librePool.initLibreSpare` 在实际建胎前核验两个窗格应挂载的文档；尚未注册 ref 或尚未 ready 且未失败的文档会将同一个预热计时器延后 4 秒。普通和过继文档的 `onLibreReady` 统一重计完整 4 秒，为首次绘制留出时间；失败、关标签或收起右栏后，下次计时自然恢复预热。空工作台仍为 4 秒，已有备胎不销毁，隐藏合并、低内存预算和 inactive/unmount 防护不变。回归 `tests/project-home/libre-pool-memory-policy.test.mjs`，必须用点击前无引擎的真实冷开检查第二套引擎是否仍抢在文档 ready 前启动。

**引擎构建与分发**
- `desktop/lowa-build/`：README.md（为什么自建 zh-CN）、RECIPE.md（精确配方+产物 sha256）、mega-build.sh（裸机全自动构建，PHASE_1..7）、autogen.input、patches/（两阶段 zh-CN 焙入 + ZZZ-aiworkdeck-locale-zh-CN.xcd 默认 ooLocale）。
- `desktop/scripts/fetch-lowa-assets.js` — 构建期下载 LOWA 运行时 + OFL CJK 字体到 `frontend/dist/zetaoffice/lowa/`，写 `.encodings.json`（brotli 侧车）；`LOWA_BASE_URL` 指自托管引擎（`https://www.aiworkdeck.com/lowa-engine/24.2.8-zhcn-r5/`，2026-09-11 起（v0.41.0）；r5 = r4 + 原生审阅补丁 0003（`AwdReviewGeometry`/`AwdReviewSidebarWidth`、外部审阅区命中测试越界修复），wasm.br 45.5MB、data.br 20.9MB，metadata 1935 文件与 r4 一致；r4 保留在架作回退。此前 r4：2026-08-07 起；r4 = r3 + Impress/Draw/Math 进包（--with-wasm-module=calc writer impress），wasm.br 42.5MB(+23%)、data.br 18.6MB；r3 保留在架作回退，desktop-build.yml 一行切换）。
- `desktop/scripts/lowa-selfhost.md` — 自托管流程文档。

**桌面壳服务**
- `desktop/main/zetaoffice-server.js` — 同源本地 HTTP 服务（editor.html + /lowa/* 本地优先、CDN 兜底；**洁净版不兜底**，缺内置文件直接本地 404，`tests/zetaoffice-clean-cdn.test.js`，dev-board#1941）；memoized `startEditorServer()`。**固定端口 47613**（占用回退随机；渲染层/webview/LOWA 代理一律用 IPC 回的实际 origin，别处不许写死 47613，`desktop/tests/editor-port-fallback.test.js`，问题 23）+ /lowa/* ETag/304 复验（PR#220）：origin 稳定才能让 Chromium 跨启动复用 HTTP 缓存与 V8 WASM 代码缓存（150MB soffice.wasm 免重编译）；引擎 URL 跨版本不变所以是 no-cache 复验而非 immutable，别改成长缓存。
- `desktop/main/zetaoffice-session.js` — persist:zetaoffice 分区注入 COOP/COEP/CORP（webview 跨源隔离，SharedArrayBuffer 可用，不污染主窗口）。
- `desktop/main/zetaoffice-verify.js` — ⌘⇧L 验证窗口（?verify=1，零副作用验证引擎/中文/AI 命令）。
- `desktop/main/lok-sidecar.js` — 原生 LibreOfficeKit 侧车管理器与协议桥（dev-board#1371）：`encodeFrame`/`FrameDecoder`（8 字节长度前缀帧：`[u32BE totalPayloadLen][u8 type][u24BE requestId][payload]`）、`coalesceInvalidatedTiles`（16ms 窗口按 part 合并失效矩形并重算 256×256 CSS px 瓦片网格）、`resolveEditorEngineMode`（`AWD_EDITOR_ENGINE=lok|lowa` 与自动探测回退 LOWA）、`createLokSidecarManager`（子进程生命周期与 IPC 桥）。架构规范见 `docs/superpowers/specs/2026-10-20-native-lok-sidecar-architecture.md`（含 `desktop/lowa-build/patches/0001..0003` 原生 C++ 可复用性与 `office_thread.js` UNO AI 桥 100% 保留路径）。单测：`desktop/tests/lok-sidecar.test.js`。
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
- Web 态部署布局见 `deploy/web/nginx.conf.example`（站点 root 下 `zetaoffice/`，全站 COOP/COEP）；`host.zetaoffice.isAvailable()` 在 Web 态 HEAD 探一次编辑器页，没部署就让宿主退回预览路径，而不是挂一个永远起不来的 iframe。

**宿主 UI（保活/实例管理/自动保存）**
- `frontend/src/components/EditorToolbar.vue` + `ParagraphFormatPanel.vue` — Writer / Calc / Impress 自建顶栏与 ElyOffice `PropertyGroup` 风格属性检查器卡片（dev-board#1377、dev-board#1428）：三文种默认隐藏 LibreOffice 原生 Qt 菜单、工具栏与状态栏（`CHROME_URLS` 覆盖 Writer/Calc/Impress 原生工具栏并结合 `lm.getElements()` 动态枚举与 `lm.setVisible(false)`），保留 `chromeHidden: true` 与 `reapplyChrome`/`applyChrome` 内部契约兼容就地重载测试。① **Writer**：提供「段落 ⌄」、「插入 ⌄」（表格网格、图片、超链接、批注、TOC `insert_toc`、页码 `edit_header_footer`、分页符、脚注、页眉、页脚）、「页面 ⌄」（方向、纸张大小、页边距 `set_page_setup`、标尺与格式标记）、上下文「表格 ⌄」（标准表格、三线表/全边框 `borderPreset`、底纹、垂直对齐、重复表头 `format_table` 及增删行列），并将「接受/拒绝当前 + 全部修订」折入右侧「修订显示方式 ⌄」卡片；② **Calc（Excel 表格，对照 `apps/ely-table`）**：提供二层公式与工作表栏 `.etb-calc-bar`（工作表切换胶丸 + 名称框 `sheet_select_range` + `fx` 公式栏 `sheet_write_cells`），顶栏提供垂直对齐、自动换行、合并单元格及「数字格式 ⌄」（`calcNumber`）、「单元格与行列 ⌄」（`calcCells`：边框、插入删除行列、自动行高列宽与自定义尺寸）、「数据 ⌄」（`calcData`：升降序排序、自动筛选、数据验证、条件格式、行列分组）、「插入 ⌄」（`calcInsert`：柱状/条形/折线/饼图、单元格批注、命名区域、数据透视表、图片）、「工作表与视图 ⌄」（`calcSheet`：冻结窗格、工作表新建/重命名/删除、工作表保护、网格线与纸张方向）五张 `PropertyGroup` 卡片；③ **Impress（PPT 演示，对照 `apps/ely-show`）**：顶栏提供幻灯片翻页与新建页入口及「幻灯片与版式 ⌄」（`impressSlide`：页码跳转、增删移动页、版式 Layout、母版与 16:9 / 4:3 画幅）、「插入 ⌄」（`impressInsert`：文本框、矩形/椭圆/三角形/线条形状、网格插表、图片、超链接）、「形状与排列 ⌄」（`impressShape`：画布或列表目标形状选择、填充色/边框色/线宽/透明度 `slide_format_shape`、X/Y/宽/高 pt 几何位置 `slide_set_shape_geometry`、删除形状）、上下文「表格属性 ⌄」（`impressTable`：表头加粗与边框样式 `slide_table_set_style`）、「备注 ⌄」（`impressNotes`：演讲者备注读写 `slide_write_notes`）五张 `PropertyGroup` 卡片。`get_ui_state`、`set_zoom`、`set_view_options`、`format_selection`、`set_paragraph_format`、`ui_command`、`find_navigate`、`find_replace`、`insert_image`、`set_page_setup` 均支持三文种分派（单测：`frontend/tests/toolbar/ely-property-cards.test.mjs`、`frontend/tests/toolbar/calc-impress-ely-toolbar.test.mjs`、`frontend/tests/toolbar/revision-resolve-toolbar.test.mjs`）。
- **幻灯片与工作表导航（dev-board#1505/#1506）**：`OfficeNavigation.vue` 在 `LibreOfficeEditor` 的画布左侧显示真实幻灯片缩略图、底部显示可横滚的工作表标签；顶部 Calc 仅保留名称框/公式与工作表管理。布局借鉴 ElyOffice `apps/ely-show/src/slides.rs` 和 `apps/ely-table/src/sheets.rs`（参考 commit `64b8dcdc879ae541d71326a331ac458412beb528`），独立实现 Vue 交互并复用宿主令牌。`office_get_navigation` 枚举全部可见表/幻灯片，`office_activate_item` 按 `documentSeq` 拒绝过期请求；三条导航原语在 `docEvents` 中归只读，不触发保存。`slide_get_thumbnail` 直接用 GraphicExportFilter + UNO 输出流渲染单页 PNG，不切换当前页。组件只串行渲染可见区域附近的图片，滚动期间的新请求会补发，销毁/换 executor 作废迟到结果并释放 URL。**不能只靠原生 revision 失效缩略图**：部分 Impress API 写入不推进它；`onDocModified` / `onDocMutatedEvent` 递增独立 `navigationContentKey`，保留旧图直至新图到达。Calc 原生 tabs 独立于 LayoutManager，自建底栏须由 `set_chrome {sheetTabs:false}` 隐藏，避免两排标签。回归：`tests/toolbar/office-navigation.test.mjs`、`tests/lowa-unit/office-navigation.test.mjs`、`NAV_REAL=1 node tests/toolbar/office-navigation-browser.mjs`（真实 Uni H5 组件+LOWA合成文档，非完整已安装客户端验收）。
- `frontend/src/components/ReviewPanel.vue` — 审阅面板（编辑器右栏）：修订/批注两栏清单，点击定位、逐条接受/拒绝、全部接受/拒绝、批注标记解决/删除。数据全走 worker 原语（list_revisions/goto_revision/resolve_revision/resolve_revisions/resolve_all_revisions、list_comments/goto_comment/set_comment_resolved/delete_comment），executor 由 LibreOfficeEditor 注入；处置后 emit changed → 走自动保存链路。**面板是修订的权威视图**（页边小字读不到作者/时间，且同行多格删除会在页边互叠）。**卡片是「组」不是「条」**：引擎按一次编辑操作记一条 redline，连按 Backspace 删一个词就是一字一条（页边模式下引擎不会自行合并，真机实证 5 次删除 = 5 条）；面板把 `contiguous`（worker 用区间比较给出的首尾相接判据）+ 同类型同作者同分钟的相邻条目并成一张卡，**替换配对（Q25）**：并完之后，`pairReplacements()` 再把「删除组 + 紧接着的插入组」（插入的 `contiguous` 为真、同段落、同作者，非移动、非表格操作；**只看位置不看时间**）合成一张 `typeKey:'replace'` 的替换卡（`type` 仍是 `Delete`，`text` = 删除文字，`insText` = 插入文字，`items` 含两半），接受/拒绝一次处置两半——分开处置会弄坏句子（接受删「乙方有权…自行」+ 拒绝插「如需」= 条款没了主语）。页内球形批注同用 `groupRevisions`，同样只出一张替换卡。真引擎测试 `tests/lowa-e2e/paired-redlines.mjs`（`npm run test:lowa-paired-redlines`）。处置时**从高索引往低索引**批量 resolve（index 是枚举序，处置一条后更大的索引会前移）。**批量处置走 `resolve_revisions`，不是循环调 `resolve_revision`**（尽调 P3 稳定性余项 #1，dev-board#100）：`resolveGroup` 把一张卡片覆盖的全部 index 一次性打包成一条命令；worker 侧 `redlineAt(index)` 每次都从头整棵重新枚举 `getRedlines()`，若仍对组内每条各发一次 `resolve_revision`，K 条就是 K 次 O(N) 重扫（O(K·N)），`resolve_revisions` 改成只枚举一次（O(N)）、K 个目标 index 直接按下标取引用（退回 `redlineAt` 兜底见 office_thread.js 内联注释——真机未验证过跨多次 dispatch 复用 redline 引用是否安全，取不到就退回单条重扫，不拖累整批也不会误处置）。`resolve_revision`（单条）仍保留给 AI 工具面 `doc_accept/reject_revision` 使用，未改动。**Word 式审阅窗格的三个维度**（dev-board#377，判定全在纯函数 `utils/reviewGrouping.js`，组件只渲染与发命令）：①**作者**——`authorKind(author, selfAuthor)` 三分 `ai`/`me`/`other`（`AI_AUTHOR = 'AI WorkDeck'` 与 worker `__agent` 署名同源；`selfAuthor` 由 `LibreOfficeEditor.currentAuthorName()` 一处产出，同时喂 `load_document{authorName}` 与面板 prop，**两处必须同串**，否则用户自己的修订被归成「其他人」；**拿不到用户名时任何非 AI 作者一律 `other`**，不把未署名的算到自己头上）。卡片左侧色条 + 作者 chip，顶部四桶筛选（全部/AI/我/其他人），**四个数字恒按未筛选全量算**（`countByAuthorKind(allGroups)`，切筛选不变），tab 上的修订计数也用 `allGroups.length`。②**类型**——worker 如实回传 `RedlineType` 原串，`revisionTypeKey()` 映射成 `insert`/`delete`/`format`/`paraFormat`，**认不出的落 `other` 并原样显示引擎串**（引擎取值不止这四种：Style / TextTable / TableRowInsert…），格式类顺带显示 `RedlineDescription`（「属性已更改」）。改造前只分「Delete 与其余」，格式修订被当成插入——lowa-e2e 组 33 用真引擎的 Format 串锁住映射，引擎改了取值那条会红。③**理由**——AI 的修订理由写成批注（正文常以「【修訂理由】」开头，**前缀是模型自己写的、不固定，所以不按文本识别，只按位置**）：`linkCommentsToRevisions()` 判「同段落 + 闭区间相交或首尾相接」，坐标由 worker 的 `list_revisions`/`list_comments` 同坐标系回传；用闭区间是因为页边模式下删除型在正文流里是零宽（`start === end`），只能靠相接命中。一条批注可同时挂到多条修订（一次替换 = 一删一插），组内去重后并进 `g.reasons`；**理由不进合并判据**（否则一次替换的删+插会被切碎），作者与类型进（不同作者/不同类型绝不合并）。挂不上的批注照旧单独列，批注 tab 上标「已挂到 N 条修订」。④**处置联动**——`resolveGroup` 在 `resolve_revisions` **至少命中一条**后，把该卡的 `g.reasons` 逐条 `set_comment_resolved{id, resolved:true}`（**按 id 不按 index**，修订处置后批注 index 未必仍对得上）：只标记**不删除**（删了「当初为什么这么改」就永久消失，何况 `.uno:DeleteComment` 在宿主上下文里本来就够不着）；一条都没命中时不动批注。`resolveAll`（全部接受/拒绝）**刻意不联动**——它走 `resolve_all_revisions`，拿不到「处置了哪些」，宁可不动也不批量标掉用户没逐条看过的理由。测试：`frontend/tests/project-home/review-grouping.test.mjs`（纯函数）+ `review-panel-author-reason.test.mjs`（组件级，共用底座 `tests/_lib/review-panel-vm.mjs`——它把 `utils/reviewGrouping.js` 的**真实现**喂进被剥壳的 `<script>`，只有 EvidencePanel 是桩）+ lowa-e2e 组 33（真引擎）。**第三个 tab「底稿」**（P2 前叫「证据」，文案已统一成底稿；i18n 键仍是 `editor.review.evidenceTab`）是独立组件 `EvidencePanel.vue` + 同目录外置样式 `evidence-panel.scss`（ReviewPanel 只做壳，v-show 常驻以便 tab 显示计数）：当前文档的 EvidenceLink 清单。**顶部统计条兼状态筛选**（共 N 条 / 正常 / 待核 / 已变 / 失联，计数恒按未筛选的全量算，枚举外的 status 只进 total 不硬塞进桶）；视图两选一——**按章节走两级树**（`groupBySectionTree`：一级 = sectionPath 第一段、二级 = 前两段，三级及以下并进所属二级，只有一段路径的挂一级直属）/ **按主体**（targets 文件的 PARTY 标签，来自 `getProjectFiles(pid,null,true)` 的 tags，**懒加载、只在切到该视图时拉**——整棵树对大项目不便宜，PR#550 才把文件树改成分层懒加载）；第二个筛选跟着当前视图的维度走（章节 / 主体），**章节筛选按路径段前缀匹配**（不是字符串 startsWith，否则「一」会把「一〇」吃进来）。筛选与统计全在前端算（统计要覆盖未筛选的全量，服务端再筛一遍等于多一次往返），后端 REST 未加查询参数。视图/状态/两个筛选键按项目落 `uni.setStorageSync('project_<pid>_evidencePanelView')`（面板是 v-if 挂载的，关一次就重建）；换文档后旧筛选键不在新文档的选项里会落回「全部」，否则列表莫名全空。卡片显示状态色 + 查验方式 + **置信度**（`target.confidence`，只有 P2 勾稽核查跑过才有，null 就整个 chip 不渲染——不显示 0 也不编造）+ **引文摘要**（`locatorQuote(locator)`，只认定位符里的 `quote`，没有就留空不拿文件名顶替）。三种行（一级组头/二级组头/卡片）由 `rows` computed 拍平成一个列表，卡片模板只写一份。纯函数在 `utils/evidenceGrouping.js` 与 `utils/evidenceLocator.js`，测试 `frontend/tests/evidence/panelFilters.test.mjs`（含把 `<script>` 抽出来跑 computed 链的组件级用例）；动作：点卡片 `goto_bookmark`、「保留关联」`check_link_anchors`→`keepEvidenceAnchor`、「重新指定」`bookmark_selection(EVID_new)`+`set_selection_hyperlink`+`rebindEvidenceLink`（进入该态后点卡片不跳转）、点 target emit `locate` → ReviewPanel → LibreOfficeEditor `open-evidence-target` → project-overview `onOpenEvidenceTarget` → `openFileLinkTarget`。面板与编辑器靠 `uni.$emit('awd:evidence-changed', {docFileId, source})` 互相通知重拉（常量在 `utils/evidenceEvents.js`，按 source 跳过自己发的）。**面板计数的刷新链路有三条纪律（dev-board#460，三条都踩过）**：①**`reload()` 读失败不许清零**——`run()` 在超时 / `success:false` / 抛错时返回 null，旧实现无条件写 `|| []`，一次读失败就把 tab 打成「修订 0 / 批注 0」，而文档里躺着 AI 刚做的几十条修订，律师据此以为 AI 什么都没改；现在读不回来就保留上一次的清单（过期但真实），`this.error` 照常置位（同款口径见 `EvidencePanel.load()`）。②**`reload()` 有重入闸**（`_loading` / `_again`，照 `useEvidenceAnchors` 的 `state.recheck`）：在飞时只记一笔 defer、收尾补跑一轮，**不并发再发一轮读命令**——两条读命令堆到单事件循环的 office 线程上排在写命令后面，越忙越读不回来。③**别把刷新只挂在引擎的 `modified` 边沿上**：那条信号服务的是自动保存、`editor-main.js` 里是 500ms **前沿**节流（无尾随，见相邻 `relaySelection` 的对照实现），一批写入的最后一次常被永久丢弃 —— 表现就是「AI 写完不刷、切一次标签才对」。宿主侧另有一条**无损**接缝：AI 的每条编辑命令都是宿主自己发的，命令返回 = 这一笔写完了。`agentClientActions.js` 的 `handleEditorCommand`（写入类 action 且 `success` 时）与 `handleDocStreamEnd` 经 `notifyDocMutated()` 广播 `awd:doc-mutated {fileId}`（300ms 尾随防抖，常量与写入判定在 `utils/docEvents.js`；**判定是「只读白名单之外一律算写入」**，新增写入原语自动被覆盖，漏判一条写入就是本卡的病灶本身），`LibreOfficeEditor.onDocMutatedEvent` 按 fileId 认领后 bump `reviewRefreshKey`。另：`loadDocument()` 换文档后要**同时**补 `uiRefreshKey++` 与 `reviewRefreshKey++`（版本退回 / 检查点恢复 / AI 直改文件都经 `reloadFromBackend` → `loadDocument`），只补工具栏那一个的话面板会端着上一份文档的清单。**修 `relayModified` 加尾随重发是错的路子**：那条尾随发生在编辑器页、在 worker 的 `exportInFlight` 保存闸之外，会把导出前发出的 modified 补发到导出之后，等于保存完立刻重新标脏（save→modified→save 的 3 秒循环正是那个闸要防的）。`EvidencePanel` 也订阅同一条事件（底稿那一半的写入有一半在后端——`doc_link_evidence` 是 worker 打书签 + 后端建 EvidenceLink，后端那半边不发 `awd:evidence-changed`）。测试 `frontend/tests/project-home/review-panel-reload-resilience.test.mjs`、`agent-doc-mutation-refresh.test.mjs` 与 `tests/evidence/panelFilters.test.mjs` 末条。
- 免登占位署名（D8，2026-11-24）：local-mode 的展示名是占位「本机用户 / Local user」（LocalIdentityService），不是人名。可写 Word 文档打开时若署名仍是占位且本机没设「修订与批注署名」，编辑器正文上方出一条询问（`needsAuthorPrompt`，`editorAuthor.js`）；保存写入 `REDLINE_AUTHOR_KEY` 并广播 `awd:identity-updated`，「以后再说」只管本次启动。引擎改不了已有修订的作者，所以必须在第一笔修订之前问。回归：`tests/lowa-unit/redline-author-prompt.test.mjs`。
- `frontend/src/components/EvidenceStaleBar.vue` + `composables/useEvidenceAnchors.js`（dev-board#105）：锚点核对状态机全在 composable——`classifyAnchorResults(cache, items, hashFn)`（`!exists || text===''` → orphan；orphan 不因 exists 复活；hash 变 → stale，**已是 stale 的不重复上报**）、`applyReport(cache, reports, changed)`、`resolveKeepText(exec, key, fallback)`（「保留关联」先问 worker 当前文字，问不到才用缓存）、`createAnchorChecker(deps)`（3s 防抖 `schedule()`、`_cmdBusy>0` 1s 重试、**重入时 defer 而非丢弃**（`state.recheck` → finally 里再排一次）、`flush()` 在有防抖或 defer 时立刻跑、每批 ≤200）；单测 `tests/evidence/anchorCheck.test.mjs`。LibreOfficeEditor 只接线：ready 后 `initEvidence()`（拉 `_evidenceCache` → 仅 writer 跑 `adopt_legacy_links`，有收编即 onDocModified 落盘 → `checker.run()`）；`onDocModified` → `scheduleAnchorCheck`；`flushSave` 前 `checker.flush()`、`reloadFromBackend` 后 `schedule`；`onStale` 回调经 `StaleQueue`（`utils/evidenceStaleQueue.js`：同 key 3s 内只弹一次、ignore 本会话不再弹）flush 进 `staleItems` 渲染提示条。提示条绝对定位钉在 `.libre-canvas-wrap` 顶部（与状态胶囊同一条「钉画布不钉外层」规矩）。**`listEvidenceLinks` 缓存为空时整条链路静默不跑**，没建过链的文档零开销。
- `frontend/src/components/LibreOfficeEditor.vue` — 单文档编辑器组件：webview 创建、prefetch、load/export、autoSave、flushSave、reloadFromBackend。支持**备胎过继**（watch file 仅 null→文档；引擎已就绪走 finishDocLoad，未就绪由 onEndpointReady 接手）与**只读预览接力**（字节预取完成即 docx-preview 本地渲染，previewReady 后 overlay 变成可滚动阅读 + 顶部细进度条，ready 后整体消失）。
- `frontend/src/pages/project-overview/librePool.js` — 保活池方法组（Phase 1 外置）：libreLruKeys/touchLibreLru/evictLibreInstance、syncLibreExecutor 活跃指针、`_libreRefs`/`_libreExecMap` 非响应式注册表、reloadActiveLibreInstances（版本退回/检查点恢复后就地重载）。**按文档体积计权**（尽调模块 P3 稳定性余项 #2，dev-board#100，取代旧的固定 `LIBRE_KEEPALIVE_MAX = 3`）：`LIBRE_SIZE_UNIT_BYTES`=2MB 是 1 个权重单位，`LIBRE_WEIGHT_BUDGET`=6 是总权重上限，`libreInstanceWeight(fileSize)` = `max(1, ceil(fileSize / 2MB))`（体积未知按最小权重 1，退化成旧的按数量语义）。`touchLibreLru(pane, fileId, fileSize)` 新增第三参——刚激活那份的体积由调用方 `onActiveOfficeFileChanged` 直接传入，池里其它 key 的体积经 `libreWeightOf(key)` 从 `_libreRefs` 已挂载实例的 `file.fileSize` 反查（未挂载按权重 1）；从最近使用往回累计权重，一旦超预算，该 key 起（含自身）全部是淘汰候选，交给 `evictLibreInstance` 逐个判活动文件保护再淘汰。150 页/6.6MB 级文档权重=4，两份即超预算，避免旧版"三个大文档同时驻留吃到约 2.4GB"（实测基线）；普通几百 KB 文档权重恒为 1，同时保活数量不降反升（旧固定 3 → 最多可到 6）。活动文件保护不变：`evictLibreInstance` 对 `left:activeFileIdLeft`/`right:activeFileIdRight` 一律跳过，与体积无关。**预热备胎**（PR#220）：libreSpares（{key, file}，file=null 是后台预 boot 的空白隐藏实例），onActiveOfficeFileChanged 里 maybeAdoptLibreSpare（须在 touchLibreLru 之前，靠"不在 lru 记账"识别无实例）过继给池外首开文档，过继后按 'left:fileId' 常规记账；补胎在过继 ready 后（scheduleLibreSpare，4s 延迟）。仅左窗格设备胎（webview 不能跨容器移动）；h5 无 checkbaDesktop 不建胎；常驻多一个空白实例内存（数百 MB）。
- **低内存引擎预算（dev-board#721）**：上述体积权重之外，宿主 `host.systemMemory.totalBytes` ≤ 8GiB 或缺失/无效时（Windows 为 < 12GiB，dev-board#2218）仅在没有常规文档引擎时预热首套空白引擎，已有文档（包括尚未 mounted）或备胎已过继后不再补第二套空白；全部文档关闭后延迟 4 秒恢复首开预热，期间重开文档则取消补胎。常规驻留目标限制为 2 个引擎（单窗格 = 当前文档 + 最近后台文档；双窗格的活动文档优先占名额）；**Windows < 12GiB 限 1 个**（`windowsOneEngine()`，dev-board#2218：单窗格只留当前文档，切回别的文档先经 flushSave 保存再冷开，可编辑约 3–4 s、只读预览即时；双窗格两份活动文档各留一个）。macOS/Linux 不走 1 个引擎：8 GB Mac 实测第二个引擎不造成换页，每次切换冷开得不偿失（lead 2026-12-10）。已知 >8GiB（Windows ≥12GiB）设备保留原策略。读取的是 Electron 主进程传给 preload 的物理内存快照，不用浏览器 `navigator.deviceMemory` 的截断值。实例上限与体积预算任一超限即沿既有 `flushSave` 淘汰链处理；保存失败必须留住，保存期间重新激活/回到预算内也不淘汰。三方合并的 hidden 实例仍按需创建/释放，不属于后台预热。**不要恢复 Chromium 后台节流或 display:none**，会重新触发 #539 的冻结问题。测试：`frontend/tests/project-home/libre-pool-memory-policy.test.mjs`。

## 自动补全（#1225 语义判断；#1226 共享审校开关）

- 对外叫**「自动补全」**（en: Autocomplete；#755 之前叫「写作辅助」，代码里的 `attachWritingAssistance` / `.awd-writing-assistance` / `writingAssistance*` 等内部名一律不动）。面板内开关为「自动语义补全」与「输入时自动显示本地候选」（偏好键 `localAuto`，**默认关**，dev-board#1713 问题 81）。词库匹配默认只由 `Alt+/` 或 `Ctrl+Space` 手动调用；开启 `localAuto` 后，`committed()` 停顿 400ms（`LOCAL_SUGGEST_DELAY`）查本机词库，光标前连续文字 ≥2 字且是某条的前缀才弹，不发任何 rpc/AI 请求；IME 组字期间不弹；Esc 关掉后这一段不再弹，直到 `RUN_BREAK` 标点/空白或移动光标。与「自动语义补全」的计时器、45 秒间隔、两分钟静默互不影响；光标移动本身不触发自动弹出。
- **词库与详细设置入口在 Writer 自建工具栏**（#755）：画布右下角那颗常驻按钮 `.awd-wa-toggle` 已撤掉（连同它的 CSS），`EditorToolbar.vue` 右侧常驻区里「自动补全」与「有据续写」由一条 `etb-sep` 起头并排成写作一组（两颗都不可用时那条分隔线也不画）。消息对与 #748 同款、宿主不本地乐观翻按下态：客体 → 宿主 `writing-assistance-state {available, open}`（`available = session && writable`；`open` 只算设置面板这一族 `mode ∈ {settings, manage}`——打字候选、右键查询卡片、资料卡都不点亮那颗按钮），宿主 → 客体 `writing-assistance-panel {open}`。`LibreOfficeEditor.initWritingAssistance()` 换文档时先把 `writingAssistanceAvailable/Open` 复位，等客体重新上报。面板关着时客体根节点整块 `hidden`（画布上不留一个像素、也截不到点击），根节点另挂 `data-available="true|false"` 作为「这份客体的写作会话已就绪」的 DOM 标记——`tests/desktop-e2e/writing.mjs` 认 webview 靠它（原先靠那颗按钮的 `hidden`）。
- 右键查询（机构/法规/案例）**不受自动语义补全开关影响**，默认开、点了才联网；设置面板底部用一行灰字说明这件事（`LABELS.contextHint`），不在那里再给一个开关。
- `zetaOfficeCompletion.js` 是客体 DOM 菜单，`writingAssistanceHost.js` 是项目/用户词库与 API 宿主；`editor-main.js` / IME overlay 只提供接线。Writer 就绪且可写时启用，换文档、重载、卸载销毁 session；中文组合输入优先，方向键/Tab 只在候选展开时接管，Enter 保留换段。
- 本地候选覆盖机构、人名、法规、条款、案例/案号、常用词及表述。`completionLexicon.js` 负责确定性提取和前缀匹配；打开文档仅采集有界实体到项目词库，个人词库只从本人输入/采用学习，低频词与表述不立即出候选。用户级开关同步当前各文档，可删除/清空学习项。
- 文档候选按同一 revision 分页读取（最多 1,000 段/200,000 字/500 候选），首次读取与显式刷新才扫描；首次读取被编辑打断时，等待 1.2 秒停笔后重试，成功后不随每次按键重扫；机构、人名、法规、表述按类别保留名额。完整法规名称用于展示，裸法规/条款前缀使用匹配的补入形式；不得补出半个书名号。持股叙述的人名、机构前的“股东名册中”等已覆盖回归。**分页正文读取必须带 `__agent: true`**（`writingAssistanceHost.seedDocument`，dev-board#725）：它是「要最终文本」的唯一表达（经 worker 的 `runAgentCommandInMarginView`，无修订文档上是零开销）；内联「全部修订」是产品默认视图，不带这个标记读回来的正文混着被删的旧字，抽出来的词库是错的。**这里原先是「`set_revision_view` 探一下，`mode === 'all'` 就直接 return」**——默认从页边改成内联之后，等于在每个用户都在的视图里把文档词库整个关掉了（`test:writing-caret` 因此在 master 上一直红）。别再按显示方式给采集设闸；单测 `tests/completion/host.test.mjs` 的「the inline all-markup default still seeds document vocabulary」钉住这条。
- 自动语义补全复用 `semanticWritingHost` → `/writing/suggestions` 的 `mode=autocomplete` ；生成使用当前默认主模型（ai.defaultModel），两路独立审读使用专用模型，有额度消耗；词库手动匹配仍仅内存。选中正文右键明确查询才走 `/completion/lookup`；资料由 `completionDetails.js` 转成带来源的预览，点击插入才修改正文。
- 右键「二选一」由 worker 裁决（dev-board#601）：`installContextMenuInterceptor` 在每次换 controller 时注册 `XContextMenuInterceptor`，`hostHandlesContextMenu()` 为真（宿主可写、Writer、选区 1–160 字、行内「全部修订」视图下选区不碰删除修订）时返回 CANCELLED，原生菜单根本不弹；宿主右键走 `get_context_menu_context`（同一谓词，再经 FINAL_TEXT 视图取终稿文字），只在谓词成立时出 HTML 菜单。开关由 `set_host_context_menu` 随 writable 变化下发。**地雷：别再用合成 Escape 去关已弹出的 Qt 菜单**——关掉后 Qt 残留弹窗状态，下一次右键按下会移动光标、丢选区（真机复现：第二次打开即丢）；不带 Escape 时下一次按下又会点中残留菜单的「插入批注」。回归 `tests/lowa-e2e/context-menu.mjs`（真实按住/松开，像素判定两种菜单只出其一，`npm run test:lowa-context-menu`）；`writing-ui.mjs` 另以 `__writingNativeEscapes === 0` 守着「一条合成 Escape 都不许发」——#819 只改了实现没改这条用例，它在 master 上按旧契约断言 1，红了一段时间。
- UNO 三动作 `get_completion_context` / `accept_completion` / `insert_completion_content` 以不透明 token 校验模型、光标/选区两端及上下文；补全只追加后缀，表格/纯文本原样插入，整组一次撤销。`insert_completion_content` 默认在选区/光标所在段落之后另起一段（表格单独占一个空段），不拆断原句；`mode:'replace-selection'` 在同一撤销组内真替换选区（修订开着走最小差异修订）（教程反馈 107/43）。真实修改使 token 失效，只读导出期间保留 snapshot（含恢复 modified 标志），不能因自动保存误拒插入，也不能放宽位置校验。行内“全部修订”视图经 `FINAL_TEXT_ACTIONS` 临时以最终文本语义取值和落字，再恢复原视图。
- **语义写作的两条独立原语**（dev-board#709）：`capture_writing_context({radius?, composing?})` 返回顶层 `token/revision/before/after/paragraph/selectedText/hasSelection/writable`；`revision` 为数值，选区不超过 2000 UTF-16 单位时也可预览（`available:true`）。`accept_writing_suggestion({token,text,expectedSelection?,revision?,composing?})` 的 `text` 是已经去掉前文的**插入后缀**，有选区时则是该选区的完整替换内容；非空选区必须传逐字相同的 `expectedSelection`。不接受跨位置替换、Markdown 转换或超过 2000 UTF-16 单位的内容，允许换行并落成真实段落。接受在同一条同步 worker 命令里检查 model、全局 revision、游标两端、原文与选区；单次采用合为一次撤销，失败回滚复用 `completionEdit`。两动作加入 `FINAL_TEXT_ACTIONS`，在行内全部修订态下临时按最终文本执行后恢复视图。成功回 `inserted/replaced/operation/revision`；`operation` 为 `insert-suffix` 或 `replace-selection`。
- **语义快照与即时词条快照分开**：`writingSnapshot` 保留生成请求的上下文，普通 `get_completion_context` 刷新不会覆盖它；全局 revision 仍使其他段落的修改也令它过期，只有只读导出保留。`readonly`（含比较只读模型）、`stale`、`selection-mismatch`、`invalid-suggestion` 等错误不得降级为不校验的普通插入。worker 无法观察 DOM 输入法状态，`composing:true` 仅是额外拒绝；guest 必须在真实 composition 期间阻止请求和采用，不能只依赖调用者参数。生成文本修订需要 AI 署名时沿用 `__agent:true`，不另造署名通道。
- **当前作用域必须来自真实光标**：`capture_writing_context` 另回 `paragraphIndex/sectionPath/sectionTitle/scopeKnown`。`writingSectionOf` 从 live range 定位正文段落，并识别 OutlineLevel 或普通文字“附件一／第X条”；附件命名空间在其内条款编号后仍保留，如 `附件一 / 第一条`。无标题但确认在正文时回 `正文`，无法定位的 story 拒绝为 `unknown-writing-scope`，跨章节选区拒绝为 `selection-crosses-writing-scope`；不能把未知作用域默认为文首。宿主正文读取必须带 `__agent:true`，与 capture 同用最终文本语义，避免删除修订混入事实；当前段落未完整进入所截正文范围时，不能声称该局部定义已解析。
- 自动建议以理解当前句意、准确自然接续且有直接依据为准，不要求新观点；允许复用材料措辞、重述和总结，仅光标接缝重复作机械拦截。最多一条4–100字单行后缀；后端另校验引用、事实状态、数字单位、义务新增及重复。自动生成沿用当前默认主模型及其思考配置；生成前固定三份模型实例，两个独立审读分别用Kimi K3（high）和Qwen3.8 Max（low），不随任务中途的设置变化换模型。两个审读接收相同before/candidate/after/assembledText和候选实际引用的facts，各自检查事实、语法和当前位置的自然接续；不互看结论，不引入未引用原始来源。candidate尚未插入，assembledText是假想拼接，均不能反过来当事实依据。审读协议为有界非空reason、facts=entailed、grammar=valid、continuation=appropriate、逐字一致reviewedCandidate及1–8条来自候选引用fact.quote的连续原文evidence；第一路另先对完整拼接作最小必要事实/语法修正并返回correctedText，必须逐字等于原before+candidate+after才可批准；必要修改前后文、字段缺失或空值也拒绝，修正版不会显示。第二路先查来源充分性再独立检查语法与接续，不把流畅当依据。两路都通过才显示，其他枚举、不确定、格式错误或引文不符均静默。事实要求来源支持完整句意，不凭常识补缺少前提；语法按真实完整拼接判断，不暗改before/after把句子读顺；自然省略和纯风格偏好不构成语法错误；接续不要求新观点。只有原候选可展示，生成器未经审读的解释不展示；没有第三模型裁决或改写后自动插入。上述协议只作结构与引用校验，不代表语义判断准确率保证。
- 自动生成4096、两路审读各8192输出tokens上限（包含供应商推理），共享30秒总时限；两路审读并行，任一否决即取消另一未完成请求（可能已产生用量）。前端轮询35秒，继续输入、关闭、超时等取消后晚到响应不得复活。全部实际调用按真实模型记限额与用量，缺失用量标partial_or_unreported；View.modelId为生成模型。平台/BYOK凭据、额度与显式provider路由沿用现有配置，禁止模型回退、连接重试或因错误换家重发，本地模型通道未支持时静默停止。手动续写仍走辅助模型。每路响应上限16000字符；自动生成使用单一JSON协议，普通工作报告使用自动专属通用profile，显式三文种续写契约不变。真实评测须分别报告单模型误批和联合结果，不把超时/取消冒充语义识别。
- 候选体验（dev-board#700–702）：候选专用样式/安全文本渲染在 `writingAssistancePresentation.js`，标题、列表、快捷键底栏分区，列表独立滚动；方向键与翻页只更新 active 行，重筛保留仍匹配的选中项并滚入视野。普通名称没有已有资料时接受后直接继续写，不弹空资料卡；显式右键查询仍保留。
- 普通文书自动来源保留短完整句，不能按12字门槛丢掉“报名信息通过问卷收集。”。general按原文连续片段合并尚未结束的段落到句终，保留条件、CRLF和起始段号；400字限制作用整组，超限整组跳过，不能只留下后果。光标处未完成尾句不作依据，但保留前面已完成文字；合并标题后仍逐行保留当事人主张的CLAIM身份，structured冲突/200条预算及三个专业文种原有范围规则不变。此处只防提取过程切断来源，不把句末标点当作事实核实。
- 自动触发需新增至少20个非空白字符，停笔1800ms；两次请求至少45秒，服务端每用户每小时最多30次，并抑制重复上下文。生成中、EMPTY和失败不弹加载或错误卡；Esc/关闭候选后暂停两分钟且当前会话不再重复同一建议。`Ctrl+Space` / `Alt+/` 手动词库允许单字前缀，关闭自动功能仍可用。调度值不是模型端到端延迟。
- IME接线：`reposition('commit')` 后由 `committed()` 使旧建议失效并安排停笔判断；其他移动、继续输入、组合输入、失焦、禁用、切换文档/后台标签均取消自动请求。真实 guest executor 在最终接受时再检查组合态，worker仍核验token/revision。窗口resize仅重排可见卡片。
- 共享入口：审校浮球 ▾ 菜单及右侧「AI审校」面板有独立「关闭/开启自动补全」和当前状态；AI审校 `ai`、收起 `hidden` 与补全 `enabled` 不耦合，边缘把手始终可恢复。`writingAssistanceHost.onState/setEnabled` 为偏好权威，沿用 `awd_writing_preferences_<userId>`；显式关闭值不迁移重开，保存失败恢复旧值并显示错误。relay `writing-assistance-preferences-state` 传状态；菜单 `inline-review-request:autocomplete` 同时核验审校与写作 session；ReviewPanel 下传独立 autocomplete prop。
- 自动上下文：capture半径200，真实paragraphIndex周边七段同revision读取，当前段必须完整、总量≤6000字；正文可纳入前文，章节/附件携带同次capture返回的真实scopeHeadings（原文与段号）和当前段，校验其顺序及与读取段落的一致性；不得由规范化sectionTitle伪造标题，范围未知静默。无选区、当前段光标后仅标点/空白才触发，后续段落不误作当前段剩余内容。项目材料仅复用用户显式选择，默认不扫描项目；semantic-context在材料勾选/取消或文种改变时立即同步并使旧自动候选失效。
- 自动与显式续写是独立状态链；显式工作优先，自动不能取消其RUNNING/READY任务，打开有据续写面板时不弹自动建议。自动接受沿用后端来源重验与worker原子插入，一次撤销；错误/空结果不退回自动词库。
- 自动取消依据后端原始状态，只对 RUNNING/READY 保存取消目标；EMPTY 准入回包可能有 ID 但尚未登记任务，不能仅凭 ID 请求取消（dev-board#1680）。迟到响应与轮询终态遵守同一规则；原始 READY 被显示校验过滤成 EMPTY 时，真实任务仍须取消。`semantic-host.test.mjs` 覆盖终态、编辑/切换/关闭、迟到响应和过滤候选。
- 回归：`npm run test:completion`（含 `tests/completion/autocomplete-toolbar.test.mjs` 宿主接线 + `controller.test.mjs` 里客体的开合/回报/命名三条）、`test:lowa-completion`、`test:writing-ui`、`test:automatic-writing-ui`、`test:writing-caret`、`test:lowa-link-preview`、`test:writing-desktop`；引擎测试包含移动/输入/重载拒旧 token、跨导出仍可插入、撤销/重做及资料表格。桌面用例从真实项目词库经中文输入/Tab 到自动保存后下载 DOCX 核对，夹具文件隔离在临时目录。
- 语义原语回归：先 `npm run build:zetaoffice`，再 `LOWA_ENGINE_DIR=<已准备的引擎目录> npm run test:semantic-writing`（真实引擎 `tests/lowa-e2e/semantic-writing.mjs`）；验证多段原样后缀、精确选区、一次撤销/重做、普通补全刷新、其他段落修改、换文档、自动保存、长度和控制字符、显式 composition 参数、比较只读模型。此专项不代表已经验证表格/脚注全部位置，也不替代 guest 的真实 IME 与菜单点击验收；菜单/Tab 接线仍跑 `test:writing-ui` 与 `test:completion`。需要并行运行引擎服务时设置不同 `LOWA_E2E_PORT`，不同时覆盖 `dist/zetaoffice`。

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

## 纯文本分流（dev-board#37，不进 LOWA）

- `txt/md/markdown` 走 `frontend/src/components/PlainTextEditor.vue`（CodeMirror 6），**不进 LOWA**。分流表 `fileOpenTabs.js` 的 `PLAIN_TEXT_TYPES`（模块顶部常量）+ `isPlainTextFile()`；判定在 `isEditorOpenableFile` 的 wpsFileId 兜底**之前**——上传文件都被合成了 wpsFileId，不先拦就会被兜底判成"可编辑"送进引擎。当前刻意只收这三种扩展名，别顺手加 json/js。
- 该组件是 **v-if 单实例**（每窗格至多一个，无保活池/LRU/备胎那一套）：切标签即销毁，未保存内容由 `beforeUnmount` 兜底落盘 + `closeFile` 的文本分支显式 `flushSave`。实例登记在 `_plainTextRefs`（`setPlainTextRef`，非响应式，对齐 `_libreRefs` 口径）。
- 存取走与 LOWA 相同的通用字节接口（GET /download、POST /upload multipart）——upload 成功后端 `signalChange` 自动接版本记录，无需额外接线。保存闸：下载失败或"fileSize>0 却空下载"即禁编辑（`_loadOk`，PR#194 同款事故的朴素版预防）。
- **版本退回/AI 直改后必须走 `reloadPlainTextInstances(fileId)`**（fileOpenTabs.js）：`onVersionReloadFiles` 与 `handleTextReloadFile`（SSE `text_reload_file`，AI text_* 工具后端直改后下发）都调用它，让正在显示的实例 `reloadFromBackend()` 就地重载并丢弃本地未保存态——不做的话画面不变、下次 autosave 把旧内容写回去。未激活的文本标签没有实例，下次挂载自然拉新内容。
- 真 `.md` 文件自此可编辑（编辑/预览切换在组件内，markdown-it 渲染）；`isMarkdownTab` 已收窄为只认 `tabType==='markdown'` 的 AI 虚拟产物标签。
- AI 侧对纯文本走后端直读直写（`text_write_file`/`text_find_replace`），不经编辑器桥——契约见 ai-doc-bridge.md。
- **计划审阅态（dev-board#1022，2026-09-29；对话侧入口与回喂契约见 ai-chat.md「计划审批卡」）**：
  - `PlainTextEditor` 多一个 `review` prop（`{conversationId, artifactId, baselineText}`，宿主「打开修订」时经 `tab.review` 传入）和两个事件 `review-submit {fileId,artifactId,message,displayText,conversationId,ack}` / `review-state {fileId,artifactId,hunks,comments,status}`。`loadReview(fileText)`：review 对象没用过（模块级 `consumedReviewProps` WeakSet，按对象身份）→ `POST .../review` 幂等开记录，基线用编辑器自己下载到的正文（watch 路径用当前编辑器正文），宿主传来的卡片正文 `review.baselineText` 只作拿不到正文时的兜底；否则 `GET .../review`，有 open 记录照样进审阅态（刷新、重开标签不丢审阅）。标签已开着时 `watch review` 就地进审阅态。
  - 审阅态 UI：顶部 `PlanReviewBar.vue`（「计划审阅 · N 处改动 · M 条批注」+ 放弃修改 / 按修订版推进），右栏 `PlanReviewComments.vue`（引用原文 → 评论，可删；只在编辑态显示，预览态不画标记）。REST 封装在 `services/fileReview.js`。
  - CM6 扩展装在一个 `Compartment`（`_reviewCompartment`）里，`applyReviewExtensions()` 按 `reviewActive` 重配，退出审阅即卸下。**两个文件**：`utils/planReviewSpecs.js`（纯函数：`buildDecorationSpecs` 算改动行 / 删除段 / 批注区间，一删一增配对成「改动」、`editedOriginals` 供悬停看原文）与 `utils/planReviewExtensions.js`（`createReviewExtensions({getBaseline,getComments,onAddComment,deletedLabel})` → 行装饰 `cm-review-edited`、删除段块级 widget `cm-review-deleted`「已删除 N 行」、批注 mark `cm-review-commented`、选区旁「+」tooltip `cm-review-add`；打字时装饰随改动平移，停笔 150ms 重算）。**纯函数与 CodeMirror 扩展分两个文件是为了 node:test 能 import**：@codemirror/* 在 node 里不可直接加载，specs 文件不许 import 任何 @codemirror 包。行级 diff 与批注重锚定在 `utils/lineDiff.js` / `utils/planReview.js`（`reanchorComment` 先在原行 ±20 行内找引用原文，再全文找）。
  - 四个令牌 `--awd-review-edited-bg` / `--awd-review-edited-bar` / `--awd-review-deleted-fg` / `--awd-review-comment-bg`：值定义在 `utils/appTheme.js` 的 `PLAN_REVIEW_TOKENS`（light / dark 两套），由 `planReviewExtensions.js` 的 `EditorView.baseTheme` 挂到编辑器根元素上。刻意不进 App.vue 全局令牌、也不进注入插件的 `THEME_TOKEN_NAMES`。光标所在改动行靠 `.cm-line.cm-activeLine.cm-review-edited` 抬特异性盖过 PlainTextEditor 主题里的 `.cm-activeLine` 底色；批注高亮浅色为 `#CFEBDD` 加 `2px solid var(--awd-accent)` 下划线。`lineDiff` 相同文本直接全零，先剪公共前后缀再判 400000 阈值。
  - 提交（先发后落库）= `flushSave` 落盘失败就不提交 → 用本地批注拼回喂消息（正文在落盘成功那一刻取）→ emit `review-submit` 并等宿主 `ack` → `ack(false)` 留在审阅态并提示 `submitNotSent`；`ack(true)` 才 `POST /submit` → `exitReviewMode('submitted')`。放弃 = 确认框（`uni.showModal`，被 `utils/dialog.js` 接管成 `AwdDialog`）→ 先清自动保存定时器并置 `_discarding`（`beforeUnmount` 兜底上传也看它）、等在途上传 → `POST /discard`（服务端写回基线）→ `reloadFromBackend()` → `exitReviewMode('discarded')`。
  - 真渲染走查 `frontend/tests/plan-review/walk-plan-review.mjs`：只从 REST 开的记录只有**新挂载**的编辑器会 GET 到，同 hash 的 `page.goto` 不重挂载，脚本先 `about:blank` 再进工作台。

## 启动链路（打开 docx → 可编辑）

激活文档 → 渲染 LibreOfficeEditor → getEditor() IPC（装隔离+起服务）→ 建 webview（persist:zetaoffice）+ 并行 prefetch 文档字节 → editor.html/editor-main.js 选传输 → bootZetaOffice（校验 crossOriginIsolated、fetch CJK 字体、fontconfig conf、加载 soffice.js、uno_main resolve worker port）→ office_thread.js boot（Desktop.create → 空白 swriter、RecordChanges=true、installModifyListener → ui_ready）→ executor 握手 ready → loadDocument：`load_document {bytes}` 写 MEMFS + loadComponentFromURL 重定位 xModel → ready → onLibreReady 注册 executor + syncLibreExecutor。

### 原生候选入口（dev-board#1472/#1474，默认关闭）

`desktop/main/native/` 是候选正式实现；`desktop/prototypes/workbench/` 的审阅与输入模块只转接同一实现，不能另修一份。`editor-session.js` 管理模型代次、权限、串行命令和审阅快照，Python helper 只访问按 URL 核验的当前模型；原生 worker 仍在 `desktop/prototypes/native-lok/worker.mm`。`frontend/src/composables/nativeOfficeSurface.js` 适配既有 executor transport，`nativeDocumentInput.js` 接 Chromium 预编辑和原生输入回执，导出字节仍交给 `LibreOfficeEditor` 保存。

只有 macOS、显式 `AWD_EDITOR_ENGINE=lok`、有效绝对配置路径、明确只读状态及已知不超过 64 MiB 的 `.docx` 才选原生。比对、三方合并、通用备胎和未知大小等请求在建模型前仍走 WASM；选中原生后失败不得重放写命令到另一引擎。 主进程经窗口参数同步下发原生 DOCX 大小资格，保活池不得把符合资格的文档过继给已绑定 WASM 的备胎；原生文档在前台时暂停额外 WASM 预热，其他格式和默认宿主继续原策略。未知身份按只读处理，授权变更必须核对当前模型代次与权限序号；撤权期间的旧预编辑不能在再次授权后补写。

原生选区通知仅合并同模型/视图/类型的相同值，避免 `get_selection` 回读再发通知形成队列循环；绘制失效仍处理。审阅完整列表明确返回 `truncated:false`，不能因超过默认 500 项误报不完整。当前冻结功能轮已通过实际中文保存、601 项审阅接受/撤销、重载和缩放，但并不代表全部 AI/右键/标尺交互等价。新增动作须做真实文档回读与撤销验证；可移植 Node/Python 测试通过不等于系统候选窗或正常负载通过。实测范围与未完成项见 `desktop/prototypes/EXPERIMENT.md`。

原生文档加载使用与工具栏同源的用户显示偏好，在 `trackingReady` 发布前应用并等待 worker 回执。后续 `set_view_options` 先实读 UNO 属性（含标尺三个属性），完全相同才返回 `unchanged:true`，宿主仍核对归属、权限、已绘制视口和坐标回执；不能用模型缓存推定无需设置。实际需要改变时，必须在队列外共享当前修订读取，再使用现有完整语义证明处理显示回调；匹配检查期间新启动的读取也须纳入，不能穿插在分批读取之间清掉它。已有完整快照直接复用，首次没有读取者时只等待 worker 回执，不为初始化另扫全篇。等待期间的真实输入、换文档、撤权和关闭仍拒绝旧请求。`ready`/无加载浮层并不等同工具栏 `viewPrefsReady`，后台正文读取也必须遵守这一边界；不要用界面等待或自动重试掩盖竞争。定点回归在 `desktop/tests/native-editor-session.test.js`。

修订气泡的定位和接受/拒绝使用捕获时的修订身份；若前序纯回读的显示证明尚未完成，先结清该证明，再验证原请求，不能重写版本号或重试旧目标。保存期间合并自动绘图，真实滚动/缩放仍绘图；返回字节前必须确认当前视口画面和原生坐标回执。必需绘图失败锁闭当前输入，换文档期间旧保存不能恢复旧输入、排旧帧或锁闭新文档。回归分别在 `native-editor-session.test.js` 与 `native-office-surface.test.js`。

## 画布配色（知识存档：深色化已否决回退，勿再启用）

- PR#243 曾做「深绿画布上浮纸页」并已随配色回退撤销（维护者否决深色）。**引擎画布保持默认浅色**。
- 应用配色（dev-board#273 已落地）：`set_app_theme` 命令（office_thread.js，非 AI 白名单，宿主经 lo-relay `set-theme` 消息触发）用 ConfigurationUpdateAccess 写 `/org.openoffice.Office.UI/ColorScheme` 的 AppBackground——深浅主题下纸外工作区分别 #101413/#DEE6E1（与宿主 `--awd-canvas` 同源，改一处必须同步 editor.html 的 CSS 与 office_thread 的常量）；DocColor（纸张）刻意不动，深色下纸仍是纸白。初值走 editor URL `?theme=` 参数（editor.html 头部内联脚本防白闪），ready 后 LibreOfficeEditor.pushTheme() 补发一次盖住保活池过继的旧参数。工具栏 chrome 精确配色 LO 24.2 无注册表口，须 QPalette 补丁重烧（未做）。**深色下仍是浅色的只剩 Qt 画的那几块**（dev-board#865，2026-09-23 mac dev Electron 实测：启动即深色与运行中切深色两条路，宿主工具栏与纸外工作区都正确变深）：右侧竖排图标栏（LO 侧栏的标签条）、画布竖向滚动条，以及用户点开「原生菜单」后的菜单栏/两排工具栏/标尺/状态栏——这些是 Qt5 for wasm（5.15，allotropia/qt5）的默认 Fusion 浅色调色板，UNO 配置改不到。**别走 `/org.openoffice.Office.Common/Misc/ApplicationAppearance`**：本引擎实测写 2（深色）读得回、但 Qt chrome 纹丝不动，反倒把**纸张**（自动配色方案的 DocColor）一起染成深色，正违反「纸永远是纸白」。要真正修只能在引擎里补 QPalette（qt5 5.15 没有 prefers-color-scheme 联动），属于重烧 r6 的活。
- **深色下 Excel 网格下方的空底、左上角全选格、滚动条交角/分割柄（PPT 只有交角，Word 没有）不用引擎补丁**（dev-board#2292）：它们是真子窗口，`getFrame().getComponentWindow().getWindows()` 能走到，窗口的 `StyleSettings.FaceColor` 等运行时可写，`setBackground` 管容器自己的空底。实现是 `office_thread.js` 的 `paintViewFrame()`，`set_app_theme` 与 `retarget` 各调一次（新文档的窗口是新建的）；切回浅色写回首次读到的引擎默认值。标尺、Calc 行列标题、滚动条本体的颜色是引擎里的常量，仍只能改 `lowa-build`。回归：`tests/lowa-e2e/dark-page.mjs`。
- **主题在 boot 时就进 worker**（dev-board#2363）：`set_app_theme` 要等 executor 就绪才发，引擎先用 LO 默认灰（184,184,184）画出第一个文档，打开 Word 时偶尔先闪一圈灰再变主题色。现在 `editor-main.js` 把 `?theme=` 作为 `appTheme` 传给 `bootZetaOffice`，后者在 worker 启动脚本里写 `self.__awdAppTheme`，`bootDoc` 开第一个文档前先调一次 `EXEC.set_app_theme`（此时没有 ctrl，`paintViewFrame` 直接跳过，窗口配色等 `retarget` 与 ready 后那次补上）。ready 后的那次照旧发，管运行中切换与保活池过继。回归：`tests/lowa-e2e/boot-theme.mjs`（挡掉 ready 后的那次，只看 boot 那次；`BOOT_THEME_REVERT=1` 两种主题都转红）。

## zetajs 编组硬规则（office_thread.js，PR#107）

- UNO 服务构造器首参必须是 component context（Desktop.create(context) 等）；结构体用值对象 `new css.beans.PropertyValue({Name,Value})`。
- dispatch 的 args sequence 必须是**纯 Array**（不能 typed array）。
- sequence<byte> 有符号且只收 Array：load_document 字节要 `Array.from(new Int8Array(...))`；省略 `_default` 目标帧会让 zetajs 把字节序列当 context。
- export 走 XOutputStream.writeBytes 取回（Int8Array 视图）；**不能** storeToURL 到 MEMFS 再 FS.readFile（pthread 代理 ENOENT）。
- worker 内 `Module.zetajs` 才是 UNO 桥；主线程 resolve 的是 thread port。
- **typedef 成员的 struct**（BorderLine2.Color=util.Color 等）依赖 vendored zeta.js 里补的 TYPEDEF 解析分支（对齐上游语义）；升级 zeta.js 时确认该分支仍在，否则 TableBorder2 双向编组回退到 "bad type description"。
- **枚举型属性读回可能是裸 short**（ParaAdjust 实锤）：与 css.* 枚举成员比较必须走 `enumEq`/`unoEnumVal`（office_thread.js），恒等比较会"set 成功读回不等"。
- **short 型属性（VertOrient/OutlineLevel）set 必须传 `shortAny()`**（带类型 Any）：裸 number 编组成 long，严格 setter（>>= sal_Int16）拒绝且常被 try 吞掉。
- **表后定位不能用 `table.getAnchor().getEnd()`**——会落进 A1 单元格（后续内容写进表格里）；用 `cursorToParagraphAfterTable()`（按表名在正文枚举定位）。
- **往视图光标写字必须用 `vc.getText()`，不是 `xModel.getText()`**（dev-board#627，真机实证）：正文 XText 只接受属于自己的区间，光标在**表格单元格**（或页眉/脚注等别的 story）里时 `xModel.getText().insertString(vc,…)` 抛 `RuntimeException`——IME 提交（`insert_at_cursor`）、粘贴（`replace_selection`）、回车（`insert_paragraph`）整条静默失败，用户看到的就是「表格里打不进字」。与删除路径、修订显示方式都无关（不删直接打也一样失败），删除只是撞上它的场景：页边/气泡视图把删掉的字藏起来，单元格于是看着全空。`insertInlineStyled` 一直用 `vc.getText()`，所以带 markdown 标记的插入在单元格里反而是好的——新增写光标的原语照它的写法。**同族已修**：`anchorBookmark()` 也曾用 `xModel.getText().insertTextContent` 给任意 range 插锚点书签，单元格区间上同样抛 RuntimeException（异常被 `find_text_locations` 的 catch 吞掉 → `anchorId: null`），AI 的 `set_selection` / `replace_at_position` 于是在表格里一律回「anchor not found」；已改成 `range.getText().insertTextContent(...)`（`bookmark_selection` 本来就是这么写的，从未受影响）。**判据是「往谁的 range 写」**：`xModel.getText()` 用来枚举正文（`buildParaIndex` / `get_outline` / `applyHouseToDocument`）或当 `XTextRangeCompare` 比较基准（`paraKeyOf` / `headingChainOf`，跨 story 抛异常是已接受的 -1 语义）都是合法的；`removeTextContent` 本引擎实测容得下别的 story 的书签（`clear_anchors` 用正文 XText 照样摘得掉单元格锚点，`table-retype.mjs` 锚点组守着），只有**插入/写入**必须换成区间自己的 XText。
- **单元格里读选区别信 `vc.getString()`**（dev-board#2268，真机实证）：选区落在**一个表格单元格**里时，视图光标 `getString()` 回 `''`，控制器选区（`ctrl.getSelection()`，`selectionRange()`）才读得到选中的字。按 `vc.getString()` 判「有没有选区」的命令在单元格里会以为没选：AI `delete_selection` 回「nothing selected」，`replace_selection`/粘贴只插入不删选区。现在两者经 `cellTextSelection(vc)` 取单元格内的选区区间再删/改；正文与跨单元格选区仍走视图光标。新增按选区干活的命令照此写。回归：`tests/lowa-e2e/table-cell-hidden-deletions.mjs` 的 `clean-delete_selection`/`clean-replace_selection` 行。
- **选中多个单元格后打字/粘贴/删除照 Word 办**（dev-board#2298）：选区是一组单元格（`tableCellSelection()` 非空）时，`typeOverSelection`、`replace_selection`、`delete_selection` 先走 `editSelectedCells(text, title)`：在一个撤销组里派发引擎自己的 `.uno:Delete`（只清选中的格，修订开着时记成修订；合并/拆分格尚未实测），光标回到左上第一格再插入新字。一次 Cmd+Z 全部找回。回执的 `deletedText` 按行 `\t`/`\n` 拼各格**显示的**字（`shownString`，不含别人的隐藏删除）。同一 PR 里 `replace_selection` 的删+插在所有视图都包进一个撤销组（dev-board#2251，原先只有最终稿）。回归：`table-cell-hidden-deletions.mjs` 的 `grid-*` 行（2×3 表，四种视图，每行恰好一次撤销）。
- **Tab 在表格里是跳格，不是制表符**（#627 的次生问题）：覆盖层此前无条件 `insert_at_cursor('\t')`，在单元格里正因上一条抛异常而静默失败——「Tab 没反应」把它一直掩护着；`vc.getText()` 修完之后同一条分支会真把制表符插进单元格（修订态下还多记一条修订）。现在覆盖层只转发一条 `tab_key {shift}`（已入 `EDITOR_ACTIONS`，宿主发起非 AI 管线），**判定放在 worker**——光标属于哪个 story 只有引擎知道：`vc.getPropertyValue('Cell')` 非空就派发 `.uno:JumpToNextCell` / `.uno:JumpToPrevCell`（2026-09-14 真机实证，24.2.8-zhcn-r5 上两个槽都生效，A1→B1→A2 与反向逐格对得上，**不是哑弹**；末格 Tab 引擎自己新增一行，与 Writer 一致，白拿的），否则走原来的 `insertTextAtCursor(vc, '\t')`。正文里 Tab 与 Shift+Tab 都仍插制表符（改造前就是这样，别顺手把 Shift+Tab 改成别的）。补全菜单打开时 `onAssistanceKey` 先接管 Tab，这条在它之后。

## 自动保存（LibreOfficeEditor.vue）

**版本操作忙时的保存重试（dev-board#1472/#1474）**：上传仅在 HTTP 423 且响应同时为 `code:-1`、`reason:VERSION_BUSY`、`writeState:not_started` 时，视为本次正文尚未发布。保留 dirty、失败状态和手动「重试保存」入口，显示版本忙提示；只将本次保存 lease 结束为安全，不清除更早未知上传留下的检查点屏障。网络错误、5xx、其他 423 和进入发布后的异常仍属结果未知。提示按文件/项目/保存代次失效；不得据此自动重载或恢复快照。回归在 `libre-save-recovery.test.mjs`。

触发链：worker modified → 节流 → onDocModified 置 dirty → scheduleAutoSave（延迟 max(200, min(2500, 15000-脏龄))）→ autoSave：**命令在飞（_cmdBusy>0）或距上次命令<1.5s 且脏龄<60s 时让路 2s 重试**（防 export 冻结 Qt 事件循环，PR#182）→ saveDocument → export_document → 整文件 multipart POST /api/files/{id}/upload。失败保持 dirty、停掉防抖排程；安全的失败类别按退避自动重试（见「保存失败与关闭」B7 条），其余只用「重试保存」入口恢复；不能再定时堆积引擎导出。flushSave 在 tab 关闭（~:5051）与 LRU 淘汰前 await。

**本地服务恢复与保存（dev-board#1219）**：底栏 `BackendHealthStatus.vue` 消费 `host.backend.getHealth/onHealthChanged` 的真实快照；无API的旧壳不显示，failed且owned才允许通过既有restart手动恢复。非本壳的 `external-backend` 指引检查启动服务的应用；`startup-failed` 指引重开应用；只有健康端点明确404且wizard能识别旧服务时才用 `external-health-unverified`（degraded），提示旧版服务无法检查健康，不能显示正常或接管重启。订阅先于初始读取，事件到达后迟到的getHealth不能倒退状态，组件销毁即退订。服务健康不等于文稿已保存，恢复提示明确要求重试未保存文稿，绝不自动重载页面/编辑器。LOWA仅对 `uploadBytes` 的网络/超时/5xx标记本次上传失败，恢复后在既有保存失败行提示「服务已恢复，文稿尚未保存，请重试保存」；引擎导出、取消、404/409/权限错误不使用此提示。上传开始时捕获恢复序号，因此健康事件早于旧XHR失败也能识别；文件身份、重载/放弃换代、销毁均使旧提示失效。**恢复即自动补存（B7 起）**：服务由 degraded/restarting/failed 回到 healthy 且 `backendSaveRetryReady()` 成立时，`onBackendHealth` 调 `autoRetrySave()`。以前不敢补存，是因为结果不明的旧上传可能稍后落地、盖掉新稿；现在每笔上传带 `saveSession/saveSeq`，后端在内容锁内拒绝同一会话里更旧的序号（409 STALE_SAVE、不写盘），补存导出的又是当前文档、序号更大，所以旧稿迟到也不会覆盖它。健康检测本身仍不代表文稿已保存：补存走既有 `autoRetrySave` 闸门（放弃、检查点失效/待重载、重载中、装载失败、只能手动的失败类别都不补存），检查点屏障的 uncertain 记账也不因此清除；失败事件晚于恢复事件时没有新事件可等，由退避第一档（5s）补存。回归见 `tests/project-home/backend-health-status.test.mjs` 与 `libre-save-recovery.test.mjs`（健康事件排序、订阅清理、手动重启防重、失败来源、恢复先后及旧上下文失效）；Chrome注入快照仅验证UI接线，不等于真实后端崩溃恢复或真实LOWA落盘验收。

**保存的引擎快照边界（dev-board#1474）**：宿主排入 `export_document` 时，前一次 IME 写入可能还在 office 队列里。仅在排队时清 dirty 会把随后到达、实际已包含在导出中的 modified 误算成新输入，出现上传成功但关闭被阻止。`autoSave`/`flushSave` 给本次导出附递增 `saveSnapshotId`；worker 真正开始同步导出前按同一消息通道发 `save-snapshot`，宿主核对活动保存编号、文件/项目、保存上下文与检查点代次后只消费一次。导出之后的 modified 仍留脏；页面中继收到快照时重置 500 ms 修改节流，避免刚导出后的新输入被漏报。普通下载导出不确认自动保存；旧引擎无此消息时保留原有保守行为。失败/超时恢复 dirty，旧回调不能清掉新文档。回归：`lowa-unit/save-snapshot`、`project-home/libre-save-recovery`（真实正常负载复测另记，单测不替代落盘验收）。

**后端就地改了文件后重载活动实例**：`reloadFromBackend()`（版本退回 / 检查点恢复 / AI 直接改文件都该走它）。组件的 `watch file` **只认 null→文档**（备胎过继，PR#220），文档→文档换内容一概不触发，模板 key 也只含 `file.id`——改 `wpsFileId` 不会让正在显示的实例重新加载，必须显式调这个方法。它按序：取消 `_saveTimer` + 清 `dirty` → 等在途 `saving` 结束 → 清 `_bytesPromise`（预取的是旧字节）→ `loadDocument()` 就地 `load_document` 换文档 → 再清一次脏（retarget 里设 `RecordChanges` 会触发一次 modified）。失败则置 `docLoadFailed`（画布上还是旧内容，保存闸必须落下）。`loadDocument()` 返回 `true`=真换了文档、`false`=后端 0 字节（新建文件，保留空白 boot 文档）。宿主侧入口 `librePool.js` 的 `reloadActiveLibreInstances(fileId)`（只刷 `activeFileId` 命中**且 `inst.file.id` 相符**的实例——空白备胎不注册 `_libreRefs`，这条是硬判据）。**不能用 `closeFile`/淘汰活动实例代替**——那会 `flushSave` 把旧字节写回。

**重载之后必须把 LO 原生 chrome 再藏一次**（v0.44.1 真机反馈 B5）：`load_document` 会把藏好的菜单栏 / 工具栏 / 状态栏 / 标尺**重新拉出来**（同一条实证见下方「三方合并的引擎原语」里 `hideNativeChrome` 那段），而藏它的唯一地方是 `EditorToolbar.bootstrap()` 末尾的 `applyChrome(true)`，那条只挂在 `watch executor`（immediate）上——**就地重载换的是同一个 executor 手里的文档，executor 没变、bootstrap 不会再跑**。表现：在稿上编辑 → 「回到主线工作」触发自动重载，编辑区顶上冒出整条「文件 编辑 视图 插入 …」和标尺，关掉标签重开才恢复。修法是 `reloadFromBackend()` 成功换完文档后调 `$refs.toolbar.reapplyChrome()`（落的是**当前**开关状态，不是一律藏起来——设置里留着把 LO chrome 放出来的逃生开关，律师自己开的那一套不该被一次重载摁回去）；取不到工具栏（非 Writer / boot 期间）就什么都不做，且整段 try 住——藏不成顶多多一条菜单栏，绝不能让它把重载本身弄失败。**今后任何新的「换文档但不换 executor」的路径都要补这一刀。** 护栏 `frontend/tests/version-history/reloadChrome.test.mjs`（含「必须排在 load_document 之后」的顺序断言）；真引擎那一半（`load_document` 之后 `isVisible` 读回 true）仍只有真机/lowa-e2e 能验。

**非活动实例的重载靠「卸载 + 下次激活重挂载」，而卸载必须清两个注册表**：入口是 `librePool.unloadInactiveLibreInstances(fileId)`——`libreLruKeys`（常规池）与 `libreSpares`（过继备胎）**都要清**。只摘 LRU 键的话过继备胎那个实例压根不卸载（`leftLibreFiles` 会把「有备胎顶着」的文件整个排除掉），端着的还是改前的字节；而左窗格首开的那份文档一定是过继来的备胎。详情与真机表现见 version-control.md 已知地雷 #56。

**重载撞上引擎仍在 boot**（含只读预览接力期）：`reloadFromBackend()` 不能只是跳过——预取的旧字节还排在 `finishDocLoad` 后面，装进来再 autosave 就把退回撤销了。此时置 `_reloadPending` 并返回 `true`（延后而非失败），`finishDocLoad` 发完 `ready` 立刻补一次真重载。只读预览体本身无害（无任何保存路径），有害的是它背后那份陈字节。

守卫（防空文档覆盖，PR#194）：`docLoadFailed` 闸——load 失败或"元数据非空却下载 0 字节"（fileSize>0 而 bytes 空）时置位，此后 onDocModified 与 saveDocument 一律拒绝；fileSize==0 才当新建空白。**该编辑器存/取走整文件 XHR，不含分片上传**。

## 长命令的分批 / 进度 / 取消与段落索引（dev-board#108，PR 见 perf/worker-batching-big-doc）

- **office 线程是单事件循环**，一条 20s 的命令会把自动保存的 export、IME 的 ui_command 全排队。`find_replace`（全部替换走引擎原生 `replaceAll` 一次完成；只替首处 / 纯插入型回退到逐命中路径，命中 > 50 时按 30 一批）与 `apply_house_style`（500 个顶层元素一批）现在是 **async 原语**：批间 `batchBreak()` 发 `progress`、`await` 一个宏任务、查 cancel、重设修订作者（批间别的命令可能把作者切成用户名）。`execCommand` 对返回 Promise 的原语等它结束再 post result，同步原语路径不变。新增分批原语照 `batchBreak(p, done, total)` 的口径写，**批间允许别的命令插进来**（含写命令），别在批间持有跨批失效的 UNO 对象假设。
- **进度链路**：worker `post('progress', {reqId, done, total})` → `libreofficeExecutorClient` `cmd:'progress'`（按 pending reqId 回调 `callOpts.onProgress`，也给全局 `opts.onProgress(reqId, p)`）→ `serveExecutor` 转成 relay `type:'progress'`（reqId 换成宿主那一侧的）→ `createRelayExecutor({onProgress})` → `LibreOfficeEditor.vue` `$emit('command-progress', {reqId, done, total})`。`apply_house_style` 的 `total` = 正文段数（走 paraIndex）+ 表数，`done` 是已处理顶层元素数；取消时批间那帧已报过同一个 done，结束不再补帧。宿主侧 `project-overview.vue` `onEditorCommandProgress` 用 toast 显示「处理中 x/y」（AI 过程卡没有工具内进度位，先降级）。
- **取消**：宿主 `executeCommand('cancel', {reqId})`，reqId 取自 progress；`serveExecutor` 用 inflight 表把宿主 reqId 换成 worker reqId。协作式：只置位 `CANCELLED[reqId]`，命令在下一个批间检查点停下，返回 `{success:true, cancelled:true, done}`（`apply_house_style` 同时 `truncated:true`；正常完成永远带 `truncated:false`）。
- **分级超时三处同表**（改一处同步另两处）：`libreofficeExecutorClient.js` / `zetaOfficeRelay.js` 的 `ACTION_BUDGET_MS`（load/export 180s；find_replace / apply_house_style / apply_style_profile / resolve_all_revisions / resolve_revisions / insert_table 120s）与后端 `EditorBridgeService.ACTION_TIMEOUT_SECONDS`（默认 30s）。
- **原生列表编号读取**（dev-board#1176）：`get_document_text` 的每段、`get_paragraph`、`get_review_context` 共用 `paragraphNumberingOf`，新增 `numbering={available,label,listId,level,hasLabel}`。分别读 UNO `ListLabelString` / `ListId` / `NumberingLevel` / `NumberingIsNumber`，不遍历 `NumberingRules`。四项成功且类型有效才 `available:true`；失败是 `available:false` + 其余全 `null`，不能当作无列表。`level` 为 0 基；`hasLabel` 只表示有标签，不表示数字型。r5 实测：普通段 `label/listId` 均空、`level:0,hasLabel:false`；数字列表 `label:"1."` 且 `listId` 非空；bullet 的 `label` **为空**但 `listId` 非空且 `hasLabel:true`。显示标签始终与 `text` 分开，不拼进正文，不改变段号、UTF-16 偏移或编辑锚点；列表 ID 只用于当前快照内分组，不是跨重载稳定 ID。单测 `node --test tests/lowa-unit/paragraph-numbering.test.mjs`；真引擎 `node tests/lowa-e2e/paragraph-numbering.mjs`（可用 `LOWA_ENGINE_DIR` / `LOWA_FONT_DIR` 指向外置资产），仅用合成文档核验三个接口、正文双序号、bullet、光标/撤销/dirty 状态与 DOCX 重开。
- **段落索引缓存** `paraIndex`（`buildParaIndex` 一次枚举存每段 XTextRange）：`get_document_text` / `get_paragraph` / `modify_paragraph` / `select_paragraph` / `eachParagraph` 全走它，150 页二次读从 2s 降到毫秒级。失效：modified 监听器（主闸）、`verifySnapshot()`、undo/redo、索引绑定 `xModel` 引用（换文档自然重建）。`withParaIndex(fn)` 里 **fn 只许读**——段落对象失效抛异常时会重建再调一次；写原语先 `paraAt(idx)` 拿段落再在外面改。
- **地雷（dev-board#2126）**：稿子里有整段（连段落标记）修订删除时，AI 最终文本守卫（`runAgentCommandInMarginView`）切隐藏修订再切回、故意不 `refresh()`，之后那一段的段落对象读出来是空串，**重新枚举拿到的也是同一个坏对象**（不只是暂存索引的问题）。守卫在这种稿子上记 `inlineReflowOwed`，下一次在内联视图 `buildParaIndex` 前重排一次（不动视口）；没人读内联就不排。别把重排挪回守卫里——那是 35/180ms 节拍的常态路径。回归 `npm run test:lowa-agent-read-inline`、`npm run test:lowa-word-review`（两者都在 CI 真引擎任务里）。
- **大文档基线组** `npm run test:lowa-big`（`tests/lowa-e2e/big-doc.mjs`，夹具 `fixtures/gen-big-doc.py` 生成到 `$TMPDIR`）：150 页 / 30 表 / 20 图，六项硬阈三次中位数；改 worker 的全文路径后必跑，数字表在 `tests/lowa-e2e/README.md`。
- **排版广播不等于编辑（dev-board#2131）**：Writer 在空闲排版（跳转后排远处页面、窗口改尺寸）时也广播 `modified`，正文没变、`isModified()` 仍是 false。原监听器只在「没有命令在途」时按正文比对保留索引，读命令在途（`get_review_layout` 等）或还没建索引时一律作废 → `reviewRevision` 无故前进 → 修订面板接受/拒绝、行内补全报「文档已变化」，CI 的 word-review 也因此随机红（6 vs 4）。现在：在途全是 `READ_ONLY_ACTIONS` 白名单里的读命令（或没有命令）时，未修改即保留，已修改再比对正文；写命令/名单外命令在途照旧立即作废；导出与视图切换先返回。`INFLIGHT[reqId]` 存命令名。加白名单前确认该命令不写模型。回归：`word-review.mjs` 改窗口尺寸的排版广播断言（主干 worker 上 8≠6）。注意 open-not-dirty / big-doc / edit-after-save / sheet-image / run.mjs 按 `if (modifiedNow) post('modified');` 这一行打桩计数，改这行要同步改它们。
- **写入慢的真根因是 JS 实现的 XModifyListener**（2026-08-22 探针实证）：只要装着它，引擎每条文档写入（一条 `setPropertyValue` / `setString`）都回调进 JS 一次，一次约 35ms，与回调体做什么无关（空函数体同样 35ms）；摘掉后同一条写入 0.1ms，读操作（getString/getPropertyValue）本来就只要 0.06ms。与 RecordChanges 开关、`lockControllers`、undo 都无关。所以 **批量写命令必须包在 `lockModel()/unlockModel()` 里**——它除了锁控制器还会 `suspendModifyListener()`（摘下监听器，结束装回并补发一次 `modified`）。**两者都是深度计数**：`batchBreak` 取消返回前已解过一次锁，调用方的 `finally { unlockModel() }` 再解一次不会让 `removeActionLock/unlockControllers` 下溢（下溢会让 `hasControllersLocked()` 余生恒 true，PR#554 复核抓到）。`cancel` 只对 `INFLIGHT` 里的 reqId 置位，已结束的返回 `stale:true` 不留 `CANCELLED` 痕迹；lowa-e2e 组 28 断言取消后锁平衡、文档可编辑、`modified` 仍触发；`resolve_all_revisions` 只摘监听器不锁控制器（派发走视图）。`applyHouseChar/applyHousePara` 同时改成 `setPropertyValues` 批写，对象不支持或被拒时自动退回逐个写。
- **find_replace 全部替换走原生 `XReplaceable.replaceAll`**（`nativeTrackedReplaceAll`）：150 命中 0.16s（逐命中 15-20s），RecordChanges 开着时同样每命中一条删除+一条插入修订。为保住 PR#188 的字符级颗粒度，先掐掉 findText/replaceText 的公共前后缀，用正则 `(?<=前缀)中段(?=后缀)` 只替差异中段（替换串里 `\ & $` 要转义，`replaceEscape`）。**引擎不接受零宽匹配**：纯插入型（验收后→验收合格后）回退逐命中路径，进度/取消只在该路径出现。

## LO chrome 的取舍（自建工具栏路线，spike 已验证）

维护者定调：**最终形态是自建工具栏**，LO 自己的 menubar/toolbar 退场（菜单栏末端那个 × 会把 webview 里的文档关掉）。分期方案见 `docs/superpowers/specs/2026-08-14-editor-chrome-self-built-toolbar.md`。

- 入口：`ctrl.getFrame().getPropertyValue('LayoutManager')`；元素 URL 形如 `private:resource/menubar/menubar`、`private:resource/toolbar/standardbar`、`private:resource/toolbar/textobjectbar`、`private:resource/statusbar/statusbar`，外加 11 条 `singlemode-*` 上下文工具栏（选中表格/图片时自动冒出，逐项关必须连它们一起关）。全集在 `office_thread.js` 的 `CHROME_URLS`。
- **`hideElement()` 的返回值恒为 false，不代表失败**——必须用 `isElementVisible()` 复核。
- **真正会随上下文冒出来的是 `*objectbar` 那一族，不是 `singlemode-*`（v0.44.1 真机走查 D2，2026-09-15 真机 r5 实证）**：boot 时 `getElements()` 里 11 条 `singlemode-*` 早已创建且不可见（所以 `hideElement` 对它们有效，e2e 一直绿），而光标一进表格单元格，引擎当场创建并显示 `private:resource/toolbar/tableobjectbar`——这个名字过去根本不在 `CHROME_URLS` 里，谁都没藏过它；「定位」类跳转拉起同族的 `navigationobjectbar`（箭头 + 对象类型列表那条）。现在 `CHROME_URLS.toolbars` 收了 12 条经典上下文工具栏（tableobjectbar / navigationobjectbar / graphicobjectbar / frameobjectbar / oleobjectbar / drawingobjectbar / drawtextobjectbar / bezierobjectbar / numobjectbar / previewobjectbar / fullscreenbar / changes）。
- **`hideElement()` 对一条「还没创建」的元素不留痕**（同上实证）：预先 `hideElement('…/tableobjectbar')` 之后光标第一次进表格，`isElementVisible` 照样回 true。所以 `set_chrome` 的藏那一侧现在是 **`createElement` 再 `hideElement`**——先把元素造出来再藏，引擎就记住了「这条是藏着的」，之后进出表格都不再冒出来（13 条一起 create+hide 实测 115ms，只在开关时跑一次）。同轮否掉的两条路：往 `/org.openoffice.Office.UI.WriterWindowState/UIElements/States` 写 `Visible=false` + `ContextSensitive=false`（写得进、读得回，**不生效**）；`XLayoutManagerListener` 装得上但收不到 `UIELEMENT_VISIBLE` 事件。
- **原生菜单模式（逃生开关）的两处裁剪（BUG-33，v0.49.0 真机 C4 观察 3/8）**：①`CHROME_NEVER_SHOWN`（目前只有 `fullscreenbar`）在 `set_chrome` 的显示侧也按「藏」处理——顶层窗口被 `ensureFullScreen()` 钉成全屏，那条只有一个「全屏」按钮的浮条压在样式框上，点它会把画布退回带标题栏的小窗；②`NATIVE_MENU_BLOCKED`（`.uno:Quit` / `.uno:OpenRemote` / `.uno:WebHtml`，即「退出 ZetaOffice」「打开远程文档」「在浏览器中预览」）两道闸：放出菜单栏时 `pruneNativeMenu(lm)` 改本 frame 菜单栏元素的 `getSettings(true)`/`setSettings`（递归删条目 + 收拾悬空分隔线，结果回在 `applied.menuPruned`），派发层 `installReviewCommentInterceptor` 对这三条 `queryDispatch` 回 null（Ctrl+Q 失效，菜单没裁掉时也只是灰掉）。单测 `frontend/tests/lowa-unit/nativeMenuPrune.test.mjs` 用假 LayoutManager/假菜单容器跑真实现；**真引擎上 XUIElementSettings 改菜单是否生效尚未实测**（`applied.menuPruned` 为 0 即说明没接上，派发层那道闸仍在）。
- 宿主侧的可重入入口是 `EditorToolbar.vue` 的 **`reapplyChrome()`**（按当前开关状态重跑 `applyChrome` → `set_chrome`，没接执行器就不做）：`load_document` 会把藏好的 chrome 重新拉出来，换文档 / 重载之后调它一次即可，上下文工具栏走同一条路，不需要另外的上下文钩子。
- **恢复（逃生开关）必须复核 + 重试**：藏过全套（含 11 条 `singlemode-*`）之后，单纯 `showElement()` 有时恢复不出来（真机实证，e2e 组 26 锁住）。可靠顺序是 `showElement` → 不行就 `createElement` + `showElement` → 再不行就 `setVisible(true)` + `showElement`，每步都用 `isElementVisible` 复核。这是「体验不能退步」的兜底保证，不能靠一次调用碰运气。
- **标尺与特殊字符（dev-board#1235）**：工具栏「¶⌄」下拉可分别勾选段落标记、手动换行、空格、制表符，也可全部显示/隐藏。`set_view_options` 与 `get_ui_state().view` 的 `paragraphMarks/lineBreaks/spaces/tabs` 分别映射 `ShowParaBreaks/ShowBreaks/ShowSpaces/ShowTabstops`；`ShowNonprintingCharacters` 是总闸（AND），分类属性读回不受总闸影响。写分类及总闸须核验原生读回，不能把拒写当成功。沿用 `awd_editor_view_prefs`，旧总闸/标尺不变，缺少分类时默认全开；**总闸 `formattingMarks` 无存储时默认关**（¶ 默认隐藏，教程反馈 17，dev-board#1713），标尺默认开。工具栏实例共享串行偏好事务：执行时读最新存储、引擎确认后保存，再等其它已挂载文档同步完成，避免分屏并发互盖；失败恢复旧偏好并提示。只改变显示，不发 changed 或清理 modified；重载按偏好重应用，仍强制 `textBoundaries:false`。标尺与 chrome 解耦。回归：`lowa-unit/view-options.test.mjs`、`version-history/specialCharacters.test.mjs`；`lowa-e2e/special-characters.mjs` 为隔离真实引擎与生产工具栏组件测试（测试宿主提供 uni storage/tap 适配），完整 H5 构建另验，不能称为正式客户端实测。
- 隐藏 chrome 后编辑、`.uno:` 派发、格式原语、缩放全部照常；引擎自带对话框仍画在 canvas 上，不受影响。
- **工具栏输入提交（dev-board#1500）**：UniInput 的模型同步有100ms节流，回车用单一 `confirm` 通道并读 `event.detail.value`；点击应用时从对应真实输入框读取，不能把滞后的 v-model 当最新内容。程序调用无事件时必须保留传入模型值（快捷公式会先改模型再调用提交）。同一规则适用于共享查找和 PPT 形状文字、表格单元格与备注输入。Calc 异步提交完成时若用户已聚焦其他输入框，不再抢回编辑器焦点。回归 `tests/toolbar/input-submit.test.mjs`，真实 H5 输入与保存另验。
- **跨格式性能与状态刷新（dev-board#1499/#1500/#1502）**：按根 `CLAUDE.md` 的四格式联查规则验收。`EditorToolbar.refresh` 同一实例最多一个在途读取、一个合并的后续读取；写操作后的调用者必须等待请求之后发起的状态读取，不能复用旧在途结果。executor、docKind、bootstrap 或卸载变化会作废旧归属，旧状态与字体/样式清单不得覆盖新文档。Calc 名称列表用 `getElementNames` 一次读取，保留最多50张及旧接口失败回退；Impress 只复用本次命令的形状引用，命令之间不缓存，避免插入/删除/重排后读到旧列表。表格鸭子类型的 `Model`、页等值比较的 `Number` 均先用 `getPropertySetInfo().hasPropertyByName` 确认存在；对普通形状反复猜读 `Model`，即使捕获异常也会破坏 WASM 状态。保留新建表格 supportsService=false 但 Model 有效的兼容路径。回归 `tests/toolbar/ui-state-refresh.test.mjs` 与 `tests/lowa-unit/ui-state-enumeration.test.mjs`；实际打开、交互与保存另用真实引擎验证，调用数下降不等于冷开耗时同比下降。PDF 路径见 `utility-tools.md` 的文件预览条目。
- **P1 命令层原语**（宿主发起，非 AI 管线）：`get_ui_state`（工具栏激活态一次拿全，耗时随文种与文档规模变化）、`list_styles`（`name` 程序名 + `display` 显示名 + `inUse`）、`set_chrome`、`set_view_options`、`set_track_changes`（直接写 `RecordChanges`，比派发切换语义的 `.uno:TrackChanges` 可靠）。工具栏按钮统一走 `ui_command` 白名单，**不许改成任意 `.uno:` 透传**。
- **`.uno:Grow` / `.uno:Shrink` 在本引擎是哑弹**（派发不报错，CharHeight 纹丝不动）。字号步进走 `get_ui_state` 读当前值 + `format_selection {fontSize}`。参数名不对称是既有契约：读回叫 `sizePt`，写入叫 `fontSize`，别改。
- 撤销/重做可用性走 `xModel.getUndoManager()`（XUndoManagerSupplier 的**方法**）；`getPropertyValue('UndoManager')` 抛 UnknownPropertyException。
- `XSelectionChangeListener` 装得上、选区变化每次触发，但**纯光标移动基本不触发**——工具栏状态刷新必须是「事件 + 聚焦时轮询」混合。
- **工具栏横滚与左右对齐（dev-board#502/#543/#1443）**：主命令区保留 `.awd-hairline-scroll` 的 4px 细滑轨，不用 `show-scrollbar=false` 隐藏；原生 `bindHorizontalWheel` 负责纵向滚轮转横滚，不能改回 uni 模板的 `@wheel`。38px 工具栏内，`.etb-scroll-wrap` 取 `height:100%` 并以 `display:flex; align-items:center` 居中内部 `.etb-scroll`；后者 `height:calc(100% - 8px); margin-bottom:-4px` 为 26px 控件留出滑轨。外层 `.etb` 的居中只管 wrap，缺少 wrap 内部居中会使左侧比右侧高 6px。带边框的控件保持 `box-sizing:border-box`。布局回归见 `editor-toolbar-layout.test.mjs`，实际像素仍须在真实 H5 排版中测量。
- **工具栏弹层（样式/字体/字号/字色/高亮/段落格式等）必须 fixed 定位**（dev-board#245）：工具栏行是横向 scroll-view（竖向 overflow hidden），外面又套 pane/workbench 一串 `overflow:hidden`，绝对定位的菜单会被裁得只剩顶边、看起来就是「点了打不开」——从自建工具栏诞生（#356）起就裁死，任何 e2e 都没点过下拉所以一直漏网。现行实现：`toggleMenu`/`openInsert` 打开瞬间 `capturePopPos` 取触发器视口坐标，`popStyle(width)` 内联 `position:fixed` + z 900（弹窗遮罩 1000+ 之下、窗格与编辑器 webview 之上）；`popPos` 取不到时退回原 absolute（会被裁，属降级）。新增弹层照抄这套，别再放回文档流。desktop-e2e 有「还原病灶即转红」的回归步骤（真实鼠标点开 → hit-test 命中菜单 → 选「标题 1」引擎样式真变）。
- **Word 语义覆盖输入与光标处格式化**：
  - **输入覆盖选区（Word 覆盖语义）**：`office_thread.js` 的 `typeOverSelection(vc, replace, title, insert)`。IME 覆盖层手打输入、回车（`insert_paragraph {replaceSelection:true}`）和 Tab 均带 `replaceSelection: true`，在同一个撤销上下文中先删除被选中的文字（`vc.setString('')`，跨表格降级原生 `.uno:Delete`）再落字，单次 Cmd+Z 即可完全还原原选区。AI 工具面调用的 `insert_at_cursor` 保持不带该标记，维持「塌陷到选区末尾追加」的既有契约。
  - **空选区格式化（Word 语义）**：`format_selection` 支持 `atCursor: true`（自建工具栏在没有选区时传此参数，直接将字号/字体/粗斜体等属性作用于当前光标，后续敲入的新文字自动沿用该格式）。AI 管线调用时不带 `atCursor`，无选区时仍明确报错（`nothing selected — select first, then format`），防止模型产生误以为已格式化的幻觉。
- **快捷段落格式面板与 AI 一键格式**：`ParagraphFormatPanel.vue` + `utils/paragraphFormat.js`。工具栏「段落」按钮展开固定定位弹层，支持首行缩进、悬挂缩进、左右缩进（按光标处字号自动换算字符数）、段前段后磅数、对齐方式以及多种行距模式（单倍/1.5倍/双倍/多倍比例/固定值/最小值），并内置公文、正文、合同等一键预设。面板打通 AI 格式调整（通过 `awd:ai-prompt` 事件将指令注入对话界面，由模型调用 `doc_set_paragraph_format` 等工具执行）。
- **本机已安装系统字体支持**（`desktop/main/system-fonts.js`，`desktop/main/zetaoffice-server.js`，`SystemFontsPanel.vue`，`zetaOfficeBoot.js`）：
  - 仅桌面端支持；启动前按平台扫描系统与用户字体目录，sfnt name 表流式只读提取 family 名称，支持 TTF/OTF 及 TTC 字体合集。
  - 用户可勾选启用（本地持久化 `~/.aiworkdeck/editor-fonts.json`），提供预选公文/常用字体默认集（≤120MB，超过 200MB 警告），重启新打开文档生效。
  - 编辑器通过内部 HTTP 路由 `/sysfonts/enabled.json` 及 `/sysfonts/f/<id>`（安全白名单校验，未启用/非法 id 一律 404）将字体加载并注入 MEMFS。
  - `zetaOfficeBoot.js` 中的 `buildCjkAliasConf` 自动识别已启用的本机字体，跳过对应的 fontconfig 别名规则，避免将本机已有的真实字体（如仿宋_GB2312、宋体）用 `assign` 劫持到随包开源字体。
- **内置多语种字体与跨语种回退链（dev-board#1478）**：
  - `desktop/scripts/fetch-lowa-assets.js` 构建期除中文四类开源字体（`cjk.ttc` Noto Sans SC、`cjk-serif.otf` Noto Serif SC、`cjk-kai.ttf` 霞鹜文楷、`cjk-fangsong.ttf` 朱雀仿宋）外，一并拉取 OFL-1.1 多语种字体：`cjk-kr.otf`（Noto Sans KR）、`cjk-kr-serif.otf`（Noto Serif KR）、`cjk-thai.ttf`（Noto Sans Thai）、`cjk-thai-serif.ttf`（Noto Serif Thai）、`cjk-khmer.ttf`（Noto Sans Khmer）、`cjk-lao.ttf`（Noto Sans Lao）、`cjk-myanmar.ttf`（Noto Sans Myanmar）、`cjk-arabic.ttf`（Noto Sans Arabic）、`cjk-devanagari.ttf`（Noto Sans Devanagari）。文件名统一保留 `cjk-` 前缀以命中 `build-patch-assets.js` 的 `/^cjk[.-]/` 补丁排除规则。
  - 根因与修法：`NotoSansSC`/`NotoSerifSC`（SubsetOTF/SC）与朱雀仿宋均含 0 个韩文音节（Hangul），且 LOWA 原生包内西文字体（Liberation/Carlito/Caladea，已覆盖拉丁扩展的英/西/德/法/越/印尼语及俄语西里尔、希腊语）含 0 个泰语及东南亚 CTL 字形；而 `office_thread.js` 的 `setCharProp` 会同时将 `CharFontName`、`CharFontNameAsian`、`CharFontNameComplex` 设为所选字体，旧版 `buildCjkAliasConf` 的单目标 `mode="assign"` 会抹除字体回退链（如选仿宋输入韩文/泰文直接变方框）。现 `buildCjkAliasConf` 在每条 `assign` 规则中按同风格挂载多语种回退链（`[主目标, 同风格 CJK/KR, 霞鹜文楷, Thai/SEA/CTL...]`），补齐日、韩、泰及东南亚/CTL 常见文档字体别名（MS Gothic/Mincho、Yu Gothic/Mincho、Meiryo、Malgun Gothic、Batang、Dotum、Gulim、Nanum、TH Sarabun New/PSK、Angsana New、Cordia New、Leelawadee UI、Tahoma 等），并为内置西文字体与 `sans-serif`/`serif`/`monospace` 注入跨语种兜底。回归：`frontend/tests/lowa-unit/systemFontsAlias.test.mjs`、`frontend/tests/lowa-e2e/multilang-fonts.mjs`。
- **中文度量字体（dev-board#2231）**：随包 Noto 行高 1.44 em，而宋体/黑体是 1.0 em，没有真宋体的网页/Mac 上中文合同按 Word 默认文档网格会排成约两倍页数（22 vs 11）。`desktop/scripts/cjk-metric-fonts.js` 在构建期从钉住的源字体派生三个改名 OFL 字面：AWD Song Metric（← Noto Serif SC，1.0 em）、AWD Hei Metric（← Noto Sans SC，1.0 em）、AWD Sans Metric（← Noto Sans SC，1.32 em，对应微软雅黑）；只改 OS/2 win 与 hhea 纵向度量。它们作为附加字面与原 Noto 字体一起打进字体集合 `cjk-sans-faces.ttc` / `cjk-serif-faces.ttc`，共用字形表（比原文件只多几 KB，下载与每个标签页内存不变）；编辑器改载这两个集合（缺失时退回 cjk.ttc / cjk-serif.otf），原文件留给后端 LitigationPngService。输出 sha256 钉在 `METRIC_FONT_PINS`。这三个族名在 `list_fonts` 里隐藏（`HIDDEN_FONT_NAME`，与 bundled-fonts.js `HIDDEN_FONT_FAMILIES` 由单测对齐），用户和 AI 都选不到，存盘只写原字体名。`zetaOfficeBoot.js` 把宋体/SimSun/新宋体/NSimSun、黑体/SimHei/Heiti/STHeiti、微软雅黑/YaHei 先指到这三族，原 Noto 留作回退；未测量的名字（宋体-简/苹方/思源/日文/楷/仿宋）不变。授权护栏：name 表任何字段不得出现 SimSun/SimHei/YaHei/Noto 等源名，版权与 OFL 记录保留，OFL 文本与修改说明随字体发布。本地 `build:zetaoffice` 不含中文字体，跑中文 e2e 前先 `node desktop/scripts/fetch-lowa-assets.js --fonts-only`。
- **本引擎不支持尾注**：`insert_endnote` 设 `IsEndnote` 时抛 IllegalArgumentException（脚注正常）。工具栏刻意没有这一项；e2e 组 26 锁住「明确拒绝且给出可读原因」，将来引擎支持了那条会红，提醒把菜单项加回去。
- **`insert_footnote` 之后视图光标停在脚注区里**：紧接着的 `select_all`/`replace_selection` 会打在脚注上而不是正文。
- **`replace_selection` 处理不了跨表格的选区**：静默什么都不改。验证"还能编辑"要用 `insert_at_cursor`，别用 select_all + replace。
- **LO 对话框在本 WASM 构建上不可靠，不许挂进自建菜单**（真机审计）：`.uno:TableDialog`/`.uno:InsertSymbol`/`.uno:SpellDialog` 派发**完全没反应**；`SearchDialog`/`FontDialog`/`ParagraphDialog`/`InsertTable`/`HyperlinkDialog`/`PageStyleName`/`InsertGraphic`/`BulletsAndNumberingDialog`/`WordCountDialog` 弹得出来但**键盘关不掉**（把 IME 覆盖层 blur、焦点还给画布后按 Esc 同样无效——所以不是覆盖层抢焦点造成的）。需要对话框的功能一律自建 DOM 面板。今天 LO 菜单栏还露着，用户点开「查找和替换」就可能卡住；P4 隐藏 chrome 顺带消除这个坑。
- **查找导航不要用 `find_text_locations`**：它每个匹配插一个锚点书签，书签会跟着文档存进 docx（用户只是搜个词）。用 `find_navigate`（findFirst/findNext + `compareRegionStarts` 定位当前序号，只动视图光标）。

## 修订视图三态与对应 .uno: 命令（dev-board#368）

工具栏右侧「修订显示方式」下拉，纯显示切换——**不改一个字节的内容、不动 `RecordChanges`、不处置任何 redline**（e2e 组 32 用 redline 条数守着）。

| 态 | 文案（zh/en） | `ShowChanges`（只读判据） | `ShowChangesInMargin` | 对应 LO 命令 / 真正的写法 |
|---|---|---|---|---|
| `all` | 全部修订 / All markup | true | false | `.uno:ShowTrackedChanges` 开 = `RedlineDisplayType` 写 2 |
| `margin` | 简洁标记 / Simple markup | true | true | `.uno:ShowChangesInMargin` 开（LO 7.1+，tdf#34355）= ViewSettings 直写 |
| `final`（用户选的） | 最终稿 / Final | **true** | false | `.uno:ShowTrackedChanges` 关 = 只在**版面**隐藏（`setLayoutShowChanges(false)`），模型仍是 `all`（dev-board#2237，见下） |
| `final`（worker 内部：AI 取文、导出 PDF 终稿） | — | false | false | `RedlineDisplayType` 写 `shortAny(0)`，把删除的文字移出模型；只许临时用，用完切回 |

**用户的最终稿 = 版面隐藏，模型不动（dev-board#2237，2026-12-15）**
- 为什么：`RedlineDisplayType` NONE 与页边视图都把删除的文字**搬出正文节点**（`CopyToSection` / `MoveToSection`），之前记下的撤销步骤按旧位置回放，跨段删除、覆盖粘贴之后撤销会把正文弄乱（丢字、并段、字落到别的段）。`.uno:ShowTrackedChanges` 走 `SwRootFrame::SetHideRedlines`，只改排版，撤销位置始终有效。页边与批注框视图仍会搬字，留给第二部分（改引擎）。
- 两套读法：worker 内 `revisionViewState().mode` 读**模型**（用户在最终稿里时答 `'all'`）；对外（`set_revision_view`、`get_ui_state`）一律 `userRevisionViewState()`（答 `'final'`）。新代码问「用户现在看的是什么」用后者，问「正文里有没有被删的字」用前者。切换一律走 `applyUserRevisionView`，不要对用户视图直接 `applyRevisionView('final')`。
- **两种光标数字不一样（真引擎实测）**：版面隐藏时，**视图光标**（`vc.getString()`、`vc.goRight`、按键）只数看得见的字；**模型**区间与文本光标、`ctrl.getSelection().getByIndex(0).getString()` 连被删的字一起数。另外批注锚点在 `goRight` 里占 1 位、在 `getString()` 里没有。两边混用就会改错字（服[甲]务协议 → 采购协议）。要「看得见的文字」用 `shownString(range)` / `shownText(range)`（后者带回每段活文本的区间），不要自己按长度 `goRight`。`get_selection` 就这样读，不切模型（切一次约 60 ms）；`list_comments` 也不进下面的名单，它的位置要与修订同一套坐标。
- **最小修订在最终稿里按看得见的字算**（#2320 复核，真引擎红绿）：`applyMinimalRedline` 在版面隐藏且模型带删除时一律用 `shownText` 的活文本片段落每一处改动，不再用「前 N 个字拼得出看见的文字」判直走——合同价款为10[0]0 的前几个字正好也是 100，粘贴 108 落成 1080。每一处改动**先全部定好位再写**：落在字段里定不了位就一个字不写、交给调用方整段替换；写到一半失败直接抛错（不再报成功）。在 AI/查找的最终文本守卫里（模型已不含删除）照旧直走。
- **一条命令一步撤销**：`writeRangeTracked` 整体包在 `inUndoStep` 里（锚点替换、按序替换/删除、段落改写都是），逐命中的全部替换、`delete_text` 整条命令一个撤销上下文（分批时跨批保持，与模型锁同）。原来一次撤销只退最后一处（主线同样如此）。
- **最终稿 + 不留痕：只删看得见的字**（`untrackedFinal()`）：引擎的退格/删除/剪切/覆盖输入/粘贴删的是模型区间，别人隐藏的删除连带永久消失（主线同样丢）。选区走 `deleteShownOnly`（只删隐藏删除之间的片段，含可见的段落标记），按键在紧邻字符是隐藏文字时走 `deleteShownAtCaret`（删最近的可见字；隐藏文字与那个字之间隔着可见的段落标记或域时，删的是那个段落标记或整个域——`deleteStepPastHidden`，照 Word 合段/删域，**不能**交还引擎：版面隐藏时引擎的键删的正是旁边的隐藏文字，PR #2320 第二轮评审）。留痕时引擎自己会保住，不走这条。
- **单元格内拖选后打字**：视图光标在单元格里读 `''`，`typeOverSelection` 原来只插不删（变成 1001000，主线同样）；现在先 `cellTextSelection` 取控制器区间删掉再插，一步撤销。
- **模型区间的 `getString()` 仍带着被删的字**（连删掉的段落标记都读成换行）。凡是把正文文字交给宿主、剪贴板、查找结果或用来定位的宿主命令，必须进 `FINAL_VIEW_TEXT_ACTIONS`（按最终文本执行），否则用户会复制到看不见的字。
- **切换版面显示会把页面滚到光标处**（`EndAllAction` → `UpdateCursor(SCROLLWIN)`，没有 UNO 开关能挡住）。所以后台路径（自动保存、AI 读取）一律不许切它；用户自己切视图时滚到光标可以接受。
- **docx 导出**：版面隐藏时导出器往 `word/settings.xml` 写 `<w:revisionView w:insDel="0"/>`，Word 打开会看不到修订。worker 原样导出并回 `revisionsHiddenInSettings: true`，执行器客户端用 `showRevisionsInWord()`（`utils/docxAppProps.js`）从字节里去掉它；改不了时带 `showChanges: true` 重导一次。绕开执行器客户端直接拿 worker 字节的新路径必须自己处理这个标记。其它格式（odt、doc、rtf…）仍走 `withInlineMarkupForExport`。
- 接受/拒绝修订前先把修订显示出来再切回（`runRevisionResolution`），「最终稿里不处置看不见的删除」的拦截照旧。
- 回归：`npm run test:lowa-final-view-undo`（真引擎，撤销/重做逐步比对整篇 docx）、`npm run test:lowa-final-view-text-safety`（真引擎 38 行：金额、单元格（视图光标与鼠标两种选法）、脚注、字段、反向选区、连改三处、AI 编辑、不留痕，逐行核最终文本、全部拒绝、他人删除、一步撤销与重做；替换全部途中保存）、`tests/revision-view/final-view-layout.test.mjs`。

- 引擎支持实锤（2026-09-02 真机，24.2.8-zhcn-r4，e2e 组 32 用 `debug_revision_view_raw` 绕开原语直读复核）：页边显示读写都通；隐藏修订走 `RedlineDisplayType`。`revisionMarginSupported:false`（读不到 `ShowChangesInMargin`）时工具栏自动摘掉中间项退成两态。
- **`ShowChanges` 属性写不进去**（本引擎实证）：`setPropertyValue('ShowChanges', false)` **不抛异常也不生效**——静默空写。隐藏修订的唯一可用路线是 `RedlineDisplayType`（`com.sun.star.document.RedlineDisplayType`：0=NONE / 1=INSERTED / 2=INSERTED_AND_REMOVED），**且必须 `shortAny()` 带类型 Any**（裸 number 未验证）。e2e 组 32 锁住这条空写，引擎哪天修好了那条会红，提醒把实现简化回属性直写。
- **`RedlineDisplayType` 的读回值不能当判据**：写 NONE(0) 之后读回来是 INSERTED(1)（插入文字本来就得留在版面里，引擎自己归一）。判「现在到底显不显示」一律读 `ShowChanges`——它**读**是诚实的（rdt=2 → true，rdt=1 → false），只是不能写。
- **两个开关分属不同层**：`ShowChanges` 是**模型属性**（跟着文档走），`ShowChangesInMargin` 是**控制器的视图设置**（跟着控制器走）。所以 `bootDoc` 与 `load_document` 的 `retarget` 都必须调 `resetRevisionView()`——保活池里一个 worker 连开好几份文档，不复位就是「上一份设了最终稿、下一份打开修订痕迹默默不见」。lowa-e2e 的 `debug_fresh_document` 探针同样要跟着调它（原 `showDeletionsInMargin()` 已并入）。
- **产品默认现在是 `DEFAULT_REVISION_VIEW = 'all'`（内联全部修订，office_thread.js:2120），与 Word 一致**。曾经默认是 `'margin'`（页边），理由是 AI 文本读取契约：页边把删除的文字移出正文流，于是 `get_document_text` / `get_paragraph` 读到的正文就是「改后的样子」，`find_text_locations` / `replace_nth_match` 的 matchIndex **只数可见匹配**（dev-board#369 的用例明写了这条）。**那条契约一个字都没变，只是改由 `runAgentCommandInMarginView` 兜住**——AI 命令（`__agent`）与写作/审校的只读取文命令（`FINAL_TEXT_ACTIONS`）在内联视图下临时切成「最终文本语义」再切回来。所以：内联是**显示**默认，最终文本是**读取**语义，两者分离；写新的读取原语时要么进 `FINAL_TEXT_ACTIONS`、要么自己带 `__agent`，否则读到的正文会混进被删的旧字。
- **AI 命令另有守卫，让用户可以放心切内联**（`runAgentCommandInMarginView`，execCommand 里对带 `__agent` 的命令与 `FINAL_TEXT_ACTIONS` 生效）：当前视图是 `all` 时，执行前临时切到一种不含删除文字的态 + `refresh()`，执行完切回用户所选的态 + `refresh()`；页边态与最终稿态的正文本来就不含删除文字，直接放行零开销（默认路径因此没有任何额外成本）。豁免 `set_revision_view` / `export_document` / `load_document`（前者会打架，后两者自带包装）。非 Writer 一个属性都不碰。原语可能是 async（分批的 `find_replace` / `apply_house_style`），恢复必须等它 settle，同步抛异常也要还原。**还原病灶即转红**：摘掉守卫后，内联态下 `get_document_text` 读回 `甲方一、甲方二、甲方三。`（混着被删的字）、`find_text_locations` 数出 3 处而不是 2 处（e2e 组 32 的守卫段 3 条转红），装回即绿。
- **不要在非 Writer 模型上问 Writer 专属属性——哪怕包在 try/catch 里**（本轮踩到的最贵一条，七次全量 e2e 才定位）：`withInlineMarkupForExport` 早期版本对**每次**导出都先 `xModel.getPropertyValue('ShowChanges')`，在 Impress 模型上这一问会把引擎搞坏——**紧随其后的 pptx 重新打开要么超过 `load_document` 的 180s 预算超时，要么抛 emscripten 的 `operation does not support unaligned accesses`**（lowa-e2e 组 23，五跑五中；把默认换回页边照样中，说明与三态无关；父提交不问这个属性就全绿）。修法是函数头上 `if (!isWriterDoc()) return fn();`——一个属性都不碰。`get_ui_state` / `set_revision_view` / `retarget` 早就有这个守卫，唯独导出包装漏了。
- `.uno:ShowTrackedChanges` 只当兜底：它是**切换**语义，要设成确定状态就得先读再判；`applyShowChanges` 只在读得回 `ShowChanges` 时才敢退到派发，读不回就如实报失败——不许蒙着切。
- 原语 `set_revision_view {mode}`（已入 `EDITOR_ACTIONS`，宿主发起非 AI 管线）：不带 `mode` = 只读查询；返回的是**读回来的真实状态**（`mode/showChanges/showChangesInMargin/marginSupported`，另带 `requested` 与 `warnings`），不是把入参抄回去。`get_ui_state` 的 `view` 段同样带这三个字段——工具栏高亮读的就是它，不许本地记一份猜。
- 非 Writer 文档不给字段也不给控件（Calc/Impress 没有修订机制）；`set_revision_view` 对它们明确拒绝。
- **页外审阅区宽度 `AwdReviewSidebarWidth` 只有两处可以写**：用户经 `set_revision_view` 从别的模式切进 balloons（`applyRevisionView(mode, reserveGutter)` 预留 280）与宿主的 `set_review_balloons`（仅插入/无批注时释放为 0）。导出、修订处置、AI 读正文这些临时切视图再切回的路径**一律不写宽度**（临时视图本来就不改它），否则每次自动保存都把宿主已释放的空栏重新撑开：整页重排、横向跳两次。单测 `tests/revision-view/review-gutter-restore.test.mjs`。**这条宽度是 0/280 的全有全无量，每换一次整页横向重排一次**，所以它的判据必须只认「这个视图真会画出来的卡片」，且要对称迟滞：`reviewLayout` 的 `add()` 里 `pending`（未排版卡片）只在 `revisionCards`（balloons/margin）时才计修订——内联视图下 `data` 只有 `{index}`、没有 `type`，`data.type !== 'Insert'` 恒真，于是每条还没排版的修订都占住 280，Writer 空闲排完后又释放成 0（300 段夹具实测 pending 100 → 44 → 0，用户看到的就是正文和光标左右跳，dev-board#725）；宿主 `zetaOfficeReviewBalloons.refresh()` 侧则要**连续两次读取结论一致**才动宽度（`lastWantGutter`，不一致就 250ms 后再看一次，别用 `schedule(0)` 去压单线程的 office 循环），`unread` 两个方向都计（原来只在 `enabled` 时计，是不对称的）。回归 `npm run test:lowa-review-gutter`（`tests/lowa-e2e/review-gutter.mjs`，边打字 5 秒断言宽度取值集合大小为 1）。
- **「部分审阅条目暂未显示」与「审阅更新失败」（dev-board#1903，300 页合同实测）**：`reviewLayout` 的 `truncated` 只认 `cache.truncated`（≥500 条）、`pending`、`unread`——与原生路径 `editor-session.js` 同一口径。原来另有一个 `missing`，内联视图下远页未排版的修订也算进去：卡片全在，提示却一直挂着，而 `pending` 为 0 所以宿主根本不再轮询，只有用户滚动才消失。宿主侧读失败（多半是排在 120 秒预算的长 AI 命令后面、自己 30 秒超时）原来只显示提示、不再读，现在按 1/2/4/8 秒退避重试至多 4 次，编辑或点「刷新审阅」时清零。回归 `npm run test:lowa-long-doc-review`（300 条一页一条、带远页修订，7 条 AI 批注后观察 60 秒；第二段注入两次读失败，断言提示自愈）。
- **处置修订的光标摆位必须跟着显示模式分支**（`selectRedlineRange`，真机红绿实证）：删除型在**页边**模式下塌陷到区间起点、在**内联**模式下必须跨选整段区间（删除文字就在正文流里）。把默认切成内联试跑时，摆位没跟着改的那一版让 lowa-e2e 组 18 的「resolve_revision 拒绝删除型」立刻转红（`修订未被处置（引擎未命中该条）`、redline 条数不减），加上 `readShowChangesInMargin() === true` 的分支后转绿。默认虽已改回页边，这条分支必须留着——用户在工具栏切到内联后，审阅面板的逐条处置走的就是内联那一支（e2e 组 32 显式切到内联跑一遍删除型/插入型 accept）。插入型两种模式下都是跨选，不分支。
- **打字路径不许等审阅元数据**（dev-board#587/#600，2026-09-11 真机实测）：本引擎上一次 UNO 调用若返回对象（枚举、区间、文本光标）要 3–7ms，`list_revisions` 每条约 55ms（段落定位器 27ms，且 modified 后重建整份段落索引），8 条修订一次读就要 0.5–1.2s。气泡层早先每次编辑 80ms 后就整份重读，中文确认后的文字要等约 1s 才画出来——这就是「选中候选后要点空白才显示」在新引擎上的根因。现行契约：`get_review_layout({fresh:false})` 只读原生几何（约 20–40ms），元数据按原生身份缓存复用（修订用 `AwdReviewGeometry` 的 `id`=SwRangeRedline::GetId，不是 UNO 的 `RedlineIdentifier`；批注用 id），位置随几何实时更新；`stale`/`unread` 为真时气泡层在停笔 900ms 后再 `fresh:true` 重读，卡片操作后立即重读。布局读用 `list_revisions/list_comments({locate:false})` 跳过段落文字与定位器；非页边/气泡视图根本不读修订元数据。卡片键与签名只取渲染与围栏字段，编辑别处不重建卡片。`pending`＝已知卡片所在页 Writer 尚未排版（空闲排版不发事件，气泡层 700ms 轮询至多 6 次），`unread`＝原生有而缓存未读。宿主审阅面板的 modified 刷新也改成停笔 1s 后。回归：`ime-commit.mjs`（**必须有头浏览器跑**：无头 Chrome 只有截图触发的 resize 才呈现引擎画布，而 resize 本身会让 Writer 重画，分不清自画与被戳）、`review-performance.mjs`、单测 `native-review-geometry.test.mjs`。
- **页边/气泡视图下的撤销只能在记录它的那种视图里做**（2026-09-11 r4、r5 均复现）：ShowChangesInMargin 开着时，撤销一条被拒绝的长删除会让引擎永久卡死（`get_selection` 两分钟后仍超时，用户未保存内容全丢）；而把页边下录的编辑拿到内联视图去撤销同样卡死（lowa-e2e 撤销/重做组实证）。现行规则：页边/气泡视图下的接受/拒绝在 `runRevisionResolution` 里临时切内联执行，并按标题+栈深记住这条撤销项；`undo/redo`（含拦截的 Writer 自身 `.uno:Undo/.uno:Redo`）只在栈顶正是这类记录项时才同样绕道内联（`undoStep`），其余一律原地撤销。别再写「所有撤销都切内联」——那正是把组 4 打挂的版本。
- **`mega-build.sh` 自己写 autogen.input**，必须带 `--with-wasm-module=calc writer impress`（与 `autogen.input` 一致）：2026-09-11 第一版 r5 产物漏了这行，soffice.data 只有 1656 个文件（r4 为 1935），`simpress/sdraw/smath` 全缺，PPTX 编辑与 `slide_*` 原语会全挂。验收新引擎先比 metadata 文件数与 `simpress` 条目。
- **定点取样的像素断言会被显示模式挪掉**：显示模式改变纸在画布里的落位（页边模式在纸侧留出那条边，内联不留），lowa-e2e 组 30 的 `set_app_theme` 探针原本定点取画布左缘中部那一小块当「纸外工作区」——把默认切成内联试跑时那一点变成纸白，深浅两态都读 255、断言必红（跟主题毫无关系；缩到 50% 再取也一样红）。探针已改成**整幅前后对比**：同一块画布在深/浅两态各截一张，逐像素比亮度，变暗超过阈值的像素占比 >5% 即判定重绘——纸和文字两态不变、天然不参与计数，不用再猜纸在哪。新的像素断言照这个路子写，别再定点取样。
- **临时切视图取最终文本，只能走「隐藏修订」这条路，不能走「页边」**（dev-board#604，2026-09-13 真机 r5 实测）：`ShowChangesInMargin` 是**控制器的视图设置**，每写一次引擎就把视图滚回光标；`RedlineDisplayType`（隐藏修订）是**模型属性**，一个字节都不碰视图。默认视图在 #812 改成内联 `all` 之后，`runAgentCommandInMarginView` 成了常态路径，于是用户往下滚动、180ms 后即时审校打一条 `get_review_context`，视口就被拽回光标所在的文首——用户报的「文档往下滚动时自动跳回开头」。实测数字：切页边 `ctrl.getViewData()` 的 VisibleTop 44880 → 0；切最终稿 21840 → 21840 纹丝不动；两者读回的正文 / 段号（`paraKey`）/ 偏移 / `list_revisions` 坐标一字不差，整段被删的段落在两种态下同样不进段落枚举。所以守卫里是 `if (applyRevisionView('final').mode === 'all') applyRevisionView('margin');`——先隐藏，引擎隐不掉（`hideSupported` 为假）才退回页边。**别把它改回单调 `applyRevisionView('margin')`**。其它可能的修法真机全否：`ctrl.restoreViewData()` 在本引擎是 `SfxBaseController` 的空实现（写进去读回来纹丝不动，不报错）；`xModel.lockControllers()` 只把滚动推迟到 `unlockControllers()` 那一刻照跳；`xModel.refresh()` 不是触发源（不 refresh 照跳）。跳的落点是**视图光标**不是文首（光标在第 120 段时视口跳到第 120 段），光标本来就在视口里时不跳。回归 `npm run test:lowa-scroll`。
- **审阅区宽度 `AwdReviewSidebarWidth` 的 280↔0 抖动不会造成纵向回顶**（同轮实测排除）：视口 top 19920 时来回写 280 / 0，VisibleTop 一动不动。
- **内联态下读不出「结果文本」**：正文里旧字新字同框（把「三十」改成「六十」，`get_document_text` 读回「六三十」；表格单元格同理）。内联现在是默认态，**凡是「改完读回来核对」的逻辑都要留意这条**——AI 侧与写作/审校侧由 `runAgentCommandInMarginView` 兜住，宿主侧自己发的**不带 `__agent`、也不在 `FINAL_TEXT_ACTIONS` 里**的读取命令（工具栏、审阅面板、`writingAssistanceHost.seedDocument` 的 `get_document_text` 分页读）看到的是原始内联正文。lowa-e2e 里切模式的断言集中在组 31/32。
- **守卫的三条纪律（dev-board#725，真机实证 24.2.8-zhcn-r5）**，`runAgentCommandInMarginView`：①**已知只读命令且一条修订都没有才整段跳过**（`FINAL_TEXT_READ_ACTIONS` + `hasAnyRedline()`，一次 O(1) 枚举探问，不取元素——取一个元素就是 3-7ms）。**写命令不能据执行前的零修订直接放行**（dev-board#1082）：首笔替换会在同一命令内新建删除修订，若没有先切最终文本态，紧随其后的 `paragraphAfterEdit` 会混入刚删的字；真实验收中标题已删掉“（草稿）”，回执却仍含它。白名单外默认完整守卫，新增写原语不会误走优化。回归 `tests/revision-view/revisionView.test.mjs` 与 `LOWA_E2E_PORT=8922 node tests/lowa-e2e/first-agent-edit.mjs`（纯删除、数字替换的首笔回执/修订保留/导出重开；直接服务当前 worker 源码，不改 dist）。这趟往返不便宜：两次模型属性写 + 两次 `invalidateParaIndex()`（下一次读要把整份段落索引重新枚举）。`completionGuard()` 必须跟着放行（`mode === 'all' && hasAnyRedline()` 才拒），否则起草场景下补全与即时审校一律回 `inline-revisions`——这是改造时自己踩进去的坑。②**守卫里不许 `xModel.refresh()`**：实测隐藏修订后不重排，`getString` / 段落枚举 / 区间偏移读回的最终文本与「切+refresh」逐字相等，而 refresh 是整份文档重排，这条守卫在默认内联视图下是 35ms/180ms 节拍的常态路径。**导出那条（`withInlineMarkupForExport`）仍然必须 refresh**，那里消费的是版面不是文本，别把两处当同一回事。③**还原视图后必须补一次正文读**（`paragraphTextOf(ctrl.getViewCursor())`）：Writer 把光标的**屏幕**坐标缓存着，只在下一次读正文时按当时的视图几何重算；这条命令最后一次读正文发生在「删除文字被藏起来」的视图里，不补这一刀光标就一直画在左边一个删除段的宽度上（实测 −2142 twip），用户再敲一个字才弹回去——用户报的「光标经常左右横跳」就是这一左一右。回归 `npm run test:lowa-scroll`（同组现在兼管 caretX）。

## 已知地雷

- **宿主弹窗挡不住键盘，焦点会 Tab 进编辑器 webview（dev-board#883，S1）**：自绘弹窗（.awd-mask / .awd-dialog-mask …）只有 fixed 遮罩没有焦点圈，按钮多是 <view>（不可聚焦），Tab 沿宿主文档顺序落到 <webview>/<iframe>，字带修订写进背景文档并被自动保存。公共层修在 `utils/modalFocusGuard.js`（App.vue onLaunch 装一次）：只认几何——可见框体被一个 position:fixed 的层五点全盖住，就把 Tab 圈在那一层、把闯进框体的焦点拉回、弹窗在打字中弹出时把焦点拉出框体并在关闭后还回。监听挂 document 捕获段，AwdDialog（window 捕获段自带焦点圈）先处理即让路。客体侧 `zetaOfficeImeOverlay` 在窗口拿回焦点且页内无焦点时把键盘交给覆盖层（否则还回框体后打字无处可去）。**别改成隐藏 webview**（#539/#503）。回归 `npm run test:lowa-modal-keyboard`（真引擎 iframe 壳，Electron webview 未覆盖）+ `tests/lowa-unit/modalFocusGuardWiring.test.mjs`。
- **新建文档（后端 0 字节）也要下发署名（dev-board#881）**：worker 的 humanAuthor 只由 load_document 设置，`loadDocument()` 的空字节分支原来一条命令都不发，新建文档里用户的修订全署「未知作者」、面板「我 0」。现在该分支补一条不带 bytes 的 `load_document {authorName}`。回归 `tests/project-home/libre-redline-author.test.mjs` + redline-author.mjs 组 5。
- **原生「直接导出 PDF / 导出为 PDF…」与工具栏 PDF 图标在 WASM 里静默失败（dev-board#886）**：派发不弹文件选择器也不出文件（探针：ExportDirectToPDF State=FAILURE、ExportToPDF Result=false）。worker 派发拦截器（installReviewCommentInterceptor）把两条命令转成 `export-pdf-request` → editor-main 转发 → `LibreOfficeEditor.exportPdf()` 调 `export_pdf`（writer/calc/impress_pdf_Export，private:stream，复原 modified）→ blob + a[download] 下载 + 提示。`export_pdf` 已入 EDITOR_ACTIONS 与三处超时表（180s）。回归 `npm run test:lowa-pdf-export`。
- **文件树「转 PDF」内置引擎兜底按最终稿排版（dev-board#1967）**：`resumePdfExport` 调 `exportPdf({ finalView: true })` → `export_pdf({ finalView })`；Word 里有未处理修订且不在最终稿视图时，`applyRevisionView('final')` + `refresh()` → 导出 → `applyRevisionView(原视图)` + `refresh()`（同 `withInlineMarkupForExport` 的反向），全程 `exportInFlight`（refresh 会广播 modified）。**地雷**：经最终稿视图重排后所有缓存段落区间（含 park 起来的内联视图索引）都会读成空串、再读会把引擎搞坏（下一次 docx 导出抛 emscripten「unaligned accesses」），所以还原后必须 `invalidateParaIndex()` + `retireParkedParaIndexes()`。回报 `revisionsHidden`，成功提示带 `fileTree.pdfFinalViewNote`。工具栏/菜单的导出 PDF 仍按用户当前视图。Calc/Impress 不碰任何修订属性。回归 `npm run test:lowa-pdf-final-view`（夹具：整段修订删除，显示修订 4 页 vs 最终稿 1 页）。

- **Writer 缓存光标的屏幕坐标，只在「读正文」时按当时的视图几何重算（dev-board#725，2026-09-20 真机 r5 实测）**：`ctrl.getViewData()` 的 caretX / `get_cursor_rect().nativeCaret` 都读这份缓存。光切视图**不会**重算（`set_revision_view final` 前后 caretX 纹丝不动），`xModel.refresh()` 也**不会**；真正触发重算的是段落枚举 / `getString()` 这类正文读取，用的是**那一刻**的视图几何。后果：任何「切视图 → 读正文 → 切回来」的包装，命令返回之后光标就停在另一种几何里——带删除修订的段落上实测左移 2142 twip，而 IME 输入框、系统候选窗、预览条全按这个坐标摆。所以这类包装**必须在还原视图之后补一次正文读**（`paragraphTextOf(ctrl.getViewCursor())` 就够，一段而已）。别指望 `refresh()` 顺带把它带回来——实测不带。
- **改 `runAgentCommandInMarginView` 的跳过条件，必须同步改 `completionGuard()`（同上，改造时自己踩的）**：守卫负责把视图切到最终文本语义，`completionGuard()` 负责「不是最终文本语义就拒绝」。给守卫加了「没有修订就整段跳过」之后，无修订文档的 `mode` 一直是 `'all'`，`completionGuard()` 照旧拒绝，于是**起草场景下补全与即时审校全部回 `inline-revisions`**。两者是一对，判据必须一致。

- boot 三地雷勿回退（canvas 必须 id=qtcanvas 且禁 border/padding；COOP/COEP 缺失 SharedArrayBuffer 不可用；locale shim）。
- **`.uno:Escape` 会让顶层窗口退出全屏，别再派发它（v0.44.1 真机走查 D1，2026-09-15 真机 r5 无头探针）**：引擎在 `bootDoc` / `retarget` 里把 `getContainerWindow().FullScreen` 钉成 true（唯一出处 `ensureFullScreen()`），画布里才只有正文；`.uno:Escape` 把它退回去，VCL 于是画出自己的标题栏（「未命名 1 — ZetaOffice Writer」）和边框，正文缩在那个小窗里（实测容器窗口 800x576 → 785x691）。**事后补救补不准**：退出全屏**异步生效**（派发它的那条命令里读回 `FullScreen` 仍是 true、几何还没变，下一条命令才看到，实测一轮 20ms 的 macrotask 就翻了）；`FullScreen = true` 只找回标志位（标题栏没了）、尺寸仍是 785x691；`setPosSize` 回画布尺寸自己又会把全屏退掉；`.uno:FullScreen` 是开关语义（在 true 上派发 = 退出全屏）。所以 `ui_command {name:'escape'}` 现在走 `deselect()`（`ctrl.getViewCursor().collapseToStart()`），`escape` 不在 `UI_COMMANDS` 那张 `.uno:` 表里了。
- **用户按的 Esc 按事件落点分两路，这条分法是真机实测出来的（同上）**：
  - 落在**画布**上（Qt 抢了焦点，典型是 Writer 自己的原生右键弹窗开着）→ 覆盖层一个字都不碰，让它继续冒泡。**引擎自己的按键处理是唯一关得掉那个弹窗的路子**：宿主一 `stopPropagation`（或改成派发 `.uno:Escape`）就出事——前者弹窗关不掉、压在正文上（lowa-e2e `context-menu.mjs` 组 4 抓到），后者弹窗关掉了但**选区被清空**（组 6 抓到，该组明写「Escape closes the native menu without clearing the selection」）。可见 **Qt 的 keydown 监听在冒泡阶段**，不是捕获阶段。
  - 落在**覆盖层输入框**上（正常打字状态）→ 引擎不管它（Chromium/Qt 不从 `<input>` 里抢键，实测这种 Esc 引擎选区一动不动；打字也不会双份进文档就是同一个原因），所以宿主自己发 `ui_command escape` 取消选区。
- **覆盖层的控制键在 document 捕获阶段还有一层代收**（`onDocKeyDownCapture`，v0.44.1 真机走查 D8）：Tab/Enter/方向键/删除键不一定落在覆盖层输入框上（Qt 会在某些操作后把焦点抢回画布，合成键事件也可能直接打在画布上——真机现象是「候选出现后按 Tab 没反应，只能用鼠标点」）。落在**画布或 document 本身**的按键交给同一个 `onKeyDown`，处理掉的再 `stopPropagation`（Esc 是唯一的例外，见上一条：画布上的 Esc 原样让给引擎）；**输入框自己的事件不碰**（它的监听器已经处理过，碰了就是处理两遍），宿主自己的 DOM 面板（写作辅助 / 即时审校 / 审阅气泡）里的按键一概不碰。
- **久置/失焦回来打开文档是空白页 + 「文档加载失败」——两条冻结源，改一处不够（dev-board#539）**：①`<webview>` 的 `webpreferences` 必须带 **`backgroundThrottling=no`**（`LibreOfficeEditor.createWebview`，与 `contextIsolation=yes,nodeIntegration=no` 同一串逗号分隔）——窗口失焦/被遮挡时 Chromium 把 guest 的定时器降到 1/min、rAF 停摆，LOWA 的 Emscripten/Qt 事件循环跟着冻住；②保活池里非激活的实例**不许用 `v-show`（display:none）**藏——`display:none` 会让 Chromium 直接把 guest 判成不可见，同样冻。现在两个窗格都改成 `:class="{ 'libre-standby': … }"`（`project-overview.vue` 的 `leftLibreFiles`/`rightLibreFiles` 两个 v-for），CSS 与预热备胎的 `.libre-spare-standby` 合成同一条规则（`position:absolute; inset:0; visibility:hidden; pointer-events:none`，`project-overview.scss`）。冻住的表现不是报错而是**沉默**：下一次 `load_document` 撞满 relay 的 180s 墙钟预算才失败，画布上留的是 boot 出来的空白原型。顺带说明为什么这一改不触发 dev-board#503 的黑帧——`.editor-pane` 里除了 `.pane-content` 只有绝对定位的 `EvidenceMethodBar`，标签栏在 `.editor-pane` 之外，所以「flow 里的 flex:1」与「absolute inset:0」是同一个矩形，激活/退居不改 webview 尺寸；仓里也没有任何 display:none→显示的 resize 补偿逻辑会因此失效（grep 过，本来就没有）。
- **备胎过继前必须探活**（`LibreOfficeEditor.adoptAndLoad` / `probeGuestAlive`，dev-board#539）：`_endpointUp` 只是「历史上握过手」的布尔，备胎可能已经在后台空转几小时、guest 早被系统回收。过继路径（`watch: file` 的 null→文档）先发一条 `get_ui_state`（`PROBE_ACTION`）探活，预算 3s（`PROBE_BUDGET_MS`），失败就丢掉备胎走 `remountEditor()` 冷启动。3s 靠 `createRelayExecutor` 新增的 **`callOpts.timeoutMs` 显式覆盖**——`ACTION_BUDGET_MS` 是「只抬高不降低」的下限表，把 3000 写进那张表是个空操作（`Math.max(30000, 3000)`）。
- **`render-process-gone` 与 `unresponsive` 现在有人接**（`createWebview`）：gone（久置被系统回收 / OOM / 崩溃）→ 清脏 + 丢预取字节 + `remountEditor()`，`onEndpointReady` 接着重装当前文件；10s 内再次 gone 不重启（防崩溃风暴循环）。unresponsive **只记日志**——引擎跑大文档排版本来就会长时间不响应，一律重启会把正常的重活当故障杀掉。
- **`remountEditor()` 现在会把 `ready` 与 `_endpointUp` 一起置 false**：承载引擎的元素已经拆了，这两位不复位，加载面板就不会重新亮出来（旧的唯一调用方——boot 失败后的重试——本来这两位就是 false，对它是恒等操作）。
- **relay 超时自愈只做一次**（`finishDocLoad` 的 catch）：`shouldSelfHealLoadFailure(msg, this._loadSelfHealed)`（`utils/editorLoadFailure.js`）为真时 `remountEditor()` 重装一次，**不置 `docLoadFailed`、不落失败态、不发 ready**——所以与 `onLateLoadResult` 的撤回逻辑天然不打架（那个回调第一件事就是判 `docLoadFailed`，且 remount 会 dispose 掉旧 executor 连订阅一起断）。第二次仍超时落「文档无法打开」终态（见下条 dev-board#1018）。配套修掉一处旧漏：`finishDocLoad` 装载**成功**时现在会 `docLoadFailed = false`——此前重试装载成功后保存闸还关着，autosave 永久拒绝，用户的编辑不落盘。
- **装载预算按字节数分级 + 「文档无法打开」终态（dev-board#1018）**：宿主发 `load_document` 时显式带 `callOpts.timeoutMs = loadBudgetMs(bytes.length)`（`utils/editorLoadFailure.js`：≤1MB 30s / ≤10MB 90s / 更大或未知 180s），不再一律吃 relay 表里的 180s——AI 生成的几十 KB 文档卡住时，旧链路要 180s + 自愈重装 180s，用户对着 95% 干等六七分钟。`ACTION_BUDGET_MS` 里的 `load_document: 180000` 与 `libreofficeExecutorClient` 那张表没动（客体内侧预算，宿主先到点）。失败终态 `docOpenFailed`（`STATUS_OPEN_FAILED`，文案「文档无法打开：引擎无响应或文件损坏」）由 `openFailureOf(err, alreadyHealed)` 判：worker 回 `code:'DOC_REJECTED'`（两条装载路径都拒收）→ 直接落终态、**不重启重装**（重建引擎救不了坏文件）；relay 超时且本轮已自愈过 → 诊断码 `EDITOR_LOAD_TIMEOUT`。终态下加载面板**保留**（`loadingOverlayVisible` 对它恒真——画布上是空白原型，露出来只会让人以为文档是空的），给诊断码与三个出口：「用只读预览打开」（`openReadOnlyPreview` → `tryDocxPreview(buf, force=true)`，仅 docx/doc）、「下载原文件」（`downloadOriginal`，预取字节 blob 下载，自愈时被清掉就重下）、「重启编辑器再试一次」。`docLoadFailed` 保存闸照常落下；迟到的成功照旧经 `onLateLoadResult` 撤回（顺带清 `openFailCode`）。已知遗留：终态下组件仍会 `$emit('ready', executor)`（沿用 loadFailed 的既有语义），AI 命令会落在空白原型上、且因保存闸永远不落盘。
- **`retryLoad` 的三种语义（dev-board#1018）**：①boot 失败 → `remountEditor()`（原样）；②**`load_document` 已发出、结果未回（`_loadInFlight` 非空）或已落 `docOpenFailed`** → `remountEditor()` 重建引擎，并把这次用户重试算作本轮自愈（`_loadSelfHealed = true`，重建后再超时直接落终态，不无限重启）；③其余（下载卡住等）→ 重走 `finishDocLoad`（原样，靠 `_docLoadSeq` 世代闸防两条链路互盖）。②之前的写法是再追加一条 `load_document`，它排在挂住的那条后面（office 线程单事件循环），越点越卡，且挂住那条超时回来时世代号不符直接 return，连自愈都被吞掉。**`remountEditor()` 现在会 `_docLoadSeq++` 并清 `_loadInFlight`**：旧 executor dispose 后它那条 `load_document` 仍会在预算到点时以超时收场，世代号若还对得上，就会在新引擎 boot 期间把状态落成失败、把 ready 连同一个已不存在的 executor 发出去。「一直卡着」的 30s 计时起点改到 `load_document` 真正发出那一刻（`loadDocument` 里重置 `_stageChangedAt`）——`openingDoc` 阶段在引擎空白就绪时就已进入，旧起点会在装载刚开始几秒就亮出重试。回归 `tests/project-home/libre-load-budget-retry.test.mjs`（真跑组件方法，`remountEditor` 用真实现只桩建元素）。
- **损坏 docx 在本引擎上不会被模态框挂死——InteractionHandler 结论（dev-board#1018，2026-09-29 真机 24.2.8-zhcn-r5 无头实证）**：`loadComponentFromURL` 不传 `InteractionHandler` 时，正文混 U+0002 / `&#2;` / U+0000、U+000B、U+000C、U+001B、U+FFFE、U+FFFF、孤立代理、单元格里的非法字符、截断的 zip、CRC 不符的 STORE 条目，**全部在 0.1-0.2s 内返回 null**（两条路径都 null），不弹框、不挂住，之后正常文档照常能开；在 MediaDescriptor 里挂一个只记录的 JS `XInteractionHandler`，**一次都没被调用**。所以「损坏文件弹 LO 模态框挂死 95%」这条假设在本引擎上不成立，本卡**没有**给装载加 InteractionHandler（挂一个等于新增一条从未被调用过的代码路径，且选错 continuation 反而可能改变语义）；只把两路都拒收的失败带上稳定码 `code:'DOC_REJECTED'`。U+0002 只出现在 `docProps/core.xml` 的标题里时引擎照常打开。回归 `node tests/lowa-e2e/load-rejected.mjs`（五种坏夹具由 `fixtures/flexmark-table.docx` 内存重打包，断言预算内 `DOC_REJECTED`；引擎哪天改成弹框挂住会红）。**95% 卡几分钟的真根因因此不在「文件坏」**，更可能是引擎事件循环本身被冻住/占住（同 dev-board#539 一类），分级预算 + 自愈 + 终态是对所有这类原因的兜底。
- **AI 命令等编辑器就绪，超时回 `EDITOR_BOOTING`（dev-board#1018，与后端代理的契约）**：`agentClientActions.handleEditorCommand` 在活跃执行器指针为空时，先问 `librePool.libreBootingInstances()`（`_libreRefs` 里挂着文件、`!ready`、statusKey 不以 `Failed` 结尾也不是 `desktopOnly`/`unsupported` 的实例，各带 `budgetMs` = 组件 `loadWaitBudgetMs()`：引擎未空白就绪先加 90s 冷启动 + `loadBudgetMs(fileSize)`）。空列表 → 原样立即回「编辑器未就绪，请先打开一个文档」；非空 → `waitLibreExecutorReady` 按 500ms 轮询（同 `_handleEditorOpenFileSyncImpl`），上限取列表里最长的预算，期间实例全部退出「启动中」（落失败态/被关）就提前收手回原文案；等满仍未就绪回 `sendEditorResult(conv, req, false, { error: '编辑器仍在启动，请稍后重试同一步', code: 'EDITOR_BOOTING', retryable: true }, '编辑器仍在启动，请稍后重试同一步')`——**`error`/`code`/`retryable` 三个字段名与字面量是后端契约，不许改**。空白备胎不注册 `_libreRefs`，天然不在列。**等待上限必须低于后端 editor_command 的超时**：后端 `EditorBridgeService.ACTION_TIMEOUT_SECONDS` 读写类 120s、表外命令 `EDITOR_ACTION_TIMEOUT` 30s，后端先到点的话模型收到的是普通超时而不是 `EDITOR_BOOTING`，「等就绪、重试同一步」就白做了。所以 `waitLibreExecutorReady` 的上限 = min(启动中实例的装载预算, `editorBootWaitCapMs(action)`)，后者 = min(`EDITOR_BOOT_WAIT_CAP_MS` 100s, 该命令预算 − 10s 余量)，命令预算取 `zetaOfficeRelay.actionBudgetMs(action)`（relay 的 `ACTION_BUDGET_MS`，表外 30s——与后端三处同表，改后端超时表要同步看这里）。超过就回 `EDITOR_BOOTING`，模型重试时再等一轮。回归 `tests/project-home/agent-editor-booting-wait.test.mjs`（假时钟：30s 预算、270s 预算封顶 100s、表外命令 20s）。
- **装载失败的编辑器不许接 AI 命令，回 `EDITOR_LOAD_FAILED`（dev-board#1018，与后端的契约）**：失败态（`docOpenFailed` / `loadFailed` / 重载失败，判据是 `docLoadFailed` 保存闸）的编辑器仍 `$emit('ready', executor)`、仍登记在池里、活跃指针仍可能指向它——它端着的是空白占位（或过期）文档，写进去报成功、永远不落盘，是静默数据丢失。`librePool.libreLoadFailureOf(executor)` 按 executor 反查 `_libreRefs` 里的实例，`docLoadFailed` 为真回 `{key, fileId, code}`（`code` = `openFailCode` 或 `statusKey`）。三处拦截：`handleEditorCommand` 执行前（含等启动就绪之后）回 `sendEditorResult(conv, req, false, { error: '文档未能打开（<诊断码>），这一步没有执行；请告知用户并停止对该文档的编辑', code: 'EDITOR_LOAD_FAILED', retryable: false }, 同一句)`——**字段名与字面量是后端契约**，后端按普通失败计、文案让模型停下；`_handleEditorOpenFileSyncImpl` 等到就绪后同样回它、不开流式会话；`docStreamBlockReason` 对失败态返回阻塞原因（缓冲留着，流结束按失败报）。刻意不改登记/`syncLibreExecutor`：失败态可被迟到成功（`onLateLoadResult`）或重试撤回，撤回不会重新同步指针，按命令时刻查实例状态才不会漏。失败态实例本来就不在 `libreBootingInstances` 里，不会让命令干等。回归同上文件（失败态拦截 5 条）。
- **装载失败的状态键是三分的，不是一句「文档加载失败」**（`classifyLoadFailure`，`utils/editorLoadFailure.js`）：后端 404/410 → `fileMissingFailed`（「文件已不在磁盘上」，重试没有意义）；下载超时/网络错/其它 HTTP → `downloadFailed`（「下载失败，请检查网络」）；引擎侧失败与 relay 超时 → 沿用 `loadFailed`。**三个键都刻意以 `Failed` 结尾**，组件里四处 `statusKey.endsWith('Failed')` 判据（`isError` / `finishDocLoad` / `saveDocument` / `reloadFromBackend`）因此一行都不用改——新增状态键时照这个命名走。判据匹配的是本仓自己 reject 的固定串（`HTTP <status>` / `下载超时 …` / `LibreOffice relay timeout: …`），不随界面语言变化。
- **渲染层没有落盘日志通道**：`~/.aiworkdeck/logs` 只有主进程自己在写，`checkba:reveal-logs` 只负责揭示目录，desktop/ 里没有 renderer→main 的 log IPC。所以装载失败的结构化诊断（`logLoadFailure`：fileId/fileType/fileSize/reason/message/elapsedMs/retried/adopted/attempt）目前只进 devtools console。哪天补了日志 IPC，把那一行改成经它落盘即可，字段已经齐了；**不许**为此新增任何出站网络请求。
- **lo-relay 的非命令消息**（客体页 → 宿主：`open-url` / `modified` / `selection` / `evidence-drop` / `boot-log` / `cursor-context` / `semantic-writing-state`；宿主 → 客体页：`insight-sub` / `semantic-writing-panel`）。**有据续写那一对（dev-board#748）**：面板本体仍在客体页（`semanticWritingPanel.js`，要跟着正文光标与选区走），但画布右上角那颗固定的启动按钮已撤掉——唯一入口是 `EditorToolbar.vue` 里的「有据续写」（`editor.toolbar.semanticWriting*`）。客体按 `!session || !writable` 算出可用态后用 `semantic-writing-state {available, open}` 回报，宿主 `LibreOfficeEditor` 的 `semanticWritingAvailable/Open` 只认这条（**不本地乐观翻**，否则客体里的「关闭」/Esc 与按下态会漂）；宿主点按钮只发 `semantic-writing-panel {open}`。面板关着时根节点 `root.hidden` 整个 display:none，画布上不占像素也不截点击。换文档（`initWritingAssistance`）宿主先把两个位复位，等客体重新上报。回归 `tests/completion/semantic-panel.test.mjs` 与 `semantic-toolbar.test.mjs`。`cursor-context` / `insight-sub` 是「依据」窗格的正文联动（dev-board#182，契约在 doc-insight.md 的「前端」一节）：**默认关闭**，宿主 `LibreOfficeEditor` 的 `insightSubscribed` prop 置位才下发订阅，客体页此前一次 `get_cursor_context` 都不打。宿主下行走 `this._transportSend`（relay executor 只发命令，非命令消息要自己送），`ready` 时补发一次——webview 重建/换文档后客体页状态是全新的。
- **宿主事件订阅必须在建元素时就挂，不能推迟到 dom-ready**（`LibreOfficeEditor.subscribeHostEvents`，与命令通道 `wireExecutor` 分开）：`boot-log` 从引擎启动第一刻就在发，`modified` 是自动保存的唯一触发信号——晚挂一步就丢开头的消息，丢 `modified` 等于用户的编辑不落盘。命令通道则相反，webview 必须等 dom-ready（此前 send 无处可去）。
- **宿主一改 `<webview>` 元素的尺寸，编辑区就整块黑一帧**（dev-board#503，真 Electron + 真引擎探针实测）：Electron 客体（guest）有自己的合成面，新尺寸的那一帧到达之前，父合成器把整块客体区域画成**黑色**。10 次开关 36px 的查找栏，132 帧里 8~11 帧带黑带，最黑一帧是「工具栏以下 733 CSS px 全黑」。**给 `.libre-host` 或 `<webview>` 元素铺 `--awd-canvas` 底色拦不住**——客体面盖在它上面，实测带底色那一组照样 11/132（所以别再往那个方向修）。唯一有效的是**不改 webview 尺寸**：会随开关出现的行（查找栏这类）一律做成绝对定位浮层，同款钉法见 EvidenceStaleBar 与状态胶囊；改成浮层后同样 10 次开关 0 帧。浮层压在 webview 上是可靠的（探针里截图确认），域文档里「webview 是独立合成层，浮层压上去不可靠」那句只针对**并排挤宽的审阅面板**那种整块布局，不针对细条浮层。
- **iframe 容器不能加 sandbox**：沙箱会掐掉 SharedArrayBuffer 与 Worker，引擎起不来；跨源隔离靠站点级 COOP/COEP，不是 iframe 属性。
- iframe 传输的订阅挂在 `window` 上，不随元素移除消失——`beforeUnmount` 必须显式退订（`_eventUnsub`），否则关一个文档漏一个监听器，且已销毁实例的 `onDocModified` 还会被触发。
- 引擎仅 Writer+Calc 实锤（PR#165），别承诺 Impress。
- **`fetchArrayBuffer`（`LibreOfficeEditor.vue`）曾经无 `xhr.timeout`**：请求挂起（代理/网络中间层吞掉响应但不触发 `onerror`）时，`loadDocument()` 里的 `await` 永远不返回——加载面板卡在某个百分比（典型是 85%，`bootMilestone(72,85,...)` 那一档），既不报错也不重试。已修：60s `xhr.timeout` + `ontimeout` reject；`loadDocument` 下载失败自动重试一次；加载卡片同一 `bootStageKey` 停留超过 30s（`startBootTrickle` 定时器里判）会亮出「重试」按钮（`retryLoad()`，引擎已就绪则重放 `finishDocLoad`）。改这段之前留意：`bootMilestone`/`file` watcher/`retryLoad` 三处都要同步维护 `_stageChangedAt`（否则 stuck 判据会误报或漏报）。
- **CJK 字体别名映射与本机字体（PR#157/158 与本机字体方案）**：随包开源 CJK 字体通过 fontconfig 的 `69-aiworkdeck-cjk-aliases.conf` 使用 `mode="assign"` 将常见公文/专有字体名（宋体/仿宋/楷体/黑体等）映射到随包四类字体（黑体/宋体/楷体/仿宋）；启用本机字体后，`buildCjkAliasConf` 自动识别已启用的真实本机字体族名并跳过同名别名规则，确保真实的本机字体（如仿宋_GB2312、宋体等）不被别名劫持；tofu 排查用 list_fonts 诊断 action。
- 删除键/快捷键必须走 `.uno:` 调度（覆盖层吞键+修订模式手工删卡死教训，PR#164/166）。
- **IME 覆盖层的「吞掉尾随 input」闩不能无条件置位**（`zetaOfficeImeOverlay.js`）：`compositionend` 之后浏览器**不一定**补发 input 事件（中文态标点直接上屏、组合被取消都不发），闩挂着不解就会吃掉用户随后敲的第一个字符——真机现象是「中文标点要按两次才过去」。判据用 `inputType`（只吞 insertCompositionText/insertFromComposition），并且无论如何在下一个宏任务解闩，绝不让它跨事件循环存活。
- **「提前确认」不许把 `composing` 和输入框一起清掉**（`zetaOfficeImeOverlay.js`，dev-board#606）：#600 让一条非空的 `isComposing===false` 插入事件提前上屏，但那一刻**浏览器/系统的组合往往还开着**（macOS marked text）。旧实现顺手 `composing = false` + `doCommit` 里 `input.value = ''`，于是同一次组合的后续 input 事件走「非组合」分支被逐字 `insert_at_cursor` 写进文档（真机：一行里混进 `wenjianzi` 这种拼音字母），keydown 守卫 `if (composing || ...)` 也随之失效，Backspace/Enter/方向键被抢走；清空 value 还作废了 Blink 的组合区间，正文位置没有 preedit、候选条停在旧锚点不跟光标。现行契约：`composing` **只**由 compositionstart/compositionend 翻转；提前确认只提交一次并置 `compositionCommitted`，**不动 composing、不清 value、立即 return**；`input.value` 由 compositionend 统一清；compositionend 按 `committedText` 前缀差量补提交（同串不重复、更长只补尾巴、完全不同整串补上），**不要**在 compositionupdate 复位 `compositionCommitted`（那会把 #600 反向踩回去）。jsdom 用例在 `tests/revision-view/ime-composition.test.mjs`，真引擎在 `tests/lowa-e2e/ime-commit.mjs` 的 `confirm-then-continue` 轮（还原病灶即转红：一轮里 3 次 insert_at_cursor 而不是 1 次）。
- **组合中的文字要用独立预览条显示**：覆盖层的 `<input>` 压在画布上，必须全透明（显字会与正文叠印），所以「输入过程」看不见。预览条不依赖光标映射，未点过画布 / 映射失败时照样可见。
- **输入框必须 `opacity: 0`，只靠 `color: transparent` 不算透明**（`zetaOfficeImeOverlay.js`，dev-board#606 复测未过那一条）：`color`/`caretColor` 只管字与插入符，浏览器给**组合中的文字**画的输入法标记（ImeTextSpan，真机搜狗是蓝色下划线，无头 Chrome 是一条高亮底）用的不是 `color`——于是中文组合期间正文光标后面凭空多出一根线，宽度约等于拼音串。`opacity: 0` 不动布局：输入框照旧持有焦点、`getBoundingClientRect` 照旧贴着光标（系统候选窗按它定位），`compositionupdate` 照常触发预览条。**不许改用 `visibility: hidden` / `display: none` 藏**——那会连焦点和 IME 一起掐掉。回归 `npm run test:lowa-ime-underline`（`tests/lowa-e2e/ime-underline.mjs`）（真引擎无头，组合期间对光标右侧那一条做像素恒等比较；基线里先用一次合成 `compositionupdate` 把预览条摆出来，否则它的投影会漫进取样区）。
- **触控板捏合必须在 canvas 上 `preventDefault`**：Chromium 把捏合报成 `ctrl+wheel`，不拦就是浏览器缩放整个 webview 页面（工具栏跟着放大、画布发糊、IME 像素映射基准作废）。拦下来改派 `set_zoom`（`ViewSettings.ZoomValue`，先切 `ZoomType=BY_VALUE` 否则自动模式会把值算回去；两个属性都是 sal_Int16，必须 `shortAny()`）。
- **保存状态胶囊只在「慢」和「失败」时出声**：成功保存不报「已保存」（维护者反馈：经常闪变、打扰）。浮层要钉在**画布**上而不是编辑器外层——审阅面板是并排挤宽的，钉外层会压住面板标题行。
- `npm run build:zetaoffice` 会清空 dist 并删掉已 fetch 的引擎——本地反复跑 e2e 用 `LOWA_ENGINE_DIR` 规避，或从兄弟 worktree 复制引擎（CDN 挂时的配方）。
- 修订作者：params 带 `__agent:true` → 署名 "AI WorkDeck"（worker `execCommand` 每条命令前按标记切 `/org.openoffice.UserProfile/Data` 的 givenname，`setRedlineAuthor`；引擎 `SwModule` 收到配置变更通知即重取作者，真机实证双向切换即时生效）。**宿主每一条 AI 发起的写命令都要带标记**：`handleEditorCommand` 与 PluginPane 一直带，流式落字 `flushDocStreamBuffer`/`handleDocStreamEnd`（`stream_insert`/`stream_flush`）曾漏掉，AI 起草的整篇内容全记在用户名下（dev-board#367）；单测 `tests/project-home/doc-stream-agent-author.test.mjs` 锁住。用户自己的 IME 输入 / 快捷键 / 工具栏不带标记，署当前登录用户名（`load_document` 的 `authorName`）。
- **`authorName` 是空串时，引擎按自己的兜底署名——zh-CN 语言包里就是「未知作者」**（`SwModule::GetRedlineAuthor` → `STR_REDLINE_UNKNOWN_AUTHOR`；真机实证 24.2.8-zhcn-r5）。这条兜底对**所有**用户发起的写入一视同仁：手打、工具栏、查找替换（原生 `replaceAll` 快路径与逐命中路径都一样）。所以看到「查找替换产生的修订作者是未知作者」时，**不要去 worker 里找「哪条路径漏设作者」**——`execCommand` 每条命令开头都 `setRedlineAuthor`，`find_replace` / `replace_selection` 一条也没漏（e2e 组见下）；病灶一定在宿主给的名字是空的。
- **宿主拿名字的地方有坑**：`currentAuthorName()`（`LibreOfficeEditor.vue`）原先只读 `utils/auth.js` 的 `getCurrentUser()`，那是 `uni` 本地缓存键 `checkba_user`，**只有登录页 `saveSession` 与个人中心 `setSessionUser` 写它**——桌面端 local-mode 免登从 `launch.vue` 直达工作区，整机没登录过就永远读到空串，于是用户本人的每一条修订都署「未知作者」。现取数抽到 `utils/editorAuthor.js`（`pickAuthorName` + `createAuthorNameResolver`，纯函数可单测）：同步取先用缓存，但每个进程都问一次 `/api/auth/me`（local-mode 免登下同样回 `displayName`，可能是本地化哨兵「本机用户」），后端的名字为准，只在后端给占位名时保留缓存里的真名；一个进程只问一次、失败不重试回落缓存。缓存 `checkba_user` 不随网站/其他设备改名刷新，只信缓存会让修订一直署旧名（dev-board#1968）。**仍不许回落 username**（Spec §6）。
- **文档装好之后补署名靠「不带 bytes 的 `load_document`」**（`resolveRedlineAuthor` / `pushRedlineAuthor`）：worker 的 `load_document` 头两行先记 `authorName`，字节为空即早退，所以它是既有的**只改署名、不动文档**原语（lowa-e2e 一直用它注入作者名）。真机复核过：正文一字不动、已有修订不增不减、**旧修订的作者不回填**。`selfAuthor` 要同时更新（审阅面板「我」那一桶与引擎署名必须同串，见 dev-board#377）。别为这件事去 `reloadFromBackend` —— 那会丢掉用户未保存的编辑。
- 回归：`npm run test:lowa-redline-author`（真引擎无头，`tests/lowa-e2e/redline-author.mjs`，12 项：空名字 → 兜底作者、只改署名不动文档、补发后新修订署用户名、`__agent` 切换仍在同一条命令内）；宿主接线 `tests/project-home/libre-redline-author.test.mjs`，纯函数 `tests/lowa-unit/editorAuthor.test.mjs`。
- **`export_document` 必须临时切成内联「全部修订」再导**（`withInlineMarkupForExport`，原 `withMarginOff`，dev-board#367 真机探针 + #368 三态）：ShowChangesInMargin=true 时删除文本被并出版面，docx 导出器却按并合后的正文套修订区间——字符级替换（删「乙」插「丁」）导出成「丁」被删、「乙」消失，多段文档还会把别处的插入标成删除；重新打开 / Word 里看到的修订是错的，且自动保存、版本记录、对比全走这条导出。只关不 `refresh()` 仍错位（探针 R2），导完要恢复用户原来选的显示态再 `refresh()` 一次。**最终稿（`final`）的 docx 不再临时恢复显示（dev-board#2237：会把页面滚到光标），改由客户端去掉 `w:revisionView`，见三态一节；其它格式照旧恢复**——隐藏态可能随 `settings.xml` 的 `w:revisionView` 写进 docx，别人在 Word 里打开就看不见修订。**函数头必须 `if (!isWriterDoc()) return fn();`**（见上一节最后一条：漏了这个守卫会把 Impress 导出后的重新打开搞崩）。e2e 组 31 锁住导出→重开的修订与正文一致（该组自己显式切到页边跑），组 32 锁住最终稿导出件里 `w:ins`/`w:del` 与内联导出一条不差、且 `settings.xml` 里没有 `w:revisionView`（真机实测：本引擎两种模式导出的 `w:ins`/`w:del` 计数一致，`settings.xml` 里从来没写过 `w:revisionView`，包装是兜底不是补漏）。
- **`.uno:InsertAnnotation` 必须在 RecordChanges 关闭下派发**（`withRecordChangesOff`，`add_comment` / `add_comment_at_selection` / `reply_comment` 三处）：修订记录开着时引擎把批注字段本身记成一条空文本插入修订（说明字段「已添加批注」），导出成包着批注标记的 `<w:ins>`——Word 里是一条作者 AI WorkDeck、正文为空、时间与真批注相同的幽灵气泡；审阅面板也多一张「插入（空）」卡。关掉派发不影响批注的区间标记 / 作者 / 内容（探针 Q5）。`set_comment_resolved` 走 API 属性，不产生修订。
- **建证据链同样在 RecordChanges 关闭下写 `HyperLinkURL`**（`set_selection_hyperlink`，教程反馈 75，dev-board#1713）：修订开着时 API 设超链接会记一条 Format「属性已修改」修订，**会话内 `list_revisions` 看不到、导出 docx 重开后才显形**（lowa-e2e `link-record-changes.mjs` 实证；断言修订前正文要在修订关闭时写好，落在插入修订里的属性变化会被并进那条插入）。`bookmark_selection` 实测不产生修订。建链后视图光标收到链接末尾。
- **链接末尾接着打字不沿用链接样式**（教程反馈 82）：UNO `insertString` 不扩张 INetFmt（URL 不跟），但 docx 往返后链接文字带「Internet link」**字符样式**这条普通属性，新字会继承成蓝色下划线。`insert_at_cursor` 在 `replaceSelection`（用户手打）且光标正好在链接末尾时，对刚落的字 `setPropertyToDefault('CharStyleName')`（同一撤销组、修订关闭下）。**不要顺手写 `HyperLinkURL=''`**：会在 docx 里留下空链接，重开后反把这几个字染成链接样式。
- **装载时的修订开关（dev-board#1910）**：`load_document` 默认 `RecordChanges=true`（retarget 与 0 字节空白分支同口径），只有宿主传 `recordChanges:false` 才关——`LibreOfficeEditor.loadDocument` 用 `utils/ownBlankDraft.js` 判「当前用户自己从空白新建的 Word」（`metaJson.origin=blank` 由 `ProjectFileController.createFile` 在不带 fileSize 的 docx 新建时记，`file.userId` 等于当前用户）。原生候选面不强开修订，未改。
- **装载后清 modified**（教程反馈 15）：`load_document` 的 retarget 对 Writer 做 RecordChanges/显示模式/锚点清场，模型因此 `isModified()=true`；此后任何纯视图命令（`set_chrome`/`set_view_options`）的 modify 广播都过了 `isModified()` 那道筛子、在 ready 后到达宿主 → 只打开就「更改待保存」。retarget 末尾 `setModified(false)`。PPT/Excel 实测装载后本就不是 modified。回归 lowa-e2e `open-not-dirty.mjs`（Word×2/PPT/Excel）。
- **原生批注窗口会截获后续派发**（R3/S4，dev-board#1105 正式版回放补证）：直接 `.uno:InsertAnnotation` 后，视图光标可能失效；连续批注也会落成空内容点批注，不能继续沿用「再加批注不受影响」的旧判断。`add_comment` 现在在选区前直接将 `ViewSettings.ShowAnnotations` 设为 false，插入后再设 false 关闭引擎自行打开的批注窗口，最后恢复用户原值；显示变更走 `withViewOnlyChange`。不用 `ShowNotes`（错误属性名），也不用 `.uno:ShowAnnotations` 盲切（原生批注 shell 下不可靠）。只在新增实体内容、作者、原生起点和完整附着文字均匹配时返回成功；批注字段尾部多一个零宽标记，不能按原生 end 与书签 end 相等来判范围。`npm run test:lowa-comment-batch` 用仓内合成 DOCX 夹具回放，核对显示/隐藏两态、逐条内容→id→DOCX 真区间、保存重开，以及原正文和全部修订文字/作者保留。人工选区批注和回复入口本次未改，不扩大声称它们已通过连续调用验证。
- **批注边栏宽度与锚线在引擎里没有配置项**：宽度 = 缩放比 × 1.8 px 硬编码（`sw/source/uibase/docvw/PostItMgr.cxx` `GetSidebarWidth`，60% 缩放 ≈ 108px），r4 引擎注册表里只有 `ShowNotes`/`ShowChangesInMargin`，没有任何 Sidebar/Notes 宽度键；锚线由 `AnchorOverlayObject` 恒画（`AnnotationWin2.cxx` `SetAnchorState(All)`），只有「隐藏全部批注」时才退成三角。适合页宽会把边栏算进页宽（`viewmdi.cxx` `SetZoom_` 在 `HasNotes && ShowNotes` 时 `AdjustWidth(GetSidebarWidth)`）。要更宽只能改缩放，或在自建引擎里改这个系数重烧。
- **ShowChangesInMargin 依赖自建引擎 ≥24.2.8-zhcn-r3**：原生 LO 把页边删除文本画在锚点所在 frame 左侧，表格内 frame=单元格会叠画左邻格正文；r3 焙入 frmpaint.cxx 表格锚点补丁（`desktop/lowa-build/patches`，锚 FindTabFrame 整表左缘）后才能开。页边模式非纯视图设置：开=删除文本移入 redline 对象（getString 可取、正文不含），关=留正文流且 redline getString 抛异常——debug_revisions 已带 RedlineText/区间双路取回，两种模式都能读。已知残留局限：同一表格行多格删除会在页边同 Y 相互叠（上游按行画、无跨格协调）。批注侧栏与此设置无关。**这个开关现在是「修订视图三态」的一半**，直接调 `ctrl.getViewSettings().setPropertyValue(...)` 的新代码一律改走 `applyRevisionView()`，见上一节。
- **`list_revisions` / `list_comments` 回传的 `paraKey`/`start`/`end` 是同一坐标系**（dev-board#377，批注↔修订关联的地基）：`paraKey` = 正文段落枚举序（`rangeLocator()` 走 `paraIndex` 缓存二分定位，O(log n) 次 `compareRegionStarts`），`start`/`end` = 区间两端在该段落内的字符偏移，**先按位置排好再算**（`RedlineStart`/`RedlineEnd` 是 mark/point 不是左右端：在选区上替换产生的修订 Start 落在**右端**，不排序的话偏移整体错一个区间长度、删+插也判不出相接，Q25 真机实证），取的是**正文流宽度**——页边模式下删除型是零宽 `start === end`，那是正常结果不是取失败。表格单元格 / 页眉页脚里的区间跨 story，`compareRegionStarts` 抛 IllegalArgumentException → 回 `paraKey: -1`，宿主据此**不做关联**（宁可不挂，不猜）。判定本身不放 worker 里，放宿主纯函数 `utils/reviewGrouping.js`（好写单测）。
- **修订面板读取性能（dev-board#1136）**：完整清单保留段落摘要及定位，不能用 `locate:false` 替换面板读取。单次同步 `list_revisions` 缓存正文代理、段落边界及摘要；确认属于正文后复用私有cursor，每次先清旧选区，不碰视图光标；缓存绑定段落索引，索引重建即清空，不跨命令/编辑/文档保留。正文范围长度可复用本次实际读取的正文文本长度；隐藏删除的 `RedlineText` 长度不能充当正文流宽度。`test:lowa-review-list-performance` 使用有头真实引擎的500条修订、正文/表格及3条批注，覆盖 all/balloons；`REVIEW_SNAPSHOT_OUT` 保存合成元数据，`REVIEW_SNAPSHOT_BASE` 显式开启与旧实现逐字段对比。跨段/页眉回退及缓存失效另由 `review-list-locator-cache.test.mjs` 守。
- **审阅面板原语的光标摆位是硬约束，且跟着显示模式走**（`resolve_revision` / `selectRedlineRange`，真机逐个试出来）：插入型修订必须**跨选**整个 redline 区间才被 `.uno:AcceptTrackedChange` 命中（两种模式都一样）；删除型**只在页边模式下**必须**塌陷**到区间起点（那时删除文本不在正文流，跨选反而打空），**内联模式（现在的默认）下删除文本就在流里，同样必须跨选**——沿用塌陷会「引擎未命中该条」。摆错不报错——dispatch 静默失效甚至凭空多一条空插入修订，所以处置一律用 redline 条数变化复核，别信 dispatch 的返回。
- **批注删除三个前提**（`delete_comment`）：`.uno:DeleteComment` 必须带 `Id`（批注的 `Name` 属性）；文档必须**可见**（Hidden 打开的文档没有批注窗口，按 Id 找不到）；已解决（Resolved）的批注要先取消解决态。API 路线 `dispose()` / `removeTextContent()` 在有些上下文里是「不抛异常也不生效」的假成功，不能据其返回值报成功。
- e2e 探针换文档（`debug_fresh_document`）要跟着生产 retarget 做 `showDeletionsInMargin()`，否则后续断言跑在行内语义下；组 18 还需 `{visible:true}`（批注删除依赖注释窗口）。
- webview/uni 存储格式坑与宿主侧 e2e 配方见 lowa-keepalive 记录（PR#159）。
- **预热备胎是同一个 LibreOfficeEditor 组件（file=null）**：任何在组件树/DOM 里"找编辑器实例"的探针（如 desktop-e2e FIND_EDITOR）必须过滤 `file` 非空，否则命令打在隐藏空白备胎上、样样"成功"但真文档纹丝不动。备胎未激活用 visibility 隐藏（绝对定位占位），不能改 display:none——引擎要在有尺寸画布里 boot。

## 样式画像原语（dev-board#111，office_thread.js）

HOUSE 不再是常量：`buildHouse(profile)` 从画像 JSON 派生写端常量表（字体/字号/段落规格/标题各级规格/表格边框与表头/目录标题），`ACTIVE_PROFILE` 默认 = `self.HOUSE_DEFAULT_JSON`（`house-default.js` 经 `Module.uno_scripts` 在 zeta.js 之后、worker 之前载入，`zetaOfficeBoot.js` 的 `houseProfileUrl` 选项；缺席时 worker 退到硬兜底并在 bootDoc 记日志）。`applyHouseChar/applyHousePara/styleTableStandard/streamParagraph/apply_house_style` 全部只读 HOUSE。单位换算 `profLenPt`：pt 直出、chars 按所在块字号、lines 按字号 x 1.2（与后端 `Units` 同口径）、mm/cm/twips 直换。

| action | 参数 | 说明 |
|---|---|---|
| `set_style_profile` | `{profile}` / `{reset:true}` | 校验 `schemaVersion`（只认 1）、`profileMergeInto`（同 Java `StyleProfile.mergeInto`：对象递归、headings 按 level 合并、其余整体替换）到 house-default 之上，重算 HOUSE。只改 worker 状态不碰文档。返回 `styleProfileSummary()` |
| `apply_style_profile` | `{scope: document\|selection\|styles-only}` | 先 `applyProfileToStyles()` 改 `Standard`/`Heading 1..6`/`Table Contents`/`Table Heading`/`Contents Heading` 定义，再按 scope 走 `applyHouseToDocument(p,{trueLevels:true})`（标题按真实 OutlineLevel 取各级规格）/ 选区内段落 / 不碰正文。分批 500 + progress + 取消，`truncated` 只在取消时 true |
| `insert_toc` | `{levels, title, position: cursor\|start}` | `com.sun.star.text.ContentIndex`（CreateFromOutline、Level=shortAny）insertTextContent 后 `update()`；缺省 levels/title 取画像 `toc`。主标题（流式 `#` 首段）不带 OutlineLevel，不进目录 |
| `set_page_setup` | `{width, height, orientation, margins:{top,bottom,left,right}}`（mm） | 页面样式 Width/Height/IsLandscape/XxxMargin（1/100mm）；给 orientation 时按它校正宽高顺序。返回读回值 |
| `edit_header_footer` 扩展 | `pageNumberPattern`、`fontName/fontNameAsian/fontSize` | `{PAGE}`→`TextField.PageNumber`(SubType CURRENT)、`{NUMPAGES}`→`TextField.PageCount`，NumberingType 用 `shortAny(ARABIC)`；接在 text 之后，text 可省 |
| `format_selection` 扩展 | `fontNameAsian` | 只设 `CharFontNameAsian`（`fontName` 仍三项一起设，先 fontName 后 fontNameAsian） |
| `format_table` 扩展 | `borderColor/borderStyle(single\|double\|dashed)/outsideBorderWidthPt/insideBorderWidthPt/headerFill/repeatHeader/columnWidthsCm` | `applyTableBorders(table, spec)` 内外线分开；`headerFill` 落首行 `BackColor`（none=-1）；`repeatHeader` = `RepeatHeadline` + `HeaderRowCount` |

地雷：
- `apply_house_style`（旧 doc_apply_standard_format）保留改造前口径：非主标题的标题一律按**二级**规格（= 正文款加粗），只有 `apply_style_profile` 按真实级别取画像。house-default 一级是 16 磅粗居中，别把 apply_house_style 改成真级别——会把既有文档里所有 Heading 1 段放大居中。
- 流式续写里的 `#`（非主标题）也按二级规格落（OutlineLevel 仍记 1），理由同上。
- **本引擎（zh-CN r4）按列设宽做不到**：`new css.text.TableColumnSeparator` 与「读回 `TableColumnSeparators` 改 Position 再设回」都抛 `unregistered UNO type`（WASM 桥没注册该结构），`columnWidthsPercent` 从一开始就是死路（e2e 组 29 实锤）。worker 返回「当前编辑器引擎不支持按列设宽」的明确拒绝，e2e 锁住这条；引擎支持了那条会红，提醒把能力加回工具描述。
- `set_style_profile` 是 worker 级全局状态：e2e 组 29 末尾必须 `reset`，否则后续组/复用 worker 的断言全按测试画像跑。
- 改样式定义（`applyProfileToStyles`）要包在 `lockModel/unlockModel` 里，否则每个属性写入都重排版一次。

## EvidenceLink 书签原语（dev-board#103，office_thread.js）

书签名 = linkKey（`EVID_<ULID>`，只含 `[A-Za-z0-9_]`），底稿关联挂在命名书签上跟着文字走。五个 host-initiated action（已入 `EDITOR_ACTIONS` 白名单；失败一律 `bmFail()` 双字段 error+message）：

| action | 参数 | 返回 |
|---|---|---|
| `bookmark_selection` | `{name}` | `{success, name, text}`；空选区 / 非法名 / **重名精确拒绝**（不像 `insert_link_with_bookmark` 那样加 `_n`） |
| `get_bookmark_context` | `{name}` | `{success, exists, text, sectionPath, sectionTitle, paragraphIndex}`；不存在是 `exists:false` 不是失败 |
| `check_link_anchors` | `{names[]}` | `{success, items:[{name, exists, text}], truncated}`；单次 ≤200（超出截断并置 `truncated:true`），宿主分批 |
| `adopt_legacy_links` | `{}` | `{success, adopted:[name], skipped, skippedInvalid}`；先对整条 URL decodeURIComponent（最多两层）再匹配 `filelink?k=<key>`（到 `&`/`#` 止），生产形态 `open?u=encodeURIComponent('checkba://filelink?k=…&projectId=…')` 取到的 key 恰等于原 key；key 含 `[A-Za-z0-9_]` 以外字符（如后端兜底 `lk_<UUID>` 带 `-`）**不改写、计入 `skippedInvalid`（按去重 key 计）**；逐目标 try/catch，单个坏 run 只 `skipped++`；幂等 |
| `goto_bookmark` | `{name}` | `{success, name}`；`anchorRange` + `selectVisibly`，不借 `set_selection`（它只认 `__ai_anchor_*`） |

真机实测结论（lowa-e2e 组 27，2026-08-21）：
- **书签覆盖的文字被整段删除后，LO 连书签一起删掉**：`check_link_anchors` 回 `exists:false`，不会留空点书签。宿主判 orphan 仍用「`!exists || text===''`」双口径（text 为空是防御）。
- 书签内部插字会扩张书签；**正好在书签末端插入不扩张**（e2e 要先 `collapse_selection end` + `move_cursor left` 再插）。
- 书签经 docx export/load 往返存活（文字含后插的字）。
- `adopt_legacy_links` 不能把 TextPortion 直接喂 `insertTextContent`（抛 IllegalArgumentException），要 `createTextCursorByRange(start)` + `gotoRange(end, true)` 在正文上造区间游标；且先收集目标再插书签，枚举中改段落会让 portion 枚举失效。
- `headingChainOf` 用 `XTextRangeCompare` 定位段落，表格单元格内的书签跨 story 比较会抛 → `sectionPath` 空、`paragraphIndex -1`（P0 接受）。

**`__ai_anchor_*`（AI 定位锚点）与 `EVID_*` 的寿命相反，别混为一谈**（K9 锚点错位，2026-09-22 真机实证，lowa-e2e 组 35）：`EVID_*` 是**要存进 docx 的**长期关联，`__ai_anchor_*` 是 `find_text_locations` 为一次对话临时造的定位句柄。
- **LO 对重名书签不报错，静默改名**：`bm.setName('__ai_anchor_1')` 后 `insertTextContent` 到一份已有同名书签的文档里，新书签被引擎改成 `__ai_anchor_1 副本 1`（zh-CN 引擎实测，名字随语言包变）。`anchorBookmark()` 原先返回**申请的**名字而不是 `bm.getName()` 回读的真名，`anchorRange()` 于是解析到那枚**旧**书签——真机表现就是 find 报对了正文首段、紧接着的 `set_selection` / `insert_at_cursor` 落到文末签章页里重复出现的同名标题上（证据 `~/aiworkdeck-qa/reports/ai-chat-audit-2026-09-22/ui/t3.json`）。**任何按名字建书签的新原语都要回读引擎给的真名**（`bookmark_selection` 走 `hasByName` 精确拒绝那条路，不受影响）。
- **同名从哪来**：锚点书签跟着 docx 存盘（上一条已实证书签经往返存活），自动保存每隔几秒就写一遍；而 `anchorSeq` 是 worker 级模块变量，**每开一个 webview 都从 0 重来**——新会话的第一枚锚点必然与上一次留下的 `__ai_anchor_1` 撞名。现在 `load_document` 的 `retarget` 里 `dropAiAnchors()` 把全部 `__ai_anchor_*` 清场（`clear_anchors` 与它共用同一份实现）：换文档后上一份文档的 anchorId 本来就全部失效，没人能合法引用它们，顺带也不再往用户的 docx 里攒垃圾书签。**别把这条清场挪到 `export_document` 上**——那会把会话中途还活着的锚点一并摘掉。

## 三方合并的引擎原语（dev-board#630/#632，office_thread.js）

律师版三方合并的引擎半边：后端算出「哪几处两边都动了、另一侧该怎么重放」，引擎把它做成一份
**可编辑、两位作者署名分明**的合并比对稿。领域契约（单元键、`plan`/`baseUnits` 的来路、尾注怎么写）
见 version-control.md 的「三方合并与逐段溯源」，这里只记引擎这一侧。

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
（见 version-control.md 的「版本身份小条」）；两条原语本身是引擎公开 API，`lowa-e2e` 组 34 有用例，不要当死代码清掉。

**`build_merge_draft` 的链路**（顺序是硬的；台账 B13 起，详见 version-control.md「待处理修订」）：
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

## 文档 Generator 元数据（可溯源性设计规范附录 B4）

保存出去的 docx/xlsx/pptx 在 `docProps/app.xml` 的 `<Application>` 里写 `AI WorkDeck <version>`（Word / WPS / LibreOffice 都写这个标准字段，我们此前是唯一不写的）。**只写产品名与版本，不写作者/单位/机器名**；开关 `document.generator.enabled` 缺省开，设置页「文档属性」一栏可关（交付前要 scrub 元数据的律所用）。

- **引擎 API 改不到这个字段**（2026-09-09 真机探针，24.2.8-zhcn-r4，三种试法全否）：`getDocumentProperties()` 上**没有** `setGenerator/getGenerator` 方法（zetajs 把 `Generator` 暴露成属性）；属性写法 `dp.Generator = '...'` **写得进也读得回**，但导出件的 `<Application>` 纹丝不动，仍是 `ZetaOffice/24.2.8.0.beta1$Emscripten_x86 LibreOffice_project/<buildid>`；`UserDefinedProperties.addProperty('Application', …)` 只多出一个 `docProps/custom.xml`，标准字段照旧。结论：oox 导出器硬写 `utl::DocInfoHelper::GetGeneratorString()`。**别再试 API 路线**，引擎哪天改了 lowa-e2e 组 32 第 5 项的「基线」那条会红。
- 实现在**宿主侧**：`frontend/src/utils/docxAppProps.js` 的 `stampApplication(bytes, application)`（async——引擎导出的条目全是 DEFLATE、带 data descriptor，读 app.xml 要 `DecompressionStream('deflate-raw')`），只换 `docProps/app.xml` 这一个条目（新条目 STORED、自算 CRC32），其余条目的本地头与数据**逐字节原样拷贝**、只重写中央目录偏移；ZIP64 / 非 zip / 没有 EOCD / app.xml 里没有 `<Application>` 元素（**只替换不插入**）/ 自检不过——**一律原样返回入参**。不引 jszip：那会把整包重压一遍，大文档在保存路径上不可接受。
- 接线：`LibreOfficeEditor.saveDocument` 在 `uploadBytes` 之前调 `stampGeneratorMetadata(u8)`，开关与串从 `GET /api/document/generator/settings` 取一次、`utils/documentGeneratorSetting.js` 按会话缓存（**读失败不入缓存**，后端刚起来那几秒读不到是常态）。打标链路任何异常都退回导出原字节，绝不影响保存。
- 覆盖边界：lowa-e2e 跑的是 dist 的 editor-main.js，**打标那一步经不过来**——纯函数由 `tests/lowa-unit/docxAppProps.test.mjs` 守，宿主接线由 `tests/project-home/libre-save-generator-stamp.test.mjs` 守（删掉 saveDocument 里那一行即转红），真产物+真引擎回读由 lowa-e2e 组 32 第 5 项守。
- 后端 POI 落盘路径同口径：`DocumentGeneratorStamp.apply(doc, documentGeneratorSettings)` 一行，已接 SensitiveService / MeetingRecordingService / LitigationTimelineTools / DdExportService(xlsx) / DocumentEditTools(xlsx)。**docx4j 的两条路径（`doc_start_stream` 建空白 docx、DdExportService 的 markdown→docx）没接**——docx4j 不走 POI 的属性 API，且前者随即由编辑器接管保存、自然会被宿主打上。

## 验证

- 装载失败分类 / relay 超时自愈判据 / 探活预算：`cd frontend && npm run test:lowa-unit`（node --test，不需要引擎；`tests/lowa-unit/editorLoadFailure.test.mjs`）。
- Esc / 原生 chrome 回归：`npm run test:lowa-escape-chrome`（真引擎，`tests/lowa-e2e/escape-chrome.mjs`）——Esc 之后顶层窗口仍与画布同尺寸、Esc 仍取消选区、光标进表格单元格不冒 `tableobjectbar`、画布聚焦时 Backspace 恰好删一个字（防「引擎也在处理 DOM 按键」的双改）。候选可见时的键盘归属由 `npm run test:completion` 里的 `tests/completion/key-routing.test.mjs` 守（jsdom，真覆盖层 + 真补全模块）。
- 核心回归：`cd frontend && npm run test:lowa-e2e`（真引擎 puppeteer-core 无头，35 组人机模拟，2026-09-22 基线 588 步（组 35「锚点错位」12 步，见上「EvidenceLink 书签原语」末的 `__ai_anchor_*` 寿命一节）——组 34 是三方合并那一组，`build_merge_draft` / `merge_take_other` / `sheet_get_active_cell` / `slide_get_current`，夹具由 `tests/lowa-e2e/fixtures/merge/gen.mjs` 现造；前置 `npm run build:zetaoffice` + `node ../desktop/scripts/fetch-lowa-assets.js` 或设 LOWA_ENGINE_DIR）。
- 修订视图三态的接线契约（白名单 / 三态命令序列 / 换文档复位）：`npm run test:revision-view`（node --test，不需要引擎）。
- 修订署名（空 authorName → 引擎兜底「未知作者」/ 只改署名不动文档 / `__agent` 同命令切换）：`npm run test:lowa-redline-author`（真引擎无头，`tests/lowa-e2e/redline-author.mjs`）。
- 滚动稳定性（dev-board#604）：`npm run test:lowa-scroll`（真引擎，`tests/lowa-e2e/scroll-stability.mjs`）。真滚轮滚到第三页后逐条打只读命令（`get_review_context` / `get_completion_context` / `__agent` 读取 / 客体页自发的 180ms 刷新），断言 `get_review_layout().view.top` 一动不动；每步前先断言视口确实已离开文首，防空断言。同一组后半段管**横向**稳定性（dev-board#725）：光标放进带 `<w:del>` 的段落，40 次只读取上下文后 `view.caretX` 必须一个值都不变，再逐字键入 3 次核对「打完字紧接着读」不把光标拽走；末尾把修订全接受，复核无修订文档整段跳过守卫后语义与光标都照旧。防空断言：先断言该段内联正文里真看得见被删的旧字。
- 审阅装订线宽度不抖（dev-board#725）：`npm run test:lowa-review-gutter`（真引擎，`tests/lowa-e2e/review-gutter.mjs`）。300 段 / 120 条修订 / 零批注的夹具在默认内联视图下边打字边读 5 秒，`get_review_layout().sidebarWidth` 的取值集合大小必须为 1（且为 0）。防空断言：第一次读拿到几何的条目必须少于修订总数，否则测不到「未排版」那一档；同时断言此时 `truncated` 为假（内联视图不缺卡片，dev-board#1903）。
- 写作词库采集（dev-board#725）：`npm run test:writing-caret`（真引擎），另跑一档 `LOWA_E2E_DPR=1.25 npm run test:writing-caret`。它从真实正文抽出机构/人名/法规候选，是 `seedDocument` 唯一的端到端护栏——`mode === 'all'` 那道闸在的时候它是红的。
- 原生光标几何（dev-board#725）：`npm run test:lowa-native-caret`（真引擎，`tests/lowa-e2e/native-caret-dpi.mjs`），DPR 1 / 1.25 / 1.5 / 2 × 缩放 100%/194%，每档 20 次 `get_cursor_rect` 都要拿到 `nativeCaret`。单档复跑设 `LOWA_E2E_DPR=`。
- 表格单元格里的键入（dev-board#627）：`npm run test:lowa-table-retype`（真引擎，`tests/lowa-e2e/table-retype.mjs`）。显示方式（内联/气泡）× 删除路径（逐次 Backspace / 带选区一次删）× 输入路径（`insert_at_cursor` / CDP 真 IME 提交）八组，外加未删改的单元格直接键入与回车、正文对照组。每组两头都判：新字既要进单元格文本（`table_read` 比打字前**多出**这几个字，光看「包含李楠」会被行内视图里划掉的旧字骗过），又要真画在单元格里（文档按 200% 显示后数光标带的深色像素；100% 下一个汉字只有十来个像素，和插入符一个量级分不开）。无头 Chrome 第一张截图可能是空白画布，所以每次测量先丢一张热身。末尾还有一轮 Tab：走覆盖层真实 keydown（`page.keyboard.press('Tab')`，输入框已聚焦），断言 A1 →Tab→ B1 →Shift+Tab→ A1、两格都不含 `\t`，再回正文确认 Tab 仍插制表符。`forward()` 即发即忘，所以判定要轮询 `get_ui_state().selection.cellName` 而不是等回包。
- 大文档性能：`npm run test:lowa-big`（同一套启动件 `tests/lowa-e2e/_boot.mjs`；端口被别的 worktree 占着时设 `LOWA_E2E_PORT`）。
- 涉桌面壳/webview：`npm run test:desktop-e2e`（弹 dev Electron 窗口，验证保存落盘链路）。
- 全应用：`npm run test:app-e2e`。改编辑器三件套（原语/白名单/worker）必跑 lowa-e2e。

- 离开工作台/退出登录前，`flushDirtyEditors` 逐个保存后必须同步重扫当前 Office/文本注册表；保存 B 期间重新编辑 A、原本干净实例变脏、或新注册实例变脏都应阻止导航（`flush-dirty-editors.test.mjs` 时序用例），不能只相信每个实例刚保存时的状态。
- 文本标签关闭同样必须检查 `flushSave` 返回值及最终 dirty/saving；失败仅提示原有重试入口并保留标签。`PlainTextEditor.flushSave` 不得吞掉 `save()` 的 false，也不能在保存期间新增输入后报全已保存。

## AI 审校（dev-board#547，形态改造 #723/#724，命名与开关归属 #749）

**两层，开关只管上面那一层（#749 维护者拍板）**：不花钱的规则检查（结构、编号、交叉引用、算式、证件号码）**始终静默跑**，没有开关；「AI 审校」在停笔后自动跑、扣 Credits、可以关。产品名统一为「AI 审校」/ "AI Review"（与「审阅」= 修订批注面板区分），审阅面板第五个标签、浮球、桌面菜单、命令表全用这一个名字。

`inlineReviewHost.js` 读当前 Writer 正文快照，修改后 **2.5 秒**防抖调 `/insight/review`（`deep:false`）。`deep:true` 有两条路：面板/浮球菜单的「立即 AI 审校」，以及**规则检查跑完后排的自动那一次**（`scheduleAi()`）。会话与 worker revision 双围栏拦住迟到结果；修改、换文档、销毁立即失效。同用户开关同步，独立于写作补全开关。默认计时器用箭头包装调用，不能以 `{set:setTimeout}.set()` 调浏览器原生函数（Illegal invocation，Node 单测捕获不了）；真实浏览器测试覆盖启动与销毁。

`zetaOfficeInlineReview.js` 是不落盘的 guest DOM，**只剩两件东西**（#723/#724 之前那个 380px 的 `.awd-ir-panel` 已删除——它压着正文且关不掉）：
- `.awd-ir-ball` 浮球（#749 起是一颗药丸：`.awd-ir-open` 主体 + `.awd-ir-more` 的 ▾，菜单 `.awd-ir-menu` 三项「开/关 AI 审校」「立即 AI 审校」「收起到边缘」，都是真 `<button>`，Esc 关闭并把焦点还给 ▾）：图标 + 未读计数，可拖、松手**靠边吸附**、位置持久化。**浮球不随开关消失**——开关长在它身上，藏了就没地方再打开；只有会话结束（`status:'disabled'`）才整个不挂。**「收起」是贴边、不是隐藏（dev-board#866）**：原先「隐藏正文浮球」之后唯一的找回入口在右栏面板里，面板关着的人找不回来。现在 `hidden:true` 偏好（协议字段与存储键沿用，老用户藏过的直接变成贴边）的表现是浮球本体不挂、在它所在那一侧的边缘留一截 `.awd-ir-dock` 把手（真 `<button>`，16x48，hover 变宽；左侧 `left:0`，右侧 `right:18px` 让开引擎纵向滚动条；纵向对着浮球中线，没拖过就在默认左下），点把手发 `preferences {hidden:false}` 展开回原位；收起态行旁 chip 一起安静，计数只在把手的 title 里。右栏「AI 审校」页顶栏同一个开关，文案 `collapseBall`/`expandBall`。**位置存 localStorage 不是 sessionStorage**——客体页每开一份文档就是一个新 webview（sessionStorage 每次重来），而浮球摆在哪是跨文档的本机习惯（同 `awd_sidebar_collapsed` 口径）；键仍是宿主下发的 `layoutKey`（`awd_inline_review_layout_<hash(userId)>`，按用户不按文件，不带文档内容）。拖动有 4px 阈值，拖完那一下的 `click` 不算点击（否则每次拖完都会顺手打开面板）。
- `.awd-ir-chip` 光标旁标记：保留原样（当前段落有几条）。

点浮球主体或点 chip 都只发一条 `inline-review-request {action:'open-panel'}`，由宿主打开右栏审阅面板并切到「AI 审校」页；客体页不再自己画清单、不自己发 `deep`/`preferences` 之外的任何东西。浮球三态：AI 跑着 `.busy`（title「AI 审校中」）/ AI 关着 `.off`（title「AI 审校已关闭（规则检查照常）」，**计数照显示**，规则那一层还在跑）/ 自动被额度·限流·模型·地域停掉时 title 直接说原因。**藏浮球（`hidden:true`）时正文里一个字都不挂**——「已关闭」的提示本身就是打扰。IME/编辑/滚动立即隐藏旧定位；**LOWA boot 每秒发同尺寸 synthetic resize，不能因此清掉提示；只有视口或 canvas 几何变化才失效**。不抢 Tab；候选菜单打开时只让 chip，不动浮球。

清单在宿主：`components/InlineReviewPanel.vue` + 外置 `inline-review-panel.scss`（壳-芯分法同 EvidencePanel），挂在 `ReviewPanel.vue` 的**第五个标签「AI 审校」**（key `chk` 与 i18n 键 `editor.review.checkTab` 都没改，`v-show` 常驻以便标签显示计数；`inlineReview` prop 为 null 时整个标签不出现）。分类固定为全部/待补充/一致性/格式与号码/AI 审校，**计数恒按未筛选全量算**；判定全在纯函数 `utils/inlineReviewGrouping.js`（`bucketOf`/`filterByBucket`/`countByBucket`/`visibleFindings`/`isFresh`/`isLocatable`/`isApplicable`），**guest 与宿主共用这一份**——各写一份的话浮球上的数字和面板里的条数会对不上。定位走 `goto_review_range`、采用走 `apply_review_edit`（都由面板直接发给 executor），**禁止 `find_text_locations`**（会把书签写进 docx）。正文一改宿主就把 findings 清空（旧坐标不可信），面板**保留上一轮清单**并标「等待重新检查」+ 禁用定位/采用（清单整片消失再冒出来，律师会以为问题自己没了）。

开关（**默认开启但安静**，不是默认关）：**工具栏上已经没有「审校」按钮了**（#749 撤掉，`toggle-inline-review` / `inlineReviewOn` / `inlineReviewAvailable` / `toolbar.inlineReviewShort` 一并删除，别再加回去——开关要和它控制的东西待在一起）。入口只剩三个：浮球的 ▾ 菜单、审阅面板「AI 审校」页顶栏、命令表 `doc.aiReview`（`wb:toggleAiReview` → `LibreOfficeEditor.menuToggleAiReview`，`menuState()` 上报 `aiReview`）。

**偏好换了新键 `awd_ai_review_<userId>`**（用户级、跨标签共享，**不按 fileId 拆**），值是 `{ai, hidden}`：`ai` 只管 AI 那一层（关掉之后一次模型调用都不发，规则检查照跑）；`hidden` 只管浮球。旧键 `awd_inline_review_<userId>` 的 `enabled` 语义是「连规则一起关」，对不上，所以**只在新键缺席时读一次做迁移**，且只认一个方向：`enabled:false` → `ai:false`。**绝不替一个明确关过这功能的人重新打开一条要花钱的链路**；关着这件事在浮球 title 与面板开关上都写着，不是偷偷关的。`layoutKey`（浮球位置）没改，仍是 `awd_inline_review_layout_<hash(userId)>`。

自动触发（`scheduleAi()`，三道闸缺一不可，改之前先想清楚每次自动跑都在花用户的钱）：①停笔 `AUTO_AI_IDLE_MS = 20s`（规则那一层是 2.5s，它不花钱）；②两次**自动**之间至少 `AUTO_AI_MIN_GAP_MS = 3min`（只有空闲判据的话，边写边停每 20 秒就是一次整篇调用）；③**正文哈希没变就不跑**（`deepHash === cachedHash`，与 #724 那条快照哈希同一把尺子）。另外 `!ai / !active / !writable / deepBusy / autoBlocked` 任一成立都不排。只有规则检查成功跑完那一处调 `scheduleAi()`——AI 失败了不在原地自动重试，要等正文真的又变、规则再跑一轮。`AUTO_AI_BLOCKING`（`DEEP_QUOTA` / `DEEP_RATE_LIMITED` / `DEEP_MODEL_UNAVAILABLE` / `DEEP_REGION`）出现即置 `autoBlocked`，本会话不再自动跑，手动按钮仍在。

**送的是整篇，不是增量**：同一条 POST 里的规则检查是跨段落的（交叉引用、前后数量、算式），只送改动段会让它们算错，而返回的 `findings` 是整份清单不是补丁——增量要动后端的检查口径，不在 #749 范围。按 `insight.chunk-chars=10000` 估，整篇 50 页中文合同约 3-5 个 chunk、每 chunk 上行 ~7k tokens。

降资源三项（#724）：①`host.setActive(bool)` —— 只给当前激活（可见、非 `.libre-standby`）的实例跑，后台标签不发请求、连显式 `deep` 也拒绝，切回来若正文已变补一轮；宿主由 `LibreOfficeEditor` 的 `active` prop 驱动（project-overview 三处渲染点各自传与 `libre-standby` 同源的判据）。②全文快照哈希未变（与上一轮逐段逐字相同）不重发 POST，直接复用上一轮结论发布（格式改动/切标签会让 revision 前进但正文没动）。③防抖 1.2s → 2.5s。

worker `get_document_text` 与 `get_review_context` 回 revision；`goto_review_range` / `apply_review_edit` 校验 revision、0 基段落、UTF-16 起止、完整段落和引文后操作临时 range。采用建议保留细粒度修订、一次撤销，旧结果拒绝。导出不增 revision，重载即使同文也增。`get_cursor_rect.viewData` 只返回可序列化原始值。

IME 光标定位优先用 `XController.getViewData()` 的实时分号数据与 VCL 编辑子窗坐标；该格式不是 UNO 公共字段契约，当前只对锁定的 LOWA 24.2.8-zhcn-r4 验证，解析或窗口匹配失败必须退回点击校准——但**点击是最后一条兜底，不是第一条**：`computeRect()` 每次原生读取成功都顺手把 `anchor`（实时原点偏移）按原生几何重新推出来，所以下一次窗口匹配失败时映射的是真光标几何而不是一次陈旧的点击（dev-board#725）。窗口按「可见区尺寸」在窗口树里认，期望尺寸由 twip 经实时 DPI 换算而来、与窗口自己的整数像素尺寸之间有舍入误差，**容差要随 DPI 放大**（`Math.max(2, Math.ceil(2 * dpi / 96))`，96dpi 下仍是 2，125%/150% 是 3，2x 是 5），固定 ±2 物理像素在分数 DPI 上会认不出编辑子窗。回归 `npm run test:lowa-native-caret`（`tests/lowa-e2e/native-caret-dpi.mjs`，DPR 1 / 1.25 / 1.5 / 2 × 两档缩放各读 20 次）；**注意：无头 Chromium 的 DPR 模拟在 macOS 上四档全部 0/20 失手，即原容差本来就够用，这条容差放宽属未复现的硬化，Windows 真机未验证**。VCL 窗口尺寸使用物理像素，必须用 component 的 `convertPointToPixel` 读取实际 DPI；固定 96 会使 Retina 匹配失败。worker 坐标含 component/child 偏移，宿主再补 canvas 与 container 的实时菜单高度差（隐藏菜单时为 0）；CSS 宽度比负责 DPR/缩放换算。100%/194% 长文档验证已覆盖。异步 `get_cursor_rect` 必须只允许最新请求落位，避免旧响应覆盖新光标后把补全菜单带回旧位置；缩放、滚动后的下一次输入或移动重新读取实时几何。

正文链接点击先由 worker 区分外链与内部 `#bookmark`/REF，再交宿主预览。内部目标只展示实际解析到的书签/引用文字，源文件和项目文件按当前项目、当前文档身份绑定；文档或项目切换后的迟到结果必须丢弃。分屏目标若已在来源侧后台，须先保存并移到对侧，避免文件去重逻辑把原文顶掉；不从 guest 直接 `window.open`，默认外链也统一走宿主 `open-url`。

**证据链接普通单击与拖放落点（dev-board#1887）**：本引擎里 Qt 从来不自己激活超链接——客体 `zetaOfficeLinkClick.js` 在捕获阶段把 Cmd/Ctrl 点击去掉修饰键再转给 Qt（Qt 只当定位单击），然后自己问 worker `get_hyperlink_at_cursor`。普通单击走同一条：定位后再等 250ms（让双击选词取消），只有 `isTrusted` 的真点击、且链接是证据 `filelink` 才发 `open-url` 带 `meta.plainClick`；宿主 `openDocumentLinkPreview` 记 `autoOpen`，`handleFileLinkClick` 只有一个底稿时直接 `openDocumentLinkAside`，多个仍留浮窗；普通外链/书签链接仍要 Cmd/Ctrl。拖放：客体 `drop` 先用 `zetaOfficeEvidenceDrop.placeCaretAtDrop`（无选区且是 Writer 才向画布派发合成单击，等光标挪动）再转发 `evidence-drop`；宿主对 Writer 文档传 `insertText`（`workbench.evidence.dropAnchor`），`createEvidenceLinkForSelection` 无选区时用 `insert_link_with_bookmark` 在光标处插锚点并建链（书签名必须等于 linkKey）；有选区语义不变，SDK `evidence.link` 不传 `insertText` 仍回 `no_selection`。合成单击 `isTrusted=false`，不会被当成普通单击打开证据。锚点插在落点字符处，不按词边界吸附。PPT/Excel：`get_cursor_rect` / `get_hyperlink_at_cursor` 回 not-writer/空链接，两者都不触发；PDF 预览没有拖放/链接点击接线，不适用。回归：`node --test tests/evidence/evidenceLinkActions.test.mjs tests/insight/documentLinkPreview.test.mjs`、真引擎 `npm run test:lowa-evidence-drop`（点击坐标用真点击标定 y 偏移——无头 Chrome 下真点击比 nativeCaret 换算低约 28px，固定坐标的 `test:lowa-link-preview` 因此在 r11 上第二条链接就点偏，属既有问题）。

检查范围为正文段落（不含表格、页眉页脚），单段 >15,000 字跳过并披露截断，总计 200,000 字/10,000 段/60 页。行内修订模式需切页边或最终视图。完整在线核验保留在依据窗格，打开窗格不自动调用模型或外库，点击后先保存对应文档。

验证：`npm run test:inline-review`（宿主 host 契约 + guest 形态 + 纯函数 + `wiring.test.mjs` 的接线/文案四组）、`test:project-home`（「AI 审校」标签与面板动作：`review-panel-inline-check-tab.test.mjs`）、`test:lowa-inline-review`（真引擎：浮球/chip、只发 open-panel、AI 关掉后浮球仍在、收起后边缘把手可见且真鼠标点击即展开回原位、会话结束才清场、导出件无锚点），真实桌面 `tests/desktop-e2e/writing.mjs` 走完「从浮球菜单关掉 AI → 输入正文 → 浮球出数 → 拖动 → 点开右栏清单 → 切分类」。**那份桌面用例里「没有自动 AI」的断言现在靠一开始就把 AI 关掉来保证**——留着开关的话停笔 20 秒本来就会自动跑一次，那条断言会变成不稳定的红。


### 检查点恢复的文件保存屏障（dev-board#1088）

`utils/checkpointSaveBarrier.js` 按 projectId/fileId 登记从导出开始到实际 upload promise 结束的保存 lease。prepare 同步建立屏障并等待这些 lease（不依赖 Vue refs）；reload/abort 只能释放同一 restoreId。恢复期间新登记实例使本次恢复失败；文件 generation 同时拦截恢复结束后才登记的旧预取/旧模型，成功加载当前 generation 的后端字节才解除实例失效状态。

上传 rejection 保守保留本页面会话的 uncertain 状态，后续 checkpoint prepare 拒绝，普通 reload 不清除该状态；即使编辑器已卸载也不会遗忘。当前实现不提供跨页面、跨客户端的服务端写入 CAS，因此不能声称 HTTP 超时后本地重开即可证明旧服务端写入停止。普通加载失败可通过现有重试/重载恢复，uncertain 上传则需核对服务端文件与请求结果。回归：`node --test tests/project-home/checkpoint*.test.mjs tests/version-history/reloadChrome.test.mjs`。

本地轻量候选新增的版本化内容协议是上述旧上传路径的例外：`utils/localContentProtocol.js` 只在启动健康明确宣告数字 `coreContentProtocol=1` 后使用，按精确下载字节绑定 UID/身份/SHA，保存冻结字节与操作 UUID。响应丢失后先查同一操作回执；仅明确 `RECEIPT_NOT_FOUND` 才允许重发原字节，不能重新导出新内容冒用旧操作，也不能退回旧 POST。核验过的保存/取消回执仅释放该 UUID 的 uncertain 标记，其他未知上传继续阻止覆盖；有新输入时确认旧保存后再保存新代次。取消回执建立持久栅栏，迟到 PUT 被拒绝；该保证不能泛化到未使用此协议的旧上传或跨页面丢失的客户端状态。回归：`local-content-protocol.test.mjs`、`libre-local-content-save.test.mjs` 及实际保存后丢弃响应的完整应用验收。


页面销毁后丢失 reload/abort 时，恢复锁通过 `checkpoint-restore-state` 查询核对精确 conversationId/fileId/restoreId。服务端在 prepare 前登记“可能写存储”，仅在 prepare/storage.load/save 路径退出后移除，不以 run_state 或取消回执代替写入结束。新页面/普通重试确认 mayWrite=false 后失效旧实例、释放原操作并重新下载；查询失败或仍可能写入保持阻止。原 owner 正常 checkpoint reload 不走此对账；加载 seq 在首次 await 前捕获，迟到查询不能冒用后一次加载身份。该查询只用于已经收到 prepare 并持有本地精确锁的操作，不用于推断任意未知请求状态。同页残留的旧 pending entry 也走同一条对账：新 prepare 先用旧 barrier 自己的 conversationId/restoreId 查写入态，mayWrite=false 才 reconcile 旧操作（failCheckpointRestore 旧实例 + 清 pending）再走全新 prepare；同 restoreId 重复 prepare、查询失败/未知、mayWrite=true 或所有权已变一律保持阻止，不动旧 entry。对账成功不代表新 prepare 成功——旧实例被失效（ready=false/_checkpointInvalidated）后新 prepare 可能仍要在 `prepareCheckpointRestore` 处失败并给出重开指引。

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

## 跨格式输入与保存调度（dev-board#1499/#1500/#1512/#1513）

- `zetaOfficeImeOverlay` 的真实剪贴板调用携带 `clipboard:true`。Impress 活动文本由 Outliner 持有，直接写形状模型会被编辑缓冲覆盖；剪贴板粘贴走原生键盘通道，保留当前光标、选区和文字格式。**折叠光标也可能返回形状集合**，不能据 `getString` 缺失就退回形状 setter。插件/AI 无该标记时保留原形状模型命令契约。成功投递不是内容成功，真实验收须看正常自动保存文件与重开内容。
- Calc 复制直接读取真实连续区域 `getDataArray()`；超过 50,000 格或非连续多选明确拒绝，禁止静默截为100行/50列。粘贴沿用500行/100列写入边界；失败经 guest `input-error` 在宿主持续显示，可关闭。复制失败或截断不得继续剪切；Calc 剪切清除所选格的值、日期、字符串和公式，保留格式，不能用 Backspace 代替整块清除。
- 宿主只读状态/导航/字体/缩略图不更新编辑空闲计时；真实 guest 键盘、指针与滚轮事件以及 modified 更新交互时间。保存屏障、修改后再次标脏、失败暂停、版本恢复保护仍保留。
- `OfficeNavigation` 合并在途读取，切页直接使用返回清单；工具栏状态提供当前页/表及数量。普通修改只失效当前页，未知/结构变化保守失效全部。缩略图仅可见项加一个邻项、逐项让出事件循环；输入、未保存、保存中不启动新图，每次开工前复核。单页在途时再次修改须丢弃旧图并重画，不能将旧结果重新标为最新。
- 回归：`tests/lowa-unit/clipboard-selection.test.mjs`、`tests/revision-view/clipboard-errors.test.mjs`、`tests/toolbar/office-navigation-scheduling.test.mjs`、`open-critical-path.test.mjs`。组件/模拟事件测试不等于 macOS 实际中文候选窗测试。

## 浏览器没有 WebGL（dev-board#2491）

引擎（Qt5 WASM）建画布时只要 `webgl`（WebGL 1）；浏览器关了硬件加速又没有软件兜底时它起到一半就崩（`getParameter` of undefined、随后满屏 unaligned access）。现在 `bootZetaOffice` 在 crossOriginIsolated 检查之后、取引擎/字体之前用 `zetaOfficeWebGL.js` 的 `hasEngineWebGL()` 先试一次：用**临时 canvas**（绝不碰 `#qtcanvas`，拿过 context 的画布就不能再 transferControlToOffscreen）要 `webgl`，用完 `WEBGL_lose_context` 释放；没有就 reject `code:'EDITOR_NO_WEBGL'`，引擎一个字节都不下载。`editor-main.js` 的 `boot-failed` 带上 `code`。桌面（Electron）走同一条，不加任何 GPU/SwiftShader 开关。
- 宿主 `LibreOfficeEditor.onNoWebGL()`：`statusKey='noWebGLFailed'`（以 Failed 结尾，`libreBootingInstances` 不收，AI 命令回「编辑器未就绪」）、`docLoadFailed=true`（保存闸：不标脏、不自动保存、Cmd+S 不导出）。有预览的（docx、xlsx 第一屏、pptx 只有缓存）在进度条位置显示一行 `editor.status.noWebGLFailed`（「请在浏览器中开启硬件加速后再编辑。」，20 语种）+ 只读预览；没有预览的显示一张卡片（文件名 + 这一行），不转圈、不给重试、不显示错误码。备胎过继到无 WebGL 的实例时同样补预览。
- `.libre-preview-host { direction: ltr }`：预览跟着文件走，不跟界面方向，否则 ar-SA 下中文 docx 被镜像。
- PDF 走 FilePreview 的 iframe，不经过 LOWA，不受影响。
- 测试里关掉 WebGL：Chrome 159 只加 `--disable-gpu`（不能带 `--enable-unsafe-swiftshader`，那会给出软件 WebGL）。`_boot.mjs` 的 `launchBrowser` 收 `args` / `LOWA_CHROME_ARGS`。
- 回归：`tests/lowa-unit/no-webgl-boot.test.mjs`、`tests/project-home/libre-no-webgl.test.mjs`；真组件 + 真引擎 `npm run test:lowa-no-webgl`（uni H5 小宿主编出真实 LibreOfficeEditor，docx/xlsx/pptx × 浅/深/ar-SA，断言错误码、预览、无写请求，截图落 `NO_WEBGL_OUT`）。

## 首次显示的原生菜单隐藏屏障（dev-board#1530）

`LibreOfficeEditor.finishDocLoad` 在真实模型装载后、发布 `ready` 前调用 `prepareInitialChrome`；初始 `set_chrome` 必须回报菜单、状态栏、各工具栏均不可见，Calc 还须确认原生 sheet tabs 不可见。仅 `success:true` 不够。`chromeInitialized` 独立于 `ready`/`docLoadFailed`：隐藏失败保留加载遮罩并提供仅重试显示设置的入口，不重载已打开字节、不把显示失败误判成文档装载失败、也不改变保存闸或脏标记。此时 `ready` 仍表示模型能执行命令，AI 编辑与正常保存不因显示失败停用；不能把它当成用户已看到正文的信号。执行器与装载世代不符的迟到回执不得放开新文档。

加载中的 guest 容器用 `opacity:0;pointer-events:none` 隐藏独立合成层，保持真实尺寸与布局，不用 `display:none` 或固定延时。空白与备胎也先准备；备胎过继时重新确认新布局。已有工具栏的就地重载继续按 `reapplyChrome` 保留用户当前原生菜单逃生开关，首次确认不能把该开关强行关闭。工具栏字体/样式清单继续后台读取，不参与这一显示屏障。

回归：`tests/toolbar/first-paint-chrome.test.mjs`（真实组件方法的延迟/失败/旧世代/备胎/逃生开关，`CHROME_EDITOR_SOURCE` 可还原旧源码负对照）；`tests/lowa-e2e/first-paint-chrome.mjs` 使用实际 Vue 显示门与 LOWA，覆盖四种冷启动、原生可见性读回、逐帧 CSS 状态及前后截图。后者是小宿主验证，不等同完整工作台、正式 Electron 或 Windows；实际运行结果以本卡落实记录为准。

### Impress 进阶视觉验收（dev-board#1578/#1581）

原生图片/图表/过渡入口与安全边界见 ai-doc-bridge 的同名章节。`slide_show_control` 为宿主只读动作（start/next/previous/end/state），不向AI注册；EditorToolbar 提供放映及退出，放映过程不触发文档changed/保存。工具栏只在播放时串行查询状态，卸载/切换executor清理，原生结束同步按钮状态。静态PDF不证明动画播放；UNO页码改变也不证明Qt/WASM画面已推进，须查看真实中间帧及退出后的可编辑状态。

Qt/WASM 放映陷阱：UNO `activate/gotoNextSlide` 只改变状态，渲染循环可能仍暂停。`slide_show_control` 在 start/next/previous 且 running 后调用 **office worker** 的 `Module.resumeMainLoop()` 唤醒；主页面的 Module 无已注册 scheduler，不能调用。state 不唤醒，end 不手动 pause，Qt 空闲时自行暂停。mouse.move 能唤醒画面只是定位证据，产品不合成鼠标输入。

原生放映启动前，PaneHider 会同步等侧栏资源配置（最长60秒），但WASM线程阻塞时配置无法完成。宿主动作先保存本次文档的 pane configuration、异步停用非 CenterPane 资源，唤醒Qt并等待请求完成后才调用原生 startWithArguments。end、启动失败和文档切换恢复原配置；异步边界核对模型身份与docSeq，旧请求不能结束新文档放映。真实引擎回归 `impress-playback.mjs` 验证中间帧、内容不变及退出后编辑；本次307ms启动仅为本机专项样本，不作为普遍性能承诺。状态轮询不占用编辑器保存空闲计时。

图片cover裁剪不得把缺失Size100thMM的像素图固定按96DPI换算。Retina的原生输出设备为192DPI，固定换算会让裁剪百分比翻倍；使用Toolkit兼容设备的convertSizeToLogic(SizePixel, MM_100TH)，再按物理尺寸计算GraphicCrop。真实纹理图在DPR1/2均核对srcRect百分比及保存重开的像素画面；纯色块夹具可能掩盖错误裁剪。

## 新文档窗口的原生黑边（dev-board#1688）

空白预热后装载真实文档会创建替换Qt窗口；Fullscreen和UNO窗口几何正确仍可能保留顶部26px、左4px的旧装饰空隙。真实LOWA隔离浏览器已复现，同尺寸resize可清除，viewData和光标几何不变；改宿主底色或反复Fullscreen开关不能作为修复。`set_chrome`实际变更后发一次`ui_layout`，Boot仅在ready且画布非零时同步当前几何；只读可见性查询不发，不恢复周期resize心跳。回归boot-resize与nativeMenuPrune，实测范围见docs/dev-notes/verification/2026-11-04-editor-black-edge.md。

## 修改未生效的统一提示（dev-board#2344，V01）

- 一处提示：`LibreOfficeEditor.vue` 的 `.libre-not-applied`（浮在画布上，不挤版面）。文案与判定只在 `utils/editNotApplied.js` 的 `editNotAppliedNotice(res, {source, sure})`：有已知错误码（`editor.inputErrors.*` / `editor.sheetErrors.*`）用本地化原因；worker 的中文 message 只在中文界面原样显示，其他语言给通用原因；超时、`SHEET_*_PARTIAL` 用「可能未生效」标题；AI 来源用 `titleAi` + 「原因见右侧对话」。显示期间保存行写「之前的内容已保存」，下一次成功修改（`changed`）或点 × 清掉。
- 入口：打字/删除（IME 覆盖层与 `editor-main.js` 的拒绝回包）、工具栏（`EditorToolbar.showOpFailure` → `not-applied` 事件；菜单开着时只在菜单里写同一句，不再另起 toast）、AI 编辑（`agentClientActions.js` 发 `DOC_EDIT_FAILED_EVENT`，只对 `isDocEditAction` 的写入动作）。撤销/重做在栈空时（`undone === 0`）不是失败，不提示。
- 地雷：worker `ui_command` 里转调 `EXEC.sheet_format_cells` / `EXEC.slide_format_text` 必须把内层 `{success:false}` 原样返回（`done(...)`），以前一律回 `{success:true}`，受保护工作表上点加粗无任何反应。新增转调同理。PDF 不在范围（文字只读，批注走自己的保存）。
- 回归：`tests/lowa-unit/edit-not-applied.test.mjs`、`tests/editor-toolbar-sheet-errors.test.mjs`、`tests/project-home/libre-save-recovery.test.mjs`。

## 格式刷（dev-board#2165；PPT 缺口 dev-board#2168）

- 入口：`EditorToolbar.vue` 撤销/重做之后的 `.etb-painter`（Word、Excel；`isImpress` 不渲染）。单击 → `ui_command format_painter_once`，450 ms 内再点 → `format_painter_sticky`，开着时再点 → `format_painter_off`。
- 引擎：`office_thread.js` 的 `setFormatPainter` 派发引擎自己的 `.uno:FormatPaintbrush`（常驻带 `PersistentCopy`，开关语义：已开先关再开）；状态没有属性可读，`formatPainterOn()` 用一次性 status listener 取 `State`。`get_ui_state.formatPainter` 随常规刷新回报，单次刷完按钮自己熄灭。
- Esc：开着时 `ui_command escape` 只关格式刷（不投递原生 Esc、不取消选区）；焦点还在宿主工具栏时由 `onDocKeydown` 关。
- 光标：引擎不给画布设光标（真机读回 `auto`）。`editor-main.js` 按回包里的 `formatPainter` 切 `html.lo-format-painter`，`editor.html` 用 `!important` 换成刷子 SVG（压过选区拖拽写的内联 cursor）；开着时 `zetaOfficeSelectionDrag` 让出按下事件。
- **已知缺口（跨格式联查）**：Impress 上引擎能上膛（State=true）但刷不上（选中形状点目标、文字编辑态拖选目标都无效，2026-12-09 真引擎探针），所以 PPT 不显示按钮、`ui_command` 报不支持；PDF 无格式概念，不适用。跟进见 dev-board#2168。
- 回归：`npm run test:lowa-format-painter`（真引擎、真鼠标，结果读导出的 docx `w:rPr/w:jc` 与 xlsx `styles.xml`）；`tests/lowa-unit/nativeKeyDocs.test.mjs` 的 Esc 用例。
- **拖选中途不许跑选区端点读取（dev-board#2196）**：`get_cursor_rect({selectionRects:true})` 为量选区两端要临时挪视图光标；它若在鼠标按住期间执行，这次拖选到 Writer 那里就成了一次点击（格式刷只刷上段落格式，普通拖选丢选区）。真引擎上在拖到一半时发这条读取，r11 与 r14 都必现；不带 selectionRects 的读取无害。宿主只在松手后发它，但 worker 按顺序执行命令，队列里有活时它会晚几百毫秒落进下一次拖选。所以 `zetaOfficeSelectionDrag.refreshSelection` 先等执行器 `whenIdle()`（`libreofficeExecutorClient`：没有命令在等 worker 回包），再查一次没按着键才发；2 s 内不空闲就放弃这一次。别把这条读取改回「定时器一到就发」。单测 `tests/lowa-unit/selection-read-idle.test.mjs`。
- 测引擎时注意：`LOWA_ENGINE_DIR` 直接用构建产物目录时，`soffice.js` 没经过 `fetch-lowa-assets.js` 的 `stripEmbindLeakWarning`，每次 UNO 调用回 JS 都要造一次 Error 堆栈（实测 get_ui_state 约 35 ms，打过补丁约 2.5 ms），与产品不一致；对比引擎前先给它套上同一补丁。

