// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'

// The per-launch 256-bit token stays in the main process and
// child environment, never renderer state, URLs, command arguments or logs.
// Supervisor restarts reuse this module's token; independent shells do not.
const { randomBytes } = require('crypto')
const { isAppUrl } = require('../navigation-guard')
const TOKEN_HEADER = 'X-AWD-Local-Token'
const LAUNCH_TOKEN = randomBytes(32).toString('hex')
const PDF_VIEWER_ORIGIN = 'chrome-extension://mhjfbmdgcfjbbpaeojofohoefgiehjai'
const LOOPBACK = new Set(['127.0.0.1', 'localhost', '[::1]'])
function parse(value) { try { return new URL(value) } catch { return null } }
function isBackendUrl(value, port) {
  const url = parse(value)
  return !!url && url.protocol === 'http:' && LOOPBACK.has(url.hostname) && Number(url.port || 80) === Number(port)
}

function shouldAttachToken(info) {
  if (!isBackendUrl(info.url, info.port) || info.webContentsId == null) return false
  // Workers and browser panes never qualify. PDF guests must belong to the main window.
  if (info.webContentsId !== info.mainWebContentsId &&
      !(info.hostWebContentsId === info.mainWebContentsId &&
        String(info.webContentsUrl).startsWith(PDF_VIEWER_ORIGIN + '/'))) return false
  const urls = Array.isArray(info.frameUrls) ? [...info.frameUrls] : []
  if (info.resourceType === 'subFrame') urls.shift()
  if (!urls.length) return false // destroyed/missing initiator: fail closed
  const target = parse(info.url)
  let initiator = null
  for (const value of urls) {
    // An opaque srcdoc/blank frame may contain an untrusted document preview.
    if (!value || value === 'about:blank' || value === 'about:srcdoc') return false
    initiator = value
    break
  }
  if (!initiator) return false
  if (isAppUrl(initiator, info)) return true
  if (initiator.startsWith(PDF_VIEWER_ORIGIN + '/')) {
    return ['GET', 'HEAD'].includes(info.method) && /^\/api\/files\/[1-9][0-9]*\/download$/.test(target.pathname)
  }
  // Sandboxed plugins load their own static assets, then use the permission-checked
  // parent SDK for business operations. A plugin must not acquire ambient API authority.
  const source = parse(initiator)
  const plugin = source && isBackendUrl(initiator, info.port) && source.pathname.match(/^\/api\/plugin-web\/([^/]+)\//)
  return !!plugin && ['GET', 'HEAD'].includes(info.method) &&
    target.pathname.startsWith('/api/plugin-web/' + plugin[1] + '/')
}

function frameChain(frame) {
  const urls = []
  try { for (let f = frame; f && urls.length < 16; f = f.parent) urls.push(f.url || '') } catch { return [] }
  return urls
}

const installed = new WeakMap()
function installBackendTokenInjection(session, options) {
  if (!session) return
  if (installed.has(session)) { Object.assign(installed.get(session), options); return }
  const state = { ...options }
  installed.set(session, state)
  session.webRequest.onHeadersReceived((details, callback) => {
    const headers = { ...details.responseHeaders }
    const mainId = state.getMainWebContents()?.id
    if (mainId != null && (details.webContents?.id ?? details.webContentsId) === mainId &&
        ['mainFrame', 'subFrame'].includes(details.resourceType) && isAppUrl(details.url, state.getAppContext())) {
      // Chromium attributes dedicated-worker fetches to their owner frame. The main
      // workbench must not create credential-bearing workers. LOWA uses a separate
      // editor session and Monaco a separate loopback canvas without backend authority.
      // Add a separate CSP policy (intersection), preserving every existing directive.
      const key = Object.keys(headers).find(name => name.toLowerCase() === 'content-security-policy') || 'Content-Security-Policy'
      headers[key] = [...(headers[key] || []), "worker-src 'none'"]
    }
    // Preserve the existing public-avatar CORP compatibility rule in this session's
    // single response-header listener (Electron keeps only the last listener).
    const url = parse(details.url)
    if (url && ['http:', 'https:'].includes(url.protocol) && url.pathname.startsWith('/api/avatar/')) {
      for (const name of Object.keys(headers)) if (name.toLowerCase() === 'cross-origin-resource-policy') delete headers[name]
      headers['Cross-Origin-Resource-Policy'] = ['cross-origin']
    }
    callback({ responseHeaders: headers })
  })
  session.webRequest.onBeforeSendHeaders((details, callback) => {
    let attach = false
    try {
      const wc = details.webContents
      attach = state.isBackendReady?.() === true && shouldAttachToken({
        ...state.getAppContext(), url: details.url, port: state.getPort(), method: details.method,
        webContentsId: wc?.id ?? details.webContentsId,
        mainWebContentsId: state.getMainWebContents()?.id,
        hostWebContentsId: wc?.hostWebContents?.id,
        webContentsUrl: wc?.getURL(), resourceType: details.resourceType,
        frameUrls: frameChain(details.frame)
      })
    } catch { /* never authorize an unidentifiable initiator */ }
    const requestHeaders = { ...details.requestHeaders }
    for (const key of Object.keys(requestHeaders)) {
      if (key.toLowerCase() === TOKEN_HEADER.toLowerCase()) delete requestHeaders[key]
    }
    if (attach) requestHeaders[TOKEN_HEADER] = LAUNCH_TOKEN
    callback({ requestHeaders })
  })
}

module.exports = { TOKEN_HEADER, LAUNCH_TOKEN, PDF_VIEWER_ORIGIN, isBackendUrl, shouldAttachToken, installBackendTokenInjection }
