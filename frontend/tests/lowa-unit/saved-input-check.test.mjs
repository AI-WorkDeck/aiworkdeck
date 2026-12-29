// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #2657 block 2: the host reads the text typed last back from the exported bytes (savedInputCheck.js), exactly:
// true = held, false = positively not (or a required part missing), null = not comparable (never taken as saved).
// SAVED_INPUT_CHECK_SOURCE=<file> runs the same checks on another copy of savedInputCheck.js (negative control; it
// must sit next to a docxAppProps.js, e.g. in a checkout of the old commit).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { pathToFileURL } from 'node:url'
import { storedZip } from '../_lib/stored-zip.mjs'

const { exportHasLatestInput } = await import(process.env.SAVED_INPUT_CHECK_SOURCE
  ? pathToFileURL(process.env.SAVED_INPUT_CHECK_SOURCE).href : '../../src/utils/savedInputCheck.js')

const sp = (...paras) => '<p:sp><p:nvSpPr/><p:spPr/><p:txBody><a:bodyPr/>' +
  paras.map(p => '<a:p>' + [].concat(p).map(r => r === '\n' ? '<a:br/>' : '<a:r><a:t xml:space="preserve">' + r + '</a:t></a:r>').join('') + '</a:p>').join('') + '</p:txBody></p:sp>'
const fld = '<p:sp><p:txBody><a:p><a:fld type="slidenum"><a:t>‹#›</a:t></a:fld></a:p></p:txBody></p:sp>'
const slide = (...shapes) => storedZip({ 'ppt/slides/slide2.xml': '<p:sld><p:cSld><p:spTree><p:nvGrpSpPr/>' + shapes.join('') + '</p:spTree></p:cSld></p:sld>' })
const imp = (...texts) => ({ kind: 'impress', slide: 1, texts })

test('PPT: a deletion is caught (the old text is not the new one)', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('Hello')), imp('Hell')), false)
  assert.equal(await exportHasLatestInput(slide(sp('Hell')), imp('Hell')), true)
})

test('PPT: an inserted space is caught', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('Hello')), imp('Hel lo')), false)
})

test('PPT: text that is only in another box does not count', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('TitleBody')), imp('Title', 'Body')), false)
  assert.equal(await exportHasLatestInput(slide(sp('Body'), sp('Title')), imp('Title', 'Body')), true)
})

test('PPT: numbers are compared too (123 -> 124)', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('123')), imp('124')), false)
  assert.equal(await exportHasLatestInput(slide(sp('124')), imp('124')), true)
})

test('PPT: paragraphs, line breaks, entities, group shapes and a slide-number field read back as the model has them', async () => {
  const group = '<p:grpSp><p:nvGrpSpPr/>' + sp('in a group') + '</p:grpSp>'
  const file = slide(sp(['A', '\n', 'B'], 'C &amp; D'), group, fld, sp('x'))
  assert.equal(await exportHasLatestInput(file, imp('A\nB\nC & D', 'x', '2')), true)
  assert.equal(await exportHasLatestInput(file, imp('A\nB\nC & D', 'x')), true)
  assert.equal(await exportHasLatestInput(file, imp('A\nB\nC & D')), false, 'a text shape the model no longer has')
})

test('PPT: a deleted box (text cleared) is caught', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('Title'), sp('Body')), imp('Title')), false)
})

const sheet = (cells, extra = {}) => storedZip({ 'xl/worksheets/sheet1.xml': '<worksheet><sheetData><row r="3">' + cells + '</row></sheetData></worksheet>', ...extra })
const calc = (o) => ({ kind: 'calc', sheet: 0, cell: 'B3', ...o })

test('Excel: changing only a number is caught, also at 10 digits', async () => {
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>123</v></c>'), calc({ value: 124 })), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>1000000000</v></c>'), calc({ value: 1000000001 })), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>1000000001</v></c>'), calc({ value: 1000000001 })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>0.30000000000000004</v></c>'), calc({ value: 0.1 + 0.2 })), true)
})

test('Excel: clearing a cell is caught', async () => {
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>5</v></c>'), calc({ empty: true })), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" s="1"/>'), calc({ empty: true })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="A3"><v>5</v></c>'), calc({ empty: true })), true)
})

test('Excel: a formula change is caught', async () => {
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>A1+1</f><v>2</v></c>'), calc({ formula: '=A1+2', value: 3 })), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>3</v></c>'), calc({ formula: '=A1+2', value: 3 })), false, 'a plain value where a formula should be')
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>A1+2</f><v>3</v></c>'), calc({ formula: '=A1+2', value: 3 })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>SUM(A1,B1)</f><v>3</v></c>'), calc({ formula: '=SUM(A1;B1)', value: 3 })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>Sheet2!A1*2</f><v>4</v></c>'), calc({ formula: '=$Sheet2.A1*2', value: 4 })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="str"><f>A1&amp;"x"</f><v>ax</v></c>'), calc({ formula: '=A1&"x"', text: 'ax' })), true)
  // same result, different formula: cannot be told apart from a stale file by value: not comparable, never "saved"
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>1+1</f><v>2</v></c>'), calc({ formula: '=2*1', value: 2 })), null)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>5</v></c>'), calc({ value: 5 })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><f>A1</f><v>5</v></c>'), calc({ value: 5 })), false, 'a formula where a typed value should be')
})

test('Excel: text is compared exactly (spaces count)', async () => {
  const shared = (si) => ({ 'xl/sharedStrings.xml': '<sst>' + si + '</sst>' })
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>', shared('<si><t>ab</t></si>')), calc({ text: 'a b' })), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>', shared('<si><t>a b</t></si>')), calc({ text: 'a b' })), true)
})

test('Excel: _xHHHH_ escapes are decoded and phonetic runs are not part of the text', async () => {
  const shared = (si) => ({ 'xl/sharedStrings.xml': '<sst>' + si + '</sst>' })
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>', shared('<si><t>_x005F_x0041_</t></si>')), calc({ text: '_x0041_' })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>', shared('<si><t>a_x000A_b</t></si>')), calc({ text: 'a\nb' })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>',
    shared('<si><r><t>東京</t></r><rPh sb="0" eb="2"><t>トウキョウ</t></rPh><phoneticPr fontId="1"/></si>')), calc({ text: '東京' })), true)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="inlineStr"><is><t>x_x005F_y</t></is></c>'), calc({ text: 'x_y' })), true)
})

test('a missing part is a failure; unreadable bytes or an incomplete expectation are not comparable', async () => {
  assert.equal(await exportHasLatestInput(slide(sp('x')), { kind: 'impress', slide: 4, texts: ['x'] }), false)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3" t="s"><v>0</v></c>'), calc({ text: 'x' })), false, 'no sharedStrings part')
  assert.equal(await exportHasLatestInput(storedZip({ 'other.xml': '<x/>' }), calc({ value: 1 })), false, 'no sheet part')
  assert.equal(await exportHasLatestInput(new Uint8Array([1, 2, 3, 4]), calc({ value: 1 })), null)
  assert.equal(await exportHasLatestInput(sheet('<c r="B3"><v>1</v></c>'), { kind: 'calc', unknown: true }), null)
})

// #2657 (second block, failure 1): a binary .ppt/.xls/.doc has no zip parts. The worker marks an expectation it read from
// the model in the same command right after the store with every key drained (modelReadAfterStore); only that, on an
// OLE2 file, counts as saved. Undrained (no mark), pending, unknown or incomplete stay not comparable.
test('binary file: a drained export read from the model counts; anything less does not', async () => {
  const cfb = new Uint8Array(1024)
  cfb.set([0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1])
  const mark = (v) => Object.assign({ modelReadAfterStore: true }, v)
  assert.equal(await exportHasLatestInput(cfb, mark(imp('标题'))), true, '.ppt')
  assert.equal(await exportHasLatestInput(cfb, mark(calc({ formula: '=1+2', value: 3 }))), true, '.xls')
  assert.equal(await exportHasLatestInput(cfb, imp('标题')), null, 'no mark (keys not drained)')
  assert.equal(await exportHasLatestInput(cfb, mark({ kind: 'impress', pending: true })), null, 'pending')
  assert.equal(await exportHasLatestInput(cfb, mark({ kind: 'calc', unknown: true })), null, 'unknown')
  assert.equal(await exportHasLatestInput(cfb, mark({ kind: 'calc', sheet: 0 })), null, 'incomplete')
  assert.equal(await exportHasLatestInput(cfb.slice(0, 8), mark(imp('x'))), null, 'too short for a compound file')
  // a zip still has to hold it: the mark does not stand in for the read-back
  assert.equal(await exportHasLatestInput(slide(sp('旧')), mark(imp('新'))), false, 'zip with the mark is still read back')
})
