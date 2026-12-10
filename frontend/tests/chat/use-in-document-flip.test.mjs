// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA 0.94.1 (#2116 retest, patrol 1202-1550): the Use in Document menu still opened up and hid its first
// item. The flip check stopped at the message's own overflow:hidden wrapper, whose top was far above the
// chat scroller because the message was partly scrolled off. Measured values from QA's run.
import test from 'node:test'
import assert from 'node:assert/strict'
import { visibleTop, menuPosition } from '../../src/utils/visibleTop.js'

const node = (top, overflowY, parentElement = null) => ({ overflowY, parentElement, getBoundingClientRect: () => ({ top }) })
const styleOf = n => ({ overflowY: n.overflowY })

test('a partly scrolled-off message: the chat scroller, not the message wrapper, bounds the menu', () => {
  const body = node(0, 'visible')
  const scroller = node(125, 'auto', body)
  const wrapper = node(-273, 'hidden', scroller) // .assistant-root-wrapper
  const actions = node(150, 'visible', wrapper)
  const menu = node(67, 'visible', actions)
  assert.equal(visibleTop(menu, styleOf), 125)
  assert.ok(67 < visibleTop(menu, styleOf), 'menu top 67 is above the scroller top 125, so it flips down')
})

test('nothing clips above the viewport: the bound is 0, and a visible menu stays up', () => {
  const menu = node(300, 'visible', node(200, 'visible', node(0, 'visible')))
  assert.equal(visibleTop(menu, styleOf), 0)
})

test('the tightest of several clipping ancestors wins', () => {
  const outer = node(40, 'hidden')
  const inner = node(90, 'scroll', outer)
  const deeper = node(60, 'clip', inner)
  assert.equal(visibleTop(node(0, 'visible', deeper), styleOf), 90)
})

// QA #2140 retest on the Neo (build 68ee495b3): trigger at y159 in a scroller 119-438, menu 88px tall.
// Flipped down, the absolute menu sat inside its answer's overflow:hidden wrapper (26-184) and only a
// 12px sliver showed; the fixed position below is outside every wrapper.
test('top of the chat: the menu opens below, fully inside the window, outside the answer wrapper', () => {
  const p = menuPosition({ trigger: { top: 159, bottom: 171 }, left: 40, height: 88, bound: 119, viewportHeight: 900 })
  assert.deepEqual(p, { top: 173, left: 40, below: true })
  assert.ok(p.top + 88 > 184, 'it extends past the wrapper bottom, which only a fixed menu survives')
})

test('room above: the menu opens upward, just above the trigger', () => {
  assert.deepEqual(menuPosition({ trigger: { top: 400, bottom: 412 }, left: 40, height: 88, bound: 119, viewportHeight: 900 }), { top: 310, left: 40, below: false })
})

test('a trigger near the window bottom with no room above never runs off-screen', () => {
  const p = menuPosition({ trigger: { top: 150, bottom: 162 }, left: 40, height: 88, bound: 140, viewportHeight: 200 })
  assert.equal(p.top, 108)
})
