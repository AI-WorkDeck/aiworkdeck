---
name: team-vault
description: 团队知识库（vault）领域。任务涉及本机 Markdown vault（兼容 Obsidian）、/api/vault/*、wiki 链接/反向链接索引、vault 文件夹监听、vault 标签与「存入知识库」、后续的团队同步（A2）与 AI 检索（A3）时，先读本文档再动代码。
---

# 团队知识库（vault）领域地图

来源：dev-board#1895（用户 2026-12-01 决定：本机真实 Markdown 文件夹、兼容 Obsidian、后续经 AWD 云端团队同步）。A1 = 本机 vault；A2 = 团队同步（桌面客户端，见下文「团队同步」）；A3 = AI 检索（见下文「AI 检索」，dev-board#1998）。

## 关键文件

| 层 | 文件 | 作用 |
|---|---|---|
| 后端 | `backend/.../service/vault/VaultService.java` | 位置解析、列表/读/写（期望版本）/新建/重命名（改写入链）/删除（进 `.trash/`）/搜索、索引与监听 |
| 后端 | `service/vault/VaultPaths.java` | **唯一**的路径入口：相对路径→磁盘路径，拒绝 `..`、绝对路径、反斜杠、任何 `.` 开头的段、路径上的符号链接；realpath 复核 |
| 后端 | `service/vault/VaultLinks.java` / `VaultLinkIndex.java` | Obsidian 语法解析（跳过代码与 front-matter）、链接解析、反向链接、未解析链接、重命名改写 |
| 后端 | `service/vault/VaultEventService.java` | SSE：`ready` / `vault_changed{paths}` / `vault_reset` / `ping` |
| 后端 | `service/vault/VaultDocumentConverter.java` | 「存入知识库」的文档→Markdown：docx 用 POI（标题/列表/表格/粗斜体），PDF 走 `PdfEditService.extractMarkdown`，其余走既有纯文本抽取 |
| 后端 | `controller/VaultController.java` | `/api/vault/*`，仅 `security.local-mode`；错误回 `{code:-1,error:<机器码>}` |
| 前端 | `components/vault/VaultWorkspace.vue` | 标签内容：树 + `PlainTextEditor`（`vault` 适配器）+ 反向链接栏。按自己的实际宽度让位（不看窗口宽度，分屏和并排对话时也对）：<820px 反向链接挪到正文下面，<600px 清单收起、点「笔记清单」浮出来 |
| 前端 | `utils/vaultMetadata.js` / `components/vault/VaultLearnMore.vue` | 属性原文折叠为「标签和来源」（只改显示，保留 BOM/换行字节）；格式与本机路径收进「了解更多」（dev-board#2005） |
| 前端 | `utils/vaultLinks.js` | `[[` 补全、链接样式、Cmd/Ctrl+点击、markdown-it 的 wiki 链接/图片嵌入插件 |
| 前端 | `pages/project-overview/vaultTab.js` | 单例标签 `tabType:'vault'`、id `'vault'`；rail 键 `vault` 是启动器（`panelSwitching` 直接 `openVaultTab()`） |
| 前端 | `components/vault/VaultSaveDialog.vue` | 存入知识库（AI 回答 `message-action: save-vault`；文件树右键 `save-to-vault`） |
| 前端 | `components/settings/VaultLocationSetting.vue` | 设置里的位置（更改/恢复默认），仅桌面端 |

## 契约

- **位置**：`SystemSettingService` 键 `vault.path.<scope>`（空=默认）；`vault.scope` 缓存 `<scopeKey>\n<团队名>`。scope 为 `team:<id>` 或 `personal`，经既有 `AccountService.fetchTeam()` 刷新（打开知识库、同步回 403、运行期间每 6 小时），失败沿用缓存。默认 `${user.home}/AI WorkDeck Vault/<团队名|Personal>`——桌面端给后端 `-Duser.home=<AWD_HOME>`，隔离自动成立。
- **版本号** = 文件字节的 SHA-256（不用 mtime：exFAT/SMB 只有 2 秒精度）。已存在的文件必须带 `expectedRevision` 才能写（不带 = 409，禁止盲写）；大小写不同的同名文件视为同一个（`caseVariant`）。冲突回 409 `conflict`（`revision`，文件已删时 `exists:false`），前端给「载入磁盘版本 / 保留我的修改」。
- **前端适配器**：每篇笔记一个 `vaultNoteAdapter`，路径与版本在创建时绑定；`PlainTextEditor` 在 mounted 里把 `vault` prop 存成 `_vault`。卸载兜底保存因此永远写回它自己那篇；「载入磁盘版本」先 `discard()` 旧适配器。编辑器经 `registerVaultEditor` 登记到 `_plainTextRefs.vault`，切项目/退出登录/退出应用随 `flushDirtyEditors` 落盘。
- **显示名称**（#2005）：`vaultTree.js` 只将根目录 `AI Memory` 显示成「团队规矩」/「Team rules」，嵌套的用户同名文件夹不映射；存储、同步、链接和提示词路径不变。笔记标题隐藏 `.md`，重命名仍经 `noteFileName` 补后缀。属性折叠不得解析重写原文；`vault-wording-2005.test.mjs` 逐字节守 BOM、CRLF、混合换行与撤销后的保存。
- **编码**：只改写严格 UTF-8 的笔记（保留 BOM）；GBK 等非 UTF-8 笔记只读（`readOnly`/`not_utf8`），重命名改链接时跳过并在 `skipped` 里报告。
- **位置护栏**：拒绝文件系统根、主目录本身及其上级、`~/Library`、`~/.Trash`、`~/.aiworkdeck`、`/System`、`/Library` 等（按 realpath、大小写不敏感比较）；非空文件夹要 `confirmed:true`（前端先确认）；vault 的 `.trash` 不得解析到系统废纸篓。
- **大 vault**：索引按有序集合做前缀删除；`tree()` 结果缓存到下次变化；超过上限 `Info.truncated=true`，前端提示。
- **不碰 Obsidian 配置**：`.obsidian/`、`.trash/`、`.git/` 及任何 `.` 开头条目不列出、不读写、不触发事件；自身临时文件也以 `.` 开头。
- **文件名**：拒绝 `# ^ [ ] |`（会打断 Obsidian 链接）；自动命名（存入知识库）把它们换成空格，重名加「 1」「 2」。
- **链接**：正文与 front-matter 属性里的都算（Obsidian 1.4+ properties），围栏/缩进代码块/行内代码里的不算；表格里的 `[[A\\|别名]]` 改写时保留转义竖线。键一律 NFC。
- **文件夹大小写**：写入/新建/读取/改名目标的上级文件夹一律换成磁盘上已有文件夹的真实大小写（`realFolderCase`；`[[notes/y]]` 而文件夹叫 `Notes/` → `Notes/y.md`），大小写敏感与不敏感的卷结果一致，索引里不会出现监听补登的第二条（幽灵条目）。
- **改位置先落盘**：设置里的 `VaultLocationSetting` 经注入的 `flushVaultEditor`（`vaultTab.js`）先存打开的笔记，存不进去就不改位置并提示（同 dev-board#576 切身份先落盘）。
- **链接解析**（对齐 Obsidian）：大小写不敏感；无扩展名补 `.md`；含 `/` 按路径后缀；多处同名依次取 根相对路径完全一致 → 与源同文件夹 → 层级最浅 → 字典序。生成链接用最短唯一形式。
- **监听**：`io.methvin` DirectoryWatcher + `FileHasher.LAST_MODIFIED_TIME`（不读穿 iCloud 占位文件，同 `LocalRootWatchService`），300 ms 防抖，按路径增量更新索引；OVERFLOW 全量重建。vault 首次被访问时才打开（不在启动时为没用过的人建文件夹）。
- AI 读知识库只经 A3 那一层（`VaultKnowledgeService` / `VaultTools`），见下文「AI 检索」。

## 团队同步（A2）

| 文件 | 作用 |
|---|---|
| `service/vault/sync/VaultSyncApi.java` / `HttpVaultSyncApi.java` | 官网 `/api/account/vault/*`（协议见官网仓 `docs/vault-sync.md`，protocol 1）。复用账户连接（官网地址 + awdk_ Key），HTTP/1.1；网络失败/5xx/429 = 离线。**写操作回包是 `{revision, unchanged}`**（`written()`），不是裸修订 |
| `sync/VaultSyncEngine.java` | 一轮：首次同步（tree 对齐，两边不同 → 本地另存冲突副本）→ 识别本地改名 → 拉（changes 游标）→ 推（改名/更新/新建/删除，各带 baseRevision 与持久化幂等键）。单个文件拉取失败（服务器拒绝、本地写不进、只有它的请求离线）→ 记进 `retry` 退避重试（30 s 起翻倍，封顶 30 min），problems 报 `download_failed`，本轮继续；连着两个文件都离线才算真离线。409 → Markdown 三方合并（JGit，同一处冲突则保留对方 + 本地冲突副本）/ 二进制冲突副本；423 → problems；删 vs 改保留改；锁定文件夹里本地删的文件取回 |
| `sync/VaultSyncState.java` | `<user.home>/.aiworkdeck/vault-sync/<sha(vaultId)[0:16]>/state.json` + `bases/<hash>`（合并基底 = 团队笔记明文）。vault 位置或账户变了就重新首次同步（不丢文件）并删掉旧基底；`retry` = 拉取失败待重试的修订 |
| `sync/VaultSyncService.java` | 只同步 `team:<id>`（= 服务器 vaultId）；本地变化防抖 2 s、每 30 s 拉一次、手动「立即同步」；暂停写进状态；退出登录 = 立刻 `signed_out`、本地文件保留；账户站点没有同步接口（`vaults` 回 404/405/501，官网未部署时）= `unavailable`，界面同个人 vault 显示「仅存于本机」、隐藏同步控件，只记一行日志、30 分钟后（或手动同步、换账户）再探；把「对我只读」交给 `VaultService.setLockGuard`（写接口回 `folder_locked`，笔记 `readOnlyReason=folder_locked`） |
| `sync/VaultMemoryGateway.java` | `@Primary` 的 `MemoryOrganizationGateway`：团队 vault 已在本机完成首次同步时，团队记忆 = `<vault>/AI Memory/`（本地读写、由同步推送）；律所记忆与未同步时走官网记忆接口 |
| REST | `/api/vault/sync/{status,now,pause,history,revert,lock}` |
| 隐私 | 断开账户（`AccountSwitchCleanup.afterDisconnect`）与下一轮发现未登录（登录过期）都调 `VaultSyncService.clearMergeBases()` 删掉所有合并基底；vault 文件与同步记录保留 |
| 前端 | `VaultWorkspace` 同步状态行（暂停/立即同步）、冲突与问题列表、锁图标与管理员锁定开关、「历史」页签（恢复到此版本）；纯函数 `components/vault/vaultSync.js` |

地雷：
- 测试用的 `FakeVaultServer` 实现的是 Java 接口，HTTP 回包形状只有 `HttpVaultSyncApiTest` 守着——改协议解析时两边一起看。
- 状态读取（`status()`、`localVault()`、`lockedFolderForMe`）不能拿同步锁：同步轮次里有网络 IO。
- 本地联调：官网副本要带上仓库里跟踪的 `data/articles.json`（只拷代码不拷 `data/` 时开发服务器重启后 500）；桌面用 `AI_ACCOUNT_BASE_URL` 指向本地官网，`POST /api/account/connect {key}` 连接，`GET /api/vault/info?refresh=true` 切到团队 vault。

**离开团队（dev-board#2669）**：官网明确说这个账户不在本机知识库的那个团队时，范围立刻换成个人（或新团队），团队记忆、`vault_search` / `vault_read`、自动摘录与知识库问答随之不再用旧文件夹。
- **只有一处决定属于哪个团队**：`VaultService.teamAnswered`。会带回答案的请求先 `askTeam()` 取号，晚到的旧回答丢掉（现在是个人知识库也一样）。来源：每轮取共享记忆（`VaultMemoryGateway.listSpaces`）、打开知识库、知识库首页、同步回 403、每 6 小时；知识库问答不等官网，超过 3 分钟没有回答才在后台问，下一个问题起生效。
- **发出前再核一次**：知识库问答在真正调模型前（`VaultAskService.Ai.complete` 的 `stillChosen`）、对话摘录在第二次取回后拼进上下文前，都再核选择号；变了就不发、重新读。最多试 `VaultService.SELECTION_TRIES`（3）次，仍在变就抛 `vault_changed`（`VaultService.changed()`），对话这一轮不带知识库摘录。
- 后台来的回答（`mayJoin=false`：共享记忆、首页、同步、定时）只管离开与换团队；同一团队改名不更新 `scopeName`（默认文件夹名取自它，不能在后台换文件夹），打开知识库（`info?refresh=true`）时才更新。
- **只认完整的回答**（`TeamAnswer`）：团队要有有效 id 与名称；「不在团队」要明说（`team:null` 且带 `invites`，或唯一一行 `no_team` 且 `available:false`）。其余一律不改，也不记为核对过。
- `VaultMemoryGateway.listSpaces` 只在官网没给出有效回答（离线、未连接、回包不全）或回答就是这个团队时，才用本机同步文件夹顶上团队那一行；这一轮官网明说「不在团队 / 在另一个团队」，即使旧回答被丢掉、范围还没换，也不顶上。官网（`lib/shared-memory.ts` `memorySpaces`）对已移出的账户回 `{id:null, scope:"team", available:false, reason:"no_team"}`，`GET /api/account/team` 回 `{team:null, invites:[…]}`。
- `VaultSyncService` 两把锁：`round` 排同步与其他联网操作；`lock` 只护引擎更换与排程，不跨网络、不推送——每轮对话取本机总表与换知识库都要它。
- **团队与文件夹一次读出**：`VaultService.Selection`（范围、文件夹、选择号）不可变，换团队或换位置就换号。同步引擎从头到尾用一份，开始前与每个文件动手前核对号，变了就停；要「先判断再写入」的（团队记忆工具、存入文件、标为已核、首次整理）取号后经 `whileSelected` 写。不要再分别调 `scope()` 与 `root()` 配对用。
- **整理资料的目的地**在点「开始」时定下（先于联网检查）、写进 job.json 并显示；知识库换了就停在 `vault_changed`，界面问过人、带着看到的那个号（`Place.number`）才改写到现在的。没有记录目的地的旧任务一律先问。排队中的历史、锁定、恢复、暂停遇到换库回 409 `vault_changed`，不落到现在这个团队上。
- 文件留在本机，位置记在 `vault.left`，`Info.leftPath` 让界面底部提示一行。
- **默认文件夹有归属**（`vault.folderOwner.*`，旧数据看同步记录）：同名的另一个团队得到带短后缀的文件夹，否则新团队会读到、还会同步走旧团队的笔记。
- 律所记忆每次都问官网，没有本机副本。回归 `LeftTeamMemoryTest`、`VaultReviewTest`。

## AI 检索（A3，dev-board#1998）

| 文件 | 作用 |
|---|---|
| `service/vault/VaultKnowledgeService.java` | 只在 `security.local-mode`；`rootIfPresent()` 不新建文件夹（没用过知识库的人每轮问一次也不会被建出来）。语料 = 全部笔记，复用 `ClientAgentKnowledge`（拉丁词 + 汉字二元组按稀有度打分），按 `VaultService.tree()` 返回的缓存列表**对象身份**缓存，树一变（本机写、同步、Obsidian）就重建。`relevant()` 自动检索：先去掉问句虚词，至少命中 2 个词且覆盖问题 40% 以上（或命中 ≥4 个），最多 3 篇、每篇一段 ≤1200 字。`contextBlock()` 是注入段：提醒可用 vault_search/vault_read + 引用规则（用到处 `[[笔记名]]`，末尾「参考团队知识库：…」）+ `<vault_note path cite>` 摘录 |
| `service/ai/tools/VaultTools.java` | `vault_search` / `vault_read`（只读，category memory）；`isAvailable()` = 本机有至少一篇笔记，否则规格不下发 |
| `ContextAssemblerService` | 扇出 `contextBlock(userPrompt)`，写进 volatile 段（随问题变，不进缓存前缀）|
| `AgentOrchestrator` | `ALWAYS_VAULT_TOOLS` 每轮补（同 memory_list/read）；也在 `ASK_READ_TOOLS` 里 |
| 前端 | `utils/vaultWikiLink.js`（markdown-it 插件，无 CodeMirror 依赖；`vaultLinks.js` 转出）；`markdownRenderer.js` 只在 `env.vaultLinks` 时把 `[[…]]` 渲染成链接，并导出 `vaultCitations()`；`RootBubble` 给回答正文开 `vault-links`、在回答下出「参考了团队知识库」出处条；点开经 `inject('openVaultNote')` → `vaultTab.openVaultLinkFromChat`（解析不到只提示，不新建） |

团队记忆（#1996/#1992）：`VaultMemoryGateway.read("remember.md")` 在本机已同步时**现算**总表（`MemoryDocumentService.indexFor`：`AI Memory/` 里每篇笔记一行「标题 + 一句话摘要」，已有的 remember.md 正文保留），所以任一成员写进去的规矩下一轮就进每位成员的上下文。`save_memory(scope=team|firm)` 写一个主题文件（文件名取 key，已存在则追加）。

## 首次引导（dev-board#2007）

没有知识库的用户：选一个资料文件夹 → AI 整理成知识库；已有的（Obsidian 等）一步接入（= `setVaultLocation`）。

| 文件 | 作用 |
|---|---|
| `service/vault/VaultOnboardingService.java` | `scan`（只读：可整理文件、按类型计数、跳过原因、费用估算）→ `start` 后台任务：每份 `VaultDocumentConverter.toMarkdown(Path)` → 辅助模型出 `{title,category,summary,points,tags}` → 一次归类调用 `{folders,related}`（失败退回各自分类 + 共享标签互链）→ 每份一篇笔记（front-matter tags/source、摘要、要点、相关笔记 `[[…]]`、原文全文，原文里的 `[[` 转义）+ 根目录 `总目录.md`。笔记名与知识库里已有笔记名不重名（链接不歧义）。进度 `<user.home>/.aiworkdeck/vault-onboarding/job.json`：暂停/AI 不可用/退出后接着做，已读的不重读、已写的不重写（同内容同名文件认领）。AI 抛异常 = 暂停（`ai_unavailable`），回包不合格 = 该份 `ai_failed`。费用估算按真正发出去的模型计价（国内平台走 `ExtractionCostService` 的目录人民币价 × 加价），模型或单价未知时 `estimate.amount` 为 null、界面说「暂时无法估算」，不拿别的模型的价顶替（dev-board#2837） |
| REST | `/api/vault/onboarding/{scan,start,resume,pause,status,dismiss}` |
| 前端 | `components/vault/VaultOnboarding.vue`（问 → 准备 → 确认/费用 → 进度 → 成果 → 下一步）；纯函数 `vaultOnboarding.js`；`VaultWorkspace` 在无笔记或有任务时显示；设置卡片经注入 `openVaultOnboarding` 打开；下一步经 `askVaultAi` / `openTeamSettings`（project-overview provide） |

地雷：源文件夹只读，测试 `originalFilesAreNeverModified` 守着（哈希 + mtime）；源文件夹不能在知识库里（`source_is_vault`），知识库在源文件夹里时跳过该子树。用户可见中文不出现 Markdown/索引 等词（`tests/vault/vault-onboarding-2007.test.mjs`）。

## 搜索没命中的下一步（dev-board#2467，走查 VA6）
- 左栏搜索只做精确匹配（「控制权」搜不到「控制权变动」）。没命中时 `VaultWorkspace` 写「没有完全匹配“…”的笔记。」并给「按意思问知识库」：经注入的 `askVaultAi`（project-overview provide，与首次引导同一入口）把 `vault.askVaultPrompt` 发给 AI，AI 用 `vault_search` / `vault_read` 检索作答。无项目态由 `resolveChatInterface` 提示需要先开项目。

## 首页、已核 / 待核、存入（方案 A，dev-board#2472）

| 文件 | 作用 |
|---|---|
| `service/vault/VaultReview.java` | front-matter 属性的纯函数：读写 `awd-*` 属性、分类（属性优先，否则顶层文件夹名）、`canCheck` |
| `service/vault/VaultReviewService.java` | 团队信息（`fetchTeam()`，缓存 60 s）、首页清单、单篇 `meta`、`markChecked`（带期望版本写回） |
| `service/vault/VaultAskService.java` | 首页的「问知识库」：≤40 篇且 ≤12 万字全读，否则检索前 8 篇；模型回 JSON `{answer, used[{path,where}], missing}`，不认识的路径丢掉；回包带 `total/read/readAll`（界面「查了全部 N 篇」）。也出存入时的 AI 摘要（失败 = 不加摘要照存） |
| `service/vault/VaultClientNames.java` | 客户名称识别（公司后缀、简称「以下简称」、项目当事人）与替换为〔甲方名称〕/[Party A name]；`withShortForms` 补 4 字简称（文件名里常见） |
| REST | `GET /home`、`GET /review?path`、`POST /review/check`、`POST /ask`、`POST /import-file/preview`；`/save`、`/import-file` 加分类与属性 |
| 前端 | `components/vault/VaultHome.vue`（问答框 + 三栏 + 空态）、纯函数 `vaultHome.js`；`VaultWorkspace` 笔记头（标签 / 谁存谁核 / 打开原文件 / 标为已核）；`VaultSaveDialog` 重写（来源、客户名称、分类、存后提示条） |

契约：
- 属性键 `awd-review`（`checked`/`pending`，**没有即待核**）、`awd-category`、`awd-saved-by(-name)`、`awd-saved-at`、`awd-checked-by(-name)`、`awd-checked-at`、`awd-source`、`awd-source-file`、`awd-source-project`、`awd-names-replaced`。写在 Obsidian 兼容的 front-matter 里，预览时剥掉不显示。
- 团队库：只有 OWNER/ADMIN 能标已核，且按账户 id 不能核自己存入的（后端 `self_check` → 403）；个人库本人可以核。
- 团队库里来自客户项目、且识别到当事人名称的文件必须替换才能存（后端 `names_not_replaced`，前端「保存」禁用）。写进库的内容一律经 `VaultClientNames.scrub`：当事人 = 文中识别 + 项目登记的公司名（正文里没有也算，挡住空白模板）；正文、笔记名、来源都换全称、文中简称与 4 字简称（不取含省市区县等行政区划字的前缀，免得误伤「北京市海淀区人民法院」）；**团队库的 `awd-source` 只留替换过的文件名**，不写项目名、文件夹名（常带客户名称，项目已由 `awd-source-project` 记下）；团队库里笔记名与来源不论是否勾选都替换。AI 摘要在属性之后插入（`insertAfterProps`），源文件自带 front-matter 时不会被挤进正文。
- `awd-source-file` / `awd-source-project` 是存入人本机数据库的 id，同步到同事机器上指向别的东西：团队库里「打开原文件」只给存入人显示。
- AI 检索的目录行带 ` [checked]` / ` [pending]`，注入段要求优先用已核、用到待核时注明。
- 笔记默认以预览（只读渲染）打开。

地雷：
- `<button>` 在 uni-h5 会被编译成带样式的 `uni-button`，用 `<component :is="'button'">`（`tests/design-system/no-literal-button.test.mjs` 守着），并补 `font-family: inherit`。
- 跨项目「打开原文件」必须走 `leaveWorkbench`，不能裸 `uni.reLaunch`（`flush-dirty-editors.test.mjs` 守着）。
- 状态写在 front-matter 里，能改文件的人（应用内编辑、Obsidian）都能改 `awd-review`；编辑已核笔记不会退回待核。目前是信任边界，后续若要收紧在 `VaultService.write` 里处理。
- 隐藏窗口截图偶尔留下关闭弹窗的残影；`elementFromPoint` 查不到就是残影，强制重绘后再截。

## 内置公开合同模板库（dev-board#2563）

| 文件 | 作用 |
|---|---|
| `backend/src/main/resources/vault-starter-templates/` | 24 份离线内置 `.docx` 模板（~1.61 MB）：国际公开模板（Common Paper CC BY 4.0 保留多级条款编号与 v1.0 一致性、Bonterms CC BY 4.0 原版封面/设置页、General Legal CC0 1.0 官方 `docx-originals/` 原件含加州豁免雇员限定）与市场监管总局国家合同示范文本库官方原版 `.docx`（`htsfwb.samr.gov.cn` 6 份 GF 编号示范文本，`LicenseRef-PRC-Official-Model`），配 `manifest.json`（20 语种 i18n 键/SHA-256/尺寸/固定 commit 或官方 ID）与 `THIRD-PARTY-NOTICES.md` |
| `service/vault/VaultStarterTemplatesService.java` | 加载与缓存 `manifest.json`、只读预览（复用 `VaultDocumentConverter.docxToMarkdown` 并在读取前校验 SHA-256）、批量/单份幂等导入 |
| `service/vault/VaultService.java` (`importFileIdempotent`) | 幂等、绝不覆盖写入本地 Vault：先校验主文件与已有编号副本的 SHA-256（完全一致则跳过 `skipped`，避免重复生成 `(2)`/`(3)` 副本），内容有差异时自动另存副本 `名称 (1).docx`（`copied`）、走 `VaultPaths` 与 `checkLock` |
| REST | `GET /api/vault/starter-templates`、`GET /api/vault/starter-templates/preview?id=`、`POST /api/vault/starter-templates/import`、`GET /api/vault/disk-path?path=` |
| 前端 | `components/vault/VaultStarterTemplatesModal.vue`、`vaultStarterTemplates.js`；入口在 `VaultWorkspace.vue` 侧栏 `⋯` 菜单及 `VaultHome.vue` 按钮；点击 `.docx` 经 `getVaultDiskPath` + `openLocalFilePath` 直接在内置 Word 编辑器（LOWA）打开 |
| 校验脚本与测试 | `scripts/verify-vault-starter-templates.mjs`、`VaultStarterTemplatesServiceTest.java`、`frontend/tests/vault/vault-starter-templates-2563.test.mjs` |

## 「不给 AI 看」的文件（dev-board#2801）
设了标记的项目文件不能存入知识库，也不进首次引导（`VaultOnboardingService` 按 `VaultAiMarks.onDisk()` 跨全机项目跳过，写出的笔记与总目录补记 `awd-source-uid`）；存入的副本及可按 `awd-source-uid`/本机来源编号/内容哈希认出的旧副本，在 `vault_search`、`vault_read`、`contextBlock`、`VaultAskService`、`ClientAgentBuilderService`、`ImAgentService` 与 `VaultMemoryGateway` 全部过滤。设标记时经 `GET /api/vault/copies` 区分已一并拦住与认不出来源的笔记并弹窗给入口。

## 「只用本机 AI」的文件夹（dev-board#3009，2026-12-28）
文件夹（含子文件夹）只许本机的 AI 读。拦在程序里，不靠提示词；凡查不清是不是本机的，一律按云端处理。
- **判断只有一处**：`service/vault/VaultLocalAiFolders`。它登记到 `ProjectFileAccessService.setLocalAiPlaces`，所以 `canAiRead` / `aiRefusal` / `blockedFiles` 一并生效；读文件的新代码照旧先过 `canAiRead`。写永久标记、写清单的地方用 `isAiMarked`，位置不写进清单。
- **名单**在知识库根目录 `awd-local-ai-folders.json`，随团队同步：`{"version":1,"revision":N,"folders":[],"released":[],"gone":[]}`。`released` 是律师在文件夹还在时解除的，`gone` 是在程序里移走、删掉或律师确认已不在的。结构不对就算读不出，绝不当成空名单。读到的结果缓存 2 秒：在程序外改名单（同步、手改），最多约 2 秒后才生效；从没在本机设过名单、也没打开着的知识库，新出现的名单最多约 30 秒后才认到；在程序里改立即生效。占位文件、冲突副本（及其占位文件）、大小写不同的名单名都算名单，找上级文件夹时也一样（`mayHoldList`）；超过 1 MB 算读不出。
- **这台电脑的记忆**在设置键 `vault.local_ai_seen`：每个文件夹记 `HERE` / `LISTED`（名单里有、本机没见过）/ `GONE`，另记见过的最高 `revision`；更旧的名单解除不了保护。
- **旧保护只有两种办法清掉**：在程序里改名、移动、删除，或律师点「这个文件夹已不在，解除限制」。名单里和磁盘上都没有、也没有解除记录的，留作「待确认」，整个知识库按已设处理；同步、重启、缓存刷新都不清它。
- **查不清一律按受限**：名单、本机记忆、磁盘三处任何一处读不出或抛错，都算受限，不许 `catch` 后当作没有。知识库没建过才是「没有」。名单坏了由管理员重新生成；只是本机记忆坏了，谁都能在自己电脑上重置。
- **先读内容、再查标记**：凡是把对话或笔记交给模型或远程的辅助功能（下一步建议、起标题、手机助理历史、远程对话、回退记录），都要读完再查一次，不过就不发；要存结果的，存之前再查一次。标记总是先于用到笔记的回答落库，所以这个顺序够用，反过来不够。
- 已知边界：名单里有、本机从未见过的文件夹不会锁整个知识库；上级目录的查找结果缓存 30 秒。
- **谁能读到**：项目文件、工具、插件、MCP 不知道读出来给谁看，所以这些位置对**所有** AI 关闭，Word / PDF 也是。本机 AI 只有一个口：`VaultKnowledgeService` / `VaultAskService` 的摘录，前提是 `LocalModelCheck` 通过。敏感笔记永远不进目录，对本机 AI 也不进。
- **「在本机」三条都要满足**（`service/ai/LocalModelCheck`）：这一轮实际走 Ollama 通道；地址是 localhost / 127.0.0.1 / ::1；`/api/tags` 里查得到这个模型且没有 `remote_model` / `remote_host`。名字看不出来：`FROM` 云端模型建的模型可以叫任何名字；没下载过的云端名称 Ollama 会直接转走。别的本机服务（`/v1/models`）分不出，按云端处理。请求若由本机程序再转到外网，认不出。
- 名单文件在界面的文件树里不列（`vaultTree.js`），在访达和 Obsidian 里看得到。
- **用过敏感摘录的对话带标记**，之后只能用本机模型，见 `ref/ai-chat/conversations-and-runs.md`「只用本机 AI 的对话」。
- **日志不带笔记路径**：vault 的日志用 `LogSafe`，普通反馈会附后端日志末尾；`VaultSyncServiceTest.feedbackCarriesNoNotePathsFromVaultFailures` 守着。
- **AI 和插件不能移动、改名**这里面的东西（`requireNotLocalAiPlace`），否则移出来就能读；文件夹的名字也不列给它们。`project_file` 的文件夹行没有路径，要沿 `parentId` 拼（`folderPlace`），新列文件夹的地方别只看 `filePath`。
- **「AI Memory」不能设**，已设的也不能移进去：没同步的同事从官网接口读团队记忆，本机拦不到。
- 存入时的自动摘要、首次引导、客户助手的试答与发布、AI 版本工具和「AI 写说明」都按它拒绝。版本历史可能写着旧名字，所以项目里有这样的位置时整个拒绝。
- 接口 `GET / POST /api/vault/local-ai-folders`（团队库只有管理员能改，否则 `forbidden`）、`GET /api/vault/local-ai`（还差哪一步）。
- 收不回来的：设之前已发出的、已进长期记忆的；用户自己粘贴的；移出文件夹的；存在别处的原件；已发布的客户助手。新电脑从没见过名单、名单又已被删时，无从得知。同事的旧版本不认名单。文案不许承诺得比这更多。
- **新开一条会把笔记内容交给模型的路，先加进 `VaultLocalAiEgressTest`**：本机假云端记下全部请求，每条路走两遍，设了查不到标记词，放开后查得到（只有首次引导的两步除外，它放开时也不带笔记内容）。`ProjectFileAccessService` 看不见的路（直接读盘、历史、已发布的副本）只有它能抓到。已覆盖的还有子任务、太长后压缩重发、长对话摘要、被拒后换备用模型、回答途中改账户、自动标题。

## 已知地雷

- 本机在含空格的 worktree 路径里跑 `mvn test` 会挂（surefire fork）；拷到无空格目录跑，见 KB `awd-ci-and-pr-hygiene`。
- `<img src>` 嵌入直连 `/api/vault/raw`：单机模式 `getUserIdFromSession` 恒为本机用户，所以不需要会话头。服务器模式下该接口 404。
- rail 新增「团队知识库」会改变工作台截图：Marketing screenshots 基线需按 KB 更新。

## 验证

- 后端：`mvn -o -q test -Dtest='Vault*Test'`（路径安全、链接解析、重命名改写、冲突、`.trash`、监听实测、docx 转换）。
- 前端：`npm run test:vault`；`check:nav`、`check:nav:full`、`check:emits`、`check:locales`。
