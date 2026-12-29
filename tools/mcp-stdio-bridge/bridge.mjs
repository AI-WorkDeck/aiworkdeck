#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// stdio ⇄ local MCP server bridge, for MCP clients that only speak stdio (Cursor, Claude Desktop, ...).
// Zero dependencies, Node 18+.
//
//   AWD_MCP_TOKEN=awdm_...  [AWD_MCP_URL=http://127.0.0.1:<port>/mcp]  node bridge.mjs
//
// Reads newline-delimited JSON-RPC messages from stdin, POSTs each one to the local /mcp endpoint with the bearer
// token, and writes every JSON reply to stdout as one line. Logs go to stderr only (stdout is the protocol channel).
// The User-Agent carries the client name from `initialize` (clientInfo.name), so revisions proposed through the
// bridge are signed with the real client ("Cursor · MCP"), not with the bridge.
import { createInterface } from 'node:readline'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readFileSync, realpathSync } from 'node:fs'

/**
 * Name and port of the app. The desktop app ships its brand.json next to this folder; the npm package, made for one
 * product only, has the values in package.json. A copy with neither knows no port, so AWD_MCP_URL has to be set.
 */
export function appOf(dir) {
  const read = (file) => {
    try { return JSON.parse(readFileSync(new URL(file, dir), 'utf8')) } catch { return {} }
  }
  const { name, ids } = read('../brand.json')
  if (name?.full && ids?.ports?.[0]) return { name: name.full, port: ids.ports[0] }
  return read('package.json').app || { name: 'The app', port: null }
}

const APP = appOf(new URL('./', import.meta.url))
export const DEFAULT_URL = APP.port ? `http://127.0.0.1:${APP.port}/mcp` : ''

/** Only loopback http URLs: the token must never leave this machine. */
export function endpointFrom(env) {
  const address = env.AWD_MCP_URL || DEFAULT_URL
  if (!address) throw new Error('Set AWD_MCP_URL, e.g. http://127.0.0.1:<port>/mcp; the MCP settings page of the app shows it')
  const url = new URL(address)
  if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)) {
    throw new Error('AWD_MCP_URL must be a loopback http URL, e.g. ' + (DEFAULT_URL || 'http://127.0.0.1:<port>/mcp'))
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

/**
 * Forwards one stdin line. Returns the reply object to write to stdout, or null when there is nothing to write
 * (notifications and responses are acknowledged with 202 and no body).
 */
export async function forward(line, { url, token, state, fetchImpl = fetch }) {
  let message
  try {
    message = JSON.parse(line)
  } catch {
    return rpcError(null, -32700, 'Parse error')
  }
  const isRequest = message && typeof message === 'object' && message.method && message.id !== undefined && message.id !== null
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
    return isRequest ? rpcError(message.id, -32000, APP.name + ' is not reachable at ' + url + ' (is the app running?)') : null
  }
  const text = await res.text()
  if (res.status === 401) return isRequest ? rpcError(message.id, -32001, 'Token rejected: enable the MCP server in ' + APP.name + ' settings and copy the new token') : null
  if (res.status === 404) return isRequest ? rpcError(message.id, -32002, 'The MCP server is off: enable it in ' + APP.name + ' settings') : null
  if (!text.trim()) return null
  try {
    return JSON.parse(text)
  } catch {
    return isRequest ? rpcError(message.id, -32603, 'Unexpected reply from ' + APP.name + ' (HTTP ' + res.status + ')') : null
  }
}

async function main() {
  const token = process.env.AWD_MCP_TOKEN
  if (!token) {
    process.stderr.write('mcp-stdio-bridge: set AWD_MCP_TOKEN (' + APP.name + ' → Settings → MCP server)\n')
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
