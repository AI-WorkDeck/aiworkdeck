#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Formulas written in Word that nobody edited are saved letter for letter (dev-board#3197). Made-up price formulas, in
// a line, on a line of their own, in a table, in tracked changes, in a footnote and in a header, go through the host's
// own relay into the real engine; then text is typed around them, one is deleted, copied, edited, undone and redone.
//   node tests/lowa-e2e/docx-formulas.mjs
//   DOCX_SHAPE=off node tests/lowa-e2e/docx-formulas.mjs   without the numbers: the formulas must NOT stay the same
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { parts } from './fixtures/untouched-text-docx.mjs'

const off = process.env.DOCX_SHAPE === 'off', keep = process.env.LOWA_E2E_OUT
const MATH = 'xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math"'
const { r, p, tracked, table, cite, docx } = parts
const t = (words, look = '') => `<m:r>${look}<m:t xml:space="preserve">${words}</m:t></m:r>`
const over = (a, b, look = '') => `<m:f>${look}<m:num>${t(a)}</m:num><m:den>${t(b)}</m:den></m:f>`
const PRICES = ['总价=单价×数量', '=P×Q', '调整后价格=P×(1+CPI)', 'Adjusted Price = Base Price to Closing', 'Fee = sum of A over B', 'Rate = max(A,B)', 'x∈[0,1)', 'X=A in USD',
  'Price=A or B', '比例=50%', 'A≥B and C≤D', 'Interest from 2027 to 2028', 'size of claim = N', 'Payment=（本金+利息）×1.3', 'P#Q', '违约金＝未付款×0.05%', 'A times B', '[0;100[', '"甲方"+"乙方"'].map(w => t(w))
  .concat(t('调整额=') + over('A−B', 'C'), t('=') + over('注册资本', '总股本'), over('P=', '2'))
const within = ([open, close = ''], inner) => `<m:d><m:dPr><m:begChr m:val="${open.trim()}"/><m:endChr m:val="${close}"/></m:dPr><m:e>${inner}</m:e></m:d>`   // brackets that need not be a pair
const BOLD = '<m:rPr><m:sty m:val="b"/></m:rPr><w:rPr><w:rFonts w:ascii="Cambria Math" w:hAnsi="Cambria Math"/><w:color w:val="C00000"/></w:rPr>'
const FONT = '<w:rPr><w:rFonts w:ascii="Cambria Math" w:hAnsi="Cambria Math"/></w:rPr>'
const math = inner => `<m:oMath ${MATH}>${inner}</m:oMath>`
const own = (...inner) => `<m:oMathPara ${MATH}>${inner.map(i => `<m:oMath>${i}</m:oMath>`).join('')}</m:oMathPara>`
const FIRST = PRICES.length + 1   // the paragraph after the formulas in a line
const source = await docx(
  PRICES.map((f, i) => p(r(`第${i + 1}式`) + math(f) + r('。'))).join('')
  + p(r('正文')) + PRICES.map(f => p(own(f))).join('')
  + p(own(t('sum=x'), t('MAJ=y')))
  + p(r('红色') + math(t('=sum of A', BOLD) + over('A', 'to', `<m:fPr><m:ctrlPr>${FONT}</m:ctrlPr></m:fPr>`)))
  + p(r('下标') + math(`<m:sSub><m:e>${t('P')}</m:e><m:sub>${t('|abs|')}</m:sub></m:sSub>`))
  + p(r('重复声明') + math(within('[[', t('0;') + t('+', '<m:rPr><m:lit /><m:nor /></m:rPr>') + t('∞', FONT.replace('<w:rPr>', '<w:rPr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">')))))
  + p(['[[', '[)', '][', '(', ' )', '{', '||'].map(b => r('括号') + math(within(b, t('0;+∞') + within('[(', t('=1'))))).join(''))
  + p(r('增') + tracked('ins', math(t('=P in RMB'))) + r('删') + tracked('del', math(t('=Q in USD'))) + r('。'))
  + p(r('格') + math(t('=A') + over('B', 'C', `<m:fPr><m:ctrlPr><w:rPr>${tracked('ins', '').replace('></w:ins>', '/>')}</w:rPr></m:ctrlPr></m:fPr>`)))
  + table([[p(r('甲') + math(t('=单价 times 数量'))), p(r('乙'))]]) + p(r('注') + cite(5)) + p(r('完')) + '<w:sectPr><w:headerReference w:type="default" r:id="header1"/></w:sectPr>',
  { footnotes: { 5: p(r('注') + math(t('=sum from 1 to N'))) }, headers: { header1: p(r('页眉') + math(t('=A over B'))) } })

/** Every formula of a file, as { name of the part: [what is written in it] }. */
async function formulas(bytes) {
  const zip = await JSZip.loadAsync(bytes), said = {}
  for (const name of Object.keys(zip.files).filter(n => /^word\/[^/]+\.xml$/.test(n)).sort()) {
    const xml = await zip.file(name).async('string')
    assert.doesNotMatch(xml, /[\u206a-\u206d]/, name + ': none of our characters in the file')
    // Who inserted the sign of a fraction is not put back
    const found = [...xml.matchAll(/<m:oMath(?:\s[^>]*)?>([^]*?)<\/m:oMath>/g)].map(m => m[1].replace(/<w:ins\s[^>]*\/>/g, ''))
    if (found.length) said[name.replace(/\d*\.xml|word\//g, '')] = found
  }
  return said
}

// What the tests need beyond the commands of the app: the engine's own copy and paste, and a formula edited in place
const ONLY_HERE = `
  test_copy() { globalThis.__copied = ctrl.getTransferable(); return { success: !!globalThis.__copied }; },
  test_paste() { ctrl.insertTransferable(globalThis.__copied); return { success: true }; },
  test_formulas() { const all = xModel.getEmbeddedObjects(); return { success: true, all: all.getElementNames().map(n => all.getByName(n).getEmbeddedObject().getPropertyValue('Formula')) }; },
  test_edit_formula(q) { const all = xModel.getEmbeddedObjects(); for (const n of all.getElementNames()) { const o = all.getByName(n).getEmbeddedObject(), f = o.getPropertyValue('Formula'); if (f.includes(q.from)) { o.setPropertyValue('Formula', f.replace(q.from, q.to)); o.setModified(true); return { success: true, was: f }; } } return { success: false }; },
`
const NAMES = [...ONLY_HERE.matchAll(/^  (test_\w+)/gm)].map(m => `"${m[1]}"`).join()
/** Known to the engine's thread, and to the page that passes commands on to it. */
function patchServed(url, body) {
  if (url === '/office_thread.js') return Buffer.from(String(body).replace('const EXEC = {', () => 'const EXEC = {' + ONLY_HERE))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(String(body).replace(/(['"])get_hyperlink_at_cursor\1/, all => all + ',' + NAMES))
  return body
}
preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
const failures = []
let count = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      for (const k of ['bytes', 'baselineBytes']) if (result[k]) result[k] = btoa(Array.from(new Uint8Array(result[k]), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    for (const k of ['bytes', 'baselineBytes']) if (answer[k]) answer[k] = new Uint8Array(Buffer.from(answer[k], 'base64'))
    return answer
  }
  let receive
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params = {}) => {
    const result = await (off ? inPage(action, params) : relay.executeCommand(action, params))
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  const load = async (bytes = source) => {
    const loaded = await run('load_document', { name: 'a.docx', bytes, baseline: true })
    await run('set_track_changes', { on: false })
    return loaded
  }
  const save = async () => (await run('export_document', { name: 'a.docx' })).bytes
  const at = async (index, to) => { await run('select_paragraph', { index }); if (to) await run('collapse_selection', { to }) }
  const given = await formulas(source)
  const without = i => ({ ...given, document: given.document.filter((_, k) => k !== i) })
  const step = async (name, work) => {
    count++
    const began = Date.now()
    let problem = '', bytes
    const same = async (want, what) => { bytes = await save(); assert.deepEqual(await formulas(bytes), want, what) }
    try { await work(same) } catch (error) { problem = error.message }
    if (keep && bytes) fs.writeFileSync(path.join(keep, `${off ? 'off-' : ''}${count}.docx`), bytes)
    const right = off ? !!problem : !problem
    console.log(right ? 'PASS' : 'FAIL', name, `${Date.now() - began} ms`, off ? problem.split('\n')[0].slice(0, 150) : '')
    if (!right) failures.push(name + ': ' + (problem.slice(0, 5000) || 'nothing was lost without the numbers: this proves nothing'))
  }

  await step('opened and saved', async same => {
    const { baselineBytes } = await load()
    assert.deepEqual(await formulas(baselineBytes), given, 'the file as the save check gets it')
    await same(given, 'saved'); await same(given, 'saved again')
  })
  await step('typed in front of, behind and between formulas', async same => {
    await load()
    for (const [index, to] of [[0, 'start'], [1, 'end'], [FIRST, 'start'], [FIRST + 1, 'end']]) { await at(index, to); await run('insert_at_cursor', { text: 'ZQX改动处' }) }
    await same(given, 'saved'); await same(given, 'saved again')
    const saved = await save()
    await load(saved)
    await same(given, 'opened again and saved')
  })
  await step('typed with changes tracked, then all accepted', async same => {
    await load()
    await run('set_track_changes', { on: true })
    await at(2, 'end'); await run('insert_at_cursor', { text: 'ZQX' })
    await same(given, 'saved')
    await run('set_track_changes', { on: false })
    await run('resolve_all_revisions', { action: 'accept' })
    await same(given, 'accepted')   // the engine forgets on opening that '=Q in USD' was marked as deleted, so it stays
  })
  await step('one deleted, undone, redone', async same => {
    await load()
    await at(3); await run('delete_selection')
    await same(without(3), 'deleted')
    await run('undo'); await same(given, 'undone')
    await run('redo'); await same(without(3), 'redone')
  })
  await step('one copied, undone, redone', async same => {
    await load()
    await at(17); await run('test_copy')
    await at(PRICES.length, 'end'); await run('test_paste')
    const twice = { ...given, document: given.document.toSpliced(PRICES.length, 0, given.document[17]) }
    await same(twice, 'copied')
    await run('undo'); await same(given, 'undone')
    await run('redo'); await same(twice, 'redone')
  })
  if (!off) await step('one edited: the edit is saved, the others stay', async () => {
    await load()
    await run('test_edit_formula', { from: 'CPI', to: 'PPI' })
    const saved = await run('export_document', { name: 'a.docx' }), after = await formulas(saved.bytes)
    assert.equal(saved.formulasLost, undefined, 'this one opened whole')
    const i = after.document.findIndex(f => f.includes('PPI'))   // it is there twice, in a line and on its own
    assert.equal([...(after.document[i] || '').matchAll(/<m:t(?:\s[^>]*)?>([^<]*)/g)].map(m => m[1]).join(''), '调整后价格=P×(1+PPI)')
    assert.match(given.document[i], /CPI/)
    assert.deepEqual({ ...after, document: after.document.toSpliced(i, 1) }, without(i))
    await run('test_edit_formula', { from: 'over', to: 'plus' })
    const { formulasLost } = await run('export_document', { name: 'a.docx' })
    assert.equal(formulasLost, true, 'words were dropped from this one when it was opened')
  })
} finally { await browser.close(); server.close() }
console.log(`${count - failures.length} of ${count} passed`)
if (failures.length) { console.error('\n' + failures.join('\n\n')); process.exit(1) }
