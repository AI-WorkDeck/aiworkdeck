// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { createOwnAiSwitch, describeOwnAi, rowNeeds } from '../../src/utils/ownAiSwitch.js'

const saved = (...names) => ({ ok: true, delivered: true, accounts: Object.fromEntries(names.map(name => [name, { saved: true }])) })
const later = () => { let done, fail; const promise = new Promise((resolve, reject) => { done = resolve; fail = reject }); return { promise, done, fail } }
function make({ local = saved('deepseek', 'claude'), remote = { active: 'deepseek', ready: true, accounts: {} }, setActive } = {}) {
  const box = { local, remote, timers: [], cleared: 0, sent: [] }
  box.accounts = createOwnAiSwitch({
    bridge: () => box.noBridge ? undefined : { status: async () => { if (box.local instanceof Error) throw box.local; return box.local } },
    getAccount: async () => { const value = await box.remote; if (value instanceof Error) throw value; return value },
    setActive: async provider => { box.sent.push(provider); return setActive ? setActive(provider) : { active: provider, ready: true, accounts: {} } },
    setTimer: fn => { box.timers.push(fn); return box.timers.length }, clearTimer: () => { box.cleared++ },
  })
  box.view = () => describeOwnAi(box.accounts.state)
  return box
}
const failure = status => Object.assign(new Error('x'), { status })

test('显示正在用的账户，菜单里只有官方和保存过的', async () => {
  const box = make(); await box.accounts.refresh()
  assert.equal(box.view().current.provider, 'deepseek')
  assert.deepEqual(box.view().rows.map(row => row.id), ['official', 'deepseek', 'claude'])
  assert.equal(box.view().broken, false)
})

test('一个都没接：不算接过，正在用官方', async () => {
  const box = make({ local: saved(), remote: { active: null, ready: true, accounts: {} } }); await box.accounts.refresh()
  assert.deepEqual([box.view().shown, box.view().connected, box.view().current.isOfficial], [true, false, true])
})

test('读不到正在用哪个时，绝不当成官方，并接着重试', async () => {
  const box = make({ remote: failure(500) }); box.accounts.use(); await new Promise(setImmediate)
  assert.equal(box.view().current, null)
  assert.equal(box.view().connected, true)
  assert.equal(box.view().rows.some(row => row.active), false)
  assert.equal(box.timers.length, 1)
  box.remote = { active: 'claude', ready: true, accounts: {} }; await box.timers[0]()
  assert.equal(box.view().current.provider, 'claude')
  assert.equal(box.timers.length, 1)
})

test('没人看着就不重试', async () => {
  const box = make({ remote: failure(500) }); await box.accounts.refresh()
  assert.equal(box.timers.length, 0)
})

test('选着的账户这一版不认识：要用户重选，不显示成官方', async () => {
  const box = make({ remote: { active: 'later-one', activeProblem: 'unknown_provider', ready: true, accounts: {} } }); await box.accounts.refresh()
  assert.deepEqual([box.view().current, box.view().broken, box.view().connected], [null, true, true])
})

test('选着的账户钥匙不在或读不出：标出来；桌面端这次没回话则不下这个结论', async () => {
  const box = make({ local: saved('claude') }); await box.accounts.refresh()
  assert.deepEqual([box.view().current.provider, box.view().broken], ['deepseek', true])
  box.local = { ok: true, accounts: { deepseek: { saved: true, problem: 'undecryptable' } } }; await box.accounts.refresh()
  assert.equal(box.view().broken, true)
  const silent = make({ local: new Error('没回话') }); await silent.accounts.refresh()
  assert.deepEqual([silent.view().current.provider, silent.view().broken], ['deepseek', false])
})

test('网页版、服务器版、非管理员都不显示', async () => {
  for (const status of [403, 404]) { const box = make({ remote: failure(status) }); await box.accounts.refresh(); assert.equal(box.view().shown, false) }
  const web = make(); web.noBridge = true; await web.accounts.refresh(); assert.equal(web.view().shown, false)
})

test('点了才换；官方按 null 送；正在换时再点不算', async () => {
  const gate = later(), box = make({ setActive: () => gate.promise }); await box.accounts.refresh()
  assert.deepEqual(box.sent, [])
  const first = box.accounts.pick(null)
  assert.equal(await box.accounts.pick('claude'), false)
  gate.done({ active: null, ready: true, accounts: {} })
  assert.equal(await first, true)
  assert.deepEqual(box.sent, [null])
  assert.equal(box.view().current.isOfficial, true)
})

test('换账户之前发出的读取晚到，不盖掉新选的', async () => {
  const box = make(); await box.accounts.refresh()
  const slow = later(); box.remote = slow.promise
  const reading = box.accounts.refresh()
  await box.accounts.pick('claude')
  slow.done({ active: 'deepseek', ready: true, accounts: {} }); await reading
  assert.equal(box.view().current.provider, 'claude')
})

test('没换成：抛出原因，仍显示原来的', async () => {
  const box = make({ setActive: async () => { throw Object.assign(new Error('x'), { reason: 'no_key' }) } }); await box.accounts.refresh()
  await assert.rejects(box.accounts.pick('claude'), { reason: 'no_key' })
  assert.equal(box.view().current.provider, 'deepseek')
  assert.equal(box.accounts.state.busy, false)
})

test('换之前还缺什么', () => {
  assert.equal(rowNeeds({ isOfficial: true }, false), '')
  assert.equal(rowNeeds({ provider: 'claude' }, true), '')
  assert.equal(rowNeeds({ provider: 'claude' }, false), 'wait')
  assert.equal(rowNeeds({ provider: 'claude', problem: 'undecryptable' }, true), 'fix')
  assert.equal(rowNeeds({ provider: 'custom', model: '' }, true), 'fix')
  assert.equal(rowNeeds({ provider: 'claude-plan', isPlan: true, signedIn: true, signingIn: false, problem: '' }, true), '')
  assert.equal(rowNeeds({ provider: 'claude-plan', isPlan: true, signedIn: false, signingIn: false, problem: 'signed_out' }, true), 'fix')
  assert.equal(rowNeeds({ provider: 'chatgpt-plan', isPlan: true, signedIn: false, signingIn: true, problem: '' }, true), 'wait')
})

test('按对话覆盖：套餐与密钥账户独立展示，对话 A 切换不影响全局或对话 B，未知/撤权保持 fail-closed', async () => {
  const box = make({
    local: {
      ok: true,
      delivered: true,
      accounts: { deepseek: { saved: true }, claude: { saved: true } },
      plans: {
        'chatgpt-plan': { program: 'ok', signedIn: true, email: 'alice@example.com' },
        'claude-plan': { program: 'ok', signedIn: false },
      },
    },
    remote: { active: null, ready: true, accounts: {} },
  })
  await box.accounts.refresh()

  // 全局仍为官方 AI，菜单含官方 + 已登录套餐 + 已保存密钥账户
  const globalView = describeOwnAi(box.accounts.state)
  assert.equal(globalView.isOfficial, true)
  assert.equal(globalView.isOwn, false)
  assert.deepEqual(globalView.rows.map(r => r.id), ['official', 'chatgpt-plan', 'deepseek', 'claude'])

  // 对话 A 绑定 DeepSeek → isOwn=true，不改全局
  const convA = describeOwnAi(box.accounts.state, { override: 'deepseek' })
  assert.equal(convA.current.provider, 'deepseek')
  assert.equal(convA.isOwn, true)
  assert.equal(convA.isOfficial, false)
  assert.equal(convA.broken, false)
  assert.equal(box.accounts.state.active, null)

  // 对话 B 显式绑定官方 AI（即使全局切成 claude 也保持官方）
  box.accounts.state.active = 'claude'
  const convB = describeOwnAi(box.accounts.state, { override: 'official' })
  assert.equal(convB.current.isOfficial, true)
  assert.equal(convB.isOfficial, true)
  assert.equal(convB.isOwn, false)
  assert.equal(convB.broken, false)

  // 对话 C 绑定已退出的 claude-plan → fail-closed 标红，绝不显示成官方
  const convC = describeOwnAi(box.accounts.state, { override: 'claude-plan', overrideProblem: 'signed_out' })
  assert.equal(convC.current.provider, 'claude-plan')
  assert.equal(convC.broken, true)
  assert.equal(convC.isOfficial, false)

  // 对话 D 绑定未来未知 provider → fail-closed 标红，绝不显示成官方
  const convD = describeOwnAi(box.accounts.state, { override: 'future-ai-x' })
  assert.equal(convD.current, null)
  assert.equal(convD.broken, true)
  assert.equal(convD.isOfficial, false)
})
