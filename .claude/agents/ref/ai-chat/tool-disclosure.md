# ai-chat / 工具渐进披露、类目裁剪与规格瘦身

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。本文件的 ②b 与 ⑤ 属于 `tool-visibility.md` 开头那份「五层闸」清单。

## 常驻提示点名 ⇒ 首轮下发（P7，2026-11-11，gap 文档 1.11 / 失败组 D）

- **契约**：基底 `system_prompt*.md` 与其他常驻段（enforcement、AGENT 模式约束、工具目录规则、非 Office 会话的文件整理末位规则）里**反引号点名的已注册工具，在每一档宿主（lowa-docx/xlsx/pptx/nofile、office-word/excel/ppt、none）的首轮都必须真的下发**。`SystemPromptToolVisibilityContractTest.everyToolNamedInTheAlwaysOnPromptIsOfferedInRoundOneForEveryHost` 用生产组装器（`SystemPromptSizeReportTest.newAssembler`，中英两版）拼出稳定段、抠掉按能力拼入的 `tools-*.md` 片段，再用 `EvalHarness` 跑真实编排器量中性提示的首轮下发集逐名对拍。**不在范围**：`tools-*.md` 片段（按宿主的工具目录，刻意点名非核心工具，靠关键词 / `list_tools` / 直接点名放回）、Office 末位 `[系统提醒]`、ASK 模式（模式约束本身就收窄到只读几项）、渐进披露整体关闭的非默认配置。
- **逐名裁决**（便宜的那条路）：`case_search` **进 CORE**（法规检索一节把法条+案例当一条链教；与 law_search 同源同闸；约 126 token，首轮基线各档 +1 工具）。其余 17 个**改写不点名**，改成「类目描述 +「没有时到工具目录的 X 类目里找」」（**基底里不许写 `list_tools`**：ASK 与披露关闭时它不下发，`ContextAssemblerServiceTest.askModeNeverGetsTheCatalogRule` / `toolCatalogRuleIsAbsentWhileDisclosureIsOff` 守着；怎么调目录由披露开着时才注入的「工具目录」段教）：`list_files`→项目文件清单工具的文件夹模式；`read_file`/`write_file`/`create_folder`/`copy_files`/`move_files`/`rename_project_file`/`move_to_trash`→files 类目（回收站规则改说「回收站工具」，规则本身仍在 `move_to_trash` 描述里）；`task_create`/`task_list`→task 类目（`project` 参数规则本来就在两个工具的 @P 里）；`qichacha_query`/`qichacha_ipr`/`tushare_query`→enterprise-data 类目（全称/每类一次/接口文档 URL 三条规则保留为文字）；`run_python`→python 类目；`memory_write`/`memory_edit`/`update_project_info`→memory 类目。加 CORE 的总价约 3.8k token/轮（task_create 498、write_file 367…），不划算。`task_list` 作 artifact 类型的写法统一成 `<artifact type="task_list">` / `type="task_list"`（反引号裸写会被当成工具名）。文件整理末位规则同样改说「批量移动工具（files 类目）」「回收站工具」。
- **补的关键词**：`move_files` 的 TOOL_KEYWORDS 加「放进 / 放入」（g15「新建文件夹叫X，把合同.docx放进去」原先靠基底点名 move_files 兜住；文件提及闸照旧）。
- **删表格的某一行 / 列**（dev-board#3097）：「删掉采购清单里第5项“饮水机”这一行」动词与「行」之间隔着品名，固定短语命不中，首轮没有删行工具，模型就拿改字的工具只划掉品名那一格。`toolsHintedBy` 另用 `TABLE_ROW_DELETE_ZH`（一句内「删 / 去掉 / 移除…」+「这 / 那 / 整 / 第几 / 最后」+「行 / 列」，两种语序）放回 `doc_table_delete` 与 `doc_table_read`（office 同名两个一并）。「银行」「删除第三条」「这一行为」不算，`deletingATableRowOffersTheRowTools` 守着。
- **原生调用点名未下发工具**：调查结论是**本来就会分发**——原生与 XML 兜底都走 `dispatchTool` → `ToolRegistry.execute`，只裁 spec 不裁 execute，`noteToolCategoryExpansion` 不分协议地放回类目（r083 cn 日志 5 次「模型点名调了未下发的」list_files×3 / move_files×2 全部 SUCCESS）。闸都在分发前或注册表里：ASK 闸（`askAllows`）、确认闸（`confirmationGate`）、宿主/能力闸（`resolve(name, conversationId)` → Tool not found，`found=false` 不放回类目）、插件权限与付费账户闸（`doExecute`）、用户自配 MCP 只认本轮下发集（`UserMcpConnectionService.callAgent`，`UserMcpConnectionServiceTest` 已覆盖）。回放 `cases-tool-disclosure.json` 新增 4 条原生用例钉住：`p7-native-call-to-undisclosed-tool-runs-and-expands-its-category`（放行+下一轮 files 回来）、`…-host-gated-tool-is-refused`、`…-undisclosed-destructive-tool-still-asks-first`、`…-write-tool-in-ask-mode-is-refused`。
- **r083 cn（2026-11-11T03-32-41）实测前值**：工具回执里 "Tool not found" 共 3 次，**没有一次是已注册工具**：qwen `list_project_files`×2（g10 run3、g15 run1——基底的 `list_files` 与清单里的 `doc_list_project_files` 拼出来的假名）、deepseek `final`×1（s02，把 `<final>` 写成调用）。gap 文档 1.11「list_files 被拒 3 次」与日志不符：那 3 次 list_files 都分发成功了。
- **假名指路**：`ToolRegistry.UNKNOWN_TOOL_HINTS` 加 `list_project_files` → 「用 doc_list_project_files（foldersOnly=true 取 folderId）」（仍 found=false、不改道执行，`ToolRegistryTest.listProjectFilesGetsAHintNotAReroute`）。改写基底之后 qwen 在 g10 仍会拼出这个名字（P7 矩阵 3 次，都在 429 的 INFRA 运行里），原先拿回裸 not-found 后还要 list_tools 两轮。
- **P7 矩阵实测（2026-11-11，cn cheap，before=origin/master bb5d731e0，after=P7，s08/g10/s10/g15 × 3 次）**：deepseek 11/12→12/12、qwen 5/7→9/9（另有 5/3 次 429 INFRA 排除）；deepseek g15 平均轮数 7→4（「放进」放回 move_files，不再 list_tools）；「模型点名调了未下发的」before 1 次（qwen list_files）→ after 0；已注册工具的 Tool not found 两边都是 0；look-around 0（before qwen 1）；after 工具集变化轮数 0（before deepseek 3、qwen 1）。after 首轮多 1 个工具（case_search）。

  ②b **活跃文档类目裁剪**（dev-board#1064，`ToolDisclosurePolicy.trimForDocKind`，**默认开**，
     `ai.tools.doc-session-category-trim.enabled` / env `AI_TOOLS_DOC_SESSION_CATEGORY_TRIM`）：
     开着一份文档时，与改文档 / 就文档答疑无关的**整类**默认不下发。病灶：docx 会话每轮 157~168 个规格、
     3.1~3.4 万 token（占 prompt 七成），问一句「这是什么文件？」也全付。隐藏表 `HIDDEN_CATEGORIES_BY_DOC_KIND`：

     | 活跃文档 | 默认不下发的类目 |
     |---|---|
     | doc / sheet | pdf、litigation、slides（为的是 `pptx_*`，它不带 slide_ 前缀、②裁不掉）、enterprise-data、plugin（含 capability_*）、meeting、python |
     | slide | pdf、litigation、spreadsheet、enterprise-data、plugin、meeting、python |
     | null / text / 未知 | 不裁（同②的「判不准倒向全集」） |

     **刻意留着**：legal / task / tag / memory / evidence / template / revision / edit / format / table / files /
     reference / plugin-tools / misc，以及核心集里的 `search_web` / `browse_url`（与法规检索并列律师改合同时最高频的外部查证，
     两个一千字符出头，藏了就是每次先查目录）。`update_project_info` 与 `web_verify_import` 原先挂在
     `enterprise-data` 里被一起藏，dev-board#1065 T-19 起分别归 memory 与 evidence，docx 会话里照常下发。
     **放回没有第二套机制**，一律写进渐进披露那份 `RunGuard.expandedToolCategories`（只增不减、下一轮生效）。
     四个触发点：① **关键词**（`categoriesHintedBy`，起跑时对本轮用户输入算一次，表 `CATEGORY_KEYWORDS`，
     匹配口径复用 `SkillRouter.containsTrigger`——中文子串、拉丁两端整词，为此它改成了 public）；
     ② **skill**（起跑时把本轮生效 skill 的 `allowed_tools` 所在类目放回，`categoriesCoveredBy`；
     restrict 的 skill 本来就不裁，这条对 passthrough 且列了工具的 skill 才有意义）；
     ③ **`list_tools(category)`**；④ **分发**：模型经 XML 兜底（或原生）点名调了本轮没下发的工具
     （判据 `RunGuard.roundOffered` 不含它且注册表 found），它所在的类目下一轮放回
     （`noteToolCategoryExpansion` 的第二支）。
     起跑判定在 `AgentOrchestrator.prepareToolCategoryPutBack`（原名 prepareDocCategoryTrim；
     `guard.docCategoryTrimActive`，一轮只算一次、中途换文档也不清——它还决定 `list_tools` 下不下发）。
     **关键词与 skill 两条预放回在「类目裁剪生效」或「渐进披露开着」时都做**（dev-board#1064 第二步泛化：
     披露默认开之后，没开文档的纯对话 / 任务窗格会话同样只下发核心集，「帮我建个事项」不预放回 task
     就要先花一轮 list_tools）。关键词表 `CATEGORY_KEYWORDS` 同批补了 table / revision / template / evidence /
     format / files / legal / memory 八类（`表格` 同时放回 table 与 spreadsheet；不收单独的「目录」——
     它在中文里也是文件夹；不收「整理」——「整理录音 / 要点」远比整理文件夹常见；edit 不收关键词——
     「改成 / 替换 / 删除」几乎每句都有，常用删改原语本来就在核心集；legal 收「法》」「条例》」，
     用户一写书名号引一部法就是在查法条）。裁剪本身在 `discloseProgressively` 里、
     **排在决策辅助（Jev）之后、核心集收窄之前**：Jev 看裁剪前的全集，它刚放回的类目本轮就生效。
     skill 已裁过的回合不裁；ASK 模式不裁；中途 `widen*` 把 `activeDocKind` 置 null 即整类回来。
     `ToolDiscoveryTools.isAvailable()` 在两个开关任一开着时为真，于是没开文档的会话里 `list_tools`
     也在候选集里——编排器 `dropIdleCatalog` 在「披露关、Jev 没接管、本轮没在裁、也没下发过」时把它摘掉，
     免得每轮白付一千字符打开来又是一句「没有可展开的」。`list_tools()` 的目录页列的是
     **候选集 − 本轮下发集**（`ToolContext.offeredTools`，新加的第 6 个 record 分量；旧入口为 null 时退回
     「非核心即未下发」）。prompt 侧：`ContextAssemblerService.toolDisclosureRule` 在类目裁剪生效的会话
     同样注入「## 工具目录」那段，**判据只看开关 + `AgentOrchestrator.initialDocKind(activeContext)`**，
     绝不看放回集（放回每轮会变，写进稳定段会让缓存永久失效且不报错）。真机日志：
     `[ToolVisibility] … 活跃文档 doc 按类目裁剪 […]，预先放回类目 […]` 每轮一次起跑行，
     `[Round] … tools=116 trimmed=41 expanded=[…]` 每轮一行。
     体量（`ToolSchemaBudgetTest.docSessionCategoryTrimShrinksTheWriterSchemaFurther`，2026-09-29，本机无
     Docker）：docx 156 个 / 80993 上线路字节 → 116 个 / 58353（**-28.0%**，weight -29.2%）；摘掉 pdf 13、
     slides 9、litigation 6、plugin 6、enterprise-data 5、meeting 2，多出 list_tools 1。
     **docx 转 PDF 没有 AI 工具**（只有界面菜单 `file.exportPdf`），所以「把这份文件转成 PDF」即使放回
     pdf 类目也做不了，是既有缺口不是本闸造成的。
     护栏：`ToolDisclosurePolicyTest` 的四条类目裁剪用例、`ContextAssemblerServiceTest` 的两条
     （`toolCatalogRuleAppearsForDocSessionTrimAndStaysCacheable` /
     `docSessionTrimWithoutActiveDocumentLeavesThePromptUntouched`）、`ToolSchemaBudgetTest` 上面那条、
     回放 `cases-doc-session-trim.json`（10 例：中性问句、改措辞、三条关键词放回、目录放回、XML 点名放回、
     restrict skill 不重复裁、xlsx、没开文档不下发 list_tools）、`ToolDiscoveryToolsIndexTest`（目录页口径）。用例字段 `docSessionCategoryTrim`（null = 跟生产默认开）**显式写了就钉死
     本用例的模式**，全局 `-Dai.tools.*` 两个开关都不再影响它。整套回放关掉类目裁剪重跑：
     `mvn test -Dtest=OrchestratorReplayEvalTest -Dai.tools.doc-session-category-trim.enabled=false`。
  ②c **`list_tools` 的三种查法与 `use_skill`**（dev-board#1065，对标 Claude Code 的 ToolSearch 与 Skill 两个工具）：
     - `list_tools(category?, query?, names?)`，**同时给了几个时 names > query > category**。
       `query` 在本会话**候选集**（`ctx.sessionTools()`，含已下发的）的「工具名 + 描述」里搜，空白分隔的每个词都要出现（AND，
       大小写不敏感），最多 15 条全签名（`ToolDiscoveryTools.MAX_QUERY_HITS`），多出来的只报个数，并顺带列至多 5 个命中的 skill；
       `names` 是逗号分隔的确切工具名，查不到的单列一行「not found in this session: …」——**不以 Error 开头**
       （部分命中不能让整次调用判成失败，否则编排器不记展开）。两种都保留「NEXT turn / `<tool_code>`」尾句。
     - **放回靠结构化回写，不解析输出文字**：`ToolContext` 新加两个分量 `runId` 与 `disclosedCategories`（可写集合，
       编排器在 `dispatchTool` 里现造一个传进去），`list_tools` 把**真正展示了全签名**的工具所在类目（不含 core）写进去，
       `noteToolCategoryExpansion` 分发后读它并进 `RunGuard.expandedToolCategories`（仍是唯一的放回机制，只增不减、下一轮生效）。
       category 模式按参数解析与回写取并集——回放里 list_tools 走桩时只有参数那条路。给了 names/query 时不再按 category 参数放回。
     - 无参目录页末尾附「skills (specialised workflows; switch with use_skill…)」一段：`SkillRouter.invocableSkills()`
       里**本轮还没生效**的（`isActiveInRun(runId, id)` 为假），每条 `- id — 展示名: 描述第一行（≤120 字）`。
       `ToolDiscoveryTools` 拿 SkillRouter 走 `@Autowired(required=false)` setter，构造器不变（评测与单测直接 new 它）。
     - `use_skill(skillId)`（`tools/SkillTools`，`@ToolMeta(displayName="调用技能", category="agent")`，Host NONE，三档客户端都可见，
       进 `ToolDisclosurePolicy.CORE` 与 `SkillRouter.ORCHESTRATION_TOOLS`）= **skill 生效的第三条路**（前两条是起跑时的手动选择与触发词）。
       结果就是 skill 的指引正文（`SkillRouter.skillInstructionsFor`：模板 + 输出约定，按应用语言取 *_en；与 `promptInjectionFor` 同一份正文、
       只是不带「本轮命中了技能」前缀），于是指引**当轮**进上下文；末尾列出它的 allowed_tools 并说「下一轮起可见 / 当轮用 `<tool_code>`」。
       未知 / 停用 / 当前语言不可用 / **仅手动**的回 `Error:` 并列可用 id（仅手动 = 用户不想让它被自动带上，模型调用也算自动）；
       本轮已生效的只回一句「already active」，不再灌一遍正文。
     - **生效登记在编排器**（`noteToolCategoryExpansion` → `noteSkillActivation`，与披露开关无关、判据是工具结果 success）：
       ① `policy.categoriesCoveredBy(allowed_tools)` 并进展开集——被渐进披露 / 活跃文档类目裁剪藏着的那几类下一轮回来；
       ② `restrict` 且白名单非空的登记进 `SkillRouter.activateMidRun`（存在单独的 `midRunByRun`，**不进 `activeSkills`**——
       那是起跑时读一次的 prompt 注入 / `skill_update` / 事项分类口径；`clearRun` 与 24h 过期一并清）。
       passthrough 的不登记（没有白名单可并），只靠①。
     - **中途生效只许加、不许减（并集规则）**：`SkillRouter.visibleTools` = 起跑时 skill 的裁剪结果 `base`，
       若 `base` 就是全集（起跑时没裁）则原样返回，由编排器的披露路径按①放回；若起跑时裁过，则 `base ∪ 中途 restrict skill 的白名单`
       （按 `all` 的顺序）。**绝不走「裁到白名单」那条路**：模型前几轮看过、可能已在 messages 里宣布要调的工具下一轮不能消失（通道 400）。
     - 埋点 `skill.activated` 的 `how` 多一个取值 `model`（`SkillRouter.SOURCE_MODEL`；白名单只按键过滤，官网账本不需同步）。
       中途生效**不补发** `skill_update`（前端技能 chip 不会亮），过程卡上那条「调用技能」就是可见痕迹。
     - **prompt 侧只在 `toolDisclosureRule`（「## 工具目录」段）加了一句**「不确定就 `list_tools(query=…)`，属于专门流程就 `use_skill`」，
       **不进基底 prompt**：没藏东西的会话里 list_tools 不下发（`dropIdleCatalog`），基底提它等于教一个用不了的工具，
       `ContextAssemblerServiceTest.toolCatalogRuleIsAbsentWhileDisclosureIsOff` 守着。**已知缺口**：没开文档、披露关着的会话里
       `list_tools` 不下发，模型看得见 `use_skill` 却没有原生途径列出 skill id（只能经 XML 调 list_tools，或靠 use_skill 报错时列出的可用 id）。
     - 回放：`RecordingToolRegistry.setLiveTools`——用例没给桩时，`use_skill` 与 `list_tools` **真执行**（EvalHarness 把 RealToolBeans 里
       null 依赖的 SkillTools 换成接真 SkillRouter 的实例，并给 ToolDiscoveryTools 接上 SkillRouter），于是 `promptContains`
       能断言 skill 指引正文 / 目录页真的回喂进了下一轮上下文，逐轮可见性断言验得到回写通道。`cases-use-skill.json`（7 例：
       无触发词调 use_skill 指引进上下文且原工具一个不少、错 id 回 Error 列可用 id、docx 类目裁剪下 use_skill 放回 litigation_*、
       起跑已被 restrict skill 裁过时中途 restrict skill 只并不减、list_tools query 放回 pdf、names 只放回点名类目、目录页列 skills）。
       单测 `ToolDiscoveryToolsSearchTest`（9 条）、`SkillToolsTest`（5 条）、`SkillRouterTest` 的「use_skill」组（5 条）。
  ⑤ **渐进披露**（dev-board#810，`ToolDisclosurePolicy`，**2026-09-29 起默认开**，dev-board#1064 第二步）：只下发核心集 + 本轮已展开的类目。
     与 ②b 叠用时先按类目裁、再按核心集收窄，两者都是「核心集 ∪ 已展开类目」的形状，叠起来仍是那个形状。
     见下文「工具规格瘦身与渐进披露」一节。
     **没开文件态（tool-surface-audit S1）**：LOWA 会话且起跑时无活跃文档（`RunGuard.noFileEntrySet`，主前端默认落点）只下发入口核心集——
     找 / 开 / 建文件（`doc_open_file / doc_start_stream / sheet_create_file / slide_create_file / write_docx`）、搜索、事项、记忆、法源、`ask_user / list_tools / use_skill`；
     doc_/sheet_/slide_ 编辑原语（核心集与关键词放回类目里的）暂不下发，`doc_open_file` / 新建成功 / skill 白名单点名编辑原语后清零（只放宽）；
     之后 `list_tools` / 点名 / 决策辅助明确要的类目不再过滤。`sheet_create_file / slide_create_file` 不再常驻核心集（已拍板 #1），有文档开着时靠「表格 / excel / ppt / 幻灯片」关键词预放回，建成后其类目随展开集放回。
     关键词预放回每轮最多 3 类（`categoriesPutBackFor`：命中词总长度降序，同分按 `PUTBACK_PRIORITY`），skill 白名单类目不受限。
     **上一条回复用过的类目也预放回**（`categoriesUsedInLastReply`，读 `HistoryReplayShape.toolNamesIn` 从回放注记/原始标记取工具名；核心集与 misc 不算，只看最近一条 AI 回复）。地雷（dev-board#1981，honesty-mt-3 mt1）：「「提交证据目录」那个已经交了，标记为完成」只命中 evidence，task_update 不下发；#1995 去掉回放里的调用原文后 Haiku 不再点名调未下发的 task_update，改用 todo_write 把项目事项「完成」在自己的进度清单里（master 3/3），日程没变。回归 `ToolDisclosurePolicyTest.followUpTurnGetsBackLastReplysCategories`。
     首轮体量由 `ToolSurfaceBudgetTest` + `cases-tool-surface.json` 钉住（没开文件中性 25 个 / 6.5k token）。
     **核心集重切（tool-system-v2 V2）**：`create_folder / move_files_batch / move_to_trash` 退到 `files`、`doc_apply_standard_format` 留 `format`、`doc_export_pdf` 归 `pdf`（`pdf` 规则排在 `format` 的 `doc_` 通配之前）、`memory_search` 退出编排器固定追加（只剩 `memory_list / memory_read`，归 `memory` 类目），都靠关键词首轮放回（files 补「删除文件 / 文件删了」等，memory 补「记得 / 之前说过」；「标准格式」「导出PDF」已被「格式」「pdf」覆盖）。
     **精确放回（真实模型矩阵后修正）**：8 个退出核心集的工具里说法明确的 6 个走 `ToolDisclosurePolicy.TOOL_KEYWORDS`（文件夹→`create_folder`、移动/移到/归档→`move_files_batch`、删除/删掉/删了/回收站→`move_to_trash`、标准格式/统一格式/律所格式/排版→`doc_apply_standard_format`、导出/转PDF→`doc_export_pdf`、记得/之前说过→`memory_search`），首轮只放该工具（`RunGuard.requestedToolNames`），命中短语先从文本抠掉再匹配类目关键词（「标准格式」不再拉 format 全类）；类目关键词只留更宽的说法。`list_tools(names|query)` 同样只按名放回（`disclosedCategories` 里带 `tool:` 前缀），不连带类目；`list_tools(category)` 放回整类但受封顶。封顶的 LRU 池里类目与按名放回同池。
     **英文关键词（intl 站，fix/agent-english-keywords）**：`CATEGORY_KEYWORDS` / `TOOL_KEYWORDS` 原先几乎只有中文，英文句首轮看不到 `task_create` / 修订工具、先 `list_tools`（gate-35-en 的 s06/s10/g06/g07/g12，DeepSeek 22/35 vs 中文 33/35）。现已为每个类目和每个精确放回补了自然英文说法。匹配仍是 `SkillRouter.containsTrigger` 的「拉丁串两端整词」，所以 **row 不会中 tomorrow、cell 不会中 cancel，但复数/屈折要明列**（rows、cells、deleted…）；表格插/删行列由 `tableEditPhrases` 展开「动词+限定词+row/column」；弯撇号先归一（firm’s = firm's）；抠短语 `stripKeyword` 对拉丁串同样按整词抠。刻意不收：裸 `due`（due diligence）、裸 `schedule`（合同里的 Schedule A，只收 schedule a hearing 等短语）、裸 `minutes`（30 minutes）、裸 `limitation`（limitation of liability）、裸 `deck`。`move_to_trash` / `move_files` 的文件提及闸改为整词（profile 里的 file 不算），并补了 files/documents/draft 等英文词；上限仍是每轮 ≤3 类。官方插件 manifest 的工具 `keywords` 本就是中英混合列表（不走 l10n 令牌），已补 lawfirm-management / project-im / desensitize / tencent-meeting 的英文说法。回归：`ToolDisclosurePolicyTest.englishPhrasesHintTheRightCategoriesAndTools` / `englishKeywordsDoNotMatchInsideOtherWords` / `englishPutBackIsCappedAtThreeCategories`、`cases-tool-disclosure-en.json`。
     **状态条件核心**（编排器每轮在收窄之后补，轮内只增不减）：`list_attached_files` 仅本轮带附件（`RunGuard.hasAttachments`，起跑时算定）；`doc_restore_checkpoint` 仅 pptx 会话常驻、其余需 `DocumentCheckpointService.hasCheckpoint`（第一个修改类工具执行前建检查点，之后的轮次才下发）。ASK 模式不变。
     **中途增长封顶**：展开集只增不减，长任务会涨到 80+ 个工具。第 2 个往返起 `evictOverBudget` 在下发总数（含另补）> `ToolDisclosurePolicy.MAX_OFFERED_PER_ROUND`（45）时按 LRU 逐个从展开集收回类目（`evictToBudget`，纯函数；依据 `RunGuard.categoryLastUsed`：放回或被调用时的往返序号，同分按类目名）。不收：核心集、skill 点名的工具（按名放行）、本轮刚放回/刚用过的类目、模型最近 2 轮用 `list_tools` 明确要的类目（`categoryAskedAt`）；首轮不封顶（关键词/skill 预放回原样）。回归：`ToolDisclosurePolicyTest.evictToBudgetIsLruAndRespectsProtection`、`cases-tool-surface.json` 的 `surface-v2-*`。
  - **工具规格瘦身与渐进披露（dev-board#810）**——先记住两件事：schema 体量有**两个**口径，
    而瘦身有**两档**，能省的量差一个数量级。
    - **两个口径别混用**。`ToolSchemaBudgetTest.weight()` 量的是 `properties()` 的 Java toString，
      里头将近一半是 `JsonStringSchema {description = …}` 这种**不会上线**的样板；历史断言都挂在它上面，
      所以它留着只做同口径前后对比。真要估 token 与钱，用同一个类里的 `wireBytes()`——
      它走 `InternalOpenAiHelper.toTools` + openai4j `Json`，与 `OpenRouterStreamingChatModel`
      发出去的那份逐字节一致。两个数字在本仓恰好给出接近的百分比，但**绝对值差三成**（docx：55716 vs 72501）。
    - **A 档：不改模型行为的瘦身**（已合入，默认生效）。`ToolRegistry.offerable(spec)` 在注册时
      从规格里摘掉两类参数，**只摘规格、不摘方法签名**，所以模型真传了照样绑得上：
      ① **服务端强注入参数**（projectId / conversationId / userId）——`bindArguments` 一律
      `fromContext(...)`，模型传什么都被覆盖，下发它们纯属白花钱，而且是个诱饵（模型会去猜一个
      projectId，猜错没有任何返回值会戳穿）。XML 兜底的位置映射**早就**按 `isServerContextParam`
      跳过它们，所以两条调用路径都一字未变。② **保位弃用的旧参数**（说明以 `【已弃用` 开头，K27/A12 的产物）。
      实测 docx 会话 147 个工具：58519 → 55716 字符（-4.8%）、75348 → 72501 上线路字节（-3.8%）。
    - **A 档到不了 -20%，这是量过的结论，不要再去砍描述**：docx 的 147 份描述共 29271 字符，
      其中**完全重复的句子只有 568 字符（1.9%）**，且那 568 里有 5 处是「修订颗粒度 / 未改动部分逐字照抄」
      这类**刻意按工具重复**的判据句（末位原则：per-tool 判据必须长在工具上）。描述 >400 字符的 16 个里，
      绝大多数是 K27（#807/#808）上周刚写进去、把工具选择正确率从 5/9 抬到 9/9 的判据句。
      再要 -20% 就只能砍判据，那是拿准确率换 token，方向反了。
    - **B 档：渐进披露**（`ToolDisclosurePolicy` + `ToolDiscoveryTools.list_tools`，
      开关 `ai.tools.progressive-disclosure.enabled` / env `AI_TOOLS_PROGRESSIVE_DISCLOSURE`，
      **2026-09-29 起默认 true**，理由见下文「为什么默认开」）。每轮只下发**核心集**
      （一份人工清单，按「把一条完整的活干完需要哪些工具」挑，不按调用次数），其余按**类目**收进目录；
      模型调 `list_tools()` 看类目、`list_tools(category="format,table")` 拿全签名。
      离线实测（`ToolDisclosurePolicyTest.corePerSessionIsSmallAndComplete`，2026-09-29 瘦身 #1073 并补 ref_list/ref_read 之后，本机无 Docker）：

      | 会话 | 全集 | 核心集 | 上线路字节（全集 → 核心集） |
      |---|---|---|---|
      | docx（LOWA 文字） | 146 | 35 | 85441 → 23970（-71.9%） |
      | xlsx（LOWA 表格） | 117 | 28 | 74575 → 22236（-70.2%） |
      | pptx（LOWA 演示） | 112 | 28 | 71435 → 21439（-70.0%） |
      | Word 任务窗格 | 110 | 28 | 67379 → 21484（-68.1%） |
      | Excel 任务窗格 | 98 | 26 | 62772 → 21108（-66.4%） |
      | PowerPoint 任务窗格 | 85 | 25 | 52822 → 19965（-62.2%） |
      | 纯对话（none） | 67 | 19 | 42664 → 16803（-60.6%） |

      （「全集」含 list_tools；编排器每轮另补只读的 memory_list/read/search 三个（约 1.2k 上线路字节），不在这张表里。写入的 memory_write/edit/delete（约 1.7k）自 dev-board#1073 起不再每轮兜底：只在 skill 收窄时补（`AgentOrchestrator.MEMORY_TOOLS` 的原始语义——skill 白名单不许藏掉记忆能力）、或本轮已下发过时照补（只增不减），平时归 memory 类目，由关键词「记住/记忆/偏好/记下/忘掉/remember/memory」、skill、`list_tools`、XML 点名四条路放回；回放 `cases-tool-disclosure.json` 的三条 `disclosure-memory-*` 守着。）
      - **展开只在下一轮生效**，这是它与「一轮内工具集不变」相容的全部理由：展开记在
        `RunGuard.expandedToolCategories`（`dispatchTool` 里 `noteToolCategoryExpansion` 写、
        下一次递归 runLoop 读），而且**只做加法**——模型已宣布要调的工具永远不会消失。
        与 `widenDocKindAfterDocumentSwitch` 是同一种「只放宽」的改写。
      - **当轮就能用 XML 调**：没下发规格的工具仍然登记着，`XmlToolCallParser` 按名字解析注册表。
        `list_tools` 的描述必须把这条说清楚，否则模型查完目录直接原生调用 → "Tool not found"
        → 转头告诉用户这个功能不存在（dev-board#396 那次 OCR 事故的形状）。
      - **三条安全性质**，缺一条就会变成静默的能力丢失：`categoryOf` 是**全函数**（认不出落 `misc`，
        `list_tools()` 一定列得出来，新增工具不改策略类也在目录里）；`list_tools` 自己恒在核心集；
        **skill 已经裁过就不再裁**（判据在编排器：`skillRouter.visibleTools` 返回的集合比候选集小即视为已裁）。
      - **核心集按「通用段 + 各宿主段」写成一份扁平清单**（dev-board#1064 第二步 + 审计 T-18）。
        通用段清单 21 个（含仅 Office 可见的 ref_list / ref_read；其余宿主仍是 19 个）：list_tools / use_skill / todo_write / ask_user / dispatch_subtask / doc_list_project_files /
        search_project_files / search_project_content / extract_file_text / write_docx / create_folder /
        move_files_batch / move_to_trash / query_memory / save_memory / law_search / get_law_article /
        search_web / browse_url；docx 段 15 个（doc_open_file / doc_get_document_text / doc_find_text /
        doc_get_cursor_context / doc_get_clauses / doc_audit_structure / doc_find_replace / doc_replace_at_anchor /
        doc_insert_at_cursor / doc_start_stream / doc_insert_table / doc_apply_standard_format / doc_add_comment /
        doc_undo / doc_restore_checkpoint）；xlsx 段 5（sheet_create_file / get_overview / read_range /
        write_cells / find_replace）；pptx 段 5（slide_get_overview / get_page / set_shape_text / replace_text /
        add_page）；Word 窗格 7（office_get_text / search / insert_text / replace_text / replace_batch /
        add_comment / pass_step）；Excel 窗格 5（office_excel_get_overview / get_range / set_values / search /
        replace）；PowerPoint 窗格 4（office_ppt_get_slides / replace_text / format_text / add_slide）。
        别家宿主的段由上游能力闸与活跃文档闸整段裁掉，所以 docx 会话实际是 19 + 15 + kind 无关的 sheet_create_file = 35。
        **移出核心集**（照常可经类目下发）：`read_document`（已只登记不下发）、`law_search_keyword`（legal）、
        `doc_get_outline` / `doc_get_paragraph` / `doc_replace_selection` / `doc_select_anchor` / `doc_select_paragraph`（edit）、
        `doc_get_comments`（revision）。**回到核心集**：`doc_restore_checkpoint`——Impress 上 `doc_undo` 是空操作，
        pptx 会话里它是唯一的后悔药（约 300 字符）。`doc_insert_table` 进核心集是因为活跃文档末位提醒点名要它
        「整表一次提交」，被点名的工具藏在目录里，弱模型会改成逐行写表把步数耗光。
        护栏：`corePerSessionIsSmallAndComplete`（每类会话 ≤40 个且各有读 + 找 + 写，T-18）、
        `everyCoreNameIsActuallyOffered`（核心集不许是只登记不下发的名字）、`findAndReadIsCompleteOutsideTheDesktopEditorToo`。
      - **核心集是一份集中清单而不是 `@ToolMeta` 上的布尔**：「算不算高频」不是工具自身属性，
        是一次横切取舍——要判断它得把四十个候选放在一起看覆盖面，散在三十四个文件里没人看得出
        「读一份合同」这条链断没断。清单与覆盖面断言都在 `ToolDisclosurePolicy(Test)`。
        **dev-board#1065 从核心集摘掉四个**：`doc_delete_text` 与 `doc_get_selection`（不再下发，见下文
        「永久不下发的工具」）、`doc_insert_under_heading`（「在某句前后插入」由 `doc_insert_at_cursor` 的
        anchorId + position 一步完成，它退到 edit 类目照常下发）、`doc_restore_checkpoint`（最后手段，
        退到 revision；常规纠错的 `doc_undo` 留在核心集）。docx 核心集 43 → 39 个。
      - **类目表（dev-board#1065 T-19 / T-20）**，按声明顺序匹配、第一个命中即归属（`ToolDisclosurePolicy.CATEGORIES`）：

        | 类目 | 收什么 |
        |---|---|
        | table | `doc_table_*`、`doc_insert_table` |
        | revision | 修订接受/拒绝、看批注 `doc_get_comments`、批注回复/解决/删除（`doc_restore_checkpoint` 也列在这里，但 #1064 第二步起它在核心集） |
        | evidence | 底稿关联、`evidence_verify`、`retrieve_evidence`、`dd_export`、`web_verify_import` |
        | template | 模板画像与模板库 |
        | edit | 定位 / 删改 / 按段落取改：`doc_goto` / `doc_collapse_cursor` / `doc_delete_selection` / `doc_redo` / `doc_modify_paragraph` / `doc_insert_under_heading` / `doc_select_anchor` / `doc_select_paragraph` / `doc_get_paragraph` / `doc_get_outline` / `doc_replace_selection`（后五个 #1064 第二步退出核心集后归这里）与几个只登记不下发的旧原语 |
        | files | 路径类文件原语、`text_*`、`doc_export_pdf` |
        | format | `doc_*` 剩下的（字符/段落格式、页面、页眉页脚、目录、脚注、图片、超链接） |
        | spreadsheet / slides / office / pdf / litigation / reference | 各自前缀（slides 含 `pptx_*`） |
        | memory | `memory_*`、`update_project_info` |
        | enterprise-data | `qichacha_*`、`tushare_query` |
        | legal / meeting / task | `law_*` / `meeting_*` / `task_*` |
        | tag | `tag_*`（文件标签不是事项，原先挂在 task） |
        | plugin / python | `plugin_dev_*` + `capability_*` / `run_python` |
        | plugin-tools | 运行期由插件 JAR 注册的工具（判定先于一切前缀规则，见下条） |
        | misc | 认不出的兜底（今天 3 个：`get_user_profile` / `get_project_context` / `get_conversation_summary`） |

        **顺序是契约**：`edit` 与 `files` 都点名了 `doc_*`，必须排在 `format` 的 `doc_` 通配之前，否则被它吃掉
        （`files` 整块挪到了 `format` 前面，就是为了 `doc_export_pdf`）。`list_tools` 的描述里每个类目名都要念到
        （`theCatalogDescriptionNamesEveryCategory` 守着）。
      - **plugin-tools 有关键词预放回**（会议/纪要/腾讯会议/逐字稿/转写/meeting minutes/tencent meeting/transcript）：首轮即可见 `tencent_meeting_action`。**腾讯会议双轨（V5 后）**：模型只看到 `meeting_list(source=recording|tencent|all, from?, to?, keyword?)` 与 `meeting_get_transcript(meetingId, source)`，路由在 `MeetingTools` 内：`source=tencent` 且插件已安装并启用（`ToolRegistry.tencentMeetingPluginActive()`）→ 经 `ToolRegistry.execute("tencent_meeting_action", …)` 调插件 `list`/`detail`（`detail` 是异步任务，工具内最多轮询 30s，仍未完成就把 jobId 交回模型让它用插件工具续查）；否则读内置同步表（`TencentMeetingTools.listSynced/transcript`）。内置表的数字 id 即使插件启用也读内置表，UUID key 缺省 source 时按腾讯会议处理。登录/同步/导出/自动同步这些插件专有动作仍只走 `tencent_meeting_action`。旧名 `meeting_list_recordings`/`tmeet_list_meetings`/`tmeet_get_transcript` 的兼容壳已于 V9 删除（调到时返回 renamed 错误，`ToolShimContractTest.V5_REMOVED`），不再有「插件启用就不下发 tmeet_*」的特判。内置 skill `meeting-recorder`/`tencent-meeting` 白名单改 `meeting_list`/`meeting_get_transcript`（tencent-meeting 仍保留 `tencent_meeting_action` 给专有动作）。回放 `cases-meeting.json`；真实模型矩阵 `scripts/eval/sentences/v5-meetings.json`（种子写内置表，不碰真实 tmeet 账号）`BuiltinSkillsTest.allowedToolsAreRealToolNames` 对 `tencent_meeting_action` 豁免（插件工具不在内置扫描内）。
      - **插件工具单独成类 `plugin-tools`（T-20）**：`ToolRegistry.pluginToolNames()` 是
        `PluginService.getPluginTools().keySet()` 的活视图（热加载后自动跟上），`ToolRegistry.init` 经
        `@Autowired(required = false)` 拿到 `ToolDisclosurePolicy` 后调 `setPluginToolNames(this::pluginToolNames)` 交进去。
        **方向不能反**：策略类不能注入 ToolRegistry（ToolRegistry → 工具组件 → ToolDiscoveryTools → 策略，成环）。
        手工 new 的 ToolRegistry（EvalHarness、各单测）没有这根线，视为没有插件工具，行为不变。来源抛异常一律按「不是插件工具」处理。
      - **声明式插件工具（manifest `tools[]` 带 `access`/`handler`…，规范 v2.13 §20，设计 `docs/plans/agent-app-control.md`）**：
        `ToolRegistry.declaredBindings()` 是第三种运行期来源（照抄 `PluginMcpService.bindings()`）：`PluginService.getDeclaredTools()` →
        `handler.type=service` 且插件启用/未撤销 → `ToolSpecification`（`inputSchema` 经 `PluginMcpSchema.object`，描述经 `PluginService.localize`，
        `userId/conversationId` 从 schema 摘掉）；`resolve` 返回 `RegisteredTool(bean=HostServiceRegistry, fromPlugin=true)`，
        `execute` 在 `executeDeclared` 里分发：**权限 = 工具 `permissions` ∪ 服务表要求的权限，必须都在 manifest.permissions 里，否则拒绝**；
        `userId` 恒取服务端 `ToolContext`，参数里的 `projectId` 只是目标项目，由 `HostServiceRegistry` 每次重核成员权限（读=成员，写=可写且非 CLIENT；
        update/delete 以任务所在项目为准）。`handler=jar` 仍走既有 JAR 路径；`connection`/`view` 校验放行但不注册（第 2/4 期）。
        披露与 ASK：`pluginToolNames()` 并入声明式工具名（落 `plugin-tools`）；声明的 `keywords`（含 `tencent_meeting_action` 这类 jar 条目）经
        `ToolDisclosurePolicy.setPluginToolKeywords(registry::declaredToolKeywords)` 动态命中 plugin-tools 预放回；ASK 模式放行
        `ASK_READ_TOOLS ∪ ToolRegistry.declaredReadToolNames()`（`AgentOrchestrator.askAllows`）；`CapabilityCatalog.accessOfDeclared` 以声明为准、不推断。
        回归 `PluginDeclaredToolsTest`、`HostServiceRegistryTest`。
        **发现（fix/plugin-tools-discovery）**：① `categoriesPutBackFor` 给 plugin-tools 计分时把 manifest keywords 算进去（原先只算静态表，恒 1 分，「插件」一词就能把它挤出前三）；② `ToolRegistry.declaredToolSearchTerms()`（工具名 → keywords + 插件名 + id，启用中）经 `ToolDisclosurePolicy.setPluginToolSearchTerms` 喂 `list_tools(query)`：haystack 并入这些词，且「查询词里含某个检索词（≥2 字）」也算命中（中文整句当一个词搜，如「应收账款」含「应收」）；skill 的 query 同理并入 triggers；③ `list_tools` 描述注明 `plugin（插件开发）`/`plugin-tools（已装插件的工具）`，展开 `plugin` 而没要 `plugin-tools` 时回执末尾点名已装插件的工具（tutorial 实测模型照「律所管理插件」字面展开 plugin、只见 capability_install 就劝用户去装）。回归 `OfficialPluginDeclaredToolsTest`（开发安装 .awd-dev / 广场安装两种落盘形态 × 律师问法）；真实模型句集 `scripts/eval/sentences/v8-plugin-tools.json`（`installPlugins` 让矩阵实例装上 lawfirm-management）。
      - **开关关着时连 `list_tools` 自己都不下发**（`ToolDiscoveryTools.isAvailable()`）：
        模型手上已是全集，再挂个目录只会每轮白付约一千字符。**例外是 ②b 活跃文档类目裁剪**（dev-board#1064，
        默认开）：它开着时目录工具进程级可用，由编排器按「本轮藏没藏东西」决定下不下发（`dropIdleCatalog`）。
      - **与 ②b 的关系**：两者共用 `expandedToolCategories` 这一份放回集与 `list_tools` 这一个入口，
        ②b 只是把「核心集」换成了「除隐藏类目外的全部」。在 `discloseProgressively` 里的顺序是
        Jev 预选 → ②b 类目裁剪 → 核心集收窄（开关开着时）。任一开关单独关掉，另一个照常工作。
      - **为什么默认开（2026-09-29，dev-board#1064 第二步）**。09-22 那组 A/B 里「读文件总结 3 次 1 次不收尾」
        是默认关的全部理由；09-29 复查查清了它：无头后端没有 LOWA 编辑器，`doc_get_document_text` 必然等满
        编辑器桥 122 秒超时，**关掉披露照样复现**（09-29 诊断：LOWA 会话「读文件总结」披露关 5 次里 1 次、
        披露开 10 次里 3 次走到 `doc_open_file → doc_get_document_text(FAIL)`，每次 135~162 秒，最终都改走
        extract_file_text 完成），是测试环境的假象，不是披露造成的。同日隔离后端的真实模型矩阵（纯对话会话、
        合成保密协议、三类任务 × DeepSeek V4 Flash / Kimi K3 × 10 次，语义判据：T-B 要 task_create 成功，
        T-A / T-C 要真读了正文且答出是保密协议）：披露开 + 旧核心集 58/60，补上列文件工具后 60/60；
        它同时查出两个真缺陷——纯对话 / 任务窗格会话的核心集里没有「列项目文件」的工具（#1065 T-01 让
        `doc_list_project_files` 三档可见后自然解决），以及片段里「清单里没有就执行不了、不要去试」与目录规则打架
        （`toolDisclosureRule` 末条改读，见下文「system prompt 侧」）。
      - **最终代码上的真实模型矩阵（2026-09-29，隔离后端 + BYOK + 未连账户，合成保密协议，每次新建项目）**：

        | 会话 / 任务 | DeepSeek V4 Flash | Kimi K3 |
        |---|---|---|
        | 纯对话 T-A「读一下项目里的这份文件，三句话总结」 | 9/10，3 轮，首轮 15.6k | 10/10，3 轮，首轮 14.6k |
        | 纯对话 T-B「帮我创建一个事项…高优先级」 | 10/10，**2 轮**，首轮 16.7k | 10/10，**2 轮**，首轮 15.5k |
        | 纯对话 T-C「这是什么文件？」 | 10/10 收尾（8/10 读过正文），3 轮 | 9/10，3 轮 |
        | docx 会话首轮「这是什么文件？」（×3） | 25138 promptTokens / 38 个工具 | 23466 / 38 |

        **60 次里 list_tools 一次都没调**：T-B 在诊断时 20/20 要先 `list_tools(category=task)`（3 轮），
        关键词预放回之后 20/20 第一轮直接 task_create。docx 首轮对比 PR#1035（只开类目裁剪）：
        DeepSeek 37498 / 111 个工具 → 25138 / 38（-33.0%），Kimi 34063 / 111 → 23466 / 38（-31.1%）。
        没达标的 4 次是两类模型行为：先调 ask_user 反问「读哪一份」（2 次）、只调 doc_list_project_files
        按文件名作答不读正文（2 次）。同一构建、披露关的对照组里它们同样出现、频率不更低
        （DeepSeek T-A 20 次里反问 3 次、T-C 10 次里只看文件名 3 次；另 1 次是并发建项目撞唯一索引的既有问题），
        所以与披露无关；涉及的工具两种模式下都在下发集里。同一对照组首轮 promptTokens：开 15.6k / 关 23.0k（-32%）。
        完整表格随 dev-board#1064 第二步的 PR 描述附上。**没测的**：真实桌面 LOWA 编辑器里需要非核心类目
        （改格式、插表之外的表格操作、修订接受）的写入任务；Office / WPS 任务窗格的真实模型行为；已连账户的平台通道。
        **结构性代价**：任务要用一个非核心类目、而关键词没猜到时，多一轮 `list_tools`（DeepSeek 常常先
        `list_tools()` 再 `list_tools(category)`，是两轮），且展开之后那一轮工具集变了、**提示缓存整段失效一次**。
        接受它，是因为每一轮都省下的那一大块规格（上表六到七成）远大于偶尔多付的这一两轮；起跑时的关键词 / skill
        预放回就是为了把这笔代价压到最少。
      - **system prompt 侧**：`ContextAssemblerService.toolDisclosureRule` 在披露开着（或类目裁剪生效）时注入
        「## 工具目录」段，末条把片段与基底 prompt 里「工具清单里没有的就是这台客户端 / 机器执行不了的」
        改读成「连 `list_tools()` 也列不出来的」——`tools-none.md` / `tools-office-*.md` 与 run_python 一节都有那句话，
        清单只是子集时它照字面读就是叫模型别去查目录。这一段排在片段之后（末位赢），中英两版同步，
        护栏 `toolCatalogRuleOverridesTheFragmentsNotInYourListSentence`。**ASK 模式不注入**（那个模式不下发
        list_tools；披露默认开之后不排除 ASK，每个 ASK 会话都会被教一个用不了的工具，护栏 `askModeNeverGetsTheCatalogRule`）。
      - **回放评测跟生产默认走**：`EvalCase.progressiveDisclosure` 改成 `Boolean`，缺省 null = 生产默认（开），
        `-Dai.tools.progressive-disclosure.enabled=false` 把缺省的用例整套切到「下发全集」重跑；**显式写了就钉死**
        （两个全局 -D 都不再影响它），写了 `docSessionCategoryTrim` 的用例缺省也按生产默认（开）。
        翻默认时钉成 `false` 的 8 条（title 里写明了为什么）：`cases-capability-prompt` 3 条（断言的是能力闸下的
        全集：pdf_inspect / pdf_highlight / ref_list / text_write_file 首轮可见）、`cases-skill` 的
        `skill-not-triggered-behavior-preserved`（断言「skill 不命中就不裁」时的全集，含 pptx_generate）、
        `cases-doc-session-trim` 3 条（`doc-trim-what-is-this-file` / `doc-trim-edit-paragraph-keeps-editing-surface`
        断言的是类目裁剪单独开着时留下哪些类目；`no-doc-session-does-not-offer-idle-catalog` 断言的「什么都没藏就不下发
        目录」只在披露关着时成立）。钉成 `true` 的是 `cases-tool-disclosure` 全部 6 条（新增 3 条：纯对话 / Word 窗格
        问「这是什么文件？」不查目录就列出并读全文、「帮我创建一个事项」起跑时关键词预放回 task 第一轮直接 task_create——
        这一条在还原「预放回只在类目裁剪时做」之后转红，已实测）。另有两条改了输入措辞而非断言：
        `disclosure-catalog-lookup-brings-the-category-back-next-round`（原句「表格…标准格式」会被新关键词预放回
        table / format，本用例验的是「查目录 → 下一轮回来」这条链，改成「那张表按律所标准重排」）与
        `disclosure-xml-fallback-can-call-an-undisclosed-tool-in-the-same-turn`（「表格」→「那张表」）。
        三种模式都要绿：默认（开）、`-Dai.tools.progressive-disclosure.enabled=false`、
        `-Dai.tools.doc-session-category-trim.enabled=false`。
      - 护栏：`ToolDisclosurePolicyTest`（21 条）+ `ToolSchemaBudgetTest.productionDefaultDocxShipsTheCoreSetOnly`
        + `cases-tool-disclosure.json`（6 例）+ `ContextAssemblerServiceTest` 的四条 prompt 段断言。
        验证命令：`mvn test -Dtest='ToolDisclosurePolicyTest,ToolSchemaBudgetTest,ContextAssemblerServiceTest,OrchestratorReplayEvalTest,*ToolDecision*'`，
        再各跑一次 `-Dtest=OrchestratorReplayEvalTest -Dai.tools.progressive-disclosure.enabled=false` 与
        `-Dtest=OrchestratorReplayEvalTest -Dai.tools.doc-session-category-trim.enabled=false`。
