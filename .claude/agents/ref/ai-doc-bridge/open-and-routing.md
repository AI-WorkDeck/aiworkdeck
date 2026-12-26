# ai-doc-bridge / 打开文件、命令路由与编辑器启动中

从 `.claude/agents/ai-doc-bridge.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 新建文档打开与下一步编辑（2026-11-04，dev-board#1707）

`doc_open_file` 与 `editor_command` 携带工具上下文的 `editorRunId`，编辑命令另带可信 `targetFileId`，不能用模型参数中的 fileId 替代。打开事件附 conversationId；前端在读取文件详情之前登记目标屏障，等待对应 executor 就绪，不能借用仍活动的参考文档执行器。新轮次清退旧屏障，已观察且退休的轮次拒绝迟到命令；用户切换、打开失败及详情请求超时禁止迟到打开抢焦点。已打开但加载未完返回 `EDITOR_BOOTING` 可重试。实际执行前再次核对目标。同轮工具显式打开的目标优先于可能滞后的上下文 activeFileId（pptx_open_file/pdf_to_word 等）；命令开始时捕获该打开条目，不能执行前改派到后来打开的文件。同步 doc_open_file_sync 也须替换屏障并等待真实目标后才能初始化流。

Word/PPT/Excel 共用此路由；PDF 不借用旧 Office executor。无上下文标识的旧调用保持兼容路径。该机制不是完整取消协议，不能保证识别从未观察过的迟到旧轮次。回归 `agent-open-target.test.mjs` 与 `EditorBridgeServiceTest` 为合成消息/路由测试，不代表用户安装包或真实编辑器自动保存重开验收。

## 项目版本操作的保存与回执（2026-10-26，dev-board#1498）

`project_version_action` 在 `agentClientActions` 的项目路由先处理，无需活动文档，不能落入普通 executor 等待。`projectVersionAction.js` 先保存、核对一次性操作，再执行与重载；`projectVersionEditors.js` 复用 `checkpointSaveBarrier` 暂停 LOWA/纯文本旧实例保存，覆盖双栏及已卸载但仍在途的保存。普通检查点 prepare 会丢弃脏态，因此版本操作必须先 flush 成功，不能反过来调用。活动流程图未接入此保存契约时拒绝，并说明先保存关闭。

回执的传输成功与业务成功分开：桥传输返回完整 `{operationId,success,hostReloaded,...}`，服务端结合实际写入结果判断。保存失败不执行，重载失败或写入结果未知不解开旧实例的保存保护。带自定义 `readWriteState` 的版本屏障按对应操作对账，不能查询文档检查点状态来释放它。

## 编辑器启动中 EDITOR_BOOTING（dev-board#1017，2026-09-29）

前端 `editor_command` 在编辑器仍在启动时**等待**，等到上限仍未就绪才回失败，形状 `sendEditorResult(conv, req, false, {error:"...", code:"EDITOR_BOOTING", retryable:true}, "...")`（前端执行器那一半归 doc-editor 领域）。后端 `EditorBridgeService.executeEditorCommand` 认 `data.code` 或 error 串里的码（`isEditorBooting`），回执换成 `editorBootingResultJson()`（`{"error": ..., "code": "EDITOR_BOOTING", "retryable": true}`，文案：这一步没有执行，等就绪后重试同一步，不要改用新建文件/副本/其它通道），并撤掉整段插入去重登记。它仍带 `"error"` 键（面板不打绿勾），但编排器不计入连续失败、不发收敛提示（见 ref/ai-chat/document-output.md「等待组件、编辑器启动中与同轮幂等」）。与 `TIMEOUT_RESULT_JSON`（`EDITOR_RESULT_TIMEOUT`，结局未知、**不许**重发）语义相反：BOOTING 是**确定没执行**，**应该**重试同一步。`doc_open_file` 的返回文案同步提示「随后的 doc_* 调用若返回 EDITOR_BOOTING，就等一等再重试同一步」。改码名要两侧一起改。
