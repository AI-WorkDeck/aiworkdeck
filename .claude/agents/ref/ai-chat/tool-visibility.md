# ai-chat / 工具可见性：客户端、文档类型、skill 与运行期

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。五层闸里的 ②b（活跃文档类目裁剪）与 ⑤（渐进披露）在 `tool-disclosure.md`。

- **工具可见性是五层闸（外加两道子闸 ①b / ②b），判据分别在不同地方**（改任一层前先分清是哪一层）：
  ① **会话客户端能力**（`ClientCapabilityService.isToolVisible`）：LOWA 会话只见 doc_/sheet_/slide_，
     Office 插件会话只见 office_* 且按宿主 Word/Excel/PowerPoint 再分，none 两者皆无；
     **唯一的例外是纯后端的权威清单 `doc_list_project_files`**（`ClientCapabilityService.BACKEND_ONLY_DOC_TOOLS`，
     dev-board#1065 审计 T-01）：它只查 project_file 表、不经编辑器桥，三档会话都可见（LOWA 照旧过活跃文档类型闸，
     它本来就在 `KIND_AGNOSTIC_LOWA_TOOLS` 里；声明层 `requiresHost` 仍叠在前面）。**开例外而不是改名**：
     这个名字被十来个工具描述与多份提示片段引用、还写在老会话执行日志里，改名要么留别名（别名表应当一直是空表）、
     要么让那些引用同一刻全部失效。其余 doc_* 在 Office/none 会话里照旧不可见（`ClientCapabilityServiceTest` 钉着）；
     **WEB 档（网页版工作台，W1，设计 readiness/w1/W1-design.md）是白名单，先于前缀链与声明层判定**：
     只放 `WebClientToolSurface.EDITOR_TOOLS`（= `EDITOR_EXECUTED_TOOLS` 网页 iframe LOWA 执行的 Writer doc_* ∪
     `HOST_HANDLED_TOOLS` 桌面由宿主页处理的 `doc_open_file`/`doc_start_stream`/`doc_restore_checkpoint`，网页客户端 P5 自建宿主处理器；
     两者都过活跃文档类型闸）与 `BACKEND_TOOLS`（纯后端，含 `doc_list_project_files`/`doc_list_evidence`），`DENIED_TOOLS` + `DENIED_PREFIXES`（office_/ref_/sheet_/slide_/pptx_/litigation_/version_/
     plugin_dev_/capability_）一律不可见；名单外的名字只可能是插件/MCP 工具，仅当所属插件 manifest `hosts` 含 `"web"`
     （`PluginService.supportsWebClient`，由 `ToolRegistry.init` 推入 `setWebPluginToolPredicate`）才放行，用户自配 MCP 永不。
     **新增内置工具必须在 `WebClientToolSurface` 归类**，`ClientCapabilityWebSurfaceTest` 枚举真实注册表、没归类就红。
     **编辑器执行工具 ⊆ 网页执行器能力**：`ClientCapabilityWebEditorActionsTest` 把每个 `EDITOR_EXECUTED_TOOLS` 映射到它发出的编辑器 action
     （`EMITTED_ACTIONS`，与源码扫描对拍），对拍 `backend/src/test/resources/web-client/editor-capabilities.json`——官网仓
     `web-workbench/src/editor-capabilities.json` 的副本，钉在测试里的 `PINNED_WEBSITE_COMMIT`/`PINNED_CORE_COMMIT`/`PINNED_ENGINE`。
     官网 vendor 追版后按测试类注释里的 `gh api … -H 'Accept: application/vnd.github.raw'` 命令刷新副本并改这三个常量；
     改了工具发出的 action 要同步 `EMITTED_ACTIONS`，新 action 不在清单里就追平官网 vendor 或把工具移出 WEB 白名单。
     **网页会话不许回落到 LOWA**：Origin ∈ `security.cors.web-origins`（chat/connect）或 `X-Client-Instance` 以 `web-` 开头（connect）
     → `markWebClient` 把会话钉在 WEB（之后声明 lowa/未知/漏带都不放宽，未登记时也按 WEB 兜底），chat 把 `clientCapability:"web"`
     写回请求体，inbox 重启回放同样是 web。片段 `prompts/tools-web(.en).md`（只教白名单工具 + 网页边界）。
     网页会话每用户最多 `AgentOrchestrator.WEB_ACTIVE_RUNS_PER_USER`=3 个活跃轮次，超出的留在 inbox pending（回执 runId=null，不报错），
     任一网页轮次收尾（`endRun`/`endRunAndDrain`）后在 `web-run-admission` 线程按序接纳（异步：不在本会话锁里拿别的会话锁）。
     回归 `ClientCapabilityWebSurfaceTest`、`ClientCapabilityServiceTest`、`AiAgentControllerTest`、`AgentOrchestratorInboxTest#webRuns*`、`CorsPreflightHeadersTest`；
  ①b **工具自报的宿主依赖**（dev-board#799，`@ToolMeta.requiresHost = NONE|LOWA|OFFICE`）：
     叠在前缀链**之上**的声明层，**只收窄、绝不放宽**（两层都通过才可见）。前缀链是既有公开契约、
     一行没动；无前缀的工具从此自己声明，不再往 `ClientCapabilityService` 里塞名字清单。
     **判据是收尾经不经 `EditorBridgeService` 的四个文档级 UI 指令**——`sendOpenFileAction` /
     `sendReloadFileAction` / `sendTextReloadFileAction` / `sendPptConfigAction`，这四条都指名
     一份文档、要求桌面前端把它打开或重载。`sendRefreshFilesAction`（刷文件树）与
     `sendComponentRequiredAction`（引导下载组件）**刻意不算**：它们是环境通知不是交付物，
     按它们判会把 `write_docx` / `create_folder` 一并锁进 LOWA，Office 会话里连新建文件都做不了。
     今天声明 LOWA 的 22 个：`pptx_open_file` / `pptx_generate` / `pptx_apply_format` /
     `litigation_render` / `litigation_timeline_render` / `pdf_to_word` / `pdf_highlight` /
     `pdf_annotate` / `pdf_redact` / `pdf_replace_text` / `text_write_file` / `text_find_replace`，
     外加 dev-board#1065 T-10 的**管线前置步骤**九个与 T-25 的 `doc_export_pdf`。
     **判据的延伸（T-10）：一个工具唯一的用途是给某个已声明 LOWA 的工具供料，它也声明 LOWA**——
     `litigation_reference` / `litigation_checkpoint`（供 litigation_render）、`litigation_timeline_start` /
     `litigation_timeline_step`（供 litigation_timeline_render）、`pptx_generate_outline` / `pptx_refine_outline` /
     `pptx_check_service` / `pptx_get_project_pages` / `pptx_export_editable`（后两个要的 serviceProjectId
     只能来自 pptx_generate）。不这样的话模型在任务窗格里陪用户走完三轮确认，走到出图那一步工具消失。
     这一组不发那四个 send，所以不在绊线里，只靠 `ToolDeclarationContractTest` 的逐名清单钉住。
     **代价是真的**：后两族（pdf_* 与 text_*）的写入本身是纯服务端的，声明 LOWA 等于在
     Office/none 会话里一并收走那份能力——这是按审计口径做的取舍（那些会话里用户既没有文件树
     也没有预览，拿不到结果，而工具还在承诺「编辑器会重载」），不是顺手扩大的。
     **只读面没动**：`pdf_inspect` / `pptx_inspect_format` 在任务窗格会话里照常可见——收窄的是「改」不是「读」；
     fileId 从三档都可见的 `doc_list_project_files` 拿（按类型的 `pdf_list_files` / `pptx_list_files` 自 dev-board#1065 起只登记不下发）。
     声明清单与「谁在发那四个 send」的绊线都在 `ToolDeclarationContractTest`（逐名钉住 + 扫源码对拍）。
  ② **活跃文档类型**（dev-board#729 ①，同一个方法的三参重载 + `visibleForDocKind`）：
     docx 隐藏全部 slide_* 与除 `sheet_create_file` 外的 sheet_*；xlsx/pptx 反过来隐藏 doc_*，
     但 `KIND_AGNOSTIC_LOWA_TOOLS` 里的**六个工具永远保留**——判据是
     「这个工具的效果不依赖活跃文档的类型」，两类：
     **纯后端**（不经 `executeEditorCommand`）的 doc_list_project_files / doc_open_file /
     doc_search_related_docs / doc_restore_checkpoint（裁掉它们 xlsx 会话就再也打不开 Word 文档、
     Calc/Impress 也没有后悔药了）；**「新建并打开一份新文档」**的 sheet_create_file 与
     doc_start_stream（作用在新建出来的那份文件上，不是活跃文档）。
     **判不准一律倒向全集**：kind 为 null / 空 / "text" / 未知值都不裁。
     另有一张**按类型逐个放行**的小表 `EXTRA_DOC_KINDS_BY_TOOL`（dev-board#799）：
     `doc_undo` / `doc_redo` **只放给 xlsx，不放给 pptx**。审计（A3/B-03）主张两类都放，
     理由是「Calc 与 Impress 都没有修订痕迹、撤销是仅剩的细粒度安全网，而这两个工具只是
     `executeEditorCommand("undo")`、与文档类型无关」——前半句对，后半句只对一半。
     lowa-e2e 真引擎逐条验过（`frontend/tests/lowa-e2e/undo-redo-kinds.mjs`，**判据是回读
     文档内容而不是返回值**）：Calc 上 `sheet_write_cells` 之后 undo 真的把 A1 改回原值、
     redo 再回到新值；**Impress 上 undo 返回 `{"success":false,"undone":0,"message":"nothing to undo"}`，
     内容一个字没变**——Impress 的写入原语全是 UNO API 直写（`shape.getText().setString()` /
     `XDrawPages.insertNewByIndex()`），这条路在本引擎上一条撤销条目都不记，直接调 `um.undo()`
     抛 `EmptyUndoStackException`。差别在引擎模块，不在 worker 的 `undoStep`。
     更糟的是 `slide_add_page` 内部「insertNewByIndex（不记）+ `.uno:MovePageUp/Down`（记）」
     只有后半段进撤销栈，撤一次可能把插页撤成「新页留在错位置」的半成品。
     引擎哪天记了撤销栈，那条 e2e 用例会先红——它锁的就是今天这个现状。
  ③ **skill 白名单**（`SkillRouter.visibleTools(runId, …)`）+ 记忆工具兜底，见上文 skill 一节。
     **裁不裁是 skill 自愿声明的**（dev-board#799，审计 A2）：skill.yml 的
     `tool_policy: passthrough | restrict`，**缺省 passthrough = 不裁**。改之前裁剪与否只看
     `allowed_tools` 有没有内容，而它的缺省是空 ArrayList——于是「本身不带工具」的 skill
     （`desensitize` / `text-to-speech`，作用是把用户引导去左栏面板）一旦被触发词命中，
     整轮工具从一百多个塌缩成 base-tools ∪ 编排类工具十来个、`doc_*` 全部消失，模型只能回
     「我无法修改文档」；`text-to-speech` 还是 `enabled_by_default: true`。误配置回退救不了它：
     那条判据是「filtered 里是不是只剩编排类工具」，而 base-tools 的三个恰好让它为假。
     **多个 skill 同时生效时，任一 passthrough 就整轮不裁**——收窄必须全体同意，否则裁掉的
     正是那个 skill 没机会用白名单申报的能力。`restrict` 却没写 `allowed_tools` 同样按
     passthrough 兜（加载期 warn）。八个自带 skill 里六个显式写了 `restrict`（= 保持现状），
     `desensitize` / `text-to-speech` 不写（= 本次要修的那两个）。
     **`restrict` 的 skill 白名单必须含编辑面**（dev-board#818，2026-09-22 已修）：
     `meeting-recorder`（默认开、触发词「会议纪要」很宽）与 `listing-pathway`（触发词含
     IPO/VIE/SPAC）的白名单里一个 `doc_*` / `office_*` 都没有，命中即失去全部编辑能力——
     与 A2 同一形态，只是清单非空所以更隐蔽。两件事一起做的：白名单补读写基本面（两族都列，
     `ClientCapabilityService` 按会话只放行一族）+ 触发词收紧（短词换短语，且
     `SkillRouter.containsTrigger` 现在对拉丁串两端要求整词，「VIPO」「IPOS」不再命中 `IPO`）。
     `skill-listing-pathway-trigger-trim-xml` 仍断言裁剪发生，判据换成「`doc_open_file` /
     `doc_start_stream` / `doc_apply_standard_format` 仍在白名单外」；新增
     `skill-meeting-recorder-doc-editing-surface-visible` 与
     `skill-listing-pathway-office-editing-surface-visible` 各守一族（后者靠用例新字段
     `clientCapability: office` 让 `EvalHarness` 登记 Word 任务窗格会话）。详见 ref/plugin-system/skill-tool-policy.md。
  ④ **运行期可用性**（dev-board#750）：账户没连时那些必然回「尚未连接 AI WorkDeck 账户」的工具不下发。
     判据链是 `AgentToolComponent.currentlyUnusableTools()` → `ToolRegistry.unusableToolNames()`
     → 起跑时存进 `RunGuard.unusableTools` → **在编排器里**做最后一道过滤（与 skill 白名单、
     ASK 只读记忆工具同一处；**刻意不放进 ToolRegistry**：那里多一个重载会让只 stub 了旧重载的
     Mockito 测试静默拿到空工具集，本次就踩了两个）。
     与 `isAvailable()` 的分工：那个是**组件级**的（新轮读取短缓存，如本机 Docker 是否可用），
     这个是**运行期**的（账户随时可连可断）；粒度也不同，这个按工具名——同一组件里常常一半要账户、
     一半是纯本地的（`WebTools` 的 search_web 要、browse_url 不要；`LegalTools` 的 law_* 要、
     read_document 不要），**连坐的表现是「模型以为它连文件都读不了」**。
     受影响的只有三个组件共 8 个工具（真机实测：200 → 192）：`search_web`（SEARCH）、`law_search` / `law_search_keyword` /
     `law_recognition` / `get_law_article`（PKULAW）、`qichacha_query` / `qichacha_ipr`（QICHACHA）、
     `tushare_query`（TUSHARE）。判据 `ExternalServiceAvailability.usable(service)`
     **只判「平台档 + 没连账户」这一种**，BYOK/LOCAL 档与判不出来的一律当可用——
     藏掉一个能用的工具比失败一次严重得多。云后端 `resolve()` 恒不返回 PLATFORM，这道闸天然空转。
     **一轮内不变**：与 activeDocKind 同一条契约，而且这一个连中途放宽的口子都没有。
  - **为什么值得做②**：工具规格**每一轮都要重发**，一条消息跑三五个往返就付三五遍。
    本机实测 202 个工具 59045 prompt token / 首轮 26.4s，裁到 16 个 18854 token / 6.1s；
    本仓离线实测（`ToolSchemaBudgetTest`）docx 省 27.6%、xlsx 省 38.8%、pptx 省 39.7% 的 schema 体量
    （dev-board#810 摘掉服务端注入与弃用参数后重测；改动前分别是 26.7% / 37.8% / 38.8%）。
    ①b 的收益全在**换一类客户端**那一档（同测试的第三个用例，dev-board#799 实测）：
    Word 任务窗格 127 个 / 56435 字符 → 114 个 / 48880 字符；Excel 117 → 104；
    PowerPoint 105 → 92；纯对话（none）87 → 74。LOWA 全集 200 → 198（少的两个是 offerToModel=false）。
  - **一轮内工具集必须不变**：kind 在 `beginRun` 时算一次存进 `RunGuard.activeDocKind`，
    runLoop 每次递归都读同一个值。每轮重算的话，模型上一轮已经宣布要调的工具这一轮可能就没了，
    通道直接 400。**改写点只有 `dispatchTool` 里的两处，且都只放宽不收窄**：
    `doc_open_file` 切到不同类型（`widenDocKindIfTypeChanged`，类型读不出来也算变了）；
    `sheet_create_file` / `doc_start_stream` 成功建了别类型的文档
    （`widenDocKindAfterDocumentSwitch`，表在 `NEW_DOCUMENT_TOOL_KINDS`）。
    第二处是**必须的**：Word 会话里 `sheet_create_file` 建了张表，接下来填内容的
    `sheet_write_cells` 还被裁着——第一步做成了、第二步没有工具可用，是最坏的一种半途而废。
    新增任何「会换掉活跃文档」的工具都要进这两处之一。
  - **只裁 spec，不裁 resolve/execute**（与 `AgentToolComponent.isAvailable()` 同口径）：
    模型看不见即不会试，万一经 XML 兜底路径调到了被裁的工具，拿到的是工具自己那句可行动的
    错误（"当前打开的不是电子表格…"），远好过 "Tool not found"。
  - 判文档类型的**单一判据**是 `ContextAssemblerService.lowaDocKind(ContextItem)` /
    `lowaDocKindOf(fileType, fileName)`（prompt 文案与工具白名单必须同源，各写一份的表现是
    「提醒说这是表格、下发的却是 Writer 工具集」，两边都不报错）。
  - 回放护栏 `cases-tool-visibility.json`（5 例，起跑时的裁剪）+ `cases-tool-visibility-widening.json`
    （3 例，中途放回全集；用 `expect.offeredToolsExcludeFirstCall` / `offeredToolsIncludeLastCall`
    这对**逐轮**断言——全轮次的 `offeredToolsExclude` 在这种形态下必然自相矛盾）
    + `ClientCapabilityDocKindTest` + `ToolSchemaBudgetTest`。
    **`RealToolBeans` 的清单必须齐全**：CheckpointTools 与 SlideEditTools 长期漏列，
    于是针对它们的 `offeredToolsExclude` 全是空断言（工具名没注册，排除断言恒过）——
    已于 dev-board#729 补齐，`EvalToolBeanParityTest.KNOWN_MISSING` 现在是空集，别再往里加名字。
- **组件级可用性闸（dev-board#396/#1388）**：`AgentToolComponent.isAvailable()`（default true）。所有 eligible 规格保留登记，`ToolRegistry.getAllSpecifications()` 在每轮读取时按组件当前状态过滤，同一组件每轮只查一次；`offerToModel=false` 仍不下发，resolve/execute 仍可命中。`PythonTools` 检测 Docker CLI 与 daemon，探测最多 3 秒、输出 DISCARD、30 秒缓存；设置页 `refreshDockerStatus()` 强制重检。安装/启动 Docker 后无需重启后端即可恢复工具下发，真正执行使用探测同一可执行文件，不退回宿主 Python。护栏 `ToolRegistryAvailabilityTest` / `PythonToolsDockerGateTest` / `PythonToolsDockerProbeTest`。
- **永久不下发的工具（dev-board#799，审计 A15）**：`@ToolMeta(offerToModel = false)`。与
  `isAvailable()`（**组件级**，本机 Docker 当前是否可用）和 `currentlyUnusableTools()`（**运行期**，
  账户连没连）同一口径——**只裁 spec、不裁 resolve/execute**，但这一个是**永久的**：工具本身
  已经停用或者压根不该出现在律师面前，与环境无关，所以写成声明而不是每次现算。
  最早的两个使用者：`delete_file`（永久停用，实现就是一句拒绝；每轮白付一份 schema，而且用户说
  「把这个文件删掉」时模型会先调一次再转述拒绝，白烧一个往返）与 `doc_debug_revisions`
  （调试工具，与 `doc_list_revisions` 功能重合，不该进用户的过程卡）。
  dev-board#1065 又加了五个「同一件事的多余路径」：`doc_delete_text` / `doc_delete_match` /
  `doc_replace_nth_match`（T-14：删一句原先有八条路，这三条描述里没判据；删除一律走
  `doc_replace_at_anchor(anchorId, "")` 或 `doc_find_replace(…, "")`，两者描述里都写了「传空字符串即删除」，
  lowa-e2e `anchor-insert-export-pdf.mjs` 真引擎验过删得掉）、`doc_get_selection`（T-15：被
  `doc_get_cursor_context` 覆盖）、`doc_set_selection`（T-15：用的是本仓禁止的整数字符偏移）。
  它们的 worker action 仍在 `PluginHostImpl.DOC_ACTIONS` 里给插件用，登记也保留。完整清单见
  `ToolDeclarationContractTest.EXPECTED_NOT_OFFERED`（逐名钉住 + 断言登记仍在）。
  **tool-system-v2 V3 已把上述全部 22 个长期隐藏工具整个删除**（不再登记，XML 兜底调到会得到「Tool not found」）：
  `doc_get_selection` / `doc_set_selection` / `doc_replace_nth_match` / `doc_delete_match` / `doc_delete_text` /
  `doc_search_related_docs` / `doc_debug_revisions` / `scan_files` / `delete_file` / `move_file` / `read_document` /
  `get_user_profile` / `get_project_context` / `search_knowledge_base` / `deep_search` / `get_conversation_summary` /
  `pdf_list_files` / `pptx_list_files` / `pptx_search_files` / `pptx_open_file` / `pptx_apply_format` / `pptx_edit_page`。
  现在 `EXPECTED_NOT_OFFERED` 是空集，`ToolDeclarationContractTest.deletedHiddenToolsAreGone` 钉住「不再有 @Tool 方法」；
  回放用例里原来写在 `offeredToolsExclude` 的它们改写进 `expect.toolsNotRegistered`（断言真实工具 bean 里没有该 @Tool）。
  **例外：`LegalTools.read_document` 的 Java 方法保留**（只去掉 `@Tool`/`@ToolMeta`），上下文组装的附件与活跃文档注入、
  `run_python` 的 default_api 仍直接调它；评测里别再脚本化调这些名字。worker 的 set_selection / replace_nth_match /
  delete_match / delete_text action 仍在 `PluginHostImpl.DOC_ACTIONS` 给插件用。
  **skill 白名单放不回 `offerToModel = false` 的工具**（T-26 核实）：`SkillRouter.visibleTools` 只在
  `getAllSpecifications` 给出的候选集里挑，而候选集来自 `builtinSpecifications`，这类工具在注册时就没进去。
  所以「先藏起来、命中某个 skill 再放出来」这条路走不通——要做只能另开机制。开发者向的
  `capability_*` / `plugin_dev_*` 因此仍然下发（开着文档的会话里靠 ②b 的 plugin 类目裁剪藏掉），
  `plugin-dev`（restrict）的白名单把六个都列上，命中时一个不少；`contract-review` 白名单里的
  `doc_replace_nth_match` / `doc_delete_match` 已摘掉（列着也放不回来）。
