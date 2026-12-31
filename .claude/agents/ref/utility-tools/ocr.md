# utility-tools / 截图、OCR 与扫描件转 Word

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**截图**：入口 `checkbaDesktop.ocr.captureScreen`；desktop main.js 透明覆盖框选窗 ~:389-571（BrowserView 模式仅限其区域内框选 ~:426）、capturePage 抓取 ~:577/:585/:709、IPC：ocr-capture-screen/desktop/window/view + ocr-start-selection。**推荐链路是 ocr-capture-view（当前 BrowserView，免 macOS 录屏权限）**；无独立后端端点，产物统一走 OCR。
  **真实鼠标点不动 ≠ drag 区（tutorial-series#154）**：顶栏截图键与操作条都在 no-drag 里、`@tap` 在 H5 编成 click。真因是 mac 的「第一下点击」：主窗口 `acceptFirstMouse` 默认 false，窗口不是 key 时第一下真实点击只激活窗口、不进网页（CDP/element.click 不受影响，所以自动化里看着正常）；框选窗 `focus()` 抢走 key，关窗后 `done()` 里要 `mainWindow.focus()` 还回来。现主窗口设 `acceptFirstMouse: true`，测试 `desktop/tests/ocr-first-click.test.js`。
  渲染层浮层（project-overview.vue `.ocr-overlay`，样式在 project-overview.scss）的底图是一张冻结帧截图，叠在上面的 `.ocr-selection` / 提示条**必须用半透明字面量**，不能引用 `--awd-*-soft` 这类主题令牌（浅色下是不透明色，PR#657 令牌化曾把选区变成一整块 #EFF6FF，框住的内容全没了，dev-board#474）；提示条贴底居中，别钉左上角压交通灯与项目名。契约测试 `npm run test:ocr-overlay`。

**反馈浮窗的第二个截图消费者**：`FeedbackWidget.vue` 也走 `host.ocr.startSelection({mode:'window'})`，
自带一份等价的裁剪算法（不复用 project-overview 的实例态方法组）。改截图 IPC 的返回结构
（`{dataUrl, selection, bounds}`）要同时改这两处。见 `.claude/agents/feedback-optimizer.md`。

**OCR**：desktop 框选与抓屏（见截图）；后端 `controller/OcrController.java`（POST /api/ocr/recognize、GET /temp/{fileName}）+ `service/OcrService.java` + `service/ocr/AliyunOcrClient*`——**后端 OCR 实际链路是阿里云**；MinerU 只在 desktop 服务栈（mineru-service.js）与 PPTX 工具链出现，OCR 后端未直接对接 MinerU。
  **AI 读项目文件也走同一个 `OcrService`**：`read_file` / `read_document` / `extract_file_text`
  三个工具都按 `ai.context.ocr-extensions`（jpg/jpeg/png/gif/bmp/webp/pdf）判定，
  图片直接 OCR、PDF 先抽文字层抽不出（扫描件）才 OCR，走的都是
  `FileContentExtractorService.extractTextWithOcr`。
  **扣费点全仓只有一个**：`OcrService.recognizeGeneral`（平台代采档 → `PlatformGatewayClient.call("ocr","recognize")`，
  <b>按次</b>；PDF 每页一次）。所以「这份文件花没花钱」的唯一判据是它被调了几次——
  带文字层的 PDF 自 dev-board#800 起一次都不调（判据 `service/file/PdfTextLayer.isUsable`），
  测试里用 `verify(ocr, never()).recognizeGeneral(...)` 断言的就是这件事。
  **AI 路径同样受「扫描件识别」设置约束（dev-board#1901）**：上传前过 `service/ocr/OcrCloudConsent`，
  非「允许云端识别并计费」即跳过并说明，详见 `.claude/agents/ai-chat.md`「读取类工具的 OCR 路由」。
  页数上限 `ai.context.ocr-max-pdf-pages`（默认 20）**只约束 OCR 路径**，文字层整篇抽取不设限；
  触发时正文末尾会明写「仅识别前 N 页」。抽取结果按 fileId + 物理文件 mtime/size
  落库缓存（`project_file_text_cache`），同一份扫描件跨重启只识别一次。
  **识别文字按行给出（tutorial-series#155）**：阿里云 `content` 把整页拼成一行（空格分隔，0 个换行），
  两档的 `OcrResult.text` 一律由 `OcrResult.lines(raw, content)` 从 `raw.subImages[].blockInfo.blockDetails[]`
  逐行拼出（子图之间空一行），raw 无分块才退回 `content`；`raw` 原样保留。截图摘录、AI 读扫描件、
  右键导出同时受益。不改请求参数、不增调用次数。回归 `OcrLineBreaksTest`。
  阿里云把千分位写成全角「4，200，000」：凡读阿里云文字处（`lines`、`AliyunLayoutReader` 的段落与单元格、
  可搜索 PDF 文字层）一律过 `OcrResult.digitGroups`（逐行处再过 `commas`，见下），只改「数字，三位数字」里的逗号。回归 `OcrDigitGroupingTest`。
  **保留版式的 Word / 可搜索 PDF（tutorial-series#155 第二期）**：右键子菜单后两项，
  `FileOcrService.Output.LAYOUT_DOCX / SEARCHABLE_PDF` → `OcrExportService`。云端走同一扣费点
  `recognizeGeneral(base64, layout=true)`：两档同一白名单（`AliyunOcrClient.buildRequest` 与官网
  `buildOcrRequest`）只开 `OutputCoordinate=points`、`OutputStamp`、`AdvancedConfig.OutputTable/OutputParagraph`，
  仍是一页一次；不传 layout 时请求与旧版逐字节一致。**默认 RecognizeAllText 不返回任何坐标**，
  旧网关会忽略 layout，于是第 1 页识别后立即检查坐标、缺失即 `layout_unsupported` 停整批（只扣这一页）。
  版面重建 `AliyunLayoutReader`：阿里云自带的 paragraphInfo 在双栏页会把左右两栏同一行拼成一段，
  块顺序也是左右交错——阅读顺序只能按坐标自己做（找栏间空隙需≥3 对并排行；跨栏行/表格/单侧孤立行切带，
  带内先左栏后右栏）。
  **分段看本页自己的行距，不看外接框间隙**：扫描稍有歪斜，长行的外接框就变高、短行与它的间隙就变大，段尾「确认。」「元。」
  曾被当成新段并加粗成小标题。现在用每行左上角算行距，与本页「上一行写满且没收尾」的行对比较，明显更大才分段；
  上一行没写满时先估本行第一个词放不放得下。反过来，上文已收尾、本行是编号条目或短标签的，行距不变也要分开。
  改阈值必须同时跑 `AliyunLayoutParagraphTailTest`（三份真实返回 + 两档行距的反例：标题、「附件：」、落款、日期、列表末项、表格短格）。
  行距**按字号量**（小字附注有自己的行高与行距，不能拿正文的比）；上一行已说完（含右引号、「; and」）时，行首是
  「1.1」「(a)」「Article 1」这类编号就另起一段，留白超过一成行宽也另起一段。金额「1.2 万元」、引用「第三条明确…」
  「No.|1.2」不算编号。没有编号、段距又只多几个像素的单行条款仍会并在一起，坐标上分不出来。回归 `AliyunLayoutClauseSplitTest`。
  **标题与称呼**：行高 ≥1.4 倍正文，或居中、较短且 ≥1.2 倍（英文字母占的行高小）算标题；「致：」「To:」开头一律按正文，不加粗。
  **逗号**：`OcrResult.commas` 在千分位之外，只把整行没有中日韩文字的英文行里、前后都是半角字符的「，」换成半角；
  行尾的逗号看下一行。中文行的逗号不动。回归 `AliyunLayoutTitleAndCommaTest`。
  印章：剔除落在章内且与章识别文字吻合的块；章图只留红色像素（否则章下印刷字重影），
  锚定到它压着的段落（positionV relativeFrom=paragraph），重排后跟着签名走。`LayoutDocxWriter`
  **刻意不跑 `DocxStyleHelper.applyProfile`**（会重置纸张、给标题自动编号、重排表格）。本地档
  `MineruLayoutReader` 把 MinerU markdown（含 HTML 表格的 rowspan/colspan）映射到同一 `OcrLayout`。
  可搜索 PDF `SearchablePdfWriter`：渲染模式 3 隐形字、按行宽水平缩放、支持 0/90/180/270 旋转页。
  **字体雷**：PDFBox 写 ToUnicode 时取字形的第一个码位，STHeiti 等字体里「方人日月…」与康熙部首共用字形，
  抽出来变成 U+2F45 之类，搜「甲方」零命中；`SearchablePdfWriter.aliasedCharacters` 检出即拒绝生成。
  打包版自带 `cjk-kai.ttf` 无此问题。带文字层的 PDF：可搜索→`already_searchable` 不上传；版式 Word→本机
  pdf2docx（无组件退回文字版 Word）。**选路**：本机 MinerU 就绪且偏好非「云端」即走本地（不弹上传告知、不计费），
  本地失败返回 `local_failed`，前端以同一勾选式告知询问是否本批改用云端（请求带 `route:"cloud"`，仍需同意版本）。
  **右键路径要自己拉起本地服务（0.79.0 真机复测）**：后端只判组件已装就选本地，但工作台里只有
  AI 工具/组件面板会 `host.services.ensure`；宿主 mixin 在批处理开始前尽力 ensure `pptx-service` 与
  `mineru-service`（未装立即 disabled、不下载），否则每份都 `local_failed` 并劝用户改云端。拉起期间 `explorerOcr.starting` 为真，
  进度条写「正在启动识别组件」，此时可取消，取消后不再启动第二个服务。
  发布版 MinerU 会输出跨空行的 `<details><summary>seal</summary>…</details>`（章面 OCR 乱码），
  `MineruLayoutReader` 整块丢弃、保留章图；以标签开头的其它块只取文本（夹具 `mineru-packaged.md`）。
  识别结果按文件内容 SHA-256 缓存在 `storage.local.root-path/.ocr-cache`（`OcrResultCache`，300 条），
  两种导出只识别、只计费一次；无坐标的结果不入缓存。**结果跟着案卷删（dev-board#3063）**：每个用到它的案卷在
  `.ocr-cache/used-by/<案卷编号>/` 下有一个同名空文件；删案卷时 `ProjectCleanupService` 叫 `OcrExportService.forgetProject`，
  没有别的案卷在用的一起删，没删成每分钟再试。每天 `sweepRecognizedText` 再核一遍，删掉案卷已不在的，
  以及旧版本留下、认不出案卷、30 天没用过的。新增读写缓存的地方必须带案卷编号。回归：`AliyunLayoutReaderTest`（真实返回夹具
  `src/test/resources/ocr/`）、`LayoutDocxWriterTest`、`SearchablePdfWriterTest`、`MineruLayoutReaderTest`、
  `OcrExportServiceTest`、`FileOcrServiceExportTest`、`OcrLayoutRequestTest`、`OcrResultCacheTest`；
  前端 `npm run test:explorer-ocr`；pptx-service `backend/tests/unit/test_ocr_layout.py`。
  **改 OcrService 的失败语义要同时看 AI 这一侧**：
  那边把 `[System: ...]` 形态的失败翻译成 `Error:` 并把原因原样透给模型
  （Credits 不足 / OCR 未开通要如实报给用户，不能让模型自己推断）。契约与病灶见
  `.claude/agents/ai-chat.md` 的「读取类工具的 OCR 路由」。

**资源管理器右键「识别文字（OCR）」（tutorial-series#155，0.79）**：FileTree 对 PDF 与图片
（`utils/explorerOcr.js` 的 `OCR_EXTENSIONS`，**须与后端 `ai.context.ocr-extensions` 同表**：pdf/jpg/jpeg/png/gif/bmp/webp；
heic/tif 不在现有识别链路内）单选或多选右键，就地展开三项子菜单：复制文字 / 导出 TXT / 导出 Word。
混选里有一份不支持就整项不显示；回收站视图不显示。FileTree 只 `$emit('ocr-files', {action, items})`（整组一次），
其余全在宿主 mixin `pages/project-overview/explorerOcr.js`：
- **一份文件一个请求**：`POST /api/projects/{pid}/files/{fid}/ocr {jobId, output: text|txt|docx, name, consentVersion}`
  （`FileOcrController` → `service/ocr/FileOcrService`）；批量队列、进度卡（页面左下 `.explorer-ocr-progress`，可取消）、
  单份失败不影响其余、最后汇总都在前端（纯逻辑 `runOcrBatch`/`summarizeOcrBatch`）。
- **不新增出站请求或服务商**：图片直接走 `OcrService.recognizeGeneral`（仍是全仓唯一计费点）；扫描 PDF 走
  `PdfCloudOcrService.recognizePages`（逐页 150DPI 渲染 → 同一入口，**不设页数上限**、任一页失败整份失败不产残缺文件，纯白页不上传不计费）；
  带可用文字层的 PDF（`PdfTextLayer.isUsable`）直接返回，不上传、不计费、不问。
- **告知/计费确认沿用扫描件识别那一套**：`OcrRoutingService.preference` 为 cloud 直接走；ask 时接口回
  `status=consent_required` + 告知全文与 `VERSION`，前端用 `showDialog({checkLabel})`（勾选才能确认、不预勾选，与 ASR 告知同形）
  问**一次**，确认后本批后续文件带同一 `consentVersion`；拒绝则本批需上传的文件记为「未处理」，文字层 PDF 照常完成；
  local 一律不上传（回 `local_only`，本期资源管理器识别不接本地 MinerU）。偏好不在这里改，仍在「设置 → 账户与用量 → 扫描件识别」。
- **取消**：一批共用一个 `jobId`；`POST /files/ocr/cancel {jobId}` 按「用户+jobId」登记，`FileOcrService` 在每页上传前与落盘前复查，
  取消后不产迟到文件；已发出的那一页请求撤不回、可能已计费。未开始的文件前端直接跳过。
- **产物**：TXT 为 UTF-8，同目录 `<原名去扩展名>{fileTree.ocrOutputSuffix}.txt`（zh-CN「-识别文字」），重名由服务端 `ConflictPolicy.RENAME`
  加「 (n)」，汇总展示服务端实际名字；前端拟的名字不安全或扩展名不符时服务端回落默认名。Word 复用 `AiDocxExportService.exportMarkdownToDocx`
  （write_docx 同一渲染器与样式画像），正文经 `FileOcrService.toMarkdown`：全部 Markdown 字符转义、单换行转硬换行（`<w:br/>`）、空行分段——
  **文字为主，不还原版式**。只读成员可「复制文字」，导出要写权限；客户角色一律拒绝。
- **复制**走 `insertClipboardAndCopy(text, {saveToHistory:true})`（进剪贴板历史）；多份时按「【文件名】」分段。
- **并排校对**：导出 Word 后 `openOcrSideBySide` 开分屏，左原文件（PDF/图片预览）右 docx；原文件已在右侧时先 `moveTabTo` 到左侧，
  避免 `openFile` 去重把它在右侧重新激活。批量只并排第一份，其余在汇总里列出。
- 识别结果**不写** `project_file_text_cache`（缓存里可能躺着 AI 路径带「[System: …]」与 20 页截断的旧结果，也不读它）。
回归：后端 `FileOcrServiceTest`、`FileOcrControllerTest`、`PdfCloudOcrServiceTest`；前端 `npm run test:explorer-ocr`
（`explorerOcr.test.mjs` 纯逻辑 + `explorerOcrHost.test.mjs` 宿主 mixin 与 FileTree 接线）。未做真机：真实阿里云返回的换行粒度、长扫描件耗时与分屏观感。

### 扫描 PDF 转 Word 的依赖与数据去向（dev-board#1387）

本地路径按 `pptx-runtime` → `mineru-runtime` + `mineru-models` 准备，复用 `component_required` 停轮/装好后续跑。专用 `/api/pdf/ocr-markdown-local` 强制 local_only，旧资源包404不回退旧端点。Python一般解析默认本地、失败不暗转云；明确配置的其它云解析入口保留。

本地不可用或失败时，`OcrRoutingService` 按当前用户的明确偏好继续：默认ask；已保存cloud允许调用既有 `OcrService` 的阿里云/计费通道；local进入既有组件准备卡。没有同意时发 `ocr_route_required`（复用同一component等待终态，编排器显示选择方式而非误说下载）。用户点击 `/api/ocr/routing/choice` 后前端自动续原会话；服务端随机decision绑定用户、会话、项目、文件及文件指纹，30分钟有效，严格重检会话归属与文件权限。用户可只选本次或记住；设置「账户与用量→扫描件识别」可更改。provider默认值、密钥、AI跨境同意、模型工具参数都不算此选择。云失败重新展示重试/本地选择，不自动无限重试；逐页全部完成才生成Word，单页失败/空白结果不产残缺文件，重试可能重复消耗已识别页的费用。OCR产物明确为内容转换而非保真布局。

取消选择调用 `/api/ocr/routing/cancel` 撤回本任务 decision，保留到期前的取消记录，迟到 choice 不得重新授权；取消不修改用户此前记住的偏好。原 run 和已续跑 run 被取消后不能借保存的 cloud 偏好继续，新任务须重新选择。前端成功交接只清 UI，不误撤权；取消失败显示重试，并保留原账户/服务端请求范围。逐页渲染前、上传前和结果导出前重检取消及权限，最后一页请求期间取消也不生成迟到 Word；已发出的 HTTP 无法撤回，已识别页面可能已计费。纯白页不上传、不计费，但仍执行取消检查。

两张扫描识别卡（`OcrConsentCard`、`OcrRoutingCard`）先显示价格再放开收费按钮：价格在路上或查不到时收费按钮不能点（查不到给「重试」），「本机识别」「跳过」照常；已存的「总是允许」不出卡（dev-board#2827，状态机 `utils/priceNotice.js` `createCardPrice`）。

验证：`PdfOcrDependenciesTest`、`OcrRoutingServiceTest`、`PdfCloudOcrServiceTest`、`AgentOrchestratorEditorBootingAndComponentStopTest`；前端 `tests/optional-components/ocr-routing.test.mjs` 与真实ChatInterface/SSE浏览器 `tests/chat-presentation-ui/ocr-routing.mjs`。合成输入/传输替身不等于真实付费调用、模型推理或安装包更新。专用local端点自 pptx-runtime 1.0.2 起已发布（2026-11-05 核对镜像为 1.0.5）；`layout:true`（逐行 bbox 与图片，供可搜索 PDF 与印章图）需 1.0.6 起，旧包忽略该参数、只回 markdown。
