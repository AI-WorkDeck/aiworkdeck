// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a4bea46f4157784d25643d6ab25132f5b726e325:
 *   src/main/power/agent-awake-service.ts (applyAwakeDecision)
 * Local changes are listed in the root UPSTREAM.md. The upstream notice follows.
 *
 * MIT License
 *
 * Copyright (c) 2026 Lovecast Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
const { ElectronAwakeBlocker } = require('./power/electron-awake-blocker')
const { MacosSystemSleepAssertion } = require('./power/macos-system-sleep-assertion')
const { WindowsPowerRequestAssertion } = require('./power/windows-power-request')

const ROUTE = '/api/desktop/keep-awake'
const ASK_MS = 10_000
// Switched off: the settings page tells us at once when that changes, this only catches a change made elsewhere.
const ASK_WHEN_OFF_MS = 60_000
// How long the last answer still counts while the backend does not answer (it may be restarting).
const ANSWER_VALID_MS = 120_000

/**
 * Keeps this computer awake for remote access (dev-board#1918). The backend knows the setting, whether remote access
 * is on and whether the AI is working; this asks it and holds or releases. Power plans are never changed, and
 * everything held belongs to this process (or ends with it), so a killed app leaves nothing behind.
 *
 * @param ask async () => ({ mode: 'on'|'auto'|'off', hold }) or null when the backend cannot be reached
 */
function createKeepAwake({ ask, reason, powerMonitor, powerSaveBlocker, platform = process.platform, logger = console, now = Date.now, assertion }) {
  const native = assertion ?? (platform === 'darwin' ? new MacosSystemSleepAssertion({ logger, now, onUnexpectedFailure: apply })
    : platform === 'win32' ? new WindowsPowerRequestAssertion({ reason, powerMonitor, logger, onUnexpectedFailure: apply }) : null)
  const blocker = new ElectronAwakeBlocker(powerSaveBlocker, logger)
  let mode = 'off'
  let hold = false
  let active = false
  let answeredAt = -Infinity
  let timer = null
  let latest = null
  let disposed = false

  function apply() {
    if (hold && !disposed) {
      if (native?.start()) {
        blocker.stop()
        active = true
      } else {
        active = blocker.start(native?.fallbackBlockerType?.() ?? 'prevent-app-suspension')
      }
    } else {
      blocker.stop()
      native?.stop()
      active = false
    }
  }

  async function askOnce() {
    let answer = null
    try {
      answer = await ask()
    } catch (e) { /* same as no answer */ }
    if (disposed) return
    if (typeof answer?.hold === 'boolean') {
      answeredAt = now()
      mode = answer.mode
      hold = answer.hold
    } else if (now() - answeredAt > ANSWER_VALID_MS) {
      hold = false
    }
    apply()
  }

  /** Ask now; a question already on its way may predate the change, so this waits for it and asks again. */
  function refresh() {
    clearTimeout(timer)
    const turn = (latest ?? Promise.resolve()).then(askOnce).then(() => {
      if (latest === turn && !disposed) {
        latest = null
        timer = setTimeout(refresh, mode === 'off' && answeredAt > -Infinity ? ASK_WHEN_OFF_MS : ASK_MS)
        timer.unref?.()
      }
      return { mode, active }
    })
    latest = turn
    return turn
  }

  const onResume = () => { refresh() }
  powerMonitor.on('resume', onResume)
  refresh()

  return {
    refresh,
    dispose() {
      disposed = true
      clearTimeout(timer)
      powerMonitor.off('resume', onResume)
      apply()
    }
  }
}

function registerKeepAwakeIpc(ipcMain, keepAwake, allowed) {
  ipcMain.handle('checkba:keep-awake-refresh', (event) => (allowed(event) ? keepAwake.refresh() : null))
}

module.exports = { createKeepAwake, registerKeepAwakeIpc, ROUTE }
