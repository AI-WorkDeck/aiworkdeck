// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 用户对一轮 AI 运行的控制（暂停 / 停止后的结果 / 撤销本次修改）的纯判据。
// 网络调用在 useAgentStream 与 ChatInterface 里，这里只放可单测的规则。

/**
 * cancelled 事件的终态文案：本轮已经改过文档时说清「已完成 N 次文档修改」，
 * 否则沿用原来的「已停止生成」。旧后端不带 documentEdits 时退回 documentEdited 布尔。
 */
export function stopNoticeForCancelled(payload, t) {
  const edits = Number(payload && payload.documentEdits) || 0
  if (edits > 0) return t('agentStream.stopConfirmedWithEdits', { count: edits })
  return t('agentStream.stopConfirmed')
}

/**
 * Q26：停止前 AI 已增删条款且编号对不上时，后端在 cancelled 载荷里带一段给用户看的提示
 * （已本地化的 markdown，与历史里保存的那段一致）。没有就返回空串。
 */
export function cancelledNumberingNotice(payload) {
  const notice = payload && typeof payload.numberingNotice === 'string' ? payload.numberingNotice.trim() : ''
  return notice
}

/** cancelled 载荷里「本轮改过文档」的判据（新字段优先，兼容只带布尔的情形）。 */
export function cancelledEditedDocument(payload) {
  if (!payload) return false
  return Number(payload.documentEdits) > 0 || payload.documentEdited === true
}

/**
 * 「撤销本次 AI 修改」入口出不出（只看气泡本身；快照还在不在由后端 GET /undo 回答）：
 * 最后一条助手气泡、流已结束、本轮改过文档、还没撤销过。
 * 停止（stopNotice）与暂停的轮次同样适用——已经落地的修改不会因为停止而回滚。
 */
export function shouldOfferRunUndo(bubble, { isLatest, isStreaming } = {}) {
  if (!bubble || !isLatest || isStreaming) return false
  if (bubble.isStreaming) return false
  return bubble.documentEdited === true
}

/** 确认框与结果提示里的文件清单：《A》、《B》 / "A", "B"。 */
export function formatUndoFiles(names, t) {
  const list = (names || []).map(n => (typeof n === 'string' ? n : n && n.name)).filter(Boolean)
  if (!list.length) return t('chat.undoRunFilesUnknown')
  return list.map(n => t('chat.undoRunFileName', { name: n })).join(t('chat.undoRunFileSeparator'))
}

/**
 * POST /undo 的结果 → 提示文案与入口的下一状态。
 * done：全部恢复，入口换成「已撤销」；partial / failed：保留入口可重试；
 * gone：快照已不在（过期或新一轮已开始），入口撤掉。
 * 确定文件没变（failures 全部 unchanged）才说「还是 AI 改过的样子」；没拿到结果就请用户核对 files。
 */
export function undoResultView(httpStatus, body, t, files = '') {
  const b = body || {}
  if (httpStatus === 404 || b.code === 'NO_CHECKPOINT') {
    return { state: 'gone', message: t('chat.undoRunUnavailable') }
  }
  if (b.code === 'RUN_ACTIVE') return { state: 'idle', message: t('chat.undoRunBusy') }
  if (b.code === 'UNDO_IN_PROGRESS') return { state: 'idle', message: t('chat.undoRunInProgress') }
  if (b.code === 'EDITOR_DISCONNECTED') {
    return { state: 'idle', message: t('chat.undoRunNotUndone', { error: b.message || '' }) }
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    return { state: 'idle', message: httpStatus >= 400 && httpStatus < 500 && b.message
      ? t('chat.undoRunFailed', { error: b.message }) : t('chat.undoRunUnconfirmed', { files }) }
  }
  const failures = Array.isArray(b.failures) ? b.failures : []
  const failureText = failures
    .map(f => t('chat.undoRunFailureItem', { name: f.name || String(f.fileId || ''), error: f.error || '' }))
    .join(t('chat.undoRunFileSeparator'))
  if (b.status === 'ok' || (!failures.length && (b.restored || []).length)) {
    return { state: 'done', message: t('chat.undoRunDone', { files: formatUndoFiles(b.restored, t) }) }
  }
  if (b.status === 'partial') {
    return { state: 'idle', message: t('chat.undoRunPartial', { files: formatUndoFiles(b.restored, t), failures: failureText }) }
  }
  const key = failures.length && failures.every(f => f.unchanged === true) ? 'chat.undoRunNotUndone' : 'chat.undoRunFailed'
  return { state: 'idle', message: t(key, { error: failureText || b.message || '' }) }
}

const UNFINISHED_UNDO = 'awd_undo_unfinished'

/**
 * 撤销从发出到出结果：挡住点击和按键（这期间打进文档的字会被退回一起抹掉），并在本机记一笔，
 * 应用中途被关时下次打开能提醒。返回「结束」函数。
 */
export function beginUndoHold({ files, title, ui, overlay, win = window }) {
  const blockKey = event => { event.preventDefault(); event.stopImmediatePropagation() }
  try { win.localStorage.setItem(UNFINISHED_UNDO, files) } catch (e) { /* 记不下来只是少一次提醒 */ }
  overlay(true)
  win.document?.activeElement?.blur?.()          // 焦点在编辑器 iframe 里时按键到不了这个窗口
  win.focus()
  win.addEventListener('keydown', blockKey, true)
  ui.showLoading({ title, mask: true })
  return () => {
    win.removeEventListener('keydown', blockKey, true)
    ui.hideLoading()
    overlay(false)
    try { win.localStorage.removeItem(UNFINISHED_UNDO) } catch (e) { /* ignore */ }
  }
}

/** 上次撤销没出结果应用就关了：返回涉及的文件（只返回一次），没有就是空串。 */
export function takeUnfinishedUndo(storage) {
  try {
    const files = storage.getItem(UNFINISHED_UNDO) || ''
    storage.removeItem(UNFINISHED_UNDO)
    return files
  } catch (e) { return '' }
}

/**
 * Q22：这一轮失败时什么都没产出（没有正文、没有工具步骤、没有改文件、没有附件产物），
 * 「重试」就是原样再问一次，不用弹「重新生成」那个四段说明的确认框（分支存档、文档不回滚、
 * 拒绝修订……对一轮空失败都不适用）。有任何产出时仍走确认框。
 */
export function isEmptyFailedTurn(bubble) {
  if (!bubble || !bubble.errorNotice) return false
  if (String(bubble.content || '').trim()) return false
  if (bubble.documentEdited) return false
  if ((bubble.processes || []).length || (bubble.fileChanges || []).length || (bubble.artifacts || []).length) return false
  if (bubble.question) return false
  return true
}

/**
 * 「重试/重新生成」前要不要先让服务端回退（QA rc-0.94.0 N1）：服务端已回话但没受理这次发送
 * （如账户调用超时，后端在落库前就拒了，见 AiAgentController.startSession），库里没有这一轮，
 * 回退无从定位（403/400），整条重发链就断在这一步。这时只在本地撤下气泡再原样重发。
 * 断网等「不知道服务端收没收到」的情况不标 sendRejected，照旧走回退，免得库里同一个问题问两遍。
 */
export function needsServerRollback({ resend, source } = {}) {
  return !(resend && source && source.sendRejected === true)
}
