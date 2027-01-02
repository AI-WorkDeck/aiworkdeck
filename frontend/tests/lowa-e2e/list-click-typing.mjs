#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Click a file in the list, then type without clicking the page (dev-board#3089): the built workbench, Word files in
// real engines, the search plugin from this repository, a made-up backend. The text must land in the file now on screen, the other stays as it was.
//
// Real mouse input only (page.mouse / ElementHandle.click). element.click() runs every listener in one go, so
// "$nextTick gives the editor the keyboard" lands AFTER the list's own click handler; with a real mouse it lands
// before, the list takes the keyboard back and the text is lost. A test with element.click() passes on that bug.
//
// The browser build puts the editor in an <iframe>; the desktop app puts it in a <webview>, a page of its own that
// cannot take the keyboard from the workbench. An iframe can, a moment after the switch, and that hides the bug.
// So the editor frames here follow the webview rule: see webviewFocusRule.
//
// Build:  npm run build:h5 && npm run build:zetaoffice, engine in dist/zetaoffice/lowa (or LOWA_ENGINE_DIR)
// Run:    node tests/lowa-e2e/list-click-typing.mjs   (from frontend/)
// Env:    LOWA_DIST_DIR, LOWA_ENGINE_DIR, PUPPETEER_EXECUTABLE_PATH as in _boot.mjs; H5_DIST_DIR; LIST_CLICK_ROUNDS (6);
//         LIST_CLICK_OUT folder for pictures of failed rounds
import assert from 'node:assert/strict'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import JSZip from 'jszip'
import { here, distDir, engineDir, preflight, loadPuppeteer, findSafeFile, launchBrowser, BOOT_LIMIT_MS } from './_boot.mjs'

const searchPlugin = path.resolve(here, '../../../official-plugins/search')
const h5 = process.env.H5_DIST_DIR || path.resolve(here, '../../dist/build/h5')
const ROUNDS = Number(process.env.LIST_CLICK_ROUNDS || 6)
const ONLY_RETRY = process.env.LIST_CLICK_ONLY === 'retry' // only the retry link of a sheet
const OUT = process.env.LIST_CLICK_OUT || ''
if (OUT) fs.mkdirSync(OUT, { recursive: true })
preflight([['dist/build/h5 (npm run build:h5)', path.join(h5, 'index.html')]])
const sleep = (ms) => new Promise((done) => setTimeout(done, ms))

// ---------- two made-up Word files, a folder with a third, a note ----------
async function docx(title) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  const body = [title, ...Array.from({ length: 12 }, (_, i) => `${title} paragraph ${i + 1}, made up for this test.`)]
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${body.map((t) => `<w:p><w:r><w:t>${t}</w:t></w:r></w:p>`).join('')}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>`)
  return zip.generateAsync({ type: 'nodebuffer' })
}
const FOLDER = { id: 5, name: 'Folder', isFolder: true, parentId: null }
const file = (id, name, parentId = null) => ({ id, name, parentId, isFolder: false, fileType: name.split('.').pop() })
const FILES = [FOLDER, file(11, 'first.docx'), file(12, 'second.docx'), file(13, 'inside.docx', 5), file(14, 'note.txt'),
  file(21, 'new-1.docx'), file(22, 'new-2.docx'), file(23, 'new-3.docx'), file(24, 'new-4.docx'), file(31, 'page.pdf'),
  file(41, 'sheet.xlsx'), file(42, 'slides.pptx'), file(43, 'retry.xlsx')]
const PDF = '%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 300]>>endobj\ntrailer<</Root 1 0 R>>\n'
const BYTES = { 11: await docx('First'), 12: await docx('Second'), 13: await docx('Inside'), 14: Buffer.from('A made-up note.\n'), 31: Buffer.from(PDF),
  41: fs.readFileSync(path.join(here, 'fixtures/office-review-2758/cell-note.xlsx')), 42: fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx')) }
BYTES[43] = BYTES[41]
for (const id of [21, 22, 23, 24]) BYTES[id] = await docx('New ' + (id - 20))
for (const f of FILES) Object.assign(f, { projectId: 42, fileSize: BYTES[f.id]?.length || 0, updatedAt: '2026-12-20T09:00:00' })
const uploads = {}, SENT = {} // how often a file was saved, and the last request

// ---------- one server: workbench, editor page, engine, made-up backend ----------
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.wasm': 'application/wasm', '.woff2': 'font/woff2' }
const encodings = fs.existsSync(path.join(engineDir, '.encodings.json')) ? JSON.parse(fs.readFileSync(path.join(engineDir, '.encodings.json'), 'utf8')) : {}
const PROJECT = { id: 42, name: 'Made-up matter', userId: 7, myRole: 'OWNER', projectType: 'BLANK', createdAt: '2026-10-27T12:00:00', localRoot: '/made-up' }
function api(req, res, url) {
  const p = url.pathname
  const send = (body, type = 'application/json') => { res.writeHead(200, { 'Content-Type': type, 'Cross-Origin-Resource-Policy': 'same-origin' }); res.end(type === 'application/json' ? JSON.stringify(body) : body) }
  const one = p.match(/^\/api\/files\/(\d+)\/(download|upload|text)$/)
  if (one?.[2] === 'download') return send(BYTES[one[1]], 'application/octet-stream')
  if (one?.[2] === 'upload') {
    const parts = []
    req.on('data', (b) => parts.push(b))
    req.on('end', () => { uploads[one[1]] = (uploads[one[1]] || 0) + 1; SENT[one[1]] = Buffer.concat(parts); send({ code: 0, data: {} }) })
    return
  }
  req.resume()
  if (p.startsWith('/api/plugin-web/search/')) { // the plugin frame has an opaque origin: same headers as PluginWebController
    const fp = findSafeFile(path.join(searchPlugin, 'web'), p.slice('/api/plugin-web/search/'.length))
    if (!fp) return res.writeHead(404).end()
    res.writeHead(200, { 'Content-Type': MIME[path.extname(fp)] || 'application/octet-stream', 'Cross-Origin-Resource-Policy': 'cross-origin', 'Cross-Origin-Embedder-Policy': 'require-corp', 'Access-Control-Allow-Origin': '*' })
    return res.end(fs.readFileSync(fp))
  }
  const detail = p.match(/^\/api\/projects\/42\/files\/(\d+)$/)
  if (detail) return send(FILES.find((f) => String(f.id) === detail[1]))
  if (one) return send({ code: 0, data: { text: String(BYTES[one[1]]) } })
  if (p === '/api/projects/42/files') return send(url.searchParams.get('tree') === 'true' ? FILES : FILES.filter((f) => String(f.parentId ?? '') === (url.searchParams.get('parentId') || '')))
  if (p === '/api/projects/42') return send(PROJECT)
  if (p === '/api/projects/42/search') return send({ totalMatches: 0, totalFiles: 2, results: FILES.filter((f) => f.id === 11 || f.id === 12).map((f) => ({ fileId: f.id, fileName: f.name, fileType: f.fileType, filePath: f.name, matchCount: 0, matches: [], tags: [] })) })
  if (p === '/api/projects/my') return send([PROJECT])
  if (p === '/api/desktop/startup-health') return res.writeHead(404).end() // no fast local content path
  if (p === '/api/auth/me') return send({ code: 0, data: { id: 7, username: 'synthetic', role: 'USER' } }) // without it every file is read-only
  if (p === '/api/plugins/list') return send([{ ...JSON.parse(fs.readFileSync(path.join(searchPlugin, 'manifest.json'), 'utf8')), enabled: true }])
  if (p === '/api/plugins/market/list' || p === '/api/plugins/bundled') return send({ plugins: [], accountConnected: false })
  if (p.includes('/license/status')) return send({ mode: 'none', accountConnected: false })
  if (p === '/api/account/status') return send({ connected: false })
  if (p.includes('/version/status') || p.includes('/telemetry/settings')) return send({ enabled: false })
  if (p.includes('/profile') || p.includes('/admin/config')) return send({})
  return send([])
}
let base = ''
const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x')
  if (url.pathname.startsWith('/api/')) return api(req, res, url)
  const rel = decodeURIComponent(url.pathname).replace(/^\/+/, '') || 'index.html'
  const engine = rel.startsWith('zetaoffice/lowa/')
  const fp = engine ? findSafeFile(engineDir, rel.slice('zetaoffice/lowa/'.length))
    : rel.startsWith('zetaoffice/') ? findSafeFile(distDir, rel.slice('zetaoffice/'.length)) : findSafeFile(h5, rel)
  if (!fp) return res.writeHead(404).end()
  const headers = { 'Cross-Origin-Opener-Policy': 'same-origin', 'Cross-Origin-Embedder-Policy': 'require-corp', 'Cache-Control': 'no-store', 'Content-Type': MIME[path.extname(fp)] || 'application/octet-stream' }
  if (engine && encodings[path.basename(fp)]) headers['Content-Encoding'] = encodings[path.basename(fp)]
  let body = fs.readFileSync(fp)
  // The build looks for a local backend on this address; the made-up one lives on this server.
  if (!engine && path.extname(fp) === '.js') body = Buffer.from(body.toString('utf8').replaceAll('http://localhost:9696', base))
  res.writeHead(200, headers)
  res.end(body)
})
await new Promise((done) => server.listen(Number(process.env.LOWA_E2E_PORT || 0), '127.0.0.1', done))
base = `http://127.0.0.1:${server.address().port}`

// In a page without the keyboard, focus() only marks the element; it is focused when the host hands the page over.
function webviewFocusRule() {
  if (window === window.top || !location.pathname.startsWith('/zetaoffice/')) return
  const nativeFocus = HTMLElement.prototype.focus
  let wanted = null
  HTMLElement.prototype.focus = function (...args) {
    if (document.hasFocus()) return nativeFocus.apply(this, args)
    wanted = this
  }
  window.focus = () => {}
  window.addEventListener('focus', (e) => {
    if (e.target !== window || !wanted) return
    const el = wanted
    wanted = null
    if (el.isConnected && (!document.activeElement || document.activeElement === document.body)) nativeFocus.call(el, { preventScroll: true })
  }, true)
}

const browser = await launchBrowser(await loadPuppeteer())
const failures = []
try {
  const page = await browser.newPage()
  const tail = []
  page.on('console', (m) => { if (/object Object/.test(m.text())) return; tail.push(m.text().slice(0, 200)); if (tail.length > 40) tail.shift() })
  page.on('pageerror', (e) => tail.push('[pageerror] ' + e.message))
  await page.setViewport({ width: 1500, height: 900 })
  await page.evaluateOnNewDocument(() => {
    localStorage.setItem('checkba_user', JSON.stringify({ type: 'object', data: { id: 7, username: 'synthetic', role: 'USER' } }))
    localStorage.setItem('awd_app_language', 'en-US')
  })
  await page.evaluateOnNewDocument(webviewFocusRule)
  await page.goto(`${base}/#/pages/project-overview/project-overview?id=42`)
  await page.waitForSelector('.file-tree .tree-item', { visible: true, timeout: 60000 })
  // The first-run notice about the activity log covers the page; close it like a user does.
  await sleep(2500)
  const notice = await page.evaluate(() => {
    const ok = [...document.querySelectorAll('button, [role="button"], uni-button')].find((e) => e.getClientRects().length && e.textContent.trim() === 'OK')
    const b = ok?.getBoundingClientRect()
    return b && { x: b.x + b.width / 2, y: b.y + b.height / 2 }
  })
  if (notice) { await page.mouse.click(notice.x, notice.y); await sleep(600) }

  // ---------- reading the page ----------
  const until = async (what, fn, ms = 20000) => {
    const end = Date.now() + ms
    while (Date.now() < end) { if (await fn()) return; await sleep(60) }
    throw new Error('timeout: ' + what)
  }
  const shown = () => page.evaluate(() => window.__checkbaActiveOverviewVm.activeFileLeft?.name)
  const ready = (name) => page.evaluate((n) => Object.values(window.__checkbaActiveOverviewVm._libreRefs || {}).some((e) => e?.file?.name === n && e.ready && e.statusKey === 'ready' && !e.loadingOverlayVisible && !e.docLoadFailed), name)
  const text = (name) => page.evaluate(async (n) => {
    const ed = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n)
    const r = await ed.executor.executeCommand('get_document_text', { startParagraph: 0, maxParagraphs: 500 })
    if (!r?.paragraphs) throw new Error('no text: ' + JSON.stringify(r).slice(0, 200))
    return r.paragraphs.map((p) => p.text).join('\n')
  }, name)
  // who has the keyboard: 'editor <file>' or the tag and class of the element
  const keyboard = () => page.evaluate(() => {
    const el = document.activeElement
    const ed = Object.values(window.__checkbaActiveOverviewVm._libreRefs || {}).find((e) => e?.webviewEl && e.webviewEl === el)
    return ed ? 'editor ' + ed.file.name : `${el?.tagName}.${el?.className}`
  })
  const point = async (selector, name) => {
    const at = await page.evaluate((s, n) => {
      const el = [...document.querySelectorAll(s)].find((e) => e.getClientRects().length && (!n || e.textContent.includes(n)))
      const b = el?.getBoundingClientRect()
      return b && { x: b.x + Math.min(b.width, 200) / 2, y: b.y + b.height / 2 }
    }, selector, name)
    assert.ok(at, `on screen: ${selector} ${name || ''}`)
    return at
  }
  const row = (name) => point('.file-tree .tree-item', name)
  const clickRow = async (name, options) => { const at = await row(name); await page.mouse.click(at.x, at.y, options) }
  const clickPage = async (name) => {
    const b = await page.evaluate((n) => { const r = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n).webviewEl.getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height * 0.4 } }, name)
    await page.mouse.click(b.x, b.y)
  }
  let letters = 0
  const mark = () => 'zq' + [...String(++letters).padStart(3, '0')].map((d) => 'bcdfghjkmn'[d]).join('') + 'qz'
  const check = async (what, fn) => {
    try { await fn(); console.log('ok    ' + what) } catch (e) {
      failures.push(what); console.log('FAIL  ' + what + '\n      ' + e.message.split('\n').slice(0, 6).join('\n      '))
      if (OUT) await page.screenshot({ path: path.join(OUT, `fail-${failures.length}.png`) }).catch(() => {})
    }
  }
  // type, then the text must be in `into` and every other file still open unchanged (the page keeps only a few editors alive)
  async function typed(into, others, { delay = 30 } = {}) {
    const before = {}
    const alive = (n) => page.evaluate((f) => Object.values(window.__checkbaActiveOverviewVm._libreRefs || {}).some((e) => e?.file?.name === f && e.ready && e.executor), n)
    for (const n of others) if (await alive(n)) before[n] = await text(n)
    const k = mark(), had = await keyboard()
    await page.keyboard.type(k, { delay })
    let now = ''
    await until('typed text', async () => (now = await text(into)).includes(k), 6000).catch(() => {})
    for (const n of Object.keys(before)) if (await alive(n)) assert.equal(await text(n), before[n], `${n} is unchanged`)
    assert.ok(now.includes(k), `typed text reached ${into}; the keyboard was on: ${had}`)
  }

  const A = 'first.docx', B = 'second.docx'
  const opened = async (name) => {
    try { await until(name + ' ready', () => ready(name), BOOT_LIMIT_MS) } catch (e) {
      const state = await page.evaluate(() => JSON.stringify(Object.entries(window.__checkbaActiveOverviewVm._libreRefs || {}).map(([key, v]) => ({ key, name: v?.file?.name, ready: v?.ready, status: v?.statusKey, loading: v?.loadingOverlayVisible, failed: v?.docLoadFailed }))))
      if (OUT) await page.screenshot({ path: path.join(OUT, 'not-ready.png') })
      throw new Error(e.message + '\n' + state + '\n' + tail.join('\n'))
    }
  }
  const pressNotice = async (name, selector) => {
    const at = await page.evaluate((n, s) => {
      const b = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n).$el.querySelector(s)?.getBoundingClientRect()
      return b && { x: b.x + b.width / 2, y: b.y + b.height / 2 }
    }, name, selector)
    assert.ok(at, `on screen: ${selector}`)
    await page.mouse.click(at.x, at.y)
  }

  // ---------- a sheet: "Try again" pressed while a cell is being typed into, then typing on, then the saved file ----------
  // what the strings of the last saved file are
  const strings = async (id) => {
    const at = SENT[id].indexOf('PK\x03\x04'), end = SENT[id].lastIndexOf('\r\n--')
    const zip = await JSZip.loadAsync(SENT[id].subarray(at, end))
    return [...(await zip.file('xl/sharedStrings.xml').async('string')).matchAll(/<si>([\s\S]*?)<\/si>/g)].map((m) => [...m[1].matchAll(/<t[^>]*>([^<]*)<\/t>/g)].map((t) => t[1]).join(''))
  }
  async function retrySheet() {
    const name = 'retry.xlsx', id = 43
    await clickRow(name); await opened(name); await sleep(1500)
    const ed = (fn, arg) => page.evaluate((n, src, a) => (0, eval)('(' + src + ')')(Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n), a), name, String(fn), arg)
    const state = () => ed((e) => ({ status: e.statusKey, dirty: !!e.dirty, saving: !!e.saving, cell: !!e.calcCellEditing, told: e.inputError || '', says: e.saveStateText }))
    const box = await ed((e) => { const r = e.webviewEl.getBoundingClientRect(); return { x: r.x, y: r.y, h: r.height } })
    let row = 0
    const nextCell = async () => { await page.mouse.click(box.x + 330, box.y + box.h * 0.3 + row++ * 20); await sleep(600) }
    const tryAgain = async () => {
      await ed((e) => { e.dirty = true; e.statusKey = 'saveFailed' }); await sleep(120)
      await pressNotice(name, '.libre-save-retry')
    }
    const settled = async () => { await until('saved', async () => { const s = await state(); return !s.dirty && !s.saving && !s.cell }, 40000); await sleep(300) }
    const wanted = []
    for (const pause of [0, 50, 150]) {
      for (let i = 1; i <= 5; i++) {
        const k1 = mark(), k2 = mark()
        await nextCell()
        await page.keyboard.type(k1, { delay: 30 })
        await tryAgain(); if (pause) await sleep(pause)
        await page.keyboard.type(k2, { delay: 30 }); await sleep(400)
        const told = (await state()).told
        await page.keyboard.press('Enter'); await sleep(200)
        await ed((e) => { e.inputError = '' })
        wanted.push({ what: `a cell being typed into, "Try again", typing ${pause} ms later (${i})`, k1, k2, told, pause })
      }
    }
    await settled()
    const file = await strings(id)
    for (const w of wanted) await check(w.what + ': the saved file has both', async () => {
      const cell = file.find((t) => t.startsWith(w.k1)) || file.find((t) => t.includes(w.k2.slice(1))) || ''
      if (w.pause === 0 && cell === w.k1 + w.k2.slice(1)) { assert.ok(w.told, 'the first letter is missing and nothing says so'); console.log('      first letter not taken, said: ' + w.told); return }
      assert.equal(cell, w.k1 + w.k2)
    })
    await check('"Try again" and nothing typed: saved, stays so, and Esc takes nothing back', async () => {
      const k = mark()
      await nextCell(); await page.keyboard.type(k, { delay: 30 }); await sleep(300)
      await tryAgain(); await settled()
      const was = uploads[id], seen = new Set()
      for (let i = 0; i < 40; i++) { const s = await state(); seen.add(JSON.stringify([s.status, s.dirty, s.cell, s.says])); await sleep(500) }
      assert.equal(seen.size, 1, 'one state for 20 seconds: ' + [...seen].join(' '))
      assert.match([...seen][0], /^\["ready",false,false,"Saved/)
      assert.equal(uploads[id], was, 'no further save')
      await page.keyboard.press('Escape'); await sleep(4000)
      assert.ok((await strings(id)).includes(k), 'in the saved file')
      await page.keyboard.type('x'); await page.keyboard.press('Enter'); await until('the next save', () => uploads[id] > was, 30000); await settled()
      assert.ok((await strings(id)).includes('x') && !(await strings(id)).some((t) => t.includes(k)), 'after Esc a letter starts a new entry, as in any closed cell')
    })
    await check('"Try again", typing on, "Try again" once more, typing on', async () => {
      const k = [mark(), mark(), mark()]
      await nextCell(); await page.keyboard.type(k[0], { delay: 30 })
      for (const more of k.slice(1)) { await tryAgain(); await sleep(150); await page.keyboard.type(more, { delay: 30 }) }
      await page.keyboard.press('Enter'); await sleep(200); await settled()
      assert.ok((await strings(id)).includes(k.join('')), 'in the saved file: ' + (await strings(id)).filter((t) => t.includes(k[0]) || t.includes(k[2])))
    })
    // a column of their own, from the top: further down the drag would end on the sheet tabs, which mark no cells
    for (const [round, button] of [false, true, true, true].entries()) await check(`three cells marked, typing${button ? ', "Try again"' : ''}, typing on`, async () => {
      const k = [mark(), mark()], steps = []
      const note = async (what) => { const s = await state(); steps.push([what, await ed(async (e) => (await e.executor.executeCommand('sheet_get_active_cell', {})).address), uploads[id], s.status, s.dirty, s.saving, s.cell, s.told, (await strings(id)).filter((t) => t.includes(k[0]) || t.includes(k[1])).join()].join(' ')) }
      const x = box.x + 580, y = box.y + box.h * 0.2 + round * 100
      await page.mouse.click(x, y); await sleep(600)
      await page.mouse.move(x, y); await page.mouse.down(); await page.mouse.move(x, y + 20, { steps: 4 }); await page.mouse.move(x, y + 40, { steps: 4 }); await page.mouse.up(); await sleep(400)
      await page.keyboard.type(k[0], { delay: 30 }); await sleep(1200); await note('typed')
      assert.ok((await state()).cell, 'the letters are in a cell being typed into: ' + steps)
      if (button) await tryAgain()
      await sleep(1500); await note('before typing on')
      await page.keyboard.type(k[1], { delay: 30 }); await sleep(300); await note('typed on')
      await page.keyboard.press('Enter'); await sleep(200); await note('Enter')
      await until('the cell in the saved file', async () => (await strings(id)).includes(k.join('')), 45000).catch(() => {})
      await note('end'); console.log('      ' + steps.join('\n      '))
      assert.ok((await strings(id)).includes(k.join('')), 'in the saved file')
    })
  }

  // ---------- a file opened for the first time from the list, typing without a click on the page ----------
  if (!ONLY_RETRY) {
  console.log('opening two Word files (two engine boots)...')
  for (const name of [A, B]) {
    await clickRow(name)
    await opened(name)
    await sleep(1500)
    await check(`first opening of ${name}: typing after it has loaded`, () => typed(name, name === B ? [A] : []))
    await clickPage(name)
    await sleep(500)
  }

  // ---------- the reported steps: back and forth in the list, stop on B, type ----------
  for (let i = 0; i < ROUNDS; i++) {
    await check(`list click ${i + 1}: typing goes to ${i % 2 ? A : B}`, async () => {
      const [to, from] = i % 2 ? [A, B] : [B, A]
      if (await shown() !== from) await clickRow(from)
      await until(from, async () => await shown() === from)
      await sleep(700) // past the double-click time of the row
      await clickRow(to)
      await until(to, async () => await shown() === to)
      await sleep(i % 3 ? 400 : 1500)
      assert.equal(await keyboard(), 'editor ' + to)
      await typed(to, [from])
    })
  }
  await check('double click in the list', async () => {
    await clickRow(A); await sleep(700)
    await clickRow(B, { count: 2 }); await sleep(600)
    await typed(B, [A])
  })
  await check('the file already on screen, clicked again', async () => {
    await sleep(500); await clickRow(B); await sleep(500)
    await typed(B, [A])
  })

  // ---------- a busy page: long tasks one after another, and typing starts at once ----------
  for (let i = 0; i < Math.max(2, ROUNDS / 2); i++) {
    await check(`busy page ${i + 1}: typing right after the click`, async () => {
      const [to, from] = i % 2 ? [A, B] : [B, A]
      await clickRow(from); await until(from, async () => await shown() === from); await sleep(700)
      const before = await text(from), k = mark(), at = await row(to)
      await page.evaluate(() => {
        window.__busy = true
        const work = () => { const end = performance.now() + 180; while (performance.now() < end); if (window.__busy) setTimeout(work, 4) }
        work()
      })
      await page.mouse.move(at.x, at.y); await page.mouse.down(); await page.mouse.up()
      await page.keyboard.type(k, { delay: 20 })
      await page.evaluate(() => { window.__busy = false })
      let now = ''
      await until('typed text', async () => (now = await text(to)).includes(k), 8000).catch(() => {})
      assert.equal(await text(from), before, `${from} is unchanged`)
      assert.ok(now.includes(k), `typed text reached ${to}: ${now.slice(0, 80)}; the keyboard was on: ${await keyboard()}`)
    })
  }

  // ---------- what the list keeps ----------
  const onList = async () => assert.match(await keyboard(), /file-tree/, 'the list has the keyboard')
  const selected = () => page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.fileTree.selectedFileId ?? null)
  await check('blank space in the list: the list has the keyboard, arrow keys walk it', async () => {
    await clickRow(A); await sleep(700)
    const b = await page.evaluate(() => { const t = document.querySelector('.file-tree'), r = [...t.querySelectorAll('.tree-item')].at(-1).getBoundingClientRect(); return { x: r.x + 60, y: r.bottom + 60 } })
    await page.mouse.click(b.x, b.y); await sleep(200)
    await onList()
    const before = await selected()
    await page.keyboard.press('ArrowDown'); await sleep(200)
    await onList()
    assert.notEqual(await selected(), before, 'the selection moved')
    assert.equal(await shown(), A, 'walking the list opens nothing')
  })
  await check('space opens and closes the quick look', async () => {
    await page.keyboard.press('Space'); await sleep(300)
    assert.ok(await page.evaluate(() => !!window.__checkbaActiveOverviewVm.quickLookFile), 'quick look is open')
    await page.keyboard.press('Space'); await sleep(300)
    assert.ok(await page.evaluate(() => !window.__checkbaActiveOverviewVm.quickLookFile), 'quick look is closed')
    await onList()
  })
  await check('rename box: typing, and a click on its edge keeps the keyboard in it', async () => {
    await page.keyboard.press('Enter')
    await page.waitForSelector('.file-tree .rename-input-wrapper input', { visible: true, timeout: 5000 })
    await sleep(300)
    assert.match(await keyboard(), /^INPUT/)
    await page.keyboard.type('new name', { delay: 20 })
    const value = () => page.$eval('.file-tree .rename-input-wrapper input', (e) => e.value)
    assert.match(await value(), /new name/)
    const at = await page.$eval('.file-tree .rename-input-wrapper input', (e) => { const b = e.getBoundingClientRect(); return { x: b.x + 12, y: b.y + b.height / 2 } })
    await page.mouse.click(at.x, at.y)
    assert.match(await keyboard(), /^INPUT/)
    await page.keyboard.press('Escape'); await sleep(300)
  })
  await check('Cmd/Ctrl click selects several and leaves the keyboard on the list', async () => {
    await clickRow(A); await sleep(700)
    const key = process.platform === 'darwin' ? 'Meta' : 'Control'
    await page.keyboard.down(key); await clickRow(B); await page.keyboard.up(key); await sleep(300)
    assert.equal(await shown(), A, 'selecting opens nothing')
    await onList()
  })
  await check('folder: its click keeps the keyboard on the list; a file inside opens', async () => {
    await sleep(500); await clickRow('Folder', { count: 2 }); await sleep(500)
    await onList()
    await clickRow('inside.docx'); await opened('inside.docx'); await sleep(1000)
    await typed('inside.docx', [])
  })
  await check('a text file opens from the list', async () => {
    await clickRow('note.txt'); await until('note', async () => await shown() === 'note.txt')
  })
  await check('a PDF opens from the list and the list keeps the keyboard', async () => {
    await clickRow('page.pdf'); await until('pdf', async () => await shown() === 'page.pdf'); await sleep(500)
    await onList()
  })
  await check('dragging a file onto a folder opens nothing', async () => {
    await clickRow(A); await until(A, async () => await shown() === A); await sleep(700)
    const from = await row(B), to = await row('Folder')
    await page.mouse.move(from.x, from.y); await page.mouse.down()
    await page.mouse.move(from.x + 8, from.y + 4, { steps: 3 }); await page.mouse.move(to.x, to.y, { steps: 8 })
    const started = await page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.fileTree.draggedFileId)
    await page.keyboard.press('Escape'); await page.mouse.up(); await sleep(500)
    assert.equal(String(started), '12', 'the drag started')
    assert.equal(await shown(), A)
  })

  // ---------- the notices above the document: a button pressed with the mouse, then typing ----------
  const notices = (name, on) => page.evaluate((n, patch) => {
    Object.assign(Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n), patch)
  }, name, { inputError: on ? 'made-up notice' : '', diskConflictCopyName: on ? 'made-up copy' : '' })
  const NOTICE_BUTTONS = [['Details', '.enr-toggle'], ['the close button', '.libre-not-applied:not(.libre-disk-conflict) uni-button']]
  for (const [what, selector] of NOTICE_BUTTONS) {
    for (const pause of [150, 0]) {
      await check(`${what} of a notice pressed, typing ${pause} ms later goes on in the Word file`, async () => {
        await clickPage(A); await sleep(700); await notices(A, true); await sleep(200)
        const k = mark()
        await pressNotice(A, selector); await sleep(pause)
        await page.keyboard.type(k, { delay: 30 })
        let now = ''
        await until('typed text', async () => (now = await text(A)).includes(k), 6000).catch(() => {})
        const had = await keyboard()
        await notices(A, false)
        assert.ok(now.includes(k), `typed text reached ${A}; the keyboard is on: ${had}`)
      })
    }
  }

  // The spreadsheet and the slides use the same editor component; what is checked is who has the keyboard.
  for (const name of ['sheet.xlsx', 'slides.pptx']) {
    await check(`${name}: first opening and switching back give it the keyboard`, async () => {
      await clickRow(name); await opened(name); await sleep(1000)
      assert.equal(await keyboard(), 'editor ' + name)
      await clickRow(A); await until(A, async () => await shown() === A); await opened(A); await sleep(700)
      await clickRow(name); await until(name, async () => await shown() === name); await opened(name); await sleep(600)
      assert.equal(await keyboard(), 'editor ' + name)
    })
    for (const [what, selector] of NOTICE_BUTTONS) {
      await check(`${name}: ${what} of a notice pressed, the keyboard is back in the document`, async () => {
        await clickPage(name); await sleep(700); await notices(name, true); await sleep(200)
        await pressNotice(name, selector); await sleep(150)
        const had = await keyboard()
        await notices(name, false)
        assert.equal(had, 'editor ' + name)
      })
    }
  }

  // ---------- the other ways to a file ----------
  await check('search results: a click on the file name, then typing', async () => {
    const at = await point('.explorer-search-toggle'); await page.mouse.click(at.x, at.y)
    try {
      const panel = await (await page.waitForSelector('.plugin-iframe', { visible: true, timeout: 8000 })).contentFrame()
      await (await panel.waitForSelector('.search-panel .search-input', { visible: true, timeout: 15000 })).click()
      await page.keyboard.type('docx', { delay: 20 })
      await panel.waitForSelector('.search-panel .file-name', { visible: true, timeout: 8000 }); await sleep(800)
      for (const [to, other] of [[B, A], [A, B], [B, A]]) {
        for (const hit of await panel.$$('.search-panel .file-name')) if ((await hit.evaluate((e) => e.textContent)).includes(to)) { await hit.click(); break }
        await until(to, async () => await shown() === to); await opened(to); await sleep(800)
        await typed(to, [other])
      }
    } finally { const back = await point('.explorer-search-toggle'); await page.mouse.click(back.x, back.y); await sleep(500) }
  })
  // The chat's file links all end in this handler; the reply that carries them is not simulated here.
  await check('file opened from the chat (handler), keyboard on the page: typing goes to the file', async () => {
    for (const [id, to, other] of [[12, B, A], [11, A, B]]) {
      await page.evaluate((i, n) => { document.activeElement?.blur(); return window.__checkbaActiveOverviewVm.handleOpenFileFromChat({ fileId: i, name: n }) }, id, to)
      await until(to, async () => await shown() === to); await opened(to); await sleep(600)
      await typed(to, [other])
    }
  })
  await check('file opened from the chat (handler) while a text field has the keyboard: the field keeps it', async () => {
    await page.evaluate(() => { const t = document.createElement('textarea'); t.id = 'made-up-field'; t.style.cssText = 'position:fixed;right:0;bottom:0;z-index:99999'; document.body.append(t); t.focus() })
    await page.evaluate(() => window.__checkbaActiveOverviewVm.handleOpenFileFromChat({ fileId: 12, name: 'second.docx' }))
    await until(B, async () => await shown() === B); await sleep(600)
    const k = mark(); await page.keyboard.type(k, { delay: 20 })
    const value = await page.$eval('#made-up-field', (e) => { const v = e.value; e.remove(); return v })
    assert.equal(value, k)
  })
  // ---------- more first openings: after loading, and typing at once while it still loads ----------
  for (const [i, name] of ['new-1.docx', 'new-2.docx', 'new-3.docx', 'new-4.docx'].entries()) {
    if (i % 2 === 0) {
      await clickRow(name); await opened(name); await sleep(1000)
      await check(`first opening of ${name}: typing after it has loaded`, () => typed(name, []))
      continue
    }
    const k = mark()
    await clickRow(name)
    await page.keyboard.type(k, { delay: 30 })
    const early = !(await ready(name))
    await opened(name); await sleep(1500)
    // Keeping keys typed before the document is there is the editor's input handoff; without it there is nothing to check.
    const keeps = await page.evaluate((n) => !!Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n)._inputHandoff, name)
    if (!keeps) { console.log(`skip  typing while ${name} loads: this build has no input handoff; kept: ${(await text(name)).includes(k)}`); continue }
    await check(`first opening of ${name}: typing right after the click (still loading: ${early})`, async () => {
      assert.ok((await text(name)).includes(k), `typed text reached ${name}; the keyboard is on: ${await keyboard()}`)
    })
  }
  }
  await retrySheet()
  console.log(failures.length ? `${failures.length} FAILED: ${failures.join(' | ')}` : 'PASS')
} finally {
  await browser.close()
  await new Promise((done) => server.close(done))
}
process.exit(failures.length ? 1 : 0)
