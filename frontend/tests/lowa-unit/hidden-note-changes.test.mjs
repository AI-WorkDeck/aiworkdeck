// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Hiding and showing the tracked changes brings a deleted note back as a copy: a new number, the same words, none of the
// changes in it. The worker's own functions put those changes back (dev-board#3162); here they run over a mock document
// that loses the same things. The real engine is covered by lowa-e2e/docx-read-keeps-content.mjs.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const slice = (from, to) => {
  const start = source.indexOf(from), stop = source.indexOf(to, start)
  assert.ok(start >= 0 && stop > start, 'the worker contains ' + from)
  return source.slice(start, stop)
}
const code = slice('function quietly(', '// The docx export finds a paragraph') + slice('// ---- What hiding the changes would lose', '// 启动 / 换文档时复位')

/** `notes`: [{ kind, words, gone, changes: [{ type, from, to, author }] }] in document order. `fails(words, type)`: makeRedline throws. */
function file(notes, { fails = () => false } = {}) {
  let shown = true, numbers = 1, ids = 1
  const handed = [], released = new Set(), logs = [], written = []
  const own = object => { handed.push(object); return object }
  const enumeration = items => { let i = 0; return own({ hasMoreElements: () => i < items.length, nextElement: () => own(items[i++]()) }) }
  const all = notes.map(note => ({ ...note, number: numbers++, changes: (note.changes || []).map(change => ({ ...change, id: 'r' + ids++ })) }))
  const body = { supportsService: () => false }
  const portion = (type, words, change, starts) => () => ({
    getString: () => words, change, starts,
    getPropertyValue: name => ({ TextPortionType: type, RedlineDateTime: change && change.date })[name],
  })
  const handle = note => own({
    getString: () => note.words, supportsService: name => /note$/.test(name) && (name.endsWith('Footnote') || name.endsWith(note.kind)) /* the engine calls an endnote a footnote as well */,
    getPropertyValue: name => { assert.equal(name, 'ReferenceId'); return note.number },
    createEnumeration: () => enumeration([() => ({ createEnumeration: () => {
      const portions = []
      let at = 0
      for (const change of note.changes) {
        portions.push(portion('Text', note.words.slice(at, change.from)), portion('Redline', '', change, true), portion('Text', note.words.slice(change.from, change.to)), portion('Redline', '', change, false))
        at = change.to
      }
      return enumeration([...portions, portion('Text', note.words.slice(at))])
    } })]),
    createTextCursor: () => {
      let from = 0, to = 0
      return own({
        goRight: (n, select) => { to += n; if (!select) from = to; return to <= note.words.length },
        makeRedline: (type, [author]) => {
          if (fails(note.words, type)) throw new Error('injected')
          written.push(`${note.kind} ${note.words}${note.gone ? '' : ' (not deleted)'}`)
          note.changes.push({ id: 'r' + ids++, type, from, to, author: author.Value })
        },
      })
    },
  })
  const listed = kind => () => { const there = all.filter(note => note.kind === kind && (shown || !note.gone)); return own({ getCount: () => there.length, getByIndex: i => handle(there[i]) }) }
  const xModel = {
    getText: () => body, getDrawPage: () => own({ getCount: () => 0 }), getFootnotes: listed('Footnote'), getEndnotes: listed('Endnote'),
    getRedlines: () => own({ createEnumeration: () => enumeration([
      ...all.filter(note => shown || !note.gone).flatMap(note => note.changes.map(change => () => ({ getPropertyValue: name => name === 'RedlineIdentifier' ? change.id : own({ getText: () => handle(note) }) }))),
      () => ({ getPropertyValue: name => name === 'RedlineIdentifier' ? 'body' : own({ getText: () => body }) }),
    ]) }),
    getUndoManager: () => ({ isLocked: () => false, lock() {}, unlock() {} }), lockControllers() {}, unlockControllers() {},
    getPropertyValue: () => true, setPropertyValue() {},
  }
  const env = {
    xModel, ctrl: {}, css: {}, balloonModel: null, modifyListener: null, modifySuspended: false, reviewRevision: 1, nothingDeletedAt: -1,
    REVISION_VIEWS: ['all', 'final', 'margin', 'balloons'], DEFAULT_REVISION_VIEW: 'all', zetajs: { sameUnoObject: (a, b) => a === b },
    isWriterDoc: () => true, hasAnyRedline: () => true, hasParagraphSpanningDeletion: () => false, currentReviewRevision: () => 1,
    readShowChanges: () => shown, readShowChangesInMargin: () => false, applyShowChangesInMargin: () => null,
    applyShowChanges: on => {
      if (on && !shown) for (const note of all) if (note.gone) { note.number = numbers++; note.changes = [] }
      shown = on
      return null
    },
    invalidateParaIndex() {}, revisionViewState: () => ({}), withViewOnlyChange: fn => fn(), errStr: e => e.message, log: line => logs.push(line),
    releaseUno: (...objects) => objects.forEach(object => released.add(object)), mkProp: (Name, Value) => ({ Name, Value }), propOf: (o, name) => o && o[name],
    redlinePortionInfo: t => ({ id: t.change.id, type: t.change.type, author: t.change.author, isStart: t.starts, under: null }),
  }
  const { view, plan } = new Function('env', `with (env) { ${code}; return { view: applyRevisionView, plan: () => hiddenPlan } }`)(env)
  return {
    logs, written, plan, read() { view('final'); view('all') },
    changes: () => all.map(note => note.changes.map(({ type, from, to, author }) => ({ type, from, to, author }))),
    leaked: () => handed.filter(object => !released.has(object)).length,
  }
}
const deletion = [{ type: 'Delete', from: 3, to: 8, author: '张三' }]
const WORDS = '同上，见附件一。'

for (const [name, notes] of [
  ['two footnotes, the second deleted', [{ kind: 'Footnote', words: WORDS }, { kind: 'Footnote', words: WORDS, gone: true, changes: deletion }]],
  ['two footnotes, the first deleted', [{ kind: 'Footnote', words: WORDS, gone: true, changes: deletion }, { kind: 'Footnote', words: WORDS }]],
  ['two deleted footnotes, one changed', [{ kind: 'Footnote', words: WORDS, gone: true }, { kind: 'Footnote', words: WORDS, gone: true, changes: deletion }]],
  ['a footnote and a deleted endnote', [{ kind: 'Footnote', words: WORDS }, { kind: 'Endnote', words: WORDS, gone: true, changes: deletion }]],
  ['an endnote and a deleted footnote', [{ kind: 'Endnote', words: WORDS }, { kind: 'Footnote', words: WORDS, gone: true, changes: deletion }]],
  ['a changed footnote that stays and a deleted one', [{ kind: 'Footnote', words: WORDS, changes: deletion }, { kind: 'Footnote', words: WORDS, gone: true, changes: deletion }]],
]) test('notes with the same words: ' + name, () => {
  const it = file(notes), before = it.changes()
  for (let i = 0; i < 3; i++) {
    it.read()
    assert.deepEqual(it.changes(), before, 'after reading ' + (i + 1))
  }
  assert.ok(it.written.length, 'the deleted note got its changes back')
  assert.ok(!it.written.some(line => line.includes('not deleted')), 'nothing was written into the note that stayed')
  assert.deepEqual(it.logs, [])
})

test('one note that fails does not keep the others from getting their changes back', () => {
  const it = file(['甲注甲注甲注甲注', '乙注乙注乙注乙注', '丙注丙注丙注丙注'].map(words => ({ kind: 'Footnote', words, gone: true, changes: deletion })), { fails: words => words.startsWith('乙') })
  const [first, , third] = it.changes()
  it.read()
  assert.deepEqual(it.changes(), [first, [], third])
  assert.equal(it.logs.length, 1)
  assert.equal(it.plan().model, null, 'what was planned holds no longer: the next reading looks again')
})

test('reading lets go of every engine object it asked for', () => {
  const it = file(Array.from({ length: 5 }, (_, i) => ({ kind: i % 2 ? 'Endnote' : 'Footnote', words: '注文注文注文' + i + '号', gone: true, changes: deletion })))
  it.read(); it.read()
  assert.deepEqual(it.logs, [])
  assert.equal(it.leaked(), 0)
})
