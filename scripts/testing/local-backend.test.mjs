// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { backendEnv, fetch, authenticatePage } from './local-backend.mjs'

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
