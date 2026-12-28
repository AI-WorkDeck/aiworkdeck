// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// v-glass-through: the project menu lets the desktop through, like the side bar it lies on (dev-board#2764).
//
// The side bar gets an opening of exactly the size of the menu, so the glass of the window shows there instead of a
// blurred copy of the file list. For that the menu is kept inside the side bar. Where that is not possible (side bar
// closed or too narrow, window not glass) it is an ordinary awd-float.
// Only the side bar, not the whole page: an opening in the page cost 4.5 ms per frame while the menu moved.
import { APP_GLASS_EVENT } from './glass.js'

/** Everything except a rounded rectangle, as a CSS path for the clipped element (its own size: width, height). */
export function openingPath({ width, height }, { x, y, w, h, r }) {
  const n = (v) => Math.round(v * 100) / 100
  const arc = (dx, dy) => `a${n(r)} ${n(r)} 0 0 1 ${n(dx)} ${n(dy)}`
  return `path(evenodd, "M0 0H${n(width)}V${n(height)}H0Z M${n(x + r)} ${n(y)}h${n(w - 2 * r)}${arc(r, r)}v${n(h - 2 * r)}${arc(-r, r)}h${n(2 * r - w)}${arc(-r, -r)}v${n(2 * r - h)}${arc(r, -r)}Z")`
}

const GAP = 8
const NARROWEST = 200

const open = new Map() // menu -> { pane, refresh, observer }

function show(menu, pane) {
  const glass = document.documentElement.hasAttribute('data-glass-window')
  menu.style.maxWidth = menu.style.minWidth = ''
  const p = pane.getBoundingClientRect()
  let m = menu.getBoundingClientRect()
  const rtl = getComputedStyle(menu).direction === 'rtl'
  const room = (rtl ? m.right - p.left : p.right - m.left) - GAP
  const fits = glass && room >= NARROWEST && (rtl ? m.right <= p.right : m.left >= p.left)
  if (fits) {
    menu.style.minWidth = '0'
    menu.style.maxWidth = `${room}px`
    m = menu.getBoundingClientRect()
  }
  // Measured in the first frame of its opening glide (awd-float-in): the opening belongs where the menu comes to rest.
  const glide = parseFloat(getComputedStyle(menu).translate.split(' ')[1]) || 0
  m = new DOMRect(m.x, m.y - glide, m.width, m.height)
  const through = fits && m.top >= p.top - GAP && m.bottom <= p.bottom // it begins a little above, at the title bar
  menu.toggleAttribute('data-glass-through', through)
  const r = Math.min(parseFloat(getComputedStyle(menu).borderTopLeftRadius) || 0, m.width / 2, m.height / 2)
  pane.style.clipPath = through ? openingPath(p, { x: m.left - p.left, y: m.top - p.top, w: m.width, h: m.height, r }) : ''
}

export const vGlassThrough = {
  mounted(menu) {
    const pane = menu.closest('.page-project-overview')?.querySelector('.sidebar-left')
    if (!pane) return
    let last = ''
    const size = () => [menu.offsetWidth, menu.offsetHeight, pane.offsetWidth, pane.offsetHeight, document.documentElement.hasAttribute('data-glass-window')].join()
    const refresh = () => { // the observer reports once more right after mounting: measure only what changed
      if (size() === last) return
      show(menu, pane)
      last = size()
    }
    const observer = new ResizeObserver(refresh) // the list of matters arrives later; the side bar can change its width
    open.set(menu, { pane, refresh, observer })
    observer.observe(menu)
    observer.observe(pane)
    uni.$on(APP_GLASS_EVENT, refresh)
    refresh()
  },
  beforeUnmount(menu) {
    const entry = open.get(menu)
    if (!entry) return
    entry.observer.disconnect()
    uni.$off(APP_GLASS_EVENT, entry.refresh)
    entry.pane.style.clipPath = ''
    open.delete(menu)
  },
}
