// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// M1 per-operation suspension receipt contract tests across plans-bridge, plan-sign-in, and plan-profiles.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const { createOwnAiPlansBridge, PLANS_ROUTE } = require('../main/own-ai/plans-bridge')
const { writeFakeProgram } = require('./_lib/fake-program')

const SCRATCH_ROOT = path.join(os.tmpdir(), 'awd-own-ai-m1-tests')

function makeTempDir(t) {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, 'm1-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

function makeFakeCodexScript() {
  return `
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
if (process.argv.includes('--version')) { console.log('codex-cli 0.177.4'); process.exit(0); }
const home = process.env.CODEX_HOME || process.cwd();
const stateFile = path.join(home, 'fake-codex-state.json');
const readState = () => { try { return JSON.parse(fs.readFileSync(stateFile, 'utf8')); } catch { return { signedIn: false }; } };
const writeState = (s) => fs.writeFileSync(stateFile, JSON.stringify(s));
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  let msg; try { msg = JSON.parse(line); } catch { return; }
  if (msg.method === 'initialize') {
    process.stdout.write(JSON.stringify({ id: msg.id, result: { serverInfo: { name: 'codex', version: '0.177.4' } } }) + '\\n');
  } else if (msg.method === 'account/read') {
    const st = readState();
    process.stdout.write(JSON.stringify({ id: msg.id, result: { account: st.signedIn ? { type: 'chatgpt', email: st.email, planType: 'plus' } : null } }) + '\\n');
  } else if (msg.method === 'account/login/start') {
    const loginId = 'login-' + Date.now();
    process.stdout.write(JSON.stringify({ id: msg.id, result: { loginId, authUrl: 'https://auth.openai.com/oauth/m1' } }) + '\\n');
    setTimeout(() => {
      const prev = readState();
      const count = (prev.count || 0) + 1;
      writeState({ signedIn: true, email: 'user' + count + '@m1.example', count });
      process.stdout.write(JSON.stringify({ method: 'account/login/completed', params: { loginId, success: true } }) + '\\n');
    }, 15);
  } else if (msg.method === 'account/logout') {
    const prev = readState();
    writeState({ signedIn: false, count: prev.count || 0 });
    process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + '\\n');
  }
});
`
}

function makeFakeClaudeScript() {
  return `
const fs = require('node:fs');
const path = require('node:path');
const args = process.argv.slice(2);
if (args.includes('--version')) { console.log('2.1.355 (Claude Code)'); process.exit(0); }
const home = process.env.CLAUDE_CONFIG_DIR || process.cwd();
const stateFile = path.join(home, 'fake-claude-state.json');
const readState = () => { try { return JSON.parse(fs.readFileSync(stateFile, 'utf8')); } catch { return { signedIn: false }; } };
const writeState = (s) => fs.writeFileSync(stateFile, JSON.stringify(s));
if (args[0] === 'auth' && args[1] === 'status') {
  const st = readState();
  if (st.signedIn) console.log(JSON.stringify({ loggedIn: true, authMethod: 'claudeai', apiProvider: 'firstParty', email: st.email, subscriptionType: 'pro' }));
  else console.log(JSON.stringify({ loggedIn: false }));
  process.exit(0);
}
if (args[0] === 'auth' && args[1] === 'login') {
  const prev = readState();
  const count = (prev.count || 0) + 1;
  writeState({ signedIn: true, email: 'claude' + count + '@m1.example', count });
  process.exit(0);
}
if (args[0] === 'auth' && args[1] === 'logout') {
  const prev = readState();
  writeState({ signedIn: false, count: prev.count || 0 });
  process.exit(0);
}
process.exit(1);
`
}

for (const [provider, cli, scriptFactory] of [
  ['chatgpt-plan', 'codex', makeFakeCodexScript],
  ['claude-plan', 'claude', makeFakeClaudeScript],
]) {
  test(`M1 bridge (${provider}): bare 204 or mismatched receipt blocks suspension; matching structured receipt unblocks sign-out and re-login`, async (t) => {
    const dir = makeTempDir(t)
    const bin = path.join(dir, 'bin')
    const homePath = path.join(dir, 'home')
    const dataDir = path.join(dir, 'data')
    fs.mkdirSync(bin, { recursive: true })
    fs.mkdirSync(homePath, { recursive: true })
    writeFakeProgram(path.join(bin, cli), scriptFactory())

    let mode = 'confirm'
    const puts = []
    const bridge = createOwnAiPlansBridge({
      dataDir,
      openExternal: () => {},
      signInOptions: {
        env: { PATH: bin },
        probeOptions: { homePath, pathEnv: bin, systemDirs: [], codexAppDirs: [] },
      },
      control: async (method, route, body) => {
        assert.equal(method, 'PUT')
        assert.equal(route, PLANS_ROUTE)
        puts.push(JSON.parse(JSON.stringify(body)))
        if (!body.suspension) return { status: 204, body: null }
        if (mode === 'bare-204') return { status: 204, body: null }
        if (mode === 'unreachable') return null
        if (mode === 'wrong-attempt') {
          return {
            status: 200,
            body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, attempt: '00000000-0000-4000-8000-000000000000', ackStatus: 'confirmed', confirmed: true } },
          }
        }
        if (mode === 'rejected') {
          return {
            status: 200,
            body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, ackStatus: 'rejected', confirmed: false } },
          }
        }
        return {
          status: 200,
          body: { suspensionReceipt: { ...body.suspension, id: body.suspension.profileId, ackStatus: 'confirmed', confirmed: true } },
        }
      },
    })
    t.after(() => bridge.dispose())

    // 1. Initial sign-in -> generation 1, stateRevision 1
    await bridge.planSignIn(provider, false)
    await bridge.waitForSignIn(provider)
    const afterLogin1 = puts.at(-1).plans[provider]
    assert.equal(afterLogin1.state, 'ok')
    assert.equal(afterLogin1.profileId, 'default')
    assert.equal(afterLogin1.loginGeneration, 1)
    assert.equal(afterLogin1.stateRevision, 1)

    const indexPath = afterLogin1.home + '.profiles.json'
    const pausingPath = indexPath + '.default.1.pausing'

    // 2. Bare 204, unreachable, wrong attempt, and rejected ackStatus must ALL fail closed on signOut
    for (const badMode of ['bare-204', 'unreachable', 'wrong-attempt', 'rejected']) {
      mode = badMode
      await assert.rejects(bridge.planSignOut(provider), { code: 'status_check_failed' })
      assert.equal(fs.existsSync(pausingPath), true, `pausing intent must survive after ${badMode}`)
      const disk = JSON.parse(fs.readFileSync(indexPath, 'utf8'))
      assert.ok(disk.identities.default, `identity must not be cleared after ${badMode}`)
      assert.ok(disk.revisions.default.awaitingPause, `awaitingPause must remain set after ${badMode}`)
    }

    // 3. Matching structured receipt confirms suspension, clears identity & .pausing, completes sign-out
    mode = 'confirm'
    await bridge.planSignOut(provider)
    assert.equal(fs.existsSync(pausingPath), false, 'pausing intent removed after confirmed receipt')
    const afterSignOut = JSON.parse(fs.readFileSync(indexPath, 'utf8'))
    assert.equal(afterSignOut.identities.default, undefined)
    assert.equal(afterSignOut.revisions.default.awaitingPause, undefined)
    assert.equal(afterSignOut.revisions.default.state, 'signed_out')

    // 4. Re-login on same slot advances loginGeneration to 2, stateRevision resets to 1
    await bridge.planSignIn(provider, false)
    await bridge.waitForSignIn(provider)
    const afterLogin2 = puts.at(-1).plans[provider]
    assert.equal(afterLogin2.state, 'ok')
    assert.equal(afterLogin2.profileId, 'default')
    assert.equal(afterLogin2.loginGeneration, 2)
    assert.equal(afterLogin2.stateRevision, 1)
    assert.deepEqual(puts.at(-1).restart, [provider])
  })
}
