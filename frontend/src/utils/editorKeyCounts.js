// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Test builds only (dev-board#3203): how many keys reached the workbench page, the editor page and the engine, and
// how many landed on a control of the workbench within a second of a click on the document (beside), one
// segment for every time a document is opened. Counts and times, never the key, the text or the file name.

/** Set by desktop-build.yml for test builds (VITE_EDITOR_KEY_COUNTS=1); releases and the clean build leave it out. */
export function keyCountsOn() {
  try { return import.meta.env.VITE_EDITOR_KEY_COUNTS === '1' } catch (e) { return false }
}

const none = () => ({ n: 0, first: 0, last: 0 })

/**
 * write(line): one line of the log, totals of the segment so far. ask(): the engine's {n, first, last}, null when it
 * does not answer. Written when typing has stopped for two seconds and when the segment ends.
 */
export function createEditorKeyCounts({ write, ask, now = Date.now }) {
  let segment, counts, timer = null, last = ''
  const start = () => { segment = Math.random().toString(36).slice(2, 10); counts = { page: none(), editor: none(), beside: none() }; last = '' }
  const line = (of, engine) => {
    const data = { open: of.segment, page: { ...of.counts.page }, editor: { ...of.counts.editor }, beside: { ...of.counts.beside }, engine }
    const text = JSON.stringify(data)
    if (of.segment === segment) { if (text === last) return; last = text }
    write(data)
  }
  const flush = async () => {
    timer = null
    const of = { segment, counts }
    let engine = null
    try { engine = await ask() } catch (e) { /* null: the engine did not answer */ }
    if (of.segment !== segment) return // ended meanwhile, and written then
    line(of, engine || null)
    if (!engine && !timer) timer = setTimeout(flush, 5000)
  }
  const count = where => {
    const at = now(), c = counts[where]
    c.n++; c.last = at; if (!c.first) c.first = at
    clearTimeout(timer)
    timer = setTimeout(flush, 2000)
  }
  const end = () => {
    if (timer) line({ segment, counts }, null) // counted since the last line, and the engine can no longer be asked
    clearTimeout(timer); timer = null
    start()
  }
  start()
  return { page: () => count('page'), editor: () => count('editor'), beside: () => count('beside'), end }
}
