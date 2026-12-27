# utility-tools / 文件预览、底稿定位、PDF 与音视频

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**资源管理器 Office 转 PDF（dev-board#1385）**：`ProjectFilePdfService` 的 Office 路径只接受
`LibreOfficePdfConverter` 的完整排版输出；原 POI/PDFBox 抽正文重画/过滤缺字的备用分支已删除。
缺 LO、启动失败、超时、非零退出、无产物或无效 PDF 都阻断且不创建项目文件；图片转 PDF 与已有 PDF 合卷仍用内置 PDFBox。
`FileTree` 单文件错误提供「使用内置引擎导出 PDF」，经 `file-export-pdf` → `fileTreePdfRecovery.js` 打开或激活普通可见标签，等待实际加载就绪后调用既有 `exportPdf({isCurrent})`，不替换或保存已打开的脏内容。保存失败不阻断当前内容导出；加载失败重试时必须等待异步加载完成，不能提前清编辑器的保存闸。
本机没有可用 LibreOffice（NOT_INSTALLED/NOT_EXECUTABLE/START_FAILED）时，`GlobalExceptionHandler.handleLibreOfficeConversion` 给失败信封多带 `reason=libreoffice_unavailable`（dev-board#2608），`FileTree.handleContextConvertToPdf` 对单个 Office 文件据此（`builtInPdfFallbackTarget`）直接发 `file-export-pdf`，不先弹「转 PDF 失败」；LO 已装但转换失败、多文件合并仍走原来的失败弹窗。只有声明了 `built-in-pdf-export` 的宿主（工作台）才自动走；`FilePickerDialog` 里的 `FileTree` 没人接 `file-export-pdf`，照旧弹失败说明。新增 `FileTree` 宿主要接这个事件时一并加这个 prop。
过程条可取消/就地重试，切项目、关标签、换 executor 都作废旧任务；系统另存为由用户选位置，只有 download-done 才表示保存成功。多文件仍先分别导出再合卷，不虚报自动合并。
发现器接受 `external.libreoffice.executable`、`LIBREOFFICE_PATH`、`SOFFICE_PATH`，支持完整执行文件/安装目录/app bundle，
其次 Mac 系统/用户 Applications、Homebrew/常见 bin，Windows ProgramFiles/ProgramW6432/x86/LOCALAPPDATA 和 PATH。
显式覆盖无效时不悄悄切另一套安装。独立 profile、参数数组无 shell、输出丢弃防管道阻塞、默认120秒等待后终止子进程。
组件管理可注入同一 bean 的 `probe()`：只执行最多5秒 `--version`，返回 `Readiness(status, executable, message)`，
状态 AVAILABLE/MISSING/NOT_EXECUTABLE/FAILED/TIMED_OUT。转换成功仅证明生成了有效 PDF，不能据此承诺任意专有字体像素级相同。
桌面后端 spawnEnv 将真实包/开发目录的 `frontend/dist/zetaoffice/cjk-kai.ttf` 注入 `EXTERNAL_PDF_EDIT_CJK_FONT_PATH`，
保留用户已有变量；`PdfEditService` 先验证可嵌入中文，实际替换/页码写入前再验证全部目标字形，失败不改原件。
回归：`ProjectFilePdfFidelityTest`（合成中文/表格/页眉脚/分页，真实native有安装才跑）、`LibreOfficePdfConverterTest`、
`PdfEditFontSafetyTest`（AWD_TEST_CJK_FONT 指向实际随包字体才跑嵌入项）、`backend-pdf-font.test.js`、
`file-tree-pdf-recovery.test.mjs` 和真实H5 `pdf-conversion-recovery-ui.mjs`（只mock服务错误，不联系用户后端）。

**文件预览/插入**：`FilePreview.vue`（docx/pdf/pptx/压缩包分流见 project-overview ~:5110-5157；PDF 走 Chromium 原生引擎渲染，标准 annotation 可见；`previewLoadIdentity` 将文件对象与 `wpsFileId` 合成一个 watch（dev-board#1504），切文件或同一轮更新对象/版本只加载一次；AI 改完 PDF 的 reload_file 仍可通过 Object.assign 原地更新版本触发重拉，不能只监视对象引用。定位符单独更新只跳转，不重新下载；回归 `tests/project-home/preview-load-watch.test.mjs`）、`FilePickerDialog.vue`、`FileStagingArea.vue`（原 `FileLinkDropZone.vue` 已删：文件关联的落点改成编辑器画布本身，见 ref/ai-doc-bridge/evidence-link.md「EvidenceLink 契约 → 前端」）；`FilePreview.vue` 还吃 `locator` prop（EvidenceLink 定位，详见下一条）；图片插入走 `libreofficeExecutorClient.js` insertImage → office_thread.js；desktop `file-service.js` + IPC `checkba:fs-read-file`（含敏感路径拦截+大小上限）；后端 `FileController.java`（download/upload/text/compare）、`ProjectFileController.java`（列表/folder/archive/批量/回收站/tags）、`DocFileLinkController.java`（doc-links）。

**底稿定位（EvidenceLink `locator` prop，尽调 P3，改这块之前必读）**：宿主
`openFile(file, {locator})` → `tab.pendingLocator` → `FilePreview` 的 `locator` prop →
`applyLocator()` 拷成 `appliedLocator` 并 `$emit('locator-consumed')`（不清 prop 的话切回
标签会重复跳转）。**locator 的分型 schema 见 `docs/superpowers/specs/2026-08-21-evidence-link-p0-design.md` §1.4，
不许在前端改口径**；解析、坐标换算全在 `utils/evidenceLocator.js` 的纯函数里
（`parsePdfLocator` / `parseImageRect` / `parseMediaStartSec` / `imageTransform` / `imageRectBox`），
组件里只做渲染与播放器控制。三条硬规矩：

- **缺字段一律退化成「只打开文件」**。坐标常来自 OCR 或外部核查服务，少给一个数是常态，
  纯函数这时返回 null，组件就什么都不画。**绝不补默认值凑一个框出来**——补出来的是假高亮。
- **pdf 不做「叠在原生视图上的高亮」**。PDF 由 Chromium 内置插件在 iframe 里渲染，它是
  不透明的：页面的实际像素位置、滚动量、工具栏高度都读不到，照着 `#page=` + `view=FitH`
  猜出来的坐标会把高亮画到别的行上。所以做法是：跳页走 `pdfSrc` 的 `#page=`，**高亮交给阅读器自己**：
  `pdfSrc` 再拼 URL 文字片段 `&:~:text=开头,结尾`（`pdfQuoteFragment`，dev-board#2513）。Chromium 内置 PDF 阅读器
  （Electron 45 / Chrome 159 实测，同源、跨源 iframe 与 blob URL 都行）按片段高亮并滚到引文，不要求词边界、
  英文跨行能配上；中文在 PDF 换行处没有空格，整句配不上，所以只取开头/结尾各 8 字（英文各 4 词，≤16 字/≤8 词整句）；
  截在词中间的长英文引文（≥100 字、以字母结尾）结尾去掉最后一个词；片段只高亮第一处，`occurrence>1` 不给片段。
  片段与 `pdfViewerPage` 一起在 `applyLocator` 定下（`pdfViewerFragment`，进 iframe key）。不认片段的阅读器只当 hash 多一段。
  `.evidence-locate-card` 是阅读器**上方**的一行（`.preview-pdf` 改 flex 列、卡 `order:-1`，不再绝对定位压在页面上；
  右上、右下都压过正文，dev-board#2506/#2513），默认收起：第几页 + 引文（或查找状态）+ 复制；展开看整段引文。
  有引文时不画 A4「页位图」——只有一道横线的白框看不出东西（走查 #6），高亮交给文字片段；**只有 `rects` 没有引文**时阅读器无字可高亮，条默认展开并画页位图（`pdfMapRectStyle`，review-2409 #7）。
- **只有 `quote`、没有 `rects` 时到后端查（dev-board#2506）**：`applyLocator` → `lookupPdfQuote` →
  `services/pdfLocate.js` → `GET /api/projects/{pid}/files/{fid}/pdf-locate?quote=&page=&occurrence=`
  （`ProjectFilePdfLocateController` + `service/file/PdfQuoteLocator`，PDFBox 文字层、去空白逐字归一匹配）。
  查到就把 `page`/`rects` 补进 `appliedLocator`；阅读器的 `#page=` 与 iframe key 读的是单独的 `pdfViewerPage`，
  页码晚到时只有**卡还开着、指针没进过阅读器**（`markPdfViewerTouched`，iframe `@mouseenter`）才重挂跳页——
  用户已经在翻、或关了卡，就只在卡上写第几页，不把人拽走、不重下流式文件。卡片状态 `pdfLocateStatus`：
  `searching`「正在查找」/ `missing`（服务端 `found:false`）「未在本文件中找到」/ `noText`（`found:false` 且
  `hasText:false`，扫描件）「没有可搜索的文字」/ `failed`（请求失败、无项目 id）「暂时查不到」——**只有 missing 才许说
  未找到**。旋转页只回页码不画框。插件引文、依据窗格、AI 引用都走这条。
  接口开销有上限：文件超 64MB 不查、只扫前 2000 页、10 秒抽字预算（超限回 `truncated:true`），整份文档一个
  stripper 顺序抽一遍、命中即停，流缓存走临时文件；结果按 文件 id+updatedAt+大小+参数 缓存在控制器里（LRU 256）。
  不存在 / 别的项目 / 无权读回同一个 `FileAccessDeniedException`；PDFBox 的运行时异常一律映射成「无法读取」，不透原文。
  匹配前整串 NFKC（分解形重音与合成形对齐）；**阿拉伯语/希伯来语未处理**：Collector 用的是视觉序的 TextPosition，
  不是 PDFBox 方向校正后的串，RTL 多词引文大概率找不到。
  回归：`tests/evidence/pdf-locate-card.test.mjs`、后端 `PdfQuoteLocatorTest` / `ProjectFilePdfLocateControllerTest`。
  文字片段配不上（中文片段跨了换行、扫描件、同一句出现多处）时页内没有高亮，只有定位条上的引文原文；
  再进一步只有两条路：引 pdf.js 自己渲染页面，或后端出「页面 PNG + 引文 rects」。
- **PDF 的页级操作在后端，不在预览层**（dev-board#805）。合卷 / 拆分 / 提页 / 删页 / 转正 /
  编页码与贝茨号是 `PdfTools` 的六个工具（`pdf_merge` / `pdf_split` / `pdf_extract_pages` /
  `pdf_delete_pages` / `pdf_rotate_pages` / `pdf_add_page_numbers`），底层 `PdfEditService`（PDFBox）。
  契约是**产出项目内新 PDF、原件一个字节都不动**，收尾只刷文件树、不发 reload_file，
  所以预览这一侧什么都不用改——用户在文件树里看到的是一份新文件。
  页码范围用 **1 基**（`pdf_inspect` 的 `pageIndex` 仍是 0 基），完整契约与地雷见
  `.claude/agents/ref/ai-chat/file-and-pdf-tools.md` 的「PDF 页级操作」。
  顺带：`PdfEditService.resolveCjkFontFile()` 现在会跳过 CFF 轮廓（sfnt 标签 `OTTO`）的字体——
  仓内那份 `NotoSansSC-Regular.ttf` 就是，PDFBox 嵌不进去，早先带中文的 `pdf_replace_text`
  会因此直接失败。
- **图片画框要跟着缩放/平移/旋转走**。`imageTx/imageTy` 的口径是**旋转后外接框的左上角**，
  `imageTransform` 按角度补一段平移把外接框推回该处，`imageRectBox` 用同一套口径算框——
  三处（居中摆放 `applyImageView`、缩放锚点 `zoomImageTo`、画框）共用一份 tx/ty，别在组件里
  另写一份换算。旋转只走 90° 步进（`imageRotate`），转完重新适应窗口。
  框**常驻**（缩放旋转后还要能核对），3s 后撤掉的只是压暗周边的那圈 `box-shadow`；
  工具栏「定位框」按钮可收起/重新亮出。
- **音视频交给 `components/media/MediaPlayer.vue`（dev-board#1023/#1024/#1025）**。FilePreview 只传
  `:kind :file :project-id :locator-sec`（`mediaLocatorSec`）并按 `mediaKey`（文件 id + wpsFileId）
  重建；取源、控制条、字幕、快捷键、时间标记全在播放器里。契约照旧：元数据就绪后 seek 并
  **`pause()`**、带定位绝不自动播放（`el.autoplay` 恒 false，自动播放只由 `afterMetadata` 决定），
  落地后 emit `locator-consumed` 一次；同一文件同一时刻再次被点中时 FilePreview 调播放器的
  `relocate()`（locatorSec 没变、watch 不触发）。媒体元素**命令式创建**
  （`document.createElement('video')` / `new Audio()`），模板里不许出现 `<video>`/`<audio>`：
  uni 会把它编译成自家组件，事件名与 ref 都不可靠。播放器模板一律原生 `div/span`，不用
  `view/text`——uni 会把 view 上的键盘/鼠标事件重建成普通对象（target 不是真节点、shiftKey 丢），
  快捷键与滑轨拖拽都要真事件。取源走直链 `?token=`（后端 Range，流式），`error` code 2/4
  回退一次 XHR blob（`_mediaReqId` 竞态防护随之搬来），日志里的 URL 一律 `redactToken`。
  CC「生成字幕」与右键转写同走 `confirmPaidTranscription`（dev-board#968，会扣 Credits）。
  平台档欠录音转写告知时，「生成字幕」先过 `utils/asrNoticeGate.ensureAsrNotice`（dev-board#2609）：就地拉起会议录音面板同一个宿主告知框（`confirmAsrNotice`），确认后接着付费确认与提交，取消则不提交；本机/byok 档不涉及告知，读不到档位时放行、由后端拦。回归 `tests/meeting-recorder/caption-notice.test.mjs`。

测试：`frontend/tests/evidence/locatorGeometry.test.mjs`（坐标换算，含四个旋转角与 CSS
transform 的自洽互校）、`previewLocate.test.mjs`（pdf 与图片定位各一个可复现实例，抠组件方法体真跑）、
`previewLocateRender.test.mjs`（用 vue 自带的 compiler-sfc + server-renderer 把模板真渲染成
HTML 再断言——模板里 class 名写错、v-if 挂错分支、i18n 键打错，只跑方法体的那份测试一个都发现不了）。
三份都在 `npm run test:evidence` 里，CI 跑。**模板里的中文注释会原样进 HTML**，
断言标签属性要先剥注释。音视频那一半在 `npm run test:media`：`tests/media/previewLocate.test.mjs`
（定位契约）与 `mediaPlayerRender.test.mjs`（`sfcLoader.mjs` 连 script 一起装载做 SSR 真渲染，
uni 依赖换桩；SSR 合并 class 的顺序不固定，按「含有这个类」断言）。

## 已知地雷（节选）

- **commons-compress 1.26+ 依赖 commons-lang3 ≥3.14（ArrayFill）**：Spring Boot 3.2 BOM 曾钉 3.13，
  PR#435 起 pom 属性覆盖；升 Boot 3.5.16 后覆盖为 `<commons-lang3.version>3.18.0</commons-lang3.version>`
  （BOM 的 3.17.0 有 CVE-2025-48924），别删、别降到 3.14 以下。缺了它，
  压缩包预览/解压遇到老 PKZIP imploded 条目（`BinaryTree` 解码）与 tar 写路径会
  `NoClassDefFoundError`——且是 Error，`walkArchive` 外层 `catch (Exception)` 兜不住，直接 500。
  回归用例 `extractZipWithImplodedEntryDecodesContent`（fixture `imploding-8Kdict-3trees.zip`）。
  升级 Boot 或 commons-compress 时重新核对这对版本。
- **图片预览的滚轮/双击不许写回模板 `@wheel`/`@dblclick`（dev-board#1014）**：`.preview-image` 是 uni `<view>`，
  uni-h5 的 `createNativeEvent` 只给 click / mouse* / touch / 键盘补字段，`wheel` 丢 deltaY 与 clientX/Y、
  `dblclick` 丢 clientX/Y——症状是「滚轮只能缩小不能放大、缩放时图跳到左上角」。现在由
  `FilePreview.syncImageViewportListeners`（mounted + updated，跟随 v-if 重建换元素）原生挂载，
  取值口径在 `utils/imageWheelZoom.js`（取不到 delta 不动、取不到坐标退视口中心）。`@mousedown` 在补字段分支里，
  不受影响。回归 `tests/project-home/image-preview-wheel-zoom.test.mjs`。

## PDF 加载与保活（dev-board#1504/#1514）

`PdfPreviewPane.vue` 为工作台 PDF 提供每窗格最多2个已访问查看器，隐藏用 visibility，保留页码/缩放，不对所有 FilePreview 无界保活。关闭、项目/账户/实际权限变化清理池，后台版本变化逐出。成员轮询按当前用户的身份、全局角色和项目有效角色判断；所有者不依赖成员清单，其他成员变化或同内容新数组不销毁查看器。权限重建后仍把当前 PDF 记入池。`FilePreview.reloadFromBackend()` 强制刷新，即使 wpsFileId 未改变；取消旧请求并以请求世代隔离迟到结果。

H5 的项目 PDF 先用鉴权 HEAD 校验，再让内置查看器直连 `/api/files/{id}/download?inline=true`，复用媒体 URL 的 session 鉴权，不打印带 token 的 URL。Spring 与轻量 LocalCore 同时支持 PDF-only inline，原下载仍 attachment，Range 和每次权限校验不变。旧服务未支持 inline、查看器加载失败时回退鉴权 Blob；sourceUrl 与非 H5 保留 Blob 路径。iframe load 仅为导航接收确认，首屏性能必须另看正文像素。

版本恢复按 affectedFileIds 处理 PDF，包括受保护的项目版本流程；AI 后端更新有新版本号时等待 watcher 的既有加载，无新版本号则显式重载，两者都须等待查看器接收结果，失败不得报更新成功；文件树同步同时更新 PDF 版本及大小。覆盖测试：`tests/project-home/pdf-version-restore.test.mjs`；后端 `FileControllerRangeTest`、`LocalCoreHttpReadsTest`。PDF 按真实阅读/AI修改/版本能力验收，不把 Word 的输入和保存结论外推。
