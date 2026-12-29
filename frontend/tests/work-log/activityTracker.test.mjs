// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 工作记录的空闲扣减与录制状态持久化（dev-board#1713，问题 51/52/54）。
// activityTracker.js 依赖 @/ 别名，这里读源码把 api 导入换成替身后按 data: URL 导入。
// 跑法：npm run test:work-log

import { test, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'

const SRC = fs.readFileSync(new URL('../../src/utils/activityTracker.js', import.meta.url), 'utf8')
  .replace(/import \{ logActivity \} from '@\/services\/api\.js'/, 'const logActivity = () => {}')
  .replace(/import \{ host \} from '@\/services\/host\.js'/, 'const host = {}')

const MIN = 60 * 1000
let now = 1_700_000_000_000
const realNow = Date.now
Date.now = () => now

const store = new Map()
globalThis.uni = {
  getStorageSync: (k) => (store.has(k) ? store.get(k) : ''),
  setStorageSync: (k, v) => { store.set(k, v) },
}

const mod = await import('data:text/javascript;base64,' + Buffer.from(SRC).toString('base64'))
const { ActivityTracker } = mod

let calls
function makeTracker(opts = {}) {
  calls = []
  return new ActivityTracker({ log: (...a) => { calls.push(a) }, ...opts })
}
const flushMicrotasks = () => new Promise((r) => setImmediate(r))

beforeEach(() => { store.clear(); now = 1_700_000_000_000 })

test('连续 5 分钟以上无动作的空闲段从会话时长里扣掉，并写进 IdleSegments', async () => {
  const t = makeTracker()
  t.setRecording(true)
  const t0 = now
  t.trackActivePage('OPEN_FILE', 7, '合同.docx', 3, 'Project: 并购')
  now = t0 + 1 * MIN; t.noteActivity()
  now = t0 + 11 * MIN; t.noteActivity() // 中间 10 分钟无动作
  now = t0 + 12 * MIN
  t.flushActiveSession()
  await flushMicrotasks()
  assert.equal(calls.length, 1)
  const [action, id, name, duration, meta, projectId] = calls[0]
  assert.deepEqual([action, id, name, projectId], ['OPEN_FILE', 7, '合同.docx', 3])
  assert.equal(duration, 2 * MIN)
  assert.equal(meta, `Project: 并购. IdleSegments: ${t0 + MIN}-${t0 + 11 * MIN}`)
  t.setRecording(false)
})

test('不足 5 分钟的停顿不算空闲', async () => {
  const t = makeTracker()
  t.setRecording(true)
  const t0 = now
  t.trackActivePage('OPEN_URL', 0, 'https://a.example', 3, '')
  now = t0 + 4 * MIN; t.noteActivity()
  now = t0 + 6 * MIN
  t.flushActiveSession()
  await flushMicrotasks()
  assert.equal(calls[0][3], 6 * MIN)
  assert.equal(calls[0][4], '')
  t.setRecording(false)
})

test('结束时仍处于空闲：从最后一次动作起的尾巴扣掉', async () => {
  const t = makeTracker()
  t.setRecording(true)
  const t0 = now
  t.trackActivePage('OPEN_FILE', 1, 'a.docx', 3, '')
  now = t0 + 2 * MIN; t.noteActivity()
  now = t0 + 30 * MIN
  t.flushActiveSession()
  await flushMicrotasks()
  assert.equal(calls[0][3], 2 * MIN)
  assert.match(calls[0][4], new RegExp(`IdleSegments: ${t0 + 2 * MIN}-${t0 + 30 * MIN}$`))
  t.setRecording(false)
})

test('桌面端：主窗口在前台时按系统空闲秒数推进最后动作；不在前台不推进', async () => {
  let presence = { focused: true, idleSeconds: 0 }
  const t = makeTracker({ presence: async () => presence })
  t.setRecording(true)
  const t0 = now
  t.trackActivePage('OPEN_FILE', 1, 'a.docx', 3, '')
  // 在编辑器 webview 里一直打字：宿主 DOM 收不到事件，但每 30 秒问一次系统空闲都只有 10 秒
  presence = { focused: true, idleSeconds: 10 }
  for (let k = 1; k <= 40; k++) { now = t0 + k * 30 * 1000; await t.pollPresence() }
  // 切到别的软件 20 分钟：主窗口不在前台，不推进
  now = t0 + 40 * MIN; presence = { focused: false, idleSeconds: 0 }
  await t.pollPresence()
  t.flushActiveSession()
  t.setRecording(false)
  await flushMicrotasks()
  assert.equal(calls[0][3], 20 * MIN - 10 * 1000)
})

test('录制开关持久化，新实例启动时恢复', () => {
  const a = makeTracker()
  a.setRecording(true)
  const b = makeTracker()
  assert.equal(b.getRecordingState(), true)
  b.setRecording(false)
  assert.equal(makeTracker().getRecordingState(), false)
  a.setRecording(false)
})

test('页面挂起只结束当前会话，不改录制开关；恢复后继续记录', async () => {
  const t = makeTracker()
  t.setRecording(true)
  t.trackActivePage('OPEN_FILE', 1, 'a.docx', 3, '')
  now += MIN
  t.stop()
  await flushMicrotasks()
  assert.equal(calls.length, 1)
  assert.equal(t.getRecordingState(), true)
  t.trackActivePage('OPEN_FILE', 2, 'b.docx', 3, '')
  assert.equal(t.activeSession, null)
  t.start()
  t.trackActivePage('OPEN_FILE', 2, 'b.docx', 3, '')
  assert.equal(t.activeSession.targetName, 'b.docx')
  t.setRecording(false)
})

process.on('exit', () => { Date.now = realNow })

test('窗口不在前台时，鼠标从窗口上划过不算动作（真机复测发现：后台窗口照样收到 mousemove，空闲段被冲掉）', async () => {
  const t = makeTracker()
  t.setRecording(true)
  t.trackActivePage('OPEN_FILE', 1, 'a.docx', 9, 'Project: X')
  const prevDoc = globalThis.document
  globalThis.document = { hasFocus: () => false, visibilityState: 'visible' }
  try {
    now += 3 * MIN; t._onDomActivity({ type: 'mousemove' })
    now += 4 * MIN
    globalThis.document = { hasFocus: () => true, visibilityState: 'visible' }
    t._onDomActivity({ type: 'mousedown' })
    now += 1 * MIN
    t.flushActiveSession(); await flushMicrotasks()
  } finally { globalThis.document = prevDoc }
  assert.equal(calls.length, 1)
  assert.match(calls[0][4], /IdleSegments: /)
  assert.equal(calls[0][3], MIN, `后台 7 分钟应整段扣掉，只剩回到前台后的 1 分钟，实际 ${calls[0][3]}ms`)
})

// 默认开启（dev-board#1890）：从没选过 = 开且只告知一次；明确关过的保持关、不打扰
test('从没选过：默认开启，并且只告知一次', () => {
  const t = makeTracker()
  assert.equal(t.getRecordingState(), true)
  assert.equal(store.get(mod.RECORDING_STORAGE_KEY), true, '默认值要落盘，下次启动不再走迁移')
  assert.equal(t.takeDefaultOnNotice(), true)
  assert.equal(t.takeDefaultOnNotice(), false)
  assert.equal(makeTracker().takeDefaultOnNotice(), false, '重启后不再告知')
  t.setRecording(false)
})

test('明确关过的用户升级后保持关闭，也不弹告知', () => {
  store.set(mod.RECORDING_STORAGE_KEY, false)
  const t = makeTracker()
  assert.equal(t.getRecordingState(), false)
  assert.equal(t.takeDefaultOnNotice(), false)
  assert.equal(store.get(mod.RECORDING_STORAGE_KEY), false)
})

test('早已手动开启的用户不弹告知', () => {
  store.set(mod.RECORDING_STORAGE_KEY, true)
  const t = makeTracker()
  assert.equal(t.getRecordingState(), true)
  assert.equal(t.takeDefaultOnNotice(), false)
  t.setRecording(false)
})

test('默认开启后关掉，重启仍是关', () => {
  makeTracker().setRecording(false)
  const t = makeTracker()
  assert.equal(t.getRecordingState(), false)
})

test('工作台进项目时取一次告知，文案走令牌', () => {
  const vue = fs.readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const body = vue.slice(vue.indexOf('startActivityTracking() {'), vue.indexOf('stopActivityTracking() {'))
  assert.match(body, /activityTracker\.takeDefaultOnNotice\(\)/)
  assert.match(body, /\$t\('workbench\.recordingDefaultOnTitle'\)/)
  assert.match(body, /\$t\('workbench\.recordingDefaultOnBody'\)/)
})

// dev-board#1923：插件 / 设置 / 欢迎 / 历史等非文件标签的 id 是字符串（plugin-calendar、admin-settings…），
// 原样当 targetId 上报会被后端 Long 反序列化 500，整段时长丢失。非数字 id 一律上报 null，名称照记。
test('非文件标签的字符串 id 上报为 null，时长和名称照记；数字 id（含数字字符串）原样保留', async () => {
  const t = makeTracker()
  t.setRecording(true)
  for (const [id, expected] of [['plugin-calendar', null], ['admin-settings', null], ['welcome', null], ['commit-history_1', null], [27, 27], ['27', 27]]) {
    calls = []
    t.trackActivePage('OPEN_FILE', id, '标签', 3, '')
    now += MIN
    t.flushActiveSession()
    await flushMicrotasks()
    assert.equal(calls.length, 1, `id=${id}`)
    assert.equal(calls[0][1], expected, `id=${id}`)
    assert.equal(calls[0][2], '标签')
    assert.equal(calls[0][3], MIN)
  }
  calls = []
  await t.logAction('OPEN_FILE', 'market-detail_plugin_x', '市场')
  assert.equal(calls[0][1], null)
  t.setRecording(false)
})

// dev-board#2665：客户成员不做工作记录。页面的真方法 + 真 ActivityTracker。
test('客户成员：不采集、不弹告知、不发请求；律师照旧', async () => {
  const vue = fs.readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const cut = (from, to) => { const i = vue.indexOf(from); assert.ok(i >= 0, from); return vue.slice(i, vue.indexOf(to, i)) }
  const methods = cut('    startActivityTracking() {', '    // OCR 采集与浮层生命周期方法组已外置（Phase 3c）')
  const onLoad = cut('    if (this.isClientView) activityTracker.stop()', '\n')
  const onShow = cut('    this.isRecording = this.hasNamedProject', '\n')
  // 两个键按浏览器存、不分账号：客户成员不受它们影响，也不改写它们
  const cases = [[true], [true, true, 'pending'], [true, true, 'shown'], [true, false, 'shown'], [false]]
  for (const [client, recording, notice] of cases) {
    store.clear()
    if (recording !== undefined) { store.set(mod.RECORDING_STORAGE_KEY, recording); store.set(mod.RECORDING_NOTICE_KEY, notice) }
    const tracker = makeTracker(), dialogs = [], kept = [...store]
    const showDialog = (d) => { dialogs.push(d); return Promise.resolve(null) }
    const vm = new Function('activityTracker', 'showDialog', 'setTimeout', `return {${methods}}`)(tracker, showDialog, () => 0)
    Object.assign(vm, { isClientView: client, hasNamedProject: true, project: { id: 3, name: 'P' }, focusedPane: 'left',
      activeFileLeft: { id: 7, name: 'a.docx' }, isBrowserTab: () => false, $t: (k) => k, isRecording: false })
    new Function('activityTracker', onLoad).call(vm, tracker)
    tracker.trackActivePage('OPEN_FILE', 5, 'before.docx', 3) // 恢复标签早于 startActivityTracking
    now += MIN
    new Function('activityTracker', onShow).call(vm, tracker)
    vm.startActivityTracking()
    now += MIN
    tracker.trackActivePage('OPEN_FILE', 8, 'b.docx', 3) // fileOpenTabs / tabDragSplit 直接调用
    now += MIN
    tracker.flushActiveSession()
    await flushMicrotasks()
    assert.equal(calls.length, client ? 0 : 3)
    assert.equal(dialogs.length, client ? 0 : 1)
    assert.equal(vm.isRecording, !client)
    assert.equal(tracker._watching, !client)
    if (client) {
      vm.toggleRecording()
      assert.equal(vm.isRecording, false)
      assert.deepEqual([...store], kept)
      if (recording !== undefined) assert.deepEqual([store.get(mod.RECORDING_STORAGE_KEY), store.get(mod.RECORDING_NOTICE_KEY)], [recording, notice])
    }
    tracker.stop()
  }
})
