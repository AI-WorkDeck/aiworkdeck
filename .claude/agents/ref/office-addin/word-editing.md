# office-addin / Word 面的编辑原语与格式

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 插件后端隐私与正文可靠性（dev-board#1316–1324，2026-10-16）（节选）

Word文本改写六工具支持可选reason：replace_text、insert_text、table_set_cell、
edit_header_footer、insert_footnote、insert_endnote；replace_batch/pass_step的editsJson支持
逐项reason。桥下发args.reason或args.items[i].reason；成功对象回执追加requestedReason或
requestedEditReasons[{index:1,reason:...}]（pass_step位于applied内）。这是请求理由元数据，
不能据此认定逐项成功，也不是Word原生revision ID。插件修订卡须按实际执行位置映射；
batchEdits.normalizeBatchItems当前会丢弃reason，卡片对接方需补留。后端契约回归通过不等于
Word/WPS原生修订卡已完成真机验收。

## 已知地雷（节选）

- Word 的 body.search 查找串上限 255 字符（后端工具已前置校验）；search/replace 的锚点必须与文档文本精确一致（matchCase）。
- **replace_text / replace_batch / table_set_cell 走词级最小修订**（`lib/minimalEdit.js`，`planMinimalRedline` 是单处与批量共用的纯 JS 规划阶段）：差异段在命中 Range 内二次 search 定位（歧义时对称扩窗消歧），**全部定位在任何写入之前完成**，任一段不唯一即整段回退（返回值 `via` 标 minimalRedline/fullReplace/mixed）；多命中与段内编辑均从右到左应用。
- **颗粒度是词不是字符，且刻意不再与 LOWA 同口径（dev-board#716）**。（LOWA 自 dev-board#2866 起英文等也按整词，合并规则仍各自一套。）原先这里与 LOWA 一样按 UTF-16 码元做 LCS，英文改写因此在词中间切开：AI 把 "kicking off" 改成 "commencing"，Word 行内渲染成 "commenc~~kick~~ing ~~off~~"，一句整句改写落成 13 段 / 23 个删插块（真机截图 `office-addin/appsource/screenshots/01-word-mac-tracked-changes.png`，改后同句 1 段 / 2 块）。现在先切词（英文字母数字连写成词、**数字整词**（Q23：阿拉伯/全角/中文数字、%‰ 与数字之间的 . , 连成一词，70% / 1,000 / 三十 整体删插）、中文逐字、空白与标点各自成词）再在词序列上做 LCS，然后把「中间未变部分少于 3 个词」的相邻改动并成一块（`MERGE_GAP_WORDS`；每次最多吞掉 2 个未改词，被吞原文原样写回 newText）。**两条链分家的理由**：LOWA 按字符偏移走 UNO 光标，段再碎也落得下；插件没有按偏移切 Range 的 API，每段都要拿 oldText 回文档 search 定位，越碎越容易「定位不唯一」而整段回退。合并另有 255 字上限（`MERGE_MAX_SEGMENT_CHARS` = Word 查找串上限），并成一段搜不到的还不如不并。回归 `lib/minimalEdit.test.js`（把 tokenize 换回逐字符即有 7 条转红；正文恒等那条不会红——它守的是另一件事）。
- **新文带换行也逐处改（dev-board#3097）**：以前 `replaceText` 里有换行就整段替换，没改的句子也进修订。现在 Office 与 WPS 都走 `lineEdits()`：两边都有的句子和标题不进修订，其余逐行配对再比词。这里不设桌面端「几乎全改就整段替换」的门槛，沿用上一条的合并规则。段内软换行在 Office.js 文本里是 `\v`，要连换行一起删时用 `^l` / `^p` 查找（`breaksAsCodes`），查不到仍整段回退；旧文超过 255 字的一段拆成几截定位（`inSearchableParts`）。WPS 在行首插入时用后面第一个字的 `InsertBefore`，不跟着上一行的粗体标题走。**未在真 Word / WPS 里核对**：`^l` / `^p` 查找，和新字在标题边界上的格式。
- **改颗粒度不许动最终文本**：`minimalEdits` 的每段逐段替换后必须恒等于新文（`applyEdits` 断言 + 随机脚本 300 轮），修订只改「怎么留痕」，不改「接受全部修订后是什么」。
- **Word 格式面的单位与门槛**：段落 lineSpacing/spaceBefore/spaceAfter/firstLineIndent/leftIndent/rightIndent 一律是**磅**（Word UI 的行距倍数 = 磅值/12，工具描述里已教模型换算）；字符面与段落面属性都是 WordApi 1.1，唯独 `paragraph.styleBuiltIn`（标题级别）属 **WordApi 1.3**——执行器 `builtInStyleSupported()` 前置守卫，且 get_formatting 在旧宿主上**不能 load 也不能读**该属性（未 load 的属性直接抛），别把它写死进 load 串。套 styleBuiltIn 会重置段落直接格式，必须先落样式 sync 再落其余参数。
- **编号与表格整片压在 WordApi 1.3 上**（`wordApi13Supported()` 前置守卫）：`Word.List`/`startNewList`/`attachToList`/`detachFromList`/`paragraph.isListItem` 与 `body.tables`/`table.getBorder`/`table.alignment`/`autoFitWindow` 全在这一档。`isListItem` 与 styleBuiltIn 同款门槛——旧宿主上连 load 都不能带（set_numbering 按支持与否切两套 load 串）。
- **中文数字编号只能手写**：`Word.ListNumbering` 只有 arabic/lowerLetter/lowerRoman/upperLetter/upperRoman/none，**没有中文数字**。set_numbering 的 `kind=chinese` 因此不走 List API，改为把「一、」「二、」写进各段段首（withTracking 下即插入修订），返回值 `via:'literalText'`；bullet/decimal 走真 List API 标 `via:'listApi'`，旧宿主上同样退化为手写（bullet 用「- 」前缀）。想加中文自动编号只能靠 `setLevelNumbering` 的 formatString——那是数字占位符拼串，变不出中文数字，别再试。
- **Office.js 没有「最小值行距」**：`paragraph.lineSpacing` 只有固定磅值（Word JS API 里 Paragraph 与 ParagraphFormat 都查无 lineSpacingRule）。LOWA 的 HOUSE 是「最小值 16 磅」，插件端只能落成固定 16 磅，apply_standard_format 的返回值用 `lineSpacingMode:'exact'` 向模型交底。
- **中西文分设字体属 WordApiDesktop 1.3**：`font.nameAscii`/`nameFarEast` 不是 WordApi 1.1 那一档，只有较新桌面版 Word 有（`farEastFontSupported()` 守卫）。不支持时 apply_standard_format 只能设单一 `font.name`（中文字体统管全篇），返回值 `fontSplit:false` 说明退化。
- **改律所标准格式规范要改三处**：worker `HOUSE`（frontend/src/zetaoffice/public/office_thread.js）+ 后端 `DocxStyleHelper` + 插件端 `HOUSE`（officeExecutor.js）。三处数值必须逐字一致（正文 12 磅、主标题 16 磅、段后 18 磅、行距 16 磅、首行缩进 24 磅、表格 10 磅）。
- 修改类命令必须恢复用户原有的修订开关状态（withTracking 的 finally 恢复），别改成常开。
- **留不下修订痕迹的写入，律师没同意就不许落笔（dev-board#2839）**。判定与回答在 `lib/trackingChoice.js`（按「文档 + 原因」只记在内存里，新对话即收回），两族的 `withTracking` / 表格删行删列 / `set_page_setup` 落笔前调 `requireUntracked(reason)`，没同意就抛错、一个字不写。新增不进修订的 Word 写命令照此办理。
- **同意卡上的「改用内地模型」先问一次现在用的是谁（dev-board#2863）**：`chatSession.useMainlandModel` 重新取 `/api/ai/models`，`priceDisplay.channel === 'byok'`（自己的 AI 账户或自备 Key）时只收起卡片，不把官方名单里的模型写进去，也不替用户重发。`fetchModels` 因此要带回 `priceDisplay`。同意卡绑定出卡时的渠道与模型清单（`catalogMark`）：渠道或清单一变，旧卡立即作废；「改用内地模型」和「同意并继续」点下去都要先过 `consentStillValid`，再核一次目标模型还在当前清单里。**必须拿到这一次拉回来的新清单才放行**：没拉到（`null`）、被后一次取代（`undefined`）、等的时候连接变了，都不拿旧清单顶，不换模型、不记同意、不续跑，卡片留着并提示再点一次（`consentCheckFailed`）；两个按钮共用 `ConsentCard` 的 `busy`，走完之前都点不了。新加的卡片按钮也要走这一道。
  - 命令**当场回绝**，不挂着等律师：后端对一条命令只等 30 秒，超时后再落笔就是改两遍。律师点选后作为下一条消息发出（`ask_user_answer` 格式，编号 `track-` 开头），后端契约没有变化，新旧窗格与后端可以混用。
  - 「只写批注」由 `hostBridge.executeCommand` 把 replace_text / replace_batch / 带锚点的 insert_text 直接变成批注，其余命令回绝。Word 的批注与修订同在 WordApi 1.4，旧 Word 两样都没有，所以那里的第二个选项是「只写在对话里」。
  - 开了修订必须**读回来看**（接口在、文档受限时写了不生效）。步骤名的「（修订）」由 `commandDisplayName(command, tracked)` 按回执加，字典里的命令名不许再写死这两个字。
  - **接受 / 拒绝修订**：律师最后一句话自己要求了就照做，否则每份文档问一次（`asksToResolve`，只认中英文）。**整条消息必须只有命令（外加「好的」「谢谢」）才算**，不许改成在句子里找「接受」，也不许放宽到「有一个分句是命令」：两种都试过，「对方已接受我方的修订」「对方律师来信说，接受全部修订」「接受全部修订，算了」都会漏过去。点名某一处的不放行「全部」。
  - **律师的回答要带现状**（`answerStatus`，写在 `<ask_user_answer>` 里，气泡不显示）：上一轮的工具回执不会带进下一轮，只发「继续」时真实模型（Qwen）没去接受修订就说已全部接受。不要删这一行。**只说停下的那一步**，不许说「整份文档都没改」：同一个请求里前面的步骤可能已经写进去了，说错了模型会漏报或再改一遍；回绝用的几句（`NOT_CHANGED_*` 等）同理。选「不要动」时，**发出前现读正文里还剩几处修订**（`hostBridge.countTrackedChanges` 回 `{left, silent}`，读不出 `left` 是 null），不许不看就写「还在」：前面的步骤可能已经全部接受了（dev-board#2851）。措辞两条线：这是**继续之前**数的，不是现在的总数，之后的改动以工具回执为准；**只数了正文**，页眉、页脚、脚注、尾注、文本框没查过，不许让模型对那里下结论。
  - **律师的回答一定要发出去**：3 秒没有回音（`silent`）就不再读正文，其余情况读正文最多等 10 秒（`send` 的 `docReadLimit`）。没读到就只带文档身份发出，并写上 `TEXT_UNREAD_NOTE`（现状未知，不许把以前的正文当现状）。「附带文档」默认是开的，测试要开着测。
  - 旧 Word 与受限 WPS 文档只在 `trackingChoice.test.js` 里模拟过，没有真机结论。
- **受保护的 Word 文档（dev-board#2918）**：文字文档的写命令都经 `hostBridge.executeCommand` → `lib/protectedDoc.js` 的 `guardProtected`，新增写命令不用另外处理；只读命令要登记进 `docSnapshot.isReadOnlyCommand`，否则会被当成写命令拦下。
  - 真 Word 16.0.20625 的表现：**只许批注**的改字报 `GeneralException`、批注写得进；**整份只读**的改字同上，批注报 `AccessDenied`；**标为最终版**的 `protectionType` 是「没有保护」，所有写入都报 `AccessDenied`。**加粗等格式在受保护处不报错也不生效**，不能拿「没报错」当做成了（有可编辑区时做完要比对正文 OOXML）。
  - 保护类型读 `document.protectionType`（WordApiDesktop 1.4）；没有这个接口的先看 `properties.security & 8`，再从导出的 docx 里认。**可编辑区（`w:permStart`）只在 `getFileAsync` 导出的文件里看得到，`body.getOoxml()` 不带**。没有可编辑区就在落笔前拦下；有的、或看不出的，先让 Word 判断，被拒之后再说明。
  - 只许批注时出卡问「只写批注 / 不改」（reason `commentsOnly`，答案 `comments` / `none`）；整份只读和最终版写不了批注，**不给这个选项**，直接说明。别的窗格发来的写入只回原因，不出卡。
  - 失败结果里 `error` 给模型，`shown` 给律师看：窗格不许显示英文错误码。没有保护的宿主错误仍带错误码（dev-board#288）。
  - 旧版 Word（没有 Desktop 1.4）与受保护的 WPS 文档只模拟过；Mac 版 Word 没有验证。
- **表格中间位置插列唯独要 WordApiDesktop 1.3**（Word 网页版没有）：`office_table_insert(axis=col)` 的 at 传 0（最前）或 -1（最后）在任何 Word 版本都能跑（走 `Table.addColumns(Start|End)`，普通 WordApi 1.3），传中间位置才需要桌面版专属的 `TableColumnCollection.add(beforeColumn)`（`wordApiDesktop13Supported()` 门槛）；行插入没有这道坎（`TableRow.insertRows` 全档 WordApi 1.3 都有）。不对称，改这块代码前先确认动的是行还是列。
- **表格删行删列不产生修订**：`Table.deleteRows/deleteColumns` 走 API 直接删，RecordChanges 开着也没用（与桌面端 doc_table_delete(axis=row|col) 同款限制，PR 说明已写进工具描述）；插入行列走 withTracking 是能留痕的，删除不能，别以为对称。
- `office_get_comments` 的定位符是 `index`（数组序号，同一轮请求内稳定）与 `id`（`Word.Comment.id`，跨请求稳定）；`reply_comment`/`resolve_comment` 两者都收，id 优先——先用 index 简单场景够用，id 是给多轮对话跨消息引用同一条批注用的。
- **`edit_header_footer` 没给 text 就不许动文字**（两个家族同修）：旧写法无条件整替、
  text 兜底成空串，模型只想改对齐就把用户页眉清空。显式传空串仍是「清空」这个合法意图，
  两者分开；都不给时报错。返回值加 `textUpdated`。
**唯一没修的一条，以及为什么**：`standard-format-revision-flood`（Office 面
`apply_standard_format` 逐段落笔，WPS 面已按 run 合并）。不修的理由不是没时间——
**这条在 Office 面缺一个真机判据**：WPS 那次合并是维护者按真机观察到的「每段一条修订」
裁决的，而 Word 是否会把相邻的同款格式修订自动合并，本机无法验证。
而且 Office.js 里 `Range` 只能整段设 `font`，`lineSpacing`/`spaceAfter`/`firstLineIndent`
仍须逐段设——照搬 WPS 的 `doc.Range(首段.Start, 末段.End)` 一次落笔在 Office 面没有对应写法，
`expandTo` 拼出来的区间又缺少 WPS 那条「`merged.Paragraphs.Count === run 段数`」安全阀。
在整篇文档的格式路径上照着未经验证的假设改，风险是「半篇文档格式被刷坏」，
比多几十条格式修订严重得多。要做先补真机观察 + 同款安全阀。

**未验证的中低危 115 条**（从未做过对抗式复核）清单在 dev-board#288 的评论里。
