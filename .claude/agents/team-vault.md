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
| 前端 | `components/vault/VaultWorkspace.vue` | 标签内容：树 + `PlainTextEditor`（`vault` 适配器）+ 反向链接栏 |
| 前端 | `utils/vaultLinks.js` | `[[` 补全、链接样式、Cmd/Ctrl+点击、markdown-it 的 wiki 链接/图片嵌入插件 |
| 前端 | `pages/project-overview/vaultTab.js` | 单例标签 `tabType:'vault'`、id `'vault'`；rail 键 `vault` 是启动器（`panelSwitching` 直接 `openVaultTab()`） |
| 前端 | `components/vault/VaultSaveDialog.vue` | 存入知识库（AI 回答 `message-action: save-vault`；文件树右键 `save-to-vault`） |
| 前端 | `components/settings/VaultLocationSetting.vue` | 设置里的位置（更改/恢复默认），仅桌面端 |

## 契约

- **位置**：`SystemSettingService` 键 `vault.path.<scope>`（空=默认）；`vault.scope` 缓存 `<scopeKey>\n<团队名>`。scope 为 `team:<id>` 或 `personal`，经既有 `AccountService.fetchTeam()` 刷新（打开知识库、同步回 403、运行期间每 6 小时），失败沿用缓存。默认 `${user.home}/AI WorkDeck Vault/<团队名|Personal>`——桌面端给后端 `-Duser.home=<AWD_HOME>`，隔离自动成立。
- **版本号** = 文件字节的 SHA-256（不用 mtime：exFAT/SMB 只有 2 秒精度）。已存在的文件必须带 `expectedRevision` 才能写（不带 = 409，禁止盲写）；大小写不同的同名文件视为同一个（`caseVariant`）。冲突回 409 `conflict`（`revision`，文件已删时 `exists:false`），前端给「载入磁盘版本 / 保留我的修改」。
- **前端适配器**：每篇笔记一个 `vaultNoteAdapter`，路径与版本在创建时绑定；`PlainTextEditor` 在 mounted 里把 `vault` prop 存成 `_vault`。卸载兜底保存因此永远写回它自己那篇；「载入磁盘版本」先 `discard()` 旧适配器。编辑器经 `registerVaultEditor` 登记到 `_plainTextRefs.vault`，切项目/退出登录/退出应用随 `flushDirtyEditors` 落盘。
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
- **只认完整的回答**（`TeamAnswer`）：团队要有有效 id 与名称；「不在团队」要明说（`team:null` 且带 `invites`，或唯一一行 `no_team` 且 `available:false`）。其余一律不改，也不记为核对过。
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
| `service/vault/VaultOnboardingService.java` | `scan`（只读：可整理文件、按类型计数、跳过原因、费用估算）→ `start` 后台任务：每份 `VaultDocumentConverter.toMarkdown(Path)` → 辅助模型出 `{title,category,summary,points,tags}` → 一次归类调用 `{folders,related}`（失败退回各自分类 + 共享标签互链）→ 每份一篇笔记（front-matter tags/source、摘要、要点、相关笔记 `[[…]]`、原文全文，原文里的 `[[` 转义）+ 根目录 `总目录.md`。笔记名与知识库里已有笔记名不重名（链接不歧义）。进度 `<user.home>/.aiworkdeck/vault-onboarding/job.json`：暂停/AI 不可用/退出后接着做，已读的不重读、已写的不重写（同内容同名文件认领）。AI 抛异常 = 暂停（`ai_unavailable`），回包不合格 = 该份 `ai_failed` |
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

## 已知地雷

- 本机在含空格的 worktree 路径里跑 `mvn test` 会挂（surefire fork）；拷到无空格目录跑，见 KB `awd-ci-and-pr-hygiene`。
- `<img src>` 嵌入直连 `/api/vault/raw`：单机模式 `getUserIdFromSession` 恒为本机用户，所以不需要会话头。服务器模式下该接口 404。
- rail 新增「团队知识库」会改变工作台截图：Marketing screenshots 基线需按 KB 更新。

## 验证

- 后端：`mvn -o -q test -Dtest='Vault*Test'`（路径安全、链接解析、重命名改写、冲突、`.trash`、监听实测、docx 转换）。
- 前端：`npm run test:vault`；`check:nav`、`check:nav:full`、`check:emits`、`check:locales`。
