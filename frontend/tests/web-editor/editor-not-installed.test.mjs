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
async function probe(respond) {
  const asked = []
  globalThis.fetch = async (url, opts = {}) => { asked.push(`${opts.method || 'GET'} ${url.split('?')[0]}`); return respond(url) }
  const { host } = await import(`../../src/services/host.js?case=${++seq}`)
  return { host, asked, ok: await host.zetaoffice.isAvailable() }
}

test('dev server 对 editor.html 回应用首页（200）：判为没装', async () => {
  assert.equal((await probe(() => html(APP_INDEX))).ok, false)
})

test('编辑器页在、引擎没下载（引擎路径回首页或 404）：判为没装', async () => {
  for (const missing of [() => html(APP_INDEX), () => reply('', 'text/plain', 404)]) {
    const r = await probe((url) => url.includes('editor.html') ? html(EDITOR_HTML) : missing())
    assert.equal(r.ok, false)
    assert.deepEqual(r.asked, ['GET /zetaoffice/editor.html', 'HEAD /zetaoffice/lowa/soffice.js'])
  }
})

test('编辑器页和引擎都在：判为已装', async () => {
  const r = await probe((url) => url.includes('editor.html') ? html(EDITOR_HTML) : reply('', 'application/javascript'))
  assert.equal(r.ok, true)
})

test('请求本身失败不缓存结论，下次重探', async () => {
  let down = true
  const r = await probe((url) => {
    if (down) throw new TypeError('offline')
    return url.includes('editor.html') ? html(EDITOR_HTML) : reply('', 'application/javascript')
  })
  assert.equal(r.ok, false)
  down = false
  assert.equal(await r.host.zetaoffice.isAvailable(), true)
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

function missingCheck({ desktop = false, portal = false, available }) {
  const body = between(PREVIEW, '    async checkEditorMissing() {', '    openDesktopDownload() {')
  const { checkEditorMissing } = new Function('IS_H5', 'isDesktopHost', 'isClientPortalBuild', 'host', `return ({${body}})`)(
    true, () => desktop, () => portal, { zetaoffice: { isAvailable: async () => available } })
  const vm = { editorMissing: false }
  return checkEditorMissing.call(vm).then(() => vm.editorMissing)
}

test('提示只在 Web 版且没装编辑器时出现', async () => {
  assert.equal(await missingCheck({ available: false }), true)
  assert.equal(await missingCheck({ available: true }), false)
  assert.equal(await missingCheck({ available: false, desktop: true }), false)
  assert.equal(await missingCheck({ available: false, portal: true }), false)
  assert.match(PREVIEW, /v-if="editorMissing && isOffice" class="preview-no-editor"/)
  assert.match(PREVIEW, /this\.checkEditorMissing\(\)/)
})
