// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Codes Writer rewrites although nobody touched them (dev-board#3118): names of numbers it has a
// translation for, and index and contents entries. tests/lowa-e2e/docx-field-text.mjs has the engine's part.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { holdFieldText, releaseFieldText } from '../../src/utils/docxFieldText.js'
import { guardDocxExport, readDocxBaseline, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const esc = x => x.replaceAll('"', '&quot;')
const run = x => `<w:r>${x}</w:r>`
const mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
const code = x => run(`<w:instrText xml:space="preserve">${esc(x)}</w:instrText>`)
const field = (c, shown) => mark('begin') + code(c) + mark('separate') + run(`<w:t>${shown}</w:t>`) + mark('end')
const entry = c => mark('begin') + code(c) + mark('end')
const written = c => mark('begin') + code(c) + mark('separate') + run('') + mark('end') // as Writer writes one
const part = body => `<w:document xmlns:w="${W}"><w:body><w:p>${body}</w:p></w:body></w:document>`
const codes = xml => [...xml.matchAll(/<w:(?:instrText|delInstrText)[^>]*>([^<]*)</g)].map(m => m[1].replaceAll('&quot;', '"'))
const hold = body => holdFieldText(part(body), 'word/document.xml')
async function docx(body) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', part(body))
  return zip.generateAsync({ type: 'uint8array' })
}
const saved = async (opened, exported, baseline) => {
  const result = await guardDocxExport({ success: true, bytes: await docx(exported) }, { baseline: baseline === undefined ? await readDocxBaseline(await docx(opened)) : baseline, log() {} })
  assert.equal(result.success, true)
  return codes(await (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string'))
}

for (const [c, held] of [
  [' SEQ Figure \\* ARABIC ', ' SEQ Figure_awd \\* ARABIC '],
  [' SEQ Table \\* ARABIC \\s 1 ', ' SEQ Table_awd \\* ARABIC \\s 1 '],
  ['SEQ "Drawing"', 'SEQ "Drawing_awd"'], [' seq text ', ' seq text_awd '], [' SEQ Illustration', ' SEQ Illustration_awd'],
  [' TOC \\h \\z \\c "Figure" ', ' TOC \\h \\z \\c "Figure_awd" '], [' TOC \\a Table \\h ', ' TOC \\a Table_awd \\h '],
]) test(`a name Writer would translate is not one it knows while the file is open: ${c.trim()}`, () => {
  const xml = part(field(c, '1')), opened = holdFieldText(xml, 'word/document.xml')
  assert.deepEqual(codes(opened), [held])
  assert.equal(releaseFieldText(opened), xml)
})

test('in a simple field and in a code split over runs the name is found too', () => {
  const simple = part(`<w:fldSimple w:instr=" SEQ Figure \\* ARABIC ">${run('<w:t>1</w:t>')}</w:fldSimple>`), opened = holdFieldText(simple, 'word/document.xml')
  assert.match(opened, /w:instr=" SEQ Figure_awd \\\* ARABIC "/)
  assert.equal(releaseFieldText(opened), simple)
  const split = x => mark('begin') + x.map(code).join('') + mark('separate') + run('<w:t>1</w:t>') + mark('end')
  assert.deepEqual(codes(hold(split([' SEQ ', 'Fig', 'ure', ' \\* ARABIC ']))), [' SEQ ', 'Fig', 'ure_awd', ' \\* ARABIC '])
  assert.deepEqual(codes(hold(split([' SE', 'Q Table ']))), [' SE', 'Q Table_awd '])
})

test('other names stay as they are', () => {
  for (const c of [' SEQ 图 \\* ARABIC ', ' SEQ 图示 ', ' SEQ Equation ', ' SEQ Figures ', ' SEQ Figure_1 ', ' SEQ Figure-1 ', ' TOC \\o "1-3" \\t "Figure,1" ', ' TOC \\c "Tables" ', ' REF Figure ']) {
    assert.equal(hold(field(c, '1')), part(field(c, '1')), c)
  }
})

test('a save that would leave such a name behind is refused', async () => {
  const result = await guardDocxExport({ success: true, bytes: await docx(mark('begin') + code(' SEQ ') + code('Figure_awd ') + mark('separate') + mark('end')) }, { log() {} })
  assert.equal(result.success, false)
  assert.equal(result.code, INVALID_DOCX)
})

test('index entries stay live, so that updating an index still finds them', () => {
  for (const c of [' XE "条款" ', ' TC "目录项" \\l 2 ']) for (const make of [entry, written]) assert.equal(hold(make(c)), part(make(c)))
})

for (const [name, opened, exported] of [
  ['plain', ' XE "plain" ', ' XE "plain: " '],
  ['bold', ' XE "bold" \\b ', ' XE "bold: " '],
  ['a cross-reference', ' XE "see" \\t "See other" ', ' XE "see: " '],
  ['a page range', ' XE "a:b" \\r _Ref1 ', ' XE "a:b: " '],
  ['a colon of its own at the end', ' XE "own: " ', ' XE "own: : " '],
  ['no quotes', ' XE plain ', ' XE "plain: " '],
  ['escaped', ' XE "\\"甲\\"\\:乙" ', ' XE "\\"甲\\"\\:乙: " '],
  ['contents entry', ' TC "Entry" \\f t \\l 2 ', ' TC "Entry" \\l 3 '],
]) test(`an index or contents entry nobody touched is written as the file had it: ${name}`, async () => {
  assert.deepEqual(await saved(entry(opened), written(exported)), [opened])
})

test('entries with the same words keep their own switches, in their order', async () => {
  const two = [' XE "甲方" ', ' XE "甲方" \\b ']
  assert.deepEqual(await saved(two.map(entry).join(''), written(' XE "甲方: " ').repeat(2)), two)
})

test('entries with the same words are not guessed when one is gone; without the added colon', async () => {
  assert.deepEqual(await saved(entry(' XE "甲方" ') + entry(' XE "甲方" \\b '), written(' XE "甲方: " ')), [' XE "甲方" '])
  assert.deepEqual(await saved(entry(' XE "甲方" \\b ').repeat(2), written(' XE "甲方: " ')), [' XE "甲方" \\b '])
})

test('an entry the user wrote or changed is kept, without the added colon', async () => {
  assert.deepEqual(await saved(entry(' XE "旧" \\b '), written(' XE "新: " ')), [' XE "新" '])
  assert.deepEqual(await saved('', written(' XE "新: " '), null), [' XE "新" '])
})
