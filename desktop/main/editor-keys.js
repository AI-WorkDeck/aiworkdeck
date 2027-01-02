// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tells the window that a key was pressed in a document editor (dev-board#3178). The editor page reports its keys
// itself, but a page whose whole process has stopped reports nothing, and the window went on saying "saved". The main
// process sees the key before the page gets it. Only the fact goes out: not which key, and nothing is logged.
function reportEditorKeys(windowContents, isEditor) {
  windowContents.on('did-attach-webview', (_event, guest) => {
    if (!isEditor(guest)) return
    const id = guest.id
    guest.on('before-input-event', (_e, input) => {
      if (input?.type === 'keyDown' && !windowContents.isDestroyed()) windowContents.send('checkba:editor-key', id)
    })
  })
}

module.exports = { reportEditorKeys }
