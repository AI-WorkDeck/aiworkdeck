# doc-editor / 输入法、键盘、鼠标与剪贴板

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 批注范围的结尾锚点（dev-board#2180，2026-12-10）

- 带范围的批注在正文里有一个不可见的结尾锚点字符（文本段类型 `AnnotationEnd`）。Writer 自己的退格/删除把它当普通字符删：不跟踪修订时整条批注消失，跟踪修订时批注丢范围（docx 里没有 commentRangeStart/End）。
- worker `delete_backward` / `delete_forward` 先 `stepOverCommentEnds`：光标贴着锚点就跨过去再交给引擎。**光标不一定是折叠的**：新建批注后点回正文、点在批注文字末尾，视图光标可能是「只选中锚点」的不可见选区（getString 为空），必须先收拢再跨（RC 0.94.1 退回，Q 的真实审阅稿）。
- 回归：`test:lowa-comment-anchor-keys`，含 Q 的审阅稿夹具 `tests/lowa-e2e/fixtures/review-tracked-comment.docx`（同段有他人修订）与鼠标点击路径。

## 加批注、回复批注后键盘要还给正文（2026-12-31）

- `.uno:InsertAnnotation` 执行完，键盘停在新批注自己的编辑框里，引擎要等之后某次空闲才交还正文，页边视图里可能一直不还；回复批注时是稍后才被抢走。这段时间 `ctrl.getSelection()` 是 null，`vc.gotoRange` 抛空的 RuntimeException，用户打的字既不进正文也不进批注。以前多半碰巧等到了空闲，命令一变快就露出来。
- `add_comment_at_selection`、`reply_comment` 派发后立即 `closeCommentEditor()`（关掉再恢复 `ShowAnnotations`）；AI 的 `add_comment` 早有同样处理（dev-board#1105）。**新增任何派发 InsertAnnotation 的命令都要接上它**，不要用等待来躲。
- 回归：`npm run test:lowa-comment-keyboard`（真键盘，四种修订视图，加批注与回复，核保存后的 docx）。

## 输入法中间态光标（dev-board#1597）

LOWA 与原生候选在组合期间显示同一个持有焦点的真实 input，保留浏览器的中间选区与长串水平滚动；测量节点保持隐藏，不再用纯文本预览冒充输入过程。LOWA 将可见输入框放在正文光标上方，结束恢复透明锚点，避免 #606 正文下划线重叠。原生候选在撤权、暂停、离开视口时隐藏。Word/Calc/Impress共用 LOWA 路径；PDF 的 FilePreview 浏览器 iframe 不经过它。验证含 ime-composition、document-input 与真实 LOWA ime-underline 像素回归；真实 Calc 单元格与 Impress 文本框的中间光标、取消、中文提交及 XLSX/PPTX 显式导出重开分别由 ime-calc-preedit、ime-impress-preedit 验证；这不代替产品自动保存。搜狗真机与原生候选完整保存重开仍需另验。

## WASM 提示框输入穿透（dev-board#1515，补充候选）

Calc 隐藏原生 chrome 后，表头贴画布顶部，尺寸提示框可落在鼠标旁；旧 compositor 的 5px 命中外圈会截走后续移动/释放。VCL `HelpTextWindow` 本身已鼠标穿透，但 QtFrame 与 WASM 命中层丢失此语义。源码补丁仅在 WASM 的 `SalFrameStyleFlags::TOOLTIP` 分支附加 `WindowTransparentForInput`，Qt `windowAt` 跳过带此标记的窗口。不能按 `Qt::ToolTip` 类型一概排除，LO 的交互式组合框 popup 也用该类型。补充候选 r7b 已编译，旧r7裸画布列拖动失败/新r7b两种DPR114项通过，原生字体下拉框两种DPR可选可撤销；实际结果与未归因的首轮初始化超时见 `desktop/lowa-build/RECIPE.md`；禁止仅隐藏提示框或用原生工具栏有上方空白的路径冒充裸画布通过。

## 拖选期间滚轮翻页（dev-board#1393）

`get_cursor_rect()` 默认只读光标，不再读取 `selectionRects`。端点测量会通过 `gotoRange` 临时移动视光标，后台审校在 wheel 后调用它会拉回视口并打断正在进行的鼠标选区。只有 `zetaOfficeSelectionDrag.refreshSelection` 在鼠标松开后显式请求 `{selectionRects:true}`；普通 IME/审校读取不得隐式开启。非空选区的普通光标回包不清除已缓存的端点，折叠光标仍清除；键盘选区通过 `sel_changed` 刷新。

Qt 滚轮本身不更新静止鼠标下的选区终点。原生左键拖选期间，画布 wheel 后同步补两次 mousemove（偏移 1px 再回实际位置，避开 Qt 同坐标过滤）；Ctrl+wheel、已选文字搬移、mouseup/blur 后不补。回归 `npm run test:lowa-drag-wheel` 使用真实引擎、多页带修订文档与开启的审校状态，覆盖上下滚轮、反向选择、快速松手、全文与修订保留；同时跑 `selected-text-drag-move.mjs` 防止破坏选中文字搬移。松手后的显式端点测量仍可能产生小幅原生可见性调整，本修复不承诺所有选区几何读取零滚动。

## 大段粘贴与文本边界（dev-board#1172/#1173，2026-10-10）

覆盖层 Cmd/Ctrl+V 读取剪贴板纯文本后走 `replace_selection`，不是 `insert_at_cursor`。整次替换（含字符级修订分支）须配对 `lockModel/unlockModel`，用 `finally` 释放；否则多段粘贴会逐段触发布局与 JS 修改监听。`test:lowa-paste-large` 通过真实键盘和浏览器剪贴板测试 180 段约 1.8 万字、HTML+纯文本剪贴板、长单段、继续输入及导出重开全文一致；富文本剪贴板仍沿用原有纯文本粘贴语义，不代表保留 HTML 格式。

## 编号与可选版面检查（dev-board#1176/#1177，2026-10-10）（节选）

选中文字鼠标拖拽移动（dev-board#1286）：LOWA Emscripten/VCL 画布未接入平台原生 DnD，左键在非空选区内按下会立即把选区清掉。`get_cursor_rect` 在 `collapsed === false` 时经 `readSelectionCaretRects`（`suppressSelectionEvent` 屏蔽临时游标移动的 `sel_changed`）返回 `selectionRects: { start, end }`；`zetaOfficeSelectionDrag.js` 在 `#canvas` capture 阶段命中选区包络盒时拦截 `mousedown`，调 `stash_selection_for_drag`（属 `FINAL_TEXT_READ_ACTIONS` / `DOC_READONLY_ACTIONS`，先清理临时 `__ai_anchor_*` 书签再保存源 TextRange 与 `getTransferable()`）；移动 <5px 松开则补发合成点击正常落光标，≥5px 进入拖拽则放行 `mousemove` 让原生光标跟随落点，松开时调 `complete_selection_drag` 在单次 `UndoContext('移动文字')` 内对比源/落点、删源插目标（保留富文本格式与修订开启时的删+插 redline）并重选新位置文字。`editor-main.js` 存在 1Hz 合成 `window.resize` 心跳，几何缓存失效须比对真实视口与 canvas 尺寸。回归：`tests/lowa-unit/selection-drag.test.mjs`、`tests/lowa-e2e/selected-text-drag-move.mjs`。

## 已知地雷（节选）

- **`.uno:Escape` 会让顶层窗口退出全屏，别再派发它（v0.44.1 真机走查 D1，2026-09-15 真机 r5 无头探针）**：引擎在 `bootDoc` / `retarget` 里把 `getContainerWindow().FullScreen` 钉成 true（唯一出处 `ensureFullScreen()`），画布里才只有正文；`.uno:Escape` 把它退回去，VCL 于是画出自己的标题栏（「未命名 1 — ZetaOffice Writer」）和边框，正文缩在那个小窗里（实测容器窗口 800x576 → 785x691）。**事后补救补不准**：退出全屏**异步生效**（派发它的那条命令里读回 `FullScreen` 仍是 true、几何还没变，下一条命令才看到，实测一轮 20ms 的 macrotask 就翻了）；`FullScreen = true` 只找回标志位（标题栏没了）、尺寸仍是 785x691；`setPosSize` 回画布尺寸自己又会把全屏退掉；`.uno:FullScreen` 是开关语义（在 true 上派发 = 退出全屏）。所以 `ui_command {name:'escape'}` 现在走 `deselect()`（`ctrl.getViewCursor().collapseToStart()`），`escape` 不在 `UI_COMMANDS` 那张 `.uno:` 表里了。
- **用户按的 Esc 按事件落点分两路，这条分法是真机实测出来的（同上）**：
  - 落在**画布**上（Qt 抢了焦点，典型是 Writer 自己的原生右键弹窗开着）→ 覆盖层一个字都不碰，让它继续冒泡。**引擎自己的按键处理是唯一关得掉那个弹窗的路子**：宿主一 `stopPropagation`（或改成派发 `.uno:Escape`）就出事——前者弹窗关不掉、压在正文上（lowa-e2e `context-menu.mjs` 组 4 抓到），后者弹窗关掉了但**选区被清空**（组 6 抓到，该组明写「Escape closes the native menu without clearing the selection」）。可见 **Qt 的 keydown 监听在冒泡阶段**，不是捕获阶段。
  - 落在**覆盖层输入框**上（正常打字状态）→ 引擎不管它（Chromium/Qt 不从 `<input>` 里抢键，实测这种 Esc 引擎选区一动不动；打字也不会双份进文档就是同一个原因），所以宿主自己发 `ui_command escape` 取消选区。
- **覆盖层的控制键在 document 捕获阶段还有一层代收**（`onDocKeyDownCapture`，v0.44.1 真机走查 D8）：Tab/Enter/方向键/删除键不一定落在覆盖层输入框上（Qt 会在某些操作后把焦点抢回画布，合成键事件也可能直接打在画布上——真机现象是「候选出现后按 Tab 没反应，只能用鼠标点」）。落在**画布或 document 本身**的按键交给同一个 `onKeyDown`，处理掉的再 `stopPropagation`（Esc 是唯一的例外，见上一条：画布上的 Esc 原样让给引擎）；**输入框自己的事件不碰**（它的监听器已经处理过，碰了就是处理两遍），宿主自己的 DOM 面板（写作辅助 / 即时审校 / 审阅气泡）里的按键一概不碰。
- **IME 覆盖层的「吞掉尾随 input」闩不能无条件置位**（`zetaOfficeImeOverlay.js`）：`compositionend` 之后浏览器**不一定**补发 input 事件（中文态标点直接上屏、组合被取消都不发），闩挂着不解就会吃掉用户随后敲的第一个字符——真机现象是「中文标点要按两次才过去」。判据用 `inputType`（只吞 insertCompositionText/insertFromComposition），并且无论如何在下一个宏任务解闩，绝不让它跨事件循环存活。
- **「提前确认」不许把 `composing` 和输入框一起清掉**（`zetaOfficeImeOverlay.js`，dev-board#606）：#600 让一条非空的 `isComposing===false` 插入事件提前上屏，但那一刻**浏览器/系统的组合往往还开着**（macOS marked text）。旧实现顺手 `composing = false` + `doCommit` 里 `input.value = ''`，于是同一次组合的后续 input 事件走「非组合」分支被逐字 `insert_at_cursor` 写进文档（真机：一行里混进 `wenjianzi` 这种拼音字母），keydown 守卫 `if (composing || ...)` 也随之失效，Backspace/Enter/方向键被抢走；清空 value 还作废了 Blink 的组合区间，正文位置没有 preedit、候选条停在旧锚点不跟光标。现行契约：`composing` **只**由 compositionstart/compositionend 翻转；提前确认只提交一次并置 `compositionCommitted`，**不动 composing、不清 value、立即 return**；`input.value` 由 compositionend 统一清；compositionend 按 `committedText` 前缀差量补提交（同串不重复、更长只补尾巴、完全不同整串补上），**不要**在 compositionupdate 复位 `compositionCommitted`（那会把 #600 反向踩回去）。jsdom 用例在 `tests/revision-view/ime-composition.test.mjs`，真引擎在 `tests/lowa-e2e/ime-commit.mjs` 的 `confirm-then-continue` 轮（还原病灶即转红：一轮里 3 次 insert_at_cursor 而不是 1 次）。
- **组合中的文字要用独立预览条显示**：覆盖层的 `<input>` 压在画布上，必须全透明（显字会与正文叠印），所以「输入过程」看不见。预览条不依赖光标映射，未点过画布 / 映射失败时照样可见。
- **输入框必须 `opacity: 0`，只靠 `color: transparent` 不算透明**（`zetaOfficeImeOverlay.js`，dev-board#606 复测未过那一条）：`color`/`caretColor` 只管字与插入符，浏览器给**组合中的文字**画的输入法标记（ImeTextSpan，真机搜狗是蓝色下划线，无头 Chrome 是一条高亮底）用的不是 `color`——于是中文组合期间正文光标后面凭空多出一根线，宽度约等于拼音串。`opacity: 0` 不动布局：输入框照旧持有焦点、`getBoundingClientRect` 照旧贴着光标（系统候选窗按它定位），`compositionupdate` 照常触发预览条。**不许改用 `visibility: hidden` / `display: none` 藏**——那会连焦点和 IME 一起掐掉。回归 `npm run test:lowa-ime-underline`（`tests/lowa-e2e/ime-underline.mjs`）（真引擎无头，组合期间对光标右侧那一条做像素恒等比较；基线里先用一次合成 `compositionupdate` 把预览条摆出来，否则它的投影会漫进取样区）。
- **触控板捏合必须在 canvas 上 `preventDefault`**：Chromium 把捏合报成 `ctrl+wheel`，不拦就是浏览器缩放整个 webview 页面（工具栏跟着放大、画布发糊、IME 像素映射基准作废）。拦下来改派 `set_zoom`（`ViewSettings.ZoomValue`，先切 `ZoomType=BY_VALUE` 否则自动模式会把值算回去；两个属性都是 sal_Int16，必须 `shortAny()`）。

## AI 审校（dev-board#547，形态改造 #723/#724，命名与开关归属 #749）（节选）

IME 光标定位优先用 `XController.getViewData()` 的实时分号数据与 VCL 编辑子窗坐标；该格式不是 UNO 公共字段契约，当前只对锁定的 LOWA 24.2.8-zhcn-r4 验证，解析或窗口匹配失败必须退回点击校准——但**点击是最后一条兜底，不是第一条**：`computeRect()` 每次原生读取成功都顺手把 `anchor`（实时原点偏移）按原生几何重新推出来，所以下一次窗口匹配失败时映射的是真光标几何而不是一次陈旧的点击（dev-board#725）。窗口按「可见区尺寸」在窗口树里认，期望尺寸由 twip 经实时 DPI 换算而来、与窗口自己的整数像素尺寸之间有舍入误差，**容差要随 DPI 放大**（`Math.max(2, Math.ceil(2 * dpi / 96))`，96dpi 下仍是 2，125%/150% 是 3，2x 是 5），固定 ±2 物理像素在分数 DPI 上会认不出编辑子窗。回归 `npm run test:lowa-native-caret`（`tests/lowa-e2e/native-caret-dpi.mjs`，DPR 1 / 1.25 / 1.5 / 2 × 两档缩放各读 20 次）；**注意：无头 Chromium 的 DPR 模拟在 macOS 上四档全部 0/20 失手，即原容差本来就够用，这条容差放宽属未复现的硬化，Windows 真机未验证**。VCL 窗口尺寸使用物理像素，必须用 component 的 `convertPointToPixel` 读取实际 DPI；固定 96 会使 Retina 匹配失败。worker 坐标含 component/child 偏移，宿主再补 canvas 与 container 的实时菜单高度差（隐藏菜单时为 0）；CSS 宽度比负责 DPR/缩放换算。100%/194% 长文档验证已覆盖。异步 `get_cursor_rect` 必须只允许最新请求落位，避免旧响应覆盖新光标后把补全菜单带回旧位置；缩放、滚动后的下一次输入或移动重新读取实时几何。

## 跨格式输入与保存调度（dev-board#1499/#1500/#1512/#1513）

- `zetaOfficeImeOverlay` 的真实剪贴板调用携带 `clipboard:true`。Impress 活动文本由 Outliner 持有，直接写形状模型会被编辑缓冲覆盖；剪贴板粘贴走原生键盘通道，保留当前光标、选区和文字格式。**折叠光标也可能返回形状集合**，不能据 `getString` 缺失就退回形状 setter。插件/AI 无该标记时保留原形状模型命令契约。成功投递不是内容成功，真实验收须看正常自动保存文件与重开内容。
- Calc 复制直接读取真实连续区域 `getDataArray()`；超过 50,000 格或非连续多选明确拒绝，禁止静默截为100行/50列。粘贴沿用500行/100列写入边界；失败经 guest `input-error` 在宿主持续显示，可关闭。复制失败或截断不得继续剪切；Calc 剪切清除所选格的值、日期、字符串和公式，保留格式，不能用 Backspace 代替整块清除。
- 宿主只读状态/导航/字体/缩略图不更新编辑空闲计时；真实 guest 键盘、指针与滚轮事件以及 modified 更新交互时间。保存屏障、修改后再次标脏、失败暂停、版本恢复保护仍保留。
- `OfficeNavigation` 合并在途读取，切页直接使用返回清单；工具栏状态提供当前页/表及数量。普通修改只失效当前页，未知/结构变化保守失效全部。缩略图仅可见项加一个邻项、逐项让出事件循环；输入、未保存、保存中不启动新图，每次开工前复核。单页在途时再次修改须丢弃旧图并重画，不能将旧结果重新标为最新。
- 回归：`tests/lowa-unit/clipboard-selection.test.mjs`、`tests/revision-view/clipboard-errors.test.mjs`、`tests/toolbar/office-navigation-scheduling.test.mjs`、`open-critical-path.test.mjs`。组件/模拟事件测试不等于 macOS 实际中文候选窗测试。

## 格式刷（dev-board#2165；PPT 缺口 dev-board#2168）（节选）

- **拖选中途不许跑选区端点读取（dev-board#2196）**：`get_cursor_rect({selectionRects:true})` 为量选区两端要临时挪视图光标；它若在鼠标按住期间执行，这次拖选到 Writer 那里就成了一次点击（格式刷只刷上段落格式，普通拖选丢选区）。真引擎上在拖到一半时发这条读取，r11 与 r14 都必现；不带 selectionRects 的读取无害。宿主只在松手后发它，但 worker 按顺序执行命令，队列里有活时它会晚几百毫秒落进下一次拖选。所以 `zetaOfficeSelectionDrag.refreshSelection` 先等执行器 `whenIdle()`（`libreofficeExecutorClient`：没有命令在等 worker 回包），再查一次没按着键才发；2 s 内不空闲就放弃这一次。别把这条读取改回「定时器一到就发」。单测 `tests/lowa-unit/selection-read-idle.test.mjs`。
- **宿主闸门之外还要引擎侧的按键状态（dev-board#2538）**：页面在「没按键、队列空闲」时发出的那条读取，送到 office 线程时 Writer 可能已经处理了下一次按下（CI 的 Linux 机器上必现于第一次拖选：格式刷只刷段落格式，`runs:1, painted:false, jc:center`）。`office_thread.js` 的 `installMouseClickTracking` 随右键拦截一起在每个控制器上装 `XMouseClickHandler`（在 Writer 自己的按下/松开处理里同步回调），按着时 `readSelectionCaretRects` 直接返回 null，不挪视图光标。回归：`format-painter.mjs` 的「selection read during a held drag」两项（拖到一半发这条读取，去掉守卫即红）。
- **同一点再按一次会被引擎算成双击（dev-board#2539）**：点击次数由引擎自己数（VCL `ImplHandleMouseEvent`：与上一次按下相距 2 px 内、按引擎的时钟不到 500 ms 就是双击），不看浏览器的 `detail`。格式刷开着时双击＝选中一个词再刷，结果只刷上那个词、段落格式不刷（Word 部分加粗、对齐不变）。Mac 上把两次按下压到 450 ms 即必现、520 ms 不现；Windows 上实际间隔约 0.6 s 也偶发（引擎时钟与真实时间的偏差来源未查明）。`format-painter.mjs` 曾在 TARGET two 同一点按两次（单次刷之后的「不刷」拖选与常驻的第一次拖选），现在前一次改成从右往左拖。写新的鼠标 e2e：同一点的两次按下要隔开 1 s 以上或换起点。Excel 同理（dev-board#3073）：点过 B3 再从 B3 拖选，被算成双击就是打开单元格、一格都没选中，之后按回车一路往下写到「选区」外；`calc-save-after-cell-edit.mjs` 在两次按下之间先点一下别的格，并先断言拖选确实选中了 B3:B5。
- 测引擎时注意：`LOWA_ENGINE_DIR` 直接用构建产物目录时，`soffice.js` 没经过 `fetch-lowa-assets.js` 的 `stripEmbindLeakWarning`，每次 UNO 调用回 JS 都要造一次 Error 堆栈（实测 get_ui_state 约 35 ms，打过补丁约 2.5 ms），与产品不一致；对比引擎前先给它套上同一补丁。

## 点击与打字按先后生效（dev-board#3203）

- **病因**：键盘命令走消息通道，鼠标事件由 Qt 代理进引擎线程自己的事件队列，两路互不排序。引擎忙时点击会越过还没执行的「Shift＋方向键」，从点中的格重新拉开选区，第一个字经 `replaceSelection` 把整片格子清空。
- **排队**在 `zetaOfficeInputOrder.js`（`editor-main.js` 把 `isOrderedInput` 的命令交给它）：普通点击直接送达。前一键或前一次单击还在等回执时，就在 window 捕获阶段扣住主键按下的整组事件，等前面的命令答复后用合成事件（`awdReplayed`）重放。每次画布松开后问一次 `get_click_seen{count}`，引擎处理过这一下，后面的字才执行。30 s 等不到就不写，回 `INPUT_NOT_TAKEN`，宿主说明是哪些字。
- **单击分别确认**：关菜单的空白点击可能没有回执，250 ms 后点另一格必须另等一次确认。重放按下时，队首的字属于这次点击。点过「详情」再回到原处时，浏览器报两次单击，Writer 仍可能按双击选中整个词；窗口失焦后回到同一点的单击沿用重放间隔，真正的双击、三击仍连续转交。守卫：`LIST_CLICK_ONLY=details node tests/lowa-e2e/list-click-typing.mjs`（修订表格、撤销与另存重开），`ONLY='two distant clicks' node tests/lowa-e2e/click-then-type.mjs`（分别漏前后两击）。
- **引擎没收到点击和「点在滚动条上」要分清**：`get_click_seen` 带上点击坐标，worker 的 `clicksOnDocument` 逐层找坐标下的子窗口，回 `missing`（落在正文、格子、幻灯片上却还没收到的次数）。`missing` 为 0 直接放行；大于 0 就接着问，引擎能答话之后满 2 s 仍没到，就拒收后面的字，直到有一次点击真的到了。别改回「答得快就当滚动条」：真应用里点击晚几百毫秒进引擎，后打的字把选中的词盖掉，状态栏还写「已保存」。判断不了（回 null）才走旧规则（超过 1 s 且有选区就拒收）。
- **扣住按下时不能吞掉聚焦**：键盘不在本页时只拦事件传播、不 `preventDefault`，再经 `focusGuard.allow` 取回键盘，否则后面的键全部无声丢失。在窗口外松开的，下一次按下或没按键的移动就当作已松开。扣住期间画布位置、尺寸变了就不按旧坐标重放，报 `click-lost`。拖动选中的文字期间打的字用 `hold()` 等它落好。
- **收到却没写进文件必须有提示**：编辑页把排队状态报给宿主（`input-waiting{keys,click}`）；`user-input` 带上打给正文的字符，停手 1 s 后 `probeTyping` 若得到「引擎已处理完、文档没变」，宿主就点名这些字（`editor.notApplied.inputNotTaken`）。还在排队或引擎没答话时（`typingUnsure`）状态栏不写「已保存」。点击落在编辑区的宿主页上，同样提示并还焦点。宿主页和编辑页都没收到的键无从提示。
- **只进去一部分也要提示**，分两段查。**页面段**（覆盖层 `awaitCharacter`）：每个会出字的键都要等来自己的 `input`，300 ms 后仍没有、再等 300 ms 也没有，就报 `input-error` 点名；组合键、按住连发、输入法处理中的键不算。**引擎段**（`office_thread.js` 的 `typedRun`，只有 Writer）：一段连续打字结束时，`CharacterCount` 的增量不得少于打进去的字数，少了就 `post('typed-short')`，宿主提示 `editor.notApplied.typedShort` 且不写「已保存」。比的时机：停手 1 s、每次鼠标按下、任何别的改动或移动命令之前、存盘导出与关文件前（`get_doc_kind{settle}` 前先等 `overlay.typedIn()`，最多 1.5 s）。修订表格新增行的空单元格里有引擎自己的零宽占位字符（U+200D）：单独时算一个字符，字写在它前面以后两个合起来只算一个。`cellMarks` 只数单独成字符的那些并把差数加回来，否则末格按 Tab 新增一行再打字会误报。引擎只在文档「已改过」时重算字数：刚存盘、或撤销回存盘时的样子以后，读到的是之前的旧数，拿它当起点会误报少字。起点一律经 `countBeforeTyping` 取（没改过时临时标成已改过再读，随即还原，宿主收不到）。`CharacterCount` 首次读要排一遍字数（20 万字约 85 ms），由 `prepareCharacterCount` 在空闲时先读，之后每次 0.3–3 ms。
- **引擎段宁可不算的**：盖掉选中内容的那一键、粘贴、隐藏文字、会与前一字合并的字符（表情、组合符号、印度系与泰老缅高棉文字，见 `JOINING_CHARS`）、别的命令还在跑时打的字、刚打开约 1.5 s 内的字、Excel 与 PPT。写进去以后又被别的编辑去掉的也查不出。加新命令时不用登记：除纯读取外的任何命令都会结束这一段。
- **按键次数（只进测试包）**：构建时带 `VITE_EDITOR_KEY_COUNTS=1` 才有。宿主页、编辑页、引擎各记「次数、第一次、最后一次」，另有 `beside`：点文档前后 1 s 内落在外部控件上的键数。停手 2 s 写一行到 `desktop.log`（`type: editor-keys`），每打开一次文件换一个随机段号；不记键、不记文字、不记文件名（`desktop/main/editor-key-counts.js` 只放行数字与段号）。引擎没答话时 `engine` 为 null。取最后一行：`grep '"type":"editor-keys"' ~/.aiworkdeck/logs/desktop.log | tail -1`。开关见 eng-infra 的 `ci-details.md`。
- **一次点击＝从按下到引擎答复松开**：这中间打的字一律排在它后面；按住不放超过 5 s 就拒收并点名。Writer 报了松开、选中却和按下前一模一样时，`get_click_seen` 仍回 `missing`（`pressSelection`），不放字进去盖掉它。
- **先点后打、字却先到**：只凭事件自带的 `timeStamp` 认定。按下的时间早于已执行的键，就用 `take_back_typing{items}` 把这些键做的事整组撤回，再排到点击后面重做；中间有别的编辑、撤不干净、PPT，一律不动文字，报 `typed-early`（`editor.notApplied.typedEarly`）。先打字替换选中、再点别处的，时间对得上，替换保留。盖过选区的键在撤销标题里带零宽标记，靠它找回自己那一步。
- **字落在宿主页上**：宿主用 `host-key{key,text,at,press}` 转给编辑页（时间换成系统时钟），编辑页按时间插队；等 1 s 仍没有在宿主最后一次按下之后点过画布，或时间相差不到 5 ms 分不清，就拒收并点名。
- **字落在外部控件上**（目录树、按钮、标签、对话框、聊天框、查找框；刚点过文档，编辑页还没收到那次点击）：`handleHostPageKeyDown` 不看焦点下结论，`askWhoseKey` 带上键的时间、宿主最后一次按下的时间（`hostKeyOwner.js`）去问编辑页，`zetaOfficeInputOrder.js` 的 `ownerOf` 按「键之前最后一次按下落在哪」判：在文档上就按原次序写入；在控件上就归控件，不提示；分不清就提示、不写。已经进了输入框的字只提示，不搬走、不重复写。控件自己用掉的键（`defaultPrevented`，按钮上的回车空格）也只提示。等点击最多 1 s。键落在控件上时输入法没启用，首字母按普通字母写入；1.5 s 内接着组字，就报 `editor.notApplied.letterBeforePhrase`。落在插件 iframe 里的键宿主看不到，管不到。
- **点提示里的按钮不算离开文档**（`hostKeyOwner.js` 的 `onNotice`：`.enr`，即编辑器上方那一行提示，里面除输入框外的部分）：不记成宿主的按下，之后打的字按次序进文档，不等再点一次正文；空格归按钮，用 Tab 走到按钮上的键归按钮。新增放提示的容器要登记进 `onNotice`。
- **点回文档的那一下被菜单或弹窗吃掉**，分三类：
  - 透明遮罩的菜单挂 `v-awd-outside`（`utils/outsidePress.js`）：遮罩自身不收鼠标，里面的挡板在文档处开洞，那一下直接落到文档；编辑页报 `pointer`，`documentPressed` 再把所有开着的遮罩各点一次来关菜单，300 ms 内把被还给按钮的焦点收回。菜单开着时键盘仍归菜单（`modalFocusGuard.js` 的 `menuOver`，焦点进框体先等 150 ms 再拉回）。文档上还盖着别的整框层就不开洞。代价：菜单开着时，滚轮和悬停会作用到文档。
  - 弹窗的暗底照旧挡住点击。`noteMissedPress` 发 `press-missed`，编辑页从那一刻起拒收并点名（这条通知可能比头几个字晚到：已经写进去的收回来再点名，收不回就提示核对；排着队的字按打字时刻比），直到文档真的被点到、光标被放好（`caretPlaced`）或用户点了别的控件。点暗底关掉的弹窗不还焦点，按 Esc 关的才还（`modalEscape.js`、`AwdDialog.vue`、`AssignmentsPanel.vue`）。
  - 如果 `host-key` 先取走了后打的字而引擎撤不回，`stayed` 只保留时间和文字。撤回失败时和收到 `press-missed` 时都检查一次，写在旧位置的字只提示一次，与没写进去的字分开说明。上一次点击丢失后，下一次按下到松开之间打的字等本次回执，不能在松开时按上次失败拒收。真引擎回归用 `ONLY='after a lost click|host key before missed' node tests/lowa-e2e/click-then-type.mjs`，写出临时 DOCX 和 PPTX 后在新引擎读回。
  - 靠 document/window 监听来关的菜单不吃点击，不用处理。
  - 引擎自己的右键菜单（没选中文字时）画在画布里，关它的那一下引擎不报。`zetaOfficeEngineMenu.js` 比三张缩小的画布图（右键按下时、点击时、之后）认出菜单的位置：点在菜单外，就把那一下重放给文档，后面的字排在它后面；点在菜单项上，不再等，字照常写；紧挨边线、图读不出、带 Shift 或拖选，就拒收并点名。中间按过键或滚过轮就不比。
  - 右键之后浏览器的焦点留在画布上，左键松开后要过一个 `setTimeout` 才还给输入框（实测 6–18 ms）。这之间的第一个字会由引擎直接写进原来的框或格，绕过所有先后保护。所以松开左键就当菜单已关，照普通点击用 `armClickHandoff` 接住；只按下没松开时不接。守卫：`evict-save-first.test.mjs`「a letter right after the left click…」。
  - 守卫：`outside-press.test.mjs`、`input-order.test.mjs`、真引擎 `ONLY='right-button' node tests/lowa-e2e/click-then-type.mjs`、真工作台 `LIST_CLICK_ONLY=menus node tests/lowa-e2e/list-click-typing.mjs`（Word、PPT、Excel）。
- **插件页面与键盘**（两件事）：① 插件页面载入后才给自己的输入框取焦点，那时用户可能已点回文档。`outsidePress.js` 记下点文档时屏幕上有哪些 `iframe.plugin-iframe`，它们没经用户点击就拿走键盘，立刻还给文档，每次点击最多还 3 回；用户点进去时主窗口会先得到焦点，据此区分。只在桌面端核过。② 点进插件的输入框却打不进字，是 Chromium 把键送到了那个框架、却没给它页面焦点，在 `desktop/preload/preload.js` 里补，见 eng-infra 的 `webrtc-ports.md`。
- **查找框、「替换」与点击**（三类文件都有，用户点回文档后不许再动选区）：查找会挪选区，又比用户慢（打字后 350 ms 才发，引擎忙时更晚）。工具栏给 `find_navigate` 带 `askedAt`（最后一次输入的时刻），编辑页经 `inputOrder.search()` 执行：那之后按过文档或打过字，就不发，回 `superseded`；已在跑的，后来的点击和字排在它后面。`replace_selection` 也带 `askedAt`（查到那处的时刻），`movedSince` 为真就不写，工具栏重新查到再换；查的时候用户又点了文档，就不换。拦在编辑页而不在工具栏清定时器，因为已经发出去的那次也要拦。「全部替换」（Excel、PPT 的「替换」也走 `find_replace`）、大纲和批注跳转、处理修订、插图等做完会自己选中一处的宿主命令列在 `movesCaret`：照做不作废，没回包时后来的点击排在它后面；点击比命令先到编辑页的，`find_replace` 按 `askedAt` 带上 `stay`，做完不再选中第一处；新增这类命令要进那张表。点击排在命令后面、命令又让画面滚动了的（Excel 每次查到都把那格滚到左上角），同一个屏幕位置底下已经是别的字或格：不补这次点击，提示再点一次。worker 在命令前后各读一次 `viewShown()`，变了就在回包里带 `scrolled`；会滚动的新命令要进 `SCROLL_TOLD_ACTIONS`。没有防护的：查到以后选区被撤销、大纲跳转或 AI 改动挪走（不是点击）。
- **撤销「全部替换」以后只留一个光标**：引擎撤销时把换过的每一处同时恢复成选中（多重选区），以后的点击不取消它，后面打的字就一直被扣住、约 2 秒后拒收。`office_thread.js` 的 `undoStep` 每走一步后调 `dropManySelected()` 收成一个光标（只在 Writer 里有两处以上选区时才动）。守卫：真工作台 `LIST_CLICK_ONLY=menus node tests/lowa-e2e/list-click-typing.mjs`（不设 `LIST_CLICK_FIND`）里 Word 的右键菜单那条，它必须紧跟在替换那组撤销之后。
- **收回首字母时又来了点击**：`takeBackLate` 把收回的键排在所有比它早按下的点击之后，不只排在引起收回的那一次之后；双击的两下可能都比首字母晚到。守卫：`input-order.test.mjs`、真引擎 `ONLY='two clicks' node tests/lowa-e2e/click-then-type.mjs`。
- **扣住按下时覆盖层收不到它**：覆盖层靠自己的 `mousedown` 打开 `clickHandoff`，而扣住的按下到不了那里；键盘却照样被带到画布上，这时的首字母会由引擎直接写进当时的选区。所以 `onPressHeld` 末尾调 `overlay.expectKeys()`。从外面点回来时浏览器先给输入框焦点、紧接着给画布，所以扣着按下期间输入框的 `focus` 不能关掉这个窗口（`pressHeld`）。守卫：`tab-switch-input-isolation.test.mjs`「a press that is held back…」、真工作台 `LIST_CLICK_FIND=1 LIST_CLICK_ONLY=menus node tests/lowa-e2e/list-click-typing.mjs`（用 `__timersLate` 把这段空隙放大）。
- **关文件、保存要等扣着的字**：编辑页处理 `get_doc_kind{settle}` 先等 `typedIn()` 再等 `inputOrder.emptyBy()`，合用 1.5 s 上限；还有字扣着就答 `settled:false`，标签留着。`runFlush` 在有字等待（`_inputWaiting.keys`、`keysAskedAbout()`）时也走 settle。只在宿主侧看 `_inputWaiting` 不够：引擎忙时它还没送到。守卫 `flush-save-settle.test.mjs` 的「typed behind a click」。
- 重放保留双击、三击、拖选、Shift＋点；分开的两次单击重放时至少隔 600 ms，否则引擎算成双击。扣住点击前先提交正在组的字（`onPressHeld`）。
- **崩后光标**：`get_view_position` 另带 `place`（段落或单元格连同前后文字），`restore_view_position{crashed,hold}` 只在文字对得上时放回。放不回，worker 就拒收编辑类命令（`inputHeldRefuses`），直到用户点一下正文；滚动条、工具栏不算。宿主显示 `editor.engineClickToType`。PPT 崩后一律先点一下。还没点就就地重载（AI 改文件、退回版本），拒收跟到新文档上（`retarget`；换成空白或只读文档就解除）。
- **载入期间存下的按键**：平常打开、切换照旧补写；只有崩后重装（`_engineLostKeys`）不补写，字列在恢复提示里。两者别合并。
- **第一次打开时引擎就没了**（存基准把引擎弄坏后自动重开，或页面没了）仍算平常打开：以 `_documentOpened`（文档真正显示过才置真）为界，之前 `remountEditor` 走 `keepHandoffForFirstOpen` 留住已打的字，不要求先点。别用 `ready` 判断，打开失败时它也是真。守卫：`tab-switch-input-isolation.test.mjs`；真引擎走查 `LOAD_HANG_ONLY=E node tests/lowa-e2e/load-hang.mjs`。
- 回归：`npm run test:lowa-click-then-type`（真引擎）、`tests/lowa-unit/input-order.test.mjs`、`tests/lowa-unit/input-not-lost-silently.test.mjs`、`tests/lowa-unit/host-key-owner.test.mjs`、真工作台 `LIST_CLICK_ONLY=owner node tests/lowa-e2e/list-click-typing.mjs`、`tests/lowa-unit/evict-handoff-interaction.test.mjs`。PDF 不走本引擎的输入路径。
