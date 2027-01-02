// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require('node:assert/strict')
const { test } = require('node:test')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const vm = require('node:vm')
const crypto = require('node:crypto')

const source = name => readFileSync(join(__dirname, '../main/own-ai', name + '.js'), 'utf8')
const profileSource = source('plan-profiles')
const manager = source('plan-sign-in')
const functions = ['backendStateOf', 'blockIdentity', 'suspend'].map(name => {
  const start = manager.indexOf('function ' + name + '(')
  assert.ok(start > 0)
  return (name === 'suspend' ? 'async ' : '') + manager.slice(start, manager.indexOf('\n  }', start) + 4)
}).join('\n')

function fixture(provider) {
  const salt = crypto.randomUUID()
  const other = crypto.randomUUID()
  const ids = ['default', other]
  const fields = fn => Object.fromEntries(ids.map(id => [id, fn(id)]))
  const index = 'mock.profiles.json'
  const files = new Map([[index, JSON.stringify({
    ids, selected: 'default', salt, generations: fields(() => 1),
    identities: fields(id => crypto.createHash('sha256').update(JSON.stringify([salt, id, 'stub', 1])).digest('hex')),
    revisions: fields(id => ({ state: 'ok', value: id === other ? 1 : 3 })),
  })]])
  const fs = {
    readFileSync: key => files.get(key),
    lstatSync(key) {
      if (!files.has(key)) throw Object.assign(new Error(), { code: 'ENOENT' })
    },
    writeFileSync(key, value, options) {
      if (options.flag === 'wx' && files.has(key)) throw new Error('exists')
      files.set(key, value)
    },
    renameSync(from, to) { files.set(to, files.get(from)); files.delete(from) },
    rmSync: key => files.delete(key),
    unlinkSync: key => files.delete(key),
  }
  const load = vm.runInNewContext(profileSource + '\nmodule.exports.planProfiles', {
    module: {}, require(name) {
      if (name === 'node:fs') return fs
      assert.equal(name, 'node:crypto')
      return crypto
    },
  })
  const slots = load('mock')
  const state = { program: 'ok', signedIn: true, authStatus: 'signed_in' }
  const suspend = notifyStateChange => vm.runInNewContext(functions + '\nsuspend', {
    profiles: { [provider]: slots }, disposed: false, notifyStateChange, fail: message => new Error(message),
  })(provider, state)
  function check(pending) {
    const entry = JSON.parse(files.get(index)).revisions.default
    assert.equal(entry.state, 'signed_out')
    assert.equal(entry.value, 4)
    assert.equal(Boolean(entry.awaitingPause), pending)
    assert.equal(files.has(index + '.default.1.pausing'), pending)
    assert.equal(state.signedIn, false)
    assert.equal(slots.verify(undefined, 'stub'), false)
    assert.equal(load('mock').verify(undefined, 'stub'), false)
    assert.ok(slots.verify(other, 'stub'))
    assert.equal(slots.revision(other), 1)
  }
  return { suspend, check, other }
}

for (const provider of ['chatgpt-plan', 'claude-plan']) {
  test(provider + ' keeps the pause until this exact attempt is acknowledged', async () => {
    const { suspend, check, other } = fixture(provider)
    let old
    for (const reply of [undefined, true, { status: 204 }, { status: 503 }]) {
      await assert.rejects(suspend((_, __, { ticket }) => {
        old = ticket
        return reply
      }), /status_check_failed/)
      check(true)
    }
    for (const change of [{ provider: 'wrong' }, { id: other }, { loginGeneration: 2 },
      { stateRevision: 3 }, { state: 'ok' }, { attempt: old.attempt }, { confirmed: false }]) {
      await assert.rejects(suspend((_, __, { ticket }) => ({ ...ticket, confirmed: true, ...change })), /status_check_failed/)
      check(true)
    }
    const gate = Promise.withResolvers()
    let current
    const action = suspend((_, __, { ticket }) => {
      current = ticket
      return gate.promise
    })
    await Promise.resolve()
    check(true)
    gate.resolve({ ...current, confirmed: true })
    await action
    check(false)
  })
}
