---
name: doc-insight
description: 文档「解析」与「依据」窗格领域。任务涉及实体抽取（企业/法规/案例/项目内文档）、外部库检索（企查查 REST+MCP、北大法宝 MCP、判决书通道）、文档内部一致性校验（数量前后矛盾、统一社会信用代码硬错）、doc_insight_* 三张表与 /api/projects/{pid}/insight 时，先读本文档再动代码。
---

# 文档解析 / 依据窗格 领域地图

## 表格审阅摄入与标准版本（dev-board#2575）

`service/ai/extraction/DocumentReadService` 的运行/预估/上传入口支持 EML（Jakarta Mail）、MSG（POI HSMF）和结构化 XLS/XLSX；新增解析器分别为 `EmailDocumentParser`、`StructuredExcelReader`。附件只列名称与解码后大小，不落盘、不递归解包；HTML 用 jsoup 提取纯文字。邮件 10 MiB、MIME 256 部件/12 层、正文 200 万字符；工作簿 8 MiB（BIFF 2 MiB）、OOXML 展开 16 MiB/2048 条目/10 万输入单元格，最多输出 2 万单元格并列出未读 sheet/range。`ProjectFileService.getFileBytes(id,maxBytes)` 对实际流计限，不能只信 fileSize。

Excel 输出保留 sheet/cell 与公式，公式值明确为工作簿保存的缓存，不执行不可信公式或外部链接。`RunText.cells` 记录真实字符区间；`QuoteVerifier` → `AnswerReconciler` → `QuoteRef` 保留 `cellAddress`/`formula`。图片走既有 OCR 同意检查，预估不识别；TIFF 已加入默认 OCR 扩展名。

Playbook 最多完整读取 200 万字符，超限拒绝，不将截断正文当完整标准。`PlaybookChunkService` 生成全段目录，按问题与禁止规则优先选入 3 万字符提示预算，并记录精确已读字符/段号；它是确定性检索，不保证未选段落被模型应用。文件字节 SHA-256 记入运行列规格与单元格 `playbookContentHash`，与兼容保留的 `promptHash` 组合成 `promptFingerprint`。结果读取核验当前内容版本，变化返回 `stale_playbook`；插件文件变化事件重新检查标准，失效确认进入待重跑。验证：`IngestionParsersTest`、`PlaybookChunkServiceTest`、`ExtractionRunServiceTest` 与插件 `model.test.mjs`。真实付费 OCR、真实模型应用与 GUI 跳转需另行验收，不以替身测试冒充。

职责边界：用户在编辑器点「解析」之后的<b>后端全链路</b>——通读文档 → 抽四类实体 → 逐个打外部库（DOC 那类打的是本项目文件树）→ 同时做文档内部一致性校验 → 落库供前端「依据」窗格轮询。
不含：编辑器侧的定位与一键替换（属 ai-doc-bridge），AI 对话里的 `qichacha_query` / `law_*` 工具（属 ai-chat，与本领域<b>共用下游、不共用代码</b>）。

dev-board#181（后端部分）+ #182 + #541（DOC 第四类实体）。

## 「不给 AI 看」的文件（dev-board#2801）
解析、对照卷宗、审阅表、抽取运行在把正文交给模型前都要过 `ProjectFileAccessService.aiRefusal`；抽取运行排队后还要再查一次（排队期间可能刚设上）。审阅表交给 AI 的快照去掉来自这类原件的行并告知行数，表本身对律师不变。契约见 `ref/ai-chat/ai-blocked-files.md`。

## 关键文件

### 本地写作词库与选区查询（dev-board#538）

`CompletionController` / `service/completion/CompletionService` 提供 `/api/projects/{pid}/completion`：GET 合并有界项目实体、项目/个人变量和学习记录；`/learn` 按 project/user 分域滚动收集，`/entries/{id}` 与 `/learned?scope=` 管理学习数据。`CompletionEntry` 的 scope_key + text 唯一，Project/User 行锁序列化计数与淘汰；全路径校验项目及个人归属。词库列表不加载历史检索大正文。**个人（user）范围跨事项共享，只收法规/条款与通用短语**（dev-board#1970）：前端 `crossMatterEntries` 与后端 `CompletionService.crossMatter` 同一口径，排除人名/机构/案号/分词单词，以及带数字、邮箱网址、身份与联系方式字段或与本段识别实体重叠的短语；这些仍进项目范围。无标注的人名仍可能留在短语里。升级前已写入个人范围的旧条目未清理。

词库生命周期同样按 scope_key 收口：`ProjectService.deleteProject` 在 Project 父行锁内只删 `p:<projectId>`；`AccountDeletionService.deleteAccount` 在官网账户传导成功后取得 User 父行锁，只删 `u:<userId>`。两把锁与学习相同，避免删除和异步学习交错留下孤儿；官网传导失败时不进入本地清理（aiworkdeck#791）。

自动补全资料卡（「查看已有资料」/「查询法规与条款」）的失败态与依据窗格共用 `retrievalHint`：`completionDetails` 把原因码带到卡片，客体页 `hintAction` 据它摆按钮（NOT_CONNECTED/UNAUTHORIZED →「去设置配置」、NO_CREDITS →「去充值」、NO_CREDENTIAL 只给文案），点下去发 `writing-request` 的`settings` 动作 → 宿主注入的 `openSettingsTab({nav:'account'})`（客体页不导航）。

选区右键（dev-board#1109）：`utils/selectionLookup.js` 对完整选区做本地确定性分类，不调用模型或检索。`zetaOfficeCompletion.js` 仅将识别出的 COMPANY/LAW/CASE 查询置于首层，其余折叠到「其他查询…」；未知/混合文字只有「查询资料…」展开入口。打开或展开菜单均不外查，仍传原始选区与原 token；规则归一化只用于菜单分类。已有资料入口照旧保留。企业简称、冷门案号与法规可能落入手动查询，不将规则分类当成实体核验。回归：`test:completion` 和真实 LOWA `test:writing-ui`。

只有用户选区菜单点击后的 POST `/lookup` 才调用 `DocInsightService.lookupSelection`，复用既有检索与计费上下文，不启动全文解析或 LLM 抽取。成功资料缓存到当前项目学习项，失败不覆盖已有资料；GET `/entries/{id}` 只读缓存。外部资料先预览，点击插入才写文档。候选类别 COMPANY/PERSON/LAW/ARTICLE/CASE/WORD/PHRASE；外查只接 COMPANY/LAW/CASE。

测试：`CompletionServiceTest`、`CompletionPersistenceTest`、`CompletionControllerTest` 与 `DocInsightServiceTest`（授权、并发、限额、失败缓存与显式检索边界）。

右键资料卡与插入正文（教程反馈 43–48/107–109，dev-board#1713）：`completionDetails(entity, {translate, locale})` 由宿主注入语言包——来源内部名经 `insightDetail.retrievalSourceLabel` 映射（`pkulaw` / `pkulaw-*` → `insight.source.pkulaw`，`qichacha` / `qichacha+mcp` → `insight.source.qichacha`；依据窗格浮窗、AI 回答法规卡同用这一张表），查询日期 `formatQueryDate` 只取年月日并按界面语言本地化（中文「2026年11月4日」）；来源/日期行、工商表题（`editor.writingAssist.companyTable`，作为 COMPANY variant 的 `text` 放在 `rows` 前）都是语言包词条。后端 `retrievalSource` 契约不变。模糊匹配的「仅替换为正确全称」variant 带 `mode:'replace-selection'`，客体只在选区令牌下展示，引擎同一撤销组先删选区再写入。客体页文案表由宿主 `writingAssistanceLabels(translate)` 生成、随 `writing-config.labels` 下发，客体只留英文兜底；结果卡沿用右键菜单坐标，插入按钮在 sticky 底栏 `.awd-wa-actions`。AI 回答里的法规卡：只有本轮实时流的工具事件（`useAgentStream` 给 tool 条目打的 `live:true`）保留「检索返回内容」，历史回灌的一律「来源待核验」。模型自己写的 ```legal-reference``` 卡默认「来源待核验」；同一轮实时流里有成功的法宝工具输出**同时含该卡 URL（origin+pathname）和逐字节选**（忽略空白）时，`corroborateReference` 把它升为「检索返回内容」，输出里没有的元数据（文号、发布机关等模型补的）从卡上去掉。地雷：法宝网关现在回纯文本，`referencesFromTools` 只认 JSON，纯文本输出不会自己出卡，靠这条互证。

**服务层 `backend/src/main/java/com/checkba/service/insight/`**
- `DocInsightService.java` — 管线主体。`startParse` / `latest` / `entityDetail` / `refreshEntity` 四个公有入口，其余全是私有管线。
- `DocInsightExtraction.java` — 纯函数：切块、提示词、宽容 JSON 解析、确定性正则预抽取、按 normKey 合并去重。
- `DocInsightChecks.java` — 纯函数：文档内部一致性判定（数量矛盾 + 统一社会信用代码校验位）。**四类 finding 的 detailJson 形状全部定义在这里**（引用两类由服务层构造，形状注释仍只此一份）。
- `LawArticleNumbers.java` — 纯函数：中文条号 → 阿拉伯数字（`第二十条`→`20`、`第二十条之一`→`20.1`，转不动返回 null）、引文剥掉引用字样取「内容线索」。
- `DocInsightViews.java` — REST 视图 record。
- `InsightProperties.java` — `insight.*` 配置。

**离线法律引用解析（对齐 Stella，`service/legal/cn/`，尚未接入管线）**
- `LawCitation`（条文引用 → 法名/版本/条/款/项/目，含列举）、`CaseNumber`（新式案号 → 年度/法院代字/层级/类型）、`LawAliases`（法律简称全称表）、`ChineseNumerals`（中文数字互转）。纯函数、零网络。
  要做法条/案号的识别与归一先用它们，别再写第三份正则；接入方案与外部数据源合规见 `docs/plans/stella-alignment/cn-legal-data.md`。

**实体与仓储**
- `model/entity/DocInsightRun|DocInsightEntity|DocInsightFinding.java`（表 `doc_insight_run` / `doc_insight_entity` / `doc_insight_finding`，索引写在 `@Table` 上，ddl-auto 自动建表）。
- `repository/DocInsight{Run,Entity,Finding}Repository.java`。

**控制器**
- `controller/DocInsightController.java` — `/api/projects/{projectId}/insight`。

**复用的既有件（不要另起一份）**
- `service/DocumentTextService.extractText(ProjectFile)` — 全文抽取唯一入口（PDF 走 PDFBox3、其余 Tika）。
  - 地雷：Tika 2.9 自带的 PDFParser 编译于 PDFBox 2，classpath 是 PDFBox 3。zip / 邮件里的 PDF 由 Tika 递归解析，所以 `Pdfbox3TikaPdfParser` 经 `META-INF/services/org.apache.tika.parser.Parser` 顶替它（dev-board#1976）。删掉这个注册，zip 里的 PDF 就会抛 NoSuchMethodError 打断 AI 对话（`DocumentTextServiceTest.zipContainingPdfIsReadWithoutPdfbox2Clash`）。
- `service/ai/ChatModelFactory.getAuxChatModel()` + `service/ai/AuxModelResolver.auxModelId()` — 辅助模型与记账口径。
- `service/QichachaService.queryEciInfoJson(searchKey)` — 企查查 REST（平台代采/自备 Key 双档在它内部分）。
- `service/legal/PkulawChannel.callTool(server, tool, args)` — **法宝检索的双档分发唯一出口**
  （平台档走官网网关、自备 Key 直连 MCP）。本领域四条法宝通道与 ai-chat 的 `LegalTools` 共用它。
  **别绕过它直接打 `McpClientService`**——见「已知地雷」第 1 条。
- `service/ai/mcp/McpClientService.callTool(server, tool, args)` — MCP 唯一入口（本领域只剩企查查模糊搜索走它）。
- `service/evidence/EvidenceChecks` — `usccValid` / `usccPattern()` / `compact` / `stripOrgSuffix`。
  **这四个是本次为复用而放开的**（`usccPattern()` 与 `stripOrgSuffix` 是新增、`compact` 由包私有改公有），
  代码形状与后缀表全仓只此一份，别抄第二份出去。

## 数据模型

`doc_insight_run`：id / project_id / doc_file_id / status(RUNNING|DONE|FAILED) / phase（可读进度短语，前端直接显示）/ error / model / started_at / finished_at。
索引 `(project_id, doc_file_id, started_at)`。

`doc_insight_entity`：id / run_id / project_id / doc_file_id / kind(COMPANY|LAW|CASE|DOC) / name（展示名）/ norm_key（归一键，去重与缓存都按它）/ mentions_json / retrieval_status / retrieval_source / retrieval_json(TEXT) / retrieval_note / retrieval_hint / fetched_at。
索引 `(run_id)` 与 `(project_id, kind, norm_key, fetched_at)`（后者是 7 天缓存命中查询）。

`doc_insight_finding`：id / run_id / project_id / doc_file_id / kind(COUNT_MISMATCH|USCC_INVALID|CITATION_NOT_FOUND|CITATION_MISMATCH) / severity(warn|error) / title / detail_json(TEXT) / created_at。

`doc_insight_entity.retrieval_json` 里除检索结果外还可能有两个**并列**字段（法宝升级件补的，与 `result` 无关、检索没命中时可能是仅有的内容）：
LAW 的 `authoritative`（权威条文原文）、CASE 的 `recognition`（案号识别结果）。

**`retrieval_status` 五态的语义分工（最容易写错的一处）**
| 值 | 含义 | 典型来源 |
|---|---|---|
| PENDING | 还没轮到它 | 实体刚落库（DOC 除外：它在落库时就判完了） |
| OK | 拿到结果 | 上游 200 |
| **NOT_FOUND** | **查完了，上游明确说没有**——一次成功的检索 | 企查查两条路都没查到、网关回「【有效请求】查询无结果」、法宝回空数组、**DOC 在项目文件树里没有对应文件** |
| **UNAVAILABLE** | **通道不可用**——不是「查无此项」 | 本机没凭证、法宝点数耗尽（401）、案例通道未配置、`GatewayException`（NOT_FOUND 那一类除外） |
| ERROR | 打了但失败（异常、形状不认得） | 企查查全称重打时抛的非网关异常 |

后三态**必须**写 `retrieval_note`（可读中文）。窗格里显示「法规检索本次不可用：账号点数耗尽」远好过一个空白格子。

**`retrieval_hint`：配置类失败的结构化原因码**（dev-board#458，length 32，可空，一路上到 REST 的 `retrievalHint`）。
UNAVAILABLE 里还有第二刀要切：**重试有用的**（上游故障、网关不可达）与**重试一百次也没用的**（配置状态）。
后者带原因码，前端据它把「下一步」摆成一个可点的按钮：

| hint | 来源 | 窗格给什么 |
|---|---|---|
| NOT_CONNECTED | `GatewayException.Kind.NOT_CONNECTED`（本机没连账户，打包态桌面端的常态） | 「去连接账户」→ `open-settings {nav:'account'}` |
| NO_CREDITS | `Kind.NO_CREDITS`（法宝与企查查两条路都会来） | 「去充值」→ 同一个设置页 |
| UNAUTHORIZED | `Kind.UNAUTHORIZED`（账户 Key 无效/被吊销）；**以及上游把 tools/call 当无凭据驳回**（法宝原话 401 + `900902 Missing Credentials`，dev-board#688 D3） | 「去连接账户」/ 自动补全资料卡里是「去设置配置」 |
| NO_CREDENTIAL | `McpProvider.NO_CREDENTIAL_PREFIX`（自建部署缺服务端 `PKULAW_TOKEN`） | **只给文案**「凭据需由部署管理员在服务端配置」，不给按钮 |
| null | 其余一切（含 SERVICE_DISABLED / UPSTREAM_FAILED / GATEWAY_UNREACHABLE / BAD_REQUEST，以及成功与 NOT_FOUND） | 照旧 note + 「重试」 |

带 hint 的四种，note **只写原因**：不加「本次不可用」前缀（那是等不来的等待），也不拼 `userHint()` 的散文
（「请先在设置中连接…」变成按钮，散文里再说一遍是噪音）。落点是 `DocInsightService.unavailableGateway`。
判定必须走这个码，**前端绝不许拿 `retrievalNote` 做中文子串匹配**——note 双语（LangText），英文版一上线子串判定整条失效。
NO_CREDENTIAL 不给按钮是刻意的：官方版没有法宝凭据输入框（BYOK 界面 #533 已撤），指一条不存在的路比不指更糟。

**上游原文一律只进日志**（dev-board#688 D3）：`callAndStore` 见到 `"Error"` 前缀就 `log.warn` 全文，
正文里既不许出现 JSON（401 那串里是凭据说明、500 那串里是调用栈），也不许出现上游错误码。
带凭据语义的（`900902` / `Missing Credentials` / `Invalid Credentials`）走 `credentialRejected` →
UNAUTHORIZED + 「未配置北大法宝账号」；其余走 `upstreamReason`，只留一句人话 + HTTP 状态码。
判定与文案在**依据窗格与自动补全资料卡之间是同一份**：卡片的失败态也只看 `retrievalHint`。

**NOT_FOUND 与 UNAVAILABLE 分开是硬要求**（dev-board#395）：用户的下一步完全不同——
前者是「文档里这家公司/这个条号可能写错了」，后者是「过一会儿再试 / 去查账」。
把「查无此企业」混进 UNAVAILABLE，窗格就会对着一家文中虚构的公司摆一句
「请稍后重试；若持续失败请联系 hi@aiworkdeck.com」。**NOT_FOUND 的 note 里绝不许出现客服/重试字样**。
摘要也据此分开数：「检索成功 N 个，未命中 M 个」——把未命中并进「检索成功 0 个」读起来就是「一次都没查成」。

## 管线阶段

```
startParse（同步）：写权限 → 文件校验 → 单飞闸 → 落 RUNNING 行 → 返回 runId
  ↓ executor（专用 2 线程池，整段包在 PlatformAiUserScope.run(userId, …) 里）
① 读取文档   DocumentTextService.extractText，超 insight.max-chars 截断并在 phase 里写明
② 确定性预抽取  案号正则 + 书名号法规正则 + 书名号文档正则（正则那条腿保证下限，永不漏不编）
③ 逐块 LLM 抽取  chunk-chars=10000 / overlap=500，每块一次 getSmallHelperModel().generate
                （#2910：百炼目录有 qwen3.8-flash 且没自选辅助模型时用它，否则同 getAuxChatModel；深入审校仍用 getAuxChatModel）
                引文里带原始制表符也能读，不因此丢整块
                单块失败只跳过这一块；每块记一笔 token_usage
④ 合并去重   按 (kind, normKey)，出处累加（上限 max-mentions），展示名取最长的
④' 文档匹配   resolveDocFiles：DOC 候选对项目文件树，命中的 normKey 改写成 `file:<id>` 后**再合并一次**
              （多处提到同一份文件 = 一条实体）；OK/NOT_FOUND 在 persistEntities 里就写死
⑤ 逐个检索   命中 7 天缓存则复制；否则打上游。**每个实体检索完立刻 save**。
              **DOC 在 retrieveOne 开头整段跳过**（既不打上游也不读缓存）
⑥ 法条引用校验 insight.citation-server 配了才跑（法宝 adjust_provisions）：逐个 LAW 实体
              （有条号 + 条号能转成阿拉伯数字，上限 30 个）→ 回填 authoritative +
              产出 CITATION_NOT_FOUND / CITATION_MISMATCH。**单条失败只跳过这一条**
⑦ 一致性校验  DocInsightChecks.run(claims, 全文) → 与⑥的发现一起落库
⑧ DONE + phase 摘要（N 实体 / M 检索成功 / K 处不一致）
任何顶层异常 → FAILED + 可读 error
```

**normKey 归一口径**
- COMPANY：去括号内容 → `EvidenceChecks.compact`（NFKC + 去空白 + 大写）→ 剥组织形式后缀。
- LAW：`compact(书名号内标题) + "#" + compact(条号)`。
- CASE：案号（全角括号转半角 + 去空白）；没案号时用标题。
- DOC：`DocInsightExtraction.normalizeDocTitle`——去书名号 → 去括号注记 → 去扩展名 →
  去序号前缀（`^[\d一二三四五六七八九十]+[-.、）)]`）→ `compact`。**正文标题与文件名两边用同一个函数**。
  命中项目文件后归一键**改写成 `file:<id>`**（这是与前端的契约：多处提到同一份文件只出一条实体）；
  没命中的保留标题键。**不要复用企业的 `stripOrgSuffix`**：文件名里的「合同」「协议」正是主干。

**检索路由**
法宝那三行（LAW / CASE / 引用校验）**一律经 `PkulawChannel`**：平台档下 op = 法宝工具名、
service = `pkulaw`，端点写死在官网网关；自备 Key 档才落到 `McpClientService`。
企查查模糊搜索是唯一还直连 MCP 的一条（网关目前没有对应 op，见「已知地雷」第 1 条）。

| kind | 通道 | 备注 |
|---|---|---|
| COMPANY | `QichachaService.queryEciInfoJson` → 查不到再 `qichacha-company` MCP 的 `get_company_by_query` 模糊搜索拿全称 → 用全称重打 REST | REST 只认工商全称，非全称回 Status 201 无结果；MCP 那把是**另一套凭证** |
| LAW | 有条号 → `pkulaw-semantic` / `get_article`；无条号 → `pkulaw-keyword` / `get_law_list` | |
| CASE | **先导步**：`insight.case-number-server` / `-tool`（yml 默认 `pkulaw-case-number` / `anhao_recognition`，参数 `text`）把案号标准化并给出法院/判决书标题/法宝链接 → 用**标题**去打 `insight.case-server` / `-tool` / `-arg`（yml 默认 `pkulaw-case-semantic` / `search_case` / `text`） | 识别只做加法：未配置 / 报错 / 空数组一律**静默走原路**（拿案号原文检索）。识别命中而全文检索失败 → 仍记 **OK**，`retrievalJson` 只有 `recognition`、note 写「仅返回案号识别结果」。换别家案例 MCP 只改配置；代码内缺省全为空。法宝另有关键词档 `pkulaw-case-keyword`（`get_case_list`）备用 |
| DOC | **不打任何外部库**：`ProjectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc` 取存活文件（**排除文件夹**），文件名同口径归一后 相等优先、其次两向包含；多个命中取相等、再取 `filePath` 最短的 | 抽取只走确定性正则（`DocInsightExtraction.DOC_TITLE`），**LLM 提示词一个字没动**。同一个书名号只能落一类：法规体裁先被 `LAW_TITLE` 吃掉（按匹配起点排重），剩下的才是 DOC |
| LAW 引用校验 | `insight.citation-server` / `-tool`（yml 默认 `pkulaw-citation-validator` / `adjust_provisions`） | 见「法条引用校验」一节。代码内缺省为空 = 整步跳过 |

## REST 契约（前端照这个接）

前缀 `/api/projects/{projectId}/insight`，鉴权走 `X-Session-Id`，未登录由 `GlobalExceptionHandler` 转 **HTTP 200 + `{"code":4010}`**，业务拒绝转 `{"code":1,"message":…}`。

**POST `/parse`** body `{"docFileId":10}` → `{"runId":7,"docFileId":10,"status":"RUNNING"}`（写权限）

**GET `/?docFileId=10`** →（读权限）
```json
{
  "run": {"id":7,"docFileId":10,"status":"DONE",
          "phase":"完成：实体 3 个，检索成功 1 个，发现 1 处",
          "error":null,"model":"qwen/qwen3.7-flash",
          "startedAt":"2026-08-27T10:00:00","finishedAt":"2026-08-27T10:02:00"},
  "entities": [
    {"id":31,"kind":"COMPANY","name":"京微资易科技有限公司","normKey":"京微资易科技",
     "retrievalStatus":"OK","retrievalSource":"qichacha+mcp","retrievalNote":null,"retrievalHint":null,
     "hasDetail":true,"fetchedAt":"2026-08-27T10:01:00",
     "mentions":[{"quote":"由京微资易科技持有","paragraph":null}],
     "detail":null}
  ],
  "findings": [
    {"id":41,"kind":"COUNT_MISMATCH","severity":"warn",
     "title":"标的公司 的「房产」前后不一致：58项 / 39项",
     "detail":{"subject":"标的","metric":"房产","unit":"项",
       "claims":[{"quote":"标的公司名下房产共 58 项","value":58,"unit":"项","numberText":"58","fixable":true},
                 {"quote":"附表二：房产明细共 39 项","value":39,"unit":"项","numberText":"39","fixable":true}]}}
  ]
}
```
`run` 为 **null** = 这份文档还没解析过（前端显示「点解析开始」，不是转圈也不是报错）。

**GET `/entities/{id}`** → 单个 `EntityView`，`detail` 为解析好的检索结果 JSON（读权限，跨项目 id 一律「条目不存在」）。
**POST `/entities/{id}/refresh`** → 同上，但绕过 7 天缓存重打上游（写权限）。

**列表瘦身、发现不瘦身**：`entities[].detail` 在列表里恒为 null（只给 `hasDetail`），一份文档几十个企业的工商全文有几百 KB，轮询接口不该每两秒搬一次；
`findings[].detail` **必须全量下发**——那里面是前端做定位与一键修改要用的数据，缺了整个 tab 就废了。

USCC_INVALID 的 detail 形状不同（没有 claims）：
```json
{"code":"91330100799655058C","quote":"…上下文…","reason":"统一社会信用代码校验位不符","fixable":false}
```

两类引用发现的 detail（都**没有** claims、**没有** numberText、`fixable` 恒 false）：
```json
{"kind":"CITATION_NOT_FOUND",
 "detail":{"lawTitle":"中华人民共和国民法典","citedArticle":"第九千九百九十九条","citedArabic":"9999",
           "quote":"…原文片段…","note":"可能条号有误或法规名不准，请人工核对","fixable":false}}
{"kind":"CITATION_MISMATCH",
 "detail":{"lawTitle":"中华人民共和国公司法","citedArticle":"第十五条",
           "citedText":"引用条目的权威原文（截 200 字，可能没有）","quote":"…原文片段…",
           "candidates":[{"title":"中华人民共和国公司法（2018 修正）","articleNumber":"16",
                          "snippet":"…（截 200 字）","url":"https://www.pkulaw.com/…"}],
           "note":"候选可能来自旧版法规（存在条文重编号），请人工核对现行版本","fixable":false}}
```

DOC 实体的 `detail`（命中项目文件时；`GET /entities/{id}` 才下发，列表里只有 `hasDetail:true`）：
```json
{"source":"project-file","fileId":21,"fileName":"房屋租赁合同.docx","filePath":"/p/1/房屋租赁合同.docx"}
```
前端据 `fileId` 直接打开那份文件。**没命中的落 NOT_FOUND**（note「项目中未找到该文件」、
`retrievalHint` 为 null、`retrievalJson` 为 null → `hasDetail:false`），窗格**不给「重试」**：
重试一百次还是同一句话，且这条本身就是尽调线索（文档提到但项目里缺这份），不是我们的故障。

实体 `detail` 里的两个升级件字段（`GET /entities/{id}` 才下发）：
```json
{"source":"pkulaw-semantic","result":{…},
 "authoritative":{"title":"中华人民共和国公司法（2023 修订）","original_text":"…（截 500 字）",
                  "url":"https://…","implement_date":"2024-07-01"}}
{"source":"pkulaw-case-number",
 "recognition":{"text":"（2021）京01民终1234号","caseFlag":"（2021）京01民终1234号",
                "court":"北京市第一中级人民法院","title":"甲与乙合同纠纷二审民事判决书",
                "url":"https://www.pkulaw.com/pfnl/…","gid":"…"}}
```

## 一致性校验与「一键修改」契约

前端一致性校验 tab 的两个动作：① 点条目 → 用 `quote` 在文档里做只读定位；② 点「修改建议」→ `quote.replace(numberText, 新数字)` 做机械替换。
因此 **`numberText` 必须是 `quote` 里的逐字子串，`quote` 必须是文档正文的逐字片段**。

`fixable` 的三个前置条件（后端校，缺一即 `fixable:false`）：
1. `numberText` 非空且是 `quote` 的逐字子串（模型把「1,000」改写成「1000」就会栽在这里）；
2. `quote` 能在抽取出的文档正文里逐字 `contains` 到（模型没做到「逐字摘抄」就会栽在这里）；
3. 同一条 finding 里各 claim 的**单位字面量一致**（「58 万元」与「39 元」机械替换会把量级换错）。

**不可修复时后端不下发 `numberText`**（JSON 里没有这个键），只给 `fixable:false` + `fixableReason`。
给一个对不上的串比不给更危险——前端 `replace` 会静默换错地方。条目本身**仍然展示**：用户要看到这个矛盾，只是不给按钮。

判定的保守口径（宁可漏报不误报）：
- 主体：`compact` 后全等、或再剥组织形式后缀全等，才算同一个主体。
- 单位：按**基准单位**分组（万元/亿元/元 → 元；项 → 项；缺省自成一组）。基准单位不同不进同一组。
- 同组里出现 ≥2 个**归一后不同**的数值才报。1,000 万元 与 10,000,000 元 归一后相等，不报。
- 统一社会信用代码只报**自身校验位不符**（陈述的硬错）。「文档里的码与企查查返回的不一致」不在这里报——那属于外部检索结果。

## 法条引用校验（法宝 `adjust_provisions`）

三种上游语义（2026-08-27 实测，**照此判定，别自行改判**）：
- `userlaw=[{title,article_number:"15"}]`（阿拉伯数字字符串）→ 返回该条权威条目 `[{title(含修订版), article_number, original_text, url, issue_date, implement_date}]`；
- 加 `answerlaw=[{title,text:<内容线索>}]` → 数组里除引用条目外还有**按内容定位到的候选**；
- 条号不存在（民法典第 9999 条）→ 返回**空数组**。

判定（保守，宁漏报不误报）：
| 上游返回 | 结果 |
|---|---|
| 空数组 | `CITATION_NOT_FOUND`（warn） |
| 有 `article_number` == 引用条号的条目 | 回填该实体 `retrievalJson.authoritative`，本身不算错 |
| 发了 answerlaw，引用条文原文与线索的两字组重合 **< 0.5**，且有候选重合 **≥ 0.6 且高出引用条文 0.25** | `CITATION_MISMATCH`（warn），只列这些候选（按重合度降序），上限 3 条 |
| 发了 answerlaw 但引用条文原文对得上线索，或候选都对不上 | **不报**（法宝按内容定位总会顺带相邻条文，P-2094：577 顺带 578，三条正确引用全被标存疑） |
| `"Error"` 前缀 / 抛错 / 形状不是数组 | **跳过该实体，不产生 finding**（校验不可用 ≠ 引用有错） |

- 条号先经 `LawArticleNumbers.toArabic` 转换，**转不动就跳过**（不猜条号去打上游）。
- 引文剥掉「《…》第…条」后剩余 ≥12 字才带 `answerlaw` + `prompt`。
- 正则那条腿的出处 = 引用所在的**那一句**（。！？；/换行为界，前后各最多 60 字），不是固定前后 30 字：固定窗会串进邻句的引用，线索一脏，按内容定位就定位到邻句的条文（P-2094）。
- 合并出处：一条包含另一条（忽略空白）算同一处，留更长的；只按全等去重时，正则整句 + 模型短片段 = 每条法条「2 处」。
- **候选条号绝不能拿来自动改写文档**：内容命中的可能是旧版法规的旧条号（2018 修正第十六条 = 2023 修订第十五条）。这就是两类引用发现恒 `fixable:false` 且不下发 `numberText` 的原因。
- 上限 30 条／轮。

## 配置

`application.yml`：
- `mcp.servers` 新增 `qichacha-company`（`https://agent.qcc.com/mcp/company/stream`，token `${QICHACHA_MCP_TOKEN:}`，在线覆盖键 `external.qichacha.mcpToken`，30s）。
- `insight.*`：`case-server`（yml 默认 `pkulaw-case-semantic`）/ `case-tool`（`search_case`）/ `case-arg`（`text`）/
  `case-number-server`（`pkulaw-case-number`）/ `case-number-tool`（`anhao_recognition`）/
  `citation-server`（`pkulaw-citation-validator`）/ `citation-tool`（`adjust_provisions`）/
  `chunk-chars` / `chunk-overlap` / `max-chars` / `cache-days` / `max-entities` / `max-mentions` / `stale-minutes`。
  后四项 server/tool 的**代码内缺省全为空**（= 那一步不做），真实缺省值只在 yml——照 `case-server` 的先例。

`application-prod.yml` 不重复定义 `mcp` 列表（抄一份必然漂移），只在 `external.qichacha` 下留了 `QICHACHA_MCP_TOKEN` 的部署清单注释。

## 已知地雷
- **法宝 2026-11 改名与回包换形（2026-11-11 实测）**：上游工具全部改名（get_article→get_law_article(law_title, article_number)、search_article→search_law_articles(query_text)、get_law_list→search_laws_by_keyword / search_law_articles_by_keyword、law_recognition→recognize_law_citations、search_case→search_cases、anhao_recognition→recognize_case_numbers、adjust_provisions→verify_law_citations(user_law[{law_title,…}], answer_law[…])），回包改成「可读文本 + `structuredContent`」，字段名也换了（law_title / article_content / document_no / implement_date…）。`McpResponseParser` 只拼 content 文本、丢 structuredContent，多条 content（search_article 10 条）会被拼成 `{…}{…}` 坏 JSON。对策：网关档由官网 adapters/pkulaw.ts 换名换参；依据窗格走 `PkulawChannel.callToolForData`，由 `legal/PkulawCompat.legacyFromRaw` 把 structuredContent 还原成本文件「数据模型」里的旧形状（下游解析、空结果判定、前端 insightDetail 都不用改）；「查无此条」上游当成功回（isError=false），换算成 article/content/text 全空 → NOT_FOUND。模型那条（LegalTools）仍吃可读文本。不走网关的两档（自备 Key、用户自建 MCP 连接）先按旧名打，上游回 Unknown tool / `tool_unavailable` 才按 `PkulawCompat.translate` 的现名重试——用户自连的端点 10-29 快照里仍是旧名。夹具：`backend/src/test/resources/pkulaw/2026-11/*.raw`（真实回包）。

1. **桌面端上法宝凭证不在用户机器上，必须走平台网关**（dev-board#395 的病灶）。
   `PKULAW_TOKEN` / 系统设置 `external.pkulaw.token` 只在开发机与自建部署上有；打包发出去的桌面端两个都是空的。
   直连 MCP 的后果是发一个 `Authorization: Bearer `（空 token）出去，换回
   `Error calling MCP server (401) 900902 Missing Credentials`——**看起来像上游故障，其实是这台机器根本没凭证**。
   所以：**本领域所有法宝调用一律经 `service/legal/PkulawChannel`**（平台档 → 官网
   `POST /api/gateway/pkulaw/{工具名}`；自备 Key 档 → `McpClientService`）。新接法宝通道照此办理，别再写 `mcpClientService.callTool`。
   兜底在传输层：`StreamableHttpMcpProvider` 见到空 token **一个字节都不发**，返回
   `McpProvider.NO_CREDENTIAL_PREFIX`（"Error: MCP server has no credential: <name>"），
   窗格据此写「本机未配置该检索通道的凭证」而不是「本次不可用」。
   **网关侧接受的 pkulaw op 是白名单**（官网仓 `1-1 aiworkdeckweb` 的 `lib/gateway/adapters/pkulaw.ts` 的 `OPS`）。
   已部署的四个：`search_article` / `get_article` / `get_law_list` / `law_recognition`——
   本领域的 LAW 检索（`get_article` / `get_law_list`）落在里面，开箱即用。
   **还没进白名单的三个**：`search_case`（`mcp-case-search-service`）、
   `anhao_recognition`（`case_number_recognition`）、`adjust_provisions`（`pku_citation_validator`）——
   官网加上那三行之前，平台档下这三步会拿到网关的 `BAD_REQUEST` 并落 UNAVAILABLE（不连坐其余实体）。
   加新法宝工具**必须同时改那张表**，客户端编不出 op 来。
   企查查模糊搜索（`get_company_by_query`）**网关没有对应 op，仍直连 MCP**：
   `QICHACHA_MCP_TOKEN` 缺省时它静默降级为「只认工商全称」——不报错，只是简称查不到（打包态的常态）。
   法宝 token 本身（`backend/.env` 的 `PKULAW_TOKEN`，控制台 mcp.pkulaw.com）2026-08-27 已续，
   **全部 10 个 server 当天逐一 `tools/call` 实测有真数据**，完整清单与工具面见 application.yml mcp.servers 注释与 EXTERNAL_SERVICES.md 法宝行。
   管线当前用其中六个：semantic / keyword / case-semantic / case-number / citation-validator / qichacha。
   仍未接的：`pkulaw-doc-link` 能为整段文本加法宝超链接；`pkulaw-fatiao` 的 `get_law_item_content` 是按数字条号取法条的另一条路。接入时按 InsightProperties 的配置化先例来。
   **「点数耗尽」不是桌面端的失败模式**：若在开发机/自建部署上见 `tools/call` 401「checking remaining points」才是点数问题，
   是账务不是回归——LAW/CASE 一律 UNAVAILABLE + note 带上游原话，先查点数不要改代码。
2. **`PlatformAiUserScope` 不跟随线程池**。管线跑在自己的池里，`startParse` 提交时必须
   `PlatformAiUserScope.run(userId, …)` 包住**整段**（不只是模型调用那一行）；`refreshEntity` 在控制器线程上跑，同样要包。
   漏了的表现是云多租户下抛「本次 AI 调用未携带用户身份」——一个与真实原因毫无关系的提示。
3. **提示词里有 `%`（「股权比例 51%」），绝不能用 `String.formatted()` 拼**：`%、` 会抛
   `UnknownFormatConversionException`，而调用方对单块失败是「跳过」——**整个 LLM 抽取会静默退化成只剩正则那条腿**，
   run 照样 DONE、只是企业实体一个都没有。本次开发实测踩过，现已改成字符串拼接并留了注释。
   同理任何新加的提示词模板都别用 `formatted`。
4. **工具/上游返回的失败判据是 `"Error"` 前缀**（`McpClientService.callTool` 找不到 server / 未启用 / 传输失败都返回该前缀的字符串而**不抛异常**）。
   新接通道时照 `callAndStore` 的判据走，别只判异常。
5. **`GatewayException` 不能被压成「查无此企业」，`Kind` 也不能压成一句散文**：它是平台代采网关的分类失败
   （余额不足 / 未开放 / 网关不可达），必须落 UNAVAILABLE。`QichachaService` 刻意没把它裹进自己的 `catch(Exception)`，本领域也别裹。
   写法唯一出口是 `unavailableGateway(row, ge, prefix)`（dev-board#458）：
   **配置类三档**（NOT_CONNECTED / NO_CREDITS / UNAUTHORIZED）→ 写 `retrieval_hint`、note 只留原因，
   **不带**「本次不可用」前缀、**不拼** `userHint()`；**其余档**才照旧带前缀 + `userHint()` 的「稍后重试」。
   别再写 `unavailable(row, prefix + join(ge.getMessage(), ge.userHint()))` ——`Kind` 一丢，窗格就只能对着一个
   恒定状态摆「重试」，用户点一百次还是同一句话（#458 的病灶）。
6. **崩溃会留下僵尸 RUNNING**。`reapOrReject` 按 `insight.stale-minutes`（30 分钟）收尸，
   否则一次进程崩溃会让这份文档**永远**解析不了。改单飞逻辑时别把这段删了。
7. **测试断 RUNNING 中间态必须用 CountDownLatch 卡住后台 mock**（先落中间态再 submit 的服务，
   不卡住就是间歇红——#394 的教训）。`DocInsightServiceTest.中间态与单飞` 是现成的写法。
8. `Response.from(AiMessage.from(text))` **不带 tokenUsage**，记账断言会永远是空的。单测里用带 usage 的重载
   （`DocInsightServiceTest.modelReply`）。
9. **DOC 必须在 `retrieveOne` 开头整段返回**（dev-board#541）。它的「检索」是与项目文件树比对，
   在 `persistEntities` 里就判完了。漏了这条守卫有两个后果：① switch 的 `default` 分支把已判好的
   OK / NOT_FOUND 覆盖成 `UNAVAILABLE`「未知实体类型」——一句彻头彻尾的假故障；
   ② `copyFromCache` 会拿 7 天前的 OK 盖掉「这份文件现在已经不在项目里了」。
   `refreshEntity` 走的是同一个方法，所以「重新检索」对 DOC 天然是空操作。
   `DocInsightServiceTest` 里删掉那一行会直接红三条（2026-09-09 对拍过）。
10. 本轮**不加 AI 工具**：UI 直连 REST，`AgentOrchestrator` / `ToolRegistry` / `RealToolBeans` 一行没动。
   将来要给模型开一个 `doc_insight` 工具，记得同步 `RealToolBeans.instantiateAll()`（ai-chat 领域的既有地雷）。

## 前端（dev-board#182）

### 关键文件

- `frontend/src/components/InsightPane.vue` + 同目录外置样式 `insight-pane.scss` —— 「依据」窗格本体，两个 tab（外部检索 / 一致性校验）。
- `frontend/src/utils/insightMatch.js` —— 纯函数：`cursorWindow` / `matchEntityAt`（光标邻域命中实体）、`buildFixedQuote` / `fixSuggestions` / `fixBlockReason` / `findingLocateQuote`（一键修改的替换串）。**不许 import Vue/uni/i18n**（`node --test` 直接导入，且客体页 `editor-main.js` 也 import 它取 `CURSOR_RADIUS`）。
- `frontend/src/utils/insightDetail.js` —— 纯函数：把 COMPANY/LAW/CASE 三种 `detail` 整形成可渲染的行，外加 `authoritative`（权威条文原文）/ `caseRecognition`（案号识别行）/ `citationDetail`（两类引用发现）。上游形状是别人家的，一律「认得的列出来、认不得的落原文兜底」。
- `frontend/src/components/InsightHoverCard.vue` / `InsightEntityDetailPane.vue` / `InsightEntityBody.vue` —— 实体浮窗、实体详情标签页，以及**两者共用的一份正文渲染**（dev-board#541）。字段整形全部来自 `insightDetail.js`，不许再抄一份解析。
- `frontend/src/utils/insightPopup.js` —— 纯函数：`guestPointToHost`（客体页 clientX/clientY + 画布 rect → 宿主页面坐标）、`hoverCardPosition`（贴点击点、靠边翻转、绝不出屏）。同 `insightMatch.js` 的口径：不许 import Vue/uni/i18n。
- `frontend/src/pages/project-overview/insightEntityTab.js` —— 方法组：`insightEntityTabId` + `openInsightEntityTab` + `openInsightDocFile`（外置是为了能拿假 this 单测「强制开分屏」与「单例」两条）。
- `frontend/src/config/panelRegistry.js` —— `insight` 一条（`defaultDock:'right'`、`allowedDocks:['left','right']`，**不给 bottom**：底栏放不下判决书全文）。
- `frontend/src/services/api.js` —— `parseDocInsight` / `getDocInsight` / `getDocInsightEntity` / `refreshDocInsightEntity`。
- 宿主接线在 `frontend/src/pages/project-overview/project-overview.vue`（右栏 `rightPaneKey==='insight'` / 左栏 `leftPaneKey==='insight'` 两条显式分支 + `isInsightDoc` / `getInsightExecutor` / `onOpenInsight` / `onInsightEntities` / `setInsightIndex` / `insightSubscribedFor` / `prefetchInsightIndex` / `onEditorCursorContext` / `openInsightHoverCard` / `closeInsightHoverCard`；浮窗在**根节点**渲染，实体详情标签在左右两条 `v-else-if` 链里各一份）。
- 入口（教程反馈 49，dev-board#1713 核实）：**工作台右栏 dock 的「依据」标签**（`panelRegistry` 的 `insight`，宿主 `openPanelInItsDock('insight')`），面板内「全文在线核验（可能产生费用）」按钮显式 POST `/parse`。编辑器工具栏早已没有「解析」按钮；残留的 `open-insight` 事件链（`inlineReviewHost` 的 `open-insight` 动作、`LibreOfficeEditor.onToggleInsight`、工作台三处 `@open-insight` 与 `onOpenInsight`）与孤儿词条 `editor.toolbar.insightPanel/insightShort` 已删除。
- 自动 AI 审校与登录（D1，2026-11-24）：`inlineReviewHost` 停笔后自动排的那一轮以 `run(true, { auto: true })` 调 `review(pid, body, { auto })`；`LibreOfficeEditor` 据此给 `reviewDocInsight` 传 `accountPrompt:false`，未登录（4011 / `accountRequired`）时**不弹全局登录层**，改为 `autoBlocked = DEEP_SIGNED_OUT`（浮球与右栏写明「尚未登录」），本会话不再自动重试；用户手动「立即 AI 审校」仍会弹登录，成功一次即解除。任何后台/自动发起的平台 AI 请求都必须带 `accountPrompt:false`。回归：`frontend/tests/completion/inline-review-host.test.mjs` 的两条 D1 用例。

### 事件流

```
右栏「依据」标签 → 宿主 openPanelInItsDock('insight')（被拖去左栏就开左栏）→ 面板「全文在线核验」
                                     → POST /parse（只由面板按钮触发）
面板 GET / 轮询 2s（只在 RUNNING 时排下一发，beforeUnmount 必清）
面板 → @entities{docFileId,entities[]} → 宿主 _insightIndex（非响应式，同 _libreRefs 口径）

画布单击 / 光标移动 → 客体页 editor-main.js（**仅在订阅打开时**）get_cursor_context
   → lo-relay {type:'cursor-context', payload:{before,after,paragraph,
                meta:{metaKey,ctrlKey,clientX,clientY}}}      ← 点击那一路才有坐标
   → LibreOfficeEditor withHostPoint（画布 rect **每次现取**）→ meta 里补 {hostX,hostY}
   → $emit('cursor-context') → 宿主 onEditorCursorContext（先用 _insightIndex 匹配一遍）
   → 窗格开着且绑着这份文档：:cursor-context prop → 面板 matchEntityAt
        · 普通点击/光标移动 = 被动高亮
        · Cmd/Ctrl 点击     = @open-hover{entity,x,y} → 宿主 openInsightHoverCard
   → 窗格没开：宿主只处理 Cmd/Ctrl 那一支，直接 openInsightHoverCard
浮窗「在新标签页打开」 → openInsightEntityTab → 右侧分屏 tabType 'insight-entity'
```

订阅开关是宿主 → 客体页的下行消息 `{__lo:'lo-relay', type:'insight-sub', enabled}`，
由 `LibreOfficeEditor` 的 `insightSubscribed` prop 驱动（`ready` 时补发一次）。
判据在宿主的 `insightSubscribedFor(file)`：**窗格开着且绑在它上面，或这份文档已经解析出实体**
（dev-board#541 把订阅与窗格显隐解耦——否则窗格一关，正文 Cmd 点击就没反应）。
索引由 `prefetchInsightIndex`（文档标签激活时拉一次 `GET /insight`，一份文档只拉一次、
失败不写缓存）与窗格的 `@entities` 共同填，唯一写入点是 `setInsightIndex`
（写非响应式的 `_insightIndex` + 响应式计数镜像 `insightEntityCounts`，模板要用后者）。
**没解析过的文档仍然一次 `get_cursor_context` 都不打**——「零开销」那条口径对它们没变。

### 实体浮窗与实体标签页（dev-board#541）

- 正文里 **Cmd（mac）/ Ctrl 点击**命中实体 → 贴着点击处弹 `InsightHoverCard`：类型徽标 + 名称 +
  检索状态/来源/note + 核心字段摘要 + 底部「在新标签页打开」。遮罩点击或 **Esc** 关闭。
- **浮窗挂在页面根节点**（不在面板里）：编辑器画布是独立合成层的 `<webview>`，
  浮层只有在根级 + 高 z-index（同 `FileTree` 右键菜单的 9999/10000）才压得住。
  桌面端还要进 `desktopOverlayActive`——另一侧开着浏览器标签时 BrowserView 是原生层，会盖住 DOM。
- **拿不到坐标就不弹**：`guestPointToHost` 在 rect 缺失 / 客体页没带 clientX/clientY 时返回 null，
  `openInsightHoverCard` 据此直接 return。弹到屏幕角落比不弹更糟——用户会以为自己点错了地方。
- 「在新标签页打开」→ `openInsightEntityTab`：**未分屏先开分屏**、`focusedPane='right'`、
  单例 id `insight-entity_<kind>_<id>`（跨两侧查重，已开的只激活不重建）。
  落右侧是硬要求：开在左边会把用户正在读的那份文档顶掉。
  `tabType 'insight-entity'` 必须在 `pages/project-overview/fileKind.js` 的 `NON_FILE_TAB_TYPES` 里。
- 浮窗与标签页**共用 `InsightEntityBody`** 一份渲染（浮窗档 `compact`：截长正文、不列其余候选、不铺原始 JSON）。
  同步给宿主的实体索引是**瘦身**的（名字 + 几个短标量），**出处 `mentions` 不进索引**——
  标签页要出处时自己打一次 `GET /entities/{id}`（EntityView 里就有）。
- **DOC 实体的展示与「打开文件」**（#541）：`KIND_ORDER` 第四位（漏了它 `entityGroups` 会把 DOC 兜底归进公司组），
  分组标题/徽标 i18n 在 `insight.kind.DOC` / `insight.entityKind.DOC`。命中项目文件时列文件名 + 路径 +
  「打开文件」，一路 `open-doc-file{fileId,fileName}` 上抛到宿主 `openInsightDocFile`：
  **未分屏先开分屏、落右侧**再走既有 `openFile`（已在任一侧开着的只激活、不动分屏；
  文件对象从 `$refs.fileTree.allFiles` 反查，查不到给一句 `insight.docMissing` 的 toast）。
  浮窗对 DOC 的底部主按钮就是「打开文件」（**不给「在新标签页打开」**——实体详情标签对它没有意义，
  打开文件本身就落在右侧分屏），没命中时底栏整条不出。字段整形走 `insightDetail.js` 的 `projectFile`。
  **DOC 一律不给「重试」**（`showRetry` 对 `kind==='DOC'` 恒 false）：它的检索是与静态文件树比对，
  后端 refresh 对 DOC 是空操作；未命中的说明沿用后端的 `retrievalNote`「项目中未找到该文件」。
  宿主的三处 `@open-doc-file`（InsightPane 两处挂载点 / InsightHoverCard / InsightEntityDetailPane 左右两处）
  漏一处 `check:emits` 直接红。
- 面板里的 Cmd/Ctrl 点击**不再展开面板内详情**：用户的视线在正文上，把他引到侧栏去找刚点的那一条是多余的一步。

### 定位与一键修改的口径（硬约束）

- **定位一律 `find_navigate`**，绝不用 `find_text_locations`：后者每个匹配插一个 `__ai_anchor_*` 书签、会随 docx 落盘（doc-editor.md 明令禁止）。空 quote 一条命令都不发（不拿标题去全文查找）。
- **一键修改必须恰好唯一命中**：先 `find_navigate` 数一遍（`total===1`），再 `find_replace {replaceAll:true}` 并复核 `replaced===1`。非唯一 / 未命中 / 引擎报 `replaced≠1` 一律**一个字都不改**，走面板内联提示（`.ip-notice`）——**不用 `uni.showToast`**，编辑器场景 toast 被 webview 遮挡 = 静默失败（dev-board#133 的定性）。
- 替换串由 `buildFixedQuote` 生成，`quote` 里 `numberText` 出现不止一次即拒绝（`ambiguous`）——换第一处还是第二处没有依据。
- 改动经 `find_replace` 落成一条修订（`nativeTrackedReplaceAll` 会掐掉公共前后缀，只对差异中段留 redline），随后编辑器的 modify 监听器自动保存。处置后前端把该条 finding 标「已修改」（灰显 + 「可用 Cmd+Z 撤销」），提示重新解析可刷新结论。

### 其它口径

- 窗格绑「当前活跃的 **writer** 文档」（`isInsightDoc`：`useLibreEditor` 且扩展名在 Writer 子集里；表格/演示/PDF 不进）。分屏时跟 `focusedPane`，点哪一侧的工具栏就把焦点挪到哪一侧。
- **（历史口径，入口已改为「依据」标签）已经解析过的文档不重跑**（一次解析 = 一次 LLM + 一串外部库调用），只把面板开出来；`status==='FAILED'` 那次不算结论，照样重跑。面板里的「重新解析」是用户明示的，force 重跑。
- `parseRequest` **必须带 fileId**：面板是 v-if 挂载的，点完解析才挂出来（watch 看不到变化，所以 mounted 也认一次）；不带 fileId 会让「在 A 文档点过解析、随后切到 B 开面板」把 B 也解析掉。
- 列表瘦身的另一半在前端：`detail` 展开时才 `GET /entities/{id}` 并缓存在组件里；`hasDetail:false` 的一次都不打。
- NOT_FOUND / UNAVAILABLE / ERROR 的 `retrievalNote` **必须显示**（`.ip-note`）。旁边那个动作分两支（dev-board#458）：
  带 `retrievalHint` 的**不给「重试」**，给引导按钮（`noteAction` → `open-settings {nav:'account'}`，NO_CREDENTIAL 只出一行 `.ip-note-h` 文案）；
  没有 hint 的才给「重试」（`showRetry` = `canParse && !retrievalHint`，`POST /entities/{id}/refresh`，要写权限）。
  面板自己不 `uni.navigateTo`：设置由宿主 `openSettingsTab` 就地开中栏标签（与 `@open-url` 同一条口径），
  **两处挂载点（左栏 / 右 dock）都要绑 `@open-settings`**（`@open-hover` 同理），漏一处 `check:emits` 直接红。
  NOT_FOUND 用**中性灰**（`.ip-dot.st-NOT_FOUND` / `.ip-note.st-NOT_FOUND`），不用告警色：
  文档里写了一家不存在的公司，是文档的问题，不是我们的故障。
- 两类引用发现（CITATION_*）在一致性 tab 里只列不改：`fixSuggestions` 看的是 `detail.claims`，引用 detail 没有这一段，天然落不到「修改建议」那一支；点条目仍按 `detail.quote` 定位。CITATION_MISMATCH 的「引用条文」是折叠段（`citedOpen`）。
- 法宝外链（权威条文 / 案号识别 / 引用候选）走 `@open-url` → 宿主 `openBrowserTab`（与 MarketDetailPane 同一条既有事件），**面板自己不 `window.open`**：桌面端要走内置浏览器面板。
- 视觉：浅色 + `--awd-panel-*` 密度令牌；**面板不自画标题**（左栏由外壳 `.sidebar-header` 出、右栏由 dock tab 出）。
- **已知视觉变化**：`insight` 默认停右栏，于是 AI 面板顶部从此恒有一条 dock tab 条（「AI 助手 | 依据」）。此前 `rightDockPanels` 常为空、那条 tab 条不渲染。

### 前端验证

```
cd frontend && npm run test:insight        # 115 条（纯函数 58 + 组件级 36 + 浮窗坐标 10 + 实体标签 11）
cd frontend && npm run test:panel-dock     # 注册表自洽 + 停靠回落
cd frontend && npm run check:emits && npm run check:nav && npm run check:locales
cd frontend && npm run build:h5 && npm run build:zetaoffice   # 改 editor-main.js 后必须重建 glue
```
`tests/insight/insightPane.test.mjs` 把 `InsightPane.vue` 的 `<script>` 抽出来跑（同
`tests/evidence/panelFilters.test.mjs` 的路子），锁的是三条真会花钱/改文档的不变式：
已解析不重跑、唯一命中才替换、卸载清定时器。给 `InsightPane.vue` **新加一个 import 时，
必须同步往那份测试的 `deps` 里加一条**——harness 是把 import 行剥掉、依赖当形参喂进去的，漏了就是 ReferenceError。
**改这三处前先确认对应用例会转红**
（2026-08-27 逐条做过还原病灶的对拍）。

## 验证

## 即时审校（dev-board#547）

`POST /api/projects/{projectId}/insight/review` 接收当前未保存的正文段落
`{docFileId, paragraphs:[{index,text,numbering?}], deep, truncated}`，返回
`{findings, summary, truncated, scope:"body", deep}`。段落 index 为 0 基；finding 带当前段落全文
`expectedParagraph` 和定位区间，宿主必须按同一编辑器 revision 接收结果，过期响应直接丢弃。

- 编号元数据（dev-board#1176）透传 `numbering:{available,label,listId,level,hasLabel}`，含义见 ai-doc-bridge。
  `summary.numberingKnownParagraphs/numberingUnknownParagraphs` 分别统计已读取/未知覆盖，不把失败当“无列表”。
  宿主规则缓存包含编号元数据，正文不变但标签/列表/层级变化也重查；模型去重仍只看实际发送的正文，单改编号不增加自动 AI 调用。
  自动标签不拼入 `text/expectedParagraph/quote`，重复前缀与自动/手写混用只报疑点供核对，不自动修改。
- `deep:false` 只运行 `ContractStructureAudit` 的字形、编号、交叉引用、待定内容、同段算术规则，
  以及 `DocInsightChecks.usccIssues`。不调模型、不查外部库、不写 insight run/entity/finding 表。
- `deep:true` 只能由有写权限的用户点击“深入审校”触发：辅助模型在一次分块调用中抽取 claims
  和有两条逐字引文支撑的主体/权利义务/条件/日期疑点、记 token 用量，再由
  `DocInsightChecks.countMismatches` 做确定性数量矛盾判定。同一文档单飞，仍不做工商、法规、案例或引用外查；
  坏 JSON 会令 `summary.deepComplete=false`，不得显示成“未发现问题”。
- **不完整时必须给出原因码，不许只说「可重试」**（dev-board D4，v0.44.1 真机）：
  `summary.deepReason` 是稳定契约，取值见 `DocInsightService.DEEP_REASON_*`（TIMEOUT / BUDGET /
  UNPARSEABLE / UPSTREAM / NETWORK / RATE_LIMITED / QUOTA / TOO_LONG / MODEL_UNAVAILABLE / REGION / FAILED），
  前端那张表在 `zetaOfficeInlineReview.js` 的 `deepReasons`，**改码名要同步两边**；未知码只显示基础那句，
  绝不把码本身露给用户。分类复用 `LlmErrorClassifier`（状态码优先于文本匹配），只把「超时」从 TRANSIENT 里单列。
  `summary.deepRetried` 说明服务端是否已自动重试过——限流/额度这类不重试的分类必须是 false，
  否则界面会谎称「已重试过」。
- **可重试类在服务端自动重试一次，整轮上限 1 次**（`DEEP_MAX_RETRIES`）：只收超时、瞬时 5xx、
  本机暂时连不上与「输出不可解析」；限流（窗口按分钟计）、额度、地域、超窗、配置错一律不重试。
  为了让「超时」这一类真的能重试，第一次尝试只拿 `剩余预算 - DEEP_RETRY_RESERVE_NANOS`(35 秒)——
  不留的话一个挂死的调用吃光 105 秒总预算、一条发现都不返回（正是 D4 现场：首轮 0 条、二轮 4 条）。
  **105 秒总预算不能抬**：前端那条 HTTP 只等 120 秒，抬了就从「部分结果」变成「整条请求失败」。
  **长文档靠并发而不是抬预算**（dev-board#1903）：300 页合同切 19 块、每块 15–20 秒，逐块顺序在 105 秒里只跑得完前 5 块
  （真机日志 `chunk=6/19 DEEP_BUDGET`）。现在首块单独先跑（探账户/配置/冷启动，首块不可重试地失败就一次都不多发），
  其余块按 `insight.deep-concurrency`（默认 6，设 1 = 逐块顺序）分发到每轮自建、用完即关的线程池；`DeepRun` 同步、
  重试名额用 `tryRetry()` 原子领取；任一块要求停（不可重试的传输失败、预算耗尽）后不再开始新块，在途块收尾保留结果；
  账户/配置错在工作线程里接住后原样抛给调用方；claims/issues 按块序合并。工作线程用 `PlatformAiUserScope.wrap`
  重放计费身份与本轮标记；提示语言（可能来自请求作用域）在分发前取一次传进去。三个时间常量合成 `DeepBudget`，
  测试按比例缩小后用真实时间验证（`deepReviewOfALongContract*`）。顺序契约的旧用例显式设并发 1。
  两道闸（PR#1892 审查）：辅助模型解析到本机 Ollama 通道时单轮不并发（`auxModelIsLocal()`，本机一次只跑一个请求，排队的会在预算内超时）；
  全服务器共用一个公平 `Semaphore`（`insight.deep-max-concurrent-calls`，默认 12），每次模型调用在剩余预算内 `tryAcquire`，等不到按 `DEEP_BUDGET` 停。
  分发线程被中断或工作线程抛 Error 时 `run.fail(DEEP_FAILED)`——没审完的块绝不报 `deepComplete=true`。
  重试是第二次真实的收费调用（客户端超时不代表远端没算），所以上限只有 1 次；本地不重复记账，
  `recordUsage` 只在拿到响应时才记。
- scope 仅为 Writer 正文；表格、页眉页脚等当前拿不到可靠段落的内容，继续由保存文件后的专门核验覆盖。
- 即时 finding 只陈述机械事实；重复或已过期的模型 quote 不下发定位结果，也不得自动改文档。
- guest 以可拖动、可收起悬浮窗承载结果；收起态与展开态共用位置，分类 tab 固定在滚动列表上方。正文变化后旧结果只显示“等待重新检查”，不得继续定位或采用；补全候选出现只隐藏行旁提示，不改变用户选择的面板展开态。

```
cd backend && mvn test -Dtest='DocInsight*,LawArticle*'   # 70 条
cd backend && mvn test -Dtest='*Mcp*Test'                 # 含 StreamableHttpMcpProviderCredentialTest（空凭证不发请求）
cd backend && mvn clean test                      # 全量（跨类常量内联，验证阶段一律 clean）
```
- `DocInsightChecksTest`（19）：数字归一（千分位/万/亿）、同主体命中、不同主体与不同基准单位不误报、
  后缀剥离等价、USCC 校验位与去重、**fixable 三条降级分支**、空输入。
- `LawArticleNumbersTest`（7）：十/百/千组合与「零」、`之N`、已是阿拉伯数字（含全角）、
  **转不动一律 null**、引文剥引用字样取内容线索。
- `DocInsightServiceTest`（38）：RUNNING 中间态（CountDownLatch）、单飞、企查查降级链、网关失败落 UNAVAILABLE、
  **平台档法宝四条通道全部走网关且一次法宝 MCP 都不打 / 网关失败仍 UNAVAILABLE / 本机没凭证说「未配置」不说「本次不可用」/
  上游明确回空 = NOT_FOUND 且按「跑完了」计进摘要**、
  法宝不可用不连坐、案例通道从「未配置」到「配上就接入」、**案号识别命中改用标题检索 / 识别失败静默走原路 /
  识别命中但全文失败仍 OK**、**引用校验三种判定 + 通道未配置整步跳过 + 通道报错不报发现 + 上限 30**、
  7 天缓存与 refresh 绕过、列表瘦身/发现不瘦身、**配置类失败带结构化 `retrievalHint`（未连接账户 / 余额不足 / 本机没凭据）
  且 note 不说「本次不可用」，瞬时失败不带原因码**、
  读不出文字与辅助模型未配置 → FAILED、单块坏输出不炸整轮、鉴权与跨项目 IDOR、
  **DOC（#541）：书名号分流（法规仍归 LAW）/ 相等·去序号前缀·去括号注记三种命中且 detail 带 fileId /
  同名文件夹不算命中 → NOT_FOUND 且 note 不提重试 / 多处提到同一份文件合并成一条 /
  重新检索是空操作、不把状态覆盖成 UNAVAILABLE**。
- `DocInsightControllerTest`（6）：4010 信封、code=1、参数透传、响应形状、路由不互相吃。

## 长文有界降级（2026-09-15，dev-board#650）

显式深入审校的模型阶段总预算105秒（前端120秒），按剩余时间创建不缓存的辅助模型客户端；可重试类整轮自动重试一次（首次尝试为此预留35秒），限流/额度/地域/超窗不重试；传输/账户错误即停止后续块，保留已完成发现并`deepComplete=false`＋`deepReason`原因码。失败日志带`chunk=n/总数`、`chars`、`budgetMs`、`setupMs`（余额探测＋provision key＋DNS/TLS）、`callMs`、`status`、`model`，用于证实或排除首轮冷启动。正文异步解析累计失败块并在结果摘要说明遗漏风险。自动补全扫描最多10000段/200000字，仍有有限候选。边界、回归和实测分层见 `docs/dev-notes/document-resilience-audit.md`。

解析排队使用2工作线程+32等待容量；超载请求返回可见繁忙提示并清理RUNNING/inFlight，拒绝路径不启动AI。真实饱和恢复测试见`DocInsightServiceTest.saturatedParseQueueRejectsCleanlyAndRecovers`。

## 登录与充值闸（2026-09-30）

- `startParse` 投递异步任务前、`review(deep=true)` 调模型前调用 `ChatModelFactory.ensurePaidAccess(userId)`；账户错误保留结构化响应，不降级成“部分完成”。异步解析每个抽取块重新经模型工厂检查账户与余额；中途账户失败停止后续块及外部检索，不按普通坏输出跳过后继续收费。`deep=false` 仍纯本地，不要求账户或余额。
- `lookupSelection` 在参数与项目权限校验后、读取检索凭证前检查平台账户；非 DOC 的 `refreshEntity` 同样检查。显式查询遇到 NOT_CONNECTED / UNAUTHORIZED / NO_CREDITS 必须向 HTTP 层抛出，让前端显示登录或充值框，不能只落一条“未配置 Key”说明。批量解析的实体失败仍保留逐条结果。
- `ExternalProviderResolver` 在官方桌面运行时把付费服务固定到平台网关，防止历史 BYOK 或非法 LOCAL 档绕过账户；仅本地 ASR 保留 LOCAL。TTS、本地审校、DOC 项目内文件匹配不产生平台费用，不受此限制。

首次全文核验、单条刷新、编辑器右键「在线查询」（`writingAssistanceHost` 的 `tellPrice`）前先告知法规检索 / 企业信息的单价（`utils/priceNoticeGate.js`，dev-board#2827），用户可取消；
价格取不到就直接继续。规则见 ref/licensing-billing/prices.md「应用里的价格与文案」。

## 法条选区查询与企查查模糊匹配提示（dev-board#1289/#1290，2026-10-15）

- **北大法宝返回形状与选区拆分（#1289）**：`get_article`/`search_article` 将条号与条文正文合并在 `article` 字段（无独立 `content` 字段），`get_law_list` 返回挂在大写 `Data` 键下；前端 `insightDetail.js` 与 `completionDetails.js` 兼容 `article`/`Data`/`Title`/`TimelinessDic` 字段解析。后端 `DocInsightService` 拒绝把 `{"title":null,"article":""}` 空壳对象判为 `OK`，在 `get_article` 返回空壳时继续回退 `search_article`；支持无书名号法条、条号附带款/项后缀归一化及结合上下文自动关联最近法规名。选中整句话查询时，`splitLawName` 先取句中第一处「《法规》第X条」走 `get_article`（此前整句被当法规名打 `get_law_list`，关键词库只回法规标题清单，卡片只有法规名，dev-board#1713）。
- **企查查模糊匹配与名称纠错提示（#1290）**：精确查询未命中时走企查查模糊检索（兼容自备 Key 与平台网关），择优匹配候选企业；当登记全称与原查询词不一致时，保留并透传模糊匹配提示（指明未精确命中原词、已模糊匹配至工商登记全称、提醒核对正文企业名称是否缺漏字），在选区查询资料卡与依据窗格顶部显著展示。


## 可确认审查标准与逐项结果（2026-10-17，dev-board#1331）

- 「依据」窗格增加「合同审查」页签（`ContractReviewPane.vue`），项目内编辑并保存标准，确认具体版本后才可运行。标准包括立场、法域和有稳定 ID 的规则；修改后版本递增、确认失效，保存和确认均校验版本，不能用旧确认覆盖新规则。
- REST 位于 `ContractReviewController` / `service/contractreview/`，前端 `services/contractReview.js` 复用统一认证请求。`/api/projects/{projectId}/contract-review/standards` 保存/读取；`/standards/{id}/confirm` 确认；`/runs` 运行及读取最近结果。仅项目内部可读成员能看，写成员能编辑/运行，文件仍检查 ACL；客户角色不能读内部审查资料。
- 运行前由现有 `prepareInsightDocument` 保存当前 DOCX，服务端读取完整文件，超过 60000 字符明确拒绝，不截断后声称已审全文。最多 20 条规则；辅助模型调用有付费闸、用户作用域、用量记录和 90 秒等待上限。当前为同步请求，失败不留 RUNNING 记录。
- `ContractReviewStandard` 和 `ContractReviewRun` 落库保存规则版本及确认时间、文档文本哈希和每规则的原文/理由/建议快照。未覆盖、输出截断、无效引文统一保留为 UNREVIEWED/PARTIAL；PASS 只表示模型判断符合该规则，不代表已经外部核实法源。建议仅展示，不自动修改原文。正文变化会使旧结果标记过期；定位仍通过既有只读 `find_navigate`，不新增书签或修改正文。
- 删除项目时 `ProjectService.PROJECT_SCOPED_ENTITIES` 同时清理两张审查表；完成运行落库前重查权限并锁项目父行，避免删项目后重建审查残留。
- 验证：后端 `ContractReviewServiceTest,ContractReviewOutputTest,ContractReviewPersistenceTest,ProjectDeleteCascadeTest`；前端 `tests/contract-review/*.test.mjs` 与 `tests/insight/insightPane.test.mjs`。测试桩通过不等于真实模型法律判断准确率或正式客户端已发布。

## 法律资料卡与阅读标签（dev-board#1611）

普通 JSON 围栏兼容（dev-board#1735）：仅在关联用户问题含条号、且问题与回答没有代码/JSON/示例意图时启用普通围栏兼容；缺失关联用户的历史片段保留代码。模型误用顶层 `json` 围栏时，仅完整且严格符合资料字段的 LAW/CASE/PENALTY 对象（或全有效数组）转成卡片；必须有标题、来源或安全 URL、摘要或节选。未知字段、嵌套对象、未闭合围栏及引用/嵌套代码示例保持原文。卡片仍为「来源待核验」，沿用实时法宝输出互证规则；复制、插入和历史回放共用解析，不再泄露资料 JSON。

`utils/legalReferences.js` 复用 insightDetail 的法条/裁判/案号字段整形，区分目录与真实返回的正文，不把合成元数据当正文。`writingAssistanceHost` 将快捷查询或已有资料的 REST 结果保留在宿主，以会话票据和索引回应客体；客体右上角阅读按钮只传票据，不提交任意资料对象。查询更新、失活、销毁均废止旧票据，原有内容插入与失效保护保留。新文案通过宿主翻译后传给客体。

宿主注入 `openLegalReferenceTab`，右侧分屏开 `legal-reference` 标签，不替换原编辑器；身份包含类别、正文、版本字段、来源、查询时间和提示。LAW/CASE/PENALTY 复用 `components/legal/LegalReferencePane.vue` 三种正式阅读样式，来源外链沿 `openBrowserTab`，只允许无凭据 HTTP(S)。REST 检索返回不等于法律适用性已核验；AI 整理与引用节选单列，模型不能授予自己“已核验”。

现有快捷查询入口只有 Writer：`LibreOfficeEditor.initWritingAssistance` 明确限制 `docKind==='writer'`。Calc/Impress 同宿主但无该菜单，PDF 独立预览路径，不因此新增这些格式的编辑能力。四格式的共享标签方法保留左侧文档并排打开资料，资料标签不进入活跃文档/AI文档上下文。

验证：`npm run test:completion`、`npm run test:insight`（含资料解析/标签回归）、`tests/legal-references/chat.mjs`（真实 ChatInterface/SSE 与标签方法，合成 HTTP/资料）、`tests/legal-reference-ui/run.mjs`（三类双主题、窄屏RTL/键盘/来源URL）。真实LOWA操作、四格式保存重开、正式Electron与真实供应商/模型另验。

## 依据入口随可见文档显示（dev-board#1686）

工作台 `documentAvailablePlugins` 仅在 `insightDocFileId` 存在时提供依据的 rail/dock 入口与面板实例；绑定仍按聚焦侧 Writer 优先，再取另一可见分屏 Writer。关闭最后一份可用文档、隐藏右分屏或收起对话画布后，依据回到 AI 助手（左停靠回文件树），聊天和编辑器保活不变。重新显示文档恢复入口而不自动抢焦点。PPT、Excel、PDF 沿原 `isInsightDoc` 能力限制，不新增解析支持。回归 `tests/project-home/document-evidence.test.mjs`。

## 对照卷宗核对（dev-board#1891，宣传片 E 场景）

AI 工具 `casefile_crosscheck(docFileId?)`（`service/ai/tools/CaseFileCrossCheckTools`，类目 evidence，`TOOL_KEYWORDS` 按「对照卷宗/和证据核对/cross-check the case file」等首轮精确放回）：把当前文书（缺省 `ToolContext.activeFileId`）与同项目其余可读文件逐份比对。与依据窗格**不共用管线**：不写 `doc_insight_*` 表、不调模型、不外查。

- 取文本一律走 `ProjectFileTextExtractor.extractText`（工具入口，图片/扫描件走 OCR）——落库缓存 `ProjectFileTextCacheService` 按 fileId+mtime/size 命中，**重跑不再识别、不再计费**。别换成 `EvidenceTextExtractor`（它的 OCR 不过缓存）。比的是**已保存**的文书正文，未保存改动看不到。上限 40 份、每份 20 万字符；音视频、超 50MB、读不出的进 `skippedFiles`。
- 纯函数 `service/insight/CaseFileCrossCheck`：抽日期（年月日 / 无年份「3月5日」/ 2026-03-15 / 20260315 / 中文数字年月日）、金额（阿拉伯含万/亿、¥/人民币、带两位小数的裸数、大写及中文小写）、主体（企业全称剥角色前缀、带角色标签的 2–3 字人名）、校验位正确的信用代码、带标签的账号。文书按句切、证据按行切（`--- 第 N 页 ---` 记页），≤1200 字的材料另加「全文」一段（单据一项一行）。
- 判定（宁漏报不误报）：① 文书句与证据段至少一个**锚点**逐值相等（金额 ≥100 元、账号、信用代码、主体、日期）；② 事件类型相交（`EVENTS`：pay/sign/deliver/debt/register/due，文书取要素所在分句、分句没有就整句，证据段没有就借整份材料）——两边任一无事件词就不比；③ 同类要素两边各剩**恰好一个**对不上的值才报；④ 文书值在任一关联证据段出现过即有据；不同证据给出不同候选值即不报。缺年份日期只比月日。
- 回执：每处冲突两边逐字引文 + 文件/fileId + 位置 + 锚点；日期、阿拉伯金额、账号、信用代码、主体给 `suggestedRevision{find,replace}`（按文书原写法），大写金额与中文数字日期不给。`instructions` 要求模型不增删冲突、修订一律经 `doc_find_text` → `doc_replace_at_anchor`（修订模式）提出、不替律师接受。
- 测试：`CaseFileCrossCheckTest`（3月5日 vs 3月15日恰好一处、相等不报、大写、签订≠转账、歧义不报、他处有据、单据整份段、页码定位）、`CaseFileCrossCheckToolsTest`（回执形状、OCR 缓存命中只识别一次、缺省活动文档、无权限不读）。
- 未做：依据窗格 UI 入口；真实模型是否稳定选用本工具、真实 OCR 版面下的召回，均未实测。
