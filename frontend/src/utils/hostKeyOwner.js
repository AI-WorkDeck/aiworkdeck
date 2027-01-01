// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: for a key that lands on a control of the workbench (the file list, a button, a box) right after the
// document was clicked. The click reaches the editor page late, the control still has the keyboard, and only the editor
// page knows of the click. This side says when it was pressed itself and how the keyboard came here; the editor page
// compares (zetaOfficeInputOrder.js askKey). Wall clock times: the two pages have clocks of their own.

export const eventWall = e => Date.now() - (performance.now() - e.timeStamp)

/** isDocument(target): the editor's own frame; focus going there is not focus over here. */
export function createHostPressWatch(win, isDocument) {
  let acting = 0, press = 0, focus = 0
  const onInput = e => {
    if (!e.isTrusted) return
    const mine = acting = eventWall(e)
    if (e.type === 'pointerdown') press = Math.max(press, mine)
    setTimeout(() => { if (acting === mine) acting = 0 }, 0)
  }
  const onFocus = e => {
    if (isDocument(e.target === win ? win.document.activeElement : e.target)) return
    if (acting) press = Math.max(press, acting) // the user moved the keyboard: as good as a press
    else focus = Date.now()
  }
  const types = ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click', 'keydown']
  for (const t of types) win.addEventListener(t, onInput, true)
  win.addEventListener('focus', onFocus, true)
  return {
    /** press: the last press here, or key that moved the keyboard here. focus: the keyboard came here by itself. 0: never */
    times: () => ({ press, focus }),
    stop() {
      for (const t of types) win.removeEventListener(t, onInput, true)
      win.removeEventListener('focus', onFocus, true)
    },
  }
}

const NOT_TEXT = /^(button|checkbox|radio|submit|reset|range|color|file|image)$/i
/** { box: text goes into it, secret: a password, used: the control does something with this key itself }; read after the key was handled */
export function keyAtControl(event) {
  const el = event.target, tag = String(el?.tagName || '').toUpperCase()
  const box = !!el?.isContentEditable || tag === 'TEXTAREA' || tag === 'SELECT' || (tag === 'INPUT' && !NOT_TEXT.test(el.type || ''))
  const pressable = /^( |Enter)$/.test(event.key) && !!el?.closest?.('button, a, summary, input')
  return { box, secret: tag === 'INPUT' && /^password$/i.test(el.type || ''), used: event.defaultPrevented || pressable }
}
