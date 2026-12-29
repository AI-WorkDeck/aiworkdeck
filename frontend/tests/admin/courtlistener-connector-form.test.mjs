// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// uni-app H5 compiles <form> into <uni-form> (not a native HTML <form>), so a native
// <button type="submit"> without @click and an <input> relying on form submit both do nothing.
// Verify CourtListenerConnectorCard saves on both click and Enter even when <form> is rewritten
// to <uni-form>, just as in the real uni-app H5 build (dev-board#3016).
import { test, after } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { parse, compileTemplate } from 'vue/compiler-sfc'

const SFC = readFileSync(new URL('../../src/components/admin/CourtListenerConnectorCard.vue', import.meta.url), 'utf8')
const { descriptor } = parse(SFC, { filename: 'CourtListenerConnectorCard.vue' })

// Set up JSDOM globals before importing vue so @vue/runtime-dom captures dom.window.document.
const dom = new JSDOM('<!doctype html><html><body><div id="app"></div></body></html>', { url: 'http://127.0.0.1/' })
Object.assign(globalThis, {
  window: dom.window,
  document: dom.window.document,
  Document: dom.window.Document,
  Element: dom.window.Element,
  HTMLElement: dom.window.HTMLElement,
  Node: dom.window.Node,
  SVGElement: dom.window.SVGElement,
  Event: dom.window.Event,
  KeyboardEvent: dom.window.KeyboardEvent,
  MouseEvent: dom.window.MouseEvent,
})
const Vue = await import('vue')
after(() => dom.window.close())

function mountAsUniH5() {
  // Simulate uni-app H5 compilation: <form> becomes <uni-form>, which is NOT an HTML <form>
  // and therefore does not trigger submit when a native <button type="submit"> is clicked
  // or Enter is pressed inside an input.
  const uniTemplate = descriptor.template.content
    .replace(/<form\b/g, '<uni-form')
    .replace(/<\/form>/g, '</uni-form>')
  const compiled = compileTemplate({
    source: uniTemplate,
    filename: 'CourtListenerConnectorCard.vue',
    id: 'cl-card',
    compilerOptions: { isCustomElement: tag => tag.startsWith('uni-') },
  })
  assert.equal(compiled.errors.length, 0)
  const render = new Function('__vue', compiled.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = __vue')
    .replace(/\bas\b/g, ':')
    .replace(/^export function render/m, 'function render') + '\nreturn render')(Vue)

  const calls = []
  let state = { scopeToken: 'st-synth-1', configured: false, enabled: false }
  const scriptBody = descriptor.script.content
    .replace(/^import .*$/gm, '')
    .replace('export default', 'return')
  const options = new Function(
    'getCourtListener', 'saveCourtListener', 'testCourtListener',
    'getApiBaseUrl', 'getCloudAccountGeneration', 'getCurrentUser', 'openExternalUrl',
    scriptBody,
  )(
    async () => ({ ...state }),
    async (update, scope) => {
      calls.push({ update, scope })
      state = { ...state, configured: !update.clearToken, enabled: update.enabled ?? state.enabled }
      return { ...state }
    },
    async () => ({ ...state }),
    () => 'http://127.0.0.1:9696',
    () => 1,
    () => ({ id: 7 }),
    () => {},
  )

  const root = dom.window.document.getElementById('app')
  root.innerHTML = ''
  const app = Vue.createApp({ ...options, render })
  app.config.globalProperties.$t = k => k
  app.mount(root)

  const flush = async () => {
    await Promise.resolve()
    await Vue.nextTick()
    await Promise.resolve()
    await Vue.nextTick()
  }
  return { root, calls, flush, unmount: () => app.unmount() }
}

test('CourtListenerConnectorCard does not rely on <form>, type="submit", or unguarded @confirm (broken under uni-app H5)', () => {
  const tpl = descriptor.template.content
  assert.doesNotMatch(tpl, /<form\b/)
  assert.doesNotMatch(tpl, /type="submit"/)
  assert.doesNotMatch(tpl, /@confirm=/)
  assert.match(tpl, /<component[^>]*:is="'button'"[^>]*type="button"[^>]*@click="saveToken"/)
  assert.match(tpl, /<input[^>]*@keydown\.enter=/)
})

test('CourtListenerConnectorCard saves token on Save click and Enter under uni-form compilation', async () => {
  const { root, calls, flush, unmount } = mountAsUniH5()
  try {
    await flush()
    const input = root.querySelector('#courtlistener-token')
    const saveBtn = root.querySelector('.connector-actions button')
    assert.ok(input && saveBtn)
    assert.equal(saveBtn.disabled, true, 'Save is disabled while token is empty')

    // 1. Type token and click Save button
    input.value = 'synthetic-token-click'
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    await flush()
    assert.equal(saveBtn.disabled, false, 'Save enables once token is non-empty')
    saveBtn.click()
    await flush()
    assert.equal(calls.length, 1, 'clicking Save must call saveCourtListener')
    assert.deepEqual(calls[0], { update: { token: 'synthetic-token-click' }, scope: 'st-synth-1' })
    assert.equal(input.value, '', 'token clears after save')

    // 2. Pressing Enter with whitespace-only token must not save
    input.value = '   '
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    await flush()
    input.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    await flush()
    assert.equal(calls.length, 1, 'Enter with blank token must not trigger save')

    // 3. Pressing Enter to commit IME composition must not save — neither on keydown (isComposing / 229)
    // nor on the subsequent confirm event that uni-input emits on keyup(Enter).
    input.value = 'synthetic-token-ime'
    input.dispatchEvent(new dom.window.Event('compositionstart', { bubbles: true }))
    input.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', keyCode: 229, isComposing: true, bubbles: true }))
    input.dispatchEvent(new dom.window.Event('compositionend', { bubbles: true }))
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    input.dispatchEvent(new dom.window.KeyboardEvent('keyup', { key: 'Enter', bubbles: true }))
    input.dispatchEvent(new dom.window.Event('confirm', { bubbles: true }))
    await flush()
    assert.equal(calls.length, 1, 'Enter committing IME composition (plus uni-input keyup confirm) must not trigger save')
    assert.equal(input.value, 'synthetic-token-ime', 'unsubmitted text stays in the input after IME commit')

    // 4. Holding Enter down (repeat: true) must not trigger a save
    input.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', repeat: true, bubbles: true }))
    await flush()
    assert.equal(calls.length, 1, 'repeated keydown Enter must not trigger save')

    // 5. Normal Enter after IME commit saves once (and trims whitespace)
    input.value = '  synthetic-token-enter  '
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    await flush()
    input.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    input.dispatchEvent(new dom.window.KeyboardEvent('keyup', { key: 'Enter', bubbles: true }))
    input.dispatchEvent(new dom.window.Event('confirm', { bubbles: true }))
    await flush()
    assert.equal(calls.length, 2, 'normal Enter must call saveCourtListener exactly once')
    assert.deepEqual(calls[1], { update: { token: 'synthetic-token-enter' }, scope: 'st-synth-1' })
  } finally {
    unmount()
  }
})
