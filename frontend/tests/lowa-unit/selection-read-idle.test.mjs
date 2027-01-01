// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2196: the selection-rect read moves Writer's view cursor. It must not run inside a mouse drag,
// so it is sent only when no command is waiting for the worker and no button is down.
import test from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { createLibreOfficeExecutor } from '../../src/composables/libreofficeExecutorClient.js'
import { attachSelectionDrag } from '../../src/composables/zetaOfficeSelectionDrag.js'

const flush = async () => { for (let i = 0; i < 8; i++) await Promise.resolve() }

function client() {
  const sent = []
  let receive
  const c = createLibreOfficeExecutor()
  c.connect({ addEventListener: (_, h) => { receive = h }, postMessage: m => sent.push(m) })
  return { c, sent, reply: (m, result = { success: true }) => receive({ data: { cmd: 'result', reqId: m.reqId, result } }) }
}

test('whenIdle resolves at once with nothing in flight, and only after the last pending result', async () => {
  const { c, sent, reply } = client()
  let idle = false
  await c.whenIdle()
  const a = c.executeCommand('get_cursor_rect', {}), b = c.executeCommand('get_review_layout', {})
  c.whenIdle().then(() => { idle = true })
  reply(sent[0]); await a; await flush()
  assert.equal(idle, false, 'one command still pending')
  reply(sent[1]); await b; await flush()
  assert.equal(idle, true)
})

test('whenIdle also settles when a pending command times out', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const { c } = client()
  let idle = false
  const p = c.executeCommand('get_cursor_rect', {})
  c.whenIdle().then(() => { idle = true })
  t.mock.timers.tick(30001)
  await p; await flush()
  assert.equal(idle, true)
})

function page() {
  const dom = new JSDOM('<div><canvas id="qtcanvas"></canvas></div>', { pretendToBeVisual: true })
  const canvas = dom.window.document.getElementById('qtcanvas')
  canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width: 800, height: 600 })
  const mouse = (type, buttons) => canvas.dispatchEvent(new dom.window.MouseEvent(type, { bubbles: true, cancelable: true, clientX: 100, clientY: 100, button: 0, buttons, detail: 1 }))
  return { dom, canvas, mouse }
}
const wait = ms => new Promise(r => setTimeout(r, ms))

test('the selection read waits for the worker queue and is dropped if a drag starts meanwhile', async (t) => {
  const { dom, canvas, mouse } = page()
  const reads = []
  let release
  const drag = attachSelectionDrag({
    canvas,
    execute: async (action, params) => { if (action === 'get_cursor_rect') reads.push(params); return { success: true, collapsed: true } },
    whenIdle: () => new Promise(r => { release = r }),
  })
  t.after(() => { drag.destroy(); dom.window.close() })
  mouse('mousedown', 1); mouse('mouseup', 0) // a click: schedules a refresh 60 ms later
  await wait(80)
  assert.equal(reads.length, 0, 'not sent while commands are queued')
  mouse('mousedown', 1) // the next drag starts before the queue drains
  release(); await flush()
  assert.equal(reads.length, 0, 'not sent inside a drag')
  mouse('mouseup', 0)
  await wait(80); release(); await flush()
  assert.deepEqual(reads, [{ selectionRects: true }], 'sent once the queue is idle and the button is up')
})

test('the selection read is skipped when the worker stays busy past the wait limit', async (t) => {
  const { dom, canvas, mouse } = page()
  const reads = []
  const drag = attachSelectionDrag({
    canvas,
    execute: async (action, params) => { if (action === 'get_cursor_rect') reads.push(params); return { success: true, collapsed: true } },
    whenIdle: () => new Promise(() => {}),
    idleWaitMs: 30,
  })
  t.after(() => { drag.destroy(); dom.window.close() })
  mouse('mousedown', 1); mouse('mouseup', 0)
  await wait(150)
  assert.equal(reads.length, 0)
})

// dev-board#3163: the read moves the view cursor, and Writer then forgets the column Shift+Up/Down aim for.
test('while keys change the selection nothing is read; the next real mouse move reads it once', async (t) => {
  const { dom, canvas } = page()
  const reads = []
  const drag = attachSelectionDrag({
    canvas,
    execute: async (action, params) => { if (action === 'get_cursor_rect') reads.push(params); return { success: true, collapsed: true } },
  })
  t.after(() => { drag.destroy(); dom.window.close() })
  const move = x => canvas.dispatchEvent(new dom.window.MouseEvent('mousemove', { bubbles: true, clientX: x, clientY: 50 }))
  move(10)
  for (let i = 0; i < 2; i++) {
    dom.window.document.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'ArrowDown', shiftKey: true, bubbles: true }))
    drag.refreshSelection()
    await wait(60)
  }
  move(10) // the page changed under a mouse that stays still
  await wait(30)
  assert.equal(reads.length, 0)
  move(11); move(12)
  await wait(30)
  assert.deepEqual(reads, [{ selectionRects: true }])
  drag.refreshSelection(0) // a change that no key made is read as before
  await wait(30)
  assert.equal(reads.length, 2)
})
