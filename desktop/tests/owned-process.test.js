// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const { spawn } = require('node:child_process')
const { once } = require('node:events')

test('clean-up stops the remembered process only, never another one with its number', { skip: process.platform === 'win32' }, async (t) => {
  const { ownedBy, stopOwned } = await import('../scripts/owned-process.mjs')
  const child = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'])
  t.after(() => child.kill('SIGKILL'))
  await once(child, 'spawn')
  assert.equal(ownedBy(child.pid, process.pid + 0.5), null, 'not started by us')
  const owned = ownedBy(child.pid, process.pid)
  assert.equal(owned.pid, child.pid)
  assert.equal(stopOwned({ ...owned, started: 'Thu Jan  1 00:00:00 1970' }), false)
  assert.equal(child.signalCode, null, 'still running')
  assert.equal(stopOwned(owned), true)
  await once(child, 'exit')
  assert.equal(stopOwned(owned), false, 'already gone')
})
