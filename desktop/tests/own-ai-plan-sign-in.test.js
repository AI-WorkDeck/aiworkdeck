// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later
// Sign-in, cancel, timeout, logout, status and teardown tests for ChatGPT / Claude plans (dev-board#2863).
// Uses only fake local scripts in isolated temp directories; never runs real codex/claude or reads ~/.codex/~/.claude.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const {
  isAllowedCodexAuthUrl,
  parseCodexRateLimits,
  createPlanSignInManager,
} = require('../main/own-ai/plan-sign-in')
const { brand } = require('../main/brand')

const { SCRATCH_ROOT, writeFakeProgram, removeDir } = require('./_lib/fake-program')

function makeTempDir(t, prefix = 'plan-signin-') {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, prefix))
  t.after(() => removeDir(dir))
  return dir
}

/** Fake `codex` binary supporting `--version` and JSON-RPC `app-server` (`initialize`, `account/*`). */
function makeFakeCodexScript() {
  return `
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
const args = process.argv.slice(2);
if (args.includes('--version')) {
  process.stdout.write('codex-cli 0.177.4\\n');
  process.exit(0);
}
if (args.includes('--fake-route')) {
  process.stdout.write(fs.realpathSync(process.env.CODEX_HOME));
  process.exit(0);
}
if (!args.includes('app-server')) {
  process.exit(2);
}
const home = process.env.CODEX_HOME || '';
const stateFile = path.join(home, 'fake-codex-state.json');
const logFile = path.join(home, 'fake-codex-events.log');
const pidFile = path.join(home, 'fake-codex.pid');
fs.mkdirSync(home, { recursive: true });
fs.writeFileSync(pidFile, String(process.pid));
function record(entry) {
  fs.appendFileSync(logFile, JSON.stringify(entry) + '\\n');
}
function readState() {
  try { return JSON.parse(fs.readFileSync(stateFile, 'utf8')); } catch { return { signedIn: false }; }
}
function writeState(s) {
  fs.writeFileSync(stateFile, JSON.stringify(s));
}
record({
  event: 'start',
  hasOpenAiKey: Boolean(process.env.OPENAI_API_KEY),
  hasCodexApiKey: Boolean(process.env.CODEX_API_KEY),
  codexHome: home,
});
const rl = readline.createInterface({ input: process.stdin });
function send(obj) {
  process.stdout.write(JSON.stringify(obj) + '\\n');
}
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') {
    record({ event: 'initialize', clientInfo: msg.params && msg.params.clientInfo });
    send({ id: msg.id, result: { serverInfo: { name: 'fake-codex' } } });
    return;
  }
  if (msg.method === 'initialized') {
    record({ event: 'initialized' });
    return;
  }
  if (msg.method === 'account/read') {
    const st = readState();
    send({
      id: msg.id,
      result: {
        account: st.signedIn ? { type: 'chatgpt', email: st.email ?? 'lawyer@firm.example', planType: st.planType || 'pro' } : null,
      },
    });
    return;
  }
  if (msg.method === 'account/rateLimits/read') {
    const st = readState();
    record({ event: 'rateLimits/read' });
    if (st.usageMode === 'hang') return;
    send({ id: msg.id, result: { rateLimits: st.rateLimits || null } });
    return;
  }
  if (msg.method === 'account/logout') {
    writeState({ signedIn: false });
    record({ event: 'logout' });
    send({ id: msg.id, result: {} });
    return;
  }
  if (msg.method === 'account/login/start') {
    const st = readState();
    const mode = st.loginMode || 'succeed';
    const loginId = 'login-test-1';
    const authUrl = st.authUrl || 'https://auth.openai.com/oauth/authorize?state=abc';
    record({ event: 'login/start', params: msg.params, mode });
    send({ id: msg.id, result: { loginId, authUrl } });
    if (mode === 'succeed') {
      setTimeout(() => {
        writeState({ signedIn: true, email: path.basename(home) === 'codex' ? 'lawyer@firm.example' : (fs.existsSync(path.join(home, 'replacement')) ? 'new@example.test' : 'second@firm.example'), planType: 'pro' });
        send({ method: 'account/login/completed', params: { loginId, success: true } });
      }, 40);
    } else if (mode === 'fail') {
      setTimeout(() => {
        send({ method: 'account/login/completed', params: { loginId, success: false, error: 'denied' } });
      }, 40);
    }
    // mode === 'hang': wait until cancel or kill
    return;
  }
  if (msg.method === 'account/login/cancel') {
    record({ event: 'login/cancel', params: msg.params });
    send({ id: msg.id, result: { canceled: true } });
    // Real Codex sends a trailing success:false notification after cancel.
    send({ method: 'account/login/completed', params: { loginId: msg.params && msg.params.loginId, success: false } });
    return;
  }
  if (typeof msg.id === 'number') {
    send({ id: msg.id, error: { code: -32601, message: 'unknown method' } });
  }
});
`
}

/** Fake `claude` binary supporting `--version`, `auth status --json`, `auth login --claudeai`, `auth logout`. */
function makeFakeClaudeScript() {
  return `
const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');
const args = process.argv.slice(2);
if (args.includes('--version')) {
  process.stdout.write('2.1.355 (Claude Code)\\n');
  process.exit(0);
}
if (args.includes('--fake-route')) {
  process.stdout.write(fs.realpathSync(process.env.CLAUDE_CONFIG_DIR));
  process.exit(0);
}
const home = process.env.CLAUDE_CONFIG_DIR || '';
const stateFile = path.join(home, 'fake-claude-state.json');
const logFile = path.join(home, 'fake-claude-events.log');
const pidFile = path.join(home, 'fake-claude.pid');
const childPidFile = path.join(home, 'fake-claude-grandchild.pid');
fs.mkdirSync(home, { recursive: true });
function record(entry) {
  fs.appendFileSync(logFile, JSON.stringify(entry) + '\\n');
}
function readState() {
  try { return JSON.parse(fs.readFileSync(stateFile, 'utf8')); } catch { return { signedIn: false }; }
}
function writeState(s) {
  fs.writeFileSync(stateFile, JSON.stringify(s));
}
if (args[0] === 'auth' && args[1] === 'status') {
  const st = readState();
  if (st.signedIn) {
    process.stdout.write(JSON.stringify({
      loggedIn: true,
      email: st.email ?? 'counsel@firm.example',
      subscriptionType: st.planName || 'max',
    }) + '\\n');
    process.exit(0);
  }
  process.stdout.write(JSON.stringify({ loggedIn: false }) + '\\n');
  process.exit(1);
}
if (args[0] === 'auth' && args[1] === 'logout') {
  writeState({ signedIn: false });
  record({ event: 'logout' });
  process.exit(0);
}
if (args[0] === 'auth' && args[1] === 'login') {
  fs.writeFileSync(pidFile, String(process.pid));
  let stdinClosedImmediately = false;
  process.stdin.resume();
  process.stdin.on('end', () => { stdinClosedImmediately = true; });
  const st = readState();
  const mode = st.loginMode || 'succeed';
  record({
    event: 'login',
    args,
    hasAnthropicKey: Boolean(process.env.ANTHROPIC_API_KEY),
    hasClaudeCodeVar: Boolean(process.env.CLAUDE_CODE_USE_BEDROCK),
    configDir: home,
  });
  if (mode === 'hang') {
    const grandchild = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { stdio: 'ignore' });
    fs.writeFileSync(childPidFile, String(grandchild.pid));
    setInterval(() => {}, 1000);
  } else if (mode === 'fail') {
    setTimeout(() => process.exit(1), 40);
  } else {
    setTimeout(() => {
      if (stdinClosedImmediately) {
        record({ event: 'stdin-closed-early' });
        process.exit(3);
      }
      writeState({ signedIn: true, email: path.basename(home) === 'claude' ? 'counsel@firm.example' : (fs.existsSync(path.join(home, 'replacement')) ? 'new@example.test' : 'second@firm.example'), planName: 'max' });
      process.exit(0);
    }, 50);
  }
}
`
}

function createHarness(t, opts = {}) {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'fake bin 目录')
  const dataDir = path.join(root, 'awd-data')
  const emptyHome = path.join(root, 'empty-home')
  fs.mkdirSync(emptyHome, { recursive: true })
  writeFakeProgram(path.join(binDir, 'codex'), makeFakeCodexScript())
  writeFakeProgram(path.join(binDir, 'claude'), makeFakeClaudeScript())

  const openedUrls = []
  const stateChanges = []
  const manager = createPlanSignInManager({
    dataDir,
    probeOptions: {
      homePath: emptyHome,
      pathEnv: binDir,
      systemDirs: [],
      codexAppDirs: [],
    },
    env: {
      PATH: binDir,
      OPENAI_API_KEY: 'sk-leak-openai',
      CODEX_API_KEY: 'sk-leak-codex',
      ANTHROPIC_API_KEY: 'sk-ant-leak',
      CLAUDE_CODE_USE_BEDROCK: '1',
    },
    openExternal: (url) => { openedUrls.push(url) },
    onStateChange: (provider, meta) => {
      stateChanges.push(provider)
      if (meta?.reason === 'suspend' && meta.ticket) return { ...meta.ticket, ackStatus: 'confirmed', confirmed: true }
      return true
    },
    ...opts,
  })
  t.after(() => manager.dispose())
  return { root, binDir, dataDir, manager, openedUrls, stateChanges }
}

function waitForFile(filePath, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs
  return new Promise((resolve, reject) => {
    const check = () => {
      if (fs.existsSync(filePath)) return resolve(fs.readFileSync(filePath, 'utf8'))
      if (Date.now() > deadline) return reject(new Error(`timed out waiting for ${filePath}`))
      setTimeout(check, 20)
    }
    check()
  })
}

function isPidAlive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch (err) {
    return err.code === 'EPERM'
  }
}

test('isAllowedCodexAuthUrl accepts only HTTPS auth.openai.com without credentials', () => {
  assert.strictEqual(isAllowedCodexAuthUrl('https://auth.openai.com/oauth/authorize?client_id=1'), true)
  assert.strictEqual(isAllowedCodexAuthUrl('http://auth.openai.com/oauth/authorize'), false)
  assert.strictEqual(isAllowedCodexAuthUrl('https://auth.openai.com.evil.example/oauth'), false)
  assert.strictEqual(isAllowedCodexAuthUrl('https://evil.example/?next=https://auth.openai.com'), false)
  assert.strictEqual(isAllowedCodexAuthUrl('https://user@auth.openai.com/oauth'), false)
  assert.strictEqual(isAllowedCodexAuthUrl('javascript:alert(1)'), false)
  assert.strictEqual(isAllowedCodexAuthUrl(''), false)
})

test('Codex sign-in succeeds, opens auth.openai.com, keeps email out of backend payload, and signs out', async (t) => {
  const { dataDir, manager, openedUrls, stateChanges } = createHarness(t)
  const initial = await manager.recheckAll()
  assert.strictEqual(initial['chatgpt-plan'].program, 'ok')
  assert.strictEqual(initial['chatgpt-plan'].signedIn, false)
  assert.strictEqual(initial['claude-plan'].program, 'ok')
  assert.strictEqual(initial['claude-plan'].signedIn, false)

  // signIn returns immediately with signingIn: true
  const immediate = await manager.signIn('chatgpt-plan')
  assert.strictEqual(immediate['chatgpt-plan'].signingIn, true)

  // Duplicate click while signing in returns busy
  await assert.rejects(manager.signIn('chatgpt-plan'), { code: 'busy' })
  await assert.rejects(manager.signOut('chatgpt-plan'), { code: 'busy' })

  const after = await manager.waitForSignIn('chatgpt-plan')
  assert.strictEqual(after['chatgpt-plan'].signingIn, false)
  assert.strictEqual(after['chatgpt-plan'].signedIn, true)
  assert.strictEqual(after['chatgpt-plan'].email, 'lawyer@firm.example')
  assert.strictEqual(after['chatgpt-plan'].planName, 'pro')
  assert.deepStrictEqual(openedUrls, ['https://auth.openai.com/oauth/authorize?state=abc'])
  assert.ok(stateChanges.includes('chatgpt-plan'))

  // Backend payload must NEVER contain email or planName
  const payload = manager.getBackendPayload()
  assert.strictEqual(payload.plans['chatgpt-plan'].state, 'ok')
  assert.strictEqual(payload.plans['chatgpt-plan'].version, '0.177.4')
  assert.strictEqual(payload.plans['chatgpt-plan'].home, path.join(dataDir, 'ai-plans', 'codex'))
  assert.ok(!JSON.stringify(payload).includes('lawyer@firm.example'))
  assert.ok(!JSON.stringify(payload).includes('"email"'))

  // Verify inherited OPENAI_API_KEY and CODEX_API_KEY were stripped
  const events = fs.readFileSync(path.join(dataDir, 'ai-plans', 'codex', 'fake-codex-events.log'), 'utf8')
    .trim().split('\n').map((l) => JSON.parse(l))
  const startEv = events.find((e) => e.event === 'start')
  assert.strictEqual(startEv.hasOpenAiKey, false)
  assert.strictEqual(startEv.hasCodexApiKey, false)
  assert.strictEqual(startEv.codexHome, path.join(dataDir, 'ai-plans', 'codex'))
  const initEv = events.find((e) => e.event === 'initialize')
  assert.strictEqual(initEv.clientInfo.name, brand.name.ascii.toLowerCase())

  // Sign out clears state and notifies backend
  const out = await manager.signOut('chatgpt-plan')
  assert.strictEqual(out['chatgpt-plan'].signedIn, false)
  assert.strictEqual(out['chatgpt-plan'].email, undefined)
  assert.strictEqual(manager.getBackendPayload().plans['chatgpt-plan'].state, 'signed_out')
  assert.strictEqual(manager.activeProcessCount(), 0)
})

test('parseCodexRateLimits keeps windows that carry a number and drops the rest', () => {
  assert.deepStrictEqual(parseCodexRateLimits({
    rateLimits: {
      planType: 'pro',
      primary: { usedPercent: 42.5, windowDurationMins: 300, resetsAt: 1798700000 },
      secondary: { usedPercent: 130, windowDurationMins: 10080, resetsAt: null },
    },
  }), [
    { usedPercent: 42.5, minutes: 300, resetsAt: 1798700000000 },
    { usedPercent: 100, minutes: 10080, resetsAt: null },
  ])
  assert.deepStrictEqual(parseCodexRateLimits({ rateLimits: { primary: { usedPercent: '42' }, secondary: { usedPercent: 0 } } }),
    [{ usedPercent: 0, minutes: null, resetsAt: null }])
  for (const bad of [null, {}, { rateLimits: null }, { rateLimits: {} }, { rateLimits: { primary: {} } }]) {
    assert.strictEqual(parseCodexRateLimits(bad), null)
  }
})

test('plan use is asked only while signed in, never changes the sign-in, and is never sent to the backend', async (t) => {
  const { dataDir, manager, stateChanges } = createHarness(t)
  const home = path.join(dataDir, 'ai-plans', 'codex')
  const stateFile = path.join(home, 'fake-codex-state.json')
  const asked = () => fs.readFileSync(path.join(home, 'fake-codex-events.log'), 'utf8').split('rateLimits/read').length - 1
  await manager.recheckAll()
  assert.deepStrictEqual(await manager.usage(), {})
  assert.strictEqual(asked(), 0)

  await manager.signIn('chatgpt-plan')
  await manager.waitForSignIn('chatgpt-plan')
  const rateLimits = { primary: { usedPercent: 81, windowDurationMins: 300, resetsAt: 1798700000 } }
  fs.writeFileSync(stateFile, JSON.stringify({ signedIn: true, rateLimits }))
  await manager.recheck('chatgpt-plan')
  const before = JSON.stringify(manager.getPlansStatus())
  const changes = stateChanges.length
  const [first, second] = await Promise.all([manager.usage(), manager.usage()])
  assert.deepStrictEqual(first, { 'chatgpt-plan': [{ usedPercent: 81, minutes: 300, resetsAt: 1798700000000 }] })
  assert.deepStrictEqual(second, first)
  assert.strictEqual(asked(), 1, 'two readers share one question')

  // The program answers without any figures: nothing to show, still signed in.
  fs.writeFileSync(stateFile, JSON.stringify({ signedIn: true }))
  assert.deepStrictEqual(await manager.usage(), {})
  assert.strictEqual(JSON.stringify(manager.getPlansStatus()), before)
  assert.strictEqual(stateChanges.length, changes)
  assert.ok(!JSON.stringify(manager.getBackendPayload()).includes('usedPercent'))
  assert.strictEqual(manager.activeProcessCount(), 0)
})

test('signing out while plan use is being asked stops the question first and is not refused as busy', async (t) => {
  const { dataDir, manager } = createHarness(t)
  const home = path.join(dataDir, 'ai-plans', 'codex')
  fs.mkdirSync(home, { recursive: true })
  await manager.signIn('chatgpt-plan')
  await manager.waitForSignIn('chatgpt-plan')
  fs.writeFileSync(path.join(home, 'fake-codex-state.json'), JSON.stringify({ signedIn: true, usageMode: 'hang' }))
  await manager.recheck('chatgpt-plan')
  const reading = manager.usage()
  const log = path.join(home, 'fake-codex-events.log')
  for (let i = 0; i < 150 && !fs.readFileSync(log, 'utf8').includes('rateLimits/read'); i++) await new Promise((r) => setTimeout(r, 20))
  const pid = Number(fs.readFileSync(path.join(home, 'fake-codex.pid'), 'utf8'))
  const out = await manager.signOut('chatgpt-plan')
  assert.deepStrictEqual(await reading, {})
  assert.strictEqual(isPidAlive(pid), false)
  assert.strictEqual(out['chatgpt-plan'].signedIn, false)
  const events = fs.readFileSync(log, 'utf8').trim().split('\n').map((l) => JSON.parse(l).event)
  assert.ok(events.lastIndexOf('logout') > events.indexOf('rateLimits/read'))
  assert.deepStrictEqual(await manager.usage(), {})
})

test('Codex cancel sends account/login/cancel and ignores trailing success:false', async (t) => {
  const loginReady = Promise.withResolvers()
  const { dataDir, manager } = createHarness(t, {
    openExternal: () => { loginReady.resolve() },
  })
  const codexHome = path.join(dataDir, 'ai-plans', 'codex')
  fs.mkdirSync(codexHome, { recursive: true })
  fs.writeFileSync(path.join(codexHome, 'fake-codex-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))

  await manager.signIn('chatgpt-plan')
  // Wait until parent has received account/login/start reply, stored loginId, and invoked openExternal
  // (waiting only for the child log file races with stdout delivery on slower Windows runners).
  let timer
  try {
    await Promise.race([
      loginReady.promise,
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error('timed out waiting for openExternal (loginId ready)')), 10_000)
      }),
    ])
  } finally {
    clearTimeout(timer)
  }

  const afterCancel = await manager.cancelSignIn('chatgpt-plan')
  assert.strictEqual(afterCancel['chatgpt-plan'].signingIn, false)
  assert.strictEqual(afterCancel['chatgpt-plan'].signedIn, false)
  assert.strictEqual(afterCancel['chatgpt-plan'].lastError, undefined)
  assert.strictEqual(manager.activeProcessCount(), 0)

  const logTxt = fs.readFileSync(path.join(codexHome, 'fake-codex-events.log'), 'utf8')
  assert.ok(logTxt.includes('login/cancel'), 'should send account/login/cancel')
})

test('Codex refuses to open non-auth.openai.com URLs and times out cleanly', async (t) => {
  // 1. Disallowed host
  const { dataDir, manager, openedUrls } = createHarness(t)
  const codexHome = path.join(dataDir, 'ai-plans', 'codex')
  fs.mkdirSync(codexHome, { recursive: true })
  fs.writeFileSync(
    path.join(codexHome, 'fake-codex-state.json'),
    JSON.stringify({ signedIn: false, authUrl: 'https://phishing.example/auth.openai.com' })
  )
  await manager.signIn('chatgpt-plan')
  const failed = await manager.waitForSignIn('chatgpt-plan')
  assert.deepStrictEqual(openedUrls, [])
  assert.strictEqual(failed['chatgpt-plan'].signedIn, false)
  assert.strictEqual(failed['chatgpt-plan'].lastError, 'sign_in_failed')

  // 2. Timeout
  const h2 = createHarness(t, { codexTimeoutMs: 180 })
  const codexHome2 = path.join(h2.dataDir, 'ai-plans', 'codex')
  fs.mkdirSync(codexHome2, { recursive: true })
  fs.writeFileSync(path.join(codexHome2, 'fake-codex-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))
  await h2.manager.signIn('chatgpt-plan')
  const timedOut = await h2.manager.waitForSignIn('chatgpt-plan')
  assert.strictEqual(timedOut['chatgpt-plan'].signingIn, false)
  assert.strictEqual(timedOut['chatgpt-plan'].lastError, 'sign_in_timeout')
  assert.strictEqual(h2.manager.activeProcessCount(), 0)
})

test('Claude sign-in keeps stdin open, handles status exit code 1, cancels, times out, and signs out', async (t) => {
  const { dataDir, manager } = createHarness(t)
  // Logged-out status exits 1 -> signedIn: false, NOT broken
  const initial = await manager.recheck('claude-plan')
  assert.strictEqual(initial['claude-plan'].program, 'ok')
  assert.strictEqual(initial['claude-plan'].signedIn, false)

  // Sign in succeeds (fake claude fails with exit 3 if stdin closes early)
  await manager.signIn('claude-plan')
  const after = await manager.waitForSignIn('claude-plan')
  assert.strictEqual(after['claude-plan'].signedIn, true)
  assert.strictEqual(after['claude-plan'].email, 'counsel@firm.example')
  assert.strictEqual(after['claude-plan'].planName, 'max')
  assert.ok(!JSON.stringify(manager.getBackendPayload()).includes('counsel@firm.example'))

  const claudeLog = fs.readFileSync(path.join(dataDir, 'ai-plans', 'claude', 'fake-claude-events.log'), 'utf8')
    .trim().split('\n').map((l) => JSON.parse(l))
  const loginEv = claudeLog.find((e) => e.event === 'login')
  assert.deepStrictEqual(loginEv.args, ['auth', 'login', '--claudeai'])
  assert.strictEqual(loginEv.hasAnthropicKey, false)
  assert.strictEqual(loginEv.hasClaudeCodeVar, false)

  // Sign out
  const out = await manager.signOut('claude-plan')
  assert.strictEqual(out['claude-plan'].signedIn, false)
  assert.strictEqual(out['claude-plan'].email, undefined)

  // Cancel hanging Claude login
  const claudeHome = path.join(dataDir, 'ai-plans', 'claude')
  fs.rmSync(path.join(claudeHome, 'fake-claude.pid'), { force: true })
  fs.writeFileSync(path.join(claudeHome, 'fake-claude-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))
  await manager.signIn('claude-plan')
  const claudePid = Number(await waitForFile(path.join(claudeHome, 'fake-claude.pid')))
  assert.ok(isPidAlive(claudePid))
  const afterCancel = await manager.cancelSignIn('claude-plan')
  assert.strictEqual(afterCancel['claude-plan'].signingIn, false)
  assert.strictEqual(afterCancel['claude-plan'].signedIn, false)
  assert.strictEqual(afterCancel['claude-plan'].lastError, undefined)
  assert.strictEqual(manager.activeProcessCount(), 0)
  await new Promise((r) => setTimeout(r, 100))
  assert.strictEqual(isPidAlive(claudePid), false)

  // Timeout
  const h2 = createHarness(t, { claudeTimeoutMs: 180 })
  const claudeHome2 = path.join(h2.dataDir, 'ai-plans', 'claude')
  fs.mkdirSync(claudeHome2, { recursive: true })
  fs.writeFileSync(path.join(claudeHome2, 'fake-claude-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))
  await h2.manager.signIn('claude-plan')
  const timedOut = await h2.manager.waitForSignIn('claude-plan')
  assert.strictEqual(timedOut['claude-plan'].lastError, 'sign_in_timeout')
  assert.strictEqual(h2.manager.activeProcessCount(), 0)
})

test('never reads auth.json or .credentials.json: relies strictly on official CLI status queries', async (t) => {
  const { dataDir, manager } = createHarness(t)
  const codexHome = path.join(dataDir, 'ai-plans', 'codex')
  const claudeHome = path.join(dataDir, 'ai-plans', 'claude')
  fs.mkdirSync(codexHome, { recursive: true })
  fs.mkdirSync(claudeHome, { recursive: true })
  // Plant decoy credential files that Orca would have read, while official CLI queries report signed-out.
  fs.writeFileSync(path.join(codexHome, 'auth.json'), JSON.stringify({
    tokens: { access_token: 'decoy-codex-token' },
    email: 'decoy@example.com',
  }))
  fs.writeFileSync(path.join(claudeHome, '.credentials.json'), JSON.stringify({
    claudeAiOauth: { accessToken: 'decoy-claude-token' },
  }))

  const status = await manager.recheckAll()
  assert.strictEqual(status['chatgpt-plan'].signedIn, false)
  assert.strictEqual(status['claude-plan'].signedIn, false)
  assert.ok(!JSON.stringify(status).includes('decoy'))
})

test('dispose() terminates all running login processes and process groups on app quit', async (t) => {
  const { dataDir, manager } = createHarness(t)
  const codexHome = path.join(dataDir, 'ai-plans', 'codex')
  const claudeHome = path.join(dataDir, 'ai-plans', 'claude')
  fs.mkdirSync(codexHome, { recursive: true })
  fs.mkdirSync(claudeHome, { recursive: true })
  fs.writeFileSync(path.join(codexHome, 'fake-codex-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))
  fs.writeFileSync(path.join(claudeHome, 'fake-claude-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))

  await manager.signIn('chatgpt-plan')
  await manager.signIn('claude-plan')

  const codexPid = Number(await waitForFile(path.join(codexHome, 'fake-codex.pid')))
  const claudePid = Number(await waitForFile(path.join(claudeHome, 'fake-claude.pid')))
  const grandchildPid = Number(await waitForFile(path.join(claudeHome, 'fake-claude-grandchild.pid')))
  assert.ok(isPidAlive(codexPid), 'fake codex should be running')
  assert.ok(isPidAlive(claudePid), 'fake claude should be running')
  assert.ok(isPidAlive(grandchildPid), 'fake claude grandchild should be running')

  await manager.dispose()
  await new Promise((r) => setTimeout(r, 150))

  assert.strictEqual(manager.activeProcessCount(), 0)
  assert.strictEqual(isPidAlive(codexPid), false, 'fake codex must be stopped on quit')
  assert.strictEqual(isPidAlive(claudePid), false, 'fake claude must be stopped on quit')
  assert.strictEqual(isPidAlive(grandchildPid), false, 'fake claude process group must be stopped on quit')
})

for (const provider of ['chatgpt-plan', 'claude-plan']) {
  test(`multiple profiles: ${provider} keeps both logins isolated and switches only by request`, async (t) => {
    const { manager, dataDir, stateChanges } = createHarness(t)
    const login = async (add = false) => {
      await manager.signIn(provider, { add })
      await manager.waitForSignIn(provider)
    }
    const home = () => manager.getBackendPayload().plans[provider].home
    await login()
    const first = home()
    await login(true)
    assert.strictEqual(home(), first)
    assert.deepStrictEqual(stateChanges, [provider, provider]) // new directory delivered without a restart
    const accounts = manager.getPlansStatus()[provider].profiles
    assert.deepStrictEqual(accounts.map(item => item.selected), [true, false])
    assert.ok(!JSON.stringify(manager.getBackendPayload()).includes('@'))
    assert.ok(!fs.readFileSync(first + '.profiles.json', 'utf8').includes('@'))
    await assert.rejects(manager.switchProfile(provider, 'missing'), { code: 'status_check_failed' })
    await manager.switchProfile(provider, accounts[1].id)
    const second = home()
    assert.notStrictEqual(first, second)
    await manager.recheck(provider)
    assert.strictEqual(home(), second)
    assert.strictEqual(manager.getPlansStatus()[provider].signedIn, true)
    assert.strictEqual(manager.getPlansStatus()[provider].profiles.find(item => item.selected).id, accounts[1].id)
    const reopened = createPlanSignInManager({ dataDir })
    assert.strictEqual(reopened.getBackendPayload().plans[provider].home, second)
    await reopened.dispose()
    await manager.signOut(provider)
    await manager.switchProfile(provider, accounts[0].id)
    assert.strictEqual(home(), first)
    assert.ok(manager.getPlansStatus()[provider].signedIn)
    await assert.rejects(manager.switchProfile(provider, accounts[1].id), { code: 'status_check_failed' })
    assert.strictEqual(home(), first)
  })
}

test('a damaged profile index disables only that provider and never selects its first account', async (t) => {
  const dir = makeTempDir(t)
  fs.mkdirSync(path.join(dir, 'ai-plans'))
  fs.writeFileSync(path.join(dir, 'ai-plans', 'codex.profiles.json'), '{')
  const manager = createPlanSignInManager({ dataDir: dir })
  t.after(() => manager.dispose())
  const plans = manager.getBackendPayload().plans
  assert.strictEqual(plans['chatgpt-plan'].home, '')
  assert.strictEqual(plans['chatgpt-plan'].state, 'broken')
  assert.strictEqual(plans['claude-plan'].home, path.join(dir, 'ai-plans', 'claude'))
  await assert.rejects(manager.signIn('chatgpt-plan'), { code: 'broken' })
})

for (const [provider, cli] of [['chatgpt-plan', 'codex'], ['claude-plan', 'claude']]) {
  test(`routing CLI dispatch: ${provider} two conversations, restart, explicit rebind and lost identity`, async (t) => {
    const { createOwnAiPlansBridge } = require('../main/own-ai/plans-bridge')
    const root = makeTempDir(t, 'plan-routing-')
    const bin = path.join(root, 'bin')
    const dataDir = path.join(root, 'data')
    const homePath = path.join(root, 'empty')
    fs.mkdirSync(homePath)
    writeFakeProgram(path.join(bin, cli), cli === 'codex' ? makeFakeCodexScript() : makeFakeClaudeScript())
    const deliveries = []
    const open = () => createOwnAiPlansBridge({
      dataDir, openExternal: () => {},
      signInOptions: { env: { PATH: bin }, probeOptions: { homePath, pathEnv: bin, systemDirs: [], codexAppDirs: [] } },
      control: async (method, route, payload) => {
        deliveries.push(payload)
        if (payload?.suspension) {
          return {
            status: 200,
            body: { suspensionReceipt: { ...payload.suspension, id: payload.suspension.profileId, ackStatus: 'confirmed', confirmed: true } },
          }
        }
        return { status: 204 }
      },
    })
    let bridge = open()
    t.after(() => bridge.dispose())
    const login = async (add) => {
      await bridge.planSignIn(provider, add)
      await bridge.waitForSignIn(provider)
    }
    const current = () => deliveries.at(-1).plans[provider]
    const others = () => deliveries.at(-1).otherProfiles?.[provider] || []
    await login(false)
    const a = current().home
    await login(true)
    const b = others()[0].home
    assert.notStrictEqual(a, b)
    assert.strictEqual(current().home, a)
    assert.equal(deliveries.at(-1).restart, undefined)
    const slots = bridge.snapshot().plans[provider].profiles
    await bridge.planSwitchProfile(provider, slots[1].id)
    assert.strictEqual(current().home, b)
    assert.deepStrictEqual(others().map(p => p.home), [a])
    assert.equal(deliveries.at(-1).restart, undefined)
    assert.ok(!JSON.stringify(deliveries).includes('@'))
    assert.ok(!fs.readFileSync(a + '.profiles.json', 'utf8').includes('@'))

    // Stand-in for the receiver: only directories in the latest full snapshot are usable.
    assert.deepStrictEqual([current().loginGeneration, others()[0].loginGeneration], [1, 1])
    assert.deepStrictEqual([current().stateRevision, others()[0].stateRevision], [1, 1])
    const bindings = new Map([['甲', current()], ['乙', others()[0]]])
    const lookup = async chat => {
      const item = [current(), ...others()].find(p => p.state === 'ok' && p.home === bindings.get(chat).home
        && p.loginGeneration === bindings.get(chat).loginGeneration)
      if (!item) throw new Error('unavailable')
      if (process.platform === 'win32') return fs.promises.realpath(item.home)
      const [file, ...args] = item.command
      assert.strictEqual(file, path.join(bin, cli))
      const exec = require('node:util').promisify(require('node:child_process').execFile)
      const variable = cli === 'codex' ? 'CODEX_HOME' : 'CLAUDE_CONFIG_DIR'
      const result = await exec(file, [...args, '--fake-route'], {
        cwd: item.home, timeout: 2000, env: { HOME: item.home, [variable]: item.home },
      })
      return result.stdout
    }
    const both = () => Promise.all(['甲', '乙'].map(lookup))
    const expected = [fs.realpathSync.native(b), fs.realpathSync.native(a)]
    assert.deepStrictEqual(await both(), expected)
    await bridge.dispose()
    bridge = open()
    await bridge.backendReady()
    assert.deepStrictEqual(await both(), expected)
    bindings.set('甲', others()[0])
    assert.deepStrictEqual(await both(), [expected[1], expected[1]])
    bindings.set('甲', current())

    await bridge.planSignOut(provider)
    await assert.rejects(lookup('甲'), /unavailable/)
    assert.strictEqual(await lookup('乙'), expected[1])
    fs.writeFileSync(path.join(b, 'replacement'), 'new@example.test')
    await login(false)
    assert.strictEqual(bridge.snapshot().plans[provider].email, 'new@example.test')
    assert.strictEqual(current().loginGeneration, 2)
    await bridge.dispose()
    bridge = open()
    await bridge.backendReady()
    await bridge.backendReady()
    assert.strictEqual(current().loginGeneration, 2)
    await assert.rejects(lookup('甲'), /unavailable/)
    assert.strictEqual(await lookup('乙'), expected[1])
    bindings.set('甲', current())
    assert.deepStrictEqual(await both(), expected)

    fs.renameSync(b, b + '-missing')
    await bridge.backendReady()
    assert.ok(!fs.existsSync(b))
    assert.deepStrictEqual([current().stateRevision, others()[0].stateRevision], [2, 1])
    await assert.rejects(lookup('甲'), /unavailable/)
    assert.strictEqual(await lookup('乙'), expected[1])
    fs.renameSync(b + '-missing', b)
    await bridge.planRecheck(provider)
    assert.deepStrictEqual(await both(), expected)

    assert.deepStrictEqual([current().stateRevision, others()[0].stateRevision], [3, 1])
    const stateFile = home => path.join(home, 'fake-' + cli + '-state.json')
    fs.writeFileSync(stateFile(a), JSON.stringify({ signedIn: true, email: 'changed@example.test' }))
    await bridge.planRecheck(provider)
    await assert.rejects(lookup('乙'), /unavailable/)
    assert.strictEqual(await lookup('甲'), expected[0])
    assert.deepStrictEqual([others()[0].state, others()[0].stateRevision], ['signed_out', 2])
    await assert.rejects(bridge.planSwitchProfile(provider, slots[0].id), { code: 'status_check_failed' })
    fs.renameSync(a, a + '-missing')
    await bridge.backendReady()
    assert.ok(!fs.existsSync(a))
    await assert.rejects(lookup('乙'), /unavailable/)

    for (const email of ['', 'different@example.test']) {
      fs.writeFileSync(stateFile(b), JSON.stringify({ signedIn: true, email }))
      await bridge.planRecheck(provider)
      assert.strictEqual(current().state, 'signed_out')
      assert.strictEqual(bridge.snapshot().plans[provider].lastError, 'signed_out')
      await assert.rejects(lookup('甲'), /unavailable/)
    }
    await login(false)
    assert.strictEqual(current().home, b)
    assert.strictEqual(current().state, 'ok')
    assert.strictEqual(current().loginGeneration, 3)
    await assert.rejects(lookup('甲'), /unavailable/)
    assert.deepStrictEqual(deliveries.at(-1).restart, [provider])
    await assert.rejects(lookup('乙'), /unavailable/)
  })
}

test('routing guard: repeated in-place login must wait for acknowledged withdrawal', async t => {
  let suspensions = 0
  const { manager, openedUrls } = createHarness(t, {
    onStateChange: (_provider, { reason }) => {
      if (reason === 'suspend') { suspensions++; return false }
    },
  })
  const provider = 'chatgpt-plan'
  await manager.signIn(provider)
  await manager.waitForSignIn(provider)
  for (let i = 0; i < 2; i++) {
    await assert.rejects(manager.signIn(provider), { code: 'status_check_failed' })
    assert.strictEqual(manager.getBackendPayload().plans[provider].state, 'signed_out')
  }
  assert.strictEqual(suspensions, 2)
  assert.strictEqual(openedUrls.length, 1)
})

test('routing guard: an unbound legacy directory needs an explicit login', async t => {
  const { manager, dataDir } = createHarness(t)
  const home = path.join(dataDir, 'ai-plans', 'claude')
  fs.mkdirSync(home, { recursive: true })
  fs.writeFileSync(path.join(home, 'fake-claude-state.json'), JSON.stringify({ signedIn: true, email: 'unknown@example.test' }))
  await manager.recheck('claude-plan')
  assert.strictEqual(manager.getBackendPayload().plans['claude-plan'].state, 'signed_out')
  assert.strictEqual(manager.getPlansStatus()['claude-plan'].lastError, 'signed_out')
  assert.ok(!fs.existsSync(home + '.profiles.json'))
})

test('routing guard: cancelling while withdrawal is pending never starts a second login', async t => {
  const paused = Promise.withResolvers()
  const ack = Promise.withResolvers()
  const { manager, openedUrls } = createHarness(t, {
    onStateChange: (_, { reason }) => {
      if (reason !== 'suspend') return true
      paused.resolve()
      return ack.promise
    },
  })
  const provider = 'chatgpt-plan'
  await manager.signIn(provider)
  await manager.waitForSignIn(provider)
  const pending = manager.signIn(provider)
  await paused.promise
  assert.strictEqual(manager.getBackendPayload().plans[provider].state, 'signed_out')
  await assert.rejects(manager.recheck(provider), { code: 'busy' })
  await manager.cancelSignIn(provider)
  ack.resolve(true)
  await pending
  assert.strictEqual(openedUrls.length, 1)
  // M2: an unacknowledged/cancelled suspension stays blocked on recheck (fail-closed)
  await manager.recheck(provider)
  assert.strictEqual(manager.getBackendPayload().plans[provider].loginGeneration, 1)
  assert.strictEqual(manager.getBackendPayload().plans[provider].state, 'signed_out')
})

test('routing guard: invalid or rolled-back counters never verify, other profiles stay available', t => {
  const { planProfiles } = require('../main/own-ai/plan-profiles')
  const base = path.join(makeTempDir(t), 'plan')
  const slots = planProfiles(base)
  const other = slots.candidate()
  slots.confirm(undefined, 'a@example.test')
  slots.confirm(other.id, 'b@example.test')
  slots.confirm(undefined, 'a@example.test')
  const file = base + '.profiles.json'
  const data = JSON.parse(fs.readFileSync(file))
  for (const value of [undefined, null, 0, -1, 1, '2', 1.5, Number.MAX_SAFE_INTEGER + 1]) {
    data.generations.default = value
    fs.writeFileSync(file, JSON.stringify(data))
    const reopened = planProfiles(base)
    assert.strictEqual(reopened.verify(undefined, 'a@example.test'), false)
    assert.strictEqual(reopened.verify(other.id, 'b@example.test'), true)
    assert.strictEqual(reopened.verifiedOthers()[0].loginGeneration, 1)
  }
  data.generations.default = Number.MAX_SAFE_INTEGER
  fs.writeFileSync(file, JSON.stringify(data))
  assert.strictEqual(planProfiles(base).confirm(undefined, 'c@example.test'), false)
})

test('state revision: stale status cannot overwrite a later pause or a new login', t => {
  const { planProfiles } = require('../main/own-ai/plan-profiles')
  const base = path.join(makeTempDir(t), 'plan')
  const slots = planProfiles(base)
  const other = slots.candidate()
  slots.confirm(undefined, 'a@example.test')
  slots.confirm(other.id, 'b@example.test')
  const stale = planProfiles(base)
  assert.ok(slots.pause())
  assert.ok(slots.pause())
  assert.strictEqual(stale.verify(undefined, 'a@example.test'), false)
  const reopened = planProfiles(base)
  assert.strictEqual(reopened.revision(undefined, 'signed_out'), 2)
  assert.ok(reopened.verify(undefined, 'a@example.test'))
  assert.ok(reopened.verify(undefined, 'a@example.test'))
  assert.strictEqual(reopened.revision(), 3)
  assert.strictEqual(reopened.revision(other.id), 1)
  reopened.confirm(undefined, 'new@example.test')
  assert.strictEqual(slots.verify(undefined, 'a@example.test'), false)
  assert.strictEqual(planProfiles(base).generation(), 2)
  assert.strictEqual(planProfiles(base).revision(), 1)
})

test('state revision: missing, malformed or exhausted sequence never authorizes recovery', t => {
  const { planProfiles } = require('../main/own-ai/plan-profiles')
  const base = path.join(makeTempDir(t), 'plan')
  const slots = planProfiles(base)
  slots.confirm(undefined, 'a@example.test')
  const file = base + '.profiles.json'
  const data = JSON.parse(fs.readFileSync(file))
  for (const value of [undefined, null, 0, -1, 1.5, '2', Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1]) {
    data.revisions.default = { value, state: 'signed_out' }
    fs.writeFileSync(file, JSON.stringify(data))
    assert.strictEqual(planProfiles(base).verify(undefined, 'a@example.test'), false)
  }
})

for (const provider of ['chatgpt-plan', 'claude-plan']) {
  for (const scenario of ['cancel', 'write failure', 'sign-out write failure', 'outdated', 'broken', 'not_installed', 'exception']) {
    test(`handover regression: ${provider} ${scenario} with two profiles`, async t => {
      const { probePlanProgram } = require('../main/own-ai/plan-programs')
      const sent = []
      const paused = Promise.withResolvers()
      const ack = Promise.withResolvers()
      let inject = false
      const { manager } = createHarness(t, {
        probeProgram: async (...args) => {
          if (inject && scenario === 'exception') throw new Error('probe failed')
          const result = await probePlanProgram(...args)
          return inject ? { ...result, program: scenario } : result
        },
        onStateChange: (_, { reason, ticket }) => {
          const { plans, otherProfiles } = manager.getBackendPayload()
          sent.push([plans[provider], otherProfiles?.[provider]?.[0]])
          if (reason === 'suspend' && scenario === 'cancel') {
            paused.resolve()
            return ack.promise
          }
          if (reason === 'suspend' && ticket) return { ...ticket, ackStatus: 'confirmed', confirmed: true }
          return true
        },
      })
      for (const add of [false, true]) {
        await manager.signIn(provider, { add })
        await manager.waitForSignIn(provider)
      }
      const index = sent.at(-1)[0].home + '.profiles.json'
      const states = () => sent.at(-1).map(item => [item?.state, item?.stateRevision])
      if (scenario === 'cancel') {
        const pending = manager.signIn(provider)
        await paused.promise
        await manager.cancelSignIn(provider)
        ack.resolve(true)
        await pending
        assert.deepStrictEqual(states(), [['signed_out', 2], ['ok', 1]])
        // M2: cancelled suspension stays blocked on recheck; other profile remains ok
        await manager.recheck(provider)
        assert.deepStrictEqual(states(), [['signed_out', 2], ['ok', 1]])
        const count = sent.length
        await manager.recheck(provider)
        assert.strictEqual(sent.length, count)
      } else if (scenario.endsWith('write failure')) {
        const rename = fs.renameSync
        let failed = false
        t.mock.method(fs, 'renameSync', (src, dest) => {
          if (!failed && dest === index) {
            failed = true
            throw new Error('disk full')
          }
          return rename(src, dest)
        })
        const action = scenario === 'write failure' ? manager.signIn(provider) : manager.signOut(provider)
        await assert.rejects(action, { code: 'status_check_failed' })
        assert.deepStrictEqual(states(), [['signed_out', undefined], ['ok', 1]])
        assert.strictEqual(JSON.parse(fs.readFileSync(index)).generations.default, 1)
        // M3: failed suspension write stays blocked on recheck (signed_out rev 2); other profile stays ok
        await manager.recheck(provider)
        assert.deepStrictEqual(states(), [['signed_out', 2], ['ok', 1]])
      } else {
        inject = true
        await manager.recheck(provider)
        const state = scenario === 'exception' ? 'signed_out' : scenario
        assert.deepStrictEqual(states(), [[state, 2], [state, 2]])
        if (scenario === 'outdated') {
          await manager.signOut(provider)
          assert.deepStrictEqual(states(), [[state, 2], [state, 2]])
        }
      }
      const disk = JSON.parse(fs.readFileSync(index))
      sent.at(-1).forEach((item, i) => {
        const actual = disk.revisions[disk.ids[i]]
        assert.strictEqual(actual.state, item.state)
        assert.strictEqual(actual.value, item.stateRevision)
      })
    })
  }
}

test('interrupted pause: a failed replacement blocks only that login across restarts', t => {
  const { planProfiles } = require('../main/own-ai/plan-profiles')
  const base = path.join(makeTempDir(t), 'plan')
  const slots = planProfiles(base)
  const other = slots.candidate()
  slots.confirm(undefined, 'a@example.test')
  slots.confirm(other.id, 'b@example.test')
  const rename = fs.renameSync
  t.mock.method(fs, 'renameSync', (src, dest) => {
    if (dest === base + '.profiles.json') throw new Error('disk full')
    return rename(src, dest)
  })
  assert.strictEqual(slots.pause(), false)
  t.mock.restoreAll()
  for (let i = 0; i < 2; i++) {
    const cold = planProfiles(base)
    assert.strictEqual(cold.verify(undefined, 'a@example.test'), false)
    assert.strictEqual(cold.revision(undefined, 'signed_out'), 2)
    assert.ok(cold.verify(other.id, 'b@example.test'))
    assert.strictEqual(cold.revision(other.id), 1)
  }
  assert.ok(planProfiles(base).confirm(undefined, 'new@example.test'))
  const fresh = planProfiles(base)
  assert.ok(fresh.verify(undefined, 'new@example.test'))
  assert.strictEqual(fresh.generation(), 2)
  assert.strictEqual(fresh.revision(), 1)
})
