// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'
import { backendEnv, fetch, authenticatePage, localOnlyEnv, servicesOffEnv } from './local-backend.mjs'

const script = fileURLToPath(new URL('local-backend.mjs', import.meta.url))
const hostsFile = fileURLToPath(new URL('loopback-hosts', import.meta.url))

test('a test backend gets no address outside this computer', () => {
  const env = backendEnv(16450, ['http://127.0.0.1:5174'])
  assert.equal(env.AWD_TEST_LOCAL_ONLY, 'true')
  const addresses = Object.entries(env).filter(([name]) => /_URLS?$/.test(name))
  assert.equal(addresses.length, 10)
  for (const [name, value] of addresses) assert.ok(['127.0.0.1', '[::1]', 'localhost'].includes(new URL(value).hostname), name)
  // no site may sit on the host of the fake servers, which the backend would then not contact before a site is chosen
  for (const name of ['AI_ACCOUNT_SITES_CN_BASE_URL', 'AI_ACCOUNT_SITES_INTL_BASE_URL']) assert.ok(new URL(env[name]).hostname !== '127.0.0.1', name)
  assert.equal(env.SECURITY_CORS_ALLOWED_ORIGINS, 'http://127.0.0.1:5174')
  const names = fs.readFileSync(hostsFile, 'utf8').split('\n').filter(line => line && !line.startsWith('#'))
  assert.deepEqual(names, ['127.0.0.1 localhost', '127.0.0.1 cloud-ai.test', '::1 localhost'])
})

test('the Java options of the caller are kept', () => {
  const options = localOnlyEnv('-Duser.home=/x').JAVA_TOOL_OPTIONS
  assert.ok(options.startsWith('-Duser.home=/x -Djava.net.useSystemProxies=false '), options)
  assert.ok(options.includes('-Djdk.net.hosts.file=' + hostsFile), options)
})

test('a test with a real account keeps only the other services off', () => {
  const env = backendEnv(16451, [], servicesOffEnv)
  assert.ok(env.AWD_BACKEND_ACCESS_TOKEN && env.MOBILE_RELAY_BASE_URL)
  for (const name of ['AWD_TEST_LOCAL_ONLY', 'AI_ACCOUNT_SITES_CN_BASE_URL', 'JAVA_TOOL_OPTIONS']) assert.equal(env[name], undefined)
})

test('a shell script gets the same settings, and no settings without a port', () => {
  const env = { ...process.env, JAVA_TOOL_OPTIONS: `-Da=it's` }
  const printed = execFileSync('bash', ['-c', 'settings="$(node "$1" --env 16452 http://a http://b)" && eval "$settings" && env', '-', script], { env, encoding: 'utf8' })
  const got = Object.fromEntries(printed.split('\n').filter(l => l.includes('=')).map(l => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]))
  const want = { ...localOnlyEnv(env.JAVA_TOOL_OPTIONS), SECURITY_CORS_ALLOWED_ORIGINS: 'http://a,http://b' }
  for (const [name, value] of Object.entries(want)) assert.equal(got[name], value, name)
  assert.match(got.AWD_BACKEND_ACCESS_TOKEN, /^[a-f0-9]{64}$/)
  assert.throws(() => execFileSync(process.execPath, [script, '--env'], { stdio: 'pipe' }))
})

test('test drivers authenticate only their own listeners, never redirect credentials', async t => {
  let token, seen = 0
  const server = http.createServer((req, res) => {
    if (req.headers['x-awd-local-token'] === token) seen++
    if (req.url === '/redirect') { res.writeHead(302, { Location: '/destination' }); res.end(); return }
    res.writeHead(req.headers['x-awd-local-token'] === token ? 200 : 403); res.end()
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); t.after(() => server.close())
  const port = server.address().port, base = `http://127.0.0.1:${port}`
  token = backendEnv(port).AWD_BACKEND_ACCESS_TOKEN
  assert.match(token, /^[a-f0-9]{64}$/)
  assert.ok(token !== backendEnv(port + 1).AWD_BACKEND_ACCESS_TOKEN)
  assert.equal((await globalThis.fetch(base)).status, 403)
  assert.equal((await fetch(base)).status, 200)
  await assert.rejects(fetch(base + '/redirect'))
  assert.equal(seen, 2)
})

test('browser driver rejects workers, foreign frames, and forged headers', async () => {
  const env = backendEnv(16446)
  const frame = { url: () => 'http://127.0.0.1:5174/app' }
  let handler
  const page = { mainFrame: () => frame, setRequestInterception: async () => {}, on: (_, fn) => { handler = fn } }
  await authenticatePage(page, 'http://127.0.0.1:5174')
  for (const [source, target, expected] of [[frame, 'http://127.0.0.1:16446/api/projects', true], [null, 'http://127.0.0.1:16446/api/projects', false], [{ url: () => 'https://evil.example' }, 'http://127.0.0.1:16446/api/projects', false], [frame, 'https://evil.example', false]]) {
    let headers
    handler({ isInterceptResolutionHandled: () => false, frame: () => source, url: () => target, headers: () => ({ 'x-awd-local-token': 'forged' }), continue: options => { headers = options.headers } })
    assert.ok(headers['x-awd-local-token'] === (expected ? env.AWD_BACKEND_ACCESS_TOKEN : undefined))
  }
})

test('browser driver loads owned sandbox plugin documents and their own static resources', async () => {
  const env = backendEnv(16448)
  const base = 'http://127.0.0.1:16448'
  const main = { url: () => 'http://127.0.0.1:5174/app' }
  let handler
  const page = { mainFrame: () => main, setRequestInterception: async () => {}, on: (_, fn) => { handler = fn } }
  await authenticatePage(page, 'http://127.0.0.1:5174')
  function request(frame, url, { navigation = false, method = 'GET', redirects = [] } = {}) {
    let headers
    handler({ isInterceptResolutionHandled: () => false, frame: () => frame, url: () => url,
      method: () => method, isNavigationRequest: () => navigation, resourceType: () => navigation ? 'document' : 'script',
      redirectChain: () => redirects, headers: () => ({}), continue: result => { headers = result.headers } })
    return headers['x-awd-local-token'] === env.AWD_BACKEND_ACCESS_TOKEN
  }
  for (const id of ['lawfirm-management', 'project-im', 'search', 'desensitize', 'voice', 'clipboard', 'litigation-visual']) {
    const url = `${base}/api/plugin-web/${id}/index.html`
    const frame = { parentFrame: () => main }
    for (const initialUrl of ['', 'about:blank']) {
      frame.url = () => initialUrl
      assert.equal(request(frame, url, { navigation: true }), true, `${id} initial document (${initialUrl || 'empty'})`)
      assert.equal(request(frame, url), false, 'uncommitted frame cannot fetch subresources')
      assert.equal(request(frame, `${base}/api/projects`, { navigation: true }), false, 'initial document must be a plugin asset')
    }
    frame.url = () => url
    assert.equal(request(frame, `${base}/api/plugin-web/${id}/assets/panel.js`), true, `${id} script`)
    assert.equal(request(frame, `${base}/api/plugin-web/${id}/style.css`, { method: 'HEAD' }), true, `${id} HEAD`)
    assert.equal(request(frame, `${base}/api/projects`), false, 'business calls use the parent SDK')
    assert.equal(request(frame, `${base}/api/plugin-web/another-plugin/panel.js`), false, 'own plugin only')
    assert.equal(request(frame, url, { method: 'POST' }), false, 'static reads only')
    assert.equal(request(frame, url, { redirects: [{}] }), false, 'no redirected credentials')
    assert.equal(request({ url: () => url, parentFrame: () => frame }, url), false, 'no nested frames')
    assert.equal(request({ url: () => 'about:blank', parentFrame: () => main }, url), false, 'blank subresources')
    assert.equal(request(null, url), false, 'no worker frame')
  }
})
