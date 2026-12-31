# ai-doc-bridge / 撤回与检查点恢复

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 撤回 / 接受后的下一轮（dev-board#2604）

用户在审阅面板接受、拒绝 AI 修订，或点「撤销本次 AI 修改」、或手改，都不经过后端；聊天侧的对账见 ref/ai-chat/rollback-and-undo.md「用户撤回 AI 修改后，下一轮要知道」。它依赖两个编辑器读：`get_document_text`（最终文本，不含已删修订）与 `list_revisions` 的 `author`（AI 修订署名固定 `AI WorkDeck`，office_thread.js `AI_AUTHOR`；改这个署名要同步 `EditStateLedger.AI_AUTHOR`）。

## 检查点恢复确认（dev-board#1084）

- `DocumentCheckpointService.restore` 通过宿主专用 `doc_checkpoint_restore`（复用 editor_command 的 requestId/ACK，180秒）按 `prepare → 写回快照 → reload` 串行执行；只有实际重载完成才报告恢复成功。普通 `doc_reload_file` 仍保留对用户活动编辑器的保护，不能把它当作检查点已重载的依据。
- prepare 按文件暂停全部已打开实例的自动保存并等待在途上传；失败或上传结果未知时不写回快照。处理中阻挡旧模型命令。恢复标识及实例身份在异步步骤后复核，迟到旧结果不得解除新锁；abort/加载失败阻止旧画面再次覆盖后端，需重新加载后再编辑。
- **确认卡的回答是同一轮的继续（dev-board#2531）**：`doc_restore_checkpoint` 是 DESTRUCTIVE，先出确认卡、用户答「执行」后另起一次请求重放。那次请求的挂起调用是 `doc_restore_checkpoint` 时**不调 `clearForNewRun`**（别的确认卡照旧清），否则快照先被清掉，重放必然报「本轮没有可恢复的文档快照」（实录：点「执行」后「文档快照恢复失败，我改用逐步撤销」）。重放（`replayPendingCall`）发生在 runLoop 设 `EditorBridgeService` 当前会话之前，必须先 `setCurrentConversationId`，否则 prepare 阶段就回「No active conversation」（真机复测抓到，测试里的桥按 ThreadLocal 语义模拟）。模型侧 `restore()` 全部成功后也清快照（与 `restoreForUser` 一致），否则之后点「撤销本次 AI 修改」会再写回一次、抹掉恢复后的手动修改。回归 `AgentOrchestratorNoEditTurnTest.confirmedRestoreFindsTheSnapshotWithTheRealService`。
- **用户发起的撤销**（「撤销本次 AI 修改」，`POST /api/agent/undo/{cid}`）走同一条路径：`restoreForUser` → `restoreAll`（结构化结果，`restore` 只是把它格式化成给模型的旧文案）。控制器线程没有编排器设的会话 ThreadLocal，`restoreForUser` 自己设、用完复原；client_action 在 SSE 断开时会缓冲重放。失败原因原样取编辑器回执（即 `agentStream.checkpoint*Error` 本地化文案）。全部成功后清快照，部分失败保留。契约与局限见 ref/ai-chat/run-control.md「用户控制」。
- **没退回时怎么收场**：三个阶段都先认领（见 edits-while-away.md）。prepare / abort 10 秒没有页面接手就收手（`UNCLAIMED_RESTORE_MS`），reload 不提前收手（文件已经写回）。`RestoreFailure.unchanged=true` 只在写回之前失败时给，前端据此说「文件还是 AI 改过的样子」；写回之后的失败不许说没变。给用户的原因不带技术报错；提到「版本」必须写明**整个项目**一起退回。
- **退回期间的手打内容**：prepare 前先 `flushSave`（存不成不拦），撤销没成功时刚打的字已在文件里；`beginUndoHold`（`utils/agentRunControl.js`）从发出到出结果挡住点击与按键。它在本机记一笔，应用中途被关时下次打开提醒核对。
- **纯文本文件（.md/.txt 等，dev-board#2087）**：`write_file(mode=overwrite)` 与 `text_find_replace` 改的常常不是活动文档，编排器按 `AgentOrchestrator.textEditTarget` 取 args 里的 `fileId` 在执行前另建快照；写成功（结果不带 `UNCHANGED_PREFIX`）后 `noteAiWrite` 记下 AI 写入后的 SHA-256。`restoreAll` 对带摘要的快照先比对当前字节：不同就说明 AI 之后又有人改过（编辑器自动保存），**不写回**，以 `RestoreFailure`（「这个文件在 AI 修改之后又被改过……」）报给撤销结果，快照保留；有未保存修改的文本标签则由 `PlainTextEditor.prepareCheckpointRestore` 拒绝。前端握手用 `checkpointEditorInstances`（LOWA + 纯文本，排除 vault），`ready/executor` 只对 LOWA 检查。回归：`DocumentCheckpointServiceTest`（CRLF+BOM 逐字节还原、用户改后不覆盖）、`AgentOrchestratorFileChangeTargetTest`、`checkpoint-restore.test.mjs` 末条。
- 后端 checkpoint/bridge 测试验证顺序与失败回执；`project-home/checkpoint-restore.test.mjs`、`version-history/reloadChrome.test.mjs` 覆盖保存、迟到回调及实例变化。还须实际桌面验证改动后恢复、随后读取及保存重开，不能只测发送了reload事件。
