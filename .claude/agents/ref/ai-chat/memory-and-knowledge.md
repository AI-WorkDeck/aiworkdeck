# ai-chat / 项目记忆、知识库检索与主动取材

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 团队知识库自动检索与团队记忆（A3，2026-12-06，dev-board#1998 / #1996 / #1992）
- 每轮 `ContextAssemblerService` 扇出 `VaultKnowledgeService.contextBlock(userPrompt)`，写进 volatile 段：本机有知识库时提醒可查 + 引用规则（`[[笔记名]]`、末尾「参考团队知识库：…」）+ 最多 3 段相关摘录。`vault_search`/`vault_read` 由组件 `isAvailable()` 控制下发、编排器每轮补（`ALWAYS_VAULT_TOOLS`），Ask/Plan 可用。细节见 team-vault.md「AI 检索」。交办运行不带这一段（vault 的「AI Memory」就是团队记忆），`ASSIGNMENT_RUN_TOOLS` 里也没有 vault 工具。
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
