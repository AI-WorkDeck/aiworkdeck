# doc-editor / 新建模板、冷启动预览、加密与旧格式文件

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 新建文档的随包模板（dev-board#2022，2026-12-07）

「新建 Word/Excel/PPT」由后端 `LocalFileStorageService.createFromTemplate` 复制 `backend/src/main/resources/new-document/` 的随包模板（安装包里原来没有 `docs/template.docx`，旧的裸 `XWPFDocument` 没有页面尺寸，引擎按 Letter 落盘；表格 Letter；演示 4:3 且首页空白）。纸张由 `NewDocumentTemplates.paperFor(地区, 界面语言)` 决定：桌面版取操作系统地区（JVM `Locale.Category.FORMAT`），在 `LETTER_REGIONS`（美、加、墨、菲等）里用 Letter，其他已知地区一律 A4；地区未知（云端进程）才看界面语言，en-US → Letter。页边距 2.54 cm（= 页面设置「常规」），字体未定（仍是引擎默认，E2 另议）。演示文稿 16:9、首页标题版式带空标题/副标题占位。服务器显式配置的 `storage.local.template-path` 文件存在时仍优先用于 .docx（源码目录下跑后端会用到仓库里的 `docs/template.docx`，是 A4）。
- **没有缺省字号的 docx 存一次字号就变（dev-board#2357）**：引擎缺省是中文 10.5、西文 11（工具栏只显示中文那个），docx 的缺省字号只有一格，导出写的是西文的 11，于是中文变大、分页移动。规则（产品决定）：①新建文档按界面语言写进文件自己的样式——中文界面 10.5，其他语言 11；后端凡 `new XWPFDocument()` 一律经 `util/DocxDefaults.apply`（`DocxDefaultsTest` 扫源码守着，不许裸建），新建模板按语言分份；新建文件的段落缺省（段前段后 0、单倍行距、不开孤行控制）与中文字体（Noto Serif SC）也写明编辑器显示并存盘的值，否则 Word 用自己的段后 8 磅 / 1.16 倍行距 / 微软雅黑，第一次保存后 Word 里页数会变。②外来文件没有样式部件、或样式部件里没有 `docDefaults` 的（Word 这时按自己的 Normal 模板显示），由 `office_thread.js` 的 `applyNoStylesDefaults` 在打开时按正文定：汉字占「字母+汉字」一半及以上用中文 Windows Word 的 11 磅等线、段后 8 磅、1.16 倍行距（owner 12-16 决定，G-9 实测；`noStylesDocxProfile` 里的 `ZH_SCREEN_LIKE_WINDOWS_WORD`，关掉回到 #2357 的 10.5 磅、0 磅单倍），否则（含空文件）用英文版 Microsoft 365 Word 的 12 磅 Aptos/DengXian、段后 8 磅、1.16 倍行距；都开孤行控制（Word 缺省开、引擎缺省关）。只管屏幕：存盘不写这些缺省（见下一条）。docDefaults 为空（rPrDefault、pPrDefault 都没有）的中文正文文件也按这套补；写了段落缺省、只缺字体字号的中文文件保持原样（编辑器里等线单倍行距比 Word 高，补了反而多一页，G-9 e-pPrOnly-zh）。`docDefaults` 在而没写字号的（Word 显示 10 磅，引擎一致）不动。③docDefaults 里字体字号、段落缺省都写了的文件这段代码不碰（存出的 styles.xml 与改前逐字节相同）。打开时记下的原文件属于当前模型：只换署名（`load_document({authorName})`）、空字节、换文档被拒都不清记录；第一种打开方式失败走 `private:stream` 的，同样从 MEMFS 里的原字节记下，原字节没写进 MEMFS 时不补屏幕缺省（复核 P1/P2，`default-font-size.mjs` 的「换署名 / 换文档被拒 / stream 打开」三条路径）。已经存成 11 的旧文件不自动改。回归：`npm run test:lowa-default-font-size`、`tests/lowa-unit/no-styles-docx-profile.test.mjs`。
- **存盘只写回原文件写过的缺省（dev-board#2375）**：上面②那套缺省只管屏幕。没写缺省的文件，每种 Word 用自己的一套（G-9 实测：中文 Windows Word 11 磅等线、段后 8 磅、1.16 倍；英文 Mac Word 12 磅 Aptos、段后 8 磅、1.16 倍），存盘写死哪一套都会让另一种 Word 变样。所以 `export_document` 之后由 `restoreStatedDocx` 按打开时记下的原 styles.xml（`recordStatedDocx` / `statedDefaults`）改写：docDefaults 与缺省段落样式里字体、字号、段距、孤行控制等属性，原文件（docDefaults 或缺省段落样式任一处）没写的就删（`pruneUnstatedDefaults`）；原文件没有主题部件就去掉引擎生成的主题（连同 rels、Content_Types、themeFontLang），有的话放回原文件的主题字节——引擎重写的主题丢了按文种的字体表（Hans=等线 等），Windows Word 的中文字体会跟着变。打开后缺省被改过（`defaultsSnapshot` 不同，如 AI 改正文样式）就不删、照常写出。占位字体（OpenSymbol 等）仍写成空名（`dropDocDefaultFonts`）。ZIP 改写用 `zipRewrite`（换部件或删部件，其余逐字节拷贝）。**已知不能对齐**：原文件根本没有样式部件时，中文 Word 用内置「正文」（孤行控制关），英文 Word 开着；存盘必然带样式部件，只能随 Word 的通常缺省（开），中文 Word 里分页位置可能移一段，字号段距页数不变。回归：`default-font-size.mjs` 的「存盘不多写原文件没写的缺省」「主题部件与原文件一致」，`lowa-unit/docx-standin-fonts.test.mjs`。
- **限制编辑与「标记为最终版本」照原文件写回（dev-board#2430）**：引擎导出会去掉 `edit="trackedChanges"` 的 `w:documentProtection`，其余的把 hash/salt 写空、丢掉 algorithmName/hashValue/saltValue/spinCount（Word 里密码失效，谁都能不输密码解除）；只读保护还会被加上 docProps/custom.xml 的 `_MarkAsFinal`（Word 显示为最终版本）。`restoreStatedDocx` 里 `restoreDocumentProtection` 把原 settings.xml 的元素逐字节写回（原文件没有就不写，引擎去掉了就按架构顺序插回），`dropMarkAsFinal` 只在原文件没有时删这一条属性，custom.xml 是引擎只为它建的就连部件、`_rels/.rels` 关系和 Content_Types 一起去掉。编辑器打开受保护文件仍可直接编辑、不提示（另卡）。回归：`npm run test:lowa-document-protection`。
- 模板由 `NewDocumentTemplatesGenerator`（测试树，`-Dawd.regenNewDocTemplates=true`）生成，别手改。POI 从版式复制占位时会带上「单击此处编辑…」提示字，生成器清空并补一个空 `<a:p>`。
- 地雷：引擎把副标题装成 `presentation.SubtitleShape`，worker `shapeKind` 只认 `*TextShape` 服务名，报成 `'text'`（大纲占位 `OutlinerShape` 同理）。
- 回归：`mvn -Dtest=NewDocumentTemplatesTest,BlankOfficeTemplateTest test`；真引擎 `npm run test:lowa-new-document-templates`（Word/Excel 打开、编辑、导出重开、转 PDF 的纸张；PPT 16:9 与占位；`NEW_DOC_TEMPLATE_DIR` 指向旧模板即转红）。字号与分页：`npm run test:lowa-default-font-size`。

## 关键文件（节选）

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

## Embedded Office preservation and read-only files (dev-board#2891)

Every LOWA component load uses `loadOfficeComponent`: before the first import it commits and reads back `Microsoft/Import.ExcelToCalc=false` and `WinWordToWriter=false`. Failure logs a diagnostic and retries on the next load; blank and ordinary files still open, while embedded modern Word/Excel packages open read-only until the settings are confirmed (PDF, presentation, chart workbooks and legacy binaries retain their existing behavior). This retains opaque Office payloads without an engine rebuild; it does not add editing of the embedded workbook/document.

`load_document` checks relationship parts before exposing an editable model; it scans Word object XML only for parts with embedded-object relationships. Parts are resolved by content type and relationship target, including legal attribute whitespace/prefixes and nonstandard note/worksheet paths. Embedded objects in Word footnotes/endnotes/comments, worksheet OLE relationships, grouped OLE objects, and Word objects without cached preview images open with native `ReadOnly=true`, `AsTemplate=false`. The guard follows the loaded model, survives rejected replacements, and clears on a successful safe/blank replacement. Inspection is bounded (20,000 entries, 16 MiB, 1.5 seconds between reads); inspection failures log and retain the previous opening behavior. This is a partial preservation measure, not a general package fidelity guarantee.

A fixed list allows selection/navigation `ui_command` names, Calc range selection/search/sheet activation and native Tab navigation; unknown UI commands and writes stay refused. Guest input refusals retain the persistent read-only line rather than the generic retry banner. The host shows one localized read-only line and disables autosave, Save and writing assistance; the worker refuses edits, revision acceptance/rejection, comparison/merge and document export on a protected model. Copies are not offered because they would omit the protected content. Unsupported export formats (including macro/template formats) use the same protection. An unrecognized or missing filename ending uses a supported stored `fileType` (including DOC, XLSX and PPTX); `Contract.docx.bak` with `fileType=docx` exports DOCX. With neither an extension nor a stored format, the legacy DOCX default remains; explicit macro/template endings are never overridden. Keep the host `officeSaveFormat.js` policy in sync with the worker.

Tests: `embedded-office-review.test.mjs`, `embedded-office-preservation.test.mjs`, `load-document-lifecycle.test.mjs`, and `npm run test:lowa-embedded-office` with `LOWA_ENGINE_DIR` and optional `EMBEDDED_OFFICE_OUT` / `EMBEDDED_OFFICE_CASES`. The real-host test types through IME, waits for normal multipart autosave, reloads five times, and compares embedded bytes. Fixtures are synthetic. Native Writer routing and binaries are unchanged.
