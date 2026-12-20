// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格化审阅 film round 1 #14：files.download 在 macOS「另存为」还开着时就回复插件，插件随即提示
// 「已开始下载」；存完没说存到了哪里；对话框默认开在项目的上一级目录。
// 这里用 PluginPane 的真实桥处理函数 + 假的桌面 host.fs（download-done 回报由测试手动触发）验证时序。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const hostDownload = await import('../../src/utils/hostDownload.js').catch(() => ({}))
const source = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')

const PROJECT_ROOT = '/Users/lawyer/案件/并购尽调'

function desktopFs(log) {
  const listeners = new Set()
  return {
    listeners,
    setNextDownloadFolder: async (dir, name) => { log.push(['folder', dir, name]) },
    onDownloadDone: (fn) => { listeners.add(fn); return () => listeners.delete(fn) },
    actOnSavedDownload: async (action, path) => { log.push(['act', action, path]); return { ok: true } },
    finish(data) { for (const fn of [...listeners]) fn(data) },
  }
}

function harness({ fs, replyWithinMs } = {}) {
  const log = []
  const uni = {
    $on() {}, $off() {}, $emit() {},
    showToast: (o) => log.push(['toast', o.title]),
    showActionSheet: (o) => { log.push(['actionSheet', o.title, o.itemList]) },
    showModal: (o) => { log.push(['sheet', o.title, o.content, [o.cancelText, o.secondaryText, o.confirmText], o.clearBackdrop]); harness.lastSheet = o },
  }
  const run = hostDownload.runHostDownload
    ? (opts) => hostDownload.runHostDownload({ ...opts, ...(replyWithinMs ? { replyWithinMs } : {}) })
    : undefined
  const host = { fs }
  const options = new Function('uni', 'window', 'getAppLanguage', 'host', 'getProjectLocalPath', 'runHostDownload', 'revealInFolderKey', body)(
    uni, { addEventListener() {}, removeEventListener() {} }, () => 'zh-CN', host,
    async (id) => { log.push(['localPath', id]); return { data: { path: PROJECT_ROOT } } },
    run, () => 'fileTree.revealInFinder')
  const vm = { ...options.data(), projectId: 5, pluginId: 'tabular-review', permissions: ['file_write'], $refs: {}, $emit() {},
    $t: (key, params) => (params ? key + ' ' + JSON.stringify(params) : key) }
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  vm.triggerDownload = (args) => log.push(['click', args.name])
  return { vm, log }
}

const tick = () => new Promise(resolve => setTimeout(resolve, 0))
const NAME = '并购尽调 · 重大合同-20261218-1037.xlsx'

test('桌面端：对话框开着时不回复插件；不传项目目录（主进程默认落在下载目录避开项目数据室）；存完给出位置与打开/显示', async () => {
  const log = []
  const fs = desktopFs(log)
  const h = harness({ fs })
  let replied = null
  const call = h.vm.handleCall('files.download', { name: NAME, data: new Uint8Array([80, 75]) }).then(r => { replied = r })
  for (let i = 0; i < 5; i++) await tick()
  const order = h.log.map(e => e[0])
  assert.ok(order.includes('click'), 'download is triggered')
  assert.equal(replied, null, 'the plugin must not get a reply while the Save dialog is open')
  assert.ok(!h.log.some(e => e[0] === 'toast' || e[0] === 'sheet'), 'no host notice before the dialog completes')
  // 不把项目目录传给主进程（传空串由主进程落到下载/桌面目录，避免导出件落进原始数据室触发版本 1 脏标）
  assert.deepEqual(log.find(e => e[0] === 'folder'), ['folder', '', NAME])
  assert.ok(!h.log.some(e => e[0] === 'localPath'), 'must not resolve project local folder for plugin export')

  const savePath = '/Users/lawyer/Downloads/' + NAME
  fs.finish({ filename: NAME, savePath, state: 'completed' })
  await call
  assert.equal(replied.ok, true)
  assert.deepEqual(replied.result, { started: true, name: NAME, saved: true })
  const sheet = h.log.find(e => e[0] === 'sheet')
  assert.ok(sheet, 'after Save the host says where the file went')
  assert.equal(sheet[1], 'common.saved')
  assert.ok(sheet[2].includes(savePath))
  // film round 2 #18：三个同级按钮，「打开」是确认（主）按钮；遮罩不模糊，插件 iframe 里的提示仍看得清
  assert.deepEqual(sheet[3], ['common.close', 'fileTree.revealInFinder', 'common.open'])
  assert.equal(sheet[4], true)
  assert.ok(!h.log.some(e => e[0] === 'actionSheet'), 'no option sheet with a plain-text 「打开」 row')
  // 「打开」与「在访达中显示」只转交对话框返回的那条路径；关闭什么都不做
  await harness.lastSheet.success({ confirm: true, cancel: false })
  await harness.lastSheet.success({ confirm: false, cancel: false, secondary: true })
  await harness.lastSheet.success({ confirm: false, cancel: true })
  assert.deepEqual(log.filter(e => e[0] === 'act'), [['act', 'open', savePath], ['act', 'reveal', savePath]])
  assert.equal(fs.listeners.size, 0, 'the download-done subscription is released')
})

test('桌面端：用户取消另存为 → 不提示「已保存」，回复插件 cancelled', async () => {
  const log = []
  const fs = desktopFs(log)
  const h = harness({ fs })
  const call = h.vm.handleCall('files.download', { name: NAME, data: new Uint8Array([1]) })
  for (let i = 0; i < 5; i++) await tick()
  fs.finish({ filename: NAME, savePath: '', state: 'cancelled' })
  const r = await call
  assert.equal(r.ok, false)
  assert.equal(r.error.code, 'cancelled')
  assert.ok(!h.log.some(e => e[0] === 'toast' || e[0] === 'sheet'))
})

test('桌面端：对话框久久不关 → 先回 pending（不让插件超时），存完仍由宿主提示', async () => {
  const log = []
  const fs = desktopFs(log)
  const h = harness({ fs, replyWithinMs: 20 })
  const r = await h.vm.handleCall('files.download', { name: NAME, data: new Uint8Array([1]) })
  assert.deepEqual(r, { ok: true, result: { started: true, name: NAME } })
  assert.ok(!h.log.some(e => e[0] === 'sheet'))
  fs.finish({ filename: NAME, savePath: '/x/' + NAME, state: 'completed' })
  await tick()
  assert.ok(h.log.some(e => e[0] === 'sheet'))
})

test('网页版（没有 download-done 回报）：照旧浏览器下载、立刻回复，不声称已保存到某处', async () => {
  const h = harness({ fs: undefined })
  const r = await h.vm.handleCall('files.download', { name: NAME, data: new Uint8Array([1]) })
  assert.deepEqual(r, { ok: true, result: { started: true, name: NAME } })
  assert.deepEqual(h.log.map(e => e[0]), ['click'])
})

test('review-2409 #8：同名的两次导出并发，各自按 token 认领完成回报；没登记的同名回报不认', async () => {
  const listeners = new Set()
  let seq = 0
  const fs = {
    setNextDownloadFolder: async () => ({ ok: true, token: 't' + (++seq) }),
    onDownloadDone: (fn) => { listeners.add(fn); return () => listeners.delete(fn) },
  }
  const finish = (d) => { for (const fn of [...listeners]) fn(d) }
  const outcomes = []
  const first = hostDownload.runHostDownload({ fs, name: NAME, click() {}, resolveFolder: async () => PROJECT_ROOT }).then(r => outcomes.push(['first', r]))
  const second = hostDownload.runHostDownload({ fs, name: NAME, click() {}, resolveFolder: async () => null }).then(r => outcomes.push(['second', r]))
  for (let i = 0; i < 5; i++) await tick()
  // 浏览器面板里同名的一次下载（没有 token）：两边都不认
  finish({ filename: NAME, savePath: '/elsewhere/' + NAME, state: 'completed' })
  // 第二次先存完
  finish({ filename: NAME, savePath: '/b/' + NAME, state: 'completed', token: 't2' })
  await second
  await tick()
  assert.deepEqual(outcomes, [['second', { state: 'completed', savePath: '/b/' + NAME }]])
  finish({ filename: NAME, savePath: '', state: 'cancelled', token: 't1' })
  await first
  assert.deepEqual(outcomes[1], ['first', { state: 'cancelled', savePath: '' }])
  assert.equal(listeners.size, 0)
})
