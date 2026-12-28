#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// stdio ⇄ AI WorkDeck local MCP server bridge, for MCP clients that only speak stdio (Cursor, Claude Desktop, ...).
// Zero dependencies, Node 18+.
//
//   AWD_MCP_TOKEN=awdm_...  [AWD_MCP_URL=http://127.0.0.1:5269/mcp]  node bridge.mjs
//
// Reads newline-delimited JSON-RPC messages from stdin, POSTs each one to the local /mcp endpoint with the bearer
// token, and writes every JSON reply to stdout as one line. Logs go to stderr only (stdout is the protocol channel).
// The User-Agent carries the client name from `initialize` (clientInfo.name), so revisions proposed through the
// bridge are signed with the real client ("Cursor · MCP"), not with the bridge.
import { createInterface } from 'node:readline'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { realpathSync } from 'node:fs'

export const DEFAULT_URL = 'http://127.0.0.1:5269/mcp'

/** Only loopback http URLs: the token must never leave this machine. */
export function endpointFrom(env) {
  const url = new URL(env.AWD_MCP_URL || DEFAULT_URL)
  if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)) {
    throw new Error('AWD_MCP_URL must be a loopback http URL, e.g. ' + DEFAULT_URL)
  }
  return url.toString()
}

export function clientNameOf(message) {
  const name = message && message.method === 'initialize' && message.params && message.params.clientInfo
    ? String(message.params.clientInfo.name || '') : ''
  const clean = name.replace(/[^A-Za-z0-9._-]/g, '').slice(0, 40)
  return clean || null
}

function rpcError(id, code, message) {
  return { jsonrpc: '2.0', id: id ?? null, error: { code, message } }
}

const isRequest = (m) => Boolean(m && typeof m === 'object' && m.method && m.id !== undefined && m.id !== null)

// Batch 里每个请求都在等自己的 id，少回一条客户端就会一直等到超时，所以逐条回错误；
// 通知没有 id，按 JSON-RPC 2.0 不能回复，全是通知时仍返回 null。
function errorReply(message, code, text) {
  if (!Array.isArray(message)) return isRequest(message) ? rpcError(message.id, code, text) : null
  const errors = message.filter(isRequest).map((m) => rpcError(m.id, code, text))
  return errors.length ? errors : null
}

// 请求头声明了接受 SSE，服务端就可以合法地用事件流回复。优先看 content-type；
// 拿不到响应头时（如简易 mock）再看正文开头，合法 JSON 不会以 event: 或 data: 开头，不会误判。
function isEventStream(res, text) {
  const type = res.headers && typeof res.headers.get === 'function' ? res.headers.get('content-type') : ''
  return /text\/event-stream/i.test(type || '') || /^\s*(event|data):/.test(text)
}

/** Picks the JSON-RPC reply out of an SSE body; throws when the reply is not valid JSON. */
function parseEventStream(text, message) {
  const messages = []
  let broken = null
  // 规范允许 CRLF、CR、LF 三种换行，先统一成 LF，否则一个 CRLF 会被当成两次换行而切断帧。
  for (const frame of text.replace(/\r\n?/g, '\n').split(/\n{2,}/)) {
    // 规范允许一条 JSON 拆成多行 data:，要先用换行拼回再解析；": ping" 注释和空 data 帧只用于保活，跳过。
    const data = frame.split('\n').filter((l) => l.startsWith('data:')).map((l) => l.slice(5).replace(/^ /, '')).join('\n')
    if (!data.trim()) continue
    try {
      messages.push(JSON.parse(data))
    } catch (e) {
      broken = e
    }
  }
  // 结果帧之前可能先到通知或服务端请求，客户端等的是结果，所以先挑出带 result / error 的消息。
  const responses = messages.flat().filter((m) => m && typeof m === 'object' && !m.method && ('result' in m || 'error' in m))
  if (responses.length) {
    return Array.isArray(message) ? responses : responses.find((m) => m.id === message.id) || responses[0]
  }
  // 没有结果又有坏帧时，坏掉的很可能就是结果，必须报错，不能让客户端白等。
  if (broken) throw broken
  if (!messages.length) return null
  return messages.length === 1 ? messages[0] : messages
}

/**
 * Forwards one stdin line. Returns the reply to write to stdout (an array for a batch), or null when there is nothing
 * to write (notifications and responses are acknowledged with 202 and no body).
 */
export async function forward(line, { url, token, state, fetchImpl = fetch }) {
  let message
  try {
    message = JSON.parse(line)
  } catch {
    return rpcError(null, -32700, 'Parse error')
  }
  state.client = clientNameOf(message) || state.client
  let res
  try {
    res = await fetchImpl(url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        Authorization: 'Bearer ' + token,
        'User-Agent': (state.client || 'mcp-stdio-bridge') + '/bridge',
      },
      body: line,
    })
  } catch (e) {
    return errorReply(message, -32000, 'AI WorkDeck is not reachable at ' + url + ' (is the app running?)')
  }
  const text = await res.text()
  if (res.status === 401) return errorReply(message, -32001, 'Token rejected: enable the MCP server in AI WorkDeck settings and copy the new token')
  if (res.status === 404) return errorReply(message, -32002, 'The MCP server is off: enable it in AI WorkDeck settings')
  if (!text.trim()) return null
  try {
    // 个别服务端会把普通 JSON 误标成事件流，正文以 { 或 [ 开头时仍按 JSON 解析，保持原有兼容。
    return isEventStream(res, text) && !/^\s*[{[]/.test(text) ? parseEventStream(text, message) : JSON.parse(text)
  } catch {
    return errorReply(message, -32603, 'Unexpected reply from AI WorkDeck (HTTP ' + res.status + ')')
  }
}

async function main() {
  const token = process.env.AWD_MCP_TOKEN
  if (!token) {
    process.stderr.write('mcp-stdio-bridge: set AWD_MCP_TOKEN (AI WorkDeck → Settings → MCP server)\n')
    process.exit(2)
  }
  const url = endpointFrom(process.env)
  const state = { client: null }
  // Replies are written in request order; clients match by id anyway.
  let queue = Promise.resolve()
  const rl = createInterface({ input: process.stdin, crlfDelay: Infinity })
  rl.on('line', (line) => {
    if (!line.trim()) return
    queue = queue.then(async () => {
      const reply = await forward(line, { url, token, state })
      if (reply) process.stdout.write(JSON.stringify(reply) + '\n')
    }).catch((e) => process.stderr.write('mcp-stdio-bridge: ' + (e && e.message) + '\n'))
  })
  rl.on('close', () => { queue.then(() => process.exit(0)) })
}

// npm/npx start the bridge through a node_modules/.bin symlink: compare real paths, or main() never runs.
const realArg = (p) => { try { return realpathSync(p) } catch { return resolve(p) } }
if (process.argv[1] && realArg(fileURLToPath(import.meta.url)) === realArg(process.argv[1])) {
  main().catch((e) => { process.stderr.write('mcp-stdio-bridge: ' + e.message + '\n'); process.exit(2) })
}
