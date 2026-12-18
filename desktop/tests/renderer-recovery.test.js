// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const palette = require('../../design/tokens/awd-palette.json')

const { installMainWindowGuards } = require('../main/navigation-guard')
const {
  DEFAULT_RETRY_DELAYS_MS,
  RECOVERY_RELOAD_URL,
  RECOVERY_RESTART_URL,
  recoveryHtml,
  installRendererRecovery,
} = require('../main/renderer-recovery')

function makeHarness(options = {}) {
  const win = new EventEmitter()
  win.destroyed = false
  win.isDestroyed = () => win.destroyed
  win.loadedUrls = []
  win.loadURL = (url) => {
    win.loadedUrls.push(url)
    win.webContents._url = url
  }
  const wc = new EventEmitter()
  wc._url = 'file:///app/index.html'
  wc._destroyed = false
  wc._crashed = false
  wc.isDestroyed = () => wc._destroyed
  wc.isCrashed = () => wc._crashed
  wc.getURL = () => wc._url
  win.webContents = wc

  let appLoads = 0
  let restarts = 0
  let quitting = false
  let goneCalls = 0
  let nowMs = 1000
  const logs = []
  const timers = []

  const setTimeoutFn = (fn, ms) => {
    const entry = { fn, ms, cleared: false }
    timers.push(entry)
    return entry
  }
  const clearTimeoutFn = (entry) => {
    if (entry) entry.cleared = true
  }

  const recovery = installRendererRecovery(win, {
    loadAppEntry: () => {
      appLoads++
      wc._url = 'file:///app/index.html'
      wc._crashed = false
      if (options.loadAppEntry) return options.loadAppEntry(appLoads)
    },
    requestRestart: () => { restarts++ },
    isQuitting: () => quitting,
    onRendererGone: () => { goneCalls++ },
    log: (type, data) => logs.push({ type, data }),
    setTimeoutFn,
    clearTimeoutFn,
    now: () => nowMs,
    langHelpers: {
      t: (pair) => pair.zh,
      getAppLanguage: () => 'zh-CN',
      getLocaleEntry: () => ({ dir: 'ltr' }),
    },
    ...options.overrides,
  })

  const runNextTimer = () => {
    const next = timers.find((t) => !t.cleared)
    assert.ok(next, 'expected a pending timer')
    next.cleared = true
    next.fn()
    return next
  }

  return {
    win,
    wc,
    recovery,
    logs,
    timers,
    runNextTimer,
    setQuitting: (v) => { quitting = v },
    advanceNow: (ms) => { nowMs += ms },
    getAppLoads: () => appLoads,
    getRestarts: () => restarts,
    getGoneCalls: () => goneCalls,
  }
}

test('render-process-gone auto-recovers with bounded backoff, then resets attempts after stable load', () => {
  const h = makeHarness()
  h.wc._crashed = true
  h.wc.emit('render-process-gone', {}, { reason: 'killed', exitCode: 15 })

  assert.equal(h.getGoneCalls(), 1)
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-crashed')
  assert.equal(h.timers.length, 1)
  assert.equal(h.timers[0].ms, DEFAULT_RETRY_DELAYS_MS[0])

  // Duplicate crash event while retry is pending must not double-increment attempts.
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 })
  assert.equal(h.timers.filter((t) => !t.cleared).length, 1)

  h.runNextTimer()
  assert.equal(h.getAppLoads(), 1)
  h.wc.emit('did-finish-load')
  assert.equal(h.recovery.getQuitBypassReason(), null)
  assert.equal(h.recovery.getState().attempts, 1)

  // Stability timer resets attempts back to 0.
  const stableTimer = h.runNextTimer()
  assert.equal(stableTimer.ms, 30_000)
  assert.equal(h.recovery.getState().attempts, 0)
  assert.ok(h.logs.some((e) => e.type === 'renderer-recovery-stable'))
})

test('render-process-gone exhausting retries displays fallback recovery screen with working Reload and Restart', () => {
  const h = makeHarness()

  for (let i = 0; i < DEFAULT_RETRY_DELAYS_MS.length; i++) {
    h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 11 })
    const timer = h.runNextTimer()
    assert.equal(timer.ms, DEFAULT_RETRY_DELAYS_MS[i])
  }
  assert.equal(h.getAppLoads(), DEFAULT_RETRY_DELAYS_MS.length)
  assert.equal(h.win.loadedUrls.length, 0)

  // Next crash exhausts retries -> shows fallback recovery page.
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 11 })
  assert.equal(h.win.loadedUrls.length, 1)
  assert.ok(h.win.loadedUrls[0].startsWith('data:text/html;charset=utf-8,'))
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-recovery-page')

  // Finishing load of the recovery page keeps showingRecovery=true so quit stays unblocked.
  h.wc.emit('did-finish-load')
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-recovery-page')

  // Clicking Reload resets attempts and reloads the app entry.
  let prevented = false
  h.wc.emit('will-navigate', { url: RECOVERY_RELOAD_URL, preventDefault: () => { prevented = true } }, RECOVERY_RELOAD_URL)
  assert.equal(prevented, true)
  assert.equal(h.getAppLoads(), DEFAULT_RETRY_DELAYS_MS.length + 1)
  assert.equal(h.recovery.getState().attempts, 0)
  assert.equal(h.recovery.getState().showingRecovery, false)

  // Navigating to awd-recovery://restart while on a normal app page must be ignored.
  let ignoredPrevent = false
  h.wc.emit('will-navigate', { url: RECOVERY_RESTART_URL, preventDefault: () => { ignoredPrevent = true } }, RECOVERY_RESTART_URL)
  assert.equal(ignoredPrevent, false)
  assert.equal(h.getRestarts(), 0)

  // Exhaust again and click Restart on the recovery page.
  for (let i = 0; i <= DEFAULT_RETRY_DELAYS_MS.length; i++) {
    h.wc.emit('render-process-gone', {}, { reason: 'oom', exitCode: 1 })
    if (i < DEFAULT_RETRY_DELAYS_MS.length) h.runNextTimer()
  }
  let restartPrevented = false
  h.wc.emit('will-navigate', { url: RECOVERY_RESTART_URL, preventDefault: () => { restartPrevented = true } }, RECOVERY_RESTART_URL)
  assert.equal(restartPrevented, true)
  assert.equal(h.getRestarts(), 1)
})

test('clean-exit and quitting suppress auto-recovery; did-fail-load ignores subframes and ERR_ABORTED', () => {
  const h = makeHarness()
  h.wc.emit('render-process-gone', {}, { reason: 'clean-exit', exitCode: 0 })
  assert.equal(h.timers.length, 0)
  assert.equal(h.recovery.getQuitBypassReason(), null)

  // Subframe failure and ERR_ABORTED (-3) must never reload the workbench.
  h.wc.emit('did-fail-load', {}, -105, 'ERR_NAME_NOT_RESOLVED', 'https://example.com', false)
  h.wc.emit('did-fail-load', {}, -3, 'ERR_ABORTED', 'file:///app/index.html', true)
  assert.equal(h.timers.length, 0)
  assert.equal(h.recovery.getQuitBypassReason(), null)

  // Main-frame initial load failure triggers recovery and allows quit immediately.
  h.wc.emit('did-fail-load', {}, -6, 'ERR_FILE_NOT_FOUND', 'file:///app/index.html', true)
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-load-failed')
  assert.equal(h.timers.length, 1)

  // N4 regression: if a live workbench page is already committed on screen, a failed secondary
  // main-frame navigation must NOT mark loadFailed or schedule a reload over open unsaved editors.
  h.runNextTimer()
  h.wc.emit('did-finish-load')
  assert.equal(h.recovery.getQuitBypassReason(), null)
  const timersBefore = h.timers.length
  h.wc.emit('did-fail-load', {}, -6, 'ERR_FILE_NOT_FOUND', 'file:///other/missing.html', true)
  assert.equal(h.recovery.getQuitBypassReason(), null, 'failed secondary navigation must not bypass quit guard while workbench is alive')
  assert.equal(h.timers.length, timersBefore, 'must not schedule reload over an already-loaded live workbench')
  assert.ok(h.logs.some((e) => e.type === 'main-navigation-load-failed' && e.data.ignoredBecausePageAlive === true))

  // During app quit, crashes must not schedule reload.
  h.setQuitting(true)
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 })
  assert.equal(h.timers.length, timersBefore)
})

test('unresponsive, activate recovery, isReadyHandlerStale, recovery crash cap, and window close timer cleanup', () => {
  const h = makeHarness()
  // Live unresponsive window is tracked via isUnresponsive() and never silently bypassed as dead.
  h.win.emit('unresponsive')
  assert.equal(h.recovery.isUnresponsive(), true)
  assert.equal(h.recovery.getQuitBypassReason(), null)
  h.win.emit('responsive')
  assert.equal(h.recovery.isUnresponsive(), false)

  // isReadyHandlerStale tracks elapsed time since non-recovery did-finish-load and resets on crash.
  assert.equal(h.recovery.isReadyHandlerStale(5000), false)
  h.wc.emit('did-finish-load')
  assert.equal(h.recovery.isReadyHandlerStale(5000), false)
  h.advanceNow(4999)
  assert.equal(h.recovery.isReadyHandlerStale(5000), false)
  h.advanceNow(1)
  assert.equal(h.recovery.isReadyHandlerStale(5000), true)
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 })
  assert.equal(h.recovery.isReadyHandlerStale(5000), false)
  h.runNextTimer()

  // Exhaust retries -> recovery page crashes twice -> clears showingRecovery (leaving gone=true) so Dock activate can reload.
  for (let i = 0; i < DEFAULT_RETRY_DELAYS_MS.length; i++) {
    h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 })
    if (i < DEFAULT_RETRY_DELAYS_MS.length - 1) h.runNextTimer()
  }
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-recovery-page')
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 }) // 1st recovery crash -> re-renders recovery page
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-recovery-page')
  h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 1 }) // 2nd recovery crash -> stops looping, leaves gone=true
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-gone')
  assert.equal(h.recovery.ensureHealthyOnActivate(), true)

  // Pending retry timers are cleared on window closed.
  h.wc.emit('render-process-gone', {}, { reason: 'killed', exitCode: 9 })
  assert.equal(h.timers.some((t) => !t.cleared), true)
  h.win.emit('closed')
  assert.equal(h.timers.every((t) => t.cleared), true)
})

test('cooperates with real navigation-guard: recovery links trigger actions and never call shell.openExternal', () => {
  const h = makeHarness()
  const openedExternal = []
  h.wc.setWindowOpenHandler = () => {}
  installMainWindowGuards(h.wc, {
    appRoot: '/app',
    devOrigin: null,
    preloadDir: '/app/preload',
    openExternal: (url) => openedExternal.push(url),
    sendInternal: () => {},
    sendOpenTab: () => {},
    log: () => {},
  })

  for (let i = 0; i <= DEFAULT_RETRY_DELAYS_MS.length; i++) {
    h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 11 })
    if (i < DEFAULT_RETRY_DELAYS_MS.length) h.runNextTimer()
  }
  assert.equal(h.recovery.getQuitBypassReason(), 'renderer-recovery-page')

  let reloadPrevented = false
  h.wc.emit('will-navigate', { url: RECOVERY_RELOAD_URL, preventDefault: () => { reloadPrevented = true } }, RECOVERY_RELOAD_URL)
  assert.equal(reloadPrevented, true)
  assert.equal(h.getAppLoads(), DEFAULT_RETRY_DELAYS_MS.length + 1)
  assert.deepEqual(openedExternal, [])

  for (let i = 0; i <= DEFAULT_RETRY_DELAYS_MS.length; i++) {
    h.wc.emit('render-process-gone', {}, { reason: 'crashed', exitCode: 11 })
    if (i < DEFAULT_RETRY_DELAYS_MS.length) h.runNextTimer()
  }
  let restartPrevented = false
  h.wc.emit('will-navigate', { url: RECOVERY_RESTART_URL, preventDefault: () => { restartPrevented = true } }, RECOVERY_RESTART_URL)
  assert.equal(restartPrevented, true)
  assert.equal(h.getRestarts(), 1)
  assert.deepEqual(openedExternal, [])
})

test('recoveryHtml follows Obsidian Pine palette tokens, strict CSP, zero scripts, i18n, and RTL', () => {
  const zhHtml = recoveryHtml({
    t: (pair) => pair.zh,
    getAppLanguage: () => 'zh-CN',
    getLocaleEntry: () => ({ dir: 'ltr' }),
  })
  assert.match(zhHtml, /Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"/)
  assert.doesNotMatch(zhHtml, /<script/i)
  assert.match(zhHtml, /页面暂时无法显示/)
  assert.match(zhHtml, /已保存的文件不受影响/)
  assert.match(zhHtml, /重新加载/)
  assert.match(zhHtml, /重启应用/)
  assert.match(zhHtml, new RegExp(RECOVERY_RELOAD_URL))
  assert.match(zhHtml, new RegExp(RECOVERY_RESTART_URL))
  assert.doesNotMatch(zhHtml, /Chromium|renderer|IPC|exitCode/i, 'must not expose engineering jargon to users')

  const tokenBlocks = [...zhHtml.matchAll(/:root \{ ([^}]+) \}/g)].map((m) => m[1])
  assert.equal(tokenBlocks.length, 2)
  for (const [index, mode] of ['light', 'dark'].entries()) {
    for (const role of ['bg', 'surface', 'text', 'text-2', 'border', 'accent', 'accent-hover', 'text-on-accent']) {
      assert.ok(
        tokenBlocks[index].includes(`--awd-${role}: ${palette.roles[mode][role]};`),
        `${mode} --awd-${role} must match design/tokens/awd-palette.json`
      )
    }
  }
  // Visual rules must consume CSS tokens, not hardcoded hex colors.
  const cssWithoutRoot = zhHtml.replace(/:root \{[^}]+\}/g, '')
  assert.doesNotMatch(cssWithoutRoot, /[;{]\s*(?:color|background|border(?:-[a-z]+)?):[^;{}]*#[0-9a-f]/i)

  const arHtml = recoveryHtml({
    t: (pair) => pair.en,
    getAppLanguage: () => 'ar-SA',
    getLocaleEntry: () => ({ dir: 'rtl' }),
  })
  assert.match(arHtml, /<html lang="ar-SA" dir="rtl">/)
  assert.match(arHtml, /Page couldn&#39;t load/)
})
