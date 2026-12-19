// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compile } from '@vue/compiler-dom'
import * as Vue from 'vue'
import zh from '../../src/locales/zh-CN/workbench.js'
const source = readFileSync(new URL('../../src/components/MobileReceiveStatus.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')).replace(/^import .*$/gm, '').replace('export default', 'return')
function create(load, onEmit = () => {}) {
  const component = new Function('getMobileReceiveStatus', 'checkMobileReceive', 'setTimeout', 'clearTimeout', script)(load, async () => {}, () => 1, () => {})
  const events = []
  const vm = { ...component.data(), projectId: 42, $emit: (...args) => { events.push(args); onEmit(...args) }, $t: (key, params = {}) => key.split('.').slice(1).reduce((o, k) => o[k], zh).replace(/\{(\w+)\}/g, (_, k) => params[k]) }
  for (const [key, fn] of Object.entries(component.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(component.computed)) Object.defineProperty(vm, key, { get: () => fn.call(vm) })
  return { vm, events }
}
const row = (phase, key = 42, id = 1) => ({ id, phase, fileName: '录音.m4a', project: { key: String(key), name: '同名项目' } })
function workbenchReceiptHandler(refs) {
  const workbench = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const tag = workbench.match(/<MobileReceiveStatus\b[^>]*\/>/)[0]
  const render = new Function('Vue', compile(tag).code)({ ...Vue, resolveComponent: () => 'MobileReceiveStatus' })
  return render({
    isDesktopApp: true, hasNamedProject: true, projectId: 42, $refs: refs,
    onVersionReloadFiles() { assert.fail('Receiving a photo must not reload open documents') },
  }, []).props.onReceived
}
test('saved receipt refreshes the file tree through the actual workbench event binding', async () => {
  let phase = 'receiving', reloads = 0
  const receive = workbenchReceiptHandler({ fileTree: { loadFiles() { reloads++ } } })
  const { vm } = create(async () => ({ active: true, items: [row(phase)] }), event => {
    if (event === 'received') receive()
  })
  await vm.refresh(); assert.equal(reloads, 0)
  phase = 'saved'
  await vm.refresh(); assert.equal(reloads, 1)
  await vm.refresh(); assert.equal(reloads, 1)
})
test('receiving with the file tree unmounted is safe', () => {
  assert.doesNotThrow(() => workbenchReceiptHandler({})())
})
test('only actual saved receipts refresh the matching project, once', async () => {
  let phase = 'receiving'
  const { vm, events } = create(async () => ({ active: true, items: [row(phase), row('saved', 43, 2)] }))
  await vm.refresh(); assert.equal(events.length, 0); assert.equal(vm.summary, '1 件待收取')
  phase = 'savedPendingAck'
  await vm.refresh(); assert.deepEqual(events, [['received']]); assert.equal(vm.summary, '已保存 2 件')
  phase = 'saved'
  await vm.refresh(); assert.equal(events.length, 1)
})
test('a failed receipt the user can fix turns red and opens a panel that says what', async () => {
  for (const message of ['project', 'save']) {
    const { vm } = create(async () => ({ active: true, error: '', items: [{ ...row('failed'), message }] }))
    await vm.refresh()
    assert.equal(vm.hasFailure, true); assert.equal(vm.visible, true); assert.equal(vm.summary, '需要处理')
  }
})
// dev-board#2517: a signed-in account that never used the phone app saw 「检查中」 every minute,
// then red 「需要处理」 whenever the relay could not be reached. Nothing there was for the user to do.
test('routine background checks do not make the status bar flicker in', async () => {
  const { vm } = create(async () => ({ active: true, checking: true, error: '', items: [] }))
  await vm.refresh()
  assert.equal(vm.visible, false)
})
test('connection trouble that retries by itself is never red and never shows up uninvited', async () => {
  let fail = false
  const { vm } = create(async () => { if (fail) throw Error('offline'); return { active: true, error: 'connection', items: [] } })
  await vm.refresh()
  assert.equal(vm.hasFailure, false); assert.equal(vm.visible, false)
  fail = true; await vm.refresh()
  assert.equal(vm.hasFailure, false); assert.equal(vm.visible, false)
  for (const message of ['connection', 'download']) {
    vm.loadError = false; vm.status = { active: true, error: '', items: [{ ...row('failed'), message }] }
    assert.equal(vm.hasFailure, false, message); assert.equal(vm.visible, false, message)
  }
})
test('connection trouble is stated quietly when the user opens the panel', async () => {
  const { vm } = create(async () => ({ active: true, error: 'connection', items: [] }))
  await vm.refresh(); vm.open = true
  assert.equal(vm.connectionTrouble, true); assert.equal(vm.hasFailure, false)
  assert.match(source, /v-else-if="connectionTrouble"[^>]*>\{\{ \$t\('workbench\.mobileReceive\.error_connection'\) \}\}/)
})
test('never set up: hidden even when the relay is unreachable (no red 需要处理 for a first-day user)', async () => {
  const offline = create(async () => { throw Error('offline') })
  await offline.vm.refresh()
  assert.equal(offline.vm.visible, false); assert.equal(offline.vm.hasFailure, false)
  const off = create(async () => ({ active: false, error: 'relay unreachable', items: [] }))
  await off.vm.refresh()
  assert.equal(off.vm.visible, false)
  off.vm.open = true
  assert.equal(off.vm.visible, true, 'an open panel stays until the user closes it')
})
test('set up and idle: hidden; receiving or just saved: shown', async () => {
  let items = []
  const { vm } = create(async () => ({ active: true, items }))
  await vm.refresh(); assert.equal(vm.visible, false)
  items = [row('receiving')]; await vm.refresh(); assert.equal(vm.visible, true)
  items = [row('saved')]; await vm.refresh(); assert.equal(vm.visible, true)
})
test('switching projects cannot be overwritten by a late previous response', async () => {
  const pending = []
  const { vm } = create(key => new Promise(resolve => pending.push({ key, resolve })))
  const a = vm.refresh(); vm.projectId = 43; const b = vm.refresh()
  pending[1].resolve({ active: true, project: { key: '43' }, items: [] }); await b
  pending[0].resolve({ active: true, project: { key: '42' }, items: [] }); await a
  assert.equal(vm.status.project.key, '43')
})
test('late responses after component removal do not update state or notify', async () => {
  let finish
  const { vm, events } = create(() => new Promise(resolve => { finish = resolve }))
  const run = vm.refresh(); vm.stopped = true
  finish({ active: true, items: [row('saved')] }); await run
  assert.deepEqual(events, []); assert.equal(vm.status.active, false)
})
