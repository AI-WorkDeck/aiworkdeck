// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The user's own AI accounts (dev-board#2863). The secret store is always a fake: tests never touch the real keychain.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const http = require('http')
const os = require('os')
const path = require('path')
const { createOwnAiAccounts, registerOwnAiIpc } = require('../main/own-ai/accounts')
const { requestOwnedBackend } = require('../main/services/backend-service')

const KEY = 'sk-test-SECRET-1'
const OTHER = 'sk-test-SECRET-2'
const LEGACY = '/api/desktop/own-ai/legacy-key'

function fakeSecretStore() {
  const store = {
    available: true,
    calls: 0,
    isEncryptionAvailable() { store.calls++; return store.available },
    encryptString(text) { store.calls++; return Buffer.from('enc:' + [...text].reverse().join('')) },
    decryptString(data) {
      store.calls++
      const text = data.toString()
      if (!text.startsWith('enc:')) throw new Error('bad ciphertext')
      return [...text.slice(4)].reverse().join('')
    },
  }
  return store
}

/** The three backend endpoints, as DesktopOwnAiController answers them. */
function fakeBackend(legacy = { apiKey: '', baseUrl: '' }) {
  const backend = { legacy, up: true, held: null, posts: 0 }
  backend.control = async (method, route, body) => {
    if (!backend.up) return null
    if (route === '/api/desktop/own-ai/accounts') { backend.posts++; backend.held = body.accounts; return { status: 204, body: null } }
    if (route === LEGACY) return { status: 200, body: { ...backend.legacy } }
    if (route === LEGACY + '/clear') {
      if (body.apiKey !== backend.legacy.apiKey) return { status: 409, body: null }
      backend.legacy.apiKey = ''
      return { status: 204, body: null }
    }
    throw new Error('unexpected route ' + method + ' ' + route)
  }
  return backend
}

function setup(t, { legacy, secretStore = fakeSecretStore(), dir } = {}) {
  if (!dir) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'own-ai-'))
    t.after(() => fs.rmSync(root, { recursive: true, force: true }))
    dir = path.join(root, 'credentials')
  }
  const backend = fakeBackend(legacy)
  const accounts = createOwnAiAccounts({ dir, secretStore, control: backend.control, retryDelayMs: 1 })
  return { dir, backend, secretStore, accounts, file: (p) => path.join(dir, `own-ai-${p}.enc`) }
}

test('a saved key is encrypted on disk, handed to the backend, and never reported back', async (t) => {
  const { accounts, backend, file, dir } = setup(t)
  const result = await accounts.save('deepseek', { apiKey: `  ${KEY}\n` })
  assert.deepStrictEqual(backend.held, { deepseek: { apiKey: KEY } })
  assert.strictEqual(result.delivered, true)
  assert.deepStrictEqual(result.accounts.deepseek, { saved: true })
  assert.ok(!JSON.stringify(result).includes(KEY))
  assert.ok(!fs.readFileSync(file('deepseek'), 'utf8').includes(KEY))
  assert.deepStrictEqual(fs.readdirSync(dir), ['own-ai-deepseek.enc'], 'no temp file is left behind')
  if (process.platform !== 'win32') {
    assert.strictEqual(fs.statSync(file('deepseek')).mode & 0o777, 0o600)
    assert.strictEqual(fs.statSync(dir).mode & 0o777, 0o700)
  }
})

test('without system encryption nothing is written', async (t) => {
  const { accounts, secretStore, dir } = setup(t)
  secretStore.available = false
  await assert.rejects(accounts.save('deepseek', { apiKey: KEY }), { code: 'encryption-unavailable' })
  assert.ok(!fs.existsSync(dir))
})

test('someone without an own account never touches the system key store', async (t) => {
  const { accounts, backend, secretStore } = setup(t)
  assert.strictEqual(await accounts.backendReady(), true)
  const { accounts: list, legacy } = await accounts.status()
  assert.deepStrictEqual(list.claude, { saved: false })
  assert.strictEqual(legacy, 'none')
  assert.deepStrictEqual(backend.held, {})
  assert.strictEqual(secretStore.calls, 0)
})

test('keys and addresses that cannot be used are refused before anything is stored', async (t) => {
  const { accounts, dir } = setup(t)
  for (const apiKey of ['', '   ', 'two words', 'line\nbreak', '密钥', undefined, 'x'.repeat(2049)]) {
    await assert.rejects(accounts.save('openai', { apiKey }), { code: 'invalid-key' })
  }
  for (const baseUrl of ['', 'nonsense', 'http://example.com/v1', 'http://localhost.example.com', 'ftp://127.0.0.1',
    'https://user:pw@example.com', 'https://example.com/v1?k=1']) {
    await assert.rejects(accounts.save('custom', { apiKey: KEY, baseUrl }), { code: 'invalid-url' })
  }
  for (const provider of ['nobody', '../deepseek', '__proto__', 'constructor', undefined]) {
    await assert.rejects(accounts.save(provider, { apiKey: KEY }), { code: 'unknown-provider' })
    await assert.rejects(accounts.clear(provider), { code: 'unknown-provider' })
  }
  assert.ok(!fs.existsSync(dir))
})

test('only the custom account carries an address, sealed with its key', async (t) => {
  const { accounts, backend, file } = setup(t)
  await accounts.save('claude', { apiKey: KEY, baseUrl: 'https://elsewhere.example' })
  const { accounts: list } = await accounts.save('custom', { apiKey: OTHER, baseUrl: 'http://127.0.0.1:11434/v1/' })
  assert.deepStrictEqual(backend.held, {
    claude: { apiKey: KEY }, custom: { apiKey: OTHER, baseUrl: 'http://127.0.0.1:11434/v1' },
  })
  assert.deepStrictEqual(list.custom, { saved: true, baseUrl: 'http://127.0.0.1:11434/v1' })
  assert.ok(!fs.readFileSync(file('custom'), 'utf8').includes('11434'))
})

test('only a model service on this computer may be saved without a key', async (t) => {
  const { accounts, backend } = setup(t)
  const { accounts: list } = await accounts.save('custom', { apiKey: ' ', baseUrl: 'http://localhost:11434/v1' })
  assert.deepStrictEqual(list.custom, { saved: true, baseUrl: 'http://localhost:11434/v1' })
  assert.deepStrictEqual(backend.held, { custom: { apiKey: '', baseUrl: 'http://localhost:11434/v1' } })
  await assert.rejects(accounts.save('custom', { apiKey: '', baseUrl: 'https://example.com/v1' }), { code: 'invalid-key' })
  await assert.rejects(accounts.save('custom', { apiKey: 'two words', baseUrl: 'http://localhost:11434/v1' }), { code: 'invalid-key' })
})

test('adding /v1 to a saved local address keeps its key; any other address change does not', async (t) => {
  const { accounts, backend } = setup(t)
  await accounts.save('custom', { apiKey: KEY, baseUrl: 'http://127.0.0.1:1234' })
  await accounts.save('custom', { apiKey: '', baseUrl: 'http://127.0.0.1:1234/v1' })
  assert.deepStrictEqual(backend.held, { custom: { apiKey: KEY, baseUrl: 'http://127.0.0.1:1234/v1' } })

  for (const baseUrl of ['http://127.0.0.1:4321/v1', 'http://localhost:1234/v1', 'http://127.0.0.1:1234/openai']) {
    await accounts.save('custom', { apiKey: KEY, baseUrl: 'http://127.0.0.1:1234' })
    await accounts.save('custom', { apiKey: '', baseUrl })
    assert.deepStrictEqual(backend.held, { custom: { apiKey: '', baseUrl } })
  }
  await accounts.save('custom', { apiKey: KEY, baseUrl: 'http://127.0.0.1:1234' })
  await accounts.save('custom', { apiKey: OTHER, baseUrl: 'http://127.0.0.1:1234/v1' })
  assert.strictEqual(backend.held.custom.apiKey, OTHER)

  await accounts.save('custom', { apiKey: KEY, baseUrl: 'https://api.example.com' })
  await assert.rejects(accounts.save('custom', { apiKey: '', baseUrl: 'https://api.example.com/v1' }), { code: 'invalid-key' })
})

test('removing an account deletes its file and takes it away from the backend', async (t) => {
  const { accounts, backend, file } = setup(t)
  await accounts.save('deepseek', { apiKey: KEY })
  await accounts.save('openai', { apiKey: OTHER })
  await accounts.clear('deepseek')
  assert.ok(!fs.existsSync(file('deepseek')))
  assert.deepStrictEqual(backend.held, { openai: { apiKey: OTHER } })
})

test('every new backend child gets the accounts again; a backend that is down does not lose them', async (t) => {
  const { accounts, backend, dir, secretStore } = setup(t)
  backend.up = false
  assert.strictEqual((await accounts.save('deepseek', { apiKey: KEY })).delivered, false)
  assert.strictEqual(await accounts.backendReady(), false)
  const next = setup(t, { dir, secretStore }) // the app itself restarted
  assert.strictEqual(await next.accounts.backendReady(), true)
  assert.deepStrictEqual(next.backend.held, { deepseek: { apiKey: KEY } })
})

test('a key that can no longer be opened is reported, kept, and does not block the others', async (t) => {
  const { accounts, backend, file } = setup(t)
  await accounts.save('deepseek', { apiKey: KEY })
  await accounts.save('openai', { apiKey: OTHER })
  fs.writeFileSync(file('deepseek'), 'awd-own-ai-deepseek:v1:encrypted:' + Buffer.from('junk').toString('base64'))
  await accounts.backendReady()
  assert.deepStrictEqual(backend.held, { openai: { apiKey: OTHER } })
  assert.deepStrictEqual((await accounts.status()).accounts.deepseek, { saved: true, problem: 'undecryptable' })
  assert.ok(fs.existsSync(file('deepseek')))
  await accounts.save('deepseek', { apiKey: KEY })
  assert.deepStrictEqual((await accounts.status()).accounts.deepseek, { saved: true })
})

test('concurrent saves end with the last one, on disk and in the backend', async (t) => {
  const { accounts, backend, dir, secretStore } = setup(t)
  await Promise.all(Array.from({ length: 8 }, (_, i) => accounts.save('deepseek', { apiKey: `key-${i}` })))
  assert.deepStrictEqual(backend.held, { deepseek: { apiKey: 'key-7' } })
  const next = setup(t, { dir, secretStore })
  await next.accounts.backendReady()
  assert.deepStrictEqual(next.backend.held, { deepseek: { apiKey: 'key-7' } })
})

test('the old key in the database moves to OpenRouter and is cleared only after it reads back', async (t) => {
  const legacy = { apiKey: KEY, baseUrl: 'https://openrouter.ai/api/v1' }
  const { accounts, backend, dir, secretStore } = setup(t, { legacy })
  await accounts.backendReady()
  assert.deepStrictEqual(backend.held, { openrouter: { apiKey: KEY } })
  assert.strictEqual(legacy.apiKey, '')
  assert.strictEqual((await accounts.status()).legacy, 'moved')
  // Copied last time, but the app stopped before the old value was cleared.
  const again = setup(t, { dir, secretStore, legacy: { apiKey: KEY, baseUrl: '' } })
  await again.accounts.backendReady()
  assert.strictEqual(again.backend.legacy.apiKey, '')
})

test('an old key for another address moves to the custom account with that address', async (t) => {
  const { accounts, backend } = setup(t, { legacy: { apiKey: KEY, baseUrl: 'https://openrouter.ai.example/v1' } })
  await accounts.backendReady()
  assert.deepStrictEqual(backend.held, { custom: { apiKey: KEY, baseUrl: 'https://openrouter.ai.example/v1' } })
})

test('an old key that cannot be moved stays where it is and the user is told', async (t) => {
  const cases = {
    'no system encryption': (s) => { s.secretStore.available = false },
    'does not read back': (s) => { s.secretStore.decryptString = () => { throw new Error('locked') } },
    'unusable address': (s) => { s.backend.legacy.baseUrl = 'http://example.com/v1' },
  }
  for (const [name, spoil] of Object.entries(cases)) {
    const s = setup(t, { legacy: { apiKey: KEY, baseUrl: '' } })
    spoil(s)
    await s.accounts.backendReady()
    assert.strictEqual(s.backend.legacy.apiKey, KEY, name)
    assert.strictEqual((await s.accounts.status()).legacy, 'kept', name)
  }
  const taken = setup(t, { legacy: { apiKey: KEY, baseUrl: '' } })
  await taken.accounts.save('openrouter', { apiKey: OTHER })
  await taken.accounts.backendReady()
  assert.strictEqual(taken.backend.legacy.apiKey, KEY)
  assert.deepStrictEqual(taken.backend.held, { openrouter: { apiKey: OTHER } })
  assert.strictEqual((await taken.accounts.status()).legacy, 'kept')
})

test('IPC answers only the main window, with codes and without keys', async (t) => {
  const { accounts, secretStore } = setup(t)
  const handlers = {}
  registerOwnAiIpc({ handle: (name, fn) => { handlers[name] = fn } }, () => accounts, (event) => event.main)
  assert.deepStrictEqual(Object.keys(handlers).sort(), [
    'checkba:own-ai-clear',
    'checkba:own-ai-plan-cancel-sign-in',
    'checkba:own-ai-plan-recheck',
    'checkba:own-ai-plan-sign-in',
    'checkba:own-ai-plan-sign-out',
    'checkba:own-ai-plan-switch-profile',
    'checkba:own-ai-plan-usage',
    'checkba:own-ai-save',
    'checkba:own-ai-status',
  ])
  for (const handler of Object.values(handlers)) {
    assert.deepStrictEqual(await handler({ main: false }, { provider: 'deepseek', apiKey: KEY }), { ok: false, code: 'denied' })
  }
  const saved = await handlers['checkba:own-ai-save']({ main: true }, { provider: 'deepseek', apiKey: KEY })
  assert.strictEqual(saved.ok, true)
  assert.ok(!JSON.stringify(saved).includes(KEY))
  assert.deepStrictEqual(await handlers['checkba:own-ai-save']({ main: true }), { ok: false, code: 'unknown-provider' })
  secretStore.available = false
  assert.deepStrictEqual(await handlers['checkba:own-ai-save']({ main: true }, { provider: 'openai', apiKey: KEY }),
    { ok: false, code: 'encryption-unavailable' })
})

test('keys are sent only to the bound child this shell owns, with its control token', async (t) => {
  const seen = []
  const server = http.createServer((req, res) => {
    let body = ''
    req.on('data', (chunk) => { body += chunk })
    req.on('end', () => { seen.push({ method: req.method, url: req.url, token: req.headers['x-awd-backend-control-token'], body }); res.statusCode = 204; res.end() })
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const state = { owned: true, bound: true, launch: { controlToken: 'child-token' } }
  const services = { ports: { backend: server.address().port }, getLaunch: () => state.launch, isOwned: () => state.owned, isBound: () => state.bound }
  const send = () => requestOwnedBackend(services, 'POST', '/api/x', { 名: KEY })
  assert.strictEqual((await send()).status, 204)
  assert.deepStrictEqual(seen, [{ method: 'POST', url: '/api/x', token: 'child-token', body: JSON.stringify({ 名: KEY }) }])
  for (const change of [{ owned: false }, { bound: false }, { launch: undefined }, { launch: {} }]) {
    const before = { ...state }
    Object.assign(state, change)
    assert.strictEqual(await send(), null)
    Object.assign(state, before)
  }
  assert.strictEqual(await requestOwnedBackend(null, 'GET', '/api/x'), null)
  assert.strictEqual(seen.length, 1)
})

test('a key the backend did not receive is handed over again when the page asks for the status', async (t) => {
  const { accounts, backend } = setup(t)
  await accounts.save('deepseek', { apiKey: KEY })
  backend.up = false
  assert.strictEqual((await accounts.save('deepseek', { apiKey: OTHER })).delivered, false)
  assert.strictEqual((await accounts.status()).delivered, false)
  backend.up = true
  assert.strictEqual((await accounts.status()).delivered, true)
  assert.deepStrictEqual(backend.held, { deepseek: { apiKey: OTHER } })
  const { posts } = backend
  await accounts.status()
  assert.strictEqual(backend.posts, posts, 'nothing is sent again once it arrived')
  backend.up = false
  assert.strictEqual((await accounts.clear('deepseek')).delivered, false)
  backend.up = true
  assert.strictEqual((await accounts.status()).delivered, true)
  assert.deepStrictEqual(backend.held, {}, 'a removed key leaves the backend too')
})
