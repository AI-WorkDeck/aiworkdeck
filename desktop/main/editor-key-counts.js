// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: what the window may put in desktop.log about keys. Numbers and a random segment id, nothing else.

function count(c) {
  if (!c || typeof c !== 'object') return null
  const [n, first, last] = [c.n, c.first, c.last].map(Number)
  return [n, first, last].every(Number.isSafeInteger) ? { n, first, last } : null
}

/** null when it is not such a record. */
function editorKeyCounts(data) {
  if (!data || typeof data !== 'object' || !/^[a-z0-9]{1,12}$/.test(String(data.open))) return null
  const page = count(data.page), editor = count(data.editor)
  return page && editor ? { open: String(data.open), page, editor, beside: count(data.beside), engine: count(data.engine) } : null
}

module.exports = { editorKeyCounts }
