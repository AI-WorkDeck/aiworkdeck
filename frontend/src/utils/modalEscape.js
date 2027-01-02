// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// v-awd-modal: every hand-drawn host modal closes on Escape and gives focus back to the
// element that opened it (dev-board#2154). AwdDialog already does both; the hand-drawn masks
// (payment dialogs, collab, version, chat...) did neither.
//
//   <div v-if="visible" class="awd-mask" v-awd-modal="close">   Esc calls close(), focus returns
//   <div v-if="visible" class="awd-mask" v-awd-modal>           focus return only (the modal
//                                                                already handles Esc itself)
//   v-awd-modal="false"                                         not a modal (e.g. an inline mode)
//
// - Only the topmost open modal gets Esc. A focus-only modal on top still blocks Esc from
//   reaching the modal under it.
// - An AwdDialog (.awd-dlg-mask) opened over a modal handles Esc itself: this listener yields.
// - Esc while an IME is composing belongs to the IME.
// - Closed by a click on its mask: the click was made outside, focus stays there. Back on the trigger, the keys
//   meant for the document would go to that button without a word (dev-board#3203).
// - Otherwise, on unmount, focus goes back to the trigger only when nothing else took it (same rule as
//   AwdDialog.vue), so a dialog that opens the next dialog keeps its focus.

import { documentMask } from './outsidePress.js'

const stack = []
let listening = false

function awdDialogOpen() {
  try { return !!document.querySelector('.awd-dlg-mask') } catch (e) { return false }
}

export function onModalKeydown(e) {
  if (e.key !== 'Escape' || e.defaultPrevented || e.isComposing || e.keyCode === 229) return
  if (awdDialogOpen()) return
  const top = stack[stack.length - 1]
  if (!top || typeof top.onEscape !== 'function') return
  e.preventDefault()
  e.stopPropagation()
  top.onEscape()
}

// what the user did last: pressed on the mask of an open modal, or anything else
let pressedMask = null
function onInput(e) { pressedMask = e.type === 'pointerdown' && e.target?.__awdModal ? e.target : null }

function listen(on) {
  const how = on ? 'addEventListener' : 'removeEventListener'
  window[how]('keydown', onInput, true)
  window[how]('keydown', onModalKeydown, true)
  window[how]('pointerdown', onInput, true)
  listening = on
}

function restoreFocus(trigger) {
  setTimeout(() => {
    try {
      const active = document.activeElement
      if (active && active !== document.body) return
      if (trigger && trigger.isConnected && typeof trigger.focus === 'function') trigger.focus()
    } catch (e) { /* ignore */ }
  }, 0)
}

export const vAwdModal = {
  beforeMount: documentMask.beforeMount,
  mounted(el, binding) {
    if (binding.value === false) return
    el.addEventListener?.('awd-mask-failed', () => {
      if (typeof el.__awdModal?.onEscape === 'function') el.__awdModal.onEscape()
    }, { once: true })
    documentMask.mounted(el)
    let trigger = null
    try { trigger = document.activeElement } catch (e) { /* ignore */ }
    const entry = { el, onEscape: binding.value, trigger }
    el.__awdModal = entry
    stack.push(entry)
    if (!listening) listen(true)
  },
  updated(el, binding) {
    if (el.__awdModal) el.__awdModal.onEscape = binding.value
  },
  beforeUnmount(el) {
    const returning = documentMask.restores(el)
    documentMask.beforeUnmount(el)
    const entry = el.__awdModal
    if (!entry) return
    const i = stack.indexOf(entry)
    if (i >= 0) stack.splice(i, 1)
    delete el.__awdModal
    if (!stack.length && listening) listen(false)
    if (!returning && pressedMask !== el) restoreFocus(entry.trigger)
  },
}

// for tests
export function _openModals() { return stack.length }
