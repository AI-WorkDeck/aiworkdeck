#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 格式刷真实引擎回归（dev-board#2165）：工具栏走 ui_command format_painter_once/sticky/off，
// 真鼠标在画布上拖选/点击目标，结果一律读**导出后的文件**（docx w:rPr/w:jc、xlsx styles.xml），
// 不读屏幕。覆盖：
//   Word：单击刷一次后自动退出（第二次拖选不刷）、双击常驻刷多处、Esc 关、再点一次关、
//         段落格式一并刷、一次撤销只退一刷、导出重开格式还在且格式刷是关的；
//   Excel：单击一次、常驻、关闭，字体加粗/颜色/底色刷到目标格；
//   PPT：引擎刷不上 → 报不支持、状态恒为关（宿主按文档类型不显示按钮）；
//   光标：开着时编辑页换成刷子光标，关掉后恢复。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor, here } from './_boot.mjs'

const results = []
function check(name, ok, detail) { results.push({ name, ok: !!ok }); console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${detail === undefined ? '' : ' ' + JSON.stringify(detail)}`) }

async function gridXlsx() {
  const NS = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
  const REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="' + REL + '/officeDocument" Target="xl/workbook.xml"/></Relationships>')
  zip.file('xl/workbook.xml', '<workbook xmlns="' + NS + '" xmlns:r="' + REL + '"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>')
  zip.file('xl/_rels/workbook.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="' + REL + '/worksheet" Target="worksheets/sheet1.xml"/></Relationships>')
  let rows = ''
  for (let r = 1; r <= 30; r++) { rows += '<row r="' + r + '">'; for (const c of 'ABCDEFGHIJ') rows += '<c r="' + c + r + '" t="inlineStr"><is><t>' + c + r + '</t></is></c>'; rows += '</row>' }
  zip.file('xl/worksheets/sheet1.xml', '<worksheet xmlns="' + NS + '"><sheetData>' + rows + '</sheetData></worksheet>')
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}

// docx：第 index 段所有带文字 run 的格式与段落 jc。bold/color 要求每个 run 都一致
// （刷子只刷到半段不算过）；painted = 任一 run 带上了源格式（「没刷」的断言用它）。
async function docxPara(bytes, index) {
  const xml = await (await JSZip.loadAsync(Buffer.from(bytes))).file('word/document.xml').async('string')
  const paras = xml.match(/<w:p[ >][\s\S]*?<\/w:p>/g) || []
  const p = paras[index] || ''
  const runs = (p.match(/<w:r>[\s\S]*?<\/w:r>|<w:r [\s\S]*?<\/w:r>/g) || []).filter(r => /<w:t[ >]/.test(r))
  const fmt = runs.map(r => {
    const rPr = (r.match(/<w:rPr>[\s\S]*?<\/w:rPr>/) || [''])[0]
    return { bold: /<w:b\/>|<w:b w:val="(true|1)"\/>/.test(rPr), color: (rPr.match(/<w:color w:val="([0-9A-Fa-f]{6})"/) || [])[1] || null }
  })
  const colors = [...new Set(fmt.map(f => f.color))]
  return {
    text: [...p.matchAll(/<w:t(?: [^>]*)?>([^<]*)<\/w:t>/g)].map(m => m[1]).join(''),
    runs: fmt.length,
    bold: fmt.length > 0 && fmt.every(f => f.bold),
    color: colors.length === 1 ? colors[0] : null,
    painted: fmt.some(f => f.bold || f.color === 'FF0000'),
    jc: (p.match(/<w:jc w:val="(\w+)"/) || [])[1] || null,
  }
}

// xlsx：单元格 addr 的字体加粗/颜色与底色。
async function xlsxCell(bytes, addr) {
  const zip = await JSZip.loadAsync(Buffer.from(bytes))
  const sheet = await zip.file('xl/worksheets/sheet1.xml').async('string')
  const styles = await zip.file('xl/styles.xml').async('string')
  const c = sheet.match(new RegExp('<c r="' + addr + '"[^>]*>'))
  const s = c ? Number((c[0].match(/ s="(\d+)"/) || [0, 0])[1]) : 0
  const xfs = (styles.match(/<cellXfs[^>]*>([\s\S]*?)<\/cellXfs>/) || ['', ''])[1].match(/<xf [^>]*?(\/>|>[\s\S]*?<\/xf>)/g) || []
  const xf = xfs[s] || ''
  const fontId = Number((xf.match(/fontId="(\d+)"/) || [0, 0])[1]), fillId = Number((xf.match(/fillId="(\d+)"/) || [0, 0])[1])
  const fonts = (styles.match(/<fonts[^>]*>([\s\S]*?)<\/fonts>/) || ['', ''])[1].match(/<font>[\s\S]*?<\/font>|<font\/>/g) || []
  const fills = (styles.match(/<fills[^>]*>([\s\S]*?)<\/fills>/) || ['', ''])[1].match(/<fill>[\s\S]*?<\/fill>/g) || []
  const font = fonts[fontId] || '', fill = fills[fillId] || ''
  return {
    bold: /<b\/>|<b val="(true|1)"\/>/.test(font),
    color: ((font.match(/<color rgb="([0-9A-Fa-f]{8})"/) || [])[1] || '').slice(2) || null,
    fill: ((fill.match(/<fgColor rgb="([0-9A-Fa-f]{8})"/) || [])[1] || '').slice(2) || null,
  }
}

preflight()
const puppeteer = await loadPuppeteer()
const server = await startServer()
const browser = await launchBrowser(puppeteer)
const pause = ms => new Promise(r => setTimeout(r, ms))
const outDir = process.env.FORMAT_PAINTER_OUT || ''
try {
  const page = await openEditor(browser, { viewport: { width: 1280, height: 900 } })
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p = {}) => { const r = await exec(a, p); assert.ok(r && r.success !== false, a + ' failed: ' + JSON.stringify(r).slice(0, 300)); return r }
  const painter = async () => (await ok('get_ui_state')).formatPainter
  const brushCursor = () => page.evaluate(() => getComputedStyle(document.querySelector('#qtcanvas')).cursor.includes('url('))
  const exportBytes = async (name) => {
    const r = await page.evaluate(async (name) => { const r = await window.__loExecutor.executeCommand('export_document', { name }); return { success: r.success, bytes: Array.from(r.bytes || []) } }, name)
    assert.ok(r.success && r.bytes.length > 0, 'export ' + name)
    if (outDir) { fs.mkdirSync(outDir, { recursive: true }); fs.writeFileSync(path.join(outDir, name), Buffer.from(r.bytes)) }
    return r.bytes
  }
  const toScreen = (c) => page.evaluate(c => {
    const r = document.querySelector('#qtcanvas').getBoundingClientRect(), s = r.width / c.frameWidth
    return { x: r.left + c.x * s, y: r.top + Math.max(0, r.height - c.frameHeight * s) + (c.y + c.height / 2) * s }
  }, c)

  // ================= Word =================
  const texts = ['SOURCE paragraph with the look.', 'TARGET one plain words.', 'TARGET two plain words.', 'TARGET three plain words.', 'TARGET four plain words.', 'TARGET five plain words.', 'TARGET six plain words.', 'WARM-UP drag target.']
  await ok('goto', { type: 'start' })
  for (const t of texts) { await ok('insert_at_cursor', { text: t }); await ok('insert_paragraph') }
  await ok('select_paragraph', { index: 0 })
  await ok('format_selection', { bold: true, color: '#FF0000' })
  await ok('ui_command', { name: 'align_center' })
  const paraSpan = async (index) => {
    await ok('select_paragraph', { index }); await ok('collapse_selection', { to: 'start' })
    const a = (await ok('get_cursor_rect')).nativeCaret
    await ok('select_paragraph', { index }); await ok('collapse_selection', { to: 'end' })
    const b = (await ok('get_cursor_rect')).nativeCaret
    return [await toScreen(a), await toScreen(b)]
  }
  const spans = []
  for (let i = 1; i <= 6; i++) spans.push(await paraSpan(i))
  const sourceCaret = async () => { await ok('select_paragraph', { index: 0 }); await ok('collapse_selection', { to: 'start' }) }
  // 从文字左侧外 4px 拖到右侧外 4px：落点在字形里会让首字落在选区外（CI 字体与本机不同时见过）。
  const drag = async ([a, b]) => { await page.mouse.move(a.x - 4, a.y); await page.mouse.down(); await page.mouse.move(b.x + 4, b.y, { steps: 8 }); await page.mouse.up(); await pause(400) }
  // dev-board#2539: the same drag from right to left. The engine counts clicks itself (VCL: a press within 2 px of
  // the previous press and less than 500 ms later on the engine's clock is a double click). Pressing the same point
  // again about 0.6 s later, as the sticky section does on TARGET two, was read as a double click on Windows now and
  // then: Writer selected the word "TARGET" and the painter painted only that word.
  const dragBack = async ([a, b]) => { await page.mouse.move(b.x + 4, b.y); await page.mouse.down(); await page.mouse.move(a.x - 4, a.y, { steps: 8 }); await page.mouse.up(); await pause(400) }

  // dev-board#2196: Writer drops mouse moves while the engine is busy (a slow first-time job early in a
  // session), turning the first drag of a session into a click. Warm up with a plain drag-select first,
  // retried until it selects text, so the painter checks below measure the painter and not engine start-up.
  let warm = ''
  for (let k = 0; k < 5 && !warm; k++) {
    if (k) await pause(1000)
    await drag(await paraSpan(7))
    const s = await ok('get_selection'); warm = s.text || s.selectedText || ''
  }
  check('word: warm-up drag selects text', warm.includes('WARM-UP'), warm)
  await sourceCaret()
  check('word: painter off at start', (await painter()) === false)
  let r = await ok('ui_command', { name: 'format_painter_once' })
  check('word: single click arms the painter', r.formatPainter === true && (await painter()) === true)
  check('word: brush cursor while on', await brushCursor())
  await drag(spans[0])
  check('word: painter exits after one paint', (await painter()) === false)
  check('word: cursor back after one paint', !(await brushCursor()))
  await dragBack(spans[1])
  let bytes = await exportBytes('format-painter-once.docx')
  let p1 = await docxPara(bytes, 1), p2 = await docxPara(bytes, 2)
  check('word: target 1 got bold + red + centred (character and paragraph format)', p1.bold && p1.color === 'FF0000' && p1.jc === 'center', p1)
  check('word: second drag after a single click paints nothing', !p2.painted && p2.jc !== 'center', p2)

  // sticky: three targets, then Esc
  await sourceCaret()
  r = await ok('ui_command', { name: 'format_painter_sticky' })
  check('word: double click keeps the painter on', r.formatPainter === true)
  for (const i of [1, 2, 3]) await drag(spans[i])
  check('word: still on after three paints', (await painter()) === true)
  r = await ok('ui_command', { name: 'escape' })
  check('word: Esc turns the painter off', r.formatPainter === false && (await painter()) === false)
  check('word: cursor back after Esc', !(await brushCursor()))
  await drag(spans[4])
  bytes = await exportBytes('format-painter-sticky.docx')
  const painted = await Promise.all([2, 3, 4].map(i => docxPara(bytes, i)))
  check('word: sticky painted all three targets', painted.every(p => p.bold && p.color === 'FF0000' && p.jc === 'center'), painted)
  const p5 = await docxPara(bytes, 5)
  check('word: nothing painted after Esc', !p5.painted && p5.jc !== 'center', p5)

  // sticky ended by a second click (format_painter_off)
  await sourceCaret()
  await ok('ui_command', { name: 'format_painter_sticky' })
  r = await ok('ui_command', { name: 'format_painter_off' })
  check('word: second click turns the painter off', r.formatPainter === false && (await painter()) === false)
  await drag(spans[5])
  bytes = await exportBytes('format-painter-off.docx')
  const p6 = await docxPara(bytes, 6)
  check('word: nothing painted after the second click', !p6.painted && p6.jc !== 'center', p6)

  // one Undo = one paint
  await ok('undo')
  bytes = await exportBytes('format-painter-undo.docx')
  const u3 = await docxPara(bytes, 3), u4 = await docxPara(bytes, 4)
  check('word: one Undo reverts only the last paint', !u4.painted && u4.jc !== 'center' && u3.bold && u3.jc === 'center', { u3, u4 })

  // dev-board#2538: the guest's selection-rect read (get_cursor_rect selectionRects) moves Writer's view cursor. Sent
  // with no button down, it can still reach the engine after Writer has handled the next press (slow CI runners); then
  // the drag became a click: the painter painted only the paragraph format, a plain drag lost its selection. Here the
  // read is sent in the middle of a held drag, which is that late arrival made certain.
  const heldDrag = async ([a, b]) => {
    await page.mouse.move(a.x - 4, a.y); await page.mouse.down()
    await page.mouse.move((a.x + b.x) / 2, b.y, { steps: 4 })
    await exec('get_cursor_rect', { selectionRects: true })
    await page.mouse.move(b.x + 4, b.y, { steps: 4 }); await page.mouse.up(); await pause(400)
  }
  const held5 = await paraSpan(5), held6 = await paraSpan(6)
  await sourceCaret()
  await ok('ui_command', { name: 'format_painter_sticky' })
  await heldDrag(held5)
  await ok('ui_command', { name: 'format_painter_off' })
  await heldDrag(held6)
  const heldSel = await ok('get_selection')
  const h5 = await docxPara(await exportBytes('format-painter-held-read.docx'), 5)
  check('word: a selection read during a held drag does not stop the paint', h5.bold && h5.color === 'FF0000' && h5.jc === 'center', h5)
  check('word: a plain drag keeps its selection across a held read', (heldSel.text || heldSel.selectedText || '').includes('TARGET six plain words.'), heldSel.text || heldSel.selectedText)

  // reopen: formatting kept, painter off
  await ok('load_document', { name: 'format-painter-reopen.docx', bytes })
  await pause(800)
  const reopened = await exportBytes('format-painter-reopened.docx')
  const ro = await docxPara(reopened, 1)
  check('word: formatting survives reopen', ro.bold && ro.color === 'FF0000' && ro.jc === 'center', ro)
  check('word: painter is off after reopen', (await painter()) === false && !(await brushCursor()))

  // ================= Excel =================
  await ok('load_document', { name: 'format-painter.xlsx', bytes: await gridXlsx() })
  await pause(1500)
  await ok('sheet_format_cells', { range: 'A1', bold: true, color: '#FF0000', background: '#FFFF00' })
  const rect = await page.evaluate(() => { const r = document.querySelector('#qtcanvas').getBoundingClientRect(); return { x: r.left, y: r.top, w: r.width, h: r.height } })
  const cells = []
  for (const [fx, fy] of [[0.3, 0.3], [0.4, 0.42], [0.5, 0.54], [0.3, 0.66]]) {
    const pt = { x: rect.x + rect.w * fx, y: rect.y + rect.h * fy }
    await page.mouse.click(pt.x, pt.y); await pause(400)
    cells.push({ ...pt, addr: (await ok('get_ui_state')).calc.address })
  }
  check('excel: four distinct target cells', new Set(cells.map(c => c.addr)).size === 4 && !cells.some(c => c.addr === 'A1'), cells.map(c => c.addr))
  await ok('sheet_select_range', { range: 'A1' })
  r = await ok('ui_command', { name: 'format_painter_once' })
  check('excel: single click arms the painter', r.formatPainter === true)
  await page.mouse.click(cells[0].x, cells[0].y); await pause(400)
  check('excel: painter exits after one paint', (await painter()) === false)
  await page.mouse.click(cells[1].x, cells[1].y); await pause(400)
  await ok('sheet_select_range', { range: 'A1' })
  r = await ok('ui_command', { name: 'format_painter_sticky' })
  await page.mouse.click(cells[2].x, cells[2].y); await pause(400)
  await page.mouse.click(cells[3].x, cells[3].y); await pause(400)
  check('excel: sticky stays on', (await painter()) === true)
  r = await ok('ui_command', { name: 'escape' })
  check('excel: Esc turns the painter off', r.formatPainter === false && (await painter()) === false)
  bytes = await exportBytes('format-painter.xlsx')
  const [c0, c1, c2, c3] = await Promise.all(cells.map(c => xlsxCell(bytes, c.addr)))
  const looks = c => c.bold && c.color === 'FF0000' && c.fill === 'FFFF00'
  check('excel: single click painted bold + red + yellow fill', looks(c0), c0)
  check('excel: second click after a single click paints nothing', !c1.bold && c1.fill !== 'FFFF00', c1)
  check('excel: sticky painted both cells', looks(c2) && looks(c3), { c2, c3 })

  // ================= PPT =================
  await ok('load_document', { name: 'format-painter.pptx', bytes: Array.from(fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx'))) })
  await pause(1500)
  r = await exec('ui_command', { name: 'format_painter_once' })
  check('ppt: painter reports unsupported (the engine arms but never paints)', r && r.success === false && r.formatPainter === false, r)
  check('ppt: get_ui_state reports the painter off', (await ok('get_ui_state')).formatPainter === false)
  check('ppt: no brush cursor', !(await brushCursor()))
} finally {
  await browser.close(); server.close()
}
const failed = results.filter(r => !r.ok)
console.log(`\n${results.length - failed.length}/${results.length} passed`)
process.exit(failed.length ? 1 : 0)
