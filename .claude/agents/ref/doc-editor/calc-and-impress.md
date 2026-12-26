# doc-editor / Excel 与 PPT

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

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

## PPT 交互状态读取（dev-board#1629）

`EditorToolbar` 的画布选区/修改刷新对 Impress 使用 `get_ui_state({scope:'selection'})`：只读当前页计数、实际选中对象及字符/几何/撤销状态，不枚举全页、不命名对象、不读备注和母版。完整无参接口继续供初始化、切页、显式菜单和插件使用；打开 PPT 属性菜单后仍完整刷新。不要把高频读取改回 `activeImpressContext()`，该函数含整页形状服务类型、文字与几何扫描。

局部回包按 `documentSeq + slideNumber` 合并同页菜单快照，换页先丢弃旧快照再补完整读取；显式完整请求可升级已排队的局部读取。真实画布选区撤销旧菜单对象 override，不能在重开菜单后又编辑旧对象。局部结果的未知下标为 -1，空选区不回退首个对象，完整接口保留既有契约。新增页的原有标题保留检查仅查询 TitleTextShape 服务；实际写入期间暂停修改监听，并在 finally 恢复与补发一次修改通知，仍保留标题捕获、恢复和部分失败保护。不要对逐键原生事件照搬此同步批处理。 每批 PPT 原生按键投递后和新增页恢复监听后，在 Office pthread 显式唤醒 Qt 空闲循环；回包只是按键已投递，不能替代画布已更新。仅沿用既有 Module.resumeMainLoop 契约，不引入轮询、强制 resize 或原生 chrome。

PPT 内容修改立即失效缩略图，但全篇导航清单等宿主允许后台工作时才读；Calc 保留原即时更新，防止同数量工作表重命名在保存失败时停留旧名。页增删、移动和撤销/重做由 worker 完成后发带 documentSeq 的结构事件，覆盖宿主按钮及 guest IME 快捷键，宿主只接受当前已就绪文档。结构刷新不受内容空闲门限制。

回归：`tests/lowa-unit/ppt-interaction-read.test.mjs`、`slide-precision.test.mjs`、`tests/toolbar/ui-state-refresh.test.mjs`。完整桌面性能入口 `tests/desktop-e2e/ppt-interaction-latency.mjs` 使用合成文件、隔离路径/端口、正常自动保存与关闭重开；基线模式只恢复完整状态读取，非完整历史版本。计时用 compositor 帧匹配稳定后的实际画面，排除光标闪烁；首个变化像素可能只是形状边框，不能当作文字已经出现。须审阅匹配帧及新页连续帧、核验实际文字与原生 chrome 隐藏，不能用接口耗时替代画布体验。PPT_LATENCY_SOURCE_ROOT 可指定另一个完整旧源码构建作全链路基线；详见 docs/dev-notes/verification/2026-10-30-ppt-edit-latency.md。Word/Calc 保持原状态路径，PDF 使用 Chromium 预览，不经过本路径；四格式联查继续用 `tests/desktop-e2e/electron-upgrade.mjs`。

## 关键文件（节选）

- **幻灯片与工作表导航（dev-board#1505/#1506）**：`OfficeNavigation.vue` 在 `LibreOfficeEditor` 的画布左侧显示真实幻灯片缩略图、底部显示可横滚的工作表标签；顶部 Calc 仅保留名称框/公式与工作表管理。布局借鉴 ElyOffice `apps/ely-show/src/slides.rs` 和 `apps/ely-table/src/sheets.rs`（参考 commit `64b8dcdc879ae541d71326a331ac458412beb528`），独立实现 Vue 交互并复用宿主令牌。`office_get_navigation` 枚举全部可见表/幻灯片，`office_activate_item` 按 `documentSeq` 拒绝过期请求；三条导航原语在 `docEvents` 中归只读，不触发保存。`slide_get_thumbnail` 直接用 GraphicExportFilter + UNO 输出流渲染单页 PNG，不切换当前页。组件只串行渲染可见区域附近的图片，滚动期间的新请求会补发，销毁/换 executor 作废迟到结果并释放 URL。**不能只靠原生 revision 失效缩略图**：部分 Impress API 写入不推进它；`onDocModified` / `onDocMutatedEvent` 递增独立 `navigationContentKey`，保留旧图直至新图到达。Calc 原生 tabs 独立于 LayoutManager，自建底栏须由 `set_chrome {sheetTabs:false}` 隐藏，避免两排标签。回归：`tests/toolbar/office-navigation.test.mjs`、`tests/lowa-unit/office-navigation.test.mjs`、`NAV_REAL=1 node tests/toolbar/office-navigation-browser.mjs`（真实 Uni H5 组件+LOWA合成文档，非完整已安装客户端验收）。

### Impress 进阶视觉验收（dev-board#1578/#1581）

原生图片/图表/过渡入口与安全边界见 `ref/ai-doc-bridge/slide-tools.md`「PPT 进阶素材与原生图表」。`slide_show_control` 为宿主只读动作（start/next/previous/end/state），不向AI注册；EditorToolbar 提供放映及退出，放映过程不触发文档changed/保存。工具栏只在播放时串行查询状态，卸载/切换executor清理，原生结束同步按钮状态。静态PDF不证明动画播放；UNO页码改变也不证明Qt/WASM画面已推进，须查看真实中间帧及退出后的可编辑状态。

Qt/WASM 放映陷阱：UNO `activate/gotoNextSlide` 只改变状态，渲染循环可能仍暂停。`slide_show_control` 在 start/next/previous 且 running 后调用 **office worker** 的 `Module.resumeMainLoop()` 唤醒；主页面的 Module 无已注册 scheduler，不能调用。state 不唤醒，end 不手动 pause，Qt 空闲时自行暂停。mouse.move 能唤醒画面只是定位证据，产品不合成鼠标输入。

原生放映启动前，PaneHider 会同步等侧栏资源配置（最长60秒），但WASM线程阻塞时配置无法完成。宿主动作先保存本次文档的 pane configuration、异步停用非 CenterPane 资源，唤醒Qt并等待请求完成后才调用原生 startWithArguments。end、启动失败和文档切换恢复原配置；异步边界核对模型身份与docSeq，旧请求不能结束新文档放映。真实引擎回归 `impress-playback.mjs` 验证中间帧、内容不变及退出后编辑；本次307ms启动仅为本机专项样本，不作为普遍性能承诺。状态轮询不占用编辑器保存空闲计时。

图片cover裁剪不得把缺失Size100thMM的像素图固定按96DPI换算。Retina的原生输出设备为192DPI，固定换算会让裁剪百分比翻倍；使用Toolkit兼容设备的convertSizeToLogic(SizePixel, MM_100TH)，再按物理尺寸计算GraphicCrop。真实纹理图在DPR1/2均核对srcRect百分比及保存重开的像素画面；纯色块夹具可能掩盖错误裁剪。

## 新文档窗口的原生黑边（dev-board#1688）

空白预热后装载真实文档会创建替换Qt窗口；Fullscreen和UNO窗口几何正确仍可能保留顶部26px、左4px的旧装饰空隙。真实LOWA隔离浏览器已复现，同尺寸resize可清除，viewData和光标几何不变；改宿主底色或反复Fullscreen开关不能作为修复。`set_chrome`实际变更后发一次`ui_layout`，Boot仅在ready且画布非零时同步当前几何；只读可见性查询不发，不恢复周期resize心跳。回归boot-resize与nativeMenuPrune，实测范围见docs/dev-notes/verification/2026-11-04-editor-black-edge.md。
