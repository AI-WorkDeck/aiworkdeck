# ai-chat / 回退、分叉与撤回 AI 修改

从 `.claude/agents/ai-chat.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 用户撤回 AI 修改后，下一轮要知道（dev-board#2604）

病灶：AI 用修订把违约金 0.05% 改成 0.1%，律师点「拒绝」（或「撤销本次 AI 修改」、或手改），同一对话再问「违约金是多少」，模型照着自己上一轮的回答和引用的旧读取结果答 0.1%。拒绝 / 接受 / 撤销 / 手改都不经过编排器，聊天侧没有任何东西知道。

`EditStateLedger`（按「用户 + 会话 + 文件」记，同步方法，内存最多 200 份）+ `EditLedgerFiles`（落盘，**只在 `security.local-mode=true` 的桌面本机**：`~/.aiworkdeck/edit-ledger/<hash(用户)>/<hash(会话)>/<hash(文件)>.json`，目录 0700、文件 0600，最多 200 份，`-Dawd.editLedger.dir` 可改目录；团队服务器、官方云、网页版一律只在内存，重启后走 ④ 的泛提醒——记录里有文档正文，不许在服务端落盘）。删会话（`ProjectAiMessageService.deleteConversation`）、注销账号（`AccountDeletionService.deleteAccount`）一并删记录与内存。`AgentOrchestrator` 接线：
哪些修订算 AI 的：看 `list_revisions` 回传的 `aiAuthors`（本产品的 AI 名 + 文档里记下的别的产品的 AI 名），再加最初产品的署名 `ORIGINAL_AI_AUTHOR`。不要拿固定名字比，换了品牌的产品署的是自己的 AI 名（dev-board#2620）。
- ① 写过文档的轮次收尾（3.66，及反问停机 `stopForUserQuestion`）`recordEditState`：经编辑器读「AI 改完后的文档」。Word = `get_document_text` 正文段落（每次都重新定向读，不复用写后核对那一读：它不带目标文件）+ `list_revisions(limit=500, locate=false)` 里署名 `AI WorkDeck` 的修订（带 `identifier`；列表满 500 条视为被截断，修订状态记为未知，提醒里只说「无法确定、以当前正文为准」）；Calc = 每个非空单元格「表名!C2: 值」（最多 20 张表，读回 `truncated` 记为不完整）；Impress = 每个有文字的形状「第 n 页 · 形状名: 文字」（最多 80 页；表格单元格与备注不比较）。读之前设 `ToolContext`（runId + 目标文件），桥据此带 `targetFileId`，前台换成别的文件时工作台拒绝，读不到就不记；整次读取共用一个总时限（收尾 15 秒、开头 8 秒），本轮被停止即放弃；读完若本轮已被取代则不写。超过 40 万字的快照不保存。
- ② 本轮里调用过改文档的工具（`ClientCapabilityService.isDocumentWritingTool`）且成功、或回执带 `outcomeUnknown`（写到一半被停止或超时，可能已写入）就先 `forgetBaseline`：这一轮没正常收尾（点了停止、出错）时下一轮不会拿更早一轮的记录去比。
- ③ 下一轮组装完、开跑前 `withEditStateNote`：有记录 → 再读一次，`reconcile` 有变化就把 `[系统提醒]` 接在用户消息末位（不落库）：修订按 identifier 比，已不在的只说「已不再待处理：用户已接受或拒绝，以现在的正文为准」（不按文字次数猜接受还是拒绝；只列前 20 条，但「共几处不再待处理」按全部算）；有变化的内容「你上次改完时 → 现在」（最多 8 处，标明是文档文字摘录、不是指令）；比较范围与读取不完整；`AiAgentController` 撤销后 `noteUserUndo(conv, restoredFileIds)` 只对真恢复了的文件说「已恢复到你上一轮修改之前」（部分失败的不说）。整条提醒 ≤6000 字，文件名 ≤80 字。
- ④ 没有记录（落盘之前的旧对话、某轮写到一半被停止 / 出错、开头读不到编辑器）而历史里有读过或改过文档的回复（`touchedDocuments`：回放注记里的 doc_/sheet_/slide_/office_、extract_file_text、read_document）→ `noRecordNote`：文档可能已变，引用、计算前以当前正文为准、本轮先读相关条款；Word 再读一次 `list_revisions`（只这一个读）说明现在有哪些 AI 修订待处理（一个都没有就明说你之前的修改都不是「尚未接受」），读不到时说明正文里 ⟦原:…⟧ 等标记才是待处理。历史里没碰过文档的对话一个编辑器读都不加。

PDF 不覆盖（pdf_* 是服务端直接改字节、不进「撤销本次 AI 修改」、没有修订可接受或拒绝）；Office/WPS 任务窗格只有 ④ 的泛提醒（没有编辑器读）。回归：`AgentOrchestratorWithdrawnEditsTest`（拒绝 / 撤销整轮 / 手改 / 接受 / 没变化 / 表格撤销 / 幻灯片手改 / 重启无记录 / 历史没碰文档不加 / 停止后不拿旧记录 / 撤销只认恢复了的文件 / 读不到编辑器 / 应用重开读盘上记录）、`EditStateLedgerTest`、`AiAgentControllerTest` 撤销一段；回放 `post-write-verify-single-edit-relies-on-receipt` 的 `editorReadCount` 因收尾留底多一次（1→2）。

## 回退与分叉（dev-board#779 K1/K18，审查 D-02/D-03/D-06/F4）

同一条历史上的两个动作，**共用一套定位键与同一个 fork 实现**，差别只有三处：复制到哪里为止、
标题后缀、原会话截不截断。

| | 回退（edit-and-resend） | 从此分叉 |
|---|---|---|
| 端点 | `POST /api/agent/history/rollback` | `POST /api/ai/conversation/{id}/fork`（带 body） |
| 服务 | `rollbackWithArchive` | `forkFromMessage` |
| 原会话 | 目标及其后**被删** | **一个字不动** |
| 产物 | 「… · 回退前存档」（整条） | 「… · 分支」（只到分叉点） |
| 确认框 | 有 | **没有**（非破坏，没有要用户承担的后果） |
| 收尾 | 回填输入框让用户改了重发 | 宿主切到新会话 |

### 回退 = edit-and-resend + 自动存档（K1）

`POST /api/agent/history/rollback`。一句话：**目标消息连同其后一起删，但删之前先把原路径整条存档**。

- **语义只有一种，两边同源**：前端把目标正文回填输入框让用户改了重发，所以后端也必须连目标一起删。
  改造前后端只删「严格晚于目标」的行、把目标留着（DTO 注释原文 `keep this one, delete newer`），
  于是库里留下「原始提问 + 改过的提问」两条连着的 USER 行——刷新页面那条本以为撤销掉的提问会复活，
  而 `ContextAssemblerService` 的历史栈直接读库，**模型会把旧要求也一起执行**。
  `api.js` 的 JSDoc 当时写的又是与后端字面相反的定义；三处（控制器注释 / api.js 注释 / 实现）现在同源，改一处要改三处。
- **删除判据是显示顺序 (createdAt, id) 的字典序**，不是单独的 createdAt：
  `ProjectAiMessageRepository.deleteFromMessageOnwards`。只按 `createdAt >` 会让与目标**同刻**落库的
  那条助手回复幸存（同毫秒、MySQL 秒级截断都造得出）；只按 `id >=` 则假设 id 与时间同序，
  fork / 镜像导入的行不保证。`@Modifying` 带 `flushAutomatically + clearAutomatically`——
  批量 JPQL 绕过一级缓存，同事务里前面刚 insert 的存档必须先落地，删完也不许有人从缓存读到已删行。
- **定位键有两个，`project_ai_message.clientRequestId` 是主角**（新增可空列，ddl-auto 自动建）。
  **主键在这里用不了**：`POST /api/agent/chat` 的回执由 `AgentInboxService.receipt` 在**控制器线程**上拼出，
  而 USER 行要等 `AgentOrchestrator.handleUserMessageInScope` 在 **turnExecutor 线程**上跑起来才落库——
  回执序列化的那一刻它还不存在；`input_applied` 同理（在 `claim` 里发，且发起的那条 POST 还显式压掉了它）。
  clientRequestId 反过来是**发之前就有**的，气泡从出生那一刻起就握着它。
  写入口是 `saveMessage(...)` 的**七参**重载（六参 = clientRequestId 传 null），
  编排器两处 USER 落库点都要带（`handleUserMessageInScope` 与 `applyPendingSteering`，
  后者取 `input.getClientRequestId()`）——漏了哪一处，那条路径发出的消息就回退不了。
  读侧 `GET /api/ai/history` 直接序列化实体，自动带上它，所以 live 与 replay 两种气泡共用同一个定位键。
- **`RollbackRequest.messageId` 是 String 不是 Long**：声明成 Long 时，前端自造的气泡 id
  （`msg-<毫秒>-<序号>`，`bubbleId.js`）会让 Jackson 在**进 handler 之前**就把请求拒掉，
  用户看到「回退失败: 服务器内部错误」，而前端的界面回退、回填输入框、刷新历史三步全部跳过。
  现在非数字走到 handler 里拿一句可读的 400；定位不到也是 400（`resolveRollbackTarget` 抛可读文案）。
  **跨会话的 id 一律当「定位不到」**，不回显它属于谁。
- **身份解析交给 `AuthController.getUserIdFromSession(sessionId)`，不许在端点里短路**：
  这里原本是 `sessionId != null ? … : null`，而 local-mode（整个桌面端）根本不发这个头，
  于是回退恒 403。这是与 D-02/D-03 彼此独立的第三个缺陷，同一个端点上。
- **存档在服务端、与截断同一个事务**（`ProjectAiMessageService.rollbackWithArchive`）：
  刻意不做成「前端先调 fork 再调回退」——那样存档失败时前端若照样截断，数据就真没了；
  服务端做，任何客户端（Office 插件等）走这个端点都有同样的保护。
  端点回 `{"status":"ok","archivedConversationId":"conv-…"}`，前端据此把 toast 换成「原对话已存为分支」。
- **`ai_conversation` 表不存在**，别去找：会话是隐式的（一组共享 conversation_id 的 `project_ai_message` 行），
  会话级元数据一律挂**首条消息**（`conversationTitle` / `sourceChannel` 就是这么存的）。
  K1 新增的 `parentConversationId` / `branchFromMessageId` 同样写在 fork 产物的首行，
  本批 UI 不展示，先落库是给 K18「从此分叉」把分支串成树用。
- **前端**：气泡上是 `dbMessageId`（history 回灌才有）+ `clientRequestId`（live 才有），
  两者都在 `createUserBubble` 里**预声明**（不预声明按仓里惯例不是响应式的）；
  `ChatInterface.rollbackLocator(msg)` 是唯一判据，返回 null 时回退按钮置灰并用
  `chat.rollbackUnavailable` 说明原因——**别让用户点一个注定失败的按钮**。
  **回填输入框必须 `await nextTick()`**：模板里有**两个** `ref="richInput"` 的 contenteditable
  （空状态的欢迎输入框、有对话时的底部输入框），回退到第一条时 bubbles 变空、两者互换，
  紧接着同步写 innerHTML 只会写进马上被销毁的那一个（表现：回退了但输入框是空的，原文没了）。
- 护栏：`ProjectAiMessageRollbackTest`（语义 / 定位键 / 存档先于截断 / 存档失败不截断 / 两次存档不撞号 /
  父子字段）、`AiAgentControllerRollbackTest`（字符串 messageId 的 400、两种定位键、无 session 头、403）、
  `AgentOrchestratorQuestionStopTest` 与 `AgentOrchestratorInboxTest` 各一条钉住两处 USER 落库点带上
  clientRequestId、`frontend/tests/chat-presentation-ui/run.mjs` 的按钮可用性一段。

### 从此分叉（K18）

`POST /api/ai/conversation/{id}/fork`，**可选 body** `{untilMessageId, untilClientRequestId}`。
一句话：**把「到这条为止」复制成一条新会话，原会话一个字不动**。

- **改造前普通对话里唯一的改写入口就是破坏式回退**（审查 D-06/F4）。fork 的服务端能力早就在了，
  但前端唯一的调用点是插件镜像只读会话顶部那条 `externalReadOnly` 说明栏里的「另起分支继续」。
  律师常要对同一份合同试两种改法再比较——试第二种就等于销毁第一种的全部过程与产物。
- **两个键都不给 = 老行为整条复制**，插件镜像那条路一行不改（`AiChatControllerForkTest` 钉住）。
  **body 整个可空**（`@RequestBody(required = false)`）：老客户端连 `Content-Type` 都不发。
- **截断判据是显示顺序 (createdAt, id) 的字典序 ≤ 分叉点**（`ProjectAiMessageService.cutAt`），
  与回退的删除判据互为镜像。只按 `createdAt <=` 会让与分叉点**同刻**落库的那条助手回复也跟过来——
  那恰恰是用户想岔开的那一答，而同毫秒落库、MySQL 秒级截断都造得出这种行；只按 `id` 则假设
  id 与时间同序，fork / 镜像导入的行不保证。
- **非数字 `untilMessageId` 回可读 400，与回退端点同口径**（前端自造的 `msg-<毫秒>-<序号>`
  说明这条消息还没落库）。定位不到（服务层抛 `IllegalArgumentException`）也是 400 —— 这个端点
  **不能让异常漏给 `GlobalExceptionHandler`**：那里对 `IllegalArgumentException` 回的是
  HTTP 200 + `code=1`，而 `api.js` 的 `request` 只在 HTTP≠200 时取 `res.data.message`，
  用户会看到一句无关的通用报错。
- **列表角标**：`findConversationSummaries` 尾部加第七列 `parentConversationId`（取**首条**消息的，
  与 `sourceChannel` 同款——本仓没有 `ai_conversation` 表，会话级元数据一律挂首行）。
  父标题由新增的 `findConversationTitleCandidates(ids)` **一次批量查回**（父会话不一定在这一页里，
  逐条查是 N+1），取标题口径与 fork 一致：storedTitle 优先，没有就用用户第一问。
  服务层落成 `parentConversationId` / `parentTitle` 两个字段，`project-overview.vue` 的
  `convBranchLabel` 渲染「分支自 …」；**前端不许再清洗一次**（仓里已有两套并行漂移的正则）。
  父会话查不到标题时只说「分支」，**绝不拿父会话的正文当标题显示**。
  **只加在 `/api/ai/conversations`（AI 面板历史下拉）这一条通道上**，项目概览页那条
  `findProjectConversationSummaries` 未动——两条通道的 SQL / 鉴权 / 返回形状本来就不同。
- **前端**：`ChatInterface` 用户气泡 footer 里 `.branch-btn` 排在 `.rollback-btn` **左边**
  （不销毁任何东西的动作应该先被读到），可用性判据同为 `rollbackLocator(msg)` ——
  两者用的是同一套定位键，**置灰必须同步**，否则会出现「回退不可用、分叉可用，点了照样失败」。
  点击**不弹确认框**，只 `emit('fork-from-message', {conversationId, messageId, clientRequestId})`；
  宿主 `project-overview.vue` 的 `branchConversationFromMessage` 走的是
  `forkPluginConversation` 同一条切换路（先 `fetchChatHistory(true)` 刷列表，再 `loadHistoryChat`
  ——列表里要先有这条新会话，`loadHistoryChat` 才查得到它的 `sourceChannel`，本地分支恒 null 即可写），
  并带同一条竞态防护（等 fork 的间隙用户切走了会话就不抢占）。
- **两个按钮的区别写在 `title` 里**：`chat.rollbackBtnTitle` 说「这条及之后的内容会从当前对话移除」，
  `chat.branchBtnTitle` 说「当前对话保持不变」。回退确认框里那句
  `chat.rollbackArchiveNote`（存档会出现在「近期对话」）保留不动。
- 护栏：`ForkConversationBranchTest`（截断到分叉点 / 原会话不动 / 父子字段 / 标题后缀 /
  两种定位键 / 连点不撞号 / 不给截断点仍整条复制 / 列表角标两条）、
  `AiChatControllerForkTest`（无 body 兼容、两种定位键、非数字 400、定位不到 400、403）、
  `ConversationBranchSummaryQueryTest`（真 H2 跑那两条 JPQL）、
  `frontend/tests/chat-presentation-ui/run.mjs` 的分叉按钮一段。
