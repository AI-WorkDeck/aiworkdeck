// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-1 review regression tests for desktop plan discovery, sign-in and backend bridge (dev-board#2863).
// Every test uses fake scripts in isolated temp folders and only kills its own spawned process groups.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const {
  buildCleanPlanEnv,
  probePlanProgram,
  resolvePlanExecutable,
} = require('../main/own-ai/plan-programs')
const {
  createPlanSignInManager,
  parseClaudeStatusOutput,
  parseCodexAccountReply,
} = require('../main/own-ai/plan-sign-in')
const { PLANS_ROUTE, createOwnAiPlansBridge } = require('../main/own-ai/plans-bridge')

const { SCRATCH_ROOT, WINDOWS, writeFakeProgram, removeDir } = require('./_lib/fake-program')

function makeTempDir(t, prefix = 'plan-r1-') {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, prefix))
  t.after(() => removeDir(dir))
  return dir
}

function writeScript(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true })
  fs.writeFileSync(filePath, content, { mode: 0o755 })
  fs.chmodSync(filePath, 0o755)
}

function isPidAlive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch (err) {
    return err.code === 'EPERM'
  }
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

// ---- Review #1: Reject relative PATH entries (POSIX & Windows, codex/claude/node) ----

test('R1-1: relative PATH entries (., ./node_modules/.bin) are ignored for CLI and Node', { skip: WINDOWS && 'PATH 用冒号分隔、脚本带 #!，只在类 Unix 系统上成立；Windows 那一半见下一条' }, async (t) => {
  const root = makeTempDir(t)
  const fakeCwd = path.join(root, 'project')
  const relModBin = path.join(fakeCwd, 'node_modules', '.bin')
  fs.mkdirSync(relModBin, { recursive: true })
  writeScript(path.join(fakeCwd, 'codex'), '#!/bin/sh\necho 0.177.4\n')
  writeScript(path.join(relModBin, 'codex'), '#!/bin/sh\necho 0.177.4\n')
  writeScript(path.join(fakeCwd, 'claude'), '#!/bin/sh\necho 2.1.355\n')
  writeScript(path.join(fakeCwd, 'node'), '#!/bin/sh\necho v22\n')

  const origCwd = process.cwd()
  process.chdir(fakeCwd)
  t.after(() => process.chdir(origCwd))

  const emptyHome = path.join(root, 'empty-home')
  fs.mkdirSync(emptyHome, { recursive: true })

  const rCodex = await resolvePlanExecutable('chatgpt-plan', {
    platform: process.platform,
    homePath: emptyHome,
    pathEnv: '.:./node_modules/.bin',
    env: { PATH: '.:./node_modules/.bin' },
    systemDirs: [],
    codexAppDirs: [],
  })
  assert.strictEqual(rCodex.foundPath, null, 'must not resolve codex from . or ./node_modules/.bin')

  // Node lookup for a #!/usr/bin/env node script must also ignore relative PATH entries
  const absBin = path.join(root, 'abs-bin')
  writeScript(path.join(absBin, 'codex'), '#!/usr/bin/env node\nconsole.log("0.177.4")\n')
  const rNode = await resolvePlanExecutable('chatgpt-plan', {
    platform: process.platform,
    homePath: emptyHome,
    pathEnv: `.:./node_modules/.bin:${absBin}`,
    env: { PATH: `.:./node_modules/.bin:${absBin}` },
    systemDirs: [],
    codexAppDirs: [],
  })
  assert.strictEqual(rNode.brokenReason, 'missing-node', 'must not resolve node from . in PATH')
})

test('R1-1: Windows relative and drive-relative PATH entries (., C:foo, \\foo) are ignored', async () => {
  // Windows virtual FS: reject ".", "./node_modules/.bin", "C:foo", and drive-relative "\foo"
  const files = new Map([
    ['./codex.exe', Buffer.from([0x4d, 0x5a])],
    ['codex.exe', Buffer.from([0x4d, 0x5a])],
    ['c:foo/codex.exe', Buffer.from([0x4d, 0x5a])],
    ['c:foo\\codex.exe', Buffer.from([0x4d, 0x5a])],
    ['/foo/codex.exe', Buffer.from([0x4d, 0x5a])],
    ['\\foo\\codex.exe', Buffer.from([0x4d, 0x5a])],
  ])
  const vfs = {
    async stat(p) {
      const k = String(p).toLowerCase()
      if (files.has(k) || files.has(k.replace(/\\/g, '/'))) return { isFile: () => true, isDirectory: () => false, size: 2 }
      throw Object.assign(new Error('ENOENT'), { code: 'ENOENT' })
    },
    async lstat(p) { return this.stat(p) },
    async access() {},
    async readdir() { throw Object.assign(new Error('ENOENT'), { code: 'ENOENT' }) },
    async readFile() { throw Object.assign(new Error('ENOENT'), { code: 'ENOENT' }) },
    async readlink() { throw Object.assign(new Error('ENOENT'), { code: 'ENOENT' }) },
    async realpath(p) { return p },
    async readHead() { return Buffer.from([0x4d, 0x5a]) },
  }
  const winRes = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Empty',
    pathEnv: '.;./node_modules/.bin;C:foo;\\foo',
    env: { PATH: '.;./node_modules/.bin;C:foo;\\foo' },
    fsOps: vfs,
    codexAppDirs: [],
  })
  assert.strictEqual(winRes.foundPath, null, 'Windows must skip relative and drive-relative PATH entries')
})

// ---- Review #2 + Optional #5: Isolated cwd & env for ALL launches including --version; reject symlink home ----

test('R1-2: --version, status, login, logout all run with cwd and env set to isolated home; symlink home refused', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const logFile = path.join(root, 'codex-invocations.jsonl')

  writeFakeProgram(
    path.join(binDir, 'codex'),
    `const fs = require('node:fs');
const readline = require('node:readline');
fs.appendFileSync(${JSON.stringify(logFile)}, JSON.stringify({
  args: process.argv.slice(2),
  cwd: process.cwd(),
  codexHome: process.env.CODEX_HOME || '',
}) + '\\n');
if (process.argv.includes('--version')) {
  process.stdout.write('codex-cli 0.177.4\\n');
  process.exit(0);
}
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  else if (msg.method === 'account/read') process.stdout.write(JSON.stringify({ id: msg.id, result: { account: { type: 'chatgpt', email: 'u@f.e' } } }) + '\\n');
  else if (msg.method === 'account/login/start') {
    process.stdout.write(JSON.stringify({ id: msg.id, result: { loginId: 'L1', authUrl: 'https://auth.openai.com/oauth' } }) + '\\n');
    setTimeout(() => process.stdout.write(JSON.stringify({ method: 'account/login/completed', params: { loginId: 'L1', success: true } }) + '\\n'), 20);
  }
  else if (msg.method === 'account/logout') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
});
`
  )

  const expectedHome = path.join(dataDir, 'ai-plans', 'codex')
  const mgr = createPlanSignInManager({
    onStateChange: (_, meta) => (meta?.reason === 'suspend' && meta.ticket ? { ...meta.ticket, ackStatus: 'confirmed', confirmed: true } : true),
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  await mgr.recheck('chatgpt-plan')
  await mgr.signIn('chatgpt-plan')
  await mgr.waitForSignIn('chatgpt-plan')
  await mgr.signOut('chatgpt-plan')
  const records = fs.readFileSync(logFile, 'utf8').trim().split('\n').map((l) => JSON.parse(l))
  assert.ok(records.length >= 4, 'should have probed --version, status, login, and logout')
  for (const rec of records) {
    assert.strictEqual(fs.realpathSync(rec.cwd), fs.realpathSync(expectedHome), `cwd for ${rec.args.join(' ')} must be isolated home`)
    assert.strictEqual(rec.codexHome, expectedHome, `CODEX_HOME for ${rec.args.join(' ')} must be isolated home`)
  }

  // Optional #5: symlink isolated home must be refused and target mode untouched
  const symlinkDataDir = path.join(root, 'sym-data')
  const targetDir = path.join(root, 'real-target')
  fs.mkdirSync(targetDir, { mode: 0o755 })
  fs.chmodSync(targetDir, 0o755)
  fs.mkdirSync(path.join(symlinkDataDir, 'ai-plans'), { recursive: true })
  fs.symlinkSync(targetDir, path.join(symlinkDataDir, 'ai-plans', 'codex'), WINDOWS ? 'junction' : 'dir')

  const probeOnSymlink = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome,
    dataDir: symlinkDataDir,
    pathEnv: binDir,
    systemDirs: [],
    codexAppDirs: [],
    env: { PATH: binDir },
  })
  assert.strictEqual(probeOnSymlink.program, 'broken', 'symlink isolated home must be rejected')
  if (!WINDOWS) assert.strictEqual(fs.statSync(targetDir).mode & 0o777, 0o755, 'symlink target permissions must not be modified')
})

// ---- Review #3: Real subprocess teardown (SIGTERM-ignoring child, leader-exits-first, dispose during --version) ----

test('R1-3a: child ignoring SIGTERM is still killed when leader exits on SIGTERM', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const childPidFile = path.join(root, 'stubborn-child.pid')

  writeFakeProgram(
    path.join(binDir, 'claude'),
    `const fs = require('node:fs');
const { spawn } = require('node:child_process');
if (process.argv.includes('--version')) { process.stdout.write('2.1.355\\n'); process.exit(0); }
if (process.argv[2] === 'auth' && process.argv[3] === 'status') { process.stdout.write('{"loggedIn":false}\\n'); process.exit(1); }
const stubborn = spawn(process.execPath, ['-e', 'const fs=require("node:fs"); process.on("SIGTERM", () => {}); fs.writeFileSync(process.argv[1], String(process.pid)); setInterval(() => {}, 1000);', ${JSON.stringify(childPidFile)}], { stdio: 'ignore' });
process.on('SIGTERM', () => process.exit(0));
setInterval(() => {}, 1000);
`
  )

  const mgr = createPlanSignInManager({
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  await mgr.signIn('claude-plan')
  const stubbornPid = Number(await waitForFile(childPidFile))
  assert.ok(isPidAlive(stubbornPid), 'stubborn child should be alive before cancel')

  await mgr.cancelSignIn('claude-plan')
  assert.strictEqual(isPidAlive(stubbornPid), false, 'SIGTERM-ignoring child must be SIGKILLed with its process group')
})

// Windows 没有进程组：头进程已经自己退了，再按号停就可能停到别人的进程，产品有意不停，留下的子进程收不掉
test('R1-3b: grandchild left behind after leader exits on its own is still killed', { skip: WINDOWS && 'Windows 没有进程组，头进程自己先退后留下的子进程收不掉' }, async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const orphanPidFile = path.join(root, 'orphan-grandchild.pid')

  writeFakeProgram(
    path.join(binDir, 'claude'),
    `const fs = require('node:fs');
const { spawn } = require('node:child_process');
if (process.argv.includes('--version')) { process.stdout.write('2.1.355\\n'); process.exit(0); }
if (process.argv[2] === 'auth' && process.argv[3] === 'status') { process.stdout.write('{"loggedIn":false}\\n'); process.exit(1); }
// Leader spawns a grandchild in the same process group, then exits immediately on its own.
const gc = spawn(process.execPath, ['-e', 'process.on("SIGTERM", () => {}); setInterval(() => {}, 1000);'], { stdio: 'ignore' });
fs.writeFileSync(${JSON.stringify(orphanPidFile)}, String(gc.pid));
process.exit(1);
`
  )

  const mgr = createPlanSignInManager({
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  await mgr.signIn('claude-plan')
  await mgr.waitForSignIn('claude-plan')
  const orphanPid = Number(await waitForFile(orphanPidFile))
  await mgr.dispose()
  assert.strictEqual(isPidAlive(orphanPid), false, 'grandchild surviving leader exit must be terminated')
})

test('R1-3c: dispose() while --version probe is running kills the probe immediately', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const probePidFile = path.join(root, 'slow-probe.pid')

  writeFakeProgram(
    path.join(binDir, 'codex'),
    `const fs = require('node:fs');
fs.writeFileSync(${JSON.stringify(probePidFile)}, String(process.pid));
setInterval(() => {}, 1000);
`
  )

  const mgr = createPlanSignInManager({
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [], probeTimeoutMs: 8000 },
    env: { PATH: binDir },
    openExternal: () => {},
  })

  const recheckPromise = mgr.recheck('chatgpt-plan').catch(() => {})
  const probePid = Number(await waitForFile(probePidFile))
  assert.ok(isPidAlive(probePid), 'probe should be running')

  const t0 = Date.now()
  await mgr.dispose()
  await recheckPromise
  assert.ok(Date.now() - t0 < 2500, 'dispose should stop hanging --version probe without waiting for 8s timeout')
  assert.strictEqual(isPidAlive(probePid), false, 'hanging --version probe must be dead after dispose')
})

// ---- Review #4: Unknown auth status preserves prior signedIn state and pauses the route ----

function seedLogin(dataDir, cli, email) {
  const home = path.join(dataDir, 'ai-plans', cli)
  fs.mkdirSync(home, { recursive: true })
  require('../main/own-ai/plan-profiles').planProfiles(home).confirm(undefined, email)
}

test('R1-4: auth status timeout or crash is treated as unknown, preserves signedIn, and withdraws the route', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const modeFile = path.join(root, 'claude-mode.txt')
  fs.writeFileSync(modeFile, 'signed_in')

  writeFakeProgram(
    path.join(binDir, 'claude'),
    `const fs = require('node:fs');
if (process.argv.includes('--version')) { process.stdout.write('2.1.355\\n'); process.exit(0); }
const mode = fs.readFileSync(${JSON.stringify(modeFile)}, 'utf8').trim();
if (mode === 'signed_in') {
  process.stdout.write(JSON.stringify({ loggedIn: true, authMethod: 'claudeai', apiProvider: 'firstParty', email: 'a@b.example' }) + '\\n');
  process.exit(0);
}
// Crash with no JSON
process.exit(2);
`
  )

  const notifications = []
  seedLogin(dataDir, 'claude', 'a@b.example')
  const mgr = createPlanSignInManager({
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
    onStateChange: (p, meta) => notifications.push({ p, meta }),
  })
  t.after(() => mgr.dispose())

  const s1 = await mgr.recheck('claude-plan')
  assert.strictEqual(s1['claude-plan'].signedIn, true)
  const countBefore = notifications.length

  fs.writeFileSync(modeFile, 'crash')
  const s2 = await mgr.recheck('claude-plan')
  assert.strictEqual(s2['claude-plan'].signedIn, true, 'must keep previous signedIn state on unknown check')
  assert.strictEqual(s2['claude-plan'].email, 'a@b.example', 'must keep previous email on unknown check')
  assert.strictEqual(s2['claude-plan'].lastError, 'status_check_failed', 'must report status_check_failed to UI')
  assert.strictEqual(notifications.length, countBefore + 1, 'must pause the old route')
  assert.strictEqual(mgr.getBackendPayload().plans['claude-plan'].state, 'signed_out')
})

// ---- Review #5: Re-sign-in when already signedIn ALWAYS notifies backend (even when payload identical) ----

test('R1-5: signing in again while already signedIn still delivers PUT /api/desktop/own-ai/plans to backend', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })

  writeFakeProgram(
    path.join(binDir, 'codex'),
    `const readline = require('node:readline');
if (process.argv.includes('--version')) { process.stdout.write('codex-cli 0.177.4\\n'); process.exit(0); }
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  else if (msg.method === 'account/read') process.stdout.write(JSON.stringify({ id: msg.id, result: { account: { type: 'chatgpt', email: 'u@firm.example', planType: 'pro' } } }) + '\\n');
  else if (msg.method === 'account/login/start') {
    process.stdout.write(JSON.stringify({ id: msg.id, result: { loginId: 'L2', authUrl: 'https://auth.openai.com/oauth' } }) + '\\n');
    setTimeout(() => process.stdout.write(JSON.stringify({ method: 'account/login/completed', params: { loginId: 'L2', success: true } }) + '\\n'), 30);
  }
});
`
  )

  const puts = []
  seedLogin(dataDir, 'codex', 'u@firm.example')
  const bridge = createOwnAiPlansBridge({
    dataDir,
    control: async (method, route, body) => {
      if (method === 'PUT' && route === PLANS_ROUTE) puts.push(body)
      if (method === 'PUT' && route === PLANS_ROUTE && body?.suspension) {
        return {
          status: 200,
          body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, ackStatus: 'confirmed', confirmed: true } },
        }
      }
      return { status: 204, body: null }
    },
    openExternal: () => {},
    signInOptions: {
      probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
      env: { PATH: binDir },
    },
  })
  t.after(() => bridge.dispose())

  await bridge.backendReady()
  await bridge.status() // the settings page looks at both plans; app start alone does not (review 2)
  const putsAfterInitial = puts.length
  assert.strictEqual(puts[puts.length - 1].plans['chatgpt-plan'].state, 'ok')

  // Updated INTERFACE-PLANS §4: explicit planRecheck with identical state MUST send PUT with rechecked:[provider] and no restart,
  // while passive status() does NOT re-PUT.
  await bridge.status()
  assert.strictEqual(puts.length, putsAfterInitial, 'passive status() with unchanged state must not re-PUT')

  await bridge.planRecheck('chatgpt-plan')
  assert.strictEqual(puts.length, putsAfterInitial + 1, 'explicit planRecheck must deliver PUT even when unchanged')
  assert.deepStrictEqual(puts[puts.length - 1].rechecked, ['chatgpt-plan'])
  assert.strictEqual(puts[puts.length - 1].restart, undefined, 'planRecheck must not set restart')
  const putsAfterRecheck = puts.length

  // Re-signing in when already signedIn MUST send PUT with restart so backend drops stale Codex process
  await bridge.planSignIn('chatgpt-plan')
  await bridge.waitForSignIn('chatgpt-plan')
  await new Promise((r) => setTimeout(r, 50))
  assert.ok(puts.length > putsAfterRecheck, 'every successful sign-in must deliver to backend even with identical payload')
  assert.deepStrictEqual(puts[puts.length - 1].restart, ['chatgpt-plan'])
  assert.strictEqual(puts[puts.length - 1].rechecked, undefined)
  assert.deepStrictEqual(puts[puts.length - 1].plans['chatgpt-plan'].env, {})
  assert.strictEqual(puts[puts.length - 1].plans['chatgpt-plan'].batch, false)

  // Optional #1: backend payload carries env (e.g. Windows pnpm NODE_PATH) and batch flag
  const mgrWin = createPlanSignInManager({
    dataDir,
    probeProgram: async (p) => ({
      provider: p,
      program: 'ok',
      version: p === 'chatgpt-plan' ? '0.177.4' : '2.1.355',
      minVersion: p === 'chatgpt-plan' ? '0.177.4' : '2.1.355',
      command: p === 'chatgpt-plan' ? ['C:\\Windows\\System32\\cmd.exe', '/d', '/c', '@', 'C:\\tools\\codex.cmd'] : ['C:\\pnpm\\node.exe', 'C:\\pnpm\\claude.js'],
      home: path.join(dataDir, 'ai-plans', p === 'chatgpt-plan' ? 'codex' : 'claude'),
      envPatch: p === 'claude-plan' ? { NODE_PATH: 'C:\\pnpm\\node_modules' } : {},
      isBatchWrapper: p === 'chatgpt-plan',
    }),
    openExternal: () => {},
  })
  t.after(() => mgrWin.dispose())
  await mgrWin.recheckAll({ checkAuth: false })
  const winPayload = mgrWin.getBackendPayload()
  assert.strictEqual(winPayload.plans['chatgpt-plan'].batch, true)
  assert.deepStrictEqual(winPayload.plans['chatgpt-plan'].env, {})
  assert.strictEqual(winPayload.plans['claude-plan'].batch, false)
  assert.deepStrictEqual(winPayload.plans['claude-plan'].env, { NODE_PATH: 'C:\\pnpm\\node_modules' })
})

// ---- Review #6: Cancel immediately while signIn is still probing --version ----

test('R1-6: cancelSignIn during initial --version probe stops login before opening browser', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })

  writeFakeProgram(
    path.join(binDir, 'codex'),
    `const readline = require('node:readline');
if (process.argv.includes('--version')) {
  setTimeout(() => { process.stdout.write('codex-cli 0.177.4\\n'); process.exit(0); }, 200);
  return;
}
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  else if (msg.method === 'account/login/start') {
    process.stdout.write(JSON.stringify({ id: msg.id, result: { loginId: 'L', authUrl: 'https://auth.openai.com/oauth' } }) + '\\n');
  }
});
`
  )

  const opened = []
  const mgr = createPlanSignInManager({
    dataDir,
    codexTimeoutMs: 2000,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: (u) => opened.push(u),
  })
  t.after(() => mgr.dispose())

  const signInPromise = mgr.signIn('chatgpt-plan').catch(() => {})
  await new Promise((r) => setTimeout(r, 30))
  await mgr.cancelSignIn('chatgpt-plan')
  await signInPromise
  await mgr.waitForSignIn('chatgpt-plan')
  await new Promise((r) => setTimeout(r, 250))

  assert.deepStrictEqual(opened, [], 'browser must never open after early cancel')
  assert.strictEqual(mgr.getPlansStatus()['chatgpt-plan'].signingIn, false)
  assert.strictEqual(mgr.getPlansStatus()['chatgpt-plan'].signedIn, false)
})

// ---- Review #7: Codex crash mid-login fails immediately instead of waiting for 180s timeout ----

test('R1-7: Codex app-server exiting mid-login settles immediately with sign_in_failed, not timeout', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })

  writeFakeProgram(
    path.join(binDir, 'codex'),
    `const readline = require('node:readline');
if (process.argv.includes('--version')) { process.stdout.write('codex-cli 0.177.4\\n'); process.exit(0); }
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  else if (msg.method === 'account/login/start') {
    process.stdout.write(JSON.stringify({ id: msg.id, result: { loginId: 'L', authUrl: 'https://auth.openai.com/oauth' } }) + '\\n');
    setTimeout(() => process.exit(1), 40);
  }
});
`
  )

  const mgr = createPlanSignInManager({
    dataDir,
    codexTimeoutMs: 4000,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  const t0 = Date.now()
  await mgr.signIn('chatgpt-plan')
  const status = await mgr.waitForSignIn('chatgpt-plan')
  const elapsed = Date.now() - t0

  assert.ok(elapsed < 1500, `expected fast failure, took ${elapsed}ms`)
  assert.strictEqual(status['chatgpt-plan'].signingIn, false)
  assert.strictEqual(status['chatgpt-plan'].lastError, 'sign_in_failed')
})

// ---- Review #8: signOut runs on outdated CLI; refuses with error when broken/not_installed ----

test('R1-8: signOut executes logout when outdated, and refuses with error when not_installed or broken', async (t) => {
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const logoutMarker = path.join(root, 'logout-called.txt')

  const claudePath = writeFakeProgram(
    path.join(binDir, 'claude'),
    `const fs = require('node:fs');
if (process.argv.includes('--version')) { process.stdout.write('2.1.355\\n'); process.exit(0); }
if (process.argv[2] === 'auth' && process.argv[3] === 'status') {
  process.stdout.write(JSON.stringify({ loggedIn: true, authMethod: 'claudeai', apiProvider: 'firstParty', email: 'a@b.example' }) + '\\n');
  process.exit(0);
}
if (process.argv[2] === 'auth' && process.argv[3] === 'logout') {
  fs.writeFileSync(${JSON.stringify(logoutMarker)}, 'called');
  process.exit(0);
}
`
  )

  const reasons = []
  seedLogin(dataDir, 'claude', 'a@b.example')
  const mgr = createPlanSignInManager({
    onStateChange: (_, { reason, ticket }) => {
      reasons.push(reason)
      return reason === 'suspend' && ticket ? { ...ticket, ackStatus: 'confirmed', confirmed: true } : true
    },
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  await mgr.recheck('claude-plan')
  assert.strictEqual(mgr.getPlansStatus()['claude-plan'].signedIn, true)

  // Downgrade binary to outdated -> signOut must STILL call official logout!
  writeFakeProgram(
    path.join(binDir, 'claude'),
    `const fs = require('node:fs');
if (process.argv.includes('--version')) { process.stdout.write('2.1.100\\n'); process.exit(0); }
if (process.argv[2] === 'auth' && process.argv[3] === 'logout') {
  fs.writeFileSync(${JSON.stringify(logoutMarker)}, 'outdated-logout');
  process.exit(0);
}
`
  )
  await mgr.recheck('claude-plan')
  // Check Optional #4: outdated status exposes programPath
  assert.strictEqual(mgr.getPlansStatus()['claude-plan'].program, 'outdated')
  assert.strictEqual(mgr.getPlansStatus()['claude-plan'].programPath, claudePath)

  await assert.rejects(mgr.signIn('claude-plan'), { code: 'outdated' })
  assert.ok(!reasons.includes('suspend'))
  assert.strictEqual(mgr.getPlansStatus()['claude-plan'].lastError, undefined)
  await mgr.signOut('claude-plan')
  assert.strictEqual(fs.readFileSync(logoutMarker, 'utf8'), 'outdated-logout')

  // Remove binary completely -> signOut must throw not_installed instead of claiming success
  fs.rmSync(claudePath)
  await mgr.recheck('claude-plan')
  await assert.rejects(mgr.signOut('claude-plan'), { code: 'not_installed' })
})

// ---- Review #9 + Optional #2, #3, #6: env filtering, strict subscription auth, no raw path error, split UTF-8 ----

test('R1-9 & Optional #2/#3/#6: env filtering, strict authMethod/type, no path leak in errors, split UTF-8 email', async (t) => {
  // Env filtering
  const clean = buildCleanPlanEnv(
    {
      CLAUDE_SECURESTORAGE_CONFIG_DIR: '/other',
      OPENAI_BASE_URL: 'https://proxy.example',
      OPENAI_ORGANIZATION: 'org-123',
      OPENAI_API_KEY: 'sk-123',
      NODE_OPTIONS: '--require=/evil.js',
      CODEX_CA_CERTIFICATE: '/etc/corp-ca.pem',
      CLAUDE_CODE_GIT_BASH_PATH: 'C:\\Git\\bin\\bash.exe',
      CLAUDE_CODE_USE_BEDROCK: '1',
      CODEX_API_KEY: 'sk-codex',
    },
    {},
    'darwin'
  )
  assert.strictEqual(clean.CLAUDE_SECURESTORAGE_CONFIG_DIR, undefined)
  assert.strictEqual(clean.OPENAI_BASE_URL, undefined)
  assert.strictEqual(clean.OPENAI_ORGANIZATION, undefined)
  assert.strictEqual(clean.OPENAI_API_KEY, undefined)
  assert.strictEqual(clean.NODE_OPTIONS, undefined)
  assert.strictEqual(clean.CLAUDE_CODE_USE_BEDROCK, undefined)
  assert.strictEqual(clean.CODEX_API_KEY, undefined)
  assert.strictEqual(clean.CODEX_CA_CERTIFICATE, '/etc/corp-ca.pem')
  assert.strictEqual(clean.CLAUDE_CODE_GIT_BASH_PATH, 'C:\\Git\\bin\\bash.exe')

  // Strict subscription-only auth status
  assert.strictEqual(parseCodexAccountReply({ account: { type: 'amazonBedrock' } }).signedIn, false)
  assert.strictEqual(parseCodexAccountReply({ account: { type: 'apiKey' } }).signedIn, false)
  assert.strictEqual(parseCodexAccountReply({ account: { type: 'chatgpt', email: 'a@b.c' } }).signedIn, true)

  assert.strictEqual(
    parseClaudeStatusOutput(JSON.stringify({ loggedIn: true, authMethod: 'api_key', apiProvider: 'firstParty' }), 0).signedIn,
    false
  )
  assert.strictEqual(
    parseClaudeStatusOutput(JSON.stringify({ loggedIn: true, authMethod: 'claudeai', apiProvider: 'bedrock' }), 0).signedIn,
    false
  )
  assert.strictEqual(
    parseClaudeStatusOutput(JSON.stringify({ loggedIn: true, authMethod: 'claudeai', apiProvider: 'firstParty', email: 'a@b.c' }), 0).signedIn,
    true
  )

  // Optional #6: UTF-8 multi-byte Chinese email split across two chunks must NOT become mojibake
  const root = makeTempDir(t)
  const binDir = path.join(root, 'bin')
  const dataDir = path.join(root, 'data')
  const emptyHome = path.join(root, 'home')
  fs.mkdirSync(emptyHome, { recursive: true })
  const codexBin = writeFakeProgram(
    path.join(binDir, 'codex'),
    `const readline = require('node:readline');
if (process.argv.includes('--version')) { process.stdout.write('codex-cli 0.177.4\\n'); process.exit(0); }
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  else if (msg.method === 'account/read') {
    const buf = Buffer.from(JSON.stringify({ id: msg.id, result: { account: { type: 'chatgpt', email: '张三@firm.example', planType: 'pro' } } }) + '\\n', 'utf8');
    // Split right in the middle of the 3-byte UTF-8 sequence for '张'
    const idx = buf.indexOf(0xe5);
    process.stdout.write(buf.subarray(0, idx + 1));
    setTimeout(() => process.stdout.write(buf.subarray(idx + 1)), 20);
  }
});
`
  )
  seedLogin(dataDir, 'codex', '张三@firm.example')
  const mgr = createPlanSignInManager({
    onStateChange: (_, meta) => (meta?.reason === 'suspend' && meta.ticket ? { ...meta.ticket, ackStatus: 'confirmed', confirmed: true } : true),
    dataDir,
    probeOptions: { homePath: emptyHome, pathEnv: binDir, systemDirs: [], codexAppDirs: [] },
    env: { PATH: binDir },
    openExternal: () => {},
  })
  t.after(() => mgr.dispose())

  const s = await mgr.recheck('chatgpt-plan')
  assert.strictEqual(s['chatgpt-plan'].email, '张三@firm.example', 'split UTF-8 email must decode cleanly without replacement chars')

  // Optional #3: Error thrown when binary disappears before signOut must NOT leak local path in error.message
  fs.rmSync(codexBin)
  let caught = null
  try {
    await mgr.signOut('chatgpt-plan')
  } catch (err) {
    caught = err
  }
  assert.ok(caught, 'signOut should fail when binary vanishes')
  assert.ok(!String(caught.message).includes(root), 'error message must never contain local filesystem path')
})
