// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#576：设置标签（工作台里的 AdminPane）「切换身份」直接 reLaunch 回启动链，编辑器防抖窗口里没落盘的
// 改动随组件树一起销毁。而且顺序要紧：selectLocalIdentity 一调用，后端的当前身份就换了，之后再保存要么
// 记到另一个人名下、要么被拒——所以必须「先用当前身份落盘 → 再切身份 → 再回启动链」，落不下来就不切。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const SFC = readFileSync(new URL('../../src/components/admin/AdminPane.vue', import.meta.url), 'utf8')

function method(name) {
  const start = SFC.indexOf(`    async ${name}(`) >= 0 ? SFC.indexOf(`    async ${name}(`) : SFC.indexOf(`    ${name}(`)
  assert.ok(start >= 0, name)
  const open = SFC.indexOf('{', start)
  let depth = 0
  for (let i = open; i < SFC.length; i++) {
    if (SFC[i] === '{') depth++
    else if (SFC[i] === '}' && --depth === 0) {
      const header = SFC.slice(start, open).trim()
      const params = header.slice(header.indexOf('(') + 1, header.lastIndexOf(')'))
      return { params, body: SFC.slice(open + 1, i), async: header.startsWith('async') }
    }
  }
  throw new Error('unbalanced ' + name)
}

function load(name, bindings) {
  const m = method(name)
  const src = `return ${m.async ? 'async ' : ''}function(${m.params}) {${m.body}}`
  return new Function(...Object.keys(bindings), src)(...Object.values(bindings))
}

function setup({ leaveResult = true, injected = true } = {}) {
  const log = []
  const uni = {
    showModal: (o) => o.success({ confirm: true }),
    removeStorageSync: (k) => log.push('clear:' + k),
    reLaunch: (o) => log.push('reLaunch:' + o.url),
    showToast: (o) => log.push('toast:' + o.title),
  }
  const selectLocalIdentity = async (id) => { log.push('select:' + id) }
  const vm = {
    $t: (k) => k,
    identityBusy: false,
    leaveWorkbench: injected ? async (url, opts) => {
      log.push('flush')
      if (!leaveResult) return false
      if (opts && opts.beforeNavigate) await opts.beforeNavigate()
      log.push('reLaunch:' + url)
      return true
    } : null,
  }
  vm.applyLocalIdentity = load('applyLocalIdentity', { uni, selectLocalIdentity })
  const fn = load('onSwitchIdentity', { uni, selectLocalIdentity, errorText: (e, f) => f })
  return { run: () => fn.call(vm, { userId: 7, displayName: '乙' }), log, vm }
}

test('工作台里切身份：先落盘（当前身份）→ 再切身份 → 再回启动链', async () => {
  const s = setup()
  await s.run()
  assert.deepEqual(s.log, ['flush', 'select:7', 'clear:checkba_last_project_id', 'reLaunch:/pages/launch/launch'])
  assert.equal(s.vm.identityBusy, false)
})

test('落盘失败：不切身份、不跳页（leaveWorkbench 已提示）', async () => {
  const s = setup({ leaveResult: false })
  await s.run()
  assert.deepEqual(s.log, ['flush'])
})

test('整页设置（没有工作台注入）：照旧切身份后回启动链', async () => {
  const s = setup({ injected: false })
  await s.run()
  assert.deepEqual(s.log, ['select:7', 'clear:checkba_last_project_id', 'reLaunch:/pages/launch/launch'])
})

test('工作台把 leaveWorkbench 的 options 透给注入方（beforeNavigate 才传得进去）', () => {
  const host = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(host, /leaveWorkbench: \(url, options\) => this\.leaveWorkbench\(url, options\)/)
  assert.match(SFC, /inject:\s*\{[^}]*leaveWorkbench:\s*\{\s*default:\s*null\s*\}/)
})
