// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Notices a document engine that stopped answering without saying so (dev-board#3178): no crash signal, no result,
// while its page is alive and keeps reporting "timed out" (that is the page speaking, not the engine).
// Only an engine that was given something (a key, a command) and has not answered for it is timed; an idle one is
// never asked. Time is counted in ticks, so a computer that slept or a page the browser slowed down adds at most one.
import { actionBudgetMs, DEFAULT_ACTION_BUDGET_MS } from '../composables/zetaOfficeRelay.js'

export const WATCH_TICK_MS = 5000
/** Silent this long: one small question, so a key that changed nothing does not look like a stop. */
export const STALL_ASK_MS = 10000
/** Nothing is taken for stopped earlier than this. Measured: see ref/doc-editor/engine-heap.md. */
export const STALL_MIN_MS = 60000
/** The engine answers nothing while it opens or exports the file; other work on the same file is of that order. */
export const STALL_WORK_FACTOR = 4
/** Closing asks sooner: the answer is the user's, and staying loses nothing. */
export const CLOSE_MIN_MS = 20000
/** A save that is still moving (a slow upload) is waited for this long before closing asks. */
export const CLOSE_MAX_MS = 120000

export function createEngineWatch({ now = Date.now } = {}) {
  let given = 0, settled = 0, silent = 0, longest = 0, last = now(), long = [] // the commands in hand that may take long
  const heard = () => { longest = Math.max(longest, silent); silent = 0 }
  const settle = (n) => { heard(); settled = Math.max(settled, n); long = long.filter(c => c.n > settled) }
  return {
    /** Something the engine has to handle. Returns its number, for answered(). */
    gave(ms = 0) {
      if (settled >= given) silent = 0
      given++
      if (ms > 0) long.push({ n: given, ms })
      return given
    },
    /** The engine answered number n, so it has handled everything given before it (it works in order). */
    answered: settle,
    /** Any other sign of life: progress, a change it reports, a late result. */
    heard,
    owes: () => settled < given,
    silentMs: () => (settled < given ? silent : 0),
    /** The longest silence that ended by itself: this file does keep the engine that busy. A stop never ends, so never counts. */
    longestMs: () => longest,
    /** The longest wait the work in hand may take. */
    allowMs: () => Math.max(0, ...long.map(c => c.ms)),
    tick() {
      const at = now()
      if (settled < given) silent += Math.max(0, Math.min(at - last, WATCH_TICK_MS * 1.5))
      last = at
    },
  }
}

// Asked all the time while someone types or moves the caret, and about one place only: the file's own time is enough.
const SMALL_QUESTIONS = ['get_selection', 'get_cursor_context', 'get_formatting', 'get_paragraph']
/** Goes through the whole file and changes nothing: once answered, that time is the measure for the next one. */
export const isWholeRead = action => ['get_document_text', 'get_outline', 'get_clauses', 'list_revisions', 'list_comments', 'find_text_locations'].includes(action)

/** How long a command may stay silent: the ones with a long budget may use it up and half as much again. */
export function commandAllowanceMs(action, { fileMs = 0, tookMs = 0, waitForCompletion = false } = {}) {
  if (waitForCompletion) return Infinity
  // An export is also what a stopped engine leaves behind (autosave), so the file's own time is the measure once known.
  if ((action === 'export_document' && fileMs > 0) || SMALL_QUESTIONS.includes(action)) return 0
  if (isWholeRead(action) && tookMs > 0) return STALL_WORK_FACTOR * tookMs
  const budget = actionBudgetMs(action)
  return budget > DEFAULT_ACTION_BUDGET_MS ? budget * 1.5 : 0
}

/**
 * Saves before closing or quitting, without waiting forever: resolves { saved, failed, timedOut }.
 * Gives up when the engine has been silent past what this file needs, or after maxMs. The save itself goes on.
 */
export async function saveWithin(inst, options, { maxMs = CLOSE_MAX_MS, pollMs = 500, now = Date.now } = {}) {
  let timer, stopped = false
  const started = now()
  const limit = new Promise(resolve => {
    const look = () => {
      if (stopped) return
      if (now() - started >= maxMs || inst.engineSilentForClose?.()) resolve({ saved: false, failed: false, timedOut: true })
      else timer = setTimeout(look, Math.max(1, Math.min(pollMs, maxMs - (now() - started))))
    }
    look()
  })
  const save = (async () => {
    try { return { saved: (await inst.flushSave(options)) !== false, failed: false, timedOut: false } }
    catch (e) { console.warn('[editor] save before closing failed:', e); return { saved: false, failed: true, timedOut: false } }
  })()
  try { return await Promise.race([save, limit]) } finally { stopped = true; clearTimeout(timer) }
}
