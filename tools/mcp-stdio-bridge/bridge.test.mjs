// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// node --test tools/mcp-stdio-bridge/bridge.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { mkdtempSync, symlinkSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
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

test('missing token exits 2 without touching the network', async () => {
  const env = { ...process.env }
  delete env.AWD_MCP_TOKEN
  const child = spawn(process.execPath, [BRIDGE], { env })
  child.stdin.end()
  assert.equal(await new Promise((r) => child.on('close', r)), 2)
})

// Stub /mcp that records what the server would see (headers + parsed body) and answers propose_revision like the real one.
async function withStub(fn) {
  const seen = []
  const server = http.createServer((req, res) => {
    let data = ''
    req.on('data', (c) => { data += c })
    req.on('end', () => {
      const body = JSON.parse(data)
      seen.push({ auth: req.headers.authorization, ua: req.headers['user-agent'], body })
      if (body.id === undefined) { res.writeHead(202); res.end(); return }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      if (body.method === 'tools/call' && body.params.name === 'propose_revision') {
        res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { content: [{ type: 'text', text: 'Queued 1 edit for review (proposal p-1)' }], isError: false } }))
      } else {
        res.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: {} }))
      }
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  try {
    await fn('http://127.0.0.1:' + server.address().port + '/mcp', seen)
  } finally {
    server.close()
  }
}

async function runBridge(url, lines) {
  const child = spawn(process.execPath, [BRIDGE], { env: { ...process.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: url } })
  let stdout = ''
  child.stdout.on('data', (c) => { stdout += c })
  for (const l of lines) child.stdin.write(JSON.stringify(l) + '\n')
  child.stdin.end()
  assert.equal(await new Promise((r) => child.on('close', r)), 0)
  return stdout.trim().split('\n').map((l) => JSON.parse(l))
}

test('initialize clientInfo.name reaches the server as the author attribution on every later call', async () => {
  await withStub(async (url, seen) => {
    await runBridge(url, [
      { jsonrpc: '2.0', id: 1, method: 'initialize', params: { clientInfo: { name: 'Claude Code', version: '2' } } },
      { jsonrpc: '2.0', method: 'notifications/initialized' },
      { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'list_projects', arguments: {} } },
      { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'propose_revision', arguments: {} } },
    ])
    // Sanitized (space dropped), and sticky: the server only sees clientInfo once, yet every call is signed.
    assert.deepEqual(seen.map((s) => s.ua), ['ClaudeCode/bridge', 'ClaudeCode/bridge', 'ClaudeCode/bridge', 'ClaudeCode/bridge'])
    assert.equal(seen[0].body.params.clientInfo.name, 'Claude Code')
  })
})

test('propose_revision round trip: request reaches the server unchanged, reply returns to the stdio client', async () => {
  await withStub(async (url, seen) => {
    const args = { fileId: 'f-7', baseVersion: 'v3', edits: [{ find: 'the Seller', replace: 'Seller', reason: 'defined term' }] }
    const out = await runBridge(url, [
      { jsonrpc: '2.0', id: 1, method: 'initialize', params: { clientInfo: { name: 'zed' } } },
      { jsonrpc: '2.0', id: 9, method: 'tools/call', params: { name: 'propose_revision', arguments: args } },
    ])
    const call = seen.find((s) => s.body.method === 'tools/call')
    assert.equal(call.auth, 'Bearer awdm_t')
    assert.equal(call.ua, 'zed/bridge')
    assert.deepEqual(call.body, { jsonrpc: '2.0', id: 9, method: 'tools/call', params: { name: 'propose_revision', arguments: args } })
    const reply = out.find((l) => l.id === 9)
    assert.equal(reply.result.isError, false)
    assert.match(reply.result.content[0].text, /Queued 1 edit for review/)
  })
})

test('runs when started through an npm bin symlink (npx -y @aiworkdeck/mcp-stdio-bridge)', async () => {
  // npm links node_modules/.bin/<name> to bridge.mjs; a main-module check on the unresolved path never ran main() (0.1.0).
  const link = join(mkdtempSync(join(tmpdir(), 'awd-bridge-bin-')), 'aiworkdeck-mcp-stdio-bridge')
  symlinkSync(BRIDGE, link)
  const child = spawn(process.execPath, [link], { env: { ...process.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: 'https://example.com/mcp' } })
  let err = ''
  child.stderr.on('data', (d) => { err += d })
  child.stdin.end('{}\n')
  const code = await new Promise((r) => child.on('close', r))
  assert.equal(code, 2)
  assert.match(err, /loopback/)
})

test('MCP Registry metadata: server.json matches package.json (name ↔ mcpName, versions), so a version bump cannot drift', async () => {
  const { readFileSync } = await import('node:fs')
  const pkg = JSON.parse(readFileSync(new URL('./package.json', import.meta.url)))
  const server = JSON.parse(readFileSync(new URL('./server.json', import.meta.url)))
  assert.equal(server.name, pkg.mcpName)
  assert.equal(server.version, pkg.version)
  assert.equal(server.packages[0].identifier, pkg.name)
  assert.equal(server.packages[0].version, pkg.version)
  assert.ok(server.description.length <= 100, 'registry schema: description ≤ 100 characters')
})

// ---- SSE 回复与 Batch 错误兜底 ----
const PING = { jsonrpc: '2.0', id: 1, method: 'ping' }
const NOTE = { jsonrpc: '2.0', method: 'notifications/progress', params: { progress: 1 } }
const OK = { jsonrpc: '2.0', id: 1, result: {} }
const SSE = new Headers({ 'Content-Type': 'text/event-stream; charset=utf-8' })
const send = (message, fetchImpl) => forward(JSON.stringify(message), { url: DEFAULT_URL, token: 'x', state: { client: null }, fetchImpl })
const respond = (status, body, headers) => async () => ({ status, headers, text: async () => body })
const frame = (message) => 'event: message\ndata: ' + JSON.stringify(message) + '\n\n'

test('SSE: a single frame is parsed, with a Headers object or with a bare mock that has no headers', async () => {
  assert.deepEqual(await send(PING, respond(200, frame(OK), SSE)), OK)
  assert.deepEqual(await send(PING, respond(200, frame(OK))), OK)
  assert.deepEqual(await send(PING, respond(200, 'data:' + JSON.stringify(OK) + '\n\n')), OK)
})

test('SSE: multiple data lines of one frame are joined before parsing, with LF or CRLF line ends', async () => {
  const body = 'event: message\ndata: {"jsonrpc":"2.0",\ndata: "id":1,\ndata: "result":{}}\n\n'
  assert.deepEqual(await send(PING, respond(200, body, SSE)), OK)
  assert.deepEqual(await send(PING, respond(200, body.replaceAll('\n', '\r\n'), SSE)), OK)
})

test('SSE: ping comments, blank lines and empty data frames are skipped', async () => {
  const body = ': ping\n\nid: 0\ndata:\n\n: ping\n' + frame(OK) + '\n: ping\n\n'
  assert.deepEqual(await send(PING, respond(200, body, SSE)), OK)
})

test('SSE: the response wins over notifications and server requests in the same stream', async () => {
  const serverRequest = { jsonrpc: '2.0', id: 1, method: 'sampling/createMessage', params: {} }
  assert.deepEqual(await send(PING, respond(200, frame(NOTE) + frame(serverRequest) + frame(OK), SSE)), OK)
  const failed = { jsonrpc: '2.0', id: 1, error: { code: -32601, message: 'Method not found' } }
  assert.deepEqual(await send(PING, respond(200, frame(NOTE) + frame(failed), SSE)), failed)
})

test('SSE: a stream without any response is assembled in order', async () => {
  const second = { ...NOTE, params: { progress: 2 } }
  assert.deepEqual(await send(PING, respond(200, frame(NOTE), SSE)), NOTE)
  assert.deepEqual(await send(PING, respond(200, frame(NOTE) + frame(second), SSE)), [NOTE, second])
})

test('SSE: a batch gets every response, whether sent as separate frames or as one array frame', async () => {
  const batch = [PING, { ...PING, id: 2 }]
  const replies = [OK, { ...OK, id: 2 }]
  assert.deepEqual(await send(batch, respond(200, frame(replies[0]) + frame(NOTE) + frame(replies[1]), SSE)), replies)
  assert.deepEqual(await send(batch, respond(200, frame(replies), SSE)), replies)
  assert.deepEqual(await send([PING], respond(200, frame(OK), SSE)), [OK])
})

test('SSE: only unparseable data becomes -32603; JSON mislabelled as an event stream still works', async () => {
  const bad = await send(PING, respond(200, 'event: message\ndata: {oops\n\n', SSE))
  assert.equal(bad.id, 1)
  assert.equal(bad.error.code, -32603)
  assert.deepEqual(await send(PING, respond(200, 'data: {oops\n\n' + frame(OK), SSE)), OK)
  assert.deepEqual(await send(PING, respond(200, JSON.stringify(OK), SSE)), OK)
})

const FAILURES = [
  ['network down', -32000, async () => { throw new Error('ECONNREFUSED') }],
  ['HTTP 401', -32001, respond(401, '')],
  ['HTTP 404', -32002, respond(404, '')],
  ['unparseable JSON', -32603, respond(200, '<html>')],
  ['unparseable SSE', -32603, respond(200, 'data: {oops\n\n', SSE)],
]
for (const [name, code, fetchImpl] of FAILURES) {
  test('batch, ' + name + ': one error per request, none for notifications', async () => {
    const single = await send(PING, fetchImpl)
    assert.equal(single.error.code, code)
    // id 0 and '' are valid ids; id null and entries that are not requests get no reply.
    const batch = [PING, NOTE, { ...PING, id: 0 }, { ...PING, id: '' }, { ...PING, id: null }, OK, null, 7]
    assert.deepEqual(await send(batch, fetchImpl), [1, 0, ''].map((id) => ({ ...single, id })))
    assert.equal(await send([NOTE, NOTE], fetchImpl), null)
    assert.equal(await send([], fetchImpl), null)
  })
}
