// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「下一个 / 上一个标签」快捷键（Windows Ctrl+Alt+←/→，mac Cmd+Option+←/→）在正文里也要切文档（dev-board#3089）。
// 覆盖层原先把它当成 Ctrl/Cmd+方向键（按词/到行首行尾）吞掉，菜单加速键收不到。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { JSDOM } from 'jsdom'

// CYCLE_OVERLAY_SOURCE / CYCLE_MAIN_SOURCE / CYCLE_EDITOR_SOURCE 可换被测源码做负对照。
const { attachImeOverlay } = await import(process.env.CYCLE_OVERLAY_SOURCE ? pathToFileURL(process.env.CYCLE_OVERLAY_SOURCE).href : '../../src/composables/zetaOfficeImeOverlay.js')
const OVERRIDE = { '../../src/zetaoffice/editor-main.js': process.env.CYCLE_MAIN_SOURCE, '../../src/components/LibreOfficeEditor.vue': process.env.CYCLE_EDITOR_SOURCE }
const read = path => readFileSync(OVERRIDE[path] || new URL(path, import.meta.url), 'utf8')
const tick = () => new Promise(resolve => setTimeout(resolve, 0))

function overlayFixture(t, platform) {
  const dom = new JSDOM('<div><canvas></canvas></div>', { pretendToBeVisual: true })
  const saved = Object.fromEntries(['document', 'navigator', 'getComputedStyle'].map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]))
  for (const [key, value] of Object.entries({ document: dom.window.document, navigator: { platform, clipboard: null }, getComputedStyle: dom.window.getComputedStyle })) {
    Object.defineProperty(globalThis, key, { configurable: true, value })
  }
  const commands = [], cycles = []
  const overlay = attachImeOverlay({ canvas: dom.window.document.querySelector('canvas'), commit() {},
    sendCommand: async (action, params) => { commands.push(params && params.name ? params.name : action); return {} },
    onTabCycleRequested: step => cycles.push(step) })
  t.after(() => {
    overlay.destroy(); dom.window.close()
    for (const [key, descriptor] of Object.entries(saved)) {
      if (descriptor) Object.defineProperty(globalThis, key, descriptor)
      else delete globalThis[key]
    }
  })
  const key = (target, props) => {
    const e = new dom.window.KeyboardEvent('keydown', { bubbles: true, cancelable: true, ...props })
    target.dispatchEvent(e)
    return e
  }
  return { dom, overlay, commands, cycles, key, canvas: dom.window.document.querySelector('canvas') }
}

test('Windows: Ctrl+Alt+Right/Left in the document body asks the host to switch tabs', async t => {
  const f = overlayFixture(t, 'Win32')
  assert.equal(f.key(f.overlay.element, { key: 'ArrowRight', ctrlKey: true, altKey: true }).defaultPrevented, true)
  assert.equal(f.key(f.canvas, { key: 'ArrowLeft', ctrlKey: true, altKey: true }).defaultPrevented, true, 'also when the canvas has the keyboard')
  f.key(f.overlay.element, { key: 'ArrowRight', ctrlKey: true, altKey: true, repeat: true })
  await tick()
  assert.deepEqual(f.cycles, [1, -1], 'one switch per press, held key does not race through tabs')
  assert.deepEqual(f.commands, [], 'the chord is not also a word move')
  // Ctrl+Right alone is still "next word"
  f.key(f.overlay.element, { key: 'ArrowRight', ctrlKey: true })
  await tick()
  assert.deepEqual(f.commands, ['word_right'])
})

test('mac: Cmd+Option+Right/Left switches tabs; Option+arrow still moves by word', async t => {
  const f = overlayFixture(t, 'MacIntel')
  f.key(f.overlay.element, { key: 'ArrowRight', metaKey: true, altKey: true })
  f.key(f.overlay.element, { key: 'ArrowLeft', metaKey: true, altKey: true })
  await tick()
  assert.deepEqual(f.cycles, [1, -1])
  f.key(f.overlay.element, { key: 'ArrowLeft', altKey: true })
  f.key(f.overlay.element, { key: 'ArrowRight', metaKey: true })
  await tick()
  assert.deepEqual(f.commands, ['word_left', 'line_end'])
})

test('editor page relays the switch request and the shown editor runs the Go menu command', async () => {
  const main = read('../../src/zetaoffice/editor-main.js')
  assert.match(main, /onTabCycleRequested: \(step\) => hostTransport\.send\(\{ __lo: 'lo-relay', type: 'tab-cycle', step \}\)/)
  const source = read('../../src/components/LibreOfficeEditor.vue')
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  const names = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => {
    const named = clause.match(/\{([\s\S]*?)\}/)?.[1].split(',').map(s => s.trim().split(/\s+as\s+/).at(-1)).filter(Boolean) || []
    const name = clause.replace(/\{[\s\S]*?\}/, '').replace(/,/g, '').trim()
    return name ? [...named, name] : named
  })
  const ran = []
  const editor = new Function(...names, script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(
    ...names.map(n => n === 'runCommandById' ? id => ran.push(id) : () => {}))
  for (const active of [true, false]) {
    let event
    const vm = { file: { id: 7 }, active, recentLostInputNotice: () => '' }
    vm.subscribeHostEvents = editor.methods.subscribeHostEvents.bind(vm)
    vm.subscribeHostEvents({ subscribe(fn) { event = fn; return () => {} } })
    event({ __lo: 'lo-relay', type: 'tab-cycle', step: 1 })
    event({ __lo: 'lo-relay', type: 'tab-cycle', step: -1 })
  }
  await tick()
  assert.deepEqual(ran, ['go.nextTab', 'go.prevTab'], 'a hidden editor does not switch tabs')
})
