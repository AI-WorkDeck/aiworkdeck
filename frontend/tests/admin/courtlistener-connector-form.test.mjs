// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// uni-app H5 compiles <form> into <uni-form> (not a native HTML <form>) and <input> into
// <uni-input> whose $nne wrapper forwards only key/code (dropping isComposing/keyCode/repeat)
// and whose keyup(Enter) unconditionally emits confirm.
// Verify CourtListenerConnectorCard saves on click and normal Enter, while ignoring IME commit
// Enter (both isComposing=true and Safari-style keyCode=229 with isComposing=false) and key
// auto-repeat even after events pass through uni-h5's $nne wrapper (dev-board#3016).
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

/**
 * Mirrors uni-h5.es.js ($nne + Input):
 * - wraps KeyboardEvent with ONLY key and code (isComposing / keyCode / repeat are undefined),
 *   exposing the native event only on window.event during synchronous dispatch;
 * - emits `confirm` on keyup(Enter) without checking composing state.
 */
function wrapUniKeyboardEvent(nativeEvt) {
  const wrapped = {
    type: nativeEvt.type,
    timeStamp: nativeEvt.timeStamp,
    target: { id: nativeEvt.target?.id || '', dataset: {} },
    currentTarget: { id: nativeEvt.currentTarget?.id || '', dataset: {} },
    detail: {},
  }
  for (const prop of ['key', 'code']) {
    Object.defineProperty(wrapped, prop, { get: () => nativeEvt[prop] })
  }
  return wrapped
}

const UniInputStub = {
  name: 'UniInput',
  inheritAttrs: false,
  props: {
    modelValue: { type: String, default: '' },
    id: { type: String, default: '' },
    type: { type: String, default: 'text' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'confirm'],
  setup(props, { attrs, emit }) {
    const onInput = (evt) => {
      emit('update:modelValue', evt.target.value)
    }
    const onKeydown = (evt) => {
      const prev = dom.window.event
      Object.defineProperty(dom.window, 'event', { value: evt, configurable: true, writable: true })
      try {
        const wrapped = wrapUniKeyboardEvent(evt)
        const handler = attrs.onKeydown
        if (Array.isArray(handler)) handler.forEach(fn => fn(wrapped))
        else if (typeof handler === 'function') handler(wrapped)
      } finally {
        Object.defineProperty(dom.window, 'event', { value: prev, configurable: true, writable: true })
      }
    }
    const onKeyup = (evt) => {
      if (evt.key === 'Enter') emit('confirm', { type: 'confirm', detail: { value: evt.target.value } })
    }
    return () => Vue.h('uni-input', { id: props.id }, [
      Vue.h('input', {
        class: 'uni-input-input',
        value: props.modelValue,
        type: props.type,
        disabled: props.disabled,
        placeholder: props.placeholder,
        onInput,
        onKeydown,
        onKeyup,
      }),
    ])
  },
}

function mountAsUniH5() {
  // Simulate uni-app H5 compilation: <form> -> <uni-form> (not an HTML form),
  // <input> -> <UniInputStub> ($nne keyboard wrapper + unconditional keyup confirm).
  const uniTemplate = descriptor.template.content
    .replace(/<form\b/g, '<uni-form')
    .replace(/<\/form>/g, '</uni-form>')
    .replace(/<input\b/g, '<UniInputStub')
  const compiled = compileTemplate({
    source: uniTemplate,
    filename: 'CourtListenerConnectorCard.vue',
    id: 'cl-card',
    compilerOptions: { isCustomElement: tag => tag === 'uni-form' },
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
  const app = Vue.createApp({ ...options, components: { UniInputStub }, render })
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

function keyEvent(type, init) {
  const evt = new dom.window.KeyboardEvent(type, { bubbles: true, ...init })
  if (init.keyCode !== undefined) {
    Object.defineProperty(evt, 'keyCode', { value: init.keyCode, configurable: true })
  }
  return evt
}

test('CourtListenerConnectorCard does not rely on <form>, type="submit", or unguarded @confirm (broken under uni-app H5)', () => {
  const tpl = descriptor.template.content
  assert.doesNotMatch(tpl, /<form\b/)
  assert.doesNotMatch(tpl, /type="submit"/)
  assert.doesNotMatch(tpl, /@confirm=/)
  assert.match(tpl, /<component[^>]*:is="'button'"[^>]*type="button"[^>]*@click="saveToken"/)
  assert.match(tpl, /<input[^>]*@keydown\.enter=/)
})

test('CourtListenerConnectorCard saves token on Save click and Enter, and blocks IME/repeat through uni $nne wrapping', async () => {
  const { root, calls, flush, unmount } = mountAsUniH5()
  try {
    await flush()
    const input = root.querySelector('#courtlistener-token input.uni-input-input')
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
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    input.dispatchEvent(keyEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    await flush()
    assert.equal(calls.length, 1, 'Enter with blank token must not trigger save')

    // 3. Existing text in input, then IME compose + Enter commit (isComposing=true, keyCode=229)
    // followed by compositionend + keyup(Enter) -> uni-input confirm: must NOT save the existing text
    input.value = 'abc'
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    await flush()
    input.dispatchEvent(new dom.window.Event('compositionstart', { bubbles: true }))
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 229, isComposing: true }))
    input.value = 'abc中文'
    input.dispatchEvent(new dom.window.Event('compositionend', { bubbles: true }))
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    input.dispatchEvent(keyEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    await flush()
    assert.equal(calls.length, 1, 'IME commit Enter with existing text must not save under uni $nne wrapper')
    assert.equal(input.value, 'abc中文', 'unsubmitted text stays in the input after IME commit')

    // 4. IME with isComposing=true even when keyCode=13 must not save
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, isComposing: true }))
    input.dispatchEvent(keyEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    await flush()
    assert.equal(calls.length, 1, 'isComposing=true Enter must not save under uni $nne wrapper')

    // 5. Safari/WebKit order: compositionend fires before keydown, so keyCode=229 with isComposing=false
    input.dispatchEvent(new dom.window.Event('compositionend', { bubbles: true }))
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 229, isComposing: false }))
    input.dispatchEvent(keyEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    await flush()
    assert.equal(calls.length, 1, 'keyCode=229 with isComposing=false must not save under uni $nne wrapper')

    // 6. Holding Enter down (repeat: true) must not trigger a save
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, repeat: true }))
    await flush()
    assert.equal(calls.length, 1, 'repeated keydown Enter must not trigger save under uni $nne wrapper')

    // 7. Normal Enter after IME commit saves once (and trims whitespace)
    input.value = '  synthetic-token-enter  '
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    await flush()
    input.dispatchEvent(keyEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, isComposing: false, repeat: false }))
    input.dispatchEvent(keyEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13 }))
    await flush()
    assert.equal(calls.length, 2, 'normal Enter must call saveCourtListener exactly once')
    assert.deepEqual(calls[1], { update: { token: 'synthetic-token-enter' }, scope: 'st-synth-1' })
  } finally {
    unmount()
  }
})
