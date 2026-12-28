#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2022）：「新建 Word / Excel / PPT」用的随包模板
// （backend/src/main/resources/new-document/）在编辑器里打开、编辑、导出重开、转 PDF 后，
// 纸张必须是模板定的 A4 / Letter，演示文稿 16:9、首页有空的标题与副标题占位。
// 病灶：旧的空白 docx 没有页面尺寸，引擎按 Letter 落盘；表格 Letter；演示 4:3 且首页空白。
//
// Run:  npm run test:lowa-new-document-templates   (from frontend/)
//       NEW_DOC_TEMPLATE_DIR=<dir> 可指向另一套模板（如旧版输出做负对照）。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const dir = process.env.NEW_DOC_TEMPLATE_DIR || path.resolve(here, '../../../backend/src/main/resources/new-document')
const A4 = { w: 210, h: 297, pdf: [595, 842] }
const LETTER = { w: 215.9, h: 279.4, pdf: [612, 792] }
const cases = [
  { file: 'blank-a4.docx', paper: A4, kind: 'writer' },
  { file: 'blank-letter.docx', paper: LETTER, kind: 'writer' },
  { file: 'blank-a4.xlsx', paper: A4, kind: 'calc' },
  { file: 'blank-letter.xlsx', paper: LETTER, kind: 'calc' },
  { file: 'blank-16x9.pptx', kind: 'impress' },
]

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
const near = (a, b, tol = 0.6) => typeof a === 'number' && Math.abs(a - b) <= tol

// PDF 第一页 MediaBox（pt）。LO 导出的 PDF 对象流不压缩 /MediaBox 行。
function mediaBox(bytes) {
  const m = Buffer.from(bytes).toString('latin1').match(/\/MediaBox\s*\[\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)\s*\]/)
  return m ? [Math.round(Number(m[3]) - Number(m[1])), Math.round(Number(m[4]) - Number(m[2]))] : null
}

try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.equal(r && r.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const bytesOf = (action, p = {}) => page.evaluate(async (a2, p2) => {
    const r = await window.__loExecutor.executeCommand(a2, p2)
    const b = r && r.bytes ? new Uint8Array(r.bytes.buffer || r.bytes, r.bytes.byteOffset || 0, r.bytes.byteLength || r.bytes.length) : null
    return b ? Array.from(b) : null
  }, action, p)

  const pageOf = async () => (await ok('get_formatting', {})).page

  for (const c of cases) {
    const bytes = Array.from(fs.readFileSync(path.join(dir, c.file)))
    const res = await ok('load_document', { name: c.file, bytes, authorName: '测试用户' })
    check(c.file + ': 按预期类型打开', res.kind === c.kind, 'kind=' + res.kind)

    if (c.kind === 'impress') {
      const pg = await pageOf()
      check(c.file + ': 幻灯片 16:9（338.67×190.5 mm）', near(pg.width, 338.67, 0.5) && near(pg.height, 190.5, 0.5), JSON.stringify(pg))
      const slide = await ok('slide_get_page', { slideNumber: 1 })
      const kinds = (slide.shapes || []).map((s) => s.kind)
      // 版式 0 = 标题版式（AUTOLAYOUT_TITLE），恰好两个占位：标题 + 副标题。副标题的类型是
      // presentation.SubtitleShape，报 'placeholder'，不是普通文本框（dev-board#2150）。
      check(c.file + ': 首页是标题版式，有标题与副标题占位', slide.layout === 0 && kinds.length === 2 && kinds.includes('title') && kinds.includes('placeholder'),
        JSON.stringify({ layout: slide.layout, layoutName: slide.layoutName, kinds }))
      const wPt = slide.width, hPt = slide.height
      const inside = (slide.shapes || []).every((s) => s.left != null && s.top != null &&
        s.left >= 0 && s.top >= 0 && s.left + s.width <= wPt + 1 && s.top + s.height <= hPt + 1)
      check(c.file + ': 占位都在页面内', inside, JSON.stringify((slide.shapes || []).map((s) => [s.kind, s.left, s.top, s.width, s.height])))
      check(c.file + ': 占位内容为空', (slide.shapes || []).every((s) => !s.text), JSON.stringify((slide.shapes || []).map((s) => s.text)))
      await ok('slide_set_shape_text', { slideNumber: 1, shapeName: slide.shapes.find((s) => s.kind === 'title').name, text: '案件概况' })
      // dev-board#2150：标题+内容版式的正文占位（presentation.OutlinerShape）报 'placeholder'；按 shapeName
      // 改正文只改到正文，标题不动（AI 改幻灯片的定位不受分类影响）
      const added = await ok('slide_add_page', { layout: 1 })
      const body = (added.shapes || []).find((s) => s.kind === 'placeholder')
      check(c.file + ': 新增标题+内容页，正文占位报 placeholder', !!body && added.shapes.some((s) => s.kind === 'title') &&
        !added.shapes.some((s) => s.kind === 'text'), JSON.stringify(added.shapes))
      if (body) {
        await ok('slide_set_shape_text', { slideNumber: added.slideNumber, shapeName: body.shapeName, text: '争议焦点' })
        const p2 = await ok('slide_get_page', { slideNumber: added.slideNumber })
        check(c.file + ': 按 shapeName 写正文，落在正文占位、标题不变',
          (p2.shapes || []).some((s) => s.kind === 'placeholder' && s.text === '争议焦点') &&
          (p2.shapes || []).some((s) => s.kind === 'title' && !s.text), JSON.stringify((p2.shapes || []).map((s) => [s.kind, s.text])))
      }
      await ok('slide_delete_page', { slideNumber: added.slideNumber })
      // dev-board#2302: 「+新建幻灯片」 after the title slide (the toolbar sends position + layout 1) gets the
      // Title and Content layout on the original master (r17 preserves layout ownership):
      // title above the body, no overlap, title at the template's 44 pt.
      const fresh = await ok('slide_add_page', { position: 1, layout: 1 })
      const fp = await ok('slide_get_page', { slideNumber: fresh.slideNumber })
      const ft = (fp.shapes || []).find((s) => s.kind === 'title'), fb = (fp.shapes || []).find((s) => s.kind === 'placeholder')
      check(c.file + ': 新建幻灯片用「标题和内容」版式并保留母版，标题在正文上方、不重叠',
        fp.layout === 1 && fp.masterName === slide.masterName && !!ft && !!fb && ft.top + ft.height <= fb.top + 1,
        JSON.stringify({ layout: fp.layout, master: fp.masterName, title: ft && [ft.top, ft.height], body: fb && [fb.top, fb.height] }))
      check(c.file + ': 新建幻灯片的标题是模板字号（44 pt）', !!ft && ft.format && Math.round(ft.format.fontSize || ft.format.size || 0) === 44,
        JSON.stringify(ft && ft.format))
      await ok('undo', {})
      const gone = await exec('slide_get_page', { slideNumber: 2 })
      check(c.file + ': 撤销一步即撤掉这次新建', !!gone && gone.success !== true, JSON.stringify(gone).slice(0, 120))
      const out = await bytesOf('export_document', { name: c.file })
      await ok('load_document', { name: c.file, bytes: out, authorName: '测试用户' })
      const pg2 = await pageOf()
      const s2 = await ok('slide_get_page', { slideNumber: 1 })
      check(c.file + ': 编辑、导出重开后仍 16:9 且标题文字在', near(pg2.width, 338.67, 0.5) && near(pg2.height, 190.5, 0.5) &&
        (s2.shapes || []).some((s) => s.kind === 'title' && s.text === '案件概况'), JSON.stringify({ pg2, shapes: s2.shapes && s2.shapes.map((s) => [s.kind, s.text]) }))
      continue
    }

    const pg = await pageOf()
    check(c.file + ': 打开后纸张 ' + c.paper.w + '×' + c.paper.h + ' mm', near(pg.width, c.paper.w) && near(pg.height, c.paper.h) && !pg.landscape, JSON.stringify(pg))
    if (c.kind === 'writer') {
      const m = pg.margins || {}
      check(c.file + ': 页边距 2.54 cm', [m.top, m.bottom, m.left, m.right].every((v) => near(v, 25.4, 0.2)), JSON.stringify(m))
      await ok('insert_at_cursor', { text: '甲方应于十日内付款。' })
    } else {
      await ok('sheet_write_cells', { startCell: 'A1', rows: [['合同金额']] })
    }
    const out = await bytesOf('export_document', { name: c.file })
    await ok('load_document', { name: c.file, bytes: out, authorName: '测试用户' })
    const pg2 = await pageOf()
    check(c.file + ': 编辑、导出重开后纸张不变', near(pg2.width, c.paper.w) && near(pg2.height, c.paper.h), JSON.stringify(pg2))
    const pdf = await bytesOf('export_pdf', {})
    const box = pdf ? mediaBox(pdf) : null
    check(c.file + ': 转 PDF 页面 ' + c.paper.pdf.join('×') + ' pt', !!box && Math.abs(box[0] - c.paper.pdf[0]) <= 1 && Math.abs(box[1] - c.paper.pdf[1]) <= 1, JSON.stringify(box))
  }
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
