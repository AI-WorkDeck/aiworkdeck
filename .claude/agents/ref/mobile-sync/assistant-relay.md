# mobile-sync / 交办回报与助理中转

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 手机端「待你决定」交办回报只读与接受/忽略（dev-board#2509 Slice 3 / Item 419，2026-12-20）

- `MobileAssignmentInboxController`（`/api/mobile/assignments/inbox`、`/{id}`、`/{id}/decision`、`relay/requests`、`relay/{id}/result`）+ `MobileAssignmentInboxService` + `MobileAssignmentRelayStore` + `DesktopAssignmentRelayHandler`；OpenAPI 真源在 `backend/src/main/resources/openapi/mobile-v1.yaml`（`MobileAssignmentInboxOpenApiContractTest` 守白名单）。
- 桌面本地模式直接读写 `AssignmentService` / `AssistantAssignmentRunRepository`；云中转模式复用 `DesktopStreamService` SSE 门铃（`nudge` 类型 `assignment`）+ 纯内存 `MobileAssignmentRelayStore`（30 秒 TTL，不写库、不落盘、不写正文日志）。桌面端默认开启 `mobile.relay.assignments-enabled=true`（隐私说明已落 `legal/PRIVACY.md`），显式设 `false` 时零出站请求。
- 严格执行 `X-Session-Id` 鉴权（未登录 4010）、属主校验、项目可读校验、`!isClient`、以及 Java + SQL 双层终态 `ACCEPTED` 不可逆；通知门铃时才发现连接已断、又没在主动取件的，当场撤回请求回 `OFFLINE`，不等 30 秒；已被取走的照常等答复。桌面端离线/未连接/超时时返回 `desktopOnline=false`、`desktopStatus=OFFLINE|NO_DESKTOP|TIMEOUT`、`pendingCount=null`（绝不伪报 `0`）。
- 手机 H5 界面：`frontend/src/pages/mobile-inbox/mobile-inbox.vue` + `frontend/src/components/mobile/MobileAssignmentInbox.vue` + `frontend/src/services/mobileAssignmentInbox.js` + 20 语种 `mobileInbox.js` 命名空间，Obsidian Pine 令牌、标准手机与 iPhone Duo（`>= 720px`）双栏自适应。本期不新建远程推送通道（`MobileCalendarPushService` 仅服务日程提醒）。
- 回归：`MobileAssignmentInboxControllerTest`、`MobileAssignmentInboxOpenApiContractTest`、`MobileRelayClientAssignmentTest`、`frontend/tests/assignments/mobile-inbox.test.mjs`。

## 助理中转（dev-board#2588，2026-12-22）

- 沿用 #2509 的内存中转、门铃（`nudge` 类型仍是 `assignment`）与取件 / 回传接口，不另起一套。链路：`MobileAssistantsController` → `MobileAssistantsRelayService`（开关、核参数、限流）→ `MobileAssignmentInboxService.relayAssistant` → 桌面 `DesktopAssignmentRelayHandler` → `DesktopAssistantRelayService`。

| 路由（`/api/mobile/assistants…`） | 动作 |
|---|---|
| GET `` | `ASSISTANTS` |
| GET `/{id}/assignments` | `TASKS` |
| GET `/{id}/chat?conversationId=&after=` | `CHAT_HISTORY` |
| POST `/{id}/chat` | `CHAT_SEND` |
| POST `/{id}/chat/answer` | `CHAT_ANSWER` |
| POST `/{id}/chat/stop` | `CHAT_STOP` |
| GET `/api/mobile/assignments/inbox?assistantId=` | 既有 `LIST`，加可选 `assistantId` |

- 开关 `mobile.relay.assistants-enabled` 默认 `true`，云端与桌面各读一次；关着回 `kind=ASSISTANTS_DISABLED`。桌面这侧还依赖 `mobile.relay.assignments-enabled`：那个关了整条中转都不取件。普通项目的远程对话另有 `mobile.relay.workbench-enabled`（默认 `false`），入口 `RemoteTurnPolicy.prepare`，规则见 `ref/ai-chat/remote-turn.md`；中转动作还没接。
- 桌面取件时带 `assistants=on|off`（旧版本不带）。云端据此当场回绝：不带 → `desktopStatus=UPDATE_REQUIRED`，`off` → `ASSISTANTS_DISABLED`。从没来取过件的（桌面关了中转、云端刚重启）等到超时是 `TIMEOUT`，不是「请更新」。**加新动作时要给取件参数加新的能力值**，否则认识旧动作的桌面只能靠 `UNKNOWN_ACTION` 回绝。
- 不带 `deviceId` 时，助理动作与带 `assistantId` 的收件箱列表在在线设备里先挑报了 `assistants=on` 的，再挑刚连上、还没来取过件的（云端刚重启），再是会来取件但版本旧或关了开关的（立刻回「请更新」「未开放」），最后是门铃连了超过 90 秒从没取过件的（0.95 / 0.96，问它只会等到超时），各档内取最近活跃的（`MobileAssignmentRelayStore.assistantsRank`）；收件箱三个老动作仍只看最近活跃。
- 给手机的时间（条目 `createdAt` / `finishedAt` / `trigger.scheduledFor`，对话消息 `createdAt`，交办 `nextFireAt` / `lastRun.*`，助理 `createdAt` / `updatedAt`）一律换成 UTC、到秒、以 `Z` 结尾（`MobileAssignmentInboxService.utcTime`），手机按自己的时区显示；**不许带偏移或时区名**：我们不向云端发送电脑的时区（负责人 2026-12-22 定）。`targetDate` 是纯日期、`timeOfDay` 是电脑上的钟点，都不换算。桌面本机接口（`/api/assistants*`、`/api/assignment-entries/*`）仍是无时区的本机时间，不走这个入口。0.97 桌面发的是无时区的本机时间，云端不改写，手机两种都要能读。钉子 `PhoneTimes.check`（走遍回包）：新增给手机的时间字段照样走 `utcTime`。
- 对话与桌面手动发起的一轮是同一个入口（`inbox.submit → acceptInboxSubmission`），能力恒 `none`、不带当前文档，S2 的闸（工具白名单、可读范围、助理已删则拒绝，见 `ref/ai-chat/assistant-and-dates.md`「进对话」）都在编排器里、照样吃到；中转这侧不另写一份。模型取本人最近一次对话用的那个。`requestId` 存成 `clientRequestId=mobile-<requestId>`，重发按它找回原会话。`CHAT_SEND` 收下即回执；每用户每分钟 6 条（**电脑取走了才算**，离线或没人来取的退还；另有每分钟 30 次的调用上限，离线的也算，防刷接口）、同一会话一轮，分别是 `RATE_LIMITED`、`ASSISTANT_BUSY`。
- **`CHAT_SEND` 先查「只用本机 AI」（dev-board#3009）**：首次发送、同编号重发、断线后补发、点选项回答（`CHAT_ANSWER`，含确认卡，在联网核对账户之前）都走 `requireMaySend`。对话带 `local_only` 标记、助理工作区与设过名单的知识库重叠、或查不出来，都不起跑，回 `{ok:false, code, error:原因}`：确实是的 `LOCAL_ONLY_CHAT`，查不成的 `LOCAL_ONLY_UNCHECKED`（`hasLocalAiPlaceOrThrow` 分得出这两种；别处用的 `overlaps` 查不成仍算是）。手机只按 `kind` 分支、不读 `message`，**现有的 iOS / 安卓不认识这两个码，只显示「没发出去」和重试**；显示具体原因要手机端另改。核对账户要联网，所以拿到会话锁后再查一次。读、停仍是 `requireSendable`，当作对话不存在。
- 重发时在会话锁里重读那一行（`resend`）：已经跑过的回原会话、不再起跑（`INTERRUPTED` 也不动），撤回的报已撤回；还在等而另一轮在跑，回 `ASSISTANT_BUSY`。还在等的这次没发成，一律先 `AgentInboxService.hold`：手机已经被告知没发出去，前一轮结束时不许自己接着跑。`LOCAL_ONLY_CHAT` 再撤下、让出编号；`LOCAL_ONLY_UNCHECKED` 留着编号和正文，同一条重试回到原会话只跑一次。编号被另一句话重用时（`REQUEST_REUSED`），原来那条不能发的同样处理。
- 边界：最后一次检查与真正起跑之间有极短的间隙，对话恰好在这时标上的话，这一轮仍会起跑；挡住云端模型的是编排器那一层（`staysLocal` + `LocalModelCheck`），不是这里。
- 停止 / 出错的标记（`AgentOrchestrator.CANCEL_MARKERS` / `INTERRUPTED_MARKERS`，独占末段才算）不进给手机的正文：停止的消息 `stopped=true`，`text` 可能为空串；出错断掉的，最近一轮看 `failure`，更早的也是 `stopped=true`。还没有任何输出就停下的一轮编排器不落助理行，手机没有这条消息，只能看 `running=false`；较早一轮出错的要到后续轮次开始后才标 `stopped`，`after=` 增量拉取看不到。
- 指着电脑界面位置的系统说明（「点击下方「继续执行」」「右上角的账户按钮」「右下角反馈」等）不原样给手机：`MobileChatText.DESKTOP_NOTICES` 按写入处的同一份常量换成手机上的话，未登录的同时置 `failure.kind=NOT_SIGNED_IN`。新增这类落库说明时抽成常量并补进这张表。
- `CHAT_HISTORY` 不给正在写的那条回答：流式途中每秒覆盖同一行，手机按消息编号往后取，先给半截就再也取不到完整的。正文清洗与提问解析只在 `MobileChatText`；新增写进正文的内部标签要同步那里。助理消息的 `text` 末尾可能接着一段法条提醒（空一行隔开，取的时候接，库里的正文没有；金额提醒不给），连它一起不超过 2 万字。
- `kind` 全表：`ASSISTANTS_DISABLED`、`ASSISTANT_BUSY`、`RATE_LIMITED`、`ASSISTANT_GONE`（助理已删或不是本人的；带 `assistantId` 的收件箱列表也回它；核对之后才被删的，编排器拒绝后同样归到它）、`NO_BALANCE` / `NOT_SIGNED_IN`（发送前的账户核对没过，这条没发出去）、`RELAY_BUSY`（云端等待数到顶，见下）、`LOCAL_ONLY_CHAT` / `LOCAL_ONLY_UNCHECKED`（只用本机 AI / 没能确认，这条没发出去，见上）。加新 `kind` 要同时改 `MobileAssistantRelayException.fromDesktop`，不认得的码到云端会丢掉。
- 收下之后才失败的，看 `CHAT_HISTORY` 的 `failure: {kind, message}`（可空）：最近一轮状态是 ERROR 才有，下一轮开始就没了。`kind` 与交办运行器同一套键（`AgentOrchestrator.assistantFailureKey`，内存里、读了不删；桌面重启后只剩 `message`，`kind` 多半为 null）。同一句话也在最后一条助理消息里。
- **取走之后耽搁了的指令不执行**（`RelayDeadline`，dev-board#1918）。云端随每条请求发 `remainingMs`（0–30000，手机还等多久；发时长不发时刻），电脑从**发出取件请求之前**起算，路上和排在前面几条的时间都算。墙上时钟与单调时钟都看，取走得多的；两者差出 2 秒（睡过、或改过时间）、或中间收到过系统唤醒，一律算过期。电脑的钟本来就快慢几小时不影响。
  - 过期的什么也不做（只读的也不做），回 `{ok:false, code:COMMAND_EXPIRED, timeout:true}`，云端还在等的话就是 `TIMEOUT`；电脑日志记「已过期，没有执行」，只有编号和动作名。
  - 旧云端不发 `remainingMs`：按 30 秒从取件起算，最坏离手机提交约 60 秒。发来的不是整数按 0，超过 30 秒按 30 秒。旧电脑忽略这个字段，行为同以前，**没有这层保护**。
  - **新加会改东西的动作，写之前再调一次 `deadline.check()`**，放在等锁、联网之后；入口那次不够。写到一半才发现过期的要撤干净并让出编号（见 `submit`），重发那条路只核对、不撤已经排着的旧消息。
  - 查不出的一种：睡眠的时长恰好被等量回拨的时钟抵消（差在 2 秒内），又没收到唤醒通知。
- 收件箱决定路由在桌面不在线 / 超时 / 没有电脑时回 code 0 加在线状态外壳，`entry`、`pendingCount` 为 null = **没有记下**（`TIMEOUT` 时电脑可能已经收下，要再取一次详情）；调用方必须先看 `desktopOnline` 再当成功（H5 `MobileAssignmentInbox.vue` 会回滚）。
- 确认卡（交办、不可撤销的操作）以 `question` 回给手机，没答什么也不执行。交办卡走 `AssignmentConfirmCard`（与桌面确认卡接口同一份，不再跑模型），其余按桌面问题卡的格式作为一条消息发回。多选、自由填写的提问写在消息里；等组件、等识别方式、等计划审批的，消息末尾是「这一步请在电脑上确认。」
- **确认卡只认服务端**：问题编号留在历史里，模型写得出一模一样的 `<question … confirm="assignment">`。真假只看 `AgentInboxService.awaitingTool`（该对话最近开跑的那条收件箱行上挂着这个编号的调用）；手机的 `approve` / `cancel` 只在它认定时才给，其余提问一律 `o1…`。桌面确认卡接口与「按回答重放」走同一个 `awaitingRow`。新的一轮用户消息开始时，没答的待确认调用当场作废（`abandonPendingCalls`），回执落在那条用户消息前面。一条消息里几个 `<question>` 时手机与桌面都取最后一个。
- 等桌面回应不占 Tomcat 线程：`MobileAssignmentInboxService` 返回 future，控制器经 `PhoneReply` 变成 `DeferredResult`；回调跑在桌面回传的线程上，语言要用提交时记下的（`exchangeWithDesktop` 已包好）。这些路径已从 OSIV 排除（`OpenEntityManagerInViewConfig`），否则每个等待各占一条数据库连接。同时等待每用户 4 个（`CHAT_STOP` 单独计数，名额占满时也停得下）、全局 2048 个，超出回 `kind=RELAY_BUSY`。
- 桌面回传 `relay/{id}/result?deviceId=`：先看 `Content-Length`（没有或超过 8 MB 回 413），再核对请求归这个人、这台设备，才读正文；收不下的当场让手机失败，不等超时。不带 `deviceId` 的是 0.97 及更早的桌面，只收收件箱动作。云端对 `CHAT_HISTORY` 再套一遍 100 条 / 2 万字（`DesktopAssistantRelayService.bounded`）。nginx 必须关请求缓冲，见 `deploy/cloud/README.md`「日常运维」。
- `mobile.relay.assistants-detail`（桌面侧，默认 `full`）：`minimal` 时助理列表、交办与对话动作里的指令全文、案件名、触发目标名、花费与上限、正在读的文件名在离开电脑之前就换成 null / 不含文件名的一句。收件箱 `LIST` / `DETAIL` / `DECIDE` 不受它管（v0.97.0 已上线的形状）。手机端这些字段都要能接 null。
- 同一 `requestId` 换了文字：`accepted:false, kind:REQUEST_REUSED`。没能开跑的手机消息立即作废并让出编号（`discardUnstarted`），进程被杀留下的在启动时作废，手机重发不会跑两轮。
- 删助理会停掉它工作区里在跑的轮次（`AssistantService.delete` → `AssistantChats`，见 `ref/ai-chat/assistant-and-dates.md`），助理、对话、收件箱条目与工作区都真删：处理到一半被删的动作抛什么都有可能，一律先看助理还在不在再回 `ASSISTANT_GONE`；`requireOwnForChat` 只给还在的助理补建工作区。
- 云端不落库、不写盘、不记内容，条款在 `legal/PRIVACY.md`「手机与助理对话、查看交办」。桌面回的 `error` 可能带用户内容，`GlobalExceptionHandler` 对 `MobileAssistantRelayException` 只记 `kind`；`/api/mobile/**` 上的 `IllegalArgumentException` 与兜底异常只记类名，读不出来的请求体（任何路径）也只记类名（按应用内路径判断，与 context path、编码写法无关），解析器的话里带正文片段。
- 回归：`RelayDeadlineTest`、`MobileRelayClientExpiryTest`（含真的暂停进程；`-Dawd.test.relayPauseMs=35000` 跑真实的 30 秒）、`MobileAssistantsControllerTest`（云端）、`DesktopAssistantRelayServiceTest`（桌面，真库）、`MobileAssistantsOpenApiContractTest`、`MobileChatTextTest`、`DestructiveConfirmationTest`（批准按钮 20 语种）、`AgentOrchestratorFailoverFlowTest.assistantChatKeepsItsLastFailureUntilTheNextTurn`。
