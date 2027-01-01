# ai-chat / 「不给 AI 看」的文件

别的领域文档说「契约见 ai-blocked-files.md」指的就是这份。

## 「不给 AI 看」：一个判断，处处照它（dev-board#2801，2026-12-27）
律师给原件设标记后，AI 只能读脱敏后的那份。
- **总开关（0.100.0 起，默认关）**：`files.ai-blocked.enabled`（环境变量 `AWD_AI_BLOCKED_ENABLED`），读 `AiBlockedFeature.on()`；前端经 `GET /api/app/language` 的 `aiBlockedFiles` 拿到，`aiAccess.js` 的 `aiBlockedFeatureOn()`。关着时界面不出现这项功能、文字不提它，律师不能设或清标记（`PUT …/ai-access` 回 404），已有的标记照样挡 AI，只换中性说法；手机端 OPEN（`DesktopRefHandler`）照 0.99 打开。还原（复敏）出来的文件照样带标记，另记 `aiBlockRestored`（同样 `updatable=false`，写走 `markAiBlockRestored`，副本经 `inheritAiBlock` 继承，不进 tree.json），关着时拒绝用 `restoredNotice()`、对话提示 kind 为 `ai_blocked_restored`、前端令牌 `fileTree.aiAccessRefusalRestored`。测试 JVM 由 pom 的 argLine 设为开；关着的行为见 `AiBlockedFeatureOffTest`。
- **判断只有一处**：`ProjectFileAccessService.canAiRead(file)`；拒绝用同一句（`aiBlockedNotice` / `aiRefusal`，带脱敏副本的名字和编号，**绝不带原件名**）。`ProjectFile.aiBlocked` 三态：null = 从没设过，true = 不给，false = 律师明确改回（清单里的 true 盖不过它）。`aiRedactedFileId` 指向副本，`aiBlockedAt` 在每次从可看变成不给时重记，已经不给的再设一次不动它。
- **还有一种按位置的**（dev-board#3009）：放在知识库「只用本机 AI」文件夹里的文件，`canAiRead` 同样为假，但没有标记列，换个位置就变。写永久标记用 `isAiMarked`。规则见 `team-vault.md`。
- **还在解压的位置**（dev-board#3044）：从开始解压到提交，暂存处和正式位置按路径一律不可读，这时还没有行，也就没有标记可查。直接读盘的代码用 `aiBlockedOnDisk` / `aiRefusalOnDisk` 就已包含；名单要在读盘前现取，别长期留着。规则见 `ref/version-control/local-folders.md`。
- **标记四列（`aiBlocked` / `aiBlockedAt` / `aiRedactedFileId` / `aiBlockGuessed`）不随 `save()` 走**：映射是 `updatable=false`，改只能走 `ProjectFileAccessService.storeAiBlock`（→ `ProjectFileRepository.updateAiBlock`）。在实体上 set 再 save 不会生效，测试造样本也一样。这样别的线程拿着旧行保存，冲不掉刚设的标记。
- **查不到记录就拒绝**（`noRecordNotice`），没有检查服务时也拒绝。比路径一律先过 `ProjectFileAccessService.pathKey`（Unicode 写法、斜杠），别自己 `equals`。
- **本地文件夹的文件会被别的程序挪动**：`LocalFolderAiMarks` 把标记接到改名、换文件夹后的行上；离开过的路径记在 `RememberedAiMark`（存盘，重启还在），回来就接上。改名同时改了内容、认不准是哪份时先设上（`aiBlockGuessed`），由前端问律师一次。
- **重启后续跑**：该用户能读的项目里，有文件在这一轮开始之后被标记，就不续（`/resume` 回 `reason: ai_blocked`）。`GET /api/files/{id}/text` 两种口径都拒绝已标记的文件，朗读导入和合同审阅卡都走它。
- **只有律师能改**：`PUT /api/projects/{pid}/files/{fileId}/ai-access`（要写权限，客户拒绝，记 `file_ai_block` / `file_ai_allow`）。不许给 AI 工具、插件或 MCP 开这个口。
- **新写一处读文件内容的代码，先过这个判断**，再改 `backend/src/test/resources/ai-blocked-readers.txt`：`AiBlockedReadersTest` 按类数那几个读取方法名出现的次数，次数变了或来了新类就红。它只比对文字：换别的方法读、判断不在读取那条路上、只发名字不读内容，都看不见，靠人看。
- **新加一个工具（注册工具、MCP 工具、插件宿主服务）要在 `ai-blocked-tools.json` 写一行**：真实可用的参数，归进 `checks`（要亲眼看到它对原件问过 `canAiRead`）、`lists`（批量过滤，看不到逐份判断，改核对内容）或 `unrelated`（写理由）。`AiBlockedFileAcceptanceTest` 照表问三遍：没设、设了、改回来；没登记、参数不对、报错、超时都红。`office_*` 读的是律师在外部 Word / Excel / PowerPoint 里自己打开的文件，认不出是哪份，单独计数；带文件编号参数的照样要登记。
- 工具结果的统一出口（`ToolRegistry.execute`）遮掉被标记文件的名字；`source="plugin-ui"` 是律师自己的面板，不遮。
- 副本、比对稿、转换件、打包件用 `inheritAiBlock` 跟着原件走；向量索引、知识检索、标签、记忆条目按来源文件过滤。
- **旧对话**：设标记以前读到的工具结果，发给模型时换成「原件内容已移除」，库里不改，改回后照旧；助手自己写过的正文和律师打的字不动。设标记后的第一轮发一次 `ai_blocked_earlier`。
- `context_notice` 的 `ai_blocked`：`detail` 是「副本编号/副本名」，前端按第一个 `/` 切（`utils/aiAccess.js` 的 `redactedCopyOf`），没有副本时为空。
- **项目记忆不自动清**：设上后有内容才提示律师，去设置 › 记忆自己看、自己清（「查看并清理」带 `service: 'project'`，`KeptMemory` 的 `scope` 直接打开较长的笔记里的本项目记忆，不停在「AI 记住的」那一页；`memoryToOpen` 指着某一句时以那一句为准）。`GET / DELETE /api/ai/memory/facts?spaceId=` 是 AI 自己记的项目要点卡（不是文件），清要写权限。
- **「先问再记」不带文件内容**：`KeepAskService` 只把律师自己打的话交给小模型（`KeepRequest.spoken` 去掉粘贴的整块）。`MatterNames` 会拿项目文件正文在本机比对名称，只返回要记的那句话里本来就有的词，不进提示词；标了的文件**故意不排除**，否则它的当事人名称会被当成通用习惯存到所有案件。
- 收不回来的：已经发给模型的内容；律师自己粘贴、引用或打出来的原文；Word 任务窗格里认不出是哪份文件的原件；设标记时正在跑的那一轮。界面文案不许承诺得比这更多。
