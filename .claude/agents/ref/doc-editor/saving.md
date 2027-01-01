# doc-editor / 保存、关闭与检查点屏障

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## DOCX 保存前的 XML 检查（dev-board#2889）

- 存盘前后「看得见的内容少没少」由后端 `DocxTextGuard` 比对，少了就只存副本、原文件不动。损失类别（`Loss.kind`）有 text / revision / comment / link / picture / toc，新增类别要同时补 `LibreOfficeEditor.vue` 的 `OPEN_LOSS_KINDS`、`textLossLines()` 和 20 语种的 `openLoss.kind.*`。`toc` 只管一件事：目录指令里的 `\s`（页码带章号）存出来没有了；目录里的字会重算，不逐字比，只有 `\d` 没有 `\s` 不拦，整张目录被删也不拦。页眉页脚的 `w:type` 是规范外的值（如 `odd`）时按会显示处理，因为引擎存盘会丢掉它。
- `zetaOfficeRelay.createRelayExecutor` 是宿主接收 LOWA、原生 Writer 导出结果的共同边界。`export_document` 的字节先经 `utils/docxSaveGuard.js`，按 ZIP 内是否有 `word/document.xml` 判断 DOCX，再交自动保存、手动保存、另存副本及比对稿调用方；不能按名称后缀跳过检查，也不能移到上传之后。其他格式保持原字节。
- SAX 流式检查包内 XML；只拒绝引擎写出的核心部件的新损坏（document、footnotes/endnotes、comments、header/footer、styles、numbering、settings、fontTable、内容类型及这些流的关系）。customXml、VML、webSettings 等其他部件异常只记日志。打开文件时记录已坏的核心部件名，不保留源字节；它们不阻止后来保存。基线检查失败/超时则不推测损坏是否新增。正常文件保持字节相同；检查异常、超时或不支持的 DTD/编码只记录日志并沿用原导出。已经证实核心 XML 新增损坏时，修复不成功则返回 `DOCX_INVALID_XML`，不返回可发布字节。
- 修复只处理两类已验证结构：链接开头 PAGE 域被删除时漏掉的删除结束标记（还必须把错放在域代码前的后续文字放回域后）；以及开元素栈证明次序颠倒、且中间没有内容的相邻 hyperlink/del 结束标记。后者不移动任何内容。其他结构不推测；修复后须重新通过 XML 检查。修复与检查共用 1500 ms 预算，不再设 1 MiB 修复限制；字段匹配限于不重叠的链接片段，闭标签扫描及拼接均向前处理。**存盘前被我们自己还原过域代码的部件例外**：排在最前、不受 1500 ms 限制查完，修复另给一份时间；其余部件照旧受限。
- **我们自己的还原出错就拒存，并带副本**：域代码还原（检查之前）或打开前改写的还原（检查之后）抛错、写坏部件、弄丢字时，返回 `DOCX_INVALID_XML`，另带 `copy`（`refusedWithCopy`）：引擎写出的完整文件，字都在，去掉我们的全部记号（页眉页脚图片标题里的 `awdr:` 也去掉，一张图一张图地还原，环绕没处放的只还原标题，读不懂的不是我们写的，原样留着，`withoutWrapMarks`；用户自己写的 `awdr:` 开头的标题、名称打开时记下，不拦也不删），为引擎改过的写法保持改过的样子。引擎自己写坏的、字已在域代码里而又读不回的，没有副本；原件里就有的（`MACROBUTTON` 的字、随 `awdw` 带回的字、本来就坏的附带部件）不算。我们改写过的部件在看包里其他东西之前单独查完，中途出什么错都不放行；没拿到打开时的底稿时，和引擎刚写出的那份比，域代码里多出字就拒存。要还原的部件读不出来也拒存，不能当作没有。编辑器不上传 `copy`：状态条给「另存副本」并说明（`editor.invalidDocxCopied`），没有 `copy` 时提示（`editor.invalidDocxNoCopy`）请用户先把新打的字复制出来；用户主动保存时再弹一次框，走 `saveInvalidDocxCopy` 下载，带密码的文件照样加密。
- 引擎的保存快照事件可能先清除宿主 dirty。检查拒绝时 `LibreOfficeEditor.noteInvalidDocxSave` 恢复 dirty、暂停自动重试，并显示二十种语言的原文件未动及逐步撤销最近编辑、每次重试保存的说明；下一次实际编辑会重新启动正常自动保存，无新编辑不重试；成功后清除提示。标签关闭须明确选择放弃，项目离开失败弹框并保留编辑器，应用退出失败会中止退出；原生菜单新建、最近项目、切换及关闭项目也须经过 leaveWorkbench。
- 回归：`tests/lowa-unit/docx-save-guard.test.mjs`、`tests/project-home/libre-save-recovery.test.mjs`；真实引擎入口 `tests/lowa-e2e/docx-save-integrity.mjs`，原生宏 `desktop/tests/native-docx-save-roundtrip.py` 与 `docx-save-native-guard.mjs`。17 组历史合成输入及操作保存在 `tests/lowa-e2e/fixtures/docx-save/`；必须逐次检查中间保存，不能只检查最终稿。另有无链接对照、Word 结构目录、交叉引用和脚注段落操作。`docx-save-carried-parts.mjs` 覆盖异常透传部件，`docx-save-repair-benchmark.mjs` 测 5/15/30 MiB、密集域/链接及未结束标记。LOWA 导出丢失嵌入 XLSX（保留预览图）的独立 P1 为 dev-board#2891，不由 XML 保存检查修复。

## DOCX 打开前改写、存盘后还原（dev-board#3141）

引擎**打开**某些 Word 文件时就读错：节被合并、修订不登记、文字被当成脚注号。模型里已经没有了，存盘时无从补起。所以交给引擎之前把字节改成等义、它能读对的写法，导出后再换回来；磁盘上的原文件不动。

- 代码在 `frontend/src/utils/docxEngineShape.js`，由 `createRelayExecutor` 最外层的 `withEngineShape` 调用，次序是：引擎导出 → `docxSaveGuard` → 还原 → 还原改过的部件再查一遍（`recheckRewritten`，不限时；改之前就有的毛病不算）。还原出错或查不过就拒存，见上一节，不能退回去存引擎的原样，里面有我们的记号。带 docx 字节的命令（打开、对比、比对稿、合并稿）都经过它；新增这类命令要补进 `FILES`。没有这些写法的文件，以及 xlsx、pptx、PDF，收发都是**同一个字节对象**。认不出的写法一律不动，改写出错就按原样打开。
- 管哪些写法见文件头的清单：奇偶页节与有自己页眉页脚的连续节；注号同 run 的文字、注号在修订里、特殊控件包着的注；以浮动表格结尾的页眉；`<w:del>` 之外的 `delText`、同作者嵌套或首尾相接的修订；11–14 兼容模式下单元格段末的空格；`framePr`（单元格、首字下沉、框内与框后一段）。
- **记号随文字走**：隐藏书签 `_awdsec_`、`_awdframe_`、`_awdend_` 带本次打开的口令，被复制出来的副本（名字末尾多数字）只删不认。同作者的两处修订靠作者名后缀 U+2062 / U+2064 区分：界面凡是读作者的地方要经 `shownAuthor()`（`list_revisions` 与 `revisionIndexAtCursor` 会被测试单独抽出来跑，就地去掉），新增读取处同样要去。U+2060 / U+2061 是三方合并的，U+2063 是下一条的，不要借用。
- **先加后删到段末**（甲插入、乙删掉，后面没有别的字）：引擎打开时丢外层插入，拒绝删除后就成了普通正文。打开前在段末垫一个 U+2063，放进同一处删除里，存盘去掉；文件里本来就有 U+2063 的不垫。它在引擎里是单独一条删除：`list_revisions` 不列、文字里也去掉，`index` 仍是引擎的次序，所以会跳号；`revisionIndexAtCursor()` 碰到它就换成紧挨在前的那条，否则光标停在段末按「接受/拒绝当前」处置的是看不见的字；`countRedlines()` 没有减，版本对比横幅、导出 PDF 提示里的处数每处会多 1。新增列修订、数修订的地方要照样跳过。
- **段落格式修订（`pPrChange`）旁的增删**：导出器二分查修订表，落在格式修订上就把段首的删除、插入写成正文，中不中随修订条数变。含格式修订的文件，宿主给 `export_document` 带 `revisionMarks:true`，worker `markRevisions()` 在写盘期间给这些位置打书签 `_awdrev_N`（锁排版、不进撤销、不报 modified，写完即删），宿主据回包补上缺的修订。跨几段的书签会写出**两个起点（id 不同）、一个终点**，范围取第一个起点到最后一个终点。用户打开后才产生的格式修订，由宿主在第一次导出时发现并再导一次。原生 Writer（lok-sidecar）不经 `office_thread.js`，没有这一条，其余改写有效。
- **段末的插入、删除标记是空元素**（引擎写成 `<w:ins …></w:ins>`）：清理空修订时只清自己留下的（`GONE` 记号），不能按「内容为空」删。
- **表格正前一段的段末标记**：整段加、整段删的段落紧挨表格时，引擎打开就丢标记，接受删除后会留空行。打开前在段末打 `_awdend_`，导出时段落仍在表前、自己那处修订的截数不少于原来才补回；段里原本没有同一处修订的（空段落、只删段末）跟着全文走，原有修订一处不剩就当作已全部接受或拒绝，不补。空段落的这种标记界面上看不到，也就不能单独接受。只管正文，页眉页脚、注里的不管。不在表格前的段落，段末标记「又加又删」时引擎只留删除，用同一个书签补回插入；引擎自己留着删除，所以空段落里删除不在了就是用户拒绝过，不补。
- 打开期间，受影响文件里的框段落、首字下沉显示成普通段落，存盘后位置复原。
- **书签不许越读越多**（dev-board#3141）：引擎隐藏删除时（`RedlineDisplayType` 写 0；AI 读全文、即时审校、自动补全、写作辅助都会走，点一下正文也会）把紧跟在删除后面的书签复制一份，名字加「副本 1」/「Copy 1」；有些位置原来那个还留在正文，下一次两个一起复制，按 1、2、3、5、8 地涨，十几次之后编辑器几分钟不答话，存盘也带走。`applyShowChanges(false)` 在隐藏前后各取一次书签名，中间不执行别的命令，新出现的就是复制品：原来的还在就删复制品，不在就改回原名（`settleCopiedBookmarks`）。批注落在删除的文字上时，引擎也会把它的范围标记复制一份，名字以 `__Annotation__` 开头；原来那个不在书签名单里，一直都在，所以这种复制品直接删，不改名（以前存进文件的不清，之后不再涨）。**新增隐藏删除的路径必须经 `applyShowChanges`**。以前存进文件里的由 `utils/docxEngineShape.js` 的 `dropCopiedGoBacks` 在打开前清：只认 Word 自己的 `_GoBack` 的复制品，每个部分留一个；引擎存盘时把书签名截到 40 个字、重名的在末尾盖一个 36 进制序号，这种截断名也认；别的书签、有引用指着的、起止配不成一对的都不动。没修的：书签恰好从删除的开头包到结尾时，隐藏一次就没了，是引擎原有的。回归 `npm run test:lowa-copied-bookmarks`。
- **没修的**（由存盘总保护拦）：单元格末段、全文末段、注末段的段末修订标记；`trPr` 里的整行标记（整行删除、格里某段既有 `pPrChange` 又有两截以上文字，如部分加粗或制表符时丢；删掉的字还在修订里）；绑定文档属性的控件。
- 回归：`tests/lowa-unit/docx-engine-shape.test.mjs`；真引擎 `node tests/lowa-e2e/docx-untouched-text.mjs [名字里的字]`，每个样本测只存盘和改别处一个字再存，`DOCX_SHAPE=off` 应当失败，用来证明样本确实会丢。还原出错与误拦测 `npm run test:lowa-restore-check`：20 份普通合同一份都不能拦，两种弄坏的导出都要拒存并给出能打开的副本。新增写法先加会丢的样本。

## 页眉里的高图片让导出停不下来（dev-board#3164）

- 原因：页眉、页脚里有文字环绕的高图片或形状，正文里又有嵌入型的宽图片或形状。它放不到图片旁边，图片下面剩的高度也不够，引擎就把它推到下一页，下一页页眉一样，于是一直加页。r16、r17 都有，`storeToURL` 不返回，不报错。导出 PDF 同样。
- 绕法：`unwrapHeaderPictures()`（`office_thread.js`）只在写盘那一刻把环绕改成「不环绕」，锁撤销，写完或失败都改回。docx 把原来的环绕写进图片标题（`awdr:` 加 base64），宿主存盘前由 `utils/docxHeaderWraps.js` 按打开时记下的原文写回，读不回就拒绝保存。docx 导出由 `withoutAiAnchors` 统一包上（`exportInFlight` 记着正在写 docx），PDF 由 `export_pdf` 自己包；新增任何直接调 `storeToURL` 的地方都要包上它。
- 条件：docx 从宽（两者高度之和超过页高的 0.4 倍，全文一起比），反正会还原。PDF 还原不了，从严（高度之和超过版心高，宽度之和也超过版心宽），由 `headerPicturesInTheWay()` 逐页判断：正文图只和自己那种页、以及往后一直重复的那种页（顺着 `FollowStyle`，左右页各算各的）的页眉页脚比，每一种都放不下才取消环绕；首页专用的页眉只出现一次，不会卡，不动。首页放得下、其余页放不下时，取消后再看正文图是不是就在首页，是就改回来，不提示。
- PDF 里归不到哪种页的（页面样式读不到、图片认不出在哪个页眉）一律当作会卡：取消环绕并提示，因为另一头是 PDF 根本导不出来。12 种首页、奇偶页、分节的组合在 `docx-header-wrap.mjs` 的「several headers」
- 页眉里的形状，引擎每页给一个替身，页数变少后旧替身写了不生效也不报错，所以改回时逐个核对。`style.isInUse()` 恒为 false，不能用来挑页面样式。
- 导出 PDF 时取消过环绕，`export_pdf` 回 `headerPicturesUnwrapped`，编辑器在「已导出 PDF」后面接一句「图片可能盖住文字，请核对 PDF」（`editor.pdfHeaderPicturesNote`）。文件树的转 PDF 走后端程序，与此无关；AI 导出 PDF 目前不带这句。
- 回归：`tests/lowa-unit/docx-header-wraps.test.mjs`；真引擎 `node tests/lowa-e2e/docx-header-wrap.mjs`，里面有不加绕法就停不下来的反证。

## 读取不许改动文档（dev-board#3162）

AI 读正文、自动补全、切到页边/气泡视图、终稿 PDF 都会先收起修订再展开（`applyRevisionView`）。引擎收起时把删除的内容整段搬出正文，展开再搬回来，这一趟会丢三样东西：删除里的浮动图片没了；紧跟在删除后面的图片跑到删除前面；被删的脚注、尾注回来了，但注文里的修订标记没了。以前读过一次再存，就把丢的结果写进文件。用户的「终稿」视图走版面隐藏，不搬正文，不受影响。

- `office_thread.js` 在收起前 `holdHiddenContent`、展开后 `showHiddenContent`：图片先挪到所在删除的起点（那里能活过收起；起点若是段首就挪到前一段末尾，整段删除会把段首的图一起带走），展开后按字符偏移放回；注里的修订先记下，展开后用 `makeRedline` 补回，作者和时间不变。注只按编号认（`noteNumbers`，类别 + `ReferenceId`），不按文字：收起时少掉的编号就是被删的注，展开后多出来的是它们的副本，按次序一一对应，类别和文字再核一遍，对不上就不写。逐条接住错误，一条失败不影响其余，计划作废下次重看。全程锁撤销、不算修改，不插书签。字符偏移由 `portionWidth` 数：批注起点、浮动图占 0，批注终点、行内图、注号占 1。
- 有风险的图和注按正文版本缓存在 `hiddenPlan`。单段内打字、退格、回车只重看光标那一段（`carryHiddenPlan`、`replanEdited`）；别的改动整份重看。文件里没有删除时直接跳过。
- 向引擎取新对象每次要几毫秒，读属性便宜；改这一段先量「打一个字再补全」的耗时，它在每次停顿时都会跑。
- 一条命令里异常不能成串：引擎每抛一次都留点东西，150 条被删的注各抛一次，第三次打开文件时引擎就中止。查修订位置前先用 `sameUnoObject` 核对是不是正文，图片按名字找回，别去碰已经没了的那个。
- 新增会收起修订的入口，必须经 `applyRevisionView`，不要直接写 `RedlineDisplayType`。
- 收起状态下，删除里的图片在气泡/页边视图里显示为带叉的占位图。
- 回归：`node tests/lowa-e2e/docx-read-keeps-content.mjs [名字里的字]`，样本在 `fixtures/read-keeps-content-docx.mjs`；注的对应与出错续做在 `tests/lowa-unit/hidden-note-changes.test.mjs`。

## Word 自动内容（域）不自行重算（dev-board#3118）

- 规则：文件里原来显示什么，打开、排版、存盘后仍是什么；只有用户按 F9 才重算。PAGE、NUMPAGES、SECTION、SECTIONPAGES 仍随版面变。新插入的引用、题注、目录由引擎照常显示。
- 打开前 `utils/docxFieldText.js` 的 `holdFields` 把引擎会算错或弄丢的域改名为 `ADDIN awd / awdx / awdw`，原代码存在名字后面；存盘时 `docxSaveGuard` 调 `releaseFields` 还原。读不回编码、或还原后仍有 `ADDIN awd` 留在文件里就拒存，不能放宽。代码前面没有空格的写法也要能还原。REF、PAGEREF、NOTEREF、SEQ 仍是活域，由 `office_thread.js` 记住原文字并在引擎重算后写回（`settleFieldTexts` / `restoreFieldTexts`）。
- 没有显示结果的域和锁定的域，也由 `holdFields` 按住，不然只打开再存就会丢。
  1. 公式域（`EQ`：带圈字符、分数、根号、方框字）和 `SYMBOL`：Word 16 存出来就没有结果（带圈字符连 `separate` 都没有，其余是空结果），引擎会整个丢掉。`utils/docxFieldShown.js` 按代码给出看得见的字（①、甲、1/2、3√x、符号），标记名 `awdq`；存盘时结果没改就整段换回原来的元素，用户改过就留代码和改后的字。读不懂的写法和开关用 `awdw`，屏幕上不显示，存盘原样放回。拼音（`EQ \* jc`）仍由引擎转成拼音，还没有处理。
  2. 没有结果的 AUTONUM 系列、IF、MERGEREC、NEXT、NEXTIF、SKIPIF、INCLUDEPICTURE，引擎会丢掉或改成别的代码，也用 `awdw` 整段带走。空的 `w:fldSimple` 装不下标记，这几类先展开成 begin / 代码 / end 再按住，存出的也是展开的写法。
  3. `w:fldLock`：引擎一律去掉，标记名 awd 后多一个 `l`（`awdl`、`awdlx`、`awdlw`、`awdlq`），存盘时补回；带锁的 REF、PAGEREF、NOTEREF 也按住，F9 不更新带锁的域。
  4. 引擎把链接开头的域的 begin 和代码写到 `<w:hyperlink>` 前面，把修订里的域的 begin、代码、end 都写到 `<w:ins>`／`<w:del>` 外面，只有结果字留在里面。不收回去，再打开就换不回来，第二次存盘报 `DOCX_INVALID_XML`。`gathered()` 在还原前把它们收回去；没有按住的域（如 `SECTION`）在链接开头也是这种写法，同样收回。
  5. 修订里不显示的域没有字能带住修订，给一个看不见的 U+2060 当结果，存盘时去掉。我们给的字整个没了，说明用户删了它或处理了那条修订，整个域一起去掉。同时处在插入和删除里的域，引擎会写成没有修订的普通字：不按住，域会丢；0.99.2 由后端的总保护拦下，这里还没有那道保护。
  6. 批注里一律不给显示结果：引擎导出批注时丢掉所有域标记，只留字，会多出原件没有的字。域因此丢了；0.99.2 由后端的总保护认出并只存副本，这里还没有那道保护。
  7. 新加标记名要同时改 `docxSaveGuard.js` 的计数和 `withoutFieldMarks`。
- 引擎存盘时会改写没碰过的域代码，屏幕上看不出，由 `utils/docxFieldNames.js` 处理：①编号名 Figure、Table、Illustration、Drawing、Text 会按界面语言翻译（`SEQ Figure` 变 `SEQ 图示`，`TOC \c "Figure"` 同样），Word 里再加图注就接不上号。打开时在名字后加 `_awd`，存盘时去掉，去不掉就拒存。②索引和目录条目（XE、TC）必须保持活域，否则更新索引会找不到它们；引擎会加 `: `、丢开关，存盘时按条目文字从打开时的代码（`readDocxBaseline`）取回，同文字的条数对不上就不猜。带格式的条目文字（部分加粗）取回后只有一种格式。③SEQ：引擎只在“`SEQ `”（大写）与第一个 `\` 之间找名字，找不到就把名字丢掉，所以打开时把小写改成大写、没有开关的补上 ` \* ARABIC`；它又只会写回五种格式，`\s 1`、`\r 5`、`\h`、`\* CHINESENUM3`、`\* MERGEFORMAT` 都丢，存盘时由 `restoreNumberings` 按“名字＋格式＋显示的编号”从打开时的代码取回，编号更新过就按次序；认不准就保留引擎的写法。④按 F9 和“全部接受/拒绝修订”会重新编号，而引擎不认 `\s`（按章重新编号）、名字后的书签、`\h` 和中文数字等格式，名字带引号时每个都算成 1，同一名字两种写法会当成两组：这类名字由 `uncountedNames` 在打开时挑出，随 `load_document` 等命令的 `fixedNumbers` 交给编辑器，这一组编号一直保留文件里的字，要到 Word 里更新，显示这类编号文字的引用（REF）也一样，否则图注和引用对不上（`fixedTextTest`），页码引用照常更新；`\r`、`\c`、`\n` 引擎算得对，照常更新。样式名 Figure、Table 等被引擎译成中文的还没有处理。
- 点进正文后几十毫秒，焦点就在输入法的隐藏输入框里，F9 由 `zetaOfficeImeOverlay.js` 转成 `ui_command update_fields`；焦点还在画布上时归引擎自己做，两处不能都做。测试按 F9 前要等焦点到输入框，否则测不出真人的情形。
- F9 只更新光标处或选中的域（`selectionTest`），与 Word 一致：引用和题注编号引擎只能整份重算，算完把没选中的写回；表格公式、日期和文档属性由 `updateHeldFields` 更新；算不准的保留原文字。一次 F9 只占一步撤销。写回文字时必须锁住撤销管理器（`eachFieldQuietly`），否则每次存盘都多一步撤销，并清掉「重做」。F9 改了哪几段由 `reportFieldUpdates` 在撤销步结束后报给存盘总保护（`noteSessionText`），不报就会被当成「没碰过的内容变了」而拦下。四个「更新」命令由 `watchFieldUpdates` 自己的派发拦截器接，不要并进批注那条拦截器。全部接受/拒绝修订后，指向修订书签的引用取新结果，其余引用保留原文字。
- 域代码区里出现普通文字（`w:t`）一律算坏文件（`fieldCodeCheck`），但原件打开时就有的（`readDocxBaseline` 按位置记下）不拦，只拦这次存盘新弄丢的。链接以域开头、后面的字被写进域代码区时由 `repairFieldStart` 移回；认不准的（例如两位作者的修订叠在同一处）拒存；页码后面紧跟浮动图片或图形的，引擎只写一份，移回即可；紧跟脚注号、嵌入式图片或公式的链接拒存，因为引擎会把它们重复写出，撤销也没用：`stuckLink` 把段落和链接随拒存结果带出（`link` 字段），提示改用 `editor.invalidDocxLink`，叫用户在页码后面加一个空格（真引擎逐种试过，开着修订且页码是别人插入的要先关修订）。紧跟浮动文本框的只有通用提示。
- 目录、图表目录里的条目还没有保护，目录域的开关次序也会被引擎改写。
- 验证：`tests/lowa-unit/docx-field-text.test.mjs`、`docx-field-start.test.mjs`、`docx-field-float.test.mjs`、`docx-field-names.test.mjs`；真引擎 `npm run test:lowa-field-text`（每个候选包都跑）；真引擎逐字比对 `node tests/lowa-e2e/docx-roundtrip.mjs <文件夹> --out <文件夹>`，只比两个文件用 `python3 tests/lowa-e2e/docx-full-text.py 改前.docx 改后.docx`。

## 移入回收站的已打开文件（dev-board#2024，2026-12-07）

FileTree 移入回收站（单个/批量）前按 `allFiles` 的 parentId 链算出被删项连同文件夹子孙（`collectSubtreeIds`），经 `beforeSoftDelete` 钩子让工作台把其中已打开、未落盘的 Office/纯文本/draw.io 编辑器先存掉（`utils/deletedFileTabs.js`，判据同 closeFile；存不下就不删并提示），删除后 `file-deleted` 带子孙 id，标签全部关掉。后端对回收站文件的保存回 409 `reason:"FILE_IN_RECYCLE_BIN"`（awd backend，dev-board#2021），LibreOfficeEditor 落成 `binnedSaveFailed`（不是 movedSaveFailed）：改动留在编辑器、保存暂停，提示条「还原」（从最上层仍在回收站的祖先文件夹还原，再补存）/「关闭」（`awd:close-file-tab`）。Word/Excel/PPT 共用此路径；PDF 预览不保存，只随删除关标签；纯文本/draw.io 被拒收时仍是通用保存失败。Excel「删除当前表」先确认。
- 回归：`tests/project-home/recycle-bin-open-tabs.test.mjs`、`tests/toolbar/calc-delete-sheet-confirm.test.mjs`。

## PPT 文本框 / Excel 单元格打完字保存（#2657，0.98.1）

- **PPT 存旧字的根因是 worker 手里留着形状的 UNO 引用**：文本框编辑中，经形状读一次文字（工具栏每键的 `get_ui_state` 读字符格式）后，只要 JS 代理还活着，之后所有经它的读（导出也是）都回第一次读到的字；代理要等 V8 GC 才释放，所以同样操作时好时坏。实测（无界面 r16，同一 worker、同一序列）：不强制 GC 三次存盘都是空标题，导出前对 `em-pthread_1` 强制 GC 则 3/3 正确。修法：①编辑文字时（`impressTextEditing()`：`.uno:InsertSoftHyphen` 只在文字编辑态可用）格式读命令状态（`impressEditCharFormat`），书写系统（字体框用）由 `impressScriptKind` 读一次、拿到的 XText 当场放掉；`activeImpressContext` 编辑态下不读任何形状文字（选区可能是不指名形状的文字区间）；②读完放掉引用（`releaseImpressRead`、`shapeText`/`shapeCharFormat`/`impressScriptKind` 放 XText 与游标）。**别再在 worker 里长期持有形状代理**（试过「钉住当前页形状」，结果每次存盘稳定晚一次）。改名再改回的绕法已去掉。
- 投递的按键（`postNativeKeys`）在本条命令里就处理掉（`drainNativeKeys`），不再等 Qt 下一轮——否则紧跟着的单击（框外、别的格）或切页命令先到，最后一个字落空。
- 导出（含 PDF）前对打过字的页（`impressTypedPages`）先读一遍、导出后再读一遍，不一致就报 modified 再存（`impressSaveStart/Done`）；加页/删页/移页/撤销/重做之后位置不再可信，下一次存盘读全部页（`noteImpressStructureChanged`）。导出时正在编辑的那页不读，记 `impressEditSaved`；在用户编辑文字期间跑过的 `slide_*` 命令（AI 读写）同样记上。编辑结束（选区变化、按键后的刷新、`get_ui_state`、导出、settle）报一次 modified，宿主把落定的字再存一次。
- **宿主比引擎晚一跳知道改动**：`flushSave` 发 `get_doc_kind {settle:true}`，worker 处理未处理的输入、报编辑结束后回 `settled:true`；回答到达时之前的 modified 已经到了（同一通道、按序）。普通保存在不脏时问；已脏只等输入法提交（最多 1.5 s）就导出。**只有 `settled:true` 才算干净**：超时（relay 回 `outcomeUnknown`）、出错、旧 worker、输入法一直没提交，一律 `flushSave` 返回 false 并显示 `editor.status.latestUnsaved`（「刚改的内容还没有保存」，statusKey `saveFailed` + `latestUnsaved`，带「重试保存」，不自动重试、不循环导出）——关标签走「放弃并关闭 / 继续编辑」，退出、离开中止。Cmd+S 的 settle 超时同样落这条，不许留着「已保存」（#2657 R3）。原生 LOK 没有这条请求，跳过。
- **`final`（关标签、离开工作台、退出登录、退出应用）不论脏不脏都 settle 并带 `endTextEdit`**：PPT 还在编辑的文字先按 Esc 结束再存。普通保存在途时来了 final，不复用它的 promise，排在它后面跑自己的 final flush（`_flushFinal`，#2657 R1）。Esc 之后 `impressTextEditing()` 仍为真，worker 回 `settled:false, code:'TEXT_EDIT_NOT_ENDED'`，宿主不关、不销毁，显示 latestUnsaved（R2）。唯一豁免：干净且等着从磁盘重载（`_pendingReload`）的编辑器不问。Excel 未离开单元格直接存见下面 #2825 一条。
- **settle 只认引擎的正面回答（#2657 B2）**：`drainNativeKeys()` 失败（`processEventsToIdle` 抛错）时返回 false、键仍记为待处理（下次再排）；`settleInput` 返回 null 才是 settled，否则回码：键没排进去 `INPUT_NOT_APPLIED`；`endTextEdit` 时 PPT 编辑态读不出（`impressTextEditState()` 查状态抛错或没有状态，返回 null）`TEXT_EDIT_UNKNOWN`，Esc 之前读不出就不按 Esc；Esc 之后仍在编辑 `TEXT_EDIT_NOT_ENDED`、读不出 `TEXT_EDIT_UNKNOWN`、Esc 本身没排进去 `INPUT_NOT_APPLIED`。宿主对所有 `settled:false` 一视同仁（latestUnsaved、留标签）。工具栏等尽力而为的调用仍用 `impressTextEditing()`（未知按不在编辑），行为不变。真引擎上「不在编辑」时状态是否总有回答，靠 PPT e2e 的正常关闭用例守着（正常关闭回 settled:false 即算失败）。Excel 单元格编辑态与 PPT 同法读 `.uno:InsertSoftHyphen`（`calcCellEditState()`），还在编辑回 `CELL_EDIT_NOT_ENDED`、读不出 `TEXT_EDIT_UNKNOWN`。
- **之后 settle 成功、也没有没存的改动，就清掉「刚改的内容还没有保存」**（`runFlush` 末尾，#2657 F5）：Cmd+S 的 settle 超时之后，再按「重试保存」或 Cmd+S 时引擎答了 `settled:true`、编辑器不脏，`latestUnsaved` 清掉，statusKey 从 `saveFailed` 回 `ready`。否则保存栏一直报失败，检查点恢复也一直被挡着。上传失败还没解决（仍脏）时不清。
- **存完回读（#2657 block 2，负责人规则：只有在导出的字节里读回最新输入才显示「已保存」）**：带 `saveSnapshotId` 的 `export_document` 回 `verify`（worker `lastEditedExpectation`，最后打字的位置由 `lastEdited` 记）：PPT 在文字编辑态回 `{pending}`，否则回最后打字那页每个形状的非空文字（一个形状一项，全删光是空数组）；Excel 单元格还在编辑（`.uno:InsertSoftHyphen` 可用，未经真引擎验证）回 `{pending}`，否则回该格的数值、文本、`empty`（清空）或 `formula`+结果；读模型抛错回 `{unknown}`；没打过字或换了文档回 null。宿主 `utils/savedInputCheck.js` 的 `exportHasLatestInput` 在 zip 里逐形状、逐格比（解 `_xHHHH_`，不算 rPh 注音；部件缺失、读不出、公式规范化后不同都回 null）。`saveDocument` 的结果分四种：读回 → 已保存；缺 → 再导出一次，仍缺则照常上传、返回 false、显示 `latestUnsaved`；null（读不出、不可比）→ 照常上传、返回 false、显示新状态 `editor.status.saveUnconfirmed`（「无法确认已保存」，20 语种），绝不显示成功；pending → 照常上传、保持脏（`_savePending`）、不暂停自动保存也不报失败，编辑结束时的 modified 再触发保存。一旦某次导出读出「缺」（`_latestMismatch`），之后只有一次正面读回才能清掉：没有 verify、读不出的导出都按「缺」算，F5 的 settle 清除也不清它。Word 不查。已知代价：pending 可能多导出一次；Excel 单元格编辑中关标签会弹「放弃并关闭」；公式误判会显示「无法确认」。
- **Excel 不离开单元格直接存（dev-board#2825，0.99.0）**：Calc 在单元格输入期间不报 modified，干净的表一存就是旧值还显示「已保存」。规则：①**显式保存代用户提交**——Cmd/Ctrl+S（`save-request` → `retrySave({commitCell:true})`）、「重试保存」链接、关标签与退出（`flushSave` 的 `final` 隐含提交）发 `get_doc_kind {settle, commitCell:true}`（只在 `docKind==='calc'` 时带；脏的 Calc 显式保存也先 settle）。worker `commitCalcCellEdit()` 投递一个 RETURN（与用户按 Enter 一样，自动完成会被接受），确认 `calcCellEditState()===false` 后 `ctrl.select(原选区)` 把光标放回原格；回 `committedCell:true`，宿主据此标脏并导出（不等引擎那声 modified）。**只在可能弹框时不代按**：worker 没从第一个键起跟踪到这次输入、输入是公式、或该格带数据有效性，一律不投递 RETURN，回 `CELL_EDIT_NOT_ENDED`、单元格原样留着；Enter 没结束编辑也回 `CELL_EDIT_NOT_ENDED`，读不出回 `TEXT_EDIT_UNKNOWN`，照旧 latestUnsaved。②**自动保存与其他 flush（页面隐藏、AI 准备、非 final 的离开/登出）不提交**（LRU 淘汰 `librePool.js` 与跨窗格拖标签 `tabDragSplit.js` 用 `final:true` 调 `flushSave`，会提交正在编辑的单元格，随后卸载实例）——代按 Enter 会打断正在打字的人，下一键还会覆盖整格。改为 worker 在编辑态变化时发 `cell-edit {editing, documentSeq}`（按键后的刷新、选区变化、每次 settle；`editor-main` 转成 lo-relay `cell-edit`），`load_document` 成功返回 `documentSeq`，宿主丢弃 seq 比当前文档小的 `cell-edit`（旧文档的迟到报告），`remountEditor` 清掉编辑态；宿主 `_calcCellEditLive` 为真时保存栏显示 `editor.status.calcCellEditing`（「单元格仍在输入，按 Enter 后再保存」），不显示「已保存」；换文档复位。③**输入法组字中不提交**：拼音只在客体覆盖层的 input 里，不在单元格；此时按 Enter 提交，组字结束后的字会落在非编辑态的格上、新开输入覆盖整格；代平台结束组字（blur）在 macOS 会把拼音字母直接上屏。所以宿主 `_imeComposing` 时 `settleEngineInput` 直接放弃（Calc 记 `CELL_EDIT_NOT_ENDED`），按未保存处理并显示同一提示；worker 不知道组字状态，**新调用方不许在组字中发 commitCell**。**组字刚结束也不提交**（`IME_END_COMMIT_GUARD_MS` = 1.5 s，r3）：拼音没选、直接用鼠标点标签 ×，失焦先结束组字，覆盖层把没选的拼音当普通字转发，`ime-composing false` 比 click 先到宿主；宿主分不清这种结束和用户选了词，所以组字结束（`_imeEndedAt`）后 1.5 s 内开始的保存一律不代按 Enter，回 `CELL_EDIT_NOT_ENDED`。代价：选完词 1.5 s 内按 Cmd+S 也只给提示，等一下再按或按 Enter 即可。**保存在等待期间用户又打了字，也不提交**（r3）：Cmd+S 碰上正在导出的自动保存时，`runFlush` 要先等 `saving` 结束，这段时间用户接着打字，事后再代按的 Enter 会落在字中间。宿主 `_userInputSeq` 在每条无节流的 `user-input` 和 `ime-composing` 上加一，`flushSave` 发起时记进快照（`ime.input`）；`settleEngineInput` 时数字变了就不代按 Enter，回 `CELL_EDIT_NOT_ENDED`，下一次 Cmd+S 再提交。Cmd+S 自己那一下按键的输入上报在 `save-request` 之前到，不算。100 ms 节流只留给 `interaction` 的自动保存空闲判断，不再丢弃保存序号。Word/PPT 不带 `commitCell`，路径不变。回归：`lowa-unit/calc-settle-cell-edit`（`OFFICE_THREAD_SOURCE` 负对照）、`project-home/flush-save-settle` 的 `2825:` 用例（`LIBRE_EDITOR_SOURCE` 负对照）、真引擎 `npm run test:lowa-calc-save-after-cell-edit`（CI「LOWA revision round-trip (real engine)」任务；cmd-s-in-cell / close-quit-in-cell / autosave-in-cell-reported / composition-in-cell / invalid-in-cell）。
- **上传完成前又开单元格输入不算 final 完成（dev-board#2825 合并复核及第二轮）**：Calc 导出上传期间收到 `cell-edit {editing:true}` 时，`runFlush` 保留 `calcCellEditing`；`_userInputSeq` 已比本次 flush 的 `ime.input` 新而 `cell-edit` / `input-committed` 尚未到达时，final 刷新仍保守保留提示、`markLatestUnsaved()` 并返回 false，关标签弹「放弃并关闭 / 继续编辑」，`flushDirtyEditors` 计失败。普通 Cmd+S / 自动保存仍按既有契约返回该次上传的结果（上传成功为 true），但 `user-input` 也包含滚动、选格和方向键，不能只凭序号变化显示「单元格仍在输入」：有 `_calcCellEditLive` 才显示该提示；仅序号变化时保持 dirty、显示待保存并补排一轮自动保存复核，真实单元格输入的迟到 `cell-edit` 仍会接管提示，提交后再存。dirty 的 Calc final 刷新若 settle 失败而已有模型改动完成导出上传（`_savePending`），同样标 `latestUnsaved` 以走关闭确认；`CELL_EDIT_NOT_ENDED` 后只有 `_calcCellEditLive` 仍为真才保留单元格提示，未提交时不补排未变化导出，上传期间已按 Enter 提交且 dirty 的则在继续编辑后恢复自动保存。这些补偿仅判 `docKind==='calc'`，Word/PPT 路径不变。
- 回归：`tests/lowa-e2e/ppt-save-after-click-outside.mjs`、`calc-save-after-cell-edit.mjs`、`ppt-save-right-after-input.mjs`（`PPT_SAVE_WORKER` 指定旧 worker、`OLD_WORKER=1` 做负对照；脏判断数 worker 实际发出的每一条 modified）；单测 `lowa-unit/impress-save-settle`、`impress-settle-not-ended`（R2/B2，`OFFICE_THREAD_SOURCE` 指旧 worker 负对照）、`saved-input-check`、`last-edited-expectation`（`OFFICE_THREAD_SOURCE` 负对照）、`ppt-interaction-read`、`ui-state-enumeration`（真 `activeImpressContext`）、`project-home/flush-save-settle`（真 relay 与宿主事件订阅，R1/R2/R3/F5/B1 检查点/回读；`LIBRE_EDITOR_SOURCE` 指旧组件负对照）、`flush-dirty-editors`。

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
- **存盘结果只进了副本时（应答带 `textLoss`，dev-board#2775）**：`saveDocument` / `flushSave` 仍回 `false`、`dirty` 仍为真，因为原文件没写；换引擎、关标签、换侧、退出、LRU 都靠这两样判断「能不能放手」，别改成 `true`。自动存盘照常往同一份副本写。`savedCopyName` 非空＝编辑器里现在的全部内容都在那份副本里：状态栏写「已保存到副本…」，不再重复写，`onDocModified` 一来就清空；关标签时问的话写明副本名，离开工作台 / 退出用 `flushDirtyEditors` 回的 `copyOnly` 换成对应说法。副本没写成（`TEXT_LOSS_NOT_KEPT`）按退避自动重试。换文件、重载、恢复检查点、进程没了、存回原文件，都要调 `forgetTextLossCopy()`。
  后端 `ProjectFileContentService.keepTextLossCopy`：一次载入（`editSession`）对应一份副本；覆盖前核对副本的 SHA-256 还是我们上次写的、且没被 Word / WPS / LibreOffice 打开（看锁文件），否则另建一份，应答 `textLoss.previous` 带上一份的名字；迟到的旧上传按存盘次序拒掉。只管 .docx；表格、演示和 PDF 不走这条。回归：`tests/project-home/libre-save-two-checks.test.mjs`、`SaveConflictCopyTest`。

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

### 标题、作者、主题的关系类型（dev-board#3197）

引擎存 docx 时把 `_rels/.rels` 里指向 `docProps/core.xml` 的关系类型写成 `officedocument/2006/…/metadata/core-properties`，Word 不认，绑定「文档标题、作者、主题」的内容控件显示成空的（xlsx、pptx 实测写得对）。`createRelayExecutor` 对每份存出件和打开时的基线调 `repairCoreLink()`（`utils/docxAppProps.js`）改成标准的 `package/2006/…`，只动这一个条目，已经对的原字节返回。`window.__loExecutor` 不经过这一层，拿它取存出件的脚本看到的仍是错的。后端 `DocxTextGuard.wrongCoreLink` 再核一次：类型还不对就只存副本，不看基线结论；加密的 docx 读不了，不核。守门：`tests/lowa-unit/core-link.test.mjs`、`SaveConflictCopyTest`、`TextBaselineControllerTest`。

### AIGC 隐藏标识（dev-board#3049）

国内版 AI 新建的文件带自定义属性 `AIGC`，编辑器保存（`export_document`）会原样带着，不用宿主补，`npm run test:lowa-aigc-record` 守着（Word / Excel / PPT 各编辑、保存、重开、再保存）。**PDF 导出不带**，所以 `exportPdf` 在桌面端把字节交给 `labelExportedPdf` 补一次，失败就用原字节。规则见 `ref/ai-doc-bridge/streaming-and-new-files.md`。

### 检查点恢复的文件保存屏障（dev-board#1088）

`utils/checkpointSaveBarrier.js` 按 projectId/fileId 登记从导出开始到实际 upload promise 结束的保存 lease。prepare 同步建立屏障并等待这些 lease（不依赖 Vue refs）；reload/abort 只能释放同一 restoreId。恢复期间新登记实例使本次恢复失败；文件 generation 同时拦截恢复结束后才登记的旧预取/旧模型，成功加载当前 generation 的后端字节才解除实例失效状态。

上传 rejection 保守保留本页面会话的 uncertain 状态，后续 checkpoint prepare 拒绝，普通 reload 不清除该状态；即使编辑器已卸载也不会遗忘。当前实现不提供跨页面、跨客户端的服务端写入 CAS，因此不能声称 HTTP 超时后本地重开即可证明旧服务端写入停止。普通加载失败可通过现有重试/重载恢复，uncertain 上传则需核对服务端文件与请求结果。回归：`node --test tests/project-home/checkpoint*.test.mjs tests/version-history/reloadChrome.test.mjs`。

本地轻量候选新增的版本化内容协议是上述旧上传路径的例外：`utils/localContentProtocol.js` 只在启动健康明确宣告数字 `coreContentProtocol=1` 后使用，按精确下载字节绑定 UID/身份/SHA，保存冻结字节与操作 UUID。响应丢失后先查同一操作回执；仅明确 `RECEIPT_NOT_FOUND` 才允许重发原字节，不能重新导出新内容冒用旧操作，也不能退回旧 POST。核验过的保存/取消回执仅释放该 UUID 的 uncertain 标记，其他未知上传继续阻止覆盖；有新输入时确认旧保存后再保存新代次。取消回执建立持久栅栏，迟到 PUT 被拒绝；该保证不能泛化到未使用此协议的旧上传或跨页面丢失的客户端状态。回归：`local-content-protocol.test.mjs`、`libre-local-content-save.test.mjs` 及实际保存后丢弃响应的完整应用验收。


页面销毁后丢失 reload/abort 时，恢复锁通过 `checkpoint-restore-state` 查询核对精确 conversationId/fileId/restoreId。服务端在 prepare 前登记“可能写存储”，仅在 prepare/storage.load/save 路径退出后移除，不以 run_state 或取消回执代替写入结束。新页面/普通重试确认 mayWrite=false 后失效旧实例、释放原操作并重新下载；查询失败或仍可能写入保持阻止。原 owner 正常 checkpoint reload 不走此对账；加载 seq 在首次 await 前捕获，迟到查询不能冒用后一次加载身份。该查询只用于已经收到 prepare 并持有本地精确锁的操作，不用于推断任意未知请求状态。同页残留的旧 pending entry 也走同一条对账：新 prepare 先用旧 barrier 自己的 conversationId/restoreId 查写入态，mayWrite=false 才 reconcile 旧操作（failCheckpointRestore 旧实例 + 清 pending）再走全新 prepare；同 restoreId 重复 prepare、查询失败/未知、mayWrite=true 或所有权已变一律保持阻止，不动旧 entry。对账成功不代表新 prepare 成功——旧实例被失效（ready=false/_checkpointInvalidated）后新 prepare 可能仍要在 `prepareCheckpointRestore` 处失败并给出重开指引。

## 自动再存（dev-board#3198）

保存没有得到确认（包括 502）时，Word / Excel / PPT（`LibreOfficeEditor`）和纯文本（`PlainTextEditor`）会自己再存，这是少数允许 502 后再发的写请求。四条都要守住：

1. 旧的一笔晚到不能盖掉新的：每次保存带 `saveSession` + `saveSeq`，后端 `SaveOrder` 对较旧的序号回 409 `STALE_SAVE`。
2. 间隔逐次拉长，次数有上限；到上限后明说还没存上，内容留在编辑器里，绝不显示已保存。
3. 再存成功不多出文件、版本记录或扣费：字节相同的再存按重复处理（`UploadRepeatTest`）。
4. 回 502 时不显示「正在维护」。

PDF 预览只读，不保存；转 PDF、合并 PDF 由用户触发，失败不自动重发。测试 `tests/project-home/libre-save-recovery.test.mjs`、`plaintext-flush-save.test.mjs`。
