// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { findRevisionsNotShown, readDocxRevisions, revisionsNotShown } from '../../src/utils/docxRevisionCheck.js'
import { revisionCase } from '../lowa-e2e/_revisions-not-shown-fixture.mjs'

const doc = (body, extra = '') => `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" ${extra}><w:body>${body}</w:body></w:document>`
const read = (body, parts = {}) => readDocxRevisions(null, async (_, name) => name === 'word/document.xml' ? doc(body) : parts[name] ?? null)
const p = (x, props = '') => `<w:p>${props && `<w:pPr>${props}</w:pPr>`}${x}</w:p>`
const r = (x) => `<w:r><w:t>${x}</w:t></w:r>`
const ins = (x) => `<w:ins w:id="1">${r(x)}</w:ins>`
const del = (x) => `<w:del w:id="2"><w:r><w:delText>${x}</w:delText></w:r></w:del>`
const shown = (o = {}) => ({ success: true, count: 9, unreadable: 0, ins: '', del: '', insMarks: 0, delMarks: 0, rows: 0, ...o })

test('reads words, moves, joined paragraphs and whole rows from a real package', async () => {
  const { bytes } = await revisionCase('control')
  assert.deepEqual(await readDocxRevisions(bytes), { ins: '六十日附件二质保金百分之五', del: '三十日末尾附件二', insMarks: 0, delMarks: 1, rows: 1 })
})

test('a file without revisions, with format-only revisions or an unreadable one asks the editor nothing', async () => {
  const never = () => assert.fail('no command expected')
  assert.equal(await read(p(r('x'))), null)
  assert.equal(await read(p('<w:r><w:rPr><w:rPrChange w:id="1"><w:rPr/></w:rPrChange></w:rPr><w:t>x</w:t></w:r>', '<w:pPrChange w:id="2"><w:pPr/></w:pPrChange>')), null)
  assert.equal(await findRevisionsNotShown({ bytes: new Uint8Array([1, 2, 3]), execute: never }), null)
})

test('text boxes written twice (mc:Fallback) count once; markup characters are decoded', async () => {
  const box = (x) => `<w:txbxContent>${p(ins(x))}</w:txbxContent>`
  assert.equal((await read(p(`<mc:AlternateContent><mc:Choice>${box('A &amp; B')}</mc:Choice><mc:Fallback>${box('A &amp; B')}</mc:Fallback></mc:AlternateContent>`))).ins, 'A & B')
})

test('words inside a field are not compared, whichever way the field is written; links are', async () => {
  const simple = (instr, x) => p(`<w:fldSimple w:instr="${instr}">${x}</w:fldSimple>${ins('后')}`)
  const char = (type) => `<w:r><w:fldChar w:fldCharType="${type}"/></w:r>`
  assert.equal((await read(simple(' REF a ', ins('域内') + del('旧')))).ins, '后')
  assert.equal((await read(simple(' REF a ', ins('域内') + del('旧')))).del, '')
  assert.equal((await read(simple('HYPERLINK &quot;x&quot;', ins('链接')))).ins, '链接后')
  assert.equal((await read(p(`<w:fldSimple w:instr=" REF a "/>${ins('后')}`))).ins, '后')
  assert.equal((await read(p(`${char('begin')}<w:r><w:instrText> REF a </w:instrText></w:r>${char('separate')}${ins('域内')}${char('end')}${ins('后')}`))).ins, '后')
})

test('a header that is switched off and an unreferenced footnote do not count', async () => {
  const rels = '<Relationships><Relationship Id="r1" Target="header1.xml"/></Relationships>'
  const parts = { 'word/_rels/document.xml.rels': rels, 'word/header1.xml': doc(p(ins('页眉'))), 'word/footnotes.xml': doc(p(ins('脚注'))) }
  const sect = (type, more = '') => p(r('x')) + `<w:sectPr><w:headerReference w:type="${type}" r:id="r1"/>${more}</w:sectPr>`
  assert.equal(await read(sect('first'), parts), null)
  assert.equal((await read(sect('first', '<w:titlePg/>'), parts)).ins, '页眉')
  assert.equal((await read(sect('default') + p('<w:r><w:footnoteReference w:id="1"/></w:r>'), parts)).ins, '页眉脚注')
})

test('revisions joined, split or turned into a move are not missing; words that became plain are', () => {
  const file = { ins: '甲乙丙', del: '丁 戊', insMarks: 0, delMarks: 1, rows: 1 }
  assert.equal(revisionsNotShown(file, shown({ ins: '丙甲乙已', del: '戊丁\n', delMarks: 1, rows: 1 })), null)
  assert.equal(revisionsNotShown(file, shown({ ins: '甲丙', del: '丁戊', delMarks: 1, rows: 1 })).ins, 1)
  assert.equal(revisionsNotShown(file, shown({ ins: '甲乙丙', del: '丁戊', delMarks: 1 })).rows, 1)
  assert.equal(revisionsNotShown(file, shown({ ins: '甲乙丙', del: '丁戊', rows: 1 })).delMarks, 1)
})

const check = async (replies, more = {}) => {
  const { bytes } = await revisionCase('frame-in-cell')
  let calls = 0
  const lost = await findRevisionsNotShown({ bytes, retryMs: 0, retries: 2, execute: async () => { const x = replies[Math.min(calls++, replies.length - 1)]; if (x instanceof Error) throw x; return x }, ...more })
  return { lost: !!lost, calls }
}
const all = shown({ ins: '六十日', del: '三十日' }), superseded = (count) => ({ success: false, code: 'REVIEW_READ_SUPERSEDED', count })

test('reports what the open document does not mark, and nothing when all is there', async () => {
  assert.deepEqual(await check([shown()]), { lost: true, calls: 1 })
  assert.deepEqual(await check([all]), { lost: false, calls: 1 })
})

test('stays silent when the comparison cannot be made', async () => {
  for (const reply of [new Error('timeout'), undefined, { success: false, message: 'Unknown action' }, { ...shown(), unreadable: 1 }]) assert.equal((await check([reply])).lost, false)
  assert.deepEqual(await check([shown()], { isCurrent: () => false }), { lost: false, calls: 0 })
  assert.deepEqual(await check([superseded(9)]), { lost: false, calls: 3 })
})

test('asks again when the engine was still busy laying out the document', async () => {
  const busy = { success: false, code: 'EDITOR_RESULT_TIMEOUT' }
  assert.deepEqual(await check([busy, shown()]), { lost: true, calls: 2 })
  assert.deepEqual(await check([busy, all]), { lost: false, calls: 2 })
  assert.deepEqual(await check([busy]), { lost: false, calls: 3 })
})

test('says nothing when a deletion is accepted while the first read is timing out', async () => {
  let edited = false
  const replies = [{ success: false, code: 'EDITOR_RESULT_TIMEOUT' }, shown({ ins: '六十日', count: 8 })]
  const execute = async () => { const reply = replies.shift(); edited = true; return reply }
  assert.equal((await check([], { execute, isEdited: () => edited })).lost, false)
})

test('says nothing once the document was changed before or during the first complete read', async () => {
  assert.deepEqual(await check([shown()], { isEdited: () => true }), { lost: false, calls: 0 })
  let asked = 0
  assert.deepEqual(await check([shown()], { isEdited: () => asked++ > 0 }), { lost: false, calls: 1 })
})

// The component's own method, run outside Vue.
const vue = fs.readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const from = vue.indexOf('    checkRevisionsShown(bytes) {'), body = vue.slice(from, vue.indexOf('\n    },\n', from) + 6)
const host = async (over = {}, steps = () => {}) => {
  const timers = [], log = []
  const find = async (o) => { log.push(o); return over.lost === undefined ? { del: 3 } : over.lost }
  const method = new Function('findRevisionsNotShown', 'setTimeout', `return ({${body}}).checkRevisionsShown`)(find, (f) => timers.push(f))
  const vm = { docKind: 'writer', ready: true, file: { id: 1 }, executor: {}, _loadGen: 1, navigationContentKey: 0, revisionsNotShown: false, appendLog() {}, ...over.vm }
  method.call(vm, over.bytes || Uint8Array.from([0x50, 0x4b, 3, 4])); steps(vm)
  while (timers.length) await timers.shift()()
  return { vm, log }
}

test('the notice shows once per opening, only for docx, and never for a document that is gone', async () => {
  assert.equal((await host()).vm.revisionsNotShown, true)
  assert.equal((await host({ lost: null })).vm.revisionsNotShown, false)
  for (const over of [{ vm: { docKind: 'calc' } }, { vm: { docKind: 'impress' } }, { bytes: Uint8Array.from([0xd0, 0xcf]) }]) assert.equal((await host(over)).log.length, 0)
  assert.equal((await host({}, (vm) => { vm._loadGen++ })).vm.revisionsNotShown, false)
  assert.equal((await host({}, (vm) => { vm.file = { id: 2 } })).vm.revisionsNotShown, false)
})

test('an engine renewal of the same file neither repeats nor removes the notice', async () => {
  for (const before of [true, false]) {
    const { vm, log } = await host({ vm: { _engineRenewal: {}, revisionsNotShown: before } })
    assert.equal(vm.revisionsNotShown, before); assert.equal(log.length, 0)
  }
})

test('opening does not wait for the comparison', () => assert.match(vue, /\n {6}this\.checkRevisionsShown\?\.\(bytes\)\n {6}return true\n/))
