// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// node --test tools/mcp-stdio-bridge/bridge.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { endpointFrom, clientNameOf, forward, DEFAULT_URL } from './bridge.mjs'

const BRIDGE = fileURLToPath(new URL('./bridge.mjs', import.meta.url))

test('endpoint: loopback http only, so the token never leaves the machine', () => {
  assert.equal(endpointFrom({}), DEFAULT_URL)
  assert.equal(endpointFrom({ AWD_MCP_URL: 'http://localhost:5369/mcp' }), 'http://localhost:5369/mcp')
  assert.throws(() => endpointFrom({ AWD_MCP_URL: 'http://example.com/mcp' }))
  assert.throws(() => endpointFrom({ AWD_MCP_URL: 'https://127.0.0.1/mcp' }))
  assert.throws(() => endpointFrom({ AWD_MCP_URL: 'http://127.0.0.1.evil.example/mcp' }))
})

test('client name comes from initialize clientInfo and is sanitized', () => {
  assert.equal(clientNameOf({ method: 'initialize', params: { clientInfo: { name: 'cursor-vscode' } } }), 'cursor-vscode')
  assert.equal(clientNameOf({ method: 'initialize', params: { clientInfo: { name: 'Claude <Desktop>' } } }), 'ClaudeDesktop')
  assert.equal(clientNameOf({ method: 'tools/list' }), null)
})

test('forward: token header, client UA, 202 → nothing, errors become JSON-RPC errors for requests only', async () => {
  const seen = []
  const reply = (status, body) => async (url, init) => { seen.push(init); return { status, text: async () => body } }
  const state = { client: null }
  const init = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { clientInfo: { name: 'cursor' } } })
  const out = await forward(init, { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl: reply(200, '{"jsonrpc":"2.0","id":1,"result":{}}') })
  assert.deepEqual(out, { jsonrpc: '2.0', id: 1, result: {} })
  assert.equal(seen[0].headers.Authorization, 'Bearer awdm_x')
  assert.equal(seen[0].headers['User-Agent'], 'cursor/bridge')
  assert.equal(seen[0].headers.Origin, undefined)
  assert.equal(await forward('{"jsonrpc":"2.0","method":"notifications/initialized"}', { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl: reply(202, '') }), null)
  assert.equal(seen[1].headers['User-Agent'], 'cursor/bridge')
  const denied = await forward('{"jsonrpc":"2.0","id":2,"method":"ping"}', { url: DEFAULT_URL, token: 'bad', state, fetchImpl: reply(401, '') })
  assert.equal(denied.error.code, -32001)
  const off = await forward('{"jsonrpc":"2.0","id":3,"method":"ping"}', { url: DEFAULT_URL, token: 'x', state, fetchImpl: reply(404, '') })
  assert.equal(off.error.code, -32002)
  const down = await forward('{"jsonrpc":"2.0","id":4,"method":"ping"}', { url: DEFAULT_URL, token: 'x', state, fetchImpl: async () => { throw new Error('ECONNREFUSED') } })
  assert.equal(down.error.code, -32000)
  assert.equal(await forward('{"jsonrpc":"2.0","method":"notifications/x"}', { url: DEFAULT_URL, token: 'x', state, fetchImpl: async () => { throw new Error('down') } }), null)
  assert.equal((await forward('not json', { url: DEFAULT_URL, token: 'x', state })).error.code, -32700)
})

test('stdio end to end against a stub /mcp: one JSON line out per request, in order', async () => {
  const bodies = []
  const server = http.createServer((req, res) => {
    let data = ''
    req.on('data', (c) => { data += c })
    req.on('end', () => {
      bodies.push({ auth: req.headers.authorization, ua: req.headers['user-agent'], origin: req.headers.origin })
      const msg = JSON.parse(data)
      if (msg.id === undefined) { res.writeHead(202); res.end(); return }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result: { echo: msg.method } }))
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const url = 'http://127.0.0.1:' + server.address().port + '/mcp'
  try {
    const child = spawn(process.execPath, [BRIDGE], { env: { ...process.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: url } })
    let stdout = ''
    child.stdout.on('data', (c) => { stdout += c })
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { clientInfo: { name: 'cursor' } } }) + '\n')
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }) + '\n')
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/list' }) + '\n')
    child.stdin.end()
    const code = await new Promise((r) => child.on('close', r))
    assert.equal(code, 0)
    const lines = stdout.trim().split('\n').map((l) => JSON.parse(l))
    assert.deepEqual(lines.map((l) => [l.id, l.result.echo]), [[1, 'initialize'], [2, 'tools/list']])
    assert.equal(bodies.length, 3)
    assert.ok(bodies.every((b) => b.auth === 'Bearer awdm_t' && b.ua === 'cursor/bridge' && b.origin === undefined))
  } finally {
    server.close()
  }
})

// The names the clients documented in docs/mcp-server.md actually send in `initialize`, verified against each
// client's own source (Zed: zed-industries/zed crates/context_server; Cline VS Code extension: cline/cline
// McpHub.ts; Continue: continuedev/continue MCPConnection.ts; Windsurf is closed-source and reports "windsurf").
// The sanitized name becomes the User-Agent prefix, which is what signs the client's proposals server-side.
test('client names the documented clients send survive sanitization', () => {
  const sends = (name) => clientNameOf({ method: 'initialize', params: { clientInfo: { name } } })
  assert.equal(sends('Zed'), 'Zed')
  assert.equal(sends('Cline'), 'Cline')
  assert.equal(sends('windsurf'), 'windsurf')
  assert.equal(sends('continue-client'), 'continue-client')
  // Cline's newer @cline/core SDK self-reports by package name; @ and / are stripped by the sanitizer.
  assert.equal(sends('@cline/core'), 'clinecore')
})

test('forward: initialize handshake + propose_revision round-trip per documented client', async () => {
  for (const name of ['Zed', 'Cline', 'windsurf', 'continue-client']) {
    const seen = []
    const fetchImpl = async (url, init) => {
      seen.push(init)
      const msg = JSON.parse(init.body)
      const result = msg.method === 'propose_revision' ? { proposalId: 'p1', queued: 1 } : {}
      return { status: 200, text: async () => JSON.stringify({ jsonrpc: '2.0', id: msg.id, result }) }
    }
    const state = { client: null }
    const init = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name, version: '1' } } })
    await forward(init, { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl })
    assert.equal(state.client, name)
    const propose = JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'propose_revision', params: { fileId: 'f1', baseVersion: 3, edits: [{ find: 'foo', replace: 'bar', reason: 'smoke test' }] } })
    const out = await forward(propose, { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl })
    assert.deepEqual(out, { jsonrpc: '2.0', id: 2, result: { proposalId: 'p1', queued: 1 } })
    assert.deepEqual(seen.map((s) => s.headers['User-Agent']), [name + '/bridge', name + '/bridge'])
    assert.equal(JSON.parse(seen[1].body).method, 'propose_revision')
  }
})

test('stdio end to end: Zed handshake and propose_revision against a stub /mcp', async () => {
  const bodies = []
  const server = http.createServer((req, res) => {
    let data = ''
    req.on('data', (c) => { data += c })
    req.on('end', () => {
      bodies.push({ ua: req.headers['user-agent'], msg: JSON.parse(data) })
      const msg = JSON.parse(data)
      if (msg.id === undefined) { res.writeHead(202); res.end(); return }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      const result = msg.method === 'propose_revision' ? { proposalId: 'p9', queued: 1 } : { echo: msg.method }
      res.end(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result }))
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const url = 'http://127.0.0.1:' + server.address().port + '/mcp'
  try {
    const child = spawn(process.execPath, [BRIDGE], { env: { ...process.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: url } })
    let stdout = ''
    child.stdout.on('data', (c) => { stdout += c })
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { clientInfo: { name: 'Zed' } } }) + '\n')
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }) + '\n')
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'propose_revision', params: { fileId: 'f1', baseVersion: 1, edits: [{ find: 'a', replace: 'b', reason: 'smoke test' }] } }) + '\n')
    child.stdin.end()
    const code = await new Promise((r) => child.on('close', r))
    assert.equal(code, 0)
    const lines = stdout.trim().split('\n').map((l) => JSON.parse(l))
    assert.deepEqual(lines.map((l) => l.id), [1, 2])
    assert.deepEqual(lines[1].result, { proposalId: 'p9', queued: 1 })
    assert.equal(bodies.length, 3)
    assert.ok(bodies.every((b) => b.ua === 'Zed/bridge'))
    assert.equal(bodies[2].msg.params.edits[0].find, 'a')
  } finally {
    server.close()
  }
})

test('missing token exits 2 without touching the network', async () => {
  const env = { ...process.env }
  delete env.AWD_MCP_TOKEN
  const child = spawn(process.execPath, [BRIDGE], { env })
  child.stdin.end()
  assert.equal(await new Promise((r) => child.on('close', r)), 2)
})
