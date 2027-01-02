// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-2 review regression tests for desktop plan sign-in and hand-over to the backend (dev-board#2863).
// Only fake programs in isolated temp folders; nothing here signs in to a real account.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { EventEmitter } = require('node:events')
const { terminateProcessTree } = require('../main/own-ai/plan-programs')
const { createPlanSignInManager, parseCodexAccountReply } = require('../main/own-ai/plan-sign-in')
const { PLANS_ROUTE, createOwnAiPlansBridge } = require('../main/own-ai/plans-bridge')
const { createOwnAiAccounts } = require('../main/own-ai/accounts')

const { SCRATCH_ROOT, writeFakeProgram, removeDir } = require('./_lib/fake-program')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

// One fake for both programs. `mode.json` is re-read on every start, so a test can change its behaviour.
const FAKE = (dir) => `const fs = require('node:fs');
const { spawn } = require('node:child_process');
const name = require('node:path').basename(process.argv[1]);
const args = process.argv.slice(2);
const mode = JSON.parse(fs.readFileSync(${JSON.stringify(path.join(dir, 'mode.json'))}, 'utf8'))[name] || {};
fs.appendFileSync(${JSON.stringify(path.join(dir, 'starts.log'))}, name + ' ' + args.join(' ') + '\\n');
const say = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
// A helper that keeps our stdout open after we are gone.
const leaveHelper = () => spawn(process.execPath, ['-e', 'setTimeout(() => {}, 20000)'], { stdio: ['ignore', 'inherit', 'ignore'] });
if (args.includes('--version')) {
  if (mode.versionHang) { setTimeout(() => {}, 20000); return; }
  if (mode.versionExitCode) { process.exit(mode.versionExitCode); }
  setTimeout(() => {
    process.stdout.write(mode.version || (name === 'codex' ? 'codex-cli 0.177.4' : '2.1.355'));
    if (mode.versionHelper) leaveHelper();
    process.exitCode = 0;
    if (mode.versionHelper) setTimeout(() => process.exit(0), 50);
  }, mode.versionDelay || 0);
} else if (name === 'claude') {
  if (args[1] === 'status') {
    if (mode.status === 'crash') process.exit(2);
    say(mode.status === 'in' ? { loggedIn: true, authMethod: 'claudeai', apiProvider: 'firstParty', email: 'a@b.example' } : { loggedIn: false });
    process.exitCode = mode.status === 'in' ? 0 : 1;
  } else if (args[1] === 'login') {
    if (mode.loginHelper) leaveHelper();
    setTimeout(() => process.exit(mode.loginCode || 0), 80);
  }
} else {
  require('node:readline').createInterface({ input: process.stdin }).on('line', (line) => {
    const m = JSON.parse(line);
    if (m.method === 'initialize') say({ id: m.id, result: {} });
    if (m.method === 'account/read') {
      if (mode.read === 'crash') process.exit(1);
      else if (mode.read !== 'hang') say({ id: m.id, result: mode.read === 'odd' ? null : { account: mode.read === 'in' ? { type: 'chatgpt', email: 'u@f.example' } : null } });
    }
    if (m.method === 'account/logout') say({ id: m.id, result: {} });
    if (m.method === 'account/login/start') {
      say({ id: m.id, result: { loginId: 'L', authUrl: 'https://auth.openai.com/oauth' } });
      if (mode.dieAfterStart) { leaveHelper(); setTimeout(() => process.exit(1), 60); }
      else setTimeout(() => say({ method: 'account/login/completed', params: { loginId: 'L', success: true } }), 30);
    }
  });
}
`

function setup(t, modes = {}) {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, 'r2-'))
  t.after(() => removeDir(dir))
  const bin = path.join(dir, 'bin')
  const home = path.join(dir, 'home')
  fs.mkdirSync(bin)
  fs.mkdirSync(home)
  const setModes = (m) => fs.writeFileSync(path.join(dir, 'mode.json'), JSON.stringify(m))
  setModes(modes)
  for (const name of ['codex', 'claude']) writeFakeProgram(path.join(bin, name), FAKE(dir))
  const starts = () => {
    try { return fs.readFileSync(path.join(dir, 'starts.log'), 'utf8').trim().split('\n') } catch { return [] }
  }
  const options = {
    probeOptions: { homePath: home, pathEnv: bin, systemDirs: [], codexAppDirs: [] },
    env: { PATH: bin },
  }
  return { dir, bin, dataDir: path.join(dir, 'data'), setModes, starts, options }
}

function seedCodex(s) {
  fs.mkdirSync(path.join(s.dataDir, 'ai-plans', 'codex'), { recursive: true })
  const slots = require('../main/own-ai/plan-profiles').planProfiles(path.join(s.dataDir, 'ai-plans', 'codex'))
  slots.confirm(undefined, 'u@f.example')
  return slots
}

function makeManager(t, s, extra = {}) {
  const notified = []
  const opened = []
  const mgr = createPlanSignInManager({
    dataDir: s.dataDir,
    ...s.options,
    openExternal: (u) => opened.push(u),
    onStateChange: (p, meta) => notified.push([p, meta?.reason]),
    ...extra,
  })
  t.after(() => mgr.dispose())
  return { mgr, notified, opened }
}

function makeBridge(t, s, extra = {}) {
  const puts = []
  const opened = []
  const control = async (method, route, body) => {
    if (route === PLANS_ROUTE) puts.push(JSON.parse(JSON.stringify(body)))
    if (route.endsWith('/legacy-key')) return { status: 200, body: { apiKey: '', baseUrl: '' } }
    if (route === PLANS_ROUTE && body?.suspension) {
      return {
        status: 200,
        body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, ackStatus: 'confirmed', confirmed: true } },
      }
    }
    return { status: 204, body: null }
  }
  const bridge = createOwnAiPlansBridge({
    dataDir: s.dataDir,
    control,
    retryDelayMs: 1,
    openExternal: (u) => opened.push(u),
    signInOptions: s.options,
    ...extra,
  })
  t.after(() => bridge.dispose())
  return { bridge, puts, opened, control }
}

// ---- a. The official program said the sign-in worked, but the status question after it failed ----

for (const [name, provider, modes] of [
  ['ChatGPT', 'chatgpt-plan', { codex: { read: 'crash' } }],
  ['Claude', 'claude-plan', { claude: { status: 'crash' } }],
]) {
  test(`R2-a: ${name} sign-in confirmed, status unknown -> no success or active route`, async (t) => {
    const s = setup(t, modes)
    const { mgr, notified } = makeManager(t, s)
    await mgr.signIn(provider)
    const plan = (await mgr.waitForSignIn(provider))[provider]
    assert.strictEqual(plan.signedIn, false)
    assert.strictEqual(plan.email, undefined)
    assert.strictEqual(plan.authStatus, 'unknown')
    assert.strictEqual(plan.lastError, 'status_check_failed')
    assert.deepStrictEqual(notified, [[provider, 'recheck']])
    assert.strictEqual(mgr.getBackendPayload().plans[provider].state, 'signed_out')
  })
}

test('R2-a: a sign-in that ends on a non-plan account replaces the old one and is handed over', async (t) => {
  const s = setup(t, { claude: { status: 'in' } })
  const { mgr, notified } = makeManager(t, s)
  await mgr.recheck('claude-plan')
  s.setModes({ claude: { status: 'out' } })
  notified.length = 0
  await mgr.signIn('claude-plan')
  const plan = (await mgr.waitForSignIn('claude-plan'))['claude-plan']
  assert.strictEqual(plan.signedIn, false)
  assert.strictEqual(plan.lastError, 'sign_in_failed')
  assert.deepStrictEqual(notified, [['claude-plan', 'recheck']])
})

test('R2-a: cancelling during the status query never activates an unknown account', async (t) => {
  const s = setup(t, { codex: { read: 'hang' } })
  const { mgr, notified } = makeManager(t, s)
  await mgr.signIn('chatgpt-plan')
  await sleep(500)
  await mgr.cancelSignIn('chatgpt-plan')
  assert.deepStrictEqual(notified, [['chatgpt-plan', 'recheck']])
  assert.strictEqual(mgr.getPlansStatus()['chatgpt-plan'].signedIn, false)
})

// ---- b. The program is gone but something it started still holds its output open ----

test('R2-b: a leftover helper does not make a finished program look like it is still running', async (t) => {
  const s = setup(t, { codex: { dieAfterStart: true }, claude: { loginHelper: true, loginCode: 1, versionHelper: true } })
  const { mgr } = makeManager(t, s, { codexTimeoutMs: 6000, claudeTimeoutMs: 6000 })
  await Promise.all(['chatgpt-plan', 'claude-plan'].map(async (p) => {
    const t0 = Date.now()
    await mgr.signIn(p)
    const plan = (await mgr.waitForSignIn(p))[p]
    assert.strictEqual(plan.lastError, 'sign_in_failed', p)
    assert.ok(Date.now() - t0 < 4000, `${p} took ${Date.now() - t0} ms`)
  }))
  assert.strictEqual(mgr.activeProcessCount(), 0)
})

// ---- c + d. What the backend is told when the sign-in state is not known ----

test('R2-c: a first check that cannot tell cannot activate a route', async (t) => {
  const s = setup(t, { codex: { read: 'odd' }, claude: { status: 'crash' } })
  const { mgr, notified } = makeManager(t, s)
  await mgr.recheckAll()
  const { plans } = mgr.getBackendPayload()
  assert.strictEqual(plans['chatgpt-plan'].state, 'signed_out')
  assert.strictEqual(plans['claude-plan'].state, 'signed_out')
  assert.strictEqual(mgr.getPlansStatus()['claude-plan'].signedIn, false, 'the screen never claims a sign-in nobody confirmed')
  // d. The program went from missing to usable: the backend must hear it although the status is unknown.
  assert.deepStrictEqual(notified, [['chatgpt-plan', 'recheck'], ['claude-plan', 'recheck']])
  assert.strictEqual(parseCodexAccountReply({ account: null }).status, 'signed_out')
})

test('R2-d: a program first seen by an abandoned sign-in is still handed over by the next check', async (t) => {
  const s = setup(t, { claude: { status: 'out', loginCode: 1 } })
  const { mgr, notified } = makeManager(t, s)
  await mgr.signIn('claude-plan')
  await mgr.waitForSignIn('claude-plan')
  assert.deepStrictEqual(notified, [])
  await mgr.recheck('claude-plan')
  assert.deepStrictEqual(notified, [['claude-plan', 'recheck']])
})

// ---- e. Cancel while the screen's own first check is still running ----

test('R2-e: cancel during the first check means the browser never opens', async (t) => {
  const s = setup(t, { codex: { versionDelay: 300 } })
  const { bridge, opened } = makeBridge(t, s)
  const looking = bridge.status()
  await sleep(50)
  const signingIn = bridge.planSignIn('chatgpt-plan')
  await sleep(20)
  await bridge.planCancelSignIn('chatgpt-plan')
  await Promise.all([looking, signingIn])
  await bridge.waitForSignIn('chatgpt-plan')
  await sleep(300)
  assert.deepStrictEqual(opened, [])
})

// ---- f. A slow program must not hold up the screen or the key accounts ----

test('R2-f: status returns early with checking:true, and saving a key does not wait for the programs', async (t) => {
  const s = setup(t, { codex: { versionDelay: 1500, read: 'in' }, claude: { status: 'out' } })
  seedCodex(s)
  const { bridge, puts, control } = makeBridge(t, s, { statusWaitMs: 200 })
  const accounts = createOwnAiAccounts({
    dir: path.join(s.dir, 'credentials'),
    secretStore: {
      isEncryptionAvailable: () => true,
      encryptString: (x) => Buffer.from(x),
      decryptString: (b) => b.toString('utf8'),
    },
    control,
    retryDelayMs: 1,
    plans: bridge,
  })
  const t0 = Date.now()
  const [first, saved] = await Promise.all([accounts.status(), accounts.save('deepseek', { apiKey: 'sk-test-1' })])
  assert.ok(Date.now() - t0 < 1200, `took ${Date.now() - t0} ms`)
  assert.strictEqual(saved.accounts.deepseek.saved, true)
  assert.strictEqual(first.plans['chatgpt-plan'].checking, true)
  assert.strictEqual(first.delivered, true, 'still checking is not a failed hand-over')
  assert.deepStrictEqual(puts, [], 'nothing half-known is handed over')

  await sleep(2500)
  assert.strictEqual(puts.length, 1, 'handed over once the check is done, without anyone asking')
  assert.strictEqual(puts[0].plans['chatgpt-plan'].state, 'ok')
  const later = await accounts.status()
  assert.strictEqual(later.plans['chatgpt-plan'].checking, undefined)
  assert.strictEqual(later.plans['chatgpt-plan'].signedIn, true)
})

// ---- g. People who never used a plan ----

test('R2-g: app start runs only the programs this user signed in to', async (t) => {
  const s = setup(t, { codex: { read: 'in' }, claude: { status: 'out' } })
  const first = makeBridge(t, s)
  assert.strictEqual(await first.bridge.backendReady(), true)
  assert.deepStrictEqual(s.starts(), [], 'no plan was ever used: nothing is started')
  assert.strictEqual(fs.existsSync(path.join(s.dataDir, 'ai-plans')), false)

  await first.bridge.planSignIn('chatgpt-plan')
  await first.bridge.waitForSignIn('chatgpt-plan')
  await first.bridge.dispose()

  const before = s.starts().length
  const second = makeBridge(t, s)
  await second.bridge.backendReady()
  const started = s.starts().slice(before)
  assert.ok(started.length > 0 && started.every((l) => l.startsWith('codex ')), started.join(' | '))
  assert.strictEqual(second.puts.length, 1)
  assert.strictEqual(second.puts[0].plans['chatgpt-plan'].state, 'ok')

  await second.bridge.planSignOut('chatgpt-plan')
  await second.bridge.dispose()
  const afterSignOut = s.starts().length
  const third = makeBridge(t, s)
  await third.bridge.backendReady()
  assert.strictEqual(s.starts().length, afterSignOut, 'signed out: nothing is started again')
})

// ---- l. Signing in to one plan must not stop the other one's running answer ----

test('R2-l: only a new sign-in is marked for restart, and the mark survives a failed hand-over', async (t) => {
  const s = setup(t, { codex: { read: 'in' }, claude: { status: 'in' } })
  const puts = []
  let up = true
  const { bridge } = makeBridge(t, s, {
    control: async (method, route, body) => {
      if (!up) return null
      puts.push(JSON.parse(JSON.stringify(body)))
      return { status: 204, body: null }
    },
  })
  await bridge.status()
  assert.strictEqual(puts.at(-1).restart, undefined)
  up = false
  await bridge.planSignIn('claude-plan')
  await bridge.waitForSignIn('claude-plan')
  up = true
  assert.strictEqual((await bridge.status()).delivered, true)
  assert.deepStrictEqual(puts.at(-1).restart, ['claude-plan'])
  await bridge.backendReady()
  assert.strictEqual(puts.at(-1).restart, undefined)
})

// ---- h + j. Nothing starts after the app is closing; no kill by a number that may be someone else's ----

test('R2-h: closing the app while the private folder is being prepared starts nothing', async (t) => {
  const s = setup(t, { claude: { status: 'out' } })
  let mgr
  const spawned = []
  const { spawn } = require('node:child_process')
  mgr = createPlanSignInManager({
    dataDir: s.dataDir,
    ...s.options,
    openExternal: () => {},
    probeProgram: async (p) => ({
      program: 'ok', version: '9.9.9', minVersion: '1.0.0', command: [path.join(s.bin, p === 'claude-plan' ? 'claude' : 'codex')],
    }),
    spawnImpl: (...a) => { spawned.push(a[1]); return spawn(...a) },
  })
  t.after(() => mgr.dispose())
  const running = Promise.allSettled([mgr.recheck('claude-plan'), mgr.recheck('chatgpt-plan')])
  // The programs are already known, so both checks are now inside the asynchronous folder check.
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
  await mgr.dispose()
  await running
  assert.deepStrictEqual(spawned, [])
})

test('R2-j: Windows does not taskkill a number whose program has already ended', async () => {
  const calls = []
  const spawnImpl = (...a) => {
    calls.push(a[1])
    const killer = new EventEmitter()
    setImmediate(() => killer.emit('close', 0))
    return killer
  }
  await terminateProcessTree({ child: { pid: 4242, exitCode: 0, signalCode: null }, pid: 4242 }, 'win32', { spawnImpl })
  assert.deepStrictEqual(calls, [])
  await terminateProcessTree({ child: { pid: 4242, exitCode: null, signalCode: null }, pid: 4242 }, 'win32', { spawnImpl })
  assert.strictEqual(calls.length, 1)
})

// ---- Version probe timeout on known-ok plan preserves history and withdraws the previous route ----

test('version probe timeout on known-ok plan keeps state, sets status_check_failed/unknown, withdraws without rechecked, and clears on recovery', async (t) => {
  const s = setup(t, { codex: { read: 'in' }, claude: { status: 'out' } })
  const slots = seedCodex(s)
  const other = slots.candidate()
  fs.mkdirSync(other.home)
  slots.confirm(other.id, 'u@f.example')
  const { bridge, puts } = makeBridge(t, s, {
    signInOptions: {
      ...s.options,
      probeOptions: { ...s.options.probeOptions, probeTimeoutMs: 1200 },
    },
  })

  // 1. First check succeeds -> known ok + signedIn + email, delivered to backend
  const initial = await bridge.status()
  assert.strictEqual(initial.plans['chatgpt-plan'].program, 'ok')
  assert.strictEqual(initial.plans['chatgpt-plan'].version, '0.177.4')
  assert.strictEqual(initial.plans['chatgpt-plan'].signedIn, true)
  assert.strictEqual(initial.plans['chatgpt-plan'].email, 'u@f.example')
  assert.strictEqual(initial.plans['chatgpt-plan'].lastError, undefined)
  assert.strictEqual(puts.length, 1)
  assert.strictEqual(puts[0].plans['chatgpt-plan'].state, 'ok')

  // 2. Fake program hangs on --version -> same executable timed out -> keep history, withdraw route, no rechecked
  s.setModes({ codex: { read: 'in', versionHang: true }, claude: { status: 'out' } })
  const duringHang = await bridge.planRecheck('chatgpt-plan')
  const gpt = duringHang.plans['chatgpt-plan']
  assert.strictEqual(gpt.program, 'ok', 'known-ok plan must stay ok on --version timeout')
  assert.strictEqual(gpt.version, '0.177.4', 'known version must be preserved')
  assert.strictEqual(gpt.signedIn, true, 'signedIn must be preserved')
  assert.strictEqual(gpt.email, 'u@f.example', 'email must be preserved')
  assert.strictEqual(gpt.lastError, 'status_check_failed', 'must report status_check_failed')
  assert.strictEqual(gpt.authStatus, 'unknown', 'must mark authStatus unknown')
  assert.strictEqual(puts.length, 2)
  assert.strictEqual(puts[1].plans['chatgpt-plan'].state, 'signed_out')
  assert.strictEqual(puts[1].otherProfiles['chatgpt-plan'][0].home, other.home)
  assert.deepStrictEqual(puts[1].otherProfiles, puts[0].otherProfiles)
  assert.strictEqual(puts[1].rechecked, undefined, 'timeout must NOT count as rechecked')

  // 3. Third recheck after program answers again -> clears lastError & unknown and delivers rechecked
  s.setModes({ codex: { read: 'in' }, claude: { status: 'out' } })
  const recovered = await bridge.planRecheck('chatgpt-plan')
  assert.strictEqual(recovered.plans['chatgpt-plan'].program, 'ok')
  assert.strictEqual(recovered.plans['chatgpt-plan'].signedIn, true)
  assert.strictEqual(recovered.plans['chatgpt-plan'].lastError, undefined, 'recovery recheck must clear lastError')
  assert.strictEqual(recovered.plans['chatgpt-plan'].authStatus, undefined, 'recovery recheck must clear unknown authStatus')
  assert.strictEqual(puts.length, 3, 'recovery recheck must deliver PUT with rechecked')
  assert.deepStrictEqual(puts[2].rechecked, ['chatgpt-plan'])
  assert.strictEqual(puts[2].restart, undefined)
  assert.strictEqual(puts[2].plans['chatgpt-plan'].state, 'ok')
  assert.strictEqual(puts[2].plans['chatgpt-plan'].loginGeneration, 1)
})

test('version probe timeout without an earlier ok still reports broken and delivers broken to backend', async (t) => {
  const s = setup(t, { codex: { versionHang: true }, claude: { status: 'out' } })
  const { bridge, puts } = makeBridge(t, s, {
    signInOptions: {
      ...s.options,
      probeOptions: { ...s.options.probeOptions, probeTimeoutMs: 1200 },
    },
  })

  const snap = await bridge.status()
  assert.strictEqual(snap.plans['chatgpt-plan'].program, 'broken')
  assert.strictEqual(snap.plans['chatgpt-plan'].signedIn, false)
  assert.strictEqual(puts.length, 1)
  assert.strictEqual(puts[0].plans['chatgpt-plan'].state, 'broken')
})

test('non-zero exit on --version after earlier ok still reports broken and delivers broken to backend', async (t) => {
  const s = setup(t, { codex: { read: 'in' }, claude: { status: 'out' } })
  seedCodex(s)
  const { bridge, puts } = makeBridge(t, s, {
    signInOptions: {
      ...s.options,
      probeOptions: { ...s.options.probeOptions, probeTimeoutMs: 1200 },
    },
  })

  const initial = await bridge.status()
  assert.strictEqual(initial.plans['chatgpt-plan'].program, 'ok')
  assert.strictEqual(initial.plans['chatgpt-plan'].signedIn, true)
  assert.strictEqual(puts.length, 1)

  s.setModes({ codex: { read: 'in', versionExitCode: 2 }, claude: { status: 'out' } })
  const afterCrash = await bridge.planRecheck('chatgpt-plan')
  assert.strictEqual(afterCrash.plans['chatgpt-plan'].program, 'broken')
  assert.strictEqual(afterCrash.plans['chatgpt-plan'].signedIn, false)
  assert.strictEqual(puts.length, 2)
  assert.strictEqual(puts[1].plans['chatgpt-plan'].state, 'broken')
})
