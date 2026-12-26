# ai-chat / AI 产出文档、等待组件与落点

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## AI 项目版本操作（2026-10-26，dev-board#1498）

`VersionTools` 提供 `version_status/history/changes/commit/pull/restore`，独立 `version` 类目，均要求工作台 LOWA 宿主，不要求打开某份文档；Office/none 不可调用，ASK 仅放行状态、历史和变更清单。身份取 `ProjectContextHolder`，不可由模型指定另一项目或用户；客户不可读取版本历史，写动作仍经过既有成员权限与版本接口。`version_changes` 返回路径及增删改类型，不是正文差异；磁盘清单不代表编辑器未保存缓冲。历史可选 `includeAuto`，让 AI 找回恢复前自动保留的工作。

写工具经 `VersionToolActionService` 创建绑定项目、用户、会话、SSE 代次和本轮令牌的一次性操作；`project_version_action` 同步桥由工作台保存所有受支持编辑器、领取执行、重载后回执。`/api/ai/agent/version-action/state` 和 `/execute` 仅接受服务端操作 ID，参数已在服务端固定。重复领取返回在途状态或已完成结果；停止、换轮、超时和旧连接不能开始未执行动作，已开始动作须对账，不能因缺回执重复提交。

AI 自动合并续步也用同一操作的 `/merge`、`/merge-file` 与独立 `stepId` 回执，不能直接调用普通 UI 的写接口后用原提交的终态解锁编辑器。续步在原仓库锁内再次核对本轮有效、权限、同一冲突及 AUTO 分类；最终只允许所有路径已 MERGED 的收尾。`state?stepId=...` 查询指定续步，丢包只查询，不重发。前端入队时捕获固定守卫；停止的冲突身份暂停到显式重试，后台轮询不得把它重新排为自动合并。

恢复必须使用历史列表里核实的完整版本编号，范围是整个项目；沿既有 `revertTo` 先保留当前工作、再追加恢复记录。提交、云端同步与编辑器刷新分别报告；自动合并复用现有 AUTO 流程，有内容取舍的冲突交版本面板，不自动选择一方。项目版本工具不标记单文档 `MODIFIED`，避免误触发活动文档检查点。

按用户要求参考成熟 Git/gh 工作流：可解析状态与分支信息（[git status](https://git-scm.com/docs/git-status)）、取回后集成（[git pull](https://git-scm.com/docs/git-pull)）、明确恢复来源和范围（[git restore](https://git-scm.com/docs/git-restore)）。[gh repo sync](https://cli.github.com/manual/gh_repo_sync) 的普通同步和强制重置是不同动作，本工具不把失败自动升级为强制覆盖。底层仍使用项目既有 JGit/对象过滤/文件树清单，借鉴操作语义，不另造提交或合并算法。

## 文档流式写入后的书面汇报（dev-board#1392，2026-10-21）

正常结束的文档正文流若确有正文、却缺少非空 `<final>`，`AgentOrchestrator` 补一次 `documentSummaryOnly` 回合：不下发工具，输出先缓冲验证，再统一发为聊天 final；原生或 XML 工具、协议产物与截断输出不执行，改发未能生成完整说明的提示。错误不重试总结；原取消、提问、审批与正文截断分支优先。标志随重启快照保存，新插话清除。服务端发出正文不代表编辑器保存/回读成功，汇报提示保留该证据边界。汇报回合仍不可用（空白、两次都是工具调用、截断、带标记）时改发事实性兜底（dev-board#2255，20 语种 `SUMMARY_FALLBACK`）：只说确定的事——正文发往了哪份文档（后端只知道已发出，不知道编辑器已写入）、AI 没有生成修改说明、请浏览全文核对，保存情况以编辑器自己的保存状态为准；也不声称已回读。只重试一次，不加第三次调用。
**「已保存」只在能证明时说（dev-board#2262，方案 A）**：落盘时间不够（流式中途开始的导出可能在写完之后才落盘却不含最后几笔）。编辑器随每次保存上传 `editSession`+`editGen`（导出那一刻读的编辑代次；`editSession` 每次装载文档/每个 worker 新生成），随每个 AI 命令结果与 `doc_stream_end` 的冲刷回执上报同样两项。`EditorBridgeService.lastWriteMark(cid)` 记本轮最后一笔写入（`WriteMark`；命令发出/流式开始即记为未知，回执带代次才变已知，迟到回执不覆盖更新的写入，`clearForNewRun` 清掉）；`ProjectFileContentService.savedThrough(fileId, editSession, editGen)` 只认**完整**保存（失败、STALE_SAVE、分片未完都不记）。`AgentOrchestrator.summarySaveConfirmed`：活跃文件 + 同一 editSession 的已存代次 ≥ 最后写入代次才发 `SUMMARY_FALLBACK_SAVED`（20 语种），否则仍是中性文案；旧编辑器（无代次）、另一份文档、编辑器重启/重载前的会话、未到的回执一律中性。**有界等待**（`awaitSummarySave`，仅兜底路径，`summarySaveWaitMs`=20 s、每 200 ms 查一次）：轮次保持打开、不发 bubble_end，输入框照常可用（此时发送 = 对本轮插话）；保存覆盖即说「已保存」，到时仍中性。用户停止、有插话待处理、轮次被替换、页面 SSE 断开、回执已无可能证明（旧编辑器/冲刷失败，`EditorBridgeService.mayStillProveWrite`）立即结束等待。兜底文字落在本轮气泡、插话之前。内存态，后端重启后中性。local-core 内容协议（默认关）经 `X-AWD-Edit-Session`/`X-AWD-Edit-Gen` 头与 `LocalCoreContentHttp.onSavedEditGen`（`LocalCoreApplication.onReady` 接到同一个 `recordSavedEditGen`）接上。回归：`AgentOrchestratorDocumentSummaryTest`（saveCovering…/saveExportedBefore…/saveOfAnother…/saveFromAnEarlier…/noReceiptGeneration…）、`EditorBridgeServiceTest`、`FileContentCoordinationTest`、`LocalCoreContentHttpTest`、前端 `tests/project-home/save-edit-gen.test.mjs`。
等待覆盖保存期间（dev-board#2407）：后端先发 `save_wait {"waiting":true}`、结束时发 `{"waiting":false}`，`useAgentStream.saveWaiting` 让聊天区显示「正在确认文档已保存…」（`chat.saveWaiting`，20 语种），bubble_end/error/cancelled 时也清掉；已有覆盖保存时不发。流式收尾回执最多等 `EditorBridgeService.STREAM_END_RECEIPT_TIMEOUT_MS`（12 秒，页面自己的冲缓冲上限 10 秒加余量），不回的旧页面因此不会撑满 20 秒等待。

`useAgentStream` 在 `doc_stream_end` 先冲正文尾部缓冲、再解除正文抑制并删除临时占位；同轮提前来的 final 也删除占位，异步编辑器失败仍追加可见通知。`chatTimeline` 在占位删除后回退文本索引，防短总结落在旧位置。历史裸文档正文去重未在本次扩展；旧会话无 final 不会被自动补写。

验证：`AgentOrchestratorDocumentSummaryTest`、`AgentStreamHandlerDocumentFinalTest`、`frontend/tests/project-home/doc-stream-summary.test.mjs` 与 `frontend/tests/chat-presentation-ui/doc-stream-summary.mjs`（真实 ChatInterface + 合成 SSE）。现场与验收边界见 `docs/dev-notes/verification/2026-10-21-doc-stream-summary-1392.md`；未发正式包，不代表用户客户端实模复测。

## XML 兜底的流式正文与调用同条（dev-board#1971）

流式协议要正文在 doc_start_stream 之后的**下一轮**，可文字调用的模型（默认 Qwen 路由实录 2/2）常把 `<process><tool_code>doc_start_stream(…)</tool_code></process># 律师函…` 一口气写完：工具执行时正文已流进聊天，下一轮没有正文，文档留空，只剩「内容没有写进文档」提示。`AgentOrchestrator.writeBodyAfterStreamCall`：XML 分支里 doc_start_stream 成功且已进流式模式时，取该调用之后（`XmlToolCallParser.textAfterCall`）编辑器可见的文字（`AgentStreamHandler.editorVisible`，与编辑器流同一套隐藏标签），非空就作 `doc_stream_data` 补写并收流（`doc_stream_end wrote=true`），工具结果附 `DOC_STREAM_BODY_WRITTEN` 让模型只做简短汇报；没有正文时不动，照常等下一轮。回归 `AgentOrchestratorXmlStreamBodyTest`。

## 修订时点与交付边界（dev-board#1090/#1091，2026-09-30）

system prompt 的事实分级保留来源事实截止日，不凭系统当天或自填出具日外推后续状态；最终验证发生在最后一次实质修改之后。合同审查 skill 的范围/交付步骤约束不凭惯例代填正式出具日期、添加文书自身用途限制或出具者免责条款，并回读最终改动与相邻段落。此边界不限制用户已授权的合同交易条款审查。回归：`ContextAssemblerAskUserTest` 用真实组装器覆盖中英及澄清回答后的规则，`BuiltinSkillsTest` 核对中英 skill 加载；实模另验。

## 法律意见书技能路由（dev-board#1092，2026-09-30）

`legal-opinion-review` 独立于合同六遍清单：相关事实依据/缺口清单 → 正文与结论限定 → 来源时点 → 最终按清单回读。只审查不直接编辑，编辑范围与审查范围分开。`SkillRouter` 用本地规则在意见书主体命中后区分实质任务与纯机械编辑；并列错字/格式不排除实质审查，后置“仅限错字”限制修订，否定动作不当正向请求。不调用付费预选。当前自动匹配只读用户消息，未将 active filename 加入路由；通用“修订这个文档”仍需模型 `use_skill` 或手选。实质动词含 核查/核验/核对/排查/verify/cross-check（工作流卡片「法律意见书核查 · 底稿交叉核验与披露排查」自己的说法，漏了就点卡片也不激活，tutorial #146）；点内置工作流卡片时前端另把卡片的 skill id 随消息显式放进 `skillIds`（`ChatInterface.vue` 的 `pendingWorkflowSkillId`，草稿清空即作废；`useAgentStream` 把内置工作流的 manual 回执按 auto 展示），触发词只是兜底。`LegalOpinionSkillRoutingTest.everyBuiltinWorkflowCardPromptActivatesItsOwnSkill` 钉住中英四张卡片的默认句都命中自己的 skill。回归：`LegalOpinionSkillRoutingTest` 中英范围/否定/混合意图；`BuiltinSkillsTest` 校验真实工具名及 LOWA/Office 激活后的读取、编辑、澄清与计划工具。路由通过不等于事实核验质量通过，仍须真实模型验收。

## 意见书收尾补检（dev-board#1097，2026-09-30）

`OpinionCompletionCheck` + `AgentOrchestrator.runOpinionCompletionCheckOnce`：legal-opinion-review 生效且本轮**最初**用户指令过 `SkillRouter.requestsOpinionReview`（public static，同一判据无第二套）的 AGENT 轮正常完成时，服务端经 `SubAgentService.dispatch` 派**一次**固定只读 scope 的核验子任务（标志派发前置位，失败不重派），发现接回主助手核对后续一轮；skill 第 4 步已改为系统安排核验，主助手不再自行派同一种收尾核验。被新 run 取代或已取消时保守跳过（派发前后都查 isCurrentRun）；取消走 `handleCancellation`。目标绑定本轮最初活跃文档，子任务须先确认编辑器当前稿即目标，确认不了如实报未验证。用户指令（原指令 + 插话按序）只作范围数据；UX 局限：收尾前正文可能已流出，核验发现只在后续轮接回。回归：`AgentOrchestratorOpinionCompletionCheckTest`（真实编排器 + 脚本模型接线）。dev-board#1107：真机 0.51.3 复测仍出现「正文确定断言 + 仅加待核批注」，已强化 skill prompt 第 2/4 步（缺证时正文表述本身必须限定，批注不替代正文限定；缺证也不得反向得否定结论）与 `OpinionCompletionCheck` 的核验任务及接回消息（同规则，中英双语），测试断言生产注入消息与英文文案携带该规则。

补检目标绑定本轮最初活跃文件；无文件 ID 或已切到别的文件时不派发对子任务的付费核验，接回“未验证”让主助手定位并回读。LOWA 读取回执 `sourceFileId` 用于核对实际读取来源；不能靠文本相似度猜身份。原指令与后续插话按序保留，不截掉长指令尾部的范围限制。

dev-board#1107 后续完整来源探针发现：仅删“全部”仍保留无据交易关系，且把付款人误当作付款文件出具者。skill 第 2 步及补检接回规则改为：角色/关系无据时整条命题待核，或退回材料直接记载的最小事实；出具/签署归属须有明确署名、签章或原句支持，中英一致。`LegalOpinionSkillRoutingTest` 验实际技能注入，`AgentOrchestratorOpinionCompletionCheckTest` 验实际接回与只读核验提示；不改补检次数、模型或工具权限。一次完整合成来源、原始/当前草稿及固定发现的真实模型纠错复测修正了该样本残留；这是开发态生成探针，未验证自然请求取材、编辑保存或正式客户端 E2E，不代表总体通过率。

#1107 收尾（2026-10-01）：核验单位从“整句对一份文件”收紧为逐槽取证——复合命题拆成必要事实槽（主体角色/法律关系/标的/条件/时点各自独立），每槽须给出来源文件 ID 或名称 + 定位 + 原文引文及其能证明的最小事实；任一必要槽无直接证据即标「未找到」，不得用其他槽的有据合成整句有据；当前稿与对话自述只是待核命题、不填证据槽。`expectedOutput` 固定为逐槽短表契约；接回要求主助手对待核/冲突命题逐条明确处置（限定正文或保留待核），缺逐槽引文的发现按未验证自行回读。仍是一次有界只读核验，预算与 scope 不变。

## AI 新建文件的默认位置与拖拽（dev-board#1181）

产品内子代理透传父轮 defaultOutputFolderId，但不继承父技能 runId/披露状态。聊天新增文件拖拽须配对发既有 file-drag-start/end 信号；否则目录节点可接收，根空白/空树却不会显示或接收投放。

`pdf_to_word` 独立沿用源 PDF 的可见目录（省略 parentId），显式目录优先、0 明确根目录；目录解析在同轮转换幂等 key 之前完成。它不继承后来打开的参考文档目录。

`GeneratedFileLocation` 是新建落点策略；`ToolRegistry` 只对白名单
`write_file/write_docx/doc_start_stream（fileId 为空）/sheet_create_file/pptx_generate` 在反射绑定前解析目录。
显式正 folder ID 优先，`0` 明确表示根目录；省略/null 用本轮启动时从活跃文件查到的可见源目录，无有效源文件才回根。
`RunGuard.defaultOutputFolderId → ToolContext.defaultOutputFolderId` 固定此默认值，后续 `doc_open_file` 看参考材料不改变它。
只继承同项目、未删除、真实文件的父目录；隐藏 `.stagezone/__staging_area__` 及其后代不作为默认。
显式/已冻结目录已失效或跨项目时返回错误，不悄悄换位置；既有文件编辑、移动及 PDF 衍生工具不适用本策略。
目录先解析再进入工具，因此 `newDocxKey` 使用真正目的地；PPT 配置弹窗也拿到已解析目录。

`write_*`、新建流式 Word 和新建表格返回成功 JSON，`db_id` 是数据库身份，`file_path` 只输出项目内相对路径。
`file_change` 对此白名单仅从成功 JSON 的整数 db_id 查同项目有效文件，回传冲突改名后的真名/id，绝不按名字反查；事件另带 projectId。
聊天“新增”清单只有同项目且有真实 id 的项可拖：两种既有 MIME `application/x-checkba-file/text/checkba-file-json`
与 global fallback 都使用 `{fileId,projectId,name,fileType,source:'chat-generated'}`。旧历史缺 id/projectId 不可猜着拖。
FileTree 沿既有移动 API 处理落点；dragend 清理本来源 fallback，避免下一次拖错。
验证：`GeneratedFileLocationTest`、`AgentOrchestratorFileChangeTargetTest`、`generated-file-drag.test.mjs`、
`node frontend/tests/chat-presentation-ui/generated-files.mjs`（隔离 Chromium、真组件和原生拖拽，HTTP 合成，无模型调用）。

## 等待组件、编辑器启动中与同轮幂等（dev-board#1016 / #1017 / #1018，2026-09-29）

病灶：用户让 AI 精简一份带表格的 PDF。`pdf_to_word` 在版式级转换组件没装（或正在下载）时**一边弹 component_required、一边照做结构级转换并自动打开**（表格全丢）；模型对刚打开的 docx 调 doc_*，编辑器还在启动、秒回失败，三次后 `appendFailureNudge` 说「停止当前思路」，模型读成换路，改用 `write_docx` / `doc_start_stream` 各建一份（RENAME 加「 (n)」、打开失败的空文件不清理）→ 四份同名文档；组件装完前端又在生成中自动重发原消息，按插话处理，未执行的工具被回填「被用户打断」，整件事再做一遍。而结构级产出的 docx 还带着 PDF 文字层里的 U+0002，document.xml 非法、编辑器打不开（「卡在 95%」）。

- **pdf_to_word 新语义**（`PdfTools.pdf_to_word(fileId, parentId, allowStructuralFallback)`）：版式级失败时 ① `pptx-runtime` 未就绪（`isReady=false`，**含下载中**）→ 发 component_required，返回停止文案「PDF 转 Word 需要本机组件……已请用户确认下载……装好后会自动重新执行这一步。你现在不需要重复调用本工具，也不要改用文字提取或其它方式自行生成文档……本轮到此为止」（不以 Error 开头，不出现「稍后重试」，LangText 双语），**哪怕模型带了 allowStructuralFallback=true 也不降级**；② 组件已就绪、服务失败 → 不降级，返回 `Error: 版式级转换失败（原因≤200字）……表格与版式会丢失。请先……征得同意后，再带 allowStructuralFallback=true 调用`；③ 带 `allowStructuralFallback=true` 且组件就绪 → 才做结构级，返回里明写「原文的表格与版式已丢失」。判不出组件状态（isReady 抛异常）按未就绪处置。扫描件在 #1387 支持用户明确选择的云/本地续跑：本地依赖 `pptx-runtime` → `mineru-runtime` + `mineru-models`；缺失/失败时读取用户OCR偏好，未决定则发 `ocr_route_required` 选择卡（同一component停轮协议）。云路径走现有OcrService，全部页面成功才产Word；本地选择仍连续准备组件后自动继续。Python专用local端点不暗转云，旧包404可选择云端继续。见ref/utility-tools/ocr.md 的完整协议。`prompts/tools-lowa(.en).md` 那一行同步改了。
- **等待组件的编排器终态**：`EditorBridgeService.sendComponentRequiredAction` 发出后在该会话上记一个一次性标记；编排器在原生与 XML 两条工具循环里、每个工具执行完后调 `editorBridgeService.consumeComponentWait(conversationId)`，命中即 `stopForComponent`：同批后续工具不执行、流一句「这一步需要先安装本机组件……装好后会自动继续」、落库、`markRunState(FINISHED)`、`bubble_end {"status":"awaiting_input","reason":"component_required",...}`、关流、`endRun`，**不再调模型**。运行状态刻意记 FINISHED 而不是 AWAITING_INPUT：重连时 `run_state` 只带 status 不带 reason，记 AWAITING_INPUT 会让刷新后的前端把它当成反问（「等你回答」「待回答」）；在线前端靠 bubble_end 的 reason 判「不是反问」（`composables/awaitingInput.mjs` 的 `isUserQuestionAwaiting`）。续跑由前端在组件装好后重发原消息（生成中不重发，改挂「组件已就绪，继续」按钮）。覆盖全部发 component_required 的工具（PptxTools 三处、PdfTools 两处）——此前它们只靠文案让模型自觉停下。标记在 `clearForNewRun` 清掉。**新增任何「请用户下载组件」的工具必须走 `sendComponentRequiredAction`**，自己拼 client_action 就不会停轮。
- **EDITOR_BOOTING**（与 doc-editor 侧约定）：前端在编辑器仍在启动、等到上限仍未就绪时回 `sendEditorResult(conv, req, false, {error, code:"EDITOR_BOOTING", retryable:true}, error)`（`data` 里的 code，或 error 串里带着码，两处都认，`EditorBridgeService.isEditorBooting`）。桥回执统一换成 `editorBootingResultJson()`：`{"error": "编辑器仍在启动（文档还在加载），这一步没有执行。等它就绪后重试同一步即可；不要改用新建文件、生成副本或其它通道去完成同一件事。", "code": "EDITOR_BOOTING", "retryable": true}`，并撤掉整段插入去重登记（这一步确实没写）。编排器按 `EditorBridgeService.isEditorBootingOutput(result)`（只认 `"code":"EDITOR_BOOTING"` 键值形状，允许引号被转义，正文里碰巧出现这个词不算）判：**不计入 `consecutiveFailures`、不发收敛提示**（`appendFailureNudge(guard, result, success, retryableWait)`）；StuckDetector 仍记录（它是编辑器永远起不来时的唯一兜底），但首次干预换成专用提醒（`EDITOR_BOOTING_STUCK_PATTERN` → 「编辑器已连续多次仍在启动……再等一等重试同一步；如果一直起不来，就停下来如实告诉用户……不要改用新建文件」），二次检出照常 PAUSED。
- **appendFailureNudge 措辞**：普通失败连续 3 次的提示改为「先读失败原因：参数错了就改正参数重试同一步；确认这一步做不到，就输出 <final> 如实向用户说明……不要为了绕开失败改用新建文件、生成副本等其它通道去完成同一件事，也不要原样盲目重试」。**不许再写回「停止当前思路 / 换条路」**（`AgentOrchestratorEditorBootingAndComponentStopTest` 钉着）。
- **同轮幂等登记簿**（`EditorBridgeService.generatedThisRun`：conversationId → 目标键 → fileId，`clearForNewRun` 清空，与 #464 整段插入去重闸同一作用域，即「一条用户消息 = 一轮」）。目标键：`newDocxKey(parentId, fileName)`（`docx|<parentId 或 root>|<小写文件名，补 .docx>`，write_docx 与 doc_start_stream **共用**）、`pdfToWordKey(sourceFileId, parentId)`。同轮第二次命中且那份文件仍在（`findFile` 非空且未软删）→ 返回 `reusedGeneratedMessage`「本轮已生成过这份文档『X』（文件 ID: N），直接复用它，没有再新建一份……」；已被删 → 撤掉登记照常新建。只在真正建成后登记（doc_start_stream 要等同步打开成功）。**跨轮（用户说「重新生成」）仍新建**；插话（steer）不开新轮，所以插话里「重做一份同名的」会被复用——已知取舍。工具拿会话靠 `EditorBridgeService` 的 ThreadLocal（编排器执行工具前已设），拿不到会话时不登记也不拦。
- **write_docx 同轮第二次不再「复用装成功」**（2026-11-11，tasks-10 t04）：原来命中登记就原样回第一份 + `status:success`，模型读完前两份先写了表（第三行「待确认」），读完第三份再写同名文件，文件没变，它却告诉用户「已覆盖更新」。现在登记簿的值是 `EditorBridgeService.Generated(fileId, markdown, styleProfileJson)`，write_docx 建成时用 `noteGeneratedDocx` 记下整篇 Markdown（doc_start_stream / pdf_to_word 仍走 `noteGenerated`，markdown=null）。第二次命中时（`FileTools.rewriteGeneratedDocx`）：① 内容相同 → `未改动：` 前缀（`ToolResult.UNCHANGED_PREFIX`，副作用层不发 file_change）明说文件没变；② 内容不同 → `AiDocxExportService.overwriteMarkdownDocx` 整篇重渲染、经 `ProjectFileService.overwriteBinaryContent` 覆盖**同一份**（不新建行、不改名、signalChange 进版本记录、增量刷知识库），回执写「已用新内容覆盖本轮早先生成的…」；③ 登记的那份是 doc_start_stream 建的（开在编辑器里）→ `Error:` 不覆盖，指路 doc_*。没写就绝不回成功。跨轮仍新建（根目录同名报「已存在」、文件夹下 RENAME），这条不变。覆盖后不发 doc_reload_file（那条指令在文件没打开时会把它打开）：用户这一轮里亲手打开了这份再被重写，编辑器里是旧稿——已知边角。
- **write_docx `append`（可选布尔）= 分段写长文**（同上，t03）：`append=true` 把这段接在本轮 write_docx 记下的整篇 Markdown 末尾（空行分隔）再整篇重渲染覆盖，样式画像沿用第一次的；这段已在末尾（模型重发）→ `未改动：`；本轮还没用 write_docx 建过同名文件 → `Error:` 要求先不带 append 写第一段（不悄悄新建一份只有后半截的文档）。只续写本轮自己建的那份，不碰跨轮的已有文件。工具数不变（参数而非新工具）；描述多一句「长文分段写」，tool-surface 基线按带 write_docx 的格子重测。护栏 `GeneratedDocumentIdempotencyTest`（同内容未改动 / 异内容覆盖 / append 续写与去重 / append 无前文报错 / 流式那份不覆盖）、`AiDocxExportXmlCharsTest.overwriteRendersIntoTheExistingFile`。
- **generate_documents_batch（dev-board#1889）= 确定性批量文书**：`tools/BatchDocumentTools` 把 Markdown 模板 × recordsJson（可选 × documentsJson）逐条替换 `{{字段}}`，落款 `{{signature_block}}` 按每条的 `partyType` 从 signatureBlocksJson 取变体；任何一条缺字段 / 类型无变体 / 写坏的占位 / 文件名不合法或重名 → 整批不写、逐条列问题。combined（缺省，≤200 节，节间分页）或 per_record（≤100 个文件）；落盘全走 `FileTools.writeDocxDispatch`（与 write_docx 同一文件名闸、路径围栏、登记与画像，access=write 不过确认闸）。分页靠独占一行的 `<!-- pagebreak -->`（write_docx 也认）：`AiDocxExportService.markPageBreaks` 渲染前换哨兵段，`applyPageBreaks` 渲染后给下一段设段前分页。**地雷**：flexmark 把标题书签放在标题段之前的 body 层，找「下一段」必须跳过 `CTMarkupRange`，否则每页顶多出一个空分页段。护栏 `BatchDocumentToolsTest`（10×10 → 99 个分页且每页从标题起）。**每页认得出是谁（dev-board#1900）**：用了落款时每条记录必须带 `partyName`、每类落款必须含 `{{partyName}}`（缺了整批拒绝，0.92.0 真机里自然人落款只有「签字：____ 日期：____」，10 页里 4 页一模一样）；记录里给了值却没被这条的模板 / 所选落款 / 文件名引用的字段（如 `法定代表人`=王五）也整批拒绝——数据给了页面上必须有。护栏同上（`signatureBlockWithoutPartyNameIsRejected` / `givenRepresentativeThatIsNotPrintedIsRejected` / `everyPageNamesItsParty`）。
- **长文档全文审查与全文结论闸（dev-board#1902）**：0.92.0 真机审约 300 页合同（17.7 万字）时上下文只装下前 45356 字，模型派的单个 `dispatch_subtask` 读到一半撞 60k token 预算（整块作废），退回「抽样 + 定向检索」，漏掉「授权方 / 许可方」却宣称「术语前后一致」。两件事：① `tools/DocumentFullReviewTools` = `doc_review_full_text(focus)`：用 `DocumentAuditTools.readParagraphs` 读完全文，按条款切块（`CHUNK_CHARS=12000`，过 60% 遇「第X条/章」「Article/Section」就断，超长单段独占一块；每段恰在一块），每块正文**直接写进子 Agent 任务**（子 Agent 不自己读、scope 只给 `doc_get_paragraph`），工具内 3 线程并发 `SubAgentService.dispatch`，失败块重试一次；回执 JSON = `coverage{complete,paragraphs,chunks,reviewedChunks,failed[],statement}` + `issues[]`（带 chunk）+ `terms[]`（子 Agent 报的术语按**全文逐段确定性计数**、少见的排前、是否有「」定义）。≤40 块，更长的如实报覆盖不全。子 Agent 内禁用（防嵌套）；网页版 DENIED（W2）；Office 族 LOWA_ONLY。② `ReviewCoverageGate`（每个 RunGuard 一份）：`ContextAssemblerService` 截断活跃文档时经 `ContextTurnSink.activeDocumentTruncated` 告诉账本 → 闸；工具结果经 `dispatchTool` 记覆盖（`doc_review_full_text` 的 `coverage.complete=true`，或 `doc_get_document_text` 段号连续读到 `truncated` 消失）；收尾 3.38：没覆盖且回答有全文结论（前后一致 / 未发现其他问题 / consistent throughout…，前面紧挨「是否/建议/请…」不算，已写「仅就/已审部分/未审」算限定）→ 隐形纠正一次并放回 `review` 类目；3.75：纠正后仍这么说 → 回答末尾给用户如实提示。护栏 `DocumentFullReviewToolsTest`、`ReviewCoverageGateTest`、`AgentOrchestratorReviewCoverageTest`（真编排器 + 脚本模型，拔掉 3.38 即红）、`ContextAssemblerServiceTest` 截断回调。合同审查 skill 第 1 步写明长文档改用它、不许单个子 Agent 读全文或抽样充数。
- **doc_start_stream 打开失败清理**：新建模式下 `doc_open_file_sync` 回执带 error 时 `projectFileService.permDelete(刚建的 id, AGENT_USER_ID)` + 刷文件树（彻底删除、不进回收站：一份用户没见过、一个字没写的空文档）；删除失败只 log，回给模型的仍是打开失败的原因。
- **XML 1.0 非法字符**：`AiDocxExportService.stripXmlInvalidChars`（剔除 C0 控制字符但保留 \t \n \r、孤立代理、U+FFFE/U+FFFF；干净文本原样返回同一实例）挂在 `exportMarkdownToDocx` 落盘前、`PdfEditService.extractMarkdown` 逐页抽取后、`FileTools.writeDocxAtRoot` 解析前三处。docx4j 不替你挡。
- 护栏：`ComponentRequiredTest`（5 条新语义）、`AgentOrchestratorEditorBootingAndComponentStopTest`、`EditorBridgeBootingAndRunRegistryTest`、`GeneratedDocumentIdempotencyTest`、`AiDocxExportXmlCharsTest`；前端 `tests/optional-components/chat-gate.test.mjs`（生成中装完不重发）。
- **前端配套**（`useComponentRequired.js`）：`shouldAutoResend` 生成中（streaming）一律 false，不论卡片是否在前台；不重发时原消息挂成「待继续」（`pendingContinue()` / `continuePending({streaming})` / `dismissPending()`，`readyNotice(item, {canContinue:true})`，`onAction` 返回 `{installed:true, resent:false, pending:true}`），由 ChatInterface 渲染「组件已就绪，继续」按钮。
