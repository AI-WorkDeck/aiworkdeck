// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2750: the editor page must not take the keyboard from the host while a document opens.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { installFocusGuard } from '../../src/composables/zetaOfficeFocusGuard.js'

function page(hasFocus) {
  const taken = []
  class HTMLElement { constructor(name) { this.name = name } focus(opts) { taken.push([this.name, opts]) } }
  const state = { hasFocus }
  return { taken, state, el: (name) => new HTMLElement(name), win: { HTMLElement, document: { hasFocus: () => state.hasFocus } } }
}

test('while the keyboard is elsewhere, neither the engine nor the overlay takes it', () => {
  const p = page(false)
  installFocusGuard(p.win)
  p.el('qtcanvas').focus()
  p.el('ime').focus()
  assert.deepEqual(p.taken, [])
})

test('once the user is in the page, focus works as before', () => {
  const p = page(true)
  installFocusGuard(p.win)
  p.el('ime').focus({ preventScroll: true })
  assert.deepEqual(p.taken, [['ime', { preventScroll: true }]])
})

test('the host can hand the keyboard over, for that call only', () => {
  const p = page(false)
  const guard = installFocusGuard(p.win)
  guard.allow(() => p.el('ime').focus())
  assert.throws(() => guard.allow(() => { throw new Error('x') }))
  p.el('qtcanvas').focus()
  assert.deepEqual(p.taken.map(t => t[0]), ['ime'])
})

test('the editor page installs it before the engine starts, and focus-editor goes through allow()', () => {
  const src = readFileSync(new URL('../../src/zetaoffice/editor-main.js', import.meta.url), 'utf8')
  const at = src.indexOf('installFocusGuard(window)')
  assert.ok(at > 0 && at < src.lastIndexOf('startEditorEndpoint('))
  const relay = src.slice(src.indexOf("msg.type === 'focus-editor'"), src.indexOf("msg.type === 'paint-sync'"))
  assert.match(relay, /focusGuard\.allow\(take\)/)
})
