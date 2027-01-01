# ai-doc-bridge / 修订（redline）、比对与审校范围

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 后端抽取的 docx 修订口径（gap-analysis R1，2026-11）

编辑器 `doc_*` 读取（get_document_text / get_clauses / find_text_locations）走 `runAgentCommandInMarginView`，本来就是最终文本、不含删除文字，**不带任何标记**——锚点与偏移契约不变。出问题的是后端抽取：`DocumentTextService.parse` 用 Tika 抽 docx 时把 `w:delText` 和插入文字一起输出，`contract-tracked` 第三条「7 → 15」成了「715 日」，经 `LegalTools.read_document` → `ContextAssemblerService.resolveActiveDocumentContent` 注入 `<active_document>`（inline=false 的 LOWA 会话都走这条），模型以为是笔误停下来问。附件注入、`extract_file_text`、`read_file`、全文检索、文档解析同源。

现在 `parse` 对 zip 容器先过 `DocxPendingRevisionText.render`：改写 document/header/footer/footnotes/endnotes 部件，正文按接受修订后显示，修订处内联 `15⟦原:7⟧`（改写：插入文字 + 被删原文，删/插先后都认）、`⟦删:X⟧`、`⟦增:X⟧`；`rPr/pPr/trPr` 里的属性修订不动。用 `⟦⟧` 不用〔〕：文号「〔2020〕」常见。说明写在两版基底提示「2. 文件」、`tools-lowa*.md` 第 3 条和 `extract_file_text` 描述。
- **标记不是正文**：`doc_find_text` 入参先 `stripMarkers`（模型从注入正文照抄也能命中），`ContentSearchService` 返回前同样还原（「15 日」检索不被标记隔开）。新增读编辑器正文的路径别加标记，否则锚点原文校验对不上。
- 抽取缓存 `ProjectFileTextCache.SOURCE_TEXT` 升到 `text-r2`，旧 `text` 行读到即删重抽（否则文件没改、模型永远读旧「715」）。
- 改写异常/超限一律退回原字节交 Tika，不让抽取失败；但这时删掉的和插入的字连在一起，所以要写明（dev-board#3140）：`DocxPendingRevisionText.mark()` 返回字节和 `notice`（没有修订的文件为 null），`parse` 把它写成正文最前的 `⟦注:这份文件的修订没能标出来…⟧`，`parseForReading`（朗读、合同审阅）写成普通文字，知识库转换写成引用段。新增用 `render()` 取正文的地方改用 `mark()`。`stripMarkers` 会去掉 `⟦注:⟧`，所以全文检索和诉讼时间轴看不到这句；缓存版本没升，以前已缓存的失败文件要等文件改动才重抽。
- 跨格式：xlsx（Calc 无修订，Tika 不读修订日志）、pptx（无修订标记）、PDF（文字层，导出的修订稿删除线只是图形）不适用；Office/WPS 插件的 inlineContent 由宿主给，未改未验；.doc 二进制格式未处理。
- 回归：`DocxPendingRevisionTextTest`、`DocumentTextServiceTest`（fixture `scripts/eval/fixtures/contract-tracked.docx`）、`ProjectFileTextCacheTest.legacyTextSourceIsReExtracted`。

## 编辑器读取里的修订标注（2026-12）

编辑器 `doc_*` 读取的正文是最终文本：修订插入的字看着和定稿一样；有些 Word 文件（例如表格单元格里的段落带 `w:framePr`）引擎打开时就认不出后面的修订，删掉的条款变回普通正文，`list_revisions` 还是空的。所以 `TrackedChangeNotes` 在读取成功后再要一次修订清单（`list_revisions`，limit 500），与磁盘上的文件（`DocxPendingRevisionText.pendingChanges`）对照，把结论写在结果 JSON 最前面的 `trackedChanges`，能对上段号的再写到那一段上。

**红线：不靠文字相同去猜修订在哪一段。** 合同里同一句话会出现多次，改动常常只有几个字；按文字匹配会把有效条款标成已删除，也会漏掉短的改动。
- 编辑器列出的插入：只按 `paraKey` 标到 `paragraphs` / `outline` / `clauses` / 单段上（跨段插入逐段加一，段内换行不加）。文字只用来否决：那一段已经没有这些字，说明两次调用之间又改过，改列到最前面的 `inserted`。没有段号的读法（查找、光标、表格）、表格和页眉脚注里的插入都列在 `inserted`，写明段落号、哪一格或「正文以外」。查找结果的前后文不参与。
- 编辑器列出的删除：`deletedNotShown` 说有几处，并说不要当作有效条款。
- 只有原文件里才有的：列在 `uncertain` + `uncertainItems`，不标到任何一段。每条写「正文：删「20%」、加「5%」，前面是「…」，后面是「…」」，相邻的删和加并成一条，部件分正文、页眉、页脚、脚注、尾注。编辑器没认出来和用户刚处理过还没存盘在这里分不清，所以**说法中立**：两种可能都告诉用户，以 Word 或 WPS 里看到的为准；不许写「不要当作有效条款」（用户可能刚拒绝了那处删除）。
- 清单与原文件逐条抵消，一条只抵一条；同样的字有好几处、只显示了一部分时，写明分不清是哪一处。清单满 500 条就可能被截断，对不上的不报成没显示，只写一句 `warning`。
- `warning` 还用于：清单读不到、原文件读不出来或太大、文件号缺失。读和查清单之间换了文件（`sourceFileId` 不同，或只有一方带）时只提示重新读一次，另一份文件的修订一个字也不带进来。
- **正文一个字不改**（锚点与偏移契约不变），没有修订的文件结果原样返回。新增读编辑器正文的 AI 工具要套 `DocumentEditTools.withTrackedChanges`，并把命令加进 `agentClientActions.js` 附 `sourceFileId` 的那张表（现在八个读命令都带）。
- 「不给 AI 看」和别的项目的文件不去读原文件；读原文件一律用带上限的 `getFileBytes(id, max)`。
- `doc_list_revisions` 用 `annotateList`；`doc_audit_structure` 分页读，页与页、页与清单之间都核对文件号，在报告前加 `recordedLines`；随消息带上的选区与光标段落由 `ContextAssemblerService.trackedChangesIn` 附 `<tracked_changes>`：手里只有原文件，所以只要文件里有修订就附整份清单（最多 20 条，写明还有几处），不判断命中没命中。
- 救不回的：引擎存盘后磁盘里也没有那条修订，读取层就无从得知，要靠打开前改写与存盘保护。
- 没覆盖：写入类工具回执里回显的段落、写作辅助与即时审校自己的编辑器读取、Office/WPS 任务窗格。
- 跨格式：xlsx、pptx、PDF 没有 Word 这种修订，`sheet_*` / `slide_*` / `pdf_*` 不经过这里；`.doc` 不比对。
- 回归：`TrackedChangePlacementTest`（标在哪、不标在哪的反例）、`TrackedChangeNotesTest`（样本 `TrackedDocx` 自造，编辑器回复照真编辑器实录）、`TrackedChangeAiBlockedTest`、`ContextAssemblerServiceTest.selectionAndCursorParagraphCarryTheTrackedChangesOfTheFile`、`frontend/tests/project-home/agent-read-source-file-id.test.mjs`。

## 关键文件（节选）

**修订机制（redline）**
- `office_thread.js` 内：`minimalEdits()`（公共前后缀裁剪 + `myersEdits()` 字符级 Myers diff）、`wordEdits()`（同一套算法，用空格分词的语言按整词，dev-board#2866）与 `applyMinimalRedline()`（从右到左应用，只对差异段打修订）；`setRedlineAuthor`：`__agent` → 署品牌的 AI 名称（`ids.documentAiAuthor`，`zetaOfficeBoot` 启动引擎时写进 `self.__awdAiAuthor`），否则用户名。
- **换品牌打开仍认得出 AI 的修订（dev-board#2620）**：判断「这是 AI 改的」一律走 `reviewGrouping.js` 的 `authorKind(author, 本人, aiAuthors)`，不要拿署名和本产品的 AI 名直接比。`aiAuthors` 随 `list_revisions` / `list_comments` / 审阅版面返回：本产品的 AI 名，加上文档属性 `awd_ai_author` 里记的名字；最初产品的署名始终认得。非默认品牌在导出时写这个属性，默认品牌不写。真引擎测试 `tests/lowa-e2e/ai-author-across-brands.mjs`。
- **颗粒度契约（dev-board#365，PR#188 的续篇）**：
  - **在哪层**：只在 worker（最靠近引擎的一层）做 diff。后端 `DocumentEditTools` 只透传 `findText/replaceText/newText`，不做任何拆分；前端执行器不碰文本。修订对象只有引擎能造，diff 离引擎越近，越不会被中间层的字符串处理（trim/换行归一）带歪。
  - **什么粒度**：中文按**字符**（JS code unit），不分词、不按行/按段。**例外：数字整词（Q23）**——`numericTokenEdits()` 把碰到数字的片段扩到整个数字（阿拉伯/全角/中文数字、%‰、数字之间的 . ,），70% → 30% 是删「70%」插「30%」而不是删 7 插 3（读成 730%）；**例外：用空格分词的语言按整词（dev-board#2866）**——`wordUnits()` 把英/法/德/俄/阿/韩等的一个词（含重音、词前数字如 10th、词内撇号）编成一个单位再做同一套 Myers，不会再出现「EitheSeller party」这种拆开字母的修订；中日泰等不用空格分词的文字、数字、空格、标点仍是一字一单位，结果与以前相同。**只有 `applyMinimalRedline` 会写整词，而且只在 `isPlainPiece()` 判定这个词是「一整段纯文字」时写**：从编辑器自己的文字段（TextPortion）看，词完全落在一个 Text 段里，里面和两端都没有脚注、字段、书签（AI 查找时自己留在词边上的 `__ai_anchor_` 书签不算，dev-board#3097）、批注锚点、已有修订，也不碰超链接的边；有一项不确定就退回 `minimalEdits` 的按字小改。原因：`setString` 盖过整词会重建这个词，半词加粗、链接、脚注、书签会丢，批注范围会变，而从文字上看不出来（脚注读出来是「1」）。原生 Writer 的 `replacement_plan` / `is_plain_piece` 是同一条规则。真引擎测试 `tests/lowa-e2e/word-objects.mjs`、`desktop/tests/test_native_word_objects.py`（后者要设 `AWD_WRITER_SOFFICE`）。已知引擎限制：链接中间有修订时，导出 docx 会丢掉修订后面文字的链接（dev-board#2881，与按字按词无关）。`wordPhraseEdits()` 再把被改写的短语并成一处：中间未改的不足 3 个词、且比两边的改动都短才并，所以 Buyer shall pay Seller 只改两个词时「shall pay」不动。真引擎测试 `tests/lowa-e2e/word-tokens.mjs`；`nativeTrackedReplaceAll` 的前后缀裁剪也改用 `minimalEdits` 的单块结果，口径一致。真引擎测试 `tests/lowa-e2e/number-tokens.mjs`。`range.setString(newText)` 在 RecordChanges 下是「整段删 + 整段插」，所以每个替换类原语（`find_replace` 逐命中路径 / `replace_nth_match` / `modify_paragraph` / `replace_at_position` / `replace_selection`）都先 `minimalEdits(old, new)` 拿到 `[{start, delLen, insText}]`（旧串坐标、**降序**），再逐条 `goRight(start)` + `goRight(delLen, true)` + `setString(insText)`：每条片段落成一对「删 X 插 Y」真修订；纯插入走 `insertString`。从右到左应用是硬约束——左边先改会让右边片段的偏移全部失效。
  - **为什么是 Myers 不是 LCS DP**：PR#188 的 LCS DP 有 500x500 上限（`oMid.length * nMid.length > 250000` 直接整块替换），法律条款一段动辄六七百字，首尾各改一个字就整段删了重写——这就是 #365 用户看到的「整段删除后重写」。Myers 的代价是 O((N+M)·D)，只随差异步数 D 增长，段落再长、只改两个字也只产出两条片段；D 超过 `MINIMAL_EDITS_MAX_D`（2000）说明整段面目全非，退化成「掐掉公共前后缀后整块替换」——那本来就是重写。
  - **碎片化的折中**：两条片段之间只隔一个巧合相同字（中文里常捞到「的/、/方」）时并成一条（`甲方三→乙方五` 是一条，不是两条夹一个「方」）；隔两个字以上保持分开。不做更激进的合并——那会把整句吞掉，正是要修的病。
  - **`find_replace` 全部替换的分流**：默认 `replaceAll=true` 走引擎原生 `XReplaceable.replaceAll`（`nativeTrackedReplaceAll`，150 命中 0.2s），它只能把「掐掉公共前后缀的中段」整块替换。`replaceAllIsSingleBlock(findText, replaceText)`（= `minimalEdits` 结果 ≤ 1 条，且与 `wordEdits` 相同）为 false 时（一句里两处散点改动，或改在一个词里面如 Buyer→Seller，要逐词检查）**不走原生路径**，改逐命中 `applyMinimalRedline`（命中 > 50 分批 + 进度 + 可取消）；单块差异（甲方→买方、我爱你→我恨你、纯插入）仍走快路径，大文档批量替换的性能不受影响。
  - **同段软换行、没改的句子（dev-board#3097）**：条款标题和正文常在同一段、只隔一个软换行（`<w:br/>`），`getString` 里它和段落界都是 `\n`。`applyMinimalRedline` 用 `inOneParagraph()` 分清：单段内的软换行照常逐处比对，不再整段删插。比对走 `lineEdits()`：先在全文找出两边都有、次序一致的句子和标题，它们不进任何修订；夹在中间的文字交给 `changedLineEdits()`，逐行配对再各自 `wordEdits`，改动不跨两边都有的换行。**整段替换的门槛**：较短一边满 12 字（`REWRITTEN_FROM`），且连续 3 字以上的相同内容不到它的 20%（`REWRITTEN_KEPT`）。按合同单句实测：互不相干的两句，95% 碰巧相同的不超过 20%；改掉一半字的句子，95% 还留有 30% 以上，所以取 20% 能分开两者。1、2 个字的相同（「的」「双方」）不算；不满 12 字的标题、金额一眼看得完，不设门槛。改门槛先重跑这组统计。调用方若把 `\n` 写成**另起一段**（写作建议、补全、`replace_selection`），要传第三参 `asParagraphs`，需要新增换行时返回 false 走原路；漏传会把该分的段写成软换行。
  - **新字的格式（dev-board#3097）**：引擎让新字沿用左邻一字的格式，标题边界后的新字会跟着变粗。`formatsOf()` 在动笔前读好：片段内外格式都一样就照旧写；替换按被删文字各段的格式分配（`splitByFormat`），行首或标点、空格之后的纯插入随后面的字。另一处来源是 AI 命令前后收起再放回删除内容（`applyShowChanges`）：放回时删除的字会沾上左边的粗体，拒绝后就变粗。`pinCharFormat()` 因此在删除前把它自己的格式写成显式值，期间短暂关修订记录再开回；只在读到「开」时才做，与「命令自己不许再开一次」不冲突。范围从标题后面开始时（`doc_find_text` 定位正文再 `doc_replace_at_anchor`），左邻的粗体标题在范围之外，由 `characterBefore()` 读；整句重写也走同一处，格式需要改时不再退给调用方的 `setString`。**未覆盖**：别人原有的、恰好紧跟粗体标题的删除，仍会在收放时沾上粗体。
  - **原生 Writer（默认不启用）是同一套规则**：`native_document_edit_uno.py` 的 `line_edits` / `changed_line_edits` / `formats_of` / `pin_char_format` 对应上面几个函数，改一边要改另一边（`test_line_edits_match_the_worker` 拿两边逐条比对）。旧文是含软换行的一段时，新增的行写成软换行；否则另起一段。
  - 真引擎测试 `npm run test:lowa-soft-break`，纯函数 `tests/lowa-unit/lineEdits.test.mjs`；原生侧 `desktop/tests/test_native_soft_break.py`（要设 `AWD_WRITER_SOFFICE`，CI 里跳过）。
  - **回退到整块的情形（不是 bug）**：旧文本跨段、含 `\r` 或代理对（`goRight` 与 `getString` 的计数口径不一致）、纯插入到空 range、全量替换（脚本只有一条且覆盖整段）。
  - **模型层**：`DocumentEditTools.REDLINE_GRANULARITY_NOTE` 挂在五个替换类工具描述**末尾**，system prompt 第 7 节第 5 条同款——「未改动的文字逐字照抄原文，不要顺手改标点/润色」。引擎再细的 diff 也救不了模型把整句重新措辞。
  - **三方合并的合并比对稿另有一套修订原语**（`build_merge_draft` / `merge_take_other`，dev-board#630）：两位律师的改动要在**同一条 worker 命令**里签成两个不同的作者。**入参/出参/失败 stage 与三条地雷见 `ref/doc-editor/compare-and-merge.md` 的「三方合并的引擎原语」**，这里不重复。它们不在 AI 工具面上（宿主发起，`EDITOR_ACTIONS` 白名单），但共用 `applyMinimalRedline` / `setRedlineAuthor` 这两件，改颗粒度或署名逻辑时要顺手看一眼那一节。
  - **回归**：`frontend/tests/lowa-unit/minimalEdits.test.mjs`（`npm run test:lowa-unit`，抠 worker 纯函数在 node 里跑：我爱你→我恨你一删一插、一句三处改动三组片段、> 500 字段落首尾各一字只两条片段、随机小改动脚本套回恒等）；真引擎形态 lowa-e2e 组 11（含 `find_replace replaceAll` 三处散点、长段落、同段第二轮改动）；后端 `RedlineGranularityContractTest`（描述末位约束 + prompt 双语）。

## 已知地雷（节选）

- **宿主动作 `compare_docx_files`**（V7 D1，`compare_docx_redline` 的前端端）：与 `doc_open_file_sync` 同类，在 `handleEditorCommand` 里于「编辑器是否就绪」检查之前拦下，不进 EDITOR_ACTIONS；借隐藏引擎、不要求开着文档。设计与测试见 `ai-chat.md` 的「两份 docx 比对」。
- **修订处置在带 `AwdReviewGeometry` 的引擎上按原生 id 派发**（`resolveRedlinesByNativeId`，resolve_revision / resolve_revisions / AI 的 doc_accept/reject_revision 共用）：气球模式下相邻两条不成组的删除塌到同一正文位置，按光标派发会处置到邻居。`.uno:Accept/RejectTrackedChange` 带同名 UInt32 参数（`uint32Any`，值取 geometry 的 `revisions[].id` = `SwRangeRedline::GetId()`，**不是** UNO 的 `RedlineIdentifier`）。**光标仍要摆到目标上**：非 LOK 下光标不在修订上时这个 slot 是 disabled 的（viewstat.cxx），派发被静默丢弃，id 只决定处置哪一条。成功判据看目标本身（Identifier 消失或层指纹变），其余修订只允许引擎自身的连带变化（getConnectedArea 同作者同类型一分钟内相接、CompressRedlines 合并），其它变化一律报失败、不重试。无该属性的 r4 引擎原样走光标路径。单测 `tests/revision-view/native-redline-resolution.test.mjs`，真引擎 `tests/lowa-e2e/reject-once.mjs` 末段。
- **对话上下文的编辑器读也要最终文本（dev-board#2127）**：工作台 `buildSingleFileContext` 发消息时读选区/正文（≤8000 字）进对话上下文，不是 AI 工具调用，以前不带 `__agent`，在默认内联「全部修订」视图读，修订删除的字混在正文里，模型会把已删条款当现行条款引用。现经 `utils/chatEditorContext.js` 的 `readEditorChatContext` 统一带 `__agent:true` 走 `runAgentCommandInMarginView`（无修订时直接读，不切视图）。宿主自己新加的任何「给模型看的正文读」都要带这个标记。护栏 `tests/chat/editor-context-final-text.test.mjs`、真引擎 `tests/lowa-e2e/chat-context-final-text.mjs`（先断言不带标记确实读到删除的字）。
- **AI 写入一律留痕，不靠装载时的全局 RecordChanges（dev-board#1910）**：worker 派发层 `runTracked` 对带 `__agent` 的写命令（排除读命令、`set_track_changes`、undo/redo、保存/视图、修订处置）在 RecordChanges 关着时临时打开、做完（含 async）恢复；已开着不动。起因：作者自己的空白稿装载时 `recordChanges:false`，而 insert_at_cursor / insert_under_heading / replace_selection / 插表 / stream_insert+stream_flush / 格式类原语自己从不开修订。用户在工具栏关了修订时 AI 改稿也照样留痕（以前部分原语会把修订永久打开）。真引擎护栏 `npm run test:lowa-own-draft`。
- **开不了修订就一字不写、先问律师（dev-board#2839）**：`runTracked` 读/设 RecordChanges 抛错、或设了没生效时，以前照写不误（`success:true`、无痕迹、无提示）；现在除读取、批注、删表格行列外一律不执行，回 `code:'TRACKING_UNAVAILABLE'`，宿主补上 `fileId`。后端 `UntrackedEdits`（由 `EditorBridgeService` 持有）记下，编排器原生与 XML 两条分发路径都在工具返回后 `takeUntrackedQuestion`：有就出 `ask_user` 卡（直接改 / 只写批注 / 不要动）并停下本轮。**答复后不重放原调用**，只把现状写给模型让它重新调用。选择随每条 `editor_command` 的 `untrackedChoices{fileId:choice}` 下发，宿主按**此刻真正打开的文件**取值传 `__untracked`；「直接改」对该会话该文件一直有效（内存，重启再问），另两个只管答复那一轮（worker 回 `TRACKING_DECLINED`）。问题 id 前缀 `editor-track-` 与 Office/WPS 窗格的 `track-` 不能互认。新增只读/视图类 worker 命令要进 `AGENT_VIEW_ACTIONS`（漏了只会多拒一次，不会静默改字）。流式起草只写 AI 自己新建的文档，不出这张卡，开不了修订时按写入失败提示原因。**编辑命令自己不许再裸开一次 RecordChanges**（`runTracked` 只在真的读到「关」时才写回「关」，dev-board#2851）：查找替换等六个命令里那次开关带 `if (!p.__agent)`，只给律师自己的操作用；AI 的由 `runTracked` 管，再开一次会抛错、让「直接改」落空。护栏用从源码切出的真命令，别换成替身。**回执分三态**（dev-board#2851）：`recordChanges` 为 true = 留了痕；false = 没留痕，同时带 `untracked:true`；null = 没法确认，同时带 `trackingNote`。用 `recordChangesState(model)` 在**写入的那份文档**上、写入当时读，不读结束时打开的那份；读失败是 null，不许当成「没留痕」；律师答「直接改」是许可，不是没留痕的证据。查找替换逐处记（`noteMark` / `marksReceipt`），只确认了一部分就写明各几处。给模型的回执与现状**只说停下的那一步**，不说「文档没有改动」：同一次请求里前面的步骤可能已经改过。删表格行列本来就不留痕：`doc_table_delete` 的确认卡写明「不留修订痕迹、可以撤销」。文案在 `backend/src/main/resources/i18n/tracked-changes.json`（20 语）。护栏：`tests/lowa-unit/own-blank-draft.test.mjs`、`UntrackedEditsTest`、`AgentOrchestratorDestructiveConfirmTest`。
- **replace_selection 仅在 RecordChanges 开启时启用最小修订路径**；修订应用必须从右到左，否则前面的编辑使后面的偏移失效（PR#188）。
- **`minimalEdits` 不许再加长度上限、`find_replace` 的原生 replaceAll 不许绕过 `replaceAllIsSingleBlock`**（dev-board#365）：两条都会把「一句两处改动/长段落首尾各改一字」退化成整段删除重写，用户一眼就看得出。改这块前先跑 `npm run test:lowa-unit`（长段落用例）与 lowa-e2e 组 11。
- **删除修订跨 reset 会残留**，相关测试口径见 PR#188 记录。
- 修订模式下手工删除卡死曾因覆盖层吞键，用 `.uno:` 调度修复（PR#164/166），别退回 DOM 键盘事件路线。

## 即时审校的范围契约（dev-board#547）

新增 editor action `get_review_context`、`goto_review_range`、`apply_review_edit` 服务用户审校卡片，不新增 AI 工具。范围由 `revision + paragraphIndex（0 基）+ start/end（UTF-16）+ expectedParagraph + quote` 联合校验，禁止从过期提示直接改正文；修订采用与单步撤销复用现有基础设施。`ContractStructureAudit.Report.findingsTruncated` 表示任一规则结果超限，不能把截断报告当完整报告；正文编号检查遇被跳过的段落索引要断开连续性推断。完整契约与测试见 doc-editor/doc-insight。
