// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 R2: the closing settle ends a PPT text edit with Esc. When the edit is still going on after that, its text is
// not committed, so get_doc_kind must not answer settled:true (the host would save and close on it).
// OFFICE_THREAD_SOURCE=<file> runs the same checks on another worker source (negative control).
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
const file = process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)
const source = fs.readFileSync(file, 'utf8')
const settleSrc = source.slice(source.indexOf('function settleInput('), source.indexOf('let nativeKeyRefreshTimer = 0;'))
const kindStart = source.indexOf('  get_doc_kind(p) {')
const kindSrc = source.slice(kindStart, source.indexOf('  // housekeeping: drop the hidden anchor bookmarks.', kindStart))

function harness({ editing, stillEditingAfterEsc }) {
  const st = { editing, keys: [], ended: 0, logs: [] }
  const env = {
    nativeKeyDoc: () => false, drainNativeKeys() {}, isImpressDoc: () => true,
    impressTextEditing: () => st.editing,
    postNativeKeys: keys => { st.keys.push(...keys.map(k => k.key)); if (!stillEditingAfterEsc) st.editing = false },
    impressEditEnded: () => { st.ended++ }, log: m => st.logs.push(m), docKindOf: () => 'impress',
  }
  const exec = new Function(...Object.keys(env),
    'let nativeKeysPending = false, impressEditSaved = false;\n' + settleSrc + '\nreturn {\n' + kindSrc + '\n};')(...Object.values(env))
  return { st, exec }
}

test('Esc ends the text edit: settled', () => {
  const { st, exec } = harness({ editing: true, stillEditingAfterEsc: false })
  const res = exec.get_doc_kind({ settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.success, true); assert.equal(res.settled, true)
  assert.equal(st.ended, 1, 'the end of the edit is reported so the closing save writes it')
})

test('the text edit is still going on after Esc: not settled, with a code the host can act on', () => {
  const { st, exec } = harness({ editing: true, stillEditingAfterEsc: true })
  const res = exec.get_doc_kind({ settle: true, endTextEdit: true })
  assert.deepEqual(st.keys, ['ESCAPE'])
  assert.equal(res.settled, false)
  assert.equal(res.code, 'TEXT_EDIT_NOT_ENDED')
})

test('an ordinary settle (no endTextEdit) does not press Esc and is settled', () => {
  const { st, exec } = harness({ editing: true, stillEditingAfterEsc: true })
  const res = exec.get_doc_kind({ settle: true })
  assert.deepEqual(st.keys, []); assert.equal(res.settled, true)
})
