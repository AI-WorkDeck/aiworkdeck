// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Shell-first cold start (dev-board#2055 S2a, spec readiness/specs/S2-cold-start.md).
// On a desktop that has launched before, the launch page hands over to the workbench right away instead of
// waiting ~5–8 s for the bundled backend. The wait itself (same probe, same deadline as before) moves into one
// shared promise that the workbench awaits; a backend that never comes up still ends on the launch failure page.
// Zero Vue/uni dependencies so node --test can run it (tests/launch/shell-boot.test.mjs).

/** Poll until the backend answers; resolves the status, or null at the deadline. */
export async function waitBackend({ probe, sleep, now = Date.now, deadlineMs = 90000, stepMs = 1500, onWaiting }) {
  const deadline = now() + deadlineMs
  let told = false
  while (now() < deadline) {
    try {
      return await probe()
    } catch (e) {
      if (!told && onWaiting) { onWaiting(); told = true }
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
