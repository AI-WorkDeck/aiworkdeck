// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Shell-first cold start (dev-board#2055 S2a, spec readiness/specs/S2-cold-start.md).
// On a desktop that has launched before, the launch page hands over to the workbench right away instead of
// waiting ~5–8 s for the bundled backend. The wait itself (same probe, same deadline as before) moves into one
// shared promise that the workbench awaits; a backend that never comes up still ends on the launch failure page.
// Zero Vue/uni dependencies so node --test can run it (tests/launch/shell-boot.test.mjs).

/** Reject when one probe outlives its own timeout, so a single held request cannot eat the whole wait. */
function withProbeTimeout(promise, ms, setTimer, clearTimer) {
  if (!(ms > 0)) return promise
  let id
  const timeout = new Promise((_, reject) => { id = setTimer(() => reject(new Error('probe-timeout')), ms) })
  return Promise.race([promise, timeout]).finally(() => clearTimer(id))
}

/**
 * Poll until the backend answers; resolves the status, or null at the deadline.
 * dev-board#2364: each probe has its own timeout (the desktop holds requests while the backend boots, and a
 * request without a timeout waited ~60 s); the deadline matches the desktop's 120 s backend start timeout.
 * dev-board#3130: `giveUp` is asked after each failed probe; true ends the wait early, waiting would not help.
 * 'wait' starts the deadline again: the backend is still copying the database or reading through it.
 */
export async function waitBackend({ probe, sleep, now = Date.now, deadlineMs = 120000, stepMs = 1500, probeTimeoutMs = 0,
  setTimer = setTimeout, clearTimer = clearTimeout, onWaiting, giveUp }) {
  let deadline = now() + deadlineMs
  let told = false
  while (now() < deadline) {
    try {
      return await withProbeTimeout(Promise.resolve().then(probe), probeTimeoutMs, setTimer, clearTimer)
    } catch (e) {
      if (!told && onWaiting) { onWaiting(); told = true }
      const answer = giveUp && await giveUp()
      if (answer === 'wait') deadline = now() + deadlineMs
      else if (answer) return null
      await sleep(stepMs)
    }
  }
  return null
}

let pending = null

/** Start the one shared backend wait (idempotent while it is running). */
export function startBackendWait(options) {
  if (!pending) pending = waitBackend(options).finally(() => { pending = null })
  return pending
}

/** The running backend wait, or null when none is running (backend ready, or not launched shell-first). */
export function backendWait() {
  return pending
}

/** Test hook. */
export function resetBackendWait() {
  pending = null
}
