// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1887 on the real engine: a plain click on an evidence filelink opens
// it, ordinary links still need Cmd/Ctrl, double-click does not open, and an
// evidence drop with no selection moves the caret to the drop point first.
// Click points come from live caret geometry plus a y offset calibrated by real
// clicks: headless Chrome hits ~28px below the nativeCaret mapping, which is why
// fixed coordinates (link-preview.mjs) drift.
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
const pause = ms => new Promise(r => setTimeout(r, ms))
const wrap = k => 'https://checkba-internal.local/open?u=' + encodeURIComponent(`checkba://filelink?k=${k}&projectId=8`)
const EVIDENCE = wrap('EVID_E2E_A'), INSERTED = wrap('EVID_E2E_B')
const esc = s => s.replace(/&/g, '&amp;')
const P = ['Evidence anchor link text', 'External website link text', 'Ordinary paragraph one', 'Drop target paragraph text here']
try {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/_rels/document.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="ev" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="${esc(EVIDENCE)}" TargetMode="External"/><Relationship Id="web" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="https://example.com/reference" TargetMode="External"/></Relationships>`)
  zip.file('word/document.xml', `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body><w:p><w:hyperlink r:id="ev"><w:r><w:t>${P[0]}</w:t></w:r></w:hyperlink></w:p><w:p><w:hyperlink r:id="web"><w:r><w:t>${P[1]}</w:t></w:r></w:hyperlink></w:p><w:p><w:r><w:t>${P[2]}</w:t></w:r></w:p><w:p><w:r><w:t>${P[3]}</w:t></w:r></w:p></w:body></w:document>`)
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  assert.equal((await exec('load_document', { bytes: Array.from(await zip.generateAsync({ type: 'uint8array' })), name: 'evidence-1887.docx' })).success, true)
  await page.evaluate(() => {
    window.__msgs = []
    window.addEventListener('message', e => { if (['open-url', 'evidence-drop'].includes(e.data?.type)) window.__msgs.push(e.data) })
  })
  const msgs = () => page.evaluate(() => window.__msgs.slice())
  const paragraphs = async () => (await exec('get_document_text')).paragraphs.map(p => p.text)
  await pause(1000)
  // Client point dx px right of the caret; caretAt parks the caret at a paragraph start first.
  const caretPoint = async (dx) => {
    const c = (await exec('get_cursor_rect')).nativeCaret
    return page.evaluate((c, dx) => {
      const r = document.getElementById('qtcanvas').getBoundingClientRect(), s = r.width / c.frameWidth
      return { x: r.left + c.x * s + dx, y: r.top + Math.max(0, r.height - c.frameHeight * s) + (c.y + c.height / 2) * s }
    }, c, dx)
  }
  let dy = 0
  const pointIn = async (index, dx) => {
    await exec('select_paragraph', { index }); await exec('collapse_selection', { to: 'start' })
    const pt = await caretPoint(dx)
    pt.y += dy
    await exec('goto', { type: 'end' }) // the click itself must move the caret
    return pt
  }
  const waitMsg = async (n, pred, ms = 4000) => {
    const t0 = Date.now()
    while (Date.now() - t0 < ms) {
      const m = (await msgs()).slice(n).find(pred)
      if (m) return { m, ms: Date.now() - t0 }
      await pause(50)
    }
    return null
  }
  // Calibrate on the link-free paragraph 2: middle of the band real clicks land in.
  const probe = await pointIn(2, 40), hits = []
  for (let y = probe.y - 60; y <= probe.y + 60; y += 3) {
    await exec('goto', { type: 'end' }); await page.mouse.click(probe.x, y); await pause(200)
    if ((await exec('get_cursor_context')).paragraph === P[2]) hits.push(y)
  }
  assert.ok(hits.length, 'calibration clicks reached paragraph 2')
  dy = (hits[0] + hits.at(-1)) / 2 - probe.y
  console.log('calibrated y offset', dy.toFixed(1))
  await pause(600)
  const ev0 = await pointIn(0, 40), web = await pointIn(1, 40)

  // 1. Plain click on the evidence link → open-url with plainClick.
  let n = (await msgs()).length
  await page.mouse.click(ev0.x, ev0.y)
  const plain = await waitMsg(n, m => m.type === 'open-url')
  assert.ok(plain, 'plain click on evidence link relays open-url')
  assert.equal(plain.m.url, EVIDENCE); assert.equal(plain.m.meta.plainClick, true)
  console.log('PASS plain click on evidence link relays open-url', JSON.stringify({ afterMs: plain.ms, meta: plain.m.meta }))

  // 2. Plain click on an ordinary web link → nothing (still needs Cmd/Ctrl).
  await exec('goto', { type: 'end' }); n = (await msgs()).length
  await page.mouse.click(web.x, web.y); await pause(1200)
  assert.equal((await msgs()).length, n, 'plain click on a web link does not activate')
  assert.equal((await exec('get_cursor_context')).paragraph, P[1], 'plain click positioned the caret on the web link')
  console.log('PASS plain click on ordinary link only positions the caret')

  // 3. Ctrl-click on the evidence link → existing preview path, no plainClick.
  await exec('goto', { type: 'end' }); n = (await msgs()).length
  await page.keyboard.down('Control'); await page.mouse.click(ev0.x, ev0.y); await page.keyboard.up('Control')
  const ctrl = await waitMsg(n, m => m.type === 'open-url')
  assert.ok(ctrl); assert.equal(ctrl.m.meta.ctrlKey, true); assert.equal(ctrl.m.meta.plainClick, undefined)
  await pause(800)
  assert.equal((await msgs()).slice(n).filter(m => m.type === 'open-url').length, 1, 'Ctrl-click sends exactly one open-url')
  console.log('PASS Ctrl-click keeps the preview path')

  // 4. Double-click on the evidence link (word selection) → does not open.
  await exec('goto', { type: 'end' }); n = (await msgs()).length
  await page.mouse.click(ev0.x, ev0.y, { count: 2 }); await pause(1200)
  assert.equal((await msgs()).slice(n).filter(m => m.type === 'open-url').length, 0, 'double-click does not open')
  console.log('PASS double-click on evidence link does not open')

  const drop = async (pt) => page.evaluate((pt) => {
    const dt = new DataTransfer()
    dt.setData('application/x-checkba-file', JSON.stringify({ id: 9, name: 'license.pdf' }))
    document.getElementById('qtcanvas').dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, clientX: pt.x, clientY: pt.y, dataTransfer: dt }))
  }, pt)

  // 5. Drop with no selection → caret moves to the drop point before the relay.
  const target = await pointIn(3, 60); n = (await msgs()).length
  await exec('goto', { type: 'start' }) // park away from paragraph 3 (the last one)
  await drop(target)
  const dropped = await waitMsg(n, m => m.type === 'evidence-drop')
  assert.ok(dropped, 'drop is relayed'); assert.match(dropped.m.payload, /license\.pdf/)
  const ctx = await exec('get_cursor_context')
  assert.equal(ctx.paragraph, P[3], 'caret moved to the dropped paragraph before relay')
  // What the host then does (createEvidenceLinkForSelection with insertText).
  const anchor = '【证据：license.pdf】'
  const ins = await exec('insert_link_with_bookmark', { text: anchor, bookmarkName: 'EVID_E2E_B', url: INSERTED })
  assert.equal(ins.success, true); assert.equal(ins.bookmarkName, 'EVID_E2E_B')
  const after = (await paragraphs())[3]
  const at = after.indexOf(anchor)
  assert.ok(at > 0 && at + anchor.length < after.length, 'anchor inserted inside the dropped paragraph: ' + after)
  assert.equal(after.replace(anchor, ''), P[3])
  assert.equal((await exec('get_bookmark_context', { name: 'EVID_E2E_B' })).text, anchor)
  console.log('PASS drop without selection: caret at drop point, anchor inserted there', JSON.stringify({ afterMs: dropped.ms, paragraph: after }))

  // 6. The new anchor opens with a plain click too.
  const anchorPt = await caretPoint(-15) // caret sits just after the inserted anchor
  anchorPt.y += dy
  await exec('goto', { type: 'end' }); n = (await msgs()).length
  await page.mouse.click(anchorPt.x, anchorPt.y)
  const reopened = await waitMsg(n, m => m.type === 'open-url')
  assert.ok(reopened); assert.equal(reopened.m.url, INSERTED); assert.equal(reopened.m.meta.plainClick, true)
  console.log('PASS plain click on the dropped anchor opens it')

  // 7. Drop onto an evidence link with no selection: the synthetic click must not open it.
  const onLink = await pointIn(0, 40); n = (await msgs()).length
  await drop(onLink)
  assert.ok(await waitMsg(n, m => m.type === 'evidence-drop')); await pause(1000)
  assert.equal((await msgs()).slice(n).filter(m => m.type === 'open-url').length, 0, 'synthetic drop click is not a plain click')
  console.log('PASS drop onto a link does not open it')

  // 8. Drop with a selection → selection untouched (anchor stays the selected text).
  await exec('select_paragraph', { index: 2 }); n = (await msgs()).length
  await drop(target)
  assert.ok(await waitMsg(n, m => m.type === 'evidence-drop'))
  assert.equal((await exec('get_selection_hyperlink')).text, P[2], 'selection preserved through the drop')
  console.log('PASS drop with selection keeps the selection')
} finally { await browser.close(); await new Promise(r => server.close(r)) }
