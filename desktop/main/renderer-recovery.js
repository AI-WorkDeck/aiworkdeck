// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'

const DEFAULT_RETRY_DELAYS_MS = Object.freeze([300, 1500, 4000])
const DEFAULT_STABLE_RESET_MS = 30_000
const ERR_ABORTED = -3
const RECOVERY_RELOAD_URL = 'awd-recovery://reload'
const RECOVERY_RESTART_URL = 'awd-recovery://restart'

const escapeHtml = (value) => String(value || '').replace(/[&<>"']/g, (ch) => ({
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
})[ch])

function defaultLanguageHelpers() {
  try {
    const mod = require('./app-language')
    return {
      t: mod.t,
      getAppLanguage: mod.getAppLanguage,
      getLocaleEntry: mod.getLocaleEntry,
    }
  } catch (_) {
    return {
      t: (pair) => (pair && (pair.en || pair.zh)) || '',
      getAppLanguage: () => 'en-US',
      getLocaleEntry: () => ({ dir: 'ltr' }),
    }
  }
}

// Static, zero-script recovery screen shown only after bounded automatic reload
// retries are exhausted. Consumes Obsidian Pine semantic tokens (the brand folder's palette.json)
// and keeps copy short and plain.
function recoveryHtml(langHelpers = defaultLanguageHelpers()) {
  const { t, getAppLanguage, getLocaleEntry } = langHelpers
  const lang = getAppLanguage()
  const dir = (getLocaleEntry(lang) || {}).dir === 'rtl' ? 'rtl' : 'ltr'
  const title = t({ zh: '页面暂时无法显示', en: "Page couldn't load" })
  const body = t({
    zh: '已保存的文件不受影响，可以重新加载或重启应用。',
    en: 'Saved files are not affected. Reload the page or restart the app.',
  })
  const reloadLabel = t({ zh: '重新加载', en: 'Reload' })
  const restartLabel = t({ zh: '重启应用', en: 'Restart' })

  return `<!doctype html><html lang="${escapeHtml(lang)}" dir="${dir}"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<meta name="color-scheme" content="light dark"><title>${escapeHtml(title)}</title>
<style>
/* Semantic tokens aligned with the brand folder's palette.json. */
:root { --awd-bg: #EDF2F0; --awd-surface: #F9FBFA; --awd-text: #0B1F1C; --awd-text-2: #465250; --awd-border: #D2DDD7; --awd-accent: #1E4D45; --awd-accent-hover: #163B35; --awd-text-on-accent: #FFFFFF; }
@media (prefers-color-scheme: dark) { :root { --awd-bg: #151A19; --awd-surface: #1C2221; --awd-text: #E6EBE9; --awd-text-2: #B5BFBB; --awd-border: #36403D; --awd-accent: #3A7A6B; --awd-accent-hover: #3E8170; --awd-text-on-accent: #FFFFFF; } }
* { box-sizing: border-box; }
html, body { margin: 0; height: 100%; background: var(--awd-bg); color: var(--awd-text); font: 14px/1.6 -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif; }
.drag-bar { position: fixed; inset-block-start: 0; inset-inline: 0; height: 42px; -webkit-app-region: drag; }
main { min-height: 100%; display: flex; flex-direction: column; align-items: center; justify-content: center; padding: 64px 24px 40px; text-align: center; }
h1 { margin: 0 0 10px; font-size: 20px; font-weight: 600; letter-spacing: -0.01em; }
p { margin: 0 0 24px; max-width: 380px; color: var(--awd-text-2); }
.actions { display: flex; flex-wrap: wrap; gap: 10px; justify-content: center; }
.btn { display: inline-flex; align-items: center; justify-content: center; min-width: 108px; height: 36px; padding: 0 16px; border-radius: 8px; font-size: 14px; font-weight: 500; text-decoration: none; border: 1px solid var(--awd-border); background: var(--awd-surface); color: var(--awd-text); -webkit-app-region: no-drag; }
.btn.primary { border-color: var(--awd-accent); background: var(--awd-accent); color: var(--awd-text-on-accent); }
.btn.primary:hover { border-color: var(--awd-accent-hover); background: var(--awd-accent-hover); }
.btn:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; }
</style></head><body><div class="drag-bar"></div><main>
<h1>${escapeHtml(title)}</h1>
<p>${escapeHtml(body)}</p>
<div class="actions">
<a class="btn primary" href="${RECOVERY_RELOAD_URL}">${escapeHtml(reloadLabel)}</a>
<a class="btn" href="${RECOVERY_RESTART_URL}">${escapeHtml(restartLabel)}</a>
</div>
</main></body></html>`
}

function recoveryDataUrl(langHelpers) {
  return `data:text/html;charset=utf-8,${encodeURIComponent(recoveryHtml(langHelpers))}`
}

function isRecoveryPageUrl(url) {
  return typeof url === 'string' && url.startsWith('data:text/html')
}

function installRendererRecovery(win, options = {}) {
  const {
    loadAppEntry = () => {},
    requestRestart = () => {},
    isQuitting = () => false,
    onRendererGone = () => {},
    log = () => {},
    retryDelaysMs = DEFAULT_RETRY_DELAYS_MS,
    stableResetMs = DEFAULT_STABLE_RESET_MS,
    setTimeoutFn = setTimeout,
    clearTimeoutFn = clearTimeout,
    now = Date.now,
    langHelpers,
  } = options

  const wc = win && win.webContents
  let attempts = 0
  let retryTimer = null
  let stableTimer = null
  let gone = false
  let loadFailed = false
  let showingRecovery = false
  let recoveryPageCrashCount = 0
  let unresponsive = false
  let loadedAt = null
  let hasCommittedAppPage = false
  let disposed = false

  function clearTimers() {
    if (retryTimer) { clearTimeoutFn(retryTimer); retryTimer = null }
    if (stableTimer) { clearTimeoutFn(stableTimer); stableTimer = null }
  }

  function currentUrl() {
    try {
      return typeof wc?.getURL === 'function' ? String(wc.getURL() || '') : ''
    } catch (_) {
      return ''
    }
  }

  function showRecoveryScreen(trigger, meta = {}) {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
    showingRecovery = true
    loadedAt = null
    log('renderer-recovery-exhausted', { trigger, attempts, ...meta })
    try {
      if (typeof win.loadURL === 'function') {
        Promise.resolve(win.loadURL(recoveryDataUrl(langHelpers))).catch((error) => {
          log('renderer-recovery-page-error', { message: String(error?.message || error) })
        })
      }
    } catch (error) {
      log('renderer-recovery-page-error', { message: String(error?.message || error) })
    }
  }

  function invokeLoadAppEntry(trigger) {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
    try {
      const pending = loadAppEntry()
      if (pending && typeof pending.then === 'function') {
        pending.catch((error) => {
          if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
          const code = Number(error?.errno ?? error?.code)
          if (code === ERR_ABORTED) return
          log('renderer-reload-rejected', { trigger, message: String(error?.message || error) })
          if (!retryTimer && !showingRecovery) {
            scheduleRecovery('load-rejected', { message: String(error?.message || error) })
          }
        })
      }
    } catch (error) {
      log('renderer-reload-error', { trigger, message: String(error?.message || error) })
      if (!retryTimer && !showingRecovery) {
        scheduleRecovery('load-error', { message: String(error?.message || error) })
      }
    }
  }

  function scheduleRecovery(trigger, meta = {}) {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
    if (retryTimer) return
    if (stableTimer) { clearTimeoutFn(stableTimer); stableTimer = null }

    if (attempts >= retryDelaysMs.length) {
      showRecoveryScreen(trigger, meta)
      return
    }

    const delayMs = retryDelaysMs[attempts]
    attempts += 1
    log('renderer-recovery-scheduled', {
      trigger,
      attempt: attempts,
      maxAttempts: retryDelaysMs.length,
      delayMs,
      ...meta,
    })
    retryTimer = setTimeoutFn(() => {
      retryTimer = null
      if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
      showingRecovery = false
      log('renderer-recovery-attempt', { trigger, attempt: attempts, maxAttempts: retryDelaysMs.length })
      invokeLoadAppEntry(trigger)
    }, delayMs)
  }

  function handleRenderProcessGone(_event, details = {}) {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
    const reason = String(details?.reason || 'unknown')
    const exitCode = details?.exitCode
    if (reason === 'clean-exit') return

    gone = true
    loadedAt = null
    hasCommittedAppPage = false
    if (stableTimer) { clearTimeoutFn(stableTimer); stableTimer = null }
    try { onRendererGone(details) } catch (_) { /* ignore */ }
    log('render-process-gone', {
      reason,
      exitCode,
      attempt: attempts,
      maxAttempts: retryDelaysMs.length,
      showingRecovery,
    })

    if (showingRecovery) {
      // Bound re-renders of the fallback recovery page itself so it can never loop.
      // After the second crash, clear showingRecovery (leaving gone=true) so quit
      // still bypasses and Dock activate can attempt a fresh reload later.
      if (recoveryPageCrashCount >= 1) {
        showingRecovery = false
        return
      }
      recoveryPageCrashCount += 1
      showRecoveryScreen('recovery-page-gone', { reason, exitCode })
      return
    }

    scheduleRecovery('render-process-gone', { reason, exitCode })
  }

  function handleDidFailLoad(_event, errorCode, errorDescription, validatedURL, isMainFrame) {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return
    if (isMainFrame === false) return
    if (errorCode === ERR_ABORTED) return
    if (isRecoveryPageUrl(validatedURL)) return

    // If a live workbench page is already committed on screen, a failed secondary
    // main-frame navigation must not wipe open unsaved editors or bypass the quit guard.
    const liveUrl = currentUrl()
    const pageStillAlive = hasCommittedAppPage && !!liveUrl && liveUrl !== 'about:blank' && !isRecoveryPageUrl(liveUrl)
    if (pageStillAlive) {
      log('main-navigation-load-failed', {
        errorCode,
        errorDescription: String(errorDescription || ''),
        ignoredBecausePageAlive: true,
      })
      return
    }

    loadFailed = true
    loadedAt = null
    log('main-load-failed', {
      errorCode,
      errorDescription: String(errorDescription || ''),
      attempt: attempts,
      maxAttempts: retryDelaysMs.length,
    })
    scheduleRecovery('did-fail-load', { errorCode, errorDescription: String(errorDescription || '') })
  }

  function handleDidFinishLoad() {
    if (disposed || !win || win.isDestroyed?.()) return
    if (showingRecovery || isRecoveryPageUrl(currentUrl())) {
      // Recovery page rendered cleanly; keep showingRecovery=true so quit guard stays bypassed.
      gone = false
      loadFailed = false
      unresponsive = false
      hasCommittedAppPage = false
      return
    }
    gone = false
    loadFailed = false
    showingRecovery = false
    recoveryPageCrashCount = 0
    unresponsive = false
    hasCommittedAppPage = true
    loadedAt = now()
    if (attempts > 0) {
      log('renderer-recovery-loaded', { attempts })
      if (stableTimer) clearTimeoutFn(stableTimer)
      stableTimer = setTimeoutFn(() => {
        stableTimer = null
        if (!disposed && !gone && !loadFailed && !showingRecovery) {
          attempts = 0
          log('renderer-recovery-stable', {})
        }
      }, stableResetMs)
      stableTimer?.unref?.()
    }
  }

  function handleUnresponsive() {
    if (disposed || isQuitting()) return
    unresponsive = true
    log('renderer-unresponsive', {})
  }

  function handleResponsive() {
    if (disposed) return
    if (unresponsive) log('renderer-responsive', {})
    unresponsive = false
  }

  function handleWillNavigate(event, legacyUrl) {
    if (disposed || !showingRecovery) return
    const url = String((event && event.url) || legacyUrl || '')
    if (url !== RECOVERY_RELOAD_URL && url !== RECOVERY_RESTART_URL) return
    const pageUrl = currentUrl()
    if (pageUrl && !isRecoveryPageUrl(pageUrl)) return
    event?.preventDefault?.()
    if (url === RECOVERY_RELOAD_URL) {
      clearTimers()
      attempts = 0
      gone = false
      loadFailed = false
      showingRecovery = false
      recoveryPageCrashCount = 0
      unresponsive = false
      log('renderer-recovery-manual-reload', {})
      invokeLoadAppEntry('manual-reload')
    } else if (url === RECOVERY_RESTART_URL) {
      log('renderer-recovery-manual-restart', {})
      requestRestart()
    }
  }

  function getQuitBypassReason() {
    if (!win || win.isDestroyed?.()) return 'window-destroyed'
    if (!wc || wc.isDestroyed?.()) return 'webcontents-destroyed'
    if (typeof wc.isCrashed === 'function' && wc.isCrashed()) return 'renderer-crashed'
    if (showingRecovery) return 'renderer-recovery-page'
    if (gone) return 'renderer-gone'
    if (loadFailed) return 'renderer-load-failed'
    return null
  }

  function isUnresponsive() {
    return unresponsive
  }

  function isReadyHandlerStale(thresholdMs = 5000) {
    return loadedAt != null && (now() - loadedAt) >= thresholdMs
  }

  function ensureHealthyOnActivate() {
    if (disposed || isQuitting() || !win || win.isDestroyed?.()) return false
    const crashed = typeof wc?.isCrashed === 'function' && wc.isCrashed()
    if ((gone || crashed) && !retryTimer && !showingRecovery) {
      attempts = 0
      gone = false
      loadFailed = false
      log('renderer-recovery-activate-reload', { crashed })
      invokeLoadAppEntry('activate')
      return true
    }
    return false
  }

  function dispose() {
    if (disposed) return
    disposed = true
    clearTimers()
  }

  if (wc && typeof wc.on === 'function') {
    wc.on('render-process-gone', handleRenderProcessGone)
    wc.on('did-fail-load', handleDidFailLoad)
    wc.on('did-finish-load', handleDidFinishLoad)
    wc.on('will-navigate', handleWillNavigate)
    wc.once?.('destroyed', dispose)
  }
  if (win && typeof win.on === 'function') {
    win.on('unresponsive', handleUnresponsive)
    win.on('responsive', handleResponsive)
    win.once?.('closed', dispose)
  }

  return {
    getQuitBypassReason,
    isUnresponsive,
    isReadyHandlerStale,
    ensureHealthyOnActivate,
    dispose,
    getState: () => ({ attempts, gone, loadFailed, showingRecovery, unresponsive, loadedAt }),
  }
}

module.exports = {
  DEFAULT_RETRY_DELAYS_MS,
  DEFAULT_STABLE_RESET_MS,
  RECOVERY_RELOAD_URL,
  RECOVERY_RESTART_URL,
  recoveryHtml,
  recoveryDataUrl,
  installRendererRecovery,
}
