// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Frosted glass (dev-board#2764): the setting Off / Frosted / Clear and what of it is shown right now.
//
// The setting lives in storage. What is shown is on <html>: data-glass (menus blur what is behind them) and
// data-glass-window (the window is see-through). styles/glass.css does the rest.
// The window effect belongs to the desktop shell (desktop/main/window-glass.js), which also knows when the system
// speaks against glass. The media queries below cover the browser version and older shells.
//
// No import of host.js, for the same reason as appTheme.js: this runs before the first frame.
import { GLASS } from '../config/brand.js'

export const APP_GLASS_KEY = 'awd_glass'
export const APP_GLASS_EVENT = 'awd-glass-changed'
export const GLASS_MODES = ['off', 'frosted', 'clear']
/** 'due' for people who had the app before glass came: they keep the solid look and are told once. */
const HINT_KEY = 'awd_glass_hint'
/** Written while the app starts for the first time, so they do not show that it was used before. */
const FIRST_START_KEYS = ['app_language', 'app_language_manual', '__DC_STAT_UUID']
const AGAINST = ['(prefers-reduced-transparency: reduce)', '(prefers-contrast: more)', '(forced-colors: active)']

let mode = ''
let shell = { window: false, blocked: '' }
let turn = 0

const bridge = () => (typeof window !== 'undefined' && window.checkbaDesktop && window.checkbaDesktop.glass) || null

/**
 * The first start of a version with glass: a new install begins with Frosted, an update stays Off and gets one hint.
 * Only in a desktop shell that knows the see-through window; the browser version starts Off.
 */
function decideDefault() {
  if (!bridge()) return
  try {
    const { keys } = uni.getStorageInfoSync()
    if (keys.includes(APP_GLASS_KEY)) return
    const usedBefore = keys.some((key) => !FIRST_START_KEYS.includes(key))
    uni.setStorageSync(APP_GLASS_KEY, usedBefore ? 'off' : 'frosted')
    if (usedBefore) uni.setStorageSync(HINT_KEY, 'due')
  } catch (e) { /* no storage: off */ }
}

/** True once, for the hint that glass exists. Not while the system would show it solid anyway. */
export function takeGlassHint() {
  try {
    if (!GLASS || uni.getStorageSync(HINT_KEY) !== 'due') return false
    if (getGlassMode() === 'off' && glassBlocked()) return false
    uni.setStorageSync(HINT_KEY, 'shown')
    return getGlassMode() === 'off'
  } catch (e) { return false }
}

export function getGlassMode() {
  if (!GLASS) return 'off'
  if (!mode) {
    let stored = ''
    try { stored = uni.getStorageSync(APP_GLASS_KEY) } catch (e) { /* no storage: off */ }
    mode = GLASS_MODES.includes(stored) ? stored : 'off'
  }
  return mode
}

/** True while the system asks for solid surfaces (reduced transparency, more contrast, saving power). */
export function glassBlocked() {
  if (shell.blocked) return true
  try { return AGAINST.some((query) => window.matchMedia(query).matches) } catch (e) { return false }
}

/** The filter that glass.css refers to: keeps the colours and makes everything opaque. */
function addFilter() {
  if (document.getElementById('awd-glass-opaque')) return
  const holder = document.createElement('div')
  holder.innerHTML = '<svg width="0" height="0" style="position:absolute" aria-hidden="true"><filter id="awd-glass-opaque" color-interpolation-filters="sRGB"><feComponentTransfer><feFuncA type="linear" slope="0" intercept="1"/></feComponentTransfer></filter></svg>'
  document.body.appendChild(holder.firstChild)
}

function paint() {
  try {
    const el = document.documentElement
    const shown = glassBlocked() ? 'off' : getGlassMode()
    if (shown !== 'off') addFilter()
    if (shown === 'off') el.removeAttribute('data-glass')
    else el.setAttribute('data-glass', shown)
    el.toggleAttribute('data-glass-window', shown !== 'off' && shell.window)
  } catch (e) { /* no DOM (mini program) */ }
}

function changed() {
  paint()
  try { uni.$emit(APP_GLASS_EVENT) } catch (e) { /* ignore */ }
}

/** The page may only become transparent once the window behind it is glass, and must be solid again before it is not. */
async function applyToShell() {
  const b = bridge()
  if (!b) return
  const mine = ++turn
  try {
    const state = await b.set(getGlassMode())
    if (mine === turn && state) { shell = state; changed() }
  } catch (e) { /* an older shell: menus only */ }
}

export function initGlass() {
  if (!GLASS) return
  decideDefault()
  try { for (const query of AGAINST) window.matchMedia(query).addEventListener('change', changed) } catch (e) { /* ignore */ }
  const b = bridge()
  if (b && b.onState) b.onState((state) => { if (state) { shell = state; changed() } })
  paint()
  applyToShell()
}

export function setGlassMode(next) {
  if (!GLASS || !GLASS_MODES.includes(next)) return getGlassMode()
  mode = next
  try { uni.setStorageSync(APP_GLASS_KEY, next) } catch (e) { console.warn('[glass] persist failed:', e) }
  changed()
  applyToShell()
  return mode
}
