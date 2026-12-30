// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Vite dev-server plugin for authenticated quickstart (dev-board#1940):
//   1. Loopback-only same-origin reverse proxy for /api and /git to the local backend:
//      - Refuses every request whose Host header is not 127.0.0.1 / localhost / [::1] (403),
//        because this middleware runs ahead of Vite's own DNS-rebinding host check;
//      - Never forwards any other path (blocks prefix spoofing and dot-segment traversal);
//      - Never injects session/auth credentials (unauthenticated callers still get 401/403);
//      - Rejects cross-site requests and CORS preflights from foreign Origins (403, no ACAO/ACAC);
//      - Adds COOP/COEP headers without removing any backend security header.
//   2. Serves frontend/dist/zetaoffice/* under /zetaoffice/ with Content-Encoding replay from
//      lowa/.encodings.json ONLY after every pinned engine file matches demo/lowa-engine.sha256.json.
//      If verification fails or editor setup failed, /zetaoffice/* returns 404 (never loads
//      unverified engine bytes) and the UI is notified to explain read-only preview mode.

import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ENGINE_FILES = ['soffice.js', 'soffice.wasm', 'soffice.data', 'soffice.data.js.metadata', '.encodings.json']
const QTCANVAS_RE = /\sid\s*=\s*["']?qtcanvas(?![\w-])/i
const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1', '[::1]'])

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.wasm': 'application/wasm',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ttf': 'font/ttf',
  '.otf': 'font/otf',
  '.ttc': 'font/collection',
  '.txt': 'text/plain; charset=utf-8',
  '.data': 'application/octet-stream',
}

export function isQuickstartActive(env = process.env) {
  return env?.AWD_QUICKSTART_PROXY === '1' || env?.AWD_QUICKSTART_EDITOR === '1'
}

export function parseLoopbackBackendTarget(rawTarget = 'http://127.0.0.1:9696') {
  let url
  try {
    url = new URL(rawTarget)
  } catch {
    throw new Error(`Invalid loopback backend target: ${rawTarget}`)
  }
  if (url.protocol !== 'http:') {
    throw new Error(`Loopback backend target must use http:, got ${url.protocol}`)
  }
  if (!LOOPBACK_HOSTS.has(url.hostname)) {
    throw new Error(`Backend proxy target must be a loopback address (127.0.0.1/localhost), got ${url.hostname}`)
  }
  const port = Number(url.port || 80)
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`Invalid loopback backend port: ${url.port}`)
  }
  return { hostname: url.hostname === 'localhost' ? '127.0.0.1' : url.hostname, rawHostname: url.hostname, port, host: `${url.hostname}:${port}` }
}

export function isAllowedProxyPath(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.startsWith('/')) return false
  const pathname = rawUrl.split('?')[0]
  if (pathname.includes('\\') || /%(?:2e|2f|5c)/i.test(pathname)) return false
  if (pathname.split('/').some((seg) => seg === '.' || seg === '..')) return false
  let normalized
  try {
    normalized = new URL(pathname, 'http://127.0.0.1').pathname
  } catch {
    return false
  }
  const matches = (p) => p === '/api' || p.startsWith('/api/') || p === '/git' || p.startsWith('/git/')
  return matches(pathname) && matches(normalized)
}

// DNS rebinding guard: this middleware runs before Vite's own host check, so it must
// refuse any request whose Host is not a loopback name (with or without a port).
export function isLoopbackHostHeader(hostHeader) {
  if (typeof hostHeader !== 'string' || !hostHeader) return false
  const m = hostHeader.trim().toLowerCase().match(/^(\[::1\]|127\.0\.0\.1|localhost)(?::(\d{1,5}))?$/)
  if (!m) return false
  if (m[2] !== undefined) {
    const port = Number(m[2])
    if (!Number.isInteger(port) || port < 1 || port > 65535) return false
  }
  return true
}

function sendHostDenied(res) {
  res.writeHead(403, {
    'Content-Type': 'text/plain; charset=utf-8',
    'X-Content-Type-Options': 'nosniff',
    'Cross-Origin-Opener-Policy': 'same-origin',
    'Cross-Origin-Embedder-Policy': 'require-corp',
  })
  res.end('Host not allowed')
}

export function isAllowedSameOrigin(originHeader, reqHostHeader, serverPort) {
  if (!originHeader) return true
  if (originHeader === 'null') return false
  let parsed
  try {
    parsed = new URL(originHeader)
  } catch {
    return false
  }
  if (parsed.protocol !== 'http:') return false
  if (parsed.hostname !== 'localhost' && parsed.hostname !== '127.0.0.1') return false

  let expectedPort = serverPort ? String(serverPort) : ''
  if (!expectedPort && typeof reqHostHeader === 'string' && reqHostHeader.includes(':')) {
    expectedPort = reqHostHeader.split(':').pop()
  }
  if (!expectedPort) expectedPort = '80'
  const originPort = parsed.port || '80'
  return originPort === expectedPort
}

function sha256File(filePath) {
  return createHash('sha256').update(fs.readFileSync(filePath)).digest('hex')
}

function resolveDefaultPinAndPins(repoRoot) {
  const pinsPath = path.join(repoRoot, 'demo/lowa-engine.sha256.json')
  const pins = JSON.parse(fs.readFileSync(pinsPath, 'utf8'))
  const pinScript = path.join(repoRoot, 'demo/tools/lowa-pin.sh')
  const pinUrlRaw = execFileSync('/bin/bash', [pinScript], { encoding: 'utf8' }).trim()
  const pinPath = new URL(pinUrlRaw).pathname.replace(/^\/|\/$/g, '')
  return { pinPath, pins }
}

export function verifyEngineFiles(zetaofficeRoot, { repoRoot, pinPath, pins } = {}) {
  try {
    const htmlPath = path.join(zetaofficeRoot, 'editor.html')
    if (!fs.existsSync(htmlPath) || !fs.statSync(htmlPath).isFile()) {
      return { ok: false, reason: 'editor.html missing' }
    }
    const html = fs.readFileSync(htmlPath, 'utf8')
    if (!QTCANVAS_RE.test(html)) {
      return { ok: false, reason: 'editor.html missing qtcanvas marker' }
    }

    let resolvedPinPath = pinPath
    let resolvedPins = pins
    if (!resolvedPinPath || !resolvedPins) {
      const root = repoRoot || path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
      const resolved = resolveDefaultPinAndPins(root)
      resolvedPinPath = resolvedPinPath || resolved.pinPath
      resolvedPins = resolvedPins || resolved.pins
    }

    const want = resolvedPins?.[resolvedPinPath]
    if (!want) {
      return { ok: false, reason: `no checksum pinned for ${resolvedPinPath}` }
    }

    const lowaDir = path.join(zetaofficeRoot, 'lowa')
    for (const file of ENGINE_FILES) {
      const fp = path.join(lowaDir, file)
      if (!fs.existsSync(fp) || !fs.statSync(fp).isFile()) {
        return { ok: false, reason: `missing engine file ${file}` }
      }
      const got = sha256File(fp)
      if (got !== want[file]) {
        return { ok: false, reason: `sha256 mismatch for ${file}: ${got} != ${want[file]}` }
      }
    }

    let encodings = {}
    try {
      encodings = JSON.parse(fs.readFileSync(path.join(lowaDir, '.encodings.json'), 'utf8'))
    } catch {
      return { ok: false, reason: 'invalid lowa/.encodings.json' }
    }
    return { ok: true, pinPath: resolvedPinPath, encodings }
  } catch (err) {
    return { ok: false, reason: err?.message || String(err) }
  }
}

function sendCrossOriginDenied(res) {
  res.writeHead(403, {
    'Content-Type': 'text/plain; charset=utf-8',
    'Vary': 'Origin',
    'X-Content-Type-Options': 'nosniff',
    'Cross-Origin-Opener-Policy': 'same-origin',
    'Cross-Origin-Embedder-Policy': 'require-corp',
  })
  res.end('Cross-origin request denied')
}

function proxyRequest(req, res, target) {
  const forwardHeaders = { ...req.headers, host: target.host }
  // Never strip auth headers sent by the legitimate same-origin client,
  // and never inject any synthetic auth/proxy headers.
  const upstream = http.request({
    host: target.hostname,
    port: target.port,
    method: req.method,
    path: req.url,
    headers: forwardHeaders,
  }, (proxyRes) => {
    // Preserve EVERY backend response header (X-Source-Code, X-Content-Type-Options,
    // Content-Security-Policy, Referrer-Policy, Set-Cookie, etc.) while ensuring COOP/COEP.
    const outHeaders = { ...proxyRes.headers }
    if (!outHeaders['cross-origin-opener-policy']) {
      outHeaders['cross-origin-opener-policy'] = 'same-origin'
    }
    if (!outHeaders['cross-origin-embedder-policy']) {
      outHeaders['cross-origin-embedder-policy'] = 'require-corp'
    }
    res.writeHead(proxyRes.statusCode || 502, outHeaders)
    proxyRes.pipe(res)
  })
  upstream.on('error', (err) => {
    if (!res.headersSent) {
      res.writeHead(502, {
        'Content-Type': 'text/plain; charset=utf-8',
        'X-Content-Type-Options': 'nosniff',
        'Cross-Origin-Opener-Policy': 'same-origin',
        'Cross-Origin-Embedder-Policy': 'require-corp',
      })
    }
    res.end('Backend unavailable: ' + err.message)
  })
  res.on('close', () => upstream.destroy())
  req.pipe(upstream)
}

export function createQuickstartMiddleware({
  zetaofficeRoot,
  repoRoot,
  backendTarget = 'http://127.0.0.1:9696',
  editorStatus = 'ready',
  sampleDemo = true,
  demoProjectId = '',
  pinPath,
  pins,
  getServerPort,
} = {}) {
  const target = parseLoopbackBackendTarget(backendTarget)
  const resolvedZetaRoot = path.resolve(
    zetaofficeRoot || path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../dist/zetaoffice'),
  )

  let verification = { ok: false, reason: `editor status is ${editorStatus}`, encodings: {} }
  if (editorStatus === 'ready') {
    verification = verifyEngineFiles(resolvedZetaRoot, { repoRoot, pinPath, pins })
  }

  const editorReady = editorStatus === 'ready' && verification.ok
  const editorDegraded = editorStatus === 'failed' || (editorStatus === 'ready' && !verification.ok)
  const status = Object.freeze({
    quickstart: true,
    sampleDemo: Boolean(sampleDemo),
    // Only the project seed-demo.mjs created carries the sample notice (id printed by the seed).
    demoProjectId: /^\d+$/.test(String(demoProjectId ?? '').trim()) ? String(demoProjectId).trim() : '',
    editorReady,
    editorDegraded,
    reason: editorReady ? '' : verification.reason,
  })

  const middleware = (req, res, next) => {
    if (!isLoopbackHostHeader(req.headers?.host)) {
      return sendHostDenied(res)
    }
    const rawUrl = req.url || '/'
    const urlPath = rawUrl.split('?')[0]
    const serverPort = typeof getServerPort === 'function' ? getServerPort() : undefined

    // Block foreign cross-site requests and CORS preflights on /api, /git, or any OPTIONS preflight.
    const origin = req.headers?.origin
    const isProxy = isAllowedProxyPath(rawUrl)
    if (origin && !isAllowedSameOrigin(origin, req.headers?.host, serverPort)) {
      if (isProxy || req.method === 'OPTIONS') {
        return sendCrossOriginDenied(res)
      }
    }

    if (isProxy) {
      return proxyRequest(req, res, target)
    }

    // Set COOP/COEP for all non-proxied dev-server responses (HTML, JS, /zetaoffice/*)
    // so SharedArrayBuffer / crossOriginIsolated is enabled.
    res.setHeader('Cross-Origin-Opener-Policy', 'same-origin')
    res.setHeader('Cross-Origin-Embedder-Policy', 'require-corp')

    if (!urlPath.startsWith('/zetaoffice/')) {
      return next()
    }

    // Never serve unverified or degraded editor/engine files.
    if (!editorReady) {
      res.writeHead(404, {
        'Content-Type': 'text/plain; charset=utf-8',
        'X-Content-Type-Options': 'nosniff',
        'Cross-Origin-Opener-Policy': 'same-origin',
        'Cross-Origin-Embedder-Policy': 'require-corp',
      })
      return res.end('Editor not installed or failed verification')
    }

    let rel = ''
    try {
      rel = decodeURIComponent(urlPath.slice('/zetaoffice/'.length))
    } catch {
      res.statusCode = 400
      return res.end('Bad Request')
    }

    const file = path.resolve(resolvedZetaRoot, rel)
    if (!file.startsWith(resolvedZetaRoot + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
      res.statusCode = 404
      return res.end('Not Found')
    }
    const realRoot = fs.realpathSync(resolvedZetaRoot)
    const realFile = fs.realpathSync(file)
    if (!realFile.startsWith(realRoot + path.sep)) {
      res.statusCode = 403
      return res.end('Forbidden')
    }

    const ext = path.extname(realFile).toLowerCase()
    const relPosix = path.relative(realRoot, realFile).split(path.sep).join('/')
    const headers = {
      'Content-Type': MIME[ext] || 'application/octet-stream',
      'X-Content-Type-Options': 'nosniff',
      'Cross-Origin-Opener-Policy': 'same-origin',
      'Cross-Origin-Embedder-Policy': 'require-corp',
      'Cross-Origin-Resource-Policy': 'same-origin',
    }
    if (relPosix.startsWith('lowa/')) {
      const enc = verification.encodings?.[relPosix] || verification.encodings?.[path.basename(realFile)]
      if (enc && enc !== 'identity') headers['Content-Encoding'] = enc
    }
    const stat = fs.statSync(realFile)
    headers['Content-Length'] = stat.size
    res.writeHead(200, headers)
    if (req.method === 'HEAD') return res.end()
    fs.createReadStream(realFile).pipe(res)
  }

  middleware.status = status
  return middleware
}

export function quickstartEditorPlugin(env = process.env) {
  if (!isQuickstartActive(env)) return null
  const editorStatus = env.AWD_QUICKSTART_EDITOR_STATUS
    || (env.AWD_QUICKSTART_EDITOR === '1' ? 'ready' : 'disabled')
  const backendTarget = env.AWD_BACKEND_PROXY_TARGET || 'http://127.0.0.1:9696'
  const sampleDemo = env.VITE_QUICKSTART_SAMPLE_DEMO !== '0'
  const demoProjectId = env.VITE_QUICKSTART_DEMO_PROJECT_ID || ''
  let resolvedPort
  const middleware = createQuickstartMiddleware({
    backendTarget,
    editorStatus,
    sampleDemo,
    demoProjectId,
    getServerPort: () => resolvedPort,
  })
  return {
    name: 'awd-quickstart-editor',
    config() {
      return {
        define: {
          __AWD_QUICKSTART_STATUS__: JSON.stringify(middleware.status),
        },
      }
    },
    configureServer(server) {
      server.httpServer?.once('listening', () => {
        const addr = server.httpServer?.address()
        if (addr && typeof addr === 'object') resolvedPort = addr.port
      })
      server.middlewares.use(middleware)
    },
  }
}
