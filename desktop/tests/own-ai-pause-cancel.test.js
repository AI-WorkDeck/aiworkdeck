// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require('node:assert/strict')
const { test } = require('node:test')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const vm = require('node:vm')
const crypto = require('node:crypto')
const source = name => readFileSync(join(__dirname, '../main/own-ai', name + '.js'), 'utf8')
const manager = source('plan-sign-in')
const scope = ['function backendStateOf(', 'function blockIdentity(', 'async function suspend('].map(prefix => {
  const start = manager.indexOf(prefix)
  assert.ok(start >= 0)
  return manager.slice(start, manager.indexOf('\n  }', start) + 4)
}).join('\n')

function fixture(state, extra = {}) {
  const index = 'fake.profiles.json'
  const salt = crypto.randomUUID()
  const identity = crypto.createHash('sha256').update(JSON.stringify([salt, 'default', 'stub', 1])).digest('hex')
  const files = new Map([[index, JSON.stringify({
    ids: ['default'], selected: 'default', salt, identities: { default: identity },
    generations: { default: 1 }, revisions: { default: { state, value: 3, ...extra } },
  })]])
  let fail = false
  const fs = {
    readFileSync: key => files.get(key),
    lstatSync(key) {
      if (!files.has(key)) throw Object.assign(new Error(), { code: 'ENOENT' })
    },
    writeFileSync(key, data) {
      if (files.has(key)) throw new Error('exists')
      files.set(key, data)
    },
    renameSync(from, to) {
      if (fail) throw new Error('simulated replacement failure')
      files.set(to, files.get(from))
      files.delete(from)
    },
    rmSync: key => files.delete(key),
    unlinkSync: key => files.delete(key),
  }
  const load = vm.runInNewContext(source('plan-profiles') + '\nmodule.exports.planProfiles', {
    module: {}, require(name) {
      if (name === 'node:fs') return fs
      assert.equal(name, 'node:crypto')
      return crypto
    },
  })
  const slots = load('fake')
  const data = () => JSON.parse(files.get(index))
  return {
    slots, data, failWrites(value) { fail = value },
    blocked() {
      assert.equal(data().identities.default, identity)
      assert.equal(slots.hasIdentity(), true)
      assert.equal(slots.revision(undefined, 'ok'), undefined)
      assert.equal(slots.verify(undefined, 'stub'), false)
      assert.equal(load('fake').verify(undefined, 'stub'), false)
    },
    marked() { assert.ok(files.has(index + '.default.1.pausing')) },
  }
}

for (const provider of ['chatgpt-plan', 'claude-plan']) {
  for (const stop of ['cancel', 'dispose']) {
    test(provider + ' late matching receipt after ' + stop, async () => {
      const f = fixture('ok')
      const controller = new AbortController()
      const gate = Promise.withResolvers()
      let ticket
      const ctx = {
        disposed: false, profiles: { [provider]: f.slots }, fail: code => new Error(code),
        notifyStateChange(_, __, meta) { ticket = meta.ticket; return gate.promise },
      }
      const suspend = vm.runInNewContext(scope + '\nsuspend', ctx)
      const state = { program: 'ok', signedIn: true, authStatus: 'signed_in' }
      const job = suspend(provider, state, controller.signal)
      assert.ok(ticket.attempt)
      if (stop === 'cancel') controller.abort()
      else ctx.disposed = true
      gate.resolve({ ...ticket, confirmed: true })
      await assert.rejects(job, stop === 'cancel' ? /cancelled/ : /status_check_failed/)
      assert.equal(state.signedIn, false)
      f.blocked()
      f.marked()
      assert.equal(f.data().revisions.default.awaitingPause, ticket.attempt)
    })
  }
  for (const state of ['ok', 'outdated', 'signed_out']) {
    test(provider + ' failed suspension save from ' + state, () => {
      const f = fixture(state)
      f.failWrites(true)
      assert.equal(f.slots.beginSuspension(provider, state === 'ok' ? 'signed_out' : state), undefined)
      f.marked()
      f.blocked()
      f.failWrites(false)
      assert.equal(f.slots.verify(undefined, 'stub'), false)
      assert.equal(f.data().revisions.default.awaitingPause, undefined)
      f.marked()
    })
  }
  test(provider + ' failed replacement preserves the previous attempt and identity', () => {
    const f = fixture('outdated')
    const previous = f.slots.beginSuspension(provider, 'outdated')
    f.failWrites(true)
    assert.equal(f.slots.acknowledgeSuspension(previous, { ...previous, confirmed: true }), false)
    assert.equal(f.slots.beginSuspension(provider, 'signed_out'), undefined)
    f.failWrites(false)
    f.blocked()
    assert.equal(f.data().revisions.default.awaitingPause, previous.attempt)
    assert.equal(f.slots.acknowledgeSuspension(previous, { ...previous, confirmed: true }), false)
    f.marked()
  })
  test(provider + ' malformed pending attempts stay blocked', () => {
    for (const awaitingPause of [true, false, null, 0, {}, [], '', 'invalid', [crypto.randomUUID()]]) {
      const f = fixture('ok', { awaitingPause })
      assert.equal(f.slots.revision(), undefined)
      f.blocked()
      assert.equal(f.slots.beginSuspension(provider, 'signed_out'), undefined)
      assert.deepEqual(f.data().revisions.default.awaitingPause, awaitingPause)
    }
  })
}
