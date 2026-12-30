// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// F9 tells the check of a save against the file (dev-board#2775) which paragraphs it changed, old and new text.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const source = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const part = name => new RegExp(`^function ${name}\\([\\s\\S]*?^}`, 'm').exec(source)[0]

test('F9 reports the old and the new paragraph of every field it changed, once the undo step is closed', () => {
  const log = []
  const env = { zetajs: { unoObject: (_, o) => o }, css: { frame: {} }, isReviewWritable: () => true, selectionTest: () => () => true, fieldTexts: () => [],
    inUndoStep: (_, fn) => { fn(); log.push('step closed') },
    updateReferences: (n, c, s, changed) => changed.push([{ now: '见第三条' }, '见第二条']),
    updateHeldFields: (s, changed) => changed.push([{ now: '600' }, '200']),
    paragraphTextOf: place => place.now, noteSessionText: (kind, text) => log.push(kind + ' ' + text) }
  new Function(...Object.keys(env), `${part('reportFieldUpdates')}\n${part('fieldUpdateDispatch')}\nreturn fieldUpdateDispatch`)(...Object.values(env))({}, { Complete: '.uno:UpdateFields' }).dispatch({}, [])
  assert.deepEqual(log, ['step closed', 'removed 见第二条', 'touched 见第三条', 'removed 200', 'touched 600'])
})
