// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Test drivers only: credentials never enter application JavaScript or process arguments.
import { randomBytes } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const credentials = new Map()
const nativeFetch = globalThis.fetch
function key(url) {
  const parsed = new URL(url)
  if (parsed.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(parsed.hostname)) return null
  return parsed.port || '80'
}
function registry() {
  const directory = process.env.AWD_TEST_CREDENTIALS_DIR
  if (!directory) return null
  fs.mkdirSync(directory, { recursive: true, mode: 0o700 })
  const stat = fs.lstatSync(directory)
  if (!stat.isDirectory() || (process.getuid && (stat.uid !== process.getuid() || (stat.mode & 0o077)))) throw new Error('Test credentials require an owned 0700 directory')
  return directory
}
function tokenFor(url) {
  const port = key(url)
  if (!port) return null
  if (credentials.has(port)) return credentials.get(port)
  const directory = registry()
  if (!directory) return null
  const file = path.join(directory, `${port}.json`)
  if (!fs.existsSync(file)) return null
  const stat = fs.lstatSync(file)
  if (!stat.isFile() || (process.getuid && (stat.uid !== process.getuid() || (stat.mode & 0o077)))) throw new Error('Unsafe test credential file')
  const token = JSON.parse(fs.readFileSync(file, 'utf8')).token
  credentials.set(port, token)
  return token
}
// Nothing listens on port 9 of this computer, so these services are never reached.
const NOWHERE = 'http://127.0.0.1:9'
// Our own servers, apart from the account server. A test that signs in with a real account takes these alone:
// backendEnv(port, [], servicesOffEnv).
export const servicesOffEnv = {
  MOBILE_RELAY_BASE_URL: NOWHERE, CLOUD_COLLAB_BASE_URL: NOWHERE, FEEDBACK_UPLOAD_URL: NOWHERE,
  TELEMETRY_INGEST_URL: NOWHERE, AI_PLUGINS_REGISTRY_URL: NOWHERE, AI_SKILLS_REGISTRY_URL: NOWHERE,
  AI_PACKS_BASE_URLS: NOWHERE, AI_PACKS_REVOKED_URL: NOWHERE,
}
// Every test backend, started directly or by Electron: no address outside this computer. With AWD_TEST_LOCAL_ONLY the
// backend refuses to start when one is missing or points outside; the Java options stop an address written into the code.
// A test with a server of its own sets that address after this one.
export function localOnlyEnv(javaOptions = process.env.JAVA_TOOL_OPTIONS) {
  const hosts = `-Djdk.net.hosts.file=${fileURLToPath(new URL('loopback-hosts', import.meta.url))}`
  return {
    AWD_TEST_LOCAL_ONLY: 'true', ...servicesOffEnv,
    // Two different addresses keep the two sites apart in the site chooser. Neither host is 127.0.0.1: until a site is
    // chosen the backend contacts no host of a site, and the fake servers of the tests are on 127.0.0.1.
    AI_ACCOUNT_SITES_CN_BASE_URL: 'http://[::1]:9', AI_ACCOUNT_SITES_INTL_BASE_URL: 'http://localhost:9',
    NETWORK_PROXY_AUTO_REFRESH: 'false',
    JAVA_TOOL_OPTIONS: [javaOptions, '-Djava.net.useSystemProxies=false', /\s/.test(hosts) ? `"${hosts}"` : hosts,
      // The database takes this computer's name otherwise, which is not in that file.
      '-Dh2.bindAddress=127.0.0.1'].filter(Boolean).join(' '),
  }
}
export function backendEnv(port, appOrigins = [], network = localOnlyEnv()) {
  const token = randomBytes(32).toString('hex')
  credentials.set(String(port), token)
  const directory = registry()
  if (directory) fs.writeFileSync(path.join(directory, `${port}.json`), JSON.stringify({ token }), { mode: 0o600, flag: 'wx' })
  return { ...network, AWD_BACKEND_ACCESS_TOKEN: token, SECURITY_CORS_ALLOWED_ORIGINS: appOrigins.join(',') }
}
export function fetch(input, init = {}) {
  const url = typeof input === 'string' || input instanceof URL ? input : input.url
  const token = tokenFor(url)
  if (!token) return nativeFetch(input, init)
  const headers = new Headers(init.headers || input.headers)
  headers.set('X-AWD-Local-Token', token)
  // Never forward the launch credential through a redirect.
  return nativeFetch(input, { ...init, headers, redirect: 'error' })
}
function isOwnedPluginResource(request, mainFrame) {
  // Match the desktop's sandbox-plugin static path, not its business API authority.
  const frame = request.frame()
  if (!frame || frame.parentFrame?.() !== mainFrame ||
      !['GET', 'HEAD'].includes(request.method()) || request.redirectChain().length) return false
  const target = new URL(request.url())
  const plugin = target.pathname.match(/^\/api\/plugin-web\/([a-z0-9-]+)\//)
  if (!plugin) return false
  // An iframe inserted with src already set has no committed URL on its first request.
  if (frame.url() === '' || frame.url() === 'about:blank') {
    return request.isNavigationRequest() && request.resourceType() === 'document'
  }
  const source = new URL(frame.url())
  return source.origin === target.origin &&
    source.pathname.startsWith(`/api/plugin-web/${plugin[1]}/`)
}
export async function authenticatePage(page, appOrigin, allowRequest = () => true) {
  const origin = new URL(appOrigin).origin
  await page.setRequestInterception(true)
  page.on('request', request => {
    if (request.isInterceptResolutionHandled()) return
    if (!allowRequest(request.url())) { request.abort(); return }
    const headers = { ...request.headers() }
    delete headers['x-awd-local-token']
    const token = tokenFor(request.url())
    const frame = request.frame()
    // Only the application or its direct plugin's own static reads. Plugin business
    // operations still use the permission-checked parent SDK; workers get nothing.
    if (token) {
      try {
        const mainFrame = page.mainFrame()
        if (new URL(mainFrame.url()).origin === origin &&
            (frame === mainFrame || isOwnedPluginResource(request, mainFrame))) headers['x-awd-local-token'] = token
      } catch { /* missing/initial frame: fail closed */ }
    }
    request.continue({ headers })
  })
}
if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === '--env') {
  // For shell scripts: settings=$(node local-backend.mjs --env <port> [app origin...]) && eval "$settings"
  const [port, ...origins] = process.argv.slice(3)
  if (!/^\d+$/.test(port)) throw new Error('--env needs the port of the backend')
  for (const [name, value] of Object.entries(backendEnv(port, origins))) console.log(`export ${name}='${value.replaceAll("'", "'\\''")}'`)
} else if (process.argv[1] === fileURLToPath(import.meta.url)) {
  // Health probes inherit credentials from the child-launch environment or the protected registry.
  const url = process.argv[2]
  if (process.env.AWD_BACKEND_ACCESS_TOKEN) credentials.set(key(url), process.env.AWD_BACKEND_ACCESS_TOKEN)
  try { const response = await fetch(url); process.stdout.write(String(response.status)); process.exitCode = response.ok ? 0 : 1 }
  catch { process.exitCode = 1 }
}
