// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { parseFileLinkUrl } from '../utils/evidenceLocator.js'

// A plain click on an evidence link opens the original (dev-board#1887). Wait
// out a double-click first so selecting a word in the anchor does not open it.
const PLAIN_EVIDENCE_DELAY_MS = 250

/** Qt positions the cursor; the host previews the link without navigating Writer. */
export function attachDocumentLinkClicks({ canvas, execute, send, cursorContext }) {
  if (!canvas) return () => {}
  const doc = canvas.ownerDocument
  const win = doc.defaultView
  const forwarded = new WeakSet()
  let down = null, generation = 0, timer = null
  function mouse(ev) {
    if (ev.target !== canvas || forwarded.has(ev)) return
    if (ev.type === 'mousedown') {
      generation++
      down = ev.button === 0 && !ev.shiftKey && !ev.altKey
        ? { x: ev.clientX, y: ev.clientY, metaKey: ev.metaKey, ctrlKey: ev.ctrlKey, generation, trusted: ev.isTrusted === true || ev.awdReplayed === true } : null
    }
    const d = down
    // Capture before Qt's canvas listeners. A modified click is a normal
    // positioning click to Qt, so #bookmarks/reference fields cannot jump first.
    if (d && (d.metaKey || d.ctrlKey)) {
      ev.preventDefault()
      ev.stopImmediatePropagation()
      const copy = new win.MouseEvent(ev.type, {
        bubbles: true, cancelable: true, clientX: ev.clientX, clientY: ev.clientY,
        screenX: ev.screenX, screenY: ev.screenY, button: ev.button, buttons: ev.buttons,
        detail: ev.detail, view: win,
      })
      forwarded.add(copy)
      canvas.dispatchEvent(copy)
    }
    if (ev.type !== 'mouseup') return
    down = null
    if (!d || ev.button !== 0 || ev.detail > 1 || Math.abs(ev.clientX - d.x) > 5 || Math.abs(ev.clientY - d.y) > 5) return
    clearTimeout(timer)
    timer = setTimeout(async () => {
      if (generation !== d.generation) return
      const meta = { metaKey: d.metaKey, ctrlKey: d.ctrlKey, clientX: d.x, clientY: d.y }
      // Ordinary clicks keep editing. Only explicit Cmd/Ctrl clicks activate.
      if (d.metaKey || d.ctrlKey) {
        try {
          const link = await execute('get_hyperlink_at_cursor', {})
          if (generation !== d.generation) return
          if (link?.success && link.url) {
            send({ __lo: 'lo-relay', type: 'open-url', url: link.url, target: link.target || null, meta })
            return // A hyperlink must not also open a competing entity card.
          }
        } catch (_) { /* Entity lookup remains available when there is no link. */ }
      }
      if (generation !== d.generation) return
      cursorContext(meta)
      // Plain clicks: LibreOffice only activates hyperlinks on Ctrl-click, so the
      // guest asks itself. Only real user clicks on evidence filelinks qualify;
      // synthetic clicks (selection drag, evidence drop) and ordinary links keep editing.
      if (d.metaKey || d.ctrlKey || !d.trusted) return
      await new Promise(r => setTimeout(r, PLAIN_EVIDENCE_DELAY_MS))
      if (generation !== d.generation) return
      try {
        const link = await execute('get_hyperlink_at_cursor', {})
        if (generation !== d.generation || !link?.success || !parseFileLinkUrl(link.url)) return
        send({ __lo: 'lo-relay', type: 'open-url', url: link.url, target: null, meta: { ...meta, plainClick: true } })
      } catch (_) { /* Lookup failure leaves the click as plain cursor positioning. */ }
    }, 150)
  }
  const invalidate = () => { generation++; down = null; clearTimeout(timer) }
  doc.addEventListener('mousedown', mouse, true)
  doc.addEventListener('mouseup', mouse, true)
  doc.addEventListener('keydown', invalidate, true)
  doc.addEventListener('wheel', invalidate, true)
  win.addEventListener('blur', invalidate)
  return () => {
    invalidate()
    doc.removeEventListener('mousedown', mouse, true)
    doc.removeEventListener('mouseup', mouse, true)
    doc.removeEventListener('keydown', invalidate, true)
    doc.removeEventListener('wheel', invalidate, true)
    win.removeEventListener('blur', invalidate)
  }
}
