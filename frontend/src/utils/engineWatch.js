// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Notices a document engine that stopped answering without saying so (dev-board#3178): no crash signal, no result,
// while its page is alive and keeps reporting "timed out" (that is the page speaking, not the engine).
// Only an engine that was given something (a key, a command) and has not answered for it is timed; an idle one is
// never asked. Time is counted in ticks, so a computer that slept or a page the browser slowed down adds at most one.
import { actionBudgetMs, DEFAULT_ACTION_BUDGET_MS } from '../composables/zetaOfficeRelay.js'

export const WATCH_TICK_MS = 1000
/** What one tick counts at most: the night a computer slept is not silence. */
const COUNT_MAX_MS = 1500
/** Silent this long: one small question, so a key that changed nothing does not look like a stop. */
export const STALL_ASK_MS = 2000
/** From here on "saved" is not said any more; from STALL_TELL_MS on, or later on a slow file, the user is told. */
export const STALL_DOUBT_MS = 3000
export const STALL_TELL_MS = 10000
/** Telling asks for less than giving up does: it goes away by itself when the engine was only slow. */
export const STALL_TELL_FACTOR = 2
/** Still nothing: the notice adds that the user can close the file and open it again. */
export const STALL_CLOSE_MS = 60000
/**
 * Only silence is taken for a stop, and not earlier than this: opening again loses what was not saved, and a long file
 * can be silent for three minutes and come back. A crash is reported, and opened again at once.
 */
export const STALL_MIN_MS = 300000
/** Opening again after a stop or a crash, and nothing moves: there is nothing typed to lose, so once more sooner. */
export const REOPEN_MIN_MS = 60000
/** The engine answers nothing while it opens or exports the file; other work on the same file is of that order. */
export const STALL_WORK_FACTOR = 4
/** Closing asks sooner: the answer is the user's, and staying loses nothing. */
export const CLOSE_MIN_MS = 20000
/** A save that is still moving (a slow upload) is waited for this long before closing asks. */
export const CLOSE_MAX_MS = 120000

export function createEngineWatch({ now = Date.now } = {}) {
  let given = 0, settled = 0, silent = 0, longest = 0, last = now(), asked = [] // the commands not answered yet
  // The silence there already was when a question went out. A key may have no answer, so the time before the first
  // question can be the user reading: it counts towards a stop, never as how long this file keeps the engine busy.
  let before = null
  const owes = () => settled < given
  const count = () => {
    const at = now()
    if (owes()) silent += Math.max(0, Math.min(at - last, COUNT_MAX_MS))
    last = at
  }
  const heard = () => {
    if (before !== null) longest = Math.max(longest, silent - before)
    silent = 0
    before = asked.some(c => c.waited) ? 0 : null
  }
  const gave = () => {
    count()
    if (!owes()) silent = 0
    return ++given
  }
  return {
    /** A key or a click: something the engine has to handle, with no answer of its own. */
    gave,
    /** A command, which may take ms. Returns its number, for answered() and unanswered(). */
    asked(ms = 0) {
      const n = gave()
      before ??= silent
      asked.push({ n, ms, waited: true })
      return n
    },
    /** The engine answered number n, so it has handled everything given before it (it works in order). */
    answered(n) {
      settled = Math.max(settled, n)
      asked = asked.filter(c => c.n > settled)
      heard()
    },
    /** Nobody waits for the answer to number n any more. It may still come, so what it may take stays allowed. */
    unanswered(n) { for (const c of asked) if (c.n === n) c.waited = false },
    /** Any other sign of life: progress, a change it reports, a late result. */
    heard,
    owes,
    silentMs: () => (owes() ? silent : 0),
    /** The longest wait for an answer that did end: this file does keep the engine that busy. A stop never ends, so never counts. */
    longestMs: () => longest,
    /** How long a question has waited by now. A key alone asks nothing. */
    waitedMs: () => (owes() && before !== null ? silent - before : 0),
    /** The longest wait the work in hand may take. */
    allowMs: () => Math.max(0, ...asked.map(c => c.ms)),
    /** The same for the one command the engine is at: it works in order, so what waits behind it explains no silence. */
    inHandMs: () => asked[0]?.ms || 0,
    tick: count,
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
