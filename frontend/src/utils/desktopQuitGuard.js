// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Pause model/tool writes first; only then can editor saves form an exit barrier.
export function createDesktopQuitGuard({ prepare, abort, flush, confirm, progress, errorText,
  now = Date.now, timeoutMs = 50000, wait = ms => new Promise(resolve => setTimeout(resolve, ms)) }) {
  let generation = 0
  let pending = null
  let attemptId = null
  let abortPending = null
  const abortOnce = () => {
    if (!abortPending && attemptId) abortPending = Promise.resolve().then(() => abort({ attemptId }))
    return abortPending
  }
  const cancel = async () => {
    generation++
    return await abortOnce()
  }
  return {
    cancel,
    prepare() {
      if (pending) return pending
      const current = ++generation
      attemptId = globalThis.crypto.randomUUID()
      abortPending = null
      const attempt = { attemptId }
      pending = (async () => {
        let started = now()
        const checkCancelled = () => {
          if (current !== generation) throw Object.assign(new Error(errorText('cancelled')), { cancelled: true })
        }
        const check = () => {
          checkCancelled()
          if (now() - started >= timeoutMs) throw new Error(errorText('timeout'))
        }
        const report = async (stage) => {
          if (await progress(stage) === false) throw Object.assign(new Error(errorText('cancelled')), { cancelled: true })
          checkCancelled()
        }
        try {
          await report('pausing')
          while (true) {
            check()
            const state = await prepare(attempt)
            check()
            if (state?.ready === true) break
            await wait(300)
          }
          await report('saving')
          const result = await flush()
          check()
          if (result.failed) throw new Error(errorText(saveFailedKey(result)))
          if (confirm) {
            await report('confirming')
            const accepted = await confirm({ isCurrent: () => current === generation })
            checkCancelled()
            if (accepted === false) throw Object.assign(new Error(errorText('cancelled')), { cancelled: true })
            // Reading and choosing a version action is not part of the save deadline.
            // Recheck saves before ACK in case the confirmation itself edited a file.
            started = now()
            await report('saving')
            const finalSave = await flush()
            check()
            if (finalSave.failed) throw new Error(errorText(saveFailedKey(finalSave)))
          }
          return { ok: true }
        } catch (error) {
          let recoveryPending = false
          try { recoveryPending = (await abortOnce())?.paused > 0 } catch (_) { recoveryPending = true }
          return { ok: false, ...(error.cancelled && !recoveryPending ? { cancelled: true } : {}), error: (error.message || errorText('saveFailed'))
            + (recoveryPending ? '\n' + errorText('recoveryPending') : '') }
        } finally {
          pending = null
        }
      })()
      return pending
    },
  }
}

/** 没存上的是文档、是案件信息，还是都有 */
const saveFailedKey = ({ failed, profile = 0 }) => (!profile ? 'saveFailed' : profile < failed ? 'saveFailedBoth' : 'saveFailedProfile')

const workbenches = new Map()
/** profile：这一处存的是案件信息，不是文档 */
export function registerQuitSave(owner, save, { profile = false } = {}) { workbenches.set(owner, { save, profile }) }
export function unregisterQuitSave(owner) { workbenches.delete(owner) }
export async function flushQuitWorkbenches() {
  let failed = 0
  let profileFailed = 0
  for (const { save, profile } of workbenches.values()) {
    let count
    try { count = (await save()).failed || 0 } catch (_) { count = 1 }
    failed += count
    if (profile) profileFailed += count
  }
  return profileFailed ? { failed, profile: profileFailed } : { failed }
}
