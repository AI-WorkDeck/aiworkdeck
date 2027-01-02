// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: with a menu open, a click on the document is the document's and closes the menu too
// (src/utils/outsidePress.js). The real components in jsdom; jsdom has no layout, so data-box="left,top,width,height"
// stands for it. tests/lowa-e2e/list-click-typing.mjs runs the same in a browser with real engines.
import { test, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import { JSDOM } from 'jsdom'

const require = createRequire(import.meta.url)
const src = new URL('../../src/', import.meta.url)
const dom = new JSDOM('<body></body>', { pretendToBeVisual: true, url: 'http://localhost/' }), win = dom.window
Object.assign(globalThis, { uni: { $on() {}, $off() {}, $emit() {}, showToast() {} }, window: win, document: win.document, innerWidth: 1000, innerHeight: 800 })
Object.assign(win, { innerWidth: 1000, innerHeight: 800 })
for (const k of ['HTMLElement', 'Element', 'Node', 'SVGElement', 'MathMLElement', 'Event', 'MouseEvent', 'ShadowRoot', 'getComputedStyle', 'requestAnimationFrame']) globalThis[k] = win[k]
const heard = [] // jsdom cannot make trusted events: the window's listeners are called directly for those
const add = win.addEventListener.bind(win), remove = win.removeEventListener.bind(win)
win.addEventListener = (type, fn, o) => { heard.push([type, fn]); add(type, fn, o) }
win.removeEventListener = (type, fn, o) => { const i = heard.findIndex(h => h[0] === type && h[1] === fn); if (i >= 0) heard.splice(i, 1); remove(type, fn, o) }
const trusted = (type, target, o = {}) => { for (const [t, fn] of [...heard]) if (t === type) fn({ type, target, isTrusted: true, preventDefault() {}, stopPropagation() {}, stopImmediatePropagation() {}, ...o }) }

const boxOf = el => { const [left, top, width, height] = (el.closest('[data-box]')?.dataset.box || '0,0,1000,800').split(',').map(Number); return { left, top, width, height, right: left + width, bottom: top + height } }
win.Element.prototype.getBoundingClientRect = function () { return boxOf(this) }
win.Element.prototype.getClientRects = function () { return this.isConnected ? [boxOf(this)] : [] }
// Topmost first. A shield is not hit inside its opening, a mask with one never is itself.
document.elementsFromPoint = (x, y) => [...document.body.querySelectorAll('*')].reverse().filter(el => {
  const r = boxOf(el)
  if (x < r.left || x >= r.right || y < r.top || y >= r.bottom || 'awdOutside' in el.dataset || el.dataset.through) return false
  return !('awdShield' in el.dataset && (el.style.clipPath || el.dataset.path || '').match(/M/g)?.length > 1)
}).concat(document.body, document.documentElement)
document.elementFromPoint = (x, y) => document.elementsFromPoint(x, y)[0]

const Vue = await import('vue')
const sfc = require('@vue/compiler-sfc')
const { vAwdOutside, addDocument, documentPressed, pressMissedDocument, shieldPath, menuOver } = await import('../../src/utils/outsidePress.js')
const { vAwdModal } = await import('../../src/utils/modalEscape.js')
const { modalLayerOver } = await import('../../src/utils/modalFocusGuard.js')
const wait = (ms = 20) => new Promise(r => setTimeout(r, ms))

let doc, frame, off
beforeEach(() => {
  trusted('pointerdown', document.body) // ends what the test before left
  document.body.innerHTML = '<div id="app"></div><button id="opener" data-box="10,10,40,20">open</button><div id="editor" data-box="300,100,500,600"><iframe tabindex="0"></iframe></div>'
  frame = document.querySelector('iframe')
  off?.()
  doc = { frame: () => frame, root: () => document.getElementById('editor'), usable: () => true, focus: () => frame.focus() }
  off = addDocument(doc)
})

function component(file) {
  const { descriptor } = sfc.parse(readFileSync(new URL(file, src), 'utf8'))
  const code = sfc.compileScript(descriptor, { id: 'x', inlineTemplate: false }).content
    .replace(/^export (const|function)/gm, '$1').replace(/^import (\w+) from .*$/gm, 'const $1 = { render: () => null }')
    .replace(/^import \{([^}]*)\} from .*$/gm, (m, names) => names.split(',').map(n => `const ${n.trim()} = () => false`).join(';')).replace(/export default/, 'return')
  const comp = new Function(code)()
  const r = sfc.compileTemplate({ source: descriptor.template.content.replace(/@tap/g, '@click'), /* as uni-app does for H5 */ filename: file, id: 'x', compilerOptions: { mode: 'function' } }).code
  comp.render = new Function('Vue', r.replace(/^import \{([^}]*)\} from "vue"$/gm, (m, n) => `const {${n.replace(/ as /g, ': ')}} = Vue`).replace(/export function render/, 'return function render'))(Vue)
  return comp
}
function mount(t, comp, props) {
  const app = Vue.createApp(comp, props)
  app.config.globalProperties.$t = k => k; app.config.warnHandler = () => {}
  app.directive('awd-outside', vAwdOutside); app.directive('awd-modal', vAwdModal)
  const host = document.createElement('div'); host.dataset.through = '1'; document.body.append(host)
  const vm = app.mount(host)
  let on = true; const end = () => { if (on) { on = false; app.unmount(); host.remove() } }
  t.after(end)
  return { vm, end }
}
// like most of the menus: a mask with a click handler, and a button that gets the keyboard back
const menu = (t, close = () => {}) => mount(t, { data: () => ({ open: true }), template: '<div v-if="open" class="some-mask" v-awd-outside @click="shut"><div class="list" data-box="10,40,120,200"><button>one</button></div></div>',
  methods: { shut() { this.open = false; close() } } }).vm
const openings = () => (document.querySelector('[data-awd-shield]').style.clipPath.match(/M/g) || []).length - 1

test('the opening is where the document is, and only there', () => {
  assert.equal(shieldPath({ left: 0, top: 50, width: 1000, height: 750 }, [{ left: 300, top: 100, width: 500, height: 600 }]),
    'path(evenodd, "M0 0h1000v750h-1000ZM300 50h500v600h-500Z")')
})

test('a press on the document closes the open menu, and the keyboard the menu gives back to its button goes to the document', async t => {
  const opener = document.getElementById('opener')
  const vm = menu(t, () => setTimeout(() => opener.focus(), 20))
  await wait(); frame.focus(); documentPressed(doc); await Vue.nextTick()
  assert.equal(vm.open, false); await wait(60)
  assert.equal(document.activeElement, frame)
  opener.focus(); assert.equal(document.activeElement, frame, 'still within the same click')
  trusted('pointerdown', opener); opener.focus(); assert.equal(document.activeElement, opener, 'the user went there')
})

test('after that press Tab and a later focus are the user\'s', async t => {
  const opener = document.getElementById('opener')
  menu(t); await wait(); documentPressed(doc)
  trusted('keydown', frame, { key: 'z' }); opener.focus(); assert.equal(document.activeElement, frame, 'a letter does not move the keyboard')
  trusted('keydown', frame, { key: 'Tab' }); opener.focus(); assert.equal(document.activeElement, opener)
})

test('until the document is pressed the keyboard is the menu\'s; a press beside the document only closes it', async t => {
  const vm = menu(t); await wait()
  assert.ok(menuOver(400, 200)); assert.equal(modalLayerOver(frame, document, { ...win, innerWidth: 1000, innerHeight: 800, getComputedStyle: el => ({ position: el.className === 'some-mask' ? 'fixed' : 'static' }) })?.className, 'some-mask')
  document.querySelector('.some-mask').click(); await Vue.nextTick()
  assert.equal(vm.open, false); assert.equal(menuOver(400, 200), null); assert.notEqual(document.activeElement, frame)
})

test('no opening while a dialog lies over the document: a drop-down inside that dialog', async t => {
  const dialog = document.createElement('div'); dialog.style.position = 'fixed'; dialog.dataset.box = '0,0,1000,800'; document.body.append(dialog)
  menu(t); await wait()
  assert.equal(document.querySelector('[data-awd-shield]').style.clipPath, ''); assert.equal(menuOver(400, 200), null)
  dialog.remove(); await wait(60)
  assert.equal(openings(), 1, 'the dialog is gone')
})

test('a press that a dialog over the document takes is one the document missed', () => {
  const layer = (box, parent = document.body) => { const el = document.createElement('div'); el.dataset.box = box; parent.append(el); return el }
  const mask = layer('0,0,1000,800'), at = (target, x, y) => pressMissedDocument({ target, clientX: x, clientY: y }, doc)
  assert.equal(at(mask, 400, 300), true)
  assert.equal(at(mask, 50, 300), false, 'beside the document')
  assert.equal(at(layer('400,200,200,200', mask), 450, 250), false, 'the dialog itself')
  assert.equal(at(frame, 400, 300), false); assert.equal(at(document.getElementById('editor'), 400, 300), false)
  doc.usable = () => false; assert.equal(at(mask, 400, 300), false)
})

for (const [file, mask, opts] of [
  ['components/TabsPlusMenu.vue', '.tabs-plus-mask', t => [{ anchor: { left: 0, right: 0, bottom: 0 }, trigger: t }]],
  ['components/ExplorerCreateMenu.vue', '.explorer-create-mask', t => [{ x: 0, y: 0, trigger: t }]],
  ['components/TabContextMenu.vue', '.tab-ctx-mask', t => [{ x: 0, y: 0, count: 3, index: 1, anchor: t }]],
]) test(`${file}: closed by a click outside the keyboard is not back on the button, by Escape it is`, async t => {
  const opener = document.getElementById('opener'), { vm } = mount(t, component(file))
  const open = async () => { opener.focus(); await vm.open(...opts(opener)); await wait(30) }
  await open(); document.querySelector(mask).click(); await wait(30)
  assert.equal(document.querySelector(mask), null); assert.equal(document.activeElement, document.body)
  await open(); document.activeElement.dispatchEvent(new win.KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })); await wait(30)
  assert.equal(document.querySelector(mask), null); assert.equal(document.activeElement, opener)
})

test('the panel with the standing instructions: pressed outside the keyboard is not back on the button, otherwise it is', async t => {
  for (const [how, back] of [['outside', false], ['Escape', true], ['inside', true]]) {
    const opener = document.getElementById('opener'); opener.focus()
    const { end } = mount(t, component('components/assignments/AssignmentsPanel.vue'), { projectId: '3' }); await wait(30)
    const panel = document.querySelector('.as-panel')
    document.activeElement.blur()
    if (how === 'Escape') trusted('keydown', panel, { key: 'Escape' }); else trusted('pointerdown', how === 'inside' ? panel : document.body)
    end(); await wait(30)
    assert.equal(document.activeElement === opener, back, how)
  }
})

test('the drawn menu bar (Windows): every menu of it is closed by a press on the document, which keeps the keyboard', async t => {
  const { vm } = mount(t, component('components/AppMenuBar.vue'))
  vm.visible = true; vm.menus = ['file', 'edit', 'view'].map(id => ({ id, label: id, items: [{ id: id + '1', label: 'one' }] }))
  for (const id of ['file', 'edit', 'view']) {
    vm.openId = id; await wait(30); assert.equal(openings(), 1, id)
    frame.focus(); documentPressed(doc); await Vue.nextTick()
    assert.equal(vm.openId, '', id); assert.equal(document.activeElement, frame, id)
  }
})

// Plugin pages. jsdom fires neither the window's focus nor its blur when a frame gets or loses the keyboard.
const plugin = () => { const el = document.createElement('iframe'); el.className = 'plugin-iframe'; el.tabIndex = 0; document.body.append(el); return el }
const pageTakes = el => { el.focus(); trusted('blur', frame) }

test('a plugin page that focuses itself after the document was pressed does not keep the keyboard', () => {
  const el = plugin(); frame.focus(); documentPressed(doc)
  for (let i = 0; i < 3; i++) { pageTakes(el); assert.equal(document.activeElement, frame, String(i)) }
  pageTakes(el); assert.equal(document.activeElement, el, 'no endless to and fro')
  documentPressed(doc); assert.equal(document.activeElement, frame, 'quicker than the word of the press')
})

test('a plugin page the user goes to keeps the keyboard, and so does one that opened after the press', () => {
  const el = plugin(); frame.focus(); documentPressed(doc)
  trusted('focus', win); el.focus(); trusted('blur', frame)
  assert.equal(document.activeElement, el, 'clicked')
  frame.focus(); trusted('focus', frame); pageTakes(el); assert.equal(document.activeElement, frame, 'after the user is back in the document')
  const later = plugin(); pageTakes(later); assert.equal(document.activeElement, later, 'opened from the document')
})

test('every mask in the workbench lets the press through (v-awd-outside) or is a dialog', () => {
  // A new menu with a mask: put v-awd-outside on the mask. A new dialog: v-awd-modal, or awd-scrim on its dark part.
  const other = {
    'awd-toast-mask': 'lets every press through', 'loading-overlay': 'over a panel of its own', 'error-overlay': 'over a panel of its own',
    'drop-overlay': 'only while a file is dragged', 'webmark-drag-overlay': 'only while something is dragged', 'dock-drop-layer': 'only while a tab is dragged',
    'etb-find-layer': 'holds the find bar, no mask', 'tab-ctx-layer': 'holds the mask', 'tabs-plus-layer': 'holds the mask', 'explorer-create-layer': 'holds the mask',
    'mp-caption-layer': 'in the media player', 'mp-scrim': 'in the media player', 'vst-mask': 'a dialog', 'suspect-mask': 'a button',
    'ocr-overlay': 'covers the page while it reads', 'ocr-overlay-hintline': 'a line of text',
  }
  const files = d => readdirSync(d, { withFileTypes: true }).flatMap(e => e.isDirectory() ? files(new URL(e.name + '/', d)) : e.name.endsWith('.vue') ? [new URL(e.name, d)] : [])
  const open = [], used = new Set()
  let masks = 0
  for (const f of files(src)) {
    const all = readFileSync(f, 'utf8')
    for (const [tag] of all.slice(all.indexOf('<template'), all.lastIndexOf('</template>')).matchAll(/<[a-zA-Z][\w-]*(?:"[^"]*"|[^>"])*>/g)) {
      const names = (tag.match(/\sclass="([^"]*)"/)?.[1] || '').split(/\s+/), hit = names.filter(n => /(^|-)(mask|scrim|backdrop|overlay|overlays|layer)(-|$)/.test(n))
      if (!hit.length) continue
      if (/v-awd-outside/.test(tag)) { masks++; continue }
      if (/v-awd-modal/.test(tag) || names.includes('awd-scrim')) continue
      const known = hit.find(n => other[n]); if (known) used.add(known); else open.push(f.pathname.split('/src/')[1] + ': ' + hit.join(' '))
    }
  }
  assert.deepEqual(open, []); assert.ok(masks >= 20, String(masks)); assert.deepEqual(Object.keys(other).filter(n => !used.has(n)), [], 'the list above has no leftovers')
})

test('a modal cannot cover a document before the guest has locked that location', async t => {
  let answer
  const sent = []
  doc.protect = () => ({ generation: 'a', send: p => {
    sent.push(p)
    return new Promise(resolve => { answer = () => resolve({ success: true, ...p }) })
  } })
  const view = mount(t, { template: '<div v-awd-modal class="cover"></div>' })
  const mask = document.querySelector('.cover')
  assert.equal(mask.inert, true)
  assert.equal(sent.length, 1)
  answer()
  await wait()
  assert.equal(mask.inert, false)
  mask.dispatchEvent(new win.MouseEvent('pointerdown', { bubbles: true, clientX: 400, clientY: 300 }))
  view.end()
  assert.equal(sent.at(-1).missed, true)
  assert.equal(sent.at(-1).id, sent[0].id)
})

test('non-overlap does not arm, and an old reply cannot reveal a reopened modal', async t => {
  const sent = [], replies = []
  doc.protect = () => ({ generation: 'a', send: p => {
    sent.push(p)
    if (!p.open) return { ...p, success: true }
    return new Promise(resolve => replies.push(() => resolve({ success: true, ...p })))
  } })
  const local = mount(t, { template: '<div v-awd-modal data-box="0,0,50,50"></div>' })
  assert.equal(sent.length, 0)
  local.end()
  const show = () => mount(t, { template: '<div v-awd-modal class="cover"></div>' })
  const first = show()
  first.end()
  const second = show()
  assert.notEqual(sent[0].id, sent[2].id)
  replies[0]()
  await wait()
  assert.equal(document.querySelector('.cover').inert, true)
  replies[1]()
  await wait()
  assert.equal(document.querySelector('.cover').inert, false)
  second.end()
  assert.deepEqual(sent.map(p => p.open), [true, false, true, false])
})

test('a timeout, wrong identity or deactivation cancels only this modal', async t => {
  for (const mode of ['timeout', 'id', 'generation', 'inactive']) {
    let cancelled = 0
    const sent = []
    doc.protect = () => ({ generation: 'a', current: () => mode !== 'inactive', send: async p => {
      sent.push(p)
      if (p.open && mode === 'timeout') throw Error('timeout')
      return { success: true, ...p, id: mode === 'id' ? 'old' : p.id, documentGeneration: mode === 'generation' ? 'old' : 'a' }
    } })
    const view = mount(t, { template: '<div v-awd-modal="cancel" class="cover"></div>', methods: { cancel() { cancelled++ } } })
    await wait()
    assert.equal(cancelled, 1)
    assert.equal(document.querySelector('.cover').inert, true)
    assert.deepEqual(sent.map(p => p.open), [true, false])
    view.end()
  }
})

test('M1 resolved timeouts retry the identical close, then offer a document press to recover', async t => {
  const closes = []
  let failed = 0, available = false
  doc.protect = () => ({ generation: 'a', failed: () => failed++, send: async p => {
    if (p.open) return { ...p, success: true }
    closes.push(p)
    return available ? { ...p, success: true } : { success: false, code: 'EDITOR_RESULT_TIMEOUT', outcomeUnknown: true }
  } })
  const view = mount(t, { template: '<div v-awd-modal class="cover"></div>' })
  await wait()
  view.end()
  await wait()
  assert.equal(closes.length, 3)
  assert.equal(failed, 1)
  available = true
  documentPressed(doc)
  await wait()
  documentPressed(doc)
  assert.equal(closes.length, 4)
  for (const p of closes) assert.deepEqual(p, closes[0])
})

test('M2 project and recycle overlays arm before display and loading has a failure path', async t => {
  const { documentMask } = await import('../../src/utils/outsidePress.js')
  const source = file => readFileSync(new URL('../../src/components/' + file + '.vue', import.meta.url), 'utf8')
  for (const path of ['version/MatterArchiveDialog', 'version/ProjectExitDialog', 'project-home/ScratchTransferDialog']) {
    const root = sfc.parse(source(path)).descriptor.template.content.trim().match(/^<div[^>]+>/)?.[0]
    assert.ok(root, path)
    const sent = []
    doc.protect = () => ({ generation: 'a', send: async p => {
      sent.push(p)
      return { ...p, success: true }
    } })
    const view = mount(t, { directives: { documentMask }, template: root + '<section ref="panel" tabindex="-1"></section></div>' })
    assert.equal(view.vm.$el.inert, true, path)
    await wait()
    assert.equal(view.vm.$el.inert, false, path)
    assert.equal(document.activeElement, view.vm.$refs.panel)
    view.end()
    assert.deepEqual(sent.map(p => p.open), [true, false])
    assert.match(root, /@awd-mask-failed/)
  }
  assert.ok(source('project-home/ScratchTransferDialog').includes('!documentMask.restores(this.$el)'))
  assert.ok(source('FileTree').includes('v-if="showRecycleBin" v-awd-modal'))
  assert.ok(source('AwdToastHost').includes('@awd-mask-failed'))
})

test('M2 a previous clear view does not attest to a later unregistered cover', async () => {
  const { documentUncovered } = await import('../../src/utils/outsidePress.js')
  assert.equal(documentUncovered(doc), true)
  const cover = document.createElement('div')
  cover.style.position = 'fixed'
  document.body.appendChild(cover)
  assert.equal(documentUncovered(doc), false)
  cover.remove()
  assert.equal(documentUncovered(doc), true)
})

test('M4 a missed press retains its own generation even when the mask closes later', async t => {
  const sent = []
  let generation = 'a'
  doc.protect = () => ({ generation, generationNow: () => generation, send: async p => {
    sent.push(p)
    return { ...p, success: true }
  } })
  const view = mount(t, { template: '<div v-awd-modal class="cover"></div>' })
  await wait()
  generation = 'b'
  document.querySelector('.cover').dispatchEvent(new win.MouseEvent('pointerdown', { bubbles: true, clientX: 400, clientY: 300 }))
  generation = 'c'
  view.end()
  assert.equal(sent.at(-1).documentGeneration, 'a')
  assert.equal(sent.at(-1).missedGeneration, 'b')
})
