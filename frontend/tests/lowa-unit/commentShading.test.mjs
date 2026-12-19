// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2199: comment range shading layer.
import test from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { attachCommentShading, commentShadingBoxes } from '../../src/composables/zetaOfficeCommentShading.js'
import { hoverViewportMetrics } from '../../src/composables/zetaOfficeReviewHover.js'

// Same fake viewport as reviewHover.test.mjs: scale 0.1 px/twip, visible x 2000..6000, y 1000..3000.
const canvasRect = { left: 40, top: 20, width: 800, height: 600 }
const view = { frameWidth: 1600, frameHeight: 1200, left: 2000, right: 6000, top: 1000, bottom: 3000, viewport: { x: 0, y: 0, width: 800, height: 600 } }
const comment = { id: 'c1', rects: [[2400, 1200, 1000, 240], [2000, 1440, 500, 240]] }

test('commentShadingBoxes maps twips to client pixels like the hover card', () => {
  const boxes = commentShadingBoxes([comment], hoverViewportMetrics(canvasRect, view), view)
  assert.deepEqual(boxes, [
    { id: 'c1', left: 80, top: 40, width: 100, height: 24 },
    { id: 'c1', left: 40, top: 64, width: 50, height: 24 },
  ])
})

test('commentShadingBoxes drops rects outside the viewport and empty ones', () => {
  const m = hoverViewportMetrics(canvasRect, view)
  const boxes = commentShadingBoxes([{ id: 'c', rects: [[2400, 5000, 100, 240], [100, 1200, 100, 240], [2400, 1200, 0, 240], [5900, 2900, 400, 400]] }], m, view)
  assert.equal(boxes.length, 1) // only the one that straddles the bottom-right corner
  assert.deepEqual(commentShadingBoxes([comment], null, view), [])
})

function harness(t, respond) {
  const dom = new JSDOM('<canvas></canvas>', { pretendToBeVisual: true })
  const { window } = dom, canvas = window.document.querySelector('canvas'), calls = []
  canvas.getBoundingClientRect = () => canvasRect
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const shading = attachCommentShading({ canvas, execute: async (action, params) => { calls.push(action); return respond(action, params) } })
  t.after(() => { shading.destroy(); window.close() })
  return { shading, canvas, window, calls, layer: () => window.document.querySelector('.awd-comment-shading'),
    tick: async (ms = 0) => { t.mock.timers.tick(ms); for (let i = 0; i < 12; i++) await Promise.resolve() } }
}

test('draws one box per visible rect inside a layer clipped to the viewport', async t => {
  const h = harness(t, async () => ({ success: true, available: true, supported: true, comments: [comment], view }))
  await h.tick()
  assert.deepEqual(h.calls, ['get_comment_shading'])
  const layer = h.layer()
  assert.equal(layer.style.left, '40px'); assert.equal(layer.style.width, '400px') // viewport 800 native px * 0.5
  const boxes = [...layer.children]
  assert.equal(boxes.length, 2)
  assert.equal(boxes[0].style.left, '40px'); assert.equal(boxes[0].style.top, '20px') // relative to the layer
  assert.equal(boxes[0].style.width, '100px')
})

test('an engine without comment rects (r12/r13) is a no-op until another document loads', async t => {
  let supported = false
  const h = harness(t, async () => ({ success: true, available: true, supported, comments: [], view }))
  await h.tick()
  assert.equal(h.layer().children.length, 0)
  h.shading.documentChanged(); h.shading.cursorMoved(); h.canvas.dispatchEvent(new h.window.Event('wheel'))
  await h.tick(1000)
  assert.equal(h.calls.length, 1) // stopped asking
  supported = true
  h.shading.suspend('load_document'); h.shading.resume()
  await h.tick()
  assert.equal(h.calls.length, 2)
})

test('a non-Writer document (available:false) asks once', async t => {
  const h = harness(t, async () => ({ success: true, available: false, comments: [] }))
  await h.tick(); h.shading.documentChanged(); await h.tick(1000)
  assert.equal(h.calls.length, 1)
})

test('edits refresh after 300 ms; scrolling hides at once and refreshes after 40 ms', async t => {
  const h = harness(t, async () => ({ success: true, available: true, supported: true, comments: [comment], view }))
  await h.tick()
  h.shading.documentChanged(); await h.tick(299)
  assert.equal(h.calls.length, 1)
  await h.tick(1)
  assert.equal(h.calls.length, 2)
  h.canvas.dispatchEvent(new h.window.Event('wheel'))
  assert.equal(h.layer().children.length, 0)
  await h.tick(40)
  assert.equal(h.calls.length, 3)
  assert.equal(h.layer().children.length, 2)
})

test('no read while a command runs; a wanted refresh runs on resume', async t => {
  const h = harness(t, async () => ({ success: true, available: true, supported: true, comments: [comment], view }))
  await h.tick()
  h.shading.suspend('insert_at_cursor'); h.shading.documentChanged(); await h.tick(300)
  assert.equal(h.calls.length, 1)
  h.shading.resume(); await h.tick()
  assert.equal(h.calls.length, 2)
})

test('a failed read clears the shading instead of leaving stale boxes', async t => {
  let ok = true
  const h = harness(t, async () => ok ? { success: true, available: true, supported: true, comments: [comment], view } : { success: false })
  await h.tick()
  assert.equal(h.layer().children.length, 2)
  ok = false; h.shading.documentChanged(); await h.tick(300)
  assert.equal(h.layer().children.length, 0)
})

// #2262 review: a keystroke reports modified (300 ms) and then a caret move (40 ms). The caret move must not
// pull the edit's refresh forward, or the worker re-reads the geometry ~40 ms after every key.
test('a caret move does not shorten a pending edit refresh; typing reads once after the pause', async t => {
  const h = harness(t, async () => ({ success: true, available: true, supported: true, comments: [comment], view }))
  await h.tick()
  for (let i = 0; i < 10; i++) { h.shading.documentChanged(); h.shading.cursorMoved(); await h.tick(80) }
  assert.equal(h.calls.length, 1) // nothing during the burst
  await h.tick(220)
  assert.equal(h.calls.length, 2) // one read after the pause
  h.shading.cursorMoved(); await h.tick(40) // a plain caret move still refreshes quickly
  assert.equal(h.calls.length, 3)
})

test('view commands (zoom, revision view, balloons) clear the layer and redraw after they run', async t => {
  const h = harness(t, async () => ({ success: true, available: true, supported: true, comments: [comment], view }))
  await h.tick()
  for (const action of ['set_zoom', 'set_revision_view', 'set_view_options']) {
    const before = h.calls.length
    h.shading.suspend(action)
    assert.equal(h.layer().children.length, 0, action)
    h.shading.resume(); await h.tick()
    assert.equal(h.calls.length, before + 1, action)
    assert.equal(h.layer().children.length, 2, action)
  }
  const before = h.calls.length
  h.shading.viewChanged() // set_review_balloons does not suspend the layer
  assert.equal(h.layer().children.length, 0)
  await h.tick(40)
  assert.equal(h.calls.length, before + 1)
  h.shading.suspend('insert_at_cursor'); h.shading.resume(); await h.tick(1000) // an edit command alone asks nothing
  assert.equal(h.calls.length, before + 1)
})
