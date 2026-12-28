#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic documents; real AI edit primitives and saved OOXML, no model calls.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { preservationDocx } from './fixtures/preservation-docx.mjs'
import { assertFixtureMasterText as checkMasterText, presentationStories } from './fixtures/presentation-text-contract.mjs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const assertFixtureMasterText = (snapshot, save) => checkMasterText(snapshot, save, process.env.PRESERVATION_ENGINE || 'r16')
const out = process.env.PRESERVATION_OUTPUT || fs.mkdtempSync(path.join(os.tmpdir(), 'saved-text-'))
fs.mkdirSync(out, { recursive: true })
const reader = fileURLToPath(new URL('./fixtures/saved-text.py', import.meta.url))
const snapshot = file => JSON.parse(execFileSync('python3', [reader, file], { encoding: 'utf8', maxBuffer: 16 << 20 }))
const from = '目标三日', to = '目标五日'
const formats = new Set((process.env.PRESERVATION_FORMATS || 'word,sheet,slides').split(','))
const expected = (before, part, oldText = from, newText = to) => {
  const want = structuredClone(before.parts)
  const index = want[part].findIndex(t => t.includes(oldText))
  assert.ok(index >= 0, 'fixture contains the exact edit target')
  want[part][index] = want[part][index].replace(oldText, newText)
  return want
}
function unchangedRevisions(before, after) {
  assert.deepEqual(after.revisions.filter(r => r[2] === 'Original'), before.revisions,
    'existing revision author, date, text and story remain unchanged')
}

preflight()
const server = await startServer({ patchServed(url, bytes) {
  return url === '/office_thread.js' && process.env.PRESERVATION_WORKER
    ? fs.readFileSync(process.env.PRESERVATION_WORKER) : bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let passed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (action, args = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, args)
  const ok = async (a, p) => {
    const r = await exec(a, p)
    assert.ok(r && r.success !== false, `${a}: ${JSON.stringify(r).slice(0, 500)}`)
    return r
  }
  const load = file => ok('load_document', { name: path.basename(file), bytes: Array.from(fs.readFileSync(file)), authorName: 'Synthetic editor' })
  const save = async name => {
    const r = await ok('export_document', { name })
    const file = path.join(out, name)
    fs.writeFileSync(file, Buffer.from(Array.isArray(r.bytes) ? r.bytes : Object.values(r.bytes)))
    return file
  }

  for (const long of formats.has('word') ? [false, true] : []) {
    const name = long ? 'word-long' : 'word-stories'
    const original = path.join(out, `${name}-original.docx`)
    fs.writeFileSync(original, await preservationDocx(long))
    const before = snapshot(original)
    await load(original)
    await ok('set_revision_view', { mode: 'final' })
    const found = await ok('find_text_locations', { keyword: from, __agent: true })
    assert.equal(found.matches.length, 2)
    await ok('replace_at_position', { anchor: found.matches[0].anchorId, newText: to, __agent: true })
    const edited = await save(`${name}-edited.docx`)
    const after = snapshot(edited)
    assert.deepEqual(after.parts, expected(before, 'word/document.xml'), name + ': every story after save')
    unchangedRevisions(before, after)
    assert.deepEqual(after.revisions.filter(r => r[2] !== 'Original').map(r => [r[0], r[1], r[4]]).sort(),
      [['word/document.xml', 'del', '三'], ['word/document.xml', 'ins', '五']], 'only the requested character has new revisions')
    await load(edited)
    const reopened = snapshot(await save(`${name}-reopened.docx`))
    assert.deepEqual(reopened.parts, after.parts, name + ': save after reopen')
    unchangedRevisions(before, reopened)
    assert.deepEqual(reopened.revisions, after.revisions, name + ': revisions survive reopen')
    await load(original)
    const miss = await ok('find_replace', { findText: 'ABSENT_SYNTHETIC_TARGET', replaceText: 'must not appear', __agent: true })
    assert.equal(miss.replaced, 0)
    const missed = snapshot(await save(`${name}-miss.docx`))
    assert.deepEqual(missed.parts, before.parts, name + ': target missing')
    assert.deepEqual(missed.revisions, before.revisions, name + ': target missing leaves all revisions identical')
    console.log('PASS', name, 'saved edit, reopen, missing target; body/table/header/footer/notes/comments/revisions')
    passed++
  }

  if (formats.has('sheet')) {
    // Start from the existing synthetic workbook, then save the input document.
    await load(fileURLToPath(new URL('../../../backend/src/main/resources/new-document/blank-a4.xlsx', import.meta.url)))
    await ok('sheet_write_cells', { startCell: 'A1', rows: [[from, from, '=1+2'], ['重复短语', 'untouched']] })
    await ok('sheet_add_comment', { cell: 'B2', text: '保留批注' })
    await ok('sheet_manage_sheets', { op: 'add', name: '第二张' })
    await ok('sheet_write_cells', { sheet: '第二张', startCell: 'A1', rows: [[from, '末尾不变']] })
    const workbook = await save('sheet-original.xlsx')
    const sheetBefore = snapshot(workbook)
    await load(workbook)
    const cell = await ok('sheet_find_replace', { sheet: 'Sheet1', range: 'A1', find: from, replace: to, __agent: true })
    assert.equal(cell.replaced, 1, JSON.stringify(cell))
    const sheetWant = structuredClone(sheetBefore.parts)
    sheetWant['xl/worksheets/sheet1.xml'].A1[0] = to
    assert.deepEqual(snapshot(await save('sheet-edited.xlsx')).parts, sheetWant, 'all cells, formulas and comments after save')
    await load(workbook)
    await ok('sheet_find_replace', { find: 'ABSENT_SYNTHETIC_TARGET', replace: 'must not appear', __agent: true })
    assert.deepEqual(snapshot(await save('sheet-miss.xlsx')).parts, sheetBefore.parts, 'workbook missing target')
    console.log('PASS sheet saved edit and missing target')
    passed++
  }

  if (formats.has('slides')) {
    const originalDeck = path.join(out, 'slides-authored.pptx')
    execFileSync('python3', [fileURLToPath(new URL('./fixtures/preservation-pptx.py', import.meta.url)),
      fileURLToPath(new URL('../../../backend/src/main/resources/new-document/blank-16x9.pptx', import.meta.url)), originalDeck])
    assertFixtureMasterText(snapshot(originalDeck), 0)
    await load(originalDeck)
    const added = await ok('slide_add_text_box', { slideNumber: 1, text: from + '，重复短语', left: 40, top: 100, width: 400, height: 60 })
    await ok('slide_write_notes', { slideNumber: 1, text: '备注：' + from + '，保持不变' })
    await ok('slide_add_text_box', { slideNumber: 1, text: from + '，正文保持原样', left: 40, top: 200, width: 400, height: 60 })
    await ok('slide_add_table', { slideNumber: 1, rowsJson: [['表格', from], ['untouched', '中文']], left: 40, top: 300, width: 400, height: 120 })
    const deck = await save('slides-original.pptx')
    const pptBefore = snapshot(deck)
    assertFixtureMasterText(pptBefore, 1)
    // Plain reopen/save, with no AI edit: isolate the known import/export fault.
    await load(deck)
    const plain = snapshot(await save('slides-plain-save2.pptx'))
    assertFixtureMasterText(plain, 2)
    assert.deepEqual(presentationStories(plain), presentationStories(pptBefore), 'plain save retains all slide and notes text')
    await load(deck)
    const details = await ok('slide_get_page', { slideNumber: 1 })
    const shape = details.shapes.find(s => s.text === from + '，重复短语')
    assert.ok(shape, JSON.stringify(added))
    await ok('slide_replace_text', { slideNumber: 1, shapeName: shape.name || shape.shapeName,
      expectedText: shape.text, searchText: from, replaceText: to, __agent: true })
    const pptAfter = snapshot(await save('slides-edited.pptx'))
    assertFixtureMasterText(pptAfter, 2)
    assert.deepEqual(presentationStories(pptAfter), presentationStories({ parts: expected(pptBefore, 'ppt/slides/slide1.xml') }), 'all slide and notes text after save')
    await load(deck)
    const miss = await exec('slide_replace_text', { slideNumber: 1, shapeName: shape.name || shape.shapeName,
      expectedText: shape.text, searchText: 'ABSENT_SYNTHETIC_TARGET', replaceText: 'must not appear', __agent: true })
    assert.ok(miss.success === false || miss.replaced === 0, JSON.stringify(miss))
    const pptMiss = snapshot(await save('slides-miss.pptx'))
    assertFixtureMasterText(pptMiss, 2)
    assert.deepEqual(presentationStories(pptMiss), presentationStories(pptBefore), 'presentation missing target')
    console.log('PASS slides saved edit and missing target')
    passed++
  }
} finally {
  await browser.close()
  await new Promise(resolve => server.close(resolve))
  console.log(`Saved-text preservation: ${passed} cases passed; files: ${out}`)
}
