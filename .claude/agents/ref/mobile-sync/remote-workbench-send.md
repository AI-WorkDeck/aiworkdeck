# mobile-sync / 远程工作台：发消息、回答提问、停止（dev-board#1918）

`WB_SEND`、`WB_ANSWER`、`WB_STOP`。先读 `remote-access.md`；一轮怎么只读见 `../ai-chat/remote-turn.md`；字段与各端做法见协议规格第 5、6 节。

## 文件

- `RemoteChatTurns`：电脑上唯一收远程消息的地方。`InboxSubmitCallersTest` 列死了谁能调 `AgentInboxService.submit`。
- `DesktopWorkbenchRelayService`：核对正文写没写全、项目能不能看，再交给上面。
- `RemoteDeviceService.handle`：设备核对和锁。
- 云端 `MobileWorkbenchRelayService`：限次，和手机助理共用 `MobileAssistantsRelayService` 的一份。

## 一条消息怎么收下

1. 拿着 `RemoteDeviceService` 的锁：核对设备 → `prepare` 只查本机（项目、对话归属、忙不忙、提问编号、`ChatTurnGuard.refusal`）。
2. **放开锁**：`checkAccount` 查同意条款和余额，可能联网。
3. 重新拿锁：`closings` 没变、账户没变、设备还在名单里 → `start` 把第 1 步的检查全部再做一遍，查有效期，入收件箱，起跑，立即返回。

不要把联网的事挪进锁里，也不要省掉第 3 步的重查。锁次序：`RemoteDeviceService` → 会话锁 → `AccountService`。

## 契约与地雷

- 请求只由 `RemoteChatTurns` 新建，线上的字段逐个抄。手机自称不是远程、带上模式、能力、附件、网页正文，都不看。
- `conversationId`、`questionId` 两个键必须写出来，没有就写 `null`。少写按 `REQUEST_INVALID`，不猜。
- 提问编号用 `"q" + 最后一条消息的编号`，不用模型写的编号（会重复）。有提问在等时，空编号回 `CONVERSATION_CHANGED`。
- 确认、付款、审批卡 `onComputer=true`，远程不能答，回 `ANSWER_ON_COMPUTER`。长得像确认卡的也算。
- 要同意条款或付款的，AI 不启动，回 `ACCOUNT_ON_COMPUTER`；联网失败回 `COMPUTER_NOT_READY`。
- 忙时拒绝（`AI_BUSY`），不排队、不插话。
- 同一 `requestId` 重发回上次的结果，不查账户、不再跑；内容不同、或回答的不是同一道提问，回 `MESSAGE_ID_REUSED`（提问编号存在 `AgentChatRequest.remoteQuestionId`）。收件箱里存的是 `remote-` + 编号。
- 用过「只用本机 AI」笔记的对话（`ProjectAiMessageService.localOnly`，dev-board#3009）发、答、停、读都回 `CONVERSATION_GONE`，在 `requireConversation` 里查。**重发不经过它**，`start` 里另查一次：还没起跑的那条作废。设了「只用本机 AI」的项目由 `readable` 回 `CONTENT_WITHHELD`，发消息在 `prepare` 和 `start` 各查一次。新增动作两处都要核对。
- 存下以后没起跑（电脑正在重启、已过有效期）要 `discardUnstarted`，让出编号。
- 退出登录、关远程访问、换账户时，停掉在跑的远程轮，丢掉还没跑的远程消息；电脑自己发起的不动。`accountConnected()` 取不到账户编号时只停回答，名单和开关留着。**单独撤销一台设备不停在跑的回答**：一轮不记是哪台设备发起的。那一轮只能查看，撤销后那台设备也看不到结果。
- 云端限次：每人每分钟 6 条、总尝试 30 次。停止不限；中转队列里停止（`CHAT_STOP`、`WB_STOP`）也单独计数，新增停止动作要加进 `MobileAssignmentRelayStore.STOPS`。同一项目里同一编号 10 分钟内重发不占条数，只记项目号和编号，不记正文；读不出项目号或编号的按新消息占。同一编号几份同时在路上，全被拒才退还。电脑明确拒绝、没取走时退还；取走了没回应的不退。
- 提问的文字、选项和历史消息一样只转交，云端不存、不写日志。

## 验证

```
mvn -Dtest='RemoteChatTurnsTest,DesktopWorkbenchRelayServiceTest,RemoteDevice*Test,MobileWorkbenchControllerTest,MobileWorkbenchOpenApiContractTest,MobileAssistantsControllerTest,InboxSubmitCallersTest,ChatTurnGuardTest,AgentInboxServiceTest,AgentOrchestratorInboxTest,RemoteToolSurfaceTest,AccountSwitchCleanupTest' test
```

动了收件箱状态、断点键或停止逻辑，还要用旧版程序真实启动一次，确认它不领远程消息（做法见 dev-board#1918 的 A4 后半记录）。
