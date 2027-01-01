# office-addin / 会话、SSE、插话与标签流

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件（节选）

- `office-addin/taskpane/lib/sse.js` — SSE 消费 + **断线自动重连**：指数退避 1s 起上限 30s；心跳（后端 15s 一次）缺失 40s 判死连接主动重建；首连失败不重连（ready reject 即时报错）；onClose 只在主动 close 时触发，重连状态走 onStatus。另含 `createTagStreamParser`（标签流→主文本/思考/反问三路，见下方「标签流解析」契约），回归用例 `taskpane/lib/sse.test.js`（`node --test office-addin/taskpane/lib/sse.test.js`，零依赖，插件仓没有测试框架）。

## 核心契约（节选）

- **发送路径（批次 5 性能）**：会话签发（`POST /api/agent/conversations`）与 SSE 建连提前到 `preconnect()`——进面板/切项目（activateSession）与「新对话」时就做完，send 只剩「读文档 ‖ 兜底 preconnect → POST /chat」两件并行事。每轮四段耗时经 `console.info('[AddinPerf]', {...})` 输出并存 `lastPerf`（docReadMs/docChars/docReused/connectMs/chatAcceptedMs/firstTokenMs/totalMs），不上报遥测。
- **SSE 事件**：消费 text_delta/bubble_end/error/cancelled/run_state + `client_action`（仅 tool=office_command）。run_state 仅在断线重连后消费：漏掉终态事件时按状态兜底解锁输入框——首连的 run_state 不能当终态看（send 已先置 streaming）。**状态分两档，不许合成一个 stillRunning**：`generating`（RUNNING）置 streaming 等正文（输入框不锁，此时发送走插话，见下条）；`awaitingUser`（AWAITING_APPROVAL/**AWAITING_INPUT**）轮次没结束但球在用户这边，**必须解锁输入并给一行 notice**——任务窗格没有桌面端的「继续」按钮，答案/确认就是新一轮普通用户消息，锁着输入等于让用户永远答不上话。run_state 的 status 是枚举名（大写）、bubble_end 的是小写字面量（`awaiting_input`），比对前统一大写。
- **运行中插话与停止（用户控制 2/6）**：streaming 时 `send()` 分流到 `steerRunningTurn`：同一个 `buildChatPayload`（与正常发送字段完全一致，只多 `submissionMode:'steer'`，因为 AgentInbox 会持久化请求体、在安全边界按它的 activeContext/附件重新组装上下文），不新建助手气泡、不等 `pendingOfficeResults`。`postChat` 现在返回受理回执（`AgentInboxService.Receipt`，旧后端/非 JSON 回 null）。用户气泡带 `steer/receipt/inboxId/clientRequestId`，receipt 四值：`pending`（尚未读取）→ `applied`（回执直接 applied，或 SSE `input_applied` 按 messageId/clientRequestId 命中）；`held`（本轮以 cancelled/error/paused/awaiting_* 收尾，后端按设计暂停队列，它会在用户下一条消息开跑后的第一个安全边界被读入——**正常 finished 才自动接续**，见 `AgentOrchestrator.endRunAndDrain`）；`failed`（POST 失败）。读入时 `beginSteeredSegment`：先 `parser.flush()` 再切段，上一段收尾（空段删掉），插话挪到列表末尾，后续正文另起气泡，并重新置 streaming（自动接续时上一轮已收尾解锁过）。不认识的 `input_applied` 只在 streaming 时切段、不补气泡（空闲时多半是重放，切段会把界面错置回「在跑」）。**停止不再先关 SSE**：`stop()` 在轮次运行中置 `stopping`（按钮/占位/待定行显示「正在停止…」，停止中不收新消息），`postCancel` 返回「值不值得等 cancelled」（HTTP 失败/网络失败/`cancelled:false` 为 false → 当场本地收尾）；收到 `cancelled` 才收尾并关连接（连接生命周期仍是「停止即关」，只是关在确认之后）；15 秒兜底到点本地收尾并提示 `stopUnconfirmed`。无轮次时 `stop()` 保持原来的硬收尾（测试清理也靠它）——**测试桩的取消接口回 `{}` 等于「打中了」，会等 cancelled**，清理用的桩要回 `{cancelled:false}`。界面：有字时发送键与停止键并排；占位语 `inputPlaceholderSteer`；待定行与气泡内 `prep-line` 在没有 toolPrep 时显示运行中命令的展示名（`runningTool`，取本气泡最后一个 running chip 的 `commandDisplayName`）。回归：`chatSession.test.js` 后四例（还原「streaming 即 return」或「先关 SSE」即转红）。
- **标签流解析（`createTagStreamParser`）**：主文本 = 裸文本 + `<final>` + `<question>` 正文（与桌面端 useAgentStream 同语义）；思考 = `<thinking>`；`<question>` 内的 `<option>` 子标签不进正文，闭合时整块经 `onQuestion({options})` 交给界面做按钮（无选项则回落输入框作答）。点选项 = `chatSession.answerQuestion(文字)` → `send(文字)`，选项原文原样当用户消息（短、像人话，因此不需要契约 D 的 displayText），**不清空输入框草稿**。**未知标签默认不外漏**：形状像协议标签（全小写 ASCII snake_case，≤24 字符）的未知标签只吞标记、内容按外层上下文继续渲染（连内容一起吞会在后端改标签名时给出空气泡）；其余尖括号（`<甲方>`、`<Party A>`）一律当正文——判据是「协议标签的形状」，不是「所有尖括号」。**非标签候选串只放行 `<` 本身、从下一字符重扫**（dev-board#70）：候选串是「`<` 到最近的 `>`」，正文孤立 `<`（如「净利润<0」）时它会把真正的 `</thinking>` 包进去，整段放行=闭合被吞、标签栈错位、后续工具载荷全部漏进思考区；逐字节流式因 PARTIAL_TAG_RE 早失配踩不到，**一次性喂入的历史回放必踩**——所以解析器改动必须同时跑单发与逐字节两组用例（sse.test.js 已钉住）。
- **显示内容 ≠ 发送内容（契约 D）**：历史里 USER 一条的正文取 `displayContent || content`（模型看 content、用户看 displayContent）。插件自己目前**不上送** `displayText`（没有计划审批卡那类要代拟回喂文案的场景），需要时在 `chatSession.send` 的 postChat payload 里加该字段即可，`api.js` 的 postChat 是整体透传。

## 已知地雷（节选）

- SSE 重连语义：onClose 只在主动 close 触发；改 ChatView 的 streaming 解锁逻辑时记住四条路径（bubble_end/error/cancelled 正常终态、onClose 主动关、重连后 run_state 兜底、停止确认超时的本地收尾），以及插话读入（`input_applied`/applied 回执）会把 streaming 重新置起。
- **建连有三种来源，run_state 三种读法**（chatSession.js 的 handleRunState）：回灌（restorePending=true，首个 run_state 是权威状态，generating 则锁输入续写、awaitingUser 则只给 notice 不锁）、**预连**（无 restorePending 无 streaming，run_state 必须零副作用——两个分支都不进）、send 兜底（streaming 已置起，只有 everReconnected 后才用 run_state 解锁）。加预连类的新调用点时先确认它落在哪一种。
- **会话失效自愈必须覆盖 chat，判据是「服务端有没有落库消息」而不是本地消息数**（dev-board#715）。归属校验在 `GET /api/agent/connect` 与 `POST /api/agent/chat` 上是同一个 `canUseConversation`，所以两条路必须同一套自愈：403/404 且会话在服务端**没有落库消息**时，丢弃 conversationId → 重新签发 → **自动重发一次**这条消息（`chatSession.canHealConversation` / `renewConversation`，`postChat` 的 Error 带 `status`）。两个易踩点：① 只给 connect 做自愈是不够的——SSE 的重连循环把 403 吞在退避里只显示「正在重连」，而每条 POST /chat 当场 403，症状是「每条消息都失败，只有点新对话才恢复」；② 旧判据 `!messages.value.length` 在**发送路径上永远不成立**（`send()` 在调 preconnect/postChat 之前就把用户气泡推进了 messages），那段自愈只有进面板那一次能走到，等于一半是死代码。重发前必须 `closeConnection()` 并重建连接（连接绑在旧会话 ID 上，`ensureConnection` 会当成「已连好」直接返回），并**重建 activeContext**（新会话在后端没有 `InlineContentCache` 条目，沿用只带哈希的那份等于把正文抽空）。有落库消息的会话 403 是归属问题，换 ID 修不好也不许悄悄丢历史，走 `conversationDenied` 文案。三条文案（`conversationRenewedNotice` / `conversationExpiredRetryFailed` / `conversationDenied`）受 4010 红线约束，不许含「登录/未授权/请先」。
- **等用户的状态不许锁输入**：AWAITING_APPROVAL/AWAITING_INPUT 下后端没有在生成任何东西，插件又没有「继续」按钮——把它们并进「仍在跑」会让输入框永久锁死、用户答不上话（AWAITING_APPROVAL 曾有这个隐患，随 AWAITING_INPUT 一并改掉）。
- **省传只在上一轮 bubble_end 之后启用**：出过 error 的会话（含旧后端不认 inlineContentHash 的情况）整场退回恒传全文；`crypto.subtle` 取不到（非 secure context）时哈希为空串，同样恒传全文。改 docCache 的提交/失效时机要同时想「旧后端把只带哈希的请求当无正文」这条降级路径。
- **两个任务窗格共用一个 conversationId 在后端抢同一条 SSE 通道，互相顶掉**。
  实证：2026-08-29 21:24:30–21:33:2x 约 9 分钟，`SSE connection established` 稳定 58 次/分钟；
  nginx access log 每条 `GET /api/agent/connect/... 200 95`（只发出 `connected` 就断）。
  同一会话的 officeHost 在 21:25:25 `WORD -> POWERPOINT`、21:33:11 `POWERPOINT -> WORD`。
  成因：`awd_addin_conv_{projectId}` 不带宿主，而三宿主任务窗格同一个页面地址、同一个源，
  localStorage 共享——与 2026-08-28 已修的 PluginStorage 窗格 id 共用键是**同一类地雷**，当时漏了会话 id。

**新增契约**
- **一个窗格同一时刻只许有一条会话，SSE 通道必须绑在它身上**（dev-board#764，2026-09-21 真机 Mac Excel）。
  `preconnect()` 有 in-flight 去重（`preconnectInFlight` + `preconnectGen`，按 `generation` 判等），
  `ensureConnection()` 另记 `connectionConvId` 并在与当前 `conversationId` 不符时换通道。
  两道防线各自都挡得住这个形态，一起留着。
  **病灶形状**：`activateSession` 的预连还卡在 `POST /api/agent/conversations` 那个往返上时，
  用户已经把消息发出去了，`send` 的兜底 preconnect 看到 `conversationId` 仍是 null，于是又签发一次
  （真机两个 ID 只差 2 毫秒：`conv-…2590` / `conv-…2592`）。先回来的那条建了 SSE，
  后回来的那条覆盖 `conversationId` 并被 `POST /chat` 带走——**SSE 听 A、chat 走 B**，
  后端推给 B 的 `client_action`/`text_delta`/`bubble_end` 一条都到不了窗格
  （`SseEmitterService.send` 找不到 emitter 就把事件存进补发缓冲，`log.debug` 一行都不报），
  用户看到的是：文档纹丝不动、工具 chip 一个都没有、空气泡加一句「这一轮的结束状态没能确认」
  （那句来自 `handleRunState` 的 `everReconnected` 兜底），后端那边则是每条 office_command 空等 30 秒超时。
  **与宿主无关**——Excel 只是碰巧撞上那个窗口（同一时段 Word 隔了 15 秒才发第一条、PPT 隔了 9 秒，
  Excel 只隔了 1.6 秒）。别按宿主去找原因。
  **新增任何改 `conversationId` 的路径都要先 `closeConnection()`**；忘了的话 `ensureConnection` 的
  那道闸会兜住，但兜住不等于对——通道被换掉时正在跑的轮次仍会丢事件。
- **任务窗格实例身份**：`chatSession.paneId`（每次窗格载入生成、不持久化）经 `X-Client-Instance`
  请求头上送。后端 `SseEmitterService.createConnection(id, clientId, lastEventId)` 认出「换了窗格」时
  先给旧连接发 `superseded` 事件再关，客户端收到即**停止重连**并提示——把无限互顶变成一次性移交。
- **SSE 断点续传**（SSE 规范内建那一套）：后端每个事件带自增 `id:`，每会话环形缓冲
  （`REPLAY_MAX_EVENTS=512` / `REPLAY_MAX_BYTES=128KB` 双上限，`REPLAY_PURGE_THRESHOLD=200` 按规模清理），
  connect 读 `Last-Event-ID` 补发。**心跳与 connected/superseded 不入缓冲**。
  客户端 `sse.js` 记游标、重连时带上；旧后端不发 id 时游标恒空，行为与改造前一致。
- **`state_recovery` 必须消费**：后端对仍在 RUNNING 的会话推本轮全量快照
  （`AgentOrchestrator.activeStreamContent`，按用户轮次初始化、跨步骤累加）。桌面端一直在用，
  插件端此前整个忽略——这是「空白气泡标已完成」的直接成因。快照是**全量不是增量**，
  必须先清空气泡与解析器状态再整块喂。
**新增地雷**
- **退避复位不能放在「建连成功」那一刻**：真实故障形态是「每次都连得上、连上就被立刻断开」，
  那样写指数退避永远不生效（实测被打成 1 Hz）。改为连接活满 `STABLE_CONNECTION_MS=5s` 才复位，
  另有 60s/8 次熔断（`onStatus('unstable')`）。**写这条的回归用例观察窗口必须跨过第 4 次重连**
  ——只看 3.4 秒的话，还原病灶后前三次时刻与修好后一模一样，用例会假绿（第一版就是这么错的）。
- **后端每轮结束会主动关流**，客户端把它当意外断线：旧代码每一轮正常收尾都闪一次
  「连接中断，正在自动重连……」。现在有 3 秒宽限（`RECONNECT_NOTICE_GRACE_MS`）。
  **看到这条横幅不等于真的断过**——判断真断线要看服务端建连速率，不是看横幅。
  同理 `everReconnected` 只在**轮次中途**断线时置起，否则 run_state 兜底从第一轮结束起就被永久武装。
- **`bubble_end` 的 status 有五种**：finished / paused(max_depth|max_tokens) / awaiting_approval /
  awaiting_input / 空信封。**只有 finished 与空信封算「写完了」**；`PAUSED` 在 run_state 里
  也**不算「还在生成」**——插件没有「继续」按钮，并进 generating 会把输入框永久锁死。
- **零正文终态必须兜底**：`bubble_end` 时若无可见正文，先去 `/api/ai/history` 补取本轮助手消息，
  补不回来也要给一句人话（`msg.notice`，走 `.msg-notice` 次要色，不是 `msg.error` 的红字）。
- **标签流解析器的 salvage**：模型不输出 `<final>`、把正文写在 `process/step/walkthrough` 里时，
  整轮会被逐字丢弃。`flush()` 里**仅当本气泡一个字都没进正文**才把这些散文捞回来（工具载荷除外）。
  **「进过正文」只算非空白**（`route()` 里的 `/\S/` 判据，dev-board#768）：协议标签之间的裸换行
  （`</process>\n<process>`）栈空，会走主文本那一支，把它算成「产出过正文」等于让 salvage 从第一轮起
  永久失效——而界面那边的前导空白守卫又把这些换行原样丢掉，于是「不渲染」与「丢光」重新合并成一件事。
  真机 2026-09-21：7 轮 `<process>` 正文逐字消失，用户只看到空白气泡加一行「已完成 · 55 秒」。
- **空白气泡的成因不止断线一种，文案必须按轮区分**（dev-board#768）：`recoverEmptyBubble` 补不回来时，
  只有**本轮真断过线**（`turnDisconnected`，与 `everReconnected` 同处置起但按轮清零）才说
  `emptyAnswerLost`（连接中断），否则说 `emptyAnswerNone`（这一轮没有文字回复）。
  用会话级的 `everReconnected` 写文案等于此后每一次空回复都栽赃给连接——用户去查网络、查代理、
  重启 Word，全在错误的方向上使劲，而该看的是文档里已经写进去的那部分。
- **`sendTextDelta` 的信封必须用 Jackson 序列化**：手写 replace 漏制表符与控制字符，
  模型从表格里带出一个 Tab 就让整条 text_delta 变非法 JSON，客户端 parse 失败后按原文渲染，
  用户看到 `{"content":"…` 这一串信封本身。
- **服务器维护（dev-board#3198）**：插件到服务器的请求一律走 `lib/maintenance.js` 的 `maintenanceFetch`，维护时抛 `MaintenanceError`，不清登录、不把历史对话显示成空；没送出的字留在输入框，不自动重发。会改动的请求回 502（可能已处理）一律抛 `MaybeProcessedError`，服务器自己的 `message` 留作提示，会改动的请求和 `transfer.js` 的 `createPull`、`saveToProject` 都不再自动重发；只读的 POST 列在 `READ_ONLY_POST`。规则见 `.claude/agents/ref/eng-infra/server-maintenance.md`。
