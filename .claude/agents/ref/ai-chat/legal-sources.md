# ai-chat / 法源、案例、企业数据与期限计算

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 法律资料卡与案例检索（2026-10-29，dev-board#1611）

- `LegalTools.case_search(query)` 通过既有 `PkulawChannel` 调用 `pkulaw-case-semantic/search_case`（参数 `text`），平台与自备渠道继续由原通道分流，未接入处罚专用接口。`case_search` 属 `legal` 类目，案例/判例/判决书及英文 case law/judgment 触发披露；法宝不可用时与法规工具共同隐藏。
- 中英基底提示约定聊天正文的 `legal-reference` JSON 围栏（单个对象或数组）：`kind: LAW|CASE|PENALTY`、`title`，可选 `documentNumber/authority/date/effectiveDate/validity/source/url/summary/excerpt`。`summary` 是 AI 整理、`excerpt` 是读取到的原文节选；模型卡固定待核对，忽略自报 verified，不因卡片展示额外要求付费查询，也不能把协议写进文档。`ContextAssemblerService.spliceToolGuidance` 按 OFFICE 能力删除卡片提示段（插件暂未支持此渲染），保留正常检索与案例工具说明。处罚与其他法域沿 `search_web/browse_url` 查公开来源。
- dev-board#1735：中英提示给出完整的 `legal-reference` 围栏字面示例，并明确不能用普通 `json` 标签；示例同样只表达待核对，不增加检索、来源或核验承诺。
- 五个法宝工具的 UI/历史显示上限采用现有结果型 16,000 字符，模型上下文仍保留原始结果。不解析截断 JSON 来伪造资料卡，不把检索成功或来源字段当作真实性、现行效力或适用性认证。前端原始工具输出继续展示截断提示。
- 回归：`LegalToolsValidationTest`、`ExternalServiceDualTierRoutingTest`、`ToolDisclosurePolicyTest`、`ContextAssemblerServiceTest`、`SystemPromptToolVisibilityContractTest`、`AgentOrchestratorQuestionStopTest`、`ToolDisplayNameCoverageTest`、`ToolChoiceSurfaceTest`。合成通道测试不代表供应商实查、模型遵循率或正式客户端验收。

## 期限计算工具（tool-system-v2 V7 D2）

`deadline_compute(startDate, kind?, amount?, unit?)`（`DeadlineTools`，read / NONE / 类目 `task`，MCP 可投影）：起算当日不计入，按月/年取对应日（无则月末），最后一日遇周末或法定节假日顺延到下一个工作日（调休上班日算工作日）。节假日表是随包资源 `backend/src/main/resources/legal/cn-holidays-YYYY.json`（2024–2027，来自国办年度放假通知；字段 `holidays[{name,from,to}]` + `workdays[{name,date}]`），**每年国办通知发布后（通常 11 月）补下一年文件**；没有表的年份只按周末顺延，回执的「待核实」里会明说。`kind` 预设（上诉期判决15日/裁定10日、答辩期15日、举证期限15日、再审6个月、诉讼时效3年）只是默认值，回执一律标待核实。零出站请求。单测 `DeadlineToolsTest`；回放 `cases-tool-disclosure.json` 的 `deadline-*`；真实模型句集 `scripts/eval/sentences/v7-deadline.json`。

**日历只放确定的日期（dev-board#1985，用户拍板「日历必须是确定日期，不许显示占位」）**：`task_create` 必填 `dateBasis`（USER / DOCUMENT / COMPUTED）与 `dateSource`；`task_update` 改日期时同样必填。`TaskTools.dateBasisError` 结构性校验：COMPUTED 的日期必须是本会话 `deadline_compute` 真算出过的（`ComputedDeadlines`，按服务端注入的 conversationId 记账，内存、最近 500 会话）；DOCUMENT 的摘录里必须写明该日期（`DateMentions` 认数字/中文数字/英文写法）；标题、备注、出处里有占位说法（占位、暂以…为、placeholder、TBD…）一律拒绝。错误文案让模型 `ask_user` 问起算事件日期或明说「没有加入日程」。`deadline_compute` 加了 `unit=WORKDAY`（合同常见「N 个工作日」）。插件 SDK 的 `calendar.create`（`HostServiceRegistry`）是插件代码路径，不在此闸内。回归 `TaskDateBasisGuardTest`。日期确定不等于用户要求记：没要求时先出「日程确认卡」（见上）。

- **法源不可用收口（gap P8，2026-11-11）**：`LawSourceDownPolicy`（挂 `RunGuard.lawSource`）。起因：法宝回 `[pkulaw_unavailable]` 后 deepseek 连续 8–10 轮 search_web/browse_url，一次编造民法典第1082条原文并声称「已全部核实」。
  - **明确条文首源（dev-board#1734）**：原生/XML 共用 `dispatchTool` 准入。当前用户消息完整匹配单个已知内地法规及条号的直接查询（复用 `LawCitation`/`LawAliases`，窄的询问前后缀）且 `get_law_article` 在本轮实际 `roundOffered` 内时，法条工具成功返回之前的 `search_web`/`browse_url` 不执行、不消耗替代查询额度，只回纠正提示；非法 JSON、缺参及权限错误不能解除准入。明确 `[pkulaw_unavailable]` 仍进入既有两次网页回退。工具未下发时保留原有行为；不恢复 ASK/Skill/账户限制的工具。准入还检查已装配的 USER 消息：历史明确「不用法宝 / 只查官网 / 无需检索」等来源限制保守否决硬首源，不猜测撤回；助手、工具与文档系统上下文不能提供授权。已有普通问答不取消首源要求。历史摘要或会话行数表明旧消息已缺失时不强制，避免把丢失约束当作允许；复用原有 count 与已载入消息，不额外读取历史全文。正式接纳插话后取消基于旧 `guard.userMessage` 的首源硬门槛，既有法源失败态及两次网页预算不重置。明确网页/不检索指令、引文/文档、境外法域、历史版本、多条或复杂任务不匹配，继续由模型及已有权限控制处理。新护栏不保证模型必定采纳提示，也不自动发起付费请求。回归：`LegalArticleFirstReplayEvalTest`（原生/XML、真实参数校验、历史来源限制/普通多轮/摘要与截断、不可用、ASK、失败后的两次回退）与 `LawSourceDownPolicyTest`。
  - **进入条件与按条点名（dev-board#3047 / #3071）**：`dispatchTool` 里每次工具调用都过 `LawSourceDownPolicy.noteResult(toolName, rawArgs, success, output)`。任何输出含 `LegalTools.VENDOR_UNAVAILABLE_MARKER` 即进入 `down` 态（只进不出）；`get_law_article` 只把参数里的目标条文记成已查到（不把正文里偶然交叉引用的别条当成已查到，且自身查询失败/查无会覆盖此前 `law_search` 摘要里的顺带提及）。起跑时因未登录整组隐藏法宝工具不封网页替代查询，但记 `notOfferedNotSignedIn`。几条里只有一部分失败或漏查时，3.5 补标与 3.7 `finalNotice` 只点名未核实条文，已查到的不标；裸大条号（>=100，中英文）除非紧挨合同/协议名，不因同句出现「条款」「修改」「合同」「clause」而被当合同条款放过。本轮一次法规查询也没成功时，无具体条号但写了「经核实 / 已查证 / 经查询 / Verified」等宣称：明确成文法依据或法律结论（如「可以调低」「酌减」「无效」「法院会 / 法院通常」「竞业限制最长」）优先标出，不被同句里的合同/协议/约定/文件或文书词压过；仅在不含模型自下判断且只转述判决书/裁定书/裁决书/调解书或合同/诉状所载分句时（`onlyReportsDocument`）才让位；纯材料核对（如合同付款期限、双方仲裁约定、营业执照、修订等）不误标；法源不可用、未登录或「本轮查过法规但无一查到」时其余拿不准的宣称也从严标。手机端 `MobileAssistantService.withLegalNote` 复用同一套显式失败覆盖与无条号核实宣称规则。
  - **替代查询封顶**：之后 `search_web` + `browse_url` 合计最多执行 `MAX_WEB_LOOKUPS_AFTER_DOWN=2` 次（一次搜索定位 + 一次打开原文；t09 要求整轮 ≤6 轮）。在 `dispatchTool` 入口拦（原生/XML 共用，第三个出口，同样 `noteToolResult`），超额的不执行，回一条**非 Error** 说明（按已有资料作答、未核实标注），不触发失败纠正与 Harness；放行的两次结果尾部附「替代查询 n/2，网页非权威，须标未核实」；用满那次起把 `search_web`/`browse_url` 并进 `RunGuard.unusableTools`（与法宝整体下线同一机制，下一轮生效）——t09 实测只回拒绝说明时 deepseek 仍会再要 1–2 次、超出 6 轮。封顶对本轮全部网页查询生效，不区分是否查法条。
  - **收尾提醒**：3.5 无工具收尾点（原生/XML 共用，在「记住」硬保险之后），不可用态下回答引用法条（`LawSourceDownPolicy.citesStatute`：带法名的引用一律算；裸 `第N条` / `Article N` 只在回答不谈合同/协议时算——审合同汇报的「第三条」是合同条款，曾把整段汇报顶成补正说明）却没有未核实类标注、或自称「已核实/均已核实/verified」→ 已流出的正文并进执行日志，末位追加一次隐形提醒，模型只补一段简短 `<final>` 说明；每轮最多一次。判据是正则，不读语义：未提条文号的回答不管，提醒后模型仍不标也照收。
  - `LegalTools.vendorUnavailable` 文案与系统提示「法规检索」段同步写明 2 次上限与「可凭法律知识作答，但未取得权威原文的一律标未核实、不当原文引用、不声称已核实」。**别写成「不得凭记忆补写」**：s12 实测 deepseek 因此拒绝给出任何内容，违背「律师要结果」；危险的是冒充已核实，不是给出带标注的内容。自称已核实的判据排除「不得声称已核实」这类否定式（实测误触发过）；`LawSourceDownPolicyTest.vendorUnavailableToolTextStatesTheSameBudgetAsTheServerEnforces` 钉住文案与常量一致。
  - 不新增出站目的地（第二法源要在 `legal/PRIVACY.md` 声明，另行决定）。未覆盖：`run_python` 的 `default_api.search_web/browse_url` 不经 `dispatchTool`；子 Agent 的工具调用不共享本轮 guard。
  - 护栏：`LawSourceDownPolicyTest`、回放 `cases-law-source-down.json`（XML + 原生：4 次网页查询只分发 2 次、自称已核实的回答被补一轮「未核实」说明）、`LegalVendorFailureReplayEvalTest.webLookupToolsAreWithdrawnOnceTheSourceDownBudgetIsSpent`（下线前确有下发，防空断言）。真实矩阵：tasks-10 `t09-citations-source-down`、gate-35 `s12-civil-code-1082`。
- **企业数据问答与数字收口（dev-board#1922，2026-12-02）**：`EnterpriseFiguresPolicy`（挂 `RunGuard.figures`）+ 工具 `qichacha_equity_penetration`（`EnterpriseDataTools`，计算在 `tools/EquityPenetration`）+ `calculate`（`CalculatorTools`，算术在 `tools/Arithmetic`）。起因：qwen3.8-max 答股权穿透题先 search_web（企查查没被关键词放回）、只查控股股东一支就断言 0%、两处乘法各错 10 倍。
  - 路由：`enterprise-data` 关键词补了「股权 / 持股 / 穿透 / 间接持有 / 控股 / 实际控制人…」，新类目 `math`（只有 `calculate`，关键词「计算 / 乘以 / 估值 / 验算…」；dev-board#2534 补了表决门槛一组「表决权 / 表决门槛 / 三分之二 / 过半数…」，基底提示词「回复写法」加了「数字结论要算出来、逐个情形列合计」一条，回归 `VoteThresholdGuidanceTest`，不在任何文档类型的隐藏表里）。`dispatchTool` 准入：企业信息类问题、企查查工具在 `roundOffered`、本轮还没用过企查查/tushare 时，第一次 search_web/browse_url 不执行，回「先用企查查」，只拦一次。
  - 穿透工具：从目标公司向上逐层查全部股东（自然人到底；企查查 StockType 含「自然人」或 KeyNo 以 p 开头），沿路径乘、命中持有人的路径相加，记账未穿透部分（查询失败、无股东数据、层数 5 / 查询 40 家上限、循环截断、比例合计不足 100%）得覆盖率；比例缺失时覆盖率记为无法量化。报告首行 `[equity_coverage_complete|incomplete]`。覆盖不全时结论句写「至少 X%（下限）」或「无法确定」，绝不写 0%。同一公司只查一次（按次计费）；网关错误中止整次穿透。读 `ai.tools.enterprise-demo-fixtures` 演示桩（评测用它）。
  - 收尾点 3.55（原生与 XML 共用，3.5 法源提醒之后）：`Arithmetic.findTenfoldSlips` 重算回答里的平铺算式，只报**差十倍**的笔误；或股权问题在没有完整穿透时答了「0% / 未持有」且没交代覆盖范围 → 隐形提醒一轮；更正轮仍算错 → 3.7 把「请核对算式：…」附在回答末尾。每轮各一次。**算式部分的规矩（dev-board#2625）：宁可漏报，不许把对的金额「更正」掉。** 旧复核把连等式 `A×b×c = A×b'×c = R` 拆错，让模型把对的 12,000「更正」成 24,000，0.98.0 整个关掉。现在 `findMismatches` 只核能整句读全的单行算式：清一色连乘（末尾可除一次）或同单位连加，连等式整条一起认；同一句里算式前只有文字标签、后面只有标点或认得的单位，上下行不接着算，附近没有 LaTeX，否则不说话；超长行跳过、约 250 ms 截止、自身异常返回空。差两倍、差两成总能有没写进算式的正当来由（人数、季度、折扣、已付），所以提醒只用差十倍的，附近另有 10 / 10% / 「十」也不报。**别往里加认更多写法的特例**：误报表 `ArithmeticRecheckTableTest`、对的合同与费用文字 `ArithmeticRightSumsTest`，再出误报先加样本；一时修不好就把 `EnterpriseFiguresPolicy.ARITHMETIC_RECHECK_ENABLED` 关掉。
  - 未覆盖：标题与正文数字不一致但都没写成算式的情况；没写算式的裸结论数字；子 Agent 不共享本轮 guard。
  - 回归：`EquityPenetrationTest`、`ArithmeticTest`、`ArithmeticRecheckTableTest`、`ArithmeticRightSumsTest`、`EnterpriseFiguresPolicyTest`；真实模型 `scripts/eval/sentences/equity-penetration.json`（虚构工商数据 `scripts/eval/fixtures/qichacha/`）。

### 2026-11-07 法宝上游失败的处置（民法典第1082条事故）

- **上游错误不是注册表未知工具**：`HarnessDiagnosticService` 对结果含 `Error from MCP server` 或 `LegalTools.VENDOR_UNAVAILABLE_MARKER`（`[pkulaw_unavailable]`）的失败，类目关键词只看用户指令与参数（不再因输出里的 "MCP" 展开 `[mcp]`）、不按失败工具展开类目、不触发 `CLARIFY_WITH_USER`（那条只治盲猜检索）。
- **`LegalTools.callPkulaw`**：上游 `Error from MCP server`/`Unknown tool`（参数校验错误 `validation error for call[` 除外，仍原样回给模型）换成以 `Error:` 开头的「北大法宝法源暂时不可用」说明（原因原文 + 不要重试其他法宝工具 + 备用来源须注明「非权威来源，待核实」，优先 flk.npc.gov.cn）。`PkulawChannel` 平台档把裸 `Unknown tool` 补成 `Error from MCP server:` 前缀。
- **本轮下线其余法宝工具**：`AgentOrchestrator.applyHarnessAdaptationIfDiagnosed` 见到标记即把 `LegalTools.pkulawToolNames()` 并入 `guard.unusableTools`（每轮 `roundCandidates` 按它重算）。
- **`list_tools(category)`** 也列核心集里同类的工具，标 `(already available)` 不重复签名；`get_law_article` 补进 legal 类目规则（`ToolDisclosurePolicy.ruleCategoryOf`）。
- 桌面 BYOK/直连：`application.yml` 的 `pkulaw-*` 全部指向聚合端点 `mcp-law-agg/mcp`，server 名不变。
- 回归：`LegalToolsVendorFailureTest`、`LegalVendorFailureReplayEvalTest`、`HarnessDiagnosticServiceTest`、`ToolDiscoveryToolsSearchTest`。
- **泛化（同日复测）**：类目展开永不从工具输出推导，只看用户指令/参数与失败工具名自身类目。`HarnessDiagnosticService.isToolUnavailable` 把「无凭证 / Key 未配置 / 未连接 / 上游 4xx5xx / 上游 Unknown tool」统一判为工具不可用：不展开类目、不触发 ask_user 护栏；编排器改追加「[Harness 工具不可用]」说明（法宝已带自己的说明并保留本轮整体下线）。`LegalTools` 把 `MCP server has no credential` 也归入法源不可用。

## CourtListener 美国判例连接器（dev-board#2564）
- `service/legal/courtlistener/` 负责固定官方域名、禁重定向、有界响应/摘录与超时；`CourtListenerTools` 三项工具归 legal，READ，Ask 可用。组件可用性及每次执行均检查当前用户/账户的 enabled + encrypted token；未启用/未配置不下发也不外联。Settings 的测试连接亦要求先保存并启用，关闭操作不发网络请求。
- `CourtListenerController` `/api/connectors/courtlistener` GET/PUT 与 POST `/test`；写和测试必须回传读取的 `X-MCP-Scope`，令牌只写不读，复用 `PluginCredentialStore`。
- `CourtListenerConnectorCard.vue` 挂在设置的外部工具连接；`legalReferences.js` 解析真实工具回执复用法律卡片/依据页，历史回放和模型自写 JSON 不提升为已核验。verified 只表示引文匹配，ambiguous 展示候选；检索和摘录只是 retrieved，不推断判例仍有效。前端文案独立 `courtlistener` 命名空间（20 语言）。
- 回归：`CourtListenerConnectorTest`（随机本机 HTTP、合成判例、加密凭据、关闭零请求）；`tests/legal-references/courtlistener.test.mjs` 与 `tests/courtlistener-ui/run.mjs`（真实组件、mock API；不能称真实 CourtListener 账户联调）。

## 法条、利率没有出处时的提醒（dev-board#2969）
- 纯函数 `service/ai/LegalSourceCheck`：`find`（带法名的条文、司法解释、100 条以上的裸条号、带利息字样的利率、LPR 倍数）→ `known`（对账本 `FileReadLedger.legal`）→ 还有剩才扫案件文件（`MatterAmounts`，与 #2810 共用一遍）→ `AssignmentTexts.legalSourceNotice` 一句话，最多五处。条号连「之一」一起认；材料里「第584条至第586条」中间的也算（同一部法；记首尾、不展开，多宽都算）；法名先归到 `LawAliases`，像是同一部就不说。金额与法条各要各的、各有各的 `clear` / `legalClear`，一样没找完不耽误另一样。没扫完、出错、账本丢了、账本记满（`MAX_LEGAL`：材料份数、每份记下的条数、写过的文件合在一起算，满了整本不要也不再记）、待查正文超过 `MatterAmounts.MAX_HELD`、整段 JSON 都不说。回答里照抄的我们自己那句提醒不当内容查。
- 出现的地方：对话 / 助理 / Office 窗格走 `RunGuard.amountNote`（与违约金那句换行并存）；到点运行进回报「做了什么」，**绝不进草稿或修订改动**；手机端是回答的最后一段（不扫文件，只认 `read_project_source`、`read_calendar`、法律数据库和用户的话，项目摘要与搜索预览不算；早先轮次的工具结果不在历史里，可能再提醒一次）。模型写的字一律不改，不多跑一轮。
- 算出处：读到的文件、内联文件、法律数据库结果（没查到的不算）、打开过的官方法律网页（按主机名）、律师说的利率、子 Agent 查到的（`FileReadLedger.noteLookup`）、历史回答后面引着的法律数据库结果（重启后账本空了，`noteEarlierLookups` 补记，只认法律数据库）。不算：律师说的或贴进来的条文（不论长短，分不出原文还是概括：回答里注明「按您提供的文本」，仍标未核实，#3050 第八轮复核 BLOCKING 3）、关键词检索（`law_search` 检索方式只由 `LegalSourceCheck.lawSearchMode` 按 JSON 参数判断；历史引文的语义检索带「[Call arguments: …]」参数行，补记时按同一方法再判，没有参数行的不补记）、搜索摘要、助理自己的草稿、本对话里助理写进**那份文件**的字（`Book.own` 按文件记，写进甲文件不影响乙文件）。没有文件 id 的由 `fileWithoutId` 认：`read_file` 按路径与助理动过的文件比实际位置，`ref_*` 按编号，Office 窗格里那份是 `NO_ID`；认不出的当别的文件，算出处（所以同一对话换着开两份 Office 文档时可能互相影响）。
- 法律数据库结果算出处的条件（#2924 BLOCKING 1 裁定）：必须是本轮（或回放的早先轮次）北大法宝工具真实返回的记录，且条号与法名都对上同一条记录（`LegalSourceCheck.fromDatabase` 逐条按「法名#条号」成对认，两条记录不会拼出《公司法》第585条）。模型写的、律师贴的、关键词检索结果一律不算。提示与提示词只能说内容来自北大法宝返回的结果，不能说已核对原文。
- 已知问题：北大法宝若返回的是摘要而不是条文，软件分不出，照样算出处；引用前请打开原文核对。
- 写进文件的字由 `AgentOrchestrator.noteWrittenText` 收：`write_docx`、`write_file`、`text_find_replace`、`ref_edit`、`generate_documents_batch`、`doc_/sheet_/slide_/office_` 写工具、流式正文。没覆盖：按模板建文件、`pptx_generate`、`run_python`、子 Agent、插件工具。
- 提示词只要求「先查；没查到照写并标（未核实）」，**别写成禁止凭记忆引用**，也别写成「没查到就标」：读过的文件里写着的只注明文件，`LegalTools.vendorUnavailable`、`LawSourceDownPolicy` 的每一段话（含替代查询后面附的那句）和系统提示「法规检索」段同口径。认不准就不说；再出误报先往 `LegalSourceCheckTest` 加样本。

## 查到的条文与回答内容不一致时的提示（dev-board#3072）
- `LawArticleContentCheck`（桌面挂 `RunGuard.lawContent`、并入 `sourceNotice`/`guard.amountNote`；手机端挂 `MobileAssistantService` 回答末段）：只比对本轮成功从法律数据库/官方法律网页查到且未截断的条文，只提示两种能稳妥判断的不一致——(1) 用引号直接引用条文原话与查到的原文不符；(2) 明确归因于条文的期限、比例/倍数或金额与查到的原文不符。
- 保守防误报：省略号/「（略）」节选按段有序匹配；统一标点、全半角、繁简、中阿数字及等价单位（`1年=12个月`、`6个月=半年`、`15日=15天`、`30%=百分之三十`、`2倍=两倍=二倍`）；同一条保留新旧多版本，命中任一版本不报，明确引用未查到的版本年份时保守不报；短术语引号、无引号纯转述、本案合同/案情数字、算式内数字、截断原文与同句含未查到条文时均不报。提示文案走 `AssignmentTexts.lawContentMismatchNotice`（简/繁/英按回答语言自适应），点明条号与具体差异，不改模型原文、不写「已核对」。回归：`LawArticleContentCheckTest`、`AgentOrchestratorInboxTest.statuteContentMismatchIsNotedOnDesktopWithoutFalsePositives`、`MobileAssistantServiceTest.statuteContentMismatchIsNotedOnMobileWithoutFalsePositives`。

## #3050 补齐（PR #2924，从 ai-chat.md 移来）

自配/直连法宝的 `PluginMcpException` 与 `Error calling MCP server|tool` 同样换成不可用标记；900001 只在作错误码时认（不吞 1900001、900001元、第900001条）。`LawSourceDownPolicy` 按 `noteRoundOffered`（编排器每轮记下发集合）认出本轮从未下发法宝工具（问答模式、交办运行、未登录），与「查过但一条没查到」一并按严格态标未核实；问答模式只是引用条文、没写「已核实」时不再补一轮，由 `finalNotice` 直接附说明；「未查到」按分句豁免，同句另引的条文照标；查到一部分、另一部分没查成（含 `law_search` 失败或查无、之后也没再查成）又不点条号写「经核实」时也要更正，桌面与手机端都走 `hasUnverifiedClaim`；回答里点了已查到的条号时只看没点条号的那一句，复述已查到条文的结论不标；全部查成的一律不标。回归 `Law*3050Test`（五个类，从 0.99.1 搬来）。
