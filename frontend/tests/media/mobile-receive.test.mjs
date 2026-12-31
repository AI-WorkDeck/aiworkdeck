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
function create(load, onEmit = () => {}, unreachableText = text => text) {
  const component = new Function('getMobileReceiveStatus', 'checkMobileReceive', 'setTimeout', 'clearTimeout', 'CloudAiConsentCard', 'requireCloudConsent', 'unreachableText', script)(load, async () => {}, () => 1, () => {}, {}, async () => {}, unreachableText)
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
  for (const message of ['project', 'save', 'gone']) {
    const { vm } = create(async () => ({ active: true, error: '', items: [{ ...row('failed'), message }] }))
    await vm.refresh()
    assert.equal(vm.hasFailure, true); assert.equal(vm.visible, true); assert.equal(vm.summary, '需要处理')
    assert.ok(zh.mobileReceive['error_' + message])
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
  const { vm } = create(async () => { if (fail) throw Error('offline'); return { active: true, error: 'connection', connectionLost: false, items: [] } })
  await vm.refresh()
  assert.equal(vm.hasFailure, false); assert.equal(vm.visible, false)
  fail = true; await vm.refresh()
  assert.equal(vm.hasFailure, false); assert.equal(vm.visible, false)
})
test('a connection broken for a while shows a quiet grey 连接中断 and clears on the first success', async () => {
  let lost = true
  const { vm } = create(async () => ({ active: true, error: 'connection', connectionLost: lost, items: [] }))
  await vm.refresh()
  assert.equal(vm.visible, true); assert.equal(vm.hasFailure, false); assert.equal(vm.quiet, true)
  assert.equal(vm.summary, '连接中断')
  lost = false; await vm.refresh()
  assert.equal(vm.visible, false)
})
test('a relay that cannot be reached during maintenance says maintenance, not a lost connection (dev-board#3198)', async () => {
  const { vm } = create(async () => ({ active: true, error: 'connection', connectionLost: true, items: [] }), undefined, () => '正在维护，稍后恢复')
  await vm.refresh()
  assert.equal(vm.summary, '正在维护，稍后恢复'); assert.equal(vm.connectionText, '正在维护，稍后恢复')
})
test('while the connection is lost, a retry in progress does not read as healthy in the open panel', async () => {
  // the backend clears its last error when a retry starts; connectionLost stays true until a check succeeds
  const { vm } = create(async () => ({ active: true, checking: true, error: '', connectionLost: true, items: [] }))
  await vm.refresh(); vm.open = true
  assert.equal(vm.connectionTrouble, true); assert.equal(vm.summary, '连接中断'); assert.equal(vm.hasFailure, false)
})
test('the saved count does not blink to an orange 检查中 on each routine check', async () => {
  const { vm } = create(async () => ({ active: true, checking: true, error: '', items: [row('saved')] }))
  await vm.refresh()
  assert.equal(vm.summary, '已保存 1 件'); assert.equal(vm.busy, false)
  vm.status = { active: true, checking: true, error: '', items: [row('receiving')] }
  assert.equal(vm.busy, true, 'orange only while a file is actually being received')
  assert.match(source, /class="receive-dot" :class="\{ busy, failed: hasFailure, quiet \}"/)
})
test('files waiting to retry a download show a quiet grey count, never red', async () => {
  for (const message of ['connection', 'download', 'incomplete']) {
    const { vm } = create(async () => ({ active: true, error: '', items: [{ ...row('failed', 42, 1), message }, { ...row('failed', 42, 2), message }] }))
    await vm.refresh()
    assert.equal(vm.hasFailure, false, message); assert.equal(vm.visible, true, message); assert.equal(vm.quiet, true, message)
    assert.equal(vm.summary, '2 件待重试', message)
    assert.ok(zh.mobileReceive['error_' + message], message)
  }
})
test('something the user must fix outranks the quiet states', async () => {
  const { vm } = create(async () => ({ active: true, error: 'connection', connectionLost: true, items: [{ ...row('failed', 42, 1), message: 'download' }, { ...row('failed', 42, 2), message: 'save' }] }))
  await vm.refresh()
  assert.equal(vm.hasFailure, true); assert.equal(vm.quiet, false); assert.equal(vm.summary, '需要处理')
})
test('in the panel only failures the user must fix are red', () => {
  assert.match(source, /<span :class="\{ 'receive-error': mustFix\(item\) \}">\{\{ \$t\('workbench\.mobileReceive\.' \+ item\.phase\) \}\}/)
  assert.match(source, /<span v-if="item\.message" :class="\{ 'receive-error': mustFix\(item\) \}">/)
})
test('the red panel opens with a line that points at the reasons below', () => {
  assert.match(source, /v-else-if="hasFailure" class="receive-error">\{\{ \$t\('workbench\.mobileReceive\.needsActionHint'\) \}\}/)
  assert.equal(zh.mobileReceive.needsActionHint, '有资料没收下，请看下方原因')
})
test('connection trouble is stated quietly when the user opens the panel', async () => {
  const { vm } = create(async () => ({ active: true, error: 'connection', items: [] }))
  await vm.refresh(); vm.open = true
  assert.equal(vm.connectionTrouble, true); assert.equal(vm.hasFailure, false)
  assert.equal(vm.connectionText, '连接失败，稍后自动重试。')
  assert.match(source, /v-else-if="connectionTrouble"[^>]*>\{\{ connectionText \}\}/)
})
// dev-board#1918: a company network in the way does not fix itself, so the panel names the cause and the address to allow
test('the panel says which kind of company network is in the way, also while a retry is running', async () => {
  let status = { active: true, error: 'connection', connectionReason: 'proxyPassword', connectionHost: 'relay.example.test', items: [] }
  const { vm } = create(async () => status)
  await vm.refresh()
  assert.match(vm.connectionText, /代理需要密码/); assert.match(vm.connectionText, /relay\.example\.test/)
  assert.equal(vm.visible, false, 'still never shows up uninvited'); assert.equal(vm.hasFailure, false)
  status = { ...status, error: '', checking: true, connectionReason: 'inspected' }
  await vm.refresh()
  assert.equal(vm.connectionTrouble, true, 'the retry in progress does not read as healthy')
  assert.match(vm.connectionText, /公司网络在检查加密连接/); assert.match(vm.connectionText, /relay\.example\.test/)
  status = { ...status, connectionReason: 'somethingNewer', error: 'connection' }
  await vm.refresh()
  assert.equal(vm.connectionText, '连接失败，稍后自动重试。')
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
test('retry count reads right for one file and for several (real vue-i18n plural selection)', async () => {
  const { createI18n } = await import('vue-i18n')
  const expected = {
    'de-DE': ['1 wartet auf neuen Versuch', '3 warten auf neuen Versuch'],
    'nl-NL': ['1 wacht op nieuwe poging', '3 wachten op nieuwe poging'],
    'tr-TR': ['1 dosya yeniden deneme bekliyor', '3 dosya yeniden deneme bekliyor'],
    'zh-CN': ['1 件待重试', '3 件待重试'],
  }
  for (const [locale, [one, many]] of Object.entries(expected)) {
    const workbench = (await import(`../../src/locales/${locale}/workbench.js`)).default
    const i18n = createI18n({ legacy: false, locale, messages: { [locale]: { workbench } } })
    const t = (n) => i18n.global.t('workbench.mobileReceive.retryingCount', { count: n }, n)
    assert.deepEqual([t(1), t(3)], [one, many], locale)
  }
  assert.match(source, /\$t\('workbench\.mobileReceive\.retryingCount', \{ count: this\.retrying \}, this\.retrying\)/)
  const es = (await import('../../src/locales/es-ES/workbench.js')).default
  assert.match(es.mobileReceive.needsActionHint, /Consulte /, 'formal usted, like the rest of this section')
})
