// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#1941（零出站静态审计第 3 项）：洁净版的编辑器本地服务遇到没内置的 LOWA 引擎文件时，
// 直接本地报错，绝不回落去连 cdn.zetaoffice.net（该主机未在 PRIVACY 声明）。
// 开发态的源树没有 frontend/dist/zetaoffice/lowa，正好就是「没内置」的情形。

const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const http = require('node:http')
const https = require('node:https')

function get(url) {
  return new Promise((resolve, reject) => {
    http.get(url, { agent: false }, (res) => {
      let body = ''
      res.on('data', (c) => { body += c })
      res.on('end', () => resolve({ status: res.statusCode, body }))
    }).on('error', reject)
  })
}

test('洁净版：缺内置 LOWA 文件时本地 404，不连 cdn.zetaoffice.net', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-zeta-clean-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const electronId = require.resolve('electron')
  const saved = require.cache[electronId]
  require.cache[electronId] = { id: electronId, filename: electronId, loaded: true,
    exports: { app: { isPackaged: true, getVersion: () => '0.0.0', getPath: () => root } } }
  t.after(() => { if (saved) require.cache[electronId] = saved; else delete require.cache[electronId] })
  // 打包态 + 空的 resourcesPath：编辑器根是空临时目录，与 CI 是否已把 LOWA 烘进 frontend/dist 无关
  // （Windows 构建任务先跑 fetch-lowa-assets，开发树里真有 soffice.wasm，会直接本地 200）
  const savedResources = process.resourcesPath
  const savedHome = process.env.AWD_HOME
  process.resourcesPath = root
  process.env.AWD_HOME = root
  t.after(() => {
    process.resourcesPath = savedResources
    if (savedHome === undefined) delete process.env.AWD_HOME; else process.env.AWD_HOME = savedHome
  })

  const savedProfile = process.env.AWD_BUILD_PROFILE
  process.env.AWD_BUILD_PROFILE = 'clean'
  t.after(() => { if (savedProfile === undefined) delete process.env.AWD_BUILD_PROFILE; else process.env.AWD_BUILD_PROFILE = savedProfile })
  assert.equal(require('../main/services/build-profile').isClean(), true, '源树 package.json 不带 awdBuildProfile，环境变量生效')

  const outbound = []
  const realGet = https.get
  https.get = (...args) => { outbound.push(String(args[0])); throw new Error('outbound request in a clean build') }
  t.after(() => { https.get = realGet })

  // 记下编辑器服务，测试结束关掉，否则进程不退出
  const servers = []
  const realListen = http.Server.prototype.listen
  http.Server.prototype.listen = function (...args) { servers.push(this); return realListen.apply(this, args) }
  t.after(() => {
    http.Server.prototype.listen = realListen
    for (const s of servers) { try { s.closeAllConnections?.(); s.close() } catch (e) { /* 已关 */ } }
  })

  const { startEditorServer } = require('../main/zetaoffice-server')
  const { origin } = await startEditorServer()
  const r = await get(origin + '/lowa/soffice.wasm')
  assert.deepEqual(outbound, [], '洁净版不应发出任何出站请求')
  assert.equal(r.status, 404)
  assert.match(r.body, /missing from this installation/)
  assert.match(r.body, /soffice\.wasm/)
  assert.deepEqual(outbound, [], '洁净版不应发出任何出站请求')
})
