// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1984: an image inserted into a workbook (AI sheet_add_image, or the toolbar's
// Insert > Image via insert_image) lands at the chosen cell, is anchored to it, tells the host
// the document changed (autosave), and is still in the .xlsx after export and reopen.
// Run: LOWA_ENGINE_DIR=<engine dir> npm run test:lowa-sheet-image
import { readFileSync } from 'node:fs'
import assert from 'node:assert/strict'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { zipPart } from '../../../scripts/eval/office-xml.mjs'

const DEBUG = `debug_mod_posts() { return { success: true, posts: MOD_POSTS }; },`
const AUTOSAVE_POST = "if (modifiedNow) { editGen++; post('modified');"
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') {
    const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
    // MOD_POSTS must count the one post that drives autosave: the modify listener's real-edit branch. Each anchor
    // must occur exactly once, or a replace below silently does nothing. The post anchor ends after post('modified');
    // so bookkeeping added after it (dev-board#2775 noteEditAtCursor) does not move it.
    for (const a of ['function installModifyListener(model) {', AUTOSAVE_POST, 'const EXEC = {']) assert.equal(source.split(a).length - 1, 1, a)
    return Buffer.from(source
      .replace('function installModifyListener(model) {', 'let MOD_POSTS = 0;\nfunction installModifyListener(model) {')
      .replace(AUTOSAVE_POST, "if (modifiedNow) { editGen++; MOD_POSTS++; post('modified');")
      .replace('const EXEC = {', 'const EXEC = {\n' + DEBUG))
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_mod_posts","sheet_add_image"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
const anchors = buf => {
  const out = []
  for (let i = 1; ; i++) {
    const xml = zipPart(buf, `xl/drawings/drawing${i}.xml`)
    if (!xml) break
    for (const m of xml.matchAll(/<xdr:(oneCellAnchor|twoCellAnchor)([^>]*)>\s*<xdr:from><xdr:col>(\d+)<\/xdr:col>.*?<xdr:row>(\d+)<\/xdr:row>[\s\S]*?<\/xdr:\1>/g)) {
      if (/<xdr:pic>/.test(m[0])) out.push({ col: +m[3], row: +m[4], editAs: (/editAs="(\w+)"/.exec(m[2]) || [])[1] || m[1] })
    }
  }
  return out.sort((a, b) => a.col - b.col)
}
const media = buf => { let n = 0; for (let i = 1; i < 20; i++) if (zipPart(buf, `xl/media/image${i}.png`)) n++; return n }
try {
  const page = await openEditor(browser)
  const ex = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p).then(x => ({ ...x, bytes: x.bytes && typeof x.bytes !== 'number' ? Array.from(x.bytes) : x.bytes })), a, p)
  const exportXlsx = async () => { const out = await ex('export_document', { name: 'l.xlsx' }); assert.equal(out.success, true); return Buffer.from(Uint8Array.from(out.bytes, b => b & 255)) }
  const png = readFileSync(new URL('../../static/logo.png', import.meta.url)).toString('base64')
  await ex('load_document', { name: 'l.xlsx', bytes: Array.from(readFileSync(new URL('../../../scripts/eval/fixtures/case-ledger.xlsx', import.meta.url))) })
  assert.equal(media(await exportXlsx()), 0, 'fixture starts without images')

  // AI path: explicit sheet + cell
  const p0 = (await ex('debug_mod_posts')).posts
  const ai = await ex('sheet_add_image', { base64: png, sheet: '费用', cell: 'C3' })
  assert.equal(ai.success, true, JSON.stringify(ai))
  assert.equal(ai.sheet, '费用'); assert.equal(ai.cell, 'C3')
  await new Promise(r => setTimeout(r, 300))
  assert.ok((await ex('debug_mod_posts')).posts > p0, 'insert must tell the host the workbook changed (autosave)')

  // bad cell: refused with a code, nothing inserted
  const bad = await ex('sheet_add_image', { base64: png, sheet: '费用', cell: 'not-a-cell' })
  assert.equal(bad.success, false); assert.equal(bad.error, 'SHEET_INVALID_CELL')

  // toolbar path: Insert > Image places at the current cell of the active sheet
  await ex('sheet_select_range', { sheet: '台账', range: 'E6' })
  const ui = await ex('insert_image', { base64: png })
  assert.equal(ui.success, true, JSON.stringify(ui)); assert.equal(ui.cell, 'E6')

  const saved = await exportXlsx()
  assert.equal(media(saved) >= 1, true, 'xl/media has the picture')
  const want = [{ col: 2, row: 2 }, { col: 4, row: 5 }]
  const got = anchors(saved)
  assert.deepEqual(got.map(a => ({ col: a.col, row: a.row })), want, JSON.stringify(got))
  for (const a of got) assert.notEqual(a.editAs, 'absolute', 'picture is anchored to its cell: ' + JSON.stringify(a))

  // reopen the saved file and save again: both pictures survive at the same cells
  await ex('load_document', { name: 'l.xlsx', bytes: Array.from(saved) })
  const again = await exportXlsx()
  assert.deepEqual(anchors(again).map(a => ({ col: a.col, row: a.row })), want)
  console.log('PASS sheet image: AI + toolbar inserts anchored at C3/E6, modified posted, kept after reopen', JSON.stringify(got))
} finally { await browser.close(); server.close() }
