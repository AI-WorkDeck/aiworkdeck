// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 本机 MCP stdio 桥接随应用打包、由应用自带的 Electron 以 Node 方式运行（dev-board#1942）。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const http = require('node:http')
const { spawn } = require('node:child_process')
const { mcpBridgeCommand } = require('../main/mcp-bridge')

const ROOT = path.join(__dirname, '..', '..')

test('packaged: bridge in resources, run by the app binary as Node; dev: the repo copy', () => {
  const packaged = mcpBridgeCommand({ packaged: true, resourcesPath: '/App/Contents/Resources', projectRoot: ROOT, execPath: '/App/Contents/MacOS/AI WorkDeck' })
  assert.deepEqual(packaged, { command: '/App/Contents/MacOS/AI WorkDeck', args: [path.join('/App/Contents/Resources', 'mcp-stdio-bridge', 'bridge.mjs')], env: { ELECTRON_RUN_AS_NODE: '1' } })
  const dev = mcpBridgeCommand({ packaged: false, resourcesPath: '/x', projectRoot: ROOT, execPath: process.execPath })
  assert.ok(fs.existsSync(dev.args[0]), dev.args[0])
})

test('electron-builder copies the bridge to resources/mcp-stdio-bridge, and main/preload expose it', () => {
  const pkg = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'package.json'), 'utf8'))
  const entry = pkg.build.extraResources.find((e) => e.to === 'mcp-stdio-bridge')
  assert.ok(entry, 'extraResources entry')
  // Its package.json holds only values of our npm package; the bridge takes name and port from the packaged brand.json
  assert.deepEqual(entry.filter, ['bridge.mjs'])
  const { packagedBrand } = require('../electron-builder.config.cjs')
  const { loadBrand } = require('../../brand/tools/lib/brand.cjs')
  const brand = packagedBrand(loadBrand({ dir: path.join(__dirname, '../../brand/fixtures/acme') }), {})
  assert.deepEqual([brand.name.full, brand.ids.ports[0]], ['Acme Desk', 5469])
  assert.ok(fs.existsSync(path.join(__dirname, '..', entry.from, 'bridge.mjs')))
  const main = fs.readFileSync(path.join(__dirname, '..', 'main', 'main.js'), 'utf8')
  assert.match(main, /ipcMain\.handle\('checkba:mcp-bridge-command'/)
  const preload = fs.readFileSync(path.join(__dirname, '..', 'preload', 'preload.js'), 'utf8')
  assert.match(preload, /bridgeCommand: \(\) => ipcRenderer\.invoke\('checkba:mcp-bridge-command'\)/)
})

test('the generated command really bridges stdio to /mcp (here with node as the runtime)', async () => {
  const seen = []
  const server = http.createServer((req, res) => {
    let body = ''
    req.on('data', (c) => { body += c })
    req.on('end', () => {
      seen.push(req.headers.authorization)
      const msg = JSON.parse(body)
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result: { ok: msg.method } }))
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  try {
    const cmd = mcpBridgeCommand({ packaged: false, resourcesPath: '', projectRoot: ROOT, execPath: process.execPath })
    const child = spawn(cmd.command, cmd.args, { env: { ...process.env, ...cmd.env, AWD_MCP_TOKEN: 'awdm_t', AWD_MCP_URL: 'http://127.0.0.1:' + server.address().port + '/mcp' } })
    let out = ''
    child.stdout.on('data', (c) => { out += c })
    child.stdin.end(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping' }) + '\n')
    assert.equal(await new Promise((r) => child.on('close', r)), 0)
    assert.deepEqual(JSON.parse(out), { jsonrpc: '2.0', id: 1, result: { ok: 'ping' } })
    assert.deepEqual(seen, ['Bearer awdm_t'])
  } finally {
    server.close()
  }
})
