// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#1940: quickstart 默认装上浏览器文档编辑器、校验失败降级为只读预览、
// 仅本机监听的 /api & /git 同源代理（未登录拒绝、跨站拒绝、保留后端安全头）、
// 认证三件套种子数据与页面「示例」/ 降级标注契约测试。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { spawn } from 'node:child_process'
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import http from 'node:http'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import {
  createQuickstartMiddleware,
  isAllowedProxyPath,
  isAllowedSameOrigin,
  isLoopbackHostHeader,
  isQuickstartActive,
  parseLoopbackBackendTarget,
  quickstartEditorPlugin,
  verifyEngineFiles,
} from '../../frontend/scripts/quickstart-editor-plugin.mjs'
import {
  isQuickstartEditorDegraded,
  isQuickstartSampleProject,
} from '../../frontend/src/utils/quickstartNotice.js'
import { resolveSeedBase, seedDemo } from './seed-demo.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '../..')
const SCRIPT = readFileSync(path.join(here, '../quickstart.sh'), 'utf8')
const DIGEST = SCRIPT.match(/^DB_DIGEST=(sha256:[0-9a-f]{64})$/m)[1]
const HUB = `pgvector/pgvector@${DIGEST}`

const sha256 = (buf) => createHash('sha256').update(buf).digest('hex')

function startLoopbackServer(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(handler)
    server.listen(0, '127.0.0.1', () => {
      const { address, port } = server.address()
      resolve({ server, address, port, base: `http://127.0.0.1:${port}` })
    })
  })
}

function rawHttpRequest({ port, method = 'GET', reqPath = '/', headers = {}, body = null }) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, method, path: reqPath, headers }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => resolve({
        status: res.statusCode,
        headers: res.headers,
        body: Buffer.concat(chunks).toString('utf8'),
      }))
    })
    req.on('error', reject)
    if (body) req.write(body)
    req.end()
  })
}

function makeFakeVerifiedZetaoffice(rootDir) {
  const zetaDir = path.join(rootDir, 'dist/zetaoffice')
  const lowaDir = path.join(zetaDir, 'lowa')
  mkdirSync(lowaDir, { recursive: true })
  const files = {
    'soffice.js': Buffer.from('// verified soffice js\n'.repeat(64)),
    'soffice.wasm': Buffer.from('fake-brotli-wasm-payload'),
    'soffice.data': Buffer.from('fake-brotli-data-payload'),
    'soffice.data.js.metadata': Buffer.from('{"files":[]}'),
    '.encodings.json': Buffer.from('{"soffice.wasm":"br","soffice.data":"br"}\n'),
  }
  const pinEntry = {}
  for (const [name, buf] of Object.entries(files)) {
    writeFileSync(path.join(lowaDir, name), buf)
    pinEntry[name] = sha256(buf)
  }
  writeFileSync(path.join(zetaDir, 'editor.html'), '<!doctype html><canvas id="qtcanvas"></canvas>')
  const pinPath = 'lowa-engine/test-verified-1g'
  const pins = { [pinPath]: pinEntry }
  return { zetaDir, lowaDir, pinPath, pins, files }
}

// ---- 1. 同源代理安全边界：只听本机、只转 /api & /git、未登录拒、跨站拒、保留后端安全头 ----

test('parseLoopbackBackendTarget 只接受本机回环地址，拒绝外网与通配地址', () => {
  assert.equal(parseLoopbackBackendTarget('http://127.0.0.1:9696').host, '127.0.0.1:9696')
  const local = parseLoopbackBackendTarget('http://localhost:9696')
  assert.equal(local.rawHostname, 'localhost')
  assert.equal(local.hostname, '127.0.0.1')
  assert.throws(() => parseLoopbackBackendTarget('http://0.0.0.0:9696'), /loopback/i)
  assert.throws(() => parseLoopbackBackendTarget('http://192.168.1.5:9696'), /loopback/i)
  assert.throws(() => parseLoopbackBackendTarget('https://evil.example/api'), /loopback|http/i)
})

test('isAllowedProxyPath 仅放行 /api 与 /git，阻断前缀伪造与路径穿越', () => {
  assert.equal(isAllowedProxyPath('/api/projects/my'), true)
  assert.equal(isAllowedProxyPath('/api/files/1/upload?x=1'), true)
  assert.equal(isAllowedProxyPath('/git/1.git/info/refs?service=git-upload-pack'), true)
  assert.equal(isAllowedProxyPath('/api'), true)
  assert.equal(isAllowedProxyPath('/git'), true)

  assert.equal(isAllowedProxyPath('/'), false)
  assert.equal(isAllowedProxyPath('/zetaoffice/editor.html'), false)
  assert.equal(isAllowedProxyPath('/api-evil/projects'), false)
  assert.equal(isAllowedProxyPath('/github/repo'), false)
  assert.equal(isAllowedProxyPath('/api/../actuator/env'), false)
  assert.equal(isAllowedProxyPath('/git/%2e%2e/secret'), false)
  assert.equal(isAllowedProxyPath('/actuator/health'), false)

  // 编码斜杠 / 编码反斜杠 / 原始反斜杠：new URL 规范化后仍落在 /api 下，只能靠显式拦截
  assert.equal(isAllowedProxyPath('/api/..%2fx'), false)
  assert.equal(isAllowedProxyPath('/api/a%2Fb'), false)
  assert.equal(isAllowedProxyPath('/api/a%5cb'), false)
  assert.equal(isAllowedProxyPath('/api/a%5Cb'), false)
  assert.equal(isAllowedProxyPath('/api/a\\b'), false)
  assert.equal(isAllowedProxyPath('/api\\..\\x'), false)
  assert.equal(isAllowedProxyPath('/git/1.git/..%2f..%2fsecret'), false)
})

test('isLoopbackHostHeader 只认 127.0.0.1 / localhost / [::1]（带或不带端口）', () => {
  for (const ok of ['127.0.0.1', '127.0.0.1:5173', 'localhost', 'localhost:5173', 'LOCALHOST:5173', '[::1]', '[::1]:5173']) {
    assert.equal(isLoopbackHostHeader(ok), true, ok)
  }
  for (const bad of [undefined, '', 'rebind.attacker.example', 'rebind.attacker.example:5173', 'localhost.attacker.example',
    '127.0.0.1.nip.io:5173', 'evil.localhost:5173', '0.0.0.0:5173', '192.168.1.5:5173', '::1', 'localhost:0', 'localhost:99999',
    'localhost:abc', 'user@localhost:5173']) {
    assert.equal(isLoopbackHostHeader(bad), false, String(bad))
  }
})

test('isAllowedSameOrigin 仅放行同端口本机回环来源，拒绝外站、null 和跨端口来源', () => {
  assert.equal(isAllowedSameOrigin(undefined, 'localhost:5173', 5173), true)
  assert.equal(isAllowedSameOrigin('http://localhost:5173', 'localhost:5173', 5173), true)
  assert.equal(isAllowedSameOrigin('http://127.0.0.1:5173', '127.0.0.1:5173', 5173), true)
  assert.equal(isAllowedSameOrigin('https://evil.example', 'localhost:5173', 5173), false)
  assert.equal(isAllowedSameOrigin('null', 'localhost:5173', 5173), false)
  assert.equal(isAllowedSameOrigin('http://localhost:9999', 'localhost:5173', 5173), false)
  assert.equal(isAllowedSameOrigin('http://evil.localhost:5173', 'localhost:5173', 5173), false)
})

test('同源代理实测：只转 /api & /git、未登录返回 401/403、跨站带凭据与 CORS 预检被拒、保留后端安全头', async (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'awd-qs-proxy-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const { zetaDir, pinPath, pins } = makeFakeVerifiedZetaoffice(dir)

  const backendHits = []
  const backend = await startLoopbackServer((req, res) => {
    backendHits.push({ method: req.method, url: req.url, session: req.headers['x-session-id'] || null })
    const secHeaders = {
      'X-Source-Code': 'https://github.com/AI-WorkDeck/aiworkdeck',
      'X-Content-Type-Options': 'nosniff',
      'Content-Security-Policy': "default-src 'none'",
      'Referrer-Policy': 'no-referrer',
      'Content-Type': 'application/json',
    }
    if (req.url === '/api/projects/my') {
      if (req.headers['x-session-id'] !== 'valid-session-token') {
        res.writeHead(401, secHeaders)
        return res.end(JSON.stringify({ code: 401, message: 'Unauthorized' }))
      }
      res.writeHead(200, secHeaders)
      return res.end(JSON.stringify({ code: 0, data: [{ id: 42 }] }))
    }
    if (req.url.startsWith('/git/')) {
      if (req.headers.authorization !== 'Basic dXNlcjp2YWxpZA==') {
        res.writeHead(403, secHeaders)
        return res.end(JSON.stringify({ error: 'Forbidden' }))
      }
      res.writeHead(200, { ...secHeaders, 'Content-Type': 'text/plain' })
      return res.end('git-ok')
    }
    res.writeHead(200, secHeaders)
    res.end('backend-other')
  })
  t.after(() => backend.server.close())

  let proxyPort = 0
  const mw = createQuickstartMiddleware({
    zetaofficeRoot: zetaDir,
    backendTarget: backend.base,
    editorStatus: 'ready',
    pinPath,
    pins,
    getServerPort: () => proxyPort,
  })
  const proxySrv = await startLoopbackServer((req, res) => {
    mw(req, res, () => {
      res.writeHead(200, { 'Content-Type': 'text/plain' })
      res.end('vite-local-fallback:' + req.url)
    })
  })
  proxyPort = proxySrv.port
  t.after(() => proxySrv.server.close())

  // 1) 未登录访问受保护 /api 与 /git 仍返回 401 / 403
  const unauthApi = await rawHttpRequest({ port: proxyPort, reqPath: '/api/projects/my' })
  assert.equal(unauthApi.status, 401, unauthApi.body)
  assert.equal(unauthApi.headers['cross-origin-opener-policy'], 'same-origin')
  assert.equal(unauthApi.headers['cross-origin-embedder-policy'], 'require-corp')
  // 后端安全头完整保留
  assert.equal(unauthApi.headers['x-source-code'], 'https://github.com/AI-WorkDeck/aiworkdeck')
  assert.equal(unauthApi.headers['x-content-type-options'], 'nosniff')
  assert.equal(unauthApi.headers['content-security-policy'], "default-src 'none'")
  assert.equal(unauthApi.headers['referrer-policy'], 'no-referrer')

  const unauthGit = await rawHttpRequest({ port: proxyPort, reqPath: '/git/1.git/info/refs' })
  assert.equal(unauthGit.status, 403, unauthGit.body)

  // 2) 同源已登录访问正常通过并保留安全头 + COOP/COEP
  const authApi = await rawHttpRequest({
    port: proxyPort,
    reqPath: '/api/projects/my',
    headers: {
      Origin: `http://127.0.0.1:${proxyPort}`,
      'X-Session-Id': 'valid-session-token',
    },
  })
  assert.equal(authApi.status, 200, authApi.body)
  assert.match(authApi.body, /"id":42/)
  assert.equal(authApi.headers['x-source-code'], 'https://github.com/AI-WorkDeck/aiworkdeck')
  assert.equal(authApi.headers['cross-origin-opener-policy'], 'same-origin')
  assert.equal(authApi.headers['cross-origin-embedder-policy'], 'require-corp')

  const authGit = await rawHttpRequest({
    port: proxyPort,
    reqPath: '/git/1.git/info/refs',
    headers: { Authorization: 'Basic dXNlcjp2YWxpZA==' },
  })
  assert.equal(authGit.status, 200)
  assert.equal(authGit.body, 'git-ok')

  // 3) 其它路径绝不转发到后端（含前缀伪造与路径穿越）
  const hitsBefore = backendHits.length
  for (const nonProxy of ['/other', '/api-evil/projects', '/github/foo', '/api/../secret', '/actuator/health']) {
    const r = await rawHttpRequest({ port: proxyPort, reqPath: nonProxy })
    assert.notEqual(r.body, 'backend-other', `${nonProxy} 不得转发到后端`)
  }
  assert.equal(backendHits.length, hitsBefore, '非 /api /git 路径绝不得触达后端')

  // 4) 跨站请求（外站 Origin 带凭据、null Origin、跨端口 Origin）一律被拒且绝不带 ACAO / ACAC
  for (const evilOrigin of ['https://evil.example', 'null', 'http://localhost:9999']) {
    const crossGet = await rawHttpRequest({
      port: proxyPort,
      reqPath: '/api/projects/my',
      headers: {
        Origin: evilOrigin,
        Cookie: 'session=stolen',
        'X-Session-Id': 'valid-session-token',
      },
    })
    assert.equal(crossGet.status, 403, `外站 ${evilOrigin} GET 必须被拒`)
    assert.equal(crossGet.headers['access-control-allow-origin'], undefined)
    assert.equal(crossGet.headers['access-control-allow-credentials'], undefined)

    const preflight = await rawHttpRequest({
      port: proxyPort,
      method: 'OPTIONS',
      reqPath: '/api/projects/my',
      headers: {
        Origin: evilOrigin,
        'Access-Control-Request-Method': 'POST',
        'Access-Control-Request-Headers': 'X-Session-Id, Content-Type',
      },
    })
    assert.equal(preflight.status, 403, `外站 ${evilOrigin} CORS 预检必须被拒`)
    assert.equal(preflight.headers['access-control-allow-origin'], undefined)
    assert.equal(preflight.headers['access-control-allow-credentials'], undefined)
  }
  assert.equal(backendHits.length, hitsBefore, '被拒的跨站请求不得触达后端')

  // 5) /zetaoffice/ 静态托管 + .encodings.json br 回放
  const html = await rawHttpRequest({ port: proxyPort, reqPath: '/zetaoffice/editor.html' })
  assert.equal(html.status, 200)
  assert.match(html.body, /qtcanvas/)
  assert.equal(html.headers['cross-origin-opener-policy'], 'same-origin')
  assert.equal(html.headers['cross-origin-embedder-policy'], 'require-corp')

  const wasm = await rawHttpRequest({ port: proxyPort, reqPath: '/zetaoffice/lowa/soffice.wasm' })
  assert.equal(wasm.status, 200)
  assert.equal(wasm.headers['content-encoding'], 'br')
})

test('DNS rebinding：非本机 Host 访问 /api、/git、/zetaoffice 与页面一律 403 且不触达后端；本机 Host 照常转发', async (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'awd-qs-host-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const { zetaDir, pinPath, pins } = makeFakeVerifiedZetaoffice(dir)

  const backendHits = []
  const backend = await startLoopbackServer((req, res) => {
    backendHits.push({ method: req.method, url: req.url })
    res.writeHead(200, { 'Content-Type': 'text/plain' })
    res.end('BACKEND ' + req.url)
  })
  t.after(() => backend.server.close())

  let proxyPort = 0
  let nextCalls = 0
  const mw = createQuickstartMiddleware({
    zetaofficeRoot: zetaDir,
    backendTarget: backend.base,
    editorStatus: 'ready',
    pinPath,
    pins,
    getServerPort: () => proxyPort,
  })
  const proxySrv = await startLoopbackServer((req, res) => {
    mw(req, res, () => {
      nextCalls++
      res.writeHead(200, { 'Content-Type': 'text/plain' })
      res.end('vite-local-fallback')
    })
  })
  proxyPort = proxySrv.port
  t.after(() => proxySrv.server.close())

  for (const evilHost of ['rebind.attacker.example', `rebind.attacker.example:${proxyPort}`, `127.0.0.1.nip.io:${proxyPort}`]) {
    for (const [method, reqPath] of [['GET', '/api/x'], ['HEAD', '/api/x'], ['GET', '/git/1.git/info/refs'], ['GET', '/zetaoffice/editor.html'], ['GET', '/']]) {
      // 不带 Origin：浏览器同源 GET/HEAD 正是这样发出的
      const r = await rawHttpRequest({ port: proxyPort, method, reqPath, headers: { Host: evilHost } })
      assert.equal(r.status, 403, `${method} ${reqPath} Host=${evilHost} 必须 403`)
      assert.equal(r.headers['access-control-allow-origin'], undefined)
    }
  }
  assert.equal(backendHits.length, 0, '非本机 Host 的请求不得触达后端')
  assert.equal(nextCalls, 0, '非本机 Host 的请求不得交给 Vite 后续中间件')

  for (const goodHost of [`127.0.0.1:${proxyPort}`, `localhost:${proxyPort}`, `[::1]:${proxyPort}`, 'localhost', '127.0.0.1']) {
    const r = await rawHttpRequest({ port: proxyPort, reqPath: '/api/x', headers: { Host: goodHost } })
    assert.equal(r.status, 200, `Host=${goodHost} 应照常转发`)
    assert.equal(r.body, 'BACKEND /api/x')
  }
  assert.equal(backendHits.length, 5)
  const page = await rawHttpRequest({ port: proxyPort, reqPath: '/', headers: { Host: `localhost:${proxyPort}` } })
  assert.equal(page.status, 200)
  assert.equal(page.body, 'vite-local-fallback')
})

test('外站 Origin 对非代理路径（页面、/zetaoffice）发 OPTIONS 预检同样 403，不带 ACAO、不交给 Vite', async (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'awd-qs-opt-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const { zetaDir, pinPath, pins } = makeFakeVerifiedZetaoffice(dir)
  let proxyPort = 0
  let nextCalls = 0
  const mw = createQuickstartMiddleware({
    zetaofficeRoot: zetaDir,
    backendTarget: 'http://127.0.0.1:9',
    editorStatus: 'ready',
    pinPath,
    pins,
    getServerPort: () => proxyPort,
  })
  const srv = await startLoopbackServer((req, res) => {
    mw(req, res, () => {
      nextCalls++
      res.writeHead(204, { 'Access-Control-Allow-Origin': '*' })
      res.end()
    })
  })
  proxyPort = srv.port
  t.after(() => srv.server.close())

  for (const reqPath of ['/', '/zetaoffice/editor.html', '/src/main.js']) {
    for (const evilOrigin of ['https://evil.example', 'null', 'http://localhost:9999']) {
      const r = await rawHttpRequest({
        port: proxyPort,
        method: 'OPTIONS',
        reqPath,
        headers: { Origin: evilOrigin, 'Access-Control-Request-Method': 'GET' },
      })
      assert.equal(r.status, 403, `OPTIONS ${reqPath} Origin=${evilOrigin} 必须 403`)
      assert.equal(r.headers['access-control-allow-origin'], undefined)
    }
  }
  assert.equal(nextCalls, 0)

  // 同源预检照常交给 Vite
  const same = await rawHttpRequest({
    port: proxyPort,
    method: 'OPTIONS',
    reqPath: '/',
    headers: { Origin: `http://127.0.0.1:${proxyPort}`, 'Access-Control-Request-Method': 'GET' },
  })
  assert.equal(same.status, 204)
  assert.equal(nextCalls, 1)
})

// ---- 2. 校验失败降级为只读预览，绝不加载未通过校验的引擎文件 ----

test('引擎文件 SHA256 不符时，verifyEngineFiles 拒绝且中间件对 /zetaoffice/* 一律返回 404 不加载引擎', async (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'awd-qs-tampered-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const { zetaDir, lowaDir, pinPath, pins } = makeFakeVerifiedZetaoffice(dir)
  // 篡改 soffice.wasm，即便旁边放了假 .sha256 也绝不采信
  writeFileSync(path.join(lowaDir, 'soffice.wasm'), Buffer.from('TAMPERED-WASM'))
  writeFileSync(path.join(lowaDir, 'soffice.wasm.sha256'), sha256(Buffer.from('TAMPERED-WASM')))

  const check = verifyEngineFiles(zetaDir, { pinPath, pins })
  assert.equal(check.ok, false)
  assert.match(check.reason, /sha256|checksum|mismatch/i)

  const mw = createQuickstartMiddleware({
    zetaofficeRoot: zetaDir,
    backendTarget: 'http://127.0.0.1:9696',
    editorStatus: 'ready',
    pinPath,
    pins,
  })
  assert.equal(mw.status.editorReady, false)
  assert.equal(mw.status.editorDegraded, true)

  const srv = await startLoopbackServer((req, res) => {
    mw(req, res, () => { res.writeHead(200); res.end('app-shell') })
  })
  t.after(() => srv.server.close())

  for (const p of ['/zetaoffice/editor.html', '/zetaoffice/lowa/soffice.js', '/zetaoffice/lowa/soffice.wasm']) {
    const r = await rawHttpRequest({ port: srv.port, reqPath: p })
    assert.equal(r.status, 404, `未通过校验时 ${p} 必须返回 404 绝不加载`)
  }
})

test('vite.config.js 在 quickstart 模式下仅绑定 127.0.0.1 且关闭 Vite 默认 cors: true', () => {
  const viteCfg = readFileSync(path.join(repoRoot, 'frontend/vite.config.js'), 'utf8')
  assert.match(viteCfg, /quickstartEditorPlugin/)
  assert.match(viteCfg, /isQuickstartActive/)
  assert.match(viteCfg, /127\.0\.0\.1/)
  assert.match(viteCfg, /cors:\s*quickstartActive\s*\?\s*false\s*:\s*true|cors:\s*!quickstartActive/)
  assert.equal(isQuickstartActive({ AWD_QUICKSTART_PROXY: '1' }), true)
  assert.equal(isQuickstartActive({ AWD_QUICKSTART_EDITOR: '1' }), true)
  assert.equal(isQuickstartActive({}), false)
  const plugin = quickstartEditorPlugin({ AWD_QUICKSTART_PROXY: '1', AWD_QUICKSTART_EDITOR_STATUS: 'failed' })
  assert.ok(plugin && plugin.name === 'awd-quickstart-editor')
})

// ---- 3. quickstart.sh 桩集成：默认装编辑器、校验/构建失败降级预览且删未校验文件、排错开关可关 ----

function setupQuickstartEditorStub({ buildZetaExit = 0, fetchLowaScript = null } = {}) {
  const root = mkdtempSync(path.join(tmpdir(), 'awd-qs-editor-'))
  for (const d of [
    'scripts',
    'demo/tools',
    'frontend/node_modules/@dcloudio/vite-plugin-uni/bin',
    'backend/target',
    'bin',
  ]) {
    mkdirSync(path.join(root, d), { recursive: true })
  }
  cpSync(here, path.join(root, 'scripts/quickstart'), { recursive: true })
  cpSync(path.join(repoRoot, 'docker-compose.dev.yml'), path.join(root, 'docker-compose.dev.yml'))
  writeFileSync(
    path.join(root, 'scripts/quickstart.sh'),
    SCRIPT
      .replace(/^BACKEND_PORT=\d+/m, 'BACKEND_PORT=1')
      .replace(/^WEB_PORT=\d+/m, 'WEB_PORT=2')
      .replaceAll('/usr/libexec/java_home', '/nonexistent/java_home'),
  )
  writeFileSync(path.join(root, 'frontend/node_modules/.package-lock.json'), '{}')
  writeFileSync(path.join(root, 'backend/target/backend-0.jar'), 'stub-jar')
  writeFileSync(
    path.join(root, 'frontend/node_modules/@dcloudio/vite-plugin-uni/bin/uni.js'),
    `const fs = require('node:fs');
fs.writeFileSync(${JSON.stringify(path.join(root, 'frontend.env.json'))}, JSON.stringify({
  argv: process.argv.slice(2),
  AWD_QUICKSTART_PROXY: process.env.AWD_QUICKSTART_PROXY,
  AWD_QUICKSTART_EDITOR_STATUS: process.env.AWD_QUICKSTART_EDITOR_STATUS,
  VITE_QUICKSTART_EDITOR_DEGRADED: process.env.VITE_QUICKSTART_EDITOR_DEGRADED,
  VITE_QUICKSTART_SAMPLE_DEMO: process.env.VITE_QUICKSTART_SAMPLE_DEMO,
  VITE_API_BASE_URL: process.env.VITE_API_BASE_URL,
  AWD_BACKEND_PROXY_TARGET: process.env.AWD_BACKEND_PROXY_TARGET,
}));
process.exit(0);`,
  )
  writeFileSync(path.join(root, 'scripts/quickstart/seed-demo.mjs'), 'console.log("ok"); console.log("99")')
  writeFileSync(path.join(root, 'scripts/quickstart/browser.mjs'), 'process.exit(0)')
  writeFileSync(
    path.join(root, 'scripts/quickstart/auth.mjs'),
    readFileSync(path.join(here, 'auth.mjs'), 'utf8').replace(
      "if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === '--health') {",
      "if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === '--health') { process.exit(0) } if (false) {",
    ),
  )
  writeFileSync(
    path.join(root, 'demo/tools/fetch-lowa.mjs'),
    fetchLowaScript || `import fs from 'node:fs';
import path from 'node:path';
fs.writeFileSync(${JSON.stringify(path.join(root, 'fetch-lowa.called'))}, process.env.DEMO_STRICT_ENGINE || '');
const lowaDir = path.join(${JSON.stringify(root)}, 'frontend/dist/zetaoffice/lowa');
fs.mkdirSync(lowaDir, { recursive: true });
fs.writeFileSync(path.join(lowaDir, 'soffice.js'), 'ok');
`,
  )

  const docker = `#!/bin/sh
case "$1" in
  image) [ "$3" = -f ] && echo sha256:pinned; exit 0 ;;
  compose)
    case "$*" in
      *" ps "*) echo cid-stub; exit 0 ;;
    esac
    exit 0 ;;
  inspect) echo "cid-stub true sha256:pinned"; exit 0 ;;
esac
exit 0`
  const java = `#!/bin/sh
if [ "$1" = -version ]; then echo 'openjdk version "21.0.1"' >&2; exit 0; fi
exec sleep 60`
  const npm = `#!/bin/sh
echo "$*" >> "$STUB/npm.log"
if [ "$1" = "run" ] && [ "$2" = "build:zetaoffice" ]; then
  mkdir -p "$STUB/frontend/dist/zetaoffice"
  echo '<canvas id="qtcanvas"></canvas>' > "$STUB/frontend/dist/zetaoffice/editor.html"
  exit ${buildZetaExit}
fi
exit 0`
  const stubs = { docker, java, curl: '#!/bin/sh\nexit 0', npm, mvn: '#!/bin/sh\nexit 0' }
  for (const [name, body] of Object.entries(stubs)) {
    const fp = path.join(root, 'bin', name)
    writeFileSync(fp, `${body}\n`)
    chmodSync(fp, 0o755)
  }
  return root
}

function runQuickstartStub(root, extraEnv = {}) {
  return new Promise((resolve) => {
    const child = spawn('/bin/bash', [path.join(root, 'scripts/quickstart.sh')], {
      env: {
        PATH: `${path.join(root, 'bin')}:${path.dirname(process.execPath)}:/usr/bin:/bin`,
        HOME: root,
        STUB: root,
        AWD_NO_OPEN: '0',
        AWD_ACCEPTANCE: '1',
        AWD_SKIP_BUILD: '1',
        ...extraEnv,
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    let out = '', err = ''
    child.stdout.on('data', (d) => { out += d })
    child.stderr.on('data', (d) => { err += d })
    const guard = setTimeout(() => child.kill('SIGKILL'), 20000)
    child.on('exit', (code) => { clearTimeout(guard); resolve({ code, out, err }) })
  })
}

test('quickstart.sh 默认装编辑器（无需环境变量）：执行 build:zetaoffice 与严格校验 fetch-lowa，并启用本机同源代理', async (t) => {
  const root = setupQuickstartEditorStub()
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const r = await runQuickstartStub(root)
  assert.equal(r.code, 0, r.out + r.err)
  assert.match(readFileSync(path.join(root, 'npm.log'), 'utf8'), /run build:zetaoffice/)
  assert.equal(readFileSync(path.join(root, 'fetch-lowa.called'), 'utf8'), '1', '必须设 DEMO_STRICT_ENGINE=1')
  assert.match(r.out, /\[quickstart\] editor_status=ready/)
  const fe = JSON.parse(readFileSync(path.join(root, 'frontend.env.json'), 'utf8'))
  assert.equal(fe.AWD_QUICKSTART_PROXY, '1')
  assert.equal(fe.AWD_QUICKSTART_EDITOR_STATUS, 'ready')
  assert.equal(fe.VITE_QUICKSTART_EDITOR_DEGRADED, '0')
  assert.equal(fe.VITE_QUICKSTART_SAMPLE_DEMO, '1')
  assert.equal(fe.VITE_API_BASE_URL, 'same-origin')
  assert.equal(fe.AWD_BACKEND_PROXY_TARGET, 'http://127.0.0.1:1')
  assert.ok(fe.argv.includes('--host') && fe.argv.includes('127.0.0.1'), `uni.js 必须仅监听 127.0.0.1: ${JSON.stringify(fe.argv)}`)
})

test('quickstart.sh 下载或校验失败时照样启动，终端说明只能预览，并删除未通过校验的引擎文件', async (t) => {
  const root = setupQuickstartEditorStub({
    fetchLowaScript: `import fs from 'node:fs';
import path from 'node:path';
const lowaDir = path.join(process.env.STUB, 'frontend/dist/zetaoffice/lowa');
fs.mkdirSync(lowaDir, { recursive: true });
fs.writeFileSync(path.join(lowaDir, 'soffice.wasm'), 'CORRUPT-UNVERIFIED');
console.error('checksum mismatch for soffice.wasm');
process.exit(1);`,
  })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const r = await runQuickstartStub(root)
  assert.equal(r.code, 0, `降级后演示必须照样启动:\n${r.out}\n${r.err}`)
  assert.match(r.out + r.err, /编辑器没装上，现在只能预览/)
  assert.match(r.out, /\[quickstart\] editor_status=degraded-preview/)
  assert.equal(existsSync(path.join(root, 'frontend/dist/zetaoffice/lowa')), false, '未通过校验的引擎目录必须被清除')
  assert.equal(existsSync(path.join(root, 'frontend/dist/zetaoffice/editor.html')), false, '降级时不得保留 editor.html')
  const fe = JSON.parse(readFileSync(path.join(root, 'frontend.env.json'), 'utf8'))
  assert.equal(fe.AWD_QUICKSTART_EDITOR_STATUS, 'failed')
  assert.equal(fe.VITE_QUICKSTART_EDITOR_DEGRADED, '1')
})

test('quickstart.sh 构建 zetaoffice 失败时同样降级为预览且照样启动', async (t) => {
  const root = setupQuickstartEditorStub({ buildZetaExit: 1 })
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const r = await runQuickstartStub(root)
  assert.equal(r.code, 0, r.out + r.err)
  assert.match(r.out + r.err, /编辑器没装上，现在只能预览/)
  assert.equal(existsSync(path.join(root, 'fetch-lowa.called')), false)
  assert.equal(existsSync(path.join(root, 'frontend/dist/zetaoffice/editor.html')), false)
  const fe = JSON.parse(readFileSync(path.join(root, 'frontend.env.json'), 'utf8'))
  assert.equal(fe.AWD_QUICKSTART_EDITOR_STATUS, 'failed')
  assert.equal(fe.VITE_QUICKSTART_EDITOR_DEGRADED, '1')
})

test('quickstart.sh 设 AWD_NO_EDITOR=1 可排错关闭编辑器安装', async (t) => {
  const root = setupQuickstartEditorStub()
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const r = await runQuickstartStub(root, { AWD_NO_EDITOR: '1' })
  assert.equal(r.code, 0, r.out + r.err)
  assert.equal(existsSync(path.join(root, 'npm.log')), false, '关闭开关后不得跑 build:zetaoffice')
  assert.equal(existsSync(path.join(root, 'fetch-lowa.called')), false, '关闭开关后不得跑 fetch-lowa')
  assert.match(r.out, /\[quickstart\] editor_status=disabled/)
  const fe = JSON.parse(readFileSync(path.join(root, 'frontend.env.json'), 'utf8'))
  assert.equal(fe.AWD_QUICKSTART_EDITOR_STATUS, 'disabled')
  assert.equal(fe.VITE_QUICKSTART_EDITOR_DEGRADED, '0')
})

// ---- 4. 认证三件套种子数据（示例修订、依据链接、Git 分叉稿） ----

test('seed-demo.mjs 通过 auth.mjs 认证上传 6 份材料、3 条依据链接与 Git 分叉稿', async () => {
  const calls = []
  let nextFileId = 100
  const fakeFetch = async (url, opts = {}) => {
    const headers = opts.headers || {}
    assert.equal(headers['X-Session-Id'], 'qs-auth-session', `每次请求必须带认证会话头: ${opts.method} ${url}`)
    const pathname = new URL(url).pathname
    calls.push({ method: opts.method, pathname })
    if (opts.method === 'GET' && pathname === '/api/projects/my') return { ok: true, status: 200, json: async () => [] }
    if (opts.method === 'POST' && pathname === '/api/projects') return { ok: true, status: 200, json: async () => ({ id: 77 }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/files/file') return { ok: true, status: 200, json: async () => ({ id: ++nextFileId }) }
    if (opts.method === 'POST' && /\/api\/files\/\d+\/upload$/.test(pathname)) return { ok: true, status: 200, json: async () => ({ code: 0 }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/evidence-links') return { ok: true, status: 200, json: async () => ({ code: 0 }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/version/enable') return { ok: true, status: 200, json: async () => ({ code: 0 }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/version/session/end') return { ok: true, status: 200, json: async () => ({ data: { ok: true } }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/version/draft') return { ok: true, status: 200, json: async () => ({ data: { draftId: 'draft-1' } }) }
    if (opts.method === 'POST' && pathname === '/api/projects/77/version/switch-mainline') return { ok: true, status: 200, json: async () => ({ code: 0 }) }
    throw new Error(`unexpected ${opts.method} ${pathname}`)
  }

  const res = await seedDemo({
    base: 'http://127.0.0.1:9696',
    lang: 'zh',
    authenticateFn: async () => ({ sessionId: 'qs-auth-session', user: { id: 1 } }),
    fetchFn: fakeFetch,
    sleepFn: async () => {},
  })
  assert.equal(res.projectId, 77)
  assert.equal(res.fileCount, 6)
  assert.equal(res.linkCount, 3)
  assert.equal(calls.filter((c) => c.pathname === '/api/projects/77/evidence-links').length, 3)
  assert.equal(calls.filter((c) => c.pathname === '/api/projects/77/version/draft').length, 1)
  assert.equal(calls.filter((c) => c.pathname === '/api/projects/77/version/switch-mainline').length, 1)
  assert.equal(calls.filter((c) => c.pathname === '/api/projects/77/version/session/end').length, 3)
})

test('seed-demo.mjs 命令行传入的后端地址优先于 DEMO_BASE 环境变量', () => {
  assert.equal(resolveSeedBase('http://127.0.0.1:19696/', { DEMO_BASE: 'http://other.example:9696' }), 'http://127.0.0.1:19696')
  assert.equal(resolveSeedBase(undefined, { DEMO_BASE: 'http://127.0.0.1:7000/' }), 'http://127.0.0.1:7000')
  assert.equal(resolveSeedBase(undefined, {}), 'http://127.0.0.1:9696')
  // quickstart.sh 确实显式传了本次后端地址
  assert.match(SCRIPT, /seed-demo\.mjs" "http:\/\/127\.0\.0\.1:\$BACKEND_PORT"/)
})

// ---- 5. 页面「示例」标注与降级提示（含 20 语种 i18n） ----

test('页面存在可见的「示例」标注与降级预览提示，文案全部走 i18n', () => {
  // 只标 seed-demo.mjs 建的那个演示项目（按 seed 输出的 id 判断），用户自建项目不标
  const qs = { sampleDemo: true, demoProjectId: '77' }
  assert.equal(isQuickstartSampleProject({ id: 77, name: '演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）' }, qs), true)
  assert.equal(isQuickstartSampleProject({ id: '77', name: '任意名字' }, qs), true)
  assert.equal(isQuickstartSampleProject({ id: 78, name: '我自己建的项目' }, qs), false)
  assert.equal(isQuickstartSampleProject({ id: 78, name: '演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）' }, qs), false, '同名的自建项目也不标')
  assert.equal(isQuickstartSampleProject({ id: 78, name: 'Demo matter: equipment supply dispute (AI WorkDeck 5-minute demo)' }, qs), false)
  assert.equal(isQuickstartSampleProject({ name: '无 id 项目' }, qs), false)
  assert.equal(isQuickstartSampleProject({ id: 77 }, { sampleDemo: false, demoProjectId: '77' }), false, 'sampleDemo 是总开关')
  assert.equal(isQuickstartSampleProject({ id: 77 }, { sampleDemo: true, demoProjectId: '' }), false, '没有演示项目 id 时谁都不标')
  assert.equal(isQuickstartSampleProject({ id: 77 }, { sampleDemo: true }), false)
  assert.equal(isQuickstartSampleProject({ id: 77, name: '演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）' }), false, '非 quickstart 构建不标')

  // id 的唯一来源：seed-demo 输出 → quickstart.sh 导出 → 插件注入
  assert.match(SCRIPT, /^DEMO_ID="\$\(tail -1 "\$DATA\/seed\.out"\)"$/m)
  assert.match(SCRIPT, /^export VITE_QUICKSTART_DEMO_PROJECT_ID="\$DEMO_ID"$/m)
  assert.ok(SCRIPT.indexOf('export VITE_QUICKSTART_DEMO_PROJECT_ID') > SCRIPT.indexOf('DEMO_ID="$(tail -1'))
  const plugin = quickstartEditorPlugin({ AWD_QUICKSTART_PROXY: '1', AWD_QUICKSTART_EDITOR_STATUS: 'disabled', VITE_QUICKSTART_DEMO_PROJECT_ID: '77' })
  const injected = JSON.parse(plugin.config().define.__AWD_QUICKSTART_STATUS__)
  assert.equal(injected.demoProjectId, '77')
  assert.equal(isQuickstartSampleProject({ id: 77 }, injected), true)
  assert.equal(isQuickstartSampleProject({ id: 5 }, injected), false)
  const junk = quickstartEditorPlugin({ AWD_QUICKSTART_PROXY: '1', AWD_QUICKSTART_EDITOR_STATUS: 'disabled', VITE_QUICKSTART_DEMO_PROJECT_ID: 'x; rm' })
  assert.equal(JSON.parse(junk.config().define.__AWD_QUICKSTART_STATUS__).demoProjectId, '')
  assert.equal(isQuickstartEditorDegraded({ editorDegraded: true }), true)
  assert.equal(isQuickstartEditorDegraded({ editorDegraded: false }), false)

  const overviewVue = readFileSync(path.join(repoRoot, 'frontend/src/pages/project-overview/project-overview.vue'), 'utf8')
  assert.match(overviewVue, /workbench\.quickstart\.sampleBadge/)
  assert.match(overviewVue, /workbench\.quickstart\.sampleNotice/)
  assert.match(overviewVue, /workbench\.quickstart\.editorDegradedTitle/)
  assert.match(overviewVue, /workbench\.quickstart\.editorDegradedBody/)

  const previewVue = readFileSync(path.join(repoRoot, 'frontend/src/components/FilePreview.vue'), 'utf8')
  assert.match(previewVue, /editor\.quickstartEditorFailedTitle/)

  const zhWorkbench = readFileSync(path.join(repoRoot, 'frontend/src/locales/zh-CN/workbench.js'), 'utf8')
  assert.match(zhWorkbench, /示例/)
  assert.match(zhWorkbench, /编辑器没装上，现在只能预览/)
})

test('demo/tools/lowa-pin.sh 在不含 .github/ 的源码包中通过 scripts/quickstart/lowa-pin.txt 正常解析引擎版本', async (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'awd-qs-pin-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  mkdirSync(path.join(dir, 'demo/tools'), { recursive: true })
  mkdirSync(path.join(dir, 'scripts/quickstart'), { recursive: true })
  cpSync(path.join(repoRoot, 'demo/tools/lowa-pin.sh'), path.join(dir, 'demo/tools/lowa-pin.sh'))
  writeFileSync(path.join(dir, 'scripts/quickstart/lowa-pin.txt'), 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r16-1g/\n')
  const r = await new Promise((resolve) => {
    const p = spawn('/bin/bash', [path.join(dir, 'demo/tools/lowa-pin.sh')], { stdio: ['ignore', 'pipe', 'pipe'] })
    let out = '', err = ''
    p.stdout.on('data', (d) => { out += d })
    p.stderr.on('data', (d) => { err += d })
    p.on('exit', (code) => resolve({ code, out: out.trim(), err }))
  })
  assert.equal(r.code, 0, r.err)
  assert.equal(r.out, 'https://www.aiworkdeck.com/lowa-engine/24.2.8-zh-r16-1g/')
})
