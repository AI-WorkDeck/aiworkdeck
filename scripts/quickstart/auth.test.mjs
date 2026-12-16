// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { authenticate } from './auth.mjs'

test('quickstart authenticates, preserves the account on rerun and fails closed on a mismatch', async t => {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'awd-quickstart-auth-'))
  t.after(() => fs.rm(directory, { recursive: true, force: true }))
  let account, registrations = 0, mismatched = false
  const server = http.createServer(async (req, res) => {
    let raw = ''; for await (const chunk of req) raw += chunk
    const input = JSON.parse(raw)
    res.setHeader('Content-Type', 'application/json')
    if (req.url.endsWith('/register') && !account) { account = input; registrations++ }
    const ok = !mismatched && account?.username === input.username && account?.password === input.password
    res.end(JSON.stringify(ok ? { code: 0, data: { sessionId: 'synthetic-session', user: { username: account.username } } } : { code: 1 }))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const base = `http://127.0.0.1:${server.address().port}`
  const first = await authenticate(base, directory)
  assert.equal(first.sessionId, 'synthetic-session')
  assert.equal((await fs.stat(directory)).mode & 0o777, 0o700)
  for (const name of ['account.json', 'session.json']) assert.equal((await fs.stat(path.join(directory, name))).mode & 0o777, 0o600)
  const before = await fs.readFile(path.join(directory, 'account.json'))
  await authenticate(base, directory)
  assert.equal(registrations, 1)
  assert.ok(before.equals(await fs.readFile(path.join(directory, 'account.json'))))
  mismatched = true
  await assert.rejects(authenticate(base, directory), /preserved/)
  assert.ok(before.equals(await fs.readFile(path.join(directory, 'account.json'))))
  await fs.chmod(path.join(directory, 'account.json'), 0o644)
  await assert.rejects(authenticate(base, directory), /0600/)
})


test('database and admin credentials are random, private, quiet and stable on rerun', async t => {
  const { spawnSync } = await import('node:child_process')
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'awd-quickstart-secrets-'))
  t.after(() => fs.rm(directory, { recursive: true, force: true }))
  const run = () => spawnSync(process.execPath, ['scripts/quickstart/auth.mjs', '--prepare-database'], {
    env: { ...process.env, AWD_QUICKSTART_STATE: directory }, encoding: 'utf8'
  })
  const first = run(); assert.equal(first.status, 0); assert.equal(first.stdout, ''); assert.equal(first.stderr, '')
  const before = new Map()
  for (const name of ['database.env', 'admin.env']) {
    const file = path.join(directory, name)
    assert.equal((await fs.stat(file)).mode & 0o777, 0o600)
    const value = await fs.readFile(file, 'utf8'); assert.ok(/^[A-Z_]+=[a-f0-9]{64}\n$/.test(value)); before.set(name, value)
  }
  assert.notEqual(before.get('database.env').split('=')[1] === before.get('admin.env').split('=')[1], true)
  assert.equal(run().status, 0)
  for (const [name, value] of before) assert.ok((await fs.readFile(path.join(directory, name), 'utf8')) === value)
})
