// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 设置 → 远程访问（dev-board#1918）：真实 <script> + 真实模板渲染；接口用桩。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { compile } from '@vue/compiler-dom'
import { parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from '@vue/server-renderer'

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8')
const { template, script } = parse(read('../../src/components/settings/RemoteAccessSetting.vue')).descriptor

const PENDING = { id: 'p1', name: 'Test Phone', code: '892436', expiresAt: 1 }
const DEVICE = { id: 'd1', name: '', allowedAt: 1, lastUsedAt: 2 }
const view = (over = {}) => ({ available: true, enabled: true, keepAwake: 'off', pending: [PENDING], devices: [DEVICE], ...over })

function mount(api = {}, confirm = true, desktop = undefined) {
  const log = []
  const names = ['getRemoteAccess', 'setRemoteAccessEnabled', 'setRemoteKeepAwake', 'startAddingRemoteDevice', 'decideRemoteDevice', 'revokeRemoteDevice', 'AwdSelect', 'AwdSwitch', 'ConnectionCheck',
    'SettingsSection', 'SettingsRow', 'formatDateTime', 'showDialog', 'uni', 'errorText', 'window']
  const body = script.content.replace(/^import .*$/gm, '').replace('export default {', 'return {')
  const options = new Function(...names, body)(
    api.get || (async () => view()),
    async (on) => { log.push(['toggle', on]); return view({ enabled: on }) },
    async (mode) => { log.push(['awake', mode]); return view({ keepAwake: mode }) },
    async () => { log.push(['add']); return view({ addingUntil: 5 }) },
    api.decide || (async (id, allow) => { log.push(['decide', id, allow]); return view({ pending: [] }) }),
    async (id) => { log.push(['revoke', id]); return view({ devices: [] }) },
    {}, {}, {}, {}, {}, (ms) => `t${ms}`,
    async (o) => { log.push(['dialog', o.content]); return { confirm } },
    { showToast: (o) => log.push(['toast', o.title]) }, (e, fallback) => e.message || fallback, { checkbaDesktop: desktop })
  const vm = { ...options.data(), $t: (k, p) => (p ? `${k}:${JSON.stringify(p)}` : k), ...options.methods }
  for (const [name, get] of Object.entries(options.computed)) Object.defineProperty(vm, name, { get, enumerable: true, configurable: true })
  return { vm, log, options }
}

async function html(info, desktop, awake = null) {
  const { vm } = mount({}, true, desktop)
  vm.info = info
  vm.awake = awake
  const render = new Function('Vue', compile(template.content, { mode: 'function', prefixIdentifiers: true, isCustomElement: (t) => /^(view|text)$/.test(t) }).code)(Vue)
  const app = Vue.createSSRApp({ setup: () => vm, render })
  app.config.globalProperties.$t = vm.$t
  const slot = { render() { return Vue.h('section', this.$slots.default?.()) } }
  app.component('SettingsSection', slot).component('SettingsRow', slot)
  app.component('AwdSwitch', { props: ['checked'], render() { return Vue.h('i', { 'data-on': String(this.checked) }) } })
  app.component('AwdSelect', { props: ['range', 'value'], render() { return Vue.h('b', this.range[this.value]) } })
  app.component('ConnectionCheck', { render() { return Vue.h('i', 'check-connection') } })
  return renderToString(app)
}

test('waiting devices show name and check number, allowed ones their last use; nothing of either while off', async () => {
  const on = await html(view())
  assert.match(on, /Test Phone/)
  assert.match(on, />892436</)
  assert.match(on, /remoteAccess\.unnamed/)
  assert.match(on, /t2/)
  const off = await html(view({ enabled: false }))
  assert.match(off, /data-on="false"/)
  assert.doesNotMatch(off, /892436|remoteAccess\.devicesTitle/)
  assert.match(off, /check-connection/, 'why it cannot connect is worth asking before turning it on')
  assert.doesNotMatch(await html(null), /remoteAccess|check-connection/)
})

test('keep awake is off until chosen, says what each choice means and is hidden while remote access is off', async () => {
  const off = await html(view())
  assert.match(off, /<b[^>]*>remoteAccess\.keepAwakeOff</)
  assert.match(off, /keepAwakeOffNote/)
  assert.doesNotMatch(off, /keepAwakePower|keepAwakeScreen|keepAwakeFailed/)
  const auto = await html(view({ keepAwake: 'auto' }), undefined, { mode: 'auto', active: false })
  assert.match(auto, /keepAwakeAutoNote[^]*keepAwakePower/)
  assert.doesNotMatch(auto, /keepAwakeScreen|keepAwakeFailed/)
  const on = await html(view({ keepAwake: 'on' }), { platform: 'win32' }, { mode: 'on', active: false })
  assert.match(on, /keepAwakeOnNote[^]*keepAwakePower[^]*keepAwakeScreen[^]*keepAwakeFailed/)
  assert.doesNotMatch(await html(view({ keepAwake: 'on' }), { platform: 'darwin' }, { mode: 'on', active: true }), /keepAwakeScreen|keepAwakeFailed/)
  assert.doesNotMatch(await html(view({ enabled: false })), /keepAwake/)
})

test('a changed choice is saved first, then the computer is told at once', async () => {
  const order = []
  const { vm, log } = mount({}, true, { keepAwake: { refresh: async () => { order.push(log.length); return { mode: 'on', active: true } } } })
  await vm.onKeepAwake(2)
  await vm.onKeepAwake(1)
  await vm.onToggle(false)
  assert.deepEqual(log, [['awake', 'on'], ['awake', 'auto'], ['toggle', false]])
  assert.deepEqual(order, [1, 2, 3])
  assert.deepEqual(vm.awake, { mode: 'on', active: true })
})

test('allow, deny and revoke act on the chosen device; revoke asks first', async () => {
  const { vm, log } = mount()
  await vm.onDecide(PENDING, true)
  await vm.onDecide(PENDING, false)
  await vm.onRevoke(DEVICE)
  assert.deepEqual(log.filter(([k]) => k !== 'dialog'), [['decide', 'p1', true], ['decide', 'p1', false], ['revoke', 'd1']])
  const no = mount({}, false)
  await no.vm.onRevoke(DEVICE)
  assert.deepEqual(no.log.map(([k]) => k), ['dialog'])
})

test('adding a device is one click away at any time; open shows until when, used up says what to do first', async () => {
  const { vm, log } = mount()
  await vm.onAdd()
  assert.deepEqual(log, [['add']])
  const words = (over) => html(view({ pending: [], ...over }))
  const idle = await words({})
  assert.match(idle, /remoteAccess\.addNote/)
  const open = await words({ addingUntil: 5 })
  assert.match(open, /remoteAccess\.addingOpen:[^<]*t5/)
  const used = await words({ addingUntil: 5, addingUsedUp: true })
  assert.match(used, /remoteAccess\.addingUsedUp/)
  assert.doesNotMatch(used, /remoteAccess\.addingOpen/)
  for (const page of [idle, open, used]) assert.match(page, /<button[^>]*>remoteAccess\.add</)
  assert.doesNotMatch(await words({ enabled: false }), /remoteAccess\.add</)
  assert.match(await words({ enabled: false }), /remoteAccess\.signOutNote/)
})

test('a refresh asked before an action cannot bring the old state back', async () => {
  let answer
  let calls = 0
  const { vm } = mount({ get: () => (calls++ ? Promise.resolve(view({ pending: [] })) : new Promise((r) => { answer = r })) })
  const early = vm.refresh()
  await vm.onDecide(PENDING, true)
  answer(view())
  await early
  assert.deepEqual(vm.info.pending, [])
})

test('a refused action shows the reason and leaves the page usable', async () => {
  const { vm, log } = mount({ decide: async () => { throw new Error('gone') } })
  await vm.onDecide(PENDING, true)
  assert.deepEqual(log, [['toast', 'gone']])
  assert.equal(vm.busy, false)
})

test('the check number stays out of the console and the page appears only when the computer offers it', () => {
  const api = read('../../src/services/api.js')
  const call = api.slice(api.indexOf('function remoteAccessCall'), api.indexOf('export const getRemoteAccess'))
  assert.match(call, /logBody: false/)
  const pane = read('../../src/components/admin/AdminPane.vue')
  assert.match(pane, /key: 'remote_access'.*remoteAccessOnly: true/)
  assert.match(pane, /n\.remoteAccessOnly && !this\.remoteAccessAvailable\) return false/)
})

test('all 20 languages speak plainly: no technical words', async () => {
  const root = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(root, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.equal(locales.length, 20)
  const keys = Object.keys((await import(new URL('zh-CN/remoteAccess.js', root))).default)
  for (const locale of locales) {
    const words = (await import(new URL(`${locale}/remoteAccess.js`, root))).default
    assert.deepEqual(Object.keys(words), keys, locale)
    assert.doesNotMatch(Object.values(words).join('\n'), /签名|公钥|簽章|公鑰|signature|public key|nonce|token|Ed25519/i, locale)
  }
})
