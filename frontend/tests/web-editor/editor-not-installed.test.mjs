// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1940：Web 版没装浏览器编辑器时（dev server / 只部署了 h5 的站点），探测不许误报，
// 预览页要直说「只能预览」；卸载后的预览不许再调 this.$t。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const PREVIEW = readFileSync(new URL('../../src/components/FilePreview.vue', import.meta.url), 'utf8')
const EDITOR_HTML = readFileSync(new URL('../../src/zetaoffice/editor.html', import.meta.url), 'utf8')
const APP_INDEX = readFileSync(new URL('../../index.html', import.meta.url), 'utf8')
const between = (src, a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert.ok(i >= 0 && j > i, a); return src.slice(i, j) }

const reply = (body, type, status = 200) => new Response(body, { status, headers: { 'content-type': type } })
const html = (body) => reply(body, 'text/html')

let seq = 0
// 结论：true（装了）/ false（没装）/ 'unknown'（isAvailable reject：说不准）
const verdict = (host) => host.zetaoffice.isAvailable().then((ok) => ok, () => 'unknown')
async function probe(respond) {
  const asked = []
  globalThis.fetch = async (url, opts = {}) => {
    asked.push(`${opts.method || 'GET'} ${url.split('?')[0]}${opts.headers?.Range ? ' ' + opts.headers.Range : ''}`)
    return respond(url, opts)
  }
  const { host } = await import(`../../src/services/host.js?case=${++seq}`)
  return { host, asked, ok: await verdict(host) }
}
const installed = (page = EDITOR_HTML) => (url, opts) => {
  if (url.includes('editor.html')) return html(page)
  // 只认 GET：HEAD 一律 405，模拟只放行 GET 的网关
  return (opts.method || 'GET') === 'GET' ? reply('x', 'application/javascript', 206) : reply('', 'text/plain', 405)
}

test('dev server 对 editor.html 回应用首页（200）：判为没装', async () => {
  assert.equal((await probe(() => html(APP_INDEX))).ok, false)
})

test('编辑器页 404：判为没装', async () => {
  assert.equal((await probe(() => reply('', 'text/plain', 404))).ok, false)
})

test('编辑器页在、引擎没下载（引擎路径回首页或 404/410）：判为没装', async () => {
  for (const missing of [() => html(APP_INDEX), () => reply('', 'text/plain', 404), () => reply('', 'text/plain', 410)]) {
    const r = await probe((url) => url.includes('editor.html') ? html(EDITOR_HTML) : missing())
    assert.equal(r.ok, false)
    assert.deepEqual(r.asked, ['GET /zetaoffice/editor.html', 'GET /zetaoffice/lowa/soffice.js bytes=0-0'])
  }
})

test('编辑器页和引擎都在：判为已装；引擎只用 GET（网关对 HEAD 回 405 也不影响）', async () => {
  const r = await probe(installed())
  assert.equal(r.ok, true)
  assert.ok(r.asked.every((line) => line.startsWith('GET ')), r.asked.join(','))
  assert.equal((await probe((url) => url.includes('editor.html') ? html(EDITOR_HTML) : reply('', 'application/javascript'))).ok, true)
})

test('画布 id 的引号/空格写法不同也认得', async () => {
  for (const variant of ['id=qtcanvas', "id='qtcanvas'", 'id = "qtcanvas"', 'ID="qtcanvas"']) {
    const page = EDITOR_HTML.replace(/id="qtcanvas"/g, variant)
    assert.ok(page.includes(variant), variant)
    assert.equal((await probe(installed(page))).ok, true, variant)
  }
  // 相近但不是这个 id 的不算装了；它也不是本应用首页，所以是说不准
  assert.equal((await probe(installed('<div id="qtcanvas-wrap"></div>'))).ok, 'unknown')
})

test('5xx / 429：说不准，不判没装、不缓存，恢复后重探为已装', async () => {
  for (const [where, status] of [['editor.html', 503], ['editor.html', 502], ['soffice.js', 429], ['soffice.js', 500], ['soffice.js', 403]]) {
    let broken = true
    const healthy = installed()
    const r = await probe((url, opts) => broken && url.includes(where) ? reply('busy', 'text/plain', status) : healthy(url, opts))
    assert.equal(r.ok, 'unknown', `${where} ${status}`)
    broken = false
    assert.equal(await verdict(r.host), true, `${where} ${status} 恢复后`)
  }
})

test('请求本身失败（断网）：说不准，不缓存，下次重探', async () => {
  let down = true
  const healthy = installed()
  const r = await probe((url, opts) => {
    if (down) throw new TypeError('offline')
    return healthy(url, opts)
  })
  assert.equal(r.ok, 'unknown')
  down = false
  assert.equal(await verdict(r.host), true)
})

test('响应迟迟不来：超时后判说不准，并且之后能重探', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let hang = true
  const healthy = installed()
  globalThis.fetch = (url, opts = {}) => hang
    ? new Promise((_, reject) => opts.signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError'))))
    : Promise.resolve(healthy(url, opts))
  const { host } = await import(`../../src/services/host.js?case=${++seq}`)
  const pending = verdict(host)
  t.mock.timers.tick(8000)
  assert.equal(await pending, 'unknown')
  hang = false
  assert.equal(await verdict(host), true)
})

test('没装的结论只缓存 60 秒：期间不重复请求，过期后重探，站点恢复了就判已装', async (t) => {
  t.mock.timers.enable({ apis: ['Date'], now: 1_000_000 })
  let missing = true
  const healthy = installed()
  const r = await probe((url, opts) => missing ? reply('', 'text/plain', 404) : healthy(url, opts))
  assert.equal(r.ok, false)
  t.mock.timers.tick(59_000)
  assert.equal(await verdict(r.host), false)
  assert.equal(r.asked.length, 1, '60 秒内不重探')
  missing = false
  t.mock.timers.tick(1_000)
  assert.equal(await verdict(r.host), true, '过期后重探')
  assert.equal(r.asked.length, 3)
  // 判为已装的结论一直有效
  t.mock.timers.tick(600_000)
  assert.equal(await verdict(r.host), true)
  assert.equal(r.asked.length, 3)
})

test('认不出是本应用首页的 HTML（登录页、维护页、网关错误页）：说不准，不判没装', async () => {
  const pages = ['<html><body><form action="/login">登录</form></body></html>', '<!doctype html><h1>502 Bad Gateway</h1>', '<html><title>Maintenance</title></html>']
  for (const page of pages) {
    assert.equal((await probe(() => html(page))).ok, 'unknown', 'editor.html → ' + page)
    assert.equal((await probe((url) => url.includes('editor.html') ? html(EDITOR_HTML) : html(page))).ok, 'unknown', 'soffice.js → ' + page)
  }
  // 本应用首页（dev server / SPA 回退）才算没装
  assert.match(APP_INDEX, /<div id="app">/)
  assert.equal((await probe(() => html(APP_INDEX))).ok, false)
  assert.equal((await probe(() => html('<!doctype html><div id=app></div><script src="/assets/index-abc.js"></script>'))).ok, false, '构建后压缩过的首页')
})

test('预览还在渲染时组件被卸载（this.$t 已删除）：安静收场，不抛错', async () => {
  const errors = []
  const body = between(PREVIEW, '    async renderDocx() {', '    // 演示文稿只读预览（O13）')
  const { renderDocx } = new Function('console', `return ({${body}})`)({ error: (...a) => errors.push(a.map(String).join(' ')) })
  const unmount = between(PREVIEW, '  beforeUnmount() {', "    if (this._pdfViewerAck)")
  const { beforeUnmount } = new Function(`return ({${unmount} }})`)()
  const vm = { $refs: {}, $nextTick: async () => {}, $t: (k) => k }
  // vue-i18n（legacy 模式）在卸载时删掉实例上的 $t
  vm.fetchAuthedBlob = async () => { beforeUnmount.call(vm); delete vm.$t; return new Blob([]) }
  await renderDocx.call(vm)
  assert.deepEqual(errors, [])
})

function missingCheck({ desktop = false, portal = false, available, unknown = false }) {
  const body = between(PREVIEW, '    async checkEditorMissing() {', '    openDesktopDownload() {')
  const { checkEditorMissing } = new Function('IS_H5', 'isDesktopHost', 'isClientPortalBuild', 'host', `return ({${body}})`)(
    true, () => desktop, () => portal, { zetaoffice: { isAvailable: async () => { if (unknown) throw new Error('503'); return available } } })
  const vm = { editorMissing: false }
  return checkEditorMissing.call(vm).then(() => vm.editorMissing)
}

test('提示只在 Web 版且没装编辑器时出现', async () => {
  assert.equal(await missingCheck({ available: false }), true)
  assert.equal(await missingCheck({ available: true }), false)
  assert.equal(await missingCheck({ available: false, desktop: true }), false)
  assert.equal(await missingCheck({ available: false, portal: true }), false)
  assert.equal(await missingCheck({ unknown: true }), false, '探测说不准时不提示没装')
  assert.match(PREVIEW, /v-if="editorMissing && isOffice" class="preview-no-editor"/)
  assert.match(PREVIEW, /this\.checkEditorMissing\(\)/)
})

// fetchAuthedBlob 的真实 XHR 回调：卸载后（$t 已删）请求失败或被中止，Promise 也必须落定，回调不许抛错
function blobFetcher() {
  const xhrs = []
  class FakeXhr {
    constructor() { xhrs.push(this); this.aborted = false }
    open() {}
    setRequestHeader() {}
    send() {}
    abort() { this.aborted = true; this.onabort?.() }
  }
  const body = between(PREVIEW, '    fetchAuthedBlob() {', '    // Word 文档零配置只读渲染')
  const { fetchAuthedBlob } = new Function('XMLHttpRequest', 'getAuthHeaders', `return ({${body}})`)(FakeXhr, () => ({ 'X-Session-Id': 's' }))
  const unmount = between(PREVIEW, '  beforeUnmount() {', '    if (this._pdfViewerAck)')
  const { beforeUnmount } = new Function(`return ({${unmount} }})`)()
  const vm = { fileUrl: '/api/files/1/download', $t: (k) => k }
  const unmountNow = () => { beforeUnmount.call(vm); delete vm.$t }
  return { vm, xhrs, fetch: () => fetchAuthedBlob.call(vm), unmountNow }
}
const settledWithin = (promise, ms = 200) => Promise.race([
  promise.then(() => 'resolved', (e) => 'rejected:' + e.message),
  new Promise((r) => setTimeout(() => r('pending'), ms)),
])

test('Word/PPT 下载中组件被卸载：请求被中止，Promise 落定', async () => {
  const f = blobFetcher()
  const pending = f.fetch()
  f.unmountNow()
  assert.equal(f.xhrs[0].aborted, true, '卸载时要 abort 进行中的下载')
  assert.match(await settledWithin(pending), /^rejected:/)
  assert.equal(f.vm._blobXhrs.size, 0)
})

test('卸载后下载才报网络错误：回调不碰 this.$t，Promise 照样落定', async () => {
  const f = blobFetcher()
  const pending = f.fetch()
  const xhr = f.xhrs[0]
  delete f.vm.$t // vue-i18n 卸载时删掉 $t（不经 beforeUnmount，模拟 abort 没拦住的晚到错误）
  assert.doesNotThrow(() => xhr.onerror())
  assert.equal(await settledWithin(pending), 'rejected:common.networkError')
})

test('「下载桌面版」「安装指南」两个链接可用键盘（Enter / 空格）触发', () => {
  for (const handler of ['openDesktopDownload', 'openEditorGuide']) {
    const tag = PREVIEW.match(new RegExp(`<text class="preview-no-editor-link"[^>]*@tap="${handler}"[^>]*>`))
    assert.ok(tag, handler)
    assert.match(tag[0], new RegExp(`@keydown\\.enter\\.prevent="${handler}"`))
    assert.match(tag[0], new RegExp(`@keydown\\.space\\.prevent="${handler}"`))
  }
})
