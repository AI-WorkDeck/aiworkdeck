// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 假宿主的本机静态服务（只监听 127.0.0.1，不发任何外部请求）。
// 用法：node serve.mjs [port]；TR_DEMO_DATA=<设计参考 data.json 的路径> 时用那份虚构数据。
import http from 'node:http'
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const plugin = path.resolve(here, '../..')
const repo = path.resolve(plugin, '../..')
const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.json': 'application/json; charset=utf-8' }

function within(base, rel) {
  const full = path.resolve(base, '.' + path.posix.normalize('/' + rel))
  return full.startsWith(base + path.sep) ? full : null
}
function resolve(url) {
  const p = decodeURIComponent(new URL(url, 'http://x').pathname)
  if (p === '/' || p === '/index.html') return path.join(here, 'index.html')
  if (p === '/demo-data.json') return process.env.TR_DEMO_DATA || null
  if (p === '/web/awd-plugin-sdk.js') return path.join(repo, 'sdk/plugin-sdk/awd-plugin-sdk.js')
  if (p.startsWith('/web/')) return within(path.join(plugin, 'web'), p.slice(5))
  if (p.startsWith('/harness/')) return within(here, p.slice(9))
  if (p.startsWith('/lib/')) return within(path.join(plugin, 'tests/lib'), p.slice(5))
  return null
}

export function start(port = 0) {
  const server = http.createServer(async (req, res) => {
    const file = resolve(req.url)
    if (req.url === '/favicon.ico') { res.writeHead(204); return res.end() }
    if (!file) { res.writeHead(404); return res.end() }
    try {
      const body = await readFile(file)
      res.writeHead(200, { 'Content-Type': TYPES[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' })
      res.end(body)
    } catch (e) { res.writeHead(404); res.end() }
  })
  return new Promise((ok) => server.listen(port, '127.0.0.1', () => ok(server)))
}

if (process.argv[1] && fileURLToPath(import.meta.url) === path.resolve(process.argv[1])) {
  const s = await start(Number(process.argv[2]) || 0)
  console.log('fake host: http://127.0.0.1:' + s.address().port + '/?scene=done&lang=zh&theme=light')
}
