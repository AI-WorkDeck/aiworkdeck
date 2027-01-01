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

const SCRATCH_ROOT = path.join(require('os').tmpdir(), 'awd-own-ai-plan-tests')

function makeTempDir(t, prefix = 'plan-signin-') {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, prefix))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

function writeFakeScript(filePath, jsBody) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true })
  fs.writeFileSync(filePath, `#!${process.execPath}\n${jsBody}\n`, { mode: 0o755 })
  fs.chmodSync(filePath, 0o755)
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
        account: st.signedIn ? { type: 'chatgpt', email: st.email || 'lawyer@firm.example', planType: st.planType || 'pro' } : null,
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
        writeState({ signedIn: true, email: 'lawyer@firm.example', planType: 'pro' });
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
      email: st.email || 'counsel@firm.example',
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
      writeState({ signedIn: true, email: 'counsel@firm.example', planName: 'max' });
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
  writeFakeScript(path.join(binDir, 'codex'), makeFakeCodexScript())
  writeFakeScript(path.join(binDir, 'claude'), makeFakeClaudeScript())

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
    onStateChange: (provider) => { stateChanges.push(provider) },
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
  const { dataDir, manager } = createHarness(t)
  const codexHome = path.join(dataDir, 'ai-plans', 'codex')
  fs.mkdirSync(codexHome, { recursive: true })
  fs.writeFileSync(path.join(codexHome, 'fake-codex-state.json'), JSON.stringify({ signedIn: false, loginMode: 'hang' }))

  await manager.signIn('chatgpt-plan')
  await waitForFile(path.join(codexHome, 'fake-codex-events.log'))
  // Wait until login/start has been handled
  for (let i = 0; i < 40; i++) {
    const txt = fs.readFileSync(path.join(codexHome, 'fake-codex-events.log'), 'utf8')
    if (txt.includes('login/start')) break
    await new Promise((r) => setTimeout(r, 25))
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
