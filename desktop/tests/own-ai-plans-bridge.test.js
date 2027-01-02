// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop IPC & backend delivery tests for ChatGPT / Claude plans (dev-board#2863).
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { createOwnAiAccounts, registerOwnAiIpc } = require('../main/own-ai/accounts')
const { PLANS_ROUTE, createOwnAiPlansBridge } = require('../main/own-ai/plans-bridge')

const SCRATCH_ROOT = path.join(require('os').tmpdir(), 'awd-own-ai-plan-tests')

function makeTempDir(t) {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, 'plans-bridge-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

function fakeSecretStore() {
  return {
    isEncryptionAvailable: () => true,
    encryptString: (s) => Buffer.from(`enc:${s}`),
    decryptString: (b) => b.toString('utf8').replace(/^enc:/, ''),
  }
}

/** Deterministic fake sign-in manager so bridge & IPC tests never spawn real CLIs. */
function makeFakeSignInManager(initial = {}) {
  let onStateChange = () => {}
  const state = {
    'chatgpt-plan': {
      program: 'ok',
      version: '0.177.4',
      minVersion: '0.177.4',
      command: ['/fake/codex'],
      home: '/fake/ai-plans/codex',
      signedIn: false,
      signingIn: false,
      email: undefined,
      planName: undefined,
      ...(initial['chatgpt-plan'] || {}),
    },
    'claude-plan': {
      program: 'not_installed',
      version: undefined,
      minVersion: '2.1.355',
      command: [],
      home: '/fake/ai-plans/claude',
      signedIn: false,
      signingIn: false,
      email: undefined,
      planName: undefined,
      ...(initial['claude-plan'] || {}),
    },
  }
  const fail = (code) => Object.assign(new Error(`own AI plan: ${code}`), { code })
  const requireP = (p) => {
    if (!Object.prototype.hasOwnProperty.call(state, p)) throw fail('unknown-provider')
    return state[p]
  }
  const uiSnap = () =>
    Object.fromEntries(
      Object.entries(state).map(([p, s]) => {
        const o = { program: s.program, minVersion: s.minVersion, signedIn: s.signedIn, signingIn: s.signingIn }
        if (s.version) o.version = s.version
        if (s.signedIn && s.email) o.email = s.email
        if (s.signedIn && s.planName) o.planName = s.planName
        if (s.authStatus) o.authStatus = s.authStatus
        if (s.lastError) o.lastError = s.lastError
        return [p, o]
      })
    )

  const mgr = {
    state,
    recheckCalls: 0,
    disposed: false,
    setOnStateChange(fn) { onStateChange = fn },
    getPlansStatus: uiSnap,
    getBackendPayload: () => ({
      plans: Object.fromEntries(
        Object.entries(state).map(([p, s]) => [
          p,
          {
            command: s.program === 'ok' ? [...s.command] : [],
            env: s.program === 'ok' ? { ...(s.env || {}) } : {},
            batch: s.program === 'ok' ? Boolean(s.batch) : false,
            home: s.home,
            version: s.version || '',
            state: s.program === 'ok' ? (s.signedIn ? 'ok' : 'signed_out') : s.program,
          },
        ])
      ),
    }),
    async recheckAll() { mgr.recheckCalls++; return uiSnap() },
    async recheck(p) {
      const s = requireP(p)
      mgr.recheckCalls++
      if (typeof mgr.onRecheck === 'function') await mgr.onRecheck(p, s)
      return uiSnap()
    },
    async signIn(p) {
      const s = requireP(p)
      if (s.signingIn) throw fail('busy')
      if (s.program !== 'ok') throw fail(s.program)
      s.signingIn = true
      return uiSnap()
    },
    async finishSignIn(p, { email, planName }) {
      const s = requireP(p)
      s.signingIn = false
      s.signedIn = true
      s.email = email
      s.planName = planName
      await onStateChange(p)
      return uiSnap()
    },
    async cancelSignIn(p) {
      const s = requireP(p)
      s.signingIn = false
      return uiSnap()
    },
    async signOut(p) {
      const s = requireP(p)
      if (s.signingIn) throw fail('busy')
      s.signedIn = false
      s.email = undefined
      s.planName = undefined
      await onStateChange(p)
      return uiSnap()
    },
    async dispose() { mgr.disposed = true },
  }
  return mgr
}

function makeFakeBackend() {
  const backend = { up: true, accountPosts: [], planPuts: [] }
  backend.control = async (method, route, body) => {
    if (!backend.up) return null
    if (route === '/api/desktop/own-ai/legacy-key') return { status: 200, body: { apiKey: '', baseUrl: '' } }
    if (route === '/api/desktop/own-ai/accounts') {
      backend.accountPosts.push(JSON.parse(JSON.stringify(body)))
      return { status: 204, body: null }
    }
    if (method === 'PUT' && route === PLANS_ROUTE) {
      backend.planPuts.push(JSON.parse(JSON.stringify(body)))
      if (body?.suspension) {
        return {
          status: 200,
          body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, ackStatus: 'confirmed', confirmed: true } },
        }
      }
      return { status: 204, body: null }
    }
    throw new Error(`unexpected ${method} ${route}`)
  }
  return backend
}

test('IPC enforces main window, rejects save/clear for plan providers, and exposes plan actions & error codes', async (t) => {
  const dir = makeTempDir(t)
  const backend = makeFakeBackend()
  const mgr = makeFakeSignInManager()
  const plans = createOwnAiPlansBridge({
    dataDir: dir,
    control: backend.control,
    retryDelayMs: 1,
    signInManager: mgr,
  })
  mgr.setOnStateChange(() => plans.backendReady())
  const accounts = createOwnAiAccounts({
    dir: path.join(dir, 'credentials'),
    secretStore: fakeSecretStore(),
    control: backend.control,
    retryDelayMs: 1,
    plans,
  })

  const handlers = {}
  registerOwnAiIpc({ handle: (ch, fn) => { handlers[ch] = fn } }, () => accounts, (e) => e.main)

  // Non-main window is always denied
  for (const ch of [
    'checkba:own-ai-plan-sign-in',
    'checkba:own-ai-plan-cancel-sign-in',
    'checkba:own-ai-plan-sign-out',
    'checkba:own-ai-plan-switch-profile',
    'checkba:own-ai-plan-recheck',
    'checkba:own-ai-plan-usage',
  ]) {
    assert.deepStrictEqual(await handlers[ch]({ main: false }, { provider: 'chatgpt-plan' }), { ok: false, code: 'denied' })
  }

  // save and clear refuse plan providers
  assert.deepStrictEqual(
    await handlers['checkba:own-ai-save']({ main: true }, { provider: 'chatgpt-plan', apiKey: 'sk-1234' }),
    { ok: false, code: 'unknown-provider' }
  )
  assert.deepStrictEqual(
    await handlers['checkba:own-ai-clear']({ main: true }, { provider: 'claude-plan' }),
    { ok: false, code: 'unknown-provider' }
  )

  // Not-installed plan returns not_installed code
  assert.deepStrictEqual(
    await handlers['checkba:own-ai-plan-sign-in']({ main: true }, { provider: 'claude-plan' }),
    { ok: false, code: 'not_installed' }
  )

  // Installed plan starts sign-in immediately, duplicate returns busy
  const started = await handlers['checkba:own-ai-plan-sign-in']({ main: true }, { provider: 'chatgpt-plan' })
  assert.strictEqual(started.ok, true)
  assert.strictEqual(started.plans['chatgpt-plan'].signingIn, true)
  assert.deepStrictEqual(
    await handlers['checkba:own-ai-plan-sign-in']({ main: true }, { provider: 'chatgpt-plan' }),
    { ok: false, code: 'busy' }
  )

  // Cancel works cleanly
  const cancelled = await handlers['checkba:own-ai-plan-cancel-sign-in']({ main: true }, { provider: 'chatgpt-plan' })
  assert.strictEqual(cancelled.ok, true)
  assert.strictEqual(cancelled.plans['chatgpt-plan'].signingIn, false)

  // Recheck updates status and delivers to backend
  mgr.state['claude-plan'].program = 'outdated'
  mgr.state['claude-plan'].version = '2.1.300'
  const rechecked = await handlers['checkba:own-ai-plan-recheck']({ main: true }, { provider: 'claude-plan' })
  assert.strictEqual(rechecked.ok, true)
  assert.strictEqual(rechecked.plans['claude-plan'].program, 'outdated')
  assert.deepStrictEqual(
    await handlers['checkba:own-ai-plan-sign-in']({ main: true }, { provider: 'claude-plan' }),
    { ok: false, code: 'outdated' }
  )

  await accounts.dispose()
  assert.strictEqual(mgr.disposed, true)
})

test('email never enters backend requests or logs, and backend restart re-delivers plans', async (t) => {
  const dir = makeTempDir(t)
  const backend = makeFakeBackend()
  const mgr = makeFakeSignInManager()
  const logs = []
  const origLog = console.log
  const origWarn = console.warn
  const origError = console.error
  console.log = (...a) => logs.push(a.join(' '))
  console.warn = (...a) => logs.push(a.join(' '))
  console.error = (...a) => logs.push(a.join(' '))
  t.after(() => {
    console.log = origLog
    console.warn = origWarn
    console.error = origError
  })

  const plans = createOwnAiPlansBridge({
    dataDir: dir,
    control: backend.control,
    retryDelayMs: 1,
    signInManager: mgr,
  })
  mgr.setOnStateChange(() => plans.backendReady())
  const accounts = createOwnAiAccounts({
    dir: path.join(dir, 'credentials'),
    secretStore: fakeSecretStore(),
    control: backend.control,
    retryDelayMs: 1,
    plans,
  })

  // Initial backend start delivers plans
  assert.strictEqual(await accounts.backendReady(), true)
  assert.strictEqual(backend.planPuts.length, 1)
  assert.strictEqual(backend.planPuts[0].plans['chatgpt-plan'].state, 'signed_out')

  // Sign in completes with email & planName: UI sees email, backend NEVER sees email
  const SECRET_EMAIL = 'confidential.partner@lawfirm.example'
  await accounts.planSignIn('chatgpt-plan')
  await mgr.finishSignIn('chatgpt-plan', { email: SECRET_EMAIL, planName: 'pro' })

  const uiStatus = await accounts.status()
  assert.strictEqual(uiStatus.plans['chatgpt-plan'].signedIn, true)
  assert.strictEqual(uiStatus.plans['chatgpt-plan'].email, SECRET_EMAIL)
  assert.strictEqual(uiStatus.plans['chatgpt-plan'].planName, 'pro')
  assert.strictEqual(uiStatus.delivered, true)

  const latestPut = backend.planPuts.at(-1)
  assert.strictEqual(latestPut.plans['chatgpt-plan'].state, 'ok')
  assert.deepStrictEqual(latestPut.plans['chatgpt-plan'].env, {})
  assert.strictEqual(latestPut.plans['chatgpt-plan'].batch, false)
  assert.ok(!JSON.stringify(backend.planPuts).includes(SECRET_EMAIL), 'email must never enter backend PUT')
  assert.ok(!JSON.stringify(backend.planPuts).includes('"email"'), 'email field must not exist in backend PUT')
  assert.ok(!logs.join('\n').includes(SECRET_EMAIL), 'email must never enter console logs')

  // Backend goes down during sign-out -> delivered: false; backend comes back -> status() re-delivers
  backend.up = false
  const outWhileDown = await accounts.planSignOut('chatgpt-plan')
  assert.strictEqual(outWhileDown.delivered, false)
  assert.strictEqual(outWhileDown.plans['chatgpt-plan'].signedIn, false)

  backend.up = true
  const countBeforeRestart = backend.planPuts.length
  const recovered = await accounts.status()
  assert.strictEqual(recovered.delivered, true)
  assert.ok(backend.planPuts.length > countBeforeRestart)
  assert.strictEqual(backend.planPuts.at(-1).plans['chatgpt-plan'].state, 'signed_out')

  // Simulated backend restart: backendReady() re-delivers both accounts and plans
  const beforeReReady = backend.planPuts.length
  const beforeAccReReady = backend.accountPosts.length
  assert.strictEqual(await accounts.backendReady(), true)
  assert.ok(backend.planPuts.length > beforeReReady, 'backend restart must re-send plans')
  assert.ok(backend.accountPosts.length > beforeAccReReady, 'backend restart must re-send accounts')
})

test('planRecheck: unchanged content still delivers PUT with rechecked:[provider], both plans, and no restart', async (t) => {
  const dir = makeTempDir(t)
  const backend = makeFakeBackend()
  const mgr = makeFakeSignInManager({
    'chatgpt-plan': { program: 'ok', version: '0.177.4', signedIn: true, email: 'a@b.example', planName: 'plus', authStatus: 'signed_in' },
    'claude-plan': { program: 'ok', version: '2.1.355', command: ['/fake/claude'], signedIn: true, email: 'c@d.example', planName: 'pro', authStatus: 'signed_in' },
  })
  const plans = createOwnAiPlansBridge({
    dataDir: dir,
    control: backend.control,
    retryDelayMs: 1,
    signInManager: mgr,
  })
  t.after(() => plans.dispose())

  await plans.status()
  assert.strictEqual(backend.planPuts.length, 1)
  assert.strictEqual(backend.planPuts[0].rechecked, undefined, 'passive initial status check must not send rechecked')
  assert.strictEqual(backend.planPuts[0].restart, undefined)

  // Explicit user planRecheck with identical content MUST still send PUT with rechecked:['chatgpt-plan'] and both plans
  const snap = await plans.planRecheck('chatgpt-plan')
  assert.strictEqual(snap.delivered, true)
  assert.strictEqual(backend.planPuts.length, 2, 'unchanged planRecheck must still deliver PUT to backend')
  const put = backend.planPuts[1]
  assert.deepStrictEqual(put.rechecked, ['chatgpt-plan'])
  assert.strictEqual(put.restart, undefined, 'planRecheck must NEVER set restart')
  assert.ok(put.plans['chatgpt-plan'], 'rechecked plan must be present in plans')
  assert.ok(put.plans['claude-plan'], 'other plan must still be sent alongside in plans')
  assert.strictEqual(put.plans['chatgpt-plan'].state, 'ok')
  assert.strictEqual(put.plans['claude-plan'].state, 'ok')

  // Subsequent status() must not resend a stale rechecked mark
  await plans.status()
  assert.strictEqual(backend.planPuts.length, 2)
})

test('planRecheck: failed check (status_check_failed / authStatus unknown or thrown error) does not send rechecked', async (t) => {
  const dir = makeTempDir(t)
  const backend = makeFakeBackend()
  const mgr = makeFakeSignInManager({
    'chatgpt-plan': { program: 'ok', version: '0.177.4', signedIn: true, authStatus: 'signed_in' },
    'claude-plan': { program: 'ok', version: '2.1.355', command: ['/fake/claude'], signedIn: false, authStatus: 'signed_out' },
  })
  const plans = createOwnAiPlansBridge({
    dataDir: dir,
    control: backend.control,
    retryDelayMs: 1,
    signInManager: mgr,
  })
  t.after(() => plans.dispose())

  await plans.status()
  assert.strictEqual(backend.planPuts.length, 1)

  // Case 1: auth status query fails -> authStatus='unknown' & lastError='status_check_failed'
  mgr.onRecheck = (_p, s) => {
    s.authStatus = 'unknown'
    s.lastError = 'status_check_failed'
  }
  await plans.planRecheck('chatgpt-plan')
  assert.strictEqual(backend.planPuts.length, 1, 'failed recheck must not trigger PUT with rechecked')

  // Case 2: manager.recheck throws (e.g. busy) -> rejects and never records rechecked
  mgr.onRecheck = () => { throw Object.assign(new Error('own AI plan: busy'), { code: 'busy' }) }
  await assert.rejects(() => plans.planRecheck('chatgpt-plan'), (e) => e.code === 'busy')
  assert.strictEqual(backend.planPuts.length, 1)

  // Even when a later delivery happens (e.g. backendReady), no failed rechecked leaks into payload
  await plans.backendReady()
  assert.strictEqual(backend.planPuts.at(-1).rechecked, undefined, 'failed recheck must never leak into later PUT')
})

test('planRecheck: failed delivery preserves rechecked and re-sends it on next hand-over without restart', async (t) => {
  const dir = makeTempDir(t)
  const backend = makeFakeBackend()
  const mgr = makeFakeSignInManager({
    'chatgpt-plan': { program: 'ok', version: '0.177.4', signedIn: true, authStatus: 'signed_in' },
    'claude-plan': { program: 'ok', version: '2.1.355', command: ['/fake/claude'], signedIn: true, authStatus: 'signed_in' },
  })
  const plans = createOwnAiPlansBridge({
    dataDir: dir,
    control: backend.control,
    retryDelayMs: 1,
    signInManager: mgr,
  })
  t.after(() => plans.dispose())

  await plans.status()
  assert.strictEqual(backend.planPuts.length, 1)

  // Backend is temporarily unreachable when user clicks Recheck
  backend.up = false
  const downSnap = await plans.planRecheck('claude-plan')
  assert.strictEqual(downSnap.delivered, false)
  assert.strictEqual(backend.planPuts.length, 1)

  // Backend comes back -> next status() delivers both plans WITH preserved rechecked:['claude-plan'] and NO restart
  backend.up = true
  const recovered = await plans.status()
  assert.strictEqual(recovered.delivered, true)
  assert.strictEqual(backend.planPuts.length, 2)
  const retryPut = backend.planPuts[1]
  assert.deepStrictEqual(retryPut.rechecked, ['claude-plan'])
  assert.strictEqual(retryPut.restart, undefined, 're-sent rechecked must not set restart')
  assert.ok(retryPut.plans['chatgpt-plan'] && retryPut.plans['claude-plan'], 'both plans must be sent on retry')

  // Once delivered, a further backendReady() must NOT repeat rechecked
  await plans.backendReady()
  assert.strictEqual(backend.planPuts.at(-1).rechecked, undefined)
})
