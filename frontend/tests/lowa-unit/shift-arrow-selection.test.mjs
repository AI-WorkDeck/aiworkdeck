// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3163: Shift + arrow keys. The real-engine check is tests/lowa-e2e/shift-arrow-selection.mjs.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { JSDOM } from 'jsdom'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'

const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const cut = (from, to) => { const i = source.indexOf(from); return source.slice(i, source.indexOf(to, i)) }

test('Shift+Cmd/Ctrl+Up/Down ask for a selection, without Shift only for a move', async t => {
  for (const [platform, mod] of [['MacIntel', 'metaKey'], ['Win32', 'ctrlKey']]) {
    const dom = new JSDOM('<div><canvas></canvas></div>', { pretendToBeVisual: true })
    const saved = Object.fromEntries(['document', 'navigator', 'getComputedStyle'].map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]))
    for (const [key, value] of Object.entries({ document: dom.window.document, navigator: { platform, clipboard: null }, getComputedStyle: dom.window.getComputedStyle })) {
      Object.defineProperty(globalThis, key, { configurable: true, value })
    }
    const sent = []
    const overlay = attachImeOverlay({ canvas: dom.window.document.querySelector('canvas'), commit() {},
      sendCommand: async (action, params) => { if (action === 'goto') sent.push([params.type, params.extend]); return {} } })
    try {
      for (const shiftKey of [true, false]) for (const key of ['ArrowUp', 'ArrowDown']) {
        overlay.element.dispatchEvent(new dom.window.KeyboardEvent('keydown', { bubbles: true, cancelable: true, key, shiftKey, [mod]: true }))
      }
      await new Promise(resolve => setTimeout(resolve, 0))
      assert.deepEqual(sent, [['start', true], ['end', true], ['start', false], ['end', false]], platform)
    } finally {
      overlay.destroy(); dom.window.close()
      for (const [key, descriptor] of Object.entries(saved)) {
        if (descriptor) Object.defineProperty(globalThis, key, descriptor)
        else delete globalThis[key]
      }
    }
  }
})

test('goto extends the selection only when asked', () => {
  const calls = []
  const cursor = { gotoStart: x => calls.push(['start', x]), gotoEnd: x => calls.push(['end', x]) }
  const run = vm.runInNewContext(`({ ${cut('  goto(p) {', '  // [verified] §0.2 anchor-based selection')} }).goto`, { ctrl: { getViewCursor: () => cursor } })
  for (const p of [{ type: 'start' }, { type: 'end' }, { type: 'start', extend: true }, { type: 'end', extend: true }]) assert.equal(run(p).success, true)
  assert.deepEqual(calls, [['start', false], ['end', false], ['start', true], ['end', true]])
})

// A view cursor as the engine's: extending by gotoRange leaves the moving end on the right, own steps keep it.
// `sizes` holds the characters each cursor step reads back as (a field is one step and several characters).
function document(sizes) {
  const at = n => ({ n, getText: () => text })
  const chars = (a, b) => 'x'.repeat(sizes.slice(Math.min(a, b), Math.max(a, b)).reduce((x, y) => x + y, 0))
  const text = {
    compareRegionStarts: (a, b) => Math.sign(b.n - a.n),
    createTextCursorByRange: r => { let a = r.n, b = r.n; return { gotoRange(x) { b = x.n }, getString: () => chars(a, b) } },
  }
  const vc = { mark: 0, point: 0,
    getStart: () => at(Math.min(vc.mark, vc.point)),
    gotoRange(r, extend) { if (extend) { const all = [vc.mark, vc.point, r.n]; vc.mark = Math.min(...all); vc.point = Math.max(...all) } else vc.mark = vc.point = r.n },
    goLeft(n, extend) { vc.point = Math.max(0, vc.point - n); if (!extend) vc.mark = vc.point },
    goRight(n, extend) { vc.point = Math.min(sizes.length, vc.point + n); if (!extend) vc.mark = vc.point } }
  return { vc, at }
}
test('a selection made backwards goes back with its moving end on the left', () => {
  const selectBackwards = vm.runInNewContext(cut('function selectBackwards(', 'function readSelectionCaretRects(') + ';selectBackwards', { releaseUno() {} })
  for (const [name, sizes] of [['text', Array(30).fill(1)], ['a field in it', Array.from({ length: 30 }, (_, i) => i === 8 ? 12 : 1)],
    ['a note mark that reads back as nothing', Array.from({ length: 30 }, (_, i) => i === 8 ? 0 : 1)]]) {
    const { vc, at } = document(sizes)
    assert.equal(selectBackwards(vc, at(5), at(20)), true, name)
    assert.deepEqual([vc.mark, vc.point], [20, 5], name)
  }
})
