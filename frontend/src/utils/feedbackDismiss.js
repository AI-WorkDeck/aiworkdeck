// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * 反馈面板能否用 Esc / 点遮罩关闭（dev-board#1907）。
 * 草稿（form）保持模态，免得误触丢掉正在写的反馈；提交中也不关。
 * 结果页与「我的反馈」是只读视图，遮罩不该把整个工作台挡住。
 */
export function canDismissFeedback(view, submitting) {
  return !submitting && view !== 'form'
}
