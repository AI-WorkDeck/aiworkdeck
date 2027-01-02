# AI 改文件时用户切走：接着执行、认领、如实说没写进

编辑器指令（`client_action`，`tool: editor_command`）与逐字写入（`doc_stream_*`）只有页面能执行。用户切到别的对话、别的面板时，AI 那一轮在后端照跑。Word、Excel、PPT 共用这一条路。

## 切走以后谁来执行
- `useAgentStream.setConversationIdWithReset` 离开一段还在跑的对话时，`backgroundRunFollower.mjs` 替主连接接着听它，只转交动文件的事件（`isFileWork`、`doc_stream_*`），气泡、正文、费用不管。切回来先 `follower.stop()` 再让主连接接；两者用同一个传输键，不能同时开。
- 主连接切回后从离开时的序号补收。序号不大于 `actionsHandledThrough` 的动文件事件已经由 follower 转交过，跳过；其余事件照常恢复气泡。
- **切回来时后端先补发、后给气泡快照**，所以动文件的事件必须在「没有气泡就丢掉」的守卫之前转交（`forwardFileEvent`）。挪到守卫后面 = 漏写。
- 诉讼图的隐藏会话（带 `conversationScope`）不跟随、不认领。全页最多同时跟 3 段（开着的对话面板多了再减，给别的请求留一条连接）；一轮收尾 20 秒后停；页面整个卸载时全部停。
- 并排的一格收起时，卸载后 `emit` 发不出去，所以 `dropFirmPane` 先调 `handOff(handler)` 把动文件的事件交回页面，接着改完。跟随状态是整页一份（`runs` / `handled` 在模块里）：别的格再打开同一段对话会让它停下并接着它的序号走。那个序号连同后端哪一次启动一起记，重启过就作废，否则新一轮的改动会被当成做过而跳过。

## 认领：不重复、不迟到
- 连接带 `editorClaim=true` 的页面，动手前先 `POST /api/ai/agent/editor-claim {requestId, conversationId}`，`mayRun: true` 才执行。后端放弃等待时抢同一个状态（`PendingAction.claim` 的 compareAndSet），所以放弃了的绝不会再执行，补发两次也只执行一次。**不靠任何一边的时钟**。
- `project_version_action` 不走认领（`NEVER_CLAIMED`）。撤销用的 `doc_checkpoint_restore` 走认领，见 checkpoints.md。Office 任务窗格不带 `editorClaim`，行为不变。
- 认领要放在确认了目标文件之后、执行之前；认领后文件又变了就回 `EDITOR_NOT_EXECUTED`，不写。
- 认领带页面自己生成的 `claimToken`，网络断了重试用同一个，执行回执也带着它。后端只认持票方（或还没人认领时）的「没执行」；别的页面说没执行一律不理，否则会把别人正在写的报成「可以重做」，写两遍。`mayRun` 不为真时，页面什么都不回报。
- 指令没写明文件（没有 `targetFileId`，也不是 AI 自己刚打开或新建的那份）时，**不许拿眼前开着的那份顶上**：
  - 本轮已经改过某份，就只认那份；还没改过，就认用户点发送时开着的那份。编辑器里开的不是它，回 `EDITOR_NOT_EXECUTED`，不写；切走再切回来也一样查，不只查 `action.away`。
  - 点发送时那份由 `sendMessage` 的 `openFileId` 带出，发 `agent_turn_sent`，回执到了再发 `agent_turn_accepted` 绑到这一轮的编号（`noteAgentTurnFile` / `agentTurnFile`）。新增发送入口时：前面有等待的，要在等待之前取 `openFileId` 再传进去；自动重发用原来那条气泡上的 `openFileId`。
  - 认不准就不写：发送时没开文件、页面刷新过或换过项目、别处（手机、重启续跑）发起的一轮、排着队的两条分别从不同文件发出。AI 重新打开目标文件后可以重做。
  - 不带 `editorRunId` 的指令不属于任何一轮对话（插件面板），不查发送记录。

## 三种结果，别混
| 回执 | 什么时候 | 模型被告知 | 界面 |
|---|---|---|---|
| `code: EDITOR_NOT_EXECUTED` | 没人认领就放弃、没有页面连着约 15 秒、目标文件不在眼前 | 没有写入，可以重做；最后没做成要如实说 | 「没有写入」 |
| `outcomeUnknown: true` | 认领了但没等到结果 | 可能已写入，先核对 | 「不确定是否写入」 |
| 其他 `error` | 编辑器执行了、没做成 | 原因 | 照旧 |

工具层包一层自己的失败文案会把 `EDITOR_NOT_EXECUTED` 弄丢，用 `EditorBridgeService.isNotExecutedOutput` 判断后原样透传。

逐字写入没有单条回执：中间缺了一段（事件序号不连续，`gap`）时，收尾回执带原因，后端据此算出 `streamWriteOutcome`。
- 每次开流 `_docStreamSeq` 加一。`handleDocStreamEnd` 每次等待醒来都要比对：号变了说明后一段已接手，只回报自己没写完，不再发 `stream_flush`，不动状态。新加的 `await` 后面也要比。
- **每一条正常收尾**（完成、暂停、反问、等审批、等组件、长度到顶、换语言重写）存档前都要接上 `AgentOrchestrator.streamWriteNote(guard)`：补一步失败的 `doc_start_stream` 和一句提醒，本轮只说一次，跟着正文落库，刷新后还在。新增一条收尾就要接一次；取消和出错不接。

界面计数在 `utils/executionErrors.js` 的 `unwrittenEdits`：同一份文件里同一处后来写成功的不算；摘要的「已执行 N 项操作」不含没写进的，文件卡与明细同时标出。新增写入类工具若以 `doc_ / sheet_ / slide_ / text_` 开头会自动计入，只读的要能被 `NOT_EDIT` 认出、产出新文件的要能被 `NEW_FILE` 认出，`turn-writes.test.mjs` 扫后端全部 `@Tool` 的 `fileEffect` 来比，漏了会红。

## 没执行之后：写进了哪几处由程序说
真模型实测：4 处只写进 1 处就关了文件，模型接着只做读取、读不到就收尾，把第 2 处也说成「已改」。所以不靠模型回忆：
- **给模型**：`TurnWrites` 按成功回执记下每一处（`fileEffect` 非空、`fileChanged()`、不是 `replaced: 0`、不是 `list` / `get` 动作）。任何一步回 `EDITOR_NOT_EXECUTED`（读取也算），`AgentOrchestrator.modelCopy`（确认后重放在 `replayPendingCall` 里自己接）和 `SubAgentService.executeScoped` 在给模型的那份回执末尾附上清单；过程卡和落库的过程用工具原文，不带清单。清单随重启快照保存。会改文件的新工具要标 `fileEffect`，漏标就会被清单说成「没有写入」；新的定位参数要加进 `TurnWrites.PLACE_ARGS`，否则只显示工具名。
- **给用户**：`utils/executionErrors.js` 的 `interruptedWrites`，气泡里写明写进几处、是哪几处、其余没有写进；文件卡同时标出。只在有步骤没执行、之后也没补上时出现；流式中不显示。
- **「后来补上了」只认同一份文件**（`turnSteps` 给每步算文件）：`text_` / `pdf_` 是参数里的 `fileId`；其余是当前开着的那份，`doc_open_file` 成功、新建文件成功（回执的 `db_id`）才换。编辑器类工具里别的 `fileId` 可能是图片，不能当目标。开头那份取提问时的 `openFileId`；历史对话没有记，用 `startFileOf` 从文件卡认，认不准就留着提醒。
- 两边各算各的，规则要一起改。新建文件界面上不算「写进了几处」（文件卡已标新建），后端清单写「新建 …」。取舍：程序不知道用户原本要改几处，全部写完后最后一次核对没读成，也会说「其余没有写进」；普通报错（没找到文字等）不触发；派过子任务的一轮界面不报处数。撤销类步骤（`doc_undo`）按一处记。

## 验证
`cd frontend && node --test tests/project-home/agent-edits-while-away.test.mjs tests/chat/unwritten-edits.test.mjs tests/chat/turn-writes.test.mjs`；后端 `EditorBridgeClaimTest`、`AgentOrchestratorTurnWritesTest`、`AgentOrchestratorDocumentSummaryTest`。
