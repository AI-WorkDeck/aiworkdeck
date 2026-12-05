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

/** The three clients this bridge is documented for, with the `clientInfo.name` each sends in `initialize`. */
const CLIENTS = [
  { label: 'Windsurf', clientInfo: { name: 'windsurf', version: '2.0.0' } },
  { label: 'Zed', clientInfo: { name: 'Zed', version: '0.210.0' } },
  { label: 'Cline', clientInfo: { name: 'Cline', version: '3.30.0' } },
]

const PROPOSE = {
  fileId: 42,
  baseVersion: '1730000000-7f3a',
  edits: [{ find: 'within seven days', replace: 'within fifteen days', reason: 'payment terms' }],
}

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

test('missing token exits 2 without touching the network', async () => {
  const env = { ...process.env }
  delete env.AWD_MCP_TOKEN
  const child = spawn(process.execPath, [BRIDGE], { env })
  child.stdin.end()
  assert.equal(await new Promise((r) => child.on('close', r)), 2)
})

test('Windsurf, Zed and Cline: initialize clientInfo.name signs every later request, propose_revision passes through', async () => {
  for (const { label, clientInfo } of CLIENTS) {
    const seen = []
    const state = { client: null }
    const stub = async (url, init) => {
      seen.push(init)
      const msg = JSON.parse(init.body)
      if (msg.id === undefined) return { status: 202, text: async () => '' }
      return { status: 200, text: async () => JSON.stringify({ jsonrpc: '2.0', id: msg.id, result: { echo: msg.method } }) }
    }
    const init = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo } })
    const reply = await forward(init, { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl: stub })
    assert.equal(reply.result.echo, 'initialize', label)
    assert.equal(seen[0].headers['User-Agent'], clientInfo.name + '/bridge', label)
    assert.equal(await forward(JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }), { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl: stub }), null, label)
    const call = JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'propose_revision', arguments: PROPOSE } })
    const queued = await forward(call, { url: DEFAULT_URL, token: 'awdm_x', state, fetchImpl: stub })
    assert.equal(queued.result.echo, 'tools/call', label)
    // The notification carries the client name too, and the proposal body reaches the server untouched.
    assert.equal(seen[2].headers['User-Agent'], clientInfo.name + '/bridge', label)
    assert.deepEqual(JSON.parse(seen[2].body), JSON.parse(call), label)
  }
})

test('stdio end to end per client: initialize → propose_revision round-trip against a stub /mcp', async () => {
  const bodies = []
  const server = http.createServer((req, res) => {
    let data = ''
    req.on('data', (c) => { data += c })
    req.on('end', () => {
      const msg = JSON.parse(data)
      bodies.push({ ua: req.headers['user-agent'], body: msg })
      if (msg.id === undefined) { res.writeHead(202); res.end(); return }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      if (msg.method === 'tools/call') {
        res.end(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result: { content: [{ type: 'text', text: 'Queued for review' }], isError: false } }))
        return
      }
      res.end(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result: { protocolVersion: '2025-06-18' } }))
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const url = 'http://127.0.0.1:' + server.address().port + '/mcp'
  try {
    for (const { label, clientInfo } of CLIENTS) {
      bodies.length = 0
      const child = spawn(process.execPath, [BRIDGE], { env: { ...process.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: url } })
      let stdout = ''
      child.stdout.on('data', (c) => { stdout += c })
      child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo } }) + '\n')
      child.stdin.write(JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }) + '\n')
      child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'propose_revision', arguments: PROPOSE } }) + '\n')
      child.stdin.end()
      const code = await new Promise((r) => child.on('close', r))
      const replies = stdout.trim().split('\n').map((l) => JSON.parse(l))
      assert.equal(code, 0, label + ': the bridge exits 0 when stdin closes')
      assert.deepEqual(replies.map((l) => l.id), [1, 2], label)
      assert.equal(replies[1].result.content[0].text, 'Queued for review', label)
      assert.deepEqual(bodies.map((b) => b.ua), [1, 2, 3].map(() => clientInfo.name + '/bridge'), label)
      assert.deepEqual(bodies[2].body.params, { name: 'propose_revision', arguments: PROPOSE }, label)
    }
  } finally {
    server.close()
  }})
