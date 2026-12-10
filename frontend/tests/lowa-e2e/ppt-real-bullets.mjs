// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1202-2110: AI "bullet points" on slides were typed "• " characters with
// real bullets switched off (a:buNone). Lines the model writes as "• x" / "- x"
// must become list paragraphs with a real bullet and a hanging indent.
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import AdmZip from 'adm-zip'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
preflight()
const server = await startServer({ patchServed: (url, bytes) => url.endsWith('/office_thread.js') && process.env.PPT_WORKER_SOURCE ? fs.readFileSync(process.env.PPT_WORKER_SOURCE) : bytes })
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = async (a, p = {}) => {
    const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
    console.log(a, JSON.stringify(r).slice(0, 600)); return r
  }
  assert.equal((await exec('load_document', { bytes: Array.from(fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx'))), name: 'bullets.pptx' })).success, true)
  const points = ['完成证据目录整理', '提交补充质证意见', '排期开庭时间待法院通知']
  const added = await exec('slide_add_page', { title: '本周进展', body: points.map(t => '• ' + t).join('\n') })
  assert.equal(added.success, true, JSON.stringify(added))
  const box = await exec('slide_add_text_box', { slideNumber: added.slideNumber, text: '- Alpha\n- Beta', left: 50, top: 420, width: 500, height: 60 })
  assert.equal(box.success, true, JSON.stringify(box))
  const box2 = await exec('slide_add_text_box', { slideNumber: added.slideNumber, text: 'Plain line one\nPlain line two', left: 50, top: 480, width: 500, height: 60 })
  assert.equal(box2.success, true)
  const details = await exec('slide_get_page', { slideNumber: added.slideNumber })
  const body = details.shapes.find(s => (s.text || '').includes(points[0]))
  assert.ok(body, 'body shape found')
  assert.equal(body.text, points.join('\n'), 'bullet glyphs are not part of the text')
  // set_shape_text on an existing shape
  const set = await exec('slide_set_shape_text', { slideNumber: added.slideNumber, shapeName: box2.shapeName, text: '• One\n• Two' })
  assert.equal(set.success, true, JSON.stringify(set))

  const exported = await page.evaluate(async () => { const r = await window.__loExecutor.executeCommand('export_document', { name: 'bullets.pptx' }); return { ...r, bytes: Array.from(r.bytes || []) } })
  assert.equal(exported.success, true)
  const out = process.env.PPT_EVIDENCE_DIR || '/tmp/ppt-real-bullets-evidence'; fs.mkdirSync(out, { recursive: true })
  fs.writeFileSync(path.join(out, 'bullets.pptx'), Buffer.from(exported.bytes))
  const zip = new AdmZip(Buffer.from(exported.bytes))
  const xml = zip.readAsText(`ppt/slides/slide${added.slideNumber}.xml`)
  fs.writeFileSync(path.join(out, 'slide.xml'), xml)
  const paras = [...xml.matchAll(/<a:p>([\s\S]*?)<\/a:p>/g)].map(m => m[1])
  const paraFor = text => paras.find(p => p.includes(`<a:t>${text}</a:t>`))
  for (const text of [...points, 'Alpha', 'Beta', 'One', 'Two']) {
    const p = paraFor(text)
    assert.ok(p, `paragraph for ${text}: ` + xml.slice(0, 400))
    assert.ok(!/<a:t>[•\-]\s*<\/a:t>/.test(p) && !/<a:t>[•\-] /.test(p), `${text}: no typed bullet glyph`)
    assert.ok(!p.includes('<a:buNone/>'), `${text}: bullets are not switched off: ${p.slice(0, 300)}`)
    assert.ok(/<a:buChar /.test(p), `${text}: real bullet character: ${p.slice(0, 300)}`)
    // dev-board#2151: the slide_add_page body is the layout's own placeholder, so its bullet size comes from the theme.
    if (!points.includes(text)) assert.ok(!/<a:buSzPct val="(\d{1,4}|[1-8]\d{4})"/.test(p), `${text}: bullet is not shrunk: ${p.slice(0, 300)}`)
    const indent = Number((p.match(/<a:pPr[^>]*\bindent="(-?\d+)"/) || [])[1] || 0)
    assert.ok(indent < 0, `${text}: hanging indent: ${p.slice(0, 300)}`)
  }
  for (const text of ['Plain line one']) assert.equal(paraFor(text), undefined, 'overwritten by set_shape_text')
  // Reopen: the text reads back without glyphs.
  assert.equal((await exec('load_document', { bytes: exported.bytes, name: 'bullets.pptx' })).success, true)
  const reopened = await exec('slide_get_page', { slideNumber: added.slideNumber })
  assert.ok(reopened.shapes.some(s => s.text === points.join('\n')), 'reopened body text')
  await exec('slide_goto', { slideNumber: added.slideNumber }); await page.screenshot({ path: path.join(out, 'editor.png') })
  console.log('PASS slide bullets are real list bullets (add_page body, add_text_box, set_shape_text), export + reopen')
} finally { await browser.close(); await new Promise(r => server.close(r)) }
