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
//         LIST_CLICK_OUT folder for pictures of failed rounds; LIST_CLICK_ONLY=owner: only whose key it is,
//         =details: two clicks across the Details button in a tracked Word table;
//         =masks: real dialogs over Impress, including export and disk reopen
//         =delayed-masks: delay only the old host press notification during a real modal dismissal
//         =menus: only clicks that also close a menu or a dialog (dev-board#3203)
import assert from 'node:assert/strict'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import JSZip from 'jszip'
import { tmpdir } from 'node:os'
import { here, distDir, engineDir, preflight, loadPuppeteer, findSafeFile, launchBrowser, BOOT_LIMIT_MS } from './_boot.mjs'

const searchPlugin = path.resolve(here, '../../../official-plugins/search')
const h5 = process.env.H5_DIST_DIR || path.resolve(here, '../../dist/build/h5')
const delayedMasks = process.env.LIST_CLICK_ONLY === 'delayed-masks'
const masksOnly = delayedMasks || process.env.LIST_CLICK_ONLY === 'masks'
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
const uploads = {}, uploaded = {}, SENT = {} // how often a file was saved, and the last request

// ---------- one server: workbench, editor page, engine, made-up backend ----------
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.wasm': 'application/wasm', '.woff2': 'font/woff2' }
const encodings = fs.existsSync(path.join(engineDir, '.encodings.json')) ? JSON.parse(fs.readFileSync(path.join(engineDir, '.encodings.json'), 'utf8')) : {}
const PROJECT = { id: 42, name: 'Made-up matter', userId: 7, myRole: 'OWNER', projectType: 'BLANK', createdAt: '2026-10-27T12:00:00', localRoot: '/made-up' }
function api(req, res, url) {
  const p = url.pathname
  const send = (body, type = 'application/json') => { res.writeHead(200, { 'Content-Type': type, 'Cross-Origin-Resource-Policy': 'same-origin' }); res.end(type === 'application/json' ? JSON.stringify(body) : body) }
  if (masksOnly && p === '/api/plugins/contributed/templates') return send({ templates: [{ name: 'Synthetic' }] })
  const one = p.match(/^\/api\/files\/(\d+)\/(download|upload|text)$/)
  if (one?.[2] === 'download') return send(BYTES[one[1]], 'application/octet-stream')
  if (one?.[2] === 'upload') {
    const parts = []
    req.on('data', (b) => parts.push(b))
    req.on('end', () => {
      const body = Buffer.concat(parts)
      uploaded[one[1]] = SENT[one[1]] = body
      uploads[one[1]] = (uploads[one[1]] || 0) + 1
      send({ code: 0, data: {} })
    })
    return
  }
  req.resume()
  if (p.startsWith('/api/plugin-web/search/')) { // the plugin frame has an opaque origin: same headers as PluginWebController
    const fp = findSafeFile(path.join(searchPlugin, 'web'), p.slice('/api/plugin-web/search/'.length))
    if (!fp) return res.writeHead(404).end()
    res.writeHead(200, { 'Content-Type': MIME[path.extname(fp)] || 'application/octet-stream', 'Cross-Origin-Resource-Policy': 'cross-origin', 'Cross-Origin-Embedder-Policy': 'require-corp', 'Access-Control-Allow-Origin': '*' })
    return res.end(fs.readFileSync(fp))
  }
  // without these a notice comes and goes with every save, and the document moves between measuring a place and clicking it
  if (/^\/api\/files\/\d+\/original$/.test(p)) return send({ code: 0, data: { original: null, currentSha256: '' } })
  if (/^\/api\/files\/\d+\/office-drafts$/.test(p)) return send({ code: 0, data: [] })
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
  // debug_busy stands for whatever keeps the engine from answering (a save, a long layout).
  if (rel === 'zetaoffice/office_thread.js') body = Buffer.from(body.toString('utf8').replace('const EXEC = {', 'const EXEC = { debug_busy(p) { const t = Date.now(); while (Date.now() - t < p.ms) {} return { success: true }; },'))
  if (/^zetaoffice\/assets\/editor-.*\.js$/.test(rel)) body = Buffer.from(body.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, (m) => m + ',"debug_busy"'))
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

// window.__qtLate: presses and releases reach the engine this many ms late, as when the machine is busy.
// window.__timersLate: setTimeout(fn, 0) comes this many ms late there, for the same reason.
function lateEngineMouse() {
  if (!location.pathname.startsWith('/zetaoffice/')) return
  const wait = window.setTimeout
  window.setTimeout = (fn, ms, ...rest) => wait.call(window, fn, ms > 0 ? ms : window.__timersLate || 0, ...rest)
  const add = EventTarget.prototype.addEventListener
  EventTarget.prototype.addEventListener = function (type, fn, o) {
    if (!/^mouse(down|up)$/.test(type) || this.id !== 'qtcanvas' || !/soffice/.test(new Error().stack)) return add.call(this, type, fn, o)
    return add.call(this, type, function (e) { if (window.__qtLate) setTimeout(() => fn.call(this, e), window.__qtLate); else return fn.call(this, e) }, o)
  }
}

const browser = await launchBrowser(await loadPuppeteer())
const failures = [], notFixed = []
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
  await page.evaluateOnNewDocument(lateEngineMouse)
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
      const all = [...document.querySelectorAll(s)].filter((e) => e.getClientRects().length && (!n || e.textContent.includes(n)))
      // an open file that is not on top keeps its toolbar in the page, under the one on top
      const el = all.find((e) => { const b = e.getBoundingClientRect(); return e.contains(document.elementFromPoint(b.x + Math.min(b.width, 200) / 2, b.y + b.height / 2)) }) || all[0]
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
  // Not fixed yet: it is run and named, and counts neither as passed nor as failed.
  const known = async (what, fn) => {
    try { await fn(); notFixed.push(what + ' (passes now: make it a normal check)') } catch (e) { notFixed.push(what + '\n      ' + e.message.split('\n').slice(0, 6).join('\n      ')) }
    console.log('KNOWN ' + notFixed.at(-1))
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
  if (!masksOnly) console.log('opening two Word files (two engine boots)...')
  for (const name of masksOnly ? [] : [A, B]) {
    await clickRow(name)
    await opened(name)
    await sleep(1500)
    await check(`first opening of ${name}: typing after it has loaded`, () => typed(name, name === B ? [A] : []))
    await clickPage(name)
    await sleep(500)
  }

  // ---------- the document was clicked, the next key lands on what was used before it (dev-board#3203) ----------
  // In the app the editor page is another process: a click on the document can reach it 50-400 ms after a key typed behind
  // that click has reached the workbench, which still has the keyboard on the file list, a button or a box. Here the key
  // is sent first and then the click, carrying the earlier time it was made, as the system would have stamped it.
  async function whoseKey() {
    const cdp = await page.createCDPSession()
    const editor = (fn, ...args) => page.evaluate((src, n, a) => {
      const ed = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n)
      return (0, eval)('(' + src + ')')(ed, ...a)
    }, fn.toString(), A, args)
    const said = () => editor((ed) => ({ notice: ed.inputError || '', dropped: ed.engineDroppedText || '', state: ed.saveStateText }))
    const place = () => editor((ed) => { const r = ed.webviewEl.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height } })
    const first = {}, target = {}
    const pressAt = async (at, wall) => { for (const [type, buttons] of [['mousePressed', 1], ['mouseReleased', 0]]) await cdp.send('Input.dispatchMouseEvent', { type, x: at.x, y: at.y, button: 'left', buttons, clickCount: 1, timestamp: wall / 1000 }) }
    const body = () => text(A)
    const undoTo = async (was) => { for (let i = 0; i < 40 && await body() !== was; i++) await editor((ed) => ed.executor.executeCommand('undo', {})); assert.equal(await body(), was, 'put back by undo') }
    const lineOf = (now, was) => { const a = now.split('\n'), b = was.split('\n'); return a.findIndex((t, i) => t !== b[i]) }
    await clickRow(A); await until(A, async () => await shown() === A); await sleep(700)
    const START = await body()
    // The first change to a file brings up the save line, 26 px above the document. It is changed once, then measured.
    const frame = await place()
    const aim = async () => { const y = (await place()).y; for (const [p, h] of [[first, 0.5], [target, 0.3]]) { p.x = frame.x + frame.w / 2; p.y = y + frame.h * h } }
    await aim(); await page.mouse.click(first.x, first.y); await sleep(600); await page.keyboard.type('w'); await sleep(600); await undoTo(START); await aim()
    const lineAt = async (at) => { await page.mouse.click(at.x, at.y); await sleep(600); await page.keyboard.type('w'); await sleep(600); const n = lineOf(await body(), START); await undoTo(START); return n }
    const LINE = await lineAt(target), CARET = await lineAt(first)
    assert.ok(LINE >= 0 && CARET > LINE, `two lines to tell apart: ${LINE} ${CARET}`)
    const at = async (selector, name) => { const b = await point(selector, name); await page.mouse.click(b.x, b.y); await sleep(50) }
    const blank = async () => { const b = await page.evaluate(() => { const r = [...document.querySelectorAll('.file-tree .tree-item')].at(-1).getBoundingClientRect(); return { x: r.x + 60, y: r.bottom + 60 } }); await page.mouse.click(b.x, b.y) }
    const boxText = (selector) => page.evaluate((q) => { const el = [...document.querySelectorAll(q)].find((e) => e.getClientRects().length); return el ? (el.value ?? el.innerText) : null }, selector)
    const CHAT = '.chat-input-rich', FIND = '.etb-find input', DIALOG = '.awd-dlg', RENAME = '.file-tree .rename-input-wrapper input'
    const clear = (selector) => page.evaluate((q) => { const el = [...document.querySelectorAll(q)].find((e) => e.getClientRects().length); if (!el) return; if ('value' in el) el.value = ''; else el.innerHTML = ''; el.dispatchEvent(new Event('input', { bubbles: true })) }, selector)
    const find = () => at('.etb-btn[title="Find and replace"], .etb-btn[title="Find & replace"], .etb-btn[title^="Find"]')
    const openDialog = async () => { await page.evaluate(() => { window.__checkbaActiveOverviewVm.$refs.fileTree.openCreateFileDialog('made up') }); await page.waitForSelector(DIALOG, { visible: true, timeout: 5000 }); await sleep(300) }
    const closeDialog = async () => { await at('.awd-dlg .awd-dlg__btn--ghost'); await until('dialog closed', () => page.evaluate((q) => !document.querySelector(q), DIALOG), 5000) }
    const CONTROLS = {
      'the file list': { use: blank },
      'a button': { use: async () => { await at('.explorer-search-toggle'); await sleep(500); await at('.explorer-search-toggle') } },
      'a tab': { use: () => at('.tab-item', A) },
      'a dialog that was just closed': { use: async () => { await clickRow(A); await sleep(300); await blank(); await page.keyboard.press('Delete'); await page.waitForSelector(DIALOG, { visible: true, timeout: 5000 }); await sleep(300); await closeDialog() } },
      'the chat box': { use: () => at(CHAT), box: CHAT },
      'the find box': { use: async () => { if (await boxText(FIND) == null) await find(); await sleep(300); await at(FIND) }, box: FIND, done: find },
    }
    const clean = async (box, done) => { if (box) await clear(box); if (done) await done(); await sleep(200); await undoTo(START); await editor((ed) => { ed.closeInputError(); ed.engineDroppedText = '' }) }
    const quiet = async () => { await aim(); await page.mouse.click(first.x, first.y); await sleep(1200); await editor((ed) => { ed.closeInputError(); ed.engineDroppedText = '' }); assert.equal(await body(), START) }
    // a state that is not "saving" or "not saved yet" any more
    const rested = async () => { let s; await until('saved', async () => !/Saving|not saved|Unsaved|pending/i.test((s = await said()).state), 15000).catch(() => {}); return s }

    for (const [name, c] of Object.entries(CONTROLS)) for (const gap of process.env.LIST_CLICK_FIND ? [] : [50, 150, 400]) await check(`after ${name}, document clicked, click ${gap} ms behind the first letter`, async () => {
      await quiet(); await c.use(); await sleep(400)
      const had = await keyboard()
      if (name !== 'a tab') assert.doesNotMatch(had, /^editor/, 'the control has the keyboard')
      try {
        const made = Date.now() - 30
        await page.keyboard.press('z'); await sleep(gap); await pressAt(target, made)
        await page.keyboard.type('wazu', { delay: 60 }); await sleep(1600)
        const now = await body(), s = await said(), why = JSON.stringify({ had, s, line: now.split('\n')[LINE] })
        assert.equal(lineOf(now, START), LINE, 'where it was clicked: ' + why)
        if (c.box) {
          assert.match(await boxText(c.box), /^z\s*$/, 'the letter stays in the box: ' + why)
          assert.equal(now.replace('wazu', ''), START, 'and is not written a second time: ' + why)
          assert.match(s.notice, /\bz\b/, 'the user is told which: ' + why)
          const rest = await rested(); assert.doesNotMatch(rest.state, /^Saved$/, JSON.stringify(rest))
        } else {
          assert.equal(now.replace('zwazu', ''), START, 'the whole word, in order: ' + why); assert.ok(now.includes('zwazu'), why)
          assert.equal(s.notice + s.dropped, '', 'nothing to tell: ' + why)
        }
      } finally { await clean(c.box, c.done) }
    })

    // A notice belongs to the document: its button pressed, typing goes on where the caret was, whatever had the keyboard.
    for (const [name, before] of [['the document', null], ['the file list', blank]]) for (const gap of [0, 200]) await check(`a notice closed with its button, ${name} used before it, typed in ${gap} ms later`, async () => {
      await quiet(); await page.mouse.click(target.x, target.y); await sleep(600); if (before) { await before(); await sleep(400) }
      try {
        await editor((ed) => { ed.inputErrorTitle = 'Made up'; ed.inputError = 'Made up for this test' }); await sleep(200)
        await at('.libre-not-applied uni-button, .libre-not-applied button', '×'); await sleep(gap)
        await page.keyboard.type('wazu', { delay: 60 }); await sleep(1600)
        const now = await body(), s = await said(), why = JSON.stringify({ s, line: now.split('\n')[LINE] })
        assert.equal(lineOf(now, START), LINE, 'where the caret was: ' + why)
        assert.equal(now.replace('wazu', ''), START, 'all of it: ' + why); assert.ok(now.includes('wazu'), why)
        assert.equal(s.notice, '', 'nothing to tell: ' + why)
      } finally { await clean() }
    })

    // The search box looks 350 ms after the last letter typed in it, and selects what it finds. Here that falls behind the
    // click, before or in the middle of the word typed in the document. The letter is in the first line of the file too.
    // About 350 ms the command has just been sent when the click comes.
    for (const gap of process.env.LIST_CLICK_FIND === 'replace' ? [] : [100, 150, 200, 250, 300, 340, 355, 370]) for (const pause of [0, 700]) await check(`find box: a letter, document clicked ${gap} ms later and typed in${pause ? ' after a pause' : ''}`, async () => {
      const c = CONTROLS['the find box']
      await quiet(); await c.use(); await sleep(400)
      try {
        await page.keyboard.press('z'); await sleep(gap); await page.mouse.click(target.x, target.y); await sleep(pause)
        await page.keyboard.type('wazuwazu', { delay: 60 }); await sleep(1600)
        const now = await body(), why = JSON.stringify({ s: await said(), first: now.split('\n')[0], line: now.split('\n')[LINE] })
        assert.equal(lineOf(now, START), LINE, 'where it was clicked: ' + why)
        assert.equal(now.replace('wazuwazu', ''), START, 'all of it, and nothing overwritten: ' + why); assert.ok(now.includes('wazuwazu'), why)
      } finally { await clean(c.box, c.done) }
    })
    const busy = (ms) => editor((ed, n) => { ed.executor.executeCommand('debug_busy', { ms: n }, { background: true }) }, ms)
    // The command is already on its way to an engine that does not answer yet, and the click comes behind it.
    for (const gap of [0, 30, 120, 300]) await check(`find box: the search sent to a busy engine, document clicked ${gap} ms later and typed in`, async () => {
      const c = CONTROLS['the find box']
      await quiet(); await c.use(); await sleep(400)
      try {
        await page.keyboard.press('z'); await sleep(200); await busy(1400); await sleep(200 + gap)
        await page.mouse.click(target.x, target.y); await page.keyboard.type('wazuwazu', { delay: 60 }); await sleep(3000)
        const now = await body(), why = JSON.stringify({ s: await said(), first: now.split('\n')[0], line: now.split('\n')[LINE] })
        assert.equal(lineOf(now, START), LINE, 'where it was clicked: ' + why)
        assert.equal(now.replace('wazuwazu', ''), START, 'all of it, and nothing overwritten: ' + why); assert.ok(now.includes('wazuwazu'), why)
      } finally { await clean(c.box, c.done) }
    })
    // "Replace": only what was found, and the caret stays where the document was clicked.
    const NEW = '.etb-find .etb-input ~ .etb-input input'
    const replacing = (what, act, found = 1500) => check(`find box, Replace: ${what}`, async () => {
      const c = CONTROLS['the find box']
      await quiet(); await c.use(); await page.keyboard.type('First'); await at(NEW); await page.keyboard.type('Last'); await sleep(found)
      try {
        await act(() => at('.etb-find-b', 'Replace')); await sleep(1600)
        const now = await body(), lines = now.split('\n'), was = START.split('\n')
        const why = JSON.stringify({ s: await said(), line: lines[LINE], changed: lines.filter((t, i) => t !== was[i]) })
        // Changes are tracked and the end both words share stays: what was taken out is still read, beside what was put in.
        assert.equal(now.replace('wazu', '').replace(/LastFirst|FirstLast|FirLast|LaFirst|Last/, 'First'), START, 'nothing else is overwritten: ' + why)
      } finally { await clean(NEW, null); await clean(c.box, c.done) }
    })
    await replacing('another word was selected after it was found', async (replace) => { await page.mouse.click(target.x, target.y, { clickCount: 2 }); await sleep(900); await replace() })
    const typedAfter = (gap) => async () => { await sleep(gap); await page.mouse.click(target.x, target.y); await page.keyboard.type('wazu', { delay: 60 }); await sleep(3000); assert.match((await body()).split('\n')[LINE], /wazu/, 'where it was clicked') }
    for (const gap of [0, 30, 120, 300]) {
      await replacing(`document clicked ${gap} ms later and typed in`, async (replace) => { await replace(); await typedAfter(gap)() })
      await replacing(`the engine is busy, document clicked ${gap} ms later and typed in`, async (replace) => { await busy(1000); await sleep(50); await replace(); await typedAfter(gap)() })
      await replacing(`pressed before anything was found, document clicked ${gap} ms later and typed in`, async (replace) => { await replace(); await typedAfter(gap)() }, 0)
    }
    if (process.env.LIST_CLICK_FIND) return

    // XX
    // An input method cannot start over there: what the letter did there, then a phrase made in the document.
    for (const [name, c] of Object.entries(CONTROLS)) await check(`after ${name}, document clicked, then a phrase with the input method`, async () => {
      await quiet(); await c.use(); await sleep(400)
      const had = await keyboard()
      try {
        const made = Date.now() - 30
        if (c.box) { // there it does start, and leaves its letter when the click takes the keyboard away
          await cdp.send('Input.dispatchKeyEvent', { type: 'rawKeyDown', key: 'Process', code: 'KeyN', windowsVirtualKeyCode: 229 })
          await cdp.send('Input.imeSetComposition', { text: 'n', selectionStart: 1, selectionEnd: 1 })
        } else await page.keyboard.press('n')
        await sleep(150); await pressAt(target, made); await sleep(200)
        await cdp.send('Input.imeSetComposition', { text: 'ihao', selectionStart: 4, selectionEnd: 4 }); await sleep(120)
        await cdp.send('Input.insertText', { text: '\u4f60\u597d' }); await sleep(1600)
        const now = await body(), s = await said(), why = JSON.stringify({ had, s, line: now.split('\n')[LINE] })
        assert.equal(lineOf(now, START), LINE, why)
        if (/^editor/.test(had)) assert.match(now, /n?\u4f60\u597d/, why)
        else if (c.box) { assert.match(await boxText(c.box), /n/, why); assert.equal(now.replace('\u4f60\u597d', ''), START, why); assert.ok(s.notice, 'told: ' + why) }
        else { assert.equal(now.replace('n\u4f60\u597d', ''), START, why); assert.match(s.notice, /\bn\b/, 'told which letter went past it: ' + why) }
        if (!/^editor/.test(had)) { const rest = await rested(); assert.doesNotMatch(rest.state, /^Saved$/, JSON.stringify(rest)) }
      } finally { await clean(c.box, c.done) }
    })

    // What is meant for over there stays there, also right after the document was clicked.
    const own = async (what, act) => check(`${what}, right after a click on the document: nothing goes into the document`, async () => {
      await quiet(); await page.mouse.click(target.x, target.y); await sleep(600)
      try { await act(); await sleep(1400); assert.equal(await body(), START); const s = await said(); assert.equal(s.notice + s.dropped, '') }
      finally { if (await boxText(DIALOG) != null) await closeDialog(); await clean() }
    })
    const walk = async () => { await blank(); await page.keyboard.press('ArrowDown'); await page.keyboard.press('ArrowUp'); await sleep(100); await onTree() }
    const onTree = async () => assert.match(await keyboard(), /file-tree/)
    await own('file list: arrows, F2, letters', async () => { await walk(); await page.keyboard.press('F2'); await page.keyboard.type('sec', { delay: 60 }); await onTree() })
    await own('file list: Delete, and the question it asks', async () => { await walk(); await page.keyboard.press('Delete'); await page.waitForSelector(DIALOG, { visible: true, timeout: 5000 }); await closeDialog() })
    await own('file list: Enter, and a new name', async () => {
      await walk(); await page.keyboard.press('Enter'); await page.waitForSelector(RENAME, { visible: true, timeout: 5000 }); await sleep(300)
      await page.keyboard.type('new name', { delay: 40 }); assert.match(await boxText(RENAME), /new name/); await page.keyboard.press('Escape')
    })
    await own('chat box', async () => { await at(CHAT); await page.keyboard.type('hello there', { delay: 40 }); assert.match(await boxText(CHAT), /hello there/); await clear(CHAT) })
    await own('find box', async () => { await CONTROLS['the find box'].use(); await page.keyboard.type('made', { delay: 40 }); assert.equal(await boxText(FIND), 'made'); await clear(FIND); await find() })
    await own('dialog that took the keyboard by itself', async () => { await openDialog(); await page.keyboard.type('plan', { delay: 40 }); assert.match(await boxText('.awd-dlg input'), /plan/) })
    await own('input method in the chat box', async () => {
      await at(CHAT); await cdp.send('Input.dispatchKeyEvent', { type: 'rawKeyDown', key: 'Process', code: 'KeyN', windowsVirtualKeyCode: 229 })
      await cdp.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 5, selectionEnd: 5 }); await cdp.send('Input.insertText', { text: '\u4f60\u597d' })
      assert.match(await boxText(CHAT), /\u4f60\u597d/); await clear(CHAT)
    })

    // Clicked, typed, closed at once, while the engine has not had the click yet.
    await check('document clicked, typed, tab closed at once: in the saved file, or the tab stays open', async () => {
      await quiet(); delete uploaded[11]
      await editor((ed) => { ed.webviewEl.contentWindow.__qtLate = 600 })
      await page.mouse.click(target.x, target.y); await page.keyboard.type('zwazu', { delay: 5 })
      const x = await page.evaluate((n) => { const b = [...document.querySelectorAll('.tab-item')].find((e) => e.textContent.includes(n)).querySelector('.tab-close').getBoundingClientRect(); return { x: b.x + b.width / 2, y: b.y + b.height / 2 } }, A)
      await page.mouse.click(x.x, x.y); await sleep(6000)
      const open = await page.evaluate((n) => window.__checkbaActiveOverviewVm.leftFiles.some((f) => f.name === n), A)
      let saved = ''
      if (uploaded[11]) { const b = uploaded[11], end = b.lastIndexOf('PK\x05\x06', undefined, 'latin1'); saved = [...(await (await JSZip.loadAsync(b.subarray(b.indexOf('PK\x03\x04', 0, 'latin1'), end + 22))).file('word/document.xml').async('string')).matchAll(/<w:t(?: [^>]*)?>([^<]*)</g)].map((m) => m[1]).join('') }
      console.log(`  closed: ${!open}; in the saved file: ${saved.includes('zwazu')}`)
      assert.ok(open || saved.includes('zwazu'), 'closed without the word; uploaded: ' + !!uploaded[11])
    })
  }
  // ---------- a click on the document that also closes a menu, or only a dialog (dev-board#3203) ----------
  // A menu that closes on a click outside lays a transparent mask over the window. That click is the document's: the caret
  // goes where it was made and all that is typed next is there. A dialog's dark part keeps its click: what is typed next is
  // not written anywhere, and the user is told all of it. Word, spreadsheet and slides, each compared with the same two
  // clicks made without a menu.
  async function menus() {
    const inEditor = (name, fn, ...args) => page.evaluate((src, n, a) => {
      const ed = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n)
      return (0, eval)('(' + src + ')')(ed, ...a)
    }, fn.toString(), name, args)
    const vm = (fn, ...args) => page.evaluate((src, a) => (0, eval)('(' + src + ')')(window.__checkbaActiveOverviewVm, ...a), fn.toString(), args)
    const visible = (selector) => page.evaluate((q) => [...document.querySelectorAll(q)].some((e) => e.getClientRects().length), selector)
    // "Instructions" is there in the desktop app only
    await vm((v) => { Object.defineProperty(v.$.ctx, 'assignmentsAvailable', { configurable: true, get: () => true }); v.$forceUpdate() }); await sleep(300)

    const KINDS = {
      [A]: { at: [[0.5, 0.5], [0.3, 0.3]], // the second is outside the engine's menu as well
        read: () => text(A) },
      'slides.pptx': { find: '\u4e00', at: [[0.486, 0.245], [0.298, 0.53]], read: () => inEditor('slides.pptx', async (ed) => JSON.stringify((await ed.executor.executeCommand('slide_get_page', { slideNumber: 1 })).shapes.map((s) => s.text))),
        leave: [0.5, 0.06], // beside the slide: a box being edited takes no text from a command
        back: (start) => inEditor('slides.pptx', async (ed, start) => { // undo stops at the box being edited
          const shapes = (await ed.executor.executeCommand('slide_get_page', { slideNumber: 1 })).shapes, was = JSON.parse(start)
          for (let i = 0; i < shapes.length; i++) if (shapes[i].text !== was[i]) await ed.executor.executeCommand('slide_set_shape_text', { slideNumber: 1, shapeName: shapes[i].name, text: was[i] })
        }, start) },
      'sheet.xlsx': { find: 'I', at: [[0.5, 0.6], [0.3, 0.4]], enter: true, read: () => inEditor('sheet.xlsx', async (ed) => JSON.stringify((await ed.executor.executeCommand('sheet_read_range', { range: 'A1:Z60' })).rows)) },
    }
    const press = async (selector, name) => { const b = await point(selector, name); await page.mouse.click(b.x, b.y) }
    const MENUS = {
      'the "+" of the tabs': ['.tabs-plus-mask', () => press('.tabs-plus')],
      'the "+" of the file list': ['.explorer-create-mask', () => press('[data-create-trigger]')],
      'a tab, right button': ['.tab-ctx-mask', async () => {
        const name = await shown() // its own tab, scrolled to: with many files open the others may be out of sight
        await page.evaluate((n) => [...document.querySelectorAll('.tab-item')].find((e) => e.textContent.includes(n)).scrollIntoView({ inline: 'center', block: 'nearest' }), name); await sleep(300)
        const b = await point('.tab-item', name); await page.mouse.click(b.x, b.y, { button: 'right' })
      }],
      'a file, right button': ['.context-menu-mask', async () => { const b = await row(B); await page.mouse.click(b.x, b.y, { button: 'right' }) }],
      'sorting the files': ['.sort-menu-mask', () => vm((v) => v.$refs.fileTree.toggleSortMenu())],
      'several files at once': ['.batch-menu-mask', () => vm((v) => { v.showBatchMenu = true })],
      'appearance': ['.theme-menu-mask', () => press('.theme-btn')],
      'more, top bar': ['.theme-menu-mask', () => vm((v) => { v.headerMoreOpen = true })],
      'more, left bar': ['.theme-menu-mask', () => vm((v) => { v.railMoreOpen = true })],
      'recent matters': ['.switcher-mask', () => press('.project-switcher')],
      'earlier chats': ['.dropdown-fixed-mask', () => vm((v) => v.toggleHistoryDrawer())],
      'Instructions': ['.dropdown-fixed-mask', () => press('.chat-assign-btn')],
      'a pane, right button': ['.dock-menu-mask', () => vm((v) => { v.dockMenu = { ...v.dockMenu, visible: true, x: 200, y: 200 } })],
      'a chat, its menu': ['.dock-menu-mask', () => vm((v) => { v.convMenu = { ...v.convMenu, visible: true, x: 200, y: 200, chat: { id: 1, title: 'made up' } } })],
    }
    // the menu bar that Windows draws: every menu of it
    await vm((v) => { document.documentElement.classList.add('is-win'); v.menuBarRefreshKey++ }); await sleep(500)
    const bar = await page.$$eval('.amb-top > .amb-top-t', (els) => els.map((e) => e.textContent))
    await check('the menu bar is there', () => assert.ok(bar.length >= 4, bar.join()))
    bar.forEach((label, i) => { MENUS[`menu bar, ${label}`] = ['.amb-mask', async () => { const r = await page.$$eval('.amb-top', (els, n) => { const b = els[n].getBoundingClientRect(); return { x: b.x + b.width / 2, y: b.y + b.height / 2 } }, i); await page.mouse.click(r.x, r.y) }] })
    for (const [name, kind] of Object.entries(KINDS)) {
      if (masksOnly && name !== 'slides.pptx') continue
      await clickRow(name); await until(name, async () => await shown() === name); await opened(name); await sleep(1500)
      const place = () => inEditor(name, (ed) => { const r = ed.webviewEl.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height } })
      const frame = await place()
      const [first, target] = kind.at.map(([x, y]) => ({ x: frame.x + frame.w * x, y: frame.y + frame.h * y }))
      // the same spot of the document: a notice on an unchanged file also brings up the save line, 26 px above the document
      const click = async (at) => { await page.mouse.click(at.x, at.y + (await place()).y - frame.y) }
      const said = () => inEditor(name, (ed) => ({ notice: ed.inputError || '', dropped: ed.engineDroppedText || '', state: ed.saveStateText }))
      const write = async (word) => { await page.keyboard.type(word, { delay: 50 }); await sleep(500); if (kind.enter) { await page.keyboard.press('Enter'); await sleep(500) } }
      const START = await kind.read()
      // a slow machine may still be holding the letters back; whatever becomes of them is settled within 8 s
      const settledAt = async (wanted) => { let now = await kind.read(); for (let i = 0; i < 40 && now !== wanted; i++) { await sleep(200); now = await kind.read() } return now }
      const reset = async () => {
        if (kind.back) { await click({ x: frame.x + frame.w * kind.leave[0], y: frame.y + frame.h * kind.leave[1] }); await sleep(900); await kind.back(START) }
        else for (let i = 0; i < 40 && await kind.read() !== START; i++) await inEditor(name, (ed) => ed.executor.executeCommand('undo', {}))
        assert.equal(await kind.read(), START, 'put back by undo')
        await inEditor(name, (ed) => { ed.closeInputError(); ed.engineDroppedText = '' })
      }
      // the caret in the same place twice over, so that the click that follows starts no double click
      const settled = async () => { await click(first); await sleep(900); await click(first); await sleep(900) }
      await settled(); if (OUT) await page.screenshot({ path: path.join(OUT, name + '.png') })
      if (masksOnly) await page.evaluate(() => {
        const sample = window.firstKeySample = { waits: 0 }
        window.addEventListener('message', function measure({ data: m }) {
          if (m?.type === 'input-waiting' && m.keys) sample.waits++
          if (m?.type === 'user-input' && m.text && !sample.start) sample.start = performance.now()
          if (m?.type === 'input-committed' && sample.start) {
            sample.ms = performance.now() - sample.start
            window.removeEventListener('message', measure)
          }
        })
      })
      await write('zwaz'); const THERE = await kind.read(); await reset()
      if (masksOnly) console.log('first user-input to input-committed', await page.evaluate(() => window.firstKeySample))
      await settled(); await click(target); await write('zwaz'); const WANTED = await kind.read(); await reset()
      const different = WANTED !== START && THERE !== START && WANTED !== THERE
      await check(`${name}: two places to tell apart`, () => assert.ok(different, JSON.stringify({ THERE, WANTED }).slice(0, 600)))
      if (!different) continue
      if (masksOnly) {
        // Export the real model and give the bytes read back from disk to a new engine.
        const disk = async expected => {
          await inEditor(name, ed => ed.executor.executeCommand('get_doc_kind', { settle: true, endTextEdit: true }))
          const bytes = await inEditor(name, async ed => Array.from((await ed.executor.executeCommand('export_document', { name: 'check.pptx' })).bytes))
          const dir = fs.mkdtempSync(path.join(tmpdir(), 'mask-'))
          const file = path.join(dir, name), fresh = await browser.newPage()
          try {
            fs.writeFileSync(file, Uint8Array.from(bytes))
            await fresh.goto(base + '/zetaoffice/editor.html?verify=1', { waitUntil: 'domcontentloaded' })
            await fresh.waitForFunction(() => !!window.__loExecutor, { timeout: BOOT_LIMIT_MS })
            const got = await fresh.evaluate(async bytes => {
              const exec = (a, p) => window.__loExecutor.executeCommand(a, p)
              const loaded = await exec('load_document', { name: 'check.pptx', bytes })
              if (!loaded.success) throw Error(loaded.message)
              return JSON.stringify((await exec('slide_get_page', { slideNumber: 1 })).shapes.map(s => s.text))
            }, Array.from(fs.readFileSync(file)))
            assert.equal(got, expected)
            console.log('disk reopen', bytes.length, got)
          } finally { await fresh.close(); await page.bringToFront(); fs.rmSync(dir, { recursive: true, force: true }) }
        }
        const sheet = () => vm(v => { v.$refs.fileTree.handleCreateWord() })
        const dialogs = {
          tags: ['.awd-dialog-mask', () => vm(v => { v.$refs.fileTree.showTagManager = true })],
          rename: ['.dialog-overlay', () => vm(v => { v.$refs.fileTree.showRenameDialog = true })],
          sheet: ['.awd-dlg-mask', sheet],
          loading: ['.awd-toast-mask', () => inEditor(name, ed => {
            // Hold only the save so the real loading mask stays on screen.
            const flush = ed.flushSave
            ed.flushSave = () => new Promise(resolve => { window.endLoading = () => { ed.flushSave = flush; resolve(false) } })
            ed.resumeOfficeRecovery({ projectId: ed.projectId, fileId: ed.file.id })
          })],
        }
        const shownMask = selector => page.waitForFunction(q => {
          const el = document.querySelector(q)
          return el && !el.inert && getComputedStyle(el).visibility !== 'hidden'
        }, { timeout: 5000 }, selector)
        if (delayedMasks) {
          for (const [prefix, delay] of [['', 178], ['', 185], ['', 217], ['abcd', 100], ['abcd', 186], ['abcd', 250]]) {
            await check('late press notification ' + delay + ' ms after ' + (prefix || 'start'), async () => {
              await settled()
              try {
                if (prefix) await write(prefix)
                const original = await kind.read()
                assert.equal(original, prefix ? THERE.replace('zwaz', prefix) : START)
                await inEditor(name, (ed, ms) => {
                  const send = ed._transportSend
                  window.restoreRelay = () => { ed._transportSend = send }
                  window.pressDelay = null
                  ed._transportSend = (msg, ...args) => {
                    if (msg.type !== 'press-missed' || !msg.at) return send(msg, ...args)
                    const start = performance.now()
                    setTimeout(() => { window.pressDelay = performance.now() - start; send(msg, ...args) }, ms)
                  }
                }, delay)
                await dialogs.tags[1]()
                await shownMask(dialogs.tags[0])
                await click({ x: frame.x + 40, y: frame.y + frame.h - 40 })
                await page.keyboard.type('qwer', { delay: 20 })
                await sleep(1500)
                const elapsed = await page.evaluate(() => window.pressDelay)
                console.log('notification ms', elapsed)
                assert.ok(elapsed >= delay - 1)
                assert.match((await said()).notice, /qwer/)
                assert.equal(await kind.read(), original)
                await disk(original)
              } finally {
                await page.evaluate(() => window.restoreRelay?.())
                await reset()
              }
            })
          }
          continue
        }
        for (const how of ['Escape', 'button', 'notice']) await check('normal input after ' + how, async () => {
          await settled()
          try {
            if (how === 'notice') {
              await inEditor(name, ed => { ed.inputError = 'test' }); await sleep(150)
              await pressNotice(name, '.libre-not-applied uni-button, .libre-not-applied button')
            } else {
              await sheet(); await shownMask('.awd-dlg-mask')
              if (how === 'Escape') await page.keyboard.press('Escape')
              else await page.click('.awd-dlg__cancel')
            }
            await write('zwaz')
            assert.equal(await settledAt(THERE), THERE, JSON.stringify(await said()))
          } finally { await reset() }
        })
        for (const [dialog, gap] of [['tags', 0], ['tags', 0], ['rename', 0], ['tags', 30], ['sheet', 0], ['loading', 0]]) await check('masked ' + dialog + ' gap ' + gap, async () => {
          const [selector, open] = dialogs[dialog]
          await settled()
          try {
            await open(); await shownMask(selector)
            await click({ x: frame.x + 40, y: frame.y + frame.h - 40 })
            if (dialog === 'loading') await page.evaluate(() => window.endLoading())
            if (gap) await sleep(gap)
            await page.keyboard.type('zwaz', { delay: 25 })
            await sleep(1500)
            assert.ok(!await visible(selector))
            const s = await said()
            assert.equal(await kind.read(), START, JSON.stringify(s))
            assert.match(s.notice, /zwaz/)
            assert.doesNotMatch(s.state, /^Saved$/)
            await disk(START)
            const y = target.y + (await place()).y - frame.y
            await page.mouse.move(target.x, y); await page.mouse.down()
            await page.keyboard.press('z'); await page.mouse.up()
            await pressNotice(name, '.libre-not-applied uni-button, .libre-not-applied button')
            await write('waz')
            assert.equal((await said()).notice, '', 'the close button still dismisses the notice')
            assert.equal(await settledAt(WANTED), WANTED, JSON.stringify(await said()))
            await disk(WANTED)
          } finally { await reset() }
        })
        continue
      }

      for (const [menu, [mask, open]] of process.env.LIST_CLICK_FIND ? [] : Object.entries(MENUS)) await check(`${name}, menu open (${menu}), document clicked: typed there, every letter`, async () => {
        await settled()
        try {
          await open(); await sleep(500); assert.ok(await visible(mask), 'the menu is open')
          if (OUT && name === A) await page.screenshot({ path: path.join(OUT, 'menu-' + menu.replace(/\W+/g, '-') + '.png') })
          await click(target); await write('zwaz'); await sleep(600)
          const now = await settledAt(WANTED), s = await said(), why = JSON.stringify({ keyboard: await keyboard(), s })
          assert.equal(now, WANTED, why)
          assert.ok(!await visible(mask), 'the menu is closed'); assert.equal(s.notice + s.dropped, '', 'nothing to tell: ' + why)
        } finally { if (await visible(mask)) await page.evaluate((q) => document.querySelector(q).click(), mask); await reset() }
      })

      // The search box looks 350 ms after the last letter and selects what it finds, in all three kinds of file.
      for (const gap of process.env.LIST_CLICK_FIND === 'replace' ? [] : [100, 200, 250, 300, 355]) await check(`${name}, a letter in the find box, document clicked ${gap} ms later: typed there, every letter`, async () => {
        await settled()
        const find = () => press('.etb-btn[title^="Find"]')
        try {
          await find(); await sleep(300); await press('.etb-find input'); await sleep(200); await page.keyboard.sendCharacter(kind.find || 'F'); await sleep(gap)
          await click(target); await write('zwaz'); await sleep(900)
          const now = await kind.read(), s = await said(); assert.equal(now, WANTED, JSON.stringify({ keyboard: await keyboard(), s }))
        } finally { if (await visible('.etb-find')) { await page.$eval('.etb-find input', (e) => { e.value = ''; e.dispatchEvent(new Event('input', { bubbles: true })) }); await sleep(200); await find() } await sleep(300); await reset() }
      })
      // The engine is busy looking when the document is clicked, and the page is slow to take the keyboard from the canvas.
      if (process.env.LIST_CLICK_FIND !== 'replace') await check(`${name}, the engine still looking, document clicked from the find box: typed there, every letter`, async () => {
        await settled()
        const late = (ms) => inEditor(name, (ed, ms) => { ed.webviewEl.contentWindow.__timersLate = ms }, ms)
        try {
          await press('.etb-btn[title^="Find"]'); await sleep(300); await press('.etb-find input'); await sleep(200); await late(150)
          const at = { x: target.x, y: target.y + (await place()).y - frame.y }
          await inEditor(name, (ed, keyword) => { for (let i = 0; i < 12; i++) ed.executor.executeCommand('find_navigate', { keyword, direction: 'next' }) }, kind.find || 'F')
          await page.mouse.click(at.x, at.y); await write('zwaz'); await sleep(900)
          const now = await kind.read(), s = await said(); assert.equal(now, WANTED, JSON.stringify({ keyboard: await keyboard(), s }))
        } finally { await late(0); if (await visible('.etb-find')) await press('.etb-btn[title^="Find"]'); await sleep(300); await reset() }
      })
      // Replacing ends with the first change selected. Whatever keeps the engine busy, a click made after the button counts last:
      // the same as with all the time in the world between the two.
      const replaceThenType = async (button, ms, gap) => {
        await settled()
        const find = () => press('.etb-btn[title^="Find"]'), BOXES = ['.etb-find .etb-input', '.etb-find .etb-input ~ .etb-input']
        try {
          await find(); await sleep(300)
          await press(BOXES[0] + ' input'); await page.keyboard.sendCharacter(kind.find || 'F')
          await press(BOXES[1] + ' input'); await page.keyboard.sendCharacter('Q'); await sleep(1500)
          const b = await point('.etb-find-b', button), at = { x: target.x, y: target.y + (await place()).y - frame.y }
          if (ms) { await inEditor(name, (ed, ms) => { ed.executor.executeCommand('debug_busy', { ms }, { background: true }) }, ms); await sleep(50) }
          await page.mouse.click(b.x, b.y); await sleep(gap); await page.mouse.click(at.x, at.y); await write('zwaz'); await sleep(3000)
          return { now: await kind.read(), s: await said() }
        } finally {
          if (await visible('.etb-find')) { await page.$$eval('.etb-find input', (els) => els.forEach((e) => { e.value = ''; e.dispatchEvent(new Event('input', { bubbles: true })) })); await sleep(200); await find() }
          await sleep(300); await reset()
        }
      }
      for (const button of name === A ? ['Replace all'] : ['Replace', 'Replace all']) {
        let slow
        await check(`${name}, "${button}", document clicked 3 s later: replaced, and typed there`, async () => { slow = (await replaceThenType(button, 0, 3000)).now; assert.ok(slow.includes('Q') && slow !== WANTED, slow.slice(0, 400)) })
        for (const [ms, gap] of [[0, 0], [0, 100], [1000, 0], [1000, 100], [1000, 300]]) await check(`${name}, "${button}"${ms ? ' while the engine is busy' : ''}, document clicked ${gap} ms later: replaced, and typed there`, async () => {
          const { now, s } = await replaceThenType(button, ms, gap)
          // a click that gets there before the replacing is done goes to the text as it was then: changes before it on the line move it
          const sooner = name === A && !gap ? WANTED.replace(/f/gi, '$&Q') : slow
          if (now !== sooner) assert.equal(now, slow, JSON.stringify({ keyboard: await keyboard(), s }))
          assert.equal(s.notice + s.dropped, '', 'nothing to tell')
        })
      }
      if (name === 'slides.pptx') await known(`${name}, "Replace all" undone, typed in another box: the title stays as it was`, async () => {
        await settled()
        try {
          await inEditor(name, async (ed, find) => { await ed.executor.executeCommand('find_replace', { findText: find, replaceText: 'Q', replaceAll: true }); await ed.executor.executeCommand('undo', {}) }, kind.find)
          assert.equal(await kind.read(), START, 'undone')
          await sleep(900); await click(first); await sleep(900); await click(target); await write('zwaz')
          assert.equal(await settledAt(WANTED), WANTED, 'after typing')
        } finally { await reset() }
      })
      if (process.env.LIST_CLICK_FIND) continue

      // The engine's own right-button menu, drawn in the document itself: the click next to it is taken by the menu alone.
      // Keep it right behind "Replace all" undone: with every restored place still selected the click counts for nothing in Word.
      await check(`${name}, the document's own right-button menu open, document clicked: typed there, every letter`, async () => {
        await settled()
        let closed = false
        try {
          await page.mouse.click(first.x, first.y, { button: 'right' }); await sleep(900)
          if (OUT) await page.screenshot({ path: path.join(OUT, `engine-menu-${name}.png`) })
          await click(target); await write('zwaz'); await sleep(1500)
          const now = await settledAt(WANTED), s = await said(), why = JSON.stringify({ keyboard: await keyboard(), s })
          assert.equal(now, WANTED, why); assert.equal(s.notice + s.dropped, '', 'nothing to tell: ' + why)
          closed = true
        } finally { if (!closed) { await page.keyboard.press('Escape'); await sleep(300) } await reset() } // Esc with no menu open moves the sheet inside the editor
      })

      // What is typed with the menu open, or after Esc, is not the document's.
      await check(`${name}, menu open: the keyboard is the menu's, and the button's after Esc`, async () => {
        await settled()
        try {
          await press('.tabs-plus'); await sleep(400); await page.keyboard.press('ArrowDown'); await page.keyboard.type('zwaz', { delay: 40 }); await sleep(800)
          assert.ok(await visible('.tabs-plus-mask'), 'still open'); assert.equal(await kind.read(), START)
          await page.keyboard.press('Escape'); await sleep(400); assert.ok(!await visible('.tabs-plus-mask'), 'closed')
          assert.match(await keyboard(), /tabs-plus/, 'the button has the keyboard again')
          await page.keyboard.type('zwaz', { delay: 40 }); await sleep(1400)
          assert.equal(await kind.read(), START); const s = await said(); assert.equal(s.notice + s.dropped, '')
        } finally { await reset() }
      })

      // A dialog in front of the document: the click on its dark part closes it and is not the document's.
      const DIALOGS = {
        'tags': ['.awd-dialog-mask', () => vm((v) => { v.$refs.fileTree.showTagManager = true })],
        'rename': ['.dialog-overlay', () => vm((v) => { v.$refs.fileTree.showRenameDialog = true })],
      }
      // typed at once (0 ms) the first letters can be ahead of the word that the dialog took the click
      for (const [dialog, gap] of [['tags', 100], ['rename', 100], ['tags', 0], ['tags', 0], ['rename', 0], ['tags', 30]]) await check(`${name}, dark part of a dialog clicked (${dialog}), typed ${gap} ms later: nothing written, all four letters named, and a click on the document ends it`, async () => {
        const [mask, open] = DIALOGS[dialog]
        await settled(); await press('.explorer-search-toggle'); await sleep(500); await press('.explorer-search-toggle'); await sleep(300)
        try {
          await open(); await sleep(600); assert.ok(await visible(mask), 'the dialog is open')
          await click({ x: frame.x + 40, y: frame.y + frame.h - 40 }); if (gap) await sleep(gap)
          await page.keyboard.type('zwaz', { delay: gap === 100 ? 50 : 25 }); await sleep(2500); assert.ok(!await visible(mask), 'the dialog is closed')
          const s = await said(), why = JSON.stringify({ keyboard: await keyboard(), s })
          assert.equal(await kind.read(), START, 'nothing written: ' + why)
          assert.match(s.notice, /zwaz/, why); assert.doesNotMatch(s.state, /^Saved$/, why)
          await inEditor(name, (ed) => { ed.closeInputError(); ed.engineDroppedText = '' })
          await click(first); await sleep(900); await click(target); await write('zwaz')
          assert.equal(await kind.read(), WANTED, 'typing works again: ' + JSON.stringify(await said()))
        } finally { await reset() }
      })
      await check(`${name}, dark part of a dialog clicked, then the chat box: the chat box gets it, nothing is told`, async () => {
        await settled()
        try {
          await DIALOGS.tags[1](); await sleep(600); await click({ x: frame.x + 40, y: frame.y + frame.h - 40 }); await sleep(200)
          await press('.chat-input-rich'); await page.keyboard.type('hello', { delay: 40 }); await sleep(1400)
          assert.match(await page.$eval('.chat-input-rich', (e) => e.innerText), /hello/); assert.equal(await kind.read(), START)
          const s = await said(); assert.equal(s.notice + s.dropped, '')
        } finally { await page.$eval('.chat-input-rich', (e) => { e.innerHTML = ''; e.dispatchEvent(new Event('input', { bubbles: true })) }); await reset() }
      })
    }
  }
  const notices = (name, on) => page.evaluate((n, patch) => {
    Object.assign(Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n), patch)
  }, name, { inputError: on ? 'made-up notice' : '', diskConflictCopyName: on ? 'made-up copy' : '' })
  const pressNotice = async (name, selector) => {
    const at = await page.evaluate((n, s) => {
      const b = Object.values(window.__checkbaActiveOverviewVm._libreRefs).find((e) => e?.file?.name === n).$el.querySelector(s)?.getBoundingClientRect()
      return b && { x: b.x + b.width / 2, y: b.y + b.height / 2 }
    }, name, selector)
    assert.ok(at, `on screen: ${selector}`)
    await page.mouse.click(at.x, at.y)
  }
  if (process.env.LIST_CLICK_ONLY === 'details') {
    for (const [file, late] of [[B, 0], [A, 420]]) await check(`Details between two clicks on the same tracked cell, first click delayed ${late} ms: no deletion, undo and reopen`, async () => {
      if (file !== B) { await clickRow(file); await opened(file); await sleep(800) }
      await notices(file, true); await sleep(400)
      const editor = await page.evaluateHandle(n => Object.values(window.__checkbaActiveOverviewVm._libreRefs).find(e => e?.file?.name === n), file)
      const frame = await (await editor.getProperty('webviewEl')).asElement().contentFrame()
      const run = (a, p = {}) => editor.evaluate((ed, a, p) => ed.executor.executeCommand(a, p), a, p)
      const cell = async () => (await run('table_read', { tableIndex: 0 })).cells[1][1]
      await run('set_track_changes', { enabled: false, on: false })
      await run('ui_command', { name: 'select_all' })
      await run('replace_selection', { text: 'Tracked amounts\n' })
      await run('insert_table', { rows: [['item', 'sum'], ['last', '200']] })
      await run('set_track_changes', { enabled: true, on: true })
      const found = await run('find_text_locations', { keyword: '200' })
      await run('set_selection', { anchor: found.matches[0].anchorId })
      const caret = (await run('get_cursor_rect')).nativeCaret
      await run('clear_anchors')
      const rect = await (await frame.$('#qtcanvas')).boundingBox()
      const scale = rect.width / caret.frameWidth
      const x = rect.x + caret.x * scale + 12
      const y = rect.y + Math.max(0, rect.height - caret.frameHeight * scale) + (caret.y + caret.height / 2) * scale
      const click = () => page.mouse.click(x, y, { delay: 30 })
      await click(); await sleep(700); await page.keyboard.press('End'); await sleep(200)
      await page.keyboard.type('previous', { delay: 40 }); await sleep(1000)
      const before = await cell()
      assert.equal(before, '200previous')
      await frame.evaluate(ms => { window.__qtLate = ms }, late)
      await click(); await frame.evaluate(() => { window.__qtLate = 0 })
      await sleep(200); await pressNotice(file, '.enr-toggle'); await sleep(30)
      assert.ok(await page.$('.enr-body.is-panel'))
      await click(); await sleep(80); await page.keyboard.type('grem', { delay: 16 }); await sleep(1300)
      const after = await cell()
      const name = `tracked-copy-${late}.docx`
      const bytes = await editor.evaluate(async (ed, name) => Array.from((await ed.executor.executeCommand('export_document', { name })).bytes), name)
      if (OUT) fs.writeFileSync(path.join(OUT, name), Uint8Array.from(bytes))
      const copy = OUT ? fs.readFileSync(path.join(OUT, name)) : Uint8Array.from(bytes)
      const xml = await (await JSZip.loadAsync(copy)).file('word/document.xml').async('string')
      console.log('tracked cell', before, after, xml.match(/<w:delText[^>]*>[^<]*/g))
      assert.equal(after.replace('grem', ''), before)
      assert.match(after, /grem/)
      assert.ok(xml.includes('<w:ins ')); assert.ok(!xml.includes('<w:delText'))
      for (let i = 0; i < 4 && await cell() !== before; i++) await run('undo')
      assert.equal(await cell(), before)
      assert.ok((await run('load_document', { name, bytes: Array.from(copy) })).success); await sleep(1000)
      assert.equal(await cell(), after)
    })
    await browser.close(); process.exit(failures.length ? 1 : 0)
  }
  if (/^(owner|menus|masks|delayed-masks)$/.test(process.env.LIST_CLICK_ONLY || '')) {
    await (masksOnly || process.env.LIST_CLICK_ONLY === 'menus' ? menus() : whoseKey())
    console.log(failures.length ? `${failures.length} FAILED: ${failures.join(' | ')}` : 'PASS' + (notFixed.length ? `, ${notFixed.length} known and not fixed` : ''))
    await browser.close(); process.exit(failures.length ? 1 : 0)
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
  await clickRow(A); await opened(A); await sleep(700)
  await menus()
  await clickRow(A); await opened(A); await sleep(700)
  await whoseKey()
  }
  if (!masksOnly) await retrySheet()
  console.log(failures.length ? `${failures.length} FAILED: ${failures.join(' | ')}` : 'PASS' + (notFixed.length ? `, ${notFixed.length} known and not fixed` : ''))
} finally {
  await browser.close()
  await new Promise((done) => server.close(done))
}
process.exit(failures.length ? 1 : 0)
