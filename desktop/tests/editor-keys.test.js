// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3178: the window learns that a key was pressed in an editor page, and nothing more than that.
const test = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const { reportEditorKeys } = require('../main/editor-keys')

function desk() {
  const win = Object.assign(new EventEmitter(), { sent: [], gone: false, isDestroyed: () => win.gone, send: (...a) => win.sent.push(a) })
  reportEditorKeys(win, guest => guest.editor)
  const attach = (id, editor) => { const g = Object.assign(new EventEmitter(), { id, editor }); win.emit('did-attach-webview', {}, g); return g }
  return { win, attach }
}
const press = (to, type = 'keyDown') => {
  const event = { stopped: false, preventDefault() { this.stopped = true } }
  to.emit('before-input-event', event, { type, key: '密', code: 'KeyA', meta: true })
  return event
}

test('a key in an editor page: which editor, not which key; the key still goes to the page', () => {
  const { win, attach } = desk()
  const event = press(attach(7, true))
  assert.deepEqual(win.sent, [['checkba:editor-key', 7]])
  assert.equal(event.stopped, false)
})
test('keys anywhere else say nothing: the window itself (file tree, chat, search), another embedded page, a key going up', () => {
  const { win, attach } = desk()
  const editor = attach(7, true)
  press(win); press(attach(8, false)); press(editor, 'keyUp')
  assert.deepEqual(win.sent, [])
})
test('the window is gone: nothing is sent to it', () => {
  const { win, attach } = desk()
  const editor = attach(7, true)
  win.gone = true
  press(editor)
  assert.deepEqual(win.sent, [])
})
