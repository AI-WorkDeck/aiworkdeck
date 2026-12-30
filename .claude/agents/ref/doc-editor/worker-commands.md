# doc-editor / 样式画像、证据书签与零散命令

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## LO chrome 的取舍（自建工具栏路线，spike 已验证）（节选）

- **本引擎不支持尾注**：`insert_endnote` 设 `IsEndnote` 时抛 IllegalArgumentException（脚注正常）。工具栏刻意没有这一项；e2e 组 26 锁住「明确拒绝且给出可读原因」，将来引擎支持了那条会红，提醒把菜单项加回去。
- **`insert_footnote` 之后视图光标停在脚注区里**：紧接着的 `select_all`/`replace_selection` 会打在脚注上而不是正文。
- **`replace_selection` 处理不了跨表格的选区**：静默什么都不改。验证"还能编辑"要用 `insert_at_cursor`，别用 select_all + replace。
- **查找导航不要用 `find_text_locations`**：它每个匹配插一个锚点书签，书签会跟着文档存进 docx（用户只是搜个词）。用 `find_navigate`（findFirst/findNext + `compareRegionStarts` 定位当前序号，只动视图光标）。
- **`find_navigate` 的定位参数（dev-board#2506）**：`fromStart:true` 不看当前光标、从文档开头数；`occurrence:n`（1 起，隐含 fromStart）落第 n 处，不足 n 处落第一处并回 `occurrenceMissing:true`。Calc 在 fromStart 下按工作表顺序查全部**可见**表（隐藏表不查；超扫描上限的表跳过），扫描时 `sheet_search` 带内部参数 `__noActivate`（`resolveSheet` 不切活动表），只有最后选中命中格才切表——没找到时用户留在原表原格，Impress 跳页并选中含引文的形状（不是形状内的字）。带这两个参数时整条命令包在 `withViewOnlyChange` 里（disableSetModified），再加一道不触发自动保存的闸。宿主 `LibreOfficeEditor.consumeLocator`（插件「在原文中打开」、依据窗格、文件链接、AI 引用）只用它和 `goto_bookmark`，**不许回到 find_text_locations**——那条路让带定位打开的文档被自动保存改写（走查 T-B-hash-02）。真引擎回归 `npm run test:lowa-locator-no-write`（Word/Excel/PPT 各验未报 modified、isModified=false、选中引文、occurrence、fromStart；Excel 找不到时不切表、隐藏表不计数；定位后真实按键编辑照常报 modified 且 isModified=true；另有旧路径对照组；已接进 CI 的 LOWA job）。宿主先查整句引文（至多 500 字），找不到依次退用前 200 字、第一段、第一句（至多 40 字）——插件 `ui.openFile` 的引文换行已被 `sanitizePluginLocator` 压成空格，跨段引文只能靠第一句。**截短只截在词边界**（dev-board#2513）：英文按字数截会停在词中间；中日文、泰文按字截即可。Writer 另收 `extendToWordEnd`（匹配末字与后一字都是空格分词文字的字母数字时，选区往后补到词尾，至多 64 字——表格审阅的定位句在后端被截成 120 字，落在「…prior written con」）与 `contextAbove`（先把视图光标放到引文起点上 3 行再选引文，标题留在视口里），回执带 `text`（实际选中的文字）。宿主把它记在 `_locatorSelection`，`isLocatorSelection(text)` 认出「定位造的选区」：`activeSelectionContext.readActiveSelection` 不做成 AI 对话框的「已选中」胶囊，`readActivePointer` 发送时也不带；读到别的选区即作废。Excel/PPT 定位不产生胶囊（选区胶囊只读 Writer）。回归 `tests/evidence/locator-quote-cut.test.mjs`、`tests/tab-visibility/active-selection-context.test.mjs`、真引擎 `locator-no-write.mjs` 的「截在词中间的引文」组（无头引擎里旧参数也留了约一英寸上边距，走查里引文贴着视口上沿的画面没有复现，`contextAbove` 那条只钉「引文上方至少约两行」）。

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

- **没有的 UNO 属性不要直接 `getPropertyValue`（dev-board#2620）**：引擎抛 `UnknownPropertyException` 会弄坏 WASM 内存，当场没事，下一次 `export_document` 报 `memory access out of bounds`。先 `getPropertySetInfo().hasPropertyByName()`（worker 里的 `hasProperty`）。`final-view-text-safety.mjs` 能抓到。
