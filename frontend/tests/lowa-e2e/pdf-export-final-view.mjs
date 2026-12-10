#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#1967 内置引擎半边）：文件树「转 PDF」在没有 LibreOffice 时走
// 「用内置引擎导出 PDF」，必须和 soffice 路径一样按最终稿排版——未处理的修订不以
// 删除线/下划线/修订条出现在 PDF 里，导完把用户自己的修订显示方式原样还回去。
//
// 判据：夹具里有一大段被修订删除的文字（几十段）。显示修订时它占好几页；最终稿只剩
// 一行。PDF 页数（LibreOffice 输出的页对象不压缩，可直接数 /Type /Page）就是排版用的
// 视图的直接证据。还原病灶（export_pdf 不认 finalView）即转红。
//
// Run:  npm run test:lowa-pdf-final-view   (from frontend/)
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
const settle = (ms = 800) => new Promise((r) => setTimeout(r, ms))
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  await page.evaluate(() => {
    window.__relay = []
    window.addEventListener('message', (e) => { if (e.data && e.data.__lo === 'lo-relay') window.__relay.push(e.data.type) })
  })
  const modifiedCount = () => page.evaluate(() => window.__relay.filter((t) => t === 'modified').length)
  const exportPdf = (p) => page.evaluate(async (p2) => {
    const r = await window.__loExecutor.executeCommand('export_pdf', p2)
    const b = r && r.bytes ? new Uint8Array(r.bytes.buffer || r.bytes, r.bytes.byteOffset || 0, r.bytes.byteLength || r.bytes.length) : null
    let s = ''
    if (b) for (let i = 0; i < b.length; i += 65536) s += String.fromCharCode(...b.subarray(i, i + 65536))
    return { success: !!(r && r.success), pages: (s.match(/\/Type\s*\/Page(?![s\w])/g) || []).length, head: s.slice(0, 5), revisionsHidden: r && r.revisionsHidden, message: r && r.message }
  }, p)
  const view = async () => (await exec('set_revision_view', {}))

  // 夹具：不留痕写一大段，再开修订把它整段换成一句——旧文字全成了修订删除。
  await exec('set_track_changes', { on: false })
  const long = Array.from({ length: 160 }, (_, i) => '第' + (i + 1) + '段：甲方应于十日内付款，逾期按日万分之五支付违约金。').join('\n')
  await exec('insert_at_cursor', { text: long })
  await settle(1000)
  await exec('set_track_changes', { on: true })
  await exec('ui_command', { name: 'select_all' })
  await exec('replace_selection', { text: '最终稿只有这一句。' })
  await settle(1200)
  const revs = ((await exec('debug_revisions')).redlines || []).length
  check('夹具：文档里有未处理的修订', revs > 0, 'redlines=' + revs)
  const before = await view()
  check('夹具：当前是显示修订（all）视图', before && before.showChanges === true, JSON.stringify(before))

  const markup = await exportPdf({})
  check('防空断言：默认导出按用户当前视图，被删的长段占多页', markup.success && markup.head === '%PDF-' && markup.pages >= 3, JSON.stringify(markup))

  const textBefore = (await exec('get_document_text', {})).paragraphs.map((x) => x.text).join('\n')
  const modBefore = await modifiedCount()
  const fin = await exportPdf({ finalView: true })
  check('finalView 导出：按最终稿排版，只剩一页', fin.success && fin.head === '%PDF-' && fin.pages === 1, JSON.stringify(fin))
  check('finalView 导出：回报隐去的修订数', fin.revisionsHidden > 0, 'revisionsHidden=' + fin.revisionsHidden)
  const after = await view()
  check('导出后修订显示方式原样还回（仍显示修订）', after && after.showChanges === true && after.mode === before.mode, JSON.stringify(after))
  await settle(1200)
  const textAfter = (await exec('get_document_text', {})).paragraphs.map((x) => x.text).join('\n')
  check('导出不改文档内容', textAfter === textBefore, textAfter === textBefore ? '' : JSON.stringify({ before: [textBefore.length, textBefore.slice(0, 60)], after: [textAfter.length, textAfter.slice(0, 60)] }))
  check('导出不把文档标脏（不触发自动保存）', (await modifiedCount()) === modBefore, 'modified relays +' + ((await modifiedCount()) - modBefore))
  check('修订本身原样保留', ((await exec('debug_revisions')).redlines || []).length === revs)
  const docx = await page.evaluate(async () => { const r = await window.__loExecutor.executeCommand('export_document', { name: 'after-pdf.docx' }); return { success: !!(r && r.success), size: r && r.size, message: r && r.message } })
  check('导出 PDF 后照常存 DOCX（自动保存那条路不被切视图带坏）', docx.success && docx.size > 1000, JSON.stringify(docx))

  // 用户自己已在「最终稿」视图：照常导出，导完仍是最终稿。
  await exec('set_revision_view', { mode: 'final' })
  const fin2 = await exportPdf({ finalView: true })
  const after2 = await view()
  check('已在最终稿视图：导出一页，视图仍是最终稿', fin2.success && fin2.pages === 1 && after2.mode === 'final', JSON.stringify({ fin2, after2 }))
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? '\n' + failures + ' FAILED' : '\nall passed')
process.exit(failures ? 1 : 0)
