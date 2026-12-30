# AI 改文件时用户切走：接着执行、认领、如实说没写进

编辑器指令（`client_action`，`tool: editor_command`）与逐字写入（`doc_stream_*`）只有页面能执行。用户切到别的对话、别的面板时，AI 那一轮在后端照跑。Word、Excel、PPT 共用这一条路。

## 切走以后谁来执行
- `useAgentStream.setConversationIdWithReset` 离开一段还在跑的对话时，`backgroundRunFollower.mjs` 替主连接接着听它，只转交动文件的事件（`isFileWork`、`doc_stream_*`），气泡、正文、费用不管。切回来先 `follower.stop()` 再让主连接接；两者用同一个传输键，不能同时开。
- 主连接切回后从离开时的序号补收。序号不大于 `actionsHandledThrough` 的动文件事件已经由 follower 转交过，跳过；其余事件照常恢复气泡。
- **切回来时后端先补发、后给气泡快照**，所以动文件的事件必须在「没有气泡就丢掉」的守卫之前转交（`forwardFileEvent`）。挪到守卫后面 = 漏写。
- 诉讼图的隐藏会话（带 `conversationScope`）不跟随、不认领。最多同时跟 3 段；一轮收尾 20 秒后停；页面整个卸载时全部停。

## 认领：不重复、不迟到
- 连接带 `editorClaim=true` 的页面，动手前先 `POST /api/ai/agent/editor-claim {requestId, conversationId}`，`mayRun: true` 才执行。后端放弃等待时抢同一个状态（`PendingAction.claim` 的 compareAndSet），所以放弃了的绝不会再执行，补发两次也只执行一次。**不靠任何一边的时钟**。
- `project_version_action` 不走认领（`NEVER_CLAIMED`）。撤销用的 `doc_checkpoint_restore` 走认领，见 checkpoints.md。Office 任务窗格不带 `editorClaim`，行为不变。
- 认领要放在确认了目标文件之后、执行之前；认领后文件又变了就回 `EDITOR_NOT_EXECUTED`，不写。
- 用户在看别的对话时（`action.away`），指令没写明文件、编辑器里开的又不是这段对话刚改过的那份，就不写。

## 三种结果，别混
| 回执 | 什么时候 | 模型被告知 | 界面 |
|---|---|---|---|
| `code: EDITOR_NOT_EXECUTED` | 没人认领就放弃、没有页面连着约 15 秒、目标文件不在眼前 | 没有写入，可以重做；最后没做成要如实说 | 「没有写入」 |
| `outcomeUnknown: true` | 认领了但没等到结果 | 可能已写入，先核对 | 「不确定是否写入」 |
| 其他 `error` | 编辑器执行了、没做成 | 原因 | 照旧 |

工具层包一层自己的失败文案会把 `EDITOR_NOT_EXECUTED` 弄丢，用 `EditorBridgeService.isNotExecutedOutput` 判断后原样透传。

逐字写入没有单条回执：中间缺了一段（事件序号不连续，`gap`）时，收尾回执带原因，后端 `streamWriteOutcome` 据此在本轮小结里写明没写完整。

界面计数在 `utils/executionErrors.js` 的 `unwrittenEdits`：同一处后来写成功的不算；摘要的「已执行 N 项操作」不含没写进的，文件卡与明细同时标出。新增写入类工具若以 `doc_ / sheet_ / slide_ / text_` 开头会自动计入，只读的要能被 `NOT_EDIT` 认出。

## 验证
`cd frontend && node --test tests/project-home/agent-edits-while-away.test.mjs tests/chat/unwritten-edits.test.mjs`；后端 `EditorBridgeClaimTest`。
