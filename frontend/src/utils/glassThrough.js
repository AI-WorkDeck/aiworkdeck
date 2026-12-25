// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// v-glass-through: a fly-out of the title bar lets the desktop through, like the frame does (dev-board#2764).
//
// The page below the title bar gets an opening of exactly the size of the menu, so the glass of the window shows there
// instead of a blurred copy of the page. Only while the window is glass; otherwise the menu is an ordinary awd-float.
// Not for menus inside the page: the opening would cut them as well.
import { APP_GLASS_EVENT } from './glass.js'

/** Everything except a rounded rectangle, as a CSS path for the clipped element (its own size: width, height). */
export function openingPath({ width, height }, { x, y, w, h, r }) {
  const n = (v) => Math.round(v * 100) / 100
  const arc = (dx, dy) => `a${n(r)} ${n(r)} 0 0 1 ${n(dx)} ${n(dy)}`
  return `path(evenodd, "M0 0H${n(width)}V${n(height)}H0Z M${n(x + r)} ${n(y)}h${n(w - 2 * r)}${arc(r, r)}v${n(h - 2 * r)}${arc(-r, r)}h${n(2 * r - w)}${arc(-r, -r)}v${n(2 * r - h)}${arc(r, -r)}Z")`
}

const open = new Map() // menu -> { page, update, observer }

function update(menu) {
  const { page } = open.get(menu)
  const glass = document.documentElement.hasAttribute('data-glass-window')
  menu.toggleAttribute('data-glass-through', glass)
  if (!glass) { page.style.clipPath = ''; return }
  const p = page.getBoundingClientRect()
  const m = menu.getBoundingClientRect()
  const r = Math.min(parseFloat(getComputedStyle(menu).borderTopLeftRadius) || 0, m.width / 2, m.height / 2)
  page.style.clipPath = openingPath(p, { x: m.left - p.left, y: m.top - p.top, w: m.width, h: m.height, r })
}

export const vGlassThrough = {
  mounted(menu) {
    const page = menu.closest('.project-header')?.parentElement?.querySelector(':scope > .main-layout')
    if (!page) return
    const refresh = () => update(menu)
    const observer = new ResizeObserver(refresh) // the list of matters arrives later; the window may change its size
    open.set(menu, { page, refresh, observer })
    observer.observe(menu)
    observer.observe(page)
    uni.$on(APP_GLASS_EVENT, refresh)
    refresh()
  },
  beforeUnmount(menu) {
    const entry = open.get(menu)
    if (!entry) return
    entry.observer.disconnect()
    uni.$off(APP_GLASS_EVENT, entry.refresh)
    entry.page.style.clipPath = ''
    open.delete(menu)
  },
}
