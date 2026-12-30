// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real headless Chromium same-origin <iframe> verification for dev-board#3089.
// Covers real Chromium iframe window-blur behavior that JSDOM cannot simulate:
//   1) Moving focus into an editor iframe fires host `window` blur while document.hasFocus() stays true;
//      this must NOT set pending-foreground-handoff or steal focus back when user clicks chat/button/text.
//   2) Real mouse tab switch A -> B + 400ms/0ms delay + typing delivers all text into B, zero into A.
//   3) Script switch A -> B + 0/50/400/1000ms delay + typing delivers all text into B, zero into A.
//   4) Closing semantic writing panel with Esc returns focus to the document input and accepts typing.

import assert from 'node:assert/strict'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { launchBrowser, loadPuppeteer } from './_boot.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const FRONTEND = path.resolve(here, '../..')
const read = (p) => fs.readFileSync(path.join(FRONTEND, 'src', p), 'utf8')
const esbuild = (await import(path.join(FRONTEND, 'node_modules/esbuild/lib/main.js'))).default

const bundleIife = async (entry, globalName) => (await esbuild.build({
  entryPoints: [path.join(FRONTEND, 'src', entry)],
  bundle: true,
  format: 'iife',
  globalName,
  write: false,
  alias: { '@': path.join(FRONTEND, 'src') },
  loader: { '.svg': 'text', '.css': 'text' },
})).outputFiles[0].text

const HO = await bundleIife('utils/editorInputHandoff.js', 'H')
const OV = await bundleIife('composables/zetaOfficeImeOverlay.js', 'O')
const SW = await bundleIife('composables/semanticWritingPanel.js', 'SW')

const EM = read('zetaoffice/editor-main.js')
const a0 = EM.indexOf("let editorActive = q.get('active')")
const a1 = EM.indexOf('// The app locale', a0)
const s0 = EM.indexOf("if (msg.type === 'set-active')")
const s1 = EM.indexOf("if (msg.type === 'paint-sync')", s0)

const guestHtml = `<!doctype html><html><body style="margin:0">
<canvas id="qtcanvas" tabindex="0" width="500" height="300" style="background:#eee"></canvas>
<script>${OV}</script>
<script>${SW}</script>
<script>
const q = new URLSearchParams('active=0')
const hostTransport = { send: (m) => parent.postMessage(m, '*') }
window.typed = []
${EM.slice(a0, a1)}
let activeOverlay = O.attachImeOverlay({
  canvas: document.getElementById('qtcanvas'),
  commit: (t) => { window.typed.push(t); return { success: true } },
  initialActive: false,
  onActiveRecovered() { editorActive = true },
})
window.__overlay = activeOverlay
window.__guestSubs = []
SW.attachSemanticWritingPanel({
  canvas: document.getElementById('qtcanvas'),
  input: activeOverlay.element,
  focus: activeOverlay.focus,
  language: 'zh-CN',
  transport: { send() {}, subscribe(fn) { window.__guestSubs.push(fn); return () => {} } },
})
window.__pushGuestPanel = (m) => window.__guestSubs.forEach((fn) => fn(m))
window.addEventListener('message', (ev) => {
  const msg = ev.data
  if (!msg || msg.__lo !== 'lo-relay') return
  ;(function () { ${EM.slice(s0, s1)} })()
})
</script></body></html>`

const V = read('components/LibreOfficeEditor.vue')
const vueBody = V.slice(V.indexOf('<script>') + 8, V.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '')
  .replace(/export default \{/, 'return {')
const envNames = [
  'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'uni', 'STATUS_OPEN_FAILED',
  'nextInputSwitchEpoch', 'nowWallMs', 'isExternalInteractiveFocus', 'createTabInputHandoff',
]

const hostHtml = `<!doctype html><html><body>
<div id="tA" style="display:inline-block;padding:8px 16px;background:#ddd">A</div>
<div id="tB" style="display:inline-block;padding:8px 16px;background:#ddd">B</div>
<p id="msg">assistant reply text to copy</p>
<button id="btn" type="button">ToolbarBtn</button>
<input id="chat" />
<div id="main" style="position:relative;height:320px"></div>
<script>${HO}</script>
<script>function makeComponent({${envNames.join(',')}}){\n${vueBody}\n}</script>
<script>
const S = window.S = { eds: {}, cur: null, toasts: [] }
const uni = { showToast: (o) => S.toasts.push(o.title), $emit() {}, $on() {}, $off() {} }
const opt = makeComponent({
  uni,
  STATUS_OPEN_FAILED: 'openFailed',
  nextInputSwitchEpoch: H.nextInputSwitchEpoch,
  nowWallMs: H.nowWallMs,
  isExternalInteractiveFocus: H.isInteractiveFocusOutsideEditor,
  createTabInputHandoff: H.createTabInputHandoff,
})
for (const id of ['A', 'B']) {
  const pane = document.createElement('div')
  pane.style.cssText = 'position:absolute;inset:0;visibility:hidden'
  document.getElementById('main').append(pane)
  const fr = document.createElement('iframe')
  fr.style.cssText = 'width:520px;height:310px;border:0'
  fr.src = '/guest'
  pane.append(fr)
  const vm = {
    file: { id, name: id + '.docx' },
    active: false, ready: true, loadingOverlayVisible: false, docLoadFailed: false, noWebGL: false,
    statusKey: 'ready', docKind: 'writer', canWrite: true, formatReadOnly: false, paneFocused: true,
    inputError: '', inputErrorTitle: '', webviewEl: fr, $el: pane, $refs: {}, $emit() {},
    $t: (k) => k, $nextTick: (f) => Promise.resolve().then(f), _activeEpoch: 0,
  }
  for (const [k, f] of Object.entries(opt.methods)) vm[k] = f.bind(vm)
  vm.executor = { executeCommand: async (a, p) => { fr.contentWindow.typed.push(p?.text ?? a); return { success: true } } }
  vm._inputHandoff = H.createTabInputHandoff({ onDropped: (i) => vm.notifyDroppedHandoffInput(i) })
  const send = (m) => fr.contentWindow.postMessage(m, '*')
  vm.subscribeHostEvents({
    send,
    subscribe: (h) => {
      window.addEventListener('message', (e) => { if (e.source === fr.contentWindow) h(e.data) })
      return () => {}
    },
  })
  window.addEventListener('keydown', (e) => vm.handleHostPageKeyDown(e), true)
  if (vm.onHostWindowFocus) window.addEventListener('focus', () => vm.onHostWindowFocus())
  if (vm.onHostWindowBlur) window.addEventListener('blur', () => vm.onHostWindowBlur())
  S.eds[id] = { vm, fr, pane }
}
S.go = (id) => {
  const prev = S.cur
  if (prev === id) return
  S.cur = id
  for (const k in S.eds) S.eds[k].vm.active = (k === id)
  if (prev) S.eds[prev].vm.onActiveStateChanged(false)
  S.eds[id].vm.onActiveStateChanged(true)
  Promise.resolve().then(() => {
    for (const k in S.eds) S.eds[k].pane.style.visibility = (k === id ? 'visible' : 'hidden')
  })
}
document.getElementById('tA').onclick = () => S.go('A')
document.getElementById('tB').onclick = () => S.go('B')
S.clear = () => { for (const k in S.eds) S.eds[k].fr.contentWindow.typed.length = 0; S.toasts.length = 0 }
S.state = () => {
  const a = document.activeElement
  const v = S.eds[S.cur].vm
  const hs = v._inputHandoff.getState()
  return {
    focus: a ? (a.id || a.tagName) : null,
    hostHasFocus: document.hasFocus(),
    pendingFg: !!v._pendingForegroundHandoff,
    armed: hs.armed,
    pending: hs.pendingCount,
    A: S.eds.A.fr.contentWindow.typed.join(''),
    B: S.eds.B.fr.contentWindow.typed.join(''),
    chat: document.getElementById('chat').value,
    toasts: [...S.toasts],
  }
}
</script></body></html>`

const srv = http.createServer((req, res) => {
  res.setHeader('content-type', 'text/html;charset=utf-8')
  res.setHeader('connection', 'close')
  res.end(req.url === '/guest' ? guestHtml : hostHtml)
}).listen(0, '127.0.0.1')
await new Promise((r) => srv.on('listening', r))

const puppeteer = await loadPuppeteer()
const br = await launchBrowser(puppeteer, {
  args: ['--use-mock-keychain', '--password-store=basic', '--no-sandbox'],
})
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
try {
  const page = await br.newPage()
  await page.setViewport({ width: 900, height: 700 })
  const pageErrors = []
  page.on('pageerror', (e) => pageErrors.push(e.message))
  await page.goto('http://127.0.0.1:' + srv.address().port, { waitUntil: 'domcontentloaded' })
  await sleep(300)

  // 1) Open A by mouse click: iframe focuses cleanly, pendingFg stays false, armed disarms, typing enters A
  await page.click('#tA')
  await sleep(350)
  const sOpen = await page.evaluate(() => S.state())
  assert.equal(sOpen.focus, 'IFRAME', `open A should focus iframe, got ${JSON.stringify(sOpen)}`)
  assert.equal(sOpen.pendingFg, false, `focusing iframe must NOT set pendingForegroundHandoff: ${JSON.stringify(sOpen)}`)
  assert.equal(sOpen.armed, false, `handoff must disarm after iframe focus: ${JSON.stringify(sOpen)}`)
  await page.keyboard.type('one', { delay: 15 })
  await sleep(120)
  assert.equal((await page.evaluate(() => S.state())).A, 'one')
  await page.evaluate(() => S.clear())

  // 2) Script switch A -> B across 0/50/400/1000ms: all text lands in B, zero in A
  for (const d of [400, 0, 50, 1000]) {
    await page.evaluate(() => S.go('B'))
    if (d > 0) await sleep(d)
    await page.keyboard.type('hello', { delay: 15 })
    await sleep(350)
    const st = await page.evaluate(() => S.state())
    assert.equal(st.A, '', `script A->B +${d}ms must not write to A: ${JSON.stringify(st)}`)
    assert.equal(st.B, 'hello', `script A->B +${d}ms must write 'hello' to B: ${JSON.stringify(st)}`)
    await page.evaluate(() => S.clear())
    await page.evaluate(() => S.go('A'))
    await sleep(250)
    await page.evaluate(() => S.clear())
  }

  // 3) Real mouse tab switch A -> B at 0, 50, 400, 1000ms: all text lands in B, zero in A
  for (const d of [400, 0, 50, 1000]) {
    await page.click('#tB')
    if (d > 0) await sleep(d)
    await page.keyboard.type('hello', { delay: 15 })
    await sleep(350)
    const st = await page.evaluate(() => S.state())
    assert.equal(st.A, '', `mouse A->B +${d}ms must not write to A: ${JSON.stringify(st)}`)
    assert.equal(st.B, 'hello', `mouse A->B +${d}ms must write 'hello' to B: ${JSON.stringify(st)}`)
    await page.evaluate(() => S.clear())
    await page.click('#tA')
    await sleep(250)
    await page.evaluate(() => S.clear())
  }

  // 4) From focused editor A, clicking #chat, #btn, or #msg must NEVER get focus stolen back to editor
  await page.mouse.click(200, 300)
  await sleep(150)
  await page.evaluate(() => S.clear())
  await page.click('#chat')
  await sleep(150)
  await page.keyboard.type('zz', { delay: 15 })
  await sleep(150)
  const stChat = await page.evaluate(() => S.state())
  assert.equal(stChat.focus, 'chat', `clicking #chat must keep focus on #chat: ${JSON.stringify(stChat)}`)
  assert.equal(stChat.chat, 'zz', `typing in #chat must enter #chat: ${JSON.stringify(stChat)}`)
  assert.equal(stChat.A, '', `typing in #chat must NOT leak into doc A: ${JSON.stringify(stChat)}`)

  await page.mouse.click(200, 300)
  await sleep(150)
  await page.click('#btn')
  await sleep(150)
  const stBtn = await page.evaluate(() => S.state())
  assert.equal(stBtn.focus, 'btn', `clicking #btn must keep focus on #btn: ${JSON.stringify(stBtn)}`)

  await page.mouse.click(200, 300)
  await sleep(150)
  await page.click('#msg')
  await sleep(150)
  const stMsg = await page.evaluate(() => S.state())
  assert.notEqual(stMsg.focus, 'IFRAME', `clicking host text #msg must NOT snap focus back to iframe: ${JSON.stringify(stMsg)}`)

  // 5) Backgrounded window during switch (real second tab via bringToFront -> visibilityState='hidden', hasFocus=false)
  //    -> silent, does not steal on return -> first key triggers handoff into B
  const otherPage = await br.newPage()
  await otherPage.bringToFront()
  await sleep(250)
  await page.evaluate(() => {
    S.clear()
    if (document.activeElement && document.activeElement.blur) document.activeElement.blur()
    S.go('B')
  })
  await sleep(300)
  const stBg = await page.evaluate(() => S.state())
  assert.equal(stBg.armed, true, `background switch must keep handoff armed: ${JSON.stringify(stBg)}`)
  assert.equal(stBg.toasts.length, 0, `background switch must be silent: ${JSON.stringify(stBg)}`)
  await page.bringToFront()
  await sleep(250)
  const stAfterFg = await page.evaluate(() => S.state())
  assert.notEqual(stAfterFg.focus, 'IFRAME', `returning to foreground must NOT proactively steal focus: ${JSON.stringify(stAfterFg)}`)
  // First key on BODY triggers handoff delivery and focuses B
  await page.keyboard.type('fg', { delay: 15 })
  await sleep(250)
  const stFg = await page.evaluate(() => S.state())
  assert.equal(stFg.B, 'fg', `typing after returning from background must deliver 'fg' into B: ${JSON.stringify(stFg)}`)
  assert.equal(stFg.A, '', `typing after returning from background must not leak into A: ${JSON.stringify(stFg)}`)
  assert.equal(stFg.focus, 'IFRAME', `first key after foreground return must hand focus to B: ${JSON.stringify(stFg)}`)
  await otherPage.close()
  await page.click('#tA')
  await sleep(250)

  // 6) Semantic writing panel Esc returns focus to document input and accepts typing
  await page.mouse.click(200, 300)
  await sleep(150)
  await page.evaluate(() => {
    S.clear()
    const cw = S.eds.A.fr.contentWindow
    cw.__pushGuestPanel({ __lo: 'lo-relay', type: 'writing-config', config: { writable: true, session: 's', semantic: {} }, writable: true, session: 's' })
    cw.__pushGuestPanel({ __lo: 'lo-relay', type: 'semantic-writing-panel', open: true })
  })
  await sleep(150)
  await page.evaluate(() => {
    const cd = S.eds.A.fr.contentDocument
    const sel = cd.querySelector('.awd-semantic select')
    sel && sel.focus()
  })
  await page.keyboard.press('Escape')
  await sleep(150)
  await page.keyboard.type('xy', { delay: 15 })
  await sleep(150)
  const stEsc = await page.evaluate(() => S.state())
  assert.equal(stEsc.A, 'xy', `typing after Esc on semantic panel must enter doc A: ${JSON.stringify(stEsc)}`)

  assert.deepEqual(pageErrors, [], `unexpected page errors: ${pageErrors.join('; ')}`)
  console.log('PASS: tab-switch-iframe-focus (real headless Chromium same-origin iframes)')
} finally {
  await br.close().catch(() => {})
  srv.closeAllConnections?.()
  srv.close()
}
