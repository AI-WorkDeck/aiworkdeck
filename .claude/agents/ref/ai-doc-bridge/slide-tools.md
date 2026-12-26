# ai-doc-bridge / slide_* 演示文稿原语

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## PPT 精确编辑与参考复核（2026-10-28，dev-board#1570/#1571/#1572）

`DocumentEditTools.slide_create_file` 创建原生可编辑的单页空白 PPTX（960×540 pt），沿用项目/目录权限、文件位置回包和打开刷新链；无需图片生成服务。随后自由组合 `slide_*` 原语，不把新建演示文稿等同于图片型生成。

`slide_replace_text` 可追加 `shapeName`、`expectedText`，须先用 `slide_get_page` 取得页号、形状名及完整当前文字；有定位/原文约束时不得退回全稿替换。同名形状歧义、过期原文、缺失替换值均拒绝，显式空字符串才是删除。范围游标只替换命中字符，保留外部格式；`all=false` 只替换第一处，`all=true` 从后向前替换。中断返回 `SLIDE_REPLACE_INTERRUPTED` 及已完成命中、`outcomeUnknown:true/retryable:false`，先回读核实。

插页使用引擎返回的真实页对象；LO 24.2 的插入索引按前驱页语义换算。插入后填内容失败返回 `SLIDE_INSERT_PARTIAL`（`created:true`、`stage`、可确认的 `slideNumber`、`retryable:false`），最初插入结果不明返回 `SLIDE_INSERT_UNCERTAIN`；不得直接重复插页。桥层只对 `slide_*` 保留有界、经过白名单过滤的部分完成字段，其他格式错误回包不变。

`slide_get_page` 返回背景、形状几何及段落/run 的 `textDetails`，须注意 `available/truncated` 与格式作用范围；单个快捷 `format` 不能代表混合文字。`slide_set_layout(backgroundColor=...)` 可单独改背景。`slide_format_text` 和 Impress 的 `set_paragraph_format` 支持段前/后、行距、首行与左缩进；字符单位优先于 pt，段距 pt 优先于行。非零右缩进因当前 PPTX 导出不保留而在任何格式写入前拒绝，不能宣称已支持；Writer 标题/段落样式参数也不能套用到 Impress。

参考 Word 用 `docx_inspect_template(..., options={"saveProfile":false})` 只读学习，默认保存画像行为保持兼容；参考 PPT 用 `pptx_inspect_format` 获取页面尺寸、形状几何、背景来源、母版/布局、主题字体/颜色及段落格式。离线读取明确标记直接值、继承/未知及主题引用，不伪造最终生效字体或颜色。参考文档仅学习，不改正文、不替换项目 Word 默认模板。

`PdfVisualTools.pdf_inspect_visual` 是独立的实际图像复核工具：先导出当前文档 PDF，再检查连续 1–6 页，可带参考 PDF 起始页（最多 3 页）。PDFBox 实际渲染图片，模型请求同时标明参考/目标及页号，回包说明 `checkedPages/totalPages/complete`。每文件上限 12 MB；读权限沿用现有跨项目 ACL，不能把可猜的文件 ID 当授权。辅助模型无视觉能力时不调用模型；工具不改文档。精确字体/间距来自结构工具，视觉工具用于检查观感、重叠、裁切、密度与参考风格，二者不能互相冒充。

真实 Agent 回放补出的契约：工具目录须能在 Word 参考场景发现 PPT 创建/编辑工具，可选参数必须在实际工具 schema 中标为 optional，不能只在描述中说可选。创建新 PPT 后的编辑回执必须切换到目标文件身份，不能沿用参考 Word 的 `guard.id`；参考 hash 不变也不能掩盖回执归属错误。

`slide_add_table` 完成行列创建后再设置目标尺寸，避免第一行占满原定整表高度；返回实际表格尺寸与行高列宽。`slide_table_set_style` 支持单元格范围的字体/字号/粗体、文字色、填充色、对齐及行高；`slide_table_read` 回读行高列宽。表头深底白字等必须使用单元格格式，不能用整形状背景冒充。行高有引擎单位舍入，保存重开按实际 pt 核对。

验证入口与未验范围见 `docs/dev-notes/verification/2026-10-28-ppt-quality.md`。

## 演示文稿（Impress / pptx）slide_\* 原语（Phase 1+2+3：打开/读取/文本编辑 + 页与形状结构 + 格式与表格，已收官）

设计依据：`docs/superpowers/specs/2026-08-07-impress-bridge-design.md`（引擎具备性查实、原语全表 20 个、分期实施）。r4 引擎起 Impress 模块随 `--with-wasm-module=calc writer impress` 编入（r3 及以前只有 Writer+Calc，`probe_modules` 的 `simpress` 会报 `IllegalArgumentException`）。Phase 1+2+3 已在 r4 真机验证通过（lowa-e2e 组 21/22/23 全绿）。

与 `doc_*`（Writer）/`sheet_*`（Calc）三分，工具名 = action 名不做映射（沿用 `sheet_*` 口径）。**Phase 1**（打开/读取/文本编辑）：`slide_get_overview`（每页页码/名称/版式/母版/标题/形状数/是否有备注/是否含表格，打开演示文稿的第一步）、`slide_get_page`（单页明细：尺寸/版式/母版/备注 + 每个形状的名称/类型/位置尺寸(磅)/文字/**格式**(见下)，表格形状带行列数）、`slide_read_notes`/`slide_write_notes`（备注页读写）、`slide_goto`（视图切页 + 可选选中形状，拟人：操作要让用户看得见）、`slide_set_shape_text`（整体覆盖形状文字）、`slide_replace_text`（跨页/单页查找替换，覆盖文本框与表格单元格，缺省只替第一处、`all:true` 全部替换）。**Phase 2**（页与形状结构，spec §4.2 原语 8-15）：`slide_add_page`（**`insertAfterPage` 1 起，插到第 N 页之后**/缺省末尾；旧参数名 `position` 保位弃用、后端仍受理，两者都给时以新名为准。**方向与 Office 面相反**：`office_ppt_add_slide` 的 `position` 是「插在原第 position 页**之前**」，同一句「插在第 3 页」在两族里差一页，而错页不报错、要用户自己翻页才发现——两边的 @Tool 描述现在互相点名，dev-board#807 审计 A12；title/body 走手工文本框而非 AutoLayout 占位符——见下方地雷）、`slide_delete_page`（拒绝删到 0 页）、`slide_move_page`（重排，`movePageTo` 统一实现）、`slide_set_layout`（AutoLayout 常量和/或母版名，谨慎使用——见下方地雷）、`slide_add_text_box`/`slide_add_shape`（矩形/椭圆/三角形走 CustomShape+CustomShapeGeometry/直线，位置尺寸磅值有默认值）、`slide_delete_shape`（按 shapeName 精确删）、`slide_set_shape_geometry`（移动/改尺寸，返回 before/after）。

**Phase 3**（格式与表格，spec §4.2 原语 16-20 + 任务方点名补的两项）：`slide_format_text`（字体/字号/粗斜体/下划线含 wave/删除线/颜色/段落对齐；不传 `anchorText` 格式化整个形状文字，传了则只格式化命中子串的第一处——真机验证过范围内/范围外字符互不影响）、`slide_format_shape`（填充色/边框色粗细/透明度，`noFill`/`noLine` 取消填充边框；**不在 spec 20 个原语表里，是任务方在实施指令里直接点名要补的一项**）、`slide_add_table`（`rowsJson` 给内容按其行列数建表写满，或按 `rows`/`cols` 建空表；新建 `TableShape` 默认行列数不定，统一按"目标行列数 - 当前行列数"的差值调 `insertByIndex`/`removeByIndex` 补齐）、`slide_table_read`/`slide_table_set_cell`（row/col **0 开始**——与 `doc_table_*` 的字母坐标不同、与插件 `office_ppt_table_*` 的 Office.js 整数坐标口径一致；不传 `shapeName` 时要求该页恰好一张表格形状，多张时报错要求指定，不悄悄挑一张）、`slide_table_set_style`（表头加粗/边框/列宽三项各自独立生效，r4 真机三项全部生效，见下方地雷段落）、`slide_set_hyperlink`（优先给选中范围设 `HyperLinkURL` 字符属性，与 Writer 的 `set_hyperlink_at_anchor` 同一实现口径；**r4 真机上这条路走不通，见下方地雷**，自动退化为形状级 `OnClick=ClickAction.DOCUMENT`+`Bookmark=url`——返回值 `via` 字段区分 `'HyperLinkURL'`/`'shape-click-action'` 两种情形；`slide_table_set_style` 与 `slide_format_shape` 均为**任务方直接点名**、不在原 20 个原语表里的补项）。`slide_get_page` 的非表格形状条目新增 `format` 字段（首字符代表值：fontName/fontSize/bold/italic/underline/strikethrough/color/alignment），读法与 `doc_get_formatting` 同口径，供 `slide_format_text` 调用方核实真实生效值而非只信返回的 `applied` 回声。

**真机地雷（r4 实测）**：oox 导入的 pptx 备注页占位符只上报 `com.sun.star.presentation.Shape`——具体子类型 service 名（NotesTextShape 等）在 supportsService/getSupportedServiceNames 里**不出现**，靠 service 判定备注框必失败；worker 的 `findNotesTextShape()` 三级回退（service 判定→占位符名 "Notes Placeholder"→排除已知非备注占位符后取最大可文本形状）是唯一可靠路径，别退回单一 service 检查。真机回归 lowa-e2e 组 21（fixtures/impress-smoke.pptx，27 步）。

**Phase 3 真机地雷（r4 实测，e2e 组 23 实锤，两个，均已在本分支修复/规避，非假设）**：
1. **表格形状分类判定失真**：用 `xModel.createInstance('com.sun.star.drawing.TableShape')` + `page.add()` 程序化新建的表格形状，经 `page.getByIndex()` 重新取到的引用上 `supportsService('com.sun.star.drawing.TableShape')` 报 **false**，但它的 `Model` 属性货真价实是一张能读写行列的 `XTable`（`slide_add_table` 内部用同一属性建表、调行列数都成功）——`shapeKind()` 原先纯靠 service 名判定，把这类表格分类成 `'other'`，连带 `slide_get_page`/`slide_get_overview` 的 `isTable`/`hasTable` 都失真，`resolveSlideTable` 按 `shapeKind !== 'table'` 拒绝合法表格。已修：新增 `isTableShape()` 鸭子类型判定（`getPropertyValue('Model')` 拿到后检查是否有 `getRows`/`getColumns` 方法），`shapeKind()` 的表格分支改成 `supportsService(...) || isTableShape(shape)`，service 名判定继续保留、鸭子类型判定作为补充路径，不影响真实 pptx 文件里原生表格走 service 判定命中的既有路径。这是 Impress 表格分类判定在这个引擎构建上的通用限制，不是 `slide_add_table` 独有的坑——任何"程序化建表后立刻用 `shapeKind()`/`resolveSlideTable` 定位"的路径都会踩到，改这块代码前先确认没有退回纯 service 名判定。
2. **字符级超链接在 Impress 上不存在**：`cur.setPropertyValue('HyperLinkURL', url)` 在 Writer 的 `com.sun.star.text.Text` 上是标准做法（`set_hyperlink_at_anchor` 已验证多年），但 Impress 的 `com.sun.star.drawing.Text`（形状文字）**不实现这个字符属性**，真机直接抛 `UnknownPropertyException`——与 spec 调研阶段"drawing.Text 尽量复刻 Writer 功能"的预期不符，字符级精度在这个引擎构建上做不到。`slide_set_hyperlink` 已按 spec 备选方案实现自动降级：形状级 `OnClick=ClickAction.DOCUMENT`+`Bookmark=url`（Impress UI「交互」面板同款机制，点击形状任意位置都会跳转），返回值 `via` 字段如实标注走的是哪条路径（`'HyperLinkURL'` 精确到字符 / `'shape-click-action'` 整个形状降级），`note` 字段在降级时说明代价。调用方/测试都不应假设字符级精度必然达成，要看 `via` 字段。
**表格边框/列宽的好消息**：`slide_table_set_style` 的三项（表头加粗、单元格边框、列宽）在 r4 上**全部真机验证生效**——Impress 表格单元格确实暴露 `TopBorder`/`BottomBorder`/`LeftBorder`/`RightBorder`（`BorderLine2` 结构体）与列的可写 `Width` 属性，比 spec 调研阶段"UNO API 面比 Word/Calc 窄很多、不确定能不能做"的悲观预期要好；工具仍保留"能做多少做多少"的 try/catch 隔离与 `applied:false` 诚实报告路径，以防其它引擎构建/版本上这两项确实不可用。

worker 端（`office_thread.js`）三个 resolver 集中文档类型与定位守卫（对标 `resolveSheet`/`resolveWriterTable`）：`isImpressDoc()`（`supportsService('com.sun.star.presentation.PresentationDocument')`）、`resolvePage(p)`（`slideNumber` 1 开始校验越界，命中后 `setCurrentPage`）、`resolveShape(page, p)`（按 `shapeName`/`matchText` 定位，未命名形状经 `ensureShapeNames` 补 `__awd_shape_N` 稳定名）。失败统一走 `slideFail()`，同时写 `error`/`message` 双字段（同 `tableFail` 口径）。非 Impress 文档报错文案对标 `NOT_SPREADSHEET_MSG`：「当前打开的不是演示文稿：slide_\* 原语仅对 pptx/ppt/odp 生效…」。位置/尺寸对外一律**磅**，worker 内换算（UNO 的 Position/Size 值结构体单位是 1/100 mm）。

**Phase 2 真机地雷（r4 实测，三个，均在 lowa-e2e 组 22 复现并已在本分支修复/规避，非假设）**：
1. **`XDrawPages.insertNewByIndex(nIndex)` 在文档已经历过一次插入后，同一文档上再插入（任意索引，边界/非边界皆复现）会连带清空某个"仅标题"版式（无内容占位符）既有页的标题占位符**——与新页塞了什么内容完全无关（裸调、不加任何内容也一样复现，`debug_impress_bare_append` 探针实锤），疑似引擎对 AutoLayout 占位符的重算逻辑本身有 bug，非 worker 调用方式所能避免。`slide_add_page` 用"插入前拍全篇标题快照、插入后逐页核对补回（手工建一个 `presentation.TitleTextShape` 塞回原文字）"自愈兜底，保证净效果不丢内容；标题/正文占位符也因此**不再经 `page.setPropertyValue('Layout', ...)` 生成**，改为手工 `createInstance('com.sun.star.presentation.TitleTextShape'/'OutlineTextShape')` 直接 `page.add()`（不碰 Layout 属性，`shapeKind()` 仍能识别为 'title'/'placeholder'，读取面代码不用改）。`layout` 参数仍可显式传入单独生效，但**多页文档上谨慎使用**（`slide_set_layout` 同款风险，工具描述已写明）。
2. **把一页"挪进真正的最后一页"这最后一步会卡住**：无论连续派发 `.uno:MovePageDown`（例如 4 页文档从 index0 连发 3 次只挪到 index2，到不了 index3）还是改派发 `.uno:MovePageLast`，都只挪一步就不动了；反方向没有这个毛病。`movePageTo()`（office_thread.js）统一实现挪页：目标不是"真正最后一页"时用逐步 Up/Down + 每步用 `Number` 属性核对（`movePageStepwise`）；目标就是最后一页时改用**交换法**——先把 page 挪到倒数第二（常规、非边界移动），再把此刻排在最后的那一页用 `MovePageUp` 往前挪一步，等价于把 page 换到了最后。副作用：交换法可能让"被交换的那一对既有页"之间相对顺序也跟着换一次——`slide_add_page`/`slide_move_page` 的返回值与调用方断言都不应假设"追加/移动一页时其余页顺序绝对不变"，只保证内容不丢、目标页确实落在目标位置。
3. **`ensureShapeNames` 按纯 loop index 拼 `__awd_shape_N` 会撞车**：标题占位符形状会在页面经历其它结构性操作（加形状/加文本框等）后被引擎悄悄重建（对象换了个新的、未命名），若重建后恰好落在某个"之前已经用掉这个数字"的下标上，两个不同形状会拿到同一个名字，按名定位（`resolveShape`）取到错的那个（e2e 组 22 实锤：矩形形状的名字后来指向了标题形状）。已修：先收集页面上已占用的名字集合，分配新名字时跳过已占用的，保证同一页内任何时刻名字唯一（不再是"按 index 直接拼"）。

诊断 action `get_doc_kind`（返回 `{kind: 'writer'|'calc'|'impress'|'unknown'}`）与 `load_document` 成功返回值里的 `kind` 字段共用同一判定（`docKindOf()`）：宿主（`LibreOfficeEditor.vue` 的 `docKind`/`showsReview`）据此隐藏「审阅」按钮与 `ReviewPanel`——Calc/Impress 都没有修订机制，此前只有 Word 隐藏，Calc 一直漏了，本次一并补上。

Impress **没有 redline**：`slide_write_notes`/`slide_set_shape_text`/`slide_replace_text` 都打了 `@ToolMeta(fileEffect = "MODIFIED")`，安全网是编排器在本轮首个 MODIFIED 工具前建的文档检查点 + `doc_undo`，工具描述里已对模型明说「PPT 没有修订机制，改动直接生效」。`retarget`（`load_document` 内）对 `RecordChanges`/`showDeletionsInMargin` 两步加了 `isWriterDoc()` 前置守卫——此前对 Calc/Impress 也无条件调用，靠 try/catch 兜住但会白抛异常打噪声日志。`stream_insert`（`doc_start_stream` 的落字端）加了 `isWriterDoc()` 守卫直接报错——`HOUSE` 排版语义（首行缩进/段后间距）在幻灯片上无意义。

宿主 tab 路由 `fileOpenTabs.js` 的 `wpsFormats` 加了 `pptx/ppt/pptm/potx/odp`：桌面 + 引擎可用时 pptx 走编辑器（`useLibreEditor`），web/h5 或引擎不可用仍走 `FilePreview.vue` 的 `pptx-preview` 分支（`libreOfficePreferred` 把关，`FilePreview.vue` 无需改动）。`ContextAssemblerService` 的 LOWA 分支按 `lowaDocKind()`（fileType/文件名后缀判定）三分：docx→doc_\*、xlsx→sheet_\*、pptx→slide_\*，末位提醒（`activeDocumentReminder`）同步三分。

**Phase 1 未做、明确延后的项**（spec §5.2/§6 已标注理由，不是遗漏）：LRU 保活权重（Impress 实例记双倍权重）——spec 原话「具体阈值在 Phase 1 用真实 pptx 测了内存再定」，没有真机内存数据前不写死阈值；预热备胎过继到 Impress 文档的稳定性——架构上不需要改（池按 key 存实例，与文档类型无关），但"同一 Qt 窗口从 Writer view 换成 Impress view 是否稳定"必须真机验证，若不稳定的退化方案（pptx 不吃备胎）也留给真机验证后再决定要不要写。`layoutNameOf()` 的 `AutoLayout` 数值→名称映射是最佳努力（只覆盖几个常被引用的值，未逐值核对 idl），不影响原语契约，命中不了就回退 `null`。

## 已知地雷（节选）

- **slide_\* 全部 20 个原语（Phase 1+2+3）已真机验证**（lowa-e2e 组 21/22/23，r4 引擎），历史记录：Phase 1 落地时引擎尚未烧好、Phase 2 落地时 `shapeKind()`/挪页/命名撞车三处地雷现场抓到，Phase 3 落地时又抓到表格分类判定与字符级超链接两处（详见上方专节）——每期都有真机意外，不要预设"这次应该没有坑了"。
- **`shapeKind()` 的表格分支现在是 `service 判定 || isTableShape() 鸭子类型`双路径**：只改回纯 service 判定会让程序化新建的表格（`slide_add_table`）再次被误判成 `'other'`，改这个函数前先跑 lowa-e2e 组 23 复现。
- **Impress 字符级超链接（`HyperLinkURL`）在 r4 引擎上不存在**：`slide_set_hyperlink` 已自动降级为形状级 `OnClick`/`Bookmark`，调用方/新代码不要假设走的是字符级精度，要看返回值 `via` 字段。
- **能力过滤靠工具名前缀新增了 `slide_`**：`ClientCapabilityService.isToolVisible` 的 `lowaOnly` 现在是 `doc_`/`sheet_`/`slide_` 三个前缀 OR 在一起；新增演示文稿专属工具必须沿用 `slide_` 前缀，否则会漏进 office/none 会话变成 30 秒超时死路径（与 `sheet_`/`office_excel_` 同款教训）。
- **Impress 页结构操作三个 r4 真机地雷**（slide_\* Phase 2，详见上方专节）：①同一文档第二次 `insertNewByIndex` 会清空某个"仅标题"页的标题占位符，与新页内容无关，`slide_add_page` 靠"拍快照+插入后自愈补回"兜底，且 title/body 不再经 `Layout` 属性生成占位符（改手工 `createInstance` 真占位符类型）；②挪页挪进"真正最后一页"这一步 `.uno:MovePageDown`/`MovePageLast` 都会卡住，`movePageTo()` 对此改用"挪到倒数第二+把当前最后一页往前挪一步"的交换法，副作用是可能让另一对既有页顺序也跟着换一次（断言不要假设"其余页顺序绝对不变"）；③`ensureShapeNames` 原先按纯 index 拼名字会在标题占位符被引擎悄悄重建后撞车，已改成"先收集已占用名字集合、跳过已占用值"。改这三处逻辑前先跑 lowa-e2e 组 22 复现，别假设已经验证过某个更简单的写法。

### PPT 进阶素材与原生图表（dev-board#1578/#1581）

`SlideMediaTools.slide_add_image` 从有读取权限的项目图片插入精确页码/形状矩形，单位 pt；合法负坐标用于出血，cover/contain/stretch 与 focalX/focalY 控制裁切，sendToBack 用于背景。先验目标项目写权限、源读权限、参数与12MB限制；部分完成回执须读回后继续。

`SlideEditTools` 新增 `slide_add_chart`（column/bar/line/area/pie/doughnut/scatter）、`slide_format_chart`（精确shapeName、配色、字号、图例/网格）、`slide_set_transition`（none/fade/push/wipe）。chart2 散点显式配对 X/Y sequence；不把横轴列当数据系列。样式取真实 chart2 series；标记用完整 `css.chart2.Symbol`，不能只修改返回结构的字段。UNO `CharHeight` 必须用 float Any；普通整数看似设置成功，却会导致 PPTX 导出失败。过渡 Type/Subtype 用 short Any，fade CROSSFADE=101。

图片生成与插入独立：`image_generate_asset` 创建带请求键的任务，`image_get_generation` 查询并幂等导入，返回 `db_id` 给 `slide_add_image.fileId`。生成图片不切换当前PPT身份；未完成回执不发虚假新增文件事件。权限/下载/导入测试见 ImageAssetToolsTest、ImageAssetClientTest、SlideMediaToolsTest；真实引擎测试见 `ppt-advanced-design.mjs`、`ppt-image-layout.mjs`。设置回读、保存重开、实际图片和放映四种证据不能互相替代。
