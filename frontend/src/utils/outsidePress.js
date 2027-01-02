// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Menus that close on a click outside, and that click when it was meant for the document (dev-board#3203).
//
// Each of them lays a transparent mask over the whole window. Clicking the document with a menu open therefore only
// closed the menu: the caret stayed where it was, the keyboard went back to the button that had opened the menu, and what
// was typed next was lost without a word. Now the click is the document's and closes the menu as well:
//
//   <view v-if="open" class="some-mask" v-awd-outside @tap="open = false">    with or without the menu inside it
//
//   - The mask itself lets everything through. A shield in it takes the clicks, with an opening where a document is, so
//     a press there lands on the document like any other, caret, selection and keyboard included.
//   - The editor page reports the press and every open mask is clicked, which closes each menu its own way.
//   - Some give the keyboard back to their button. The press decides where it is, so it goes back to the document.
//   - No opening while something else covers the document, such as the dialog that a drop-down belongs to.
// With a menu open the keyboard still belongs to the menu (modalFocusGuard.js, menuOver) until the document is pressed.
// A press that a dialog in front of the document takes is another matter: pressMissedDocument, LibreOfficeEditor.vue.

const TAKE_BACK_MS = 300
const BACK_TIMES = 3 // for one press
const documents = new Set() // { frame(), root(), usable(), focus() }
const masks = new Map()     // mask -> { shield, path }
let frames = 0

const rectOf = el => el.getBoundingClientRect()
const covers = (a, b) => {
  const left = Math.max(b.left, 0), top = Math.max(b.top, 0), right = Math.min(b.right, innerWidth), bottom = Math.min(b.bottom, innerHeight)
  return a.left <= left + 1 && a.top <= top + 1 && a.right >= right - 1 && a.bottom >= bottom - 1
}
const shownFrame = doc => {
  const frame = doc.usable() ? doc.frame() : null
  if (!frame || !frame.isConnected || getComputedStyle(frame).visibility === 'hidden') return null
  const r = rectOf(frame)
  return r.width > 8 && r.height > 8 && r.right > 0 && r.bottom > 0 && r.left < innerWidth && r.top < innerHeight ? frame : null
}

/** An editor on the page. Returns the way to take it off again. */
export function addDocument(doc) {
  documents.add(doc)
  return () => documents.delete(doc)
}

// something other than a menu of ours lies over all of it
function covered(frame, r) {
  const x = (Math.max(r.left, 0) + Math.min(r.right, innerWidth)) / 2, y = (Math.max(r.top, 0) + Math.min(r.bottom, innerHeight)) / 2
  for (const el of document.elementsFromPoint(x, y)) {
    if (el === frame || el.contains(frame)) return false
    if (![...masks.keys()].some(m => m.contains(el)) && getComputedStyle(el).position === 'fixed' && covers(rectOf(el), r)) return true
  }
  return true // not on screen at all
}

/** Everything but the documents, as a CSS path for an element at `at`. */
export function shieldPath(at, openings) {
  const n = v => Math.round(v * 100) / 100
  const box = (x, y, w, h) => `M${n(x)} ${n(y)}h${n(w)}v${n(h)}h${n(-w)}Z`
  return `path(evenodd, "${box(0, 0, at.width, at.height)}${openings.map(r => box(r.left - at.left, r.top - at.top, r.width, r.height)).join('')}")`
}

/** The open menu's mask that lets this point of the frame through: for the keyboard it is still in front. */
export function menuOver(x, y) {
  for (const [mask, { path }] of masks) {
    const r = path ? rectOf(mask) : null
    if (r && x >= r.left && x < r.right && y >= r.top && y < r.bottom) return mask
  }
  return null
}
/** Is it, or does it hold, a menu with an opening? */
export const hasOpening = layer => [...masks].some(([mask, { path }]) => path && layer.contains(mask))

function place() {
  const openings = [...documents].map(shownFrame).filter(Boolean).map(f => [f, rectOf(f)]).filter(([f, r]) => !covered(f, r)).map(([, r]) => r)
  for (const mask of masks.values()) {
    const path = openings.length ? shieldPath(rectOf(mask.shield), openings) : ''
    if (path !== mask.path) mask.shield.style.clipPath = mask.path = path
  }
}
function follow() { // the layout can change under an open menu
  frames = 0
  if (!masks.size) return
  place()
  frames = requestAnimationFrame(follow)
}

export const vAwdOutside = {
  mounted(el) {
    const shield = document.createElement('div')
    shield.dataset.awdShield = ''
    el.dataset.awdOutside = '' // App.vue: pointer-events
    el.prepend(shield)
    masks.set(el, { shield, path: '' })
    place()
    if (!frames) frames = requestAnimationFrame(follow)
  },
  beforeUnmount(el) {
    masks.get(el)?.shield.remove()
    masks.delete(el)
  },
}

function close(open, doc) {
  if (!open.length) return
  if (doc) keepKeyboard(doc)
  for (const mask of open) mask.click()
  if (doc && document.activeElement !== doc.frame()) doc.focus()
}
// Until the user does something else. Back at once, so no key can arrive in between.
function keepKeyboard(doc) {
  const back = e => { if (e.target !== doc.frame()) doc.focus() }
  const end = e => {
    if (e && (!e.isTrusted || (e.type === 'keydown' && e.key !== 'Tab'))) return
    clearTimeout(timer)
    for (const [type, on] of all) window.removeEventListener(type, on, true)
  }
  const all = [['focusin', back], ['pointerdown', end], ['keydown', end]]
  const timer = setTimeout(end, TAKE_BACK_MS)
  for (const [type, on] of all) window.addEventListener(type, on, true)
}

// A plugin's page may focus its own field a moment after it opened, when the user has already clicked back into the
// document. What was typed then went to that page, where neither the editor nor the host can see it. So a plugin that was
// on screen when the document was pressed does not get the keyboard unless the user goes there. Going there, by a click
// or from the host, always gives this window the focus first; a page that takes it goes straight from editor to plugin.
let userWent = false
const pluginPage = el => !!el?.matches?.('iframe.plugin-iframe')
function giveBack(doc) {
  if (userWent || !doc.plugins?.has(document.activeElement) || !doc.usable() || doc.backs >= BACK_TIMES) return
  doc.backs++
  doc.focus()
}
if (typeof window !== 'undefined') {
  window.addEventListener('focus', e => {
    if (e.target === window) userWent = true
    else if ([...documents].some(d => d.frame() === e.target)) userWent = false
  }, true)
  window.addEventListener('blur', e => {
    const doc = pluginPage(document.activeElement) && [...documents].find(d => d.frame() === e.target)
    if (doc) giveBack(doc)
  }, true)
}

/** The editor page says it was pressed. */
export function documentPressed(doc) {
  const pending = failedReleases.get(doc)
  failedReleases.delete(doc)
  pending?.forEach(retry => retry())
  doc.plugins = new Set([...document.querySelectorAll('iframe.plugin-iframe')].filter(f => f.getClientRects().length))
  doc.backs = 0
  close([...masks.keys()], doc)
  if (document.activeElement === doc.frame()) userWent = false
  else giveBack(doc) // it was quicker than this message
}

// What floats over the document inside the editor is under the opening too.
if (typeof window !== 'undefined') window.addEventListener('pointerdown', e => {
  if (!masks.size || !e.isTrusted) return
  const root = [...documents].map(d => d.root()).find(r => r?.contains(e.target))
  if (root) close([...masks.keys()].filter(m => !root.contains(m)))
}, true)

/** A press where this document is, taken by something that lies over all of it: the document never hears of it. */
export function pressMissedDocument(e, doc) {
  const frame = shownFrame(doc), el = e.target
  if (!frame || !el?.getBoundingClientRect || el === frame || el.contains(frame)) return false
  const r = rectOf(frame)
  return e.clientX >= r.left && e.clientX < r.right && e.clientY >= r.top && e.clientY < r.bottom && covers(rectOf(el), r)
}

// A modal can take a press before its host even dispatches pointerdown. Keep
// it out of hit testing until every intersecting editor has closed its gate.
export function documentUncovered(doc) {
  const frame = doc && shownFrame(doc)
  return !!frame && !covered(frame, rectOf(frame))
}

const failedReleases = new WeakMap()
async function releaseMask({ doc, owner, request, missed, missedGeneration }) {
  const close = { ...request, open: false, missed, missedGeneration }
  for (let attempt = 0; attempt < 3; attempt++) {
    if (owner.attached?.() === false) return false
    try {
      const reply = await owner.send(close)
      if (reply?.success) {
        if (reply.id === request.id && reply.documentGeneration === request.documentGeneration) return true
        break
      }
    } catch (_) { /* transport lost the reply */ }
  }
  const pending = failedReleases.get(doc) || new Set()
  pending.add(() => releaseMask({ doc, owner, request, missed, missedGeneration }))
  failedReleases.set(doc, pending)
  owner.failed?.()
  return false
}

const coversInFlight = new WeakMap()
let maskSequence = 0
export const documentMask = {
  beforeMount(el, binding) {
    if (binding?.value === false || ![...documents].some(d => d.protect && shownFrame(d))) return
    const state = { visibility: el.style.visibility, inert: !!el.inert, locks: [] }
    el.inert = true
    el.style.visibility = 'hidden'
    coversInFlight.set(el, state)
  },
  mounted(el) {
    const state = coversInFlight.get(el)
    if (!state) return
    const r = rectOf(el)
    const reveal = () => {
      if (coversInFlight.get(el) !== state) return
      el.inert = state.inert
      el.style.visibility = state.visibility
      el.dispatchEvent(new Event('awd-mask-ready'))
    }
    for (const doc of documents) {
      const frame = doc.protect && shownFrame(doc)
      if (!frame) continue
      const f = rectOf(frame)
      if (Math.max(r.left, f.left) >= Math.min(r.right, f.right) || Math.max(r.top, f.top) >= Math.min(r.bottom, f.bottom)) continue
      const owner = doc.protect()
      if (!owner) continue
      const request = { id: crypto.randomUUID(), sequence: ++maskSequence, documentGeneration: owner.generation }
      const lock = { doc, owner, request, missed: false, restore: document.activeElement === frame }
      state.locks.push(lock)
      el.addEventListener('pointerdown', e => {
        if (e.target !== el || e.button !== 0) return
        const box = rectOf(frame)
        if (e.clientX >= box.left && e.clientX < box.right && e.clientY >= box.top && e.clientY < box.bottom) {
          lock.missed = true
          lock.missedGeneration = owner.generationNow ? owner.generationNow() : owner.generation
        }
      }, true)
    }
    if (!state.locks.length) { reveal(); return }
    Promise.all(state.locks.map(async ({ owner, request }) => {
      const reply = await owner.send({ ...request, open: true })
      if (owner.current?.() === false || !reply?.success || reply.id !== request.id || reply.documentGeneration !== request.documentGeneration) throw Error('mask not armed')
    })).then(reveal, () => {
      if (coversInFlight.get(el) !== state) return
      for (const { owner } of state.locks) owner.failed?.()
      documentMask.beforeUnmount(el)
      el.dispatchEvent(new Event('awd-mask-failed'))
    })
  },
  restores(el) {
    return coversInFlight.get(el)?.locks.some(lock => lock.restore)
  },
  beforeUnmount(el) {
    const state = coversInFlight.get(el)
    if (!state) return
    coversInFlight.delete(el)
    for (const lock of state.locks) {
      const { owner, missed, restore } = lock
      const released = releaseMask(lock)
      // Vue removes the focused button after beforeUnmount. Give the keyboard
      // back before the next host keydown, but never steal it from another box.
      if (restore && !missed) queueMicrotask(() => {
        if (document.activeElement === document.body) owner.restore?.(released)
      })
    }
  },
}
