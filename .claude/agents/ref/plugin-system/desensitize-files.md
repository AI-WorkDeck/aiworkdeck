# plugin-system / 脱敏：文件、预览、复敏与面板

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 现有插件清单（节选）

**脱敏**：前端 `frontend/src/components/DesensitizePane.vue`；后端 `controller/SensitiveController.java`（/api/sensitive：GET /options、POST /desensitize）+ `service/SensitiveService.java`（PDF 走 PDFBox PDFTextStripper 定位坐标涂黑，Word 走 XWPFDocument 段落级文本遮蔽）+ OcrService 辅助。**skill 型门控（2026-08-19）**：`backend/skills/desensitize/`（`enabled_by_default:false`，广场启停），`leftSidebarPlugins.js` 的 `desensitize` 条目带 `requiresSkill: 'desensitize'`——照搬诉讼可视化那套模式，装了才在左栏出现。**这个 skill 背后没有 AI 编排注入的能力**（无 `allowed_tools`，因此也不写 `tool_policy` = passthrough，命中它不裁剪本轮工具集——dev-board#799 之前这里会把 `doc_*` 全部裁掉，用户说「把这份合同脱敏后再帮我改第三条」时模型只能回「我无法修改文档」）：命中触发词「脱敏」时 prompt.md 只引导模型把用户指向面板手动操作，不假装能在对话里完成脱敏；面板本身仍是直连 `/api/sensitive` 的老路径，和 AI 编排无关。`languages` 只给 `zh-CN`——`DesensitizePane.vue` 本身已 i18n 化，但策略勾选项文案来自 `SensitiveType` 枚举（label/description 只有中文，`SensitiveController` 直接拼 `"label (example)"` 无语言分支），面板核心内容英文版下会露出中文，等 `SensitiveType` 补英文文案（需要改 `.java`）再解禁双语。

侧栏顺序为选择文件→选择功能（解释脱敏/复敏）→补充敏感词→自动识别信息类型→替换方式→预览/生成。一般切换功能保持用户已选文件；只有“复敏这份结果”显式选择上次生成副本及其加密映射。预览、保存与密码保护继续生效。回归：`SensitiveChineseNameRecognitionTest`、`SensitiveAddressRecognitionTest`、`frontend/tests/desensitize/*`。

**同类规则与文档边界（2026-10-27，dev-board#1547–#1551）**：明确人物字段补第三人、申请执行人、被执行人、曾用名及有限角色括注；明确姓名字段中的 2–4 字含空格候选按完整原文区间替换，复敏保留空格，不能回退成只替换半个姓名。名单上下文在后续字段处结束，避免把“单位”“曾用名”标签误当姓名。地址接受全角门牌数字，并在手机、身份证号码、编号当事人、出生日期等后续字段前截断。手机号支持全角及 3-4-4 空格/短横线分组，原始写法保存在复敏映射中。

`SensitiveDocx` 的 run 拼接不能跨 `w:br`/`w:cr`/`w:tab`；分隔节点保留在原 XML 中，预览和生成按相同片段处理。PDF 预览和黑框生成共用带行/词分隔符的坐标文本，禁止直接拼接整页文字；仅对已启用且未排除的完整手机号保留已有的跨行数字兼容。新增回归 `SensitiveDocumentSeparatorsTest`、`SensitivePhoneVariantsTest`，并扩展姓名和地址测试。PDF 字体可能把“一、文”等汉字提取为等形部首（#1552）；引擎仅对姓名/地址建立长度不变的部首规范化匹配视图，原始区间、自定义词、保留词与复敏原值不变。以上只覆盖明确结构，不能承诺任意跨行地址或无上下文姓名全部识别；PPT/Excel 自 #1897 起支持（见下）。PDF 黑框纵向范围须包含字体下降部及有限抗锯齿余量（#1553），只从基线向上用 height 会残留笔画；回归同时检查实际渲染像素覆盖和跨行框高。

**项目内自动复敏（2026-10-29，dev-board#1609；接续#1562/#1563/#1565）**：脱敏插件1.0.5移除手选恢复材料入口；用户只选择脱敏正文并输入密码。生成时保存加密材料与正文，并在正文 `ProjectFile.sensitiveRecoveryFileId` 持久关联（不暴露到普通JSON）；按ID匹配不依赖正文改名，旧文件兼容同目录精确路径查找。关联目标仍须同项目、未删除并独立通过读取权限。`POST /api/sensitive/restore` 未传恢复材料时自动解析，旧客户端显式传入仍兼容。

生成文件注册必须核对物理存储：处理临时目录与项目存储不同时显式保存字节，不能只登记或生成空模板；本机单文件的 `loose/` 路径不得用于新输出，新副本写入项目受管存储。保存/关联失败逐项尝试清理本次新文件。复敏界面保留自动加载代次守卫和同次快捷恢复，加载错误可重试；真正缺少材料时明确无法还原，并提供“选择原件重新脱敏”，清除当前编号正文避免误用。密码仅要求非空，AES-GCM/PBKDF2不变。新代码不保证找回旧版从未保存的材料。PPT/Excel不支持，PDF仍不可逆；本轮不改变编辑器内核。源码及插件产物的验证不等同正式客户端已升级。

加密 `.awd-recovery` 虽然是 ASCII 文本，也不得作为 AI 材料读取。`FileContextLoader` 的普通对话与 Agent 文件夹路径跳过它，既不列入材料目录也不占文件配额；单文件上下文、`ProjectFileTextExtractor`（含缓存前与裸字节参考）、`DocumentTextService` 全文索引抽取、`FileTools.read_file` 均按不区分大小写的扩展名拒绝。项目恢复材料 API 不经这些 AI 抽取器，仍可凭密码复敏。`ProjectFileTextExtractorTest` 用真实 Tika 验证密文原本可被当文本读出，再验证各入口拒绝；`FileContextLoaderTest` 验证材料在前且预算仅一份时仍读取后续正文。此边界不承诺对人为改成其他扩展名的文件做内容识别。

**多轮共用映射表 + Excel/PPT（2026-12-01，dev-board#1897，引擎 2.5.0 / 插件 1.1.0；**minHostVersion 由 0.93.0 发版提交升级**——PR 内保持当前宿主 0.92.0：app-e2e 与营销截图 CI 以 `desktop/package.json` 版本当宿主，写高了内置插件直接失效、左栏入口消失；宿主 broker 的 `mapping/saveMapping` 只在 0.93.0+ 存在）**：编号（TOKEN）方式每一轮共用**项目映射表**——一个加密项目文件（信封前缀 `AWD-MAPPING-1:`，与 `AWD-RECOVERY-1:` 同一 AES-GCM/PBKDF2，AAD 不同，扩展名仍是 `.awd-recovery`，所以所有 AI 读取入口照旧跳过），只认服务端登记的 `ProjectFile.sensitiveMapping` 标记（`ProjectFileService.markSensitiveMapping`，最早的那个；内容前缀只作二次核对——伪造同前缀的文件不算，CEO review #1880 item 7），不靠文件名；首次按编号生成或在面板「映射表」里新建时创建在当前文件所在目录，名「脱敏映射表（勿删）」。模型 `service/sensitive/SensitiveMapping`：固定 scope（每项目一个 12 位 hex）+ 递增 `next` + 条目 `{token, value, type, variants[{token,value}], legacy[{token,value}]}`。**每个编号只还原成它替换的那段原文**（原文一经编号不可改、不可删）；`SensitiveTextEngine` 带映射时同一原文复用编号、新实体追加；映射里的原文在**所有方式**（编号/星号/PDF 黑框/预览）都强制遮蔽，但非编号轮次和预览需要映射表密码（只读解密，不写回），没给密码时响应加一条“未套用”警告——加密的映射没有密码读不出来，Agent 路径（无密码）因此不套用。**地雷**：① 映射必须在登记输出**之前**落盘（`SensitiveController` 每项目一把锁），否则失败重试会把同一编号发给不同原文；② 映射表只有操作接口：`add`（加词）、`merge`（被并项的每种写法得到保留项编号的变体 `[[公司名称1-2_…]]` 供以后各轮使用，旧编号进 `legacy` 仍还原成各自原文——合并只影响以后，不改写已交付版本）、`newPassword`（需旧密码）、`reset`（忘记密码：取消标记，下一轮新建；不需要密码，需写权限）；③ 每份副本仍写 v1 单文件恢复包（老客户端可复敏），映射首次建立时把同密码能解开的旧恢复包并入（`importKit`），密码不同的跳过并计数。复敏 = 单文件恢复包 ∪ 项目映射（映射的编辑优先），所以对方改回、没有恢复包的版本也能还原；`recovery` 响应多 `projectMapping` 布尔。映射列表/编辑只走面板（`POST /api/sensitive/mapping`、`/mapping/save`，宿主 broker 操作 `mapping`/`saveMapping`，**只允许 pluginId=desensitize**，读需 file_read、存需 file_write），**不进 `HostServiceRegistry`、不做声明式工具**——原文永不给模型。
`SensitiveDocx` 改名 `SensitiveOoxml`（DOCX 规则不变），加 XLSX（共享字符串、内联串、无公式纯数字单元格——被替换后转内联文本、公式文字结果缓存、页眉页脚、旧批注与线程批注、表格列名（与表头同步替换，防 Excel 修复）、文本框、图表文字与字符串缓存、替代文字）与 PPTX（幻灯片/版式/母版/备注、新旧批注、表格、SmartArt、图表、替代文字），两者的 `embeddings/*.xlsx|docx|pptx`（如图表数据表）递归处理一层。复敏时 DOCX 按修订类（ins/del/moveFrom/moveTo）切片段，编号在对方的修订标记里就原样还原在里面；**脱敏不切**（切了会漏掉跨修订的实体）。复敏结果 `unresolved`（≤100 行）**在复敏之前的文本上计算**，残片只按「[[+已知标签+编号+_scope+]]」形状匹配，绝不向前吞正文（中文无空格，旧实现会把已还原的原文带进报告，CEO review #1880 item 1）：`split`（已知编号被修订/编辑拆开）、`damaged`（本项目 scope 的编号被改）、`unknown`。不处理：工作表名、定义名称、公式本身、数据透视缓存、数据验证列表、超链接地址、批注作者、文档属性、图片与非 Office 嵌入对象（warnings 写明）。解压预算整份文件共享（含嵌套，`SensitiveOoxml.maxUnpackedBytes` 128 MB），嵌入 Office 对象超过 16 个直接拒绝。公式单元格的缓存值一律删除并在 workbook.xml 设 `fullCalcOnLoad="1"`（=A1 的缓存会复制敏感值）。数字单元格整值匹配（「500」不切 15000），`1.38E10`/`500.0` 先规范成整数；复敏时「整格是一个编号、还原后是纯数字」的内联串转回数字（Excel 本身把文本存共享字符串，内联串基本是我们转的）。**更正（CEO re-review #1880）**：不再靠「内联串」猜——数字单元格被替换时编号带数字来源标记 `[[手机号3#_scope]]`（纯文本，对方用 Excel 另存、甚至挪进共享字符串都保留），读取时剥掉标记，复敏后只有这些单元格（内联或共享字符串引用的单元格）转回数字，原本是文本的照旧是文本。读包改用 commons-compress `ZipFile`（中央目录，不信本地头尺寸）：POI SXSSF 流式写的 xlsx（本地头 size=0）不再抛 `ZipException`，损坏/不支持的压缩给本地化错误。**Agent 路径（无映射密码）**：映射表词条只存在加密映射里、不另存明文；控制器回 `mappingTermsNotApplied`，`HostServiceRegistry` 换成 `userNotice: sensitive_mapping_not_applied` + 人话 `mappingNotice`，`ToolRegistry.executeDeclared` 只认白名单 kind（`USER_NOTICE_KINDS`）写进 `ToolResult.userNotice`，编排器 `dispatchTool` 发 `context_notice`，聊天里显示 `chat.contextNoticeSensitiveMappingNotApplied`。Office/WPS 加载项不暴露脱敏（只有账户行脱敏手机号），跨格式联查不适用。回归：`SensitiveMultiRoundTest`（多轮编号、映射编辑、旧恢复包并入、对方修订/批注/拆 run/改坏编号）、`SensitiveSpreadsheetSlidesTest`（xlsx/pptx/嵌入工作簿往返）、`frontend/tests/desensitize/mapping.test.mjs`。
**跨修订边界的词（dev-board#1939，2026-12-04）**：脱敏识别仍按整段（跨边界的词照样识别），但替换时 `SensitiveOoxml.transform(edits, engine::partReplacement)` 把一处命中按修订元素切开，每段在自己的 w:ins/w:del 里各换一个编号（MASK 各自遮蔽），计数仍算一处。此前整串编号落进第一个 run、待处理插入被清空＝静默接受。回归 `DocxRevisionRoundTripTest`。
**PDF 可复敏（#1897 后续，引擎 2.6.0 / 插件 1.2.0）**：PDF 的默认仍是不可逆黑框（面板每次选 PDF 都回到黑框，`pdfMode` 与 Word 的 `mode` 分开存）；选「转为 DOCX（可复敏）」= 请求 `mode:TOKEN`，`SensitiveService.pdfToDocx` 用同一 `pdfPages`（同样拒绝扫描页/旋转/特殊坐标）把文字层按行写成仅含文字的 DOCX（每页首段分页），再走 DOCX + 项目映射那条路，输出 `.docx`，未脱敏的中间 DOCX 只写系统临时目录（`awd-pdf-text-*`，POSIX 下仅本人可读，finally 删除），绝不进项目目录（文件监听/同步看得见、进程被杀会残留）；脱敏后的输出才放回源文件旁。转换前先卡 500 页 / 200 万字（`maxPdfDocxPages/maxPdfDocxChars`），超限给 PDF 专用提示。回归含 Type3 字体造的中文 PDF 夹具（`uniXXXX` 字形名，CI 不需要中文字体）。版式、字体、图片、表格框线、批注不保留（warnings 第一条说明）。`restoreFile` 对 `.pdf` 一律拒绝并提示去选那份 DOCX。回归 `SensitivePdfDocxTest`（拉丁字体夹具，不依赖系统中文字体）、`frontend/tests/desensitize/pdf-docx.test.mjs`、浏览器用例 PDF 模式步骤。

**脱敏编辑流程（2026-09-10，dev-board#557/#558）**：生成后 `open-file` 打开副本，左栏保留面板；结果区「复敏这份结果」选择本次副本并复用内存中的加密映射，密码须重新输入，跨次使用可导入 `.awd-recovery`。切文档标签不自动改变面板处理目标，需「导入当前」明确选择。`prepareFile` 由工作台注入 `sensitiveWorkflow.saveSensitiveInput`，预览/生成/复敏前等待目标编辑器保存，错误或未就绪阻止处理；生成前刚保存了修改则要求重新预览。普通 AI 对话可能附带历史/项目上下文，面板提示其不是隔离会话，不自动触发 AI，也不把恢复密码/映射交给 AI。前端测试用 `node --test frontend/tests/desensitize/*.test.mjs`。


## 验证（节选）

**脱敏/复敏更新（2026-09-10，dev-board#552/#553/#554）**：`SensitiveType` + `service/sensitive/SensitiveTextEngine` 使用本地字段/后缀/号码规则与用户词表；`SensitiveDocx` 以 XML 段落遍历 Word 全部文字节点并保留未命中 run 的格式；PDF 继续不可逆黑框。`SensitiveController` 新增 `POST /preview`、`POST /restore`，`/desensitize` 带 mode 时回 `{file,recoveryKit,counts,warnings}`，未带 mode 的旧调用保留返回 ProjectFile。TOKEN 模式推荐，MASK 为旧星号模式。`SensitiveRecoveryKit` 仅在请求内存中生成/解密映射，密码派生 AES-GCM；加密 `.awd-recovery` 由面板另行下载，不注册进项目。三条端点都鉴权，写操作还需写权限。所有操作不调用 AI/OCR/embedding，skill prompt 明确禁止先把原文读给模型。限制与回归见 `docs/DESENSITIZATION_REVIEW_2026-09-10.md`；`mvn test -Dtest=Sensitive*Test` + `node --test frontend/tests/desensitize/pane.test.mjs`。原介绍中“Word 走 XWPF 段落遮蔽 + OcrService 辅助”已由上述离线 XML 路径替代。


**历史发布整合（2026-09-10，dev-board#585；姓名口径已由 #599 更新）**：脱敏引擎 2.0.0 最终随完整桌面端 0.39.0 交付。当时沿用 #531 的姓名手填整词（每行一个，支持英文公司名里的空格/逗号），旧 customWords JSON 字段由 JsonAlias 兼容。SkillController 对内置 desensitize 返回实际 SensitiveService.VERSION/DESCRIPTION，防止只读 Resources/skills/1.0.0 将补丁引擎误报为旧版；用户自装插件不覆盖。详情页检查更新走工作台 updates 设置标签，不能用重装 skill 文本冒充引擎升级。

## 脱敏面板 v0.44.1 真机三修（引擎 2.2.0）（节选）

**C3 复敏映射另存为**：文件名由面板给（`kitFileName()`：`<原文件名去扩展名>-复敏-<时间戳>.awd-recovery`，
取的是**原件名**不是生成出来的中性副本名）；默认目录由桌面主进程给
（`desktop/main/recovery-download.js` → `~/Documents/AI WorkDeck 复敏文件/`，
英文界面 `AI WorkDeck Recovery`，不存在就建）。`will-download` 只对 `.awd-recovery` 换
`defaultPath`，其它下载沿用系统默认目录；建目录失败退回裸文件名，不中断下载。
**地雷**：`.awd-recovery` 扩展名是主进程分目录的唯一判据，改文件名模板时别动扩展名。

**B6「浏览」不许静默**：面板没有文件树，`request-file-select` 事件把选择器交给工作台打开。
现在多了**第二个参数 = 同步回执**：`handleDesensitizeSelectFile(callback, ack)` 打开选择器后必须
`ack()`，面板收不到回执就显示 `panels.deBrowseUnavailable`。同时工作台根节点多了
`modal-overlay-open` 类（`modalOverlayOpen` 计算属性：文件选择器/邀请/导出/比对/截图保存/图片预览），
CSS 在弹窗期间把 `.pane-content` 里的 `iframe`/`webview` 置 `visibility: hidden`——
`<webview>` 是独立合成层，HTML 浮层压在它上面的行为不可靠（LibreOfficeEditor.vue 里有同一条说明），
弹窗整个落在文档画布后面就表现为「点了没反应」。**必须用 visibility，不能用 display:none**
（会冻住 LOWA 的 Emscripten/Qt 事件循环，dev-board#539，与 `.libre-standby` 同一套写法）。
`modalOverlayOpen` 刻意不含 `resizing` 与 `showOcrOverlay`（拖拽和 OCR 取词都要看得见画布）。
注意：B6 的真机根因未能在无头环境复现——整条 emit→回执→对话框挂载链路经真渲染用例验证是通的，
所以本轮修的是「没有失败出口」与「浮层压不住原生合成层」这两处，真机复测仍需确认。

验证：`mvn test -Dtest='Sensitive*Test'`（204 项，含新增 `SensitiveCredentialRulesTest`）；
`npm run test:desensitize`（41 项，含新增 `tests/desensitize/credential-rules.test.mjs`）；
`cd desktop && node --test tests/recovery-download.test.js`（7 项，已进 desktop `npm test` 清单）。

## 会议与侧栏面板体验（2026-10-27，#1534/#1535/#1537）（节选）

**文件脱敏 2.4.0 / 插件 1.0.7（dev-board#1713）**：插件名统一「文件脱敏」（manifest、l10n 与 `config.sidebar.desensitize` 对齐）。
姓名候选以 `PERSON_ACTION` 动作动词开头（支付、申请…）时拒绝；自定义词**完全**落在更长的自动实体内且该实体不与其它自定义词部分重叠时，长实体优先（部分重叠仍是自定义词优先）。
预览多回 `suspectItems`（疑似号码原值+类型，去重、最多 100 条，只在本机），面板逐条给「仍然遮蔽」= 写进补充敏感词后重新预览，校验位闸门不放开。
副本名 = 原显示名经同一引擎处理 +「（已脱敏）」（复敏用同一映射还原 +「（已复敏）」），`SensitiveService.Result.name` 给建议名，`SensitiveController.rename` 按同目录（含回收站、磁盘、`.awd-recovery`）加「 (n)」；统计只算正文。
DesensitizePane 与诉讼可视化「安装 / 重试」控件补 role/tabindex/aria-disabled 与 Enter/Space。回归 `Sensitive*Test`、`frontend/tests/desensitize/*`、`tests/litigation-visual/packUpdate.test.mjs`。
