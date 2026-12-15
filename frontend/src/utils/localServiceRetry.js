// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * dev-board#2364: retry a failed load once when the desktop's local service is (or becomes) healthy.
 *
 * Unlike watchLocalServiceRecovery (C34, down → healthy after a crash only), a cold start counts here too:
 * the service is "not yet confirmed" until the first healthy snapshot, so starting → healthy also earns a retry.
 * One credit per healthy period: a healthy snapshot after any non-healthy one (or the first one seen) earns
 * one credit, any non-healthy snapshot drops it. The credit is spent only while the caller is failed and not
 * busy; a retry that fails again waits for the next down → healthy, so a load that keeps failing on a healthy
 * service never loops. No host backend (browser, old shell): a no-op.
 *
 * @param {object} o
 * @param {object} o.backend      host.backend ({ getHealth, onHealthChanged }) or null
 * @param {Function} o.retry      the reload / reboot to run
 * @param {Function} o.isFailed   true while the caller shows its failure state
 * @param {Function} [o.isBusy]   true while a load is running (no retry then; the credit waits)
 * @param {number} [o.delayMs]    wait before retrying (0: at once)
 * @returns {{ failed: () => void, dispose: () => void }} call failed() after each failed load
 */
export function createLocalServiceRetry({ backend, retry, isFailed, isBusy = () => false, delayMs = 0,
  setTimer = setTimeout, clearTimer = clearTimeout }) {
  if (!backend || typeof backend.onHealthChanged !== 'function') return { failed() {}, dispose() {} }
  let unconfirmed = true
  let credit = false
  let timer = null
  let disposed = false
  const run = () => {
    if (disposed || !isFailed() || isBusy()) return
    try { Promise.resolve(retry()).catch(() => {}) } catch (e) { /* the caller shows its own failure */ }
  }
  const spend = () => {
    if (disposed || !credit || timer || !isFailed() || isBusy()) return
    credit = false
    if (delayMs > 0) timer = setTimer(() => { timer = null; run() }, delayMs)
    else run()
  }
  const observe = (snapshot) => {
    if (disposed || !snapshot || typeof snapshot.state !== 'string') return
    if (snapshot.state !== 'healthy' || snapshot.ok !== true) {
      unconfirmed = true
      credit = false
      if (timer) { clearTimer(timer); timer = null }
      return
    }
    if (unconfirmed) { unconfirmed = false; credit = true }
    spend()
  }
  let unsubscribe = null
  try { unsubscribe = backend.onHealthChanged(observe) } catch (e) { unsubscribe = null }
  return {
    failed() {
      spend()
      if (typeof backend.getHealth !== 'function') return
      try { Promise.resolve(backend.getHealth()).then(observe, () => {}) } catch (e) { /* no snapshot: wait for events */ }
    },
    dispose() {
      disposed = true
      if (timer) { clearTimer(timer); timer = null }
      if (typeof unsubscribe === 'function') unsubscribe()
      unsubscribe = null
    },
  }
}
