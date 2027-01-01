# ai-chat / 项目记忆、知识库检索与主动取材

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 一个案件里的事留在那个案件（dev-board#2816，2026-12-26）
- **个人记忆的入口**：`save_memory(scope=user|global)` 与 `memory_write` 写个人空间前问 `memory/MatterNames`：有本案名称、当事人（全称或字号）或法院案号，就改存本案并在回执里告诉模型「只在本案有效」；`memory_edit` 与 `memory_write` 改已有文件（expectedRevision>0，或文件已在、传了 0 也算改：撞版本报错，不另存到本项目）时新加进来的名称：照写回个人记忆、不挪，回执提醒模型挪进本项目要先 ask_user 征得同意（项目成员都能看到），正文里本来就有的不算（以前学到的不动）；随手对话、独立文件不是案件，不查。名称取自项目名、档案的客户与对方、核心信息卡、解析过的企业、读过的文件里的公司全称；没写在项目名或档案里的人名、没有出处的简称认不出；常用词当字号的（诚信、联合…）不单凭两个字认。去掉行业词剩不下两个字的（「山东钢铁集团有限公司」「甲酒店有限公司」）只是不取简称，全称照收，有地名或像字号的字时去掉公司字样的叫法也收。给 `MATTER_WORDS` / 英文表加词前看 `namesAreTakenApartSensibly`：漏了会漏名称，多了会把普通习惯留在本案。用户自己在记忆页写的不查。
- **核心信息卡（`project_memory`）与来源对账（`memory/CoreCard`）**：卡上的行是存项目记忆时抄的。`getProjectMemory` 只给还有来源的行（按名称加内容逐条对，只滤返回的那份，**读的时候不改库**：正在保存的另一条可能已上卡、自己还没提交）；在记忆页或同步里删、改一条，`takeOutOfCoreCard` 从库里拿掉；`CoreCardCleanup` 升级后启动时跑一次，用删除留下的记录清旧的。**同一名称存过几次**：页面上只有最后一份，早先几条 `MemoryEntry` 还在库里、还进上下文；页面删了，`deleteEarlierVersions` 把它们一起删。空间里还有同名、未删的页面（不论背后是项目、对话还是文件记忆）时不删任何一条：同一空间的同名页面之间会互相标删，对话或文件记忆的页面被标删不等于用户删了项目记忆（审查 F1，`aProjectMemoryHiddenByAConversationMemoryOfTheSameNameSurvivesTheCleanup`）。`ProjectMemoryExtractor` 读卡用 `getStoredProjectMemory`（整行），不能用滤过的 `getProjectMemory` 再存回去（F3）。已知限制：只核对当前案件的名称，在 B 案件里保存的个人习惯若写了 A 案件的客户名，仍存为个人记忆并在所有案件中使用。
- **地雷**：`MemoryDocumentService.write` 在加锁读之前不许把那份 `MemoryDocument` 装进会话（没有 `@Version`，加锁后读到的仍是旧版本号，两处同时保存会互相盖掉），所以旧值用 `findCardSource` 只取列。
- **没有来源的老行**：0.38.2 及以前由对话抽取写的当事人、金额、「日期N」、只有《…》第…条的法规，以及 `update_project_info` 写的几栏，没有来源可对，保留。往卡上新增写入者时，要么同时有来源记忆，要么在 `CoreCard.current` 里说明，否则读的时候会被滤掉。
- 回归 `MemoryStaysInItsMatterTest`（真 H2）、`HarnessEvolutionServiceTest`。

## scope=conversation 只留在那次对话（dev-board#2668）
- 项目检索、受保护记忆、项目记忆页与 `remember.md`、项目记忆同步都不含它。同一次对话照旧找得到：`retrieveMemories` / `hybridSearch` / `agenticRetrieve` 传 `conversationId`，提示里另列「只属于这次对话的记忆」。加新的项目级查询时用 `scope IN ('project','file')`。早先版本复制进项目记忆的副本留在库里，`MemoryDocumentService` 读时隐藏（`conversationOnly` / `visibleDocuments`，含 `listFiles`、`keptPages`），总表一律用 `visibleTopics` 重建。索引在 `MemoryEntry` 里有一份派生行，检索一律跳过（`isIndexDocumentEntry`）。
- **旧的共享仓库**：`MemorySyncService` 不写也不导入 `conversation/`，文件自己写的 `scope` 不属于这个仓库（`realm.scopes()`）的也不导入、不改写；旧版本放进去的文件原样留着，由当事人自己删。总表行导出、导入都去掉别人没有的或指向 `conversation/` 的生成链接（`withoutPrivateLinks`，每一段 `memory-topics`、一行里每个链接都看）；只差这几行就当作相同，不落库、不提交——给旧文字一个新时间会盖掉同事更新的文字。合并规则不动。回归 `ConversationNotesStayThereTest`、`ConversationNotesAndTheSharedRepositoryTest`。

## 先问，点了才记：「以后都这样」（dev-board#2816 第二步，2026-12-26）
- **什么时候问**：只在桌面端的案件对话（`KeepAskService.asksIn`：随手对话、独立文件、助理工作区、Word / WPS、网页都不问），律师自己的话（`opinionInstructions`：提问卡之前那句、这一轮、插话，重启后也在；续写时加上被打断的那条）过了 `keep/KeepRequest`。「要求记住」「以后都照这样」由 `assistant/RememberForm` 的 `asks` / `wishesForLater` 判断，和助理对话是**同一处**，别在这边另写词表；`KeepRequest` 只去掉案件对话里不该问的（问句、引文、「来函如下」、团队规矩、交办、要别人记的）。改规则先跑 `keep-ask-sentences.json`：`quiet` 里一句都不许带出问题。
- **流程**：轮次正常结束时编排器 `turnEnded` 登记并在 `bubble_end` 带 `"keepAsk":true`；前端据此 `POST /api/ai/keep/{conv}`（一轮只问一次，另发一次小请求把话拆成一条一句），点「记住」走 `/save`，「撤销」走 `/undo`。没点的只在内存里，发下一条、切走就没了。律师说了「所有案件」且没有本案内容的回 `direct`，前端接着就存，只出「已记住」一行（人已发下一条就不存）。
- **存在哪**：记忆页上 `kept/` 里一条一份，标题就是那句话。选「所有案件」时，带本案名称、金额、日期、编号的，以及问的时候已标「只用在本案」的（`Line.here`，**模型认得出、程序认不出的人名靠它**，保存时必须带回来），仍只存本案。改过的字重新查名称；要用在所有案件的再请模型看一眼，看不成就留在本案。
- **没等到回音又点一次**：不存两遍，以最后一次为准：存过的不再存，这次没要的拿掉（`KeepAskService.answers`，按对话记，发下一条就清）。
- **两句是不是同一句**：`KeepAskService.bare` 与前端 `useKeepAsk.js` 的 `bareLine` 是同一条规则：全半角、大小写、空白、标点不论，两个数字之间的符号和 `%‰` 保留（「1.5」不是「15」，「1-5」不是「15」）。改一处必须改另一处，两边的测试都读 `backend/src/test/resources/keep-ask-bare-lines.json`。
- **例子不算本案**：`EXAMPLE`（例如、比如、「像 2027 年…这样」、括号里的）先去掉再查 `SPECIFIC`；`〔〕` 后面带「号」或里面是年份才算编号。误标成只用在本案，别的案件里就不生效。模型把一句切成两半的（「例如…」「都写…」单独成条）接回前一条。
- **怎么给模型**：`MemoryDocumentService.kept` 每轮全文挂在**用户消息末位**（放在 system 易变段里小模型会漏）；`kept/` 不进索引注入，也不写 `memory_entry` 副本，免得给两遍。交办运行和助理对话都不给：`ContextAssemblerService` 不取，编排器的 `rememberKeptLines` 也不读、不应用，新跑和重启后恢复都一样（`resumeRestart` 要先认出 `assignmentRun` 再走到这里）（下面的字面写法同样不动）。
- **两种只看字面的写法由程序写对**（`keep/KeptForms`，不多调模型，一轮多用不到 1 毫秒）：同一个词的长短两种写法（写「贵公司」不写「贵司」）、中文日期里空不空格。出字时（`AgentStreamHandler`）和写文件的工具参数（`dispatchTool`）各过一遍。回答里同时要核对星期时（`WeekdayFix`），先写法、后星期、再滤自写的工具结果，流式收尾（`AgentStreamHandler.release`）与落库同一个次序。引号、书名号、方括号、反引号、引用行、「原文：」后面、标签里的字不动；表格、批注、查找参数不动；律师这次另有说法或要原文的，听这次的。别的话（换说法、首末行、事实变了）仍靠模型，程序换会改坏别的词，不要往里加。**边界**：没加引号的材料原句或文件名里恰好有那个词，也会被改。
- **这一轮模型不存**：`keepRefusal` 拦下 `save_memory` / `memory_write` / `memory_edit`（team / firm 照旧），程序也不自学；别的轮次，模型也不能自己往个人记忆里写。中途插话不再含「以后」时，自学照旧（只留本案）。
- **贴回改过的稿、只说「照我改的来」**：不从稿子里猜（实测猜不准）；拆不出时回 `none`，界面出一行「没有记下」，因为回答里可能说了「都记下了」。
- **界面**（`AgentMessage/KeepAsk.vue` + `useKeepAsk.js`）：存好后写「已记住 N 条，其中 M 条只用在本案」，全是本案的写「只用在本案」；点完光标回输入框末尾，人已到别处或正选着字就不动。`addWithoutMoving` 保证出现时正文不动，落在视口外时「回到最新」那颗按钮换成问题的标题；问的这一轮不再出下一句建议。样式里不能写 `button` 选择器（uni 会改名成 `uni-button`），原生按钮按类名写。
- **「AI 记住的」页（第四步）**：「查看」与设置里的「记忆」打开 `components/KeptMemory.vue`（接口 `/api/ai/kept`，`KeptLinesController` → `keep/KeptLinesService`）：本案、所有案件两组，一条一句，就地改、删（可撤销，日期不变）、换组。`MemoryBrowser` 原样放在底部「较长的笔记」后面，`hide-kept` 只是不列 `kept/`，文件没动。接口 404（网页版没有这一页）时直接显示 `MemoryBrowser`。
  - 移到「所有案件」走 `KeepAskService.onlyHereAsked`：程序先看，再请辅助模型看一眼；带本案内容的留下，模型看不成就 503，不移。改「所有案件」（个人笔记）里的一条：**一律写回个人笔记，不自动挪**（挪进本案项目成员都能看到）。案件里还有别人（所有者不是本人或成员里有别人）时才用它看新写进的字，原句里本来就有的名称、金额、日期不算；认出是**当前案件**的人和事，回执 `askMove=true`，页面弹询问，默认焦点与 Enter、Esc、×、点别处都是「留在个人笔记」，只有点「移到项目笔记」才调 move（to=project）。只有自己的案件不问、不调模型；查成员、空间或模型出错都不问、字照改（字先存上，不报「没改成」）；改「本案」的不调模型；没开案件时不看。
  - `KeptLinesController` 自己接 `ResponseStatusException`：全局兜底会回 200，页面要靠 409 知道别处改过。
  - 前端行的 key 是第一次看到时的「组/路径」，换组后不变，`TransitionGroup` 才有位移可做；组名和句子因此排在同一层。
  - **动作发给哪个案件，点的时候就定下来**（`projectOf`），等前一个做完、冲突重读、重试都用它，不许现读 `props.projectId`：切案后、新案件载回来之前，页面上还是前一个案件的句子。做完时已经切走的，结果不画进新案件，重新载入一次；等的时候句子留在了另一个案件的，排着的动作取消。
  - 回归：`KeptLinesServiceTest`、`frontend/tests/project-home/kept-memory.test.mjs`。

## 团队知识库自动检索与团队记忆（A3，2026-12-06，dev-board#1998 / #1996 / #1992）
- 每轮 `ContextAssemblerService` 扇出 `VaultKnowledgeService.contextBlock(userPrompt)`，写进 volatile 段：本机有知识库时提醒可查 + 引用规则（`[[笔记名]]`、末尾「参考团队知识库：…」）+ 最多 3 段相关摘录。`vault_search`/`vault_read` 由组件 `isAvailable()` 控制下发、编排器每轮补（`ALWAYS_VAULT_TOOLS`），Ask/Plan 可用。细节见 team-vault.md「AI 检索」。交办运行不带这一段（vault 的「AI Memory」就是团队记忆），`ASSIGNMENT_RUN_TOOLS` 里也没有 vault 工具。
- 笔记在「只用本机 AI」的文件夹里时（dev-board#3009），摘录只给通过 `LocalModelCheck` 的本机模型，用上就给对话做标记；云端这一轮只告诉律师有几篇没用（`Context.withheld`），不进模型上下文。
- 团队记忆总表在本机同步时由 `VaultMemoryGateway` 现算（之前 `AI Memory/remember.md` 不存在，读 404，团队记忆从没进过上下文）。`save_memory(scope=team|firm)` 写共享记忆；两份基底 prompt 的写入判据里有「团队规矩 → scope=team」一条。

## Office会话隐私（2026-10-16，dev-board#1316–1318）

OfficeConversationPrivacy在ProjectAiMessageService保存助手消息前移除tool_code/tool_output
原始载荷（含中断未闭合片段）；模型当前轮内存仍可消费完整工具结果，最终回复和用户主动输入照常保存。
MemoryPipelineService对OFFICE跳过自动摘要及后台同步，避免将SystemMessage活跃正文和ToolResult
另行转成长期记忆。用户显式写入的项目记忆仍是独立功能。删会话同步清Inbox/摘要/正文缓存；
启动迁移与hash缺失重传契约见ref/office-addin/privacy-and-context.md。不要把清历史在线行称为擦除运维备份。

## 主动项目取材（dev-board#1076，2026-09-30）

- AGENT 实质性修订/起草依赖项目事实时，先复用已有正文与完整清单，再列出材料、沿补充/变更/履行关系读取同项目相关底稿；只按主体关键词命中原协议可能漏掉未重复主体名的补充协议；不必等用户逐份点名。只读取材可以先于澄清，修改仍限定在用户指定对象；错别字、格式、精确替换不触发全项目扫描。ASK/PLAN 的工具与审批边界不变。
- 实质性事实修订区分原始依据、用户明确事实确认与草稿主张；修订范围确认不能当作事实确认。查阅后仍缺证明，正文中的事实及结论须限定，不能只在聊天/批注提示；缺证不等于未发生，未来合同义务也不能误当作已履行事实。`clarificationReminder` 在 ask_user 回答后仍携带这一纪律（dev-board#1081），中英组装器及内置审查 skill 均有契约回归。
- `ContextAssemblerService` 的活跃文档禁令只禁止重新发现/打开已知目标，不能阻止列出其他参考；Office 产出去向限制只管创建/写入项目文件。Office 参考来源用对应 reader，不能把 `open:` / `desk:` 交给只查服务端项目索引的 `search_project_content`。
- `doc_list_project_files` 返回项目相对路径；与 `FileTools.dbPathIndex` 共用按父链构建的路径 helper，不暴露宿主绝对路径。缺失/删除/非目录/跨项目父节点停止，循环截断，清单仍保留每个存活文件 ID。
- `FileContextLoader` 的目录及预读正文显示相对路径，显式报告深度上限、已列文件数、成功预读、不可读和配额未读数量；数量指已列部分，不能称全项目已读。原深度 5、成功正文配额与字符上限保持。
- 文件夹整理边界（dev-board#1108）：上述路径以**附件目录**为基准，目录说明标明其 ID，不能直接当作 `move_files` 的项目根相对路径；移动前按目录 ID 从项目清单核对完整路径，不凭同名目录或宿主路径猜测。`ContextAssemblerService` 的中英末位批量整理规则要求默认在指定目录内分类、保留指定目录本身（变空也不删除）；确认分类方式不扩大该边界，用户明确移出、扁平化到指定父级或删除目录的指示仍按范围执行。未新增硬工具权限闸。`FileContextLoaderTest` 与 `ContextAssemblerServiceTest` 覆盖实际注入及配额耗尽路径；提示接线测试不证明实模遵守。
- CORE 不绕过 skill restrict：`contract-review` 需显式保留 `doc_list_project_files` / `search_project_content` / `ref_list` / `ref_read`，再按宿主过滤；不增加跨文档写入权限。`BuiltinSkillsTest` 用实际 skill + router + registry + disclosure 验证五种宿主。
- 验证：`ContextAssemblerServiceTest`、`ContextAssemblerAskUserTest`、`FileContextLoaderTest`、`DocumentEditToolsProjectFilesTest`、`BuiltinSkillsTest`；行为需另看真实模型已执行工具及返回正文，模型输出的工具样式文字不算执行，编辑器 ACK 桩不算真实 LOWA 修订成功。

**`project_memory`（项目级长期记忆，喂模型用；不是项目档案）**

- 实体 `model/entity/ProjectMemory.java`，表 `project_memory`，**15 列**：`id`、`project_id`（`nullable=false, unique=true`，一个项目一行）、`project_name(200)`、`project_type(100)`、`listed_company(200)`、`target_company(200)`、`transaction_structure(TEXT)`、`transaction_amount(NUMERIC(20,2))`、四个 JSON 列 `key_dates(Map)` / `parties(List<Map>)` / `key_variables(Map)` / `legal_refs(List<String>)` / `check_conclusions(List<Map>)`、`created_at`、`updated_at`。`toCoreContext()` 把它拼成注入 system prompt 的那段文本。仓储 `ProjectMemoryRepository`：`findByProjectId` / `existsByProjectId` / `deleteByProjectId`。
- 写入方两条：`service/ai/memory/ProjectMemoryExtractor.extractAndUpdateProjectMemory(:49)`（每轮异步跑的**纯正则**抽取，`LEGAL_REF:29 / AMOUNT:32 / DATE:38 / COMPANY:41 / PARTY:44`）与 `MemoryTools.update_project_info(:232)` → `MemoryManager.updateProjectField(:649)`（模型自觉调用，只写五个字段）。读取方三处：`ContextAssemblerService:401` 与 `:458`、`ContextCompressor:328`（经 `toCoreContext()`）、`MemoryTools:206`。
- **`project_memory` 不是项目档案的落点**（2026-08 项目概览页 A 期的决策，新建了 `project_profile_field` 表；这条写在这里是因为「为什么不用 project_memory」会被反复问）：
  1. **消费者不同**。`project_memory` 服务的是 AI 上下文装配——它是喂给模型的记忆。档案是给律师看、律师能改的字段。记忆错了模型会绕过去，档案错了律师会当真。
  2. **写入是整行覆盖且无乐观锁**。`MemoryManager.saveProjectMemory(:629)` 只从 existing 抄回 `id` 和 `createdAt`，然后 `save` 整个游离实体；**全仓 39 个实体上 `@Version` 零命中**。正则抽取器（每轮异步）与 `update_project_info`（模型随时调）写同一行，后到的整行覆盖会抹掉对方刚写的字段——律师手填的值放进去必被覆盖。
  3. **字段对不齐**。15 列里没有「客户」（只有 listedCompany / targetCompany）、没有「立项时间」、没有「下一步」。
- 补充事实，两个方向都别说错：那五个字段（projectName/projectType/listedCompany/targetCompany/transactionStructure）**有写入通道但完全靠模型自觉**（`update_project_info`），本机实测 68 行里这些列非空计数均为 0。既不能说「没有通道」（会导致重复造轮子），也不能说「有数据可用」。
- `ProjectMemoryExtractor` 与 `project_memory` **保持现状不动**，概览页只是不读它。
