// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The see-through window (dev-board#2764): vibrancy on macOS, acrylic on Windows 11. Other systems have no such
// effect, so there the window stays solid and only menus blur (frontend/src/styles/glass.css).
//
// The renderer owns the setting and sends it; this keeps the last one in prefs, so that the next window is glass from
// its first frame. set() answers { window, blocked }: whether the window is see-through now, and why glass is off
// although it was asked for ('' | 'transparency' | 'contrast' | 'power').

const PREF_KEY = 'windowGlass'
const MODES = ['off', 'frosted', 'clear']
const CLEAR = '#00000000'
/** The macOS materials that let the desktop through best, measured over plain and busy pictures (dev-board#2764). */
const MATERIAL = { frosted: 'popover', clear: 'fullscreen-ui' }
/** Windows 11 22H2, the first build where a window can ask for acrylic. */
const ACRYLIC_BUILD = 22621

function windowEffect(platform, release) {
  if (platform === 'darwin') return 'vibrancy'
  if (platform === 'win32' && Number(String(release).split('.')[2]) >= ACRYLIC_BUILD) return 'acrylic'
  return ''
}

function createWindowGlass({ platform, release, nativeTheme, powerMonitor, execFile, prefs, solidColour, getWindow, onChange, enabled = true }) {
  const effect = enabled ? windowEffect(platform, release) : ''
  let mode = 'off'
  let savingPower = false
  let powerRead = 0
  let shown = ''
  let remembered = false

  const blocked = () => {
    if (nativeTheme.prefersReducedTransparency) return 'transparency'
    if (nativeTheme.shouldUseHighContrastColors || nativeTheme.inForcedColorsMode) return 'contrast'
    return savingPower ? 'power' : ''
  }
  // Nothing is behind a full-screen window: glass would only show as a dull grey there.
  const fullScreen = () => { const win = getWindow(); return !!win && !win.isDestroyed() && win.isFullScreen() }
  const isGlass = () => !!effect && mode !== 'off' && !blocked() && !fullScreen()
  /** The kind of glass the window should have now, '' for solid. */
  const wanted = () => (isGlass() ? mode : '')
  const state = () => ({ window: isGlass(), blocked: mode === 'off' ? '' : blocked() })

  /** Options for a new window. The page has not sent the setting yet, so the first window takes the remembered one. */
  function windowOptions() {
    if (!remembered) {
      remembered = true
      try { const last = prefs().get(PREF_KEY, 'off'); if (enabled && MODES.includes(last)) mode = last } catch (e) { /* off */ }
    }
    if (!effect) return { backgroundColor: solidColour() }
    // The effect must be there when the window is created, also when the setting is Off: a window that gets it later
    // is not cleared between frames, and every open menu then paints the see-through parts solid (Electron 45).
    // created() takes it away again.
    shown = isGlass() ? mode : 'frosted'
    return { backgroundColor: CLEAR, ...(effect === 'vibrancy' ? { vibrancy: MATERIAL[shown] } : { backgroundMaterial: 'acrylic' }) }
  }

  /** To call right after the window was created with windowOptions(). */
  function created() { apply() }

  function apply() {
    const win = getWindow()
    const want = wanted()
    if (!win || win.isDestroyed() || want === shown) return
    shown = want
    if (effect === 'vibrancy') win.setVibrancy(want ? MATERIAL[want] : null)
    else if (effect === 'acrylic') win.setBackgroundMaterial(want ? 'acrylic' : 'none')
    win.setBackgroundColor(want ? CLEAR : solidColour())
  }

  /** Something outside the setting changed: the system's wishes or full screen. */
  function changed() {
    if (!effect || mode === 'off') return
    // Solid first in the page, then in the window: the other way round shows a black frame.
    if (isGlass()) apply()
    onChange(state())
    if (!isGlass()) setTimeout(apply, 120)
  }

  function set(next) {
    mode = enabled && MODES.includes(next) ? next : 'off'
    try { prefs().set(PREF_KEY, mode) } catch (e) { /* asked for again on the next start */ }
    if (isGlass()) apply()
    else setTimeout(apply, 120)
    return state()
  }

  /** Low Power Mode of macOS. Windows switches acrylic off by itself in battery saver. */
  function readPower() {
    if (platform !== 'darwin') return
    const mine = ++powerRead
    execFile('/usr/bin/pmset', ['-g'], { timeout: 3000 }, (err, out) => {
      if (err || mine !== powerRead) return // no answer, or an older one than we already asked for
      const saving = /^\s*lowpowermode\s+1\b/m.test(String(out))
      if (saving === savingPower) return
      savingPower = saving
      changed()
    })
  }

  function watch() {
    let last = blocked()
    nativeTheme.on('updated', () => {
      if (blocked() === last) return
      last = blocked()
      changed()
    })
    if (platform === 'darwin') {
      for (const event of ['on-battery', 'on-ac', 'resume', 'speed-limit-change']) powerMonitor.on(event, readPower)
      readPower()
    }
  }

  return { set, state, isGlass, windowOptions, created, changed, watch, readPower }
}

module.exports = { createWindowGlass, windowEffect, PREF_KEY }
