// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// agentStream：AI 对话 SSE 流（useAgentStream.js）的用户可见提示文案。
// SSE 事件名/状态字面量（awaiting_input 等）与 AI_REGION_BLOCKED 判据是契约，不在此列。
export default {
  // 后台任务面板
  taskInProgress: '任务进行中...',
  taskStarting: '任务开始...',
  taskCompleted: '任务完成',
  taskFailed: '任务失败',
  // 流式连接标记（拼进气泡 content 的 markdown 片段）
  connectionInterrupted: '*[连接中断]*',
  // 停止提示（走 bubble.stopNotice 独立字段渲染，纯文本不是 markdown）
  // 「正在停止」是收到 cancelled 事件之前的统一口径：供应商那头会不会继续计费我们承诺不了
  stopPending: '正在停止…',
  stopUnconfirmed: '本地等待已结束，但未能确认后台停止。恢复连接后请检查任务状态。',
  // 指令发出去了但没等到后端回执（多半是这条 SSE 也断了）
  stopRequested: '已发送停止指令，未收到后台确认',
  // 后端的 cancelled 事件到了：这一轮确实停下来了
  stopConfirmed: '已停止生成',
  // 后端出错收尾时存下的中断标记，历史回灌时从正文摘出来改成这个状态标签（BUG-42）
  stoppedWithError: '生成出错，已中断',
  // 点停止时那一轮恰好已经自己收尾（/cancel 回 cancelled=false）
  stopAlreadyFinished: '该轮次已经结束，无需停止',
  // 发送防重入 toast
  alreadyStreamingToast: 'AI 正在执行中，请等待完成或点击停止',
  // 错误提示
  regionBlockedNotice: '> **该模型在当前网络环境不可用**：境外模型在境内网络会被服务商按地域拒绝。可在设置中改用 [[brand]] 云端通道，或换成标注“境内外均可用”的模型后重新发送。',
  "quotaExhaustedNoTopUp": "> **AI 服务余额不足**：当前通道的余额或配额已用完。请联系本服务的运营方。",
  quotaExhaustedNotice: '> **AI 服务余额不足**：当前通道的余额或配额已用完。使用自备 Key 时请到服务商（如 OpenRouter）充值；使用 [[brand]] 云端通道时请到官网账户页查看余额。',
  contextOverflowNotice: '> **对话上下文超出模型窗口**：已尝试自动压缩仍超限。建议开启新对话继续，或减少一次携带的文件数量与长度。',
  networkUnreachableNotice: '> **网络连接异常**：连不上 AI 服务，可能是网络断开或网络设置有问题。请检查网络后重新发送这条消息。',
  dataPolicyUnavailableNotice: '> **模型暂时不可用**：请稍后重试，或换一个模型。',
  emptyAnswerNotice: '> 模型这次没有给出回答。请再发一次，或换一个模型。已完成的步骤照常计入用量。',
  emptyAnswerAfterChangeNotice: '> 模型可能已经改动了部分内容，但没有给出说明。请先查看文件和日程，再决定是否重新发送。已完成的步骤照常计入用量。',
  interruptedRunEndedNotice: '> **连接曾中断**：断线期间这一轮已在后台结束，上面显示的内容可能不完整。刷新页面或重新打开这个会话可查看完整记录。',
  internalErrorNotice: '> **本轮执行被内部错误中断**：已完成的操作与工具执行过程都已保存，可在历史里查看。请再发一次消息继续；如果反复出现，请通过右下角反馈把这段对话发给我们。',
  // 子任务进度行
  subtaskStarted: '子任务开始',
  subtaskEnded: '子任务结束',
  // 文档流式写入占位
  docStreamingPlaceholder: '*（正在向文档流式写入内容…）*',
  // 流式写入失败：宁可把失败摆出来，也不能停在上面那句「正在写入」（dev-board#465）
  docStreamFailedNotice: '> **内容没能写进文档**：{reason}。文件已经建好但可能是空的，请打开确认；需要的话让我重写一次。',
  docStreamReasonEditorNotReady: '文档编辑器尚未就绪',
  docStreamReasonLoadFailed: '文档未能打开，内容没有写进去',
  docStreamReasonWrongTarget: '编辑器当前打开的不是本次写入的目标文档',
  docStreamReasonInsertFailed: 'stream_insert 失败',
  docStreamReasonFlushFailed: 'stream_flush 失败',
  docStreamReasonBlocked: '内容没能写进文档',
  docStreamReasonNoBody: '模型没有向文档输出任何正文',
  docStreamReasonNoTracking: '这份文档不能留修订痕迹，所以没有写入',
  docStreamReasonNothingReceived: '文档没有收到任何内容',
  missingFileIdError: '缺少文件ID',
  fileNotFoundError: '文件不存在',
  editorNotReadyError: '编辑器未就绪',
  editorNotReadyOpenDocError: '编辑器未就绪，请先打开一个文档',
  editorStillBootingError: '编辑器仍在启动，请稍后重试同一步',
  editorLoadFailedError: '文档未能打开（{code}），这一步没有执行；请告知用户并停止对该文档的编辑',
  checkpointMissingIdError: '检查点恢复缺少文件或操作标识',
  checkpointInProgressError: '该文档已有检查点恢复进行中',
  checkpointStillRestoringError: '检查点仍在恢复，请稍后重新加载文档',
  checkpointEditorNotReadyError: '目标编辑器尚未就绪，未恢复快照',
  checkpointPauseSaveFailedError: '无法暂停目标文档的保存，未恢复快照，请重新打开文档后重试',
  checkpointCancelledError: '检查点恢复已被取消或取代',
  checkpointDrainedUncertainError: '此前保存结果不确定，未恢复快照，请核对文件后重试',
  checkpointEditorChangedError: '恢复期间目标编辑器已变化，请重新打开文档核对',
  checkpointStateChangedError: '检查点恢复状态已变化，请重新发起恢复',
  checkpointReloadFailedError: '快照已写回，但编辑器重载失败，请停止编辑并重新打开文档',
  checkpointUnknownPhaseError: '未知检查点恢复阶段',
  checkpointRestoringStepSkippedError: '检查点正在恢复，这一步未执行，请等待恢复完成',
  pdfExportFailedError: 'PDF 导出失败',
  pdfExportEmptyError: 'PDF 导出结果为空',
  pdfExportTooLargeError: '导出的 PDF 超过 {mb}MB，无法经 AI 存进项目；请用菜单“文件 → 导出为 PDF”另存',
  // 过程卡兜底标题（ProcessCard.vue 按此串识别系统卡，勿改措辞）
  systemOperation: '系统操作',
  // artifact 兜底文件名
  taskListArtifact: '任务清单',
  planArtifact: '计划',
  "bqtMemberInvalid": "包晴天会员已失效，请在包晴天 App 续费会员后重试。",
  "bqtAiClosed": "你的包晴天会员有效，但 AI 工作台已在包晴天关闭。请在包晴天 App 中开启后重试。",
  "bqtModelNotAllowed": "包晴天律师账户只能使用 DeepSeek 模型，请切换到 DeepSeek 后重试。",
  "bqtInsufficientPoints": "包晴天积分不足，请在包晴天 App 充值积分后重试。",
  "bqtOutstandingDebt": "此前有一笔扣点未成功。请在包晴天 App 充值积分，然后联系客服处理。",
  "bqtUnavailable": "包晴天服务暂时不可用，请稍后重试。",
  "bqtRechargeViaBqt": "包晴天会员请在包晴天 App 充值或续费，[[brand]] 内不提供充值。",
  "stopConfirmedWithEdits": "已停止。已完成 {count} 次文档修改。"
}
