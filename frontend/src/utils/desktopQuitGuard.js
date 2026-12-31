// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Pause model/tool writes first; only then can editor saves form an exit barrier.
// leaveUnsaved(editors): asked when documents cannot be saved; true = leave without them (dev-board#3139).
export function createDesktopQuitGuard({ prepare, abort, flush, confirm, leaveUnsaved, progress, errorText,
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
      // 暂停请求是否被服务接过：从没接过的，就不可能有任务停在半路等恢复（dev-board#2946）
      let reached = false
      // 撤销接口不通时，是否可能有任务停着等恢复：服务明说正在跑、已暂停都是 0 才算没有
      let busy = false
      pending = (async () => {
        let started = now()
        const checkCancelled = () => {
          if (current !== generation) throw Object.assign(new Error(errorText('cancelled')), { cancelled: true })
        }
        const check = () => {
          checkCancelled()
          if (now() - started >= timeoutMs) throw new Error(errorText('timeout'))
        }
        // What is left for saving, less the time to ask about what could not be saved: an editor that stopped answering
        // must end in that question, not in a quit that gives up by itself (dev-board#3178).
        const withinMs = () => Math.max(5000, started + timeoutMs - 10000 - now())
        const report = async (stage) => {
          if (await progress(stage) === false) throw Object.assign(new Error(errorText('cancelled')), { cancelled: true })
          checkCancelled()
        }
        // Editors the user chose to leave unsaved in this attempt only; anything else still blocks the quit.
        const given = new Set()
        const cancelled = () => Object.assign(new Error(errorText('cancelled')), { cancelled: true })
        /** Returns true when the user was asked: the wait is not part of the save deadline, and saves need another look. */
        const settleUnsaved = async (result) => {
          if (!result.failed) return false
          const unsaved = result.unsaved || []
          // Something that cannot be named cannot be given up knowingly
          if (!leaveUnsaved || unsaved.length < result.failed) throw new Error(errorText(saveFailedKey(result)))
          const asking = unsaved.filter(editor => !given.has(editor))
          if (!asking.length) return false
          await report('confirming')
          const leave = await leaveUnsaved(asking)
          checkCancelled()
          if (!leave) throw cancelled()
          for (const editor of asking) given.add(editor)
          return true
        }
        try {
          await report('pausing')
          while (true) {
            check()
            let state
            try {
              state = await prepare(attempt)
            } catch (error) {
              // 本机服务停了：没有任务能停在半路，照常检查哪些没存上，按实际情况说
              if (!reached && serviceUnreachable(error)) break
              // A bare { errMsg } has nothing to show, and it is not about documents
              throw error?.message ? error : new Error(errorText('timeout'))
            }
            reached = true
            busy = !(state && state.running === 0 && state.suspended === 0)
            check()
            if (state?.ready === true) break
            await wait(300)
          }
          await report('saving')
          const result = await flush({ withinMs: withinMs(), given })
          check()
          await settleUnsaved(result)
          if (confirm) {
            await report('confirming')
            const accepted = await confirm({ isCurrent: () => current === generation, offline: !reached })
            checkCancelled()
            if (accepted === false) throw cancelled()
            // Reading and choosing a version action is not part of the save deadline.
            // Recheck saves before ACK in case the confirmation itself edited a file.
            // final：最后一道。这时还有没存上的就不能放行（dev-board#2954 复审 A-1），除非他明确选了不保存
            let finalSave
            do {
              started = now()
              await report('saving')
              finalSave = await flush({ final: true, withinMs: withinMs(), given })
              check()
            } while (await settleUnsaved(finalSave))
          }
          return { ok: true }
        } catch (error) {
          let recoveryPending = false
          try { recoveryPending = (await abortOnce())?.paused > 0 } catch (_) { recoveryPending = busy }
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

/** 请求根本没到本机服务（连接被拒、断开）；超时不算，服务可能还在干活 */
const serviceUnreachable = (error) => {
  const text = String(error?.errMsg || '')
  return /request:fail/i.test(text) && !/timeout/i.test(text)
}

/** 没存上的是文档、是案件信息，还是都有；copyOnly：修改都已在副本里，只是原文件没写 */
const saveFailedKey = ({ failed, profile = 0, copyOnly }) => (copyOnly ? 'copyOnly' : !profile ? 'saveFailed' : profile < failed ? 'saveFailedBoth' : 'saveFailedProfile')

const workbenches = new Map()
/** profile：这一处存的是案件信息，不是文档。save 返回的 unsaved 是没存上的编辑器，退出时据此点名 */
export function registerQuitSave(owner, save, { profile = false } = {}) { workbenches.set(owner, { save, profile }) }
export function unregisterQuitSave(owner) { workbenches.delete(owner) }
export async function flushQuitWorkbenches(options) {
  let failed = 0
  let profileFailed = 0
  const unsaved = []
  const end = options?.withinMs > 0 ? Date.now() + options.withinMs : 0
  let copyOnly = 0
  for (const { save, profile } of workbenches.values()) {
    let count
    try {
      const result = await save(end ? { ...options, withinMs: Math.max(3000, end - Date.now()) } : options)
      count = result.failed || 0
      if (result.unsaved) unsaved.push(...result.unsaved)
      if (result.copyOnly) copyOnly += count
    } catch (_) { count = 1 }
    failed += count
    if (profile) profileFailed += count
  }
  return { failed, ...(profileFailed ? { profile: profileFailed } : {}), ...(unsaved.length ? { unsaved } : {}),
    ...(failed && copyOnly === failed ? { copyOnly: true } : {}) }
}
