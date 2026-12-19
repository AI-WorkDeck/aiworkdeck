// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Staged wait feedback for opening a local folder (dev-board#2549).
// Keeps the initial indicator quiet (<2s), then surfaces concrete stage + elapsed seconds
// so slow imports / baseline initializations never look frozen.

export function createOpeningFeedback({
  showLoading,
  hideLoading,
  t,
  slowThresholdMs = 2000,
  tickMs = 1000,
}) {
  let phase = 'open'
  let startedAt = 0
  let timer = null
  let active = false

  function safeShow(title) {
    try { showLoading?.(title) } catch (e) { /* indicator failure never blocks open */ }
  }
  function safeHide() {
    try { hideLoading?.() } catch (e) { /* ignore */ }
  }
  function clearTimer() {
    if (timer != null) {
      clearInterval(timer)
      timer = null
    }
  }
  function render() {
    if (!active) return
    if (phase === 'enter') {
      safeShow(t('account.busyEnteringWorkbench'))
      return
    }
    const elapsedMs = Date.now() - startedAt
    if (elapsedMs >= slowThresholdMs) {
      const seconds = Math.max(2, Math.floor(elapsedMs / 1000))
      safeShow(t('account.busyOpeningFolderSlow', { seconds }))
    } else {
      safeShow(t('account.busyOpeningFolder'))
    }
  }

  return {
    start() {
      clearTimer()
      phase = 'open'
      startedAt = Date.now()
      active = true
      render()
      timer = setInterval(render, tickMs)
    },
    setPhase(nextPhase) {
      phase = nextPhase
      if (phase === 'enter') clearTimer()
      render()
    },
    pause() {
      active = false
      clearTimer()
      safeHide()
    },
    stop() {
      active = false
      clearTimer()
      safeHide()
    },
  }
}
