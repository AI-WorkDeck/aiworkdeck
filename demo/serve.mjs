// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Tiny web server for the 5-minute demo: serves the built H5 workbench + editor engine and
// proxies /api to the backend. It exists so the demo needs no nginx. It does what
// deploy/web/nginx.conf.example does, in about 80 lines:
//   1. COOP/COEP on every response (the editor engine needs SharedArrayBuffer);
//   2. replays Content-Encoding from lowa/.encodings.json (soffice.wasm/.data are stored brotli);
//   3. /api/* is streamed through unbuffered (the AI event stream is SSE).
// Env: PORT (8080), API_BASE (http://127.0.0.1:19696), WEB_ROOT, READY_FILE (/healthz is 503 until it exists).
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'

const PORT = Number(process.env.PORT || 8080)
const API = new URL(process.env.API_BASE || 'http://127.0.0.1:19696')
const ROOT = path.resolve(process.env.WEB_ROOT || 'web')
const READY_FILE = process.env.READY_FILE || ''
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.json': 'application/json', '.wasm': 'application/wasm', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.ico': 'image/x-icon', '.woff': 'font/woff', '.woff2': 'font/woff2',
  '.ttf': 'font/ttf', '.otf': 'font/otf', '.ttc': 'font/collection', '.data': 'application/octet-stream',
}
let encodings = {}
try { encodings = JSON.parse(fs.readFileSync(path.join(ROOT, 'zetaoffice/lowa/.encodings.json'), 'utf8')) } catch { /* identity */ }

const ISOLATION = { 'Cross-Origin-Opener-Policy': 'same-origin', 'Cross-Origin-Embedder-Policy': 'require-corp' }

function proxy(req, res) {
  const up = http.request({
    host: API.hostname, port: API.port, method: req.method, path: req.url,
    headers: { ...req.headers, host: `${API.hostname}:${API.port}` },
  }, (r) => {
    res.writeHead(r.statusCode || 502, { ...r.headers, ...ISOLATION })
    r.pipe(res)
  })
  up.on('error', (e) => { if (!res.headersSent) res.writeHead(502, ISOLATION); res.end('backend unavailable: ' + e.message) })
  res.on('close', () => up.destroy())
  req.pipe(up)
}

function sendFile(res, file, req) {
  const ext = path.extname(file).toLowerCase()
  const headers = { ...ISOLATION, 'Content-Type': MIME[ext] || 'application/octet-stream' }
  const rel = path.relative(path.join(ROOT, 'zetaoffice'), file).split(path.sep).join('/')
  const enc = encodings[rel] || encodings[path.basename(file)]
  if (enc && enc !== 'identity') headers['Content-Encoding'] = enc
  const stat = fs.statSync(file)
  headers['Content-Length'] = stat.size
  res.writeHead(200, headers)
  if (req.method === 'HEAD') return res.end()
  fs.createReadStream(file).pipe(res)
}

http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x')
  if (url.pathname === '/healthz') {
    const ok = !READY_FILE || fs.existsSync(READY_FILE)
    res.writeHead(ok ? 200 : 503, { 'Content-Type': 'text/plain' }); return res.end(ok ? 'ok' : 'seeding')
  }
  if (url.pathname.startsWith('/api/') || url.pathname.startsWith('/git/')) return proxy(req, res)
  let file = path.join(ROOT, decodeURIComponent(url.pathname))
  if (!file.startsWith(ROOT + path.sep) && file !== ROOT) { res.writeHead(403); return res.end() }
  try {
    if (fs.statSync(file).isDirectory()) file = path.join(file, 'index.html')
    return sendFile(res, file, req)
  } catch {
    if (path.extname(url.pathname)) { res.writeHead(404, ISOLATION); return res.end('not found') }
    return sendFile(res, path.join(ROOT, 'index.html'), req) // SPA fallback
  }
}).listen(PORT, () => console.log(`demo web server on :${PORT} -> ${API.origin}`))
