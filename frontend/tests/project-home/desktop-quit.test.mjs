// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { createDesktopQuitGuard, registerQuitSave, unregisterQuitSave, flushQuitWorkbenches } from '../../src/utils/desktopQuitGuard.js'

function setup(overrides = {}) {
  const calls = []
  const guard = createDesktopQuitGuard({
    prepare: async () => { calls.push('pause'); return { ready: true } },
    abort: async () => calls.push('abort'),
    flush: async () => { calls.push('save'); return { failed: 0 } },
    progress: stage => calls.push(stage),
    errorText: key => key,
    wait: async () => {},
    ...overrides,
  })
  return { guard, calls }
}

test('quit pauses AI before saving, then acknowledges only confirmed saves', async () => {
  const { guard, calls } = setup()
  assert.deepEqual(await guard.prepare(), { ok: true })
  assert.deepEqual(calls, ['pausing', 'pause', 'saving', 'save'])
})

test('a failed save aborts suspension and rejects quitting', async () => {
  const { guard, calls } = setup({ flush: async () => ({ failed: 1 }) })
  assert.equal((await guard.prepare()).ok, false)
  assert.ok(calls.includes('abort'))
})

test('cancellation during an in-flight prepare cannot subsequently save or acknowledge', async () => {
  let finish
  const { guard, calls } = setup({ prepare: () => new Promise(resolve => { finish = resolve }) })
  const pending = guard.prepare()
  while (!finish) await Promise.resolve()
  await guard.cancel()
  finish({ ready: true })
  assert.equal((await pending).ok, false)
  assert.ok(!calls.includes('save'))
  assert.equal(calls.filter(c => c === 'abort').length, 1)
})

test('a task left paused after abort is disclosed instead of claiming it resumed', async () => {
  const { guard } = setup({ flush: async () => ({ failed: 1 }), abort: async () => ({ paused: 1 }) })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailed\nrecoveryPending' })
})

test('an unavailable abort endpoint leaves quit blocked and discloses uncertain recovery', async () => {
  const { guard } = setup({ flush: async () => ({ failed: 1 }), abort: async () => { throw new Error('offline') } })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailed\nrecoveryPending' })
})

test('unsafe tool boundary is polled, never treated as ready', async () => {
  let count = 0
  const { guard, calls } = setup({ prepare: async () => ({ ready: ++count === 3 }) })
  assert.equal((await guard.prepare()).ok, true)
  assert.equal(count, 3)
  assert.equal(calls.filter(c => c === 'save').length, 1)
})

test('a stalled task reaches the deadline and leaves the app open', async () => {
  let clock = 0
  const { guard, calls } = setup({ prepare: async () => ({ ready: false }), now: () => clock++, timeoutMs: 2 })
  assert.equal((await guard.prepare()).ok, false)
  assert.ok(calls.includes('abort'))
  assert.ok(!calls.includes('save'))
})

test('quit saves before asking and excludes a long user choice from the save deadline', async () => {
  let clock = 0
  const { guard, calls } = setup({ now: () => clock, confirm: async () => { calls.push('choose'); clock += 300000; return true } })
  assert.deepEqual(await guard.prepare(), { ok: true })
  assert.deepEqual(calls, ['pausing', 'pause', 'saving', 'save', 'confirming', 'choose', 'saving', 'save'])
})

test('declining the leave confirmation resumes AI and never acknowledges exit', async () => {
  const { guard, calls } = setup({ confirm: async () => false })
  assert.deepEqual(await guard.prepare(), { ok: false, cancelled: true, error: 'cancelled' })
  assert.equal(calls.filter(x => x === 'save').length, 1)
  assert.equal(calls.filter(x => x === 'abort').length, 1)
})

test('native cancellation during the choice rejects a late confirmation', async () => {
  let choose, isCurrent
  const { guard, calls } = setup({ confirm: context => { isCurrent = context.isCurrent; return new Promise(resolve => { choose = resolve }) } })
  const pending = guard.prepare()
  while (!choose) await Promise.resolve()
  assert.equal(isCurrent(), true)
  await guard.cancel()
  assert.equal(isCurrent(), false, 'pending confirmation must not submit after native cancellation')
  choose(true)
  assert.equal((await pending).ok, false)
  assert.equal(calls.filter(x => x === 'save').length, 1)
  assert.equal(calls.filter(x => x === 'abort').length, 1)
})

test('a failed final save after confirmation resumes AI and blocks exit', async () => {
  let saves = 0
  const { guard, calls } = setup({ flush: async () => ({ failed: ++saves === 2 ? 1 : 0 }), confirm: async () => true })
  assert.equal((await guard.prepare()).ok, false)
  assert.equal(saves, 2)
  assert.ok(calls.includes('abort'))
})

test('a rejected native stage cannot open the choice or acknowledge exit', async () => {
  let asked = false
  const { guard } = setup({ progress: stage => stage !== 'confirming', confirm: async () => { asked = true; return true } })
  assert.equal((await guard.prepare()).ok, false)
  assert.equal(asked, false)
})

test('registered workbench saves are removed on unregister', async t => {
  const owner = {}, calls = []
  t.after(() => unregisterQuitSave(owner))
  registerQuitSave(owner, async () => { calls.push('save'); return { failed: 0 } })
  assert.deepEqual(await flushQuitWorkbenches(), { failed: 0 })
  assert.deepEqual(calls, ['save'])
  unregisterQuitSave(owner)
  assert.deepEqual(await flushQuitWorkbenches(), { failed: 0 })
  assert.deepEqual(calls, ['save'])
})

test('the quit message names what was not saved: documents, matter details, or both', async t => {
  const documents = {}, matter = {}
  t.after(() => { unregisterQuitSave(documents); unregisterQuitSave(matter) })
  const say = async (docs, details) => {
    registerQuitSave(documents, async () => ({ failed: docs }))
    registerQuitSave(matter, async () => ({ failed: details }), { profile: true })
    return (await setup({ flush: flushQuitWorkbenches }).guard.prepare()).error
  }
  assert.equal(await say(1, 0), 'saveFailed')
  assert.equal(await say(0, 1), 'saveFailedProfile')
  assert.equal(await say(0, 2), 'saveFailedProfile')
  assert.equal(await say(2, 1), 'saveFailedBoth')
  assert.equal(await say(0, 0), undefined)
  // the second save, after the user confirmed, uses the same wording
  let saves = 0
  const late = setup({ flush: async () => (++saves === 2 ? { failed: 1, profile: 1 } : { failed: 0 }), confirm: async () => true })
  assert.equal((await late.guard.prepare()).error, 'saveFailedProfile')
  // a save that throws counts as its own kind
  registerQuitSave(documents, async () => ({ failed: 0 }))
  registerQuitSave(matter, async () => { throw new Error('x') }, { profile: true })
  assert.equal((await setup({ flush: flushQuitWorkbenches }).guard.prepare()).error, 'saveFailedProfile')
})

test('quitting while every unsaved document is fully in a copy says so; one that is not makes it a failed save', async t => {
  const one = {}, two = {}
  t.after(() => { unregisterQuitSave(one); unregisterQuitSave(two) })
  const say = async (a, b) => {
    registerQuitSave(one, async () => a); registerQuitSave(two, async () => b)
    return (await setup({ flush: flushQuitWorkbenches }).guard.prepare()).error
  }
  assert.equal(await say({ failed: 1, copyOnly: true }, { failed: 0 }), 'copyOnly')
  assert.equal(await say({ failed: 1, copyOnly: true }, { failed: 1 }), 'saveFailed')
})

test('all 20 languages carry the three wordings, each different', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const load = async name => (await import(new URL(`${locale}/${name}.js`, dir).href)).default.quitErrors
    const q = { ...await load('admin'), ...await load('projects') }
    assert.ok(q.saveFailed && q.saveFailedProfile && q.saveFailedBoth, locale)
    assert.equal(new Set([q.saveFailed, q.saveFailedProfile, q.saveFailedBoth]).size, 3, locale)
  }
})

// dev-board#2946：只有案件信息没存上时，弹窗只说案件信息；没有未恢复的任务时，不说任务那一句
test('#2946 service stopped: names the matter details only and says nothing about tasks', async () => {
  const offline = () => { throw { errMsg: 'request:fail net::ERR_CONNECTION_REFUSED' } }
  const { guard, calls } = setup({ prepare: async () => offline(), abort: async () => offline(),
    flush: async () => { calls.push('save'); return { failed: 1, profile: 1 } } })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailedProfile' })
  assert.ok(calls.includes('save'), 'what was not saved is still checked while the service is down')
})

test('#2946 409 conflict: names the matter details only and says nothing about tasks', async () => {
  const { guard } = setup({ flush: async () => ({ failed: 1, profile: 1 }), abort: async () => ({ paused: 0 }) })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailedProfile' })
})

test('#2946 a pause that never reached the service does not claim a task is waiting to resume', async () => {
  const offline = () => { throw { errMsg: 'request:fail' } }
  const { guard } = setup({ prepare: async () => offline(), abort: async () => offline(),
    flush: async () => ({ failed: 1 }) })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailed' })
})

test('#2946 service stopped with everything saved: the window can close', async () => {
  const offline = () => { throw { errMsg: 'request:fail' } }
  const { guard } = setup({ prepare: async () => offline(), abort: async () => offline() })
  assert.deepEqual(await guard.prepare(), { ok: true })
})

test('#2946 a timed-out pause is not mistaken for a stopped service', async () => {
  const { guard, calls } = setup({ prepare: async () => { throw { errMsg: 'request:fail timeout' } } })
  assert.equal((await guard.prepare()).ok, false)
  assert.ok(!calls.includes('save'))
})

// dev-board#2946 第二轮：服务回报了计数且都为 0，撤销接口又不通，也不说「有任务等恢复」
test('#2946 nothing running or suspended, abort unreachable: does not claim a task is waiting to resume', async () => {
  const { guard } = setup({ prepare: async () => ({ ready: true, running: 0, suspended: 0 }),
    flush: async () => ({ failed: 1 }), abort: async () => { throw new Error('offline') } })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailed' })
})

test('#2946 a task suspended, abort unreachable: still discloses the uncertain recovery', async () => {
  const { guard } = setup({ prepare: async () => ({ ready: true, running: 0, suspended: 1 }),
    flush: async () => ({ failed: 1 }), abort: async () => { throw new Error('offline') } })
  assert.deepEqual(await guard.prepare(), { ok: false, error: 'saveFailed\nrecoveryPending' })
})
